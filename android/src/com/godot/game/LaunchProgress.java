package com.godot.game;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ProgressBar;

import com.google.android.material.button.MaterialButton;

/** One launch attempt. Keep the real button in layout so a late home-card bind cannot replace the bar. */
final class LaunchProgress extends ProgressBar {
	private final FrameLayout root;
	private final MaterialButton button;
	private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final ValueAnimator fill = new ValueAnimator();
	private final int accent;
	private String label;
	private int target;
	private View ripple;
	private ValueAnimator expansion;

	static View wrap(MaterialButton button) {
		FrameLayout slot = new FrameLayout(button.getContext());
		button.setTag(LaunchProgress.class);
		slot.addView(button, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
		return slot;
	}

	LaunchProgress(FrameLayout root) {
		super(root.getContext(), null, android.R.attr.progressBarStyleHorizontal);
		this.root = root;
		button = root.findViewWithTag(LaunchProgress.class);
		accent = button == null ? ExtraSettingsUi.COLOR_PRIMARY : button.getBackgroundTintList().getDefaultColor();
		setIndeterminate(false);
		setProgressDrawable(null);
		setContentDescription(getContext().getString(R.string.status_busy_prepare_launch));
		paint.setTextAlign(Paint.Align.CENTER);
		paint.setTypeface(Typeface.DEFAULT_BOLD);
		fill.setDuration(150);
		fill.setInterpolator(new DecelerateInterpolator());
		fill.addUpdateListener(animation -> display((int) animation.getAnimatedValue()));
		display(0);
		if (button != null) {
			button.setVisibility(INVISIBLE);
			FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
			params.topMargin = button.getInsetTop();
			params.bottomMargin = button.getInsetBottom();
			((FrameLayout) button.getParent()).addView(this, params);
		} else {
			// A desktop auto-launch can start on a different saved tab.
			root.addView(this, new FrameLayout.LayoutParams(ExtraSettingsUi.dp(getContext(), 280),
				ExtraSettingsUi.dp(getContext(), 56), Gravity.CENTER));
		}
	}

	void advance(int percent) {
		if (percent <= target) return;
		target = percent;
		fill.cancel();
		fill.setIntValues(getProgress(), percent);
		fill.start();
	}

	private void display(int percent) {
		if (label != null && percent == getProgress()) return;
		setProgress(percent);
		label = getContext().getString(R.string.launch_prepare_progress, percent);
		invalidate();
	}

	@Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
		super.onSizeChanged(w, h, oldw, oldh);
		float size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16, getResources().getDisplayMetrics());
		paint.setTextSize(size);
		float widest = paint.measureText(getContext().getString(R.string.launch_prepare_progress, 100));
		paint.setTextSize(Math.min(size, Math.min(h * 0.55f, size * w * 0.88f / widest)));
	}

	@Override protected void onDraw(Canvas canvas) {
		int w = getWidth(), h = getHeight();
		float radius = h * 0.5f;
		float baseline = radius - (paint.ascent() + paint.descent()) * 0.5f;
		paint.setColor(ExtraSettingsUi.COLOR_ON_PRIMARY);
		canvas.drawRoundRect(0, 0, w, h, radius, radius, paint);
		paint.setColor(Color.WHITE);
		canvas.drawText(label, w * 0.5f, baseline, paint);
		// Clip both the fill and its contrasting text at exactly the same edge.
		float width = w * getProgress() / 100f;
		boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
		canvas.save();
		canvas.clipRect(rtl ? w - width : 0, 0, rtl ? w : width, h);
		paint.setColor(accent);
		canvas.drawRoundRect(0, 0, w, h, radius, radius, paint);
		paint.setColor(ExtraSettingsUi.COLOR_ON_PRIMARY);
		canvas.drawText(label, w * 0.5f, baseline, paint);
		canvas.restore();
	}

	void complete(Runnable enterGame) {
		fill.cancel();
		if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) {
			display(100);
			enterGame.run();
			return;
		}
		fill.addListener(new AnimatorListenerAdapter() {
			@Override public void onAnimationEnd(Animator animation) { expand(enterGame); }
		});
		advance(100);
	}

	private void expand(Runnable enterGame) {
		Rect bounds = new Rect();
		if (isAttachedToWindow() && getLocalVisibleRect(bounds)) {
			root.offsetDescendantRectToMyCoords(this, bounds);
		} else {
			bounds.set(0, 0, root.getWidth(), root.getHeight());
		}
		float x = bounds.exactCenterX(), y = bounds.exactCenterY();
		float end = (float) Math.hypot(Math.max(x, root.getWidth() - x), Math.max(y, root.getHeight() - y));
		expansion = ValueAnimator.ofFloat(0, 1);
		expansion.setDuration(380);
		expansion.setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f));
		ripple = new View(getContext()) {
			@Override protected void onDraw(Canvas canvas) {
				float t = expansion.getAnimatedFraction();
				float radius = end * t;
				paint.setColor(accent);
				paint.setAlpha((int) (180 * (1 - t)));
				canvas.drawCircle(x, y, radius, paint);
				paint.setColor(Color.BLACK);
				canvas.drawCircle(x, y, radius * (0.86f + 0.14f * t), paint);
			}
		};
		ripple.setClickable(true);
		root.addView(ripple, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
		expansion.addUpdateListener(animation -> ripple.invalidate());
		expansion.addListener(new AnimatorListenerAdapter() {
			@Override public void onAnimationEnd(Animator animation) { enterGame.run(); }
		});
		expansion.start();
	}

	void dismiss() {
		// Animator.cancel() also calls onAnimationEnd. Neither phase may launch on cancellation.
		fill.removeAllListeners();
		fill.cancel();
		if (expansion != null) {
			expansion.removeAllListeners();
			expansion.cancel();
			root.removeView(ripple);
		}
		((ViewGroup) getParent()).removeView(this);
		if (button != null) button.setVisibility(VISIBLE);
	}
}
