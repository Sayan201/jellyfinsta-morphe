/*
 * Copyright (C) 2026 Jellyfinsta / piko <https://github.com/Sayan201/jellyfinsta-morphe>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.jellyfinsta.extension.instagram.patches.refresh;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import app.jellyfinsta.extension.instagram.settings.Settings;
import app.jellyfinsta.extension.instagram.settings.SharedPref;
import app.jellyfinsta.extension.instagram.utils.Pref;
import app.morphe.extension.shared.Utils;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE)
public class RefreshPullGuardTest {
    private static final int FEED_TAB_ID = 0x7f0b1001;
    private static final int CLIPS_TAB_ID = 0x7f0b1002;
    private static final int ROOT_CLIPS_LAYOUT_ID = 0x7f0b1003;

    private Activity activity;
    private FrameLayout homeRoot;
    private View homeRefreshView;
    private AtomicInteger refreshableCalls;
    private AtomicInteger swipeCalls;
    private AtomicReference<String> sourceIdRef;

    @Before
    public void setUp() {
        Utils.setContext(RuntimeEnvironment.getApplication());
        SharedPref.setBooleanPref(Settings.REFRESH_PULL_GUARD.key, true);
        SharedPref.setBooleanPref(Settings.HOME_REFRESH_UNDO.key, true);
        SharedPref.setBooleanPref(Settings.REELS_REFRESH_CONFIRM.key, true);
        SharedPref.setStringPref(Settings.REFRESH_UNDO_TIMEOUT.key, "5");

        RefreshPullGuard.resetForTest();
        RefreshPullGuard.setResourceIdsForTest(FEED_TAB_ID, CLIPS_TAB_ID, ROOT_CLIPS_LAYOUT_ID);

        refreshableCalls = new AtomicInteger();
        swipeCalls = new AtomicInteger();
        sourceIdRef = new AtomicReference<>();

        RefreshPullGuard.setTestBridge(new RefreshPullGuard.TestBridge() {
            @Nullable
            @Override
            public String getRefreshSourceId(@Nullable View view) {
                return sourceIdRef.get();
            }

            @Override
            public void invokeRefreshableListener(@Nullable Object listener) {
                refreshableCalls.incrementAndGet();
            }

            @Override
            public void invokeSwipeRefreshListener(@Nullable Object listener) {
                swipeCalls.incrementAndGet();
            }
        });

        activity = Robolectric.buildActivity(Activity.class).setup().get();
        homeRoot = new FrameLayout(activity);
        homeRefreshView = new View(activity);
        homeRoot.addView(homeRefreshView);
        activity.setContentView(homeRoot);
    }

    @After
    public void tearDown() {
        RefreshPullGuard.resetForTest();
    }

    @Test
    public void defaultsEnableReelsOnlyAndDisableHomeAndSetTimerToFiveSeconds() {
        assertTrue(Settings.REFRESH_PULL_GUARD.defaultValue);
        assertFalse(Settings.HOME_REFRESH_UNDO.defaultValue);
        assertTrue(Settings.REELS_REFRESH_CONFIRM.defaultValue);
        assertEquals("5", Settings.REFRESH_UNDO_TIMEOUT.defaultValue);

        SharedPref.setStringPref(Settings.REFRESH_UNDO_TIMEOUT.key, "1");
        assertEquals(3, Pref.refreshUndoTimeoutSeconds());
        SharedPref.setStringPref(Settings.REFRESH_UNDO_TIMEOUT.key, "99");
        assertEquals(15, Pref.refreshUndoTimeoutSeconds());
        SharedPref.setBooleanPref(Settings.LIQUID_GLASS_DOCK_REELS_LIFT.key, false);
        assertTrue(Pref.liquidGlassDockReelsLift());
    }

    @Test
    public void homePullShowsBottomRightDropletUndoAndCancelsWhenTapped() {
        sourceIdRef.set(RefreshPullGuard.HOME_SOURCE_ID);

        assertTrue(RefreshPullGuard.interceptRefreshablePull(homeRefreshView, new Object()));
        assertTrue(RefreshPullGuard.hasPendingHomeRefreshForTest());
        assertEquals(0, refreshableCalls.get());

        View undoBtn = RefreshPullGuard.getUndoButtonForTest();
        assertNotNull(undoBtn);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) undoBtn.getLayoutParams();
        assertEquals(Gravity.BOTTOM | Gravity.END, lp.gravity);
        assertTrue(lp.bottomMargin > 0);
        assertTrue(undoBtn.getBackground() instanceof RefreshPullGuard.LiquidGlassSurfaceDrawable);

        undoBtn.performClick();
        assertFalse(RefreshPullGuard.hasPendingHomeRefreshForTest());

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(6000));
        assertEquals(0, refreshableCalls.get());
    }

    @Test
    public void homePullRespectsCustomTimerSlider() {
        SharedPref.setStringPref(Settings.REFRESH_UNDO_TIMEOUT.key, "8");
        SharedPref.flush();
        long expectedTimeout = RefreshPullGuard.getUndoTimeoutMs();
        assertEquals(8000L, expectedTimeout);
        sourceIdRef.set(RefreshPullGuard.HOME_SOURCE_ID);

        long startMs = SystemClock.uptimeMillis();
        final long[] firedAtMs = {-1L};
        RefreshPullGuard.setTestBridge(new RefreshPullGuard.TestBridge() {
            @Nullable
            @Override
            public String getRefreshSourceId(@Nullable View view) {
                return sourceIdRef.get();
            }

            @Override
            public void invokeRefreshableListener(@Nullable Object listener) {
                firedAtMs[0] = SystemClock.uptimeMillis();
                refreshableCalls.incrementAndGet();
            }

            @Override
            public void invokeSwipeRefreshListener(@Nullable Object listener) {
                swipeCalls.incrementAndGet();
            }
        });

        assertTrue(RefreshPullGuard.interceptRefreshablePull(homeRefreshView, new Object()));
        long afterPostMs = SystemClock.uptimeMillis();
        long nextTaskMs = Shadows.shadowOf(Looper.getMainLooper()).getNextScheduledTaskTime().toMillis();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5000));
        long after5sMs = SystemClock.uptimeMillis();
        assertEquals(
                "start=" + startMs + ", afterPost=" + afterPostMs + ", nextTask=" + nextTaskMs
                        + ", after5s=" + after5sMs + ", firedAt=" + firedAtMs[0]
                        + ", timeout=" + expectedTimeout
                        + ", firedDelta=" + (firedAtMs[0] - afterPostMs),
                0,
                refreshableCalls.get()
        );

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3000));
        assertEquals(1, refreshableCalls.get());
        assertFalse(RefreshPullGuard.hasPendingHomeRefreshForTest());
    }

    @Test
    public void homeTabRetapShowsUndoAndReplaysAfterTimeout() {
        View homeTab = new View(activity);
        homeTab.setId(FEED_TAB_ID);
        homeTab.setSelected(true);
        homeTab.layout(0, 0, 120, 120);
        homeRoot.addView(homeTab);

        AtomicBoolean replayedUp = new AtomicBoolean(false);
        homeTab.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                replayedUp.set(true);
            }
            return false;
        });

        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 60f, 60f, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 30L, MotionEvent.ACTION_UP, 60f, 60f, 0);

        assertFalse(RefreshPullGuard.onTabChildTouch(homeTab, down));
        assertTrue(RefreshPullGuard.onTabChildTouch(homeTab, up));
        assertFalse(replayedUp.get());
        assertNotNull(RefreshPullGuard.getUndoButtonForTest());

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5000));
        assertTrue(replayedUp.get());

        down.recycle();
        up.recycle();
    }

    @Test
    public void reelsOverlayAnchorsAboveBottomDockWithZeroWindowBlurAndConfirms() {
        FrameLayout clipsRoot = new FrameLayout(activity);
        clipsRoot.setId(ROOT_CLIPS_LAYOUT_ID);
        View reelsRefresh = new View(activity);
        clipsRoot.addView(reelsRefresh);
        homeRoot.addView(clipsRoot);

        assertTrue(RefreshPullGuard.interceptRefreshablePull(reelsRefresh, new Object()));
        ViewGroup overlay = RefreshPullGuard.getActiveReelsOverlayForTest();
        View card = RefreshPullGuard.getActiveReelsCardForTest();
        assertNotNull(overlay);
        assertNotNull(card);

        FrameLayout.LayoutParams cardLp = (FrameLayout.LayoutParams) card.getLayoutParams();
        assertEquals(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, cardLp.gravity);
        assertTrue(cardLp.bottomMargin > 0);
        assertTrue(card.getBackground() instanceof RefreshPullGuard.LiquidGlassSurfaceDrawable);
        assertEquals(0, refreshableCalls.get());

        View refreshBtn = findTextView(card, "Refresh");
        assertNotNull(refreshBtn);
        refreshBtn.performClick();
        assertEquals(1, refreshableCalls.get());
    }

    @Test
    public void reelsSwipeRefreshPullIsInterceptedForClipsLayout() {
        FrameLayout clipsRoot = new FrameLayout(activity);
        clipsRoot.setId(ROOT_CLIPS_LAYOUT_ID);
        View swipeView = new View(activity);
        clipsRoot.addView(swipeView);
        homeRoot.addView(clipsRoot);

        assertTrue(RefreshPullGuard.interceptSwipeRefreshPull(swipeView, new Object()));
        assertNotNull(RefreshPullGuard.getActiveReelsOverlayForTest());
        assertEquals(0, swipeCalls.get());
    }

    @Test
    public void reelsTabDragDoesNotTriggerOverlay() {
        View reelsTab = new View(activity);
        reelsTab.setId(CLIPS_TAB_ID);
        reelsTab.setSelected(true);
        reelsTab.layout(0, 0, 120, 120);
        homeRoot.addView(reelsTab);

        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 60f, 60f, 0);
        MotionEvent move = MotionEvent.obtain(now, now + 10L, MotionEvent.ACTION_MOVE, 240f, 60f, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 20L, MotionEvent.ACTION_UP, 60f, 60f, 0);

        assertFalse(RefreshPullGuard.onTabChildTouch(reelsTab, down));
        assertFalse(RefreshPullGuard.onTabChildTouch(reelsTab, move));
        assertFalse(RefreshPullGuard.onTabChildTouch(reelsTab, up));
        assertNull(RefreshPullGuard.getActiveReelsOverlayForTest());

        down.recycle();
        move.recycle();
        up.recycle();
    }

    @Nullable
    private static View findTextView(View root, String text) {
        if (root instanceof TextView) {
            TextView tv = (TextView) root;
            if (text.contentEquals(tv.getText())) {
                return tv;
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findTextView(vg.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }
}
