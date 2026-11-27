package com.onelayf.animatedwallpaper;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thread-safe preferences store and in-process observer hub so changes in MainActivity
 * immediately update any active VideoWallpaperService.Engine with zero IPC overhead.
 */
public final class WallpaperConfig {

    public static final String SOURCE_VIDEO = "video";
    public static final String SOURCE_GIF = "gif";
    public static final String SOURCE_APNG = "apng";

    private static final String PREFS_NAME = "native_video_wallpaper_prefs";
    private static final String KEY_VIDEO_PATH = "video_path";
    private static final String KEY_SCALE_MODE = "scale_mode";
    private static final String KEY_VIDEO_WIDTH = "video_width";
    private static final String KEY_VIDEO_HEIGHT = "video_height";
    private static final String KEY_VIDEO_ROTATION = "video_rotation";
    private static final String KEY_VIDEO_DURATION_MS = "video_duration_ms";
    private static final String KEY_AUDIO_STRIPPED = "audio_stripped";
    private static final String KEY_SOURCE_TYPE = "source_type";
    private static final String KEY_PAN_X = "pan_x";
    private static final String KEY_PAN_Y = "pan_y";

    public static final class VideoInfo {
        public final String path;
        public final int width;
        public final int height;
        public final int rotation;
        public final long durationMs;
        public final boolean audioStripped;
        public final String sourceType;

        public VideoInfo(
                String path,
                int width,
                int height,
                int rotation,
                long durationMs,
                boolean audioStripped) {
            this(path, width, height, rotation, durationMs, audioStripped, SOURCE_VIDEO);
        }

        public VideoInfo(
                String path,
                int width,
                int height,
                int rotation,
                long durationMs,
                boolean audioStripped,
                String sourceType) {
            this.path = path;
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.durationMs = durationMs;
            this.audioStripped = audioStripped;
            this.sourceType = (sourceType == null || sourceType.isEmpty()) ? SOURCE_VIDEO : sourceType;
        }

        public boolean isValid() {
            if (path == null || path.isEmpty() || width <= 0 || height <= 0) {
                return false;
            }
            File f = new File(path);
            return f.isFile() && f.length() > 0;
        }
    }

    public interface Listener {
        void onScaleModeChanged(ScaleMode newMode);

        void onVideoChanged(VideoInfo newVideo);

        void onPanChanged(float panX, float panY);
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private WallpaperConfig() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static void addListener(Listener listener) {
        if (listener != null) {
            LISTENERS.addIfAbsent(listener);
        }
    }

    public static void removeListener(Listener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    public static ScaleMode getScaleMode(Context context) {
        String key = prefs(context).getString(KEY_SCALE_MODE, ScaleMode.FILL.getKey());
        return ScaleMode.fromKey(key);
    }

    public static void setScaleMode(Context context, ScaleMode mode) {
        ScaleMode safeMode = (mode == null) ? ScaleMode.FILL : mode;
        prefs(context).edit()
                .putString(KEY_SCALE_MODE, safeMode.getKey())
                .apply();
        for (Listener listener : LISTENERS) {
            listener.onScaleModeChanged(safeMode);
        }
    }

    public static float getPanX(Context context) {
        return ScaleCalculator.clampPan(prefs(context).getFloat(KEY_PAN_X, 0.0f));
    }

    public static float getPanY(Context context) {
        return ScaleCalculator.clampPan(prefs(context).getFloat(KEY_PAN_Y, 0.0f));
    }

    public static void setPan(Context context, float panX, float panY) {
        float px = ScaleCalculator.clampPan(panX);
        float py = ScaleCalculator.clampPan(panY);
        prefs(context).edit()
                .putFloat(KEY_PAN_X, px)
                .putFloat(KEY_PAN_Y, py)
                .apply();
        for (Listener listener : LISTENERS) {
            listener.onPanChanged(px, py);
        }
    }

    public static VideoInfo getVideoInfo(Context context) {
        SharedPreferences p = prefs(context);
        String path = p.getString(KEY_VIDEO_PATH, null);
        int width = p.getInt(KEY_VIDEO_WIDTH, 0);
        int height = p.getInt(KEY_VIDEO_HEIGHT, 0);
        int rotation = p.getInt(KEY_VIDEO_ROTATION, 0);
        long durationMs = p.getLong(KEY_VIDEO_DURATION_MS, 0L);
        boolean audioStripped = p.getBoolean(KEY_AUDIO_STRIPPED, false);
        String sourceType = p.getString(KEY_SOURCE_TYPE, SOURCE_VIDEO);
        VideoInfo info = new VideoInfo(
                path, width, height, rotation, durationMs, audioStripped, sourceType);
        return info.isValid() ? info : null;
    }

    public static void setVideoInfo(Context context, VideoInfo info) {
        if (info == null || !info.isValid()) {
            return;
        }
        prefs(context).edit()
                .putString(KEY_VIDEO_PATH, info.path)
                .putInt(KEY_VIDEO_WIDTH, info.width)
                .putInt(KEY_VIDEO_HEIGHT, info.height)
                .putInt(KEY_VIDEO_ROTATION, info.rotation)
                .putLong(KEY_VIDEO_DURATION_MS, info.durationMs)
                .putBoolean(KEY_AUDIO_STRIPPED, info.audioStripped)
                .putString(KEY_SOURCE_TYPE, info.sourceType)
                .putFloat(KEY_PAN_X, 0.0f)
                .putFloat(KEY_PAN_Y, 0.0f)
                .apply();

        for (Listener listener : LISTENERS) {
            listener.onPanChanged(0.0f, 0.0f);
            listener.onVideoChanged(info);
        }
    }

    public static void cleanupOldVideos(Context context, String activePath) {
        File filesDir = context.getApplicationContext().getFilesDir();
        if (filesDir == null || !filesDir.isDirectory()) {
            return;
        }
        File[] files = filesDir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            String name = file.getName();
            boolean managedFile = name.startsWith("wallpaper_") || name.startsWith("import_tmp_");
            if (managedFile && !file.getAbsolutePath().equals(activePath)) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }
}
