package com.godot.game;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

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

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static com.godot.game.ExtraSettingsUi.dp;
import static com.godot.game.ExtraSettingsUi.horizontal;
import static com.godot.game.ExtraSettingsUi.vertical;

/** Dark telemetry UI kit, device summary dashboard, and deep-dive frame inspector. */
final class PerformanceDetails {
	// Refined dark telemetry palette
	static final int BG_CANVAS = Color.rgb(15, 17, 23);
	static final int BG_BAR = Color.rgb(21, 24, 33);
	static final int BG_CARD = Color.rgb(27, 31, 43);
	static final int BG_SHEET_CARD = Color.rgb(22, 25, 35);
	static final int BG_TILE = Color.rgb(34, 39, 54);
	static final int BG_CODE = Color.rgb(18, 21, 30);
	static final int STROKE_SUBTLE = Color.rgb(42, 49, 66);
	static final int DIVIDER_LINE = Color.rgb(38, 44, 59);
	static final int TRACK_BG = Color.rgb(44, 51, 68);

	static final int TEXT_PRIMARY = Color.rgb(241, 244, 250);
	static final int TEXT_SECONDARY = Color.rgb(165, 174, 191);
	static final int TEXT_MUTED = Color.rgb(122, 131, 150);

	static final int ACCENT = Color.rgb(147, 165, 255);
	static final int ACCENT_BG = Color.rgb(34, 42, 74);

	// Semantic severity colors
	static final int SEV_SMOOTH = Color.rgb(110, 231, 183);
	static final int SEV_SMOOTH_BG = Color.rgb(21, 51, 42);
	static final int SEV_MILD = Color.rgb(125, 211, 252);
	static final int SEV_MILD_BG = Color.rgb(21, 46, 62);
	static final int SEV_STUTTER = Color.rgb(252, 211, 77);
	static final int SEV_STUTTER_BG = Color.rgb(55, 44, 20);
	static final int SEV_HEAVY = Color.rgb(251, 146, 60);
	static final int SEV_HEAVY_BG = Color.rgb(60, 35, 20);
	static final int SEV_FREEZE = Color.rgb(248, 113, 113);
	static final int SEV_FREEZE_BG = Color.rgb(60, 26, 32);

	// Frame component breakdown colors
	static final int COMP_MEASURED = Color.rgb(129, 140, 248);
	static final int COMP_UNATTRIBUTED = Color.rgb(96, 165, 250);
	static final int COMP_SWAP = Color.rgb(192, 132, 252);
	static final int COMP_WAIT = Color.rgb(94, 234, 212);
	static final int COMP_CPU = Color.rgb(110, 231, 183);
	static final int COMP_GAP = Color.rgb(251, 191, 36);

	static final int WARN_BG = Color.rgb(46, 37, 20);
	static final int WARN_STROKE = Color.rgb(128, 92, 28);

	private final Context context;
	private final PerformanceReport report;
	private final DecimalFormat decimal = new DecimalFormat("0.##");
	private final DecimalFormat oneDecimal = new DecimalFormat("0.#");
	final int accent;

	record Segment(double value, int color, String label, String valueText) {}

	private enum Gauge {
		RSS("VmRSS_kb", 0, 1024, "MiB", COMP_UNATTRIBUTED),
		NATIVE("native_heap_bytes", R.string.perf_native, 1048576, "MiB", COMP_MEASURED),
		JAVA("java_heap_bytes", R.string.perf_java, 1048576, "MiB", COMP_SWAP),
		DISPLAY("display_hz", R.string.perf_refresh, 1, "Hz", COMP_WAIT),
		TEMP("battery_temp_deci_c", R.string.perf_temp, 10, "°C", SEV_HEAVY),
		THERMAL("thermal_status", R.string.perf_thermal, 1, "", SEV_STUTTER),
		CURRENT(null, R.string.perf_current, 1, "mA", SEV_MILD),
		VOLTAGE(null, R.string.perf_voltage, 1, "V", SEV_SMOOTH);

		final String key, unit;
		final int title, divisor, accentColor;
		Gauge(String key, int title, int divisor, String unit, int accentColor) {
			this.key = key;
			this.title = title;
			this.divisor = divisor;
			this.unit = unit;
			this.accentColor = accentColor;
		}

		double value(JSONObject system, PerformanceBattery battery) {
			if (this == CURRENT) return battery.currentMa(system);
			if (this == VOLTAGE) return PerformanceBattery.volts(system);
			double raw = system.optDouble(key, Double.NaN);
			return raw == -1 ? Double.NaN : raw / divisor;
		}
	}

	private final String[] ranges = new String[Gauge.values().length];
	private final double[] gaugeMax = new double[Gauge.values().length];
	private final double[][] gaugeSeries = new double[Gauge.values().length][];
	private String driver;

	// Called on the reader thread. Tab changes never rescan the recording.
	PerformanceDetails(Context context, PerformanceReport report) {
		this.context = context;
		this.report = report;
		accent = ACCENT;
		int systemCount = report.systems.size();
		for (Gauge g : Gauge.values()) {
			double low = Double.POSITIVE_INFINITY, high = Double.NEGATIVE_INFINITY;
			double[] series = systemCount >= 3 ? new double[Math.min(systemCount, 64)] : null;
			int seriesLen = 0;
			int stride = series != null ? Math.max(1, systemCount / series.length) : 1;
			for (int i = 0; i < systemCount; i++) {
				JSONObject system = report.systems.get(i);
				if (driver == null) {
					String d = system.optString("gles_driver", null);
					if (d != null && !d.isEmpty()) driver = d;
				}
				double value = g.value(system, report.power.battery);
				if (!Double.isFinite(value)) continue;
				low = Math.min(low, value);
				high = Math.max(high, value);
				if (series != null && i % stride == 0 && seriesLen < series.length) {
					series[seriesLen++] = value;
				}
			}
			if (low <= high) {
				String suffix = g.unit.isEmpty() ? "" : " " + g.unit;
				ranges[g.ordinal()] = number(low) + (low == high ? "" : " – " + number(high)) + suffix;
				gaugeMax[g.ordinal()] = high;
				if (series != null && seriesLen >= 3 && high > low) {
					double[] trimmed = new double[seriesLen];
					System.arraycopy(series, 0, trimmed, 0, seriesLen);
					gaugeSeries[g.ordinal()] = trimmed;
				}
			} else {
				gaugeMax[g.ordinal()] = Double.NaN;
			}
		}
	}

	String number(double value) { return Double.isFinite(value) ? decimal.format(value) : "—"; }
	String shortNumber(double value) { return Double.isFinite(value) ? oneDecimal.format(value) : "—"; }
	String ms(double value) { return Double.isFinite(value) ? number(value) + " ms" : "—"; }
	private String ns(long value) { return value < 0 ? "—" : ms(value / 1e6); }
	String bytes(long value) { return Formatter.formatShortFileSize(context, value); }

	String span(long nanos) {
		if (nanos <= 0) return "0 s";
		double sec = nanos / 1e9;
		if (sec < 60) return String.format(Locale.ROOT, sec < 10 ? "%.2f s" : "%.1f s", sec);
		long rounded = Math.round(sec);
		return String.format(Locale.ROOT, "%d:%02d", rounded / 60, rounded % 60);
	}

	String time(long nanos) {
		long millis = Math.max(0, (nanos - report.originNs) / 1_000_000);
		return String.format(Locale.ROOT, "%02d:%02d.%03d", millis / 60_000, millis / 1000 % 60, millis % 1000);
	}

	int severityColor(double ms) {
		if (!Double.isFinite(ms)) return TEXT_MUTED;
		if (ms <= report.thresholdMs()) return SEV_SMOOTH;
		if (ms <= 33.33) return SEV_MILD;
		if (ms <= 50.0) return SEV_STUTTER;
		if (ms <= 100.0) return SEV_HEAVY;
		return SEV_FREEZE;
	}

	int severityBg(double ms) {
		if (!Double.isFinite(ms)) return BG_TILE;
		if (ms <= report.thresholdMs()) return SEV_SMOOTH_BG;
		if (ms <= 33.33) return SEV_MILD_BG;
		if (ms <= 50.0) return SEV_STUTTER_BG;
		if (ms <= 100.0) return SEV_HEAVY_BG;
		return SEV_FREEZE_BG;
	}

	String severityLabel(double ms) {
		if (!Double.isFinite(ms) || ms <= report.thresholdMs()) return context.getString(R.string.perf_severity_smooth);
		if (ms <= 33.33) return context.getString(R.string.perf_severity_mild);
		if (ms <= 50.0) return context.getString(R.string.perf_severity_stutter);
		if (ms <= 100.0) return context.getString(R.string.perf_severity_heavy);
		return context.getString(R.string.perf_severity_freeze);
	}

	int fpsColor(double fps) {
		if (!Double.isFinite(fps)) return TEXT_MUTED;
		double target = 1000.0 / report.thresholdMs();
		if (fps >= target * 0.9) return SEV_SMOOTH;
		if (fps >= 30.0) return SEV_MILD;
		if (fps >= 20.0) return SEV_STUTTER;
		return SEV_FREEZE;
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

	int colorForDominant(String key) {
		return switch (key) {
			case "measured" -> COMP_MEASURED;
			case "swap" -> COMP_SWAP;
			case "inter_frame_wait" -> COMP_WAIT;
			case "cpu_gap" -> COMP_GAP;
			default -> TEXT_SECONDARY;
		};
	}

	// ---- Reusable Modern Telemetry Primitives ----

	TextView labelText(String text, float sp, int color, boolean bold, boolean tabular) {
		TextView view = new TextView(context);
		view.setText(text);
		view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
		view.setTextColor(color);
		view.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
		if (tabular) view.setFontFeatureSettings("tnum");
		return view;
	}

	TextView monoText(String text, float sp, int color, boolean bold) {
		TextView view = new TextView(context);
		view.setText(text);
		view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
		view.setTextColor(color);
		view.setTypeface(Typeface.MONOSPACE, bold ? Typeface.BOLD : Typeface.NORMAL);
		return view;
	}

	GradientDrawable roundedBg(int fillColor, int strokeColor, float radiusDp) {
		GradientDrawable bg = new GradientDrawable();
		bg.setColor(fillColor);
		bg.setCornerRadius(dp(context, radiusDp));
		if (strokeColor != 0) bg.setStroke(dp(context, 1), strokeColor);
		return bg;
	}

	void applyRoundedRipple(View view, int fillColor, int strokeColor, float radiusDp) {
		GradientDrawable bg = roundedBg(fillColor, strokeColor, radiusDp);
		GradientDrawable mask = roundedBg(Color.WHITE, 0, radiusDp);
		RippleDrawable ripple = new RippleDrawable(ColorStateList.valueOf(Color.argb(45, 147, 165, 255)), bg, mask);
		view.setBackground(ripple);
	}

	LinearLayout card(LinearLayout parent, String iconGlyph, int titleRes, View trailing) {
		return card(parent, iconGlyph, titleRes == 0 ? null : context.getString(titleRes), trailing);
	}

	LinearLayout card(LinearLayout parent, String iconGlyph, String titleText, View trailing) {
		return cardWithBg(parent, BG_CARD, iconGlyph, titleText, trailing);
	}

	private LinearLayout sheetCard(LinearLayout parent, String iconGlyph, int titleRes, View trailing) {
		return cardWithBg(parent, BG_SHEET_CARD, iconGlyph, titleRes == 0 ? null : context.getString(titleRes), trailing);
	}

	private LinearLayout cardWithBg(LinearLayout parent, int bgColor, String iconGlyph, String titleText, View trailing) {
		MaterialCardView card = new MaterialCardView(context);
		card.setCardBackgroundColor(bgColor);
		card.setStrokeColor(STROKE_SUBTLE);
		card.setStrokeWidth(dp(context, 1));
		card.setRadius(dp(context, 18));
		card.setCardElevation(0);
		card.setUseCompatPadding(false);

		LinearLayout inner = vertical(context);
		int p = dp(context, 16);
		inner.setPadding(p, p, p, p);
		card.addView(inner, new MaterialCardView.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

		if (titleText != null || trailing != null) {
			LinearLayout header = horizontal(context);
			header.setGravity(Gravity.CENTER_VERTICAL);
			if (iconGlyph != null) {
				ImageView icon = new ImageView(context);
				icon.setImageDrawable(MaterialSymbols.drawable(context, iconGlyph, ACCENT, 18));
				LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(context, 18), dp(context, 18));
				ip.setMarginEnd(dp(context, 8));
				header.addView(icon, ip);
			}
			if (titleText != null) {
				TextView tv = labelText(titleText, 14.5f, TEXT_PRIMARY, true, false);
				header.addView(tv, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
			} else {
				header.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 1f));
			}
			if (trailing != null) header.addView(trailing);
			inner.addView(header, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
		}

		LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		cp.topMargin = parent.getChildCount() == 0 ? 0 : dp(context, 12);
		parent.addView(card, cp);
		return inner;
	}

	LinearLayout banner(LinearLayout parent, String iconGlyph, String message, int textColor, int bgColor, int strokeColor) {
		LinearLayout row = horizontal(context);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.setBackground(roundedBg(bgColor, strokeColor, 14));
		int ph = dp(context, 14), pv = dp(context, 10);
		row.setPadding(ph, pv, ph, pv);

		ImageView icon = new ImageView(context);
		icon.setImageDrawable(MaterialSymbols.drawable(context, iconGlyph, textColor, 18));
		LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(context, 18), dp(context, 18));
		ip.setMarginEnd(dp(context, 10));
		row.addView(icon, ip);

		TextView tv = labelText(message, 12.5f, textColor, false, true);
		tv.setLineSpacing(dp(context, 2), 1f);
		row.addView(tv, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		lp.topMargin = parent.getChildCount() == 0 ? 0 : dp(context, 8);
		parent.addView(row, lp);
		return row;
	}

	TextView pill(String text, int textColor, int bgColor, boolean mono) {
		TextView tv = mono ? monoText(text, 11.5f, textColor, true) : labelText(text, 11.5f, textColor, true, true);
		tv.setBackground(roundedBg(bgColor, 0, 999));
		tv.setPadding(dp(context, 9), dp(context, 3.5f), dp(context, 9), dp(context, 3.5f));
		tv.setMaxLines(1);
		tv.setEllipsize(TextUtils.TruncateAt.END);
		return tv;
	}

	LinearLayout metricTile(String caption, String value, String subValue, int valueColor, int dotColor) {
		LinearLayout tile = vertical(context);
		tile.setBackground(roundedBg(BG_TILE, 0, 14));
		int p = dp(context, 12);
		tile.setPadding(p, dp(context, 10), p, dp(context, 10));

		LinearLayout top = horizontal(context);
		top.setGravity(Gravity.CENTER_VERTICAL);
		if (dotColor != 0) {
			View dot = new View(context);
			dot.setBackground(roundedBg(dotColor, 0, 99));
			LinearLayout.LayoutParams dpLp = new LinearLayout.LayoutParams(dp(context, 7), dp(context, 7));
			dpLp.setMarginEnd(dp(context, 6));
			top.addView(dot, dpLp);
		}
		TextView cap = labelText(caption, 11.5f, TEXT_SECONDARY, false, false);
		cap.setMaxLines(1);
		cap.setEllipsize(TextUtils.TruncateAt.END);
		top.addView(cap, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
		tile.addView(top);

		float valSp = value.length() > 13 ? 13.5f : (value.length() > 10 ? 15f : 16.5f);
		TextView val = labelText(value, valSp, valueColor, true, true);
		val.setMaxLines(1);
		val.setEllipsize(TextUtils.TruncateAt.END);
		LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		vp.topMargin = dp(context, 4);
		tile.addView(val, vp);

		if (subValue != null && !subValue.isEmpty()) {
			TextView sub = labelText(subValue, 11f, TEXT_MUTED, false, true);
			sub.setMaxLines(1);
			sub.setEllipsize(TextUtils.TruncateAt.END);
			LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			sp.topMargin = dp(context, 2);
			tile.addView(sub, sp);
		}
		return tile;
	}

	void addTileGrid(LinearLayout parent, List<View> tiles, int columns, int topMarginDp) {
		addTileGrid(parent, tiles, columns, topMarginDp, true);
	}

	void addTileGrid(LinearLayout parent, List<View> tiles, int columns, int topMarginDp, boolean spanRemainder) {
		if (tiles.isEmpty()) return;
		int gap = dp(context, 8);
		for (int i = 0; i < tiles.size(); i += columns) {
			int remaining = tiles.size() - i;
			int colsInRow = spanRemainder && remaining < columns ? remaining : columns;
			LinearLayout row = horizontal(context);
			row.setBaselineAligned(false);
			for (int c = 0; c < colsInRow; c++) {
				int idx = i + c;
				LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, MATCH_PARENT, 1f);
				if (c > 0) lp.setMarginStart(gap);
				if (idx < tiles.size()) {
					row.addView(tiles.get(idx), lp);
				} else {
					row.addView(new View(context), lp);
				}
			}
			LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			rp.topMargin = i == 0 ? dp(context, topMarginDp) : gap;
			parent.addView(row, rp);
		}
	}

	void addStackedBreakdown(LinearLayout parent, List<Segment> segments, int barHeightDp, int topMarginDp) {
		double total = 0;
		for (Segment seg : segments) {
			if (seg.value > 0) total += seg.value;
		}
		if (total <= 0) return;

		StackedBarView bar = new StackedBarView(context);
		bar.bind(segments, total);
		LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(MATCH_PARENT, dp(context, barHeightDp));
		bp.topMargin = dp(context, topMarginDp);
		parent.addView(bar, bp);

		// Compact 2-column legend underneath
		List<View> legendItems = new ArrayList<>();
		for (Segment seg : segments) {
			if (seg.value <= 0) continue;
			LinearLayout item = horizontal(context);
			item.setGravity(Gravity.CENTER_VERTICAL);
			View dot = new View(context);
			dot.setBackground(roundedBg(seg.color, 0, 99));
			LinearLayout.LayoutParams dpLp = new LinearLayout.LayoutParams(dp(context, 8), dp(context, 8));
			dpLp.setMarginEnd(dp(context, 6));
			item.addView(dot, dpLp);

			TextView name = labelText(seg.label, 11.5f, TEXT_SECONDARY, false, true);
			name.setMaxLines(1);
			name.setEllipsize(TextUtils.TruncateAt.END);
			item.addView(name, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

			TextView val = labelText(seg.valueText, 11.5f, TEXT_PRIMARY, true, true);
			val.setPadding(dp(context, 4), 0, 0, 0);
			item.addView(val);
			legendItems.add(item);
		}
		addTileGrid(parent, legendItems, 2, 10, false);
	}

	View thinDivider(int topMarginDp, int bottomMarginDp) {
		View line = new View(context);
		line.setBackgroundColor(DIVIDER_LINE);
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, dp(context, 1));
		lp.topMargin = dp(context, topMarginDp);
		lp.bottomMargin = dp(context, bottomMarginDp);
		line.setLayoutParams(lp);
		return line;
	}

	void row(LinearLayout parent, int key, String value) {
		row(parent, context.getString(key), value);
	}

	void row(LinearLayout parent, String name, String value) {
		if (value == null || value.isEmpty()) return;
		LinearLayout line = horizontal(context);
		line.setGravity(Gravity.CENTER_VERTICAL);
		TextView label = labelText(name, 13f, TEXT_SECONDARY, false, false);
		label.setPadding(0, 0, dp(context, 10), 0);
		line.addView(label, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
		TextView result = labelText(value, 13.5f, TEXT_PRIMARY, true, true);
		result.setGravity(Gravity.END);
		line.addView(result, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.15f));
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		lp.topMargin = dp(context, 8);
		parent.addView(line, lp);
	}

	View codeBox(String content, boolean showCopy) {
		LinearLayout box = vertical(context);
		box.setBackground(roundedBg(BG_CODE, STROKE_SUBTLE, 12));
		int ph = dp(context, 12), pv = dp(context, 10);
		box.setPadding(ph, pv, ph, pv);

		LinearLayout row = horizontal(context);
		row.setGravity(Gravity.TOP);

		TextView tv = monoText(content, 11.5f, Color.rgb(212, 220, 238), false);
		tv.setLineSpacing(dp(context, 2), 1f);
		tv.setTextIsSelectable(true);
		row.addView(tv, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

		if (showCopy) {
			ImageView copy = new ImageView(context);
			copy.setImageDrawable(MaterialSymbols.drawable(context, "content_copy", TEXT_SECONDARY, 18));
			copy.setContentDescription(context.getString(R.string.perf_copy));
			copy.setPadding(dp(context, 8), dp(context, 4), dp(context, 4), dp(context, 8));
			applyRoundedRipple(copy, Color.TRANSPARENT, 0, 8);
			copy.setOnClickListener(v -> copyToClipboard(content));
			row.addView(copy, new LinearLayout.LayoutParams(dp(context, 34), dp(context, 34)));
		}
		box.addView(row);
		return box;
	}

	void copyToClipboard(String text) {
		ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
		if (cm != null) {
			cm.setPrimaryClip(ClipData.newPlainText("STS2 Performance", text));
			Toast.makeText(context, R.string.perf_copied, Toast.LENGTH_SHORT).show();
		}
	}

	// ---- Hotspot Phase Row ----

	void phaseRow(LinearLayout parent, int rank, String name, double durationMs, long count, double maxMs, double totalMs, int barColor) {
		LinearLayout block = vertical(context);
		LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		bp.topMargin = dp(context, 12);

		LinearLayout header = horizontal(context);
		header.setGravity(Gravity.CENTER_VERTICAL);
		if (rank > 0) {
			TextView rankView = labelText("#" + rank, 11.5f, rank <= 3 ? ACCENT : TEXT_MUTED, true, true);
			LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
			rp.setMarginEnd(dp(context, 8));
			header.addView(rankView, rp);
		}
		TextView title = monoText(name, 13f, TEXT_PRIMARY, true);
		title.setMaxLines(2);
		title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
		header.addView(title, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

		String shareText = totalMs > 0 && durationMs > 0
			? ms(durationMs) + "  (" + shortNumber(durationMs * 100.0 / totalMs) + "%)"
			: ms(durationMs);
		TextView value = labelText(shareText, 12.5f, barColor, true, true);
		value.setPadding(dp(context, 8), 0, 0, 0);
		header.addView(value);
		block.addView(header);

		if (maxMs > 0 && durationMs > 0) {
			ProportionBarView bar = new ProportionBarView(context);
			bar.bind((float) Math.max(0.02, Math.min(1.0, durationMs / maxMs)), barColor);
			LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, dp(context, 6));
			lp.topMargin = dp(context, 6);
			block.addView(bar, lp);
		}

		String meta = "×" + count;
		if (count > 0 && durationMs > 0) {
			meta += "  ·  " + context.getString(R.string.perf_avg_call, ms(durationMs / count));
		}
		TextView sub = labelText(meta, 11.5f, TEXT_MUTED, false, true);
		LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		sp.topMargin = dp(context, 4);
		block.addView(sub, sp);

		parent.addView(block, bp);
	}

	// ---- Tab 2: Device & Telemetry Dashboard ----

	void device(LinearLayout body) {
		JSONObject h = report.header;

		// 1. Hardware & Session Hero Card
		LinearLayout hero = card(body, null, (String) null, null);
		LinearLayout titleRow = horizontal(context);
		titleRow.setGravity(Gravity.CENTER_VERTICAL);

		LinearLayout iconHolder = vertical(context);
		iconHolder.setGravity(Gravity.CENTER);
		iconHolder.setBackground(roundedBg(ACCENT_BG, 0, 14));
		ImageView phoneIcon = new ImageView(context);
		phoneIcon.setImageDrawable(MaterialSymbols.drawable(context, "phone_android", ACCENT, 22));
		iconHolder.addView(phoneIcon, new LinearLayout.LayoutParams(dp(context, 22), dp(context, 22)));
		LinearLayout.LayoutParams ihp = new LinearLayout.LayoutParams(dp(context, 44), dp(context, 44));
		ihp.setMarginEnd(dp(context, 12));
		titleRow.addView(iconHolder, ihp);

		LinearLayout deviceMeta = vertical(context);
		String model = (h.optString("manufacturer") + " " + h.optString("model")).trim();
		if (model.isEmpty()) model = context.getString(R.string.perf_unknown);
		deviceMeta.addView(labelText(model, 17.5f, TEXT_PRIMARY, true, false));

		List<String> subParts = new ArrayList<>();
		String soc = h.optString("soc");
		if (!soc.isEmpty()) subParts.add(soc);
		String sdk = h.optString("sdk");
		if (!sdk.isEmpty()) subParts.add("Android SDK " + sdk);
		if (!subParts.isEmpty()) {
			TextView sub = labelText(TextUtils.join(" · ", subParts), 12.5f, TEXT_SECONDARY, false, true);
			LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			sp.topMargin = dp(context, 2);
			deviceMeta.addView(sub, sp);
		}
		titleRow.addView(deviceMeta, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
		hero.addView(titleRow);

		if (h.has("wall_time_ms")) {
			LinearLayout startedRow = horizontal(context);
			startedRow.setGravity(Gravity.CENTER_VERTICAL);
			startedRow.setBackground(roundedBg(BG_TILE, 0, 12));
			startedRow.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
			startedRow.addView(labelText(context.getString(R.string.perf_start), 12f, TEXT_SECONDARY, false, false),
				new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
			startedRow.addView(labelText(
				DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(new Date(h.optLong("wall_time_ms"))),
				12.5f, TEXT_PRIMARY, true, true));
			LinearLayout.LayoutParams srp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			srp.topMargin = dp(context, 12);
			hero.addView(startedRow, srp);
		}

		// Compact spec grid
		List<View> specs = new ArrayList<>();
		addSpecTile(specs, R.string.perf_game, h.optString("game_version"));
		addSpecTile(specs, R.string.perf_compat, h.optString("selected_compat_target"));
		addSpecTile(specs, R.string.perf_launcher, h.optString("version"));
		addSpecTile(specs, R.string.perf_renderer, h.optString("renderer_setting"));
		if (h.optInt("render_width") > 0) {
			specs.add(metricTile(context.getString(R.string.perf_resolution),
				h.optInt("render_width") + " × " + h.optInt("render_height"), null, TEXT_PRIMARY, 0));
		}
		if (h.optInt("fps_limit", -1) >= 0) {
			specs.add(metricTile(context.getString(R.string.perf_limit),
				h.optInt("fps_limit") == 0 ? "∞" : h.optString("fps_limit") + " FPS", null, TEXT_PRIMARY, 0));
		}
		if (h.optInt("msaa", -1) >= 0) {
			specs.add(metricTile("MSAA", h.optInt("msaa") == 0 ? context.getString(R.string.perf_disabled) : h.optString("msaa") + "×", null, TEXT_PRIMARY, 0));
		}
		if (h.optBoolean("combat_scale", false)) {
			specs.add(metricTile(context.getString(R.string.perf_combat_scale),
				h.optInt("combat_scale_percent", 80) + "%", null, ACCENT, 0));
		}
		if (h.has(ExtraSettingsRepository.KEY_POWER_SAVING_MODE)) {
			boolean saving = h.optBoolean(ExtraSettingsRepository.KEY_POWER_SAVING_MODE);
			addSpecTile(specs, R.string.perf_power_saving, context.getString(saving ? R.string.perf_enabled : R.string.perf_disabled));
		}
		if (h.has(ExtraSettingsRepository.KEY_LOW_LEVEL_OPTIMIZATION_ENABLED)) {
			boolean opt = h.optBoolean(ExtraSettingsRepository.KEY_LOW_LEVEL_OPTIMIZATION_ENABLED, true);
			specs.add(metricTile(context.getString(R.string.perf_low_level_opt),
				context.getString(opt ? R.string.perf_enabled : R.string.perf_disabled), null,
				opt ? SEV_SMOOTH : TEXT_SECONDARY, 0));
		}
		addTileGrid(hero, specs, 2, 14);

		if (driver != null && !driver.isEmpty()) {
			View box = codeBox(driver, true);
			LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			bp.topMargin = dp(context, 12);
			hero.addView(box, bp);
		}

		// 2. System Telemetry Card with Sparklines
		TextView sampleBadge = report.systems.isEmpty() ? null
			: pill(context.getString(R.string.perf_telemetry_trend, report.systems.size()), TEXT_SECONDARY, BG_TILE, false);
		LinearLayout systemCard = card(body, "speed", R.string.perf_system, sampleBadge);
		List<View> gaugeTiles = buildGaugeTiles(null);
		if (gaugeTiles.isEmpty()) {
			TextView empty = labelText(context.getString(R.string.perf_no_system), 13f, TEXT_MUTED, false, false);
			LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			ep.topMargin = dp(context, 10);
			systemCard.addView(empty, ep);
		} else {
			addTileGrid(systemCard, gaugeTiles, 2, 12);
		}

		powerCard(body);

		// Collapsible Raw Header Drawer Card
		LinearLayout rawCard = card(body, null, (String) null, null);
		LinearLayout rawHeader = horizontal(context);
		rawHeader.setGravity(Gravity.CENTER_VERTICAL);
		rawHeader.setMinimumHeight(dp(context, 40));

		ImageView codeIcon = new ImageView(context);
		codeIcon.setImageDrawable(MaterialSymbols.drawable(context, "code", ACCENT, 18));
		LinearLayout.LayoutParams cip = new LinearLayout.LayoutParams(dp(context, 18), dp(context, 18));
		cip.setMarginEnd(dp(context, 8));
		rawHeader.addView(codeIcon, cip);

		TextView rawTitle = labelText(context.getString(R.string.perf_raw), 14f, TEXT_PRIMARY, true, false);
		rawHeader.addView(rawTitle, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

		ImageView chevron = new ImageView(context);
		chevron.setImageDrawable(MaterialSymbols.drawable(context, "expand_more", TEXT_SECONDARY, 22));
		rawHeader.addView(chevron, new LinearLayout.LayoutParams(dp(context, 22), dp(context, 22)));
		applyRoundedRipple(rawHeader, Color.TRANSPARENT, 0, 10);
		rawCard.addView(rawHeader, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

		LinearLayout rawContainer = vertical(context);
		rawContainer.setVisibility(View.GONE);
		LinearLayout.LayoutParams rcp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		rcp.topMargin = dp(context, 10);
		rawCard.addView(rawContainer, rcp);

		rawHeader.setOnClickListener(v -> {
			boolean show = rawContainer.getVisibility() != View.VISIBLE;
			if (show && rawContainer.getChildCount() == 0) {
				String pretty;
				try { pretty = h.toString(2); }
				catch (JSONException e) { pretty = h.toString(); }
				rawContainer.addView(codeBox(pretty, true));
			}
			rawContainer.setVisibility(show ? View.VISIBLE : View.GONE);
			chevron.setImageDrawable(MaterialSymbols.drawable(context, show ? "expand_less" : "expand_more", TEXT_SECONDARY, 22));
		});
	}

	private void powerCard(LinearLayout body) {
		PerformanceReport.Power p = report.power;
		TextView coverage = p.coveredNs == 0 ? null : pill(context.getString(R.string.perf_power_coverage,
			shortNumber(100.0 * p.coveredNs / p.spanNs)), COMP_CPU, SEV_SMOOTH_BG, false);
		LinearLayout section = card(body, "bolt", R.string.perf_power, coverage);
		if (p.battery.issue != null) {
			powerNote(section, switch (p.battery.issue) {
				case EXTERNAL -> R.string.perf_power_external;
				case STATUS -> R.string.perf_power_unavailable;
				case CURRENT -> R.string.perf_power_no_current;
				case VOLTAGE -> R.string.perf_power_no_voltage;
				case UNCERTAIN -> R.string.perf_power_uncertain;
			});
			return;
		}
		row(section, R.string.perf_power_interpretation, context.getString(p.battery.positiveDischarge()
			? R.string.perf_power_positive : R.string.perf_power_negative, p.battery.milliamps() ? "mA" : "µA"));
		if (p.coveredNs == 0) {
			row(section, R.string.perf_power_peak, number(p.peakW) + " W");
			powerNote(section, R.string.perf_power_isolated);
			return;
		}
		row(section, R.string.perf_power_time, span(p.coveredNs) + " / " + span(p.spanNs));
		List<View> tiles = new ArrayList<>();
		tiles.add(metricTile(context.getString(R.string.perf_power_mean), number(p.meanW) + " W", null, COMP_CPU, 0));
		tiles.add(metricTile(context.getString(R.string.perf_power_energy), number(p.energyMwh) + " mWh", null, TEXT_PRIMARY, 0));
		tiles.add(metricTile(context.getString(R.string.perf_power_p95), number(p.p95W) + " W", null, TEXT_PRIMARY, 0));
		tiles.add(metricTile(context.getString(R.string.perf_power_peak), number(p.peakW) + " W", null, TEXT_PRIMARY, 0));
		if (Double.isFinite(p.mjPerFrame)) {
			tiles.add(metricTile(context.getString(R.string.perf_energy_frame), number(p.mjPerFrame) + " mJ", null, TEXT_PRIMARY, 0));
			tiles.add(metricTile(context.getString(R.string.perf_power_efficiency), number(p.fpsPerW) + " FPS/W", null, TEXT_PRIMARY, 0));
		}
		addTileGrid(section, tiles, 2, 10);
		row(section, R.string.perf_power_trend, "0 – " + number(p.peakW) + " W");
		MiniSparklineView trend = new MiniSparklineView(context, p.watts, COMP_CPU, p);
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, dp(context, 64));
		lp.topMargin = dp(context, 8);
		section.addView(trend, lp);
		powerNote(section, R.string.perf_power_note);
	}

	private void powerNote(LinearLayout section, int message) {
		TextView note = labelText(context.getString(message), 12f, TEXT_SECONDARY, false, false);
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		lp.topMargin = dp(context, 10);
		section.addView(note, lp);
	}

	private void addSpecTile(List<View> tiles, int titleRes, String value) {
		if (value == null || value.isEmpty()) return;
		tiles.add(metricTile(context.getString(titleRes), value, null, TEXT_PRIMARY, 0));
	}

	private List<View> buildGaugeTiles(JSONObject sample) {
		List<View> tiles = new ArrayList<>();
		if (sample != null) {
			double watts = report.power.battery.watts(sample);
			if (Double.isFinite(watts)) tiles.add(metricTile(context.getString(R.string.perf_power),
				number(watts) + " W", null, COMP_CPU, COMP_CPU));
		}
		for (Gauge g : Gauge.values()) {
			String value;
			double peak;
			double[] series = null;
			if (sample != null) {
				double reading = g.value(sample, report.power.battery);
				if (!Double.isFinite(reading)) continue;
				String suffix = g.unit.isEmpty() ? "" : " " + g.unit;
				value = number(reading) + suffix;
				peak = reading;
			} else {
				value = ranges[g.ordinal()];
				if (value == null || value.isEmpty()) continue;
				peak = gaugeMax[g.ordinal()];
				series = gaugeSeries[g.ordinal()];
			}
			int color = gaugeColor(g, peak);
			String title = g == Gauge.RSS ? "RSS" : context.getString(g.title);
			LinearLayout tile = metricTile(title, value, null, color, g.accentColor);
			if (series != null) {
				MiniSparklineView spark = new MiniSparklineView(context, series, g.accentColor, null);
				LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(MATCH_PARENT, dp(context, 24));
				sp.topMargin = dp(context, 6);
				tile.addView(spark, sp);
			}
			tiles.add(tile);
		}
		return tiles;
	}

	private int gaugeColor(Gauge g, double value) {
		if (!Double.isFinite(value)) return TEXT_PRIMARY;
		if (g == Gauge.TEMP) {
			if (value >= 45) return SEV_FREEZE;
			if (value >= 40) return SEV_HEAVY;
			if (value >= 37) return SEV_STUTTER;
			return TEXT_PRIMARY;
		}
		if (g == Gauge.THERMAL) {
			if (value >= 4) return SEV_FREEZE;
			if (value >= 3) return SEV_HEAVY;
			if (value >= 2) return SEV_STUTTER;
			return SEV_SMOOTH;
		}
		return TEXT_PRIMARY;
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

	// ---- Frame Details Bottom Sheet ----

	void frameHeader(LinearLayout parent, PerformanceReport.Peak peak) {
		LinearLayout topRow = horizontal(context);
		topRow.setGravity(Gravity.CENTER_VERTICAL);

		int sevColor = severityColor(peak.durationMs);
		int sevBg = severityBg(peak.durationMs);

		TextView dur = labelText(ms(peak.durationMs), 28f, sevColor, true, true);
		topRow.addView(dur, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

		topRow.addView(pill(severityLabel(peak.durationMs), sevColor, sevBg, false));
		parent.addView(topRow, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

		// Metadata pills strip
		LinearLayout tags = horizontal(context);
		tags.setGravity(Gravity.CENTER_VERTICAL);
		LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		tp.topMargin = dp(context, 8);

		addTag(tags, time(peak.elapsedNs), TEXT_PRIMARY, BG_TILE, true);
		if (peak.frameId >= 0) addTag(tags, "#" + peak.frameId, ACCENT, ACCENT_BG, true);
		addTag(tags, labelFor(peak.visibility), TEXT_SECONDARY, BG_TILE, false);
		parent.addView(tags, tp);
	}

	private void addTag(LinearLayout row, String text, int color, int bg, boolean mono) {
		TextView p = pill(text, color, bg, mono);
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
		if (row.getChildCount() > 0) lp.setMarginStart(dp(context, 6));
		row.addView(p, lp);
	}

	void frame(LinearLayout parent, PerformanceReport.Peak peak, JSONObject batch) {
		JSONArray samples = batch.optJSONArray("samples");
		JSONArray sample = samples == null ? null : samples.optJSONArray(peak.index);
		if (sample == null || sample.optLong(0, -1) != peak.elapsedNs) {
			banner(parent, "error", context.getString(R.string.perf_changed), SEV_FREEZE, SEV_FREEZE_BG, 0);
			return;
		}
		long interval = sample.optLong(1), render = sample.optLong(2), cpu = sample.optLong(3), swap = sample.optLong(4);
		long wall = render + Math.max(0, swap);
		long wait = interval < 0 ? -1 : Math.max(0, interval - wall);
		long gap = cpu < 0 ? -1 : Math.max(0, wall - cpu);
		JSONObject slow = find(batch.optJSONArray("slow_attribution"), peak, false);
		long measured = slow == null ? -1 : slow.optLong("measured_ns", -1);
		long unattributed = slow == null ? -1 : slow.optLong("unattributed_ns", -1);

		// 1. Visual Frame Time Breakdown Card
		LinearLayout breakdownCard = sheetCard(parent, "dashboard", R.string.perf_breakdown,
			slow != null ? pill(labelFor(peak.dominant), colorForDominant(peak.dominant), BG_TILE, false) : null);

		List<Segment> segs = new ArrayList<>();
		if (measured >= 0 && unattributed >= 0) {
			if (measured > 0) segs.add(new Segment(measured / 1e6, COMP_MEASURED, context.getString(R.string.perf_measured), ns(measured)));
			if (unattributed > 0) segs.add(new Segment(unattributed / 1e6, COMP_UNATTRIBUTED, context.getString(R.string.perf_remaining), ns(unattributed)));
		} else if (render > 0) {
			segs.add(new Segment(render / 1e6, COMP_UNATTRIBUTED, context.getString(R.string.perf_render), ns(render)));
		}
		if (swap > 0) segs.add(new Segment(swap / 1e6, COMP_SWAP, context.getString(R.string.perf_swap), ns(swap)));
		if (wait > 0) segs.add(new Segment(wait / 1e6, COMP_WAIT, context.getString(R.string.perf_wait), ns(wait)));
		addStackedBreakdown(breakdownCard, segs, 11, 12);

		// CPU vs Non-CPU split inside Wall Time
		if (cpu >= 0 && wall > 0) {
			breakdownCard.addView(thinDivider(14, 10));
			breakdownCard.addView(labelText(context.getString(R.string.perf_cpu_split), 12f, TEXT_SECONDARY, true, false));
			List<Segment> cpuSegs = new ArrayList<>();
			long effectiveCpu = Math.min(cpu, wall);
			if (effectiveCpu > 0) cpuSegs.add(new Segment(effectiveCpu / 1e6, COMP_CPU, context.getString(R.string.perf_cpu), ns(cpu)));
			if (gap > 0) cpuSegs.add(new Segment(gap / 1e6, COMP_GAP, context.getString(R.string.perf_gap), ns(gap)));
			addStackedBreakdown(breakdownCard, cpuSegs, 8, 8);
		}

		// Compact 2-column timing tile grid
		List<View> timingTiles = new ArrayList<>();
		timingTiles.add(metricTile(context.getString(R.string.perf_interval), ns(interval), null, severityColor(interval / 1e6), 0));
		timingTiles.add(metricTile(context.getString(R.string.perf_wall), ns(wall), null, TEXT_PRIMARY, 0));
		timingTiles.add(metricTile(context.getString(R.string.perf_render), ns(render), null, TEXT_PRIMARY, COMP_UNATTRIBUTED));
		timingTiles.add(metricTile(context.getString(R.string.perf_swap), swap < 0 ? "— (Vulkan)" : ns(swap), null, TEXT_PRIMARY, COMP_SWAP));
		timingTiles.add(metricTile(context.getString(R.string.perf_cpu), ns(cpu), null, TEXT_PRIMARY, COMP_CPU));
		timingTiles.add(metricTile(context.getString(R.string.perf_gap), ns(gap), null, TEXT_PRIMARY, COMP_GAP));
		if (wait >= 0) {
			timingTiles.add(metricTile(context.getString(R.string.perf_wait), ns(wait), null, TEXT_PRIMARY, COMP_WAIT));
		}
		if (slow != null && slow.optInt("dropped_spans") > 0) {
			timingTiles.add(metricTile(context.getString(R.string.perf_lost), slow.optString("dropped_spans"), null, SEV_STUTTER, SEV_STUTTER));
		}
		addTileGrid(breakdownCard, timingTiles, 2, 14);

		// 2. Measured Phases Breakdown Card
		if (slow != null) {
			phases(parent, slow.optJSONArray("phases"), render / 1e6);
		}

		// 3. Game State & Previous State Card
		JSONObject current = slow == null ? null : slow.optJSONObject("state");
		if (current == null) current = find(batch.optJSONArray("state_runs"), peak, true);
		JSONObject previous = slow == null ? null : slow.optJSONObject("previous_state");
		JSONObject extraCtx = slow != null && (current == null || !current.has("context")) ? slow.optJSONObject("context") : null;
		if (current != null || previous != null || extraCtx != null) {
			LinearLayout stateCard = sheetCard(parent, "layers", R.string.perf_state, null);
			if (current != null) stateContent(stateCard, current, false);
			if (extraCtx != null) marker(stateCard, extraCtx);
			if (previous != null) {
				if (current != null || extraCtx != null) stateCard.addView(thinDivider(12, 10));
				stateCard.addView(labelText(context.getString(R.string.perf_before), 12.5f, ACCENT, true, false));
				stateContent(stateCard, previous, true);
			}
		}

		// 4. Managed Memory & GC Pauses Card
		memory(parent, batch, peak);

		// 5. Nearby Device Telemetry Card
		if (!report.systems.isEmpty()) {
			JSONObject system = nearest(peak.elapsedNs);
			LinearLayout sysCard = sheetCard(parent, "phone_android", R.string.perf_device,
				pill(time(system.optLong("elapsed_ns")), TEXT_SECONDARY, BG_TILE, true));
			TextView nearbyNote = labelText(context.getString(R.string.perf_nearby, time(system.optLong("elapsed_ns"))), 11.5f, TEXT_MUTED, false, true);
			LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			np.topMargin = dp(context, 4);
			sysCard.addView(nearbyNote, np);
			addTileGrid(sysCard, buildGaugeTiles(system), 2, 10);
		}

		// 6. Footnote
		banner(parent, "info", context.getString(R.string.perf_note), TEXT_MUTED, BG_CARD, STROKE_SUBTLE);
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

	private void phases(LinearLayout parent, JSONArray data, double renderMs) {
		if (data == null || data.length() == 0) return;
		List<JSONObject> list = new ArrayList<>();
		for (int i = 0; i < data.length() && i < 40; i++) {
			JSONObject p = data.optJSONObject(i);
			if (p != null && p.has("phase") && p.optLong("exclusive_ns", -1) >= 0) list.add(p);
		}
		if (list.isEmpty()) return;
		list.sort(Comparator.comparingLong((JSONObject p) -> p.optLong("exclusive_ns")).reversed());

		LinearLayout phaseCard = sheetCard(parent, "bolt", R.string.perf_measured,
			pill(String.valueOf(list.size()), ACCENT, ACCENT_BG, true));
		TextView subtitle = labelText(context.getString(R.string.perf_exclusive), 12f, TEXT_MUTED, false, false);
		LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		sp.topMargin = dp(context, 4);
		phaseCard.addView(subtitle, sp);

		double maxMs = list.get(0).optLong("exclusive_ns") / 1e6;
		for (int i = 0; i < list.size(); i++) {
			JSONObject p = list.get(i);
			double durMs = p.optLong("exclusive_ns") / 1e6;
			phaseRow(phaseCard, i + 1, p.optString("phase"), durMs, p.optLong("count", 1), maxMs, renderMs, COMP_MEASURED);
			if (p.has("slowest_ns")) {
				TextView slowest = labelText(context.getString(R.string.perf_slowest, ns(p.optLong("slowest_ns"))), 11.5f, TEXT_SECONDARY, false, true);
				LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
				slp.topMargin = dp(context, 2);
				phaseCard.addView(slowest, slp);
			}
			String detail = p.optString("detail");
			if (!detail.isEmpty()) {
				View box = codeBox(detail, true);
				LinearLayout.LayoutParams dpLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
				dpLp.topMargin = dp(context, 6);
				phaseCard.addView(box, dpLp);
			}
		}
	}

	private void stateContent(LinearLayout parent, JSONObject state, boolean compact) {
		if (state.optInt("act_index", -1) >= 0 || state.optInt("act_floor", -1) >= 0 || state.optInt("round", -1) >= 0) {
			TextView loc = pill(context.getString(R.string.perf_location, index(state, "act_index"), index(state, "act_floor"), index(state, "round")),
				ACCENT, ACCENT_BG, false);
			LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
			lp.topMargin = dp(context, compact ? 8 : 10);
			parent.addView(loc, lp);
		}
		row(parent, R.string.perf_room, state.optString("room"));
		row(parent, R.string.perf_screen, state.optString("screen"));
		row(parent, R.string.perf_action, state.optString("action"));
		row(parent, R.string.perf_mask, state.optString("mask"));
		marker(parent, state.optJSONObject("context"));
	}

	private String index(JSONObject state, String key) { return state.optInt(key, -1) < 0 ? "—" : state.optString(key); }

	private void marker(LinearLayout parent, JSONObject marker) {
		if (marker == null) return;
		row(parent, R.string.perf_context, marker.optString("phase"));
		String detail = marker.optString("detail");
		if (!detail.isEmpty()) {
			View box = codeBox(detail, true);
			LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			lp.topMargin = dp(context, 6);
			parent.addView(box, lp);
		}
	}

	private void memory(LinearLayout parent, JSONObject batch, PerformanceReport.Peak peak) {
		JSONArray rows = batch.optJSONArray("managed_samples");
		JSONArray mem = rows == null ? null : rows.optJSONArray(peak.index);
		long alloc = mem == null ? -1 : mem.optLong(0, -1);

		List<JSONObject> matchingPauses = new ArrayList<>();
		JSONArray pauses = batch.optJSONArray("gc_events");
		if (pauses != null) {
			for (int i = 0; i < pauses.length(); i++) {
				JSONObject p = pauses.optJSONObject(i);
				if (p == null || (p.has("sample_index") ? p.optInt("sample_index", -1) != peak.index
					: peak.frameId < 0 || p.optLong("frame_id", -1) != peak.frameId)) continue;
				matchingPauses.add(p);
			}
		}
		if (alloc < 0 && matchingPauses.isEmpty()) return;

		LinearLayout memCard = sheetCard(parent, "tune", R.string.perf_managed, null);
		if (alloc >= 0) {
			row(memCard, R.string.perf_alloc, bytes(alloc));
		}
		for (JSONObject p : matchingPauses) {
			long durNs = p.optLong("end_ns") - p.optLong("start_ns");
			String label = "GC " + p.optString("generation") + " · " + p.optString("reason");
			LinearLayout badge = horizontal(context);
			badge.setGravity(Gravity.CENTER_VERTICAL);
			badge.setBackground(roundedBg(SEV_STUTTER_BG, 0, 10));
			badge.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
			badge.addView(labelText(label, 12.5f, SEV_STUTTER, true, false), new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
			badge.addView(labelText(ns(durNs), 13f, SEV_STUTTER, true, true));
			LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			bp.topMargin = dp(context, 8);
			memCard.addView(badge, bp);
		}
	}

	// ---- Lightweight Zero-Allocation Inline Canvas Widgets ----

	static final class StackedBarView extends View {
		private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
		private final RectF rect = new RectF();
		private final float dp;
		private double[] fractions = new double[0];
		private int[] colors = new int[0];
		private int count;

		StackedBarView(Context context) {
			super(context);
			dp = getResources().getDisplayMetrics().density;
			paint.setStyle(Paint.Style.FILL);
		}

		void bind(List<Segment> segments, double total) {
			int n = 0;
			for (Segment s : segments) if (s.value > 0) n++;
			if (fractions.length < n) {
				fractions = new double[n];
				colors = new int[n];
			}
			count = 0;
			for (Segment s : segments) {
				if (s.value <= 0) continue;
				fractions[count] = s.value / total;
				colors[count] = s.color;
				count++;
			}
			invalidate();
		}

		@Override protected void onDraw(Canvas canvas) {
			int w = getWidth(), h = getHeight();
			if (w <= 0 || h <= 0) return;
			float radius = h / 2f;
			if (count == 0) {
				paint.setColor(TRACK_BG);
				rect.set(0, 0, w, h);
				canvas.drawRoundRect(rect, radius, radius, paint);
				return;
			}
			float gap = count > 1 ? 2f * dp : 0;
			float available = Math.max(0, w - gap * (count - 1));
			float minSlice = Math.min(4f * dp, available / count);
			float x = 0;
			// Ensure each non-zero segment gets at least minSlice without exceeding available width.
			float extraNeeded = 0;
			float shrinkable = 0;
			for (int i = 0; i < count; i++) {
				float raw = (float) (fractions[i] * available);
				if (raw < minSlice) extraNeeded += minSlice - raw;
				else shrinkable += raw - minSlice;
			}
			for (int i = 0; i < count; i++) {
				float raw = (float) (fractions[i] * available);
				float segW;
				if (raw < minSlice) {
					segW = minSlice;
				} else if (extraNeeded > 0 && shrinkable > 0) {
					segW = raw - (raw - minSlice) * (extraNeeded / shrinkable);
				} else {
					segW = raw;
				}
				float end = i == count - 1 ? w : Math.min(w, x + segW);
				paint.setColor(colors[i]);
				rect.set(x, 0, end, h);
				canvas.drawRoundRect(rect, Math.min(radius, (end - x) / 2f), radius, paint);
				x = end + gap;
			}
		}
	}

	static final class ProportionBarView extends View {
		private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
		private final RectF rect = new RectF();
		private float fraction;
		private int fillColor = ACCENT;

		ProportionBarView(Context context) {
			super(context);
			paint.setStyle(Paint.Style.FILL);
		}

		void bind(float fraction, int color) {
			this.fraction = Math.max(0f, Math.min(1f, fraction));
			this.fillColor = color;
			invalidate();
		}

		@Override protected void onDraw(Canvas canvas) {
			int w = getWidth(), h = getHeight();
			if (w <= 0 || h <= 0) return;
			float r = h / 2f;
			paint.setColor(TRACK_BG);
			rect.set(0, 0, w, h);
			canvas.drawRoundRect(rect, r, r, paint);
			if (fraction > 0) {
				float fillW = Math.max(h, w * fraction);
				paint.setColor(fillColor);
				rect.set(0, 0, Math.min(w, fillW), h);
				canvas.drawRoundRect(rect, r, r, paint);
			}
		}
	}

	static final class MiniSparklineView extends View {
		private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
		private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
		private final Path linePath = new Path();
		private final Path areaPath = new Path();
		private final float dp;
		private final double[] values;
		private final int color;
		private final PerformanceReport.Power power;

		MiniSparklineView(Context context, double[] values, int color, PerformanceReport.Power power) {
			super(context);
			this.values = values;
			this.color = color;
			this.power = power;
			dp = getResources().getDisplayMetrics().density;
			line.setColor(color);
			line.setStyle(Paint.Style.STROKE);
			line.setStrokeWidth(1.5f * dp);
			line.setStrokeCap(Paint.Cap.ROUND);
			line.setStrokeJoin(Paint.Join.ROUND);
			fill.setStyle(Paint.Style.FILL);
		}

		@Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
			rebuild();
		}

		private void rebuild() {
			linePath.reset();
			areaPath.reset();
			int w = getWidth(), h = getHeight();
			if (values.length < 2 || w <= 0 || h <= 0) return;
			double min = 0, max = power == null ? 0 : power.peakW;
			if (power == null) {
				min = max = values[0];
				for (double v : values) {
					if (v < min) min = v;
					if (v > max) max = v;
				}
			}
			double span = max - min;
			if (span <= 0) span = 1;
			float pad = 2f * dp;
			float usableH = Math.max(1f, h - pad * 2);
			for (int i = 0; i < values.length; i++) {
				if (!Double.isFinite(values[i])) continue;
				float x = power == null ? w * i / (float) (values.length - 1) : w * (power.offsetNs[i] / (float) power.spanNs);
				float y = h - pad - (float) ((values[i] - min) / span) * usableH;
				if (i == 0 || (power != null && !power.connected(i))) {
					linePath.moveTo(x, y);
					areaPath.moveTo(x, h);
				}
				linePath.lineTo(x, y);
				areaPath.lineTo(x, y);
				if (i == values.length - 1 || (power != null && !power.connected(i + 1))) {
					areaPath.lineTo(x, h);
					areaPath.close();
				}
			}
			fill.setShader(new LinearGradient(0, 0, 0, h,
				Color.argb(65, Color.red(color), Color.green(color), Color.blue(color)),
				Color.argb(4, Color.red(color), Color.green(color), Color.blue(color)),
				Shader.TileMode.CLAMP));
		}

		@Override protected void onDraw(Canvas canvas) {
			if (values.length < 2) return;
			canvas.drawPath(areaPath, fill);
			canvas.drawPath(linePath, line);
		}
	}
}
