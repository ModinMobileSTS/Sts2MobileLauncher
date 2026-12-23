package com.godot.game;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

import io.github.rosemoe.sora.event.ContentChangeEvent;
import io.github.rosemoe.sora.text.Content;
import io.github.rosemoe.sora.text.ContentIO;
import io.github.rosemoe.sora.text.ContentLine;

/** Retain the actual buffer, cursor and undo history across configuration changes, not in a Bundle. */
public final class EditorDocument extends ViewModel {
	enum State { LOADING, READY, SAVING, SAVED, ERROR }

	final MutableLiveData<State> state = new MutableLiveData<>();
	private final Handler main = new Handler(Looper.getMainLooper());
	private Content saved;
	private int firstChangedLine;
	private int unchangedTail;
	private boolean bom;
	Content text;
	EditorSyntax syntax;
	boolean wrap;
	boolean readOnly;
	boolean exitAfterSave;
	boolean hasSaved;
	int error;
	IOException failure;

	void load(File file) {
		text = null;
		if (saved != null) {
			saved.release();
			saved = null;
		}
		state.setValue(State.LOADING);
		new Thread(() -> {
			if (file == null || !file.isFile()) {
				fail(R.string.file_browser_missing_file, null);
				return;
			}
			if (file.length() > FileBrowserSupport.MAX_EDITABLE_TEXT_BYTES) {
				fail(R.string.text_editor_too_large, null);
				return;
			}
			try (PushbackReader reader = new PushbackReader(new InputStreamReader(
					new FileInputStream(file), StandardCharsets.UTF_8.newDecoder()))) {
				int first = reader.read();
				if (first != -1 && first != '\ufeff') reader.unread(first);
				// ContentIO builds the line index on this worker, preserving mixed line endings.
				Content loaded = ContentIO.createFrom(reader);
				// Wrapping a minified save reflows the entire line on each keystroke.
				boolean longLines = false;
				for (int i = 0; i < loaded.getLineCount(); i++) {
					ContentLine line = loaded.getLine(i);
					if (line.length() > 8192) longLines = true;
					for (int j = 0; j < line.length(); j++) {
						if (line.charAt(j) == 0) {
							fail(R.string.text_editor_binary_unsupported, null);
							return;
						}
					}
				}
				Content baseline = loaded.copyTextShallow();
				boolean defaultWrap = !longLines;
				main.post(() -> {
					if (syntax == null) {
						syntax = EditorSyntax.detect(file.getName());
						wrap = defaultWrap;
					}
					bom = first == '\ufeff';
					text = loaded;
					saved = baseline;
					markClean();
					state.setValue(State.READY);
				});
			} catch (CharacterCodingException e) {
				fail(R.string.text_editor_invalid_utf8, null);
			} catch (IOException e) {
				fail(R.string.error_operation_failed, e);
			}
		}, "EditorLoad").start();
	}

	private void fail(int message, IOException cause) {
		main.post(() -> {
			error = message;
			failure = cause;
			state.setValue(State.ERROR);
		});
	}

	void save(File file, boolean exit) {
		if (state.getValue() == State.SAVING || !isDirty()) return;
		exitAfterSave = exit;
		// Sora's copy-on-write lines let the user keep typing while this revision is written.
		Content snapshot = text.copyTextShallow();
		long version = text.getDocumentVersion();
		state.setValue(State.SAVING);
		new Thread(() -> {
			try {
				FileBrowserSupport.saveEditedText(file, snapshot, bom);
				main.post(() -> {
					saved.release();
					saved = snapshot;
					if (version == text.getDocumentVersion()) {
						markClean();
					} else {
						// Undo may have reached the previous baseline while the write was pending.
						firstChangedLine = unchangedTail = 0;
					}
					hasSaved = true;
					state.setValue(State.SAVED);
				});
			} catch (IOException e) {
				snapshot.release();
				fail(R.string.error_operation_failed, e);
			}
		}, "EditorSave").start();
	}

	void onEdit(ContentChangeEvent change) {
		int first = change.getChangeStart().line;
		int last = change.getAction() == ContentChangeEvent.ACTION_INSERT ? change.getChangeEnd().line : first;
		firstChangedLine = Math.min(firstChangedLine, first);
		unchangedTail = Math.min(unchangedTail, text.getLineCount() - last - 1);
	}

	private void markClean() {
		firstChangedLine = unchangedTail = Integer.MAX_VALUE;
	}

	boolean isDirty() {
		if (text == null || firstChangedLine == Integer.MAX_VALUE) return false;
		if (text.length() != saved.length() || text.getLineCount() != saved.getLineCount()) return true;
		// Content.equals ignores line separators. Compare only the potentially changed lines,
		// including CR/LF, without materializing a multi-megabyte String on each edit.
		for (int i = firstChangedLine; i < text.getLineCount() - unchangedTail; i++) {
			ContentLine a = text.getLine(i);
			ContentLine b = saved.getLine(i);
			if (a.getLineSeparator() != b.getLineSeparator() || !TextUtils.equals(a, b)) return true;
		}
		markClean();
		return false;
	}
}
