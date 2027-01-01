package com.godot.game;

import android.app.Application;
import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.CheckBox;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.godot.game.SteamWorkshopLibrary.Entry;
import com.godot.game.WorkshopDownloads.WorkshopInstallState;
import com.godot.game.steam.auth.SteamAuthPreferencesShadow;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, application = Application.class, sdk = 35, qualifiers = "en-rUS-w360dp-h800dp-mdpi",
	shadows = { AndroidLinuxTestShadow.class, SteamAuthPreferencesShadow.class, SteamWorkshopManagementTest.Catalog.class },
	instrumentedPackages = "com.godot.game.steam.auth")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class SteamWorkshopManagementTest {
	private static final long CREATOR = 76561198000000001L;
	private static volatile int authorPages;
	private static volatile int searchPages;
	private static volatile int subscriptionPages;
	private static volatile boolean previewOffline;
	private static volatile boolean failFirstCheck;
	private ActivityController<SteamWorkshopActivity> host;
	private SteamWorkshopActivity activity;
	private SteamWorkshopLibrary library;
	private File root;

	@Implements(value = SteamWorkshopCatalog.class, isInAndroidSdk = false)
	public static class Catalog {
		@Implementation protected SteamWorkshopCatalog.FrontPage cachedFrontPage(int size, SteamWorkshopCatalog.SortOption sort,
			SteamWorkshopCatalog.TimeWindow time) {
			return previewOffline ? new SteamWorkshopCatalog.FrontPage(new SteamWorkshopCatalog.SearchResult(1, 1,
				List.of(item("90045", "Saved item", "Cards"))), true) : null;
		}
		@Implementation protected SteamWorkshopCatalog.SearchResult search(String query, int page, int size,
			SteamWorkshopCatalog.SortOption sort, SteamWorkshopCatalog.TimeWindow time) throws java.io.IOException {
			if (previewOffline) throw new java.io.IOException("Offline");
			if ("relics".equals(query)) {
				searchPages++;
				List<SteamWorkshopCatalog.Item> items = new ArrayList<>();
				for (int i = (page - 1) * size; i < Math.min(61, page * size); i++) {
					items.add(item(String.valueOf(91000 + i), "Result " + i, "Relics"));
				}
				return new SteamWorkshopCatalog.SearchResult(61, page, items);
			}
			return new SteamWorkshopCatalog.SearchResult(1, page, List.of(item("90001", "Atlas", "Cards")));
		}
		@Implementation protected SteamWorkshopCatalog.SearchResult loadSubscriptions(int page, int size) {
			subscriptionPages++;
			return new SteamWorkshopCatalog.SearchResult(1, page, List.of(item("90005", "Subscribed item", "Cards")));
		}
		@Implementation protected SteamWorkshopCatalog.SearchResult searchByAuthor(long id, int page, int size) {
			assertEquals(CREATOR, id);
			authorPages++;
			return new SteamWorkshopCatalog.SearchResult(size + 1, page, List.of(page == 1
				? item("90002", "Hidden", "TOOLS") : item("90003", "Visible", "Toolset")));
		}
		@Implementation protected List<SteamWorkshopCatalog.RequiredItem> loadPrerequisites(SteamWorkshopCatalog.Item item) throws java.io.IOException {
			if (failFirstCheck) {
				failFirstCheck = false;
				throw new java.io.IOException("Incomplete dependency list");
			}
			return !item.getPublishedFileId().equals("90031") && !item.getPublishedFileId().equals("90001") ? List.of()
				: List.of(new SteamWorkshopCatalog.RequiredItem(2868840, "90032", "Shared API", "", "", 0L, 0L, 1L, ""));
		}
		@Implementation protected SteamWorkshopCatalog.Detail loadDetail(SteamWorkshopCatalog.Item item) throws java.io.IOException {
			return new SteamWorkshopCatalog.Detail(item, item.getDescription(), List.of(), loadPrerequisites(item));
		}
		@Implementation protected String loadChangeNotes(String id) {
			return "Change history for " + id;
		}
	}

	private static SteamWorkshopCatalog.Item item(String id, String title, String tag) {
		return new SteamWorkshopCatalog.Item(2868840, id, title, "Author", "Card pack", "", CREATOR, 4200L,
			314, 781, 1728050000L, 1710000000L, List.of(tag), "1.2.9");
	}

	@Before public void setUp() {
		authorPages = 0;
		searchPages = 0;
		subscriptionPages = 0;
		previewOffline = false;
		failFirstCheck = false;
		host = Robolectric.buildActivity(SteamWorkshopActivity.class);
		activity = host.get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		SteamWorkshopPreferences.setAutoCheckUpdatesEnabled(activity, false);
		library = new SteamWorkshopLibrary(activity);
		root = library.getCurrentScope().rootDir;
	}

	@After public void tearDown() {
		if (ShadowDialog.getLatestDialog() != null) ShadowDialog.getLatestDialog().dismiss();
		host.close();
	}

	@Test public void failedRefreshKeepsThePreviewUntilTheUserCanRecover() throws Exception {
		previewOffline = true;
		host.setup();
		View list = field("searchList");
		View screen = field("screenHost");
		String retry = activity.getString(R.string.workshop_preview_retry);
		await(() -> find(list, "Saved item") != null && find(screen, retry) != null);
		find(list, "by Author").performClick();
		activity.onBackPressed(); // Before the author request or its first layout can complete.
		await(() -> find(list, "Saved item") != null && find(screen, retry) != null);
		previewOffline = false;
		find(screen, retry).performClick();
		await(() -> find(list, "Atlas") != null);
		assertNull(find(list, "Saved item"));
		assertNull(find(screen, retry));
	}

	@Test public void missingSteamDetailsAreReportedSeparatelyFromAStationDownloadFailure() throws Exception {
		SteamWorkshopPreferences.setSupplyStationEnabled(activity, true);
		Entry entry = Entry.fromJson(record("90003", "public-beta", 100).toJson().put("resolution_source", "spire_supply_station"));
		installAtlas(entry, "1.0");
		seed(entry);
		library.updateCheckResults(Map.of());
		activity.setIntent(new Intent().putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true));
		host.setup();
		View list = field("downloadsList");
		String status = activity.getString(R.string.workshop_check_failed);
		await(() -> find(list, status) != null);
		find(list, status).performClick();
		AlertDialog info = (AlertDialog) ShadowDialog.getLatestDialog();
		String message = ((TextView) info.findViewById(android.R.id.message)).getText().toString();
		assertTrue(message.contains(activity.getString(R.string.workshop_update_missing_detail)));
		assertTrue(message.contains("public-beta"));
		assertTrue(message.contains(entry.publishedFileId));
		assertFalse(message.contains(activity.getString(R.string.workshop_download_login_hint)));
	}

	@Test public void retryAfterFailedPreflightStillChecksMissingLocalManifestBeforeQueuing() throws Exception {
		seed(record("90032", "public", 100)); // A record is not proof the dependency still exists.
		failFirstCheck = true;
		SteamWorkshopPreferences.setSupplyStationEnabled(activity, true);
		host.setup();
		View list = field("searchList");
		String download = activity.getString(R.string.workshop_download_and_import);
		await(() -> find(list, download) != null);
		find(list, download).performClick();
		await(() -> ShadowDialog.getLatestDialog() instanceof AlertDialog d && d.isShowing()
			&& find(d.getWindow().getDecorView(), activity.getString(R.string.workshop_supply_station_prerequisites_title)) != null);
		AlertDialog failure = (AlertDialog) ShadowDialog.getLatestDialog();
		assertTrue(((List<?>) field("pendingDownloadQueue")).isEmpty());
		assertTrue(((Map<?, ?>) field("downloadTasks")).isEmpty());
		find(failure.getWindow().getDecorView(), activity.getString(R.string.mod_install_retry)).performClick();
		await(() -> ShadowDialog.getLatestDialog() instanceof AlertDialog d && d.isShowing()
			&& find(d.getWindow().getDecorView(), "Shared API") != null);
		AlertDialog missing = (AlertDialog) ShadowDialog.getLatestDialog();
		assertNotNull(find(missing.getWindow().getDecorView(), "#90032"));
		missing.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
		shadowOf(Looper.getMainLooper()).idle();
		assertTrue(((List<?>) field("pendingDownloadQueue")).isEmpty());
		assertTrue(((Map<?, ?>) field("downloadTasks")).isEmpty());
	}

	@Test public void fullyHiddenFirstAuthorPageDoesNotStrandTheNextResult() throws Exception {
		SteamWorkshopPreferences.setBlockedTags(activity, "tools，  Localization ; TOOLS");
		host.setup();
		View list = field("searchList");
		await(() -> find(list, "by Author") != null);
		assertNotNull(find(list, "Atlas"));
		find(list, "by Author").performClick();
		await(() -> find(list, "Visible") != null);
		assertEquals(2, authorPages);
		assertNull(find(list, "Hidden"));
		activity.onBackPressed();
		await(() -> find(list, "Atlas") != null);
		assertFalse(activity.isFinishing());
	}

	@Test public void authorBackRestoresScrolledSearchAndContinuesPaging() throws Exception {
		checkAuthorReturn(false);
	}

	@Test @Config(qualifiers = "en-rUS-w800dp-h960dp-mdpi")
	public void authorOpenedFromDetailsRestoresGridRowAndOffset() throws Exception {
		checkAuthorReturn(true);
	}

	private static void awaitAuthorPage(RecyclerView list) throws Exception {
		await(() -> find(list, "Hidden") != null && list.getAdapter().getItemCount() == 2);
		list.scrollToPosition(1);
		await(() -> find(list, "Visible") != null);
	}

	private void checkAuthorReturn(boolean viaDetail) throws Exception {
		host.setup();
		RecyclerView list = field("searchList");
		GridLayoutManager grid = (GridLayoutManager) list.getLayoutManager();
		await(() -> find(list, "Atlas") != null);
		((View) field("workshopListSearchButton")).performClick();
		((TextView) field("searchInput")).setText("relics");
		((AlertDialog) ShadowDialog.getLatestDialog()).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
		await(() -> find(list, "Result 0") != null);
		list.scrollToPosition(29);
		await(() -> list.getAdapter().getItemCount() == 60);
		grid.scrollToPositionWithOffset(36, -37);
		await(() -> grid.findFirstVisibleItemPosition() == 36 && find(list, "Result 36") != null);
		View row = grid.findViewByPosition(36);
		int top = row.getTop();
		if (viaDetail) {
			assertTrue(grid.getSpanCount() > 1);
			row.performClick();
			View detail = field("detailContainer");
			await(() -> find(detail, "by Author") != null);
			find(detail, "by Author").performClick();
		} else {
			find(row, "by Author").performClick();
		}
		awaitAuthorPage(list);
		activity.onBackPressed();
		await(() -> find(list, "Result 36") != null);
		assertEquals(36, grid.findFirstVisibleItemPosition());
		assertEquals(top, grid.findViewByPosition(36).getTop());
		assertEquals(2, searchPages);
		list.scrollToPosition(59);
		await(() -> list.getAdapter().getItemCount() == 61 && list.getAdapter().getItemViewType(60) == list.getAdapter().getItemViewType(59));
		list.scrollToPosition(60);
		await(() -> find(list, "Result 60") != null);
		assertEquals(3, searchPages);
	}

	@Test public void authorBackRestoresSubscriptionsOnlyForTheOriginalLogin() throws Exception {
		var prefs = activity.getSharedPreferences("sts2_steam_auth", Application.MODE_PRIVATE);
		prefs.edit().putString("account_name", "first").putString("refresh_token", "synthetic")
			.putLong("last_auth_at_ms", 1L).commit();
		host.setup();
		View drawer = field("drawerContent");
		String subscribed = activity.getString(R.string.workshop_subscribed_mods);
		await(() -> find(drawer, subscribed) != null);
		((View) find(drawer, subscribed).getParent()).performClick();
		RecyclerView list = field("searchList");
		await(() -> find(list, "Subscribed item") != null);
		find(list, "by Author").performClick();
		awaitAuthorPage(list);
		activity.onBackPressed();
		await(() -> find(list, "Subscribed item") != null);
		assertEquals(subscribed, ((TextView) field("workshopListTitle")).getText().toString());
		assertEquals(1, subscriptionPages);

		find(list, "by Author").performClick();
		awaitAuthorPage(list);
		host.pause();
		prefs.edit().clear().commit();
		host.resume();
		activity.onBackPressed();
		await(() -> find(list, "Atlas") != null);
		assertNull(find(list, "Subscribed item"));
		assertEquals(1, subscriptionPages);
	}

	@Test public void localModIntentOpensDetailAndNotesForTheRequestedId() throws Exception {
		activity.setIntent(new Intent().putExtra(SteamWorkshopActivity.EXTRA_PUBLISHED_FILE_ID, "90077"));
		host.setup();
		View detail = field("detailContainer");
		await(() -> find(detail, "#90077") != null);
		find(detail, activity.getString(R.string.workshop_change_notes)).performClick();
		AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
		await(() -> find(dialog.getWindow().getDecorView(), "Change history for 90077") != null);
		dialog.dismiss();
		activity.onBackPressed();
		assertTrue(activity.isFinishing());
	}

	@Test @Config(qualifiers = "en-rUS-w800dp-h960dp-mdpi")
	public void tabletMultiSelectAndMissingCleanupNeverCrossScopeOrEraseRestoredFiles() throws Exception {
		Entry gone = record("90011", "public", 40), restored = record("90012", "public", 30);
		Entry invalid = record("90013", "public", 20);
		Entry other = Entry.fromJson(record("90014", "public", 10).toJson().put("mods_scope", "profile:other"));
		File invalidRoot = new File(invalid.installedRootPath);
		Files.createDirectories(invalidRoot.toPath());
		Files.write(new File(invalidRoot, "unknown.bin").toPath(), "user content".getBytes(StandardCharsets.UTF_8));
		seed(gone, restored, invalid, other);
		activity.setIntent(new Intent().putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true));
		host.setup();
		RecyclerView list = field("downloadsList");
		await(() -> find(list, gone.title) != null && find(list, other.title) != null);
		assertTrue(((GridLayoutManager) list.getLayoutManager()).getSpanCount() > 1);
		assertEquals(list.findViewHolderForAdapterPosition(1).itemView.getTop(), list.findViewHolderForAdapterPosition(2).itemView.getTop());
		View localCard = ((ViewGroup) list.findViewHolderForAdapterPosition(1).itemView).getChildAt(0);
		localCard.performLongClick();
		View selection = field("selectionBar");
		assertTrue(selection.isShown());
		find(selection, activity.getString(R.string.mod_select_all)).performClick();
		assertNotNull(find(selection, activity.getString(R.string.mod_selected_count_format, 3)));
		activity.onBackPressed();
		assertFalse(selection.isShown());
		openDownloadOptions();
		clickMenuItem(activity.getString(R.string.workshop_clear_missing, 2));
		AlertDialog confirm = (AlertDialog) ShadowDialog.getLatestDialog();
		assertTrue(confirm.isShowing());
		File returned = new File(restored.installedRootPath, "user.bin");
		Files.createDirectories(returned.getParentFile().toPath());
		Files.write(returned.toPath(), "restored after opening dialog".getBytes(StandardCharsets.UTF_8));
		confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
		await(() -> library.listEntries().size() == 3);
		assertEquals(List.of("90012", "90013", "90014"), ids(library.listEntries()));
		assertTrue(returned.isFile());
		assertTrue(new File(invalidRoot, "unknown.bin").isFile());
	}

	@Test public void popupFiltersThenSelectsOnlyVisibleDownloads() throws Exception {
		Entry installed = record("90021", "public", 20), missing = record("90022", "public", 10);
		installAtlas(installed, "1.2");
		seed(installed, missing);
		activity.setIntent(new Intent().putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true));
		host.setup();
		RecyclerView list = field("downloadsList");
		await(() -> find(list, installed.title) != null && find(list, missing.title) != null);
		openDownloadOptions();
		String status = activity.getString(R.string.workshop_filter_status);
		clickMenuItem(status);
		clickMenuItem(activity.getString(R.string.workshop_missing));
		await(() -> find(list, installed.title) == null && find(list, missing.title) != null);
		openDownloadOptions();
		View statusRow = popupRow(status);
		assertNotNull(statusRow);
		assertSame(statusRow, popupRow(activity.getString(R.string.workshop_missing)));
		clickMenuItem(activity.getString(R.string.workshop_select));
		View bar = field("selectionBar");
		assertTrue(bar.isShown());
		find(bar, activity.getString(R.string.mod_select_all)).performClick();
		assertNotNull(find(bar, activity.getString(R.string.mod_selected_count_format, 1)));
	}

	private void openDownloadOptions() throws Exception {
		find((View) field("downloadsBar"), activity.getString(R.string.workshop_manage_downloads)).performClick();
		await(() -> popupRow(activity.getString(R.string.workshop_select)) != null);
	}

	private static View popupRow(String text) {
		ArrayList<View> matches = new ArrayList<>();
		for (View window : WindowInspector.getGlobalWindowViews()) {
			window.findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT);
		}
		for (View row : matches) {
			while (row.getParent() instanceof View parent) {
				if (parent instanceof ListView) return row;
				row = parent;
			}
		}
		return null;
	}

	private static void clickMenuItem(String title) throws Exception {
		await(() -> popupRow(title) != null);
		View row = popupRow(title);
		ListView menu = (ListView) row.getParent();
		int position = menu.getPositionForView(row);
		assertTrue(menu.performItemClick(row, position, menu.getItemIdAtPosition(position)));
	}

	@Test public void workshopDeletionRequiresAnExplicitChoiceToRemoveInstalledFiles() throws Exception {
		Entry entry = record("90001", "public", 100);
		File dir = installAtlas(entry, "1.0.3");
		File manifest = new File(dir, "Atlas.json");
		seed(entry);
		host.setup();
		View list = field("searchList");
		String delete = activity.getString(R.string.workshop_delete_record_title);
		await(() -> find(list, delete) != null);
		find(list, delete).performClick();
		AlertDialog confirm = (AlertDialog) ShadowDialog.getLatestDialog();
		CheckBox checkbox = (CheckBox) find(confirm.getWindow().getDecorView(), activity.getString(R.string.workshop_delete_record_local_files, 1));
		assertFalse(checkbox.isChecked());
		confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
		await(() -> find(list, delete) == null);
		assertTrue(library.listEntries().isEmpty());
		assertTrue(manifest.isFile());
		seed(entry);
		host.pause().resume();
		await(() -> find(list, delete) != null);
		find(list, delete).performClick();
		AlertDialog remove = (AlertDialog) ShadowDialog.getLatestDialog();
		find(remove.getWindow().getDecorView(), activity.getString(R.string.workshop_delete_record_local_files, 1)).performClick();
		remove.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
		await(() -> find(list, delete) == null);
		assertTrue(library.listEntries().isEmpty());
		assertFalse(dir.exists());
	}

	@Test public void batchReinstallsCheckOneRequiredModForEachSelectedBranchBeforeStarting() throws Exception {
		seed(record("90031", "public", 30), record("90031", "public-beta", 20));
		activity.setIntent(new Intent().putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true));
		host.setup();
		RecyclerView list = field("downloadsList");
		await(() -> list.getAdapter().getItemCount() == 3 && list.findViewHolderForAdapterPosition(1) != null);
		((ViewGroup) list.findViewHolderForAdapterPosition(1).itemView).getChildAt(0).performLongClick();
		View selection = field("selectionBar");
		find(selection, activity.getString(R.string.mod_select_all)).performClick();
		find(selection, activity.getString(R.string.workshop_download_selected)).performClick();
		await(() -> ShadowDialog.getLatestDialog() instanceof AlertDialog prompt && prompt.isShowing()
			&& find(prompt.getWindow().getDecorView(), activity.getString(R.string.workshop_required_missing_title)) != null);
		AlertDialog prompt = (AlertDialog) ShadowDialog.getLatestDialog();
		String message = ((TextView) prompt.findViewById(android.R.id.message)).getText().toString();
		assertTrue(message.contains("Shared API · public\n"));
		assertTrue(message.contains("Shared API · public-beta"));
		prompt.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
		shadowOf(Looper.getMainLooper()).idle();
		assertTrue(((List<?>) field("pendingDownloadQueue")).isEmpty());
		assertTrue(((Map<?, ?>) field("downloadTasks")).isEmpty());
	}

	@Test public void filteredBulkDeletionNeverRemovesOtherBranchesOrScopes() throws Exception {
		Entry stable = record("90021", "public", 30);
		Entry beta = record("90021", "public-beta", 20);
		Entry isolated = Entry.fromJson(record("90021", "public-beta", 10).toJson().put("mods_scope", "profile:other"));
		seed(stable, beta, isolated);
		activity.setIntent(new Intent().putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true));
		host.setup();
		RecyclerView list = field("downloadsList");
		await(() -> list.getAdapter().getItemCount() == 4 && list.findViewHolderForAdapterPosition(1) != null);
		find((View) field("downloadsBar"), activity.getString(R.string.workshop_search_downloads)).performClick();
		AlertDialog search = (AlertDialog) ShadowDialog.getLatestDialog();
		((android.widget.EditText) field("searchInput")).setText("beta");
		search.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
		await(() -> list.getAdapter().getItemCount() == 3 && list.findViewHolderForAdapterPosition(1) != null);
		((ViewGroup) list.findViewHolderForAdapterPosition(1).itemView).getChildAt(0).performLongClick();
		View selection = field("selectionBar");
		assertNotNull(find(selection, activity.getString(R.string.mod_selected_count_format, 1)));
		find(selection, activity.getString(R.string.workshop_delete_selected)).performClick();
		AlertDialog confirm = (AlertDialog) ShadowDialog.getLatestDialog();
		confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
		await(() -> library.listEntries().size() == 2 && list.getAdapter().getItemCount() == 2);
		List<Entry> after = library.listEntries();
		assertTrue(stable.sameInstallation(after.get(0)));
		assertTrue(isolated.sameInstallation(after.get(1)));
	}

	@Test public void manualGridKeepsSmallPhoneActionsReachableAndVersionsDistinct() throws Exception {
		SteamWorkshopPreferences.setChoice(activity, "browse_layout", WorkshopLayouts.Layout.GRID);
		Entry installed = record("90001", "public", 1);
		installAtlas(installed, "1.0.3");
		seed(installed);
		host.setup();
		RecyclerView list = field("searchList");
		String delete = activity.getString(R.string.workshop_delete_record_title);
		await(() -> find(list, delete) != null && find(list, delete).getWidth() > 0);
		assertEquals(2, ((GridLayoutManager) list.getLayoutManager()).getSpanCount());
		View tile = list.findViewHolderForAdapterPosition(0).itemView;
		for (int label : new int[]{R.string.workshop_change_notes, R.string.workshop_delete_record_title, R.string.workshop_view_details}) {
			View control = find(tile, activity.getString(label));
			android.graphics.Rect bounds = new android.graphics.Rect();
			assertTrue(control.getGlobalVisibleRect(bounds));
			assertEquals(control.getWidth(), bounds.width());
			assertTrue(bounds.width() >= 36);
		}
		tile.performClick();
		View detail = field("detailContainer");
		await(() -> find(detail, "1.2.9") != null);
		assertNotNull(find(detail, "1.0.3"));
		assertNotNull(find(detail, activity.getString(R.string.workshop_created_label)));
		assertNotNull(find(detail, activity.getString(R.string.workshop_updated_label)));
	}

	@Test public void installedStationModCanChooseSteamWithoutAnUpdateOrChangingTheGlobalSource() throws Exception {
		Entry station = Entry.fromJson(record("90044", "public-beta", 40).toJson()
			.put("resolution_source", "spire_supply_station").put("update_status", "current"));
		installAtlas(station, "1.0");
		seed(station);
		SteamWorkshopPreferences.setSupplyStationEnabled(activity, false);
		SteamWorkshopPreferences.setDownloadBranchMode(activity, SteamWorkshopPreferences.BRANCH_MODE_PUBLIC);
		activity.setIntent(new Intent().putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true));
		host.setup();
		RecyclerView list = field("downloadsList");
		await(() -> find(list, activity.getString(R.string.workshop_version_unknown)) != null);
		((ViewGroup) list.findViewHolderForAdapterPosition(1).itemView).getChildAt(0).performClick();
		View detail = field("detailContainer");
		String choose = activity.getString(R.string.workshop_redownload_from);
		await(() -> find(detail, choose) != null && find(detail, choose).getWidth() > 0);
		View control = find(detail, choose);
		android.graphics.Rect bounds = new android.graphics.Rect();
		assertTrue(control.getGlobalVisibleRect(bounds));
		assertEquals(control.getWidth(), bounds.width());
		control.performClick();
		AlertDialog confirm = (AlertDialog) ShadowDialog.getLatestDialog();
		assertTrue(((TextView) confirm.findViewById(android.R.id.message)).getText().toString().contains("public-beta"));
		assertFalse(confirm.getButton(AlertDialog.BUTTON_NEUTRAL).isShown());
		confirm.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
		shadowOf(Looper.getMainLooper()).idle();
		List<SteamWorkshopActivity.PendingDownload> queue = field("pendingDownloadQueue");
		assertTrue(queue.isEmpty());
		control.performClick();
		confirm = (AlertDialog) ShadowDialog.getLatestDialog();
		confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
		await(() -> queue.size() == 1);
		SteamWorkshopActivity.PendingDownload request = queue.get(0);
		assertFalse(SteamWorkshopActivity.usesSupplyStation(request.selectedOption));
		assertEquals("public-beta", request.selectedOption.getBranch());
		assertFalse(request.updateExisting);
		assertTrue(station.sameInstallation(request.installation));
		assertEquals("spire_supply_station", library.listEntries().get(0).resolutionSource);
		assertFalse(SteamWorkshopPreferences.isSupplyStationEnabled(activity));
	}

	@Test public void steamUpdateKeepsItsSourceButRecordDialogCanSelectStationExplicitly() throws Exception {
		Entry installed = Entry.fromJson(record("90044", "public-beta", 40).toJson().put("resolution_source", "cm_get_item_info_manifest_id")
			.put("update_status", "available").put("installed_remote_updated_at_ms", 10_000L).put("remote_updated_at_ms", 20_000L));
		installAtlas(installed, "1.0");
		seed(installed);
		SteamWorkshopPreferences.setSupplyStationEnabled(activity, true);
		activity.setIntent(new Intent().putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true));
		host.setup();
		RecyclerView list = field("downloadsList");
		String update = activity.getString(R.string.workshop_redownload);
		await(() -> find(list, update) != null);
		find(list, update).performClick();
		List<SteamWorkshopActivity.PendingDownload> queue = field("pendingDownloadQueue");
		await(() -> queue.size() == 1);
		assertFalse(SteamWorkshopActivity.usesSupplyStation(queue.get(0).selectedOption));
		assertTrue(queue.get(0).updateExisting);
		find(list, activity.getString(R.string.workshop_updates)).performClick();
		AlertDialog info = (AlertDialog) ShadowDialog.getLatestDialog();
		info.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
		shadowOf(Looper.getMainLooper()).idle();
		AlertDialog choice = (AlertDialog) ShadowDialog.getLatestDialog();
		assertEquals(activity.getString(R.string.workshop_supply_station_source), choice.getButton(AlertDialog.BUTTON_NEUTRAL).getText());
		choice.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
		await(() -> queue.size() == 2);
		assertTrue(SteamWorkshopActivity.usesSupplyStation(queue.get(1).selectedOption));
		assertFalse(queue.get(1).updateExisting);
		assertEquals("public-beta", queue.get(1).selectedOption.getBranch());
	}

	@Test public void downloadDetailsShowAndDeleteOnlyTheBranchOpened() throws Exception {
		Entry stable = record("90044", "public", 50);
		Entry beta = record("90044", "public-beta", 40);
		installAtlas(stable, "1.0.0");
		installAtlas(beta, "2.0.1");
		seed(stable, beta);
		activity.setIntent(new Intent().putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true));
		host.setup();
		RecyclerView list = field("downloadsList");
		await(() -> list.getAdapter().getItemCount() == 3 && list.findViewHolderForAdapterPosition(2) != null);
		((ViewGroup) list.findViewHolderForAdapterPosition(2).itemView).getChildAt(0).performClick();
		View detail = field("detailContainer");
		await(() -> find(detail, "2.0.1") != null);
		assertNull(find(detail, "1.0.0"));
		find(detail, activity.getString(R.string.workshop_delete_record_title)).performClick();
		AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
		dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
		await(() -> library.listEntries().size() == 1 && find(detail, "2.0.1") == null);
		assertNull(find(detail, "1.0.0"));
		assertTrue(stable.sameInstallation(library.listEntries().get(0)));
		activity.onBackPressed();
		await(() -> list.isShown() && list.getAdapter().getItemCount() == 2);
	}

	@Test public void importFinishingAfterAScopeSwitchCannotReplaceTheCurrentRecord() throws Exception {
		Entry current = record("90011", "public", 40);
		seed(current);
		File previous = new File(activity.getFilesDir(), "instances/other/mods/workshop/public/90011");
		Files.createDirectories(previous.toPath());
		assertThrows(java.io.IOException.class, () -> library.recordInstall(item("90011", "Other", "Cards"), previous, List.of()));
		List<Entry> saved = library.listEntries();
		assertEquals(1, saved.size());
		assertTrue(current.sameInstallation(saved.get(0)));
	}

	@Test public void savedSortAndWindowApplyIndependentlyAndSelectionCannotTargetReinstalls() throws Exception {
		long now = 1710000000000L;
		Entry old = record("90011", "public", now - TimeUnit.DAYS.toMillis(31));
		Entry a = record("90012", "public", now - 1000L);
		Entry b = record("90013", "public-beta", now);
		Entry fresh = record("90012", "public", now + 1000L);
		SteamWorkshopPreferences.setChoice(activity, "downloads_sort", WorkshopDownloads.Sort.TITLE);
		SteamWorkshopPreferences.setChoice(activity, "downloads_time", SteamWorkshopCatalog.TimeWindow.THIRTY_DAYS);
		SteamWorkshopPreferences.setChoice(activity, "browse_time", SteamWorkshopCatalog.TimeWindow.ONE_WEEK);
		WorkshopDownloads downloads = new WorkshopDownloads();
		downloads.restore(activity);
		Map<String, WorkshopInstallState> states = Map.of(a.key(), WorkshopInstallState.INSTALLED, b.key(), WorkshopInstallState.MISSING, old.key(), WorkshopInstallState.MISSING);
		downloads.replace(List.of(b, a, old), states, Map.of(a.key(), WorkshopDownloads.searchText(a),
			b.key(), WorkshopDownloads.searchText(b), old.key(), WorkshopDownloads.searchText(old)));
		downloads.refresh(now);
		assertEquals(List.of(a, b), downloads.visible);
		downloads.toggleAll();
		downloads.query = "BETA";
		downloads.refresh(now);
		assertEquals(List.of(b), downloads.visible);
		assertEquals(List.of(b), new ArrayList<>(downloads.selected.values()));
		downloads.query = "fixture90012";
		downloads.refresh(now);
		assertEquals(List.of(a), downloads.visible);
		assertTrue(downloads.selected.isEmpty());
		seed(fresh, b, old);
		assertEquals(1, library.removeEntries(Map.of(a.key(), a, b.key(), b)));
		assertEquals(List.of("90012", "90011"), ids(library.listEntries()));
	}

	private Entry record(String id, String branch, long installed) throws Exception {
		String relative = "workshop/" + branch + "/" + id;
		return Entry.fromJson(new JSONObject().put("published_file_id", id).put("title", "MOD " + id)
			.put("mods_scope", "global").put("workshop_branch", branch).put("branch_mode", "manual").put("installed_at_ms", installed)
			.put("installed_root_path", new File(root, relative).getAbsolutePath()).put("installed_relative_path", relative)
			.put("imported_mod_ids", new JSONArray().put("Fixture" + id)));
	}

	private File installAtlas(Entry entry, String version) throws Exception {
		File dir = new File(entry.installedRootPath);
		Files.createDirectories(dir.toPath());
		JSONObject manifest = new JSONObject().put("id", "Atlas").put("version", version).put("pck_name", "Atlas");
		Files.write(new File(dir, "Atlas.json").toPath(), manifest.toString().getBytes(StandardCharsets.UTF_8));
		Files.write(new File(dir, "Atlas.dll").toPath(), "synthetic".getBytes(StandardCharsets.UTF_8));
		return dir;
	}

	private void seed(Entry... entries) throws Exception {
		File index = new File(activity.getFilesDir(), "workshop/library/index.json");
		Files.createDirectories(index.getParentFile().toPath());
		JSONArray data = new JSONArray();
		for (Entry entry : entries) data.put(entry.toJson());
		Files.write(index.toPath(), data.toString().getBytes(StandardCharsets.UTF_8));
	}

	private static List<String> ids(List<Entry> entries) {
		List<String> ids = new ArrayList<>();
		for (Entry entry : entries) ids.add(entry.publishedFileId);
		return ids;
	}

	private static View find(View view, String label) {
		if (view.getVisibility() != View.VISIBLE) return null;
		if (label.equals(view.getContentDescription()) || view instanceof TextView && label.contentEquals(((TextView) view).getText())) return view;
		if (view instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); i++) {
				View match = find(group.getChildAt(i), label);
				if (match != null) return match;
			}
		}
		return null;
	}

	@SuppressWarnings("unchecked") private <T> T field(String name) throws Exception {
		Field f = SteamWorkshopActivity.class.getDeclaredField(name);
		f.setAccessible(true);
		return (T) f.get(activity);
	}

	private static void await(BooleanSupplier ready) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
		while (!ready.getAsBoolean() && System.nanoTime() < deadline) {
			shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40));
			Thread.sleep(5);
		}
		assertTrue("Workshop state not reached", ready.getAsBoolean());
	}
}
