package com.godot.game;

import android.app.Application;
import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
public class ExitLaunchContextTest {
	private static final String SECRET = "private-player";
	private Context context;
	private LaunchProfileManager profiles;
	private ExtraSettingsRepository repository;
	private File settings;

	@Before public void setup() throws Exception {
		context = RuntimeEnvironment.getApplication();
		profiles = LaunchProfileRuntimePersistenceTest.installPayload(context);
		profiles.createProfile(LaunchProfileRuntimePersistenceTest.PAYLOAD, SECRET, "isolated", "isolated",
			CompatPackReleaseTrust.PACK_ID, "v0.113.0", LaunchProfileManager.COMPAT_SELECTION_MANUAL, true, true);
		repository = new ExtraSettingsRepository(context);
		settings = repository.getSettingsFile();
	}

	@Test public void separatesPayloadFromChosenVariantAndNeverExportsFreeText() throws Exception {
		String sha = "0123456789abcdef".repeat(4);
		JSONObject identity = new JSONObject().put("version", "v0.113.1").put("commit", "981fea2")
			.put("sts2_dll_sha256", sha).put("source", SECRET);
		FileBrowserSupport.writeTextFile(profiles.getSelectedManifestFile(), new JSONObject().put("identity", identity).toString());
		File pack = new File(new CompatPackManager(context).getCompatPacksRootDir(), CompatPackReleaseTrust.PACK_ID);
		JSONObject manifest = new JSONObject().put("schema", 2).put("pack_id", CompatPackReleaseTrust.PACK_ID)
			.put("compat_version", "0.8.2-dev.1").put("display_name", SECRET)
			.put("targets", new JSONArray().put(new JSONObject().put("target_id", "v0.113.0")))
			.put("installed_source", new JSONObject().put("display_name", SECRET).put("zip_sha256", sha))
			.put("build_info", new JSONObject().put("commit", "abcdeff12345").put("dirty", "true")
				.put("subject", SECRET).put("branch", SECRET));
		FileBrowserSupport.writeTextFile(new File(pack, "compat_manifest.json"), manifest.toString());
		FileBrowserSupport.writeTextFile(new File(pack, "variants/v0.113.0/STS2Mobile.dll"), "fixture");
		FileBrowserSupport.writeTextFile(new File(pack, "variants/v0.113.0/port_compat.pck"), "GDPCfixture");
		JSONObject config = new JSONObject().put("lan_custom_player_id", SECRET).put("lan_join_host", SECRET)
			.put("mod_settings", new JSONObject().put("mods_enabled", true).put("mod_list",
				new JSONArray().put(new JSONObject().put("name", SECRET).put("is_enabled", true))))
			.put("android_power_saving_mode", false).put("android_optimization_vfx_enabled", false)
			.put("android_combat_render_scale_percent", 175).put("audio_compatibility_mode", true)
			.put("preload_shader_mode", "load_resources").put("fps_limit", 90).put("msaa", 2);
		repository.putVector(config, "fullscreen_render_size", 1920, 1080);
		FileBrowserSupport.writeTextFile(settings, config.toString());
		RendererPreference.setSelectedRenderer(context, "vulkan");
		String text = capture();
		assertTrue(text.contains("game_version=v0.113.1\n"));
		assertTrue(text.contains("game_commit=981fea2\n"));
		assertTrue(text.contains("sts2_dll_sha256_prefix=0123456789ab\n"));
		assertFalse(text.contains(sha));
		assertTrue(text.contains("compat_target=v0.113.0\n"));
		assertTrue(text.contains("compat_version=0.8.2-dev.1\n"));
		assertTrue(text.contains("compat_build_commit=abcdeff12345\n"));
		assertTrue(text.contains("compat_build_dirty=true\n"));
		assertTrue(text.contains("renderer=vulkan\n"));
		assertTrue(text.contains("enabled_mod_count=unknown\n"));
		assertTrue(text.contains("android_power_saving_mode=false\n"));
		assertTrue(text.contains("android_optimization_vfx_enabled=false\n"));
		assertTrue(text.contains("android_combat_render_scale_percent=100\n"));
		assertTrue(text.contains("audio_compatibility_mode=true\n"));
		assertTrue(text.contains("preload_shader_mode=load_resources\n"));
		assertTrue(text.contains("fullscreen_render_size=1920x1080\n"));
		assertTrue(text.contains("fps_limit=90\n"));
		assertTrue(text.contains("msaa=2\n"));
		assertEquals(config.toString(), FileBrowserSupport.readTextFile(settings));
	}

	@Test public void rejectsInjectedValuesAndDoesNotReportDisabledPackAsLoaded() throws Exception {
		String injected = "v0.115.0\nrenderer=" + SECRET + "/" + "x".repeat(4096);
		JSONObject identity = new JSONObject().put("version", injected).put("commit", SECRET)
			.put("sts2_dll_sha256", "abcdeff12345" + SECRET);
		FileBrowserSupport.writeTextFile(profiles.getSelectedManifestFile(), new JSONObject().put("identity", identity).toString());
		FileBrowserSupport.writeTextFile(settings, new JSONObject().put("android_compat_pack_enabled", false)
			.put("preload_vfx_mode", injected).put("vsync", SECRET).put("log_level", SECRET).toString());
		String text = capture();
		assertTrue(text.contains("game_version=unknown\n"));
		assertTrue(text.contains("game_commit=unknown\n"));
		assertTrue(text.contains("compat_pack=disabled\n"));
		assertFalse(text.contains("compat_target="));
		assertTrue(text.contains("enabled_mod_count=0\n"));
		assertTrue(text.contains("preload_vfx_mode=unknown\n"));
	}

	@Test public void missingOrBrokenSettingsLeaveOtherEvidenceAndAreNotRepaired() throws Exception {
		Files.deleteIfExists(settings.toPath()); // Selecting a profile can create its initial settings.
		assertTrue(capture().contains("settings=missing\n"));
		assertFalse(settings.exists());
		FileBrowserSupport.writeTextFile(settings, "{" + SECRET);
		String text = capture();
		assertTrue(text.contains("settings=unreadable\n"));
		assertFalse(text.contains("android_power_saving_mode="));
		assertTrue(text.contains("managed_runtime="));
		assertTrue(text.contains("renderer="));
		assertEquals("{" + SECRET, FileBrowserSupport.readTextFile(settings));
	}

	private String capture() {
		String text = ExitLaunchContext.capture(context, profiles, repository);
		assertFalse(text.contains(SECRET));
		assertFalse(text.contains(context.getFilesDir().getAbsolutePath()));
		assertTrue(text.length() < 2048);
		return text;
	}
}
