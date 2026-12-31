package com.godot.game;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class,
        qualifiers = "en-rUS-w360dp-h720dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
public class LogViewerActivityTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private ActivityController<Viewer> controller;
    private Viewer activity;
    private MaterialToolbar toolbar;
    private View latest;
    private File sharedZip;

    // Stop each tree walk at its root. Direct probes and ZIP creation still use real files.
    private static final class PausedRoot extends File {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        Thread worker;

        PausedRoot(File dir) { super(dir.getPath()); }

        @Override public File[] listFiles() {
            worker = Thread.currentThread();
            reached.countDown();
            try {
                resume.await();
                return super.listFiles();
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    public static class Viewer extends LogViewerActivity {
        PausedRoot internal, external;
        @Override public File getFilesDir() { return internal == null ? super.getFilesDir() : internal; }
        @Override public File getExternalFilesDir(String type) { return external; }
    }

    @Before public void open() throws Exception {
        controller = Robolectric.buildActivity(Viewer.class);
        activity = controller.get();
        activity.setTheme(R.style.Theme_Sts2Tools);
        new FileProvider().attachInfo(activity, activity.getPackageManager().resolveContentProvider(
                BuildConfig.APPLICATION_ID + ".fileprovider", PackageManager.GET_META_DATA));
        activity.internal = new PausedRoot(temporary.newFolder("internal"));
        activity.external = new PausedRoot(temporary.newFolder("external"));
        log(activity.internal, "instances/a/logs/godot.log", 30);
        log(activity.internal, "instances/b/logs/godot.log", 10);
        log(activity.internal, "logs/sts2.log", 20);
        log(activity.external, "logs/sts2.log", 25);
        log(activity.internal, "other/godot.log", 40);
        log(activity.external, "logs/godot.2026.log", 50);
        controller.setup();
        toolbar = activity.findViewById(R.id.toolbar);
        latest = activity.findViewById(R.id.fab_share_all_logs);
        awaitScan(activity.internal);
    }

    @After public void close() {
        activity.internal.resume.countDown();
        activity.external.resume.countDown();
        controller.close();
    }

    @Test public void packagesBothLiveLogsBeforeTraversalAndReplacesOlderCandidateDuringScan() throws Exception {
        search("no matching rows");
        assertEquals(View.GONE, activity.findViewById(R.id.recycler_logs).getVisibility());
        assertEquals(Set.of("internal-files/instances/a/logs/godot.log", "external-files/logs/sts2.log"), share(latest));
        advanceScan();
        Set<String> newer = Set.of("internal-files/other/godot.log", "external-files/logs/sts2.log");
        assertEquals(newer, share(latest));
        finishScan();
        assertEquals(newer, share(latest));
    }

    @Test public void quickShareAddsOnlyTheRecentInternalExitEvenDuringScan() throws Exception {
        advanceScan();
        finishScan();
        long timestamp = System.currentTimeMillis() - 1000;
        String path = "exit-reports/exit-" + timestamp + "-1234-native.log";
        log(activity.external, path, 80);
        log(activity.internal, "exit-reports/exit-1700000005000-61-signal.log", 5);
        shadowOf(activity.getSystemService(ActivityManager.class)).addApplicationExitInfo(
                org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                        .setTimestamp(timestamp).setProcessName(activity.getPackageName())
                        .setPid(1234).setReason(ApplicationExitInfo.REASON_CRASH_NATIVE).build());
        activity.internal = new PausedRoot(activity.internal);
        activity.external = new PausedRoot(activity.external);
        assertTrue(toolbar.getMenu().performIdentifierAction(R.id.action_refresh_logs, 0));
        awaitScan(activity.internal);
        assertEquals(Set.of("internal-files/instances/a/logs/godot.log", "external-files/logs/sts2.log",
                "internal-files/" + path), share(latest));
        advanceScan();
        finishScan();
        assertEquals(Set.of("internal-files/other/godot.log", "external-files/logs/sts2.log",
                "internal-files/" + path), share(latest));
        assertEquals(View.VISIBLE, activity.findViewById(R.id.log_crash_banner).getVisibility());
    }

    @Test public void recentHangIsAvailableBeforeTraversalAlongsideAnExitButNeverReplacesTheCrashBanner() throws Exception {
        advanceScan();
        finishScan();
        long timestamp = System.currentTimeMillis() - 1000;
        String exit = "exit-reports/exit-" + timestamp + "-1234-native.log";
        shadowOf(activity.getSystemService(ActivityManager.class)).addApplicationExitInfo(
                org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                        .setTimestamp(timestamp).setProcessName(activity.getPackageName())
                        .setPid(1234).setReason(ApplicationExitInfo.REASON_CRASH_NATIVE).build());
        var clock = new GameHangWatchdogTest.Clock();
        GameHangWatchdog watch = new GameHangWatchdog(activity, "managed_runtime=mono\n", clock);
        try {
            watch.start(null, true);
            PerformanceRecorder.beginFrame();
            clock.advance(11000);
        } finally {
            watch.close();
        }
        String hang = GameHangWatchdog.latestForViewer(activity, System.currentTimeMillis());
        assertNotNull(hang);
        log(activity.external, hang, 75);
        activity.internal = new PausedRoot(activity.internal);
        activity.external = new PausedRoot(activity.external);
        assertTrue(toolbar.getMenu().performIdentifierAction(R.id.action_refresh_logs, 0));
        awaitScan(activity.internal);
        assertEquals(Set.of("internal-files/instances/a/logs/godot.log", "external-files/logs/sts2.log",
                "internal-files/" + exit, "internal-files/" + hang), share(latest));
        assertEquals(Set.of("internal-files/" + exit), share(activity.findViewById(R.id.log_crash_banner_action)));
        advanceScan();
        finishScan();
        search("hang-");
        assertTrue(firstRow().performLongClick());
        assertEquals(Set.of("internal-files/" + hang), shareSelected());
        Files.delete(new File(activity.internal, hang).toPath());
        Files.createSymbolicLink(new File(activity.internal, hang).toPath(), new File(activity.external, hang).toPath());
        assertNull(GameHangWatchdog.latestForViewer(activity, System.currentTimeMillis()));
    }

    @Test public void interruptedStartupIncludesOnlyThatLaunchEvenWithoutRuntimeLogs() throws Exception {
        advanceScan();
        finishScan();
        for (String path : new String[]{"instances/a/logs/godot.log", "instances/b/logs/godot.log", "logs/sts2.log", "other/godot.log"}) {
            Files.delete(new File(activity.internal, path).toPath());
        }
        Files.delete(new File(activity.external, "logs/sts2.log").toPath());
        String relative = "instances/b/logs/android-launch.log";
        log(activity.internal, relative, 10); // historical bytes before the new launch
        AndroidLaunchLog log = AndroidLaunchLog.begin(activity.internal, new File(activity.internal, "instances/b/logs"));
        assertNotNull(log);
        ExitReports.History.mark(activity, true, "game_launch", "renderer=opengl_es3\n", log);
        log.append("stage=pck_mount begin");
        log(activity.internal, "instances/a/logs/android-launch.log", 20);
        log(activity.external, relative, 30);
        String key = activity.getSharedPreferences("sts2_process_exits", 0).getString("current", "");
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
        long timestamp = System.currentTimeMillis();
        assertTrue(log.file().setLastModified(timestamp));
        int pid = android.os.Process.myPid();
        String report = "exit-" + timestamp + "-" + pid + "-anr.log";
        shadowOf(activity.getSystemService(ActivityManager.class)).addApplicationExitInfo(
                org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                        .setTimestamp(timestamp).setProcessName(activity.getPackageName()).setPid(pid)
                        .setProcessStateSummary(key.getBytes(StandardCharsets.US_ASCII))
                        .setReason(ApplicationExitInfo.REASON_ANR).build());
        activity.internal = new PausedRoot(activity.internal);
        activity.external = new PausedRoot(activity.external);
        assertTrue(toolbar.getMenu().performIdentifierAction(R.id.action_refresh_logs, 0));
        awaitScan(activity.internal);
        String reportEntry = "internal-files/exit-reports/" + report;
        String launchEntry = "internal-files/" + relative;
        Set<String> expected = Set.of(reportEntry, launchEntry);
        assertEquals(expected, share(latest));
        try (ZipFile zip = new ZipFile(sharedZip)) {
            String section = new String(zip.getInputStream(zip.getEntry(launchEntry)).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(section.contains("stage=pck_mount begin"));
            assertFalse(section.contains(relative));
        }
        assertEquals(expected, share(activity.findViewById(R.id.log_crash_banner_action)));
        advanceScan();
        finishScan();
        search(report);
        assertTrue(firstRow().performLongClick());
        assertEquals(Set.of(reportEntry), shareSelected());
        activity.getOnBackPressedDispatcher().onBackPressed();
        Files.delete(log.file().toPath());
        Files.createSymbolicLink(log.file().toPath(), new File(activity.external, relative).toPath());
        assertEquals(Set.of(reportEntry), share(latest));
    }

    @Test public void longPressKeepsTheSameFileThroughReorderingAndCompletion() throws Exception {
        assertTrue(firstRow().performLongClick());
        assertSelected(1);
        advanceScan();
        assertSelected(1);
        assertEquals(Set.of("internal-files/instances/a/logs/godot.log"), shareSelected());
        finishScan();
        assertSelected(1);
        assertEquals(Set.of("internal-files/instances/a/logs/godot.log"), shareSelected());
        activity.getOnBackPressedDispatcher().onBackPressed();
        assertEquals(View.VISIBLE, latest.getVisibility());
    }

    @Test public void selectAllFollowsOnlyMatchingResultsAndSharesTheCurrentSnapshot() throws Exception {
        search("godot");
        assertTrue(firstRow().performLongClick());
        assertTrue(toolbar.getMenu().performIdentifierAction(R.id.action_select_all, 0));
        assertSelected(2);
        assertEquals(Set.of("internal-files/instances/a/logs/godot.log", "internal-files/instances/b/logs/godot.log"),
                shareSelected());
        advanceScan();
        assertSelected(3);
        finishScan();
        assertSelected(4);
        assertEquals(Set.of("internal-files/instances/a/logs/godot.log", "internal-files/instances/b/logs/godot.log",
                "internal-files/other/godot.log", "external-files/logs/godot.2026.log"), shareSelected());
        search("sts2");
        assertEquals(View.GONE, activity.findViewById(R.id.selection_actions_bar).getVisibility());
        assertEquals(View.VISIBLE, latest.getVisibility());
    }

    @Test public void deselectingStopsAutoSelectionAndLeavingSelectionRestoresScanStatus() throws Exception {
        assertTrue(firstRow().performLongClick());
        assertTrue(toolbar.getMenu().performIdentifierAction(R.id.action_select_all, 0));
        assertSelected(4);
        firstRow().performClick();
        advanceScan();
        assertSelected(3);
        assertEquals(Set.of("internal-files/instances/b/logs/godot.log", "internal-files/logs/sts2.log",
                "external-files/logs/sts2.log"), shareSelected());
        activity.getOnBackPressedDispatcher().onBackPressed();
        assertEquals(activity.getString(R.string.log_viewer_status_loading), toolbar.getSubtitle());
        assertEquals(View.VISIBLE, latest.getVisibility());
        assertFalse(toolbar.getMenu().findItem(R.id.action_refresh_logs).isEnabled());
    }

    private void log(File root, String path, int seconds) throws Exception {
        File file = new File(root, path);
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), path.getBytes(StandardCharsets.UTF_8));
        assertTrue(file.setLastModified(1_700_000_000_000L + seconds * 1000L));
    }

    private void awaitScan(PausedRoot root) throws Exception {
        assertTrue(root.reached.await(5, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
        assertEquals(View.VISIBLE, activity.findViewById(R.id.progress_log_scan_bar).getVisibility());
    }

    private void advanceScan() throws Exception {
        activity.internal.resume.countDown();
        awaitScan(activity.external);
    }

    private void finishScan() throws Exception {
        activity.external.resume.countDown();
        activity.external.worker.join(5000);
        assertFalse(activity.external.worker.isAlive());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
        assertEquals(View.GONE, activity.findViewById(R.id.progress_log_scan_bar).getVisibility());
    }

    private void search(String query) {
        activity.<TextView>findViewById(R.id.search_logs_input).setText(query);
    }

    private View firstRow() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32));
        RecyclerView list = activity.findViewById(R.id.recycler_logs);
        return list.findViewHolderForAdapterPosition(1).itemView; // after the date header
    }

    private void assertSelected(int count) {
        assertEquals(activity.getString(R.string.log_viewer_selection_title, count), toolbar.getTitle());
        assertEquals(View.VISIBLE, activity.findViewById(R.id.selection_actions_bar).getVisibility());
        assertEquals(View.GONE, latest.getVisibility());
    }

    private Set<String> shareSelected() throws Exception {
        return share(activity.findViewById(R.id.selection_share_logs));
    }

    private Set<String> share(View button) throws Exception {
        assertTrue(button.isShown());
        assertTrue(button.performClick());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Intent chooser;
        do {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
            chooser = shadowOf(activity).getNextStartedActivity();
            if (chooser != null) break;
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        assertNotNull("Share must not wait for the tree walk", chooser);
        assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
        Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
        Uri uri = send.getParcelableExtra(Intent.EXTRA_STREAM);
        sharedZip = new File(activity.getCacheDir(), "shared/" + uri.getLastPathSegment());
        try (ZipFile zip = new ZipFile(sharedZip)) {
            return zip.stream().map(ZipEntry::getName).collect(Collectors.toSet());
        }
    }
}
