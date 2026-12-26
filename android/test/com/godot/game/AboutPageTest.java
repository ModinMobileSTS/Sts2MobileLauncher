package com.godot.game;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Dispatcher;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, application = Application.class, sdk = 35, qualifiers = "zh-rCN-w360dp-h640dp-mdpi", shadows = AndroidLinuxTestShadow.class)
@LooperMode(LooperMode.Mode.PAUSED)
public class AboutPageTest {
	private static final String LAUNCHER = "/repos/ModinMobileSTS/Sts2MobileLauncher/contributors";
	private static final String COMPAT = "/repos/ModinMobileSTS/sts2-android-compat/contributors";
	private final ExecutorService network = Executors.newSingleThreadExecutor();
	private final List<String> requests = new ArrayList<>();
	private final List<String> opened = new ArrayList<>();
	private ActivityController<AppCompatActivity> host;
	private View root;

	@After public void close() {
		host.close();
		network.shutdownNow();
	}

	@Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
	public void manualUpdateGlyphIsCenteredInTheTouchFeedbackArea() throws Exception {
		show(chain -> { throw new AssertionError("Unexpected HTTP request"); });
		finishPage();
		ArrayList<View> matches = new ArrayList<>();
		root.findViewsWithText(matches, root.getResources().getString(R.string.update_check_manual),
			View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
		View check = matches.get(0);
		for (int direction : new int[]{View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL}) {
			check.setLayoutDirection(direction);
			finishPage();
			Bitmap image = Bitmap.createBitmap(check.getWidth(), check.getHeight(), Bitmap.Config.ARGB_8888);
			check.draw(new Canvas(image));
			Rect glyph = new Rect();
			for (int y = 0; y < image.getHeight(); y++) {
				for (int x = 0; x < image.getWidth(); x++) {
					if (Color.alpha(image.getPixel(x, y)) >= 128) glyph.union(x, y, x + 1, y + 1);
				}
			}
			assertFalse(glyph.isEmpty());
			Rect feedback = check.getBackground().getBounds();
			assertEquals(feedback.exactCenterX(), glyph.exactCenterX(), 1f);
			assertEquals(feedback.exactCenterY(), glyph.exactCenterY(), 1f);
		}
	}

	@Test public void expandMergesPagesAndBothRepositoriesWithoutBotsOrRepeatedAccounts() throws Exception {
		show(chain -> {
			Request request = chain.request();
			if (COMPAT.equals(request.url().encodedPath())) {
				return reply(request, 200, """
					[{"id":1,"login":"old-name"},{"login":"BOB"},{"id":3,"login":"robotics"},
					 {"login":"helper[BoT]"},{"login":" "},{"login":null}]
					""").build();
			}
			if (!LAUNCHER.equals(request.url().encodedPath())) return reply(request, 404, "").build();
			if ("2".equals(request.url().queryParameter("page"))) {
				return reply(request, 200, "[{\"login\":\"Bob\"},{\"id\":1,\"login\":\"Ada\"}]").build();
			}
			return reply(request, 200, """
				[{"id":1,"login":"Ada","type":"User"},{"login":"automation","type":"Bot"}]
				""").header("Link", "<https://api.github.com" + LAUNCHER + "?page=2>; rel=\"next\"").build();
		});
		finishPage();
		assertTrue(requests.isEmpty());
		click(R.string.contributors_title);
		assertNotNull(text(R.string.contributors_loading));
		click(R.string.contributors_title);
		finishPage();
		finishPage();
		assertTrue(profiles().isEmpty());
		click(R.string.contributors_title);
		assertEquals(List.of("@Ada", "@Bob", "@robotics"), profiles());
		assertNull(text(R.string.contributors_loading));
		finishPage();
		assertEquals(3, requests.size());
		assertTrue(find("@Bob").performClick());
		assertEquals(List.of("https://github.com/Bob"), opened);
	}

	@Config(qualifiers = "en-rUS-w900dp-h480dp-land-mdpi")
	@Test public void partialListSurvivesFailureAndRetryOnlyRequestsMissingRepository() throws Exception {
		show(chain -> {
			Request request = chain.request();
			if (LAUNCHER.equals(request.url().encodedPath())) return reply(request, 200, "[{\"login\":\"Ada\"}]").build();
			if (requests.size() <= 2) return reply(request, 403, "{}").build();
			return reply(request, 200, "[{\"login\":\"ada\"},{\"login\":\"Ben\"}]").build();
		});
		click(R.string.contributors_title);
		finishPage();
		assertEquals(List.of("@Ada"), profiles());
		assertNotNull(text(R.string.contributors_partial));
		click(R.string.contributors_retry);
		assertEquals(List.of("@Ada"), profiles());
		finishPage();
		assertEquals(List.of("@Ada", "@Ben"), profiles());
		assertNull(text(R.string.contributors_retry));
		assertEquals(List.of(LAUNCHER, COMPAT, COMPAT), requests);
	}

	@Test public void failedRequestsCanRetryAndBotOnlyResultsShowEmptyState() throws Exception {
		show(chain -> {
			Request request = chain.request();
			if (requests.size() <= 2) throw new IOException("offline");
			return LAUNCHER.equals(request.url().encodedPath())
				? reply(request, 204, "").build()
				: reply(request, 200, "[{\"login\":\"actions[bot]\"}]").build();
		});
		click(R.string.contributors_title);
		finishPage();
		assertNotNull(text(R.string.contributors_failed));
		click(R.string.contributors_retry);
		finishPage();
		assertTrue(profiles().isEmpty());
		assertNotNull(text(R.string.contributors_empty));
		assertNull(text(R.string.contributors_retry));
	}

	private void show(Interceptor api) {
		host = Robolectric.buildActivity(AppCompatActivity.class);
		AppCompatActivity activity = host.get();
		activity.setTheme(R.style.Theme_Sts2ExtraSettings);
		host.setup();
		OkHttpClient client = new OkHttpClient.Builder().dispatcher(new Dispatcher(network)).addInterceptor(chain -> {
			requests.add(chain.request().url().encodedPath());
			return api.intercept(chain);
		}).build();
		GitHubContributors contributors = new GitHubContributors(client);
		ExtraSettingsActions actions = (ExtraSettingsActions) Proxy.newProxyInstance(ExtraSettingsActions.class.getClassLoader(),
			new Class<?>[]{ExtraSettingsActions.class}, (proxy, method, args) -> {
				if (method.getName().equals("openUrl")) opened.add((String) args[0]);
				return null;
			});
		root = new AboutPage(activity, actions, contributors).build();
		activity.setContentView(root);
	}

	private static Response.Builder reply(Request request, int code, String body) {
		return new Response.Builder().request(request).code(code).message("fixture").protocol(Protocol.HTTP_1_1)
			.body(ResponseBody.create(body.getBytes(StandardCharsets.UTF_8), null));
	}

	private void finishPage() throws Exception {
		// Drain the serial HTTP worker before delivering its callbacks on the paused main looper.
		network.submit(() -> {}).get(5, TimeUnit.SECONDS);
		shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50));
	}

	private List<String> profiles() {
		ArrayList<View> matches = new ArrayList<>();
		root.findViewsWithText(matches, "@", View.FIND_VIEWS_WITH_TEXT);
		List<String> names = new ArrayList<>();
		for (View match : matches) if (match.isShown()) names.add(((TextView) match).getText().toString());
		return names;
	}

	private View find(String label) {
		ArrayList<View> matches = new ArrayList<>();
		root.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT);
		for (View match : matches) if (match instanceof TextView text && label.contentEquals(text.getText())) return match;
		return null;
	}

	private View text(int label) { return find(root.getResources().getString(label)); }

	private void click(int label) {
		View view = text(label);
		assertNotNull(root.getResources().getString(label), view);
		while (!view.isClickable()) view = (View) view.getParent();
		assertTrue(view.performClick());
	}
}
