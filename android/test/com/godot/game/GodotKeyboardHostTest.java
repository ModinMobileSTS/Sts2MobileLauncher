package com.godot.game;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.setField;
import static org.robolectric.util.ReflectionHelpers.setStaticField;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Looper;
import android.text.InputFilter;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;

import org.godotengine.godot.Godot;
import org.godotengine.godot.GodotIO;
import org.godotengine.godot.GodotRenderView;
import org.godotengine.godot.input.GodotEditText;
import org.godotengine.godot.input.GodotEditText.VirtualKeyboardType;
import org.godotengine.godot.input.GodotInputHandler;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Drive the staged JNI entry and observe requests before the proxy can take focus. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, application = Application.class, sdk = 35, shadows = GodotKeyboardHostTest.Engine.class)
public class GodotKeyboardHostTest {
	private static final VirtualKeyboardType EMAIL = VirtualKeyboardType.KEYBOARD_TYPE_EMAIL_ADDRESS;
	private static final Show FIELD = new Show("a@b.test", EMAIL, 23, 1, 4);
	private Shell activity;
	private GodotIO io;
	private ProxyEdit edit;
	private BuiltinKeyboardController controller;
	private GodotKeyboardHost host;

	public static class Shell extends GodotApp {
		Godot engine;
		@Override public Godot getGodot() { return engine; }
	}

	@Implements(value = Godot.class, isInAndroidSdk = false)
	public static class Engine {
		Activity activity;
		GodotRenderView render;
		GodotInputHandler input;
		GodotIO io;
		public GodotInputHandler getInputHandler() { return input; }
		@Implementation protected Context getContext() { return activity; }
		@Implementation protected Activity getActivity() { return activity; }
		@Implementation protected boolean isInitialized() { return true; }
		@Implementation protected GodotRenderView getRenderView() { return render; }
		@Implementation protected GodotIO getIo() { return io; }
	}

	private record Show(String text, VirtualKeyboardType type, int limit, int start, int end) {}

	private static final class ProxyEdit extends GodotEditText {
		final List<Show> shows = new ArrayList<>();
		int hides;
		ProxyEdit(Activity activity) { super(activity); }
		@Override public boolean hasHardwareKeyboard() { return false; }
		@Override public void showKeyboard(String text, VirtualKeyboardType type, int limit, int start, int end) {
			shows.add(new Show(text, type, limit, start, end));
		}
		@Override public void hideKeyboard() { hides++; }
	}

	@Before public void setUp() throws Exception {
		activity = Robolectric.buildActivity(Shell.class).get();
		activity.engine = Shadow.newInstanceOf(Godot.class);
		Engine engine = Shadow.extract(activity.engine);
		engine.activity = activity;
		engine.input = new GodotInputHandler(activity, activity.engine);
		engine.render = ReflectionHelpers.createDelegatingProxy(GodotRenderView.class, engine);
		engine.io = io = ReflectionHelpers.callConstructor(GodotIO.class,
			ReflectionHelpers.ClassParameter.from(Godot.class, activity.engine));
		edit = new ProxyEdit(activity);
		activity.setContentView(edit);
		io.setEdit(edit);
		activity.getHostPlugins(activity.engine);
		setStaticField(GodotApp.class, "currentInstance", activity);
		setStaticField(GodotApp.class, "currentResumed", true);
		setStaticField(GodotApp.class, "currentWindowFocused", true);
		host = GodotApp.currentKeyboardHost();
	}

	private void configure(boolean blocked, boolean peripheral, boolean builtin) throws Exception {
		new ExtraSettingsRepository(activity).saveSettingsJson(new JSONObject()
			.put(ExtraSettingsRepository.KEY_BLOCK_AUTOMATIC_KEYBOARD, blocked)
			.put(ExtraSettingsRepository.KEY_VOLUME_UP_SOFT_KEYBOARD, true)
			.put(ExtraSettingsRepository.KEY_BUILTIN_FULL_KEYBOARD, builtin));
		setField(activity, "peripheralInput", peripheral);
		if (!peripheral) {
			controller = new BuiltinKeyboardController(activity);
			setField(activity, "builtinKeyboardController", controller);
			controller.onResume(GameHostSettings.read(activity));
		}
	}

	@After public void tearDown() {
		if (controller != null) controller.onPause();
		if (host != null) host.onMainDestroy();
		setStaticField(GodotApp.class, "currentInstance", null);
		setStaticField(GodotApp.class, "currentResumed", false);
		setStaticField(GodotApp.class, "currentWindowFocused", false);
	}

	private void request() {
		CompletableFuture.runAsync(() -> GodotKeyboardHost.onKeyboardRequested(edit, FIELD.text, FIELD.type,
			FIELD.limit, FIELD.start, FIELD.end)).join();
	}

	private void close() {
		CompletableFuture.runAsync(() -> GodotKeyboardHost.onKeyboardClosed(edit)).join();
	}

	@Test public void automaticRequestKeepsItsArgumentsAndCloseStillReachesTheProxy() throws Exception {
		configure(false, false, false);
		request();
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(List.of(FIELD), edit.shows);
		close();
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(1, edit.hides);
	}

	@Test public void blockedShowNeverTouchesImeAndOverlayUsesPendingFieldOnlyOnce() throws Exception {
		configure(true, false, false);
		request();
		shadowOf(Looper.getMainLooper()).idle();
		assertTrue(edit.shows.isEmpty());
		assertEquals(0, edit.hides);
		assertTrue(GodotApp.showSoftKeyboardFromOverlay());
		assertEquals(List.of(FIELD), edit.shows);
		edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(9)});
		edit.setText("updated");
		edit.setSelection(2);
		assertTrue(activity.showSoftKeyboardForGame());
		assertEquals(List.of(FIELD, new Show("updated", VirtualKeyboardType.KEYBOARD_TYPE_DEFAULT, 9, 2, -1)), edit.shows);
	}

	@Test public void peripheralModeSuppressesAutomaticButNotVolumeUpEvenWithUnlimitedLength() throws Exception {
		configure(false, true, true);
		GodotKeyboardHost.onKeyboardRequested(edit, "abc", EMAIL, -1, 2, -1);
		assertTrue(edit.shows.isEmpty());
		assertTrue(activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP)));
		assertEquals(List.of(new Show("abc", EMAIL, -1, 2, -1)), edit.shows);
	}

	@Test public void blockedRequestCanBeOpenedOnBuiltinThenSwitchedToSystem() throws Exception {
		configure(true, false, true);
		request();
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(View.GONE, panel().getVisibility());
		assertTrue(activity.showSoftKeyboardForGame());
		assertEquals(View.VISIBLE, panel().getVisibility());
		assertTrue(edit.shows.isEmpty());
		controller.onSelectSystemTab();
		assertEquals(List.of(FIELD), edit.shows);
	}

	@Test public void automaticBuiltinClosesWithGameAndQueuedRequestDoesNotSurvivePause() throws Exception {
		configure(false, false, true);
		request();
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(View.VISIBLE, panel().getVisibility());
		assertTrue(edit.shows.isEmpty());
		close();
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(View.GONE, panel().getVisibility());
		request();
		host.onMainPause();
		host.onMainResume();
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(View.GONE, panel().getVisibility());
	}

	@Test public void uiCloseCanOvertakeAnAutomaticShowWithoutReopeningTheKeyboard() throws Exception {
		configure(false, false, false);
		request();
		close();
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(1, edit.hides);
		assertTrue(edit.shows.isEmpty());
	}

	@Test public void queuedCloseOfManualKeyboardIsNotCancelledOnPause() throws Exception {
		configure(true, false, false);
		assertTrue(activity.showSoftKeyboardForGame());
		CompletableFuture.runAsync(() -> GodotKeyboardHost.onKeyboardClosed(edit)).join();
		host.onMainPause();
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(1, edit.hides);
	}

	@Test public void gameCloseDropsBlockedFieldBeforeLaterManualRequest() throws Exception {
		configure(true, false, false);
		request();
		shadowOf(Looper.getMainLooper()).idle();
		CompletableFuture.runAsync(() -> GodotKeyboardHost.onKeyboardClosed(edit)).join();
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(1, edit.hides);
		edit.setText("next");
		edit.setSelection(1, 3);
		assertTrue(activity.showSoftKeyboardForGame());
		assertEquals(List.of(new Show("next", VirtualKeyboardType.KEYBOARD_TYPE_DEFAULT, 0, 1, 3)), edit.shows);
	}

	private BuiltinKeyboardView panel() {
		ViewGroup root = activity.findViewById(android.R.id.content);
		for (int i = 0; i < root.getChildCount(); ++i) {
			if (root.getChildAt(i) instanceof BuiltinKeyboardView panel) return panel;
		}
		throw new AssertionError("Built-in keyboard missing");
	}
}
