package com.snapvision.app;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Camera2 LEGACY 设备的 GPU 采集桥：
 *
 *   Camera2 → Surface(SurfaceTexture, GL_TEXTURE_EXTERNAL_OES)
 *           → 全屏 GLES2 采样（SurfaceTexture 变换矩阵）
 *           → EGL WindowSurface(MediaCodec 编码器 InputSurface)
 *
 * 整条链路在 GPU 内完成裁剪/缩放/颜色空间转换，不再由 CPU 读回 YUV 或整帧拷贝。
 * EGL 上下文、纹理和 SurfaceTexture 全部属于独立的 "SnapVision-GL" 线程。
 */
final class GpuCameraRenderer {
    private static final String TAG = "SnapVisionGL";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    interface Listener {
        void onError(String message);
    }

    private final Surface encoderSurface;
    /** 相机 SurfaceTexture 生产者缓冲区尺寸（部分机型横向传感器布局 1920x1088）。 */
    private final int bufferWidth;
    private final int bufferHeight;
    /** 编码器输入画布尺寸。LEGACY 模式下为 SurfaceTexture 旋转后的自然竖直尺寸 1088x1440。 */
    private final int outputWidth;
    private final int outputHeight;
    /** 仅前置摄像头需要水平翻转；后置必须保持真实方向，否则切到后摄会镜像。 */
    private final boolean mirrorHorizontal;
    private final Listener listener;
    private final HandlerThread glThread;
    private final Handler glHandler;
    private final CountDownLatch initLatch = new CountDownLatch(1);

    private volatile Throwable initFailure;
    private volatile boolean released;

    // 以下字段只在 GL 线程访问（构造时在 GL 线程完成初始化）。
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface encoderEglSurface = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture cameraTexture;
    private Surface cameraSurface;
    private int textureId;
    private int program;
    private int aPosition;
    private int aTexCoord;
    private int uTexMatrix;
    private FloatBuffer vertexBuffer;
    private FloatBuffer texCoordBuffer;
    private final float[] texMatrix = new float[16];
    private long frameCount;
    private long firstFrameNs;
    private long lastFrameNs;
    private double renderMsSum;
    private int renderMsCount;

    GpuCameraRenderer(Surface encoderSurface, int bufferWidth, int bufferHeight,
                      int outputWidth, int outputHeight, boolean mirrorHorizontal, Listener listener) throws IOException {
        this.encoderSurface = encoderSurface;
        this.bufferWidth = bufferWidth;
        this.bufferHeight = bufferHeight;
        this.outputWidth = outputWidth;
        this.outputHeight = outputHeight;
        this.mirrorHorizontal = mirrorHorizontal;
        this.listener = listener;
        this.glThread = new HandlerThread("SnapVision-GL");
        this.glThread.start();
        this.glHandler = new Handler(glThread.getLooper());
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    initGl();
                } catch (Throwable t) {
                    initFailure = t;
                    Log.e(TAG, "GL init failed", t);
                    releaseGl();
                    if (glThread.getLooper() != null) glThread.getLooper().quitSafely();
                } finally {
                    initLatch.countDown();
                }
            }
        });
        boolean finished;
        try {
            finished = initLatch.await(4, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        if (!finished) {
            throw new IOException("GL 初始化超时");
        }
        if (initFailure != null) {
            throw new IOException("GL 初始化失败: " + initFailure.getMessage());
        }
        Log.i(TAG, "GL bridge ready buffer=" + bufferWidth + "x" + bufferHeight + " output=" + outputWidth + "x" + outputHeight
                + " encoderSurfaceValid=" + encoderSurface.isValid());
    }

    Surface getCameraSurface() {
        return cameraSurface;
    }

    void release() {
        if (released) return;
        released = true;
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                releaseGl();
                if (glThread.getLooper() != null) glThread.getLooper().quitSafely();
            }
        });
        try {
            glThread.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Log.i(TAG, "GL bridge released, frames=" + frameCount);
    }

    private void initGl() throws Exception {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new IOException("eglGetDisplay failed");
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new IOException("eglInitialize failed err=" + EGL14.eglGetError());
        }
        EGLConfig config = chooseConfig(true);
        if (config == null) {
            config = chooseConfig(false);
        }
        if (config == null) throw new IOException("no suitable EGLConfig");
        int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new IOException("eglCreateContext failed err=" + EGL14.eglGetError());
        }
        int[] surfaceAttribs = {EGL14.EGL_NONE};
        encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, encoderSurface, surfaceAttribs, 0);
        if (encoderEglSurface == null || encoderEglSurface == EGL14.EGL_NO_SURFACE) {
            throw new IOException("eglCreateWindowSurface failed err=" + EGL14.eglGetError());
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
            throw new IOException("eglMakeCurrent failed err=" + EGL14.eglGetError());
        }
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                // SurfaceTexture 的帧回调需要 late init 的 Handler；初始化完成后自己重新投递渲染循环。
                startFrameLoop();
            }
        });
    }

    private EGLConfig chooseConfig(boolean recordable) {
        int[] attrs;
        if (recordable) {
            attrs = new int[]{
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
            };
        } else {
            attrs = new int[]{
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_NONE
            };
        }
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        boolean ok = EGL14.eglChooseConfig(eglDisplay, attrs, 0, configs, 0, 1, count, 0);
        if (!ok || count[0] <= 0) {
            Log.w(TAG, "eglChooseConfig recordable=" + recordable + " failed ok=" + ok + " count=" + count[0]
                    + " err=" + EGL14.eglGetError());
            return null;
        }
        return configs[0];
    }

    /** 在 GL 线程上创建 GL 资源；由构造函数投递的 initGl 内调用。 */
    private void startFrameLoop() {
        if (initFailure != null || released) return;
        try {
            program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
            aPosition = GLES20.glGetAttribLocation(program, "aPosition");
            aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord");
            uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
            if (aPosition < 0 || aTexCoord < 0 || uTexMatrix < 0) {
                throw new IOException("shader handles invalid");
            }
            // 前置摄像头经 SurfaceTexture 采样后为水平镜像，需要交换左右顶点翻转一次；
            // 后置摄像头不能翻转，否则会得到镜像画面。
            vertexBuffer = mirrorHorizontal
                    ? floatBuffer(new float[]{1f, -1f, -1f, -1f, 1f, 1f, -1f, 1f})
                    : floatBuffer(new float[]{-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f});
            texCoordBuffer = floatBuffer(new float[]{
                    0f, 0f,
                    1f, 0f,
                    0f, 1f,
                    1f, 1f
            });
            int[] textures = new int[1];
            GLES20.glGenTextures(1, textures, 0);
            textureId = textures[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            checkGl("texture setup");
            cameraTexture = new SurfaceTexture(textureId);
            cameraTexture.setDefaultBufferSize(bufferWidth, bufferHeight);
            cameraTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                @Override
                public void onFrameAvailable(SurfaceTexture surfaceTexture) {
                    if (!released) renderFrame();
                }
            }, glHandler);
            cameraSurface = new Surface(cameraTexture);
            Log.i(TAG, "surfaceTexture ready texture=" + textureId + " defaultSize=" + bufferWidth + "x" + bufferHeight
                    + " viewport=" + outputWidth + "x" + outputHeight);
        } catch (Throwable t) {
            initFailure = t;
            Log.e(TAG, "GL resource setup failed", t);
        } finally {
            initLatch.countDown();
        }
    }

    private void renderFrame() {
        if (released || cameraTexture == null) return;
        long t0 = System.nanoTime();
        try {
            cameraTexture.updateTexImage();
            cameraTexture.getTransformMatrix(texMatrix);
            long timestampNs = cameraTexture.getTimestamp();
            if (timestampNs <= 0) timestampNs = SystemClock.elapsedRealtimeNanos();
            GLES20.glViewport(0, 0, outputWidth, outputHeight);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glDisable(GLES20.GL_CULL_FACE);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
            vertexBuffer.position(0);
            GLES20.glEnableVertexAttribArray(aPosition);
            GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer);
            texCoordBuffer.position(0);
            GLES20.glEnableVertexAttribArray(aTexCoord);
            GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPosition);
            GLES20.glDisableVertexAttribArray(aTexCoord);
            // 让 MediaCodec 输出沿用摄像头 sensor timestamp，而不是 swap 时刻，方便统计真实采集→编码延迟。
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, timestampNs);
            boolean swapped = EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface);
            if (!swapped) {
                throw new IOException("eglSwapBuffers failed err=" + EGL14.eglGetError());
            }
            int err = GLES20.glGetError();
            if (err != GLES20.GL_NO_ERROR) {
                throw new IOException(String.format(Locale.US, "GL error 0x%x", err));
            }
            frameCount++;
            long nowNs = SystemClock.elapsedRealtimeNanos();
            renderMsSum += (System.nanoTime() - t0) / 1e6;
            renderMsCount++;
            if (frameCount == 1) {
                firstFrameNs = nowNs;
                lastFrameNs = nowNs;
                Log.i(TAG, "first GL frame tsNs=" + timestampNs + " nowNs=" + nowNs
                        + " lagMs=" + String.format(Locale.US, "%.1f", (nowNs - timestampNs) / 1e6)
                        + " matrix=" + java.util.Arrays.toString(texMatrix));
            } else if (frameCount % 120 == 0) {
                double elapsed = (nowNs - firstFrameNs) / 1e9;
                Log.i(TAG, String.format(Locale.US, "GL frames=%d avgFps=%.2f avgRenderMs=%.2f lastLagMs=%.1f",
                        frameCount, frameCount / Math.max(elapsed, 1e-6), renderMsSum / Math.max(renderMsCount, 1),
                        (nowNs - timestampNs) / 1e6));
            }
            lastFrameNs = nowNs;
        } catch (Throwable t) {
            Log.e(TAG, "render failed", t);
            if (!released) listener.onError(t.getMessage() == null ? t.toString() : t.getMessage());
        }
    }

    private static FloatBuffer floatBuffer(float[] data) {
        FloatBuffer b = ByteBuffer.allocateDirect(data.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(data).position(0);
        return b;
    }

    private static void checkGl(String step) throws IOException {
        int err = GLES20.glGetError();
        if (err != GLES20.GL_NO_ERROR) throw new IOException(step + " GL error 0x" + Integer.toHexString(err));
    }

    private static int createProgram(String vertexSource, String fragmentSource) throws IOException {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        if (program == 0) throw new IOException("glCreateProgram failed");
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glBindAttribLocation(program, 0, "aPosition");
        GLES20.glBindAttribLocation(program, 1, "aTexCoord");
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (linked[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new IOException("program link failed: " + log);
        }
        return program;
    }

    private static int compileShader(int type, String source) throws IOException {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IOException("shader compile failed: " + log);
        }
        return shader;
    }

    private void releaseGl() {
        try {
            if (eglDisplay != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (cameraSurface != null) {
                    cameraSurface.release();
                    cameraSurface = null;
                }
                if (cameraTexture != null) {
                    cameraTexture.setOnFrameAvailableListener(null);
                    cameraTexture.release();
                    cameraTexture = null;
                }
                if (program != 0) {
                    GLES20.glDeleteProgram(program);
                    program = 0;
                }
                if (textureId != 0) {
                    GLES20.glDeleteTextures(1, new int[]{textureId}, 0);
                    textureId = 0;
                }
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (encoderEglSurface != null && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, encoderEglSurface);
                    encoderEglSurface = EGL14.EGL_NO_SURFACE;
                }
                if (eglContext != null && eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext);
                    eglContext = EGL14.EGL_NO_CONTEXT;
                }
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(eglDisplay);
                eglDisplay = EGL14.EGL_NO_DISPLAY;
            }
        } catch (Throwable t) {
            Log.w(TAG, "releaseGl cleanup error", t);
        }
    }

    private static final String VERTEX_SHADER =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTexCoord;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    gl_Position = aPosition;\n" +
            "    vTexCoord = (uTexMatrix * aTexCoord).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    gl_FragColor = texture2D(sTexture, vTexCoord);\n" +
            "}\n";
}
