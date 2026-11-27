package com.onelayf.animatedwallpaper;

import android.app.Activity;
import android.app.WallpaperManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Zero-dependency native Activity providing an edge-to-edge full-screen preview
 * (extending behind status bar, navigation bar, and display cutouts), interactive
 * overflow drag-panning, and Video / GIF / APNG SAF selection.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {

    private static final int REQ_PICK_MEDIA = 1001;

    private VideoPlaybackController previewController;
    private SurfaceView previewSurfaceView;

    private FrameLayout hudOverlay;
    private LinearLayout emptyOverlay;
    private FrameLayout loadingOverlay;

    private TextView infoTitleView;
    private TextView infoSubtitleView;
    private TextView modeDescView;
    private TextView resetCenterBtn;

    private final Map<ScaleMode, TextView> modeButtons = new EnumMap<>(ScaleMode.class);

    private ScaleMode activeMode = ScaleMode.FILL;
    private WallpaperConfig.VideoInfo activeVideo;
    private float panX = 0.0f;
    private float panY = 0.0f;
    private boolean hudHidden = false;
    private boolean importing = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureEdgeToEdgeAndCutout();

        activeMode = WallpaperConfig.getScaleMode(this);
        activeVideo = WallpaperConfig.getVideoInfo(this);
        panX = WallpaperConfig.getPanX(this);
        panY = WallpaperConfig.getPanY(this);

        previewController = new VideoPlaybackController("PreviewGL");
        previewController.setInitialConfig(activeVideo, activeMode, panX, panY);
        previewController.setVisible(false);

        buildUi();
        refreshUiState();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (previewController != null) {
            previewController.setVisible(true);
        }
        applySystemBarsVisibility();
    }

    @Override
    protected void onPause() {
        if (previewController != null) {
            previewController.setVisible(false);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (previewController != null) {
            previewController.destroy();
            previewController = null;
        }
        super.onDestroy();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (previewController == null) {
            return;
        }
        Rect frame = holder.getSurfaceFrame();
        int w = Math.max(1, frame.width());
        int h = Math.max(1, frame.height());
        previewController.onSurfaceCreated(holder.getSurface(), w, h);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (previewController != null) {
            previewController.onSurfaceChanged(width, height);
        }
        refreshUiState();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (previewController != null) {
            previewController.onSurfaceDestroyed();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_MEDIA || resultCode != RESULT_OK || data == null) {
            return;
        }
        Uri uri = data.getData();
        if (uri == null) {
            return;
        }
        startVideoImport(uri);
    }

    @SuppressWarnings("deprecation")
    private void configureEdgeToEdgeAndCutout() {
        Window window = getWindow();
        if (window == null) {
            return;
        }

        WindowManager.LayoutParams lp = window.getAttributes();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        window.setAttributes(lp);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
        } else {
            applyLegacyEdgeToEdgeFlags(window);
        }
    }

    @SuppressWarnings("deprecation")
    private static void applyLegacyEdgeToEdgeFlags(Window window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        View decor = window.getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    private void applySystemBarsVisibility() {
        Window window = getWindow();
        if (window == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                if (hudHidden) {
                    controller.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    controller.hide(WindowInsets.Type.systemBars());
                } else {
                    controller.show(WindowInsets.Type.systemBars());
                }
            }
        } else {
            applyLegacySystemBarsVisibility(window, hudHidden);
        }
    }

    @SuppressWarnings("deprecation")
    private static void applyLegacySystemBarsVisibility(Window window, boolean hideBars) {
        View decor = window.getDecorView();
        int baseFlags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (hideBars) {
            baseFlags |= View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION;
        }
        decor.setSystemUiVisibility(baseFlags);
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // 1. Full-screen SurfaceView spanning behind status bar, nav bar, and camera cutout.
        previewSurfaceView = new SurfaceView(this);
        previewSurfaceView.getHolder().addCallback(this);
        attachPreviewTouchHandler(previewSurfaceView);
        root.addView(previewSurfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // 2. Safe-inset floating HUD container above the SurfaceView.
        hudOverlay = new FrameLayout(this);
        root.addView(hudOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        final int basePad = dp(16);
        hudOverlay.setPadding(basePad, basePad, basePad, basePad);
        hudOverlay.setOnApplyWindowInsetsListener((v, insets) -> {
            InsetsPadding p = extractSafeInsets(insets);
            v.setPadding(
                    basePad + p.left,
                    basePad + p.top,
                    basePad + p.right,
                    basePad + p.bottom);
            return insets;
        });

        // Top info pill
        LinearLayout topPill = new LinearLayout(this);
        topPill.setOrientation(LinearLayout.VERTICAL);
        topPill.setPadding(dp(16), dp(12), dp(16), dp(12));
        topPill.setBackground(createRoundedBackground(0xCC101318, 0x26FFFFFF, dp(1), dp(16)));

        infoTitleView = new TextView(this);
        infoTitleView.setTextColor(Color.WHITE);
        infoTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        infoTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        topPill.addView(infoTitleView);

        infoSubtitleView = new TextView(this);
        infoSubtitleView.setTextColor(0xB3FFFFFF);
        infoSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        infoSubtitleView.setPadding(0, dp(2), 0, 0);
        topPill.addView(infoSubtitleView);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hudOverlay.addView(topPill, topLp);

        // Center empty state card
        emptyOverlay = new LinearLayout(this);
        emptyOverlay.setOrientation(LinearLayout.VERTICAL);
        emptyOverlay.setGravity(Gravity.CENTER_HORIZONTAL);
        emptyOverlay.setPadding(dp(24), dp(22), dp(24), dp(22));
        emptyOverlay.setBackground(createRoundedBackground(0xCC101318, 0x26FFFFFF, dp(1), dp(20)));

        TextView emptyTitle = new TextView(this);
        emptyTitle.setText(R.string.empty_title);
        emptyTitle.setTextColor(Color.WHITE);
        emptyTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        emptyTitle.setTypeface(Typeface.DEFAULT_BOLD);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyOverlay.addView(emptyTitle);

        TextView emptySub = new TextView(this);
        emptySub.setText(R.string.empty_subtitle);
        emptySub.setTextColor(0xB3FFFFFF);
        emptySub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        emptySub.setGravity(Gravity.CENTER);
        emptySub.setPadding(0, dp(8), 0, dp(16));
        emptyOverlay.addView(emptySub);

        TextView emptyPickBtn = createActionButton(getString(R.string.btn_select_video), true);
        emptyPickBtn.setOnClickListener(v -> launchMediaPicker());
        emptyOverlay.addView(emptyPickBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams emptyLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        emptyLp.leftMargin = dp(16);
        emptyLp.rightMargin = dp(16);
        hudOverlay.addView(emptyOverlay, emptyLp);

        // Bottom control dock
        LinearLayout bottomDock = new LinearLayout(this);
        bottomDock.setOrientation(LinearLayout.VERTICAL);
        bottomDock.setPadding(dp(14), dp(14), dp(14), dp(14));
        bottomDock.setBackground(createRoundedBackground(0xCC101318, 0x26FFFFFF, dp(1), dp(22)));

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        addModeButton(modeRow, ScaleMode.FILL, R.string.mode_fill);
        addModeButton(modeRow, ScaleMode.FIT, R.string.mode_fit);
        addModeButton(modeRow, ScaleMode.STRETCH, R.string.mode_stretch);
        addModeButton(modeRow, ScaleMode.ORIGINAL, R.string.mode_original);
        bottomDock.addView(modeRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // Description + optional Reset Center pill row
        LinearLayout descRow = new LinearLayout(this);
        descRow.setOrientation(LinearLayout.HORIZONTAL);
        descRow.setGravity(Gravity.CENTER_VERTICAL);
        descRow.setPadding(dp(4), dp(10), dp(4), dp(12));

        modeDescView = new TextView(this);
        modeDescView.setTextColor(0xB3FFFFFF);
        modeDescView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        descRow.addView(modeDescView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        resetCenterBtn = new TextView(this);
        resetCenterBtn.setText(R.string.btn_reset_center);
        resetCenterBtn.setTextColor(Color.WHITE);
        resetCenterBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        resetCenterBtn.setTypeface(Typeface.DEFAULT_BOLD);
        resetCenterBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        resetCenterBtn.setBackground(createRoundedBackground(0x2E3B82F6, 0x663B82F6, dp(1), dp(12)));
        resetCenterBtn.setVisibility(View.GONE);
        resetCenterBtn.setOnClickListener(v -> resetPanToCenter());
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        resetLp.leftMargin = dp(8);
        descRow.addView(resetCenterBtn, resetLp);

        bottomDock.addView(descRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView pickBtn = createActionButton(getString(R.string.btn_select_video), false);
        pickBtn.setOnClickListener(v -> launchMediaPicker());
        LinearLayout.LayoutParams pickLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        pickLp.rightMargin = dp(8);
        actionRow.addView(pickBtn, pickLp);

        TextView applyBtn = createActionButton(getString(R.string.btn_set_wallpaper), true);
        applyBtn.setOnClickListener(v -> launchLiveWallpaperChooser());
        LinearLayout.LayoutParams applyLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        applyLp.leftMargin = dp(8);
        actionRow.addView(applyBtn, applyLp);

        bottomDock.addView(actionRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams bottomLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hudOverlay.addView(bottomDock, bottomLp);

        // 3. Loading overlay during import/remux/encoding
        loadingOverlay = new FrameLayout(this);
        loadingOverlay.setBackgroundColor(0xAA000000);
        loadingOverlay.setClickable(true);
        loadingOverlay.setVisibility(View.GONE);

        LinearLayout loadingBox = new LinearLayout(this);
        loadingBox.setOrientation(LinearLayout.VERTICAL);
        loadingBox.setGravity(Gravity.CENTER);
        loadingBox.setPadding(dp(24), dp(20), dp(24), dp(20));
        loadingBox.setBackground(createRoundedBackground(0xEE101318, 0x26FFFFFF, dp(1), dp(18)));

        ProgressBar spinner = new ProgressBar(this);
        loadingBox.addView(spinner);

        TextView loadingText = new TextView(this);
        loadingText.setText(R.string.importing_video);
        loadingText.setTextColor(Color.WHITE);
        loadingText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        loadingText.setPadding(0, dp(12), 0, 0);
        loadingBox.addView(loadingText);

        loadingOverlay.addView(loadingBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        root.addView(loadingOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private void attachPreviewTouchHandler(SurfaceView surfaceView) {
        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            private float downX;
            private float downY;
            private float lastX;
            private float lastY;
            private boolean isDragging;
            private ScaleCalculator.Result dragTransform;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = lastX = event.getX();
                        downY = lastY = event.getY();
                        isDragging = false;
                        dragTransform = computeCurrentTransform();
                        return true;

                    case MotionEvent.ACTION_MOVE:
                        if (importing || activeVideo == null || dragTransform == null) {
                            return true;
                        }
                        float x = event.getX();
                        float y = event.getY();
                        if (!isDragging) {
                            double dist = Math.hypot(x - downX, y - downY);
                            if (dist > touchSlop && (dragTransform.canPanX() || dragTransform.canPanY())) {
                                isDragging = true;
                                lastX = x;
                                lastY = y;
                            }
                        }
                        if (isDragging) {
                            float dx = x - lastX;
                            float dy = y - lastY;
                            lastX = x;
                            lastY = y;
                            float[] updated = ScaleCalculator.applyDragDelta(
                                    panX,
                                    panY,
                                    dx,
                                    dy,
                                    v.getWidth(),
                                    v.getHeight(),
                                    dragTransform);
                            panX = updated[0];
                            panY = updated[1];
                            if (previewController != null) {
                                previewController.setPan(panX, panY);
                            }
                            updateResetCenterVisibility();
                        }
                        return true;

                    case MotionEvent.ACTION_UP:
                        if (isDragging) {
                            isDragging = false;
                            WallpaperConfig.setPan(MainActivity.this, panX, panY);
                            updateResetCenterVisibility();
                        } else {
                            v.performClick();
                            toggleHud();
                        }
                        return true;

                    case MotionEvent.ACTION_CANCEL:
                        if (isDragging) {
                            isDragging = false;
                            WallpaperConfig.setPan(MainActivity.this, panX, panY);
                            updateResetCenterVisibility();
                        }
                        return true;

                    default:
                        return false;
                }
            }
        });
    }

    private void addModeButton(LinearLayout row, ScaleMode mode, int labelResId) {
        TextView btn = new TextView(this);
        btn.setText(labelResId);
        btn.setGravity(Gravity.CENTER);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setPadding(dp(6), dp(10), dp(6), dp(10));
        btn.setSingleLine(true);
        btn.setOnClickListener(v -> onSelectScaleMode(mode));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        int margin = dp(3);
        lp.setMargins(margin, 0, margin, 0);
        row.addView(btn, lp);
        modeButtons.put(mode, btn);
    }

    private TextView createActionButton(String text, boolean primary) {
        TextView btn = new TextView(this);
        btn.setText(text);
        btn.setGravity(Gravity.CENTER);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setPadding(dp(16), dp(13), dp(16), dp(13));
        btn.setBackground(primary
                ? createRoundedBackground(0xFF3B82F6, 0x00000000, 0, dp(14))
                : createRoundedBackground(0x26FFFFFF, 0x33FFFFFF, dp(1), dp(14)));
        return btn;
    }

    private void onSelectScaleMode(ScaleMode mode) {
        if (importing) {
            return;
        }
        activeMode = mode;
        WallpaperConfig.setScaleMode(this, mode);
        if (previewController != null) {
            previewController.setScaleMode(mode);
        }
        refreshUiState();
    }

    private void resetPanToCenter() {
        if (importing) {
            return;
        }
        panX = 0.0f;
        panY = 0.0f;
        WallpaperConfig.setPan(this, 0.0f, 0.0f);
        if (previewController != null) {
            previewController.setPan(0.0f, 0.0f);
        }
        updateResetCenterVisibility();
    }

    private void toggleHud() {
        if (importing || activeVideo == null) {
            return;
        }
        hudHidden = !hudHidden;
        hudOverlay.setVisibility(hudHidden ? View.GONE : View.VISIBLE);
        applySystemBarsVisibility();
    }

    @SuppressWarnings("deprecation")
    private void launchMediaPicker() {
        if (importing) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "video/*", "image/gif", "image/png", "image/apng"
        });
        try {
            startActivityForResult(intent, REQ_PICK_MEDIA);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.import_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void startVideoImport(Uri uri) {
        importing = true;
        hudHidden = false;
        hudOverlay.setVisibility(View.VISIBLE);
        loadingOverlay.setVisibility(View.VISIBLE);
        applySystemBarsVisibility();

        VideoImporter.importFromUri(this, uri, new VideoImporter.Callback() {
            @Override
            public void onImportSucceeded(WallpaperConfig.VideoInfo videoInfo) {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                importing = false;
                loadingOverlay.setVisibility(View.GONE);
                activeVideo = videoInfo;
                panX = 0.0f;
                panY = 0.0f;
                if (previewController != null) {
                    previewController.setPan(0.0f, 0.0f);
                    previewController.setVideoInfo(videoInfo);
                }
                refreshUiState();
            }

            @Override
            public void onImportFailed(String message) {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                importing = false;
                loadingOverlay.setVisibility(View.GONE);
                Toast.makeText(MainActivity.this, R.string.import_failed, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void launchLiveWallpaperChooser() {
        if (importing) {
            return;
        }
        Intent intent = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
        intent.putExtra(
                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                new ComponentName(this, VideoWallpaperService.class));
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER));
            } catch (ActivityNotFoundException ignored) {
                Toast.makeText(this, R.string.wallpaper_picker_unavailable, Toast.LENGTH_LONG).show();
            }
        }
    }

    private void refreshUiState() {
        for (Map.Entry<ScaleMode, TextView> entry : modeButtons.entrySet()) {
            boolean selected = entry.getKey() == activeMode;
            TextView btn = entry.getValue();
            btn.setTextColor(selected ? Color.WHITE : 0xCCFFFFFF);
            btn.setBackground(selected
                    ? createRoundedBackground(0xFF3B82F6, 0x00000000, 0, dp(12))
                    : createRoundedBackground(0x1AFFFFFF, 0x22FFFFFF, dp(1), dp(12)));
        }

        modeDescView.setText(getModeDescriptionRes(activeMode));

        if (activeVideo != null && activeVideo.isValid()) {
            emptyOverlay.setVisibility(View.GONE);
            int dispW = ScaleCalculator.effectiveWidth(
                    activeVideo.width, activeVideo.height, activeVideo.rotation);
            int dispH = ScaleCalculator.effectiveHeight(
                    activeVideo.width, activeVideo.height, activeVideo.rotation);
            String badge = getBadgeString(activeVideo);
            String duration = formatDuration(activeVideo.durationMs);
            infoTitleView.setText(String.format(
                    Locale.US, "%dx%d \u00B7 %s \u00B7 %s", dispW, dispH, duration, badge));

            ScaleCalculator.Result transform = computeCurrentTransform();
            if (transform != null && (transform.canPanX() || transform.canPanY())) {
                String arrows = (transform.canPanX() && transform.canPanY())
                        ? "\u2725"
                        : (transform.canPanX() ? "\u2194" : "\u2195");
                infoSubtitleView.setText(getString(R.string.drag_and_tap_hint, arrows));
            } else {
                infoSubtitleView.setText(R.string.tap_to_toggle_hud);
            }
        } else {
            emptyOverlay.setVisibility(View.VISIBLE);
            infoTitleView.setText(R.string.app_name);
            infoSubtitleView.setText(R.string.empty_title);
        }

        updateResetCenterVisibility();
    }

    private void updateResetCenterVisibility() {
        if (resetCenterBtn == null) {
            return;
        }
        ScaleCalculator.Result t = computeCurrentTransform();
        boolean hasOverflow = t != null && (t.canPanX() || t.canPanY());
        boolean isPanned = Math.abs(panX) > 0.005f || Math.abs(panY) > 0.005f;
        resetCenterBtn.setVisibility(
                (activeVideo != null && activeVideo.isValid() && hasOverflow && isPanned)
                        ? View.VISIBLE
                        : View.GONE);
    }

    private ScaleCalculator.Result computeCurrentTransform() {
        if (activeVideo == null || !activeVideo.isValid() || previewSurfaceView == null) {
            return null;
        }
        int sw = previewSurfaceView.getWidth();
        int sh = previewSurfaceView.getHeight();
        if (sw <= 0 || sh <= 0) {
            return null;
        }
        return ScaleCalculator.computeTransform(
                sw,
                sh,
                activeVideo.width,
                activeVideo.height,
                activeVideo.rotation,
                activeMode,
                panX,
                panY);
    }

    private String getBadgeString(WallpaperConfig.VideoInfo info) {
        if (WallpaperConfig.SOURCE_GIF.equals(info.sourceType)) {
            return getString(R.string.badge_gif);
        }
        if (WallpaperConfig.SOURCE_APNG.equals(info.sourceType)) {
            return getString(R.string.badge_apng);
        }
        return getString(info.audioStripped ? R.string.badge_muted : R.string.badge_raw_muted);
    }

    private static int getModeDescriptionRes(ScaleMode mode) {
        switch (mode) {
            case FIT:
                return R.string.desc_fit;
            case STRETCH:
                return R.string.desc_stretch;
            case ORIGINAL:
                return R.string.desc_original;
            case FILL:
            default:
                return R.string.desc_fill;
        }
    }

    private static String formatDuration(long durationMs) {
        if (durationMs <= 0L) {
            return "0:00";
        }
        long totalSec = durationMs / 1000L;
        long mins = totalSec / 60L;
        long secs = totalSec % 60L;
        return String.format(Locale.US, "%d:%02d", mins, secs);
    }

    private GradientDrawable createRoundedBackground(
            int fillColor, int strokeColor, int strokeWidthPx, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0) {
            d.setStroke(strokeWidthPx, strokeColor);
        }
        return d;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private static final class InsetsPadding {
        final int left;
        final int top;
        final int right;
        final int bottom;

        InsetsPadding(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    private static InsetsPadding extractSafeInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            return new InsetsPadding(safe.left, safe.top, safe.right, safe.bottom);
        }
        return extractLegacySafeInsets(insets);
    }

    @SuppressWarnings("deprecation")
    private static InsetsPadding extractLegacySafeInsets(WindowInsets insets) {
        int l = insets.getSystemWindowInsetLeft();
        int t = insets.getSystemWindowInsetTop();
        int r = insets.getSystemWindowInsetRight();
        int b = insets.getSystemWindowInsetBottom();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                l = Math.max(l, cutout.getSafeInsetLeft());
                t = Math.max(t, cutout.getSafeInsetTop());
                r = Math.max(r, cutout.getSafeInsetRight());
                b = Math.max(b, cutout.getSafeInsetBottom());
            }
        }
        return new InsetsPadding(l, t, r, b);
    }
}
