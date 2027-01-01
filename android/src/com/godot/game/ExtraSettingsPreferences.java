package com.godot.game;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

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
	private static final String LEGACY_BIONIC_STEAM_ID = "bionic_steam_approved_steamid_v1";
	private static final String BIONIC_STEAM_PROFILE = "bionic_steam_profile.";
	private static final String KEY_LOG_LEVEL = "log_level";
	private static final String KEY_PERFORMANCE_RECORDING = "android_performance_recording_enabled";
	private static final String KEY_SWAPPED_GAMEPADS = "android_swapped_gamepad_descriptors";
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

	// Only the device can grant access. Importing an instance or a save cannot opt it in.
	static String getBionicSteamId(Context context, String profileId) {
		return !BionicSteamMode.SUPPORTED || profileId.isEmpty() ? null : getPreferences(context).getString(BIONIC_STEAM_PROFILE + profileId, null);
	}

	static void setBionicSteamId(Context context, String profileId, String steamId) {
		if (!BionicSteamMode.SUPPORTED && steamId != null) return;
		getPreferences(context).edit().putString(BIONIC_STEAM_PROFILE + profileId, steamId).apply();
	}

	// Run before bootstrap can select a different profile. Never grant the old device-wide
	// approval to every profile, or to a future profile on a device with no selection.
	static void migrateLegacySteamApproval(Context context) {
		SharedPreferences prefs = getPreferences(context);
		if (!BionicSteamMode.SUPPORTED) {
			// Do not let a later ARM install grant a device-wide approval to a different profile.
			if (prefs.contains(LEGACY_BIONIC_STEAM_ID)) prefs.edit().remove(LEGACY_BIONIC_STEAM_ID).apply();
			return;
		}
		String approved = prefs.getString(LEGACY_BIONIC_STEAM_ID, null);
		if (approved == null) return;
		LaunchProfileManager profiles = new LaunchProfileManager(context);
		String profileId = profiles.getSelectedProfileId();
		SharedPreferences.Editor edit = prefs.edit().remove(LEGACY_BIONIC_STEAM_ID);
		if (!profileId.isEmpty() && !prefs.contains(BIONIC_STEAM_PROFILE + profileId)
				&& new File(new File(profiles.getProfilesRootDir(), profileId), LaunchProfileManager.PROFILE_FILE_NAME).isFile()) {
			edit.putString(BIONIC_STEAM_PROFILE + profileId, approved);
		}
		edit.apply();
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

	// Android can reuse input IDs after a disconnect. Only descriptors persist across launches.
	static Set<String> swappedGamepads(Context context) {
		return getPreferences(context).getStringSet(KEY_SWAPPED_GAMEPADS, Collections.emptySet());
	}

	static void setGamepadSwap(Context context, String descriptor, boolean enabled) {
		Set<String> swapped = new HashSet<>(swappedGamepads(context));
		if (enabled) swapped.add(descriptor);
		else swapped.remove(descriptor);
		getPreferences(context).edit().putStringSet(KEY_SWAPPED_GAMEPADS, swapped).apply();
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
