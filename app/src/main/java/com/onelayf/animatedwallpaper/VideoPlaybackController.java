package com.onelayf.animatedwallpaper;

import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.FileInputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serializes EGL/GL rendering and MediaPlayer lifecycle onto a dedicated HandlerThread.
 * Strictly event-driven via SurfaceTexture.OnFrameAvailableListener (no polling loops).
 * Shared by both VideoWallpaperService and MainActivity for identical WYSIWYG output.
 */
public final class VideoPlaybackController implements SurfaceTexture.OnFrameAvailableListener {

    private enum PlayerState {
        IDLE,
        PREPARING,
        PREPARED,
        STARTED,
        PAUSED,
        RELEASED
    }

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);
    private static final long TEARDOWN_TIMEOUT_MS = 1500L;

    private final HandlerThread glThread;
    private final Handler glHandler;
    private final VideoGlRenderer renderer = new VideoGlRenderer();

    private MediaPlayer mediaPlayer;
    private Surface videoSurface;
    private PlayerState playerState = PlayerState.IDLE;

    private WallpaperConfig.VideoInfo currentVideo;
    private ScaleMode currentScaleMode = ScaleMode.FILL;
    private float currentPanX = 0.0f;
    private float currentPanY = 0.0f;
    private boolean visible = true;
    private boolean hasDrawnFrame = false;
    private boolean retriedAfterError = false;
    private volatile boolean destroyed = false;

    public VideoPlaybackController(String tagPrefix) {
        glThread = new HandlerThread(tagPrefix + "-" + THREAD_SEQ.getAndIncrement());
        glThread.start();
        glHandler = new Handler(glThread.getLooper());
    }

    public void setInitialConfig(
            WallpaperConfig.VideoInfo videoInfo,
            ScaleMode scaleMode,
            float panX,
            float panY) {
        postToGl(() -> {
            currentVideo = videoInfo;
            currentScaleMode = (scaleMode == null) ? ScaleMode.FILL : scaleMode;
            currentPanX = ScaleCalculator.clampPan(panX);
            currentPanY = ScaleCalculator.clampPan(panY);
            renderer.setScaleMode(currentScaleMode);
            renderer.setPan(currentPanX, currentPanY);
            if (videoInfo != null) {
                renderer.setVideoFormat(videoInfo.width, videoInfo.height, videoInfo.rotation);
            }
        });
    }

    public void onSurfaceCreated(Surface surface, int width, int height) {
        postToGl(() -> {
            if (destroyed || surface == null || !surface.isValid()) {
                return;
            }
            releasePlayerInternal();
            releaseVideoSurfaceInternal();
            hasDrawnFrame = false;
            retriedAfterError = false;

            if (!renderer.init(surface, width, height)) {
                return;
            }

            renderer.setScaleMode(currentScaleMode);
            renderer.setPan(currentPanX, currentPanY);
            if (currentVideo != null) {
                renderer.setVideoFormat(currentVideo.width, currentVideo.height, currentVideo.rotation);
            }

            SurfaceTexture st = renderer.getSurfaceTexture();
            if (st != null) {
                st.setOnFrameAvailableListener(this, glHandler);
                videoSurface = new Surface(st);
            }

            if (visible && currentVideo != null && currentVideo.isValid()) {
                preparePlayerInternal();
            }
        });
    }

    public void onSurfaceChanged(int width, int height) {
        postToGl(() -> {
            if (destroyed || !renderer.isReady()) {
                return;
            }
            renderer.resize(width, height);
            if (hasDrawnFrame) {
                renderer.renderFrame(false);
            } else {
                renderer.renderBlackFrame();
            }
        });
    }

    public void onSurfaceDestroyed() {
        if (destroyed) {
            return;
        }
        if (Thread.currentThread() == glThread) {
            teardownSurfaceOnGlThread();
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        boolean posted = glHandler.post(() -> {
            try {
                teardownSurfaceOnGlThread();
            } finally {
                latch.countDown();
            }
        });
        if (posted) {
            try {
                latch.await(TEARDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public void setVisible(boolean isVisible) {
        postToGl(() -> {
            if (destroyed) {
                return;
            }
            visible = isVisible;
            if (visible) {
                if (mediaPlayer == null || playerState == PlayerState.IDLE || playerState == PlayerState.RELEASED) {
                    if (renderer.isReady() && currentVideo != null && currentVideo.isValid()) {
                        preparePlayerInternal();
                    }
                } else if (playerState == PlayerState.PREPARED || playerState == PlayerState.PAUSED) {
                    startPlayerInternal();
                }
            } else {
                if (mediaPlayer != null && playerState == PlayerState.STARTED) {
                    pausePlayerInternal();
                }
            }
        });
    }

    public void setScaleMode(ScaleMode scaleMode) {
        postToGl(() -> {
            if (destroyed) {
                return;
            }
            currentScaleMode = (scaleMode == null) ? ScaleMode.FILL : scaleMode;
            renderer.setScaleMode(currentScaleMode);
            if (renderer.isReady() && hasDrawnFrame) {
                renderer.renderFrame(false);
            }
        });
    }

    public void setPan(float panX, float panY) {
        postToGl(() -> {
            if (destroyed) {
                return;
            }
            currentPanX = ScaleCalculator.clampPan(panX);
            currentPanY = ScaleCalculator.clampPan(panY);
            renderer.setPan(currentPanX, currentPanY);
            if (renderer.isReady() && hasDrawnFrame) {
                renderer.renderFrame(false);
            }
        });
    }

    public void setVideoInfo(WallpaperConfig.VideoInfo videoInfo) {
        postToGl(() -> {
            if (destroyed) {
                return;
            }
            currentVideo = videoInfo;
            retriedAfterError = false;
            hasDrawnFrame = false;
            releasePlayerInternal();

            if (currentVideo != null) {
                renderer.setVideoFormat(currentVideo.width, currentVideo.height, currentVideo.rotation);
            } else {
                renderer.setVideoFormat(0, 0, 0);
            }

            if (renderer.isReady()) {
                renderer.renderBlackFrame();
                if (visible && currentVideo != null && currentVideo.isValid()) {
                    preparePlayerInternal();
                }
            }
        });
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        onSurfaceDestroyed();
        destroyed = true;
        glThread.quitSafely();
    }

    @Override
    public void onFrameAvailable(SurfaceTexture surfaceTexture) {
        if (destroyed || !renderer.isReady()) {
            return;
        }
        if (visible) {
            if (renderer.renderFrame(true)) {
                hasDrawnFrame = true;
            }
        } else {
            // Drain pending frame silently so the hardware decoder queue never stalls.
            renderer.updateTexImageOnly();
        }
    }

    private void postToGl(Runnable task) {
        if (destroyed || !glThread.isAlive()) {
            return;
        }
        if (Thread.currentThread() == glThread) {
            task.run();
        } else {
            glHandler.post(task);
        }
    }

    private void teardownSurfaceOnGlThread() {
        releasePlayerInternal();
        releaseVideoSurfaceInternal();
        renderer.release();
        hasDrawnFrame = false;
    }

    private void preparePlayerInternal() {
        if (destroyed || !renderer.isReady() || videoSurface == null || !videoSurface.isValid()) {
            return;
        }
        if (currentVideo == null || !currentVideo.isValid()) {
            renderer.renderBlackFrame();
            return;
        }

        releasePlayerInternal();

        MediaPlayer player = new MediaPlayer();
        mediaPlayer = player;
        playerState = PlayerState.IDLE;

        FileInputStream fis = null;
        try {
            fis = new FileInputStream(currentVideo.path);
            player.setDataSource(fis.getFD());
        } catch (Throwable t) {
            releasePlayerInternal();
            renderer.renderBlackFrame();
            return;
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Throwable ignored) {
                }
            }
        }

        try {
            player.setSurface(videoSurface);
            player.setLooping(true);
            player.setVolume(0.0f, 0.0f);

            player.setOnVideoSizeChangedListener((mp, width, height) -> {
                if (mp != mediaPlayer || destroyed) {
                    return;
                }
                if (width > 0 && height > 0 && currentVideo != null) {
                    renderer.setVideoFormat(width, height, currentVideo.rotation);
                    if (hasDrawnFrame) {
                        renderer.renderFrame(false);
                    }
                }
            });

            player.setOnPreparedListener(mp -> {
                if (mp != mediaPlayer || destroyed) {
                    return;
                }
                playerState = PlayerState.PREPARED;
                int w = mp.getVideoWidth();
                int h = mp.getVideoHeight();
                if (w > 0 && h > 0 && currentVideo != null) {
                    renderer.setVideoFormat(w, h, currentVideo.rotation);
                }
                if (visible) {
                    startPlayerInternal();
                }
            });

            player.setOnCompletionListener(mp -> {
                if (mp != mediaPlayer || destroyed) {
                    return;
                }
                if (visible && (playerState == PlayerState.STARTED || playerState == PlayerState.PREPARED)) {
                    try {
                        mp.seekTo(0);
                        mp.start();
                    } catch (Throwable ignored) {
                    }
                }
            });

            player.setOnErrorListener((mp, what, extra) -> {
                if (mp != mediaPlayer || destroyed) {
                    return true;
                }
                releasePlayerInternal();
                renderer.renderBlackFrame();
                if (!retriedAfterError && visible && currentVideo != null && currentVideo.isValid()) {
                    retriedAfterError = true;
                    glHandler.postDelayed(this::preparePlayerInternal, 250L);
                }
                return true;
            });

            playerState = PlayerState.PREPARING;
            player.prepareAsync();
        } catch (Throwable t) {
            releasePlayerInternal();
            renderer.renderBlackFrame();
        }
    }

    private void startPlayerInternal() {
        if (mediaPlayer == null) {
            return;
        }
        try {
            mediaPlayer.start();
            playerState = PlayerState.STARTED;
        } catch (Throwable ignored) {
        }
    }

    private void pausePlayerInternal() {
        if (mediaPlayer == null) {
            return;
        }
        try {
            if (mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
            }
            playerState = PlayerState.PAUSED;
        } catch (Throwable ignored) {
        }
    }

    private void releasePlayerInternal() {
        if (mediaPlayer != null) {
            MediaPlayer mp = mediaPlayer;
            mediaPlayer = null;
            playerState = PlayerState.RELEASED;
            try {
                mp.setOnPreparedListener(null);
                mp.setOnVideoSizeChangedListener(null);
                mp.setOnCompletionListener(null);
                mp.setOnErrorListener(null);
                mp.setSurface(null);
            } catch (Throwable ignored) {
            }
            try {
                mp.reset();
            } catch (Throwable ignored) {
            }
            try {
                mp.release();
            } catch (Throwable ignored) {
            }
        } else {
            playerState = PlayerState.IDLE;
        }
    }

    private void releaseVideoSurfaceInternal() {
        if (videoSurface != null) {
            try {
                videoSurface.release();
            } catch (Throwable ignored) {
            }
            videoSurface = null;
        }
    }
}
