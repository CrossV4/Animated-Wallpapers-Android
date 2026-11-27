package com.onelayf.animatedwallpaper;

/**
 * Standalone pure-JVM unit tests verifying ScaleCalculator (scaling, overflow panning,
 * drag delta conversion, rotation detection) and ScaleMode behavior.
 */
public final class ScaleCalculatorTest {

    private static final float EPS = 1e-4f;
    private static int passed = 0;

    public static void main(String[] args) {
        testFillLandscapeVideoOnTallPhone();
        testFillTallVideoOn16By9Screen();
        testFillRotatedPortraitVideoOnCutoutScreen();
        testFitLandscapeAndPortrait();
        testStretchAlwaysUnit();
        testOriginalExactPixelRatio();
        testInvalidDimensionsSafeGuard();
        testFallbackRotationDetection();
        testScaleModeFromKey();
        testOverflowPanBoundsAndAxisLocking();
        testOriginalDualAxisPan();
        testApplyDragDeltaPixelToNdc();

        System.out.println("ScaleCalculatorTest: ALL " + passed + " assertions passed.");
    }

    private static void testFillLandscapeVideoOnTallPhone() {
        ScaleCalculator.Result r = ScaleCalculator.computeScale(
                1080, 2400, 1920, 1080, 0, ScaleMode.FILL);
        float expectedX = (1920.0f / 1080.0f) / (1080.0f / 2400.0f);
        assertNear("FILL landscape->tall scaleX", expectedX, r.scaleX);
        assertNear("FILL landscape->tall scaleY", 1.0f, r.scaleY);
        assertTrue("FILL scaleX >= 1.0 (no horizontal black bars)", r.scaleX >= 1.0f - EPS);
        assertTrue("FILL scaleY >= 1.0 (no vertical black bars)", r.scaleY >= 1.0f - EPS);
    }

    private static void testFillTallVideoOn16By9Screen() {
        ScaleCalculator.Result r = ScaleCalculator.computeScale(
                1080, 1920, 1080, 2520, 0, ScaleMode.FILL);
        float expectedY = (1080.0f / 1920.0f) / (1080.0f / 2520.0f);
        assertNear("FILL tall->16:9 scaleX", 1.0f, r.scaleX);
        assertNear("FILL tall->16:9 scaleY", expectedY, r.scaleY);
        assertTrue("FILL scaleY > 1.0", r.scaleY > 1.0f);
    }

    private static void testFillRotatedPortraitVideoOnCutoutScreen() {
        ScaleCalculator.Result r90 = ScaleCalculator.computeScale(
                1080, 2400, 1920, 1080, 90, ScaleMode.FILL);
        assertNear("FILL rotated 90 scaleX", 2400.0f / 1920.0f, r90.scaleX);
        assertNear("FILL rotated 90 scaleY", 1.0f, r90.scaleY);

        ScaleCalculator.Result r270 = ScaleCalculator.computeScale(
                1080, 2400, 1920, 1080, 270, ScaleMode.FILL);
        assertNear("FILL rotated 270 scaleX", 2400.0f / 1920.0f, r270.scaleX);
        assertNear("FILL rotated 270 scaleY", 1.0f, r270.scaleY);
    }

    private static void testFitLandscapeAndPortrait() {
        ScaleCalculator.Result r1 = ScaleCalculator.computeScale(
                1080, 2400, 1920, 1080, 0, ScaleMode.FIT);
        assertNear("FIT wide scaleX", 1.0f, r1.scaleX);
        assertNear("FIT wide scaleY", (1080.0f / 2400.0f) / (1920.0f / 1080.0f), r1.scaleY);
        assertTrue("FIT wide fits within [-1,1]", r1.scaleY < 1.0f);

        ScaleCalculator.Result r2 = ScaleCalculator.computeScale(
                1080, 1920, 1080, 2520, 0, ScaleMode.FIT);
        assertNear("FIT tall scaleY", 1.0f, r2.scaleY);
        assertNear("FIT tall scaleX", (1080.0f / 2520.0f) / (1080.0f / 1920.0f), r2.scaleX);
        assertTrue("FIT tall fits within [-1,1]", r2.scaleX < 1.0f);
    }

    private static void testStretchAlwaysUnit() {
        ScaleCalculator.Result r = ScaleCalculator.computeScale(
                1080, 2400, 1920, 1080, 90, ScaleMode.STRETCH);
        assertNear("STRETCH scaleX", 1.0f, r.scaleX);
        assertNear("STRETCH scaleY", 1.0f, r.scaleY);
    }

    private static void testOriginalExactPixelRatio() {
        ScaleCalculator.Result r = ScaleCalculator.computeScale(
                1080, 2400, 1280, 720, 90, ScaleMode.ORIGINAL);
        assertNear("ORIGINAL scaleX", 720.0f / 1080.0f, r.scaleX);
        assertNear("ORIGINAL scaleY", 1280.0f / 2400.0f, r.scaleY);
    }

    private static void testInvalidDimensionsSafeGuard() {
        ScaleCalculator.Result r1 = ScaleCalculator.computeScale(0, 2400, 1920, 1080, 0, ScaleMode.FILL);
        ScaleCalculator.Result r2 = ScaleCalculator.computeScale(1080, 2400, 0, 1080, 0, ScaleMode.FIT);
        ScaleCalculator.Result r3 = ScaleCalculator.computeScale(1080, -1, 1920, 1080, 0, null);
        assertNear("Invalid surfaceW fallback", 1.0f, r1.scaleX);
        assertNear("Invalid videoW fallback", 1.0f, r2.scaleY);
        assertNear("Invalid surfaceH fallback", 1.0f, r3.scaleX);
    }

    private static void testFallbackRotationDetection() {
        float[] axisAligned = {
                1f, 0f, 0f, 0f,
                0f, -1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 1f, 0f, 1f
        };
        assertEquals("Fallback rotation 90 needed", 90,
                ScaleCalculator.computeFallbackRotation(axisAligned, 90));
        assertEquals("Fallback rotation 180 needed", 180,
                ScaleCalculator.computeFallbackRotation(axisAligned, 180));
        assertEquals("Fallback rotation 0 not needed", 0,
                ScaleCalculator.computeFallbackRotation(axisAligned, 0));

        float[] rotatedBySt = {
                0f, 1f, 0f, 0f,
                1f, 0f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f
        };
        assertEquals("No double-rotation when stMatrix rotated", 0,
                ScaleCalculator.computeFallbackRotation(rotatedBySt, 90));

        float[] flipped180BySt = {
                -1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                1f, 0f, 0f, 1f
        };
        assertEquals("No double-rotation when stMatrix 180-flipped", 0,
                ScaleCalculator.computeFallbackRotation(flipped180BySt, 180));
    }

    private static void testScaleModeFromKey() {
        assertEquals("fill key", ScaleMode.FILL, ScaleMode.fromKey("fill"));
        assertEquals("fit key", ScaleMode.FIT, ScaleMode.fromKey("FIT"));
        assertEquals("stretch key", ScaleMode.STRETCH, ScaleMode.fromKey("stretch"));
        assertEquals("original key", ScaleMode.ORIGINAL, ScaleMode.fromKey("original"));
        assertEquals("null key defaults to FILL", ScaleMode.FILL, ScaleMode.fromKey(null));
        assertEquals("unknown key defaults to FILL", ScaleMode.FILL, ScaleMode.fromKey("zoom"));
    }

    private static void testOverflowPanBoundsAndAxisLocking() {
        // 16:9 (1920x1080) on 1080x2400 in FILL -> horizontal overflow only.
        ScaleCalculator.Result rRight = ScaleCalculator.computeTransform(
                1080, 2400, 1920, 1080, 0, ScaleMode.FILL, 3.0f, 2.0f);
        assertTrue("Can pan X", rRight.canPanX());
        assertTrue("Cannot pan Y", !rRight.canPanY());
        assertNear("Y locked to 0", 0.0f, rRight.offsetY);
        assertNear("X clamped to maxOffsetX", rRight.maxOffsetX, rRight.offsetX);
        // Right edge >= 1.0, left edge <= -1.0 (zero black bars!)
        assertTrue("Left edge covers -1", rRight.offsetX - rRight.scaleX <= -1.0f + EPS);
        assertTrue("Right edge covers +1", rRight.offsetX + rRight.scaleX >= 1.0f - EPS);

        // Tall 1080x2520 on 1080x1920 in FILL -> vertical overflow only.
        ScaleCalculator.Result rTop = ScaleCalculator.computeTransform(
                1080, 1920, 1080, 2520, 0, ScaleMode.FILL, -1.0f, -1.0f);
        assertTrue("Cannot pan X on vertical overflow", !rTop.canPanX());
        assertTrue("Can pan Y on vertical overflow", rTop.canPanY());
        assertNear("X locked to 0", 0.0f, rTop.offsetX);
        assertNear("Y clamped to -maxOffsetY", -rTop.maxOffsetY, rTop.offsetY);
        assertTrue("Bottom edge covers -1", rTop.offsetY - rTop.scaleY <= -1.0f + EPS);
        assertTrue("Top edge covers +1", rTop.offsetY + rTop.scaleY >= 1.0f - EPS);

        // FIT & STRETCH never pan even if non-zero pan passed.
        ScaleCalculator.Result fitRes = ScaleCalculator.computeTransform(
                1080, 2400, 1920, 1080, 0, ScaleMode.FIT, 0.8f, -0.5f);
        assertNear("FIT offsetX is 0", 0.0f, fitRes.offsetX);
        assertNear("FIT offsetY is 0", 0.0f, fitRes.offsetY);

        // NaN/Infinite safety.
        assertNear("NaN pan clamps to 0", 0.0f, ScaleCalculator.clampPan(Float.NaN));
        assertNear("Inf pan clamps to 0", 0.0f, ScaleCalculator.clampPan(Float.POSITIVE_INFINITY));
    }

    private static void testOriginalDualAxisPan() {
        // 4K (3840x2160) on 1080x1920 in ORIGINAL overflows on BOTH X and Y.
        ScaleCalculator.Result r = ScaleCalculator.computeTransform(
                1080, 1920, 3840, 2160, 0, ScaleMode.ORIGINAL, 0.5f, -0.5f);
        assertTrue("ORIGINAL 4K can pan X", r.canPanX());
        assertTrue("ORIGINAL 4K can pan Y", r.canPanY());
        assertNear("ORIGINAL offsetX", 0.5f * r.maxOffsetX, r.offsetX);
        assertNear("ORIGINAL offsetY", -0.5f * r.maxOffsetY, r.offsetY);
        assertTrue("ORIGINAL left covers -1", r.offsetX - r.scaleX <= -1.0f + EPS);
        assertTrue("ORIGINAL right covers +1", r.offsetX + r.scaleX >= 1.0f - EPS);
        assertTrue("ORIGINAL bottom covers -1", r.offsetY - r.scaleY <= -1.0f + EPS);
        assertTrue("ORIGINAL top covers +1", r.offsetY + r.scaleY >= 1.0f - EPS);
    }

    private static void testApplyDragDeltaPixelToNdc() {
        // 1080x2400 screen, 1080x1920 video? No: 1080x2520 on 1080x1920 -> scaleY = 2520/1920 = 1.3125
        // maxOffsetY = 0.3125. Dragging down 150px moves video down -> negative Y offset in GL.
        ScaleCalculator.Result t = ScaleCalculator.computeTransform(
                1080, 1920, 1080, 2520, 0, ScaleMode.FILL, 0.0f, 0.0f);
        float[] next = ScaleCalculator.applyDragDelta(0.0f, 0.0f, 200.0f, 150.0f, 1080, 1920, t);
        // X is locked -> stays 0
        assertNear("Drag X locked", 0.0f, next[0]);
        float expectedPanY = (-2.0f * 150.0f / 1920.0f) / t.maxOffsetY;
        assertNear("Drag Y 1:1 tracking", expectedPanY, next[1]);

        // Huge drag clamps cleanly to [-1, 1]
        float[] clamped = ScaleCalculator.applyDragDelta(0.0f, 0.0f, 0.0f, -5000.0f, 1080, 1920, t);
        assertNear("Drag Y clamped to +1", 1.0f, clamped[1]);
    }

    private static void assertNear(String label, float expected, float actual) {
        if (Float.isNaN(actual) || Float.isInfinite(actual) || Math.abs(expected - actual) > EPS) {
            throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static void assertEquals(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static void assertTrue(String label, boolean condition) {
        if (!condition) {
            throw new AssertionError(label + ": condition was false");
        }
        passed++;
    }
}
