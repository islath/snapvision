"""SnapVision local media gateway.

One decoded, rotation-corrected frame per camera is published by WebHub/Device.
The gateway is the single place that turns it into JPEG / MJPEG and fans it out
to every HTTP consumer (browser, OpenCV service, recorder, AI worker, ...).
"""
from __future__ import annotations

import asyncio
import io
import time
from dataclasses import dataclass, field

from PIL import Image

try:
    from .raw_frame_bus import RawFrameBus
except ImportError:
    from raw_frame_bus import RawFrameBus


def encode_jpeg(image: Image.Image, quality: int = 82) -> tuple[bytes, int, int]:
    if image.mode != "RGB":
        image = image.convert("RGB")
    buf = io.BytesIO()
    image.save(buf, format="JPEG", quality=quality, optimize=False)
    return buf.getvalue(), image.width, image.height


@dataclass
class _Stream:
    seq: int = 0
    encoded_counter: int = -1
    jpeg: bytes | None = None
    width: int = 0
    height: int = 0
    rotation: int = 0
    captured_at: float = 0.0
    subscribers: int = 0
    encoding: bool = False
    encode_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    ready: asyncio.Condition = field(default_factory=asyncio.Condition)


class FrameGateway:
    """Share one JPEG/MJPEG encode per source frame across all consumers.

    Public in-process API (for code embedded in the same backend process):
      * await gateway.latest_frame(camera_id) -> dict with PIL RGB "image"
      * await gateway.snapshot_jpeg(camera_id) -> dict with bytes "jpeg"

    Network API is mounted by web_server.py under /api/v1/cameras.
    """

    def __init__(self, hub, quality: int = 82, max_frame_age_s: float = 1.5):
        self.hub = hub
        self.quality = quality
        self.max_frame_age_s = max_frame_age_s
        self._streams: dict[str, _Stream] = {}
        self._task: asyncio.Task | None = None
        self.frames_encoded = 0
        self.frames_skipped = 0
        self.raw = RawFrameBus(hub)

    def _stream(self, camera_id: str) -> _Stream:
        st = self._streams.get(camera_id)
        if st is None:
            st = _Stream()
            self._streams[camera_id] = st
        return st

    def _device(self, camera_id: str):
        for dev in self.hub.devices:
            if dev.id == camera_id:
                return dev
        return None

    async def start(self):
        self.raw.start()
        if self._task is None:
            self._task = asyncio.create_task(self._pump(), name="snapvision-frame-gateway")

    async def stop(self):
        task, self._task = self._task, None
        if task is not None:
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass
        self.raw.stop()

    async def _pump(self):
        """Continuously refresh only cameras that have at least one MJPEG reader."""
        try:
            while True:
                for dev in list(self.hub.devices):
                    st = self._stream(dev.id)
                    if st.subscribers <= 0 or st.encoding:
                        continue
                    if dev.latest_image is None or dev.frame_counter == st.encoded_counter:
                        continue
                    st.encoding = True
                    asyncio.create_task(self._encode_background(dev, st))
                await asyncio.sleep(0.012)
        except asyncio.CancelledError:
            raise

    async def _encode_background(self, dev, st: _Stream):
        try:
            await self._encode_if_newer(dev, st)
        except Exception as e:
            print(f"[gateway] {dev.id} encode error: {e!r}", flush=True)
        finally:
            st.encoding = False

    async def _encode_if_newer(self, dev, st: _Stream, force: bool = False):
        async with st.encode_lock:
            with dev.lock:
                counter = dev.frame_counter
                image = dev.latest_image.copy() if dev.latest_image is not None else None
                captured_at = dev.latest_time
                rmeta = dev.receiver.meta if isinstance(dev.receiver.meta, dict) else {}
                rotation = int(rmeta.get("rotation", 0) or 0)
            if image is None:
                return None
            if not force and st.jpeg is not None and counter == st.encoded_counter:
                self.frames_skipped += 1
                return st
            try:
                data, width, height = await asyncio.to_thread(encode_jpeg, image, self.quality)
            finally:
                image.close()
            async with st.ready:
                st.seq += 1
                st.encoded_counter = counter
                st.jpeg = data
                st.width = width
                st.height = height
                st.rotation = rotation
                st.captured_at = captured_at or time.monotonic()
                self.frames_encoded += 1
                st.ready.notify_all()
            return st

    def _fresh(self, st: _Stream) -> bool:
        return st.jpeg is not None and (time.monotonic() - st.captured_at) <= self.max_frame_age_s

    async def snapshot_jpeg(self, camera_id: str, allow_stale: bool = False):
        dev = self._device(camera_id)
        if dev is None:
            return None
        st = self._stream(camera_id)
        with dev.lock:
            has_image = dev.latest_image is not None
            age = time.monotonic() - dev.latest_time if dev.latest_time else 1e9
        if allow_stale:
            if st.jpeg is None and has_image:
                await self._encode_if_newer(dev, st)
            return st if st.jpeg is not None else None
        if not has_image or age > self.max_frame_age_s:
            return None
        if await self._encode_if_newer(dev, st) is None:
            return None
        return st

    async def latest_frame(self, camera_id: str, allow_stale: bool = False):
        """In-process raw frame consumer API. Returns a copy owned by caller."""
        dev = self._device(camera_id)
        if dev is None:
            return None
        with dev.lock:
            if dev.latest_image is None:
                return None
            age = time.monotonic() - dev.latest_time if dev.latest_time else 1e9
            if not allow_stale and age > self.max_frame_age_s:
                return None
            image = dev.latest_image.copy()
            frame = {"camera_id": dev.id, "image": image, "width": image.width, "height": image.height,
                     "rotation": int((dev.receiver.meta or {}).get("rotation", 0) or 0),
                     "frame_counter": dev.frame_counter, "age_ms": round(age * 1000.0, 1)}
        return frame

    async def _next(self, st: _Stream, last_seq: int, timeout: float = 0.5):
        async with st.ready:
            if st.seq <= last_seq:
                try:
                    await asyncio.wait_for(st.ready.wait_for(lambda: st.seq > last_seq), timeout=timeout)
                except asyncio.TimeoutError:
                    return None
            return st.seq, st.jpeg, st.width, st.height, st.rotation, st.captured_at

    async def mjpeg(self, camera_id: str):
        """Async generator yielding multipart MJPEG frames from the shared cache."""
        dev = self._device(camera_id)
        if dev is None:
            return
        st = self._stream(camera_id)
        st.subscribers += 1
        last_sent = 0
        try:
            while True:
                item = await self._next(st, last_sent)
                if item is None:
                    continue
                seq, data, width, height, rotation, captured_at = item
                last_sent = seq
                # A cached frame from before a disconnect is never replayed as live.
                if time.monotonic() - captured_at > self.max_frame_age_s:
                    continue
                yield (b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + str(len(data)).encode() +
                       b"\r\nX-Frame-Seq: " + str(seq).encode() + b"\r\n\r\n" + data + b"\r\n")
        finally:
            st.subscribers = max(0, st.subscribers - 1)

    def stats(self, camera_id: str | None = None) -> dict:
        def one(dev):
            st = self._streams.get(dev.id)
            if st is None:
                return {"camera_id": dev.id, "sequence": 0, "subscribers": 0, "has_jpeg": False,
                        "jpeg_bytes": 0, "width": 0, "height": 0, "rotation": 0, "age_ms": None}
            return {"camera_id": dev.id, "sequence": st.seq, "subscribers": st.subscribers,
                    "has_jpeg": st.jpeg is not None, "jpeg_bytes": len(st.jpeg or b""),
                    "width": st.width, "height": st.height, "rotation": st.rotation,
                    "age_ms": round((time.monotonic() - st.captured_at) * 1000.0, 1) if st.captured_at else None}
        if camera_id is not None:
            dev = self._device(camera_id)
            return one(dev) if dev is not None else {}
        return {"encoder": "Pillow JPEG", "jpeg_quality": self.quality,
                "max_frame_age_ms": int(self.max_frame_age_s * 1000),
                "frames_encoded": self.frames_encoded, "share_cache_hits": self.frames_skipped,
                "cameras": [one(d) for d in self.hub.devices],
                "raw_shared_memory": self.raw.stats()}
