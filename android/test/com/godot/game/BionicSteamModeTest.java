package com.godot.game;

import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;

import androidx.appcompat.app.AlertDialog;

import com.godot.game.steam.auth.SteamAuthPreferencesShadow;
import com.google.android.material.materialswitch.MaterialSwitch;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = {AndroidLinuxTestShadow.class, SteamAuthPreferencesShadow.class},
	instrumentedPackages = "com.godot.game.steam.auth")
@LooperMode(LooperMode.Mode.PAUSED)
public class BionicSteamModeTest {
	private static final String FIRST = "76561198000000001";
	private static final String SECOND = "76561198000000002";
	private Context context;
	private SharedPreferences auth;

	@Before public void setup() {
		context = RuntimeEnvironment.getApplication();
		auth = context.getSharedPreferences("sts2_steam_auth", Context.MODE_PRIVATE);
	}

	@After public void clear() {
		Dialog dialog = ShadowDialog.getLatestDialog();
		if (dialog != null) dialog.dismiss();
		auth.edit().clear().commit();
		ExtraSettingsPreferences.setBionicSteamId(context, null);
	}

	@Test public void firstToggleOffersDownloadBeforeLoginAndCancelAllowsAnotherAttempt() throws Exception {
		GameSettingsActivity activity = Robolectric.buildActivity(GameSettingsActivity.class).get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		Field resumed = GameSettingsActivity.class.getDeclaredField("resumed");
		resumed.setAccessible(true);
		resumed.setBoolean(activity, true);
		MaterialSwitch control = systemSwitch(activity, new ExtraSettingsRepository(context));
		for (int attempt = 0; attempt < 2; attempt++) {
			if (attempt == 1) login(FIRST, token(FIRST, Long.MAX_VALUE));
			Dialog previous = ShadowDialog.getLatestDialog();
			control.performClick();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (ShadowDialog.getLatestDialog() == previous && System.nanoTime() < deadline) {
				shadowOf(Looper.getMainLooper()).idle();
				Thread.sleep(5);
			}
			AlertDialog prompt = (AlertDialog) ShadowDialog.getLatestDialog();
			assertNotSame(previous, prompt);
			assertTrue(prompt.isShowing());
			String message = ((android.widget.TextView) prompt.findViewById(android.R.id.message)).getText().toString();
			assertTrue(message.contains("downloads.gamenative.app"));
			assertFalse(message.contains(FIRST));
			assertEquals(activity.getString(R.string.compat_online_download), prompt.getButton(DialogInterface.BUTTON_POSITIVE).getText().toString());
			prompt.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
			shadowOf(Looper.getMainLooper()).idle();
			assertFalse(prompt.isShowing());
			assertFalse(control.isChecked());
			assertNull(ExtraSettingsPreferences.getBionicSteamId(context));
		}
	}

	@Test public void cancellingConsentAndDisablingSteamLeaveTheSavedLocalPatchUntouched() throws Exception {
		GameSettingsActivity activity = Robolectric.buildActivity(GameSettingsActivity.class).get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		ExtraSettingsRepository settings = new ExtraSettingsRepository(context);
		settings.saveSetting(root -> root.put("lan_multiplayer_enabled", false));
		String before = settings.loadSettingsJson().toString();
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		assertFalse(systemSwitch(activity, settings).isChecked());
		Method prompt = GameSettingsActivity.class.getDeclaredMethod("showBionicSteamConsent", String.class);
		prompt.setAccessible(true);
		prompt.invoke(activity, BionicSteamMode.currentSteamId(context));
		AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
		assertTrue(((android.widget.TextView) dialog.findViewById(android.R.id.message)).getText().toString().contains(FIRST));
		dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
		shadowOf(Looper.getMainLooper()).idle();
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context));

		BionicSteamMode.authorize(context, FIRST);
		assertEquals(before, settings.loadSettingsJson().toString());
		login(SECOND, token(SECOND, Long.MAX_VALUE));
		MaterialSwitch enabled = systemSwitch(activity, settings);
		assertTrue(enabled.isChecked());
		enabled.performClick();
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context));
		assertEquals(before, settings.loadSettingsJson().toString());
	}

	@Test public void anAccountSwapCannotApproveTheNewUserOrFallBackToLocal() throws Exception {
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		String displayed = BionicSteamMode.currentSteamId(context);
		login(SECOND, token(SECOND, Long.MAX_VALUE));
		assertEquals(R.string.bionic_steam_changed,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamMode.authorize(context, displayed)).reason);
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context));
		BionicSteamMode.authorize(context, SECOND);
		String approved = ExtraSettingsPreferences.getBionicSteamId(context);
		assertEquals(SECOND, approved);
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		assertEquals(R.string.bionic_steam_changed,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamMode.requireAccount(context, approved)).reason);
		auth.edit().clear().commit();
		assertEquals(R.string.bionic_steam_need_login,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamMode.requireAccount(context, approved)).reason);
		assertEquals(approved, ExtraSettingsPreferences.getBionicSteamId(context));
	}

	@Test public void aFreshTokenForTheSameIdIsReadAtLaunchButMixedOrExpiredMaterialIsRejected() throws Exception {
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		BionicSteamMode.authorize(context, FIRST);
		for (String invalid : new String[] {"", "private.bad-token.suffix", token(FIRST, 1), token(SECOND, Long.MAX_VALUE)}) {
			login(FIRST, invalid);
			BionicSteamMode.Failure error = assertThrows(BionicSteamMode.Failure.class,
				() -> BionicSteamMode.requireAccount(context, FIRST));
			assertEquals(context.getString(R.string.bionic_steam_need_login), error.getMessage());
		}
		String refreshed = token(FIRST, Long.MAX_VALUE - 1);
		login(FIRST, refreshed);
		assertEquals(refreshed, BionicSteamMode.requireAccount(context, FIRST).refreshToken);
		assertFalse(context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE).getAll().containsValue(refreshed));
	}

	@Test public void exportedArgumentsCannotSelectSteamOrTurnOnTheDesktopClient() {
		List<String> args = new ArrayList<>(Arrays.asList("--verbose", "-sts2-bionic-steam", "--sts2-bionic-steam=on",
			"sts2-bionic-steam", "---STS2-BIONIC-STEAM=1", "--force-steam", "on", "-force-steam=on", "--", "user-arg"));
		BionicSteamMode.appendPlatformArguments(args, false);
		assertEquals(Arrays.asList("--verbose", "--force-steam", "off", "--", "user-arg"), args);
		BionicSteamMode.appendPlatformArguments(args, true);
		assertEquals(Arrays.asList("--verbose", "--force-steam", "off", "--sts2-bionic-steam", "--", "user-arg"), args);
		BionicSteamMode.appendPlatformArguments(args, false);
		assertEquals(Arrays.asList("--verbose", "--force-steam", "off", "--", "user-arg"), args);
	}

	@Test public void steamCannotStartAnEnetRoomFromFastMpBeforeTheMenuIsReady() {
		List<String> args = new ArrayList<>(Arrays.asList("--fastmp", "host", "-fastmp=load", "--verbose", "++", "--fastmp=client"));
		BionicSteamMode.appendPlatformArguments(args, true);
		assertEquals(Arrays.asList("--verbose", "--force-steam", "off", "--sts2-bionic-steam", "++"), args);
	}

	private void login(String id, String token) {
		auth.edit().putString("account_name", "synthetic-account").putString("steam_id_64", id)
			.putString("refresh_token", token).commit();
	}

	private static String token(String id, long expires) throws Exception {
		String body = new JSONObject().put("sub", id).put("exp", expires).toString();
		return "header." + Base64.getUrlEncoder().withoutPadding().encodeToString(body.getBytes(StandardCharsets.UTF_8)) + ".synthetic";
	}

	private static MaterialSwitch systemSwitch(GameSettingsActivity activity, ExtraSettingsRepository settings) throws Exception {
		SettingsPage page = new SettingsPage(activity, settings, activity);
		Method build = SettingsPage.class.getDeclaredMethod("buildSystemCard", JSONObject.class);
		build.setAccessible(true);
		View card = (View) build.invoke(page, settings.loadSettingsJson());
		MaterialSwitch control = findSwitch(card, activity.getString(R.string.bionic_steam_title));
		assertNotNull(control);
		return control;
	}

	private static MaterialSwitch findSwitch(View view, String label) {
		if (view instanceof MaterialSwitch control && label.equals(control.getContentDescription())) return control;
		if (view instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); i++) {
				MaterialSwitch result = findSwitch(group.getChildAt(i), label);
				if (result != null) return result;
			}
		}
		return null;
	}
}
