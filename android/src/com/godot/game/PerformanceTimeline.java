package com.godot.game;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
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

/** Elapsed-time overview. Touch picks visible peaks; discrete steps visit every batch. */
final class PerformanceTimeline extends View {
	private static final double BUDGET_MS = 16.67;
	private static final double[] LEVELS_MS = {33.33, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 30000, 60000};
	private static final double[] TIME_STEPS = {0.01, 0.02, 0.05, 0.1, 0.2, 0.5, 1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600};
	private record Tick(float position, String label) {}

	private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint reference = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint peak = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final Paint marker = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final ArrayList<Tick> levels = new ArrayList<>();
	private final ArrayList<Tick> times = new ArrayList<>();
	private final float dp;
	private final int slop, surface, foreground;

	private List<PerformanceReport.Point> points = Collections.emptyList();
	private long originNs, startNs, spanNs;
	private int selected = -1;
	private IntConsumer onSelected;
	private float left, right, top, bottom, budgetY;
	private double scale;
	private int columns, barCount;
	private int[] indices = new int[0];
	private float[] bars = new float[0];
	private float downX, downY;
	private boolean tracking, scrubbing;

	PerformanceTimeline(Context context) {
		super(context);
		dp = getResources().getDisplayMetrics().density;
		slop = ViewConfiguration.get(context).getScaledTouchSlop();
		surface = context.getColor(R.color.sts2_crash_surface);
		foreground = context.getColor(R.color.sts2_crash_on_surface);
		text.setColor(context.getColor(R.color.sts2_crash_on_surface_variant));
		text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11, getResources().getDisplayMetrics()));
		grid.setColor(context.getColor(R.color.sts2_crash_outline));
		grid.setAlpha(75);
		grid.setStrokeWidth(dp);
		reference.setColor(context.getColor(R.color.sts2_crash_tertiary));
		reference.setStrokeWidth(1.5f * dp);
		reference.setPathEffect(new DashPathEffect(new float[]{5 * dp, 3 * dp}, 0));
		peak.setColor(context.getColor(R.color.sts2_crash_primary));
		peak.setStrokeCap(Paint.Cap.ROUND);
		marker.setStrokeWidth(1.5f * dp);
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
	private static double units(double ms) {
		return ms <= BUDGET_MS ? ms / BUDGET_MS : 1 + Math.log(ms / BUDGET_MS);
	}

	private float y(double ms) {
		return bottom - (float) (units(ms) * scale);
	}

	private int column(PerformanceReport.Point point) {
		return spanNs == 0 ? 0 : (int) Math.round((point.elapsedNs - startNs) * (double) columns / spanNs);
	}

	private float x(int column) {
		return spanNs == 0 ? (left + right) / 2 : left + (right - left) * column / columns;
	}

	private static String duration(double ms) {
		if (ms < 1000) return String.format(Locale.ROOT, ms == Math.rint(ms) ? "%.0f ms" : "%.2f ms", ms);
		return String.format(Locale.ROOT, ms % 1000 == 0 ? "%.0f s" : "%.1f s", ms / 1000);
	}

	private void rebuild() {
		barCount = 0;
		if (points.isEmpty() || getWidth() == 0) return;
		startNs = points.get(0).elapsedNs;
		spanNs = points.get(points.size() - 1).elapsedNs - startNs;
		double max = 25;
		for (PerformanceReport.Point point : points) max = Math.max(max, point.maxMs);
		double step = Math.pow(10, Math.floor(Math.log10(max)) - 1);
		double ceiling = Math.ceil(max / step) * step;
		String highest = duration(ceiling);
		String budget = duration(BUDGET_MS);
		float lineHeight = text.descent() - text.ascent();
		left = Math.max(text.measureText(budget), text.measureText(highest)) + 10 * dp;
		right = getWidth() - 8 * dp;
		top = Math.max(8 * dp, lineHeight / 2);
		bottom = getHeight() - lineHeight - 12 * dp;
		if (right <= left || bottom <= top) return;
		scale = (bottom - top) / units(ceiling);
		budgetY = y(BUDGET_MS);
		levels.clear();
		levels.add(new Tick(top, highest));
		float gap = lineHeight + 3 * dp;
		float lastY = budgetY;
		if (bottom - budgetY > gap) levels.add(new Tick(bottom, "0"));
		for (double ms : LEVELS_MS) {
			float y = y(ms);
			if (y - top < gap) break;
			if (lastY - y >= gap) {
				levels.add(new Tick(y, duration(ms)));
				lastY = y;
			}
		}
		if (budgetY - top >= gap) levels.add(new Tick(budgetY, budget));
		timeTicks();

		// Compact adjacent peaks into screen columns once, not on every scrub redraw.
		columns = Math.max(1, Math.round((right - left) / (3 * dp)));
		int capacity = Math.min(points.size(), columns + 1);
		if (indices.length < capacity) {
			indices = new int[capacity];
			bars = new float[capacity * 4];
		}
		int previous = -1;
		for (int i = 0; i < points.size(); i++) {
			PerformanceReport.Point point = points.get(i);
			int column = column(point);
			if (column != previous) {
				previous = column;
				barCount++;
			} else if (point.maxMs <= points.get(indices[barCount - 1]).maxMs) continue;
			indices[barCount - 1] = i;
			int at = (barCount - 1) * 4;
			bars[at] = bars[at + 2] = x(column);
			bars[at + 1] = bottom;
			bars[at + 3] = y(point.maxMs);
		}
		peak.setStrokeWidth(Math.max(2 * dp, Math.min(10 * dp, (right - left) / (2 * barCount))));
	}

	private String time(double seconds) {
		if (spanNs < 10_000_000_000L) return String.format(Locale.ROOT, "%.2f s", seconds);
		long rounded = Math.round(seconds);
		if (startNs + spanNs - originNs < 60_000_000_000L) return rounded + " s";
		return String.format(Locale.ROOT, "%d:%02d", rounded / 60, rounded % 60);
	}

	private void timeTicks() {
		times.clear();
		double start = (startNs - originNs) / 1e9, span = spanNs / 1e9;
		String end = time(start + span);
		float width = text.measureText(end);
		float endX = getWidth() - width;
		if (spanNs == 0) {
			times.add(new Tick(Math.min(x(0) - width / 2, endX), end));
			return;
		}
		// Keep the endpoints and align interior labels to whole clock intervals.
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
				times.add(new Tick(x, label));
				next = x + w + 8 * dp;
			}
		}
		times.add(new Tick(endX, end));
	}

	@Override protected void onDraw(Canvas canvas) {
		if (barCount == 0) return;
		text.setTextAlign(Paint.Align.RIGHT);
		float offset = -(text.descent() + text.ascent()) / 2;
		for (int i = 0; i < levels.size(); i++) {
			Tick tick = levels.get(i);
			if (tick.position != budgetY) canvas.drawLine(left, tick.position, right, tick.position, grid);
			canvas.drawText(tick.label, left - 10 * dp, tick.position + offset, text);
		}
		text.setTextAlign(Paint.Align.LEFT);
		for (int i = 0; i < times.size(); i++) {
			Tick tick = times.get(i);
			canvas.drawText(tick.label, tick.position, getHeight() - text.descent(), text);
		}
		canvas.drawLines(bars, 0, barCount * 4, peak);
		canvas.drawLine(left, budgetY, right, budgetY, reference);
		if (selected >= 0) {
			PerformanceReport.Point point = points.get(selected);
			float x = x(column(point)), y = y(point.maxMs);
			marker.setColor(foreground);
			canvas.drawLine(x, top, x, bottom, marker);
			marker.setColor(surface);
			canvas.drawCircle(x, y, 7 * dp, marker);
			marker.setColor(foreground);
			canvas.drawCircle(x, y, 4.5f * dp, marker);
		}
	}

	private boolean choose(int index) {
		if (index < 0 || index >= points.size() || index == selected) return false;
		select(index);
		onSelected.accept(index);
		return true;
	}

	private void pick(float x) {
		int lo = 0, hi = barCount - 1;
		while (lo < hi) {
			int mid = (lo + hi) >>> 1;
			if (x > (bars[mid * 4] + bars[(mid + 1) * 4]) / 2) lo = mid + 1;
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
