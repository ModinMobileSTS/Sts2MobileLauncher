package com.godot.game;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SubMenu;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.PopupMenu;
import androidx.core.view.OneShotPreDrawListener;
import androidx.recyclerview.widget.ConcatAdapter;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.AsyncListDiffer;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;

import com.godot.game.WorkshopDownloads.WorkshopInstallState;
import com.godot.game.steam.auth.SteamAuthStore;
import com.godot.game.steam.auth.SteamLoginCoordinator;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import top.apricityx.workshop.workshop.SpireSupplyStationClient;
import top.apricityx.workshop.workshop.DownloadFailureMessagesKt;

public class SteamWorkshopActivity extends AppCompatActivity {
	static final String EXTRA_PUBLISHED_FILE_ID = "workshop.published_file_id";
	static final String EXTRA_SHOW_DOWNLOADS = "workshop.show_downloads";
	private static final String WORKSHOP_WEB_URL = "https://steamcommunity.com/app/2868840/workshop/";
	private static final long AUTO_UPDATE_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;
	private static final int SCREEN_LIST = 0;
	private static final int SCREEN_DETAIL = 1;
	private static final int SCREEN_DOWNLOADS = 2;
	private static final int SCREEN_SETTINGS = 3;
	private static final int WORKSHOP_PAGE_SIZE = 30;
	private static final int WORKSHOP_NOTIFICATION_PERMISSION = 4302;
	private static final Pattern WORKSHOP_ID_QUERY_PATTERN = Pattern.compile("(?i)(?:id|publishedfileid)(?:=|%3d)(\\d{1,20})");
	private static final Pattern WORKSHOP_URL_NUMBER_PATTERN = Pattern.compile("\\b(\\d{5,20})\\b");

	private ExtraSettingsRepository repository;
	private SteamWorkshopCatalog catalog;
	private SteamWorkshopLibrary library;
	private WorkshopImageLoader imageLoader;
	private FrameLayout screenHost;
	private FrameLayout drawerScrim;
	private LinearLayout drawer;
	private boolean drawerOpen;
	private RecyclerView searchList;
	private MaterialButton previewNotice;
	private boolean previewTouched;
	private TextView workshopListTitle;
	private MaterialButton workshopListSearchButton;
	private WorkshopListAdapter searchAdapter;
	private LinearLayout detailContainer;
	private LinearLayout detailActions;
	private ItemActions detailButtons;
	private RecyclerView downloadsList;
	private DownloadRowsAdapter transfersAdapter;
	private DownloadRowsAdapter downloadsAdapter;
	private final WorkshopDownloads downloads = new WorkshopDownloads();
	private LinearLayout downloadsBar;
	private LinearLayout selectionBar;
	private TextView selectionCount;
	private MaterialButton downloadSelected;
	private MaterialButton deleteSelected;
	private TextView downloadsTitle;
	private int detailReturnScreen = SCREEN_LIST;
	private String detailRecordKey;
	private boolean openedFromMods;
	private long authorId;
	private long requestedAuthor;
	private String authorLabel = "";
	private BrowseReturn beforeAuthor;
	private Set<String> blockedTags = Collections.emptySet();
	private LinearLayout settingsContainer;
	private LinearLayout drawerContent;
	private TextInputEditText searchInput;
	private TextView steamStatusText;
	private TextView settingsSteamStatusText;
	private LinearLayout localNotice;
	private MaterialButton checkUpdatesButton;
	private androidx.appcompat.app.AlertDialog localActionDialog;
	private TextView settingsSummaryText;
	private TextView settingsBranchValue;
	private ProgressBar progressBar;
	private final Handler mainHandler = new Handler(Looper.getMainLooper());
	private WorkshopTransfers transfers;
	private Map<String, DownloadTask> downloadTasks = new LinkedHashMap<>();
	private final List<ActiveDownloadControl> attachedDownloads = new ArrayList<>();
	private boolean requestedTransferNotifications;
	private final ExecutorService libraryExecutor = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(() -> {
			Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
			runnable.run();
		}, "sts2-workshop-library");
		return thread;
	});
	private final java.util.concurrent.atomic.AtomicInteger libraryGeneration = new java.util.concurrent.atomic.AtomicInteger();
	private boolean libraryRefreshInFlight;
	private Runnable cancelReadiness;
	private boolean installReady;
	private Exception localFailure;
	private volatile int localSession;
	private boolean resumed;
	private WorkshopLibrarySnapshot librarySnapshot = new WorkshopLibrarySnapshot();
	private volatile boolean libraryReady;
	private int currentPage = 1;
	private String currentQuery = "";
	private SteamWorkshopCatalog.SearchResult lastSearchResult;
	private SteamWorkshopCatalog.Detail lastDetailResult;
	private SteamWorkshopCatalog.SortOption currentSortOption = SteamWorkshopCatalog.SortOption.MOST_POPULAR;
	private SteamWorkshopCatalog.TimeWindow currentTimeWindow = SteamWorkshopCatalog.TimeWindow.ONE_WEEK;
	private boolean showingSubscriptions;
	private volatile int listGeneration;
	private volatile int detailGeneration;
	private SteamWorkshopCatalog.Item pendingDetail;
	private boolean resumePublicPage;
	private SteamWorkshopCatalog.SortOption requestedSort;
	private SteamWorkshopCatalog.TimeWindow requestedWindow;
	private boolean loadingFirstPage;
	private boolean operationShowsSpinner;
	private SteamAuthStore.AuthSnapshot steamStatus;
	private int accountGeneration;
	private boolean accountReadInFlight;
	private MaterialButton verifySteamButton;
	private SteamAuthStore.AuthSnapshot verifyingLogin;
	private boolean reloadSubscriptions;
	private String subscriptionsAccountKey = "";
	private String observedSteamAccountKey = "";
	private ArrayList<PendingDownload> pendingDownloadQueue = new ArrayList<>();
	static final ExecutorService MOD_IMPORT_EXECUTOR = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "sts2-workshop-mod-import"));
	private PendingDownload choosingBranch;
	private androidx.appcompat.app.AlertDialog modImportDialog;
	private boolean busy;
	private boolean loadingMoreResults;
	private boolean hasMoreResults = true;
	private boolean autoUpdateCheckStarted;
	private boolean libraryVisible;
	private boolean downloadUiRefreshScheduled;
	private boolean branchDialogActive;
	private volatile boolean destroyed;
	private final Runnable downloadUiFrame = () -> {
		downloadUiRefreshScheduled = false;
		if (libraryReady && !isUiUnavailable()) refreshDownloadUi();
	};

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		destroyed = false;
		ExtraSettingsUi.applyPhonePortraitTabletFreeOrientation(this);
		SystemBarInsetsHelper.enableEdgeToEdge(this);
		repository = new ExtraSettingsRepository(this);
		// The public catalog has no dependency on the MOD store or the selected profile.
		catalog = new SteamWorkshopCatalog(this);
		imageLoader = new WorkshopImageLoader(this);
		currentSortOption = SteamWorkshopPreferences.choice(this, "browse_sort", currentSortOption);
		currentTimeWindow = SteamWorkshopPreferences.choice(this, "browse_time", currentTimeWindow);
		blockedTags = SteamWorkshopPreferences.blockedTags(this);
		downloads.restore(this);
		setContentView(buildContent());
		if (savedInstanceState != null) {
			downloads.query = savedInstanceState.getString("downloads_query", "");
			downloads.filter = (WorkshopDownloads.Filter) savedInstanceState.getSerializable("downloads_filter");
			if (downloads.filter == null) downloads.filter = WorkshopDownloads.Filter.ALL;
			authorId = savedInstanceState.getLong("author_id");
			authorLabel = savedInstanceState.getString("author_label", "");
			currentQuery = savedInstanceState.getString("public_query", "");
			if (savedInstanceState.getBoolean(EXTRA_SHOW_DOWNLOADS)) showDownloads();
			String itemId = savedInstanceState.getString(EXTRA_PUBLISHED_FILE_ID);
			if (isValidWorkshopPublishedFileId(itemId)) {
				openedFromMods = savedInstanceState.getBoolean("from_mods");
				detailRecordKey = savedInstanceState.getString("detail_record");
				pendingDetail = workshopItemShell(itemId);
			}
		} else {
			routeWorkshopIntent(getIntent());
		}
		if (!openedFromMods) requestFirstPage(currentQuery, false);
		SteamWorkshopRouteWarmup.INSTANCE.start(getApplicationContext());
	}

	@Override protected void onSaveInstanceState(Bundle out) {
		super.onSaveInstanceState(out);
		out.putString("downloads_query", downloads.query);
		out.putSerializable("downloads_filter", downloads.filter);
		boolean inDetail = Integer.valueOf(SCREEN_DETAIL).equals(screenHost.getTag());
		out.putBoolean(EXTRA_SHOW_DOWNLOADS, libraryVisible || inDetail && detailReturnScreen == SCREEN_DOWNLOADS);
		if (!showingSubscriptions) {
			out.putString("public_query", currentQuery);
			out.putLong("author_id", authorId);
			out.putString("author_label", authorLabel);
			if (inDetail && detailContainer.getTag() instanceof SteamWorkshopCatalog.Item item) {
				out.putString(EXTRA_PUBLISHED_FILE_ID, item.getPublishedFileId());
				out.putBoolean("from_mods", openedFromMods);
				out.putString("detail_record", detailRecordKey);
			}
		}
	}

	@Override protected void onNewIntent(Intent intent) {
		super.onNewIntent(intent);
		setIntent(intent);
		routeWorkshopIntent(intent);
	}

	private void routeWorkshopIntent(Intent intent) {
		if (intent == null) return;
		if (drawerOpen) toggleDrawer(false);
		if (intent.getBooleanExtra(EXTRA_SHOW_DOWNLOADS, false)) {
			if (openedFromMods) requestFirstPage("", false);
			openedFromMods = false;
			intent.removeExtra(EXTRA_SHOW_DOWNLOADS);
			showDownloads();
		} else {
			String id = intent.getStringExtra(EXTRA_PUBLISHED_FILE_ID);
			if (isValidWorkshopPublishedFileId(id)) {
				openedFromMods = true;
				detailRecordKey = null;
				intent.removeExtra(EXTRA_PUBLISHED_FILE_ID);
				if (resumed) openWorkshopItemById(id);
				else pendingDetail = workshopItemShell(id);
			}
		}
	}

	@Override
	protected void onResume() {
		super.onResume();
		resumed = true;
		refreshSteamAccount();
		checkLocalReadiness();
		if (resumePublicPage) {
			resumePublicPage = false;
			requestFirstPage(currentQuery, false);
		} else if (!showingSubscriptions && lastSearchResult != null) {
			searchList.post(this::maybeLoadMoreSearchResults);
		}
		if (pendingDetail != null) {
			SteamWorkshopCatalog.Item item = pendingDetail;
			pendingDetail = null;
			showItemDetails(item);
		}
	}

	@Override
	protected void onPause() {
		resumed = false;
		if (!showingSubscriptions && (loadingFirstPage || loadingMoreResults)) {
			listGeneration++;
			resumePublicPage = loadingFirstPage && lastSearchResult == null;
			if (lastSearchResult != null) {
				if (previewNotice.getVisibility() == View.VISIBLE) offerPreviewRefresh();
				searchAdapter.notifyDataSetChanged(); // Rebind retained controls to the new generation.
			}
			loadingFirstPage = false;
			loadingMoreResults = false;
			updateLoadMoreView();
			updateTopSpinner();
		}
		if (pendingDetail != null) detailGeneration++;
		invalidateLocalSession();
		invalidateSteamStatus();
		refreshLocalControls();
		super.onPause();
	}

	private void invalidateLocalSession() {
		localSession++;
		installReady = false;
		libraryReady = false;
		autoUpdateCheckStarted = false;
		libraryGeneration.incrementAndGet();
		if (localActionDialog != null) {
			localActionDialog.dismiss();
			localActionDialog = null;
		}
		if (choosingBranch != null) {
			pendingDownloadQueue.add(0, choosingBranch);
			choosingBranch = null;
		}
		branchDialogActive = false;
		downloadTasks.values().removeIf(task -> !task.downloadStarted);
		detachTransfers();
	}

	private void checkLocalReadiness() {
		if (!resumed || installReady || isUiUnavailable() || cancelReadiness != null || localFailure != null) return;
		cancelReadiness = ModInstallReadiness.run(this, repository::ensureAppDirectories,
			() -> showLocalNotice(getString(R.string.mod_install_waiting), false), () -> {
				cancelReadiness = null;
				installReady = true;
				showLocalNotice(null, false);
				if (library == null) {
					library = new SteamWorkshopLibrary(this);
					SteamWorkshopDownloadCleaner.maybeRunDailyCleanup(this);
				}
				requestLibraryRefresh();
			}, this::localReadFailed);
	}

	private void localReadFailed(Exception failure) {
		cancelReadiness = null;
		invalidateLocalSession();
		localFailure = failure;
		showLocalNotice(getString(R.string.error_operation_failed) + ": " + emptyToFallback(failure.getMessage(), failure.toString()), true);
		refreshLocalControls();
	}

	// Contention and failures only affect local controls, never replace the catalog or trap Back.
	private void showLocalNotice(String message, boolean failed) {
		localNotice.removeAllViews();
		localNotice.setVisibility(message == null ? View.GONE : View.VISIBLE);
		if (message == null) return;
		TextView status = ExtraSettingsUi.body(this, message);
		status.setMaxLines(3);
		status.setEllipsize(TextUtils.TruncateAt.END);
		status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
		localNotice.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		if (failed) {
			MaterialButton retry = ExtraSettingsUi.tonalButton(this, R.string.mod_install_retry, R.drawable.ic_sync_24);
			retry.setOnClickListener(v -> {
				if (!resumed || localFailure == null) return;
				localFailure = null;
				showLocalNotice(null, false);
				checkLocalReadiness();
			});
			localNotice.addView(retry);
			MaterialButton back = ExtraSettingsUi.outlineButton(this, R.string.mod_install_back, 0);
			back.setOnClickListener(v -> finish());
			localNotice.addView(back);
		}
	}

	private void requestLibraryRefresh() {
		if (!installReady || isUiUnavailable()) return;
		libraryGeneration.incrementAndGet();
		if (!libraryRefreshInFlight) startLibraryRefresh();
	}

	private void startLibraryRefresh() {
		int generation = libraryGeneration.get();
		libraryRefreshInFlight = true;
		libraryExecutor.execute(() -> {
			try {
				WorkshopLibrarySnapshot snapshot = readLibrarySnapshot(generation);
				runOnUiThreadIfActive(() -> finishLibraryRefresh(generation, snapshot, null));
			} catch (Exception exception) {
				runOnUiThreadIfActive(() -> finishLibraryRefresh(generation, null, exception));
			}
		});
	}

	private WorkshopLibrarySnapshot readLibrarySnapshot(int generation) {
		if (generation != libraryGeneration.get()) return null;
		WorkshopLibrarySnapshot snapshot = new WorkshopLibrarySnapshot();
		snapshot.currentScope = library.getCurrentScope();
		if (generation != libraryGeneration.get()) return null;
		snapshot.entries = library.listEntries();
		if (generation != libraryGeneration.get()) return null;
		snapshot.automaticBranch = inferAutomaticWorkshopBranch();
		for (SteamWorkshopLibrary.Entry entry : snapshot.entries) {
			if (generation != libraryGeneration.get()) return null;
			snapshot.oldestCheckAtMs = Math.min(snapshot.oldestCheckAtMs, entry.lastCheckedAtMs);
			List<ExtraSettingsRepository.ModEntry> installed = findInstalledModsForWorkshop(entry, snapshot.currentScope);
			snapshot.byKey.put(entry.key(), entry);
			SteamWorkshopLibrary.Entry previous = snapshot.byId.get(entry.publishedFileId);
			// The catalog has no branch. Prefer a usable install over a newer missing record.
			if (previous == null || (snapshot.installedMods(previous).isEmpty() && (!installed.isEmpty()
				|| snapshot.currentScope.key.equals(entry.scopeKey) && !snapshot.currentScope.key.equals(previous.scopeKey)))) {
				snapshot.byId.put(entry.publishedFileId, entry);
			}
			snapshot.installed.put(entry.key(), installed);
			snapshot.searchText.put(entry.key(), WorkshopDownloads.searchText(entry));
			snapshot.installStates.put(entry.key(), resolveInstallState(entry, installed, snapshot.currentScope));
		}
		return snapshot;
	}

	private void finishLibraryRefresh(int generation, WorkshopLibrarySnapshot snapshot, Exception error) {
		libraryRefreshInFlight = false;
		if (!installReady) return;
		if (generation != libraryGeneration.get()) {
			startLibraryRefresh(); // A resume or mutation superseded this scan. Run only the latest.
			return;
		}
		if (error != null) {
			localReadFailed(error);
			return;
		}
		if (librarySnapshot.currentScope != null && !sameScope(librarySnapshot.currentScope, snapshot.currentScope)) {
			downloads.endSelection();
			autoUpdateCheckStarted = false;
		}
		librarySnapshot = snapshot;
		downloads.replace(snapshot.entries, snapshot.installStates, snapshot.searchText);
		libraryReady = true;
		transfers = WorkshopTransfers.get(this);
		downloadTasks = transfers.tasks;
		pendingDownloadQueue = transfers.queue;
		transfers.attach(this, snapshot.currentScope);
		refreshLocalControls();
		maybeAutoCheckTrackedUpdates();
	}

	private void refreshLocalControls() {
		checkUpdatesButton.setEnabled(libraryReady);
		if (!libraryReady) {
			downloads.endSelection();
			transfersAdapter.submitRows(null);
			downloadsAdapter.submitRows(null); // Drop the previous scope, including any pending diff.
		}
		if (libraryVisible) renderDownloads();
		if (Integer.valueOf(SCREEN_DETAIL).equals(screenHost.getTag()) && lastDetailResult != null) {
			refreshDetailActions(lastDetailResult.getItem());
		}
		refreshDownloadUi();
		if (Integer.valueOf(SCREEN_SETTINGS).equals(screenHost.getTag())) {
			refreshSettingsSummary();
			settingsBranchValue.setText(workshopDownloadBranchSettingLabel());
		}
	}

	private boolean localSessionReady(int session) {
		return libraryReady && session == localSession && !isUiUnavailable();
	}

	static boolean sameScope(SteamWorkshopLibrary.Scope first, SteamWorkshopLibrary.Scope second) {
		return first.key.equals(second.key) && first.rootDir.equals(second.rootDir);
	}

	private void requireLocalSession(int session) throws InterruptedIOException {
		if (!localSessionReady(session)) throw new InterruptedIOException("Workshop session changed");
	}

	// For rendering rows, never proof that files still exist for an action.
	private static final class WorkshopLibrarySnapshot {
		List<SteamWorkshopLibrary.Entry> entries = Collections.emptyList();
		SteamWorkshopLibrary.Scope currentScope;
		String automaticBranch = "";
		long oldestCheckAtMs = Long.MAX_VALUE;
		final Map<String, SteamWorkshopLibrary.Entry> byId = new LinkedHashMap<>();
		final Map<String, SteamWorkshopLibrary.Entry> byKey = new HashMap<>();
		final Map<String, List<ExtraSettingsRepository.ModEntry>> installed = new LinkedHashMap<>();
		final Map<String, WorkshopInstallState> installStates = new LinkedHashMap<>();
		final Map<String, String> searchText = new LinkedHashMap<>();
		List<ExtraSettingsRepository.ModEntry> installedMods(SteamWorkshopLibrary.Entry entry) {
			return entry == null ? Collections.emptyList() : installed.getOrDefault(entry.key(), Collections.emptyList());
		}
		WorkshopInstallState installState(SteamWorkshopLibrary.Entry entry) {
			return entry == null ? WorkshopInstallState.UNRESOLVED : installStates.getOrDefault(entry.key(), WorkshopInstallState.UNRESOLVED);
		}
	}

	private WorkshopInstallState resolveInstallState(SteamWorkshopLibrary.Entry entry, List<ExtraSettingsRepository.ModEntry> installed, SteamWorkshopLibrary.Scope currentScope) {
		if (entry == null || currentScope == null) return WorkshopInstallState.UNRESOLVED;
		if (!entryBelongsToScope(entry, currentScope)) return WorkshopInstallState.OTHER_SCOPE;
		File installRoot = resolveInstallRoot(entry, currentScope);
		if (installed != null && !installed.isEmpty()) return WorkshopInstallState.INSTALLED;
		if (installRoot == null || !isValidWorkshopPublishedFileId(entry.publishedFileId) || !installRoot.getName().equals(entry.publishedFileId)
			|| !installRoot.equals(firstInstalledRoot(entry.installedRootPath)) || entry.installedRootPath.contains("\n")) return WorkshopInstallState.UNRESOLVED;
		try {
			int mode = ModInstallStore.modeNoFollow(installRoot);
			if (mode == 0) return WorkshopInstallState.MISSING;
			if (!android.system.OsConstants.S_ISDIR(mode)) return WorkshopInstallState.UNRESOLVED;
			String[] children = installRoot.list();
			if (children == null) return WorkshopInstallState.UNRESOLVED;
			return children.length == 0 ? WorkshopInstallState.MISSING : WorkshopInstallState.INVALID_MANIFEST;
		} catch (IOException inaccessible) {
			return WorkshopInstallState.UNRESOLVED;
		}
	}

	@Override
	protected void onDestroy() {
		destroyed = true;
		if (cancelReadiness != null) cancelReadiness.run();
		detachTransfers();
		listGeneration++;
		libraryGeneration.incrementAndGet();
		libraryExecutor.shutdown(); // Don't interrupt an index migration already in progress.
		mainHandler.removeCallbacksAndMessages(null);
		if (imageLoader != null) {
			imageLoader.shutdown();
		}
		screenHost.removeCallbacks(downloadUiFrame);
		attachedDownloads.clear();
		super.onDestroy();
	}

	@Override
	public void onBackPressed() {
		if (drawerOpen) {
			toggleDrawer(false);
			return;
		}
		Object tag = screenHost == null ? null : screenHost.getTag();
		if (libraryVisible && downloads.selecting) {
			downloads.endSelection();
			renderDownloads();
			return;
		}
		if (Integer.valueOf(SCREEN_DETAIL).equals(tag) && detailReturnScreen == SCREEN_DOWNLOADS) {
			showDownloads();
			return;
		}
		if (Integer.valueOf(SCREEN_DETAIL).equals(tag) && openedFromMods) {
			finish();
			return;
		}
		if (Integer.valueOf(SCREEN_LIST).equals(tag) && authorId != 0) {
			returnFromAuthor();
			return;
		}
		if (tag instanceof Integer && ((Integer) tag) != SCREEN_LIST) {
			showScreen(SCREEN_LIST);
			return;
		}
		super.onBackPressed();
	}

	private View buildContent() {
		FrameLayout root = new FrameLayout(this);
		root.setBackgroundColor(ExtraSettingsUi.COLOR_BACKGROUND);

		screenHost = new FrameLayout(this);
		LinearLayout page = ExtraSettingsUi.vertical(this);
		root.addView(page, matchParams());
		page.addView(screenHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
		localNotice = ExtraSettingsUi.horizontal(this);
		localNotice.setGravity(Gravity.CENTER_VERTICAL);
		int padding = ExtraSettingsUi.dp(this, 12);
		localNotice.setPadding(padding, padding, padding, padding);
		SystemBarInsetsHelper.applySystemBarPadding(localNotice, false, true, true, true);
		localNotice.setVisibility(View.GONE);
		page.addView(localNotice);
		screenHost.addView(buildListScreen(), matchParams());
		screenHost.addView(buildDetailScreen(), matchParams());
		screenHost.addView(buildDownloadsScreen(), matchParams());
		screenHost.addView(buildSettingsScreen(), matchParams());
		showScreen(SCREEN_LIST);

		drawerScrim = new FrameLayout(this);
		drawerScrim.setBackgroundColor(Color.argb(150, 0, 0, 0));
		drawerScrim.setAlpha(0f);
		drawerScrim.setVisibility(View.GONE);
		drawerScrim.setOnClickListener(v -> toggleDrawer(false));
		root.addView(drawerScrim, matchParams());

		drawer = buildDrawer();
		int drawerWidth = Math.min(ExtraSettingsUi.dp(this, 320), getResources().getDisplayMetrics().widthPixels - ExtraSettingsUi.dp(this, 28));
		FrameLayout.LayoutParams drawerParams = new FrameLayout.LayoutParams(drawerWidth, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START);
		root.addView(drawer, drawerParams);
		drawer.setTranslationX(-drawerWidth);
		return root;
	}

	private View buildListScreen() {
		LinearLayout screen = ExtraSettingsUi.vertical(this);
		screen.setBackgroundColor(ExtraSettingsUi.COLOR_BACKGROUND);
		screen.addView(buildAppBar(false, R.string.workshop_title, () -> toggleDrawer(true), true));
		progressBar = new ProgressBar(this);
		progressBar.setIndeterminate(true);
		progressBar.setVisibility(View.GONE);
		LinearLayout progressWrap = ExtraSettingsUi.horizontal(this);
		progressWrap.setGravity(Gravity.CENTER);
		progressWrap.addView(progressBar, new LinearLayout.LayoutParams(ExtraSettingsUi.dp(this, 36), ExtraSettingsUi.dp(this, 36)));
		screen.addView(progressWrap, fullWidthTopMargin(8));
		previewNotice = ExtraSettingsUi.textButton(this, "", R.drawable.ic_sync_24);
		previewNotice.setMinHeight(ExtraSettingsUi.dp(this, 48));
		previewNotice.setVisibility(View.GONE);
		progressWrap.addView(previewNotice);
		searchList = new RecyclerView(this);
		searchList.setItemAnimator(null);
		searchList.setClipToPadding(false);
		int padding = ExtraSettingsUi.pageHorizontalPadding(this);
		searchList.setPadding(padding, ExtraSettingsUi.dp(this, 16), padding, ExtraSettingsUi.dp(this, 32));
		SystemBarInsetsHelper.applySystemBarPadding(searchList, false, true, true, true);
		searchAdapter = new WorkshopListAdapter();
		searchList.setAdapter(searchAdapter);
		configureGrid(searchList, "browse");
		searchList.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
			@Override public boolean onInterceptTouchEvent(RecyclerView view, MotionEvent event) {
				if (event.getActionMasked() == MotionEvent.ACTION_DOWN) previewTouched = true;
				return false;
			}
		});
		searchList.addOnScrollListener(new RecyclerView.OnScrollListener() {
			@Override public void onScrolled(RecyclerView view, int dx, int dy) { maybeLoadMoreSearchResults(); }
		});
		screen.addView(searchList, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
		return screen;
	}

	private View buildDetailScreen() {
		LinearLayout screen = ExtraSettingsUi.vertical(this);
		screen.setBackgroundColor(ExtraSettingsUi.COLOR_BACKGROUND);
		screen.addView(buildAppBar(true, R.string.workshop_detail_title, this::onBackPressed, false));
		ScrollView scroll = contentScrollView();
		detailContainer = contentRoot();
		scroll.addView(detailContainer, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		screen.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
		return screen;
	}

	private View buildDownloadsScreen() {
		LinearLayout screen = ExtraSettingsUi.vertical(this);
		screen.setBackgroundColor(ExtraSettingsUi.COLOR_BACKGROUND);
		screen.addView(buildAppBar(true, R.string.workshop_downloads_title, this::onBackPressed, false));
		downloadsList = new RecyclerView(this);
		downloadsList.setItemAnimator(null);
		downloadsList.setClipToPadding(false);
		int padding = ExtraSettingsUi.pageHorizontalPadding(this);
		downloadsList.setPadding(padding, ExtraSettingsUi.dp(this, 16), padding, ExtraSettingsUi.dp(this, 32));
		SystemBarInsetsHelper.applySystemBarPadding(downloadsList, false, true, true, true);
		// Queue changes must not resubmit the installed library. Grid spans use our shared row types.
		transfersAdapter = new DownloadRowsAdapter();
		downloadsAdapter = new DownloadRowsAdapter();
		downloadsList.setAdapter(new ConcatAdapter(new ConcatAdapter.Config.Builder()
			.setIsolateViewTypes(false).build(), transfersAdapter, downloadsAdapter));
		configureGrid(downloadsList, "downloads");
		screen.addView(downloadsList, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
		return screen;
	}

	private void configureGrid(RecyclerView list, String surface) {
		GridLayoutManager grid = new GridLayoutManager(this, gridColumns(list, surface));
		grid.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
			@Override public int getSpanSize(int position) {
				int type = list.getAdapter().getItemViewType(position);
				boolean card = list == searchList ? type == WorkshopListAdapter.ITEM || type == WorkshopListAdapter.TILE
					: type == DownloadRow.TYPE_ENTRY || type == DownloadRow.TYPE_ACTIVE;
				return card ? 1 : grid.getSpanCount();
			}
		});
		list.setLayoutManager(grid);
		list.addItemDecoration(new RecyclerView.ItemDecoration() {
			@Override public void getItemOffsets(android.graphics.Rect out, View child, RecyclerView parent, RecyclerView.State state) {
				if (grid.getSpanCount() > 1) out.left = out.right = ExtraSettingsUi.dp(parent.getContext(), 4);
			}
		});
		list.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
			if (r - l != oldR - oldL) list.post(() -> updateGrid(list, surface));
		});
	}

	private int gridColumns(RecyclerView list, String surface) {
		int width = list.getWidth() > 0 ? list.getWidth() : ExtraSettingsUi.dp(this, getResources().getConfiguration().screenWidthDp);
		return WorkshopLayouts.columns(this, width - list.getPaddingLeft() - list.getPaddingRight(), surface);
	}

	private void updateGrid(RecyclerView list, String surface) {
		GridLayoutManager grid = (GridLayoutManager) list.getLayoutManager();
		int columns = gridColumns(list, surface);
		if (columns == grid.getSpanCount()) return;
		grid.setSpanCount(columns);
		list.invalidateItemDecorations();
		list.getAdapter().notifyDataSetChanged();
	}

	private boolean tiled(RecyclerView list) {
		return ((GridLayoutManager) list.getLayoutManager()).getSpanCount() > 1;
	}

	private View buildSettingsScreen() {
		LinearLayout screen = ExtraSettingsUi.vertical(this);
		screen.setBackgroundColor(ExtraSettingsUi.COLOR_BACKGROUND);
		screen.addView(buildAppBar(true, R.string.workshop_settings_title, () -> showScreen(SCREEN_LIST), false));
		ScrollView scroll = contentScrollView();
		settingsContainer = contentRoot();
		scroll.addView(settingsContainer, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		screen.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
		return screen;
	}

	private View buildAppBar(boolean backMode, int titleRes, Runnable navigation, boolean showSearch) {
		FrameLayout bar = new FrameLayout(this);
		bar.setBackgroundColor(ExtraSettingsUi.COLOR_SURFACE_CONTAINER);
		bar.setPadding(ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 8));
		bar.setMinimumHeight(ExtraSettingsUi.dp(this, 64));
		SystemBarInsetsHelper.applySystemBarPadding(bar, true, true, false, true);

		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		FrameLayout.LayoutParams rowParams = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ExtraSettingsUi.dp(this, 56), Gravity.CENTER_VERTICAL);
		bar.addView(row, rowParams);

		MaterialButton nav = ExtraSettingsUi.iconButton(this, backMode ? R.drawable.ic_arrow_forward_24 : R.drawable.ic_list_24);
		if (backMode) {
			nav.setRotation(180f);
		}
		nav.setContentDescription(getString(backMode ? android.R.string.cancel : R.string.workshop_menu));
		nav.setOnClickListener(v -> navigation.run());
		row.addView(nav);

		if (showSearch) {
			MaterialButton search = ExtraSettingsUi.iconButton(this, R.drawable.ic_search_24);
			search.setContentDescription(getString(R.string.workshop_search));
			search.setOnClickListener(v -> showSearchDialog());
			row.addView(search);
			workshopListSearchButton = search;
		}

		TextView title = ExtraSettingsUi.text(this, getString(titleRes), 18, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		title.setSingleLine(true);
		title.setEllipsize(TextUtils.TruncateAt.END);
		LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		titleParams.setMarginStart(ExtraSettingsUi.dp(this, 8));
		row.addView(title, titleParams);
		if (!backMode) workshopListTitle = title;

		if (!backMode) {
			MaterialButton downloads = ExtraSettingsUi.iconButton(this, R.drawable.ic_download_24);
			downloads.setContentDescription(getString(R.string.workshop_downloads_title));
			downloads.setOnClickListener(v -> showDownloads());
			row.addView(downloads);
			MaterialButton settings = ExtraSettingsUi.iconButton(this, R.drawable.ic_settings_24);
			settings.setContentDescription(getString(R.string.workshop_settings_title));
			settings.setOnClickListener(v -> showSettings());
			row.addView(settings);
		} else if (titleRes == R.string.workshop_downloads_title) {
			downloadsTitle = title;
			downloadsBar = row;
			selectionBar = buildSelectionBar();
			selectionBar.setVisibility(View.GONE);
			bar.addView(selectionBar, new FrameLayout.LayoutParams(rowParams));
			MaterialButton search = libraryIconButton(R.drawable.ic_search_24, R.string.workshop_search_downloads);
			search.setOnClickListener(v -> showSearchDialog());
			row.addView(search);
			MaterialButton refresh = ExtraSettingsUi.iconButton(this, R.drawable.ic_sync_24);
			checkUpdatesButton = refresh;
			refresh.setEnabled(libraryReady);
			refresh.setContentDescription(getString(R.string.workshop_check_updates));
			refresh.setOnClickListener(v -> checkTrackedUpdates());
			row.addView(refresh);
			MaterialButton options = libraryIconButton(R.drawable.ic_tune_24, R.string.workshop_manage_downloads);
			options.setOnClickListener(this::showDownloadOptions);
			row.addView(options);
		} else if (titleRes == R.string.workshop_detail_title) {
			MaterialButton web = ExtraSettingsUi.iconButton(this, R.drawable.ic_open_in_new_24);
			web.setContentDescription(getString(R.string.workshop_open_item));
			web.setOnClickListener(v -> {
				Object tag = detailContainer == null ? null : detailContainer.getTag();
				if (tag instanceof SteamWorkshopCatalog.Item) {
					openUrl(itemUrl((SteamWorkshopCatalog.Item) tag));
				}
			});
			row.addView(web);
		}
		return bar;
	}

	private LinearLayout buildDrawer() {
		LinearLayout content = ExtraSettingsUi.vertical(this);
		content.setPadding(ExtraSettingsUi.dp(this, 12), ExtraSettingsUi.dp(this, 24), ExtraSettingsUi.dp(this, 12), ExtraSettingsUi.dp(this, 24));
		SystemBarInsetsHelper.applySystemBarPadding(content, true, false, true, false);
		GradientDrawable background = new GradientDrawable();
		background.setColor(ExtraSettingsUi.COLOR_SURFACE_CONTAINER);
		float radius = ExtraSettingsUi.dp(this, 28);
		background.setCornerRadii(new float[] { 0, 0, radius, radius, radius, radius, 0, 0 });
		content.setBackground(background);
		content.addView(buildDrawerHeader());
		ScrollView scrollView = new ScrollView(this);
		scrollView.setFillViewport(false);
		scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
		drawerContent = ExtraSettingsUi.vertical(this);
		scrollView.addView(drawerContent, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		content.addView(scrollView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
		rebuildDrawerContent();
		return content;
	}

	private View buildDrawerHeader() {
		LinearLayout header = ExtraSettingsUi.vertical(this);
		header.setPadding(ExtraSettingsUi.dp(this, 10), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 10), ExtraSettingsUi.dp(this, 14));
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.addView(ExtraSettingsUi.iconCircle(this, R.drawable.ic_steam_24, ExtraSettingsUi.COLOR_PRIMARY_CONTAINER, ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER));
		LinearLayout texts = ExtraSettingsUi.vertical(this);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 14));
		row.addView(texts, textParams);
		texts.addView(ExtraSettingsUi.text(this, getString(R.string.workshop_title), 17, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD));
		steamStatusText = ExtraSettingsUi.caption(this, "");
		texts.addView(steamStatusText);
		row.addView(ExtraSettingsUi.icon(this, R.drawable.ic_open_in_new_24, ExtraSettingsUi.COLOR_PRIMARY, 20));
		row.setOnClickListener(v -> {
			toggleDrawer(false);
			openSteamAccount();
		});
		ExtraSettingsUi.applyRipple(row);
		header.addView(row);
		View divider = ExtraSettingsUi.divider(this);
		LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ExtraSettingsUi.dp(this, 1));
		dividerParams.topMargin = ExtraSettingsUi.dp(this, 16);
		header.addView(divider, dividerParams);
		return header;
	}

	private void showScreen(int screen) {
		if (screenHost == null) {
			return;
		}
		if (screen != SCREEN_DETAIL) {
			detailGeneration++;
			pendingDetail = null;
			detailRecordKey = null;
		}
		if (screen == SCREEN_DETAIL && !Integer.valueOf(SCREEN_DETAIL).equals(screenHost.getTag())) {
			detailReturnScreen = libraryVisible ? SCREEN_DOWNLOADS : SCREEN_LIST;
		}
		if (screen != SCREEN_DOWNLOADS) downloads.endSelection();
		libraryVisible = screen == SCREEN_DOWNLOADS;
		for (int i = 0; i < screenHost.getChildCount(); i++) {
			screenHost.getChildAt(i).setVisibility(i == screen ? View.VISIBLE : View.GONE);
		}
		screenHost.setTag(screen);
		refreshFilterLabels();
		if (screen == SCREEN_LIST && lastSearchResult != null) searchList.post(this::maybeLoadMoreSearchResults);
		if (screen == SCREEN_LIST || screen == SCREEN_DOWNLOADS) refreshDownloadUi();
	}

	private void toggleDrawer(boolean open) {
		if (open) refreshSteamAccount();
		if (drawer == null || drawerScrim == null) {
			return;
		}
		drawerOpen = open;
		if (open) {
			drawerScrim.setVisibility(View.VISIBLE);
			drawerScrim.animate().alpha(1f).setDuration(180).start();
			drawer.animate().translationX(0f).setDuration(220).start();
		} else {
			drawerScrim.animate().alpha(0f).setDuration(180).withEndAction(() -> {
				if (!drawerOpen) drawerScrim.setVisibility(View.GONE);
			}).start();
			drawer.animate().translationX(-drawer.getWidth()).setDuration(220).start();
		}
	}

	private void openSteamAccount() {
		startActivity(new Intent(this, SteamAccountActivity.class).putExtra(SteamAccountActivity.EXTRA_ACCOUNT_IF_NEEDED, true));
	}

	private void refreshSteamStatus() {
		boolean saved = steamStatus != null && steamStatus.canVerify();
		boolean checking = verifyingLogin != null && verifyingLogin.sameLogin(steamStatus);
		if (steamStatusText != null) {
			String badge = steamStatus == null ? "" : steamStatus.statusLabel(this);
			steamStatusText.setText(saved ? getString(R.string.steam_health_account_badge, steamStatus.accountName, badge) : badge);
		}
		if (settingsSteamStatusText != null) {
			String detail = steamStatus == null ? "" : checking ? getString(R.string.steam_status_verifying) : steamStatus.statusDetail(this);
			settingsSteamStatusText.setText(saved
				? getString(R.string.workshop_steam_logged_in, steamStatus.accountName, emptyToDash(steamStatus.steamId64)) + "\n" + detail
				: steamStatus != null && !steamStatus.storageUnavailable ? getString(R.string.workshop_steam_not_logged_in) : detail);
		}
		if (verifySteamButton != null) {
			verifySteamButton.setVisibility(saved ? View.VISIBLE : View.GONE);
			verifySteamButton.setEnabled(saved && !checking);
		}
	}

	private void verifySteamAccount() {
		if (!resumed || isUiUnavailable() || steamStatus == null || !steamStatus.canVerify() || verifyingLogin != null) return;
		SteamAuthStore.AuthSnapshot expected = steamStatus;
		if (!expected.isCurrentLogin()) {
			invalidateSteamStatus();
			refreshSteamAccount();
			return;
		}
		verifyingLogin = expected;
		refreshSteamStatus();
		startWorkshopBackgroundThread("sts2-workshop-verify", () -> {
			try {
				SteamLoginCoordinator.verifyRefreshToken(getApplicationContext(), expected);
			} catch (Exception ignored) {
				// Render only the current account's localized status, never a transport error.
			}
			SteamAuthStore.AuthSnapshot checked = SteamAuthStore.readSnapshot(this);
			runOnUiThreadIfActive(() -> {
				if (verifyingLogin != expected) return;
				verifyingLogin = null;
				if (!resumed) return;
				accountGeneration++; // Supersede any older local read still queued on the main looper.
				applySteamStatus(checked);
			});
		});
	}

	private void refreshSettingsSummary() {
		if (settingsSummaryText != null) {
			settingsSummaryText.setText(getString(
				R.string.workshop_settings_summary,
				SteamWorkshopPreferences.getDownloadGroup(this),
				workshopDownloadBranchSettingLabel(),
				SteamWorkshopPreferences.getConcurrentChunks(this),
				SteamWorkshopPreferences.isAutoCheckUpdatesEnabled(this) ? getString(R.string.workshop_enabled) : getString(R.string.workshop_disabled),
				SteamWorkshopPreferences.isDirectAccessEnabled(this) ? getString(R.string.workshop_enabled) : getString(R.string.workshop_disabled)
			));
		}
	}

	private void refreshFilterLabels() {
		rebuildDrawerContent();
	}

	private static String steamAccountKey(SteamAuthStore.AuthSnapshot auth) {
		return auth.canVerify() && !auth.needsLogin() && auth.isCurrentLogin()
			? auth.accountName + ":" + auth.lastAuthAtMs : "";
	}

	private void refreshSteamAccount() {
		if (!resumed || accountReadInFlight || isUiUnavailable()) return;
		int generation = accountGeneration;
		accountReadInFlight = true;
		startWorkshopBackgroundThread("sts2-workshop-account", () -> {
			SteamAuthStore.AuthSnapshot status = SteamAuthStore.readSnapshot(this);
			runOnUiThreadIfActive(() -> {
				accountReadInFlight = false;
				if (generation != accountGeneration) {
					refreshSteamAccount(); // Coalesce a resume behind the previous read.
					return;
				}
				applySteamStatus(status);
			});
		});
	}

	// Only a worker observation made for this private request can validate its result.
	private boolean acceptsSteamIdentity(String expected, SteamAuthStore.AuthSnapshot checked) {
		if (!resumed || !showingSubscriptions || !expected.equals(subscriptionsAccountKey) || !expected.equals(observedSteamAccountKey)) return false;
		if (expected.equals(steamAccountKey(checked)) && checked.sameLogin(steamStatus)) return true;
		accountGeneration++; // A concurrent, older drawer read must not reinstate this account.
		applySteamStatus(checked);
		return false;
	}

	private void invalidateSteamStatus() {
		accountGeneration++;
		steamStatus = null;
		observedSteamAccountKey = "";
		discardStaleSubscriptionReturn();
		if (showingSubscriptions) {
			// Don't display even an already-loaded page while the returning identity is unknown.
			clearSubscriptionResults();
			reloadSubscriptions = true;
		}
		refreshSteamStatus();
		refreshFilterLabels();
	}

	private void clearSubscriptionResults() {
		listGeneration++;
		lastSearchResult = null;
		loadingFirstPage = false;
		loadingMoreResults = false;
		hasMoreResults = false;
		searchAdapter.replace(Collections.emptyList(), false);
		lastDetailResult = null;
		detailActions = null;
		detailButtons = null;
		pendingDetail = null;
		detailGeneration++;
		detailContainer.setTag(null);
		detailContainer.removeAllViews();
		if (Integer.valueOf(SCREEN_DETAIL).equals(screenHost.getTag())) showScreen(SCREEN_LIST);
		updateTopSpinner();
	}

	private void applySteamStatus(SteamAuthStore.AuthSnapshot status) {
		if (!status.isCurrentLogin()) {
			invalidateSteamStatus();
			refreshSteamAccount();
			return;
		}
		if (verifyingLogin != null && !verifyingLogin.sameLogin(status)) verifyingLogin = null;
		boolean changedLogin = steamStatus != null && !status.sameLogin(steamStatus);
		steamStatus = status; // Display only. The catalog and downloader read their own current credentials.
		observedSteamAccountKey = steamAccountKey(status);
		discardStaleSubscriptionReturn();
		if (showingSubscriptions && (changedLogin || !subscriptionsAccountKey.equals(observedSteamAccountKey))) {
			clearSubscriptionResults();
			showingSubscriptions = false;
			reloadSubscriptions = false;
			requestFirstPage("", false);
		} else if (showingSubscriptions && reloadSubscriptions) {
			requestFirstPage("", true);
		}
		refreshSteamStatus();
		refreshFilterLabels();
	}

	private void rebuildDrawerContent() {
		if (drawerContent == null) {
			return;
		}
		if (workshopListTitle != null) workshopListTitle.setText(authorId != 0 ? authorLabel
			: getString(showingSubscriptions ? R.string.workshop_subscribed_mods : R.string.workshop_title));
		if (workshopListSearchButton != null) workshopListSearchButton.setVisibility(showingSubscriptions ? View.GONE : View.VISIBLE);
		drawerContent.removeAllViews();
		int screen = screenHost != null && screenHost.getTag() instanceof Integer ? (Integer) screenHost.getTag() : SCREEN_LIST;
		addDrawerSection(drawerContent, R.string.workshop_drawer_view_section);
		drawerContent.addView(drawerItem(R.drawable.ic_steam_24, R.string.workshop_all_mods, screen == SCREEN_LIST && !showingSubscriptions && authorId == 0, () -> {
			toggleDrawer(false);
			loadWorkshopList(currentQuery, false);
		}));
		if (!observedSteamAccountKey.isEmpty()) {
			drawerContent.addView(drawerItem(R.drawable.ic_steam_24, R.string.workshop_subscribed_mods, screen == SCREEN_LIST && showingSubscriptions, () -> {
				toggleDrawer(false);
				loadWorkshopList("", true);
			}));
		}
		drawerContent.addView(drawerItem(R.drawable.ic_download_24, R.string.workshop_downloads_title, screen == SCREEN_DOWNLOADS, () -> {
			toggleDrawer(false);
			showDownloads();
		}));
		drawerContent.addView(drawerItem(R.drawable.ic_ms_grid_view_24, R.string.workshop_layout, false, () -> {
			toggleDrawer(false);
			WorkshopLayouts.choose(this, "browse", () -> updateGrid(searchList, "browse"));
		}));
		drawerContent.addView(drawerTextOption(R.drawable.ic_tune_24, getString(R.string.workshop_blocked_tags, blockedTags.size()), false, () -> {
			toggleDrawer(false);
			showBlockedTags();
		}));
		drawerContent.addView(drawerItem(R.drawable.ic_article_24, R.string.workshop_language, false, () -> {
			toggleDrawer(false);
			showLanguageChoice();
		}));
		if (!showingSubscriptions && authorId == 0) {
			addDrawerSection(drawerContent, R.string.workshop_default_sort);
			drawerContent.addView(drawerSortOption(SteamWorkshopCatalog.SortOption.MOST_POPULAR, R.drawable.ic_sort_24));
			drawerContent.addView(drawerSortOption(SteamWorkshopCatalog.SortOption.MOST_RECENT, R.drawable.ic_sort_24));
			drawerContent.addView(drawerSortOption(SteamWorkshopCatalog.SortOption.LAST_UPDATED, R.drawable.ic_sync_24));
			drawerContent.addView(drawerSortOption(SteamWorkshopCatalog.SortOption.MOST_SUBSCRIBED, R.drawable.ic_steam_24));
			addDrawerSection(drawerContent, R.string.workshop_default_time);
			drawerContent.addView(drawerTimeOption(SteamWorkshopCatalog.TimeWindow.ONE_WEEK, R.drawable.ic_sync_24));
			drawerContent.addView(drawerTimeOption(SteamWorkshopCatalog.TimeWindow.THIRTY_DAYS, R.drawable.ic_sync_24));
			drawerContent.addView(drawerTimeOption(SteamWorkshopCatalog.TimeWindow.THREE_MONTHS, R.drawable.ic_sync_24));
			drawerContent.addView(drawerTimeOption(SteamWorkshopCatalog.TimeWindow.SIX_MONTHS, R.drawable.ic_sync_24));
			drawerContent.addView(drawerTimeOption(SteamWorkshopCatalog.TimeWindow.ONE_YEAR, R.drawable.ic_sync_24));
			drawerContent.addView(drawerTimeOption(SteamWorkshopCatalog.TimeWindow.ALL_TIME, R.drawable.ic_sync_24));
		}
		addDrawerSection(drawerContent, R.string.workshop_settings_title);
		drawerContent.addView(drawerItem(R.drawable.ic_settings_24, R.string.workshop_settings_title, screen == SCREEN_SETTINGS, () -> {
			toggleDrawer(false);
			showSettings();
		}));
		drawerContent.addView(drawerItem(R.drawable.ic_open_in_new_24, R.string.workshop_open_web, false, () -> {
			toggleDrawer(false);
			openUrl(WORKSHOP_WEB_URL);
		}));
		drawerContent.addView(drawerItem(R.drawable.ic_lock_open_24, R.string.workshop_open_by_id_url, false, () -> {
			toggleDrawer(false);
			showOpenByIdDialog();
		}));
	}

	private void showBlockedTags() {
		TextInputEditText input = new TextInputEditText(this);
		input.setHint(R.string.workshop_tags);
		input.setMinLines(2);
		input.setText(TextUtils.join(", ", blockedTags));
		ExtraSettingsUi.scrollableDialog(this, getString(R.string.workshop_blocked_tags_hint), input)
			.setTitle(getString(R.string.workshop_blocked_tags, blockedTags.size()))
			.setNegativeButton(android.R.string.cancel, null)
			.setNeutralButton(R.string.workshop_clear_search, (dialog, which) -> applyBlockedTags(""))
			.setPositiveButton(android.R.string.ok, (dialog, which) -> applyBlockedTags(String.valueOf(input.getText())))
			.show();
	}

	private void applyBlockedTags(String text) {
		SteamWorkshopPreferences.setBlockedTags(this, text);
		blockedTags = SteamWorkshopPreferences.blockedTags(this);
		rebuildDrawerContent();
		if (lastSearchResult == null) return;
		searchAdapter.replace(visibleItems(lastSearchResult.getItems()), !hasMoreResults);
		updateLoadMoreView();
		searchList.post(this::maybeLoadMoreSearchResults);
	}

	private List<SteamWorkshopCatalog.Item> visibleItems(List<SteamWorkshopCatalog.Item> source) {
		if (blockedTags.isEmpty()) return source;
		List<SteamWorkshopCatalog.Item> visible = new ArrayList<>();
		outer: for (SteamWorkshopCatalog.Item item : source) {
			for (String tag : item.getTags()) {
				if (blockedTags.contains(tag.trim().toLowerCase(Locale.ROOT))) continue outer;
			}
			visible.add(item);
		}
		return visible;
	}

	private void showLanguageChoice() {
		SteamWorkshopPreferences.Language current = SteamWorkshopPreferences.choice(this, "language", SteamWorkshopPreferences.Language.AUTO);
		String[] names = { getString(R.string.workshop_language_auto), "English", "简体中文", "繁體中文" };
		new MaterialAlertDialogBuilder(this).setTitle(R.string.workshop_language)
			.setSingleChoiceItems(names, current.ordinal(), (dialog, which) -> {
				dialog.dismiss();
				if (which == current.ordinal()) return;
				SteamWorkshopPreferences.setChoice(this, "language", SteamWorkshopPreferences.Language.values()[which]);
				beforeAuthor = null; // Never append pages in a different content language.
				loadingFirstPage = false;
				requestFirstPage(currentQuery, showingSubscriptions);
			}).setNegativeButton(android.R.string.cancel, null).show();
	}

	private void showSearchDialog() {
		TextInputLayout searchLayout = new TextInputLayout(this);
		searchLayout.setHint(getString(libraryVisible ? R.string.workshop_search_downloads_hint : R.string.workshop_search_hint));
		searchLayout.setStartIconDrawable(MaterialSymbols.drawable(this, R.drawable.ic_search_24, ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT, 24));
		searchLayout.setBoxBackgroundColor(ExtraSettingsUi.COLOR_SURFACE);
		searchInput = new TextInputEditText(searchLayout.getContext());
		searchInput.setSingleLine(true);
		searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
		searchInput.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE);
		searchInput.setHintTextColor(ExtraSettingsUi.COLOR_MUTED);
		searchInput.setText(libraryVisible ? downloads.query : currentQuery);
		searchInput.setSelectAllOnFocus(true);
		searchLayout.addView(searchInput);
		MaterialAlertDialogBuilder builder = ExtraSettingsUi.scrollableDialog(this, searchLayout)
			.setTitle(libraryVisible ? R.string.workshop_search_downloads : R.string.workshop_search)
			.setNegativeButton(android.R.string.cancel, null)
			.setNeutralButton(R.string.workshop_clear_search, (dialog, which) -> {
				searchInput.setText("");
				submitSearchDialog();
			})
			.setPositiveButton(R.string.workshop_search, (dialog, which) -> submitSearchDialog());
		final androidx.appcompat.app.AlertDialog dialog = builder.create();
		searchInput.setOnEditorActionListener((v, actionId, event) -> {
			if (actionId == EditorInfo.IME_ACTION_SEARCH) {
				submitSearchDialog();
				dialog.dismiss();
				return true;
			}
			return false;
		});
		dialog.show();
	}

	private String readSearchQuery() {
		return searchInput == null || searchInput.getText() == null ? "" : searchInput.getText().toString().trim();
	}

	private void submitSearchDialog() {
		String query = readSearchQuery();
		if (libraryVisible) {
			downloads.query = query;
			applyDownloadFilters();
			return;
		}
		String directId = parseWorkshopPublishedFileId(query);
		if (!TextUtils.isEmpty(directId)) {
			openWorkshopItemById(directId);
			return;
		}
		loadWorkshopList(query, false);
	}

	private void showOpenByIdDialog() {
		TextInputLayout inputLayout = new TextInputLayout(this);
		inputLayout.setHint(getString(R.string.workshop_open_by_id_url_hint));
		inputLayout.setStartIconDrawable(MaterialSymbols.drawable(this, R.drawable.ic_lock_open_24, ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT, 24));
		inputLayout.setBoxBackgroundColor(ExtraSettingsUi.COLOR_SURFACE);
		TextInputEditText input = new TextInputEditText(inputLayout.getContext());
		input.setSingleLine(true);
		input.setImeOptions(EditorInfo.IME_ACTION_GO);
		input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
		input.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE);
		input.setHintTextColor(ExtraSettingsUi.COLOR_MUTED);
		inputLayout.addView(input);
		MaterialAlertDialogBuilder builder = ExtraSettingsUi.scrollableDialog(this, inputLayout)
			.setTitle(R.string.workshop_open_by_id_url)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(R.string.workshop_open_item, null);
		final androidx.appcompat.app.AlertDialog dialog = builder.create();
		input.setOnEditorActionListener((v, actionId, event) -> {
			if (actionId == EditorInfo.IME_ACTION_GO) {
				return submitOpenByIdDialog(inputLayout, input, dialog);
			}
			return false;
		});
		dialog.setOnShowListener(shown -> dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> submitOpenByIdDialog(inputLayout, input, dialog)));
		dialog.show();
	}

	private boolean submitOpenByIdDialog(TextInputLayout inputLayout, TextInputEditText input, androidx.appcompat.app.AlertDialog dialog) {
		String value = input == null || input.getText() == null ? "" : input.getText().toString();
		String publishedFileId = parseWorkshopPublishedFileId(value);
		if (TextUtils.isEmpty(publishedFileId)) {
			inputLayout.setError(getString(R.string.workshop_open_by_id_url_invalid));
			return true;
		}
		inputLayout.setError(null);
		dialog.dismiss();
		openWorkshopItemById(publishedFileId);
		return true;
	}

	private void openWorkshopItemById(String publishedFileId) {
		if (TextUtils.isEmpty(publishedFileId)) {
			return;
		}
		showItemDetails(workshopItemShell(publishedFileId));
	}

	private SteamWorkshopCatalog.Item workshopItemShell(String publishedFileId) {
		return new SteamWorkshopCatalog.Item(
			SteamWorkshopPreferences.DEFAULT_APP_ID,
			publishedFileId,
			"Workshop #" + publishedFileId,
			"",
			"",
			"",
			0L,
			0L,
			0,
			0,
			0L
		);
	}

	private String parseWorkshopPublishedFileId(String value) {
		String trimmed = value == null ? "" : value.trim();
		if (TextUtils.isEmpty(trimmed)) {
			return "";
		}
		if (isValidWorkshopPublishedFileId(trimmed)) {
			return trimmed;
		}
		try {
			Uri uri = Uri.parse(trimmed);
			String id = uri.getQueryParameter("id");
			if (isValidWorkshopPublishedFileId(id)) {
				return id;
			}
			id = uri.getQueryParameter("publishedfileid");
			if (isValidWorkshopPublishedFileId(id)) {
				return id;
			}
		} catch (Exception ignored) {
		}
		Matcher queryMatcher = WORKSHOP_ID_QUERY_PATTERN.matcher(trimmed);
		if (queryMatcher.find() && isValidWorkshopPublishedFileId(queryMatcher.group(1))) {
			return queryMatcher.group(1);
		}
		String lower = trimmed.toLowerCase(Locale.ROOT);
		if (lower.contains("steamcommunity.com") || lower.startsWith("steam://")) {
			Matcher numberMatcher = WORKSHOP_URL_NUMBER_PATTERN.matcher(trimmed);
			if (numberMatcher.find() && isValidWorkshopPublishedFileId(numberMatcher.group(1))) {
				return numberMatcher.group(1);
			}
		}
		return "";
	}

	static boolean isValidWorkshopPublishedFileId(String value) {
		if (TextUtils.isEmpty(value) || value.length() > 20) {
			return false;
		}
		boolean hasNonZero = false;
		for (int i = 0; i < value.length(); i++) {
			char ch = value.charAt(i);
			if (ch < '0' || ch > '9') {
				return false;
			}
			if (ch != '0') {
				hasNonZero = true;
			}
		}
		return hasNonZero && (value.length() < 20 || value.compareTo("18446744073709551615") <= 0);
	}

	// Only the originating list is retained, never a stack of author pages or a Bundle of MODs.
	private record BrowseReturn(String query, SteamAuthStore.AuthSnapshot subscriber,
		SteamWorkshopCatalog.SearchResult result, boolean hasMore, boolean preview,
		SteamWorkshopCatalog.Item firstItem, int offset) {}

	private void rememberBrowseList() {
		if (authorId != 0 || lastSearchResult == null) return;
		GridLayoutManager grid = (GridLayoutManager) searchList.getLayoutManager();
		int first = grid.findFirstVisibleItemPosition();
		View row = first == RecyclerView.NO_POSITION ? null : grid.findViewByPosition(first);
		beforeAuthor = new BrowseReturn(currentQuery, showingSubscriptions ? steamStatus : null,
			lastSearchResult, hasMoreResults, previewNotice.getVisibility() == View.VISIBLE,
			row != null && first < searchAdapter.items.size() ? searchAdapter.items.get(first) : null,
			row == null ? 0 : grid.getDecoratedTop(row) - searchList.getPaddingTop());
	}

	private void discardStaleSubscriptionReturn() {
		if (beforeAuthor != null && beforeAuthor.subscriber != null
			&& (!beforeAuthor.subscriber.sameLogin(steamStatus) || steamStatus.needsLogin())) beforeAuthor = null;
	}

	private void returnFromAuthor() {
		discardStaleSubscriptionReturn();
		BrowseReturn previous = beforeAuthor;
		beforeAuthor = null;
		authorId = 0;
		if (previous == null) {
			requestFirstPage("", false);
			return;
		}
		activateList(previous.query, previous.subscriber != null);
		loadingFirstPage = false;
		if (previous.preview) {
			previewNotice.setVisibility(View.VISIBLE);
			offerPreviewRefresh();
		}
		updateTopSpinner();
		showSearchResults(previous.result, previous.hasMore);
		// Tag filters may have changed while browsing the author.
		int first = previous.firstItem == null ? -1 : searchAdapter.items.indexOf(previous.firstItem);
		GridLayoutManager grid = (GridLayoutManager) searchList.getLayoutManager();
		grid.scrollToPositionWithOffset(Math.max(0, first), first < 0 ? 0 : previous.offset);
	}

	private void loadWorkshopList(String query, boolean subscriptions) {
		if (isUiUnavailable()) return;
		if (subscriptions && observedSteamAccountKey.isEmpty()) {
			refreshSteamAccount();
			showMessage(getString(R.string.workshop_subscriptions_login_required));
			return;
		}
		beforeAuthor = null;
		authorId = 0;
		if (!Integer.valueOf(SCREEN_LIST).equals(screenHost.getTag())) showScreen(SCREEN_LIST);
		requestFirstPage(query, subscriptions);
	}

	private void activateList(String query, boolean subscriptions) {
		listGeneration++;
		requestedAuthor = authorId;
		requestedSort = currentSortOption;
		requestedWindow = currentTimeWindow;
		reloadSubscriptions = false;
		showingSubscriptions = subscriptions;
		subscriptionsAccountKey = subscriptions ? observedSteamAccountKey : "";
		currentQuery = query;
		refreshFilterLabels();
	}

	private void requestFirstPage(String query, boolean subscriptions) {
		if (catalog == null || isUiUnavailable()) return;
		String normalizedQuery = query == null ? "" : query.trim();
		if (loadingFirstPage && requestedAuthor == authorId && showingSubscriptions == subscriptions && currentQuery.equals(normalizedQuery)
			&& (!subscriptions || observedSteamAccountKey.equals(subscriptionsAccountKey))
			&& requestedSort == currentSortOption && requestedWindow == currentTimeWindow) return;
		activateList(normalizedQuery, subscriptions);
		currentPage = 1;
		lastSearchResult = null;
		previewTouched = false;
		previewNotice.setVisibility(View.GONE);
		previewNotice.setOnClickListener(null);
		loadingFirstPage = true;
		updateTopSpinner();
		loadingMoreResults = false;
		hasMoreResults = true;
		searchAdapter.replace(Collections.emptyList(), false);
		searchList.scrollToPosition(0);
		loadListPage(listGeneration, 1);
	}

	private boolean isCurrentListRequest(int generation, String accountKey) {
		return generation == listGeneration && (!showingSubscriptions || (resumed && !accountKey.isEmpty()
			&& accountKey.equals(subscriptionsAccountKey) && accountKey.equals(observedSteamAccountKey)));
	}

	private void showSearchResults(SteamWorkshopCatalog.SearchResult result) {
		showSearchResults(result, hasMoreSearchResults(result.getItems().size(), result));
	}

	private void showSearchResults(SteamWorkshopCatalog.SearchResult result, boolean hasMore) {
		lastSearchResult = result;
		currentPage = Math.max(1, result.getPage());
		hasMoreResults = hasMore;
		loadingMoreResults = false;
		searchAdapter.replace(visibleItems(result.getItems()), !hasMoreResults);
		searchList.post(this::maybeLoadMoreSearchResults);
	}

	private void appendSearchRows(List<SteamWorkshopCatalog.Item> items) {
		searchAdapter.setLoading(false);
		searchAdapter.append(visibleItems(items));
	}

	private void maybeLoadMoreSearchResults() {
		if (searchList == null || !resumed || libraryVisible || loadingMoreResults || !hasMoreResults || lastSearchResult == null) {
			return;
		}
		Object screen = screenHost == null ? null : screenHost.getTag();
		if (!(screen instanceof Integer) || ((Integer) screen) != SCREEN_LIST) {
			return;
		}
		LinearLayoutManager layout = (LinearLayoutManager) searchList.getLayoutManager();
		if (layout == null || layout.findLastVisibleItemPosition() < searchAdapter.items.size() - 4) {
			return;
		}
		loadMoreSearchResults();
	}

	private void loadMoreSearchResults() {
		if (!resumed || loadingFirstPage || loadingMoreResults || !hasMoreResults) {
			return;
		}
		loadingMoreResults = true;
		updateLoadMoreView();
		loadListPage(listGeneration, currentPage + 1);
	}

	private void offerPreviewRefresh() {
		previewNotice.setText(R.string.workshop_preview_retry);
		previewNotice.setEnabled(true);
		previewNotice.setOnClickListener(v -> {
			if (loadingFirstPage) return;
			loadingFirstPage = true;
			loadingMoreResults = false;
			previewTouched = false;
			previewNotice.setEnabled(false);
			previewNotice.setText(R.string.workshop_preview_refreshing);
			listGeneration++;
			updateLoadMoreView();
			searchAdapter.notifyDataSetChanged();
			loadListPage(listGeneration, 1);
		});
	}

	private void displayFirstPage(SteamWorkshopCatalog.SearchResult result, int generation, long started) {
		showSearchResults(result);
		OneShotPreDrawListener.add(searchList, () -> {
			if (generation == listGeneration && searchList.isShown() && searchList.getChildCount() > 0) {
				Log.i("STS2WorkshopPerf", "list_predraw elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
			}
		});
	}

	private void loadListPage(int generation, int page) {
		final String query = currentQuery;
		final SteamWorkshopCatalog.SortOption sortOption = currentSortOption;
		final SteamWorkshopCatalog.TimeWindow timeWindow = currentTimeWindow;
		final boolean subscriptions = showingSubscriptions;
		final long creator = authorId;
		final String accountKey = subscriptionsAccountKey;
		final long started = SystemClock.elapsedRealtime();
		startWorkshopBackgroundThread("sts2-workshop-page", () -> {
			if (destroyed || generation != listGeneration) return;
			SteamWorkshopCatalog.SearchResult result = null;
			boolean cached = false;
			Exception failure = null;
			SteamAuthStore.AuthSnapshot identity = subscriptions ? SteamAuthStore.readSnapshot(this) : null;
			if (destroyed || generation != listGeneration) return;
			if (!subscriptions || accountKey.equals(steamAccountKey(identity))) {
				try {
					if (generation == 1 && page == 1 && !subscriptions && creator == 0 && query.isEmpty()) {
						SteamWorkshopCatalog.FrontPage previous = catalog.cachedFrontPage(WORKSHOP_PAGE_SIZE, sortOption, timeWindow);
						if (previous != null && previous.getStale()) {
							runOnUiThreadIfActive(() -> {
								if (generation != listGeneration) return;
								previewNotice.setText(R.string.workshop_preview_refreshing);
								previewNotice.setEnabled(false);
								previewNotice.setVisibility(View.VISIBLE);
								updateTopSpinner();
								displayFirstPage(previous.getResult(), generation, started);
							});
						} else if (previous != null) {
							result = previous.getResult();
							cached = true;
						}
					}
					if (!cached) {
						result = subscriptions ? catalog.loadSubscriptions(page, WORKSHOP_PAGE_SIZE)
							: creator != 0 ? catalog.searchByAuthor(creator, page, WORKSHOP_PAGE_SIZE)
							: catalog.search(query, page, WORKSHOP_PAGE_SIZE, sortOption, timeWindow);
					}
				} catch (Exception exception) {
					failure = exception;
				}
				// Check both ends of the request, including its error path. A cached drawer label
				// is not proof of which account supplied this page (or its predecessors).
				if (destroyed || generation != listGeneration) return;
				if (subscriptions) identity = SteamAuthStore.readSnapshot(this);
			}
			Log.i("STS2WorkshopPerf", "list page=" + page + " cached=" + cached + " success=" + (failure == null)
				+ " elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
			SteamAuthStore.AuthSnapshot checkedIdentity = identity;
			SteamWorkshopCatalog.SearchResult loaded = result;
			Exception error = failure;
			runOnUiThreadIfActive(() -> {
				if (!isCurrentListRequest(generation, accountKey)) return;
				if (subscriptions && !acceptsSteamIdentity(accountKey, checkedIdentity)) return;
				if (page == 1) {
					loadingFirstPage = false;
					updateTopSpinner();
					boolean preview = previewNotice.getVisibility() == View.VISIBLE;
					if (error != null) {
						if (preview) offerPreviewRefresh();
						else if (Integer.valueOf(SCREEN_LIST).equals(screenHost.getTag())) showError(error);
					} else if (preview && (previewTouched || searchList.canScrollVertically(-1) || !searchList.isShown())) {
						// Never replace a row beneath a finger, or jump back to the top during a download.
						previewNotice.setText(R.string.workshop_preview_ready);
						previewNotice.setEnabled(true);
						previewNotice.setOnClickListener(v -> {
							if (generation != listGeneration) return;
							listGeneration++; // Discard a late page from the preview.
							previewNotice.setVisibility(View.GONE);
							previewNotice.setOnClickListener(null);
							searchList.scrollToPosition(0);
							showSearchResults(loaded);
						});
						searchList.post(this::maybeLoadMoreSearchResults);
					} else {
						previewNotice.setVisibility(View.GONE);
						displayFirstPage(loaded, generation, started);
					}
				} else if (error == null) {
					appendLoadedSearchResults(query, sortOption, timeWindow, loaded);
				} else {
					loadingMoreResults = false;
					updateLoadMoreView();
					showMessage(getString(R.string.workshop_load_more_failed, error.getMessage()));
				}
			});
		});
	}

	private void appendLoadedSearchResults(String query, SteamWorkshopCatalog.SortOption sortOption, SteamWorkshopCatalog.TimeWindow timeWindow, SteamWorkshopCatalog.SearchResult result) {
		if (!query.equals(currentQuery) || sortOption != currentSortOption || timeWindow != currentTimeWindow) {
			return;
		}
		loadingMoreResults = false;
		List<SteamWorkshopCatalog.Item> existing = lastSearchResult == null ? new ArrayList<>() : lastSearchResult.getItems();
		Set<String> seenIds = new LinkedHashSet<>();
		List<SteamWorkshopCatalog.Item> merged = new ArrayList<>();
		for (SteamWorkshopCatalog.Item item : existing) {
			if (seenIds.add(item.getPublishedFileId())) {
				merged.add(item);
			}
		}
		List<SteamWorkshopCatalog.Item> added = new ArrayList<>();
		for (SteamWorkshopCatalog.Item item : result.getItems()) {
			if (seenIds.add(item.getPublishedFileId())) {
				merged.add(item);
				added.add(item);
			}
		}
		int total = Math.max(lastSearchResult == null ? 0 : lastSearchResult.getTotal(), result.getTotal());
		currentPage = Math.max(currentPage, result.getPage());
		lastSearchResult = new SteamWorkshopCatalog.SearchResult(total, currentPage, merged);
		hasMoreResults = (showingSubscriptions || authorId != 0 || !added.isEmpty()) && hasMoreSearchResults(merged.size(), result);
		appendSearchRows(added);
		searchList.post(this::maybeLoadMoreSearchResults);
	}

	private boolean hasMoreSearchResults(int loadedCount, SteamWorkshopCatalog.SearchResult latestPage) {
		if (latestPage == null) {
			return false;
		}
		int total = latestPage.getTotal();
		if (showingSubscriptions || authorId != 0) return (long) latestPage.getPage() * WORKSHOP_PAGE_SIZE < total;
		if (total > 0 && loadedCount >= total) {
			return false;
		}
		return latestPage.getItems().size() >= WORKSHOP_PAGE_SIZE;
	}

	private void updateLoadMoreView() {
		if (searchAdapter != null) searchAdapter.setLoading(loadingMoreResults);
	}


	private View buildLoadMoreView() {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER);
		row.setPadding(0, ExtraSettingsUi.dp(this, 12), 0, ExtraSettingsUi.dp(this, 12));
		ProgressBar spinner = new ProgressBar(this);
		spinner.setIndeterminate(true);
		row.addView(spinner, new LinearLayout.LayoutParams(ExtraSettingsUi.dp(this, 28), ExtraSettingsUi.dp(this, 28)));
		TextView text = ExtraSettingsUi.caption(this, getString(R.string.workshop_loading_more));
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 10));
		row.addView(text, textParams);
		return row;
	}

	private static final class DownloadRow {
		static final int TYPE_ACTIVE_HEADER = 0;
		static final int TYPE_NO_MATCH = 1;
		static final int TYPE_ACTIVE = 2;
		static final int TYPE_LOADING = 3;
		static final int TYPE_DOWNLOADED_HEADER = 4;
		static final int TYPE_LIBRARY_EMPTY = 5;
		static final int TYPE_ENTRY = 6;
		static final int TYPE_PENDING = 7;

		final int type;
		final String key;
		final DownloadTask task;
		final SteamWorkshopLibrary.Entry entry;
		final boolean selecting, selected;
		final PendingDownload request;

		private DownloadRow(int type, String key, DownloadTask task, SteamWorkshopLibrary.Entry entry, boolean selecting, boolean selected, PendingDownload request) {
			this.request = request;
			this.selecting = selecting;
			this.selected = selected;
			this.type = type;
			this.key = key;
			this.task = task;
			this.entry = entry;
		}

		static DownloadRow simple(int type, String key) {
			return new DownloadRow(type, key, null, null, false, false, null);
		}

		static DownloadRow active(DownloadTask task) {
			return new DownloadRow(TYPE_ACTIVE, "active:" + task.publishedFileId, task, null, false, false, null);
		}

		static DownloadRow pending(PendingDownload request) {
			SteamWorkshopDownloader.BranchOption option = request.selectedOption;
			String key = "waiting:" + requestKey(request) + ":" + option.getManifestId() + ":" + option.getDepotId();
			return new DownloadRow(TYPE_PENDING, key, null, null, false, false, request);
		}

		static DownloadRow entry(SteamWorkshopLibrary.Entry entry, WorkshopDownloads downloads) {
			String key = entry.key();
			return new DownloadRow(TYPE_ENTRY, "entry:" + key, null, entry, downloads.selecting, downloads.selected.containsKey(key), null);
		}
	}

	private final class DownloadRowsAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
		private final AsyncListDiffer<DownloadRow> differ = new AsyncListDiffer<>(this, new DiffUtil.ItemCallback<DownloadRow>() {
			@Override public boolean areItemsTheSame(DownloadRow oldItem, DownloadRow newItem) {
				return oldItem.type == newItem.type && oldItem.key.equals(newItem.key);
			}
			@Override public boolean areContentsTheSame(DownloadRow oldItem, DownloadRow newItem) {
				return oldItem.type != DownloadRow.TYPE_DOWNLOADED_HEADER
					&& oldItem.task == newItem.task && oldItem.entry == newItem.entry && oldItem.request == newItem.request
					&& oldItem.selecting == newItem.selecting && oldItem.selected == newItem.selected;
			}
		});

		void submitRows(List<DownloadRow> rows) {
			differ.submitList(rows);
		}

		@Override public int getItemCount() {
			return differ.getCurrentList().size();
		}

		@Override public int getItemViewType(int position) {
			return differ.getCurrentList().get(position).type;
		}

		@Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
			FrameLayout root = new FrameLayout(SteamWorkshopActivity.this);
			root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
			return new DownloadRowHolder(root);
		}

		@Override public void onBindViewHolder(RecyclerView.ViewHolder rawHolder, int position) {
			DownloadRowHolder holder = (DownloadRowHolder) rawHolder;
			DownloadRow row = differ.getCurrentList().get(position);
			clearImages(holder.root);
			holder.root.removeAllViews();
			View content;
			switch (row.type) {
				case DownloadRow.TYPE_ACTIVE_HEADER:
					content = ExtraSettingsUi.sectionTitle(SteamWorkshopActivity.this, R.string.workshop_downloading_section);
					break;
				case DownloadRow.TYPE_NO_MATCH:
					content = buildEmptyCard(R.string.workshop_no_results, R.string.workshop_no_download_matches, R.drawable.ic_search_24);
					break;
				case DownloadRow.TYPE_ACTIVE:
					content = buildActiveDownloadCard(row.task);
					break;
				case DownloadRow.TYPE_PENDING:
					content = buildPendingDownloadRow(row.request);
					break;
				case DownloadRow.TYPE_LOADING:
					content = buildLoadingView(R.string.workshop_status_loading_detail);
					break;
				case DownloadRow.TYPE_DOWNLOADED_HEADER:
					content = buildDownloadedSectionHeader(downloads.visible);
					break;
				case DownloadRow.TYPE_LIBRARY_EMPTY:
					content = buildEmptyCard(R.string.workshop_library_empty, R.string.workshop_library_empty_hint, R.drawable.ic_download_24);
					break;
				default:
					content = buildLibraryEntryCard(row);
					break;
			}
			FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
			params.topMargin = ExtraSettingsUi.dp(SteamWorkshopActivity.this, row.type == DownloadRow.TYPE_ACTIVE_HEADER || row.type == DownloadRow.TYPE_DOWNLOADED_HEADER ? 18 : 8);
			holder.root.addView(content, params);
		}

		@Override public void onViewRecycled(RecyclerView.ViewHolder rawHolder) {
			DownloadRowHolder holder = (DownloadRowHolder) rawHolder;
			clearImages(holder.root);
			holder.root.removeAllViews();
		}
	}

	private static final class DownloadRowHolder extends RecyclerView.ViewHolder {
		final FrameLayout root;
		DownloadRowHolder(FrameLayout root) {
			super(root);
			this.root = root;
		}
	}

	private void clearImages(View view) {
		if (view instanceof ImageView) imageLoader.clear((ImageView) view);
		if (view instanceof ViewGroup) {
			ViewGroup group = (ViewGroup) view;
			for (int i = 0; i < group.getChildCount(); i++) clearImages(group.getChildAt(i));
		}
	}
	private final class WorkshopListAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
		static final int ITEM = 0;
		static final int TILE = 4;
		private final List<SteamWorkshopCatalog.Item> items = new ArrayList<>();
		private boolean loading;
		private boolean showEmpty;

		void replace(List<SteamWorkshopCatalog.Item> next, boolean showEmpty) {
			items.clear();
			items.addAll(next);
			loading = false;
			this.showEmpty = showEmpty;
			notifyDataSetChanged();
		}

		void append(List<SteamWorkshopCatalog.Item> next) {
			int start = items.size();
			items.addAll(next);
			if (!next.isEmpty()) notifyItemRangeInserted(start, next.size());
			else if (start == 0 && !hasMoreResults) {
				showEmpty = true;
				notifyItemInserted(0);
			}
		}

		void setLoading(boolean value) {
			if (loading == value) return;
			loading = value;
			if (value) notifyItemInserted(items.size()); else notifyItemRemoved(items.size());
		}

		@Override public int getItemCount() { return items.size() + (loading || (showEmpty && items.isEmpty()) ? 1 : 0); }
		@Override public int getItemViewType(int position) {
			if (position < items.size()) return tiled(searchList) ? TILE : ITEM;
			if (loading) return 1;
			if (lastSearchResult != null && !lastSearchResult.getItems().isEmpty()) return 5;
			return showingSubscriptions ? 3 : 2;
		}
		@Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int type) {
			RecyclerView.ViewHolder holder = type == ITEM || type == TILE ? new WorkshopItemHolder(type == TILE)
				: new RecyclerView.ViewHolder(type == 1 ? buildLoadMoreView()
					: type == 3 ? buildEmptyCard(R.string.workshop_no_subscriptions, R.string.workshop_no_subscriptions_hint, R.drawable.ic_steam_24)
					: type == 5 ? buildEmptyCard(R.string.workshop_no_results, R.string.workshop_all_hidden, R.drawable.ic_tune_24)
					: buildEmptyCard(R.string.workshop_no_results, R.string.workshop_no_results_hint, R.drawable.ic_search_24)) {};
			RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
			params.bottomMargin = ExtraSettingsUi.dp(SteamWorkshopActivity.this, 12);
			holder.itemView.setLayoutParams(params);
			return holder;
		}
		@Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
			if (holder instanceof WorkshopItemHolder) ((WorkshopItemHolder) holder).bind(items.get(position));
		}
		@Override public void onViewAttachedToWindow(RecyclerView.ViewHolder holder) {
			if (holder instanceof WorkshopItemHolder) ((WorkshopItemHolder) holder).refreshControl();
		}
		@Override public void onViewRecycled(RecyclerView.ViewHolder holder) {
			if (holder instanceof WorkshopItemHolder) {
				WorkshopItemHolder row = (WorkshopItemHolder) holder;
				imageLoader.clear(row.thumb);
				row.actions.clear();
				row.item = null;
			}
		}
	}

	private final class WorkshopItemHolder extends RecyclerView.ViewHolder {
		final ImageView thumb;
		final TextView title, author, meta, description, dates;
		final ItemActions actions;
		SteamWorkshopCatalog.Item item;
		int boundGeneration;

		WorkshopItemHolder(boolean tile) {
			super(ExtraSettingsUi.clickableCard(SteamWorkshopActivity.this));
			SteamWorkshopActivity context = SteamWorkshopActivity.this;
			MaterialCardView card = (MaterialCardView) itemView;
			card.setRadius(ExtraSettingsUi.dp(context, 16));
			card.setStrokeWidth(0);
			LinearLayout content = ExtraSettingsUi.cardContent(context, card);
			int pad = ExtraSettingsUi.dp(context, tile ? 8 : 12);
			content.setPadding(pad, pad, pad, ExtraSettingsUi.dp(context, 6));
			LinearLayout hero = tile ? ExtraSettingsUi.vertical(context) : ExtraSettingsUi.horizontal(context);
			content.addView(hero);
			thumb = imageView(72, 72, 12);
			if (tile) hero.addView(thumb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ExtraSettingsUi.dp(context, 108)));
			else hero.addView(thumb);
			LinearLayout texts = ExtraSettingsUi.vertical(context);
			hero.addView(texts, tile ? fullWidthTopMargin(8) : weightedButtonParams(12));
			title = ExtraSettingsUi.text(context, "", 16, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
			title.setMaxLines(2);
			title.setEllipsize(TextUtils.TruncateAt.END);
			texts.addView(title);
			author = ExtraSettingsUi.caption(context, "");
			author.setSingleLine(true);
			author.setEllipsize(TextUtils.TruncateAt.END);
			author.setPadding(0, ExtraSettingsUi.dp(context, 5), 0, ExtraSettingsUi.dp(context, 5));
			texts.addView(author);
			meta = ExtraSettingsUi.caption(context, "");
			meta.setSingleLine(true);
			meta.setEllipsize(TextUtils.TruncateAt.END);
			texts.addView(meta);
			description = ExtraSettingsUi.body(context, "");
			description.setMaxLines(2);
			description.setEllipsize(TextUtils.TruncateAt.END);
			content.addView(description, fullWidthTopMargin(6));
			LinearLayout footer = tile ? ExtraSettingsUi.vertical(context) : ExtraSettingsUi.horizontal(context);
			footer.setGravity(Gravity.CENTER_VERTICAL);
			dates = ExtraSettingsUi.text(context, "", 12, ExtraSettingsUi.COLOR_MUTED, Typeface.NORMAL);
			footer.addView(dates, tile ? fullWidthTopMargin(0) : weightedButtonParams(0));
			actions = new ItemActions(false, tile);
			footer.addView(actions.row, new LinearLayout.LayoutParams(tile ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
			content.addView(footer, fullWidthTopMargin(6));
			card.setOnClickListener(v -> { if (item != null && boundGeneration == listGeneration) showItemDetails(item); });
		}

		void bind(SteamWorkshopCatalog.Item value) {
			item = value;
			boundGeneration = listGeneration;
			imageLoader.load(value.getPreviewUrl(), thumb);
			title.setText(value.getTitle());
			bindAuthor(author, value);
			dates.setText(getString(R.string.workshop_item_dates, shortDate(value.getTimeCreatedEpochSeconds()), shortDate(value.getTimeUpdatedEpochSeconds())));
			meta.setText(itemMetaLine(value));
			description.setText(TextUtils.isEmpty(value.getDescription()) ? getString(R.string.workshop_no_description) : value.getDescription());
			refreshControl();
		}

		void refreshControl() {
			if (item != null && boundGeneration == listGeneration) actions.bind(item);
		}
	}

	private View buildSummaryCard(String summary) {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setRadius(ExtraSettingsUi.dp(this, 16));
		card.setStrokeWidth(0);
		card.setCardBackgroundColor(ExtraSettingsUi.COLOR_SURFACE);
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.setPadding(ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 12), ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 12));
		content.addView(ExtraSettingsUi.body(this, summary));
		return card;
	}

	private View buildEmptyCard(int titleRes, int messageRes, int iconRes) {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setRadius(ExtraSettingsUi.dp(this, 18));
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.setGravity(Gravity.CENTER_HORIZONTAL);
		content.addView(ExtraSettingsUi.iconCircle(this, iconRes, ExtraSettingsUi.COLOR_PRIMARY_CONTAINER, ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER));
		content.addView(ExtraSettingsUi.sectionTitle(this, titleRes), fullWidthTopMargin(12));
		TextView message = ExtraSettingsUi.body(this, messageRes);
		message.setGravity(Gravity.CENTER);
		content.addView(message, fullWidthTopMargin(8));
		return card;
	}

	private View buildLoadingView(int messageRes) {
		LinearLayout content = ExtraSettingsUi.vertical(this);
		content.setGravity(Gravity.CENTER_HORIZONTAL);
		ProgressBar spinner = new ProgressBar(this);
		spinner.setIndeterminate(true);
		spinner.setContentDescription(getString(messageRes));
		content.addView(spinner, new LinearLayout.LayoutParams(ExtraSettingsUi.dp(this, 42), ExtraSettingsUi.dp(this, 42)));
		return content;
	}

	private void showItemDetails(SteamWorkshopCatalog.Item item) {
		if (catalog == null || isUiUnavailable() || (pendingDetail != null && pendingDetail.getPublishedFileId().equals(item.getPublishedFileId()))) return;
		pendingDetail = item;
		int generation = ++detailGeneration;
		String privateAccount = showingSubscriptions ? subscriptionsAccountKey : null;
		showScreen(SCREEN_DETAIL);
		detailContainer.setTag(item);
		detailActions = null;
		detailButtons = null;
		lastDetailResult = null;
		detailContainer.removeAllViews();
		detailContainer.addView(buildLoadingView(R.string.workshop_status_loading_detail), fullWidthTopMargin(24));
		startWorkshopBackgroundThread("sts2-workshop-detail", () -> {
			if (destroyed || generation != detailGeneration) return;
			long started = SystemClock.elapsedRealtime();
			try {
				finishDetailLoad(generation, privateAccount, catalog.loadDetail(item), null);
			} catch (Exception exception) {
				finishDetailLoad(generation, privateAccount, null, exception);
			} finally {
				Log.i("STS2WorkshopPerf", "detail elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
			}
		});
	}

	private void finishDetailLoad(int generation, String privateAccount, SteamWorkshopCatalog.Detail detail, Exception error) {
		if (destroyed || generation != detailGeneration) return;
		// loadDetail can retain metadata from its input subscription row, even on a public HTTP route.
		SteamAuthStore.AuthSnapshot identity = privateAccount == null ? null : SteamAuthStore.readSnapshot(this);
		runOnUiThreadIfActive(() -> {
			if (generation != detailGeneration) return;
			pendingDetail = null;
			if (privateAccount != null && !acceptsSteamIdentity(privateAccount, identity)) return;
			if (error == null) {
				showDetailResult(detail);
			} else {
				SteamWorkshopCatalog.Item item = (SteamWorkshopCatalog.Item) detailContainer.getTag();
				detailContainer.removeAllViews();
				detailContainer.addView(ExtraSettingsUi.body(this, userFacingErrorMessage(error)));
				MaterialButton retry = ExtraSettingsUi.tonalButton(this, R.string.mod_install_retry, R.drawable.ic_sync_24);
				retry.setOnClickListener(v -> showItemDetails(item));
				detailContainer.addView(retry, fullWidthTopMargin(12));
			}
		});
	}

	private void showDetailResult(SteamWorkshopCatalog.Detail detail) {
		SteamWorkshopCatalog.Item item = detail.getItem();
		lastDetailResult = detail;
		detailContainer.setTag(item);
		detailContainer.removeAllViews();
		LinearLayout hero = ExtraSettingsUi.horizontal(this);
		hero.setGravity(Gravity.TOP);
		ImageView preview = imageView(96, 96, 16);
		imageLoader.load(item.getPreviewUrl(), preview);
		preview.setOnClickListener(v -> showImageViewer(item.getPreviewUrl()));
		hero.addView(preview);
		LinearLayout texts = ExtraSettingsUi.vertical(this);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 16));
		hero.addView(texts, textParams);
		TextView title = ExtraSettingsUi.text(this, item.getTitle(), 22, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.NORMAL);
		title.setLineSpacing(ExtraSettingsUi.dp(this, 2), 1f);
		texts.addView(title);
		TextView author = ExtraSettingsUi.text(this, "", 14, ExtraSettingsUi.COLOR_PRIMARY, Typeface.BOLD);
		author.setMinimumHeight(ExtraSettingsUi.dp(this, 36));
		author.setGravity(Gravity.CENTER_VERTICAL);
		bindAuthor(author, item);
		texts.addView(author, fullWidthTopMargin(4));
		texts.addView(ExtraSettingsUi.caption(this, "#" + item.getPublishedFileId()), fullWidthTopMargin(2));
		detailContainer.addView(hero);
		ExtraSettingsUi.addCardSpacing(detailContainer, buildStatsRow(item));
		detailActions = ExtraSettingsUi.vertical(this);
		detailButtons = new ItemActions(true, false);
		refreshDetailActions(item);
		ExtraSettingsUi.addCardSpacing(detailContainer, detailActions);
		if (!detail.getScreenshotUrls().isEmpty()) {
			ExtraSettingsUi.addCardSpacing(detailContainer, buildScreenshotGallery(detail.getScreenshotUrls()));
		}
		if (!detail.getRequiredItems().isEmpty()) {
			ExtraSettingsUi.addCardSpacing(detailContainer, buildRequiredItemsCard(detail.getRequiredItems()));
		}
		ExtraSettingsUi.addCardSpacing(detailContainer, buildInfoCard(R.string.workshop_description_title, TextUtils.isEmpty(detail.getDescription()) ? getString(R.string.workshop_no_description) : detail.getDescription()));
		ExtraSettingsUi.addCardSpacing(detailContainer, buildDetailInfoGrid(item));
	}

	private View buildStatsRow(SteamWorkshopCatalog.Item item) {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.addView(statColumn(R.string.workshop_file_size_label, formatBytes(item.getFileSizeBytes())), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		row.addView(statColumn(R.string.workshop_subscriptions_label, formatCount(item.getSubscriptions())), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		row.addView(statColumn(R.string.workshop_views_label, formatCount(item.getViews())), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		return row;
	}

	private View statColumn(int labelRes, String value) {
		LinearLayout column = ExtraSettingsUi.vertical(this);
		column.setGravity(Gravity.CENTER_HORIZONTAL);
		TextView valueView = ExtraSettingsUi.text(this, value, 15, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		valueView.setGravity(Gravity.CENTER);
		column.addView(valueView);
		TextView label = ExtraSettingsUi.caption(this, getString(labelRes));
		label.setGravity(Gravity.CENTER);
		column.addView(label, fullWidthTopMargin(4));
		return column;
	}

	private void refreshDetailActions(SteamWorkshopCatalog.Item item) {
		detailActions.removeAllViews();
		if (!TextUtils.isEmpty(item.getModVersion())) {
			detailActions.addView(detailLine(R.string.mod_detail_version, item.getModVersion()));
		}
		SteamWorkshopLibrary.Entry entry = libraryReady ? findLibraryEntry(item.getPublishedFileId(), true) : null;
		if (entry != null) {
			List<ExtraSettingsRepository.ModEntry> mods = librarySnapshot.installedMods(entry);
			for (ExtraSettingsRepository.ModEntry mod : mods) {
				if (!TextUtils.isEmpty(mod.version)) detailActions.addView(detailLine(R.string.workshop_installed_version,
					mods.size() == 1 ? mod.version : mod.modId + " · " + mod.version));
			}
		}
		detailButtons.bind(item);
		detailActions.addView(detailButtons.row, fullWidthTopMargin(6));
		if (librarySnapshot.installState(entry) == WorkshopInstallState.INSTALLED) {
			MaterialButton source = ExtraSettingsUi.outlineButton(this, R.string.workshop_redownload_from, R.drawable.ic_sync_24);
			source.setOnClickListener(localClick(true, () -> showDownloadSources(item, entry)));
			detailActions.addView(source, fullWidthTopMargin(6));
		}
	}

	// The catalog and detail page share a stable action row. Only the primary control
	// changes during a transfer; in particular, don't steal a press on another button.
	private final class ItemActions {
		final LinearLayout row = ExtraSettingsUi.horizontal(SteamWorkshopActivity.this);
		private final boolean wide, compact;
		private final LinearLayout.LayoutParams primaryParams;
		private MaterialButton delete;
		private View primary, idle;
		private SteamWorkshopCatalog.Item item;
		private SteamWorkshopLibrary.Entry entry;
		private DownloadTask task;
		private int session, generation;
		private boolean ready, installed;

		ItemActions(boolean wide, boolean compact) {
			this.wide = wide;
			this.compact = compact;
			row.setGravity(Gravity.CENTER_VERTICAL | (wide ? Gravity.START : Gravity.END));
			int size = ExtraSettingsUi.dp(SteamWorkshopActivity.this, 48);
			primaryParams = wide ? weightedButtonParams(0) : new LinearLayout.LayoutParams(compact ? 0 : size, size, compact ? 1f : 0f);
			MaterialButton notes = libraryIconButton(R.drawable.ic_ms_history_24, R.string.workshop_change_notes);
			notes.setOnClickListener(v -> {
				if (item != null && generation == listGeneration) showChangeNotes(item.getPublishedFileId());
			});
			addCardButton(row, notes, compact);
		}

		void bind(SteamWorkshopCatalog.Item value) {
			String id = value.getPublishedFileId();
			SteamWorkshopLibrary.Entry record = libraryReady ? findLibraryEntry(id, wide) : null;
			boolean local = librarySnapshot.installState(record) == WorkshopInstallState.INSTALLED;
			DownloadTask active = libraryReady ? downloadTasks.get(id) : null;
			if (item != value || session != localSession || generation != listGeneration || ready != libraryReady
				|| entry != record || installed != local) {
				clear();
				item = value;
				entry = record;
				installed = local;
				ready = libraryReady;
				session = localSession;
				generation = listGeneration;
				if (installed) {
					if (delete == null) delete = libraryIconButton(R.drawable.ic_delete_24, R.string.workshop_delete_record_title);
					delete.setOnClickListener(localClick(true, () -> showDeleteDialog(Collections.singletonList(record), false)));
					addCardButton(row, delete, compact);
				}
			} else if (task == active) {
				return;
			}
			if (primary != null) row.removeView(primary);
			task = active;
			primary = task == null && idle != null ? idle : buildDownloadControl(value, wide);
			if (task == null) idle = primary;
			if (compact && primary instanceof MaterialButton) primary.setPadding(0, 0, 0, 0);
			row.addView(primary, wide ? 0 : -1, primaryParams);
		}

		void clear() {
			if (primary != null) row.removeView(primary);
			if (installed) {
				row.removeView(delete);
				delete.setOnClickListener(null);
			}
			installed = false;
			primary = idle = null;
			item = null;
			entry = null;
			task = null;
		}
	}

	private void addCardButton(LinearLayout actions, View button, boolean compact) {
		if (compact && button instanceof MaterialButton icon) {
			icon.setPadding(0, 0, 0, 0);
			icon.setIconPadding(0);
			actions.addView(icon, new LinearLayout.LayoutParams(0, ExtraSettingsUi.dp(this, 44), 1f));
		} else {
			actions.addView(button);
		}
	}

	private MaterialButton notesButton(String id) {
		MaterialButton notes = libraryIconButton(R.drawable.ic_ms_history_24, R.string.workshop_change_notes);
		notes.setOnClickListener(v -> showChangeNotes(id));
		return notes;
	}

	private void showChangeNotes(String id) {
		if (!isValidWorkshopPublishedFileId(id)) return;
		TextView body = ExtraSettingsUi.body(this, R.string.workshop_loading_notes);
		body.setTextIsSelectable(true);
		androidx.appcompat.app.AlertDialog dialog = ExtraSettingsUi.scrollableDialog(this, body)
			.setTitle(R.string.workshop_change_notes)
			.setNeutralButton(R.string.workshop_open_web, (d, which) -> openUrl("https://steamcommunity.com/sharedfiles/filedetails/changelog/"
				+ id + "?l=" + SteamWorkshopPreferences.getLanguage(this)))
			.setPositiveButton(android.R.string.ok, null).show();
		startWorkshopBackgroundThread("sts2-workshop-notes", () -> {
			try {
				String notes = catalog.loadChangeNotes(id);
				runOnUiThreadIfActive(() -> {
					if (dialog.isShowing()) body.setText(emptyToFallback(notes, getString(R.string.workshop_no_notes)));
				});
			} catch (Exception e) {
				runOnUiThreadIfActive(() -> {
					if (dialog.isShowing()) body.setText(getString(R.string.workshop_notes_error, userFacingErrorMessage(e)));
				});
			}
		});
	}

	private View buildDownloadControl(SteamWorkshopCatalog.Item item, boolean wide) {
		if (!libraryReady) {
			ProgressBar loading = new ProgressBar(this);
			loading.setContentDescription(getString(R.string.mod_list_loading));
			loading.setLayoutParams(new LinearLayout.LayoutParams(ExtraSettingsUi.dp(this, 48), ExtraSettingsUi.dp(this, 48)));
			return loading;
		}
		DownloadTask task = downloadTasks.get(item.getPublishedFileId());
		if (task != null && task.isActive()) {
			ActiveDownloadControl stop = new ActiveDownloadControl(task, null);
			if (!wide) return stop;
			LinearLayout wrapper = ExtraSettingsUi.horizontal(this);
			wrapper.setGravity(Gravity.CENTER);
			wrapper.addView(stop);
			return wrapper;
		}
		SteamWorkshopLibrary.Entry entry = findLibraryEntry(item.getPublishedFileId(), wide);
		boolean localInstalled = !librarySnapshot.installedMods(entry).isEmpty();
		boolean updateAvailable = entry != null && localInstalled && hasWorkshopUpdate(item, entry);
		if (entry != null && localInstalled && !updateAvailable) {
			MaterialButton details = wide
				? ExtraSettingsUi.outlineButton(this, R.string.workshop_view_details, R.drawable.ic_info_24)
				: ExtraSettingsUi.iconButton(this, R.drawable.ic_info_24);
			details.setContentDescription(getString(R.string.workshop_view_details));
			details.setOnClickListener(localClick(true, () -> showInstalledWorkshopModDetails(item, entry)));
			if (!wide) {
				details.setMinWidth(ExtraSettingsUi.dp(this, 48));
				details.setMinimumWidth(ExtraSettingsUi.dp(this, 48));
			}
			return details;
		}
		int labelRes = entry == null
			? R.string.workshop_download_and_import
			: (localInstalled ? R.string.workshop_redownload : R.string.workshop_download_again);
		MaterialButton download = wide
			? ExtraSettingsUi.filledButton(this, labelRes, R.drawable.ic_download_24)
			: ExtraSettingsUi.iconButton(this, R.drawable.ic_download_24);
		download.setContentDescription(getString(labelRes));
		download.setOnClickListener(localClick(true, () -> {
			if (updateAvailable) {
				downloadWorkshopUpdate(entry, item);
			} else {
				downloadAndImport(item);
			}
		}));
		if (!wide) {
			download.setMinWidth(ExtraSettingsUi.dp(this, 48));
			download.setMinimumWidth(ExtraSettingsUi.dp(this, 48));
		}
		return download;
	}

	// A RecyclerView bind may outlive the local session or subscription page that produced it.
	private View.OnClickListener localClick(boolean catalogItem, Runnable action) {
		int session = localSession;
		int generation = listGeneration;
		return v -> { if (localSessionReady(session) && (!catalogItem || generation == listGeneration)) action.run(); };
	}

	private SteamWorkshopLibrary.Entry findLibraryEntry(String publishedFileId, boolean detail) {
		if (!detail || detailRecordKey == null) return librarySnapshot.byId.get(publishedFileId);
		SteamWorkshopLibrary.Entry entry = librarySnapshot.byKey.get(detailRecordKey);
		return entry != null && publishedFileId.equals(entry.publishedFileId) ? entry : null;
	}

	private void showInstalledWorkshopModDetails(SteamWorkshopCatalog.Item item, SteamWorkshopLibrary.Entry entry) {
		showInstalledWorkshopModDetails(item, entry, null);
	}

	private void showInstalledWorkshopModDetails(SteamWorkshopCatalog.Item item, SteamWorkshopLibrary.Entry entry, ExtraSettingsRepository.ModEntry selected) {
		int generation = detailGeneration;
		int session = localSession;
		this.<Runnable>runOperation(() -> {
			SteamWorkshopLibrary.Entry live = currentLibraryEntry(entry);
			requireLocalSession(session);
			SteamWorkshopLibrary.Scope scope = library.getCurrentScope();
			requireLocalSession(session);
			List<ExtraSettingsRepository.ModEntry> installed = findInstalledModsForWorkshop(live, scope);
			if (selected != null) installed.removeIf(mod -> !mod.modId.equals(selected.modId) || !mod.relativePath.equals(selected.relativePath));
			if (installed.isEmpty()) return () -> {
				requestLibraryRefresh();
				showMessage(getString(R.string.workshop_installed_mod_missing));
			};
			if (installed.size() > 1) return () -> showInstalledWorkshopModChoices(item, entry, installed);
			ExtraSettingsRepository.ModEntry mod = installed.get(0);
			boolean enabled = isLocalModEnabled(mod);
			return () -> showLocalModDetails(mod, enabled);
		}, display -> { if (generation == detailGeneration) display.run(); });
	}

	private void showInstalledWorkshopModChoices(SteamWorkshopCatalog.Item item, SteamWorkshopLibrary.Entry entry, List<ExtraSettingsRepository.ModEntry> installed) {
		int session = localSession;
		String[] labels = new String[installed.size()];
		for (int i = 0; i < installed.size(); i++) {
			ExtraSettingsRepository.ModEntry mod = installed.get(i);
			labels[i] = mod.displayName + "  ·  " + mod.modId;
		}
		localActionDialog = new MaterialAlertDialogBuilder(this)
			.setTitle(item.getTitle())
			.setItems(labels, (dialog, which) -> {
				if (localSessionReady(session)) showInstalledWorkshopModDetails(item, entry, installed.get(which));
			})
			.setNegativeButton(android.R.string.cancel, null)
			.show();
	}

	private SteamWorkshopLibrary.Entry currentLibraryEntry(SteamWorkshopLibrary.Entry target) {
		if (target != null) {
			for (SteamWorkshopLibrary.Entry entry : library.listEntries()) {
				if (entry.sameInstallation(target)) return entry;
			}
		}
		return null;
	}

	private List<ExtraSettingsRepository.ModEntry> findInstalledModsForWorkshop(SteamWorkshopLibrary.Entry entry, SteamWorkshopLibrary.Scope scope) {
		List<ExtraSettingsRepository.ModEntry> matches = new ArrayList<>();
		if (entry == null || TextUtils.isEmpty(entry.installedRootPath)) {
			return matches;
		}
		if (!entryBelongsToScope(entry, scope)) {
			return matches;
		}
		Set<String> seenManifestPaths = new LinkedHashSet<>();
		for (String line : entry.installedRootPath.split("\\n")) {
			String trimmed = line == null ? "" : line.trim();
			if (TextUtils.isEmpty(trimmed)) {
				continue;
			}
			File installRoot = new File(trimmed);
			if (!isInstallPathUnder(installRoot, scope.rootDir)) {
				continue;
			}
			for (ExtraSettingsRepository.ModEntry mod : repository.listInstalledModManifestsUnder(installRoot)) {
				String manifestPath = mod.manifestFile == null ? mod.relativePath : mod.manifestFile.getAbsolutePath();
				if (seenManifestPaths.add(manifestPath)) {
					matches.add(mod);
				}
			}
		}
		return matches;
	}

	private boolean entryBelongsToScope(SteamWorkshopLibrary.Entry entry, SteamWorkshopLibrary.Scope scope) {
		if (entry == null || scope == null) return false;
		if (scope.key.equals(entry.scopeKey)) return true;
		if (!"legacy".equals(entry.scopeKey)) return false;
		File root = firstInstalledRoot(entry.installedRootPath);
		return isInstallPathUnder(root, scope.rootDir);
	}

	private File resolveInstallRoot(SteamWorkshopLibrary.Entry entry, SteamWorkshopLibrary.Scope scope) {
		if (!entryBelongsToScope(entry, scope)) return null;
		if (scope != null && scope.key.equals(entry.scopeKey) && !TextUtils.isEmpty(entry.installedRelativePath)) {
			File relative = new File(scope.rootDir, entry.installedRelativePath);
			if (isInstallPathUnder(relative, scope.rootDir)) return relative;
		}
		File root = firstInstalledRoot(entry.installedRootPath);
		return isInstallPathUnder(root, scope.rootDir) ? root : null;
	}

	private File firstInstalledRoot(String installedRootPath) {
		if (TextUtils.isEmpty(installedRootPath)) return null;
		for (String line : installedRootPath.split("\\n")) {
			String trimmed = line == null ? "" : line.trim();
			if (!TextUtils.isEmpty(trimmed)) return new File(trimmed);
		}
		return null;
	}

	private boolean isInstallPathUnder(File file, File ancestor) {
		if (file == null || ancestor == null) return false;
		try {
			String filePath = file.getCanonicalPath();
			String ancestorPath = ancestor.getCanonicalPath();
			return filePath.startsWith(ancestorPath + File.separator);
		} catch (IOException ignored) {
			return false;
		}
	}

	private void showLocalModDetails(ExtraSettingsRepository.ModEntry entry, boolean enabled) {
		StringBuilder message = new StringBuilder();
		appendLine(message, getString(R.string.mod_detail_status), enabled ? getString(R.string.mod_enabled) : getString(R.string.mod_disabled));
		appendLine(message, "ID", entry.modId);
		appendLine(message, getString(R.string.mod_detail_category), displayModCategory(entry));
		appendLine(message, getString(R.string.mod_detail_version), entry.version);
		appendLine(message, getString(R.string.mod_detail_author), entry.authors);
		appendLine(message, getString(R.string.mod_detail_files), getString(R.string.mod_detail_files_format, entry.hasPck ? "PCK" : "—", entry.hasDll ? "DLL" : "—"));
		appendLine(message, getString(R.string.mod_detail_dependencies), entry.dependencyLabels.isEmpty() ? "—" : TextUtils.join(", ", entry.dependencyLabels));
		appendLine(message, getString(R.string.mod_detail_path), entry.relativePath);
		if (!TextUtils.isEmpty(entry.description)) {
			message.append('\n').append(entry.description);
		}
		localActionDialog = new MaterialAlertDialogBuilder(this)
			.setTitle(entry.displayName)
			.setMessage(message.toString().trim())
			.setPositiveButton(android.R.string.ok, null)
			.show();
	}

	private boolean isLocalModEnabled(ExtraSettingsRepository.ModEntry entry) throws Exception {
		// Only this ID is being displayed. Never scan the whole MOD root or persist a partial profile.
		ExtraSettingsRepository.ModProfileState state = repository.loadModProfileStateForDisplay(repository.loadSettingsJson(), Collections.singletonList(entry));
		for (ExtraSettingsRepository.ModProfile profile : state.profiles) {
			if (profile.id.equals(state.activeProfileId)) return profile.enabledModIds.contains(entry.modId);
		}
		return true;
	}

	private String displayModCategory(ExtraSettingsRepository.ModEntry entry) {
		if (!TextUtils.isEmpty(entry.category)) {
			return entry.category;
		}
		if (!entry.hasPck && !entry.hasDll) {
			return getString(R.string.mod_category_missing_files);
		}
		String probe = (entry.modId + " " + entry.displayName + " " + entry.category + " " + entry.relativePath).toLowerCase(Locale.ROOT);
		if (probe.contains("lib") || probe.contains("library") || probe.contains("api") || (entry.hasDll && !entry.hasPck)) {
			return getString(R.string.mod_category_library);
		}
		return getString(R.string.mod_category_content);
	}

	private void appendLine(StringBuilder builder, String label, String value) {
		builder.append(label).append(": ").append(emptyToDash(value)).append('\n');
	}

	private boolean hasWorkshopUpdate(SteamWorkshopCatalog.Item item, SteamWorkshopLibrary.Entry entry) {
		if (item == null || entry == null) {
			return false;
		}
		long remoteUpdatedAtMs = Math.max(0L, item.getTimeUpdatedEpochSeconds() * 1000L);
		if (remoteUpdatedAtMs <= 0L && entry.remoteUpdatedAtMs > 0L) {
			remoteUpdatedAtMs = entry.remoteUpdatedAtMs;
		}
		return entry.hasRemoteUpdate(remoteUpdatedAtMs);
	}

	private final class ActiveDownloadControl extends FrameLayout {
		final DownloadTask task;
		private final ProgressRingDrawable ring = new ProgressRingDrawable(ExtraSettingsUi.COLOR_PRIMARY, ExtraSettingsUi.COLOR_SURFACE_VARIANT);
		private final TextView progressText;
		private String displayedMessage;
		private int displayedPercent;

		ActiveDownloadControl(DownloadTask task, TextView progressText) {
			super(SteamWorkshopActivity.this);
			this.task = task;
			this.progressText = progressText;
			int size = ExtraSettingsUi.dp(getContext(), 48);
			setLayoutParams(new LinearLayout.LayoutParams(size, size));
			setBackground(ring);
			setFocusable(true);
			setContentDescription(getString(R.string.workshop_cancel_download));
			setOnClickListener(localClick(false, () -> {
				if (downloadTasks.get(task.publishedFileId) == task) cancelDownload(task.publishedFileId);
			}));
			ExtraSettingsUi.applyRipple(this);
			View square = new View(getContext());
			GradientDrawable background = new GradientDrawable();
			background.setColor(ExtraSettingsUi.COLOR_PRIMARY);
			background.setCornerRadius(ExtraSettingsUi.dp(getContext(), 2));
			square.setBackground(background);
			int squareSize = ExtraSettingsUi.dp(getContext(), 15);
			addView(square, new FrameLayout.LayoutParams(squareSize, squareSize, Gravity.CENTER));
		}

		@Override protected void onAttachedToWindow() {
			super.onAttachedToWindow();
			attachedDownloads.add(this);
			refresh();
		}

		@Override protected void onDetachedFromWindow() {
			attachedDownloads.remove(this);
			ring.setIndeterminate(false);
			super.onDetachedFromWindow();
		}

		void refresh() {
			if (!isShown() || downloadTasks.get(task.publishedFileId) != task) return;
			ring.setProgress(task.percent);
			ring.setIndeterminate(task.indeterminate);
			if (progressText == null) return;
			int percent = task.indeterminate ? -1 : task.percent;
			if (displayedPercent == percent && TextUtils.equals(displayedMessage, task.message)) return;
			displayedPercent = percent;
			displayedMessage = task.message;
			progressText.setText(downloadProgressLine(task));
		}
	}

	private View buildScreenshotGallery(List<String> urls) {
		HorizontalScrollView scroll = new HorizontalScrollView(this);
		scroll.setHorizontalScrollBarEnabled(false);
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		scroll.addView(row, new HorizontalScrollView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		for (String url : urls) {
			ImageView image = imageView(150, 88, 14);
			imageLoader.load(url, image);
			LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ExtraSettingsUi.dp(this, 150), ExtraSettingsUi.dp(this, 88));
			params.setMarginEnd(ExtraSettingsUi.dp(this, 10));
			row.addView(image, params);
			image.setOnClickListener(v -> showImageViewer(url));
		}
		return scroll;
	}

	private View buildRequiredItemsCard(List<SteamWorkshopCatalog.RequiredItem> requiredItems) {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setRadius(ExtraSettingsUi.dp(this, 16));
		card.setStrokeWidth(0);
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.addView(ExtraSettingsUi.sectionTitle(this, R.string.workshop_required_items_title));
		content.addView(ExtraSettingsUi.caption(this, getString(R.string.workshop_required_items_hint)), fullWidthTopMargin(4));
		List<SteamWorkshopCatalog.RequiredItem> visible = requiredItems.size() > 8 ? requiredItems.subList(0, 8) : requiredItems;
		for (SteamWorkshopCatalog.RequiredItem required : visible) {
			content.addView(buildRequiredItemRow(required), fullWidthTopMargin(8));
		}
		if (requiredItems.size() > visible.size()) {
			content.addView(ExtraSettingsUi.caption(this, getString(R.string.workshop_required_items_more, requiredItems.size() - visible.size())), fullWidthTopMargin(8));
		}
		return card;
	}

	private View buildRequiredItemRow(SteamWorkshopCatalog.RequiredItem required) {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.setPadding(ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 8));
		GradientDrawable background = new GradientDrawable();
		background.setColor(ExtraSettingsUi.COLOR_SURFACE_VARIANT);
		background.setCornerRadius(ExtraSettingsUi.dp(this, 12));
		row.setBackground(background);
		ExtraSettingsUi.applyRipple(row);
		ImageView thumb = imageView(40, 40, 8);
		imageLoader.load(required.getPreviewUrl(), thumb);
		row.addView(thumb);
		LinearLayout texts = ExtraSettingsUi.vertical(this);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 12));
		row.addView(texts, textParams);
		TextView title = ExtraSettingsUi.text(this, required.getTitle(), 14, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		title.setMaxLines(1);
		title.setEllipsize(TextUtils.TruncateAt.END);
		texts.addView(title);
		texts.addView(ExtraSettingsUi.caption(this, "#" + required.getPublishedFileId()), fullWidthTopMargin(2));
		row.addView(ExtraSettingsUi.icon(this, R.drawable.ic_open_in_new_24, ExtraSettingsUi.COLOR_PRIMARY, 20));
		row.setOnClickListener(v -> openUrl(required.getWorkshopUrl()));
		return row;
	}

	private View buildInfoCard(int titleRes, String bodyText) {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setRadius(ExtraSettingsUi.dp(this, 16));
		card.setStrokeWidth(0);
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.addView(ExtraSettingsUi.sectionTitle(this, titleRes));
		TextView body = ExtraSettingsUi.body(this, bodyText);
		body.setLineSpacing(ExtraSettingsUi.dp(this, 3), 1f);
		content.addView(body, fullWidthTopMargin(10));
		return card;
	}

	private View buildDetailInfoGrid(SteamWorkshopCatalog.Item item) {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setRadius(ExtraSettingsUi.dp(this, 16));
		card.setStrokeWidth(0);
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.addView(ExtraSettingsUi.sectionTitle(this, R.string.workshop_details_info_title));
		content.addView(detailLine(R.string.workshop_created_label, formatDate(item.getTimeCreatedEpochSeconds() * 1000L)), fullWidthTopMargin(10));
		if (!item.getTags().isEmpty()) content.addView(detailLine(R.string.workshop_tags, TextUtils.join(", ", item.getTags())), fullWidthTopMargin(8));
		content.addView(detailLine(R.string.workshop_updated_label, formatDate(item.getTimeUpdatedEpochSeconds() * 1000L)), fullWidthTopMargin(10));
		content.addView(detailLine(R.string.workshop_file_size_label, formatBytes(item.getFileSizeBytes())), fullWidthTopMargin(8));
		content.addView(detailLine(R.string.workshop_published_file_id, item.getPublishedFileId()), fullWidthTopMargin(8));
		return card;
	}

	private View detailLine(int labelRes, String value) {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.addView(ExtraSettingsUi.text(this, getString(labelRes), 13, ExtraSettingsUi.COLOR_MUTED, Typeface.NORMAL), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		TextView text = ExtraSettingsUi.text(this, value, 13, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		text.setGravity(Gravity.END);
		row.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		return row;
	}

	private void showDownloads() {
		showScreen(SCREEN_DOWNLOADS);
		applyDownloadFilters();
	}

	private LinearLayout buildSelectionBar() {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		MaterialButton close = libraryIconButton(R.drawable.ic_close_24, R.string.mod_clear_selection);
		close.setOnClickListener(v -> { downloads.endSelection(); renderDownloads(); });
		row.addView(close);
		selectionCount = ExtraSettingsUi.text(this, "", 17, ExtraSettingsUi.COLOR_PRIMARY, Typeface.BOLD);
		row.addView(selectionCount, weightedButtonParams(6));
		MaterialButton selectAll = libraryIconButton(R.drawable.ic_ms_select_all_24, R.string.mod_select_all);
		selectAll.setOnClickListener(v -> { downloads.toggleAll(); renderDownloads(); });
		row.addView(selectAll);
		downloadSelected = libraryIconButton(R.drawable.ic_download_24, R.string.workshop_download_selected);
		downloadSelected.setOnClickListener(v -> {
			if (!libraryReady || downloads.selected.isEmpty()) return;
			downloadSelection();
		});
		row.addView(downloadSelected);
		deleteSelected = libraryIconButton(R.drawable.ic_delete_24, R.string.workshop_delete_selected);
		deleteSelected.setOnClickListener(v -> showDeleteDialog(new ArrayList<>(downloads.selected.values()), false));
		row.addView(deleteSelected);
		return row;
	}

	private void showDownloadOptions(View anchor) {
		PopupMenu popup = new PopupMenu(this, anchor, Gravity.END);
		popup.setForceShowIcon(true);
		Menu menu = popup.getMenu();
		MenuItem select = menu.add(R.string.workshop_select);
		MaterialSymbols.applyMenuIcon(this, select, R.drawable.ic_ms_select_all_24, ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT, 24);
		select.setOnMenuItemClickListener(item -> {
			if (!libraryReady || downloads.visible.stream().noneMatch(downloads::selectable)) {
				showMessage(getString(R.string.workshop_nothing_selectable));
			} else {
				downloads.selecting = true;
				renderDownloads();
			}
			return true;
		});
		addDownloadChoices(menu, R.drawable.ic_tune_24, R.string.workshop_filter_status,
			WorkshopDownloads.Filter.values(), downloads.filter, value -> getString(value.label), value -> {
				downloads.filter = value;
				applyDownloadFilters();
			});
		addDownloadChoices(menu, R.drawable.ic_sort_24, R.string.workshop_sort_title,
			WorkshopDownloads.Sort.values(), downloads.sort, value -> getString(value.label), value -> {
				downloads.sort = value;
				SteamWorkshopPreferences.setChoice(this, "downloads_sort", value);
				applyDownloadFilters();
			});
		addDownloadChoices(menu, R.drawable.ic_ms_history_24, R.string.workshop_installed_time,
			SteamWorkshopCatalog.TimeWindow.values(), downloads.window, this::timeWindowLabel, value -> {
				downloads.window = value;
				SteamWorkshopPreferences.setChoice(this, "downloads_time", value);
				applyDownloadFilters();
			});
		addDownloadChoices(menu, R.drawable.ic_ms_grid_view_24, R.string.workshop_layout,
			WorkshopLayouts.Layout.values(), WorkshopLayouts.current(this, "downloads"), value -> getString(value.label), value -> {
				WorkshopLayouts.save(this, "downloads", value);
				updateGrid(downloadsList, "downloads");
			});

		List<SteamWorkshopLibrary.Entry> missing = new ArrayList<>();
		if (libraryReady) {
			for (SteamWorkshopLibrary.Entry entry : librarySnapshot.entries) {
				if (librarySnapshot.installState(entry) == WorkshopInstallState.MISSING) missing.add(entry);
			}
		}
		MenuItem clear = menu.add(getString(R.string.workshop_clear_missing, missing.size()));
		MaterialSymbols.applyMenuIcon(this, clear, R.drawable.ic_delete_24,
			missing.isEmpty() ? ExtraSettingsUi.COLOR_MUTED : ExtraSettingsUi.COLOR_ERROR, 24);
		clear.setOnMenuItemClickListener(item -> {
			if (missing.isEmpty()) showMessage(getString(R.string.workshop_nothing_missing));
			else showDeleteDialog(missing, true);
			return true;
		});
		popup.show();
	}

	private <T extends Enum<T>> void addDownloadChoices(Menu menu, int icon, int title, T[] options, T current,
		java.util.function.Function<T, String> label, java.util.function.Consumer<T> apply) {
		SpannableStringBuilder summary = new SpannableStringBuilder(getString(title))
			.append(" · " + label.apply(current), new ForegroundColorSpan(ExtraSettingsUi.COLOR_PRIMARY), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
		SubMenu choices = menu.addSubMenu(summary).setHeaderTitle(title);
		MaterialSymbols.applyMenuIcon(this, choices.getItem(), icon, ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT, 24);
		for (T option : options) {
			choices.add(label.apply(option)).setChecked(option == current).setOnMenuItemClickListener(item -> {
				if (option != current) apply.accept(option);
				return true;
			});
		}
		choices.setGroupCheckable(Menu.NONE, true, true);
	}

	private void applyDownloadFilters() {
		downloads.refresh(System.currentTimeMillis());
		renderDownloads();
	}

	private void renderDownloads() {
		if (downloadsAdapter == null) return;
		downloadsBar.setVisibility(downloads.selecting ? View.GONE : View.VISIBLE);
		selectionBar.setVisibility(downloads.selecting ? View.VISIBLE : View.GONE);
		if (downloads.selecting) {
			selectionCount.setText(getString(R.string.mod_selected_count_format, downloads.selected.size()));
			downloadSelected.setEnabled(!downloads.selected.isEmpty());
			deleteSelected.setEnabled(!downloads.selected.isEmpty());
		} else {
			downloadsTitle.setText(downloads.query.isEmpty() ? getString(R.string.workshop_downloads_title) : downloads.query);
		}
		downloadsAdapter.submitRows(buildDownloadRows());
	}

	private List<DownloadRow> buildDownloadRows() {
		List<DownloadRow> rows = new ArrayList<>();
		if (!libraryReady) {
			rows.add(DownloadRow.simple(DownloadRow.TYPE_LOADING, "library-loading"));
			return rows;
		}
		rows.add(DownloadRow.simple(DownloadRow.TYPE_DOWNLOADED_HEADER, "downloaded-header"));
		if (librarySnapshot.entries.isEmpty()) {
			rows.add(DownloadRow.simple(DownloadRow.TYPE_LIBRARY_EMPTY, "library-empty"));
		} else if (downloads.visible.isEmpty()) {
			rows.add(DownloadRow.simple(DownloadRow.TYPE_NO_MATCH, "library-filtered"));
		} else {
			for (SteamWorkshopLibrary.Entry entry : downloads.visible) rows.add(DownloadRow.entry(entry, downloads));
		}
		return rows;
	}

	private void renderTransferRows() {
		if (!libraryReady) return;
		if (downloadTasks.isEmpty() && pendingDownloadQueue.isEmpty()) {
			transfersAdapter.submitRows(null);
			return;
		}
		List<DownloadRow> rows = new ArrayList<>(1 + downloadTasks.size() + pendingDownloadQueue.size());
		rows.add(DownloadRow.simple(DownloadRow.TYPE_ACTIVE_HEADER, "active-header"));
		for (DownloadTask task : downloadTasks.values()) rows.add(DownloadRow.active(task));
		for (PendingDownload request : pendingDownloadQueue) rows.add(DownloadRow.pending(request));
		transfersAdapter.submitRows(rows);
	}

	private View buildDownloadedSectionHeader(List<SteamWorkshopLibrary.Entry> entries) {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		LinearLayout summary = ExtraSettingsUi.vertical(this);
		row.addView(summary, weightedButtonParams(0));
		TextView title = ExtraSettingsUi.sectionTitle(this, R.string.workshop_downloaded_section);
		title.setText(title.getText() + " · " + entries.size());
		summary.addView(title);
		if (downloads.filter != WorkshopDownloads.Filter.ALL || downloads.window != SteamWorkshopCatalog.TimeWindow.ALL_TIME || !downloads.query.isEmpty()) {
			summary.addView(ExtraSettingsUi.caption(this, getString(downloads.filter.label) + " · " + timeWindowLabel(downloads.window)));
			if (!downloads.selecting) {
				MaterialButton clear = libraryIconButton(R.drawable.ic_close_24, R.string.workshop_reset_filters);
				clear.setOnClickListener(v -> {
					downloads.query = "";
					downloads.filter = WorkshopDownloads.Filter.ALL;
					downloads.window = SteamWorkshopCatalog.TimeWindow.ALL_TIME;
					SteamWorkshopPreferences.setChoice(this, "downloads_time", downloads.window);
					applyDownloadFilters();
				});
				row.addView(clear);
			}
		}
		int updatable = 0;
		if (!downloads.selecting) {
			for (SteamWorkshopLibrary.Entry entry : entries) {
				if (WorkshopDownloads.Filter.UPDATES.matches(entry, librarySnapshot.installState(entry))) updatable++;
			}
		}
		if (updatable > 0) {
			MaterialButton updateAll = ExtraSettingsUi.textButton(this, getString(R.string.workshop_update_all, updatable), R.drawable.ic_sync_24);
			updateAll.setOnClickListener(localClick(false, () -> queueDownloads(updatableEntries(downloads.visible))));
			row.addView(updateAll);
		}
		return row;
	}

	private List<SteamWorkshopLibrary.Entry> updatableEntries(List<SteamWorkshopLibrary.Entry> entries) {
		List<SteamWorkshopLibrary.Entry> updatable = new ArrayList<>();
		for (SteamWorkshopLibrary.Entry entry : entries) {
			if (WorkshopDownloads.Filter.UPDATES.matches(entry, librarySnapshot.installState(entry))) {
				updatable.add(entry);
			}
		}
		return updatable;
	}

	private void downloadSelection() {
		List<SteamWorkshopLibrary.Entry> selected = new ArrayList<>(downloads.selected.values());
		Set<SteamWorkshopLibrary.Entry> missing = new LinkedHashSet<>();
		boolean stationEnabled = SteamWorkshopPreferences.isSupplyStationEnabled(this);
		for (SteamWorkshopLibrary.Entry entry : selected) {
			if (!stationEnabled && SpireSupplyStationClient.SOURCE.equals(entry.resolutionSource)) {
				showError(new IOException(getString(R.string.workshop_supply_station_disabled_update)));
				return;
			}
			if (librarySnapshot.installState(entry) != WorkshopInstallState.INSTALLED) missing.add(entry);
		}
		if (!missing.isEmpty() && busy) {
			showMessage(getString(R.string.workshop_operation_busy));
			return;
		}
		downloads.endSelection();
		renderDownloads();
		if (missing.isEmpty()) {
			queueDownloads(selected);
			return;
		}
		checkReinstallPrerequisites(selected, missing);
	}

	private void checkReinstallPrerequisites(List<SteamWorkshopLibrary.Entry> selected, Set<SteamWorkshopLibrary.Entry> missing) {
		int session = localSession;
		showMessage(getString(R.string.workshop_status_checking_prerequisites));
		runOperation(() -> {
			Map<String, SteamWorkshopCatalog.Item> itemsById = new LinkedHashMap<>();
			for (SteamWorkshopLibrary.Entry entry : missing) {
				if (!itemsById.containsKey(entry.publishedFileId)) itemsById.put(entry.publishedFileId, entryToItem(entry));
			}
			Map<String, List<SteamWorkshopCatalog.RequiredItem>> details = catalog.loadPrerequisiteBatch(
				new ArrayList<>(itemsById.values()), () -> requireLocalSession(session));
			requireLocalSession(session);
			Map<String, SteamWorkshopCatalog.RequiredItem> dependencies = new LinkedHashMap<>();
			for (List<SteamWorkshopCatalog.RequiredItem> items : details.values()) {
				for (SteamWorkshopCatalog.RequiredItem required : items) dependencies.put(required.getPublishedFileId(), required);
			}
			Map<String, SteamWorkshopCatalog.RequiredItem> absent = new LinkedHashMap<>();
			for (SteamWorkshopCatalog.RequiredItem required : findMissingRequiredItems(new ArrayList<>(dependencies.values()), session)) {
				absent.put(required.getPublishedFileId(), required);
			}
			return (Runnable) () -> confirmDownloadSelection(selected, missing, details, absent, session);
		}, Runnable::run, error -> {
			WorkshopFailures.report("prerequisites", null, false, error);
			boolean stationOnly = missing.stream().allMatch(entry -> SpireSupplyStationClient.SOURCE.equals(entry.resolutionSource));
			showPrerequisiteFailure(session, () -> checkReinstallPrerequisites(selected, missing),
				R.string.workshop_download_selected, stationOnly ? () -> queueDownloads(selected) : null);
		}, false);
	}

	private void showPrerequisiteFailure(int session, Runnable retry, int overrideLabel, Runnable downloadOnly) {
		boolean station = downloadOnly != null && SteamWorkshopPreferences.isSupplyStationEnabled(this);
		MaterialAlertDialogBuilder dialog = new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.workshop_supply_station_prerequisites_title)
			.setMessage(station ? R.string.workshop_supply_station_prerequisites_failed : R.string.workshop_prerequisites_retry)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(R.string.mod_install_retry, (d, which) -> {
				if (localSessionReady(session)) retry.run();
			});
		if (station) dialog.setNeutralButton(overrideLabel, (d, which) -> {
			if (localSessionReady(session) && SteamWorkshopPreferences.isSupplyStationEnabled(this)) downloadOnly.run();
		});
		localActionDialog = dialog.show();
	}

	private static String requestKey(PendingDownload request) {
		return request.item.getPublishedFileId() + ":" + usesSupplyStation(request.selectedOption) + ":" + request.selectedOption.getBranch();
	}

	private void confirmDownloadSelection(List<SteamWorkshopLibrary.Entry> selected, Set<SteamWorkshopLibrary.Entry> missing,
		Map<String, List<SteamWorkshopCatalog.RequiredItem>> details, Map<String, SteamWorkshopCatalog.RequiredItem> absent, int session) {
		Map<String, PendingDownload> prerequisites = new LinkedHashMap<>();
		List<PendingDownload> requests = new ArrayList<>();
		for (SteamWorkshopLibrary.Entry entry : selected) {
			PendingDownload request = pendingWorkshopUpdate(entryToItem(entry), entry);
			requests.add(request);
			List<SteamWorkshopCatalog.RequiredItem> items = details.get(entry.publishedFileId);
			if (items == null || !missing.contains(entry)) continue;
			for (SteamWorkshopCatalog.RequiredItem required : items) {
				SteamWorkshopCatalog.RequiredItem dependency = absent.get(required.getPublishedFileId());
				if (dependency == null) continue;
				PendingDownload prerequisite = new PendingDownload(dependency.toItem(), request.selectedOption, false);
				prerequisites.put(requestKey(prerequisite), prerequisite);
			}
		}
		for (PendingDownload request : requests) prerequisites.remove(requestKey(request));
		if (prerequisites.isEmpty()) {
			enqueueBatch(requests);
			return;
		}
		StringBuilder names = new StringBuilder();
		for (PendingDownload request : prerequisites.values()) names.append(request.item.getTitle()).append(" · ").append(request.selectedOption.getBranch()).append('\n');
		localActionDialog = new MaterialAlertDialogBuilder(this).setTitle(R.string.workshop_required_missing_title)
			.setMessage(names.toString().trim()).setNegativeButton(android.R.string.cancel, null)
			.setNeutralButton(R.string.workshop_download_selected, (d, which) -> {
				if (localSessionReady(session)) enqueueBatch(requests);
			}).setPositiveButton(R.string.workshop_download_required_and_current, (d, which) -> {
				if (!localSessionReady(session)) return;
				requests.addAll(0, prerequisites.values());
				enqueueBatch(requests);
			}).show();
	}

	private void queueDownloads(List<SteamWorkshopLibrary.Entry> entries) {
		List<PendingDownload> requests = new ArrayList<>(entries.size());
		for (SteamWorkshopLibrary.Entry entry : entries) requests.add(pendingWorkshopUpdate(entryToItem(entry), entry));
		enqueueBatch(requests);
	}

	private void enqueueBatch(List<PendingDownload> requests) {
		if (!libraryReady) return;
		int added = 0;
		for (PendingDownload request : requests) {
			if (isDownloadRequested(request)) continue;
			pendingDownloadQueue.add(request);
			added++;
		}
		if (added == 0) return;
		showMessage(getString(R.string.workshop_download_queue_started, added));
		pumpDownloadQueue();
	}


	private View buildPendingDownloadRow(PendingDownload request) {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.addView(ExtraSettingsUi.icon(this, R.drawable.ic_ms_history_24, ExtraSettingsUi.COLOR_MUTED, 20));
		String branch = emptyToFallback(request.selectedOption.getBranch(), getString(R.string.workshop_download_branch_ask_short));
		TextView title = ExtraSettingsUi.caption(this, getString(R.string.workshop_waiting, request.item.getTitle(), branch));
		title.setMaxLines(2);
		title.setEllipsize(TextUtils.TruncateAt.END);
		row.addView(title, weightedButtonParams(12));
		MaterialButton cancel = libraryIconButton(R.drawable.ic_close_24, R.string.workshop_cancel_download);
		cancel.setOnClickListener(localClick(false, () -> cancelQueuedDownload(request)));
		row.addView(cancel);
		return row;
	}

	private View buildActiveDownloadCard(DownloadTask task) {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setRadius(ExtraSettingsUi.dp(this, 16));
		card.setStrokeWidth(0);
		card.setCardBackgroundColor(ExtraSettingsUi.COLOR_SURFACE_CONTAINER);
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		if (!tiled(downloadsList)) {
			ImageView thumb = imageView(56, 56, 12);
			imageLoader.load(task.item.getPreviewUrl(), thumb);
			row.addView(thumb);
		}
		LinearLayout texts = ExtraSettingsUi.vertical(this);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 12));
		row.addView(texts, textParams);
		TextView title = ExtraSettingsUi.text(this, task.item.getTitle(), 15, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		title.setMaxLines(2);
		title.setEllipsize(TextUtils.TruncateAt.END);
		texts.addView(title);
		TextView progressText = ExtraSettingsUi.caption(this, "");
		texts.addView(progressText, fullWidthTopMargin(5));
		row.addView(new ActiveDownloadControl(task, progressText));
		content.addView(row);
		return card;
	}

	private View buildLibraryEntryCard(DownloadRow row) {
		SteamWorkshopLibrary.Entry entry = row.entry;
		boolean tile = tiled(downloadsList);
		boolean selectable = downloads.selectable(entry);
		WorkshopInstallState state = librarySnapshot.installState(entry);
		boolean installed = state == WorkshopInstallState.INSTALLED;
		boolean update = installed && "available".equals(entry.updateStatus);
		MaterialCardView card = ExtraSettingsUi.clickableCard(this);
		card.setRadius(ExtraSettingsUi.dp(this, 16));
		card.setStrokeWidth(row.selected ? ExtraSettingsUi.dp(this, 2) : 0);
		card.setStrokeColor(ExtraSettingsUi.COLOR_PRIMARY);
		card.setCardBackgroundColor(row.selected ? ExtraSettingsUi.COLOR_PRIMARY_CONTAINER : ExtraSettingsUi.COLOR_SURFACE_CONTAINER);
		if (row.selecting && !selectable) card.setAlpha(0.5f);
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		int pad = ExtraSettingsUi.dp(this, tile ? 8 : 12);
		content.setPadding(pad, pad, pad, ExtraSettingsUi.dp(this, 6));
		LinearLayout top = tile ? ExtraSettingsUi.vertical(this) : ExtraSettingsUi.horizontal(this);
		top.setGravity(Gravity.CENTER_VERTICAL);
		ImageView thumb = imageView(60, 60, 10);
		if (tile) top.addView(thumb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ExtraSettingsUi.dp(this, 96)));
		else top.addView(thumb);
		imageLoader.load(entry.previewUrl, thumb);
		LinearLayout texts = ExtraSettingsUi.vertical(this);
		top.addView(texts, tile ? fullWidthTopMargin(8) : weightedButtonParams(12));
		TextView title = ExtraSettingsUi.text(this, entry.title, 16, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		title.setMaxLines(2);
		title.setEllipsize(TextUtils.TruncateAt.END);
		texts.addView(title);
		String branch = SpireSupplyStationClient.LEGACY_DEFAULT_BRANCH.equals(entry.workshopBranch)
			? workshopBranchSourceLabel(entry.resolutionSource) : entry.workshopBranch;
		TextView meta = ExtraSettingsUi.caption(this, branch + " · " + formatBytes(entry.installedBytes) + " · " + shortDate(entry.installedAtMs / 1000L));
		meta.setMaxLines(2);
		meta.setEllipsize(TextUtils.TruncateAt.END);
		texts.addView(meta, fullWidthTopMargin(3));
		content.addView(top);

		LinearLayout footer = tile ? ExtraSettingsUi.vertical(this) : ExtraSettingsUi.horizontal(this);
		footer.setGravity(Gravity.CENTER_VERTICAL);
		int tone = update ? ExtraSettingsUi.COLOR_PRIMARY : !installed || "failed".equals(entry.updateStatus)
			? ExtraSettingsUi.COLOR_ERROR : ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT;
		TextView status = ExtraSettingsUi.text(this, shortStatus(state, entry), 13, tone, Typeface.BOLD);
		status.setMinimumHeight(ExtraSettingsUi.dp(this, 36));
		status.setGravity(Gravity.CENTER_VERTICAL);
		int inset = ExtraSettingsUi.dp(this, 10);
		status.setPadding(inset, 0, inset, 0);
		GradientDrawable badge = new GradientDrawable();
		badge.setColor(Color.argb(28, Color.red(tone), Color.green(tone), Color.blue(tone)));
		badge.setCornerRadius(ExtraSettingsUi.dp(this, 18));
		status.setBackground(badge);
		FrameLayout statusSlot = new FrameLayout(this);
		statusSlot.addView(status, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		footer.addView(statusSlot, tile ? fullWidthTopMargin(0) : weightedButtonParams(0));
		if (row.selecting) {
			CheckBox checked = new CheckBox(this);
			checked.setEnabled(selectable);
			checked.setChecked(row.selected);
			checked.setClickable(false);
			checked.setFocusable(false);
			checked.setContentDescription(entry.title);
			footer.addView(checked);
		} else {
			status.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null,
				MaterialSymbols.drawable(this, R.drawable.ic_expand_more_24, tone, 18), null);
			status.setCompoundDrawablePadding(ExtraSettingsUi.dp(this, 4));
			status.setOnClickListener(localClick(false, () -> showRecordInfo(entry, state)));
			ExtraSettingsUi.applyRipple(status);
			LinearLayout actions = ExtraSettingsUi.horizontal(this);
			actions.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
			MaterialButton primary = libraryIconButton(
				!installed || update ? R.drawable.ic_download_24 : R.drawable.ic_info_24,
				!installed ? R.string.workshop_download_again : (update ? R.string.workshop_redownload : R.string.workshop_view_details));
			primary.setOnClickListener(localClick(false, () -> {
				SteamWorkshopCatalog.Item item = entryToItem(entry);
				if (installed && !update) showInstalledWorkshopModDetails(item, entry);
				else if (update) downloadWorkshopUpdate(entry, item);
				else downloadAndImport(item);
			}));
			MaterialButton delete = libraryIconButton(R.drawable.ic_delete_24, R.string.workshop_delete_record);
			delete.setOnClickListener(localClick(false, () -> showDeleteDialog(Collections.singletonList(entry), false)));
			addCardButton(actions, notesButton(entry.publishedFileId), tile);
			addCardButton(actions, primary, tile);
			addCardButton(actions, delete, tile);
			footer.addView(actions, new LinearLayout.LayoutParams(tile ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		}
		content.addView(footer, fullWidthTopMargin(4));
		card.setOnClickListener(localClick(false, () -> {
			if (downloads.selecting) toggleDownloadSelection(entry);
			else {
				detailRecordKey = entry.key();
				showItemDetails(entryToItem(entry));
			}
		}));
		int session = localSession;
		card.setOnLongClickListener(v -> {
			if (!localSessionReady(session)) return false;
			toggleDownloadSelection(entry);
			return true;
		});
		return card;
	}

	private void toggleDownloadSelection(SteamWorkshopLibrary.Entry entry) {
		if (!entry.sameInstallation(librarySnapshot.byKey.get(entry.key())) || !downloads.selectable(entry)) {
			showMessage(getString(R.string.workshop_nothing_selectable));
			return;
		}
		downloads.toggle(entry);
		renderDownloads();
	}

	private String shortStatus(WorkshopInstallState state, SteamWorkshopLibrary.Entry entry) {
		if (state == WorkshopInstallState.MISSING) return getString(R.string.workshop_missing);
		if (state == WorkshopInstallState.OTHER_SCOPE) return getString(R.string.workshop_other_scope);
		if (state != WorkshopInstallState.INSTALLED) return getString(R.string.workshop_incomplete);
		if ("available".equals(entry.updateStatus)) return getString(R.string.workshop_updates);
		if ("failed".equals(entry.updateStatus)) return getString(R.string.workshop_check_failed);
		if ("unknown".equals(entry.updateStatus)) return getString(R.string.workshop_version_unknown);
		return getString(R.string.workshop_installed);
	}

	private void showRecordInfo(SteamWorkshopLibrary.Entry entry, WorkshopInstallState state) {
		StringBuilder info = new StringBuilder(workshopInstallStateLabel(state, entry)).append("\n\n");
		appendLine(info, getString(R.string.workshop_published_file_id), entry.publishedFileId);
		info.append(getString(R.string.workshop_branch_installed_label, entry.workshopBranch, workshopBranchSourceLabel(entry.resolutionSource))).append('\n');
		if (!entry.resolvedManifestId.isEmpty()) info.append(getString(R.string.workshop_branch_manifest, entry.resolvedManifestId)).append('\n');
		info.append(getString(R.string.workshop_imported_mod_ids, TextUtils.join(", ", entry.importedModIds))).append('\n');
		info.append(getString(R.string.workshop_installed_size, formatBytes(entry.installedBytes))).append('\n');
		appendLine(info, getString(R.string.workshop_sort_installed), formatDate(entry.installedAtMs));
		appendLine(info, getString(R.string.workshop_updated_label), formatDate(entry.installedRemoteUpdatedAtMs));
		MaterialAlertDialogBuilder dialog = new MaterialAlertDialogBuilder(this).setTitle(entry.title).setMessage(info)
			.setPositiveButton(android.R.string.ok, null);
		if (state == WorkshopInstallState.INSTALLED) {
			int session = localSession;
			dialog.setNeutralButton(R.string.workshop_redownload_from, (d, which) -> {
				if (localSessionReady(session)) showDownloadSources(entryToItem(entry), entry);
			});
		}
		localActionDialog = dialog.show();
	}

	private String workshopInstallStateLabel(WorkshopInstallState state, SteamWorkshopLibrary.Entry entry) {
		switch (state) {
			case INSTALLED:
				return updateStatusLabel(entry);
			case OTHER_SCOPE:
				return getString(R.string.workshop_local_files_other_scope);
			case INVALID_MANIFEST:
				return getString(R.string.workshop_installed_mod_missing);
			case MISSING:
				return getString(R.string.workshop_local_files_missing);
			default:
				return getString(R.string.workshop_local_files_unresolved);
		}
	}
	private SteamWorkshopCatalog.Item entryToItem(SteamWorkshopLibrary.Entry entry) {
		return new SteamWorkshopCatalog.Item(
			parseInt(entry.appId, SteamWorkshopPreferences.DEFAULT_APP_ID),
			entry.publishedFileId,
			entry.title,
			"",
			entry.description,
			entry.previewUrl,
			0L,
			entry.fileSizeBytes,
			0,
			0,
			entry.remoteUpdatedAtMs > 0L ? entry.remoteUpdatedAtMs / 1000L : entry.installedRemoteUpdatedAtMs / 1000L
		);
	}

	private MaterialButton libraryIconButton(int iconRes, int labelRes) {
		MaterialButton button = ExtraSettingsUi.iconButton(this, iconRes);
		button.setContentDescription(getString(labelRes));
		int size = ExtraSettingsUi.dp(this, 44);
		button.setMinWidth(size);
		button.setMinimumWidth(size);
		button.setMinHeight(size);
		button.setMinimumHeight(size);
		button.setInsetTop(0);
		button.setInsetBottom(0);
		return button;
	}

	private void showDeleteDialog(List<SteamWorkshopLibrary.Entry> entries, boolean missingOnly) {
		if (!libraryReady || entries.isEmpty()) return;
		int session = localSession;
		WorkshopLibrarySnapshot snapshot = librarySnapshot;
		int files = 0;
		StringBuilder names = new StringBuilder();
		for (SteamWorkshopLibrary.Entry entry : entries) {
			names.append(entry.title).append(" · ").append(entry.workshopBranch).append('\n');
			if (!missingOnly) files += snapshot.installedMods(entry).size();
		}
		LinearLayout content = ExtraSettingsUi.vertical(this);
		CheckBox deleteLocal = new CheckBox(this);
		if (files > 0) {
			deleteLocal.setText(getString(R.string.workshop_delete_record_local_files, files));
			deleteLocal.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE);
			content.addView(deleteLocal);
		}
		String prompt = missingOnly ? getString(R.string.workshop_clear_missing_hint, entries.size())
			: getString(R.string.workshop_delete_records_hint, entries.size());
		content.addView(ExtraSettingsUi.body(this, names.toString().trim()), fullWidthTopMargin(12));
		localActionDialog = ExtraSettingsUi.scrollableDialog(this, prompt, content)
			.setTitle(missingOnly ? getString(R.string.workshop_clear_missing, entries.size()) : getString(R.string.workshop_delete_record_title))
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(R.string.delete, (dialog, which) -> {
				if (!localSessionReady(session)) return;
				if (busy) {
					showMessage(getString(R.string.workshop_operation_busy));
					return;
				}
				boolean removeFiles = !missingOnly && deleteLocal.isChecked();
				runOperation(() -> deleteRecords(entries, snapshot, session, missingOnly, removeFiles), count -> {
					downloads.endSelection();
					requestLibraryRefresh();
					showMessage(getString(R.string.workshop_records_removed, count, entries.size()));
				}, error -> {
					requestLibraryRefresh();
					showError(error);
				}, false, MOD_IMPORT_EXECUTOR);
			}).show();
	}

	// Serialize with Workshop import commits. Never hold the library lock across a MOD transaction.
	private int deleteRecords(List<SteamWorkshopLibrary.Entry> targets, WorkshopLibrarySnapshot snapshot, int session,
		boolean missingOnly, boolean removeFiles) throws Exception {
		Map<String, SteamWorkshopLibrary.Entry> live = new LinkedHashMap<>();
		for (SteamWorkshopLibrary.Entry entry : library.listEntries()) live.put(entry.key(), entry);
		SteamWorkshopLibrary.Scope scope = library.getCurrentScope();
		if (!sameScope(snapshot.currentScope, scope)) throw new IOException(getString(R.string.workshop_local_files_other_scope));
		Map<String, SteamWorkshopLibrary.Entry> remove = new LinkedHashMap<>();
		int removed = 0;
		for (SteamWorkshopLibrary.Entry target : targets) {
			requireLocalSession(session);
			SteamWorkshopLibrary.Entry entry = live.get(target.key());
			if (!target.sameInstallation(entry)) continue;
			if (missingOnly && resolveInstallState(entry, Collections.emptyList(), scope) != WorkshopInstallState.MISSING) continue;
			if (removeFiles && snapshot.installState(target) == WorkshopInstallState.INSTALLED) {
				File root = resolveInstallRoot(entry, scope);
				if (root == null || !root.equals(firstInstalledRoot(entry.installedRootPath)) || entry.installedRootPath.contains("\n")) continue;
				List<ExtraSettingsRepository.ModEntry> installed = repository.listInstalledModManifestsUnder(root);
				if (!sameLocalMods(snapshot.installedMods(target), installed)) continue;
				requireLocalSession(session);
				if (!sameScope(scope, library.getCurrentScope())) throw new IOException(getString(R.string.workshop_local_files_other_scope));
				repository.deleteWorkshopItemInstall(root.getAbsolutePath(), entry.publishedFileId, installed);
				// Finish this item even if the user leaves or a later removal fails.
				removed += library.removeEntries(Collections.singletonMap(entry.key(), entry));
			} else {
				remove.put(entry.key(), entry);
			}
		}
		requireLocalSession(session);
		return removed + library.removeEntries(remove);
	}

	private boolean sameLocalMods(List<ExtraSettingsRepository.ModEntry> expected, List<ExtraSettingsRepository.ModEntry> actual) {
		if (actual.isEmpty() || expected.size() != actual.size()) return false;
		Set<String> matches = new LinkedHashSet<>();
		for (ExtraSettingsRepository.ModEntry mod : expected) matches.add(mod.relativePath + "\n" + mod.modId + "\n" + mod.version);
		for (ExtraSettingsRepository.ModEntry mod : actual) if (!matches.remove(mod.relativePath + "\n" + mod.modId + "\n" + mod.version)) return false;
		return matches.isEmpty();
	}

	private void showSettings() {
		showScreen(SCREEN_SETTINGS);
		settingsContainer.removeAllViews();
		TextView title = ExtraSettingsUi.text(this, getString(R.string.workshop_settings_title), 24, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.NORMAL);
		settingsContainer.addView(title);
		settingsContainer.addView(ExtraSettingsUi.body(this, R.string.workshop_settings_subtitle), fullWidthTopMargin(4));
		ExtraSettingsUi.addCardSpacing(settingsContainer, buildSteamSettingsCard());
		ExtraSettingsUi.addCardSpacing(settingsContainer, buildDownloadSettingsCard());
	}

	private View buildSteamSettingsCard() {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setRadius(ExtraSettingsUi.dp(this, 18));
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.addView(ExtraSettingsUi.iconTitleRow(this, R.drawable.ic_steam_24, R.string.workshop_steam_title, R.string.workshop_steam_subtitle, null));
		settingsSteamStatusText = ExtraSettingsUi.body(this, "");
		content.addView(settingsSteamStatusText, fullWidthTopMargin(10));
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		MaterialButton openSteam = ExtraSettingsUi.filledButton(this, R.string.steam_account_open, R.drawable.ic_steam_24);
		verifySteamButton = ExtraSettingsUi.outlineButton(this, R.string.steam_verify_login, R.drawable.ic_check_circle_24);
		openSteam.setOnClickListener(v -> openSteamAccount());
		verifySteamButton.setOnClickListener(v -> verifySteamAccount());
		row.addView(openSteam, weightedButtonParams(0));
		row.addView(verifySteamButton, weightedButtonParams(10));
		refreshSteamStatus();
		content.addView(row, fullWidthTopMargin(12));
		return card;
	}

	private View buildDownloadSettingsCard() {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setRadius(ExtraSettingsUi.dp(this, 18));
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.addView(ExtraSettingsUi.iconTitleRow(this, R.drawable.ic_settings_24, R.string.workshop_settings_title, R.string.workshop_settings_subtitle, null));
		settingsSummaryText = ExtraSettingsUi.body(this, "");
		content.addView(settingsSummaryText, fullWidthTopMargin(10));
		content.addView(settingsSwitchRow(R.drawable.ic_download_24, R.string.workshop_supply_station,
			getString(R.string.workshop_supply_station_hint), SteamWorkshopPreferences.isSupplyStationEnabled(this), checked -> {
				SteamWorkshopPreferences.setSupplyStationEnabled(this, checked);
				showSettings();
			}, this::showSupplyStationAbout), fullWidthTopMargin(12));
		content.addView(settingsActionRow(R.drawable.ic_folder_24, R.string.workshop_download_group, getString(R.string.workshop_download_group_hint), SteamWorkshopPreferences.getDownloadGroup(this), this::showDownloadGroupDialog), fullWidthTopMargin(12));
		content.addView(settingsActionRow(R.drawable.ic_sync_24, R.string.workshop_download_branch, getString(R.string.workshop_download_branch_hint), workshopDownloadBranchSettingLabel(), this::showDownloadBranchDialog), fullWidthTopMargin(8));
		content.addView(settingsActionRow(R.drawable.ic_tune_24, R.string.workshop_concurrent_chunks, getString(R.string.workshop_concurrent_chunks_hint), Integer.toString(SteamWorkshopPreferences.getConcurrentChunks(this)), this::showConcurrentChunksDialog), fullWidthTopMargin(8));
		content.addView(settingsSwitchRow(R.drawable.ic_sync_24, R.string.workshop_auto_update_check, "", SteamWorkshopPreferences.isAutoCheckUpdatesEnabled(this), checked -> {
			SteamWorkshopPreferences.setAutoCheckUpdatesEnabled(this, checked);
			refreshSettingsSummary();
			if (checked) maybeAutoCheckTrackedUpdates();
		}), fullWidthTopMargin(8));
		content.addView(settingsSwitchRow(R.drawable.ic_open_in_new_24, R.string.workshop_direct_access, getString(R.string.workshop_direct_access_hint), SteamWorkshopPreferences.isDirectAccessEnabled(this), checked -> {
			SteamWorkshopPreferences.setDirectAccessEnabled(this, checked);
			SteamWorkshopRouteWarmup.INSTANCE.start(getApplicationContext());
			refreshSettingsSummary();
			if (!checked) {
				showMessage(getString(R.string.workshop_direct_access_disabled_notice));
			}
		}), fullWidthTopMargin(8));
		refreshSettingsSummary();
		return card;
	}

	private void showSupplyStationAbout() {
		LinearLayout content = ExtraSettingsUi.vertical(this);
		content.setPadding(ExtraSettingsUi.dp(this, 24), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 24), ExtraSettingsUi.dp(this, 12));
		TextView explanation = ExtraSettingsUi.body(this, R.string.workshop_supply_station_about_body);
		explanation.setTextIsSelectable(true);
		content.addView(explanation);
		content.addView(ExtraSettingsUi.sectionTitle(this, R.string.workshop_supply_station_credits), fullWidthTopMargin(16));
		content.addView(ExtraSettingsUi.body(this, R.string.workshop_supply_station_credits_body), fullWidthTopMargin(6));
		content.addView(ExtraSettingsUi.sectionTitle(this, R.string.workshop_supply_station_copyright), fullWidthTopMargin(16));
		content.addView(ExtraSettingsUi.body(this, R.string.workshop_supply_station_copyright_body), fullWidthTopMargin(6));
		addSupplyStationLink(content, R.string.workshop_supply_station_visit, "");
		addSupplyStationLink(content, R.string.workshop_supply_station_about, "/about");
		addSupplyStationLink(content, R.string.workshop_supply_station_copyright, "/legal/copyright");
		addSupplyStationLink(content, R.string.workshop_supply_station_terms, "/legal/terms");
		ScrollView scroll = new ScrollView(this);
		scroll.addView(content);
		new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.workshop_supply_station_about)
			.setView(scroll)
			.setPositiveButton(android.R.string.ok, null)
			.show();
	}

	private void addSupplyStationLink(LinearLayout parent, int label, String path) {
		MaterialButton link = ExtraSettingsUi.textButton(this, getString(label), R.drawable.ic_open_in_new_24);
		link.setOnClickListener(v -> openUrl(SpireSupplyStationClient.BASE_URL + path));
		parent.addView(link, fullWidthTopMargin(8));
	}

	private View settingsActionRow(int iconRes, int titleRes, String subtitle, String value, Runnable onClick) {
		MaterialCardView card = ExtraSettingsUi.clickableCard(this);
		card.setCardBackgroundColor(ExtraSettingsUi.COLOR_SURFACE_VARIANT);
		card.setStrokeWidth(0);
		card.setRadius(ExtraSettingsUi.dp(this, 16));
		LinearLayout row = settingsBaseRow(iconRes, titleRes, subtitle);
		TextView valueView = ExtraSettingsUi.text(this, value, 14, ExtraSettingsUi.COLOR_PRIMARY, Typeface.BOLD);
		if (titleRes == R.string.workshop_download_branch) settingsBranchValue = valueView;
		valueView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
		valueView.setSingleLine(true);
		valueView.setEllipsize(TextUtils.TruncateAt.END);
		row.addView(valueView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f));
		row.addView(ExtraSettingsUi.icon(this, R.drawable.ic_expand_more_24, ExtraSettingsUi.COLOR_PRIMARY, 20));
		card.addView(row, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		card.setOnClickListener(v -> onClick.run());
		return card;
	}

	private View settingsSwitchRow(int iconRes, int titleRes, String subtitle, boolean checked, BoolConsumer onChanged) {
		return settingsSwitchRow(iconRes, titleRes, subtitle, checked, onChanged, null);
	}

	private View settingsSwitchRow(int iconRes, int titleRes, String subtitle, boolean checked, BoolConsumer onChanged, Runnable aboutAction) {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setCardBackgroundColor(ExtraSettingsUi.COLOR_SURFACE_VARIANT);
		card.setStrokeWidth(0);
		card.setRadius(ExtraSettingsUi.dp(this, 16));
		LinearLayout row = settingsBaseRow(iconRes, titleRes, subtitle, aboutAction == null ? 2 : Integer.MAX_VALUE);
		if (aboutAction != null) {
			MaterialButton about = ExtraSettingsUi.iconButton(this, R.drawable.ic_info_24);
			about.setContentDescription(getString(R.string.workshop_supply_station_about));
			about.setOnClickListener(v -> aboutAction.run());
			row.addView(about);
		}
		MaterialSwitch toggle = new MaterialSwitch(this);
		toggle.setContentDescription(getString(titleRes));
		toggle.setChecked(checked);
		toggle.setOnCheckedChangeListener((buttonView, value) -> onChanged.accept(value));
		row.addView(toggle);
		card.addView(row, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		return card;
	}

	private LinearLayout settingsBaseRow(int iconRes, int titleRes, String subtitle) {
		return settingsBaseRow(iconRes, titleRes, subtitle, 2);
	}

	private LinearLayout settingsBaseRow(int iconRes, int titleRes, String subtitle, int subtitleLines) {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.setPadding(ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 12), ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 12));
		row.addView(ExtraSettingsUi.icon(this, iconRes, ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT, 22));
		LinearLayout texts = ExtraSettingsUi.vertical(this);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 12));
		row.addView(texts, textParams);
		texts.addView(ExtraSettingsUi.label(this, titleRes));
		if (!TextUtils.isEmpty(subtitle)) {
			TextView sub = ExtraSettingsUi.caption(this, subtitle);
			sub.setMaxLines(subtitleLines);
			sub.setEllipsize(TextUtils.TruncateAt.END);
			texts.addView(sub, fullWidthTopMargin(3));
		}
		return row;
	}

	private View drawerSortOption(SteamWorkshopCatalog.SortOption option, int iconRes) {
		return drawerTextOption(iconRes, sortLabel(option), currentSortOption == option, () -> {
			currentSortOption = option;
			SteamWorkshopPreferences.setChoice(this, "browse_sort", option);
			toggleDrawer(false);
			loadWorkshopList(currentQuery, false);
		});
	}

	private View drawerTimeOption(SteamWorkshopCatalog.TimeWindow window, int iconRes) {
		return drawerTextOption(iconRes, timeWindowLabel(window), currentTimeWindow == window, () -> {
			currentTimeWindow = window;
			SteamWorkshopPreferences.setChoice(this, "browse_time", window);
			toggleDrawer(false);
			loadWorkshopList(currentQuery, false);
		});
	}

	private void downloadAndImport(SteamWorkshopCatalog.Item item) {
		downloadAndImport(item, true);
	}

	private void downloadAndImport(SteamWorkshopCatalog.Item item, boolean checkPrerequisites) {
		if (!libraryReady) return;
		DownloadTask activeTask = downloadTasks.get(item.getPublishedFileId());
		if (activeTask != null && activeTask.isActive() && activeTask.downloadStarted) {
			if (checkPrerequisites) cancelDownload(item.getPublishedFileId());
			return;
		}
		if (checkPrerequisites) {
			if (busy) {
				showMessage(getString(R.string.workshop_operation_busy));
				return;
			}
			if (isDownloadRequested(pendingDownload(item))) {
				showMessage(getString(R.string.workshop_download_queue_started, pendingDownloadQueue.size()));
				return;
			}
			int session = localSession;
			DownloadTask checking = ensurePendingDownloadTask(item, getString(R.string.workshop_status_checking_prerequisites));
			runOperation(
				() -> {
					long started = SystemClock.elapsedRealtime();
					try {
						List<SteamWorkshopCatalog.RequiredItem> required = catalog.loadPrerequisites(item);
						requireLocalSession(session);
						return findMissingRequiredItems(required, session);
					} finally {
						Log.i("STS2WorkshopPerf", "prerequisites elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
					}
				},
				missing -> {
					if (checking.cancelled) return;
					if (missing.isEmpty()) {
						downloadAndImport(item, false);
					} else {
						showMissingPrerequisitesDialog(item, missing);
					}
				},
				exception -> {
					if (checking.cancelled) return;
					finishDownloadTask(item.getPublishedFileId());
					WorkshopFailures.report("prerequisites", item, false, exception);
					showPrerequisiteFailure(session, () -> downloadAndImport(item),
						R.string.workshop_download_current_only, () -> downloadAndImport(item, false));
				},
				false
			);
			return;
		}
		downloadTasks.remove(item.getPublishedFileId()); // Prerequisite check has finished.
		enqueueDownload(pendingDownload(item));
	}

	private void downloadWorkshopUpdate(SteamWorkshopLibrary.Entry entry, SteamWorkshopCatalog.Item item) {
		if (!libraryReady || item == null) {
			return;
		}
		if (entry == null) {
			downloadAndImport(item);
			return;
		}
		DownloadTask activeTask = downloadTasks.get(item.getPublishedFileId());
		if (activeTask != null && activeTask.isActive() && activeTask.downloadStarted) {
			cancelDownload(item.getPublishedFileId());
			return;
		}
		if (SpireSupplyStationClient.SOURCE.equals(entry.resolutionSource) && !SteamWorkshopPreferences.isSupplyStationEnabled(this)) {
			showDownloadSources(item, entry);
			return;
		}
		enqueueDownload(pendingWorkshopUpdate(item, entry));
	}

	private void showDownloadSources(SteamWorkshopCatalog.Item item, SteamWorkshopLibrary.Entry entry) {
		if (!entry.sameInstallation(librarySnapshot.byKey.get(entry.key()))) return;
		if (downloadTasks.containsKey(entry.publishedFileId)) {
			showMessage(getString(R.string.workshop_operation_busy));
			return;
		}
		int session = localSession;
		boolean station = SpireSupplyStationClient.SOURCE.equals(entry.resolutionSource);
		boolean enabled = SteamWorkshopPreferences.isSupplyStationEnabled(this);
		String branch = SpireSupplyStationClient.LEGACY_DEFAULT_BRANCH.equals(entry.workshopBranch)
			? getString(R.string.workshop_download_branch_ask_short) : entry.workshopBranch;
		String message = getString(R.string.workshop_redownload_prompt, entry.title,
			getString(station ? R.string.workshop_supply_station_source : R.string.workshop_source_steam), branch);
		if (!enabled) message += "\n\n" + getString(R.string.workshop_station_opt_in);
		MaterialAlertDialogBuilder dialog = new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.workshop_redownload_from).setMessage(message)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(R.string.workshop_source_steam, (d, which) -> redownload(session, item, entry, false));
		if (enabled) dialog.setNeutralButton(R.string.workshop_supply_station_source,
			(d, which) -> redownload(session, item, entry, true));
		localActionDialog = dialog.show();
	}

	private void redownload(int session, SteamWorkshopCatalog.Item item, SteamWorkshopLibrary.Entry entry, boolean station) {
		if (!localSessionReady(session) || !entry.sameInstallation(librarySnapshot.byKey.get(entry.key()))
			|| librarySnapshot.installState(entry) != WorkshopInstallState.INSTALLED || downloadTasks.containsKey(entry.publishedFileId)) return;
		String branch = entry.workshopBranch;
		// The old station sentinel never identified a Steam branch. Ask rather than guessing public.
		if (!station && SpireSupplyStationClient.LEGACY_DEFAULT_BRANCH.equals(branch)) branch = "";
		boolean sameSource = station == SpireSupplyStationClient.SOURCE.equals(entry.resolutionSource);
		enqueueDownload(new PendingDownload(item, fixedWorkshopBranchOption(branch, station), sameSource, entry));
	}

	private PendingDownload pendingWorkshopUpdate(SteamWorkshopCatalog.Item item, SteamWorkshopLibrary.Entry entry) {
		boolean installedFromStation = SpireSupplyStationClient.SOURCE.equals(entry.resolutionSource);
		String branch = entry.workshopBranch;
		if (!installedFromStation && "legacy".equals(entry.branchMode)) {
			String inferred = resolvePreferredWorkshopDownloadBranch();
			if (!TextUtils.isEmpty(inferred)) {
				branch = inferred;
			}
		}
		return new PendingDownload(item, fixedWorkshopBranchOption(branch, installedFromStation), true, entry);
	}

	private void enqueueDownload(PendingDownload request) {
		if (!libraryReady || isDownloadRequested(request)) {
			return;
		}
		pendingDownloadQueue.add(request);
		pumpDownloadQueue();
	}

	private PendingDownload pendingDownload(SteamWorkshopCatalog.Item item) {
		return new PendingDownload(item, fixedWorkshopBranchOption(resolvePreferredWorkshopDownloadBranch(),
			SteamWorkshopPreferences.isSupplyStationEnabled(this)), false);
	}

	private int queuedDownloadIndex(PendingDownload request) {
		if (request.scope == null) request.scope = librarySnapshot.currentScope;
		for (int index = 0; index < pendingDownloadQueue.size(); index++) {
			PendingDownload queued = pendingDownloadQueue.get(index);
			if (queued != null && request.matches(queued.item, queued.selectedOption, queued.scope)) {
				return index;
			}
		}
		return -1;
	}

	private boolean isDownloadRequested(PendingDownload request) {
		DownloadTask active = downloadTasks.get(request.item.getPublishedFileId());
		return queuedDownloadIndex(request) >= 0
			|| (active != null && active.isActive() && active.downloadStarted && request.matches(active.item, active.selectedOption, active.scope));
	}

	private SteamWorkshopDownloader.BranchOption fixedWorkshopBranchOption(String branch, boolean useSupplyStation) {
		return new SteamWorkshopDownloader.BranchOption(
			sanitizeWorkshopBranch(branch),
			"",
			"",
			useSupplyStation ? SpireSupplyStationClient.SOURCE : "",
			"",
			"",
			"",
			0L,
			"",
			0L
		);
	}

	static boolean usesSupplyStation(SteamWorkshopDownloader.BranchOption option) {
		return option != null && SpireSupplyStationClient.SOURCE.equals(option.getSource());
	}

	private void promptWorkshopBranchSelection(PendingDownload request) {
		SteamWorkshopCatalog.Item item = request.item;
		branchDialogActive = true;
		choosingBranch = request;
		DownloadTask resolving = ensurePendingDownloadTask(item, getString(R.string.workshop_status_resolving_branches));
		SteamWorkshopDownloader downloader = new SteamWorkshopDownloader(getApplicationContext());
		WorkshopTransfers owner = transfers;
		runOperation(
			() -> {
				owner.requireDownloadAllowed(request);
				return downloader.loadBranchOptions(item, usesSupplyStation(request.selectedOption));
			},
			options -> {
				if (!resolving.cancelled) showWorkshopBranchSelectionDialog(request, options);
			},
			exception -> {
				if (resolving.cancelled) return;
				finishChoosingBranch(request);
				WorkshopFailures.report("branch", item, usesSupplyStation(request.selectedOption), exception);
				showError(WorkshopFailures.forNetworkUi(exception));
				pumpDownloadQueue();
			},
			false
		);
	}

	private void finishChoosingBranch(PendingDownload request) {
		choosingBranch = null;
		branchDialogActive = false;
		finishDownloadTask(request.item.getPublishedFileId());
	}

	private void showWorkshopBranchSelectionDialog(PendingDownload request, List<SteamWorkshopDownloader.BranchOption> options) {
		SteamWorkshopCatalog.Item item = request.item;
		if (options == null || options.isEmpty()) {
			finishChoosingBranch(request);
			WorkshopFailures.report("branch_empty", item, usesSupplyStation(request.selectedOption), null);
			showMessage(getString(R.string.workshop_branch_dialog_empty));
			pumpDownloadQueue();
			return;
		}
		int session = localSession;
		Runnable cancel = () -> {
			if (!localSessionReady(session) || choosingBranch != request) return;
			finishChoosingBranch(request);
			pumpDownloadQueue();
		};
		LinearLayout content = ExtraSettingsUi.vertical(this);
		content.setPadding(ExtraSettingsUi.dp(this, 4), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 4), 0);
		content.addView(ExtraSettingsUi.body(this, getString(R.string.workshop_branch_dialog_message, item.getTitle())));
		final androidx.appcompat.app.AlertDialog[] dialogRef = new androidx.appcompat.app.AlertDialog[1];
		for (SteamWorkshopDownloader.BranchOption option : options) {
			View row = buildWorkshopBranchOptionRow(option);
			row.setOnClickListener(v -> {
				if (!localSessionReady(session) || choosingBranch != request) return;
				dialogRef[0].dismiss();
				finishChoosingBranch(request);
				PendingDownload selected = new PendingDownload(item, option, request.updateExisting, request.installation);
				selected.scope = request.scope;
				if (!isDownloadRequested(selected)) pendingDownloadQueue.add(0, selected);
				pumpDownloadQueue();
			});
			content.addView(row, fullWidthTopMargin(10));
		}
		ScrollView scrollView = new ScrollView(this);
		scrollView.addView(content, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		dialogRef[0] = new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.workshop_branch_dialog_title)
			.setView(scrollView)
			.setNegativeButton(android.R.string.cancel, (dialog, which) -> cancel.run())
			.setOnCancelListener(dialog -> cancel.run())
			.show();
		localActionDialog = dialogRef[0];
	}

	private View buildWorkshopBranchOptionRow(SteamWorkshopDownloader.BranchOption option) {
		MaterialCardView card = ExtraSettingsUi.clickableCard(this);
		card.setCardBackgroundColor(ExtraSettingsUi.COLOR_SURFACE_VARIANT);
		card.setStrokeWidth(0);
		card.setRadius(ExtraSettingsUi.dp(this, 14));
		LinearLayout content = ExtraSettingsUi.vertical(this);
		content.setPadding(ExtraSettingsUi.dp(this, 12), ExtraSettingsUi.dp(this, 10), ExtraSettingsUi.dp(this, 12), ExtraSettingsUi.dp(this, 10));
		card.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		String branch = emptyToDash(option.getBranch());
		TextView title = ExtraSettingsUi.text(this, branch + " · " + workshopBranchSourceLabel(option.getSource()), 15, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		title.setSingleLine(false);
		content.addView(title);
		if (!TextUtils.isEmpty(option.getManifestId())) {
			content.addView(ExtraSettingsUi.caption(this, getString(R.string.workshop_branch_manifest, option.getManifestId())), fullWidthTopMargin(4));
		}
		if (!TextUtils.isEmpty(option.getDepotId())) {
			content.addView(ExtraSettingsUi.caption(this, getString(R.string.workshop_branch_depot, option.getDepotId())), fullWidthTopMargin(2));
		}
		String range = workshopBranchRange(option);
		if (!TextUtils.isEmpty(range)) {
			content.addView(ExtraSettingsUi.caption(this, getString(R.string.workshop_branch_range, range)), fullWidthTopMargin(2));
		}
		if (option.getTimestampEpochSeconds() > 0L) {
			content.addView(ExtraSettingsUi.caption(this, getString(R.string.workshop_branch_timestamp, formatDate(option.getTimestampEpochSeconds() * 1000L))), fullWidthTopMargin(2));
		}
		if (option.getFileSizeBytes() > 0L) {
			content.addView(ExtraSettingsUi.caption(this, getString(R.string.workshop_branch_file_size, formatBytes(option.getFileSizeBytes()))), fullWidthTopMargin(2));
		}
		if (!TextUtils.isEmpty(option.getFallbackReason())) {
			TextView fallback = ExtraSettingsUi.caption(this, getString(R.string.workshop_branch_fallback_reason, option.getFallbackReason()));
			fallback.setSingleLine(false);
			content.addView(fallback, fullWidthTopMargin(4));
		}
		return card;
	}

	private String workshopBranchRange(SteamWorkshopDownloader.BranchOption option) {
		String min = option == null ? "" : option.getMatchedBranchMin();
		String max = option == null ? "" : option.getMatchedBranchMax();
		if (TextUtils.isEmpty(min) && TextUtils.isEmpty(max)) {
			return "";
		}
		return emptyToDash(min) + " .. " + emptyToDash(max);
	}

	private String workshopBranchSourceLabel(String source) {
		if (SpireSupplyStationClient.SOURCE.equals(source)) {
			return getString(R.string.workshop_supply_station_source);
		}
		if ("cm_get_item_info_author_snapshot".equals(source)) {
			return getString(R.string.workshop_branch_source_author_snapshot);
		}
		if ("cm_get_change_history_snapshot".equals(source)) {
			return getString(R.string.workshop_branch_source_change_history);
		}
		if ("cm_get_item_info_manifest_id".equals(source) || "cm_get_details_hcontent_file".equals(source)) {
			return getString(R.string.workshop_branch_source_cm_manifest);
		}
		if ("requested_branch_default_manifest".equals(source)) {
			return getString(R.string.workshop_branch_source_branch_default_manifest);
		}
		if ("webapi_hcontent_file".equals(source)) {
			return getString(R.string.workshop_branch_source_webapi);
		}
		if ("direct_file_url".equals(source)) {
			return getString(R.string.workshop_branch_source_direct);
		}
		return emptyToDash(source);
	}

	private DownloadTask ensurePendingDownloadTask(SteamWorkshopCatalog.Item item, String message) {
		DownloadTask task = downloadTasks.get(item.getPublishedFileId());
		if (task == null || !task.isActive()) {
			task = new DownloadTask(item);
			downloadTasks.put(item.getPublishedFileId(), task);
		}
		task.message = TextUtils.isEmpty(message) ? item.getTitle() : message;
		if (!task.downloadStarted) {
			task.indeterminate = true;
		}
		scheduleDownloadUiRefresh();
		return task;
	}

	private List<SteamWorkshopCatalog.RequiredItem> findMissingRequiredItems(List<SteamWorkshopCatalog.RequiredItem> requiredItems, int session) throws InterruptedIOException {
		if (requiredItems.isEmpty()) return Collections.emptyList();
		Map<String, SteamWorkshopCatalog.RequiredItem> absent = new LinkedHashMap<>();
		for (SteamWorkshopCatalog.RequiredItem required : requiredItems) absent.put(required.getPublishedFileId(), required);
		SteamWorkshopLibrary.Scope scope = library.getCurrentScope();
		for (SteamWorkshopLibrary.Entry entry : library.listEntries()) {
			requireLocalSession(session);
			if (absent.containsKey(entry.publishedFileId) && !findInstalledModsForWorkshop(entry, scope).isEmpty()) {
				absent.remove(entry.publishedFileId);
				if (absent.isEmpty()) return Collections.emptyList();
			}
		}
		requireLocalSession(session);
		return catalog.enrichRequiredItems(new ArrayList<>(absent.values()));
	}

	private void showMissingPrerequisitesDialog(SteamWorkshopCatalog.Item item, List<SteamWorkshopCatalog.RequiredItem> missing) {
		int session = localSession;
		Runnable cancel = () -> { if (localSessionReady(session)) finishDownloadTask(item.getPublishedFileId()); };
		LinearLayout content = ExtraSettingsUi.vertical(this);
		content.setPadding(ExtraSettingsUi.dp(this, 4), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 4), 0);
		content.addView(ExtraSettingsUi.body(this, getString(R.string.workshop_required_missing_message, item.getTitle())));
		for (SteamWorkshopCatalog.RequiredItem required : missing) {
			content.addView(buildMissingPrerequisiteDialogRow(required), fullWidthTopMargin(10));
		}
		ScrollView scrollView = new ScrollView(this);
		scrollView.addView(content, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		localActionDialog = new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.workshop_required_missing_title)
			.setView(scrollView)
			.setNegativeButton(android.R.string.cancel, (dialog, which) -> cancel.run())
			.setNeutralButton(R.string.workshop_download_current_only, (dialog, which) -> {
				if (localSessionReady(session)) downloadAndImport(item, false);
			})
			.setPositiveButton(R.string.workshop_download_required_and_current, (dialog, which) -> {
				if (localSessionReady(session)) queueRequiredDownloads(missing, item);
			})
			.setOnCancelListener(dialog -> cancel.run())
			.show();
	}

	private View buildMissingPrerequisiteDialogRow(SteamWorkshopCatalog.RequiredItem required) {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.setPadding(ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 8));
		GradientDrawable background = new GradientDrawable();
		background.setColor(ExtraSettingsUi.COLOR_SURFACE_VARIANT);
		background.setCornerRadius(ExtraSettingsUi.dp(this, 12));
		row.setBackground(background);
		ImageView thumb = imageView(42, 42, 8);
		imageLoader.load(required.getPreviewUrl(), thumb);
		row.addView(thumb);
		LinearLayout texts = ExtraSettingsUi.vertical(this);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 12));
		row.addView(texts, textParams);
		TextView title = ExtraSettingsUi.text(this, required.getTitle(), 14, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		title.setMaxLines(2);
		title.setEllipsize(TextUtils.TruncateAt.END);
		texts.addView(title);
		texts.addView(ExtraSettingsUi.caption(this, "#" + required.getPublishedFileId()), fullWidthTopMargin(2));
		return row;
	}

	private void queueRequiredDownloads(List<SteamWorkshopCatalog.RequiredItem> missing, SteamWorkshopCatalog.Item item) {
		if (!libraryReady) return;
		DownloadTask checking = downloadTasks.get(item.getPublishedFileId());
		if (checking != null && !checking.downloadStarted) downloadTasks.remove(checking.publishedFileId);
		PendingDownload current = pendingDownload(item);
		int currentIndex = queuedDownloadIndex(current);
		int insertionIndex = currentIndex < 0 ? pendingDownloadQueue.size() : currentIndex;
		for (SteamWorkshopCatalog.RequiredItem required : missing) {
			PendingDownload prerequisite = new PendingDownload(required.toItem(), current.selectedOption, false);
			if (!prerequisite.matches(current.item, current.selectedOption) && !isDownloadRequested(prerequisite)) {
				pendingDownloadQueue.add(insertionIndex++, prerequisite);
			}
		}
		if (!isDownloadRequested(current)) {
			pendingDownloadQueue.add(current);
		}
		showMessage(getString(R.string.workshop_download_queue_started, pendingDownloadQueue.size()));
		pumpDownloadQueue();
	}

	private void pumpDownloadQueue() {
		if (!libraryReady || isUiUnavailable() || librarySnapshot.currentScope == null) return;
		boolean starting = !transfers.hasService();
		transfers.admit(librarySnapshot.currentScope);
		if (!starting || !transfers.hasService()) return;
		if (pendingDownloadQueue.size() == 1) {
			showMessage(getString(R.string.workshop_download_background_started, pendingDownloadQueue.get(0).item.getTitle()));
		}
		if (!requestedTransferNotifications && android.os.Build.VERSION.SDK_INT >= 33
			&& checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
			// Android still permits foreground work if notification visibility is declined.
			requestedTransferNotifications = true;
			requestPermissions(new String[] { android.Manifest.permission.POST_NOTIFICATIONS }, WORKSHOP_NOTIFICATION_PERMISSION);
		}
	}

	private void cancelQueuedDownload(PendingDownload request) {
		if (!libraryReady || !pendingDownloadQueue.remove(request)) return;
		showMessage(getString(R.string.workshop_download_cancelled));
		pumpDownloadQueue();
	}

	private void cancelDownload(String publishedFileId) {
		if (!libraryReady) return;
		DownloadTask task = downloadTasks.get(publishedFileId);
		if (task == null) return;
		if (!task.cancel()) {
			showMessage(getString(R.string.workshop_operation_busy));
			return;
		}
		if (choosingBranch != null && publishedFileId.equals(choosingBranch.item.getPublishedFileId())) {
			choosingBranch = null;
			branchDialogActive = false;
		}
		pendingDownloadQueue.removeIf(request -> request.matches(task.item, task.selectedOption, task.scope));
		if (task.pendingImport != null) transfers.discard(task.pendingImport);
		finishDownloadTask(publishedFileId);
		showMessage(getString(R.string.workshop_download_cancelled));
		pumpDownloadQueue();
	}

	private void finishDownloadTask(String publishedFileId) {
		downloadTasks.remove(publishedFileId);
		scheduleDownloadUiRefresh();
	}

	// A prerequisite check, queue admission and service hand-off can all finish before the next draw.
	private void scheduleDownloadUiRefresh() {
		if (downloadUiRefreshScheduled || screenHost == null) return;
		downloadUiRefreshScheduled = true;
		screenHost.postOnAnimation(downloadUiFrame);
	}

	private void refreshDownloadUi() {
		Object screen = screenHost.getTag();
		if (Integer.valueOf(SCREEN_LIST).equals(screen)) {
			for (int i = 0; i < searchList.getChildCount(); i++) {
				RecyclerView.ViewHolder holder = searchList.getChildViewHolder(searchList.getChildAt(i));
				if (holder instanceof WorkshopItemHolder row) row.refreshControl();
			}
		} else if (Integer.valueOf(SCREEN_DETAIL).equals(screen) && detailButtons != null) {
			detailButtons.bind(lastDetailResult.getItem());
		} else if (libraryVisible) {
			renderTransferRows();
		}
		for (int i = 0; i < attachedDownloads.size(); i++) attachedDownloads.get(i).refresh();
	}

	// WorkshopTransfers already coalesces worker events. Don't format text or invalidate
	// rings for unrelated tasks, including an older attempt with the same published ID.
	void onWorkshopProgress(DownloadTask task) {
		for (int i = 0; i < attachedDownloads.size(); i++) {
			ActiveDownloadControl control = attachedDownloads.get(i);
			if (control.task == task) control.refresh();
		}
	}

	private String downloadProgressLine(DownloadTask task) {
		String message = TextUtils.isEmpty(task.message) ? task.item.getTitle() : task.message;
		if (task.indeterminate) {
			return message;
		}
		return getString(R.string.workshop_download_progress_line, task.percent, message);
	}

	private void detachTransfers() {
		if (transfers != null) transfers.detach(this);
		if (modImportDialog != null) {
			modImportDialog.dismiss();
			modImportDialog = null;
		}
	}

	void onWorkshopTransfersChanged(String imported) {
		if (!libraryReady || !resumed || isUiUnavailable()) return;
		if (imported != null) {
			requestLibraryRefresh();
			showMessage(getString(R.string.workshop_import_done, imported));
		}
		for (DownloadTask task : downloadTasks.values()) {
			if (task.pendingImport != null && task.pendingImport.waitingForReadiness) {
				invalidateLocalSession();
				refreshLocalControls();
				checkLocalReadiness();
				return;
			}
		}
		scheduleDownloadUiRefresh();
		showNextTransferChoice();
	}

	private void showNextTransferChoice() {
		if (!libraryReady || !resumed || isUiUnavailable() || branchDialogActive || modImportDialog != null) return;
		int session = localSession;
		for (DownloadTask task : downloadTasks.values()) {
			PendingImport pending = task.pendingImport;
			if (pending == null || pending.conflicts == null) continue;
			List<ExtraSettingsRepository.ModImportConflict> shown = pending.conflicts;
			Runnable keep = () -> {
				if (!localSessionReady(session) || pending.conflicts != shown) return;
				modImportDialog = null;
				transfers.decide(task, false);
				showMessage(getString(R.string.status_import_mod_cancelled));
			};
			showModImportConflictDialog(shown, keep, () -> {
				if (!localSessionReady(session) || pending.conflicts != shown) return;
				modImportDialog = null;
				transfers.decide(task, true);
			});
			return;
		}
		WorkshopTransfers.Notice notice = transfers.notices.peekFirst();
		if (notice != null) {
			String text;
			if (notice.error == null) text = notice.text;
			else if (isCancelled(notice.error)) text = getString(R.string.workshop_download_cancelled);
			else if (!notice.text.isEmpty()) text = notice.text + "\n" + emptyToDash(notice.error.getMessage());
			else text = userFacingErrorMessage(notice.error);
			Runnable acknowledge = () -> {
				if (!localSessionReady(session) || transfers.notices.peekFirst() != notice) return;
				transfers.notices.removeFirst();
				modImportDialog = null;
				mainHandler.post(this::showNextTransferChoice);
			};
			modImportDialog = new MaterialAlertDialogBuilder(this)
				.setTitle(notice.error == null ? R.string.mod_import_file_notice_title : R.string.error_operation_failed)
				.setMessage(TextUtils.isEmpty(notice.title) ? text : notice.title + "\n\n" + text)
				.setPositiveButton(android.R.string.ok, (dialog, which) -> acknowledge.run())
				.setOnCancelListener(dialog -> acknowledge.run()).show();
			return;
		}
		if (busy) return;
		for (int index = 0; index < pendingDownloadQueue.size(); index++) {
			PendingDownload request = pendingDownloadQueue.get(index);
			if (!TextUtils.isEmpty(request.selectedOption.getBranch()) || downloadTasks.containsKey(request.item.getPublishedFileId())) continue;
			pendingDownloadQueue.remove(index);
			promptWorkshopBranchSelection(request);
			return;
		}
	}

	private void checkTrackedUpdates() {
		checkTrackedUpdates(true);
	}

	private void checkTrackedUpdates(boolean showLibraryWhenDone) {
		if (!libraryReady || busy) return;
		autoUpdateCheckStarted = true;
		int session = localSession;
		runOperation(() -> {
			List<SteamWorkshopLibrary.Entry> entries = library.listEntries();
			Set<String> ids = new LinkedHashSet<>();
			Set<String> steamIds = new LinkedHashSet<>();
			for (SteamWorkshopLibrary.Entry entry : entries) {
				ids.add(entry.publishedFileId);
				if (!SpireSupplyStationClient.SOURCE.equals(entry.resolutionSource)) steamIds.add(entry.publishedFileId);
			}
			Map<String, SteamWorkshopCatalog.Item> details = catalog.loadUpdateDetails(ids, steamIds);
			requireLocalSession(session);
			return library.updateCheckResults(details);
		}, summary -> {
			requestLibraryRefresh();
			if (showLibraryWhenDone && libraryVisible) {
				if (summary != null) showMessage(getString(R.string.workshop_update_summary, summary.availableCount, summary.currentCount, summary.unknownCount, summary.failedCount));
			}
		}, error -> {
			WorkshopFailures.report("updates", null, false, error);
			showErrorMessage(getString(R.string.workshop_update_failed, WorkshopFailures.detail(error)));
		}, false);
	}

	private void maybeAutoCheckTrackedUpdates() {
		if (!libraryReady || autoUpdateCheckStarted || busy || !SteamWorkshopPreferences.isAutoCheckUpdatesEnabled(this)) {
			return;
		}
		long oldest = librarySnapshot.oldestCheckAtMs;
		if (oldest <= 0L || System.currentTimeMillis() - oldest >= AUTO_UPDATE_CHECK_INTERVAL_MS) {
			checkTrackedUpdates(libraryVisible);
		}
	}

	private String workshopDownloadBranchSettingLabel() {
		String mode = SteamWorkshopPreferences.getDownloadBranchMode(this);
		if (SteamWorkshopPreferences.BRANCH_MODE_PUBLIC.equals(mode)) {
			return getString(R.string.workshop_download_branch_public);
		}
		if (SteamWorkshopPreferences.BRANCH_MODE_PUBLIC_BETA.equals(mode)) {
			return getString(R.string.workshop_download_branch_public_beta);
		}
		if (SteamWorkshopPreferences.BRANCH_MODE_CUSTOM.equals(mode)) {
			String custom = SteamWorkshopPreferences.getCustomDownloadBranch(this);
			return getString(R.string.workshop_download_branch_custom_value, emptyToDash(custom));
		}
		if (SteamWorkshopPreferences.BRANCH_MODE_ASK.equals(mode)) {
			return getString(R.string.workshop_download_branch_ask);
		}
		String inferred = libraryReady ? librarySnapshot.automaticBranch : "";
		return getString(R.string.workshop_download_branch_auto_value, TextUtils.isEmpty(inferred) ? getString(R.string.workshop_download_branch_ask_short) : inferred);
	}

	private String resolvePreferredWorkshopDownloadBranch() {
		String mode = SteamWorkshopPreferences.getDownloadBranchMode(this);
		if (SteamWorkshopPreferences.BRANCH_MODE_ASK.equals(mode)) {
			return "";
		}
		if (SteamWorkshopPreferences.BRANCH_MODE_PUBLIC.equals(mode)) {
			return SteamWorkshopPreferences.BRANCH_MODE_PUBLIC;
		}
		if (SteamWorkshopPreferences.BRANCH_MODE_PUBLIC_BETA.equals(mode)) {
			return SteamWorkshopPreferences.BRANCH_MODE_PUBLIC_BETA;
		}
		if (SteamWorkshopPreferences.BRANCH_MODE_CUSTOM.equals(mode)) {
			return SteamWorkshopPreferences.getCustomDownloadBranch(this);
		}
		return librarySnapshot.automaticBranch;
	}

	private String inferAutomaticWorkshopBranch() {
		LaunchProfileManager.LaunchProfile profile = new LaunchProfileManager(this).getSelectedProfile();
		LaunchProfileManager.GamePayload payload = profile == null ? null : profile.payload;
		String steamBranch = readSteamPayloadBranch(payload == null ? null : payload.manifest);
		if (!TextUtils.isEmpty(steamBranch)) {
			return steamBranch;
		}
		return readSelectedCompatPackBranch(profile);
	}

	private String readSteamPayloadBranch(JSONObject payloadManifest) {
		if (payloadManifest == null) {
			return "";
		}
		JSONObject source = payloadManifest.optJSONObject("source");
		JSONObject steam = source == null ? null : source.optJSONObject("steam");
		return sanitizeWorkshopBranch(steam == null ? "" : steam.optString("branch", ""));
	}

	private String readSelectedCompatPackBranch(LaunchProfileManager.LaunchProfile profile) {
		if (profile == null || TextUtils.isEmpty(profile.compatPackId)) {
			return "";
		}
		List<CompatPackManager.CompatPack> packs = new CompatPackManager(this).listInstalledPacks();
		for (CompatPackManager.CompatPack pack : packs) {
			if (pack == null || !profile.compatPackId.equals(pack.packId)) {
				continue;
			}
			if (!TextUtils.equals(profile.compatTargetId, pack.targetId)) {
				continue;
			}
			String branch = readCompatPackBranch(pack);
			if (!TextUtils.isEmpty(branch)) {
				return branch;
			}
		}
		return "";
	}

	private String readCompatPackBranch(CompatPackManager.CompatPack pack) {
		if (pack == null || pack.manifest == null) {
			return "";
		}
		JSONArray targets = pack.manifest.optJSONArray("targets");
		if (targets != null) {
			for (int i = 0; i < targets.length(); i++) {
				JSONObject target = targets.optJSONObject(i);
				if (target == null) {
					continue;
				}
				String targetId = target.optString("target_id", target.optString("id", ""));
				if (TextUtils.equals(pack.targetId, targetId)) {
					return readBranchField(target);
				}
			}
		}
		JSONObject targetGame = pack.manifest.optJSONObject("target_game");
		String branch = readBranchField(targetGame);
		if (!TextUtils.isEmpty(branch)) {
			return branch;
		}
		return readBranchField(pack.manifest);
	}

	private String readBranchField(JSONObject object) {
		if (object == null) {
			return "";
		}
		for (String key : new String[] { "steam_branch", "game_branch", "branch" }) {
			String value = sanitizeWorkshopBranch(object.optString(key, ""));
			if (!TextUtils.isEmpty(value)) {
				return value;
			}
		}
		return "";
	}

	private String sanitizeWorkshopBranch(String branch) {
		String trimmed = branch == null ? "" : branch.trim();
		return trimmed.replace('\\', '_').replace('/', '_');
	}

	private void showDownloadBranchDialog() {
		String inferred = libraryReady ? librarySnapshot.automaticBranch : "";
		String currentMode = SteamWorkshopPreferences.getDownloadBranchMode(this);
		String[] modes = new String[] {
			SteamWorkshopPreferences.BRANCH_MODE_AUTO,
			SteamWorkshopPreferences.BRANCH_MODE_PUBLIC,
			SteamWorkshopPreferences.BRANCH_MODE_PUBLIC_BETA,
			SteamWorkshopPreferences.BRANCH_MODE_CUSTOM,
			SteamWorkshopPreferences.BRANCH_MODE_ASK
		};
		String[] labels = new String[] {
			getString(R.string.workshop_download_branch_auto_value, TextUtils.isEmpty(inferred) ? getString(R.string.workshop_download_branch_ask_short) : inferred),
			getString(R.string.workshop_download_branch_public),
			getString(R.string.workshop_download_branch_public_beta),
			getString(R.string.workshop_download_branch_custom_value, emptyToDash(SteamWorkshopPreferences.getCustomDownloadBranch(this))),
			getString(R.string.workshop_download_branch_ask)
		};
		int checked = 0;
		for (int i = 0; i < modes.length; i++) {
			if (modes[i].equals(currentMode)) {
				checked = i;
				break;
			}
		}
		new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.workshop_download_branch)
			.setSingleChoiceItems(labels, checked, (dialog, which) -> {
				String selected = modes[which];
				dialog.dismiss();
				if (SteamWorkshopPreferences.BRANCH_MODE_CUSTOM.equals(selected)) {
					showCustomDownloadBranchDialog();
					return;
				}
				SteamWorkshopPreferences.setDownloadBranchMode(this, selected);
				refreshSettingsSummary();
				showSettings();
			})
			.setNegativeButton(android.R.string.cancel, null)
			.show();
	}

	private void showCustomDownloadBranchDialog() {
		TextInputLayout inputLayout = new TextInputLayout(this);
		inputLayout.setHint(getString(R.string.workshop_download_branch_custom_hint));
		inputLayout.setBoxBackgroundColor(ExtraSettingsUi.COLOR_SURFACE);
		TextInputEditText input = new TextInputEditText(inputLayout.getContext());
		input.setSingleLine(true);
		input.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE);
		input.setText(SteamWorkshopPreferences.getCustomDownloadBranch(this));
		inputLayout.addView(input);
		ExtraSettingsUi.scrollableDialog(this, inputLayout)
			.setTitle(R.string.workshop_download_branch_custom)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(android.R.string.ok, (dialog, which) -> {
				String value = input.getText() == null ? "" : input.getText().toString();
				SteamWorkshopPreferences.setCustomDownloadBranch(this, value);
				SteamWorkshopPreferences.setDownloadBranchMode(this, SteamWorkshopPreferences.BRANCH_MODE_CUSTOM);
				refreshSettingsSummary();
				showSettings();
			})
			.show();
	}

	private void showDownloadGroupDialog() {
		TextInputLayout inputLayout = new TextInputLayout(this);
		inputLayout.setHint(getString(R.string.workshop_download_group_hint));
		inputLayout.setBoxBackgroundColor(ExtraSettingsUi.COLOR_SURFACE);
		TextInputEditText input = new TextInputEditText(inputLayout.getContext());
		input.setSingleLine(true);
		input.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE);
		input.setText(SteamWorkshopPreferences.getDownloadGroup(this));
		inputLayout.addView(input);
		ExtraSettingsUi.scrollableDialog(this, inputLayout)
			.setTitle(R.string.workshop_download_group)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(android.R.string.ok, (dialog, which) -> {
				String value = input.getText() == null ? "" : input.getText().toString();
				SteamWorkshopPreferences.setDownloadGroup(this, value);
				refreshSettingsSummary();
				showSettings();
			})
			.show();
	}

	private void showConcurrentChunksDialog() {
		TextInputLayout inputLayout = new TextInputLayout(this);
		inputLayout.setHint(getString(R.string.workshop_concurrent_chunks_hint));
		inputLayout.setBoxBackgroundColor(ExtraSettingsUi.COLOR_SURFACE);
		TextInputEditText input = new TextInputEditText(inputLayout.getContext());
		input.setSingleLine(true);
		input.setInputType(InputType.TYPE_CLASS_NUMBER);
		input.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE);
		input.setText(Integer.toString(SteamWorkshopPreferences.getConcurrentChunks(this)));
		inputLayout.addView(input);
		ExtraSettingsUi.scrollableDialog(this, inputLayout)
			.setTitle(R.string.workshop_concurrent_chunks)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(android.R.string.ok, (dialog, which) -> {
				int value = parseInt(input.getText() == null ? "" : input.getText().toString(), 4);
				SteamWorkshopPreferences.setConcurrentChunks(this, value);
				refreshSettingsSummary();
				showSettings();
			})
			.show();
	}

	private void showModImportConflictDialog(List<ExtraSettingsRepository.ModImportConflict> conflicts, Runnable keepOriginal, Runnable useNew) {
		LinearLayout content = ExtraSettingsUi.vertical(this);
		content.setPadding(ExtraSettingsUi.dp(this, 4), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 4), 0);
		content.addView(ExtraSettingsUi.body(this, getString(R.string.mod_import_conflict_message)));
		for (ExtraSettingsRepository.ModImportConflict conflict : conflicts) {
			TextView conflictTitle = ExtraSettingsUi.text(this, getString(R.string.mod_import_conflict_id_format, conflict.modId), 15, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
			content.addView(conflictTitle, fullWidthTopMargin(12));
			for (ExtraSettingsRepository.ModEntry entry : conflict.existingEntries) {
				content.addView(buildImportConflictInfoCard(getString(R.string.mod_import_conflict_original), entry));
			}
			content.addView(buildImportConflictInfoCard(getString(R.string.mod_import_conflict_incoming), conflict.incomingEntry));
		}
		ScrollView scrollView = new ScrollView(this);
		scrollView.addView(content, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		modImportDialog = new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.mod_import_conflict_title)
			.setView(scrollView)
			.setNegativeButton(R.string.mod_import_conflict_keep_original, (dialog, which) -> keepOriginal.run())
			.setNeutralButton(android.R.string.cancel, (dialog, which) -> keepOriginal.run())
			.setPositiveButton(R.string.mod_import_conflict_use_new, (dialog, which) -> useNew.run())
			.setOnCancelListener(dialog -> keepOriginal.run())
			.show();
	}

	private View buildImportConflictInfoCard(String label, ExtraSettingsRepository.ModEntry entry) {
		MaterialCardView card = ExtraSettingsUi.card(this);
		card.setRadius(ExtraSettingsUi.dp(this, 16));
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.addView(ExtraSettingsUi.text(this, label, 15, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD));
		content.addView(ExtraSettingsUi.body(this, entry.displayName));
		content.addView(ExtraSettingsUi.caption(this, "ID: " + entry.modId));
		content.addView(ExtraSettingsUi.caption(this, getString(R.string.mod_detail_version) + ": " + emptyToDash(entry.version)));
		content.addView(ExtraSettingsUi.caption(this, getString(R.string.mod_detail_path) + ": " + entry.relativePath));
		LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		params.topMargin = ExtraSettingsUi.dp(this, 8);
		card.setLayoutParams(params);
		return card;
	}

	private <T> void runOperation(Operation<T> operation, Success<T> success) {
		runOperation(operation, success, this::showError);
	}

	private <T> void runOperation(Operation<T> operation, Success<T> success, Failure failure) {
		runOperation(operation, success, failure, true);
	}

	private <T> void runOperation(Operation<T> operation, Success<T> success, Failure failure, boolean showTopSpinner) {
		runOperation(operation, success, failure, showTopSpinner, task -> startWorkshopBackgroundThread("sts2-workshop-operation", task));
	}

	private <T> void runOperation(Operation<T> operation, Success<T> success, Failure failure, boolean showTopSpinner, java.util.concurrent.Executor executor) {
		if (!libraryReady || busy || isUiUnavailable()) {
			return;
		}
		busy = true;
		operationShowsSpinner = showTopSpinner;
		updateTopSpinner();
		int session = localSession;
		executor.execute(() -> {
			try {
				requireLocalSession(session);
				T value = operation.run();
				runOnUiThreadIfActive(() -> {
					finishBusy();
					if (localSessionReady(session)) success.run(value);
					else maybeAutoCheckTrackedUpdates();
					if (!pendingDownloadQueue.isEmpty()) pumpDownloadQueue();
				});
			} catch (Exception exception) {
				runOnUiThreadIfActive(() -> {
					finishBusy();
					if (localSessionReady(session)) failure.run(exception);
					else maybeAutoCheckTrackedUpdates();
					if (!pendingDownloadQueue.isEmpty()) pumpDownloadQueue();
				});
			}
		});
	}

	private void finishBusy() {
		busy = false;
		operationShowsSpinner = false;
		updateTopSpinner();
	}

	private void updateTopSpinner() {
		if (progressBar == null) return;
		boolean waitingForList = loadingFirstPage && previewNotice.getVisibility() != View.VISIBLE;
		progressBar.setVisibility(waitingForList || operationShowsSpinner ? View.VISIBLE : View.GONE);
	}

	private void startWorkshopBackgroundThread(String name, Runnable task) {
		Thread thread = new Thread(() -> {
			Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
			task.run();
		}, name);
		thread.start();
	}

	private void showMessage(String message) {
		if (isUiUnavailable()) {
			return;
		}
		View root = findViewById(android.R.id.content);
		if (root != null) {
			Snackbar.make(root, message, Snackbar.LENGTH_LONG).show();
		}
	}

	private void showError(Exception exception) {
		showErrorMessage(userFacingErrorMessage(exception));
	}

	private void showErrorMessage(String message) {
		if (isUiUnavailable()) {
			return;
		}
		new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.error_operation_failed)
			.setMessage(message)
			.setPositiveButton(android.R.string.ok, null)
			.show();
	}

	private void runOnUiThreadIfActive(Runnable action) {
		runOnUiThread(() -> {
			if (!isUiUnavailable()) {
				action.run();
			}
		});
	}

	private boolean isUiUnavailable() {
		return destroyed || isFinishing() || isDestroyed();
	}

	private String userFacingErrorMessage(Exception exception) {
		if (exception instanceof ModInstallStore.BusyException) return getString(R.string.mod_install_busy);
		String message = exception == null || exception.getMessage() == null ? String.valueOf(exception) : exception.getMessage();
		if (exception instanceof SteamWorkshopDownloader.SupplyStationDownloadException) {
			return message;
		}
		if (shouldAppendWorkshopLoginHint(message)) {
			String hint = getString(R.string.workshop_download_login_hint);
			String result = message.contains(hint) ? message : message + "\n\n" + hint;
			if (!SteamWorkshopPreferences.isSupplyStationEnabled(this)) {
				result += "\n\n" + getString(R.string.workshop_supply_station_auth_hint);
			}
			return result;
		}
		if (shouldAppendWorkshopNetworkHint(message)) {
			String hint = getString(R.string.workshop_download_network_hint);
			if (!message.contains(hint)) {
				return message + "\n\n" + hint;
			}
		}
		return message;
	}

	private boolean shouldAppendWorkshopLoginHint(String message) {
		return DownloadFailureMessagesKt.isSteamAuthorizationFailure(message);
	}


	private boolean shouldAppendWorkshopNetworkHint(String message) {
		if (TextUtils.isEmpty(message)) {
			return false;
		}
		if (shouldAppendWorkshopLoginHint(message)) {
			return false;
		}
		String lower = message.toLowerCase(Locale.ROOT);
		return lower.contains("ugc manifest")
			|| lower.contains("unable to download")
			|| lower.contains("timeout")
			|| lower.contains("timed out")
			|| lower.contains("failed to connect")
			|| lower.contains("connection")
			|| lower.contains("unreachable");
	}

	private boolean isCancelled(Exception exception) {
		if (exception == null) {
			return false;
		}
		if (exception instanceof InterruptedException) {
			return true;
		}
		String message = exception.getMessage();
		return message != null && message.toLowerCase(Locale.ROOT).contains("cancel");
	}

	private void openUrl(String url) {
		startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
	}

	private void showImageViewer(String url) {
		String normalized = url == null ? "" : url.trim();
		if (normalized.isEmpty()) {
			return;
		}
		startActivity(WorkshopImageViewerActivity.createIntent(this, normalized));
	}

	private String itemUrl(SteamWorkshopCatalog.Item item) {
		return itemUrl(item.getPublishedFileId());
	}

	private String itemUrl(String publishedFileId) {
		return "https://steamcommunity.com/sharedfiles/filedetails/?id=" + publishedFileId;
	}

	private String updateStatusLabel(SteamWorkshopLibrary.Entry entry) {
		if ("available".equals(entry.updateStatus)) {
			return getString(R.string.workshop_update_available, formatDate(entry.remoteUpdatedAtMs));
		}
		if ("current".equals(entry.updateStatus)) {
			return getString(R.string.workshop_update_current, formatDate(entry.lastCheckedAtMs));
		}
		if ("failed".equals(entry.updateStatus)) {
			return getString(R.string.workshop_update_failed, emptyToDash(entry.lastError));
		}
		if ("unknown".equals(entry.updateStatus)) return getString(R.string.workshop_version_unknown);
		return getString(R.string.workshop_update_unknown);
	}

	private final DateFormat cardDate = DateFormat.getDateInstance(DateFormat.SHORT);

	private String shortDate(long seconds) {
		return seconds > 0L ? cardDate.format(new java.util.Date(seconds * 1000L)) : "—";
	}

	private void bindAuthor(TextView view, SteamWorkshopCatalog.Item item) {
		long id = item.getCreatorSteamId();
		String name = emptyToFallback(item.getAuthorName(), id > 0 ? Long.toString(id) : "");
		view.setText(name.isEmpty() ? "#" + item.getPublishedFileId() : getString(R.string.workshop_item_author, name));
		view.setTextColor(id > 0 ? ExtraSettingsUi.COLOR_PRIMARY : ExtraSettingsUi.COLOR_MUTED);
		view.setContentDescription(id > 0 ? getString(R.string.workshop_by_author, name) : null);
		int generation = listGeneration;
		view.setOnClickListener(id <= 0 ? null : v -> {
			if (generation != listGeneration) return;
			rememberBrowseList();
			authorId = id;
			authorLabel = getString(R.string.workshop_by_author, name);
			openedFromMods = false;
			showScreen(SCREEN_LIST);
			requestFirstPage("", false);
		});
		view.setClickable(id > 0);
	}

	private String itemMetaLine(SteamWorkshopCatalog.Item item) {
		return getString(R.string.workshop_file_size, formatBytes(item.getFileSizeBytes())) + " · "
			+ getString(R.string.workshop_subscriptions, item.getSubscriptions()) + " · "
			+ getString(R.string.workshop_views, item.getViews());
	}

	private String sortLabel(SteamWorkshopCatalog.SortOption option) {
		switch (option) {
			case MOST_RECENT:
				return getString(R.string.workshop_sort_recent);
			case LAST_UPDATED:
				return getString(R.string.workshop_sort_updated);
			case MOST_SUBSCRIBED:
				return getString(R.string.workshop_sort_subscribed);
			case MOST_POPULAR:
			default:
				return getString(R.string.workshop_sort_popular);
		}
	}

	private String timeWindowLabel(SteamWorkshopCatalog.TimeWindow window) {
		switch (window) {
			case THIRTY_DAYS:
				return getString(R.string.workshop_time_30_days);
			case THREE_MONTHS:
				return getString(R.string.workshop_time_3_months);
			case SIX_MONTHS:
				return getString(R.string.workshop_time_6_months);
			case ONE_YEAR:
				return getString(R.string.workshop_time_1_year);
			case ALL_TIME:
				return getString(R.string.workshop_time_all);
			case ONE_WEEK:
			default:
				return getString(R.string.workshop_time_week);
		}
	}

	private String formatBytes(long bytes) {
		return bytes <= 0L ? "—" : Formatter.formatFileSize(this, bytes);
	}

	private String formatDate(long millis) {
		return millis <= 0L ? "—" : DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, Locale.getDefault()).format(new java.util.Date(millis));
	}

	private String formatCount(int value) {
		return String.format(Locale.getDefault(), "%,d", Math.max(0, value));
	}

	private String emptyToDash(String value) {
		return TextUtils.isEmpty(value) ? "—" : value;
	}

	private String emptyToFallback(String value, String fallback) {
		return TextUtils.isEmpty(value) ? (fallback == null ? "" : fallback) : value;
	}

	private int parseInt(String value, int fallback) {
		try {
			return Integer.parseInt(value.trim());
		} catch (Exception ignored) {
			return fallback;
		}
	}

	private LinearLayout.LayoutParams weightedButtonParams(int marginStartDp) {
		LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		params.setMarginStart(ExtraSettingsUi.dp(this, marginStartDp));
		return params;
	}

	private LinearLayout.LayoutParams fullWidthTopMargin(int marginTopDp) {
		LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		params.topMargin = ExtraSettingsUi.dp(this, marginTopDp);
		return params;
	}

	private FrameLayout.LayoutParams matchParams() {
		return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
	}

	private ScrollView contentScrollView() {
		ScrollView scroll = new ScrollView(this);
		scroll.setFillViewport(false);
		scroll.setBackgroundColor(ExtraSettingsUi.COLOR_BACKGROUND);
		SystemBarInsetsHelper.applySystemBarPadding(scroll, false, true, true, true);
		return scroll;
	}

	private LinearLayout contentRoot() {
		LinearLayout content = ExtraSettingsUi.vertical(this);
		int horizontalPadding = ExtraSettingsUi.pageHorizontalPadding(this);
		content.setPadding(horizontalPadding, ExtraSettingsUi.dp(this, 16), horizontalPadding, ExtraSettingsUi.dp(this, 32));
		return content;
	}

	private ImageView imageView(int widthDp, int heightDp, int radiusDp) {
		ImageView image = new ImageView(this);
		GradientDrawable background = new GradientDrawable();
		background.setColor(ExtraSettingsUi.COLOR_SURFACE_VARIANT);
		background.setCornerRadius(ExtraSettingsUi.dp(this, radiusDp));
		image.setBackground(background);
		image.setClipToOutline(true);
		image.setPadding(0, 0, 0, 0);
		image.setLayoutParams(new LinearLayout.LayoutParams(ExtraSettingsUi.dp(this, widthDp), ExtraSettingsUi.dp(this, heightDp)));
		return image;
	}

	private void addDrawerSection(LinearLayout parent, int titleRes) {
		TextView title = ExtraSettingsUi.text(this, getString(titleRes).toUpperCase(Locale.getDefault()), 12, ExtraSettingsUi.COLOR_MUTED, Typeface.BOLD);
		LinearLayout.LayoutParams params = fullWidthTopMargin(parent.getChildCount() == 0 ? 0 : 18);
		params.leftMargin = ExtraSettingsUi.dp(this, 12);
		params.rightMargin = ExtraSettingsUi.dp(this, 12);
		parent.addView(title, params);
	}

	private View drawerItem(int iconRes, int titleRes, boolean active, Runnable onClick) {
		return drawerTextOption(iconRes, getString(titleRes), active, onClick);
	}

	private View drawerTextOption(int iconRes, String label, boolean active, Runnable onClick) {
		LinearLayout row = drawerBaseRow(active);
		row.addView(ExtraSettingsUi.icon(this, iconRes, active ? ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER : ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT, 22));
		TextView title = ExtraSettingsUi.text(this, label, 14, active ? ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER : ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT, active ? Typeface.BOLD : Typeface.NORMAL);
		LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		titleParams.setMarginStart(ExtraSettingsUi.dp(this, 12));
		row.addView(title, titleParams);
		if (active) {
			row.addView(ExtraSettingsUi.icon(this, R.drawable.ic_check_circle_24, ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER, 18));
		}
		row.setOnClickListener(v -> onClick.run());
		return row;
	}

	private LinearLayout drawerBaseRow(boolean active) {
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.setMinimumHeight(ExtraSettingsUi.dp(this, 44));
		row.setPadding(ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 6), ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 6));
		GradientDrawable background = new GradientDrawable();
		background.setColor(active ? ExtraSettingsUi.COLOR_PRIMARY_CONTAINER : Color.TRANSPARENT);
		background.setCornerRadius(ExtraSettingsUi.dp(this, 22));
		row.setBackground(background);
		ExtraSettingsUi.applyRipple(row);
		LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		params.topMargin = ExtraSettingsUi.dp(this, 2);
		row.setLayoutParams(params);
		return row;
	}

	private interface Operation<T> { T run() throws Exception; }
	private interface Success<T> { void run(T value); }
	private interface Failure { void run(Exception exception); }
	private interface BoolConsumer { void accept(boolean value); }

	static final class PendingDownload {
		final SteamWorkshopCatalog.Item item;
		final SteamWorkshopDownloader.BranchOption selectedOption;
		final boolean updateExisting;
		final SteamWorkshopLibrary.Entry installation;
		SteamWorkshopLibrary.Scope scope;

		PendingDownload(SteamWorkshopCatalog.Item item, SteamWorkshopDownloader.BranchOption selectedOption, boolean updateExisting) {
			this(item, selectedOption, updateExisting, null);
		}

		PendingDownload(SteamWorkshopCatalog.Item item, SteamWorkshopDownloader.BranchOption selectedOption, boolean updateExisting, SteamWorkshopLibrary.Entry installation) {
			this.item = item;
			this.selectedOption = selectedOption;
			this.updateExisting = updateExisting;
			this.installation = installation;
		}

		boolean matches(SteamWorkshopCatalog.Item otherItem, SteamWorkshopDownloader.BranchOption otherOption, SteamWorkshopLibrary.Scope otherScope) {
			return (scope == null || otherScope == null || sameScope(scope, otherScope)) && matches(otherItem, otherOption);
		}

		boolean matches(SteamWorkshopCatalog.Item otherItem, SteamWorkshopDownloader.BranchOption otherOption) {
			if (otherItem == null || item.getAppId() != otherItem.getAppId()
				|| !item.getPublishedFileId().equals(otherItem.getPublishedFileId())) {
				return false;
			}
			if (usesSupplyStation(selectedOption) != usesSupplyStation(otherOption)) {
				return false;
			}
			// An unselected request can reuse an existing choice, never replace it.
			if (selectedOption == null || TextUtils.isEmpty(selectedOption.getBranch())) {
				return true;
			}
			if (otherOption == null) {
				return false;
			}
			return selectedOption.getBranch().equals(otherOption.getBranch())
				&& (TextUtils.isEmpty(selectedOption.getManifestId()) || selectedOption.getManifestId().equals(otherOption.getManifestId()))
				&& (TextUtils.isEmpty(selectedOption.getDepotId()) || selectedOption.getDepotId().equals(otherOption.getDepotId()));
		}
	}

	static final class PendingImport {
		final PendingDownload request;
		final SteamWorkshopDownloader.Result result;
		final String groupName;
		ExtraSettingsRepository.PreparedModImport prepared;
		List<ExtraSettingsRepository.ModImportConflict> conflicts;
		List<ExtraSettingsRepository.ModImportConflict> approved;
		boolean waitingForReadiness;
		boolean running;

		PendingImport(PendingDownload request, SteamWorkshopDownloader.Result result, String groupName) {
			this.request = request;
			this.result = result;
			this.groupName = groupName;
		}

		boolean waiting() {
			return conflicts != null || waitingForReadiness;
		}
	}

	static final class DownloadTask {
		final SteamWorkshopCatalog.Item item;
		final String publishedFileId;
		final SteamWorkshopDownloader.CancellationToken cancellationToken = new SteamWorkshopDownloader.CancellationToken();
		final AtomicReference<SteamWorkshopDownloader.Progress> progress = new AtomicReference<>();
		SteamWorkshopDownloader.BranchOption selectedOption;
		SteamWorkshopLibrary.Scope scope;
		PendingImport pendingImport;
		Thread worker;
		int percent;
		String message;
		boolean indeterminate = true;
		boolean downloadStarted;
		boolean importing;
		volatile boolean cancelled;
		volatile boolean committing;

		DownloadTask(SteamWorkshopCatalog.Item item) {
			this.item = item;
			this.publishedFileId = item.getPublishedFileId();
			this.message = item.getTitle();
		}

		boolean isActive() {
			return !cancelled;
		}

		boolean transferring() {
			return !cancelled && downloadStarted && (pendingImport == null || !pendingImport.waiting());
		}

		synchronized boolean beginCommit() {
			if (cancelled) return false;
			committing = true;
			return true;
		}

		synchronized boolean cancel() {
			if (committing) return false;
			cancelled = true;
			cancellationToken.cancel();
			if (worker != null) worker.interrupt();
			return true;
		}

		void markDownloading(String message) {
			downloadStarted = true;
			importing = false;
			indeterminate = true;
			this.message = message == null ? "" : message;
		}

		void markImporting(String message) {
			downloadStarted = true;
			importing = true;
			indeterminate = false;
			percent = 100;
			this.message = message == null ? "" : message;
		}
	}

	private static final class ProgressRingDrawable extends Drawable implements Runnable {
		private static final int START_ANGLE = -90;
		private static final long INDETERMINATE_FRAME_MS = 16L;
		private static final long INDETERMINATE_ROTATION_MS = 1200L;
		private static final float INDETERMINATE_MIN_SWEEP = 42f;
		private static final float INDETERMINATE_SWEEP_DELTA = 118f;
		private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
		private final Paint progressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
		private final RectF arcBounds = new RectF();
		private int progress;
		private boolean indeterminate;

		ProgressRingDrawable(int progressColor, int trackColor) {
			trackPaint.setStyle(Paint.Style.STROKE);
			trackPaint.setStrokeCap(Paint.Cap.ROUND);
			trackPaint.setColor(trackColor);
			progressPaint.setStyle(Paint.Style.STROKE);
			progressPaint.setStrokeCap(Paint.Cap.ROUND);
			progressPaint.setColor(progressColor);
		}

		void setProgress(int progress) {
			int next = Math.max(0, Math.min(100, progress));
			if (this.progress == next) return;
			this.progress = next;
			if (!indeterminate) {
				invalidateSelf();
			}
		}

		void setIndeterminate(boolean indeterminate) {
			if (this.indeterminate == indeterminate) {
				return;
			}
			this.indeterminate = indeterminate;
			if (indeterminate && isVisible()) {
				scheduleNextFrame();
			} else {
				unscheduleSelf(this);
			}
			invalidateSelf();
		}

		@Override
		public void draw(Canvas canvas) {
			int width = getBounds().width();
			int height = getBounds().height();
			float stroke = Math.max(4f, Math.min(width, height) * 0.085f);
			trackPaint.setStrokeWidth(stroke);
			progressPaint.setStrokeWidth(stroke);
			float radius = (Math.min(width, height) - stroke) / 2f - 2f;
			float x = getBounds().exactCenterX(), y = getBounds().exactCenterY();
			arcBounds.set(x - radius, y - radius, x + radius, y + radius);
			canvas.drawArc(arcBounds, 0, 360, false, trackPaint);
			if (indeterminate) {
				float phase = (SystemClock.uptimeMillis() % INDETERMINATE_ROTATION_MS) / (float) INDETERMINATE_ROTATION_MS;
				float angle = phase * 360f;
				float sweepWave = (float) ((Math.sin(phase * Math.PI * 2.0 - Math.PI / 2.0) + 1.0) * 0.5);
				float sweep = INDETERMINATE_MIN_SWEEP + INDETERMINATE_SWEEP_DELTA * sweepWave;
				canvas.drawArc(arcBounds, START_ANGLE + angle - sweep * 0.5f, sweep, false, progressPaint);
				return;
			}
			canvas.drawArc(arcBounds, START_ANGLE, 360f * progress / 100f, false, progressPaint);
		}

		@Override
		public void run() {
			if (!indeterminate || !isVisible()) {
				return;
			}
			invalidateSelf();
			scheduleNextFrame();
		}

		@Override
		public boolean setVisible(boolean visible, boolean restart) {
			boolean changed = super.setVisible(visible, restart);
			if (visible && indeterminate) {
				scheduleNextFrame();
			} else if (!visible) {
				unscheduleSelf(this);
			}
			return changed;
		}

		@Override
		public void setAlpha(int alpha) {
			trackPaint.setAlpha(alpha);
			progressPaint.setAlpha(alpha);
			invalidateSelf();
		}

		@Override
		public void setColorFilter(ColorFilter colorFilter) {
			trackPaint.setColorFilter(colorFilter);
			progressPaint.setColorFilter(colorFilter);
			invalidateSelf();
		}

		@Override
		public int getOpacity() {
			return PixelFormat.TRANSLUCENT;
		}

		private void scheduleNextFrame() {
			unscheduleSelf(this);
			scheduleSelf(this, SystemClock.uptimeMillis() + INDETERMINATE_FRAME_MS);
		}
	}

	private static final class WorkshopImageLoader {
		private final SteamWorkshopActivity activity;
		private final OkHttpClient originalClient;
		private final OkHttpClient directClient;
		private static final int MAX_ACTIVE = 3;
		private final LruCache<String, Bitmap> memoryCache = new LruCache<String, Bitmap>(
			(int) Math.max(4L * 1024 * 1024, Math.min(16L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 16))) {
			@Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
		};
		private final ExecutorService workers = Executors.newFixedThreadPool(MAX_ACTIVE, runnable -> {
			Thread thread = new Thread(() -> {
				Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
				runnable.run();
			}, "sts2-workshop-image");
			return thread;
		});
		// Queue/targets/cache are main-thread owned. Only active jobs reach the executor.
		private final Map<String, ImageJob> jobs = new LinkedHashMap<>();
		private final ArrayDeque<ImageJob> pending = new ArrayDeque<>();
		private int active;
		private boolean closed;

		WorkshopImageLoader(SteamWorkshopActivity activity) {
			this.activity = activity;
			originalClient = buildClient(WorkshopHttpRouteMode.ORIGINAL_ONLY);
			directClient = buildClient(WorkshopHttpRouteMode.DIRECT_ONLY);
		}

		private OkHttpClient buildClient(WorkshopHttpRouteMode mode) {
			return SteamWorkshopDirectAccess.INSTANCE.buildClient(activity, mode, builder -> {
				builder.connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS);
				builder.readTimeout(16, java.util.concurrent.TimeUnit.SECONDS);
				builder.writeTimeout(8, java.util.concurrent.TimeUnit.SECONDS);
				builder.callTimeout(20, java.util.concurrent.TimeUnit.SECONDS);
				builder.protocols(java.util.Collections.singletonList(Protocol.HTTP_1_1));
				builder.connectionPool(new ConnectionPool(4, 30, java.util.concurrent.TimeUnit.SECONDS));
				builder.retryOnConnectionFailure(true);
				return kotlin.Unit.INSTANCE;
			});
		}

		void load(String url, ImageView target) {
			String normalized = normalizeImageUrl(url);
			if (target.getTag() instanceof ImageBinding) {
				ImageBinding previous = (ImageBinding) target.getTag();
				if (previous.url.equals(normalized)) {
					if (target.isAttachedToWindow() && !previous.loaded) enqueue(previous);
					return;
				}
				clear(target);
			}
			target.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
			target.setImageDrawable(MaterialSymbols.drawable(activity, R.drawable.ic_steam_24, ExtraSettingsUi.COLOR_MUTED, 28));
			if (closed || normalized.isEmpty()) return;
			ViewGroup.LayoutParams params = target.getLayoutParams();
			int width = params != null && params.width > 0 ? params.width : ExtraSettingsUi.dp(activity, 160);
			int height = params != null && params.height > 0 ? params.height : width;
			ImageBinding binding = new ImageBinding(normalized, target, width, height);
			target.setTag(binding);
			target.addOnAttachStateChangeListener(binding);
			if (target.isAttachedToWindow()) enqueue(binding);
		}

		void clear(ImageView target) {
			if (target.getTag() instanceof ImageBinding) {
				ImageBinding binding = (ImageBinding) target.getTag();
				cancel(binding);
				target.removeOnAttachStateChangeListener(binding);
			}
			target.setTag(null);
			target.setImageDrawable(null);
		}

		private void enqueue(ImageBinding binding) {
			if (closed || binding.loaded || binding.target.getTag() != binding) return;
			Bitmap cached = memoryCache.get(binding.key);
			if (cached != null) {
				binding.display(cached);
				return;
			}
			ImageJob job = jobs.get(binding.key);
			if (job == null) {
				job = new ImageJob(binding);
				jobs.put(binding.key, job);
				pending.add(job);
			}
			if (!job.targets.contains(binding)) job.targets.add(binding);
			pump();
		}

		private void cancel(ImageBinding binding) {
			ImageJob job = jobs.get(binding.key);
			if (job == null) return;
			job.targets.remove(binding);
			if (!job.targets.isEmpty()) return;
			jobs.remove(binding.key);
			pending.remove(job);
			job.cancelled = true;
			Call call = job.call;
			if (call != null) call.cancel();
		}

		private void pump() {
			while (!closed && active < MAX_ACTIVE && !pending.isEmpty()) {
				ImageJob job = pending.removeFirst();
				active++;
				workers.execute(() -> {
					Bitmap bitmap = null;
					try { bitmap = fetchBitmap(job); } catch (IOException ignored) {} finally {
						Bitmap result = bitmap;
						activity.mainHandler.post(() -> {
							active--;
							if (!closed && !job.cancelled) {
								jobs.remove(job.key, job);
								if (result != null) {
									memoryCache.put(job.key, result);
									for (ImageBinding binding : job.targets) {
										if (binding.target.getTag() == binding && binding.target.isAttachedToWindow()) {
											binding.display(result);
										}
									}
								}
							}
							job.targets.clear();
							pump();
						});
					}
				});
			}
		}

		private final class ImageBinding implements View.OnAttachStateChangeListener {
			final String url, key;
			final ImageView target;
			final int width, height;
			boolean loaded;
			void display(Bitmap bitmap) {
				loaded = true;
				boolean tile = target.getLayoutParams().width == ViewGroup.LayoutParams.MATCH_PARENT;
				target.setScaleType(tile ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER_CROP);
				target.setImageBitmap(bitmap);
			}

			ImageBinding(String url, ImageView target, int width, int height) {
				this.url = url;
				this.key = url + "@" + width + "x" + height;
				this.target = target;
				this.width = width;
				this.height = height;
			}
			@Override public void onViewAttachedToWindow(View view) { enqueue(this); }
			@Override public void onViewDetachedFromWindow(View view) { cancel(this); }
		}

		private static final class ImageJob {
			final String url, key;
			final int width, height;
			final List<ImageBinding> targets = new ArrayList<>();
			volatile boolean cancelled;
			volatile Call call;
			ImageJob(ImageBinding binding) {
				url = binding.url;
				key = binding.key;
				width = binding.width;
				height = binding.height;
			}
		}

		private Bitmap fetchBitmap(ImageJob job) throws IOException {
			IOException failure = null;
			for (WorkshopHttpRouteMode mode : SteamWorkshopDirectAccess.INSTANCE.imageRoutes(activity, job.url)) {
				if (job.cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Image request cancelled.");
				try {
					return fetchBitmap(mode == WorkshopHttpRouteMode.DIRECT_ONLY ? directClient : originalClient, job);
				} catch (IOException error) {
					failure = error;
				}
			}
			throw failure;
		}

		private Bitmap fetchBitmap(OkHttpClient client, ImageJob job) throws IOException {
			Request request = new Request.Builder()
				.url(job.url)
				.header("User-Agent", "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 (KHTML, like Gecko) STS2Workshop/1.0 Mobile Safari/537.36")
				.header("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
				.header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
				.header("Referer", "https://steamcommunity.com/")
				.build();
			Call call = client.newCall(request);
			job.call = call;
			if (job.cancelled) call.cancel();
			File temporary = null;
			try (Response response = call.execute()) {
				if (!response.isSuccessful() || response.body() == null) throw new IOException("Image request failed: HTTP " + response.code());
				// Spool compressed bytes instead of retaining a second full image in heap.
				temporary = File.createTempFile("workshop-image-", ".tmp", activity.getCacheDir());
				try (InputStream input = response.body().byteStream(); FileOutputStream output = new FileOutputStream(temporary)) {
					byte[] buffer = new byte[16384];
					int count;
					while ((count = input.read(buffer)) != -1) {
						if (job.cancelled) throw new IOException("Image request cancelled.");
						output.write(buffer, 0, count);
					}
				}
				if (job.cancelled) throw new IOException("Image request cancelled.");
				BitmapFactory.Options options = new BitmapFactory.Options();
				options.inJustDecodeBounds = true;
				BitmapFactory.decodeFile(temporary.getPath(), options);
				if (options.outWidth <= 0 || options.outHeight <= 0) throw new IOException("Unable to decode image.");
				options.inSampleSize = 1;
				while (options.outWidth / options.inSampleSize > job.width * 2
					|| options.outHeight / options.inSampleSize > job.height * 2) options.inSampleSize *= 2;
				options.inJustDecodeBounds = false;
				Bitmap bitmap = BitmapFactory.decodeFile(temporary.getPath(), options);
				if (bitmap == null) throw new IOException("Unable to decode image.");
				return bitmap;
			} finally {
				job.call = null;
				if (temporary != null) temporary.delete();
			}
		}

		private String normalizeImageUrl(String url) {
			String normalized = url == null ? "" : url.trim();
			normalized = normalized
				.replace("\\/", "/")
				.replace("\\u0026", "&")
				.replace("\\x26", "&")
				.replace("&amp;", "&")
				.trim();
			if (normalized.startsWith("//")) {
				normalized = "https:" + normalized;
			}
			normalized = normalized
				.replace("https://steamcommunity.rmbgame.net/", "https://steamcommunity.com/")
				.replace("http://steamcommunity.rmbgame.net/", "https://steamcommunity.com/")
				.replace("https://steamstore.rmbgame.net/", "https://api.steampowered.com/")
				.replace("http://steamstore.rmbgame.net/", "https://api.steampowered.com/");
			return normalized;
		}

		void shutdown() {
			closed = true;
			for (ImageJob job : jobs.values()) {
				job.cancelled = true;
				job.targets.clear();
				Call call = job.call;
				if (call != null) call.cancel();
			}
			jobs.clear();
			pending.clear();
			// Call.cancel() stops I/O; interrupting OkHttp's connect wait can escape as InterruptedException.
			workers.shutdown();
			originalClient.dispatcher().cancelAll();
			directClient.dispatcher().cancelAll();
			memoryCache.evictAll();
		}
	}
}
