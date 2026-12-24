package com.godot.game;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Read-only snapshot of the launcher's two private storage trees. */
final class StorageUsage {
	enum Kind { GAME, IMPORTED, WORKSHOP, SAVES, SNAPSHOTS, CLOUD, COMPAT, DOWNLOADS, LOGS, RECORDINGS, RUNTIME, SHADERS, CACHE, OTHER }

	static final class Node {
		final File file;
		final List<Node> children;
		final boolean directory;
		long bytes;
		Kind kind; // null for a mixed directory

		Node(File file, boolean directory, long bytes, List<Node> children) {
			this.file = file;
			this.directory = directory;
			this.bytes = bytes;
			this.children = children;
		}

		private Node child(String name) {
			for (Node child : children) if (name.equals(child.file.getName())) return child;
			return null;
		}
	}

	private static final Comparator<Node> BY_SIZE = Comparator.comparingLong((Node n) -> n.bytes).reversed();
	private static final Comparator<Node> SIBLINGS = BY_SIZE.thenComparing(n -> n.file);
	private static final Comparator<Node> GROUP_ITEMS = BY_SIZE.thenComparing(n -> n.file.getName()).thenComparing(n -> n.file);
	private static final int MAX_DEPTH = 128;
	private static final int MAX_INDEX_BYTES = 8 * 1024 * 1024;
	final List<Node> roots = new ArrayList<>(2);
	final Map<Kind, List<Node>> groups = new EnumMap<>(Kind.class);
	long bytes;
	boolean incomplete;

	private StorageUsage() {}

	static StorageUsage scan(Context context) throws InterruptedException {
		StorageUsage usage = new StorageUsage();
		Node files = usage.walk(context.getFilesDir(), 0);
		if (files != null) {
			usage.roots.add(files);
			usage.bytes += files.bytes;
			usage.classify(files);
			for (Node child : files.children) usage.group(child);
		}
		Node cache = usage.walk(context.getCacheDir(), 0);
		if (cache != null) {
			usage.roots.add(cache);
			usage.bytes += cache.bytes;
			label(cache, Kind.CACHE, Collections.emptyMap());
			usage.group(cache);
		}
		for (List<Node> group : usage.groups.values()) group.sort(GROUP_ITEMS);
		checkpoint();
		return usage;
	}

	private static void checkpoint() throws InterruptedException {
		if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
	}

	private Node walk(File file, int depth) throws InterruptedException {
		checkpoint();
		try {
			StructStat stat = Os.lstat(file.getPath());
			if (OsConstants.S_ISREG(stat.st_mode)) return new Node(file, false, stat.st_size, Collections.emptyList());
			if (!OsConstants.S_ISDIR(stat.st_mode)) return null; // Includes links, even within the same tree.
			File[] entries = depth < MAX_DEPTH ? file.listFiles() : null;
			if (entries == null) incomplete = true;
			if (entries == null || entries.length == 0) return new Node(file, true, 0, Collections.emptyList());
			Node dir = new Node(file, true, 0, new ArrayList<>(entries.length));
			for (File entry : entries) {
				Node child = walk(entry, depth + 1);
				if (child == null) continue;
				dir.children.add(child);
				dir.bytes += child.bytes;
			}
			dir.children.sort(SIBLINGS);
			return dir;
		} catch (ErrnoException | SecurityException e) {
			incomplete = true;
			return null;
		}
	}

	private void classify(Node files) throws InterruptedException {
		for (Node node : files.children) {
			switch (node.file.getName()) {
				case LaunchProfileManager.PAYLOADS_DIR_NAME: case PayloadManager.GAME_DIR_NAME: case "game-versions":
					node.kind = Kind.GAME; break;
				case LaunchProfileManager.INSTANCES_DIR_NAME:
					for (Node profile : node.children) markProfile(profile);
					break;
				case "save-snapshots": node.kind = Kind.SNAPSHOTS; break;
				case "steam":
					mark(node, "steam-cloud", Kind.CLOUD);
					mark(node, "cloud", Kind.CLOUD);
					mark(node, "downloads", Kind.DOWNLOADS);
					break;
				case "webdav": mark(node, "cloud", Kind.CLOUD); break;
				case "workshop": mark(node, "downloads", Kind.DOWNLOADS); break;
				case CompatPackManager.COMPAT_PACKS_DIR_NAME: node.kind = Kind.COMPAT; break;
				case PayloadManager.IMPORT_DIR_NAME: case "compat_pack_import": node.kind = Kind.DOWNLOADS; break;
				case "performance-records": node.kind = Kind.RECORDINGS; break;
				case ".godot": case "port_compat.pck": case "etc2_cache": node.kind = Kind.RUNTIME; break;
				case "shader_cache": case ".sts2-gles-cache": node.kind = Kind.SHADERS; break;
			}
		}
		markProfile(files);
		Map<File, Kind> sources = new HashMap<>();
		Node workshop = files.child("workshop");
		if (workshop != null) readLibrary(files.file, workshop.child("library"), sources);
		Node launcher = files.child("launcher");
		Node registry = launcher == null ? null : launcher.child("mod-installs");
		if (registry != null) for (Node scope : registry.children) readReceipt(files.file, scope, sources);
		label(files, Kind.OTHER, sources);
	}

	private static void markProfile(Node root) {
		mark(root, "mods", Kind.IMPORTED);
		mark(root, "default", Kind.SAVES);
		mark(root, "logs", Kind.LOGS);
	}

	private static void mark(Node root, String name, Kind kind) {
		Node node = root.child(name);
		if (node != null) node.kind = kind;
	}

	private static void label(Node node, Kind inherited, Map<File, Kind> sources) throws InterruptedException {
		checkpoint();
		Kind kind = node.kind == null ? inherited : node.kind;
		if (inherited == Kind.IMPORTED || inherited == Kind.WORKSHOP) kind = sources.getOrDefault(node.file, kind);
		node.kind = kind;
		boolean first = true;
		for (Node child : node.children) {
			label(child, kind, sources);
			if (first) node.kind = child.kind;
			else if (child.kind != node.kind) node.kind = null;
			first = false;
		}
	}

	private void group(Node node) throws InterruptedException {
		checkpoint();
		if (node.bytes == 0) return;
		if (node.kind != null) groups.computeIfAbsent(node.kind, k -> new ArrayList<>()).add(node);
		else for (Node child : node.children) group(child);
	}

	// The normal store APIs migrate the library or recover transactions. Only read index files
	// reached by the no-follow walk, and use their paths solely as keys against scanned MODs.
	private static String readIndex(Node index) throws IOException, InterruptedException {
		checkpoint();
		if (index.bytes > MAX_INDEX_BYTES) throw new IOException("Oversized installation index");
		// Bound the read even if a concurrent install replaces the file after lstat.
		try (DataInputStream input = new DataInputStream(new FileInputStream(index.file))) {
			byte[] data = new byte[(int) index.bytes];
			input.readFully(data);
			if (input.read() != -1) throw new IOException("Installation index changed");
			checkpoint();
			return new String(data, StandardCharsets.UTF_8);
		}
	}

	private void readLibrary(File files, Node library, Map<File, Kind> sources) throws InterruptedException {
		Node index = library == null ? null : library.child("index.json");
		if (index == null || index.directory) return;
		try {
			JSONArray entries = new JSONArray(readIndex(index));
			Map<File, String> ids = new HashMap<>();
			for (int i = 0; i < entries.length(); i++) {
				checkpoint();
				SteamWorkshopLibrary.Entry item = SteamWorkshopLibrary.Entry.fromJson(entries.getJSONObject(i));
				if (item.publishedFileId.isEmpty()) continue;
				if (!item.installedRelativePath.isEmpty() && !"legacy".equals(item.scopeKey)) {
					File mods;
					if ("global".equals(item.scopeKey)) mods = new File(files, "mods");
					else if (item.scopeKey.startsWith("profile:")) mods = new File(files, "instances/" + item.scopeKey.substring("profile:".length()) + "/mods");
					else continue;
					claim(ids, new File(mods, item.installedRelativePath), item.publishedFileId);
				} else {
					for (String path : item.installedRootPath.split("\n")) {
						if (!path.trim().isEmpty()) claim(ids, new File(path.trim()), item.publishedFileId);
					}
				}
			}
			ids.forEach((path, id) -> { if (!id.isEmpty()) sources.put(path, Kind.WORKSHOP); });
		} catch (IOException | JSONException | IllegalArgumentException | SecurityException e) {
			incomplete = true;
		}
	}

	private static void claim(Map<File, String> ids, File path, String id) {
		ids.merge(path, id, (a, b) -> a.equals(b) ? a : "");
	}

	// A known local install (empty workshopId) supersedes stale Workshop directory records.
	// Use receipt owners rather than guessing from numeric folders, mod IDs or group names.
	private void readReceipt(File files, Node scope, Map<File, Kind> sources) throws InterruptedException {
		Node index = scope.child("index.json");
		if (index == null || index.directory) return;
		try {
			JSONObject data = new JSONObject(readIndex(index));
			if (data.getInt("schema") != 1) { incomplete = true; return; }
			File mods = new File(files, data.getString("scope"));
			Map<String, Kind> owners = new HashMap<>();
			JSONArray modules = data.getJSONArray("modules");
			for (int i = 0; i < modules.length(); i++) {
				checkpoint();
				JSONObject module = modules.getJSONObject(i);
				if (module.isNull("workshopId")) continue;
				String key = ModInstallStore.Module.key(module.getString("id"), module.getString("manifest"));
				owners.put(key, module.getString("workshopId").isEmpty() ? Kind.IMPORTED : Kind.WORKSHOP);
			}
			if (owners.isEmpty()) return;
			JSONArray paths = data.getJSONArray("files");
			for (int i = 0; i < paths.length(); i++) {
				checkpoint();
				JSONObject file = paths.getJSONObject(i);
				JSONArray keys = file.getJSONArray("owners");
				for (int j = 0; j < keys.length(); j++) {
					Kind source = owners.get(keys.getString(j));
					if (source == null) continue;
					sources.put(new File(mods, file.getString("path")), source);
					if (source == Kind.WORKSHOP) break;
				}
			}
		} catch (IOException | JSONException | IllegalArgumentException | SecurityException e) {
			incomplete = true;
		}
	}
}
