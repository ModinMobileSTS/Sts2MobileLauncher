package com.godot.game;

import android.app.Application;
import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class, shadows = AndroidLinuxTestShadow.class)
public class StorageCleanupTest {
	private final Context app = RuntimeEnvironment.getApplication();
	private final File files = app.getFilesDir();
	private final File cache = app.getCacheDir();

	@Test public void onlyReviewedCacheAndRotatedLogsAreRemoved() throws Exception {
		File old = write(cache, "shared/export.zip");
		assertTrue(old.setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)));
		File front = write(cache, "workshop-front-v1.json");
		File log = write(files, "instances/foo/logs/godot2026-12-23T11.20.30.log");
		File rotated = write(files, "logs/sts22026-12-20T11.20.30-2.log");
		File[] keep = {
			write(cache, "shared/active.zip"), write(cache, "sts2_mod_import_x/mod.dll"),
			write(cache, "sts2_full_data_restore_x/default/1/profile.save"), write(files, "logs/sts2.log"),
			write(files, "instances/foo/logs/godot.log"), write(files, "mods/logs/" + log.getName()),
			write(files, "default/1/profile.save"), write(files, "save-snapshots/profiles/foo/one.zip"),
			write(files, "steam/downloads/game.steam.part"), write(files, "shader_cache/program.bin")
		};
		StorageCleanup plan = StorageCleanup.prepare(StorageUsage.scan(app), files, cache);
		assertEquals(2, plan.cache.deleteUnchanged());
		assertFalse(old.exists());
		assertFalse(front.exists());
		assertTrue(log.exists());
		assertEquals(2, plan.logs.deleteUnchanged());
		assertFalse(log.exists());
		assertFalse(rotated.exists());
		for (File file : keep) assertArrayEquals(file.toString(), new byte[]{42}, Files.readAllBytes(file.toPath()));
	}

	@Test public void changedFilesAndRedirectedParentsAreSkippedAfterReview() throws Exception {
		File front = write(cache, "workshop-front-v1.json");
		File log = write(files, "logs/sts22026-12-23T11.20.30.log");
		StorageCleanup plan = StorageCleanup.prepare(StorageUsage.scan(app), files, cache);
		assertEquals(1, plan.logs.bytes);
		Files.write(front.toPath(), new byte[]{1, 2});
		File saved = new File(files, "default");
		Files.move(log.getParentFile().toPath(), saved.toPath());
		Files.createSymbolicLink(log.getParentFile().toPath(), saved.toPath());
		try {
			assertEquals(0, plan.cache.deleteUnchanged());
			assertEquals(0, plan.logs.deleteUnchanged());
			assertEquals(2, front.length());
			assertTrue(log.isFile());
		} finally {
			Files.delete(log.getParentFile().toPath());
		}
	}

	private static File write(File root, String name) throws Exception {
		File file = new File(root, name);
		Files.createDirectories(file.getParentFile().toPath());
		Files.write(file.toPath(), new byte[]{42});
		return file;
	}
}
