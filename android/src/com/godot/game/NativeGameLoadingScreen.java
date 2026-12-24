package com.godot.game;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.Chronometer;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** A small Activity-owned loading surface shown while the Godot host starts. */
final class NativeGameLoadingScreen extends FrameLayout {
	private final TextView description;
	private final ProgressBar progressBar;
	private int currentProgress;

	NativeGameLoadingScreen(Context context, String runtime, String renderer) {
		super(context);
		setBackgroundColor(Color.BLACK);
		setClickable(true);
		setFocusable(true);
		setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
		setOnTouchListener((view, event) -> true);
		addView(new StartupLogBackground(context),
			ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);

		LinearLayout content = new LinearLayout(context);
		content.setOrientation(LinearLayout.VERTICAL);
		content.setGravity(Gravity.CENTER_HORIZONTAL);
		content.setMinimumWidth(dp(280));

		TextView title = new TextView(context);
		title.setText(R.string.native_loading_title);
		title.setTextColor(Color.WHITE);
		title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
		title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
		title.setGravity(Gravity.CENTER);
		content.addView(title, new LinearLayout.LayoutParams(
			ViewGroup.LayoutParams.MATCH_PARENT,
			ViewGroup.LayoutParams.WRAP_CONTENT
		));

		description = new TextView(context);
		description.setText(R.string.native_loading_starting);
		description.setTextColor(0xFFE0E0E0);
		description.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
		description.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
		description.setGravity(Gravity.CENTER);
		LinearLayout.LayoutParams descriptionParams = new LinearLayout.LayoutParams(
			ViewGroup.LayoutParams.MATCH_PARENT,
			ViewGroup.LayoutParams.WRAP_CONTENT
		);
		descriptionParams.topMargin = dp(8);
		content.addView(description, descriptionParams);

		progressBar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
		progressBar.setMax(100);
		progressBar.setIndeterminate(false);
		ColorStateList white = ColorStateList.valueOf(Color.WHITE);
		progressBar.setProgressTintList(white);
		progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.argb(80, 255, 255, 255)));
		LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(
			ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		progressParams.topMargin = dp(16);
		content.addView(progressBar, progressParams);

		LinearLayout details = new LinearLayout(context);
		details.setPadding(0, dp(14), 0, 0);
		details.setBaselineAligned(false);
		TextView runtimeValue = new TextView(context);
		runtimeValue.setText(runtime);
		addDetail(details, R.string.in_game_overlay_inspector_runtime, runtimeValue);
		TextView rendererValue = new TextView(context);
		rendererValue.setText(renderer);
		addDetail(details, R.string.section_renderer, rendererValue);
		Chronometer elapsed = new Chronometer(context);
		elapsed.setFontFeatureSettings("tnum");
		addDetail(details, R.string.native_loading_elapsed, elapsed);
		content.addView(details, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		elapsed.start();

		FrameLayout.LayoutParams contentParams = new FrameLayout.LayoutParams(
			ViewGroup.LayoutParams.WRAP_CONTENT,
			ViewGroup.LayoutParams.WRAP_CONTENT,
			Gravity.CENTER
		);
		int horizontalMargin = dp(16);
		contentParams.leftMargin = horizontalMargin;
		contentParams.rightMargin = horizontalMargin;
		addView(content, contentParams);
	}

	private void addDetail(LinearLayout row, int labelRes, TextView value) {
		LinearLayout column = new LinearLayout(getContext());
		column.setOrientation(LinearLayout.VERTICAL);
		column.setGravity(Gravity.CENTER_HORIZONTAL);
		TextView label = new TextView(getContext());
		label.setText(labelRes);
		label.setTextColor(0xFFAAAAAA);
		label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
		label.setGravity(Gravity.CENTER);
		column.addView(label);
		value.setTextColor(0xFFE0E0E0);
		value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
		value.setGravity(Gravity.CENTER);
		value.setPadding(0, dp(2), 0, 0);
		column.addView(value);
		row.addView(column, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
	}

	void update(int value, CharSequence status) {
		if (Looper.myLooper() != Looper.getMainLooper()) {
			post(() -> update(value, status));
			return;
		}
		int normalized = Math.max(0, Math.min(100, value));
		if (normalized < currentProgress) {
			normalized = currentProgress;
		}
		if (normalized != currentProgress) {
			currentProgress = normalized;
			progressBar.setProgress(normalized);
		}
		if (status != null && !TextUtils.equals(description.getText(), status)) {
			description.setText(status);
		}
	}

	void dismiss() {
		if (Looper.myLooper() != Looper.getMainLooper()) {
			post(this::dismiss);
			return;
		}
		ViewParent parent = getParent();
		if (parent instanceof ViewGroup) {
			((ViewGroup) parent).removeView(this);
		}
	}

	private int dp(float value) {
		return Math.round(value * getResources().getDisplayMetrics().density);
	}
}
