package com.godot.game;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.OsConstants;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class LocalSaveSnapshotManager {
	private static final String PREFS_NAME = "sts2_local_save_snapshots";
	private static final String KEY_RETENTION_LIMIT = "retention_limit";
	private static final int DEFAULT_RETENTION_LIMIT = 5;
	private static final String METADATA_ENTRY = "sts2_local_save_snapshot.json";
	private static final int MAX_METADATA_BYTES = 8 * 1024 * 1024;
	// Settings, the in-game overlay and automatic snapshots use different manager instances.
	private static final Object STORE_LOCK = new Object();

	private final Context context;
	private final LaunchProfileManager launchProfiles;

	public LocalSaveSnapshotManager(Context context) {
		this.context = context.getApplicationContext();
		this.launchProfiles = new LaunchProfileManager(this.context);
	}

	private record Scope(String profileId, File accountRoot, File snapshotRoot) {}

	private Scope scope() throws IOException {
		LaunchProfileManager.LaunchProfile profile = launchProfiles.getSelectedProfile();
		String id = profile == null ? "global" : profile.id;
		File account = launchProfiles.getSelectedAccountRootDir();
		File root = new File(context.getFilesDir(), "save-snapshots/profiles/" + sanitize(id, "global"));
		checkDirectory(account);
		checkDirectory(root);
		FileBrowserSupport.ensureDirectory(root);
		return new Scope(id, account, root);
	}

	private void checkDirectory(File directory) throws IOException {
		if (directory == null) throw new IOException("Path outside app storage");
		if (context.getFilesDir().equals(directory)) return;
		checkDirectory(directory.getParentFile());
		int mode = ModInstallStore.modeNoFollow(directory);
		if ((mode != 0 && !OsConstants.S_ISDIR(mode)) || ".".equals(directory.getName()) || "..".equals(directory.getName())) {
			throw new IOException("Unsafe save directory: " + directory);
		}
	}

	private void requireCurrent(Scope expected) throws IOException {
		if (!scope().equals(expected)) throw new IOException(context.getString(R.string.save_timeline_changed));
	}

	public Status getStatus() {
		synchronized (STORE_LOCK) {
			try {
				Scope scope = scope();
				return new Status(scope, getRetentionLimit(), scan(scope, true));
			} catch (IOException error) {
				throw new UncheckedIOException(error);
			}
		}
	}

	public Snapshot createAutomaticSnapshot(String reason) throws Exception {
		return createSnapshot(reason, false);
	}

	public Snapshot createManualSnapshot() throws Exception {
		return createSnapshot("manual", true);
	}

	private Snapshot createSnapshot(String reason, boolean requireFiles) throws Exception {
		synchronized (STORE_LOCK) {
			Scope scope = scope();
			Snapshot created = createSnapshot(scope, reason);
			if (created != null) pruneSnapshots(scope, created.id);
			else if (requireFiles) throw new IOException(context.getString(R.string.local_save_snapshot_no_saves));
			return created;
		}
	}

	private Snapshot createSnapshot(Scope scope, String reason) throws Exception {
		File account = scope.accountRoot;
		FileBrowserSupport.ensureDirectory(account);
		List<String> paths = new ArrayList<>();
		collectRelativePaths(account, "", paths);
		if (paths.isEmpty()) return null;
		String normalizedReason = sanitize(reason, "snapshot");
		long createdAtMs = System.currentTimeMillis();
		String timestamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(new Date(createdAtMs));
		File snapshotFile = FileBrowserSupport.buildUniqueChild(scope.snapshotRoot, timestamp + "-" + normalizedReason + ".zip");
		File temporary = File.createTempFile(".snapshot-", ".part", scope.snapshotRoot);
		try {
			try (ZipOutputStream output = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(temporary)))) {
				writeMetadata(output, createdAtMs, normalizedReason, scope, paths);
				byte[] buffer = new byte[8192];
				for (String path : paths) {
					File file = new File(account, path);
					ZipEntry entry = new ZipEntry(path);
					entry.setTime(file.lastModified());
					output.putNextEntry(entry);
					try (InputStream input = new FileInputStream(file)) {
						int read;
						while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
					}
					output.closeEntry();
				}
			}
			JSONObject metadata = readSnapshotMetadata(temporary);
			requireCurrent(scope);
			if (!temporary.renameTo(snapshotFile)) throw new IOException("Unable to publish local save snapshot: " + snapshotFile);
			return new Snapshot(scope, snapshotFile, metadata, null);
		} finally {
			temporary.delete();
		}
	}

	private static void collectRelativePaths(File directory, String prefix, List<String> paths) throws IOException {
		File[] children = directory.listFiles();
		if (children == null) throw new IOException("Cannot read save directory: " + directory);
		for (File child : children) {
			int mode = ModInstallStore.modeNoFollow(child);
			String path = prefix + child.getName();
			if (OsConstants.S_ISDIR(mode)) collectRelativePaths(child, path + "/", paths);
			else if (OsConstants.S_ISREG(mode)) paths.add(path);
			else throw new IOException("Unsafe save path: " + child);
		}
	}

	private void writeMetadata(ZipOutputStream output, long createdAtMs, String reason, Scope scope, List<String> paths) throws Exception {
		JSONObject root = new JSONObject();
		root.put("schema", 1);
		root.put("type", "sts2_local_save_snapshot");
		root.put("created_at_ms", createdAtMs);
		root.put("reason", reason);
		root.put("profile_id", scope.profileId);
		root.put("account_root", scope.accountRoot.getAbsolutePath());
		root.put("retention_limit", getRetentionLimit());
		root.put("file_count", paths.size());
		root.put("paths", new JSONArray(paths));
		LaunchProfileManager.GamePayload payload = launchProfiles.getSelectedPayload();
		if (payload != null) root.put("game_version", payload.version);
		try {
			root.put("enabled_mods", enabledMods(scope.accountRoot));
		} catch (IOException | JSONException | UncheckedIOException error) {
			// A broken settings.save must not prevent backing up the account before recovery.
			Log.w("SaveSnapshot", "Unable to record the MOD environment", error);
		}
		output.putNextEntry(new ZipEntry(METADATA_ENTRY));
		output.write(root.toString().getBytes(StandardCharsets.UTF_8));
		output.closeEntry();
	}

	private JSONArray enabledMods(File account) throws IOException, JSONException {
		JSONArray mods = new JSONArray();
		// loadSettingsJson() can write defaults and migrations. Snapshotting is read-only.
		File file = new File(account, "settings.save");
		if (!file.exists()) return mods;
		if (file.length() > SavePreview.MAX_BYTES) throw new IOException("Settings file too large");
		JSONObject settings = new JSONObject(FileBrowserSupport.readTextFile(file));
		ExtraSettingsRepository repository = new ExtraSettingsRepository(context);
		if (repository.isModLoadingEnabled(settings)) {
			for (ExtraSettingsRepository.ModEntry mod : repository.listInstalledModManifests()) {
				if (!repository.isModDisabled(settings, mod)) {
					mods.put(new JSONObject().put("id", mod.modId).put("version", mod.version));
				}
			}
		}
		return mods;
	}

	public List<Snapshot> listSnapshots() {
		synchronized (STORE_LOCK) {
			try {
				return scan(scope(), false);
			} catch (IOException error) {
				throw new UncheckedIOException(error);
			}
		}
	}

	private List<Snapshot> scan(Scope scope, boolean includeUnreadable) throws IOException {
		List<Snapshot> snapshots = new ArrayList<>();
		File[] files = scope.snapshotRoot.listFiles();
		if (files == null) throw new IOException("Cannot read snapshots: " + scope.snapshotRoot);
		for (File file : files) {
			if (!file.getName().toLowerCase(Locale.ROOT).endsWith(".zip")) continue;
			if (!OsConstants.S_ISREG(ModInstallStore.modeNoFollow(file))) continue;
			try {
				snapshots.add(new Snapshot(scope, file, readSnapshotMetadata(file), null));
			} catch (IOException | JSONException | IllegalArgumentException error) {
				// Never prune a malformed archive, but keep it visible for diagnosis.
				if (includeUnreadable) snapshots.add(new Snapshot(scope, file, new JSONObject(), error.toString()));
			}
		}
		snapshots.sort((a, b) -> Long.compare(b.createdAtMs, a.createdAtMs));
		return snapshots;
	}

	public int getRetentionLimit() {
		int value = prefs().getInt(KEY_RETENTION_LIMIT, DEFAULT_RETENTION_LIMIT);
		return Math.max(1, Math.min(50, value));
	}

	public void setRetentionLimit(int limit) {
		synchronized (STORE_LOCK) {
			prefs().edit().putInt(KEY_RETENTION_LIMIT, Math.max(1, Math.min(50, limit))).apply();
			try {
				pruneSnapshots(scope(), null);
			} catch (IOException error) {
				throw new UncheckedIOException(error);
			}
		}
	}

	private void pruneSnapshots(Scope scope, String createdId) throws IOException {
		// Always reserve a slot for the new recovery point, even after a wall clock correction.
		int remaining = getRetentionLimit() - (createdId == null ? 0 : 1);
		for (Snapshot snapshot : scan(scope, false)) {
			if (snapshot.locked || snapshot.favorite || snapshot.id.equals(createdId)) continue;
			if (remaining-- <= 0 && !new File(scope.snapshotRoot, snapshot.id).delete()) {
				Log.w("SaveSnapshot", "Unable to prune " + snapshot.id);
			}
		}
	}

	void setFavorite(Snapshot snapshot, boolean favorite) throws IOException {
		if (!"manual".equals(snapshot.reason)) throw new IllegalArgumentException("Only manual snapshots can be favorites");
		setProtection(snapshot, ".favorite", favorite);
	}

	void setLocked(Snapshot snapshot, boolean locked) throws IOException {
		setProtection(snapshot, ".locked", locked);
	}

	// Separate marker files allow either flag to change without rewriting the only good archive.
	private void setProtection(Snapshot snapshot, String suffix, boolean protect) throws IOException {
		synchronized (STORE_LOCK) {
			requireCurrent(snapshot.scope);
			File archive = resolveSnapshotFile(snapshot.scope, snapshot.id);
			File marker = new File(archive.getParentFile(), snapshot.id + suffix);
			int mode = ModInstallStore.modeNoFollow(marker);
			if (mode != 0 && !OsConstants.S_ISREG(mode)) throw new IOException("Invalid marker: " + marker);
			if ((mode != 0) == protect) return;
			if (!(protect ? marker.createNewFile() : marker.delete())) throw new IOException("Unable to change snapshot protection: " + snapshot.id);
		}
	}

	record Preview(Snapshot snapshot, SavePreview local, SavePreview archived, byte[] digest) {}

	Preview preview(Snapshot selected) throws Exception {
		synchronized (STORE_LOCK) {
			requireCurrent(selected.scope);
			File archive = resolveSnapshotFile(selected.scope, selected.id);
			SavePreview archived = new SavePreview();
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			Snapshot snapshot = readContents(selected.scope, archive, null, archived, digest);
			SavePreview local = SavePreview.local(selected.scope.accountRoot);
			return new Preview(snapshot, local, archived, digest.digest());
		}
	}

	Snapshot restorePreview(Preview preview) throws Exception {
		if (preview.archived.hasDamage()) throw new IOException(context.getString(R.string.save_timeline_damaged));
		synchronized (STORE_LOCK) {
			requireCurrent(preview.snapshot.scope);
			return restoreSnapshot(preview.snapshot.scope, preview.snapshot.id, preview.digest);
		}
	}

	public Snapshot restoreSnapshot(String snapshotId) throws Exception {
		synchronized (STORE_LOCK) {
			return restoreSnapshot(scope(), snapshotId, null);
		}
	}

	private Snapshot restoreSnapshot(Scope scope, String snapshotId, byte[] expectedDigest) throws Exception {
		File snapshotFile = resolveSnapshotFile(scope, snapshotId);
		// Staging and rollback must not be discovered as accounts.
		String suffix = Long.toString(System.nanoTime());
		File stagingRoot = new File(scope.snapshotRoot, ".snapshot-staging-" + suffix);
		File rollbackRoot = new File(scope.snapshotRoot, ".snapshot-rollback-" + suffix);
		if (!stagingRoot.mkdir()) throw new IOException("Unable to stage snapshot: " + snapshotId);
		try {
			// Revalidate every byte before touching the current saves or pruning old recovery points.
			SavePreview archived = expectedDigest == null ? new SavePreview() : null;
			MessageDigest digest = expectedDigest == null ? null : MessageDigest.getInstance("SHA-256");
			Snapshot snapshot = readContents(scope, snapshotFile, stagingRoot, archived, digest);
			if (archived != null && archived.hasDamage()) throw new IOException(context.getString(R.string.save_timeline_damaged));
			if (digest != null && !MessageDigest.isEqual(expectedDigest, digest.digest())) {
				throw new IOException(context.getString(R.string.save_timeline_changed));
			}
			requireCurrent(scope);
			Snapshot safety = createSnapshot(scope, "before-restore");
			requireCurrent(scope);
			installRestoredSaves(stagingRoot, scope.accountRoot, rollbackRoot);
			pruneSnapshots(scope, safety == null ? null : safety.id);
			return snapshot;
		} finally {
			ExtraSettingsRepository.deleteTreeNoFollow(stagingRoot);
		}
	}

	static void installRestoredSaves(File stagingRoot, File accountRoot, File rollbackRoot) throws IOException {
		boolean hadAccount = accountRoot.exists();
		if (hadAccount && !accountRoot.renameTo(rollbackRoot)) {
			throw new IOException("Unable to preserve current saves: " + accountRoot);
		}
		if (!stagingRoot.renameTo(accountRoot)) {
			IOException failure = new IOException("Unable to install restored saves: " + accountRoot);
			if (hadAccount && !rollbackRoot.renameTo(accountRoot)) {
				failure.addSuppressed(new IOException("Original saves retained at: " + rollbackRoot));
			}
			throw failure;
		}
		ExtraSettingsRepository.deleteTreeNoFollow(rollbackRoot);
	}

	private static File resolveSnapshotFile(Scope scope, String id) throws IOException {
		if (id == null || !id.toLowerCase(Locale.ROOT).endsWith(".zip") || id.contains("/") || id.contains("\\")) {
			throw new IOException("Invalid local save snapshot id: " + id);
		}
		File file = new File(scope.snapshotRoot, id);
		if (!OsConstants.S_ISREG(ModInstallStore.modeNoFollow(file))) throw new IOException("Missing or unsafe snapshot: " + id);
		return file;
	}

	private static JSONObject readSnapshotMetadata(File file) throws IOException, JSONException {
		try (ZipFile zip = new ZipFile(file)) {
			return validateSnapshot(zip);
		}
	}

	private static JSONObject validateSnapshot(ZipFile zip) throws IOException, JSONException {
		ZipEntry metadataEntry = zip.getEntry(METADATA_ENTRY);
		if (metadataEntry == null || metadataEntry.isDirectory() || metadataEntry.getSize() > MAX_METADATA_BYTES) {
			throw new IOException("Snapshot metadata is missing or too large.");
		}
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		copySnapshotEntry(zip, metadataEntry, buffer, null, null, new byte[8192]);
		JSONObject metadata = new JSONObject(buffer.toString("UTF-8"));
		JSONArray paths = metadata.optJSONArray("paths");
		if (metadata.optInt("schema", -1) != 1 || !"sts2_local_save_snapshot".equals(metadata.optString("type"))
			|| paths == null || paths.length() == 0 || metadata.optInt("file_count", -1) != paths.length()) {
			throw new IOException("Invalid snapshot metadata or file count.");
		}
		Set<String> expected = new HashSet<>();
		for (int i = 0; i < paths.length(); i++) {
			String name = paths.getString(i);
			validateSnapshotPath(name);
			if (METADATA_ENTRY.equals(name) || !expected.add(name)) throw new IOException("Duplicate snapshot path: " + name);
		}
		Set<String> seen = new HashSet<>();
		Enumeration<? extends ZipEntry> entries = zip.entries();
		while (entries.hasMoreElements()) {
			ZipEntry entry = entries.nextElement();
			String name = entry.getName();
			validateSnapshotPath(entry.isDirectory() ? name.substring(0, name.length() - 1) : name);
			if (!seen.add(name)) throw new IOException("Duplicate snapshot entry: " + name);
			if (!entry.isDirectory() && !METADATA_ENTRY.equals(name)) {
				if (entry.getSize() < 0 || entry.getCrc() < 0 || !expected.remove(name)) {
					throw new IOException("Unexpected snapshot entry: " + name);
				}
			}
		}
		if (!expected.isEmpty()) throw new IOException("Snapshot is missing save files: " + expected);
		return metadata;
	}

	private static void validateSnapshotPath(String name) throws IOException {
		if (name.isEmpty() || name.startsWith("/") || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
			throw new IOException("Invalid snapshot path: " + name);
		}
		for (String part : name.split("/", -1)) {
			if (part.isEmpty() || ".".equals(part) || "..".equals(part)) throw new IOException("Invalid snapshot path: " + name);
		}
	}

	private static Snapshot readContents(Scope scope, File file, File targetDir, SavePreview preview, MessageDigest digest) throws Exception {
		try (ZipFile zip = new ZipFile(file)) {
			JSONObject metadata = validateSnapshot(zip);
			JSONArray paths = metadata.getJSONArray("paths");
			if (digest != null) digest.update(metadata.toString().getBytes(StandardCharsets.UTF_8));
			Set<String> selected = java.util.Collections.emptySet();
			if (preview != null) {
				List<String> candidates = new ArrayList<>(paths.length());
				for (int i = 0; i < paths.length(); i++) candidates.add(paths.getString(i));
				selected = SavePreview.select(candidates);
			}
			byte[] buffer = new byte[8192];
			String rootPath = targetDir == null ? null : targetDir.getCanonicalPath() + File.separator;
			for (int i = 0; i < paths.length(); i++) {
				String name = paths.getString(i);
				ZipEntry entry = zip.getEntry(name);
				File target = null;
				if (targetDir != null) {
					target = new File(targetDir, name);
					if (!target.getCanonicalPath().startsWith(rootPath)) throw new IOException("Unsafe save path: " + name);
					FileBrowserSupport.ensureDirectory(target.getParentFile());
				}
				if (digest != null) digest.update((entry.getTime() + ":" + entry.getSize() + ":").getBytes(StandardCharsets.UTF_8));
				try (OutputStream out = target == null ? null : new BufferedOutputStream(new FileOutputStream(target))) {
					copySnapshotEntry(zip, entry, out, digest, selected.contains(name) ? preview : null, buffer);
				}
				if (target != null && entry.getTime() > 0) target.setLastModified(entry.getTime());
			}
			return new Snapshot(scope, file, metadata, null);
		}
	}

	private static void copySnapshotEntry(ZipFile zip, ZipEntry entry, OutputStream output, MessageDigest digest,
		SavePreview preview, byte[] buffer) throws IOException {
		CRC32 crc = new CRC32();
		try (InputStream source = zip.getInputStream(entry)) {
			// The parser may consume only a prefix. Check, hash and optionally stage the whole
			// entry in the same pass, including all data the parser does not understand.
			InputStream input = new InputStream() {
				private long size;

				@Override public int read() throws IOException {
					return read(buffer, 0, 1) == -1 ? -1 : buffer[0] & 0xff;
				}

				@Override public int read(byte[] bytes, int offset, int length) throws IOException {
					int count = source.read(bytes, offset, length);
					if (count >= 0) size += count;
					if (size > entry.getSize() || (count < 0 && size != entry.getSize())) {
						throw new IOException("Invalid snapshot entry size: " + entry.getName());
					}
					if (count > 0) {
						crc.update(bytes, offset, count);
						if (output != null) output.write(bytes, offset, count);
						if (digest != null) digest.update(bytes, offset, count);
					}
					return count;
				}
			};
			if (preview != null) preview.add(entry.getName(), entry.getTime(), entry.getSize() <= SavePreview.MAX_BYTES ? input : null);
			while (input.read(buffer) != -1) { /* Drain unparsed data through the same checks. */ }
		}
		if (crc.getValue() != entry.getCrc()) {
			throw new IOException("Snapshot checksum mismatch: " + entry.getName());
		}
	}

	private SharedPreferences prefs() {
		return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
	}

	private static String sanitize(String value, String fallback) {
		String sanitized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-");
		while (sanitized.startsWith("-") || sanitized.startsWith(".")) sanitized = sanitized.substring(1);
		while (sanitized.endsWith("-") || sanitized.endsWith(".")) sanitized = sanitized.substring(0, sanitized.length() - 1);
		return sanitized.isEmpty() ? fallback : sanitized;
	}

	private static String inferReason(String id) {
		String value = id.substring(0, id.length() - 4);
		int index = value.indexOf('-');
		return index < 0 || index + 1 >= value.length() ? "snapshot" : value.substring(index + 1);
	}

	public static final class Status {
		public final String profileId;
		public final File accountRoot;
		public final File snapshotRoot;
		public final int retentionLimit;
		public final List<Snapshot> snapshots;

		Status(Scope scope, int retentionLimit, List<Snapshot> snapshots) {
			this.profileId = scope.profileId;
			this.accountRoot = scope.accountRoot;
			this.snapshotRoot = scope.snapshotRoot;
			this.retentionLimit = retentionLimit;
			this.snapshots = snapshots;
		}
	}

	record EnabledMod(String id, String version) {}

	public static final class Snapshot {
		private final Scope scope;
		public final String id;
		public final String reason;
		public final long createdAtMs;
		public final long sizeBytes;
		public final int fileCount;
		public final String profileId;
		public final String accountRoot;
		final String gameVersion;
		final List<EnabledMod> enabledMods;
		final boolean favorite;
		final boolean locked;
		final String error;

		Snapshot(Scope scope, File file, JSONObject metadata, String error) throws IOException {
			this.scope = scope;
			id = file.getName();
			reason = metadata.optString("reason", inferReason(id));
			createdAtMs = metadata.optLong("created_at_ms", file.lastModified());
			sizeBytes = file.length();
			fileCount = metadata.optInt("file_count", -1);
			profileId = metadata.optString("profile_id", scope.profileId);
			accountRoot = metadata.optString("account_root", scope.accountRoot.getAbsolutePath());
			gameVersion = metadata.optString("game_version", "");
			JSONArray mods = metadata.optJSONArray("enabled_mods");
			enabledMods = mods == null ? null : new ArrayList<>(mods.length());
			if (mods != null) {
				for (int i = 0; i < mods.length(); i++) {
					JSONObject mod = mods.optJSONObject(i);
					if (mod != null) enabledMods.add(new EnabledMod(mod.optString("id"), mod.optString("version")));
				}
			}
			favorite = ModInstallStore.modeNoFollow(new File(scope.snapshotRoot, id + ".favorite")) != 0;
			locked = ModInstallStore.modeNoFollow(new File(scope.snapshotRoot, id + ".locked")) != 0;
			this.error = error;
		}
	}
}
