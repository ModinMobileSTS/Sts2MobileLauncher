package com.godot.game.steam.auth;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;

import com.godot.game.R;

import java.text.DateFormat;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

import top.apricityx.workshop.steam.protocol.SteamAuthTransactionHandle;
import top.apricityx.workshop.steam.protocol.SteamAuthenticationException;

@SuppressLint("ApplySharedPref") // Auth transaction generation changes require synchronous commits.
public final class SteamAuthStore {
	private static final String TAG = "Sts2SteamAuth";
	private static final String PREFS_NAME = "sts2_steam_auth";
	private static final String KEY_ACCOUNT_NAME = "account_name";
	private static final String KEY_STEAM_ID_64 = "steam_id_64";
	private static final String KEY_REFRESH_TOKEN = "refresh_token";
	private static final String KEY_GUARD_DATA = "guard_data";
	private static final String KEY_LAST_AUTH_AT_MS = "last_auth_at_ms";
	private static final String KEY_LAST_SUCCESS_AT_MS = "last_successful_connect_at_ms";
	private static final String KEY_LAST_MANIFEST_AT_MS = "last_manifest_at_ms";
	private static final String KEY_LAST_PULL_AT_MS = "last_pull_at_ms";
	private static final String KEY_LAST_PUSH_AT_MS = "last_push_at_ms";
	// Do not display the old last_error: it also contained raw network and cloud errors.
	private static final String KEY_LAST_LOGIN_ERROR = "last_login_error";
	private static final String KEY_ACCESS = "token_check";
	private static final String VERIFIED = "verified";
	private static final String UNAVAILABLE = "unavailable";
	private static final String REJECTED = "rejected";
	private static final long RECENT_MS = TimeUnit.HOURS.toMillis(24);
	private static final String KEY_PENDING_AUTH_TRANSACTION = "pending_auth_transaction";
	private static final String KEY_COMPLETED_AUTH_TRANSACTION = "completed_auth_transaction";
	private static final Object LOCK = new Object();
	// Includes logout and same-account relogin within one millisecond. Never send this to disk or UI.
	private static volatile long loginVersion;

	private SteamAuthStore() {
	}

	public static SavedAuthMaterial readAuthMaterial(Context context) {
		return readSafely(context, prefs -> {
			String account = trim(prefs.getString(KEY_ACCOUNT_NAME, ""));
			String token = trim(prefs.getString(KEY_REFRESH_TOKEN, ""));
			if (account.isEmpty() || token.isEmpty()) {
				return null;
			}
			return new SavedAuthMaterial(account, token, trim(prefs.getString(KEY_GUARD_DATA, "")),
				trim(prefs.getString(KEY_STEAM_ID_64, "")), optionalLong(prefs, KEY_LAST_AUTH_AT_MS));
		});
	}

	public static AuthSnapshot readSnapshot(Context context) {
		AuthSnapshot snapshot = readSafely(context, AuthSnapshot::new);
		return snapshot == null ? new AuthSnapshot(null) : snapshot;
	}

	/**
	 * Atomically commits tokens only if the pending generation still matches. A late poll from a
	 * cancelled/replaced login therefore cannot overwrite the active account.
	 */
	public static boolean recordAuthSuccessIfPendingMatches(Context context, String transactionId, String accountName, String refreshToken, String guardData, String steamId64) {
		return withStorage(context, prefs -> {
			SteamAuthTransactionHandle current = parsePendingTransaction(prefs, false);
			if (current == null || !current.getTransactionId().equals(trim(transactionId))) return false;
			if (trim(accountName).isEmpty() || trim(refreshToken).isEmpty()) {
				throw new IllegalArgumentException("Missing Steam credentials.");
			}
			// A new token is stored, not yet verified by a refresh-token logon. Never carry
			// another account's verification, sync timestamps or error into this generation.
			Map<String, ?> previous = prefs.getAll();
			SharedPreferences.Editor update = prefs.edit()
				.putString(KEY_ACCOUNT_NAME, trim(accountName))
				.putString(KEY_REFRESH_TOKEN, trim(refreshToken))
				.putString(KEY_GUARD_DATA, trim(guardData))
				.putString(KEY_STEAM_ID_64, trim(steamId64))
				.putLong(KEY_LAST_AUTH_AT_MS, System.currentTimeMillis())
				.putString(KEY_COMPLETED_AUTH_TRANSACTION, current.getTransactionId())
				.remove(KEY_PENDING_AUTH_TRANSACTION).remove(KEY_ACCESS).remove(KEY_LAST_SUCCESS_AT_MS)
				.remove(KEY_LAST_LOGIN_ERROR).remove("last_error")
				.remove(KEY_LAST_MANIFEST_AT_MS).remove(KEY_LAST_PULL_AT_MS).remove(KEY_LAST_PUSH_AT_MS);
			commit(update, () -> {
				SharedPreferences.Editor restore = prefs.edit();
				for (String key : new String[] { KEY_ACCOUNT_NAME, KEY_REFRESH_TOKEN, KEY_GUARD_DATA, KEY_STEAM_ID_64,
					KEY_LAST_AUTH_AT_MS, KEY_COMPLETED_AUTH_TRANSACTION, KEY_PENDING_AUTH_TRANSACTION, KEY_ACCESS,
					KEY_LAST_SUCCESS_AT_MS, KEY_LAST_LOGIN_ERROR, KEY_LAST_MANIFEST_AT_MS, KEY_LAST_PULL_AT_MS, KEY_LAST_PUSH_AT_MS }) {
					Object value = previous.get(key);
					if (value instanceof String text) restore.putString(key, text);
					else if (value instanceof Long millis) restore.putLong(key, millis);
					else restore.remove(key);
				}
				restore.apply();
			});
			loginVersion++;
			return true;
		});
	}

	/** An expired handle is removed but returned once so the UI can explain the expiry. */
	public static SteamAuthTransactionHandle readPendingAuthTransaction(Context context) {
		return readSafely(context, prefs -> parsePendingTransaction(prefs, true));
	}

	public static void savePendingAuthTransaction(Context context, SteamAuthTransactionHandle handle) {
		if (handle == null || handle.isExpired()) throw new IllegalArgumentException("A valid Steam login request is required.");
		withStorage(context, prefs -> replacePending(prefs, handle.toJson()));
	}

	public static boolean updatePendingAuthTransaction(Context context, SteamAuthTransactionHandle handle) {
		if (handle == null || handle.isExpired()) return false;
		return withStorage(context, prefs -> {
			SteamAuthTransactionHandle current = parsePendingTransaction(prefs, false);
			return current != null && current.getTransactionId().equals(handle.getTransactionId())
				&& replacePending(prefs, handle.toJson());
		});
	}

	public static void clearPendingAuthTransaction(Context context) {
		withStorage(context, prefs -> replacePending(prefs, null));
	}

	public static boolean clearPendingAuthTransaction(Context context, String transactionId) {
		return withStorage(context, prefs -> {
			SteamAuthTransactionHandle current = parsePendingTransaction(prefs, false);
			return current != null && current.getTransactionId().equals(trim(transactionId)) && replacePending(prefs, null);
		});
	}

	/** An earlier reader may already have removed an expired handle. Only a newer login or a commit wins. */
	public static boolean cancelPendingAuthTransaction(Context context, String transactionId) {
		return withStorage(context, prefs -> {
			String expected = trim(transactionId);
			if (expected.equals(prefs.getString(KEY_COMPLETED_AUTH_TRANSACTION, ""))) return false;
			SteamAuthTransactionHandle current = parsePendingTransaction(prefs, true);
			return (current == null || current.getTransactionId().equals(expected)) && replacePending(prefs, null);
		});
	}

	public static boolean recordSuccessfulConnect(Context context, SavedAuthMaterial material, String steamId64) {
		String id = trim(steamId64);
		if (id.isEmpty() || "0".equals(id)) return false;
		return Boolean.TRUE.equals(readSafely(context, prefs -> {
			if (!material.matches(prefs)) return false;
			String storedId = trim(prefs.getString(KEY_STEAM_ID_64, ""));
			if (!storedId.isEmpty() && !"0".equals(storedId) && !storedId.equals(id)) return false;
			prefs.edit().putString(KEY_STEAM_ID_64, id).putString(KEY_ACCESS, VERIFIED)
				.putLong(KEY_LAST_SUCCESS_AT_MS, System.currentTimeMillis()).apply();
			return true;
		}));
	}

	/** Only call for an attempt to connect with the saved token, never for a cloud/file operation. */
	public static void recordAccessFailure(Context context, SavedAuthMaterial material, Throwable error) {
		if (error instanceof InterruptedException || error instanceof CancellationException) return;
		boolean rejected = false;
		for (int depth = 0; error != null && depth < 12; depth++, error = error.getCause()) {
			if (error instanceof SteamAuthenticationException auth) {
				rejected = isTokenRejection(auth.getResultCode());
				break;
			}
		}
		String failure = rejected ? REJECTED : UNAVAILABLE;
		readSafely(context, prefs -> {
			if (material.matches(prefs) && !REJECTED.equals(prefs.getString(KEY_ACCESS, ""))) {
				prefs.edit().putString(KEY_ACCESS, failure).apply();
			}
			return null;
		});
	}

	public static boolean isTokenRejection(int result) {
		// InvalidPassword, AccessDenied, Revoked, Expired, RequirePasswordReEntry, CachedCredentialInvalid.
		return result == 5 || result == 15 || result == 26 || result == 27 || result == 77 || result == 126;
	}

	public static void recordManifestSuccess(Context context, AuthSnapshot expected) {
		recordSync(context, expected, KEY_LAST_MANIFEST_AT_MS);
	}

	public static void recordPullSuccess(Context context, AuthSnapshot expected) {
		recordSync(context, expected, KEY_LAST_PULL_AT_MS);
	}

	public static void recordPushSuccess(Context context, AuthSnapshot expected) {
		recordSync(context, expected, KEY_LAST_PUSH_AT_MS);
	}

	private static void recordSync(Context context, AuthSnapshot expected, String key) {
		readSafely(context, prefs -> {
			if (expected.isCurrentLogin() && expected.accountName.equals(trim(prefs.getString(KEY_ACCOUNT_NAME, "")))
				&& expected.lastAuthAtMs == optionalLong(prefs, KEY_LAST_AUTH_AT_MS)) {
				prefs.edit().putLong(key, System.currentTimeMillis()).apply();
			}
			return null;
		});
	}

	/** Localized, safe error from a new login attempt. Not evidence against the existing token. */
	public static void recordFailure(Context context, String error) {
		readSafely(context, prefs -> {
			prefs.edit().putString(KEY_LAST_LOGIN_ERROR, trim(error)).apply();
			return null;
		});
	}

	/** Explicit logout and full-data restore both invalidate the current encrypted auth generation. */
	public static void clear(Context context) {
		synchronized (LOCK) {
			try {
				if (!prefs(context).edit().clear().commit()) throw new StorageException();
			} catch (Exception inaccessible) {
				try {
					if (!context.getApplicationContext().deleteSharedPreferences(PREFS_NAME)) throw new StorageException();
				} catch (RuntimeException failure) {
					throw new StorageException();
				}
			}
			loginVersion++;
		}
	}

	private static SteamAuthTransactionHandle parsePendingTransaction(SharedPreferences prefs, boolean returnExpiredOnce) {
		String encoded = trim(prefs.getString(KEY_PENDING_AUTH_TRANSACTION, ""));
		if (encoded.isEmpty()) return null;
		SteamAuthTransactionHandle handle;
		try {
			handle = SteamAuthTransactionHandle.fromJson(encoded);
		} catch (IllegalArgumentException malformed) {
			replacePending(prefs, null);
			return null;
		}
		if (!handle.isExpired()) return handle;
		replacePending(prefs, null);
		return returnExpiredOnce ? handle : null;
	}

	private static boolean replacePending(SharedPreferences prefs, String encoded) {
		String previous = prefs.getString(KEY_PENDING_AUTH_TRANSACTION, null);
		if (encoded == null && previous == null) return true;
		commit(pendingEditor(prefs, encoded), () -> pendingEditor(prefs, previous).apply());
		return true;
	}

	private static SharedPreferences.Editor pendingEditor(SharedPreferences prefs, String value) {
		return value == null ? prefs.edit().remove(KEY_PENDING_AUTH_TRANSACTION)
			: prefs.edit().putString(KEY_PENDING_AUTH_TRANSACTION, value);
	}

	// SharedPreferences updates its in-memory map even when its synchronous disk write fails.
	// Restore that map under the same lock, before any reader can use uncommitted credentials.
	private static void commit(SharedPreferences.Editor editor, Runnable rollback) {
		boolean committed = false;
		try {
			committed = editor.commit();
			if (!committed) throw new StorageException();
		} finally {
			if (!committed) rollback.run();
		}
	}

	private static SharedPreferences prefs(Context context) throws Exception {
		Context app = context.getApplicationContext();
		MasterKey masterKey = new MasterKey.Builder(app)
			.setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
			.build();
		return EncryptedSharedPreferences.create(
			app,
			PREFS_NAME,
			masterKey,
			EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
			EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
		);
	}

	private static <T> T withStorage(Context context, Reader<T> operation) {
		synchronized (LOCK) {
			try {
				return operation.read(prefs(context));
			} catch (Exception failure) {
				throw new StorageException();
			}
		}
	}

	private static <T> T readSafely(Context context, Reader<T> reader) {
		try {
			return withStorage(context, reader);
		} catch (StorageException unavailable) {
			Log.w(TAG, "Encrypted Steam storage unavailable.");
			return null;
		}
	}

	private static long optionalLong(SharedPreferences prefs, String key) {
		return prefs.contains(key) ? Math.max(0L, prefs.getLong(key, 0L)) : 0L;
	}

	private static String trim(String value) {
		return value == null ? "" : value.trim();
	}

	private interface Reader<T> { T read(SharedPreferences prefs) throws Exception; }

	public static final class StorageException extends IllegalStateException {
		private StorageException() {
			super("Encrypted Steam storage unavailable.");
		}
	}

	public static final class SavedAuthMaterial {
		public final String accountName;
		public final String refreshToken;
		public final String guardData;
		public final String steamId64;
		private final long version = loginVersion;
		private final long authAt;

		private SavedAuthMaterial(String accountName, String refreshToken, String guardData, String steamId64, long authAt) {
			this.accountName = accountName;
			this.refreshToken = refreshToken;
			this.guardData = guardData;
			this.steamId64 = steamId64;
			this.authAt = authAt;
		}

		boolean matches(AuthSnapshot expected) {
			return version == loginVersion && (expected == null || (version == expected.version
				&& accountName.equals(expected.accountName) && authAt == expected.lastAuthAtMs));
		}

		private boolean matches(SharedPreferences prefs) {
			return version == loginVersion && authAt == optionalLong(prefs, KEY_LAST_AUTH_AT_MS)
				&& accountName.equals(trim(prefs.getString(KEY_ACCOUNT_NAME, "")))
				&& refreshToken.equals(trim(prefs.getString(KEY_REFRESH_TOKEN, "")));
		}
	}

	public static final class AuthSnapshot {
		public final String accountName;
		public final boolean refreshTokenConfigured;
		public final boolean guardDataConfigured;
		public final String steamId64;
		public final long lastAuthAtMs;
		public final long lastSuccessfulConnectAtMs;
		public final long lastManifestAtMs;
		public final long lastPullAtMs;
		public final long lastPushAtMs;
		public final String lastError;
		public final boolean storageUnavailable;
		private final String access;
		private final long version = loginVersion;

		private AuthSnapshot(SharedPreferences prefs) {
			storageUnavailable = prefs == null;
			accountName = storageUnavailable ? "" : trim(prefs.getString(KEY_ACCOUNT_NAME, ""));
			refreshTokenConfigured = !storageUnavailable && !trim(prefs.getString(KEY_REFRESH_TOKEN, "")).isEmpty();
			guardDataConfigured = !storageUnavailable && !trim(prefs.getString(KEY_GUARD_DATA, "")).isEmpty();
			steamId64 = storageUnavailable ? "" : trim(prefs.getString(KEY_STEAM_ID_64, ""));
			lastAuthAtMs = storageUnavailable ? 0 : optionalLong(prefs, KEY_LAST_AUTH_AT_MS);
			lastSuccessfulConnectAtMs = storageUnavailable ? 0 : optionalLong(prefs, KEY_LAST_SUCCESS_AT_MS);
			lastManifestAtMs = storageUnavailable ? 0 : optionalLong(prefs, KEY_LAST_MANIFEST_AT_MS);
			lastPullAtMs = storageUnavailable ? 0 : optionalLong(prefs, KEY_LAST_PULL_AT_MS);
			lastPushAtMs = storageUnavailable ? 0 : optionalLong(prefs, KEY_LAST_PUSH_AT_MS);
			lastError = storageUnavailable ? "" : trim(prefs.getString(KEY_LAST_LOGIN_ERROR, ""));
			// Old builds stamped lastSuccessfulConnectAtMs = lastAuthAtMs when merely saving a token.
			access = storageUnavailable ? "" : prefs.getString(KEY_ACCESS, lastSuccessfulConnectAtMs > lastAuthAtMs ? VERIFIED : "");
		}

		public boolean isCurrentLogin() {
			return version == loginVersion;
		}

		public boolean sameLogin(AuthSnapshot other) {
			return other != null && isCurrentLogin() && !storageUnavailable && !other.storageUnavailable && version == other.version
				&& lastAuthAtMs == other.lastAuthAtMs && accountName.equals(other.accountName)
				&& refreshTokenConfigured == other.refreshTokenConfigured;
		}

		public boolean canVerify() {
			return refreshTokenConfigured && !accountName.isEmpty();
		}

		public boolean needsLogin() {
			return !storageUnavailable && (!canVerify() || REJECTED.equals(access));
		}

		public boolean isVerified() {
			if (!canVerify() || !VERIFIED.equals(access) || lastSuccessfulConnectAtMs <= 0) return false;
			long age = System.currentTimeMillis() - lastSuccessfulConnectAtMs;
			return age >= 0 && age < RECENT_MS;
		}

		public String statusLabel(Context context) {
			if (storageUnavailable) return context.getString(R.string.steam_health_storage);
			if (!canVerify()) return context.getString(R.string.steam_not_logged_in);
			if (REJECTED.equals(access)) return context.getString(R.string.steam_health_rejected);
			if (UNAVAILABLE.equals(access)) return context.getString(R.string.steam_health_unavailable);
			return context.getString(isVerified() ? R.string.steam_health_verified : R.string.steam_health_saved);
		}

		public String statusDetail(Context context) {
			if (storageUnavailable) return context.getString(R.string.steam_health_storage_detail);
			if (!canVerify()) return context.getString(R.string.steam_health_signed_out_detail);
			if (REJECTED.equals(access)) return context.getString(R.string.steam_health_rejected_detail);
			if (UNAVAILABLE.equals(access)) return context.getString(R.string.steam_health_unavailable_detail);
			if (!isVerified()) return context.getString(R.string.steam_health_saved_detail);
			String time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(lastSuccessfulConnectAtMs));
			return context.getString(R.string.steam_health_verified_detail, time);
		}
	}
}
