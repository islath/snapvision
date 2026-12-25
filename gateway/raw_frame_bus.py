"""SnapVision raw RGB shared-memory publisher.

Layout (little-endian), one named SharedMemory segment per camera:

  global header (4096 bytes)
    struct "<8s8I" at offset 0:
      magic b"SVRAW001", version=1, header_size=4096, slot_header_size=128,
      slot_count, slot_bytes, pixel_format(RGB888=1), max_width, max_height
  slot headers: HEADER_SIZE + slot * SLOT_HEADER_SIZE, 128 bytes each
    offset 0  uint64 seqlock (odd while writing, even when stable)
    offset 8  uint64 generation (strictly increasing complete frames)
    offset 16 uint32 width, 20 height, 24 stride(bytes), 28 pixel_format
    offset 32 uint32 rotation, 36 flags
    offset 40 uint64 captured_unix_ns, 48 uint64 captured_monotonic_ns
    offset 56 uint64 payload_len, 64 uint64 device_frame_counter
  payload area: HEADER_SIZE + slot_count*SLOT_HEADER_SIZE + slot*slot_bytes

The producer is lock-free: it makes the slot seqlock odd, writes header/payload,
then publishes an even seqlock. Readers scan completed slots, copy the newest
stable payload and validate the seqlock after the copy; a concurrent overwrite
is detected and retried. The default reader returns an owned numpy RGB array,
which is safe to use for as long as the service needs (e.g. slow inference).
"""
from __future__ import annotations

import struct
import threading
import time
from dataclasses import dataclass
from multiprocessing import shared_memory
from typing import Any

import numpy as np
from PIL import Image

MAGIC = b"SVRAW001"
VERSION = 1
HEADER_SIZE = 4096
SLOT_HEADER_SIZE = 128
PIXEL_FORMAT_RGB888 = 1
DEFAULT_SLOTS = 4
DEFAULT_SLOT_BYTES = 8 * 1024 * 1024  # enough for 1920x1080 RGB888 (6.2MB)
META_STRUCT = struct.Struct("<8s8I")
META_FMT = "<8s8I"
SLOT_FIELDS = struct.Struct("<IIIIIIQQQQ")  # width..frame_counter, offsets 16..71


def _slot_offset(slot: int) -> int:
    return HEADER_SIZE + slot * SLOT_HEADER_SIZE


def _payload_offset(slot: int, slot_bytes: int, slot_count: int) -> int:
    return HEADER_SIZE + slot_count * SLOT_HEADER_SIZE + slot * slot_bytes


def parse_descriptor(buf: Any) -> dict:
    magic, version, header_size, slot_header_size, slot_count, slot_bytes, pixel_format, max_w, max_h = META_STRUCT.unpack_from(buf, 0)
    if magic != MAGIC or version != VERSION or header_size != HEADER_SIZE or slot_header_size != SLOT_HEADER_SIZE:
        raise ValueError("not a compatible SnapVision raw shared-memory segment")
    if pixel_format != PIXEL_FORMAT_RGB888 or slot_count <= 0 or slot_bytes <= 0:
        raise ValueError("unsupported SnapVision raw shared-memory layout")
    return {"version": version, "header_size": header_size, "slot_header_size": slot_header_size,
            "slot_count": slot_count, "slot_bytes": slot_bytes, "pixel_format": "RGB888",
            "pixel_format_id": pixel_format, "max_width": max_w, "max_height": max_h}


@dataclass
class RawFrame:
    rgb: np.ndarray                 # owned C-contiguous uint8 copy, shape (height,width,3), RGB
    sequence: int
    width: int
    height: int
    stride: int
    rotation: int
    captured_unix_ns: int
    captured_monotonic_ns: int   # host-wide time.perf_counter_ns() clock
    age_ms: float
    device_frame_counter: int

    def to_pil(self) -> Image.Image:
        return Image.fromarray(self.rgb, mode="RGB")


class RawFrameReader:
    """Attach from a consumer process. Call close() when done; never unlink producer memory."""

    def __init__(self, name: str, expected_size: int | None = None):
        self.name = name
        self._shm = shared_memory.SharedMemory(name=name, create=False)
        self._buf = self._shm.buf
        if expected_size is not None and len(self._buf) < expected_size:
            self.close()
            raise ValueError("shared-memory segment smaller than expected")
        self.meta = parse_descriptor(self._buf)
        self.slot_count = self.meta["slot_count"]
        self.slot_bytes = self.meta["slot_bytes"]
        self._last_generation = 0
        if len(self._buf) < _payload_offset(self.slot_count - 1, self.slot_bytes, self.slot_count) + self.slot_bytes:
            self.close()
            raise ValueError("shared-memory segment truncated")

    def _seqlock(self, slot: int) -> int:
        return struct.unpack_from("<Q", self._buf, _slot_offset(slot))[0]

    def _scan(self):
        best = None
        for i in range(self.slot_count):
            off = _slot_offset(i)
            s1 = struct.unpack_from("<Q", self._buf, off)[0]
            if s1 == 0 or (s1 & 1):
                continue
            gen = struct.unpack_from("<Q", self._buf, off + 8)[0]
            if gen == 0:
                continue
            width, height, stride, fmt, rotation, _flags, unix_ns, mono_ns, payload_len, dev_counter = SLOT_FIELDS.unpack_from(self._buf, off + 16)
            s2 = struct.unpack_from("<Q", self._buf, off)[0]
            if s1 != s2 or fmt != PIXEL_FORMAT_RGB888 or width <= 0 or height <= 0:
                continue
            if stride < width * 3 or payload_len < height * stride or payload_len > self.slot_bytes:
                continue
            if best is None or gen > best[0]:
                best = (gen, i, s1, width, height, stride, rotation, unix_ns, mono_ns, payload_len, dev_counter)
        return best

    def read(self, timeout: float = 0.5, max_age_ms: float | None = 1500.0, new_only: bool = True) -> RawFrame | None:
        """Read newest complete RGB frame as an owned numpy copy.

        By default each call waits for a frame newer than the last returned one,
        so a simple while-loop consumes each frame once at camera rate. Set
        new_only=False to return the newest completed frame immediately (polling).
        Returns None on timeout/no fresh frame. max_age_ms=None accepts the newest
        complete frame even if the camera disconnected; default rejects stale data.
        """
        deadline = time.monotonic() + max(0.0, timeout)
        while True:
            best = self._scan()
            if best is not None and (not new_only or best[0] > self._last_generation):
                gen, i, s1, width, height, stride, rotation, unix_ns, mono_ns, payload_len, dev_counter = best
                if max_age_ms is None or (time.perf_counter_ns() - mono_ns) / 1e6 <= max_age_ms:
                    off = _slot_offset(i)
                    p_off = _payload_offset(i, self.slot_bytes, self.slot_count)
                    try:
                        raw = np.frombuffer(self._buf, dtype=np.uint8, count=payload_len, offset=p_off).reshape(height, stride)
                        rgb = np.array(raw[:, :width * 3], dtype=np.uint8, copy=True).reshape(height, width, 3)
                    except Exception:
                        rgb = None
                    s2 = self._seqlock(i)
                    if rgb is not None and s2 == s1 and not (s2 & 1):
                        # Header could only change while seqlock is odd; s2==s1 validates copied shape.
                        age_ms = max(0.0, (time.perf_counter_ns() - mono_ns) / 1e6)
                        if gen > self._last_generation:
                            self._last_generation = gen
                        return RawFrame(rgb=rgb, sequence=gen, width=width, height=height, stride=stride,
                                        rotation=rotation, captured_unix_ns=unix_ns,
                                        captured_monotonic_ns=mono_ns, age_ms=age_ms, device_frame_counter=dev_counter)
            if time.monotonic() >= deadline:
                return None
            time.sleep(0.0005)

    def close(self):
        try:
            self._buf.release()
        except Exception:
            pass
        try:
            self._shm.close()
        except Exception:
            pass


@dataclass
class _Producer:
    camera_id: str
    name: str
    shm: shared_memory.SharedMemory
    last_counter: int = -1
    generation: int = 0
    next_slot: int = 0
    published: int = 0
    skipped_same: int = 0
    overflow: int = 0
    last_width: int = 0
    last_height: int = 0
    last_publish_mono_ns: int = 0
    last_error: str = ""


class RawFrameBus:
    """Background publisher polling decoded Device.latest_image and copying newest frame to shm."""

    def __init__(self, hub, slot_count: int = DEFAULT_SLOTS, slot_bytes: int = DEFAULT_SLOT_BYTES):
        self.hub = hub
        self.slot_count = max(2, int(slot_count))
        self.slot_bytes = max(1024 * 1024, int(slot_bytes))
        self._producers: dict[str, _Producer] = {}
        self._lock = threading.RLock()
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._started = False
        self._restarts = 0
        self._nonce = 0
        self._max_age_ms = 1500.0

    def start(self):
        if self._started:
            return
        self._started = True
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="snapvision-raw-shm", daemon=True)
        self._thread.start()
        print(f"[gateway-raw] shared-memory bus started: {self.slot_count} slots x {self.slot_bytes // (1024*1024)}MB per camera", flush=True)

    def stop(self):
        if not self._started:
            return
        self._started = False
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)
            self._thread = None
        with self._lock:
            for p in self._producers.values():
                try:
                    p.shm.close()
                except Exception:
                    pass
                try:
                    p.shm.unlink()
                except Exception:
                    pass
            self._producers.clear()

    def _create(self, camera_id: str) -> _Producer:
        safe = "".join(ch if ch.isalnum() else "_" for ch in camera_id)[:24] or "cam"
        self._nonce += 1
        name = f"snapvision_raw_{safe}_{os_pid()}_{self._nonce}"
        total = _payload_offset(self.slot_count - 1, self.slot_bytes, self.slot_count) + self.slot_bytes
        shm = shared_memory.SharedMemory(name=name, create=True, size=total)
        META_STRUCT.pack_into(shm.buf, 0, MAGIC, VERSION, HEADER_SIZE, SLOT_HEADER_SIZE, self.slot_count,
                              self.slot_bytes, PIXEL_FORMAT_RGB888, 4096, 4096)
        return _Producer(camera_id=camera_id, name=name, shm=shm)

    def _loop(self):
        while not self._stop.is_set():
            active_ids = set()
            for dev in list(self.hub.devices):
                active_ids.add(dev.id)
                p = self._producers.get(dev.id)
                if p is None:
                    with self._lock:
                        p = self._producers.get(dev.id)
                        if p is None:
                            try:
                                p = self._create(dev.id)
                                self._producers[dev.id] = p
                                print(f"[gateway-raw] {dev.id}: created shared memory '{p.name}' size={p.shm.size}", flush=True)
                            except Exception as e:
                                print(f"[gateway-raw] {dev.id}: create failed {e!r}", flush=True)
                                continue
                try:
                    self._publish_if_new(dev, p)
                except Exception as e:
                    if not p.last_error:
                        print(f"[gateway-raw] {dev.id}: publish error {e!r}", flush=True)
                    p.last_error = repr(e)
            # Camera removed from hub: close its shared memory.
            with self._lock:
                for cid in list(self._producers):
                    if cid not in active_ids:
                        p = self._producers.pop(cid)
                        try:
                            p.shm.close()
                            p.shm.unlink()
                        except Exception:
                            pass
            self._stop.wait(0.004)

    def _publish_if_new(self, dev, p: _Producer):
        with dev.lock:
            counter = dev.frame_counter
            if counter == p.last_counter:
                p.skipped_same += 1
                return
            image = dev.latest_image  # replaced, never mutated in-place by Device
            captured_ns = int(getattr(dev, "latest_perf_ns", 0) or 0)
            rmeta = dev.receiver.meta if isinstance(dev.receiver.meta, dict) else {}
            rotation = int(rmeta.get("rotation", 0) or 0)
        if image is None:
            return
        if image.mode != "RGB":
            image = image.convert("RGB")
        arr = np.asarray(image, dtype=np.uint8)
        if arr.ndim != 3 or arr.shape[2] != 3:
            raise ValueError(f"unexpected RGB array shape {arr.shape}")
        height, width = int(arr.shape[0]), int(arr.shape[1])
        stride = width * 3
        payload_len = height * stride
        if payload_len > self.slot_bytes:
            p.overflow += 1
            p.last_counter = counter
            p.last_error = f"frame {width}x{height} RGB exceeds slot_bytes={self.slot_bytes}"
            return
        arr = np.ascontiguousarray(arr)
        slot = p.next_slot
        p.next_slot = (slot + 1) % self.slot_count
        shoff = _slot_offset(slot)
        poff = _payload_offset(slot, self.slot_bytes, self.slot_count)
        buf = p.shm.buf
        old_seq = struct.unpack_from("<Q", buf, shoff)[0]
        odd_seq = (old_seq + 1) | 1
        struct.pack_into("<Q", buf, shoff, odd_seq)  # writer active
        gen = p.generation + 1
        mono_ns = captured_ns if captured_ns > 0 else time.perf_counter_ns()
        now_ns = time.perf_counter_ns()
        unix_ns = time.time_ns() - max(0, now_ns - mono_ns)
        SLOT_FIELDS.pack_into(buf, shoff + 16, width, height, stride, PIXEL_FORMAT_RGB888, rotation, 0,
                              unix_ns, mono_ns, payload_len, counter)
        # Copy decoded RGB bytes into the shared slot (one writer copy; consumers read mmap directly).
        dst = np.frombuffer(buf, dtype=np.uint8, count=payload_len, offset=poff)
        np.copyto(dst, arr.reshape(-1))
        struct.pack_into("<Q", buf, shoff + 8, gen)
        struct.pack_into("<Q", buf, shoff, odd_seq + 1)  # even = stable, generation published
        p.last_counter = counter
        p.generation = gen
        p.last_width = width
        p.last_height = height
        p.last_publish_mono_ns = time.perf_counter_ns()
        p.published += 1
        p.last_error = ""

    def describe(self, camera_id: str) -> dict | None:
        p = self._producers.get(camera_id)
        if p is None:
            return None
        now = time.perf_counter_ns()
        return {"available": True, "transport": "shared_memory", "name": p.name,
                "size": p.shm.size, "slot_count": self.slot_count, "slot_bytes": self.slot_bytes,
                "header_size": HEADER_SIZE, "slot_header_size": SLOT_HEADER_SIZE,
                "payload_base": HEADER_SIZE + self.slot_count * SLOT_HEADER_SIZE,
                "pixel_format": "RGB888", "pixel_format_id": PIXEL_FORMAT_RGB888, "channels": 3,
                "row_order": "top-to-bottom", "rotation_applied": True, "sequence": p.generation,
                "width": p.last_width, "height": p.last_height, "stride": p.last_width * 3,
                "age_ms": round(max(0, now - p.last_publish_mono_ns) / 1e6, 1) if p.last_publish_mono_ns else None,
                "frames_published": p.published, "stale": (not p.last_publish_mono_ns) or (now - p.last_publish_mono_ns) / 1e6 > self._max_age_ms}

    def stats(self) -> dict:
        now = time.perf_counter_ns()
        return {"transport": "multiprocessing.shared_memory (named mmap)", "slot_count": self.slot_count,
                "slot_bytes": self.slot_bytes, "bytes_per_camera": HEADER_SIZE + self.slot_count * (SLOT_HEADER_SIZE + self.slot_bytes),
                "policy": "latest complete frame, lock-free seqlock, producer overwrites round-robin; readers copy owned frame",
                "cameras": [{"camera_id": p.camera_id, "name": p.name, "sequence": p.generation,
                             "width": p.last_width, "height": p.last_height,
                             "frames_published": p.published, "frame_age_ms": round(max(0, now - p.last_publish_mono_ns) / 1e6, 1) if p.last_publish_mono_ns else None,
                             "overflow": p.overflow, "last_error": p.last_error}
                            for p in list(self._producers.values())]}


def os_pid() -> int:
    import os
    return os.getpid()
