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
