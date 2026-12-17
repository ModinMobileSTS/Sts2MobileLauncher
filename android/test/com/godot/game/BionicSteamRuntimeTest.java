package com.godot.game;

import android.app.Application;
import android.content.Context;
import android.net.Uri;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
public class BionicSteamRuntimeTest {
	private Context context;
	private File root;
	private File live;

	@Before public void setup() {
		context = RuntimeEnvironment.getApplication();
		root = context.getNoBackupFilesDir();
		live = new File(root, "steam-androidarm64-20260709");
	}

	@Test public void rejectedSafInputPreservesExistingFilesAndDoesNotFollowStaleStagingLinks() throws Exception {
		Files.createDirectories(live.toPath());
		File sentinel = new File(live, "libsteamclient.so");
		byte[] old = "previous-install".getBytes(StandardCharsets.UTF_8);
		Files.write(sentinel.toPath(), old);
		File stage = new File(root, ".steam-import");
		Files.createSymbolicLink(stage.toPath(), live.toPath());
		Uri uri = Uri.parse("content://fixture/steam-androidarm64-20260709.tzst?private=hidden");
		shadowOf(context.getContentResolver()).registerInputStream(uri, new ByteArrayInputStream(new byte[] {0x28, (byte) 0xb5, 0x2f, (byte) 0xfd}));
		BionicSteamMode.Failure error = assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.install(context, uri));
		assertEquals(context.getString(R.string.bionic_steam_import_failed), error.getMessage());
		assertFalse(Files.isSymbolicLink(stage.toPath()));
		assertFalse(stage.exists());
		assertArrayEquals(old, Files.readAllBytes(sentinel.toPath()));
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context));
	}

	@Test public void oversizedStreamIsBoundedBeforeArchiveParsing() {
		Uri uri = Uri.parse("content://fixture/unbounded");
		InputStream oversized = new InputStream() {
			private int bytes;
			@Override public int read() { throw new AssertionError("Expected buffered reads"); }
			@Override public int read(byte[] data, int offset, int length) {
				bytes += length;
				assertTrue("Do not consume the rest of an oversized provider stream", bytes <= 13_576_200 + 65_536);
				return length;
			}
		};
		shadowOf(context.getContentResolver()).registerInputStream(uri, oversized);
		assertEquals(R.string.bionic_steam_import_failed,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.install(context, uri)).reason);
		assertFalse(live.exists());
	}

	@Test public void correctNamesAndSizesAloneCannotAuthorizeNativeCode() throws Exception {
		assertEquals(R.string.bionic_steam_need_runtime,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.verifiedDirectory(context)).reason);
		Files.createDirectories(live.toPath());
		sparse("libsteamclient.so", 37_426_716);
		sparse("libsteamnetworkingsockets.so", 8_065_024);
		sparse("libtier0_s.so", 518_928);
		sparse("libvstdlib_s.so", 701_176);
		sparse("steamservice.so", 7_295_320);
		assertEquals(R.string.bionic_steam_need_runtime,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.verifiedDirectory(context)).reason);
	}

	@Test public void missingOrUnexpectedPublishedSteamworksAbiIsRejected() throws Exception {
		File wrapper = new File(context.getFilesDir(), ".godot/mono/publish/arm64/Steamworks.NET.dll");
		assertEquals(R.string.bionic_steam_need_wrapper,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.verifySteamworks(context)).reason);
		Files.createDirectories(wrapper.getParentFile().toPath());
		Files.write(wrapper.toPath(), "synthetic-unrecognized-wrapper".getBytes(StandardCharsets.UTF_8));
		assertEquals(R.string.bionic_steam_need_wrapper,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.verifySteamworks(context)).reason);
	}

	@Test public void appIdGoesBesideExternalFilesAndReplacesRatherThanFollowsAnOldEntry() throws Exception {
		File external = context.getExternalFilesDir(null);
		File appId = new File(external.getParentFile(), "steam_appid.txt");
		File target = new File(external, "unrelated");
		Files.write(target.toPath(), "keep".getBytes(StandardCharsets.UTF_8));
		Files.createSymbolicLink(appId.toPath(), target.toPath());
		BionicSteam.writeAppId(context);
		assertEquals("2868840", new String(Files.readAllBytes(appId.toPath()), StandardCharsets.US_ASCII).trim());
		assertEquals("keep", new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8));
		assertFalse(new File(external, "steam_appid.txt").exists());
	}

	private void sparse(String name, long length) throws Exception {
		try (RandomAccessFile file = new RandomAccessFile(new File(live, name), "rw")) {
			file.setLength(length);
		}
	}
}
