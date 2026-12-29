package com.godot.game;

import java.io.File;

/** Worker-only diagnostics. Cost depends on the known entry points, never the BCL size. */
final class LaunchDiagnostics {
	private static final String[] PUBLISH_FILES = {
		"STS2Mobile.dll", "0Harmony.dll", "MonoMod.Core.dll", "MonoMod.Utils.dll", "MonoMod.Iced.dll",
		"GodotSharp.dll", "sts2.dll", "sts2.deps.json", "sts2.runtimeconfig.json"
	};

	private LaunchDiagnostics() {}

	static String publishSnapshot(File publishDir) {
		StringBuilder summary = new StringBuilder("DIAG publish_snapshot phase=after_prepare_assemblies dir=").append(publishDir);
		for (String name : PUBLISH_FILES) {
			File file = new File(publishDir, name);
			summary.append("; ").append(name).append('=');
			if (file.isFile()) {
				summary.append(file.length()).append(" bytes,mtime=").append(file.lastModified());
			} else {
				summary.append("missing");
			}
		}
		return summary.toString();
	}
}
