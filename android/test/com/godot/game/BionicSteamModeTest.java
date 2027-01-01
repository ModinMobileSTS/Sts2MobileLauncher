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

import org.json.JSONArray;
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

import java.io.File;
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
	private static final boolean ARM = BuildConfig.RUNTIME_ABI.equals("arm64-v8a");
	private static final String FIRST = "76561198000000001";
	private static final String SECOND = "76561198000000002";
	private Context context;
	private SharedPreferences auth;
	private LaunchProfileManager profiles;
	private String profileId;

	@Before public void setup() throws Exception {
		context = RuntimeEnvironment.getApplication();
		auth = context.getSharedPreferences("sts2_steam_auth", Context.MODE_PRIVATE);
		profiles = new LaunchProfileManager(context);
		File game = profiles.getPayloadGameDir("game");
		write(game, ".payload_manifest.json", "{\"identity\":{\"version\":\"v1\"}}");
		write(game, "SlayTheSpire2.pck", "GDPCfixture");
		write(game, "data_sts2_windows_x86_64/sts2.dll", "fixture");
		File pack = new File(new CompatPackManager(context).getCompatPacksRootDir(), CompatPackReleaseTrust.PACK_ID);
		write(pack, "compat_manifest.json", new JSONObject().put("pack_id", pack.getName()).put("schema", 2)
			.put("bionic_steam_api", 1).put("targets", new JSONArray().put(new JSONObject()
				.put("target_id", "v1").put("version", "v1"))).toString());
		write(pack, "variants/v1/STS2Mobile.dll", "fixture");
		write(pack, "variants/v1/port_compat.pck", "GDPCfixture");
		profileId = profiles.createProfile("game", "First", "global", "global", true).id;
	}

	private static void write(File root, String path, String value) throws Exception {
		File file = new File(root, path);
		FileBrowserSupport.ensureDirectory(file.getParentFile());
		FileBrowserSupport.writeTextFile(file, value);
	}

	@After public void clear() {
		Dialog dialog = ShadowDialog.getLatestDialog();
		if (dialog != null) dialog.dismiss();
		auth.edit().clear().commit();
		context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE).edit().clear().commit();
	}

	@Test public void firstToggleOffersDownloadBeforeLoginAndCancelAllowsAnotherAttempt() throws Exception {
		org.junit.Assume.assumeTrue(ARM);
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
			assertNull(ExtraSettingsPreferences.getBionicSteamId(context, profileId));
		}
	}

	@Test public void cancellingConsentAndDisablingSteamLeaveTheSavedLocalPatchUntouched() throws Exception {
		org.junit.Assume.assumeTrue(ARM);
		GameSettingsActivity activity = Robolectric.buildActivity(GameSettingsActivity.class).get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		ExtraSettingsRepository settings = new ExtraSettingsRepository(context);
		settings.saveSetting(root -> root.put("lan_multiplayer_enabled", false));
		String before = settings.loadSettingsJson().toString();
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		assertFalse(systemSwitch(activity, settings).isChecked());
		Method prompt = GameSettingsActivity.class.getDeclaredMethod("showBionicSteamConsent", String.class, String.class);
		prompt.setAccessible(true);
		prompt.invoke(activity, profileId, BionicSteamMode.currentSteamId(context));
		AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
		assertTrue(((android.widget.TextView) dialog.findViewById(android.R.id.message)).getText().toString().contains(FIRST));
		dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
		shadowOf(Looper.getMainLooper()).idle();
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, profileId));

		BionicSteamMode.authorize(context, profileId, FIRST);
		assertEquals(before, settings.loadSettingsJson().toString());
		login(SECOND, token(SECOND, Long.MAX_VALUE));
		MaterialSwitch enabled = systemSwitch(activity, settings);
		assertTrue(enabled.isChecked());
		enabled.performClick();
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, profileId));
		assertEquals(before, settings.loadSettingsJson().toString());
	}

	@Test public void sharedSavesDoNotShareSteamModeAndLateConsentCannotEnableAnotherProfile() throws Exception {
		org.junit.Assume.assumeTrue(ARM);
		GameSettingsActivity activity = Robolectric.buildActivity(GameSettingsActivity.class).get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		ExtraSettingsRepository settings = new ExtraSettingsRepository(context);
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		String other = profiles.createProfile("game", "Second", "global", "global", true).id;
		assertEquals(R.string.bionic_steam_changed, assertThrows(BionicSteamMode.Failure.class,
			() -> BionicSteamMode.authorize(context, profileId, FIRST)).reason);
		assertFalse(systemSwitch(activity, settings).isChecked());
		BionicSteamMode.authorize(context, other, FIRST);
		assertTrue(systemSwitch(activity, settings).isChecked());
		profiles.selectProfile(profileId);
		assertFalse(systemSwitch(activity, settings).isChecked());
		BionicSteamMode.authorize(context, profileId, FIRST);
		systemSwitch(activity, settings).performClick();
		profiles.selectProfile(other);
		assertTrue(systemSwitch(activity, settings).isChecked());
		profiles.deleteProfile(other);
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, other));
		assertFalse(systemSwitch(activity, settings).isChecked());
	}

	@Test public void x64DoesNotOfferImportOrAuthorizeEvenWithAnArmApprovalAndLiveAccount() throws Exception {
		org.junit.Assume.assumeTrue(BuildConfig.RUNTIME_ABI.equals("x86_64"));
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		SharedPreferences prefs = context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE);
		String key = "bionic_steam_profile." + profileId;
		prefs.edit().putString(key, FIRST).commit();
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, profileId));
		assertEquals(R.string.bionic_steam_need_compat, assertThrows(BionicSteamMode.Failure.class,
			() -> BionicSteamMode.authorize(context, profileId, FIRST)).reason);
		GameSettingsActivity activity = Robolectric.buildActivity(GameSettingsActivity.class).get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		View card = systemCard(activity, new ExtraSettingsRepository(context));
		assertNull(findSwitch(card, activity.getString(R.string.bionic_steam_title)));
		ArrayList<View> matches = new ArrayList<>();
		card.findViewsWithText(matches, activity.getString(R.string.bionic_steam_import), View.FIND_VIEWS_WITH_TEXT);
		assertTrue(matches.isEmpty());
		card.findViewsWithText(matches, activity.getString(R.string.lan_multiplayer_enabled_switch), View.FIND_VIEWS_WITH_TEXT);
		assertFalse(matches.isEmpty());
		activity.requestImportBionicSteam();
		assertNull(shadowOf(activity).getNextStartedActivity());
		assertEquals(FIRST, auth.getString("steam_id_64", null));
		profiles.deleteProfile(profileId);
		assertFalse(prefs.contains(key));
	}

	@Test public void previousDeviceWideApprovalTransfersOnlyOnceToTheSelectedProfile() throws Exception {
		String other = profiles.createProfile("game", "Second", "global", "global", false).id;
		SharedPreferences prefs = context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE);
		prefs.edit().putString("bionic_steam_approved_steamid_v1", FIRST).commit();
		ExtraSettingsPreferences.migrateLegacySteamApproval(context);
		assertEquals(ARM ? FIRST : null, ExtraSettingsPreferences.getBionicSteamId(context, profileId));
		assertFalse(prefs.contains("bionic_steam_approved_steamid_v1"));
		if (!ARM) assertFalse(prefs.contains("bionic_steam_profile." + profileId));
		profiles.selectProfile(other);
		ExtraSettingsPreferences.migrateLegacySteamApproval(context);
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, other));
		assertFalse(profiles.buildSelectedLaunchContextJson().contains(FIRST));
	}

	@Test public void missingProfileCannotPassDeviceApprovalToItsReplacement() throws Exception {
		SharedPreferences prefs = context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE);
		prefs.edit().putString("bionic_steam_approved_steamid_v1", FIRST).commit();
		FileBrowserSupport.deleteRecursively(new File(profiles.getProfilesRootDir(), profileId));
		ExtraSettingsPreferences.migrateLegacySteamApproval(context);
		profiles.bootstrapIfNeeded();
		assertNotNull(profiles.getSelectedProfile());
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, profileId));
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, profiles.getSelectedProfileId()));
		assertFalse(prefs.contains("bionic_steam_approved_steamid_v1"));
	}

	@Test public void unsupportedProfileCannotBeArmedEvenWhenSteamCenterIsSignedIn() throws Exception {
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		new CompatPackManager(context).selectPack("", "", LaunchProfileManager.COMPAT_SELECTION_MANUAL);
		assertEquals(R.string.bionic_steam_need_compat, assertThrows(BionicSteamMode.Failure.class,
			() -> BionicSteamMode.authorize(context, profileId, FIRST)).reason);
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, profileId));
	}

	@Test public void anAccountSwapCannotApproveTheNewUserOrFallBackToLocal() throws Exception {
		org.junit.Assume.assumeTrue(ARM);
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		String displayed = BionicSteamMode.currentSteamId(context);
		login(SECOND, token(SECOND, Long.MAX_VALUE));
		assertEquals(R.string.bionic_steam_changed,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamMode.authorize(context, profileId, displayed)).reason);
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, profileId));
		BionicSteamMode.authorize(context, profileId, SECOND);
		String approved = ExtraSettingsPreferences.getBionicSteamId(context, profileId);
		assertEquals(SECOND, approved);
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		assertEquals(R.string.bionic_steam_changed,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamMode.requireAccount(context, approved)).reason);
		auth.edit().clear().commit();
		assertEquals(R.string.bionic_steam_need_login,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamMode.requireAccount(context, approved)).reason);
		assertEquals(approved, ExtraSettingsPreferences.getBionicSteamId(context, profileId));
	}

	@Test public void aFreshTokenForTheSameIdIsReadAtLaunchButMixedOrExpiredMaterialIsRejected() throws Exception {
		org.junit.Assume.assumeTrue(ARM);
		login(FIRST, token(FIRST, Long.MAX_VALUE));
		BionicSteamMode.authorize(context, profileId, FIRST);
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
		assertEquals(ARM ? Arrays.asList("--verbose", "--force-steam", "off", "--sts2-bionic-steam", "--", "user-arg")
			: Arrays.asList("--verbose", "--force-steam", "off", "--", "user-arg"), args);
		BionicSteamMode.appendPlatformArguments(args, false);
		assertEquals(Arrays.asList("--verbose", "--force-steam", "off", "--", "user-arg"), args);
	}

	@Test public void steamCannotStartAnEnetRoomFromFastMpBeforeTheMenuIsReady() {
		List<String> args = new ArrayList<>(Arrays.asList("--fastmp", "host", "-fastmp=load", "--verbose", "++", "--fastmp=client"));
		BionicSteamMode.appendPlatformArguments(args, true);
		assertEquals(ARM ? Arrays.asList("--verbose", "--force-steam", "off", "--sts2-bionic-steam", "++")
			: Arrays.asList("--fastmp", "host", "-fastmp=load", "--verbose", "--force-steam", "off", "++", "--fastmp=client"), args);
	}

	private void login(String id, String token) {
		auth.edit().putString("account_name", "synthetic-account").putString("steam_id_64", id)
			.putString("refresh_token", token).commit();
	}

	private static String token(String id, long expires) throws Exception {
		String body = new JSONObject().put("sub", id).put("exp", expires).toString();
		return "header." + Base64.getUrlEncoder().withoutPadding().encodeToString(body.getBytes(StandardCharsets.UTF_8)) + ".synthetic";
	}

	private static View systemCard(GameSettingsActivity activity, ExtraSettingsRepository settings) throws Exception {
		SettingsPage page = new SettingsPage(activity, settings, activity);
		Method build = SettingsPage.class.getDeclaredMethod("buildSystemCard", JSONObject.class);
		build.setAccessible(true);
		return (View) build.invoke(page, settings.loadSettingsJson());
	}

	private static MaterialSwitch systemSwitch(GameSettingsActivity activity, ExtraSettingsRepository settings) throws Exception {
		MaterialSwitch control = findSwitch(systemCard(activity, settings), activity.getString(R.string.bionic_steam_title));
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
