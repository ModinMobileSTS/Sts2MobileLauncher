package com.godot.game;

import android.app.Application;
import android.content.Intent;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class,
	qualifiers = "en-rUS-w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class StorageActivityTest {
	@Test public void storageMapOpensLargestFolderAndSelectsTheExactHiddenFile() throws Exception {
		File root = RuntimeEnvironment.getApplication().getFilesDir();
		File big = write(root, "mods/.large.pck", 320000);
		write(root, "mods/tiny.json", 128);
		write(root, "payloads/demo/game/game.pck", 64000);
		write(root, "instances/one/default/1/profile.save", 24000);
		write(root, "logs/godot.log", 18000);
		Intent intent;
		try (ActivityController<GameSettingsActivity> host = Robolectric.buildActivity(GameSettingsActivity.class)) {
			GameSettingsActivity launcher = host.get();
			launcher.setTheme(R.style.Theme_Sts2ExtraSettings);
			View settings = new SettingsPage(launcher, new ExtraSettingsRepository(launcher), launcher).build();
			find(settings, "System").performClick();
			find(settings, "Manage storage").performClick();
			intent = shadowOf(launcher).getNextStartedActivity();
			find(settings, launcher.getString(R.string.settings_segment_graphics)).performClick();
		}
		assertEquals(StorageActivity.class.getName(), intent.getComponent().getClassName());
		try (ActivityController<StorageActivity> host = Robolectric.buildActivity(StorageActivity.class, intent).setup()) {
			StorageActivity activity = host.get();
			View page = activity.getWindow().getDecorView();
			View explore = await(page, "Explore space map");
			assertNotNull(find(page, "Imported mods"));
			explore.performClick();
			View map = await(page, StorageTreemap.class);
			assertTrue(map.getHeight() > 100);
			for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
				MotionEvent tap = MotionEvent.obtain(0, 1, action, map.getWidth() / 2f, map.getHeight() / 2f, 0);
				map.dispatchTouchEvent(tap);
				tap.recycle();
			}
			await(page, ".large.pck");
			ListView list = (ListView) find(page, ListView.class);
			list.performItemClick(list.getChildAt(1), 1, 0);
			AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
			assertNotNull(find(dialog.getWindow().getDecorView(), "mods/.large.pck"));
			dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
			shadowOf(Looper.getMainLooper()).idle();
			Intent open = shadowOf(activity).getNextStartedActivity();
			assertEquals(big.getParent(), open.getStringExtra(FileBrowserActivity.EXTRA_INITIAL_PATH));
			try (ActivityController<FileBrowserActivity> browser = Robolectric.buildActivity(FileBrowserActivity.class, open).setup()) {
				View files = browser.get().getWindow().getDecorView();
				await(files, ".large.pck");
				await(files, browser.get().getString(R.string.file_browser_selection_title, 1));
				assertTrue(browser.get().findViewById(R.id.action_selection_delete).isShown());
			}
			activity.getOnBackPressedDispatcher().onBackPressed();
			await(page, "Space map");
			activity.getOnBackPressedDispatcher().onBackPressed();
			await(page, "Explore space map");
		}
	}

	@Test public void cleanupNeedsConfirmationAndDoesNotOptIntoLogDeletion() throws Exception {
		Application app = RuntimeEnvironment.getApplication();
		File cache = write(app.getCacheDir(), "workshop-front-v1.json", 80);
		File archive = write(app.getFilesDir(), "logs/sts22026-11-11T11.00.00.log", 80);
		try (ActivityController<StorageActivity> host = Robolectric.buildActivity(StorageActivity.class).setup()) {
			View page = host.get().getWindow().getDecorView();
			View clean = await(page, "Review cleanup");
			clean.performClick();
			ShadowDialog.getLatestDialog().cancel();
			assertTrue(cache.exists());
			clean.performClick();
			AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
			dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
			await(page, "Review cleanup").performClick();
			assertFalse(cache.exists());
			assertTrue(archive.exists());
			dialog = (AlertDialog) ShadowDialog.getLatestDialog();
			assertFalse(dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled());
			find(dialog.getWindow().getDecorView(), "Archived Godot").performClick();
			dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
			await(page, "No disposable files found");
			assertFalse(archive.exists());
		}
	}

	private static File write(File root, String name, int bytes) throws Exception {
		File file = new File(root, name);
		Files.createDirectories(file.getParentFile().toPath());
		Files.write(file.toPath(), new byte[bytes]);
		return file;
	}

	private static View await(View page, Object target) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		do {
			shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32));
			View match = find(page, target);
			if (match != null && match.getWidth() > 0) return match;
			Thread.sleep(5);
		} while (System.nanoTime() < deadline);
		throw new AssertionError("Missing " + target);
	}

	private static View find(View view, Object target) {
		if (target instanceof Class<?> type && type.isInstance(view)) return view;
		if (view instanceof TextView text && text.getText().toString().contains(target.toString())) return text;
		if (view instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); i++) {
				View result = find(group.getChildAt(i), target);
				if (result != null) return result;
			}
		}
		return null;
	}
}
