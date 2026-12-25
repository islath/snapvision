#!/usr/bin/env python3
"""SnapVision Web Control Center backend (FastAPI).

GUI-free gateway_core provides Device/Receiver/ControlClient/Discovery. The same code is
installable as the cross-platform `snapvision-gateway` package (python -m snapvision_gateway).
"""
from __future__ import annotations

import argparse
import asyncio
import json
import math
import os
import re
import socket
import sys
import threading
import time
import webbrowser
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

from fastapi import FastAPI, HTTPException
from fastapi.responses import FileResponse, JSONResponse, Response, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

try:  # installed package: snapvision_gateway.*
    from .gateway_core import Device, DiscoveryListener, local_ip_for
    from .frame_gateway import FrameGateway
except ImportError:  # source tree: python gateway/web_server.py
    from gateway_core import Device, DiscoveryListener, local_ip_for
    from frame_gateway import FrameGateway

ROOT = Path(__file__).resolve().parent
WEB = ROOT / "web"
GATEWAY_VERSION = "0.9.0"


class WebHub:
    """Non-UI facade implementing exactly the hooks Device expects from Dashboard."""

    def __init__(self, config_path: str):
        self.config_path = config_path
        self.config = json.load(open(config_path, encoding="utf-8"))
        self.control_port = int(self.config.get("control_port", 5760))
        self.discovery_port = int(self.config.get("discovery_port", 5761))
        self.sensors_off_default = False
        try:
            self.pc_name = (socket.gethostname() or "").strip()
        except Exception:
            self.pc_name = ""
        self.devices: list[Device] = []
        self.lock = threading.RLock()
        self.discovered: dict[str, dict] = {}
        self.discovery_lock = threading.Lock()
        self.stop_event = threading.Event()
        first_ip = self.config.get("devices", [{}])[0].get("ip", "") if self.config.get("devices") else ""
        configured = str(self.config.get("host", "") or "").strip()
        self.host = local_ip_for(first_ip or "8.8.8.8") or (configured if configured.lower() != "auto" else "")
        self.discovery_listener: DiscoveryListener | None = None
        self.gateway: FrameGateway | None = None
        for cfg in self.config.get("devices", []):
            dev = Device(cfg, self)
            self.devices.append(dev)
        self.monitor_thread = threading.Thread(target=self._monitor_loop, name="web-monitor", daemon=True)

    # Device hooks
    def after(self, ms, fn):
        timer = threading.Timer(max(0.0, ms / 1000.0), fn)
        timer.daemon = True
        timer.start()

    def mark_ui_dirty(self):
        pass

    def local_ip_for(self, target_ip):
        return local_ip_for(target_ip) or self.host

    def start(self):
        for dev in self.devices:
            dev.start()
        self.discovery_listener = DiscoveryListener(self.discovery_port, self._on_discovery)
        self.discovery_listener.start()
        self.monitor_thread.start()
        print(f"[web-hub] serving {len(self.devices)} paired device(s); PC={self.host} ({self.pc_name}); discovery UDP {self.discovery_port}", flush=True)

    def stop(self):
        self.stop_event.set()
        if self.discovery_listener:
            self.discovery_listener.stop()
        for dev in self.devices:
            try:
                dev.stop()
            except Exception:
                pass

    def _monitor_loop(self):
        while not self.stop_event.is_set():
            # Device auto-tune/rate windows use time.monotonic(); keep one clock domain.
            now = time.monotonic()
            for dev in list(self.devices):
                try:
                    dev.refresh_rates()
                    snap = dev.receiver.snapshot_stats()
                    dev.auto_tune_from_feedback(snap, now)
                    self._ensure_core_profile(dev)
                except Exception as e:
                    print(f"[web-hub] monitor {dev.id}: {e!r}", flush=True)
            self.stop_event.wait(0.30)

    CORE_SENSOR_TYPES = (1, 4, 2, 5, 8, 6, 9, 15)  # accel, gyro, mag, light, proximity, pressure, gravity, game rotation

    @classmethod
    def _core_mask_from_meta(cls, meta):
        picked = set()
        for want in cls.CORE_SENSOR_TYPES:
            for i, s in enumerate(meta):
                if int(s.get("type", -1)) == want:
                    picked.add(int(s.get("index", i)))
                    break
        return sorted(picked)

    def _persist_config(self):
        with self.lock:
            tmp = self.config_path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self.config, f, ensure_ascii=False, indent=2)
                f.write("\n")
            os.replace(tmp, self.config_path)

    def _ensure_core_profile(self, dev: Device):
        """旧版App/旧自动添加条目没有掩码时，收到hello元数据后迁移到低开销核心模板。"""
        if not dev.cfg.get("auto_discovered") or dev.cfg.get("sensors_mask"):
            return
        with dev.lock:
            meta = list(dev.sensors_meta)
            connected = dev.ctrl_connected
        if not meta or not connected:
            return
        mask = self._core_mask_from_meta(meta)
        if not mask:
            return
        with dev.lock:
            if dev.cfg.get("sensors_mask"):
                return
            dev.cfg["sensors_mask"] = mask
            dev.cfg["sensors_profile"] = "core"
            dev.cfg["sensors_default"] = True
            dev.cfg.pop("auto_core_pending", None)
            dev.selected_mask = set(mask)
            dev.sensor_desired = True
        self._persist_config()
        if connected:
            dev.client.set_sensors(True, mask)
        print(f"[web-hub] {dev.id}: core telemetry profile -> indices {mask} ({len(mask)}/{len(meta)} sensors)", flush=True)

    def _on_discovery(self, msg, source_ip):
        did = str(msg.get("device_id", "")).strip()
        if not did:
            return
        with self.discovery_lock:
            new = did not in self.discovered
            self.discovered[did] = dict(msg, ip=source_ip, last_seen=time.monotonic())
        if new:
            print(f"[discovery] {msg.get('name')} at {source_ip} id={did} video_hint={msg.get('video_port')}", flush=True)

    def _known_device(self, info) -> Device | None:
        for dev in self.devices:
            if dev.ip == info.get("ip"):
                return dev
            if dev.cfg.get("device_id") and dev.cfg.get("device_id") == info.get("device_id"):
                return dev
        return None

    def _discovered_snapshot(self) -> list[dict]:
        now = time.monotonic()
        with self.discovery_lock:
            items = [dict(v) for v in self.discovered.values() if now - v.get("last_seen", 0) <= 5.0]
        items.sort(key=lambda v: (v.get("name", ""), v.get("ip", "")))
        out = []
        for info in items:
            dev = self._known_device(info)
            if dev is None:
                status = "new"
            elif dev.ctrl_connected and time.monotonic() - (dev.latest_time or 0) < 2.0:
                status = "connected"
            elif dev.ctrl_connected:
                status = "linked"
            else:
                status = "paired"
            info["status"] = status
            info["device_ref"] = dev.id if dev else None
            out.append(info)
        return out

    def add_device(self, device_key: str) -> Device:
        with self.discovery_lock:
            info = dict(self.discovered.get(device_key, {}))
        if not info:
            raise HTTPException(404, "设备广播已过期，请确认手机仍打开 SnapVision")
        if self._known_device(info):
            raise HTTPException(409, "设备已经添加")
        used = {d.video_port for d in self.devices}
        assigned = next((p for p in range(5601, 5700) if p not in used), None)
        if assigned is None:
            raise HTTPException(507, "没有可分配的视频端口")
        model_slug = re.sub(r"[^a-z0-9]+", "_", str(info.get("model", "phone")).lower()).strip("_") or "phone"
        base_id = model_slug[:18]
        dev_id, n = base_id, 2
        while any(d.id == dev_id for d in self.devices):
            dev_id = f"{base_id}_{n}"
            n += 1
        core_mask = []
        try:
            core_mask = sorted({int(x) for x in info.get("core_sensor_mask", []) if int(x) >= 0})
        except Exception:
            core_mask = []
        entry = {
            "id": dev_id, "name": str(info.get("name", "Android 手机")),
            "subtitle": f"自动发现 · Android {info.get('android', '?')}",
            "device_id": info.get("device_id", ""), "adb": "", "ip": info.get("ip", ""),
            "video_port": assigned, "bitrate": 3000000,
            "facing": info.get("facing") if info.get("facing") in ("front", "back") else "back",
            "sensors_default": bool(core_mask), "tcpip": False, "auto_discovered": True,
        }
        if core_mask:
            entry["sensors_mask"] = core_mask
            entry["sensors_profile"] = "core"
        else:
            entry["auto_core_pending"] = True
        with self.lock:
            self.config.setdefault("devices", []).append(entry)
        self._persist_config()
        dev = Device(entry, self)
        with self.lock:
            self.devices.append(dev)
        dev.start()
        print(f"[discovery] ADDED {dev_id} {entry['name']} {entry['ip']} -> UDP {assigned}; persisted", flush=True)
        return dev

    def snapshot(self) -> dict:
        now = time.monotonic()
        devices = []
        for dev in list(self.devices):
            with dev.lock:
                hello = dict(dev.hello) if dev.hello else None
                meta = list(dev.sensors_meta)
                values = {k: (list(v[0]), v[1], v[2]) for k, v in dev.latest_values.items()}
                latest_age = now - dev.latest_time if dev.latest_time else 1e9
                ctrl = dev.ctrl_connected
                enabled = dev.sensors_enabled
                active = set(dev.active_mask)
                failed = set(dev.failed_mask)
                desired = dev.sensor_desired
                selected = None if dev.selected_mask is None else set(dev.selected_mask)
                battery = dict(dev.native_battery) if dev.native_battery else None
                rate_events = dev.rate_events
                batch_count = dev.batch_count
                stream_paused = dev.stream_paused
                low_battery_protected = bool(dev.low_battery_protected)
                thermal_protected = bool(dev.thermal_protected)
                thermal_level = int(dev.thermal_level or 0)
                stream_cfg = dict(dev.stream_config) if dev.stream_config else None
                caps = dict(dev.stream_caps) if dev.stream_caps else None
                camera_pref, fps_pref, bitrate_pref, resolution_pref = dev.camera_pref, dev.fps_pref, dev.bitrate_pref, dev.resolution_pref
                fps_supported = list(dev.fps_supported)
                downgrades = dev._auto_downgrades
                fallback_message = dev.stream_fallback_message
                image_available = dev.latest_image is not None
            live = latest_age < 1.5 and image_available
            low_stopped = (not live) and (low_battery_protected or (bool(battery) and battery.get("level", 100) < 20 and not ctrl))
            paused_now = stream_paused and not low_stopped
            offline = (not ctrl) and (not live) and not paused_now and not low_stopped
            if low_stopped or (low_battery_protected and not live):
                state = "low_battery"
            elif thermal_protected and not live:
                state = "thermal"
            elif paused_now:
                state = "paused"
            elif offline:
                state = "offline"
            elif live:
                state = "live"
            else:
                state = "waiting"
            snap = dev.receiver.snapshot_stats()
            rmeta = dev.receiver.meta if isinstance(dev.receiver.meta, dict) else {}
            rows = []
            for i, s in enumerate(meta):
                idx = int(s.get("index", i))
                pc_selected = desired and (selected is None or idx in selected)
                row = {"index": idx, "name": str(s.get("name", "?")),
                       "vendor": str(s.get("vendor", "")), "type": int(s.get("type", 0) or 0),
                       "selected": bool(pc_selected)}
                if not ctrl:
                    row.update(status="offline", values=[])
                elif pc_selected and enabled and idx in active and idx in values:
                    vals, acc, ts = values[idx]
                    clean = [float(v) if isinstance(v, (int, float)) and math.isfinite(float(v)) else None for v in vals]
                    row.update(status="value", values=clean, accuracy=int(acc))
                elif pc_selected and idx in failed:
                    row.update(status="failed", values=[])
                elif pc_selected and enabled and idx in active:
                    row.update(status="pending", values=[])
                elif pc_selected and enabled:
                    row.update(status="pending", values=[])
                else:
                    row.update(status="off", values=[])
                rows.append(row)
            controls_ok = ctrl and not offline
            devices.append({
                "id": dev.id, "name": dev.name, "subtitle": dev.subtitle, "ip": dev.ip,
                "video_port": dev.video_port,
                "state": state, "live": live, "ctrl_connected": ctrl, "stream_paused": paused_now,
                "low_battery_stopped": low_stopped, "video_url": f"/api/devices/{dev.id}/video",
                "low_battery_protected": low_battery_protected, "thermal_protected": thermal_protected,
                "thermal_level": thermal_level,
                "hello": {"device": hello.get("device") if hello else dev.name,
                          "android": hello.get("android") if hello else None},
                "video": {"fps": round(float(snap.fps), 1), "mbps": round(float(snap.mbps), 2),
                          "decode_ms": round(float(snap.avg_decode_ms), 2),
                          "dropped": int(snap.frames_incomplete + snap.whole_frames_missed),
                          "missing_fragments": int(snap.fragments_missing),
                          "decoded": int(snap.decoded_frames),
                          "rotation": int(rmeta.get("rotation", 0) or 0),
                          "width": rmeta.get("width"), "height": rmeta.get("height"),
                          "target_fps": rmeta.get("fps"), "age": round(float(latest_age), 3),
                          "has_image": bool(image_available)},
                "battery": ({"level": battery["level"], "status": battery["status"],
                             "temperature": round(battery["temperature"] / 10.0, 1) if battery["temperature"] > 0 else None,
                             "ac": battery.get("ac", False), "usb": battery.get("usb", False), "online": True}
                            if battery else {"online": False}),
                "sensors": {"desired": desired, "enabled": enabled, "active": len(active), "failed": sorted(failed),
                            "registered": len(active), "total": len(meta), "events_per_sec": round(rate_events, 1),
                            "batches": batch_count, "rows": rows,
                            "selected_count": len(meta) if selected is None else len(selected),
                            "mode": "all" if selected is None else "subset"},
                "media": {"caps": caps, "config": stream_cfg, "camera_pref": camera_pref,
                          "fps_pref": fps_pref, "bitrate_pref": bitrate_pref, "resolution_pref": resolution_pref,
                          "fps_supported": fps_supported, "downgrades": downgrades,
                          "fallback_message": fallback_message},
                "controls_available": bool(controls_ok),
            })
        return {"ok": True, "pc_name": self.pc_name or "PC", "pc_host": self.host,
                "control_port": self.control_port, "discovery_port": self.discovery_port,
                "time": time.time(), "devices": devices, "discovered": self._discovered_snapshot()}


class ToggleBody(BaseModel):
    pass


class MediaBody(BaseModel):
    category: str
    value: Any


def create_app(config_path: str, cors_origins: list[str] | None = None) -> FastAPI:
    state: dict[str, WebHub] = {}

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        hub = WebHub(config_path)
        state["hub"] = hub
        hub.start()
        gateway = FrameGateway(hub)
        hub.gateway = gateway
        await gateway.start()
        try:
            yield
        finally:
            await gateway.stop()
            hub.stop()

    allowed_origins = [x.strip() for x in (cors_origins or []) if x.strip()]
    app = FastAPI(title="SnapVision Web Control Center", version=GATEWAY_VERSION, lifespan=lifespan)
    app.mount("/static", StaticFiles(directory=str(WEB)), name="static")

    @app.middleware("http")
    async def gateway_readonly_cors(request, call_next):
        """仅当显式配置白名单时给只读 /api/v1 增加CORS；默认不向任意网页开放本机相机。"""
        path = request.url.path
        read_only = path.startswith("/api/v1/")
        origin = request.headers.get("origin")
        allowed = bool(origin) and ("*" in allowed_origins or origin in allowed_origins)
        if read_only and request.method == "OPTIONS" and allowed:
            return Response(status_code=204, headers={
                "Access-Control-Allow-Origin": origin,
                "Access-Control-Allow-Methods": "GET, OPTIONS",
                "Access-Control-Allow-Headers": "Content-Type, Authorization", "Vary": "Origin"})
        response = await call_next(request)
        if read_only and request.method == "GET" and allowed:
            response.headers["Access-Control-Allow-Origin"] = origin
            response.headers["Vary"] = "Origin"
        return response

    def hub() -> WebHub:
        return state["hub"]

    def device(device_id: str) -> Device:
        for d in hub().devices:
            if d.id == device_id:
                return d
        raise HTTPException(404, "设备不存在")

    @app.get("/")
    async def index():
        return FileResponse(WEB / "index.html", headers={"Cache-Control": "no-store"})

    @app.get("/api/state")
    async def api_state():
        return JSONResponse(hub().snapshot(), headers={"Cache-Control": "no-store"})

    @app.get("/api/devices/{device_id}/video")
    async def video(device_id: str):
        """浏览器/旧客户端兼容别名；和网关共用一份JPEG缓存，不再每个连接重复编码。"""
        dev = device(device_id)
        return StreamingResponse(hub().gateway.mjpeg(dev.id), media_type="multipart/x-mixed-replace; boundary=frame",
                                 headers={"Cache-Control": "no-store, no-cache, must-revalidate"})

    # ---------- Local Media Gateway API v1 ----------
    # Read-only camera/frame API intended for other local services. Browser control routes stay under /api.
    @app.get("/api/v1/cameras")
    async def gateway_cameras():
        gw = hub().gateway
        snap = hub().snapshot()
        cameras = []
        for d in snap["devices"]:
            gs = gw.stats(d["id"])
            src_w, src_h = d["video"].get("width") or 0, d["video"].get("height") or 0
            rot = int(d["video"].get("rotation", 0) or 0)
            display_w, display_h = (src_h, src_w) if rot in (90, 270) else (src_w, src_h)
            cameras.append({
                "id": d["id"], "name": d["name"], "state": d["state"],
                "online": d["ctrl_connected"], "streaming": d["state"] == "live",
                "width": gs.get("width") or display_w, "height": gs.get("height") or display_h,
                "source_width": src_w, "source_height": src_h,
                "rotation": rot, "fps": d["video"].get("fps", 0),
                "codec": "mjpeg/jpeg", "frame_sequence": gs.get("sequence", 0),
                "frame_age_ms": gs.get("age_ms"),
                "urls": {"snapshot": f"/api/v1/cameras/{d['id']}/snapshot.jpg",
                         "mjpeg": f"/api/v1/cameras/{d['id']}/stream",
                         "raw_shared_memory": f"/api/v1/cameras/{d['id']}/raw"},
            })
        return JSONResponse({"ok": True, "service": "SnapVision Media Gateway", "api_version": "v1",
                             "time": time.time(), "cameras": cameras}, headers={"Cache-Control": "no-store"})

    @app.get("/api/v1/health")
    async def gateway_health():
        return {"ok": True, "service": "SnapVision Media Gateway", "version": GATEWAY_VERSION, "api_version": "v1",
                "platform": sys.platform, "devices": len(hub().devices), "gateway_started": hub().gateway is not None}

    @app.get("/api/v1/cameras/{device_id}")
    async def gateway_camera(device_id: str):
        dev = device(device_id)
        gw = hub().gateway
        snap = hub().snapshot()
        d = next(x for x in snap["devices"] if x["id"] == dev.id)
        return {"ok": True, "id": dev.id, "name": d["name"], "state": d["state"],
                "online": d["ctrl_connected"], "streaming": d["state"] == "live",
                "video": {"width": d["video"].get("width"), "height": d["video"].get("height"),
                          "rotation": d["video"].get("rotation", 0), "fps": d["video"].get("fps", 0),
                          "decode_ms": d["video"].get("decode_ms", 0)},
                "gateway": gw.stats(dev.id),
                "urls": {"snapshot": f"/api/v1/cameras/{dev.id}/snapshot.jpg",
                         "mjpeg": f"/api/v1/cameras/{dev.id}/stream",
                         "raw_shared_memory": f"/api/v1/cameras/{dev.id}/raw"}}

    @app.get("/api/v1/cameras/{device_id}/raw")
    async def gateway_raw_descriptor(device_id: str):
        """同机服务的原始RGB共享内存描述符；通过后在独立进程attach，不经过HTTP/JPEG。"""
        dev = device(device_id)
        info = hub().gateway.raw.describe(dev.id)
        if info is None:
            raise HTTPException(503, "raw shared-memory segment is not ready yet")
        return {"ok": True, "camera_id": dev.id, "endianness": "little", **info}

    @app.get("/api/v1/cameras/{device_id}/snapshot.jpg")
    @app.get("/api/devices/{device_id}/snapshot.jpg")
    async def gateway_snapshot(device_id: str, allow_stale: bool = False):
        dev = device(device_id)
        st = await hub().gateway.snapshot_jpeg(dev.id, allow_stale=allow_stale)
        if st is None:
            raise HTTPException(503, "camera has no fresh frame")
        age_ms = max(0, int((time.monotonic() - st.captured_at) * 1000))
        return Response(content=st.jpeg, media_type="image/jpeg", headers={
            "Cache-Control": "no-store, no-cache, must-revalidate",
            "X-SnapVision-Seq": str(st.seq), "X-SnapVision-Age-Ms": str(age_ms),
            "X-SnapVision-Width": str(st.width), "X-SnapVision-Height": str(st.height),
            "X-SnapVision-Rotation": str(st.rotation)})

    @app.get("/api/v1/cameras/{device_id}/stream")
    async def gateway_stream(device_id: str):
        dev = device(device_id)
        return StreamingResponse(hub().gateway.mjpeg(dev.id), media_type="multipart/x-mixed-replace; boundary=frame",
                                 headers={"Cache-Control": "no-store, no-cache, must-revalidate"})

    @app.get("/api/v1/gateway/status")
    async def gateway_status():
        return {"ok": True, "service": "SnapVision Media Gateway", "api_version": "v1", **hub().gateway.stats()}

    @app.post("/api/devices/{device_id}/stream/toggle")
    async def toggle_stream(device_id: str):
        dev = device(device_id)
        if not dev.ctrl_connected:
            raise HTTPException(409, "设备离线，无法控制")
        ok = dev.toggle_stream()
        if not ok:
            raise HTTPException(503, "控制指令未送达")
        return {"ok": True}

    @app.delete("/api/devices/{device_id}")
    async def remove_device(device_id: str):
        hub_ = hub()
        dev = device(device_id)
        # 先礼貌暂停仍在线的手机，再断开本机控制与收流，避免手机继续向无人监听的端口发送。
        if dev.ctrl_connected:
            try:
                dev.client.set_stream("pause")
                await asyncio.sleep(0.12)
            except Exception:
                pass
        with hub_.lock:
            if dev in hub_.devices:
                hub_.devices.remove(dev)
        hub_.config["devices"] = [d for d in hub_.config.get("devices", []) if d.get("id") != device_id]
        tmp = hub_.config_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(hub_.config, f, ensure_ascii=False, indent=2)
            f.write("\n")
        os.replace(tmp, hub_.config_path)
        try:
            dev.stop()
        except Exception:
            pass
        print(f"[web-hub] REMOVED {device_id}; config persisted", flush=True)
        return {"ok": True}

    @app.post("/api/devices/{device_id}/sensors/toggle")
    async def toggle_sensors(device_id: str):
        dev = device(device_id)
        if not dev.ctrl_connected:
            raise HTTPException(409, "设备离线，无法控制")
        desired = dev.toggle_sensors()
        return {"ok": True, "desired": desired}

    @app.post("/api/devices/{device_id}/sensors/row/{idx}")
    async def toggle_row(device_id: str, idx: int):
        dev = device(device_id)
        if not dev.ctrl_connected:
            raise HTTPException(409, "设备离线，无法控制")
        with dev.lock:
            known = {int(s.get("index", i)) for i, s in enumerate(dev.sensors_meta)}
        if idx not in known:
            raise HTTPException(404, "传感器索引不存在")
        dev.toggle_sensor_index(idx)
        return {"ok": True}

    @app.post("/api/devices/{device_id}/media")
    async def media(device_id: str, body: MediaBody):
        dev = device(device_id)
        if not dev.ctrl_connected:
            raise HTTPException(409, "设备离线，无法控制")
        cat, value = body.category, body.value
        if cat not in ("camera", "fps", "bitrate", "resolution"):
            raise HTTPException(400, "不支持的媒体选项")
        if cat == "camera" and value not in ("front", "back"):
            raise HTTPException(400, "摄像头参数错误")
        if cat in ("fps", "bitrate") and value != "auto":
            try:
                value = int(value)
            except Exception:
                raise HTTPException(400, "数值参数错误")
        if cat == "resolution" and value not in ("auto", "1080p", "720p", "540p"):
            raise HTTPException(400, "画质参数错误")
        dev.set_media_pref(cat, value)
        return {"ok": True}

    @app.post("/api/discover/{device_key}/add")
    async def add_discovered(device_key: str):
        dev = hub().add_device(device_key)
        return {"ok": True, "id": dev.id, "video_port": dev.video_port}

    return app


def main():
    p = argparse.ArgumentParser(prog="snapvision-gateway", description="SnapVision cross-platform media & control gateway")
    p.add_argument("--config", default="", help="设备清单路径；默认源码目录devices.json或用户目录 ~/.snapvision/devices.json")
    p.add_argument("--host", default="127.0.0.1", help="监听地址；本机参数/控制集成保持127.0.0.1，局域网Web访问可用0.0.0.0")
    p.add_argument("--port", type=int, default=8787)
    p.add_argument("--open-browser", action="store_true", help="启动后自动打开浏览器控制中心")
    p.add_argument("--cors-origins", default="", help="可选：允许跨域只读访问/api/v1的Origin白名单，逗号分隔；默认关闭")
    p.add_argument("--version", action="version", version=f"snapvision-gateway {GATEWAY_VERSION}")
    args = p.parse_args()
    config = Path(args.config).expanduser().resolve() if args.config else default_config_path()
    ensure_config(config)
    if args.open_browser:
        url_host = "127.0.0.1" if args.host in ("0.0.0.0", "::") else args.host
        threading.Timer(1.2, lambda: webbrowser.open(f"http://{url_host}:{args.port}/")).start()
    print(f"[gateway] version={GATEWAY_VERSION} platform={sys.platform} config={config} url=http://{args.host}:{args.port}/", flush=True)
    import uvicorn
    origins = [x.strip() for x in args.cors_origins.split(",") if x.strip()]
    uvicorn.run(create_app(str(config), origins), host=args.host, port=args.port, log_level="warning")


def default_config_path() -> Path:
    env = os.environ.get("SNAPVISION_GATEWAY_CONFIG", "").strip()
    if env:
        return Path(env).expanduser().resolve()
    source = ROOT / "devices.json"
    if source.exists():
        return source
    return (Path.home() / ".snapvision" / "devices.json").resolve()


def ensure_config(path: Path):
    if path.exists():
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump({"host": "auto", "discovery_port": 5761, "control_port": 5760,
                   "stop_battery_percent": 20, "resume_battery_percent": 22, "devices": []}, f, ensure_ascii=False, indent=2)
        f.write("\n")


if __name__ == "__main__":
    main()
