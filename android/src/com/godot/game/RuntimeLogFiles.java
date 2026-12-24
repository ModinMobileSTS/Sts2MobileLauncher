package com.godot.game;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Latest live runtime logs; archives are deliberately not candidates. Call off the UI thread. */
public final class RuntimeLogFiles {
    static final String GODOT_LOG = "godot.log";
    static final String STS2_LOG = "sts2.log";

    static boolean isLiveName(String name) {
        return GODOT_LOG.equals(name) || STS2_LOG.equals(name);
    }
    private RuntimeLogFiles() {
    }

    public static List<File> latest(Context context) {
        return latest(context.getFilesDir(), context.getExternalFilesDir(null));
    }

    public static List<File> latest(File internalRoot, File externalRoot) {
        List<File> candidates = new ArrayList<>();
        collect(internalRoot, candidates);
        collect(externalRoot, candidates);
        return selectLatest(candidates);
    }

    public static List<File> selectLatest(List<File> candidates) {
        return selectLatest(candidates, Function.identity());
    }

    static <T> List<T> selectLatest(List<T> candidates, Function<T, File> fileOf) {
        T godot = null;
        T sts2 = null;
        for (T candidate : candidates) {
            File file = fileOf.apply(candidate);
            if (file == null || !isLiveName(file.getName()) || !file.isFile()) {
                continue;
            }
            if (GODOT_LOG.equals(file.getName())) {
                if (godot == null || newer(file, fileOf.apply(godot))) godot = candidate;
            } else if (sts2 == null || newer(file, fileOf.apply(sts2))) {
                sts2 = candidate;
            }
        }
        List<T> latest = new ArrayList<>(2);
        if (godot != null) {
            latest.add(godot);
        }
        if (sts2 != null) {
            latest.add(sts2);
        }
        return latest;
    }

    private static boolean newer(File candidate, File previous) {
        long candidateTime = candidate.lastModified();
        long previousTime = previous.lastModified();
        return candidateTime > previousTime || (candidateTime == previousTime
                && candidate.getAbsolutePath().compareTo(previous.getAbsolutePath()) < 0);
    }

    private static void collect(File root, List<File> candidates) {
        if (root == null || !root.isDirectory()) {
            return;
        }
        try {
            ArrayDeque<File> pending = new ArrayDeque<>();
            pending.add(root.getCanonicalFile());
            while (!pending.isEmpty() && !Thread.currentThread().isInterrupted()) {
                File[] children = pending.removeFirst().listFiles();
                if (children == null) {
                    continue;
                }
                for (File child : children) {
                    if (Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    if (child.isDirectory()) {
                        // Directory links remain excluded, including links within the root.
                        if (child.getAbsoluteFile().equals(child.getCanonicalFile())) {
                            pending.addLast(child);
                        }
                    } else if (isLiveName(child.getName())
                            && child.isFile() && child.getAbsoluteFile().equals(child.getCanonicalFile())) {
                        candidates.add(child);
                    }
                }
            }
        } catch (IOException ignored) {
            // An unavailable root contributes no candidate; the other root remains usable.
        }
    }
}
