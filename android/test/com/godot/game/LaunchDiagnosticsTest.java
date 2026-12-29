package com.godot.game;

import java.io.File;
import java.nio.file.Files;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LaunchDiagnosticsTest {
	@Rule public TemporaryFolder temp = new TemporaryFolder();

	@Test public void reportsOnlyKnownEntryPointsWithoutEnumeratingTheRuntime() throws Exception {
		File publish = new File(temp.newFolder("publish").getPath()) {
			@Override public File[] listFiles() { throw new AssertionError("Must not enumerate runtime files"); }
			@Override public String[] list() { throw new AssertionError("Must not enumerate runtime names"); }
		};
		Files.write(new File(publish, "sts2.dll").toPath(), new byte[] {1, 2, 3});
		Files.write(new File(publish, "private-mod-name.dll").toPath(), new byte[] {4});
		String summary = LaunchDiagnostics.publishSnapshot(publish);
		assertTrue(summary, summary.contains("sts2.dll=3 bytes"));
		assertTrue(summary, summary.contains("STS2Mobile.dll=missing"));
		assertFalse(summary, summary.contains("private-mod-name"));
	}
}
