package com.godot.game;

import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.godot.game.steam.auth.SteamAuthPreferencesShadow;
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
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class CompatLaunchReadinessTest {
	private Context context;
	private LaunchProfileManager profiles;
	private CompatPackManager packs;
	private ExtraSettingsRepository settings;
	private File selectedPack;
	private File stagedDll;
	private File stagedOverlay;

	@Before public void setup() throws Exception {
		context = RuntimeEnvironment.getApplication();
		profiles = new LaunchProfileManager(context);
		File game = profiles.getPayloadGameDir("fixture-payload");
		JSONObject release = new JSONObject().put("version", "fixture-version");
		put(new File(game, "SlayTheSpire2.pck"), "GDPCsynthetic-game");
		put(new File(game, "release_info.json"), release.toString());
		put(new File(game, ".payload_manifest.json"), new JSONObject()
			.put("identity", new JSONObject().put("release_info", release)).toString());
		put(new File(game, "data_sts2_windows_x86_64/sts2.dll"), "synthetic-game-assembly");
		put(new File(game, "data_sts2_windows_x86_64/sts2.deps.json"), "{}");
		put(new File(game, "data_sts2_windows_x86_64/sts2.runtimeconfig.json"), "{}");
		selectedPack = pack("fixture-selected", "Selected fixture pack");
		pack("fixture-working", "Working fixture pack");
		profiles.createProfile("fixture-payload", "Fixture", "global", "global", "fixture-selected", "", LaunchProfileManager.COMPAT_SELECTION_MANUAL, true);
		settings = new ExtraSettingsRepository(context);
		settings.saveSetting(json -> json.put(ExtraSettingsRepository.KEY_ANDROID_COMPAT_PACK_ENABLED, true));
		packs = new CompatPackManager(context);
		stagedDll = new File(AndroidRuntimeEnvironment.publishDir(context), "STS2Mobile.dll");
		stagedOverlay = new File(context.getFilesDir(), "port_compat.pck");
		put(stagedDll, "old-compat");
		put(stagedOverlay, "old-overlay");
		put(new File(stagedDll.getParentFile(), "sts2.dll"), "already-prepared-game");
	}

	@After public void closeDialogs() {
		Dialog dialog = ShadowDialog.getLatestDialog();
		if (dialog != null) dialog.dismiss();
	}

	@Test public void eitherMissingArtifactStopsPreparationBeforePartialStaging() throws Exception {
		for (String artifact : new String[] {"STS2Mobile.dll", "port_compat.pck"}) {
			File missing = new File(selectedPack, artifact);
			byte[] original = Files.readAllBytes(missing.toPath());
			Files.delete(missing.toPath());
			try {
				assertThrows(IOException.class,
					() -> new GameLaunchPreparationManager(context).prepareAssembliesAndOverlay());
				assertEquals("old-compat", text(stagedDll));
				assertEquals("old-overlay", text(stagedOverlay));
			} finally {
				Files.write(missing.toPath(), original);
			}
		}
	}

	@Test public void incompleteSelectionOffersRecommendationWithoutRebindingProfile() throws Exception {
		Files.delete(new File(selectedPack, "port_compat.pck").toPath());
		GameSettingsActivity activity = Robolectric.buildActivity(GameSettingsActivity.class).get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		set(activity, "repository", settings);
		set(activity, "payloadManager", new PayloadManager(context));
		set(activity, "compatPackManager", packs);
		set(activity, "launchProfileManager", profiles);
		set(activity, "bundledCompatPackBootstrapFinished", true);
		activity.launchGame();
		Dialog dialog = ShadowDialog.getLatestDialog();
		assertTrue("Incomplete artifacts must use the missing-dependency flow, not mismatch override", dialog instanceof BottomSheetDialog);
		assertTrue(containsText(dialog.getWindow().getDecorView(), "Working fixture pack"));
		assertEquals("fixture-selected", profiles.getSelectedCompatPackId());
		assertNull(shadowOf(activity).getNextStartedActivity());
	}

	@Test public void finalEngineCheckRejectsIncompleteBoundPack() throws Exception {
		Files.delete(new File(selectedPack, "port_compat.pck").toPath());
		assertThrows(IOException.class, () -> new GameLaunchPreparationManager(context).verifyPreparedFiles());
		assertEquals("old-compat", text(stagedDll));
		assertEquals("old-overlay", text(stagedOverlay));
	}

	@Test public void handoffCannotBeReplayedOrUsedForAnotherProfileSharingTheModRoot() throws Exception {
		GameLaunchPreparationManager prep = new GameLaunchPreparationManager(context);
		GameLaunchPreparationManager host = new GameLaunchPreparationManager(context);
		File root = settings.getModsRootDir();
		prep.prepareForLaunch();
		Intent game = prep.preparedIntent(new Intent(context, GodotApp.class));
		assertNull(host.takePreparedLaunch(new Intent().putExtra("launch_prepared", true)));
		assertEquals(root, host.takePreparedLaunch(game).modsRoot());
		assertNull(host.takePreparedLaunch(game));

		prep.prepareForLaunch();
		Intent previousProfile = prep.preparedIntent(new Intent(context, GodotApp.class));
		profiles.createProfile("fixture-payload", "Other", "global", "global", "fixture-working", "", LaunchProfileManager.COMPAT_SELECTION_MANUAL, true);
		assertEquals(root, settings.getModsRootDir());
		assertNull(host.takePreparedLaunch(previousProfile));
	}

	@Test public void startupTimingsFollowThePreparedProfileAndRespectLoggingOff() throws Exception {
		GameLaunchPreparationManager prep = new GameLaunchPreparationManager(context);
		try {
			settings.saveLogLevel("info");
			prep.prepareForLaunch();
			var log = prep.takePreparedLaunch(prep.preparedIntent(new Intent())).log();
			AndroidLaunchLog.configureNative(log);
			File file = new File(profiles.getSelectedLogsRootDir(), "android-launch.log");
			assertEquals(file.getAbsolutePath(), android.system.Os.getenv("STS2_LAUNCH_LOG"));
			String original = text(file);
			settings.saveLogLevel("off");
			prep.prepareForLaunch();
			AndroidLaunchLog.configureNative(prep.takePreparedLaunch(prep.preparedIntent(new Intent())).log());
			assertEquals("", android.system.Os.getenv("STS2_LAUNCH_LOG"));
			assertEquals(original, text(file));
		} finally {
			AndroidLinuxTestShadow.environment.remove("STS2_LAUNCH_LOG");
		}
	}

	@Test public void finalGateRejectsChangedCapturePolicyButReadsLiveHostOptions() throws Exception {
		var prep = new GameLaunchPreparationManager(context);
		settings.saveLogLevel("info");
		prep.prepareForLaunch();
		var launch = prep.takePreparedLaunch(prep.preparedIntent(new Intent()));
		settings.saveLogLevel("off");
		assertThrows(IOException.class, () -> prep.verifyPreparedFiles(launch));

		prep.prepareForLaunch();
		var quiet = prep.takePreparedLaunch(prep.preparedIntent(new Intent()));
		settings.saveSetting(json -> json.put(ExtraSettingsRepository.KEY_SCREEN_ROTATION_MODE, "portrait")
			.put(ExtraSettingsRepository.KEY_DISPLAY_REFRESH_RATE_MODE, "60hz")
			.put(ExtraSettingsRepository.KEY_FLOATING_MOUSE_ENABLED, true)
			.put("audio_compatibility_mode", true));
		GameHostSettings live = prep.verifyPreparedFiles(quiet);
		assertFalse(live.loggingEnabled());
		assertNull(quiet.log());
		assertEquals("portrait", live.rotation());
		assertEquals("60hz", live.refreshRate());
		assertTrue(live.audioCompatibility());
		assertTrue(live.floatingMouse());
		assertEquals(profiles.getSelectedGameDir(), quiet.gameDir());
		assertEquals(profiles.getSelectedLogsRootDir(), quiet.logsDir());
		settings.saveSetting(json -> json.put(ExtraSettingsRepository.KEY_ANDROID_COMPAT_PACK_ENABLED, false));
		assertThrows(IOException.class, () -> prep.verifyPreparedFiles(quiet));
		assertTrue(stagedDll.isFile());
		assertTrue(stagedOverlay.isFile());
	}

	@Test public void launchDiagnosticsAreBoundedToOneEnabledPreparation() throws Exception {
		var prep = new GameLaunchPreparationManager(context);
		settings.saveLogLevel("info");
		long initial = diagnosticSummaries();
		prep.prepareForLaunch();
		var launch = prep.takePreparedLaunch(prep.preparedIntent(new Intent()));
		prep.verifyPreparedFiles(launch);
		assertEquals(initial + 1, diagnosticSummaries());
		settings.saveLogLevel("off");
		prep.prepareForLaunch();
		assertEquals(initial + 1, diagnosticSummaries());
	}

	private static long diagnosticSummaries() {
		return org.robolectric.shadows.ShadowLog.getLogsForTag("Sts2LaunchPrep").stream()
			.filter(line -> line.msg.startsWith("DIAG publish_snapshot ")).count();
	}

	@Test public void runtimePreferenceChangeInvalidatesTicketForSameProfileAndPayload() throws Exception {
		var preparation = new GameLaunchPreparationManager(context);
		preparation.prepareForLaunch();
		Intent intent = preparation.preparedIntent(new Intent(context, GodotApp.class));
		var p = profiles.getSelectedProfile();
		profiles.updateProfile(p.id, p.payloadId, p.displayName, p.saveMode, p.modsMode, p.compatPackId, p.compatTargetId, null, !p.useMono);
		assertNull(new GameLaunchPreparationManager(context).takePreparedLaunch(intent));
	}

	@Test public void steamOnAnotherProfileDoesNotBlockLocalPreparationWithTheSameModsAndSaves() throws Exception {
		String local = profiles.getSelectedProfileId();
		String steam = profiles.createProfile("fixture-payload", "Steam", "global", "global", "fixture-working", "",
			LaunchProfileManager.COMPAT_SELECTION_MANUAL, true).id;
		// A profile approved on an earlier ARM installation can survive an APK replacement.
		context.getSharedPreferences("sts2_extra_settings", Context.MODE_PRIVATE).edit()
			.putString("bionic_steam_profile." + steam, "12345").commit();
		profiles.selectProfile(local);
		GameLaunchPreparationManager prep = new GameLaunchPreparationManager(context);
		prep.prepareForLaunch();
		Intent intent = prep.preparedIntent(new Intent(context, GodotApp.class));
		assertNull(prep.takePreparedLaunch(intent).steamId());
		profiles.selectProfile(steam);
		if (BuildConfig.RUNTIME_ABI.equals("arm64-v8a")) {
			assertEquals(R.string.bionic_steam_need_compat, assertThrows(BionicSteamMode.Failure.class, prep::prepareForLaunch).reason);
		} else {
			prep.prepareForLaunch();
			var launch = prep.takePreparedLaunch(prep.preparedIntent(new Intent()));
			assertNull(launch.steamId());
			assertTrue(prep.verifyPreparedFiles(launch).compatEnabled());
		}
	}

	@Test public void localTicketCannotStartSteamAfterModeChanged() throws Exception {
		GameLaunchPreparationManager preparation = new GameLaunchPreparationManager(context);
		preparation.prepareForLaunch();
		Intent local = preparation.preparedIntent(new Intent(context, GodotApp.class));
		try {
			ExtraSettingsPreferences.setBionicSteamId(context, profiles.getSelectedProfileId(), "12345");
			var launch = new GameLaunchPreparationManager(context).takePreparedLaunch(local);
			if (BuildConfig.RUNTIME_ABI.equals("arm64-v8a")) assertNull(launch);
			else assertNull(launch.steamId());
		} finally {
			ExtraSettingsPreferences.setBionicSteamId(context, profiles.getSelectedProfileId(), null);
		}
	}

	@Test
	@Config(shadows = {AndroidLinuxTestShadow.class, SteamAuthPreferencesShadow.class}, instrumentedPackages = "com.godot.game.steam.auth")
	public void steamRequiresEnabledMatchingFullPackAndIntegerRootCapabilityBeforeLogin() throws Exception {
		org.junit.Assume.assumeTrue(BuildConfig.RUNTIME_ABI.equals("arm64-v8a"));
		GameLaunchPreparationManager preparation = new GameLaunchPreparationManager(context);
		ExtraSettingsPreferences.setBionicSteamId(context, profiles.getSelectedProfileId(), "12345");
		try {
			assertEquals(R.string.bionic_steam_need_compat,
				assertThrows(BionicSteamMode.Failure.class, preparation::verifyPreparedFiles).reason);
			File manifest = new File(selectedPack, "compat_manifest.json");
			JSONObject target = new JSONObject().put("target_id", "fixture").put("version", "fixture-version")
				.put("bionic_steam_api", 1);
			JSONObject family = new JSONObject().put("pack_id", "fixture-selected").put("schema", 2)
				.put("compat_version", "fixture-2").put("targets", new JSONArray().put(target));
			put(manifest, family.toString());
			put(new File(selectedPack, "variants/fixture/STS2Mobile.dll"), "fixture");
			put(new File(selectedPack, "variants/fixture/port_compat.pck"), "GDPCfixture");
			packs.selectPack("fixture-selected", "fixture", LaunchProfileManager.COMPAT_SELECTION_MANUAL);
			for (Object bad : new Object[] {null, true, "1", 0, 2}) {
				put(manifest, family.put("bionic_steam_api", bad).toString());
				assertEquals(R.string.bionic_steam_need_compat,
					assertThrows(BionicSteamMode.Failure.class, preparation::verifyPreparedFiles).reason);
			}
			family.put("bionic_steam_api", 1).put("pack_kind", "offline-bootstrap");
			put(manifest, family.toString());
			assertEquals(R.string.bionic_steam_need_compat,
				assertThrows(BionicSteamMode.Failure.class, preparation::verifyPreparedFiles).reason);
			family.remove("pack_kind");
			target.put("version", "incompatible-version");
			put(manifest, family.toString());
			assertEquals(R.string.bionic_steam_need_compat,
				assertThrows(BionicSteamMode.Failure.class, preparation::verifyPreparedFiles).reason);
			target.put("version", "fixture-version");
			put(manifest, family.toString());
			settings.saveSetting(json -> json.put(ExtraSettingsRepository.KEY_ANDROID_COMPAT_PACK_ENABLED, false));
			assertEquals(R.string.bionic_steam_need_compat,
				assertThrows(BionicSteamMode.Failure.class, preparation::verifyPreparedFiles).reason);
			assertEquals("old-compat", text(stagedDll));
			settings.saveSetting(json -> json.put(ExtraSettingsRepository.KEY_ANDROID_COMPAT_PACK_ENABLED, true));
			assertEquals(R.string.bionic_steam_need_login,
				assertThrows(BionicSteamMode.Failure.class, preparation::prepareForLaunch).reason);
			assertThrows(IllegalStateException.class, () -> preparation.preparedIntent(new Intent()));
		} finally {
			ExtraSettingsPreferences.setBionicSteamId(context, profiles.getSelectedProfileId(), null);
		}
	}

	@Test public void explicitDisabledCompatibilityStillRemovesBothStagedArtifacts() throws Exception {
		Files.delete(new File(selectedPack, "STS2Mobile.dll").toPath());
		settings.saveSetting(json -> json.put(ExtraSettingsRepository.KEY_ANDROID_COMPAT_PACK_ENABLED, false));
		new GameLaunchPreparationManager(context).verifyPreparedFiles();
		assertFalse(stagedDll.exists());
		assertFalse(stagedOverlay.exists());
		assertEquals("already-prepared-game", text(new File(stagedDll.getParentFile(), "sts2.dll")));
	}

	@Test public void republishingLeavesAlreadyOpenedGameCompatBclAndOverlayIntact() throws Exception {
		File game = new File(stagedDll.getParentFile(), "sts2.dll");
		File bcl = new File(stagedDll.getParentFile(), "GodotSharp.dll");
		put(bcl, "prior-bridge");
		try (var oldGame = Files.newInputStream(game.toPath());
			 var oldCompat = Files.newInputStream(stagedDll.toPath());
			 var oldBridge = Files.newInputStream(bcl.toPath());
			 var oldOverlay = Files.newInputStream(stagedOverlay.toPath())) {
			new GameLaunchPreparationManager(context).prepareAssembliesAndOverlay();
			assertEquals("synthetic-game-assembly", text(game));
			assertEquals("synthetic-compat", text(stagedDll));
			assertEquals("GDPCsynthetic-overlay", text(stagedOverlay));
			assertArrayEquals(Files.readAllBytes(new File("assets/dotnet_bcl/GodotSharp.dll").toPath()),
				Files.readAllBytes(bcl.toPath()));
			assertEquals("already-prepared-game", new String(oldGame.readAllBytes(), StandardCharsets.UTF_8));
			assertEquals("old-compat", new String(oldCompat.readAllBytes(), StandardCharsets.UTF_8));
			assertEquals("prior-bridge", new String(oldBridge.readAllBytes(), StandardCharsets.UTF_8));
			assertEquals("old-overlay", new String(oldOverlay.readAllBytes(), StandardCharsets.UTF_8));
		}
	}
	@Test public void sameVersionPreparationRepairsRuntimeWithoutReplacingOtherCachedBcl() throws Exception {
		byte[] packaged;
		try (java.io.InputStream input = context.getAssets().open("dotnet_bcl/MonoMod.Utils.dll")) {
			packaged = input.readAllBytes();
		}
		File runtime = new File(stagedDll.getParentFile(), "MonoMod.Utils.dll");
		File godotSharp = new File(stagedDll.getParentFile(), "GodotSharp.dll");
		GameLaunchPreparationManager preparation = new GameLaunchPreparationManager(context);
		for (boolean enabled : new boolean[] {true, false}) {
			settings.saveSetting(json -> json.put(ExtraSettingsRepository.KEY_ANDROID_COMPAT_PACK_ENABLED, enabled));
			preparation.prepareAssembliesAndOverlay();
			put(godotSharp, "cached-bcl-preserve");
			byte[] stale = packaged.clone();
			stale[stale.length / 2] ^= 1;
			Files.write(runtime.toPath(), stale);
			assertTrue(runtime.setLastModified(System.currentTimeMillis() + 60000));
			preparation.prepareAssembliesAndOverlay();
			assertArrayEquals(packaged, Files.readAllBytes(runtime.toPath()));
			assertEquals("cached-bcl-preserve", text(godotSharp));
			assertTrue(runtime.setLastModified(123456789000L));
			long unchangedTime = runtime.lastModified();
			preparation.prepareAssembliesAndOverlay();
			assertEquals("Identical runtime must not be rewritten on each launch", unchangedTime, runtime.lastModified());
		}
		Files.delete(runtime.toPath());
		preparation.prepareAssembliesAndOverlay();
		assertArrayEquals(packaged, Files.readAllBytes(runtime.toPath()));
	}

	private File pack(String id, String name) throws Exception {
		File directory = new File(context.getFilesDir(), "compat-packs/" + id);
		JSONObject manifest = new JSONObject().put("schema", 1).put("pack_id", id)
			.put("display_name", name).put("compat_version", "fixture-1")
			.put("target_game", new JSONObject().put("version", "fixture-version"));
		put(new File(directory, "compat_manifest.json"), manifest.toString());
		put(new File(directory, "STS2Mobile.dll"), "synthetic-compat");
		put(new File(directory, "port_compat.pck"), "GDPCsynthetic-overlay");
		return directory;
	}

	private static void set(Object owner, String name, Object value) throws Exception {
		Field field = GameSettingsActivity.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(owner, value);
	}

	private static boolean containsText(View view, String value) {
		if (view instanceof TextView && ((TextView) view).getText().toString().contains(value)) return true;
		if (view instanceof ViewGroup) {
			ViewGroup group = (ViewGroup) view;
			for (int index = 0; index < group.getChildCount(); index++) {
				if (containsText(group.getChildAt(index), value)) return true;
			}
		}
		return false;
	}

	private static void put(File file, String content) throws Exception {
		Files.createDirectories(file.getParentFile().toPath());
		Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
	}

	private static String text(File file) throws Exception {
		return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
	}
}
