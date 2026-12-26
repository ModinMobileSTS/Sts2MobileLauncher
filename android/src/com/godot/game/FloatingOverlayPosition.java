package com.godot.game;

import android.view.View;

/** Moves a floating control above Godot's SurfaceView without changing its hit area. */
final class FloatingOverlayPosition {
	private FloatingOverlayPosition() {}

	static void moveTo(View button, float x, float y) {
		if (button.getX() == x && button.getY() == y) return;
		button.setX(x);
		button.setY(y);
		// Translation only invalidates drawing. ViewRoot collects the window's
		// transparent region after layout; otherwise it can still cut a hole
		// for the game surface at the new position and clip the button there.
		if (!button.isInLayout()) button.getParent().requestTransparentRegion(button);
	}
}
