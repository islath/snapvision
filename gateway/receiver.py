#!/usr/bin/env python3
"""SnapVision v0.1.3 PC 接收端。

接收 Android 端通过 UDP 发来的 H.264 分片，按帧重组后交给 PyAV（FFmpeg）解码，
用 Tkinter 显示最新一帧，并在标题栏/信息栏打印实时吞吐、丢片与解码耗时。

用法：
    python receiver.py --port 5600
    python receiver.py --headless --duration 10 --save-snapshot capture.png

按 Esc 或 q 退出显示窗口。
"""

from __future__ import annotations

import argparse
import json
import socket
import struct
import sys
import threading
import time
from dataclasses import dataclass, field

import av
from PIL import Image

HEADER = struct.Struct("<IBBHHIqI")  # magic, flags, version, frag_idx, frag_count, frame_seq, pts_us, total
HEADER_SIZE = HEADER.size
MAGIC = 0x31435653  # little-endian bytes "SVC1" (SnapVision camera stream v1)
SUPPORTED_VERSION = 1


@dataclass
class Assembly:
    seq: int
    count: int
    total: int
    key: bool
    pts_us: int
    parts: list[bytes | None]
    got: int = 0
    first_arrival: float = 0.0


@dataclass
class Stats:
    packets: int = 0
    payload_bytes: int = 0
    fragments_received: int = 0
    fragments_missing: int = 0
    frames_complete: int = 0
    frames_incomplete: int = 0
    frames_skipped_until_key: int = 0
    whole_frames_missed: int = 0
    keyframes: int = 0
    decoded_frames: int = 0
    decode_errors: int = 0
    last_decode_ms: float = 0.0
    avg_decode_ms: float = 0.0
    assembly_ms: float = 0.0
    fps: float = 0.0
    mbps: float = 0.0
    started_at: float = field(default_factory=time.perf_counter)


class Receiver:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.stop_event = threading.Event()
        self.sock: socket.socket | None = None
        self.stats = Stats()
        self.meta: dict = {}
        self.session = None
        self.codec: av.CodecContext | None = None
        self.need_key = True
        self.current: Assembly | None = None
        self.last_completed: int | None = None
        self._frame_lock = threading.Lock()
        self._latest: tuple[Image.Image, int, int, float, float] | None = None
        self._rate_start = time.perf_counter()
        self._rate_frames = 0
        self._rate_bytes = 0
        self._last_report = self._rate_start
        self._snapshot_saved = False
        self._last_hello_print = 0.0
        self._lock = threading.Lock()
        self.rotation = 0 if args.rotation == "auto" else int(args.rotation)
        self.last_packet_time = 0.0
        # 可选回调：on_frame(image, seq, key, pts_us, arrival_perf, completion_wall_ns)
        # 仅用于延迟测量等外部诊断；正常接收/显示路径不设置它。
        self.on_frame = None

    # ---------- public API ----------
    def run(self) -> None:
        self._open_socket()
        print(f"[SnapVision] listening on UDP {self.args.bind}:{self.args.port}  (Ctrl+C / --duration to stop)", flush=True)
        try:
            while not self.stop_event.is_set():
                self._poll_once()
                if self.args.duration and time.perf_counter() - self.stats.started_at >= self.args.duration:
                    break
                self._report_if_due()
        except KeyboardInterrupt:
            pass
        finally:
            self._close()
            self._print_final()

    def stop(self) -> None:
        self.stop_event.set()

    def take_latest(self):
        with self._frame_lock:
            item = self._latest
            self._latest = None
            return item

    def snapshot_stats(self) -> Stats:
        with self._lock:
            return Stats(**self.stats.__dict__)

    def snapshot_meta(self) -> dict:
        return dict(self.meta)

    def is_receiving(self) -> bool:
        return (time.perf_counter() - self.last_packet_time) < 1.5

    # ---------- internals ----------
    def _open_socket(self) -> None:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if hasattr(socket, "SO_RCVBUF"):
            try:
                s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 16 * 1024 * 1024)
            except OSError:
                pass
        s.bind((self.args.bind, self.args.port))
        s.settimeout(0.1)
        self.sock = s
        self._rate_start = time.perf_counter()
        self.stats.started_at = self._rate_start
        self._last_report = self._rate_start

    def _close(self) -> None:
        if self.sock is not None:
            try:
                self.sock.close()
            except OSError:
                pass
            self.sock = None

    def _new_codec(self) -> av.CodecContext:
        codec = av.CodecContext.create("h264", "r")
        try:
            codec.thread_count = 1
        except Exception:
            pass
        return codec

    def _reset_stream(self, reason: str) -> None:
        if self.current is not None:
            missing = max(0, self.current.count - self.current.got)
            with self._lock:
                self.stats.fragments_missing += missing
                self.stats.frames_incomplete += 1
        self.current = None
        self.last_completed = None
        self.need_key = True
        self.codec = None
        if self.args.verbose:
            print(f"[SnapVision] stream reset: {reason}", flush=True)

    def _poll_once(self) -> None:
        assert self.sock is not None
        try:
            data, addr = self.sock.recvfrom(65535)
        except socket.timeout:
            return
        except (ConnectionResetError, OSError):
            # Windows 会对之前 sendto 收到 ICMP port unreachable 的 UDP socket 报 WSAECONNRESET，忽略即可。
            return
        if not data:
            return
        now = time.perf_counter()
        self.last_packet_time = now
        if data[0] == 0x7B:  # '{' : JSON hello / metadata
            try:
                meta = json.loads(data.decode("utf-8"))
            except Exception:
                return
            if meta.get("type") == "hello":
                self._on_hello(meta, addr, now)
            return
        if len(data) < HEADER_SIZE:
            return
        magic, flags, version, idx, count, seq, pts_us, total = HEADER.unpack_from(data, 0)
        if magic != MAGIC or version != SUPPORTED_VERSION:
            return
        if count == 0 or idx >= count or total <= 0 or total > 32 * 1024 * 1024:
            return
        payload = data[HEADER_SIZE:]
        with self._lock:
            self.stats.packets += 1
            self.stats.payload_bytes += len(payload)
            self.stats.fragments_received += 1
            self._rate_bytes += len(payload)
        self._on_fragment(flags, idx, count, seq, pts_us, total, payload, now)

    def _on_hello(self, meta: dict, addr, now: float) -> None:
        session = meta.get("session", "legacy")
        reported_rotation = int(meta.get("rotation", 0) or 0) % 360
        if session != self.session:
            self.session = session
            self.meta = meta
            if self.args.rotation == "auto":
                self.rotation = reported_rotation
            self._reset_stream("new sender session")
            print(f"[SnapVision] sender {addr[0]}: {meta.get('device')}  camera={meta.get('camera')}  "
                  f"{meta.get('width')}x{meta.get('height')}@{meta.get('fps')}  rotation={self.rotation}  "
                  f"target={meta.get('bitrate')}bps", flush=True)
        else:
            self.meta = meta
            # 同一编码会话内手机物理方向变化也会每秒更新 hello；无需重启解码器，后续帧立即按新方向显示。
            if self.args.rotation == "auto" and reported_rotation != self.rotation:
                old = self.rotation
                self.rotation = reported_rotation
                print(f"[SnapVision] orientation changed {old}° -> {self.rotation}° (deviceOrientation={meta.get('deviceOrientation', '?')}°, sensorBase={meta.get('sensorRotation', '?')}°)", flush=True)
        self._last_hello_print = now

    def _on_fragment(self, flags: int, idx: int, count: int, seq: int, pts_us: int,
                     total: int, payload: bytes, now: float) -> None:
        key = bool(flags & 0x01)
        # 新推流会话的序号从 0 重新开始（兼容不带 session 字段的早期版本）。
        if seq == 0 and self.last_completed is not None and self.last_completed > 0:
            self._reset_stream("frame sequence restarted")
        cur = self.current
        if cur is None or seq != cur.seq:
            if self.last_completed is not None and seq <= self.last_completed:
                return  # 迟到/重复的旧包
            if cur is not None:
                missing = max(0, cur.count - cur.got)
                with self._lock:
                    self.stats.fragments_missing += missing
                    self.stats.frames_incomplete += 1
                self.need_key = True
            if self.last_completed is not None and seq > self.last_completed + 1:
                gap = seq - self.last_completed - 1
                with self._lock:
                    self.stats.whole_frames_missed += gap
                self.need_key = True
            cur = Assembly(seq=seq, count=count, total=total, key=key, pts_us=pts_us,
                           parts=[None] * count, first_arrival=now)
            self.current = cur
        if cur.parts[idx] is not None:
            return
        cur.parts[idx] = payload
        cur.got += 1
        if cur.got < cur.count:
            return
        self.current = None
        self.last_completed = cur.seq
        assembly_ms = (now - cur.first_arrival) * 1000.0
        if any(p is None for p in cur.parts):
            return
        au = b"".join(cur.parts)  # type: ignore[arg-type]
        if len(au) != cur.total:
            with self._lock:
                self.stats.frames_incomplete += 1
            self.need_key = True
            return
        with self._lock:
            self.stats.frames_complete += 1
            self.stats.assembly_ms = assembly_ms
        if self.need_key and not cur.key:
            with self._lock:
                self.stats.frames_skipped_until_key += 1
            return
        if cur.key:
            with self._lock:
                self.stats.keyframes += 1
            if self.args.verbose:
                print(f"[SnapVision] KEY seq={cur.seq} au={len(au)}B fragments={cur.count} pts_us={cur.pts_us}", flush=True)
        self._decode(au, cur.seq, cur.key, cur.pts_us, now)

    def _decode(self, au: bytes, seq: int, key: bool, pts_us: int, arrival: float) -> None:
        if self.codec is None:
            self.codec = self._new_codec()
        t0 = time.perf_counter()
        try:
            frames = self.codec.decode(av.Packet(au))
        except Exception as exc:
            with self._lock:
                self.stats.decode_errors += 1
            if self.args.verbose:
                print(f"[SnapVision] decode error seq={seq}: {exc}", flush=True)
            self.need_key = True
            self.codec = None
            return
        decode_ms = (time.perf_counter() - t0) * 1000.0
        if not frames:
            return
        self.need_key = False
        now = time.perf_counter()
        for frame in frames:
            try:
                image = frame.to_image()  # RGB
                if self.args.rotate_display and self.rotation in (90, 180, 270):
                    # SENSOR_ORIENTATION 是顺时针旋转角度。
                    if self.rotation == 90:
                        image = image.transpose(Image.Transpose.ROTATE_270)
                    elif self.rotation == 180:
                        image = image.transpose(Image.Transpose.ROTATE_180)
                    else:
                        image = image.transpose(Image.Transpose.ROTATE_90)
                if self.on_frame is not None:
                    try:
                        self.on_frame(image, seq, key, pts_us, arrival, time.time_ns())
                    except Exception as hook_error:
                        if self.args.verbose:
                            print(f"[SnapVision] on_frame hook error: {hook_error}", flush=True)
            except Exception as exc:
                if self.args.verbose:
                    print(f"[SnapVision] frame convert error: {exc}", flush=True)
                continue
            with self._lock:
                s = self.stats
                s.decoded_frames += 1
                s.last_decode_ms = decode_ms
                s.avg_decode_ms = decode_ms if s.decoded_frames == 1 else s.avg_decode_ms * 0.9 + decode_ms * 0.1
                self._rate_frames += 1
            with self._frame_lock:
                self._latest = (image, seq, pts_us, now - t0, arrival)
            if self.args.save_snapshot and not self._snapshot_saved:
                self._snapshot_saved = True
                try:
                    image.save(self.args.save_snapshot)
                    print(f"[SnapVision] saved snapshot {self.args.save_snapshot} ({image.width}x{image.height})", flush=True)
                except Exception as exc:
                    print(f"[SnapVision] snapshot save failed: {exc}", flush=True)

    def _report_if_due(self) -> None:
        now = time.perf_counter()
        if now - self._last_report < 1.0:
            return
        dt = now - self._rate_start
        with self._lock:
            s = self.stats
            if dt > 0:
                s.fps = self._rate_frames / dt
                s.mbps = self._rate_bytes * 8.0 / dt / 1_000_000.0
            self._rate_start = now
            self._rate_frames = 0
            self._rate_bytes = 0
            self._last_report = now
            snap = Stats(**s.__dict__)
        total_frags = snap.fragments_received + snap.fragments_missing
        loss_pct = (snap.fragments_missing * 100.0 / total_frags) if total_frags else 0.0
        res = f"{self.meta.get('width', '?')}x{self.meta.get('height', '?')}@{self.meta.get('fps', '?')}"
        print(
            f"[SnapVision] rx {snap.fps:5.1f} fps  {snap.mbps:5.2f} Mbps  decoded={snap.decoded_frames}  "
            f"keys={snap.keyframes}  frags={snap.fragments_received}  missing_frags={snap.fragments_missing} ({loss_pct:.2f}%)  "
            f"incomplete={snap.frames_incomplete}  decode={snap.avg_decode_ms:.2f}ms  {res}",
            flush=True,
        )

    def _print_final(self) -> None:
        s = self.snapshot_stats()
        elapsed = max(0.001, time.perf_counter() - s.started_at)
        total_frags = s.fragments_received + s.fragments_missing
        loss_pct = (s.fragments_missing * 100.0 / total_frags) if total_frags else 0.0
        print(
            f"[SnapVision] final: elapsed={elapsed:.1f}s packets={s.packets} decoded_frames={s.decoded_frames} "
            f"avg_rx_fps={s.decoded_frames / elapsed:.2f} keyframes={s.keyframes} incomplete_frames={s.frames_incomplete} "
            f"whole_frames_missed={s.whole_frames_missed} missing_fragments={s.fragments_missing} "
            f"fragment_loss={loss_pct:.3f}% decode_errors={s.decode_errors} avg_decode={s.avg_decode_ms:.2f}ms",
            flush=True,
        )


def _run_gui(args: argparse.Namespace, receiver: Receiver) -> None:
    # GUI is intentionally optional: gateway/headless installs need neither tkinter nor a display.
    import tkinter as tk
    from PIL import ImageTk
    root = tk.Tk()
    root.title("SnapVision Receiver v0.1.3")
    root.configure(bg="#091018")
    # 放在屏幕左上角，便于和参考秒表并排或叠放观察。
    root.geometry(f"+{args.window_x}+{args.window_y}")
    info = tk.Label(
        root,
        text="SnapVision Receiver v0.1.3  ·  正在等待 Android 设备推流 …",
        bg="#0f172a",
        fg="#7dd3fc",
        font=("Microsoft YaHei UI", 11, "bold"),
        anchor="w",
        justify="left",
        padx=12,
        pady=8,
    )
    info.pack(fill="x")
    video = tk.Label(root, bg="#000000", bd=0, highlightthickness=0)
    video.pack()
    state = {"photo": None, "closed": False, "last_info": "", "last_info_update": 0.0, "first_frame": True}

    def close(_event=None) -> None:
        if state["closed"]:
            return
        state["closed"] = True
        receiver.stop()
        try:
            root.quit()
            root.destroy()
        except Exception:
            pass

    root.protocol("WM_DELETE_WINDOW", close)
    root.bind("<Escape>", close)
    root.bind("q", close)

    worker = threading.Thread(target=receiver.run, name="SnapVision-Receiver", daemon=True)
    worker.start()

    def tick() -> None:
        if state["closed"]:
            return
        item = receiver.take_latest()
        now = time.perf_counter()
        if item is not None:
            image, seq, pts_us, decode_s, arrival = item
            w, h = image.size
            if args.fit_height and h > args.fit_height:
                scale = args.fit_height / float(h)
                image = image.resize((max(1, round(w * scale)), max(1, round(h * scale))), Image.Resampling.BILINEAR)
            try:
                photo = ImageTk.PhotoImage(image)
                state["photo"] = photo
                video.configure(image=photo)
            except Exception:
                pass
            if state["first_frame"]:
                state["first_frame"] = False
                if args.headless_capture:
                    pass
        if now - state["last_info_update"] >= 0.12:
            state["last_info_update"] = now
            s = receiver.snapshot_stats()
            meta = receiver.snapshot_meta()
            receiving = receiver.is_receiving()
            total_frags = s.fragments_received + s.fragments_missing
            loss_pct = (s.fragments_missing * 100.0 / total_frags) if total_frags else 0.0
            if meta:
                text = (
                    f"{'● LIVE' if receiving else '○ WAIT'}   {meta.get('device', 'Android')} · {meta.get('camera', '?')} cam   "
                    f"{meta.get('width', '?')}×{meta.get('height', '?')} @ {meta.get('fps', '?')}   H.264 baseline   UDP:{args.port}\n"
                    f"RX {s.fps:5.1f} fps   {s.mbps:5.2f} Mbps   decode avg {s.avg_decode_ms:.1f} ms   "
                    f"decoded {s.decoded_frames}   key {s.keyframes}   dropped frames {s.frames_incomplete + s.whole_frames_missed}   "
                    f"fragment loss {loss_pct:.2f}%   rotation {receiver.rotation}°"
                )
            else:
                text = "SnapVision Receiver v0.1.3  ·  正在等待 Android 设备推流 …"
            if text != state["last_info"]:
                state["last_info"] = text
                info.configure(text=text, fg="#7dd3fc" if receiving else "#94a3b8")
        if args.duration and now - s.started_at >= args.duration + 0.2:
            close()
            return
        if not state["closed"]:
            root.after(5, tick)

    try:
        tick()
        root.mainloop()
    finally:
        if not state["closed"]:
            close()
        worker.join(timeout=3.0)


def parse_args(argv=None) -> argparse.Namespace:
    p = argparse.ArgumentParser(description="SnapVision v0.1.3 PC receiver (UDP H.264 → FFmpeg/PyAV → Tk window)")
    p.add_argument("--bind", default="0.0.0.0", help="UDP listen address (default 0.0.0.0)")
    p.add_argument("--port", type=int, default=5600, help="UDP listen port (default 5600)")
    p.add_argument("--headless", action="store_true", help="no display window; print statistics only")
    p.add_argument("--duration", type=float, default=0.0, help="stop after N seconds (0 = unlimited)")
    p.add_argument("--save-snapshot", default="", help="save the first decoded frame as PNG")
    p.add_argument("--rotation", choices=["auto", "0", "90", "180", "270"], default="auto",
                   help="display rotation; auto follows the phone's SENSOR_ORIENTATION (default auto)")
    p.add_argument("--no-rotate-display", dest="rotate_display", action="store_false",
                   help="show the raw landscape encoder buffer without sensor rotation (large landscape preview)")
    p.add_argument("--fit-height", type=int, default=840, help="scale preview to at most this pixel height (0 = original)")
    p.add_argument("--window-x", type=int, default=24, help="preview window X position")
    p.add_argument("--window-y", type=int, default=24, help="preview window Y position")
    p.add_argument("--verbose", action="store_true", help="print hello/key/decode details")
    p.add_argument("--headless-capture", action="store_true", help=argparse.SUPPRESS)
    return p.parse_args(argv)


def main() -> int:
    args = parse_args()
    receiver = Receiver(args)
    # --save-snapshot 可以单独在 GUI 下使用；纯命令行验证建议加 --headless。
    if args.headless:
        receiver.run()
    else:
        try:
            _run_gui(args, receiver)
        except Exception as exc:
            if type(exc).__name__ != "TclError" and not isinstance(exc, ImportError):
                raise
            print(f"[SnapVision] display unavailable: {exc}", file=sys.stderr)
            return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
