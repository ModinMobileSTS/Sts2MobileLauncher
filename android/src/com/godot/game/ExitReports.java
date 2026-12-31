package com.godot.game;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;

/** Recover system diagnostics from the next process, never in a native signal handler. */
final class ExitReports {
    private static final String TAG = "Sts2Exit";
    private static final String PREFS = "sts2_process_exits";
    private static final String OFF = "sts2:off";
    private static final long DAY = 86_400_000L;
    private static final long START = System.currentTimeMillis();
    private static final String SESSION = "sts2:" + Process.myPid() + ":" + START;
    private static volatile FutureTask<Void> collection;

    private ExitReports() {}

    static void start(Application app) {
        if (Build.VERSION.SDK_INT < 30 || !app.getPackageName().equals(Application.getProcessName())) return;
        // The existing crash UI terminates the VM after displaying a Java exception. Android
        // may therefore report a signal, not REASON_CRASH. Preserve just the stack, never messages.
        Thread.UncaughtExceptionHandler handler = Thread.getDefaultUncaughtExceptionHandler();
        if (handler != null) {
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                try {
                    if (!(error instanceof OutOfMemoryError) && enabled(app)) {
                        prefs(app).edit().putString(SESSION + ":java", javaStack(error)).commit();
                    }
                } catch (RuntimeException failure) {
                    warn(failure);
                } finally {
                    handler.uncaughtException(thread, error);
                }
            });
        }
        FutureTask<Void> task = new FutureTask<>(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            History.collect(app, false);
            return null;
        });
        collection = task;
        new Thread(task, "Sts2ExitReports").start();
    }

    static String javaStack(Throwable failure) {
        StringBuilder frames = new StringBuilder("\n[Uncaught Java exception]\n");
        for (int depth = 0; failure != null && depth < 6; depth++, failure = failure.getCause()) {
            if (depth != 0) frames.append("Caused by: ");
            frames.append(failure.getClass().getName()).append('\n');
            appendFrames(frames, failure.getStackTrace());
        }
        return frames.toString();
    }

    static void appendFrames(StringBuilder frames, StackTraceElement[] stack) {
        int count = 0;
        for (StackTraceElement frame : stack) {
            if (++count > 64 || frames.length() > 24576) break;
            String symbol = frame.getClassName() + "." + frame.getMethodName();
            if (symbol.length() <= 280 && symbol.matches("[a-zA-Z0-9_.$<>-]+")) {
                frames.append("    at ").append(symbol).append(":").append(frame.getLineNumber()).append('\n');
            }
        }
    }

    // Called from the existing preparation worker, after settings and the bundled pack are resolved.
    static String preparing(Context context, LaunchProfileManager profiles, ExtraSettingsRepository repository, AndroidLaunchLog log) {
        String details = "";
        try {
            boolean enabled = enabled(context);
            GameHangWatchdog.newLaunch(context, enabled);
            if (enabled) details = ExitLaunchContext.capture(context, profiles, repository);
            if (Build.VERSION.SDK_INT >= 30 && collection != null) {
                History.mark(context, enabled, "game_launch", details, log);
            }
        } catch (RuntimeException failure) {
            warn(failure);
        }
        return details;
    }

    static void gameStarted(Context context) {
        if (Build.VERSION.SDK_INT < 30) return;
        SharedPreferences data = prefs(context);
        String snapshot = data.getString(SESSION, "");
        if (snapshot.startsWith("phase=game_launch\n")) {
            data.edit().putString(SESSION, "phase=game_running" + snapshot.substring(snapshot.indexOf('\n'))).apply();
        }
    }

    // Only automatic ZIP actions request this, and only for an included internal report.
    static AndroidLaunchLog.Attachment launchForReport(Context context, String name) {
        if (!enabled(context)) return null;
        SharedPreferences data = prefs(context);
        if (!name.equals(recentName(data)) || !data.getBoolean("latest_launch", false)) return null;
        return AndroidLaunchLog.read(context.getFilesDir(), data.getString("launch_log", ""),
                data.getLong("launch_offset", -1), data.getLong("launch_time", 0), data.getLong("latest_time", 0));
    }

    private static String recentName(SharedPreferences data) {
        long time = data.getLong("latest_time", 0);
        long age = System.currentTimeMillis() - time;
        if (time <= data.getLong("launch_time", 0) || age < 0 || age > DAY) return null;
        String name = data.getString("latest", null);
        return ReportStore.EXIT.isReportName(name) ? name : null;
    }

    // Both callers are workers. Never wait for Android's exit history on the UI thread.
    private static String latest(Context context, boolean viewer) {
        if (Build.VERSION.SDK_INT < 30) return null;
        try {
            if (!enabled(context)) return null;
            FutureTask<Void> task = collection;
            if (task != null) task.get();
            // Android may publish the trace after the first exit record. Only explicit
            // log actions should retry it, not each launcher readiness check.
            if (viewer) History.collect(context, true);
            return recentName(prefs(context));
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | RuntimeException failure) {
            warn(failure);
        }
        return null;
    }

    static String latestForViewer(Context context) {
        String name = latest(context, true);
        return name == null ? null : ReportStore.EXIT.directoryName + "/" + name;
    }

    record Anr(String name, long time, boolean startup) {}

    static boolean missingTrace(Context context, String name) {
        return name.equals(prefs(context).getString("pending", null));
    }

    static Anr pendingAnr(Context context) {
        String name = latest(context, false);
        // A non-ANR exit may include an earlier ANR trace. Only the exit reason counts.
        if (name == null || !name.endsWith("-anr.log")) return null;
        SharedPreferences data = prefs(context);
        if (name.equals(data.getString("anr_shown", null)) || !ReportStore.EXIT.exists(context.getFilesDir(), name)) return null;
        return new Anr(name, data.getLong("latest_time", 0), data.getBoolean("latest_launch", false));
    }

    // Claim on the foreground callback, never from a cancelled readiness worker.
    static boolean claimAnr(Context context, Anr anr) {
        SharedPreferences data = prefs(context);
        if (!enabled(context) || !anr.name.equals(recentName(data)) || anr.name.equals(data.getString("anr_shown", null))) return false;
        data.edit().putString("anr_shown", anr.name).apply();
        return true;
    }

    static boolean enabled(Context context) {
        return !ExtraSettingsRepository.LOG_LEVEL_OFF.equals(ExtraSettingsRepository.normalizeLogLevel(
                ExtraSettingsPreferences.getLogLevel(context, ExtraSettingsRepository.LOG_LEVEL_INFO)));
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void warn(Exception e) {
        Log.w(TAG, "Exit diagnostics unavailable: " + e.getClass().getSimpleName());
    }

    // Keep all references to the API 30 type off the pre-R startup path.
    @RequiresApi(30)
    static final class History {
        private static final int HISTORY_LIMIT = 32;
        private static boolean preparing;

        static synchronized void mark(Context context, boolean enabled, String phase, String game, AndroidLaunchLog log) {
            if (phase.equals("launcher") && preparing) return;
            SharedPreferences data = prefs(context);
            SharedPreferences.Editor editor = data.edit();
            if (phase.equals("game_launch")) {
                preparing = true;
                boolean attach = enabled && log != null;
                editor.putLong("launch_time", attach ? log.startedAt() : System.currentTimeMillis())
                        .putString("launch_session", attach ? SESSION : null)
                        .putString("launch_log", attach ? log.relativePath() : null)
                        .putLong("launch_offset", attach ? log.offset() : -1)
                        .remove("latest_launch");
            }
            // Only a short lookup key goes into the system's 128-byte process summary. Keep
            // the actual settings local and never substitute the configuration after restart.
            if (enabled) {
                String snapshot = "phase=" + phase + "\nprocess_started_ms=" + START
                        + "\nlauncher=" + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") "
                        + BuildConfig.FLAVOR + "/" + BuildConfig.BUILD_TYPE + "\n" + game;
                editor.putString(SESSION, snapshot);
            } else {
                editor.remove(SESSION);
            }
            String previous = data.getString("current", "");
            if (!SESSION.equals(previous)) {
                String older = data.getString("previous", "");
                if (!older.isEmpty()) editor.remove(older).remove(older + ":java");
                editor.putString("previous", previous).putString("current", SESSION);
            }
            editor.commit();
            context.getSystemService(ActivityManager.class).setProcessStateSummary(
                    (enabled ? SESSION : OFF).getBytes(StandardCharsets.US_ASCII));
        }

        static void collect(Context context, boolean viewer) {
            try {
                boolean enabled = enabled(context);
                if (!viewer) {
                    try {
                        mark(context, enabled, "launcher", "", null);
                    } catch (RuntimeException failure) {
                        warn(failure); // OEM rate limits for summary updates do not preclude history access.
                    }
                }
                if (!enabled) return;
                ActivityManager manager = context.getSystemService(ActivityManager.class);
                List<ApplicationExitInfo> records = manager.getHistoricalProcessExitReasons(
                        context.getPackageName(), 0, HISTORY_LIMIT);
                importRecords(context, records, System.currentTimeMillis(), viewer);
            } catch (RuntimeException failure) {
                warn(failure);
            }
        }

        static synchronized void importRecords(Context context, List<ApplicationExitInfo> records, long now, boolean viewer) {
            SharedPreferences data = prefs(context);
            Set<String> seen = data.getStringSet("seen", java.util.Collections.emptySet());
            Set<String> processed = new HashSet<>();
            String pending = data.getString("pending", "");
            String latest = data.getString("latest", "");
            long newest = data.getLong("latest_time", 0);
            boolean latestLaunch = data.getBoolean("latest_launch", false);
            File root = context.getFilesDir();
            int count = 0;
            for (ApplicationExitInfo info : records) {
                if (Thread.currentThread().isInterrupted()) return;
                if (!context.getPackageName().equals(info.getProcessName())) continue;
                long time = info.getTimestamp();
                if (time < now - 7 * DAY || time > now) continue;
                String kind = reason(info.getReason(), info.getStatus());
                if (kind == null) continue;
                String name = "exit-" + time + "-" + info.getPid() + "-" + kind + ".log";
                byte[] summary = info.getProcessStateSummary();
                String key = summary == null ? "" : new String(summary, StandardCharsets.US_ASCII);
                if (OFF.equals(key)) continue;
                processed.add(name);
                // History is newest-first. Remember older IDs too so pruning or user deletion
                // cannot bring them back at the next launch.
                if (++count > ReportStore.LIMIT) continue;
                boolean retry = viewer && name.equals(pending) && ReportStore.EXIT.exists(root, name);
                if (seen.contains(name) && !retry) continue;
                // Some ROMs create a separate native tombstone record without the app summary.
                // Only use our immediately previous session if its PID and time interval agree.
                if (key.isEmpty() && time <= START) key = data.getString("previous", "");
                String prefix = "sts2:" + info.getPid() + ":";
                String snapshot = null;
                if (key.startsWith(prefix) && key.substring(prefix.length()).matches("[0-9]{13}")
                        && time >= Long.parseLong(key.substring(prefix.length()))) {
                    snapshot = data.getString(key, null);
                    if (snapshot == null && key.equals(data.getString("previous", ""))) continue; // logging off
                    if (snapshot != null) snapshot += data.getString(key + ":java", "");
                }
                String trace = trace(info);
                boolean missing = trace.startsWith("trace=unavailable");
                if (retry && missing) continue;
                try {
                    ReportStore.EXIT.publish(root, name, time, report(info, kind, snapshot, trace));
                } catch (IOException failure) {
                    processed.remove(name);
                    warn(failure);
                    continue;
                }
                if (time >= newest) {
                    newest = time;
                    latest = name;
                    latestLaunch = snapshot != null && snapshot.startsWith("phase=game_launch\n")
                            && key.equals(data.getString("launch_session", null));
                    pending = missing ? name : "";
                }
            }
            ReportStore.EXIT.prune(root, now - 7 * DAY);
            if (!processed.equals(seen) || !pending.equals(data.getString("pending", ""))
                    || !latest.equals(data.getString("latest", ""))) {
                data.edit().putStringSet("seen", processed).putString("latest", latest)
                        .putLong("latest_time", newest).putString("pending", pending)
                        .putBoolean("latest_launch", latestLaunch).commit();
            }
        }

        private static String reason(int reason, int status) {
            return switch (reason) {
                case ApplicationExitInfo.REASON_CRASH_NATIVE -> "native";
                case ApplicationExitInfo.REASON_CRASH -> "java";
                case ApplicationExitInfo.REASON_ANR -> "anr";
                case ApplicationExitInfo.REASON_SIGNALED -> "signal";
                case ApplicationExitInfo.REASON_LOW_MEMORY -> "low-memory";
                case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "resource-limit";
                case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization";
                case ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency";
                case ApplicationExitInfo.REASON_FREEZER -> "freezer";
                case ApplicationExitInfo.REASON_EXIT_SELF -> status == 0 ? null : "exit-code";
                case ApplicationExitInfo.REASON_UNKNOWN -> "unknown";
                case ApplicationExitInfo.REASON_OTHER -> "other";
                case ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED,
                        ApplicationExitInfo.REASON_PERMISSION_CHANGE, ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
                        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> null;
                default -> "system"; // Preserve new platform codes without guessing their meaning.
            };
        }

        private static String trace(ApplicationExitInfo info) {
            boolean nativeCrash = info.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE;
            if (nativeCrash && Build.VERSION.SDK_INT < 31) return "trace=native_requires_android_12\n";
            // A recovered ANR can be attached to a later non-ANR exit. Do not change the exit reason.
            boolean anr = info.getReason() == ApplicationExitInfo.REASON_ANR;
            try (InputStream input = info.getTraceInputStream()) {
                if (input == null) return nativeCrash || anr ? "trace=unavailable (not retained by Android)\n" : "";
                String text = nativeCrash ? ExitTrace.nativeCrash(input, info.getPid()) : ExitTrace.anr(input);
                if (text.isEmpty()) return "trace=unavailable (no readable frames)\n";
                return nativeCrash || anr ? text : "Earlier ANR trace (not necessarily the cause of exit):\n" + text;
            } catch (IOException | RuntimeException failure) {
                return "trace=unavailable (" + failure.getClass().getSimpleName() + ")\n";
            }
        }

        private static String report(ApplicationExitInfo info, String kind, String snapshot, String trace) {
            return "STS2 Android process exit\nreason=" + kind + " (" + info.getReason() + ")"
                    + "\nexit_time=" + java.time.Instant.ofEpochMilli(info.getTimestamp())
                    + "\npid=" + info.getPid() + " status=" + info.getStatus()
                    + " importance=" + info.getImportance() + "\nlast_pss_kib=" + info.getPss()
                    + " last_rss_kib=" + info.getRss()
                    + (trace.isEmpty() ? "" : "\n\n[System trace]\n" + trace)
                    + "\n\n[Exiting process]\n" + (snapshot == null ? "context=unavailable\n" : snapshot)
                    + "\n[Device at collection]\nmodel=" + Build.MANUFACTURER + " " + Build.MODEL
                    + "\nandroid=" + Build.VERSION.RELEASE + " API " + Build.VERSION.SDK_INT
                    + "\nabi=" + Arrays.toString(Build.SUPPORTED_ABIS) + "\n";
        }
    }
}
