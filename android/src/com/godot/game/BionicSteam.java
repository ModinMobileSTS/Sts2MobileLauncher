package com.godot.game;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import com.godot.game.steam.auth.SteamAuthStore;
import com.godot.game.steam.cloud.Sts2SteamCloudSyncManager;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.Enumeration;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owned only by a Godot activity that consumed a Steam-enabled launch ticket. */
final class BionicSteam {
	private static final AtomicBoolean CLAIMED = new AtomicBoolean();
	private final Context context;
	private final Handler main = new Handler(Looper.getMainLooper());
	private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, r -> new Thread(r, "sts2-steam-game"));
	private volatile boolean stopped;
	private boolean started;
	private int lastStatus;

	BionicSteam(Context context) {
		this.context = context.getApplicationContext();
		worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
	}

	void start(String steamId) {
		worker.execute(() -> {
			if (stopped) return;
			if (!CLAIMED.compareAndSet(false, true)) {
				notifyUser(R.string.bionic_steam_ended);
				return;
			}
			try {
				System.loadLibrary("sts2_steam");
				writeAppId(context);
				configureSystemCertificates();
				// Recheck at the point of use, even for a launch delayed after background preparation.
				BionicSteamRuntime.verifySteamworks(context);
				File libraries = BionicSteamRuntime.verifiedDirectory(context);
				SteamAuthStore.SavedAuthMaterial account = BionicSteamMode.requireAccount(context, steamId);
				String profileId = new LaunchProfileManager(context).getSelectedProfileId();
				if (!steamId.equals(ExtraSettingsPreferences.getBionicSteamId(context, profileId))) {
					throw new BionicSteamMode.Failure(context, R.string.bionic_steam_changed);
				}
				if (stopped) return;
				nativeStart(libraries.getAbsolutePath(), account.accountName, account.refreshToken, Long.parseLong(steamId));
				started = true;
				observe();
			} catch (BionicSteamMode.Failure failure) {
				nativeStop();
				notifyUser(failure.reason);
			} catch (IOException | ErrnoException | GeneralSecurityException | SecurityException error) {
				nativeStop();
				Log.w("Sts2Steam", "Steam setup failed: " + error.getClass().getSimpleName());
				notifyUser(R.string.bionic_steam_runtime_failed);
			} catch (LinkageError error) {
				Log.w("Sts2Steam", "Steam JNI unavailable: " + error.getClass().getSimpleName());
				notifyUser(R.string.bionic_steam_runtime_failed);
			}
		});
	}

	void stop() {
		stopped = true;
		worker.execute(() -> {
			if (started) nativeStop();
			worker.shutdown();
		});
	}

	private void observe() {
		if (stopped) return;
		int status = nativeStatus();
		if (status != lastStatus) {
			lastStatus = status;
			Log.i("Sts2Steam", "Client status=" + status);
			notifyUser(switch (status) {
				case 1 -> R.string.bionic_steam_starting;
				case 2 -> R.string.bionic_steam_ready;
				case -2 -> R.string.bionic_steam_login_failed;
				case -3 -> R.string.bionic_steam_pipe_failed;
				case -4 -> R.string.bionic_steam_ownership_failed;
				case -5 -> R.string.bionic_steam_disconnected;
				case -6 -> R.string.bionic_steam_ended;
				default -> R.string.bionic_steam_runtime_failed;
			});
		}
		if (status >= 0) worker.schedule(this::observe, status == 2 ? 5 : 1, TimeUnit.SECONDS);
	}

	private void notifyUser(int message) {
		main.post(() -> {
			if (!stopped) Toast.makeText(context, message, Toast.LENGTH_LONG).show();
		});
	}

	static void writeAppId(Context context) throws IOException {
		File externalFiles = context.getExternalFilesDir(null);
		if (externalFiles == null) throw new IOException("External app storage unavailable");
		File appRoot = externalFiles.getParentFile();
		File temp = File.createTempFile("steam_appid-", ".tmp", appRoot);
		try {
			try (FileOutputStream output = new FileOutputStream(temp)) {
				output.write((Sts2SteamCloudSyncManager.STS2_APP_ID + "\n").getBytes(StandardCharsets.US_ASCII));
			}
			if (!temp.renameTo(new File(appRoot, "steam_appid.txt"))) throw new IOException("Cannot install Steam app ID");
		} finally {
			temp.delete();
		}
	}

	private void configureSystemCertificates() throws GeneralSecurityException, IOException, ErrnoException {
		KeyStore store = KeyStore.getInstance("AndroidCAStore");
		store.load(null, null);
		File root = context.getNoBackupFilesDir();
		File pem = new File(root, "steam-system-ca.pem");
		File temp = File.createTempFile("steam-system-ca-", ".tmp", root);
		// Always rebuild from enabled system roots, never from user-added CAs or a previous bundle.
		try {
			byte[] begin = "-----BEGIN CERTIFICATE-----\n".getBytes(StandardCharsets.US_ASCII);
			byte[] end = "-----END CERTIFICATE-----\n".getBytes(StandardCharsets.US_ASCII);
			try (BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(temp))) {
				if (!temp.setReadOnly()) throw new IOException("Cannot protect system CA bundle");
				Enumeration<String> aliases = store.aliases();
				while (aliases.hasMoreElements()) {
					String alias = aliases.nextElement();
					if (!alias.startsWith("system:")) continue;
					Certificate certificate = store.getCertificate(alias);
					if (certificate == null) continue;
					output.write(begin);
					byte[] encoded = Base64.encode(certificate.getEncoded(), Base64.NO_WRAP);
					for (int offset = 0; offset < encoded.length; offset += 64) {
						output.write(encoded, offset, Math.min(64, encoded.length - offset));
						output.write('\n');
					}
					output.write(end);
				}
			}
			if (temp.length() == 0 || !temp.renameTo(pem)) throw new IOException("Cannot install system CA bundle");
			Os.setenv("STEAM_SSL_CERT_FILE", pem.getAbsolutePath(), true);
		} finally {
			temp.delete();
		}
	}

	private static native void nativeStart(String libDir, String account, String refreshToken, long steamId);
	private static native int nativeStatus();
	private static native void nativeStop();
}
