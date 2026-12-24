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
		assertNull(PerformanceRecorder.startIfEnabled(context, true));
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
			assertNull(PerformanceRecorder.startIfEnabled(context, false));
			find(page, R.string.settings_segment_graphics, View.FIND_VIEWS_WITH_TEXT).performClick();
		}
	}

	@Test public void recordingReportsLaunchPowerSavingModeInsteadOfThePendingChoice() throws Exception {
		new ExtraSettingsRepository(context).saveSettingsJson(new JSONObject()
			.put(ExtraSettingsRepository.KEY_POWER_SAVING_MODE, false).put("fps_limit", 120));
		ExtraSettingsPreferences.setPerformanceRecordingEnabled(context, true);
		recorder = PerformanceRecorder.startIfEnabled(context, true);
		stop();
		JSONObject header = read(onlyRecording()).get(0);
		assertEquals(true, header.get("android_power_saving_mode"));
		assertEquals(120, header.getInt("fps_limit"));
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
		assertEquals(2, lines.get(0).getInt("schema"));
		long id = 1;
		for (JSONObject line : lines) {
			if (!line.has("first_frame_id")) continue;
			assertEquals(id, line.getLong("first_frame_id"));
			id += line.getJSONArray("samples").length();
			JSONObject initial = line.getJSONArray("state_runs").getJSONObject(0);
			assertEquals(0, initial.getInt("sample_index"));
			assertEquals("unknown", initial.getString("mask")); // no managed draw probe on host
		}
		assertEquals(4, id);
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
		PerformanceReport report = PerformanceReport.read(onlyRecording());
		assertEquals(3, report.all.frames);
		assertEquals(1, report.all.intervals);
		assertEquals(100, report.all.fps, 0.001);
		assertEquals(1, report.errors);
		assertEquals(0, report.visible.frames);
		assertTrue(lines.stream().anyMatch(line -> "system".equals(line.optString("event")) && line.has("cpu_process_ms")));
	}

	@Test public void oldCompatKeepsTimingRowsAndRecordsOnlyTheCollectorPolicy() throws Exception {
		String policy = "major=marksweep,nursery-size=16m";
		String old = AndroidLinuxTestShadow.environment.put("MONO_GC_PARAMS", policy);
		try {
			start();
			glesFrame(20, 1, EGL14.EGL_SUCCESS);
			stop();
			List<JSONObject> lines = read(onlyRecording());
			assertEquals(policy, lines.get(0).getString("mono_gc_params"));
			assertEquals(5, samples(lines).get(0).length());
			assertFalse(lines.stream().anyMatch(line -> line.has("managed_samples") || line.has("gc_events")));
		} finally {
			if (old == null) AndroidLinuxTestShadow.environment.remove("MONO_GC_PARAMS");
			else AndroidLinuxTestShadow.environment.put("MONO_GC_PARAMS", old);
		}
	}

	@Test public void allocationDeltasDoNotCrossGapsOrCounterResetsAndPreserveMissingRows() throws Exception {
		PerformanceRecorder.MemoryProbe probe = new PerformanceRecorder.MemoryProbe();
		PerformanceRecorder.MemoryBatch batch = new PerformanceRecorder.MemoryBatch();
		long[] bytes = {500, 550, -1, 600, 610, 20, 20, 100};
		for (int i = 0; i < bytes.length; i++) {
			probe.metrics[0] = bytes[i];
			probe.metrics[1] = 7_000_000_000L;
			probe.metrics[2] = 43;
			probe.metrics[3] = 5;
			probe.finish(i != 0 && i != 7);
			batch.add(i, probe);
		}
		StringBuilder rows = new StringBuilder("{\"samples\":[");
		batch.appendSamples(rows, bytes.length);
		JSONArray samples = new JSONObject(rows.append("]}").toString()).getJSONArray("managed_samples");
		assertEquals(bytes.length, samples.length());
		assertTrue(samples.isNull(2));
		for (int index : new int[]{0, 3, 5, 7}) assertEquals(-1, samples.getJSONArray(index).getLong(0));
		assertEquals(50, samples.getJSONArray(1).getLong(0));
		assertEquals(10, samples.getJSONArray(4).getLong(0));
		assertEquals(0, samples.getJSONArray(6).getLong(0));
		assertEquals(7_000_000_000L, samples.getJSONArray(1).getLong(1));
		assertEquals(43, samples.getJSONArray(1).getInt(2));
		assertEquals(5, samples.getJSONArray(1).getInt(3));
	}

	@Test public void coreClrCountersStayAlignedAcrossMissingDrawsAndBatchReuse() throws Exception {
		PerformanceRecorder.MemoryProbe probe = new PerformanceRecorder.MemoryProbe();
		PerformanceRecorder.MemoryBatch batch = new PerformanceRecorder.MemoryBatch();
		probe.metrics[1] = 100;
		probe.metrics[4] = 5_000_000_000L;
		probe.metrics[5] = 22;
		probe.metrics[6] = 31_000_000;
		probe.metrics[7] = 1;
		batch.add(0, probe);
		probe.metrics[1] = -1;
		batch.add(1, probe);
		StringBuilder rows = new StringBuilder("{\"samples\":[");
		batch.appendSamples(rows, 2);
		JSONObject frames = new JSONObject(rows.append("]}").toString());
		assertEquals(4, frames.getJSONArray("managed_samples").getJSONArray(0).length());
		assertEquals("[5000000000,22,31000000,1]", frames.getJSONArray("coreclr_samples").getJSONArray(0).toString());
		assertTrue(frames.getJSONArray("coreclr_samples").isNull(1));
		batch.clear();
		probe.metrics[1] = 200;
		probe.metrics[4] = -1;
		batch.add(0, probe);
		rows = new StringBuilder("{\"samples\":[");
		batch.appendSamples(rows, 1);
		assertFalse(new JSONObject(rows.append("]}").toString()).has("coreclr_samples"));
	}

	@Test public void selectionMilestonesCanSpanFramesWithoutLeakingAcrossBatches() throws Exception {
		PerformanceRecorder.MemoryProbe probe = new PerformanceRecorder.MemoryProbe();
		PerformanceRecorder.MemoryBatch batch = new PerformanceRecorder.MemoryBatch();
		probe.metrics[8] = 11_250;
		probe.metrics[9] = -1;
		batch.add(0, probe);
		probe.metrics[1] = -1;
		batch.add(1, probe);
		probe.metrics[1] = 3000;
		probe.metrics[8] = -1;
		probe.metrics[9] = 358_600;
		batch.add(2, probe);
		JSONObject frames = new JSONObject();
		batch.describeSelection(frames, 440, 3);
		JSONArray items = frames.getJSONArray("card_selection");
		assertEquals(2, items.length());
		assertEquals(11_250, items.getJSONObject(0).getLong("first_visible_us"));
		assertFalse(items.getJSONObject(0).has("first_interactive_us"));
		assertEquals(442, items.getJSONObject(1).getLong("frame_id"));
		assertEquals(358_600, items.getJSONObject(1).getLong("first_interactive_us"));
		batch.clear();
		probe.metrics[9] = -1;
		batch.add(0, probe);
		frames = new JSONObject();
		batch.describeSelection(frames, 443, 1);
		assertFalse(frames.has("card_selection"));
	}

	@Test public void gcEventsSurviveWithoutManagedDrawsAndDoNotLeakAcrossBatchReuse() throws Exception {
		PerformanceRecorder.MemoryProbe probe = new PerformanceRecorder.MemoryProbe();
		PerformanceRecorder.MemoryBatch batch = new PerformanceRecorder.MemoryBatch();
		probe.metrics[0] = -1;
		probe.finish(false);
		probe.events = PerformanceRecorder.MemoryProbe.MAX_GC + 2;
		long[] pause = {120, 170, 1, 2, 88, 5_000_000_000L, 4_000_000_000L};
		System.arraycopy(pause, 0, probe.metrics, PerformanceRecorder.MemoryProbe.COUNTERS, pause.length);
		byte[] reason = "finish \"gc\"".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
		System.arraycopy(reason, 0, probe.reasons, 0, reason.length);
		batch.add(3, probe);
		probe.reasons[0] = 0;
		probe.metrics[PerformanceRecorder.MemoryProbe.COUNTERS] = 0;
		JSONObject result = new JSONObject();
		batch.describeGc(result, 400);
		assertEquals(2, result.getInt("dropped_gc_events"));
		JSONObject event = new JSONObject(result.toString()).getJSONArray("gc_events").getJSONObject(0);
		assertEquals(403, event.getLong("frame_id"));
		assertEquals(3, event.getLong("sample_index"));
		assertEquals(120, event.getLong("start_ns"));
		assertEquals(170, event.getLong("end_ns"));
		assertEquals(2, event.getInt("stage"));
		assertEquals(88, event.getInt("cycle"));
		assertEquals("finish \"gc\"", event.getString("reason"));
		assertEquals(5_000_000_000L, event.getLong("heap_before_bytes"));
		assertEquals(4_000_000_000L, event.getLong("heap_after_bytes"));
		batch.clear();
		JSONObject next = new JSONObject();
		batch.describeGc(next, 500);
		assertFalse(next.has("gc_events"));
		assertFalse(next.has("dropped_gc_events"));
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
		assertEquals(3, item.getLong("frame_id"));
		assertEquals(12_000_000L, item.getLong("elapsed_ns") - item.getLong("frame_start_ns"));
		assertEquals(-1, item.getLong("pre_draw_ns"));
		assertEquals("unknown", item.getJSONObject("previous_state").getString("mask"));
		assertEquals("unknown", item.getJSONObject("state").getString("mask"));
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
		evidence.values[4] = 71_000_000;
		evidence.values[5] = 14_000_000;
		evidence.values[6] = 7_000_000;
		evidence.values[7] = 1;
		evidence.values[8] = 7_000_000;
		evidence.values[9] = 85_000_000;
		evidence.values[10] = 7_000_000;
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
		assertEquals(71_000_000, first.getLong("slowest_start_ns"));
		assertEquals(14_000_000, first.getLong("slowest_wall_ns"));
		assertFalse(phases.getJSONObject(1).has("detail"));
	}

	@Test public void visiblePlayIsNotInferredFromTheRoomOrWhetherInputIsBlocked() throws Exception {
		FrameState.Probe p = new FrameState.Probe();
		p.windowStart = FrameState.FOCUSED;
		p.data[0] = 1;
		p.data[1] = 3;
		p.data[2] = 1000;
		p.data[3] = 7;
		p.data[4] = 2;
		p.data[5] = 1;
		p.data[6] = 1 | 2 | 4 | 16 | 64; // enemy turn, input disabled
		p.names[0] = "room";
		p.names[2] = "SLIMES_WEAK";
		p.names[3] = "NCombatRoom";
		FrameState black = p.snapshot(null, FrameState.FOCUSED);
		assertEquals("unknown", black.visibility(null));
		assertEquals("covered", black.visibility(black));
		p.data[1] = 2;
		p.data[2] = 700;
		FrameState fading = p.snapshot(black, FrameState.FOCUSED);
		assertEquals("boundary", fading.visibility(black));
		assertEquals("transition", fading.visibility(fading));
		p.data[1] = 1;
		p.data[2] = 0;
		p.names[4] = "EnemyAction";
		FrameState combat = p.snapshot(fading, FrameState.FOCUSED);
		assertEquals("boundary", combat.visibility(black));
		assertEquals("boundary", black.visibility(combat));
		assertEquals("visible", combat.visibility(combat));
		assertEquals("EnemyAction", combat.json().getString("action"));
		assertFalse(black.json().has("action"));
		assertEquals("covered", black.json().getString("mask"));
		assertEquals("unfocused", p.snapshot(combat, 0).visibility(combat));
		p.windowStart |= FrameState.SPLASH;
		FrameState startup = p.snapshot(combat, p.windowStart);
		assertEquals("startup", startup.visibility(startup));
		assertEquals("boundary", p.snapshot(startup, FrameState.FOCUSED).visibility(startup));
		p.windowStart = FrameState.FOCUSED;
		p.data[0] = 0;
		assertEquals("unknown", p.snapshot(combat, FrameState.FOCUSED).visibility(combat));
		FrameState missing = p.snapshot(combat, FrameState.FOCUSED);
		assertEquals("unknown", missing.visibility(combat));
		assertFalse(missing.json().has("room"));
		assertEquals(-1, missing.json().getInt("round"));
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
		assertFalse(slow.get(0).has("previous_state"));
		assertFalse(slow.get(1).has("previous_state"));
		assertTrue(slow.get(2).has("previous_state"));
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
		recorder = PerformanceRecorder.startIfEnabled(context, false);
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
