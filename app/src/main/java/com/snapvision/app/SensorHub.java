package com.snapvision.app;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 枚举设备通过 SensorManager 暴露的全部传感器。默认不读取任何传感器；
 * 只有 PC 通过 TCP 控制通道下发启用命令并给出掩码后，才在独立 HandlerThread 上注册监听。
 * v0.2.15 性能优化：普通遥测使用约15Hz的UI采样率；回调内不做字符串拼接，只把最新样本写入预分配数组，
 * 每100ms每个传感器最多上报一条最新值，显著降低中断、CPU和GC压力。索引与 hello 元数据一一对应。
 */
public final class SensorHub implements SensorEventListener {
    private static final String TAG = "SnapVisionSensors";
    private static final long FLUSH_INTERVAL_MS = 100L;

    public interface Sink {
        boolean sendLine(String line);
    }

    private final SensorManager manager;
    private final Sink sink;
    private final List<Sensor> sensors;
    private final Map<Sensor, Integer> indexOf = new HashMap<>();
    private final HandlerThread thread;
    private final Handler handler;
    private final int[] accuracy;
    private boolean[] requested;
    private boolean[] registered;
    private boolean enabled;
    public static final int TELEMETRY_HZ = 15;
    private volatile long batchesSent;
    /** 每个传感器只保留最新样本，避免同一100ms批次内重复序列化高频事件。 */
    private final float[][] latestValues;
    private final int[] latestLength;
    private final long[] latestTimestamp;
    private final boolean[] dirty;
    private final StringBuilder line = new StringBuilder(16384);

    /** 与HTC实测的8项低开销模板一致：硬件基础传感器 + 少量无需持续高功耗的融合量。 */
    private static final int[] CORE_TYPES = {
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD,
            Sensor.TYPE_LIGHT,
            Sensor.TYPE_PROXIMITY,
            Sensor.TYPE_PRESSURE,
            Sensor.TYPE_GRAVITY,
            Sensor.TYPE_GAME_ROTATION_VECTOR
    };

    /**
     * 计算当前设备的核心传感器索引掩码。按类型语义而非固定索引选择，不同手机可直接使用。
     * 新设备自动添加时写入配置，用户仍可在PC上逐项开启其他传感器或全开。
     */
    public static int[] coreMask(Context context) {
        try {
            SensorManager sm = (SensorManager) context.getApplicationContext().getSystemService(Context.SENSOR_SERVICE);
            if (sm == null) return new int[0];
            List<Sensor> list = sm.getSensorList(Sensor.TYPE_ALL);
            if (list == null) return new int[0];
            List<Integer> picked = new ArrayList<>();
            for (int want : CORE_TYPES) {
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).getType() == want) {
                        if (!picked.contains(i)) picked.add(i);
                        break;
                    }
                }
            }
            Collections.sort(picked);
            int[] out = new int[picked.size()];
            for (int i = 0; i < out.length; i++) out[i] = picked.get(i);
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "core mask detection failed", t);
            return new int[0];
        }
    }

    private final Runnable flusher = new Runnable() {
        @Override
        public void run() {
            flush();
        }
    };

    public SensorHub(Context context, Sink sink) {
        this.manager = (SensorManager) context.getApplicationContext().getSystemService(Context.SENSOR_SERVICE);
        this.sink = sink;
        this.sensors = new ArrayList<>();
        if (manager != null) {
            List<Sensor> list = manager.getSensorList(Sensor.TYPE_ALL);
            if (list != null) sensors.addAll(list);
        }
        for (int i = 0; i < sensors.size(); i++) indexOf.put(sensors.get(i), i);
        requested = new boolean[sensors.size()];
        registered = new boolean[sensors.size()];
        accuracy = new int[sensors.size()];
        latestValues = new float[sensors.size()][];
        latestLength = new int[sensors.size()];
        latestTimestamp = new long[sensors.size()];
        dirty = new boolean[sensors.size()];
        java.util.Arrays.fill(accuracy, -1);
        thread = new HandlerThread("SnapVision-Sensors");
        thread.start();
        handler = new Handler(thread.getLooper());
        Log.i(TAG, "enumerated " + sensors.size() + " sensors (not reading until PC enables)");
    }

    public int count() {
        return sensors.size();
    }

    public JSONArray describe() {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < sensors.size(); i++) {
            Sensor s = sensors.get(i);
            try {
                JSONObject o = new JSONObject();
                o.put("index", i);
                o.put("name", s.getName());
                o.put("vendor", s.getVendor());
                o.put("type", s.getType());
                o.put("stringType", s.getStringType());
                o.put("version", s.getVersion());
                o.put("maxRange", s.getMaximumRange());
                o.put("resolution", s.getResolution());
                o.put("power", s.getPower());
                o.put("minDelayUs", s.getMinDelay());
                o.put("maxDelayUs", s.getMaxDelay());
                o.put("fifoMax", s.getFifoMaxEventCount());
                o.put("fifoReserved", s.getFifoReservedEventCount());
                o.put("reportingMode", s.getReportingMode());
                o.put("wakeUp", s.isWakeUpSensor());
                // isDynamicSensor() 是 API 24 新增；部分 Android 6 (API 23) 直接调用会 NoSuchMethodError。
                o.put("dynamic", Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && s.isDynamicSensor());
                arr.put(o);
            } catch (Exception e) {
                Log.w(TAG, "describe sensor " + i + " failed", e);
            }
        }
        return arr;
    }

    /** mask==null 表示全部；否则只读取 mask 中索引有效的位置。在传感器线程执行。 */
    public void configure(final boolean on, final int[] mask) {
        final boolean[] selection = new boolean[sensors.size()];
        if (on) {
            if (mask == null || mask.length == 0) {
                java.util.Arrays.fill(selection, true);
            } else {
                for (int idx : mask) {
                    if (idx >= 0 && idx < selection.length) selection[idx] = true;
                }
            }
        }
        handler.post(new Runnable() {
            @Override
            public void run() {
                unregisterLocked();
                enabled = on;
                requested = selection;
                line.setLength(0);
                java.util.Arrays.fill(accuracy, -1);
                int okCount = 0;
                if (on && manager != null) {
                    for (int i = 0; i < sensors.size(); i++) {
                        if (!selection[i]) continue;
                        try {
                            boolean ok = manager.registerListener(SensorHub.this, sensors.get(i),
                                    SensorManager.SENSOR_DELAY_UI, handler);
                            registered[i] = ok;
                            if (ok) okCount++;
                            else Log.w(TAG, "register returned false: " + sensors.get(i).getName());
                        } catch (Throwable t) {
                            Log.w(TAG, "register failed: " + sensors.get(i).getName() + " -> " + t);
                            registered[i] = false;
                        }
                    }
                }
                handler.removeCallbacks(flusher);
                if (on && okCount > 0) handler.postDelayed(flusher, FLUSH_INTERVAL_MS);
                Log.i(TAG, "PC set sensors " + (on ? "ON" : "OFF") + " requested=" + countTrue(selection)
                        + " registered=" + okCount + " sampling=" + TELEMETRY_HZ + "Hz coalesce=" + FLUSH_INTERVAL_MS + "ms");
                sendStateLocked(okCount);
            }
        });
    }

    private void unregisterLocked() {
        if (manager != null) {
            try {
                manager.unregisterListener(this);
            } catch (Throwable ignored) {
            }
        }
        java.util.Arrays.fill(registered, false);
        java.util.Arrays.fill(dirty, false);
    }

    private void sendStateLocked(int okCount) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "sensors_state");
            o.put("enabled", enabled);
            JSONArray wanted = new JSONArray();
            JSONArray active = new JSONArray();
            JSONArray failed = new JSONArray();
            for (int i = 0; i < sensors.size(); i++) {
                if (requested[i]) wanted.put(i);
                if (registered[i]) active.put(i);
                else if (enabled && requested[i]) failed.put(i);
            }
            o.put("requested", wanted);
            o.put("active", active);
            o.put("failed", failed);
            o.put("registered", okCount);
            sink.sendLine(o.toString());
        } catch (Exception e) {
            Log.w(TAG, "send state failed", e);
        }
    }

    private static int countTrue(boolean[] a) {
        int n = 0;
        for (boolean b : a) if (b) n++;
        return n;
    }

    public void onPeerGone() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (!enabled) return;
                unregisterLocked();
                enabled = false;
                line.setLength(0);
                handler.removeCallbacks(flusher);
                java.util.Arrays.fill(requested, false);
                Log.i(TAG, "PC control connection gone -> sensor reading stopped");
            }
        });
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (!enabled) return;
        Integer boxed = indexOf.get(event.sensor);
        if (boxed == null) return;
        int idx = boxed.intValue();
        if (!registered[idx]) return;
        // 热路径零字符串分配：只复制原始float到该传感器自己的最新样本槽。
        float[] src = event.values;
        float[] dst = latestValues[idx];
        if (dst == null || dst.length < src.length) {
            dst = new float[src.length];
            latestValues[idx] = dst;
        }
        System.arraycopy(src, 0, dst, 0, src.length);
        latestLength[idx] = src.length;
        latestTimestamp[idx] = event.timestamp;
        dirty[idx] = true;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int newAccuracy) {
        Integer idx = indexOf.get(sensor);
        if (idx != null) accuracy[idx] = newAccuracy;
    }

    private void flush() {
        handler.removeCallbacks(flusher);
        if (!enabled) {
            line.setLength(0);
            return;
        }
        int emitted = 0;
        line.setLength(0);
        line.append("{\"type\":\"sensor_data\",\"t\":").append(SystemClock.elapsedRealtimeNanos()).append(",\"events\":[");
        for (int i = 0; i < sensors.size(); i++) {
            if (!dirty[i]) continue;
            dirty[i] = false;
            if (emitted > 0) line.append(',');
            line.append('[').append(i).append(',').append(accuracy[i]).append(',').append(latestTimestamp[i]);
            float[] vals = latestValues[i];
            int n = latestLength[i];
            for (int j = 0; j < n; j++) {
                float v = vals[j];
                line.append(',');
                if (Float.isNaN(v) || Float.isInfinite(v)) line.append("null");
                else line.append(v);
            }
            line.append(']');
            emitted++;
        }
        if (emitted > 0) {
            line.append("]}");
            sink.sendLine(line.toString());
            batchesSent++;
        }
        if (enabled) handler.postDelayed(flusher, FLUSH_INTERVAL_MS);
    }

    public long batchesSent() {
        return batchesSent;
    }

    public void stop() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                enabled = false;
                handler.removeCallbacks(flusher);
                unregisterLocked();
                if (thread.getLooper() != null) thread.getLooper().quitSafely();
            }
        });
    }
}
