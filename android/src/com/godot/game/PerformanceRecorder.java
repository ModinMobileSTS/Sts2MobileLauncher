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
	private static final long SLOW_FRAME_NS = 16_670_000L;
	private static final AtomicReference<PerformanceRecorder> active = new AtomicReference<>();

	private static native long nativeStart();
	private static native void nativeStop(long epoch);
	private static native void nativeBeginFrame(long epoch);
	private static native int nativeReadMemory(long epoch, long[] metrics, byte[] reasons);
	private static native int nativeFinishFrame(long epoch, String[] names, long[] draw, String[] labels, long[] values);

	private static long startTrace() {
		try {
			System.loadLibrary("sts2_frame_trace");
			return nativeStart();
		} catch (UnsatisfiedLinkError | SecurityException unavailable) {
			return 0; // Keep the five base measurements without managed spans.
		}
	}

	private final long traceEpoch;
	private final boolean powerSavingModeAtLaunch;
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
	private final FrameState.Probe probe = new FrameState.Probe();
	private final MemoryProbe memory = new MemoryProbe();
	private FrameState previousState;
	private long frameId;
	private final long sessionNs = SystemClock.elapsedRealtimeNanos();
	private volatile String gpu;

	// Owned by the single writer. Never perform IO or formatting under the batch lock.
	private BufferedWriter writer;
	private File output;
	private boolean failed;
	private final long[] intervals = new long[Batch.CAPACITY];
	private long count, totalNs, maxNs, frames, dropped, errors;

	private PerformanceRecorder(Context context, boolean powerSavingModeAtLaunch) {
		this.context = context.getApplicationContext();
		this.powerSavingModeAtLaunch = powerSavingModeAtLaunch;
		traceEpoch = startTrace();
	}

	static File recordsDirectory(Context context) throws IOException {
		File directory = new File(context.getFilesDir().getCanonicalFile(), "performance-records");
		if (!directory.equals(directory.getCanonicalFile())) throw new IOException("Invalid recording directory");
		FileBrowserSupport.ensureDirectory(directory);
		return directory;
	}

	static PerformanceRecorder startIfEnabled(Context context, boolean powerSavingModeAtLaunch) {
		if (!ExtraSettingsPreferences.isPerformanceRecordingEnabled(context)) return null;
		PerformanceRecorder recorder = new PerformanceRecorder(context, powerSavingModeAtLaunch);
		PerformanceRecorder previous = active.getAndSet(recorder);
		if (previous != null) previous.stop();
		recorder.worker.scheduleWithFixedDelay(() -> recorder.flush(false), 0, 1, TimeUnit.SECONDS);
		return recorder;
	}

	synchronized Future<?> stop() {
		if (finishing == null) {
			active.compareAndSet(this, null);
			if (traceEpoch != 0) nativeStop(traceEpoch);
			finishing = worker.submit(() -> flush(true));
			worker.shutdown();
		}
		return finishing;
	}

	private static int windowState() {
		return (GodotApp.isGameWindowInteractive() ? FrameState.FOCUSED : 0)
			| (GodotApp.isNativeLoadingScreenAttached() ? FrameState.SPLASH : 0);
	}

	public static void beginFrame() {
		GameHangWatchdog.beginFrame();
		PerformanceRecorder r = active.get();
		if (r == null) return;
		if (r.frameThread != null) r.memory.previousBytes = -1; // abandoned draw
		r.frameThread = Thread.currentThread();
		r.swapStartNs = -1;
		r.probe.windowStart = windowState();
		r.startCpuNs = Debug.threadCpuTimeNanos();
		r.startNs = SystemClock.elapsedRealtimeNanos();
		if (r.traceEpoch != 0) nativeBeginFrame(r.traceEpoch);
	}

	public static void beforeSwap() {
		GameHangWatchdog.phase("egl_swap");
		PerformanceRecorder r = active.get();
		if (r != null && r.frameThread == Thread.currentThread()) r.swapStartNs = SystemClock.elapsedRealtimeNanos();
	}

	public static void afterSwap(int status) {
		GameHangWatchdog.phase("between_frames");
		PerformanceRecorder r = active.get();
		if (r == null || r.frameThread != Thread.currentThread() || r.swapStartNs < 0) return;
		r.finishFrame(false, status == EGL14.EGL_SUCCESS);
		if (status == EGL14.EGL_SUCCESS && r.gpu == null) {
			r.gpu = GLES20.glGetString(GLES20.GL_RENDERER) + " / " + GLES20.glGetString(GLES20.GL_VERSION);
		}
	}

	public static void afterVulkanStep() {
		GameHangWatchdog.phase("between_frames");
		PerformanceRecorder r = active.get();
		if (r != null && r.frameThread == Thread.currentThread()) r.finishFrame(true, true);
	}

	private void finishFrame(boolean vulkan, boolean success) {
		long endNs = SystemClock.elapsedRealtimeNanos();
		long cpuNs = Debug.threadCpuTimeNanos() - startCpuNs;
		frameThread = null;
		long interval = previousNs < 0 || previousVulkan != vulkan ? -1 : endNs - previousNs;
		int windowEnd = windowState();
		Evidence evidence = null;
		probe.data[0] = 0;
		if (traceEpoch != 0) {
			if (success) memory.read(traceEpoch, interval >= 0);
			if (success && duration(interval, endNs - startNs) > SLOW_FRAME_NS) {
				evidence = new Evidence();
				evidence.size = nativeFinishFrame(traceEpoch, probe.names, probe.data, evidence.labels, evidence.values);
			} else {
				nativeFinishFrame(traceEpoch, probe.names, success ? probe.data : null, null, null);
			}
		}
		FrameState before = interval < 0 ? null : previousState;
		FrameState state = success ? probe.snapshot(before, windowEnd) : null;
		synchronized (this) {
			if (active.get() != this) return;
			if (!success) {
				pending.errors++;
				previousNs = -1;
				return;
			}
			previousNs = endNs;
			previousVulkan = vulkan;
			previousState = state;
			frameId++;
			if (pending.size == Batch.CAPACITY) {
				pending.dropped++;
				return;
			}
			if (pending.size == 0) pending.firstId = frameId;
			pending.states[pending.size] = state;
			pending.before[pending.size] = before;
			pending.processFrames[pending.size] = probe.processFrame();
			pending.drawTimes[pending.size] = probe.drawNs();
			pending.evidence[pending.size] = evidence;
			if (traceEpoch != 0) pending.memory.add(pending.size, memory);
			int index = pending.size++ * Batch.WIDTH;
			pending.data[index] = endNs;
			pending.data[index + 1] = interval;
			pending.data[index + 2] = (vulkan ? endNs : swapStartNs) - startNs;
			pending.data[index + 3] = cpuNs;
			pending.data[index + 4] = vulkan ? -1 : endNs - swapStartNs;
		}
	}

	private static long duration(long interval, long wall) {
		return interval < 0 ? wall : interval;
	}

	// Only slow frames need a full copy of the phase table.
	static final class Evidence {
		private static final int MAX_PHASES = 40; // frame_trace.c
		final String[] labels = new String[2 + 2 * MAX_PHASES]; // context then phase/detail pairs
		final long[] values = new long[1 + 5 * MAX_PHASES]; // dropped then exclusive/count/slowest/start/wall
		int size;
	}

	// Layout shared with frame_trace.c. No strings, boxing or per-frame buffers
	// on the render thread. The allocation baseline outlives a batch, not a pause.
	static final class MemoryProbe {
		static final int COUNTERS = 10, MAX_GC = 8, GC_WIDTH = 7, REASON_BYTES = 64;
		final long[] metrics = new long[COUNTERS + MAX_GC * GC_WIDTH];
		final byte[] reasons = new byte[MAX_GC * REASON_BYTES];
		int events;
		private long previousBytes = -1;
		private Thread previousThread;
		private boolean unavailable;

		void read(long epoch, boolean continuous) {
			metrics[0] = -1;
			metrics[4] = -1;
			metrics[8] = metrics[9] = -1;
			if (!unavailable) {
				try {
					events = nativeReadMemory(epoch, metrics, reasons);
				} catch (UnsatisfiedLinkError oldCollector) {
					unavailable = true;
				}
			}
			finish(continuous);
		}

		void finish(boolean continuous) {
			long bytes = metrics[0];
			Thread thread = Thread.currentThread();
			if (bytes < 0) metrics[1] = -1; // missing snapshot, not a zero-allocation frame
			metrics[0] = continuous && previousThread == thread && previousBytes >= 0 && bytes >= previousBytes
				? bytes - previousBytes : -1;
			previousThread = thread;
			previousBytes = bytes;
		}
	}

	static final class MemoryBatch {
		private static final int CAPACITY = 256; // pauses per writer batch, independent of frame capacity
		private final long[] counters = new long[Batch.CAPACITY * MemoryProbe.COUNTERS];
		private final int[] indices = new int[CAPACITY];
		private final long[] events = new long[CAPACITY * MemoryProbe.GC_WIDTH];
		private final byte[] reasons = new byte[CAPACITY * MemoryProbe.REASON_BYTES];
		private int size, dropped;
		private boolean sampled, coreClr, selection;

		void add(int index, MemoryProbe probe) {
			int offset = index * MemoryProbe.COUNTERS;
			if (probe.metrics[1] < 0) counters[offset + 1] = -1;
			else {
				sampled = true;
				coreClr |= probe.metrics[4] >= 0;
				selection |= probe.metrics[8] >= 0 || probe.metrics[9] >= 0;
				System.arraycopy(probe.metrics, 0, counters, offset, MemoryProbe.COUNTERS);
			}
			if (probe.events == 0) return;
			int n = Math.min(probe.events, Math.min(MemoryProbe.MAX_GC, CAPACITY - size));
			Arrays.fill(indices, size, size + n, index);
			System.arraycopy(probe.metrics, MemoryProbe.COUNTERS, events, size * MemoryProbe.GC_WIDTH, n * MemoryProbe.GC_WIDTH);
			System.arraycopy(probe.reasons, 0, reasons, size * MemoryProbe.REASON_BYTES, n * MemoryProbe.REASON_BYTES);
			size += n;
			dropped += probe.events - n;
		}

		void describeSelection(JSONObject batch, long firstId, int frames) throws JSONException {
			if (!selection) return;
			JSONArray markers = new JSONArray();
			for (int i = 0; i < frames; ++i) {
				int offset = i * MemoryProbe.COUNTERS;
				if (counters[offset + 1] < 0) continue;
				long visible = counters[offset + 8], interactive = counters[offset + 9];
				if (visible < 0 && interactive < 0) continue;
				JSONObject marker = new JSONObject().put("frame_id", firstId + i).put("sample_index", i);
				if (visible >= 0) marker.put("first_visible_us", visible);
				if (interactive >= 0) marker.put("first_interactive_us", interactive);
				markers.put(marker);
			}
			batch.put("card_selection", markers);
		}

		void describeGc(JSONObject batch, long firstId) throws JSONException {
			if (size == 0) return;
			JSONArray pauses = new JSONArray();
			for (int i = 0; i < size; i++) {
				int offset = i * MemoryProbe.GC_WIDTH;
				int start = i * MemoryProbe.REASON_BYTES, length = 0;
				while (length < MemoryProbe.REASON_BYTES && reasons[start + length] != 0) length++;
				pauses.put(new JSONObject().put("frame_id", firstId + indices[i]).put("sample_index", indices[i])
					.put("start_ns", events[offset]).put("end_ns", events[offset + 1])
					.put("generation", events[offset + 2]).put("stage", events[offset + 3]).put("cycle", events[offset + 4])
					.put("reason", new String(reasons, start, length, StandardCharsets.US_ASCII))
					.put("heap_before_bytes", events[offset + 5]).put("heap_after_bytes", events[offset + 6]));
			}
			batch.put("gc_events", pauses).put("dropped_gc_events", dropped);
		}

		// Parallel to samples, preserving the original five-column timing ABI.
		void appendSamples(StringBuilder rows, int frames) {
			if (!sampled) return;
			rows.append("],\"managed_samples\":[");
			appendCounters(rows, frames, 0);
			if (coreClr) {
				rows.append("],\"coreclr_samples\":[");
				appendCounters(rows, frames, 4);
			}
		}

		private void appendCounters(StringBuilder rows, int frames, int offset) {
			for (int i = 0; i < frames * MemoryProbe.COUNTERS; i += MemoryProbe.COUNTERS) {
				if (i != 0) rows.append(',');
				int base = i + offset;
				if (counters[i + 1] < 0 || (offset != 0 && counters[base] < 0)) rows.append("null");
				else rows.append('[').append(counters[base]).append(',').append(counters[base + 1])
					.append(',').append(counters[base + 2]).append(',').append(counters[base + 3]).append(']');
			}
		}

		void clear() {
			sampled = coreClr = selection = false;
			size = dropped = 0;
		}
	}

	private static final class Batch {
		static final int CAPACITY = 512;
		static final int WIDTH = 5;
		final MemoryBatch memory = new MemoryBatch();
		final long[] data = new long[CAPACITY * WIDTH];
		final Evidence[] evidence = new Evidence[CAPACITY];
		final FrameState[] states = new FrameState[CAPACITY], before = new FrameState[CAPACITY];
		final long[] processFrames = new long[CAPACITY], drawTimes = new long[CAPACITY];
		long firstId;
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
			writing.memory.clear();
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
		String gcParams = android.system.Os.getenv("MONO_GC_PARAMS");
		JSONObject header = new JSONObject().put("event", "session_start").put("schema", 2)
			.put("session_elapsed_ns", sessionNs)
			.put("wall_time_ms", System.currentTimeMillis()).put("elapsed_ns", SystemClock.elapsedRealtimeNanos())
			.put("package", context.getPackageName()).put("version", BuildConfig.VERSION_NAME).put("code", BuildConfig.VERSION_CODE)
			.put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT)
			.put("renderer_setting", RendererPreference.getSelectedRenderer(context))
			.put(ExtraSettingsRepository.KEY_POWER_SAVING_MODE, powerSavingModeAtLaunch)
			.put("measurement", "GLES successful EGL swap return; swap_ns=-1: Vulkan GodotLib.step return. Not presentation or GPU time.")
			.put("slow_frame_threshold_ns", SLOW_FRAME_NS)
			.put("frame_trace_available", traceEpoch != 0)
			.put("managed_runtime", android.system.Os.getenv("STS2_MANAGED_RUNTIME"))
			.put("mono_gc_params", gcParams == null ? JSONObject.NULL : gcParams)
			.put("managed_columns", new JSONArray().put("main_allocated_bytes").put("total_allocated_bytes")
				.put("gc_gen0_count").put("gc_gen1_count"))
			.put("coreclr_columns", new JSONArray().put("thread_jit_total_ns").put("thread_jit_method_count")
				.put("gc_pause_total_ns").put("gc_gen2_count"))
			.put("columns", new JSONArray().put("elapsed_ns").put("interval_ns").put("render_ns").put("thread_cpu_ns").put("swap_ns"));
		FrameState.describe(header);
		LaunchProfileManager.LaunchProfile profile = new LaunchProfileManager(context).getSelectedProfile();
		if (profile != null) {
			header.put("selected_compat_target", profile.compatTargetId);
			if (profile.payload != null) header.put("game_version", profile.payload.version);
		}
		if (Build.VERSION.SDK_INT >= 31) header.put("soc", Build.SOC_MODEL);
		File settings = new ExtraSettingsRepository(context).getSettingsFile();
		if (settings.isFile()) {
			try {
				JSONObject config = new JSONObject(FileBrowserSupport.readTextFile(settings));
				JSONObject resolution = config.optJSONObject("fullscreen_render_size");
				for (String key : new String[]{ExtraSettingsRepository.KEY_LOW_LEVEL_OPTIMIZATION_ENABLED,
						ExtraSettingsRepository.KEY_OPTIMIZATION_GLES_ENABLED, ExtraSettingsRepository.KEY_OPTIMIZATION_COMBAT_CODE_ENABLED,
						ExtraSettingsRepository.KEY_OPTIMIZATION_VFX_ENABLED, ExtraSettingsRepository.KEY_OPTIMIZATION_LEARNING_ENABLED}) {
					header.put(key, config.optBoolean(key, true));
				}
				header.put("fps_limit", config.optInt("fps_limit", -1)).put("msaa", config.optInt("msaa", -1))
					.put("combat_scale", config.optBoolean(ExtraSettingsRepository.KEY_COMBAT_RENDER_SCALE_ENABLED, false))
					.put("combat_scale_percent", ExtraSettingsRepository.getCombatRenderScalePercent(config));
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
		StringBuilder rows = new StringBuilder(batch.size * (batch.memory.sampled ? 96 : 60));
		StringBuilder slow = null;
		JSONArray runs = new JSONArray();
		JSONObject openRun = null;
		FrameState lastState = null;
		String lastVisibility = null;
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
			int index = i / Batch.WIDTH;
			FrameState state = batch.states[index], before = batch.before[index];
			batch.states[index] = batch.before[index] = null;
			String visibility = state.visibility(before);
			long process = batch.processFrames[index];
			// Each batch starts a fresh run, including across file rotations. A
			// discontinuity in Godot's counter must not be interpolated away.
			if (index == 0 || state != lastState || !visibility.equals(lastVisibility)
					|| (process >= 0 && process != batch.processFrames[index - 1] + 1)) {
				if (openRun != null) openRun.put("end_sample_index", index - 1).put("end_frame_id", batch.firstId + index - 1);
				openRun = state.json().put("sample_index", index).put("frame_id", batch.firstId + index)
					.put("visibility", visibility).put("process_frame", process);
				runs.put(openRun);
				lastState = state;
				lastVisibility = visibility;
			}
			long render = batch.data[i + 2], swap = batch.data[i + 4];
			if (duration(interval, render + Math.max(0, swap)) <= SLOW_FRAME_NS) continue;
			if (slow == null) slow = new StringBuilder(960);
			else slow.append(',');
			JSONObject item = slowAttribution(batch.data[i], interval, render, batch.data[i + 3], swap, batch.evidence[index]);
			item.put("frame_id", batch.firstId + index).put("process_frame", process)
				.put("frame_start_ns", batch.data[i] - render - Math.max(0, swap)).put("pre_draw_ns", batch.drawTimes[index])
				.put("visibility", visibility).put("state", state.json());
			if (before != null) item.put("previous_state", before.json());
			slow.append(item);
			batch.evidence[index] = null;
		}
		if (openRun != null) openRun.put("end_sample_index", batch.size - 1).put("end_frame_id", batch.firstId + batch.size - 1);
		JSONObject stats = new JSONObject().put("event", "frames").put("dropped_samples", batch.dropped).put("egl_errors", batch.errors);
		if (batch.size != 0) stats.put("first_frame_id", batch.firstId).put("state_runs", runs);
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
		batch.memory.describeGc(stats, batch.firstId);
		batch.memory.describeSelection(stats, batch.firstId, batch.size);
		batch.memory.appendSamples(rows, batch.size);
		String prefix = stats.toString();
		writer.write(prefix, 0, prefix.length() - 1);
		writer.write(",\"samples\":[");
		writer.write(rows.toString());
		if (slow != null) {
			writer.write("],\"slow_attribution\":[");
			writer.write(slow.toString());
		}
		writer.write("]}\n");
	}

	static JSONObject slowAttribution(long elapsed, long interval, long render, long cpu, long swap, Evidence evidence)
			throws JSONException {
		long wall = render + Math.max(0, swap);
		long wait = interval < 0 ? -1 : Math.max(0, interval - wall);
		long gap = Math.max(0, wall - cpu);
		JSONObject row = new JSONObject().put("elapsed_ns", elapsed).put("duration_ns", duration(interval, wall))
			.put("interval_ns", interval).put("inter_frame_wait_ns", wait).put("frame_wall_ns", wall)
			.put("render_ns", render).put("swap_ns", swap).put("thread_cpu_ns", cpu).put("cpu_gap_ns", gap)
			.put("renderer", swap < 0 ? "vulkan" : "gles");
		JSONArray phases = new JSONArray();
		long measured = 0;
		if (evidence != null) {
			if (evidence.labels[0] != null) {
				row.put("context", new JSONObject().put("phase", evidence.labels[0]).put("detail", evidence.labels[1]));
			}
			for (int i = 0; i < evidence.size; i++) {
				int offset = 1 + 5 * i;
				long exclusive = evidence.values[offset];
				measured += exclusive;
				phases.put(new JSONObject().put("phase", evidence.labels[2 + 2 * i]).put("detail", evidence.labels[3 + 2 * i])
					.put("exclusive_ns", exclusive).put("count", evidence.values[offset + 1]).put("slowest_ns", evidence.values[offset + 2])
					.put("slowest_start_ns", evidence.values[offset + 3]).put("slowest_wall_ns", evidence.values[offset + 4]));
			}
		}
		long remaining = Math.max(0, render - measured);
		String dominant = "unknown";
		if (wait > Math.max(swap, Math.max(measured, remaining))) dominant = "inter_frame_wait";
		else if (swap > Math.max(wait, Math.max(measured, remaining))) dominant = "swap";
		else if (measured > Math.max(remaining, Math.max(wait, swap))) dominant = "measured";
		// CPU gap overlaps both swap and spans. Only label a dominant residual
		// when even its lower bound explains most of the unmeasured render time.
		else if (remaining > Math.max(measured, Math.max(wait, swap)) && gap - Math.max(0, swap) - measured > remaining / 2) {
			dominant = "cpu_gap";
		}
		return row.put("phases", phases).put("measured_ns", measured).put("unattributed_ns", remaining)
			.put("dropped_spans", evidence == null ? 0 : evidence.values[0]).put("dominant", dominant);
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
