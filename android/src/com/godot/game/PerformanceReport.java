package com.godot.game;

import android.os.BatteryManager;
import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One recorder segment. Only the header, telemetry and compact batch indexes survive the scan. */
final class PerformanceReport {
	// Rotation happens after the writer flushes a batch, so allow a full batch of overshoot.
	private static final int MAX_LINE = 16 * 1024 * 1024;
	private static final int MAX_FRAMES = 1 << 20;
	private static final int MAX_PEAKS = 20;
	private static final String[] COLUMNS = {"elapsed_ns", "interval_ns", "render_ns", "thread_cpu_ns", "swap_ns"};

	JSONObject header;
	boolean ended;
	int skipped, dropped, errors, droppedGc;
	long originNs = Long.MAX_VALUE;
	final Summary all = new Summary(), visible = new Summary();
	final List<JSONObject> systems = new ArrayList<>();
	Power power;
	long thresholdNs = 16_670_000L;
	private int systemValues;
	// A batch can contain frames completed before the preceding writer sample. Match by
	// return time, not by line order, and discard the timestamps after the scan.
	private long[] frameEnds = new long[512];
	private boolean unorderedFrames;

	double thresholdMs() {
		return thresholdNs / 1e6;
	}

	/** Battery-side estimates for this segment, independent of the visible-frame filter. */
	static final class Power {
		private static final long MAX_GAP_NS = 3_000_000_000L; // three nominal writer periods
		final long[] offsetNs;
		final double[] watts;
		final long spanNs;
		long coveredNs;
		int samples, frames;
		double meanW = Double.NaN, p95W = Double.NaN, peakW = Double.NaN, energyMwh = Double.NaN;
		double mjPerFrame = Double.NaN, fpsPerW = Double.NaN;

		private Power(PerformanceReport report) throws InterruptedIOException {
			int size = report.systems.size();
			offsetNs = new long[size];
			watts = new double[size];
			double[] readings = new double[size];
			for (int i = 0; i < size; i++) {
				JSONObject row = report.systems.get(i);
				offsetNs[i] = row.optLong("elapsed_ns") - report.originNs;
				watts[i] = watts(row);
				if (Double.isFinite(watts[i])) readings[samples++] = watts[i];
			}
			long last = size == 0 ? report.originNs : report.systems.get(size - 1).optLong("elapsed_ns");
			spanNs = Math.max(last, report.all.lastElapsedNs) - report.originNs;
			if (samples == 0) return;
			Arrays.sort(readings, 0, samples);
			peakW = readings[samples - 1];
			p95W = readings[(95 * samples - 1) / 100];
			if (samples < 2) return;

			if (report.unorderedFrames) Arrays.sort(report.frameEnds, 0, report.all.frames);
			int end = 0;
			double joules = 0;
			for (int i = 0; i < size; i++) {
				checkInterrupted();
				int start = end;
				long time = report.originNs + offsetNs[i];
				while (end < report.all.frames && report.frameEnds[end] <= time) end++;
				if (i == 0 || !connected(i)) continue;
				// Integrate instantaneous readings only between consecutive valid endpoints.
				long dt = offsetNs[i] - offsetNs[i - 1];
				joules += (watts[i - 1] + watts[i]) * 0.5 * (dt / 1e9);
				coveredNs += dt;
				frames += end - start; // (previous, current], including swap/step returns only
			}
			if (coveredNs == 0) return;
			meanW = joules * 1e9 / coveredNs;
			energyMwh = joules / 3.6;
			if (frames > 0 && report.dropped == 0) {
				mjPerFrame = joules * 1000 / frames;
				fpsPerW = frames / joules;
			}
		}

		boolean connected(int i) {
			long dt = offsetNs[i] - offsetNs[i - 1];
			return dt > 0 && dt <= MAX_GAP_NS && Double.isFinite(watts[i - 1]) && Double.isFinite(watts[i]);
		}

		static double watts(JSONObject row) {
			if (integer(row.opt("plugged")) != 0
					|| integer(row.opt("battery_status")) != BatteryManager.BATTERY_STATUS_DISCHARGING) return Double.NaN;
			long ua = integer(row.opt("battery_current_ua")), mv = integer(row.opt("battery_mv"));
			if (ua <= Integer.MIN_VALUE || ua >= 0 || mv <= 0 || mv > Integer.MAX_VALUE) return Double.NaN;
			return -ua * mv / 1e9;
		}
	}

	static final class Point {
		long elapsedNs;
		double fps = Double.NaN, maxMs, avgMs = Double.NaN;
		int frames, slowCount;
		Peak peak;
		private long offset;
		private int length, intervals;
		private double totalNs;
	}

	static final class Peak {
		final Point point;
		final int index;
		final long frameId, elapsedNs;
		final double durationMs;
		final String visibility, dominant, topPhase;

		private Peak(Point point, Frame frame) {
			this.point = point;
			index = frame.index;
			frameId = frame.frameId;
			elapsedNs = frame.elapsedNs;
			durationMs = frame.durationMs;
			visibility = frame.visibility;
			dominant = frame.dominant;
			topPhase = frame.topPhase;
		}
	}

	static final class Phase {
		final String name;
		double totalMs;
		long count;

		private Phase(String name) {
			this.name = name;
		}
	}

	static final class Summary {
		int frames, intervals, slow, over50, over100;
		int bucketSmooth, bucketMild, bucketStutter, bucketHeavy, bucketFreeze;
		int domMeasured, domSwap, domWait, domCpuGap, domOther;
		long firstElapsedNs = Long.MAX_VALUE, lastElapsedNs = Long.MIN_VALUE;
		double fps = Double.NaN, low1Fps = Double.NaN, minMs = Double.NaN;
		double p50Ms = Double.NaN, p95Ms = Double.NaN, p99Ms = Double.NaN, maxMs = Double.NaN;
		double renderMs, cpuMs, swapMs;
		long allocatedBytes = -1;
		int gcCount;
		double gcMs;
		final List<Point> points = new ArrayList<>();
		final List<Peak> peaks = new ArrayList<>();
		final List<Phase> phases = new ArrayList<>();

		private final Map<String, Phase> phaseIndex = new HashMap<>();
		private long[] times = new long[512];
		private double totalNs;
		private int cpuCount, swapCount;

		long spanNs() {
			return firstElapsedNs <= lastElapsedNs ? lastElapsedNs - firstElapsedNs : 0L;
		}

		private void add(Frame frame, long offset, int length) throws IOException {
			Point point = points.isEmpty() ? null : points.get(points.size() - 1);
			if (point == null || point.offset != offset) {
				if (points.size() >= 65_536) throw new IOException("Too many recording batches");
				point = new Point();
				point.offset = offset;
				point.length = length;
				points.add(point);
			}
			frames++;
			point.frames++;
			if (frame.elapsedNs < firstElapsedNs) firstElapsedNs = frame.elapsedNs;
			if (frame.elapsedNs > lastElapsedNs) lastElapsedNs = frame.elapsedNs;
			if (frame.interval > 0) {
				if (intervals == times.length) times = Arrays.copyOf(times, intervals * 2);
				times[intervals++] = frame.interval;
				totalNs += frame.interval;
				point.intervals++;
				point.totalNs += frame.interval;
			}
			renderMs += frame.render / 1e6;
			if (frame.cpu >= 0) {
				cpuMs += frame.cpu / 1e6;
				cpuCount++;
			}
			if (frame.swap >= 0) {
				swapMs += frame.swap / 1e6;
				swapCount++;
			}
			if (frame.allocated >= 0) allocatedBytes = Math.max(0, allocatedBytes) + frame.allocated;
			if (frame.durationMs > 50) over50++;
			if (frame.durationMs > 100) over100++;
			if (!frame.slow) {
				bucketSmooth++;
			} else if (frame.durationMs > 100) {
				bucketFreeze++;
			} else if (frame.durationMs > 50) {
				bucketHeavy++;
			} else if (frame.durationMs > 33.33) {
				bucketStutter++;
			} else {
				bucketMild++;
			}
			if (frame.slow) {
				slow++;
				point.slowCount++;
				switch (frame.dominant) {
					case "measured" -> domMeasured++;
					case "swap" -> domSwap++;
					case "inter_frame_wait" -> domWait++;
					case "cpu_gap" -> domCpuGap++;
					default -> domOther++;
				}
			}

			boolean peak = point.peak == null || frame.durationMs > point.maxMs;
			boolean ranked = frame.slow && (peaks.size() < MAX_PEAKS || frame.durationMs > peaks.get(MAX_PEAKS - 1).durationMs);
			if (!peak && !ranked) return;
			Peak item = new Peak(point, frame);
			if (peak) {
				point.peak = item;
				point.elapsedNs = frame.elapsedNs;
				point.maxMs = frame.durationMs;
			}
			if (ranked) {
				if (peaks.size() == MAX_PEAKS) peaks.remove(MAX_PEAKS - 1);
				int at = peaks.size();
				while (at > 0 && peaks.get(at - 1).durationMs < item.durationMs) at--;
				peaks.add(at, item);
			}
		}

		private void phase(String name, long ns, long calls) throws IOException {
			Phase phase = phaseIndex.get(name);
			if (phase == null) {
				if (phaseIndex.size() >= 1024) throw new IOException("Too many recording phases");
				phase = new Phase(name);
				phaseIndex.put(name, phase);
				phases.add(phase);
			}
			phase.totalMs += ns / 1e6;
			phase.count += calls;
		}

		private void finish() throws InterruptedIOException {
			checkInterrupted();
			if (intervals > 0) {
				Arrays.sort(times, 0, intervals);
				fps = intervals * 1e9 / totalNs;
				minMs = times[0] / 1e6;
				p50Ms = times[(50 * intervals - 1) / 100] / 1e6;
				p95Ms = times[(95 * intervals - 1) / 100] / 1e6;
				p99Ms = times[(99 * intervals - 1) / 100] / 1e6;
				maxMs = times[intervals - 1] / 1e6;
				int low1Count = Math.max(1, (intervals + 99) / 100);
				double worstSum = 0;
				for (int i = intervals - low1Count; i < intervals; i++) worstSum += times[i];
				if (worstSum > 0) low1Fps = low1Count * 1e9 / worstSum;
			}
			times = null;
			renderMs = frames > 0 ? renderMs / frames : Double.NaN;
			cpuMs = cpuCount > 0 ? cpuMs / cpuCount : Double.NaN;
			swapMs = swapCount > 0 ? swapMs / swapCount : Double.NaN;
			for (Point point : points) {
				if (point.intervals > 0) {
					point.fps = point.intervals * 1e9 / point.totalNs;
					point.avgMs = point.totalNs / point.intervals / 1e6;
				}
			}
			points.sort(Comparator.comparingLong(point -> point.elapsedNs));
			phaseIndex.clear();
			phases.sort(Comparator.comparingDouble((Phase p) -> p.totalMs).reversed());
		}
	}

	static boolean isRecording(File file) throws IOException {
		String name = file.getName();
		if (!name.regionMatches(true, name.length() - 6, ".jsonl", 0, 6)) return false;
		if (name.matches("performance-[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9]+\\.jsonl")) return true;
		// Renamed recordings: inspect just the first line, never load the body on a file tap.
		byte[] prefix = new byte[8192];
		int length = 0;
		try (FileInputStream input = new FileInputStream(file)) {
			int n = input.read(prefix);
			while (length < n && prefix[length] != '\n') length++;
		}
		if (length == 0) return false;
		try {
			JSONObject header = new Decoder().decode(prefix, 0, length);
			JSONArray columns = header.optJSONArray("columns");
			return "session_start".equals(header.opt("event")) && (header.has("slow_frame_threshold_ns")
				|| (columns != null && COLUMNS[1].equals(columns.opt(1)) && COLUMNS[4].equals(columns.opt(4))));
		} catch (IOException unrelated) {
			return false;
		}
	}

	static PerformanceReport read(File file) throws IOException {
		checkInterrupted();
		PerformanceReport report = new PerformanceReport();
		// Frame lines can span many reads. Keep byte offsets (not character offsets) for readBatch.
		byte[] buffer = new byte[64 * 1024];
		int used = 0;
		long offset = 0;
		try (FileInputStream input = new FileInputStream(file)) {
			while (true) {
				checkInterrupted();
				if (used == buffer.length) {
					if (used >= MAX_LINE) throw new IOException("Recording line too large");
					buffer = Arrays.copyOf(buffer, used * 2);
				}
				int n = input.read(buffer, used, buffer.length - used);
				if (n == -1) {
					if (used > 0) report.line(buffer, 0, used, offset);
					break;
				}
				if (offset + used + n > 2L * MAX_LINE) throw new IOException("Recording segment too large");
				int start = 0;
				for (int i = used; i < used + n; i++) {
					if (buffer[i] != '\n') continue;
					report.line(buffer, start, i - start, offset + start);
					start = i + 1;
				}
				used += n - start;
				offset += start;
				if (start > 0 && used > 0) System.arraycopy(buffer, start, buffer, 0, used);
			}
		}
		if (report.header == null) throw new IOException("Missing recording header");
		if (report.originNs == Long.MAX_VALUE) report.originNs = report.header.optLong("elapsed_ns", 0);
		report.all.finish();
		report.visible.finish();
		report.systems.sort(Comparator.comparingLong(row -> row.optLong("elapsed_ns")));
		report.power = new Power(report);
		report.frameEnds = null;
		checkInterrupted();
		return report;
	}

	static JSONObject readBatch(File file, Point point) throws IOException {
		checkInterrupted();
		byte[] bytes = new byte[point.length];
		try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
			input.seek(point.offset);
			input.readFully(bytes);
		}
		JSONObject row = new Decoder().decode(bytes, 0, bytes.length);
		JSONArray samples = row.optJSONArray("samples");
		JSONArray sample = samples == null ? null : samples.optJSONArray(point.peak.index);
		if (!"frames".equals(row.opt("event")) || sample == null || sample.optLong(0, -1) != point.elapsedNs) {
			throw new IOException("Recording batch changed");
		}
		return row;
	}

	private void line(byte[] bytes, int start, int length, long offset) throws IOException {
		checkInterrupted();
		Decoder decoder = new Decoder();
		JSONObject row;
		try {
			row = decoder.decode(bytes, start, length);
		} catch (IOException invalid) {
			if (header == null || invalid instanceof InterruptedIOException) throw invalid;
			skipped++;
			return;
		}
		String event = row.optString("event");
		if (header == null) {
			long schema = integer(row.opt("schema"));
			if (!"session_start".equals(event) || (schema != 1 && schema != 2)) throw new IOException("Invalid recording header");
			if (row.has("columns")) {
				JSONArray columns = row.optJSONArray("columns");
				if (columns == null || columns.length() != COLUMNS.length) throw new IOException("Invalid recording columns");
				for (int i = 0; i < COLUMNS.length; i++) {
					if (!COLUMNS[i].equals(columns.opt(i))) throw new IOException("Unexpected recording column");
				}
			}
			header = row;
			thresholdNs = integer(header.opt("slow_frame_threshold_ns"));
			if (thresholdNs <= 0) thresholdNs = 16_670_000;
		} else if (ended) {
			skipped++;
		} else if ("frames".equals(event)) {
			batch(row, offset, length);
		} else if ("system".equals(event) && integer(row.opt("elapsed_ns")) >= 0) {
			systemValues += decoder.values;
			if (systems.size() >= 8192 || systemValues > 262_144) throw new IOException("Too much recording telemetry");
			systems.add(row);
			originNs = Math.min(originNs, row.optLong("elapsed_ns"));
		} else if ("session_end".equals(event)) {
			ended = true;
		} else {
			skipped++;
		}
	}

	// Reused for one batch. A skipped row must not shift managed samples, state runs or GC indexes.
	private static final class Frame {
		int index;
		long elapsedNs, interval, render, cpu, swap, allocated, frameId;
		double durationMs;
		boolean slow;
		String visibility, dominant, topPhase;

		boolean timing(JSONArray row, long threshold) {
			if (row == null || row.length() != COLUMNS.length) return false;
			elapsedNs = integer(row.opt(0));
			interval = integer(row.opt(1));
			render = integer(row.opt(2));
			cpu = integer(row.opt(3));
			swap = integer(row.opt(4));
			if (elapsedNs < 0 || interval < -1 || render < 0 || cpu < -1 || swap < -1) return false;
			long duration = interval > 0 ? interval : render + Math.max(0, swap);
			durationMs = duration / 1e6;
			slow = duration > threshold;
			return true;
		}
	}

	private void batch(JSONObject row, long offset, int length) throws IOException {
		dropped += Math.max(0, row.optInt("dropped_samples"));
		errors += Math.max(0, row.optInt("egl_errors"));
		droppedGc += Math.max(0, row.optInt("dropped_gc_events"));
		JSONArray samples = row.optJSONArray("samples");
		if (samples == null) {
			skipped++;
			return;
		}
		long firstId = row.optLong("first_frame_id", -1);
		JSONArray managed = row.optJSONArray("managed_samples");
		JSONArray runs = row.optJSONArray("state_runs");
		JSONArray events = row.optJSONArray("gc_events");
		boolean[] visibleSamples = events == null ? null : new boolean[samples.length()];
		JSONArray slow = row.optJSONArray("slow_attribution");
		Map<Long, JSONObject> evidence = null;
		if (slow != null) {
			evidence = new HashMap<>();
			for (int i = 0; i < slow.length(); i++) {
				JSONObject item = slow.optJSONObject(i);
				if (item != null) evidence.put(item.optLong("elapsed_ns", -1), item);
			}
		}
		Frame frame = new Frame();
		int runIndex = 0;
		for (int i = 0; i < samples.length(); i++) {
			if ((i & 511) == 0) checkInterrupted();
			if (!frame.timing(samples.optJSONArray(i), thresholdNs)) {
				skipped++;
				continue;
			}
			if (all.frames >= MAX_FRAMES) throw new IOException("Too many recording samples");
			if (all.frames == frameEnds.length) frameEnds = Arrays.copyOf(frameEnds, all.frames * 2);
			unorderedFrames |= frame.elapsedNs < all.lastElapsedNs;
			frameEnds[all.frames] = frame.elapsedNs;
			originNs = Math.min(originNs, frame.elapsedNs);
			frame.index = i;
			frame.frameId = firstId < 0 ? -1 : firstId + i;
			frame.visibility = "unknown";
			while (runs != null && runIndex < runs.length()) {
				JSONObject run = runs.optJSONObject(runIndex);
				if (run == null || run.optInt("end_sample_index", -1) < i) {
					runIndex++;
					continue;
				}
				int start = run.optInt("sample_index", -1);
				if (start >= 0 && start <= i && run.optInt("end_sample_index") < samples.length()) {
					frame.visibility = label(run, "visibility", "unknown");
					if (firstId < 0 && run.has("frame_id")) frame.frameId = run.optLong("frame_id") + i - start;
				}
				break;
			}
			boolean shown = "visible".equals(frame.visibility);
			if (visibleSamples != null) visibleSamples[i] = shown;
			JSONArray memory = managed == null ? null : managed.optJSONArray(i);
			frame.allocated = memory == null ? -1 : integer(memory.opt(0));
			JSONObject item = frame.slow && evidence != null ? evidence.get(frame.elapsedNs) : null;
			if (item != null && frame.frameId < 0) frame.frameId = item.optLong("frame_id", -1);
			frame.dominant = label(item, "dominant", "unknown");
			frame.topPhase = item == null ? "" : phases(item.optJSONArray("phases"), shown);
			all.add(frame, offset, length);
			if (shown) visible.add(frame, offset, length);
		}
		if (events != null) pauses(events, firstId, visibleSamples);
	}

	private String phases(JSONArray rows, boolean shown) throws IOException {
		String top = "";
		long longest = -1;
		for (int i = 0; rows != null && i < rows.length(); i++) {
			JSONObject row = rows.optJSONObject(i);
			String name = label(row, "phase", "");
			if (name.isEmpty()) continue;
			long ns = integer(row.opt("exclusive_ns"));
			if (ns < 0) continue;
			long count = Math.max(0, row.optLong("count", 1));
			all.phase(name, ns, count);
			if (shown) visible.phase(name, ns, count);
			if (ns > longest) {
				top = name;
				longest = ns;
			}
		}
		return top;
	}

	private void pauses(JSONArray events, long firstId, boolean[] shown) {
		for (int i = 0; i < events.length(); i++) {
			JSONObject pause = events.optJSONObject(i);
			if (pause == null) continue;
			long start = integer(pause.opt("start_ns")), end = integer(pause.opt("end_ns"));
			if (start < 0 || end < start) continue;
			double ms = (end - start) / 1e6;
			all.gcCount++;
			all.gcMs += ms;
			long id = pause.optLong("frame_id", -1), index = pause.optLong("sample_index", -1);
			if (id >= 0 && firstId >= 0) {
				if (index >= 0 && id - firstId != index) continue;
				index = id - firstId;
			}
			if (index >= 0 && index < shown.length && shown[(int) index]) {
				visible.gcCount++;
				visible.gcMs += ms;
			}
		}
	}

	private static long integer(Object value) {
		return value instanceof Long ? (Long) value : Long.MIN_VALUE;
	}

	private static String label(JSONObject row, String key, String fallback) {
		Object value = row == null ? null : row.opt(key);
		return value instanceof String && !((String) value).isEmpty() ? (String) value : fallback;
	}

	private static void checkInterrupted() throws InterruptedIOException {
		if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Recording read cancelled");
	}

	// Bound nesting and object count before constructing a tree for a possibly damaged/imported row.
	private static final class Decoder {
		int values;

		JSONObject decode(byte[] bytes, int start, int length) throws IOException {
			ByteArrayInputStream input = new ByteArrayInputStream(bytes, start, length);
			try (JsonReader reader = new JsonReader(new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()))) {
				Object row = value(reader, 0);
				if (!(row instanceof JSONObject) || reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("Invalid recording row");
				return (JSONObject) row;
			} catch (JSONException | NumberFormatException | IllegalStateException invalid) {
				throw new IOException("Invalid recording JSON", invalid);
			}
		}

		private Object value(JsonReader reader, int depth) throws IOException, JSONException {
			if ((values++ & 4095) == 0) checkInterrupted();
			if (depth > 16 || values > 300_000) throw new IOException("Recording row too complex");
			switch (reader.peek()) {
				case BEGIN_OBJECT:
					JSONObject object = new JSONObject();
					reader.beginObject();
					while (reader.hasNext()) {
						String key = reader.nextName();
						if (object.has(key)) throw new IOException("Duplicate recording field");
						object.put(key, value(reader, depth + 1));
					}
					reader.endObject();
					return object;
				case BEGIN_ARRAY:
					JSONArray array = new JSONArray();
					reader.beginArray();
					while (reader.hasNext()) array.put(value(reader, depth + 1));
					reader.endArray();
					return array;
				case NUMBER:
					String number = reader.nextString();
					if (number.indexOf('.') >= 0 || number.indexOf('e') >= 0 || number.indexOf('E') >= 0) return Double.valueOf(number);
					return Long.valueOf(number);
				case STRING: return reader.nextString();
				case BOOLEAN: return reader.nextBoolean();
				case NULL:
					reader.nextNull();
					return JSONObject.NULL;
				default: throw new IOException("Missing recording value");
			}
		}
	}
}
