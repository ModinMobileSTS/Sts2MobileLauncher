package com.godot.game;

import android.app.Activity;
import android.app.Application;
import android.graphics.Rect;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.View;

import com.google.android.material.materialswitch.MaterialSwitch;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.InputDeviceBuilder;
import org.robolectric.shadows.ShadowInputManager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
public class PeripheralInputSettingsTest {
	@Test public void togglingAndReopeningSuspendsRatherThanOverwritesTouchOptions() throws Exception {
		try (ActivityController<GameSettingsActivity> host = Robolectric.buildActivity(GameSettingsActivity.class)) {
			GameSettingsActivity activity = host.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			ExtraSettingsRepository repository = new ExtraSettingsRepository(activity);
			repository.saveSettingsJson(new JSONObject().put("touch_lift_preview", false)
				.put("mobile_selection_confirmation", true).put("mobile_tooltip_mode", "hidden")
				.put(ExtraSettingsRepository.KEY_FLOATING_MOUSE_ENABLED, true));
			View page = new SettingsPage(activity, repository, activity).build();
			select(page, R.string.settings_segment_input);
			MaterialSwitch mode = toggle(page, R.string.peripheral_input_switch);
			assertFalse(mode.isChecked());
			mode.performClick();
			assertTrue(ExtraSettingsRepository.isPeripheralInput(repository.loadSettingsJson()));
			assertFalse(toggle(page, R.string.touch_lift_preview_switch).isEnabled());
			assertTrue(toggle(page, R.string.volume_up_soft_keyboard_switch).isEnabled());
			select(page, R.string.settings_segment_system);
			assertFalse(toggle(page, R.string.show_mobile_emoji_button_switch).isEnabled());
			select(page, R.string.settings_segment_input);
			mode = toggle(page, R.string.peripheral_input_switch);
			assertTrue(mode.isChecked());
			assertFalse(toggle(page, R.string.floating_mouse_switch).isEnabled());
			assertFalse(toggle(page, R.string.builtin_full_keyboard_switch).isEnabled());
			mode.performClick();
			assertTrue(toggle(page, R.string.floating_mouse_switch).isEnabled());
			JSONObject restored = repository.loadSettingsJson();
			assertFalse(ExtraSettingsRepository.isPeripheralInput(restored));
			assertTrue(restored.getBoolean(ExtraSettingsRepository.KEY_FLOATING_MOUSE_ENABLED));
			assertFalse(restored.getBoolean("touch_lift_preview"));
			assertTrue(restored.getBoolean("mobile_selection_confirmation"));
			assertEquals("hidden", restored.getString("mobile_tooltip_mode"));
			select(page, R.string.settings_segment_graphics);
		}
	}

	@Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
	@Config(qualifiers = "zh-rCN-w360dp-h640dp-mdpi", shadows = {AndroidLinuxTestShadow.class, Devices.class})
	public void connectedControllersHaveIndependentSwitchesAcrossModesAndReconnects() throws Exception {
		try (ActivityController<Activity> host = Robolectric.buildActivity(Activity.class);
			 ActivityController<GameSettingsActivity> launcher = Robolectric.buildActivity(GameSettingsActivity.class)) {
			Activity activity = host.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			host.setup();
			Devices devices = Shadow.extract(activity.getSystemService(InputManager.class));
			devices.connect(7, "Keyboard", "kbd", InputDevice.SOURCE_KEYBOARD | InputDevice.SOURCE_DPAD);
			ExtraSettingsRepository settings = new ExtraSettingsRepository(activity);
			View page = new SettingsPage(activity, settings, launcher.get()).build();
			activity.setContentView(page);
			select(page, R.string.settings_segment_input);
			assertFalse(toggle(page, R.string.gamepad_swap_switch).isEnabled());
			devices.connect(10, "Retroid Pocket Controller", "internal", InputDevice.SOURCE_GAMEPAD);
			devices.connect(11, "External controller", "external", InputDevice.SOURCE_JOYSTICK);
			MaterialSwitch internal = gamepad(page, "Retroid Pocket Controller");
			assertFalse(internal.isChecked());
			org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle();
			internal.requestRectangleOnScreen(new Rect(0, 0, internal.getWidth(), internal.getHeight()), true);
			Rect visible = new Rect();
			assertTrue(internal.getGlobalVisibleRect(visible));
			assertEquals(internal.getWidth(), visible.width());
			internal.performClick();
			toggle(page, R.string.peripheral_input_switch).performClick();
			assertTrue(internal.isChecked());
			assertFalse(gamepad(page, "External controller").isChecked());
			gamepad(page, "External controller").performClick();
			devices.disconnect(10);
			devices.connect(10, "New controller", "other", InputDevice.SOURCE_GAMEPAD);
			assertFalse(gamepad(page, "New controller").isChecked());
			devices.connect(15, "Retroid Pocket Controller", "internal", InputDevice.SOURCE_GAMEPAD);
			assertTrue(gamepad(page, "Retroid Pocket Controller").isChecked());
			assertTrue(gamepad(page, "External controller").isChecked());
			gamepad(page, "External controller").performClick();
			select(page, R.string.settings_segment_graphics);
			settings.saveSettingsJson(new JSONObject().put("fullscreen", true));
			select(page, R.string.settings_segment_input);
			assertTrue(gamepad(page, "Retroid Pocket Controller").isChecked());
			assertFalse(gamepad(page, "External controller").isChecked());
			select(page, R.string.settings_segment_graphics);
		}
	}

	private static MaterialSwitch gamepad(View page, String name) {
		ArrayList<View> matches = new ArrayList<>();
		page.findViewsWithText(matches, name, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
		assertEquals(1, matches.size());
		return (MaterialSwitch) matches.get(0);
	}

	@Implements(InputManager.class)
	public static class Devices extends ShadowInputManager {
		private final Map<Integer, InputDevice> devices = new LinkedHashMap<>();
		private final List<InputManager.InputDeviceListener> listeners = new ArrayList<>();

		@Implementation protected int[] getInputDeviceIds() { return devices.keySet().stream().mapToInt(Integer::intValue).toArray(); }
		@Implementation protected InputDevice getInputDevice(int id) { return devices.get(id); }
		@Implementation protected void registerInputDeviceListener(InputManager.InputDeviceListener listener, Handler handler) { listeners.add(listener); }
		@Implementation protected void unregisterInputDeviceListener(InputManager.InputDeviceListener listener) { listeners.remove(listener); }

		void connect(int id, String name, String descriptor, int sources) {
			devices.put(id, InputDeviceBuilder.newBuilder().setId(id).setName(name).setDescriptor(descriptor).setSources(sources).build());
			for (InputManager.InputDeviceListener listener : listeners) listener.onInputDeviceAdded(id);
		}

		void disconnect(int id) {
			devices.remove(id);
			for (InputManager.InputDeviceListener listener : listeners) listener.onInputDeviceRemoved(id);
		}
	}

	private static void select(View page, int label) {
		ArrayList<View> matches = new ArrayList<>();
		page.findViewsWithText(matches, page.getResources().getString(label), View.FIND_VIEWS_WITH_TEXT);
		matches.get(0).performClick();
	}

	private static MaterialSwitch toggle(View page, int label) {
		ArrayList<View> matches = new ArrayList<>();
		page.findViewsWithText(matches, page.getResources().getString(label), View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
		return (MaterialSwitch) matches.get(0);
	}
}
