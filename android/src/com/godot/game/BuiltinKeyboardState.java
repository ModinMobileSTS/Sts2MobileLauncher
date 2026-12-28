package com.godot.game;

import android.view.KeyEvent;

import com.godot.game.BuiltinKeyboardLayout.Modifier;

/** Sticky keys and fingers currently resting on modifiers are independent owners. */
final class BuiltinKeyboardState {
	enum ArmState { OFF, LATCHED, LOCKED }
	enum Tab { BUILTIN, SYSTEM }

	private Tab activeTab = Tab.BUILTIN;
	private int latched;
	private int locked;
	private int held;
	private boolean rightShift;
	private boolean capsLock;
	private Runnable observer;

	void setObserver(Runnable observer) {
		this.observer = observer;
	}

	private void notifyChanged() {
		if (observer != null) observer.run();
	}

	/** Single tap: OFF → LATCHED → LOCKED → OFF. */
	void tapModifier(Modifier modifier) {
		int mask = modifier.mask;
		if ((locked & mask) != 0) {
			locked &= ~mask;
		} else if ((latched & mask) != 0) {
			latched &= ~mask;
			locked |= mask;
		} else {
			latched |= mask;
		}
		notifyChanged();
	}

	void lockModifier(Modifier modifier) {
		latched &= ~modifier.mask;
		locked |= modifier.mask;
		notifyChanged();
	}

	/** A short chord must work before the long-press timer has fired. */
	void setHeld(BuiltinKeyboardLayout.Key key, boolean down) {
		if (down) {
			if (key.modifier == Modifier.SHIFT && !isShiftActive()) {
				rightShift = key.keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT;
			}
			held |= key.modifier.mask;
		} else {
			held &= ~key.modifier.mask;
		}
		notifyChanged();
	}

	ArmState getState(Modifier modifier) {
		if ((locked & modifier.mask) != 0) return ArmState.LOCKED;
		return (latched & modifier.mask) != 0 ? ArmState.LATCHED : ArmState.OFF;
	}

	boolean isShiftActive() {
		return ((latched | locked | held) & KeyEvent.META_SHIFT_ON) != 0;
	}

	boolean isCapsLock() {
		return capsLock;
	}

	void toggleCapsLock() {
		capsLock = !capsLock;
		notifyChanged();
	}

	boolean hasModifiers() {
		return (latched | locked | held) != 0;
	}

	int latchedModifiers() {
		return latched;
	}

	void releaseLatched(int used) {
		if ((latched & used) == 0) return;
		latched &= ~used;
		notifyChanged();
	}

	Tab getActiveTab() {
		return activeTab;
	}

	void setActiveTab(Tab tab) {
		activeTab = tab == null ? Tab.BUILTIN : tab;
	}

	/** Hide and focus loss clear the keyboard, not the user's tab choice. */
	void reset() {
		latched = locked = held = 0;
		rightShift = capsLock = false;
		notifyChanged();
	}

	int metaState() {
		int mask = held | latched | locked;
		if (rightShift && (mask & KeyEvent.META_SHIFT_ON) != 0) {
			mask = (mask & ~KeyEvent.META_SHIFT_LEFT_ON) | KeyEvent.META_SHIFT_RIGHT_ON;
		}
		return capsLock ? mask | KeyEvent.META_CAPS_LOCK_ON : mask;
	}
}
