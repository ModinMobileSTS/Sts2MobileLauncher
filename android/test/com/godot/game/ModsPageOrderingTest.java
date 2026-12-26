package com.godot.game;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowChoreographer;
import org.robolectric.shadows.ShadowDialog;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, shadows = AndroidLinuxTestShadow.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class ModsPageOrderingTest {
	private Context context;
	private ExtraSettingsRepository repository;
	private ExtraSettingsActions actions;
	private ModsPage page;
	private EditText search;
	private JSONObject settings;
	private final Map<String, ExtraSettingsRepository.ModEntry> entries = new HashMap<>();

	@Before public void setup() throws Exception {
		context = new ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Sts2ExtraSettings);
		repository = new ExtraSettingsRepository(context);
		settings = new JSONObject();
		actions = (ExtraSettingsActions) Proxy.newProxyInstance(
			ExtraSettingsActions.class.getClassLoader(), new Class<?>[]{ExtraSettingsActions.class},
			(proxy, method, args) -> {
				if (method.getName().equals("showMessage")) return null;
				if (method.getName().equals("showError")) throw new AssertionError("Page operation failed", (Exception) args[0]);
				throw new AssertionError("Unexpected action: " + method.getName());
			});
		page = new ModsPage(context, repository, actions);
		setField(page, "adapter", construct("ModsListAdapter", new Class<?>[]{ModsPage.class}, page));
		search = new EditText(context);
		setField(page, "searchInput", search);
	}

	@Test @Config(qualifiers = "en-rUS-w360dp-h960dp-mdpi")
	@GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void firstScanRevealsCardsOnceAndRescanKeepsTheScrolledListReadOnly() throws Exception {
		File mods = repository.getModsRootDir();
		Files.createDirectories(mods.toPath());
		for (int i = 0; i < 30; i++) {
			String id = "Card" + i;
			Files.write(new File(mods, id + ".json").toPath(), ("{\"id\":\"" + id + "\",\"name\":\"" + id + "\"}").getBytes(StandardCharsets.UTF_8));
		}
		try (ActivityController<Activity> host = Robolectric.buildActivity(Activity.class)) {
			Activity activity = host.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			host.setup();
			ShadowChoreographer.setPaused(true);
			ShadowChoreographer.setFrameDelay(Duration.ofMillis(16));
			page = new ModsPage(activity, repository, actions);
			View root = page.build();
			activity.setContentView(root);
			layoutPage(root, 360);
			RecyclerView list = field(page, "recyclerView");
			GridLayoutManager grid = (GridLayoutManager) list.getLayoutManager();
			assertTrue(ModsPageOrderingTest.<View>field(page, "searchInput").isShown());
			assertEquals(0, list.getAdapter().getItemCount());
			assertEquals(0, list.getChildCount());

			finishScan();
			advanceFrames(4);
			View first = grid.findViewByPosition(1);
			assertNotNull(first);
			assertTrue(list.getAlpha() > 0f && list.getAlpha() < 1f);
			assertTrue(list.getTranslationY() > 0f);
			int fading = cardPixel(root, first);
			advanceFrames(10);
			assertEquals(1f, list.getAlpha(), 0f);
			assertEquals(0f, list.getTranslationY(), 0f);
			assertNotEquals(ExtraSettingsUi.COLOR_BACKGROUND, fading);
			assertNotEquals(cardPixel(root, first), fading);

			grid.scrollToPositionWithOffset(12, -15);
			advanceFrames(2);
			View card = grid.findViewByPosition(12);
			int top = card.getTop();
			String id = ((TextView) card.findViewWithTag("title")).getText().toString();
			repository.setModNote(id, "New title");
			call(page, "refreshList", new Class<?>[0]);
			assertSame(card, grid.findViewByPosition(12));
			CompoundButton toggle = card.findViewWithTag("switch");
			toggle.performClick();
			assertTrue(toggle.isChecked());
			assertFalse(repository.isModDisabled(repository.loadSettingsJson(), id));
			finishScan();
			advanceFrames(2);
			card = grid.findViewByPosition(12);
			assertEquals(top, card.getTop());
			assertEquals("New title", ((TextView) card.findViewWithTag("title")).getText().toString());
			assertEquals(1f, list.getAlpha(), 0f);
			card.findViewWithTag("switch").performClick();
			assertTrue(repository.isModDisabled(repository.loadSettingsJson(), id));
			call(page, "setFilter", new Class<?>[]{String.class}, "disabled");
			advanceFrames(2);
			assertEquals(List.of(id), displayedIds());
			assertEquals(1f, list.getAlpha(), 0f);
			ModsPageOrderingTest.<EditText>field(page, "searchInput").setText("no such card");
			advanceFrames(12);
			findAction(root, R.string.mod_no_filter_results, View.FIND_VIEWS_WITH_TEXT);
			assertEquals(1f, list.getAlpha(), 0f);
		}
	}

	private static void advanceFrames(int count) {
		for (int i = 0; i < count; i++) {
			org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(16));
		}
	}

	private static int cardPixel(View root, View card) {
		// Draw through the parent so the sample includes the list's composited opacity.
		int[] origin = new int[2], position = new int[2];
		root.getLocationInWindow(origin);
		card.getLocationInWindow(position);
		Bitmap pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
		Canvas canvas = new Canvas(pixel);
		canvas.translate(origin[0] - position[0] - 8, origin[1] - position[1] - card.getHeight() / 2);
		root.draw(canvas);
		return pixel.getPixel(0, 0);
	}

	@Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void disabledAnimationsShowTheFirstMatchingCardImmediately() throws Exception {
		repository.ensureAppDirectories();
		for (String id : List.of("Match", "Other")) {
			Files.write(new File(repository.getModsRootDir(), id + ".json").toPath(), ("{\"id\":\"" + id + "\"}").getBytes(StandardCharsets.UTF_8));
		}
		Method scale = ValueAnimator.class.getDeclaredMethod("setDurationScale", float.class);
		float original = ValueAnimator.getDurationScale();
		try {
			scale.invoke(null, 0f);
			View root = page.build();
			ModsPageOrderingTest.<EditText>field(page, "searchInput").setText("Match");
			finishScan();
			layoutPage(root, 360);
			root.getViewTreeObserver().dispatchOnPreDraw();
			RecyclerView list = field(page, "recyclerView");
			assertEquals(List.of("Match"), displayedIds());
			assertEquals(1f, list.getAlpha(), 0f);
			assertEquals(0f, list.getTranslationY(), 0f);
		} finally {
			scale.invoke(null, original);
		}
	}

	@Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void emptyAndFailedScansShowTheirMessagesWithoutAnEntrance() throws Exception {
		repository.ensureAppDirectories();
		View root = page.build();
		RecyclerView list = field(page, "recyclerView");
		finishScan();
		layoutPage(root, 360);
		findAction(root, R.string.status_no_mods, View.FIND_VIEWS_WITH_TEXT);
		assertEquals(1f, list.getAlpha(), 0f);
		Files.write(repository.getSettingsFile().toPath(), "not json".getBytes(StandardCharsets.UTF_8));
		ModsPageOrderingTest.<View>field(page, "rescanChip").performClick();
		finishScan();
		layoutPage(root, 360);
		findAction(root, R.string.error_operation_failed, View.FIND_VIEWS_WITH_TEXT);
		assertEquals(1f, list.getAlpha(), 0f);
	}

	@Test @Config(qualifiers = "en-rUS-w680dp-h960dp-mdpi")
	@GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void responsiveCardsKeepDragTargetsExpansionAndWorkshopDestination() throws Exception {
		String itemId = "18446744073709551610";
		File source = Files.createTempDirectory(context.getCacheDir().toPath(), "mod-ui-").toFile();
		Files.write(new File(source, "A.json").toPath(), "{\"id\":\"A\",\"name\":\"Alpha\"}".getBytes(StandardCharsets.UTF_8));
		Files.write(new File(source, "A.pck").toPath(), new byte[]{1});
		repository.finalizeWorkshopModImport(repository.commitPreparedWorkshopModImport(
			repository.prepareDownloadedModDirectory(source, "Alpha"), "Workshop", itemId, false));
		File legacy = new File(repository.getModsRootDir(), "B.json");
		Files.write(legacy.toPath(), "{\"id\":\"B\"}".getBytes(StandardCharsets.UTF_8));
		// The manually copied manifest is newer on disk but has no installation history.
		Files.setLastModifiedTime(legacy.toPath(), java.nio.file.attribute.FileTime.fromMillis(4_102_444_800_000L));
		long installed = repository.loadModHistoryForDisplay(repository.listInstalledModManifests()).values().iterator().next().installedAtMs;

		try (ActivityController<Activity> host = Robolectric.buildActivity(Activity.class)) {
			Activity activity = host.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			host.setup();
			page = new ModsPage(activity, repository, actions);
			View root = page.build();
			activity.setContentView(root);
			finishScan();
			assertEquals(List.of("A", "B"), displayedIds());
			RecyclerView recycler = field(page, "recyclerView");
			GridLayoutManager grid = (GridLayoutManager) recycler.getLayoutManager();
			layoutPage(root, 680);
			assertEquals(2, grid.getSpanCount());
			View header = grid.findViewByPosition(0);
			assertEquals(recycler.getWidth() - recycler.getPaddingLeft() - recycler.getPaddingRight(), header.getWidth());
			assertEquals(grid.findViewByPosition(1).getTop(), grid.findViewByPosition(2).getTop());
			layoutPage(root, 320);
			assertEquals(1, grid.getSpanCount());
			chooseLayout(R.string.workshop_grid);
			layoutPage(root, 320);
			assertEquals(2, grid.getSpanCount());
			View tile = grid.findViewByPosition(1);
			View handle = tile.findViewWithTag("handle");
			View toggle = tile.findViewWithTag("switch");
			assertTrue(handle.getRight() <= toggle.getLeft());
			assertTrue(toggle.getRight() <= ((View) toggle.getParent()).getWidth());
			assertTrue(tile.getRight() < grid.findViewByPosition(2).getLeft());
			assertEquals(0, dropIndex(tile.getLeft() + 1, tile.getBottom() - 1));
			assertEquals(1, dropIndex(tile.getRight() - 1, tile.getTop() + 1));
			assertTrue(tile.performClick());
			layoutPage(root, 320);
			View expanded = grid.findViewByPosition(1);
			assertEquals(grid.findViewByPosition(0).getWidth(), expanded.getWidth());
			String date = android.text.format.DateFormat.getMediumDateFormat(activity).format(new Date(installed));
			ArrayList<View> dates = new ArrayList<>();
			expanded.findViewsWithText(dates, activity.getString(R.string.mod_install_dates, date, "—"), View.FIND_VIEWS_WITH_TEXT);
			assertEquals(1, dates.size());
			ArrayList<View> links = new ArrayList<>();
			expanded.findViewsWithText(links, activity.getString(R.string.workshop_detail_title), View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
			assertEquals(1, links.size());
			assertTrue(links.get(0).performClick());
			Intent opened = org.robolectric.Shadows.shadowOf(activity).getNextStartedActivity();
			assertEquals(SteamWorkshopActivity.class.getName(), opened.getComponent().getClassName());
			assertEquals(itemId, opened.getStringExtra(SteamWorkshopActivity.EXTRA_PUBLISHED_FILE_ID));
			chooseLayout(R.string.workshop_list);
			layoutPage(root, 680);
			assertEquals(1, grid.getSpanCount());
			assertEquals(View.VISIBLE, grid.findViewByPosition(1).findViewWithTag("details").getVisibility());
			chooseLayout(R.string.workshop_adaptive);
			layoutPage(root, 680);
			assertEquals(2, grid.getSpanCount());
			assertTrue(grid.findViewByPosition(1).performClick());
			layoutPage(root, 680);
			assertEquals(grid.findViewByPosition(1).getTop(), grid.findViewByPosition(2).getTop());
			assertTrue(grid.findViewByPosition(2).performClick());
			layoutPage(root, 680);
			View local = grid.findViewByPosition(2);
			links.clear();
			local.findViewsWithText(links, activity.getString(R.string.workshop_detail_title), View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
			assertTrue(links.isEmpty());
			dates.clear();
			local.findViewsWithText(dates, activity.getString(R.string.mod_install_dates, "—", "—"), View.FIND_VIEWS_WITH_TEXT);
			assertEquals(1, dates.size());
		}
	}

	@Test @Config(qualifiers = "zh-rCN-w320dp-h960dp-mdpi")
	@GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void cardAndCollapsedSelectionPanelExportExactlyTheChosenMods() throws Exception {
		File root = repository.getModsRootDir();
		Files.createDirectories(root.toPath());
		for (String id : List.of("Alpha", "Beta")) {
			Files.write(new File(root, id + ".json").toPath(), ("{\"id\":\"" + id + "\"}").getBytes(StandardCharsets.UTF_8));
		}
		try (ActivityController<ExportActivity> host = Robolectric.buildActivity(ExportActivity.class)) {
			ExportActivity activity = host.get();
			activity.setTheme(R.style.Theme_Sts2ExtraSettings);
			setFieldOnActivity(activity, "repository", repository);
			setFieldOnActivity(activity, "directoriesReady", true);
			page = new ModsPage(activity, repository, activity);
			View view = page.build();
			finishScan();
			layoutPage(view, 320);
			RecyclerView recycler = field(page, "recyclerView");
			GridLayoutManager grid = (GridLayoutManager) recycler.getLayoutManager();
			assertTrue(grid.findViewByPosition(1).performClick());
			org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS);
			layoutPage(view, 320);
			View card = grid.findViewByPosition(1);
			View export = findAction(card, R.string.mod_action_export, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
			assertTrue(export.performClick());
			var single = org.robolectric.Shadows.shadowOf(activity).getNextStartedActivityForResult();
			assertEquals(Intent.ACTION_CREATE_DOCUMENT, single.intent.getAction());
			assertEquals("application/zip", single.intent.getType());
			assertEquals("Alpha.zip", single.intent.getStringExtra(Intent.EXTRA_TITLE));
			activity.onActivityResult(single.requestCode, Activity.RESULT_CANCELED, null);
			assertTrue(card.performLongClick());
			layoutPage(view, 320);
			assertTrue(grid.findViewByPosition(2).performClick());
			layoutPage(view, 320);
			View panel = field(page, "bottomPanelCard");
			assertTrue(findAction(panel, R.string.mod_action_export, View.FIND_VIEWS_WITH_TEXT).isEnabled());
			assertTrue(findAction(panel, R.string.mod_selection_panel_collapse, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION).performClick());
			layoutPage(view, 320);
			assertTrue(findAction(panel, R.string.mod_action_export, View.FIND_VIEWS_WITH_TEXT).performClick());
			var batch = org.robolectric.Shadows.shadowOf(activity).getNextStartedActivityForResult();
			assertEquals(Intent.ACTION_CREATE_DOCUMENT, batch.intent.getAction());
			assertTrue(batch.intent.getStringExtra(Intent.EXTRA_TITLE).endsWith(".zip"));
			Uri output = Uri.parse("content://exports/chosen.zip");
			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			org.robolectric.Shadows.shadowOf(context.getContentResolver()).registerOutputStream(output, bytes);
			activity.onActivityResult(batch.requestCode, Activity.RESULT_OK, new Intent().setData(output));
			try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
				assertEquals("Alpha.zip", zip.getNextEntry().getName());
				assertEquals("Beta.zip", zip.getNextEntry().getName());
				assertNull(zip.getNextEntry());
			}
		}
	}

	private static View findAction(View root, int label, int flag) {
		ArrayList<View> found = new ArrayList<>();
		root.findViewsWithText(found, root.getResources().getString(label), flag);
		assertEquals(1, found.size());
		View button = found.get(0);
		assertTrue(button.getWidth() > 0 && button.getLeft() >= 0 && button.getRight() <= ((View) button.getParent()).getWidth());
		return button;
	}

	private static void setFieldOnActivity(GameSettingsActivity activity, String name, Object value) throws Exception {
		Field field = GameSettingsActivity.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(activity, value);
	}

	public static class ExportActivity extends GameSettingsActivity {
		@Override public void runAsyncOperation(String busyMessage, ExtraSettingsRepository.ThrowingSupplier<String> operation) {
			try { operation.run(); } catch (Exception failure) { throw new AssertionError(failure); }
		}
	}

	private int dropIndex(float x, float y) throws Exception {
		Object target = call(page, "resolveModDropTarget", new Class<?>[]{float.class, float.class}, x, y);
		return field(target, "index");
	}

	private void chooseLayout(int label) throws Exception {
		assertTrue(ModsPageOrderingTest.<View>field(page, "layoutButton").performClick());
		AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
		ListView choices = dialog.getListView();
		for (int i = 0; i < choices.getCount(); i++) {
			if (context.getString(label).equals(choices.getItemAtPosition(i))) {
				choices.performItemClick(null, i, choices.getItemIdAtPosition(i));
				return;
			}
		}
		fail("Missing layout choice: " + context.getString(label));
	}

	private void layoutPage(View root, int width) {
		// The first pass reports the new content width; subsequent layout applies its span change.
		for (int pass = 0; pass < 2; pass++) {
			root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
				View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY));
			root.layout(0, 0, width, 960);
		}
	}

	@Test public void filteredNoOpDropKeepsHiddenRanksOnEitherSideOfDraggedCard() throws Exception {
		loadFiveMods("enabled");
		assertEquals(Arrays.asList("A", "B"), displayedIds());

		move("A", "content", "content", 0);
		move("A", "content", "content", 1);

		assertSavedOrder("content", "X", "A", "Y", "B", "Z");
		showAll();
		assertEquals(Arrays.asList("X", "A", "Y", "B", "Z"), displayedIds());
	}

	@Test public void invalidFilteredDropDoesNotReplaceCompleteOrder() throws Exception {
		loadFiveMods("enabled");

		move("A", "content", "content", -1);
		move("A", "content", "content", 3);

		assertSavedOrder("content", "X", "A", "Y", "B", "Z");
		assertEquals(Arrays.asList("A", "B"), displayedIds());
	}

	@Test public void enabledFilterMoveBeforeNeighborRetainsHiddenPrefixAndSuffix() throws Exception {
		loadFiveMods("enabled");

		move("B", "content", "content", 0);

		assertSavedOrder("content", "X", "B", "A", "Y", "Z");
		assertEquals(Arrays.asList("B", "A"), displayedIds());
		showAll();
		assertEquals(Arrays.asList("X", "B", "A", "Y", "Z"), displayedIds());
		assertEquals(Arrays.asList("X", "A", "Y", "B", "Z"), repository.loadRuntimeModListOrder(repository.loadSettingsJson()));
	}

	@Test public void searchMoveAfterLastNeighborDoesNotMoveHiddenSuffixToFront() throws Exception {
		loadFiveMods("all");
		search.setText("match");
		rebuild();
		assertEquals(Arrays.asList("A", "B"), displayedIds());

		move("A", "content", "content", 2);

		assertSavedOrder("content", "X", "Y", "B", "A", "Z");
		showAll();
		assertEquals(Arrays.asList("X", "Y", "B", "A", "Z"), displayedIds());
	}

	@Test public void filteredCrossGroupDropPreservesBothCompleteOrders() throws Exception {
		List<ExtraSettingsRepository.ModEntry> mods = mods("X", "A", "Y", "B", "Z", "U", "C", "V", "D", "W");
		repository.saveModOrder("content", Arrays.asList("X", "A", "Y", "B", "Z"));
		repository.saveModOrder("Other", Arrays.asList("U", "C", "V", "D", "W"));
		for (String id : Arrays.asList("U", "C", "V", "D", "W")) repository.moveModToGroup(entries.get(id), "Other");
		repository.saveModGroupOrder(Arrays.asList("content", "Other"));
		enableOnly("A", "B", "C", "D");
		setField(page, "filter", "enabled");
		load(mods);

		move("A", "content", "Other", 1);

		assertSavedOrder("content", "X", "Y", "B", "Z");
		assertSavedOrder("Other", "U", "C", "V", "A", "D", "W");
		assertEquals("Other", repository.loadModGroupAssignments().get("A"));
		assertEquals(Arrays.asList("B", "C", "A", "D"), displayedIds());
		showAll();
		assertEquals(Arrays.asList("X", "Y", "B", "Z", "U", "C", "V", "A", "D", "W"), displayedIds());
	}

	@Test public void dropIntoFilteredEmptyGroupKeepsAllHiddenTargetEntries() throws Exception {
		List<ExtraSettingsRepository.ModEntry> mods = mods("X", "A", "Y", "B", "Z", "U", "V", "W");
		repository.saveModOrder("content", Arrays.asList("X", "A", "Y", "B", "Z"));
		repository.saveModOrder("Other", Arrays.asList("U", "V", "W"));
		for (String id : Arrays.asList("U", "V", "W")) repository.moveModToGroup(entries.get(id), "Other");
		repository.saveModGroupOrder(Arrays.asList("content", "Other"));
		enableOnly("A", "B");
		setField(page, "filter", "enabled");
		load(mods);

		move("A", "content", "Other", 0);

		assertSavedOrder("content", "X", "Y", "B", "Z");
		assertSavedOrder("Other", "U", "V", "W", "A");
		showAll();
		assertEquals(Arrays.asList("X", "Y", "B", "Z", "U", "V", "W", "A"), displayedIds());
	}

	@Test public void dropBeforeMiddleHeaderKeepsGlobalOrdinalAcrossRecycledPrefix() throws Exception {
		RecyclerView recycler = loadTwentyScrolledGroups();
		View header = recycler.findViewHolderForAdapterPosition(11).itemView;
		int index = (Integer) call(page, "resolveGroupDropIndex", new Class<?>[]{float.class},
			header.getTop() + header.getHeight() / 2f - 1);
		assertEquals(11, index);
		call(page, "showDragGhost", new Class<?>[]{String.class, int.class, boolean.class}, null, index, true);
		assertGhostBetween("G10", "G11");
		call(page, "clearDragGhost", new Class<?>[]{boolean.class}, true);
		call(page, "reorderGroup", new Class<?>[]{nested("ModGroupBucket"), int.class}, bucket("G13"), index);

		List<String> expected = Arrays.asList("G0", "G1", "G2", "G3", "G4", "G5", "G6", "G7", "G8", "G9",
			"G10", "G13", "G11", "G12", "G14", "G15", "G16", "G17", "G18", "G19");
		assertEquals(expected, new ExtraSettingsRepository(context).loadModGroupOrder());
		assertEquals(expected, displayedGroupsAndGhost());
	}

	@Test public void dropAfterMiddleHeaderAdjustsSourceWithinGlobalOrder() throws Exception {
		RecyclerView recycler = loadTwentyScrolledGroups();
		View header = recycler.findViewHolderForAdapterPosition(12).itemView;
		int index = (Integer) call(page, "resolveGroupDropIndex", new Class<?>[]{float.class},
			header.getTop() + header.getHeight() / 2f + 1);
		assertEquals(13, index);
		call(page, "showDragGhost", new Class<?>[]{String.class, int.class, boolean.class}, null, index, true);
		assertGhostBetween("G12", "G13");
		call(page, "clearDragGhost", new Class<?>[]{boolean.class}, true);
		call(page, "reorderGroup", new Class<?>[]{nested("ModGroupBucket"), int.class}, bucket("G10"), index);

		List<String> expected = Arrays.asList("G0", "G1", "G2", "G3", "G4", "G5", "G6", "G7", "G8", "G9",
			"G11", "G12", "G10", "G13", "G14", "G15", "G16", "G17", "G18", "G19");
		assertEquals(expected, new ExtraSettingsRepository(context).loadModGroupOrder());
		assertEquals(expected, displayedGroupsAndGhost());
	}

	@Test public void adjacentLibraryEndpointsDoNotSelectInterleavedContentScanEntries() throws Exception {
		List<ExtraSettingsRepository.ModEntry> mods = mods("C1", "L1", "C2", "L2");
		repository.moveModToGroup(entries.get("L1"), "core");
		repository.moveModToGroup(entries.get("L2"), "core");
		load(mods);
		assertEquals(Arrays.asList("L1", "L2", "C1", "C2"), displayedIds());

		select("L1", "L2");
		selectRange();

		assertSelected("L1", "L2");
	}

	@Test public void manualRankRangeAddsTheDisplayedInteriorRatherThanScanInterior() throws Exception {
		List<ExtraSettingsRepository.ModEntry> mods = mods("A", "C", "B", "D");
		repository.saveModOrder("content", Arrays.asList("A", "B", "C", "D"));
		load(mods);
		assertEquals(Arrays.asList("A", "B", "C", "D"), displayedIds());

		select("A", "C");
		selectRange();

		assertSelected("A", "B", "C");
	}

	@Test public void filteredRankRangeKeepsEarlierExplicitSelectionWithoutAddingHiddenInterior() throws Exception {
		List<ExtraSettingsRepository.ModEntry> mods = mods("C", "A", "Hidden", "B", "D");
		repository.saveModOrder("content", Arrays.asList("A", "Hidden", "B", "C", "D"));
		load(mods);
		select("D");
		enableOnly("A", "B", "C");
		setField(page, "filter", "enabled");
		rebuild();
		assertEquals(Arrays.asList("A", "B", "C"), displayedIds());

		select("A", "C");
		selectRange();

		assertSelected("D", "A", "B", "C");
	}

	@Test public void searchRangeUsesManualRanksAmongMatchingRowsOnly() throws Exception {
		List<ExtraSettingsRepository.ModEntry> mods = mods("KeepC", "KeepA", "Hidden", "KeepB");
		repository.saveModOrder("content", Arrays.asList("KeepA", "Hidden", "KeepB", "KeepC"));
		load(mods);
		search.setText("Keep");
		rebuild();
		assertEquals(Arrays.asList("KeepA", "KeepB", "KeepC"), displayedIds());

		select("KeepA", "KeepC");
		selectRange();

		assertSelected("KeepA", "KeepB", "KeepC");
	}

	@Test public void rangeAcrossCollapsedGroupRetainsExplicitSelectionButDoesNotAddHiddenRows() throws Exception {
		loadWithMiddleGroup();
		select("H1");
		collapseMiddleGroup();
		assertEquals(Arrays.asList("L1", "L2", "C1", "C2"), displayedIds());

		select("L2", "C1");
		selectRange();

		assertSelected("H1", "L2", "C1");
	}

	@Test public void collapsedSelectedEntryCannotBecomeAVisualRangeEndpoint() throws Exception {
		loadWithMiddleGroup();
		select("H1");
		collapseMiddleGroup();

		select("C2");
		selectRange();

		assertSelected("H1", "C2");
	}

	@Test public void dragRebuildAndOrdinaryRebuildShareCollapsedRangeSemantics() throws Exception {
		loadWithMiddleGroup();
		collapseMiddleGroup();
		move("C2", "content", "content", 0);
		assertEquals(Arrays.asList("L1", "L2", "C2", "C1"), displayedIds());

		select("L2", "C2");
		selectRange();
		assertSelected("L2", "C2");
		select("L2", "C2");
		rebuild();
		select("L2", "C2");
		selectRange();
		assertSelected("L2", "C2");
	}

	@Test public void selectionUsesTheDisplayedGenerationAndNeverFallsBackToDiskWhileLoading() throws Exception {
		load(mods("A", "B")); // These entries deliberately exist only in the loaded snapshot.
		select("B");
		assertEquals(Collections.singletonList(entries.get("B")), call(page, "selectedEntries", new Class<?>[0]));
		call(page, "beginLoading", new Class<?>[0]);
		assertEquals(Collections.emptyList(), call(page, "selectedEntries", new Class<?>[0]));
	}

	@Test public void rescanFindsOutOfBandNestedEditsAndColdActionsWaitForTheWorker() throws Exception {
		File root = repository.getModsRootDir();
		File manifest = new File(root, "workshop/public/item/wrapper/fixture.json");
		Files.createDirectories(manifest.getParentFile().toPath());
		Files.write(manifest.toPath(), "{\"id\":\"Before\"}".getBytes(StandardCharsets.UTF_8));
		page.build();
		View profiles = field(page, "profilesChip");
		View groups = field(page, "groupsChip");
		assertFalse(profiles.isEnabled());
		assertFalse(groups.isEnabled());
		finishScan();
		assertTrue(profiles.isEnabled());
		assertTrue(groups.isEnabled());
		assertEquals(Collections.singletonList("Before"), displayedIds());

		// Simulate ADB, not the private editor. Editing bytes does not update the root directory mtime.
		Files.write(manifest.toPath(), "{\"id\":\"After\"}".getBytes(StandardCharsets.UTF_8));
		call(page, "refreshList", new Class<?>[0]);
		finishScan();
		assertEquals(Collections.singletonList("Before"), displayedIds());
		ModsPageOrderingTest.<View>field(page, "rescanChip").performClick();
		finishScan();
		assertEquals(Collections.singletonList("After"), displayedIds());
	}

	@Test public void replacedSelectionIsRejectedRatherThanDeletingTheNewManifest() throws Exception {
		File manifest = new File(repository.getModsRootDir(), "nested/A.json");
		Files.createDirectories(manifest.getParentFile().toPath());
		Files.write(manifest.toPath(), "{\"id\":\"A\",\"pck_name\":\"original\"}".getBytes(StandardCharsets.UTF_8));
		List<ExtraSettingsRepository.ModEntry> before = repository.listInstalledModManifestsForDisplay();
		assertEquals(1, before.size());
		load(before);
		Files.write(manifest.toPath(), "{\"id\":\"A\",\"pck_name\":\"replacement\"}".getBytes(StandardCharsets.UTF_8));
		// Call the very same revalidation used by single- and multi-delete. A mismatched entry
		// aborts the entire selection before opening an install-store transaction.
		java.lang.reflect.InvocationTargetException error = assertThrows(java.lang.reflect.InvocationTargetException.class,
			() -> call(page, "requireCurrentEntries", new Class<?>[]{List.class}, before));
		assertTrue(error.getCause() instanceof IllegalStateException);
		assertEquals("replacement", repository.listInstalledModManifestsForDisplay().get(0).pckName);
	}

	private void finishScan() throws Exception {
		Field worker = ModsPage.class.getDeclaredField("MOD_SCAN_EXECUTOR");
		worker.setAccessible(true);
		((ExecutorService) worker.get(null)).submit(() -> {}).get(10, TimeUnit.SECONDS);
		org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
	}

	private void loadWithMiddleGroup() throws Exception {
		List<ExtraSettingsRepository.ModEntry> mods = mods("L1", "L2", "H1", "H2", "C1", "C2");
		for (String id : Arrays.asList("L1", "L2")) repository.moveModToGroup(entries.get(id), "core");
		for (String id : Arrays.asList("H1", "H2")) repository.moveModToGroup(entries.get(id), "Middle");
		repository.saveModGroupOrder(Arrays.asList("core", "Middle", "content"));
		load(mods);
	}

	private void collapseMiddleGroup() throws Exception {
		ModsPageOrderingTest.<Set<String>>field(page, "collapsedGroupIds").add("Middle");
		rebuild();
	}

	private void select(String... ids) throws Exception {
		for (String id : ids) call(page, "toggleSelected", new Class<?>[]{String.class}, id);
	}

	private void selectRange() throws Exception {
		call(page, "selectRangeBetweenSelected", new Class<?>[0]);
	}

	private void assertSelected(String... ids) throws Exception {
		assertEquals(new LinkedHashSet<>(Arrays.asList(ids)), field(page, "selectedModIds"));
	}

	private RecyclerView loadTwentyScrolledGroups() throws Exception {
		List<String> groups = new ArrayList<>();
		List<ExtraSettingsRepository.ModEntry> mods = new ArrayList<>();
		for (int i = 0; i < 20; i++) {
			String group = "G" + i;
			groups.add(group);
			ExtraSettingsRepository.ModEntry entry = mods("M" + i).get(0);
			mods.add(entry);
			repository.moveModToGroup(entry, group);
		}
		repository.saveModGroupOrder(groups);
		ModsPageOrderingTest.<Set<String>>field(page, "collapsedGroupIds").addAll(groups);
		load(mods);
		RecyclerView recycler = new RecyclerView(context);
		LinearLayoutManager layoutManager = new LinearLayoutManager(context);
		recycler.setLayoutManager(layoutManager);
		recycler.setItemAnimator(null);
		recycler.setAdapter(ModsPageOrderingTest.<RecyclerView.Adapter<?>>field(page, "adapter"));
		setField(page, "recyclerView", recycler);
		layoutRecycler(recycler);
		layoutManager.scrollToPositionWithOffset(10, 0);
		layoutRecycler(recycler);
		for (int i = 0; i < 10; i++) assertNull("Prefix header must be recycled: " + i, recycler.findViewHolderForAdapterPosition(i));
		assertNotNull(recycler.findViewHolderForAdapterPosition(11));
		assertNotNull(recycler.findViewHolderForAdapterPosition(12));
		return recycler;
	}

	private void layoutRecycler(RecyclerView recycler) {
		int width = ExtraSettingsUi.dp(context, 480);
		int height = ExtraSettingsUi.dp(context, 240);
		recycler.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
		recycler.layout(0, 0, width, height);
	}

	private void assertGhostBetween(String before, String after) throws Exception {
		List<String> displayed = displayedGroupsAndGhost();
		int ghost = displayed.indexOf("ghost");
		assertTrue("Group drag must have a ghost between its neighbors", ghost > 0 && ghost < displayed.size() - 1);
		assertEquals(before, displayed.get(ghost - 1));
		assertEquals(after, displayed.get(ghost + 1));
	}

	private List<String> displayedGroupsAndGhost() throws Exception {
		List<String> groups = new ArrayList<>();
		Object adapter = field(page, "adapter");
		for (Object item : ModsPageOrderingTest.<List<?>>field(adapter, "items")) {
			if (field(item, "bucket") != null) groups.add(field(item, "groupId"));
			else if (ModsPageOrderingTest.<Boolean>field(item, "groupGhost")) groups.add("ghost");
		}
		return groups;
	}

	private void loadFiveMods(String filter) throws Exception {
		List<ExtraSettingsRepository.ModEntry> mods = mods("X", "A", "Y", "B", "Z");
		repository.saveModOrder("content", Arrays.asList("X", "A", "Y", "B", "Z"));
		enableOnly("A", "B");
		repository.saveSettingsJson(settings);
		setField(page, "filter", filter);
		load(mods);
	}

	private List<ExtraSettingsRepository.ModEntry> mods(String... ids) throws Exception {
		List<ExtraSettingsRepository.ModEntry> result = new ArrayList<>();
		for (String id : ids) {
			ExtraSettingsRepository.ModEntry entry = new ExtraSettingsRepository.ModEntry(
				new File(context.getCacheDir(), id + ".json"), id, id,
				id.equals("A") || id.equals("B") ? "match " + id : id,
				id + ".json", "1.0", "fixture", "", "", "", Collections.emptyList(), true, false, true, false, false);
			entries.put(id, entry);
			result.add(entry);
			repository.setModDisabled(settings, id, false);
		}
		return result;
	}

	private void enableOnly(String... enabledIds) throws Exception {
		List<String> enabled = Arrays.asList(enabledIds);
		for (String id : entries.keySet()) repository.setModDisabled(settings, id, !enabled.contains(id));
	}

	private void load(List<ExtraSettingsRepository.ModEntry> mods) throws Exception {
		// Inject a deterministic scanner result through the existing consumer callback,
		// avoiding background refresh/lifecycle races rather than adding a production hook.
		Object snapshot = construct("LoadedMods", new Class<?>[]{JSONObject.class, Map.class, String.class, List.class},
			settings, Collections.emptyMap(), "", mods);
		List<String> groups = repository.listModGroups();
		ModsPageOrderingTest.<List<String>>field(snapshot, "userGroups").addAll(groups);
		Map<String, String> assignments = repository.loadModGroupAssignments();
		ModsPageOrderingTest.<Map<String, String>>field(snapshot, "groupAssignments").putAll(assignments);
		ModsPageOrderingTest.<Map<String, Integer>>field(snapshot, "groupOrder").putAll(ranks(repository.loadModGroupOrder()));
		Set<String> groupIds = new LinkedHashSet<>(Arrays.asList("core", "content"));
		groupIds.addAll(groups);
		groupIds.addAll(assignments.values());
		Map<String, Map<String, Integer>> order = field(snapshot, "modOrder");
		for (String group : groupIds) order.put(group, ranks(repository.loadModOrder(group)));
		Map<ExtraSettingsRepository.ModEntry, Long> modifiedAt = field(snapshot, "modifiedAt");
		for (int i = 0; i < mods.size(); i++) modifiedAt.put(mods.get(i), (long) (mods.size() - i));
		call(page, "applyLoadedMods", new Class<?>[]{int.class, snapshot.getClass()}, 0, snapshot);
	}

	private void move(String id, String source, String target, int index) throws Exception {
		call(page, "moveModToGroup", new Class<?>[]{ExtraSettingsRepository.ModEntry.class, nested("ModGroupBucket"), nested("ModGroupBucket"), int.class},
			entries.get(id), bucket(source), bucket(target), index);
	}

	private Object bucket(String group) throws Exception {
		return call(page, "findBucket", new Class<?>[]{String.class}, group);
	}

	private void showAll() throws Exception {
		search.setText("");
		setField(page, "filter", "all");
		rebuild();
	}

	private void rebuild() throws Exception {
		call(page, "rebuildFilteredList", new Class<?>[0]);
	}

	private List<String> displayedIds() throws Exception {
		Object adapter = field(page, "adapter");
		List<String> ids = new ArrayList<>();
		for (Object item : ModsPageOrderingTest.<List<?>>field(adapter, "items")) {
			ExtraSettingsRepository.ModEntry entry = field(item, "entry");
			if (entry != null) ids.add(entry.modId);
		}
		return ids;
	}

	private void assertSavedOrder(String group, String... ids) {
		assertEquals(Arrays.asList(ids), new ExtraSettingsRepository(context).loadModOrder(group));
	}

	private static Map<String, Integer> ranks(List<String> ids) {
		Map<String, Integer> result = new HashMap<>();
		for (int i = 0; i < ids.size(); i++) result.put(ids.get(i), i);
		return result;
	}

	private static Class<?> nested(String name) throws Exception {
		return Class.forName(ModsPage.class.getName() + "$" + name);
	}

	private static Object construct(String name, Class<?>[] parameters, Object... args) throws Exception {
		Constructor<?> constructor = nested(name).getDeclaredConstructor(parameters);
		constructor.setAccessible(true);
		return constructor.newInstance(args);
	}

	private static Object call(Object receiver, String name, Class<?>[] parameters, Object... args) throws Exception {
		Method method = receiver.getClass().getDeclaredMethod(name, parameters);
		method.setAccessible(true);
		return method.invoke(receiver, args);
	}

	@SuppressWarnings("unchecked")
	private static <T> T field(Object receiver, String name) throws Exception {
		Field field = receiver.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return (T) field.get(receiver);
	}

	private static void setField(Object receiver, String name, Object value) throws Exception {
		Field field = receiver.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(receiver, value);
	}
}
