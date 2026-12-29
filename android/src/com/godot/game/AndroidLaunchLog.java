package com.godot.game;

import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Date;

/** One launch's section of the profile log. Only the local handoff carries its path. */
record AndroidLaunchLog(File file, String relativePath, long offset, long startedAt) {
    private static final String NAME = "android-launch.log";
    private static final String TAG = "Sts2Startup";
    private static final int MAX_SHARE_BYTES = 64 * 1024;

    record Attachment(String relativePath, byte[] bytes) {}

    private static String marker(long time) {
        return "STS2 game launch start_ms=" + time + "\n";
    }

    // Resolve once on the preparation worker, not on every UI-thread log write.
    static AndroidLaunchLog begin(File root, File logs) {
        File file = new File(logs, NAME);
        String prefix = root.getAbsolutePath() + "/";
        if (!file.getAbsolutePath().startsWith(prefix)) return null;
        String relative = file.getAbsolutePath().substring(prefix.length());
        try {
            if (!isLaunchFile(root, relative)) return null;
            if (!logs.isDirectory() && !logs.mkdirs() && !logs.isDirectory()) return null;
            if (file.exists() && !file.isFile()) return null;
            AndroidLaunchLog log = new AndroidLaunchLog(file, relative, file.length(), System.currentTimeMillis());
            log.write(marker(log.startedAt));
            return log;
        } catch (IOException e) {
            Log.w(TAG, "Cannot start launch diagnostics", e);
            return null;
        }
    }

    static void configureNative(AndroidLaunchLog log) {
        try {
            Os.setenv("STS2_LAUNCH_LOG", log == null ? "" : log.file.getAbsolutePath(), true);
        } catch (ErrnoException e) {
            Log.w(TAG, "Cannot enable native startup timings", e);
        }
    }

    void append(String message) {
        try {
            write(new Date() + "  " + message + "\n");
        } catch (IOException e) {
            Log.w(TAG, "Cannot append launch diagnostics", e);
        }
    }

    private void write(String line) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write(line.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static boolean isLaunchFile(File root, String relative) throws IOException {
        if (!relative.matches("(?:instances/[^/\\\\]+/)?logs/android-launch\\.log")) return false;
        File expected = new File(root.getCanonicalFile(), relative);
        return expected.equals(expected.getCanonicalFile());
    }

    // Don't export earlier launches, historical command lines or a file replaced after the exit.
    static Attachment read(File root, String relative, long offset, long start, long exit) {
        try {
            if (offset < 0 || !isLaunchFile(root, relative)) return null;
            File source = new File(root, relative);
            if (!source.isFile() || source.lastModified() > exit) return null;
            try (RandomAccessFile input = new RandomAccessFile(source, "r")) {
                long size = input.length() - offset;
                byte[] header = marker(start).getBytes(StandardCharsets.UTF_8);
                if (size < header.length || size > MAX_SHARE_BYTES) return null;
                byte[] bytes = new byte[(int) size];
                input.seek(offset);
                input.readFully(bytes);
                for (int i = 0; i < header.length; i++) if (bytes[i] != header[i]) return null;
                return new Attachment(relative, bytes);
            }
        } catch (IOException unavailable) {
            return null; // An optional attachment must never prevent sharing the exit report.
        }
    }
}
