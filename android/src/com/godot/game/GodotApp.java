/**************************************************************************/
/*  GodotApp.java                                                         */
/**************************************************************************/
/*                         This file is part of:                          */
/*                             GODOT ENGINE                               */
/*                        https://godotengine.org                         */
/**************************************************************************/
/* Copyright (c) 2014-present Godot Engine contributors (see AUTHORS.md). */
/* Copyright (c) 2007-2014 Juan Linietsky, Ariel Manzur.                  */
/*                                                                        */
/* Permission is hereby granted, free of charge, to any person obtaining  */
/* a copy of this software and associated documentation files (the        */
/* "Software"), to deal in the Software without restriction, including    */
/* without limitation the rights to use, copy, modify, merge, publish,    */
/* distribute, sublicense, and/or sell copies of the Software, and to     */
/* permit persons to whom the Software is furnished to do so, subject to  */
/* the following conditions:                                              */
/*                                                                        */
/* The above copyright notice and this permission notice shall be         */
/* included in all copies or substantial portions of the Software.        */
/*                                                                        */
/* THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,        */
/* EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF     */
/* MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. */
/* IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY   */
/* CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT,   */
/* TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE      */
/* SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.                 */
/**************************************************************************/

package com.godot.game;

import org.godotengine.godot.Godot;
import org.godotengine.godot.GodotActivity;
import org.godotengine.godot.GodotFragment;
import org.godotengine.godot.input.GodotInputHandler;
import org.godotengine.godot.plugin.GodotPlugin;

import org.fmod.FMOD;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;

import org.json.JSONObject;

import androidx.activity.EdgeToEdge;
import androidx.core.splashscreen.SplashScreen;
import androidx.lifecycle.Lifecycle;

import com.godot.game.steam.cloud.SteamCleanExitTracker;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Template activity for Godot Android builds.
 * Feel free to extend and modify this class for your custom logic.
 */
public class GodotApp extends GodotActivity {
	private static final String TAG = "Sts2Re";
	private static final String SETTINGS_FILE_NAME = "settings.save";
	private static final String SOFT_KEYBOARD_SHORTCUT_SETTING_KEY = ExtraSettingsRepository.KEY_VOLUME_UP_SOFT_KEYBOARD;
	private static final String PCK_FILE_NAME = PayloadManager.PCK_FILE_NAME;
	private static final int MAX_GODOT_LOG_FILES = 5;

	private static volatile GodotApp currentInstance;
	private static volatile boolean currentWindowFocused;
	private static volatile boolean currentResumed;
	private File gameDir;
	private boolean redirectingBeforeEngine;
	private android.view.OrientationEventListener orientationEventListener;
	private InGameOverlayController inGameOverlayController;
	private final HighRefreshRateController highRefreshRateController = new HighRefreshRateController();
	private boolean peripheralInput;
	private boolean powerSavingModeAtLaunch = ExtraSettingsRepository.DEFAULT_POWER_SAVING_MODE;
	private FloatingMouseInputController floatingMouseInputController;
	private BuiltinKeyboardController builtinKeyboardController;
	private PerformanceRecorder performanceRecorder;
	private GodotKeyboardHost keyboardHostPlugin;
	private GodotInputSourceHost inputSourceHostPlugin;
	private GodotMixerHost mixerHostPlugin;
	private boolean audioCompatibilityMode;
	private BionicSteam bionicSteam;
	private volatile NativeGameLoadingScreen nativeLoadingScreen;
	private String nativeLoadingRuntime;
	private String nativeLoadingRenderer;
	private volatile int nativeLoadingProgress;
	private volatile int nativeLoadingDescriptionRes = R.string.native_loading_starting;
	private boolean nativeLoadingScreenDismissed;

	static {
		Log.i(TAG, "DIAG GodotApp static init begin versionCode=" + BuildConfig.VERSION_CODE + " versionName=" + BuildConfig.VERSION_NAME + " flavor=" + BuildConfig.FLAVOR);
		try {
			System.loadLibrary("fmod");
			System.loadLibrary("fmodstudio");
		} catch (UnsatisfiedLinkError error) {
			Log.w(TAG, "Unable to preload FMOD libraries; continuing so settings/diagnostics can still open.", error);
		}
		try {
			System.loadLibrary("monomod_android_libc_shim");
			Log.i(TAG, "Loaded MonoMod Android libc shim.");
		} catch (UnsatisfiedLinkError error) {
			Log.w(TAG, "Unable to preload MonoMod Android libc shim; Harmony may fail on ROMs requiring executable-page patch fallback.", error);
		}
		Log.i(TAG, "DIAG GodotApp static init end");
	}

	private final Runnable updateWindowAppearance = () -> {
		Godot godot = getGodot();
		if (godot != null) {
			godot.enableImmersiveMode(godot.isInImmersiveMode(), true);
			godot.enableEdgeToEdge(godot.isInEdgeToEdgeMode(), true);
			godot.setSystemBarsAppearance();
		}
	};

	@Override
	public void onCreate(Bundle savedInstanceState) {
		Log.i(TAG, "DIAG GodotApp.onCreate begin savedInstanceState=" + (savedInstanceState != null) + " intent=" + describeIntent(getIntent()));
		updateNativeLoadingState(5, R.string.native_loading_starting);
		if (!ExtraSettingsPreferences.isFirstRunSetupCompleted(this)) {
			Log.i("GODOT", "First-run setup is incomplete; redirecting GodotApp launch to GameSettingsActivity.");
			Intent settingsIntent = new Intent(this, GameSettingsActivity.class);
			redirectBeforeGodot(settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
			return;
		}

		GameLaunchPreparationManager preparation = new GameLaunchPreparationManager(this);
		GameLaunchPreparationManager.PreparedLaunch launch = preparation.takePreparedLaunch(getIntent());
		if (launch == null) {
			deferLaunch();
			return;
		}
		try {
			updateNativeLoadingState(15, R.string.native_loading_verifying);
			preparation.verifyPreparedFiles();
		} catch (IOException changed) {
			Log.w(TAG, "Prepared artifacts changed; returning to background preparation.", changed);
			deferLaunch();
			return;
		}
		try {
			// Never roll back an interrupted install on the UI thread. A clean lease is held
			// through native creation so an installer cannot slip in after the final check.
			boolean started = new ModInstallStore(getFilesDir(), launch.modsRoot()).withCleanRoot(() -> {
				updateNativeLoadingState(22, R.string.native_loading_configuring);
				configureGameBeforeGodot(launch.steamId());
				updateNativeLoadingState(62, R.string.native_loading_engine);
				super.onCreate(savedInstanceState);
			});
			if (!started) {
				deferLaunch();
				return;
			}
		} catch (ModInstallStore.BusyException busy) {
			Log.i(TAG, "MOD installation still in progress; deferring Godot startup.");
			deferLaunch();
			return;
		} catch (IOException exception) {
			throw new IllegalStateException("Cannot start Godot before MOD installation recovery succeeds.", exception);
		}
		applyConfiguredScreenOrientation();
		currentInstance = this;
		currentWindowFocused = hasWindowFocus();
		logGodotAppLaunchSnapshot("onCreate_after_super");
		requestDisplayRefreshRate("onCreate_after_super");
		scheduleInGameOverlayAttach("onCreate_after_super");
		if (!peripheralInput) {
			floatingMouseInputController = new FloatingMouseInputController(this);
			builtinKeyboardController = new BuiltinKeyboardController(this);
		}
		Log.i(TAG, "DIAG GodotApp.onCreate end windowFocused=" + currentWindowFocused);
	}

	private void deferLaunch() {
		redirectBeforeGodot(copyRetryArguments(getIntent(), new Intent(this, GodotLaunchRetryActivity.class)));
	}

	private void configureGameBeforeGodot(String steamId) {
		updateNativeLoadingState(25, R.string.native_loading_configuring);
		AndroidRuntimeEnvironment.configure(this, TAG);
		String runtime = AndroidRuntimeEnvironment.loadRuntime(this);
		if (steamId != null) {
			bionicSteam = new BionicSteam(this);
			bionicSteam.start(steamId);
		}
		Sts2LogcatCollector.startForSelectedProfile(this);
		GodotInputHandler.setSwappedGamepadsForLaunch(ExtraSettingsPreferences.swappedGamepads(this));
		gameDir = new LaunchProfileManager(this).getSelectedGameDir();
		logGodotAppLaunchSnapshot("onCreate_after_logcat_start");
		GlesShaderCache.Mode cacheMode = RendererPreference.getShaderCacheMode(this);
		String renderer = RendererPreference.getSelectedRenderer(this);
		nativeLoadingRuntime = "coreclr".equals(runtime) ? "CoreCLR" : "Mono";
		nativeLoadingRenderer = RendererPreference.RENDERER_VULKAN.equals(renderer) ? "Vulkan" : "OpenGL ES";
		updateNativeLoadingState(40, R.string.native_loading_renderer);
		try {
			GlesShaderCache.apply(getFilesDir(), renderer, cacheMode);
			Log.i(TAG, "GLES shader cache policy: renderer=" + renderer + " requested=" + cacheMode.value);
		} catch (IOException exception) {
			Log.w(TAG, "Could not apply GLES shader cache policy: renderer=" + renderer + " requested=" + cacheMode.value, exception);
		}
		SplashScreen.installSplashScreen(this);
		StartupHealthTracker.markGameLaunchStarted(this);
		applyConfiguredScreenOrientation();
		EdgeToEdge.enable(this);
		updateNativeLoadingState(50, R.string.native_loading_audio);
		try {
			JSONObject settings = new ExtraSettingsRepository(this).loadSettingsJson();
			// The full pack selects its Harmony patches once, before the game enters the tree.
			peripheralInput = ExtraSettingsRepository.isPeripheralInput(settings);
			powerSavingModeAtLaunch = settings.optBoolean(ExtraSettingsRepository.KEY_POWER_SAVING_MODE, ExtraSettingsRepository.DEFAULT_POWER_SAVING_MODE);
			audioCompatibilityMode = settings.optBoolean("audio_compatibility_mode", false);
		} catch (Exception exception) {
			Log.w(TAG, "Unable to read launch settings; using defaults.", exception);
		}
		try {
			FMOD.setAudioCompatibilityMode(audioCompatibilityMode);
			FMOD.init(this);
		} catch (Throwable throwable) {
			Log.w(TAG, "FMOD init failed; continuing so launcher diagnostics remain available.", throwable);
		}
		logGodotAppLaunchSnapshot("onCreate_before_super");
	}

	private void redirectBeforeGodot(Intent target) {
		redirectingBeforeEngine = true;
		// Never restore a saved engine fragment on a denied launch. setContentView below
		// provides the fragment GodotActivity requires without letting it reach onCreate.
		super.onCreate(null);
		startActivity(target);
		finish();
	}

	@Override
	public void setContentView(int layoutResId) {
		super.setContentView(layoutResId);
		if (redirectingBeforeEngine) {
			// The 4.5.1 template reuses a GodotFragment already in this container. Cap it
			// in the *same* transaction as add: even a transient CREATED starts the engine.
			GodotFragment dormant = new GodotFragment();
			getSupportFragmentManager().beginTransaction()
				.setReorderingAllowed(true)
				.add(org.godotengine.godot.R.id.godot_fragment_container, dormant)
				.setMaxLifecycle(dormant, Lifecycle.State.INITIALIZED)
				.commitNow();
			return;
		}
		attachNativeLoadingScreen();
		updateNativeLoadingState(68, R.string.native_loading_surface);
	}

	private void attachNativeLoadingScreen() {
		if (nativeLoadingScreen != null || nativeLoadingScreenDismissed) {
			return;
		}
		View content = findViewById(android.R.id.content);
		if (!(content instanceof ViewGroup)) {
			Log.w(TAG, "Unable to attach native loading screen: content root is unavailable.");
			return;
		}
		NativeGameLoadingScreen screen = new NativeGameLoadingScreen(this, nativeLoadingRuntime, nativeLoadingRenderer);
		nativeLoadingScreen = screen;
		((ViewGroup) content).addView(screen, new ViewGroup.LayoutParams(
			ViewGroup.LayoutParams.MATCH_PARENT,
			ViewGroup.LayoutParams.MATCH_PARENT
		));
		screen.update(nativeLoadingProgress, getString(nativeLoadingDescriptionRes));
	}

	private void updateNativeLoadingState(int progress, int descriptionRes) {
		int nextProgress = Math.max(nativeLoadingProgress, Math.max(0, Math.min(100, progress)));
		nativeLoadingProgress = nextProgress;
		nativeLoadingDescriptionRes = descriptionRes;
		NativeGameLoadingScreen screen = nativeLoadingScreen;
		if (screen == null) {
			return;
		}
		runOnUiThread(() -> {
			if (nativeLoadingScreen == screen) {
				screen.update(nextProgress, getString(descriptionRes));
			}
		});
	}

	private void dismissNativeLoadingScreen() {
		NativeGameLoadingScreen screen = nativeLoadingScreen;
		nativeLoadingScreen = null;
		nativeLoadingScreenDismissed = true;
		if (screen != null) {
			screen.dismiss();
		}
	}

	private void scheduleInGameOverlayAttach(String reason) {
		View decor = getWindow() == null ? null : getWindow().getDecorView();
		if (decor == null) {
			return;
		}
		decor.post(() -> {
			try {
				if (inGameOverlayController == null) {
					inGameOverlayController = new InGameOverlayController(this);
				}
				inGameOverlayController.attach();
				Log.i(TAG, "In-game overlay attach requested (" + reason + ")");
			} catch (Exception exception) {
				Log.w(TAG, "Unable to attach in-game overlay (" + reason + ")", exception);
			}
		});
	}

	private String describeIntent(Intent intent) {
		if (intent == null) {
			return "null";
		}
		Bundle extras = intent.getExtras();
		return "action=" + intent.getAction()
			+ "; data=" + intent.getDataString()
			+ "; flags=0x" + Integer.toHexString(intent.getFlags())
			+ "; extras=" + (extras == null ? "null" : extras.keySet().toString());
	}

	private void logGodotAppLaunchSnapshot(String phase) {
		try {
			LaunchProfileManager manager = new LaunchProfileManager(this);
			LaunchProfileManager.LaunchProfile profile = manager.getSelectedProfile();
			LaunchProfileManager.GamePayload payload = profile == null ? null : profile.payload;
			CompatPackManager compatManager = new CompatPackManager(this);
			CompatPackManager.CompatPack pack = null;
			try {
				pack = compatManager.getSelectedPack();
			} catch (Exception exception) {
				Log.w(TAG, "DIAG GodotApp selected pack lookup failed phase=" + phase, exception);
			}
			File publishDir = new File(getFilesDir(), ".godot/mono/publish/arm64");
			Log.i(TAG,
				"DIAG GodotApp snapshot phase=" + phase
					+ " filesDir=" + getFilesDir().getAbsolutePath()
					+ " selectedProfileId=" + manager.getSelectedProfileId()
					+ " profile=" + describeProfile(profile)
					+ " payload=" + describePayload(payload)
					+ " compatEnabled=" + compatManager.isCompatPackEnabled()
					+ " selectedCompatId=" + manager.getSelectedCompatPackId()
					+ " selectedCompatTargetId=" + manager.getSelectedCompatTargetId()
					+ " selectedPack=" + describeCompatPack(pack)
					+ " gameDir=" + describeFile(manager.getSelectedGameDir())
					+ " selectedInstanceJson=" + describeFile(new File(getFilesDir(), "launcher/selected_instance.json"))
					+ " selectedCompatJson=" + describeFile(new File(getFilesDir(), "launcher/selected_compat_pack.json"))
					+ " stagedOverlay=" + describeFile(new File(getFilesDir(), "port_compat.pck"))
					+ " publishDir=" + describeFile(publishDir));
			logPublishSnapshot(publishDir, phase);
			logSmallFileText(new File(getFilesDir(), "launcher/selected_instance.json"), phase, "selected_instance_json");
			logSmallFileText(new File(getFilesDir(), "launcher/selected_compat_pack.json"), phase, "selected_compat_json");
		} catch (Exception exception) {
			Log.w(TAG, "DIAG GodotApp snapshot failed phase=" + phase, exception);
		}
	}

	private String describeProfile(LaunchProfileManager.LaunchProfile profile) {
		if (profile == null) {
			return "null";
		}
		return "id=" + safe(profile.id)
			+ ",payloadId=" + safe(profile.payloadId)
			+ ",compatPackId=" + safe(profile.compatPackId)
			+ ",compatTargetId=" + safe(profile.compatTargetId)
			+ ",saveMode=" + safe(profile.saveMode)
			+ ",modsMode=" + safe(profile.modsMode)
			+ ",ready=" + profile.ready
			+ ",dir=" + describeFile(profile.dir);
	}

	private String describePayload(LaunchProfileManager.GamePayload payload) {
		if (payload == null) {
			return "null";
		}
		return "id=" + safe(payload.id)
			+ ",version=" + safe(payload.version)
			+ ",commit=" + safe(payload.commit)
			+ ",ready=" + payload.ready
			+ ",dllSha=" + shortText(payload.sts2DllSha256)
			+ ",pckSha=" + shortText(payload.pckSha256)
			+ ",gameDir=" + describeFile(payload.gameDir);
	}

	private String describeCompatPack(CompatPackManager.CompatPack pack) {
		if (pack == null) {
			return "null";
		}
		return "id=" + safe(pack.packId)
			+ ",targetId=" + safe(pack.targetId)
			+ ",kind=" + safe(pack.packKind)
			+ ",matchMode=" + safe(pack.matchMode)
			+ ",version=" + safe(pack.compatVersion)
			+ ",target=" + safe(pack.targetLabel())
			+ ",ready=" + pack.ready
			+ ",dir=" + describeFile(pack.dir)
			+ ",dll=" + describeFile(pack.dllFile)
			+ ",overlay=" + describeFile(pack.overlayPckFile);
	}

	private void logPublishSnapshot(File publishDir, String phase) {
		String[] importantNames = new String[] {
			"STS2Mobile.dll",
			"0Harmony.dll",
			"MonoMod.Core.dll",
			"MonoMod.Utils.dll",
			"MonoMod.Iced.dll",
			"GodotSharp.dll",
			"sts2.dll",
			"sts2.deps.json",
			"sts2.runtimeconfig.json"
		};
		StringBuilder builder = new StringBuilder("DIAG GodotApp publish_snapshot phase=").append(phase).append(" dir=").append(describeFile(publishDir));
		for (String name : importantNames) {
			builder.append("; ").append(name).append("=").append(describeFile(new File(publishDir, name)));
		}
		builder.append("; entries=").append(listDirectorySample(publishDir, 40));
		Log.i(TAG, builder.toString());
	}

	private void logSmallFileText(File file, String phase, String label) {
		try {
			if (file == null || !file.isFile()) {
				Log.i(TAG, "DIAG GodotApp " + label + " phase=" + phase + " file=" + describeFile(file));
				return;
			}
			String text = readTextFile(file);
			if (text.length() > 4000) {
				text = text.substring(0, 4000) + "...<truncated>";
			}
			Log.i(TAG, "DIAG GodotApp " + label + " phase=" + phase + " file=" + describeFile(file) + " text=" + text.replace('\n', ' '));
		} catch (Exception exception) {
			Log.w(TAG, "DIAG GodotApp failed to read " + label + " phase=" + phase, exception);
		}
	}

	private String listDirectorySample(File dir, int limit) {
		if (dir == null) {
			return "null";
		}
		File[] files = dir.listFiles();
		if (files == null) {
			return "list_null";
		}
		List<String> names = new ArrayList<>();
		for (File file : files) {
			String suffix = file.isDirectory() ? "/" : "(" + file.length() + ")";
			names.add(file.getName() + suffix);
		}
		names.sort(String.CASE_INSENSITIVE_ORDER);
		if (names.size() > limit) {
			return names.subList(0, limit).toString() + " ... total=" + names.size();
		}
		return names.toString();
	}

	private String describeFile(File file) {
		if (file == null) {
			return "null";
		}
		return file.getAbsolutePath()
			+ "{exists=" + file.exists()
			+ ",file=" + file.isFile()
			+ ",dir=" + file.isDirectory()
			+ ",bytes=" + (file.isFile() ? file.length() : -1L)
			+ ",mtime=" + (file.exists() ? file.lastModified() : -1L)
			+ "}";
	}

	private String safe(String value) {
		return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ');
	}

	private String shortText(String value) {
		if (value == null || value.isEmpty()) {
			return "";
		}
		return value.substring(0, Math.min(12, value.length()));
	}

	@Override
	public List<String> getCommandLine() {
		List<String> superCommandLine = super.getCommandLine();
		Log.i(TAG, "DIAG GodotApp.getCommandLine super=" + superCommandLine);
		List<String> commandLine = new ArrayList<>(superCommandLine);
		Collections.addAll(commandLine, RendererPreference.buildGodotCommandLineArgs(this));
		writePerformanceOverlayLaunchFlag();
		appendGodotLogFileCommandLineArgs(commandLine);
		BionicSteamMode.appendPlatformArguments(commandLine, bionicSteam != null);
		appendSts2LogLevelCommandLineArgs(commandLine);
		File pckFile = new File(getGameDir(), PCK_FILE_NAME);
		if (pckFile.isFile()) {
			String pckPath = pckFile.getAbsolutePath();
			commandLine.add("--main-pack");
			commandLine.add(pckPath);
			// Godot 4.5 consumes the two arguments above. Mods can read this form via OS.GetCmdlineArgs().
			commandLine.add("--main-pack=" + pckPath);
			Log.i(TAG, "Loading imported game PCK: " + pckPath);
			appendAndroidLaunchLog("Loading imported game PCK: " + pckPath);
		} else {
			String bootstrapPck = extractBootstrapPck();
			if (bootstrapPck != null) {
				commandLine.add("--main-pack");
				commandLine.add(bootstrapPck);
				Log.i(TAG, "Using bootstrap PCK because no imported payload is ready.");
				appendAndroidLaunchLog("Using bootstrap PCK because no imported payload is ready: " + bootstrapPck);
			} else {
				Log.w(TAG, "No imported PCK and no bootstrap PCK asset available.");
				appendAndroidLaunchLog("No imported PCK and no bootstrap PCK asset available.");
			}
		}
		Log.i(TAG, "DIAG GodotApp.getCommandLine final=" + commandLine);
		appendAndroidLaunchLog("Final Godot command line: " + commandLine);
		logGodotAppLaunchSnapshot("getCommandLine_final");
		return commandLine;
	}

	private void writePerformanceOverlayLaunchFlag() {
		File flag = new File(new File(getFilesDir(), "launcher"), "enable_debug_menu.flag");
		try {
			ensureDirectory(flag.getParentFile());
			String mode = new ExtraSettingsRepository(this).getPerformanceOverlayModeForLaunch();
			if (!ExtraSettingsRepository.PERFORMANCE_OVERLAY_OFF.equals(mode)) {
				try (OutputStream outputStream = new FileOutputStream(flag, false)) {
					outputStream.write((mode + "\n").getBytes(StandardCharsets.UTF_8));
				}
				Log.i(TAG, "STS2 performance overlay mode: " + mode);
				appendAndroidLaunchLog("STS2 performance overlay mode: " + mode);
			} else if (flag.exists() && !flag.delete()) {
				Log.w(TAG, "Unable to remove STS2 performance overlay launch flag: " + flag.getAbsolutePath());
			}
		} catch (Exception exception) {
			Log.w(TAG, "Unable to update STS2 performance overlay launch flag.", exception);
		}
	}

	private void appendGodotLogFileCommandLineArgs(List<String> commandLine) {
		if (ExtraSettingsRepository.LOG_LEVEL_OFF.equals(new ExtraSettingsRepository(this).getLogLevelForLaunch())) {
			Log.i(TAG, "Godot runtime log file disabled by log level setting.");
			appendAndroidLaunchLog("Godot --log-file disabled by log level setting.");
			return;
		}
		File logsDir = new LaunchProfileManager(this).getSelectedLogsRootDir();
		File godotLogFile = new File(logsDir, "godot.log");
		try {
			ensureDirectory(logsDir);
			rotateGodotLogIfNeeded(logsDir, godotLogFile);
			commandLine.add("--log-file");
			commandLine.add(godotLogFile.getAbsolutePath());
			Log.i(TAG, "Writing Godot runtime log to: " + godotLogFile.getAbsolutePath());
			appendAndroidLaunchLog("Configured Godot --log-file: " + godotLogFile.getAbsolutePath());
		} catch (Exception exception) {
			Log.w(TAG, "Unable to configure Godot runtime log file.", exception);
		}
	}

	private void appendSts2LogLevelCommandLineArgs(List<String> commandLine) {
		String configuredLevel = new ExtraSettingsRepository(this).getLogLevelForLaunch();
		if (ExtraSettingsRepository.LOG_LEVEL_OFF.equals(configuredLevel)) {
			Log.i(TAG, "STS2 runtime log command line disabled by log level setting.");
			appendAndroidLaunchLog("STS2 runtime log command line disabled by log level setting.");
			return;
		}
		String commandLineLevel = toSts2LogLevelArgument(configuredLevel);
		String[] logTypes = new String[] { "Generic", "Network", "Actions", "GameSync", "VisualSync" };
		for (String logType : logTypes) {
			commandLine.add("-log");
			commandLine.add(logType);
			commandLine.add(commandLineLevel);
		}
		Log.i(TAG, "Configured STS2 runtime log level: " + commandLineLevel);
		appendAndroidLaunchLog("Configured STS2 runtime log level: " + commandLineLevel);
	}

	private String toSts2LogLevelArgument(String value) {
		String normalized = ExtraSettingsRepository.normalizeLogLevel(value);
		if (ExtraSettingsRepository.LOG_LEVEL_VERY_DEBUG.equals(normalized)) {
			return "VeryDebug";
		}
		if (ExtraSettingsRepository.LOG_LEVEL_DEBUG.equals(normalized)) {
			return "Debug";
		}
		return "Info";
	}

	private void rotateGodotLogIfNeeded(File logsDir, File godotLogFile) {
		if (!godotLogFile.isFile() || godotLogFile.length() <= 0) {
			return;
		}
		File archivedLogFile = buildArchivedGodotLogFile(logsDir, godotLogFile.lastModified());
		if (godotLogFile.renameTo(archivedLogFile)) {
			Log.i(TAG, "Archived previous Godot log to: " + archivedLogFile.getAbsolutePath());
			appendAndroidLaunchLog("Archived previous Godot log to: " + archivedLogFile.getAbsolutePath());
			pruneArchivedGodotLogs(logsDir);
		} else {
			Log.w(TAG, "Unable to archive previous Godot log: " + godotLogFile.getAbsolutePath());
		}
	}

	private File buildArchivedGodotLogFile(File logsDir, long timestampMillis) {
		String timestamp = new SimpleDateFormat("yyyy-MM-dd'T'HH.mm.ss", Locale.US).format(new java.util.Date(Math.max(0L, timestampMillis)));
		File candidate = new File(logsDir, "godot" + timestamp + ".log");
		int suffix = 1;
		while (candidate.exists()) {
			candidate = new File(logsDir, "godot" + timestamp + "-" + suffix + ".log");
			suffix++;
		}
		return candidate;
	}

	private void pruneArchivedGodotLogs(File logsDir) {
		File[] archivedLogs = logsDir.listFiles((dir, name) -> name != null && name.matches("godot\\d{4}-\\d{2}-\\d{2}T\\d{2}\\.\\d{2}\\.\\d{2}(?:-\\d+)?\\.log"));
		if (archivedLogs == null || archivedLogs.length <= MAX_GODOT_LOG_FILES - 1) {
			return;
		}
		Arrays.sort(archivedLogs, Comparator.comparingLong(File::lastModified).reversed());
		for (int i = MAX_GODOT_LOG_FILES - 1; i < archivedLogs.length; i++) {
			if (!archivedLogs[i].delete()) {
				Log.w(TAG, "Unable to delete old archived Godot log: " + archivedLogs[i].getAbsolutePath());
			}
		}
	}

	private void appendAndroidLaunchLog(String message) {
		try {
			File logsDir = new LaunchProfileManager(this).getSelectedLogsRootDir();
			ensureDirectory(logsDir);
			File launchLog = new File(logsDir, "android-launch.log");
			String line = new java.util.Date() + "  " + message + "\n";
			try (OutputStream outputStream = new FileOutputStream(launchLog, true)) {
				outputStream.write(line.getBytes(StandardCharsets.UTF_8));
			}
		} catch (Exception ignored) {
		}
	}

	private File getGameDir() {
		if (gameDir == null) {
			gameDir = new LaunchProfileManager(this).getSelectedGameDir();
		}
		return gameDir;
	}

	private String extractBootstrapPck() {
		File dest = new File(getFilesDir(), "bootstrap.pck");
		if (dest.isFile()) {
			return dest.getAbsolutePath();
		}
		if (extractAssetIfChanged("bootstrap.pck", dest)) {
			return dest.getAbsolutePath();
		}
		return null;
	}

	private boolean extractAssetIfChanged(String assetName, File dest) {
		try (InputStream inputStream = getAssets().open(assetName)) {
			byte[] assetBytes = readAllBytes(inputStream);
			if (dest.isFile() && dest.length() == assetBytes.length) {
				return true;
			}
			File parent = dest.getParentFile();
			if (parent != null) {
				ensureDirectory(parent);
			}
			try (OutputStream outputStream = new FileOutputStream(dest)) {
				outputStream.write(assetBytes);
			}
			Log.i(TAG, "Extracted asset " + assetName + " to " + dest.getAbsolutePath());
			return true;
		} catch (IOException exception) {
			return false;
		}
	}

	private byte[] readAllBytes(InputStream inputStream) throws IOException {
		try (ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
			byte[] buffer = new byte[8192];
			int read;
			while ((read = inputStream.read(buffer)) != -1) {
				outputStream.write(buffer, 0, read);
			}
			return outputStream.toByteArray();
		}
	}

	private void ensureDirectory(File directory) throws IOException {
		if (directory.isDirectory()) {
			return;
		}
		if (!directory.mkdirs() && !directory.isDirectory()) {
			throw new IOException("Unable to create directory: " + directory.getAbsolutePath());
		}
	}

	public static Intent createLaunchIntent(Context context, boolean forceNewLaunch) {
		Intent intent = new Intent(context, GodotApp.class);
		intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
		if (forceNewLaunch) {
			intent.putExtra(getEXTRA_NEW_LAUNCH(), true);
		}
		return intent;
	}

	static Intent copyRetryArguments(Intent source, Intent target) {
		if (source.getBooleanExtra(getEXTRA_NEW_LAUNCH(), false)) {
			target.putExtra(getEXTRA_NEW_LAUNCH(), true);
		}
		String[] args = source.getStringArrayExtra(getEXTRA_COMMAND_LINE_PARAMS());
		if (args != null) target.putExtra(getEXTRA_COMMAND_LINE_PARAMS(), args);
		// A wait can span a profile/compatibility change. Do not forward the handoff,
		// task/grant flags, data or arbitrary extras from the exported component.
		return target;
	}

	private void requestDisplayRefreshRate(String reason) {
		String mode = new ExtraSettingsRepository(this).getDisplayRefreshRateModeForLaunch();
		HighRefreshRateController.RefreshRateMode requestMode = switch (mode) {
			case ExtraSettingsRepository.DISPLAY_REFRESH_RATE_60HZ -> HighRefreshRateController.RefreshRateMode.HZ60;
			case ExtraSettingsRepository.DISPLAY_REFRESH_RATE_SYSTEM -> HighRefreshRateController.RefreshRateMode.SYSTEM;
			default -> HighRefreshRateController.RefreshRateMode.HIGH;
		};
		highRefreshRateController.request(this, getGodot(), requestMode, reason);
	}

	@Override
	public void onResume() {
		super.onResume();
		if (redirectingBeforeEngine) return;
		currentInstance = this;
		currentResumed = true;
		currentWindowFocused = hasWindowFocus();
		if (performanceRecorder == null) {
			performanceRecorder = PerformanceRecorder.startIfEnabled(this, powerSavingModeAtLaunch);
		}
		highRefreshRateController.onResumed(this, getGodot(), currentWindowFocused);
		applyConfiguredScreenOrientation();
		updateWindowAppearance.run();
		requestDisplayRefreshRate("onResume");
		if (inGameOverlayController != null) {
			inGameOverlayController.onResume();
		} else {
			scheduleInGameOverlayAttach("onResume");
		}
		if (floatingMouseInputController != null) {
			floatingMouseInputController.onResume();
		}
		if (builtinKeyboardController != null) {
			builtinKeyboardController.onResume();
		}
	}

	@Override
	public void onPause() {
		if (redirectingBeforeEngine) {
			super.onPause();
			return;
		}
		disableOrientationEventListener();
		currentResumed = false;
		currentWindowFocused = false;
		if (performanceRecorder != null) {
			performanceRecorder.stop();
			performanceRecorder = null;
		}
		highRefreshRateController.onPaused(this);
		if (floatingMouseInputController != null) {
			floatingMouseInputController.onPause();
		}
		if (builtinKeyboardController != null) {
			builtinKeyboardController.onPause();
		}
		super.onPause();
	}

	@Override
	public void onBackPressed() {
		// The in-game drawer is transient UI. Match Android's expected Back behavior
		// without swallowing Back once the drawer itself is already closed.
		if (inGameOverlayController != null && inGameOverlayController.handleBackPressed()) {
			return;
		}
		if (builtinKeyboardController != null && builtinKeyboardController.handleBackPressed()) {
			return;
		}
		super.onBackPressed();
	}

	@Override
	public boolean dispatchKeyEvent(KeyEvent event) {
		if (shouldOpenSoftKeyboardForVolumeUp(event)) {
			if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
				showSoftKeyboardForGame();
			}
			return true;
		}
		if (mixerHostPlugin != null && event != null && event.getAction() == KeyEvent.ACTION_DOWN) {
			mixerHostPlugin.onVolumeKey(event.getKeyCode());
		}
		return super.dispatchKeyEvent(event);
	}

	private boolean shouldOpenSoftKeyboardForVolumeUp(KeyEvent event) {
		if (event == null || event.getKeyCode() != KeyEvent.KEYCODE_VOLUME_UP || !isGameWindowInteractive()) {
			return false;
		}
		if (!isVolumeUpSoftKeyboardEnabled()) {
			return false;
		}
		return GodotKeyboardBridge.canShowSoftKeyboard(getGodot(), getGodotKeyboardRootView());
	}

	private boolean isVolumeUpSoftKeyboardEnabled() {
		try {
			File settingsFile = getSettingsFile();
			if (!settingsFile.isFile()) {
				return false;
			}
			String content = readTextFile(settingsFile).trim();
			if (content.isEmpty()) {
				return false;
			}
			return new JSONObject(content).optBoolean(SOFT_KEYBOARD_SHORTCUT_SETTING_KEY, false);
		} catch (Exception exception) {
			Log.w("GODOT", "Failed to read soft-keyboard shortcut setting.", exception);
			return false;
		}
	}

	private void applyConfiguredScreenOrientation() {
		String mode = ExtraSettingsRepository.SCREEN_ROTATION_USER_LANDSCAPE;
		try {
			File settingsFile = getSettingsFile();
			if (settingsFile.isFile()) {
				String content = readTextFile(settingsFile).trim();
				if (!content.isEmpty()) {
					JSONObject settings = new JSONObject(content);
					String fallback = settings.optBoolean("android_flip_screen_180", false)
						? ExtraSettingsRepository.SCREEN_ROTATION_REVERSE_LANDSCAPE
						: ExtraSettingsRepository.SCREEN_ROTATION_USER_LANDSCAPE;
					mode = ExtraSettingsRepository.normalizeScreenRotationMode(settings.optString(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE, fallback));
				}
			}
		} catch (Exception exception) {
			Log.w(TAG, "Unable to read screen rotation mode; using auto.", exception);
		}

		int orientation;
		switch (mode) {
			case ExtraSettingsRepository.SCREEN_ROTATION_PORTRAIT:
				orientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
				disableOrientationEventListener();
				break;
			case ExtraSettingsRepository.SCREEN_ROTATION_LANDSCAPE:
				orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
				disableOrientationEventListener();
				break;
			case ExtraSettingsRepository.SCREEN_ROTATION_REVERSE_LANDSCAPE:
				orientation = ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE;
				disableOrientationEventListener();
				break;
			case ExtraSettingsRepository.SCREEN_ROTATION_USER_LANDSCAPE:
				orientation = ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE;
				disableOrientationEventListener();
				break;
			case ExtraSettingsRepository.SCREEN_ROTATION_AUTO:
			default:
				orientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
				enableOrientationEventListener();
				break;
		}
		if (getRequestedOrientation() != orientation) {
			setRequestedOrientation(orientation);
		}
		Log.i(TAG, "Configured GodotApp screen orientation mode=" + mode + " requestedOrientation=" + orientation);
	}

	private void enableOrientationEventListener() {
		if (orientationEventListener == null) {
			orientationEventListener = new android.view.OrientationEventListener(this, android.hardware.SensorManager.SENSOR_DELAY_NORMAL) {
				@Override
				public void onOrientationChanged(int orientation) {
					if (orientation == ORIENTATION_UNKNOWN) {
						return;
					}
					if (orientation >= 65 && orientation <= 115) {
						int target = ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE;
						if (getRequestedOrientation() != target) {
							setRequestedOrientation(target);
							Log.d(TAG, "Force orientation auto-rotate reversed landscape: orientation=" + orientation);
						}
					} else if (orientation >= 245 && orientation <= 295) {
						int target = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
						if (getRequestedOrientation() != target) {
							setRequestedOrientation(target);
							Log.d(TAG, "Force orientation auto-rotate standard landscape: orientation=" + orientation);
						}
					}
				}
			};
		}
		if (orientationEventListener.canDetectOrientation()) {
			orientationEventListener.enable();
		}
	}

	private void disableOrientationEventListener() {
		if (orientationEventListener != null) {
			orientationEventListener.disable();
		}
	}

	/**
	 * Shared soft-keyboard entry for volume-up shortcut and in-game overlay.
	 */
	public static boolean showSoftKeyboardFromOverlay() {
		GodotApp activity = currentInstance;
		if (activity == null) {
			Log.e("GODOT", "Unable to show soft keyboard because current GodotApp instance is null.");
			return false;
		}
		return activity.showSoftKeyboardForGame();
	}

	/**
	 * On-screen keyboard entry shared by the volume-up shortcut and the in-game
	 * overlay. With the built-in keyboard enabled this opens the full PC keyboard
	 * (or the system keyboard if the switcher last selected it); otherwise it
	 * keeps the original Godot soft-keyboard request.
	 */
	boolean showSoftKeyboardForGame() {
		if (!isGameWindowInteractive()) {
			Log.w("GODOT", "Unable to show soft keyboard because the game window is not interactive.");
			return false;
		}
		runOnUiThread(() -> {
			if (!isGameWindowInteractive()) {
				return;
			}
			boolean accepted = builtinKeyboardController != null
				? builtinKeyboardController.showKeyboard()
				: GodotKeyboardBridge.showSoftKeyboard(getGodot(), getGodotKeyboardRootView());
			if (!accepted) {
				Log.w("GODOT", "Godot keyboard request was not accepted.");
			}
		});
		return true;
	}

	/** Godot reuses the host plugins for this activity's engine instance. */
	@Override
	public Set<GodotPlugin> getHostPlugins(Godot godot) {
		if (keyboardHostPlugin == null) {
			keyboardHostPlugin = new GodotKeyboardHost(godot);
		}
		if (inputSourceHostPlugin == null) {
			inputSourceHostPlugin = new GodotInputSourceHost(godot);
		}
		if (powerSavingModeAtLaunch && !audioCompatibilityMode && android.os.Build.VERSION.SDK_INT >= 28) {
			if (mixerHostPlugin == null) mixerHostPlugin = new GodotMixerHost(godot);
			return Set.of(keyboardHostPlugin, inputSourceHostPlugin, mixerHostPlugin);
		}
		return Set.of(keyboardHostPlugin, inputSourceHostPlugin);
	}

	boolean isInputSourceBound() {
		return inputSourceHostPlugin != null && inputSourceHostPlugin.isBound();
	}

	/** Host view handed to the keyboard controllers (the decor view tree). */
	View getKeyboardHostView() {
		return getGodotKeyboardRootView();
	}

	/** Called by {@link GodotKeyboardHost} when Godot wants text input. */
	void onGameKeyboardRequestedFromGodot() {
		runOnUiThread(() -> {
			if (!currentResumed || !isGameWindowInteractive()) {
				return;
			}
			if (peripheralInput || ExtraSettingsRepository.isAutomaticKeyboardBlocked(this)) {
				Log.i(TAG, "Automatic keyboard request blocked by user setting.");
				return;
			}
			if (builtinKeyboardController != null && builtinKeyboardController.showKeyboard()) {
				Log.i(TAG, "Keyboard opened for Godot text input.");
			}
		});
	}

	/** Called once the Godot main loop exists so deferred IME requests can retry. */
	void onGodotMainLoopStartedForKeyboard() {
		if (builtinKeyboardController != null) {
			builtinKeyboardController.onGodotMainLoopStarted();
		}
	}

	/** GodotApp instance used by the keyboard host plugin callbacks. */
	static GodotApp currentInstance() {
		return currentInstance;
	}

	private View getGodotKeyboardRootView() {
		return getWindow() == null ? null : getWindow().getDecorView();
	}

	private File getSettingsFile() {
		return new File(getAccountRootDir(), SETTINGS_FILE_NAME);
	}

	private File getAccountRootDir() {
		return new LaunchProfileManager(this).getSelectedAccountRootDir();
	}

	private String readTextFile(File file) throws Exception {
		try (InputStream inputStream = new FileInputStream(file);
				 ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
			byte[] buffer = new byte[8192];
			int read;
			while ((read = inputStream.read(buffer)) != -1) {
				outputStream.write(buffer, 0, read);
			}
			return new String(outputStream.toByteArray(), StandardCharsets.UTF_8);
		}
	}

	@Override
	public void onWindowFocusChanged(boolean hasFocus) {
		super.onWindowFocusChanged(hasFocus);
		if (redirectingBeforeEngine) return;
		currentWindowFocused = hasFocus;
		if (inputSourceHostPlugin != null) {
			inputSourceHostPlugin.onWindowFocusChanged(hasFocus);
		}
		if (builtinKeyboardController != null) {
			builtinKeyboardController.onWindowFocusChanged(hasFocus);
		}
		if (mixerHostPlugin != null) mixerHostPlugin.onWindowFocusChanged(hasFocus);
		highRefreshRateController.onWindowFocusChanged(this, getGodot(), hasFocus);
		if (hasFocus) {
			requestDisplayRefreshRate("onWindowFocusChanged");
		}
		if (floatingMouseInputController != null) {
			floatingMouseInputController.onWindowFocusChanged(hasFocus);
		}
	}

	@Override
	public void onDestroy() {
		if (redirectingBeforeEngine) {
			// No game was started by this Activity. In particular FMOD and the static
			// interaction state may belong to a different instance.
			super.onDestroy();
			return;
		}
		if (bionicSteam != null) {
			bionicSteam.stop();
			bionicSteam = null;
		}
		if (inGameOverlayController != null) {
			try {
				inGameOverlayController.detach();
			} catch (Exception exception) {
			}
			inGameOverlayController = null;
		}
		try {
			FMOD.close();
		} catch (Throwable ignored) {
		}
		if (floatingMouseInputController != null) {
			floatingMouseInputController.detach();
			floatingMouseInputController = null;
		}
		if (performanceRecorder != null) {
			performanceRecorder.stop();
			performanceRecorder = null;
		}
		dismissNativeLoadingScreen();
		disableOrientationEventListener();
		currentResumed = false;
		currentWindowFocused = false;
		highRefreshRateController.onDestroyed(this);
		if (currentInstance == this) {
			currentInstance = null;
		}
		super.onDestroy();
	}

	@Override
	public void onGodotSetupCompleted() {
		super.onGodotSetupCompleted();
		updateNativeLoadingState(85, R.string.native_loading_scene);
	}

	@Override
	public void onGodotMainLoopStarted() {
		super.onGodotMainLoopStarted();
		updateNativeLoadingState(100, R.string.native_loading_ready);
		runOnUiThread(() -> {
			NativeGameLoadingScreen screen = nativeLoadingScreen;
			if (screen != null) {
				screen.post(this::dismissNativeLoadingScreen);
			}
		});
		StartupHealthTracker.markGameLaunchFinished(this);
		applyConfiguredScreenOrientation();
		runOnUiThread(updateWindowAppearance);
		scheduleInGameOverlayAttach("onGodotMainLoopStarted");
		requestDisplayRefreshRate("onGodotMainLoopStarted");
		runOnUiThread(() -> {
			if (floatingMouseInputController != null) {
				floatingMouseInputController.onGodotMainLoopStarted();
			}
			onGodotMainLoopStartedForKeyboard();
		});
	}

	public static void applySelectedScreenOrientationFromGame() {
		GodotApp activity = currentInstance;
		if (activity == null) {
			return;
		}
		activity.runOnUiThread(activity::applyConfiguredScreenOrientation);
	}

	public static void applySelectedDisplayRefreshRateFromGame() {
		GodotApp activity = currentInstance;
		if (activity != null) {
			activity.runOnUiThread(() -> activity.requestDisplayRefreshRate("in_game_settings"));
		}
	}

	static boolean isNativeLoadingScreenAttached() {
		GodotApp activity = currentInstance;
		return activity != null && activity.nativeLoadingScreen != null;
	}

	public static boolean isGameWindowInteractive() {
		return currentResumed && currentWindowFocused;
	}

	public static String getGodotDataDir() {
		GodotApp activity = currentInstance;
		return activity == null ? "" : activity.getFilesDir().getAbsolutePath();
	}

	public static String getSelectedGameDir() {
		GodotApp activity = currentInstance;
		return activity == null ? "" : new LaunchProfileManager(activity).getSelectedGameDir().getAbsolutePath();
	}

	public static String getSelectedAccountRootDir() {
		GodotApp activity = currentInstance;
		return activity == null ? "" : new LaunchProfileManager(activity).getSelectedAccountRootDir().getAbsolutePath();
	}

	public static String getSelectedModsDir() {
		GodotApp activity = currentInstance;
		return activity == null ? "" : new LaunchProfileManager(activity).getSelectedModsRootDir().getAbsolutePath();
	}

	public static String getSelectedLogsDir() {
		GodotApp activity = currentInstance;
		return activity == null ? "" : new LaunchProfileManager(activity).getSelectedLogsRootDir().getAbsolutePath();
	}

	public static String getSelectedLaunchContextJson() {
		GodotApp activity = currentInstance;
		return activity == null ? "{}" : new LaunchProfileManager(activity).buildSelectedLaunchContextJson();
	}

	public static boolean isAndroidCompatPackEnabled() {
		GodotApp activity = currentInstance;
		return activity != null && new CompatPackManager(activity).isCompatPackEnabled();
	}

	public static String getSelectedCompatPackDir() {
		GodotApp activity = currentInstance;
		if (activity == null) {
			return "";
		}
		CompatPackManager manager = new CompatPackManager(activity);
		if (!manager.isCompatPackEnabled()) {
			return "";
		}
		CompatPackManager.CompatPack pack = manager.getSelectedPack();
		return pack == null ? "" : pack.dir.getAbsolutePath();
	}

	public static String getSelectedCompatOverlayPck() {
		GodotApp activity = currentInstance;
		if (activity == null) {
			return "";
		}
		CompatPackManager manager = new CompatPackManager(activity);
		if (!manager.isCompatPackEnabled()) {
			return "";
		}
		File file = manager.getSelectedCompatOverlayPck();
		return file == null ? "" : file.getAbsolutePath();
	}

	public static boolean launchGameSettingsFromGame() {
		GodotApp activity = currentInstance;
		if (activity == null) {
			Log.e("GODOT", "Unable to launch GameSettingsActivity because current GodotApp instance is null.");
			return false;
		}
		activity.runOnUiThread(() -> {
			try {
				Intent intent = new Intent(activity, GameSettingsActivity.class);
				intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
				activity.startActivity(intent);
			} catch (Exception exception) {
				Log.e("GODOT", "Failed to launch GameSettingsActivity from in-game entry.", exception);
			}
		});
		return true;
	}

	public static boolean restartToSettingsFromGame() {
		GodotApp activity = currentInstance;
		if (activity == null) {
			Log.e("GODOT", "Unable to hard-restart to GameSettingsActivity because current GodotApp instance is null.");
			return false;
		}
		markExpectedCleanGameExit("restart_to_settings");
		activity.runOnUiThread(activity::restartToSettingsAndExitProcess);
		return true;
	}

	public static boolean restartGameFromGame() {
		GodotApp activity = currentInstance;
		if (activity == null) {
			Log.e("GODOT", "Unable to hard-restart GodotApp because current GodotApp instance is null.");
			return false;
		}
		markExpectedCleanGameExit("restart_game");
		activity.runOnUiThread(activity::restartGameAndExitProcess);
		return true;
	}

	public static boolean markExpectedCleanGameExit(String source) {
		GodotApp activity = currentInstance;
		if (activity == null) {
			return false;
		}
		SteamCleanExitTracker.mark(activity, source);
		return true;
	}

	private void restartToSettingsAndExitProcess() {
		try {
			Log.i("GODOT", "[AndroidRestart] Restarting to GameSettingsActivity and exiting process to clear Godot/Mono/NativeDetour state.");
			Intent intent = new Intent(this, GameSettingsActivity.class);
			intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
			startActivity(intent);
			Runtime.getRuntime().exit(0);
		} catch (Exception exception) {
			Log.e("GODOT", "[AndroidRestart] Failed to restart to GameSettingsActivity.", exception);
		}
	}

	private void restartGameAndExitProcess() {
		try {
			Log.i("GODOT", "[AndroidRestart] Restarting GodotApp and exiting process to clear Godot/Mono/NativeDetour state.");
			Intent intent = new Intent(this, GodotApp.class);
			intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
			startActivity(intent);
			Runtime.getRuntime().exit(0);
		} catch (Exception exception) {
			Log.e("GODOT", "[AndroidRestart] Failed to restart GodotApp.", exception);
		}
	}
}
