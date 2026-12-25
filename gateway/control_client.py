"""SnapVision PC → Android 的 TCP 控制通道客户端（行分隔 JSON）。

手机 ControlServer 发送 hello(含全部传感器元数据)、sensors_state 与 sensor_data 批量事件。
PC 可随时发送 {"cmd":"sensors","enabled":true,"mask":[...]} 控制读取哪些传感器。
"""
from __future__ import annotations

import json
import socket
import threading
import time


class ControlClient:
    def __init__(self, host: str, port: int = 5760, on_message=None, on_state=None, name: str = ""):
        self.host = host
        self.port = port
        self.name = name or f"{host}:{port}"
        self.on_message = on_message
        self.on_state = on_state
        self._stop = threading.Event()
        self._sock: socket.socket | None = None
        self._send_lock = threading.Lock()
        self._thread: threading.Thread | None = None

    def start(self):
        self._thread = threading.Thread(target=self._run, name=f"ctrl-{self.name}", daemon=True)
        self._thread.start()

    def stop(self):
        self._stop.set()
        try:
            if self._sock is not None:
                self._sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            if self._sock is not None:
                self._sock.close()
        except OSError:
            pass

    def _emit_state(self, connected: bool, detail: str = ""):
        if self.on_state:
            try:
                self.on_state(connected, detail)
            except Exception:
                pass

    def _run(self):
        while not self._stop.is_set():
            sock = None
            try:
                sock = socket.create_connection((self.host, self.port), timeout=1.5)
                # 读写都有超时：手机断电/TCP半开时，UI线程调用 send() 最多阻塞0.75s，
                # 接收线程靠短超时及时发现连接失效或继续轮询；不会无限挂起Tk主循环。
                sock.settimeout(0.75)
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                self._sock = sock
                self._emit_state(True, "connected")
                buf = b""
                last_probe = time.monotonic()
                while not self._stop.is_set():
                    # 高频传感器数据会让recv持续有数据、永不触发timeout；因此心跳检查放在循环顶部。
                    # 手机还会在pong中附带自身电量，Web版无需ADB即可显示。
                    if time.monotonic() - last_probe >= 1.5:
                        if not self.ping():
                            break
                        last_probe = time.monotonic()
                    try:
                        data = sock.recv(65536)
                    except socket.timeout:
                        continue
                    if not data:
                        break
                    buf += data
                    while b"\n" in buf:
                        line, buf = buf.split(b"\n", 1)
                        if not line.strip():
                            continue
                        try:
                            msg = json.loads(line.decode("utf-8"))
                        except Exception:
                            continue
                        if self.on_message:
                            try:
                                self.on_message(msg)
                            except Exception:
                                pass
            except (OSError, TimeoutError):
                pass
            finally:
                self._sock = None
                try:
                    if sock is not None:
                        sock.close()
                except OSError:
                    pass
                self._emit_state(False, "disconnected")
            # 未连接时 1s 重试；已连接断开后快速重试。
            self._stop.wait(1.0)

    def send(self, obj: dict) -> bool:
        sock = self._sock
        if sock is None:
            return False
        payload = (json.dumps(obj, separators=(",", ":"), ensure_ascii=False) + "\n").encode("utf-8")
        try:
            with self._send_lock:
                sock.sendall(payload)
            return True
        except OSError:
            self._emit_state(False, "send failed")
            try:
                sock.close()
            except OSError:
                pass
            return False

    def set_sensors(self, enabled: bool, indices: list[int] | None = None) -> bool:
        cmd = {"cmd": "sensors", "enabled": bool(enabled)}
        if enabled:
            cmd["mask"] = list(indices or [])
        return self.send(cmd)

    def identify(self, name: str) -> bool:
        """告诉手机当前连接的电脑显示名，用于手机端“已连接 xxx”标题。"""
        return self.send({"cmd": "identify", "name": name})

    def set_stream(self, action: str) -> bool:
        """PC 远程控制摄像头共享：pause / resume / status。暂停时手机保留控制 TCP。"""
        return self.send({"cmd": "stream", "action": action})

    def negotiate_stream(self, **params) -> bool:
        """下发媒体配置/协商请求；未填或为 auto 的字段由手机按硬件能力自动选择。"""
        cmd = {"cmd": "stream", "action": "negotiate"}
        cmd.update({k: v for k, v in params.items() if v is not None})
        return self.send(cmd)

    def stream_status(self) -> bool:
        return self.send({"cmd": "stream", "action": "status"})

    def ping(self) -> bool:
        return self.send({"cmd": "ping"})
