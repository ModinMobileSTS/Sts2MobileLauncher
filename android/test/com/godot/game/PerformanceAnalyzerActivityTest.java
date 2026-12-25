package com.godot.game;

import android.app.Application;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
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

	@Test public void devicePowerIgnoresVisibilityAndLeavesThePluggedPartOfTheChartBlank() throws Exception {
		String text = """
			{"event":"session_start","schema":2}
			{"event":"system","elapsed_ns":0,"plugged":0,"battery_status":3,"battery_mv":4000,"battery_current_ua":-1000000}
			{"event":"frames","samples":[[1000000000,50000000,1,1,0],[2000000000,1,1,1,0],[4000000000,1,1,1,-1]],"state_runs":[{"sample_index":0,"end_sample_index":0,"visibility":"visible"}]}
			{"event":"system","elapsed_ns":1000000000,"plugged":0,"battery_status":3,"battery_mv":4000,"battery_current_ua":-1000000}
			{"event":"system","elapsed_ns":2000000000,"plugged":1,"battery_status":2,"battery_mv":4000,"battery_current_ua":-1000000}
			{"event":"system","elapsed_ns":3000000000,"plugged":0,"battery_status":3,"battery_mv":4000,"battery_current_ua":-1000000}
			{"event":"system","elapsed_ns":4000000000,"plugged":0,"battery_status":3,"battery_mv":4000,"battery_current_ua":-1000000}
			{"event":"session_end"}
			""";
		View root = open(RuntimeEnvironment.getApplication().getFilesDir(), text);
		await(root, "Confirmed visible only").performClick();
		await(root, "Frame details").performClick();
		Dialog dialog = ShadowDialog.getLatestDialog();
		await(dialog.getWindow().getDecorView(), "4 W");
		dialog.dismiss();
		((TabLayout) find(root, TabLayout.class)).getTabAt(2).select();
		for (String value : new String[]{"50% covered", "2.22 mWh", "4000 mJ", "0.25 FPS/W", "Power over time"}) await(root, value);
		View trend = find(root, PerformanceDetails.MiniSparklineView.class);
		Bitmap pixels = Bitmap.createBitmap(trend.getWidth(), trend.getHeight(), Bitmap.Config.ARGB_8888);
		trend.draw(new Canvas(pixels));
		int w = pixels.getWidth(), y = pixels.getHeight() / 2;
		assertTrue(Color.alpha(pixels.getPixel(w / 8, y)) > 0);
		assertEquals(0, Color.alpha(pixels.getPixel(w / 2, y)));
		assertTrue(Color.alpha(pixels.getPixel(w * 7 / 8, y)) > 0);
		assertEquals(text, FileBrowserSupport.readTextFile(source));
	}

	@Test @Config(qualifiers = "zh-rCN-w360dp-h720dp-mdpi")
	public void inferredCurrentUnitsMatchOnDeviceAndNearestFrameSample() throws Exception {
		String record = """
			{"event":"session_start","schema":1}
			{"event":"system","elapsed_ns":0,"plugged":0,"battery_status":3,"battery_mv":4000,"battery_current_ua":750}
			{"event":"frames","samples":[[980000000,50000000,1,1,0]]}
			{"event":"system","elapsed_ns":1000000000,"plugged":0,"battery_status":3,"battery_mv":4000,"battery_current_ua":1250}
			""";
		View root = open(RuntimeEnvironment.getApplication().getFilesDir(), record);
		await(root, "帧详情").performClick();
		Dialog dialog = ShadowDialog.getLatestDialog();
		View sheet = dialog.getWindow().getDecorView();
		await(sheet, "1250 mA");
		await(sheet, "5 W");
		dialog.dismiss();
		((TabLayout) find(root, TabLayout.class)).getTabAt(2).select();
		await(root, "750 – 1250 mA");
		await(root, "mA · 正值放电");
		assertNotNull(findExact(root, "4 W"));
		assertNull(find(root, "请断开电源"));
		assertEquals(record, FileBrowserSupport.readTextFile(source));
	}

	@Test public void pluggedRecordingExplainsWhyBatteryPowerIsNotDevicePower() throws Exception {
		View root = open(RuntimeEnvironment.getApplication().getFilesDir(), """
			{"event":"session_start","schema":2}
			{"event":"system","elapsed_ns":0,"plugged":4,"battery_status":3,"battery_mv":4000,"battery_current_ua":1000000}
			{"event":"system","elapsed_ns":1000000000,"plugged":4,"battery_status":3,"battery_mv":4000,"battery_current_ua":1000000}
			""");
		await(root, "No frame samples");
		((TabLayout) find(root, TabLayout.class)).getTabAt(2).select();
		await(root, host.get().getString(R.string.perf_power_external));
		assertNull(findExact(root, "4 W"));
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
		await(root, host.get().getString(R.string.perf_power_unavailable));
		assertNull(findExact(root, host.get().getString(R.string.perf_power_mean)));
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
