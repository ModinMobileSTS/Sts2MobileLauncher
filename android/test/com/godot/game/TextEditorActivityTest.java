package com.godot.game;

import android.app.Application;
import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.appbar.MaterialToolbar;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import io.github.rosemoe.sora.text.Content;
import io.github.rosemoe.sora.widget.CodeEditor;
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, application = Application.class, sdk = 35, shadows = AndroidLinuxTestShadow.class,
	qualifiers = "en-rUS-w360dp-h680dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class TextEditorActivityTest {
	@Rule public final TemporaryFolder files = new TemporaryFolder();
	private ActivityController<TextEditorActivity> host;
	private TextEditorActivity activity;
	private MaterialToolbar toolbar;
	private CodeEditor editor;
	private File file;

	private void open(String name, String text) throws Exception {
		file = files.newFile(name);
		FileBrowserSupport.writeTextFile(file, text);
		Intent intent = new Intent().putExtra(TextEditorActivity.EXTRA_FILE_PATH, file.getAbsolutePath());
		host = Robolectric.buildActivity(TextEditorActivity.class, intent);
		host.get().setTheme(R.style.Theme_Sts2Tools);
		host.setup();
		bind();
	}

	private void bind() throws Exception {
		activity = host.get();
		toolbar = activity.findViewById(R.id.toolbar);
		editor = activity.findViewById(R.id.input_editor_content);
		await(editor::isEditable);
	}

	@After public void close() {
		if (host != null) host.close();
	}

	@Test public void symbolUndoAndRedoRetainTheSavedBoundaryAcrossRecreation() throws Exception {
		String body = "{\r\n  \"name\": \"测试\"\n}\r";
		open("progress.save", "\ufeff" + body);
		await(() -> editor.getSpansForLine(1).stream().anyMatch(s -> s.getForegroundColorId() == EditorColorScheme.ATTRIBUTE_NAME));
		assertEquals(body, editor.getText().toString());
		editor.setSelection(1, 13);
		symbol("LEFT");
		assertEquals(12, editor.getCursor().getLeftColumn());
		symbol("RIGHT");
		symbol("!");
		String changed = body.replace("测试", "测试!");
		await(() -> enabled(R.id.action_editor_undo));
		assertEquals(changed, editor.getText().toString());
		host.recreate();
		bind();
		action(R.id.action_editor_undo);
		await(() -> enabled(R.id.action_editor_redo));
		assertEquals(body, editor.getText().toString());
		assertFalse(enabled(R.id.action_save_text));
		action(R.id.action_editor_redo);
		await(() -> enabled(R.id.action_save_text));
		action(R.id.action_save_text);
		// Before the main thread can receive the save acknowledgement, undo back to the old disk state.
		editor.undo();
		await(() -> enabled(R.id.action_save_text));
		assertEquals("\ufeff" + changed, FileBrowserSupport.readTextFile(file));
		assertEquals(body, editor.getText().toString());
		activity.getOnBackPressedDispatcher().onBackPressed();
		AlertDialog prompt = (AlertDialog) ShadowDialog.getLatestDialog();
		prompt.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
		await(activity::isFinishing);
		assertEquals("\ufeff" + body, FileBrowserSupport.readTextFile(file));
	}

	@Test public void literalSearchKeepsFocusAndBulkEditIsOneUndoStep() throws Exception {
		String original = "a.b A.B axb\na.b";
		open("notes.txt", original);
		action(R.id.action_editor_search);
		EditText query = activity.findViewById(R.id.editor_search_query);
		EditText replacement = activity.findViewById(R.id.editor_search_replacement);
		query.setText("a");
		query.setSelection(1);
		symbol(".");
		query.append("b");
		await(() -> editor.getSearcher().hasQuery() && editor.getSearcher().getMatchedPositionCount() == 3 && editor.getCursor().isSelected());
		assertTrue(query.hasFocus());
		assertEquals(original, editor.getText().toString());
		activity.findViewById(R.id.editor_search_previous).performClick();
		assertEquals(1, editor.getCursor().getLeftLine());
		activity.findViewById(R.id.editor_search_next).performClick();
		assertEquals(0, editor.getCursor().getLeft());
		activity.findViewById(R.id.editor_search_match_case).performClick();
		View all = activity.findViewById(R.id.editor_search_replace_all);
		assertFalse(all.isEnabled());
		await(all::isEnabled);
		replacement.requestFocus();
		symbol("$");
		all.performClick();
		await(() -> enabled(R.id.action_editor_undo));
		assertEquals("$ A.B axb\n$", editor.getText().toString());
		action(R.id.action_editor_undo);
		assertEquals(original, editor.getText().toString());
		await(() -> activity.findViewById(R.id.editor_search_replace).isEnabled());
		activity.findViewById(R.id.editor_search_replace).performClick();
		assertEquals("$ A.B axb\na.b", editor.getText().toString());
		activity.getOnBackPressedDispatcher().onBackPressed();
		assertFalse(activity.isFinishing());
		assertFalse(editor.getSearcher().hasQuery());
		activity.getOnBackPressedDispatcher().onBackPressed();
		AlertDialog prompt = (AlertDialog) ShadowDialog.getLatestDialog();
		prompt.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
		await(activity::isFinishing);
		assertEquals(original, FileBrowserSupport.readTextFile(file));
	}

	@Test @Config(qualifiers = "en-rUS-w320dp-h480dp-mdpi")
	public void compactToolbarLeavesSaveReachableAndStaleReplaceCannotOverwriteTyping() throws Exception {
		open("data.txt", "red red");
		action(R.id.action_editor_search);
		EditText query = activity.findViewById(R.id.editor_search_query);
		query.setText("red");
		View all = activity.findViewById(R.id.editor_search_replace_all);
		await(all::isEnabled);
		((EditText) activity.findViewById(R.id.editor_search_replacement)).setText("blue");
		all.performClick();
		editor.setSelection(0, 7);
		editor.requestFocus();
		symbol("!");
		await(() -> enabled(R.id.action_save_text) && editor.getSearcher().getMatchedPositionCount() == 2);
		assertEquals("red red!", editor.getText().toString());
		TextView save = toolbar.findViewById(R.id.action_save_text);
		assertTrue(save.isShown());
		int[] bounds = new int[2];
		save.getLocationInWindow(bounds);
		assertTrue(bounds[0] >= 0 && save.getWidth() >= 48 && bounds[0] + save.getWidth() <= toolbar.getWidth());
		assertTrue(save.getText().length() == 0 && save.getCompoundDrawables()[0] != null);
	}

	@Test public void cannotOpenMalformedBinaryOrOversizeFilesAndEncoderFailurePreservesOriginal() throws Exception {
		EditorDocument document = new EditorDocument();
		File target = files.newFile("settings.save");
		Files.write(target.toPath(), new byte[] {(byte) 0xc3, 0x28});
		assertRejected(document, target, R.string.text_editor_invalid_utf8);
		FileBrowserSupport.writeTextFile(target, "a".repeat(3000) + '\0');
		assertRejected(document, target, R.string.text_editor_binary_unsupported);
		try (var out = new java.io.RandomAccessFile(target, "rw")) {
			out.setLength(FileBrowserSupport.MAX_EDITABLE_TEXT_BYTES + 1);
		}
		assertRejected(document, target, R.string.text_editor_too_large);
		FileBrowserSupport.writeTextFile(target, "keep");
		assertThrows(IOException.class, () -> FileBrowserSupport.saveEditedText(target, new Content("partial\ud800"), false));
		assertEquals("keep", FileBrowserSupport.readTextFile(target));
	}

	private static void assertRejected(EditorDocument doc, File target, int reason) throws Exception {
		doc.load(target);
		await(() -> doc.state.getValue() != EditorDocument.State.LOADING);
		assertNull(doc.text);
		assertEquals(reason, doc.error);
	}

	private void symbol(String key) {
		activity.findViewById(R.id.editor_symbols).findViewWithTag(key).performClick();
	}

	private boolean enabled(int id) { return toolbar.getMenu().findItem(id).isEnabled(); }

	private void action(int id) {
		assertTrue(activity.getResources().getResourceEntryName(id), toolbar.getMenu().performIdentifierAction(id, 0));
	}

	private static void await(BooleanSupplier ready) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		do {
			shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
			if (ready.getAsBoolean()) return;
			Thread.sleep(5);
		} while (System.nanoTime() < deadline);
		fail("Timed out waiting for editor state");
	}
}
