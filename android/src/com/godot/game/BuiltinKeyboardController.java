package com.godot.game;

import android.app.Activity;
import android.util.Log;
import android.view.inputmethod.InputMethodManager;

import org.godotengine.godot.Godot;
import org.godotengine.godot.input.GodotEditText;
import org.godotengine.godot.input.GodotInputHandler;

import java.util.function.Supplier;

/**
 * UI-thread owner of the built-in full PC keyboard.
 *
 * <p>Two on-screen keyboard kinds share one floating switcher: the built-in
 * keyboard (simulated hardware key events) and the Godot system IME path. Only
 * one is visible at a time, and either tab can be chosen from the switcher that
 * floats just above whichever keyboard is showing.</p>
 */
final class BuiltinKeyboardController implements BuiltinKeyboardView.Listener {
	private static final String TAG = "BuiltinKeyboard";
	private static final long IDLE_DELAY_MS = 4000L;
	private static final float IDLE_ALPHA = 0.55f;

	private final GodotApp activity;
	private final BuiltinKeyboardState state = new BuiltinKeyboardState();
	private final Runnable idleFade = this::applyIdleFade;
	private BuiltinKeyboardView view;
	private FloatingKeyboardOverlayView floatingButton;
	private GodotEditText boundEditText;
	private boolean visible;
	private boolean deferredSystemIme;
	private boolean systemImeWasVisible;
	private final BuiltinKeyboardDispatcher dispatcher;
	private boolean paused;
	private boolean toggling;

	BuiltinKeyboardController(GodotApp activity) {
		this(activity, () -> BuiltinKeyboardDispatcher.resolveHandler(activity.getGodot()));
	}

	BuiltinKeyboardController(GodotApp activity, Supplier<GodotInputHandler> input) {
		this.activity = activity;
		dispatcher = new BuiltinKeyboardDispatcher(input);
		state.setObserver(() -> {
			dispatcher.syncModifiers(state.metaState());
			if (view != null) view.refresh();
		});
	}

	// region settings / lifecycle

	static boolean isEnabled(Activity activity) {
		return ExtraSettingsRepository.isBuiltinKeyboardEnabled(activity);
	}

	/** Re-reads the setting and synchronizes the panel with it. */
	void onResume() {
		paused = false;
		if (activity.hasWindowFocus()) dispatcher.resume();
		syncFloatingButton();
		if (!isEnabled(activity)) {
			dismissAll();
			detach();
			return;
		}
		ensureView();
		// Returning to the game never reopens a keyboard without an input request.
		hideBoth(false);
	}

	void onWindowFocusChanged(boolean hasFocus) {
		if (hasFocus) {
			if (!paused) dispatcher.resume();
		} else {
			if (activity.isInputSourceBound()) dispatcher.suspend();
			if (view != null) view.resetKeys();
		}
	}

	void onPause() {
		paused = true;
		if (activity.isInputSourceBound()) dispatcher.suspend();
		dismissAll();
		detach();
		if (floatingButton != null) {
			floatingButton.detach();
			floatingButton = null;
		}
	}

	void onGodotMainLoopStarted() {
		if (!isEnabled(activity)) return;
		ensureView();
		pumpDeferredSystemIme();
	}

	/** Returns true when the built-in panel handled the Back key. */
	boolean handleBackPressed() {
		if (!visible || state.getActiveTab() != BuiltinKeyboardState.Tab.BUILTIN) return false;
		selectTab(BuiltinKeyboardState.Tab.SYSTEM);
		return true;
	}

	private void detach() {
		if (view != null) {
			view.detach();
			view = null;
		}
		boundEditText = null;
		visible = false;
		deferredSystemIme = false;
		systemImeWasVisible = false;
	}

	private void ensureView() {
		if (view != null) return;
		view = new BuiltinKeyboardView(activity, this);
		view.attachTo(activity);
	}

	private void syncFloatingButton() {
		boolean enabled = false;
		try {
			enabled = new ExtraSettingsRepository(activity).loadSettingsJson()
				.optBoolean(ExtraSettingsRepository.KEY_FLOATING_KEYBOARD_ENABLED, false);
		} catch (Exception exception) {
			Log.w(TAG, "Unable to read floating keyboard setting; disabling it.", exception);
		}
		if (enabled) {
			if (floatingButton == null) {
				floatingButton = new FloatingKeyboardOverlayView(activity, activity::showSoftKeyboardForGame);
			}
			floatingButton.attach();
		} else if (floatingButton != null) {
			floatingButton.detach();
			floatingButton = null;
		}
	}

	// endregion

	// region show / hide

	/** Shared request path; true means either keyboard kind is handled by this controller. */
	boolean showKeyboard() {
		if (!isEnabled(activity) || activity.getGodot() == null) {
			return GodotKeyboardBridge.showSystemKeyboard(activity.getGodot(), activity.getKeyboardHostView());
		}
		GodotEditText editText = GodotKeyboardBridge.findGodotEditText(activity.getKeyboardHostView());
		if (editText == null || !GodotKeyboardBridge.isGodotInputReady(activity.getGodot())) {
			Log.w(TAG, "Godot text-input proxy is unavailable; built-in keyboard not shown.");
			return false;
		}
		boundEditText = editText;
		return selectTab(state.getActiveTab());
	}

	/** Selects a keyboard kind without issuing a second system IME request in the caller. */
	private boolean selectTab(BuiltinKeyboardState.Tab tab) {
		if (toggling) return false;
		toggling = true;
		try {
			state.setActiveTab(tab);
			ensureView();
			systemImeWasVisible = false;
			if (tab == BuiltinKeyboardState.Tab.BUILTIN) {
				hideNativeIme();
				hideSystemIme();
				deferredSystemIme = false;
				visible = true;
				boundEditText = resolveEditText();
				view.showBuiltin();
				view.setAlpha(1f);
				scheduleIdleFade();
				Log.i(TAG, "Showing built-in full keyboard.");
				return true;
			}
			showSystemIme();
			return true;
		} finally {
			toggling = false;
		}
	}

	private void showSystemIme() {
		visible = true;
		deferredSystemIme = false;
		view.showSwitcherOnly();
		view.setAlpha(1f);
		if (!GodotKeyboardBridge.showSystemKeyboard(activity.getGodot(), activity.getKeyboardHostView())) {
			Log.w(TAG, "System IME request was not accepted yet; will retry when the main loop starts.");
			deferredSystemIme = true;
			return;
		}
		scheduleIdleFade();
	}

	private void pumpDeferredSystemIme() {
		if (!deferredSystemIme || view == null) return;
		if (GodotKeyboardBridge.showSystemKeyboard(activity.getGodot(), activity.getKeyboardHostView())) {
			deferredSystemIme = false;
			scheduleIdleFade();
		}
	}

	/** Hides both the keyboard and its switcher, retaining only the floating shortcut. */
	void hideBoth(boolean requestGodotHide) {
		boolean wasVisible = visible;
		visible = false;
		deferredSystemIme = false;
		systemImeWasVisible = false;
		cancelIdleFade();
		if (view != null) {
			view.onHidden();
			view.setAlpha(1f);
		}
		if (wasVisible) {
			hideSystemIme();
			if (requestGodotHide) hideNativeIme();
		}
	}

	/** Removes the panel and hides any IME, e.g. when leaving the game activity. */
	void dismissAll() {
		hideBoth(true);
		boundEditText = null;
	}

	private void hideSystemIme() {
		GodotEditText editText = resolveEditText();
		if (editText != null) {
			try {
				editText.hideKeyboard();
			} catch (RuntimeException exception) {
				Log.w(TAG, "Unable to hide Godot text-input proxy keyboard.", exception);
			}
			InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
			if (imm != null) {
				imm.hideSoftInputFromWindow(editText.getWindowToken(), 0);
			}
		}
	}

	/** Tells Godot the text field is no longer being edited. */
	private void hideNativeIme() {
		Godot godot = activity.getGodot();
		if (godot == null || godot.getIo() == null) return;
		try {
			godot.getIo().hideKeyboard();
		} catch (RuntimeException exception) {
			Log.w(TAG, "Unable to notify Godot that the keyboard closed.", exception);
		}
	}

	private GodotEditText resolveEditText() {
		if (boundEditText != null) return boundEditText;
		boundEditText = GodotKeyboardBridge.findGodotEditText(activity.getKeyboardHostView());
		return boundEditText;
	}

	private void applyIdleFade() {
		if (visible && !deferredSystemIme && view != null) {
			view.animate().alpha(IDLE_ALPHA).setDuration(180).start();
		}
	}

	private void scheduleIdleFade() {
		cancelIdleFade();
		if (view == null) return;
		view.postDelayed(idleFade, IDLE_DELAY_MS);
	}

	private void cancelIdleFade() {
		if (view != null) {
			view.removeCallbacks(idleFade);
			view.animate().cancel();
		}
	}

	// endregion

	// region BuiltinKeyboardView.Listener

	@Override
	public BuiltinKeyboardState getState() {
		return state;
	}

	@Override
	public void onKeyDown(BuiltinKeyboardLayout.Key key) {
		cancelIdleFade();
		view.setAlpha(1f);
		int meta = state.metaState();
		if (state.hasModifiers()) dispatcher.syncModifiers(meta);
		dispatcher.press(key.keyCode, meta);
	}

	@Override
	public void onKeyUp(BuiltinKeyboardLayout.Key key) {
		dispatcher.release(key.keyCode, state.metaState());
	}

	@Override
	public void onSelectBuiltinTab() {
		selectTab(BuiltinKeyboardState.Tab.BUILTIN);
	}

	@Override
	public void onSelectSystemTab() {
		selectTab(BuiltinKeyboardState.Tab.SYSTEM);
	}

	@Override
	public void onCloseKeyboard() {
		hideBoth(true);
	}

	@Override
	public void onSystemImeVisibilityChanged(boolean imeVisible) {
		if (!visible || state.getActiveTab() != BuiltinKeyboardState.Tab.SYSTEM) return;
		if (imeVisible) {
			systemImeWasVisible = true;
		} else if (systemImeWasVisible) {
			// Ignore initial hidden insets while showKeyboard is still opening the IME.
			hideBoth(false);
		}
	}

	// endregion

	/** Diagnostics helper for the ADB automation status endpoint. */
	String describeState() {
		return "builtinKeyboardEnabled=" + isEnabled(activity)
			+ " visible=" + visible
			+ " tab=" + state.getActiveTab()
			+ " systemImmediatelyVisible=" + deferredSystemIme
			+ " shift=" + state.getState(BuiltinKeyboardLayout.Modifier.SHIFT)
			+ " ctrl=" + state.getState(BuiltinKeyboardLayout.Modifier.CTRL)
			+ " alt=" + state.getState(BuiltinKeyboardLayout.Modifier.ALT)
			+ " meta=" + state.getState(BuiltinKeyboardLayout.Modifier.META)
			+ " caps=" + state.isCapsLock();
	}
}
