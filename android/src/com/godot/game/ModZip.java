package com.godot.game;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** A reinstallable MOD, with paths relative to the selected MOD root. */
final class ModZip {
	final ModInstallStore.Module module;
	private final Map<String, File> files = new LinkedHashMap<>();
	private String excludedDll;
	private String excludedPck;

	ModZip(ModInstallStore.Module module) {
		this.module = module;
	}

	void excludePayload(String name) {
		String base = module.manifestPath.substring(0, module.manifestPath.lastIndexOf('/') + 1) + name;
		excludedDll = base + ".dll";
		excludedPck = base + ".pck";
	}

	void add(String path, File file) {
		if (path.equals(excludedDll) || path.equals(excludedPck)) return;
		if (!file.getName().equals(ExtraSettingsRepository.MOD_GROUP_MARKER_FILE_NAME)) files.put(path, file);
	}

	static String defaultName(ExtraSettingsRepository.ModSelection[] selection) {
		if (selection.length == 1) return selection[0].modId() + ".zip";
		return "sts2-mods-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".zip";
	}

	static void writeAll(Collection<ModZip> mods, OutputStream output) throws IOException {
		byte[] buffer = new byte[32768];
		try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(output))) {
			if (mods.size() == 1) {
				mods.iterator().next().writeFiles(zip, buffer);
				return;
			}
			// Stream inner archives straight into their entries. STORED would need size and CRC in advance.
			zip.setLevel(Deflater.NO_COMPRESSION);
			OutputStream entry = new BufferedOutputStream(zip) {
				@Override public void close() throws IOException { flush(); }
			};
			Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
			for (ModZip mod : mods) {
				String name = mod.module.id + ".zip";
				for (int suffix = 2; !names.add(name); suffix++) name = mod.module.id + " (" + suffix + ").zip";
				zip.putNextEntry(new ZipEntry(name));
				try (ZipOutputStream inner = new ZipOutputStream(entry)) {
					mod.writeFiles(inner, buffer);
				}
				zip.closeEntry();
			}
		}
	}

	private void writeFiles(ZipOutputStream zip, byte[] buffer) throws IOException {
		for (Map.Entry<String, File> entry : files.entrySet()) {
			try (FileInputStream input = ModInstallStore.openExportFile(entry.getValue())) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				int count;
				while ((count = input.read(buffer)) != -1) zip.write(buffer, 0, count);
				zip.closeEntry();
			}
		}
	}
}
