package com.godot.game;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.SeekBar;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;

/** Elapsed-time overview with severity-colored peaks and FPS view. Touch picks visible peaks; steps visit every batch. */
final class PerformanceTimeline extends View {
	enum Mode { PEAK_MS, FPS }

	private static final double DEFAULT_BUDGET_MS = 16.67;
	private static final double[] LEVELS_MS = {33.33, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 30000, 60000};
	private static final double[] TIME_STEPS = {0.01, 0.02, 0.05, 0.1, 0.2, 0.5, 1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600};

	private static final int COLOR_MINT = Color.rgb(110, 231, 183);
	private static final int COLOR_SKY = Color.rgb(125, 211, 252);
	private static final int COLOR_AMBER = Color.rgb(252, 211, 77);
	private static final int COLOR_ORANGE = Color.rgb(251, 146, 60);
	private static final int COLOR_ROSE = Color.rgb(248, 113, 113);
	private static final int COLOR_FPS_LINE = Color.rgb(129, 140, 248);
	private static final int COLOR_CARD_BG = Color.rgb(27, 31, 43);

	private record Tick(float position, String label, boolean accent) {}

	private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint accentText = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint budgetBand = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint reference = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint avgLine = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint fpsLine = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint fpsFill = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint spotlight = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint marker = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Path avgPath = new Path();
	private final Path fpsLinePath = new Path();
	private final Path fpsAreaPath = new Path();
	private final RectF barRect = new RectF();
	private final ArrayList<Tick> levels = new ArrayList<>();
	private final ArrayList<Tick> times = new ArrayList<>();
	private final float dp;
	private final int slop, foreground;

	private List<PerformanceReport.Point> points = Collections.emptyList();
	private long originNs, startNs, spanNs;
	private double thresholdMs = DEFAULT_BUDGET_MS;
	private Mode mode = Mode.PEAK_MS;
	private int selected = -1;
	private IntConsumer onSelected;
	private float left, right, top, bottom, referenceY, barHalfWidth;
	private double scale, fpsCeiling;
	private int columns, barCount;
	private boolean hasAvgPath, hasFpsPath;
	private int[] indices = new int[0];
	private float[] barX = new float[0];
	private float[] barTop = new float[0];
	private int[] barColors = new int[0];
	private float downX, downY;
	private boolean tracking, scrubbing;

	PerformanceTimeline(Context context) {
		super(context);
		dp = getResources().getDisplayMetrics().density;
		slop = ViewConfiguration.get(context).getScaledTouchSlop();
		foreground = Color.rgb(241, 244, 250);

		float labelPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, getResources().getDisplayMetrics());
		text.setColor(Color.rgb(148, 156, 174));
		text.setTextSize(labelPx);
		text.setFontFeatureSettings("tnum");

		accentText.setColor(COLOR_MINT);
		accentText.setTextSize(labelPx);
		accentText.setFakeBoldText(true);
		accentText.setFontFeatureSettings("tnum");

		grid.setColor(Color.argb(40, 148, 163, 184));
		grid.setStrokeWidth(dp);
		grid.setPathEffect(new DashPathEffect(new float[]{3 * dp, 4 * dp}, 0));

		budgetBand.setStyle(Paint.Style.FILL);
		budgetBand.setColor(Color.argb(18, 110, 231, 183));

		reference.setColor(Color.argb(185, 110, 231, 183));
		reference.setStrokeWidth(1.25f * dp);
		reference.setPathEffect(new DashPathEffect(new float[]{5 * dp, 3.5f * dp}, 0));

		barPaint.setStyle(Paint.Style.FILL);

		avgLine.setStyle(Paint.Style.STROKE);
		avgLine.setColor(Color.argb(145, 226, 232, 240));
		avgLine.setStrokeWidth(1.35f * dp);
		avgLine.setStrokeJoin(Paint.Join.ROUND);
		avgLine.setStrokeCap(Paint.Cap.ROUND);

		fpsLine.setStyle(Paint.Style.STROKE);
		fpsLine.setColor(COLOR_FPS_LINE);
		fpsLine.setStrokeWidth(2f * dp);
		fpsLine.setStrokeJoin(Paint.Join.ROUND);
		fpsLine.setStrokeCap(Paint.Cap.ROUND);

		fpsFill.setStyle(Paint.Style.FILL);

		spotlight.setStyle(Paint.Style.FILL);
		spotlight.setColor(Color.argb(24, 241, 244, 250));

		marker.setStrokeWidth(1.35f * dp);
	}

	void setThresholdMs(double ms) {
		double next = Double.isFinite(ms) && ms > 0 ? ms : DEFAULT_BUDGET_MS;
		if (Math.abs(next - thresholdMs) < 0.001) return;
		thresholdMs = next;
		rebuild();
		invalidate();
	}

	void setMode(Mode next) {
		if (next == null || mode == next) return;
		mode = next;
		rebuild();
		invalidate();
	}

	Mode getMode() {
		return mode;
	}

	void bind(List<PerformanceReport.Point> points, long originNs, int selectedIndex, IntConsumer onSelected) {
		this.points = points;
		this.originNs = originNs;
		this.onSelected = onSelected;
		selected = points.isEmpty() ? -1 : selectedIndex;
		setFocusable(!points.isEmpty());
		rebuild();
		invalidate();
	}

	void select(int index) {
		if (selected == index) return;
		selected = index;
		invalidate();
		sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
	}

	@Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
		rebuild();
	}

	// Linear up to one frame budget, then logarithmic so a loading stall doesn't flatten gameplay.
	private double units(double ms) {
		return ms <= thresholdMs ? ms / thresholdMs : 1 + Math.log(ms / thresholdMs);
	}

	private float yForMs(double ms) {
		return bottom - (float) (units(Math.max(0, ms)) * scale);
	}

	private float yForFps(double fps) {
		if (!Double.isFinite(fps) || fpsCeiling <= 0) return bottom;
		double clamped = Math.max(0, Math.min(fpsCeiling, fps));
		return bottom - (float) ((clamped / fpsCeiling) * (bottom - top));
	}

	private int colorForMs(double ms) {
		if (ms <= thresholdMs) return COLOR_MINT;
		if (ms <= 33.33) return COLOR_SKY;
		if (ms <= 50.0) return COLOR_AMBER;
		if (ms <= 100.0) return COLOR_ORANGE;
		return COLOR_ROSE;
	}

	private int colorForFps(double fps) {
		if (!Double.isFinite(fps)) return COLOR_FPS_LINE;
		double target = 1000.0 / thresholdMs;
		if (fps >= target * 0.9) return COLOR_MINT;
		if (fps >= 30.0) return COLOR_SKY;
		if (fps >= 20.0) return COLOR_AMBER;
		return COLOR_ROSE;
	}

	private int column(PerformanceReport.Point point) {
		return spanNs == 0 ? 0 : (int) Math.round((point.elapsedNs - startNs) * (double) columns / spanNs);
	}

	private float x(int column) {
		return spanNs == 0 ? (left + right) / 2 : left + (right - left) * column / columns;
	}

	private static String duration(double ms) {
		if (ms < 1000) return String.format(Locale.ROOT, ms == Math.rint(ms) ? "%.0f ms" : "%.1f ms", ms);
		return String.format(Locale.ROOT, ms % 1000 == 0 ? "%.0f s" : "%.1f s", ms / 1000);
	}

	private void rebuild() {
		barCount = 0;
		hasAvgPath = false;
		hasFpsPath = false;
		avgPath.reset();
		fpsLinePath.reset();
		fpsAreaPath.reset();
		levels.clear();
		times.clear();
		if (points.isEmpty() || getWidth() == 0 || getHeight() == 0) return;

		startNs = points.get(0).elapsedNs;
		spanNs = points.get(points.size() - 1).elapsedNs - startNs;
		float lineHeight = text.descent() - text.ascent();
		top = Math.max(10 * dp, lineHeight / 2 + 4 * dp);
		bottom = getHeight() - lineHeight - 12 * dp;
		right = getWidth() - 8 * dp;

		if (mode == Mode.PEAK_MS) {
			rebuildPeakLayout(lineHeight);
		} else {
			rebuildFpsLayout(lineHeight);
		}
		if (right <= left || bottom <= top) return;
		timeTicks();

		// Compact adjacent peaks into screen columns once, not on every scrub redraw.
		columns = Math.max(1, Math.round((right - left) / (4f * dp)));
		int capacity = Math.min(points.size(), columns + 1);
		if (indices.length < capacity) {
			indices = new int[capacity];
			barX = new float[capacity];
			barTop = new float[capacity];
			barColors = new int[capacity];
		}
		int previous = -1;
		for (int i = 0; i < points.size(); i++) {
			PerformanceReport.Point point = points.get(i);
			int column = column(point);
			if (column != previous) {
				previous = column;
				barCount++;
			} else if (mode == Mode.PEAK_MS) {
				if (point.maxMs <= points.get(indices[barCount - 1]).maxMs) continue;
			} else {
				double existing = points.get(indices[barCount - 1]).fps;
				if (Double.isFinite(existing) && (!Double.isFinite(point.fps) || point.fps >= existing)) continue;
			}
			int slot = barCount - 1;
			indices[slot] = i;
			barX[slot] = x(column);
			if (mode == Mode.PEAK_MS) {
				barTop[slot] = yForMs(point.maxMs);
				barColors[slot] = colorForMs(point.maxMs);
			} else {
				barTop[slot] = yForFps(point.fps);
				barColors[slot] = colorForFps(point.fps);
			}
		}

		float pitch = barCount > 1 ? (right - left) / barCount : 12 * dp;
		barHalfWidth = Math.max(1.25f * dp, Math.min(5.5f * dp, pitch * 0.36f));

		if (mode == Mode.PEAK_MS) {
			int validAvg = 0;
			for (int i = 0; i < barCount; i++) {
				PerformanceReport.Point point = points.get(indices[i]);
				if (!Double.isFinite(point.avgMs) || point.avgMs <= 0) continue;
				float px = barX[i];
				float py = yForMs(point.avgMs);
				if (validAvg == 0) avgPath.moveTo(px, py);
				else avgPath.lineTo(px, py);
				validAvg++;
			}
			hasAvgPath = validAvg >= 2;
		} else {
			int validFps = 0;
			float firstX = 0, lastX = 0;
			for (int i = 0; i < barCount; i++) {
				PerformanceReport.Point point = points.get(indices[i]);
				if (!Double.isFinite(point.fps)) continue;
				float px = barX[i];
				float py = yForFps(point.fps);
				if (validFps == 0) {
					firstX = px;
					fpsLinePath.moveTo(px, py);
					fpsAreaPath.moveTo(px, bottom);
					fpsAreaPath.lineTo(px, py);
				} else {
					fpsLinePath.lineTo(px, py);
					fpsAreaPath.lineTo(px, py);
				}
				lastX = px;
				validFps++;
			}
			if (validFps >= 2) {
				fpsAreaPath.lineTo(lastX, bottom);
				fpsAreaPath.close();
				fpsFill.setShader(new LinearGradient(0, top, 0, bottom,
					Color.argb(90, 129, 140, 248), Color.argb(8, 129, 140, 248), Shader.TileMode.CLAMP));
				hasFpsPath = true;
			}
		}
	}

	private void rebuildPeakLayout(float lineHeight) {
		double max = Math.max(25, thresholdMs * 1.6);
		for (PerformanceReport.Point point : points) max = Math.max(max, point.maxMs);
		double step = Math.pow(10, Math.floor(Math.log10(max)) - 1);
		double ceiling = Math.ceil(max / step) * step;
		String highest = duration(ceiling);
		String budget = duration(thresholdMs);
		left = Math.max(text.measureText(budget), text.measureText(highest)) + 10 * dp;
		if (right <= left || bottom <= top) return;
		scale = (bottom - top) / units(ceiling);
		referenceY = yForMs(thresholdMs);
		levels.add(new Tick(top, highest, false));
		float gap = lineHeight + 4 * dp;
		float lastY = referenceY;
		if (bottom - referenceY > gap) levels.add(new Tick(bottom, "0", false));
		for (double ms : LEVELS_MS) {
			if (ms <= thresholdMs * 1.1) continue;
			float y = yForMs(ms);
			if (y - top < gap) break;
			if (lastY - y >= gap) {
				levels.add(new Tick(y, duration(ms), false));
				lastY = y;
			}
		}
		if (referenceY - top >= gap) levels.add(new Tick(referenceY, budget, true));
	}

	private void rebuildFpsLayout(float lineHeight) {
		double maxFps = 60;
		for (PerformanceReport.Point point : points) {
			if (Double.isFinite(point.fps)) maxFps = Math.max(maxFps, point.fps);
		}
		if (maxFps <= 65) fpsCeiling = 60;
		else if (maxFps <= 95) fpsCeiling = 90;
		else if (maxFps <= 125) fpsCeiling = 120;
		else if (maxFps <= 150) fpsCeiling = 144;
		else fpsCeiling = Math.ceil(maxFps / 30.0) * 30.0;

		String highest = String.format(Locale.ROOT, "%.0f", fpsCeiling);
		left = Math.max(text.measureText(highest), text.measureText("120")) + 10 * dp;
		if (right <= left || bottom <= top) return;
		double targetFps = Math.min(fpsCeiling, Math.round(1000.0 / thresholdMs));
		referenceY = yForFps(targetFps);
		float gap = lineHeight + 4 * dp;
		levels.add(new Tick(bottom, "0", false));
		levels.add(new Tick(top, highest, false));
		if (Math.abs(referenceY - top) >= gap && bottom - referenceY >= gap) {
			levels.add(new Tick(referenceY, String.format(Locale.ROOT, "%.0f", targetFps), true));
		}
		double mid = targetFps >= 55 ? 30 : Math.round(fpsCeiling / 2.0);
		float midY = yForFps(mid);
		if (Math.abs(midY - referenceY) >= gap && Math.abs(midY - top) >= gap && bottom - midY >= gap) {
			levels.add(new Tick(midY, String.format(Locale.ROOT, "%.0f", mid), false));
		}
	}

	private String time(double seconds) {
		if (spanNs < 10_000_000_000L) return String.format(Locale.ROOT, "%.2f s", seconds);
		long rounded = Math.round(seconds);
		if (startNs + spanNs - originNs < 60_000_000_000L) return rounded + " s";
		return String.format(Locale.ROOT, "%d:%02d", rounded / 60, rounded % 60);
	}

	private void timeTicks() {
		double start = (startNs - originNs) / 1e9, span = spanNs / 1e9;
		String end = time(start + span);
		float width = text.measureText(end);
		float endX = getWidth() - width;
		if (spanNs == 0) {
			times.add(new Tick(Math.min(x(0) - width / 2, endX), end, false));
			return;
		}
		double minimum = span * (width + 20 * dp) / (right - left);
		double step = Math.max(minimum, span);
		for (double seconds : TIME_STEPS) {
			if (seconds >= minimum) {
				step = seconds;
				break;
			}
		}
		float next = 0;
		double firstTick = (Math.floor(start / step) + 1) * step;
		for (int i = 0; ; i++) {
			double t = i == 0 ? start : firstTick + (i - 1) * step;
			if (t >= start + span) break;
			String label = time(t);
			float w = text.measureText(label);
			float x = Math.max(0, left + (right - left) * (float) ((t - start) / span) - w / 2);
			if (x >= next && x + w + 8 * dp <= endX) {
				times.add(new Tick(x, label, false));
				next = x + w + 8 * dp;
			}
		}
		times.add(new Tick(endX, end, false));
	}

	@Override protected void onDraw(Canvas canvas) {
		if (barCount == 0) return;

		if (mode == Mode.PEAK_MS) {
			canvas.drawRect(left, referenceY, right, bottom, budgetBand);
		}

		// Horizontal grid & Y labels
		text.setTextAlign(Paint.Align.RIGHT);
		accentText.setTextAlign(Paint.Align.RIGHT);
		float offset = -(text.descent() + text.ascent()) / 2;
		for (int i = 0; i < levels.size(); i++) {
			Tick tick = levels.get(i);
			if (!tick.accent) {
				canvas.drawLine(left, tick.position, right, tick.position, grid);
				canvas.drawText(tick.label, left - 8 * dp, tick.position + offset, text);
			} else {
				canvas.drawText(tick.label, left - 8 * dp, tick.position + offset, accentText);
			}
		}

		// X time labels
		text.setTextAlign(Paint.Align.LEFT);
		for (int i = 0; i < times.size(); i++) {
			Tick tick = times.get(i);
			canvas.drawText(tick.label, tick.position, getHeight() - text.descent(), text);
		}

		// Selected vertical spotlight behind data
		float selX = -1, selY = -1;
		int selColor = COLOR_FPS_LINE;
		if (selected >= 0 && selected < points.size()) {
			PerformanceReport.Point point = points.get(selected);
			selX = x(column(point));
			if (mode == Mode.PEAK_MS) {
				selY = yForMs(point.maxMs);
				selColor = colorForMs(point.maxMs);
			} else {
				selY = yForFps(point.fps);
				selColor = colorForFps(point.fps);
			}
			float spotHalf = Math.max(6 * dp, barHalfWidth + 3 * dp);
			canvas.drawRect(Math.max(left, selX - spotHalf), top, Math.min(right, selX + spotHalf), bottom, spotlight);
		}

		// Data layer
		if (mode == Mode.PEAK_MS) {
			float corner = Math.min(barHalfWidth, 2.5f * dp);
			for (int i = 0; i < barCount; i++) {
				float cx = barX[i];
				float ty = barTop[i];
				barPaint.setColor(barColors[i]);
				barRect.set(cx - barHalfWidth, ty, cx + barHalfWidth, bottom);
				if (bottom - ty > corner * 2) {
					canvas.drawRoundRect(barRect, corner, corner, barPaint);
				} else {
					canvas.drawRect(barRect, barPaint);
				}
			}
			if (hasAvgPath) {
				canvas.drawPath(avgPath, avgLine);
			}
		} else {
			if (hasFpsPath) {
				canvas.drawPath(fpsAreaPath, fpsFill);
				canvas.drawPath(fpsLinePath, fpsLine);
			} else {
				for (int i = 0; i < barCount; i++) {
					PerformanceReport.Point p = points.get(indices[i]);
					if (!Double.isFinite(p.fps)) continue;
					barPaint.setColor(barColors[i]);
					canvas.drawCircle(barX[i], barTop[i], 4 * dp, barPaint);
				}
			}
		}

		// Reference budget/FPS line
		canvas.drawLine(left, referenceY, right, referenceY, reference);

		// Selected marker & halo
		if (selX >= 0) {
			marker.setColor(Color.argb(190, 241, 244, 250));
			canvas.drawLine(selX, top, selX, bottom, marker);
			marker.setColor(Color.argb(64, Color.red(selColor), Color.green(selColor), Color.blue(selColor)));
			canvas.drawCircle(selX, selY, 10 * dp, marker);
			marker.setColor(COLOR_CARD_BG);
			canvas.drawCircle(selX, selY, 6.2f * dp, marker);
			marker.setColor(selColor);
			canvas.drawCircle(selX, selY, 4.2f * dp, marker);
			marker.setColor(foreground);
			canvas.drawCircle(selX, selY, 1.6f * dp, marker);
		}
	}

	private boolean choose(int index) {
		if (index < 0 || index >= points.size() || index == selected) return false;
		select(index);
		if (onSelected != null) onSelected.accept(index);
		return true;
	}

	private void pick(float x) {
		int lo = 0, hi = barCount - 1;
		while (lo < hi) {
			int mid = (lo + hi) >>> 1;
			if (x > (barX[mid] + barX[mid + 1]) / 2) lo = mid + 1;
			else hi = mid;
		}
		choose(indices[lo]);
	}

	private void stopTracking() {
		if (scrubbing && getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
		scrubbing = tracking = false;
	}

	@Override public boolean onTouchEvent(MotionEvent event) {
		if (barCount == 0) return false;
		int action = event.getActionMasked();
		if (action == MotionEvent.ACTION_DOWN) {
			// Don't select on DOWN: a vertical gesture belongs to the surrounding scroll view.
			downX = event.getX();
			downY = event.getY();
			tracking = true;
			scrubbing = false;
			return true;
		}
		if (!tracking) return true;
		if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
			stopTracking();
			return true;
		}
		float dx = Math.abs(event.getX() - downX), dy = Math.abs(event.getY() - downY);
		if (!scrubbing && dy > slop && dy >= dx) {
			stopTracking();
		} else if (action == MotionEvent.ACTION_UP) {
			if (scrubbing || dx > slop) pick(event.getX());
			else performClick();
			stopTracking();
		} else if (action == MotionEvent.ACTION_MOVE && (scrubbing || dx > slop)) {
			if (!scrubbing && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
			scrubbing = true;
			pick(event.getX());
		}
		return true;
	}

	@Override public boolean performClick() {
		if (tracking) pick(downX);
		return super.performClick() || tracking;
	}

	@Override public boolean onKeyDown(int keyCode, KeyEvent event) {
		return switch (keyCode) {
			case KeyEvent.KEYCODE_DPAD_LEFT -> choose(selected - 1);
			case KeyEvent.KEYCODE_DPAD_RIGHT -> choose(selected + 1);
			case KeyEvent.KEYCODE_MOVE_HOME -> choose(0);
			case KeyEvent.KEYCODE_MOVE_END -> choose(points.size() - 1);
			default -> super.onKeyDown(keyCode, event);
		};
	}

	@Override public CharSequence getAccessibilityClassName() {
		return SeekBar.class.getName();
	}

	@Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
		super.onInitializeAccessibilityNodeInfo(info);
		if (selected < 0 || points.isEmpty()) return;
		PerformanceReport.Point point = points.get(selected);
		info.setContentDescription(getResources().getString(R.string.performance_timeline_position,
			selected + 1, points.size(), (point.elapsedNs - originNs) / 1e9, point.maxMs));
		if (points.size() == 1) return;
		info.setScrollable(true);
		info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(
			AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 1, points.size(), selected + 1));
		info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS);
		if (selected > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
		if (selected + 1 < points.size()) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
	}

	@Override public boolean performAccessibilityAction(int action, Bundle arguments) {
		if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) return choose(selected + 1);
		if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) return choose(selected - 1);
		if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId() && arguments != null) {
			return choose(Math.round(arguments.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)) - 1);
		}
		return super.performAccessibilityAction(action, arguments);
	}
}
