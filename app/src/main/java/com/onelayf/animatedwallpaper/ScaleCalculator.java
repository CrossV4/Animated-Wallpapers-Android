package com.onelayf.animatedwallpaper;

/**
 * Pure Java aspect-ratio, cutout-covering zoom, overflow panning, and fallback rotation math.
 * Contains zero Android framework dependencies so it runs directly on standard JVM tests.
 */
public final class ScaleCalculator {

    private static final float MATRIX_EPSILON = 0.001f;

    public static final class Result {
        public final float scaleX;
        public final float scaleY;
        public final float offsetX;
        public final float offsetY;
        public final float maxOffsetX;
        public final float maxOffsetY;

        public Result(float scaleX, float scaleY) {
            this(scaleX, scaleY, 0.0f, 0.0f,
                    Math.max(0.0f, scaleX - 1.0f),
                    Math.max(0.0f, scaleY - 1.0f));
        }

        public Result(
                float scaleX,
                float scaleY,
                float offsetX,
                float offsetY,
                float maxOffsetX,
                float maxOffsetY) {
            this.scaleX = scaleX;
            this.scaleY = scaleY;
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            this.maxOffsetX = maxOffsetX;
            this.maxOffsetY = maxOffsetY;
        }

        public boolean canPanX() {
            return maxOffsetX > MATRIX_EPSILON;
        }

        public boolean canPanY() {
            return maxOffsetY > MATRIX_EPSILON;
        }
    }

    private ScaleCalculator() {
    }

    /**
     * Clamps normalized pan coordinate to [-1.0, 1.0], guarding against NaN/Infinity.
     */
    public static float clampPan(float value) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return 0.0f;
        }
        return Math.max(-1.0f, Math.min(1.0f, value));
    }

    /**
     * Normalizes an arbitrary rotation in degrees to {0, 90, 180, 270}.
     */
    public static int normalizeRotation(int degrees) {
        int mod = ((degrees % 360) + 360) % 360;
        if (mod >= 45 && mod < 135) {
            return 90;
        } else if (mod >= 135 && mod < 225) {
            return 180;
        } else if (mod >= 225 && mod < 315) {
            return 270;
        }
        return 0;
    }

    /**
     * Returns the display width of the video after applying orientation metadata.
     */
    public static int effectiveWidth(int codedWidth, int codedHeight, int rotationDegrees) {
        int rot = normalizeRotation(rotationDegrees);
        return (rot == 90 || rot == 270) ? codedHeight : codedWidth;
    }

    /**
     * Returns the display height of the video after applying orientation metadata.
     */
    public static int effectiveHeight(int codedWidth, int codedHeight, int rotationDegrees) {
        int rot = normalizeRotation(rotationDegrees);
        return (rot == 90 || rot == 270) ? codedWidth : codedHeight;
    }

    /**
     * Centered convenience wrapper for computeTransform(..., 0f, 0f).
     */
    public static Result computeScale(
            int surfaceWidth,
            int surfaceHeight,
            int codedVideoWidth,
            int codedVideoHeight,
            int rotationDegrees,
            ScaleMode mode) {
        return computeTransform(
                surfaceWidth, surfaceHeight,
                codedVideoWidth, codedVideoHeight,
                rotationDegrees, mode, 0.0f, 0.0f);
    }

    /**
     * Computes NDC quad scale and clamped overflow pan offsets for the full physical surface.
     * Guarantees zero black bars on any overflowing axis:
     *   offsetX - scaleX <= -1.0f  and  offsetX + scaleX >= +1.0f  (when scaleX >= 1.0f)
     *   offsetY - scaleY <= -1.0f  and  offsetY + scaleY >= +1.0f  (when scaleY >= 1.0f)
     */
    public static Result computeTransform(
            int surfaceWidth,
            int surfaceHeight,
            int codedVideoWidth,
            int codedVideoHeight,
            int rotationDegrees,
            ScaleMode mode,
            float panX,
            float panY) {
        if (surfaceWidth <= 0 || surfaceHeight <= 0 || codedVideoWidth <= 0 || codedVideoHeight <= 0) {
            return new Result(1.0f, 1.0f);
        }

        ScaleMode effectiveMode = (mode == null) ? ScaleMode.FILL : mode;
        int vw = effectiveWidth(codedVideoWidth, codedVideoHeight, rotationDegrees);
        int vh = effectiveHeight(codedVideoWidth, codedVideoHeight, rotationDegrees);
        if (vw <= 0 || vh <= 0) {
            return new Result(1.0f, 1.0f);
        }

        float videoAspect = (float) vw / (float) vh;
        float surfaceAspect = (float) surfaceWidth / (float) surfaceHeight;

        float sx;
        float sy;

        switch (effectiveMode) {
            case FILL:
                if (videoAspect > surfaceAspect) {
                    sx = videoAspect / surfaceAspect;
                    sy = 1.0f;
                } else {
                    sx = 1.0f;
                    sy = surfaceAspect / videoAspect;
                }
                break;

            case FIT:
                if (videoAspect > surfaceAspect) {
                    sx = 1.0f;
                    sy = surfaceAspect / videoAspect;
                } else {
                    sx = videoAspect / surfaceAspect;
                    sy = 1.0f;
                }
                break;

            case STRETCH:
                sx = 1.0f;
                sy = 1.0f;
                break;

            case ORIGINAL:
                sx = (float) vw / (float) surfaceWidth;
                sy = (float) vh / (float) surfaceHeight;
                break;

            default:
                sx = 1.0f;
                sy = 1.0f;
                break;
        }

        float maxOx = Math.max(0.0f, sx - 1.0f);
        float maxOy = Math.max(0.0f, sy - 1.0f);
        float ox = clampPan(panX) * maxOx;
        float oy = clampPan(panY) * maxOy;

        return new Result(sx, sy, ox, oy, maxOx, maxOy);
    }

    /**
     * Converts pixel drag deltas (Android Y-down screen space) into updated normalized
     * pan coordinates in [-1.0, 1.0], providing exact 1:1 finger tracking along overflowing axes.
     */
    public static float[] applyDragDelta(
            float currentPanX,
            float currentPanY,
            float dxPixels,
            float dyPixels,
            int surfaceWidth,
            int surfaceHeight,
            Result transform) {
        float nextPanX = clampPan(currentPanX);
        float nextPanY = clampPan(currentPanY);

        if (transform == null) {
            return new float[] { nextPanX, nextPanY };
        }

        if (transform.canPanX() && surfaceWidth > 0) {
            float dNdcX = 2.0f * dxPixels / (float) surfaceWidth;
            nextPanX = clampPan(nextPanX + (dNdcX / transform.maxOffsetX));
        }

        if (transform.canPanY() && surfaceHeight > 0) {
            float dNdcY = -2.0f * dyPixels / (float) surfaceHeight;
            nextPanY = clampPan(nextPanY + (dNdcY / transform.maxOffsetY));
        }

        return new float[] { nextPanX, nextPanY };
    }

    /**
     * Detects whether SurfaceTexture.getTransformMatrix() already applied the video's
     * orientation metadata. Returns the residual rotation in degrees (0, 90, 180, or 270)
     * that the shader matrix still needs to apply, preventing double-rotation.
     */
    public static int computeFallbackRotation(float[] stMatrix, int metadataRotationDegrees) {
        int rot = normalizeRotation(metadataRotationDegrees);
        if (rot == 0 || stMatrix == null || stMatrix.length < 16) {
            return 0;
        }

        if (rot == 90 || rot == 270) {
            boolean stHasQuarterTurn =
                    Math.abs(stMatrix[1]) > MATRIX_EPSILON || Math.abs(stMatrix[4]) > MATRIX_EPSILON;
            return stHasQuarterTurn ? 0 : rot;
        }

        boolean stFlippedX = stMatrix[0] < -MATRIX_EPSILON;
        return stFlippedX ? 0 : 180;
    }
}
