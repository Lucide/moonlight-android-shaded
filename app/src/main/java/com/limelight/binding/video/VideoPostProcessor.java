package com.limelight.binding.video;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLExt;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.view.Surface;

import com.limelight.LimeLog;
import com.limelight.R;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

final class VideoPostProcessor {
    private static final int EGL_OPENGL_ES3_BIT_KHR = 0x0040;
    private static final int EGL_CONTEXT_CLIENT_VERSION = 0x3098;
    private static final int EGL_NO_ERROR = 0x3000;

    private final Context context;
    private final Surface outputSurface;
    private final int videoWidth;
    private final int outputWidth;
    private final int outputHeight;
    private final int viewportWidth;
    private final int viewportHeight;
    private final int viewportOffsetX;
    private final int viewportOffsetY;
    private final HandlerThread glThread;
    private final Handler glHandler;
    private final AtomicBoolean framePending = new AtomicBoolean();
    private final AtomicBoolean renderingEnabled = new AtomicBoolean();
    private final AtomicBoolean released = new AtomicBoolean();

    private volatile RuntimeException initializationException;
    private android.opengl.EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private android.opengl.EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private android.opengl.EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture surfaceTexture;
    private Surface decoderSurface;
    private int program;
    private int vertexBuffer;
    private int videoTexture;
    private int compensateTexture;
    private int videoMatrixUniform;
    private int outputSizeUniform;
    private int surfaceSizeUniform;
    private int viewportSizeUniform;
    private int viewportOffsetUniform;
    private int inverseViewportWidthUniform;
    private final float[] videoTransform = new float[16];
    private final Runnable drawFrameRunnable = new Runnable() {
        @Override
        public void run() {
            framePending.set(false);
            if (!released.get() && renderingEnabled.get()) {
                drawFrame();
            }
        }
    };

    VideoPostProcessor(Context context, Surface outputSurface, int videoWidth, int videoHeight,
                       int outputWidth, int outputHeight,
                       int viewportWidth, int viewportHeight,
                       int viewportOffsetX, int viewportOffsetY) {
        this.context = context.getApplicationContext();
        this.outputSurface = outputSurface;
        this.videoWidth = videoWidth;
        this.outputWidth = outputWidth;
        this.outputHeight = outputHeight;
        this.viewportWidth = viewportWidth;
        this.viewportHeight = viewportHeight;
        this.viewportOffsetX = viewportOffsetX;
        this.viewportOffsetY = viewportOffsetY;

        glThread = new HandlerThread("Video - GLES Postprocessor",
                Process.THREAD_PRIORITY_DEFAULT + Process.THREAD_PRIORITY_MORE_FAVORABLE);
        glThread.start();
        glHandler = new Handler(glThread.getLooper());

        CountDownLatch initialized = new CountDownLatch(1);
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    initialize(videoHeight);
                } catch (RuntimeException e) {
                    initializationException = e;
                } finally {
                    initialized.countDown();
                }
            }
        });

        try {
            initialized.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while initializing video postprocessor", e);
        }

        if (initializationException != null) {
            release();
            throw initializationException;
        }

        renderingEnabled.set(true);
    }

    Surface getDecoderSurface() {
        return decoderSurface;
    }

    void stopRendering() {
        renderingEnabled.set(false);
        runOnGlThreadSynchronized(new Runnable() {
            @Override
            public void run() {
                if (surfaceTexture != null) {
                    surfaceTexture.setOnFrameAvailableListener(null);
                }
                glHandler.removeCallbacks(drawFrameRunnable);
                framePending.set(false);
            }
        });
    }

    void release() {
        if (!released.compareAndSet(false, true)) {
            return;
        }

        renderingEnabled.set(false);
        runOnGlThreadSynchronized(new Runnable() {
            @Override
            public void run() {
                releaseGlResources();
            }
        });
        glThread.quitSafely();
        try {
            glThread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LimeLog.warning("Interrupted while releasing video postprocessor");
        }
    }

    private void initialize(int videoHeight) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay.equals(EGL14.EGL_NO_DISPLAY)) {
            throw new RuntimeException("eglGetDisplay failed");
        }

        int[] eglVersions = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, eglVersions, 0, eglVersions, 1)) {
            throw eglException("eglInitialize");
        }

        int[] configAttributes = {
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_NONE
        };
        android.opengl.EGLConfig[] configs = new android.opengl.EGLConfig[1];
        int[] configCount = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, configAttributes, 0, configs, 0,
                configs.length, configCount, 0) || configCount[0] == 0) {
            throw eglException("eglChooseConfig");
        }

        int[] contextAttributes = {
                EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                contextAttributes, 0);
        if (eglContext.equals(EGL14.EGL_NO_CONTEXT)) {
            throw eglException("eglCreateContext");
        }

        int[] surfaceAttributes = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], outputSurface,
                surfaceAttributes, 0);
        if (eglSurface.equals(EGL14.EGL_NO_SURFACE)) {
            throw eglException("eglCreateWindowSurface");
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw eglException("eglMakeCurrent");
        }
        EGL14.eglSwapInterval(eglDisplay, 0);

        program = createProgram(
                loadRawTextResource(R.raw.video_postprocessor_vertex),
                loadRawTextResource(R.raw.video_postprocessor_fragment));
        GLES30.glUseProgram(program);

        int[] textures = new int[2];
        GLES30.glGenTextures(2, textures, 0);
        videoTexture = textures[0];
        compensateTexture = textures[1];

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);

        loadCompensationTexture();
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uVideoTex"), 0);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCompensateTex"), 1);
        videoMatrixUniform = GLES30.glGetUniformLocation(program, "uVideoMatrix");
        outputSizeUniform = GLES30.glGetUniformLocation(program, "uOutputSize");
        surfaceSizeUniform = GLES30.glGetUniformLocation(program, "uSurfaceSize");
        viewportSizeUniform = GLES30.glGetUniformLocation(program, "uViewportSize");
        viewportOffsetUniform = GLES30.glGetUniformLocation(program, "uViewportOffset");
        inverseViewportWidthUniform = GLES30.glGetUniformLocation(
                program, "uInverseViewportWidth");

        int[] outputSurfaceWidth = new int[1];
        int[] outputSurfaceHeight = new int[1];
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH,
                outputSurfaceWidth, 0);
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT,
                outputSurfaceHeight, 0);

        GLES30.glUniform2f(outputSizeUniform, outputWidth, outputHeight);
        GLES30.glUniform2f(surfaceSizeUniform, outputSurfaceWidth[0],
                outputSurfaceHeight[0]);
        GLES30.glUniform2f(viewportSizeUniform, viewportWidth, viewportHeight);
        GLES30.glUniform2f(viewportOffsetUniform, viewportOffsetX,
                outputHeight - viewportOffsetY - viewportHeight);
        GLES30.glUniform1f(inverseViewportWidthUniform,
                1.0f / viewportWidth);

        FloatBuffer vertices = ByteBuffer.allocateDirect(6 * Float.SIZE / Byte.SIZE)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .put(new float[] {
                        -1.0f, -1.0f,
                        3.0f, -1.0f,
                        -1.0f, 3.0f
                });
        vertices.position(0);
        int[] buffers = new int[1];
        GLES30.glGenBuffers(1, buffers, 0);
        vertexBuffer = buffers[0];
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBuffer);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.capacity() * Float.BYTES,
                vertices, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);

        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        checkGlError("postprocessor initialization");

        surfaceTexture = new SurfaceTexture(videoTexture);
        surfaceTexture.setDefaultBufferSize(videoWidth, videoHeight);
        decoderSurface = new Surface(surfaceTexture);
        surfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override
            public void onFrameAvailable(SurfaceTexture ignored) {
                if (renderingEnabled.get() &&
                        framePending.compareAndSet(false, true) &&
                        !glHandler.post(drawFrameRunnable)) {
                    framePending.set(false);
                }
            }
        });
    }

    private void drawFrame() {
        try {
            surfaceTexture.updateTexImage();
            surfaceTexture.getTransformMatrix(videoTransform);

            int[] width = new int[1];
            int[] height = new int[1];
            EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, width, 0);
            EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, height, 0);

            GLES30.glViewport(0, 0, width[0], height[0]);
            GLES30.glUseProgram(program);
            GLES30.glUniformMatrix4fv(videoMatrixUniform, 1, false, videoTransform, 0);
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBuffer);
            GLES30.glEnableVertexAttribArray(0);
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, compensateTexture);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);

            long presentationTimeNanos = surfaceTexture.getTimestamp();
            if (presentationTimeNanos != 0) {
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface,
                        presentationTimeNanos);
            }
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                LimeLog.warning("eglSwapBuffers failed while rendering video: " +
                        eglErrorName(EGL14.eglGetError()));
            }
        } catch (RuntimeException e) {
            LimeLog.severe("Failed to render post-processed video frame");
            e.printStackTrace();
        }
    }

    private void loadCompensationTexture() {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inScaled = false;
        options.inPremultiplied = false;

        Bitmap bitmap;
        try (InputStream stream = context.getAssets().open("compensate.png")) {
            bitmap = BitmapFactory.decodeStream(stream, null, options);
        } catch (IOException e) {
            throw new RuntimeException("Failed to load compensate.png", e);
        }

        if (bitmap == null) {
            throw new RuntimeException("Failed to decode compensate.png");
        }

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, compensateTexture);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER,
                GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER,
                GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S,
                GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T,
                GLES30.GL_CLAMP_TO_EDGE);
        try {
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0);
        } finally {
            bitmap.recycle();
        }
    }

    private String loadRawTextResource(int resourceId) {
        StringBuilder result = new StringBuilder();
        char[] buffer = new char[4096];
        try (Reader reader = new InputStreamReader(
                context.getResources().openRawResource(resourceId), StandardCharsets.UTF_8)) {
            int length;
            while ((length = reader.read(buffer)) != -1) {
                result.append(buffer, 0, length);
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to load shader resource", e);
        }
        return result.toString();
    }

    private static int createProgram(String vertexSource, String fragmentSource) {
        int vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource);
        int fragmentShader;
        try {
            fragmentShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource);
        } catch (RuntimeException e) {
            GLES30.glDeleteShader(vertexShader);
            throw e;
        }
        int program = GLES30.glCreateProgram();
        GLES30.glAttachShader(program, vertexShader);
        GLES30.glAttachShader(program, fragmentShader);
        GLES30.glLinkProgram(program);

        int[] linkStatus = new int[1];
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0);
        if (linkStatus[0] == 0) {
            String log = GLES30.glGetProgramInfoLog(program);
            GLES30.glDeleteProgram(program);
            GLES30.glDeleteShader(vertexShader);
            GLES30.glDeleteShader(fragmentShader);
            throw new RuntimeException("Failed to link GLES postprocessor: " + log);
        }

        GLES30.glDeleteShader(vertexShader);
        GLES30.glDeleteShader(fragmentShader);
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES30.glCreateShader(type);
        GLES30.glShaderSource(shader, source);
        GLES30.glCompileShader(shader);
        int[] compileStatus = new int[1];
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compileStatus, 0);
        if (compileStatus[0] == 0) {
            String log = GLES30.glGetShaderInfoLog(shader);
            GLES30.glDeleteShader(shader);
            throw new RuntimeException("Failed to compile GLES postprocessor shader: " + log);
        }
        return shader;
    }

    private void releaseGlResources() {
        if (eglDisplay.equals(EGL14.EGL_NO_DISPLAY)) {
            return;
        }

        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
        if (decoderSurface != null) {
            decoderSurface.release();
            decoderSurface = null;
        }
        if (surfaceTexture != null) {
            surfaceTexture.setOnFrameAvailableListener(null);
            surfaceTexture.release();
            surfaceTexture = null;
        }
        if (videoTexture != 0 || compensateTexture != 0) {
            GLES30.glDeleteTextures(2, new int[] {videoTexture, compensateTexture}, 0);
            videoTexture = compensateTexture = 0;
        }
        if (vertexBuffer != 0) {
            GLES30.glDeleteBuffers(1, new int[] {vertexBuffer}, 0);
            vertexBuffer = 0;
        }
        if (program != 0) {
            GLES30.glDeleteProgram(program);
            program = 0;
        }
        if (!eglSurface.equals(EGL14.EGL_NO_SURFACE)) {
            EGL14.eglDestroySurface(eglDisplay, eglSurface);
            eglSurface = EGL14.EGL_NO_SURFACE;
        }
        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT);
        if (!eglContext.equals(EGL14.EGL_NO_CONTEXT)) {
            EGL14.eglDestroyContext(eglDisplay, eglContext);
            eglContext = EGL14.EGL_NO_CONTEXT;
        }
        EGL14.eglTerminate(eglDisplay);
        EGL14.eglReleaseThread();
        eglDisplay = EGL14.EGL_NO_DISPLAY;
    }

    private void runOnGlThreadSynchronized(Runnable runnable) {
        if (Thread.currentThread() == glThread) {
            runnable.run();
            return;
        }

        if (!glThread.isAlive()) {
            return;
        }

        CountDownLatch completed = new CountDownLatch(1);
        boolean posted = glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    runnable.run();
                } finally {
                    completed.countDown();
                }
            }
        });
        if (!posted) {
            return;
        }

        try {
            completed.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LimeLog.warning("Interrupted while synchronizing with video postprocessor");
        }
    }

    private static RuntimeException eglException(String operation) {
        return new RuntimeException(operation + " failed: " + eglErrorName(EGL14.eglGetError()));
    }

    private static String eglErrorName(int error) {
        if (error == EGL_NO_ERROR) {
            return "EGL_SUCCESS";
        }
        return String.format("0x%04x", error);
    }

    private static void checkGlError(String operation) {
        int error = GLES30.glGetError();
        if (error != GLES30.GL_NO_ERROR) {
            throw new RuntimeException(operation + " failed: GL error 0x" +
                    Integer.toHexString(error));
        }
    }
}
