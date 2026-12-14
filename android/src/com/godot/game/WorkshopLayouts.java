package com.godot.game;

import android.content.Context;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/** Each library remembers its layout independently, including across window resizes. */
final class WorkshopLayouts {
	enum Layout {
		AUTO(R.string.workshop_layout_auto), LIST(R.string.workshop_list), GRID(R.string.workshop_grid);

		final int label;
		Layout(int label) { this.label = label; }
	}

	private WorkshopLayouts() {}

	static Layout current(Context context, String surface) {
		return SteamWorkshopPreferences.choice(context, surface + "_layout", Layout.AUTO);
	}

	static void save(Context context, String surface, Layout layout) {
		SteamWorkshopPreferences.setChoice(context, surface + "_layout", layout);
	}

	static int columns(Context context, int widthPx, String surface) {
		Layout layout = current(context, surface);
		if (layout == Layout.LIST) return 1;
		int dp = widthPx > 0 ? Math.round(widthPx / context.getResources().getDisplayMetrics().density)
			: context.getResources().getConfiguration().screenWidthDp;
		int columns = Math.min(4, Math.max(1, dp / 272));
		return layout == Layout.GRID && dp >= 280 ? Math.max(2, columns) : columns;
	}

	static void choose(Context context, String surface, Runnable onChanged) {
		Layout current = current(context, surface);
		Layout[] layouts = Layout.values();
		String[] names = new String[layouts.length];
		for (Layout layout : layouts) names[layout.ordinal()] = context.getString(layout == Layout.AUTO ? R.string.workshop_adaptive : layout.label);
		new MaterialAlertDialogBuilder(context).setTitle(R.string.workshop_layout)
			.setSingleChoiceItems(names, current.ordinal(), (dialog, which) -> {
				dialog.dismiss();
				if (which == current.ordinal()) return;
				save(context, surface, layouts[which]);
				onChanged.run();
			}).setNegativeButton(android.R.string.cancel, null).show();
	}
}
