package com.godot.game;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.view.Display;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDisplay;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class ScreenRotationSettingsTest {
	private Context context;
	private ExtraSettingsRepository repository;

	@Before
	public void setUp() throws Exception {
		context = RuntimeEnvironment.getApplication();
		context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE).edit().clear().commit();
		context.getSharedPreferences("sts2_version_manager", Context.MODE_PRIVATE).edit().clear().commit();
		for (String directory : new String[] {"default", "instances", "payloads", "launcher"}) {
			deleteRecursively(new File(context.getFilesDir(), directory));
		}
		repository = new ExtraSettingsRepository(context);
	}

	@Test
	public void portraitSelectionSurvivesReloadAndOverridesLegacyReverseFlag() throws Exception {
		repository.saveSettingsJson(new JSONObject()
			.put(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE, ExtraSettingsRepository.SCREEN_ROTATION_PORTRAIT)
			.put("android_flip_screen_180", true));

		JSONObject reloaded = new ExtraSettingsRepository(context).loadSettingsJson();
		JSONObject persisted = readSettings();
		assertEquals(ExtraSettingsRepository.SCREEN_ROTATION_PORTRAIT,
			reloaded.getString(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE));
		assertEquals(ExtraSettingsRepository.SCREEN_ROTATION_PORTRAIT,
			persisted.getString(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE));
		assertFalse(reloaded.getBoolean("android_flip_screen_180"));
		assertFalse(persisted.getBoolean("android_flip_screen_180"));
	}

	@Test
	public void freshSettingsDoNotEnablePortraitMode() throws Exception {
		JSONObject settings = repository.loadSettingsJson();
		assertEquals(ExtraSettingsRepository.SCREEN_ROTATION_USER_LANDSCAPE,
			settings.getString(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE));
		assertEquals(ExtraSettingsRepository.SCREEN_ROTATION_USER_LANDSCAPE,
			readSettings().getString(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE));
	}

	@Test
	public void leavingPortraitRestoresLandscapeWithoutStaleReverseFlag() throws Exception {
		repository.saveSettingsJson(new JSONObject()
			.put("android_flip_screen_180", true));
		assertEquals(ExtraSettingsRepository.SCREEN_ROTATION_REVERSE_LANDSCAPE,
			repository.loadSettingsJson().getString(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE));

		repository.saveSetting(settings -> settings.put(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE,
			ExtraSettingsRepository.SCREEN_ROTATION_PORTRAIT));
		repository.saveSetting(settings -> settings.put(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE,
			ExtraSettingsRepository.SCREEN_ROTATION_USER_LANDSCAPE));

		JSONObject persisted = readSettings();
		assertEquals(ExtraSettingsRepository.SCREEN_ROTATION_USER_LANDSCAPE,
			persisted.getString(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE));
		assertFalse(persisted.getBoolean("android_flip_screen_180"));
	}

	@Test
	public void combatScaleDefaultsOffWithRatioAndSurvivesRotationChanges() throws Exception {
		String enabledKey = ExtraSettingsRepository.KEY_COMBAT_RENDER_SCALE_ENABLED;
		String percentKey = ExtraSettingsRepository.KEY_COMBAT_RENDER_SCALE_PERCENT;
		JSONObject fresh = repository.loadSettingsJson();
		assertFalse(fresh.getBoolean(enabledKey));
		assertEquals(ExtraSettingsRepository.DEFAULT_COMBAT_RENDER_SCALE_PERCENT, fresh.getInt(percentKey));

		JSONObject legacy = new JSONObject();
		repository.putVector(legacy, "fullscreen_render_size", 1920, 1080);
		repository.saveSettingsJson(legacy);
		JSONObject migrated = repository.loadSettingsJson();
		assertFalse(migrated.getBoolean(enabledKey));
		assertEquals(ExtraSettingsRepository.DEFAULT_COMBAT_RENDER_SCALE_PERCENT, migrated.getInt(percentKey));
		assertFalse(readSettings().getBoolean(enabledKey));
		assertEquals(ExtraSettingsRepository.DEFAULT_COMBAT_RENDER_SCALE_PERCENT, readSettings().getInt(percentKey));

		repository.saveSetting(settings -> {
			settings.put(enabledKey, true);
			settings.put(percentKey, 75);
		});
		repository.saveSetting(settings -> settings.put(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE,
			ExtraSettingsRepository.SCREEN_ROTATION_PORTRAIT));
		JSONObject reloaded = new ExtraSettingsRepository(context).loadSettingsJson();
		assertTrue(reloaded.getBoolean(enabledKey));
		assertEquals(75, reloaded.getInt(percentKey));
		assertArrayEquals(new int[] {1920, 1080}, repository.getVector(reloaded, "fullscreen_render_size", 0, 0));

		repository.saveSettingsJson(new JSONObject().put(percentKey, 25));
		assertEquals(ExtraSettingsRepository.MIN_COMBAT_RENDER_SCALE_PERCENT,
			repository.loadSettingsJson().getInt(percentKey));
	}

	@Test
	public void defaultFpsLimitTargets120OnHighRefreshDisplaysAnd60Otherwise() throws Exception {
		DisplayManager displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
		Display defaultDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
		ShadowDisplay shadowDisplay = Shadows.shadowOf(defaultDisplay);

		shadowDisplay.setRefreshRate(60.0f);
		assertFalse(HighRefreshRateController.supportsHighRefreshRate(context));
		assertEquals(60, repository.createDefaultSettingsJson().getInt("fps_limit"));

		shadowDisplay.setRefreshRate(120.0f);
		assertTrue(HighRefreshRateController.supportsHighRefreshRate(context));
		assertEquals(120, repository.createDefaultSettingsJson().getInt("fps_limit"));
	}

	private JSONObject readSettings() throws Exception {
		return new JSONObject(new String(Files.readAllBytes(repository.getSettingsFile().toPath()),
			StandardCharsets.UTF_8));
	}

	private static void deleteRecursively(File file) throws Exception {
		if (!file.exists()) return;
		File[] children = file.listFiles();
		if (children != null) {
			for (File child : children) deleteRecursively(child);
		}
		Files.delete(file.toPath());
	}
}
