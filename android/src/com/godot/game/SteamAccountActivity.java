package com.godot.game;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.Html;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.MutableLiveData;

import com.godot.game.steam.auth.SteamAuthForegroundService;
import com.godot.game.steam.auth.SteamAuthStore;
import com.godot.game.steam.auth.SteamLoginCoordinator;
import com.godot.game.steam.cloud.Sts2SteamCloudSyncManager;
import com.godot.game.steam.core.SteamSettings;
import com.godot.game.steam.download.Sts2SteamPayloadDownloader;
import com.godot.game.steam.ui.SteamDownloadProgressPanel;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.authentication.AuthenticationException;
import top.apricityx.workshop.steam.protocol.SteamAuthTransactionHandle;
import top.apricityx.workshop.steam.protocol.SteamGuardChallengeType;

public class SteamAccountActivity extends AppCompatActivity {
	public static final String EXTRA_ACCOUNT_IF_NEEDED = "steam_account_if_needed";
	private static final int SAFETY_NOTICE_COUNTDOWN_SECONDS = 5;
	private static final long SAFETY_NOTICE_COUNTDOWN_INTERVAL_MS = 1000L;
	private static final int TAB_DOWNLOAD = 0;
	private static final int TAB_CLOUD = 1;
	private static final int TAB_ACCOUNT = 2;
	private static final int BRANCH_PUBLIC = 0;
	private static final int BRANCH_BETA = 1;
	private static final int BRANCH_CUSTOM = 2;
	private static final int REQUEST_POST_NOTIFICATIONS = 4301;
	private static final String STEAM_ANDROID_PACKAGE = "com.valvesoftware.android.steam.community";

	private ScrollView scroll;
	private SteamAuthPanel authPanel;
	private MaterialButton headerLogout;
	private MaterialButton accountTab;
	private MaterialButton qrLoginButton;
	private MaterialButton continueDownload;
	private Sts2SteamPayloadDownloader.Selection requestedDownload;
	private View accountIdentity;
	private View accountFields;
	private SteamAuthStore.AuthSnapshot displayedAccount;
	private LinearLayout downloadPage;
	private LinearLayout cloudPage;
	private LinearLayout accountPage;
	private TextView profileNameView;
	private TextView profileIdView;
	private TextView profileBadgeView;
	private TextView accountProfileNameView;
	private TextView accountProfileIdView;
	private TextView accountProfileBadgeView;
	private TextView accountUsernameValueView;
	private TextView accountSteamIdValueView;
	private TextView tokenStatusView;
	private TextView accountLastErrorView;
	private LinearLayout accountLastErrorRow;
	private TextView cloudStatusBodyView;
	private TextView cloudPathView;
	private TextView cloudModeValueView;
	private MaterialSwitch settingsSaveSwitch;
	private LinearLayout downloadSetupBlock;
	private LinearLayout resumeDownloads;
	private SteamDownloadProgressPanel downloadProgressPanel;
	private MaterialCardView branchPublicCard;
	private MaterialCardView branchBetaCard;
	private MaterialCardView branchCustomCard;
	private MaterialCardView payloadConcurrentChunksCard;
	private LinearLayout branchCustomDetails;
	private TextInputEditText customBranchInput;
    private View customBranchField;
    private LinearLayout manifestDetails;
    private LinearLayout manualManifestFields;
    private LinearLayout manifestListBlock;
    private android.widget.RadioGroup manifestChoices;
    private TextInputLayout manifestIdLayout;
    private TextInputEditText manifestIdInput;
    private TextInputEditText manifestRequestBranchInput;
    private TextView manifestListStatus;
    private MaterialButton manifestRefreshButton;
    private boolean customManifestMode;
    private boolean manualManifestMode;
    private boolean manifestListLoading;
    private boolean manifestListAttempted;
    private int manifestListGeneration;
    private Thread manifestListThread;
    private String manifestAccountKey = "";
    private Sts2SteamPayloadDownloader.ManifestOption selectedManifest;
	private boolean payloadImported;
	private TextView payloadConcurrentChunksValueView;
	private MaterialButton downloadButton;
	private MaterialButton loginButton;
	private MaterialButton verifyLoginButton;
	private MaterialButton logoutButton;
	private View radioPublic;
	private View radioBeta;
	private View radioCustom;
	private boolean busy;
	private int selectedTab = TAB_DOWNLOAD;
	private int selectedBranch = BRANCH_PUBLIC;
	private PayloadDownload activeDownload;
	private SteamOperationProgressDialog operationDialog;
	private SteamAuthForegroundService.LocalBinder steamAuthBinder;
	private boolean steamAuthServiceBound;
	private boolean steamAuthActive;
	private String pendingAuthUsername;
	private String pendingAuthPassword;
	private boolean pendingQr;
	private AlertDialog loginDialog;
	private AlertDialog storageRecoveryDialog;
	private IBinder lastHandledAuthTerminalBinder;
	private long lastHandledAuthTerminalRevision = -1L;

	private final SteamAuthForegroundService.Listener steamAuthListener = snapshot ->
		runOnUiThread(() -> renderSteamAuthSnapshot(snapshot));

	private final ServiceConnection steamAuthConnection = new ServiceConnection() {
		@Override
		public void onServiceConnected(ComponentName name, IBinder service) {
			if (!(service instanceof SteamAuthForegroundService.LocalBinder)) {
				return;
			}
			steamAuthBinder = (SteamAuthForegroundService.LocalBinder) service;
			steamAuthBinder.registerListener(steamAuthListener);
			consumePendingAuthCredentials();
		}

		@Override
		public void onServiceDisconnected(ComponentName name) {
			steamAuthBinder = null;
		}

		@Override
		public void onBindingDied(ComponentName name) {
			steamAuthBinder = null;
			steamAuthServiceBound = false;
			if (!isFinishing() && !isDestroyed()) {
				bindSteamAuthService();
			}
		}
	};

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		ExtraSettingsUi.applyPhonePortraitTabletFreeOrientation(this);
		SystemBarInsetsHelper.enableEdgeToEdge(this);
        if (savedInstanceState != null) {
            selectedTab = savedInstanceState.getInt("selected_tab", TAB_DOWNLOAD);
            requestedDownload = Sts2SteamPayloadDownloader.Selection.fromLoginRequest(this, savedInstanceState.getBundle("login_download"));
            selectedBranch = savedInstanceState.getInt("download_branch", BRANCH_PUBLIC);
            customManifestMode = savedInstanceState.getBoolean("custom_manifest");
            manualManifestMode = savedInstanceState.getBoolean("manual_manifest");
            if (savedInstanceState.getBoolean("payload_imported")) recordPayloadImportResult();
        } else if (getIntent().getBooleanExtra(EXTRA_ACCOUNT_IF_NEEDED, false)) {
            SteamAuthStore.AuthSnapshot snapshot = SteamAuthStore.readSnapshot(this);
            // Unreadable encrypted storage also needs the account page, where the reset action lives.
            if (snapshot.needsLogin() || snapshot.storageUnavailable) selectedTab = TAB_ACCOUNT;
        }
		buildUi();
        if (savedInstanceState != null) {
            customBranchInput.setText(savedInstanceState.getString("custom_branch_text", ""));
            manifestIdInput.setText(savedInstanceState.getString("manifest_id_text", ""));
            manifestRequestBranchInput.setText(savedInstanceState.getString("manifest_request_branch", ""));
        }
		refreshStatus();
		showFirstOpenSafetyNoticeIfNeeded();
	}

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("selected_tab", selectedTab);
        if (requestedDownload != null) state.putBundle("login_download", requestedDownload.loginRequest());
        state.putInt("download_branch", selectedBranch);
        state.putBoolean("custom_manifest", customManifestMode);
        state.putBoolean("manual_manifest", manualManifestMode);
        state.putBoolean("payload_imported", payloadImported);
        state.putString("custom_branch_text", inputText(customBranchInput));
        state.putString("manifest_id_text", inputText(manifestIdInput));
        state.putString("manifest_request_branch", inputText(manifestRequestBranchInput));
    }

	@Override
	protected void onStart() {
		super.onStart();
		if (PayloadDownload.running != null && activeDownload != PayloadDownload.running) {
			observePayloadDownload(PayloadDownload.running);
		} else if (activeDownload == null) {
			refreshResumeDownloads();
		}
		// The foreground service may have completed while this Activity was stopped and unbound.
		// Refresh persisted account/error state before attaching to any still-active transaction.
		refreshStatusOnly();
		SteamAuthTransactionHandle pending = SteamAuthStore.readPendingAuthTransaction(this);
		if (pending != null) {
			if (pending.isExpired()) {
				// readPendingAuthTransaction already removed this expired generation.
				showMessage(getString(R.string.steam_error_session_expired));
			} else {
				SteamAuthForegroundService.resumePending(this);
			}
		}
		bindSteamAuthService();
	}

	@Override
	protected void onStop() {
		// Credentials are intentionally not recoverable before BeginAuth has produced a persisted
		// handle. If they have not reached the binder yet, leaving the Activity drops them.
		pendingAuthUsername = null;
		pendingAuthPassword = null;
		pendingQr = false;
		if (authPanel != null) authPanel.clear();
		if (steamAuthBinder != null) {
			steamAuthBinder.unregisterListener(steamAuthListener);
			steamAuthBinder = null;
		}
		if (steamAuthServiceBound) {
			unbindService(steamAuthConnection);
			steamAuthServiceBound = false;
		}
		super.onStop();
	}

	@Override
	protected void onDestroy() {
		pendingAuthUsername = null;
		pendingAuthPassword = null;
		pendingQr = false;
		if (loginDialog != null) loginDialog.dismiss();
		if (storageRecoveryDialog != null) storageRecoveryDialog.dismiss();
		dismissOperationDialog();
        cancelManifestListRequest();
		if (downloadProgressPanel != null) {
			downloadProgressPanel.stopAnimations();
		}
		super.onDestroy();
	}

	private void showFirstOpenSafetyNoticeIfNeeded() {
		if (!SteamSettings.hasSeenAccountSafetyNotice(this)) {
			showSafetyNoticeDialog(true);
		}
	}

	private void showSafetyNoticeDialog(boolean requireCountdown) {
		Handler countdownHandler = new Handler(Looper.getMainLooper());
		final Runnable[] countdownTick = new Runnable[1];
		MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.steam_account_safety_notice_title)
			.setMessage(Html.fromHtml(getString(R.string.steam_account_safety_notice_message), Html.FROM_HTML_MODE_LEGACY))
			.setCancelable(!requireCountdown);
		if (requireCountdown) {
			builder.setPositiveButton(getString(R.string.steam_account_safety_notice_wait_button, SAFETY_NOTICE_COUNTDOWN_SECONDS), null);
		} else {
			builder.setPositiveButton(R.string.steam_account_safety_notice_ack_button, null);
		}
		AlertDialog dialog = builder.create();
		dialog.setOnShowListener(shown -> {
			if (!requireCountdown) {
				return;
			}
			dialog.setCanceledOnTouchOutside(false);
			dialog.getButton(DialogInterface.BUTTON_POSITIVE).setEnabled(false);
			dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
				SteamSettings.markAccountSafetyNoticeSeen(this);
				dialog.dismiss();
			});
			countdownTick[0] = new Runnable() {
				private int remainingSeconds = SAFETY_NOTICE_COUNTDOWN_SECONDS;

				@Override
				public void run() {
					if (isFinishing() || isDestroyed() || !dialog.isShowing()) {
						return;
					}
					remainingSeconds--;
					if (remainingSeconds <= 0) {
						dialog.getButton(DialogInterface.BUTTON_POSITIVE).setText(R.string.steam_account_safety_notice_ack_button);
						dialog.getButton(DialogInterface.BUTTON_POSITIVE).setEnabled(true);
						return;
					}
					dialog.getButton(DialogInterface.BUTTON_POSITIVE).setText(getString(R.string.steam_account_safety_notice_wait_button, remainingSeconds));
					countdownHandler.postDelayed(this, SAFETY_NOTICE_COUNTDOWN_INTERVAL_MS);
				}
			};
			countdownHandler.postDelayed(countdownTick[0], SAFETY_NOTICE_COUNTDOWN_INTERVAL_MS);
		});
		dialog.setOnDismissListener(dismissed -> {
			if (countdownTick[0] != null) {
				countdownHandler.removeCallbacks(countdownTick[0]);
			}
		});
		dialog.show();
	}

	private void buildUi() {
		LinearLayout shell = ExtraSettingsUi.vertical(this);
		shell.setBackgroundColor(ExtraSettingsUi.COLOR_BACKGROUND);
		SystemBarInsetsHelper.applySystemBarPaddingWithIme(shell, true, true, true, true);

		shell.addView(buildProfileHeader(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		shell.addView(buildSegmentedTabs(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

		scroll = new ScrollView(this);
		scroll.setFillViewport(false);
		scroll.setBackgroundColor(ExtraSettingsUi.COLOR_BACKGROUND);
		LinearLayout tabContent = ExtraSettingsUi.vertical(this);
		tabContent.setPadding(0, ExtraSettingsUi.dp(this, 12), 0, ExtraSettingsUi.dp(this, 28));
		downloadPage = ExtraSettingsUi.vertical(this);
		cloudPage = ExtraSettingsUi.vertical(this);
		accountPage = ExtraSettingsUi.vertical(this);
		populateDownloadTab(downloadPage);
		populateCloudTab(cloudPage);
		populateAccountTab(accountPage);
		authPanel = new SteamAuthPanel(this, new SteamAuthPanel.Actions() {
			@Override public void openSteam() { openSteamMobileApp(); }
			@Override public void cancel() { cancelSteamAuthentication(); }
			@Override public void retry() { showLoginDialog(); }
			@Override public void copyDiagnostics() { copyLoginDiagnostics(); }
			@Override public void select(String transactionId, SteamGuardChallengeType type) {
				if (steamAuthBinder != null) steamAuthBinder.selectChallenge(transactionId, type);
				else restoreAuthService();
			}
			@Override public void submit(String transactionId, SteamGuardChallengeType type, String code) {
				if (steamAuthBinder != null) steamAuthBinder.submitGuardCode(transactionId, type, code);
				else restoreAuthService();
			}
		});
		ExtraSettingsUi.addCardSpacing(tabContent, authPanel.getView());
		tabContent.addView(downloadPage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		tabContent.addView(cloudPage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		tabContent.addView(accountPage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		ExtraSettingsUi.addResponsiveScrollContent(this, scroll, tabContent);
		shell.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

		setContentView(shell);
		showTab(selectedTab);
	}

	private View buildProfileHeader() {
		LinearLayout header = ExtraSettingsUi.horizontal(this);
		header.setGravity(Gravity.CENTER_VERTICAL);
		int padH = ExtraSettingsUi.pageHorizontalPadding(this);
		header.setPadding(padH, ExtraSettingsUi.dp(this, 14), padH, ExtraSettingsUi.dp(this, 10));
		header.setBackgroundColor(Color.argb(220, 25, 29, 38));

		header.addView(ExtraSettingsUi.iconCircle(this, R.drawable.ic_steam_24, ExtraSettingsUi.COLOR_PRIMARY_CONTAINER, ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER));

		LinearLayout texts = ExtraSettingsUi.vertical(this);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 12));
		header.addView(texts, textParams);

		LinearLayout nameRow = ExtraSettingsUi.horizontal(this);
		nameRow.setGravity(Gravity.CENTER_VERTICAL);
		profileNameView = ExtraSettingsUi.label(this, R.string.steam_not_logged_in);
		profileNameView.setSingleLine(true);
		profileNameView.setEllipsize(TextUtils.TruncateAt.END);
		nameRow.addView(profileNameView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		profileBadgeView = createBadge(getString(R.string.steam_center_offline_badge), false);
		LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		badgeParams.setMarginStart(ExtraSettingsUi.dp(this, 8));
		nameRow.addView(profileBadgeView, badgeParams);
		texts.addView(nameRow);

		profileIdView = ExtraSettingsUi.caption(this, getString(R.string.steam_center_steamid_format, getString(R.string.unknown)));
		profileIdView.setTypeface(Typeface.MONOSPACE);
		LinearLayout.LayoutParams idParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		idParams.topMargin = ExtraSettingsUi.dp(this, 2);
		texts.addView(profileIdView, idParams);

		headerLogout = ExtraSettingsUi.iconButton(this, R.drawable.ic_delete_24);
		headerLogout.setContentDescription(getString(R.string.steam_logout));
		headerLogout.setOnClickListener(v -> confirmLogout());
		header.addView(headerLogout);
		return header;
	}

	private View buildSegmentedTabs() {
		LinearLayout wrap = ExtraSettingsUi.vertical(this);
		int padH = ExtraSettingsUi.pageHorizontalPadding(this);
		wrap.setPadding(padH, ExtraSettingsUi.dp(this, 4), padH, ExtraSettingsUi.dp(this, 4));

		MaterialButtonToggleGroup group = new MaterialButtonToggleGroup(this);
		group.setSingleSelection(true);
		group.setSelectionRequired(true);
		group.setBackgroundColor(Color.TRANSPARENT);

		MaterialButton download = segmentedButton(R.string.steam_center_tab_download);
		MaterialButton cloud = segmentedButton(R.string.steam_center_tab_cloud);
		accountTab = segmentedButton(R.string.steam_center_tab_account);
		download.setId(View.generateViewId());
		cloud.setId(View.generateViewId());
		accountTab.setId(View.generateViewId());
		group.addView(download, segmentedParams());
		group.addView(cloud, segmentedParams());
		group.addView(accountTab, segmentedParams());
		group.check(selectedTab == TAB_CLOUD ? cloud.getId() : (selectedTab == TAB_ACCOUNT ? accountTab.getId() : download.getId()));
		group.addOnButtonCheckedListener((buttonGroup, checkedId, isChecked) -> {
			if (!isChecked) {
				return;
			}
			if (checkedId == cloud.getId()) {
				showTab(TAB_CLOUD);
			} else if (checkedId == accountTab.getId()) {
				showTab(TAB_ACCOUNT);
			} else {
				showTab(TAB_DOWNLOAD);
			}
		});
		wrap.addView(group, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		return wrap;
	}

	private MaterialButton segmentedButton(int textRes) {
		MaterialButton button = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
		button.setText(textRes);
		button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
		button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
		button.setCheckable(true);
		button.setMinHeight(ExtraSettingsUi.dp(this, 44));
		button.setInsetTop(0);
		button.setInsetBottom(0);
		button.setPadding(ExtraSettingsUi.dp(this, 4), 0, ExtraSettingsUi.dp(this, 4), 0);
		button.setTextColor(new ColorStateList(
			new int[][] { new int[] { android.R.attr.state_checked }, new int[] {} },
			new int[] { ExtraSettingsUi.COLOR_PRIMARY, ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT }
		));
		button.setBackgroundTintList(new ColorStateList(
			new int[][] { new int[] { android.R.attr.state_checked }, new int[] {} },
			new int[] { ExtraSettingsUi.COLOR_SURFACE_VARIANT, Color.TRANSPARENT }
		));
		button.setStrokeColor(ColorStateList.valueOf(ExtraSettingsUi.COLOR_OUTLINE));
		button.setStrokeWidth(ExtraSettingsUi.dp(this, 1));
		button.setCornerRadius(ExtraSettingsUi.dp(this, 16));
		return button;
	}

	private LinearLayout.LayoutParams segmentedParams() {
		return new LinearLayout.LayoutParams(0, ExtraSettingsUi.dp(this, 46), 1f);
	}

	private void showTab(int tab) {
		selectedTab = tab;
		if (scroll != null) scroll.scrollTo(0, 0);
		if (downloadPage != null) {
			downloadPage.setVisibility(tab == TAB_DOWNLOAD ? View.VISIBLE : View.GONE);
		}
		if (cloudPage != null) {
			cloudPage.setVisibility(tab == TAB_CLOUD ? View.VISIBLE : View.GONE);
		}
		if (accountPage != null) {
			accountPage.setVisibility(tab == TAB_ACCOUNT ? View.VISIBLE : View.GONE);
		}
		refreshStatusOnly();
	}

	private void populateDownloadTab(LinearLayout root) {
		downloadSetupBlock = ExtraSettingsUi.vertical(this);
		root.addView(downloadSetupBlock);
		continueDownload = ExtraSettingsUi.filledButton(this, R.string.steam_payload_resume, R.drawable.ic_download_24);
		continueDownload.setSingleLine(false);
		continueDownload.setVisibility(View.GONE);
		continueDownload.setOnClickListener(v -> startPayloadDownload(requestedDownload));
		ExtraSettingsUi.addCardSpacing(downloadSetupBlock, continueDownload);
		resumeDownloads = ExtraSettingsUi.vertical(this);
		downloadSetupBlock.addView(resumeDownloads);
		ExtraSettingsUi.addCardSpacing(downloadSetupBlock, buildBranchSection());
		ExtraSettingsUi.addCardSpacing(downloadSetupBlock, buildPayloadConcurrentChunksCard());
		MaterialCardView setupCard = ExtraSettingsUi.card(this);
		LinearLayout setupContent = ExtraSettingsUi.cardContent(this, setupCard);
		downloadButton = ExtraSettingsUi.filledButton(this, R.string.steam_payload_download_button, R.drawable.ic_download_24);
		downloadButton.setOnClickListener(v -> startPayloadDownload(resolvePayloadSelection()));
		setupContent.addView(downloadButton);
		ExtraSettingsUi.addSmallSpacing(setupContent, ExtraSettingsUi.caption(this, getString(R.string.steam_payload_resume_hint)));
		ExtraSettingsUi.addCardSpacing(downloadSetupBlock, setupCard);

		downloadProgressPanel = new SteamDownloadProgressPanel(this);
		downloadProgressPanel.setCancelListener(v -> {
			if (activeDownload != null) {
				activeDownload.control.cancel();
				downloadProgressPanel.setCancelEnabled(false);
			}
		});
		downloadProgressPanel.getView().setVisibility(View.GONE);
		ExtraSettingsUi.addCardSpacing(root, downloadProgressPanel.getView());
	}

	private MaterialCardView buildPayloadConcurrentChunksCard() {
		payloadConcurrentChunksCard = ExtraSettingsUi.clickableCard(this);
		LinearLayout content = ExtraSettingsUi.cardContent(this, payloadConcurrentChunksCard);
		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.addView(ExtraSettingsUi.iconCircle(
			this,
			R.drawable.ic_speed_24,
			ExtraSettingsUi.COLOR_PRIMARY_CONTAINER,
			ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER
		));

		LinearLayout texts = ExtraSettingsUi.vertical(this);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 14));
		row.addView(texts, textParams);
		texts.addView(ExtraSettingsUi.label(this, R.string.steam_payload_concurrent_chunks_title));
		payloadConcurrentChunksValueView = ExtraSettingsUi.caption(this, "");
		payloadConcurrentChunksValueView.setTextColor(ExtraSettingsUi.COLOR_PRIMARY);
		LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		valueParams.topMargin = ExtraSettingsUi.dp(this, 3);
		texts.addView(payloadConcurrentChunksValueView, valueParams);
		row.addView(ExtraSettingsUi.icon(this, R.drawable.ic_chevron_right_24, ExtraSettingsUi.COLOR_MUTED, 20));
		content.addView(row);
		updatePayloadConcurrentChunksValue();

		View.OnClickListener openSelector = v -> {
			if (busy) {
				showMessage(getString(R.string.steam_payload_concurrent_chunks_busy));
				return;
			}
			showPayloadConcurrentChunksSelector();
		};
		payloadConcurrentChunksCard.setOnClickListener(openSelector);
		content.setOnClickListener(openSelector);
		row.setOnClickListener(openSelector);
		return payloadConcurrentChunksCard;
	}

	private void showPayloadConcurrentChunksSelector() {
		int[] values = { 1, 2, 4 };
		String[] labels = {
			getString(R.string.steam_payload_concurrent_chunks_option_1),
			getString(R.string.steam_payload_concurrent_chunks_option_2),
			getString(R.string.steam_payload_concurrent_chunks_option_4)
		};
		int current = SteamSettings.getPayloadConcurrentChunks(this);
		int selected = current == 1 ? 0 : (current == 4 ? 2 : 1);
		new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.steam_payload_concurrent_chunks_title)
			.setSingleChoiceItems(labels, selected, (dialog, which) -> {
				if (busy) {
					dialog.dismiss();
					showMessage(getString(R.string.steam_payload_concurrent_chunks_busy));
					return;
				}
				SteamSettings.setPayloadConcurrentChunks(this, values[which]);
				updatePayloadConcurrentChunksValue();
				dialog.dismiss();
			})
			.setNegativeButton(android.R.string.cancel, null)
			.show();
	}

	private void updatePayloadConcurrentChunksValue() {
		if (payloadConcurrentChunksValueView != null) {
			payloadConcurrentChunksValueView.setText(getString(
				R.string.steam_payload_concurrent_chunks_value,
				SteamSettings.getPayloadConcurrentChunks(this)
			));
		}
	}

	private View buildBranchSection() {
		LinearLayout section = ExtraSettingsUi.vertical(this);
		TextView title = ExtraSettingsUi.caption(this, getString(R.string.steam_branch_section_title).toUpperCase(Locale.getDefault()));
		title.setTypeface(Typeface.DEFAULT_BOLD);
		title.setLetterSpacing(0.08f);
		section.addView(title);

		branchPublicCard = buildBranchCard(
			BRANCH_PUBLIC,
			R.string.steam_branch_public_label,
			R.string.steam_branch_public_badge,
			R.string.steam_branch_public_desc,
			false
		);
		branchBetaCard = buildBranchCard(
			BRANCH_BETA,
			R.string.steam_branch_beta_label,
			R.string.steam_branch_beta_badge,
			R.string.steam_branch_beta_desc,
			true
		);
		branchCustomCard = buildBranchCard(
			BRANCH_CUSTOM,
			R.string.steam_branch_custom_label,
			R.string.steam_branch_custom_badge,
			R.string.steam_branch_custom_desc,
			false
		);
		LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		cardParams.topMargin = ExtraSettingsUi.dp(this, 8);
		section.addView(branchPublicCard, cardParams);
		section.addView(branchBetaCard, copyParams(cardParams));
		section.addView(branchCustomCard, copyParams(cardParams));
		applyBranchSelection();
		return section;
	}

	private LinearLayout.LayoutParams copyParams(LinearLayout.LayoutParams source) {
		LinearLayout.LayoutParams copy = new LinearLayout.LayoutParams(source.width, source.height);
		copy.topMargin = source.topMargin;
		return copy;
	}

	private MaterialCardView buildBranchCard(int branch, int labelRes, int badgeRes, int descRes, boolean warningBadge) {
		MaterialCardView card = ExtraSettingsUi.clickableCard(this);
		// Base gray stroke; styleBranchCard refreshes selected/unselected colors.
		card.setStrokeWidth(ExtraSettingsUi.dp(this, 2));
		card.setStrokeColor(Color.rgb(90, 98, 112));
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.setPadding(ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 14));

		LinearLayout row = ExtraSettingsUi.horizontal(this);
		row.setGravity(Gravity.CENTER_VERTICAL);
		View radio = createRadioDot(false);
		if (branch == BRANCH_PUBLIC) {
			radioPublic = radio;
		} else if (branch == BRANCH_BETA) {
			radioBeta = radio;
		} else {
			radioCustom = radio;
		}
		row.addView(radio);

		LinearLayout texts = ExtraSettingsUi.vertical(this);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(this, 12));
		row.addView(texts, textParams);

		LinearLayout titleRow = ExtraSettingsUi.horizontal(this);
		titleRow.setGravity(Gravity.CENTER_VERTICAL);
		TextView label = ExtraSettingsUi.label(this, labelRes);
		label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
		titleRow.addView(label);
		TextView badge = createBadge(getString(badgeRes), !warningBadge);
		if (warningBadge) {
			badge.setTextColor(ExtraSettingsUi.COLOR_WARNING);
			GradientDrawable bg = new GradientDrawable();
			bg.setColor(Color.argb(60, 255, 201, 111));
			bg.setCornerRadius(ExtraSettingsUi.dp(this, 8));
			badge.setBackground(bg);
		}
		LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		badgeParams.setMarginStart(ExtraSettingsUi.dp(this, 8));
		titleRow.addView(badge, badgeParams);
		texts.addView(titleRow);

		TextView desc = ExtraSettingsUi.caption(this, getString(descRes));
		LinearLayout.LayoutParams descParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		descParams.topMargin = ExtraSettingsUi.dp(this, 3);
		texts.addView(desc, descParams);
		content.addView(row);

        if (branch == BRANCH_CUSTOM) {
            branchCustomDetails = ExtraSettingsUi.vertical(this);
            branchCustomDetails.setVisibility(View.GONE);
            LinearLayout.LayoutParams detailsParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            detailsParams.topMargin = ExtraSettingsUi.dp(this, 12);
            content.addView(branchCustomDetails, detailsParams);
            branchCustomDetails.addView(ExtraSettingsUi.divider(this));
            ExtraSettingsUi.addSmallSpacing(branchCustomDetails, downloadModeToggle(
                R.string.steam_custom_mode_branch, R.string.steam_custom_mode_manifest, customManifestMode,
                value -> { customManifestMode = value; applyCustomDownloadMode(); }
            ));
            TextInputLayout inputLayout = downloadInput(R.string.steam_branch_custom_hint);
            customBranchInput = (TextInputEditText) inputLayout.getEditText();
            customBranchField = inputLayout;
            ExtraSettingsUi.addSmallSpacing(branchCustomDetails, inputLayout);

            manifestDetails = ExtraSettingsUi.vertical(this);
            ExtraSettingsUi.addSmallSpacing(branchCustomDetails, manifestDetails);
            manifestDetails.addView(ExtraSettingsUi.caption(this, getString(R.string.steam_manifest_hint)));
            ExtraSettingsUi.addSmallSpacing(manifestDetails, downloadModeToggle(
                R.string.steam_manifest_mode_list, R.string.steam_manifest_mode_manual, manualManifestMode,
                value -> { manualManifestMode = value; applyCustomDownloadMode(); }
            ));
            manifestListBlock = ExtraSettingsUi.vertical(this);
            ExtraSettingsUi.addSmallSpacing(manifestDetails, manifestListBlock);
            manifestListStatus = ExtraSettingsUi.caption(this, getString(R.string.steam_manifest_list_hint));
            manifestListBlock.addView(manifestListStatus);
            manifestChoices = new android.widget.RadioGroup(this);
            manifestChoices.setOrientation(android.widget.RadioGroup.VERTICAL);
            manifestListBlock.addView(manifestChoices);
            manifestRefreshButton = ExtraSettingsUi.outlineButton(this, R.string.steam_manifest_refresh, R.drawable.ic_sync_24);
            manifestRefreshButton.setOnClickListener(v -> loadCurrentManifests(true));
            ExtraSettingsUi.addSmallSpacing(manifestListBlock, manifestRefreshButton);

            manualManifestFields = ExtraSettingsUi.vertical(this);
            ExtraSettingsUi.addSmallSpacing(manifestDetails, manualManifestFields);
            manifestIdLayout = downloadInput(R.string.steam_manifest_id_hint);
            manifestIdInput = (TextInputEditText) manifestIdLayout.getEditText();
            manifestIdInput.setInputType(InputType.TYPE_CLASS_NUMBER);
            manualManifestFields.addView(manifestIdLayout);
            TextInputLayout requestBranch = downloadInput(R.string.steam_manifest_request_branch_hint);
            manifestRequestBranchInput = (TextInputEditText) requestBranch.getEditText();
            ExtraSettingsUi.addSmallSpacing(manualManifestFields, requestBranch);
            ExtraSettingsUi.addSmallSpacing(manualManifestFields, ExtraSettingsUi.caption(this, getString(R.string.steam_manifest_manual_hint)));
            ExtraSettingsUi.addSmallSpacing(manifestDetails, ExtraSettingsUi.caption(this, getString(R.string.steam_manifest_compat_warning)));
            applyCustomDownloadMode();
        }

		card.setOnClickListener(v -> {
			if (busy) {
				return;
			}
			selectedBranch = branch;
			applyBranchSelection();
		});
		return card;
	}

    private MaterialButtonToggleGroup downloadModeToggle(int firstLabel, int secondLabel, boolean secondSelected, java.util.function.Consumer<Boolean> changed) {
        MaterialButtonToggleGroup group = new MaterialButtonToggleGroup(this);
        group.setSingleSelection(true);
        group.setSelectionRequired(true);
        MaterialButton first = segmentedButton(firstLabel);
        MaterialButton second = segmentedButton(secondLabel);
        first.setId(View.generateViewId());
        second.setId(View.generateViewId());
        group.addView(first, new LinearLayout.LayoutParams(0, ExtraSettingsUi.dp(this, 48), 1f));
        group.addView(second, new LinearLayout.LayoutParams(0, ExtraSettingsUi.dp(this, 48), 1f));
        group.check(secondSelected ? second.getId() : first.getId());
        group.addOnButtonCheckedListener((buttons, checkedId, checked) -> {
            if (checked) changed.accept(checkedId == second.getId());
        });
        return group;
    }

    private TextInputLayout downloadInput(int hint) {
        TextInputLayout layout = new TextInputLayout(this);
        layout.setHint(getString(hint));
        layout.setBoxBackgroundMode(TextInputLayout.BOX_BACKGROUND_OUTLINE);
        layout.setBoxBackgroundColor(ExtraSettingsUi.COLOR_SURFACE);
        TextInputEditText input = new TextInputEditText(layout.getContext());
        input.setSingleLine(true);
        input.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE);
        input.setHintTextColor(ExtraSettingsUi.COLOR_MUTED);
        layout.addView(input);
        return layout;
    }

    private static String inputText(TextInputEditText input) {
        return input == null || input.getText() == null ? "" : input.getText().toString().trim();
    }

    private void applyCustomDownloadMode() {
        if (manifestDetails == null) return;
        customBranchField.setVisibility(customManifestMode ? View.GONE : View.VISIBLE);
        manifestDetails.setVisibility(customManifestMode ? View.VISIBLE : View.GONE);
        manifestListBlock.setVisibility(manualManifestMode ? View.GONE : View.VISIBLE);
        manualManifestFields.setVisibility(manualManifestMode ? View.VISIBLE : View.GONE);
        if (selectedTab == TAB_DOWNLOAD && selectedBranch == BRANCH_CUSTOM && customManifestMode && !manualManifestMode
            && displayedAccount != null && !manifestListAttempted) {
            loadCurrentManifests(false);
        }
    }

    private void cancelManifestListRequest() {
        manifestListGeneration++;
        if (manifestListLoading) {
            manifestListAttempted = false;
            manifestListStatus.setText(R.string.steam_manifest_list_hint);
        }
        if (manifestListThread != null) {
            manifestListThread.interrupt();
            manifestListThread = null;
        }
        manifestListLoading = false;
    }

    private void loadCurrentManifests(boolean manualRefresh) {
        if (manifestListLoading || busy || steamAuthActive) return;
        SteamAuthStore.AuthSnapshot snapshot = SteamAuthStore.readSnapshot(this);
        if (snapshot.storageUnavailable) {
            manifestListAttempted = true;
            manifestListStatus.setText(R.string.steam_health_storage);
            showStorageRecovery();
            return;
        }
        if (snapshot.needsLogin()) {
            manifestListStatus.setText(R.string.steam_manifest_list_login_required);
            if (manualRefresh) showLoginDialog();
            return;
        }
        manifestListAttempted = true;
        manifestListLoading = true;
        int generation = ++manifestListGeneration;
        manifestListStatus.setText(R.string.steam_manifest_loading);
        manifestRefreshButton.setEnabled(false);
        Context appContext = getApplicationContext();
        manifestListThread = new Thread(() -> {
            try {
                List<Sts2SteamPayloadDownloader.ManifestOption> options = new Sts2SteamPayloadDownloader(appContext).listCurrentManifests();
                runOnUiThread(() -> {
                    if (generation != manifestListGeneration || isDestroyed() || isFinishing()) return;
                    manifestListThread = null;
                    manifestListLoading = false;
                    renderManifestChoices(options);
                    updateDownloadUiVisibility();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (generation != manifestListGeneration || isDestroyed() || isFinishing()) return;
                    manifestListThread = null;
                    manifestListLoading = false;
                    refreshStatusOnly();
                    manifestListStatus.setText(getString(R.string.steam_manifest_list_failed, formatOperationError(error)));
                });
            }
        }, "sts2-steam-manifest-list");
        manifestListThread.start();
    }

    private void renderManifestChoices(List<Sts2SteamPayloadDownloader.ManifestOption> options) {
        Sts2SteamPayloadDownloader.ManifestOption previous = selectedManifest;
        selectedManifest = null;
        manifestChoices.removeAllViews();
        manifestListStatus.setText(options.isEmpty() ? R.string.steam_manifest_list_empty : R.string.steam_manifest_list_hint);
        for (Sts2SteamPayloadDownloader.ManifestOption option : options) {
            com.google.android.material.radiobutton.MaterialRadioButton choice = new com.google.android.material.radiobutton.MaterialRadioButton(this);
            choice.setId(View.generateViewId());
            choice.setMinHeight(ExtraSettingsUi.dp(this, 64));
            choice.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE);
            choice.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            String updated = option.getBranchUpdatedAt() > 0
                ? android.text.format.DateFormat.getDateFormat(this).format(new java.util.Date(option.getBranchUpdatedAt() * 1000L))
                : getString(R.string.unknown);
            choice.setText(getString(R.string.steam_manifest_option, option.getBranch(), option.getManifestId(), updated));
            manifestChoices.addView(choice, new android.widget.RadioGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            choice.setOnCheckedChangeListener((button, checked) -> {
                if (checked) selectedManifest = option;
            });
            if (previous != null && previous.getBranch().equals(option.getBranch()) && previous.getManifestId().equals(option.getManifestId())) {
                choice.setChecked(true);
            }
        }
    }

    private Sts2SteamPayloadDownloader.Selection resolvePayloadSelection() {
        if (selectedBranch == BRANCH_CUSTOM && customManifestMode) {
            if (!manualManifestMode) {
                if (selectedManifest == null) {
                    showMessage(getString(R.string.steam_manifest_choose_required));
                    return null;
                }
                return Sts2SteamPayloadDownloader.Selection.fromCurrentManifest(selectedManifest);
            }
            try {
                Sts2SteamPayloadDownloader.Selection selection = Sts2SteamPayloadDownloader.Selection.forManifest(
                    inputText(manifestIdInput), inputText(manifestRequestBranchInput));
                manifestIdLayout.setError(null);
                return selection;
            } catch (IllegalArgumentException error) {
                manifestIdLayout.setError(getString(R.string.steam_manifest_id_invalid));
                manifestIdInput.requestFocus();
                return null;
            }
        }
        String branch = resolveSelectedBranch();
        if (TextUtils.isEmpty(branch)) {
            showMessage(getString(R.string.steam_branch_custom_required));
            return null;
        }
        return Sts2SteamPayloadDownloader.Selection.forBranch(branch);
    }

	private void applyBranchSelection() {
		styleBranchCard(branchPublicCard, radioPublic, selectedBranch == BRANCH_PUBLIC);
		styleBranchCard(branchBetaCard, radioBeta, selectedBranch == BRANCH_BETA);
		styleBranchCard(branchCustomCard, radioCustom, selectedBranch == BRANCH_CUSTOM);
		if (branchCustomDetails != null) {
			branchCustomDetails.setVisibility(selectedBranch == BRANCH_CUSTOM ? View.VISIBLE : View.GONE);
		}
        applyCustomDownloadMode();
	}

	private void styleBranchCard(MaterialCardView card, View radio, boolean selected) {
		if (card == null) {
			return;
		}
		// Unselected: gray outline; selected: theme primary outline (clearer than bg alone).
		int grayStroke = Color.rgb(90, 98, 112);
		card.setStrokeWidth(ExtraSettingsUi.dp(this, selected ? 2.5f : 2f));
		card.setStrokeColor(selected ? ExtraSettingsUi.COLOR_PRIMARY : grayStroke);
		card.setCardBackgroundColor(selected ? Color.rgb(30, 50, 39) : Color.rgb(24, 28, 36));
		if (radio instanceof ViewGroup) {
			View inner = ((ViewGroup) radio).getChildCount() > 0 ? ((ViewGroup) radio).getChildAt(0) : null;
			if (inner != null) {
				GradientDrawable fill = new GradientDrawable();
				fill.setShape(GradientDrawable.OVAL);
				fill.setColor(selected ? ExtraSettingsUi.COLOR_PRIMARY : Color.TRANSPARENT);
				inner.setBackground(fill);
			}
			GradientDrawable outer = new GradientDrawable();
			outer.setShape(GradientDrawable.OVAL);
			outer.setStroke(ExtraSettingsUi.dp(this, 2), selected ? ExtraSettingsUi.COLOR_PRIMARY : grayStroke);
			outer.setColor(Color.TRANSPARENT);
			radio.setBackground(outer);
		}
	}

	private View createRadioDot(boolean selected) {
		FrameLayout outer = new FrameLayout(this);
		int size = ExtraSettingsUi.dp(this, 20);
		outer.setLayoutParams(new LinearLayout.LayoutParams(size, size));
		GradientDrawable ring = new GradientDrawable();
		ring.setShape(GradientDrawable.OVAL);
		ring.setStroke(ExtraSettingsUi.dp(this, 2), selected ? ExtraSettingsUi.COLOR_PRIMARY : ExtraSettingsUi.COLOR_OUTLINE);
		ring.setColor(Color.TRANSPARENT);
		outer.setBackground(ring);
		View inner = new View(this);
		int innerSize = ExtraSettingsUi.dp(this, 10);
		FrameLayout.LayoutParams innerParams = new FrameLayout.LayoutParams(innerSize, innerSize, Gravity.CENTER);
		GradientDrawable fill = new GradientDrawable();
		fill.setShape(GradientDrawable.OVAL);
		fill.setColor(selected ? ExtraSettingsUi.COLOR_PRIMARY : Color.TRANSPARENT);
		inner.setBackground(fill);
		outer.addView(inner, innerParams);
		return outer;
	}

	private void populateCloudTab(LinearLayout root) {
		MaterialCardView statusCard = ExtraSettingsUi.card(this);
		LinearLayout statusContent = ExtraSettingsUi.cardContent(this, statusCard);
		statusContent.addView(ExtraSettingsUi.iconTitleRow(this, R.drawable.ic_cloud_sync_24, R.string.steam_cloud_title, R.string.steam_cloud_subtitle, null));
		cloudStatusBodyView = ExtraSettingsUi.body(this, "");
		ExtraSettingsUi.addSmallSpacing(statusContent, cloudStatusBodyView);
		ExtraSettingsUi.addSmallSpacing(statusContent, CloudSaveDialog.button(this));
		ExtraSettingsUi.addSmallSpacing(statusContent, ExtraSettingsUi.body(this, R.string.cloud_save_namespace_hint));
		ExtraSettingsUi.addSmallSpacing(statusContent, ExtraSettingsUi.caption(this, getString(R.string.cloud_mod_save_transfer_hint)));

		TextView pathLabel = ExtraSettingsUi.caption(this, getString(R.string.steam_cloud_path_label));
		ExtraSettingsUi.addSmallSpacing(statusContent, pathLabel);
		LinearLayout pathRow = ExtraSettingsUi.horizontal(this);
		pathRow.setGravity(Gravity.CENTER_VERTICAL);
		pathRow.setPadding(ExtraSettingsUi.dp(this, 10), ExtraSettingsUi.dp(this, 10), ExtraSettingsUi.dp(this, 10), ExtraSettingsUi.dp(this, 10));
		GradientDrawable pathBg = new GradientDrawable();
		pathBg.setColor(ExtraSettingsUi.COLOR_SURFACE);
		pathBg.setCornerRadius(ExtraSettingsUi.dp(this, 12));
		pathBg.setStroke(ExtraSettingsUi.dp(this, 1), ExtraSettingsUi.COLOR_OUTLINE);
		pathRow.setBackground(pathBg);
		cloudPathView = ExtraSettingsUi.caption(this, "");
		cloudPathView.setTypeface(Typeface.MONOSPACE);
		cloudPathView.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT);
		pathRow.addView(cloudPathView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		MaterialButton copy = ExtraSettingsUi.iconButton(this, R.drawable.ic_content_copy_24);
		copy.setContentDescription(getString(R.string.file_browser_copy));
		copy.setOnClickListener(v -> {
			CharSequence path = cloudPathView.getText();
			if (!TextUtils.isEmpty(path)) {
				ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
				if (clipboard != null) {
					clipboard.setPrimaryClip(ClipData.newPlainText("steam-cloud-path", path));
					showMessage(getString(R.string.steam_cloud_path_copied));
				}
			}
		});
		pathRow.addView(copy);
		ExtraSettingsUi.addSmallSpacing(statusContent, pathRow);

		MaterialCardView modeRow = ExtraSettingsUi.clickableCard(this);
		LinearLayout modeContent = ExtraSettingsUi.cardContent(this, modeRow);
		LinearLayout modeInner = ExtraSettingsUi.horizontal(this);
		modeInner.setGravity(Gravity.CENTER_VERTICAL);
		LinearLayout modeTexts = ExtraSettingsUi.vertical(this);
		modeTexts.addView(ExtraSettingsUi.label(this, R.string.steam_cloud_mode_title));
		cloudModeValueView = ExtraSettingsUi.caption(this, cloudModeLabel(SteamSettings.getCloudMode(this)));
		LinearLayout.LayoutParams modeValueParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		modeValueParams.topMargin = ExtraSettingsUi.dp(this, 2);
		modeTexts.addView(cloudModeValueView, modeValueParams);
		modeInner.addView(modeTexts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		modeInner.addView(ExtraSettingsUi.icon(this, R.drawable.ic_chevron_right_24, ExtraSettingsUi.COLOR_MUTED, 20));
		modeContent.addView(modeInner);
		// Nested card clicks can be flaky; also surface busy state instead of silent no-op.
		View.OnClickListener openModeSheet = v -> {
			if (busy) {
				showMessage(getString(R.string.steam_status_cloud_busy));
				return;
			}
			showCloudModeBottomSheet();
		};
		modeRow.setOnClickListener(openModeSheet);
		modeContent.setOnClickListener(openModeSheet);
		modeInner.setOnClickListener(openModeSheet);
		ExtraSettingsUi.addSmallSpacing(statusContent, modeRow);

		settingsSaveSwitch = new MaterialSwitch(this);
		settingsSaveSwitch.setText(R.string.steam_cloud_sync_settings_save);
		settingsSaveSwitch.setTextColor(ExtraSettingsUi.COLOR_ON_SURFACE);
		settingsSaveSwitch.setChecked(SteamSettings.shouldSyncSettingsSave(this));
		settingsSaveSwitch.setOnCheckedChangeListener((button, checked) -> SteamSettings.setSyncSettingsSave(this, checked));
		ExtraSettingsUi.addSmallSpacing(statusContent, settingsSaveSwitch);
		TextView settingsHint = ExtraSettingsUi.caption(this, getString(R.string.steam_cloud_sync_settings_save_hint));
		ExtraSettingsUi.addSmallSpacing(statusContent, settingsHint);
		ExtraSettingsUi.addCardSpacing(root, statusCard);

		LinearLayout actions = ExtraSettingsUi.vertical(this);
		LinearLayout row1 = ExtraSettingsUi.horizontal(this);
		row1.addView(buildCloudActionTile(R.drawable.ic_sync_24, R.string.steam_cloud_refresh, R.string.steam_cloud_action_refresh_hint, v -> sync(CloudSyncQueue.Action.REFRESH, false)), gridParams(0));
		row1.addView(buildCloudActionTile(R.drawable.ic_download_24, R.string.steam_cloud_pull, R.string.steam_cloud_action_pull_hint, v -> confirmCloudOverwrite()), gridParams(8));
		actions.addView(row1);
		LinearLayout row2 = ExtraSettingsUi.horizontal(this);
		LinearLayout.LayoutParams row2Params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		row2Params.topMargin = ExtraSettingsUi.dp(this, 8);
		actions.addView(row2, row2Params);
		row2.addView(buildCloudActionTile(R.drawable.ic_upload_file_24, R.string.steam_cloud_push, R.string.steam_cloud_action_push_hint, v -> sync(CloudSyncQueue.Action.PUSH, false)), gridParams(0));
		row2.addView(buildCloudActionTile(R.drawable.ic_upload_file_24, R.string.steam_cloud_force_push, R.string.steam_cloud_action_force_hint, v -> confirmForcePush()), gridParams(8));
		ExtraSettingsUi.addCardSpacing(root, actions);
	}

	private View buildCloudActionTile(int iconRes, int titleRes, int hintRes, View.OnClickListener listener) {
		MaterialCardView card = ExtraSettingsUi.clickableCard(this);
		LinearLayout content = ExtraSettingsUi.cardContent(this, card);
		content.setGravity(Gravity.CENTER_HORIZONTAL);
		content.setPadding(ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 16), ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 16));
		content.addView(ExtraSettingsUi.iconCircle(this, iconRes, ExtraSettingsUi.COLOR_SECONDARY_CONTAINER, ExtraSettingsUi.COLOR_PRIMARY));
		TextView title = ExtraSettingsUi.label(this, titleRes);
		title.setGravity(Gravity.CENTER);
		title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
		LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		titleParams.topMargin = ExtraSettingsUi.dp(this, 10);
		content.addView(title, titleParams);
		TextView hint = ExtraSettingsUi.caption(this, getString(hintRes));
		hint.setGravity(Gravity.CENTER);
		LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		hintParams.topMargin = ExtraSettingsUi.dp(this, 4);
		content.addView(hint, hintParams);
		card.setOnClickListener(listener);
		return card;
	}

	private LinearLayout.LayoutParams gridParams(int marginStartDp) {
		LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		if (marginStartDp > 0) {
			params.setMarginStart(ExtraSettingsUi.dp(this, marginStartDp));
		}
		return params;
	}

	private void populateAccountTab(LinearLayout root) {
		// Discord-style profile: gradient banner stays behind the avatar ring.
		MaterialCardView profileCard = ExtraSettingsUi.card(this);
		profileCard.setPadding(0, 0, 0, 0);
		profileCard.setClipChildren(false);
		profileCard.setClipToPadding(false);
		profileCard.setClipToOutline(false);
		LinearLayout profileRoot = ExtraSettingsUi.vertical(this);
		profileRoot.setClipChildren(false);
		profileRoot.setClipToPadding(false);
		profileCard.addView(profileRoot, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

		int bannerHeight = ExtraSettingsUi.dp(this, 96);
		int avatarSize = ExtraSettingsUi.dp(this, 80);
		int avatarOverlap = avatarSize / 2;
		FrameLayout header = new FrameLayout(this);
		header.setClipChildren(false);
		header.setClipToPadding(false);
		// Extra height so the avatar (half on banner) is not clipped by siblings.
		LinearLayout.LayoutParams headerParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, bannerHeight + avatarOverlap + ExtraSettingsUi.dp(this, 8));
		profileRoot.addView(header, headerParams);

		View banner = new View(this);
		GradientDrawable bannerBg = new GradientDrawable(
			GradientDrawable.Orientation.TL_BR,
			new int[] { Color.rgb(31, 79, 49), Color.rgb(25, 29, 38), Color.rgb(42, 47, 61) }
		);
		banner.setBackground(bannerBg);
		header.addView(banner, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, bannerHeight));

		FrameLayout avatarWrap = new FrameLayout(this);
		GradientDrawable avatarRing = new GradientDrawable();
		avatarRing.setShape(GradientDrawable.OVAL);
		avatarRing.setColor(ExtraSettingsUi.COLOR_SURFACE_CONTAINER);
		avatarRing.setStroke(ExtraSettingsUi.dp(this, 5), ExtraSettingsUi.COLOR_SURFACE_CONTAINER);
		avatarWrap.setBackground(avatarRing);
		avatarWrap.setElevation(ExtraSettingsUi.dp(this, 6));
		FrameLayout.LayoutParams avatarWrapParams = new FrameLayout.LayoutParams(avatarSize, avatarSize);
		avatarWrapParams.gravity = Gravity.START | Gravity.TOP;
		avatarWrapParams.leftMargin = ExtraSettingsUi.dp(this, 18);
		avatarWrapParams.topMargin = bannerHeight - avatarOverlap;
		header.addView(avatarWrap, avatarWrapParams);

		// Inner circle sized smaller than ring so the ring stroke remains visible.
		LinearLayout avatarInner = new LinearLayout(this);
		avatarInner.setGravity(Gravity.CENTER);
		GradientDrawable avatarFill = new GradientDrawable();
		avatarFill.setShape(GradientDrawable.OVAL);
		avatarFill.setColor(ExtraSettingsUi.COLOR_PRIMARY_CONTAINER);
		avatarInner.setBackground(avatarFill);
		int innerSize = avatarSize - ExtraSettingsUi.dp(this, 10);
		FrameLayout.LayoutParams avatarInnerParams = new FrameLayout.LayoutParams(innerSize, innerSize, Gravity.CENTER);
		avatarWrap.addView(avatarInner, avatarInnerParams);
		android.widget.ImageView steamIcon = ExtraSettingsUi.icon(this, R.drawable.ic_steam_24, ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER, 36);
		avatarInner.addView(steamIcon);

		LinearLayout body = ExtraSettingsUi.vertical(this);
		body.setPadding(ExtraSettingsUi.dp(this, 18), ExtraSettingsUi.dp(this, 4), ExtraSettingsUi.dp(this, 18), ExtraSettingsUi.dp(this, 18));
		profileRoot.addView(body);

		LinearLayout nameRow = ExtraSettingsUi.horizontal(this);
		nameRow.setGravity(Gravity.CENTER_VERTICAL);
		accountProfileNameView = ExtraSettingsUi.text(this, getString(R.string.steam_not_logged_in), 22, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		nameRow.addView(accountProfileNameView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
		accountProfileBadgeView = createBadge(getString(R.string.steam_center_offline_badge), false);
		nameRow.addView(accountProfileBadgeView);
		accountIdentity = nameRow;
		body.addView(nameRow);

		accountProfileIdView = ExtraSettingsUi.caption(this, getString(R.string.steam_center_steamid_format, getString(R.string.unknown)));
		accountProfileIdView.setTypeface(Typeface.MONOSPACE);
		LinearLayout.LayoutParams idParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		idParams.topMargin = ExtraSettingsUi.dp(this, 4);
		body.addView(accountProfileIdView, idParams);

		MaterialCardView fieldsCard = ExtraSettingsUi.card(this);
		fieldsCard.setRadius(ExtraSettingsUi.dp(this, 16));
		fieldsCard.setCardBackgroundColor(ExtraSettingsUi.COLOR_SURFACE);
		LinearLayout fields = ExtraSettingsUi.cardContent(this, fieldsCard);
		fields.setPadding(ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 12), ExtraSettingsUi.dp(this, 14), ExtraSettingsUi.dp(this, 12));
		LinearLayout identifiers = ExtraSettingsUi.vertical(this);
		accountFields = identifiers;
		fields.addView(identifiers);
		accountUsernameValueView = addProfileField(identifiers, R.string.steam_account_profile_username, getString(R.string.steam_not_logged_in), false);
		identifiers.addView(ExtraSettingsUi.divider(this), dividerParams());
		accountSteamIdValueView = addProfileField(identifiers, R.string.steam_account_profile_steamid, getString(R.string.unknown), true);
		identifiers.addView(ExtraSettingsUi.divider(this), dividerParams());
		tokenStatusView = addProfileField(fields, R.string.steam_account_profile_token, getString(R.string.steam_account_token_status_empty), false);
		accountLastErrorRow = ExtraSettingsUi.vertical(this);
		accountLastErrorRow.setVisibility(View.GONE);
		accountLastErrorRow.addView(ExtraSettingsUi.divider(this), dividerParams());
		accountLastErrorView = addProfileField(accountLastErrorRow, R.string.steam_account_profile_last_error, "", false);
		accountLastErrorView.setTextColor(ExtraSettingsUi.COLOR_ERROR);
		fields.addView(accountLastErrorRow);
		LinearLayout.LayoutParams fieldsParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		fieldsParams.topMargin = ExtraSettingsUi.dp(this, 16);
		body.addView(fieldsCard, fieldsParams);

		loginButton = ExtraSettingsUi.filledButton(this, R.string.steam_signin_password, R.drawable.ic_badge_24);
		loginButton.setOnClickListener(v -> showLoginDialog());
		ExtraSettingsUi.addSmallSpacing(body, loginButton);
		qrLoginButton = qrButton();
		ExtraSettingsUi.addSmallSpacing(body, qrLoginButton);
		verifyLoginButton = ExtraSettingsUi.outlineButton(this, R.string.steam_verify_login, R.drawable.ic_check_circle_24);
		verifyLoginButton.setOnClickListener(v -> verifyLogin());
		ExtraSettingsUi.addSmallSpacing(body, verifyLoginButton);
		logoutButton = ExtraSettingsUi.outlineButton(this, R.string.steam_logout, R.drawable.ic_delete_24);
		logoutButton.setOnClickListener(v -> confirmLogout());
		LinearLayout.LayoutParams logoutParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		logoutParams.topMargin = ExtraSettingsUi.dp(this, 8);
		body.addView(logoutButton, logoutParams);

		ExtraSettingsUi.addCardSpacing(root, profileCard);
		MaterialButton diagnostics = ExtraSettingsUi.outlineButton(this, R.string.steam_auth_copy_diagnostics, R.drawable.ic_content_copy_24);
		diagnostics.setOnClickListener(v -> copyLoginDiagnostics());
		ExtraSettingsUi.addCardSpacing(root, diagnostics);

		MaterialButton openSafety = ExtraSettingsUi.outlineButton(this, R.string.steam_account_safety_notice_open, R.drawable.ic_info_24);
		openSafety.setOnClickListener(v -> showSafetyNoticeDialog(false));
		ExtraSettingsUi.addCardSpacing(root, openSafety);
	}

	private TextView addProfileField(LinearLayout parent, int labelRes, String value, boolean mono) {
		LinearLayout field = ExtraSettingsUi.vertical(this);
		TextView label = ExtraSettingsUi.caption(this, getString(labelRes).toUpperCase(Locale.getDefault()));
		label.setTypeface(Typeface.DEFAULT_BOLD);
		label.setLetterSpacing(0.06f);
		field.addView(label);
		TextView valueView = ExtraSettingsUi.text(this, value == null ? "" : value, 15, ExtraSettingsUi.COLOR_ON_SURFACE, Typeface.BOLD);
		if (mono) {
			valueView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
		}
		LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
		valueParams.topMargin = ExtraSettingsUi.dp(this, 3);
		field.addView(valueView, valueParams);
		parent.addView(field, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
		return valueView;
	}

	private LinearLayout.LayoutParams dividerParams() {
		LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ExtraSettingsUi.dp(this, 1));
		params.topMargin = ExtraSettingsUi.dp(this, 10);
		params.bottomMargin = ExtraSettingsUi.dp(this, 10);
		return params;
	}

	private void showStorageRecovery() {
		if (storageRecoveryDialog != null) return;
		storageRecoveryDialog = new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.steam_health_storage)
			.setMessage(R.string.steam_health_storage_detail)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(R.string.steam_health_open_account, (dialog, which) -> {
				if (accountTab.isChecked()) showTab(TAB_ACCOUNT);
				else accountTab.setChecked(true);
			})
			.setOnDismissListener(dialog -> storageRecoveryDialog = null)
			.show();
	}

	private void confirmLogout() {
		boolean resetStorage = displayedAccount != null && displayedAccount.storageUnavailable;
		new MaterialAlertDialogBuilder(this)
			.setTitle(resetStorage ? R.string.steam_storage_reset_confirm_title : R.string.steam_logout_confirm_title)
			.setMessage(resetStorage ? R.string.steam_storage_reset_confirm_message : R.string.steam_logout_confirm_message)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(android.R.string.ok, (dialog, which) -> {
				if (busy || steamAuthActive) return;
				try {
					SteamAuthStore.clear(this);
				} catch (SteamAuthStore.StorageException error) {
					showMessage(getString(R.string.steam_signin_storage_failure));
					return;
				}
				requestedDownload = null;
				authPanel.clear();
				steamAuthActive = false;
				updateAuthActionButtons();
				refreshStatus();
				showMessage(getString(resetStorage ? R.string.steam_storage_reset_done : R.string.steam_logged_out));
			})
			.show();
	}

	private void showCloudModeBottomSheet() {
		try {
			List<String> values = Arrays.asList(
				SteamSettings.CLOUD_MODE_OFF,
				SteamSettings.CLOUD_MODE_MANUAL,
				SteamSettings.CLOUD_MODE_PULL_ON_LAUNCH,
				SteamSettings.CLOUD_MODE_FULL_AUTO
			);
			List<String> labels = Arrays.asList(
				getString(R.string.steam_cloud_mode_off),
				getString(R.string.steam_cloud_mode_manual),
				getString(R.string.steam_cloud_mode_pull_on_launch),
				getString(R.string.steam_cloud_mode_full_auto)
			);
			List<String> descriptions = Arrays.asList(
				getString(R.string.steam_cloud_mode_off_desc),
				getString(R.string.steam_cloud_mode_manual_desc),
				getString(R.string.steam_cloud_mode_pull_on_launch_desc),
				getString(R.string.steam_cloud_mode_full_auto_desc)
			);
			int[] icons = {
				R.drawable.ic_close_24,
				R.drawable.ic_touch_app_24,
				R.drawable.ic_download_24,
				R.drawable.ic_cloud_sync_24
			};
			String current = SteamSettings.getCloudMode(this);
			BottomSheetDialog dialog = new BottomSheetDialog(this);
			LinearLayout sheetRoot = ExtraSettingsUi.vertical(this);
			int pad = ExtraSettingsUi.dp(this, 20);
			sheetRoot.setPadding(pad, ExtraSettingsUi.dp(this, 12), pad, ExtraSettingsUi.dp(this, 28));

			sheetRoot.addView(ExtraSettingsUi.sectionTitle(this, R.string.steam_cloud_mode_title));

			for (int i = 0; i < values.size(); i++) {
				final int index = i;
				boolean selected = values.get(i).equals(current);
				MaterialCardView option = ExtraSettingsUi.clickableCard(this);
				option.setStrokeWidth(ExtraSettingsUi.dp(this, selected ? 2.5f : 2f));
				option.setStrokeColor(selected ? ExtraSettingsUi.COLOR_PRIMARY : Color.rgb(90, 98, 112));
				option.setCardBackgroundColor(selected ? Color.rgb(30, 50, 39) : Color.rgb(24, 28, 36));
				LinearLayout optionContent = ExtraSettingsUi.cardContent(this, option);
				LinearLayout row = ExtraSettingsUi.horizontal(this);
				row.setGravity(Gravity.CENTER_VERTICAL);
				int iconBg = selected ? ExtraSettingsUi.COLOR_PRIMARY_CONTAINER : ExtraSettingsUi.COLOR_SECONDARY_CONTAINER;
				int iconTint = selected ? ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER : ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT;
				row.addView(ExtraSettingsUi.iconCircle(this, icons[i], iconBg, iconTint));
				LinearLayout texts = ExtraSettingsUi.vertical(this);
				LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
				textParams.setMarginStart(ExtraSettingsUi.dp(this, 12));
				row.addView(texts, textParams);
				TextView label = ExtraSettingsUi.sectionTitle(this, labels.get(i));
				label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
				texts.addView(label);
				TextView desc = ExtraSettingsUi.caption(this, descriptions.get(i));
				LinearLayout.LayoutParams descParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
				descParams.topMargin = ExtraSettingsUi.dp(this, 4);
				texts.addView(desc, descParams);
				optionContent.addView(row);
				option.setOnClickListener(v -> {
					SteamSettings.setCloudMode(this, values.get(index));
					refreshStatusOnly();
					dialog.dismiss();
				});
				LinearLayout.LayoutParams optionParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
				optionParams.topMargin = ExtraSettingsUi.dp(this, 10);
				sheetRoot.addView(option, optionParams);
			}

			ScrollableBottomSheet.setContent(dialog, sheetRoot);
			dialog.setOnShowListener(shown -> {
				if (dialog.getWindow() != null) {
					dialog.getWindow().setDimAmount(0.48f);
				}
			});
			dialog.show();
		} catch (RuntimeException error) {
			android.util.Log.e("Sts2Re", "showCloudModeBottomSheet failed", error);
			// Fallback if BottomSheet cannot show: simple list dialog keeps mode selectable.
			List<String> labels = Arrays.asList(
				getString(R.string.steam_cloud_mode_off),
				getString(R.string.steam_cloud_mode_manual),
				getString(R.string.steam_cloud_mode_pull_on_launch),
				getString(R.string.steam_cloud_mode_full_auto)
			);
			List<String> values = Arrays.asList(
				SteamSettings.CLOUD_MODE_OFF,
				SteamSettings.CLOUD_MODE_MANUAL,
				SteamSettings.CLOUD_MODE_PULL_ON_LAUNCH,
				SteamSettings.CLOUD_MODE_FULL_AUTO
			);
			int selected = Math.max(0, values.indexOf(SteamSettings.getCloudMode(this)));
			new MaterialAlertDialogBuilder(this)
				.setTitle(R.string.steam_cloud_mode_title)
				.setSingleChoiceItems(labels.toArray(new String[0]), selected, (d, which) -> {
					SteamSettings.setCloudMode(this, values.get(which));
					refreshStatusOnly();
					d.dismiss();
				})
				.setNegativeButton(android.R.string.cancel, null)
				.show();
		}
	}

	private void restoreAuthService() {
		SteamAuthForegroundService.resumePending(this);
		bindSteamAuthService();
		showMessage(getString(R.string.steam_status_auth_resuming));
	}

	private MaterialButton qrButton() {
		MaterialButton button = ExtraSettingsUi.outlineButton(this, R.string.steam_signin_qr, R.drawable.ic_steam_24);
		button.setSingleLine(false);
		button.setOnClickListener(v -> {
			if (loginDialog != null) loginDialog.dismiss();
			startSteamAuthentication(null, null, true);
		});
		return button;
	}

	private void showLoginDialog() {
		if (busy || loginDialog != null) return;
		SteamAuthTransactionHandle pending = SteamAuthStore.readPendingAuthTransaction(this);
		if (pending != null && !pending.isExpired()) {
			restoreAuthService();
			return;
		}
		if (steamAuthActive) return;
		SteamAuthStore.AuthSnapshot snapshot = SteamAuthStore.readSnapshot(this);
		if (snapshot.storageUnavailable) {
			showStorageRecovery();
			return;
		}
		LinearLayout content = ExtraSettingsUi.vertical(this);
		TextInputLayout usernameLayout = downloadInput(R.string.steam_username_hint);
		TextInputEditText username = (TextInputEditText) usernameLayout.getEditText();
		username.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
		username.setImeOptions(EditorInfo.IME_ACTION_NEXT);
		username.setSaveEnabled(false);
		usernameLayout.setHelperText(getString(R.string.steam_signin_account_hint));
		content.addView(usernameLayout);
		TextInputLayout passwordLayout = downloadInput(R.string.steam_password_hint);
		TextInputEditText password = (TextInputEditText) passwordLayout.getEditText();
		password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
		password.setSaveEnabled(false);
		password.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
		passwordLayout.setEndIconMode(TextInputLayout.END_ICON_PASSWORD_TOGGLE);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			username.setAutofillHints(View.AUTOFILL_HINT_USERNAME);
			password.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
		}
		ExtraSettingsUi.addSmallSpacing(content, passwordLayout);
		ExtraSettingsUi.addSmallSpacing(content, qrButton());
		if (!TextUtils.isEmpty(snapshot.accountName)) {
			username.setText(snapshot.accountName);
			username.setSelection(snapshot.accountName.length());
		}
		AlertDialog dialog = ExtraSettingsUi.scrollableDialog(this, getString(R.string.steam_login_message), content)
			.setTitle(R.string.steam_login)
			.setNegativeButton(android.R.string.cancel, (ignored, which) -> requestedDownload = null)
			.setPositiveButton(R.string.steam_login, null)
			.create();
		loginDialog = dialog;
		dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
		dialog.setOnDismissListener(ignored -> {
			password.setText("");
			if (loginDialog == dialog) loginDialog = null;
		});
		dialog.setOnCancelListener(ignored -> requestedDownload = null);
		dialog.setOnShowListener(shown -> {
			View confirm = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
			password.setOnEditorActionListener((v, action, event) -> action == EditorInfo.IME_ACTION_DONE && confirm.performClick());
			confirm.setOnClickListener(v -> {
				String user = inputText(username);
				boolean missingPassword = TextUtils.isEmpty(password.getText());
				usernameLayout.setError(user.isEmpty() ? getString(R.string.steam_signin_enter_account) : null);
				passwordLayout.setError(missingPassword ? getString(R.string.steam_signin_enter_password) : null);
				if (user.isEmpty() || missingPassword) {
					(user.isEmpty() ? username : password).requestFocus();
					return;
				}
				String pass = password.getText().toString();
				password.setText("");
				dialog.dismiss();
				startSteamAuthentication(user, pass, false);
			});
		});
		dialog.show();
	}

	private void startSteamAuthentication(String username, String password, boolean qr) {
		if (busy || steamAuthActive) return;
		pendingAuthUsername = username;
		pendingAuthPassword = password;
		pendingQr = qr;
		steamAuthActive = true;
		getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
		updateAuthActionButtons();
		scroll.scrollTo(0, 0);
		try {
			SteamAuthForegroundService.prepare(this);
			bindSteamAuthService();
			consumePendingAuthCredentials();
			requestSteamAuthNotificationPermissionIfNeeded();
		} catch (IllegalStateException | SecurityException error) {
			authStartFailed();
		}
	}

	private void authStartFailed() {
		pendingAuthUsername = null;
		pendingAuthPassword = null;
		pendingQr = false;
		steamAuthActive = false;
		getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
		updateAuthActionButtons();
		showMessage(getString(R.string.steam_signin_failed));
	}

	private void bindSteamAuthService() {
		if (steamAuthServiceBound) return;
		Intent intent = new Intent(this, SteamAuthForegroundService.class);
		steamAuthServiceBound = bindService(intent, steamAuthConnection, Context.BIND_AUTO_CREATE);
		if (!steamAuthServiceBound && (pendingAuthPassword != null || pendingQr)) authStartFailed();
	}

	private void consumePendingAuthCredentials() {
		if (steamAuthBinder == null) return;
		if (pendingQr) {
			pendingQr = false;
			steamAuthBinder.beginQr();
		} else if (pendingAuthUsername != null && pendingAuthPassword != null) {
			String username = pendingAuthUsername;
			String password = pendingAuthPassword;
			pendingAuthUsername = null;
			pendingAuthPassword = null;
			steamAuthBinder.begin(username, password);
		}
	}

	private void requestSteamAuthNotificationPermissionIfNeeded() {
		if (
			Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
			ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
		) {
			ActivityCompat.requestPermissions(
				this,
				new String[] {Manifest.permission.POST_NOTIFICATIONS},
				REQUEST_POST_NOTIFICATIONS
			);
		}
	}

	private void renderSteamAuthSnapshot(SteamAuthForegroundService.Snapshot snapshot) {
		if (!steamAuthServiceBound || isFinishing() || isDestroyed()) return;
		if (steamAuthBinder == null || steamAuthBinder.getSnapshot() != snapshot) return;
		boolean wasActive = steamAuthActive;
		steamAuthActive = snapshot.isActive();
		if (steamAuthActive && !wasActive) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
		if (authPanel != null) {
			boolean wasHidden = authPanel.getView().getVisibility() != View.VISIBLE;
			authPanel.render(snapshot);
			if (wasHidden && authPanel.getView().getVisibility() == View.VISIBLE) scroll.scrollTo(0, 0);
		}
		if (!steamAuthActive) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
		if (wasActive != steamAuthActive) updateAuthActionButtons();
		if (steamAuthActive) return;
		if (snapshot.getStage() == SteamAuthForegroundService.Stage.IDLE) {
			if (wasActive) refreshStatusOnly();
			return;
		}
		if (lastHandledAuthTerminalBinder == steamAuthBinder && lastHandledAuthTerminalRevision == snapshot.getRevision()) return;
		lastHandledAuthTerminalBinder = steamAuthBinder;
		lastHandledAuthTerminalRevision = snapshot.getRevision();
		if (snapshot.getStage() == SteamAuthForegroundService.Stage.CANCELLED) requestedDownload = null;
		refreshStatusOnly();
		if (scroll != null) scroll.scrollTo(0, 0);
		if (authPanel == null || authPanel.getView().getVisibility() != View.VISIBLE) showMessage(snapshot.getMessage());
	}

	private void copyLoginDiagnostics() {
		String report = steamAuthBinder == null ? "" : steamAuthBinder.diagnostics();
		if (report.isEmpty()) {
			showMessage(getString(R.string.steam_signin_no_report));
			return;
		}
		getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Steam", report));
		showMessage(getString(R.string.steam_signin_report_copied));
	}

	private void cancelSteamAuthentication() {
		if (steamAuthBinder != null) steamAuthBinder.cancel();
		else SteamAuthForegroundService.cancelPending(this);
	}

	private void openSteamMobileApp() {
		Intent launch = getPackageManager().getLaunchIntentForPackage(STEAM_ANDROID_PACKAGE);
		if (launch != null) {
			try {
				startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
				return;
			} catch (ActivityNotFoundException | SecurityException ignored) {
				// Keep the waiting card and any alternate Guard methods accessible.
			}
		}
		showMessage(getString(R.string.steam_auth_open_steam_unavailable));
	}

	private void updateAuthActionButtons() {
		boolean enabled = !steamAuthActive && !busy;
		if (loginButton != null) {
			boolean writable = displayedAccount != null && !displayedAccount.storageUnavailable;
			loginButton.setEnabled(enabled && writable);
			qrLoginButton.setEnabled(enabled && writable);
			verifyLoginButton.setEnabled(enabled && displayedAccount != null && displayedAccount.canVerify());
			logoutButton.setEnabled(enabled);
			headerLogout.setEnabled(enabled);
			continueDownload.setEnabled(enabled);
			profileBadgeView.setText(steamAuthActive ? getString(R.string.steam_auth_notification_title) : displayedAccount.statusLabel(this));
			styleBadge(profileBadgeView, !steamAuthActive && displayedAccount.isVerified());
		}
		updateDownloadUiVisibility();
	}

	private void recordPayloadImportResult() {
		payloadImported = true;
		setResult(RESULT_OK, new Intent());
	}

	private String downloadLabel(Sts2SteamPayloadDownloader.Selection selection) {
		String snapshot = selection.getSnapshotId();
		String label = snapshot.isEmpty() ? selection.getRequestBranch() : selection.getRequestBranch() + " · Manifest " + snapshot;
		Sts2SteamPayloadDownloader.Resume resume = selection.getResume();
		if (resume == null) return label;
		return label + "\n" + getString(R.string.steam_payload_saved, Formatter.formatShortFileSize(this, resume.getWrittenBytes()),
			Formatter.formatShortFileSize(this, resume.getTotalBytes()));
	}

	private void refreshResumeDownloads() {
		resumeDownloads.removeAllViews();
		for (Sts2SteamPayloadDownloader.Selection selection : new Sts2SteamPayloadDownloader(this).pendingDownloads()) {
			MaterialCardView card = ExtraSettingsUi.card(this);
			LinearLayout content = ExtraSettingsUi.cardContent(this, card);
			content.addView(ExtraSettingsUi.caption(this, downloadLabel(selection)));
			MaterialButton resume = ExtraSettingsUi.filledButton(this, R.string.steam_payload_resume, R.drawable.ic_download_24);
			resume.setOnClickListener(v -> startPayloadDownload(selection));
			ExtraSettingsUi.addSmallSpacing(content, resume);
			ExtraSettingsUi.addCardSpacing(resumeDownloads, card);
		}
	}

	private void startPayloadDownload(Sts2SteamPayloadDownloader.Selection selection) {
		if (selection == null || busy || steamAuthActive) return;
		SteamAuthStore.AuthSnapshot account = SteamAuthStore.readSnapshot(this);
		if (account.storageUnavailable) {
			showStorageRecovery();
			return;
		}
		if (account.needsLogin()) {
			requestedDownload = selection;
			showLoginDialog();
			return;
		}
		requestedDownload = null;
		continueDownload.setVisibility(View.GONE);
		if (PayloadDownload.running == null) {
			PayloadDownload.running = new PayloadDownload(selection);
			PayloadDownload.running.start(getApplicationContext());
		}
		observePayloadDownload(PayloadDownload.running);
	}

	// Keep an in-flight transfer independent of the Activity. Reopening the page observes the
	// writer that already owns the lock rather than starting a competing download.
	private static final class PayloadDownload {
		private static PayloadDownload running; // Main thread only.
		private final Sts2SteamPayloadDownloader.Selection selection;
		private final PayloadManager.ImportControl control = new PayloadManager.ImportControl();
		private final MutableLiveData<Sts2SteamPayloadDownloader.Progress> progress = new MutableLiveData<>();
		private final MutableLiveData<Result> result = new MutableLiveData<>();
		private record Result(PayloadManager.Status status, Exception error) {}

		PayloadDownload(Sts2SteamPayloadDownloader.Selection selection) {
			this.selection = selection;
		}

		void start(Context app) {
			Handler main = new Handler(Looper.getMainLooper());
			new Thread(() -> {
				try {
					PayloadManager.Status status = new Sts2SteamPayloadDownloader(app).downloadAndInstall(selection, update -> {
						progress.postValue(update);
						return kotlin.Unit.INSTANCE;
					}, control);
					main.post(() -> finish(new Result(status, null)));
				} catch (Exception error) {
					main.post(() -> finish(new Result(null, error)));
				}
			}, "sts2-steam-payload-download").start();
		}

		private void finish(Result outcome) {
			running = null;
			result.setValue(outcome);
		}
	}

	private void observePayloadDownload(PayloadDownload download) {
		cancelManifestListRequest();
		busy = true;
		activeDownload = download;
		downloadProgressPanel.reset(downloadLabel(download.selection));
		downloadProgressPanel.setCancelEnabled(!download.control.isCancelled());
		updateAuthActionButtons();
		download.progress.observe(this, progress -> {
			if (activeDownload != download) return;
			downloadProgressPanel.update(progress.getPhase(), progress.getPercent(), progress.getMessage(),
				progress.getDownloadedBytes(), progress.getTotalBytes());
		});
		download.result.observe(this, result -> {
			download.progress.removeObservers(this);
			download.result.removeObservers(this);
			if (activeDownload != download) return;
			busy = false;
			activeDownload = null;
			downloadProgressPanel.stopAnimations();
			refreshResumeDownloads();
			refreshStatusOnly();
			if (result.status() != null) {
				if (result.status().ready) recordPayloadImportResult();
				showMessage(getString(R.string.status_import_game_payload_done, result.status().shortVersionLabel()));
			} else if (download.control.isCancelled()) {
				showMessage(getString(R.string.steam_download_cancelled));
			} else {
				showMessage(getString(R.string.error_operation_failed) + ": " + formatOperationError(result.error()));
			}
		});
	}

	private String resolveSelectedBranch() {
		if (selectedBranch == BRANCH_BETA) {
			return "public-beta";
		}
		if (selectedBranch == BRANCH_CUSTOM) {
			CharSequence value = customBranchInput == null ? null : customBranchInput.getText();
			return value == null ? "" : value.toString().trim();
		}
		return Sts2SteamPayloadDownloader.DEFAULT_BRANCH;
	}

	private void updateDownloadUiVisibility() {
		if (resumeDownloads != null) {
			setDownloadInputsEnabled(resumeDownloads, !busy && !steamAuthActive);
		}
		if (downloadSetupBlock != null) {
			downloadSetupBlock.setVisibility(activeDownload != null ? View.GONE : View.VISIBLE);
		}
		if (downloadProgressPanel != null) {
			downloadProgressPanel.getView().setVisibility(activeDownload != null ? View.VISIBLE : View.GONE);
		}
		if (downloadButton != null) {
			downloadButton.setEnabled(!busy && !steamAuthActive);
		}
		if (branchPublicCard != null) {
			branchPublicCard.setEnabled(!busy);
			branchBetaCard.setEnabled(!busy);
			branchCustomCard.setEnabled(!busy);
		}
		if (payloadConcurrentChunksCard != null) {
			// Keep the card clickable while busy so the user receives an explanation.
			payloadConcurrentChunksCard.setAlpha(busy ? 0.72f : 1f);
		}
        if (branchCustomDetails != null) {
            setDownloadInputsEnabled(branchCustomDetails, !busy && !steamAuthActive);
            manifestRefreshButton.setEnabled(!busy && !steamAuthActive && !manifestListLoading);
        }
	}

    private void setDownloadInputsEnabled(View view, boolean enabled) {
        view.setEnabled(enabled);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                setDownloadInputsEnabled(group.getChildAt(i), enabled);
            }
        }
    }

	private void confirmCloudOverwrite() {
		new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.steam_cloud_pull_confirm_title)
			.setMessage(R.string.steam_cloud_pull_confirm_message)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(android.R.string.ok, (dialog, which) -> sync(CloudSyncQueue.Action.PULL, false))
			.show();
	}

	private void confirmForcePush() {
		new MaterialAlertDialogBuilder(this)
			.setTitle(R.string.steam_cloud_force_push_confirm_title)
			.setMessage(R.string.steam_cloud_force_push_confirm_message)
			.setNegativeButton(android.R.string.cancel, null)
			.setPositiveButton(android.R.string.ok, (dialog, which) -> sync(CloudSyncQueue.Action.PUSH, true))
			.show();
	}

	private void sync(CloudSyncQueue.Action action, boolean force) {
		if (busy || steamAuthActive) return;
		if (displayedAccount.storageUnavailable) {
			showStorageRecovery();
			return;
		}
		if (displayedAccount.needsLogin()) {
			showLoginDialog();
			return;
		}
		new CloudSaveDialog.Operation(this, CloudSaveSession.Provider.STEAM, value -> {
			busy = value;
			updateAuthActionButtons();
		}, result -> {
			refreshStatus();
			if (result.session.steam.storageUnavailable) showStorageRecovery();
			else showMessage(result.message);
		}).run(action, force);
	}

	private void verifyLogin() {
		if (busy || steamAuthActive || !displayedAccount.canVerify()) return;
		SteamAuthStore.AuthSnapshot expected = displayedAccount;
		busy = true;
		updateAuthActionButtons();
		String message = getString(R.string.steam_status_verifying);
		showOperationDialog(message);
		operationDialog.setProgress(0, message);
		new Thread(() -> {
			String result;
			try {
				String id = SteamLoginCoordinator.verifyRefreshToken(getApplicationContext(), expected);
				result = getString(R.string.steam_status_verified, id);
			} catch (Exception error) {
				result = null;
			}
			String confirmed = result;
			runOnUiThread(() -> {
				if (isFinishing() || isDestroyed()) return;
				busy = false;
				dismissOperationDialog();
				refreshStatusOnly();
				if (displayedAccount.sameLogin(expected)) {
					showMessage(confirmed != null ? confirmed : displayedAccount.statusDetail(this));
				}
			});
		}, "sts2-steam-verify").start();
	}

	private String formatOperationError(Throwable error) {
		if (findCause(error, top.apricityx.workshop.steam.protocol.SteamAuthenticationException.class) != null) {
			return SteamAuthStore.readSnapshot(this).statusDetail(this);
		}
		String raw = rawErrorMessage(error);
		String readable = formatRawOperationError(raw);
		if (!readable.equals(raw)) {
			return readable;
		}
		if (containsCause(error, CancellationException.class) || raw.contains("CancellationException")) {
			return getString(R.string.steam_error_login_cancelled_or_interrupted);
		}
		if (containsCause(error, TimeoutException.class) || containsAny(raw, "timed out", "timeout")) {
			return getString(R.string.steam_error_timeout);
		}
		if (containsAny(raw, "websocket transport has a watchdog", "watchdog", "steam disconnected", "client or session is no longer active", "NoConnection", "ConnectFailed", "RemoteDisconnect")) {
			return getString(R.string.steam_error_connection_lost);
		}
		if (containsAny(raw, "Failed to resolve Steam websocket CM hostname", "no usable address", "no websocket CM candidate")) {
			return getString(R.string.steam_error_cm_unreachable);
		}
		AuthenticationException authError = findCause(error, AuthenticationException.class);
		if (authError != null && authError.getResult() != null) {
			String message = describeSteamAuthResult(authError.getResult());
			if (!TextUtils.isEmpty(message)) {
				return message;
			}
		}
		return raw.isEmpty() ? getString(R.string.steam_error_unknown) : raw;
	}

	private String formatRawOperationError(String raw) {
		if (containsAny(raw, "InvalidPassword", "账号名或密码错误", "account name or password")) {
			return getString(R.string.steam_error_invalid_password);
		}
		if (containsAny(raw, "InvalidLoginAuthCode", "TwoFactorCodeMismatch", "ExpiredLoginAuthCode", "Steam Guard")) {
			return getString(R.string.steam_error_guard_code);
		}
		if (containsAny(raw, "RateLimitExceeded", "AccountLoginDeniedThrottle", "too many", "请求过于频繁")) {
			return getString(R.string.steam_error_rate_limited);
		}
		if (containsAny(raw, "ServiceUnavailable", "Busy", "TryAnotherCM", "RemoteCallFailed")) {
			return getString(R.string.steam_error_service_busy);
		}
		if (containsAny(raw, "CancellationException")) {
			return getString(R.string.steam_error_login_cancelled_or_interrupted);
		}
		if (containsAny(raw, "timed out", "timeout")) {
			return getString(R.string.steam_error_timeout);
		}
		if (containsAny(raw, "websocket transport has a watchdog", "watchdog", "steam disconnected", "client or session is no longer active", "NoConnection", "ConnectFailed", "RemoteDisconnect")) {
			return getString(R.string.steam_error_connection_lost);
		}
		if (containsAny(raw, "Failed to resolve Steam websocket CM hostname", "no usable address", "no websocket CM candidate")) {
			return getString(R.string.steam_error_cm_unreachable);
		}
		return raw == null ? "" : raw;
	}

	private String describeSteamAuthResult(EResult result) {
		switch (result) {
			case InvalidPassword:
			case AccountNotFound:
				return getString(R.string.steam_error_invalid_password);
			case InvalidLoginAuthCode:
			case TwoFactorCodeMismatch:
			case ExpiredLoginAuthCode:
				return getString(R.string.steam_error_guard_code);
			case AccountLogonDenied:
			case AccountLoginDeniedNeedTwoFactor:
				return getString(R.string.steam_error_guard_required);
			case AccountLoginDeniedThrottle:
			case RateLimitExceeded:
				return getString(R.string.steam_error_rate_limited);
			case Timeout:
				return getString(R.string.steam_error_timeout);
			case NoConnection:
			case ConnectFailed:
			case RemoteDisconnect:
				return getString(R.string.steam_error_connection_lost);
			case ServiceUnavailable:
			case Busy:
			case TryAnotherCM:
			case RemoteCallFailed:
				return getString(R.string.steam_error_service_busy);
			case Expired:
				return getString(R.string.steam_error_session_expired);
			default:
				return "";
		}
	}

	private static String rawErrorMessage(Throwable error) {
		if (error == null) {
			return "";
		}
		StringBuilder builder = new StringBuilder();
		Throwable current = error;
		int depth = 0;
		while (current != null && depth < 8) {
			if (builder.length() > 0) {
				builder.append(" | ");
			}
			builder.append(current.getClass().getSimpleName());
			String message = current.getMessage();
			if (!TextUtils.isEmpty(message)) {
				builder.append(": ").append(message.replace('\r', ' ').replace('\n', ' ').trim());
			}
			Throwable next = current.getCause();
			if (next == current) {
				break;
			}
			current = next;
			depth++;
		}
		return builder.toString().trim();
	}

	private static boolean containsAny(String value, String... needles) {
		String lower = value == null ? "" : value.toLowerCase(Locale.ROOT);
		for (String needle : needles) {
			if (needle != null && lower.contains(needle.toLowerCase(Locale.ROOT))) {
				return true;
			}
		}
		return false;
	}

	private static <T extends Throwable> boolean containsCause(Throwable error, Class<T> type) {
		return findCause(error, type) != null;
	}

	private static <T extends Throwable> T findCause(Throwable error, Class<T> type) {
		Throwable current = error;
		int depth = 0;
		while (current != null && depth < 16) {
			if (type.isInstance(current)) {
				return type.cast(current);
			}
			Throwable next = current.getCause();
			if (next == current) {
				break;
			}
			current = next;
			depth++;
		}
		return null;
	}

	private void showOperationDialog(String message) {
		if (activeDownload != null) {
			return;
		}
		dismissOperationDialog();
		operationDialog = new SteamOperationProgressDialog(this, getString(R.string.steam_operation_progress_title), message);
		operationDialog.show();
	}

	private void dismissOperationDialog() {
		if (operationDialog != null) {
			operationDialog.dismiss();
			operationDialog = null;
		}
	}

	private void refreshStatus() {
		refreshStatusOnly();
	}

	private void refreshStatusOnly() {
		SteamAuthStore.AuthSnapshot snapshot = SteamAuthStore.readSnapshot(this);
		displayedAccount = snapshot;
		boolean loggedIn = snapshot.refreshTokenConfigured;
        // An unreadable store and a freshly reset (signed-out) store need different list states.
        String accountKey = snapshot.storageUnavailable ? null : loggedIn ? snapshot.accountName + ":" + snapshot.steamId64 + ":" + snapshot.lastAuthAtMs : "";
        if (!TextUtils.equals(manifestAccountKey, accountKey)) {
            cancelManifestListRequest();
            manifestAccountKey = accountKey;
            manifestListAttempted = false;
            selectedManifest = null;
            if (manifestChoices != null) manifestChoices.removeAllViews();
        }
        applyCustomDownloadMode();
		String account = loggedIn
			? (TextUtils.isEmpty(snapshot.accountName) ? getString(R.string.steam_account_title) : snapshot.accountName)
			: getString(R.string.steam_not_logged_in);
		String steamId = TextUtils.isEmpty(snapshot.steamId64) ? getString(R.string.unknown) : snapshot.steamId64;
		if (profileNameView != null) {
			profileNameView.setText(loggedIn ? account : getString(R.string.steam_account_title));
		}
		if (profileIdView != null) {
			profileIdView.setText(getString(R.string.steam_center_steamid_format, steamId));
		}
		if (headerLogout != null) {
			int visible = loggedIn ? View.VISIBLE : View.GONE;
			headerLogout.setVisibility(visible);
			profileIdView.setVisibility(visible);
			accountIdentity.setVisibility(visible);
			accountFields.setVisibility(visible);
			accountProfileIdView.setVisibility(visible);
			// After a reinstall plus backup restore the old encrypted prefs can stay unreadable forever.
			// Keep the explicit reset path reachable so a fresh login can be stored again.
			logoutButton.setVisibility(loggedIn || snapshot.storageUnavailable ? View.VISIBLE : View.GONE);
			logoutButton.setText(snapshot.storageUnavailable ? R.string.steam_storage_reset_button : R.string.steam_logout);
			verifyLoginButton.setVisibility(snapshot.canVerify() ? View.VISIBLE : View.GONE);
			boolean offer = requestedDownload != null && loggedIn && !snapshot.needsLogin();
			continueDownload.setVisibility(offer ? View.VISIBLE : View.GONE);
			if (offer) continueDownload.setText(getString(R.string.steam_signin_continue, downloadLabel(requestedDownload)));
		}
		if (accountProfileNameView != null) {
			accountProfileNameView.setText(account);
		}
		if (accountProfileIdView != null) {
			accountProfileIdView.setText(getString(R.string.steam_center_steamid_format, steamId));
		}
		if (accountProfileBadgeView != null) {
			accountProfileBadgeView.setText(snapshot.statusLabel(this));
			styleBadge(accountProfileBadgeView, snapshot.isVerified());
		}
		if (accountUsernameValueView != null) {
			accountUsernameValueView.setText(account);
		}
		if (accountSteamIdValueView != null) {
			accountSteamIdValueView.setText(steamId);
		}
		if (tokenStatusView != null) {
			tokenStatusView.setText(snapshot.statusDetail(this));
		}
		updatePayloadConcurrentChunksValue();
		if (accountLastErrorView != null && accountLastErrorRow != null) {
			String error = snapshot.lastError;
			if (TextUtils.isEmpty(error)) {
				accountLastErrorRow.setVisibility(View.GONE);
				accountLastErrorView.setText("");
			} else {
				accountLastErrorRow.setVisibility(View.VISIBLE);
				accountLastErrorView.setText(error);
			}
		}
		updateAuthActionButtons();
		if (cloudStatusBodyView != null || cloudPathView != null || cloudModeValueView != null) {
			Sts2SteamCloudSyncManager.Status status = new Sts2SteamCloudSyncManager(this).getStatus();
			if (cloudStatusBodyView != null) {
				cloudStatusBodyView.setText(getString(
					R.string.steam_cloud_profile_status,
					status.profileId,
					status.remoteFileCount,
					status.hasBaseline ? getString(R.string.yes) : getString(R.string.no)
				));
			}
			if (cloudPathView != null) {
				cloudPathView.setText(status.accountRoot.getAbsolutePath());
			}
			if (cloudModeValueView != null) {
				cloudModeValueView.setText(cloudModeLabel(SteamSettings.getCloudMode(this)));
			}
			if (settingsSaveSwitch != null && settingsSaveSwitch.isChecked() != SteamSettings.shouldSyncSettingsSave(this)) {
				settingsSaveSwitch.setChecked(SteamSettings.shouldSyncSettingsSave(this));
			}
		}
	}

	private String cloudModeLabel(String mode) {
		if (SteamSettings.CLOUD_MODE_MANUAL.equals(mode)) {
			return getString(R.string.steam_cloud_mode_manual);
		}
		if (SteamSettings.CLOUD_MODE_PULL_ON_LAUNCH.equals(mode)) {
			return getString(R.string.steam_cloud_mode_pull_on_launch);
		}
		if (SteamSettings.CLOUD_MODE_FULL_AUTO.equals(mode)) {
			return getString(R.string.steam_cloud_mode_full_auto);
		}
		return getString(R.string.steam_cloud_mode_off);
	}

	private TextView createBadge(String text, boolean success) {
		TextView view = ExtraSettingsUi.caption(this, text);
		view.setTypeface(Typeface.DEFAULT_BOLD);
		view.setPadding(ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 3), ExtraSettingsUi.dp(this, 8), ExtraSettingsUi.dp(this, 3));
		styleBadge(view, success);
		return view;
	}

	private void styleBadge(TextView view, boolean success) {
		view.setTextColor(success ? ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER : ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT);
		GradientDrawable bg = new GradientDrawable();
		bg.setCornerRadius(ExtraSettingsUi.dp(this, 8));
		if (success) {
			bg.setColor(Color.argb(180, 31, 79, 49));
			bg.setStroke(ExtraSettingsUi.dp(this, 1), Color.argb(120, 166, 211, 183));
		} else {
			bg.setColor(ExtraSettingsUi.COLOR_SECONDARY_CONTAINER);
			bg.setStroke(ExtraSettingsUi.dp(this, 1), ExtraSettingsUi.COLOR_OUTLINE);
		}
		view.setBackground(bg);
	}

	private void showMessage(String message) {
		View content = findViewById(android.R.id.content);
		if (content != null) {
			Snackbar.make(content, message, Snackbar.LENGTH_LONG).show();
		}
	}

}
