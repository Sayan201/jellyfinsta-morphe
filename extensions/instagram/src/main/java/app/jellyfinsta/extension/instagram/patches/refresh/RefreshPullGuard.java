/*
 * Copyright (C) 2026 Jellyfinsta / piko <https://github.com/Sayan201/jellyfinsta-morphe>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.jellyfinsta.extension.instagram.patches.refresh;

import static app.jellyfinsta.extension.instagram.utils.IgStr.str;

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
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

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
    private static final int CARD_CORNER_RADIUS_DP = 28;
    private static final int DOCK_POPUP_GAP_DP = 12;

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
    @Nullable
    private static ValueAnimator activeReelsSpringAnimator;
    private static boolean dismissingReelsOverlay;

    // Captured real listeners for reliable Reels refresh trigger from tab re-tap popup
    private static final WeakHashMap<View, Object> SWIPE_LISTENERS = new WeakHashMap<>();
    private static final WeakHashMap<View, Method> SWIPE_ON_REFRESH_METHODS = new WeakHashMap<>();
    private static final WeakHashMap<View, Object> REFRESHABLE_LISTENERS = new WeakHashMap<>();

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

    /**
     * Records a RefreshableNestedScrollingParent listener at setListener(...) so Reels tab
     * re-tap confirmation can trigger a full feed refresh directly.
     */
    public static void recordRefreshableListener(@Nullable View refreshView, @Nullable Object listener) {
        if (refreshView == null) return;
        try {
            if (listener == null) {
                REFRESHABLE_LISTENERS.remove(refreshView);
            } else {
                REFRESHABLE_LISTENERS.put(refreshView, listener);
            }
        } catch (Throwable t) {
            Logger.printException(() -> "RefreshPullGuard: recordRefreshableListener failed", t);
        }
    }

    /**
     * Wraps a SwipeRefreshLayout OnRefreshListener in a lightweight dynamic Proxy so every
     * refresh trigger (onAnimationEnd, subclass overrides, lambdas) is intercepted and the
     * real unwrapped listener is saved for Reels tab re-tap confirmation.
     */
    @Nullable
    public static Object wrapSwipeRefreshListener(
            @Nullable View refreshView,
            @Nullable Object listener,
            @Nullable Class<?> listenerInterface
    ) {
        if (refreshView == null || listener == null) {
            if (refreshView != null) {
                SWIPE_LISTENERS.remove(refreshView);
                SWIPE_ON_REFRESH_METHODS.remove(refreshView);
            }
            return listener;
        }
        try {
            if (isOurSwipeProxy(listener)) {
                return listener;
            }
            SWIPE_LISTENERS.put(refreshView, listener);
            if (listenerInterface == null || !listenerInterface.isInterface()) {
                return listener;
            }
            Method onRefreshMethod = findZeroArgVoidMethod(listenerInterface);
            if (onRefreshMethod != null) {
                SWIPE_ON_REFRESH_METHODS.put(refreshView, onRefreshMethod);
            }
            ClassLoader loader = listenerInterface.getClassLoader();
            if (loader == null) {
                loader = listener.getClass().getClassLoader();
            }
            return Proxy.newProxyInstance(
                    loader,
                    new Class<?>[]{listenerInterface},
                    new SwipeRefreshProxyHandler(refreshView, listener, onRefreshMethod)
            );
        } catch (Throwable t) {
            Logger.printException(() -> "RefreshPullGuard: wrapSwipeRefreshListener failed", t);
            return listener;
        }
    }

    private static final class SwipeRefreshProxyHandler implements InvocationHandler {
        private final WeakReference<View> viewRef;
        private final Object realListener;
        @Nullable
        private final Method onRefreshMethod;

        SwipeRefreshProxyHandler(View view, Object realListener, @Nullable Method onRefreshMethod) {
            this.viewRef = new WeakReference<>(view);
            this.realListener = realListener;
            this.onRefreshMethod = onRefreshMethod;
        }

        @Override
        @Nullable
        public Object invoke(Object proxy, Method method, @Nullable Object[] args) throws Throwable {
            String name = method.getName();
            int argCount = args == null ? 0 : args.length;
            if (argCount == 0 && "hashCode".equals(name)) {
                return realListener.hashCode();
            }
            if (argCount == 0 && "toString".equals(name)) {
                return realListener.toString();
            }
            if (argCount == 1 && "equals".equals(name)) {
                Object other = unwrapSwipeProxy(args[0]);
                return realListener == other || realListener.equals(other);
            }
            if (argCount == 0 && method.getReturnType() == Void.TYPE) {
                View view = viewRef.get();
                if (view != null && interceptSwipeRefreshPull(view, realListener, onRefreshMethod)) {
                    return null;
                }
            }
            return method.invoke(realListener, args);
        }
    }

    private static boolean isOurSwipeProxy(@Nullable Object obj) {
        if (obj == null) return false;
        try {
            return Proxy.isProxyClass(obj.getClass())
                    && Proxy.getInvocationHandler(obj) instanceof SwipeRefreshProxyHandler;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Nullable
    private static Object unwrapSwipeProxy(@Nullable Object obj) {
        if (obj == null) return null;
        try {
            if (Proxy.isProxyClass(obj.getClass())) {
                InvocationHandler h = Proxy.getInvocationHandler(obj);
                if (h instanceof SwipeRefreshProxyHandler) {
                    return ((SwipeRefreshProxyHandler) h).realListener;
                }
            }
        } catch (Throwable ignored) {
        }
        return obj;
    }

    @Nullable
    private static Method findZeroArgVoidMethod(Class<?> iface) {
        for (Method m : iface.getMethods()) {
            if (m.getParameterTypes().length == 0 && m.getReturnType() == Void.TYPE) {
                return m;
            }
        }
        return null;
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
                REFRESHABLE_LISTENERS.put(refreshView, listener);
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
        return interceptSwipeRefreshPull(refreshView, listener, null);
    }

    private static boolean interceptSwipeRefreshPull(
            @Nullable View refreshView,
            @Nullable Object listener,
            @Nullable Method onRefreshMethod
    ) {
        try {
            if (refreshView == null || listener == null) return false;
            // If this listener is already our proxy, let the proxy's InvocationHandler
            // intercept once with the real unwrapped listener to avoid double-popups.
            if (isOurSwipeProxy(listener)) return false;
            SWIPE_LISTENERS.put(refreshView, listener);
            if (onRefreshMethod != null) {
                SWIPE_ON_REFRESH_METHODS.put(refreshView, onRefreshMethod);
            }
            if (!Pref.refreshPullGuard() || !Pref.reelsRefreshConfirm()) return false;
            if (!isReelsSwipeRefreshView(refreshView)) return false;

            stopSpinnerAsync(refreshView);
            Activity activity = unwrapActivity(refreshView.getContext());
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                return false;
            }
            final Method savedMethod = onRefreshMethod != null
                    ? onRefreshMethod
                    : SWIPE_ON_REFRESH_METHODS.get(refreshView);
            showReelsConfirmOverlay(activity, () -> {
                setRefreshingSafe(refreshView, true);
                invokeSwipeListenerDirect(listener, savedMethod);
            });
            return true;
        } catch (Throwable t) {
            Logger.printException(() -> "RefreshPullGuard: interceptSwipeRefreshPull failed", t);
            return false;
        }
    }

    private static void invokeSwipeListenerDirect(@NonNull Object realListener, @Nullable Method onRefreshMethod) {
        if (testBridge != null) {
            invokeSwipeRefreshListener(realListener);
            return;
        }
        if (onRefreshMethod != null) {
            try {
                onRefreshMethod.setAccessible(true);
                onRefreshMethod.invoke(realListener);
                return;
            } catch (Throwable t) {
                Logger.printException(() -> "RefreshPullGuard: reflective swipe refresh failed", t);
            }
        }
        invokeSwipeRefreshListener(realListener);
    }

    /**
     * Triggers a full Reels feed refresh matching pull-to-refresh (shows spinner and invokes the
     * active Reels refresh listener). Only falls back to tab re-tap replay if no Reels refresh
     * view/listener has been observed.
     */
    static boolean triggerReelsRefresh(@Nullable Activity activity, @Nullable View fallbackTabView) {
        View bestSwipe = findActiveReelsView(SWIPE_LISTENERS, true);
        if (bestSwipe != null) {
            Object realListener = SWIPE_LISTENERS.get(bestSwipe);
            Method method = SWIPE_ON_REFRESH_METHODS.get(bestSwipe);
            if (realListener != null) {
                setRefreshingSafe(bestSwipe, true);
                invokeSwipeListenerDirect(realListener, method);
                return true;
            }
        }

        View bestRefreshable = findActiveReelsView(REFRESHABLE_LISTENERS, false);
        if (bestRefreshable != null) {
            Object listener = REFRESHABLE_LISTENERS.get(bestRefreshable);
            if (listener != null) {
                setRefreshingSafe(bestRefreshable, true);
                invokeRefreshableListener(listener);
                return true;
            }
        }

        if (fallbackTabView != null && fallbackTabView.isAttachedToWindow()) {
            replayTabTap(fallbackTabView);
        }
        return false;
    }

    @Nullable
    private static View findActiveReelsView(WeakHashMap<View, Object> map, boolean isSwipe) {
        View best = null;
        int bestScore = -1;
        for (Map.Entry<View, Object> entry : map.entrySet()) {
            View v = entry.getKey();
            Object listener = entry.getValue();
            if (v == null || listener == null || !v.isAttachedToWindow()) continue;
            boolean isReels = isSwipe
                    ? isReelsSwipeRefreshView(v)
                    : isReelsRefresh(v, getRefreshSourceId(v));
            if (!isReels) continue;
            int score = 1;
            if (v.isShown()) {
                score += 10;
            }
            if (v.getWidth() > 0 && v.getHeight() > 0) {
                Rect r = new Rect();
                if (v.getGlobalVisibleRect(r) && r.width() > 0 && r.height() > 0) {
                    score += 100;
                }
            }
            if (isInsideRootClipsLayout(v) || containsRootClipsLayout(v)) {
                score += 20;
            }
            if (score > bestScore) {
                bestScore = score;
                best = v;
            }
        }
        return best;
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
                            triggerReelsRefresh(activity, target);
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
        int gapPx = dp(activity, DOCK_POPUP_GAP_DP);
        int dockTopFromBottom = LiquidGlassDock.getDockTopFromBottomPx(activity);
        int targetRadiusPx = dp(activity, CARD_CORNER_RADIUS_DP);

        // Full-bounds transparent overlay (NO dim blur, NO WindowManager blur-behind!)
        FrameLayout overlay = new FrameLayout(activity);
        overlay.setTag(REELS_OVERLAY_TAG);
        overlay.setBackgroundColor(Color.TRANSPARENT);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setFocusableInTouchMode(true);
        overlay.setClipChildren(false);
        overlay.setClipToPadding(false);

        // Match popup width (length) exactly to the bottom capsule dock
        Rect dockBounds = new Rect();
        int widthPx;
        float horizontalOffsetPx = 0f;
        if (host.getWidth() > 0 && LiquidGlassDock.getDockBoundsInWindow(activity, dockBounds)
                && dockBounds.width() > dp(activity, 180)) {
            int[] hostLoc = new int[2];
            host.getLocationInWindow(hostLoc);
            widthPx = dockBounds.width();
            int hostCenterX = hostLoc[0] + host.getWidth() / 2;
            horizontalOffsetPx = dockBounds.centerX() - hostCenterX;
        } else {
            int screenW = activity.getResources().getDisplayMetrics().widthPixels;
            int fallbackMaxW = Math.max(dp(activity, 240), screenW - dp(activity, 28));
            float dockRatio = Math.max(0.75f, Math.min(1f, Pref.liquidGlassDockMaxWidthPercent() / 100f));
            widthPx = Math.round(fallbackMaxW * dockRatio);
        }

        // Liquid neck tether bridging the capsule dock top edge and the emerging card
        // during the opening stretch-and-snap phase (inspired by droplet leave-tap physics).
        DropletNeckView neckView = new DropletNeckView(activity, dark);
        FrameLayout.LayoutParams neckLp = new FrameLayout.LayoutParams(
                widthPx,
                dp(activity, 72),
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        neckLp.bottomMargin = Math.max(0, dockTopFromBottom - dp(activity, 10));
        neckView.setTranslationX(horizontalOffsetPx);
        neckView.setVisibility(View.INVISIBLE);
        overlay.addView(neckView, neckLp);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        int hPad = dp(activity, 20);
        int vPad = dp(activity, 18);
        card.setPadding(hPad, vPad, hPad, dp(activity, 16));
        card.setElevation(Math.round(12f * density));
        LiquidGlassSurfaceDrawable cardGlass = new LiquidGlassSurfaceDrawable(
                activity,
                card,
                overlay,
                dark,
                targetRadiusPx,
                true
        );
        card.setBackground(cardGlass);
        card.setClickable(true);

        // Separate inner container so text/buttons stagger cleanly without jelly distortion
        LinearLayout contentContainer = new LinearLayout(activity);
        contentContainer.setOrientation(LinearLayout.VERTICAL);
        contentContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(contentContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        int primaryText = dark ? Color.WHITE : 0xFF0F1115;
        int secondaryText = dark ? 0xE0FFFFFF : 0xD91B1F27;

        TextView titleView = new TextView(activity);
        titleView.setText(safeStr("jellyfinsta_reels_refresh_title", "Refresh Reels?"));
        titleView.setTextColor(primaryText);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        titleView.setGravity(Gravity.CENTER);
        titleView.setIncludeFontPadding(false);
        contentContainer.addView(titleView);

        TextView messageView = new TextView(activity);
        messageView.setText(safeStr(
                "jellyfinsta_reels_refresh_message",
                "Reload your Reels feed and lose your current position?"
        ));
        messageView.setTextColor(secondaryText);
        messageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.25f);
        messageView.setTypeface(Typeface.DEFAULT);
        messageView.setLineSpacing(0f, 1.15f);
        messageView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        msgLp.topMargin = dp(activity, 6);
        contentContainer.addView(messageView, msgLp);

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
                dark ? 0x2EFFFFFF : 0x1A0F172A,
                dark ? 0x4AFFFFFF : 0x2A0F172A,
                primaryText
        );
        TextView refreshBtn = createGlassPillButton(
                activity,
                safeStr("jellyfinsta_reels_refresh_action", "Refresh"),
                dark ? 0xF5FFFFFF : 0xF5111114,
                dark ? 0xFFFFFFFF : 0xFF111114,
                dark ? 0xFF0E1014 : Color.WHITE
        );

        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, dp(activity, 43), 1f);
        cancelLp.setMarginEnd(dp(activity, 6));
        LinearLayout.LayoutParams refreshLp = new LinearLayout.LayoutParams(0, dp(activity, 43), 1f);
        refreshLp.setMarginStart(dp(activity, 6));

        buttonsRow.addView(cancelBtn, cancelLp);
        buttonsRow.addView(refreshBtn, refreshLp);
        contentContainer.addView(buttonsRow, rowLp);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                widthPx,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        cardLp.bottomMargin = dockTopFromBottom + gapPx;
        overlay.addView(card, cardLp);

        // Pre-measure card so pivotY sits at the exact bottom edge on frame 0
        card.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        );
        int measuredHeight = Math.max(dp(activity, 120), card.getMeasuredHeight());
        card.setPivotX(widthPx * 0.5f);
        card.setPivotY(measuredHeight);
        card.setTranslationX(horizontalOffsetPx);

        // Live backdrop invalidation while video plays behind the frosted glass card
        final ViewTreeObserver.OnPreDrawListener preDrawListener = () -> {
            if (card.isAttachedToWindow()) {
                card.invalidate();
            }
            return true;
        };
        host.getViewTreeObserver().addOnPreDrawListener(preDrawListener);

        final Runnable cleanupAndDismiss = () -> dismissReelsOverlay(
                host, overlay, card, contentContainer, neckView, preDrawListener
        );

        overlay.setOnClickListener(v -> cleanupAndDismiss.run());
        cancelBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            cleanupAndDismiss.run();
        });
        refreshBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            dismissReelsOverlay(host, overlay, card, contentContainer, neckView, preDrawListener);
            onConfirm.run();
        });
        overlay.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                cleanupAndDismiss.run();
                return true;
            }
            return false;
        });

        float startTranslationY = gapPx + measuredHeight * 0.24f;
        card.setAlpha(0f);
        card.setTranslationY(startTranslationY);
        card.setScaleX(0.30f);
        card.setScaleY(0.40f);
        cardGlass.setDynamicRadiusPx(measuredHeight * 0.5f);

        contentContainer.setAlpha(0f);
        contentContainer.setTranslationY(dp(activity, 10));
        contentContainer.setScaleX(0.94f);
        contentContainer.setScaleY(0.94f);

        dismissingReelsOverlay = false;
        activeReelsOverlayRef = new WeakReference<>(overlay);
        activeReelsCardRef = new WeakReference<>(card);

        host.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        overlay.requestFocus();

        animateJellyUnfoldFromDock(
                card,
                cardGlass,
                contentContainer,
                neckView,
                startTranslationY,
                targetRadiusPx,
                measuredHeight,
                gapPx,
                density
        );
    }

    private static void dismissReelsOverlay(
            ViewGroup host,
            ViewGroup overlay,
            View card,
            View contentContainer,
            View neckView,
            ViewTreeObserver.OnPreDrawListener preDrawListener
    ) {
        if (dismissingReelsOverlay) return;
        dismissingReelsOverlay = true;
        if (activeReelsSpringAnimator != null) {
            activeReelsSpringAnimator.cancel();
            activeReelsSpringAnimator = null;
        }
        try {
            host.getViewTreeObserver().removeOnPreDrawListener(preDrawListener);
        } catch (Throwable ignored) {
        }
        neckView.setVisibility(View.INVISIBLE);
        contentContainer.animate().cancel();
        contentContainer.animate()
                .alpha(0f)
                .translationY(dp(overlay.getContext(), 6))
                .setDuration(90L)
                .start();

        float travelPx = Math.max(dp(overlay.getContext(), 48), card.getHeight() * 0.34f);
        card.animate().cancel();
        card.animate()
                .translationY(travelPx)
                .scaleX(0.40f)
                .scaleY(0.36f)
                .alpha(0f)
                .setDuration(185L)
                .setInterpolator(new AccelerateInterpolator(1.35f))
                .withEndAction(() -> {
                    if (overlay.getParent() == host) {
                        host.removeView(overlay);
                    }
                    if (activeReelsOverlayRef != null && activeReelsOverlayRef.get() == overlay) {
                        activeReelsOverlayRef = null;
                        activeReelsCardRef = null;
                    }
                    dismissingReelsOverlay = false;
                })
                .start();
    }

    // -------------------------------------------------------------------------
    // Jelly / liquid-drop unfold physics (inspired by select/dropdown/popover)
    // -------------------------------------------------------------------------

    /**
     * Exact normalized step response of an underdamped harmonic oscillator:
     * starts at 0, overshoots past 1.0, and settles cleanly like jelly on a plate.
     */
    private static float springResponse(float elapsedSec, float omega, float zeta) {
        if (elapsedSec <= 0f) return 0f;
        float clampedZeta = Math.max(0.15f, Math.min(0.99f, zeta));
        float omegaD = omega * (float) Math.sqrt(1.0 - clampedZeta * clampedZeta);
        float decay = (float) Math.exp(-clampedZeta * omega * elapsedSec);
        float cos = (float) Math.cos(omegaD * elapsedSec);
        float sin = (float) Math.sin(omegaD * elapsedSec);
        return 1f - decay * (cos + (clampedZeta * omega / omegaD) * sin);
    }

    private static void animateJellyUnfoldFromDock(
            View card,
            LiquidGlassSurfaceDrawable cardGlass,
            View contentContainer,
            DropletNeckView neckView,
            float startTranslationY,
            float targetRadiusPx,
            int cardHeightPx,
            int gapPx,
            float density
    ) {
        if (activeReelsSpringAnimator != null) {
            activeReelsSpringAnimator.cancel();
            activeReelsSpringAnimator = null;
        }
        final float startScaleX = 0.30f;
        final float startScaleY = 0.40f;
        final float pillRadiusPx = cardHeightPx * 0.5f;
        final long durationMs = 540L;
        final float durationSec = durationMs / 1000f;

        neckView.setVisibility(View.VISIBLE);
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(durationMs);
        animator.setInterpolator(null); // linear time fed into true spring equations
        animator.addUpdateListener(anim -> {
            float fraction = (float) anim.getAnimatedValue();
            float t = fraction * durationSec;

            // Asymmetric two-axis spring: height unfolds slightly faster so small drop pulls round,
            // width follows behind and lands past target width, then both settle like jelly.
            float pY = springResponse(t, 21.5f, 0.55f);
            float pX = springResponse(t, 17.5f, 0.60f);
            float pLift = springResponse(t, 19.0f, 0.57f);

            float sx = startScaleX + (1f - startScaleX) * pX;
            float sy = startScaleY + (1f - startScaleY) * pY;
            float ty = startTranslationY * (1f - pLift);
            float alpha = Math.min(1f, fraction / 0.16f);

            // Morph corner radius from round droplet pill -> target rounded card
            float radiusProgress = Math.max(0f, Math.min(1f, pX));
            float dynamicRadius = pillRadiusPx + (targetRadiusPx - pillRadiusPx) * radiusProgress;

            card.setScaleX(sx);
            card.setScaleY(sy);
            card.setTranslationY(ty);
            card.setAlpha(alpha);
            cardGlass.setDynamicRadiusPx(dynamicRadius);

            // Liquid neck stretches out, thins at the waist, then snaps cleanly around 38% of total time
            float neckPhase = fraction / 0.38f;
            if (neckPhase >= 1f) {
                neckView.setProgress(0f, 0f, 0f);
                if (neckView.getVisibility() != View.GONE) {
                    neckView.setVisibility(View.GONE);
                }
            } else {
                float cardCurrentWidth = card.getWidth() * sx;
                float cardBottomOffsetFromDockTop = gapPx - ty;
                neckView.setProgress(neckPhase, cardCurrentWidth, cardBottomOffsetFromDockTop);
            }

            if (fraction >= 0.999f) {
                card.setScaleX(1f);
                card.setScaleY(1f);
                card.setTranslationY(0f);
                card.setAlpha(1f);
                cardGlass.setDynamicRadiusPx(-1f);
                neckView.setVisibility(View.GONE);
                activeReelsSpringAnimator = null;
            }
        });
        activeReelsSpringAnimator = animator;
        animator.start();

        // Staggered typography/button reveal so content resolves crisply inside the unfolding glass
        contentContainer.animate().cancel();
        contentContainer.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setStartDelay(55L)
                .setDuration(235L)
                .setInterpolator(new DecelerateInterpolator(1.6f))
                .start();
    }

    private static void animateDropletPopIn(View target, float startTranslationY, long durationMs, float tension) {
        final float startScaleX = target.getScaleX();
        final float startScaleY = target.getScaleY();
        final float totalSec = Math.max(0.42f, (durationMs + 140L) / 1000f);
        target.setTranslationY(startTranslationY);

        ValueAnimator spring = ValueAnimator.ofFloat(0f, 1f);
        spring.setDuration(Math.round(totalSec * 1000f));
        spring.setInterpolator(null);
        spring.addUpdateListener(anim -> {
            float f = (float) anim.getAnimatedValue();
            float t = f * totalSec;
            float pLift = springResponse(t, 19.5f, 0.56f);
            float pY = springResponse(t, 22.0f, 0.53f);
            float pX = springResponse(t, 18.0f, 0.59f);

            target.setTranslationY(startTranslationY * (1f - pLift));
            target.setScaleX(startScaleX + (1f - startScaleX) * pX);
            target.setScaleY(startScaleY + (1f - startScaleY) * pY);
            target.setAlpha(Math.min(1f, f / 0.18f));

            if (f >= 0.999f) {
                target.setTranslationY(0f);
                target.setScaleX(1f);
                target.setScaleY(1f);
                target.setAlpha(1f);
            }
        });
        spring.start();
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

    /**
     * Renders a sleek concave liquid bridge ("neck") connecting the bottom capsule dock top edge
     * to the emerging card bottom edge, thinning to a pinch and snapping as the drop separates.
     */
    private static final class DropletNeckView extends View {
        private final boolean dark;
        private final float density;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path neckPath = new Path();
        private float phase = 0f;
        private float cardWidthPx = 0f;
        private float bridgeHeightPx = 0f;

        DropletNeckView(Context context, boolean dark) {
            super(context);
            this.dark = dark;
            this.density = context.getResources().getDisplayMetrics().density;
            this.fillPaint.setStyle(Paint.Style.FILL);
            this.rimPaint.setStyle(Paint.Style.STROKE);
            this.rimPaint.setStrokeWidth(Math.max(1f, 0.85f * density));
        }

        void setProgress(float phase, float cardWidthPx, float bridgeHeightPx) {
            this.phase = Math.max(0f, Math.min(1f, phase));
            this.cardWidthPx = cardWidthPx;
            this.bridgeHeightPx = bridgeHeightPx;
            invalidate();
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            if (phase <= 0f || phase >= 1f || bridgeHeightPx <= 2f * density) return;
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) return;

            float cx = w * 0.5f;
            float dockOverlapPx = 10f * density;
            float bottomY = h;
            float topY = Math.max(0f, bottomY - dockOverlapPx - bridgeHeightPx - 8f * density);

            // Neck thins strongly after 0.35 and snaps cleanly at 1.0
            float thinFactor = phase < 0.35f
                    ? (phase / 0.35f) * 0.25f
                    : 0.25f + 0.75f * ((phase - 0.35f) / 0.65f);
            float alphaCurve = 1f - (float) Math.pow(phase, 1.55);

            float maxHalfBase = Math.min(w * 0.26f, Math.max(24f * density, cardWidthPx * 0.30f));
            float baseHalf = maxHalfBase * (1f - 0.65f * thinFactor);
            float topHalf = Math.min(cardWidthPx * 0.38f, baseHalf * 1.10f);
            float waistHalf = Math.max(1.5f * density, baseHalf * (1f - 0.92f * thinFactor));
            float midY = (topY + bottomY) * 0.5f;

            neckPath.reset();
            neckPath.moveTo(cx - topHalf, topY);
            neckPath.cubicTo(
                    cx - topHalf * 0.85f, topY + (midY - topY) * 0.55f,
                    cx - waistHalf, midY - (midY - topY) * 0.15f,
                    cx - waistHalf, midY
            );
            neckPath.cubicTo(
                    cx - waistHalf, midY + (bottomY - midY) * 0.15f,
                    cx - baseHalf * 0.9f, bottomY - (bottomY - midY) * 0.45f,
                    cx - baseHalf, bottomY
            );
            neckPath.lineTo(cx + baseHalf, bottomY);
            neckPath.cubicTo(
                    cx + baseHalf * 0.9f, bottomY - (bottomY - midY) * 0.45f,
                    cx + waistHalf, midY + (bottomY - midY) * 0.15f,
                    cx + waistHalf, midY
            );
            neckPath.cubicTo(
                    cx + waistHalf, midY - (midY - topY) * 0.15f,
                    cx + topHalf * 0.85f, topY + (midY - topY) * 0.55f,
                    cx + topHalf, topY
            );
            neckPath.close();

            int fillAlpha = Math.round((dark ? 150f : 185f) * alphaCurve);
            int rimAlpha = Math.round((dark ? 90f : 110f) * alphaCurve);
            fillPaint.setColor(dark
                    ? Color.argb(fillAlpha, 18, 21, 28)
                    : Color.argb(fillAlpha, 245, 248, 252));
            rimPaint.setColor(Color.argb(rimAlpha, 255, 255, 255));

            canvas.drawPath(neckPath, fillPaint);
            canvas.drawPath(neckPath, rimPaint);
        }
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
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.25f);
        btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setIncludeFontPadding(false);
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

    static long getUndoTimeoutMs() {
        return Pref.refreshUndoTimeoutSeconds() * 1000L;
    }

    static boolean isHomeRefresh(@Nullable String sourceId) {
        return HOME_SOURCE_ID.equals(sourceId);
    }

    static boolean isReelsRefresh(@Nullable View view, @Nullable String sourceId) {
        if (sourceId != null) {
            String lower = sourceId.toLowerCase(Locale.ROOT);
            if (lower.contains("clips") || lower.contains("reel")) {
                return true;
            }
        }
        return view != null && isReelsSwipeRefreshView(view);
    }

    static boolean isReelsSwipeRefreshView(@Nullable View view) {
        if (view == null) return false;
        if (view.getClass().getName().contains(CLIPS_SWIPE_REFRESH_CLASS)) {
            return true;
        }
        if (isInsideRootClipsLayout(view) || containsRootClipsLayout(view)) {
            return true;
        }
        return hasClipsResourceHint(view);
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

    private static boolean containsRootClipsLayout(View view) {
        if (!(view instanceof ViewGroup)) return false;
        int rootClipsId = resolveRootClipsLayoutId(view.getContext());
        if (rootClipsId == 0) return false;
        return view.findViewById(rootClipsId) != null;
    }

    private static boolean hasClipsResourceHint(View view) {
        View current = view;
        int depth = 0;
        while (current != null && depth < 6) {
            int id = current.getId();
            if (id != View.NO_ID && id != 0) {
                try {
                    String entry = current.getResources().getResourceEntryName(id);
                    if (entry != null) {
                        String lower = entry.toLowerCase(Locale.ROOT);
                        if (lower.contains("comment") || lower.contains("profile")
                                || lower.contains("story") || lower.contains("direct")
                                || lower.contains("sheet") || lower.contains("dialog")) {
                            return false;
                        }
                        if (lower.contains("clips") || lower.contains("reel")) {
                            return true;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
            depth++;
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
        private float dynamicRadiusPx = -1f;
        private final boolean elevatedFrost;

        private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bodyFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF surfaceRect = new RectF();
        private final Path surfacePath = new Path();

        private int lastRimW = -1;
        private int lastRimH = -1;
        private float lastRimVal = -1f;
        private int lastSheenH = -1;

        @Nullable
        private final Object renderBridge;

        LiquidGlassSurfaceDrawable(
                @Nullable Activity activity,
                View targetView,
                View skipView,
                boolean dark,
                float fixedRadiusPx
        ) {
            this(activity, targetView, skipView, dark, fixedRadiusPx, false);
        }

        LiquidGlassSurfaceDrawable(
                @Nullable Activity activity,
                View targetView,
                View skipView,
                boolean dark,
                float fixedRadiusPx,
                boolean elevatedFrost
        ) {
            this.activityRef = new WeakReference<>(activity);
            this.targetViewRef = new WeakReference<>(targetView);
            this.skipViewRef = new WeakReference<>(skipView);
            this.density = targetView.getResources().getDisplayMetrics().density;
            this.dark = dark;
            this.fixedRadiusPx = fixedRadiusPx;
            this.elevatedFrost = elevatedFrost;

            this.shadowPaint.setColor(Color.TRANSPARENT);
            this.rimStrokePaint.setStyle(Paint.Style.STROKE);
            this.rimStrokePaint.setStrokeWidth((elevatedFrost ? 1.15f : 1f) * density);
            this.renderBridge = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? new Api29SurfaceGlassBridge(density, elevatedFrost)
                    : null;
        }

        void setDynamicRadiusPx(float radiusPx) {
            this.dynamicRadiusPx = radiusPx;
            invalidateSelf();
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) return;

            float baseRadius = dynamicRadiusPx > 0f ? dynamicRadiusPx : fixedRadiusPx;
            float radius = baseRadius > 0f
                    ? Math.min(baseRadius, bounds.height() * 0.5f)
                    : bounds.height() * 0.5f;
            float frost = Pref.liquidGlassDockFrostPercent() / 100f;
            float effectiveFrost = elevatedFrost ? Math.max(0.75f, frost) : frost;
            float rim = Pref.liquidGlassDockRimPercent() / 100f;
            float effectiveRim = elevatedFrost ? Math.max(0.65f, rim) : rim;

            surfaceRect.set(bounds);
            surfacePath.reset();
            surfacePath.addRoundRect(surfaceRect, radius, radius, Path.Direction.CW);

            // 1. Soft ambient shadow matching LiquidGlassDock
            shadowPaint.setShadowLayer(
                    (elevatedFrost ? 16f : 10f) * density,
                    0f,
                    (elevatedFrost ? 6f : 3f) * density,
                    dark ? (elevatedFrost ? 0x7A000000 : 0x55000000) : (elevatedFrost ? 0x38000000 : 0x22000000)
            );
            canvas.drawRoundRect(surfaceRect, radius, radius, shadowPaint);

            // 2. Live refracted / Gaussian-blurred glass strictly INSIDE this surface (0 blur outside!)
            boolean drewHardwareGlass = false;
            View targetView = targetViewRef.get();
            int clipSave = canvas.save();
            canvas.clipPath(surfacePath);
            // On elevatedFrost surfaces below API 31 (no RenderEffect Gaussian blur), skip raw
            // unblurred backdrop capture so high-opacity frosted tint keeps text razor sharp.
            boolean allowHardwareGlass = !elevatedFrost || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;
            if (targetView != null
                    && allowHardwareGlass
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
                        effectiveFrost,
                        effectiveRim,
                        dark
                );
            }

            if (elevatedFrost) {
                // High-contrast frosted tint so white/dark popup text stays razor sharp over captions
                bodyFillPaint.setShader(null);
                int alpha = dark
                        ? Math.round((drewHardwareGlass ? (0.60f + 0.16f * frost) : (0.86f + 0.08f * frost)) * 255f)
                        : Math.round((drewHardwareGlass ? (0.72f + 0.14f * frost) : (0.90f + 0.06f * frost)) * 255f);
                bodyFillPaint.setColor(dark
                        ? Color.argb(Math.min(242, alpha), 14, 16, 22)
                        : Color.argb(Math.min(245, alpha), 245, 247, 251));
                canvas.drawRect(surfaceRect, bodyFillPaint);

                ensureSheenShader(bounds);
                canvas.drawRect(surfaceRect, sheenPaint);
            } else if (!drewHardwareGlass) {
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

            // 3. Matching specular outer rim
            if (effectiveRim > 0.005f) {
                ensureRimShader(bounds, effectiveRim);
                canvas.drawRoundRect(surfaceRect, radius, radius, rimStrokePaint);
            }
        }

        private void ensureSheenShader(Rect bounds) {
            int h = bounds.height();
            if (h == lastSheenH) return;
            lastSheenH = h;
            int top = dark ? 0x1EFFFFFF : 0x66FFFFFF;
            int mid = dark ? 0x06FFFFFF : 0x1EFFFFFF;
            int bot = dark ? 0x00FFFFFF : 0x08FFFFFF;
            sheenPaint.setShader(new LinearGradient(
                    0f, bounds.top, 0f, bounds.bottom,
                    new int[]{top, mid, bot},
                    new float[]{0f, 0.45f, 1f},
                    Shader.TileMode.CLAMP
            ));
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
        private final boolean elevatedFrost;
        private final RenderNode backdropNode = new RenderNode("JellyGlassSurfaceBackdrop");
        private final RenderNode glassNode = new RenderNode("JellyGlassSurfaceOut");
        private final int[] targetLoc = new int[2];
        private final int[] rootLoc = new int[2];
        private final Matrix matrixCache = new Matrix();

        @Nullable
        private final Object shaderBridge = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? new Api33SurfaceShaderBridge()
                : null;

        Api29SurfaceGlassBridge(float density, boolean elevatedFrost) {
            this.density = density;
            this.elevatedFrost = elevatedFrost;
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

            int pad = Math.round((elevatedFrost ? 32f : 18f) * density);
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

            // Apply real Gaussian blur to the PADDED backdropNode first so captions behind
            // the popup dissolve smoothly with zero edge clamp artifacts and ZERO blur outside!
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                float blurPx = elevatedFrost
                        ? Math.min(pad * 0.9f, (13f + 9f * frost) * density)
                        : (4f + 16f * frost);
                backdropNode.setRenderEffect(Api31SurfaceBlurBridge.createBlur(blurPx));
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

    static float springResponseForTest(float elapsedSec, float omega, float zeta) {
        return springResponse(elapsedSec, omega, zeta);
    }

    static void resetForTest() {
        cancelPendingHomeRefresh(false);
        if (activeReelsSpringAnimator != null) {
            activeReelsSpringAnimator.cancel();
            activeReelsSpringAnimator = null;
        }
        ViewGroup overlay = getActiveReelsOverlayForTest();
        if (overlay != null && overlay.getParent() instanceof ViewGroup) {
            ((ViewGroup) overlay.getParent()).removeView(overlay);
        }
        activeReelsOverlayRef = null;
        activeReelsCardRef = null;
        dismissingReelsOverlay = false;
        SWIPE_LISTENERS.clear();
        SWIPE_ON_REFRESH_METHODS.clear();
        REFRESHABLE_LISTENERS.clear();
        clearTabTouchState();
        dispatchingSynthetic = false;
        bypassingTabGuard = false;
        testBridge = null;
        cachedFeedTabId = -1;
        cachedClipsTabId = -1;
        cachedRootClipsLayoutId = -1;
    }
}
