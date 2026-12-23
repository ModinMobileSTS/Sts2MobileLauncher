package com.godot.game;

import android.content.Context;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.List;

public final class AboutPage {
	private static final String AUTHOR_BILIBILI_URL = "https://space.bilibili.com/116375500";
	private static final String LAUNCHER_NEW_ISSUE_URL = ExtraSettingsUpdateChecker.REPOSITORY_URL + "/issues/new";
	private static final String GAME_DOWNLOAD_URL = ExtraSettingsUpdateChecker.GAME_DOWNLOAD_URL;
	private static final String STEAM_URL = "https://store.steampowered.com/app/2868840/Slay_the_Spire_2/";
	private static final String SLAY_AMETHYST_URL = "https://github.com/ModinMobileSTS/SlayTheAmethystModded";
	private static final String QUICK_RESTART_URL = "https://github.com/freude916/sts2-quickRestart";
	private static final String RITSU_LIB_URL = "https://github.com/BAKAOLC/STS2-RitsuLib";
	private static final String STS2_LAUNCHER_MOD_MANAGER_URL = "https://github.com/iunius612/StS2-Launcher_Mod_Manager";
	private static final String WORKSHOP_ANDROID_DOWNLOADER_URL = "https://github.com/Apricityx/WorkshopAndroidDownloader";

	private final Context context;
	private final ExtraSettingsActions actions;
	private final GitHubContributors contributors;

	public AboutPage(Context context, ExtraSettingsActions actions) {
		this(context, actions, new GitHubContributors());
	}

	AboutPage(Context context, ExtraSettingsActions actions, GitHubContributors contributors) {
		this.context = context;
		this.actions = actions;
		this.contributors = contributors;
	}

	public View build() {
		ScrollView scrollView = new ScrollView(context);
		scrollView.setFillViewport(false);
		scrollView.setBackgroundColor(ExtraSettingsUi.COLOR_BACKGROUND);
		LinearLayout root = ExtraSettingsUi.vertical(context);
		root.setPadding(0, ExtraSettingsUi.dp(context, 24), 0, ExtraSettingsUi.dp(context, 32));
		SystemBarInsetsHelper.applySystemBarPadding(root, true, false, false, false);
		ExtraSettingsUi.addResponsiveScrollContent(context, scrollView, root);

		root.addView(ExtraSettingsUi.title(context, R.string.tab_about));

		addResponsiveCards(root, authorCard(), linkCard(R.drawable.ic_desktop_windows_24, R.string.steam_link_title, R.string.steam_link_desc, STEAM_URL));
		addResponsiveCards(root, linkCard(R.drawable.ic_download_24, R.string.download_link_title, R.string.download_link_desc, GAME_DOWNLOAD_URL), linkCard(R.drawable.ic_error_outline_24, R.string.issue_feedback_title, R.string.issue_feedback_desc, LAUNCHER_NEW_ISSUE_URL));
		ExtraSettingsUi.addCardSpacing(root, updateCheckCard());
		ExtraSettingsUi.addCardSpacing(root, contributorsCard());
		ExtraSettingsUi.addCardSpacing(root, friendHeader());
		addResponsiveCards(root, linkCard(R.drawable.ic_extension_24, R.string.friend_link_amethyst_title, R.string.friend_link_amethyst_desc, SLAY_AMETHYST_URL), linkCard(R.drawable.ic_restart_alt_24, R.string.friend_link_quick_restart_title, R.string.friend_link_quick_restart_desc, QUICK_RESTART_URL));
		addResponsiveCards(root, linkCard(R.drawable.ic_code_24, R.string.friend_link_ritsu_lib_title, R.string.friend_link_ritsu_lib_desc, RITSU_LIB_URL), linkCard(R.drawable.ic_settings_24, R.string.friend_link_sts2_launcher_mod_manager_title, R.string.friend_link_sts2_launcher_mod_manager_desc, STS2_LAUNCHER_MOD_MANAGER_URL));
		ExtraSettingsUi.addCardSpacing(root, linkCard(R.drawable.ic_steam_24, R.string.friend_link_workshop_android_downloader_title, R.string.friend_link_workshop_android_downloader_desc, WORKSHOP_ANDROID_DOWNLOADER_URL));
		return scrollView;
	}

	private void addResponsiveCards(LinearLayout root, View first, View second) {
		if (ExtraSettingsUi.isWideLayout(context)) {
			ExtraSettingsUi.addResponsivePair(context, root, first, second);
		} else {
			ExtraSettingsUi.addCardSpacing(root, first);
			ExtraSettingsUi.addCardSpacing(root, second);
		}
	}

	private View authorCard() {
		MaterialCardView card = ExtraSettingsUi.card(context);
		LinearLayout content = ExtraSettingsUi.cardContent(context, card);
		LinearLayout row = ExtraSettingsUi.horizontal(context);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.addView(ExtraSettingsUi.iconCircle(context, R.drawable.ic_person_24, ExtraSettingsUi.COLOR_PRIMARY, ExtraSettingsUi.COLOR_ON_PRIMARY));
		LinearLayout texts = ExtraSettingsUi.vertical(context);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(context, 14));
		row.addView(texts, textParams);
		texts.addView(ExtraSettingsUi.sectionTitle(context, R.string.author_wsdx233_title));
		texts.addView(ExtraSettingsUi.body(context, R.string.author_wsdx233_desc));
		content.addView(row);

		LinearLayout links = ExtraSettingsUi.horizontal(context);
		MaterialButton bilibili = ExtraSettingsUi.tonalButton(context, R.string.author_link_bilibili, R.drawable.ic_open_in_new_24);
		MaterialButton github = ExtraSettingsUi.outlineButton(context, R.string.author_link_github, R.drawable.ic_code_24);
		bilibili.setOnClickListener(v -> actions.openUrl(AUTHOR_BILIBILI_URL));
		github.setOnClickListener(v -> actions.openUrl(ExtraSettingsUpdateChecker.REPOSITORY_URL));
		links.addView(bilibili, weighted(0));
		links.addView(github, weighted(10));
		ExtraSettingsUi.addSmallSpacing(content, links);
		return card;
	}

	private View updateCheckCard() {
		MaterialCardView card = ExtraSettingsUi.card(context);
		LinearLayout content = ExtraSettingsUi.cardContent(context, card);
		LinearLayout row = ExtraSettingsUi.horizontal(context);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.addView(ExtraSettingsUi.iconCircle(context, R.drawable.ic_sync_24, ExtraSettingsUi.COLOR_PRIMARY_CONTAINER, ExtraSettingsUi.COLOR_ON_PRIMARY_CONTAINER));

		LinearLayout texts = ExtraSettingsUi.vertical(context);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(context, 14));
		row.addView(texts, textParams);
		texts.addView(ExtraSettingsUi.sectionTitle(context, R.string.update_check_title));
		texts.addView(ExtraSettingsUi.body(context, R.string.update_check_desc));
		texts.addView(ExtraSettingsUi.caption(context, context.getString(R.string.update_check_current_version_format, BuildConfig.VERSION_NAME)));

		MaterialButton check = ExtraSettingsUi.iconButton(context, R.drawable.ic_sync_24);
		check.setContentDescription(context.getString(R.string.update_check_manual));
		check.setOnClickListener(v -> actions.requestManualUpdateCheck());
		row.addView(check);

		MaterialSwitch enabled = new MaterialSwitch(context);
		enabled.setContentDescription(context.getString(R.string.update_check_auto));
		enabled.setChecked(ExtraSettingsPreferences.isUpdateCheckEnabled(context));
		enabled.setOnCheckedChangeListener((buttonView, isChecked) -> ExtraSettingsPreferences.setUpdateCheckEnabled(context, isChecked));
		row.addView(enabled);
		content.addView(row);
		return card;
	}

	private View contributorsCard() {
		MaterialCardView card = ExtraSettingsUi.card(context);
		LinearLayout content = ExtraSettingsUi.cardContent(context, card);
		ImageView arrow = ExtraSettingsUi.icon(context, R.drawable.ic_expand_more_24, ExtraSettingsUi.COLOR_PRIMARY, 24);
		LinearLayout header = ExtraSettingsUi.iconTitleRow(context, R.drawable.ic_groups_24,
			R.string.contributors_title, R.string.contributors_desc, arrow);
		header.setFocusable(true);
		ExtraSettingsUi.applyRipple(header);
		content.addView(header);
		LinearLayout list = ExtraSettingsUi.vertical(context);
		list.setVisibility(View.GONE);
		list.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
		ExtraSettingsUi.addSmallSpacing(content, list);

		arrow.setContentDescription(context.getString(R.string.contributors_expand));
		header.setOnClickListener(v -> {
			boolean expand = list.getVisibility() == View.GONE;
			list.setVisibility(expand ? View.VISIBLE : View.GONE);
			arrow.setRotation(expand ? 180f : 0f);
			arrow.setContentDescription(context.getString(expand ? R.string.contributors_collapse : R.string.contributors_expand));
			if (expand) contributors.load(() -> showContributors(list));
		});
		card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
			@Override public void onViewAttachedToWindow(View view) {}
			@Override public void onViewDetachedFromWindow(View view) { contributors.cancel(); }
		});
		return card;
	}

	private void showContributors(LinearLayout list) {
		list.removeAllViews();
		list.addView(ExtraSettingsUi.divider(context));
		List<String> logins = contributors.logins();
		for (String login : logins) {
			MaterialButton link = ExtraSettingsUi.textButton(context, "@" + login, R.drawable.ic_open_in_new_24);
			link.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
			link.setMinHeight(ExtraSettingsUi.dp(context, 48));
			link.setOnClickListener(v -> actions.openUrl("https://github.com/" + Uri.encode(login)));
			list.addView(link);
		}
		if (contributors.isLoading()) {
			ExtraSettingsUi.addSmallSpacing(list, ExtraSettingsUi.body(context, R.string.contributors_loading));
		} else if (!contributors.isComplete()) {
			int message = logins.isEmpty() ? R.string.contributors_failed : R.string.contributors_partial;
			ExtraSettingsUi.addSmallSpacing(list, ExtraSettingsUi.body(context, message));
			MaterialButton retry = ExtraSettingsUi.textButton(context, context.getString(R.string.contributors_retry), R.drawable.ic_sync_24);
			retry.setOnClickListener(v -> contributors.load(() -> showContributors(list)));
			list.addView(retry);
		} else if (logins.isEmpty()) {
			ExtraSettingsUi.addSmallSpacing(list, ExtraSettingsUi.body(context, R.string.contributors_empty));
		}
	}

	private View friendHeader() {
		LinearLayout row = ExtraSettingsUi.horizontal(context);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.addView(ExtraSettingsUi.sectionTitle(context, R.string.friend_links_title));
		LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(0, ExtraSettingsUi.dp(context, 1), 1f);
		dividerParams.setMarginStart(ExtraSettingsUi.dp(context, 12));
		View divider = new View(context);
		divider.setBackgroundColor(ExtraSettingsUi.COLOR_OUTLINE);
		row.addView(divider, dividerParams);
		return row;
	}

	private View linkCard(int iconRes, int titleRes, int descRes, String url) {
		MaterialCardView card = ExtraSettingsUi.clickableCard(context);
		LinearLayout content = ExtraSettingsUi.cardContent(context, card);
		LinearLayout row = ExtraSettingsUi.horizontal(context);
		row.setGravity(Gravity.CENTER_VERTICAL);
		row.addView(ExtraSettingsUi.iconCircle(context, iconRes, ExtraSettingsUi.COLOR_SECONDARY_CONTAINER, ExtraSettingsUi.COLOR_ON_SURFACE_VARIANT));
		LinearLayout texts = ExtraSettingsUi.vertical(context);
		LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		textParams.setMarginStart(ExtraSettingsUi.dp(context, 14));
		row.addView(texts, textParams);
		texts.addView(ExtraSettingsUi.sectionTitle(context, titleRes));
		texts.addView(ExtraSettingsUi.body(context, descRes));
		row.addView(ExtraSettingsUi.icon(context, R.drawable.ic_open_in_new_24, ExtraSettingsUi.COLOR_PRIMARY, 22));
		content.addView(row);
		card.setOnClickListener(v -> actions.openUrl(url));
		return card;
	}

	private LinearLayout.LayoutParams weighted(int marginStartDp) {
		LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
		params.setMarginStart(ExtraSettingsUi.dp(context, marginStartDp));
		return params;
	}
}
