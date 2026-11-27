package com.onelayf.animatedwallpaper;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Imports user-selected Video, GIF, or APNG files into app-private storage via SAF.
 * - Video: Lossless video-only MP4 remux (stripping audio) with raw stream copy fallback.
 * - GIF / APNG: Pure native frame decoding + one-time hardware H.264 MP4 encoding via MediaCodec
 *   so live wallpaper runtime stays 100% hardware-decoded with ultra-low CPU usage.
 */
public final class VideoImporter {

    public interface Callback {
        void onImportSucceeded(WallpaperConfig.VideoInfo videoInfo);

        void onImportFailed(String message);
    }

    private enum DetectedFormat {
        VIDEO,
        GIF,
        APNG
    }

    private static final int INITIAL_REMUX_BUFFER_BYTES = 1024 * 1024;
    private static final int MAX_REMUX_BUFFER_BYTES = 8 * 1024 * 1024;
    private static final int STREAM_COPY_BUFFER_BYTES = 64 * 1024;

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "VideoImporter");
        t.setDaemon(true);
        return t;
    });

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private VideoImporter() {
    }

    public static void importFromUri(Context context, Uri uri, Callback callback) {
        if (context == null || uri == null || callback == null) {
            return;
        }
        final Context appContext = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            try {
                WallpaperConfig.VideoInfo info = performImport(appContext, uri);
                MAIN_HANDLER.post(() -> callback.onImportSucceeded(info));
            } catch (Exception e) {
                String msg = e.getMessage();
                MAIN_HANDLER.post(() -> callback.onImportFailed(msg != null ? msg : "Import failed"));
            }
        });
    }

    private static WallpaperConfig.VideoInfo performImport(Context appContext, Uri uri) throws IOException {
        File filesDir = appContext.getFilesDir();
        if (filesDir == null || (!filesDir.exists() && !filesDir.mkdirs())) {
            throw new IOException("Cannot access app storage directory");
        }

        DetectedFormat format = detectFormat(appContext, uri);
        long ts = System.currentTimeMillis();

        File tmpRemux = new File(filesDir, "import_tmp_" + ts + ".mp4");
        File tmpRaw = new File(filesDir, "import_tmp_" + ts + ".vid");

        boolean audioStripped = false;
        String sourceType = WallpaperConfig.SOURCE_VIDEO;
        File stagedFile = null;
        Metadata meta = null;

        if (format == DetectedFormat.GIF) {
            encodeGifToMp4(appContext, uri, tmpRemux);
            meta = probeMetadata(tmpRemux);
            if (meta == null || meta.width <= 0 || meta.height <= 0) {
                deleteQuietly(tmpRemux);
                throw new IOException("Encoded GIF validation failed");
            }
            stagedFile = tmpRemux;
            audioStripped = true;
            sourceType = WallpaperConfig.SOURCE_GIF;
        } else if (format == DetectedFormat.APNG) {
            encodeApngToMp4(appContext, uri, tmpRemux);
            meta = probeMetadata(tmpRemux);
            if (meta == null || meta.width <= 0 || meta.height <= 0) {
                deleteQuietly(tmpRemux);
                throw new IOException("Encoded APNG validation failed");
            }
            stagedFile = tmpRemux;
            audioStripped = true;
            sourceType = WallpaperConfig.SOURCE_APNG;
        } else {
            // 1. Try lossless video-only remux to strip audio tracks completely.
            if (tryLosslessVideoRemux(appContext, uri, tmpRemux)) {
                meta = probeMetadata(tmpRemux);
                if (meta != null && meta.width > 0 && meta.height > 0) {
                    stagedFile = tmpRemux;
                    audioStripped = true;
                } else {
                    deleteQuietly(tmpRemux);
                }
            } else {
                deleteQuietly(tmpRemux);
            }

            // 2. Fallback to raw stream copy if container/codec is unsupported by MP4 MediaMuxer.
            if (stagedFile == null) {
                copyRawStream(appContext, uri, tmpRaw);
                meta = probeMetadata(tmpRaw);
                if (meta == null || meta.width <= 0 || meta.height <= 0) {
                    deleteQuietly(tmpRaw);
                    throw new IOException("Unsupported or corrupted video file");
                }
                stagedFile = tmpRaw;
                audioStripped = false;
            }
        }

        String ext = audioStripped ? ".mp4" : ".vid";
        File finalFile = new File(filesDir, "wallpaper_" + ts + ext);
        if (!stagedFile.renameTo(finalFile)) {
            deleteQuietly(stagedFile);
            throw new IOException("Failed to finalize imported media");
        }

        WallpaperConfig.VideoInfo info = new WallpaperConfig.VideoInfo(
                finalFile.getAbsolutePath(),
                meta.width,
                meta.height,
                meta.rotation,
                meta.durationMs,
                audioStripped,
                sourceType);

        WallpaperConfig.setVideoInfo(appContext, info);
        WallpaperConfig.cleanupOldVideos(appContext, finalFile.getAbsolutePath());
        return info;
    }

    private static DetectedFormat detectFormat(Context context, Uri uri) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        byte[] header = new byte[16];
        int read;
        InputStream in = null;
        try {
            in = resolver.openInputStream(uri);
            if (in == null) {
                throw new IOException("Cannot open selected file");
            }
            read = readAtMost(in, header, header.length);
        } finally {
            closeQuietly(in);
        }

        if (read >= 6) {
            String magic6 = new String(header, 0, 6, "US-ASCII");
            if ("GIF87a".equals(magic6) || "GIF89a".equals(magic6)) {
                return DetectedFormat.GIF;
            }
        }

        if (read >= 8 && Arrays.equals(
                Arrays.copyOfRange(header, 0, 8), ApngParser.PNG_SIGNATURE)) {
            InputStream pngIn = null;
            try {
                pngIn = new BufferedInputStream(resolver.openInputStream(uri));
                if (ApngParser.isAnimatedPng(pngIn)) {
                    return DetectedFormat.APNG;
                }
            } finally {
                closeQuietly(pngIn);
            }
            throw new IOException("Selected PNG is static, not an animated APNG");
        }

        return DetectedFormat.VIDEO;
    }

    private static void encodeGifToMp4(Context context, Uri uri, File outputFile) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        InputStream in = null;
        final AnimatedToMp4Encoder[] encoderRef = new AnimatedToMp4Encoder[1];
        final Bitmap[] bitmapRef = new Bitmap[1];

        try {
            InputStream raw = resolver.openInputStream(uri);
            if (raw == null) {
                throw new IOException("Cannot open GIF stream");
            }
            in = new BufferedInputStream(raw, 32 * 1024);

            GifDecoder.decode(in, (pixels, width, height, delayMs) -> {
                if (encoderRef[0] == null) {
                    encoderRef[0] = new AnimatedToMp4Encoder(
                            width, height, outputFile.getAbsolutePath());
                    bitmapRef[0] = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                }
                bitmapRef[0].setPixels(pixels, 0, width, 0, 0, width, height);
                encoderRef[0].encodeFrame(bitmapRef[0], delayMs);
                return true;
            });

            if (encoderRef[0] != null) {
                encoderRef[0].finish();
            }
        } catch (Throwable t) {
            deleteQuietly(outputFile);
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            throw new IOException("Failed to encode GIF: " + t.getMessage(), t);
        } finally {
            if (encoderRef[0] != null) {
                encoderRef[0].release();
            }
            if (bitmapRef[0] != null && !bitmapRef[0].isRecycled()) {
                bitmapRef[0].recycle();
            }
            closeQuietly(in);
        }
    }

    private static void encodeApngToMp4(Context context, Uri uri, File outputFile) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        InputStream in = null;
        final AnimatedToMp4Encoder[] encoderRef = new AnimatedToMp4Encoder[1];

        try {
            InputStream raw = resolver.openInputStream(uri);
            if (raw == null) {
                throw new IOException("Cannot open APNG stream");
            }
            in = new BufferedInputStream(raw, 32 * 1024);

            ApngDecoder.decode(in, (canvasBitmap, delayMs) -> {
                if (encoderRef[0] == null) {
                    encoderRef[0] = new AnimatedToMp4Encoder(
                            canvasBitmap.getWidth(),
                            canvasBitmap.getHeight(),
                            outputFile.getAbsolutePath());
                }
                encoderRef[0].encodeFrame(canvasBitmap, delayMs);
                return true;
            });

            if (encoderRef[0] != null) {
                encoderRef[0].finish();
            }
        } catch (Throwable t) {
            deleteQuietly(outputFile);
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            throw new IOException("Failed to encode APNG: " + t.getMessage(), t);
        } finally {
            if (encoderRef[0] != null) {
                encoderRef[0].release();
            }
            closeQuietly(in);
        }
    }

    private static int readAtMost(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                break;
            }
            off += n;
        }
        return off;
    }

    private static boolean tryLosslessVideoRemux(Context context, Uri uri, File outputFile) {
        ContentResolver resolver = context.getContentResolver();
        ParcelFileDescriptor pfd = null;
        MediaExtractor extractor = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;
        int writtenSamples = 0;

        try {
            pfd = resolver.openFileDescriptor(uri, "r");
            if (pfd == null) {
                return false;
            }

            extractor = new MediaExtractor();
            extractor.setDataSource(pfd.getFileDescriptor());

            int videoTrackIndex = -1;
            MediaFormat videoFormat = null;
            int trackCount = extractor.getTrackCount();
            for (int i = 0; i < trackCount; i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrackIndex = i;
                    videoFormat = format;
                    break;
                }
            }

            if (videoTrackIndex < 0 || videoFormat == null) {
                return false;
            }

            extractor.selectTrack(videoTrackIndex);

            int rotation = extractRotationFromSource(context, uri, videoFormat);
            muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation != 0) {
                muxer.setOrientationHint(rotation);
            }

            int dstTrackIndex = muxer.addTrack(videoFormat);
            muxer.start();
            muxerStarted = true;

            int bufferSize = INITIAL_REMUX_BUFFER_BYTES;
            if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                int maxInput = videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
                if (maxInput > bufferSize && maxInput <= MAX_REMUX_BUFFER_BYTES) {
                    bufferSize = maxInput;
                }
            }

            ByteBuffer buffer = ByteBuffer.allocateDirect(bufferSize);
            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            long lastPts = 0L;

            while (true) {
                int sampleSize;
                try {
                    sampleSize = extractor.readSampleData(buffer, 0);
                } catch (IllegalArgumentException tooSmall) {
                    if (buffer.capacity() >= MAX_REMUX_BUFFER_BYTES) {
                        return false;
                    }
                    int nextCapacity = Math.min(buffer.capacity() * 2, MAX_REMUX_BUFFER_BYTES);
                    buffer = ByteBuffer.allocateDirect(nextCapacity);
                    sampleSize = extractor.readSampleData(buffer, 0);
                }

                if (sampleSize < 0) {
                    break;
                }

                long pts = extractor.getSampleTime();
                if (pts < 0L) {
                    pts = lastPts;
                } else if (pts < lastPts) {
                    pts = lastPts;
                }
                lastPts = pts;

                int sampleFlags = extractor.getSampleFlags();
                int muxFlags = 0;
                if ((sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    muxFlags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
                }

                bufferInfo.offset = 0;
                bufferInfo.size = sampleSize;
                bufferInfo.presentationTimeUs = pts;
                bufferInfo.flags = muxFlags;

                muxer.writeSampleData(dstTrackIndex, buffer, bufferInfo);
                writtenSamples++;
                extractor.advance();
            }

            return writtenSamples > 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop();
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
            }
            if (extractor != null) {
                try {
                    extractor.release();
                } catch (Throwable ignored) {
                }
            }
            closeQuietly(pfd);
        }
    }

    private static int extractRotationFromSource(Context context, Uri uri, MediaFormat format) {
        if (format.containsKey(MediaFormat.KEY_ROTATION)) {
            return ScaleCalculator.normalizeRotation(format.getInteger(MediaFormat.KEY_ROTATION));
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, uri);
            String rotStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (rotStr != null) {
                return ScaleCalculator.normalizeRotation(Integer.parseInt(rotStr));
            }
        } catch (Throwable ignored) {
        } finally {
            releaseRetrieverQuietly(retriever);
        }
        return 0;
    }

    private static void copyRawStream(Context context, Uri uri, File destination) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = resolver.openInputStream(uri);
            if (in == null) {
                throw new IOException("Cannot open selected video stream");
            }
            out = new FileOutputStream(destination);
            byte[] buf = new byte[STREAM_COPY_BUFFER_BYTES];
            int read;
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
            }
            out.flush();
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    private static Metadata probeMetadata(File file) {
        if (file == null || !file.isFile() || file.length() == 0L) {
            return null;
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String wStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String rotStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            String durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);

            int width = parseIntSafe(wStr, 0);
            int height = parseIntSafe(hStr, 0);
            int rotation = ScaleCalculator.normalizeRotation(parseIntSafe(rotStr, 0));
            long durationMs = parseLongSafe(durStr, 0L);

            if (width <= 0 || height <= 0) {
                return null;
            }
            return new Metadata(width, height, rotation, durationMs);
        } catch (Throwable t) {
            return null;
        } finally {
            releaseRetrieverQuietly(retriever);
        }
    }

    private static int parseIntSafe(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseLongSafe(String value, long fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void releaseRetrieverQuietly(MediaMetadataRetriever retriever) {
        try {
            retriever.release();
        } catch (Throwable ignored) {
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    private static final class Metadata {
        final int width;
        final int height;
        final int rotation;
        final long durationMs;

        Metadata(int width, int height, int rotation, long durationMs) {
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.durationMs = durationMs;
        }
    }
}
