package com.godot.game;

import android.util.JsonReader;
import android.util.JsonToken;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** One source file. Keep only display fields, never the full deck, map, history or settings. */
final class SavePreviewFile {
	private static final Pattern CONTROLS = Pattern.compile("[\\p{Cc}\\p{Cf}]");
	final String path;
	final long modified;
	int issue;
	long lastProfile = -1;
	long playtime = -1, unlocks = -1, climbed = -1, wins = -1, losses = -1;
	long act = -1, floor = -1, ascension = -1;
	String build;
	long startTime = -1;
	String seed;
	boolean hasOutcome;
	Boolean modsEnabled;
	int selectedMods = -1, listedMods;
	final List<String> names = new ArrayList<>();
	boolean moreNames;

	SavePreviewFile(String path, long modified) {
		this.path = path;
		this.modified = modified;
	}

	void read(InputStream stream) throws IOException {
		if (stream == null) {
			issue = R.string.save_preview_unavailable_file;
			return;
		}
		LimitedInput input = new LimitedInput(stream);
		// Closing the reader would close the caller's stream (potentially a shared archive).
		JsonReader json = new JsonReader(new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()));
		try {
			if (json.peek() == JsonToken.BEGIN_OBJECT) {
				json.beginObject();
				while (json.hasNext()) field(json, json.nextName());
				json.endObject();
			} else {
				skip(json, 0);
				issue = R.string.save_preview_unknown_file;
			}
			if (json.peek() != JsonToken.END_DOCUMENT) issue = R.string.save_preview_damaged;
		} catch (PreviewLimit limit) {
			issue = R.string.save_preview_unavailable_file;
		} catch (IOException | NumberFormatException malformed) {
			// Android JsonReader can report plain IOException as well as EOF/MalformedJsonException.
			if (input.failure != null) throw input.failure;
			issue = R.string.save_preview_damaged;
		}
	}

	private void field(JsonReader json, String key) throws IOException {
		if (path.equals("settings.save")) {
			if (key.equals("mod_settings") && json.peek() == JsonToken.BEGIN_OBJECT) {
				modSettings(json);
				return;
			}
		} else if (path.endsWith("profile.save")) {
			if (key.equals("last_profile_id")) {
				lastProfile = number(json);
				return;
			}
		} else if (path.endsWith("progress.save")) {
			switch (key) {
				case "total_playtime": playtime = number(json); return;
				case "total_unlocks": unlocks = number(json); return;
				case "floors_climbed": climbed = number(json); return;
				case "character_stats":
					if (json.peek() != JsonToken.BEGIN_ARRAY) break;
					json.beginArray();
					while (json.hasNext()) stats(json, true);
					json.endArray();
					return;
			}
		} else if (key.equals("start_time")) {
			startTime = number(json);
			return;
		} else if (path.endsWith(".run")) {
			if (key.equals("seed")) {
				seed = seed(json);
				return;
			}
			if (key.equals("win") && json.peek() == JsonToken.BOOLEAN) {
				json.nextBoolean(); // A loss or an abandoned run is also a finished run.
				hasOutcome = true;
				return;
			}
			// RunHistory.build_id is ReleaseInfo.Version, not the current run's schema_version.
			if (key.equals("build_id")) {
				build = text(json);
				return;
			}
		} else if (!path.endsWith("prefs.save")) {
			switch (key) {
				case "rng":
					if (json.peek() != JsonToken.BEGIN_OBJECT) break;
					json.beginObject();
					while (json.hasNext()) {
						if (json.nextName().equals("seed")) seed = seed(json);
						else skip(json, 0);
					}
					json.endObject();
					return;
				case "current_act_index":
					long index = number(json);
					if (index >= 0 && index <= Integer.MAX_VALUE) act = index + 1;
					return;
				case "ascension": ascension = number(json); return;
				case "players":
					if (json.peek() != JsonToken.BEGIN_ARRAY) break;
					entries(json, false);
					return;
				case "map_point_history":
					if (json.peek() != JsonToken.BEGIN_ARRAY) break;
					floor = floorReached(json);
					return;
			}
		}
		skip(json, 0);
	}

	// SerializableRun.FloorReached sums the lengths of all acts, not visited_map_coords.
	private static long floorReached(JsonReader json) throws IOException {
		long count = 0;
		boolean known = true;
		json.beginArray();
		while (json.hasNext()) {
			if (json.peek() != JsonToken.BEGIN_ARRAY) {
				known = false;
				skip(json, 0);
				continue;
			}
			json.beginArray();
			while (json.hasNext()) {
				count++;
				skip(json, 0);
			}
			json.endArray();
		}
		json.endArray();
		return known ? count : -1;
	}

	// Older CharacterStats contained the totals directly. Newer versions split them by mode.
	private void stats(JsonReader json, boolean character) throws IOException {
		if (json.peek() != JsonToken.BEGIN_OBJECT) {
			skip(json, 0);
			return;
		}
		json.beginObject();
		while (json.hasNext()) {
			switch (json.nextName()) {
				case "total_wins":
					long w = number(json);
					if (w >= 0 && w <= Integer.MAX_VALUE) wins = Math.max(0, wins) + w;
					break;
				case "total_losses":
					long l = number(json);
					if (l >= 0 && l <= Integer.MAX_VALUE) losses = Math.max(0, losses) + l;
					break;
				case "standard_stats": case "standard_stats_multiplayer":
				case "blitz_stats": case "blitz_stats_multiplayer":
				case "dread_stats": case "dread_stats_multiplayer":
					if (character) stats(json, false);
					else skip(json, 0);
					break;
				default: skip(json, 0);
			}
		}
		json.endObject();
	}

	private void modSettings(JsonReader json) throws IOException {
		json.beginObject();
		while (json.hasNext()) {
			String key = json.nextName();
			if (key.equals("mods_enabled") && json.peek() == JsonToken.BOOLEAN) {
				modsEnabled = json.nextBoolean();
			} else if (key.equals("mod_list") && json.peek() == JsonToken.BEGIN_ARRAY) {
				selectedMods = 0;
				entries(json, true);
			} else skip(json, 0);
		}
		json.endObject();
	}

	private void entries(JsonReader json, boolean mods) throws IOException {
		json.beginArray();
		while (json.hasNext()) {
			if (json.peek() != JsonToken.BEGIN_OBJECT) {
				skip(json, 0);
				continue;
			}
			String name = null;
			boolean selected = true; // SettingsSaveMod.IsEnabled defaults to true.
			json.beginObject();
			while (json.hasNext()) {
				String key = json.nextName();
				if (key.equals(mods ? "id" : "character_id")) name = text(json);
				else if (mods && key.equals("is_enabled") && json.peek() == JsonToken.BOOLEAN) selected = json.nextBoolean();
				else skip(json, 0);
			}
			json.endObject();
			if (name == null) continue;
			if (mods) {
				listedMods++;
				if (!selected) continue;
				selectedMods++;
			}
			if (names.size() < 8) names.add(name);
			else moreNames = true;
		}
		json.endArray();
	}

	private static long number(JsonReader json) throws IOException {
		if (json.peek() == JsonToken.NUMBER) {
			try {
				return Long.parseLong(json.nextString());
			} catch (NumberFormatException notInteger) {
				return -1;
			}
		}
		skip(json, 0);
		return -1;
	}

	// Identity comparisons must not trim or truncate seeds like display text.
	private static String seed(JsonReader json) throws IOException {
		if (json.peek() != JsonToken.STRING) {
			skip(json, 0);
			return null;
		}
		String value = json.nextString();
		return value.isEmpty() || value.length() > 128 ? null : value;
	}

	private static String text(JsonReader json) throws IOException {
		if (json.peek() != JsonToken.STRING) {
			skip(json, 0);
			return null;
		}
		String value = json.nextString().trim();
		if (value.length() > 64) value = value.substring(0, 64) + "…";
		value = CONTROLS.matcher(value).replaceAll("");
		return value.isEmpty() ? null : value;
	}

	// JsonReader.skipValue() alone allows an unbounded nesting stack even for ignored data.
	private static void skip(JsonReader json, int depth) throws IOException {
		if (depth > 96) throw new PreviewLimit();
		switch (json.peek()) {
			case BEGIN_ARRAY:
				json.beginArray();
				while (json.hasNext()) skip(json, depth + 1);
				json.endArray();
				break;
			case BEGIN_OBJECT:
				json.beginObject();
				while (json.hasNext()) {
					json.nextName();
					skip(json, depth + 1);
				}
				json.endObject();
				break;
			default: json.skipValue();
		}
	}

	private static final class PreviewLimit extends IOException {}

	private static final class LimitedInput extends FilterInputStream {
		long remaining = SavePreview.MAX_BYTES;
		IOException failure;

		LimitedInput(InputStream input) {
			super(input);
		}

		@Override public int read(byte[] buffer, int offset, int length) throws IOException {
			int count;
			try {
				count = in.read(buffer, offset, (int) Math.min(length, remaining + 1));
			} catch (IOException e) {
				failure = e;
				throw e;
			}
			if (count > remaining) throw new PreviewLimit();
			if (count > 0) remaining -= count;
			return count;
		}

		@Override public int read() throws IOException {
			int value;
			try {
				value = in.read();
			} catch (IOException e) {
				failure = e;
				throw e;
			}
			if (value != -1 && remaining-- == 0) throw new PreviewLimit();
			return value;
		}
	}
}
