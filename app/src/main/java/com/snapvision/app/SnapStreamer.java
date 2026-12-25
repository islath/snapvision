package com.snapvision.app;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SnapVision v0.1 视频发送端。
 *
 * Camera2 → MediaCodec(H.264 硬编码 Surface 输入) → 自定义 UDP 分片。
 * 每个编码输出帧作为一个访问单元，拆成最多 1200 字节的 UDP 负载。
 * 接收端把同一 frame_seq 的分片拼回 Annex-B 码流后交给 H.264 解码器。
 */
public final class SnapStreamer {

    public static final String TAG = "SnapVision";
    public static final int WIDTH = 1920;
    public static final int HEIGHT = 1080;
    public static final int FPS = 30;
    public static final int MIN_FPS = 15;
    public static final int MAX_FPS = 30;
    public static final int[] SUPPORTED_FPS = {15, 24, 30};
    public static final String[] SUPPORTED_RESOLUTIONS = {"auto", "1080p", "720p", "540p"};
    public static final int MIN_BITRATE = 500_000;
    public static final int MAX_BITRATE = 12_000_000;
    private static final int FRAGMENT_PAYLOAD = 1200;
    private static final int HEADER_SIZE = 26;
    private static final int MAGIC = 0x31435653; // little-endian bytes: S V C 1 (SnapVision stream v1)
    private static final int PROTOCOL_VERSION = 1;
    private static final long HELLO_INTERVAL_MS = 1000L;

    public interface Listener {
        void onState(String message, boolean active, boolean error);
    }

    public static final class Config {
        public final String host;
        public final int port;
        public volatile int bitrate;
        public final int facing;
        public final int fps;
        /** auto / 1080p / 720p / 540p。实际尺寸由硬件路径（Surface直通 / LEGACY GPU）决定。 */
        public final String resolution;

        public Config(String host, int port, int bitrate, int facing) {
            this(host, port, bitrate, facing, FPS, "auto");
        }

        public Config(String host, int port, int bitrate, int facing, int fps, String resolution) {
            this.host = host;
            this.port = port;
            this.bitrate = bitrate;
            this.facing = facing;
            this.fps = fps;
            this.resolution = resolution == null ? "auto" : resolution;
        }
    }

    public static boolean isValidResolution(String value) {
        if (value == null) return false;
        for (String s : SUPPORTED_RESOLUTIONS) if (s.equals(value)) return true;
        return false;
    }

    public static int normalizeFps(int requested) {
        if (requested <= 0) return FPS;
        int best = SUPPORTED_FPS[0];
        for (int f : SUPPORTED_FPS) {
            if (Math.abs(f - requested) < Math.abs(best - requested)) best = f;
        }
        return best;
    }

    /** 该摄像头在本机实测/驱动可兑现的目标帧率集合。Surface直通路径实测仅稳定30；LEGACY GPU路径支持24/30。 */
    public static int[] fpsOptionsFor(Context context, int facing) {
        return isLegacyCamera(context, facing) ? new int[]{24, 30} : new int[]{30};
    }

    public static int normalizeFpsFor(Context context, int facing, int requested) {
        int[] allowed = fpsOptionsFor(context, facing);
        int best = allowed[0];
        for (int f : allowed) {
            if (Math.abs(f - requested) < Math.abs(best - requested)) best = f;
        }
        return best;
    }

    /** 是否走 Camera2 LEGACY 兼容路径（与 doStart 的判定一致）。 */
    private static boolean isLegacyCamera(Context context, int facing) {
        try {
            CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return false;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer f = ch.get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == facing) {
                    Integer level = ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
                    return level != null && level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /**
     * 把画质档位换算成当前摄像头硬件路径的编码尺寸。
     * Surface 直通路径：1920×1080 / 1280×720 / 960×540（横向传感器，由 PC 按 rotation 旋转显示）。
     * LEGACY GPU 兼容路径：编码器画布本身就是竖直自然方向，因此返回 1088×1440 / 720×960 / 544×720。
     */
    public static int[] dimensionsFor(Context context, int facing, String resolution) {
        boolean legacy = isLegacyCamera(context, facing);
        String q = isValidResolution(resolution) ? resolution : "auto";
        if (legacy) {
            if ("720p".equals(q)) return new int[]{720, 960};
            if ("540p".equals(q)) return new int[]{544, 720};
            return new int[]{1088, 1440};
        }
        if ("720p".equals(q)) return new int[]{1280, 720};
        if ("540p".equals(q)) return new int[]{960, 540};
        return new int[]{WIDTH, HEIGHT};
    }

    /**
     * 从 Camera2 公布的 AE 可用帧率范围里选真正可用的区间。
     * 很多 HAL 不接受任意 [24,24]；例如只提供 [15,24] 时请求 24fps 必须选 [15,24] 才能把上限压到24。
     */
    private static android.util.Range<Integer> chooseCaptureFpsRange(CameraCharacteristics ch, int target) {
        try {
            android.util.Range<Integer>[] ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges != null && ranges.length > 0) {
                Log.i(TAG, "AE available fps ranges=" + Arrays.toString(ranges));
                android.util.Range<Integer> exact = null;
                android.util.Range<Integer> sameUpper = null;
                android.util.Range<Integer> lowerUpper = null;
                for (android.util.Range<Integer> r : ranges) {
                    int lo = r.getLower(), hi = r.getUpper();
                    if (lo > target || hi > target) continue;
                    if (lo == target && hi == target) exact = r;
                    else if (hi == target && (sameUpper == null || lo > sameUpper.getLower())) sameUpper = r;
                    else if (lowerUpper == null || hi > lowerUpper.getUpper()
                            || (hi == lowerUpper.getUpper() && lo > lowerUpper.getLower())) lowerUpper = r;
                }
                if (exact != null) return exact;
                if (sameUpper != null) return sameUpper;
                if (lowerUpper != null) return lowerUpper;
            }
        } catch (Exception e) {
            Log.w(TAG, "query AE fps ranges failed", e);
        }
        return new android.util.Range<>(target, target);
    }

    private final Context appContext;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final HandlerThread bgThread;
    private final Handler bgHandler;

    private volatile boolean encoderRunning;
    private volatile boolean released;
    private Thread drainThread;
    private volatile MediaCodec encoder;
    private Surface encoderSurface;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private android.util.Range<Integer> captureFpsRange;
    private DatagramSocket socket;
    private InetAddress destAddress;
    private int destPort;
    private Config config;
    /** true: CPU 兼容回退，ImageReader(YUV_420_888) → NV12 → 编码器 ByteBuffer 输入。 */
    private boolean byteBufferInputMode = false;
    /** true: Camera2 LEGACY 设备的 GPU 路径，SurfaceTexture → GLES → 编码器 InputSurface。 */
    private boolean gpuInputMode = false;
    private GpuCameraRenderer gpuRenderer;
    private boolean gpuDisabled = false;
    private ImageReader imageReader;
    private byte[] nv12Buffer;
    private boolean inputPlanesLogged = false;
    private long inputFramesQueued = 0;
    private long inputFramesDropped = 0;
    /** 本次推流的实际采集/编码尺寸。Surface 直通为 1920x1080；LEGACY 路径为 HAL 实际支持的对齐尺寸。 */
    private int frameWidth = WIDTH;
    private int frameHeight = HEIGHT;
    private String cameraLabel = "back";
    /** 编码缓冲相对设备自然竖屏的基准旋转（Surface直通为SENSOR_ORIENTATION；LEGACY GPU已转成竖直为0）。 */
    private int rotationDegrees = 90;
    private int lastReportedDisplayRotation = -1;
    private volatile long sessionId = 0L;
    private final Object configLock = new Object();
    private byte[] codecConfig = new byte[0];
    private final AtomicLong frameSeq = new AtomicLong(0);
    private volatile long lastHelloMs = 0L;
    private byte[] sendBuffer;
    /** v0.2.15：编码输出/AU读取/关键帧拼接/分片头的可复用缓冲，稳态发送路径不再每帧分配数组。 */
    private byte[] encodedScratch = new byte[64 * 1024];
    private byte[] keyframeScratch = new byte[128 * 1024];
    private final byte[] headerScratch = new byte[HEADER_SIZE];
    private final ByteBuffer headerBuilder = ByteBuffer.wrap(headerScratch).order(ByteOrder.LITTLE_ENDIAN);
    private final DatagramPacket sendPacket = new DatagramPacket(new byte[0], 0);
    private long statWindowStartNs;
    private int statFrames;
    private long statBytes;
    private double statPipelineMsSum;
    private int statPipelineCount;

    public SnapStreamer(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        this.bgThread = new HandlerThread("SnapVision-Camera");
        this.bgThread.start();
        this.bgHandler = new Handler(bgThread.getLooper());
    }

    public void start(final Config cfg) {
        bgHandler.post(new Runnable() {
            @Override
            public void run() {
                if (released) return;
                if (encoder != null || cameraDevice != null || captureSession != null) {
                    stopInternal(false);
                }
                doStart(cfg);
            }
        });
    }

    public void stop(final boolean notifyUser) {
        bgHandler.post(new Runnable() {
            @Override
            public void run() {
                stopInternal(notifyUser);
            }
        });
    }

    public void release() {
        released = true;
        bgHandler.post(new Runnable() {
            @Override
            public void run() {
                stopInternal(false);
                Looper looper = Looper.myLooper();
                if (looper != null) looper.quitSafely();
            }
        });
    }

    /**
     * 温控自适应：仅调整编码器目标码率，不重开摄像头/编码器，不中断控制通道。
     * 多数 Android 硬件H.264编码器支持 MediaCodec.PARAM_KEY_BIT_RATE；失败时返回false由上层保留原码率。
     */
    public boolean updateBitrateRuntime(int bitrate) {
        final MediaCodec c = encoder;
        final Config cfg = config;
        if (c == null || cfg == null || released || !encoderRunning) return false;
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate);
            c.setParameters(params);
            cfg.bitrate = bitrate;
            Log.i(TAG, "runtime bitrate -> " + bitrate + "bps (no restart)");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "runtime bitrate update failed: " + t);
            return false;
        }
    }

    private void notifyState(final String message, final boolean active, final boolean error) {
        if (released) return;
        Log.i(TAG, "state: " + message);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!released) listener.onState(message, active, error);
            }
        });
    }

    private void doStart(Config cfg) {
        config = cfg;
        lastHelloMs = 0L;
        sessionId = System.currentTimeMillis();
        try {
            socket = new DatagramSocket();
            try {
                socket.setSendBufferSize(2 * 1024 * 1024);
            } catch (Exception ignored) {
            }
            destAddress = InetAddress.getByName(cfg.host);
            destPort = cfg.port;

            CameraManager cm = (CameraManager) appContext.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) throw new IOException("CameraManager 不可用");
            String cameraId = null;
            CameraCharacteristics chosen = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == cfg.facing) {
                    cameraId = id;
                    chosen = ch;
                    break;
                }
            }
            if (cameraId == null) throw new IOException("未找到指定摄像头");
            Integer rotation = chosen.get(CameraCharacteristics.SENSOR_ORIENTATION);
            rotationDegrees = rotation != null ? rotation : 90;
            captureFpsRange = chooseCaptureFpsRange(chosen, cfg.fps);
            Integer hardwareLevel = chosen.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
            // LEGACY 兼容层（如部分老款 Qualcomm 设备（LineageOS 17.1））不接受 MediaCodec InputSurface 直接作为
            // Camera2 输出目标。优先走 SurfaceTexture → GLES → 编码器 InputSurface 的 GPU 桥；
            // 若 EGL/GL 初始化失败，再退回 ImageReader CPU 路径。LIMITED/FULL 设备仍直接零拷贝。
            boolean legacy = hardwareLevel != null
                    && hardwareLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY;
            gpuInputMode = legacy && !gpuDisabled;
            byteBufferInputMode = legacy && gpuDisabled;
            int[] dims = dimensionsFor(appContext, cfg.facing, cfg.resolution);
            if (gpuInputMode) {
                // 部分老款 LEGACY HAL 实际送入 SurfaceTexture 的是 1440x1088 相机缓冲；SurfaceTexture 的变换矩阵
                // 已把它旋成竖直方向（自然尺寸 1088x1440，4:3 传感器画面）。GL 按这个自然比例输出并做
                // 水平翻转，因此 hello 上报 rotation=0，接收端不再二次旋转；不能硬拉成 1088x1920，否则会纵向变形。
                frameWidth = dims[0];
                frameHeight = dims[1];
                rotationDegrees = 0;
            } else if (byteBufferInputMode) {
                // CPU 回退用 HAL 能稳定输出的 1280x720，避免 1440x1088 读回只有约 10fps。
                frameWidth = "540p".equals(cfg.resolution) ? 640 : 1280;
                frameHeight = "540p".equals(cfg.resolution) ? 480 : 720;
            } else {
                frameWidth = dims[0];
                frameHeight = dims[1];
            }
            cameraLabel = cfg.facing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "back";
            Log.i(TAG, "camera id=" + cameraId + " facing=" + cameraLabel + " rotation=" + rotationDegrees
                    + " hardwareLevel=" + hardwareLevel + " inputMode="
                    + (gpuInputMode ? "Legacy-GPU-SurfaceTexture" : (byteBufferInputMode ? "ImageReader-YUV/NV12" : "Surface-zero-copy"))
                    + " targetFps=" + cfg.fps + " AE_RANGE=" + captureFpsRange);

            prepareEncoder(cfg);
            if (gpuInputMode) {
                try {
                    gpuRenderer = new GpuCameraRenderer(encoderSurface, 1920, 1088, frameWidth, frameHeight,
                            cfg.facing == CameraCharacteristics.LENS_FACING_FRONT,
                            new GpuCameraRenderer.Listener() {
                                @Override
                                public void onError(final String message) {
                                    Log.e(TAG, "GPU renderer error: " + message);
                                    bgHandler.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (encoderRunning && !released) fail("GPU渲染失败: " + message);
                                        }
                                    });
                                }
                            });
                } catch (Exception e) {
                    Log.e(TAG, "GPU bridge init failed; falling back to LEGACY CPU path", e);
                    gpuDisabled = true;
                    stopInternal(false);
                    doStart(cfg);
                    return;
                }
            } else if (byteBufferInputMode) {
                imageReader = ImageReader.newInstance(frameWidth, frameHeight, ImageFormat.YUV_420_888, 3);
                imageReader.setOnImageAvailableListener(imageAvailableListener, bgHandler);
                inputPlanesLogged = false;
                inputFramesQueued = 0;
                inputFramesDropped = 0;
            }
            sendHello();
            notifyState("正在打开摄像头（" + cameraLabel + "）…", false, false);
            cm.openCamera(cameraId, cameraStateCallback, bgHandler);
        } catch (Exception e) {
            Log.e(TAG, "start failed", e);
            fail("启动失败: " + e.getMessage());
        }
    }

    private void prepareEncoder(Config cfg) throws IOException {
        // 不同厂商的 OMX 编码器对可选参数接受程度不同。按“功能最全 → 最保守”依次尝试：
        // 0: 指定 Baseline + 码率模式；1: 不指定 profile；2: 两者都不指定，只保留基本参数。
        // Surface直通路径通常一次成功；部分老款 Qualcomm OMX 设备需要走兼容回退。
        Exception lastError = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            MediaCodec codec = null;
            Surface surface = null;
            try {
                codec = MediaCodec.createEncoderByType("video/avc");
                if (attempt == 0) {
                    Log.i(TAG, "encoder=" + codec.getName());
                    logEncoderCapabilities(codec);
                }
                MediaFormat format = MediaFormat.createVideoFormat("video/avc", frameWidth, frameHeight);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, byteBufferInputMode
                        ? MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                        : MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_BIT_RATE, cfg.bitrate);
                format.setInteger(MediaFormat.KEY_FRAME_RATE, cfg.fps);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                int bitrateMode = chooseBitrateMode(codec);
                if (attempt == 0) {
                    format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                }
                if (attempt <= 1) {
                    format.setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode);
                }
                Log.i(TAG, "encoder configure attempt=" + attempt + " format=" + format);
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                if (!byteBufferInputMode) surface = codec.createInputSurface();
                codec.start();
                encoder = codec;
                encoderSurface = surface;
                Log.i(TAG, "encoder ready=" + codec.getName() + " attempt=" + attempt);
                lastError = null;
                break;
            } catch (Exception e) {
                lastError = e;
                Log.w(TAG, "encoder configure attempt=" + attempt + " failed: " + e);
                if (codec != null) {
                    try {
                        codec.release();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        if (lastError != null || encoder == null) {
            throw new IOException("H.264 编码器配置失败: " + lastError);
        }
        synchronized (configLock) {
            codecConfig = new byte[0];
        }
        frameSeq.set(0);
        nv12Buffer = byteBufferInputMode ? new byte[frameWidth * frameHeight * 3 / 2] : null;
        encoderRunning = true;
        sendBuffer = new byte[HEADER_SIZE + FRAGMENT_PAYLOAD];
        drainThread = new Thread(new Runnable() {
            @Override
            public void run() {
                drainLoop();
            }
        }, "SnapVision-EncoderDrain");
        drainThread.start();
    }

    private void logEncoderCapabilities(MediaCodec codec) {
        try {
            MediaCodecInfo.CodecCapabilities caps =
                    codec.getCodecInfo().getCapabilitiesForType("video/avc");
            StringBuilder profiles = new StringBuilder();
            if (caps.profileLevels != null) {
                for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                    if (profiles.length() > 0) profiles.append(',');
                    profiles.append(pl.profile).append('/').append(pl.level);
                }
            }
            MediaCodecInfo.EncoderCapabilities enc = caps.getEncoderCapabilities();
            if (enc != null) {
                Log.i(TAG, "encoder caps colorFormats=" + Arrays.toString(caps.colorFormats)
                        + " profiles(profile/level)=" + profiles
                        + " bitrateModes[CQ=" + enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)
                        + ",VBR=" + enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                        + ",CBR=" + enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                        + ",CBR_FD=" + enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR_FD) + "]");
            }
        } catch (Exception e) {
            Log.w(TAG, "query encoder capabilities failed", e);
        }
    }

    private int chooseBitrateMode(MediaCodec codec) {
        try {
            MediaCodecInfo.CodecCapabilities caps =
                    codec.getCodecInfo().getCapabilitiesForType("video/avc");
            MediaCodecInfo.EncoderCapabilities enc = caps.getEncoderCapabilities();
            if (enc != null && enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                return MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR;
            }
        } catch (Exception e) {
            Log.w(TAG, "query encoder bitrate modes failed", e);
        }
        return MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR;
    }

    /**
     * 仅 LEGACY 路径使用：Camera2 把 YUV_420_888 帧送到 ImageReader，
     * 这里把 Y/U/V 平面打包为紧凑 NV12（COLOR_FormatYUV420SemiPlanar），
     * 再送入编码器的 ByteBuffer 输入队列。PTS 沿用 Image 的 sensor timestamp。
     */
    private final ImageReader.OnImageAvailableListener imageAvailableListener = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) {
            if (!encoderRunning || released) return;
            Image image = null;
            try {
                image = reader.acquireLatestImage();
                if (image != null) queueImageToEncoder(image);
            } catch (Exception e) {
                if (encoderRunning && !released) Log.w(TAG, "ImageReader->encoder failed", e);
            } finally {
                if (image != null) {
                    try {
                        image.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    };

    private void queueImageToEncoder(Image image) {
        final MediaCodec codec = encoder;
        final byte[] out = nv12Buffer;
        if (codec == null || out == null) return;
        if (image.getWidth() != frameWidth || image.getHeight() != frameHeight) {
            inputFramesDropped++;
            if (inputFramesDropped == 1 || inputFramesDropped % 300 == 0) {
                Log.w(TAG, "unexpected image size " + image.getWidth() + "x" + image.getHeight()
                        + " expected=" + frameWidth + "x" + frameHeight + " dropped=" + inputFramesDropped);
            }
            return;
        }
        final Image.Plane[] planes = image.getPlanes();
        if (planes.length < 3) return;
        final ByteBuffer y = planes[0].getBuffer();
        final ByteBuffer u = planes[1].getBuffer();
        final ByteBuffer v = planes[2].getBuffer();
        final int yRowStride = planes[0].getRowStride();
        final int yPixelStride = planes[0].getPixelStride();
        final int uRowStride = planes[1].getRowStride();
        final int uPixelStride = planes[1].getPixelStride();
        final int vRowStride = planes[2].getRowStride();
        final int vPixelStride = planes[2].getPixelStride();
        final int chromaHeight = frameHeight / 2;
        final int chromaWidth = frameWidth / 2;
        final int yBytes = frameWidth * frameHeight;
        final int uvBytes = frameWidth * chromaHeight;
        final int frameBytes = yBytes + uvBytes;
        if (!inputPlanesLogged) {
            inputPlanesLogged = true;
            Log.i(TAG, "YUV image=" + image.getWidth() + "x" + image.getHeight() + " crop=" + image.getCropRect()
                    + " planes Y[rowStride=" + yRowStride + ",pixelStride=" + yPixelStride + ",limit=" + y.limit()
                    + "] U[rowStride=" + uRowStride + ",pixelStride=" + uPixelStride + ",limit=" + u.limit()
                    + "] V[rowStride=" + vRowStride + ",pixelStride=" + vPixelStride + ",limit=" + v.limit() + "]");
        }
        // ---- Luma: 紧凑布局时一次批量拷贝；有行填充时逐行去掉尾部 ----
        if (yPixelStride == 1 && yRowStride == frameWidth) {
            int n = Math.min(yBytes, y.limit());
            y.position(0);
            y.get(out, 0, n);
        } else if (yPixelStride == 1 && yRowStride > frameWidth) {
            for (int row = 0; row < frameHeight; row++) {
                y.position(row * yRowStride);
                y.get(out, row * frameWidth, frameWidth);
            }
        } else {
            int dst = 0;
            for (int row = 0; row < frameHeight; row++) {
                int base = row * yRowStride;
                for (int col = 0; col < frameWidth; col++) {
                    out[dst++] = y.get(base + col * yPixelStride);
                }
            }
        }
        // ---- Chroma: NV12 需要紧凑的 U,V,U,V… 交错。
        // qcom/MTK 等多数 YUV_420_888 实现把 U/V 放在同一块交错内存里，U 平面
        // 从第一个 U 开始连续读出就是 UV 交错流；最后一个 V 可能不在 U 的 limit 内，
        // 需要单独从 V 平面补上。非紧密布局走逐采样交织的通用路径。
        final int uvOffset = yBytes;
        if (uPixelStride == 2 && vPixelStride == 2
                && uRowStride == frameWidth && vRowStride == frameWidth) {
            int copied = Math.min(uvBytes, Math.max(0, u.limit()));
            if (copied > 0) {
                u.position(0);
                u.get(out, uvOffset, copied);
            }
            for (int p = copied; p < uvBytes; p++) {
                int row = p / frameWidth;
                int inRow = p - row * frameWidth;
                int col = inRow / 2;
                if ((inRow & 1) == 0) {
                    out[uvOffset + p] = u.get(row * uRowStride + col * uPixelStride);
                } else {
                    out[uvOffset + p] = v.get(row * vRowStride + col * vPixelStride);
                }
            }
        } else {
            int dst = uvOffset;
            for (int row = 0; row < chromaHeight; row++) {
                int ub = row * uRowStride;
                int vb = row * vRowStride;
                for (int col = 0; col < chromaWidth; col++) {
                    out[dst++] = u.get(ub + col * uPixelStride);
                    out[dst++] = v.get(vb + col * vPixelStride);
                }
            }
        }
        long timestampNs = image.getTimestamp();
        if (timestampNs <= 0) timestampNs = SystemClock.elapsedRealtimeNanos();
        final long ptsUs = timestampNs / 1000L;
        final int index = codec.dequeueInputBuffer(10000);
        if (index < 0) {
            inputFramesDropped++;
            return;
        }
        final ByteBuffer input = codec.getInputBuffer(index);
        if (input == null || input.capacity() < frameBytes) {
            inputFramesDropped++;
            Log.w(TAG, "encoder input buffer unavailable or too small: capacity="
                    + (input == null ? -1 : input.capacity()) + " need=" + frameBytes);
            return;
        }
        input.clear();
        input.put(out, 0, frameBytes);
        codec.queueInputBuffer(index, 0, frameBytes, ptsUs, 0);
        inputFramesQueued++;
        if (inputFramesQueued == 1 || inputFramesQueued % 300 == 0) {
            Log.i(TAG, "NV12 input queued=" + inputFramesQueued + " dropped=" + inputFramesDropped + " ptsUs=" + ptsUs);
        }
    }

    private final CameraDevice.StateCallback cameraStateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(final CameraDevice camera) {
            if (!encoderRunning || released) {
                camera.close();
                return;
            }
            cameraDevice = camera;
            createSession(camera);
        }

        @Override
        public void onDisconnected(final CameraDevice camera) {
            camera.close();
            if (cameraDevice == camera) cameraDevice = null;
            if (encoderRunning && !released) fail("摄像头连接断开");
        }

        @Override
        public void onError(final CameraDevice camera, int error) {
            camera.close();
            if (cameraDevice == camera) cameraDevice = null;
            if (encoderRunning && !released) fail("摄像头错误 code=" + error);
        }
    };

    private void createSession(final CameraDevice camera) {
        try {
            final Surface cameraTarget = gpuInputMode ? gpuRenderer.getCameraSurface()
                    : (byteBufferInputMode ? imageReader.getSurface() : encoderSurface);
            if (cameraTarget == null) throw new IOException("相机输出 Surface 为空");
            camera.createCaptureSession(Collections.singletonList(cameraTarget),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(final CameraCaptureSession session) {
                            if (!encoderRunning || released) {
                                session.close();
                                return;
                            }
                            captureSession = session;
                            try {
                                CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                b.addTarget(cameraTarget);
                                b.set(CaptureRequest.CONTROL_MODE, android.hardware.camera2.CameraMetadata.CONTROL_MODE_AUTO);
                                // 部分 Surface直通设备的 AE 目标帧率范围明确包含 [30,30]；固定 30fps 避免低光降帧。
                                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, captureFpsRange);
                                session.setRepeatingRequest(b.build(), null, bgHandler);
                                notifyState("推流中，等待首帧…", true, false);
                            } catch (Exception e) {
                                Log.e(TAG, "repeating request failed", e);
                                fail("启动采集失败: " + e.getMessage());
                            }
                        }

                        @Override
                        public void onConfigureFailed(final CameraCaptureSession session) {
                            if (encoderRunning && !released) fail("相机会话配置失败");
                        }
                    }, bgHandler);
        } catch (Exception e) {
            Log.e(TAG, "createCaptureSession failed", e);
            fail("创建相机会话失败: " + e.getMessage());
        }
    }

    private void drainLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        statWindowStartNs = System.nanoTime();
        statFrames = 0;
        statBytes = 0;
        statPipelineMsSum = 0;
        statPipelineCount = 0;
        boolean loggedHead = false;
        while (encoderRunning) {
            final MediaCodec codec = encoder;
            if (codec == null) break;
            int index;
            try {
                index = codec.dequeueOutputBuffer(info, 10000);
            } catch (Exception e) {
                if (encoderRunning) Log.w(TAG, "dequeueOutputBuffer ended", e);
                break;
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                try {
                    MediaFormat out = codec.getOutputFormat();
                    Log.i(TAG, "encoder output format=" + out);
                    updateCodecSpecificData(out);
                } catch (Exception e) {
                    Log.w(TAG, "read output format failed", e);
                }
                continue;
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER || index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED || index < 0) {
                continue;
            }
            try {
                ByteBuffer buffer = codec.getOutputBuffer(index);
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset);
                    buffer.limit(info.offset + info.size);
                    final int dataLength = info.size;
                    // 复用编码输出缓冲：仅当遇到更大的帧时扩容，稳态下不再每帧 new byte[]。
                    if (encodedScratch.length < dataLength) encodedScratch = new byte[dataLength];
                    buffer.get(encodedScratch, 0, dataLength);
                    boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (isConfig) {
                        synchronized (configLock) {
                            codecConfig = normalizeAnnexB(Arrays.copyOf(encodedScratch, dataLength));
                        }
                        Log.i(TAG, "codec config " + dataLength + " bytes");
                    } else {
                        if (!loggedHead) {
                            loggedHead = true;
                            Log.i(TAG, "first AU head=" + hexPrefix(encodedScratch, 16) + " size=" + dataLength + " key=" + isKey);
                        }
                        // Surface 编码器的输出 PTS 来自摄像头 sensor timestamp，和 elapsedRealtime 同源，
                        // 因此这里能测出“传感器产生这一帧 → 编码完成可取走”的发送端流水线延迟。
                        long nowUs = SystemClock.elapsedRealtimeNanos() / 1000L;
                        double pipelineMs = (nowUs - info.presentationTimeUs) / 1000.0;
                        sendAccessUnit(encodedScratch, dataLength, isKey, info.presentationTimeUs, pipelineMs);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "drain/send error", e);
            } finally {
                try {
                    codec.releaseOutputBuffer(index, false);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void updateCodecSpecificData(MediaFormat format) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String[] keys = {"csd-0", "csd-1", "csd-2"};
        for (String key : keys) {
            ByteBuffer b = format.getByteBuffer(key);
            if (b == null) continue;
            ByteBuffer copy = b.duplicate();
            copy.position(0);
            byte[] arr = new byte[copy.remaining()];
            copy.get(arr);
            byte[] annex = normalizeAnnexB(arr);
            out.write(annex, 0, annex.length);
            Log.i(TAG, "csd " + key + " " + arr.length + " bytes head=" + hexPrefix(arr, 12));
        }
        if (out.size() > 0) {
            synchronized (configLock) {
                codecConfig = out.toByteArray();
            }
        }
    }

    private void sendAccessUnit(byte[] encodedScratchRef, int encodedLength, boolean key, long ptsUs, double pipelineMs) {
        final DatagramSocket s = socket;
        if (s == null || s.isClosed()) return;
        // 常见硬编直接输出Annex-B：无需复制/转换，直接引用调用方的可复用编码输出槽。
        // 非Annex-B（长度前缀格式）属于兼容兜底，才分配精确数组做一次转换。
        byte[] annex;
        int annexLength;
        if (isAnnexB(encodedScratchRef, encodedLength)) {
            annex = encodedScratchRef;
            annexLength = encodedLength;
        } else {
            byte[] normalized = normalizeAnnexB(Arrays.copyOf(encodedScratchRef, encodedLength));
            annex = normalized;
            annexLength = normalized.length;
        }
        byte[] prefix;
        synchronized (configLock) {
            prefix = codecConfig;
        }
        byte[] payload;
        int total;
        if (key && prefix.length > 0) {
            // 关键帧的CSD配置+IDR拼接复用同一块扩容缓冲；不再每秒分配一块大数组。
            total = prefix.length + annexLength;
            if (keyframeScratch.length < total) keyframeScratch = new byte[total];
            System.arraycopy(prefix, 0, keyframeScratch, 0, prefix.length);
            System.arraycopy(annex, 0, keyframeScratch, prefix.length, annexLength);
            payload = keyframeScratch;
        } else {
            payload = annex;
            total = annexLength;
        }
        int count = (total + FRAGMENT_PAYLOAD - 1) / FRAGMENT_PAYLOAD;
        if (count > 65535) return;
        int sequence = (int) frameSeq.getAndIncrement();
        try {
            long now = System.currentTimeMillis();
            if (key || now - lastHelloMs >= HELLO_INTERVAL_MS) {
                sendHello();
                lastHelloMs = now;
            }
            // 复用header ByteBuffer与byte[]；每个AU只重写固定26字节，不再分配。
            headerBuilder.clear();
            headerBuilder.putInt(MAGIC)
                    .put((byte) (key ? 1 : 0))
                    .put((byte) PROTOCOL_VERSION)
                    .putShort((short) 0)
                    .putShort((short) count)
                    .putInt(sequence)
                    .putLong(ptsUs)
                    .putInt(total);
            int offset = 0;
            sendPacket.setAddress(destAddress);
            sendPacket.setPort(destPort);
            for (int i = 0; i < count; i++) {
                int chunk = Math.min(FRAGMENT_PAYLOAD, total - offset);
                headerScratch[4] = (byte) (key ? 1 : 0);
                headerScratch[5] = (byte) PROTOCOL_VERSION;
                headerScratch[6] = (byte) (i & 0xFF);
                headerScratch[7] = (byte) ((i >>> 8) & 0xFF);
                System.arraycopy(headerScratch, 0, sendBuffer, 0, HEADER_SIZE);
                System.arraycopy(payload, offset, sendBuffer, HEADER_SIZE, chunk);
                sendPacket.setData(sendBuffer, 0, HEADER_SIZE + chunk);
                s.send(sendPacket);
                offset += chunk;
            }
            if (key && sequence == 0) {
                Log.i(TAG, "TX first key seq=0 auBytes=" + total + " encodedBytes=" + encodedLength + " fragments=" + count + " ptsUs=" + ptsUs);
            }
            statFrames++;
            statBytes += total;
            if (pipelineMs >= 0 && pipelineMs < 2000) {
                statPipelineMsSum += pipelineMs;
                statPipelineCount++;
            }
            long elapsed = System.nanoTime() - statWindowStartNs;
            if (elapsed >= 1000000000L) {
                double fps = statFrames * 1e9 / elapsed;
                // bits / second = bytes * 8 / (elapsed nanoseconds / 1e9)
                double mbps = statBytes * 8.0 * 1e9 / elapsed / 1_000_000.0;
                double pipelineAvg = statPipelineCount > 0 ? statPipelineMsSum / statPipelineCount : -1;
                String latencyPart = pipelineAvg >= 0 ? String.format(Locale.US, " · 采集→编码 %.1f ms", pipelineAvg) : "";
                String msg = String.format(Locale.US, "推流中 · %s · %.1f fps · %.2f Mbps%s", cameraLabel, fps, mbps, latencyPart);
                Log.i(TAG, String.format(Locale.US, "STATS fps=%.2f mbps=%.3f pipeline_ms=%.2f frames=%d bytes=%d", fps, mbps, pipelineAvg, statFrames, statBytes));
                notifyState(msg, true, false);
                statFrames = 0;
                statBytes = 0;
                statPipelineMsSum = 0;
                statPipelineCount = 0;
                statWindowStartNs = System.nanoTime();
            }
        } catch (Exception e) {
            Log.w(TAG, "UDP send failed", e);
        }
    }

    private void sendHello() {
        final DatagramSocket s = socket;
        final Config c = config;
        if (s == null || s.isClosed() || c == null) return;
        // 物理方向补偿方向取决于编码缓冲类型：
        // 1) Surface直通/CPU ImageReader 输出的是未校正的传感器原始朝向，rotationDegrees=SENSOR_ORIENTATION。
        //    物理方向逆时针转动（OrientationEventListener数值增大）时，所需补偿是同向增加：
        //    P9后置：竖屏90+0=90°；逆时针横放90+270=0°（原生传感器画面此时已自然朝上）；倒置90+180=270°。
        // 2) LEGACY GPU路径的SurfaceTexture变换矩阵已经把画面转成设备自然竖屏朝上，基准0°。
        //    此时机身顺时针/逆时针旋转多少，PC就要反向补回：display=(0-device+360)%360。
        //    HTC前置实测设备方向90° -> 显示旋转270°，用户确认画面方向正确。
        int deviceOrientation = ((SnapVisionService.deviceOrientationDegrees % 360) + 360) % 360;
        int displayRotation = gpuInputMode
                ? ((rotationDegrees - deviceOrientation) % 360 + 360) % 360
                : ((rotationDegrees + deviceOrientation) % 360 + 360) % 360;
        if (displayRotation != lastReportedDisplayRotation) {
            Log.i(TAG, "orientation metadata: mode=" + (gpuInputMode ? "GPU-already-upright" : "raw-sensor")
                    + " base=" + rotationDegrees + " device=" + deviceOrientation
                    + " -> displayRotation=" + displayRotation);
            lastReportedDisplayRotation = displayRotation;
        }
        String json = String.format(Locale.US,
                "{\"type\":\"hello\",\"protocol\":\"snapvision-udp-v1\",\"version\":%d,\"session\":%d,\"codec\":\"h264\",\"width\":%d,\"height\":%d,\"fps\":%d,\"bitrate\":%d,\"rotation\":%d,\"sensorRotation\":%d,\"deviceOrientation\":%d,\"rotationSource\":\"dynamic\",\"camera\":\"%s\",\"device\":\"%s\"}",
                PROTOCOL_VERSION, sessionId, frameWidth, frameHeight, config.fps, c.bitrate, displayRotation, rotationDegrees, deviceOrientation, cameraLabel,
                (Build.MANUFACTURER + " " + Build.MODEL).replace("\"", "'"));
        try {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            s.send(new DatagramPacket(bytes, bytes.length, destAddress, destPort));
        } catch (Exception e) {
            Log.w(TAG, "send hello failed", e);
        }
    }

    private void fail(String message) {
        Log.e(TAG, message);
        stopInternal(false);
        notifyState(message, false, true);
    }

    private void stopInternal(boolean notifyUser) {
        encoderRunning = false;
        if (captureSession != null) {
            try {
                captureSession.stopRepeating();
            } catch (Exception ignored) {
            }
            try {
                captureSession.close();
            } catch (Exception ignored) {
            }
            captureSession = null;
        }
        if (cameraDevice != null) {
            try {
                cameraDevice.close();
            } catch (Exception ignored) {
            }
            cameraDevice = null;
        }
        if (gpuRenderer != null) {
            gpuRenderer.release();
            gpuRenderer = null;
        }
        if (imageReader != null) {
            try {
                imageReader.setOnImageAvailableListener(null, null);
                imageReader.close();
            } catch (Exception ignored) {
            }
            imageReader = null;
        }
        nv12Buffer = null;
        Thread dt = drainThread;
        drainThread = null;
        if (dt != null && dt != Thread.currentThread()) {
            try {
                dt.join(800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (encoder != null) {
            try {
                encoder.stop();
            } catch (Exception ignored) {
            }
            try {
                encoder.release();
            } catch (Exception ignored) {
            }
            encoder = null;
        }
        if (encoderSurface != null) {
            try {
                encoderSurface.release();
            } catch (Exception ignored) {
            }
            encoderSurface = null;
        }
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
            socket = null;
        }
        synchronized (configLock) {
            codecConfig = new byte[0];
        }
        frameSeq.set(0);
        lastHelloMs = 0L;
        if (notifyUser) notifyState("已停止。点「开始推流」重新连接。", false, false);
    }

    private static boolean isAnnexB(byte[] data) {
        return data != null && isAnnexB(data, data.length);
    }

    private static boolean isAnnexB(byte[] data, int length) {
        if (data == null || length < 3) return false;
        if (data[0] == 0 && data[1] == 0 && data[2] == 1) return true;
        return length >= 4 && data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 1;
    }

    /** 绝大多数 Android 硬编直接输出 Annex-B；这里兼容性处理长度前缀格式。 */
    private static byte[] normalizeAnnexB(byte[] data) {
        if (data == null || isAnnexB(data)) return data;
        if (data.length < 5) return data;
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 16);
        int pos = 0;
        while (pos + 4 <= data.length) {
            int n = ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16)
                    | ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (n <= 0 || n > data.length - pos - 4) return data;
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(1);
            out.write(data, pos + 4, n);
            pos += 4 + n;
        }
        return pos == data.length && out.size() > 0 ? out.toByteArray() : data;
    }

    private static String hexPrefix(byte[] data, int max) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(max, data.length);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.US, "%02X", data[i] & 0xFF));
        }
        return sb.toString();
    }
}
