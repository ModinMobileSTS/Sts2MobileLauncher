package com.godot.game;

import android.content.Context;
import android.util.Base64;

import com.godot.game.steam.auth.SteamAuthStore;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Account opt-in and launch requirements. Neither preparation nor consent starts Steam. */
final class BionicSteamMode {
	static final boolean SUPPORTED = AndroidRuntimeEnvironment.IS_ARM64;
	private static final String GAME_OPTION = "sts2-bionic-steam";
	private static final String PLATFORM_OPTION = "force-steam";

	private BionicSteamMode() {}

	static final class Failure extends IOException {
		final int reason;

		Failure(Context context, int reason) {
			super(context.getString(reason));
			this.reason = reason;
		}
	}

	static void requireSupported(Context context) throws Failure {
		if (!SUPPORTED) throw new Failure(context, R.string.bionic_steam_need_compat);
	}

	static void appendPlatformArguments(List<String> args, boolean enabled) {
		// GodotApp is exported. Neither a direct intent nor a restored command line is consent.
		enabled = SUPPORTED && enabled;
		for (int i = args.size() - 1; i >= 0; i--) {
			String arg = args.get(i);
			if (arg == null) {
				args.remove(i);
				continue;
			}
			arg = arg.trim();
			// Match CommandLineHelper: TrimStart('-'), then split the key at '='.
			int start = 0;
			while (start < arg.length() && arg.charAt(start) == '-') start++;
			int equals = arg.indexOf('=', start);
			String option = arg.substring(start, equals < 0 ? arg.length() : equals).trim();
			if (PLATFORM_OPTION.equalsIgnoreCase(option)) {
				args.remove(i);
				if (equals < 0 && i < args.size() && ("on".equalsIgnoreCase(args.get(i)) || "off".equalsIgnoreCase(args.get(i)))) {
					args.remove(i);
				}
			} else if (GAME_OPTION.equalsIgnoreCase(option) || (enabled && "fastmp".equalsIgnoreCase(option))) {
				// fastmp can start ENet from inside the original menu's _Ready, before the Steam gates.
				args.remove(i);
				if (equals < 0 && i < args.size() && !args.get(i).startsWith("-") && !args.get(i).startsWith("+")) {
					args.remove(i);
				}
			}
		}
		// Do not let a caller move the launch mode into Godot's separate user-argument list.
		int at = 0;
		while (at < args.size() && !"--".equals(args.get(at)) && !"++".equals(args.get(at))) at++;
		args.add(at++, "--" + PLATFORM_OPTION);
		args.add(at++, "off");
		if (enabled) args.add(at, "--" + GAME_OPTION);
	}

	static void requireSelectedCompat(Context context) throws Failure {
		CompatPackManager manager = new CompatPackManager(context);
		LaunchProfileManager.GamePayload payload = new LaunchProfileManager(context).getSelectedPayload();
		requireCompatible(context, manager, manager.getSelectedPack(), payload != null && payload.ready ? payload.manifest : null);
	}

	static void requireCompatible(Context context, CompatPackManager manager, CompatPackManager.CompatPack pack,
			JSONObject payload) throws Failure {
		requireSupported(context);
		if (!BuildConfig.FLAVOR.equals("mono") || pack == null || !pack.supportsSteamMultiplayer()
				|| !manager.isPackCompatibleWithPayload(pack, payload)) {
			throw new Failure(context, R.string.bionic_steam_need_compat);
		}
	}

	private static SteamAuthStore.AuthSnapshot signedIn(Context context) throws Failure {
		requireSupported(context);
		SteamAuthStore.AuthSnapshot snapshot = SteamAuthStore.readSnapshot(context);
		if (snapshot.refreshTokenConfigured && !snapshot.accountName.isEmpty()) {
			try {
				long id = Long.parseLong(snapshot.steamId64);
				if (id > 0 && Long.toString(id).equals(snapshot.steamId64)) return snapshot;
			} catch (NumberFormatException invalidId) {
				// Never include the saved account or token in an error message.
			}
		}
		throw new Failure(context, R.string.bionic_steam_need_login);
	}

	static String currentSteamId(Context context) throws Failure {
		return signedIn(context).steamId64;
	}

	static void requireProfile(Context context, String profileId) throws Failure {
		if (profileId.isEmpty()) throw new Failure(context, R.string.launch_profiles_empty);
		if (!profileId.equals(new LaunchProfileManager(context).getSelectedProfileId())) {
			throw new Failure(context, R.string.bionic_steam_changed);
		}
		requireSelectedCompat(context);
	}

	static void authorize(Context context, String profileId, String displayedId) throws Failure {
		requireAccount(context, displayedId);
		requireProfile(context, profileId);
		ExtraSettingsPreferences.setBionicSteamId(context, profileId, displayedId);
	}

	static SteamAuthStore.SavedAuthMaterial requireAccount(Context context, String approvedId) throws Failure {
		if (approvedId == null || approvedId.isEmpty()) throw new Failure(context, R.string.bionic_steam_changed);
		SteamAuthStore.AuthSnapshot snapshot = signedIn(context);
		if (!approvedId.equals(snapshot.steamId64)) throw new Failure(context, R.string.bionic_steam_changed);
		SteamAuthStore.SavedAuthMaterial material = SteamAuthStore.readAuthMaterial(context);
		if (material == null || !snapshot.accountName.equals(material.accountName) || !matchesToken(material.refreshToken, approvedId)) {
			throw new Failure(context, R.string.bionic_steam_need_login);
		}
		return material;
	}

	// Reject stale or mixed account snapshots locally. Unverified claims never authenticate a user;
	// the Steam client must still log on and verify the live SteamID and app ownership.
	private static boolean matchesToken(String token, String id) {
		int first = token.indexOf('.');
		int last = token.lastIndexOf('.');
		if (first <= 0 || last <= first + 1 || last == token.length() - 1) return false;
		try {
			byte[] payload = Base64.decode(token.substring(first + 1, last), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
			JSONObject claims = new JSONObject(new String(payload, StandardCharsets.UTF_8));
			return id.equals(claims.optString("sub")) && claims.optLong("exp", 0) > System.currentTimeMillis() / 1000L;
		} catch (IllegalArgumentException | JSONException invalidToken) {
			return false;
		}
	}
}
