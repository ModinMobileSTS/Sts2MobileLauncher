package com.godot.game;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
import androidx.appcompat.widget.TooltipCompat;
import androidx.lifecycle.ViewModelProvider;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.Date;

import io.github.rosemoe.sora.event.ContentChangeEvent;
import io.github.rosemoe.sora.event.SelectionChangeEvent;
import io.github.rosemoe.sora.text.Cursor;
import io.github.rosemoe.sora.text.LineSeparator;
import io.github.rosemoe.sora.widget.CodeEditor;

public class TextEditorActivity extends AppCompatActivity {
	public static final String EXTRA_FILE_PATH = "com.godot.game.extra.FILE_PATH";
	public static final String EXTRA_ROOT_PATH = "com.godot.game.extra.ROOT_PATH";

	private static final String STATE_EXTERNAL_EDIT = "pendingExternalEdit";
	private static final String SORA_LICENSE = "Sora Editor · LGPL 2.1+";

	private MaterialToolbar toolbar;
	private TextView title, meta, position, syntax;
	private View dirtyIndicator, symbols;
	private CodeEditor editor;
	private EditorSearchPanel search;
	private EditorDocument document;
	private MenuItem undo, redo, save, find, external;
	private File targetFile;
	private boolean pendingReloadAfterExternalEdit;
	private boolean updatePosted;
	private final Runnable updateAfterEdit = () -> {
		updatePosted = false;
		updateActions();
	};

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		ExtraSettingsUi.applyPhonePortraitTabletFreeOrientation(this);
		SystemBarInsetsHelper.enableEdgeToEdge(this);
		setContentView(R.layout.activity_text_editor);
		String path = getIntent().getStringExtra(EXTRA_FILE_PATH);
		targetFile = TextUtils.isEmpty(path) ? null : new File(path);
		pendingReloadAfterExternalEdit = savedInstanceState != null && savedInstanceState.getBoolean(STATE_EXTERNAL_EDIT);
		document = new ViewModelProvider(this).get(EditorDocument.class);
		toolbar = findViewById(R.id.toolbar);
		SystemBarInsetsHelper.applySystemBarPadding(toolbar, true, true, false, true);
		SystemBarInsetsHelper.applySystemBarPaddingWithIme(findViewById(R.id.content_container), false, true, true, true);
		bindToolbar();
		bindEditor();
		getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
			@Override public void handleOnBackPressed() { handleBackNavigation(); }
		});
		if (document.state.getValue() == null) document.load(targetFile);
		document.state.observe(this, this::onDocumentState);
	}

	private void bindToolbar() {
		toolbar.setNavigationIcon(MaterialSymbols.drawable(this, "arrow_back", getColor(R.color.sts2_crash_on_surface), 24));
		toolbar.setNavigationOnClickListener(v -> handleBackNavigation());
		undo = action(R.id.action_editor_undo, "undo", () -> { if (editor.isEditable()) editor.undo(); });
		redo = action(R.id.action_editor_redo, "redo", () -> { if (editor.isEditable()) editor.redo(); });
		find = action(R.id.action_editor_search, "search", () -> {
			if (search.isOpen()) search.close(); else search.open();
		});
		save = action(R.id.action_save_text, "save", () -> document.save(targetFile, false));
		external = action(R.id.action_open_external_editor, "open_in_new", this::openExternalEditor);
		action(R.id.action_editor_more, "more_vert", this::showMore);
		// Reserve a full touch target per action. On narrow windows external edit moves to More.
		toolbar.addOnLayoutChangeListener((v, left, top, right, bottom, ol, ot, or, ob) -> {
			int width = right - left - v.getPaddingLeft() - v.getPaddingRight();
			external.setVisible(width >= ExtraSettingsUi.dp(this, 352));
		});
	}

	private MenuItem action(int id, String glyph, Runnable run) {
		MenuItem item = toolbar.getMenu().findItem(id);
		ColorStateList tint = getColorStateList(R.color.sts2_tools_action);
		item.setIcon(MaterialSymbols.drawable(this, glyph, tint, 24));
		item.setOnMenuItemClickListener(clicked -> {
			run.run();
			return true;
		});
		return item;
	}

	private void bindEditor() {
		title = findViewById(R.id.text_editor_title);
		meta = findViewById(R.id.text_editor_meta);
		dirtyIndicator = findViewById(R.id.editor_dirty);
		position = findViewById(R.id.editor_position);
		syntax = findViewById(R.id.editor_syntax);
		symbols = findViewById(R.id.editor_symbol_scroll);
		title.setText(targetFile == null ? getString(R.string.text_editor_title) : targetFile.getName());
		title.setOnClickListener(v -> showFileDetails());
		TooltipCompat.setTooltipText(title, getString(R.string.text_editor_file_info));
		position.setOnClickListener(v -> goToLine());
		TooltipCompat.setTooltipText(position, getString(R.string.text_editor_position));
		syntax.setOnClickListener(v -> chooseSyntax());
		editor = findViewById(R.id.input_editor_content);
		EditorSurface.configure(editor);
		search = new EditorSearchPanel(this, editor);
		EditorSurface.bindSymbols(findViewById(R.id.editor_symbols), editor, search);
		editor.subscribeEvent(SelectionChangeEvent.class, (event, unsubscribe) -> updatePosition());
		editor.subscribeEvent(ContentChangeEvent.class, (event, unsubscribe) -> {
			if (event.getAction() == ContentChangeEvent.ACTION_SET_NEW_TEXT) return;
			document.onEdit(event);
			// Undo/redo notify before advancing the stack pointer; replacements can send two events.
			if (!updatePosted) {
				updatePosted = true;
				editor.post(updateAfterEdit);
			}
		});
	}

	private void onDocumentState(EditorDocument.State state) {
		if (document.hasSaved) setResult(RESULT_OK);
		boolean ready = document.text != null;
		TextView message = findViewById(R.id.editor_message);
		message.setVisibility(ready ? View.GONE : View.VISIBLE);
		editor.setVisibility(ready ? View.VISIBLE : View.INVISIBLE);
		position.setVisibility(ready ? View.VISIBLE : View.GONE);
		syntax.setVisibility(ready ? View.VISIBLE : View.GONE);
		if (ready && editor.getText() != document.text) {
			editor.setWordwrap(document.wrap);
			editor.setText(document.text, true, null);
			LineSeparator newline = document.text.getLine(0).getLineSeparator();
			editor.setLineSeparator(newline == LineSeparator.NONE ? LineSeparator.LF : newline);
			applySyntax();
			updatePosition();
		}
		if (state == EditorDocument.State.LOADING) {
			if (search.isOpen()) search.close();
			message.setText(R.string.text_editor_status_loading);
		} else if (state == EditorDocument.State.ERROR) {
			if (ready) showError(document.failure);
			else if (document.error == R.string.text_editor_too_large) {
				message.setText(getString(document.error, Formatter.formatFileSize(this, FileBrowserSupport.MAX_EDITABLE_TEXT_BYTES)));
			} else if (document.failure != null) message.setText(errorMessage(document.failure));
			else message.setText(document.error);
		} else if (state == EditorDocument.State.SAVED) {
			if (document.exitAfterSave && !document.isDirty()) finish();
			else notifyUser(getString(R.string.text_editor_saved), Snackbar.LENGTH_SHORT);
		}
		if (ready && (state == EditorDocument.State.SAVED || state == EditorDocument.State.ERROR)) {
			document.state.setValue(EditorDocument.State.READY);
			return;
		}
		meta.setText(state == EditorDocument.State.SAVING ? getString(R.string.text_editor_status_saving) : ready ? "UTF-8" : "");
		external.setEnabled(targetFile != null && state != EditorDocument.State.LOADING && state != EditorDocument.State.SAVING
			&& (ready || document.error != R.string.file_browser_missing_file));
		find.setEnabled(ready);
		updateReadOnly();
	}

	private void updateReadOnly() {
		boolean editable = document.text != null && !document.readOnly;
		if (editor.getEditable() != editable) {
			editor.hideEditorWindows();
			editor.setEditable(editable);
		}
		ImageView icon = findViewById(R.id.editor_file_icon);
		icon.setImageDrawable(MaterialSymbols.drawable(this, document.readOnly ? "visibility" : "code", getColor(R.color.sts2_crash_primary), 18));
		icon.setContentDescription(document.readOnly ? getString(R.string.text_editor_read_only) : null);
		symbols.setVisibility(editable ? View.VISIBLE : View.GONE);
		search.refresh();
		updateActions();
	}

	private void updateActions() {
		boolean dirty = document.isDirty();
		dirtyIndicator.setVisibility(dirty ? View.VISIBLE : View.GONE);
		undo.setEnabled(editor.getEditable() && editor.canUndo());
		redo.setEnabled(editor.getEditable() && editor.canRedo());
		save.setEnabled(dirty && document.state.getValue() != EditorDocument.State.SAVING);
	}

	private void updatePosition() {
		Cursor cursor = editor.getCursor();
		position.setText((cursor.getRightLine() + 1) + ":" + (cursor.getRightColumn() + 1));
	}

	private void showMore() {
		View anchor = toolbar.findViewById(R.id.action_editor_more);
		PopupMenu popup = new PopupMenu(this, anchor == null ? toolbar : anchor, Gravity.END);
		popup.setForceShowIcon(true);
		Menu menu = popup.getMenu();
		if (document.text != null) {
			option(menu, R.string.text_editor_syntax, "code", this::chooseSyntax);
			option(menu, R.string.text_editor_position, "list", this::goToLine);
			option(menu, R.string.log_file_viewer_wrap_text, "wrap_text", () -> {
				document.wrap = !document.wrap;
				editor.setWordwrap(document.wrap);
			}).setCheckable(true).setChecked(document.wrap);
			option(menu, R.string.text_editor_read_only, "visibility", () -> {
				document.readOnly = !document.readOnly;
				updateReadOnly();
			}).setCheckable(true).setChecked(document.readOnly);
		}
		if (!external.isVisible()) {
			option(menu, R.string.file_browser_open_external_edit, "open_in_new", this::openExternalEditor).setEnabled(external.isEnabled());
		}
		option(menu, R.string.text_editor_file_info, "info", this::showFileDetails).setEnabled(targetFile != null);
		popup.show();
	}

	private MenuItem option(Menu menu, int label, String glyph, Runnable run) {
		return menu.add(label).setIcon(MaterialSymbols.drawable(this, glyph, getColor(R.color.sts2_crash_on_surface_variant), 22))
			.setOnMenuItemClickListener(item -> { run.run(); return true; });
	}

	private void chooseSyntax() {
		EditorSyntax[] modes = EditorSyntax.values();
		String[] labels = new String[modes.length];
		for (int i = 0; i < modes.length; i++) labels[i] = modes[i].label();
		new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.text_editor_syntax)
			.setSingleChoiceItems(labels, document.syntax.ordinal(), (dialog, which) -> {
				if (document.syntax != modes[which]) {
					document.syntax = modes[which];
					applySyntax();
				}
				dialog.dismiss();
			})
			.setNegativeButton(android.R.string.cancel, null).show();
	}

	private void applySyntax() {
		syntax.setText(document.syntax.label());
		syntax.setContentDescription(getString(R.string.text_editor_syntax) + ": " + document.syntax.label());
		editor.setTabWidth(document.syntax == EditorSyntax.JSON || document.syntax == EditorSyntax.YAML ? 2 : 4);
		editor.setEditorLanguage(document.syntax.language());
	}

	private void goToLine() {
		EditText input = new EditText(this);
		input.setInputType(InputType.TYPE_CLASS_NUMBER);
		input.setSingleLine(true);
		String range = getString(R.string.text_editor_line_range, editor.getLineCount());
		input.setHint(range);
		AlertDialog dialog = ExtraSettingsUi.scrollableDialog(this, input)
			.setTitle(R.string.text_editor_position)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(android.R.string.ok, null).show();
		dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
			int line;
			try { line = Integer.parseInt(input.getText().toString()); }
			catch (NumberFormatException e) { line = 0; }
			if (line < 1 || line > editor.getLineCount()) {
				input.setError(range);
				return;
			}
			dialog.dismiss();
			editor.requestFocus();
			editor.setSelection(line - 1, 0);
		});
	}

	private void showFileDetails() {
		if (targetFile == null) return;
		String root = getIntent().getStringExtra(EXTRA_ROOT_PATH);
		String path = TextUtils.isEmpty(root) ? targetFile.getName() : FileBrowserSupport.buildRelativePath(new File(root), targetFile);
		String info = getString(R.string.text_editor_meta_format, path,
			DateFormat.getDateTimeInstance().format(new Date(targetFile.lastModified())), Formatter.formatFileSize(this, targetFile.length()));
		new MaterialAlertDialogBuilder(this).setTitle(R.string.text_editor_file_info).setMessage(info)
			.setNeutralButton(SORA_LICENSE, (dialog, which) -> showLicense())
			.setPositiveButton(android.R.string.ok, null).show();
	}

	private void showLicense() {
		try (InputStream in = getResources().openRawResource(R.raw.sora_license)) {
			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			FileBrowserSupport.copyStream(in, bytes);
			new MaterialAlertDialogBuilder(this).setTitle(SORA_LICENSE).setMessage(bytes.toString(StandardCharsets.UTF_8.name()))
				.setPositiveButton(android.R.string.ok, null).show();
		} catch (IOException e) {
			showError(e);
		}
	}

	private void openExternalEditor() {
		if (!external.isEnabled()) return;
		if (document.isDirty()) {
			notifyUser(getString(R.string.text_editor_save_before_external), Snackbar.LENGTH_SHORT);
			return;
		}
		try {
			pendingReloadAfterExternalEdit = FileBrowserSupport.openFileInExternalApp(this, targetFile, true, getString(R.string.file_browser_external_edit_chooser));
		} catch (Exception e) {
			showError(e);
		}
	}

	@Override protected void onSaveInstanceState(Bundle outState) {
		super.onSaveInstanceState(outState);
		outState.putBoolean(STATE_EXTERNAL_EDIT, pendingReloadAfterExternalEdit);
	}

	@Override protected void onResume() {
		super.onResume();
		if (pendingReloadAfterExternalEdit && targetFile != null) {
			pendingReloadAfterExternalEdit = false;
			ModManifestCache.invalidatePath(targetFile);
			if (external.isEnabled() && !document.isDirty()) document.load(targetFile);
		}
	}

	@Override public boolean onKeyShortcut(int keyCode, KeyEvent event) {
		if (event.hasModifiers(KeyEvent.META_CTRL_ON) && document.text != null) {
			switch (keyCode) {
				case KeyEvent.KEYCODE_S: document.save(targetFile, false); return true;
				case KeyEvent.KEYCODE_F: search.open(); return true;
				case KeyEvent.KEYCODE_G: goToLine(); return true;
			}
		}
		return super.onKeyShortcut(keyCode, event);
	}

	private void handleBackNavigation() {
		if (search.isOpen()) {
			search.close();
			return;
		}
		if (document.state.getValue() == EditorDocument.State.SAVING) return;
		if (!document.isDirty()) {
			finish();
			return;
		}
		new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.text_editor_unsaved_title)
			.setMessage(R.string.text_editor_unsaved_message)
			.setNegativeButton(android.R.string.cancel, null)
			.setNeutralButton(R.string.text_editor_discard, (dialog, which) -> finish())
			.setPositiveButton(R.string.text_editor_save, (dialog, which) -> document.save(targetFile, true))
			.show();
	}

	@Override protected void onDestroy() {
		editor.removeCallbacks(updateAfterEdit);
		search.release();
		editor.release();
		super.onDestroy();
	}

	private String errorMessage(Exception error) {
		String detail = error.getMessage();
		return getString(R.string.error_operation_failed) + ": " + (TextUtils.isEmpty(detail) ? error.getClass().getSimpleName() : detail);
	}

	private void showError(Exception error) {
		notifyUser(errorMessage(error), Snackbar.LENGTH_LONG);
	}

	private void notifyUser(String message, int duration) {
		Snackbar snackbar = Snackbar.make(editor, message, duration);
		if (symbols.isShown()) snackbar.setAnchorView(symbols);
		snackbar.show();
	}
}
