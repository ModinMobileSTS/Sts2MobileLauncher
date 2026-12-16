package com.godot.game;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import io.github.rosemoe.sora.event.ContentChangeEvent;
import io.github.rosemoe.sora.event.EventManager;
import io.github.rosemoe.sora.event.PublishSearchResultEvent;
import io.github.rosemoe.sora.event.SelectionChangeEvent;
import io.github.rosemoe.sora.widget.CodeEditor;
import io.github.rosemoe.sora.widget.EditorSearcher;

final class EditorSearchPanel {
	private static final int MAX_PREFILL_LENGTH = 256;
	private static final int CONFIRM_REPLACE_COUNT = 100;

	private final Activity activity;
	private final CodeEditor editor;
	private final EditorSearcher searcher;
	private final EventManager events;
	private final View panel;
	private final EditText query;
	private final EditText replacement;
	private final MaterialButton matchCase;
	private final TextView count;
	private final View previous;
	private final View next;
	private final View replace;
	private final View replaceAll;
	private final Runnable startSearch = this::startSearch;
	private final Runnable publish = this::publishResults;
	private AlertDialog confirmation;
	private int revision;
	private int matches;
	private boolean selectNext;
	private boolean replacing;

	EditorSearchPanel(Activity activity, CodeEditor editor) {
		this.activity = activity;
		this.editor = editor;
		searcher = editor.getSearcher();
		panel = activity.findViewById(R.id.editor_search_panel);
		query = panel.findViewById(R.id.editor_search_query);
		replacement = panel.findViewById(R.id.editor_search_replacement);
		matchCase = panel.findViewById(R.id.editor_search_match_case);
		count = panel.findViewById(R.id.editor_search_count);
		previous = panel.findViewById(R.id.editor_search_previous);
		next = panel.findViewById(R.id.editor_search_next);
		replace = panel.findViewById(R.id.editor_search_replace);
		replaceAll = panel.findViewById(R.id.editor_search_replace_all);

		previous.setOnClickListener(v -> move(false));
		next.setOnClickListener(v -> move(true));
		replace.setOnClickListener(v -> replace(false));
		replaceAll.setOnClickListener(v -> replace(true));
		panel.findViewById(R.id.editor_search_close).setOnClickListener(v -> close());
		matchCase.setCheckable(true);
		matchCase.setBackgroundTintList(new ColorStateList(
			new int[][] {{android.R.attr.state_checked}, {}},
			new int[] {activity.getColor(R.color.sts2_crash_primary_container), Color.TRANSPARENT}));
		matchCase.addOnCheckedChangeListener((button, checked) -> queryChanged());
		query.addTextChangedListener(new TextWatcher() {
			@Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
			@Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
			@Override public void afterTextChanged(Editable s) { queryChanged(); }
		});
		query.setOnEditorActionListener((v, action, event) -> {
			if (event == null || event.getAction() == KeyEvent.ACTION_DOWN) {
				move(event == null || !event.isShiftPressed());
			}
			return true;
		});

		events = editor.createSubEventManager();
		events.setEnabled(false);
		events.subscribeAlways(ContentChangeEvent.class, event -> invalidateResults());
		events.subscribeAlways(SelectionChangeEvent.class, event -> {
			if (matches > 0) refresh();
		});
		events.subscribeAlways(PublishSearchResultEvent.class, event -> {
			// Sora clears its search thread only after dispatching this event.
			if (searcher.hasQuery()) panel.post(publish);
		});
	}

	void open() {
		if (!isOpen()) {
			var cursor = editor.getCursor();
			if (cursor.isSelected() && cursor.getLeftLine() == cursor.getRightLine()
					&& cursor.getRight() - cursor.getLeft() <= MAX_PREFILL_LENGTH) {
				query.setText(editor.getText().substring(cursor.getLeft(), cursor.getRight()));
			}
			panel.setVisibility(View.VISIBLE);
			events.setEnabled(true);
			queryChanged();
		}
		query.requestFocus();
		query.selectAll();
		query.post(() -> {
			if (isOpen() && query.hasFocus()) {
				activity.getSystemService(InputMethodManager.class).showSoftInput(query, InputMethodManager.SHOW_IMPLICIT);
			}
		});
	}

	boolean isOpen() {
		return panel.getVisibility() == View.VISIBLE;
	}

	void close() {
		if (!isOpen()) return;
		boolean hadFocus = panel.hasFocus();
		events.setEnabled(false);
		panel.setVisibility(View.GONE);
		stopSearch();
		if (hadFocus) {
			editor.hideSoftInput();
			editor.requestFocus();
		}
	}

	void release() {
		close();
		events.detach();
	}

	void refresh() {
		if (!isOpen()) return;
		// A transient layout pass must not leave the fields disabled after resizing the IME.
		boolean editable = editor.getEditable();
		if (!editable && replacement.hasFocus()) query.requestFocus();
		replacement.setEnabled(editable);
		boolean found = matches > 0 && searcher.hasQuery();
		int current = found ? searcher.getCurrentMatchedPositionIndex() + 1 : 0;
		count.setText(found ? activity.getString(R.string.log_file_viewer_search_count, current, matches)
			: activity.getString(R.string.log_file_viewer_search_count_empty));
		previous.setEnabled(found);
		next.setEnabled(found);
		replace.setEnabled(editable && !replacing && current > 0);
		replaceAll.setEnabled(editable && !replacing && found);
	}

	boolean handleSymbol(String key) {
		EditText field = query.hasFocus() ? query : replacement.hasFocus() ? replacement : null;
		if (!isOpen() || field == null) return false;
		field.clearComposingText();
		Editable text = field.getText();
		int start = Math.min(field.getSelectionStart(), field.getSelectionEnd());
		int end = Math.max(field.getSelectionStart(), field.getSelectionEnd());
		if ("LEFT".equals(key)) {
			field.setSelection(start == end ? TextUtils.getOffsetBefore(text, start) : start);
		} else if ("RIGHT".equals(key)) {
			field.setSelection(start == end ? TextUtils.getOffsetAfter(text, end) : end);
		} else {
			int tail = text.length() - end;
			text.replace(start, end, "TAB".equals(key) ? "\t" : key);
			field.setSelection(text.length() - tail);
		}
		return true;
	}

	private void invalidateResults() {
		panel.removeCallbacks(publish);
		revision++;
		matches = 0;
		replacing = false;
		if (confirmation != null) {
			confirmation.dismiss();
			confirmation = null;
		}
		refresh();
	}

	private void stopSearch() {
		panel.removeCallbacks(startSearch);
		invalidateResults();
		if (searcher.hasQuery()) {
			searcher.stopSearch();
			editor.invalidate();
		}
	}

	private void queryChanged() {
		if (!isOpen()) return;
		stopSearch();
		selectNext = query.length() > 0;
		// Starting each Sora search snapshots the document on the UI thread.
		if (selectNext) panel.postDelayed(startSearch, 100);
	}

	private void startSearch() {
		searcher.search(query.getText().toString(), new EditorSearcher.SearchOptions(
			EditorSearcher.SearchOptions.TYPE_NORMAL, !matchCase.isChecked()));
	}

	private void publishResults() {
		if (!searcher.hasQuery()) return;
		matches = searcher.getMatchedPositionCount();
		boolean jump = selectNext && matches > 0 && panel.hasFocus() && !searcher.isMatchedPositionSelected();
		selectNext = false;
		if (jump) {
			// Refine a partial match from its start, not from the next occurrence.
			var cursor = editor.getCursor();
			if (cursor.isSelected()) {
				editor.setSelection(cursor.getLeftLine(), cursor.getLeftColumn(), false, SelectionChangeEvent.CAUSE_SEARCH);
			}
			move(true);
		} else {
			refresh();
		}
	}

	private void move(boolean forward) {
		if (matches == 0 || !searcher.hasQuery()) return;
		// Sora's setSelectionRegion requests focus. Keep the active IME connection intact.
		boolean keepFocus = panel.hasFocus() && editor.isFocusable();
		boolean touchFocusable = editor.isFocusableInTouchMode();
		if (keepFocus) editor.setFocusable(false);
		try {
			if (forward) searcher.gotoNext();
			else searcher.gotoPrevious();
		} finally {
			if (keepFocus) {
				editor.setFocusable(true);
				if (touchFocusable) editor.setFocusableInTouchMode(true);
			}
		}
	}

	private void replace(boolean all) {
		if (replacing || !editor.isEditable() || matches == 0 || !searcher.hasQuery()) return;
		boolean selected = searcher.isMatchedPositionSelected();
		if (!all && !selected) return;
		long size = editor.getText().length() + (replacement.length() - (long) query.length()) * (all ? matches : 1);
		if (size > FileBrowserSupport.MAX_EDITABLE_TEXT_BYTES) {
			Toast.makeText(activity, R.string.editor_search_too_large, Toast.LENGTH_SHORT).show();
			return;
		}
		String value = replacement.getText().toString();
		if (!all || (matches == 1 && selected)) {
			selectNext = true;
			searcher.replaceCurrentMatch(value);
		} else if (matches >= CONFIRM_REPLACE_COUNT) {
			int version = revision;
			confirmation = new MaterialAlertDialogBuilder(activity)
				.setMessage(activity.getString(R.string.editor_search_confirm_all, matches))
				.setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton(R.string.editor_search_replace_all, (dialog, which) -> {
					if (version == revision && editor.isEditable()) replaceAll(value, (int) size);
				}).show();
		} else {
			replaceAll(value, (int) size);
		}
	}

	private void replaceAll(String value, int size) {
		int version = revision;
		String pattern = query.getText().toString();
		boolean ignoreCase = !matchCase.isChecked();
		StringBuilder source = editor.getText().toStringBuilder();
		replacing = true;
		refresh();
		// Sora's replaceAll shifts the suffix per hit and posts an unconditional write.
		// Use its literal matcher, then apply one undoable edit only to this revision.
		new Thread(() -> {
			StringBuilder result = new StringBuilder(size);
			int from = 0;
			int hit;
			while ((hit = io.github.rosemoe.sora.text.TextUtils.indexOf(source, pattern, ignoreCase, from)) != -1) {
				result.append(source, from, hit).append(value);
				from = hit + pattern.length();
			}
			result.append(source, from, source.length());
			editor.postInLifecycle(() -> {
				if (version != revision) return;
				replacing = false;
				if (!editor.isEditable() || !TextUtils.equals(value, replacement.getText())) {
					refresh();
					return;
				}
				int line = editor.getCursor().getLeftLine();
				int column = editor.getCursor().getLeftColumn();
				var text = editor.getText();
				text.replace(0, text.length(), result);
				line = Math.min(line, editor.getLineCount() - 1);
				editor.setSelection(line, Math.min(column, text.getColumnCount(line)));
				editor.notifyIMEExternalCursorChange();
			});
		}, "EditorReplaceAll").start();
	}
}
