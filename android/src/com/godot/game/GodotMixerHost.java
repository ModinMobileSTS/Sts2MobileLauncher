package com.godot.game;

import android.app.Activity;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import org.godotengine.godot.Godot;
import org.godotengine.godot.plugin.GodotPlugin;
import org.godotengine.godot.plugin.SignalInfo;
import org.godotengine.godot.plugin.UsedByGodot;

import java.util.Collections;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** Read-only speaker status. Binder calls stay off the render and audio threads. */
public final class GodotMixerHost extends GodotPlugin {
	private static final String SIGNAL = "android_silent_speaker";
	private final Monitor monitor;
	private boolean resumed;
	private boolean destroyed;

	GodotMixerHost(Godot godot) {
		super(godot);
		monitor = new Monitor(this::silentSpeaker, value -> emitSignal(SIGNAL, value));
	}

	@Override public String getPluginName() { return "GodotMixerHost"; }

	@Override public Set<SignalInfo> getPluginSignals() {
		return Collections.singleton(new SignalInfo(SIGNAL, Integer.class));
	}

	// Older compatibility packs never subscribe and incur no sampling work.
	@UsedByGodot
	public void watchSpeaker(boolean enabled) {
		runOnHostThread(() -> {
			if (!destroyed) monitor.watch(enabled);
		});
	}

	@Override public void onMainResume() {
		resumed = true;
		Activity activity = getActivity();
		onWindowFocusChanged(activity != null && activity.hasWindowFocus());
	}

	void onWindowFocusChanged(boolean hasFocus) {
		monitor.interactive(resumed && hasFocus);
	}

	@Override public void onMainPause() {
		resumed = false;
		monitor.interactive(false);
	}

	@Override public void onMainDestroy() {
		destroyed = true;
		monitor.watch(false);
	}

	void onVolumeKey(int key) {
		if (key == KeyEvent.KEYCODE_VOLUME_UP || key == KeyEvent.KEYCODE_VOLUME_MUTE) monitor.releaseForKey();
	}

	private boolean silentSpeaker() {
		Activity activity = getActivity();
		return activity != null && isSilentSpeaker(activity.getSystemService(AudioManager.class));
	}

	static boolean isSilentSpeaker(AudioManager audio) {
		if (Build.VERSION.SDK_INT < 28 || audio == null) return false;
		try {
			if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) != 0 ||
				audio.isVolumeFixed() || audio.getMode() != AudioManager.MODE_NORMAL ||
				!audio.getActiveRecordingConfigurations().isEmpty()) return false;
			// Use the raw list: a remote submix is a possible capture, not a speaker.
			AudioDeviceInfo[] devices = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
			boolean speaker = false;
			for (AudioDeviceInfo device : devices) {
				int type = device.getType();
				if (type == AudioDeviceInfo.TYPE_TELEPHONY) continue;
				if (type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE &&
					type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return false;
				if (audio.getStreamVolumeDb(AudioManager.STREAM_MUSIC, 0, type) != Float.NEGATIVE_INFINITY) return false;
				speaker |= type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
			}
			return speaker;
		} catch (RuntimeException unavailable) {
			// Vendor audio services can reject gain queries or disappear on a route change.
			return false;
		}
	}

	static final class Monitor implements Runnable {
		private final Handler main = new Handler(Looper.getMainLooper());
		private final BooleanSupplier check;
		private final IntConsumer report;
		private boolean subscribed;
		private boolean active;
		private boolean silent;

		Monitor(BooleanSupplier check, IntConsumer report) {
			this.check = check;
			this.report = report;
		}

		void watch(boolean enable) {
			subscribed = enable;
			reschedule();
		}

		void interactive(boolean interactive) {
			active = interactive;
			reschedule();
		}

		void releaseForKey() {
			if (silent) {
				publish(false);
				reschedule();
			}
		}

		private void reschedule() {
			main.removeCallbacks(this);
			if (active && subscribed) main.postDelayed(this, 250);
			else publish(false);
		}

		@Override public void run() {
			publish(check.getAsBoolean());
			// Also catch changes made outside the activity, including hardware routes.
			main.postDelayed(this, silent ? 80 : 1000);
		}

		private void publish(boolean value) {
			if (silent == value) return;
			silent = value;
			report.accept(value ? 1 : 0);
		}
	}
}
