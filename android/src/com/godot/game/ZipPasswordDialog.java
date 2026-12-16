package com.godot.game;

import android.app.Activity;
import android.content.DialogInterface;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Only the import worker waits. Back, dismissal and Activity destruction all cancel that wait. */
final class ZipPasswordDialog implements ZipImport.PasswordPrompt {
	private final Activity activity;
	private AlertDialog active;

	ZipPasswordDialog(Activity activity) {
		this.activity = activity;
	}

	@Override public char[] request(String displayName, boolean retry) {
		CompletableFuture<char[]> answer = new CompletableFuture<>();
		activity.runOnUiThread(() -> {
			if (activity.isFinishing() || activity.isDestroyed() || answer.isDone()) {
				answer.complete(null);
				return;
			}
			show(displayName, retry, answer);
		});
		try {
			return answer.get();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			answer.complete(null);
			char[] unused = answer.getNow(null);
			if (unused != null) Arrays.fill(unused, '\0');
			activity.runOnUiThread(this::dismiss);
			return null;
		} catch (ExecutionException failure) {
			throw new IllegalStateException(failure.getCause());
		}
	}

	private void show(String displayName, boolean retry, CompletableFuture<char[]> answer) {
		TextInputLayout field = new TextInputLayout(activity);
		field.setHint(activity.getString(R.string.zip_password_hint));
		field.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
		field.setEndIconMode(TextInputLayout.END_ICON_PASSWORD_TOGGLE);
		if (Build.VERSION.SDK_INT >= 26) field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
		TextInputEditText input = new TextInputEditText(field.getContext());
		input.setSingleLine(true);
		input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
		input.setSaveEnabled(false);
		input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
		field.addView(input);
		if (retry) field.setError(activity.getString(R.string.zip_password_wrong));

		AlertDialog dialog = ExtraSettingsUi.scrollableDialog(activity, displayName, field)
			.setTitle(R.string.zip_password_title)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(android.R.string.ok, null)
			.create();
		dialog.setOnDismissListener(ignored -> {
			input.setText("");
			if (active == dialog) active = null;
			answer.complete(null);
		});
		active = dialog;
		dialog.show();
		View submit = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
		submit.setOnClickListener(v -> {
			Editable text = input.getText();
			if (text == null || text.length() == 0) {
				field.setError(activity.getString(R.string.zip_password_required));
				return;
			}
			char[] value = new char[text.length()];
			text.getChars(0, text.length(), value, 0);
			text.clear();
			if (!answer.complete(value)) Arrays.fill(value, '\0');
			dialog.dismiss();
		});
		input.setOnEditorActionListener((v, action, event) -> action == EditorInfo.IME_ACTION_DONE && submit.performClick());
		input.requestFocus();
	}

	void dismiss() {
		if (active != null) active.dismiss();
	}
}
