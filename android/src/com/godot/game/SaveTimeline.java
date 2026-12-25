package com.godot.game;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.godot.game.LocalSaveSnapshotManager.EnabledMod;
import com.godot.game.LocalSaveSnapshotManager.Preview;
import com.godot.game.LocalSaveSnapshotManager.Snapshot;
import com.godot.game.LocalSaveSnapshotManager.Status;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Settings card and dialogs. Only view binding and formatting run on the UI thread. */
final class SaveTimeline {
	private final Context context;
	private final ExtraSettingsActions actions;
	private final LocalSaveSnapshotManager manager;
	private final Executor worker;
	private final Handler main = new Handler(Looper.getMainLooper());
	private final TextView summary;

	SaveTimeline(Context context, ExtraSettingsActions actions) {
		this(context, actions, task -> new Thread(task, "sts2-save-timeline").start());
	}

	SaveTimeline(Context context, ExtraSettingsActions actions, Executor worker) {
		this.context = context;
		this.actions = actions;
		this.worker = worker;
		manager = new LocalSaveSnapshotManager(context);
		summary = ExtraSettingsUi.body(context, R.string.save_timeline_loading);
	}

	View buildCard() {
		MaterialCardView card = ExtraSettingsUi.card(context);
		LinearLayout content = ExtraSettingsUi.cardContent(context, card);
		content.addView(ExtraSettingsUi.iconTitleRow(context, R.drawable.ic_ms_photo_camera_24, R.string.local_save_snapshot_title, R.string.save_timeline_subtitle, null));
		ExtraSettingsUi.addSmallSpacing(content, summary);
		MaterialButton create = ExtraSettingsUi.outlineButton(context, R.string.local_save_snapshot_create_now, R.drawable.ic_ms_photo_camera_24);
		MaterialButton open = ExtraSettingsUi.tonalButton(context, R.string.save_timeline_title, R.drawable.ic_download_24);
		create.setOnClickListener(v -> actions.runAsyncOperation(context.getString(R.string.status_busy_create_local_save_snapshot), () ->
			context.getString(R.string.status_local_save_snapshot_created, display(manager.createManualSnapshot()))));
		open.setOnClickListener(v -> showTimeline());
		ExtraSettingsUi.addResponsivePair(context, content, create, open);
		open.setEnabled(false);
		load(manager::getStatus, status -> {
			bindSummary(status);
			open.setEnabled(true);
		}, error -> {
			summary.setText(context.getString(R.string.error_operation_failed) + ": " + error);
			open.setEnabled(true);
		});
		return card;
	}

	private <T> void load(Callable<T> operation, Consumer<T> success, Consumer<Exception> failure) {
		worker.execute(() -> {
			try {
				T value = operation.call();
				main.post(() -> { if (summary.isAttachedToWindow()) success.accept(value); });
			} catch (Exception error) {
				main.post(() -> { if (summary.isAttachedToWindow()) failure.accept(error); });
			}
		});
	}

	private void bindSummary(Status status) {
		int protectedCount = 0;
		int unreadable = 0;
		String latest = null;
		for (Snapshot snapshot : status.snapshots) {
			if (snapshot.locked || snapshot.favorite) protectedCount++;
			if (snapshot.error != null) unreadable++;
			else if (latest == null) latest = display(snapshot);
		}
		summary.setText(context.getString(R.string.save_timeline_summary, status.snapshots.size(), protectedCount, unreadable,
			latest == null ? context.getString(R.string.local_save_snapshot_none) : latest));
	}

	private void showTimeline() {
		LinearLayout list = ExtraSettingsUi.vertical(context);
		AlertDialog dialog = ExtraSettingsUi.scrollableDialog(context, list)
			.setTitle(R.string.save_timeline_title)
			.setNegativeButton(android.R.string.cancel, null).show();
		refresh(dialog, list, manager::getStatus);
	}

	private void refresh(AlertDialog dialog, LinearLayout list, Callable<Status> operation) {
		list.removeAllViews();
		list.addView(ExtraSettingsUi.body(context, R.string.save_timeline_loading));
		load(operation, status -> {
			bindSummary(status);
			if (!dialog.isShowing()) return;
			list.removeAllViews();
			list.addView(ExtraSettingsUi.body(context, context.getString(R.string.save_timeline_retention, status.retentionLimit)));
			ExtraSettingsUi.addSmallSpacing(list, ExtraSettingsUi.caption(context, status.snapshotRoot.getAbsolutePath()));
			if (status.snapshots.isEmpty()) ExtraSettingsUi.addCardSpacing(list, ExtraSettingsUi.body(context, R.string.local_save_snapshot_no_snapshots));
			for (Snapshot snapshot : status.snapshots) {
				MaterialCardView card = ExtraSettingsUi.card(context);
				LinearLayout row = ExtraSettingsUi.cardContent(context, card);
				ExtraSettingsUi.addCardSpacing(list, card);
				if (snapshot.error != null) {
					warning(row, context.getString(R.string.save_timeline_unreadable, snapshot.id, snapshot.error));
					continue;
				}
				row.addView(ExtraSettingsUi.sectionTitle(context, display(snapshot)));
				String info = Formatter.formatFileSize(context, snapshot.sizeBytes);
				if (snapshot.favorite) info += " · " + context.getString(R.string.save_timeline_favorite);
				if (snapshot.locked) info += " · " + context.getString(R.string.save_timeline_locked);
				row.addView(ExtraSettingsUi.caption(context, info));
				row.addView(ExtraSettingsUi.body(context, environment(snapshot, false)));
				MaterialButton preview = ExtraSettingsUi.tonalButton(context, R.string.save_timeline_preview, 0);
				preview.setOnClickListener(v -> preview(dialog, snapshot));
				ExtraSettingsUi.addSmallSpacing(row, preview);
				if ("manual".equals(snapshot.reason)) {
					MaterialButton favorite = ExtraSettingsUi.outlineButton(context, snapshot.favorite ? R.string.save_timeline_unfavorite : R.string.save_timeline_favorite, 0);
					favorite.setOnClickListener(v -> changeProtection(dialog, list, snapshot, true));
					row.addView(favorite);
				}
				MaterialButton lock = ExtraSettingsUi.outlineButton(context, snapshot.locked ? R.string.save_timeline_unlock : R.string.save_timeline_lock, 0);
				lock.setOnClickListener(v -> changeProtection(dialog, list, snapshot, false));
				row.addView(lock);
			}
		}, error -> {
			if (!dialog.isShowing()) return;
			list.removeAllViews();
			warning(list, context.getString(R.string.error_operation_failed) + ": " + error);
		});
	}

	private void changeProtection(AlertDialog dialog, LinearLayout list, Snapshot snapshot, boolean favorite) {
		boolean remove = favorite ? snapshot.favorite : snapshot.locked;
		Runnable update = () -> refresh(dialog, list, () -> {
			if (favorite) manager.setFavorite(snapshot, !remove);
			else manager.setLocked(snapshot, !remove);
			return manager.getStatus();
		});
		if (!remove) {
			update.run();
			return;
		}
		int action = favorite ? R.string.save_timeline_unfavorite : R.string.save_timeline_unlock;
		new MaterialAlertDialogBuilder(context).setTitle(action)
			.setMessage(context.getString(R.string.save_timeline_unlock_confirm, display(snapshot)))
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(action, (d, which) -> update.run()).show();
	}

	private void preview(AlertDialog timeline, Snapshot selected) {
		AlertDialog progress = new MaterialAlertDialogBuilder(context).setMessage(R.string.save_timeline_checking)
			.setNegativeButton(android.R.string.cancel, null).show();
		load(() -> manager.preview(selected), result -> {
			if (!progress.isShowing()) return;
			progress.dismiss();
			showPreview(timeline, result);
		}, error -> {
			if (!progress.isShowing()) return;
			progress.dismiss();
			new MaterialAlertDialogBuilder(context).setTitle(R.string.error_operation_failed)
				.setMessage(context.getString(R.string.save_timeline_unreadable, selected.id, error.toString()))
				.setPositiveButton(android.R.string.ok, null).show();
		});
	}

	private void showPreview(AlertDialog timeline, Preview preview) {
		Snapshot snapshot = preview.snapshot();
		LinearLayout content = ExtraSettingsUi.vertical(context);
		content.addView(ExtraSettingsUi.sectionTitle(context, display(snapshot)));
		if (preview.archived().hasDamage()) warning(content, context.getString(R.string.save_timeline_damaged));
		if (preview.local().hasDamage()) warning(content, context.getString(R.string.save_timeline_local_damage));
		ExtraSettingsUi.addSmallSpacing(content, ExtraSettingsUi.body(context, R.string.save_timeline_environment));
		String[] labels = { context.getString(R.string.save_timeline_local), context.getString(R.string.save_timeline_snapshot) };
		ExtraSettingsUi.addSmallSpacing(content, SavePreview.comparison(context, labels, preview.local(), preview.archived()));
		ExtraSettingsUi.addSmallSpacing(content, ExtraSettingsUi.body(context, environment(snapshot, true)));
		MaterialAlertDialogBuilder builder = ExtraSettingsUi.scrollableDialog(context, content)
			.setTitle(R.string.save_timeline_preview).setNegativeButton(android.R.string.cancel, null);
		if (!preview.archived().hasDamage()) {
			builder.setPositiveButton(R.string.local_save_snapshot_restore, (d, which) -> confirmRestore(timeline, preview));
		}
		builder.show();
	}

	private void confirmRestore(AlertDialog timeline, Preview preview) {
		new MaterialAlertDialogBuilder(context)
			.setTitle(R.string.local_save_snapshot_restore_confirm_title)
			.setMessage(context.getString(R.string.local_save_snapshot_restore_confirm_message, display(preview.snapshot())))
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(android.R.string.ok, (dialog, which) -> {
				timeline.dismiss();
				actions.runAsyncOperation(context.getString(R.string.status_busy_restore_local_save_snapshot), () ->
					context.getString(R.string.status_local_save_snapshot_restored, display(manager.restorePreview(preview))));
			}).show();
	}

	private void warning(LinearLayout content, String value) {
		TextView warning = ExtraSettingsUi.body(context, value);
		warning.setTextColor(ExtraSettingsUi.COLOR_ERROR);
		ExtraSettingsUi.addSmallSpacing(content, warning);
	}

	private String environment(Snapshot snapshot, boolean detailed) {
		String unknown = context.getString(R.string.unknown);
		String game = context.getString(R.string.save_timeline_game, snapshot.gameVersion.isEmpty() ? unknown : snapshot.gameVersion);
		if (snapshot.enabledMods == null) return game + "\n" + context.getString(R.string.save_timeline_mods_unknown);
		StringBuilder result = new StringBuilder(game).append('\n').append(context.getString(R.string.save_timeline_mods, snapshot.enabledMods.size()));
		if (detailed) {
			for (EnabledMod mod : snapshot.enabledMods) {
				result.append("\n").append(mod.id()).append(" · ").append(mod.version().isEmpty() ? unknown : mod.version());
			}
		}
		return result.toString();
	}

	private String display(Snapshot snapshot) {
		String reason = switch (snapshot.reason) {
			case "before-launch" -> context.getString(R.string.local_save_snapshot_reason_before_launch);
			case "clean-exit" -> context.getString(R.string.local_save_snapshot_reason_clean_exit);
			case "before-restore" -> context.getString(R.string.local_save_snapshot_reason_before_restore);
			case "manual" -> context.getString(R.string.local_save_snapshot_reason_manual);
			case "" -> context.getString(R.string.local_save_snapshot_reason_snapshot);
			default -> snapshot.reason;
		};
		String time = snapshot.createdAtMs <= 0L ? context.getString(R.string.unknown) : new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date(snapshot.createdAtMs));
		return context.getString(R.string.local_save_snapshot_display, time, reason, snapshot.fileCount);
	}
}
