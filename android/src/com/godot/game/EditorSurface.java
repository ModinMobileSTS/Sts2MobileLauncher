package com.godot.game;

import android.content.Context;
import android.graphics.Typeface;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import io.github.rosemoe.sora.widget.CodeEditor;
import io.github.rosemoe.sora.widget.SelectionMovement;
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion;
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme;
import io.github.rosemoe.sora.widget.schemes.SchemeDarcula;

import static com.godot.game.ExtraSettingsUi.dp;

final class EditorSurface {
	private EditorSurface() {}

	static void configure(CodeEditor editor) {
		Context context = editor.getContext();
		editor.setEditable(false);
		editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
		editor.getComponent(EditorAutoCompletion.class).setEnabled(false);
		editor.setColorScheme(colors(context));
		editor.setTypefaceText(Typeface.MONOSPACE);
		editor.setTypefaceLineNumber(Typeface.MONOSPACE);
		editor.setTextSize(15);
		editor.setLineSpacingExtra(dp(context, 4));
		editor.setPinLineNumber(true);
		editor.setLineNumberMarginLeft(dp(context, 8));
		editor.setDividerMargin(dp(context, 8), dp(context, 10));
		editor.setDividerWidth(dp(context, 1));
	}

	private static EditorColorScheme colors(Context context) {
		EditorColorScheme scheme = new SchemeDarcula();
		int accent = context.getColor(R.color.sts2_crash_primary);
		scheme.setColor(EditorColorScheme.WHOLE_BACKGROUND, context.getColor(R.color.sts2_crash_background));
		scheme.setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, context.getColor(R.color.sts2_crash_surface));
		scheme.setColor(EditorColorScheme.CURRENT_LINE, context.getColor(R.color.sts2_crash_surface_container));
		scheme.setColor(EditorColorScheme.LINE_DIVIDER, context.getColor(R.color.sts2_crash_surface_variant));
		scheme.setColor(EditorColorScheme.LINE_NUMBER, 0xff8892a9);
		scheme.setColor(EditorColorScheme.LINE_NUMBER_CURRENT, accent);
		scheme.setColor(EditorColorScheme.SELECTION_INSERT, accent);
		scheme.setColor(EditorColorScheme.SELECTION_HANDLE, accent);
		scheme.setColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND, 0xff394b80);
		scheme.setColor(EditorColorScheme.MATCHED_TEXT_BACKGROUND, 0xff285449);
		scheme.setColor(EditorColorScheme.TEXT_NORMAL, 0xffe0e5f2);
		scheme.setColor(EditorColorScheme.COMMENT, 0xff909bb2);
		scheme.setColor(EditorColorScheme.ATTRIBUTE_NAME, 0xffffbd83);
		scheme.setColor(EditorColorScheme.LITERAL, 0xffa3d9a5);
		scheme.setColor(EditorColorScheme.KEYWORD, 0xffd0a8ff);
		scheme.setColor(EditorColorScheme.IDENTIFIER_VAR, 0xffff9f92);
		scheme.setColor(EditorColorScheme.OPERATOR, 0xffadb9d6);
		scheme.setColor(EditorColorScheme.FUNCTION_NAME, 0xff80ccff);
		scheme.setColor(EditorColorScheme.HTML_TAG, 0xff80ccff);
		return scheme;
	}

	static void bindSymbols(LinearLayout strip, CodeEditor editor, EditorSearchPanel search) {
		Context context = strip.getContext();
		TypedValue ripple = new TypedValue();
		context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true);
		int size = dp(context, 48);
		View.OnClickListener onKey = view -> {
			String key = (String) view.getTag();
			if (search.handleSymbol(key) || !editor.isEditable()) return;
			editor.requestFocus();
			switch (key) {
				case "LEFT" -> editor.moveSelection(SelectionMovement.LEFT);
				case "RIGHT" -> editor.moveSelection(SelectionMovement.RIGHT);
				case "TAB" -> editor.indentOrCommitTab();
				default -> editor.commitText(key, false, false);
			}
			editor.notifyIMEExternalCursorChange();
		};
		for (String key : KEYS) {
			View button = switch (key) {
				case "TAB" -> iconKey(context, "keyboard_tab", R.string.text_editor_tab);
				case "LEFT" -> iconKey(context, "arrow_back", R.string.text_editor_left);
				case "RIGHT" -> iconKey(context, "arrow_forward", R.string.text_editor_right);
				default -> {
					TextView symbol = new TextView(context);
					symbol.setText(key);
					symbol.setGravity(Gravity.CENTER);
					symbol.setTypeface(Typeface.MONOSPACE);
					symbol.setTextSize(18);
					symbol.setTextColor(context.getColor(R.color.sts2_crash_on_surface));
					yield symbol;
				}
			};
			button.setBackgroundResource(ripple.resourceId);
			button.setPadding(0, 0, 0, 0);
			button.setTag(key);
			button.setOnClickListener(onKey);
			strip.addView(button, size, size);
		}
	}

	private static final String[] KEYS = {"TAB", "LEFT", "RIGHT", "{", "}", "[", "]", "\"", ":", ",", "=", "/", "#",
		"'", "(", ")", ";", ".", "_", "+", "-", "*", "\\", "<", ">", "!", "?", "&", "|", "$", "@", "%", "~", "`", "^"};

	private static ImageButton iconKey(Context context, String icon, int description) {
		ImageButton action = new ImageButton(context);
		action.setImageDrawable(MaterialSymbols.drawable(context, icon, context.getColor(R.color.sts2_crash_primary), 21));
		action.setContentDescription(context.getString(description));
		return action;
	}
}
