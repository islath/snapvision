#!/usr/bin/env python3
"""独立进程消费SnapVision共享内存原始RGB帧的示例/自检工具。"""
from __future__ import annotations

import argparse
import time

try:
    from .raw_frame_client import RawFrameClient
except ImportError:
    from raw_frame_client import RawFrameClient


def main():
    p = argparse.ArgumentParser()
    p.add_argument("camera", nargs="?", default="camera-id")
    p.add_argument("--url", default="http://127.0.0.1:8787")
    p.add_argument("--seconds", type=float, default=0)
    p.add_argument("--timeout", type=float, default=1.0)
    args = p.parse_args()
    with RawFrameClient(args.url, args.camera) as cam:
        print("attached", cam.descriptor, flush=True)
        start = time.monotonic()
        got = last_seq = 0
        ages = []
        while not args.seconds or time.monotonic() - start < args.seconds:
            frame = cam.read(timeout=args.timeout)
            if frame is None:
                print("no fresh frame (offline or stopped)", flush=True)
                continue
            got += 1
            ages.append(frame.age_ms)
            if got == 1 or got % 24 == 0:
                print(f"seq={frame.sequence} shape={frame.rgb.shape} dtype={frame.rgb.dtype} "
                      f"rotation={frame.rotation} age_ms={frame.age_ms:.2f} mean={float(frame.rgb.mean()):.1f}", flush=True)
        elapsed = time.monotonic() - start
        if got and elapsed > 0:
            print(f"received {got} frames in {elapsed:.2f}s = {got/elapsed:.1f} fps; "
                  f"avg age {sum(ages)/len(ages):.2f}ms max {max(ages):.2f}ms", flush=True)


if __name__ == "__main__":
    main()
