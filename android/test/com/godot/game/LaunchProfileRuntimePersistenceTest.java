package com.godot.game;

import android.app.Application;
import android.content.Context;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
public class LaunchProfileRuntimePersistenceTest {
	static final String PAYLOAD = "runtime-fixture";
	private Context context;
	private LaunchProfileManager profiles;

	@Before public void setup() throws Exception {
		context = RuntimeEnvironment.getApplication();
		profiles = installPayload(context);
	}

	static LaunchProfileManager installPayload(Context context) throws Exception {
		LaunchProfileManager manager = new LaunchProfileManager(context);
		File game = manager.getPayloadGameDir(PAYLOAD);
		put(new File(game, PayloadManager.PCK_FILE_NAME), "GDPCfixture");
		put(new File(game, PayloadManager.MANIFEST_FILE_NAME), "{}");
		put(new File(game, PayloadManager.STS2_DLL_PATH), "fixture");
		return manager;
	}

	@Test public void missingRuntimeKeyUsesCoreClrWithoutChangingOtherProfiles() throws Exception {
		LaunchProfileManager.LaunchProfile original = profiles.createOrSelectDefaultProfileForPayload(profiles.readPayload(PAYLOAD), true);
		assertFalse(original.useMono);
		File file = new File(original.dir, LaunchProfileManager.PROFILE_FILE_NAME);
		JSONObject legacy = new JSONObject(FileBrowserSupport.readTextFile(file));
		legacy.remove("use_mono");
		put(file, legacy.toString());
		LaunchProfileManager.LaunchProfile mono = profiles.createProfile(PAYLOAD, "Mono", "global", "global",
			"", "", LaunchProfileManager.COMPAT_SELECTION_AUTO, true, true);
		assertTrue(new JSONObject(profiles.buildSelectedLaunchContextJson()).getBoolean("use_mono"));
		profiles.selectProfile(original.id);
		assertFalse(new LaunchProfileManager(context).getSelectedProfile().useMono);
		assertFalse(new JSONObject(profiles.buildSelectedLaunchContextJson()).getBoolean("use_mono"));
		assertTrue(profiles.readProfile(mono.id).useMono);
	}

	@Test public void metadataAndCompatUpdatesPreserveRuntimeUntilExplicitlyChanged() throws Exception {
		LaunchProfileManager.LaunchProfile mono = profiles.createProfile(PAYLOAD, "Mono", "global", "global",
			"", "", LaunchProfileManager.COMPAT_SELECTION_AUTO, true, true);
		profiles.updateProfile(mono.id, PAYLOAD, "Edited", "isolated", "global", "", "", null);
		assertTrue(profiles.updateSelectedProfileCompatIf(mono.id, current -> current.useMono,
			"new-pack", "new-target", LaunchProfileManager.COMPAT_SELECTION_AUTO));
		profiles.setSelectedProfileCompatPack("manual", "other", LaunchProfileManager.COMPAT_SELECTION_MANUAL);
		LaunchProfileManager.LaunchProfile retained = new LaunchProfileManager(context).getSelectedProfile();
		assertTrue(retained.useMono);
		assertEquals("isolated", retained.saveMode);
		assertEquals("global", retained.modsMode);
		assertEquals("manual", retained.compatPackId);
		profiles.updateProfile(mono.id, PAYLOAD, retained.displayName, "global", "isolated", "", "", null, false);
		LaunchProfileManager.LaunchProfile core = profiles.readProfile(mono.id);
		assertFalse(core.useMono);
		assertEquals("manual", core.compatPackId);
		assertEquals("isolated", core.modsMode);
	}

	private static void put(File file, String content) throws Exception {
		Files.createDirectories(file.getParentFile().toPath());
		Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
	}
}
