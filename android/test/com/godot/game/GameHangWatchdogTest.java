package com.godot.game;

import android.app.Application;
import android.content.Context;
import android.opengl.EGL14;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowSystemClock;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class GameHangWatchdogTest {
    // Drive the worker from the same virtual clock as the renderer. Keep cancelled callbacks
    // available to simulate a poll already dequeued during focus loss.
    static final class Clock extends ScheduledThreadPoolExecutor {
        Runnable poll;
        Clock() { super(1); }
        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initial, long delay, TimeUnit unit) {
            poll = task;
            return super.scheduleWithFixedDelay(task, 1, 1, TimeUnit.DAYS);
        }
        void advance(int millis) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(millis));
            poll.run();
        }
    }

    private Context context;
    private final Clock clock = new Clock();
    private GameHangWatchdog watch;

    @Before public void setup() {
        context = RuntimeEnvironment.getApplication();
        ExtraSettingsPreferences.setLogLevel(context, "info");
        GameHangWatchdog.newLaunch(context, true);
        watch = new GameHangWatchdog(context, "managed_runtime=coreclr\n", clock);
        watch.start(null, true);
    }

    @After public void close() { watch.close(); }

    private String latest() { return GameHangWatchdog.latestForViewer(context, System.currentTimeMillis()); }

    private String read(String path) throws IOException {
        return new String(Files.readAllBytes(new File(context.getFilesDir(), path).toPath()), StandardCharsets.UTF_8);
    }

    @Test public void recordsWhileRenderIsBlockedWithoutInterruptingItThenNotesRecovery() throws Exception {
        GameHangWatchdog.observeLog("I DOTNET [STS2Mobile] [ModLoad] {\"id\":\"RelicRetinue\",\"version\":\"0.5.3\",\"state\":\"Loaded\",\"registered\":true,\"path\":\"secret\"}");
        GameHangWatchdog.observeLog("I DOTNET [STS2Mobile] [ModLoad] {\"id\":\"NotActive\",\"version\":null,\"state\":\"Disabled\",\"registered\":false,\"errors\":0}");
        GameHangWatchdog.observeLog("I godot [INFO] Creating NCombatRoom with mode=ActiveCombat encounter=THINGS_HUMAN_FACE_TOWER_BOSS_ENCOUNTER.");
        GameHangWatchdog.observeLog("I godot [INFO] [RelicRetinue] 预加载用了36毫秒 secret");
        GameHangWatchdog.observeLog("I godot [INFO] [untrusted] secret");
        CountDownLatch started = new CountDownLatch(1), resume = new CountDownLatch(1), recovered = new CountDownLatch(1);
        Thread render = new Thread(() -> {
            PerformanceRecorder.beginFrame();
            started.countDown();
            try {
                resume.await();
                PerformanceRecorder.afterVulkanStep();
                PerformanceRecorder.beginFrame();
                recovered.countDown();
            } catch (InterruptedException unexpected) {
                Thread.currentThread().interrupt();
            }
        });
        render.start();
        String path;
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS));
            clock.advance(5000);
            clock.advance(4999);
            assertNull(latest());
            clock.advance(1);
            path = latest();
            assertNotNull(path);
            String report = read(path);
            assertTrue(report.contains("last_phase=godot_step"));
            assertTrue(report.contains("encounter=THINGS_HUMAN_FACE_TOWER_BOSS_ENCOUNTER"));
            assertTrue(report.contains("last_loaded_mod_tag=RelicRetinue"));
            assertTrue(report.contains("mod=RelicRetinue version=0.5.3"));
            assertTrue(report.contains("managed_runtime=coreclr"));
            assertTrue(report.contains("CountDownLatch.await"));
            assertFalse(report.contains("secret") || report.contains("NotActive") || report.contains("frames_resumed"));
            clock.advance(45000);
            assertEquals(path, latest());
            assertEquals(report, read(path));
            assertTrue(render.isAlive());
            assertFalse(render.isInterrupted());
        } finally {
            resume.countDown();
            render.join(3000);
        }
        assertEquals(0, recovered.getCount());
        clock.advance(500);
        assertTrue(read(path).contains("frames_resumed=true observed_gap_ms=55000"));
        PerformanceRecorder.beginFrame();
        PerformanceRecorder.beforeSwap();
        clock.advance(10000);
        assertNotEquals(path, latest());
        assertTrue(read(latest()).contains("last_phase=egl_swap"));
        PerformanceRecorder.afterSwap(EGL14.EGL_SUCCESS);
    }

    @Test public void pauseFocusSurfaceAndActivityHandoffCancelStalePolls() {
        clock.advance(60000); // No render thread observed yet.
        assertNull(latest());
        PerformanceRecorder.beginFrame();
        clock.advance(6000);
        Runnable first = clock.poll;
        watch.setInteractive(false);
        clock.advance(60000);
        watch.setInteractive(true);
        first.run();
        clock.advance(9900);
        assertNull(latest());
        watch.surfaceDestroyed(null);
        clock.advance(30000);
        watch.surfaceCreated(null);
        clock.advance(9000);
        assertNull(latest());
        watch.close();
        clock.advance(60000);
        assertNull(latest());
    }

    @Test public void progressAndLoadingDoNotProduceSpuriousReportsButLoadingCannotHideAStall() throws Exception {
        for (int i = 0; i < 4; i++) {
            PerformanceRecorder.beginFrame();
            PerformanceRecorder.afterVulkanStep();
            clock.advance(4000);
        }
        GameHangWatchdog.observeLog("I godot [INFO] Preloading 'Combat Room' assets... count=26 vfx=0");
        PerformanceRecorder.beginFrame();
        clock.advance(18000);
        assertNull(latest());
        PerformanceRecorder.beginFrame();
        clock.advance(5000);
        clock.advance(25000);
        assertTrue(read(latest()).contains("loading=true"));
        GameHangWatchdog.newLaunch(context, true);
        assertNull(latest());
    }

    @Test public void disabledLogsNeverWriteOrAutoAttachAndOldHangsStayManualOnly() {
        PerformanceRecorder.beginFrame();
        clock.advance(5000);
        ExtraSettingsPreferences.setLogLevel(context, "off");
        clock.advance(10000);
        ExtraSettingsPreferences.setLogLevel(context, "info");
        assertNull(latest());
        PerformanceRecorder.beginFrame();
        clock.advance(10000);
        String path = latest();
        assertNotNull(path);
        ExtraSettingsPreferences.setLogLevel(context, "off");
        assertNull(latest());
        ExtraSettingsPreferences.setLogLevel(context, "info");
        File report = new File(context.getFilesDir(), path);
        long captured = report.lastModified();
        assertEquals(path, GameHangWatchdog.latestForViewer(context, captured + 86_400_000L));
        assertNull(GameHangWatchdog.latestForViewer(context, captured + 86_400_001L));
        assertNull(GameHangWatchdog.latestForViewer(context, captured - 1));
        assertTrue(report.isFile());
    }

    @Test public void cpuAccountingUsesOnlyThisTidAcrossTheSameTaskLifetime() {
        GameThreadSample earlier = GameThreadSample.parse("123 (GLThread ) 60) R 1 2 3 4 5 6 7 8 9 10 200 23 4 5 6 7 8 9 12544 0 0", 5000);
        GameThreadSample later = GameThreadSample.parse("123 (GLThread ) 60) R 1 2 3 4 5 6 7 8 9 10 680 38 4 5 6 7 8 9 12544 0 0", 10000);
        StringBuilder text = new StringBuilder();
        later.appendCpu(text, earlier, 100);
        assertTrue(text.toString().contains("render_cpu_percent_one_core=99 activity=busy"));
        text.setLength(0);
        new GameThreadSample(12000, 'S', 720, 12545).appendCpu(text, later, 100);
        assertFalse(text.toString().contains("percent"));
        assertNull(GameThreadSample.parse("123 (gone) R 1", 10000));
    }
}
