package com.godot.game;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.system.OsConstants;

import org.bouncycastle.util.encoders.Hex;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Set;

/** Fixed Android arm64 client build. Only verified libraries ever leave the private staging tree. */
final class BionicSteamRuntime {
	private static final String BUILD = "steam-androidarm64-20260709";
	private static final String ARCHIVE_SHA256 = "791f676ffa0fbe49d3ed3095399a9ad7bdba9374b2212f427c92091acb2fc3d6";
	private static final long ARCHIVE_BYTES = 13_576_200;
	private static final String STEAMWORKS_SHA256 = "e1cd0bf2436cefbb8bfcfcc1cea0587e5b9c740769e8340f7b9e9de72785fcf0";
	private static final int BUFFER_SIZE = 64 * 1024;

	private record Library(String name, long length, String sha256) {}
	private static final Library[] LIBRARIES = {
		new Library("libsteamclient.so", 37_426_716, "c804d76d3b3c226edb81206b1f6b64895f67b698cac88e7dfa64f67c1f59665b"),
		new Library("libsteamnetworkingsockets.so", 8_065_024, "43ab1591f6df5e868c34c31fbe66e3f7e22c47247eaab59128f0be48102f5928"),
		new Library("libtier0_s.so", 518_928, "57809f9041fdebe9a5dae90fb1a712b6923991c13432d194057512cebaaa527b"),
		new Library("libvstdlib_s.so", 701_176, "b53508e9912ea53bb4f08831eeb01ecb102466523e25318231bacbdeb5df293b"),
		new Library("steamservice.so", 7_295_320, "86e6987d79c12c57daa70522bc4154e03d5a74b5af0bac6d4f4b872800c1e8ed")
	};

	private BionicSteamRuntime() {}

	static synchronized void install(Context context, Uri uri) throws BionicSteamMode.Failure {
		if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
			throw new BionicSteamMode.Failure(context, R.string.bionic_steam_import_failed);
		}
		File root = context.getNoBackupFilesDir();
		File stage = new File(root, ".steam-import");
		try {
			ExtraSettingsRepository.deleteTreeNoFollow(stage);
			if (!stage.mkdir()) throw new IOException("Cannot create Steam staging directory");
			try {
				File archive = new File(stage, BUILD + ".tzst");
				try (InputStream input = context.getContentResolver().openInputStream(uri);
						FileOutputStream copy = new FileOutputStream(archive)) {
					if (input == null || !matches(input, copy, ARCHIVE_BYTES, ARCHIVE_SHA256, new byte[BUFFER_SIZE])) {
						throw new IOException("Wrong Steam archive");
					}
				}
				// A valid install is immutable. Do not replace it under a running client.
				File live = new File(root, BUILD);
				if (verified(live)) return;
				Set<String> entries = new HashSet<>();
				for (Library library : LIBRARIES) entries.add("usr/lib/" + library.name());
				ArchiveExtractor.extract(archive, stage, null, null, entries);
				File ready = new File(stage, "usr/lib");
				for (Library library : LIBRARIES) {
					if (!new File(ready, library.name()).setReadOnly()) throw new IOException("Cannot protect Steam component");
				}
				if (!verified(ready)) throw new IOException("Wrong Steam components");
				// Only invalid remnants can be displaced. A single same-filesystem rename publishes all five.
				if (ModInstallStore.modeNoFollow(live) != 0 && !live.renameTo(new File(stage, "invalid"))) {
					throw new IOException("Cannot move invalid Steam install");
				}
				if (!ready.renameTo(live)) throw new IOException("Cannot publish Steam install");
			} finally {
				ExtraSettingsRepository.deleteTreeNoFollow(stage);
			}
		} catch (IOException | IllegalArgumentException | SecurityException | UnsatisfiedLinkError error) {
			// A provider exception may include its URI or other private information.
			throw new BionicSteamMode.Failure(context, R.string.bionic_steam_import_failed);
		}
	}

	static File verifiedDirectory(Context context) throws BionicSteamMode.Failure {
		File directory = new File(context.getNoBackupFilesDir(), BUILD);
		try {
			if (verified(directory)) return directory;
		} catch (IOException | SecurityException unreadable) {
			// Unreadable, missing, and modified components all require a fresh verified import.
		}
		throw new BionicSteamMode.Failure(context, R.string.bionic_steam_need_runtime);
	}

	private static boolean verified(File directory) throws IOException {
		if (!OsConstants.S_ISDIR(ModInstallStore.modeNoFollow(directory))) return false;
		String[] entries = directory.list();
		if (entries == null || entries.length != LIBRARIES.length) return false;
		byte[] buffer = new byte[BUFFER_SIZE];
		for (Library library : LIBRARIES) {
			File file = new File(directory, library.name());
			if (!OsConstants.S_ISREG(ModInstallStore.modeNoFollow(file)) || file.length() != library.length()) return false;
			try (InputStream input = new FileInputStream(file)) {
				if (!matches(input, null, library.length(), library.sha256(), buffer)) return false;
			}
		}
		return true;
	}

	static void verifySteamworks(Context context) throws BionicSteamMode.Failure {
		File wrapper = new File(context.getFilesDir(), ".godot/mono/publish/arm64/Steamworks.NET.dll");
		try {
			if (OsConstants.S_ISREG(ModInstallStore.modeNoFollow(wrapper))) {
				try (InputStream input = new FileInputStream(wrapper)) {
					if (matches(input, null, wrapper.length(), STEAMWORKS_SHA256, new byte[BUFFER_SIZE])) return;
				}
			}
		} catch (IOException | SecurityException unreadable) {
			// Never use an unverified managed ABI with the native bridge.
		}
		throw new BionicSteamMode.Failure(context, R.string.bionic_steam_need_wrapper);
	}

	private static boolean matches(InputStream input, OutputStream copy, long remaining, String expected, byte[] buffer) throws IOException {
		MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException impossible) {
			throw new AssertionError(impossible);
		}
		int count;
		while ((count = input.read(buffer)) != -1) {
			if (count > remaining) return false;
			remaining -= count;
			digest.update(buffer, 0, count);
			if (copy != null) copy.write(buffer, 0, count);
		}
		return remaining == 0 && expected.equals(Hex.toHexString(digest.digest()));
	}
}
