package com.onelayf.animatedwallpaper;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Zero-copy OpenGL ES 2.0 renderer that samples decoded video frames directly from an
 * OES SurfaceTexture and renders a single scaled quad across the full physical Surface.
 * Pre-allocates all buffers and matrices so steady-state frame rendering creates zero garbage.
 */
public final class VideoGlRenderer {

    private static final String VERTEX_SHADER =
            "attribute vec2 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "uniform vec2 uScale;\n" +
            "uniform vec2 uOffset;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    gl_Position = vec4(aPosition * uScale + uOffset, 0.0, 1.0);\n" +
            "    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTexCoord;\n" +
            "uniform samplerExternalOES uTexture;\n" +
            "void main() {\n" +
            "    gl_FragColor = texture2D(uTexture, vTexCoord);\n" +
            "}\n";

    private static final float[] QUAD_POSITIONS = {
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f
    };

    private static final float[] QUAD_TEX_COORDS = {
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f
    };

    private final FloatBuffer positionBuffer;
    private final FloatBuffer texCoordBuffer;
    private final float[] stMatrix = new float[16];
    private final float[] rotMatrix = new float[16];
    private final float[] finalTexMatrix = new float[16];

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private Surface targetSurface;

    private int programId = 0;
    private int oesTextureId = 0;
    private int aPositionLoc = -1;
    private int aTexCoordLoc = -1;
    private int uScaleLoc = -1;
    private int uOffsetLoc = -1;
    private int uTexMatrixLoc = -1;
    private int uTextureLoc = -1;

    private SurfaceTexture surfaceTexture;

    private int surfaceWidth = 1;
    private int surfaceHeight = 1;
    private int videoWidth = 0;
    private int videoHeight = 0;
    private int videoRotation = 0;
    private ScaleMode scaleMode = ScaleMode.FILL;
    private float panX = 0.0f;
    private float panY = 0.0f;
    private float currentScaleX = 1.0f;
    private float currentScaleY = 1.0f;
    private float currentOffsetX = 0.0f;
    private float currentOffsetY = 0.0f;
    private boolean initialized = false;

    public VideoGlRenderer() {
        positionBuffer = ByteBuffer.allocateDirect(QUAD_POSITIONS.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        positionBuffer.put(QUAD_POSITIONS).position(0);

        texCoordBuffer = ByteBuffer.allocateDirect(QUAD_TEX_COORDS.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        texCoordBuffer.put(QUAD_TEX_COORDS).position(0);

        Matrix.setIdentityM(stMatrix, 0);
        Matrix.setIdentityM(rotMatrix, 0);
        Matrix.setIdentityM(finalTexMatrix, 0);
    }

    public boolean init(Surface surface, int width, int height) {
        release();
        if (surface == null || !surface.isValid()) {
            return false;
        }

        targetSurface = surface;
        surfaceWidth = Math.max(1, width);
        surfaceHeight = Math.max(1, height);

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            release();
            return false;
        }

        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            eglDisplay = EGL14.EGL_NO_DISPLAY;
            release();
            return false;
        }

        EGLConfig config = chooseEglConfig(eglDisplay);
        if (config == null) {
            release();
            return false;
        }

        int[] contextAttrs = {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttrs, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
            eglContext = EGL14.EGL_NO_CONTEXT;
            release();
            return false;
        }

        int[] surfaceAttrs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, surface, surfaceAttrs, 0);
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            eglSurface = EGL14.EGL_NO_SURFACE;
            release();
            return false;
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            release();
            return false;
        }

        programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        if (programId == 0) {
            release();
            return false;
        }

        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord");
        uScaleLoc = GLES20.glGetUniformLocation(programId, "uScale");
        uOffsetLoc = GLES20.glGetUniformLocation(programId, "uOffset");
        uTexMatrixLoc = GLES20.glGetUniformLocation(programId, "uTexMatrix");
        uTextureLoc = GLES20.glGetUniformLocation(programId, "uTexture");

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        oesTextureId = textures[0];
        if (oesTextureId == 0) {
            release();
            return false;
        }

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);

        surfaceTexture = new SurfaceTexture(oesTextureId);
        initialized = true;
        recomputeScale();
        renderBlackFrame();
        return true;
    }

    public boolean isReady() {
        return initialized && targetSurface != null && targetSurface.isValid() && surfaceTexture != null;
    }

    public SurfaceTexture getSurfaceTexture() {
        return surfaceTexture;
    }

    public void resize(int width, int height) {
        surfaceWidth = Math.max(1, width);
        surfaceHeight = Math.max(1, height);
        recomputeScale();
    }

    public void setVideoFormat(int codedWidth, int codedHeight, int rotationDegrees) {
        videoWidth = Math.max(0, codedWidth);
        videoHeight = Math.max(0, codedHeight);
        videoRotation = ScaleCalculator.normalizeRotation(rotationDegrees);
        recomputeScale();
    }

    public void setScaleMode(ScaleMode mode) {
        scaleMode = (mode == null) ? ScaleMode.FILL : mode;
        recomputeScale();
    }

    public void setPan(float panX, float panY) {
        this.panX = ScaleCalculator.clampPan(panX);
        this.panY = ScaleCalculator.clampPan(panY);
        recomputeScale();
    }

    public void updateTexImageOnly() {
        if (!isReady() || !makeCurrent()) {
            return;
        }
        try {
            surfaceTexture.updateTexImage();
            surfaceTexture.getTransformMatrix(stMatrix);
        } catch (Throwable ignored) {
        }
    }

    public boolean renderFrame(boolean updateTexImage) {
        if (!isReady() || !makeCurrent()) {
            return false;
        }

        if (updateTexImage) {
            try {
                surfaceTexture.updateTexImage();
                surfaceTexture.getTransformMatrix(stMatrix);
            } catch (Throwable t) {
                return false;
            }
        }

        int fallbackRot = ScaleCalculator.computeFallbackRotation(stMatrix, videoRotation);
        if (fallbackRot != 0) {
            Matrix.setIdentityM(rotMatrix, 0);
            Matrix.translateM(rotMatrix, 0, 0.5f, 0.5f, 0.0f);
            Matrix.rotateM(rotMatrix, 0, fallbackRot, 0.0f, 0.0f, 1.0f);
            Matrix.translateM(rotMatrix, 0, -0.5f, -0.5f, 0.0f);
            Matrix.multiplyMM(finalTexMatrix, 0, stMatrix, 0, rotMatrix, 0);
        } else {
            System.arraycopy(stMatrix, 0, finalTexMatrix, 0, 16);
        }

        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight);
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glUseProgram(programId);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId);
        GLES20.glUniform1i(uTextureLoc, 0);
        GLES20.glUniform2f(uScaleLoc, currentScaleX, currentScaleY);
        GLES20.glUniform2f(uOffsetLoc, currentOffsetX, currentOffsetY);
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, finalTexMatrix, 0);

        positionBuffer.position(0);
        GLES20.glEnableVertexAttribArray(aPositionLoc);
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, positionBuffer);

        texCoordBuffer.position(0);
        GLES20.glEnableVertexAttribArray(aTexCoordLoc);
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPositionLoc);
        GLES20.glDisableVertexAttribArray(aTexCoordLoc);

        return EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    public void renderBlackFrame() {
        if (!isReady() || !makeCurrent()) {
            return;
        }
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight);
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    public void release() {
        initialized = false;
        if (surfaceTexture != null) {
            try {
                surfaceTexture.setOnFrameAvailableListener(null);
                surfaceTexture.release();
            } catch (Throwable ignored) {
            }
            surfaceTexture = null;
        }

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
            }
            if (oesTextureId != 0) {
                int[] tex = {oesTextureId};
                GLES20.glDeleteTextures(1, tex, 0);
                oesTextureId = 0;
            }
            if (programId != 0) {
                GLES20.glDeleteProgram(programId);
                programId = 0;
            }
            EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
        targetSurface = null;
    }

    private void recomputeScale() {
        ScaleCalculator.Result res = ScaleCalculator.computeTransform(
                surfaceWidth,
                surfaceHeight,
                videoWidth,
                videoHeight,
                videoRotation,
                scaleMode,
                panX,
                panY);
        currentScaleX = res.scaleX;
        currentScaleY = res.scaleY;
        currentOffsetX = res.offsetX;
        currentOffsetY = res.offsetY;
    }

    private boolean makeCurrent() {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY
                || eglSurface == EGL14.EGL_NO_SURFACE
                || eglContext == EGL14.EGL_NO_CONTEXT) {
            return false;
        }
        if (EGL14.eglGetCurrentContext().equals(eglContext)
                && EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW).equals(eglSurface)) {
            return true;
        }
        return EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
    }

    private static EGLConfig chooseEglConfig(EGLDisplay display) {
        int[][] candidateAttribs = {
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                        EGL14.EGL_NONE
                },
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                        EGL14.EGL_NONE
                }
        };

        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        for (int[] attrs : candidateAttribs) {
            if (EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, numConfigs, 0)
                    && numConfigs[0] > 0) {
                return configs[0];
            }
        }
        return null;
    }

    private static int createProgram(String vertexSrc, String fragmentSrc) {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc);
        if (vs == 0) {
            return 0;
        }
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc);
        if (fs == 0) {
            GLES20.glDeleteShader(vs);
            return 0;
        }
        int program = GLES20.glCreateProgram();
        if (program == 0) {
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            return 0;
        }
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);

        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (linked[0] == 0) {
            GLES20.glDeleteProgram(program);
            return 0;
        }
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) {
            return 0;
        }
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            GLES20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }
}
