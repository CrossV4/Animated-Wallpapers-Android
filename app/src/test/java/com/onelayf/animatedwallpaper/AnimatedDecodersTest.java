package com.onelayf.animatedwallpaper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Pure-JVM unit tests for GifDecoder and ApngParser using synthetically constructed
 * multi-frame GIF89a and APNG binary streams.
 */
public final class AnimatedDecodersTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testGif89aTwoFrameTransparencyAndDelay();
        testApngDetectionParsingAndFrameSynthesis();

        System.out.println("AnimatedDecodersTest: ALL " + passed + " assertions passed.");
    }

    private static void testGif89aTwoFrameTransparencyAndDelay() throws IOException {
        byte[] gifBytes = buildSyntheticTwoFrameGif();
        List<int[]> frames = new ArrayList<>();
        List<Integer> delays = new ArrayList<>();

        int count = GifDecoder.decode(gifBytes, (pixels, width, height, delayMs) -> {
            assertEquals("GIF width", 2, width);
            assertEquals("GIF height", 2, height);
            frames.add(Arrays.copyOf(pixels, pixels.length));
            delays.add(delayMs);
            return true;
        });

        assertEquals("GIF decoded frame count", 2, count);
        assertEquals("GIF collected frame count", 2, frames.size());
        assertEquals("GIF frame 0 delay ms", 50, delays.get(0));
        assertEquals("GIF frame 1 delay ms", 100, delays.get(1));

        // Frame 0: [Red, Red, Green, Green]
        int[] f0 = frames.get(0);
        assertEquals("GIF f0[0]", 0xFFFF0000, f0[0]);
        assertEquals("GIF f0[1]", 0xFFFF0000, f0[1]);
        assertEquals("GIF f0[2]", 0xFF00FF00, f0[2]);
        assertEquals("GIF f0[3]", 0xFF00FF00, f0[3]);

        // Frame 1: pixel indices [0(trans), 2(blue), 0(trans), 2(blue)] over DO_NOT dispose
        // -> pixel[0] stays Red, pixel[1] becomes Blue, pixel[2] stays Green, pixel[3] becomes Blue.
        int[] f1 = frames.get(1);
        assertEquals("GIF f1[0] preserved transparency", 0xFFFF0000, f1[0]);
        assertEquals("GIF f1[1] updated to blue", 0xFF0000FF, f1[1]);
        assertEquals("GIF f1[2] preserved transparency", 0xFF00FF00, f1[2]);
        assertEquals("GIF f1[3] updated to blue", 0xFF0000FF, f1[3]);
    }

    private static void testApngDetectionParsingAndFrameSynthesis() throws IOException {
        byte[] staticPng = buildSyntheticPng(false);
        byte[] apngBytes = buildSyntheticPng(true);

        assertTrue("Static PNG rejected by isAnimatedPng",
                !ApngParser.isAnimatedPng(new ByteArrayInputStream(staticPng)));
        assertTrue("APNG detected by isAnimatedPng",
                ApngParser.isAnimatedPng(new ByteArrayInputStream(apngBytes)));

        ApngParser.ParsedApng parsed = ApngParser.parse(new ByteArrayInputStream(apngBytes));
        assertEquals("APNG canvasW", 16, parsed.canvasWidth);
        assertEquals("APNG canvasH", 16, parsed.canvasHeight);
        assertEquals("APNG numFrames", 2, parsed.numFrames);
        assertEquals("APNG parsed frames", 2, parsed.frames.size());

        ApngParser.FrameSpec f0 = parsed.frames.get(0);
        assertEquals("APNG f0 width", 16, f0.width);
        assertEquals("APNG f0 height", 16, f0.height);
        assertEquals("APNG f0 delay", 100, f0.getDelayMs());
        assertEquals("APNG f0 payload count", 1, f0.idatPayloads.size());

        ApngParser.FrameSpec f1 = parsed.frames.get(1);
        assertEquals("APNG f1 width", 8, f1.width);
        assertEquals("APNG f1 height", 8, f1.height);
        assertEquals("APNG f1 xOffset", 4, f1.xOffset);
        assertEquals("APNG f1 yOffset", 4, f1.yOffset);
        assertEquals("APNG f1 delay", 50, f1.getDelayMs());
        assertEquals("APNG f1 disposeOp", ApngParser.DISPOSE_OP_BACKGROUND, f1.disposeOp);
        assertEquals("APNG f1 blendOp", ApngParser.BLEND_OP_OVER, f1.blendOp);
        assertTrue("APNG f1 fdAT stripped seq bytes",
                Arrays.equals(new byte[] {5, 6, 7}, f1.idatPayloads.get(0)));

        byte[] frame1Png = ApngParser.synthesizeFramePng(parsed, f1);
        verifySynthesizedPngChunks(frame1Png, 8, 8, new byte[] {5, 6, 7});
    }

    private static void verifySynthesizedPngChunks(
            byte[] png, int expectedW, int expectedH, byte[] expectedIdat) {
        assertTrue("PNG sig matches",
                Arrays.equals(Arrays.copyOfRange(png, 0, 8), ApngParser.PNG_SIGNATURE));

        int pos = 8;
        boolean sawIhdr = false;
        boolean sawIdat = false;
        boolean sawIend = false;

        while (pos + 8 <= png.length) {
            int len = ByteBuffer.wrap(png, pos, 4).getInt();
            int type = ByteBuffer.wrap(png, pos + 4, 4).getInt();
            int crcStored = ByteBuffer.wrap(png, pos + 8 + len, 4).getInt();

            CRC32 crc = new CRC32();
            crc.update(png, pos + 4, 4 + len);
            assertEquals("Chunk CRC32 valid", (int) crc.getValue(), crcStored);

            if (type == ApngParser.chunkType("IHDR")) {
                sawIhdr = true;
                assertEquals("Synth IHDR width", expectedW,
                        ByteBuffer.wrap(png, pos + 8, 4).getInt());
                assertEquals("Synth IHDR height", expectedH,
                        ByteBuffer.wrap(png, pos + 12, 4).getInt());
            } else if (type == ApngParser.chunkType("IDAT")) {
                sawIdat = true;
                byte[] actualData = Arrays.copyOfRange(png, pos + 8, pos + 8 + len);
                assertTrue("Synth IDAT matches", Arrays.equals(expectedIdat, actualData));
            } else if (type == ApngParser.chunkType("IEND")) {
                sawIend = true;
            }
            pos += 12 + len;
        }
        assertTrue("Saw IHDR, IDAT, IEND", sawIhdr && sawIdat && sawIend);
    }

    private static byte[] buildSyntheticTwoFrameGif() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("GIF89a".getBytes("US-ASCII"));
        // 2x2 LSD: packed=0x81 (GCT=1, 4 entries), bg=0, aspect=0
        out.write(new byte[] {2, 0, 2, 0, (byte) 0x81, 0, 0});
        // GCT: 0=Red, 1=Green, 2=Blue, 3=Black
        out.write(new byte[] {
                (byte) 255, 0, 0,
                0, (byte) 255, 0,
                0, 0, (byte) 255,
                0, 0, 0
        });

        // Frame 0 GCE: dispose=1, no trans, delay=5cs (50ms)
        out.write(new byte[] {0x21, (byte) 0xF9, 0x04, 0x04, 5, 0, 0, 0});
        // Frame 0 Image Descriptor
        out.write(new byte[] {0x2C, 0, 0, 0, 0, 2, 0, 2, 0, 0});
        out.write(2); // minCodeSize=2 (clear=4, eoi=5)
        byte[] lzw0 = encodeLzwMinCode2(new int[] {0, 0, 1, 1});
        out.write(lzw0.length);
        out.write(lzw0);
        out.write(0);

        // Frame 1 GCE: dispose=1, transparency=1 (index 0), delay=10cs (100ms)
        out.write(new byte[] {0x21, (byte) 0xF9, 0x04, 0x05, 10, 0, 0, 0});
        // Frame 1 Image Descriptor
        out.write(new byte[] {0x2C, 0, 0, 0, 0, 2, 0, 2, 0, 0});
        out.write(2);
        byte[] lzw1 = encodeLzwMinCode2(new int[] {0, 2, 0, 2});
        out.write(lzw1.length);
        out.write(lzw1);
        out.write(0);

        out.write(0x3B);
        return out.toByteArray();
    }

    private static byte[] encodeLzwMinCode2(int[] pixels) {
        // Simple uncompressed-dictionary LZW encoder for minCodeSize=2 (3-bit codes for <=3 symbols).
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int bitBuf = 0;
        int bitCount = 0;
        int codeSize = 3;

        // Clear code = 4
        bitBuf |= (4 << bitCount);
        bitCount += codeSize;

        int available = 6;
        for (int i = 0; i < pixels.length; i++) {
            bitBuf |= (pixels[i] << bitCount);
            bitCount += codeSize;
            while (bitCount >= 8) {
                out.write(bitBuf & 0xFF);
                bitBuf >>= 8;
                bitCount -= 8;
            }
            if (i > 0) {
                available++;
                if ((available & ((1 << codeSize) - 1)) == 0 && available < 4096) {
                    codeSize++;
                }
            }
        }
        // EOI = 5
        bitBuf |= (5 << bitCount);
        bitCount += codeSize;
        while (bitCount > 0) {
            out.write(bitBuf & 0xFF);
            bitBuf >>= 8;
            bitCount -= 8;
        }
        return out.toByteArray();
    }

    private static byte[] buildSyntheticPng(boolean animated) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(ApngParser.PNG_SIGNATURE);

        // IHDR 16x16 RGBA8
        byte[] ihdr = ByteBuffer.allocate(13)
                .putInt(16).putInt(16)
                .put(new byte[] {8, 6, 0, 0, 0})
                .array();
        ApngParser.writeChunk(out, ApngParser.chunkType("IHDR"), ihdr);

        if (animated) {
            byte[] actl = ByteBuffer.allocate(8).putInt(2).putInt(0).array();
            ApngParser.writeChunk(out, ApngParser.chunkType("acTL"), actl);

            byte[] fctl0 = ByteBuffer.allocate(26)
                    .putInt(0).putInt(16).putInt(16).putInt(0).putInt(0)
                    .putShort((short) 1).putShort((short) 10)
                    .put((byte) 0).put((byte) 0)
                    .array();
            ApngParser.writeChunk(out, ApngParser.chunkType("fcTL"), fctl0);
            ApngParser.writeChunk(out, ApngParser.chunkType("IDAT"), new byte[] {1, 2, 3, 4});

            byte[] fctl1 = ByteBuffer.allocate(26)
                    .putInt(1).putInt(8).putInt(8).putInt(4).putInt(4)
                    .putShort((short) 1).putShort((short) 20)
                    .put((byte) ApngParser.DISPOSE_OP_BACKGROUND)
                    .put((byte) ApngParser.BLEND_OP_OVER)
                    .array();
            ApngParser.writeChunk(out, ApngParser.chunkType("fcTL"), fctl1);

            byte[] fdat1 = ByteBuffer.allocate(7).putInt(2).put(new byte[] {5, 6, 7}).array();
            ApngParser.writeChunk(out, ApngParser.chunkType("fdAT"), fdat1);
        } else {
            ApngParser.writeChunk(out, ApngParser.chunkType("IDAT"), new byte[] {1, 2, 3, 4});
        }

        ApngParser.writeChunk(out, ApngParser.chunkType("IEND"), new byte[0]);
        return out.toByteArray();
    }

    private static void assertEquals(String label, int expected, int actual) {
        if (expected != actual) {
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
