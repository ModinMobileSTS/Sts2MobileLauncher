package com.godot.game;

import android.app.Application;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.os.Looper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, application = Application.class, sdk = 35,
	shadows = {GodotMixerHostTest.Media.class, GodotMixerHostTest.Device.class})
public class GodotMixerHostTest {
	private AudioManager audio;
	private Media media;
	private final List<Integer> events = new ArrayList<>();

	@Implements(AudioDeviceInfo.class)
	public static class Device {
		int type;
		@Implementation protected int getType() { return type; }
	}

	@Implements(AudioManager.class)
	public static class Media {
		int volume, mode, checks;
		boolean fixed, recording, unavailable;
		float gain = Float.NEGATIVE_INFINITY;
		AudioDeviceInfo[] outputs;
		@Implementation protected int getStreamVolume(int stream) {
			assertEquals(AudioManager.STREAM_MUSIC, stream);
			checks++;
			if (unavailable) throw new SecurityException();
			return volume;
		}
		@Implementation protected boolean isVolumeFixed() { return fixed; }
		@Implementation protected int getMode() { return mode; }
		@Implementation protected float getStreamVolumeDb(int stream, int index, int device) { return gain; }
		@Implementation protected AudioDeviceInfo[] getDevices(int flags) {
			assertEquals(AudioManager.GET_DEVICES_OUTPUTS, flags);
			return outputs;
		}
		@Implementation protected List<AudioRecordingConfiguration> getActiveRecordingConfigurations() {
			return recording ? Collections.singletonList(null) : Collections.emptyList();
		}
	}

	@Before public void setup() {
		audio = Shadow.newInstanceOf(AudioManager.class);
		media = Shadow.extract(audio);
		route(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
	}

	private void route(int... types) {
		media.outputs = new AudioDeviceInfo[types.length];
		for (int i = 0; i < types.length; i++) {
			media.outputs[i] = Shadow.newInstanceOf(AudioDeviceInfo.class);
			Shadow.<Device>extract(media.outputs[i]).type = types[i];
		}
	}

	@Test public void neverSuppressAnAudibleOrUncertainRoute() {
		assertTrue(GodotMixerHost.isSilentSpeaker(audio));
		media.volume = 1;
		assertFalse(GodotMixerHost.isSilentSpeaker(audio));
		media.volume = 0;
		media.gain = -60f;
		assertFalse(GodotMixerHost.isSilentSpeaker(audio));
		media.gain = Float.NaN;
		assertFalse(GodotMixerHost.isSilentSpeaker(audio));
		media.gain = Float.NEGATIVE_INFINITY;
		media.recording = true;
		assertFalse(GodotMixerHost.isSilentSpeaker(audio));
		media.recording = false;
		media.mode = AudioManager.MODE_IN_CALL;
		assertFalse(GodotMixerHost.isSilentSpeaker(audio));
		media.mode = AudioManager.MODE_NORMAL;
		media.fixed = true;
		assertFalse(GodotMixerHost.isSilentSpeaker(audio));
		media.fixed = false;
		for (int type : new int[]{AudioDeviceInfo.TYPE_UNKNOWN, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
			AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLE_HEADSET,
			AudioDeviceInfo.TYPE_REMOTE_SUBMIX, AudioDeviceInfo.TYPE_HDMI}) {
			route(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, type);
			assertFalse("device type " + type, GodotMixerHost.isSilentSpeaker(audio));
		}
		route();
		assertFalse(GodotMixerHost.isSilentSpeaker(audio));
		route(AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
		assertFalse(GodotMixerHost.isSilentSpeaker(audio));
	}

	private static void advance(long ms) {
		Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
	}

	@Test public void muteOnlyWhileSubscribedAndReleaseBeforeVolumeUp() {
		var monitor = new GodotMixerHost.Monitor(() -> GodotMixerHost.isSilentSpeaker(audio), events::add);
		monitor.interactive(true);
		advance(1200);
		assertEquals(0, media.checks);
		monitor.watch(true);
		advance(500);
		assertEquals(List.of(1), events);
		monitor.releaseForKey();
		assertEquals(List.of(1, 0), events);
		media.volume = 3;
		advance(1500);
		assertEquals(List.of(1, 0), events);
		media.volume = 0;
		advance(1000);
		media.unavailable = true;
		advance(100);
		assertEquals(List.of(1, 0, 1, 0), events);
		media.unavailable = false;
		advance(1200);
		monitor.interactive(false);
		int paused = media.checks;
		advance(2000);
		assertEquals(paused, media.checks);
		monitor.interactive(true);
		advance(500);
		route(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_USB_HEADSET);
		advance(100);
		assertEquals(List.of(1, 0, 1, 0, 1, 0, 1, 0), events);
		monitor.watch(false);
		int detached = media.checks;
		advance(1500);
		assertEquals(detached, media.checks);
	}
}
