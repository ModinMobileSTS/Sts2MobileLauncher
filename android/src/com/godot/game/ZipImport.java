package com.godot.game;

import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.exception.ZipException;
import net.lingala.zip4j.io.inputstream.ZipInputStream;
import net.lingala.zip4j.model.FileHeader;
import net.lingala.zip4j.model.LocalFileHeader;
import net.lingala.zip4j.util.PasswordCallback;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;

/** One password lifetime per selected ZIP. The caller owns staging and all path/installation policy. */
final class ZipImport implements PasswordCallback, AutoCloseable {
	interface PasswordPrompt {
		/** Called on the import worker. Transfers ownership of the answer; null cancels the import. */
		char[] request(String displayName, boolean retry);
	}

	interface Source {
		InputStream open() throws IOException;
	}

	interface Destination {
		/** Resolve a regular file, or handle a directory/skipped entry and return null. */
		File resolve(String name, boolean directory) throws IOException;
	}

	static final class Cancelled extends CancellationException {
		Cancelled() {
			super("ZIP import cancelled.");
		}
	}

	private final String displayName;
	private final PasswordPrompt prompt;
	private char[] password;

	private ZipImport(String displayName, PasswordPrompt prompt) {
		this.displayName = displayName;
		this.prompt = prompt;
	}

	@Override public char[] getPassword() {
		if (password == null && prompt != null) ask(false);
		return password;
	}

	private void ask(boolean retry) {
		close();
		password = prompt.request(displayName, retry);
		if (password == null) throw new Cancelled();
	}

	private void retry(ZipException failure) throws ZipException {
		if (password == null || failure.getType() != ZipException.Type.WRONG_PASSWORD) throw failure;
		ask(true);
	}

	@Override public void close() {
		if (password != null) Arrays.fill(password, '\0');
		password = null;
	}

	/** A document provider may be a pipe. Read once, requesting a password on the first encrypted header. */
	static boolean extractStream(Source source, String name, PasswordPrompt prompt, File staging, Destination destination) throws IOException {
		try (ZipImport passwords = new ZipImport(name, prompt)) {
			while (true) {
				try (InputStream raw = source.open();
					 ZipInputStream zip = new ZipInputStream(new BufferedInputStream(raw), passwords, StandardCharsets.UTF_8)) {
					boolean hasFiles = false;
					LocalFileHeader entry;
					while ((entry = zip.getNextEntry()) != null) {
						String path = ArchiveExtractor.normalizeEntryName(entry.getFileName());
						if (path.isEmpty()) continue;
						File file = destination.resolve(path, entry.isDirectory());
						if (file == null) continue;
						try (OutputStream output = new BufferedOutputStream(new FileOutputStream(file))) {
							FileBrowserSupport.copyStream(zip, output);
						}
						hasFiles = true;
					}
					return hasFiles;
				} catch (ZipException failure) {
					passwords.retry(failure);
					// A reopened URI must never inherit entries from a previous attempt.
					ExtraSettingsRepository.deleteTreeNoFollow(staging);
					FileBrowserSupport.ensureDirectory(staging);
				}
			}
		}
	}

	/** Payload/compat imports already have a private copy. Check the entire directory, not just entry 0. */
	static boolean extractIfEncrypted(File source, String name, PasswordPrompt prompt, Destination destination,
			ArchiveExtractor.ProgressListener progress, ArchiveExtractor.Cancellation cancellation) throws IOException {
		if (prompt == null) return false;
		List<FileHeader> entries;
		try (ZipFile zip = new ZipFile(source)) {
			try {
				if (!zip.isEncrypted()) return false;
			} catch (ZipException unreadableDirectory) {
				// Keep the original ZIP reader's error handling and payload stream fallback.
				return false;
			}
			if (zip.isSplitArchive()) throw new IOException("Split ZIP archives are not supported.");
			entries = zip.getFileHeaders();
		}
		long total = 0;
		for (FileHeader entry : entries) total += entry.getUncompressedSize();
		long processed = 0;
		long nextReport = 0;
		byte[] buffer = new byte[64 * 1024];
		try (ZipImport passwords = new ZipImport(name, prompt)) {
			if (cancellation != null) cancellation.throwIfCancelled();
			passwords.getPassword();
			for (FileHeader entry : entries) {
				if (cancellation != null) cancellation.throwIfCancelled();
				String path = entry.getFileName();
				if (path.startsWith("/") || path.startsWith("\\")) throw new IOException("Blocked absolute ZIP path: " + path);
				File file = destination.resolve(path, entry.isDirectory());
				if (file == null) continue;
				// Retry only the current entry. ZipFile.getInputStream retains every stream until
				// ZipFile.close(), including each one's crypto and decompression buffers.
				while (true) {
					try (FileInputStream raw = new FileInputStream(source);
						 ZipInputStream zip = new ZipInputStream(raw, passwords)) {
						raw.getChannel().position(entry.getOffsetLocalHeader());
						LocalFileHeader local = zip.getNextEntry(entry, false);
						if (local == null || !entry.getFileName().equals(local.getFileName())) {
							throw new IOException("Mismatched ZIP entry: " + entry.getFileName());
						}
						long written = 0;
						try (OutputStream output = new FileOutputStream(file)) {
							int read;
							while ((read = zip.read(buffer)) != -1) {
								if (cancellation != null) cancellation.throwIfCancelled();
								output.write(buffer, 0, read);
								written += read;
								if (progress != null && processed + written >= nextReport) {
									progress.onProgress(processed + written, total);
									nextReport = processed + written + 1024 * 1024;
								}
							}
						}
						if (written != entry.getUncompressedSize()) throw new IOException("Incomplete ZIP entry: " + entry.getFileName());
						processed += written;
						break;
					} catch (ZipException failure) {
						passwords.retry(failure);
					}
				}
			}
		}
		if (progress != null) progress.onProgress(total, total);
		return true;
	}
}
