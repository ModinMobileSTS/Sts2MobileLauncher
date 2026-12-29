package com.godot.game;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.regex.Pattern;

/** Immutable, human-readable reports only. Raw tombstones must never enter the log tree. */
final class ExitReportStore {
    static final int LIMIT = 5;
    private static final Pattern NAME = Pattern.compile("exit-[0-9]{13}-[0-9]{1,10}-[a-z-]+\\.log");
    private final File directory;

    ExitReportStore(File root) {
        directory = new File(root, ExitReports.DIRECTORY);
    }

    static boolean isReportName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    static boolean isReport(String path) {
        return path.startsWith(ExitReports.DIRECTORY + "/")
                && isReportName(path.substring(ExitReports.DIRECTORY.length() + 1));
    }

    private boolean safeDirectory() throws IOException {
        return directory.getCanonicalFile().equals(new File(directory.getParentFile().getCanonicalFile(), directory.getName()));
    }

    boolean exists(String name) {
        File report = new File(directory, name);
        try {
            return isReportName(name) && safeDirectory() && report.isFile()
                    && report.getCanonicalFile().equals(new File(directory.getCanonicalFile(), name));
        } catch (IOException e) {
            return false;
        }
    }

    void publish(String name, long timestamp, String details) throws IOException {
        if (!isReportName(name) || !safeDirectory() || (!directory.isDirectory() && !directory.mkdirs())) {
            throw new IOException("Invalid exit report destination");
        }
        File report = new File(directory, name);
        File temp = File.createTempFile("report-", ".tmp", directory);
        try {
            try (FileOutputStream output = new FileOutputStream(temp)) {
                output.write(details.getBytes(StandardCharsets.UTF_8));
            }
            if (!temp.setLastModified(timestamp) || !temp.renameTo(report)) {
                throw new IOException("Cannot publish exit report");
            }
        } finally {
            temp.delete();
        }
    }

    void prune(long cutoff) {
        try {
            if (!directory.isDirectory() || !safeDirectory()) return;
            String[] names = directory.list((dir, name) -> isReportName(name));
            if (names == null) return;
            Arrays.sort(names, Comparator.reverseOrder());
            for (int i = 0; i < names.length; ++i) {
                if (i >= LIMIT || Long.parseLong(names[i].substring(5, 18)) < cutoff) {
                    new File(directory, names[i]).delete();
                }
            }
        } catch (IOException ignored) {
            // Never follow a changed or unreadable directory to perform cleanup.
        }
    }
}
