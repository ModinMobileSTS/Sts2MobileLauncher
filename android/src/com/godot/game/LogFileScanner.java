package com.godot.game;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Iterative, unsorted log tree traversal. Call from a worker thread; the caller sorts the result.
 * Only log-named files and files below a logs or sentry/reports directory are candidates.
 */
public final class LogFileScanner {
    static final int BATCH_SIZE = 32;

    @FunctionalInterface
    public interface Checkpoint {
        void check() throws InterruptedIOException;
    }

    interface BatchConsumer {
        void onBatch(List<Entry> entries);
    }

    static final class Root {
        final File directory;
        final String archiveRootName;
        final String displayRootName;
        final String latestExit;

        Root(File directory, String archiveRootName, String displayRootName) {
            this(directory, archiveRootName, displayRootName, null);
        }

        Root(File directory, String archiveRootName, String displayRootName, String latestExit) {
            this.directory = directory;
            this.latestExit = latestExit;
            this.archiveRootName = archiveRootName;
            this.displayRootName = displayRootName;
        }
    }

    public static final class Entry {
        public final File file;
        public final String relativePath;
        final String displayPath;
        public final String archivePath;
        public final String storageLabel;
        public final long lastModified;
        public final long size;
        /** Verified at discovery. Recheck when opening a previously listed file. */
        public final String canonicalPath;

        private Entry(File file, String relativePath, String displayPath, String archivePath,
                      String storageLabel, String canonicalPath) {
            this.file = file;
            this.relativePath = relativePath;
            this.displayPath = displayPath;
            this.archivePath = archivePath;
            this.storageLabel = storageLabel;
            this.canonicalPath = canonicalPath;
            this.lastModified = file.lastModified();
            this.size = file.length();
        }
    }

    private LogFileScanner() {
    }

    static void scan(BatchConsumer consumer, Root... roots) {
        try {
            scan(consumer, () -> {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            }, true, roots);
        } catch (InterruptedIOException ignored) {
            // The viewer cancels by interrupting its worker. Leave the flag set.
        }
    }

    /** A fresh, metadata-only traversal with stable, storage-qualified archive paths. */
    public static List<Entry> discover(File internal, File external, Checkpoint checkpoint) throws InterruptedIOException {
        List<Entry> entries = new ArrayList<>();
        scan(entries::addAll, checkpoint, false, new Root(internal, "internal", "internal"),
                new Root(external, "external", "external"));
        return entries;
    }

    private static void scan(BatchConsumer consumer, Checkpoint checkpoint, boolean prioritizeLive, Root... roots)
            throws InterruptedIOException {
        Scan scan = new Scan(consumer, checkpoint);
        String[] canonicalRoots = new String[roots.length];
        for (int i = 0; i < roots.length; i++) {
            checkpoint.check();
            Root root = roots[i];
            if (root == null || root.directory == null || !root.directory.isDirectory()) continue;
            canonicalRoots[i] = verifiedRoot(root.directory);
            if (prioritizeLive && canonicalRoots[i] != null) {
                scan.collectLiveLogs(root, canonicalRoots[i]);
            }
        }
        // Publish both stores' normal runtime locations together, before walking unrelated trees.
        scan.publish();
        for (int i = 0; i < roots.length; i++) {
            checkpoint.check();
            if (canonicalRoots[i] != null) scan.collect(roots[i], canonicalRoots[i]);
        }
        checkpoint.check();
        scan.publish();
    }

    private static String verifiedRoot(File directory) {
        File absoluteRoot = directory.getAbsoluteFile();
        File parent = absoluteRoot.getParentFile();
        String path = canonicalPath(absoluteRoot);
        if (parent == null) return path;
        // OS-provided parents can have aliases, but the root itself must not be a link.
        String parentPath = canonicalPath(parent);
        return parentPath != null && new File(parentPath, absoluteRoot.getName()).getPath().equals(path) ? path : null;
    }

    private static final class Scan {
        private static final long MAX_BATCH_DELAY_NANOS = 150_000_000L;
        final BatchConsumer consumer;
        final Checkpoint checkpoint;
        final Set<String> seenPaths = new HashSet<>();
        List<Entry> batch = new ArrayList<>(BATCH_SIZE);
        long lastPublishNanos;
        boolean published;

        Scan(BatchConsumer consumer, Checkpoint checkpoint) {
            this.consumer = consumer;
            this.checkpoint = checkpoint;
        }

        void collectLiveLogs(Root root, String canonicalRoot) throws InterruptedIOException {
            if (root.latestExit != null) {
                addFile(root, canonicalRoot, new File(root.directory, root.latestExit), root.latestExit);
            }
            probeLiveLogs(root, canonicalRoot, "logs/");
            File instances = new File(root.directory, "instances");
            if (!new File(canonicalRoot, "instances").getPath().equals(canonicalPath(instances))) return;
            String[] profiles = instances.list();
            if (profiles == null) return;
            for (String profile : profiles) {
                checkpoint.check();
                probeLiveLogs(root, canonicalRoot, "instances/" + profile + "/logs/");
            }
        }

        void probeLiveLogs(Root root, String canonicalRoot, String prefix) {
            String godot = prefix + RuntimeLogFiles.GODOT_LOG;
            String sts2 = prefix + RuntimeLogFiles.STS2_LOG;
            addFile(root, canonicalRoot, new File(root.directory, godot), godot);
            addFile(root, canonicalRoot, new File(root.directory, sts2), sts2);
        }

        void collect(Root root, String canonicalRoot) throws InterruptedIOException {
            Set<String> visitedDirectories = new HashSet<>();
            visitedDirectories.add(canonicalRoot);
            ArrayDeque<DirectoryState> preferred = new ArrayDeque<>();
            ArrayDeque<DirectoryState> pending = new ArrayDeque<>();
            preferred.addLast(new DirectoryState(root.directory, "", false));

            while (!preferred.isEmpty() || !pending.isEmpty()) {
                checkpoint.check();
                DirectoryState current = preferred.isEmpty() ? pending.removeLast() : preferred.removeLast();
                File[] children = current.directory.listFiles();
                if (children == null) {
                    continue;
                }
                for (File child : children) {
                    checkpoint.check();
                    if (!batch.isEmpty() && System.nanoTime() - lastPublishNanos >= MAX_BATCH_DELAY_NANOS) {
                        publish();
                    }
                    if (child.isDirectory()) {
                        String relativePath = appendPath(current.relativePath, child.getName());
                        String expected = new File(canonicalRoot, relativePath).getPath();
                        if (!expected.equals(canonicalPath(child)) || !visitedDirectories.add(expected)) {
                            continue;
                        }
                        boolean allFilesRelevant = current.allFilesRelevant || isLogDirectory(relativePath);
                        DirectoryState next = new DirectoryState(child, relativePath, allFilesRelevant);
                        // Prefer known log locations without excluding any other subtree.
                        boolean prioritize = allFilesRelevant || child.getName().equalsIgnoreCase("sentry")
                                || relativePath.equalsIgnoreCase("instances")
                                || current.relativePath.equalsIgnoreCase("instances");
                        (prioritize ? preferred : pending).addLast(next);
                        continue;
                    }

                    String fileName = child.getName();
                    if (!current.allFilesRelevant && !isLogFileName(fileName)) continue;
                    if (!addFile(root, canonicalRoot, child, appendPath(current.relativePath, fileName))) continue;
                    // Don't strand a new live candidate in a partial batch behind a slow subtree.
                    if (!published || batch.size() >= BATCH_SIZE || RuntimeLogFiles.isLiveName(fileName)) {
                        publish();
                    }
                }
            }
        }

        boolean addFile(Root root, String canonicalRoot, File file, String relativePath) {
            String expected = new File(canonicalRoot, relativePath).getPath();
            // Even an in-root link can turn a non-log (e.g. a private setting) into a log.
            if (seenPaths.contains(expected) || !file.isFile() || !expected.equals(canonicalPath(file))) return false;
            seenPaths.add(expected);
            String archivePath = appendPath(root.archiveRootName, relativePath);
            String displayPath = root.displayRootName.equals(root.archiveRootName)
                    ? archivePath : appendPath(root.displayRootName, relativePath);
            batch.add(new Entry(file, relativePath, displayPath, archivePath, root.displayRootName, expected));
            return true;
        }

        void publish() {
            if (batch.isEmpty()) {
                return;
            }
            List<Entry> ready = batch;
            batch = new ArrayList<>(BATCH_SIZE);
            published = true;
            lastPublishNanos = System.nanoTime();
            consumer.onBatch(ready);
        }
    }

    private static boolean isLogFileName(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        if (dot == name.length() - 4 && name.regionMatches(true, dot, ".log", 0, 4)) return true;
        // Plain-text rotations outside logs/: foo.log.1, foo.log.YYYY-MM-DD, foo.log.old/bak.
        if (dot < 4 || !name.regionMatches(true, dot - 4, ".log", 0, 4)) return false;
        if (dot == name.length() - 4 && (name.regionMatches(true, dot, ".old", 0, 4)
                || name.regionMatches(true, dot, ".bak", 0, 4))) return true;
        boolean digit = false;
        for (int i = dot + 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '-' && digit) digit = false;
            else if (c >= '0' && c <= '9') digit = true;
            else return false;
        }
        return digit;
    }

    private static boolean isLogDirectory(String path) {
        return endsWithPathIgnoreCase(path, "logs") || endsWithPathIgnoreCase(path, "sentry/reports");
    }

    private static boolean endsWithPathIgnoreCase(String path, String suffix) {
        if (path.equalsIgnoreCase(suffix)) {
            return true;
        }
        int start = path.length() - suffix.length();
        return start > 0
                && path.charAt(start - 1) == '/'
                && path.regionMatches(true, start, suffix, 0, suffix.length());
    }

    private static String appendPath(String parent, String child) {
        return parent.isEmpty() ? child : parent + "/" + child;
    }

    private static String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException ignored) {
            return null;
        }
    }

    private static final class DirectoryState {
        final File directory;
        final String relativePath;
        final boolean allFilesRelevant;

        DirectoryState(File directory, String relativePath, boolean allFilesRelevant) {
            this.directory = directory;
            this.relativePath = relativePath;
            this.allFilesRelevant = allFilesRelevant;
        }
    }
}
