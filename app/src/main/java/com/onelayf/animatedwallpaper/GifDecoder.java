package com.onelayf.animatedwallpaper;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Pure Java, zero-dependency GIF87a / GIF89a streaming decoder.
 * Handles Global/Local Color Tables, LZW decompression, 4-pass interlacing,
 * transparency, Graphic Control Extensions, and all frame disposal modes.
 */
public final class GifDecoder {

    public interface FrameListener {
        /**
         * Receives each composited ARGB_8888 frame (canvasWidth * canvasHeight).
         * Return false to abort decoding early.
         */
        boolean onFrame(int[] argbPixels, int width, int height, int delayMs) throws IOException;
    }

    private static final int MAX_DIMENSION = 4096;
    private static final int MAX_FRAMES = 1500;
    private static final int MAX_STACK_SIZE = 4096;

    private static final int DISPOSE_NONE = 0;
    private static final int DISPOSE_DO_NOT = 1;
    private static final int DISPOSE_BACKGROUND = 2;
    private static final int DISPOSE_PREVIOUS = 3;

    private GifDecoder() {
    }

    public static int decode(byte[] data, FrameListener listener) throws IOException {
        if (data == null || listener == null) {
            throw new IOException("Invalid GIF input");
        }
        return decode(new ByteArrayInputStream(data), listener);
    }

    public static int decode(InputStream in, FrameListener listener) throws IOException {
        if (in == null || listener == null) {
            throw new IOException("Invalid GIF stream");
        }

        Reader reader = new Reader(in);
        String header = reader.readAscii(6);
        if (!"GIF87a".equals(header) && !"GIF89a".equals(header)) {
            throw new IOException("Not a valid GIF header: " + header);
        }

        int width = reader.readU16();
        int height = reader.readU16();
        if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw new IOException("Unsupported GIF dimensions: " + width + "x" + height);
        }

        int lsdPacked = reader.readU8();
        reader.readU8(); // background color index
        reader.readU8(); // pixel aspect ratio

        boolean hasGct = (lsdPacked & 0x80) != 0;
        int gctCount = 1 << ((lsdPacked & 0x07) + 1);
        int[] gct = new int[256];
        if (hasGct) {
            reader.readColorTable(gct, gctCount);
        }

        int[] lct = new int[256];
        int[] canvas = new int[width * height];
        int[] prevCanvas = null;

        int gceDispose = DISPOSE_NONE;
        boolean gceTransparency = false;
        int gceTransIndex = 0;
        int gceDelayMs = 100;

        int prevDispose = DISPOSE_NONE;
        int prevX = 0;
        int prevY = 0;
        int prevW = 0;
        int prevH = 0;

        byte[] blockBuf = new byte[256];
        int[] prefix = new int[MAX_STACK_SIZE];
        byte[] suffix = new byte[MAX_STACK_SIZE];
        byte[] pixelStack = new byte[MAX_STACK_SIZE + 1];

        int frameCount = 0;
        boolean done = false;

        while (!done && frameCount < MAX_FRAMES) {
            int code = reader.readU8Safe();
            if (code < 0 || code == 0x3B) {
                break;
            }

            if (code == 0x21) {
                int label = reader.readU8();
                if (label == 0xF9) {
                    int blockSize = reader.readU8();
                    if (blockSize == 4) {
                        int packed = reader.readU8();
                        gceDispose = (packed >> 2) & 0x07;
                        if (gceDispose == 0) {
                            gceDispose = DISPOSE_DO_NOT;
                        }
                        gceTransparency = (packed & 0x01) != 0;
                        int delayCs = reader.readU16();
                        gceDelayMs = (delayCs <= 0) ? 100 : Math.max(20, delayCs * 10);
                        gceTransIndex = reader.readU8();
                        int terminator = reader.readU8();
                        if (terminator != 0) {
                            reader.skipSubBlocks();
                        }
                    } else {
                        reader.skipFully(blockSize);
                        reader.skipSubBlocks();
                    }
                } else {
                    reader.skipSubBlocks();
                }
            } else if (code == 0x2C) {
                int ix = reader.readU16();
                int iy = reader.readU16();
                int iw = reader.readU16();
                int ih = reader.readU16();
                int imgPacked = reader.readU8();

                boolean hasLct = (imgPacked & 0x80) != 0;
                boolean interlaced = (imgPacked & 0x40) != 0;
                int lctCount = 1 << ((imgPacked & 0x07) + 1);

                int[] activeTable = gct;
                if (hasLct) {
                    reader.readColorTable(lct, lctCount);
                    activeTable = lct;
                }

                // Apply previous frame disposal before rendering the current frame.
                if (prevDispose == DISPOSE_BACKGROUND) {
                    clearRect(canvas, width, height, prevX, prevY, prevW, prevH);
                } else if (prevDispose == DISPOSE_PREVIOUS && prevCanvas != null) {
                    System.arraycopy(prevCanvas, 0, canvas, 0, canvas.length);
                }

                // Save snapshot if the current frame requests DISPOSE_PREVIOUS after display.
                if (gceDispose == DISPOSE_PREVIOUS) {
                    if (prevCanvas == null) {
                        prevCanvas = new int[canvas.length];
                    }
                    System.arraycopy(canvas, 0, prevCanvas, 0, canvas.length);
                }

                decodeLzwImage(
                        reader,
                        blockBuf,
                        prefix,
                        suffix,
                        pixelStack,
                        canvas,
                        width,
                        height,
                        ix,
                        iy,
                        iw,
                        ih,
                        interlaced,
                        activeTable,
                        gceTransparency,
                        gceTransIndex);

                frameCount++;
                if (!listener.onFrame(canvas, width, height, gceDelayMs)) {
                    done = true;
                }

                prevDispose = gceDispose;
                prevX = ix;
                prevY = iy;
                prevW = iw;
                prevH = ih;

                // Reset GCE for next frame.
                gceDispose = DISPOSE_NONE;
                gceTransparency = false;
                gceTransIndex = 0;
                gceDelayMs = 100;
            }
        }

        if (frameCount == 0) {
            throw new IOException("GIF contains zero frames");
        }
        return frameCount;
    }

    private static void clearRect(
            int[] canvas, int canvasW, int canvasH, int rx, int ry, int rw, int rh) {
        int startX = Math.max(0, rx);
        int startY = Math.max(0, ry);
        int endX = Math.min(canvasW, rx + rw);
        int endY = Math.min(canvasH, ry + rh);
        if (startX >= endX || startY >= endY) {
            return;
        }
        for (int y = startY; y < endY; y++) {
            int rowOffset = y * canvasW;
            Arrays.fill(canvas, rowOffset + startX, rowOffset + endX, 0x00000000);
        }
    }

    private static void decodeLzwImage(
            Reader reader,
            byte[] blockBuf,
            int[] prefix,
            byte[] suffix,
            byte[] pixelStack,
            int[] canvas,
            int canvasW,
            int canvasH,
            int ix,
            int iy,
            int iw,
            int ih,
            boolean interlaced,
            int[] colorTable,
            boolean transparency,
            int transIndex) throws IOException {

        int minCodeSize = reader.readU8();
        if (minCodeSize < 1 || minCodeSize > 11) {
            reader.skipSubBlocks();
            return;
        }

        int clearCode = 1 << minCodeSize;
        int eoiCode = clearCode + 1;
        int available = clearCode + 2;
        int oldCode = -1;
        int codeSize = minCodeSize + 1;
        int codeMask = (1 << codeSize) - 1;

        for (int code = 0; code < clearCode; code++) {
            prefix[code] = 0;
            suffix[code] = (byte) code;
        }

        int datum = 0;
        int bits = 0;
        int count = 0;
        int bi = 0;
        int top = 0;
        int first = 0;

        int totalPixels = iw * ih;
        int pixelIndex = 0;
        int pass = 1;
        int inc = 8;
        int iline = 0;

        while (pixelIndex < totalPixels) {
            if (top == 0) {
                if (bits < codeSize) {
                    if (count == 0) {
                        count = reader.readSubBlock(blockBuf);
                        if (count <= 0) {
                            break;
                        }
                        bi = 0;
                    }
                    datum += (blockBuf[bi] & 0xFF) << bits;
                    bits += 8;
                    bi++;
                    count--;
                    continue;
                }

                int code = datum & codeMask;
                datum >>= codeSize;
                bits -= codeSize;

                if (code > available || code == eoiCode) {
                    break;
                }

                if (code == clearCode) {
                    codeSize = minCodeSize + 1;
                    codeMask = (1 << codeSize) - 1;
                    available = clearCode + 2;
                    oldCode = -1;
                    continue;
                }

                if (oldCode == -1) {
                    pixelStack[top++] = suffix[code];
                    oldCode = code;
                    first = code;
                    continue;
                }

                int inCode = code;
                if (code == available) {
                    pixelStack[top++] = (byte) first;
                    code = oldCode;
                }

                while (code >= clearCode && top < MAX_STACK_SIZE) {
                    pixelStack[top++] = suffix[code];
                    code = prefix[code];
                }
                first = suffix[code] & 0xFF;
                pixelStack[top++] = (byte) first;

                if (available < MAX_STACK_SIZE) {
                    prefix[available] = oldCode;
                    suffix[available] = (byte) first;
                    available++;
                    if ((available & codeMask) == 0 && available < MAX_STACK_SIZE) {
                        codeSize++;
                        codeMask += available;
                    }
                }
                oldCode = inCode;
            }

            top--;
            int colorIndex = pixelStack[top] & 0xFF;

            int localX = (iw > 0) ? (pixelIndex % iw) : 0;
            int localY;
            if (!interlaced) {
                localY = (iw > 0) ? (pixelIndex / iw) : 0;
            } else {
                if (localX == 0 && pixelIndex > 0) {
                    iline += inc;
                    while (iline >= ih) {
                        pass++;
                        switch (pass) {
                            case 2:
                                iline = 4;
                                inc = 8;
                                break;
                            case 3:
                                iline = 2;
                                inc = 4;
                                break;
                            case 4:
                                iline = 1;
                                inc = 2;
                                break;
                            default:
                                iline = 0;
                                inc = 1;
                                break;
                        }
                    }
                }
                localY = iline;
            }

            int dstX = ix + localX;
            int dstY = iy + localY;
            if (dstX >= 0 && dstX < canvasW && dstY >= 0 && dstY < canvasH) {
                if (!transparency || colorIndex != transIndex) {
                    canvas[dstY * canvasW + dstX] = colorTable[colorIndex];
                }
            }
            pixelIndex++;
        }

        // Drain any remaining sub-blocks for this image block cleanly.
        reader.skipSubBlocks();
    }

    private static final class Reader {
        private final InputStream in;

        Reader(InputStream in) {
            this.in = in;
        }

        int readU8Safe() throws IOException {
            return in.read();
        }

        int readU8() throws IOException {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("Unexpected end of GIF stream");
            }
            return b;
        }

        int readU16() throws IOException {
            int lo = readU8();
            int hi = readU8();
            return lo | (hi << 8);
        }

        String readAscii(int len) throws IOException {
            byte[] buf = new byte[len];
            readFully(buf, len);
            return new String(buf, 0, len, "US-ASCII");
        }

        void readColorTable(int[] dest, int count) throws IOException {
            int limit = Math.min(dest.length, count);
            for (int i = 0; i < limit; i++) {
                int r = readU8();
                int g = readU8();
                int b = readU8();
                dest[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
            for (int i = limit; i < count; i++) {
                readU8();
                readU8();
                readU8();
            }
        }

        int readSubBlock(byte[] buf) throws IOException {
            int size = in.read();
            if (size <= 0) {
                return 0;
            }
            readFully(buf, size);
            return size;
        }

        void skipSubBlocks() throws IOException {
            while (true) {
                int size = in.read();
                if (size <= 0) {
                    return;
                }
                skipFully(size);
            }
        }

        void readFully(byte[] buf, int len) throws IOException {
            int off = 0;
            while (off < len) {
                int n = in.read(buf, off, len - off);
                if (n < 0) {
                    throw new EOFException("Unexpected end of GIF stream");
                }
                off += n;
            }
        }

        void skipFully(int len) throws IOException {
            int remaining = len;
            while (remaining > 0) {
                long skipped = in.skip(remaining);
                if (skipped > 0) {
                    remaining -= (int) skipped;
                } else {
                    if (in.read() < 0) {
                        return;
                    }
                    remaining--;
                }
            }
        }
    }
}
