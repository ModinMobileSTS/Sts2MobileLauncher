package com.godot.game;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.opengl.EGL14;
import android.opengl.GLES20;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** One foreground epoch. The staged Godot render loops call the four public hooks directly. */
public final class PerformanceRecorder {
	private static final String TAG = "Sts2Perf";
	private static final int KEEP_FILES = 8;
	private static final long SEGMENT_BYTES = 16L * 1024 * 1024;
	private static final AtomicReference<PerformanceRecorder> active = new AtomicReference<>();

	private final Context context;
	private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread thread = new Thread(r, "Sts2PerfWriter");
		thread.setPriority(Thread.NORM_PRIORITY - 2);
		return thread;
	});
	private Future<?> finishing;
	private Batch pending = new Batch();
	private Batch writing = new Batch();

	// Only the engine's render thread touches the in-progress frame. A resume
	// creates a fresh recorder so an old swap cannot complete a new frame.
	private Thread frameThread;
	private long startNs, startCpuNs, swapStartNs;
	private long previousNs = -1;
	private boolean previousVulkan;
	private volatile String gpu;

	// Owned by the single writer. Never perform IO or formatting under the batch lock.
	private BufferedWriter writer;
	private File output;
	private boolean failed;
	private final long[] intervals = new long[Batch.CAPACITY];
	private long count, totalNs, maxNs, frames, dropped, errors;

	private PerformanceRecorder(Context context) {
		this.context = context.getApplicationContext();
	}

	static File recordsDirectory(Context context) throws IOException {
		File directory = new File(context.getFilesDir().getCanonicalFile(), "performance-records");
		if (!directory.equals(directory.getCanonicalFile())) throw new IOException("Invalid recording directory");
		FileBrowserSupport.ensureDirectory(directory);
		return directory;
	}

	static PerformanceRecorder startIfEnabled(Context context) {
		if (!ExtraSettingsPreferences.isPerformanceRecordingEnabled(context)) return null;
		PerformanceRecorder recorder = new PerformanceRecorder(context);
		PerformanceRecorder previous = active.getAndSet(recorder);
		if (previous != null) previous.stop();
		recorder.worker.scheduleWithFixedDelay(() -> recorder.flush(false), 0, 1, TimeUnit.SECONDS);
		return recorder;
	}

	synchronized Future<?> stop() {
		if (finishing == null) {
			active.compareAndSet(this, null);
			finishing = worker.submit(() -> flush(true));
			worker.shutdown();
		}
		return finishing;
	}

	public static void beginFrame() {
		PerformanceRecorder r = active.get();
		if (r == null) return;
		r.frameThread = Thread.currentThread();
		r.swapStartNs = -1;
		r.startCpuNs = Debug.threadCpuTimeNanos();
		r.startNs = SystemClock.elapsedRealtimeNanos();
	}

	public static void beforeSwap() {
		PerformanceRecorder r = active.get();
		if (r != null && r.frameThread == Thread.currentThread()) r.swapStartNs = SystemClock.elapsedRealtimeNanos();
	}

	public static void afterSwap(int status) {
		PerformanceRecorder r = active.get();
		if (r == null || r.frameThread != Thread.currentThread() || r.swapStartNs < 0) return;
		r.finishFrame(false, status == EGL14.EGL_SUCCESS);
		if (status == EGL14.EGL_SUCCESS && r.gpu == null) {
			r.gpu = GLES20.glGetString(GLES20.GL_RENDERER) + " / " + GLES20.glGetString(GLES20.GL_VERSION);
		}
	}

	public static void afterVulkanStep() {
		PerformanceRecorder r = active.get();
		if (r != null && r.frameThread == Thread.currentThread()) r.finishFrame(true, true);
	}

	private void finishFrame(boolean vulkan, boolean success) {
		long endNs = SystemClock.elapsedRealtimeNanos();
		long cpuNs = Debug.threadCpuTimeNanos() - startCpuNs;
		frameThread = null;
		synchronized (this) {
			if (active.get() != this) return;
			if (!success) {
				pending.errors++;
				previousNs = -1;
				return;
			}
			long interval = previousNs < 0 || previousVulkan != vulkan ? -1 : endNs - previousNs;
			previousNs = endNs;
			previousVulkan = vulkan;
			if (pending.size == Batch.CAPACITY) {
				pending.dropped++;
				return;
			}
			int index = pending.size++ * Batch.WIDTH;
			pending.data[index] = endNs;
			pending.data[index + 1] = interval;
			pending.data[index + 2] = (vulkan ? endNs : swapStartNs) - startNs;
			pending.data[index + 3] = cpuNs;
			pending.data[index + 4] = vulkan ? -1 : endNs - swapStartNs;
		}
	}

	private static final class Batch {
		static final int CAPACITY = 512;
		static final int WIDTH = 5;
		final long[] data = new long[CAPACITY * WIDTH];
		int size, dropped, errors;
	}

	private void flush(boolean last) {
		if (failed) return;
		try {
			if (writer == null) openSegment();
			synchronized (this) {
				Batch spare = writing;
				writing = pending;
				pending = spare;
			}
			writeFrames(writing);
			writing.size = writing.dropped = writing.errors = 0;
			line(systemSample());
			writer.flush();
			if (last || output.length() >= SEGMENT_BYTES) {
				JSONObject footer = new JSONObject().put("event", "session_end").put("reason", last ? "paused" : "rotated")
					.put("frames", frames).put("dropped_samples", dropped).put("egl_errors", errors);
				if (totalNs > 0) footer.put("fps", count * 1e9 / totalNs).put("max_ms", maxNs / 1e6);
				line(footer);
				writer.close();
				writer = null;
			}
		} catch (IOException | JSONException | RuntimeException e) {
			failed = true;
			stop();
			if (writer != null) {
				try { writer.close(); } catch (IOException close) { e.addSuppressed(close); }
			}
			Log.w(TAG, "Performance recording stopped", e);
			new Handler(Looper.getMainLooper()).post(() ->
				Toast.makeText(context, R.string.performance_recording_failed, Toast.LENGTH_LONG).show());
		}
	}

	private void openSegment() throws IOException, JSONException {
		File directory = recordsDirectory(context);
		String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(new Date());
		output = File.createTempFile("performance-" + stamp + "-", ".jsonl", directory);
		writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(output), StandardCharsets.UTF_8));
		count = totalNs = maxNs = frames = dropped = errors = 0;
		JSONObject header = new JSONObject().put("event", "session_start").put("schema", 1)
			.put("wall_time_ms", System.currentTimeMillis()).put("elapsed_ns", SystemClock.elapsedRealtimeNanos())
			.put("package", context.getPackageName()).put("version", BuildConfig.VERSION_NAME).put("code", BuildConfig.VERSION_CODE)
			.put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT)
			.put("renderer_setting", RendererPreference.getSelectedRenderer(context))
			.put("measurement", "GLES successful EGL swap return; swap_ns=-1: Vulkan GodotLib.step return. Not presentation or GPU time.")
			.put("columns", new JSONArray().put("elapsed_ns").put("interval_ns").put("render_ns").put("thread_cpu_ns").put("swap_ns"));
		if (Build.VERSION.SDK_INT >= 31) header.put("soc", Build.SOC_MODEL);
		File settings = new ExtraSettingsRepository(context).getSettingsFile();
		if (settings.isFile()) {
			try {
				JSONObject config = new JSONObject(FileBrowserSupport.readTextFile(settings));
				JSONObject resolution = config.optJSONObject("fullscreen_render_size");
				header.put("fps_limit", config.optInt("fps_limit", -1)).put("msaa", config.optInt("msaa", -1))
					.put("combat_scale", config.optBoolean(ExtraSettingsRepository.KEY_COMBAT_RENDER_SCALE_ENABLED, true));
				if (resolution != null) header.put("render_width", resolution.optInt("X")).put("render_height", resolution.optInt("Y"));
			} catch (IOException | JSONException e) {
				Log.w(TAG, "Cannot read graphics settings for recording");
			}
		}
		line(header);
		File[] older = directory.listFiles(file -> !file.equals(output) && file.isFile()
			&& file.getName().matches("performance-[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9]+\\.jsonl"));
		if (older != null && older.length >= KEEP_FILES) {
			Arrays.sort(older, Comparator.comparingLong(File::lastModified).reversed());
			for (int i = KEEP_FILES - 1; i < older.length; i++) {
				if (!older[i].delete()) Log.w(TAG, "Could not prune old performance recording");
			}
		}
	}

	private void writeFrames(Batch batch) throws IOException, JSONException {
		if (batch.size + batch.errors + batch.dropped == 0) return;
		int n = 0;
		long sum = 0;
		StringBuilder rows = new StringBuilder(batch.size * 60);
		for (int i = 0; i < batch.size * Batch.WIDTH; i += Batch.WIDTH) {
			long interval = batch.data[i + 1];
			if (interval > 0) {
				intervals[n++] = interval;
				sum += interval;
			}
			if (i != 0) rows.append(',');
			rows.append('[').append(batch.data[i]);
			for (int j = 1; j < Batch.WIDTH; j++) rows.append(',').append(batch.data[i + j]);
			rows.append(']');
		}
		JSONObject stats = new JSONObject().put("event", "frames").put("dropped_samples", batch.dropped).put("egl_errors", batch.errors);
		if (n > 0) {
			Arrays.sort(intervals, 0, n);
			stats.put("fps", n * 1e9 / sum).put("p99_ms", intervals[(99 * n - 1) / 100] / 1e6).put("max_ms", intervals[n - 1] / 1e6);
			maxNs = Math.max(maxNs, intervals[n - 1]);
		}
		count += n;
		totalNs += sum;
		frames += batch.size;
		dropped += batch.dropped;
		errors += batch.errors;
		String prefix = stats.toString();
		writer.write(prefix, 0, prefix.length() - 1);
		writer.write(",\"samples\":[");
		writer.write(rows.toString());
		writer.write("]}\n");
	}

	private JSONObject systemSample() throws JSONException {
		JSONObject sample = new JSONObject().put("event", "system").put("elapsed_ns", SystemClock.elapsedRealtimeNanos())
			.put("cpu_process_ms", Process.getElapsedCpuTime()).put("native_heap_bytes", Debug.getNativeHeapAllocatedSize())
			.put("java_heap_bytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()).put("gles_driver", gpu);
		try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/status"))) {
			String row;
			while ((row = reader.readLine()) != null) {
				if (row.startsWith("VmRSS:") || row.startsWith("VmHWM:") || row.startsWith("VmSwap:") || row.startsWith("RssAnon:")) {
					String[] parts = row.split("\\s+");
					if (parts.length >= 2) sample.put(parts[0].replace(":", "_kb"), Long.parseLong(parts[1]));
				}
			}
		} catch (IOException | SecurityException | NumberFormatException unavailable) {
			// Some kernels omit these counters. Missing fields are not zeroes.
		}
		Display display = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
		if (display != null) {
			Display.Mode mode = display.getMode();
			sample.put("display_hz", display.getRefreshRate()).put("width", mode.getPhysicalWidth()).put("height", mode.getPhysicalHeight());
		}
		try {
			Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
			if (battery != null) {
				sample.put("plugged", battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1))
					.put("battery_status", battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1))
					.put("battery_mv", battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1))
					.put("battery_temp_deci_c", battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1));
			}
			BatteryManager manager = context.getSystemService(BatteryManager.class);
			if (manager != null) {
				int current = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
				if (current != Integer.MIN_VALUE) sample.put("battery_current_ua", current);
			}
			if (Build.VERSION.SDK_INT >= 29) sample.put("thermal_status", context.getSystemService(PowerManager.class).getCurrentThermalStatus());
		} catch (SecurityException | UnsupportedOperationException unavailable) {
			// Vendor power telemetry is optional.
		}
		return sample;
	}

	private void line(JSONObject json) throws IOException {
		writer.write(json.toString());
		writer.newLine();
	}
}
