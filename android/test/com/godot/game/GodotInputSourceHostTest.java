package com.godot.game;

import static com.godot.game.BuiltinKeyboardViewTest.Finger;
import static com.godot.game.BuiltinKeyboardViewTest.finger;
import static com.godot.game.BuiltinKeyboardViewTest.touch;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.hardware.input.InputManager;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import org.godotengine.godot.Godot;
import org.godotengine.godot.GodotLib;
import org.godotengine.godot.input.GodotInputHandler;
import org.godotengine.godot.input.GodotInputSourceBridge;
import org.godotengine.godot.variant.Callable;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.InputDeviceBuilder;
import org.robolectric.shadows.ShadowInputEvent;
import org.robolectric.shadows.ShadowInputManager;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Real patched Java input handlers with native calls observed at the consumer boundary. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, application = Application.class, sdk = 35,
	shadows = {GodotInputSourceHostTest.Engine.class, GodotInputSourceHostTest.NativeInput.class,
		GodotInputSourceHostTest.Signal.class, GodotInputSourceHostTest.Pads.class})
public class GodotInputSourceHostTest {
	private static final ArrayDeque<Runnable> renderQueue = new ArrayDeque<>();
	private static final List<String> buffered = new ArrayList<>();
	private static final List<String> delivered = new ArrayList<>();
	private static final List<Integer> boundaries = new ArrayList<>();
	private static int source;
	private static Thread renderThread;
	private static Activity activity;
	private static InputDevice hardwareDevice;
	private static final SparseArray<InputDevice> pads = new SparseArray<>();
	private ExecutorService renderer;
	private Godot godot;
	private GodotInputHandler input;

	@Before public void setUp() throws Exception {
		renderQueue.clear();
		pads.clear();
		buffered.clear();
		delivered.clear();
		boundaries.clear();
		source = 0;
		activity = Robolectric.buildActivity(Activity.class).setup().get();
		hardwareDevice = InputDeviceBuilder.newBuilder().setId(7).setName("Physical input fixture")
			.setSources(InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_DPAD | InputDevice.SOURCE_MOUSE | InputDevice.SOURCE_TOUCHPAD)
			.setExternal(true).build();
		godot = Shadow.newInstanceOf(Godot.class);
		input = new GodotInputHandler(RuntimeEnvironment.getApplication(), godot);
		renderer = Executors.newSingleThreadExecutor();
		renderer.submit(() -> {
			renderThread = Thread.currentThread();
			GodotInputSourceBridge.bind(godot, 77, true);
		}).get();
		boundaries.clear();
	}

	@After public void tearDown() throws Exception {
		GodotInputHandler.setSwappedGamepadsForLaunch(java.util.Collections.emptySet());
		GodotInputSourceBridge.unbind(godot);
		drain();
		renderer.shutdownNow();
		activity.finish();
	}

	private void drain() throws Exception {
		renderer.submit(() -> {
			while (!renderQueue.isEmpty()) renderQueue.removeFirst().run();
			flush();
		}).get();
	}

	private static void flush() {
		for (String event : buffered) delivered.add(source + ":" + event);
		buffered.clear();
	}

	private static MotionEvent pointer(int action, int eventSource, int tool, int buttons, int device) {
		MotionEvent.PointerProperties property = new MotionEvent.PointerProperties();
		property.id = 0;
		property.toolType = tool;
		MotionEvent.PointerCoords coordinates = new MotionEvent.PointerCoords();
		coordinates.x = 100;
		coordinates.y = 80;
		coordinates.pressure = action == MotionEvent.ACTION_UP ? 0 : 1;
		MotionEvent event = MotionEvent.obtain(10, 10, action, 1,
			new MotionEvent.PointerProperties[] {property}, new MotionEvent.PointerCoords[] {coordinates},
			0, buttons, 1, 1, device, 0, eventSource, 0);
		// Robolectric's InputEvent shadow stores its device separately from deviceId.
		Shadow.<ShadowInputEvent>extract(event).setDevice(device == 7 ? hardwareDevice : null);
		return event;
	}

	private void pointerPair(boolean synthetic) {
		for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
			MotionEvent event = pointer(action, synthetic ? InputDevice.SOURCE_MOUSE : InputDevice.SOURCE_TOUCHSCREEN,
				synthetic ? MotionEvent.TOOL_TYPE_MOUSE : MotionEvent.TOOL_TYPE_FINGER,
				synthetic && action == MotionEvent.ACTION_DOWN ? MotionEvent.BUTTON_SECONDARY : 0, 0);
			try {
				assertTrue(synthetic ? input.onSyntheticTouchMouseEvent(event) : input.onTouchEvent(event));
			} finally {
				event.recycle();
			}
		}
	}

	private void keyPair(int code, int device, int flags, int eventSource) {
		KeyEvent down = new KeyEvent(10, 10, KeyEvent.ACTION_DOWN, code, 0, 0, device, 0, flags, eventSource);
		KeyEvent up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP);
		Shadow.<ShadowInputEvent>extract(down).setDevice(device == 7 ? hardwareDevice : null);
		Shadow.<ShadowInputEvent>extract(up).setDevice(device == 7 ? hardwareDevice : null);
		input.onKeyDown(code, down);
		input.onKeyUp(code, up);
	}

	private void connectPad(int id, int... axes) {
		connectPad(id, "pad-" + id, axes);
	}

	private void connectPad(int id, String descriptor, int... axes) {
		InputDeviceBuilder builder = InputDeviceBuilder.newBuilder().setId(id).setName("Test gamepad").setDescriptor(descriptor)
			.setSources(InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK);
		for (int axis : axes) builder.addMotionRange(axis, InputDevice.SOURCE_JOYSTICK, 0, 1, 0, 0, 0);
		pads.put(id, builder.build());
		input.onInputDeviceAdded(id);
		if (axes.length != 0) movePad(id, new MotionEvent.PointerCoords());
		buffered.clear(); // Ignore connection and initial zero samples.
	}

	private void movePad(int id, MotionEvent.PointerCoords coords) {
		MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
		pointer.id = 0;
		MotionEvent event = MotionEvent.obtain(10, 10, MotionEvent.ACTION_MOVE, 1,
			new MotionEvent.PointerProperties[] {pointer}, new MotionEvent.PointerCoords[] {coords},
			0, 0, 1, 1, id, 0, InputDevice.SOURCE_JOYSTICK, 0);
		try { assertTrue(input.onGenericMotionEvent(event)); } finally { event.recycle(); }
	}

	private void launchWithSavedGamepads() {
		Application context = RuntimeEnvironment.getApplication();
		context.getSystemService(InputManager.class).unregisterInputDeviceListener(input);
		GodotInputHandler.setSwappedGamepadsForLaunch(ExtraSettingsPreferences.swappedGamepads(context));
		input = new GodotInputHandler(context, godot);
	}

	@Test public void swappedFaceButtonsPreserveReleasesRepeatsAndOtherControls() throws Exception {
		ExtraSettingsPreferences.setGamepadSwap(activity, "internal", true);
		launchWithSavedGamepads();
		connectPad(12, "internal");
		connectPad(13, "external");
		KeyEvent down = new KeyEvent(10, 10, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A, 0, 0, 12, 0, 0, InputDevice.SOURCE_GAMEPAD);
		input.onKeyDown(down.getKeyCode(), down);
		input.onKeyDown(down.getKeyCode(), KeyEvent.changeTimeRepeat(down, 20, 1));
		keyPair(KeyEvent.KEYCODE_BUTTON_A, 13, 0, InputDevice.SOURCE_GAMEPAD);
		input.onKeyUp(down.getKeyCode(), KeyEvent.changeAction(down, KeyEvent.ACTION_UP));
		keyPair(KeyEvent.KEYCODE_BUTTON_B, 12, 0, InputDevice.SOURCE_GAMEPAD);
		keyPair(KeyEvent.KEYCODE_BUTTON_X, 12, 0, InputDevice.SOURCE_JOYSTICK);
		keyPair(KeyEvent.KEYCODE_BUTTON_Y, 12, 0, InputDevice.SOURCE_GAMEPAD);
		keyPair(KeyEvent.KEYCODE_DPAD_LEFT, 12, 0, InputDevice.SOURCE_DPAD);
		keyPair(KeyEvent.KEYCODE_BUTTON_R1, 12, 0, InputDevice.SOURCE_GAMEPAD);
		keyPair(KeyEvent.KEYCODE_BUTTON_L2, 12, 0, InputDevice.SOURCE_GAMEPAD);
		assertEquals(List.of("button/0/1/true", "button/1/0/true", "button/1/0/false", "button/0/1/false",
			"button/0/0/true", "button/0/0/false", "button/0/3/true", "button/0/3/false", "button/0/2/true", "button/0/2/false",
			"button/0/13/true", "button/0/13/false", "button/0/10/true", "button/0/10/false", "axis/0/4/1.0", "axis/0/4/0.0"), buffered);
		assertTrue(boundaries.isEmpty());
		buffered.clear();
		keyPair(KeyEvent.KEYCODE_A, 7, 0, InputDevice.SOURCE_KEYBOARD);
		pointerPair(false);
		drain();
		assertEquals(List.of("3:key/29/true", "3:key/29/false", "1:touch/0", "1:touch/1"), delivered);
	}

	@Test public void swapsFollowDescriptorsNotRecycledIdsAndOnlyChangeAtLaunch() {
		ExtraSettingsPreferences.setGamepadSwap(activity, "internal", true);
		launchWithSavedGamepads();
		connectPad(12, "internal");
		ExtraSettingsPreferences.setGamepadSwap(activity, "internal", false);
		input.onInputDeviceRemoved(12);
		connectPad(12, "external");
		connectPad(22, "internal");
		keyPair(KeyEvent.KEYCODE_BUTTON_X, 12, 0, InputDevice.SOURCE_GAMEPAD);
		keyPair(KeyEvent.KEYCODE_BUTTON_X, 22, 0, InputDevice.SOURCE_GAMEPAD);
		assertEquals(List.of("button/0/2/true", "button/0/2/false", "button/1/3/true", "button/1/3/false"), buffered);
		launchWithSavedGamepads();
		connectPad(22, "internal");
		keyPair(KeyEvent.KEYCODE_BUTTON_A, 22, 0, InputDevice.SOURCE_GAMEPAD);
		keyPair(KeyEvent.KEYCODE_BUTTON_X, 22, 0, InputDevice.SOURCE_GAMEPAD);
		assertEquals(List.of("button/0/0/true", "button/0/0/false", "button/0/2/true", "button/0/2/false"), buffered);
	}

	@Test public void analogTriggersKeepPressureAndIgnoreCompanionButtonsAndPedalAliases() {
		connectPad(12, MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
			MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS);
		MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
		coords.setAxisValue(MotionEvent.AXIS_LTRIGGER, 0.75f);
		coords.setAxisValue(MotionEvent.AXIS_RTRIGGER, 1);
		coords.setAxisValue(MotionEvent.AXIS_BRAKE, 0.75f);
		coords.setAxisValue(MotionEvent.AXIS_GAS, 1);
		movePad(12, coords);
		keyPair(KeyEvent.KEYCODE_BUTTON_L2, 12, 0, InputDevice.SOURCE_GAMEPAD);
		keyPair(KeyEvent.KEYCODE_BUTTON_R2, 12, 0, InputDevice.SOURCE_GAMEPAD);
		coords.setAxisValue(MotionEvent.AXIS_Z, -1);
		coords.setAxisValue(MotionEvent.AXIS_RZ, 1);
		movePad(12, coords);
		coords.setAxisValue(MotionEvent.AXIS_LTRIGGER, 0);
		movePad(12, coords);
		coords.setAxisValue(MotionEvent.AXIS_RTRIGGER, 0);
		movePad(12, coords);
		assertEquals(List.of("axis/0/4/0.75", "axis/0/5/1.0", "axis/0/2/-1.0", "axis/0/3/1.0",
			"axis/0/4/0.0", "axis/0/5/0.0"), buffered);
		assertTrue(boundaries.isEmpty());
	}

	@Test public void compactPadsMapTriggersByNameNotBySortedIndexOrPedalOrder() {
		connectPad(20, MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER);
		connectPad(30, MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS);
		MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
		coords.setAxisValue(MotionEvent.AXIS_LTRIGGER, 1);
		coords.setAxisValue(MotionEvent.AXIS_RTRIGGER, 0.75f);
		movePad(20, coords);
		coords.setAxisValue(MotionEvent.AXIS_BRAKE, 1);
		coords.setAxisValue(MotionEvent.AXIS_GAS, 0.75f);
		movePad(30, coords);
		movePad(20, new MotionEvent.PointerCoords());
		movePad(30, new MotionEvent.PointerCoords());
		assertEquals(List.of("axis/0/4/1.0", "axis/0/5/0.75", "axis/1/5/0.75", "axis/1/4/1.0",
			"axis/0/4/0.0", "axis/0/5/0.0", "axis/1/5/0.0", "axis/1/4/0.0"), buffered);
	}

	@Test public void buttonOnlyPadReusesDisconnectedIdWithoutLosingReleaseOrRemappingShare() {
		connectPad(10, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER);
		input.onInputDeviceRemoved(10);
		connectPad(11);
		for (int key : new int[] {KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2}) {
			KeyEvent down = new KeyEvent(10, 10, KeyEvent.ACTION_DOWN, key, 0, 0, 11, 0, 0, InputDevice.SOURCE_GAMEPAD);
			input.onKeyDown(key, down);
			input.onKeyDown(key, KeyEvent.changeTimeRepeat(down, 20, 1));
			input.onKeyUp(key, KeyEvent.changeAction(down, KeyEvent.ACTION_UP));
		}
		keyPair(KeyEvent.KEYCODE_MEDIA_RECORD, 11, 0, InputDevice.SOURCE_GAMEPAD);
		keyPair(KeyEvent.KEYCODE_BUTTON_R1, 11, 0, InputDevice.SOURCE_GAMEPAD);
		assertEquals(List.of("axis/0/4/1.0", "axis/0/4/0.0", "axis/0/5/1.0", "axis/0/5/0.0",
			"button/0/15/true", "button/0/15/false", "button/0/10/true", "button/0/10/false"), buffered);
		assertTrue(boundaries.isEmpty());
	}

	@Test public void originalHandlersCarryTouchMouseKeyboardAndSyntheticProvenanceInOrder() throws Exception {
		pointerPair(false);
		MotionEvent hover = pointer(MotionEvent.ACTION_HOVER_MOVE, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 0, 7);
		try { assertTrue(input.onGenericMotionEvent(hover)); } finally { hover.recycle(); }
		keyPair(KeyEvent.KEYCODE_A, 7, 0, InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_DPAD);
		pointerPair(true);
		keyPair(KeyEvent.KEYCODE_B, -1, 0, InputDevice.SOURCE_KEYBOARD);
		assertTrue("JNI must wait for the render-thread source boundary", buffered.isEmpty());
		drain();
		assertEquals(List.of("1:touch/0", "1:touch/1", "2:mouse/7/0", "3:key/29/true", "3:key/29/false",
			"1:mouse/0/2", "1:mouse/1/0", "4:key/30/true", "4:key/30/false"), delivered);
		assertEquals(List.of(1, 2, 3, 1, 4), boundaries);
	}

	@Test public void realTouchpadFingerUsesHardwareWhileMissingDevicesStayVirtualAndSyntheticStaysTouch() throws Exception {
		MotionEvent touchpad = pointer(MotionEvent.ACTION_HOVER_MOVE, InputDevice.SOURCE_TOUCHPAD, MotionEvent.TOOL_TYPE_FINGER, 0, 7);
		MotionEvent unknownMouse = pointer(MotionEvent.ACTION_HOVER_MOVE, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 0, 99);
		MotionEvent synthetic = pointer(MotionEvent.ACTION_HOVER_MOVE, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_FINGER, 0, 0);
		try {
			assertTrue(input.onGenericMotionEvent(touchpad));
			assertTrue(input.onGenericMotionEvent(unknownMouse));
			assertTrue(input.onSyntheticTouchMouseEvent(synthetic));
		} finally {
			touchpad.recycle();
			unknownMouse.recycle();
			synthetic.recycle();
		}
		drain();
		assertEquals(List.of("2:mouse/7/0", "4:mouse/7/0", "1:mouse/7/0"), delivered);
		assertEquals(List.of(2, 4, 1), boundaries);
	}

	@Test public void pluginResumeAndFocusEpochsRejectInputQueuedBeforePauseWithoutAnotherReady() throws Exception {
		GodotInputSourceHost plugin = new GodotInputSourceHost(godot);
		assertEquals("GodotInputSourceHost", plugin.getPluginName());
		assertEquals("android_input_source", plugin.getPluginSignals().iterator().next().getName());
		plugin.onMainResume();
		plugin.onWindowFocusChanged(true);
		renderer.submit(() -> plugin.bindInputSource(77)).get();
		drain();
		boundaries.clear();
		MotionEvent old = pointer(MotionEvent.ACTION_DOWN, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 1, 7);
		try { input.onGenericMotionEvent(old); } finally { old.recycle(); }
		plugin.onMainPause();
		plugin.onMainResume();
		plugin.onWindowFocusChanged(true);
		keyPair(KeyEvent.KEYCODE_A, 7, 0, InputDevice.SOURCE_KEYBOARD);
		drain();
		assertEquals(List.of("3:key/29/true", "3:key/29/false"), delivered);
		assertEquals(List.of(0, 3), boundaries);
		delivered.clear();
		boundaries.clear();
		keyPair(KeyEvent.KEYCODE_B, 7, 0, InputDevice.SOURCE_KEYBOARD);
		plugin.onWindowFocusChanged(false);
		plugin.onWindowFocusChanged(true);
		drain();
		assertTrue("focus-lost queue must not reach the new session", delivered.isEmpty());
		assertEquals(List.of(0), boundaries);
		plugin.onMainDestroy();
	}

	@Test public void imeVolumeBackAndBuiltInKeysRemainVirtualOnTheOriginalKeyRoute() throws Exception {
		keyPair(KeyEvent.KEYCODE_A, 7, KeyEvent.FLAG_SOFT_KEYBOARD, InputDevice.SOURCE_KEYBOARD);
		keyPair(KeyEvent.KEYCODE_B, -1, 0, InputDevice.SOURCE_KEYBOARD);
		keyPair(KeyEvent.KEYCODE_BACK, 7, 0, InputDevice.SOURCE_KEYBOARD);
		keyPair(KeyEvent.KEYCODE_VOLUME_UP, 7, 0, InputDevice.SOURCE_KEYBOARD);
		drain();
		assertEquals(List.of(4), boundaries);
		assertEquals(8, delivered.size());
		for (String event : delivered) assertTrue(event, event.startsWith("4:key/"));
	}

	private BuiltinKeyboardView openPanel(GodotApp shell, BuiltinKeyboardController keyboard) {
		shell.setContentView(new FrameLayout(shell));
		keyboard.onSelectBuiltinTab();
		ViewGroup content = shell.findViewById(android.R.id.content);
		BuiltinKeyboardView panel = (BuiltinKeyboardView) content.getChildAt(content.getChildCount() - 1);
		BuiltinKeyboardViewTest.layoutPanel(panel, 1600, 1000);
		return panel;
	}

	private void tap(BuiltinKeyboardView panel, Finger finger) {
		touch(panel, MotionEvent.ACTION_DOWN, 0, finger);
		touch(panel, MotionEvent.ACTION_UP, 0, finger);
	}

	@Test public void lockedAltAndOneShotCtrlReachNativeAsVirtualPhysicalKeys() throws Exception {
		GodotApp shell = Robolectric.buildActivity(GodotApp.class).get();
		BuiltinKeyboardController keyboard = new BuiltinKeyboardController(shell, () -> input);
		BuiltinKeyboardView panel = openPanel(shell, keyboard);
		Finger alt = finger(panel, 4, 4, 1);
		tap(panel, alt);
		tap(panel, alt);
		for (int digit = 1; digit <= 5; digit++) tap(panel, finger(panel, 1, 0, digit));
		tap(panel, alt);
		tap(panel, finger(panel, 2, 4, 0)); // Ctrl+C, then plain C.
		tap(panel, finger(panel, 1, 3, 3));
		tap(panel, finger(panel, 1, 3, 3));
		keyboard.onPause();
		drain();
		assertEquals(List.of("4:key/57/true",
			"4:key/8/true", "4:key/8/false", "4:key/9/true", "4:key/9/false",
			"4:key/10/true", "4:key/10/false", "4:key/11/true", "4:key/11/false",
			"4:key/12/true", "4:key/12/false", "4:key/57/false",
			"4:key/113/true", "4:key/31/true", "4:key/31/false", "4:key/113/false",
			"4:key/31/true", "4:key/31/false"), delivered);
	}

	@Test public void switchingClosingAndPausingReleaseChordTargetsBeforeModifiers() throws Exception {
		GodotApp shell = Robolectric.buildActivity(GodotApp.class).get();
		BuiltinKeyboardController keyboard = new BuiltinKeyboardController(shell, () -> input);
		BuiltinKeyboardView panel = openPanel(shell, keyboard);
		Finger win = finger(panel, 5, 4, 2);
		Finger one = finger(panel, 2, 0, 1);
		touch(panel, MotionEvent.ACTION_DOWN, 0, win);
		touch(panel, MotionEvent.ACTION_POINTER_DOWN, 1, win, one);
		keyboard.onSelectSystemTab();
		keyboard.onSelectBuiltinTab();
		tap(panel, finger(panel, 4, 3, 11)); // Right Shift.
		keyboard.onCloseKeyboard();
		keyboard.onSelectBuiltinTab();
		tap(panel, finger(panel, 7, 4, 1));
		keyboard.onPause();
		drain();
		assertEquals(List.of("4:key/117/true", "4:key/8/true", "4:key/8/false", "4:key/117/false",
			"4:key/60/true", "4:key/60/false", "4:key/57/true", "4:key/57/false"), delivered);
	}

	@Test public void focusEpochBalancesHeldKeysBeforeTheNextPlainKey() throws Exception {
		GodotApp shell = Robolectric.buildActivity(GodotApp.class).get();
		GodotInputSourceHost plugin = shell.getHostPlugins(godot).stream()
			.filter(GodotInputSourceHost.class::isInstance).map(GodotInputSourceHost.class::cast).findFirst().get();
		plugin.onMainResume();
		plugin.onWindowFocusChanged(true);
		renderer.submit(() -> plugin.bindInputSource(77)).get();
		BuiltinKeyboardController keyboard = new BuiltinKeyboardController(shell, () -> input);
		BuiltinKeyboardView panel = openPanel(shell, keyboard);
		Finger alt = finger(panel, 5, 4, 1);
		Finger one = finger(panel, 2, 0, 1);
		touch(panel, MotionEvent.ACTION_DOWN, 0, alt);
		touch(panel, MotionEvent.ACTION_POINTER_DOWN, 1, alt, one);
		drain();
		assertEquals(List.of("4:key/57/true", "4:key/8/true"), delivered);
		plugin.onWindowFocusChanged(false);
		keyboard.onWindowFocusChanged(false);
		assertEquals(0, keyboard.getState().metaState());
		plugin.onWindowFocusChanged(true);
		keyboard.onWindowFocusChanged(true);
		tap(panel, one);
		drain();
		assertEquals(List.of("4:key/57/true", "4:key/8/true", "4:key/8/false", "4:key/57/false",
			"4:key/8/true", "4:key/8/false"), delivered);
		keyboard.onPause();
		plugin.onMainDestroy();
	}

	@Implements(InputManager.class)
	public static class Pads extends ShadowInputManager {
		@Implementation protected InputDevice getInputDevice(int id) { return pads.get(id); }
	}

	@Implements(value = Godot.class, isInAndroidSdk = false)
	public static class Engine {
		@Implementation protected void runOnRenderThread(Runnable action) { renderQueue.addLast(action); }
		@Implementation protected Activity getActivity() { return activity; }
	}

	@Implements(value = GodotLib.class, isInAndroidSdk = false)
	public static class NativeInput {
		@Implementation protected static boolean shouldDispatchInputToRenderThread() { return false; }
		@Implementation protected static void joyconnectionchanged(int device, boolean connected, String name) {
			buffered.add("connected/" + device + "/" + connected);
		}
		@Implementation protected static void joybutton(int device, int button, boolean pressed) {
			buffered.add("button/" + device + "/" + button + "/" + pressed);
		}
		@Implementation protected static void joyaxis(int device, int axis, float value) {
			buffered.add("axis/" + device + "/" + axis + "/" + value);
		}
		@Implementation protected static void dispatchMouseEvent(int action, int buttons, float x, float y, float dx, float dy,
				boolean doubleTap, boolean relative, float pressure, float tiltX, float tiltY) {
			assertEquals(renderThread, Thread.currentThread());
			buffered.add("mouse/" + action + "/" + buttons);
		}
		@Implementation protected static void dispatchTouchEvent(int action, int pointer, int count, float[] positions, boolean doubleTap) {
			assertEquals(renderThread, Thread.currentThread());
			buffered.add("touch/" + action);
		}
		@Implementation protected static void key(int code, int unicode, int label, boolean pressed, boolean echo) {
			assertEquals(renderThread, Thread.currentThread());
			buffered.add("key/" + code + "/" + pressed);
		}
	}

	@Implements(value = Callable.class, isInAndroidSdk = false)
	public static class Signal {
		@Implementation protected static Object call(long objectId, String method, Object... arguments) {
			assertEquals(77, objectId);
			assertEquals("emit_signal", method);
			assertEquals("android_input_source", arguments[0]);
			assertEquals(renderThread, Thread.currentThread());
			flush();
			source = (Integer) arguments[1];
			boundaries.add(source);
			return null;
		}
	}

}
