/*
 * Copyright (C) 2026 Jellyfinsta / piko <https://github.com/Sayan201/jellyfinsta-morphe>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.jellyfinsta.extension.instagram.patches.refresh;

import static app.jellyfinsta.extension.instagram.utils.IgStr.str;

import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.animation.AccelerateInterpolator;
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

import app.jellyfinsta.extension.instagram.patches.navigation.LiquidGlassDock;
import app.jellyfinsta.extension.instagram.utils.Pref;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.ResourceType;
import app.morphe.extension.shared.ResourceUtils;
import app.morphe.extension.shared.Utils;

/**
 * Guards accidental pull-to-refresh gestures and tab re-taps on Home and Reels:
 * - Home (off by default): pops a Liquid Glass countdown Undo droplet directly above the
 *   bottom-right of the dock (matching the dock's exact AGSL refraction shader, frost, and rim).
 *   Tapping cancels; otherwise the refresh or Home tab re-tap runs when the user's timer expires.
 * - Reels (on by default): pops a Liquid Glass confirmation flyout menu directly above the
 *   bottom dock with a liquid droplet emergence animation and ZERO blur outside the popup/dock.
 */
@SuppressWarnings("unused")
public final class RefreshPullGuard {
    static final String HOME_SOURCE_ID = "main_feed_fragment_pull_to_refresh";

    private static final String FEED_TAB_ID_NAME = "feed_tab";
    private static final String CLIPS_TAB_ID_NAME = "clips_tab";
    private static final String ROOT_CLIPS_LAYOUT_ID_NAME = "root_clips_layout";
    private static final String CLIPS_SWIPE_REFRESH_CLASS = "ClipsSwipeRefreshLayout";
    private static final String UNDO_BUTTON_TAG = "jellyfinsta_home_refresh_undo_button";
    private static final String REELS_OVERLAY_TAG = "jellyfinsta_reels_refresh_overlay";

    @Nullable
    private static volatile Handler cachedMainHandler;
    @Nullable
    private static volatile Looper cachedMainLooper;

    private static Handler mainHandler() {
        Looper looper = Looper.getMainLooper();
        Handler h = cachedMainHandler;
        if (h == null || cachedMainLooper != looper) {
            h = new Handler(looper);
            cachedMainHandler = h;
            cachedMainLooper = looper;
        }
        return h;
    }

    private static int cachedFeedTabId = -1;
    private static int cachedClipsTabId = -1;
    private static int cachedRootClipsLayoutId = -1;

    @Nullable
    private static PendingHomeRefresh pendingHomeRefresh;
    @Nullable
    private static WeakReference<ViewGroup> activeReelsOverlayRef;
    @Nullable
    private static WeakReference<View> activeReelsCardRef;
    private static boolean dismissingReelsOverlay;

    // Tab re-tap tracking state (single main-thread touch stream)
    private static boolean tabDownWasSelectedReels;
    private static boolean tabDownWasSelectedHome;
    private static boolean tabTouchMoved;
    private static float tabDownRawX;
    private static float tabDownRawY;
    private static WeakReference<View> tabDownViewRef;
    private static boolean dispatchingSynthetic;
    private static boolean bypassingTabGuard;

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
        final WeakReference<View> targetViewRef;
        final WeakReference<ViewGroup> hostRef;
        final WeakReference<UndoDropletButton> buttonRef;
        final Runnable fireRunnable;
        final @Nullable ValueAnimator countdownAnimator;
        final @Nullable ViewTreeObserver.OnPreDrawListener preDrawListener;
        final float dropTravelPx;
        boolean dismissing;

        PendingHomeRefresh(
                View targetView,
                @Nullable ViewGroup host,
                @Nullable UndoDropletButton button,
                Runnable fireRunnable,
                @Nullable ValueAnimator countdownAnimator,
                @Nullable ViewTreeObserver.OnPreDrawListener preDrawListener,
                float dropTravelPx
        ) {
            this.targetViewRef = new WeakReference<>(targetView);
            this.hostRef = new WeakReference<>(host);
            this.buttonRef = new WeakReference<>(button);
            this.fireRunnable = fireRunnable;
            this.countdownAnimator = countdownAnimator;
            this.preDrawListener = preDrawListener;
            this.dropTravelPx = dropTravelPx;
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
                showReelsConfirmOverlay(activity, () -> {
                    setRefreshingSafe(refreshView, true);
                    invokeRefreshableListener(listener);
                });
                return true;
            }

            if (isHomeRefresh(sourceId)) {
                if (!Pref.homeRefreshUndo()) return false;
                stopSpinnerAsync(refreshView);
                final WeakReference<View> viewRef = new WeakReference<>(refreshView);
                final WeakReference<Object> listenerRef = new WeakReference<>(listener);
                scheduleHomeUndo(refreshView, () -> {
                    View savedView = viewRef.get();
                    Object savedListener = listenerRef.get();
                    if (savedView != null && savedListener != null && savedView.isAttachedToWindow()) {
                        setRefreshingSafe(savedView, true);
                        invokeRefreshableListener(savedListener);
                    }
                });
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
            showReelsConfirmOverlay(activity, () -> {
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
     * Intercepts re-taps on already-selected Reels or Home tabs when their respective guard is on.
     */
    public static boolean onTabChildTouch(@Nullable View view, @Nullable MotionEvent event) {
        try {
            if (view == null || event == null) return false;
            if (dispatchingSynthetic || bypassingTabGuard) return false;
            if (!Pref.refreshPullGuard()) return false;

            int action = event.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN: {
                    tabTouchMoved = false;
                    tabDownRawX = event.getRawX();
                    tabDownRawY = event.getRawY();
                    boolean selected = view.isSelected();
                    tabDownWasSelectedReels = selected && Pref.reelsRefreshConfirm() && isReelsTabView(view);
                    tabDownWasSelectedHome = !tabDownWasSelectedReels
                            && selected
                            && Pref.homeRefreshUndo()
                            && isHomeTabView(view);
                    tabDownViewRef = (tabDownWasSelectedReels || tabDownWasSelectedHome)
                            ? new WeakReference<>(view)
                            : null;
                    return false;
                }
                case MotionEvent.ACTION_MOVE: {
                    if ((tabDownWasSelectedReels || tabDownWasSelectedHome) && !tabTouchMoved) {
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
                    boolean isReelsMatch = tabDownWasSelectedReels
                            && !tabTouchMoved
                            && tabDownViewRef != null
                            && tabDownViewRef.get() == view
                            && isPointInsideView(view, event.getX(), event.getY())
                            && view.isSelected()
                            && isReelsTabView(view);
                    boolean isHomeMatch = tabDownWasSelectedHome
                            && !tabTouchMoved
                            && tabDownViewRef != null
                            && tabDownViewRef.get() == view
                            && isPointInsideView(view, event.getX(), event.getY())
                            && view.isSelected()
                            && isHomeTabView(view);
                    clearTabTouchState();

                    if (!isReelsMatch && !isHomeMatch) return false;

                    Activity activity = unwrapActivity(view.getContext());
                    if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                        return false;
                    }

                    sendSyntheticCancel(view, event);
                    final WeakReference<View> viewRef = new WeakReference<>(view);
                    if (isReelsMatch) {
                        showReelsConfirmOverlay(activity, () -> {
                            View target = viewRef.get();
                            if (target != null && target.isAttachedToWindow()) {
                                replayTabTap(target);
                            }
                        });
                    } else {
                        scheduleHomeUndo(view, () -> {
                            View target = viewRef.get();
                            if (target != null && target.isAttachedToWindow()) {
                                replayTabTap(target);
                            }
                        });
                    }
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
    // Home Liquid Glass droplet Undo button (bottom-right above dock)
    // -------------------------------------------------------------------------

    static void scheduleHomeUndo(View triggerView, Runnable onFire) {
        cancelPendingHomeRefresh(false);

        long timeoutMs = getUndoTimeoutMs();
        Activity activity = unwrapActivity(triggerView.getContext());
        ViewGroup host = findOverlayHost(activity, triggerView);
        Context context = host != null ? host.getContext() : triggerView.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        boolean dark = isNightMode(context);

        UndoDropletButton undoButton = null;
        ValueAnimator countdownAnimator = null;
        ViewTreeObserver.OnPreDrawListener preDrawListener = null;
        int sizePx = Math.round(52f * density);
        int gapPx = Math.round(12f * density);
        float dropTravelPx = gapPx + sizePx * 0.62f;

        if (host != null) {
            View stale = host.findViewWithTag(UNDO_BUTTON_TAG);
            if (stale != null) {
                host.removeView(stale);
            }

            undoButton = new UndoDropletButton(activity, context, dark);
            undoButton.setTag(UNDO_BUTTON_TAG);
            undoButton.setContentDescription(safeStr("jellyfinsta_refresh_undo_desc", "Undo pending refresh"));
            undoButton.setElevation(Math.round(8f * density));

            FrameLayout.LayoutParams lp = createUndoButtonLayoutParams(activity, host, sizePx, gapPx, density);
            undoButton.setLayoutParams(lp);
            undoButton.setPivotX(sizePx * 0.5f);
            undoButton.setPivotY(sizePx * 0.5f);

            // Start tucked down inside the dock top edge so it emerges like a liquid droplet
            undoButton.setAlpha(0f);
            undoButton.setTranslationY(dropTravelPx);
            undoButton.setScaleX(0.38f);
            undoButton.setScaleY(0.62f);

            host.addView(undoButton);
            animateDropletPopIn(undoButton, dropTravelPx, 340L, 1.55f);

            final UndoDropletButton finalButton = undoButton;
            countdownAnimator = ValueAnimator.ofFloat(1f, 0f);
            countdownAnimator.setDuration(timeoutMs);
            countdownAnimator.setInterpolator(null); // linear countdown ring
            countdownAnimator.addUpdateListener(anim -> finalButton.setProgress((float) anim.getAnimatedValue()));
            countdownAnimator.start();

            preDrawListener = () -> {
                if (finalButton.isAttachedToWindow()) {
                    finalButton.invalidate();
                }
                return true;
            };
            host.getViewTreeObserver().addOnPreDrawListener(preDrawListener);

            undoButton.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                cancelPendingHomeRefresh(true);
            });
            final UndoDropletButton btnRef = undoButton;
            undoButton.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(@NonNull View v) {
                }

                @Override
                public void onViewDetachedFromWindow(@NonNull View v) {
                    PendingHomeRefresh current = pendingHomeRefresh;
                    if (current != null && !current.dismissing && current.buttonRef.get() == btnRef) {
                        cancelPendingHomeRefresh(false);
                    }
                }
            });
        }

        final Runnable fireRunnable = () -> {
            PendingHomeRefresh current = pendingHomeRefresh;
            if (current == null || current.targetViewRef.get() != triggerView) {
                return;
            }
            pendingHomeRefresh = null;
            dismissUndoUi(current, true);
            onFire.run();
        };

        pendingHomeRefresh = new PendingHomeRefresh(
                triggerView,
                host,
                undoButton,
                fireRunnable,
                countdownAnimator,
                preDrawListener,
                dropTravelPx
        );
        mainHandler().postDelayed(fireRunnable, timeoutMs);
    }

    public static void cancelPendingHomeRefresh(boolean showToast) {
        PendingHomeRefresh current = pendingHomeRefresh;
        if (current == null) return;
        pendingHomeRefresh = null;
        mainHandler().removeCallbacks(current.fireRunnable);
        dismissUndoUi(current, true);
        if (showToast) {
            try {
                Utils.showToastShort(safeStr("jellyfinsta_refresh_cancelled", "Refresh cancelled"));
            } catch (Throwable ignored) {
            }
        }
    }

    private static void dismissUndoUi(PendingHomeRefresh pending, boolean animate) {
        pending.dismissing = true;
        if (pending.countdownAnimator != null) {
            pending.countdownAnimator.cancel();
        }
        ViewGroup host = pending.hostRef.get();
        if (host != null && pending.preDrawListener != null) {
            try {
                host.getViewTreeObserver().removeOnPreDrawListener(pending.preDrawListener);
            } catch (Throwable ignored) {
            }
        }
        UndoDropletButton button = pending.buttonRef.get();
        if (button != null && host != null && button.getParent() == host) {
            button.animate().cancel();
            if (animate) {
                animateDropletAbsorbOut(button, pending.dropTravelPx, 190L, () -> {
                    if (button.getParent() == host) {
                        host.removeView(button);
                    }
                });
            } else {
                host.removeView(button);
            }
        }
    }

    private static FrameLayout.LayoutParams createUndoButtonLayoutParams(
            @Nullable Activity activity,
            ViewGroup host,
            int sizePx,
            int gapPx,
            float density
    ) {
        int dockTopFromBottom = LiquidGlassDock.getDockTopFromBottomPx(activity);
        int endMargin = Math.round(16f * density);
        Rect dockBounds = new Rect();
        if (activity != null && host.getWidth() > 0 && LiquidGlassDock.getDockBoundsInWindow(activity, dockBounds)) {
            int[] hostLoc = new int[2];
            host.getLocationInWindow(hostLoc);
            int hostRight = hostLoc[0] + host.getWidth();
            int dockRightInset = Math.max(0, hostRight - dockBounds.right);
            endMargin = dockRightInset + Math.round(6f * density);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                sizePx,
                sizePx,
                Gravity.BOTTOM | Gravity.END
        );
        lp.bottomMargin = dockTopFromBottom + gapPx;
        lp.rightMargin = endMargin;
        lp.setMarginEnd(endMargin);
        return lp;
    }

    // -------------------------------------------------------------------------
    // Reels Liquid Glass droplet flyout menu (above dock, ZERO outside blur)
    // -------------------------------------------------------------------------

    static void showReelsConfirmOverlay(Activity activity, Runnable onConfirm) {
        ViewGroup existing = activeReelsOverlayRef != null ? activeReelsOverlayRef.get() : null;
        if (existing != null && existing.isAttachedToWindow()) {
            return;
        }
        ViewGroup host = findOverlayHost(activity, null);
        if (host == null) return;

        View stale = host.findViewWithTag(REELS_OVERLAY_TAG);
        if (stale != null) {
            host.removeView(stale);
        }

        boolean dark = isNightMode(activity);
        float density = activity.getResources().getDisplayMetrics().density;
        int gapPx = Math.round(12f * density);
        int dockTopFromBottom = LiquidGlassDock.getDockTopFromBottomPx(activity);

        // Full-bounds transparent overlay (NO dim blur, NO WindowManager blur-behind!)
        FrameLayout overlay = new FrameLayout(activity);
        overlay.setTag(REELS_OVERLAY_TAG);
        overlay.setBackgroundColor(Color.TRANSPARENT);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setFocusableInTouchMode(true);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        int hPad = dp(activity, 20);
        int vPad = dp(activity, 18);
        card.setPadding(hPad, vPad, hPad, dp(activity, 16));
        card.setElevation(Math.round(10f * density));
        LiquidGlassSurfaceDrawable cardGlass = new LiquidGlassSurfaceDrawable(
                activity,
                card,
                overlay,
                dark,
                dp(activity, 28)
        );
        card.setBackground(cardGlass);
        card.setClickable(true);

        int primaryText = dark ? Color.WHITE : 0xFF111114;
        int secondaryText = dark ? 0xCCFFFFFF : 0xB3111114;

        TextView titleView = new TextView(activity);
        titleView.setText(safeStr("jellyfinsta_reels_refresh_title", "Refresh Reels?"));
        titleView.setTextColor(primaryText);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        titleView.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        titleView.setGravity(Gravity.CENTER);
        card.addView(titleView);

        TextView messageView = new TextView(activity);
        messageView.setText(safeStr(
                "jellyfinsta_reels_refresh_message",
                "Reload your Reels feed and lose your current position?"
        ));
        messageView.setTextColor(secondaryText);
        messageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        messageView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        msgLp.topMargin = dp(activity, 6);
        card.addView(messageView, msgLp);

        LinearLayout buttonsRow = new LinearLayout(activity);
        buttonsRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonsRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        rowLp.topMargin = dp(activity, 16);

        TextView cancelBtn = createGlassPillButton(
                activity,
                safeStr("jellyfinsta_cancel", "Cancel"),
                dark ? 0x22FFFFFF : 0x160F172A,
                dark ? 0x38FFFFFF : 0x240F172A,
                primaryText
        );
        TextView refreshBtn = createGlassPillButton(
                activity,
                safeStr("jellyfinsta_reels_refresh_action", "Refresh"),
                dark ? 0xE6FFFFFF : 0xE6111114,
                dark ? 0xFFFFFFFF : 0xFF111114,
                dark ? 0xFF111114 : Color.WHITE
        );

        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, dp(activity, 42), 1f);
        cancelLp.setMarginEnd(dp(activity, 6));
        LinearLayout.LayoutParams refreshLp = new LinearLayout.LayoutParams(0, dp(activity, 42), 1f);
        refreshLp.setMarginStart(dp(activity, 6));

        buttonsRow.addView(cancelBtn, cancelLp);
        buttonsRow.addView(refreshBtn, refreshLp);
        card.addView(buttonsRow, rowLp);

        int widthPx = Math.min(dp(activity, 296),
                Math.round(activity.getResources().getDisplayMetrics().widthPixels * 0.82f));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                widthPx,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        cardLp.bottomMargin = dockTopFromBottom + gapPx;
        overlay.addView(card, cardLp);

        // Live backdrop invalidation while video plays behind the glass card
        final ViewTreeObserver.OnPreDrawListener preDrawListener = () -> {
            if (card.isAttachedToWindow()) {
                card.invalidate();
            }
            return true;
        };
        host.getViewTreeObserver().addOnPreDrawListener(preDrawListener);

        final Runnable cleanupAndDismiss = () -> dismissReelsOverlay(host, overlay, card, preDrawListener);

        overlay.setOnClickListener(v -> cleanupAndDismiss.run());
        cancelBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            cleanupAndDismiss.run();
        });
        refreshBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dismissReelsOverlay(host, overlay, card, preDrawListener);
            onConfirm.run();
        });
        overlay.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                cleanupAndDismiss.run();
                return true;
            }
            return false;
        });

        float approxTravelPx = gapPx + dp(activity, 86);
        card.setAlpha(0f);
        card.setTranslationY(approxTravelPx);
        card.setScaleX(0.32f);
        card.setScaleY(0.46f);
        card.setPivotX(widthPx * 0.5f);

        dismissingReelsOverlay = false;
        activeReelsOverlayRef = new WeakReference<>(overlay);
        activeReelsCardRef = new WeakReference<>(card);

        host.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        overlay.requestFocus();

        card.post(() -> {
            int h = card.getHeight();
            if (h > 0) {
                card.setPivotY(h);
            }
        });
        animateDropletPopIn(card, approxTravelPx, 330L, 1.32f);
    }

    private static void dismissReelsOverlay(
            ViewGroup host,
            ViewGroup overlay,
            View card,
            ViewTreeObserver.OnPreDrawListener preDrawListener
    ) {
        if (dismissingReelsOverlay) return;
        dismissingReelsOverlay = true;
        try {
            host.getViewTreeObserver().removeOnPreDrawListener(preDrawListener);
        } catch (Throwable ignored) {
        }
        float travelPx = Math.max(dp(overlay.getContext(), 76), card.getHeight() * 0.45f);
        card.animate().cancel();
        animateDropletAbsorbOut(card, travelPx, 190L, () -> {
            if (overlay.getParent() == host) {
                host.removeView(overlay);
            }
            if (activeReelsOverlayRef != null && activeReelsOverlayRef.get() == overlay) {
                activeReelsOverlayRef = null;
                activeReelsCardRef = null;
            }
            dismissingReelsOverlay = false;
        });
    }

    // -------------------------------------------------------------------------
    // Droplet bounce animations (matching Instagram's pull-to-refresh rhythm)
    // -------------------------------------------------------------------------

    private static void animateDropletPopIn(View target, float startTranslationY, long durationMs, float tension) {
        target.setTranslationY(startTranslationY);
        AnimatorSet set = new AnimatorSet();

        ObjectAnimator moveY = ObjectAnimator.ofFloat(target, View.TRANSLATION_Y, startTranslationY, 0f);
        moveY.setDuration(durationMs);
        moveY.setInterpolator(new OvershootInterpolator(tension));

        ObjectAnimator scaleX = ObjectAnimator.ofFloat(target, View.SCALE_X, target.getScaleX(), 0.90f, 1.04f, 1f);
        scaleX.setDuration(durationMs + 70L);
        scaleX.setInterpolator(new DecelerateInterpolator(1.25f));

        ObjectAnimator scaleY = ObjectAnimator.ofFloat(target, View.SCALE_Y, target.getScaleY(), 1.13f, 0.96f, 1f);
        scaleY.setDuration(durationMs + 70L);
        scaleY.setInterpolator(new DecelerateInterpolator(1.25f));

        ObjectAnimator alpha = ObjectAnimator.ofFloat(target, View.ALPHA, 0f, 1f);
        alpha.setDuration(130L);

        set.playTogether(moveY, scaleX, scaleY, alpha);
        set.start();
    }

    private static void animateDropletAbsorbOut(
            View target,
            float endTranslationY,
            long durationMs,
            Runnable onEnd
    ) {
        target.animate()
                .translationY(endTranslationY)
                .scaleX(0.42f)
                .scaleY(0.54f)
                .alpha(0f)
                .setDuration(durationMs)
                .setInterpolator(new AccelerateInterpolator(1.35f))
                .withEndAction(onEnd)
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
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        btn.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        btn.setGravity(Gravity.CENTER);
        btn.setClickable(true);
        btn.setFocusable(true);

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(context, 21));
        bg.setColor(fillColor);
        bg.setStroke(Math.max(1, dp(context, 1)), strokeColor);
        btn.setBackground(bg);
        return btn;
    }

    // -------------------------------------------------------------------------
    // Helpers: identification, spinner control, synthetic touch replay
    // -------------------------------------------------------------------------

    static long getUndoTimeoutMs() {
        return Pref.refreshUndoTimeoutSeconds() * 1000L;
    }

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
        if (view.getClass().getName().contains(CLIPS_SWIPE_REFRESH_CLASS)) {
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
        return cd != null && cd.toString().toLowerCase().contains("reel");
    }

    static boolean isHomeTabView(View view) {
        int feedTabId = resolveFeedTabId(view.getContext());
        if (feedTabId != 0 && view.getId() == feedTabId) {
            return true;
        }
        CharSequence cd = view.getContentDescription();
        return cd != null && cd.toString().toLowerCase().contains("home");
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

    private static void replayTabTap(View view) {
        bypassingTabGuard = true;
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
            bypassingTabGuard = false;
        }
    }

    private static void clearTabTouchState() {
        tabDownWasSelectedReels = false;
        tabDownWasSelectedHome = false;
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
    private static ViewGroup findOverlayHost(@Nullable Activity activity, @Nullable View fallbackView) {
        if (activity != null) {
            View content = activity.findViewById(android.R.id.content);
            if (content instanceof ViewGroup) {
                return (ViewGroup) content;
            }
        }
        if (fallbackView != null) {
            View root = fallbackView.getRootView();
            if (root != null) {
                View content = root.findViewById(android.R.id.content);
                if (content instanceof ViewGroup) return (ViewGroup) content;
                if (root instanceof ViewGroup) return (ViewGroup) root;
            }
        }
        return null;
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

    private static int resolveFeedTabId(Context context) {
        if (cachedFeedTabId == -1) {
            cachedFeedTabId = resolveId(context, FEED_TAB_ID_NAME);
        }
        return cachedFeedTabId;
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
    // Liquid Glass rendering (matches LiquidGlassDock AGSL shader, frost & rim)
    // -------------------------------------------------------------------------

    static final class UndoDropletButton extends View {
        private final float density;
        private final boolean dark;
        private final LiquidGlassSurfaceDrawable glassDrawable;
        private float progress = 1f;

        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcBounds = new RectF();
        private final Path arrowPath = new Path();

        UndoDropletButton(@Nullable Activity activity, Context context, boolean dark) {
            super(context);
            this.density = context.getResources().getDisplayMetrics().density;
            this.dark = dark;
            this.glassDrawable = new LiquidGlassSurfaceDrawable(activity, this, this, dark, -1f);
            setClickable(true);
            setFocusable(true);
            setBackground(glassDrawable);

            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(2.4f * density);
            trackPaint.setColor(dark ? 0x33FFFFFF : 0x240F172A);

            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeWidth(2.6f * density);
            arcPaint.setStrokeCap(Paint.Cap.ROUND);
            arcPaint.setColor(dark ? 0xFFFFFFFF : 0xFF111114);

            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeWidth(2.1f * density);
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
            float ringRadius = Math.min(w, h) * 0.5f - 4.2f * density;

            arcBounds.set(cx - ringRadius, cy - ringRadius, cx + ringRadius, cy + ringRadius);
            canvas.drawCircle(cx, cy, ringRadius, trackPaint);
            if (progress > 0f) {
                canvas.drawArc(arcBounds, -90f, -360f * progress, false, arcPaint);
            }

            // Crisp undo arc arrow centered inside the glass droplet
            float r = ringRadius * 0.46f;
            arrowPath.reset();
            arrowPath.addArc(cx - r, cy - r + 0.6f * density, cx + r, cy + r + 0.6f * density, -165f, 225f);
            canvas.drawPath(arrowPath, iconPaint);

            float tipX = cx - r * 0.96f;
            float tipY = cy - r * 0.14f + 0.6f * density;
            canvas.drawLine(tipX, tipY, tipX - 0.3f * density, tipY - 4.3f * density, iconPaint);
            canvas.drawLine(tipX, tipY, tipX + 4.3f * density, tipY + 0.5f * density, iconPaint);
        }
    }

    static final class LiquidGlassSurfaceDrawable extends Drawable {
        @Nullable
        private final WeakReference<Activity> activityRef;
        private final WeakReference<View> targetViewRef;
        private final WeakReference<View> skipViewRef;
        private final float density;
        private final boolean dark;
        private final float fixedRadiusPx;

        private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bodyFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF surfaceRect = new RectF();
        private final Path surfacePath = new Path();

        private int lastRimW = -1;
        private int lastRimH = -1;
        private float lastRimVal = -1f;

        @Nullable
        private final Object renderBridge;

        LiquidGlassSurfaceDrawable(
                @Nullable Activity activity,
                View targetView,
                View skipView,
                boolean dark,
                float fixedRadiusPx
        ) {
            this.activityRef = new WeakReference<>(activity);
            this.targetViewRef = new WeakReference<>(targetView);
            this.skipViewRef = new WeakReference<>(skipView);
            this.density = targetView.getResources().getDisplayMetrics().density;
            this.dark = dark;
            this.fixedRadiusPx = fixedRadiusPx;

            this.shadowPaint.setColor(Color.TRANSPARENT);
            this.rimStrokePaint.setStyle(Paint.Style.STROKE);
            this.rimStrokePaint.setStrokeWidth(1f * density);
            this.renderBridge = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? new Api29SurfaceGlassBridge(density)
                    : null;
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;

            float radius = fixedRadiusPx > 0f
                    ? Math.min(fixedRadiusPx, bounds.height() * 0.5f)
                    : bounds.height() * 0.5f;
            float frost = Pref.liquidGlassDockFrostPercent() / 100f;
            float rim = Pref.liquidGlassDockRimPercent() / 100f;

            surfaceRect.set(bounds);
            surfacePath.reset();
            surfacePath.addRoundRect(surfaceRect, radius, radius, Path.Direction.CW);

            // 1. Soft ambient shadow matching LiquidGlassDock
            shadowPaint.setShadowLayer(
                    10f * density,
                    0f,
                    3f * density,
                    dark ? 0x55000000 : 0x22000000
            );
            canvas.drawRoundRect(surfaceRect, radius, radius, shadowPaint);

            // 2. Live refracted / blurred glass strictly INSIDE this surface (0 blur outside!)
            boolean drewHardwareGlass = false;
            View targetView = targetViewRef.get();
            if (targetView != null
                    && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    && canvas.isHardwareAccelerated()
                    && renderBridge instanceof Api29SurfaceGlassBridge) {
                Api29SurfaceGlassBridge bridge = (Api29SurfaceGlassBridge) renderBridge;
                drewHardwareGlass = bridge.drawGlass(
                        canvas,
                        activityRef.get(),
                        targetView,
                        skipViewRef.get(),
                        bounds,
                        radius,
                        frost,
                        rim,
                        dark
                );
            }

            int clipSave = canvas.save();
            canvas.clipPath(surfacePath);
            if (!drewHardwareGlass) {
                bodyFillPaint.setShader(null);
                int alpha = Math.round((0.58f + 0.30f * frost) * 215f);
                bodyFillPaint.setColor(dark
                        ? Color.argb(alpha, 18, 21, 26)
                        : Color.argb(alpha, 244, 247, 251));
                canvas.drawRect(surfaceRect, bodyFillPaint);
            } else {
                bodyFillPaint.setShader(null);
                bodyFillPaint.setColor(LiquidGlassDock.computeDockWashColor(dark, frost));
                canvas.drawRect(surfaceRect, bodyFillPaint);
            }
            canvas.restoreToCount(clipSave);

            // 3. Matching specular outer rim (matches user's dock rim brightness slider)
            if (rim > 0.005f) {
                ensureRimShader(bounds, rim);
                canvas.drawRoundRect(surfaceRect, radius, radius, rimStrokePaint);
            }
        }

        private void ensureRimShader(Rect bounds, float rim) {
            int w = bounds.width();
            int h = bounds.height();
            if (w == lastRimW && h == lastRimH && Math.abs(rim - lastRimVal) < 0.001f) {
                return;
            }
            lastRimW = w;
            lastRimH = h;
            lastRimVal = rim;

            int topRim = Color.argb(Math.round(rim * 255f), 255, 255, 255);
            int midRim = Color.argb(Math.round(rim * 0.28f * 255f), 255, 255, 255);
            int botRim = Color.argb(Math.round(rim * 0.62f * 255f), 255, 255, 255);
            rimStrokePaint.setShader(new LinearGradient(
                    0f, bounds.top, 0f, bounds.bottom,
                    new int[]{topRim, midRim, botRim},
                    new float[]{0f, 0.48f, 1f},
                    Shader.TileMode.CLAMP
            ));
        }

        @Override
        public void setAlpha(int alpha) {
            bodyFillPaint.setAlpha(alpha);
            rimStrokePaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            bodyFillPaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private static final class Api29SurfaceGlassBridge {
        private final float density;
        private final RenderNode backdropNode = new RenderNode("JellyGlassSurfaceBackdrop");
        private final RenderNode glassNode = new RenderNode("JellyGlassSurfaceOut");
        private final int[] targetLoc = new int[2];
        private final int[] rootLoc = new int[2];
        private final Matrix matrixCache = new Matrix();

        @Nullable
        private final Object shaderBridge = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? new Api33SurfaceShaderBridge()
                : null;

        Api29SurfaceGlassBridge(float density) {
            this.density = density;
        }

        boolean drawGlass(
                Canvas canvas,
                @Nullable Activity activity,
                View targetView,
                @Nullable View skipView,
                Rect bounds,
                float radiusPx,
                float frost,
                float rim,
                boolean darkMode
        ) {
            int w = bounds.width();
            int h = bounds.height();
            if (w <= 1 || h <= 1) return false;

            ViewGroup contentRoot = findOverlayHost(activity, targetView);
            if (contentRoot == null) return false;

            int pad = Math.round(18f * density);
            int capW = w + pad * 2;
            int capH = h + pad * 2;

            targetView.getLocationInWindow(targetLoc);
            contentRoot.getLocationInWindow(rootLoc);
            int capWinX = targetLoc[0] + bounds.left - pad;
            int capWinY = targetLoc[1] + bounds.top - pad;
            int baseDx = rootLoc[0] - capWinX;
            int baseDy = rootLoc[1] - capWinY;

            backdropNode.setPosition(0, 0, capW, capH);
            Canvas rc = backdropNode.beginRecording(capW, capH);
            try {
                if (contentRoot.getBackground() != null) {
                    rc.save();
                    rc.translate(baseDx, baseDy);
                    contentRoot.getBackground().draw(rc);
                    rc.restore();
                }

                int gradientId = LiquidGlassDock.getGradientViewId();
                int shadowId = LiquidGlassDock.getShadowViewId();
                int childCount = contentRoot.getChildCount();
                for (int i = 0; i < childCount; i++) {
                    View child = contentRoot.getChildAt(i);
                    if (child == null || child == skipView || child == targetView) continue;
                    if (child.getVisibility() != View.VISIBLE || child.getAlpha() <= 0.01f) continue;
                    Object tag = child.getTag();
                    if (UNDO_BUTTON_TAG.equals(tag) || REELS_OVERLAY_TAG.equals(tag)) continue;
                    int cid = child.getId();
                    if ((gradientId != 0 && cid == gradientId)
                            || (shadowId != 0 && cid == shadowId)) {
                        continue;
                    }
                    rc.save();
                    rc.translate(
                            baseDx + child.getLeft() - contentRoot.getScrollX(),
                            baseDy + child.getTop() - contentRoot.getScrollY()
                    );
                    Matrix m = child.getMatrix();
                    if (!m.isIdentity()) {
                        matrixCache.set(m);
                        rc.concat(matrixCache);
                    }
                    rc.clipRect(0, 0, child.getWidth(), child.getHeight());
                    child.draw(rc);
                    rc.restore();
                }
            } catch (Throwable ignored) {
                return false;
            } finally {
                backdropNode.endRecording();
            }

            glassNode.setPosition(0, 0, w, h);
            Canvas gc = glassNode.beginRecording(w, h);
            try {
                gc.translate(-pad, -pad);
                gc.drawRenderNode(backdropNode);
            } finally {
                glassNode.endRecording();
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && shaderBridge instanceof Api33SurfaceShaderBridge) {
                RenderEffect effect = ((Api33SurfaceShaderBridge) shaderBridge).createEffect(
                        w, h, radiusPx, frost, rim, darkMode
                );
                if (effect != null) {
                    glassNode.setRenderEffect(effect);
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                float blurPx = 4f + 22f * frost;
                glassNode.setRenderEffect(Api31SurfaceBlurBridge.createBlur(blurPx));
            }

            int save = canvas.save();
            canvas.translate(bounds.left, bounds.top);
            canvas.drawRenderNode(glassNode);
            canvas.restoreToCount(save);
            return true;
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private static final class Api31SurfaceBlurBridge {
        static RenderEffect createBlur(float radiusPx) {
            return RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP);
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private static final class Api33SurfaceShaderBridge {
        @Nullable
        private final RuntimeShader shader = compile();

        @Nullable
        private static RuntimeShader compile() {
            try {
                return new RuntimeShader(LiquidGlassDock.LIQUID_GLASS_REFRACTION_AGSL);
            } catch (Throwable t) {
                Logger.printException(() -> "RefreshPullGuard: failed compiling AGSL shader", t);
                return null;
            }
        }

        @Nullable
        RenderEffect createEffect(
                int width,
                int height,
                float radiusPx,
                float frost,
                float rim,
                boolean darkMode
        ) {
            if (shader == null) return null;
            shader.setFloatUniform("uSize", (float) width, (float) height);
            shader.setFloatUniform("uRadius", radiusPx);
            shader.setFloatUniform("uAccent", 1f, 1f, 1f, 1f);
            shader.setFloatUniform("uExpand", 0f);
            shader.setFloatUniform("uFrost", Math.max(0f, Math.min(1f, frost)));
            shader.setFloatUniform("uRim", Math.max(0f, Math.min(1f, rim)));
            shader.setFloatUniform("uFlat", 0f);
            if (darkMode) {
                shader.setFloatUniform("uInk", 1f, 1f, 1f, 1f);
            } else {
                shader.setFloatUniform("uInk", 0.12f, 0.15f, 0.21f, 1f);
            }
            return RenderEffect.createRuntimeShaderEffect(shader, "contents");
        }
    }

    // -------------------------------------------------------------------------
    // Test helpers
    // -------------------------------------------------------------------------

    static void setTestBridge(@Nullable TestBridge bridge) {
        testBridge = bridge;
    }

    static void setResourceIdsForTest(int feedTabId, int clipsTabId, int rootClipsLayoutId) {
        cachedFeedTabId = feedTabId;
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
    static ViewGroup getActiveReelsOverlayForTest() {
        return activeReelsOverlayRef != null ? activeReelsOverlayRef.get() : null;
    }

    @Nullable
    static View getActiveReelsCardForTest() {
        return activeReelsCardRef != null ? activeReelsCardRef.get() : null;
    }

    static void resetForTest() {
        cancelPendingHomeRefresh(false);
        ViewGroup overlay = getActiveReelsOverlayForTest();
        if (overlay != null && overlay.getParent() instanceof ViewGroup) {
            ((ViewGroup) overlay.getParent()).removeView(overlay);
        }
        activeReelsOverlayRef = null;
        activeReelsCardRef = null;
        dismissingReelsOverlay = false;
        clearTabTouchState();
        dispatchingSynthetic = false;
        bypassingTabGuard = false;
        testBridge = null;
        cachedFeedTabId = -1;
        cachedClipsTabId = -1;
        cachedRootClipsLayoutId = -1;
    }
}
