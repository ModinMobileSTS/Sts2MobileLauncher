package com.godot.game.steam.auth;

import android.content.Context;

import androidx.annotation.WorkerThread;

import com.godot.game.R;
import com.godot.game.steam.cloud.Sts2SteamCloudClient;

import java.io.IOException;
import java.util.concurrent.CancellationException;

public final class SteamLoginCoordinator {
	private SteamLoginCoordinator() {
	}

	@WorkerThread
	public static String verifyRefreshToken(Context context) throws Exception {
		return verifyRefreshToken(context, null);
	}

	@WorkerThread
	public static String verifyRefreshToken(Context context, SteamAuthStore.AuthSnapshot expected) throws Exception {
		try (Sts2SteamCloudClient client = connect(context, expected)) {
			return client.getCurrentSteamId64();
		} catch (IOException error) {
			// Standalone callers only need our localized explanation, not a library exception chain.
			throw new IOException(error.getMessage());
		}
	}

	/** Opens one authenticated CM session. Cloud reuses this session; verification closes it immediately. */
	@WorkerThread
	public static Sts2SteamCloudClient connect(Context context, SteamAuthStore.AuthSnapshot expected) throws Exception {
		SteamAuthStore.SavedAuthMaterial material = SteamAuthStore.readAuthMaterial(context);
		if (material == null || !material.matches(expected)) {
			throw new IllegalStateException(context.getString(R.string.steam_health_check_again));
		}
		Sts2SteamCloudClient client = new Sts2SteamCloudClient(context);
		boolean authenticated = false;
		try {
			try {
				client.start();
				// Account changes while waiting for the CM must not send the old token.
				if (!material.matches(expected)) throw new CancellationException();
				client.logOnWithRefreshToken(material.accountName, material.refreshToken);
			} catch (InterruptedException | CancellationException cancelled) {
				throw cancelled;
			} catch (Exception failure) {
				SteamAuthStore.recordAccessFailure(context, material, failure);
				// CloudSyncQueue inspects typed causes; UI must never show a transport message.
				throw new IOException(context.getString(R.string.steam_health_unavailable_detail), failure);
			}
			String id = client.getCurrentSteamId64();
			if (id.isEmpty() || "0".equals(id) || (!material.steamId64.isEmpty() && !"0".equals(material.steamId64) && !material.steamId64.equals(id))) {
				IOException mismatch = new IOException(context.getString(R.string.steam_health_check_again));
				SteamAuthStore.recordAccessFailure(context, material, mismatch);
				throw mismatch;
			}
			if (!SteamAuthStore.recordSuccessfulConnect(context, material, id)) {
				throw new IOException(context.getString(R.string.steam_health_check_again));
			}
			authenticated = true;
			return client;
		} finally {
			if (!authenticated) client.close();
		}
	}
}
