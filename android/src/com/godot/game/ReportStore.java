package com.godot.game;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.regex.Pattern;

/** Independently bounded, human-readable diagnostics. Never publish a partial snapshot. */
enum ReportStore {
    EXIT("exit", "-[a-z-]+"), HANG("hang", "");

    static final int LIMIT = 5;
    final String directoryName;
    private final Pattern filename;

    ReportStore(String kind, String suffix) {
        directoryName = kind + "-reports";
        filename = Pattern.compile(kind + "-[0-9]{13}-[0-9]{1,10}" + suffix + "\\.log");
    }

    boolean isReportName(String name) {
        return name != null && filename.matcher(name).matches();
    }

    boolean isReport(String path) {
        return path.startsWith(directoryName + "/") && isReportName(path.substring(directoryName.length() + 1));
    }

    boolean matches(File root, File file) {
        return isReportName(file.getName()) && new File(root, directoryName).equals(file.getParentFile());
    }

    private static boolean safeDirectory(File directory) throws IOException {
        return directory.getCanonicalFile().equals(new File(directory.getParentFile().getCanonicalFile(), directory.getName()));
    }

    boolean exists(File root, String name) {
        File directory = new File(root, directoryName);
        File report = new File(directory, name);
        try {
            return isReportName(name) && safeDirectory(directory) && report.isFile()
                    && report.getCanonicalFile().equals(new File(directory.getCanonicalFile(), name));
        } catch (IOException e) {
            return false;
        }
    }

    void publish(File root, String name, long timestamp, String details) throws IOException {
        File directory = new File(root, directoryName);
        if (!isReportName(name) || !safeDirectory(directory) || (!directory.isDirectory() && !directory.mkdirs())) {
            throw new IOException("Invalid report destination");
        }
        File report = new File(directory, name);
        if (!report.getCanonicalFile().equals(new File(directory.getCanonicalFile(), name))) {
            throw new IOException("Invalid report path");
        }
        File temp = File.createTempFile("report-", ".tmp", directory);
        try {
            try (FileOutputStream output = new FileOutputStream(temp)) {
                output.write(details.getBytes(StandardCharsets.UTF_8));
            }
            if (!temp.setLastModified(timestamp) || !temp.renameTo(report)) {
                throw new IOException("Cannot publish report");
            }
        } finally {
            temp.delete();
        }
    }

    void prune(File root, long cutoff) {
        File directory = new File(root, directoryName);
        try {
            if (!directory.isDirectory() || !safeDirectory(directory)) return;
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
