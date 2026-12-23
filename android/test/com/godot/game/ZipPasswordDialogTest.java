package com.godot.game;

import android.app.Activity;
import android.app.Application;
import android.content.DialogInterface;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Looper;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.textfield.TextInputLayout;

import net.lingala.zip4j.io.outputstream.ZipOutputStream;
import net.lingala.zip4j.model.enums.EncryptionMethod;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, qualifiers = "en-rUS-w360dp-h640dp-mdpi", shadows = AndroidLinuxTestShadow.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class ZipPasswordDialogTest {
	private ActivityController<Activity> host;
	private ZipPasswordDialog passwords;
	private FutureTask<Void> importTask;
	private File save;

	@Before public void setup() throws Exception {
		host = Robolectric.buildActivity(Activity.class);
		Activity activity = host.get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		host.setup();
		passwords = new ZipPasswordDialog(activity);
		ExtraSettingsRepository repository = new ExtraSettingsRepository(activity);
		repository.ensureAppDirectories();
		save = new File(repository.getAccountRootDir(), "progress.save");
		Files.write(save.toPath(), "original".getBytes(StandardCharsets.UTF_8));
		File zip = File.createTempFile("protected-", ".zip", activity.getCacheDir());
		try (ZipOutputStream out = ZipImportTest.writer(zip)) {
			ZipImportTest.entry(out, "progress.save", "restored", EncryptionMethod.AES);
		}
		importTask = new FutureTask<>(() -> {
			repository.importSaveZip(Uri.fromFile(zip), passwords);
			return null;
		});
		new Thread(importTask).start();
	}

	@After public void close() {
		if (importTask != null) importTask.cancel(true);
		if (passwords != null) passwords.dismiss();
		shadowOf(Looper.getMainLooper()).idle();
		host.close();
	}

	@Test public void maskedFieldRejectsEmptyAndRetriesWrongPasswordWithoutLosingSpaces() throws Exception {
		AlertDialog dialog = awaitPrompt(null);
		TextInputLayout field = field(dialog.getWindow().getDecorView());
		EditText input = field.getEditText();
		assertTrue(input.getTransformationMethod() instanceof PasswordTransformationMethod);
		assertFalse(input.isSaveEnabled());
		dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
		assertTrue(dialog.isShowing());
		assertEquals(host.get().getString(R.string.zip_password_required), field.getError().toString());
		input.setText("wrong");
		dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
		AlertDialog retry = awaitPrompt(dialog);
		assertEquals("original", readSave());
		View decor = retry.getWindow().getDecorView();
		TextInputLayout retryField = field(decor);
		assertEquals(host.get().getString(R.string.zip_password_wrong), retryField.getError().toString());
		assertEquals(0, retryField.getEditText().length());
		decor.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(340, View.MeasureSpec.EXACTLY));
		decor.layout(0, 0, 360, 340);
		assertTrue(retryField.getEditText().getGlobalVisibleRect(new Rect()));
		assertTrue(retry.getButton(DialogInterface.BUTTON_POSITIVE).getGlobalVisibleRect(new Rect()));
		retryField.getEditText().setText("  测试.pass  ");
		retry.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
		shadowOf(Looper.getMainLooper()).idle();
		importTask.get(5, TimeUnit.SECONDS);
		assertEquals("restored", readSave());
		assertFalse(retry.isShowing());
	}

	@Test public void cancellingReleasesWorkerAndRetainsCurrentSave() throws Exception {
		awaitPrompt(null).cancel();
		assertCancelled();
	}

	@Test public void dismissingOnHostDestructionAlsoReleasesWorker() throws Exception {
		awaitPrompt(null);
		passwords.dismiss();
		assertCancelled();
	}

	private void assertCancelled() throws Exception {
		shadowOf(Looper.getMainLooper()).idle();
		ExecutionException failure = assertThrows(ExecutionException.class, () -> importTask.get(5, TimeUnit.SECONDS));
		assertTrue(failure.getCause() instanceof ZipImport.Cancelled);
		assertEquals("original", readSave());
	}

	private String readSave() throws Exception { return new String(Files.readAllBytes(save.toPath()), StandardCharsets.UTF_8); }

	private AlertDialog awaitPrompt(AlertDialog previous) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < deadline) {
			shadowOf(Looper.getMainLooper()).idle();
			if (importTask.isDone()) importTask.get();
			if (ShadowDialog.getLatestDialog() instanceof AlertDialog dialog && dialog != previous && dialog.isShowing()) return dialog;
			Thread.sleep(5);
		}
		throw new AssertionError("No password dialog");
	}

	private static TextInputLayout field(View view) {
		if (view instanceof TextInputLayout input) return input;
		if (view instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); i++) {
				TextInputLayout input = field(group.getChildAt(i));
				if (input != null) return input;
			}
		}
		return null;
	}
}
