package com.godot.game;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** A reviewable snapshot, not a recursive delete. Never include active downloads, imports or live logs. */
final class StorageCleanup {
	private static final Pattern ARCHIVE = Pattern.compile("(?:godot|sts2)\\d{4}-\\d{2}-\\d{2}T\\d{2}\\.\\d{2}\\.\\d{2}(?:-\\d+)?\\.log");
	final Batch cache = new Batch();
	final Batch logs = new Batch();

	static StorageCleanup prepare(StorageUsage usage, File filesDir, File cacheDir) throws InterruptedException {
		StorageCleanup plan = new StorageCleanup();
		long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
		File shared = new File(cacheDir, "shared");
		File instances = new File(filesDir, "instances");
		for (StorageUsage.Kind kind : new StorageUsage.Kind[]{StorageUsage.Kind.CACHE, StorageUsage.Kind.LOGS}) {
			ArrayDeque<StorageUsage.Node> pending = new ArrayDeque<>(usage.groups.getOrDefault(kind, Collections.emptyList()));
			while (!pending.isEmpty()) {
				if (Thread.interrupted()) throw new InterruptedException();
				StorageUsage.Node node = pending.removeLast();
				if (node.directory) {
					pending.addAll(node.children);
					continue;
				}
				if (node.bytes == 0) continue;
				File parent = node.file.getParentFile();
				String name = node.file.getName();
				if (kind == StorageUsage.Kind.LOGS) {
					File owner = parent.getParentFile();
					if (parent.getName().equals("logs") && (filesDir.equals(owner) || instances.equals(owner.getParentFile()))
							&& ARCHIVE.matcher(name).matches()) plan.logs.add(node, node.file.lastModified());
				} else if (parent.equals(cacheDir) && name.equals("workshop-front-v1.json")) {
					plan.cache.add(node, node.file.lastModified());
				} else if (parent.equals(shared) || (parent.equals(cacheDir) && name.endsWith(".tmp")
						&& (name.startsWith("workshop-image-") || name.startsWith("workshop-viewer-")))) {
					long modified = node.file.lastModified();
					if (modified < cutoff) plan.cache.add(node, modified);
				}
			}
		}
		return plan;
	}

	static final class Batch {
		private final List<Candidate> files = new ArrayList<>();
		long bytes;

		private void add(StorageUsage.Node node, long modified) {
			if (modified <= 0) return;
			files.add(new Candidate(node.file, node.bytes, modified));
			bytes += node.bytes;
		}

		long deleteUnchanged() throws InterruptedException {
			long removed = 0;
			for (Candidate candidate : files) {
				if (Thread.interrupted()) throw new InterruptedException();
				File file = candidate.file;
				try {
					if (file.equals(file.getCanonicalFile()) && file.isFile() && file.length() == candidate.bytes
							&& file.lastModified() == candidate.modified && file.delete()) removed += candidate.bytes;
				} catch (IOException ignored) {
					// A missing or replaced path is counted as skipped in the result.
				}
			}
			return removed;
		}
	}

	private record Candidate(File file, long bytes, long modified) {}
}
