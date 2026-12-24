package com.godot.game;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import com.godot.game.StorageUsage.Node;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, qualifiers = "en-rUS-w320dp-h640dp-mdpi", shadows = AndroidLinuxTestShadow.class)
public class StorageTreemapTest {
	private final List<Node> opened = new ArrayList<>();
	private final StorageTreemap map = new StorageTreemap(RuntimeEnvironment.getApplication());

	@Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void previewAndHeaderBothOpenTheOuterDirectoryUpToItsByteBoundary() {
		Node folder = new Node(new File("/mods"), true, 600, Arrays.asList(file("a", 300), file("b", 300)));
		Node log = file("log", 200);
		map.bind(Arrays.asList(folder, log, file("empty", 0)), opened::add);
		layout();
		Bitmap image = Bitmap.createBitmap(320, 220, Bitmap.Config.ARGB_8888);
		map.draw(new Canvas(image));
		assertNotEquals(image.getPixel(60, 190), image.getPixel(180, 190));
		tap(80, 25);
		tap(60, 190);
		tap(230, 190);
		tap(250, 190);
		assertEquals(Arrays.asList(folder, folder, folder, log), opened);
	}

	@Test public void denseTailStillOccupiesItsShareAndScrollOrRebindCannotOpenStaleTargets() {
		layout();
		Node large = file("data", 12000);
		List<Node> nodes = new ArrayList<>();
		nodes.add(large);
		for (int i = 0; i < 12000; i++) nodes.add(file(Integer.toString(i), 1));
		map.bind(nodes, opened::add);
		tap(150, 100);
		tap(260, 100);
		assertEquals(Collections.singletonList(large), opened);
		touch(MotionEvent.ACTION_DOWN, 80, 180);
		touch(MotionEvent.ACTION_MOVE, 80, 60);
		touch(MotionEvent.ACTION_UP, 80, 60);
		touch(MotionEvent.ACTION_DOWN, 80, 110);
		touch(MotionEvent.ACTION_CANCEL, 80, 110);
		touch(MotionEvent.ACTION_DOWN, 80, 110);
		map.bind(Collections.singletonList(file("empty", 0)), opened::add);
		touch(MotionEvent.ACTION_UP, 80, 110);
		tap(80, 110);
		assertEquals(Collections.singletonList(large), opened);
	}

	private static Node file(String name, long size) {
		return new Node(new File("/", name), false, size, Collections.emptyList());
	}

	private void layout() {
		map.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(220, View.MeasureSpec.EXACTLY));
		map.layout(0, 0, 320, 220);
	}

	private void tap(int x, int y) {
		touch(MotionEvent.ACTION_DOWN, x, y);
		touch(MotionEvent.ACTION_UP, x, y);
	}

	private void touch(int action, int x, int y) {
		long now = SystemClock.uptimeMillis();
		MotionEvent event = MotionEvent.obtain(now, now, action, x, y, 0);
		try {
			map.dispatchTouchEvent(event);
		} finally {
			event.recycle();
		}
	}
}
