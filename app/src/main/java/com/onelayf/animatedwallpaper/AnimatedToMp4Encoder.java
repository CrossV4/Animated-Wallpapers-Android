package com.onelayf.animatedwallpaper;

import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Hardware-accelerated, zero-dependency Bitmap-sequence-to-H.264-MP4 encoder using
 * MediaCodec.createInputSurface(), EGL14, EGLExt.eglPresentationTimeANDROID(), and MediaMuxer.
 * Converts decoded GIF/APNG frames once at import time so runtime wallpaper playback uses
 * ultra-low-CPU hardware decoding.
 */
public final class AnimatedToMp4Encoder {

    private static final String MIME_TYPE = "video/avc";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int MAX_ENCODER_DIMENSION = 1920;
    private static final long MIN_FRAME_DURATION_US = 16_000L;
    private static final long DRAIN_TIMEOUT_US = 10_000L;

    private static final String VERTEX_SHADER =
            "attribute vec2 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    gl_Position = vec4(aPosition, 0.0, 1.0);\n" +
            "    vTexCoord = aTexCoord;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "precision mediump float;\n" +
            "varying vec2 vTexCoord;\n" +
            "uniform sampler2D uTexture;\n" +
            "void main() {\n" +
            "    gl_FragColor = texture2D(uTexture, vTexCoord);\n" +
            "}\n";

    private static final float[] QUAD_POSITIONS = {
            -1.0f, -1.0f,
             1.0f, -1.0f,
            -1.0f,  1.0f,
             1.0f,  1.0f
    };

    // Flip V so Android Bitmap top-left origin renders right-side up in GL texture space.
    private static final float[] QUAD_TEX_COORDS = {
            0.0f, 1.0f,
            1.0f, 1.0f,
            0.0f, 0.0f,
            1.0f, 0.0f
    };

    private final int encWidth;
    private final int encHeight;
    private final FloatBuffer positionBuffer;
    private final FloatBuffer texCoordBuffer;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

    private MediaCodec mediaCodec;
    private MediaMuxer mediaMuxer;
    private Surface inputSurface;
    private int trackIndex = -1;
    private boolean muxerStarted = false;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int programId = 0;
    private int textureId = 0;
    private int aPositionLoc = -1;
    private int aTexCoordLoc = -1;
    private int uTextureLoc = -1;

    private long cumulativePtsUs = 0L;
    private int frameCount = 0;
    private boolean released = false;

    public AnimatedToMp4Encoder(int srcWidth, int srcHeight, String outputPath) throws IOException {
        if (srcWidth <= 0 || srcHeight <= 0 || outputPath == null || outputPath.isEmpty()) {
            throw new IOException("Invalid encoder parameters");
        }

        positionBuffer = ByteBuffer.allocateDirect(QUAD_POSITIONS.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        positionBuffer.put(QUAD_POSITIONS).position(0);

        texCoordBuffer = ByteBuffer.allocateDirect(QUAD_TEX_COORDS.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        texCoordBuffer.put(QUAD_TEX_COORDS).position(0);

        try {
            mediaCodec = MediaCodec.createEncoderByType(MIME_TYPE);
            int[] aligned = computeAlignedDimensions(mediaCodec, srcWidth, srcHeight);
            encWidth = aligned[0];
            encHeight = aligned[1];

            int bitRate = Math.max(2_000_000, Math.min(12_000_000, encWidth * encHeight * 8));
            MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, encWidth, encHeight);
            format.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            mediaCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = mediaCodec.createInputSurface();
            mediaCodec.start();

            mediaMuxer = new MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            initEglAndGl();
        } catch (Throwable t) {
            release();
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            throw new IOException("Failed to initialize H.264 encoder: " + t.getMessage(), t);
        }
    }

    public int getEncodedWidth() {
        return encWidth;
    }

    public int getEncodedHeight() {
        return encHeight;
    }

    public void encodeFrame(Bitmap bitmap, int delayMs) throws IOException {
        if (released || bitmap == null || bitmap.isRecycled()) {
            throw new IOException("Encoder unavailable or invalid bitmap");
        }
        makeCurrent();

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);

        drawCurrentTextureAtPts(cumulativePtsUs);
        drainEncoder(false);

        long durationUs = Math.max(MIN_FRAME_DURATION_US, delayMs * 1000L);
        cumulativePtsUs += durationUs;
        frameCount++;
    }

    public void finish() throws IOException {
        if (released) {
            return;
        }
        try {
            if (frameCount > 0) {
                // Emit one final hold frame so the last frame preserves its full duration before loop.
                makeCurrent();
                drawCurrentTextureAtPts(cumulativePtsUs);
            }
            drainEncoder(true);
        } finally {
            release();
        }
    }

    public void release() {
        if (released) {
            return;
        }
        released = true;

        if (mediaCodec != null) {
            try {
                mediaCodec.stop();
            } catch (Throwable ignored) {
            }
            try {
                mediaCodec.release();
            } catch (Throwable ignored) {
            }
            mediaCodec = null;
        }

        if (mediaMuxer != null) {
            if (muxerStarted) {
                try {
                    mediaMuxer.stop();
                } catch (Throwable ignored) {
                }
            }
            try {
                mediaMuxer.release();
            } catch (Throwable ignored) {
            }
            mediaMuxer = null;
        }

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
            }
            if (textureId != 0) {
                int[] t = {textureId};
                GLES20.glDeleteTextures(1, t, 0);
                textureId = 0;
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

        if (inputSurface != null) {
            try {
                inputSurface.release();
            } catch (Throwable ignored) {
            }
            inputSurface = null;
        }
    }

    private void drawCurrentTextureAtPts(long ptsUs) throws IOException {
        GLES20.glViewport(0, 0, encWidth, encHeight);
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);

        GLES20.glUseProgram(programId);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        GLES20.glUniform1i(uTextureLoc, 0);

        positionBuffer.position(0);
        GLES20.glEnableVertexAttribArray(aPositionLoc);
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, positionBuffer);

        texCoordBuffer.position(0);
        GLES20.glEnableVertexAttribArray(aTexCoordLoc);
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(aPositionLoc);
        GLES20.glDisableVertexAttribArray(aTexCoordLoc);

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsUs * 1000L);
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            throw new IOException("eglSwapBuffers failed during encoding");
        }
    }

    private void drainEncoder(boolean endOfStream) throws IOException {
        if (endOfStream) {
            mediaCodec.signalEndOfInputStream();
        }

        int eosSpinCount = 0;
        while (true) {
            int status = mediaCodec.dequeueOutputBuffer(bufferInfo, DRAIN_TIMEOUT_US);
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream || ++eosSpinCount >= 250) {
                    break;
                }
            } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxerStarted) {
                    throw new IOException("Encoder output format changed twice");
                }
                MediaFormat outFormat = mediaCodec.getOutputFormat();
                trackIndex = mediaMuxer.addTrack(outFormat);
                mediaMuxer.start();
                muxerStarted = true;
            } else if (status >= 0) {
                ByteBuffer encodedData = mediaCodec.getOutputBuffer(status);
                if (encodedData == null) {
                    throw new IOException("Null MediaCodec output buffer");
                }

                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    bufferInfo.size = 0;
                }

                if (bufferInfo.size > 0) {
                    if (!muxerStarted) {
                        throw new IOException("Muxer not started before receiving encoded frames");
                    }
                    encodedData.position(bufferInfo.offset);
                    encodedData.limit(bufferInfo.offset + bufferInfo.size);
                    mediaMuxer.writeSampleData(trackIndex, encodedData, bufferInfo);
                }

                mediaCodec.releaseOutputBuffer(status, false);

                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }
    }

    private void initEglAndGl() throws IOException {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new IOException("Unable to get EGL display");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            eglDisplay = EGL14.EGL_NO_DISPLAY;
            throw new IOException("Unable to initialize EGL");
        }

        EGLConfig config = chooseRecordableConfig(eglDisplay);
        if (config == null) {
            throw new IOException("No recordable EGLConfig found");
        }

        int[] ctxAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
            eglContext = EGL14.EGL_NO_CONTEXT;
            throw new IOException("Unable to create EGL context");
        }

        int[] surfAttrs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, inputSurface, surfAttrs, 0);
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            eglSurface = EGL14.EGL_NO_SURFACE;
            throw new IOException("Unable to create EGL window surface");
        }

        makeCurrent();

        programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        if (programId == 0) {
            throw new IOException("Failed to create GL shader program");
        }

        aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord");
        uTextureLoc = GLES20.glGetUniformLocation(programId, "uTexture");

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        textureId = textures[0];
        if (textureId == 0) {
            throw new IOException("Failed to allocate GL texture");
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private void makeCurrent() throws IOException {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new IOException("eglMakeCurrent failed");
        }
    }

    private static int[] computeAlignedDimensions(MediaCodec codec, int srcW, int srcH) {
        double scale = 1.0;
        int maxSide = Math.max(srcW, srcH);
        if (maxSide > MAX_ENCODER_DIMENSION) {
            scale = (double) MAX_ENCODER_DIMENSION / (double) maxSide;
        } else if (Math.min(srcW, srcH) < 16) {
            scale = 16.0 / (double) Math.min(srcW, srcH);
        }

        int w = (int) Math.round(srcW * scale);
        int h = (int) Math.round(srcH * scale);

        int alignW = 2;
        int alignH = 2;
        int maxW = MAX_ENCODER_DIMENSION;
        int maxH = MAX_ENCODER_DIMENSION;

        try {
            MediaCodecInfo.CodecCapabilities caps =
                    codec.getCodecInfo().getCapabilitiesForType(MIME_TYPE);
            MediaCodecInfo.VideoCapabilities vCaps =
                    (caps != null) ? caps.getVideoCapabilities() : null;
            if (vCaps != null) {
                alignW = Math.max(2, vCaps.getWidthAlignment());
                alignH = Math.max(2, vCaps.getHeightAlignment());
                maxW = Math.min(maxW, vCaps.getSupportedWidths().getUpper());
                maxH = Math.min(maxH, vCaps.getSupportedHeights().getUpper());
            }
        } catch (Throwable ignored) {
        }

        w = alignDimension(w, alignW, maxW);
        h = alignDimension(h, alignH, maxH);
        return new int[] {w, h};
    }

    private static int alignDimension(int value, int align, int maxValue) {
        int clamped = Math.max(align, Math.min(value, maxValue));
        int rounded = Math.round((float) clamped / (float) align) * align;
        if (rounded > maxValue) {
            rounded = (maxValue / align) * align;
        }
        return Math.max(align, rounded);
    }

    private static EGLConfig chooseRecordableConfig(EGLDisplay display) {
        int[][] candidates = {
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL_RECORDABLE_ANDROID, 1,
                        EGL14.EGL_NONE
                },
                {
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_NONE
                }
        };

        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        for (int[] attrs : candidates) {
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
