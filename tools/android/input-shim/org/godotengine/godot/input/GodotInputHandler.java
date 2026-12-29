package org.godotengine.godot.input;

import android.content.Context;
import android.hardware.input.InputManager;
import android.util.SparseArray;
import android.util.SparseBooleanArray;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.godotengine.godot.Godot;

/** Preserves Godot's input queue and pool while adapting Android event sources. */
public class GodotInputHandler extends GodotInputHandlerBase {
    private static final int LEFT_TRIGGER = 4, RIGHT_TRIGGER = 5;
    private static volatile Set<String> launchSwaps = Collections.emptySet();
    private final Set<String> swappedGamepads = launchSwaps;
    private final SparseBooleanArray swappedDeviceIds = new SparseBooleanArray(0);
    private final SparseArray<TriggerAxes> triggerAxes = new SparseArray<>();
    private final InputManager inputs;

    /** The launcher supplies its read-only preference snapshot before creating Godot. */
    public static void setSwappedGamepadsForLaunch(Set<String> descriptors) {
        launchSwaps = descriptors;
    }

    public GodotInputHandler(Context context, Godot godot) {
        super(context, godot);
        inputs = context.getSystemService(InputManager.class);
    }

    // Godot numbers the device's sorted MotionRanges, excluding hats. The two
    // trigger slots can shift when a stick is absent or extra axes are present.
    private static final class TriggerAxes {
        final int left, right;
        final int[] slots;

        TriggerAxes(List<Integer> axes) {
            int lt = axes.indexOf(MotionEvent.AXIS_LTRIGGER);
            int rt = axes.indexOf(MotionEvent.AXIS_RTRIGGER);
            left = lt >= 0 ? lt : axes.indexOf(MotionEvent.AXIS_BRAKE);
            right = rt >= 0 ? rt : axes.indexOf(MotionEvent.AXIS_GAS);
            slots = new int[axes.size()];
            for (int i = 0; i < slots.length; i++) {
                int axis = axes.get(i);
                if (i == left) slots[i] = LEFT_TRIGGER;
                else if (i == right) slots[i] = RIGHT_TRIGGER;
                else if ((i == LEFT_TRIGGER && left >= 0) || (i == RIGHT_TRIGGER && right >= 0)
                        || axis == MotionEvent.AXIS_BRAKE || axis == MotionEvent.AXIS_GAS) slots[i] = -1;
                else slots[i] = i;
            }
        }
    }

    @Override public void onInputDeviceAdded(int deviceId) {
        super.onInputDeviceAdded(deviceId);
        Joystick joystick = mJoysticksDevices.get(deviceId);
        if (joystick == null) return;
        triggerAxes.put(mJoystickIds.get(deviceId), new TriggerAxes(joystick.axes));
        if (!swappedGamepads.isEmpty()) {
            InputDevice device = inputs.getInputDevice(deviceId);
            if (device != null && swappedGamepads.contains(device.getDescriptor())) swappedDeviceIds.put(deviceId, true);
        }
    }

    @Override public void onInputDeviceRemoved(int deviceId) {
        swappedDeviceIds.delete(deviceId);
        triggerAxes.remove(mJoystickIds.get(deviceId, -1));
        super.onInputDeviceRemoved(deviceId);
    }

    @Override void handleJoystickAxisEvent(int device, int axis, float value) {
        int slot = triggerAxes.get(device).slots[axis];
        if (slot >= 0) super.handleJoystickAxisEvent(device, slot, value);
    }

    private boolean triggerKey(int code, KeyEvent event, boolean down) {
        if ((code != KeyEvent.KEYCODE_BUTTON_L2 && code != KeyEvent.KEYCODE_BUTTON_R2)
                || !(event.isFromSource(InputDevice.SOURCE_GAMEPAD) || event.isFromSource(InputDevice.SOURCE_JOYSTICK)))
            return false;
        int id = mJoystickIds.get(event.getDeviceId(), -1);
        if (id < 0) return false;
        TriggerAxes axes = triggerAxes.get(id);
        boolean left = code == KeyEvent.KEYCODE_BUTTON_L2;
        // Prefer a real axis over its companion key. Godot's default Android
        // map has no buttons 15/16, and button 15 also means Xbox Share.
        if ((left ? axes.left : axes.right) < 0 && (!down || event.getRepeatCount() == 0))
            super.handleJoystickAxisEvent(id, left ? LEFT_TRIGGER : RIGHT_TRIGGER, down ? 1f : 0f);
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int previous = GodotInputSourceBridge.pushSource(GodotInputSourceBridge.motionSource(event));
        try {
            return super.onTouchEvent(event);
        } finally {
            GodotInputSourceBridge.popSource(previous);
        }
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        int previous = GodotInputSourceBridge.pushSource(GodotInputSourceBridge.motionSource(event));
        try {
            return super.onGenericMotionEvent(event);
        } finally {
            GodotInputSourceBridge.popSource(previous);
        }
    }

    /** Shell touch-to-mouse conversion; never a physical mouse activity boundary. */
    public boolean onSyntheticTouchMouseEvent(MotionEvent event) {
        int previous = GodotInputSourceBridge.pushSource(GodotInputSourceBridge.TOUCH);
        try {
            return super.onGenericMotionEvent(event);
        } finally {
            GodotInputSourceBridge.popSource(previous);
        }
    }

    // Godot uses the method argument for joystick buttons and the original event for keyboard input.
    private int gamepadKey(int code, KeyEvent event) {
        if (swappedDeviceIds.size() == 0 || !swappedDeviceIds.get(event.getDeviceId())) return code;
        return switch (code) {
            case KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_BUTTON_B;
            case KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BUTTON_A;
            case KeyEvent.KEYCODE_BUTTON_X -> KeyEvent.KEYCODE_BUTTON_Y;
            case KeyEvent.KEYCODE_BUTTON_Y -> KeyEvent.KEYCODE_BUTTON_X;
            default -> code;
        };
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (triggerKey(keyCode, event, true)) return true;
        int previous = GodotInputSourceBridge.pushSource(GodotInputSourceBridge.keySource(keyCode, event));
        try {
            return super.onKeyDown(gamepadKey(keyCode, event), event);
        } finally {
            GodotInputSourceBridge.popSource(previous);
        }
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (triggerKey(keyCode, event, false)) return true;
        int previous = GodotInputSourceBridge.pushSource(GodotInputSourceBridge.keySource(keyCode, event));
        try {
            return super.onKeyUp(gamepadKey(keyCode, event), event);
        } finally {
            GodotInputSourceBridge.popSource(previous);
        }
    }

    // GestureDetector may invoke a delayed long-press outside the high-level scope.
    @Override boolean handleMouseEvent(MotionEvent event, int action, int buttons, boolean doubleClick) {
        int previous = GodotInputSourceBridge.pushMotionSource(event);
        try {
            return super.handleMouseEvent(event, action, buttons, doubleClick);
        } finally {
            GodotInputSourceBridge.popSource(previous);
        }
    }

    @Override boolean handleTouchEvent(MotionEvent event, int action, boolean doubleTap) {
        int previous = GodotInputSourceBridge.pushMotionSource(event);
        try {
            return super.handleTouchEvent(event, action, doubleTap);
        } finally {
            GodotInputSourceBridge.popSource(previous);
        }
    }

    @Override boolean handleMouseEvent(int eventAction, int buttonsMask, float x, float y,
            float deltaX, float deltaY, boolean doubleClick, boolean sourceMouseRelative,
            float pressure, float tiltX, float tiltY) {
        switch (eventAction) {
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_EXIT:
            case MotionEvent.ACTION_HOVER_MOVE:
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_SCROLL:
                return super.handleMouseEvent(eventAction, buttonsMask, x, y, deltaX, deltaY,
                        doubleClick, sourceMouseRelative, pressure, tiltX, tiltY);
            default:
                return false;
        }
    }
}
