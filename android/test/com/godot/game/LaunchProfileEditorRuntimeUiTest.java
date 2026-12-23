package com.godot.game;

import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.RadioButton;
import android.widget.TextView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowDialog;

import java.lang.reflect.Field;

import static com.godot.game.LaunchProfileRuntimePersistenceTest.PAYLOAD;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35,
	shadows = {AndroidLinuxTestShadow.class, LaunchProfileEditorRuntimeUiTest.RuntimePackage.class})
public class LaunchProfileEditorRuntimeUiTest {
	private EditorActivity activity;
	private LaunchProfileManager profiles;

	// Exercise both APK layouts regardless of which native assets are staged for the host tests.
	@Implements(value = AndroidRuntimeEnvironment.class, isInAndroidSdk = false)
	public static class RuntimePackage {
		static boolean dual;
		@Implementation protected static boolean isDual(Context context) { return dual; }
	}

	public static class EditorActivity extends GameSettingsActivity {
		@Override public void runAsyncOperation(String busyMessage, ExtraSettingsRepository.ThrowingSupplier<String> operation) {
			try { operation.run(); } catch (Exception failure) { throw new AssertionError(failure); }
		}
		@Override public void showError(Exception exception) { throw new AssertionError(exception); }
	}

	@Before public void setup() throws Exception {
		RuntimePackage.dual = true;
		activity = Robolectric.buildActivity(EditorActivity.class).get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		profiles = LaunchProfileRuntimePersistenceTest.installPayload(activity);
		setField("launchProfileManager", profiles);
		setField("compatPackManager", new CompatPackManager(activity));
		setField("repository", new ExtraSettingsRepository(activity));
	}

	@Test public void createEditAndDuplicateKeepTheRuntimeBoundToTheRightProfile() throws Exception {
		activity.requestCreateLaunchProfile(PAYLOAD);
		assertTrue(radio(R.string.launch_profile_runtime_coreclr).isChecked());
		assertFalse(radio(R.string.launch_profile_runtime_mono).isChecked());
		click(R.string.launch_profile_runtime_mono);
		click(R.string.launch_profile_save_mode_global);
		click(android.R.string.ok);
		LaunchProfileManager.LaunchProfile mono = profiles.getSelectedProfile();
		assertTrue(mono.useMono);
		assertEquals("global", mono.saveMode);
		assertEquals("isolated", mono.modsMode);

		activity.requestEditLaunchProfile(mono.id);
		assertTrue(radio(R.string.launch_profile_runtime_mono).isChecked());
		click(R.string.launch_profile_mods_mode_global);
		click(R.string.launch_profile_save_copy);
		click(android.R.string.ok);
		LaunchProfileManager.LaunchProfile copy = profiles.getSelectedProfile();
		assertNotEquals(mono.id, copy.id);
		assertTrue(copy.useMono);
		assertEquals("global", copy.modsMode);
		assertEquals("isolated", profiles.readProfile(mono.id).modsMode);

		activity.requestEditLaunchProfile(copy.id);
		click(R.string.launch_profile_runtime_coreclr);
		click(android.R.string.ok);
		assertFalse(profiles.readProfile(copy.id).useMono);
		assertTrue(profiles.readProfile(mono.id).useMono);
	}

	@Test public void singleRuntimeEditorHidesChoiceAndPreservesDualPreference() throws Exception {
		RuntimePackage.dual = false;
		LaunchProfileManager.LaunchProfile mono = profiles.createProfile(PAYLOAD, "Mono", "global", "global",
			"", "", LaunchProfileManager.COMPAT_SELECTION_AUTO, true, true);
		activity.requestEditLaunchProfile(mono.id);
		assertNull(findText(root(), activity.getString(R.string.launch_profile_runtime_coreclr)));
		assertNull(findText(root(), activity.getString(R.string.launch_profile_runtime_mono)));
		click(R.string.launch_profile_save_mode_isolated);
		click(android.R.string.ok);
		assertTrue(profiles.readProfile(mono.id).useMono);
		assertEquals("isolated", profiles.readProfile(mono.id).saveMode);
	}

	private void setField(String name, Object value) throws Exception {
		Field field = GameSettingsActivity.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(activity, value);
	}

	private View root() {
		Dialog dialog = ShadowDialog.getLatestDialog();
		assertTrue(dialog.isShowing());
		return dialog.getWindow().getDecorView();
	}

	private RadioButton radio(int label) {
		return (RadioButton) control(label);
	}

	private void click(int label) {
		control(label).performClick();
	}

	private View control(int label) {
		String text = activity.getString(label);
		View control = findText(root(), text);
		assertNotNull(text, control);
		return control;
	}

	private static View findText(View view, String text) {
		if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) return view;
		if (view instanceof ViewGroup group) {
			for (int index = 0; index < group.getChildCount(); index++) {
				View match = findText(group.getChildAt(index), text);
				if (match != null) return match;
			}
		}
		return null;
	}
}
