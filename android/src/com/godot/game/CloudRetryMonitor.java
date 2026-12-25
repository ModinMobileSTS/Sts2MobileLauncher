package com.godot.game;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;

/** Observe validated default networks only while an idle launcher can own the upload dialog. */
final class CloudRetryMonitor {
	private final Handler main = new Handler(Looper.getMainLooper());
	private final Runnable resume;
	private ConnectivityManager manager;
	private ConnectivityManager.NetworkCallback callback;

	CloudRetryMonitor(Runnable resume) { this.resume = resume; }

	void start(Context context) {
		if (callback != null || !CloudSyncQueue.hasAutomatic(context)) return;
		manager = context.getSystemService(ConnectivityManager.class);
		if (manager == null) return;
		callback = new ConnectivityManager.NetworkCallback() {
			@Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
				if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
					main.post(() -> {
						if (callback != this || !network.equals(manager.getActiveNetwork())) return;
						stop();
						resume.run();
					});
				}
			}
		};
		manager.registerDefaultNetworkCallback(callback);
	}

	void stop() {
		if (callback != null) manager.unregisterNetworkCallback(callback);
		callback = null;
	}
}
