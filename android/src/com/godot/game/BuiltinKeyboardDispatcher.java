package com.godot.game;

import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import org.godotengine.godot.Godot;
import org.godotengine.godot.GodotRenderView;
import org.godotengine.godot.input.GodotInputHandler;

import java.util.function.Supplier;

/** UI-thread owner of the virtual keys currently down in Godot. */
final class BuiltinKeyboardDispatcher {
	private static final String TAG = "BuiltinKeyboard";
	private final Supplier<GodotInputHandler> input;
	private final SparseArray<KeyEvent> pressed = new SparseArray<>();
	private GodotInputHandler handler;
	private boolean suspended;

	BuiltinKeyboardDispatcher(Supplier<GodotInputHandler> input) {
		this.input = input;
	}

	static GodotInputHandler resolveHandler(Godot godot) {
		if (godot == null || !godot.isInitialized()) return null;
		GodotRenderView renderView = godot.getRenderView();
		return renderView == null ? null : renderView.getInputHandler();
	}

	// GodotLib.key carries no Android metaState. Godot remembers each modifier
	// from its own physical down/up events, not from the following key's flags.
	void syncModifiers(int meta) {
		if (suspended) return;
		sync(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON, meta);
		sync(KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.META_ALT_ON, meta);
		sync(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.META_SHIFT_LEFT_ON, meta);
		sync(KeyEvent.KEYCODE_SHIFT_RIGHT, KeyEvent.META_SHIFT_RIGHT_ON, meta);
		sync(KeyEvent.KEYCODE_META_LEFT, KeyEvent.META_META_ON, meta);
	}

	private void sync(int code, int flag, int meta) {
		boolean down = (meta & flag) != 0;
		if (down == (pressed.get(code) != null)) return;
		if (down) press(code, meta);
		else release(code, meta);
	}

	void press(int code, int meta) {
		if (suspended) return;
		if (handler == null) handler = input.get();
		if (handler == null) return;
		long now = SystemClock.uptimeMillis();
		KeyEvent previous = pressed.get(code);
		KeyEvent event = previous == null
			? event(now, now, KeyEvent.ACTION_DOWN, code, meta)
			: KeyEvent.changeTimeRepeat(previous, now, previous.getRepeatCount() + 1);
		try {
			if (handler.onKeyDown(code, event)) pressed.put(code, event);
		} catch (RuntimeException exception) {
			Log.e(TAG, "Failed to press key " + code, exception);
		}
		if (pressed.size() == 0) handler = null;
	}

	void release(int code, int meta) {
		if (suspended) return;
		KeyEvent down = pressed.get(code);
		if (down == null) return;
		// Keep the same Unicode-derived logical key if Shift was lifted first.
		if (!KeyEvent.isModifierKey(code)) meta = down.getMetaState();
		try {
			handler.onKeyUp(code, event(down.getDownTime(), SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, meta));
		} catch (RuntimeException exception) {
			Log.e(TAG, "Failed to release key " + code, exception);
		}
		pressed.remove(code);
		if (pressed.size() == 0) handler = null;
	}

	private static KeyEvent event(long downTime, long now, int action, int code, int meta) {
		return new KeyEvent(downTime, now, action, code, 0, meta,
			KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
	}

	// The input-source bridge discards queued events on focus loss. When bound,
	// balance only our outstanding presses at the start of the next active epoch.
	void suspend() {
		suspended = true;
	}

	void resume() {
		if (!suspended) return;
		suspended = false;
		for (int i = pressed.size() - 1; i >= 0; i--) {
			int code = pressed.keyAt(i);
			if (!KeyEvent.isModifierKey(code)) release(code, 0);
		}
		syncModifiers(0);
	}
}
