package com.godot.game;

import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;

/** Two observations of one Linux task. Process CPU would also count audio and worker threads. */
record GameThreadSample(long uptimeMs, char state, long ticks, long startTicks) {
    static GameThreadSample read(int tid, long now) {
        try (BufferedReader input = new BufferedReader(new FileReader("/proc/self/task/" + tid + "/stat"))) {
            return parse(input.readLine(), now);
        } catch (IOException | SecurityException unavailable) {
            return null;
        }
    }

    static GameThreadSample parse(String stat, long now) {
        // comm is parenthesized and can itself contain ')' and spaces. Start at field 3.
        int end = stat == null ? -1 : stat.lastIndexOf(") ");
        if (end < 0) return null;
        String[] fields = stat.substring(end + 2).split(" ", 21);
        if (fields.length < 20 || fields[0].length() != 1) return null;
        try {
            return new GameThreadSample(now, fields[0].charAt(0),
                    Long.parseLong(fields[11]) + Long.parseLong(fields[12]), Long.parseLong(fields[19]));
        } catch (NumberFormatException unavailable) {
            return null;
        }
    }

    void appendCpu(StringBuilder out, GameThreadSample earlier, long hz) {
        out.append("linux_state=").append(state).append('\n');
        if (earlier == null || hz <= 0 || earlier.startTicks != startTicks || ticks < earlier.ticks
                || uptimeMs <= earlier.uptimeMs) return;
        long interval = uptimeMs - earlier.uptimeMs;
        long percent = Math.round(100_000.0 * (ticks - earlier.ticks) / hz / interval);
        out.append("sample_window_ms=").append(interval).append(" render_cpu_percent_one_core=").append(percent)
                .append(" activity=").append(percent >= 80 ? "busy" : percent < 5 ? "little_cpu" : "mixed").append('\n');
    }

    static void append(StringBuilder out, Thread render, int tid, GameThreadSample earlier, long now) {
        out.append("render_tid=").append(tid).append('\n');
        GameThreadSample sample = read(tid, now);
        if (sample != null) sample.appendCpu(out, earlier, Os.sysconf(OsConstants._SC_CLK_TCK));
        else out.append("thread_cpu=unavailable\n");
        // ART frames stop at the JNI boundary. Do not signal, suspend or unwind a foreign VM thread.
        appendStack(out, "Godot render", render);
        appendStack(out, "Android UI", Looper.getMainLooper().getThread());
    }

    private static void appendStack(StringBuilder out, String role, Thread thread) {
        out.append("\n[").append(role).append(" / Java] state=").append(thread.getState()).append('\n');
        try {
            ExitReports.appendFrames(out, thread.getStackTrace());
        } catch (SecurityException unavailable) {
            out.append("stack=unavailable\n");
        }
    }
}
