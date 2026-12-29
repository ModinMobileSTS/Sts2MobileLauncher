package com.godot.game;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.graphics.Region;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

import org.json.JSONObject;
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
@Config(manifest = Config.NONE, application = Application.class, sdk = 35, qualifiers = "en-rUS-w900dp-h480dp-land-mdpi",
	shadows = AndroidLinuxTestShadow.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class FloatingOverlayPositionTest {
	private ActivityController<Activity> window;

	@Before public void attach() {
		window = Robolectric.buildActivity(Activity.class).setup();
		window.get().setContentView(new FrameLayout(window.get()));
	}

	@After public void detach() {
		window.close();
	}

	@Test public void mouseRemainsVisibleThroughoutDrag() {
		FloatingMouseOverlayView overlay = new FloatingMouseOverlayView(window.get(), () -> fail("Drag toggled mouse mode"));
		overlay.attach();
		try {
			checkDrag(overlay, false);
		} finally {
			overlay.detach();
		}
	}

	@Test public void keyboardRemainsVisibleThroughoutDrag() {
		FloatingKeyboardOverlayView overlay = new FloatingKeyboardOverlayView(window.get(), () -> fail("Drag opened keyboard"));
		overlay.attach();
		try {
			checkDrag(overlay, false);
		} finally {
			overlay.detach();
		}
	}

	@Test public void quickPanelRemainsVisibleWhileDraggingAndAfterSnapping() throws Exception {
		// Use the actual drawer without running Godot's native onCreate. Attach
		// its root to a live window so Android runs normal layout traversals.
		GodotApp game = Robolectric.buildActivity(GodotApp.class).get();
		game.setContentView(new FrameLayout(game));
		new ExtraSettingsRepository(game).saveSettingsJson(new JSONObject()
			.put(ExtraSettingsRepository.KEY_IN_GAME_OVERLAY_ENABLED, true));
		InGameOverlayController controller = new InGameOverlayController(game);
		try {
			controller.onResume(GameHostSettings.read(game));
			ViewGroup content = game.findViewById(android.R.id.content);
			FrameLayout root = (FrameLayout) content.getChildAt(content.getChildCount() - 1);
			content.removeView(root);
			window.get().setContentView(root);
			checkDrag(root, true);
		} finally {
			controller.detach();
		}
	}

	private static void checkDrag(FrameLayout overlay, boolean snaps) {
		settle();
		View button = overlay.getChildAt(0);
		int oldX = Math.round(button.getX() + button.getWidth() / 2f);
		int oldY = Math.round(button.getY() + button.getHeight() / 2f);
		int x = overlay.getWidth() / 3;
		int y = overlay.getHeight() * 2 / 3;

		// A SurfaceView punches a hole covering its bounds. Android subtracts
		// siblings from it after layout, not on every property invalidation.
		Region hole = new Region();
		int[] origin = new int[2];
		ViewTreeObserver.OnGlobalLayoutListener collect = () -> {
			overlay.getLocationInWindow(origin);
			hole.set(origin[0], origin[1], origin[0] + overlay.getWidth(), origin[1] + overlay.getHeight());
			overlay.gatherTransparentRegion(hole);
			hole.translate(-origin[0], -origin[1]);
		};
		collect.onGlobalLayout();
		overlay.getViewTreeObserver().addOnGlobalLayoutListener(collect);
		try {
			assertFalse(hole.contains(oldX, oldY));
			assertTrue(hole.contains(x, y));
			dispatch(overlay, MotionEvent.ACTION_DOWN, oldX, oldY);
			dispatch(overlay, MotionEvent.ACTION_MOVE, x, y);
			settle();
			assertFalse("Game must not cover the dragged button", hole.contains(x, y));
			assertTrue("Old position must expose the game", hole.contains(oldX, oldY));
			dispatch(overlay, MotionEvent.ACTION_UP, x, y);
			settle();
			int finalX = Math.round(button.getX() + button.getWidth() / 2f);
			assertEquals(snaps, finalX < x / 2);
			assertFalse("Button must stay visible after release", hole.contains(finalX, y));
			assertEquals(snaps, hole.contains(x, y));
		} finally {
			overlay.getViewTreeObserver().removeOnGlobalLayoutListener(collect);
		}
	}

	private static void settle() {
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80));
	}

	private static void dispatch(View view, int action, int x, int y) {
		MotionEvent event = MotionEvent.obtain(0, 0, action, x, y, 0);
		try {
			assertTrue(view.dispatchTouchEvent(event));
		} finally {
			event.recycle();
		}
	}
}
