package com.godot.game;

import android.content.Context;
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
			MaterialButton retry = actionButton(R.string.cloud_retry, R.drawable.ic_sync_24);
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
		MaterialButton compare = actionButton(R.string.cloud_compare, R.drawable.ic_compare_arrows_24);
		compare.setText(host.getString(R.string.cloud_compare, provider.label));
		compare.setOnClickListener(v -> compare(session));
		add(compare);
	}

	private MaterialButton actionButton(int label, int icon) {
		MaterialButton button = ExtraSettingsUi.outlineButton(host, label, icon);
		button.setSingleLine(false);
		button.setAllCaps(false);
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
			String message;
			if (result.error instanceof Sts2SteamCloudSyncManager.CloudConflictException conflict) {
				message = host.getString(R.string.steam_cloud_conflict_message, conflict.getConflictCount(), conflict.getConflictSummary(8));
			} else {
				WebDavSyncManager.CloudConflictException conflict = (WebDavSyncManager.CloudConflictException) result.error;
				message = host.getString(R.string.webdav_cloud_conflict_message, conflict.getConflictCount(), conflict.getConflictSummary(8));
			}
			LinearLayout body = ExtraSettingsUi.vertical(host);
			if (preview.previewFailure != null) body.addView(ExtraSettingsUi.body(host, R.string.cloud_no_preview));
			body.addView(ExtraSettingsUi.body(host, host.getString(R.string.cloud_differences, preview.localOnly, preview.remoteOnly, preview.different, preview.unverified)));
			body.addView(SavePreview.comparison(host, new String[] {host.getString(R.string.cloud_local), provider.label}, preview.local, preview.remote));
			ExtraSettingsUi.addSmallSpacing(body, ExtraSettingsUi.body(host, R.string.cloud_whole_scope));
			boolean steam = provider == Provider.STEAM;
			AlertDialog prompt = ExtraSettingsUi.scrollableDialog(host, message, body)
				.setTitle(steam ? R.string.steam_cloud_conflict_title : R.string.webdav_cloud_conflict_title)
				.setNegativeButton(android.R.string.cancel, null).create();
			choice(body, prompt, steam ? R.string.steam_cloud_conflict_keep_local : R.string.webdav_cloud_conflict_keep_local, Action.PUSH, preview);
			choice(body, prompt, steam ? R.string.steam_cloud_conflict_keep_cloud : R.string.webdav_cloud_conflict_keep_cloud, Action.PULL, preview);
			prompt.show();
		}

		private void choice(LinearLayout body, AlertDialog prompt, int label, Action action, Review preview) {
			MaterialButton button = ExtraSettingsUi.outlineButton(host, label, 0);
			button.setSingleLine(false);
			button.setOnClickListener(v -> {
				boolean steam = provider == Provider.STEAM;
				int message = action == Action.PUSH
					? (steam ? R.string.steam_cloud_force_push_confirm_message : R.string.webdav_cloud_force_push_confirm_message)
					: (steam ? R.string.steam_cloud_pull_confirm_message : R.string.webdav_cloud_pull_confirm_message);
				new MaterialAlertDialogBuilder(host).setTitle(label).setMessage(message)
					.setNegativeButton(android.R.string.cancel, null)
					.setPositiveButton(android.R.string.ok, (d, which) -> {
						prompt.dismiss();
						run(action, true, preview.key, preview);
					}).show();
			});
			ExtraSettingsUi.addSmallSpacing(body, button);
		}
	}
}
