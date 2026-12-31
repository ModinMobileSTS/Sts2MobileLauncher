package com.godot.game;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.core.content.FileProvider;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Both the viewer and recovery page use the same archive layout. Worker thread only. */
final class LogArchive {
	static final String INTERNAL = "internal-files";
	static final String MIME = "application/zip";

	static class Entry {
		final File file;
		final String archivePath;

		Entry(File file, String archivePath) {
			this.file = file;
			this.archivePath = archivePath;
		}
	}

	private LogArchive() {}

	static Intent share(Context context, List<? extends Entry> entries, boolean attachLaunch) throws IOException {
		File directory = new File(context.getCacheDir(), "shared");
		FileBrowserSupport.ensureDirectory(directory);
		File archive = File.createTempFile("sts2-logs-", ".zip", directory);
		try {
			write(context, new FileOutputStream(archive), entries, attachLaunch);
		} catch (IOException failure) {
			archive.delete();
			throw failure;
		}
		Uri uri = FileProvider.getUriForFile(context, BuildConfig.APPLICATION_ID + ".fileprovider", archive);
		String title = context.getString(R.string.log_viewer_title);
		Intent send = new Intent(Intent.ACTION_SEND).setType(MIME)
			.putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, title)
			.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
		send.setClipData(ClipData.newRawUri(title, uri));
		return Intent.createChooser(send, context.getString(R.string.log_viewer_share_chooser));
	}

	static void export(Context context, Uri destination, List<? extends Entry> entries, boolean attachLaunch) throws IOException {
		OutputStream output = context.getContentResolver().openOutputStream(destination, "w");
		if (output == null) throw new IOException("Received null stream from content resolver.");
		write(context, output, entries, attachLaunch);
	}

	private static void write(Context context, OutputStream output, List<? extends Entry> entries, boolean attachLaunch) throws IOException {
		Set<String> usedNames = new HashSet<>();
		try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(output))) {
			File root = context.getFilesDir();
			ReportStore[] stores = ReportStore.values();
			for (Entry entry : entries) {
				ReportStore report = null;
				for (ReportStore store : stores) {
					if (store.isReportName(entry.file.getName())
							&& entry.archivePath.equals(INTERNAL + "/" + store.directoryName + "/" + entry.file.getName())) {
						if (!store.matches(root, entry.file) || !store.exists(root, entry.file.getName())) {
							throw new IOException(context.getString(R.string.log_file_viewer_missing));
						}
						report = store;
						break;
					}
				}
				zip.putNextEntry(new ZipEntry(uniqueName(entry.archivePath, usedNames)));
				try (FileInputStream input = new FileInputStream(entry.file)) {
					FileBrowserSupport.copyStream(input, zip);
				}
				zip.closeEntry();
				if (attachLaunch && report == ReportStore.EXIT) {
					AndroidLaunchLog.Attachment launch = ExitReports.launchForReport(context, entry.file.getName());
					if (launch != null) {
						zip.putNextEntry(new ZipEntry(uniqueName(INTERNAL + "/" + launch.relativePath(), usedNames)));
						zip.write(launch.bytes());
						zip.closeEntry();
					}
				}
			}
		}
	}

	private static String uniqueName(String path, Set<String> used) {
		String name = path.replace('\\', '/');
		if (used.add(name)) return name;
		int dot = name.lastIndexOf('.');
		if (dot <= name.lastIndexOf('/') + 1) dot = name.length();
		String base = name.substring(0, dot), extension = name.substring(dot);
		int suffix = 2;
		String candidate;
		do {
			candidate = base + "-" + suffix++ + extension;
		} while (!used.add(candidate));
		return candidate;
	}
}
