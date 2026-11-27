package com.onelayf.animatedwallpaper;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Pure Java, zero-dependency APNG 1.0 chunk parser and standalone frame-PNG synthesizer.
 * Contains zero Android framework imports so it runs directly on standard JVM unit tests.
 */
public final class ApngParser {

    public static final byte[] PNG_SIGNATURE = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    public static final int DISPOSE_OP_NONE = 0;
    public static final int DISPOSE_OP_BACKGROUND = 1;
    public static final int DISPOSE_OP_PREVIOUS = 2;

    public static final int BLEND_OP_SOURCE = 0;
    public static final int BLEND_OP_OVER = 1;

    private static final int MAX_DIMENSION = 4096;
    private static final int MAX_FRAMES = 1500;
    private static final int MAX_CHUNK_SIZE = 32 * 1024 * 1024;

    private static final int CHUNK_IHDR = 0x49484452;
    private static final int CHUNK_PLTE = 0x504C5445;
    private static final int CHUNK_TRNS = 0x74524E53;
    private static final int CHUNK_GAMA = 0x67414D41;
    private static final int CHUNK_CHRM = 0x6348524D;
    private static final int CHUNK_SRGB = 0x73524742;
    private static final int CHUNK_ICCP = 0x69434350;
    private static final int CHUNK_ACTL = 0x6163544C;
    private static final int CHUNK_FCTL = 0x6663544C;
    private static final int CHUNK_IDAT = 0x49444154;
    private static final int CHUNK_FDAT = 0x66644154;
    private static final int CHUNK_IEND = 0x49454E44;

    public static final class SharedChunk {
        public final int type;
        public final byte[] data;

        public SharedChunk(int type, byte[] data) {
            this.type = type;
            this.data = data;
        }
    }

    public static final class FrameSpec {
        public final int sequenceNumber;
        public final int width;
        public final int height;
        public final int xOffset;
        public final int yOffset;
        public final int delayNum;
        public final int delayDen;
        public final int disposeOp;
        public final int blendOp;
        public final List<byte[]> idatPayloads = new ArrayList<>();

        public FrameSpec(
                int sequenceNumber,
                int width,
                int height,
                int xOffset,
                int yOffset,
                int delayNum,
                int delayDen,
                int disposeOp,
                int blendOp) {
            this.sequenceNumber = sequenceNumber;
            this.width = width;
            this.height = height;
            this.xOffset = xOffset;
            this.yOffset = yOffset;
            this.delayNum = delayNum;
            this.delayDen = delayDen;
            this.disposeOp = disposeOp;
            this.blendOp = blendOp;
        }

        public int getDelayMs() {
            return computeDelayMs(delayNum, delayDen);
        }
    }

    public static final class ParsedApng {
        public final int canvasWidth;
        public final int canvasHeight;
        public final byte[] ihdrTail5;
        public final int numFrames;
        public final int numPlays;
        public final List<SharedChunk> sharedChunks;
        public final List<FrameSpec> frames;

        public ParsedApng(
                int canvasWidth,
                int canvasHeight,
                byte[] ihdrTail5,
                int numFrames,
                int numPlays,
                List<SharedChunk> sharedChunks,
                List<FrameSpec> frames) {
            this.canvasWidth = canvasWidth;
            this.canvasHeight = canvasHeight;
            this.ihdrTail5 = ihdrTail5;
            this.numFrames = numFrames;
            this.numPlays = numPlays;
            this.sharedChunks = sharedChunks;
            this.frames = frames;
        }
    }

    private ApngParser() {
    }

    public static int computeDelayMs(int delayNum, int delayDen) {
        int den = (delayDen <= 0) ? 100 : delayDen;
        if (delayNum <= 0) {
            return 20;
        }
        return Math.max(16, Math.round(delayNum * 1000.0f / (float) den));
    }

    /**
     * Quickly inspects PNG chunks to determine if the stream is an animated APNG
     * (contains an acTL chunk with numFrames > 1 before IDAT/IEND).
     */
    public static boolean isAnimatedPng(InputStream in) throws IOException {
        if (in == null) {
            return false;
        }
        byte[] sig = new byte[8];
        if (!tryReadFully(in, sig, 8) || !Arrays.equals(sig, PNG_SIGNATURE)) {
            return false;
        }

        byte[] header = new byte[8];
        while (tryReadFully(in, header, 8)) {
            int length = readIntBE(header, 0);
            int type = readIntBE(header, 4);
            if (length < 0 || length > MAX_CHUNK_SIZE) {
                return false;
            }
            if (type == CHUNK_ACTL && length >= 8) {
                byte[] data = new byte[8];
                if (!tryReadFully(in, data, 8)) {
                    return false;
                }
                int numFrames = readIntBE(data, 0);
                return numFrames > 1;
            }
            if (type == CHUNK_IDAT || type == CHUNK_IEND) {
                return false;
            }
            skipFully(in, (long) length + 4L);
        }
        return false;
    }

    public static ParsedApng parse(InputStream in) throws IOException {
        if (in == null) {
            throw new IOException("Null APNG input");
        }
        byte[] sig = new byte[8];
        readFully(in, sig, 8);
        if (!Arrays.equals(sig, PNG_SIGNATURE)) {
            throw new IOException("Invalid PNG signature");
        }

        int canvasW = 0;
        int canvasH = 0;
        byte[] ihdrTail5 = null;
        int numFrames = 0;
        int numPlays = 0;

        List<SharedChunk> sharedChunks = new ArrayList<>();
        List<FrameSpec> frames = new ArrayList<>();
        FrameSpec currentFrame = null;

        byte[] header = new byte[8];
        while (tryReadFully(in, header, 8)) {
            int length = readIntBE(header, 0);
            int type = readIntBE(header, 4);
            if (length < 0 || length > MAX_CHUNK_SIZE) {
                throw new IOException("Invalid PNG chunk length: " + length);
            }

            if (type == CHUNK_IEND) {
                skipFully(in, (long) length + 4L);
                break;
            }

            if (type == CHUNK_IHDR) {
                if (length != 13) {
                    throw new IOException("Invalid IHDR length: " + length);
                }
                byte[] ihdr = new byte[13];
                readFully(in, ihdr, 13);
                skipFully(in, 4L);
                canvasW = readIntBE(ihdr, 0);
                canvasH = readIntBE(ihdr, 4);
                if (canvasW <= 0 || canvasH <= 0 || canvasW > MAX_DIMENSION || canvasH > MAX_DIMENSION) {
                    throw new IOException("Unsupported APNG dimensions: " + canvasW + "x" + canvasH);
                }
                ihdrTail5 = Arrays.copyOfRange(ihdr, 8, 13);
            } else if (type == CHUNK_ACTL) {
                if (length < 8) {
                    throw new IOException("Invalid acTL length: " + length);
                }
                byte[] actl = new byte[length];
                readFully(in, actl, length);
                skipFully(in, 4L);
                numFrames = readIntBE(actl, 0);
                numPlays = readIntBE(actl, 4);
            } else if (type == CHUNK_FCTL) {
                if (length != 26) {
                    throw new IOException("Invalid fcTL length: " + length);
                }
                if (frames.size() >= MAX_FRAMES) {
                    break;
                }
                byte[] fctl = new byte[26];
                readFully(in, fctl, 26);
                skipFully(in, 4L);

                int seq = readIntBE(fctl, 0);
                int fw = readIntBE(fctl, 4);
                int fh = readIntBE(fctl, 8);
                int fx = readIntBE(fctl, 12);
                int fy = readIntBE(fctl, 16);
                int delayNum = readU16BE(fctl, 20);
                int delayDen = readU16BE(fctl, 22);
                int disposeOp = fctl[24] & 0xFF;
                int blendOp = fctl[25] & 0xFF;

                if (fw <= 0 || fh <= 0 || fx < 0 || fy < 0
                        || fx + fw > canvasW || fy + fh > canvasH) {
                    throw new IOException("APNG frame bounds out of canvas");
                }

                currentFrame = new FrameSpec(seq, fw, fh, fx, fy, delayNum, delayDen, disposeOp, blendOp);
                frames.add(currentFrame);
            } else if (type == CHUNK_IDAT) {
                if (currentFrame != null) {
                    byte[] payload = new byte[length];
                    readFully(in, payload, length);
                    skipFully(in, 4L);
                    currentFrame.idatPayloads.add(payload);
                } else {
                    // Default static fallback image before the first fcTL; skip per APNG spec.
                    skipFully(in, (long) length + 4L);
                }
            } else if (type == CHUNK_FDAT) {
                if (length < 4) {
                    throw new IOException("Invalid fdAT length: " + length);
                }
                if (currentFrame != null) {
                    byte[] seqBuf = new byte[4];
                    readFully(in, seqBuf, 4);
                    int payloadLen = length - 4;
                    byte[] payload = new byte[payloadLen];
                    readFully(in, payload, payloadLen);
                    skipFully(in, 4L);
                    currentFrame.idatPayloads.add(payload);
                } else {
                    skipFully(in, (long) length + 4L);
                }
            } else if (isSharedAncillaryOrPalette(type)) {
                byte[] data = new byte[length];
                readFully(in, data, length);
                skipFully(in, 4L);
                sharedChunks.add(new SharedChunk(type, data));
            } else {
                skipFully(in, (long) length + 4L);
            }
        }

        if (ihdrTail5 == null || numFrames <= 0 || frames.isEmpty()) {
            throw new IOException("Stream is not a valid animated APNG");
        }

        return new ParsedApng(canvasW, canvasH, ihdrTail5, numFrames, numPlays, sharedChunks, frames);
    }

    /**
     * Synthesizes a complete, valid standalone PNG byte array for a single APNG frame
     * with recomputed IHDR dimensions, shared palette/color chunks, IDAT payloads, and CRC32.
     */
    public static byte[] synthesizeFramePng(ParsedApng apng, FrameSpec frame) throws IOException {
        if (apng == null || frame == null || frame.idatPayloads.isEmpty()) {
            throw new IOException("Cannot synthesize empty APNG frame");
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
        out.write(PNG_SIGNATURE);

        byte[] ihdr = new byte[13];
        writeIntBE(ihdr, 0, frame.width);
        writeIntBE(ihdr, 4, frame.height);
        System.arraycopy(apng.ihdrTail5, 0, ihdr, 8, 5);
        writeChunk(out, CHUNK_IHDR, ihdr);

        for (SharedChunk chunk : apng.sharedChunks) {
            writeChunk(out, chunk.type, chunk.data);
        }

        for (byte[] payload : frame.idatPayloads) {
            writeChunk(out, CHUNK_IDAT, payload);
        }

        writeChunk(out, CHUNK_IEND, new byte[0]);
        return out.toByteArray();
    }

    public static void writeChunk(ByteArrayOutputStream out, int type, byte[] data) throws IOException {
        byte[] lenAndType = new byte[8];
        writeIntBE(lenAndType, 0, data.length);
        writeIntBE(lenAndType, 4, type);
        out.write(lenAndType);
        if (data.length > 0) {
            out.write(data);
        }

        CRC32 crc = new CRC32();
        crc.update(lenAndType, 4, 4);
        if (data.length > 0) {
            crc.update(data);
        }

        byte[] crcBytes = new byte[4];
        writeIntBE(crcBytes, 0, (int) crc.getValue());
        out.write(crcBytes);
    }

    public static int chunkType(String fourCc) {
        byte[] b = fourCc.getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.wrap(b).getInt();
    }

    private static boolean isSharedAncillaryOrPalette(int type) {
        return type == CHUNK_PLTE
                || type == CHUNK_TRNS
                || type == CHUNK_GAMA
                || type == CHUNK_CHRM
                || type == CHUNK_SRGB
                || type == CHUNK_ICCP;
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static int readU16BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static void writeIntBE(byte[] b, int off, int val) {
        b[off] = (byte) ((val >>> 24) & 0xFF);
        b[off + 1] = (byte) ((val >>> 16) & 0xFF);
        b[off + 2] = (byte) ((val >>> 8) & 0xFF);
        b[off + 3] = (byte) (val & 0xFF);
    }

    private static boolean tryReadFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                return false;
            }
            off += n;
        }
        return true;
    }

    private static void readFully(InputStream in, byte[] buf, int len) throws IOException {
        if (!tryReadFully(in, buf, len)) {
            throw new EOFException("Unexpected end of PNG stream");
        }
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped > 0) {
                remaining -= skipped;
            } else {
                if (in.read() < 0) {
                    return;
                }
                remaining--;
            }
        }
    }
}
