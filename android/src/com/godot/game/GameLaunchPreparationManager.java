package com.godot.game;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import org.tukaani.xz.XZInputStream;

/**
 * Performs heavyweight launch preparation away from the Activity main thread.
 *
 * <p>Godot requires the managed publish directory and the selected compatibility
 * overlay to be ready before {@link GodotApp} starts. Doing those copies inside
 * Activity.onCreate() can block the UI for several seconds when a game payload is
 * installed, so GameSettingsActivity runs this preparer on a worker thread before
 * starting GodotApp. Direct or restored launches go through the same preparer in
 * GodotLaunchRetryActivity rather than blocking the native host's onCreate.</p>
 */
public final class GameLaunchPreparationManager {
	private static final String TAG = "Sts2LaunchPrep";
	private static final String ASSEMBLY_SETUP_PREFERENCES_NAME = "sts2_assembly_setup";
	private static final String KEY_ASSEMBLY_SETUP_VERSION_CODE = "last_version_code";
	private static final String KEY_ASSEMBLY_SETUP_COMPAT_STAMP = "compat_stamp";
	private static final String KEY_ASSEMBLY_SETUP_PAYLOAD_STAMP = "payload_stamp";
	private static final String KEY_ASSEMBLY_SETUP_RUNTIME = "runtime_state";
	private static final String CORECLR_PREFIX = ":coreclr:";
	private static final String MONO_PREFIX = ":mono:";
	private static final String DUAL_RUNTIME_MARKER = "dual.runtime";
	private static final String MONO_FILES = "mono.files";
	private static final String PACKED_FILES = "packed.files";
	private static final String CORECLR_PRIVATE = "coreclr.private";
	private static final String TEXTURE_CACHE_PREFERENCES_NAME = "sts2_texture_cache";
	private static final String KEY_TEXTURE_CACHE_PCK_STAMP = "pck_stamp";
	private static final int BUFFER_SIZE = 64 * 1024;
	private static final int FILE_COMPARE_BUFFER_SIZE = 64 * 1024;
	private static final int RUNTIME_START = 50;
	private static final int GAME_FILES_START = 84;
	private static final int VERIFY_START = 96;
	private static final String EXTRA_HANDOFF = "com.godot.game.PREPARED_LAUNCH";
	private static final AtomicReference<PreparedLaunch> PENDING = new AtomicReference<>();
	record PreparedLaunch(String id, File modsRoot, String profile, String steamId, AndroidLaunchLog log) {}

	private final Context context;
	private final CompatPackManager.BundledAssets assets;
	private final LaunchProfileManager launchProfiles;
	private volatile PreparedLaunch prepared;
	private IntConsumer progressListener;
	private int lastProgress;

	public GameLaunchPreparationManager(Context context) {
		this(context, new CompatPackManager.ApkAssets(context.getAssets()));
	}

	GameLaunchPreparationManager(Context context, CompatPackManager.BundledAssets assets) {
		this.context = context.getApplicationContext();
		this.assets = assets;
		this.launchProfiles = new LaunchProfileManager(this.context);
	}

	// Called on the preparation worker. Reserve 100% for the foreground readiness callback:
	// returning from the background can require another pass over the same files.
	void setProgressListener(IntConsumer listener) {
		progressListener = listener;
	}

	private void reportProgress(int percent) {
		if (progressListener == null || percent <= lastProgress) return;
		lastProgress = percent;
		progressListener.accept(percent);
	}

	public void prepareForLaunch() throws Exception {
		prepared = null;
		lastProgress = 0;
		reportProgress(6);
		long startedAt = System.currentTimeMillis();
		AndroidRuntimeEnvironment.configure(context, TAG);
		MonoModTempCleanup.PROCESS.schedule(context.getFilesDir());
		ExtraSettingsRepository repository = new ExtraSettingsRepository(context);
		File modsRoot = repository.prepareModsForLaunch();
		reportProgress(16);
		Log.i(TAG, "DIAG prepareForLaunch begin versionCode=" + BuildConfig.VERSION_CODE + " versionName=" + BuildConfig.VERSION_NAME + " flavor=" + BuildConfig.FLAVOR + " filesDir=" + context.getFilesDir().getAbsolutePath() + " thread=" + Thread.currentThread().getName());
		Sts2LogcatCollector.startNewLaunchForSelectedProfile(context);
		logLaunchStateSnapshot("after_logcat_start");
		logStepBegin("normalize_saved_language");
		normalizeSavedLanguageIfNeeded();
		logStepEnd("normalize_saved_language");
		logStepBegin("refresh_bundled_compat_packs");
		refreshBundledCompatPacksIfNeeded();
		logStepEnd("refresh_bundled_compat_packs");
		reportProgress(28);
		logLaunchStateSnapshot("after_bundled_compat_refresh");
		// Bundled-pack migration may legitimately change the selected target before staging.
		String profile = profileBinding();
		// The collector has already resolved and saved the profile's effective level.
		AndroidLaunchLog launchLog = ExitReports.enabled(context)
			? AndroidLaunchLog.begin(context.getFilesDir(), launchProfiles.getSelectedLogsRootDir()) : null;
		ExitReports.preparing(context, launchProfiles, repository, launchLog);
		String steamId = selectedSteamId();
		if (steamId != null) {
			BionicSteamMode.requireSelectedCompat(context);
			BionicSteamMode.requireAccount(context, steamId);
			BionicSteamRuntime.verifiedDirectory(context);
		}
		logStepBegin("log_selected_compat_pack");
		logSelectedCompatPackForLaunch();
		logStepEnd("log_selected_compat_pack");
		logStepBegin("patch_payload_if_needed");
		patchPayloadIfNeeded();
		logStepEnd("patch_payload_if_needed");
		reportProgress(35);
		logStepBegin("clear_texture_cache_if_payload_changed");
		clearTextureCacheIfPayloadChanged();
		logStepEnd("clear_texture_cache_if_payload_changed");
		reportProgress(40);
		logStepBegin("prepare_assemblies_and_overlay");
		prepareAssembliesAndOverlay();
		logStepEnd("prepare_assemblies_and_overlay");
		reportProgress(VERIFY_START);
		logLaunchStateSnapshot("after_prepare_assemblies");
		verifyPreparedFiles();
		if (steamId != null) BionicSteamRuntime.verifySteamworks(context);
		if (!Objects.equals(steamId, selectedSteamId())) {
			throw new BionicSteamMode.Failure(context, R.string.bionic_steam_changed);
		}
		if (!profile.equals(profileBinding()) || !modsRoot.equals(launchProfiles.getSelectedModsRootDir())) {
			throw new IOException("Launch profile changed during preparation");
		}
		prepared = new PreparedLaunch(UUID.randomUUID().toString(), modsRoot, profile, steamId, launchLog);
		Log.i(TAG, "DIAG prepareForLaunch end elapsed_ms=" + (System.currentTimeMillis() - startedAt));
	}

	private String selectedSteamId() {
		return ExtraSettingsPreferences.getBionicSteamId(context, launchProfiles.getSelectedProfileId());
	}

	private String profileBinding() {
		LaunchProfileManager.LaunchProfile p = launchProfiles.getSelectedProfile();
		return p == null ? "" : p.id + '\0' + p.payloadId + '\0' + p.compatPackId + '\0' + p.compatTargetId + '\0' + p.saveMode + '\0' + p.modsMode + '\0' + p.useMono;
	}

	Intent preparedIntent(Intent intent) {
		PreparedLaunch ticket = prepared;
		if (ticket == null) throw new IllegalStateException("Launch has not been prepared");
		prepared = null;
		PENDING.set(ticket);
		return intent.putExtra(EXTRA_HANDOFF, ticket.id());
	}

	// Process death, intent replay and profile changes all require fresh preparation. Even a
	// valid handoff must acquire the current MOD lease again before starting the native host.
	PreparedLaunch takePreparedLaunch(Intent intent) {
		PreparedLaunch ticket = PENDING.get();
		if (ticket == null || !ticket.id().equals(intent.getStringExtra(EXTRA_HANDOFF)) || !PENDING.compareAndSet(ticket, null)) return null;
		return Objects.equals(ticket.steamId(), selectedSteamId())
			&& ticket.profile().equals(profileBinding()) && ticket.modsRoot().equals(launchProfiles.getSelectedModsRootDir()) ? ticket : null;
	}

	void verifyPreparedFiles() throws IOException {
		CompatPackManager packs = new CompatPackManager(context);
		if (selectedSteamId() != null) {
			BionicSteamMode.requireSelectedCompat(context);
		} else {
			packs.requireSelectedPackReady();
		}
		if (!BuildConfig.FLAVOR.equals("mono")) return;
		File publish = new File(context.getFilesDir(), ".godot/mono/publish/arm64");
		File entry = new File(publish, "STS2Mobile.dll");
		File overlay = new File(context.getFilesDir(), "port_compat.pck");
		if (!packs.isCompatPackEnabled()) {
			deleteFileIfExists(entry);
			deleteFileIfExists(overlay);
		} else if (!entry.isFile() || !overlay.isFile()) {
			throw new IOException("Prepared compatibility DLL or overlay is missing");
		}
		if (new File(launchProfiles.getSelectedGameDir(), PayloadManager.PCK_FILE_NAME).isFile() && !new File(publish, "sts2.dll").isFile()) {
			throw new IOException("Prepared game assembly is missing");
		}
	}

	private void normalizeSavedLanguageIfNeeded() {
		try {
			Locale locale = Locale.getDefault();
			String rawLocale = locale == null ? "" : locale.toString();
			String languageTag = locale == null ? "" : locale.toLanguageTag();
			ExtraSettingsRepository repository = new ExtraSettingsRepository(context);
			org.json.JSONObject settings = repository.loadSettingsJson();
			String current = settings.optString("language", "").trim();
			if (isSupportedGameLanguage(current)) {
				return;
			}
			if (!isProblematicAndroidLocale(rawLocale, languageTag, current)) {
				return;
			}
			String resolved = resolveAndroidGameLanguage(locale);
			settings.put("language", resolved);
			repository.saveSettingsJson(settings);
			Log.i(TAG, "Normalized unsupported game language '" + current + "' for problematic Android locale raw=" + rawLocale + " tag=" + languageTag + " -> " + resolved);
		} catch (Exception exception) {
			Log.w(TAG, "Unable to normalize game language before launch; continuing with existing settings.", exception);
		}
	}

	private boolean isProblematicAndroidLocale(String rawLocale, String languageTag, String currentLanguage) {
		String raw = rawLocale == null ? "" : rawLocale;
		String tag = languageTag == null ? "" : languageTag;
		String current = currentLanguage == null ? "" : currentLanguage;
		return raw.contains("#")
			|| tag.contains("#")
			|| current.contains("#")
			|| raw.contains("@")
			|| current.contains("@");
	}

	private boolean isSupportedGameLanguage(String language) {
		switch (language) {
			case "eng":
			case "zhs":
			case "deu":
			case "esp":
			case "fra":
			case "ita":
			case "jpn":
			case "kor":
			case "pol":
			case "ptb":
			case "rus":
			case "spa":
			case "tha":
			case "tur":
				return true;
			default:
				return false;
		}
	}

	private String resolveAndroidGameLanguage(Locale locale) {
		if (locale == null) {
			return "eng";
		}
		String language = locale.getLanguage() == null ? "" : locale.getLanguage().toLowerCase(Locale.ROOT);
		String country = locale.getCountry() == null ? "" : locale.getCountry().toUpperCase(Locale.ROOT);
		if (language.startsWith("zh")) {
			// The current game payload only exposes simplified Chinese (zhs).  Mapping
			// all Android Chinese variants here avoids Godot/Mono later seeing Huawei
			// style locale strings such as zh_CN_#Hans / zh-CN-#Hans.
			return "zhs";
		}
		if ("pt".equals(language)) {
			return "ptb";
		}
		if ("es".equals(language)) {
			return "ES".equals(country) ? "spa" : "esp";
		}
		switch (language) {
			case "de": return "deu";
			case "fr": return "fra";
			case "it": return "ita";
			case "ja": return "jpn";
			case "ko": return "kor";
			case "pl": return "pol";
			case "ru": return "rus";
			case "th": return "tha";
			case "tr": return "tur";
			default: return "eng";
		}
	}

	private void refreshBundledCompatPacksIfNeeded() {
		try {
			CompatPackManager manager = new CompatPackManager(context, assets);
			if (!manager.isCompatPackEnabled()) {
				Log.i(TAG, "Bundled compatibility pack refresh skipped because compatibility pack is disabled.");
				return;
			}
			int count = manager.installBundledCompatPacks();
			if (count > 0) {
				Log.i(TAG, "Bundled compatibility packs refreshed before launch: " + count);
			}
		} catch (Exception exception) {
			Log.w(TAG, "Unable to refresh bundled compatibility packs before launch; continuing with currently selected pack.", exception);
		}
	}

	private void logStepBegin(String step) {
		Log.i(TAG, "DIAG step_begin " + step);
	}

	private void logStepEnd(String step) {
		Log.i(TAG, "DIAG step_end " + step);
	}

	private void logLaunchStateSnapshot(String phase) {
		try {
			LaunchProfileManager.LaunchProfile profile = launchProfiles.getSelectedProfile();
			LaunchProfileManager.GamePayload payload = profile == null ? null : profile.payload;
			CompatPackManager compatManager = new CompatPackManager(context);
			boolean compatEnabled = compatManager.isCompatPackEnabled();
			CompatPackManager.CompatPack selectedPack = null;
			try {
				selectedPack = compatManager.getSelectedPack();
			} catch (Exception exception) {
				Log.w(TAG, "DIAG snapshot selected_pack_lookup_failed phase=" + phase, exception);
			}
			File publishDir = new File(context.getFilesDir(), ".godot/mono/publish/arm64");
			Log.i(TAG,
				"DIAG snapshot phase=" + phase
					+ " selected_profile_id=" + launchProfiles.getSelectedProfileId()
					+ " profile=" + describeProfile(profile)
					+ " payload=" + describePayload(payload)
					+ " compat_enabled=" + compatEnabled
					+ " selected_compat_id=" + launchProfiles.getSelectedCompatPackId()
					+ " selected_compat_target_id=" + launchProfiles.getSelectedCompatTargetId()
					+ " selected_pack=" + describeCompatPack(selectedPack)
					+ " game_dir=" + describeFile(launchProfiles.getSelectedGameDir())
					+ " manifest=" + describeFile(launchProfiles.getSelectedManifestFile())
					+ " account_root=" + describeFile(launchProfiles.getSelectedAccountRootDir())
					+ " mods_root=" + describeFile(launchProfiles.getSelectedModsRootDir())
					+ " logs_root=" + describeFile(launchProfiles.getSelectedLogsRootDir())
					+ " overlay_stage=" + describeFile(new File(context.getFilesDir(), "port_compat.pck"))
					+ " publish_dir=" + describeFile(publishDir));
			logPublishDirectorySnapshot(publishDir, phase);
		} catch (Exception exception) {
			Log.w(TAG, "DIAG snapshot failed phase=" + phase, exception);
		}
	}

	private String describeProfile(LaunchProfileManager.LaunchProfile profile) {
		if (profile == null) {
			return "null";
		}
		return "id=" + safe(profile.id)
			+ ",payload_id=" + safe(profile.payloadId)
			+ ",compat_pack_id=" + safe(profile.compatPackId)
			+ ",compat_target_id=" + safe(profile.compatTargetId)
			+ ",save_mode=" + safe(profile.saveMode)
			+ ",mods_mode=" + safe(profile.modsMode)
			+ ",use_mono=" + profile.useMono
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
			+ ",dll_sha=" + shortSha(payload.sts2DllSha256)
			+ ",pck_sha=" + shortSha(payload.pckSha256)
			+ ",game_dir=" + describeFile(payload.gameDir);
	}

	private String describeCompatPack(CompatPackManager.CompatPack pack) {
		if (pack == null) {
			return "null";
		}
		return "id=" + safe(pack.packId)
			+ ",target_id=" + safe(pack.targetId)
			+ ",kind=" + safe(pack.packKind)
			+ ",match_mode=" + safe(pack.matchMode)
			+ ",version=" + safe(pack.compatVersion)
			+ ",channel=" + safe(pack.channel)
			+ ",target=" + safe(pack.targetLabel())
			+ ",ready=" + pack.ready
			+ ",dir=" + describeFile(pack.dir)
			+ ",dll=" + describeFile(pack.dllFile)
			+ ",overlay=" + describeFile(pack.overlayPckFile);
	}

	private void logPublishDirectorySnapshot(File publishDir, String phase) {
		try {
			String[] importantNames = {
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
			StringBuilder builder = new StringBuilder("DIAG publish_snapshot phase=").append(phase).append(" dir=").append(describeFile(publishDir));
			for (String name : importantNames) {
				builder.append("; ").append(name).append("=").append(describeFile(new File(publishDir, name)));
			}
			builder.append("; entries=").append(listDirectorySample(publishDir, 30));
			Log.i(TAG, builder.toString());
		} catch (Exception exception) {
			Log.w(TAG, "DIAG publish_snapshot failed phase=" + phase, exception);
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

	private void logSelectedCompatPackForLaunch() {
		try {
			CompatPackManager manager = new CompatPackManager(context);
			if (!manager.isCompatPackEnabled()) {
				Log.i(TAG, "Android compatibility pack disabled for this launch.");
				return;
			}
			CompatPackManager.CompatPack pack = manager.getSelectedPack();
			if (pack == null || !pack.ready) {
				Log.w(TAG, "No ready Android compatibility pack is selected for this launch.");
				return;
			}
			org.json.JSONObject source = pack.manifest.optJSONObject("installed_source");
			org.json.JSONObject buildInfo = pack.manifest.optJSONObject("build_info");
			Log.i(TAG,
				"Selected compatibility pack for launch:"
					+ " id=" + safe(pack.packId)
					+ "; target_id=" + safe(pack.targetId)
					+ "; display=" + safe(pack.displayName)
					+ "; kind=" + safe(pack.packKind)
					+ "; match_mode=" + safe(pack.matchMode)
					+ "; compat_version=" + safe(pack.compatVersion)
					+ "; channel=" + safe(pack.channel)
					+ "; target=" + safe(pack.targetLabel())
					+ "; target_commit=" + safe(pack.targetCommit)
					+ "; source=" + safe(source == null ? "" : source.optString("kind", ""))
					+ "; source_name=" + safe(source == null ? "" : source.optString("display_name", ""))
					+ "; source_zip_sha256=" + shortSha(source == null ? "" : source.optString("zip_sha256", ""))
					+ "; build_branch=" + safe(buildInfo == null ? "" : buildInfo.optString("branch", ""))
					+ "; build_commit=" + safe(buildInfo == null ? "" : buildInfo.optString("commit", ""))
					+ "; build_dirty=" + safe(buildInfo == null ? "" : buildInfo.optString("dirty", ""))
					+ "; build_subject=" + safe(buildInfo == null ? "" : buildInfo.optString("subject", ""))
					+ "; notes=" + notesForLog(pack.manifest.optJSONArray("notes")));
		} catch (Exception exception) {
			Log.w(TAG, "Unable to log selected compatibility pack for launch.", exception);
		}
	}

	private String safe(String value) {
		if (value == null || value.trim().isEmpty()) {
			return "unknown";
		}
		return value.replace('\n', ' ').replace('\r', ' ').trim();
	}

	private String shortSha(String value) {
		String text = value == null ? "" : value.trim();
		if (text.isEmpty()) {
			return "unknown";
		}
		return text.substring(0, Math.min(12, text.length()));
	}

	private String notesForLog(org.json.JSONArray notes) {
		if (notes == null || notes.length() == 0) {
			return "unknown";
		}
		StringBuilder builder = new StringBuilder();
		for (int i = 0; i < notes.length(); i++) {
			String note = notes.optString(i, "").trim();
			if (note.isEmpty()) {
				continue;
			}
			if (builder.length() > 0) {
				builder.append(" | ");
			}
			builder.append(note.replace('\n', ' ').replace('\r', ' '));
		}
		return builder.length() == 0 ? "unknown" : builder.toString();
	}

	public void prepareAssembliesAndOverlay() throws Exception {
		Log.i(TAG, "DIAG prepareAssembliesAndOverlay begin flavor=" + BuildConfig.FLAVOR);
		if (!BuildConfig.FLAVOR.equals("mono")) {
			Log.i(TAG, "DIAG prepareAssembliesAndOverlay skipped_non_mono");
			return;
		}
		CompatPackManager manager = new CompatPackManager(context, assets);
		CompatPackManager.CompatPack selected = manager.requireSelectedPackReady();
		boolean enabled = manager.isCompatPackEnabled();
		File destDir = new File(context.getFilesDir(), ".godot/mono/publish/arm64");
		File srcDir = findAssembliesDir();
		Log.i(TAG, "DIAG assembly_dirs src=" + describeFile(srcDir) + " dest=" + describeFile(destDir));
		boolean dual = assets.isDual(context);
		boolean coreClr = assets.isCoreClr(context);
		Set<String> overrides = Collections.emptySet();
		if (dual && !coreClr) {
			String[] mono = assets.list("dotnet_mono");
			if (mono != null) overrides = new HashSet<>(Arrays.asList(mono));
		}
		String[] loose = assets.list("dotnet_bcl");
		if (loose == null) throw new IOException("No dotnet_bcl assets found");
		var packed = new LinkedHashMap<String, PackedAssembly>();
		List<String> available = new ArrayList<>(Arrays.asList(loose));
		if (available.contains(PACKED_FILES)) {
			readPackedIndex(packed, coreClr, available);
			available.addAll(packed.keySet());
		}
		String[] bcl = runtimeBclNames(dual && !coreClr, overrides, available);
		if (bcl.length == 0) throw new IOException("No runtime BCL assets found");
		Set<String> protectedBclNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
		Collections.addAll(protectedBclNames, bcl);
		protectedBclNames.add(CompatPackManager.ENTRY_DLL);
		SharedPreferences preferences = context.getSharedPreferences(ASSEMBLY_SETUP_PREFERENCES_NAME, Context.MODE_PRIVATE);
		File work = null;
		try {
			if (coreClr && enabled) {
				if (selected == null) throw new IOException("CoreCLR requires a selected compatibility variant");
				work = new File(context.getCacheDir(), "coreclr-compat-" + UUID.randomUUID());
				selected = manager.readCoreClrVariant(work, selected, launchProfiles);
				if (selectedSteamId() != null) {
					LaunchProfileManager.GamePayload payload = launchProfiles.getSelectedPayload();
					BionicSteamMode.requireCompatible(context, manager, selected, payload != null && payload.ready ? payload.manifest : null);
				}
			}
			stageSelectedCompatOverlay(manager, enabled, selected == null ? null : selected.overlayPckFile);
			reportProgress(45);
			copyBclAssembliesIfNeeded(destDir, bcl, coreClr, dual, overrides, packed, preferences, manager, enabled, selected == null ? null : selected.dllFile);
		} finally {
			FileBrowserSupport.deleteRecursively(work);
		}
		reportProgress(GAME_FILES_START);
		String payloadStamp = (coreClr ? CORECLR_PREFIX + "arm64-il1:" : dual ? MONO_PREFIX : "") + buildPayloadStamp();
		String previousPayloadStamp = preferences.getString(KEY_ASSEMBLY_SETUP_PAYLOAD_STAMP, "");
		boolean forceGameAssemblyCopy = !payloadStamp.equals(previousPayloadStamp);
		// A failed A -> B payload switch must not leave A's same-size files trusted
		// if the user selects A again. Runtime changes already clear this stamp.
		if (forceGameAssemblyCopy && !previousPayloadStamp.isEmpty()
				&& !preferences.edit().remove(KEY_ASSEMBLY_SETUP_PAYLOAD_STAMP).commit()) {
			throw new IOException("Unable to invalidate the game assembly cache");
		}
		Log.i(TAG, "DIAG payload_stamp current=" + payloadStamp + " previous=" + previousPayloadStamp + " force_game_copy=" + forceGameAssemblyCopy);
		if (copyGameAssembliesIfNeeded(srcDir, destDir, protectedBclNames, forceGameAssemblyCopy, coreClr)) {
			preferences.edit().putString(KEY_ASSEMBLY_SETUP_PAYLOAD_STAMP, payloadStamp).apply();
			Log.i(TAG, "DIAG payload_stamp stored=" + payloadStamp);
		}
		logPublishDirectorySnapshot(destDir, "after_copy_game_assemblies");
		Log.i(TAG, "DIAG prepareAssembliesAndOverlay end");
	}

	private record PackedAssembly(String group, int size) {}

	private void readPackedIndex(LinkedHashMap<String, PackedAssembly> packed, boolean coreClr,
			List<String> loose) throws IOException {
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(
				assets.open("dotnet_bcl/" + PACKED_FILES), StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				String[] parts = line.split("\t", 3);
				if (parts.length != 3 || !(parts[0].equals("shared") || parts[0].equals("coreclr") || parts[0].equals("mono"))) {
					throw new IOException("Invalid runtime index record");
				}
				if (parts[0].equals(coreClr ? "mono" : "coreclr")) continue;
				String name = parts[2];
				int size = Integer.parseInt(parts[1]);
				if (size <= 0 || name.contains("/") || name.contains("\\") || name.indexOf(0) >= 0
						|| !(name.endsWith(".dll") || name.endsWith(".pdb")) || loose.contains(name)
						|| !isRuntimeAsset(name) || packed.put(name, new PackedAssembly(parts[0], size)) != null) {
					throw new IOException("Invalid packed assembly: " + name);
				}
			}
		} catch (NumberFormatException e) {
			throw new IOException("Invalid packed assembly size", e);
		}
		if (!packed.containsKey("System.Private.CoreLib.dll") || !packed.containsKey("GodotSharp.dll")) {
			throw new IOException("Incomplete runtime index");
		}
	}

	private String[] runtimeBclNames(boolean dualMono, Set<String> overrides, List<String> shared) throws IOException {
		if (!dualMono) return shared.toArray(new String[0]);
		Set<String> available = new HashSet<>(shared);
		available.addAll(overrides);
		List<String> names = new ArrayList<>();
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(
				assets.open("dotnet_bcl/" + MONO_FILES), StandardCharsets.UTF_8))) {
			String name;
			while ((name = reader.readLine()) != null) {
				if (name.isEmpty() || name.contains("/") || name.contains("\\") || !available.remove(name)
						|| isRuntimeMetadata(name)) {
					throw new IOException("Invalid or missing Mono BCL entry: " + name);
				}
				names.add(name);
			}
		}
		if (!names.contains("MonoMod.Utils.dll") || !names.contains("System.Private.CoreLib.dll") || !names.contains("GodotSharp.dll")) {
			throw new IOException("Incomplete Mono BCL file list");
		}
		return names.toArray(new String[0]);
	}

	private static String runtimeAssetPath(String name, Set<String> overrides) {
		return (overrides.contains(name) ? "dotnet_mono/" : "dotnet_bcl/") + name;
	}

	private void patchPayloadIfNeeded() {
		File manifestFile = launchProfiles.getSelectedManifestFile();
		if (isPckPatchRecorded(manifestFile)) {
			return;
		}
		try {
			new PayloadManager(context).patchInstalledPayloadIfNeeded();
		} catch (IOException exception) {
			Log.w(TAG, "Unable to patch imported PCK before launch; continuing with existing payload.", exception);
		}
	}

	private boolean isPckPatchRecorded(File manifestFile) {
		try {
			if (manifestFile == null || !manifestFile.isFile()) {
				return true;
			}
			org.json.JSONObject root = new org.json.JSONObject(FileBrowserSupport.readTextFile(manifestFile));
			org.json.JSONObject compat = root.optJSONObject("compat");
			org.json.JSONObject patches = compat == null ? null : compat.optJSONObject("pck_patches");
			return patches != null
				&& patches.optInt("schema", 0) >= PckPatcher.PATCH_SCHEMA
				&& patches.optBoolean("sentry_bootstrap_supported", false);
		} catch (Exception exception) {
			return false;
		}
	}

	public void clearTextureCacheForNextLaunch() throws IOException {
		int removed = clearTextureCacheDirs();
		context.getSharedPreferences(TEXTURE_CACHE_PREFERENCES_NAME, Context.MODE_PRIVATE)
			.edit()
			.remove(KEY_TEXTURE_CACHE_PCK_STAMP)
			.apply();
		Log.i(TAG, "Texture cache cleared by user request; removed entries=" + removed);
	}

	private void clearTextureCacheIfPayloadChanged() throws IOException {
		String currentStamp = buildTextureCachePayloadStamp();
		if ("no-payload".equals(currentStamp)) {
			return;
		}
		SharedPreferences preferences = context.getSharedPreferences(TEXTURE_CACHE_PREFERENCES_NAME, Context.MODE_PRIVATE);
		String previousStamp = preferences.getString(KEY_TEXTURE_CACHE_PCK_STAMP, "");
		if (!previousStamp.isEmpty() && previousStamp.equals(currentStamp)) {
			return;
		}
		int removed = clearTextureCacheDirs();
		preferences.edit().putString(KEY_TEXTURE_CACHE_PCK_STAMP, currentStamp).apply();
		Log.i(TAG, "Texture cache stamp updated " + previousStamp + " -> " + currentStamp + "; removed entries=" + removed);
	}

	private String buildTextureCachePayloadStamp() {
		File pck = new File(launchProfiles.getSelectedGameDir(), PayloadManager.PCK_FILE_NAME);
		if (!pck.isFile()) {
			return "no-payload";
		}
		String profileId = launchProfiles.getSelectedProfileId();
		return profileId + ":" + pck.getAbsolutePath() + ":" + pck.length() + ":" + pck.lastModified();
	}

	private int clearTextureCacheDirs() throws IOException {
		String[] candidates = {
			".godot/imported",
			"etc2_cache/.godot/imported",
		};
		int total = 0;
		for (String relativePath : candidates) {
			File dir = new File(context.getFilesDir(), relativePath);
			if (!dir.exists()) {
				continue;
			}
			int[] counter = new int[] { 0 };
			deleteRecursivelyCounting(dir, counter);
			total += counter[0];
			Log.i(TAG, "Texture cache cleanup " + relativePath + ": removed entries=" + counter[0]);
		}
		return total;
	}

	private void deleteRecursivelyCounting(File file, int[] counter) throws IOException {
		if (file == null || !file.exists()) {
			return;
		}
		if (file.isDirectory()) {
			File[] children = file.listFiles();
			if (children != null) {
				for (File child : children) {
					deleteRecursivelyCounting(child, counter);
				}
			}
		}
		if (!file.delete() && file.exists()) {
			throw new IOException("Unable to delete texture cache entry: " + file.getAbsolutePath());
		}
		counter[0]++;
	}

	private void stageSelectedCompatOverlay(CompatPackManager manager, boolean compatEnabled, File overlay) throws IOException {
		File dest = new File(context.getFilesDir(), "port_compat.pck");
		Log.i(TAG, "DIAG stageSelectedCompatOverlay compat_enabled=" + compatEnabled + " dest_before=" + describeFile(dest));
		if (!compatEnabled) {
			deleteFileIfExists(dest);
			Log.i(TAG, "DIAG stageSelectedCompatOverlay deleted_because_disabled dest_after=" + describeFile(dest));
			return;
		}
		Log.i(TAG, "DIAG stageSelectedCompatOverlay selected_overlay=" + describeFile(overlay));
		if (overlay != null && overlay.isFile()) {
			copyFileIfContentDifferent(overlay, dest);
			logPreparedFile("compat overlay", "selected_pack", overlay, dest);
			return;
		}
		String requestedPackId = manager.getSelectedPackIdIgnoringEnabled();
		if (requestedPackId != null && !requestedPackId.trim().isEmpty()) {
			deleteFileIfExists(dest);
			throw new IOException("Selected compatibility overlay is missing: " + requestedPackId);
		}
		extractAssetIfChanged("port_compat.pck", dest);
		logPreparedFile("compat overlay", "asset_fallback", null, dest);
	}

	private String runtimeIdentity(boolean coreClr) throws IOException {
		String marker = coreClr ? AndroidRuntimeEnvironment.CORECLR_MARKER : DUAL_RUNTIME_MARKER;
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(
				assets.open("dotnet_bcl/" + marker), StandardCharsets.UTF_8))) {
			String hash = reader.readLine();
			if (hash == null || !hash.matches("[0-9a-fA-F]{64}") || reader.readLine() != null) {
				throw new IOException("Invalid runtime identity: " + marker);
			}
			// An interrupted rollback can replace files before the old APK saves its own
			// stamp. A fresh installation must not trust that previous instance's cache.
			return (coreClr ? CORECLR_PREFIX : MONO_PREFIX) + hash + ":" + context.getApplicationInfo().sourceDir;
		}
	}

	private Set<String> coreClrPrivateAssemblies(String[] bcl) throws IOException {
		Set<String> names = new HashSet<>();
		List<String> available = Arrays.asList(bcl);
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(
				assets.open("dotnet_bcl/" + CORECLR_PRIVATE), StandardCharsets.UTF_8))) {
			String name;
			while ((name = reader.readLine()) != null) {
				if (!name.endsWith(".dll") || !available.contains(name)) {
					throw new IOException("Missing CoreCLR private assembly: " + name);
				}
				names.add(name);
			}
		}
		return names;
	}

	private void copyBclAssembliesIfNeeded(File destDir, String[] bcl, boolean coreClr, boolean dual, Set<String> overrides,
			LinkedHashMap<String, PackedAssembly> packed, SharedPreferences preferences, CompatPackManager manager,
			boolean enabled, File selectedDll) throws IOException {
		// Keep CoreCLR private assemblies in a sibling TPA directory so they never
		// overwrite Mono's flat probing files. Runtime mode is transactional: a
		// preparing marker is durable before old files are removed, so interruption
		// cannot make a stale cache appear valid on the next launch.
		File privateDir = new File(destDir.getParentFile(), "coreclr");
		Set<String> privateNames = coreClr ? coreClrPrivateAssemblies(bcl) : Collections.emptySet();
		String stamp = coreClr || dual ? runtimeIdentity(coreClr) : manager.buildSelectedCompatStamp();
		// A same-version install can change the bundled Harmony DLL and symbols.
		// Packed builds already include the APK path in runtimeIdentity().
		String runtime = coreClr ? "coreclr" : dual ? "mono" : MONO_PREFIX + context.getApplicationInfo().sourceDir;
		String previous = preferences.getString(KEY_ASSEMBLY_SETUP_COMPAT_STAMP, "");
		String previousRuntime = preferences.getString(KEY_ASSEMBLY_SETUP_RUNTIME, "");
		int version = preferences.getInt(KEY_ASSEMBLY_SETUP_VERSION_CODE, -1);
		boolean cached = runtime.equals(previousRuntime) && stamp.equals(previous)
			&& version == (dual || coreClr ? -1 : BuildConfig.VERSION_CODE)
			&& new File(destDir, "GodotSharp.dll").isFile();
		if (cached) {
			for (String name : bcl) {
				if (!isRuntimeAsset(name)) continue;
				if (!new File(privateNames.contains(name) ? privateDir : destDir, name).isFile()) {
					cached = false;
					break;
				}
			}
		}
		if (!cached) {
			if (!preferences.edit().remove(KEY_ASSEMBLY_SETUP_VERSION_CODE).remove(KEY_ASSEMBLY_SETUP_PAYLOAD_STAMP)
					.putString(KEY_ASSEMBLY_SETUP_COMPAT_STAMP, (coreClr ? CORECLR_PREFIX : MONO_PREFIX) + "preparing")
					.putString(KEY_ASSEMBLY_SETUP_RUNTIME, "preparing:" + runtime).commit()) {
				throw new IOException("Unable to invalidate the runtime publish cache");
			}
			ExtraSettingsRepository.deleteTreeNoFollow(destDir);
			ExtraSettingsRepository.deleteTreeNoFollow(privateDir);
		}
		FileBrowserSupport.ensureDirectory(destDir);
		if (!privateNames.isEmpty()) FileBrowserSupport.ensureDirectory(privateDir);
		syncCompatEntryDll(destDir, enabled, selectedDll);
		syncMonoModUtils(destDir, runtimeAssetPath("MonoMod.Utils.dll", overrides));
		reportProgress(RUNTIME_START);
		if (cached) {
			Log.i(TAG, "DIAG copyBclAssemblies skipped_cache_hit");
			return;
		}

		byte[] buffer = new byte[BUFFER_SIZE];
		if (!packed.isEmpty()) {
			publishPacked(packed, privateNames, privateDir, destDir, buffer);
		}
		for (int i = 0; i < bcl.length; i++) {
			String name = bcl[i];
			if (!isRuntimeAsset(name) || packed.containsKey(name)) continue;
			File directory = privateNames.contains(name) ? privateDir : destDir;
			try (InputStream inputStream = assets.open(runtimeAssetPath(name, overrides))) {
				publishStream(inputStream, new File(directory, name), buffer);
			}
			if (packed.isEmpty()) reportProgress(RUNTIME_START + (GAME_FILES_START - RUNTIME_START) * (i + 1) / bcl.length);
		}
		SharedPreferences.Editor editor = preferences.edit()
				.putString(KEY_ASSEMBLY_SETUP_COMPAT_STAMP, stamp)
				.putString(KEY_ASSEMBLY_SETUP_RUNTIME, runtime);
		if (!dual && !coreClr) editor.putInt(KEY_ASSEMBLY_SETUP_VERSION_CODE, BuildConfig.VERSION_CODE);
		if (!editor.commit()) throw new IOException("Unable to commit runtime publish cache");
		Log.i(TAG, "DIAG copyBclAssemblies copied_bcl_assets count=" + bcl.length + " stamp=" + stamp + " dest=" + describeFile(destDir));
	}

	// Stream only the selected VM and common files. Read through the XZ footer
	// before the caller can commit the cache stamp, even on the last assembly.
	private void publishPacked(LinkedHashMap<String, PackedAssembly> packed, Set<String> privateNames,
			File privateDir, File destDir, byte[] buffer) throws IOException {
		// The index already excludes the unselected VM. Never reopen assets to estimate progress.
		long total = progressListener == null ? 0 : packed.values().stream().mapToLong(PackedAssembly::size).sum();
		long published = 0;
		for (String group : new String[] {"shared", "coreclr", "mono"}) {
			if (packed.values().stream().noneMatch(entry -> group.equals(entry.group()))) continue;
			try (InputStream asset = assets.open(group + ".xz");
					XZInputStream input = new XZInputStream(new BufferedInputStream(asset, BUFFER_SIZE), 16 * 1024)) {
				for (var item : packed.entrySet()) {
					if (!group.equals(item.getValue().group())) continue;
					String name = item.getKey();
					File dir = privateNames.contains(name) ? privateDir : destDir;
					publishStream(input, new File(dir, name), buffer, false, item.getValue().size());
					if (total > 0) {
						published += item.getValue().size();
						reportProgress(RUNTIME_START + (int) ((GAME_FILES_START - RUNTIME_START) * published / total));
					}
				}
				if (input.read() != -1) throw new IOException("Extra runtime bytes: " + group);
			}
		}
	}

	private static boolean isRuntimeAsset(String name) {
		return !CompatPackManager.ENTRY_DLL.equals(name) && !"MonoMod.Utils.dll".equals(name) && !isRuntimeMetadata(name);
	}

	private static boolean isRuntimeMetadata(String name) {
		return AndroidRuntimeEnvironment.CORECLR_MARKER.equals(name) || DUAL_RUNTIME_MARKER.equals(name)
			|| CORECLR_PRIVATE.equals(name) || MONO_FILES.equals(name) || PACKED_FILES.equals(name);
	}

	private void syncMonoModUtils(File destDir, String assetName) throws IOException {
		// A same-version sideload can retain the unsafe old helper in publish.
		// Compare bytes before the BCL cache hit, including when compat is disabled.
		File dest = new File(destDir, "MonoMod.Utils.dll");
		if (assetHasSameContent(assetName, dest)) {
			return;
		}
		File temp = File.createTempFile("MonoMod.Utils.", ".tmp", destDir);
		try {
			try (InputStream input = assets.open(assetName)) {
				writeStream(input, temp, new byte[BUFFER_SIZE]);
			}
			if (!assetHasSameContent(assetName, temp)) {
				throw new IOException("Prepared MonoMod assembly does not match APK asset");
			}
			replaceFile(temp, dest);
			Log.i(TAG, "Refreshed MonoMod.Utils.dll from APK content");
		} finally {
			temp.delete();
		}
	}

	private boolean assetHasSameContent(String assetName, File file) throws IOException {
		if (!file.isFile()) {
			return false;
		}
		try (InputStream asset = assets.open(assetName);
			 InputStream existing = new BufferedInputStream(new FileInputStream(file))) {
			return streamsHaveSameContent(asset, existing);
		}
	}

	private void syncCompatEntryDll(File destDir, boolean compatEnabled, File selectedCompatDll) throws IOException {
		File dest = new File(destDir, "STS2Mobile.dll");
		Log.i(TAG, "DIAG syncCompatEntryDll begin compat_enabled=" + compatEnabled + " selected=" + describeFile(selectedCompatDll) + " dest_before=" + describeFile(dest));
		if (!compatEnabled) {
			deleteFileIfExists(dest);
			Log.i(TAG, "DIAG syncCompatEntryDll deleted_because_disabled dest_after=" + describeFile(dest));
			return;
		}
		if (selectedCompatDll != null && selectedCompatDll.isFile()) {
			boolean copied = copyFileIfContentDifferent(selectedCompatDll, dest);
			Log.i(TAG, "DIAG syncCompatEntryDll content_action=" + (copied ? "copied" : "already_matching"));
			logPreparedFile("compat entry dll", "selected_pack", selectedCompatDll, dest);
			return;
		}
		String requestedPackId = new CompatPackManager(context).getSelectedPackIdIgnoringEnabled();
		if (requestedPackId != null && !requestedPackId.trim().isEmpty()) {
			deleteFileIfExists(dest);
			throw new IOException("Selected compatibility DLL is missing: " + requestedPackId);
		}
		try (InputStream inputStream = assets.open("dotnet_bcl/STS2Mobile.dll")) {
			// STS2Mobile.dll is small compared with the BCL/runtime set.  Refresh it
			// on every launch so sideloaded APK hotfixes replace stale files even when
			// versionCode and selected compat-pack stamp did not change.
			publishStream(inputStream, dest, new byte[BUFFER_SIZE]);
			logPreparedFile("compat entry dll", "asset_fallback", null, dest);
		} catch (IOException exception) {
			Log.w(TAG, "No fallback STS2Mobile.dll asset found; Android compatibility patcher will be unavailable.", exception);
			deleteFileIfExists(dest);
			Log.w(TAG, "Prepared compat entry dll missing after fallback failure: dest=" + dest.getAbsolutePath());
		}
	}

	private void logPreparedFile(String label, String sourceKind, File source, File dest) {
		try {
			StringBuilder builder = new StringBuilder();
			builder.append("Prepared ").append(label)
				.append(": source=").append(sourceKind)
				.append("; dest=").append(dest == null ? "null" : dest.getAbsolutePath());
			if (source != null) {
				builder.append("; source_path=").append(source.getAbsolutePath())
					.append("; source_exists=").append(source.isFile())
					.append("; source_bytes=").append(source.isFile() ? source.length() : -1L)
					.append("; source_mtime=").append(source.isFile() ? source.lastModified() : -1L)
					.append("; source_sha256=").append(source.isFile() ? sha256(source) : "missing");
			}
			if (dest != null) {
				builder.append("; dest_exists=").append(dest.isFile())
					.append("; dest_bytes=").append(dest.isFile() ? dest.length() : -1L)
					.append("; dest_mtime=").append(dest.isFile() ? dest.lastModified() : -1L)
					.append("; dest_sha256=").append(dest.isFile() ? sha256(dest) : "missing");
			}
			Log.i(TAG, builder.toString());
		} catch (Exception exception) {
			Log.w(TAG, "Unable to log prepared " + label + ".", exception);
		}
	}

	private String sha256(File file) throws Exception {
		MessageDigest digest = MessageDigest.getInstance("SHA-256");
		try (InputStream inputStream = new BufferedInputStream(new FileInputStream(file))) {
			byte[] buffer = new byte[64 * 1024];
			int read;
			while ((read = inputStream.read(buffer)) != -1) {
				digest.update(buffer, 0, read);
			}
		}
		byte[] hash = digest.digest();
		StringBuilder builder = new StringBuilder(hash.length * 2);
		for (byte value : hash) {
			builder.append(String.format(Locale.ROOT, "%02x", value & 0xff));
		}
		return builder.toString();
	}

	private boolean copyGameAssembliesIfNeeded(File srcDir, File destDir, Set<String> protectedBclNames, boolean forceCopy, boolean coreClr) throws IOException {
		Log.i(TAG, "DIAG copyGameAssemblies begin forceCopy=" + forceCopy + " src=" + describeFile(srcDir) + " dest=" + describeFile(destDir));
		if (!srcDir.isDirectory()) {
			Log.w(TAG, "Game assembly source directory is missing: " + srcDir.getAbsolutePath());
			return false;
		}
		FileBrowserSupport.ensureDirectory(destDir);
		File[] files = srcDir.listFiles();
		if (files == null) {
			Log.w(TAG, "DIAG copyGameAssemblies source_list_null src=" + srcDir.getAbsolutePath());
			return false;
		}
		Set<String> sourceNames = new HashSet<>();
		for (File src : files) {
			if (!src.isFile() || src.getName().endsWith(".so")) {
				continue;
			}
			String name = src.getName();
			if (protectedBclNames.contains(name) || isProtectedBclAssembly(name)) {
				continue;
			}
			sourceNames.add(name);
		}
		if (forceCopy) {
			deleteStaleGameAssemblies(destDir, protectedBclNames, sourceNames);
		}
		int copiedOrChecked = 0;
		byte[] buffer = null;
		for (File src : files) {
			if (!src.isFile() || src.getName().endsWith(".so")) {
				continue;
			}
			String name = src.getName();
			if (protectedBclNames.contains(name) || isProtectedBclAssembly(name)) {
				continue;
			}
			File dest = new File(destDir, name);
			if (forceCopy || !dest.isFile() || dest.length() != src.length() || dest.lastModified() < src.lastModified()) {
				if (buffer == null) buffer = new byte[BUFFER_SIZE];
				boolean adapt = coreClr && (name.equalsIgnoreCase("sts2.dll") || name.equalsIgnoreCase("Steamworks.NET.dll"));
				try (InputStream input = new FileInputStream(src)) {
					publishStream(input, dest, buffer, adapt);
				}
			}
			copiedOrChecked++;
			reportProgress(GAME_FILES_START + (VERIFY_START - GAME_FILES_START) * copiedOrChecked / sourceNames.size());
		}
		Log.i(TAG, "DIAG copyGameAssemblies end source_candidates=" + sourceNames.size() + " copied_or_checked=" + copiedOrChecked + " sts2_dll=" + describeFile(new File(destDir, "sts2.dll")) + " deps=" + describeFile(new File(destDir, "sts2.deps.json")) + " runtimeconfig=" + describeFile(new File(destDir, "sts2.runtimeconfig.json")));
		return true;
	}

	private void deleteStaleGameAssemblies(File destDir, Set<String> protectedBclNames, Set<String> sourceNames) throws IOException {
		File[] existingFiles = destDir.listFiles();
		if (existingFiles == null) {
			return;
		}
		for (File file : existingFiles) {
			String name = file.getName();
			if (!file.isFile() || sourceNames.contains(name) || protectedBclNames.contains(name) || isProtectedBclAssembly(name) || "STS2Mobile.dll".equals(name)) {
				continue;
			}
			String lower = name.toLowerCase(Locale.ROOT);
			if (lower.endsWith(".dll") || lower.endsWith(".json")) {
				deleteFileIfExists(file);
			}
		}
	}

	private String buildPayloadStamp() {
		File manifestFile = launchProfiles.getSelectedManifestFile();
		if (manifestFile == null || !manifestFile.isFile()) {
			return "no-payload";
		}
		try {
			org.json.JSONObject root = new org.json.JSONObject(FileBrowserSupport.readTextFile(manifestFile));
			org.json.JSONObject identity = root.optJSONObject("identity");
			org.json.JSONObject game = root.optJSONObject("game");
			String version = identity == null ? "" : identity.optString("version", "");
			String commit = identity == null ? "" : identity.optString("commit", "");
			long dllSize = identity == null ? 0L : identity.optLong("sts2_dll_size", 0L);
			if (dllSize <= 0L && game != null) {
				dllSize = game.optLong("dll_size", 0L);
			}
			return launchProfiles.getSelectedProfileId() + ":" + manifestFile.getAbsolutePath() + ":" + manifestFile.lastModified() + ":" + version + ":" + commit + ":" + dllSize;
		} catch (Exception exception) {
			return launchProfiles.getSelectedProfileId() + ":" + manifestFile.getAbsolutePath() + ":" + manifestFile.lastModified() + ":" + manifestFile.length();
		}
	}

	private File findAssembliesDir() {
		File root = launchProfiles.getSelectedGameDir();
		File[] children = root.listFiles();
		if (children != null) {
			for (File child : children) {
				if (child.isDirectory() && child.getName().startsWith("data_")) {
					return child;
				}
			}
		}
		return new File(root, PayloadManager.ASSEMBLY_DIR_NAME);
	}

	private boolean isProtectedBclAssembly(String name) {
		return isRuntimeMetadata(name) || name.regionMatches(true, 0, "System.", 0, 7)
			|| name.equalsIgnoreCase("mscorlib.dll")
			|| name.equalsIgnoreCase("netstandard.dll")
			|| name.equalsIgnoreCase("Microsoft.CSharp.dll")
			|| name.equalsIgnoreCase("Microsoft.VisualBasic.dll")
			|| name.equalsIgnoreCase("Microsoft.VisualBasic.Core.dll");
	}

	private boolean extractAssetIfChanged(String assetName, File dest) throws IOException {
		try (InputStream inputStream = assets.open(assetName)) {
			File parent = dest.getParentFile();
			if (parent != null) {
				FileBrowserSupport.ensureDirectory(parent);
			}
			File temp = File.createTempFile("overlay-", ".tmp", parent);
			try {
				writeStream(inputStream, temp, new byte[BUFFER_SIZE]);
				if (dest.isFile() && dest.length() == temp.length()) {
					return false;
				}
				replaceFile(temp, dest);
				return true;
			} finally {
				temp.delete();
			}
		}
	}

	// Compat matrix variants can have identical lengths and older extraction mtimes,
	// so target identity must be based on bytes rather than size/timestamp metadata.
	private boolean copyFileIfContentDifferent(File src, File dest) throws IOException {
		if (filesHaveSameContent(src, dest)) {
			return false;
		}
		copyFile(src, dest, new byte[BUFFER_SIZE]);
		if (!filesHaveSameContent(src, dest)) {
			throw new IOException("Copied file content does not match source: " + dest.getAbsolutePath());
		}
		return true;
	}

	private boolean filesHaveSameContent(File first, File second) throws IOException {
		if (first == null || second == null || !first.isFile() || !second.isFile()) {
			return false;
		}
		if (first.getCanonicalFile().equals(second.getCanonicalFile())) {
			return true;
		}
		if (first.length() != second.length()) {
			return false;
		}
		try (InputStream firstStream = new BufferedInputStream(new FileInputStream(first));
			 InputStream secondStream = new BufferedInputStream(new FileInputStream(second))) {
			return streamsHaveSameContent(firstStream, secondStream);
		}
	}

	private boolean streamsHaveSameContent(InputStream firstStream, InputStream secondStream) throws IOException {
		byte[] firstBuffer = new byte[FILE_COMPARE_BUFFER_SIZE];
		byte[] secondBuffer = new byte[FILE_COMPARE_BUFFER_SIZE];
		while (true) {
			int firstRead = readComparisonChunk(firstStream, firstBuffer);
			int secondRead = readComparisonChunk(secondStream, secondBuffer);
			if (firstRead != secondRead) {
				return false;
			}
			if (firstRead < 0) {
				return true;
			}
			for (int index = 0; index < firstRead; index++) {
				if (firstBuffer[index] != secondBuffer[index]) {
					return false;
				}
			}
		}
	}

	private int readComparisonChunk(InputStream inputStream, byte[] buffer) throws IOException {
		int total = 0;
		while (total < buffer.length) {
			int read = inputStream.read(buffer, total, buffer.length - total);
			if (read < 0) {
				break;
			}
			if (read == 0) {
				continue;
			}
			total += read;
		}
		return total == 0 ? -1 : total;
	}

	private void copyFile(File src, File dest, byte[] buffer) throws IOException {
		try (InputStream input = new FileInputStream(src)) {
			publishStream(input, dest, buffer);
		}
	}

	// The runtime can still have the old inode mapped. Truncate-and-rewrite can
	// invalidate live code/metadata pages even when the new DLL is identical.
	private void publishStream(InputStream input, File dest, byte[] buffer) throws IOException {
		publishStream(input, dest, buffer, false);
	}

	private void publishStream(InputStream input, File dest, byte[] buffer, boolean adapt) throws IOException {
		publishStream(input, dest, buffer, adapt, -1);
	}

	private void publishStream(InputStream input, File dest, byte[] buffer, boolean adapt, int length) throws IOException {
		File temp = File.createTempFile("publish-", ".tmp", dest.getParentFile());
		try {
			writeStream(input, temp, buffer, length);
			if (adapt && CoreClrGameImage.prepare(temp, buffer)) {
				Log.i(TAG, "CoreCLR ARM64 IL publish: " + dest.getName());
			}
			replaceFile(temp, dest);
		} finally {
			temp.delete();
		}
	}

	private void writeStream(InputStream inputStream, File temp, byte[] buffer) throws IOException {
		writeStream(inputStream, temp, buffer, -1);
	}

	private void writeStream(InputStream input, File temp, byte[] buffer, int remaining) throws IOException {
		try (OutputStream out = new FileOutputStream(temp)) {
			while (remaining != 0) {
				int count = input.read(buffer, 0, remaining < 0 ? buffer.length : Math.min(buffer.length, remaining));
				if (count < 0) {
					if (remaining > 0) throw new IOException("Truncated runtime assembly");
					break;
				}
				out.write(buffer, 0, count);
				if (remaining > 0) remaining -= count;
			}
		}
	}

	private void deleteFileIfExists(File file) throws IOException {
		if (file.exists() && !file.delete()) {
			throw new IOException("Unable to delete file: " + file.getAbsolutePath());
		}
	}

	private void replaceFile(File temp, File dest) throws IOException {
		if (!temp.renameTo(dest)) {
			throw new IOException("Unable to move prepared file into place: " + dest.getAbsolutePath());
		}
	}
}
