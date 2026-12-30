package com.godot.game.steam.auth;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;

import com.godot.game.AndroidLinuxTestShadow;
import com.godot.game.R;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;

import top.apricityx.workshop.steam.protocol.SteamAuthTransactionHandle;
import top.apricityx.workshop.steam.protocol.SteamAuthenticationException;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, application = Application.class,
	shadows = {SteamAuthHealthTest.Storage.class, AndroidLinuxTestShadow.class},
	instrumentedPackages = {"com.godot.game.steam.auth", "top.apricityx.workshop.steam.protocol"})
public class SteamAuthHealthTest {
	private Context context;
	private static boolean locked, failCommit;

	@Implements(value = SteamAuthStore.class, isInAndroidSdk = false)
	public static class Storage {
		@Implementation protected static SharedPreferences prefs(Context context) {
			if (locked) throw new SecurityException("synthetic private detail");
			SharedPreferences prefs = context.getSharedPreferences("sts2_steam_auth", Context.MODE_PRIVATE);
			if (!failCommit) return prefs;
			// Android publishes the new map before commit() reports a disk failure. Keep all
			// real reads and edits, failing only that return value to exercise rollback.
			return (SharedPreferences) Proxy.newProxyInstance(getLoader(), new Class<?>[]{SharedPreferences.class},
				(proxy, method, args) -> {
					Object result = method.invoke(prefs, args);
					if (!(result instanceof SharedPreferences.Editor editor)) return result;
					return Proxy.newProxyInstance(getLoader(), new Class<?>[]{SharedPreferences.Editor.class}, (wrapped, call, params) -> {
						Object value = call.invoke(editor, params);
						if (call.getName().equals("commit")) return false;
						return value == editor ? wrapped : value;
					});
				});
		}

		private static ClassLoader getLoader() { return Storage.class.getClassLoader(); }
	}

	@Before public void setUp() {
		context = RuntimeEnvironment.getApplication();
		reset();
	}

	@After public void reset() {
		locked = failCommit = false;
		SteamAuthStore.clear(context);
	}

	private SteamAuthTransactionHandle request(String generation) throws Exception {
		long now = System.currentTimeMillis();
		return SteamAuthTransactionHandle.fromJson(new JSONObject()
			.put("schemaVersion", 1).put("transactionId", generation).put("accountName", "test-account")
			.put("clientId", 1).put("requestIdBase64", "AQI=").put("steamId", 22).put("pollingIntervalMillis", 1000)
			.put("challenges", new JSONArray()).put("phase", "STARTED").put("createdAtEpochMillis", now)
			.put("expiresAtEpochMillis", now + 60_000).toString());
	}

	private SteamAuthStore.SavedAuthMaterial login(String generation) throws Exception {
		SteamAuthStore.savePendingAuthTransaction(context, request(generation));
		assertTrue(SteamAuthStore.recordAuthSuccessIfPendingMatches(context, generation, "test-account", "test-token", "guard", "22"));
		return SteamAuthStore.readAuthMaterial(context);
	}

	private SteamAuthStore.AuthSnapshot status() { return SteamAuthStore.readSnapshot(context); }

	@Test public void temporaryKeystoreErrorPreservesExistingCredentialsAndRequest() throws Exception {
		login("old");
		SteamAuthStore.savePendingAuthTransaction(context, request("pending"));
		SteamAuthTransactionHandle replacement = request("replacement");
		locked = true;
		SteamAuthStore.AuthSnapshot unavailable = status();
		assertTrue(unavailable.storageUnavailable);
		assertFalse(unavailable.canVerify());
		assertFalse(unavailable.needsLogin());
		assertEquals(context.getString(R.string.steam_health_storage), unavailable.statusLabel(context));
		assertNull(SteamAuthStore.readAuthMaterial(context));
		assertNull(SteamAuthStore.readPendingAuthTransaction(context));
		assertThrows(SteamAuthStore.StorageException.class, () -> SteamAuthStore.savePendingAuthTransaction(context, replacement));
		assertThrows(SteamAuthStore.StorageException.class, () -> SteamAuthStore.cancelPendingAuthTransaction(context, "pending"));
		assertThrows(SteamAuthStore.StorageException.class, () -> SteamAuthStore.recordAuthSuccessIfPendingMatches(
			context, "pending", "other", "new", "", "42"));
		SteamAuthStore.recordFailure(context, "login failed");
		locked = false;
		assertEquals("test-token", SteamAuthStore.readAuthMaterial(context).refreshToken);
		assertEquals("pending", SteamAuthStore.readPendingAuthTransaction(context).getTransactionId());
		assertFalse(status().storageUnavailable);
	}

	@Test public void failedDiskCommitCannotPublishPendingOrReplaceLiveAccount() throws Exception {
		SteamAuthStore.SavedAuthMaterial old = login("old");
		assertTrue(SteamAuthStore.recordSuccessfulConnect(context, old, "22"));
		SteamAuthTransactionHandle pending = request("pending");
		failCommit = true;
		assertThrows(SteamAuthStore.StorageException.class, () -> SteamAuthStore.savePendingAuthTransaction(context, pending));
		assertNull(SteamAuthStore.readPendingAuthTransaction(context));
		failCommit = false;
		SteamAuthStore.savePendingAuthTransaction(context, pending);
		failCommit = true;
		assertThrows(SteamAuthStore.StorageException.class, () -> SteamAuthStore.recordAuthSuccessIfPendingMatches(
			context, "pending", "other", "new", "", "42"));
		failCommit = false;
		assertEquals("test-token", SteamAuthStore.readAuthMaterial(context).refreshToken);
		assertEquals("22", SteamAuthStore.readAuthMaterial(context).steamId64);
		assertTrue(status().isVerified());
		assertTrue(SteamAuthStore.cancelPendingAuthTransaction(context, "pending"));
	}

	@Test public void tokenHealthIsIndependentOfLoginAttemptsAndRawTransportText() throws Exception {
		assertTrue(status().needsLogin());
		assertFalse(status().canVerify());
		SteamAuthStore.SavedAuthMaterial material = login("token");
		assertEquals(context.getString(R.string.steam_health_saved), status().statusLabel(context));
		assertFalse(status().isVerified());
		assertTrue(SteamAuthStore.recordSuccessfulConnect(context, material, "22"));
		SteamAuthStore.recordFailure(context, "another login failed");
		assertTrue(status().isVerified());
		assertTrue(status().lastSuccessfulConnectAtMs > 0);
		assertFalse(status().statusDetail(context).contains("test-token"));
		SteamAuthStore.recordAccessFailure(context, material, new IOException("Expired: test-token"));
		assertFalse(status().isVerified());
		assertFalse(status().needsLogin());
		assertEquals(context.getString(R.string.steam_health_unavailable), status().statusLabel(context));
		assertFalse(status().statusDetail(context).contains("test-token"));
		SteamAuthStore.recordAccessFailure(context, material, new SteamAuthenticationException(84, "throttled", null));
		assertFalse(status().needsLogin());
		SteamAuthStore.recordAccessFailure(context, material, new IOException(new SteamAuthenticationException(27, "denied", null)));
		assertTrue(status().needsLogin());
		assertTrue(status().canVerify());
		assertEquals(context.getString(R.string.steam_health_rejected), status().statusLabel(context));
		SteamAuthStore.recordAccessFailure(context, material, new IOException("offline"));
		assertTrue(status().needsLogin());
		assertTrue(SteamAuthStore.recordSuccessfulConnect(context, material, "22"));
		assertTrue(status().isVerified());
		assertEquals("another login failed", status().lastError);
	}

	@Test public void legacyTimestampAtLoginAndOldOrFutureChecksAreNotRecentVerification() throws Exception {
		login("old");
		SharedPreferences prefs = context.getSharedPreferences("sts2_steam_auth", Context.MODE_PRIVATE);
		prefs.edit().putLong("last_successful_connect_at_ms", status().lastAuthAtMs).putString("last_error", "raw cloud failure").commit();
		assertFalse(status().isVerified());
		assertEquals("", status().lastError);
		long now = System.currentTimeMillis();
		prefs.edit().putLong("last_auth_at_ms", now - TimeUnit.DAYS.toMillis(3))
			.putLong("last_successful_connect_at_ms", now - TimeUnit.DAYS.toMillis(2)).commit();
		assertFalse(status().isVerified());
		prefs.edit().putLong("last_successful_connect_at_ms", now + TimeUnit.HOURS.toMillis(1)).commit();
		assertFalse(status().isVerified());
		assertFalse(status().needsLogin());
	}

	@Test public void staleChecksCannotCrossSameAccountReloginOrLogout() throws Exception {
		SteamAuthStore.SavedAuthMaterial old = login("first");
		SteamAuthStore.AuthSnapshot before = status();
		SteamAuthStore.SavedAuthMaterial current = login("second"); // Even the token and account are the same.
		assertFalse(before.sameLogin(status()));
		assertFalse(SteamAuthStore.recordSuccessfulConnect(context, old, "22"));
		SteamAuthStore.recordAccessFailure(context, old, new SteamAuthenticationException(5, "denied", null));
		assertFalse(status().needsLogin());
		assertFalse(status().isVerified());
		assertFalse(SteamAuthStore.recordSuccessfulConnect(context, current, "99"));
		assertEquals("22", status().steamId64);
		assertTrue(SteamAuthStore.recordSuccessfulConnect(context, current, "22"));
		SteamAuthStore.clear(context);
		assertFalse(SteamAuthStore.recordSuccessfulConnect(context, current, "22"));
		SteamAuthStore.recordAccessFailure(context, current, new IOException("offline"));
		assertFalse(status().canVerify());
		assertEquals("", status().steamId64);
		assertEquals(0L, status().lastSuccessfulConnectAtMs);
	}

	@Test public void explicitResetRecoversWhenEncryptedStorageCannotBeOpened() throws Exception {
		login("old");
		locked = true;
		SteamAuthStore.AuthSnapshot unavailable = status();
		assertTrue(unavailable.storageUnavailable);
		assertFalse(unavailable.needsLogin());
		assertThrows(SteamAuthStore.StorageException.class, () -> SteamAuthStore.savePendingAuthTransaction(context, request("new")));
		// Explicit reset is the only path allowed to delete inaccessible encrypted prefs.
		SteamAuthStore.clear(context);
		locked = false;
		SteamAuthStore.AuthSnapshot recovered = status();
		assertFalse(recovered.storageUnavailable);
		assertTrue(recovered.needsLogin());
		assertNull(SteamAuthStore.readAuthMaterial(context));
		assertEquals("test-token", login("fresh").refreshToken);
	}
}
