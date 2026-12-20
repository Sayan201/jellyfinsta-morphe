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
import android.app.Dialog;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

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
import app.morphe.extension.shared.Utils;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE)
public class RefreshPullGuardTest {
    private static final int ACTION_BAR_RIGHT_ID = 0x7f0b1001;
    private static final int CLIPS_TAB_ID = 0x7f0b1002;
    private static final int ROOT_CLIPS_LAYOUT_ID = 0x7f0b1003;

    private Activity activity;
    private LinearLayout actionBarRight;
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

        RefreshPullGuard.resetForTest();
        RefreshPullGuard.setResourceIdsForTest(ACTION_BAR_RIGHT_ID, CLIPS_TAB_ID, ROOT_CLIPS_LAYOUT_ID);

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
        actionBarRight = new LinearLayout(activity);
        actionBarRight.setId(ACTION_BAR_RIGHT_ID);
        // Simulate Piko settings button already inside the right action bar container
        View pikoIcon = new View(activity);
        actionBarRight.addView(pikoIcon);
        homeRoot.addView(actionBarRight);

        homeRefreshView = new View(activity);
        homeRoot.addView(homeRefreshView);
        activity.setContentView(homeRoot);
    }

    @After
    public void tearDown() {
        RefreshPullGuard.resetForTest();
    }

    @Test
    public void homePullShowsUndoButtonAndCancelsRefreshWhenTapped() {
        sourceIdRef.set(RefreshPullGuard.HOME_SOURCE_ID);

        boolean intercepted = RefreshPullGuard.interceptRefreshablePull(homeRefreshView, new Object());
        assertTrue(intercepted);
        assertTrue(RefreshPullGuard.hasPendingHomeRefreshForTest());
        assertEquals(0, refreshableCalls.get());

        View undoBtn = RefreshPullGuard.getUndoButtonForTest();
        assertNotNull(undoBtn);
        // Inserted right beside Piko's icon (index 0)
        assertEquals(0, actionBarRight.indexOfChild(undoBtn));
        assertEquals(2, actionBarRight.getChildCount());

        undoBtn.performClick();
        assertFalse(RefreshPullGuard.hasPendingHomeRefreshForTest());

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(RefreshPullGuard.HOME_UNDO_TIMEOUT_MS + 500));
        assertEquals(0, refreshableCalls.get());
    }

    @Test
    public void homePullFiresAutomaticallyAfterTimeout() {
        sourceIdRef.set(RefreshPullGuard.HOME_SOURCE_ID);

        assertTrue(RefreshPullGuard.interceptRefreshablePull(homeRefreshView, new Object()));
        assertEquals(0, refreshableCalls.get());

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(RefreshPullGuard.HOME_UNDO_TIMEOUT_MS));
        assertEquals(1, refreshableCalls.get());
        assertFalse(RefreshPullGuard.hasPendingHomeRefreshForTest());
    }

    @Test
    public void homePullResetsWhenMasterToggleDisabled() {
        SharedPref.setBooleanPref(Settings.REFRESH_PULL_GUARD.key, false);
        sourceIdRef.set(RefreshPullGuard.HOME_SOURCE_ID);

        assertFalse(RefreshPullGuard.interceptRefreshablePull(homeRefreshView, new Object()));
        assertNull(RefreshPullGuard.getUndoButtonForTest());
    }

    @Test
    public void reelsRefreshablePullShowsLiquidGlassDialogAndRespectsConfirm() {
        FrameLayout clipsRoot = new FrameLayout(activity);
        clipsRoot.setId(ROOT_CLIPS_LAYOUT_ID);
        View reelsRefresh = new View(activity);
        clipsRoot.addView(reelsRefresh);
        homeRoot.addView(clipsRoot);

        assertTrue(RefreshPullGuard.interceptRefreshablePull(reelsRefresh, new Object()));
        Dialog dialog = RefreshPullGuard.getActiveReelsDialogForTest();
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());
        assertEquals(0, refreshableCalls.get());

        dialog.dismiss();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(RefreshPullGuard.getActiveReelsDialogForTest());
        assertEquals(0, refreshableCalls.get());
    }

    @Test
    public void reelsDialogConfirmButtonInvokesRefreshCallback() {
        FrameLayout clipsRoot = new FrameLayout(activity);
        clipsRoot.setId(ROOT_CLIPS_LAYOUT_ID);
        View reelsRefresh = new View(activity);
        clipsRoot.addView(reelsRefresh);
        homeRoot.addView(clipsRoot);

        assertTrue(RefreshPullGuard.interceptRefreshablePull(reelsRefresh, new Object()));
        Dialog dialog = RefreshPullGuard.getActiveReelsDialogForTest();
        assertNotNull(dialog);

        View refreshBtn = findTextView(dialog.getWindow().getDecorView(), "Refresh");
        assertNotNull(refreshBtn);
        refreshBtn.performClick();

        assertFalse(dialog.isShowing());
        assertEquals(1, refreshableCalls.get());
    }

    @Nullable
    private static View findTextView(View root, String text) {
        if (root instanceof android.widget.TextView) {
            android.widget.TextView tv = (android.widget.TextView) root;
            if (text.contentEquals(tv.getText())) {
                return tv;
            }
        }
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findTextView(vg.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test
    public void reelsSwipeRefreshPullIsInterceptedForClipsLayout() {
        FrameLayout clipsRoot = new FrameLayout(activity);
        clipsRoot.setId(ROOT_CLIPS_LAYOUT_ID);
        View swipeView = new View(activity);
        clipsRoot.addView(swipeView);
        homeRoot.addView(clipsRoot);

        assertTrue(RefreshPullGuard.interceptSwipeRefreshPull(swipeView, new Object()));
        Dialog dialog = RefreshPullGuard.getActiveReelsDialogForTest();
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());
        assertEquals(0, swipeCalls.get());
    }

    @Test
    public void reelsTabRetapInterceptsAndReplaysOnlyOnConfirm() {
        View reelsTab = new View(activity);
        reelsTab.setId(CLIPS_TAB_ID);
        reelsTab.setSelected(true);
        reelsTab.layout(0, 0, 120, 120);
        homeRoot.addView(reelsTab);

        AtomicBoolean replayedUp = new AtomicBoolean(false);
        reelsTab.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                replayedUp.set(true);
            }
            return false;
        });

        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 60f, 60f, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 30L, MotionEvent.ACTION_UP, 60f, 60f, 0);

        assertFalse(RefreshPullGuard.onTabChildTouch(reelsTab, down));
        assertTrue(RefreshPullGuard.onTabChildTouch(reelsTab, up));
        assertFalse(replayedUp.get());
        assertNotNull(RefreshPullGuard.getActiveReelsDialogForTest());

        down.recycle();
        up.recycle();
    }

    @Test
    public void reelsTabDragDoesNotTriggerConfirmDialog() {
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
        assertNull(RefreshPullGuard.getActiveReelsDialogForTest());

        down.recycle();
        move.recycle();
        up.recycle();
    }
}
