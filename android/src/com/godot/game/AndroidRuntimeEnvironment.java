package com.godot.game;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Configures writable process-wide native/.NET directories before Godot starts.
 *
 * <p>Android user records may resolve HOME to /data. The packaged Mono derives
 * ApplicationData from HOME/.config and caches both environment and special-folder
 * lookups, so set the native HOME before runtime initialization. Temp configuration
 * remains independent: a failed home setup must not break Harmony/MonoMod.</p>
 */
public final class AndroidRuntimeEnvironment {
	private static final String DEFAULT_TAG = "Sts2RuntimeEnv";
	static final String CORECLR_MARKER = "coreclr.runtime";
	static final boolean IS_ARM64 = BuildConfig.RUNTIME_ABI.equals("arm64-v8a");
	private static final String PUBLISH_PATH = ".godot/mono/publish/" + (IS_ARM64 ? "arm64" : BuildConfig.RUNTIME_ABI);
	private static final String RUNTIME_ENV = "STS2_MANAGED_RUNTIME";
	private static String loadedRuntime;
	private static boolean homeConfigured;
	private static String configuredPath;

	private AndroidRuntimeEnvironment() {
	}

	static File publishDir(Context context) {
		return new File(context.getFilesDir(), PUBLISH_PATH);
	}

	private static boolean hasAsset(Context context, String name) {
		try (var ignored = context.getAssets().open("dotnet_bcl/" + name)) {
			return true;
		} catch (IOException absent) {
			return false;
		}
	}

	static boolean isDual(Context context) {
		return hasAsset(context, "dual.runtime");
	}

	static boolean isCoreClr(Context context, LaunchProfileManager.LaunchProfile profile) {
		return isDual(context) ? profile == null || !profile.useMono : hasAsset(context, CORECLR_MARKER);
	}

	static boolean isCoreClr(Context context) {
		if (!isDual(context)) return hasAsset(context, CORECLR_MARKER);
		LaunchProfileManager.LaunchProfile selected = new LaunchProfileManager(context).getSelectedProfile();
		return selected == null || !selected.useMono;
	}

	// The launcher can edit or change profiles after Application.onCreate. Bind the
	// native namespace only after GodotApp has accepted the prepared launch ticket.
	static synchronized String loadRuntime(Context context) {
		boolean core = isCoreClr(context);
		String runtime = core ? "coreclr" : "mono";
		if (loadedRuntime != null) {
			if (!loadedRuntime.equals(runtime)) throw new IllegalStateException("Switching VM requires a fresh game process");
			return loadedRuntime;
		}
		configureRuntime(context, core);
		if (!core && isDual(context)) {
			// APK aliases retain the original DT_SONAME. Load by alias before any
			// P/Invoke in the shared classloader namespace, including JNI_OnLoad.
			System.loadLibrary("mono9_System.Native");
			System.loadLibrary("mono9_System.Globalization.Native");
			System.loadLibrary("mono9_System.IO.Compression.Native");
			System.loadLibrary("mono9_System.Security.Cryptography.Native.Android");
		} else if (BuildConfig.FLAVOR.equals("mono")) {
			System.loadLibrary("System.Security.Cryptography.Native.Android");
		}
		loadedRuntime = runtime;
		Log.i(DEFAULT_TAG, "Managed runtime: " + runtime);
		return loadedRuntime;
	}

	static void configureRuntime(Context context, boolean core) {
		try {
			android.system.Os.setenv(RUNTIME_ENV, core ? "coreclr" : "mono", true);
			if (core) {
				String nativeDir = context.getApplicationInfo().nativeLibraryDir;
				android.system.Os.setenv("STS2_CORECLR_NATIVE_DIR", nativeDir, true);
				Log.i(DEFAULT_TAG, "CoreCLR nativeLibraryDir=" + nativeDir);
			} else {
				configureCollector(context.getFilesDir(), Runtime.getRuntime().availableProcessors(), DEFAULT_TAG);
			}
		} catch (android.system.ErrnoException error) {
			throw new IllegalStateException("Cannot configure Android runtime", error);
		}
	}

	public static synchronized String configure(Context context, String tag) {
		String logTag = tag == null || tag.isEmpty() ? DEFAULT_TAG : tag;
		if (homeConfigured && configuredPath != null) {
			return configuredPath;
		}
		File root;
		try {
			Context appContext = context == null ? null : context.getApplicationContext();
			root = appContext == null ? null : appContext.getFilesDir();
		} catch (Throwable throwable) {
			Log.w(logTag, "Unable to resolve Android runtime directories", throwable);
			return configuredPath;
		}
		if (root == null) {
			Log.w(logTag, "Unable to configure Android runtime environment: filesDir unavailable");
			return configuredPath;
		}

		if (!homeConfigured) {
			try {
				prepareWritableDirectory(new File(root, ".config"), logTag);
				String home = root.getAbsolutePath();
				android.system.Os.setenv("HOME", home, true);
				homeConfigured = true;
				Log.i(logTag, "Configured Android HOME: " + home);
			} catch (Throwable throwable) {
				Log.w(logTag, "Unable to configure Android HOME", throwable);
			}
		}
		if (configuredPath != null) {
			return configuredPath;
		}
		try {
			File tempDir = new File(root, "tmp");
			prepareWritableDirectory(tempDir, logTag);
			String path = tempDir.getAbsolutePath();
			android.system.Os.setenv("TMPDIR", path, true);
			android.system.Os.setenv("TMP", path, true);
			android.system.Os.setenv("TEMP", path, true);
			System.setProperty("java.io.tmpdir", path);
			configuredPath = path;
			Log.i(logTag, "Configured Android temp directory: " + path);
			return path;
		} catch (Throwable throwable) {
			Log.w(logTag, "Unable to configure Android temp directory", throwable);
			return null;
		}
	}

	// A/B runs only. SGen permits parallel minor collections from 16 MiB,
	// but a larger nursery can also increase the longest mobile pause.
	static void configureCollector(File root, int processors, String tag) {
		if (android.system.Os.getenv("MONO_GC_PARAMS") != null) return;
		String policy = processors >= 4 ? "major=marksweep-conc-par,minor=simple-par" : "";
		File trial = new File(root, "automation/gc-nursery-mib");
		if (trial.isFile()) {
			try (FileInputStream input = new FileInputStream(trial)) {
				int first = input.read();
				int next = input.read();
				int size = 0;
				if (first == '8') {
					size = 8;
				} else if ((first == '1' && next == '6') || (first == '3' && next == '2')) {
					size = first == '1' ? 16 : 32;
					next = input.read();
				}
				if (next == '\n') next = input.read();
				if (next == -1 && size != 0) {
					policy += (policy.isEmpty() ? "" : ",") + "nursery-size=" + size + "m";
				}
			} catch (IOException error) {
				Log.w(tag, "Ignoring unreadable nursery trial", error);
			}
		}
		if (policy.isEmpty()) return;
		try {
			android.system.Os.setenv("MONO_GC_PARAMS", policy, false);
		} catch (android.system.ErrnoException error) {
			Log.w(tag, "Using the default Mono collector", error);
		}
	}

	private static void prepareWritableDirectory(File directory, String logTag) throws IOException {
		if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
			throw new IOException("Unable to create runtime directory: " + directory.getAbsolutePath());
		}
		File probe = File.createTempFile(".sts2_env_", ".tmp", directory);
		try (FileOutputStream outputStream = new FileOutputStream(probe)) {
			outputStream.write(0);
		} finally {
			if (probe.exists() && !probe.delete()) {
				Log.v(logTag, "Unable to delete runtime directory probe: " + probe.getAbsolutePath());
			}
		}
	}
}
