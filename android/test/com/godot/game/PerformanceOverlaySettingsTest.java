package com.godot.game;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static com.godot.game.ExtraSettingsRepository.KEY_PERFORMANCE_OVERLAY_MODE;
import static com.godot.game.ExtraSettingsRepository.LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class PerformanceOverlaySettingsTest {
	private Context context;
	private ExtraSettingsRepository repository;
	private SharedPreferences preferences;

	@Before
	public void setUp() {
		context = RuntimeEnvironment.getApplication();
		preferences = context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE);
		preferences.edit().clear().apply();
		repository = new ExtraSettingsRepository(context);
	}

	@Test
	public void legacySettingsTakePrecedenceOverCachedModeAndAreRemoved() throws Exception {
		preferences.edit().putString(KEY_PERFORMANCE_OVERLAY_MODE, "compact").apply();
		for (boolean enabled : new boolean[] {true, false}) {
			repository.saveSettingsJson(new JSONObject().put(LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED, enabled));

			String expected = enabled ? "full" : "off";
			assertEquals(expected, repository.getPerformanceOverlayModeForLaunch());
			assertEquals(expected, preferences.getString(KEY_PERFORMANCE_OVERLAY_MODE, null));
			JSONObject migrated = repository.loadSettingsJson();
			assertEquals(expected, migrated.getString(KEY_PERFORMANCE_OVERLAY_MODE));
			assertFalse(migrated.has(LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED));
		}
	}

	@Test
	public void legacyPreferenceBackfillsSettingsWhenGameDropsAndroidFields() throws Exception {
		preferences.edit().putBoolean(LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED, true).apply();
		repository.saveSettingsJson(new JSONObject());

		assertEquals("full", repository.getPerformanceOverlayModeForLaunch());
		assertFalse(preferences.contains(LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED));
		assertEquals("full", preferences.getString(KEY_PERFORMANCE_OVERLAY_MODE, null));
	}

	@Test
	public void explicitModeWinsAndSurvivesVanillaSettingsRewrite() throws Exception {
		preferences.edit().putBoolean(LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED, true).apply();
		repository.saveSettingsJson(new JSONObject()
			.put(KEY_PERFORMANCE_OVERLAY_MODE, "minimal")
			.put(LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED, true));

		assertEquals("minimal", repository.getPerformanceOverlayModeForLaunch());
		repository.savePerformanceOverlayMode("compact");
		repository.saveSettingsJson(new JSONObject().put("fullscreen", true));
		assertEquals("compact", repository.getPerformanceOverlayModeForLaunch());
		assertEquals("compact", repository.loadSettingsJson().getString(KEY_PERFORMANCE_OVERLAY_MODE));
	}

	@Test
	public void defaultsAndUnknownModesStayOff() throws Exception {
		assertEquals("off", repository.createDefaultSettingsJson().getString(KEY_PERFORMANCE_OVERLAY_MODE));
		repository.saveSettingsJson(new JSONObject().put(KEY_PERFORMANCE_OVERLAY_MODE, "unknown"));
		assertEquals("off", repository.getPerformanceOverlayModeForLaunch());
	}
}
