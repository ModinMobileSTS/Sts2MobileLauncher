package com.godot.game;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.opengl.EGL14;
import android.view.View;

import com.google.android.material.materialswitch.MaterialSwitch;

import org.godotengine.godot.GodotLib;
import org.godotengine.godot.plugin.GodotPluginRegistry;
import org.godotengine.godot.vulkan.VkRenderer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = {AndroidLinuxTestShadow.class,
	PerformanceRecordingSettingsTest.NativeStep.class})
@LooperMode(LooperMode.Mode.PAUSED)
public class PerformanceRecordingSettingsTest {
	private Context context;
	private PerformanceRecorder recorder;

	@Before public void setUp() {
		context = RuntimeEnvironment.getApplication();
		context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE).edit().clear().commit();
	}

	@After public void stop() throws Exception {
		if (recorder != null) recorder.stop().get(5, TimeUnit.SECONDS);
	}

	@Test public void deviceOptInSurvivesGameSettingsRewriteAndOpensTheEmptyDirectory() throws Exception {
		ExtraSettingsRepository settings = new ExtraSettingsRepository(context);
		settings.saveSettingsJson(new JSONObject().put("android_performance_recording_enabled", true));
		assertNull(PerformanceRecorder.startIfEnabled(context));
		glesFrame(1, 1, EGL14.EGL_SUCCESS);
		assertFalse(new File(context.getFilesDir(), "performance-records").exists());
		try (ActivityController<GameSettingsActivity> host = Robolectric.buildActivity(GameSettingsActivity.class)) {
			GameSettingsActivity activity = host.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			View page = new SettingsPage(activity, settings, activity).build();
			find(page, R.string.settings_segment_system, View.FIND_VIEWS_WITH_TEXT).performClick();
			MaterialSwitch toggle = (MaterialSwitch) find(page, R.string.performance_recording_switch, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
			assertFalse(toggle.isChecked());
			toggle.performClick();
			settings.saveSettingsJson(new JSONObject().put("fullscreen", true));
			assertTrue(ExtraSettingsPreferences.isPerformanceRecordingEnabled(context));
			find(page, R.string.performance_recording_open_records, View.FIND_VIEWS_WITH_TEXT).performClick();
			Intent opened = shadowOf(activity).getNextStartedActivity();
			assertEquals(FileBrowserActivity.class.getName(), opened.getComponent().getClassName());
			File initial = new File(opened.getStringExtra(FileBrowserActivity.EXTRA_INITIAL_PATH));
			assertTrue(initial.isDirectory());
			assertEquals(new File(context.getFilesDir(), "performance-records").getCanonicalFile(), initial);
			toggle.performClick();
			assertNull(PerformanceRecorder.startIfEnabled(context));
			find(page, R.string.settings_segment_graphics, View.FIND_VIEWS_WITH_TEXT).performClick();
		}
	}

	@Test public void successfulSwapsMeasureRenderAndBlockingSeparatelyAndRejectFailedIntervals() throws Exception {
		new ExtraSettingsRepository(context).saveSettingsJson(new JSONObject().put("fps_limit", 120).put("private_note", "never-include-me"));
		start();
		glesFrame(3, 2, EGL14.EGL_SUCCESS);
		advance(4); // post-swap pacing is part of the interval, not the next render cost
		glesFrame(4, 2, EGL14.EGL_SUCCESS);
		glesFrame(2, 5, EGL14.EGL_CONTEXT_LOST);
		advance(300);
		glesFrame(1, 3, EGL14.EGL_SUCCESS);
		stop();
		List<JSONObject> lines = read(onlyRecording());
		assertEquals(120, lines.get(0).getInt("fps_limit"));
		assertFalse(lines.toString().contains("never-include-me"));
		assertFalse(lines.stream().anyMatch(line -> line.has("slow_attribution")));
		List<JSONArray> rows = samples(lines);
		assertEquals(3, rows.size());
		assertEquals(-1, rows.get(0).getLong(1));
		assertEquals(10_000_000, rows.get(1).getLong(1));
		assertEquals(4_000_000, rows.get(1).getLong(2));
		assertEquals(2_000_000, rows.get(1).getLong(4));
		assertEquals(-1, rows.get(2).getLong(1));
		JSONObject end = lines.get(lines.size() - 1);
		assertEquals(1, end.getInt("egl_errors"));
		assertEquals(100, end.getDouble("fps"), 0.001);
		assertEquals(10, end.getDouble("max_ms"), 0.001);
		assertTrue(lines.stream().anyMatch(line -> "system".equals(line.optString("event")) && line.has("cpu_process_ms")));
	}

	@Test public void slowFrameAttributionIsSparseAndStrictlyAboveThreshold() throws Exception {
		start();
		for (int i = 0; i < 2; i++) {
			PerformanceRecorder.beginFrame();
			ShadowSystemClock.advanceBy(Duration.ofNanos(14_670_000));
			PerformanceRecorder.beforeSwap();
			advance(2);
			PerformanceRecorder.afterSwap(EGL14.EGL_SUCCESS);
		}
		advance(5); // A slow interval even though this frame's work was under budget.
		glesFrame(10, 2, EGL14.EGL_SUCCESS);
		stop();

		List<JSONObject> lines = read(onlyRecording());
		List<JSONArray> rows = samples(lines);
		assertEquals(3, rows.size());
		List<JSONObject> slow = attributions(lines);
		assertEquals(1, slow.size());
		JSONObject item = slow.get(0);
		assertEquals(rows.get(2).getLong(0), item.getLong("elapsed_ns"));
		assertEquals("gles", item.getString("renderer"));
		assertEquals(17_000_000L, item.getLong("duration_ns"));
		assertEquals(12_000_000L, item.getLong("frame_wall_ns"));
		assertEquals(10_000_000L, item.getLong("render_ns"));
		assertEquals(2_000_000L, item.getLong("swap_ns"));
		assertEquals(5_000_000L, item.getLong("inter_frame_wait_ns"));
	}

	@Test public void slowEvidenceEscapesLabelsAndDoesNotCountContextOrSwapAsMeasuredWork() throws Exception {
		PerformanceRecorder.Evidence evidence = new PerformanceRecorder.Evidence();
		evidence.size = 2;
		evidence.labels[0] = "room";
		evidence.labels[1] = "fight\n\"A\"";
		evidence.labels[2] = "asset\tload";
		evidence.labels[3] = "res://路径/\"card\"\\line\n\u0000.tscn";
		evidence.labels[4] = "attach";
		evidence.values[0] = 1;
		evidence.values[1] = 15_000_000;
		evidence.values[2] = 2;
		evidence.values[3] = 11_000_000;
		evidence.values[4] = 7_000_000;
		evidence.values[5] = 1;
		evidence.values[6] = 7_000_000;
		String line = PerformanceRecorder.slowAttribution(100_000_000, 32_000_000, 25_000_000, 3_000_000, 4_000_000, evidence).toString();
		assertFalse(line.contains("\n"));
		JSONObject row = new JSONObject(line);
		assertEquals("measured", row.getString("dominant"));
		assertEquals(22_000_000, row.getLong("measured_ns"));
		assertEquals(3_000_000, row.getLong("unattributed_ns"));
		assertEquals(1, row.getInt("dropped_spans"));
		assertEquals("fight\n\"A\"", row.getJSONObject("context").getString("detail"));
		JSONArray phases = row.getJSONArray("phases");
		JSONObject first = phases.getJSONObject(0);
		assertEquals("asset\tload", first.getString("phase"));
		assertEquals(evidence.labels[3], first.getString("detail"));
		assertEquals(2, first.getInt("count"));
		assertEquals(15_000_000, first.getLong("exclusive_ns"));
		assertEquals(11_000_000, first.getLong("slowest_ns"));
		assertFalse(phases.getJSONObject(1).has("detail"));
	}

	@Test public void dominantGapRequiresEvidenceOutsideSwapAndMeasuredWork() throws Exception {
		assertEquals("unknown", PerformanceRecorder.slowAttribution(0, -1, 30_000_000, 22_000_000, -1, null).getString("dominant"));
		assertEquals("cpu_gap", PerformanceRecorder.slowAttribution(0, -1, 30_000_000, 8_000_000, -1, null).getString("dominant"));
		assertEquals("unknown", PerformanceRecorder.slowAttribution(0, -1, 30_000_000, 21_000_000, 17_000_000, null).getString("dominant"));
		start();
		glesFrame(1, 28, EGL14.EGL_SUCCESS);
		stop();
		List<JSONObject> lines = read(onlyRecording());
		assertEquals(5, samples(lines).get(0).length());
		JSONObject swap = attributions(lines).get(0);
		assertEquals("swap", swap.getString("dominant"));
		assertEquals(0, swap.getJSONArray("phases").length());
		assertEquals(1_000_000L, swap.getLong("unattributed_ns"));
		assertFalse(swap.has("context"));
	}

	private static List<JSONObject> attributions(List<JSONObject> lines) throws Exception {
		List<JSONObject> result = new ArrayList<>();
		for (JSONObject line : lines) {
			JSONArray slow = line.optJSONArray("slow_attribution");
			if (slow == null) continue;
			for (int i = 0; i < slow.length(); i++) result.add(slow.getJSONObject(i));
		}
		return result;
	}

	@Test public void longFirstStepAndPacingGapDoNotBridgeRenderersOrEglFailures() throws Exception {
		start();
		glesFrame(50, 1, EGL14.EGL_CONTEXT_LOST);
		advance(40);
		glesFrame(23, 3, EGL14.EGL_SUCCESS);
		advance(50);
		PerformanceRecorder.beginFrame();
		advance(27);
		PerformanceRecorder.afterVulkanStep();
		advance(25);
		PerformanceRecorder.beginFrame();
		advance(1);
		PerformanceRecorder.afterVulkanStep();
		stop();
		List<JSONObject> slow = attributions(read(onlyRecording()));
		assertEquals(3, slow.size());
		assertEquals(-1, slow.get(0).getLong("interval_ns"));
		assertEquals(26_000_000L, slow.get(0).getLong("duration_ns"));
		assertEquals("vulkan", slow.get(1).getString("renderer"));
		assertEquals(-1, slow.get(1).getLong("inter_frame_wait_ns"));
		assertEquals(-1, slow.get(1).getLong("swap_ns"));
		assertEquals(27_000_000L, slow.get(1).getLong("frame_wall_ns"));
		assertEquals(25_000_000L, slow.get(2).getLong("inter_frame_wait_ns"));
		assertEquals("inter_frame_wait", slow.get(2).getString("dominant"));
		assertEquals(1_000_000L, slow.get(2).getLong("unattributed_ns"));
	}

	@Test public void actualVulkanRendererRecordsStepWithoutEglAndDoesNotBridgePause() throws Exception {
		GodotPluginRegistry old = ReflectionHelpers.getStaticField(GodotPluginRegistry.class, "instance");
		ReflectionHelpers.setStaticField(GodotPluginRegistry.class, "instance", ReflectionHelpers.callConstructor(GodotPluginRegistry.class));
		try {
			VkRenderer renderer = new VkRenderer();
			start();
			renderer.onVkDrawFrame();
			PerformanceRecorder.beginFrame();
			PerformanceRecorder.beforeSwap();
			stop();
			File first = onlyRecording();
			advance(1000);
			start();
			PerformanceRecorder.afterSwap(EGL14.EGL_SUCCESS);
			renderer.onVkDrawFrame();
			renderer.onVkDrawFrame();
			stop();
			assertEquals(1, samples(read(first)).size());
			File[] second = PerformanceRecorder.recordsDirectory(context).listFiles(f -> !f.equals(first));
			assertEquals(1, second.length);
			List<JSONArray> rows = samples(read(second[0]));
			assertEquals(2, rows.size());
			assertEquals(-1, rows.get(0).getLong(1));
			assertEquals(6_000_000, rows.get(1).getLong(1));
			assertEquals(6_000_000, rows.get(1).getLong(2));
			assertEquals(-1, rows.get(1).getLong(4));
		} finally {
			ReflectionHelpers.setStaticField(GodotPluginRegistry.class, "instance", old);
		}
	}

	@Test public void retentionDoesNotDeletePlayerFilesOrTruncateExistingRecords() throws Exception {
		File directory = PerformanceRecorder.recordsDirectory(context);
		File keep = new File(directory, "performance-notes.jsonl");
		FileBrowserSupport.writeTextFile(keep, "player");
		for (int i = 0; i < 8; i++) {
			File file = new File(directory, "performance-20260101-000000-000-" + i + ".jsonl");
			FileBrowserSupport.writeTextFile(file, "old-" + i);
			assertTrue(file.setLastModified(1000000L + i * 5000L));
		}
		start();
		stop();
		assertEquals(9, directory.listFiles().length);
		assertFalse(new File(directory, "performance-20260101-000000-000-0.jsonl").exists());
		assertEquals("old-1", FileBrowserSupport.readTextFile(new File(directory, "performance-20260101-000000-000-1.jsonl")));
		assertEquals("player", FileBrowserSupport.readTextFile(keep));
	}

	private void start() {
		ExtraSettingsPreferences.setPerformanceRecordingEnabled(context, true);
		recorder = PerformanceRecorder.startIfEnabled(context);
		assertNotNull(recorder);
	}

	private File onlyRecording() throws Exception {
		File[] files = PerformanceRecorder.recordsDirectory(context).listFiles();
		assertEquals(1, files.length);
		return files[0];
	}

	private static List<JSONObject> read(File file) throws Exception {
		List<JSONObject> result = new ArrayList<>();
		for (String line : Files.readAllLines(file.toPath())) result.add(new JSONObject(line));
		assertEquals("session_start", result.get(0).getString("event"));
		assertEquals("session_end", result.get(result.size() - 1).getString("event"));
		return result;
	}

	private static List<JSONArray> samples(List<JSONObject> lines) throws Exception {
		List<JSONArray> rows = new ArrayList<>();
		for (JSONObject line : lines) {
			if (!"frames".equals(line.getString("event"))) continue;
			JSONArray batch = line.getJSONArray("samples");
			for (int i = 0; i < batch.length(); i++) rows.add(batch.getJSONArray(i));
		}
		return rows;
	}

	private static View find(View root, int label, int flags) {
		ArrayList<View> views = new ArrayList<>();
		root.findViewsWithText(views, root.getResources().getString(label), flags);
		assertFalse(root.getResources().getString(label), views.isEmpty());
		return views.get(0);
	}

	private static void advance(int ms) {
		ShadowSystemClock.advanceBy(Duration.ofMillis(ms));
	}

	private static void glesFrame(int renderMs, int swapMs, int result) {
		PerformanceRecorder.beginFrame();
		advance(renderMs);
		PerformanceRecorder.beforeSwap();
		advance(swapMs);
		PerformanceRecorder.afterSwap(result);
	}

	@Implements(value = GodotLib.class, isInAndroidSdk = false)
	public static class NativeStep {
		@Implementation protected static boolean step() {
			advance(6);
			return false; // Vulkan does not request an EGL swap.
		}
	}
}
