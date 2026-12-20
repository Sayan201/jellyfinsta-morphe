/*
 * Copyright (C) 2026 Jellyfinsta / piko <https://github.com/Sayan201/jellyfinsta-morphe>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.jellyfinsta.extension.instagram.patches.refresh;

import static app.jellyfinsta.extension.instagram.utils.IgStr.str;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;

import app.jellyfinsta.extension.instagram.utils.Pref;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.ResourceType;
import app.morphe.extension.shared.ResourceUtils;
import app.morphe.extension.shared.Utils;

/**
 * Guards accidental pull-to-refresh gestures on Home and Reels, and accidental Reels tab re-taps:
 * - Home: holds the refresh for 5 seconds while displaying a countdown Undo button in the top-right
 *   action bar (right beside Piko's settings icon when present). Tapping Undo cancels the refresh;
 *   otherwise the refresh fires automatically when the countdown ends.
 * - Reels: cancels the immediate refresh and displays a Liquid Glass confirmation dialog.
 */
@SuppressWarnings("unused")
public final class RefreshPullGuard {
    static final long HOME_UNDO_TIMEOUT_MS = 5000L;
    static final String HOME_SOURCE_ID = "main_feed_fragment_pull_to_refresh";

    private static final String ACTION_BAR_RIGHT_ID_NAME = "action_bar_buttons_container_right";
    private static final String CLIPS_TAB_ID_NAME = "clips_tab";
    private static final String ROOT_CLIPS_LAYOUT_ID_NAME = "root_clips_layout";
    private static final String CLIPS_SWIPE_REFRESH_CLASS = "ClipsSwipeRefreshLayout";
    private static final String UNDO_BUTTON_TAG = "jellyfinsta_home_refresh_undo_button";

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static int cachedActionBarRightId = -1;
    private static int cachedClipsTabId = -1;
    private static int cachedRootClipsLayoutId = -1;

    @Nullable
    private static PendingHomeRefresh pendingHomeRefresh;
    @Nullable
    private static WeakReference<Dialog> activeReelsDialogRef;

    // Tab re-tap tracking state (single main-thread touch stream)
    private static boolean tabDownWasSelectedReels;
    private static boolean tabTouchMoved;
    private static float tabDownRawX;
    private static float tabDownRawY;
    private static WeakReference<View> tabDownViewRef;
    private static boolean dispatchingSynthetic;
    private static boolean bypassingReelsTabGuard;

    // Optional test seam overrides
    @Nullable
    private static TestBridge testBridge;

    interface TestBridge {
        @Nullable
        String getRefreshSourceId(@Nullable View view);

        void invokeRefreshableListener(@Nullable Object listener);

        void invokeSwipeRefreshListener(@Nullable Object listener);
    }

    private static final class PendingHomeRefresh {
        final WeakReference<View> refreshViewRef;
        final WeakReference<Object> listenerRef;
        final WeakReference<ViewGroup> containerRef;
        final WeakReference<UndoCountdownButton> buttonRef;
        final Runnable fireRunnable;
        @Nullable
        final ValueAnimator animator;

        PendingHomeRefresh(
                View refreshView,
                Object listener,
                @Nullable ViewGroup container,
                @Nullable UndoCountdownButton button,
                Runnable fireRunnable,
                @Nullable ValueAnimator animator
        ) {
            this.refreshViewRef = new WeakReference<>(refreshView);
            this.listenerRef = new WeakReference<>(listener);
            this.containerRef = new WeakReference<>(container);
            this.buttonRef = new WeakReference<>(button);
            this.fireRunnable = fireRunnable;
            this.animator = animator;
        }
    }

    private RefreshPullGuard() {
    }

    // -------------------------------------------------------------------------
    // Patched bridge methods (replaced at index 0 by RefreshPullGuardPatch.kt)
    // -------------------------------------------------------------------------

    @Nullable
    public static String getRefreshSourceId(@Nullable View view) {
        if (testBridge != null) {
            return testBridge.getRefreshSourceId(view);
        }
        return null;
    }

    public static void invokeRefreshableListener(@Nullable Object listener) {
        if (testBridge != null) {
            testBridge.invokeRefreshableListener(listener);
        }
    }

    public static void invokeSwipeRefreshListener(@Nullable Object listener) {
        if (testBridge != null) {
            testBridge.invokeSwipeRefreshListener(listener);
        }
    }

    // -------------------------------------------------------------------------
    // Hook entry points
    // -------------------------------------------------------------------------

    /**
     * Called right before RefreshableNestedScrollingParent invokes its listener.
     * Returns true if the immediate refresh call should be skipped.
     */
    public static boolean interceptRefreshablePull(@Nullable View refreshView, @Nullable Object listener) {
        try {
            if (refreshView == null || listener == null) return false;
            if (!Pref.refreshPullGuard()) return false;

            String sourceId = getRefreshSourceId(refreshView);
            if (isReelsRefresh(refreshView, sourceId)) {
                if (!Pref.reelsRefreshConfirm()) return false;
                stopSpinnerAsync(refreshView);
                Activity activity = unwrapActivity(refreshView.getContext());
                if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                    return false;
                }
                showReelsConfirmDialog(activity, () -> {
                    setRefreshingSafe(refreshView, true);
                    invokeRefreshableListener(listener);
                });
                return true;
            }

            if (isHomeRefresh(sourceId)) {
                if (!Pref.homeRefreshUndo()) return false;
                stopSpinnerAsync(refreshView);
                scheduleHomeUndo(refreshView, listener);
                return true;
            }
            return false;
        } catch (Throwable t) {
            Logger.printException(() -> "RefreshPullGuard: interceptRefreshablePull failed", t);
            return false;
        }
    }

    /**
     * Called right before SwipeRefreshLayout's animation listener invokes OnRefreshListener.
     * Returns true if the immediate refresh call should be skipped.
     */
    public static boolean interceptSwipeRefreshPull(@Nullable View refreshView, @Nullable Object listener) {
        try {
            if (refreshView == null || listener == null) return false;
            if (!Pref.refreshPullGuard() || !Pref.reelsRefreshConfirm()) return false;
            if (!isReelsSwipeRefreshView(refreshView)) return false;

            stopSpinnerAsync(refreshView);
            Activity activity = unwrapActivity(refreshView.getContext());
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                return false;
            }
            showReelsConfirmDialog(activity, () -> {
                setRefreshingSafe(refreshView, true);
                invokeSwipeRefreshListener(listener);
            });
            return true;
        } catch (Throwable t) {
            Logger.printException(() -> "RefreshPullGuard: interceptSwipeRefreshPull failed", t);
            return false;
        }
    }

    /**
     * Called at the start of the tab item's onTouch(View, MotionEvent).
     * Returns true when a re-tap on the already-selected Reels tab is intercepted.
     */
    public static boolean onTabChildTouch(@Nullable View view, @Nullable MotionEvent event) {
        try {
            if (view == null || event == null) return false;
            if (dispatchingSynthetic || bypassingReelsTabGuard) return false;
            if (!Pref.refreshPullGuard() || !Pref.reelsRefreshConfirm()) return false;

            int action = event.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN: {
                    tabTouchMoved = false;
                    tabDownRawX = event.getRawX();
                    tabDownRawY = event.getRawY();
                    tabDownWasSelectedReels = view.isSelected() && isReelsTabView(view);
                    tabDownViewRef = tabDownWasSelectedReels ? new WeakReference<>(view) : null;
                    return false;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (tabDownWasSelectedReels && !tabTouchMoved) {
                        int slop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop();
                        float dx = event.getRawX() - tabDownRawX;
                        float dy = event.getRawY() - tabDownRawY;
                        if (dx * dx + dy * dy > slop * slop) {
                            tabTouchMoved = true;
                        }
                    }
                    return false;
                }
                case MotionEvent.ACTION_CANCEL: {
                    clearTabTouchState();
                    return false;
                }
                case MotionEvent.ACTION_UP: {
                    boolean matches = tabDownWasSelectedReels
                            && !tabTouchMoved
                            && tabDownViewRef != null
                            && tabDownViewRef.get() == view
                            && isPointInsideView(view, event.getX(), event.getY())
                            && view.isSelected()
                            && isReelsTabView(view);
                    clearTabTouchState();
                    if (!matches) return false;

                    Activity activity = unwrapActivity(view.getContext());
                    if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                        return false;
                    }

                    sendSyntheticCancel(view, event);
                    final WeakReference<View> viewRef = new WeakReference<>(view);
                    showReelsConfirmDialog(activity, () -> {
                        View target = viewRef.get();
                        if (target != null && target.isAttachedToWindow()) {
                            replayReelsTabTap(target);
                        }
                    });
                    return true;
                }
                default:
                    return false;
            }
        } catch (Throwable t) {
            clearTabTouchState();
            Logger.printException(() -> "RefreshPullGuard: onTabChildTouch failed", t);
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Home 5-second Undo button
    // -------------------------------------------------------------------------

    static void scheduleHomeUndo(View refreshView, Object listener) {
        cancelPendingHomeRefresh(false);

        ViewGroup container = findHomeActionBarRightContainer(refreshView);
        Context context = container != null ? container.getContext() : refreshView.getContext();
        UndoCountdownButton undoButton = null;
        ValueAnimator animator = null;

        if (container != null) {
            // Remove any leftover undo button with our tag before adding a fresh one
            View stale = container.findViewWithTag(UNDO_BUTTON_TAG);
            if (stale != null) {
                container.removeView(stale);
            }

            undoButton = new UndoCountdownButton(context, isNightMode(context));
            undoButton.setTag(UNDO_BUTTON_TAG);
            undoButton.setContentDescription(safeStr("jellyfinsta_refresh_undo_desc", "Undo pending refresh"));
            int sizePx = dp(context, 34);
            ViewGroup.MarginLayoutParams lp = createActionBarLayoutParams(container, sizePx, dp(context, 4));
            undoButton.setLayoutParams(lp);
            undoButton.setAlpha(0f);
            undoButton.setScaleX(0.7f);
            undoButton.setScaleY(0.7f);

            // Insert at index 0 so it sits right next to Piko's settings icon / top-right controls
            container.addView(undoButton, 0);
            undoButton.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(200L)
                    .setInterpolator(new OvershootInterpolator(1.3f))
                    .start();

            final UndoCountdownButton finalButton = undoButton;
            animator = ValueAnimator.ofFloat(1f, 0f);
            animator.setDuration(HOME_UNDO_TIMEOUT_MS);
            animator.setInterpolator(null); // linear countdown
            animator.addUpdateListener(anim -> finalButton.setProgress((float) anim.getAnimatedValue()));
            animator.start();

            undoButton.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                cancelPendingHomeRefresh(true);
            });
            undoButton.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(@NonNull View v) {
                }

                @Override
                public void onViewDetachedFromWindow(@NonNull View v) {
                    PendingHomeRefresh current = pendingHomeRefresh;
                    if (current != null && current.buttonRef.get() == v) {
                        cancelPendingHomeRefresh(false);
                    }
                }
            });
        }

        final Runnable fireRunnable = () -> {
            PendingHomeRefresh current = pendingHomeRefresh;
            if (current == null || current.refreshViewRef.get() != refreshView) {
                return;
            }
            Object savedListener = current.listenerRef.get();
            View savedView = current.refreshViewRef.get();
            cleanupPendingUi(current);
            pendingHomeRefresh = null;

            if (savedView != null && savedListener != null && savedView.isAttachedToWindow()) {
                setRefreshingSafe(savedView, true);
                invokeRefreshableListener(savedListener);
            }
        };

        pendingHomeRefresh = new PendingHomeRefresh(
                refreshView,
                listener,
                container,
                undoButton,
                fireRunnable,
                animator
        );
        MAIN_HANDLER.postDelayed(fireRunnable, HOME_UNDO_TIMEOUT_MS);
    }

    public static void cancelPendingHomeRefresh(boolean showToast) {
        PendingHomeRefresh current = pendingHomeRefresh;
        if (current == null) return;
        pendingHomeRefresh = null;
        MAIN_HANDLER.removeCallbacks(current.fireRunnable);
        cleanupPendingUi(current);
        if (showToast) {
            try {
                Utils.showToastShort(safeStr("jellyfinsta_refresh_cancelled", "Refresh cancelled"));
            } catch (Throwable ignored) {
            }
        }
    }

    private static void cleanupPendingUi(PendingHomeRefresh pending) {
        if (pending.animator != null) {
            pending.animator.cancel();
        }
        UndoCountdownButton button = pending.buttonRef.get();
        ViewGroup container = pending.containerRef.get();
        if (button != null && container != null) {
            button.animate().cancel();
            if (button.getParent() == container) {
                button.animate()
                        .alpha(0f)
                        .scaleX(0.7f)
                        .scaleY(0.7f)
                        .setDuration(140L)
                        .withEndAction(() -> {
                            if (button.getParent() == container) {
                                container.removeView(button);
                            }
                        })
                        .start();
            }
        }
    }

    private static ViewGroup.MarginLayoutParams createActionBarLayoutParams(
            ViewGroup container,
            int sizePx,
            int sideMarginPx
    ) {
        if (container instanceof LinearLayout) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sizePx, sizePx);
            lp.gravity = Gravity.CENTER_VERTICAL;
            lp.setMarginStart(sideMarginPx);
            lp.setMarginEnd(sideMarginPx);
            return lp;
        }
        if (container instanceof FrameLayout) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER_VERTICAL);
            lp.setMarginStart(sideMarginPx);
            lp.setMarginEnd(sideMarginPx);
            return lp;
        }
        ViewGroup.MarginLayoutParams lp = new ViewGroup.MarginLayoutParams(sizePx, sizePx);
        lp.setMarginStart(sideMarginPx);
        lp.setMarginEnd(sideMarginPx);
        return lp;
    }

    @Nullable
    static ViewGroup findHomeActionBarRightContainer(View refreshView) {
        int id = resolveActionBarRightId(refreshView.getContext());
        if (id == 0) return null;

        // Walk up the view tree from the refresh parent to prefer the enclosing Home container
        ViewParent parent = refreshView.getParent();
        while (parent instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) parent;
            View found = group.findViewById(id);
            if (found instanceof ViewGroup) {
                return (ViewGroup) found;
            }
            parent = group.getParent();
        }

        Activity activity = unwrapActivity(refreshView.getContext());
        if (activity != null) {
            View found = activity.findViewById(id);
            if (found instanceof ViewGroup) {
                return (ViewGroup) found;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Reels Liquid Glass confirmation dialog
    // -------------------------------------------------------------------------

    static void showReelsConfirmDialog(Activity activity, Runnable onConfirm) {
        Dialog existing = activeReelsDialogRef != null ? activeReelsDialogRef.get() : null;
        if (existing != null && existing.isShowing()) {
            return;
        }

        boolean dark = isNightMode(activity);
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setDimAmount(dark ? 0.45f : 0.30f);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Api31WindowBlurBridge.applyBlurBehind(window, 48);
            }
        }

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        int hPad = dp(activity, 22);
        int vPad = dp(activity, 22);
        card.setPadding(hPad, vPad, hPad, dp(activity, 18));
        card.setBackground(new LiquidGlassCardDrawable(activity, dark));

        int primaryText = dark ? Color.WHITE : 0xFF111114;
        int secondaryText = dark ? 0xCCFFFFFF : 0xB3111114;

        TextView titleView = new TextView(activity);
        titleView.setText(safeStr("jellyfinsta_reels_refresh_title", "Refresh Reels?"));
        titleView.setTextColor(primaryText);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        titleView.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        titleView.setGravity(Gravity.CENTER);
        card.addView(titleView);

        TextView messageView = new TextView(activity);
        messageView.setText(safeStr(
                "jellyfinsta_reels_refresh_message",
                "Reload your Reels feed and lose your current position?"
        ));
        messageView.setTextColor(secondaryText);
        messageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        messageView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        msgLp.topMargin = dp(activity, 8);
        card.addView(messageView, msgLp);

        LinearLayout buttonsRow = new LinearLayout(activity);
        buttonsRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonsRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        rowLp.topMargin = dp(activity, 20);

        TextView cancelBtn = createGlassPillButton(
                activity,
                safeStr("jellyfinsta_cancel", "Cancel"),
                dark ? 0x1FFFFFFF : 0x14000000,
                dark ? 0x33FFFFFF : 0x22000000,
                primaryText
        );
        cancelBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dialog.dismiss();
        });

        TextView refreshBtn = createGlassPillButton(
                activity,
                safeStr("jellyfinsta_reels_refresh_action", "Refresh"),
                dark ? 0xE6FFFFFF : 0xE6111114,
                dark ? 0xFFFFFFFF : 0xFF111114,
                dark ? 0xFF111114 : Color.WHITE
        );
        refreshBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dialog.dismiss();
            onConfirm.run();
        });

        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, dp(activity, 44), 1f);
        cancelLp.setMarginEnd(dp(activity, 6));
        LinearLayout.LayoutParams refreshLp = new LinearLayout.LayoutParams(0, dp(activity, 44), 1f);
        refreshLp.setMarginStart(dp(activity, 6));

        buttonsRow.addView(cancelBtn, cancelLp);
        buttonsRow.addView(refreshBtn, refreshLp);
        card.addView(buttonsRow, rowLp);

        FrameLayout wrapper = new FrameLayout(activity);
        int widthPx = Math.min(dp(activity, 310),
                Math.round(activity.getResources().getDisplayMetrics().widthPixels * 0.84f));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                widthPx,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        );
        wrapper.addView(card, cardLp);
        wrapper.setOnClickListener(v -> dialog.dismiss());
        card.setClickable(true);

        dialog.setContentView(wrapper);
        dialog.setOnDismissListener(d -> {
            if (activeReelsDialogRef != null && activeReelsDialogRef.get() == d) {
                activeReelsDialogRef = null;
            }
        });

        card.setAlpha(0f);
        card.setScaleX(0.90f);
        card.setScaleY(0.90f);
        activeReelsDialogRef = new WeakReference<>(dialog);
        dialog.show();

        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        card.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(220L)
                .setInterpolator(new DecelerateInterpolator(1.6f))
                .start();
    }

    private static TextView createGlassPillButton(
            Context context,
            String text,
            int fillColor,
            int strokeColor,
            int textColor
    ) {
        TextView btn = new TextView(context);
        btn.setText(text);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        btn.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        btn.setGravity(Gravity.CENTER);
        btn.setClickable(true);
        btn.setFocusable(true);

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(context, 22));
        bg.setColor(fillColor);
        bg.setStroke(Math.max(1, dp(context, 1)), strokeColor);
        btn.setBackground(bg);
        return btn;
    }

    // -------------------------------------------------------------------------
    // Helpers: identification, spinner control, synthetic touch replay
    // -------------------------------------------------------------------------

    static boolean isHomeRefresh(@Nullable String sourceId) {
        return HOME_SOURCE_ID.equals(sourceId);
    }

    static boolean isReelsRefresh(@Nullable View view, @Nullable String sourceId) {
        if (sourceId != null) {
            String lower = sourceId.toLowerCase();
            if (lower.contains("clips") || lower.contains("reel")) {
                return true;
            }
        }
        return view != null && isInsideRootClipsLayout(view);
    }

    static boolean isReelsSwipeRefreshView(@Nullable View view) {
        if (view == null) return false;
        String name = view.getClass().getName();
        if (name.contains(CLIPS_SWIPE_REFRESH_CLASS)) {
            return true;
        }
        return isInsideRootClipsLayout(view);
    }

    private static boolean isInsideRootClipsLayout(View view) {
        int rootClipsId = resolveRootClipsLayoutId(view.getContext());
        if (rootClipsId == 0) return false;
        View current = view;
        while (current != null) {
            if (current.getId() == rootClipsId) {
                return true;
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
        }
        return false;
    }

    static boolean isReelsTabView(View view) {
        int clipsTabId = resolveClipsTabId(view.getContext());
        if (clipsTabId != 0 && view.getId() == clipsTabId) {
            return true;
        }
        CharSequence cd = view.getContentDescription();
        if (cd != null && cd.toString().toLowerCase().contains("reel")) {
            return true;
        }
        return false;
    }

    private static boolean isPointInsideView(View view, float x, float y) {
        return x >= 0f && y >= 0f && x <= view.getWidth() && y <= view.getHeight();
    }

    private static void sendSyntheticCancel(View view, MotionEvent sourceEvent) {
        dispatchingSynthetic = true;
        try {
            MotionEvent cancel = MotionEvent.obtain(sourceEvent);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            try {
                view.dispatchTouchEvent(cancel);
            } finally {
                cancel.recycle();
            }
        } finally {
            dispatchingSynthetic = false;
        }
    }

    private static void replayReelsTabTap(View view) {
        bypassingReelsTabGuard = true;
        try {
            long now = SystemClock.uptimeMillis();
            float cx = Math.max(1f, view.getWidth() * 0.5f);
            float cy = Math.max(1f, view.getHeight() * 0.5f);
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cx, cy, 0);
            MotionEvent up = MotionEvent.obtain(now, now + 20L, MotionEvent.ACTION_UP, cx, cy, 0);
            try {
                view.dispatchTouchEvent(down);
                view.dispatchTouchEvent(up);
            } finally {
                down.recycle();
                up.recycle();
            }
        } finally {
            bypassingReelsTabGuard = false;
        }
    }

    private static void clearTabTouchState() {
        tabDownWasSelectedReels = false;
        tabTouchMoved = false;
        tabDownViewRef = null;
    }

    private static void stopSpinnerAsync(View refreshView) {
        refreshView.post(() -> setRefreshingSafe(refreshView, false));
    }

    private static void setRefreshingSafe(View refreshView, boolean refreshing) {
        try {
            Method m = refreshView.getClass().getMethod("setRefreshing", boolean.class);
            m.invoke(refreshView, refreshing);
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    private static Activity unwrapActivity(@Nullable Context context) {
        Context current = context;
        int depth = 0;
        while (current instanceof ContextWrapper && depth < 12) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
            depth++;
        }
        return null;
    }

    private static boolean isNightMode(Context context) {
        int mask = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES;
    }

    private static String safeStr(String key, String fallback) {
        try {
            String value = str(key);
            return (value != null && !value.isEmpty() && !value.equals(key)) ? value : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    private static int resolveId(Context context, String name) {
        try {
            int direct = context.getResources().getIdentifier(name, "id", context.getPackageName());
            if (direct != 0) return direct;
        } catch (Throwable ignored) {
        }
        try {
            return ResourceUtils.getIdentifier(ResourceType.ID, name);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int resolveActionBarRightId(Context context) {
        if (cachedActionBarRightId == -1) {
            cachedActionBarRightId = resolveId(context, ACTION_BAR_RIGHT_ID_NAME);
        }
        return cachedActionBarRightId;
    }

    private static int resolveClipsTabId(Context context) {
        if (cachedClipsTabId == -1) {
            cachedClipsTabId = resolveId(context, CLIPS_TAB_ID_NAME);
        }
        return cachedClipsTabId;
    }

    private static int resolveRootClipsLayoutId(Context context) {
        if (cachedRootClipsLayoutId == -1) {
            cachedRootClipsLayoutId = resolveId(context, ROOT_CLIPS_LAYOUT_ID_NAME);
        }
        return cachedRootClipsLayoutId;
    }

    // -------------------------------------------------------------------------
    // Custom drawables / views
    // -------------------------------------------------------------------------

    static final class UndoCountdownButton extends View {
        private final float density;
        private final boolean dark;
        private float progress = 1f;

        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcBounds = new RectF();
        private final Path arrowPath = new Path();

        UndoCountdownButton(Context context, boolean dark) {
            super(context);
            this.density = context.getResources().getDisplayMetrics().density;
            this.dark = dark;
            setClickable(true);
            setFocusable(true);

            bgPaint.setStyle(Paint.Style.FILL);
            bgPaint.setColor(dark ? 0x33FFFFFF : 0x1F000000);

            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(2.2f * density);
            trackPaint.setColor(dark ? 0x38FFFFFF : 0x26000000);

            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeWidth(2.4f * density);
            arcPaint.setStrokeCap(Paint.Cap.ROUND);
            arcPaint.setColor(dark ? 0xFFFFFFFF : 0xFF111114);

            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeWidth(1.9f * density);
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
            iconPaint.setStrokeJoin(Paint.Join.ROUND);
            iconPaint.setColor(dark ? 0xFFFFFFFF : 0xFF111114);
        }

        void setProgress(float progress) {
            this.progress = Math.max(0f, Math.min(1f, progress));
            invalidate();
        }

        float getProgress() {
            return progress;
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float radius = Math.min(w, h) * 0.5f - 2.2f * density;

            canvas.drawCircle(cx, cy, radius, bgPaint);
            arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius);
            canvas.drawCircle(cx, cy, radius, trackPaint);
            if (progress > 0f) {
                canvas.drawArc(arcBounds, -90f, -360f * progress, false, arcPaint);
            }

            // Crisp undo arc arrow
            float r = radius * 0.48f;
            arrowPath.reset();
            arrowPath.addArc(cx - r, cy - r + 0.5f * density, cx + r, cy + r + 0.5f * density, -165f, 225f);
            canvas.drawPath(arrowPath, iconPaint);

            // Arrowhead on the top-left tip
            float tipX = cx - r * 0.96f;
            float tipY = cy - r * 0.14f + 0.5f * density;
            canvas.drawLine(tipX, tipY, tipX - 0.2f * density, tipY - 4.0f * density, iconPaint);
            canvas.drawLine(tipX, tipY, tipX + 3.9f * density, tipY + 0.4f * density, iconPaint);
        }
    }

    static final class LiquidGlassCardDrawable extends Drawable {
        private final float density;
        private final boolean dark;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint innerBevelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF cardRect = new RectF();
        private final RectF innerRect = new RectF();
        private int lastW = -1;
        private int lastH = -1;

        LiquidGlassCardDrawable(Context context, boolean dark) {
            this.density = context.getResources().getDisplayMetrics().density;
            this.dark = dark;
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(dark ? 0xCC1C1D22 : 0xD9F8F9FC);

            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(Math.max(1f, 1.25f * density));

            innerBevelPaint.setStyle(Paint.Style.STROKE);
            innerBevelPaint.setStrokeWidth(Math.max(1f, 0.75f * density));
            innerBevelPaint.setColor(dark ? 0x1FFFFFFF : 0x4DFFFFFF);
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            float w = getBounds().width();
            float h = getBounds().height();
            if (w <= 0 || h <= 0) return;
            float r = 28f * density;
            float inset = 1f * density;
            cardRect.set(inset, inset, w - inset, h - inset);
            innerRect.set(inset + 1.4f * density, inset + 1.4f * density,
                    w - inset - 1.4f * density, h - inset - 1.4f * density);

            if (lastW != (int) w || lastH != (int) h) {
                lastW = (int) w;
                lastH = (int) h;
                sheenPaint.setShader(new LinearGradient(
                        0f, 0f, 0f, h,
                        dark ? new int[]{0x38FFFFFF, 0x0AFFFFFF, 0x14000000}
                                : new int[]{0x80FFFFFF, 0x1AFFFFFF, 0x0D000000},
                        new float[]{0f, 0.45f, 1f},
                        Shader.TileMode.CLAMP
                ));
                rimPaint.setShader(new LinearGradient(
                        0f, 0f, w, h,
                        dark ? new int[]{0x7AFFFFFF, 0x26FFFFFF, 0x52FFFFFF}
                                : new int[]{0xCCFFFFFF, 0x33000000, 0x99FFFFFF},
                        new float[]{0f, 0.5f, 1f},
                        Shader.TileMode.CLAMP
                ));
            }

            canvas.drawRoundRect(cardRect, r, r, fillPaint);
            canvas.drawRoundRect(cardRect, r, r, sheenPaint);
            canvas.drawRoundRect(innerRect, r - 1.4f * density, r - 1.4f * density, innerBevelPaint);
            canvas.drawRoundRect(cardRect, r, r, rimPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
            sheenPaint.setAlpha(alpha);
            rimPaint.setAlpha(alpha);
            innerBevelPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(@Nullable android.graphics.ColorFilter colorFilter) {
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private static final class Api31WindowBlurBridge {
        static void applyBlurBehind(Window window, int radiusPx) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.setBlurBehindRadius(radiusPx);
            window.setAttributes(attrs);
        }
    }

    // -------------------------------------------------------------------------
    // Test helpers
    // -------------------------------------------------------------------------

    static void setTestBridge(@Nullable TestBridge bridge) {
        testBridge = bridge;
    }

    static void setResourceIdsForTest(int actionBarRightId, int clipsTabId, int rootClipsLayoutId) {
        cachedActionBarRightId = actionBarRightId;
        cachedClipsTabId = clipsTabId;
        cachedRootClipsLayoutId = rootClipsLayoutId;
    }

    static boolean hasPendingHomeRefreshForTest() {
        return pendingHomeRefresh != null;
    }

    @Nullable
    static View getUndoButtonForTest() {
        return pendingHomeRefresh != null ? pendingHomeRefresh.buttonRef.get() : null;
    }

    @Nullable
    static Dialog getActiveReelsDialogForTest() {
        return activeReelsDialogRef != null ? activeReelsDialogRef.get() : null;
    }

    static void resetForTest() {
        cancelPendingHomeRefresh(false);
        Dialog d = getActiveReelsDialogForTest();
        if (d != null && d.isShowing()) {
            d.dismiss();
        }
        activeReelsDialogRef = null;
        clearTabTouchState();
        dispatchingSynthetic = false;
        bypassingReelsTabGuard = false;
        testBridge = null;
        cachedActionBarRightId = -1;
        cachedClipsTabId = -1;
        cachedRootClipsLayoutId = -1;
    }
}
