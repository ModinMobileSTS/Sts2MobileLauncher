package com.godot.game;

import android.content.Context;
import android.util.Base64;

import com.godot.game.steam.auth.SteamAuthStore;
import com.godot.game.steam.core.SteamSettings;
import com.godot.game.webdav.WebDavSettings;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** One provider operation, pinned to the selected saves and destination, not to a live Activity. */
public final class CloudSaveSession {
	public enum Provider {
		STEAM("Steam Cloud"), WEBDAV("WebDAV");
		final String label;
		Provider(String label) { this.label = label; }
	}

	public final Context context;
	public final Provider provider;
	public final String profileId;
	public final File accountRoot;
	public final WebDavSettings.Config webDav;
	public final SteamAuthStore.AuthSnapshot steam;
	public final String binding;
	final String queueKey;
	final boolean configured;
	final boolean autoUpload;
	boolean writeStarted;
	boolean interactive;
	String uploadRevision;
	String expectedUpload;
	Review approval;
	Review conflict;

	public CloudSaveSession(Context context, Provider provider) {
		this.context = context.getApplicationContext();
		this.provider = provider;
		LaunchProfileManager profiles = new LaunchProfileManager(this.context);
		accountRoot = profiles.getSelectedAccountRootDir();
		String selected = profiles.getSelectedProfileId();
		profileId = selected.isEmpty() ? "global" : selected;
		boolean settings;
		String destination;
		if (provider == Provider.STEAM) {
			steam = SteamAuthStore.readSnapshot(this.context);
			webDav = null;
			configured = steam.canVerify() && !steam.needsLogin();
			autoUpload = SteamSettings.shouldPushAfterCleanExit(this.context);
			settings = SteamSettings.shouldSyncSettingsSave(this.context);
			destination = steam.accountName.toLowerCase(Locale.ROOT);
		} else {
			steam = null;
			webDav = WebDavSettings.readConfig(this.context);
			configured = webDav.isConfigured();
			autoUpload = WebDavSettings.CLOUD_MODE_FULL_AUTO.equals(webDav.cloudMode);
			settings = webDav.syncSettingsSave;
			destination = webDav.baseUrl + '\0' + webDav.username + '\0' + webDav.remoteSlot;
		}
		binding = digest(provider.name() + '\0' + profileId + '\0' + accountRoot + '\0' + destination);
		queueKey = binding + (settings ? ":settings" : ":saves");
	}

	public JSONObject scoped(JSONObject json) {
		// A pre-binding baseline cannot prove which Steam account or DAV server agreed to it.
		return json != null && binding.equals(json.optString("binding")) ? json : null;
	}

	public void requireCurrent() throws IOException {
		CloudSaveSession current = new CloudSaveSession(context, provider);
		if (!configured || !current.configured || !queueKey.equals(current.queueKey)
			|| (steam != null && !steam.sameLogin(current.steam))
			|| (expectedUpload != null && !current.autoUpload)) throw changed();
	}

	public void beginWrite() throws IOException {
		requireCurrent();
		writeStarted = true;
	}

	private static SavePreviewFile readSave(String path, File file) throws IOException {
		SavePreviewFile save = new SavePreviewFile(path.toLowerCase(Locale.ROOT), file.lastModified());
		try (FileInputStream input = new FileInputStream(file)) {
			save.read(input);
		}
		return save;
	}

	public void checkSave(String path, File file) throws IOException {
		validatedSave(path, file);
	}

	private SavePreviewFile validatedSave(String path, File file) throws IOException {
		if (!SavePreview.accepts(path) || path.endsWith(".run") || file.length() > SavePreview.MAX_BYTES) return null;
		SavePreviewFile save = readSave(path, file);
		if (save.issue == R.string.save_preview_damaged) throw new IOException(context.getString(R.string.cloud_damage_blocked, path));
		return save;
	}

	/** Validate every staged save, including forced pulls. Absence alone never proves completion. */
	public boolean shouldInstall(Entry entry, File staged, List<? extends Entry> local, Map<String, JSONObject> agreed,
			boolean force) throws IOException {
		SavePreviewFile run = validatedSave(entry.localRelativePath, staged);
		if (force || agreed.isEmpty()) return true;
		String key = entry.localRelativePath.toLowerCase(Locale.ROOT);
		String main = key.endsWith(".backup") ? key.substring(0, key.length() - ".backup".length()) : key;
		if (!main.endsWith("/current_run.save") && !main.endsWith("/current_run_mp.save")) return true;
		JSONObject base = agreed.get(key);
		if (base == null || !entry.sha1.equalsIgnoreCase(base.optString("remote_sha1"))
			|| staged.length() != base.optLong("size", -1) || staged.length() > SavePreview.MAX_BYTES) return true;

		// RunSaveManager also resumes a lone .backup. Its bytes must independently match the
		// baseline and the history in this exact local namespace and slot, never incoming history.
		if (run == null) run = readSave(main, staged);
		if (run.issue != 0 || run.startTime <= 0 || run.seed == null) return true;
		String history = main.substring(0, main.lastIndexOf('/') + 1) + "history/" + run.startTime + ".run";
		String backup = main + ".backup";
		File record = null;
		for (Entry copy : local) {
			if (main.equalsIgnoreCase(copy.localRelativePath) || backup.equalsIgnoreCase(copy.localRelativePath)) return true;
			if (history.equalsIgnoreCase(copy.localRelativePath)) record = new File(accountRoot, copy.localRelativePath);
		}
		if (record == null || record.length() > SavePreview.MAX_BYTES || !record.equals(record.getCanonicalFile())) return true;
		SavePreviewFile result = readSave(history, record);
		return result.issue != 0 || !result.hasOutcome || result.startTime != run.startTime || !run.seed.equals(result.seed);
	}

	public String pullSummary(String summary, int skipped) {
		return skipped == 0 ? summary : context.getString(R.string.cloud_finished_run_skipped, skipped) + "\n" + summary;
	}

	public boolean needsRecheck() { return expectedUpload != null || approval != null; }

	public void checkRetryTarget(JSONObject agreed, Entry remote) throws IOException {
		if (expectedUpload != null && agreed != null && remote == null) throw changed();
	}

	public void rememberUpload(List<? extends Entry> local) throws IOException {
		String revision = revision(local);
		if ((uploadRevision != null && !uploadRevision.equals(revision)) || (expectedUpload != null && !expectedUpload.equals(revision))) throw changed();
		uploadRevision = revision;
	}

	public void checkApproval(List<? extends Entry> local, List<? extends Entry> remote) throws IOException {
		if (approval != null && (!queueKey.equals(approval.key) || !approval.localRevision.equals(revision(local))
			|| !approval.remoteRevision.equals(revision(remote)))) throw changed();
	}

	Changed changed() { return new Changed(context.getString(R.string.cloud_changed)); }

	static final class Changed extends IOException {
		Changed(String message) { super(message); }
	}

	public static class Entry {
		public final String localRelativePath;
		public final String sha1;
		public final long size;
		public final long timestampMs;

		protected Entry(String path, long size, long timestampMs, String sha1) {
			this.localRelativePath = path;
			this.size = size;
			this.timestampMs = timestampMs;
			this.sha1 = sha1 == null ? "" : sha1;
		}
	}

	public interface Download<T> { void to(T entry, File target) throws Exception; }

	/** Only read the current saves and most recent history per slot. Never advance a baseline. */
	public <T extends Entry> Review review(List<? extends Entry> local, List<T> remote, Download<T> download, boolean resolving) throws Exception {
		if (resolving && !interactive) return null;
		Review result = new Review(queueKey, local, remote);
		try {
			result.local = SavePreview.local(accountRoot);
			Map<String, Entry> localIndex = new HashMap<>();
			for (Entry entry : local) localIndex.put(entry.localRelativePath.toLowerCase(Locale.ROOT), entry);
			Map<String, String> matching = new HashMap<>();
			Map<String, T> candidates = new HashMap<>();
			for (T entry : remote) {
				Entry copy = localIndex.remove(entry.localRelativePath.toLowerCase(Locale.ROOT));
				if (copy == null) result.remoteOnly++;
				else if (entry.sha1.isEmpty()) result.unverified++;
				else if (!same(copy, entry)) result.different++;
				else if (SavePreview.accepts(entry.localRelativePath)) matching.put(entry.localRelativePath, copy.localRelativePath);
				if (SavePreview.accepts(entry.localRelativePath)) candidates.put(entry.localRelativePath, entry);
			}
			result.localOnly = localIndex.size();
			SavePreview preview = new SavePreview();
			Set<String> selected = SavePreview.select(candidates.keySet());
			for (String path : selected) {
				T entry = candidates.get(path);
				if (entry.size > SavePreview.MAX_BYTES || (entry.size < 0 && provider == Provider.STEAM)) {
					preview.add(path, entry.timestampMs, null);
					continue;
				}
				String copy = matching.get(path);
				if (copy != null) {
					try (FileInputStream input = new FileInputStream(new File(accountRoot, copy))) {
						preview.add(path, entry.timestampMs, input);
					}
					continue;
				}
				File temp = File.createTempFile("cloud-preview-", ".part", context.getCacheDir());
				try {
					download.to(entry, temp);
					try (FileInputStream input = new FileInputStream(temp)) {
						preview.add(path, entry.timestampMs, input);
					}
				} finally {
					temp.delete();
				}
			}
			result.remote = preview;
		} catch (Exception failure) {
			if (!resolving) throw failure;
			// The file conflict is still actionable if a preview transfer failed.
			result.previewFailure = failure;
		}
		if (resolving) conflict = result;
		return result;
	}

	public static boolean same(Entry local, Entry remote) {
		return local != null && remote != null && !local.sha1.isEmpty() && local.sha1.equalsIgnoreCase(remote.sha1)
			&& (remote.size < 0 || local.size == remote.size);
	}

	public static final class Review {
		final String key;
		final String localRevision;
		final String remoteRevision;
		final int count;
		SavePreview local;
		SavePreview remote;
		Exception previewFailure;
		int localOnly, remoteOnly, different, unverified;

		Review(String key, List<? extends Entry> local, List<? extends Entry> remote) {
			this.key = key;
			this.localRevision = revision(local);
			this.remoteRevision = revision(remote);
			this.count = remote.size();
		}
	}

	// Both managers enumerate in case-insensitive path order. Include missing-hash timestamps, not just size.
	private static String revision(List<? extends Entry> entries) {
		MessageDigest digest = sha256();
		for (Entry entry : entries) {
			String record = entry.localRelativePath + '\0' + entry.size + '\0' + entry.sha1 + '\0' + entry.timestampMs + '\0';
			digest.update(record.getBytes(StandardCharsets.UTF_8));
		}
		return encode(digest.digest());
	}

	private static String digest(String text) { return encode(sha256().digest(text.getBytes(StandardCharsets.UTF_8))); }
	private static String encode(byte[] value) { return Base64.encodeToString(value, Base64.NO_WRAP | Base64.URL_SAFE); }
	private static MessageDigest sha256() {
		try { return MessageDigest.getInstance("SHA-256"); }
		catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
	}
}
