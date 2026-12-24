package com.godot.game;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Immutable between render and writer threads. Only changes allocate a snapshot. */
final class FrameState {
	static final int FOCUSED = 1, SPLASH = 2;
	private static final String[] MASK = {"unknown", "clear", "transition", "covered", "startup"};

	// Bit names in FrameMaskPolicy and FrameLocation, lowest bit first.
	static void describe(JSONObject header) throws JSONException {
		header.put("mask_flag_bits", new JSONArray(new String[]{"in_transition", "visible_in_tree", "input_blocked",
			"startup", "fade", "fight", "simple", "sweep", "shader_black", "simple_black", "replica", "animation", "warmup_black",
			"character_transition"}))
			.put("game_flag_bits", new JSONArray(new String[]{"run", "combat_room", "combat_in_progress", "player_side",
				"enemy_side", "combat_paused", "actions_disabled", "enemy_turn_started", "ending_player_turn",
				"executor_running", "executor_paused", "card_action", "map_open", "map_traveling", "overlay",
				"capstone", "combat_screen", "current_combat"}));
	}

	// Scratch arrays are private to one recorder. JNI updates strings only when
	// their contents change, so identity comparisons suffice on the fast path.
	static final class Probe {
		final String[] names = new String[5]; // context, detail, room, screen, action
		final long[] data = new long[11]; // frame_trace.c nativeFinishFrame
		int windowStart;

		FrameState snapshot(FrameState last, int windowEnd) {
			if (data[0] == 0) { // no managed pre-draw: never reuse a previous scene or mask
				data[1] = data[3] = data[6] = 0;
				data[2] = data[4] = data[5] = data[7] = data[8] = data[9] = data[10] = -1;
				names[0] = names[1] = names[2] = names[3] = names[4] = null;
			}
            if (last != null && last.windowStart == windowStart && last.windowEnd == windowEnd
					&& last.draws == data[0] && last.mask == data[1] && last.progress == data[2] && last.maskFlags == data[3]
					&& last.floor == data[4] && last.round == data[5] && last.gameFlags == data[6] && last.act == data[7]
					&& last.contextNs == data[8] && last.phase == names[0] && last.detail == names[1]
					&& (last.draws == 0 || (last.room == names[2] && last.screen == names[3] && last.action == names[4]))) {
				return last;
			}
			return new FrameState(this, windowEnd);
		}

		long processFrame() { return data[9]; }
		long drawNs() { return data[10]; }
	}

	private final int windowStart, windowEnd, draws, mask, progress, maskFlags, floor, round, gameFlags, act;
	private final long contextNs;
	private final String phase, detail, room, screen, action;

	private FrameState(Probe probe, int windowEnd) {
		windowStart = probe.windowStart;
		this.windowEnd = windowEnd;
		long[] v = probe.data;
		draws = (int) v[0];
		mask = (int) v[1];
		progress = (int) v[2];
		maskFlags = (int) v[3];
		floor = (int) v[4];
		round = (int) v[5];
		gameFlags = (int) v[6];
		act = (int) v[7];
		contextNs = v[8];
		phase = probe.names[0];
		detail = probe.names[1];
		room = draws == 0 ? null : probe.names[2];
		screen = draws == 0 ? null : probe.names[3];
		action = draws == 0 ? null : probe.names[4];
	}

	private String cover() {
		if ((windowEnd & SPLASH) != 0) return "startup";
		return draws == 1 && mask >= 0 && mask < MASK.length ? MASK[mask] : "unknown";
	}

	// A long interval holds the *previous* image. Never label an edge as a
	// fully hidden stall simply because the next image is black (or vice versa).
	String visibility(FrameState previous) {
		if (previous == null) return "unknown";
		if ((previous.windowEnd & windowStart & windowEnd & FOCUSED) == 0) return "unfocused";
		if (windowStart != windowEnd || previous.windowEnd != windowStart) return "boundary";
		String current = cover(), before = previous.cover();
		if ("unknown".equals(before) || "unknown".equals(current)) return "unknown";
		if (!current.equals(before)) return "boundary";
		return "clear".equals(current) ? "visible" : current;
	}

	JSONObject json() throws JSONException {
		JSONObject state = new JSONObject().put("mask", cover()).put("progress_permille", progress)
			.put("mask_flags", maskFlags).put("draw_count", draws)
			.put("focused_start", (windowStart & FOCUSED) != 0).put("focused", (windowEnd & FOCUSED) != 0)
			.put("native_loading_start", (windowStart & SPLASH) != 0).put("native_loading", (windowEnd & SPLASH) != 0)
			.put("act_index", act).put("act_floor", floor).put("round", round).put("game_flags", gameFlags)
			.put("room", room).put("screen", screen).put("action", action);
		if (phase != null) state.put("context", new JSONObject().put("phase", phase).put("detail", detail).put("elapsed_ns", contextNs));
		return state;
	}
}
