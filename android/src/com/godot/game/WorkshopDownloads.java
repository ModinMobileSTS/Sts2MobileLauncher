package com.godot.game;

import android.content.Context;

import com.godot.game.SteamWorkshopCatalog.TimeWindow;
import com.godot.game.SteamWorkshopLibrary.Entry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Presentation state only. No file access while typing, sorting or selecting. */
final class WorkshopDownloads {
	enum WorkshopInstallState { INSTALLED, MISSING, OTHER_SCOPE, INVALID_MANIFEST, UNRESOLVED }

	enum Sort {
		INSTALLED(R.string.workshop_sort_installed, Comparator.comparingLong((Entry e) -> e.installedAtMs).reversed()),
		UPDATED(R.string.workshop_sort_updated, Comparator.comparingLong((Entry e) -> e.remoteUpdatedAtMs).reversed()),
		TITLE(R.string.workshop_sort_title_az, Comparator.comparing(e -> e.title, String.CASE_INSENSITIVE_ORDER)),
		SIZE(R.string.workshop_sort_size, Comparator.comparingLong((Entry e) -> e.installedBytes).reversed());

		final int label;
		final Comparator<Entry> order;
		Sort(int label, Comparator<Entry> order) {
			this.label = label;
			this.order = order;
		}
	}

	enum Filter {
		ALL(R.string.workshop_all_mods), UPDATES(R.string.workshop_updates), INSTALLED(R.string.workshop_installed),
		MISSING(R.string.workshop_missing), OTHER(R.string.workshop_other_scope), INCOMPLETE(R.string.workshop_incomplete);

		final int label;
		Filter(int label) { this.label = label; }

		boolean matches(Entry entry, WorkshopInstallState state) {
			switch (this) {
				case UPDATES: return state == WorkshopInstallState.INSTALLED && "available".equals(entry.updateStatus);
				case INSTALLED: return state == WorkshopInstallState.INSTALLED;
				case MISSING: return state == WorkshopInstallState.MISSING;
				case OTHER: return state == WorkshopInstallState.OTHER_SCOPE;
				case INCOMPLETE: return state == WorkshopInstallState.INVALID_MANIFEST || state == WorkshopInstallState.UNRESOLVED;
				default: return true;
			}
		}
	}

	Sort sort = Sort.INSTALLED;
	TimeWindow window = TimeWindow.ALL_TIME;
	Filter filter = Filter.ALL;
	String query = "";
	boolean selecting;
	final Map<String, Entry> selected = new LinkedHashMap<>();
	List<Entry> visible = Collections.emptyList();
	private List<Entry> entries = Collections.emptyList();
	private Map<String, WorkshopInstallState> states = Collections.emptyMap();
	private Map<String, String> searchText = Collections.emptyMap();

	void restore(Context context) {
		sort = SteamWorkshopPreferences.choice(context, "downloads_sort", Sort.INSTALLED);
		window = SteamWorkshopPreferences.choice(context, "downloads_time", TimeWindow.ALL_TIME);
	}

	static String searchText(Entry entry) {
		return (entry.title + "\n" + entry.publishedFileId + "\n" + entry.workshopBranch + "\n"
			+ String.join("\n", entry.importedModIds)).toLowerCase(Locale.ROOT);
	}

	void replace(List<Entry> entries, Map<String, WorkshopInstallState> states, Map<String, String> searchText) {
		this.entries = entries;
		this.states = states;
		this.searchText = searchText;
		refresh(System.currentTimeMillis());
	}

	void refresh(long now) {
		long cutoff = window == TimeWindow.ALL_TIME ? 0 : now - TimeUnit.DAYS.toMillis(window.getDaysValue());
		String term = query.trim().toLowerCase(Locale.ROOT);
		if (sort == Sort.INSTALLED && window == TimeWindow.ALL_TIME && filter == Filter.ALL && term.isEmpty() && selected.isEmpty()) {
			visible = entries;
			return;
		}
		List<Entry> result = new ArrayList<>();
		for (Entry entry : entries) {
			String key = entry.key();
			if (entry.installedAtMs >= cutoff && filter.matches(entry, states.get(key))
				&& (term.isEmpty() || searchText.get(key).contains(term))) result.add(entry);
		}
		// Library snapshots are already ordered by most recent installation.
		if (sort != Sort.INSTALLED) result.sort(sort.order);
		visible = result;
		if (!selected.isEmpty()) {
			Map<String, Entry> retained = new LinkedHashMap<>();
			for (Entry entry : visible) {
				if (selectable(entry) && entry.sameInstallation(selected.get(entry.key()))) retained.put(entry.key(), entry);
			}
			selected.clear();
			selected.putAll(retained);
		}
	}

	boolean selectable(Entry entry) {
		WorkshopInstallState state = states.get(entry.key());
		return state == WorkshopInstallState.INSTALLED || state == WorkshopInstallState.MISSING || state == WorkshopInstallState.INVALID_MANIFEST;
	}

	void toggle(Entry entry) {
		if (!selectable(entry)) return;
		selecting = true;
		if (selected.remove(entry.key()) == null) selected.put(entry.key(), entry);
	}

	void toggleAll() {
		int before = selected.size();
		for (Entry entry : visible) if (selectable(entry)) selected.put(entry.key(), entry);
		if (before == selected.size()) selected.clear();
	}

	void endSelection() {
		selecting = false;
		selected.clear();
	}
}
