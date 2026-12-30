package com.godot.game.steam.auth;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/** Replaces only Android Keystore storage; the real store's expiry and compare-and-commit run. */
@Implements(value = SteamAuthStore.class, isInAndroidSdk = false)
public class SteamAuthPreferencesShadow {
	private static volatile boolean restoredKeysetMismatch;

	/** Simulates restored prefs encrypted by a Keystore key that no longer exists. */
	public static void setRestoredKeysetMismatch(boolean value) {
		restoredKeysetMismatch = value;
	}

	@Implementation
	protected static SharedPreferences prefs(Context context) {
		if (restoredKeysetMismatch) {
			File stored = new File(context.getApplicationInfo().dataDir, "shared_prefs/sts2_steam_auth.xml");
			if (stored.exists()) throw new SecurityException("synthetic restored keyset mismatch");
		}
		return context.getApplicationContext().getSharedPreferences("sts2_steam_auth", Context.MODE_PRIVATE);
	}
}
