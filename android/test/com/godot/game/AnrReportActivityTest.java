package com.godot.game;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.core.content.FileProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder;
import org.robolectric.shadows.ShadowSystemClock;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class,
	qualifiers = "zh-rCN-w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class AnrReportActivityTest {
	private final Application app = RuntimeEnvironment.getApplication();
	private static final String LAUNCH = "instances/test/logs/android-launch.log";
	private static final String TRACE = "\"main\" prio=5 tid=1 Native\n  at android.os.Looper.loop(Looper.java:10)\n";
	private String report;
	private long time;

	private ApplicationExitInfo record(boolean trace) {
		String key = app.getSharedPreferences("sts2_process_exits", 0).getString("current", "");
		var event = ApplicationExitInfoBuilder.newBuilder().setProcessName(app.getPackageName())
			.setPid(android.os.Process.myPid()).setTimestamp(time).setReason(ApplicationExitInfo.REASON_ANR)
			.setProcessStateSummary(key.getBytes(StandardCharsets.US_ASCII));
		if (trace) event.setTraceInputStream(new ByteArrayInputStream(TRACE.getBytes(StandardCharsets.UTF_8)));
		return event.build();
	}

	private Intent reopen(boolean startup, boolean trace) throws Exception {
		ExtraSettingsPreferences.setFirstRunSetupCompleted(app, true);
		ExtraSettingsPreferences.setLauncherStartupBehavior(app, ExtraSettingsPreferences.LAUNCHER_STARTUP_GAME);
		File launch = new File(app.getFilesDir(), LAUNCH);
		Files.createDirectories(launch.getParentFile().toPath());
		Files.write(launch.toPath(), "older session\n".getBytes(StandardCharsets.UTF_8));
		AndroidLaunchLog log = AndroidLaunchLog.begin(app.getFilesDir(), launch.getParentFile());
		ExitReports.History.mark(app, true, "game_launch", "renderer=vulkan\n", log);
		log.append("stage=godot_setup begin");
		if (!startup) ExitReports.gameStarted(app);
		ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
		time = System.currentTimeMillis();
		assertTrue(launch.setLastModified(time));
		report = "exit-reports/exit-" + time + "-" + android.os.Process.myPid() + "-anr.log";
		ExitReports.History.importRecords(app, List.of(record(trace)), time, false);
		Intent launchIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
		try (var launcher = startup ? Robolectric.buildActivity(GameSettingsActivity.class, launchIntent).setup()
				: Robolectric.buildActivity(GodotLaunchRetryActivity.class).setup()) {
			Intent intent = next(launcher.get());
			assertEquals(AnrReportActivity.class.getName(), intent.getComponent().getClassName());
			assertTrue(launcher.get().isFinishing());
			assertNull(ExitReports.pendingAnr(app));
			return intent;
		}
	}

	private ActivityController<AnrReportActivity> screen(boolean startup, boolean trace) throws Exception {
		var host = Robolectric.buildActivity(AnrReportActivity.class, reopen(startup, trace)).setup();
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600));
		return host;
	}

	@Test public void desktopAutoLaunchStopsForOneReportAndExportsOnlyItsStartupSection() throws Exception {
		try (var host = screen(true, true)) {
			AnrReportActivity page = host.get();
			assertNotNull(find(page, R.string.anr_startup_title));
			assertNull(find(page, R.string.anr_missing_trace));
			click(page, R.string.anr_view);
			Intent detail = next(page);
			assertEquals(LogFileViewerActivity.class.getName(), detail.getComponent().getClassName());
			assertEquals(new File(app.getFilesDir(), report).getAbsolutePath(), detail.getStringExtra(LogFileViewerActivity.EXTRA_FILE_PATH));
			int request = savePicker(page);
			Uri destination = Uri.parse("content://documents/logs");
			ByteArrayOutputStream buffer = new ByteArrayOutputStream();
			shadowOf(page.getContentResolver()).registerOutputStream(destination, buffer);
			host.recreate();
			page = host.get();
			assertTrue(page.getActivityResultRegistry().dispatchResult(request, Activity.RESULT_OK, new Intent().setData(destination)));
			Activity recreated = page;
			await(() -> find(recreated, R.string.log_viewer_export_done) != null);
			Map<String, String> files = unzip(buffer.toByteArray());
			assertEquals(Set.of("internal-files/" + report, "internal-files/" + LAUNCH), files.keySet());
			assertTrue(files.get("internal-files/" + report).contains("Looper.loop"));
			String launch = files.get("internal-files/" + LAUNCH);
			assertTrue(launch.contains("stage=godot_setup begin"));
			assertFalse(launch.contains("older session"));
			click(page, R.string.anr_launcher);
			Intent back = next(page);
			assertEquals(GameSettingsActivity.class.getName(), back.getComponent().getClassName());
			assertFalse(back.hasCategory(Intent.CATEGORY_LAUNCHER));
			assertEquals(ExtraSettingsPreferences.LAUNCHER_STARTUP_GAME, ExtraSettingsPreferences.getLauncherStartupBehavior(app));
		}
	}

	@Test public void restoredGameAllowsCancelAndShareEvenIfAndroidDroppedTheStack() throws Exception {
		try (var host = screen(false, false)) {
			AnrReportActivity page = host.get();
			assertNotNull(find(page, R.string.anr_title));
			assertNotNull(find(page, R.string.anr_missing_trace));
			int request = savePicker(page);
			assertTrue(page.getActivityResultRegistry().dispatchResult(request, Activity.RESULT_CANCELED, null));
			new FileProvider().attachInfo(page, page.getPackageManager().resolveContentProvider(
				BuildConfig.APPLICATION_ID + ".fileprovider", PackageManager.GET_META_DATA));
			click(page, R.string.anr_share);
			Intent chooser = next(page);
			assertEquals(Intent.ACTION_CHOOSER, chooser.getAction());
			Intent send = chooser.getParcelableExtra(Intent.EXTRA_INTENT);
			assertEquals("application/zip", send.getType());
			assertNotEquals(0, send.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION);
			assertEquals(0, send.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
			Uri uri = send.getParcelableExtra(Intent.EXTRA_STREAM);
			Map<String, String> files = unzip(Files.readAllBytes(new File(page.getCacheDir(), "shared/" + uri.getLastPathSegment()).toPath()));
			assertEquals(Set.of("internal-files/" + report), files.keySet());
			assertTrue(files.get("internal-files/" + report).contains("trace=unavailable"));
			page.getOnBackPressedDispatcher().onBackPressed();
			assertEquals(GameSettingsActivity.class.getName(), next(page).getComponent().getClassName());
		}
	}

	@Test public void delayedStackIsRecoveredAndBrokenDestinationAllowsRetry() throws Exception {
		try (var host = screen(true, false)) {
			AnrReportActivity page = host.get();
			shadowOf(page.getSystemService(ActivityManager.class)).addApplicationExitInfo(record(true));
			int request = savePicker(page);
			Uri destination = Uri.parse("content://documents/full");
			shadowOf(page.getContentResolver()).registerOutputStream(destination, new OutputStream() {
				@Override public void write(int b) throws IOException { throw new IOException("storage full"); }
			});
			assertTrue(page.getActivityResultRegistry().dispatchResult(request, Activity.RESULT_OK, new Intent().setData(destination)));
			await(() -> find(page, R.string.error_operation_failed) != null);
			assertNull(find(page, R.string.log_viewer_export_done));
			assertNull(find(page, R.string.anr_missing_trace));
			click(page, R.string.anr_view);
			Intent detail = next(page);
			assertEquals(LogFileViewerActivity.class.getName(), detail.getComponent().getClassName());
			File file = new File(detail.getStringExtra(LogFileViewerActivity.EXTRA_FILE_PATH));
			assertTrue(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).contains("Looper.loop"));
		}
	}

	@Test public void deletedReportIsNeverReplacedByAnotherFile() throws Exception {
		try (var host = screen(true, true)) {
			AnrReportActivity page = host.get();
			File file = new File(app.getFilesDir(), report);
			Files.delete(file.toPath());
			Files.createSymbolicLink(file.toPath(), new File(app.getFilesDir(), LAUNCH).toPath());
			click(page, R.string.anr_share);
			await(() -> find(page, R.string.log_file_viewer_missing) != null);
			assertNull(shadowOf(page).getNextStartedActivity());
		}
	}

	@Test @Config(qualifiers = "en-rUS-w320dp-h480dp-mdpi")
	public void largeFontKeepsExportAndReturnReachable() throws Exception {
		RuntimeEnvironment.setFontScale(2f);
		try (var host = screen(true, false)) {
			AnrReportActivity page = host.get();
			for (int label : new int[]{ R.string.anr_startup_title, R.string.anr_view, R.string.anr_missing_trace, R.string.anr_export, R.string.anr_launcher }) {
				TextView text = (TextView) find(page, label);
				assertNotNull(text);
				assertTrue(text.getLayout().getHeight() <= text.getHeight() - text.getCompoundPaddingTop() - text.getCompoundPaddingBottom());
				for (int line = 0; line < text.getLineCount(); ++line) assertEquals(0, text.getLayout().getEllipsisCount(line));
				text.requestRectangleOnScreen(new android.graphics.Rect(0, 0, text.getWidth(), text.getHeight()), true);
				assertTrue(text.getGlobalVisibleRect(new android.graphics.Rect()));
			}
			assertTrue(find(page, R.string.anr_share).getWidth() >= 48);
		} finally {
			RuntimeEnvironment.setFontScale(1f);
		}
	}

	private static int savePicker(AnrReportActivity page) {
		click(page, R.string.anr_export);
		// Robolectric keeps separate queues for all launches and launches for result.
		var request = shadowOf(page).getNextStartedActivityForResult();
		assertEquals(Intent.ACTION_CREATE_DOCUMENT, shadowOf(page).getNextStartedActivity().getAction());
		assertEquals("application/zip", request.intent.getType());
		assertTrue(request.intent.getStringExtra(Intent.EXTRA_TITLE).endsWith(".zip"));
		return request.requestCode;
	}

	private static Map<String, String> unzip(byte[] data) throws IOException {
		Map<String, String> contents = new HashMap<>();
		try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(data))) {
			ZipEntry entry;
			while ((entry = zip.getNextEntry()) != null) {
				contents.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
			}
		}
		return contents;
	}

	private static void click(Activity host, int label) {
		View action = find(host, label);
		assertNotNull(host.getString(label), action);
		while (!action.isClickable()) action = (View) action.getParent();
		assertTrue(action.performClick());
	}

	private static View find(Activity host, int label) {
		return find(host.getWindow().getDecorView(), host.getString(label));
	}

	private static View find(View view, String label) {
		if (!view.isShown()) return null;
		if (view instanceof TextView text && label.equals(text.getText().toString())) return view;
		if (label.equals(view.getContentDescription())) return view;
		if (view instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); ++i) {
				View match = find(group.getChildAt(i), label);
				if (match != null) return match;
			}
		}
		return null;
	}

	private static Intent next(Activity host) throws Exception {
		await(() -> shadowOf(host).peekNextStartedActivity() != null);
		return shadowOf(host).getNextStartedActivity();
	}

	private static void await(BooleanSupplier ready) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!ready.getAsBoolean() && System.nanoTime() < deadline) {
			shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
			Thread.sleep(5);
		}
		assertTrue("Timed out waiting for recovery UI", ready.getAsBoolean());
	}
}
