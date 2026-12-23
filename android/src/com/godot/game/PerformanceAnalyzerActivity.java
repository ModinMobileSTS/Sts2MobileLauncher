package com.godot.game;

import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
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
import com.google.android.material.tabs.TabLayout;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static com.godot.game.ExtraSettingsUi.*;

/** Read-only viewer for one local PerformanceRecorder segment. */
public final class PerformanceAnalyzerActivity extends AppCompatActivity {
	private static final String PATH = "performance_path";
	private final ExecutorService worker = Executors.newSingleThreadExecutor();
	private File file;
	private PerformanceReport report;
	private PerformanceDetails ui;
	private LinearLayout body;
	private ScrollView scroll;
	private int tab, selected = -1;
	private boolean visibleOnly;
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
		}
		LinearLayout root = vertical(this);
		MaterialToolbar toolbar = new MaterialToolbar(this);
		toolbar.setTitle(R.string.perf_title);
		toolbar.setNavigationIcon(MaterialSymbols.drawable(this, "arrow_back", COLOR_ON_SURFACE, 24));
		toolbar.setNavigationContentDescription(R.string.mod_install_back);
		toolbar.setNavigationOnClickListener(v -> finish());
		SystemBarInsetsHelper.applySystemBarPadding(toolbar, true, true, false, true);
		root.addView(toolbar);
		LinearLayout content = vertical(this);
		SystemBarInsetsHelper.applySystemBarPadding(content, false, true, true, true);
		root.addView(content, MATCH_PARENT, MATCH_PARENT);
		setContentView(root);
		LinearLayout loading = vertical(this);
		loading.setGravity(Gravity.CENTER);
		loading.addView(new ProgressBar(this), WRAP_CONTENT, WRAP_CONTENT);
		addCardSpacing(loading, centered(R.string.perf_loading));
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
						.setIcon(MaterialSymbols.drawable(this, "share", COLOR_ON_SURFACE, 24))
						.setOnMenuItemClickListener(item -> share()).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
					content.removeView(loading);
					showReport(content);
				});
			} catch (IOException e) {
				runOnUiThread(() -> {
					if (worker.isShutdown()) return;
					loading.removeAllViews();
					loading.addView(centered(R.string.perf_failed));
				});
			}
		});
	}

	private TextView centered(int res) {
		TextView message = body(this, res);
		message.setGravity(Gravity.CENTER);
		message.setPadding(dp(this, 20), 0, dp(this, 20), 0);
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
	}

	@Override protected void onDestroy() {
		worker.shutdownNow();
		if (sheet != null) sheet.dismiss();
		super.onDestroy();
	}

	private void showReport(LinearLayout content) {
		visibleOnly &= report.visible.frames > 0;
		TabLayout tabs = new TabLayout(this);
		tabs.setTabMode(TabLayout.MODE_AUTO);
		for (int title : new int[]{R.string.perf_overview, R.string.perf_slow, R.string.perf_device}) {
			tabs.addTab(tabs.newTab().setText(title), tabs.getTabCount() == tab);
		}
		content.addView(tabs);
		scroll = new ScrollView(this);
		body = vertical(this);
		body.setPadding(0, dp(this, 10), 0, dp(this, 24));
		addResponsiveScrollContent(this, scroll, body);
		content.addView(scroll, MATCH_PARENT, MATCH_PARENT);
		tabs.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
			@Override public void onTabSelected(TabLayout.Tab t) { tab = t.getPosition(); render(); }
			@Override public void onTabUnselected(TabLayout.Tab t) {}
			@Override public void onTabReselected(TabLayout.Tab t) { scroll.smoothScrollTo(0, 0); }
		});
		render();
	}

	private void render() {
		scroll.scrollTo(0, 0);
		body.removeAllViews();
		if (!report.ended) body.addView(text(this, R.string.perf_incomplete, 14, COLOR_WARNING, Typeface.NORMAL));
		if (report.skipped + report.dropped + report.errors + report.droppedGc > 0) {
			body.addView(text(this, getString(R.string.perf_quality, report.skipped, report.dropped, report.errors, report.droppedGc),
				14, COLOR_WARNING, Typeface.NORMAL));
		}
		if (tab == 2) {
			ui.device(body);
			return;
		}
		if (report.all.frames == 0) {
			addCardSpacing(body, centered(R.string.perf_empty));
			return;
		}
		if (report.visible.frames == 0) body.addView(body(this, R.string.perf_no_visible));
		else {
			MaterialSwitch filter = new MaterialSwitch(this);
			filter.setText(R.string.perf_visible_only);
			filter.setMinHeight(dp(this, 48));
			filter.setChecked(visibleOnly);
			filter.setOnCheckedChangeListener((v, checked) -> {
				visibleOnly = checked;
				selected = -1;
				render();
			});
			body.addView(filter, MATCH_PARENT, WRAP_CONTENT);
		}
		PerformanceReport.Summary summary = visibleOnly ? report.visible : report.all;
		if (tab == 0) overview(summary);
		else slowFrames(summary);
	}

	private String threshold() {
		return ui.number(report.header.optLong("slow_frame_threshold_ns", 16_670_000) / 1e6);
	}

	private void overview(PerformanceReport.Summary s) {
		LinearLayout hero = ui.panel(body, 0);
		LinearLayout stats = horizontal(this);
		metric(stats, getString(R.string.perf_fps), ui.number(s.fps), ui.accent);
		metric(stats, getString(R.string.perf_slow_count, threshold()), String.valueOf(s.slow), COLOR_WARNING);
		hero.addView(stats);
		addSmallSpacing(hero, body(this, getString(R.string.perf_count, s.frames, s.intervals)));
		hero.addView(spacer(this, 14));
		hero.addView(divider(this));
		addCardSpacing(hero, label(this, R.string.perf_peak));
		List<PerformanceReport.Point> points = s.points;
		if (selected < 0 || selected >= points.size()) {
			selected = 0;
			for (int i = 1; i < points.size(); i++) if (points.get(i).maxMs > points.get(selected).maxMs) selected = i;
		}
		PerformanceTimeline chart = new PerformanceTimeline(this);
		hero.addView(chart, MATCH_PARENT, dp(this, 184));
		LinearLayout controls = horizontal(this);
		MaterialButton prev = step(R.string.perf_previous, true), next = step(R.string.perf_next, false);
		TextView time = text(this, "", 15, ui.accent, Typeface.BOLD);
		time.setGravity(Gravity.CENTER);
		controls.addView(prev);
		controls.addView(time, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
		controls.addView(next);
		hero.addView(controls);
		MaterialButton inspect = new MaterialButton(this);
		inspect.setMinHeight(dp(this, 48));
		inspect.setText(R.string.perf_inspect);
		inspect.setOnClickListener(v -> inspect(points.get(selected).peak));
		hero.addView(inspect, MATCH_PARENT, WRAP_CONTENT);
		addSmallSpacing(hero, body(this, R.string.perf_scrub));
		java.util.function.IntConsumer update = index -> {
			selected = index;
			PerformanceReport.Point point = points.get(index);
			time.setText(ui.time(point.elapsedNs) + " · " + ui.ms(point.maxMs) + "\n" + ui.number(point.fps) + " FPS");
			prev.setEnabled(index > 0);
			next.setEnabled(index < points.size() - 1);
		};
		chart.bind(points, report.originNs, selected, update);
		update.accept(selected);
		prev.setOnClickListener(v -> { update.accept(selected - 1); chart.select(selected); });
		next.setOnClickListener(v -> { update.accept(selected + 1); chart.select(selected); });
		LinearLayout intervals = ui.panel(body, R.string.perf_intervals);
		ui.row(intervals, "P50", ui.ms(s.p50Ms));
		ui.row(intervals, "P95", ui.ms(s.p95Ms));
		ui.row(intervals, "P99", ui.ms(s.p99Ms));
		ui.row(intervals, R.string.perf_maximum, ui.ms(s.maxMs));
		ui.row(intervals, getString(R.string.perf_slow_count, "50"), String.valueOf(s.over50));
		ui.row(intervals, getString(R.string.perf_slow_count, "100"), String.valueOf(s.over100));
		LinearLayout mean = ui.panel(body, R.string.perf_means);
		ui.row(mean, R.string.perf_render, ui.ms(s.renderMs));
		ui.row(mean, R.string.perf_cpu, ui.ms(s.cpuMs));
		ui.row(mean, R.string.perf_swap, ui.ms(s.swapMs));
		if (s.allocatedBytes >= 0 || s.gcCount > 0) {
			LinearLayout managed = ui.panel(body, R.string.perf_managed);
			if (s.allocatedBytes >= 0) ui.row(managed, R.string.perf_alloc, ui.bytes(s.allocatedBytes));
			if (s.gcCount > 0) ui.row(managed, R.string.perf_pauses, s.gcCount + " · " + ui.ms(s.gcMs));
		}
		addCardSpacing(body, body(this, R.string.perf_note));
	}

	private MaterialButton step(int label, boolean previous) {
		MaterialButton button = iconButton(this, R.drawable.ic_chevron_right_24);
		button.setIconPadding(0);
		button.setLayoutParams(new LinearLayout.LayoutParams(dp(this, 48), dp(this, 48)));
		button.setContentDescription(getString(label));
		if (previous) button.setRotation(180f);
		return button;
	}

	private void metric(LinearLayout row, String caption, String value, int color) {
		LinearLayout column = vertical(this);
		column.addView(body(this, caption));
		column.addView(text(this, value, 28, color, Typeface.BOLD));
		row.addView(column, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
	}

	private void slowFrames(PerformanceReport.Summary summary) {
		if (summary.peaks.isEmpty()) {
			addCardSpacing(body, body(this, getString(R.string.perf_none, threshold())));
			return;
		}
		LinearLayout list = ui.panel(body, 0);
		list.addView(sectionTitle(this, getString(R.string.perf_rank, summary.peaks.size())));
		for (PerformanceReport.Peak peak : summary.peaks) {
			LinearLayout item = vertical(this);
			item.setMinimumHeight(dp(this, 56));
			item.setPadding(0, dp(this, 6), 0, dp(this, 6));
			item.addView(text(this, ui.time(peak.elapsedNs) + "   ·   " + ui.ms(peak.durationMs), 16, ui.accent, Typeface.BOLD));
			item.addView(body(this, ui.labelFor(peak.visibility) + "  ·  " + (peak.topPhase.isEmpty()
				|| !"measured".equals(peak.dominant) ? ui.labelFor(peak.dominant) : peak.topPhase)));
			applyRipple(item);
			item.setFocusable(true);
			item.setOnClickListener(v -> inspect(peak));
			addSmallSpacing(list, item);
		}
		if (!summary.phases.isEmpty()) {
			LinearLayout phases = ui.panel(body, R.string.perf_hotspots);
			addSmallSpacing(phases, body(this, R.string.perf_exclusive));
			addHotspots(phases, summary.phases, 0);
		}
	}

	private void addHotspots(LinearLayout list, List<PerformanceReport.Phase> phases, int start) {
		int end = Math.min(start + 10, phases.size());
		for (int i = start; i < end; i++) {
			PerformanceReport.Phase phase = phases.get(i);
			ui.phase(list, phase.name, phase.totalMs, phase.count, phases.get(0).totalMs);
		}
		if (end == phases.size()) return;
		MaterialButton more = textButton(this, getString(R.string.perf_more, phases.size() - end), 0);
		more.setTextColor(ui.accent);
		more.setMinHeight(dp(this, 48));
		more.setOnClickListener(v -> {
			list.removeView(v);
			addHotspots(list, phases, end);
		});
		addSmallSpacing(list, more);
	}

	private void inspect(PerformanceReport.Peak peak) {
		BottomSheetDialog dialog = new BottomSheetDialog(this);
		sheet = dialog;
		LinearLayout details = vertical(this);
		int pad = dp(this, 20);
		details.setPadding(pad, 0, pad, pad);
		details.addView(sectionTitle(this, ui.time(peak.elapsedNs) + "   ·   " + ui.ms(peak.durationMs)));
		ProgressBar progress = new ProgressBar(this);
		details.addView(progress);
		ScrollableBottomSheet.setContent(dialog, details);
		Future<?> task = worker.submit(() -> {
			try {
				JSONObject batch = PerformanceReport.readBatch(file, peak.point);
				runOnUiThread(() -> {
					if (!dialog.isShowing()) return;
					details.removeView(progress);
					ui.frame(details, peak, batch);
				});
			} catch (IOException e) {
				runOnUiThread(() -> {
					if (!dialog.isShowing()) return;
					details.removeView(progress);
					addSmallSpacing(details, body(this, R.string.perf_changed));
				});
			}
		});
		dialog.setOnDismissListener(d -> { task.cancel(true); if (sheet == d) sheet = null; });
		dialog.show();
	}
}
