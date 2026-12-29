package com.godot.game;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.regex.Pattern;

import static com.godot.game.ExtraSettingsRepository.*;

/** Launch-worker snapshot for sharing. Never include profile labels, free text or exception messages. */
final class ExitLaunchContext {
	private static final String UNKNOWN = "unknown";
	private static final Pattern VERSION = Pattern.compile(
		"v?[0-9]{1,4}\\.[0-9]{1,4}\\.(?:[0-9]{1,4}|x)(?:-(?:alpha|beta|dev|rc|fix)(?:\\.?[0-9]{1,4})?)?");
	private static final Pattern HASH = Pattern.compile("[0-9a-fA-F]{7,12}|[0-9a-fA-F]{40}|[0-9a-fA-F]{64}");
	private static final String[] DEFAULT_ON = {
		KEY_LOW_LEVEL_OPTIMIZATION_ENABLED, KEY_OPTIMIZATION_GLES_ENABLED, KEY_OPTIMIZATION_COMBAT_CODE_ENABLED,
		KEY_OPTIMIZATION_VFX_ENABLED, KEY_OPTIMIZATION_LEARNING_ENABLED, "preload_enabled", "preload_runtime_enabled",
		"preload_combat_code_enabled", "preload_protect_warm_cache_enabled", "preload_learned_assets_enabled",
		"preload_startup_common_enabled", "preload_startup_main_menu_enabled"
	};
	private static final String[] DEFAULT_OFF = {
		KEY_COMBAT_RENDER_SCALE_ENABLED, "shader_compatibility_mode", "audio_compatibility_mode",
		"preload_render_warmup_enabled", "preload_menu_hotspots_enabled", "preload_vfx_tree_warmup_enabled",
		"preload_vfx_retain_cache_enabled", "preload_combat_hit_effect_warmup_enabled", "preload_gameplay_assets_enabled",
		KEY_IN_GAME_OVERLAY_ENABLED, KEY_DEV_TOOLS_ENABLED
	};
	private final StringBuilder text = new StringBuilder(1792);

	private ExitLaunchContext() {}

	static String capture(Context context, LaunchProfileManager profiles, ExtraSettingsRepository repository) {
		ExitLaunchContext snapshot = new ExitLaunchContext();
		LaunchProfileManager.LaunchProfile profile = null;
		try {
			profile = profiles.readProfile(profiles.getSelectedProfileId());
		} catch (Exception | StackOverflowError ignored) {
			// A damaged manifest must not suppress the independent device settings.
		}
		try {
			snapshot.line("managed_runtime", AndroidRuntimeEnvironment.isCoreClr(context, profile) ? "coreclr" : "mono");
			snapshot.line("renderer", RendererPreference.getSelectedRenderer(context));
			snapshot.line("gles_shader_cache_disable_mode", RendererPreference.getShaderCacheMode(context).value);
			snapshot.line("performance_recording", ExtraSettingsPreferences.isPerformanceRecordingEnabled(context));
		} catch (RuntimeException unavailable) {
			snapshot.line("device_preferences", UNKNOWN);
		}
		LaunchProfileManager.GamePayload payload = profile == null ? null : profile.payload;
		if (payload == null) {
			snapshot.line("payload", UNKNOWN);
		} else {
			snapshot.line("game_version", version(payload.version));
			snapshot.line("game_commit", shortHash(payload.commit));
			snapshot.line("sts2_dll_sha256_prefix", digest(payload.sts2DllSha256));
			snapshot.line("pck_sha256_prefix", digest(payload.pckSha256));
		}
		JSONObject settings = snapshot.readSettings(repository);
		try {
			snapshot.pack(context, profile, settings);
		} catch (RuntimeException | StackOverflowError unavailable) {
			snapshot.line("compat_pack", UNKNOWN);
		}
		if (settings != null) {
			try {
				snapshot.settings(repository, settings);
			} catch (RuntimeException | StackOverflowError unavailable) {
				snapshot.line("settings", "partial");
			}
		}
		return snapshot.text.toString();
	}

	private JSONObject readSettings(ExtraSettingsRepository repository) {
		// loadSettingsJson() creates/migrates saves. Diagnostics must never do either.
		try {
			File file = repository.getSettingsFile();
			if (!file.isFile()) line("settings", "missing");
			else if (file.length() > 256 * 1024) line("settings", "oversized");
			else return new JSONObject(FileBrowserSupport.readTextFile(file));
		} catch (IOException | JSONException | RuntimeException | StackOverflowError unavailable) {
			line("settings", "unreadable");
		}
		return null;
	}

	private void pack(Context context, LaunchProfileManager.LaunchProfile profile, JSONObject settings) {
		if (settings != null && !settings.optBoolean(KEY_ANDROID_COMPAT_PACK_ENABLED, true)) {
			line("compat_pack", "disabled");
			return;
		}
		if (profile == null || profile.compatPackId.isEmpty()) {
			line("compat_pack", profile == null ? UNKNOWN : "none");
			return;
		}
		CompatPackManager.CompatPack pack = new CompatPackManager(context).getSelectedPackIgnoringEnabled();
		if (pack == null || !profile.compatPackId.equals(pack.packId)) {
			line("compat_pack", "unavailable");
			return;
		}
		line("compat_pack", switch (pack.packId) {
			case CompatPackReleaseTrust.PACK_ID, CompatPackManager.LEGACY_STEAM_PACK_ID, "sts2-android-offline-bootstrap" -> pack.packId;
			default -> "custom";
		});
		line("compat_ready", pack.ready);
		line("compat_version", version(pack.compatVersion));
		String target = pack.targetId.isEmpty() ? pack.targetVersion : pack.targetId;
		line("compat_target", "offline-any".equals(target) ? target : version(target));
		JSONObject build = pack.manifest.optJSONObject("build_info");
		line("compat_build_commit", build == null ? UNKNOWN : shortHash(build.optString("commit", "")));
		if (build != null && !build.isNull("dirty")) line("compat_build_dirty", build.optBoolean("dirty"));
		JSONObject source = pack.manifest.optJSONObject("installed_source");
		line("compat_zip_sha256_prefix", source == null ? UNKNOWN : digest(source.optString("zip_sha256", "")));
	}

	private void settings(ExtraSettingsRepository repository, JSONObject settings) {
		boolean mods = repository.isModLoadingEnabled(settings);
		line("mods_enabled", mods);
		// mod_list is not an inventory: installed MODs can be unlisted and removed entries can remain.
		line("enabled_mod_count", mods ? UNKNOWN : "0");
		line(KEY_POWER_SAVING_MODE, settings.optBoolean(KEY_POWER_SAVING_MODE, DEFAULT_POWER_SAVING_MODE));
		for (String key : DEFAULT_ON) line(key, settings.optBoolean(key, true));
		for (String key : DEFAULT_OFF) line(key, settings.optBoolean(key, false));
		line(KEY_COMBAT_RENDER_SCALE_PERCENT, getCombatRenderScalePercent(settings));
		int[] size = repository.getVector(settings, "fullscreen_render_size", 0, 0);
		line("fullscreen_render_size", size[0] + "x" + size[1]);
		line("global_scale", settings.optDouble("global_scale", 1.0));
		line("fps_limit", settings.opt("fps_limit") instanceof Number fps ? fps.intValue() : UNKNOWN);
		line("msaa", settings.opt("msaa") instanceof Number msaa ? msaa.intValue() : UNKNOWN);
		mode(settings, "vsync", "off", "on", "adaptive");
		mode(settings, "preload_vfx_mode", "off", "hot", "full");
		mode(settings, "preload_vfx_tree_warmup_scope", "safe", "all");
		mode(settings, "preload_combat_animation_warmup_mode", "off", "safe", "all");
		mode(settings, "preload_shader_mode", "off", "load_resources");
		if (settings.has(KEY_DISPLAY_REFRESH_RATE_MODE)) line(KEY_DISPLAY_REFRESH_RATE_MODE,
			normalizeDisplayRefreshRateMode(settings.optString(KEY_DISPLAY_REFRESH_RATE_MODE)));
		if (settings.has(KEY_SCREEN_ROTATION_MODE)) line(KEY_SCREEN_ROTATION_MODE,
			normalizeScreenRotationMode(settings.optString(KEY_SCREEN_ROTATION_MODE)));
		if (settings.has(KEY_PERFORMANCE_OVERLAY_MODE)) line(KEY_PERFORMANCE_OVERLAY_MODE,
			normalizePerformanceOverlayMode(settings.optString(KEY_PERFORMANCE_OVERLAY_MODE)));
		if (settings.has(KEY_LOG_LEVEL)) line(KEY_LOG_LEVEL, normalizeLogLevel(settings.optString(KEY_LOG_LEVEL)));
	}

	private void mode(JSONObject settings, String key, String fallback, String... options) {
		Object value = settings.opt(key);
		for (String option : options) {
			if (option.equals(value)) {
				line(key, option);
				return;
			}
		}
		line(key, value == null || fallback.equals(value) ? fallback : UNKNOWN);
	}

	private static String version(String value) {
		return VERSION.matcher(value).matches() ? value : UNKNOWN;
	}

	private static String digest(String value) {
		return value.length() == 64 ? shortHash(value) : UNKNOWN;
	}

	private static String shortHash(String value) {
		return HASH.matcher(value).matches() ? value.substring(0, Math.min(12, value.length())) : UNKNOWN;
	}

	private void line(String key, Object value) {
		text.append(key).append('=').append(value).append('\n');
	}
}
