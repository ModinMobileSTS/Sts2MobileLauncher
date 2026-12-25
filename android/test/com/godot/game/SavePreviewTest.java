package com.godot.game;

import android.app.Activity;
import android.app.Application;
import android.graphics.Rect;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.widget.NestedScrollView;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35, qualifiers = "en-rUS-w360dp-h640dp-mdpi", shadows = AndroidLinuxTestShadow.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class SavePreviewTest {
	private static final String SLOT = "profile2/saves/";
	private static final String MOD = "modded/" + SLOT;
	private static final long MODIFIED = 1780000000000L;
	@Rule public TemporaryFolder temp = new TemporaryFolder();

	@Test public void limitsHistoryToNewestNumericStartPerNamespaceAndSlot() {
		String recent = "Profile2/Saves/History/1000000000.RUN";
		String mod = MOD + "history/999999999.run";
		String third = "profile3/saves/history/1700000000.run";
		String progress = SLOT + "progress.save";
		assertEquals(Set.of(recent, mod, third, progress), SavePreview.select(Arrays.asList(
			SLOT + "history/999999998.run", recent, mod, SLOT + "history/999999999.run", third,
			SLOT + "history/2026-12-25.run", SLOT + "history/other/1700000001.run", SLOT + "current_run.save.backup",
			"profile4/saves/current_run.save", progress.toUpperCase(java.util.Locale.ROOT), progress,
			"../" + progress, "/" + progress, SLOT + "history/999999999999999999999.run")));
	}

	@Test public void syntaxDamageIsDifferentFromUnavailableAndUnknown() throws Exception {
		SavePreview source = new SavePreview();
		source.add(SLOT + "current_run.save", 0, null);
		add(source, MOD + "progress.save", "{\"schema_version\":900,\"future\":{\"any\":[1,true,null]}}");
		add(source, MOD + "current_run_mp.save", "{\"players\":null,\"current_act_index\":\"future\"}");
		add(source, "settings.save", "{\"mod_settings\":null}");
		add(source, SLOT + "unknown.save", "{");
		assertFalse(source.hasDamage());
		for (String malformed : new String[] {"", "{", "{\"total_playtime\":12,\"unused\":[{\"nested\":", "{}{}", "{\"bad\":unquoted}"}) {
			SavePreview broken = new SavePreview();
			add(broken, SLOT + "progress.save", malformed);
			assertTrue(malformed, broken.hasDamage());
		}
		source.add("modded/profile.save", 0, new ByteArrayInputStream(new byte[] {'{','"',(byte) 0xc0,'"',':','0','}'}));
		assertTrue(source.hasDamage());
	}

	@Test public void capsUnknownLengthStreamsAndDoesNotConvertTransportFailureToDamage() throws Exception {
		class Padded extends InputStream {
			long count;
			boolean closed;
			@Override public int read() {
				if (count >= SavePreview.MAX_BYTES + 100000) return -1;
				return count++ == 0 ? '{' : count == 2 ? '}' : ' ';
			}
			@Override public int read(byte[] bytes, int offset, int length) {
				if (count >= SavePreview.MAX_BYTES + 100000) return -1;
				Arrays.fill(bytes, offset, offset + length, (byte) ' ');
				if (count == 0 && length > 0) bytes[offset] = '{';
				if (count <= 1 && count + length >= 2) bytes[offset + 1 - (int) count] = '}';
				count += length;
				return length;
			}
			@Override public void close() { closed = true; }
		}
		Padded stream = new Padded();
		SavePreview preview = new SavePreview();
		preview.add(MOD + "progress.save", 0, stream);
		assertEquals(SavePreview.MAX_BYTES + 1, stream.count);
		assertFalse(stream.closed);
		add(preview, SLOT + "current_run.save", "{\"unused\":" + "[".repeat(20000));
		assertFalse(preview.hasDamage());
		EOFException disconnect = new EOFException("network interrupted");
		InputStream disconnected = new InputStream() {
			@Override public int read() throws EOFException { throw disconnect; }
		};
		assertSame(disconnect, assertThrows(EOFException.class, () -> preview.add("settings.save", 0, disconnected)));
		assertFalse(preview.hasDamage());
	}

	@Test public void localReadsOnlySelectedAccountAndLatestHistoryWithoutFollowingLinks() throws Exception {
		File root = temp.newFolder("isolated", "account");
		File other = temp.newFolder("other");
		File saves = new File(root, SLOT);
		File history = new File(saves, "history");
		Files.createDirectories(history.toPath());
		write(new File(other, "profile.save"), "{");
		Files.createSymbolicLink(new File(root, "modded").toPath(), other.toPath());
		Files.createSymbolicLink(new File(saves, "current_run.save").toPath(), new File(other, "profile.save").toPath());
		write(new File(history, "1700000001.run"), "{\"build_id\":\"v0.115.0\"}");
		write(new File(history, "1700000000.run"), "{");
		write(new File(saves, "progress.save"), "{\"total_playtime\":420}");
		assertFalse(SavePreview.local(root).hasDamage());
		write(new File(history, "1700000002.run"), "{");
		assertTrue(SavePreview.local(root).hasDamage());
	}

	private static void write(File file, String value) throws Exception {
		Files.write(file.toPath(), value.getBytes(StandardCharsets.UTF_8));
	}

	@Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void dialogComparesActualSlotsAndReachesLastSourceAtDoubleFontScale() throws Exception {
		File root = temp.newFolder("account");
		Files.createDirectories(new File(root, SLOT).toPath());
		write(new File(root, "profile.save"), "{\"last_profile_id\":2}");
		write(new File(root, SLOT + "progress.save"), """
			{"schema_version":10,"total_playtime":7620,"floors_climbed":147,"total_unlocks":14,
			 "character_stats":[{"id":"CHARACTER.IRONCLAD","total_wins":3,"total_losses":6},
			                    {"id":"CHARACTER.SILENT","total_wins":2,"total_losses":1}]}
			""");
		SavePreview phone = SavePreview.local(root);
		add(phone, SLOT + "current_run.save", """
			{"current_act_index":1,"ascension":5,"players":[{"character_id":"CHARACTER.IRONCLAD","deck":[]}],
			 "map_point_history":[[{"rooms":[]},{"rooms":[]}],[{"rooms":[]}]],"visited_map_coords":[{}],
			 "modifiers":[{"id":"MODIFIER.NOT_A_MOD"}]}
			""");
		add(phone, SLOT + "history/1777777777.run", "{\"build_id\":\"v0.110.1\",\"schema_version\":7}");
		add(phone, MOD + "current_run.save", "{\"players\":[");
		SavePreview cloud = new SavePreview();
		add(cloud, SLOT + "progress.save", """
			{"character_stats":[{"id":"CHARACTER.DEFECT","standard_stats":{"total_wins":8,"total_losses":1},
			 "blitz_stats_multiplayer":{"total_wins":1,"total_losses":2},"dread_stats":{"total_wins":2}}]}
			""");
		add(cloud, MOD + "current_run_mp.save", """
			{"players":[{"character_id":"CHARACTER.SILENT"},{"character_id":"CHARACTER.CUSTOM"}],
			 "current_act_index":0,"map_point_history":[[{}]],"schema_version":12345}
			""");
		add(cloud, "settings.save", """
			{"mod_settings":{"mods_enabled":false,"mod_list":[{"id":"Example","is_enabled":true},
			 {"id":"NotSelected","is_enabled":false},{"id":"DefaultEnabled"}]}}
			""");
		RuntimeEnvironment.setFontScale(2f);
		try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class)) {
			Activity activity = controller.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			controller.setup();
			View body = SavePreview.comparison(activity, new String[]{"Phone", "Steam", "WebDAV"}, phone, null, cloud);
			AlertDialog dialog = ExtraSettingsUi.scrollableDialog(activity, body).setPositiveButton(android.R.string.ok, null).show();
			try {
				shadowOf(Looper.getMainLooper()).idle();
				View decor = dialog.getWindow().getDecorView();
				decor.measure(View.MeasureSpec.makeMeasureSpec(340, View.MeasureSpec.EXACTLY),
					View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY));
				decor.layout(0, 0, 340, 500);
				List<TextView> lines = new ArrayList<>();
				collect(body, lines);
				StringBuilder text = new StringBuilder();
				for (TextView line : lines) text.append(line.getText()).append('\n');
				String shown = text.toString();
				String date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT,
					activity.getResources().getConfiguration().getLocales().get(0)).format(new Date(MODIFIED));
				inOrder(shown, "Standard · Slot 2", "Phone · Last selected", "2 h 7 min", "Wins: 5", "Losses: 7",
					"Floors climbed: 147", "Unlocks: 14", "Solo run", "Ironclad", "Act 2", "Floor 3", "Ascension 5", date,
					"v0.110.1", "Steam", "Source unavailable", "WebDAV", "Wins: 11", "Losses: 3",
					"Modded · Slot 2", "Phone", MOD + "current_run.save", "Possible damage", "WebDAV", "Multiplayer run",
					"Silent", "CHARACTER.CUSTOM", "Act 1", "Floor 1", "Account mod settings", "Phone", "Not recorded",
					"WebDAV", "Mod loading off", "Selected mods: 2 of 3", "Example, DefaultEnabled");
				assertFalse(shown.contains("NotSelected"));
				assertFalse(shown.contains("NOT_A_MOD"));
				assertFalse(shown.contains("12345"));
				TextView last = lines.get(lines.size() - 1);
				assertTrue(last.getText().toString().contains(date));
				last.requestRectangleOnScreen(new Rect(0, 0, last.getWidth(), last.getHeight()), true);
				Rect visible = new Rect();
				assertTrue(last.getGlobalVisibleRect(visible));
				assertEquals(last.getHeight(), visible.height());
			} finally {
				dialog.dismiss();
			}
		} finally {
			RuntimeEnvironment.setFontScale(1f);
		}
	}

	private static void add(SavePreview source, String path, String json) throws Exception {
		source.add(path, MODIFIED, new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
	}

	private static void collect(View view, List<TextView> lines) {
		assertFalse(view instanceof ScrollView || view instanceof NestedScrollView);
		if (view instanceof TextView text) lines.add(text);
		if (view instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), lines);
		}
	}

	private static void inOrder(String text, String... expected) {
		int offset = 0;
		for (String part : expected) {
			int position = text.indexOf(part, offset);
			assertTrue("Missing or misplaced " + part + " in " + text, position >= 0);
			offset = position + part.length();
		}
	}
}
