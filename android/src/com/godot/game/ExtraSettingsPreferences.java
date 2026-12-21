package com.godot.game;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Map;

import static com.godot.game.ExtraSettingsRepository.KEY_PERFORMANCE_OVERLAY_MODE;
import static com.godot.game.ExtraSettingsRepository.LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED;

public final class ExtraSettingsPreferences {
	private static final String PREFERENCES_NAME = "sts2_extra_settings";
	private static final String KEY_FIRST_RUN_SETUP_COMPLETED = "first_run_setup_completed";
	private static final String KEY_LAST_SELECTED_MAIN_TAB = "last_selected_main_tab";
	public static final String LAUNCHER_STARTUP_SETTINGS = "settings";
	public static final String LAUNCHER_STARTUP_GAME = "game";

	private static final String KEY_UPDATE_CHECK_ENABLED = "update_check_enabled";
	private static final String KEY_LAUNCHER_STARTUP_BEHAVIOR = "launcher_startup_behavior";
	private static final String KEY_BIONIC_STEAM_ID = "bionic_steam_approved_steamid_v1";
	private static final String KEY_LOG_LEVEL = "log_level";
	private static final String KEY_PERFORMANCE_RECORDING = "android_performance_recording_enabled";
	private static final String KEY_DISPLAY_REFRESH_RATE_MODE = "android_display_refresh_rate_mode";
	private static final String LEGACY_KEY_HIGH_REFRESH_RATE_ENABLED = "android_high_refresh_rate_enabled";

	private ExtraSettingsPreferences() {
	}

	public static boolean isFirstRunSetupCompleted(Context context) {
		return getPreferences(context).getBoolean(KEY_FIRST_RUN_SETUP_COMPLETED, false);
	}

	public static void setFirstRunSetupCompleted(Context context, boolean completed) {
		getPreferences(context).edit().putBoolean(KEY_FIRST_RUN_SETUP_COMPLETED, completed).apply();
	}

	public static int getLastSelectedMainTab(Context context, int fallbackItemId) {
		return getPreferences(context).getInt(KEY_LAST_SELECTED_MAIN_TAB, fallbackItemId);
	}

	public static void setLastSelectedMainTab(Context context, int itemId) {
		getPreferences(context).edit().putInt(KEY_LAST_SELECTED_MAIN_TAB, itemId).apply();
	}

	public static boolean isUpdateCheckEnabled(Context context) {
		return getPreferences(context).getBoolean(KEY_UPDATE_CHECK_ENABLED, true);
	}

	public static void setUpdateCheckEnabled(Context context, boolean enabled) {
		getPreferences(context).edit().putBoolean(KEY_UPDATE_CHECK_ENABLED, enabled).apply();
	}

	// The consent itself selects Steam. A missing key is local; no profile or save can opt in.
	static String getBionicSteamId(Context context) {
		return getPreferences(context).getString(KEY_BIONIC_STEAM_ID, null);
	}

	static void setBionicSteamId(Context context, String steamId) {
		getPreferences(context).edit().putString(KEY_BIONIC_STEAM_ID, steamId).apply();
	}

	public static String getLauncherStartupBehavior(Context context) {
		return normalizeLauncherStartupBehavior(getPreferences(context).getString(KEY_LAUNCHER_STARTUP_BEHAVIOR, LAUNCHER_STARTUP_SETTINGS));
	}

	public static void setLauncherStartupBehavior(Context context, String behavior) {
		getPreferences(context).edit().putString(KEY_LAUNCHER_STARTUP_BEHAVIOR, normalizeLauncherStartupBehavior(behavior)).apply();
	}

	private static String normalizeLauncherStartupBehavior(String behavior) {
		if (LAUNCHER_STARTUP_GAME.equals(behavior)) {
			return LAUNCHER_STARTUP_GAME;
		}
		return LAUNCHER_STARTUP_SETTINGS;
	}

	public static String getLogLevel(Context context, String fallback) {
		String value = getPreferences(context).getString(KEY_LOG_LEVEL, fallback);
		return value == null ? fallback : value;
	}

	public static void setLogLevel(Context context, String logLevel) {
		getPreferences(context).edit().putString(KEY_LOG_LEVEL, logLevel).apply();
	}

	// Device diagnostics must not be enabled by importing a save or changing game profiles.
	static boolean isPerformanceRecordingEnabled(Context context) {
		return getPreferences(context).getBoolean(KEY_PERFORMANCE_RECORDING, false);
	}

	static void setPerformanceRecordingEnabled(Context context, boolean enabled) {
		getPreferences(context).edit().putBoolean(KEY_PERFORMANCE_RECORDING, enabled).apply();
	}

	public static String getPerformanceOverlayMode(Context context) {
		Map<String, ?> values = getPreferences(context).getAll();
		Object rawMode = values.get(KEY_PERFORMANCE_OVERLAY_MODE);
		boolean hasLegacy = values.containsKey(LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED);
		String mode = values.containsKey(KEY_PERFORMANCE_OVERLAY_MODE)
			? ExtraSettingsRepository.normalizePerformanceOverlayMode(rawMode instanceof String ? (String) rawMode : null)
			: ExtraSettingsRepository.legacyPerformanceOverlayMode(Boolean.TRUE.equals(values.get(LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED)));
		if (hasLegacy || (rawMode != null && !mode.equals(rawMode))) {
			setPerformanceOverlayMode(context, mode);
		}
		return mode;
	}

	static void setPerformanceOverlayMode(Context context, String mode) {
		getPreferences(context).edit()
			.putString(KEY_PERFORMANCE_OVERLAY_MODE, mode)
			.remove(LEGACY_KEY_PERFORMANCE_OVERLAY_ENABLED)
			.apply();
	}

	public static String getDisplayRefreshRateMode(Context context) {
		SharedPreferences preferences = getPreferences(context);
		boolean hasMode = preferences.contains(KEY_DISPLAY_REFRESH_RATE_MODE);
		if (hasMode) {
			String rawMode;
			try {
				rawMode = preferences.getString(KEY_DISPLAY_REFRESH_RATE_MODE, null);
			} catch (ClassCastException ignored) {
				rawMode = null;
			}
			String normalized = ExtraSettingsRepository.normalizeDisplayRefreshRateMode(rawMode);
			if (!normalized.equals(rawMode) || preferences.contains(LEGACY_KEY_HIGH_REFRESH_RATE_ENABLED)) {
				preferences.edit()
					.putString(KEY_DISPLAY_REFRESH_RATE_MODE, normalized)
					.remove(LEGACY_KEY_HIGH_REFRESH_RATE_ENABLED)
					.apply();
			}
			return normalized;
		}

		if (preferences.contains(LEGACY_KEY_HIGH_REFRESH_RATE_ENABLED)) {
			boolean enabled;
			try {
				enabled = preferences.getBoolean(LEGACY_KEY_HIGH_REFRESH_RATE_ENABLED, true);
			} catch (ClassCastException ignored) {
				enabled = true;
			}
			String migrated = enabled
				? ExtraSettingsRepository.DISPLAY_REFRESH_RATE_HIGH
				: ExtraSettingsRepository.DISPLAY_REFRESH_RATE_SYSTEM;
			preferences.edit()
				.putString(KEY_DISPLAY_REFRESH_RATE_MODE, migrated)
				.remove(LEGACY_KEY_HIGH_REFRESH_RATE_ENABLED)
				.apply();
			return migrated;
		}
		return ExtraSettingsRepository.DISPLAY_REFRESH_RATE_HIGH;
	}

	public static void setDisplayRefreshRateMode(Context context, String mode) {
		String normalized = ExtraSettingsRepository.normalizeDisplayRefreshRateMode(mode);
		getPreferences(context).edit()
			.putString(KEY_DISPLAY_REFRESH_RATE_MODE, normalized)
			.remove(LEGACY_KEY_HIGH_REFRESH_RATE_ENABLED)
			.apply();
	}

	private static SharedPreferences getPreferences(Context context) {
		return context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
	}
}
