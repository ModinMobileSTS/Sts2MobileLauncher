package com.godot.game;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.TooltipCompat;
import androidx.core.graphics.ColorUtils;
import androidx.core.view.ViewCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.function.BooleanSupplier;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** Recovery runs in the next healthy process. Never try to render on a blocked main thread. */
public final class AnrReportActivity extends AppCompatActivity {
	private static final String REPORT = "report";
	private static final String EXIT_TIME = "exit_time";
	private static final String STARTUP = "startup";
	private static final PathInterpolator EMPHASIZED = new PathInterpolator(0.2f, 0f, 0f, 1f);

	// Do not start a new game (including a restored Godot task) before offering the
	// previous launch's diagnostics. The readiness owner discards paused/stale callbacks.
	static void beforeStartup(AppCompatActivity owner, BooleanSupplier canInterrupt,
			ModInstallReadiness.Work prepare, Runnable ready) {
		class Startup implements ModInstallReadiness.Work {
			ExitReports.Anr report;

			@Override public void run() throws Exception {
				report = ExitReports.pendingAnr(owner);
				if (report == null) prepare.run();
			}

			void complete() {
				if (report == null) {
					ready.run();
				} else if (!canInterrupt.getAsBoolean() || !ExitReports.claimAnr(owner, report)) {
					ModInstallReadiness.open(owner, prepare, ready);
				} else {
					owner.startActivity(new Intent(owner, AnrReportActivity.class)
						.putExtra(REPORT, report.name()).putExtra(EXIT_TIME, report.time())
						.putExtra(STARTUP, report.startup()));
					owner.finish();
				}
			}
		}
		Startup startup = new Startup();
		ModInstallReadiness.open(owner, startup, startup::complete);
	}

	private final ActivityResultLauncher<String> save = registerForActivityResult(
		new ActivityResultContracts.CreateDocument(LogArchive.MIME), uri -> {
			if (uri != null) runAction(Action.EXPORT, uri);
		});
	private enum Action { VIEW, SHARE, EXPORT }
	private String name;
	private long time;
	private TextView missing;
	private boolean working;

	@Override protected void onCreate(Bundle state) {
		super.onCreate(state);
		name = getIntent().getStringExtra(REPORT);
		time = getIntent().getLongExtra(EXIT_TIME, 0);
		if (!ReportStore.EXIT.isReportName(name) || !name.endsWith("-anr.log")) {
			finish();
			return;
		}
		ExtraSettingsUi.applyPhonePortraitTabletFreeOrientation(this);
		SystemBarInsetsHelper.enableEdgeToEdge(this);
		FrameLayout root = new FrameLayout(this);
		SystemBarInsetsHelper.applySystemBarPadding(root, true, true, true, true);
		ScrollView scroll = new ScrollView(this);
		root.addView(scroll, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER));
		LinearLayout page = ExtraSettingsUi.responsiveRow(this);
		page.setGravity(Gravity.CENTER);
		page.setPadding(0, dp(28), 0, dp(28));
		LinearLayout heading = buildHeading();
		LinearLayout actions = buildActions();
		page.addView(heading, ExtraSettingsUi.responsiveItemParams(this, 0));
		LinearLayout.LayoutParams buttons = ExtraSettingsUi.responsiveItemParams(this, 1);
		if (!ExtraSettingsUi.isWideLayout(this)) buttons.topMargin = dp(36);
		page.addView(actions, buttons);
		ExtraSettingsUi.addResponsiveScrollContent(this, scroll, page);
		setContentView(root);
		getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
			@Override public void handleOnBackPressed() { backToLauncher(); }
		});
		if (state == null) {
			enter(heading, 0);
			enter(actions, 65);
		}
	}

	private LinearLayout buildHeading() {
		LinearLayout heading = ExtraSettingsUi.vertical(this);
		heading.setGravity(Gravity.CENTER_HORIZONTAL);
		int error = getColor(R.color.sts2_crash_error);
		ImageView icon = ExtraSettingsUi.icon(this, R.drawable.ic_error_outline_24, error, 60);
		icon.setScaleType(ImageView.ScaleType.CENTER);
		GradientDrawable shape = new GradientDrawable();
		shape.setColor(ColorUtils.blendARGB(getColor(R.color.sts2_crash_background), error, 0.14f));
		float round = dp(54), soft = dp(30);
		shape.setCornerRadii(new float[]{round, round, soft, soft, round, round, soft, soft});
		icon.setBackground(shape);
		heading.addView(icon, dp(108), dp(108));
		heading.addView(ExtraSettingsUi.spacer(this, 24));
		int title = getIntent().getBooleanExtra(STARTUP, false) ? R.string.anr_startup_title : R.string.anr_title;
		TextView headline = ExtraSettingsUi.text(this, title, 30, getColor(R.color.sts2_crash_on_surface), Typeface.BOLD);
		headline.setGravity(Gravity.CENTER);
		ViewCompat.setAccessibilityHeading(headline, true);
		heading.addView(headline);
		String date = DateUtils.formatDateTime(this, time, DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_ABBREV_MONTH);
		TextView timestamp = ExtraSettingsUi.text(this, date, 17, getColor(R.color.sts2_crash_on_surface_variant), Typeface.NORMAL);
		timestamp.setGravity(Gravity.CENTER);
		ExtraSettingsUi.addSmallSpacing(heading, timestamp);
		return heading;
	}

	private LinearLayout buildActions() {
		LinearLayout actions = ExtraSettingsUi.vertical(this);
		MaterialCardView report = ExtraSettingsUi.clickableCard(this);
		report.setStrokeWidth(0);
		report.setCardElevation(0);
		report.setCardBackgroundColor(getColor(R.color.sts2_crash_surface_container));
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setMinimumHeight(dp(80));
		row.setPadding(dp(20), dp(16), dp(16), dp(16));
		row.addView(ExtraSettingsUi.icon(this, R.drawable.ic_article_24, getColor(R.color.sts2_crash_primary), 28));
		LinearLayout labels = ExtraSettingsUi.vertical(this);
		labels.setPadding(dp(14), 0, dp(8), 0);
		labels.addView(ExtraSettingsUi.text(this, R.string.anr_view, 18, getColor(R.color.sts2_crash_on_surface), Typeface.BOLD));
		missing = ExtraSettingsUi.text(this, R.string.anr_missing_trace, 16, getColor(R.color.sts2_crash_on_surface_variant), Typeface.NORMAL);
		missing.setVisibility(ExitReports.missingTrace(this, name) ? View.VISIBLE : View.GONE);
		labels.addView(missing);
		row.addView(labels, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
		row.addView(ExtraSettingsUi.icon(this, R.drawable.ic_chevron_right_24, getColor(R.color.sts2_crash_on_surface_variant), 24));
		report.addView(row, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
		report.setOnClickListener(v -> runAction(Action.VIEW, null));
		actions.addView(report, MATCH_PARENT, WRAP_CONTENT);
		actions.addView(ExtraSettingsUi.spacer(this, 24));

		LinearLayout send = ExtraSettingsUi.horizontal(this);
		MaterialButton export = new MaterialButton(this);
		export.setText(R.string.anr_export);
		export.setTextSize(18);
		export.setSingleLine(false);
		export.setMinHeight(dp(60));
		export.setInsetTop(0);
		export.setInsetBottom(0);
		export.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
		MaterialSymbols.applyButtonIcon(export, R.drawable.ic_download_24, ColorStateList.valueOf(getColor(R.color.sts2_crash_on_primary)), 24);
		export.setOnClickListener(v -> {
			if (working) return;
			try {
				save.launch("sts2-anr-" + time + ".zip");
			} catch (ActivityNotFoundException | SecurityException failure) {
				message(R.string.error_operation_failed);
			}
		});
		send.addView(export, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
		MaterialButton share = ExtraSettingsUi.iconButton(this, R.drawable.ic_ms_share_24);
		share.setCornerRadius(dp(30));
		share.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.sts2_crash_primary_container)));
		share.setIconTint(ColorStateList.valueOf(getColor(R.color.sts2_crash_on_primary_container)));
		share.setContentDescription(getString(R.string.anr_share));
		TooltipCompat.setTooltipText(share, share.getContentDescription());
		share.setOnClickListener(v -> runAction(Action.SHARE, null));
		LinearLayout.LayoutParams circle = new LinearLayout.LayoutParams(dp(60), dp(60));
		circle.setMarginStart(dp(12));
		send.addView(share, circle);
		actions.addView(send, MATCH_PARENT, WRAP_CONTENT);
		MaterialButton back = ExtraSettingsUi.textButton(this, getString(R.string.anr_launcher), 0);
		back.setTextColor(getColor(R.color.sts2_crash_primary));
		back.setTextSize(17);
		back.setSingleLine(false);
		back.setMinHeight(dp(52));
		back.setOnClickListener(v -> backToLauncher());
		ExtraSettingsUi.addCardSpacing(actions, back);
		return actions;
	}

	private void enter(View view, int delay) {
		view.setAlpha(0f);
		view.setTranslationY(dp(18));
		view.animate().alpha(1f).translationY(0).setStartDelay(delay).setDuration(320).setInterpolator(EMPHASIZED).start();
	}

	private void backToLauncher() {
		// Not ACTION_MAIN: do not immediately repeat a failed desktop auto-launch.
		startActivity(new Intent(this, GameSettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
		finish();
	}

	private void runAction(Action action, Uri output) {
		if (working) return;
		working = true;
		boolean retry = missing.getVisibility() == View.VISIBLE;
		new Thread(() -> {
			try {
				if (retry) {
					ExitReports.latestForViewer(this);
					if (!ExitReports.missingTrace(this, name)) {
						runOnUiThread(() -> {
							if (!isFinishing() && !isDestroyed()) missing.setVisibility(View.GONE);
						});
					}
				}
				if (!ReportStore.EXIT.exists(getFilesDir(), name)) {
					runOnUiThread(() -> message(R.string.log_file_viewer_missing));
					return;
				}
				String path = ReportStore.EXIT.directoryName + "/" + name;
				File file = new File(getFilesDir(), path);
				Intent next;
				if (action == Action.VIEW) {
					next = LogFileViewerActivity.intent(this, file, path, getString(R.string.log_viewer_source_sentry), time, file.length());
				} else {
					var entries = Collections.singletonList(new LogArchive.Entry(file, LogArchive.INTERNAL + "/" + path));
					if (action == Action.SHARE) {
						next = LogArchive.share(this, entries, true);
					} else {
						LogArchive.export(this, output, entries, true);
						next = null;
					}
				}
				runOnUiThread(() -> {
					working = false;
					if (isFinishing() || isDestroyed()) return;
					try {
						if (next != null) startActivity(next);
						else message(R.string.log_viewer_export_done);
					} catch (ActivityNotFoundException | SecurityException failure) {
						message(R.string.error_operation_failed);
					}
				});
			} catch (IOException | SecurityException | IllegalArgumentException | IllegalStateException failure) {
				runOnUiThread(() -> message(R.string.error_operation_failed));
			}
		}, "Sts2AnrReport").start();
	}

	private void message(int text) {
		working = false;
		if (!isFinishing() && !isDestroyed()) Snackbar.make(findViewById(android.R.id.content), text, Snackbar.LENGTH_LONG).show();
	}

	private int dp(int size) { return ExtraSettingsUi.dp(this, size); }
}
