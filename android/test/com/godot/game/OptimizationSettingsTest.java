package com.godot.game;

import android.content.Context;
import android.content.Intent;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.File;

import static com.godot.game.ExtraSettingsRepository.KEY_LOW_LEVEL_OPTIMIZATION_ENABLED;
import static com.godot.game.ExtraSettingsRepository.KEY_OPTIMIZATION_COMBAT_CODE_ENABLED;
import static com.godot.game.ExtraSettingsRepository.KEY_OPTIMIZATION_GLES_ENABLED;
import static com.godot.game.ExtraSettingsRepository.KEY_OPTIMIZATION_LEARNING_ENABLED;
import static com.godot.game.ExtraSettingsRepository.KEY_OPTIMIZATION_VFX_ENABLED;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class OptimizationSettingsTest {
	private Context context;
	private ExtraSettingsRepository repository;

	@Before
	public void setUp() {
		context = RuntimeEnvironment.getApplication();
		context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE).edit().clear().commit();
		context.getSharedPreferences("sts2_version_manager", Context.MODE_PRIVATE).edit().clear().commit();
		for (String directory : new String[] {"default", "instances", "payloads", "launcher"}) {
			FileBrowserSupport.deleteRecursively(new File(context.getFilesDir(), directory));
		}
		repository = new ExtraSettingsRepository(context);
	}

	@Test
	public void freshFileEnablesOptimizationWithoutReplacingLegacyDefaults() throws Exception {
		repository.loadSettingsJson();
		JSONObject settings = persistedSettings();
		assertEquals(true, settings.get("android_low_level_optimization_enabled"));
		assertDetails(settings, true);
		assertTrue(settings.getBoolean("preload_enabled"));
		assertFalse(settings.getBoolean("preload_render_warmup_enabled"));
		assertEquals("off", settings.getString("preload_vfx_mode"));
	}

	@Test
	public void upgradeEnablesOptimizationButKeepsDisabledAndAggressiveLegacyChoices() throws Exception {
		for (boolean enabled : new boolean[] {false, true}) {
			repository.saveSettingsJson(new JSONObject()
				.put("preload_enabled", enabled)
				.put("preload_startup_common_enabled", false)
				.put("preload_vfx_mode", "full")
				.put("preload_vfx_tree_warmup_scope", "all")
				.put("preload_vfx_tree_warmup_frames", 6)
				.put("preload_shader_mode", "load_resources"));

			assertTrue(repository.loadSettingsJson().getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
			assertTrue(persistedSettings().getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
			assertDetails(persistedSettings(), true);
			repository.saveSetting(root -> root.put(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED, false));
			JSONObject restored = new ExtraSettingsRepository(context).loadSettingsJson();
			assertFalse(restored.getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
			assertEquals(enabled, restored.getBoolean("preload_enabled"));
			assertFalse(restored.getBoolean("preload_startup_common_enabled"));
			assertEquals("full", restored.getString("preload_vfx_mode"));
			assertEquals("all", restored.getString("preload_vfx_tree_warmup_scope"));
			assertEquals(6, restored.getInt("preload_vfx_tree_warmup_frames"));
			assertEquals("load_resources", restored.getString("preload_shader_mode"));
		}
	}

	@Test
	public void partialOptOutSurvivesBackfillAndLegacyReset() throws Exception {
		repository.saveSettingsJson(new JSONObject()
			.put(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED, false)
			.put(KEY_OPTIMIZATION_COMBAT_CODE_ENABLED, false)
			.put(KEY_OPTIMIZATION_LEARNING_ENABLED, false));
		repository.resetPreloadAdvancedDefaults();

		JSONObject settings = persistedSettings();
		assertFalse(settings.getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
		assertTrue(settings.getBoolean(KEY_OPTIMIZATION_GLES_ENABLED));
		assertFalse(settings.getBoolean(KEY_OPTIMIZATION_COMBAT_CODE_ENABLED));
		assertTrue(settings.getBoolean(KEY_OPTIMIZATION_VFX_ENABLED));
		assertFalse(settings.getBoolean(KEY_OPTIMIZATION_LEARNING_ENABLED));
	}

	@Test
	public void resettingDetailsPreservesModeLegacyAndOtherProfiles() throws Exception {
		LaunchProfileManager profiles = fixtureProfiles();
		LaunchProfileManager.LaunchProfile first = createProfile(profiles, "First");
		repository.saveSetting(root -> root.put(KEY_OPTIMIZATION_VFX_ENABLED, false));
		LaunchProfileManager.LaunchProfile second = createProfile(profiles, "Second");
		assertDetails(repository.loadSettingsJson(), true);
		repository.saveSetting(root -> root
			.put(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED, false)
			.put(KEY_OPTIMIZATION_GLES_ENABLED, false)
			.put(KEY_OPTIMIZATION_COMBAT_CODE_ENABLED, false)
			.put(KEY_OPTIMIZATION_VFX_ENABLED, false)
			.put(KEY_OPTIMIZATION_LEARNING_ENABLED, false)
			.put("preload_enabled", false)
			.put("preload_combat_animation_warmup_mode", "all")
			.put("fps_limit", 60));

		profiles.selectProfile(first.id);
		assertTrue(repository.loadSettingsJson().getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
		profiles.selectProfile(second.id);
		assertDetails(repository.loadSettingsJson(), false);
		repository.resetOptimizationDefaults();
		JSONObject reset = persistedSettings();
		assertDetails(reset, true);
		assertFalse(reset.getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
		assertFalse(reset.getBoolean("preload_enabled"));
		assertEquals("all", reset.getString("preload_combat_animation_warmup_mode"));
		assertEquals(60, reset.getInt("fps_limit"));
		profiles.selectProfile(first.id);
		assertFalse(new ExtraSettingsRepository(context).loadSettingsJson().getBoolean(KEY_OPTIMIZATION_VFX_ENABLED));
	}

	@Test
	public void onlyExplicitPreloadPresetsSelectLegacyAndSettingsJsonWins() throws Exception {
		configure(new Intent().putExtra("mode", "preload").putExtra("settings_json", "{\"preload_enabled\":false}"));
		assertTrue(persistedSettings().getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
		configure(new Intent().putExtra("preload", "off"));
		JSONObject disabled = persistedSettings();
		assertFalse(disabled.getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
		assertFalse(disabled.getBoolean("preload_enabled"));
		configure(new Intent().putExtra("preload", "full").putExtra("settings_json", new JSONObject()
			.put(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED, true).put(KEY_OPTIMIZATION_VFX_ENABLED, false).toString()));
		JSONObject overridden = persistedSettings();
		assertTrue(overridden.getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
		assertFalse(overridden.getBoolean(KEY_OPTIMIZATION_VFX_ENABLED));
		assertEquals("full", overridden.getString("preload_vfx_mode"));
	}

	@Test
	public void frameRecordingIsDeviceOnlyAndNotImpliedByPerfOrOverlay() throws Exception {
		configure(new Intent().putExtra("mode", "perf"));
		assertFalse(ExtraSettingsPreferences.isPerformanceRecordingEnabled(context));
		configure(new Intent().putExtra("performance_recording", "true").putExtra("performance_overlay_mode", "off"));
		assertTrue(ExtraSettingsPreferences.isPerformanceRecordingEnabled(context));
		assertFalse(persistedSettings().has("android_performance_recording_enabled"));
		configure(new Intent().putExtra("performance_recording", "false"));
		assertFalse(ExtraSettingsPreferences.isPerformanceRecordingEnabled(context));
	}

	@Test
	public void profileOptionsRoutePresetsJsonAndModsToTheNewSaveBeforeLaunch() throws Exception {
		LaunchProfileManager profiles = fixtureProfiles();
		LaunchProfileManager.LaunchProfile daily = createProfile(profiles, "daily");
		repository.saveSetting(root -> root.put("fps_limit", 60));
		File dailySave = repository.getSettingsFile();
		String before = FileBrowserSupport.readTextFile(dailySave);
		for (String command : new String[]{"configure", "run", "launch", "open_settings"}) {
			LaunchProfileManager.LaunchProfile bench = profiles.createProfile("optimization-fixture", command,
				LaunchProfileManager.SAVE_MODE_GLOBAL, LaunchProfileManager.MODS_MODE_GLOBAL, false);
			JSONObject details = dispatch(command, new Intent().putExtra("profile_id", bench.id)
				.putExtra("save_mode", "isolated").putExtra("mods_mode", "isolated").putExtra("mods_enabled", "false")
				.putExtra("prepare", "false").putExtra("preload", "off")
				.putExtra("settings_json", "{\"fps_limit\":120,\"preload_enabled\":true}"));
			JSONObject status = command.equals("configure") ? details : details.getJSONObject("status");
			assertEquals(bench.id, status.getString("selected_profile_id"));
			assertEquals(new File(bench.dir, "default/1/settings.save"), repository.getSettingsFile());
			assertEquals(new File(bench.dir, "mods"), repository.getModsRootDir());
			JSONObject saved = persistedSettings();
			assertEquals(120, saved.getInt("fps_limit"));
			assertFalse(saved.getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
			assertTrue(saved.getBoolean("preload_enabled"));
			assertFalse(saved.getJSONObject("mod_settings").getBoolean("mods_enabled"));
			assertEquals(before, FileBrowserSupport.readTextFile(dailySave));
			assertFalse(new File(context.getFilesDir(), "default/1/settings.save").exists());
			profiles.selectProfile(daily.id);
		}
	}

	@Test
	public void payloadSelectionDoesNotMigrateTheFormerGlobalSettings() throws Exception {
		LaunchProfileManager profiles = fixtureProfiles();
		LaunchProfileManager.LaunchProfile target = profiles.createProfile("optimization-fixture", "bench",
			LaunchProfileManager.SAVE_MODE_GLOBAL, LaunchProfileManager.MODS_MODE_GLOBAL, false);
		createProfile(profiles, "daily");
		File global = new File(context.getFilesDir(), "default/1/settings.save");
		String legacy = "{\"fps_limit\":30}";
		FileBrowserSupport.writeTextFile(global, legacy);
		configure(new Intent().putExtra("payload_id", target.payloadId).putExtra("save_mode", "isolated")
			.putExtra("settings_json", "{\"fps_limit\":120}"));
		assertEquals(target.id, profiles.getSelectedProfileId());
		assertEquals(120, persistedSettings().getInt("fps_limit"));
		assertEquals(legacy, FileBrowserSupport.readTextFile(global));
	}

	@Test
	public void badTargetOrJsonCannotClearOrReconfigurePreviousProfile() throws Exception {
		LaunchProfileManager profiles = fixtureProfiles();
		LaunchProfileManager.LaunchProfile daily = createProfile(profiles, "daily");
		File mod = new File(repository.getModsRootDir(), "keep.txt");
		FileBrowserSupport.writeTextFile(mod, "daily mod");
		repository.saveSetting(root -> root.put("fps_limit", 60));
		File dailySave = repository.getSettingsFile();
		String before = FileBrowserSupport.readTextFile(dailySave);
		for (String command : new String[]{"configure", "prepare", "launch", "run"}) {
			Intent request = new Intent().putExtra("preload", "off").putExtra("performance_recording", "true");
			if (!command.equals("configure")) request.putExtra("clear", "mods");
			for (Intent invalid : new Intent[]{new Intent(request).putExtra("profile_id", "missing"),
					new Intent(request).putExtra("payload_id", "missing"), new Intent(request).putExtra("save_mode", "typo"),
					new Intent(request).putExtra("settings_json", "not an object")}) {
				assertThrows(RuntimeException.class, () -> dispatch(command, invalid));
				assertEquals(daily.id, profiles.getSelectedProfileId());
				assertEquals(before, FileBrowserSupport.readTextFile(dailySave));
				assertEquals("daily mod", FileBrowserSupport.readTextFile(mod));
				assertFalse(ExtraSettingsPreferences.isPerformanceRecordingEnabled(context));
			}
		}
	}

	@Test
	public void isolatedGuardRejectsReselectionAndClearFlagsBeforeTouchingEitherProfile() throws Exception {
		LaunchProfileManager profiles = fixtureProfiles();
		LaunchProfileManager.LaunchProfile daily = createProfile(profiles, "daily");
		LaunchProfileManager.LaunchProfile bench = profiles.createProfile("optimization-fixture", "bench",
			LaunchProfileManager.SAVE_MODE_ISOLATED, LaunchProfileManager.MODS_MODE_ISOLATED, true);
		File mod = new File(repository.getModsRootDir(), "keep.txt");
		FileBrowserSupport.writeTextFile(mod, "bench mod");
		Intent guarded = new Intent().putExtra("require_isolated_profile", bench.id);
		assertThrows(RuntimeException.class, () -> dispatch("run", new Intent(guarded).putExtra("clear_mods", "true")));
		assertEquals("bench mod", FileBrowserSupport.readTextFile(mod));
		profiles.selectProfile(daily.id);
		assertThrows(RuntimeException.class, () -> dispatch("prepare", guarded.putExtra("profile_id", bench.id)));
		assertEquals(daily.id, profiles.getSelectedProfileId());
		File dailyMod = new File(repository.getModsRootDir(), "keep.txt");
		FileBrowserSupport.writeTextFile(dailyMod, "daily mod");
		dispatch("run", new Intent().putExtra("profile_id", bench.id).putExtra("clear", "mods"));
		assertFalse(mod.exists());
		assertEquals("daily mod", FileBrowserSupport.readTextFile(dailyMod));
	}

	@Test
	public void unattendedSettingsRejectAnotherProfileOrSharedModsBeforeAnyWrite() throws Exception {
		LaunchProfileManager profiles = fixtureProfiles();
		LaunchProfileManager.LaunchProfile sharedMods = createProfile(profiles, "shared mods");
		Intent request = new Intent().putExtra("performance_recording", "true").putExtra("preload", "off");
		for (String expected : new String[]{sharedMods.id, "another"}) {
			request.putExtra("require_isolated_profile", expected);
			assertThrows(RuntimeException.class, () -> configure(request));
			assertFalse(ExtraSettingsPreferences.isPerformanceRecordingEnabled(context));
			assertTrue(repository.loadSettingsJson().getBoolean(KEY_LOW_LEVEL_OPTIMIZATION_ENABLED));
		}
	}

	@Test
	public void unattendedOverridesApplyOnlyToTheSelectedTestSave() throws Exception {
		LaunchProfileManager profiles = fixtureProfiles();
		LaunchProfileManager.LaunchProfile original = createProfile(profiles, "original");
		repository.saveSetting(root -> root.put("fps_limit", 60));
		LaunchProfileManager.LaunchProfile bench = profiles.createProfile("optimization-fixture", "bench",
			LaunchProfileManager.SAVE_MODE_ISOLATED, LaunchProfileManager.MODS_MODE_ISOLATED, true);
		for (String id : new String[]{"Sts2AutoPlay", "Extra"}) {
			FileBrowserSupport.writeTextFile(new File(repository.getModsRootDir(), id + ".json"), "{\"id\":\"" + id + "\"}");
		}
		Intent intent = new Intent().putExtra("require_isolated_profile", bench.id)
			.putExtra("performance_recording", "true").putExtra("mods_only", "Sts2AutoPlay")
			.putExtra("settings_json", "{\"fps_limit\":120,\"android_power_saving_mode\":false}");
		JSONObject result = dispatch("run", intent);
		assertTrue(result.getJSONObject("status").getBoolean("performance_recording"));
		assertFalse(result.getJSONObject("status").getJSONObject("settings").getBoolean("android_power_saving_mode"));
		JSONObject settings = persistedSettings();
		assertEquals(false, settings.get("android_power_saving_mode"));
		assertEquals(120, settings.getInt("fps_limit"));
		assertTrue(repository.isModLoadingEnabled(settings));
		assertFalse(repository.isModDisabled(settings, "Sts2AutoPlay"));
		assertTrue(repository.isModDisabled(settings, "Extra"));
		profiles.selectProfile(original.id);
		assertThrows(RuntimeException.class, () -> configure(intent));
		JSONObject originalSettings = persistedSettings();
		assertEquals(60, originalSettings.getInt("fps_limit"));
		assertEquals(true, originalSettings.get("android_power_saving_mode"));
	}

	@Test
	public void newAutoplayProfileReusesOnlyAcceptedPromptAndLanguageNotRunOrMods() throws Exception {
		LaunchProfileManager profiles = fixtureProfiles();
		LaunchProfileManager.LaunchProfile source = createProfile(profiles, "daily");
		ExtraSettingsPreferences.setFirstRunSetupCompleted(context, true);
		repository.saveSetting(s -> s.put("seen_ea_disclaimer", false).put("language", "zhs").put("lan_custom_player_id", "daily"));
		File live = new File(source.dir, "default/1/profile1/saves/current_run.save");
		FileBrowserSupport.writeTextFile(live, "in progress");
		DebugAutomationRunner runner = ReflectionHelpers.callConstructor(DebugAutomationRunner.class,
			ClassParameter.from(Context.class, context), ClassParameter.from(Intent.class, new Intent().putExtra("source_profile_id", source.id)),
			ClassParameter.from(String.class, "init"), ClassParameter.from(Runnable.class, null));
		assertThrows(RuntimeException.class, () -> ReflectionHelpers.callInstanceMethod(runner, "createAutoplayProfile"));
		repository.saveSetting(s -> s.put("seen_ea_disclaimer", true));
		JSONObject result = ReflectionHelpers.callInstanceMethod(runner, "createAutoplayProfile");
		LaunchProfileManager.LaunchProfile bench = profiles.readProfile(result.getJSONObject("test_profile").getString("id"));
		assertEquals(source.id, profiles.getSelectedProfileId());
		assertEquals(LaunchProfileManager.SAVE_MODE_ISOLATED, bench.saveMode);
		assertEquals(LaunchProfileManager.MODS_MODE_ISOLATED, bench.modsMode);
		assertEquals("in progress", FileBrowserSupport.readTextFile(live));
		assertFalse(new File(bench.dir, "default/1/profile1/saves/current_run.save").exists());
		JSONObject settings = new JSONObject(FileBrowserSupport.readTextFile(new File(bench.dir, "default/1/settings.save")));
		assertTrue(settings.getBoolean("seen_ea_disclaimer"));
		assertEquals("zhs", settings.getString("language"));
		assertEquals("", settings.optString("lan_custom_player_id"));
	}

	private LaunchProfileManager fixtureProfiles() throws Exception {
		LaunchProfileManager profiles = new LaunchProfileManager(context);
		File game = profiles.getPayloadGameDir("optimization-fixture");
		FileBrowserSupport.writeTextFile(new File(game, PayloadManager.MANIFEST_FILE_NAME), "{\"identity\":{\"release_info\":{\"version\":\"fixture\"}}}");
		FileBrowserSupport.writeTextFile(new File(game, PayloadManager.PCK_FILE_NAME), "GDPCfixture");
		FileBrowserSupport.writeTextFile(new File(game, PayloadManager.STS2_DLL_PATH), "fixture");
		return profiles;
	}

	private void configure(Intent intent) {
		dispatch("configure", intent);
	}

	private JSONObject dispatch(String command, Intent intent) {
		DebugAutomationRunner runner = ReflectionHelpers.callConstructor(DebugAutomationRunner.class,
			ClassParameter.from(Context.class, context), ClassParameter.from(Intent.class, intent),
			ClassParameter.from(String.class, "optimization-test"), ClassParameter.from(Runnable.class, null));
		return ReflectionHelpers.callInstanceMethod(runner, "dispatch", ClassParameter.from(String.class, command));
	}

	private LaunchProfileManager.LaunchProfile createProfile(LaunchProfileManager profiles, String name) throws Exception {
		return profiles.createProfile("optimization-fixture", name, LaunchProfileManager.SAVE_MODE_ISOLATED,
			LaunchProfileManager.MODS_MODE_GLOBAL, "", "", LaunchProfileManager.COMPAT_SELECTION_MANUAL, true);
	}

	private JSONObject persistedSettings() throws Exception {
		return new JSONObject(FileBrowserSupport.readTextFile(repository.getSettingsFile()));
	}

	private static void assertDetails(JSONObject settings, boolean expected) throws Exception {
		assertEquals(expected, settings.get("android_optimization_gles_enabled"));
		assertEquals(expected, settings.get("android_optimization_combat_code_enabled"));
		assertEquals(expected, settings.get("android_optimization_vfx_enabled"));
		assertEquals(expected, settings.get("android_optimization_learning_enabled"));
	}
}
