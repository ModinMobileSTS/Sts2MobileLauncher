package com.godot.game;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.TextUtils;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Enumeration;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Imports a user-provided or bundled PC game zip into the app-private payload
 * directory used by the restructured Android launcher.
 *
 * <p>The imported game body lives under {@code getFilesDir()/payloads/<id>/game};
 * launch profiles select one payload without copying it back to a fixed active
 * directory.  The APK and compatibility launcher/MOD stay separate from the body
 * and can be updated without rewriting the original game archive.</p>
 */
public final class PayloadManager {
	public interface ProgressListener {
		void onProgress(int percent, String message);
	}

	public static final class ImportControl {
		private volatile boolean cancelled;

		public void cancel() {
			cancelled = true;
		}

		public boolean isCancelled() {
			return cancelled;
		}

		public void throwIfCancelled() throws IOException {
			if (cancelled || Thread.currentThread().isInterrupted()) {
				throw new IOException("Import cancelled.");
			}
		}
	}

	public static final String GAME_DIR_NAME = "game";
	public static final String IMPORT_DIR_NAME = "payload_import";
	public static final String MANIFEST_FILE_NAME = ".payload_manifest.json";
	public static final String BUNDLED_PAYLOAD_ASSET = "payload/SlayTheSpire2.zip";
	public static final String PCK_FILE_NAME = "SlayTheSpire2.pck";
	public static final String RELEASE_INFO_FILE_NAME = "release_info.json";
	public static final String ASSEMBLY_DIR_NAME = "data_sts2_windows_x86_64";
	public static final String STS2_DLL_PATH = ASSEMBLY_DIR_NAME + "/sts2.dll";
	public static final String STS2_DEPS_PATH = ASSEMBLY_DIR_NAME + "/sts2.deps.json";
	public static final String STS2_RUNTIME_CONFIG_PATH = ASSEMBLY_DIR_NAME + "/sts2.runtimeconfig.json";

	private static final String PREFS_NAME = "sts2_payload_manager";
	private static final String KEY_BUNDLED_PAYLOAD_SHA256 = "bundled_payload_sha256";
	private static final String KEY_BUNDLED_PAYLOAD_PACKAGE_UPDATED_AT = "bundled_payload_package_updated_at";

	private static final int BUFFER_SIZE = 1024 * 1024;
	private static final int PCK_MAGIC_G = 0x47;
	private static final int PCK_MAGIC_D = 0x44;
	private static final int PCK_MAGIC_P = 0x50;
	private static final int PCK_MAGIC_C = 0x43;

	private final Context context;

	public PayloadManager(Context context) {
		this.context = context.getApplicationContext();
	}

	public Status getStatus() {
		return getStatusForGameDir(getGameDir());
	}

	private Status getStatusForGameDir(File gameDir) {
		JSONObject manifest = readManifestQuietly(gameDir);
		try {
			if (!gameDir.isDirectory()) {
				throw new IOException("Payload directory is missing.");
			}
			if (manifest == null) {
				throw new IOException("Payload manifest is missing; import the game zip again.");
			}
			File pck = new File(gameDir, PCK_FILE_NAME);
			File releaseInfoFile = new File(gameDir, RELEASE_INFO_FILE_NAME);
			File sts2Dll = new File(gameDir, STS2_DLL_PATH);
			requireFile(pck, "Missing " + PCK_FILE_NAME);
			requireFile(releaseInfoFile, "Missing " + RELEASE_INFO_FILE_NAME);
			requireFile(sts2Dll, "Missing " + STS2_DLL_PATH);
			validatePckMagic(pck);

			JSONObject releaseInfo = releaseInfoFromManifest(manifest);
			if (releaseInfo == null) {
				releaseInfo = new JSONObject(readTextFile(releaseInfoFile));
			}
			JSONObject source = manifest.optJSONObject("source");
			JSONObject game = manifest.optJSONObject("game");
			return new Status(
				true,
				"ready",
				gameDir,
				releaseInfo.optString("version", ""),
				releaseInfo.optString("commit", ""),
				source == null ? "" : source.optString("kind", ""),
				source == null ? "" : source.optString("display_name", ""),
				source == null ? "" : source.optString("sha256", ""),
				game == null ? pck.length() : game.optLong("pck_size", pck.length()),
				game == null ? sts2Dll.length() : game.optLong("dll_size", sts2Dll.length()),
				game == null ? 0 : game.optInt("file_count", 0),
				game == null ? 0L : game.optLong("total_uncompressed_bytes", 0L),
				manifest
			);
		} catch (Exception exception) {
			String message = exception.getMessage() == null ? exception.toString() : exception.getMessage();
			return new Status(false, message, gameDir, "", "", "", "", "", 0, 0, 0, 0, manifest);
		}
	}

	public boolean hasReadyPayload() {
		return getStatus().ready;
	}

	public boolean hasBundledPayload() {
		try (InputStream ignored = context.getAssets().open(BUNDLED_PAYLOAD_ASSET)) {
			return true;
		} catch (IOException ignored) {
			return false;
		}
	}

	public boolean isCurrentBundledPayloadImported() throws Exception {
		if (!hasBundledPayload()) {
			return false;
		}
		String bundledSha256 = getCurrentBundledPayloadSha256();
		if (TextUtils.isEmpty(bundledSha256)) {
			return false;
		}
		for (LaunchProfileManager.GamePayload payload : new LaunchProfileManager(context).listPayloads()) {
			if (payload == null || !payload.ready || payload.manifest == null) {
				continue;
			}
			JSONObject source = payload.manifest.optJSONObject("source");
			if (source != null && bundledSha256.equalsIgnoreCase(source.optString("sha256", ""))) {
				return true;
			}
		}
		return false;
	}

	public Status importPayloadZip(Uri uri) throws Exception {
		return importPayloadZip(uri, null, null);
	}

	public Status importPayloadZip(Uri uri, ProgressListener progressListener, ImportControl control) throws Exception {
		return importPayloadZip(uri, progressListener, control, null);
	}

	Status importPayloadZip(Uri uri, ProgressListener progressListener, ImportControl control, ZipImport.PasswordPrompt passwords) throws Exception {
		ensureDirectory(getImportRootDir());
		String displayName = queryDisplayName(uri);
		if (displayName == null || displayName.trim().isEmpty()) {
			displayName = "selected-payload.archive";
		}
		long sourceSize = querySize(uri);
		File sourceArchive = new File(getImportRootDir(), "source-" + UUID.randomUUID() + ".archive");
		String sha256;
		reportProgress(progressListener, 1, "copy");
		try (InputStream inputStream = context.getContentResolver().openInputStream(uri)) {
			if (inputStream == null) {
				throw new IOException("Unable to open selected payload archive.");
			}
			sha256 = copyToFileWithSha256(inputStream, sourceArchive, sourceSize, progressListener, control, 1, 35);
		}
		if (sourceSize < 0) {
			sourceSize = sourceArchive.length();
		}
		ArchiveFormatDetector.Format format = ArchiveFormatDetector.detect(sourceArchive, displayName);
		if (format == ArchiveFormatDetector.Format.UNKNOWN) {
			deleteIfExists(sourceArchive);
			throw new IOException("Selected payload is not a supported archive.");
		}
		SourceInfo source = new SourceInfo(format == ArchiveFormatDetector.Format.ZIP ? "saf_zip" : "saf_archive", displayName, sourceSize, sha256);
		return installFromArchive(sourceArchive, source, progressListener, control, passwords);
	}

	public Status extractBundledPayload() throws Exception {
		return extractBundledPayload(null, null);
	}

	public Status extractBundledPayload(ProgressListener progressListener, ImportControl control) throws Exception {
		if (!hasBundledPayload()) {
			throw new IOException("Bundled payload asset is not present: " + BUNDLED_PAYLOAD_ASSET);
		}
		ensureDirectory(getImportRootDir());
		File sourceZip = new File(getImportRootDir(), "bundled-source-" + UUID.randomUUID() + ".zip");
		String sha256;
		reportProgress(progressListener, 1, "copy");
		try (InputStream inputStream = context.getAssets().open(BUNDLED_PAYLOAD_ASSET)) {
			sha256 = copyToFileWithSha256(inputStream, sourceZip, -1, progressListener, control, 1, 35);
		}
		SourceInfo source = new SourceInfo("bundled_zip", "SlayTheSpire2.zip", sourceZip.length(), sha256);
		return installFromArchive(sourceZip, source, progressListener, control, null);
	}

	public void clearPayload() {
		try {
			new LaunchProfileManager(context).clearSelectedProfileAndUnusedPayload();
		} catch (Exception exception) {
			android.util.Log.w("Sts2Re", "Unable to clear selected launch profile payload safely.", exception);
		}
		deleteRecursively(getImportRootDir());
	}

	public File getGameDir() {
		return new LaunchProfileManager(context).getSelectedGameDir();
	}

	public File getManifestFile() {
		return new LaunchProfileManager(context).getSelectedManifestFile();
	}

	/** The caller owns the download directory until it is renamed into the payload store. */
	public Status importPayloadDirectory(File sourceDirectory, SourceInfo source, ProgressListener progressListener, ImportControl control) throws Exception {
		checkCancelled(control);
		if (sourceDirectory == null || !sourceDirectory.isDirectory()) {
			throw new IOException("Downloaded payload directory is missing.");
		}
		return installPreparedDirectory(sourceDirectory, source, progressListener, control);
	}

	private Status installFromArchive(File sourceArchive, SourceInfo source, ProgressListener progressListener, ImportControl control,
			ZipImport.PasswordPrompt passwords) throws Exception {
		checkCancelled(control);
		File importRoot = getImportRootDir();
		ensureDirectory(importRoot);
		cleanupOldImportScratch(importRoot, sourceArchive);

		File staging = new File(importRoot, "staging-" + UUID.randomUUID());
		try {
			ensureDirectory(staging);
			reportProgress(progressListener, 36, "extract");
			extractArchiveSafely(sourceArchive, staging, progressListener, control, source.displayName, passwords);
			return installPreparedDirectory(staging, source, progressListener, control);
		} finally {
			deleteIfExists(sourceArchive);
			deleteRecursively(staging);
		}
	}

	private Status installPreparedDirectory(File staging, SourceInfo source, ProgressListener progressListener, ImportControl control) throws Exception {
		ensureDirectory(getImportRootDir());
		File backup = new File(getImportRootDir(), "payload-backup-" + UUID.randomUUID());
		File targetGameDir = null;
		boolean targetMovedToBackup = false;
		boolean installed = false;
		try {
			checkCancelled(control);
			reportProgress(progressListener, 86, "validate");
			normalizePayloadRootIfNeeded(staging);
			validateGameDir(staging);
			reportProgress(progressListener, 91, "patch");
			checkCancelled(control);
			PckPatcher.PatchResult patchResult = patchPayloadPck(staging);
			checkCancelled(control);
			Validation validation = validateGameDir(staging);
			reportProgress(progressListener, 96, "install");
			checkCancelled(control);
			writeManifest(staging, source, validation, patchResult);
			LaunchProfileManager launchProfiles = new LaunchProfileManager(context);
			JSONObject manifest = new JSONObject(readTextFile(new File(staging, MANIFEST_FILE_NAME)));
			String payloadId = launchProfiles.buildPayloadId(manifest);
			targetGameDir = launchProfiles.getPayloadGameDir(payloadId);
			File targetParent = targetGameDir.getParentFile();
			if (targetParent != null) {
				ensureDirectory(targetParent);
			}
			if (targetGameDir.exists()) {
				if (!targetGameDir.renameTo(backup)) {
					throw new IOException("Unable to move existing payload aside: " + targetGameDir.getAbsolutePath());
				}
				targetMovedToBackup = true;
			}
			if (!staging.renameTo(targetGameDir)) {
				if (targetMovedToBackup && backup.exists()) {
					backup.renameTo(targetGameDir);
				}
				throw new IOException("Unable to install payload into: " + targetGameDir.getAbsolutePath());
			}
			installed = true;
			deleteRecursively(backup);
			LaunchProfileManager.GamePayload payload = launchProfiles.readPayload(payloadId);
			if (payload != null) {
				launchProfiles.createOrSelectDefaultProfileForPayload(payload, true);
			}
			reportProgress(progressListener, 100, "done");
			return getStatusForGameDir(targetGameDir);
		} finally {
			if (!installed) {
				if (targetMovedToBackup && backup.exists() && targetGameDir != null && !targetGameDir.exists()) {
					backup.renameTo(targetGameDir);
				}
			}
			if (installed) {
				deleteRecursively(backup);
			}
		}
	}

	private void extractArchiveSafely(File sourceArchive, File targetRoot, ProgressListener progressListener, ImportControl control,
			String displayName, ZipImport.PasswordPrompt passwords) throws Exception {
		ArchiveFormatDetector.Format format = ArchiveFormatDetector.detect(sourceArchive, displayName);
		if (format == ArchiveFormatDetector.Format.UNKNOWN) {
			throw new ArchiveExtractor.UnsupportedArchiveException("Unsupported or unrecognized archive format.");
		}
		ArchiveExtractor.Cancellation cancellation = control == null ? null : control::throwIfCancelled;
		ArchiveExtractor.ProgressListener progress = (processedBytes, totalBytes) -> {
			long denominator = totalBytes > 0L ? totalBytes : sourceArchive.length();
			int percent = 36;
			if (denominator > 0L && processedBytes > 0L) {
				long span = processedBytes >= denominator ? 49L : (processedBytes * 49L) / denominator;
				percent += (int) Math.min(49L, span);
			}
			reportProgress(progressListener, percent, "extract");
		};
		if (format != ArchiveFormatDetector.Format.ZIP) {
			ArchiveExtractor.extract(sourceArchive, targetRoot, progress, cancellation);
			return;
		}
		String canonicalRoot = targetRoot.getCanonicalPath();
		if (ZipImport.extractIfEncrypted(sourceArchive, displayName, passwords,
				(name, directory) -> resolveZipEntry(targetRoot, canonicalRoot, name, directory), progress, cancellation)) {
			return;
		}
		extractZipSafely(sourceArchive, targetRoot, canonicalRoot, progressListener, control);
	}

	private void extractZipSafely(File zipFile, File targetRoot, String canonicalRoot, ProgressListener progressListener, ImportControl control) throws IOException {
		checkCancelled(control);
		ZipFile archive;
		try {
			archive = new ZipFile(zipFile);
		} catch (ZipException unreadableDirectory) {
			// Local headers can still be readable. Never replay entries after extraction starts:
			// that would reset progress and could bypass a rejected central-directory path.
			checkCancelled(control);
			try {
				extractWithZipInputStream(zipFile, targetRoot, canonicalRoot, progressListener, control);
			} catch (IOException streamException) {
				streamException.addSuppressed(unreadableDirectory);
				throw streamException;
			}
			return;
		}
		try (archive) {
			Enumeration<? extends ZipEntry> sizeEntries = archive.entries();
			long totalBytes = 0L;
			while (sizeEntries.hasMoreElements()) {
				ZipEntry entry = sizeEntries.nextElement();
				if (!entry.isDirectory() && entry.getSize() > 0) {
					totalBytes += entry.getSize();
				}
			}
			final long totalExtractBytes = totalBytes;
			Enumeration<? extends ZipEntry> entries = archive.entries();
			long processedBytes = 0L;
			while (entries.hasMoreElements()) {
				checkCancelled(control);
				ZipEntry entry = entries.nextElement();
				long before = processedBytes;
				try (InputStream input = archive.getInputStream(entry)) {
					extractEntry(targetRoot, canonicalRoot, entry, input, bytes -> {
						if (totalExtractBytes > 0) {
							reportProgress(progressListener, 36 + (int)Math.min(49, ((before + bytes) * 49L) / totalExtractBytes), "extract");
						}
					}, control);
				}
				if (!entry.isDirectory() && entry.getSize() > 0) {
					processedBytes += entry.getSize();
				}
			}
		}
	}

	private void extractWithZipInputStream(File zipFile, File targetRoot, String canonicalRoot, ProgressListener progressListener, ImportControl control) throws IOException {
		try (InputStream fileInput = new BufferedInputStream(new FileInputStream(zipFile));
			 ZipInputStream zipInput = new ZipInputStream(fileInput)) {
			ZipEntry entry;
			int entryCount = 0;
			while ((entry = zipInput.getNextEntry()) != null) {
				checkCancelled(control);
				final int currentEntry = entryCount;
				extractEntry(targetRoot, canonicalRoot, entry, zipInput, bytes -> reportProgress(progressListener, Math.min(84, 36 + currentEntry), "extract"), control);
				zipInput.closeEntry();
				entryCount++;
			}
		}
	}

	private interface ByteProgress {
		void onBytes(long bytes);
	}

	private void extractEntry(File targetRoot, String canonicalRoot, ZipEntry entry, InputStream entryInputStream, ByteProgress progress, ImportControl control) throws IOException {
		File outputFile = resolveZipEntry(targetRoot, canonicalRoot, entry.getName(), entry.isDirectory());
		if (outputFile == null) return;
		try (OutputStream outputStream = new BufferedOutputStream(new FileOutputStream(outputFile))) {
			copy(entryInputStream, outputStream, entry.getSize(), progress, control);
		}
	}

	private File resolveZipEntry(File targetRoot, String canonicalRoot, String name, boolean directory) throws IOException {
		String entryName = normalizeEntryName(name);
		if (entryName.isEmpty() || shouldSkipEntry(entryName)) return null;
		File outputFile = new File(targetRoot, entryName);
		String outputPath = outputFile.getCanonicalPath();
		if (isDangerousEntry(entryName) || (!outputPath.equals(canonicalRoot) && !outputPath.startsWith(canonicalRoot + File.separator))) {
			throw new IOException("Blocked invalid zip entry: " + name);
		}
		if (directory) {
			ensureDirectory(outputFile);
			return null;
		}
		ensureDirectory(outputFile.getParentFile());
		return outputFile;
	}

	private void normalizePayloadRootIfNeeded(File staging) throws IOException {
		if (hasRequiredGameFiles(staging)) {
			return;
		}
		File[] children = staging.listFiles();
		if (children == null || children.length == 0) {
			return;
		}
		File payloadRoot = null;
		for (File child : children) {
			if (child.isDirectory() && hasRequiredGameFiles(child)) {
				if (payloadRoot != null) {
					return;
				}
				payloadRoot = child;
			}
		}
		if (payloadRoot == null) {
			return;
		}
		for (File child : children) {
			if (!child.equals(payloadRoot)) {
				deleteRecursively(child);
			}
		}
		File[] nested = payloadRoot.listFiles();
		if (nested == null) {
			return;
		}
		for (File child : nested) {
			File destination = new File(staging, child.getName());
			if (destination.exists()) {
				throw new IOException("Unable to flatten payload root; destination already exists: " + destination.getAbsolutePath());
			}
			if (!child.renameTo(destination)) {
				throw new IOException("Unable to flatten payload root entry: " + child.getAbsolutePath());
			}
		}
		deleteRecursively(payloadRoot);
	}

	private boolean hasRequiredGameFiles(File gameDir) {
		return new File(gameDir, PCK_FILE_NAME).isFile()
			&& new File(gameDir, RELEASE_INFO_FILE_NAME).isFile()
			&& new File(gameDir, STS2_DLL_PATH).isFile()
			&& new File(gameDir, STS2_DEPS_PATH).isFile()
			&& new File(gameDir, STS2_RUNTIME_CONFIG_PATH).isFile();
	}

	private Validation validateGameDir(File gameDir) throws Exception {
		if (!gameDir.isDirectory()) {
			throw new IOException("Payload directory is missing.");
		}
		File pck = new File(gameDir, PCK_FILE_NAME);
		File releaseInfoFile = new File(gameDir, RELEASE_INFO_FILE_NAME);
		File sts2Dll = new File(gameDir, STS2_DLL_PATH);
		File deps = new File(gameDir, STS2_DEPS_PATH);
		File runtimeConfig = new File(gameDir, STS2_RUNTIME_CONFIG_PATH);
		requireFile(pck, "Missing " + PCK_FILE_NAME);
		requireFile(releaseInfoFile, "Missing " + RELEASE_INFO_FILE_NAME);
		requireFile(sts2Dll, "Missing " + STS2_DLL_PATH);
		requireFile(deps, "Missing " + STS2_DEPS_PATH);
		requireFile(runtimeConfig, "Missing " + STS2_RUNTIME_CONFIG_PATH);
		validatePckMagic(pck);
		JSONObject releaseInfo = new JSONObject(readTextFile(releaseInfoFile));
		Counter counter = new Counter();
		countFiles(gameDir, counter);
		return new Validation(releaseInfo, pck.length(), sts2Dll.length(), counter.files, counter.bytes, sha256(sts2Dll), sha256(pck));
	}

	private PckPatcher.PatchResult patchPayloadPck(File gameDir) throws IOException {
		return PckPatcher.patchSentry(new File(gameDir, PCK_FILE_NAME));
	}

	public PckPatcher.PatchResult patchInstalledPayloadIfNeeded() throws IOException {
		File gameDir = getGameDir();
		File pck = new File(gameDir, PCK_FILE_NAME);
		if (!pck.isFile()) {
			return null;
		}
		PckPatcher.PatchResult result = PckPatcher.patchSentry(pck);
		// Record even a no-op patch result so legacy installs do not rescan the PCK on every launch.
		updateManifestPckPatchInfo(gameDir, result);
		return result;
	}

	private void writeManifest(File gameDir, SourceInfo source, Validation validation, PckPatcher.PatchResult patchResult) throws Exception {
		JSONObject root = new JSONObject();
		root.put("schema", 1);
		root.put("imported_at_unix", System.currentTimeMillis() / 1000L);

		JSONObject sourceJson = new JSONObject();
		sourceJson.put("kind", source.kind);
		sourceJson.put("display_name", source.displayName);
		sourceJson.put("size", source.size);
		sourceJson.put("sha256", source.sha256);
		if (source.extras != null) {
			for (java.util.Iterator<String> keys = source.extras.keys(); keys.hasNext(); ) {
				String key = keys.next();
				sourceJson.put(key, source.extras.opt(key));
			}
		}
		root.put("source", sourceJson);

		JSONObject identityJson = new JSONObject();
		identityJson.put("release_info", validation.releaseInfo);
		identityJson.put("version", validation.releaseInfo.optString("version", ""));
		identityJson.put("commit", validation.releaseInfo.optString("commit", ""));
		identityJson.put("branch", validation.releaseInfo.optString("branch", ""));
		identityJson.put("main_assembly_hash", validation.releaseInfo.opt("main_assembly_hash"));
		identityJson.put("sts2_dll_sha256", validation.dllSha256);
		identityJson.put("sts2_dll_size", validation.dllSize);
		identityJson.put("pck_sha256_after_patch", validation.pckSha256);
		root.put("identity", identityJson);

		JSONObject gameJson = new JSONObject();
		gameJson.put("pck_size", validation.pckSize);
		gameJson.put("release_info", validation.releaseInfo);
		gameJson.put("sts2_dll_sha256", validation.dllSha256);
		gameJson.put("pck_sha256_after_patch", validation.pckSha256);
		gameJson.put("dll_size", validation.dllSize);
		gameJson.put("file_count", validation.fileCount);
		gameJson.put("total_uncompressed_bytes", validation.totalBytes);
		root.put("game", gameJson);

		JSONObject compatJson = new JSONObject();
		compatJson.put("required_port_mod_version", "0.1.0");
		compatJson.put("payload_layout", "pc_zip_flat_v1");
		if (patchResult != null) {
			compatJson.put("pck_patches", patchResult.toJson());
		}
		root.put("compat", compatJson);

		writeTextFile(new File(gameDir, MANIFEST_FILE_NAME), root.toString(2));
	}

	private void updateManifestPckPatchInfo(File gameDir, PckPatcher.PatchResult patchResult) {
		try {
			File manifestFile = new File(gameDir, MANIFEST_FILE_NAME);
			JSONObject root = manifestFile.isFile() ? new JSONObject(readTextFile(manifestFile)) : new JSONObject();
			JSONObject compat = root.optJSONObject("compat");
			if (compat == null) {
				compat = new JSONObject();
				root.put("compat", compat);
			}
			compat.put("pck_patches", patchResult.toJson());
			File pck = new File(gameDir, PCK_FILE_NAME);
			if (pck.isFile()) {
				String pckSha256 = sha256(pck);
				JSONObject identity = root.optJSONObject("identity");
				if (identity != null) {
					identity.put("pck_sha256_after_patch", pckSha256);
				}
				JSONObject game = root.optJSONObject("game");
				if (game != null) {
					game.put("pck_sha256_after_patch", pckSha256);
				}
			}
			writeTextFile(manifestFile, root.toString(2));
		} catch (Exception exception) {
			android.util.Log.w("Sts2Re", "Failed to update payload manifest with PCK patch info", exception);
		}
	}

	private File getImportRootDir() {
		return new File(context.getFilesDir(), IMPORT_DIR_NAME);
	}

	private void cleanupOldImportScratch(File importRoot, File keepFile) {
		File[] children = importRoot.listFiles();
		if (children == null) {
			return;
		}
		String keepPath = null;
		try {
			keepPath = keepFile == null ? null : keepFile.getCanonicalPath();
		} catch (IOException ignored) {
		}
		for (File child : children) {
			String name = child.getName();
			if (name.startsWith("staging-") || name.startsWith("backup-") || name.startsWith("source-") || name.startsWith("bundled-source-")) {
				try {
					if (keepPath != null && keepPath.equals(child.getCanonicalPath())) {
						continue;
					}
				} catch (IOException ignored) {
				}
				deleteRecursively(child);
			}
		}
	}

	private JSONObject readManifestQuietly(File gameDir) {
		try {
			File manifest = new File(gameDir, MANIFEST_FILE_NAME);
			if (!manifest.isFile()) {
				return null;
			}
			return new JSONObject(readTextFile(manifest));
		} catch (Exception ignored) {
			return null;
		}
	}

	private JSONObject releaseInfoFromManifest(JSONObject manifest) {
		if (manifest == null) {
			return null;
		}
		JSONObject identity = manifest.optJSONObject("identity");
		JSONObject releaseInfo = identity == null ? null : identity.optJSONObject("release_info");
		if (releaseInfo != null) {
			return releaseInfo;
		}
		JSONObject game = manifest.optJSONObject("game");
		return game == null ? null : game.optJSONObject("release_info");
	}

	private String copyToFileWithSha256(InputStream inputStream, File destination) throws Exception {
		return copyToFileWithSha256(inputStream, destination, -1, null, null, 0, 100);
	}

	private String getCurrentBundledPayloadSha256() throws Exception {
		long packageUpdatedAt = getPackageLastUpdateTime();
		SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
		String cachedSha256 = prefs.getString(KEY_BUNDLED_PAYLOAD_SHA256, "");
		long cachedPackageUpdatedAt = prefs.getLong(KEY_BUNDLED_PAYLOAD_PACKAGE_UPDATED_AT, -1L);
		if (!TextUtils.isEmpty(cachedSha256) && cachedPackageUpdatedAt == packageUpdatedAt) {
			return cachedSha256;
		}
		String sha256;
		try (InputStream inputStream = context.getAssets().open(BUNDLED_PAYLOAD_ASSET)) {
			sha256 = sha256(inputStream);
		}
		prefs.edit()
			.putString(KEY_BUNDLED_PAYLOAD_SHA256, sha256)
			.putLong(KEY_BUNDLED_PAYLOAD_PACKAGE_UPDATED_AT, packageUpdatedAt)
			.apply();
		return sha256;
	}

	private long getPackageLastUpdateTime() {
		try {
			PackageInfo packageInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
			return packageInfo.lastUpdateTime;
		} catch (Exception ignored) {
			return -1L;
		}
	}

	private String copyToFileWithSha256(InputStream inputStream, File destination, long totalBytes, ProgressListener progressListener, ImportControl control, int startPercent, int endPercent) throws Exception {
		MessageDigest digest = MessageDigest.getInstance("SHA-256");
		File parent = destination.getParentFile();
		if (parent != null) {
			ensureDirectory(parent);
		}
		try (DigestInputStream digestInputStream = new DigestInputStream(new BufferedInputStream(inputStream), digest);
			 OutputStream outputStream = new BufferedOutputStream(new FileOutputStream(destination))) {
			copy(digestInputStream, outputStream, totalBytes, bytes -> {
				if (totalBytes > 0) {
					int span = Math.max(1, endPercent - startPercent);
					reportProgress(progressListener, startPercent + (int)Math.min(span, (bytes * span) / totalBytes), "copy");
				}
			}, control);
		}
		return toHex(digest.digest());
	}

	private void copy(InputStream inputStream, OutputStream outputStream) throws IOException {
		copy(inputStream, outputStream, -1, null, null);
	}

	private void copy(InputStream inputStream, OutputStream outputStream, long totalBytes, ByteProgress progress, ImportControl control) throws IOException {
		byte[] buffer = new byte[BUFFER_SIZE];
		int read;
		long written = 0L;
		while ((read = inputStream.read(buffer)) != -1) {
			checkCancelled(control);
			outputStream.write(buffer, 0, read);
			written += read;
			if (progress != null) {
				progress.onBytes(written);
			}
		}
		outputStream.flush();
	}

	private void reportProgress(ProgressListener listener, int percent, String message) {
		if (listener != null) {
			listener.onProgress(Math.max(0, Math.min(100, percent)), message == null ? "" : message);
		}
	}

	private void checkCancelled(ImportControl control) throws IOException {
		if (control != null) {
			control.throwIfCancelled();
		}
	}

	private void validatePckMagic(File pck) throws Exception {
		try (InputStream inputStream = new FileInputStream(pck)) {
			int a = inputStream.read();
			int b = inputStream.read();
			int c = inputStream.read();
			int d = inputStream.read();
			if (a != PCK_MAGIC_G || b != PCK_MAGIC_D || c != PCK_MAGIC_P || d != PCK_MAGIC_C) {
				throw new IOException("Invalid " + PCK_FILE_NAME + " magic; expected GDPC.");
			}
		}
	}

	private void requireFile(File file, String message) throws IOException {
		if (!file.isFile() || file.length() <= 0) {
			throw new IOException(message);
		}
	}

	private void countFiles(File file, Counter counter) {
		if (file == null || !file.exists()) {
			return;
		}
		if (file.isDirectory()) {
			File[] children = file.listFiles();
			if (children != null) {
				for (File child : children) {
					countFiles(child, counter);
				}
			}
			return;
		}
		counter.files++;
		counter.bytes += file.length();
	}

	private String normalizeEntryName(String name) {
		if (name == null) {
			return "";
		}
		String normalized = name.replace('\\', '/').trim();
		while (normalized.startsWith("/")) {
			normalized = normalized.substring(1);
		}
		return normalized;
	}

	private boolean shouldSkipEntry(String entryName) {
		return entryName.startsWith("__MACOSX/")
			|| entryName.endsWith("/.DS_Store")
			|| entryName.equals(".DS_Store");
	}

	private boolean isDangerousEntry(String entryName) {
		return entryName.equals("..")
			|| entryName.startsWith("../")
			|| entryName.contains("/../")
			|| entryName.endsWith("/..")
			|| entryName.contains(":");
	}

	private String queryDisplayName(Uri uri) {
		Cursor cursor = null;
		try {
			cursor = context.getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null);
			if (cursor != null && cursor.moveToFirst()) {
				int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
				if (index >= 0) {
					return cursor.getString(index);
				}
			}
		} catch (Exception ignored) {
		} finally {
			if (cursor != null) {
				cursor.close();
			}
		}
		return null;
	}

	private long querySize(Uri uri) {
		Cursor cursor = null;
		try {
			cursor = context.getContentResolver().query(uri, new String[] { OpenableColumns.SIZE }, null, null, null);
			if (cursor != null && cursor.moveToFirst()) {
				int index = cursor.getColumnIndex(OpenableColumns.SIZE);
				if (index >= 0 && !cursor.isNull(index)) {
					return cursor.getLong(index);
				}
			}
		} catch (Exception ignored) {
		} finally {
			if (cursor != null) {
				cursor.close();
			}
		}
		return -1L;
	}

	private String readTextFile(File file) throws IOException {
		try (InputStream inputStream = new FileInputStream(file);
			 ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
			copy(inputStream, outputStream);
			return new String(outputStream.toByteArray(), StandardCharsets.UTF_8);
		}
	}

	private void writeTextFile(File file, String value) throws IOException {
		File parent = file.getParentFile();
		if (parent != null) {
			ensureDirectory(parent);
		}
		try (OutputStream outputStream = new BufferedOutputStream(new FileOutputStream(file))) {
			byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
			outputStream.write(bytes, 0, bytes.length);
		}
	}

	private String sha256(File file) throws Exception {
		try (InputStream inputStream = new BufferedInputStream(new FileInputStream(file))) {
			return sha256(inputStream);
		}
	}

	private String sha256(InputStream inputStream) throws Exception {
		MessageDigest digest = MessageDigest.getInstance("SHA-256");
		byte[] buffer = new byte[8192];
		int read;
		while ((read = inputStream.read(buffer)) != -1) {
			digest.update(buffer, 0, read);
		}
		return toHex(digest.digest());
	}

	private String toHex(byte[] bytes) {
		StringBuilder builder = new StringBuilder(bytes.length * 2);
		for (byte value : bytes) {
			builder.append(String.format(Locale.US, "%02x", value & 0xff));
		}
		return builder.toString();
	}

	private void ensureDirectory(File directory) {
		if (directory.isDirectory()) {
			return;
		}
		if (!directory.mkdirs() && !directory.isDirectory()) {
			throw new RuntimeException("Unable to create directory: " + directory.getAbsolutePath());
		}
	}

	private void deleteIfExists(File file) {
		if (file != null && file.exists() && !file.delete()) {
			throw new RuntimeException("Unable to delete: " + file.getAbsolutePath());
		}
	}

	private void deleteRecursively(File file) {
		if (file == null || !file.exists()) {
			return;
		}
		if (file.isDirectory()) {
			File[] children = file.listFiles();
			if (children != null) {
				for (File child : children) {
					deleteRecursively(child);
				}
			}
		}
		deleteIfExists(file);
	}

	public static final class Status {
		public final boolean ready;
		public final String message;
		public final File gameDir;
		public final String version;
		public final String commit;
		public final String sourceKind;
		public final String sourceName;
		public final String sourceSha256;
		public final long pckSize;
		public final long dllSize;
		public final int fileCount;
		public final long totalBytes;
		public final JSONObject manifest;

		Status(boolean ready, String message, File gameDir, String version, String commit, String sourceKind, String sourceName, String sourceSha256, long pckSize, long dllSize, int fileCount, long totalBytes, JSONObject manifest) {
			this.ready = ready;
			this.message = message == null ? "" : message;
			this.gameDir = gameDir;
			this.version = version == null ? "" : version;
			this.commit = commit == null ? "" : commit;
			this.sourceKind = sourceKind == null ? "" : sourceKind;
			this.sourceName = sourceName == null ? "" : sourceName;
			this.sourceSha256 = sourceSha256 == null ? "" : sourceSha256;
			this.pckSize = pckSize;
			this.dllSize = dllSize;
			this.fileCount = fileCount;
			this.totalBytes = totalBytes;
			this.manifest = manifest;
		}

		public String shortVersionLabel() {
			if (!TextUtils.isEmpty(version) && !TextUtils.isEmpty(commit)) {
				return version + " (" + commit + ")";
			}
			if (!TextUtils.isEmpty(version)) {
				return version;
			}
			if (!TextUtils.isEmpty(commit)) {
				return commit;
			}
			return "unknown";
		}
	}

	public static final class SourceInfo {
		final String kind;
		final String displayName;
		final long size;
		final String sha256;
		final JSONObject extras;

		public SourceInfo(String kind, String displayName, long size, String sha256) {
			this(kind, displayName, size, sha256, null);
		}

		public SourceInfo(String kind, String displayName, long size, String sha256, JSONObject extras) {
			this.kind = kind == null ? "" : kind;
			this.displayName = displayName == null ? "" : displayName;
			this.size = size;
			this.sha256 = sha256 == null ? "" : sha256;
			this.extras = extras;
		}
	}

	private static final class Validation {
		final JSONObject releaseInfo;
		final long pckSize;
		final long dllSize;
		final int fileCount;
		final long totalBytes;
		final String dllSha256;
		final String pckSha256;

		Validation(JSONObject releaseInfo, long pckSize, long dllSize, int fileCount, long totalBytes, String dllSha256, String pckSha256) {
			this.releaseInfo = releaseInfo;
			this.pckSize = pckSize;
			this.dllSize = dllSize;
			this.fileCount = fileCount;
			this.totalBytes = totalBytes;
			this.dllSha256 = dllSha256;
			this.pckSha256 = pckSha256;
		}
	}

	private static final class Counter {
		int files;
		long bytes;
	}
}
