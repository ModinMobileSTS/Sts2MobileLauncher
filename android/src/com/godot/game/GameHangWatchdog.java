package com.godot.game;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.SurfaceHolder;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Passive observation of the actual Godot render loop, independent of performance recording. */
final class GameHangWatchdog implements SurfaceHolder.Callback {
    private static final String TAG = "Sts2Hang";
    private static final long DAY = 86_400_000L;
    private static final long WARN_MS = 5_000;
    private static final long REPORT_MS = 10_000;
    private static final long LOADING_MS = 30_000;
    private static volatile GameHangWatchdog active;

    private final Context app;
    private final String launch;
    private final GameHangContext markers = new GameHangContext();
    private final ScheduledExecutorService worker;

    // UI-owned. Dropping the window excludes the entire pause, even between two polls.
    private SurfaceHolder holder;
    private boolean interactive, surfaceReady;
    private ScheduledFuture<?> task;
    private volatile Window window;

    // Single render-thread writer. No file access, allocation or locks on a normal frame.
    private Thread render;
    private int tid;
    private volatile String phase;
    private volatile long lastFrame = -1;

    GameHangWatchdog(Context app, String launch) {
        this(app, launch, Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, TAG);
            thread.setDaemon(true);
            return thread;
        }));
    }

    GameHangWatchdog(Context app, String launch, ScheduledExecutorService worker) {
        this.worker = worker;
        this.app = app;
        this.launch = launch;
        active = this; // Collect MOD identities during startup, but don't time it yet.
    }

    static void observeLog(String line) {
        GameHangWatchdog watch = active;
        if (watch != null) watch.markers.observe(line);
    }

    static void beginFrame() {
        GameHangWatchdog watch = active;
        if (watch == null) return;
        if (watch.render != Thread.currentThread()) {
            watch.render = Thread.currentThread();
            watch.tid = Process.myTid();
        }
        watch.phase = "godot_step";
        watch.lastFrame = SystemClock.uptimeMillis();
    }

    static void phase(String phase) {
        GameHangWatchdog watch = active;
        if (watch != null && watch.render == Thread.currentThread()) watch.phase = phase;
    }

    void start(SurfaceHolder surface, boolean focused) {
        holder = surface;
        if (holder != null) holder.addCallback(this);
        surfaceReady = holder == null || holder.getSurface().isValid();
        setInteractive(focused);
    }

    void setInteractive(boolean value) {
        interactive = value;
        updateWindow();
    }

    @Override public void surfaceCreated(SurfaceHolder surface) {
        surfaceReady = true;
        updateWindow();
    }

    @Override public void surfaceDestroyed(SurfaceHolder surface) {
        surfaceReady = false;
        updateWindow();
    }

    @Override public void surfaceChanged(SurfaceHolder surface, int format, int width, int height) {
        // Size changes alone do not indicate a pause.
    }

    private void updateWindow() {
        boolean observe = active == this && interactive && surfaceReady;
        if (observe == (window != null)) return;
        if (observe) {
            window = new Window();
            task = worker.scheduleWithFixedDelay(window, 1, 1, TimeUnit.SECONDS);
        } else {
            window = null;
            task.cancel(false);
        }
    }

    void close() {
        if (active == this) active = null;
        setInteractive(false);
        if (holder != null) holder.removeCallback(this);
        worker.shutdown();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("sts2_game_hangs", Context.MODE_PRIVATE);
    }

    static void newLaunch(Context context, boolean logging) {
        prefs(context).edit().remove("latest").apply();
        if (logging) ReportStore.HANG.prune(context.getFilesDir(), System.currentTimeMillis() - 7 * DAY);
    }

    static String latestForViewer(Context context, long now) {
        if (!ExitReports.enabled(context)) return null;
        String name = prefs(context).getString("latest", null);
        if (!ReportStore.HANG.isReportName(name)) return null;
        long age = now - Long.parseLong(name.substring(5, 18));
        if (age < 0 || age > DAY || !ReportStore.HANG.exists(context.getFilesDir(), name)) return null;
        return ReportStore.HANG.directoryName + "/" + name;
    }

    // Each foreground epoch owns its own samples. Only the background worker runs this code.
    private final class Window implements Runnable {
        private final long since = SystemClock.uptimeMillis();
        private long suspectFrame = -1;
        private GameThreadSample baseline;
        private long timestamp;
        private String name, snapshot;

        @Override public void run() {
            if (window != this || active != GameHangWatchdog.this) return;
            try {
                inspect();
            } catch (IOException | RuntimeException failure) {
                // A denied diagnostic or full disk must not escape to the app crash handler.
                Log.w(TAG, "Cannot record game progress: " + failure.getClass().getSimpleName());
            }
        }

        private void inspect() throws IOException {
            long frame = lastFrame;
            if (frame < 0) return;
            long now = SystemClock.uptimeMillis();
            long gap = now - Math.max(since, frame);
            if (suspectFrame >= 0 && frame != suspectFrame) {
                long duration = frame - Math.max(since, suspectFrame);
                suspectFrame = -1;
                try {
                    if (ExitReports.enabled(app)) {
                        Log.i(TAG, "Render frames resumed; observed_gap_ms=" + duration);
                        if (snapshot != null && ReportStore.HANG.exists(app.getFilesDir(), name)) {
                            ReportStore.HANG.publish(app.getFilesDir(), name, timestamp,
                                    snapshot + "\n[Recovery]\nframes_resumed=true observed_gap_ms=" + duration + "\n");
                        }
                    }
                } finally {
                    snapshot = name = null;
                    baseline = null;
                }
            }
            if (gap < WARN_MS || name != null || !ExitReports.enabled(app)) return;
            if (suspectFrame < 0) {
                suspectFrame = frame;
                baseline = GameThreadSample.read(tid, now);
                Log.w(TAG, "No new Godot frame for " + gap + "ms; phase=" + phase + " loading=" + markers.loading());
            }
            if (gap < (markers.loading() ? LOADING_MS : REPORT_MS)) return;
            timestamp = System.currentTimeMillis();
            name = "hang-" + timestamp + "-" + Process.myPid() + ".log";
            StringBuilder out = new StringBuilder(4096);
            out.append("STS2 foreground frame stall (not an exit or system ANR)\n")
                    .append("observed_at=").append(Instant.ofEpochMilli(timestamp)).append(" pid=").append(Process.myPid())
                    .append("\nno_new_frame_ms=").append(gap).append(" last_phase=").append(phase).append('\n');
            GameThreadSample.append(out, render, tid, baseline, now);
            out.append(markers.snapshot()).append("\n[Launch]\nlauncher=").append(BuildConfig.VERSION_NAME)
                    .append(" (").append(BuildConfig.VERSION_CODE).append(") android_api=").append(Build.VERSION.SDK_INT)
                    .append('\n').append(launch);
            if (window != this || active != GameHangWatchdog.this || lastFrame != frame || !ExitReports.enabled(app)) return;
            File root = app.getFilesDir();
            String evidence = out.toString();
            ReportStore.HANG.publish(root, name, timestamp, evidence);
            snapshot = evidence;
            prefs(app).edit().putString("latest", name).commit();
            ReportStore.HANG.prune(root, timestamp - 7 * DAY);
            Log.w(TAG, "Foreground stall recorded: " + name);
        }
    }
}
