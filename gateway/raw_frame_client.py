"""Consumer SDK for SnapVision raw RGB shared memory (same machine only).

Example other service:
    from raw_frame_client import RawFrameClient
    cam = RawFrameClient("http://127.0.0.1:8787", "camera-id")
    try:
        while True:
            frame = cam.read(timeout=1.0)
            if frame is None:
                continue
            rgb = frame.rgb          # numpy uint8 (H,W,3), owned copy, safe to keep
            print(frame.sequence, rgb.shape, frame.age_ms)
    finally:
        cam.close()

Only discover/attach uses HTTP once; frames themselves never traverse HTTP.
"""
from __future__ import annotations

import json
import time
import urllib.request

try:
    from .raw_frame_bus import RawFrame, RawFrameReader
except ImportError:
    from raw_frame_bus import RawFrame, RawFrameReader


class RawFrameClient:
    def __init__(self, base_url: str = "http://127.0.0.1:8787", camera_id: str = "camera-id"):
        self.base_url = base_url.rstrip("/")
        self.camera_id = camera_id
        self.reader: RawFrameReader | None = None
        self.descriptor: dict | None = None
        self._last_refresh = 0.0
        self.refresh()

    def refresh(self) -> bool:
        self._last_refresh = time.monotonic()
        try:
            with urllib.request.urlopen(f"{self.base_url}/api/v1/cameras/{self.camera_id}/raw", timeout=2.0) as r:
                desc = json.load(r)
        except Exception:
            return False
        if not desc.get("available"):
            return False
        if self.reader is not None and self.descriptor and desc.get("name") == self.descriptor.get("name"):
            self.descriptor = desc
            return True
        new_reader = RawFrameReader(desc["name"], expected_size=int(desc["size"]))
        old, self.reader = self.reader, new_reader
        if old is not None:
            old.close()
        self.descriptor = desc
        return True

    def read(self, timeout: float = 0.5, max_age_ms: float | None = 1500.0) -> RawFrame | None:
        if self.reader is None and time.monotonic() - self._last_refresh > 0.25:
            self.refresh()
        if self.reader is None:
            time.sleep(min(timeout, 0.05))
            return None
        frame = self.reader.read(timeout=timeout, max_age_ms=max_age_ms)
        if frame is None and time.monotonic() - self._last_refresh > 0.5:
            # Backend restart creates a new segment with a new pid; hot re-attach.
            try:
                with urllib.request.urlopen(f"{self.base_url}/api/v1/cameras/{self.camera_id}/raw", timeout=0.5) as r:
                    desc = json.load(r)
                if desc.get("name") and (self.descriptor is None or desc["name"] != self.descriptor.get("name")):
                    self.refresh()
            except Exception:
                pass
        return frame

    def close(self):
        if self.reader is not None:
            self.reader.close()
            self.reader = None

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()
