package com.godot.game;

import android.app.Application;
import android.content.Context;
import android.net.Uri;

import net.lingala.zip4j.io.outputstream.ZipOutputStream;
import net.lingala.zip4j.model.ZipParameters;
import net.lingala.zip4j.model.enums.EncryptionMethod;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import static net.lingala.zip4j.model.enums.EncryptionMethod.AES;
import static net.lingala.zip4j.model.enums.EncryptionMethod.NONE;
import static net.lingala.zip4j.model.enums.EncryptionMethod.ZIP_STANDARD;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
public class ZipImportTest {
	private static final String PASSWORD = "  测试.pass  ";
	private static final ZipImport.PasswordPrompt NO_PROMPT = (name, retry) -> {
		throw new AssertionError("Unexpected password request for " + name);
	};
	private Context context;
	private ExtraSettingsRepository repository;

	@Before public void setUp() throws Exception {
		context = RuntimeEnvironment.getApplication();
		repository = new ExtraSettingsRepository(context);
		repository.ensureAppDirectories();
	}

	@Test public void gameWithPlainFirstEntryRetriesWithoutReimportingOrLeakingThePassword() throws Exception {
		PayloadManager manager = new PayloadManager(context);
		for (EncryptionMethod method : List.of(NONE, ZIP_STANDARD, AES)) {
			File zip = gameZip(method);
			List<Boolean> requests = new ArrayList<>();
			char[] answer = PASSWORD.toCharArray();
			List<String> stages = new ArrayList<>();
			PayloadManager.Status status = manager.importPayloadZip(Uri.fromFile(zip), (percent, stage) -> {
				if (stages.isEmpty() || !stage.equals(stages.get(stages.size() - 1))) stages.add(stage);
			}, new PayloadManager.ImportControl(), method == NONE ? NO_PROMPT : (name, retry) -> {
				requests.add(retry);
				if (requests.size() > 2) throw new AssertionError("Correct password was rejected");
				if (!retry) assertTrue(zip.delete()); // The original URI is not needed again.
				return retry ? answer : "wrong".toCharArray();
			});
			assertTrue(status.message, status.ready);
			assertEquals("saf_zip", status.sourceKind);
			assertEquals("test", status.version);
			assertEquals("assembly-" + method, read(new File(status.gameDir, PayloadManager.STS2_DLL_PATH)));
			assertFalse(status.manifest.toString().contains(PASSWORD));
			assertEquals(List.of("copy", "extract", "validate", "patch", "install", "done"), stages);
			if (method != NONE) {
				assertEquals(List.of(false, true), requests);
				assertArrayEquals(new char[answer.length], answer);
			}
		}
	}

	@Test public void corruptLateGameEntryStopsWithoutReplayingOrReplacingTheSelectedGame() throws Exception {
		PayloadManager manager = new PayloadManager(context);
		PayloadManager.Status original = manager.importPayloadZip(Uri.fromFile(gameZip(NONE)), null, null, NO_PROMPT);
		ByteArrayOutputStream data = new ByteArrayOutputStream();
		int compressedStart;
		try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(data)) {
			out.putNextEntry(new ZipEntry(PayloadManager.PCK_FILE_NAME));
			out.write(new byte[256]);
			out.putNextEntry(new ZipEntry(PayloadManager.STS2_DLL_PATH));
			compressedStart = data.size();
			out.write(bytes("broken assembly"));
		}
		// A final DEFLATE stored block with inconsistent LEN/NLEN, but intact ZIP headers.
		byte[] damaged = data.toByteArray();
		ByteBuffer.wrap(damaged).put(compressedStart, (byte) 1).putInt(compressedStart + 1, 0);
		File zip = archive();
		Files.write(zip.toPath(), damaged);
		List<Integer> progress = new ArrayList<>();
		assertThrows(ZipException.class, () -> manager.importPayloadZip(Uri.fromFile(zip),
			(percent, stage) -> progress.add(percent), null, NO_PROMPT));
		assertTrue(progress.get(progress.size() - 1) > 70);
		for (int i = 1; i < progress.size(); i++) assertTrue(progress.toString(), progress.get(i) >= progress.get(i - 1));
		assertEquals(original.gameDir, manager.getGameDir());
		assertArrayEquals(new String[0], new File(context.getFilesDir(), PayloadManager.IMPORT_DIR_NAME).list());
	}

	@Test public void readableGameEntriesStillImportWithoutACentralDirectory() throws Exception {
		File zip = gameZip(NONE);
		byte[] data = Files.readAllBytes(zip.toPath());
		try (java.io.OutputStream stream = Files.newOutputStream(zip.toPath())) {
			stream.write(data, 0, centralDirectoryOffset(data));
		}
		PayloadManager.Status status = new PayloadManager(context).importPayloadZip(Uri.fromFile(zip), null, null, NO_PROMPT);
		assertTrue(status.message, status.ready);
		assertEquals("assembly-NONE", read(new File(status.gameDir, PayloadManager.STS2_DLL_PATH)));
	}

	@Test public void rejectedDirectoryPathCannotBeBypassedByReplayingSafeLocalHeaders() throws Exception {
		File zip = gameZip(NONE);
		byte[] data = Files.readAllBytes(zip.toPath());
		// Change only the first central-directory filename, not the corresponding local header.
		byte[] name = bytes("../e/");
		System.arraycopy(name, 0, data, centralDirectoryOffset(data) + 46, name.length);
		Files.write(zip.toPath(), data);
		PayloadManager manager = new PayloadManager(context);
		assertThrows(IOException.class, () -> manager.importPayloadZip(Uri.fromFile(zip), null, null, NO_PROMPT));
		assertArrayEquals(new String[0], new File(context.getFilesDir(), PayloadManager.IMPORT_DIR_NAME).list());
	}

	private static int centralDirectoryOffset(byte[] data) {
		// The fixture has a standard end-of-central-directory record with no archive comment.
		return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(data.length - 6);
	}

	@Test public void cancellingEncryptedGameLeavesSelectedPayloadAndRemovesScratch() throws Exception {
		PayloadManager manager = new PayloadManager(context);
		PayloadManager.Status original = manager.importPayloadZip(Uri.fromFile(gameZip(NONE)), null, null, NO_PROMPT);
		Uri encrypted = Uri.fromFile(gameZip(AES));
		assertThrows(ZipImport.Cancelled.class, () -> manager.importPayloadZip(encrypted, null, null, (name, retry) -> null));
		assertEquals(original.gameDir, manager.getGameDir());
		assertEquals("assembly-NONE", read(new File(manager.getGameDir(), PayloadManager.STS2_DLL_PATH)));
		assertArrayEquals(new String[0], new File(context.getFilesDir(), PayloadManager.IMPORT_DIR_NAME).list());
	}

	@Test public void modWithEncryptedSecondEntryStillNormalizesAndInstallsTheManifest() throws Exception {
		for (EncryptionMethod method : List.of(NONE, AES, ZIP_STANDARD)) {
			String id = "Mod" + method;
			File zip = archive();
			try (ZipOutputStream out = writer(zip)) {
				entry(out, id + "/mod_manifest.json", "{\"id\":\"" + id + "\",\"pck_name\":\"payload\"}", NONE);
				entry(out, id + "/payload.dll", "mod-" + method, method);
			}
			ExtraSettingsRepository.PreparedModImport prepared = repository.prepareModImport(Uri.fromFile(zip), prompt(method));
			repository.commitPreparedModImport(prepared, false);
			assertEquals("mod-" + method, read(new File(repository.getModsRootDir(), id + "/" + id + ".dll")));
		}
	}

	@Test public void compatibilityPackRetainsLocalProvenanceAndRejectsDuplicateNormalizedPaths() throws Exception {
		CompatPackManager packs = new CompatPackManager(context);
		for (EncryptionMethod method : List.of(NONE, AES, ZIP_STANDARD)) {
			File zip = packZip(method, false);
			CompatPackManager.CompatPack pack = packs.importCompatPack(Uri.fromFile(zip), prompt(method));
			assertEquals("saf_zip", pack.manifest.getJSONObject("installed_source").getString("kind"));
			assertEquals("compat-" + method, read(pack.dllFile));
			assertThrows(IOException.class, () -> packs.importCompatPack(Uri.fromFile(packZip(method, true)), prompt(method)));
			assertEquals("compat-" + method, read(pack.dllFile));
		}
	}

	@Test public void cancelledAndEmptySaveImportsNeverReplaceTheLiveAccount() throws Exception {
		File original = new File(repository.getAccountRootDir(), "progress.save");
		Files.write(original.toPath(), bytes("current"));
		File zip = archive();
		try (ZipOutputStream out = writer(zip)) {
			entry(out, "early.save", "partial", NONE);
			entry(out, "progress.save", "new", ZIP_STANDARD);
		}
		List<Boolean> prompts = new ArrayList<>();
		assertThrows(ZipImport.Cancelled.class, () -> repository.importSaveZip(Uri.fromFile(zip), (name, retry) -> {
			prompts.add(retry);
			return retry ? null : "incorrect".toCharArray();
		}));
		assertEquals(List.of(false, true), prompts);
		try (ZipOutputStream ignored = writer(zip)) { /* empty directory */ }
		assertThrows(IOException.class, () -> repository.importSaveZip(Uri.fromFile(zip), NO_PROMPT));
		assertEquals("current", read(original));
		assertFalse(new File(original.getParentFile(), "early.save").exists());
		assertArrayEquals(new String[0], context.getFilesDir().list((dir, name) -> name.startsWith(".save-")));
	}

	@Test public void traversalInEncryptedSaveCannotReplaceTheCurrentAccount() throws Exception {
		File existing = new File(repository.getAccountRootDir(), "progress.save");
		Files.write(existing.toPath(), bytes("keep"));
		File zip = archive();
		try (ZipOutputStream out = writer(zip)) {
			entry(out, "progress.save", "early", AES);
			entry(out, "../outside.save", "rejected", AES);
		}
		assertThrows(IOException.class, () -> repository.importSaveZip(Uri.fromFile(zip), prompt(AES)));
		assertEquals("keep", read(existing));
		assertFalse(new File(context.getFilesDir(), "outside.save").exists());
	}

	@Test public void restoreOnlyPublishesAfterSuccessfulDecryptAndReplacesPreviousTree() throws Exception {
		for (EncryptionMethod method : List.of(NONE, ZIP_STANDARD, AES)) {
			File zip = archive();
			File old = new File(repository.getAccountRootDir(), "obsolete.save");
			Files.write(old.toPath(), bytes("obsolete"));
			try (ZipOutputStream out = writer(zip)) {
				entry(out, "1/progress.save", "progress-" + method, method);
				entry(out, "modded/1/current_run.save", "run-" + method, method);
			}
			repository.importSaveZip(Uri.fromFile(zip), prompt(method));
			assertFalse(old.exists());
			assertEquals("progress-" + method, read(new File(repository.getAccountRootDir(), "1/progress.save")));
			assertEquals("run-" + method, read(new File(repository.getAccountRootDir(), "modded/1/current_run.save")));
		}
	}

	@Test public void fullDataRestoreChecksPasswordBeforeDeletingExistingData() throws Exception {
		File sentinel = new File(context.getFilesDir(), "old");
		Files.write(sentinel.toPath(), bytes("keep"));
		File zip = archive();
		try (ZipOutputStream out = writer(zip)) {
			entry(out, "data/files/restored", "restored", NONE);
			entry(out, "data/files/nested/value", "new", AES);
		}
		assertThrows(ZipImport.Cancelled.class, () -> repository.importFullDataBackupZip(Uri.fromFile(zip), (name, retry) -> null));
		assertEquals("keep", read(sentinel));
		assertFalse(new File(context.getFilesDir(), "restored").exists());
		repository.importFullDataBackupZip(Uri.fromFile(zip), prompt(AES));
		assertFalse(sentinel.exists());
		assertEquals("new", read(new File(context.getFilesDir(), "nested/value")));
	}

	@Test public void fullDataExportSkipsDeviceBoundSteamAuthPrefs() throws Exception {
		Files.write(new File(context.getFilesDir(), "payload.txt").toPath(), bytes("payload"));
		File prefs = new File(context.getDataDir(), "shared_prefs");
		assertTrue(prefs.isDirectory() || prefs.mkdirs());
		Files.write(new File(prefs, "sts2_steam_auth.xml").toPath(), bytes("encrypted"));
		Files.write(new File(prefs, "sts2_steam_auth.xml.bak").toPath(), bytes("backup"));
		Files.write(new File(prefs, "launcher_settings.xml").toPath(), bytes("settings"));
		File zip = archive();
		repository.exportFullDataBackupZip(Uri.fromFile(zip));
		try (ZipFile out = new ZipFile(zip)) {
			assertNotNull(out.getEntry("sts2_full_data_backup.json"));
			assertNotNull(out.getEntry("data/files/payload.txt"));
			assertNotNull(out.getEntry("data/shared_prefs/launcher_settings.xml"));
			assertNull(out.getEntry("data/shared_prefs/sts2_steam_auth.xml"));
			assertNull(out.getEntry("data/shared_prefs/sts2_steam_auth.xml.bak"));
		}
	}

	@Test public void fullDataRestoreDropsStaleDeviceBoundSteamAuthPrefs() throws Exception {
		File prefs = new File(context.getDataDir(), "shared_prefs");
		assertTrue(prefs.isDirectory() || prefs.mkdirs());
		File stale = new File(prefs, "sts2_steam_auth.xml");
		Files.write(stale.toPath(), bytes("old-encrypted"));
		File zip = archive();
		try (ZipOutputStream out = writer(zip)) {
			entry(out, "data/files/restored", "restored", NONE);
			entry(out, "data/shared_prefs/sts2_steam_auth.xml", "restored-encrypted", NONE);
			entry(out, "data/shared_prefs/sts2_steam_auth.xml.bak", "restored-backup", NONE);
			entry(out, "data/shared_prefs/launcher_settings.xml", "settings", NONE);
		}
		repository.importFullDataBackupZip(Uri.fromFile(zip), NO_PROMPT);
		assertFalse(stale.exists());
		assertFalse(new File(prefs, "sts2_steam_auth.xml.bak").exists());
		assertEquals("settings", read(new File(prefs, "launcher_settings.xml")));
		assertEquals("restored", read(new File(context.getFilesDir(), "restored")));
	}

	@Test public void legacyFilesOnlyRestorePreservesCurrentSteamLogin() throws Exception {
		String authPrefs = "sts2_steam_auth";
		assertTrue(context.getSharedPreferences(authPrefs, Context.MODE_PRIVATE).edit()
			.putString("account_name", "current-account").commit());
		File zip = archive();
		try (ZipOutputStream out = writer(zip)) {
			entry(out, "files/restored", "restored", NONE);
		}
		repository.importFullDataBackupZip(Uri.fromFile(zip), NO_PROMPT);
		assertEquals("restored", read(new File(context.getFilesDir(), "restored")));
		assertEquals("current-account", context.getSharedPreferences(authPrefs, Context.MODE_PRIVATE)
			.getString("account_name", null));
	}

	@Test public void legacyPreferencesRestoreDropsStaleDeviceBoundSteamAuthPrefs() throws Exception {
		String authPrefs = "sts2_steam_auth";
		assertTrue(context.getSharedPreferences(authPrefs, Context.MODE_PRIVATE).edit()
			.putString("account_name", "current-account").commit());
		File zip = archive();
		try (ZipOutputStream out = writer(zip)) {
			entry(out, "shared_prefs/sts2_steam_auth.xml", "restored-encrypted", NONE);
			entry(out, "shared_prefs/sts2_steam_auth.xml.bak", "restored-backup", NONE);
			entry(out, "shared_prefs/launcher_settings.xml", "settings", NONE);
		}
		repository.importFullDataBackupZip(Uri.fromFile(zip), NO_PROMPT);
		File prefs = new File(context.getDataDir(), "shared_prefs");
		assertFalse(new File(prefs, "sts2_steam_auth.xml").exists());
		assertFalse(new File(prefs, "sts2_steam_auth.xml.bak").exists());
		assertEquals("settings", read(new File(prefs, "launcher_settings.xml")));
		assertNull(context.getSharedPreferences(authPrefs, Context.MODE_PRIVATE).getString("account_name", null));
	}

	private File packZip(EncryptionMethod method, boolean duplicate) throws Exception {
		File zip = archive();
		try (ZipOutputStream out = writer(zip)) {
			entry(out, "compat_manifest.json", "{\"schema\":1,\"pack_id\":\"fixture\",\"compat_version\":\"1.0\"}", NONE);
			entry(out, "STS2Mobile.dll", "compat-" + method, method);
			entry(out, "port_compat.pck", "GDPCdata", method);
			if (duplicate) entry(out, "STS2Mobile.dll ", "duplicate", method);
		}
		return zip;
	}

	private File gameZip(EncryptionMethod method) throws Exception {
		File zip = archive();
		ByteBuffer pck = ByteBuffer.allocate(152).order(ByteOrder.LITTLE_ENDIAN);
		pck.put(bytes("GDPC")).putLong(32, 104);
		pck.position(104);
		pck.putInt(1).putInt(4).put(bytes("test"));
		try (ZipOutputStream out = writer(zip)) {
			entry(out, "game/release_info.json", "{\"version\":\"test\"}", NONE);
			entry(out, "game/" + PayloadManager.PCK_FILE_NAME, pck.array(), method);
			entry(out, "game/" + PayloadManager.STS2_DLL_PATH, "assembly-" + method, method);
			entry(out, "game/" + PayloadManager.STS2_DEPS_PATH, "{}", method);
			entry(out, "game/" + PayloadManager.STS2_RUNTIME_CONFIG_PATH, "{}", method);
		}
		return zip;
	}

	private ZipImport.PasswordPrompt prompt(EncryptionMethod method) {
		return method == NONE ? NO_PROMPT : (name, retry) -> {
			assertFalse("Correct password rejected", retry);
			return PASSWORD.toCharArray();
		};
	}

	private File archive() throws IOException {
		return File.createTempFile("local-", ".zip", context.getCacheDir());
	}

	static ZipOutputStream writer(File zip) throws IOException {
		return new ZipOutputStream(Files.newOutputStream(zip.toPath()), PASSWORD.toCharArray());
	}

	static void entry(ZipOutputStream out, String path, String content, EncryptionMethod method) throws IOException {
		entry(out, path, bytes(content), method);
	}

	private static void entry(ZipOutputStream out, String path, byte[] content, EncryptionMethod method) throws IOException {
		ZipParameters entry = new ZipParameters();
		entry.setFileNameInZip(path);
		entry.setEncryptFiles(method != NONE);
		entry.setEncryptionMethod(method);
		out.putNextEntry(entry);
		out.write(content);
		out.closeEntry();
	}

	private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
	private static String read(File file) throws IOException { return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8); }
}
