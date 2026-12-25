"""GUI-independent SnapVision runtime core used by the headless gateway.

Extracted from the original Tk dashboard so the installable gateway does not import
tkinter/ImageTk. Contains route-local-IP helper, LAN discovery listener and Device
(video Receiver + control/sensor client state).
"""
from __future__ import annotations

import json
import os
import shutil
import socket
import threading
import time

from PIL import Image

try:  # installed package: snapvision_gateway.*
    from .control_client import ControlClient
    from .receiver import Receiver, parse_args as receiver_args
except ImportError:  # source-tree scripts run from pc/
    from control_client import ControlClient
    from receiver import Receiver, parse_args as receiver_args


def find_adb():
    cand = shutil.which("adb")
    if cand:
        return cand
    local = os.environ.get("LOCALAPPDATA", "")
    p = os.path.join(local, "Android", "Sdk", "platform-tools", "adb.exe")
    return p if os.path.exists(p) else "adb"


def local_ip_for(target):
    """返回操作系统路由到目标手机时实际使用的本机网卡IP；UDP connect 不发包，仅查询路由源地址。"""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect((str(target), 5760))
            ip = s.getsockname()[0]
            return "" if ip.startswith("127.") or ip == "0.0.0.0" else ip
        finally:
            s.close()
    except Exception:
        return ""


class DiscoveryListener(threading.Thread):
    """监听手机端的 SnapVision UDP 发现广播（默认5761），只汇报，不自动添加设备。"""
    def __init__(self, port, callback):
        super().__init__(name="snapvision-discovery", daemon=True)
        self.port = port
        self.callback = callback
        self._stop = threading.Event()
        self._sock = None

    def run(self):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("0.0.0.0", self.port))
            s.settimeout(0.5)
            self._sock = s
        except Exception as e:
            print(f"[discovery] cannot bind UDP {self.port}: {e!r}", flush=True)
            return
        while not self._stop.is_set():
            try:
                data, addr = self._sock.recvfrom(8192)
            except socket.timeout:
                continue
            except Exception:
                if self._stop.is_set():
                    break
                continue
            try:
                msg = json.loads(data.decode("utf-8", "ignore"))
                if msg.get("type") == "snapvision_beacon":
                    self.callback(msg, addr[0])
            except Exception:
                pass

    def stop(self):
        self._stop.set()
        try:
            if self._sock:
                self._sock.close()
        except Exception:
            pass


class Device:
    def __init__(self, cfg, dashboard):
        self.cfg = cfg
        self.id = cfg["id"]
        self.name = cfg["name"]
        self.subtitle = cfg.get("subtitle", "")
        self.adb_serial = cfg["adb"]
        self.ip = cfg["ip"]
        self.video_port = int(cfg["video_port"])
        self.control_port = int(dashboard.control_port)
        self.dashboard = dashboard
        self.lock = threading.RLock()
        self.latest_image: Image.Image | None = None
        self.latest_time = 0.0
        self.latest_time_ns = 0
        self.latest_perf_ns = 0
        self.seen_frame_counter = -1
        self.frame_counter = 0
        self.hello: dict | None = None
        self.sensors_meta: list[dict] = []
        self.ctrl_connected = False
        self.sensor_desired = bool(cfg.get("sensors_default", not dashboard.sensors_off_default))
        self.sensors_enabled = False
        self.active_mask: set[int] = set()
        self.requested_mask: set[int] = set()
        self.failed_mask: set[int] = set()
        # None 表示 PC 许可全部传感器；否则仅许可这些索引（协议 mask）。
        configured_mask = cfg.get("sensors_mask")
        self.selected_mask: set[int] | None = (
            {int(i) for i in configured_mask} if configured_mask is not None else None
        )
        self.row_indices: list[int] = []
        self.latest_values: dict[int, tuple[list, int, int]] = {}
        self.batch_count = 0
        self.event_count = 0
        self.last_batch_wall = 0.0
        self.rate_events = 0.0
        self.rate_batches = 0.0
        self._rate_base = time.perf_counter()
        self._rate_events0 = 0
        self._rate_batches0 = 0
        self.battery: dict | None = None
        self.native_battery: dict | None = None
        self.adb_online = False
        self.stream_paused = False
        self.low_battery_protected = False
        self.thermal_protected = False
        self.thermal_level = 0
        self.last_control_action = ""
        # ---- 自动协商的媒体偏好（"auto" 或手动值）；negotiated 结果来自手机 stream_config ----
        self.stream_caps: dict | None = None
        self.stream_config: dict | None = None
        self.camera_pref = "auto"
        self.fps_pref = "auto"
        self.bitrate_pref = "auto"
        self.resolution_pref = "auto"
        self.auto_budget = int(cfg.get("bitrate", 3000000))
        self.auto_budget_base = self.auto_budget
        self.auto_fps_cap = 30
        self._ctrl_epoch = 0
        self._auto_sent_epoch = -1
        self._config_requested_at = 0.0
        self._config_applied_at = 0.0
        self._adapt_last = None
        self._auto_downgrades = 0
        self.stream_fallback_message = ""
        self.fps_supported = [30]

        # ---- independent UDP video receiver ----
        rargs = receiver_args(["--port", str(self.video_port)])
        self.receiver = Receiver(rargs)
        self.receiver.on_frame = self._on_frame
        self.rx_thread = threading.Thread(target=self.receiver.run, name=f"rx-{self.id}", daemon=True)

        # ---- independent TCP control / sensor metadata channel ----
        self.client = ControlClient(self.ip, self.control_port, on_message=self._on_ctrl,
                                    on_state=self._on_ctrl_state, name=self.id)

    # ---------- worker callbacks ----------
    def _on_frame(self, image, seq, key, pts_us, arrival, wall_ns):
        with self.lock:
            self.latest_image = image
            # Keep existing monotonic float for auto-tune windows; publish high-resolution perf_counter
            # timestamp separately for the raw shm gateway (Windows monotonic_ns can be 15.6ms quantized).
            self.latest_time = time.monotonic()
            self.latest_time_ns = int(self.latest_time * 1e9)
            self.latest_perf_ns = time.perf_counter_ns()
            self.frame_counter += 1

    def _on_ctrl_state(self, connected, detail):
        with self.lock:
            self.ctrl_connected = connected
            if connected:
                self._ctrl_epoch += 1
                self._adapt_last = None
            if not connected:
                self.sensors_enabled = False
                self.active_mask.clear()
                self.latest_values.clear()
        if connected and self.sensor_desired:
            # hello 尚未到时 mask=[] 在固件侧表示“全部”；连接后 PC 主动下发读取许可。
            self.client.set_sensors(True, self.effective_mask())
        elif connected:
            self.client.set_sensors(False)
        if connected:
            self.client.identify(self.dashboard.pc_name)
            # 极少数时序下 hello 可能先于 on_state(connected) 到达；此时在这里补发首次协商。
            with self.lock:
                hello_ready = self.hello is not None
                need_auto = hello_ready and self._auto_sent_epoch != self._ctrl_epoch
                if need_auto:
                    self._auto_sent_epoch = self._ctrl_epoch
            if need_auto:
                self.request_media_config(reset_budget=True, reason="连接后自动协商")

    def _on_ctrl(self, msg):
        typ = msg.get("type")
        with self.lock:
            if typ == "hello":
                self.hello = msg
                self.sensors_meta = msg.get("sensors", [])
                self.stream_paused = bool(msg.get("stream_paused", False))
                self.low_battery_protected = bool(msg.get("low_battery_protected", False))
                self.thermal_protected = bool(msg.get("thermal_protected", False))
                try:
                    self.thermal_level = int(msg.get("thermal_level", 0) or 0)
                except Exception:
                    self.thermal_level = 0
                if isinstance(msg.get("battery"), dict):
                    self.native_battery = dict(msg["battery"])
                print(f"[ctrl:{self.id}] hello device={msg.get('device')} android={msg.get('android')} sensors={len(self.sensors_meta)}", flush=True)
                if self._auto_sent_epoch != self._ctrl_epoch and self.ctrl_connected:
                    self._auto_sent_epoch = self._ctrl_epoch
                    self._config_applied_at = 0.0
                    self._adapt_last = None
                    self.request_media_config(reset_budget=True, reason="连接后自动协商")
            elif typ == "stream_caps":
                previous_cameras = {c.get("facing") for c in (self.stream_caps or {}).get("cameras", [])}
                new_cameras = {c.get("facing") for c in msg.get("cameras", [])}
                removed = previous_cameras - new_cameras
                if self.stream_caps is not None and removed:
                    # 手机实测某镜头不可用后会从能力清单移除；PC 自动改选可用镜头并提示。
                    if self.camera_pref in removed and new_cameras:
                        self.camera_pref = sorted(new_cameras)[0]
                    # 摄像头故障/回退造成的短暂断流不计入网络自适应窗口，避免误降码率。
                    self._config_applied_at = time.monotonic()
                    self._adapt_last = None
                    self.auto_budget = self.auto_budget_base
                    self.auto_fps_cap = 30
                    self._auto_downgrades = 0
                    missing_cn = " / ".join("前置" if c == "front" else "后置" for c in sorted(removed))
                    self.stream_fallback_message = f"手机实测 {missing_cn} 摄像头不可用，已自动切换可用镜头"
                    print(f"[ctrl:{self.id}] CONFIG-FALLBACK {self.stream_fallback_message}", flush=True)
                self.stream_caps = msg
                try:
                    self.fps_supported = sorted({int(f) for f in msg.get("fps", [])}) or [30]
                except Exception:
                    self.fps_supported = [30]
                cams = [c.get("facing") for c in msg.get("cameras", [])]
                print(f"[ctrl:{self.id}] stream_caps cameras={cams} fps={msg.get('fps')} bitrate={msg.get('min_bitrate')}..{msg.get('max_bitrate')}", flush=True)
            elif typ == "stream_config":
                self.stream_config = msg
                if self.fps_pref != "auto":
                    try:
                        if int(self.fps_pref) != int(msg.get("fps", self.fps_pref)):
                            self.fps_pref = int(msg.get("fps"))
                    except Exception:
                        self.fps_pref = "auto"
                self._config_applied_at = time.monotonic()
                self._adapt_last = None
                if msg.get("fallback"):
                    # 手机已自动回退到稳定配置：同步PC选项，避免继续显示失败的请求值。
                    self.camera_pref = msg.get("camera", "auto") if msg.get("camera") in ("front", "back") else "auto"
                    self.fps_pref = "auto"
                    self.bitrate_pref = "auto"
                    self.resolution_pref = "auto"
                    self.auto_fps_cap = 30
                    self.auto_budget = self.auto_budget_base
                    self.stream_fallback_message = f"请求 {msg.get('requested', '')} 不可用，已自动回退：{msg.get('reason', '')}"
                    print(f"[ctrl:{self.id}] CONFIG-FALLBACK {self.stream_fallback_message}", flush=True)
                else:
                    self.stream_fallback_message = ""
                print(f"[ctrl:{self.id}] stream_config camera={msg.get('camera')} {msg.get('width')}x{msg.get('height')} "
                      f"@{msg.get('fps')}fps {msg.get('bitrate')}bps res={msg.get('resolution')} negotiated={msg.get('negotiated')} "
                      f"auto={msg.get('auto_fields')}", flush=True)
            elif typ == "stream_state":
                was_paused = self.stream_paused
                self.stream_paused = bool(msg.get("paused", False))
                self.low_battery_protected = bool(msg.get("low_battery_protected", False))
                self.thermal_protected = bool(msg.get("thermal_protected", False))
                try:
                    self.thermal_level = int(msg.get("thermal_level", 0) or 0)
                except Exception:
                    self.thermal_level = 0
                print(f"[ctrl:{self.id}] stream_state paused={self.stream_paused} disconnected={msg.get('disconnected', False)} active={msg.get('active', False)}", flush=True)
                if was_paused and not self.stream_paused and self.sensor_desired:
                    # 手机会在恢复推流时清空注册；PC按原许可掩码重新启用（全部/自选子集）。
                    self.client.set_sensors(True, self.effective_mask())
            elif typ == "pong":
                if isinstance(msg.get("battery"), dict):
                    self.native_battery = dict(msg["battery"])
            elif typ == "sensors_state":
                self.sensors_enabled = bool(msg.get("enabled"))
                self.active_mask = set(msg.get("active", []))
                self.requested_mask = set(msg.get("requested", []))
                self.failed_mask = set(msg.get("failed", []))
                if not self.sensors_enabled:
                    self.latest_values.clear()
                print(f"[ctrl:{self.id}] sensors_state enabled={self.sensors_enabled} requested={len(self.requested_mask)} active={len(self.active_mask)} failed={sorted(self.failed_mask)}", flush=True)
            elif typ == "sensor_data":
                events = msg.get("events", [])
                self.batch_count += 1
                self.event_count += len(events)
                self.last_batch_wall = time.time()
                for ev in events:
                    if len(ev) >= 4:
                        self.latest_values[int(ev[0])] = (ev[3:], int(ev[1]), int(ev[2]))
                if self.batch_count == 1 or self.batch_count % 100 == 0:
                    print(f"[ctrl:{self.id}] sensor_data batches={self.batch_count} events={self.event_count} distinct={len(self.latest_values)}", flush=True)
        self.dashboard.mark_ui_dirty()

    def toggle_sensors(self):
        with self.lock:
            self.sensor_desired = not self.sensor_desired
            if self.sensor_desired:
                # 大按钮“开”总是恢复为全部传感器；单传感器用清单行点击勾选。
                self.selected_mask = None
            desired = self.sensor_desired
        if desired:
            self.client.set_sensors(True, [])
        else:
            self.client.set_sensors(False)
        print(f"[ctrl:{self.id}] PC requested sensors {'ON(all)' if desired else 'OFF'}", flush=True)
        return desired

    def effective_mask(self) -> list[int]:
        with self.lock:
            if self.selected_mask is None:
                return []
            return sorted(self.selected_mask)

    def toggle_stream(self):
        """PC → 手机控制通道：暂停/恢复摄像头共享（传感器许可与自选掩码保留）。"""
        with self.lock:
            if not self.ctrl_connected:
                self.last_control_action = "控制通道离线，无法暂停或恢复"
                print(f"[ctrl:{self.id}] stream control ignored: control channel offline", flush=True)
                return False
            action = "resume" if self.stream_paused else "pause"
            self.last_control_action = "正在暂停画面…" if action == "pause" else "正在恢复画面…"
        ok = self.client.set_stream(action)
        if ok:
            print(f"[ctrl:{self.id}] PC requested stream action={action}", flush=True)
        return ok

    def request_media_config(self, reset_budget=False, reason=""):
        """发送协商请求：auto字段由手机硬件能力裁决；手动字段原样请求。"""
        with self.lock:
            if not self.ctrl_connected:
                return False
            if reset_budget:
                self.auto_budget = self.auto_budget_base
                self.auto_fps_cap = 30
                self._auto_downgrades = 0
            params = dict(camera=self.camera_pref, fps=self.fps_pref, bitrate=self.bitrate_pref,
                          resolution=self.resolution_pref, prefer_fps=self.auto_fps_cap, max_bitrate=self.auto_budget,
                          host=self.dashboard.local_ip_for(self.ip), video_port=self.video_port)
            self._config_requested_at = time.monotonic()
        ok = self.client.negotiate_stream(**params)
        if ok:
            print(f"[ctrl:{self.id}] PC negotiate ({reason}) camera={self.camera_pref} fps={self.fps_pref} "
                  f"bitrate={self.bitrate_pref} resolution={self.resolution_pref} prefer_fps={self.auto_fps_cap} max_bitrate={self.auto_budget}", flush=True)
        return ok

    def set_media_pref(self, category, value):
        with self.lock:
            if category == "camera":
                if value not in ("front", "back"):
                    return
                self.camera_pref = value
            elif category == "fps":
                self.fps_pref = "auto" if value == "auto" else int(value)
            elif category == "bitrate":
                self.bitrate_pref = "auto" if value == "auto" else int(value)
            elif category == "resolution":
                self.resolution_pref = value if value in ("auto", "1080p", "720p", "540p") else "auto"
            if (category == "bitrate" and value == "auto") or category == "camera":
                self.auto_fps_cap = 30
                self.auto_budget = self.auto_budget_base
                self._auto_downgrades = 0
        self._config_applied_at = 0.0
        self._adapt_last = None
        self.request_media_config(reason=f"PC选择{category}={value}")

    def auto_tune_from_feedback(self, snap, now):
        """闭环自适应：仅在PC处于自动帧率+自动码率模式时，用接收端丢片反馈逐级降低码率/帧率上限。"""
        with self.lock:
            if not self.ctrl_connected or self.stream_paused or self.stream_config is None:
                return
            if self.fps_pref != "auto" or self.bitrate_pref != "auto":
                self._adapt_last = None
                return
            if self._config_applied_at <= 0 or now - self._config_applied_at < 8.0:
                return
            if getattr(snap, "fps", 0) <= 0 or not self.dashboard.__dict__.get("_started_at", 0):
                return
            values = (now, int(snap.fragments_received), int(snap.fragments_missing))
            if self._adapt_last is None:
                self._adapt_last = values
                return
            last_t, last_rx, last_missing = self._adapt_last
            dt = now - last_t
            if dt < 2.5:
                return
            # 新会话/重启后累计计数回落：重建基线。
            if snap.fragments_received < last_rx or snap.fragments_missing < last_missing:
                self._adapt_last = values
                return
            d_rx = snap.fragments_received - last_rx
            d_missing = snap.fragments_missing - last_missing
            self._adapt_last = values
            total = d_rx + d_missing
            if total < 250:
                return
            loss = d_missing / total
            new_budget, new_cap = self.auto_budget, self.auto_fps_cap
            lower_rates = [f for f in self.fps_supported if f < self.auto_fps_cap]
            if loss > 0.015 and (self.auto_budget > 1_500_000 or lower_rates):
                new_budget = max(1_500_000, int(self.auto_budget * 0.70))
                if lower_rates:
                    new_cap = max(lower_rates)
                if new_budget == self.auto_budget and new_cap == self.auto_fps_cap:
                    return
                self.auto_budget, self.auto_fps_cap = new_budget, new_cap
                self._auto_downgrades += 1
                self._config_applied_at = 0.0
                self._adapt_last = None
                print(f"[ctrl:{self.id}] AUTO-TUNE loss={loss*100:.2f}% ({d_missing}/{total}) -> cap fps={new_cap} bitrate_budget={new_budget}", flush=True)
            else:
                return
        self.request_media_config(reason=f"网络丢片{loss*100:.2f}%自动降档")

    def toggle_sensor_index(self, idx: int):
        """PC 界面点击某传感器行：细粒度下发读取掩码；全部取消等价于关闭读取。"""
        with self.lock:
            all_indices = {int(s.get("index", i)) for i, s in enumerate(self.sensors_meta)} or {idx}
            if not self.sensor_desired:
                current = {idx}
                self.sensor_desired = True
            else:
                current = set(all_indices) if self.selected_mask is None else set(self.selected_mask)
                if idx in current:
                    current.discard(idx)
                else:
                    current.add(idx)
            if not current:
                self.sensor_desired = False
                self.selected_mask = None
                desired, mask = False, []
            else:
                self.sensor_desired = True
                self.selected_mask = current
                desired, mask = True, sorted(current)
        if desired:
            self.client.set_sensors(True, mask)
            print(f"[ctrl:{self.id}] PC requested sensors ON subset={mask}", flush=True)
        else:
            self.client.set_sensors(False)
            print(f"[ctrl:{self.id}] PC requested sensors OFF (empty selection)", flush=True)

    def refresh_rates(self):
        now = time.perf_counter()
        with self.lock:
            dt = now - self._rate_base
            if dt >= 1.0:
                self.rate_events = (self.event_count - self._rate_events0) / dt
                self.rate_batches = (self.batch_count - self._rate_batches0) / dt
                self._rate_events0 = self.event_count
                self._rate_batches0 = self.batch_count
                self._rate_base = now

    def start(self):
        self.rx_thread.start()
        self.dashboard.after(350, self._start_ctrl)

    def _start_ctrl(self):
        self.client.start()

    def stop(self):
        self.receiver.stop()
        self.client.stop()
