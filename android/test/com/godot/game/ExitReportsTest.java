package com.godot.game;

import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static android.app.ApplicationExitInfo.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
public class ExitReportsTest {
    private static final long NOW = 1_790_000_000_000L;
    private static final String KEY = "sts2:123:1789999990000";
    private Context context;
    private SharedPreferences data;
    private File reports;

    @Before public void setup() {
        context = RuntimeEnvironment.getApplication();
        reports = new File(context.getFilesDir(), "exit-reports");
        data = context.getSharedPreferences("sts2_process_exits", Context.MODE_PRIVATE);
    }

    private ApplicationExitInfoBuilder record(int reason) {
        return ApplicationExitInfoBuilder.newBuilder().setProcessName(context.getPackageName()).setPid(123)
                .setTimestamp(NOW).setReason(reason).setStatus(6).setPss(755).setRss(920)
                .setDescription("account=secret");
    }

    private String onlyReport() throws IOException {
        File[] files = reports.listFiles();
        assertNotNull(files);
        assertEquals(1, files.length);
        return text(files[0]);
    }

    private static String text(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    @Test public void exitTimeMetadataSurvivesMissingTraceAndIsNotDuplicatedOrRecreatedAfterDeletion() throws Exception {
        data.edit().putString(KEY, "renderer=Vulkan\n").putString("current", "different-session").commit();
        ApplicationExitInfo nativeExit = record(REASON_CRASH_NATIVE).setProcessStateSummary(KEY.getBytes(StandardCharsets.US_ASCII)).build();
        List<ApplicationExitInfo> events = List.of(nativeExit,
                record(REASON_CRASH).setProcessName(context.getPackageName() + ":error_activity").build(),
                record(REASON_USER_REQUESTED).build(), record(REASON_PACKAGE_UPDATED).build(),
                record(REASON_EXIT_SELF).setStatus(0).build(), record(REASON_PERMISSION_CHANGE).build(),
                record(REASON_LOW_MEMORY).setProcessStateSummary("sts2:off".getBytes(StandardCharsets.US_ASCII)).build());
        ExitReports.History.importRecords(context, events, NOW, false);
        String text = onlyReport();
        assertTrue(text.contains("reason=native (5)"));
        assertTrue(text.contains("last_rss_kib=920"));
        assertTrue(text.contains("renderer=Vulkan"));
        assertTrue(text.contains("trace=unavailable"));
        assertFalse(text.contains("secret"));
        ExitReports.History.importRecords(context, events, NOW, true);
        assertEquals(text, onlyReport());
        assertTrue(reports.listFiles()[0].delete());
        ExitReports.History.importRecords(context, events, NOW, true);
        assertEquals(0, reports.listFiles().length);
    }

    @Test public void noAutomaticSharingOfStaleOrSupersededExitsOrWithLoggingOff() {
        long now = System.currentTimeMillis();
        data.edit().putString("latest", "exit-" + (now-5000) + "-123-native.log")
                .putLong("latest_time", now - 5000).putLong("launch_time", now-2000).commit();
        assertNull(ExitReports.latestForViewer(context));
        data.edit().remove("launch_time").putLong("latest_time", now - 2 * 86_400_000L).commit();
        assertNull(ExitReports.latestForViewer(context));
        data.edit().putLong("latest_time", now - 5000).commit();
        ExtraSettingsPreferences.setLogLevel(context, "off");
        assertNull(ExitReports.latestForViewer(context));
    }

    @Test public void processSummaryCannotMixDifferentPidOrReuseLaterSettings() throws Exception {
        data.edit().putString(KEY, "wrong-session").putString("previous", KEY).commit();
        var earlier = record(REASON_SIGNALED).setPid(123).setTimestamp(NOW-20000).build();
        var different = record(REASON_LOW_MEMORY).setPid(234).setProcessStateSummary(KEY.getBytes(StandardCharsets.US_ASCII)).build();
        ExitReports.History.importRecords(context, List.of(different, earlier), NOW, false);
        assertEquals(2, reports.listFiles().length);
        for (File file : reports.listFiles()) assertTrue(text(file).contains("context=unavailable"));
    }

    @Test public void runningGameExitKeepsSettingsButDoesNotAttachStartupLog() throws Exception {
        AndroidLaunchLog log = AndroidLaunchLog.begin(context.getFilesDir(), new File(context.getFilesDir(), "logs"));
        assertNotNull(log);
        ExitReports.History.mark(context, true, "game_launch", "renderer=vulkan\n", log);
        String key = data.getString("current", "");
        ExitReports.gameStarted(context);
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1));
        long timestamp = System.currentTimeMillis();
        var crash = record(REASON_CRASH_NATIVE).setPid(android.os.Process.myPid()).setTimestamp(timestamp)
                .setProcessStateSummary(key.getBytes(StandardCharsets.US_ASCII)).build();
        ExitReports.History.importRecords(context, List.of(crash), timestamp, false);
        assertTrue(onlyReport().contains("phase=game_running\n"));
        assertTrue(onlyReport().contains("renderer=vulkan\n"));
        assertNull(ExitReports.launchForReport(context, data.getString("latest", "")));
    }

    @Test public void attachmentRejectsReplacedLogsOtherSessionsAndLinkedDirectories() throws Exception {
        File root = context.getFilesDir();
        AndroidLaunchLog log = AndroidLaunchLog.begin(root, new File(root, "instances/chosen/logs"));
        assertNotNull(log);
        log.append("stage=godot_setup begin");
        long end = log.file().lastModified() + 10;
        assertNotNull(AndroidLaunchLog.read(root, log.relativePath(), log.offset(), log.startedAt(), end));
        assertNull(AndroidLaunchLog.read(root, log.relativePath(), log.offset(), log.startedAt() - 1, end));
        assertNull(AndroidLaunchLog.read(root, log.relativePath(), log.offset(), log.startedAt(), end - 20));
        Files.createSymbolicLink(new File(root, "instances/link").toPath(), new File(root, "instances/chosen").toPath());
        assertNull(AndroidLaunchLog.begin(root, new File(root, "instances/link/logs")));
        assertNull(AndroidLaunchLog.read(root, "instances/link/logs/android-launch.log", log.offset(), log.startedAt(), end));
        Files.write(log.file().toPath(), "unrelated data".repeat(10).getBytes(StandardCharsets.UTF_8));
        assertNull(AndroidLaunchLog.read(root, log.relativePath(), log.offset(), log.startedAt(), end));
    }

    @Test public void onlyTheCurrentUnseenAnrCanInterruptStartup() throws Exception {
        long now = System.currentTimeMillis();
        var first = record(REASON_ANR).setTimestamp(now - 8000).build();
        ExitReports.History.importRecords(context, List.of(first), now, false);
        var pending = ExitReports.pendingAnr(context);
        assertNotNull(pending);
        assertEquals(pending, ExitReports.pendingAnr(context)); // Re-check after an interrupted readiness callback.
        assertTrue(ExitReports.claimAnr(context, pending));
        assertFalse(ExitReports.claimAnr(context, pending));
        assertNull(ExitReports.pendingAnr(context));
        var next = record(REASON_ANR).setTimestamp(now - 3000).build();
        ExitReports.History.importRecords(context, List.of(next, first), now, false);
        var later = ExitReports.pendingAnr(context);
        assertNotNull(later);
        assertEquals(next.getTimestamp(), later.time());
        // Android can attach an earlier recovered ANR trace to a different exit reason.
        var other = record(REASON_LOW_MEMORY).setTimestamp(now - 1000).setTraceInputStream(new ByteArrayInputStream(
                "\"main\" prio=5 tid=1 Runnable\n  at android.os.Looper.loop(Looper.java:10)\n".getBytes(StandardCharsets.UTF_8))).build();
        ExitReports.History.importRecords(context, List.of(other, next, first), now, false);
        assertNull(ExitReports.pendingAnr(context));
        assertFalse(ExitReports.claimAnr(context, later));
    }

    @Test public void staleDisabledSupersededOrRemovedReportsDoNotInterruptStartup() throws Exception {
        long now = System.currentTimeMillis();
        ExitReports.History.importRecords(context, List.of(record(REASON_ANR).setTimestamp(now - 90_000_000).build()), now, false);
        assertNull(ExitReports.pendingAnr(context));
        ExitReports.History.importRecords(context, List.of(record(REASON_ANR).setTimestamp(now - 2000).build()), now, false);
        ExtraSettingsPreferences.setLogLevel(context, "off");
        assertNull(ExitReports.pendingAnr(context));
        ExtraSettingsPreferences.setLogLevel(context, "info");
        data.edit().putLong("launch_time", now - 1000).commit();
        assertNull(ExitReports.pendingAnr(context));
        data.edit().remove("launch_time").commit();
        File report = new File(reports, ExitReports.pendingAnr(context).name());
        Files.delete(report.toPath());
        assertNull(ExitReports.pendingAnr(context));
        Files.createSymbolicLink(report.toPath(), reports.listFiles()[0].toPath());
        assertNull(ExitReports.pendingAnr(context));
    }

    @Test public void malformedNativeInputKeepsMetadataAndDoesNotLoseEarlierExit() throws Exception {
        var broken = record(REASON_CRASH_NATIVE).setTraceInputStream(new ByteArrayInputStream(new byte[]{(byte)0xff})).build();
        var low = record(REASON_LOW_MEMORY).setTimestamp(NOW - 1).build();
        ExitReports.History.importRecords(context, List.of(broken, low), NOW, false);
        assertEquals(2, reports.listFiles().length);
        String latest = text(new File(reports, data.getString("latest", "")));
        assertTrue(latest.contains("reason=native"));
        assertTrue(latest.contains("trace=unavailable"));
    }

    @Test public void delayedAnrReplacesPlaceholderWithoutLeakingFullDump() throws Exception {
        var missing = record(REASON_ANR).build();
        ExitReports.History.importRecords(context, List.of(missing), NOW, false);
        assertTrue(onlyReport().contains("trace=unavailable"));
        var complete = record(REASON_ANR).setTraceInputStream(new ByteArrayInputStream((
                "----- pid 123 at 2026-01-01 00:00:00 -----\nCmd line: private\n\"main\" prio=5 tid=1 Native\n"
                        + "  at android.os.Looper.loop(Looper.java:10)\n\n----- end 123 -----\n").getBytes(StandardCharsets.UTF_8))).build();
        ExitReports.History.importRecords(context, List.of(complete), NOW, true);
        String text = onlyReport();
        assertTrue(text, text.contains("Looper.loop"));
        assertFalse(text.contains("private"));
    }

    @Test @Config(sdk=30) public void android11DoesNotTreatAnrDataAsNativeProtobuf() throws Exception {
        var event = record(REASON_CRASH_NATIVE).setTraceInputStream(new ByteArrayInputStream(new byte[]{1})).build();
        ExitReports.History.importRecords(context, List.of(event), NOW, false);
        assertTrue(onlyReport().contains("trace=native_requires_android_12"));
    }

    @Test public void rotationDoesNotTouchUnrelatedFilesOrResurrectPrunedRecords() throws Exception {
        assertTrue(reports.mkdir());
        File other = new File(reports, "keep.log");
        Files.write(other.toPath(), "keep".getBytes(StandardCharsets.UTF_8));
        List<ApplicationExitInfo> events = new ArrayList<>();
        for (int i = 0; i < 9; i++) events.add(record(REASON_SIGNALED).setTimestamp(NOW - i).build());
        ExitReports.History.importRecords(context, events, NOW, false);
        ExitReports.History.importRecords(context, events, NOW, true);
        assertEquals(6, reports.listFiles().length);
        assertTrue(new File(reports, "exit-" + NOW + "-123-signal.log").isFile());
        assertFalse(new File(reports, "exit-" + (NOW - 6) + "-123-signal.log").exists());
        ExitReports.History.importRecords(context, events, NOW + 8 * 86_400_000L, false);
        assertEquals("keep", onlyReport());
    }

    @Test public void refusesLinkedExitDirectory() throws Exception {
        File outside = new File(context.getCacheDir(), "not-logs");
        assertTrue(outside.mkdir());
        Files.createSymbolicLink(reports.toPath(), outside.toPath());
        ExitReports.History.importRecords(context, List.of(record(REASON_CRASH).build()), NOW, false);
        assertEquals(0, outside.listFiles().length);
    }

    @Test public void fatalJavaFramesSurviveCustomCrashScreenWithoutMessagesOrPaths() throws Exception {
        Throwable error = new IllegalStateException("Cookie: private", new IOException("secret"));
        error.setStackTrace(new StackTraceElement[]{new StackTraceElement("game.Launch", "run", "/secret/file", 12)});
        data.edit().putString(KEY, "phase=launcher\n").putString(KEY + ":java", ExitReports.javaStack(error)).commit();
        var exit = record(REASON_SIGNALED).setStatus(9).setProcessStateSummary(KEY.getBytes(StandardCharsets.US_ASCII)).build();
        ExitReports.History.importRecords(context, List.of(exit), NOW, false);
        String text = onlyReport();
        assertTrue(text.contains("game.Launch.run:12"));
        assertTrue(text.contains("Caused by: java.io.IOException"));
        assertFalse(text.contains("secret"));
        assertFalse(text.contains("Cookie:"));
    }
}
