package com.godot.game;

import android.Manifest;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Looper;
import android.view.View;

import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.RecyclerView;

import com.godot.game.SteamWorkshopActivity.DownloadTask;
import com.godot.game.SteamWorkshopActivity.PendingDownload;
import com.godot.game.steam.auth.SteamAuthPreferencesShadow;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowLog;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import kotlin.Unit;
import kotlin.jvm.functions.Function1;
import top.apricityx.workshop.workshop.SpireSupplyStationClient;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, application = Application.class,
	shadows = { AndroidLinuxTestShadow.class, SteamAuthPreferencesShadow.class,
		SteamWorkshopTransferServiceTest.Catalog.class, SteamWorkshopTransferServiceTest.OfflineDownload.class },
	instrumentedPackages = { "com.godot.game.steam.auth" })
@LooperMode(LooperMode.Mode.PAUSED)
public class SteamWorkshopTransferServiceTest {
	private static final String ID = "95001";
	private static final AtomicInteger starts = new AtomicInteger();
	private static final AtomicInteger exits = new AtomicInteger();
	private static volatile CountDownLatch allowCheck;
	private static volatile CountDownLatch allowProgress;
	private static volatile CountDownLatch allowDownload;
	private static volatile boolean missingDownload;
	private static volatile boolean failBranchLookup;
	private Application app;
	private WorkshopTransfers work;
	private SteamWorkshopLibrary library;
	private ExtraSettingsRepository repository;
	private ActivityController<SteamWorkshopActivity> host;
	private ServiceController<WorkshopDownloadService> service;
	private int startId;

	// Only the network is replaced; readiness, staging, conflict scans, commit and the index are real.
	@Implements(value = SteamWorkshopCatalog.class, isInAndroidSdk = false)
	public static class Catalog {
		@Implementation protected SteamWorkshopCatalog.SearchResult search(String query, int page, int size,
			SteamWorkshopCatalog.SortOption sort, SteamWorkshopCatalog.TimeWindow time) {
			List<SteamWorkshopCatalog.Item> items = new ArrayList<>();
			for (int id = 95001; id <= 95016; id++) items.add(item(Integer.toString(id)));
			return new SteamWorkshopCatalog.SearchResult(items.size(), page, items);
		}

		@Implementation protected List<SteamWorkshopCatalog.RequiredItem> loadPrerequisites(SteamWorkshopCatalog.Item item) throws InterruptedException {
			assertNotSame(Looper.getMainLooper(), Looper.myLooper());
			assertTrue(allowCheck.await(10, TimeUnit.SECONDS));
			return Collections.emptyList();
		}
	}

	@Implements(value = SteamWorkshopDownloader.class, isInAndroidSdk = false)
	public static class OfflineDownload {
		@Implementation protected List<SteamWorkshopDownloader.BranchOption> loadBranchOptions(SteamWorkshopCatalog.Item item, boolean station) {
			return Collections.singletonList(option("public", station ? SpireSupplyStationClient.SOURCE : "steam"));
		}

		@Implementation protected SteamWorkshopDownloader.BranchOption loadBranchOption(SteamWorkshopCatalog.Item item, String branch) throws IOException {
			if (failBranchLookup) throw new java.net.SocketTimeoutException("https://example.invalid/?token=private-branch");
			return option(branch, "steam");
		}

		@Implementation protected SteamWorkshopDownloader.Result download(SteamWorkshopCatalog.Item item,
			SteamWorkshopDownloader.BranchOption option, Function1<SteamWorkshopDownloader.Progress, Unit> listener,
			SteamWorkshopDownloader.CancellationToken token) throws Exception {
			starts.incrementAndGet();
			try {
				assertTrue(allowProgress.await(10, TimeUnit.SECONDS));
				listener.invoke(new SteamWorkshopDownloader.Progress(37, "Receiving", 37, 100, false));
				if (!allowDownload.await(12, TimeUnit.SECONDS)) throw new IOException("Download fixture was not released");
				token.throwIfCancelled();
				File root = new File(RuntimeEnvironment.getApplication().getFilesDir(), "workshop/downloads");
				Files.createDirectories(root.toPath());
				File output = Files.createTempDirectory(root.toPath(), item.getPublishedFileId() + "-").toFile();
				if (missingDownload) Files.delete(output.toPath());
				else writeMod(output, item.getPublishedFileId(), "2");
				return new SteamWorkshopDownloader.Result(item, output, option.getBranch(), "21", "", option.getSource(), "", "", "");
			} finally {
				exits.incrementAndGet();
			}
		}
	}

	@Before public void setUp() throws Exception {
		starts.set(0);
		exits.set(0);
		allowCheck = new CountDownLatch(1);
		allowProgress = new CountDownLatch(0);
		allowDownload = new CountDownLatch(1);
		missingDownload = false;
		failBranchLookup = false;
		app = RuntimeEnvironment.getApplication();
		shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
		SteamWorkshopPreferences.setDownloadBranchMode(app, SteamWorkshopPreferences.BRANCH_MODE_PUBLIC);
		SteamWorkshopPreferences.setDownloadGroup(app, "workshop");
		SteamWorkshopPreferences.setAutoCheckUpdatesEnabled(app, false);
		SteamWorkshopPreferences.setSupplyStationEnabled(app, false);
		library = new SteamWorkshopLibrary(app);
		repository = new ExtraSettingsRepository(app);
		work = WorkshopTransfers.get(app);
		open(null);
	}

	@After public void tearDown() throws Exception {
		allowCheck.countDown();
		allowProgress.countDown();
		allowDownload.countDown();
		if (host != null) host.close();
		if (service != null) service.destroy();
		finishCleanup();
	}

	@Test @Config(qualifiers = "en-rUS-w800dp-h960dp-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void startingAndCancellingADownloadKeepsTheNeighborFocusedAndTheGridStill() throws Exception {
		RecyclerView list = (RecyclerView) field("searchList");
		String download = app.getString(R.string.workshop_download_and_import);
		String cancel = app.getString(R.string.workshop_cancel_download);
		String history = app.getString(R.string.workshop_change_notes);
		await(() -> list.findViewHolderForAdapterPosition(1) != null && find(list, download) != null);
		View first = list.findViewHolderForAdapterPosition(0).itemView;
		View second = list.findViewHolderForAdapterPosition(1).itemView;
		View neighbor = find(second, download);
		View notes = find(first, history);
		int bottom = first.getBottom();
		assertTrue(neighbor.requestFocusFromTouch());
		assertTrue(find(first, download).performClick());
		await(() -> find(first, cancel) != null);
		assertTrue(neighbor.hasFocus());
		assertSame(notes, find(first, history));
		assertEquals(bottom, first.getBottom());

		allowCheck.countDown();
		await(work::hasService);
		startService();
		await(() -> work.tasks.get(ID) != null && work.tasks.get(ID).percent == 37 && find(first, cancel) != null);
		assertTrue(neighbor.hasFocus());
		assertSame(notes, find(first, history));
		assertEquals(bottom, first.getBottom());
		assertTrue(find(first, cancel).performClick());
		await(() -> work.tasks.isEmpty() && find(first, download) != null && exits.get() == 1);
		assertTrue(neighbor.hasFocus());
		assertFalse(work.hasService());
	}

	@Test @Config(qualifiers = "en-rUS-w360dp-h800dp-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void visibleProgressFollowsTheTaskAcrossScreensAndStopsOnlyThatAttempt() throws Exception {
		allowProgress = new CountDownLatch(1);
		enqueue(request(ID, "public", "steam"));
		startService();
		RecyclerView list = (RecyclerView) field("searchList");
		RecyclerView downloads = (RecyclerView) field("downloadsList");
		String cancel = app.getString(R.string.workshop_cancel_download);
		String progress = app.getString(R.string.workshop_download_progress_line, 37, "Receiving");
		await(() -> starts.get() == 1 && find(list, cancel) != null);
		View firstStop = find(list, cancel);
		list.scrollToPosition(list.getAdapter().getItemCount() - 1);
		await(() -> find(list, cancel) == null && find(list, "Test 95016") != null);
		list.scrollToPosition(0);
		await(() -> find(list, cancel) != null);
		call("showDownloads", new Class<?>[0]);
		await(() -> find(downloads, app.getString(R.string.workshop_status_downloading)) != null);
		allowProgress.countDown();
		await(() -> find(downloads, progress) != null);
		assertTrue(find(downloads, cancel).performClick());
		await(() -> exits.get() == 1 && find(downloads, progress) == null);
		enqueue(request(ID, "public-beta", "steam"));
		startService();
		await(() -> starts.get() == 2 && find(downloads, progress) != null);
		host.get().onBackPressed();
		await(() -> find(list, cancel) != null);
		firstStop.performClick();
		assertEquals("public-beta", work.tasks.get(ID).selectedOption.getBranch());
		assertTrue(find(list, cancel).performClick());
		await(() -> exits.get() == 2 && find(list, cancel) == null);
		assertTrue(work.tasks.isEmpty());
	}

	private static View find(View root, String label) {
		ArrayList<View> matches = new ArrayList<>();
		root.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT | View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
		for (View match : matches) if (match.isShown()) return match;
		return null;
	}

	@Test public void queuedSelectionsRunPastDestructionAndReattachWithLiveProgress() throws Exception {
		for (int id = 95001; id <= 95007; id++) enqueue(request(Integer.toString(id), "public", "steam"));
		destroyHost(); // Hand-off must survive even before Android delivers onStartCommand.
		startService();
		await(() -> starts.get() == 5 && work.tasks.values().stream().allMatch(task -> task.percent == 37));
		assertEquals(2, work.queue.size());
		DownloadTask first = work.tasks.get(ID);
		Intent open = shadowOf(progress().contentIntent).getSavedIntent();
		assertTrue(open.getBooleanExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, false));
		open(open);
		assertEquals(2, ((View) field("screenHost")).getTag());
		assertSame(first, ((Map<?, ?>) field("downloadTasks")).get(ID));
		assertEquals(37, first.percent);
		assertEquals(2, ((List<?>) field("pendingDownloadQueue")).size());
		destroyHost();
		allowDownload.countDown();
		await(() -> !work.hasService() && work.tasks.isEmpty());
		assertEquals(7, starts.get());
		assertEquals(7, library.listEntries().size());
		for (SteamWorkshopLibrary.Entry entry : library.listEntries()) {
			assertEquals("public", entry.workshopBranch);
			assertEquals("2", repository.listInstalledModManifestsUnder(new File(entry.installedRootPath)).get(0).version);
		}
		assertTrue(shadowOf(service.get()).isStoppedBySelf());
	}

	@Test @Config(qualifiers = "en-rUS-w360dp-h800dp-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void missingStationPayloadAfterTransferReportsLocalImportNotAuthorization() throws Exception {
		SteamWorkshopPreferences.setSupplyStationEnabled(app, true);
		missingDownload = true;
		enqueue(request(ID, "public-beta", SpireSupplyStationClient.SOURCE));
		startService();
		allowDownload.countDown();
		await(() -> dialog() != null && !work.hasService());
		View message = dialog().getWindow().getDecorView();
		assertNotNull(find(message, app.getString(R.string.workshop_import_failed)));
		assertNotNull(find(message, app.getString(R.string.workshop_download_missing_directory)));
		assertTrue(ShadowLog.getLogsForTag("STS2Workshop").stream()
			.anyMatch(line -> line.msg.contains("stage=import source=station item=" + ID)));
		assertNull(find(message, app.getString(R.string.workshop_download_login_hint)));
		assertTrue(library.listEntries().isEmpty());
	}

	@Test public void fixedBranchFailureIsDiagnosedBeforeStagingWithoutExposingRequestText() throws Exception {
		failBranchLookup = true;
		enqueue(new PendingDownload(item(ID), new SteamWorkshopDownloader.BranchOption(
			"public", "", "", "", "", "", "", 0L, "", 0L), false));
		startService();
		await(() -> dialog() != null && !work.hasService());
		assertEquals(0, starts.get());
		List<ShadowLog.LogItem> lines = ShadowLog.getLogsForTag("STS2Workshop");
		assertTrue(lines.stream().anyMatch(line -> line.msg.contains("stage=branch source=steam item=" + ID) && line.msg.contains("timeout")));
		assertFalse(lines.stream().anyMatch(line -> line.msg.contains("private-branch") || line.throwable != null));
		assertNull(find(dialog().getWindow().getDecorView(), "private-branch"));
	}

	@Test @Config(qualifiers = "en-rUS-w360dp-h800dp-mdpi") @GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void disabledStationUpdateWithNoRealBranchAsksForSteamBranchInsteadOfUsingSentinel() throws Exception {
		String legacy = SpireSupplyStationClient.LEGACY_DEFAULT_BRANCH;
		File target = repository.getWorkshopItemInstallDir("workshop", ID, legacy);
		writeMod(target, ID, "1");
		library.recordInstall(item(ID), target, repository.listInstalledModManifestsUnder(target),
			new SteamWorkshopLibrary.InstallContext(legacy, "manual", "", "", "", "17", SpireSupplyStationClient.SOURCE, "", "", ""));
		library.updateCheckResults(Map.of(ID, new SteamWorkshopCatalog.Item(2868840, ID, "Demo", "", "", "", 0L, 0L, 0, 0, 5L)));
		destroyHost();
		open(new Intent().putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true));
		View list = (View) field("downloadsList");
		String update = app.getString(R.string.workshop_redownload);
		await(() -> find(list, update) != null);
		find(list, update).performClick();
		AlertDialog source = (AlertDialog) field("localActionDialog");
		assertEquals("Steam", source.getButton(DialogInterface.BUTTON_POSITIVE).getText().toString());
		source.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
		await(() -> field("localActionDialog") != source && field("localActionDialog") != null && !(boolean) field("busy"));
		AlertDialog chooser = (AlertDialog) field("localActionDialog");
		assertNotNull(find(chooser.getWindow().getDecorView(), app.getString(R.string.workshop_branch_dialog_title)));
		assertFalse(work.hasService());
		chooser.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
		await(() -> work.tasks.isEmpty() && work.queue.isEmpty());
		assertEquals(legacy, library.listEntries().get(0).workshopBranch);
		assertEquals(0, starts.get());
	}

	@Test public void switchingSourceDoesNotApproveConflictsOrReplaceTheIndexBeforeCommit() throws Exception {
		File target = repository.getWorkshopItemInstallDir("workshop", ID, "public-beta");
		writeMod(target, ID, "1");
		SteamWorkshopLibrary.Entry original = library.recordInstall(item(ID), target, repository.listInstalledModManifestsUnder(target),
			new SteamWorkshopLibrary.InstallContext("public-beta", "manual", "", "", "", "17", SpireSupplyStationClient.SOURCE, "", "", ""));
		enqueue(new PendingDownload(item(ID), option("public-beta", "steam"), false, original));
		startService();
		allowDownload.countDown();
		await(() -> dialog() != null && !work.hasService());
		assertNotNull(work.tasks.get(ID).pendingImport.conflicts);
		assertEquals(SpireSupplyStationClient.SOURCE, library.listEntries().get(0).resolutionSource);
		assertEquals("1", repository.listInstalledModManifestsUnder(target).get(0).version);
		dialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick();
		await(work::hasService);
		startService();
		await(() -> !work.hasService() && work.tasks.isEmpty());
		assertEquals(1, starts.get());
		assertEquals(1, library.listEntries().size());
		SteamWorkshopLibrary.Entry updated = library.listEntries().get(0);
		assertEquals("steam", updated.resolutionSource);
		assertEquals("public-beta", updated.workshopBranch);
		assertEquals("2", repository.listInstalledModManifestsUnder(target).get(0).version);
	}

	@Test public void missingRecordNeverApprovesAConflictAndChangedApprovalIsShownAgain() throws Exception {
		File local = new File(repository.getModsRootDir(), "manual");
		writeMod(local, ID, "1");
		File target = repository.getWorkshopItemInstallDir("workshop", ID, "public");
		Files.createDirectories(target.toPath());
		SteamWorkshopLibrary.Entry missing = library.recordInstall(item(ID), target, Collections.emptyList());
		Files.delete(target.toPath());
		call("downloadWorkshopUpdate", new Class<?>[] { SteamWorkshopLibrary.Entry.class, SteamWorkshopCatalog.Item.class }, missing, item(ID));
		startService();
		await(() -> starts.get() == 1);
		destroyHost();
		allowDownload.countDown();
		await(() -> !work.hasService());
		DownloadTask task = work.tasks.get(ID);
		assertNotNull(task);
		assertNotNull(task.pendingImport.conflicts);
		assertTrue(shadowOf(service.get()).isStoppedBySelf());
		File output = task.pendingImport.result.getOutputDir();
		Method cleanup = SteamWorkshopDownloadCleaner.class.getDeclaredMethod("cleanupDownloadsDirectory", Context.class);
		cleanup.setAccessible(true);
		cleanup.invoke(null, app);
		assertTrue(output.isDirectory());
		assertEquals("1", repository.listInstalledModManifestsUnder(local).get(0).version);
		assertFalse(target.exists());
		Notification review = shadowOf(app.getSystemService(NotificationManager.class)).getAllNotifications().stream()
			.filter(n -> (n.flags & Notification.FLAG_AUTO_CANCEL) != 0).findFirst().orElseThrow();
		open(shadowOf(review.contentIntent).getSavedIntent());
		await(() -> dialog() != null);
		AlertDialog first = dialog();
		View staleApprove = first.getButton(DialogInterface.BUTTON_POSITIVE);
		host.pause();
		staleApprove.performClick();
		shadowOf(Looper.getMainLooper()).idle();
		assertFalse(work.hasService());
		host.resume();
		await(() -> dialog() != null && dialog() != first);
		writeMod(local, ID, "3");
		dialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick();
		await(work::hasService);
		startService();
		await(() -> !work.hasService() && dialog() != null);
		assertEquals("3", task.pendingImport.conflicts.get(0).existingEntries.get(0).version);
		assertFalse(target.exists());
		dialog().getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
		await(() -> work.tasks.isEmpty());
		finishCleanup();
		assertFalse(output.exists());
		assertEquals("3", repository.listInstalledModManifestsUnder(local).get(0).version);
		assertFalse(target.exists());
	}

	@Test public void aMatchingUpdateStillRequiresConsentForAnUnrelatedInstalledCopy() throws Exception {
		File target = repository.getWorkshopItemInstallDir("workshop", ID, "public");
		File manual = new File(repository.getModsRootDir(), "manual");
		writeMod(target, ID, "1");
		writeMod(manual, ID, "3");
		SteamWorkshopLibrary.Entry entry = library.recordInstall(item(ID), target, repository.listInstalledModManifestsUnder(target));
		call("downloadWorkshopUpdate", new Class<?>[] { SteamWorkshopLibrary.Entry.class, SteamWorkshopCatalog.Item.class }, entry, item(ID));
		startService();
		allowDownload.countDown();
		await(() -> dialog() != null && !work.hasService());
		List<ExtraSettingsRepository.ModEntry> conflicting = work.tasks.get(ID).pendingImport.conflicts.get(0).existingEntries;
		assertEquals(1, conflicting.size());
		assertEquals(manual, conflicting.get(0).directory());
		assertEquals("1", repository.listInstalledModManifestsUnder(target).get(0).version);
		dialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick();
		await(work::hasService);
		destroyHost();
		startService();
		await(() -> !work.hasService());
		assertEquals(1, starts.get());
		assertEquals("2", repository.listInstalledModManifestsUnder(target).get(0).version);
		assertTrue(repository.listInstalledModManifestsUnder(manual).isEmpty());
	}

	@Test public void anUnchosenBranchSurvivesReentryWithoutStartingAnyTransfer() throws Exception {
		enqueue(request(ID, "", ""));
		await(() -> field("localActionDialog") != null && !(boolean) field("busy"));
		assertFalse(work.hasService());
		destroyHost();
		assertEquals(1, work.queue.size());
		open(null);
		await(() -> field("localActionDialog") != null && !(boolean) field("busy"));
		AlertDialog chooser = (AlertDialog) field("localActionDialog");
		assertTrue(chooser.isShowing());
		chooser.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
		await(() -> work.queue.isEmpty() && work.tasks.isEmpty());
		assertEquals(0, starts.get());
		assertFalse(work.hasService());
	}

	@Test public void busyInstallDefersImportUntilRealReadinessWithoutDownloadingTwice() throws Exception {
		enqueue(request(ID, "public", "steam"));
		startService();
		await(() -> starts.get() == 1);
		host.pause();
		ModInstallStore store = new ModInstallStore(app.getFilesDir(), repository.getModsRootDir());
		try (ModInstallStore.Transaction lock = store.beginRemoval(Collections.emptyList(), "")) {
			allowDownload.countDown();
			await(() -> !work.hasService());
			assertTrue(work.tasks.get(ID).pendingImport.waitingForReadiness);
			host.resume();
			await(() -> ((View) field("localNotice")).getVisibility() == View.VISIBLE);
			assertFalse((boolean) field("libraryReady"));
			assertTrue(library.listEntries().isEmpty());
			lock.commit();
		}
		await(work::hasService);
		startService();
		await(() -> work.tasks.isEmpty());
		assertEquals(1, starts.get());
		assertEquals(ID, library.listEntries().get(0).publishedFileId);
	}

	@Test public void aProfileSwitchWhileDownloadingCannotInstallInTheNewRoot() throws Exception {
		enqueue(request(ID, "public", "steam"));
		startService();
		await(() -> starts.get() == 1);
		destroyHost();
		File oldRoot = repository.getModsRootDir();
		LaunchProfileManager profiles = new LaunchProfileManager(app);
		File game = profiles.getPayloadGameDir("transfer-fixture");
		write(new File(game, PayloadManager.PCK_FILE_NAME), "fixture");
		write(new File(game, PayloadManager.STS2_DLL_PATH), "fixture");
		write(new File(game, PayloadManager.MANIFEST_FILE_NAME), "{\"identity\":{\"release_info\":{\"version\":\"fixture\"}}}");
		profiles.createProfile("transfer-fixture", "Isolated", "global", "isolated", "", "", LaunchProfileManager.COMPAT_SELECTION_MANUAL, true);
		assertNotEquals(oldRoot, repository.getModsRootDir());
		allowDownload.countDown();
		await(() -> !work.hasService());
		assertEquals(app.getString(R.string.workshop_local_files_other_scope), work.notices.getFirst().error.getMessage());
		assertTrue(library.listEntries().isEmpty());
		assertFalse(repository.getWorkshopItemInstallDir("workshop", ID, "public").exists());
		assertFalse(new File(oldRoot, "workshop/public/" + ID).exists());
	}

	@Test public void notificationStopsQueuedAndRunningWorkButCannotCancelAnotherSession() throws Exception {
		for (int id = 95001; id <= 95006; id++) enqueue(request(Integer.toString(id), "public", "steam"));
		startService();
		await(() -> starts.get() == 5);
		Intent stop = shadowOf(progress().actions[0].actionIntent).getSavedIntent();
		service.get().onStartCommand(stop, 0, ++startId);
		await(() -> exits.get() == 5);
		assertTrue(work.queue.isEmpty());
		assertTrue(work.tasks.isEmpty());
		assertFalse(work.hasService());
		enqueue(request(ID, "public", "steam"));
		startService();
		await(() -> starts.get() == 6);
		service.get().onStartCommand(stop, 0, ++startId);
		assertTrue(work.hasService());
		allowDownload.countDown();
		await(() -> work.tasks.isEmpty());
		assertEquals(1, library.listEntries().size());
		assertEquals(ID, library.listEntries().get(0).publishedFileId);
	}

	@Test public void cancellingOneQueuedBranchKeepsTheOtherSourceAndRechecksItsOptIn() throws Exception {
		enqueue(request(ID, "public", "steam"));
		startService();
		await(() -> starts.get() == 1);
		SteamWorkshopPreferences.setSupplyStationEnabled(app, true);
		PendingDownload beta = request(ID, "public-beta", "steam");
		PendingDownload station = request(ID, "public", SpireSupplyStationClient.SOURCE);
		enqueue(beta);
		enqueue(station);
		enqueue(request(ID, "public", "steam"));
		assertEquals(2, work.queue.size());
		call("cancelQueuedDownload", new Class<?>[] { PendingDownload.class }, beta);
		assertEquals(Collections.singletonList(station), work.queue);
		SteamWorkshopPreferences.setSupplyStationEnabled(app, false);
		allowDownload.countDown();
		await(() -> !work.hasService());
		assertEquals(1, starts.get());
		assertEquals("public", library.listEntries().get(0).workshopBranch);
		assertEquals(app.getString(R.string.workshop_supply_station_disabled_update), work.notices.getFirst().error.getMessage());
	}

	private void open(Intent intent) throws Exception {
		host = intent == null ? Robolectric.buildActivity(SteamWorkshopActivity.class) : Robolectric.buildActivity(SteamWorkshopActivity.class, intent);
		host.get().setTheme(R.style.Theme_Sts2ExtraSettings);
		host.setup();
		await(() -> (boolean) field("libraryReady"));
	}

	private void destroyHost() {
		host.pause().stop().destroy();
		host = null;
	}

	private void startService() {
		Intent start = shadowOf(app).getNextStartedService();
		assertNotNull(start);
		assertEquals(WorkshopDownloadService.class.getName(), start.getComponent().getClassName());
		if (service == null) service = Robolectric.buildService(WorkshopDownloadService.class).create();
		service.get().onStartCommand(start, 0, ++startId);
	}

	private Notification progress() {
		return shadowOf(service.get()).getLastForegroundNotification();
	}

	private AlertDialog dialog() throws Exception {
		return (AlertDialog) field("modImportDialog");
	}

	private void enqueue(PendingDownload request) throws Exception {
		call("enqueueDownload", new Class<?>[] { PendingDownload.class }, request);
	}

	private static PendingDownload request(String id, String branch, String source) {
		return new PendingDownload(item(id), option(branch, source), true);
	}

	private static SteamWorkshopDownloader.BranchOption option(String branch, String source) {
		return new SteamWorkshopDownloader.BranchOption(branch, "21", "", source, "", "", "", 0L, "", 0L);
	}

	private static SteamWorkshopCatalog.Item item(String id) {
		return new SteamWorkshopCatalog.Item(2868840, id, "Test " + id, "", "", "", 0L, 0L, 0, 0, 1L);
	}

	private static void writeMod(File directory, String id, String version) throws IOException {
		String mod = "Mod" + id;
		write(new File(directory, mod + ".json"), "{\"id\":\"" + mod + "\",\"pck_name\":\"" + mod + "\",\"version\":\"" + version + "\"}");
		write(new File(directory, mod + ".dll"), "Fixture " + version);
	}

	private static void write(File path, String content) throws IOException {
		Files.createDirectories(path.getParentFile().toPath());
		Files.write(path.toPath(), content.getBytes(StandardCharsets.UTF_8));
	}

	private static void finishCleanup() throws Exception {
		SteamWorkshopActivity.MOD_IMPORT_EXECUTOR.submit(() -> {}).get(5, TimeUnit.SECONDS);
	}

	private Object field(String name) throws Exception {
		Field field = SteamWorkshopActivity.class.getDeclaredField(name);
		field.setAccessible(true);
		return field.get(host.get());
	}

	private void call(String name, Class<?>[] types, Object... args) throws Exception {
		Method method = SteamWorkshopActivity.class.getDeclaredMethod(name, types);
		method.setAccessible(true);
		method.invoke(host.get(), args);
	}

	private interface Condition { boolean reached() throws Exception; }

	private static void await(Condition condition) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!condition.reached() && System.nanoTime() < deadline) {
			shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50));
			Thread.sleep(5);
		}
		assertTrue("Workshop transfer state timed out", condition.reached());
	}
}
