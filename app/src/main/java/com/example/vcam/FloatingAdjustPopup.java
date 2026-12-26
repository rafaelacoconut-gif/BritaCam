package com.example.vcam;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XposedBridge;

/**
 * In-window draggable floating button and popup editor injected into the active camera Activity.
 * Allows real-time adjustment of zoom, size, aspect ratio, and position without extra permissions.
 */
public class FloatingAdjustPopup {

    private static final String OVERLAY_TAG = "VCAM_FLOATING_ADJUST_OVERLAY";
    private static final int ACCENT_COLOR = 0xFF00D2A0;

    private static final AtomicBoolean initialized = new AtomicBoolean(false);
    private static final AtomicLong sessionSeq = new AtomicLong(0);
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static volatile boolean cameraActive = false;
    private static volatile String activeVideoPath = null;
    private static WeakReference<Activity> currentActivityRef = new WeakReference<>(null);
    private static WeakReference<Activity> cameraActivityRef = new WeakReference<>(null);

    private static boolean hasSavedCollapsedPos = false;
    private static float savedCollapsedX = 0f;
    private static float savedCollapsedY = 0f;

    public static void init(Application application) {
        if (application == null || !initialized.compareAndSet(false, true)) {
            return;
        }
        try {
            application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                    if (!isActivityUsable(currentActivityRef.get())) {
                        currentActivityRef = new WeakReference<>(activity);
                    }
                }

                @Override
                public void onActivityStarted(Activity activity) {
                    if (!isActivityUsable(currentActivityRef.get())) {
                        currentActivityRef = new WeakReference<>(activity);
                    }
                }

                @Override
                public void onActivityResumed(Activity activity) {
                    currentActivityRef = new WeakReference<>(activity);
                    if (cameraActive) {
                        Activity camAct = cameraActivityRef.get();
                        if (camAct == null || camAct == activity) {
                            cameraActivityRef = new WeakReference<>(activity);
                            attachToActivity(activity);
                        }
                    }
                }

                @Override
                public void onActivityPaused(Activity activity) {
                    // Keep state so returning to camera restores overlay cleanly
                }

                @Override
                public void onActivityStopped(Activity activity) {
                }

                @Override
                public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
                }

                @Override
                public void onActivityDestroyed(Activity activity) {
                    removeFromActivity(activity);
                    if (cameraActivityRef.get() == activity) {
                        cameraActivityRef = new WeakReference<>(null);
                        cameraActive = false;
                    }
                    if (currentActivityRef.get() == activity) {
                        currentActivityRef = new WeakReference<>(null);
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("【VCAM】[popup-init] " + t);
        }
    }

    public static void onCameraActive(String videoPath) {
        activeVideoPath = videoPath;
        cameraActive = true;
        final long seq = sessionSeq.incrementAndGet();
        TransformConfig.loadIfNeeded(videoPath);

        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!cameraActive || sessionSeq.get() != seq) {
                    return;
                }
                Activity activity = currentActivityRef.get();
                if (!isActivityUsable(activity)) {
                    activity = cameraActivityRef.get();
                }
                if (isActivityUsable(activity)) {
                    cameraActivityRef = new WeakReference<>(activity);
                    attachToActivity(activity);
                }
            }
        });
    }

    public static boolean isCameraActive() {
        return cameraActive;
    }

    public static void onCameraInactive() {
        cameraActive = false;
        final long seq = sessionSeq.incrementAndGet();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (cameraActive || sessionSeq.get() != seq) {
                    return;
                }
                Activity camAct = cameraActivityRef.get();
                if (camAct != null) {
                    removeFromActivity(camAct);
                }
                Activity curAct = currentActivityRef.get();
                if (curAct != null && curAct != camAct) {
                    removeFromActivity(curAct);
                }
                cameraActivityRef = new WeakReference<>(null);
            }
        });
    }

    private static boolean isActivityUsable(Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) {
            return false;
        }
        return activity.getWindow() != null && activity.getWindow().getDecorView() instanceof FrameLayout;
    }

    private static void attachToActivity(final Activity activity) {
        if (!isActivityUsable(activity)) {
            return;
        }
        try {
            FrameLayout decorView = (FrameLayout) activity.getWindow().getDecorView();
            View existing = decorView.findViewWithTag(OVERLAY_TAG);
            if (existing != null) {
                existing.setVisibility(View.VISIBLE);
                existing.bringToFront();
                return;
            }

            View overlay = createOverlayView(activity, decorView);
            overlay.setTag(OVERLAY_TAG);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START
            );
            decorView.addView(overlay, lp);

            DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            if (!hasSavedCollapsedPos) {
                savedCollapsedX = Math.max(dp(activity, 12), dm.widthPixels - dp(activity, 100));
                savedCollapsedY = dp(activity, 96);
                hasSavedCollapsedPos = true;
            }
            overlay.setTranslationX(savedCollapsedX);
            overlay.setTranslationY(savedCollapsedY);
            final View addedOverlay = overlay;
            final FrameLayout targetDecor = decorView;
            addedOverlay.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        clampPosition(addedOverlay, targetDecor, activity);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("【VCAM】[popup-attach] " + t);
        }
    }

    private static void removeFromActivity(Activity activity) {
        if (activity == null || activity.getWindow() == null) {
            return;
        }
        try {
            View decor = activity.getWindow().getDecorView();
            if (decor instanceof FrameLayout) {
                View existing = decor.findViewWithTag(OVERLAY_TAG);
                if (existing != null) {
                    ((FrameLayout) decor).removeView(existing);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static View createOverlayView(final Activity activity, final FrameLayout decorView) {
        final FrameLayout root = new FrameLayout(activity);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            root.setElevation(dp(activity, 16));
        }

        // 1. Collapsed draggable pill button
        final TextView collapsedBtn = new TextView(activity);
        collapsedBtn.setText("⚙ VCAM");
        collapsedBtn.setTextColor(Color.WHITE);
        collapsedBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        collapsedBtn.setTypeface(Typeface.DEFAULT_BOLD);
        collapsedBtn.setGravity(Gravity.CENTER);
        collapsedBtn.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8));
        collapsedBtn.setBackground(makeRoundedBg(0xB8161616, ACCENT_COLOR, dp(activity, 1.5f), dp(activity, 20)));

        // 2. Expanded popup card
        final LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setVisibility(View.GONE);
        panel.setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10));
        panel.setBackground(makeRoundedBg(0xD0121212, 0x55FFFFFF, dp(activity, 1), dp(activity, 14)));
        panel.setLayoutParams(new FrameLayout.LayoutParams(dp(activity, 280), ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.setClickable(true);

        // Header bar (draggable)
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(activity, 6));

        TextView titleView = new TextView(activity);
        titleView.setText("≡ Ajustar Câmera");
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(titleView, titleLp);

        TextView resetBtn = makeChipButton(activity, "Reset", 0xFF333333, Color.WHITE);
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        resetLp.rightMargin = dp(activity, 6);
        header.addView(resetBtn, resetLp);

        TextView closeBtn = makeChipButton(activity, "✕", 0xFF442222, Color.WHITE);
        header.addView(closeBtn);
        panel.addView(header);

        // Divider
        View divider = new View(activity);
        divider.setBackgroundColor(0x33FFFFFF);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 1));
        divLp.bottomMargin = dp(activity, 6);
        panel.addView(divider, divLp);

        // Slider references so Reset and Presets can sync UI
        final SliderRow zoomRow = addSliderRow(activity, panel, "Zoom", 350, new SliderBinder() {
            @Override
            public int valueToProgress() {
                return Math.round((TransformConfig.getZoom() - TransformConfig.MIN_ZOOM) * 100f);
            }

            @Override
            public String formatValue() {
                return String.format(Locale.US, "%.2fx", TransformConfig.getZoom());
            }

            @Override
            public void onProgress(int progress) {
                TransformConfig.setZoom(TransformConfig.MIN_ZOOM + progress / 100f);
            }
        });

        final SliderRow sizeRow = addSliderRow(activity, panel, "Tamanho", 130, new SliderBinder() {
            @Override
            public int valueToProgress() {
                return Math.round((TransformConfig.getSize() - TransformConfig.MIN_SIZE) * 100f);
            }

            @Override
            public String formatValue() {
                return String.format(Locale.US, "%d%%", Math.round(TransformConfig.getSize() * 100f));
            }

            @Override
            public void onProgress(int progress) {
                TransformConfig.setSize(TransformConfig.MIN_SIZE + progress / 100f);
            }
        });

        final SliderRow aspectRow = addSliderRow(activity, panel, "Proporção", 210, new SliderBinder() {
            @Override
            public int valueToProgress() {
                return Math.round((TransformConfig.getAspectRatio() - TransformConfig.MIN_ASPECT) * 100f);
            }

            @Override
            public String formatValue() {
                return String.format(Locale.US, "%.2f", TransformConfig.getAspectRatio());
            }

            @Override
            public void onProgress(int progress) {
                TransformConfig.setAspectRatio(TransformConfig.MIN_ASPECT + progress / 100f);
            }
        });

        // Aspect ratio quick presets row
        LinearLayout presetRow = new LinearLayout(activity);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams presetRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        presetRowLp.topMargin = dp(activity, 2);
        presetRowLp.bottomMargin = dp(activity, 6);

        final String[] presetLabels = {"9:16", "3:4", "Orig", "4:3", "16:9"};
        final float[] presetValues = {0.56f, 0.75f, 1.00f, 1.33f, 1.78f};
        for (int i = 0; i < presetLabels.length; i++) {
            final float targetRatio = presetValues[i];
            TextView chip = makeChipButton(activity, presetLabels[i], 0xFF262626, 0xFFEEEEEE);
            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) {
                chipLp.leftMargin = dp(activity, 4);
            }
            chip.setGravity(Gravity.CENTER);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    TransformConfig.setAspectRatio(targetRatio);
                    aspectRow.syncFromConfig();
                    TransformConfig.save(activeVideoPath);
                }
            });
            presetRow.addView(chip, chipLp);
        }
        panel.addView(presetRow, presetRowLp);

        final SliderRow offsetXRow = addSliderRow(activity, panel, "Posição X", 100, new SliderBinder() {
            @Override
            public int valueToProgress() {
                return Math.round((TransformConfig.getOffsetX() - TransformConfig.MIN_OFFSET) * 100f);
            }

            @Override
            public String formatValue() {
                return String.format(Locale.US, "%+d%%", Math.round(TransformConfig.getOffsetX() * 100f));
            }

            @Override
            public void onProgress(int progress) {
                TransformConfig.setOffsetX(TransformConfig.MIN_OFFSET + progress / 100f);
            }
        });

        final SliderRow offsetYRow = addSliderRow(activity, panel, "Posição Y", 100, new SliderBinder() {
            @Override
            public int valueToProgress() {
                return Math.round((TransformConfig.getOffsetY() - TransformConfig.MIN_OFFSET) * 100f);
            }

            @Override
            public String formatValue() {
                return String.format(Locale.US, "%+d%%", Math.round(TransformConfig.getOffsetY() * 100f));
            }

            @Override
            public void onProgress(int progress) {
                TransformConfig.setOffsetY(TransformConfig.MIN_OFFSET + progress / 100f);
            }
        });

        final Runnable syncAllRows = new Runnable() {
            @Override
            public void run() {
                zoomRow.syncFromConfig();
                sizeRow.syncFromConfig();
                aspectRow.syncFromConfig();
                offsetXRow.syncFromConfig();
                offsetYRow.syncFromConfig();
            }
        };
        syncAllRows.run();

        resetBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                TransformConfig.reset();
                syncAllRows.run();
                TransformConfig.save(activeVideoPath);
            }
        });

        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                panel.setVisibility(View.GONE);
                collapsedBtn.setVisibility(View.VISIBLE);
                root.setTranslationX(savedCollapsedX);
                root.setTranslationY(savedCollapsedY);
                clampPosition(root, decorView, activity);
            }
        });

        // Dragging on collapsed button (tap expands popup, drag moves pill)
        final int touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        collapsedBtn.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX, downRawY, startTransX, startTransY;
            private boolean isDragging;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startTransX = root.getTranslationX();
                        startTransY = root.getTranslationY();
                        isDragging = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!isDragging && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                            isDragging = true;
                        }
                        if (isDragging) {
                            root.setTranslationX(startTransX + dx);
                            root.setTranslationY(startTransY + dy);
                            clampPosition(root, decorView, activity);
                            savedCollapsedX = root.getTranslationX();
                            savedCollapsedY = root.getTranslationY();
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!isDragging) {
                            savedCollapsedX = root.getTranslationX();
                            savedCollapsedY = root.getTranslationY();
                            syncAllRows.run();
                            collapsedBtn.setVisibility(View.GONE);
                            panel.setVisibility(View.VISIBLE);
                            root.post(new Runnable() {
                                @Override
                                public void run() {
                                    clampPosition(root, decorView, activity);
                                }
                            });
                        }
                        return true;
                }
                return false;
            }
        });

        // Dragging on popup header moves the expanded popup cleanly
        header.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX, downRawY, startTransX, startTransY;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startTransX = root.getTranslationX();
                        startTransY = root.getTranslationY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        root.setTranslationX(startTransX + (event.getRawX() - downRawX));
                        root.setTranslationY(startTransY + (event.getRawY() - downRawY));
                        clampPosition(root, decorView, activity);
                        return true;
                    case MotionEvent.ACTION_UP:
                        return true;
                }
                return false;
            }
        });

        root.addView(collapsedBtn);
        root.addView(panel);
        return root;
    }

    private static void clampPosition(View view, FrameLayout parent, Context ctx) {
        int parentW = parent.getWidth();
        int parentH = parent.getHeight();
        if (parentW <= 0 || parentH <= 0) {
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            parentW = dm.widthPixels;
            parentH = dm.heightPixels;
        }
        int viewW = view.getWidth();
        int viewH = view.getHeight();
        float minX = dp(ctx, 4);
        float minY = dp(ctx, 28);
        float maxX = Math.max(minX, parentW - viewW - dp(ctx, 4));
        float maxY = Math.max(minY, parentH - viewH - dp(ctx, 16));

        float x = Math.max(minX, Math.min(maxX, view.getTranslationX()));
        float y = Math.max(minY, Math.min(maxY, view.getTranslationY()));
        view.setTranslationX(x);
        view.setTranslationY(y);
    }

    private interface SliderBinder {
        int valueToProgress();
        String formatValue();
        void onProgress(int progress);
    }

    private static class SliderRow {
        final SeekBar seekBar;
        final TextView valueLabel;
        final SliderBinder binder;
        boolean updatingProgrammatically = false;

        SliderRow(SeekBar seekBar, TextView valueLabel, SliderBinder binder) {
            this.seekBar = seekBar;
            this.valueLabel = valueLabel;
            this.binder = binder;
        }

        void syncFromConfig() {
            updatingProgrammatically = true;
            seekBar.setProgress(binder.valueToProgress());
            valueLabel.setText(binder.formatValue());
            updatingProgrammatically = false;
        }
    }

    private static SliderRow addSliderRow(Context ctx, LinearLayout parent, String label, int max, final SliderBinder binder) {
        LinearLayout rowHeader = new LinearLayout(ctx);
        rowHeader.setOrientation(LinearLayout.HORIZONTAL);

        TextView nameTv = new TextView(ctx);
        nameTv.setText(label);
        nameTv.setTextColor(0xFFDDDDDD);
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        rowHeader.addView(nameTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView valueTv = new TextView(ctx);
        valueTv.setTextColor(ACCENT_COLOR);
        valueTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        valueTv.setTypeface(Typeface.DEFAULT_BOLD);
        rowHeader.addView(valueTv);

        parent.addView(rowHeader);

        SeekBar seekBar = new SeekBar(new ContextThemeWrapper(ctx, android.R.style.Theme_DeviceDefault));
        seekBar.setMax(max);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ColorStateList tint = ColorStateList.valueOf(ACCENT_COLOR);
            seekBar.setProgressTintList(tint);
            seekBar.setThumbTintList(tint);
            seekBar.setProgressBackgroundTintList(ColorStateList.valueOf(0x66FFFFFF));
        }

        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.bottomMargin = dp(ctx, 4);
        parent.addView(seekBar, sbLp);

        final SliderRow sliderRow = new SliderRow(seekBar, valueTv, binder);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (sliderRow.updatingProgrammatically) {
                    return;
                }
                binder.onProgress(progress);
                valueTv.setText(binder.formatValue());
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                TransformConfig.save(activeVideoPath);
            }
        });
        return sliderRow;
    }

    private static TextView makeChipButton(Context ctx, String text, int bgColor, int textColor) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(ctx, 8), dp(ctx, 4), dp(ctx, 8), dp(ctx, 4));
        tv.setBackground(makeRoundedBg(bgColor, 0x33FFFFFF, dp(ctx, 1), dp(ctx, 8)));
        return tv;
    }

    private static GradientDrawable makeRoundedBg(int fillColor, int strokeColor, int strokePx, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) {
            d.setStroke(strokePx, strokeColor);
        }
        return d;
    }

    private static int dp(Context ctx, float value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, ctx.getResources().getDisplayMetrics()));
    }
}
