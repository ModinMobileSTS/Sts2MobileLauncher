package com.godot.game;

import android.content.Context;
import android.content.SharedPreferences;

import com.godot.game.CloudSaveSession.Provider;
import com.godot.game.steam.auth.SteamAuthStore;
import com.godot.game.steam.cloud.Sts2SteamCloudSyncManager;
import com.godot.game.webdav.WebDavSyncManager;

import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import top.apricityx.workshop.steam.protocol.SteamAuthenticationException;

/** Coalesce failed actions by destination and direction. Never persist an approval, URL or credentials. */
final class CloudSyncQueue {
	enum Action {
		REFRESH(R.string.cloud_list), PULL(R.string.cloud_pull), PUSH(R.string.cloud_push);
		final int label;
		Action(int label) { this.label = label; }
	}

	enum Failure {
		NETWORK(R.string.cloud_network_error), TIMEOUT(R.string.cloud_timeout), AUTH(R.string.cloud_credentials),
		CONFLICT(R.string.cloud_conflicts), CHANGED(R.string.cloud_changed), UNVERIFIED(R.string.cloud_upload_unverified),
		OTHER(R.string.cloud_failed);
		final int label;
		Failure(int label) { this.label = label; }
		boolean transientNetwork() { return this == NETWORK || this == TIMEOUT; }

		static Failure classify(Throwable error) {
			for (int depth = 0; error != null && depth < 12; depth++, error = error.getCause()) {
				if (error instanceof Sts2SteamCloudSyncManager.CloudConflictException || error instanceof WebDavSyncManager.CloudConflictException) return CONFLICT;
				if (error instanceof CloudSaveSession.Changed) return CHANGED;
				if (error instanceof Sts2SteamCloudSyncManager.UnverifiedUpload) return UNVERIFIED;
				if (error instanceof SteamAuthenticationException auth) {
					if (SteamAuthStore.isTokenRejection(auth.getResultCode())) return AUTH;
					return switch (auth.getResultCode()) {
						case 16 -> TIMEOUT;
						case 3, 35, 38 -> NETWORK;
						default -> OTHER;
					};
				}
				String message = String.valueOf(error.getMessage()).toLowerCase(Locale.ROOT);
				if (message.contains("http 401") || message.contains("http 403") || message.contains("accessdenied")) return AUTH;
				if (error instanceof SocketTimeoutException || error instanceof TimeoutException || message.contains("timed out")) return TIMEOUT;
				if (error instanceof SocketException || error instanceof UnknownHostException || lostSession(message)
					|| message.contains("steam websocket cm") || message.contains("no websocket cm candidate")
					|| message.contains("no usable address") || message.contains("network is unreachable")
					|| message.contains("steam cloud http transfer failed")) return NETWORK;
				if (error instanceof CancellationException || error instanceof InterruptedException || error instanceof InterruptedIOException) return OTHER;
			}
			return OTHER;
		}

		static boolean reconnect(Throwable error) {
			for (int depth = 0; error != null && depth < 12; depth++, error = error.getCause()) {
				if (error instanceof CancellationException || error instanceof InterruptedException || error instanceof InterruptedIOException) return false;
				if (error instanceof SteamAuthenticationException auth) return classify(auth) == NETWORK;
				if (lostSession(String.valueOf(error.getMessage()).toLowerCase(Locale.ROOT))) return true;
			}
			return false;
		}

		private static boolean lostSession(String message) {
			return message.contains("steam disconnected") || message.contains("client or session is no longer active")
				|| message.contains("noconnection") || message.contains("connectfailed") || message.contains("remotedisconnect");
		}
	}

	interface Progress { void update(int percent, String message); }

	static final class Result {
		final CloudSaveSession session;
		final Action action;
		final String message;
		final Exception error;

		Result(CloudSaveSession session, Action action, String message, Exception error) {
			this.session = session;
			this.action = action;
			this.message = message;
			this.error = error;
		}
	}

	private final CloudSaveSession session;
	private final SharedPreferences prefs;
	private final String key;
	private static final String AUTO = "auto:";

	CloudSyncQueue(CloudSaveSession session) {
		this.session = session;
		prefs = prefs(session.context);
		key = session.queueKey + ":";
	}

	private static SharedPreferences prefs(Context context) {
		return context.getSharedPreferences("cloud_sync_queue", Context.MODE_PRIVATE);
	}

	static boolean hasAutomatic(Context context) {
		for (String key : prefs(context).getAll().keySet()) if (key.startsWith(AUTO)) return true;
		return false;
	}

	// A later play session (even one which crashes) must never inherit an earlier clean-exit trigger.
	static void cancelAutomatic(Context context) {
		SharedPreferences prefs = prefs(context);
		SharedPreferences.Editor edit = prefs.edit();
		for (String key : prefs.getAll().keySet()) if (key.startsWith(AUTO)) edit.remove(key);
		edit.apply();
	}

	Failure pending(Action action) {
		String code = prefs.getString(key + action, "");
		for (Failure failure : Failure.values()) if (failure.name().equals(code)) return failure;
		return null;
	}

	boolean automatic() { return session.autoUpload && prefs.contains(AUTO + key); }
	long lastSuccess(Action action) { return prefs.getLong(key + action + ":success", 0); }

	void dismiss(Action action) {
		SharedPreferences.Editor edit = prefs.edit().remove(key + action);
		if (action == Action.PUSH) edit.remove(AUTO + key);
		edit.apply();
	}

	void record(Action action, Failure failure, boolean cleanExit) {
		SharedPreferences.Editor edit = prefs.edit();
		if (action != Action.REFRESH) edit.remove(AUTO + key);
		if (failure == null) {
			edit.remove(key + action).putLong(key + action + ":success", System.currentTimeMillis());
			if (session.approval != null) {
				edit.remove(key + Action.PULL).remove(key + Action.PUSH).remove(AUTO + key);
			}
		} else {
			edit.putString(key + action, failure.name());
			if (cleanExit && session.autoUpload && action == Action.PUSH && failure.transientNetwork()
				&& !session.writeStarted && session.uploadRevision != null && pending(Action.PULL) == null) {
				edit.putString(AUTO + key, session.uploadRevision);
			}
		}
		edit.apply();
	}

	private boolean claim() {
		if (!automatic() || pending(Action.PULL) != null) return false;
		String revision = prefs.getString(AUTO + key, "");
		if (revision.isEmpty() || !prefs.edit().remove(AUTO + key).commit()) return false;
		session.expectedUpload = revision;
		return true;
	}

	static synchronized Result run(Context context, Provider provider, Action action, boolean force,
			CloudSaveSession.Review approval, String requiredKey, Progress progress) {
		CloudSaveSession session = new CloudSaveSession(context, provider);
		if (requiredKey != null && !requiredKey.equals(session.queueKey)) {
			return new Result(session, action, context.getString(R.string.cloud_changed), session.changed());
		}
		session.approval = approval;
		session.interactive = true;
		return new CloudSyncQueue(session).perform(action, force, false, progress);
	}

	private Result perform(Action action, boolean force, boolean cleanExit, Progress progress) {
		Context context = session.context;
		if (!session.configured) {
			String message = session.provider == Provider.STEAM ? session.steam.statusDetail(context) : context.getString(R.string.webdav_not_configured);
			return new Result(session, action, message, new IllegalStateException(message));
		}
		try {
			String result;
			if (session.provider == Provider.STEAM) {
				try {
					result = steam(action, force, progress);
				} catch (Exception error) {
					// Recover a lost authenticated CM session, not a rejected operation or a started batch.
					if (session.writeStarted || Thread.currentThread().isInterrupted() || !Failure.reconnect(error)) throw error;
					progress.update(-1, context.getString(R.string.cloud_reconnecting));
					session.requireCurrent();
					result = steam(action, force, progress);
				}
			} else {
				WebDavSyncManager dav = new WebDavSyncManager(session);
				result = switch (action) {
					case REFRESH -> dav.refreshManifest(progress::update);
					case PULL -> dav.pullAll(force, progress::update);
					case PUSH -> dav.pushLocalChanges(force, progress::update);
				};
			}
			record(action, null, false);
			return new Result(session, action, result, null);
		} catch (Exception failure) {
			Failure kind = Failure.classify(failure);
			record(action, kind, cleanExit);
			String reason = context.getString(kind.label);
			if (kind == Failure.OTHER && failure.getMessage() != null) reason = failure.getMessage();
			return new Result(session, action, session.provider.label + " · " + reason, failure);
		}
	}

	private String steam(Action action, boolean force, Progress progress) throws Exception {
		Sts2SteamCloudSyncManager steam = new Sts2SteamCloudSyncManager(session);
		return switch (action) {
			case REFRESH -> steam.refreshManifest(progress::update);
			case PULL -> steam.pullAll(force, progress::update);
			case PUSH -> steam.pushLocalChanges(force, progress::update);
		};
	}

	static synchronized List<Result> uploads(Context context, boolean retry, Progress progress) {
		List<Result> results = new ArrayList<>();
		for (Provider provider : Provider.values()) {
			CloudSaveSession session = new CloudSaveSession(context, provider);
			if (!session.autoUpload) continue;
			if (!session.configured && (session.steam == null || (!session.steam.canVerify() && !session.steam.storageUnavailable))) continue;
			CloudSyncQueue queue = new CloudSyncQueue(session);
			if (retry && !queue.claim()) continue;
			progress.update(-1, provider.label);
			results.add(queue.perform(Action.PUSH, false, !retry, progress));
		}
		return results;
	}
}
