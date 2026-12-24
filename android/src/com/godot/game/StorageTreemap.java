package com.godot.game;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.core.graphics.ColorUtils;

import com.godot.game.StorageUsage.Node;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/** Each outer tile opens one sibling. Inset tiles only preview the contents of that directory. */
final class StorageTreemap extends View {
	private static final int[] ACCENTS = {
		ExtraSettingsUi.COLOR_PRIMARY, 0xffa9cbfa, ExtraSettingsUi.COLOR_WARNING, 0xffcdb9f7,
		0xff89dad5, ExtraSettingsUi.COLOR_ERROR, 0xffd1dc97, 0xffefb4d6
	};

	static int color(int position) {
		return ACCENTS[position % ACCENTS.length];
	}

	private record Tile(RectF bounds, Node target, int fill, float radius, String name, String size) {}

	private final ArrayList<Tile> tiles = new ArrayList<>();
	private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final TextPaint title = new TextPaint(Paint.ANTI_ALIAS_FLAG);
	private final TextPaint detail = new TextPaint(Paint.ANTI_ALIAS_FLAG);
	private final float dp, slop;
	private List<Node> nodes = Collections.emptyList();
	private Consumer<Node> open;
	private Tile pressed;
	private float downX, downY, minArea;

	StorageTreemap(Context context) {
		super(context);
		dp = getResources().getDisplayMetrics().density;
		slop = ViewConfiguration.get(context).getScaledTouchSlop();
		title.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14, getResources().getDisplayMetrics()));
		title.setFakeBoldText(true);
		detail.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12, getResources().getDisplayMetrics()));
		setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); // The paired list exposes each action.
	}

	void bind(List<Node> nodes, Consumer<Node> open) {
		this.nodes = nodes;
		this.open = open;
		rebuild();
	}

	@Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
		rebuild();
	}

	private void rebuild() {
		pressed = null;
		tiles.clear();
		if (getWidth() > 0 && getHeight() > 0) {
			long total = 0;
			for (Node node : nodes) total += node.bytes;
			minArea = getWidth() * (float) getHeight() / 4096;
			if (total > 0) split(nodes, 0, total, 0, 0, getWidth(), getHeight(), 0);
		}
		invalidate();
	}

	// Bisect the long side near half the bytes. Each split preserves area, including the tiny tail.
	private void split(List<Node> items, int start, long bytes,
			float left, float top, float right, float bottom, int parentColor) {
		float w = right - left, h = bottom - top;
		if (w < 1 || h < 1) return;
		Node first = items.get(start);
		if (first.bytes == bytes) {
			addTile(first, start, new RectF(left, top, right, bottom), parentColor);
			return;
		}
		if (w * h < minArea) {
			// Keep sub-pixel groups in proportion, but don't open an arbitrary member on tap.
			RectF box = new RectF(left, top, right, bottom);
			float inset = .07f * Math.min(w, h);
			box.inset(inset, inset);
			int fill = parentColor == 0 ? ExtraSettingsUi.COLOR_OUTLINE : ExtraSettingsUi.COLOR_SURFACE_VARIANT;
			tiles.add(new Tile(box, null, fill, inset, null, null));
			return;
		}
		int mid = start + 1;
		long part = first.bytes;
		while (part < bytes / 2 && items.get(mid).bytes < bytes - part * 2) {
			part += items.get(mid++).bytes;
		}
		float fraction = (float) part / bytes;
		if (w >= h) {
			float x = left + w * fraction;
			split(items, start, part, left, top, x, bottom, parentColor);
			split(items, mid, bytes - part, x, top, right, bottom, parentColor);
		} else {
			float y = top + h * fraction;
			split(items, start, part, left, top, right, y, parentColor);
			split(items, mid, bytes - part, left, y, right, bottom, parentColor);
		}
	}

	private void addTile(Node node, int index, RectF box, int parentColor) {
		boolean outer = parentColor == 0;
		float shortest = Math.min(box.width(), box.height());
		float gap = Math.min(shortest * .07f, (outer ? 1.5f : 1) * dp);
		box.inset(gap, gap);
		float radius = Math.min(shortest * .15f, (outer ? 12 : 7) * dp);
		int fill = outer ? color(index) : ColorUtils.blendARGB(ExtraSettingsUi.COLOR_BACKGROUND, parentColor, .16f + index % 4 * .055f);
		TextPaint font = outer ? title : detail;
		float available = box.width() - 16 * dp;
		float header = 8 * dp + font.getFontSpacing();
		String name = null, size = null;
		if (available >= 2 * font.getTextSize() && box.height() >= header + 6 * dp) {
			name = TextUtils.ellipsize(node.file.getName(), font, available, TextUtils.TruncateAt.MIDDLE).toString();
			if (box.height() >= header + detail.getFontSpacing() + 6 * dp) {
				String value = Formatter.formatShortFileSize(getContext(), node.bytes);
				if (detail.measureText(value) <= available) {
					size = value;
					header += detail.getFontSpacing();
				}
			}
		}
		tiles.add(new Tile(box, outer ? node : null, fill, radius, name, size));
		if (outer && node.directory && box.width() >= 76 * dp && box.height() >= header + 42 * dp) {
			split(node.children, 0, node.bytes,
				box.left + 4 * dp, box.top + header + 3 * dp, box.right - 4 * dp, box.bottom - 4 * dp, fill);
		}
	}

	@Override protected void onDraw(Canvas canvas) {
		for (int i = 0; i < tiles.size(); i++) {
			Tile tile = tiles.get(i);
			RectF box = tile.bounds;
			paint.setColor(tile == pressed ? ColorUtils.blendARGB(tile.fill, ExtraSettingsUi.COLOR_BACKGROUND, .16f) : tile.fill);
			canvas.drawRoundRect(box, tile.radius, tile.radius, paint);
			if (tile.name == null) continue;
			boolean outer = tile.target != null;
			TextPaint font = outer ? title : detail;
			font.setColor(outer ? ExtraSettingsUi.COLOR_BACKGROUND : ExtraSettingsUi.COLOR_ON_SURFACE);
			float x = box.left + 8 * dp, y = box.top + 8 * dp;
			canvas.drawText(tile.name, x, y - font.ascent(), font);
			if (tile.size != null) {
				detail.setColor(outer ? ExtraSettingsUi.COLOR_SURFACE_VARIANT : ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT);
				canvas.drawText(tile.size, x, y + font.getFontSpacing() - detail.ascent(), detail);
			}
		}
	}

	@Override public boolean onTouchEvent(MotionEvent event) {
		float x = event.getX(), y = event.getY();
		int action = event.getActionMasked();
		if (action == MotionEvent.ACTION_DOWN) {
			pressed = null;
			for (Tile tile : tiles) {
				if (tile.target == null || !tile.bounds.contains(x, y)) continue;
				pressed = tile;
				downX = x;
				downY = y;
				invalidate();
				return true;
			}
			return false;
		}
		if (pressed == null) return false;
		if (action == MotionEvent.ACTION_CANCEL || event.getPointerCount() > 1 || !pressed.bounds.contains(x, y)
				|| Math.abs(x - downX) > slop || Math.abs(y - downY) > slop) {
			pressed = null;
			invalidate();
		} else if (action == MotionEvent.ACTION_UP) {
			performClick();
		}
		return true;
	}

	@Override public boolean performClick() {
		super.performClick();
		if (pressed == null) return false;
		Node target = pressed.target;
		pressed = null;
		invalidate();
		open.accept(target);
		return true;
	}
}
