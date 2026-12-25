package com.snapvision.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.view.OrientationEventListener;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * SnapVision v0.2 常驻媒体服务：视频硬编/UDP、PC 控制通道、传感器 Hub 全部由前台 Service 承载。
 * Activity 只负责呈现“当前连接的 PC”；退到后台或熄屏后仍由 PARTIAL_WAKE_LOCK + WifiLock 维持。
 */
public final class SnapVisionService extends Service {
    private static final String TAG = "SnapVisionSvc";
    private static final String CHANNEL_ID = "snapvision_stream";
    private static final int NOTIFICATION_ID = 7001;
    public static final String PREFS = "snapvision";
    public static final String ACTION_PAUSE = "com.snapvision.app.action.PAUSE";
    public static final String ACTION_RESUME = "com.snapvision.app.action.RESUME";
    public static final String ACTION_DISCONNECT = "com.snapvision.app.action.DISCONNECT";
    public static final String ACTION_RECONNECT = "com.snapvision.app.action.RECONNECT";

    public static volatile boolean streamActive = false;
    public static volatile boolean serviceRunning = false;
    /** 用户通过手机界面主动暂停/断开；Service 保持前台空闲以避免被电池守护误判为故障而自动拉起。 */
    public static volatile boolean paused = false;
    public static volatile boolean disconnected = false;
    public static volatile String connectedPcName = "";
    public static volatile String statusMessage = "正在准备…";
    public static volatile String connectedHost = "";
    public static volatile int videoPort = 5600;
    public static volatile int sensorCount = 0;
    /** 由加速度计估算的设备物理方向（0/90/180/270，表示相对自然竖屏顺时针旋转的补角，见 OrientationEventListener）。 */
    public static volatile int deviceOrientationDegrees = 0;
    public static volatile boolean videoPortAssignedByPc = false;
    /** v0.2.15 手机端原生保护：不依赖PC/ADB，低于20%停推，回到22%自动恢复。 */
    public static volatile boolean lowBatteryProtected = false;
    public static volatile boolean thermalProtected = false;
    public static volatile boolean thermalThrottled = false;
    /** 0正常 1温控降码率2M 2温控降码率1.2M 3过温停推。 */
    public static volatile int thermalLevel = 0;
    public static volatile int nativeBatteryLevel = -1;
    public static volatile float nativeBatteryTempC = Float.NaN;
    private static final int LOW_BATTERY_STOP_PERCENT = 20;
    private static final int LOW_BATTERY_RESUME_PERCENT = 22;
    private static final float THERMAL_WARM_C = 39.5f;
    private static final float THERMAL_HOT_C = 41.5f;
    private static final float THERMAL_STOP_C = 44.0f;
    private static final float THERMAL_RESUME_C = 41.0f;
    private static final float THERMAL_COOL_C = 38.0f;
    private static final int THERMAL_WARM_BITRATE = 2_000_000;
    private static final int THERMAL_HOT_BITRATE = 1_200_000;
    private boolean batteryMonitorRegistered = false;
    private BroadcastReceiver batteryMonitor;

    private SnapStreamer streamer;
    private ControlServer controlServer;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager notificationManager;
    private OrientationEventListener orientationListener;
    private DiscoveryBeacon discoveryBeacon;
    private String currentHost;
    private int currentPort = -1;
    private int currentBitrate = -1;
    private int currentFacing = -1;
    private int currentFps = SnapStreamer.FPS;
    private String currentResolution = "auto";
    // 最近一次真正成功运行的配置；PC 发来不可用镜头/画质时自动回退到这里。
    private int lastGoodFacing = -1;
    private int lastGoodFps = SnapStreamer.FPS;
    private int lastGoodBitrate = -1;
    private String lastGoodResolution = "auto";
    private int unavailableFacing = -100;
    /** 启动参数（devices.json）指定的设备首选镜头；PC选择 auto 时回到这个经过配置的默认朝向。 */
    private int preferredFacing = -100;
    private String lastNotificationText = "";
    private boolean foregroundStarted = false;

    @Override
    public void onCreate() {
        super.onCreate();
        serviceRunning = true;
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "SnapVision 图传服务",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("摄像头推流与传感器遥测常驻通知");
            channel.setShowBadge(false);
            notificationManager.createNotificationChannel(channel);
        }
        startForeground(NOTIFICATION_ID, buildNotification("正在启动图传服务…"));
        foregroundStarted = true;
        startOrientationTracking();
        try {
            discoveryBeacon = new DiscoveryBeacon(this);
            discoveryBeacon.start();
            Log.i(TAG, "LAN discovery beacon started on UDP " + DiscoveryBeacon.DISCOVERY_PORT);
        } catch (Exception e) {
            Log.w(TAG, "discovery beacon unavailable", e);
        }
        acquirePowerLocks();
        lowBatteryProtected = false;
        thermalProtected = false;
        thermalThrottled = false;
        thermalLevel = 0;
        nativeBatteryLevel = -1;
        nativeBatteryTempC = Float.NaN;
        registerBatteryMonitor();
    }

    /** 动态监听系统电量/温度变化；ACTION_BATTERY_CHANGED注册时会立即返回当前粘性值。 */
    private void registerBatteryMonitor() {
        try {
            batteryMonitor = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent != null && Intent.ACTION_BATTERY_CHANGED.equals(intent.getAction())) {
                        onBatterySnapshot(intent);
                    }
                }
            };
            IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(batteryMonitor, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(batteryMonitor, filter);
            }
            batteryMonitorRegistered = true;
            Log.i(TAG, "native battery/thermal protection monitor registered");
        } catch (Throwable t) {
            Log.w(TAG, "battery protection monitor unavailable", t);
        }
    }

    private void onBatterySnapshot(Intent intent) {
        try {
            int rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (rawLevel < 0 || scale <= 0) return;
            int pct = Math.min(100, Math.round(rawLevel * 100f / scale));
            nativeBatteryLevel = pct;
            int rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            float tempC = (rawTemp > 0 && rawTemp < 1000) ? rawTemp / 10f : Float.NaN;
            nativeBatteryTempC = tempC;
            boolean low = lowBatteryProtected ? pct < LOW_BATTERY_RESUME_PERCENT : pct < LOW_BATTERY_STOP_PERCENT;
            if (low != lowBatteryProtected) setLowBatteryProtection(low);
            if (!Float.isNaN(tempC)) evaluateThermal(tempC);
        } catch (Throwable t) {
            Log.w(TAG, "battery snapshot processing failed", t);
        }
    }

    public boolean isSharingPaused() {
        return paused || lowBatteryProtected || thermalProtected;
    }

    /** 物理方向跟踪独立于界面旋转锁定：手机横放、倒置或作为摄像头的机身方向变化时，UDP hello 动态更新方向元数据。 */
    private void startOrientationTracking() {
        try {
            final android.os.Handler orientationHandler = new android.os.Handler(android.os.Looper.getMainLooper());
            orientationListener = new OrientationEventListener(this, android.hardware.SensorManager.SENSOR_DELAY_UI) {
                private int pending = -1;

                @Override
                public void onOrientationChanged(int orientation) {
                    if (orientation == ORIENTATION_UNKNOWN) return;
                    final int candidate = ((orientation + 45) / 90 * 90) % 360;
                    if (candidate == pending) return;
                    pending = candidate;
                    if (candidate == deviceOrientationDegrees) return;
                    // OrientationEventListener 只在方向值变化时回调一次；去抖必须由延迟任务完成，
                    // 不能等第二次相同回调（平放/静止时不会再来）。
                    orientationHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (pending == candidate && candidate != deviceOrientationDegrees) {
                                deviceOrientationDegrees = candidate;
                                Log.i(TAG, "device physical orientation changed -> " + candidate + "deg; rotation metadata will update dynamically");
                            }
                        }
                    }, 180L);
                }
            };
            orientationListener.enable();
            Log.i(TAG, "physical orientation tracking enabled (initial=" + deviceOrientationDegrees + "deg)");
        } catch (Exception e) {
            Log.w(TAG, "orientation tracking unavailable", e);
        }
    }

    private void acquirePowerLocks() {
        if (wifiLock != null && wifiLock.isHeld() && wakeLock != null && wakeLock.isHeld()) return;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SnapVision:service-wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "wifi lock failed", e);
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SnapVision:service-cpu");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "wake lock failed", e);
        }
    }

    private void releasePowerLocks() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
    }

    private String protectionSummary() {
        if (lowBatteryProtected) {
            return String.format(Locale.US, "电量 %d%% 低于20%% · 已自动停推保护，恢复至22%%后继续", nativeBatteryLevel);
        }
        if (thermalProtected) {
            return String.format(Locale.US, "电池温度 %.1f℃ 过高 · 已温控停推，降温后自动继续", nativeBatteryTempC);
        }
        if (thermalLevel > 0) {
            return String.format(Locale.US, "温控降档 L%d · 目标码率不高于 %.2f Mbps", thermalLevel,
                    thermalTargetFor(thermalLevel, Math.max(currentBitrate, THERMAL_HOT_BITRATE)) / 1000000.0);
        }
        return "";
    }

    /** 保护触发：只释放摄像头/编码器并挂起传感器，保留前台服务与控制TCP，供自动恢复和PC状态显示。 */
    private void stopForProtection(String logReason) {
        if (streamer != null) {
            streamer.release();
            streamer = null;
        }
        streamActive = false;
        if (controlServer != null) {
            controlServer.suspendSensors();
            controlServer.notifyStreamState();
        }
        statusMessage = protectionSummary();
        updateNotification(statusMessage);
        Log.i(TAG, logReason + " -> camera/encoder stopped, telemetry suspended, control kept");
    }

    private void setLowBatteryProtection(boolean active) {
        lowBatteryProtected = active;
        if (active) {
            stopForProtection("native low-battery protection ON level=" + nativeBatteryLevel + "%");
        } else {
            Log.i(TAG, "native low-battery protection OFF level=" + nativeBatteryLevel + "%");
            if (!maybeResumeFromProtection() && !thermalProtected) updateNotification("电量恢复 · " + nativeBatteryLevel + "%");
        }
    }

    private int thermalTargetFor(int level, int requestedBitrate) {
        int cap = level >= 3 ? THERMAL_HOT_BITRATE : level == 2 ? THERMAL_HOT_BITRATE : level == 1 ? THERMAL_WARM_BITRATE : SnapStreamer.MAX_BITRATE;
        return Math.max(SnapStreamer.MIN_BITRATE, Math.min(requestedBitrate, cap));
    }

    private int nextThermalLevel(int old, float tempC) {
        if (old >= 3) {
            if (tempC > THERMAL_RESUME_C) return 3;
            return tempC >= THERMAL_WARM_C ? 1 : 0;
        }
        if (tempC >= THERMAL_STOP_C) return 3;
        if (tempC >= THERMAL_HOT_C) return 2;
        if (tempC >= THERMAL_WARM_C) return Math.max(old, 1);
        if (old == 2) return tempC <= 38.0f ? 0 : 1;
        if (old == 1) return tempC <= THERMAL_COOL_C ? 0 : 1;
        return 0;
    }

    /** 温度分级：暖→运行时降码率到2M；热→1.2M；过热→停推；回落后带迟滞恢复。 */
    private void evaluateThermal(float tempC) {
        int old = thermalLevel;
        int level = nextThermalLevel(old, tempC);
        if (level == old) return;
        thermalLevel = level;
        thermalProtected = level == 3;
        thermalThrottled = level == 1 || level == 2;
        Log.i(TAG, String.format(Locale.US, "thermal level %d -> %d at %.1fC", old, level, tempC));
        if (level == 3) {
            stopForProtection(String.format(Locale.US, "native thermal protection ON %.1fC >= %.1fC", tempC, THERMAL_STOP_C));
            return;
        }
        boolean wasStopped = old == 3;
        if (wasStopped) {
            if (!maybeResumeFromProtection()) {
                statusMessage = level > 0 ? protectionSummary() : "温度回落 · 等待恢复";
                if (!lowBatteryProtected) updateNotification(statusMessage);
            }
            return;
        }
        if (streamer != null) {
            int target = thermalTargetFor(level, currentBitrate);
            if (streamer.updateBitrateRuntime(target)) {
                if (controlServer != null) controlServer.notifyStreamState();
                if (!paused && !disconnected && !lowBatteryProtected) {
                    statusMessage = level == 0 ? String.format(Locale.US, "温度回落 %.1f℃ · 已恢复目标码率", tempC)
                            : String.format(Locale.US, "温控降档 L%d · 目标码率 %.2f Mbps · %.1f℃", level, target / 1000000.0, tempC);
                    updateNotification(statusMessage);
                }
            }
        }
    }

    private boolean maybeResumeFromProtection() {
        if (paused || disconnected || lowBatteryProtected || thermalProtected) return false;
        if (streamer != null || controlServer == null || currentHost == null || currentHost.trim().isEmpty()) return false;
        statusMessage = thermalLevel > 0 ? protectionSummary() : "保护解除 · 自动继续共享…";
        updateNotification(statusMessage);
        startStreamerOnly();
        if (controlServer != null) controlServer.notifyStreamState();
        Log.i(TAG, "protection cleared -> automatically resuming camera sharing");
        return true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_PAUSE.equals(action)) {
            pauseByUser();
            return START_STICKY;
        }
        if (ACTION_DISCONNECT.equals(action)) {
            disconnectByUser();
            return START_STICKY;
        }
        if (ACTION_RESUME.equals(action)) {
            if (disconnected) return START_STICKY;
            if (lowBatteryProtected || thermalProtected) {
                updateNotification(protectionSummary());
                Log.i(TAG, "resume blocked: native protection active (" + protectionSummary() + ")");
                return START_STICKY;
            }
            boolean wasPaused = paused;
            paused = false;
            acquirePowerLocks();
            if (wasPaused && controlServer != null && streamer == null) {
                statusMessage = "正在恢复共享…";
                updateNotification("正在恢复共享 · " + connectedHost);
                startStreamerOnly();
                controlServer.notifyStreamState();
                Log.i(TAG, "user resumed camera sharing; control channel kept");
                return START_STICKY;
            }
        } else if (ACTION_RECONNECT.equals(action)) {
            disconnected = false;
            paused = false;
            acquirePowerLocks();
            Log.i(TAG, "user reconnected camera sharing");
        } else if (paused || disconnected || (controlServer != null && (lowBatteryProtected || thermalProtected))) {
            // Activity onResume 的普通启动不能覆盖用户主动暂停/断开；仅上方按钮的 RESUME/RECONNECT 可恢复。
            return START_STICKY;
        }
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String host = prefs.getString("host", "");
        int port = parse(prefs.getString("port", "5600"), 5600);
        int bitrate = parse(prefs.getString("bitrate", "6000000"), 6000000);
        String resolution = prefs.getString("resolution", "auto");
        if (!SnapStreamer.isValidResolution(resolution)) resolution = "auto";
        int facing = "front".equals(prefs.getString("facing", "back"))
                ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        int fps = SnapStreamer.normalizeFpsFor(this, facing, parse(prefs.getString("fps", "30"), 30));
        if (intent != null) {
            if (intent.hasExtra("host")) host = intent.getStringExtra("host");
            if (intent.hasExtra("port")) port = intent.getIntExtra("port", port);
            if (intent.hasExtra("bitrate")) bitrate = intent.getIntExtra("bitrate", bitrate);
            if (intent.hasExtra("fps")) fps = SnapStreamer.normalizeFpsFor(this, facing, intent.getIntExtra("fps", fps));
            String resolutionExtra = intent.getStringExtra("resolution");
            if (SnapStreamer.isValidResolution(resolutionExtra)) resolution = resolutionExtra;
            String f = intent.getStringExtra("facing");
            if ("front".equalsIgnoreCase(f)) facing = CameraCharacteristics.LENS_FACING_FRONT;
            if ("back".equalsIgnoreCase(f)) facing = CameraCharacteristics.LENS_FACING_BACK;
            if ("front".equalsIgnoreCase(f) || "back".equalsIgnoreCase(f)) preferredFacing = facing;
        }
        if (host == null) host = "";
        host = host.trim();
        prefs.edit().putString("host", host).putString("port", String.valueOf(port))
                .putString("bitrate", String.valueOf(bitrate)).putString("fps", String.valueOf(fps))
                .putString("resolution", resolution)
                .putString("facing", facing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "back").apply();
        connectedHost = host;
        videoPort = port;
        if (streamer != null && host.equals(currentHost) && port == currentPort
                && bitrate == currentBitrate && facing == currentFacing && fps == currentFps
                && resolution.equals(currentResolution)) {
            Log.i(TAG, "already streaming to " + host + ":" + port);
            return START_STICKY;
        }
        currentHost = host;
        currentPort = port;
        currentBitrate = bitrate;
        currentFacing = facing;
        currentFps = fps;
        currentResolution = resolution;
        stopRuntime();
        streamActive = false;
        boolean hasTarget = !host.isEmpty();
        statusMessage = hasTarget ? ("正在连接 " + host + "…") : "等待电脑发现并添加…";
        updateNotification(hasTarget ? ("正在连接 " + host + ":" + port + " …") : "等待电脑发现并添加…");
        try {
            controlServer = new ControlServer(this, ControlServer.DEFAULT_PORT, port);
            controlServer.start();
            sensorCount = controlServer.sensorCount();
        } catch (Exception e) {
            Log.w(TAG, "control server failed", e);
            controlServer = null;
        }
        if (!hasTarget) {
            Log.i(TAG, "no video target yet; control server + discovery beacon ready, waiting for PC to add device");
            return START_STICKY;
        }
        startStreamerOnly();
        Log.i(TAG, "service started host=" + host + " port=" + port + " bitrate=" + bitrate + " facing=" + facing);
        return START_STICKY;
    }

    /** 只启动/重启摄像头编码与 UDP；控制通道和传感器由调用方管理。 */
    private void startStreamerOnly() {
        if (streamer != null) return;
        if (lowBatteryProtected || thermalProtected) {
            streamActive = false;
            statusMessage = protectionSummary();
            updateNotification(statusMessage);
            if (controlServer != null) controlServer.notifyStreamState();
            Log.i(TAG, "startStreamer blocked by native protection: " + statusMessage);
            return;
        }
        streamer = new SnapStreamer(getApplicationContext(), new SnapStreamer.Listener() {
            @Override
            public void onState(String message, boolean active, boolean error) {
                if (paused || disconnected || lowBatteryProtected || thermalProtected) return;
                statusMessage = message;
                streamActive = active && !error;
                if (error) {
                    Log.w(TAG, "streamer failure: " + message);
                    if (fallbackAfterFailure(message)) return;
                    updateNotification("连接异常 · " + connectedHost);
                } else if (active) {
                    lastGoodFacing = currentFacing;
                    lastGoodFps = currentFps;
                    lastGoodBitrate = currentBitrate;
                    lastGoodResolution = currentResolution;
                    updateNotification("已连接 " + connectedHost + " · 正在推流");
                }
            }
        });
        int launchBitrate = thermalLevel > 0 ? thermalTargetFor(thermalLevel, currentBitrate) : currentBitrate;
        streamer.start(new SnapStreamer.Config(currentHost, currentPort, launchBitrate, currentFacing, currentFps, currentResolution));
    }

    private static int parse(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private void stopRuntime() {
        if (streamer != null) {
            streamer.release();
            streamer = null;
        }
        if (controlServer != null) {
            controlServer.stop();
            controlServer = null;
        }
        streamActive = false;
    }

    /** 暂停共享：摄像头/编码/传感器停止，但保留前台 Service 与控制 TCP，便于手机或 PC 恢复。 */
    private void pauseByUser() {
        if (disconnected || paused) return;
        paused = true;
        if (streamer != null) {
            streamer.release();
            streamer = null;
        }
        streamActive = false;
        statusMessage = "已暂停共享";
        if (controlServer != null) {
            controlServer.suspendSensors();
            controlServer.notifyStreamState();
        }
        updateNotification("已暂停共享 · 摄像头已停止，可远程或按按钮恢复");
        Log.i(TAG, "user paused sharing; camera stopped, telemetry suspended, control channel kept");
    }

    /** PC 控制通道调用：与手机暂停行为一致，保留控制 TCP 让 PC 能再次下发恢复。 */
    public synchronized void controlPause() {
        if (disconnected || paused) return;
        pauseByUser();
        Log.i(TAG, "PC paused sharing; camera stopped, control channel kept");
    }

    /** PC 控制通道调用：只重启摄像头推流，随后由 PC 按许可掩码重新启用传感器。 */
    public synchronized void controlResume() {
        if (lowBatteryProtected || thermalProtected) {
            updateNotification(protectionSummary());
            Log.i(TAG, "PC resume blocked by native protection: " + protectionSummary());
            return;
        }
        if (disconnected || !paused) return;
        paused = false;
        acquirePowerLocks();
        statusMessage = "正在恢复共享…";
        updateNotification("恢复共享 · " + connectedHost);
        startStreamerOnly();
        Log.i(TAG, "PC resumed camera sharing");
    }

    /** PC 控制通道：上报手机摄像头/编码器可协商能力。 */
    public synchronized JSONObject describeStreamCaps() {
        JSONObject caps = new JSONObject();
        try {
            caps.put("type", "stream_caps");
            caps.put("encoder", "H.264 (MediaCodec hardware)");
            JSONArray fpsArr = new JSONArray();
            for (int f : SnapStreamer.fpsOptionsFor(this, currentFacing)) fpsArr.put(f);
            caps.put("fps", fpsArr);
            caps.put("min_bitrate", SnapStreamer.MIN_BITRATE);
            caps.put("max_bitrate", SnapStreamer.MAX_BITRATE);
            caps.put("rate_control", "自动：编码器支持CBR则CBR，否则VBR；Baseline失败自动降级兼容");
            JSONArray cameraArr = new JSONArray();
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            if (cm != null) {
                for (String id : cm.getCameraIdList()) {
                    CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                    Integer f = ch.get(CameraCharacteristics.LENS_FACING);
                    if (f == null) continue;
                    if (f == unavailableFacing) continue;
                    String label = f == CameraCharacteristics.LENS_FACING_FRONT ? "front"
                            : (f == CameraCharacteristics.LENS_FACING_BACK ? "back" : "external");
                    JSONObject cam = new JSONObject();
                    cam.put("id", id);
                    cam.put("facing", label);
                    cam.put("name", "front".equals(label) ? "前置摄像头" : "后置摄像头");
                    cam.put("current", f == currentFacing);
                    JSONArray camFps = new JSONArray();
                    for (int rate : SnapStreamer.fpsOptionsFor(this, f)) camFps.put(rate);
                    cam.put("fps", camFps);
                    JSONArray resolutions = new JSONArray();
                    for (String q : SnapStreamer.SUPPORTED_RESOLUTIONS) {
                        int[] dims = SnapStreamer.dimensionsFor(this, f, q);
                        JSONObject ro = new JSONObject();
                        ro.put("id", q);
                        ro.put("width", dims[0]);
                        ro.put("height", dims[1]);
                        resolutions.put(ro);
                    }
                    cam.put("resolutions", resolutions);
                    cameraArr.put(cam);
                }
            }
            caps.put("cameras", cameraArr);
        } catch (Exception e) {
            Log.w(TAG, "describe stream caps failed", e);
        }
        return caps;
    }

    public synchronized JSONObject currentStreamConfigJson() {
        JSONObject out = new JSONObject();
        try {
            String cam = currentFacing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "back";
            int[] dims = SnapStreamer.dimensionsFor(this, currentFacing, currentResolution);
            out.put("type", "stream_config");
            out.put("camera", cam);
            out.put("resolution", currentResolution);
            out.put("width", dims[0]);
            out.put("height", dims[1]);
            out.put("fps", currentFps);
            out.put("bitrate", currentBitrate);
            out.put("paused", isSharingPaused());
            out.put("disconnected", disconnected);
            out.put("active", streamActive);
            out.put("low_battery_protected", lowBatteryProtected);
            out.put("thermal_protected", thermalProtected);
            out.put("thermal_level", thermalLevel);
            out.put("battery_level", nativeBatteryLevel);
            out.put("battery_temp_c", Float.isNaN(nativeBatteryTempC) ? JSONObject.NULL : nativeBatteryTempC);
        } catch (Exception e) {
            Log.w(TAG, "stream config json failed", e);
        }
        return out;
    }

    private static boolean isAuto(Object value) {
        if (value == null || value == JSONObject.NULL) return true;
        String s = String.valueOf(value).trim();
        return s.isEmpty() || "auto".equalsIgnoreCase(s);
    }

    private static int flexibleInt(Object value, int fallback) {
        if (value instanceof Number) return ((Number) value).intValue();
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    /**
     * PC 下发协商/手动配置。每个字段可独立为 auto；手机只接受自身支持的组合并限制码率范围。
     * 实际编码器重启异步执行，TCP 控制连接与传感器遥测不中断；调用方随后读取 currentStreamConfigJson 回复。
     */
    public synchronized JSONObject applyStreamConfig(JSONObject req) {
        try {
            String wantedCamera = req.optString("camera", "auto").trim().toLowerCase(Locale.US);
            String oldHost = currentHost;
            int oldPort = currentPort;
            String wantedHost = req.optString("host", "").trim();
            if (!wantedHost.isEmpty() && wantedHost.length() <= 253) {
                currentHost = wantedHost;
                connectedHost = wantedHost;
            }
            int wantedVideoPort = req.optInt("video_port", 0);
            if (wantedVideoPort >= 1024 && wantedVideoPort <= 65535) {
                currentPort = wantedVideoPort;
                videoPort = wantedVideoPort;
                videoPortAssignedByPc = true;
                if (controlServer != null) controlServer.setVideoPort(wantedVideoPort);
            }
            int oldFacing = currentFacing;
            int oldFps = currentFps;
            int oldBitrate = currentBitrate;
            String oldResolution = currentResolution;
            if ("front".equals(wantedCamera)) currentFacing = CameraCharacteristics.LENS_FACING_FRONT;
            else if ("back".equals(wantedCamera)) currentFacing = CameraCharacteristics.LENS_FACING_BACK;
            else if (preferredFacing != -100 && preferredFacing != unavailableFacing) currentFacing = preferredFacing;
            // auto 摄像头：回到 devices.json 指定的首选镜头；若首选不可用则保留当前可用镜头。

            Object fpsObj = req.opt("fps");
            currentFps = isAuto(fpsObj)
                    ? SnapStreamer.normalizeFpsFor(this, currentFacing, req.optInt("prefer_fps", SnapStreamer.MAX_FPS))
                    : SnapStreamer.normalizeFpsFor(this, currentFacing, flexibleInt(fpsObj, SnapStreamer.MAX_FPS));

            Object resObj = req.opt("resolution");
            String wantedRes = isAuto(resObj) ? "auto" : String.valueOf(resObj).trim().toLowerCase(Locale.US);
            currentResolution = SnapStreamer.isValidResolution(wantedRes) ? wantedRes : "auto";

            Object brObj = req.opt("bitrate");
            int wantedBitrate = isAuto(brObj)
                    ? flexibleInt(req.opt("max_bitrate"), oldBitrate > 0 ? oldBitrate : 6000000)
                    : flexibleInt(brObj, oldBitrate > 0 ? oldBitrate : 3000000);
            currentBitrate = Math.max(SnapStreamer.MIN_BITRATE, Math.min(SnapStreamer.MAX_BITRATE, wantedBitrate));

            String facingName = currentFacing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "back";
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("facing", facingName)
                    .putString("fps", String.valueOf(currentFps)).putString("resolution", currentResolution)
                    .putString("bitrate", String.valueOf(currentBitrate)).putString("host", currentHost)
                    .putString("port", String.valueOf(currentPort)).putBoolean("video_port_pc_assigned", videoPortAssignedByPc).apply();
            boolean changed = oldFacing != currentFacing || oldFps != currentFps
                    || oldBitrate != currentBitrate || !oldResolution.equals(currentResolution)
                    || !oldHost.equals(currentHost) || oldPort != currentPort;
            if (changed && !paused && !disconnected && !lowBatteryProtected && !thermalProtected) {
                if (streamer != null) {
                    streamer.release();
                    streamer = null;
                }
                streamActive = false;
                statusMessage = "正在应用新配置…";
                updateNotification(String.format(Locale.US, "%s · %s · %d×%d @%dfps · %.2f Mbps",
                        "front".equals(facingName) ? "前置" : "后置",
                        "auto".equals(currentResolution) ? "原生画质" : currentResolution,
                        SnapStreamer.dimensionsFor(this, currentFacing, currentResolution)[0],
                        SnapStreamer.dimensionsFor(this, currentFacing, currentResolution)[1],
                        currentFps, currentBitrate / 1000000.0));
                startStreamerOnly();
            }
            Log.i(TAG, "stream config host=" + currentHost + " port=" + currentPort + " camera=" + facingName + " resolution=" + currentResolution
                    + " fps=" + currentFps + " bitrate=" + currentBitrate + " changed=" + changed
                    + (paused ? " (stored while paused)" : ""));
        } catch (Exception e) {
            Log.w(TAG, "apply stream config failed", e);
        }
        return currentStreamConfigJson();
    }

    /**
     * 新配置启动失败（例如旧机前置摄像头硬件不可用、某分辨率编码器拒绝）时：
     * 回退到 lastGood 配置并重新推流，把失败的镜头从 capabilities 中移除，同时经控制通道告知 PC。
     */
    private synchronized boolean fallbackAfterFailure(String failure) {
        if (disconnected || paused || lowBatteryProtected || thermalProtected || lastGoodFacing < 0) return false;
        boolean different = currentFacing != lastGoodFacing || currentFps != lastGoodFps
                || currentBitrate != lastGoodBitrate || !currentResolution.equals(lastGoodResolution);
        if (!different) return false;
        String requested = (currentFacing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "back")
                + "/" + currentResolution + "/" + currentFps + "fps/" + currentBitrate + "bps";
        if (currentFacing != lastGoodFacing) unavailableFacing = currentFacing;
        currentFacing = lastGoodFacing;
        currentFps = lastGoodFps;
        currentBitrate = lastGoodBitrate;
        currentResolution = lastGoodResolution;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString("facing", currentFacing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "back")
                .putString("fps", String.valueOf(currentFps)).putString("bitrate", String.valueOf(currentBitrate))
                .putString("resolution", currentResolution).apply();
        if (streamer != null) {
            streamer.release();
            streamer = null;
        }
        streamActive = false;
        statusMessage = "配置不可用，已回退到稳定配置";
        updateNotification("已回退稳定配置 · 继续推流");
        Log.w(TAG, "config fallback requested=" + requested + " failure=" + failure
                + " -> camera=" + (currentFacing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "back")
                + " res=" + currentResolution + " fps=" + currentFps + " bitrate=" + currentBitrate);
        if (controlServer != null) {
            controlServer.notifyFallback(requested, failure);
            controlServer.notifyStreamState();
            controlServer.sendStreamCaps();
        }
        startStreamerOnly();
        return true;
    }

    private void disconnectByUser() {
        if (disconnected) return;
        disconnected = true;
        paused = false;
        stopRuntime();
        releasePowerLocks();
        statusMessage = "已断开连接";
        updateNotification("已断开连接 · 没有画面或传感器数据传输");
        Log.i(TAG, "user disconnected sharing");
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(R.drawable.ic_stat_snapvision)
                .setContentTitle("SnapVision 图传")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(pi);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            b.setVisibility(Notification.VISIBILITY_PRIVATE);
        }
        return b.build();
    }

    private void updateNotification(String text) {
        if (notificationManager == null || text == null || text.equals(lastNotificationText)) return;
        lastNotificationText = text;
        try {
            if (!foregroundStarted) {
                startForeground(NOTIFICATION_ID, buildNotification(text));
                foregroundStarted = true;
            } else {
                notificationManager.notify(NOTIFICATION_ID, buildNotification(text));
            }
        } catch (Exception e) {
            Log.w(TAG, "notification update failed", e);
        }
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "service destroy");
        if (batteryMonitorRegistered) {
            try {
                unregisterReceiver(batteryMonitor);
            } catch (Exception ignored) {
            }
            batteryMonitorRegistered = false;
        }
        if (orientationListener != null) {
            try {
                orientationListener.disable();
            } catch (Exception ignored) {
            }
            orientationListener = null;
        }
        if (discoveryBeacon != null) {
            discoveryBeacon.stop();
            discoveryBeacon = null;
        }
        stopRuntime();
        releasePowerLocks();
        serviceRunning = false;
        streamActive = false;
        statusMessage = "服务已停止";
        paused = false;
        disconnected = false;
        lowBatteryProtected = false;
        thermalProtected = false;
        thermalThrottled = false;
        thermalLevel = 0;
        nativeBatteryLevel = -1;
        nativeBatteryTempC = Float.NaN;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
