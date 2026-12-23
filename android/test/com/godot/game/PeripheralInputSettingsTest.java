package com.godot.game;

import android.app.Application;
import android.view.View;

import com.google.android.material.materialswitch.MaterialSwitch;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.util.ArrayList;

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
