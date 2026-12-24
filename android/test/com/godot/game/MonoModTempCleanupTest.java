package com.godot.game;

import android.app.Application;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayDeque;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, application = Application.class, shadows = AndroidLinuxTestShadow.class)
public class MonoModTempCleanupTest {
	private static final String DMD = "MonoMod_DMD_964abd79f7034455836e9bf9f2750e01.dll";
	@Rule public TemporaryFolder files = new TemporaryFolder();
	private final ArrayDeque<Runnable> jobs = new ArrayDeque<>();
	private final MonoModTempCleanup cleanup = new MonoModTempCleanup(jobs::add);

	@Test public void delayedCleanupAndRepeatedEntryProtectTheActiveSessionUntilNextColdStart() throws Exception {
		Path tmp = files.newFolder("tmp").toPath();
		Path previous = Files.write(tmp.resolve(DMD), new byte[]{1, 2, 3});
		Path another = Files.createFile(tmp.resolve(DMD.replace('9', 'a')));
		cleanup.schedule(files.getRoot());
		Path active = Files.createFile(tmp.resolve(DMD.replace('9', 'b')));
		Files.setLastModifiedTime(active, FileTime.fromMillis(1000));
		cleanup.schedule(files.getRoot());
		jobs.forEach(Runnable::run);
		assertFalse(Files.exists(previous));
		assertFalse(Files.exists(another));
		assertTrue(Files.exists(active));
		new MonoModTempCleanup(Runnable::run).schedule(files.getRoot());
		assertFalse(Files.exists(active));
	}

	@Test public void emptyFirstSnapshotStillProtectsNewPatchesOnLauncherReentry() throws Exception {
		Path tmp = files.newFolder("tmp").toPath();
		cleanup.schedule(files.getRoot());
		Path active = Files.createFile(tmp.resolve(DMD));
		cleanup.schedule(files.getRoot());
		jobs.forEach(Runnable::run);
		assertTrue(Files.exists(active));
	}

	@Test public void ignoresUnrelatedFilesLinksDirectoriesAndNestedAssemblies() throws Exception {
		Path tmp = files.newFolder("tmp").toPath();
		Path old = Files.createFile(tmp.resolve(DMD));
		Path empty = Files.createDirectory(tmp.resolve(DMD.replace('9', 'b')));
		Path nested = Files.createFile(Files.createDirectory(tmp.resolve("nested")).resolve(DMD));
		Path outside = files.newFile(DMD).toPath();
		Path link = Files.createSymbolicLink(tmp.resolve(DMD.replace('9', 'c')), outside);
		String[] unrelated = {"other.tmp", "MonoMod.Utils.dll", DMD + ".bak", DMD.replace('9', 'z'),
			DMD.replace("964a", "964"), DMD.replace(".dll", "0.dll"), "x" + DMD, DMD.replace(".dll", "-dll"),
			"preload-jit.json", "preload-jit-coreclr.json"};
		for (String name : unrelated) Files.createFile(tmp.resolve(name));
		cleanup.schedule(files.getRoot());
		jobs.forEach(Runnable::run);
		assertFalse(Files.exists(old));
		assertTrue(Files.isDirectory(empty));
		assertTrue(Files.isSymbolicLink(link));
		assertTrue(Files.exists(outside));
		assertTrue(Files.exists(nested));
		for (String name : unrelated) assertTrue(name, Files.exists(tmp.resolve(name)));
	}

	@Test public void redirectedTempRootIsSkippedBeforeOrAfterSnapshot() throws Exception {
		File root = files.getRoot();
		Path tmp = files.newFolder("tmp").toPath();
		Files.createFile(tmp.resolve(DMD));
		cleanup.schedule(root);
		Files.move(tmp, root.toPath().resolve("old"));
		Path elsewhere = files.newFolder("elsewhere").toPath();
		Path keep = Files.createFile(elsewhere.resolve(DMD));
		Files.createSymbolicLink(tmp, elsewhere);
		jobs.forEach(Runnable::run);
		new MonoModTempCleanup(Runnable::run).schedule(root);
		assertTrue(Files.exists(keep));
	}
}
