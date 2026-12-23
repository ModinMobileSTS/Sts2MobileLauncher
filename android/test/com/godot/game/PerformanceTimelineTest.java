package com.godot.game;

import android.app.Application;
import android.content.Context;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;

import androidx.core.widget.NestedScrollView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, qualifiers = "en-rUS-w320dp-h640dp-mdpi", shadows = AndroidLinuxTestShadow.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PerformanceTimelineTest {
	private final List<Integer> selections = new ArrayList<>();

	@Test public void horizontalScrubKeepsControlButVerticalSwipeScrollsPageWithoutSelecting() {
		Context context = RuntimeEnvironment.getApplication();
		NestedScrollView page = new NestedScrollView(context);
		LinearLayout body = new LinearLayout(context);
		body.setOrientation(LinearLayout.VERTICAL);
		PerformanceTimeline chart = new PerformanceTimeline(context);
		chart.bind(Arrays.asList(point(0, 15), point(1, 40), point(2, 22)), 0, 1, selections::add);
		body.addView(chart, LinearLayout.LayoutParams.MATCH_PARENT, 184);
		body.addView(new View(context), LinearLayout.LayoutParams.MATCH_PARENT, 320);
		page.addView(body);
		layout(page);

		long down = SystemClock.uptimeMillis();
		touch(page, down, 0, MotionEvent.ACTION_DOWN, 90, 140);
		touch(page, down, 16, MotionEvent.ACTION_MOVE, 228, 140);
		assertEquals(Arrays.asList(2), selections);
		touch(page, down, 32, MotionEvent.ACTION_MOVE, 10, 70);
		touch(page, down, 48, MotionEvent.ACTION_UP, 10, 70);
		assertEquals(Arrays.asList(2, 0), selections);
		assertEquals(0, page.getScrollY());

		selections.clear();
		down += 100;
		touch(page, down, 0, MotionEvent.ACTION_DOWN, 220, 155);
		touch(page, down, 16, MotionEvent.ACTION_MOVE, 219, 120);
		touch(page, down, 32, MotionEvent.ACTION_MOVE, 219, 60);
		touch(page, down, 48, MotionEvent.ACTION_UP, 219, 30);
		assertTrue(page.getScrollY() > 0);
		assertTrue(selections.isEmpty());
	}

	@Test public void tapFindsDenseSpikeAndAccessibleStepsReachItsHiddenNeighbors() {
		PerformanceTimeline chart = new PerformanceTimeline(RuntimeEnvironment.getApplication());
		List<PerformanceReport.Point> points = new ArrayList<>();
		for (int i = 0; i < 1000; i++) points.add(point(i, i == 997 ? 800 : 14));
		chart.bind(points, 0, 0, selections::add);
		layout(chart);
		long down = SystemClock.uptimeMillis();
		touch(chart, down, 0, MotionEvent.ACTION_DOWN, 230, 90);
		touch(chart, down, 16, MotionEvent.ACTION_CANCEL, 230, 90);
		assertTrue(selections.isEmpty());
		touch(chart, down + 50, 0, MotionEvent.ACTION_DOWN, 230, 90);
		touch(chart, down + 50, 16, MotionEvent.ACTION_UP, 230, 90);
		assertEquals(Arrays.asList(997), selections);
		assertTrue(chart.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null));
		assertTrue(chart.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null));
		chart.select(998);
		chart.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT));
		assertFalse(chart.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null));
		assertEquals(Arrays.asList(997, 996, 997, 999), selections);
	}

	@Test public void fpsModeAndCustomThresholdDrawAndSelectCleanly() {
		PerformanceTimeline chart = new PerformanceTimeline(RuntimeEnvironment.getApplication());
		List<PerformanceReport.Point> points = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			PerformanceReport.Point p = point(i, 10 + i * 20);
			p.fps = 1000.0 / p.maxMs;
			p.avgMs = p.maxMs * 0.6;
			points.add(p);
		}
		chart.setThresholdMs(8.33);
		chart.bind(points, 0, 0, selections::add);
		layout(chart);
		chart.draw(new android.graphics.Canvas(android.graphics.Bitmap.createBitmap(232, 240, android.graphics.Bitmap.Config.ARGB_8888)));
		chart.setMode(PerformanceTimeline.Mode.FPS);
		assertEquals(PerformanceTimeline.Mode.FPS, chart.getMode());
		chart.draw(new android.graphics.Canvas(android.graphics.Bitmap.createBitmap(232, 240, android.graphics.Bitmap.Config.ARGB_8888)));
		long down = SystemClock.uptimeMillis();
		touch(chart, down, 0, MotionEvent.ACTION_DOWN, 220, 120);
		touch(chart, down, 16, MotionEvent.ACTION_UP, 220, 120);
		assertEquals(Arrays.asList(5), selections);
	}

	private static PerformanceReport.Point point(int index, double maxMs) {
		PerformanceReport.Point point = new PerformanceReport.Point();
		point.elapsedNs = index * 1_000_000_000L;
		point.maxMs = maxMs;
		return point;
	}

	private static void layout(View view) {
		view.measure(View.MeasureSpec.makeMeasureSpec(232, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY));
		view.layout(0, 0, 232, 240);
	}

	private static void touch(View view, long down, int elapsed, int action, float x, float y) {
		MotionEvent event = MotionEvent.obtain(down, down + elapsed, action, x, y, 0);
		try {
			view.dispatchTouchEvent(event);
		} finally {
			event.recycle();
		}
	}
}
