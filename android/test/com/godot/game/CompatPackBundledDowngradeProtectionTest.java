package com.godot.game;

import android.app.Application;
import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
public class CompatPackBundledDowngradeProtectionTest {
	private static final String FULL = "sts2-android-compat";
	private static final String TARGET = "v0.114.0";
	private static final String LEGACY = FULL + "-" + TARGET;
	private static final String STEAM_TEST = "sts2-android-compat-bionic";
	private static final String OFFLINE = "sts2-android-offline-bootstrap";
	private static final String PAYLOAD = "test-game";
	private static final String AUTO = LaunchProfileManager.COMPAT_SELECTION_AUTO;
	private static final String MANUAL = LaunchProfileManager.COMPAT_SELECTION_MANUAL;
	private final FixtureAssets assets = new FixtureAssets();
	private Context context;
	private LaunchProfileManager profiles;
	private CompatPackManager packs;

	@Before public void setUp() throws Exception {
		context = RuntimeEnvironment.getApplication();
		profiles = new LaunchProfileManager(context);
		packs = new CompatPackManager(context, assets);
		File game = profiles.getPayloadGameDir(PAYLOAD);
		String release = new JSONObject().put("version", TARGET).toString();
		put(new File(game, "SlayTheSpire2.pck"), "GDPCfixture-game");
		put(new File(game, "release_info.json"), release);
		put(new File(game, ".payload_manifest.json"), new JSONObject().put("identity", new JSONObject()
			.put("release_info", new JSONObject(release))).toString());
		put(new File(game, "data_sts2_windows_x86_64/sts2.dll"), "fixture-game");
		put(new File(game, "data_sts2_windows_x86_64/sts2.deps.json"), "{}");
		put(new File(game, "data_sts2_windows_x86_64/sts2.runtimeconfig.json"), "{}");
	}

	@Test public void keepingNewerGithubPackStillMigratesLegacyAndUpgradesAutomaticOffline() throws Exception {
		installExternal("github_release", "0.8.0", 800, "online");
		packs.importCompatPack(Uri.fromFile(offlineZip()));
		LaunchProfileManager.LaunchProfile legacy = profile("Legacy", LEGACY, "", MANUAL, false);
		// Select the offline profile before the full family becomes visible, like a deferred startup.
		File fullDir = new File(packs.getCompatPacksRootDir(), FULL);
		File hidden = new File(context.getFilesDir(), "delayed-full");
		Files.move(fullDir.toPath(), hidden.toPath());
		LaunchProfileManager.LaunchProfile offline = profile("Offline", OFFLINE, "offline-any", AUTO, true);
		assertEquals(OFFLINE, profiles.getSelectedProfile().compatPackId);
		Files.move(hidden.toPath(), fullDir.toPath());
		assets.zip = fullZip("0.7.3-dev", 703, "old-apk");

		assertTrue(packs.installBundledCompatPacksWithResult().preservedNewerOrExternal);
		assertEquals(0, packs.installBundledCompatPacks());
		assertInstalled("github_release", "online");
		assertEquals(FULL, profiles.readProfile(legacy.id).compatPackId);
		assertEquals(TARGET, profiles.readProfile(legacy.id).compatTargetId);
		assertEquals(MANUAL, profiles.readProfile(legacy.id).compatSelectionSource);
		assertEquals(offline.id, profiles.getSelectedProfile().id);
		assertEquals(FULL, profiles.getSelectedProfile().compatPackId);
		assertEquals(TARGET, profiles.getSelectedProfile().compatTargetId);
		assertEquals(AUTO, profiles.getSelectedProfile().compatSelectionSource);
		assertEquals(FULL, json(new File(context.getFilesDir(), "launcher/selected_instance.json")).getString("compat_pack_id"));
		assertEquals(TARGET, json(new File(context.getFilesDir(), "launcher/selected_compat_pack.json")).getString("selected_compat_target_id"));
	}

	@Test public void safPackSurvivesRepeatedAssetInstallAndUnknownVersionIsNotAssumedOlder() throws Exception {
		assets.zip = fullZip("0.7.3-dev", 703, "base");
		installExternal("saf_zip", "0.8.0", 800, "imported");
		assertEquals(0, packs.installBundledCompatPacks());
		assertEquals(0, packs.installBundledCompatPacks());
		assertInstalled("saf_zip", "imported");
		installExternal("saf_zip", "manually-built", 0, "unknown-order");
		assertEquals(0, packs.installBundledCompatPacks());
		assertInstalled("saf_zip", "unknown-order");
	}

	@Test public void newerBundledPackageUpgradesBothExternalSourcesAndOlderBundledCannotRollBack() throws Exception {
		File newer = fullZip("0.8.2-dev.2", 0, "apk-upgrade");
		assets.zip = fullZip("0.8.2-dev.1", 0, "previous-dev");
		assertEquals(1, packs.installBundledCompatPacks());
		assets.zip = newer;
		assertEquals(1, packs.installBundledCompatPacks());
		assertInstalled("bundled_asset", "apk-upgrade");
		for (String kind : new String[] { "github_release", "saf_zip" }) {
			installExternal(kind, "0.8.1", 801, "old-external");
			assets.zip = newer;
			assertEquals(1, packs.installBundledCompatPacks());
			assertInstalled("bundled_asset", "apk-upgrade");
		}
		assets.zip = fullZip("0.8.1", 801, "old-apk");
		assertEquals(0, packs.installBundledCompatPacks());
		assertInstalled("bundled_asset", "apk-upgrade");
		assets.zip = fullZip("0.8.2", 802, "signed-release-build");
		assertEquals(1, packs.installBundledCompatPacks());
		assertInstalled("bundled_asset", "signed-release-build");
		assets.zip = newer;
		assertEquals(0, packs.installBundledCompatPacks());
		assertInstalled("bundled_asset", "signed-release-build");
		installExternal("github_release", "0.9.0", 900, "newer-online");
		assertEquals(0, packs.installBundledCompatPacks());
		assertInstalled("github_release", "newer-online");
	}

	@Test public void sameVersionMainFamilyReplacesOldBundledBuildAndConsolidatesTestProfiles() throws Exception {
		assets.zip = fullZip("0.8.1", 801, "release");
		packs.installBundledCompatPacks();
		LaunchProfileManager.LaunchProfile local = profile("Local", FULL, TARGET, AUTO, false);
		assets.zip = steamZip(STEAM_TEST, TARGET);
		packs.installBundledCompatPacks();
		LaunchProfileManager.LaunchProfile test = profile("Steam", STEAM_TEST, TARGET, MANUAL, true);
		assertEquals(0, packs.installBundledCompatPacks());
		assertEquals(STEAM_TEST, profiles.getSelectedCompatPackId());
		assets.zip = steamZip(FULL, TARGET);
		assertEquals(1, packs.installBundledCompatPacks());
		assertEquals(0, packs.installBundledCompatPacks());
		assertInstalled("bundled_asset", "steam");
		assertEquals(1, packs.listInstalledPacks().size());
		assertEquals(FULL, profiles.readProfile(local.id).compatPackId);
		assertEquals(AUTO, profiles.readProfile(local.id).compatSelectionSource);
		assertEquals(test.id, profiles.getSelectedProfileId());
		assertEquals(FULL, profiles.getSelectedCompatPackId());
		assertEquals(MANUAL, profiles.getSelectedProfile().compatSelectionSource);
		assertEquals(TARGET, profiles.getSelectedCompatTargetId());
		BionicSteamMode.requireSelectedCompat(context);
		assertEquals(FULL, json(new File(context.getFilesDir(), "launcher/selected_instance.json")).getString("compat_pack_id"));
		assertEquals(FULL, json(new File(context.getFilesDir(), "launcher/selected_compat_pack.json")).getString("selected_compat_pack_id"));
	}

	@Test public void importingTheMainFamilyMigratesBundledSteamBeforeHidingIt() throws Exception {
		assets.zip = steamZip(STEAM_TEST, TARGET);
		packs.installBundledCompatPacks();
		profile("Steam", STEAM_TEST, TARGET, MANUAL, true);
		packs.importCompatPack(Uri.fromFile(steamZip(FULL, TARGET)));
		assertEquals(FULL, profiles.getSelectedCompatPackId());
		assertEquals(TARGET, profiles.getSelectedCompatTargetId());
		assertEquals(FULL, packs.findBestMatch(profiles.readPayload(PAYLOAD).manifest).packId);
		BionicSteamMode.requireSelectedCompat(context);
	}

	@Test public void missingTargetAndExplicitlyImportedTestFamilyAreNotSilentlyRebound() throws Exception {
		assets.zip = steamZip(STEAM_TEST, TARGET);
		packs.installBundledCompatPacks();
		profile("Steam", STEAM_TEST, TARGET, MANUAL, true);
		assets.zip = steamZip(FULL, "other");
		packs.installBundledCompatPacks();
		assertEquals(STEAM_TEST, profiles.getSelectedCompatPackId());
		assertEquals(STEAM_TEST, packs.findBestMatch(profiles.readPayload(PAYLOAD).manifest).packId);
		packs.deletePack(STEAM_TEST);
		packs.importCompatPack(Uri.fromFile(steamZip(STEAM_TEST, TARGET)));
		assets.zip = steamZip(FULL, TARGET);
		packs.installBundledCompatPacks();
		assertEquals(STEAM_TEST, profiles.getSelectedCompatPackId());
		assertTrue(packs.listInstalledPacks().stream().anyMatch(p -> STEAM_TEST.equals(p.packId)));
	}

	@Test public void sameVersionSteamBuildDoesNotOverrideOnlineOrImportedMainFamily() throws Exception {
		assets.zip = steamZip(FULL, TARGET);
		for (String source : new String[] {"saf_zip", "github_release"}) {
			installExternal(source, "0.8.1", 801, source);
			assertEquals(0, packs.installBundledCompatPacks());
			assertInstalled(source, source);
		}
	}

	@Test public void sameVersionCoverUsesApkVariantWithoutReplacingNewerOtaAndRollbackRestoresMono() throws Exception {
		installExternal("github_release", "1.0.0", 1000, "ota");
		String profileId = profile("Keep", FULL, TARGET, MANUAL, true).id;
		File publish = new File(context.getFilesDir(), ".godot/mono/publish/arm64");
		File extra = new File(publish.getParentFile(), "coreclr");
		File game = new File(profiles.getSelectedGameDir(), "data_sts2_windows_x86_64");
		File overlay = new File(context.getFilesDir(), "port_compat.pck");
		File save = new File(profiles.getSelectedAccountRootDir(), "profile.save");
		put(save, "player");
		for (String name : new String[] {"system.private.corelib.dll", "0Harmony.dll", "STS2Mobile.dll", "extension.dll"}) {
			put(new File(game, name), "desktop");
		}
		GameLaunchPreparationManager preparation = new GameLaunchPreparationManager(context, assets);
		assets.runtime(null);
		preparation.prepareAssembliesAndOverlay();
		File coreLib = new File(publish, "System.Private.CoreLib.dll");
		File mobile = new File(publish, "STS2Mobile.dll");
		assertEquals("mono", readUtf8(coreLib));
		assertEquals("ota", readUtf8(mobile));
		String selection = packs.buildSelectedCompatStamp();
		var cache = context.getSharedPreferences("sts2_assembly_setup", Context.MODE_PRIVATE);
		String monoPayload = cache.getString("payload_stamp", "");
		assets.runtime("a");
		assets.zip = fullZip("0.8.2-dev.1", 0, "apk-a");
		assertEquals(0, packs.installBundledCompatPacks());
		try (var mapped = Files.newInputStream(coreLib.toPath())) {
			preparation.prepareAssembliesAndOverlay();
			assertEquals("mono", new String(mapped.readAllBytes(), StandardCharsets.UTF_8));
		}
		assertEquals("a", readUtf8(coreLib));
		assertEquals("a", readUtf8(new File(publish, "0Harmony.dll")));
		assertEquals("a", readUtf8(new File(extra, "Extension.dll")));
		assertEquals("a", readUtf8(new File(extra, "System.New.dll")));
		for (String name : new String[] {"System.New.dll", "Mono.Only.dll", "system.private.corelib.dll", "extension.dll", "coreclr.runtime", "coreclr.private"}) {
			assertFalse(name, new File(publish, name).exists());
		}
		assertEquals("apk-a", readUtf8(mobile));
		assertEquals("GDPCapk-a", readUtf8(overlay));
		// Neither the installed selection stamp nor the runtime stamp changes with this ZIP.
		assets.zip = fullZip("0.8.2-dev.1", 0, "apk-b");
		preparation.prepareAssembliesAndOverlay();
		assertEquals("apk-b", readUtf8(mobile));
		assertEquals("GDPCapk-b", readUtf8(overlay));
		assertEquals(selection, packs.buildSelectedCompatStamp());
		assertInstalled("github_release", "ota");
		assertEquals(profileId, profiles.getSelectedProfileId());
		assertEquals(MANUAL, profiles.getSelectedProfile().compatSelectionSource);
		assertEquals("player", readUtf8(save));
		assertEquals("desktop", readUtf8(new File(game, "0Harmony.dll")));
		assertEquals("fixture-game", readUtf8(new File(publish, "sts2.dll")));
		// The pre-experiment APK checks only these keys before skipping BCL and game copies.
		assertNotEquals(BuildConfig.VERSION_CODE, cache.getInt("last_version_code", -1));
		assertNotEquals(selection, cache.getString("compat_stamp", ""));
		assertNotEquals(monoPayload, cache.getString("payload_stamp", ""));
		assets.runtime(null);
		preparation.prepareAssembliesAndOverlay();
		assertEquals("mono", readUtf8(coreLib));
		assertEquals("mono", readUtf8(new File(publish, "0Harmony.dll")));
		assertEquals("desktop", readUtf8(new File(publish, "extension.dll")));
		assertEquals("ota", readUtf8(mobile));
		assertEquals("GDPCota", readUtf8(overlay));
		assertFalse(extra.exists());
	}

	@Test public void coreClrRetargetsOnlyPureIlInAtomicCopiesAndMonoRestoresDesktopHeaders() throws Exception {
		installExternal("github_release", "1.0.0", 1000, "ota");
		profile("Keep", FULL, TARGET, MANUAL, true);
		File game = new File(profiles.getSelectedGameDir(), "data_sts2_windows_x86_64");
		File publish = new File(context.getFilesDir(), ".godot/mono/publish/arm64");
		var pe = java.nio.ByteBuffer.allocate(1024).order(java.nio.ByteOrder.LITTLE_ENDIAN);
		pe.putShort(0, (short) 0x5a4d).putInt(60, 128).putInt(128, 0x4550)
			.putShort(132, (short) 0x8664).putShort(134, (short) 1).putShort(148, (short) 240)
			.putShort(150, (short) 0x2022).putShort(152, (short) 0x20b).putInt(260, 16)
			.putInt(376, 8192).putInt(380, 72).putInt(404, 8192).putInt(408, 512).putInt(412, 512)
			.putInt(512, 72).putInt(528, 1);
		byte[] desktop = pe.array();
		String[] names = {"sts2.dll", "Steamworks.NET.dll", "other.dll"};
		for (String name : names) Files.write(new File(game, name).toPath(), desktop);
		var preparation = new GameLaunchPreparationManager(context, assets);
		assets.runtime(null);
		preparation.prepareAssembliesAndOverlay();
		assets.runtime("a");
		assets.zip = fullZip("0.8.2", 802, "apk");
		var cache = context.getSharedPreferences("sts2_assembly_setup", Context.MODE_PRIVATE);
		cache.edit().putString("payload_stamp", ":coreclr:" + cache.getString("payload_stamp", "")).commit();
		try (var mapped = Files.newInputStream(new File(publish, "sts2.dll").toPath())) {
			preparation.prepareAssembliesAndOverlay();
			assertArrayEquals(desktop, mapped.readAllBytes());
		}
		byte[] arm64 = desktop.clone();
		arm64[133] = (byte) 0xaa;
		for (String name : names) {
			assertArrayEquals(desktop, Files.readAllBytes(new File(game, name).toPath()));
			assertArrayEquals(name.equals("other.dll") ? desktop : arm64, Files.readAllBytes(new File(publish, name).toPath()));
		}
		assets.runtime(null);
		preparation.prepareAssembliesAndOverlay();
		assertArrayEquals(desktop, Files.readAllBytes(new File(publish, "sts2.dll").toPath()));
		File temp = new File(context.getCacheDir(), "native.dll");
		for (int field : new int[] {168, 296, 528, 544, 576}) {
			byte[] mixed = desktop.clone();
			mixed[field] = 2;
			Files.write(temp.toPath(), mixed);
			assertFalse(CoreClrGameImage.prepare(temp, new byte[512]));
			assertArrayEquals(mixed, Files.readAllBytes(temp.toPath()));
		}
	}

	@Test public void interruptedRuntimeReplacementCannotLeaveLegacyCacheValid() throws Exception {
		installExternal("saf_zip", "0.8.1", 801, "installed");
		profile("User", FULL, TARGET, MANUAL, true);
		GameLaunchPreparationManager preparation = new GameLaunchPreparationManager(context, assets);
		assets.runtime(null);
		preparation.prepareAssembliesAndOverlay();
		assets.runtime("a");
		assets.zip = fullZip("0.8.2", 802, "apk");
		assets.bcl.put("System.New.dll", null);
		assertThrows(IOException.class, preparation::prepareAssembliesAndOverlay);
		var cache = context.getSharedPreferences("sts2_assembly_setup", Context.MODE_PRIVATE);
		assertNotEquals(BuildConfig.VERSION_CODE, cache.getInt("last_version_code", -1));
		File coreLib = new File(context.getFilesDir(), ".godot/mono/publish/arm64/System.Private.CoreLib.dll");
		assertEquals("a", readUtf8(coreLib));
		assets.runtime(null);
		preparation.prepareAssembliesAndOverlay();
		assertEquals("mono", readUtf8(coreLib));
		assertInstalled("saf_zip", "installed");
	}

	@Test public void coreClrInstallsMissingFamilyButKeepsEvenOlderWorkingBundleAndRejectsInvalidVariants() throws Exception {
		assets.runtime("a");
		assets.zip = fullZip("0.7.0", 700, "old");
		assertEquals(1, packs.installBundledCompatPacks());
		profile("Keep", FULL, TARGET, MANUAL, true);
		assets.zip = fullZip("0.9.0", 900, "new");
		assertEquals(0, packs.installBundledCompatPacks());
		assertInstalled("bundled_asset", "old");
		GameLaunchPreparationManager preparation = new GameLaunchPreparationManager(context, assets);
		preparation.prepareAssembliesAndOverlay();
		File mobile = new File(context.getFilesDir(), ".godot/mono/publish/arm64/STS2Mobile.dll");
		assertEquals("new", readUtf8(mobile));
		assets.zip = steamZip(FULL, "other");
		assertThrows(IOException.class, preparation::prepareAssembliesAndOverlay);
		assets.zip = zip(selectedFull().manifest, "variants/" + TARGET + "/", "missing-manifest-checksum", false);
		assertThrows(IOException.class, preparation::prepareAssembliesAndOverlay);
		assertEquals("new", readUtf8(mobile));
		assertEquals("GDPCnew", readUtf8(new File(context.getFilesDir(), "port_compat.pck")));
		assertInstalled("bundled_asset", "old");
	}

	@Test public void coreClrOfflineSelectionAndDisabledLaunchDoNotReviveInstalledOrPayloadCompat() throws Exception {
		packs.importCompatPack(Uri.fromFile(offlineZip()));
		profile("Offline", OFFLINE, "offline-any", MANUAL, true);
		assets.runtime("a");
		assets.family = OFFLINE;
		assets.zip = zip(packs.getSelectedPack().manifest, "variants/offline-any/", "offline-apk", true);
		put(new File(profiles.getSelectedGameDir(), "data_sts2_windows_x86_64/STS2Mobile.dll"), "desktop");
		GameLaunchPreparationManager preparation = new GameLaunchPreparationManager(context, assets);
		preparation.prepareAssembliesAndOverlay();
		File publish = new File(context.getFilesDir(), ".godot/mono/publish/arm64");
		File mobile = new File(publish, "STS2Mobile.dll");
		File overlay = new File(context.getFilesDir(), "port_compat.pck");
		assertEquals("offline-apk", readUtf8(mobile));
		assertEquals("GDPCoffline-apk", readUtf8(overlay));
		assertEquals("offline", readUtf8(packs.getSelectedPack().dllFile));
		new ExtraSettingsRepository(context).saveSetting(json -> json.put(ExtraSettingsRepository.KEY_ANDROID_COMPAT_PACK_ENABLED, false));
		put(new File(publish, "System.Obsolete.dll"), "stale");
		assets.runtime("b");
		preparation.prepareAssembliesAndOverlay();
		assertFalse(mobile.exists());
		assertFalse(overlay.exists());
		assertFalse(new File(publish, "System.Obsolete.dll").exists());
		assertEquals("b", readUtf8(new File(publish, "System.Private.CoreLib.dll")));
		assertEquals("b", readUtf8(new File(publish, "MonoMod.Utils.dll")));
		assertEquals(OFFLINE, profiles.getSelectedCompatPackId());
	}

	private File steamZip(String id, String target) throws Exception {
		JSONObject manifest = new JSONObject().put("schema", 2).put("pack_id", id).put("compat_version", "0.8.1")
			.put("bionic_steam_api", 1).put("targets", new JSONArray().put(new JSONObject().put("target_id", target).put("version", target)));
		return zip(manifest, "variants/" + target + "/", "steam", true);
	}

	@Test public void equalVersionDifferentBundledBytesRefreshTheSameSelectedFamily() throws Exception {
		assets.zip = fullZip("0.7.3-dev", 703, "dev-a");
		assertEquals(1, packs.installBundledCompatPacks());
		profile("Profile", FULL, TARGET, MANUAL, true);
		assertInstalled("bundled_asset", "dev-a");
		String originalStamp = packs.buildSelectedCompatStamp();
		long dllTime = selectedFull().dllFile.lastModified();
		long pckTime = selectedFull().overlayPckFile.lastModified();

		assets.zip = fullZip("0.7.3-dev", 703, "dev-b");
		assertEquals(1, packs.installBundledCompatPacks());
		assertInstalled("bundled_asset", "dev-b");
		assertTrue(selectedFull().dllFile.setLastModified(dllTime));
		assertTrue(selectedFull().overlayPckFile.setLastModified(pckTime));
		assertNotEquals("Same size/mtime and version must not hide changed ZIP bytes", originalStamp, packs.buildSelectedCompatStamp());
		assertEquals(0, packs.installBundledCompatPacks());
	}

	@Test public void damagedExistingPackageRepairsEvenIfItsVersionWasNewer() throws Exception {
		assets.zip = fullZip("0.7.3-dev", 703, "repair");
		for (boolean missingDll : new boolean[] { true, false }) {
			installExternal("saf_zip", "0.8.0", 800, "incoming");
			CompatPackManager.CompatPack installed = selectedFull();
			Files.delete((missingDll ? installed.dllFile : installed.overlayPckFile).toPath());
			assertEquals(1, packs.installBundledCompatPacks());
			assertInstalled("bundled_asset", "repair");
		}
	}

	@Test public void explicitForceRestoreAllowsTheOldBundledRevision() throws Exception {
		installExternal("saf_zip", "0.8.0", 800, "new");
		assets.zip = fullZip("0.7.3-dev", 703, "restored");
		assertEquals(0, packs.installBundledCompatPacks());
		assertEquals(1, packs.installBundledCompatPacks(true));
		assertInstalled("bundled_asset", "restored");
	}

	@Test public void legacyZipWithArtifactOnlyChecksumsRemainsInstallable() throws Exception {
		JSONObject manifest = new JSONObject().put("schema", 1).put("pack_id", LEGACY).put("compat_version", "0.6.0")
			.put("target_game", new JSONObject().put("version", TARGET));
		assets.zip = zip(manifest, "", "legacy", false);
		assertEquals(1, packs.installBundledCompatPacks());
		CompatPackManager.CompatPack installed = packs.findBestMatch(profiles.readPayload(PAYLOAD).manifest);
		assertEquals(LEGACY, installed.packId);
		assertEquals("legacy", readUtf8(installed.dllFile));
	}

	@Test public void revisionIsAuthoritativeAndSemverHandlesPrereleaseNumericSegments() {
		assertTrue(CompatPackVersionComparator.compare(801, "0.7.3", 800, "0.8.0") > 0);
		assertTrue(CompatPackVersionComparator.compare(0, "0.7.3-beta.10", 1, "0.7.3-beta.2") > 0);
		assertTrue(CompatPackVersionComparator.compare(0, "v0.7.4-dev", 0, "0.7.3") > 0);
		assertTrue(CompatPackVersionComparator.compare(0, "0.7.3", 0, "0.7.3-dev") > 0);
		assertNull(CompatPackVersionComparator.compare(0, "0.7.3", 0, "unknown"));
	}

	private LaunchProfileManager.LaunchProfile profile(String name, String packId, String targetId, String source, boolean select) throws Exception {
		return profiles.createProfile(PAYLOAD, name, "global", "global", packId, targetId, source, select);
	}

	private void installExternal(String kind, String version, int revision, String content) throws Exception {
		CompatPackManager.CompatPack pack = packs.importCompatPack(Uri.fromFile(fullZip(version, revision, content)));
		if (!"saf_zip".equals(kind)) {
			// Seed the same persisted provenance as an earlier verified install; signature tests exercise that entry point.
			pack.manifest.getJSONObject("installed_source").put("kind", kind);
			put(new File(pack.dir, CompatPackManager.MANIFEST_FILE_NAME), pack.manifest.toString());
		}
	}

	private CompatPackManager.CompatPack selectedFull() {
		return packs.listInstalledPacks().stream().filter(pack -> FULL.equals(pack.packId)).findFirst().orElseThrow();
	}

	private void assertInstalled(String kind, String content) throws Exception {
		CompatPackManager.CompatPack pack = selectedFull();
		assertEquals(kind, pack.manifest.getJSONObject("installed_source").getString("kind"));
		assertEquals(content, readUtf8(pack.dllFile));
		assertEquals("GDPC" + content, readUtf8(pack.overlayPckFile));
	}

	private File fullZip(String version, int revision, String content) throws Exception {
		JSONObject manifest = new JSONObject().put("schema", 2).put("pack_id", FULL).put("compat_version", version)
			.put("targets", new JSONArray().put(new JSONObject().put("target_id", TARGET).put("version", TARGET)));
		if (revision > 0) manifest.put("compat_revision", revision);
		return zip(manifest, "variants/" + TARGET + "/", content, true);
	}

	private File offlineZip() throws Exception {
		JSONObject manifest = new JSONObject().put("schema", 2).put("pack_id", OFFLINE).put("compat_version", "0.2.0")
			.put("pack_kind", "offline-bootstrap").put("targets", new JSONArray().put(new JSONObject()
				.put("target_id", "offline-any").put("versions", new JSONArray().put("*")).put("match_mode", "offline-wildcard")));
		return zip(manifest, "variants/offline-any/", "offline", true);
	}

	private File zip(JSONObject manifest, String path, String content, boolean sumManifest) throws Exception {
		Map<String, String> files = new LinkedHashMap<>();
		files.put(CompatPackManager.MANIFEST_FILE_NAME, manifest.toString());
		files.put(path + CompatPackManager.ENTRY_DLL, content);
		files.put(path + CompatPackManager.ENTRY_OVERLAY_PCK, "GDPC" + content);
		File zip = File.createTempFile("fixture-compat-", ".zip", context.getCacheDir());
		try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(zip.toPath()))) {
			StringBuilder sums = new StringBuilder();
			for (Map.Entry<String, String> file : files.entrySet()) {
				byte[] data = file.getValue().getBytes(StandardCharsets.UTF_8);
				entry(output, file.getKey(), data);
				if (sumManifest || !CompatPackManager.MANIFEST_FILE_NAME.equals(file.getKey())) {
					for (byte value : MessageDigest.getInstance("SHA-256").digest(data)) sums.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
					sums.append("  ").append(file.getKey()).append('\n');
				}
			}
			entry(output, "SHA256SUMS", sums.toString().getBytes(StandardCharsets.UTF_8));
		}
		return zip;
	}

	private static void entry(ZipOutputStream output, String name, byte[] data) throws IOException {
		output.putNextEntry(new ZipEntry(name));
		output.write(data);
		output.closeEntry();
	}

	private static JSONObject json(File file) throws Exception {
		return new JSONObject(readUtf8(file));
	}

	private static String readUtf8(File file) throws IOException {
		return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
	}

	private static void put(File file, String content) throws IOException {
		Files.createDirectories(file.getParentFile().toPath());
		Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
	}

	private static final class FixtureAssets implements CompatPackManager.BundledAssets {
		File zip;
		String family = FULL;
		final Map<String, String> bcl = new LinkedHashMap<>();

		void runtime(String identity) {
			bcl.clear();
			for (String name : new String[] {"GodotSharp.dll", "System.Private.CoreLib.dll", "0Harmony.dll", "MonoMod.Utils.dll"}) {
				bcl.put(name, identity == null ? "mono" : identity);
			}
			if (identity == null) {
				bcl.put("Mono.Only.dll", "mono");
			} else {
				bcl.put("coreclr.runtime", identity.repeat(64) + "\n");
				bcl.put("coreclr.private", "System.New.dll\nExtension.dll\n");
				bcl.put("System.New.dll", identity);
				bcl.put("Extension.dll", identity);
			}
		}

		@Override public String[] list(String path) {
			if ("dotnet_bcl".equals(path)) return bcl.keySet().toArray(new String[0]);
			return zip == null ? new String[0] : new String[] { family + ".zip" };
		}
		@Override public InputStream open(String name) throws IOException {
			if (name.equals("compat_packs/" + family + ".zip") && zip != null) return Files.newInputStream(zip.toPath());
			if (name.startsWith("dotnet_bcl/")) {
				String value = bcl.get(name.substring("dotnet_bcl/".length()));
				if (value != null) return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
			}
			throw new IOException("Asset missing: " + name);
		}
	}
}
