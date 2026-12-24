package com.godot.game;

import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.shape.ShapeAppearanceModel;
import com.google.android.material.tabs.TabLayout;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static com.godot.game.ExtraSettingsUi.addResponsiveScrollContent;
import static com.godot.game.ExtraSettingsUi.applyPhonePortraitTabletFreeOrientation;
import static com.godot.game.ExtraSettingsUi.dp;
import static com.godot.game.ExtraSettingsUi.horizontal;
import static com.godot.game.ExtraSettingsUi.vertical;

/** Read-only touch-first portrait viewer for one local PerformanceRecorder segment. */
public final class PerformanceAnalyzerActivity extends AppCompatActivity {
	private static final String PATH = "performance_path";
	private static final String FILTER_ALL = "all";
	private static final String FILTER_OVER_100 = "over100";
	private static final String FILTER_OVER_50 = "over50";

	private final ExecutorService worker = Executors.newSingleThreadExecutor();
	private File file;
	private PerformanceReport report;
	private PerformanceDetails ui;
	private LinearLayout filterHost;
	private LinearLayout body;
	private ScrollView scroll;
	private int tab, selected = -1;
	private boolean visibleOnly;
	private PerformanceTimeline.Mode chartMode = PerformanceTimeline.Mode.PEAK_MS;
	private String slowFilter = FILTER_ALL;
	private BottomSheetDialog sheet;

	static Intent createIntent(Context context, File file) {
		return new Intent(context, PerformanceAnalyzerActivity.class).putExtra(PATH, file.getAbsolutePath());
	}

	@Override protected void onCreate(Bundle saved) {
		super.onCreate(saved);
		applyPhonePortraitTabletFreeOrientation(this);
		SystemBarInsetsHelper.enableEdgeToEdge(this);
		if (saved != null) {
			tab = saved.getInt("tab");
			selected = saved.getInt("selected", -1);
			visibleOnly = saved.getBoolean("visible");
			slowFilter = saved.getString("slow_filter", FILTER_ALL);
			chartMode = saved.getInt("chart_mode") == 1 ? PerformanceTimeline.Mode.FPS : PerformanceTimeline.Mode.PEAK_MS;
		}
		LinearLayout root = vertical(this);
		root.setBackgroundColor(PerformanceDetails.BG_CANVAS);

		MaterialToolbar toolbar = new MaterialToolbar(this);
		toolbar.setBackgroundColor(PerformanceDetails.BG_BAR);
		toolbar.setTitle(R.string.perf_title);
		toolbar.setTitleTextColor(PerformanceDetails.TEXT_PRIMARY);
		toolbar.setSubtitleTextColor(PerformanceDetails.TEXT_SECONDARY);
		toolbar.setNavigationIcon(MaterialSymbols.drawable(this, "arrow_back", PerformanceDetails.TEXT_PRIMARY, 24));
		toolbar.setNavigationContentDescription(R.string.mod_install_back);
		toolbar.setNavigationOnClickListener(v -> finish());
		SystemBarInsetsHelper.applySystemBarPadding(toolbar, true, true, false, true);
		root.addView(toolbar);

		LinearLayout content = vertical(this);
		content.setBackgroundColor(PerformanceDetails.BG_CANVAS);
		SystemBarInsetsHelper.applySystemBarPadding(content, false, true, true, true);
		root.addView(content, MATCH_PARENT, MATCH_PARENT);
		setContentView(root);

		LinearLayout loading = vertical(this);
		loading.setGravity(Gravity.CENTER);
		ProgressBar spinner = new ProgressBar(this);
		spinner.setIndeterminateTintList(ColorStateList.valueOf(PerformanceDetails.ACCENT));
		loading.addView(spinner, WRAP_CONTENT, WRAP_CONTENT);
		TextView loadLabel = centered(R.string.perf_loading);
		LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		llp.topMargin = dp(this, 14);
		loading.addView(loadLabel, llp);
		content.addView(loading, MATCH_PARENT, MATCH_PARENT);

		String path = getIntent().getStringExtra(PATH);
		worker.execute(() -> {
			try {
				if (path == null) throw new IOException();
				File source = new File(path).getCanonicalFile();
				if (!source.isFile() || !FileBrowserSupport.isSameOrDescendant(source, getFilesDir())) throw new IOException();
				PerformanceReport data = PerformanceReport.read(source);
				PerformanceDetails details = new PerformanceDetails(this, data);
				runOnUiThread(() -> {
					if (worker.isShutdown()) return;
					file = source;
					report = data;
					ui = details;
					toolbar.setSubtitle(file.getName());
					toolbar.getMenu().add(R.string.file_browser_sheet_share)
						.setIcon(MaterialSymbols.drawable(this, "share", PerformanceDetails.TEXT_PRIMARY, 22))
						.setOnMenuItemClickListener(item -> share()).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
					content.removeView(loading);
					showReport(content);
				});
			} catch (IOException e) {
				runOnUiThread(() -> {
					if (worker.isShutdown()) return;
					loading.removeAllViews();
					ImageView errIcon = new ImageView(this);
					errIcon.setImageDrawable(MaterialSymbols.drawable(this, "error", PerformanceDetails.SEV_FREEZE, 40));
					loading.addView(errIcon, dp(this, 40), dp(this, 40));
					TextView msg = centered(R.string.perf_failed);
					LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
					mp.topMargin = dp(this, 12);
					loading.addView(msg, mp);
				});
			}
		});
	}

	private TextView centered(int res) {
		TextView message = new TextView(this);
		message.setText(res);
		message.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
		message.setTextColor(PerformanceDetails.TEXT_SECONDARY);
		message.setGravity(Gravity.CENTER);
		message.setLineSpacing(dp(this, 2), 1f);
		message.setPadding(dp(this, 24), 0, dp(this, 24), 0);
		return message;
	}

	private boolean share() {
		try {
			FileBrowserSupport.shareFiles(this, Collections.singletonList(file));
		} catch (IOException | android.content.ActivityNotFoundException e) {
			Toast.makeText(this, e.getLocalizedMessage(), Toast.LENGTH_LONG).show();
		}
		return true;
	}

	@Override protected void onSaveInstanceState(Bundle out) {
		super.onSaveInstanceState(out);
		out.putInt("tab", tab);
		out.putInt("selected", selected);
		out.putBoolean("visible", visibleOnly);
		out.putString("slow_filter", slowFilter);
		out.putInt("chart_mode", chartMode == PerformanceTimeline.Mode.FPS ? 1 : 0);
	}

	@Override protected void onDestroy() {
		worker.shutdownNow();
		if (sheet != null) sheet.dismiss();
		super.onDestroy();
	}

	private void showReport(LinearLayout content) {
		visibleOnly &= report.visible.frames > 0;

		TabLayout tabs = new TabLayout(this);
		tabs.setBackgroundColor(PerformanceDetails.BG_BAR);
		tabs.setTabMode(TabLayout.MODE_FIXED);
		tabs.setTabGravity(TabLayout.GRAVITY_FILL);
		tabs.setSelectedTabIndicatorColor(PerformanceDetails.ACCENT);
		tabs.setSelectedTabIndicatorHeight(dp(this, 2.5f));
		tabs.setTabIndicatorFullWidth(true);
		tabs.setTabTextColors(PerformanceDetails.TEXT_MUTED, PerformanceDetails.TEXT_PRIMARY);
		tabs.setTabRippleColor(ColorStateList.valueOf(Color.argb(40, 147, 165, 255)));
		for (int title : new int[]{R.string.perf_overview, R.string.perf_slow, R.string.perf_device}) {
			tabs.addTab(tabs.newTab().setText(title), tabs.getTabCount() == tab);
		}
		content.addView(tabs, MATCH_PARENT, WRAP_CONTENT);

		View hairline = new View(this);
		hairline.setBackgroundColor(PerformanceDetails.DIVIDER_LINE);
		content.addView(hairline, MATCH_PARENT, dp(this, 1));

		filterHost = vertical(this);
		filterHost.setBackgroundColor(PerformanceDetails.BG_BAR);
		content.addView(filterHost, MATCH_PARENT, WRAP_CONTENT);

		scroll = new ScrollView(this);
		scroll.setBackgroundColor(PerformanceDetails.BG_CANVAS);
		scroll.setClipToPadding(false);
		body = vertical(this);
		body.setPadding(0, dp(this, 14), 0, dp(this, 28));
		addResponsiveScrollContent(this, scroll, body);
		content.addView(scroll, MATCH_PARENT, MATCH_PARENT);

		tabs.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
			@Override public void onTabSelected(TabLayout.Tab t) { tab = t.getPosition(); render(); }
			@Override public void onTabUnselected(TabLayout.Tab t) {}
			@Override public void onTabReselected(TabLayout.Tab t) { scroll.smoothScrollTo(0, 0); }
		});
		render();
	}

	private void renderFilterStrip() {
		filterHost.removeAllViews();
		if (tab == 2 || report.all.frames == 0) {
			filterHost.setVisibility(View.GONE);
			return;
		}
		filterHost.setVisibility(View.VISIBLE);
		LinearLayout row = horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		int hPad = ExtraSettingsUi.pageHorizontalPadding(this);
		row.setPadding(hPad, dp(this, 4), hPad, dp(this, 4));

		if (report.visible.frames == 0) {
			ImageView icon = new ImageView(this);
			icon.setImageDrawable(MaterialSymbols.drawable(this, "visibility_off", PerformanceDetails.TEXT_MUTED, 16));
			LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(this, 16), dp(this, 16));
			ip.setMarginEnd(dp(this, 8));
			row.addView(icon, ip);
			TextView info = ui.labelText(getString(R.string.perf_no_visible), 12.5f, PerformanceDetails.TEXT_MUTED, false, false);
			row.setPadding(hPad, dp(this, 10), hPad, dp(this, 10));
			row.addView(info, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
		} else {
			MaterialSwitch filter = new MaterialSwitch(this);
			filter.setText(R.string.perf_visible_only);
			filter.setTextColor(PerformanceDetails.TEXT_PRIMARY);
			filter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
			filter.setMinHeight(dp(this, 48));
			filter.setChecked(visibleOnly);
			filter.setOnCheckedChangeListener((v, checked) -> {
				visibleOnly = checked;
				selected = -1;
				slowFilter = FILTER_ALL;
				render();
			});
			row.addView(filter, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

			TextView ratio = ui.pill(report.visible.frames + " / " + report.all.frames,
				visibleOnly ? PerformanceDetails.ACCENT : PerformanceDetails.TEXT_SECONDARY,
				visibleOnly ? PerformanceDetails.ACCENT_BG : PerformanceDetails.BG_TILE, true);
			LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
			rp.setMarginStart(dp(this, 10));
			row.addView(ratio, rp);
		}
		filterHost.addView(row, MATCH_PARENT, WRAP_CONTENT);

		View bottomLine = new View(this);
		bottomLine.setBackgroundColor(PerformanceDetails.DIVIDER_LINE);
		filterHost.addView(bottomLine, MATCH_PARENT, dp(this, 1));
	}

	private void render() {
		renderFilterStrip();
		scroll.scrollTo(0, 0);
		body.removeAllViews();

		if (!report.ended) {
			ui.banner(body, "info", getString(R.string.perf_incomplete),
				PerformanceDetails.SEV_STUTTER, PerformanceDetails.WARN_BG, PerformanceDetails.WARN_STROKE);
		}
		if (report.skipped + report.dropped + report.errors + report.droppedGc > 0) {
			ui.banner(body, "error", getString(R.string.perf_quality, report.skipped, report.dropped, report.errors, report.droppedGc),
				PerformanceDetails.SEV_HEAVY, PerformanceDetails.WARN_BG, PerformanceDetails.WARN_STROKE);
		}
		if (tab == 2) {
			ui.device(body);
			return;
		}
		if (report.all.frames == 0) {
			LinearLayout emptyCard = ui.card(body, "info", R.string.perf_overview, null);
			TextView msg = ui.labelText(getString(R.string.perf_empty), 14f, PerformanceDetails.TEXT_SECONDARY, false, false);
			LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			mp.topMargin = dp(this, 8);
			emptyCard.addView(msg, mp);
			return;
		}
		PerformanceReport.Summary summary = visibleOnly ? report.visible : report.all;
		if (tab == 0) overview(summary);
		else slowFrames(summary);
	}

	private String threshold() {
		return ui.number(report.thresholdMs());
	}

	// ---- Tab 0: Overview Dashboard ----

	private void overview(PerformanceReport.Summary s) {
		// 1. Hero KPI Bento Strip (Avg FPS + 1% Low | Slow Frames + Smooth Rate)
		LinearLayout kpiRow = horizontal(this);
		kpiRow.setBaselineAligned(false);
		LinearLayout.LayoutParams kpiRowParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		kpiRowParams.topMargin = body.getChildCount() == 0 ? 0 : dp(this, 12);

		int fpsColor = ui.fpsColor(s.fps);
		LinearLayout fpsCard = heroKpiBox(
			getString(R.string.perf_fps),
			ui.number(s.fps),
			fpsColor,
			Double.isFinite(s.low1Fps) ? getString(R.string.perf_low1_fps, ui.shortNumber(s.low1Fps)) : null,
			PerformanceDetails.TEXT_SECONDARY,
			PerformanceDetails.BG_TILE
		);
		kpiRow.addView(fpsCard, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1f));

		double smoothPct = s.frames > 0 ? (s.frames - s.slow) * 100.0 / s.frames : 100.0;
		int slowColor = s.slow == 0 ? PerformanceDetails.SEV_SMOOTH
			: (smoothPct >= 95 ? PerformanceDetails.SEV_MILD
			: (smoothPct >= 85 ? PerformanceDetails.SEV_STUTTER : PerformanceDetails.SEV_FREEZE));
		int slowBg = s.slow == 0 ? PerformanceDetails.SEV_SMOOTH_BG
			: (smoothPct >= 95 ? PerformanceDetails.SEV_MILD_BG
			: (smoothPct >= 85 ? PerformanceDetails.SEV_STUTTER_BG : PerformanceDetails.SEV_FREEZE_BG));
		LinearLayout slowCard = heroKpiBox(
			getString(R.string.perf_slow_count, threshold()),
			String.valueOf(s.slow),
			slowColor,
			getString(R.string.perf_smooth_rate, ui.shortNumber(smoothPct)),
			slowColor,
			slowBg
		);
		LinearLayout.LayoutParams scp = new LinearLayout.LayoutParams(0, MATCH_PARENT, 1f);
		scp.setMarginStart(dp(this, 10));
		kpiRow.addView(slowCard, scp);
		body.addView(kpiRow, kpiRowParams);

		// Compact session count & duration bar
		LinearLayout metaRow = horizontal(this);
		metaRow.setGravity(Gravity.CENTER_VERTICAL);
		LinearLayout.LayoutParams mrp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		mrp.topMargin = dp(this, 8);
		metaRow.setPadding(dp(this, 4), 0, dp(this, 4), 0);
		TextView countView = ui.labelText(getString(R.string.perf_count, s.frames, s.intervals), 12.5f, PerformanceDetails.TEXT_MUTED, false, true);
		metaRow.addView(countView, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
		if (s.spanNs() > 0) {
			metaRow.addView(ui.pill(getString(R.string.perf_duration, ui.span(s.spanNs())), PerformanceDetails.TEXT_SECONDARY, PerformanceDetails.BG_CARD, true));
		}
		body.addView(metaRow, mrp);

		// 2. Interactive Timeline Card (Peak ms / FPS toggle + Scrub Chart + Selected Batch Dock)
		timelineCard(s);

		// 3. Frame Time Distribution & Bottleneck Causes Card
		distributionCard(s);

		// 4. Frame Interval Percentiles Card
		percentilesCard(s);

		// 5. Average Frame Breakdown Card
		averagesCard(s);

		// 6. Managed Memory Card (when present)
		if (s.allocatedBytes >= 0 || s.gcCount > 0) {
			LinearLayout memCard = ui.card(body, "tune", R.string.perf_managed, null);
			List<View> tiles = new ArrayList<>();
			if (s.allocatedBytes >= 0) {
				String perFrame = s.frames > 0 ? getString(R.string.perf_per_frame, ui.bytes(s.allocatedBytes / s.frames)) : null;
				tiles.add(ui.metricTile(getString(R.string.perf_alloc), ui.bytes(s.allocatedBytes), perFrame, PerformanceDetails.TEXT_PRIMARY, PerformanceDetails.COMP_MEASURED));
			}
			if (s.gcCount > 0) {
				tiles.add(ui.metricTile(getString(R.string.perf_pauses), s.gcCount + " · " + ui.ms(s.gcMs), null, PerformanceDetails.SEV_STUTTER, PerformanceDetails.SEV_STUTTER));
			}
			ui.addTileGrid(memCard, tiles, tiles.size() == 1 ? 1 : 2, 12);
		}

		// 7. Compact Methodology Footnote
		ui.banner(body, "info", getString(R.string.perf_note), PerformanceDetails.TEXT_MUTED, PerformanceDetails.BG_CARD, PerformanceDetails.STROKE_SUBTLE);
	}

	private LinearLayout heroKpiBox(String caption, String value, int valueColor, String badgeText, int badgeColor, int badgeBg) {
		LinearLayout box = vertical(this);
		box.setBackground(ui.roundedBg(PerformanceDetails.BG_CARD, PerformanceDetails.STROKE_SUBTLE, 18));
		int p = dp(this, 15);
		box.setPadding(p, dp(this, 13), p, dp(this, 13));

		TextView cap = ui.labelText(caption, 12f, PerformanceDetails.TEXT_SECONDARY, false, false);
		cap.setMaxLines(1);
		cap.setEllipsize(TextUtils.TruncateAt.END);
		box.addView(cap);

		TextView val = ui.labelText(value, 28f, valueColor, true, true);
		val.setMaxLines(1);
		LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		vp.topMargin = dp(this, 4);
		box.addView(val, vp);

		if (badgeText != null) {
			TextView badge = ui.pill(badgeText, badgeColor, badgeBg, false);
			LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
			bp.topMargin = dp(this, 8);
			box.addView(badge, bp);
		}
		return box;
	}

	private void timelineCard(PerformanceReport.Summary s) {
		List<PerformanceReport.Point> points = s.points;
		if (points.isEmpty()) return;

		int worstIndex = 0;
		for (int i = 1; i < points.size(); i++) {
			if (points.get(i).maxMs > points.get(worstIndex).maxMs) worstIndex = i;
		}
		if (selected < 0 || selected >= points.size()) selected = worstIndex;

		// Mode segmented toggle in card header
		LinearLayout modeToggle = horizontal(this);
		modeToggle.setBackground(ui.roundedBg(PerformanceDetails.BG_TILE, 0, 999));
		modeToggle.setPadding(dp(this, 3), dp(this, 3), dp(this, 3), dp(this, 3));
		TextView peakTab = modeChip(R.string.perf_mode_peak);
		TextView fpsTab = modeChip(R.string.perf_mode_fps);
		modeToggle.addView(peakTab);
		modeToggle.addView(fpsTab);

		LinearLayout card = ui.card(body, "speed", R.string.perf_peak, modeToggle);
		TextView chartTitle = findCardTitle(card);

		PerformanceTimeline chart = new PerformanceTimeline(this);
		chart.setThresholdMs(report.thresholdMs());
		chart.setMode(chartMode);
		LinearLayout.LayoutParams chp = new LinearLayout.LayoutParams(MATCH_PARENT, dp(this, 206));
		chp.topMargin = dp(this, 10);
		card.addView(chart, chp);

		Runnable syncModeVisual = () -> {
			boolean isPeak = chart.getMode() == PerformanceTimeline.Mode.PEAK_MS;
			styleModeChip(peakTab, isPeak);
			styleModeChip(fpsTab, !isPeak);
			if (chartTitle != null) chartTitle.setText(isPeak ? R.string.perf_peak : R.string.perf_batch_fps_title);
		};
		syncModeVisual.run();
		peakTab.setOnClickListener(v -> {
			chartMode = PerformanceTimeline.Mode.PEAK_MS;
			chart.setMode(chartMode);
			syncModeVisual.run();
		});
		fpsTab.setOnClickListener(v -> {
			chartMode = PerformanceTimeline.Mode.FPS;
			chart.setMode(chartMode);
			syncModeVisual.run();
		});

		// Selected batch inspector dock
		LinearLayout dock = vertical(this);
		dock.setBackground(ui.roundedBg(PerformanceDetails.BG_TILE, PerformanceDetails.STROKE_SUBTLE, 16));
		dock.setPadding(dp(this, 12), dp(this, 10), dp(this, 12), dp(this, 12));
		LinearLayout.LayoutParams dockLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		dockLp.topMargin = dp(this, 10);

		LinearLayout navRow = horizontal(this);
		navRow.setGravity(Gravity.CENTER_VERTICAL);
		MaterialButton prev = stepButton(R.string.perf_previous, true);
		MaterialButton next = stepButton(R.string.perf_next, false);

		LinearLayout centerReadout = vertical(this);
		centerReadout.setGravity(Gravity.CENTER_HORIZONTAL);
		LinearLayout line1 = horizontal(this);
		line1.setGravity(Gravity.CENTER);
		View sevDot = new View(this);
		LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(this, 8), dp(this, 8));
		dotLp.setMarginEnd(dp(this, 6));
		line1.addView(sevDot, dotLp);
		TextView primaryReadout = ui.labelText("", 15.5f, PerformanceDetails.TEXT_PRIMARY, true, true);
		line1.addView(primaryReadout);
		centerReadout.addView(line1);

		TextView secondaryReadout = ui.labelText("", 12f, PerformanceDetails.TEXT_SECONDARY, false, true);
		secondaryReadout.setGravity(Gravity.CENTER);
		LinearLayout.LayoutParams srp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		srp.topMargin = dp(this, 2);
		centerReadout.addView(secondaryReadout, srp);

		navRow.addView(prev);
		navRow.addView(centerReadout, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
		navRow.addView(next);
		dock.addView(navRow);

		// Context tags + Quick jump to worst
		LinearLayout contextRow = horizontal(this);
		contextRow.setGravity(Gravity.CENTER);
		LinearLayout.LayoutParams crp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		crp.topMargin = dp(this, 8);
		dock.addView(contextRow, crp);

		// Frame details CTA button
		MaterialButton inspect = new MaterialButton(this);
		inspect.setMinHeight(dp(this, 48));
		inspect.setText(R.string.perf_inspect);
		inspect.setAllCaps(false);
		inspect.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
		inspect.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
		inspect.setTextColor(Color.rgb(16, 22, 46));
		inspect.setBackgroundTintList(ColorStateList.valueOf(PerformanceDetails.ACCENT));
		inspect.setShapeAppearanceModel(ShapeAppearanceModel.builder().setAllCornerSizes(dp(this, 14)).build());
		MaterialSymbols.applyButtonIcon(inspect, "open_in_new", ColorStateList.valueOf(Color.rgb(16, 22, 46)), 18);
		inspect.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
		inspect.setIconPadding(dp(this, 8));
		inspect.setInsetTop(0);
		inspect.setInsetBottom(0);
		inspect.setOnClickListener(v -> inspect(points.get(selected).peak));
		LinearLayout.LayoutParams inspectLp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		inspectLp.topMargin = dp(this, 10);
		dock.addView(inspect, inspectLp);
		card.addView(dock, dockLp);

		TextView hint = ui.labelText(getString(R.string.perf_scrub), 11.5f, PerformanceDetails.TEXT_MUTED, false, false);
		hint.setGravity(Gravity.CENTER);
		LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		hp.topMargin = dp(this, 8);
		card.addView(hint, hp);

		final int peakIdx = worstIndex;
		java.util.function.IntConsumer[] updateRef = new java.util.function.IntConsumer[1];
		updateRef[0] = index -> {
			selected = index;
			PerformanceReport.Point point = points.get(index);
			int sevColor = ui.severityColor(point.maxMs);
			sevDot.setBackground(ui.roundedBg(sevColor, 0, 99));
			primaryReadout.setText(ui.time(point.elapsedNs) + "  ·  " + ui.ms(point.maxMs));
			primaryReadout.setTextColor(sevColor);

			StringBuilder sub = new StringBuilder();
			sub.append(ui.number(point.fps)).append(" FPS");
			if (point.slowCount > 0) {
				sub.append("  ·  ").append(getString(R.string.perf_batch_slow, point.slowCount));
			}
			secondaryReadout.setText(sub.toString());

			contextRow.removeAllViews();
			PerformanceReport.Peak pk = point.peak;
			if (pk != null) {
				contextRow.addView(ui.pill(ui.labelFor(pk.visibility), PerformanceDetails.TEXT_SECONDARY, PerformanceDetails.BG_CARD, false));
				String cause = !pk.topPhase.isEmpty() && "measured".equals(pk.dominant) ? pk.topPhase : ui.labelFor(pk.dominant);
				if (!cause.isEmpty() && !"unknown".equals(pk.dominant)) {
					TextView causePill = ui.pill(cause, ui.colorForDominant(pk.dominant), PerformanceDetails.BG_CARD, !pk.topPhase.isEmpty());
					causePill.setMaxWidth(dp(this, 150));
					causePill.setEllipsize(TextUtils.TruncateAt.MIDDLE);
					LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
					cp.setMarginStart(dp(this, 6));
					contextRow.addView(causePill, cp);
				}
			}
			if (index != peakIdx && points.size() > 1) {
				TextView jump = ui.pill(getString(R.string.perf_jump_peak), PerformanceDetails.SEV_FREEZE, PerformanceDetails.SEV_FREEZE_BG, false);
				LinearLayout.LayoutParams jp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
				jp.setMarginStart(dp(this, 6));
				jump.setOnClickListener(v -> {
					updateRef[0].accept(peakIdx);
					chart.select(peakIdx);
				});
				contextRow.addView(jump, jp);
			}
			prev.setEnabled(index > 0);
			prev.setAlpha(index > 0 ? 1f : 0.35f);
			next.setEnabled(index < points.size() - 1);
			next.setAlpha(index < points.size() - 1 ? 1f : 0.35f);
		};
		chart.bind(points, report.originNs, selected, updateRef[0]);
		updateRef[0].accept(selected);
		prev.setOnClickListener(v -> { if (selected > 0) { updateRef[0].accept(selected - 1); chart.select(selected); } });
		next.setOnClickListener(v -> { if (selected + 1 < points.size()) { updateRef[0].accept(selected + 1); chart.select(selected); } });
	}

	private static TextView findCardTitle(LinearLayout cardInner) {
		if (cardInner.getChildCount() > 0 && cardInner.getChildAt(0) instanceof LinearLayout header) {
			for (int i = 0; i < header.getChildCount(); i++) {
				if (header.getChildAt(i) instanceof TextView tv) return tv;
			}
		}
		return null;
	}

	private TextView modeChip(int textRes) {
		TextView tv = ui.labelText(getString(textRes), 11.5f, PerformanceDetails.TEXT_SECONDARY, true, false);
		tv.setPadding(dp(this, 10), dp(this, 5), dp(this, 10), dp(this, 5));
		tv.setMinHeight(dp(this, 28));
		tv.setGravity(Gravity.CENTER);
		return tv;
	}

	private void styleModeChip(TextView tv, boolean active) {
		tv.setTextColor(active ? PerformanceDetails.TEXT_PRIMARY : PerformanceDetails.TEXT_MUTED);
		tv.setBackground(active ? ui.roundedBg(PerformanceDetails.ACCENT_BG, 0, 999) : null);
	}

	private MaterialButton stepButton(int contentDescRes, boolean previous) {
		MaterialButton button = new MaterialButton(this);
		MaterialSymbols.applyButtonIcon(button, "chevron_right", ColorStateList.valueOf(PerformanceDetails.TEXT_PRIMARY), 22);
		button.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
		button.setIconPadding(0);
		button.setText("");
		button.setMinWidth(0);
		button.setMinHeight(0);
		button.setInsetTop(0);
		button.setInsetBottom(0);
		button.setPadding(0, 0, 0, 0);
		button.setBackgroundTintList(ColorStateList.valueOf(PerformanceDetails.BG_CARD));
		button.setStrokeColor(ColorStateList.valueOf(PerformanceDetails.STROKE_SUBTLE));
		button.setStrokeWidth(dp(this, 1));
		button.setShapeAppearanceModel(ShapeAppearanceModel.builder().setAllCornerSizes(dp(this, 24)).build());
		button.setLayoutParams(new LinearLayout.LayoutParams(dp(this, 48), dp(this, 48)));
		button.setContentDescription(getString(contentDescRes));
		if (previous) button.setRotation(180f);
		return button;
	}

	private void distributionCard(PerformanceReport.Summary s) {
		LinearLayout card = ui.card(body, "dashboard", R.string.perf_distribution, null);
		List<PerformanceDetails.Segment> segs = new ArrayList<>();
		String shortThresh = ui.shortNumber(report.thresholdMs());
		addBucket(segs, s.bucketSmooth, s.frames, PerformanceDetails.SEV_SMOOTH, getString(R.string.perf_bucket_smooth, shortThresh));
		addBucket(segs, s.bucketMild, s.frames, PerformanceDetails.SEV_MILD, getString(R.string.perf_bucket_mild, shortThresh));
		addBucket(segs, s.bucketStutter, s.frames, PerformanceDetails.SEV_STUTTER, getString(R.string.perf_bucket_stutter));
		addBucket(segs, s.bucketHeavy, s.frames, PerformanceDetails.SEV_HEAVY, getString(R.string.perf_bucket_heavy));
		addBucket(segs, s.bucketFreeze, s.frames, PerformanceDetails.SEV_FREEZE, getString(R.string.perf_bucket_freeze));
		ui.addStackedBreakdown(card, segs, 11, 12);

		int attributedSlow = s.domMeasured + s.domSwap + s.domWait + s.domCpuGap;
		if (attributedSlow > 0) {
			card.addView(ui.thinDivider(14, 10));
			card.addView(ui.labelText(getString(R.string.perf_bottlenecks), 12f, PerformanceDetails.TEXT_SECONDARY, true, false));
			HorizontalScrollView scroller = new HorizontalScrollView(this);
			scroller.setHorizontalScrollBarEnabled(false);
			LinearLayout pills = horizontal(this);
			addCausePill(pills, "measured", s.domMeasured);
			addCausePill(pills, "swap", s.domSwap);
			addCausePill(pills, "inter_frame_wait", s.domWait);
			addCausePill(pills, "cpu_gap", s.domCpuGap);
			addCausePill(pills, "unknown", s.domOther);
			scroller.addView(pills);
			LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			sp.topMargin = dp(this, 8);
			card.addView(scroller, sp);
		}
	}

	private void addBucket(List<PerformanceDetails.Segment> segs, int count, int total, int color, String label) {
		if (count <= 0) return;
		String pct = total > 0 ? ui.shortNumber(count * 100.0 / total) + "%" : "";
		segs.add(new PerformanceDetails.Segment(count, color, label, count + " (" + pct + ")"));
	}

	private void addCausePill(LinearLayout row, String key, int count) {
		if (count <= 0) return;
		TextView p = ui.pill(ui.labelFor(key) + " · " + count, ui.colorForDominant(key), PerformanceDetails.BG_TILE, false);
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
		if (row.getChildCount() > 0) lp.setMarginStart(dp(this, 6));
		row.addView(p, lp);
	}

	private void percentilesCard(PerformanceReport.Summary s) {
		LinearLayout card = ui.card(body, "layers", R.string.perf_intervals, null);
		List<View> tiles = new ArrayList<>();
		tiles.add(percentileTile("P50", s.p50Ms));
		tiles.add(percentileTile("P95", s.p95Ms));
		tiles.add(percentileTile("P99", s.p99Ms));
		tiles.add(percentileTile(getString(R.string.perf_maximum), s.maxMs));
		ui.addTileGrid(card, tiles, 2, 12);

		List<View> thresholds = new ArrayList<>();
		thresholds.add(ui.metricTile(getString(R.string.perf_slow_count, "50"), String.valueOf(s.over50), null,
			s.over50 > 0 ? PerformanceDetails.SEV_HEAVY : PerformanceDetails.TEXT_SECONDARY, PerformanceDetails.SEV_HEAVY));
		thresholds.add(ui.metricTile(getString(R.string.perf_slow_count, "100"), String.valueOf(s.over100), null,
			s.over100 > 0 ? PerformanceDetails.SEV_FREEZE : PerformanceDetails.TEXT_SECONDARY, PerformanceDetails.SEV_FREEZE));
		ui.addTileGrid(card, thresholds, 2, 8);
	}

	private View percentileTile(String label, double valueMs) {
		return ui.metricTile(label, ui.ms(valueMs), null, ui.severityColor(valueMs), ui.severityColor(valueMs));
	}

	private void averagesCard(PerformanceReport.Summary s) {
		LinearLayout card = ui.card(body, "bolt", R.string.perf_means, null);
		List<PerformanceDetails.Segment> segs = new ArrayList<>();
		if (Double.isFinite(s.renderMs) && s.renderMs > 0) {
			segs.add(new PerformanceDetails.Segment(s.renderMs, PerformanceDetails.COMP_UNATTRIBUTED, getString(R.string.perf_render), ui.ms(s.renderMs)));
		}
		if (Double.isFinite(s.swapMs) && s.swapMs > 0) {
			segs.add(new PerformanceDetails.Segment(s.swapMs, PerformanceDetails.COMP_SWAP, getString(R.string.perf_swap), ui.ms(s.swapMs)));
		}
		if (!segs.isEmpty()) {
			ui.addStackedBreakdown(card, segs, 8, 12);
		}
		List<View> tiles = new ArrayList<>();
		tiles.add(ui.metricTile(getString(R.string.perf_render), ui.ms(s.renderMs), null, PerformanceDetails.TEXT_PRIMARY, PerformanceDetails.COMP_UNATTRIBUTED));
		tiles.add(ui.metricTile(getString(R.string.perf_cpu), ui.ms(s.cpuMs), null, PerformanceDetails.TEXT_PRIMARY, PerformanceDetails.COMP_CPU));
		tiles.add(ui.metricTile(getString(R.string.perf_swap), Double.isFinite(s.swapMs) ? ui.ms(s.swapMs) : "— (Vulkan)", null, PerformanceDetails.TEXT_PRIMARY, PerformanceDetails.COMP_SWAP));
		ui.addTileGrid(card, tiles, 2, 12);
	}

	// ---- Tab 1: Slow Frames & Hotspots ----

	private void slowFrames(PerformanceReport.Summary summary) {
		if (summary.peaks.isEmpty()) {
			LinearLayout emptyCard = ui.card(body, "check_circle", R.string.perf_slow, null);
			TextView msg = ui.labelText(getString(R.string.perf_none, threshold()), 14f, PerformanceDetails.SEV_SMOOTH, false, false);
			LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			mp.topMargin = dp(this, 8);
			emptyCard.addView(msg, mp);
			return;
		}

		// Quick filter chips strip
		int c100 = 0, c50 = 0, cMeasured = 0, cSwap = 0, cWait = 0;
		for (PerformanceReport.Peak p : summary.peaks) {
			if (p.durationMs > 100) c100++;
			if (p.durationMs > 50) c50++;
			switch (p.dominant) {
				case "measured" -> cMeasured++;
				case "swap" -> cSwap++;
				case "inter_frame_wait" -> cWait++;
				default -> {}
			}
		}

		HorizontalScrollView chipScroll = new HorizontalScrollView(this);
		chipScroll.setHorizontalScrollBarEnabled(false);
		LinearLayout chipRow = horizontal(this);
		addFilterChip(chipRow, FILTER_ALL, getString(R.string.perf_filter_all) + " (" + summary.peaks.size() + ")");
		if (c100 > 0) addFilterChip(chipRow, FILTER_OVER_100, "> 100 ms (" + c100 + ")");
		if (c50 > 0 && c50 != c100) addFilterChip(chipRow, FILTER_OVER_50, "> 50 ms (" + c50 + ")");
		if (cMeasured > 0) addFilterChip(chipRow, "measured", ui.labelFor("measured") + " (" + cMeasured + ")");
		if (cSwap > 0) addFilterChip(chipRow, "swap", ui.labelFor("swap") + " (" + cSwap + ")");
		if (cWait > 0) addFilterChip(chipRow, "inter_frame_wait", ui.labelFor("inter_frame_wait") + " (" + cWait + ")");
		chipScroll.addView(chipRow);
		LinearLayout.LayoutParams csp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		csp.topMargin = body.getChildCount() == 0 ? 0 : dp(this, 8);
		body.addView(chipScroll, csp);

		// Filter peaks
		List<PerformanceReport.Peak> filtered = new ArrayList<>();
		for (PerformanceReport.Peak p : summary.peaks) {
			boolean match = switch (slowFilter) {
				case FILTER_ALL -> true;
				case FILTER_OVER_100 -> p.durationMs > 100;
				case FILTER_OVER_50 -> p.durationMs > 50;
				default -> slowFilter.equals(p.dominant);
			};
			if (match) filtered.add(p);
		}

		// Ranked Slowest Frames Card
		LinearLayout listCard = ui.card(body, "list", getString(R.string.perf_rank, summary.peaks.size()), null);
		TextView tip = ui.labelText(getString(R.string.perf_tap_inspect), 12f, PerformanceDetails.TEXT_MUTED, false, false);
		LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		tp.topMargin = dp(this, 4);
		listCard.addView(tip, tp);

		if (filtered.isEmpty()) {
			TextView none = ui.labelText(getString(R.string.perf_filter_empty), 13.5f, PerformanceDetails.TEXT_SECONDARY, false, false);
			LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			np.topMargin = dp(this, 12);
			listCard.addView(none, np);
		} else {
			double maxPeakMs = summary.peaks.get(0).durationMs;
			for (int i = 0; i < filtered.size(); i++) {
				PerformanceReport.Peak peak = filtered.get(i);
				int rank = summary.peaks.indexOf(peak) + 1;
				if (i > 0) listCard.addView(ui.thinDivider(2, 2));
				listCard.addView(slowFrameRow(rank, peak, maxPeakMs));
			}
		}

		// Slow Frame Hotspots Card
		if (!summary.phases.isEmpty()) {
			LinearLayout phasesCard = ui.card(body, "bolt", R.string.perf_hotspots,
				ui.pill(String.valueOf(summary.phases.size()), PerformanceDetails.ACCENT, PerformanceDetails.ACCENT_BG, true));
			TextView sub = ui.labelText(getString(R.string.perf_exclusive), 12f, PerformanceDetails.TEXT_MUTED, false, false);
			LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
			sp.topMargin = dp(this, 4);
			phasesCard.addView(sub, sp);

			double totalPhaseMs = 0;
			for (PerformanceReport.Phase ph : summary.phases) totalPhaseMs += ph.totalMs;
			addHotspots(phasesCard, summary.phases, 0, totalPhaseMs);
		}
	}

	private void addFilterChip(LinearLayout row, String key, String label) {
		boolean active = key.equals(slowFilter);
		TextView chip = ui.labelText(label, 12.5f,
			active ? PerformanceDetails.TEXT_PRIMARY : PerformanceDetails.TEXT_SECONDARY, active, true);
		chip.setGravity(Gravity.CENTER);
		chip.setMinHeight(dp(this, 36));
		chip.setPadding(dp(this, 14), dp(this, 6), dp(this, 14), dp(this, 6));
		ui.applyRoundedRipple(chip,
			active ? PerformanceDetails.ACCENT_BG : PerformanceDetails.BG_CARD,
			active ? PerformanceDetails.ACCENT : PerformanceDetails.STROKE_SUBTLE,
			999);
		chip.setOnClickListener(v -> {
			if (!key.equals(slowFilter)) {
				slowFilter = key;
				render();
			}
		});
		LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
		if (row.getChildCount() > 0) lp.setMarginStart(dp(this, 8));
		row.addView(chip, lp);
	}

	private View slowFrameRow(int rank, PerformanceReport.Peak peak, double maxPeakMs) {
		LinearLayout container = horizontal(this);
		container.setGravity(Gravity.CENTER_VERTICAL);
		container.setMinimumHeight(dp(this, 64));
		container.setPadding(dp(this, 4), dp(this, 10), dp(this, 4), dp(this, 10));
		ui.applyRoundedRipple(container, Color.TRANSPARENT, 0, 12);
		container.setFocusable(true);
		container.setOnClickListener(v -> inspect(peak));

		int sevColor = ui.severityColor(peak.durationMs);
		int sevBg = ui.severityBg(peak.durationMs);

		// Rank badge
		TextView rankBadge = ui.labelText("#" + rank, 12f,
			rank <= 3 ? sevColor : PerformanceDetails.TEXT_MUTED, true, true);
		rankBadge.setGravity(Gravity.CENTER);
		rankBadge.setBackground(ui.roundedBg(rank <= 3 ? sevBg : PerformanceDetails.BG_TILE, 0, 10));
		LinearLayout.LayoutParams rbp = new LinearLayout.LayoutParams(dp(this, 34), dp(this, 30));
		rbp.setMarginEnd(dp(this, 12));
		container.addView(rankBadge, rbp);

		// Center details
		LinearLayout center = vertical(this);
		LinearLayout top = horizontal(this);
		top.setGravity(Gravity.CENTER_VERTICAL);
		TextView duration = ui.labelText(ui.ms(peak.durationMs), 15.5f, sevColor, true, true);
		top.addView(duration);
		TextView stamp = ui.labelText("  ·  " + ui.time(peak.elapsedNs) + (peak.frameId >= 0 ? "  #" + peak.frameId : ""),
			12.5f, PerformanceDetails.TEXT_SECONDARY, false, true);
		stamp.setMaxLines(1);
		stamp.setEllipsize(TextUtils.TruncateAt.END);
		top.addView(stamp, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));
		center.addView(top);

		LinearLayout bottom = horizontal(this);
		bottom.setGravity(Gravity.CENTER_VERTICAL);
		LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		bp.topMargin = dp(this, 5);
		bottom.addView(ui.pill(ui.labelFor(peak.visibility), PerformanceDetails.TEXT_SECONDARY, PerformanceDetails.BG_TILE, false));

		boolean hasPhase = !peak.topPhase.isEmpty() && "measured".equals(peak.dominant);
		String causeText = hasPhase ? peak.topPhase : ui.labelFor(peak.dominant);
		TextView cause = ui.pill(causeText, ui.colorForDominant(peak.dominant), PerformanceDetails.BG_TILE, hasPhase);
		cause.setEllipsize(TextUtils.TruncateAt.MIDDLE);
		LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
		cp.setMarginStart(dp(this, 6));
		bottom.addView(cause, cp);
		center.addView(bottom, bp);

		// Relative severity micro-bar
		if (maxPeakMs > 0) {
			PerformanceDetails.ProportionBarView bar = new PerformanceDetails.ProportionBarView(this);
			bar.bind((float) Math.max(0.05, peak.durationMs / maxPeakMs), sevColor);
			LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(MATCH_PARENT, dp(this, 3.5f));
			barLp.topMargin = dp(this, 7);
			center.addView(bar, barLp);
		}
		container.addView(center, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

		ImageView chevron = new ImageView(this);
		chevron.setImageDrawable(MaterialSymbols.drawable(this, "chevron_right", PerformanceDetails.TEXT_MUTED, 20));
		LinearLayout.LayoutParams chp = new LinearLayout.LayoutParams(dp(this, 20), dp(this, 20));
		chp.setMarginStart(dp(this, 8));
		container.addView(chevron, chp);
		return container;
	}

	private void addHotspots(LinearLayout list, List<PerformanceReport.Phase> phases, int start, double totalMs) {
		int end = Math.min(start + 10, phases.size());
		double maxMs = phases.get(0).totalMs;
		for (int i = start; i < end; i++) {
			PerformanceReport.Phase phase = phases.get(i);
			ui.phaseRow(list, i + 1, phase.name, phase.totalMs, phase.count, maxMs, totalMs, PerformanceDetails.COMP_MEASURED);
		}
		if (end == phases.size()) return;
		MaterialButton more = new MaterialButton(this);
		more.setText(getString(R.string.perf_more, phases.size() - end));
		more.setAllCaps(false);
		more.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
		more.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
		more.setTextColor(PerformanceDetails.ACCENT);
		more.setBackgroundTintList(ColorStateList.valueOf(PerformanceDetails.BG_TILE));
		more.setShapeAppearanceModel(ShapeAppearanceModel.builder().setAllCornerSizes(dp(this, 12)).build());
		more.setMinHeight(dp(this, 48));
		more.setOnClickListener(v -> {
			list.removeView(v);
			addHotspots(list, phases, end, totalMs);
		});
		LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
		mp.topMargin = dp(this, 12);
		list.addView(more, mp);
	}

	// ---- Frame Details Bottom Sheet ----

	private void inspect(PerformanceReport.Peak peak) {
		if (peak == null) return;
		BottomSheetDialog dialog = new BottomSheetDialog(this);
		sheet = dialog;
		LinearLayout details = vertical(this);
		int pad = dp(this, 18);
		details.setPadding(pad, 0, pad, dp(this, 24));
		ui.frameHeader(details, peak);

		LinearLayout loadingWrap = vertical(this);
		loadingWrap.setGravity(Gravity.CENTER);
		loadingWrap.setPadding(0, dp(this, 28), 0, dp(this, 28));
		ProgressBar progress = new ProgressBar(this);
		progress.setIndeterminateTintList(ColorStateList.valueOf(PerformanceDetails.ACCENT));
		loadingWrap.addView(progress, WRAP_CONTENT, WRAP_CONTENT);
		details.addView(loadingWrap, MATCH_PARENT, WRAP_CONTENT);

		ScrollableBottomSheet.setContent(dialog, details);
		Future<?> task = worker.submit(() -> {
			try {
				JSONObject batch = PerformanceReport.readBatch(file, peak.point);
				runOnUiThread(() -> {
					if (!dialog.isShowing()) return;
					details.removeView(loadingWrap);
					ui.frame(details, peak, batch);
				});
			} catch (IOException e) {
				runOnUiThread(() -> {
					if (!dialog.isShowing()) return;
					details.removeView(loadingWrap);
					ui.banner(details, "error", getString(R.string.perf_changed),
						PerformanceDetails.SEV_FREEZE, PerformanceDetails.SEV_FREEZE_BG, 0);
				});
			}
		});
		dialog.setOnDismissListener(d -> { task.cancel(true); if (sheet == d) sheet = null; });
		dialog.show();
	}
}
