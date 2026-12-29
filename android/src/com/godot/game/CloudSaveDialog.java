package com.godot.game;

import android.content.Context;
import android.graphics.Typeface;
import android.text.format.DateFormat;
import android.view.View;
import android.widget.LinearLayout;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.godot.game.CloudSaveSession.Provider;
import com.godot.game.CloudSaveSession.Review;
import com.godot.game.CloudSyncQueue.Action;
import com.godot.game.CloudSyncQueue.Result;
import com.godot.game.steam.cloud.Sts2SteamCloudSyncManager;
import com.godot.game.webdav.WebDavSyncManager;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.Date;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Local-first overview. Reading a remote preview is explicit, independent per provider, and never a pull. */
final class CloudSaveDialog {
	private final AppCompatActivity host;
	private final LinearLayout content;
	private final AlertDialog dialog;
	private final Map<Provider, CloudSaveSession> sessions = new EnumMap<>(Provider.class);
	private final Map<Provider, Review> reviews = new EnumMap<>(Provider.class);
	private final Map<Provider, String> failures = new EnumMap<>(Provider.class);
	private SavePreview local;
	private String localError;
	private String notice;
	private boolean working;

	static MaterialButton button(Context context) {
		MaterialButton button = ExtraSettingsUi.tonalButton(context, R.string.cloud_dashboard, R.drawable.ic_compare_arrows_24);
		button.setSingleLine(false);
		button.setOnClickListener(v -> new CloudSaveDialog((AppCompatActivity) context).show());
		return button;
	}

	CloudSaveDialog(AppCompatActivity host) {
		this.host = host;
		content = ExtraSettingsUi.vertical(host);
		dialog = ExtraSettingsUi.scrollableDialog(host, content).setTitle(R.string.cloud_dashboard)
			.setNegativeButton(android.R.string.cancel, null).create();
	}

	void show() {
		dialog.show();
		load();
	}

	private void load() {
		content.removeAllViews();
		content.addView(ExtraSettingsUi.body(host, R.string.cloud_reading));
		reviews.clear();
		failures.clear();
		new Thread(() -> {
			for (Provider provider : Provider.values()) sessions.put(provider, new CloudSaveSession(host, provider));
			try {
				local = SavePreview.local(sessions.get(Provider.STEAM).accountRoot);
				localError = null;
			} catch (Exception error) {
				local = null;
				localError = host.getString(R.string.cloud_failed);
			}
			host.runOnUiThread(this::render);
		}, "sts2-save-overview").start();
	}

	private void render() {
		if (!dialog.isShowing() || host.isDestroyed() || host.isFinishing()) return;
		if (!sessions.get(Provider.STEAM).steam.isCurrentLogin()) {
			load();
			return;
		}
		content.removeAllViews();
		if (notice != null) add(ExtraSettingsUi.body(host, notice));
		CloudSaveSession current = sessions.get(Provider.STEAM);
		add(ExtraSettingsUi.sectionTitle(host, host.getString(R.string.cloud_local) + " · " + current.profileId));
		add(ExtraSettingsUi.caption(host, current.accountRoot.getAbsolutePath()));
		if (localError != null) add(ExtraSettingsUi.body(host, localError));
		for (CloudSaveSession session : sessions.values()) providerCard(session);
		add(ExtraSettingsUi.caption(host, host.getString(R.string.cloud_compare_hint)));
		if (reviews.isEmpty()) {
			add(SavePreview.comparison(host, new String[] {host.getString(R.string.cloud_local)}, local));
		} else {
			String[] labels = new String[reviews.size() + 1];
			SavePreview[] saves = new SavePreview[labels.length];
			labels[0] = host.getString(R.string.cloud_local);
			saves[0] = local;
			int index = 1;
			for (Map.Entry<Provider, Review> entry : reviews.entrySet()) {
				labels[index] = entry.getKey().label;
				saves[index++] = entry.getValue().remote;
			}
			add(SavePreview.comparison(host, labels, saves));
		}
	}

	private void add(View view) { ExtraSettingsUi.addSmallSpacing(content, view); }

	private void providerCard(CloudSaveSession session) {
		Provider provider = session.provider;
		boolean steam = provider == Provider.STEAM;
		add(ExtraSettingsUi.sectionTitle(host, provider.label));
		if (!session.configured) {
			add(ExtraSettingsUi.body(host, steam && (session.steam.canVerify() || session.steam.storageUnavailable)
				? session.steam.statusDetail(host)
				: host.getString(steam ? R.string.steam_not_logged_in : R.string.webdav_not_configured)));
			return;
		}
		CloudSyncQueue queue = new CloudSyncQueue(session);
		StringBuilder last = new StringBuilder();
		for (Action action : Action.values()) {
			long time = queue.lastSuccess(action);
			if (time > 0) {
				if (last.length() > 0) last.append('\n');
				last.append(host.getString(action.label)).append(" · ").append(timestamp(time));
			}
		}
		add(ExtraSettingsUi.caption(host, last.length() == 0 ? host.getString(R.string.cloud_no_success) : last.toString()));
		for (Action action : Action.values()) {
			CloudSyncQueue.Failure pending = queue.pending(action);
			if (pending == null) continue;
			String operation = host.getString(action.label);
			add(ExtraSettingsUi.body(host, host.getString(R.string.cloud_pending, operation, host.getString(pending.label))));
			if (action == Action.PUSH && queue.automatic()) add(ExtraSettingsUi.caption(host, host.getString(R.string.cloud_auto_retry)));
			MaterialButton retry = actionButton(host, R.string.cloud_retry, R.drawable.ic_sync_24);
			retry.setOnClickListener(v -> new MaterialAlertDialogBuilder(host)
				.setTitle(provider.label + " · " + operation).setMessage(R.string.cloud_retry_hint)
				.setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton(R.string.cloud_retry, (d, which) -> retry(session, action)).show());
			add(retry);
			MaterialButton clear = ExtraSettingsUi.textButton(host, host.getString(R.string.cloud_dismiss), 0);
			clear.setMinHeight(ExtraSettingsUi.dp(host, 48));
			clear.setOnClickListener(v -> { queue.dismiss(action); render(); });
			add(clear);
		}
		if (failures.containsKey(provider)) add(ExtraSettingsUi.body(host, failures.get(provider)));
		Review shown = reviews.get(provider);
		if (shown != null) {
			int differences = shown.localOnly + shown.remoteOnly + shown.different + shown.unverified;
			String summary = differences == 0 ? host.getString(R.string.cloud_same, shown.count)
				: host.getString(R.string.cloud_differences, shown.localOnly, shown.remoteOnly, shown.different, shown.unverified);
			add(ExtraSettingsUi.body(host, summary));
		}
		MaterialButton compare = actionButton(host, R.string.cloud_compare, R.drawable.ic_compare_arrows_24);
		compare.setText(host.getString(R.string.cloud_compare, provider.label));
		compare.setOnClickListener(v -> compare(session));
		add(compare);
	}

	private static MaterialButton actionButton(Context host, int label, int icon) {
		MaterialButton button = ExtraSettingsUi.outlineButton(host, label, icon);
		button.setSingleLine(false);
		button.setAllCaps(false);
		button.setMinHeight(ExtraSettingsUi.dp(host, 48));
		button.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
		return button;
	}

	private String timestamp(long time) {
		Date date = new Date(time);
		return DateFormat.getDateFormat(host).format(date) + " " + DateFormat.getTimeFormat(host).format(date);
	}

	private void compare(CloudSaveSession session) {
		if (working) return;
		working = true;
		Provider provider = session.provider;
		SteamOperationProgressDialog progress = new SteamOperationProgressDialog(host, provider.label, host.getString(R.string.cloud_reading));
		progress.show();
		progress.setProgress(-1, host.getString(R.string.cloud_reading));
		new Thread(() -> {
			try {
				session.requireCurrent();
				Review preview = provider == Provider.STEAM ? new Sts2SteamCloudSyncManager(session).preview()
					: new WebDavSyncManager(session).preview();
				session.requireCurrent();
				host.runOnUiThread(() -> {
					local = preview.local;
					localError = null;
					failures.remove(provider);
					reviews.entrySet().removeIf(entry -> !entry.getValue().localRevision.equals(preview.localRevision));
					reviews.put(provider, preview);
				});
			} catch (Exception failure) {
				CloudSaveSession latest = provider == Provider.STEAM ? new CloudSaveSession(host, provider) : session;
				host.runOnUiThread(() -> {
					sessions.put(provider, latest);
					reviews.remove(provider);
					failures.put(provider, host.getString(CloudSyncQueue.Failure.classify(failure).label));
				});
			} finally {
				host.runOnUiThread(() -> { working = false; progress.dismiss(); render(); });
			}
		}, "sts2-compare-cloud").start();
	}

	private void retry(CloudSaveSession session, Action action) {
		if (working) return;
		new Operation(host, session.provider, value -> working = value, result -> {
			notice = result.message;
			if (dialog.isShowing()) load();
		}).run(action, false, session.queueKey, null);
	}

	static void launchFailure(AppCompatActivity host, Result result, Runnable openCenter, Runnable launchLocal) {
		LinearLayout body = ExtraSettingsUi.vertical(host);
		int inset = ExtraSettingsUi.dp(host, 12);
		body.setPadding(inset, 0, inset, 0);
		body.addView(ExtraSettingsUi.body(host, result.message));
		AlertDialog dialog = ExtraSettingsUi.scrollableDialog(host, body)
			.setTitle(result.action == Action.PUSH ? R.string.cloud_upload_failed : R.string.cloud_download_failed)
			.setNegativeButton(android.R.string.cancel, null).create();
		int center = result.session.provider == Provider.STEAM ? R.string.steam_cloud_open_center : R.string.webdav_open_center;
		MaterialButton manage = actionButton(host, center, R.drawable.ic_cloud_sync_24);
		manage.setOnClickListener(v -> { dialog.dismiss(); openCenter.run(); });
		ExtraSettingsUi.addCardSpacing(body, manage);
		MaterialButton local = actionButton(host, R.string.cloud_launch_local, R.drawable.ic_arrow_forward_24);
		local.setOnClickListener(v -> { dialog.dismiss(); launchLocal.run(); });
		ExtraSettingsUi.addSmallSpacing(body, local);
		dialog.show();
	}

	/** One consent flow shared by the two centers, launch-time sync and the queue. */
	static final class Operation {
		private final AppCompatActivity host;
		private final Provider provider;
		private final Consumer<Boolean> busy;
		private final Consumer<Result> finished;
		Runnable before;

		Operation(AppCompatActivity host, Provider provider, Consumer<Boolean> busy, Consumer<Result> finished) {
			this.host = host;
			this.provider = provider;
			this.busy = busy;
			this.finished = finished;
		}

		void run(Action action, boolean force) { run(action, force, null, null); }

		private void run(Action action, boolean force, String requiredKey, Review approval) {
			busy.accept(true);
			SteamOperationProgressDialog dialog = new SteamOperationProgressDialog(host, provider.label, host.getString(action.label));
			dialog.show();
			new Thread(() -> {
				if (before != null) before.run();
				Result result = CloudSyncQueue.run(host, provider, action, force, approval, requiredKey,
					(percent, message) -> host.runOnUiThread(() -> dialog.setProgress(percent, message)));
				host.runOnUiThread(() -> {
					dialog.dismiss();
					if (host.isFinishing() || host.isDestroyed()) return;
					busy.accept(false);
					if (result.session.conflict != null) conflict(result);
					else finished.accept(result);
				});
			}, "sts2-cloud-sync").start();
		}

		private void conflict(Result result) {
			Review preview = result.session.conflict;
			List<String> paths = result.error instanceof Sts2SteamCloudSyncManager.CloudConflictException conflict
				? conflict.getConflicts() : ((WebDavSyncManager.CloudConflictException) result.error).getConflicts();
			LinearLayout body = ExtraSettingsUi.vertical(host);
			if ((preview.local != null && preview.local.hasDamage()) || (preview.remote != null && preview.remote.hasDamage())) {
				body.addView(ExtraSettingsUi.text(host, R.string.cloud_damage_warning, 14, ExtraSettingsUi.COLOR_ERROR, Typeface.BOLD));
			} else if (preview.previewFailure != null || preview.unverified > 0) {
				body.addView(ExtraSettingsUi.text(host, R.string.cloud_no_preview, 14, ExtraSettingsUi.COLOR_WARNING, Typeface.NORMAL));
			}
			ExtraSettingsUi.addSmallSpacing(body, SavePreview.conflictSummary(host, paths, preview.local, preview.remote, provider.label));
			boolean steam = provider == Provider.STEAM;
			String details = host.getString(R.string.cloud_conflict_details, paths.size());
			AlertDialog prompt = ExtraSettingsUi.scrollableDialog(host, body)
				.setTitle(steam ? R.string.steam_cloud_conflict_title : R.string.webdav_cloud_conflict_title)
				.setNegativeButton(android.R.string.cancel, null).create();
			choice(body, prompt, steam ? R.string.steam_cloud_conflict_keep_local : R.string.webdav_cloud_conflict_keep_local, Action.PUSH, preview);
			choice(body, prompt, steam ? R.string.steam_cloud_conflict_keep_cloud : R.string.webdav_cloud_conflict_keep_cloud, Action.PULL, preview);
			MaterialButton expand = ExtraSettingsUi.textButton(host, details, R.drawable.ic_compare_arrows_24);
			expand.setMinHeight(ExtraSettingsUi.dp(host, 48));
			expand.setSingleLine(false);
			expand.setOnClickListener(v -> {
				LinearLayout full = ExtraSettingsUi.vertical(host);
				full.addView(ExtraSettingsUi.body(host, host.getString(R.string.cloud_differences,
					preview.localOnly, preview.remoteOnly, preview.different, preview.unverified)));
				ExtraSettingsUi.addSmallSpacing(full, ExtraSettingsUi.caption(host, String.join("\n", paths)));
				ExtraSettingsUi.addCardSpacing(full, SavePreview.comparison(host,
					new String[] {host.getString(R.string.cloud_local), provider.label}, preview.local, preview.remote));
				ExtraSettingsUi.scrollableDialog(host, full).setTitle(details).setPositiveButton(android.R.string.ok, null).show();
			});
			body.addView(expand);
			prompt.show();
		}

		private void choice(LinearLayout body, AlertDialog prompt, int label, Action action, Review preview) {
			boolean upload = action == Action.PUSH;
			MaterialButton button = actionButton(host, label, upload ? R.drawable.ic_upload_file_24 : R.drawable.ic_download_24);
			button.setOnClickListener(v -> {
				new MaterialAlertDialogBuilder(host).setTitle(label)
					.setMessage(upload ? R.string.cloud_confirm_upload : R.string.cloud_confirm_download)
					.setNegativeButton(android.R.string.cancel, null)
					.setPositiveButton(action.label, (d, which) -> {
						prompt.dismiss();
						run(action, true, preview.key, preview);
					}).show();
			});
			ExtraSettingsUi.addSmallSpacing(body, button);
		}
	}
}
