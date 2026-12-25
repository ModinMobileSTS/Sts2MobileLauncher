package com.godot.game;

import android.app.Application;
import android.content.Context;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.godot.game.LocalSaveSnapshotManager.EnabledMod;
import com.godot.game.LocalSaveSnapshotManager.Preview;
import com.godot.game.LocalSaveSnapshotManager.Snapshot;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class SaveTimelineTest {
	private Context context;
	private LocalSaveSnapshotManager manager;
	private File account;
	private File snapshots;
	private File save;

	@Before public void setup() throws Exception {
		context = RuntimeEnvironment.getApplication();
		manager = new LocalSaveSnapshotManager(context);
		LocalSaveSnapshotManager.Status status = manager.getStatus();
		account = status.accountRoot;
		snapshots = status.snapshotRoot;
		save = new File(account, "profile1/saves/progress.save");
		put(save, "{\"total_wins\":3}");
	}

	@Test public void favoritesAndLocksArePersistentIndependentAndOutsideTheRollingLimit() throws Exception {
		manager.setRetentionLimit(1);
		Snapshot manual = manager.createManualSnapshot();
		manager.setFavorite(manual, true);
		manager.setLocked(manual, true);
		Snapshot automatic = manager.createAutomaticSnapshot("clean-exit");
		manager.setLocked(automatic, true);
		manager = new LocalSaveSnapshotManager(context);
		manager.setLocked(manual, false);
		Snapshot ordinary = manager.createAutomaticSnapshot("before-launch");
		assertTrue(find(manual).favorite);
		assertFalse(find(manual).locked);
		assertTrue(find(automatic).locked);
		manager.restoreSnapshot(manual.id);
		assertFalse(new File(snapshots, ordinary.id).exists());
		assertTrue(find(manual).favorite);
		assertTrue(find(automatic).locked);
		assertTrue(manager.listSnapshots().stream().anyMatch(s -> s.reason.equals("before-restore")));
		manager.setFavorite(manual, false);
		manager.createManualSnapshot();
		assertFalse(new File(snapshots, manual.id).exists());
		assertTrue(find(automatic).locked);
		manager.setLocked(automatic, false);
		Snapshot latest = manager.createAutomaticSnapshot("clean-exit");
		assertEquals(List.of(latest.id), manager.listSnapshots().stream().map(s -> s.id).toList());
	}

	@Test public void snapshotRecordsOnlyEnabledInstalledModsFromTheSelectedScope() throws Exception {
		ExtraSettingsRepository repo = new ExtraSettingsRepository(context);
		put(new File(repo.getModsRootDir(), "global.json"), "{\"id\":\"Global\"}");
		LaunchProfileManager profiles = new LaunchProfileManager(context);
		File game = profiles.getPayloadGameDir("timeline");
		put(new File(game, "SlayTheSpire2.pck"), "synthetic-pck");
		File data = new File(game, "data_sts2_windows_x86_64");
		put(new File(data, "sts2.dll"), "synthetic-dll");
		put(new File(data, "sts2.deps.json"), "{}");
		put(new File(data, "sts2.runtimeconfig.json"), "{}");
		put(new File(game, ".payload_manifest.json"), "{\"identity\":{\"release_info\":{\"version\":\"v1.2.3\"}}}");
		profiles.createProfile("timeline", "Isolated", LaunchProfileManager.SAVE_MODE_ISOLATED, LaunchProfileManager.MODS_MODE_ISOLATED,
			"", "", LaunchProfileManager.COMPAT_SELECTION_MANUAL, true);
		assertNotEquals(account, repo.getAccountRootDir());
		put(new File(repo.getModsRootDir(), "active.json"), "{\"id\":\"Installed\",\"version\":\"1.2\"}");
		put(new File(repo.getModsRootDir(), "off.json"), "{\"id\":\"Disabled\",\"pck_name\":\"Original\"}");
		JSONObject settings = new JSONObject();
		repo.ensureModSettings(settings).put("mods_enabled", true);
		repo.setModDisabled(settings, "Original", true);
		repo.setModDisabled(settings, "NotInstalled", false);
		repo.saveSettingsJson(settings);
		Snapshot manual = manager.createManualSnapshot();
		repo.ensureModSettings(settings).put("mods_enabled", false);
		repo.saveSettingsJson(settings);
		assertTrue(manager.createAutomaticSnapshot("before-launch").enabledMods.isEmpty());
		Snapshot recorded = find(manual);
		assertEquals("v1.2.3", recorded.gameVersion);
		assertEquals(List.of(new EnabledMod("Installed", "1.2")), recorded.enabledMods);
	}

	@Test public void damagedParsedSaveIsVisibleButCannotReplaceOrPruneLiveData() throws Exception {
		manager.setRetentionLimit(1);
		put(save, "{\"total_wins\":");
		Snapshot damaged = manager.createManualSnapshot();
		put(save, "{\"total_wins\":7}");
		Preview preview = manager.preview(damaged);
		assertTrue(preview.archived().hasDamage());
		assertFalse(preview.local().hasDamage());
		assertThrows(IOException.class, () -> manager.restorePreview(preview));
		assertThrows(IOException.class, () -> manager.restoreSnapshot(damaged.id));
		assertEquals("{\"total_wins\":7}", read(save));
		assertEquals(List.of(damaged.id), manager.listSnapshots().stream().map(s -> s.id).toList());
	}

	@Test public void previewCannotAuthorizeAnotherAccountOrAnArchiveReplacedWithAnotherValidZip() throws Exception {
		Snapshot original = manager.createManualSnapshot();
		Preview preview = manager.preview(original);
		put(save, "{\"total_wins\":5}");
		Snapshot replacement = manager.createManualSnapshot();
		put(save, "{\"total_wins\":9}");
		File otherAccount = new File(account.getParentFile(), "0/profile1/saves/progress.save");
		put(otherAccount, "{}");
		assertThrows(IOException.class, () -> manager.restorePreview(preview));
		assertEquals("{}", read(otherAccount));
		ExtraSettingsRepository.deleteTreeNoFollow(new File(account.getParentFile(), "0"));
		Files.copy(new File(snapshots, replacement.id).toPath(), new File(snapshots, original.id).toPath(), StandardCopyOption.REPLACE_EXISTING);
		assertThrows(IOException.class, () -> manager.restorePreview(preview));
		assertEquals("{\"total_wins\":9}", read(save));
		assertEquals(2, manager.listSnapshots().size());
	}

	@Test public void symlinksCannotRedirectSnapshotPublicationOrAccountRestore() throws Exception {
		Snapshot snapshot = manager.createManualSnapshot();
		File link = new File(account, "linked");
		Files.createSymbolicLink(link.toPath(), snapshots.toPath());
		assertThrows(IOException.class, () -> manager.createManualSnapshot());
		assertThrows(IOException.class, () -> manager.restoreSnapshot(snapshot.id));
		assertTrue(Files.isSymbolicLink(link.toPath()));
		Files.delete(link.toPath());
		Files.createSymbolicLink(new File(snapshots, "link.zip").toPath(), new File(snapshots, snapshot.id).toPath());
		assertThrows(IOException.class, () -> manager.restoreSnapshot("link.zip"));
		assertEquals("{\"total_wins\":3}", read(save));
	}

	@Test public void timelineDisplaysBrokenArchivesAndNeverOffersRestoreForMalformedSaveData() throws Exception {
		put(save, "{");
		manager.createManualSnapshot();
		put(new File(snapshots, "truncated.zip"), "no central directory");
		try (ActivityController<AppCompatActivity> host = Robolectric.buildActivity(AppCompatActivity.class)) {
			AppCompatActivity activity = host.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			host.setup();
			ArrayDeque<Runnable> work = new ArrayDeque<>();
			View card = new SaveTimeline(activity, noActions(), work::add).buildCard();
			activity.setContentView(card);
			finish(work);
			click(card, R.string.save_timeline_title);
			finish(work);
			AlertDialog timeline = (AlertDialog) ShadowDialog.getLatestDialog();
			View root = timeline.getWindow().getDecorView();
			assertNotNull(findText(root, "truncated.zip"));
			click(root, R.string.save_timeline_lock);
			finish(work);
			assertTrue(manager.listSnapshots().get(0).locked);
			click(root, R.string.save_timeline_preview);
			finish(work);
			AlertDialog preview = (AlertDialog) ShadowDialog.getLatestDialog();
			View body = preview.getWindow().getDecorView();
			assertNotNull(findText(body, context.getString(R.string.save_timeline_damaged)));
			assertNull(findText(body, context.getString(R.string.local_save_snapshot_restore)));
			preview.dismiss();
			timeline.dismiss();
		}
	}

	@Test public void comparingAndCancellingDoesNotRestoreAndConfirmationMakesARecoveryPoint() throws Exception {
		manager.createManualSnapshot();
		put(save, "{\"total_wins\":9}");
		try (ActivityController<AppCompatActivity> host = Robolectric.buildActivity(AppCompatActivity.class)) {
			AppCompatActivity activity = host.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			host.setup();
			ArrayDeque<Runnable> work = new ArrayDeque<>();
			ExtraSettingsActions actions = (ExtraSettingsActions) Proxy.newProxyInstance(ExtraSettingsActions.class.getClassLoader(),
				new Class<?>[]{ExtraSettingsActions.class}, (proxy, method, args) -> {
					assertEquals("runAsyncOperation", method.getName());
					ExtraSettingsRepository.ThrowingSupplier<?> restore = (ExtraSettingsRepository.ThrowingSupplier<?>) args[1];
					work.add(() -> {
						try { restore.run(); } catch (Exception error) { throw new AssertionError(error); }
					});
					return null;
				});
			View card = new SaveTimeline(activity, actions, work::add).buildCard();
			activity.setContentView(card);
			finish(work);
			click(card, R.string.save_timeline_title);
			finish(work);
			View timeline = ShadowDialog.getLatestDialog().getWindow().getDecorView();
			for (int button : new int[] { AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE }) {
				click(timeline, R.string.save_timeline_preview);
				finish(work);
				AlertDialog preview = (AlertDialog) ShadowDialog.getLatestDialog();
				preview.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
				shadowOf(Looper.getMainLooper()).idle();
				AlertDialog confirmation = (AlertDialog) ShadowDialog.getLatestDialog();
				assertNotSame(preview, confirmation);
				assertTrue(work.isEmpty());
				assertEquals("{\"total_wins\":9}", read(save));
				confirmation.getButton(button).performClick();
				shadowOf(Looper.getMainLooper()).idle();
				if (button == AlertDialog.BUTTON_NEGATIVE) assertTrue(work.isEmpty());
			}
			finish(work);
			assertEquals("{\"total_wins\":3}", read(save));
			Snapshot safety = manager.listSnapshots().stream().filter(s -> s.reason.equals("before-restore")).findFirst().orElseThrow();
			manager.restorePreview(manager.preview(safety));
			assertEquals("{\"total_wins\":9}", read(save));
		}
	}

	private static ExtraSettingsActions noActions() {
		return (ExtraSettingsActions) Proxy.newProxyInstance(ExtraSettingsActions.class.getClassLoader(), new Class<?>[]{ExtraSettingsActions.class},
			(proxy, method, args) -> { throw new AssertionError("Unexpected action: " + method.getName()); });
	}

	private static void finish(ArrayDeque<Runnable> work) throws Exception {
		FutureTask<Void> task = new FutureTask<>(work.remove(), null);
		new Thread(task).start();
		task.get(5, TimeUnit.SECONDS);
		shadowOf(Looper.getMainLooper()).idle();
	}

	private void click(View root, int label) {
		View button = findText(root, context.getString(label), true);
		assertNotNull(context.getString(label), button);
		assertTrue(button.performClick());
	}

	private static TextView findText(View root, String text) {
		return findText(root, text, false);
	}

	private static TextView findText(View root, String text, boolean exact) {
		if (root instanceof TextView label && (exact ? text.contentEquals(label.getText()) : label.getText().toString().contains(text))) return label;
		if (root instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); i++) {
				TextView result = findText(group.getChildAt(i), text, exact);
				if (result != null) return result;
			}
		}
		return null;
	}

	private Snapshot find(Snapshot snapshot) {
		return manager.listSnapshots().stream().filter(s -> s.id.equals(snapshot.id)).findFirst().orElseThrow();
	}

	private static void put(File file, String value) throws IOException {
		Files.createDirectories(file.getParentFile().toPath());
		Files.write(file.toPath(), value.getBytes(StandardCharsets.UTF_8));
	}

	private static String read(File file) throws IOException {
		return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
	}
}
