"""Cross-platform smoke tests for the raw RGB shared-memory transport."""
from __future__ import annotations

import threading
import time
import unittest
from types import SimpleNamespace

import numpy as np
from PIL import Image

from snapvision_gateway.raw_frame_bus import RawFrameBus, RawFrameReader


class FakeDevice:
    def __init__(self, camera_id="test-cam"):
        self.id = camera_id
        self.lock = threading.RLock()
        self.frame_counter = 0
        self.latest_image = None
        self.latest_perf_ns = 0
        self.receiver = SimpleNamespace(meta={"rotation": 90})

    def publish(self, rgb: np.ndarray):
        with self.lock:
            self.latest_image = Image.fromarray(rgb, mode="RGB")
            self.latest_perf_ns = time.perf_counter_ns()
            self.frame_counter += 1


class RawSharedMemoryTest(unittest.TestCase):
    def setUp(self):
        self.device = FakeDevice()
        self.hub = SimpleNamespace(devices=[self.device])
        self.bus = RawFrameBus(self.hub, slot_count=4)
        self.bus.start()
        self.reader = None

    def tearDown(self):
        if self.reader is not None:
            self.reader.close()
        self.bus.stop()

    def wait_descriptor(self, min_generation=1, timeout=2.0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            info = self.bus.describe(self.device.id)
            if info and info["sequence"] >= min_generation:
                return info
            time.sleep(0.005)
        self.fail("raw shm publisher did not publish in time")

    def test_roundtrip_latest_complete_rgb(self):
        first = np.zeros((72, 128, 3), dtype=np.uint8)
        first[:, :, 0] = 17
        first[:, :, 1] = 201
        first[:, :, 2] = 33
        self.device.publish(first)
        desc = self.wait_descriptor()
        self.assertEqual(desc["pixel_format"], "RGB888")
        self.assertEqual((desc["width"], desc["height"], desc["stride"]), (128, 72, 384))
        self.reader = RawFrameReader(desc["name"], expected_size=desc["size"])
        frame = self.reader.read(timeout=1.0)
        self.assertIsNotNone(frame)
        self.assertEqual(frame.rgb.shape, (72, 128, 3))
        self.assertEqual(frame.rgb.dtype, np.uint8)
        np.testing.assert_array_equal(frame.rgb, first)
        self.assertEqual(frame.rotation, 90)
        seq1 = frame.sequence

        # Consumer blocks for a newer generation instead of duplicating cached frames.
        self.assertIsNone(self.reader.read(timeout=0.06))
        second = np.full((72, 128, 3), 222, dtype=np.uint8)
        second[:, :40, 2] = 7
        self.device.publish(second)
        frame2 = self.reader.read(timeout=1.0)
        self.assertIsNotNone(frame2)
        self.assertGreater(frame2.sequence, seq1)
        np.testing.assert_array_equal(frame2.rgb, second)
        self.assertGreaterEqual(frame2.age_ms, 0.0)
        self.assertEqual(self.bus.stats()["cameras"][0]["overflow"], 0)

    def test_snapshot_polling_can_repeat_latest(self):
        raw = np.arange(32 * 24 * 3, dtype=np.uint8).reshape(32, 24, 3)
        self.device.publish(raw)
        desc = self.wait_descriptor()
        self.reader = RawFrameReader(desc["name"])
        a = self.reader.read(timeout=1.0, new_only=False)
        b = self.reader.read(timeout=1.0, new_only=False)
        self.assertEqual(a.sequence, b.sequence)
        np.testing.assert_array_equal(a.rgb, raw)


if __name__ == "__main__":
    unittest.main()
