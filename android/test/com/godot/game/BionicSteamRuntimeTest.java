package com.godot.game;

import android.app.Application;
import android.content.Context;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;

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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Call;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.Okio;

import static com.godot.game.CompatPackReleaseSecurityTest.StubTransport;
import static com.godot.game.CompatPackReleaseSecurityTest.response;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
public class BionicSteamRuntimeTest {
	private static final boolean ARM = BuildConfig.RUNTIME_ABI.equals("arm64-v8a");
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
		assertEquals(context.getString(ARM ? R.string.bionic_steam_import_failed : R.string.bionic_steam_need_compat), error.getMessage());
		// An unsupported APK should not even enter staging.
		assertEquals(!ARM, Files.isSymbolicLink(stage.toPath()));
		assertEquals(!ARM, stage.exists());
		assertArrayEquals(old, Files.readAllBytes(sentinel.toPath()));
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, "fixture"));
	}

	@Test public void oversizedStreamIsBoundedBeforeArchiveParsing() {
		Uri uri = Uri.parse("content://fixture/unbounded");
		InputStream oversized = new InputStream() {
			private int bytes;
			@Override public int read() { throw new AssertionError("Expected buffered reads"); }
			@Override public int read(byte[] data, int offset, int length) {
				assertTrue("Unsupported ABI must not read a native client archive", ARM);
				bytes += length;
				assertTrue("Do not consume the rest of an oversized provider stream", bytes <= 13_576_200 + 65_536);
				return length;
			}
		};
		shadowOf(context.getContentResolver()).registerInputStream(uri, oversized);
		assertEquals(ARM ? R.string.bionic_steam_import_failed : R.string.bionic_steam_need_compat,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.install(context, uri)).reason);
		assertFalse(live.exists());
	}

	@Test public void tamperedDownloadOfExpectedSizeCannotReplaceExistingComponents() throws Exception {
		org.junit.Assume.assumeTrue(ARM);
		Files.createDirectories(live.toPath());
		File sentinel = new File(live, "libsteamclient.so");
		Files.write(sentinel.toPath(), new byte[] {1, 2, 3});
		File invalid = new File(context.getCacheDir(), "invalid.tzst");
		try (RandomAccessFile file = new RandomAccessFile(invalid, "rw")) {
			file.setLength(BionicSteamRuntime.ARCHIVE_BYTES);
		}
		StubTransport transport = new StubTransport();
		transport.add((request, call) -> response(request, 200, new byte[0])
			.body(ResponseBody.create(Okio.buffer(Okio.source(invalid)), null, -1)).build());
		AtomicLong received = new AtomicLong();
		BionicSteamMode.Failure failure = assertThrows(BionicSteamMode.Failure.class, () ->
			BionicSteamRuntime.downloadAndInstall(context, transport.client, new CancellationSignal(), received::set));
		assertEquals(R.string.bionic_steam_download_failed, failure.reason);
		assertEquals(invalid.length(), received.get());
		assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(sentinel.toPath()));
		assertFalse(new File(root, ".steam-import").exists());
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, "fixture"));
	}

	@Test public void cancellingDuringDownloadCancelsTheCallAndDiscardsPartialData() {
		org.junit.Assume.assumeTrue(ARM);
		StubTransport transport = new StubTransport();
		AtomicReference<Call> requestCall = new AtomicReference<>();
		transport.add((request, call) -> {
			requestCall.set(call);
			return response(request, 200, new byte[0]).body(ResponseBody.create(new Buffer().writeByte(1), null, -1)).build();
		});
		CancellationSignal cancel = new CancellationSignal();
		assertThrows(OperationCanceledException.class, () -> BionicSteamRuntime.downloadAndInstall(context,
			transport.client, cancel, received -> cancel.cancel()));
		assertTrue(requestCall.get().isCanceled());
		assertFalse(new File(root, ".steam-import").exists());
		assertFalse(live.exists());
		assertNull(ExtraSettingsPreferences.getBionicSteamId(context, "fixture"));
	}

	@Test public void rejectedHttpResponsesDoNotStartInstallationOrTransmitAccountDetails() {
		StubTransport transport = new StubTransport();
		transport.add((request, call) -> response(request, 302, new byte[0]).header("Location", "http://untrusted.invalid/file").build());
		transport.reply(200, new byte[] {1});
		ExtraSettingsPreferences.setBionicSteamId(context, "fixture", "76561198000000001");
		for (int i = 0; i < 2; i++) {
			assertEquals(ARM ? R.string.bionic_steam_download_failed : R.string.bionic_steam_need_compat, assertThrows(BionicSteamMode.Failure.class, () ->
				BionicSteamRuntime.downloadAndInstall(context, transport.client, new CancellationSignal(),
					bytes -> fail("Rejected response must not be staged"))).reason);
		}
		assertEquals(ARM ? 2 : 0, transport.requests.size());
		for (okhttp3.Request request : transport.requests) {
			assertEquals("https://downloads.gamenative.app/steam-androidarm64-20260709.tzst", request.url().toString());
			assertNull(request.header("Authorization"));
			assertNull(request.header("Cookie"));
		}
		assertFalse(live.exists());
	}

	@Test public void correctNamesAndSizesAloneCannotAuthorizeNativeCode() throws Exception {
		assertEquals(ARM ? R.string.bionic_steam_need_runtime : R.string.bionic_steam_need_compat,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.verifiedDirectory(context)).reason);
		Files.createDirectories(live.toPath());
		sparse("libsteamclient.so", 37_426_716);
		sparse("libsteamnetworkingsockets.so", 8_065_024);
		sparse("libtier0_s.so", 518_928);
		sparse("libvstdlib_s.so", 701_176);
		sparse("steamservice.so", 7_295_320);
		assertEquals(ARM ? R.string.bionic_steam_need_runtime : R.string.bionic_steam_need_compat,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.verifiedDirectory(context)).reason);
	}

	@Test public void missingOrUnexpectedPublishedSteamworksAbiIsRejected() throws Exception {
		File wrapper = new File(AndroidRuntimeEnvironment.publishDir(context), "Steamworks.NET.dll");
		assertEquals(ARM ? R.string.bionic_steam_need_wrapper : R.string.bionic_steam_need_compat,
			assertThrows(BionicSteamMode.Failure.class, () -> BionicSteamRuntime.verifySteamworks(context)).reason);
		Files.createDirectories(wrapper.getParentFile().toPath());
		Files.write(wrapper.toPath(), "synthetic-unrecognized-wrapper".getBytes(StandardCharsets.UTF_8));
		assertEquals(ARM ? R.string.bionic_steam_need_wrapper : R.string.bionic_steam_need_compat,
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
