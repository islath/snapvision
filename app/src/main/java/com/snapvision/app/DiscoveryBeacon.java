package com.snapvision.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONObject;
import org.json.JSONArray;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * SnapVision 局域网自动发现广播器（UDP 广播端口 5761）。
 * 手机打开 App 启动前台 Service 后周期性广播设备身份、控制端口、首选镜头、Wi-Fi IP。
 * PC 接收端监听发现端口并列出“附近设备”，用户点击添加后才会分配视频端口并开始管理该设备。
 */
final class DiscoveryBeacon {
    private static final String TAG = "SnapVisionBeacon";
    static final int DISCOVERY_PORT = 5761;
    private static final long INTERVAL_MS = 1200L;
    private final Context context;
    private final int[] coreMask;
    private volatile boolean running = true;
    private Thread thread;

    DiscoveryBeacon(Context context) {
        this.context = context.getApplicationContext();
        this.coreMask = SensorHub.coreMask(this.context);
    }

    void start() {
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "SnapVision-DiscoveryBeacon");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        if (thread != null) thread.interrupt();
    }

    private String stableId() {
        String raw = "";
        try {
            raw = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ANDROID_ID);
        } catch (Exception ignored) {
        }
        if (raw == null) raw = Build.MANUFACTURER + ":" + Build.MODEL;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("lc-");
            for (int i = 0; i < 6; i++) sb.append(String.format("%02x", d[i] & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "lc-" + Integer.toHexString(raw.hashCode());
        }
    }

    private String localIp(WifiManager wm) {
        try {
            int ip = wm.getConnectionInfo().getIpAddress();
            if (ip == 0) return "";
            return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "." + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
        } catch (Exception e) {
            return "";
        }
    }

    private void loop() {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
        } catch (Exception e) {
            Log.w(TAG, "beacon socket failed", e);
            return;
        }
        WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        SharedPreferences prefs = context.getSharedPreferences(SnapVisionService.PREFS, Context.MODE_PRIVATE);
        while (running) {
            try {
                JSONObject o = new JSONObject();
                o.put("type", "snapvision_beacon");
                o.put("protocol", "snapvision-discovery-v1");
                o.put("device_id", stableId());
                o.put("name", (Build.MANUFACTURER + " " + Build.MODEL).trim());
                o.put("manufacturer", Build.MANUFACTURER);
                o.put("model", Build.MODEL);
                o.put("android", Build.VERSION.RELEASE);
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("control_port", ControlServer.DEFAULT_PORT);
                o.put("video_port", SnapVisionService.videoPort);
                o.put("video_port_pc_assigned", false);
                o.put("facing", prefs.getString("facing", "back"));
                o.put("paused", SnapVisionService.paused);
                o.put("streaming", SnapVisionService.streamActive);
                o.put("app_version", "0.2.15");
                JSONArray mask = new JSONArray();
                for (int idx : coreMask) mask.put(idx);
                o.put("core_sensor_mask", mask);
                String ip = wm == null ? "" : localIp(wm);
                o.put("ip", ip);
                byte[] data = o.toString().getBytes(StandardCharsets.UTF_8);
                // 1) 受限广播 2) 子网定向广播 3) 已配置PC地址的单播兜底（某些路由器过滤广播）。
                try {
                    socket.send(new DatagramPacket(data, data.length, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT));
                } catch (Exception ignored) {
                }
                if (wm != null) {
                    try {
                        DhcpInfo dh = wm.getDhcpInfo();
                        int ipInt = dh.ipAddress, maskInt = dh.netmask;
                        if (ipInt != 0 && maskInt != 0) {
                            int b = (ipInt & maskInt) | (~maskInt);
                            String cast = (b & 0xff) + "." + ((b >> 8) & 0xff) + "." + ((b >> 16) & 0xff) + "." + ((b >> 24) & 0xff);
                            socket.send(new DatagramPacket(data, data.length, InetAddress.getByName(cast), DISCOVERY_PORT));
                        }
                    } catch (Exception ignored) {
                    }
                }
                try {
                    String target = prefs.getString("host", SnapVisionService.connectedHost);
                    if (target != null && !target.trim().isEmpty()) {
                        socket.send(new DatagramPacket(data, data.length, InetAddress.getByName(target.trim()), DISCOVERY_PORT));
                    }
                } catch (Exception ignored) {
                }
            } catch (Exception e) {
                if (running) Log.w(TAG, "beacon send failed: " + e);
            }
            try {
                Thread.sleep(INTERVAL_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
        try {
            socket.close();
        } catch (Exception ignored) {
        }
        Log.i(TAG, "discovery beacon stopped");
    }
}
