package com.godot.game;

import android.content.Context;
import android.content.ContextWrapper;

import com.godot.game.StorageUsage.Kind;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, shadows = AndroidLinuxTestShadow.class)
public class StorageUsageTest {
	@Rule public TemporaryFolder temporary = new TemporaryFolder();
	private File files;
	private File cache;
	private Context context;

	@Before public void setUp() throws Exception {
		files = temporary.newFolder("files");
		cache = temporary.newFolder("cache");
		context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
			@Override public File getFilesDir() { return files; }
			@Override public File getCacheDir() { return cache; }
		};
	}

	@Test public void categoriesPartitionAllProfilesWithoutCountingMixedParentsTwice() throws Exception {
		put("payloads/v1/game/data.pck", 100);
		put("game-versions/v0/game/data.pck", 45);
		put("default/42/profile.save", 7);
		put("instances/one/default/1/modded/profile.save", 15);
		put("instances/one/logs/godot.log", 3);
		put("instances/two/default/2/settings.save", 5);
		put("instances/two/instance.json", 1);
		put("logs/sts2.log", 4);
		put("save-snapshots/profiles/one/backup.zip", 18);
		put("steam/cloud/two/backups/save", 11);
		put("webdav/cloud/slot/manifest.json", 1);
		put("steam/downloads/task/partial", 9);
		put("workshop/downloads/task/archive", 8);
		put("compat-packs/v1/variants/common/port_compat.pck", 23);
		put(".godot/mono/publish/arm64/STS2Mobile.dll", 21);
		put("performance-records/session", 16);
		put("shader_cache/gles", 13);
		put(".sts2-gles-cache/old", 12);
		put("unrelated/default/settings.save", 2);
		Files.write(new File(cache, "settings.save").toPath(), new byte[6]);
		StorageUsage usage = StorageUsage.scan(context);
		assertFalse(usage.incomplete);
		assertEquals(2, usage.roots.size());
		assertEquals(files, usage.roots.get(0).file);
		assertNull(usage.roots.get(0).kind);
		assertEquals(cache, usage.roots.get(1).file);
		assertEquals(145, size(usage, Kind.GAME));
		assertEquals(27, size(usage, Kind.SAVES));
		assertEquals(7, size(usage, Kind.LOGS));
		assertEquals(18, size(usage, Kind.SNAPSHOTS));
		assertEquals(12, size(usage, Kind.CLOUD));
		assertEquals(17, size(usage, Kind.DOWNLOADS));
		assertEquals(23, size(usage, Kind.COMPAT));
		assertEquals(21, size(usage, Kind.RUNTIME));
		assertEquals(16, size(usage, Kind.RECORDINGS));
		assertEquals(25, size(usage, Kind.SHADERS));
		assertEquals(3, size(usage, Kind.OTHER));
		assertEquals(6, size(usage, Kind.CACHE));
		assertEquals(320, usage.bytes);
		assertEquals(usage.bytes, usage.groups.keySet().stream().mapToLong(k -> size(usage, k)).sum());
		assertEquals(new File(files, "instances/one/default"), usage.groups.get(Kind.SAVES).get(0).file);
	}

	@Test public void scopedAndLegacyItemsAreMatchedByWholePathWithoutMigratingTheLibrary() throws Exception {
		String item = "Custom/public-beta/123";
		put("mods/" + item + "/A.dll", 11);
		put("mods/" + item + "4/A.dll", 13);
		put("instances/p/mods/" + item + "/A.dll", 17);
		put("instances/q/mods/" + item + "/A.dll", 19);
		put("mods/Workshop/public/999/A.dll", 23);
		JSONArray library = new JSONArray()
			.put(new JSONObject().put("published_file_id", "123").put("mods_scope", "profile:p").put("installed_relative_path", item))
			.put(new JSONObject().put("published_file_id", "123").put("installed_root_path", new File(files, "mods/" + item).getPath()));
		File index = writeLibrary(library);
		StorageUsage usage = StorageUsage.scan(context);
		assertEquals(28, size(usage, Kind.WORKSHOP));
		assertEquals(55, size(usage, Kind.IMPORTED));
		assertEquals(library.toString(), FileBrowserSupport.readTextFile(index));
		assertFalse(new File(files, "launcher").exists());
	}

	@Test public void receiptsAttributeAuxiliaryFilesAndOverrideStaleWorkshopRecords() throws Exception {
		String prefix = "Custom/public/345";
		ModInstallStore store = new ModInstallStore(files, new File(files, "instances/p/mods"));
		File work = temporary.newFolder("work");
		Files.write(new File(work, "A.json").toPath(), new byte[3]);
		Files.write(new File(work, "asset").toPath(), new byte[12]);
		ModInstallStore.Module item = new ModInstallStore.Module("A", prefix + "/A.json", "1", List.of());
		try (ModInstallStore.Transaction tx = store.beginInstall(work, prefix, List.of(item), List.of(), true, false, true)) {
			tx.commit();
		}
		File local = temporary.newFolder("local");
		File staleItem = new File(local, "Custom/public/999");
		Files.createDirectories(staleItem.toPath());
		Files.write(new File(staleItem, "B.json").toPath(), new byte[7]);
		ModInstallStore.Module imported = new ModInstallStore.Module("B", "Custom/public/999/B.json", "1", List.of());
		try (ModInstallStore.Transaction tx = store.beginInstall(local, "", List.of(imported), List.of(), true, false, false)) {
			tx.commit();
		}
		writeLibrary(new JSONArray().put(new JSONObject().put("published_file_id", "999")
			.put("mods_scope", "profile:p").put("installed_relative_path", "Custom/public/999")));
		StorageUsage usage = StorageUsage.scan(context);
		assertFalse(usage.incomplete);
		assertEquals(15, size(usage, Kind.WORKSHOP));
		assertEquals(7, size(usage, Kind.IMPORTED));
	}

	@Test public void homogeneousFilesRootStillListsSeparateTopLevelItemsBySizeThenName() throws Exception {
		put("payloads/current/game/main.pck", 9);
		put("game-versions/older/game/main.pck", 6);
		put("game/main.pck", 6);
		StorageUsage usage = StorageUsage.scan(context);
		assertEquals(List.of(new File(files, "payloads"), new File(files, "game"), new File(files, "game-versions")),
			usage.groups.get(Kind.GAME).stream().map(n -> n.file).collect(java.util.stream.Collectors.toList()));
	}

	@Test public void linksNeverContributeBytesOrMetadata() throws Exception {
		File mods = new File(files, "mods");
		put("mods/local/A.dll", 6);
		File external = temporary.newFolder("outside");
		FileBrowserSupport.writeTextFile(new File(external, "index.json"), new JSONArray().put(new JSONObject()
			.put("published_file_id", "123").put("mods_scope", "global").put("installed_relative_path", "local")).toString());
		File workshop = new File(files, "workshop");
		Files.createDirectory(workshop.toPath());
		Files.createSymbolicLink(new File(workshop, "library").toPath(), external.toPath());
		Files.createSymbolicLink(new File(cache, "loop").toPath(), cache.toPath());
		Files.createSymbolicLink(new File(mods, "duplicate").toPath(), new File(mods, "local/A.dll").toPath());
		StorageUsage usage = StorageUsage.scan(context);
		assertFalse(usage.incomplete);
		assertEquals(6, usage.bytes);
		assertEquals(6, size(usage, Kind.IMPORTED));
		assertEquals(0, size(usage, Kind.WORKSHOP));
		assertEquals(1, usage.groups.size());
		assertEquals(mods, usage.groups.get(Kind.IMPORTED).get(0).file);
	}

	@Test public void oversizedAndMalformedIndexesAreCountedWithoutTrustingTheirClaims() throws Exception {
		put("mods/123/A.dll", 7);
		File index = writeLibrary(new JSONArray().put(new JSONObject().put("published_file_id", "123")
			.put("mods_scope", "global").put("installed_relative_path", "123")));
		try (RandomAccessFile large = new RandomAccessFile(index, "rw")) {
			large.setLength(16 * 1024 * 1024);
		}
		StorageUsage usage = StorageUsage.scan(context);
		assertTrue(usage.incomplete);
		assertEquals(index.length() + 7, usage.bytes);
		assertEquals(7, size(usage, Kind.IMPORTED));
		FileBrowserSupport.writeTextFile(index, "[{");
		assertTrue(StorageUsage.scan(context).incomplete);
	}

	@Test public void deepTreeIsReportedAsPartialAndOtherEntriesRemainUsable() throws Exception {
		put("logs/a.log", 5);
		put("d/".repeat(256) + "unreachable", 2);
		StorageUsage usage = StorageUsage.scan(context);
		assertTrue(usage.incomplete);
		assertEquals(5, size(usage, Kind.LOGS));
	}

	@Test public void cancellationAbortsTheSnapshot() {
		Thread.currentThread().interrupt();
		try {
			assertThrows(InterruptedException.class, () -> StorageUsage.scan(context));
		} finally {
			Thread.interrupted();
		}
	}

	private static long size(StorageUsage usage, Kind kind) {
		return usage.groups.getOrDefault(kind, Collections.emptyList()).stream().mapToLong(n -> n.bytes).sum();
	}

	private void put(String path, int bytes) throws IOException {
		File file = new File(files, path);
		Files.createDirectories(file.getParentFile().toPath());
		Files.write(file.toPath(), new byte[bytes]);
	}

	private File writeLibrary(JSONArray entries) throws IOException {
		File index = new File(files, "workshop/library/index.json");
		FileBrowserSupport.writeTextFile(index, entries.toString());
		return index;
	}
}
