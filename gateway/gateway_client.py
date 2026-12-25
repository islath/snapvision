"""Small dependency-light Gateway HTTP SDK for other services.

Uses only urllib/json from the standard library. Raw frames optionally use numpy
through RawFrameClient (same-machine shared memory).
"""
from __future__ import annotations

import io
import json
import urllib.error
import urllib.parse
import urllib.request

from PIL import Image

try:
    from .raw_frame_client import RawFrameClient
except ImportError:
    from raw_frame_client import RawFrameClient


class GatewayError(RuntimeError):
    def __init__(self, status: int, message: str):
        super().__init__(f"HTTP {status}: {message}")
        self.status = status
        self.detail = message


class GatewayClient:
    def __init__(self, base_url: str = "http://127.0.0.1:8787", timeout: float = 5.0):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout

    def _get(self, path: str) -> bytes:
        try:
            with urllib.request.urlopen(self.base_url + path, timeout=self.timeout) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            try:
                detail = json.loads(e.read().decode("utf-8", "replace")).get("detail", str(e))
            except Exception:
                detail = str(e)
            raise GatewayError(e.code, detail) from None

    def cameras(self) -> list[dict]:
        return json.loads(self._get("/api/v1/cameras"))["cameras"]

    def health(self) -> dict:
        return json.loads(self._get("/api/v1/health"))

    def camera(self, camera_id: str) -> dict:
        return json.loads(self._get(f"/api/v1/cameras/{urllib.parse.quote(camera_id, safe='')}"))

    def status(self) -> dict:
        return json.loads(self._get("/api/v1/gateway/status"))

    def raw_descriptor(self, camera_id: str) -> dict:
        return json.loads(self._get(f"/api/v1/cameras/{urllib.parse.quote(camera_id, safe='')}/raw"))

    def snapshot_jpeg(self, camera_id: str, allow_stale: bool = False) -> bytes:
        path = f"/api/v1/cameras/{urllib.parse.quote(camera_id, safe='')}/snapshot.jpg"
        if allow_stale:
            path += "?allow_stale=true"
        return self._get(path)

    def snapshot_pil(self, camera_id: str, allow_stale: bool = False) -> Image.Image:
        return Image.open(io.BytesIO(self.snapshot_jpeg(camera_id, allow_stale))).convert("RGB")

    def mjpeg_url(self, camera_id: str) -> str:
        return self.base_url + f"/api/v1/cameras/{urllib.parse.quote(camera_id, safe='')}/stream"

    def open_raw(self, camera_id: str) -> RawFrameClient:
        """Same-machine raw RGB shared-memory consumer; call close()/use with-statement."""
        return RawFrameClient(self.base_url, camera_id)
