package com.example.vcam;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;

/**
 * Hardware-accelerated OpenGL ES 2.0 Surface wrapper that applies live TransformConfig
 * (size, aspect ratio, zoom, pan) to MediaPlayer video frames before outputting to the target Surface.
 */
public class GlTransformSurface implements SurfaceTexture.OnFrameAvailableListener, TransformConfig.Listener {

    private static final String VERTEX_SHADER =
            "attribute vec2 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "uniform mat4 uSTMatrix;\n" +
            "uniform vec2 uQuadScale;\n" +
            "uniform float uZoom;\n" +
            "uniform vec2 uOffset;\n" +
            "varying vec2 vTexCoord;\n" +
            "varying vec2 vLogicalUv;\n" +
            "void main() {\n" +
            "    gl_Position = vec4(aPosition * uQuadScale, 0.0, 1.0);\n" +
            "    vec2 zoomedUv = (aTexCoord - 0.5) / uZoom + 0.5 - uOffset;\n" +
            "    vLogicalUv = zoomedUv;\n" +
            "    vTexCoord = (uSTMatrix * vec4(zoomedUv, 0.0, 1.0)).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTexCoord;\n" +
            "varying vec2 vLogicalUv;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "void main() {\n" +
            "    if (vLogicalUv.x < 0.0 || vLogicalUv.x > 1.0 || vLogicalUv.y < 0.0 || vLogicalUv.y > 1.0) {\n" +
            "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n" +
            "    } else {\n" +
            "        gl_FragColor = texture2D(sTexture, vTexCoord);\n" +
            "    }\n" +
            "}\n";

    private static final float[] QUAD_DATA = {
            // X, Y, U, V
            -1.0f, -1.0f, 0.0f, 0.0f,
             1.0f, -1.0f, 1.0f, 0.0f,
            -1.0f,  1.0f, 0.0f, 1.0f,
             1.0f,  1.0f, 1.0f, 1.0f
    };

    private final Surface targetSurface;
    private HandlerThread glThread;
    private Handler glHandler;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private int programId = 0;
    private int textureId = 0;
    private int aPositionLoc = -1;
    private int aTexCoordLoc = -1;
    private int uSTMatrixLoc = -1;
    private int uQuadScaleLoc = -1;
    private int uZoomLoc = -1;
    private int uOffsetLoc = -1;

    private FloatBuffer vertexBuffer;
    private final float[] stMatrix = new float[16];
    private final int[] surfaceDims = new int[2];

    private SurfaceTexture inputSurfaceTexture;
    private Surface inputSurface;

    private volatile boolean released = false;
    private volatile boolean initialized = false;
    private volatile boolean hasFrame = false;

    private final Runnable redrawRunnable = new Runnable() {
        @Override
        public void run() {
            if (!released && initialized && hasFrame) {
                drawCurrentFrame();
            }
        }
    };

    private GlTransformSurface(Surface targetSurface) {
        this.targetSurface = targetSurface;
        Matrix.setIdentityM(stMatrix, 0);
    }

    /**
     * Creates and initializes a GlTransformSurface wrapping the target Surface.
     * Returns null if EGL initialization fails so callers can safely fall back to the raw Surface.
     */
    public static GlTransformSurface create(Surface targetSurface) {
        if (targetSurface == null || !targetSurface.isValid()) {
            return null;
        }
        try {
            String desc = targetSurface.toString();
            if (desc != null && (desc.contains("Surface(name=null") || desc.contains("ImageReader"))) {
                return null;
            }
        } catch (Throwable ignored) {
        }
        GlTransformSurface wrapper = new GlTransformSurface(targetSurface);
        if (wrapper.start()) {
            return wrapper;
        }
        wrapper.release();
        return null;
    }

    public Surface getInputSurface() {
        return inputSurface;
    }

    private boolean start() {
        glThread = new HandlerThread("VCAM-GL");
        glThread.setDaemon(true);
        glThread.start();
        glHandler = new Handler(glThread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    initialized = initGl();
                } catch (Throwable t) {
                    XposedBridge.log("【VCAM】[gl-init] " + t);
                    initialized = false;
                } finally {
                    latch.countDown();
                }
            }
        });

        try {
            latch.await(2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }

        if (initialized && inputSurface != null) {
            TransformConfig.addListener(this);
            return true;
        }
        return false;
    }

    private boolean initGl() {
        if (targetSurface == null || !targetSurface.isValid()) {
            return false;
        }
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            return false;
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            return false;
        }

        int[] configAttribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                || numConfigs[0] <= 0) {
            return false;
        }

        int[] contextAttribs = {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            return false;
        }

        int[] surfaceAttribs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], targetSurface, surfaceAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            return false;
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            return false;
        }

        programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        if (programId == 0) {
            return false;
        }

        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord");
        uSTMatrixLoc = GLES20.glGetUniformLocation(programId, "uSTMatrix");
        uQuadScaleLoc = GLES20.glGetUniformLocation(programId, "uQuadScale");
        uZoomLoc = GLES20.glGetUniformLocation(programId, "uZoom");
        uOffsetLoc = GLES20.glGetUniformLocation(programId, "uOffset");

        vertexBuffer = ByteBuffer.allocateDirect(QUAD_DATA.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        vertexBuffer.put(QUAD_DATA);
        vertexBuffer.position(0);

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        textureId = textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        inputSurfaceTexture = new SurfaceTexture(textureId);
        inputSurfaceTexture.setOnFrameAvailableListener(this, glHandler);
        inputSurface = new Surface(inputSurfaceTexture);
        return true;
    }

    @Override
    public void onFrameAvailable(SurfaceTexture surfaceTexture) {
        if (released || !initialized) {
            return;
        }
        try {
            inputSurfaceTexture.updateTexImage();
            inputSurfaceTexture.getTransformMatrix(stMatrix);
            hasFrame = true;
            drawCurrentFrame();
        } catch (Throwable t) {
            XposedBridge.log("【VCAM】[gl-frame] " + t);
        }
    }

    @Override
    public void onTransformChanged() {
        if (!released && initialized && glHandler != null) {
            glHandler.removeCallbacks(redrawRunnable);
            glHandler.post(redrawRunnable);
        }
    }

    private void drawCurrentFrame() {
        if (released || eglSurface == EGL14.EGL_NO_SURFACE || targetSurface == null || !targetSurface.isValid()) {
            return;
        }
        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                return;
            }
            EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, surfaceDims, 0);
            EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, surfaceDims, 1);
            int width = surfaceDims[0];
            int height = surfaceDims[1];
            if (width <= 0 || height <= 0) {
                return;
            }

            GLES20.glViewport(0, 0, width, height);
            GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            GLES20.glUseProgram(programId);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);

            GLES20.glUniformMatrix4fv(uSTMatrixLoc, 1, false, stMatrix, 0);
            GLES20.glUniform2f(uQuadScaleLoc, TransformConfig.getQuadScaleX(), TransformConfig.getQuadScaleY());
            GLES20.glUniform1f(uZoomLoc, TransformConfig.getZoom());
            GLES20.glUniform2f(uOffsetLoc, TransformConfig.getOffsetX(), TransformConfig.getOffsetY());

            vertexBuffer.position(0);
            GLES20.glEnableVertexAttribArray(aPositionLoc);
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);

            vertexBuffer.position(2);
            GLES20.glEnableVertexAttribArray(aTexCoordLoc);
            GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer);

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            GLES20.glDisableVertexAttribArray(aPositionLoc);
            GLES20.glDisableVertexAttribArray(aTexCoordLoc);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);

            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                int err = EGL14.eglGetError();
                if (err == EGL14.EGL_BAD_SURFACE || err == EGL14.EGL_BAD_NATIVE_WINDOW) {
                    released = true;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log("【VCAM】[gl-draw] " + t);
        }
    }

    public void release() {
        if (released && glThread == null) {
            return;
        }
        released = true;
        TransformConfig.removeListener(this);

        final HandlerThread threadToQuit = glThread;
        final Handler handlerRef = glHandler;
        glHandler = null;
        glThread = null;

        if (handlerRef != null && threadToQuit != null && threadToQuit.isAlive()) {
            final CountDownLatch latch = new CountDownLatch(1);
            handlerRef.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        releaseGlInternal();
                    } finally {
                        latch.countDown();
                        try {
                            threadToQuit.quitSafely();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
            try {
                latch.await(250, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
            }
        } else {
            releaseGlInternal();
        }
    }

    private void releaseGlInternal() {
        try {
            if (inputSurfaceTexture != null) {
                inputSurfaceTexture.setOnFrameAvailableListener(null);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (inputSurface != null) {
                inputSurface.release();
                inputSurface = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (inputSurfaceTexture != null) {
                inputSurfaceTexture.release();
                inputSurfaceTexture = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
                    if (textureId != 0) {
                        GLES20.glDeleteTextures(1, new int[]{textureId}, 0);
                        textureId = 0;
                    }
                    if (programId != 0) {
                        GLES20.glDeleteProgram(programId);
                        programId = 0;
                    }
                }
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface);
                    eglSurface = EGL14.EGL_NO_SURFACE;
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext);
                    eglContext = EGL14.EGL_NO_CONTEXT;
                }
                // Never call EGL14.eglTerminate(EGL_DEFAULT_DISPLAY) inside a host process
                EGL14.eglReleaseThread();
                eglDisplay = EGL14.EGL_NO_DISPLAY;
            }
        } catch (Throwable ignored) {
        }
    }

    private static int createProgram(String vertexSource, String fragmentSource) {
        int vertexShader = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        if (vertexShader == 0) {
            return 0;
        }
        int fragmentShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        if (fragmentShader == 0) {
            GLES20.glDeleteShader(vertexShader);
            return 0;
        }
        int program = GLES20.glCreateProgram();
        if (program == 0) {
            return 0;
        }
        GLES20.glAttachShader(program, vertexShader);
        GLES20.glAttachShader(program, fragmentShader);
        GLES20.glLinkProgram(program);
        int[] linkStatus = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0);
        GLES20.glDeleteShader(vertexShader);
        GLES20.glDeleteShader(fragmentShader);
        if (linkStatus[0] != GLES20.GL_TRUE) {
            XposedBridge.log("【VCAM】[gl-link] " + GLES20.glGetProgramInfoLog(program));
            GLES20.glDeleteProgram(program);
            return 0;
        }
        return program;
    }

    private static int loadShader(int shaderType, String source) {
        int shader = GLES20.glCreateShader(shaderType);
        if (shader == 0) {
            return 0;
        }
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            XposedBridge.log("【VCAM】[gl-shader] " + GLES20.glGetShaderInfoLog(shader));
            GLES20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }
}
