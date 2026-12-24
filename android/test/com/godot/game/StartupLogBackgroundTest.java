package com.godot.game;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Looper;
import android.widget.FrameLayout;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;

import java.time.Duration;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class StartupLogBackgroundTest {
	private ActivityController<Activity> activity;
	private FrameLayout host;
	private StartupLogBackground background;

	@Before public void attach() {
		activity = Robolectric.buildActivity(Activity.class).setup();
		host = new FrameLayout(activity.get());
		activity.get().setContentView(host);
		background = new StartupLogBackground(activity.get());
		host.addView(background);
	}

	@After public void detach() {
		activity.close();
	}

	@Test public void burstKeepsNewestAtBottomAndFadesOlderRowsOut() {
		for (int i = 0; i < 300; i++) background.accept("D Godot WWWWWWWWWWWWWWWWWWW\n");
		background.accept("W Godot WWWWWWWWWWWWWWWWWWW\n");
		background.accept("E Godot " + "W".repeat(4000) + "\n");
		assertEquals(0, peak(draw(), 0, 296));
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
		Bitmap frame = draw();
		int bottom = peak(frame, 274, 296);
		assertTrue(Color.red(bottom) > Color.green(bottom));
		assertTrue(Color.alpha(bottom) >= 60 && Color.alpha(bottom) <= 78);
		int warning = peak(frame, 260, 274);
		assertTrue(Color.green(warning) > Color.blue(warning));
		int middle = peak(frame, 134, 162);
		assertTrue(Color.blue(middle) > Color.red(middle));
		assertTrue(Color.alpha(middle) > 0 && Color.alpha(middle) < Color.alpha(bottom));
		assertEquals(0, peak(frame, 0, 22));
		assertTrue(Color.alpha(frame.getPixel(0, 283)) == 0);
	}

	@Test public void newLinesPushOldOnesUpAndDetachDropsPendingBatch() {
		background.accept("E DOTNET error\n");
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
		assertTrue(peak(draw(), 274, 296) != 0);
		background.accept("D Godot next\n");
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
		Bitmap frame = draw();
		int older = peak(frame, 260, 274);
		int newer = peak(frame, 274, 296);
		assertTrue(Color.red(older) > Color.blue(older));
		assertTrue(Color.blue(newer) > Color.red(newer));
		background.accept("I DOTNET pending\n");
		host.removeView(background);
		background.accept("I DOTNET late delivery\n");
		host.addView(background);
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
		assertEquals(0, peak(draw(), 0, 296));
	}

	private Bitmap draw() {
		background.layout(0, 0, 240, 296);
		Bitmap bitmap = Bitmap.createBitmap(240, 296, Bitmap.Config.ARGB_8888);
		background.draw(new Canvas(bitmap));
		return bitmap;
	}

	private static int peak(Bitmap bitmap, int startY, int endY) {
		int best = 0;
		for (int y = startY; y < endY; y++) {
			for (int x = 0; x < 140; x++) {
				int pixel = bitmap.getPixel(x, y);
				if (Color.alpha(pixel) > Color.alpha(best)) best = pixel;
			}
		}
		return best;
	}
}
