package com.godot.game;

import android.app.Application;
import android.app.Dialog;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.google.android.material.tabs.TabLayout;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class,
	qualifiers = "en-rUS-w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class PerformanceAnalyzerActivityTest {
	private static final String RECORD = """
		{"event":"session_start","schema":2,"model":"Sample phone","slow_frame_threshold_ns":16670000,"columns":["elapsed_ns","interval_ns","render_ns","thread_cpu_ns","swap_ns"]}
		{"event":"frames","first_frame_id":21,"state_runs":[{"sample_index":0,"end_sample_index":0,"visibility":"startup"},{"sample_index":1,"end_sample_index":1,"visibility":"visible"}],"samples":[[500000000,500000000,400000000,200000000,10000000],[525000000,25000000,20000000,10000000,1000000]],"slow_attribution":[{"elapsed_ns":525000000,"frame_id":22,"dominant":"measured","state":{"room":"TestRoom"},"previous_state":{"action":"PlayCard"},"phases":[{"phase":"mono.jit","exclusive_ns":18000000,"count":2,"detail":"TestMethod"}]}]}
		{"event":"system","elapsed_ns":530000000,"VmRSS_kb":131072,"battery_temp_deci_c":345}
		{"event":"frames","samples":[[550000000,25000000,20000000,10000000,1000000]]}
		{"event":"frames","samples":[
		""";
	private ActivityController<PerformanceAnalyzerActivity> host;
	private File source;

	private View open(File dir, String content) throws Exception {
		source = File.createTempFile("performance-", ".jsonl", dir);
		FileBrowserSupport.writeTextFile(source, content);
		host = Robolectric.buildActivity(PerformanceAnalyzerActivity.class,
			PerformanceAnalyzerActivity.createIntent(RuntimeEnvironment.getApplication(), source));
		host.setup();
		return host.get().getWindow().getDecorView();
	}

	@After public void close() throws Exception {
		if (host != null) host.close();
		if (source != null) Files.deleteIfExists(source.toPath());
	}

	@Test public void filteringAndDrillingIntoATruncatedRecordKeepsTheCorrectBatchAndFrame() throws Exception {
		View root = open(RuntimeEnvironment.getApplication().getFilesDir(), RECORD);
		await(root, "Frames: 3 · Valid intervals: 3");
		await(root, host.get().getString(R.string.perf_incomplete));
		View inspect = await(root, "Frame details");
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(64));
		assertTrue(inspect.getWidth() >= 48 && inspect.getHeight() >= 48);
		assertTrue(inspect.getWidth() < root.getWidth());
		PerformanceTimeline chart = (PerformanceTimeline) find(root, PerformanceTimeline.class);
		assertTrue(chart.getWidth() > 200);
		assertEquals(PerformanceTimeline.Mode.PEAK_MS, chart.getMode());
		findExact(root, "FPS").performClick();
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
		assertEquals(PerformanceTimeline.Mode.FPS, chart.getMode());
		findExact(root, "Peak ms").performClick();
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
		assertEquals(PerformanceTimeline.Mode.PEAK_MS, chart.getMode());
		await(root, "Confirmed visible only").performClick();
		await(root, "Frames: 1 · Valid intervals: 1");
		await(root, "Frame details").performClick();
		Dialog dialog = ShadowDialog.getLatestDialog();
		View sheet = dialog.getWindow().getDecorView();
		for (String expected : new String[]{"#22", "TestMethod", "TestRoom", "PlayCard", "34.5 °C", "128 MiB"}) await(sheet, expected);
		dialog.dismiss();
		TabLayout tabs = (TabLayout) find(root, TabLayout.class);
		tabs.getTabAt(1).select();
		await(root, "mono.jit");
		assertNull(find(root, "500 ms"));
		await(root, "Measured phases (1)").performClick();
		await(root, "mono.jit");
		tabs.getTabAt(2).select();
		await(root, "Sample phone");
		assertNull(findExact(root, host.get().getString(R.string.perf_power_saving)));
		await(root, "34.5 °C");
		assertEquals(RECORD, FileBrowserSupport.readTextFile(source));
	}

	@Test public void refusesFilesOutsideThePrivateBrowserRoot() throws Exception {
		View root = open(RuntimeEnvironment.getApplication().getCacheDir(), RECORD);
		await(root, host.get().getString(R.string.perf_failed));
		assertNull(find(root, "Sample phone"));
	}

	@Test public void sessionWithoutFramesStillShowsDeviceSamples() throws Exception {
		View root = open(RuntimeEnvironment.getApplication().getFilesDir(), """
			{"event":"session_start","schema":2,"android_power_saving_mode":true}
			{"event":"system","elapsed_ns":1000,"battery_current_ua":-750000}
			{"event":"session_end"}
			""");
		await(root, host.get().getString(R.string.perf_empty));
		((TabLayout) find(root, TabLayout.class)).getTabAt(2).select();
		await(root, "-750 mA");
		assertNotNull(findExact(root, host.get().getString(R.string.perf_power_saving)));
		assertNotNull(findExact(root, host.get().getString(R.string.perf_enabled)));
	}

	private static View await(View root, String title) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		do {
			shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
			View result = find(root, title);
			if (result != null) return result;
			Thread.sleep(5);
		} while (System.nanoTime() < deadline);
		throw new AssertionError("Missing: " + title);
	}

	private static View find(View view, Object target) {
		if (target instanceof Class<?> type && type.isInstance(view)) return view;
		if (view instanceof TextView text && text.getText().toString().contains(target.toString())) return text;
		if (view instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); i++) {
				View match = find(group.getChildAt(i), target);
				if (match != null) return match;
			}
		}
		return null;
	}

	private static View findExact(View view, String target) {
		if (view instanceof TextView text && target.equals(text.getText().toString())) return text;
		if (view instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); i++) {
				View match = findExact(group.getChildAt(i), target);
				if (match != null) return match;
			}
		}
		return null;
	}
}
