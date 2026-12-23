package com.godot.game;

import android.content.Context;
import android.graphics.Typeface;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.card.MaterialCardView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.DateFormat;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static com.godot.game.ExtraSettingsUi.*;

/** Formats the optional telemetry separately from the five stable timing columns. */
final class PerformanceDetails {
	private final Context context;
	private final PerformanceReport report;
	private final DecimalFormat decimal = new DecimalFormat("0.##");
	final int accent;

	private enum Gauge {
		RSS("VmRSS_kb", 0, 1024, "MiB"), NATIVE("native_heap_bytes", R.string.perf_native, 1048576, "MiB"),
		JAVA("java_heap_bytes", R.string.perf_java, 1048576, "MiB"), DISPLAY("display_hz", R.string.perf_refresh, 1, "Hz"),
		TEMP("battery_temp_deci_c", R.string.perf_temp, 10, "°C"), THERMAL("thermal_status", R.string.perf_thermal, 1, ""),
		VOLTAGE("battery_mv", R.string.perf_voltage, 1000, "V"), CURRENT("battery_current_ua", R.string.perf_current, 1000, "mA");

		final String key, unit;
		final int title, divisor;
		Gauge(String key, int title, int divisor, String unit) {
			this.key = key;
			this.title = title;
			this.divisor = divisor;
			this.unit = unit;
		}

		double value(JSONObject system) {
			double raw = system.optDouble(key, Double.NaN);
			return raw == -1 && this != CURRENT ? Double.NaN : raw / divisor;
		}
	}

	private final String[] ranges = new String[Gauge.values().length];
	private String driver;

	// Called on the reader thread. Tab changes never rescan the recording.
	PerformanceDetails(Context context, PerformanceReport report) {
		this.context = context;
		this.report = report;
		accent = context.getColor(R.color.sts2_crash_primary);
		for (Gauge g : Gauge.values()) {
			double low = Double.POSITIVE_INFINITY, high = Double.NEGATIVE_INFINITY;
			for (JSONObject system : report.systems) {
				if (driver == null) driver = system.optString("gles_driver", null);
				double value = g.value(system);
				if (!Double.isFinite(value)) continue;
				low = Math.min(low, value);
				high = Math.max(high, value);
			}
			if (low <= high) ranges[g.ordinal()] = number(low) + (low == high ? "" : " – " + number(high)) + " " + g.unit;
		}
	}

	String number(double value) { return Double.isFinite(value) ? decimal.format(value) : "—"; }
	String ms(double value) { return Double.isFinite(value) ? number(value) + " ms" : "—"; }
	private String ns(long value) { return value < 0 ? "—" : ms(value / 1e6); }
	String bytes(long value) { return Formatter.formatShortFileSize(context, value); }

	String time(long nanos) {
		long millis = (nanos - report.originNs) / 1_000_000;
		return String.format(Locale.ROOT, "%02d:%02d.%03d", millis / 60_000, millis / 1000 % 60, millis % 1000);
	}

	String labelFor(String key) {
		int id = switch (key) {
			case "visible" -> R.string.perf_visible;
			case "transition" -> R.string.perf_transition;
			case "startup" -> R.string.perf_startup;
			case "covered" -> R.string.perf_covered;
			case "unfocused" -> R.string.perf_unfocused;
			case "boundary" -> R.string.perf_boundary;
			case "measured" -> R.string.perf_measured;
			case "swap" -> R.string.perf_swap;
			case "cpu_gap" -> R.string.perf_gap;
			case "inter_frame_wait" -> R.string.perf_wait;
			default -> R.string.perf_unknown;
		};
		return context.getString(id);
	}

	LinearLayout panel(LinearLayout parent, int title) {
		MaterialCardView card = card(context);
		card.setStrokeWidth(0);
		card.setCardBackgroundColor(context.getColor(R.color.sts2_crash_surface_container));
		LinearLayout content = cardContent(context, card);
		if (title != 0) content.addView(sectionTitle(context, title));
		addCardSpacing(parent, card);
		return content;
	}

	void row(LinearLayout parent, int key, String value) {
		row(parent, context.getString(key), value);
	}

	void row(LinearLayout parent, String name, String value) {
		if (value == null || value.isEmpty()) return;
		LinearLayout line = horizontal(context);
		line.setGravity(Gravity.TOP);
		TextView label = body(context, name);
		label.setPadding(0, 0, dp(context, 6), 0);
		line.addView(label, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
		TextView result = text(context, value, 14, COLOR_ON_SURFACE, Typeface.BOLD);
		result.setGravity(Gravity.END);
		line.addView(result, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
		addSmallSpacing(parent, line);
	}

	private void section(LinearLayout parent, int title) {
		addCardSpacing(parent, text(context, title, 16, accent, Typeface.BOLD));
	}

	private void selectable(LinearLayout parent, String text) {
		if (text == null || text.isEmpty()) return;
		TextView info = body(context, text);
		info.setTextIsSelectable(true);
		addSmallSpacing(parent, info);
	}

	void phase(LinearLayout parent, String name, double duration, long count, double max) {
		addCardSpacing(parent, text(context, name, 14, COLOR_ON_SURFACE, Typeface.BOLD));
		parent.addView(body(context, ms(duration) + " · ×" + count));
		if (max > 0 && duration > 0) {
			LinearLayout track = horizontal(context);
			track.setBackgroundColor(COLOR_SURFACE_VARIANT);
			track.setWeightSum(1);
			View bar = new View(context);
			bar.setBackgroundColor(accent);
			track.addView(bar, new LinearLayout.LayoutParams(0, dp(context, 4), (float) (duration / max)));
			addSmallSpacing(parent, track);
		}
	}

	void device(LinearLayout body) {
		JSONObject h = report.header;
		LinearLayout session = panel(body, R.string.perf_session);
		if (h.has("wall_time_ms")) row(session, R.string.perf_start, DateFormat.getDateTimeInstance().format(new Date(h.optLong("wall_time_ms"))));
		row(session, R.string.perf_model, (h.optString("manufacturer") + " " + h.optString("model")).trim());
		row(session, "SoC", h.optString("soc"));
		row(session, "Android SDK", h.optString("sdk"));
		row(session, R.string.perf_launcher, h.optString("version"));
		row(session, R.string.perf_game, h.optString("game_version"));
		row(session, R.string.perf_compat, h.optString("selected_compat_target"));
		row(session, R.string.perf_renderer, h.optString("renderer_setting"));
		if (h.optInt("render_width") > 0) row(session, R.string.perf_resolution, h.optInt("render_width") + " × " + h.optInt("render_height"));
		if (h.optInt("fps_limit", -1) >= 0) row(session, R.string.perf_limit, h.optString("fps_limit"));
		if (h.optInt("msaa", -1) >= 0) row(session, "MSAA", h.optString("msaa"));
		selectable(session, driver);
		LinearLayout system = panel(body, R.string.perf_system);
		gauges(system, null);
		if (system.getChildCount() == 1) addSmallSpacing(system, body(context, R.string.perf_no_system));
		TextView header = body(context, R.string.perf_raw);
		header.setTextColor(accent);
		header.setMinHeight(dp(context, 48));
		header.setGravity(Gravity.CENTER);
		header.setFocusable(true);
		applyRipple(header);
		TextView raw = body(context, "");
		raw.setTextIsSelectable(true);
		raw.setVisibility(View.GONE);
		header.setOnClickListener(v -> {
			if (raw.length() == 0) {
				try { raw.setText(h.toString(2)); }
				catch (JSONException e) { raw.setText(h.toString()); }
			}
			raw.setVisibility(raw.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
		});
		addSmallSpacing(body, header);
		body.addView(raw);
	}

	private void gauges(LinearLayout parent, JSONObject sample) {
		for (Gauge g : Gauge.values()) {
			String value = ranges[g.ordinal()];
			if (sample != null) {
				double reading = g.value(sample);
				if (!Double.isFinite(reading)) continue;
				value = number(reading) + " " + g.unit;
			}
			row(parent, g == Gauge.RSS ? "RSS" : context.getString(g.title), value);
		}
	}

	private JSONObject nearest(long time) {
		List<JSONObject> systems = report.systems;
		int lo = 0, hi = systems.size();
		while (lo < hi) {
			int mid = (lo + hi) >>> 1;
			if (systems.get(mid).optLong("elapsed_ns") < time) lo = mid + 1;
			else hi = mid;
		}
		if (lo > 0 && (lo == systems.size() || time - systems.get(lo - 1).optLong("elapsed_ns")
				<= systems.get(lo).optLong("elapsed_ns") - time)) lo--;
		return systems.get(lo);
	}

	void frame(LinearLayout parent, PerformanceReport.Peak peak, JSONObject batch) {
		JSONArray samples = batch.optJSONArray("samples");
		JSONArray sample = samples == null ? null : samples.optJSONArray(peak.index);
		if (sample == null || sample.optLong(0, -1) != peak.elapsedNs) {
			addSmallSpacing(parent, body(context, R.string.perf_changed));
			return;
		}
		long interval = sample.optLong(1), render = sample.optLong(2), cpu = sample.optLong(3), swap = sample.optLong(4);
		long wall = render + Math.max(0, swap);
		if (peak.frameId >= 0) row(parent, "ID", "#" + peak.frameId);
		row(parent, R.string.perf_visibility, labelFor(peak.visibility));
		row(parent, R.string.perf_interval, ns(interval));
		row(parent, R.string.perf_wait, ns(interval < 0 ? -1 : Math.max(0, interval - wall)));
		row(parent, R.string.perf_wall, ns(wall));
		row(parent, R.string.perf_render, ns(render));
		row(parent, R.string.perf_swap, swap < 0 ? "— (Vulkan)" : ns(swap));
		row(parent, R.string.perf_cpu, ns(cpu));
		row(parent, R.string.perf_gap, ns(Math.max(0, wall - cpu)));
		JSONObject slow = find(batch.optJSONArray("slow_attribution"), peak, false);
		if (slow != null) {
			row(parent, R.string.perf_dominant, labelFor(peak.dominant));
			row(parent, R.string.perf_measured, ns(slow.optLong("measured_ns", -1)));
			row(parent, R.string.perf_remaining, ns(slow.optLong("unattributed_ns", -1)));
			if (slow.optInt("dropped_spans") > 0) row(parent, R.string.perf_lost, slow.optString("dropped_spans"));
			phases(parent, slow.optJSONArray("phases"));
			state(parent, R.string.perf_before, slow.optJSONObject("previous_state"));
		}
		JSONObject current = slow == null ? null : slow.optJSONObject("state");
		if (current == null) current = find(batch.optJSONArray("state_runs"), peak, true);
		state(parent, R.string.perf_state, current);
		if (slow != null && (current == null || !current.has("context"))) marker(parent, slow.optJSONObject("context"));
		memory(parent, batch, peak);
		if (!report.systems.isEmpty()) {
			JSONObject system = nearest(peak.elapsedNs);
			addCardSpacing(parent, label(context, R.string.perf_device));
			parent.addView(body(context, context.getString(R.string.perf_nearby, time(system.optLong("elapsed_ns")))));
			gauges(parent, system);
		}
		addCardSpacing(parent, body(context, R.string.perf_note));
	}

	private static JSONObject find(JSONArray entries, PerformanceReport.Peak peak, boolean run) {
		if (entries == null) return null;
		for (int i = 0; i < entries.length(); i++) {
			JSONObject item = entries.optJSONObject(i);
			if (item == null) continue;
			if (run ? item.optInt("sample_index", -1) >= 0 && item.optInt("sample_index") <= peak.index
					&& item.optInt("end_sample_index", -1) >= peak.index : item.optLong("elapsed_ns", -1) == peak.elapsedNs) return item;
		}
		return null;
	}

	private void phases(LinearLayout parent, JSONArray data) {
		if (data == null || data.length() == 0) return;
		List<JSONObject> phases = new ArrayList<>();
		for (int i = 0; i < data.length() && i < 40; i++) {
			JSONObject p = data.optJSONObject(i);
			if (p != null && p.has("phase") && p.optLong("exclusive_ns", -1) >= 0) phases.add(p);
		}
		phases.sort(Comparator.comparingLong((JSONObject p) -> p.optLong("exclusive_ns")).reversed());
		section(parent, R.string.perf_measured);
		addSmallSpacing(parent, body(context, R.string.perf_exclusive));
		for (JSONObject p : phases) {
			phase(parent, p.optString("phase"), p.optLong("exclusive_ns") / 1e6, p.optLong("count"), phases.get(0).optLong("exclusive_ns") / 1e6);
			if (p.has("slowest_ns")) parent.addView(body(context, context.getString(R.string.perf_slowest, ns(p.optLong("slowest_ns")))));
			selectable(parent, p.optString("detail"));
		}
	}

	private void state(LinearLayout parent, int title, JSONObject state) {
		if (state == null) return;
		section(parent, title);
		row(parent, R.string.perf_mask, state.optString("mask"));
		if (state.optInt("act_index", -1) >= 0 || state.optInt("act_floor", -1) >= 0 || state.optInt("round", -1) >= 0) {
			addSmallSpacing(parent, body(context, context.getString(R.string.perf_location, index(state, "act_index"), index(state, "act_floor"), index(state, "round"))));
		}
		row(parent, R.string.perf_room, state.optString("room"));
		row(parent, R.string.perf_screen, state.optString("screen"));
		row(parent, R.string.perf_action, state.optString("action"));
		marker(parent, state.optJSONObject("context"));
	}

	private String index(JSONObject state, String key) { return state.optInt(key, -1) < 0 ? "—" : state.optString(key); }

	private void marker(LinearLayout parent, JSONObject marker) {
		if (marker == null) return;
		row(parent, R.string.perf_context, marker.optString("phase"));
		selectable(parent, marker.optString("detail"));
	}

	private void memory(LinearLayout parent, JSONObject batch, PerformanceReport.Peak peak) {
		JSONArray rows = batch.optJSONArray("managed_samples");
		JSONArray memory = rows == null ? null : rows.optJSONArray(peak.index);
		if (memory != null && memory.optLong(0, -1) >= 0) row(parent, R.string.perf_alloc, bytes(memory.optLong(0)));
		JSONArray pauses = batch.optJSONArray("gc_events");
		if (pauses == null) return;
		for (int i = 0; i < pauses.length(); i++) {
			JSONObject p = pauses.optJSONObject(i);
			if (p == null || (p.has("sample_index") ? p.optInt("sample_index", -1) != peak.index
				: peak.frameId < 0 || p.optLong("frame_id", -1) != peak.frameId)) continue;
			row(parent, "GC " + p.optString("generation") + " · " + p.optString("reason"), ns(p.optLong("end_ns") - p.optLong("start_ns")));
		}
	}
}
