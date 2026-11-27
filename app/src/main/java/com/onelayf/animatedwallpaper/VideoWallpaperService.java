package com.onelayf.animatedwallpaper;

import android.graphics.Rect;
import android.os.Build;
import android.service.wallpaper.WallpaperService;
import android.view.SurfaceHolder;

/**
 * Pure native WallpaperService rendering decoded video frames directly onto the physical
 * wallpaper Surface (including behind status bar, navigation bar, and display cutouts).
 */
public final class VideoWallpaperService extends WallpaperService {

    @Override
    public Engine onCreateEngine() {
        return new VideoEngine();
    }

    private final class VideoEngine extends Engine implements WallpaperConfig.Listener {

        private VideoPlaybackController controller;

        @Override
        public void onCreate(SurfaceHolder surfaceHolder) {
            super.onCreate(surfaceHolder);
            // Disable unused launcher touch/offset IPC for minimal CPU & battery overhead.
            setTouchEventsEnabled(false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setOffsetNotificationsEnabled(false);
            }

            controller = new VideoPlaybackController("WallpaperEngineGL");
            controller.setInitialConfig(
                    WallpaperConfig.getVideoInfo(VideoWallpaperService.this),
                    WallpaperConfig.getScaleMode(VideoWallpaperService.this),
                    WallpaperConfig.getPanX(VideoWallpaperService.this),
                    WallpaperConfig.getPanY(VideoWallpaperService.this));
            controller.setVisible(isVisible());
            WallpaperConfig.addListener(this);
        }

        @Override
        public void onSurfaceCreated(SurfaceHolder holder) {
            super.onSurfaceCreated(holder);
            if (controller == null) {
                return;
            }
            Rect frame = holder.getSurfaceFrame();
            int width = Math.max(1, frame.width());
            int height = Math.max(1, frame.height());
            controller.onSurfaceCreated(holder.getSurface(), width, height);
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            super.onSurfaceChanged(holder, format, width, height);
            if (controller != null) {
                controller.onSurfaceChanged(width, height);
            }
        }

        @Override
        public void onVisibilityChanged(boolean visible) {
            super.onVisibilityChanged(visible);
            if (controller != null) {
                controller.setVisible(visible);
            }
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder holder) {
            if (controller != null) {
                controller.onSurfaceDestroyed();
            }
            super.onSurfaceDestroyed(holder);
        }

        @Override
        public void onDestroy() {
            WallpaperConfig.removeListener(this);
            if (controller != null) {
                controller.destroy();
                controller = null;
            }
            super.onDestroy();
        }

        @Override
        public void onScaleModeChanged(ScaleMode newMode) {
            if (controller != null) {
                controller.setScaleMode(newMode);
            }
        }

        @Override
        public void onVideoChanged(WallpaperConfig.VideoInfo newVideo) {
            if (controller != null) {
                controller.setVideoInfo(newVideo);
            }
        }

        @Override
        public void onPanChanged(float panX, float panY) {
            if (controller != null) {
                controller.setPan(panX, panY);
            }
        }
    }
}
