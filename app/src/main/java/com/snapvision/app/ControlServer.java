package com.snapvision.app;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * PC → 手机的反向控制/遥测通道（TCP 行分隔 JSON，默认 5760）。
 * 手机作为服务端，PC 主动连接。视频仍走原有单向 UDP；此连接只承载能力协商、传感器启停与遥测。
 */
public final class ControlServer {
    private static final String TAG = "SnapVisionCtrl";
    public static final int DEFAULT_PORT = 5760;

    private final SnapVisionService service;
    private final int port;
    private volatile int videoPort;
    private final SensorHub sensors;
    private final Object writeLock = new Object();
    private volatile boolean running;
    private ServerSocket serverSocket;
    private volatile Socket client;
    private volatile BufferedWriter writer;
    private Thread acceptThread;
    /** 所有TCP写入集中到专用HandlerThread；电量/温控广播在主线程触发通知时不会触发NetworkOnMainThreadException。 */
    private final HandlerThread writerThread;
    private final Handler writerHandler;

    public ControlServer(SnapVisionService context, int port, int videoPort) {
        this.service = context;
        Context appContext = context.getApplicationContext();
        this.port = port;
        this.videoPort = videoPort;
        this.sensors = new SensorHub(appContext, new SensorHub.Sink() {
            @Override
            public boolean sendLine(String line) {
                return ControlServer.this.sendLine(line);
            }
        });
        this.writerThread = new HandlerThread("SnapVision-ControlWriter");
        this.writerThread.start();
        this.writerHandler = new Handler(this.writerThread.getLooper());
    }

    public void start() {
        if (running) return;
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "SnapVision-Control");
        acceptThread.start();
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new java.net.InetSocketAddress(InetAddress.getByName("0.0.0.0"), port));
            Log.i(TAG, "control server listening on TCP " + port + " (sensors=" + sensors.count() + ")");
        } catch (Exception e) {
            Log.e(TAG, "cannot bind control port " + port, e);
            running = false;
            return;
        }
        while (running) {
            final Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (Exception e) {
                if (running) Log.w(TAG, "accept ended", e);
                break;
            }
            handleClient(socket);
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            client = socket;
            writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), 16384);
            Log.i(TAG, "PC connected from " + socket.getRemoteSocketAddress());
            sendHello();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while (running && (line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                try {
                    handleCommand(new JSONObject(line));
                } catch (Exception e) {
                    Log.w(TAG, "bad control command: " + line, e);
                    sendError("bad command");
                }
            }
        } catch (Exception e) {
            if (running) Log.w(TAG, "control client ended: " + e);
        } finally {
            Log.i(TAG, "PC control disconnected");
            synchronized (writeLock) {
                writer = null;
            }
            try {
                socket.close();
            } catch (Exception ignored) {
            }
            if (client == socket) client = null;
            sensors.onPeerGone();
        }
    }

    private void handleCommand(JSONObject cmd) throws Exception {
        String name = cmd.optString("cmd", "");
        Log.i(TAG, "PC cmd: " + name);
        if ("sensors".equals(name)) {
            boolean on = cmd.optBoolean("enabled", false);
            int[] mask = null;
            JSONArray arr = cmd.optJSONArray("mask");
            if (arr != null) {
                mask = new int[arr.length()];
                for (int i = 0; i < mask.length; i++) mask[i] = arr.optInt(i, -1);
            }
            if (on && (SnapVisionService.lowBatteryProtected || SnapVisionService.thermalProtected)) {
                Log.i(TAG, "sensors ON ignored while native battery/thermal protection active");
                on = false;
            }
            sensors.configure(on, mask);
        } else if ("identify".equals(name)) {
            // PC 控制台自报显示名；手机界面用“已连接 <name>”呈现当前电脑。
            String pc = cmd.optString("name", "");
            // 不使用伪造的PC名称占位；PC取不到真实主机名时上报空串，界面保持空白。
            SnapVisionService.connectedPcName = pc == null ? "" : pc.trim();
            Log.i(TAG, "PC identified as " + SnapVisionService.connectedPcName);
        } else if ("stream".equals(name)) {
            // PC 端远程控制摄像头/推流。暂停时保留控制 TCP，只注销传感器并释放摄像头；恢复时重新启动编码器。
            String action = cmd.optString("action", "status");
            if ("pause".equals(action)) {
                service.controlPause();
            } else if ("resume".equals(action)) {
                service.controlResume();
                notifyStreamState();
                sendLine(service.currentStreamConfigJson().toString());
            } else if ("status".equals(action)) {
                notifyStreamState();
                sendLine(service.currentStreamConfigJson().toString());
            } else if ("configure".equals(action) || "negotiate".equals(action)) {
                JSONObject cfg = service.applyStreamConfig(cmd);
                JSONArray autoFields = new JSONArray();
                for (String field : new String[]{"camera", "resolution", "fps", "bitrate"}) {
                    Object v = cmd.opt(field);
                    if (v == null || v == JSONObject.NULL || "auto".equalsIgnoreCase(String.valueOf(v).trim())) {
                        autoFields.put(field);
                    }
                }
                cfg.put("auto_fields", autoFields);
                cfg.put("negotiated", autoFields.length() > 0);
                cfg.put("reason", autoFields.length() > 0 ? "PC 请求自动字段与手机硬件能力自动协商" : "PC 手动配置");
                sendLine(cfg.toString());
                notifyStreamState();
            } else {
                sendError("unknown stream action: " + action);
            }
        } else if ("ping".equals(name)) {
            JSONObject pong = new JSONObject();
            pong.put("type", "pong");
            pong.put("t", System.currentTimeMillis());
            JSONObject b = readBattery();
            if (b != null) pong.put("battery", b);
            sendLine(pong.toString());
        } else if ("status".equals(name)) {
            JSONObject st = new JSONObject();
            st.put("type", "status");
            st.put("video_port", videoPort);
            st.put("sensor_batches_sent", sensors.batchesSent());
            sendLine(st.toString());
        } else {
            sendError("unknown cmd: " + name);
        }
    }

    private void sendHello() throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", "hello");
        o.put("protocol", "snapvision-ctrl-v1");
        o.put("device", Build.MANUFACTURER + " " + Build.MODEL);
        o.put("manufacturer", Build.MANUFACTURER);
        o.put("model", Build.MODEL);
        o.put("android", Build.VERSION.RELEASE);
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("video_port", videoPort);
        o.put("control_port", port);
        o.put("stream_paused", service.isSharingPaused());
        o.put("low_battery_protected", SnapVisionService.lowBatteryProtected);
        o.put("thermal_protected", SnapVisionService.thermalProtected);
        o.put("thermal_level", SnapVisionService.thermalLevel);
        o.put("sensors", sensors.describe());
        JSONObject battery = readBattery();
        if (battery != null) o.put("battery", battery);
        sendLine(o.toString());
        // 紧接着发送可选媒体能力；旧手机会回复 unknown cmd，PC 会自动忽略并保持默认配置。
        sendStreamCaps();
    }

    public void sendStreamCaps() {
        sendLine(service.describeStreamCaps().toString());
    }

    /** 手机自己通过 Android BatteryManager 上报电源信息；Web控制中心因此完全不依赖 PC 的 ADB。 */
    private JSONObject readBattery() {
        try {
            Intent intent = service.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (intent == null) return null;
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level < 0 || scale <= 0) return null;
            int pct = Math.round(level * 100f / scale);
            int temperature = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
            int voltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
            int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            JSONObject b = new JSONObject();
            b.put("level", pct);
            b.put("status", intent.getIntExtra(BatteryManager.EXTRA_STATUS, 0));
            b.put("temperature", temperature);
            b.put("voltage", voltage > 0 ? voltage * 1000 : 0);
            b.put("ac", plugged == BatteryManager.BATTERY_PLUGGED_AC || plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS);
            b.put("usb", plugged == BatteryManager.BATTERY_PLUGGED_USB);
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    /** PC 添加设备时动态分配了新的视频 UDP 端口；控制端口5760不变。 */
    public void setVideoPort(int newVideoPort) {
        if (newVideoPort > 0 && newVideoPort < 65536) videoPort = newVideoPort;
    }

    /** 配置失败已自动回退：先发带 fallback 标志的 stream_config，让 PC 更新选择并提示原因。 */
    public void notifyFallback(String requested, String failure) {
        try {
            JSONObject o = service.currentStreamConfigJson();
            o.put("fallback", true);
            o.put("requested", requested == null ? "" : requested);
            o.put("reason", failure == null ? "配置不可用" : failure);
            boolean sent = sendLine(o.toString());
            Log.i(TAG, "fallback notice requested=" + requested + " sent=" + sent);
        } catch (Exception e) {
            Log.w(TAG, "fallback notice failed", e);
        }
    }

    /** 通知 PC 当前共享状态；恢复后 PC 会按既有许可掩码重新启用传感器。 */
    public void notifyStreamState() {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "stream_state");
            o.put("paused", service.isSharingPaused());
            o.put("disconnected", SnapVisionService.disconnected);
            o.put("active", SnapVisionService.streamActive);
            o.put("low_battery_protected", SnapVisionService.lowBatteryProtected);
            o.put("thermal_protected", SnapVisionService.thermalProtected);
            o.put("thermal_level", SnapVisionService.thermalLevel);
            o.put("battery_level", SnapVisionService.nativeBatteryLevel);
            sendLine(o.toString());
        } catch (Exception ignored) {
        }
    }

    /** 暂停共享时立即停止全部传感器注册，但保留控制连接供 PC 恢复。 */
    public void suspendSensors() {
        sensors.configure(false, null);
    }

    private void sendError(String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "error");
            o.put("message", message);
            sendLine(o.toString());
        } catch (Exception ignored) {
        }
    }

    /** 异步入队到专用写线程；保护状态可能由电量广播主线程触发，绝不能在该线程直接做socket I/O。 */
    public boolean sendLine(final String line) {
        if (line == null) return false;
        return writerHandler.post(new Runnable() {
            @Override
            public void run() {
                writeLineNow(line);
            }
        });
    }

    private boolean writeLineNow(String line) {
        synchronized (writeLock) {
            BufferedWriter w = writer;
            if (w == null) return false;
            try {
                w.write(line);
                w.write('\n');
                w.flush();
                return true;
            } catch (Exception e) {
                Log.w(TAG, "write failed: " + e);
                return false;
            }
        }
    }

    public int sensorCount() {
        return sensors.count();
    }

    public void stop() {
        running = false;
        try {
            if (client != null) client.close();
        } catch (Exception ignored) {
        }
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        sensors.stop();
        try {
            writerThread.quitSafely();
        } catch (Exception ignored) {
        }
    }
}
