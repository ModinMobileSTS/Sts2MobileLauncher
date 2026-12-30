package com.godot.game;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.godotengine.godot.Godot;
import org.godotengine.godot.input.GodotEditText;
import org.godotengine.godot.input.GodotEditText.VirtualKeyboardType;
import org.godotengine.godot.plugin.GodotPlugin;

/** Receives the staged GodotIO calls before GodotEditText queues a focus or IME change. */
public final class GodotKeyboardHost extends GodotPlugin {
	public static final String SINGLETON_NAME = "GodotKeyboardHost";
	private final Handler ui = new Handler(Looper.getMainLooper());
	// UI-thread only. A suppressed show must not discard the focused field's editing state.
	private record Request(GodotEditText edit, String text, VirtualKeyboardType type,
			int maxLength, int start, int end) {}
	private Request pending;
	private GodotEditText automatic;

	public GodotKeyboardHost(Godot godot) {
		super(godot);
	}

	@Override
	public String getPluginName() {
		return SINGLETON_NAME;
	}

	/** Native showKeyboard requests enter here, not via a Godot plugin signal. */
	public static void onKeyboardRequested(GodotEditText edit, String text, VirtualKeyboardType type,
			int maxLength, int start, int end) {
		GodotKeyboardHost host = GodotApp.currentKeyboardHost();
		if (host == null || !GodotApp.isGameWindowInteractive()) return;
		host.dispatch(host, () -> {
			if (host != GodotApp.currentKeyboardHost() || !GodotApp.isGameWindowInteractive()
					|| !(host.getActivity() instanceof GodotApp activity)
					|| edit != GodotKeyboardBridge.findGodotEditText(activity.getKeyboardHostView())
					|| edit.hasHardwareKeyboard()) return;
			host.pending = new Request(edit, text, type, maxLength, start, end);
			if (activity.onGameKeyboardRequestedFromGodot()) host.automatic = edit;
		});
	}

	/** Use the original Godot arguments once, then reopen from the live proxy after edits. */
	static boolean showPending(GodotEditText edit) {
		GodotKeyboardHost host = GodotApp.currentKeyboardHost();
		if (host == null || host.pending == null || host.pending.edit != edit) return false;
		Request request = host.pending;
		host.pending = null;
		edit.showKeyboard(request.text, request.type, request.maxLength, request.start, request.end);
		return true;
	}

	/** A close is a separate GodotIO call; a negative length on show means unlimited. */
	public static void onKeyboardClosed(GodotEditText edit) {
		GodotKeyboardHost host = GodotApp.currentKeyboardHost();
		if (host == null) {
			edit.hideKeyboard();
			return;
		}
		// A UI close can overtake a render-thread request. Cancel queued opens,
		// but never lose a close if the activity pauses before the queue drains.
		host.ui.removeCallbacksAndMessages(host);
		host.dispatch(null, () -> host.close(edit));
	}

	private void dispatch(Object token, Runnable action) {
		if (Looper.myLooper() == Looper.getMainLooper()) action.run();
		else ui.postAtTime(action, token, SystemClock.uptimeMillis());
	}

	private void close(GodotEditText edit) {
		if (pending != null && pending.edit == edit) pending = null;
		if (automatic == edit) {
			automatic = null;
			if (getActivity() instanceof GodotApp activity) activity.onGameKeyboardClosedFromGodot();
		}
		edit.hideKeyboard();
	}

	@Override public void onMainPause() {
		ui.removeCallbacksAndMessages(this);
		pending = null;
		if (automatic != null) close(automatic);
	}

	@Override public void onMainDestroy() {
		onMainPause();
	}
}
