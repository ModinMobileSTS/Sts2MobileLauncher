package com.godot.game;

import android.app.Application;
import android.view.View;
import android.widget.TextView;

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
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class, qualifiers = "zh-rCN")
public class PowerSavingSettingsTest {
	public static class Host extends GameSettingsActivity {
		@Override public void runAsyncOperation(String message, ExtraSettingsRepository.ThrowingSupplier<String> operation) {
			try { operation.run(); } catch (Exception failure) { throw new AssertionError(failure); }
		}
		@Override public void showError(Exception exception) { throw new AssertionError(exception); }
	}

	@Test public void missingSettingEnablesPowerSavingAndPresetsRespectOptOut() throws Exception {
		try (ActivityController<Host> host = Robolectric.buildActivity(Host.class)) {
			Host activity = host.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			ExtraSettingsRepository repository = new ExtraSettingsRepository(activity);
			JSONObject legacy = new JSONObject().put("fps_limit", 120)
				.put(ExtraSettingsRepository.KEY_DISPLAY_REFRESH_RATE_MODE, "high")
				.put(ExtraSettingsRepository.KEY_COMBAT_RENDER_SCALE_ENABLED, true)
				.put(ExtraSettingsRepository.KEY_COMBAT_RENDER_SCALE_PERCENT, 75)
				.put(ExtraSettingsRepository.KEY_LOW_LEVEL_OPTIMIZATION_ENABLED, false)
				.put(ExtraSettingsRepository.KEY_OPTIMIZATION_VFX_ENABLED, false);
			repository.putVector(legacy, "fullscreen_render_size", 1920, 1080);
			repository.saveSettingsJson(legacy);

			View page = new SettingsPage(activity, repository, activity).build();
			clickLabel(page, R.string.settings_segment_graphics);
			MaterialSwitch mode = powerSwitch(page);
			assertTrue(mode.isChecked());
			assertSettings(repository, true, false, 1920, 1080);
			mode.performClick();
			assertSettings(repository, false, false, 1920, 1080);
			clickLabel(page, R.string.graphics_preset_compatibility);
			assertSettings(repository, false, true, 1920, 1080);
			// The mobile display preset deliberately selects Auto; the switch must leave it there.
			clickLabel(page, R.string.display_preset_mobile);
			assertSettings(repository, false, true, 0, 0);
			mode = powerSwitch(new SettingsPage(activity, new ExtraSettingsRepository(activity), activity).build());
			assertFalse(mode.isChecked());
			mode.performClick();
			assertSettings(repository, true, true, 0, 0);
		}
	}

	private static void assertSettings(ExtraSettingsRepository repository, boolean saving, boolean shaderCompat,
			int width, int height) throws Exception {
		JSONObject settings = new JSONObject(FileBrowserSupport.readTextFile(repository.getSettingsFile()));
		assertEquals(saving, settings.get("android_power_saving_mode"));
		assertEquals(shaderCompat, settings.getBoolean("shader_compatibility_mode"));
		assertEquals(120, settings.getInt("fps_limit"));
		assertEquals("high", settings.getString(ExtraSettingsRepository.KEY_DISPLAY_REFRESH_RATE_MODE));
		assertArrayEquals(new int[]{width, height}, repository.getVector(settings, "fullscreen_render_size", -1, -1));
		assertTrue(settings.getBoolean(ExtraSettingsRepository.KEY_COMBAT_RENDER_SCALE_ENABLED));
		assertEquals(75, settings.getInt(ExtraSettingsRepository.KEY_COMBAT_RENDER_SCALE_PERCENT));
		assertFalse(settings.getBoolean(ExtraSettingsRepository.KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
		assertFalse(settings.getBoolean(ExtraSettingsRepository.KEY_OPTIMIZATION_VFX_ENABLED));
	}

	private static MaterialSwitch powerSwitch(View page) {
		ArrayList<View> matches = new ArrayList<>();
		page.findViewsWithText(matches, page.getResources().getString(R.string.power_saving_mode_switch),
			View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
		assertEquals(1, matches.size());
		return (MaterialSwitch) matches.get(0);
	}

	private static void clickLabel(View page, int label) {
		String text = page.getResources().getString(label);
		ArrayList<View> matches = new ArrayList<>();
		page.findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT);
		for (View view : matches) {
			if (!(view instanceof TextView title) || !text.contentEquals(title.getText())) continue;
			while (!view.isClickable() && view.getParent() instanceof View parent) view = parent;
			view.performClick();
			return;
		}
		fail("Missing control: " + text);
	}
}
