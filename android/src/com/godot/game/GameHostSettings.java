package com.godot.game;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

/** Read once per host transition. Never retain the mutable save or cache across resumes. */
record GameHostSettings(String logLevel, String performanceOverlay, boolean compatEnabled,
		boolean peripheralInput, boolean powerSaving, boolean audioCompatibility,
		String rotation, String refreshRate, boolean inGameOverlay, boolean optimization,
		boolean floatingMouse, boolean floatingKeyboard, boolean builtinKeyboard) {
	static GameHostSettings read(Context context) {
		ExtraSettingsRepository repository = new ExtraSettingsRepository(context);
		JSONObject settings;
		try {
			// The repository migrates legacy keys and synchronizes the device preferences.
			settings = repository.loadSettingsJson();
		} catch (Exception exception) {
			Log.w("Sts2Re", "Unable to read game host settings; using defaults.", exception);
			settings = new JSONObject();
		}
		return new GameHostSettings(
			repository.getConfiguredLogLevel(settings), repository.getPerformanceOverlayMode(settings),
			settings.optBoolean(ExtraSettingsRepository.KEY_ANDROID_COMPAT_PACK_ENABLED, true),
			ExtraSettingsRepository.isPeripheralInput(settings),
			settings.optBoolean(ExtraSettingsRepository.KEY_POWER_SAVING_MODE, ExtraSettingsRepository.DEFAULT_POWER_SAVING_MODE),
			settings.optBoolean("audio_compatibility_mode", false),
			settings.optString(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE, ExtraSettingsRepository.SCREEN_ROTATION_USER_LANDSCAPE),
			settings.has(ExtraSettingsRepository.KEY_DISPLAY_REFRESH_RATE_MODE)
				? settings.optString(ExtraSettingsRepository.KEY_DISPLAY_REFRESH_RATE_MODE)
				: ExtraSettingsPreferences.getDisplayRefreshRateMode(context),
			settings.optBoolean(ExtraSettingsRepository.KEY_IN_GAME_OVERLAY_ENABLED, false),
			settings.optBoolean(ExtraSettingsRepository.KEY_LOW_LEVEL_OPTIMIZATION_ENABLED, true),
			settings.optBoolean(ExtraSettingsRepository.KEY_FLOATING_MOUSE_ENABLED, false),
			settings.optBoolean(ExtraSettingsRepository.KEY_FLOATING_KEYBOARD_ENABLED, false),
			settings.optBoolean(ExtraSettingsRepository.KEY_BUILTIN_FULL_KEYBOARD, false));
	}

	boolean loggingEnabled() {
		return !ExtraSettingsRepository.LOG_LEVEL_OFF.equals(logLevel);
	}
}
