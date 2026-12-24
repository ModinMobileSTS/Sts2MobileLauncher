package com.godot.game;

import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import java.io.File;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Mono's ReflectionHelper.Load writes a new, uniquely named DLL for each dynamic patch. */
final class MonoModTempCleanup {
	private static final String TAG = "Sts2MonoModCleanup";
	static final MonoModTempCleanup PROCESS = new MonoModTempCleanup(task -> new Thread(() -> {
		Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
		task.run();
	}, "sts2-monomod-cleanup").start());

	private final Executor worker;
	private boolean captured;

	MonoModTempCleanup(Executor worker) {
		this.worker = worker;
	}

	// Both callers are startup workers. Even a concurrent direct launch must finish this
	// snapshot before the VM starts, but never needs to wait for thousands of unlinks.
	synchronized void schedule(File filesDir) {
		if (captured) return;
		captured = true;
		File temp = new File(filesDir, "tmp");
		try {
			StructStat directory = Os.lstat(temp.getPath());
			if (!OsConstants.S_ISDIR(directory.st_mode)) return;
			String[] names = temp.list();
			if (names != null && names.length != 0) worker.execute(() -> clean(temp, directory, names));
		} catch (ErrnoException | SecurityException e) {
			Log.w(TAG, "Cannot scan MonoMod temp directory", e);
		}
	}

	private static void clean(File temp, StructStat directory, String[] names) {
		Matcher dmd = Pattern.compile("MonoMod_DMD_[0-9a-f]{32}\\.dll").matcher("");
		int removed = 0;
		int failed = 0;
		for (String name : names) {
			if (!dmd.reset(name).matches()) continue;
			try {
				StructStat current = Os.lstat(temp.getPath());
				if (!OsConstants.S_ISDIR(current.st_mode) || current.st_dev != directory.st_dev
						|| current.st_ino != directory.st_ino) break;
				File file = new File(temp, name);
				if (!OsConstants.S_ISREG(Os.lstat(file.getPath()).st_mode)) continue;
				if (file.delete()) removed++;
				else failed++;
			} catch (ErrnoException e) {
				if (e.errno != OsConstants.ENOENT) failed++;
			} catch (SecurityException e) {
				failed++;
			}
		}
		if (removed != 0 || failed != 0) Log.i(TAG, "Old MonoMod DLLs: removed=" + removed + " failed=" + failed);
	}
}
