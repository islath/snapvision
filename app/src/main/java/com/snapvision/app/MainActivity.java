package com.snapvision.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SnapVision v0.2.3 手机端界面 —— iOS 系统级深色应用风格（Continuity Camera 连接页）。
 *
 * 纯黑/纯色扁平，无阴影无渐变：中央白色大圆内黑色极简相机图标；标题只有“已连接/未连接”两态；
 * 其下第一行暗灰主机名、第二行暗灰 IP；底部较紧凑的等宽白底“暂停”与珊瑚红底带 X 的“断开连接”胶囊按钮。
 * 按钮真实可用：暂停会释放摄像头与传感器、保持前台空闲；断开停止推流但不被电池守护误拉起。
 */
public final class MainActivity extends Activity {
    private static final int REQUEST_PERMISSIONS = 2001;
    private static final String VERSION = "0.2.15";
    private SharedPreferences prefs;
    private SnapVisionView contentView;
    private final Handler ticker = new Handler();
    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (contentView != null) contentView.invalidate();
            ticker.postDelayed(this, 120);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.BLACK);
        window.setNavigationBarColor(Color.BLACK);
        applyImmersiveMode();
        prefs = getSharedPreferences(SnapVisionService.PREFS, MODE_PRIVATE);
        contentView = new SnapVisionView(this);
        contentView.setBackgroundColor(Color.BLACK);
        setContentView(contentView);
        applyIntent(getIntent());
    }

    private void applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveMode();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyIntent(intent);
        if (hasCameraPermission()) startSnapVisionService();
    }

    private void applyIntent(Intent intent) {
        if (intent != null) {
            SharedPreferences.Editor e = prefs.edit();
            boolean changed = false;
            if (intent.hasExtra("host")) {
                e.putString("host", intent.getStringExtra("host"));
                changed = true;
            }
            if (intent.hasExtra("port")) {
                e.putString("port", String.valueOf(intent.getIntExtra("port", 5600)));
                changed = true;
            }
            if (intent.hasExtra("bitrate")) {
                e.putString("bitrate", String.valueOf(intent.getIntExtra("bitrate", 6000000)));
                changed = true;
            }
            String facing = intent.getStringExtra("facing");
            if ("front".equalsIgnoreCase(facing) || "back".equalsIgnoreCase(facing)) {
                e.putString("facing", facing.toLowerCase(Locale.US));
                changed = true;
            }
            if (changed) e.apply();
        }
    }

    private boolean hasCameraPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveMode();
        if (!hasCameraPermission()) {
            requestMissingPermissions();
        } else {
            startSnapVisionService();
        }
        ticker.post(tickRunnable);
    }

    @Override
    protected void onPause() {
        ticker.removeCallbacks(tickRunnable);
        super.onPause();
    }

    private void requestMissingPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        List<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.CAMERA);
        }
        addIfMissing(missing, Manifest.permission.ACTIVITY_RECOGNITION);
        addIfMissing(missing, Manifest.permission.BODY_SENSORS);
        requestPermissions(missing.toArray(new String[0]), REQUEST_PERMISSIONS);
    }

    private void addIfMissing(List<String> list, String permission) {
        try {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) list.add(permission);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_PERMISSIONS) return;
        if (hasCameraPermission()) {
            startSnapVisionService();
        } else {
            Toast.makeText(this, "需要相机权限才能开始图传", Toast.LENGTH_LONG).show();
        }
    }

    private void startSnapVisionService() {
        Intent service = new Intent(this, SnapVisionService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(service);
            else startService(service);
        } catch (Exception e) {
            Toast.makeText(this, "服务启动失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void sendServiceAction(String action) {
        Intent service = new Intent(this, SnapVisionService.class).setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(service);
            else startService(service);
        } catch (Exception e) {
            Toast.makeText(this, "操作失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
        if (contentView != null) contentView.invalidate();
    }

    /** 上方主按钮：正常→暂停；暂停→继续；断开→重新连接。 */
    private void onPrimaryAction() {
        if (SnapVisionService.disconnected) {
            sendServiceAction(SnapVisionService.ACTION_RECONNECT);
        } else if (SnapVisionService.lowBatteryProtected) {
            Toast.makeText(this, "低电量保护中：电量恢复到22%后自动继续", Toast.LENGTH_SHORT).show();
        } else if (SnapVisionService.thermalProtected) {
            Toast.makeText(this, "温控保护中：温度回落后自动继续", Toast.LENGTH_SHORT).show();
        } else if (SnapVisionService.paused) {
            sendServiceAction(SnapVisionService.ACTION_RESUME);
        } else {
            sendServiceAction(SnapVisionService.ACTION_PAUSE);
        }
    }

    private void onDisconnectAction() {
        if (!SnapVisionService.disconnected) sendServiceAction(SnapVisionService.ACTION_DISCONNECT);
    }

    private final class SnapVisionView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF primaryBtn = new RectF();
        private final RectF disconnectBtn = new RectF();
        private int pressed = 0; // 0 无；1 上方按钮；2 下方按钮

        // iOS dark mode 语义色：纯黑、纯白、secondaryLabel 暗灰、珊瑚红（大号粗体白字对比度≥3:1）
        private static final int LABEL_SECONDARY = Color.rgb(142, 142, 147);
        private static final int CORAL_RED = Color.rgb(255, 90, 82);
        private static final int CORAL_RED_PRESSED = Color.rgb(224, 72, 64);

        SnapVisionView(Context context) {
            super(context);
            setClickable(true);
            setFocusable(true);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            final int w = getWidth();
            final int h = getHeight();
            if (w <= 0 || h <= 0) return;

            // 纯黑背景：完全扁平，无渐变、无阴影、无纹理。
            canvas.drawColor(Color.BLACK);

            // 以 1080×1920 的 iOS@3x 视觉基准等比缩放；更高的9:19.5/4K屏只增加上下留白与底部贴边。
            float u = Math.min(w / 1080f, h / 1920f);
            float cx = w / 2f;
            boolean portrait = h >= w;
            float cy = h * (portrait ? 0.47f : 0.42f);

            // ================= 1. 正中央巨大的纯白圆形 + 黑色极简摄像机 =================
            float radius = 225f * u;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(cx, cy, radius, paint);

            // 黑色取景器凸起
            paint.setColor(Color.BLACK);
            float bumpW = 92f * u;
            float bumpH = 38f * u;
            float bumpTop = cy - 89f * u;
            rect.set(cx - bumpW / 2f, bumpTop, cx + bumpW / 2f, bumpTop + bumpH);
            canvas.drawRoundRect(rect, 15f * u, 15f * u, paint);

            // 黑色极简机身
            float bodyW = 252f * u;
            float bodyH = 164f * u;
            float bodyLeft = cx - bodyW / 2f;
            float bodyTop = cy - 75f * u;
            float bodyBottom = bodyTop + bodyH;
            rect.set(bodyLeft, bodyTop, bodyLeft + bodyW, bodyBottom);
            canvas.drawRoundRect(rect, 40f * u, 40f * u, paint);

            // 白色镜头外环 + 黑色镜片 + 极简高光
            float lensCx = cx;
            float lensCy = cy + 7f * u;
            paint.setColor(Color.WHITE);
            canvas.drawCircle(lensCx, lensCy, 57f * u, paint);
            paint.setColor(Color.BLACK);
            canvas.drawCircle(lensCx, lensCy, 40f * u, paint);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(lensCx - 15f * u, lensCy - 15f * u, 9f * u, paint);

            // 取景器右侧的小白点（机身内闪光灯），仍为纯黑白扁平符号
            paint.setColor(Color.WHITE);
            canvas.drawCircle(cx + 86f * u, cy - 41f * u, 7f * u, paint);

            // ================= 2. 文本状态（图标下方，水平居中） =================
            final boolean disconnected = SnapVisionService.disconnected;
            final boolean paused = SnapVisionService.paused;
            String pcName = SnapVisionService.connectedPcName;
            pcName = pcName == null ? "" : pcName.trim();

            // 标题严格只有两态：已连接 / 未连接。暂停仍属于已连接；主机名与IP放在下方两行。
            String title = disconnected ? "未连接" : "已连接";
            // 未连接时不展示上一次的主机名/IP，仅保留“未连接”标题；连接建立后才显示主机信息。
            String line1 = disconnected ? "" : pcName;
            String ip = SnapVisionService.connectedHost == null ? "" : SnapVisionService.connectedHost.trim();
            String line2 = disconnected ? "" : ip;

            float titlePx = 90f * u;
            float titleBase = cy + radius + 116f * u;
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            text.setLetterSpacing(0.0f);
            text.setColor(Color.WHITE);
            float titleMaxWidth = w - 120f * u;
            while (text.measureText(title) > 0 && titlePx > 66f * u) {
                text.setTextSize(titlePx);
                if (text.measureText(title) <= titleMaxWidth) break;
                titlePx -= 2f * u;
            }
            text.setTextSize(titlePx);
            canvas.drawText(title, cx, titleBase, text);

            // 标题下两行：第一行连接的主机名（由PC identify上报），第二行 IP 地址；Apple secondaryLabel 暗灰。
            float descPx = 48f * u;
            float descBase1 = titleBase + 70f * u;
            float descBase2 = descBase1 + 62f * u;
            text.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            text.setColor(LABEL_SECONDARY);
            text.setLetterSpacing(0.02f);
            float descMaxWidth = w - 96f * u;
            for (String line : new String[]{line1, line2}) {
                if (line.isEmpty()) continue; // 主机名或IP获取不到时直接留空，不用占位符或假名字填充。
                float size = descPx;
                text.setTextSize(size);
                while (text.measureText(line) > descMaxWidth && size > 38f * u) {
                    size -= 1f * u;
                    text.setTextSize(size);
                }
                canvas.drawText(line, cx, line == line1 ? descBase1 : descBase2, text);
            }

            // ================= 3. 底部两个垂直堆叠的全圆角胶囊按钮 =================
            // 比上一版更紧凑：宽74.1%（左右各留140px@1080）、高144px@1080；仍满足大号触控目标。
            float btnW = 800f * u;
            float btnH = 144f * u;
            float btnGap = 30f * u;
            float bottomInset = 132f * u;
            float left = cx - btnW / 2f;
            float right = cx + btnW / 2f;
            float disconnectTop = h - bottomInset - btnH;
            float primaryTop = disconnectTop - btnGap - btnH;
            primaryBtn.set(left, primaryTop, right, primaryTop + btnH);
            disconnectBtn.set(left, disconnectTop, right, disconnectTop + btnH);
            float pill = btnH / 2f;

            // 上方：纯白底、黑字
            paint.setColor(pressed == 1 ? Color.rgb(224, 224, 228) : Color.WHITE);
            canvas.drawRoundRect(primaryBtn, pill, pill, paint);

            String primaryLabel = disconnected ? "重新连接"
                    : (SnapVisionService.lowBatteryProtected || SnapVisionService.thermalProtected) ? "保护中"
                    : (paused ? "继续" : "暂停");
            text.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            text.setTextSize(54f * u);
            text.setColor(Color.BLACK);
            text.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics fm = text.getFontMetrics();
            float primaryBaseline = primaryTop + btnH / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(primaryLabel, cx, primaryBaseline, text);

            // 下方：珊瑚红底、白字 + 白色 X 图标
            paint.setColor(pressed == 2 ? CORAL_RED_PRESSED : CORAL_RED);
            canvas.drawRoundRect(disconnectBtn, pill, pill, paint);
            String disconnectLabel = "断开连接";
            text.setColor(Color.WHITE);
            text.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            text.setTextSize(54f * u);
            fm = text.getFontMetrics();
            float labelW = text.measureText(disconnectLabel);
            float iconBox = 30f * u;
            float iconGap = 16f * u;
            float groupW = iconBox + iconGap + labelW;
            float groupLeft = cx - groupW / 2f;
            float iconCx = groupLeft + iconBox / 2f;
            float iconCy = disconnectTop + btnH / 2f;
            float crossR = 13f * u;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(5.4f * u);
            paint.setColor(Color.WHITE);
            canvas.drawLine(iconCx - crossR, iconCy - crossR, iconCx + crossR, iconCy + crossR, paint);
            canvas.drawLine(iconCx + crossR, iconCy - crossR, iconCx - crossR, iconCy + crossR, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setStrokeCap(Paint.Cap.BUTT);
            text.setTextAlign(Paint.Align.LEFT);
            float disconnectBaseline = disconnectTop + btnH / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(disconnectLabel, groupLeft + iconBox + iconGap, disconnectBaseline, text);

            // iOS 底部 Home Indicator：中性灰细条，扁平静态，不参与按钮层级。
            float homeW = 378f * u;
            float homeH = 15f * u;
            float homeCy = h - 34f * u;
            rect.set(cx - homeW / 2f, homeCy - homeH / 2f, cx + homeW / 2f, homeCy + homeH / 2f);
            paint.setColor(Color.rgb(209, 209, 214));
            canvas.drawRoundRect(rect, homeH / 2f, homeH / 2f, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            float x = event.getX();
            float y = event.getY();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (primaryBtn.contains(x, y)) pressed = 1;
                    else if (disconnectBtn.contains(x, y)) pressed = 2;
                    else pressed = 0;
                    invalidate();
                    return pressed != 0;
                case MotionEvent.ACTION_UP:
                    int which = pressed;
                    pressed = 0;
                    invalidate();
                    if (which == 1 && primaryBtn.contains(x, y)) {
                        performClick();
                        onPrimaryAction();
                        return true;
                    }
                    if (which == 2 && disconnectBtn.contains(x, y)) {
                        performClick();
                        onDisconnectAction();
                        return true;
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    pressed = 0;
                    invalidate();
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }
}
