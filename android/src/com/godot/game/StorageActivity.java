package com.godot.game;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.checkbox.MaterialCheckBox;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.CircularProgressIndicator;

import java.io.File;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.godot.game.StorageUsage.Kind;
import com.godot.game.StorageUsage.Node;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static com.godot.game.ExtraSettingsUi.*;

public final class StorageActivity extends AppCompatActivity {
	private final ExecutorService worker = Executors.newSingleThreadExecutor();
	private final ArrayList<String> path = new ArrayList<>();
	private final NumberFormat percent = NumberFormat.getPercentInstance();
	private MaterialToolbar toolbar;
	private MenuItem refresh;
	private FrameLayout content;
	private Snapshot snapshot;
	private boolean browsing;
	private Kind category;
	private boolean returning;

	@Override protected void onCreate(Bundle state) {
		super.onCreate(state);
		applyPhonePortraitTabletFreeOrientation(this);
		SystemBarInsetsHelper.enableEdgeToEdge(this);
		percent.setMaximumFractionDigits(1);
		LinearLayout root = vertical(this);
		root.setBackgroundColor(COLOR_BACKGROUND);
		toolbar = new MaterialToolbar(this);
		toolbar.setTitle(R.string.storage_title);
		toolbar.setNavigationIcon(MaterialSymbols.drawable(this, R.drawable.ic_ms_arrow_back_24, COLOR_ON_SURFACE, 24));
		toolbar.setNavigationContentDescription(R.string.welcome_action_back);
		toolbar.setNavigationOnClickListener(v -> back());
		refresh = toolbar.getMenu().add(R.string.file_browser_refresh);
		MaterialSymbols.applyMenuIcon(this, refresh, R.drawable.ic_ms_refresh_24, COLOR_ON_SURFACE, 24);
		refresh.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
		refresh.setOnMenuItemClickListener(item -> { reload(false, false); return true; });
		root.addView(toolbar, MATCH_PARENT, WRAP_CONTENT);
		content = new FrameLayout(this);
		root.addView(content, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
		SystemBarInsetsHelper.applySystemBarPadding(toolbar, true, true, false, true);
		SystemBarInsetsHelper.applySystemBarPadding(content, false, true, true, true);
		setContentView(root);
		getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
			@Override public void handleOnBackPressed() { back(); }
		});
		if (state != null) {
			browsing = state.getBoolean("browsing");
			if (state.containsKey("category")) category = Kind.valueOf(state.getString("category"));
			path.addAll(state.getStringArrayList("path"));
		}
		reload(false, false);
	}

	@Override protected void onSaveInstanceState(Bundle state) {
		super.onSaveInstanceState(state);
		state.putBoolean("browsing", browsing);
		if (category != null) state.putString("category", category.name());
		state.putStringArrayList("path", new ArrayList<>(path));
	}

	@Override protected void onResume() {
		super.onResume();
		if (returning) {
			returning = false;
			reload(false, false);
		}
	}

	@Override protected void onDestroy() {
		worker.shutdownNow();
		super.onDestroy();
	}

	private void back() {
		if (!browsing) { finish(); return; }
		if (!path.isEmpty()) path.remove(path.size() - 1);
		else { browsing = false; category = null; }
		if (snapshot != null) render();
	}

	private void reload(boolean cache, boolean logs) {
		StorageCleanup plan = snapshot == null ? null : snapshot.cleanup;
		snapshot = null;
		refresh.setVisible(false);
		content.removeAllViews();
		LinearLayout progress = vertical(this);
		progress.setGravity(Gravity.CENTER);
		CircularProgressIndicator spinner = new CircularProgressIndicator(this);
		spinner.setIndeterminate(true);
		progress.addView(spinner);
		progress.addView(spacer(this, 16));
		TextView message = body(this, cache || logs ? R.string.storage_cleaning : R.string.storage_scanning);
		message.setGravity(Gravity.CENTER);
		progress.addView(message);
		content.addView(progress);
		Context app = getApplicationContext();
		worker.execute(() -> {
			try {
				long requested = (cache ? plan.cache.bytes : 0) + (logs ? plan.logs.bytes : 0);
				long removed = (cache ? plan.cache.deleteUnchanged() : 0) + (logs ? plan.logs.deleteUnchanged() : 0);
				Snapshot result = new Snapshot(app);
				runOnUiThread(() -> {
					if (isFinishing() || isDestroyed()) return;
					snapshot = result;
					refresh.setVisible(true);
					render();
					if (requested > 0) Toast.makeText(this, getString(removed == requested
						? R.string.storage_removed : R.string.storage_skipped, size(removed)), Toast.LENGTH_LONG).show();
				});
			} catch (InterruptedException cancelled) {
				Thread.currentThread().interrupt();
			}
		});
	}

	private record Group(Kind kind, long bytes) {}

	private static final class Snapshot {
		final StorageUsage usage;
		final StorageCleanup cleanup;
		final List<Group> categories = new ArrayList<>();
		final List<Node> top = new ArrayList<>();
		final File files;
		final long free, capacity;

		Snapshot(Context app) throws InterruptedException {
			files = app.getFilesDir();
			usage = StorageUsage.scan(app);
			cleanup = StorageCleanup.prepare(usage, files, app.getCacheDir());
			free = files.getUsableSpace();
			capacity = files.getTotalSpace();
			for (Node root : usage.roots) {
				if (root.file.equals(files)) top.addAll(root.children);
				else top.add(root);
			}
			top.sort(Comparator.comparingLong((Node n) -> n.bytes).reversed().thenComparing(n -> n.file.getName()));
			for (Kind kind : Kind.values()) {
				long total = 0;
				for (Node node : usage.groups.getOrDefault(kind, Collections.emptyList())) total += node.bytes;
				if (total > 0 || kind == Kind.IMPORTED || kind == Kind.WORKSHOP || kind == Kind.SAVES || kind == Kind.CACHE)
					categories.add(new Group(kind, total));
			}
			categories.sort(Comparator.comparingLong(Group::bytes).reversed());
		}
	}

	private void render() {
		content.removeAllViews();
		ListView list = new ListView(this);
		list.setDivider(null);
		list.setClipToPadding(false);
		int side = pageHorizontalPadding(this);
		list.setPadding(side, dp(this, 14), side, dp(this, 24));
		list.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
			int pad = Math.max(side, (right - left - contentMaxWidth(this)) / 2);
			if (pad != v.getPaddingLeft()) v.setPadding(pad, v.getPaddingTop(), pad, v.getPaddingBottom());
		});
		content.addView(list);
		LinearLayout header = vertical(this);
		header.setPadding(0, 0, 0, dp(this, 10));
		list.addHeaderView(header, null, false);
		if (snapshot.usage.incomplete) addSmallSpacing(header, text(this, R.string.storage_incomplete, 14, COLOR_WARNING, Typeface.NORMAL));
		if (browsing) showMap(header, list);
		else showOverview(header, list);
	}

	private void showOverview(LinearLayout header, ListView list) {
		toolbar.setTitle(R.string.storage_title);
		MaterialCardView card = card(this);
		card.setStrokeWidth(0);
		LinearLayout box = cardContent(this, card);
		box.addView(label(this, R.string.storage_used));
		box.addView(text(this, size(snapshot.usage.bytes), 36, COLOR_PRIMARY, Typeface.BOLD));
		if (snapshot.capacity > 0) box.addView(body(this, getString(R.string.storage_free, size(snapshot.free), size(snapshot.capacity))));
		if (snapshot.usage.bytes > 0) {
			LinearLayout bar = horizontal(this);
			for (int i = 0; i < snapshot.categories.size(); i++) {
				Group group = snapshot.categories.get(i);
				if (group.bytes == 0) break;
				View segment = new View(this);
				segment.setBackgroundColor(StorageTreemap.color(i));
				bar.addView(segment, new LinearLayout.LayoutParams(0, dp(this, 14), group.bytes));
			}
			addCardSpacing(box, bar);
		}
		addSmallSpacing(box, body(this, R.string.storage_scope));
		MaterialButton map = filledButton(this, R.string.storage_explore, R.drawable.ic_dashboard_24);
		map.setOnClickListener(v -> browse(null));
		addCardSpacing(box, map);
		long disposable = snapshot.cleanup.cache.bytes + snapshot.cleanup.logs.bytes;
		if (disposable > 0) {
			MaterialButton clean = tonalButton(this, R.string.storage_clean, R.drawable.ic_delete_24);
			clean.setText(getString(R.string.storage_review, size(disposable)));
			clean.setOnClickListener(v -> reviewCleanup());
			addSmallSpacing(box, clean);
		} else {
			TextView none = body(this, R.string.storage_nothing);
			none.setGravity(Gravity.CENTER);
			addSmallSpacing(box, none);
		}
		addSmallSpacing(header, card);
		addCardSpacing(header, sectionTitle(this, R.string.storage_breakdown));
		list.setAdapter(new Rows(null, snapshot.usage.bytes));
		list.setOnItemClickListener((parent, view, index, id) -> browse(((Group) parent.getItemAtPosition(index)).kind));
	}

	private void reviewCleanup() {
		LinearLayout choices = vertical(this);
		MaterialCheckBox cache = choice(choices, R.string.storage_cache_choice, snapshot.cleanup.cache.bytes);
		MaterialCheckBox logs = choice(choices, R.string.storage_log_choice, snapshot.cleanup.logs.bytes);
		cache.setChecked(cache.isEnabled());
		androidx.appcompat.app.AlertDialog dialog = scrollableDialog(this, getString(R.string.storage_confirm), choices)
			.setTitle(R.string.storage_clean).setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(R.string.storage_clean, (d, which) -> reload(cache.isChecked(), logs.isChecked())).show();
		View confirm = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
		confirm.setEnabled(cache.isChecked());
		for (MaterialCheckBox box : new MaterialCheckBox[]{cache, logs}) {
			box.setOnCheckedChangeListener((v, checked) -> confirm.setEnabled(cache.isChecked() || logs.isChecked()));
		}
	}

	private MaterialCheckBox choice(LinearLayout choices, int label, long bytes) {
		MaterialCheckBox box = new MaterialCheckBox(this);
		box.setText(getString(label, size(bytes)));
		box.setEnabled(bytes > 0);
		box.setMinHeight(dp(this, 48));
		addSmallSpacing(choices, box);
		return box;
	}

	private void browse(Kind kind) {
		category = kind;
		browsing = true;
		render();
	}

	private void showMap(LinearLayout header, ListView list) {
		toolbar.setTitle(category == null ? R.string.storage_map : labelFor(category));
		List<Node> nodes = category == null ? snapshot.top : snapshot.usage.groups.getOrDefault(category, Collections.emptyList());
		Node directory = null;
		// Re-resolve after manual edits or recreation. A removed folder returns to its nearest surviving parent.
		for (int depth = 0; depth < path.size(); depth++) {
			Node match = null;
			for (Node node : nodes) {
				if (node.directory && node.file.getPath().equals(path.get(depth))) { match = node; break; }
			}
			if (match == null) { path.subList(depth, path.size()).clear(); break; }
			directory = match;
			nodes = directory.children;
		}
		long total = 0;
		for (Node node : nodes) total += node.bytes;
		if (directory != null) {
			TextView location = body(this, relative(directory));
			location.setMaxLines(2);
			location.setEllipsize(TextUtils.TruncateAt.END);
			addSmallSpacing(header, location);
		}
		addSmallSpacing(header, title(this, size(total)));
		if (total > 0) {
			StorageTreemap map = new StorageTreemap(this);
			map.bind(nodes, this::open);
			header.addView(spacer(this, 12));
			header.addView(map, MATCH_PARENT, dp(this, 216));
			addSmallSpacing(header, body(this, R.string.storage_map_hint));
		}
		if (directory != null && directory.kind != Kind.CACHE) {
			MaterialButton manage = tonalButton(this, R.string.storage_manage, R.drawable.ic_folder_24);
			Node target = directory;
			manage.setOnClickListener(v -> details(target));
			addSmallSpacing(header, manage);
		}
		if (nodes.isEmpty()) addSmallSpacing(header, body(this, R.string.storage_empty));
		list.setAdapter(new Rows(nodes, total));
		list.setOnItemClickListener((parent, view, index, id) -> open((Node) parent.getItemAtPosition(index)));
	}

	private void open(Node node) {
		if (!node.directory) { details(node); return; }
		path.add(node.file.getPath());
		render();
	}

	private String relative(Node node) {
		File base = node.kind == Kind.CACHE ? snapshot.files.getParentFile() : snapshot.files;
		return node.file.getPath().substring(base.getPath().length() + 1);
	}

	private void details(Node node) {
		boolean cache = node.kind == Kind.CACHE;
		MaterialAlertDialogBuilder dialog = new MaterialAlertDialogBuilder(this)
			.setTitle(size(node.bytes)).setMessage(relative(node) + "\n\n" + getString(cache
				? R.string.storage_readonly : R.string.storage_manage_hint))
			.setNegativeButton(android.R.string.cancel, null);
		if (!cache) dialog.setPositiveButton(R.string.storage_manage, (d, which) -> {
			returning = true;
			startActivity(FileBrowserActivity.selectIntent(this, node.file));
		});
		dialog.show();
	}

	private final class Rows extends BaseAdapter {
		private final List<Group> groups = snapshot.categories;
		private final List<Node> nodes;
		private final long total;

		Rows(List<Node> nodes, long total) { this.nodes = nodes; this.total = total; }
		@Override public int getCount() { return nodes == null ? groups.size() : nodes.size(); }
		@Override public Object getItem(int i) { return nodes == null ? groups.get(i) : nodes.get(i); }
		@Override public long getItemId(int i) { return i; }
		@Override public boolean isEnabled(int i) { return nodes != null || groups.get(i).bytes > 0; }
		@Override public boolean areAllItemsEnabled() { return nodes != null; }
		@Override public View getView(int i, View recycled, ViewGroup parent) {
			Row row = recycled == null ? new Row() : (Row) recycled;
			if (nodes == null) {
				Group group = groups.get(i);
				row.bind(i, getString(labelFor(group.kind)), group.bytes, 0);
			} else {
				Node node = nodes.get(i);
				String name = category != null && path.isEmpty() ? relative(node) : node.file.getName();
				row.bind(i, name, node.bytes, node.directory ? R.drawable.ic_folder_24 : R.drawable.ic_article_24);
			}
			return row;
		}

		private final class Row extends LinearLayout {
			private final ImageView icon;
			private final TextView name, amount, share;
			private final View fill;
			Row() {
				super(StorageActivity.this);
				Context c = getContext();
				setOrientation(VERTICAL);
				setPadding(0, 0, 0, dp(c, 6));
				MaterialCardView card = card(c);
				card.setStrokeWidth(0);
				card.setRadius(dp(c, 16));
				addView(card, MATCH_PARENT, WRAP_CONTENT);
				LinearLayout box = cardContent(c, card);
				box.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
				LinearLayout line = horizontal(c);
				box.addView(line, MATCH_PARENT, WRAP_CONTENT);
				icon = new ImageView(c);
				line.addView(icon, dp(c, 22), dp(c, 22));
				name = text(c, "", 15, COLOR_ON_SURFACE, Typeface.BOLD);
				if (nodes != null) {
					name.setMaxLines(2);
					name.setEllipsize(TextUtils.TruncateAt.END);
				}
				name.setPadding(dp(c, 10), 0, dp(c, 8), 0);
				line.addView(name, new LayoutParams(0, WRAP_CONTENT, 1));
				amount = text(c, "", 14, COLOR_ON_SURFACE, Typeface.BOLD);
				line.addView(amount);
				LinearLayout stats = horizontal(c);
				box.addView(stats, MATCH_PARENT, WRAP_CONTENT);
				LinearLayout track = horizontal(c);
				track.setBackgroundColor(COLOR_SURFACE_VARIANT);
				track.setWeightSum(1);
				stats.addView(track, new LayoutParams(0, dp(c, 4), 1));
				fill = new View(c);
				track.addView(fill, new LayoutParams(0, MATCH_PARENT));
				share = text(c, "", 12, COLOR_ON_SURFACE_VARIANT, Typeface.NORMAL);
				share.setPadding(dp(c, 10), 0, 0, 0);
				stats.addView(share);
			}

			void bind(int i, String title, long bytes, int drawable) {
				int color = StorageTreemap.color(i);
				if (drawable == 0) {
					android.graphics.drawable.GradientDrawable dot = new android.graphics.drawable.GradientDrawable();
					dot.setShape(android.graphics.drawable.GradientDrawable.OVAL);
					dot.setColor(color);
					icon.setPadding(dp(getContext(), 5), dp(getContext(), 5), dp(getContext(), 5), dp(getContext(), 5));
					icon.setImageDrawable(dot);
				} else icon.setImageDrawable(MaterialSymbols.drawable(getContext(), drawable, color, 22));
				name.setText(title);
				amount.setText(size(bytes));
				double fraction = total == 0 ? 0 : (double) bytes / total;
				share.setText(fraction > 0 && fraction < .001 ? "<" + percent.format(.001) : percent.format(fraction));
				fill.setBackgroundColor(color);
				LayoutParams params = (LayoutParams) fill.getLayoutParams();
				params.weight = (float) fraction;
				fill.setLayoutParams(params);
			}
		}
	}

	private String size(long bytes) { return Formatter.formatShortFileSize(this, bytes); }

	private static int labelFor(Kind kind) {
		return switch (kind) {
			case GAME -> R.string.storage_game;
			case IMPORTED -> R.string.storage_imported;
			case WORKSHOP -> R.string.storage_workshop;
			case SAVES -> R.string.storage_saves;
			case SNAPSHOTS -> R.string.storage_snapshots;
			case CLOUD -> R.string.storage_cloud;
			case COMPAT -> R.string.storage_compat;
			case DOWNLOADS -> R.string.storage_downloads;
			case LOGS -> R.string.storage_logs;
			case RECORDINGS -> R.string.storage_recordings;
			case RUNTIME -> R.string.storage_runtime;
			case SHADERS -> R.string.storage_shaders;
			case CACHE -> R.string.storage_cache;
			case OTHER -> R.string.storage_other;
		};
	}
}
