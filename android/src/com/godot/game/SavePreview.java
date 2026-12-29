package com.godot.game;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.view.ViewCompat;

import com.google.android.material.card.MaterialCardView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only summary of a single account root. Populate off the UI thread. */
public final class SavePreview {
	public static final long MAX_BYTES = 8L * 1024 * 1024;
	private static final String[] NAMESPACES = {"", "modded/"};
	private static final String[] SLOT_FILES = {"progress.save", "current_run.save", "current_run_mp.save", "history/", "prefs.save"};
	private static final Pattern FILE = Pattern.compile("settings\\.save|(?:modded/)?(?:profile\\.save|profile[1-3]/saves/"
		+ "(?:progress\\.save|prefs\\.save|current_run(?:_mp)?\\.save|history/[0-9]{1,18}\\.run))", Pattern.CASE_INSENSITIVE);
	private static final Pattern DIRECTORY = Pattern.compile("modded|(?:modded/)?profile[1-3](?:/saves(?:/history)?)?", Pattern.CASE_INSENSITIVE);
	private final Map<String, SavePreviewFile> files = new LinkedHashMap<>();

	public SavePreview() {}

	public static boolean accepts(String relativePath) {
		return relativePath != null && FILE.matcher(relativePath).matches();
	}

	/** Return original account-relative names; download at most one history record per slot. */
	public static Set<String> select(Iterable<String> paths) {
		Map<String, String> selected = new LinkedHashMap<>();
		for (String path : paths) choose(selected, path);
		return new LinkedHashSet<>(selected.values());
	}

	private static void choose(Map<String, String> selected, String path) {
		if (!accepts(path)) return;
		String key = key(path);
		String previous = selected.get(key);
		if (previous == null || newer(key, path, previous)) selected.put(key, path);
	}

	private static String key(String path) {
		String lower = path.toLowerCase(Locale.ROOT);
		return lower.endsWith(".run") ? lower.substring(0, lower.lastIndexOf('/') + 1) : lower;
	}

	// RunHistorySaveManager uses <start_time>.run; sync/restore can rewrite file mtimes.
	private static boolean newer(String key, String path, String previous) {
		if (!key.endsWith("history/")) return path.equals(key);
		return Long.parseLong(path.substring(key.length(), path.length() - 4))
			> Long.parseLong(previous.substring(key.length(), previous.length() - 4));
	}

	public static SavePreview local(File accountRoot) throws Exception {
		SavePreview preview = new SavePreview();
		File root = accountRoot.getCanonicalFile();
		Map<String, String> selected = new LinkedHashMap<>();
		if (root.exists()) collect(root, "", selected);
		for (String path : selected.values()) {
			File file = new File(root, path);
			if (!file.equals(file.getCanonicalFile()) || !file.isFile()) continue;
			long modified = file.lastModified();
			if (file.length() > MAX_BYTES) {
				preview.add(path, modified, null);
				continue;
			}
			try (InputStream stream = new FileInputStream(file)) {
				preview.add(path, modified, stream);
			}
		}
		return preview;
	}

	private static void collect(File directory, String prefix, Map<String, String> selected) throws IOException {
		String[] names = directory.list();
		if (names == null) throw new IOException("Cannot list save directory: " + prefix);
		for (String name : names) {
			String path = prefix + name;
			if (DIRECTORY.matcher(path).matches()) {
				File child = new File(directory, name);
				if (child.equals(child.getCanonicalFile()) && child.isDirectory()) collect(child, path + "/", selected);
			} else choose(selected, path);
		}
	}

	/** Caller owns the stream. Null means the file exists but cannot be previewed. */
	public void add(String relativePath, long modifiedMillis, InputStream stream) throws IOException {
		if (!accepts(relativePath)) return;
		String key = key(relativePath);
		SavePreviewFile previous = files.get(key);
		if (previous != null && !previous.path.equals(relativePath) && !newer(key, relativePath, previous.path)) return;
		SavePreviewFile file = new SavePreviewFile(relativePath.toLowerCase(Locale.ROOT), modifiedMillis);
		file.read(stream);
		files.put(key, file);
	}

	public boolean hasDamage() {
		for (SavePreviewFile file : files.values()) {
			if (file.issue == R.string.save_preview_damaged) return true;
		}
		return false;
	}

	/** Only affected slots on the decision screen. The full comparison stays available on demand. */
	static View conflictSummary(Context context, List<String> paths, SavePreview local, SavePreview remote, String provider) {
		LinearLayout content = ExtraSettingsUi.vertical(context);
		DateFormat dates = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT,
			context.getResources().getConfiguration().getLocales().get(0));
		Map<String, List<String>> groups = new LinkedHashMap<>();
		for (String path : paths) {
			String lower = path.toLowerCase(Locale.ROOT);
			int slotEnd = lower.indexOf("/saves/");
			String slot = slotEnd < 0 ? lower : lower.substring(0, slotEnd);
			groups.computeIfAbsent(slot, ignored -> new ArrayList<>()).add(lower);
		}
		for (Map.Entry<String, List<String>> entry : groups.entrySet()) {
			String slot = entry.getKey();
			String title = context.getString(slot.startsWith("modded/") ? R.string.save_preview_modded : R.string.save_preview_standard);
			if (slot.equals("settings.save")) title = context.getString(R.string.save_preview_settings);
			else if (!slot.endsWith("profile.save")) title = context.getString(R.string.save_preview_slot, title, slot.charAt(slot.length() - 1) - '0');
			LinearLayout card = group(content, title);
			compactSource(card, context.getString(R.string.cloud_local), local, entry.getValue(), dates);
			compactSource(card, provider, remote, entry.getValue(), dates);
		}
		return content;
	}

	private static void compactSource(LinearLayout card, String label, SavePreview source, List<String> paths, DateFormat dates) {
		Context context = card.getContext();
		List<String> details = new ArrayList<>();
		String playtime = null;
		long modified = 0;
		if (source != null) {
			for (String path : paths) {
				SavePreviewFile file = source.files.get(key(path));
				if (file == null || !file.path.equals(path)) continue;
				modified = Math.max(modified, file.modified);
				if (file.issue != 0) continue;
				if (file.playtime >= 0) playtime = context.getString(R.string.save_preview_time, file.playtime / 3600, file.playtime / 60 % 60);
				if (file.wins >= 0 && (paths.size() == 1 || file.playtime < 0)) details.add(context.getString(R.string.save_preview_wins, file.wins));
				if (file.build != null) details.add(file.build);
				if (file.lastProfile > 0) details.add(context.getString(R.string.cloud_selected_slot, file.lastProfile));
				if (file.modsEnabled != null) details.add(context.getString(file.modsEnabled ? R.string.save_preview_mods_on : R.string.save_preview_mods_off));
				if (file.path.endsWith("current_run_mp.save")) details.add(context.getString(R.string.save_preview_multiplayer));
				if (file.path.endsWith("current_run.save") || file.path.endsWith("current_run_mp.save")) run(context, file, details, true);
			}
		}
		String heading = modified > 0 ? label + " · " + dates.format(new Date(modified)) : label;
		ExtraSettingsUi.addSmallSpacing(card, ExtraSettingsUi.text(context, heading, 14, ExtraSettingsUi.COLOR_PRIMARY, Typeface.BOLD));
		if (!details.isEmpty()) card.addView(ExtraSettingsUi.body(context, TextUtils.join(" · ", details)));
		if (playtime != null) card.addView(ExtraSettingsUi.body(context, playtime));
		else if (details.isEmpty() && modified == 0) card.addView(ExtraSettingsUi.body(context, R.string.save_preview_unavailable));
	}

	/** One vertical group per slot; the host dialog owns the only scroll view. */
	public static View comparison(Context context, String[] labels, SavePreview... sources) {
		if (labels.length != sources.length) throw new IllegalArgumentException("A label is required for each source");
		LinearLayout content = ExtraSettingsUi.vertical(context);
		content.addView(ExtraSettingsUi.body(context, R.string.save_preview_explanation));
		DateFormat dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT,
			context.getResources().getConfiguration().getLocales().get(0));
		for (String namespace : NAMESPACES) {
			String title = context.getString(namespace.isEmpty() ? R.string.save_preview_standard : R.string.save_preview_modded);
			SavePreviewFile[] profiles = new SavePreviewFile[sources.length];
			for (int i = 0; i < sources.length; i++) {
				if (sources[i] == null) continue;
				profiles[i] = sources[i].files.get(namespace + "profile.save");
			}
			List<String> empty = new ArrayList<>();
			for (int slot = 1; slot <= 3; slot++) {
				String base = namespace + "profile" + slot + "/saves/";
				boolean present = false;
				for (SavePreview source : sources) {
					if (source != null && source.hasSlot(base)) {
						present = true;
						break;
					}
				}
				if (!present) {
					empty.add(String.valueOf(slot));
					continue;
				}
				LinearLayout group = group(content, context.getString(R.string.save_preview_slot, title, slot));
				for (int i = 0; i < sources.length; i++) {
					SavePreviewFile profile = profiles[i];
					String label = profile != null && profile.issue == 0 && profile.lastProfile == slot
						? context.getString(R.string.save_preview_selected, labels[i]) : labels[i];
					if (sourceHeading(group, label, sources[i])) sources[i].showSlot(group, base, dates);
				}
			}
			if (!empty.isEmpty()) {
				ExtraSettingsUi.addSmallSpacing(content, ExtraSettingsUi.body(context,
					context.getString(R.string.save_preview_empty_slots, title, TextUtils.join(", ", empty))));
			}
			for (int i = 0; i < profiles.length; i++) {
				SavePreviewFile profile = profiles[i];
				if (profile == null || profile.issue == 0) continue;
				sourceHeading(content, labels[i], sources[i]);
				issue(content, profile);
			}
		}
		LinearLayout account = group(content, context.getString(R.string.save_preview_settings));
		account.addView(ExtraSettingsUi.body(context, R.string.save_preview_settings_note));
		for (int i = 0; i < sources.length; i++) {
			if (!sourceHeading(account, labels[i], sources[i])) continue;
			SavePreviewFile settings = sources[i].files.get("settings.save");
			if (settings == null) account.addView(ExtraSettingsUi.body(context, R.string.save_preview_unknown));
			else if (settings.issue != 0) issue(account, settings);
			else showSettings(account, settings, dates);
		}
		return content;
	}

	private boolean hasSlot(String base) {
		for (String file : SLOT_FILES) if (files.containsKey(base + file)) return true;
		return false;
	}

	private static LinearLayout group(LinearLayout parent, String title) {
		Context context = parent.getContext();
		MaterialCardView card = ExtraSettingsUi.card(context);
		LinearLayout group = ExtraSettingsUi.cardContent(context, card);
		TextView heading = ExtraSettingsUi.sectionTitle(context, title);
		ViewCompat.setAccessibilityHeading(heading, true);
		group.addView(heading);
		ExtraSettingsUi.addCardSpacing(parent, card);
		return group;
	}

	private static boolean sourceHeading(LinearLayout group, String label, SavePreview source) {
		Context context = group.getContext();
		ExtraSettingsUi.addCardSpacing(group, ExtraSettingsUi.text(context, label, 15, ExtraSettingsUi.COLOR_PRIMARY, Typeface.BOLD));
		if (source != null) return true;
		group.addView(ExtraSettingsUi.body(context, R.string.save_preview_unavailable));
		return false;
	}

	private static void issue(LinearLayout group, SavePreviewFile file) {
		Context context = group.getContext();
		int color = file.issue == R.string.save_preview_damaged ? ExtraSettingsUi.COLOR_ERROR : ExtraSettingsUi.COLOR_WARNING;
		group.addView(ExtraSettingsUi.text(context, context.getString(file.issue, file.path), 14, color, Typeface.NORMAL));
	}

	private void showSlot(LinearLayout group, String base, DateFormat dates) {
		Context context = group.getContext();
		boolean found = false;
		for (String name : SLOT_FILES) {
			SavePreviewFile file = files.get(base + name);
			if (file == null) continue;
			if (file.issue != 0) {
				issue(group, file);
			} else if (name.equals("prefs.save")) {
				if (found) continue;
				group.addView(ExtraSettingsUi.body(context, R.string.save_preview_prefs_only));
			} else if (name.equals("history/")) {
				String version = file.build == null ? context.getString(R.string.save_preview_unknown) : file.build;
				group.addView(ExtraSettingsUi.body(context, context.getString(R.string.save_preview_history, version)));
			} else {
				boolean progress = name.equals("progress.save");
				int title = progress ? R.string.save_preview_progress : name.equals("current_run_mp.save")
					? R.string.save_preview_multiplayer : R.string.save_preview_single;
				ExtraSettingsUi.addSmallSpacing(group, ExtraSettingsUi.label(context, title));
				List<String> details = new ArrayList<>();
				if (progress) progress(context, file, details);
				else run(context, file, details, false);
				group.addView(ExtraSettingsUi.body(context, details.isEmpty() ? context.getString(R.string.save_preview_unknown)
					: TextUtils.join(" · ", details)));
			}
			modified(group, file, dates);
			found = true;
		}
		if (!found) group.addView(ExtraSettingsUi.body(context, R.string.save_preview_empty));
	}

	private static void modified(LinearLayout group, SavePreviewFile file, DateFormat dates) {
		if (file.modified <= 0) return;
		Context context = group.getContext();
		group.addView(ExtraSettingsUi.caption(context, context.getString(R.string.save_preview_modified, dates.format(new Date(file.modified)))));
	}

	private static void progress(Context context, SavePreviewFile file, List<String> details) {
		if (file.playtime >= 0) details.add(context.getString(R.string.save_preview_time, file.playtime / 3600, file.playtime / 60 % 60));
		if (file.wins >= 0) details.add(context.getString(R.string.save_preview_wins, file.wins));
		if (file.losses >= 0) details.add(context.getString(R.string.save_preview_losses, file.losses));
		if (file.climbed >= 0) details.add(context.getString(R.string.save_preview_climbed, file.climbed));
		if (file.unlocks >= 0) details.add(context.getString(R.string.save_preview_unlocks, file.unlocks));
	}

	private static void run(Context context, SavePreviewFile file, List<String> details, boolean compact) {
		for (String id : file.names) {
			switch (id) {
				case "CHARACTER.IRONCLAD": details.add(context.getString(R.string.save_preview_ironclad)); break;
				case "CHARACTER.SILENT": details.add(context.getString(R.string.save_preview_silent)); break;
				case "CHARACTER.DEFECT": details.add(context.getString(R.string.save_preview_defect)); break;
				case "CHARACTER.REGENT": details.add(context.getString(R.string.save_preview_regent)); break;
				case "CHARACTER.NECROBINDER": details.add(context.getString(R.string.save_preview_necrobinder)); break;
				default: details.add(id);
			}
		}
		if (file.moreNames) details.add("…");
		if (file.act > 0 && (!compact || file.floor < 0)) details.add(context.getString(R.string.save_preview_act, file.act));
		if (file.floor >= 0) details.add(context.getString(R.string.save_preview_floor, file.floor));
		if (file.ascension >= 0) details.add(context.getString(R.string.save_preview_ascension, file.ascension));
	}

	private static void showSettings(LinearLayout group, SavePreviewFile file, DateFormat dates) {
		Context context = group.getContext();
		if (file.modsEnabled != null) group.addView(ExtraSettingsUi.body(context,
			file.modsEnabled ? R.string.save_preview_mods_on : R.string.save_preview_mods_off));
		if (file.selectedMods < 0) {
			group.addView(ExtraSettingsUi.body(context, R.string.save_preview_unknown));
		} else {
			group.addView(ExtraSettingsUi.body(context, context.getString(R.string.save_preview_mod_count, file.selectedMods, file.listedMods)));
			if (!file.names.isEmpty()) group.addView(ExtraSettingsUi.body(context, TextUtils.join(", ", file.names) + (file.moreNames ? ", …" : "")));
		}
		modified(group, file, dates);
	}
}
