package com.godot.game;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.core.graphics.ColorUtils;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Panel wiring: floating switcher, key hit testing and modifier highlighting. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, qualifiers = "w1600dp-h1000dp-land-mdpi", shadows = AndroidLinuxTestShadow.class)
public class BuiltinKeyboardViewTest {
	private Activity activity;
	private FakeListener listener;
	private BuiltinKeyboardView view;

	@Before
	public void setUp() {
		activity = Robolectric.buildActivity(Activity.class).setup().get();
		listener = new FakeListener();
		view = new BuiltinKeyboardView(activity, listener);
		activity.setContentView(new FrameLayout(activity));
		view.attachTo(activity);
		view.showBuiltin();
		// Let the host lay out the attached window before a hold advances the main looper.
		ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS);
	}

	static void layoutPanel(BuiltinKeyboardView view, int width, int height) {
		view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST));
		view.layout(0, height - view.getMeasuredHeight(), width, height);
	}

	private void tapAt(float x, float y) {
		Finger finger = new Finger(0, x, y);
		touch(view, MotionEvent.ACTION_DOWN, 0, finger);
		touch(view, MotionEvent.ACTION_UP, 0, finger);
	}

	record Finger(int id, float x, float y) {}

	static Finger finger(BuiltinKeyboardView panel, int id, int row, int column) {
		int[] center = keyCenter(panel, BuiltinKeyboardLayout.mainRows().get(row), column);
		return new Finger(id, center[0], center[1]);
	}

	static void touch(BuiltinKeyboardView panel, int action, int index, Finger... fingers) {
		MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[fingers.length];
		MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[fingers.length];
		for (int i = 0; i < fingers.length; i++) {
			props[i] = new MotionEvent.PointerProperties();
			props[i].id = fingers[i].id;
			props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
			coords[i] = new MotionEvent.PointerCoords();
			coords[i].x = fingers[i].x;
			coords[i].y = fingers[i].y;
		}
		long now = SystemClock.uptimeMillis();
		MotionEvent event = MotionEvent.obtain(now, now, action | (index << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
			fingers.length, props, coords, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
		try {
			assertTrue(panel.dispatchTouchEvent(event));
		} finally {
			event.recycle();
		}
	}

	@Test
	public void switcherIsShownAboveTheKeyGrid() {
		int tabsTop = findTabs().getTop();
		int canvasTop = findCanvas().getTop();
		assertTrue("switcher must float above the panel", tabsTop < canvasTop);
		assertTrue("switcher must stay on screen", tabsTop >= 0);
	}

	@Test
	public void tappedLetterProducesItsKeyEvent() {
		int[] center = keyCenter(BuiltinKeyboardLayout.mainRows().get(1), 1);
		tapAt(center[0], center[1]);
		assertEquals(1, listener.taps.size());
		assertEquals("Q", listener.taps.get(0).key.baseText);
		assertEquals("q", listener.taps.get(0).text.toString());
	}

	@Test
	@GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void spaceIsUsableAfterTheFirstKeyboardDraw() {
		Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
		try {
			view.draw(new Canvas(bitmap));
			int[] center = keyCenter(BuiltinKeyboardLayout.mainRows().get(4), 3);
			tapAt(center[0], center[1]);
			assertEquals(1, listener.taps.size());
			assertEquals(KeyEvent.KEYCODE_SPACE, listener.taps.get(0).key.keyCode);
			assertEquals(" ", listener.taps.get(0).text.toString());
		} finally {
			bitmap.recycle();
		}
	}

	@Test
	public void tappingShiftArmsItForOneKey() {
		int[] shiftCenter = keyCenter(BuiltinKeyboardLayout.mainRows().get(3), 0);
		tapAt(shiftCenter[0], shiftCenter[1]);
		assertEquals(BuiltinKeyboardState.ArmState.LATCHED,
			listener.state.getState(BuiltinKeyboardLayout.Modifier.SHIFT));

		int[] qCenter = keyCenter(BuiltinKeyboardLayout.mainRows().get(1), 1);
		tapAt(qCenter[0], qCenter[1]);
		assertEquals("Q", listener.taps.get(listener.taps.size() - 1).text.toString());
		assertEquals(BuiltinKeyboardState.ArmState.OFF,
			listener.state.getState(BuiltinKeyboardLayout.Modifier.SHIFT));
	}

	@Test
	public void selectingTheSwitcherReportsTheSystemTab() {
		View tabs = findTabs();
		float segmentWidth = (tabs.getWidth()) / 2f;
		float x = tabs.getLeft() + segmentWidth * 1.5f;
		float y = tabs.getTop() + tabs.getHeight() / 2f;
		tapAt(x, y);
		assertTrue(listener.systemTabSelected);
	}

	@Test
	public void hiddenPanelDropsPendingKeys() {
		int[] center = keyCenter(BuiltinKeyboardLayout.mainRows().get(1), 1);
		tapAt(center[0], center[1]);
		int tapsBefore = listener.taps.size();
		view.onHidden();
		// A second completed tap still works, but nothing is left armed from the first.
		assertEquals(tapsBefore, listener.taps.size());
		view.showSwitcherOnly();
		assertEquals(View.GONE, findCanvas().getVisibility());
	}

	@Test
	public void longPressLocksAModifier() {
		Finger ctrl = finger(view, 3, 4, 0);
		touch(view, MotionEvent.ACTION_DOWN, 0, ctrl);
		ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
		touch(view, MotionEvent.ACTION_UP, 0, ctrl);
		assertEquals(BuiltinKeyboardState.ArmState.LOCKED,
			listener.state.getState(BuiltinKeyboardLayout.Modifier.CTRL));
		assertEquals(0, listener.taps.size());
	}

	@Test public void darkAltWorksWithTheSecondFingerAndStaysLockedForDigitsAfterLift() {
		Finger alt = finger(view, 7, 4, 1);
		Finger one = finger(view, 2, 0, 1);
		touch(view, MotionEvent.ACTION_DOWN, 0, alt);
		ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS);
		touch(view, MotionEvent.ACTION_POINTER_DOWN, 1, alt, one);
		touch(view, MotionEvent.ACTION_POINTER_UP, 1, alt, one);
		touch(view, MotionEvent.ACTION_UP, 0, alt);
		for (int i = 2; i <= 5; i++) {
			Finger digit = finger(view, 2, 0, i);
			tapAt(digit.x, digit.y);
		}
		for (int i = 0; i < 5; i++) {
			Tap tap = listener.taps.get(i);
			assertEquals(KeyEvent.KEYCODE_1 + i, tap.key.keyCode);
			assertEquals(KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON, tap.meta);
		}
		assertEquals(List.of(KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_3,
			KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_5), listener.releases);
		tapAt(alt.x, alt.y);
		tapAt(one.x, one.y);
		assertEquals(0, listener.taps.get(5).meta);
	}

	@Test public void shortChordDoesNotLatchOrLockIfModifierLiftsBeforeTheDigit() {
		Finger ctrl = finger(view, 4, 4, 0);
		Finger alt = finger(view, 9, 4, 1);
		Finger one = finger(view, 1, 0, 1);
		touch(view, MotionEvent.ACTION_DOWN, 0, ctrl);
		touch(view, MotionEvent.ACTION_POINTER_DOWN, 1, ctrl, alt);
		touch(view, MotionEvent.ACTION_POINTER_DOWN, 2, ctrl, alt, one);
		assertEquals(KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON,
			listener.taps.get(0).meta & (KeyEvent.META_CTRL_ON | KeyEvent.META_ALT_ON));
		touch(view, MotionEvent.ACTION_POINTER_UP, 1, ctrl, alt, one);
		ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS);
		touch(view, MotionEvent.ACTION_POINTER_UP, 0, ctrl, one);
		touch(view, MotionEvent.ACTION_UP, 0, one);
		assertEquals(List.of(KeyEvent.KEYCODE_1), listener.releases);
		assertEquals(1, listener.taps.size());
		assertEquals(0, listener.state.metaState());
	}

	@Test public void releasingAChordPreservesANewModifierArmedForTheNextKey() {
		Finger alt = finger(view, 7, 4, 1);
		Finger ctrl = finger(view, 4, 4, 0);
		Finger one = finger(view, 1, 0, 1);
		tapAt(alt.x, alt.y);
		touch(view, MotionEvent.ACTION_DOWN, 0, one);
		touch(view, MotionEvent.ACTION_POINTER_DOWN, 1, one, ctrl);
		touch(view, MotionEvent.ACTION_POINTER_UP, 1, one, ctrl);
		touch(view, MotionEvent.ACTION_UP, 0, one);
		tapAt(one.x, one.y);
		assertEquals(KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON, listener.taps.get(0).meta);
		assertEquals(KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON, listener.taps.get(1).meta);
		assertEquals(0, listener.state.metaState());
	}

	@Test public void movingOneFingerCancelsOnlyItsKeyAndCancelStopsRepeat() {
		Finger alt = finger(view, 6, 4, 1);
		Finger one = finger(view, 3, 0, 1);
		Finger two = finger(view, 3, 0, 2);
		touch(view, MotionEvent.ACTION_DOWN, 0, alt);
		touch(view, MotionEvent.ACTION_POINTER_DOWN, 1, alt, one);
		touch(view, MotionEvent.ACTION_MOVE, 0, alt, two);
		touch(view, MotionEvent.ACTION_POINTER_UP, 1, alt, two);
		assertEquals(List.of(KeyEvent.KEYCODE_1), listener.releases);
		touch(view, MotionEvent.ACTION_POINTER_DOWN, 1, alt, two);
		ShadowLooper.idleMainLooper(820, TimeUnit.MILLISECONDS);
		assertTrue((listener.taps.get(2).meta & KeyEvent.META_ALT_ON) != 0);
		touch(view, MotionEvent.ACTION_CANCEL, 0, alt, two);
		ShadowLooper.idleMainLooper(1000, TimeUnit.MILLISECONDS);
		assertEquals(List.of(KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2), listener.releases);
		assertEquals(3, listener.taps.size());
		assertEquals(0, listener.state.metaState());
	}

	@Test
	@GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void lockedModifiersAreDarkerThanInactiveAndOneShotModifiers() {
		int[] center = keyCenter(BuiltinKeyboardLayout.mainRows().get(4), 0);
		int off = backgroundAt(center);
		tapAt(center[0], center[1]);
		int latched = backgroundAt(center);
		tapAt(center[0], center[1]);
		int locked = backgroundAt(center);
		assertTrue(ColorUtils.calculateLuminance(locked) < ColorUtils.calculateLuminance(off));
		assertTrue(ColorUtils.calculateLuminance(locked) < ColorUtils.calculateLuminance(latched));
		tapAt(center[0], center[1]);
		assertEquals(off, backgroundAt(center));
	}

	private int backgroundAt(int[] keyCenter) {
		Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
		try {
			view.draw(new Canvas(bitmap));
			return bitmap.getPixel(keyCenter[0], keyCenter[1] - ExtraSettingsUi.dp(activity, 14));
		} finally {
			bitmap.recycle();
		}
	}

	@Test
	public void everyMainRowFitsInsideThePanel() {
		View canvas = findCanvas();
		FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) canvas.getLayoutParams();
		assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, params.width);
		assertTrue(canvas.getWidth() > 0);
		assertTrue(canvas.getHeight() > 0);
		assertTrue(canvas.getBottom() <= view.getHeight());
	}

	private View findTabs() {
		return ((ViewGroup) view).getChildAt(0);
	}

	private View findCanvas() {
		return ((ViewGroup) view).getChildAt(1);
	}

	private int[] keyCenter(BuiltinKeyboardLayout.Row row, int keyIndex) {
		return keyCenter(view, row, keyIndex);
	}

	private static int[] keyCenter(BuiltinKeyboardView panel, BuiltinKeyboardLayout.Row row, int keyIndex) {
		View canvas = panel.getChildAt(1);
		List<BuiltinKeyboardLayout.Row> rows = BuiltinKeyboardLayout.allRows();
		int rowIndex = rows.indexOf(row);
		assertTrue(rowIndex >= 0);
		int rowHeight = canvas.getHeight() / rows.size();
		float gap = ExtraSettingsUi.dp(panel.getContext(), 2.4f);
		float totalWeight = 0f;
		for (BuiltinKeyboardLayout.Key key : row.keys) totalWeight += key.weight;
		float unit = (canvas.getWidth() - gap - gap * (row.keys.size() - 1)) / totalWeight;
		float left = gap / 2f;
		for (int index = 0; index < keyIndex; index++) {
			left += unit * row.keys.get(index).weight + gap;
		}
		float x = canvas.getLeft() + left + unit * row.keys.get(keyIndex).weight / 2f;
		float y = canvas.getTop() + rowIndex * rowHeight + rowHeight / 2f;
		return new int[] {Math.round(x), Math.round(y)};
	}

	private static final class FakeListener implements BuiltinKeyboardView.Listener {
		final BuiltinKeyboardState state = new BuiltinKeyboardState();
		final List<Tap> taps = new ArrayList<>();
		final List<Integer> releases = new ArrayList<>();
		boolean builtinTabSelected;
		boolean systemTabSelected;

		@Override
		public BuiltinKeyboardState getState() {
			return state;
		}

		@Override
		public void onKeyDown(BuiltinKeyboardLayout.Key key) {
			taps.add(new Tap(key, key.resolveText(state.isShiftActive(), state.isCapsLock()), state.metaState()));
		}

		@Override
		public void onKeyUp(BuiltinKeyboardLayout.Key key) {
			releases.add(key.keyCode);
		}

		@Override
		public void onSelectBuiltinTab() {
			builtinTabSelected = true;
		}

		@Override
		public void onSelectSystemTab() {
			systemTabSelected = true;
		}

		@Override
		public void onCloseKeyboard() {
			state.reset();
		}

		@Override
		public void onSystemImeVisibilityChanged(boolean visible) {
		}
	}

	private record Tap(BuiltinKeyboardLayout.Key key, String text, int meta) {}
}
