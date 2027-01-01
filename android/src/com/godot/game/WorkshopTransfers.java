package com.godot.game;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.text.TextUtils;

import com.godot.game.ExtraSettingsRepository.ModImportConflict;
import com.godot.game.SteamWorkshopActivity.DownloadTask;
import com.godot.game.SteamWorkshopActivity.PendingDownload;
import com.godot.game.SteamWorkshopActivity.PendingImport;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import top.apricityx.workshop.workshop.SpireSupplyStationClient;

/** Process-local work; only the main thread owns the queue, task identities and UI transitions. */
final class WorkshopTransfers {
	private static final int MAX_CONCURRENT_DOWNLOADS = 5;
	private static final long PROGRESS_INTERVAL_MS = 100L;
	private static WorkshopTransfers instance;

	static WorkshopTransfers get(Context context) {
		Context app = context.getApplicationContext();
		if (instance == null || instance.app != app) instance = new WorkshopTransfers(app);
		return instance;
	}

	final Map<String, DownloadTask> tasks = new LinkedHashMap<>();
	final ArrayList<PendingDownload> queue = new ArrayList<>();
	final ArrayDeque<Notice> notices = new ArrayDeque<>();
	private final Handler main = new Handler(Looper.getMainLooper());
	private final AtomicBoolean progressPosted = new AtomicBoolean();
	private final Context app;
	private final ExtraSettingsRepository repository;
	private final SteamWorkshopLibrary library;
	private final SteamWorkshopDownloader downloader;
	private WeakReference<SteamWorkshopActivity> observer = new WeakReference<>(null);
	private WorkshopDownloadService service;
	private boolean starting;
	private boolean changePosted;
	private String lastImport;

	private WorkshopTransfers(Context app) {
		this.app = app;
		repository = new ExtraSettingsRepository(app);
		library = new SteamWorkshopLibrary(app);
		downloader = new SteamWorkshopDownloader(app);
	}

	static final class Notice {
		final String title;
		final String text;
		final Exception error;

		Notice(String title, String text, Exception error) {
			this.title = title;
			this.text = text;
			this.error = error;
		}
	}

	void attach(SteamWorkshopActivity activity, SteamWorkshopLibrary.Scope scope) {
		if (observer.get() != activity) {
			observer = new WeakReference<>(activity);
			WorkshopDownloadService.clearReview(app);
		}
		if (tasks.isEmpty() && queue.isEmpty() && notices.isEmpty() && lastImport == null) return;
		// A library snapshot can predate another window's requests. Let the worker
		// check the actual scope before rejecting work or showing an old conflict.
		for (DownloadTask task : tasks.values()) {
			PendingImport pending = task.pendingImport;
			if (pending == null || !pending.waiting()) continue;
			if (pending.waitingForReadiness || !SteamWorkshopActivity.sameScope(pending.request.scope, scope)) {
				pending.waitingForReadiness = false;
				pending.conflicts = null;
				task.markImporting(app.getString(R.string.workshop_importing_status));
			}
		}
		advance();
	}

	void detach(SteamWorkshopActivity activity) {
		if (observer.get() != activity) return;
		observer.clear();
		if (!hasService()) postReview();
	}

	void admit(SteamWorkshopLibrary.Scope scope) {
		for (PendingDownload request : queue) {
			if (request.scope == null) request.scope = scope;
		}
		advance();
	}

	boolean hasService() {
		return service != null || starting;
	}

	void started(WorkshopDownloadService owner) {
		starting = false;
		service = owner;
		advance();
	}

	void interrupted(WorkshopDownloadService owner, Exception error) {
		if (owner != service && !starting) return;
		starting = false;
		service = null;
		stopTransfers(error);
	}

	void stopTransfers(Exception error) {
		// An undecided conflict is not a running transfer. Never interrupt a file/index commit.
		queue.removeIf(request -> !TextUtils.isEmpty(request.selectedOption.getBranch()));
		for (Iterator<DownloadTask> it = tasks.values().iterator(); it.hasNext();) {
			DownloadTask task = it.next();
			if (!task.transferring() || !task.cancel()) continue;
			it.remove();
			if (task.pendingImport != null) discard(task.pendingImport);
		}
		if (error != null) fail(null, error);
		advance();
	}

	void decide(DownloadTask task, boolean replace) {
		if (tasks.get(task.publishedFileId) != task) return;
		PendingImport pending = task.pendingImport;
		if (pending.conflicts == null) return;
		if (!replace) {
			tasks.remove(task.publishedFileId);
			discard(pending);
		} else {
			pending.approved = pending.conflicts;
			pending.conflicts = null;
			task.markImporting(app.getString(R.string.workshop_importing_status));
		}
		advance();
	}

	private void advance() {
		int downloading = 0;
		boolean needsService = false;
		for (DownloadTask task : tasks.values()) {
			if (!task.transferring()) continue;
			if (task.pendingImport == null) {
				downloading++;
				needsService = true;
			} else if (!task.pendingImport.running) {
				needsService = true;
				if (service != null) {
					task.pendingImport.running = true;
					SteamWorkshopActivity.MOD_IMPORT_EXECUTOR.execute(() -> importDownload(task));
				}
			} else if (service != null) {
				needsService = true;
			}
		}
		for (Iterator<PendingDownload> it = queue.iterator(); it.hasNext();) {
			PendingDownload request = it.next();
			DownloadTask other = tasks.get(request.item.getPublishedFileId());
			if (other != null) {
				// Keep other branches/sources until the visible item finishes importing.
				if (other.downloadStarted && request.matches(other.item, other.selectedOption, other.scope)) it.remove();
				continue;
			}
			if (request.scope == null) continue;
			if (SteamWorkshopActivity.usesSupplyStation(request.selectedOption) && !SteamWorkshopPreferences.isSupplyStationEnabled(app)) {
				it.remove();
				fail(request.item, new IOException(app.getString(R.string.workshop_supply_station_disabled_update)));
				continue;
			}
			if (TextUtils.isEmpty(request.selectedOption.getBranch())) continue; // Requires a visible chooser.
			if (downloading >= MAX_CONCURRENT_DOWNLOADS) continue;
			needsService = true;
			if (service == null) continue;
			it.remove();
			downloading++;
			DownloadTask task = new DownloadTask(request.item);
			task.selectedOption = request.selectedOption;
			task.scope = request.scope;
			task.markDownloading(app.getString(R.string.workshop_status_downloading));
			tasks.put(task.publishedFileId, task);
			task.worker = new Thread(() -> download(task, request), "sts2-workshop-download");
			task.worker.start();
		}
		if (needsService && !hasService()) {
			starting = true;
			try {
				WorkshopDownloadService.start(app);
			} catch (IllegalStateException | SecurityException error) {
				starting = false;
				stopTransfers(error);
				return;
			}
		} else if (service != null) {
			if (needsService) service.refresh();
			else {
				WorkshopDownloadService done = service;
				service = null;
				done.finish();
			}
		}
		if (!changePosted) {
			changePosted = true;
			main.post(this::publish);
		}
	}

	private void publish() {
		changePosted = false;
		SteamWorkshopActivity activity = observer.get();
		if (activity != null) {
			String imported = lastImport;
			lastImport = null;
			activity.onWorkshopTransfersChanged(imported);
		} else if (!hasService()) postReview();
	}

	private void postReview() {
		int count = notices.size();
		for (DownloadTask task : tasks.values()) {
			if (task.pendingImport != null && task.pendingImport.waiting()) count++;
		}
		if (count > 0) WorkshopDownloadService.showReview(app, count);
	}

	private void fail(SteamWorkshopCatalog.Item item, Exception error) {
		notices.addLast(new Notice(item == null ? "" : item.getTitle(), "", error));
	}

	private void download(DownloadTask task, PendingDownload request) {
		Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
		SteamWorkshopDownloadCleaner.beginTransfer();
		String stage = "admission";
		try {
			task.cancellationToken.throwIfCancelled();
			requireDownloadAllowed(request);
			SteamWorkshopDownloader.BranchOption option = request.selectedOption;
			if (TextUtils.isEmpty(option.getManifestId()) && TextUtils.isEmpty(option.getSource())) {
				stage = "branch";
				option = downloader.loadBranchOption(request.item, option.getBranch());
			}
			task.cancellationToken.throwIfCancelled();
			stage = "download";
			SteamWorkshopDownloader.Result result = downloader.download(request.item, option, progress -> {
				if (!task.cancelled && task.progress.getAndSet(progress) == null && progressPosted.compareAndSet(false, true)) {
					main.postDelayed(this::publishProgress, PROGRESS_INTERVAL_MS);
				}
				return kotlin.Unit.INSTANCE;
			}, task.cancellationToken);
			PendingImport pending = new PendingImport(request, result, SteamWorkshopPreferences.getDownloadGroup(app));
			main.post(() -> {
				task.worker = null;
				if (tasks.get(task.publishedFileId) != task) {
					discard(pending);
					return;
				}
				task.pendingImport = pending;
				task.markImporting(app.getString(R.string.workshop_importing_status));
				advance(); // Release this download slot before the serialized MOD work.
			});
		} catch (Exception error) {
			SteamWorkshopDownloadCleaner.endTransfer();
			if (!task.cancelled) WorkshopFailures.report(stage, task.item, SteamWorkshopActivity.usesSupplyStation(request.selectedOption), error);
			Exception notice = "admission".equals(stage) ? error : WorkshopFailures.forNetworkUi(error);
			main.post(() -> failed(task, notice));
		}
	}

	private void publishProgress() {
		// Open the next tick before draining: a worker writing after its slot is read
		// must be able to post again. Only live attempts are present in tasks.
		progressPosted.set(false);
		SteamWorkshopActivity activity = observer.get();
		boolean changed = false;
		for (DownloadTask task : tasks.values()) {
			SteamWorkshopDownloader.Progress progress = task.progress.getAndSet(null);
			if (progress == null || task.importing) continue;
			if (task.percent == progress.getPercent() && task.indeterminate == progress.getIndeterminate()
				&& TextUtils.equals(task.message, progress.getMessage())) continue;
			task.percent = progress.getPercent();
			task.indeterminate = progress.getIndeterminate();
			task.message = progress.getMessage();
			changed = true;
			if (activity != null) activity.onWorkshopProgress(task);
		}
		if (changed && service != null) service.refresh();
	}

	private void failed(DownloadTask task, Exception error) {
		if (!tasks.remove(task.publishedFileId, task)) return;
		if (task.pendingImport != null) {
			discard(task.pendingImport);
			notices.addLast(new Notice(task.item.getTitle(), app.getString(R.string.workshop_import_failed), error));
		} else {
			fail(task.item, error);
		}
		advance();
	}

	void requireDownloadAllowed(PendingDownload request) throws IOException {
		requireScope(request);
		if (SteamWorkshopActivity.usesSupplyStation(request.selectedOption) && !SteamWorkshopPreferences.isSupplyStationEnabled(app)) {
			throw new IOException(app.getString(R.string.workshop_supply_station_disabled_update));
		}
	}

	private void requireScope(PendingDownload request) throws IOException {
		if (!SteamWorkshopActivity.sameScope(request.scope, library.getCurrentScope())) {
			throw new IOException(app.getString(R.string.workshop_local_files_other_scope));
		}
	}

	// Always run on the same serial executor as Workshop deletion. Only the commit point
	// excludes cancellation; a pending dialog never holds the installation lock.
	private void importDownload(DownloadTask task) {
		PendingImport pending = task.pendingImport;
		SteamWorkshopDownloader.Result result = pending.result;
		ExtraSettingsRepository.WorkshopModImportResult installed = null;
		try {
			if (task.cancelled) return;
			requireScope(pending.request);
			repository.ensureAppDirectories();
			if (pending.prepared == null || !pending.prepared.stagingRoot.isDirectory()) {
				pending.prepared = repository.prepareDownloadedModDirectory(result.getOutputDir(), task.item.getTitle());
			}
			requireScope(pending.request);
			List<ModImportConflict> conflicts = currentConflicts(pending);
			if (!conflicts.isEmpty() && !matchesApproval(conflicts, pending.approved)) {
				main.post(() -> waiting(task, conflicts));
				return;
			}
			requireScope(pending.request);
			if (!task.beginCommit()) return;
			installed = repository.commitPreparedWorkshopModImport(pending.prepared, pending.groupName,
				task.publishedFileId, result.getBranch(), !conflicts.isEmpty());
			pending.prepared = null; // The repository consumed the staging directory.
			requireScope(pending.request);
			if (!installed.installRoot.getCanonicalPath().startsWith(pending.request.scope.rootDir.getCanonicalPath() + File.separator)) {
				throw new IOException(app.getString(R.string.workshop_local_files_other_scope));
			}
			library.recordInstall(result.getItem(), installed.installRoot, installed.installedEntries,
				SteamWorkshopLibrary.InstallContext.fromDownloadResult(result));
			repository.finalizeWorkshopModImport(installed);
			String imported = installed.importedName;
			String notice = installed.fileNotice;
			installed = null;
			main.post(() -> {
				tasks.remove(task.publishedFileId, task);
				discard(pending);
				lastImport = imported;
				if (!TextUtils.isEmpty(notice)) notices.addLast(new Notice(imported, notice, null));
				advance();
			});
		} catch (Exception error) {
			if (installed != null) {
				try {
					repository.rollbackWorkshopModImport(installed);
				} catch (IOException rollback) {
					error.addSuppressed(rollback);
				}
			}
			if (error instanceof ModInstallStore.BusyException) main.post(() -> waiting(task, null));
			else {
				if (!task.cancelled) WorkshopFailures.report("import", task.item, SteamWorkshopActivity.usesSupplyStation(task.selectedOption), error);
				main.post(() -> failed(task, error));
			}
		}
	}

	private void waiting(DownloadTask task, List<ModImportConflict> conflicts) {
		if (tasks.get(task.publishedFileId) != task) return;
		task.committing = false;
		PendingImport pending = task.pendingImport;
		pending.running = false;
		pending.waitingForReadiness = conflicts == null;
		pending.conflicts = conflicts;
		pending.approved = null;
		task.message = app.getString(conflicts == null ? R.string.mod_install_busy : R.string.workshop_transfer_review);
		advance();
	}

	private List<ModImportConflict> currentConflicts(PendingImport pending) throws IOException {
		SteamWorkshopDownloader.Result result = pending.result;
		String id = result.getItem().getPublishedFileId();
		String branch = result.getBranch();
		// Only a live, same-source installation in the exact destination can be an
		// implicit update. Conflicting manifests elsewhere still require approval.
		SteamWorkshopLibrary.Entry original = pending.request.installation;
		if (!pending.request.updateExisting && original != null) {
			// Source selection is permission to download, not approval to overwrite a new installation.
			if (library.listEntries().stream().noneMatch(original::sameInstallation)) {
				throw new IOException(app.getString(R.string.workshop_installed_mod_missing));
			}
		}
		if (pending.request.updateExisting && original != null) {
			File root = repository.getWorkshopItemInstallDir(pending.groupName, id, branch).getCanonicalFile();
			for (SteamWorkshopLibrary.Entry entry : library.listEntries()) {
				if (!entry.sameInstallation(original) || !id.equals(entry.publishedFileId) || !branch.equals(entry.workshopBranch)
					|| !pending.request.scope.key.equals(entry.scopeKey)
					|| !root.equals(new File(entry.installedRootPath).getCanonicalFile())) continue;
				if (SpireSupplyStationClient.SOURCE.equals(result.getResolutionSource()) != SpireSupplyStationClient.SOURCE.equals(entry.resolutionSource)) break;
				List<ExtraSettingsRepository.ModEntry> installed = repository.listInstalledModManifestsUnder(root);
				if (installed.isEmpty()) break;
				for (ExtraSettingsRepository.ModEntry existing : installed) {
					if (!entry.importedModIds.isEmpty() && !entry.importedModIds.contains(existing.modId)) {
						return repository.findCurrentImportConflicts(pending.prepared);
					}
				}
				return repository.findCurrentWorkshopImportConflicts(pending.prepared, pending.groupName, id, branch);
			}
		}
		return repository.findCurrentImportConflicts(pending.prepared);
	}

	private static boolean matchesApproval(List<ModImportConflict> current, List<ModImportConflict> approved) {
		if (approved == null || current.size() != approved.size()) return false;
		for (int i = 0; i < current.size(); i++) {
			ModImportConflict now = current.get(i);
			ModImportConflict old = approved.get(i);
			if (!now.modId.equals(old.modId) || now.existingEntries.size() != old.existingEntries.size()) return false;
			for (int j = 0; j < now.existingEntries.size(); j++) {
				ExtraSettingsRepository.ModEntry a = now.existingEntries.get(j);
				ExtraSettingsRepository.ModEntry b = old.existingEntries.get(j);
				if (!a.manifestFile.equals(b.manifestFile) || !TextUtils.equals(a.version, b.version)
					|| !TextUtils.equals(a.displayName, b.displayName) || !a.pckName.equals(b.pckName)) return false;
			}
		}
		return true;
	}

	void discard(PendingImport pending) {
		SteamWorkshopActivity.MOD_IMPORT_EXECUTOR.execute(() -> {
			try {
				repository.discardPreparedModImport(pending.prepared);
				SteamWorkshopDownloadCleaner.deleteImportedDownloadDirectory(app, pending.result.getOutputDir());
			} finally {
				SteamWorkshopDownloadCleaner.endTransfer();
			}
		});
	}
}
