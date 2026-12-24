package com.godot.game;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

import java.util.Arrays;
import java.util.function.Consumer;

/** Decorative log tail behind the native splash, independent of the Godot render loop. */
final class StartupLogBackground extends View implements Consumer<String> {
	private static final int MAX_ROWS = 128;
	private static final int REFRESH_MS = 200;
	private static final int BOTTOM_ALPHA = 77;
	private final Handler main = new Handler(Looper.getMainLooper());
	private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final int inset;
	private final int lineHeight;
	private final float descent;
	private final float charWidth;
	private int maxChars;
	private int rows;

	// Keep the collector's immutable strings. Only the UI snapshot is used while drawing.
	private final String[] pending = new String[MAX_ROWS];
	private final String[] visible = new String[MAX_ROWS];
	private int next;
	private int visibleNext;
	private boolean attached;
	private boolean scheduled;
	private final Runnable refresh = () -> {
		synchronized (pending) {
			System.arraycopy(pending, 0, visible, 0, MAX_ROWS);
			visibleNext = next;
			scheduled = false;
		}
		invalidate();
	};

	StartupLogBackground(Context context) {
		super(context);
		setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
		float density = getResources().getDisplayMetrics().density;
		inset = Math.round(8 * density);
		lineHeight = Math.round(14 * density);
		paint.setTypeface(Typeface.MONOSPACE);
		paint.setTextSize(11 * density);
		descent = paint.descent();
		charWidth = paint.measureText("0");
	}

	@Override protected void onAttachedToWindow() {
		super.onAttachedToWindow();
		synchronized (pending) {
			attached = true;
		}
		Sts2LogcatCollector.subscribeLoadingScreen(this);
	}

	@Override protected void onDetachedFromWindow() {
		Sts2LogcatCollector.unsubscribeLoadingScreen(this);
		synchronized (pending) {
			attached = false;
			main.removeCallbacks(refresh);
			scheduled = false;
			Arrays.fill(pending, null);
		}
		Arrays.fill(visible, null);
		super.onDetachedFromWindow();
	}

	@Override public void accept(String line) {
		synchronized (pending) {
			if (!attached) return;
			pending[next] = line;
			next = (next + 1) % MAX_ROWS;
			if (!scheduled) {
				scheduled = true;
				main.postDelayed(refresh, REFRESH_MS);
			}
		}
	}

	@Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
		rows = Math.min(MAX_ROWS, (h - 2 * inset) / lineHeight);
		// Avoid shaping offscreen tails of long logcat messages. Canvas clips the last glyph.
		maxChars = Math.max(0, (int) Math.ceil((w - inset) / charWidth));
	}

	@Override protected void onDraw(Canvas canvas) {
		float baseline = getHeight() - inset - descent;
		int index = visibleNext;
		for (int age = 0; age < rows; age++, baseline -= lineHeight) {
			if (index == 0) index = MAX_ROWS;
			String line = visible[--index];
			if (line == null) break;
			int alpha = BOTTOM_ALPHA - BOTTOM_ALPHA * age / Math.max(1, rows - 1);
			if (alpha == 0) break;
			int end = Math.min(maxChars, line.length() - 1); // Collector includes a trailing LF.
			if (end > 0 && Character.isHighSurrogate(line.charAt(end - 1))) end--;
			paint.setColor(colorFor(line.charAt(0)));
			paint.setAlpha(alpha);
			canvas.drawText(line, 0, end, inset, baseline, paint);
		}
	}

	private static int colorFor(char level) {
		switch (level) {
			case 'E': case 'F': return 0xFFFF807B;
			case 'W': return 0xFFFFC66D;
			case 'D': case 'V': return 0xFF89B9E8;
			default: return 0xFFCBEBDE;
		}
	}
}
