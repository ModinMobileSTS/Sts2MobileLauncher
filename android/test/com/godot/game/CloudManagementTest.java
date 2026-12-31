package com.godot.game;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.godot.game.CloudSaveSession.Provider;
import com.godot.game.CloudSyncQueue.Action;
import com.godot.game.CloudSyncQueue.Failure;
import com.godot.game.CloudSyncQueue.Result;
import com.godot.game.steam.auth.SteamAuthPreferencesShadow;
import com.godot.game.steam.auth.SteamAuthStore;
import com.godot.game.steam.cloud.Sts2SteamCloudClient;
import com.godot.game.steam.core.SteamSettings;
import com.godot.game.webdav.WebDavSettings;
import com.godot.game.webdav.WebDavSyncManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.io.IOException;
import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.FutureTask;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import top.apricityx.workshop.steam.protocol.SteamAuthenticationException;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class, qualifiers = "en-rUS-w360dp-h640dp-mdpi",
	shadows = {AndroidLinuxTestShadow.class, SteamAuthPreferencesShadow.class, CloudManagementTest.DavPreferences.class,
		CloudManagementTest.SteamOffline.class},
	instrumentedPackages = {"com.godot.game.webdav", "com.godot.game.steam.auth", "com.godot.game.steam.cloud"})
@LooperMode(LooperMode.Mode.PAUSED)
public class CloudManagementTest {
	@Implements(value = WebDavSettings.class, isInAndroidSdk = false)
	public static class DavPreferences {
		@Implementation protected static SharedPreferences prefs(Context context) {
			return context.getSharedPreferences("cloud_test_dav", Context.MODE_PRIVATE);
		}
	}

	// Stop at the CM boundary, before any live Steam connection or authentication.
	@Implements(value = Sts2SteamCloudClient.class, isInAndroidSdk = false)
	public static class SteamOffline {
		@Implementation protected void start() throws IOException {
			connections.incrementAndGet();
			if (disconnect) throw new IOException("Steam disconnected (unexpected) during GetAppFileChangelist.");
		}
		@Implementation protected void logOnWithRefreshToken(String account, String token) throws SteamAuthenticationException {
			if (logonResult != 1) throw new SteamAuthenticationException(logonResult, "private-token", null);
		}
		@Implementation protected String getCurrentSteamId64() { return "22"; }
		@Implementation protected List<Sts2SteamCloudClient.RemoteFileRecord> listFiles(int appId) throws IOException {
			if (manifestFailure) throw new IOException("cloud list failed");
			return List.of();
		}
	}

	private static boolean disconnect, manifestFailure;
	private static int logonResult;

	private static final String ROOT = "/dav/SlayTheSpire2/saves/slot/";
	private static final String PATH = "modded/profile2/saves/progress.save";
	private static final String LOCAL = "{\"total_playtime\":600}";
	private static final String CLOUD = "{\"total_playtime\":300}";
	private static final CloudSyncQueue.Progress PROGRESS = (percent, text) -> {};
	private static final AtomicInteger connections = new AtomicInteger();
	private final Map<String, String> files = new ConcurrentHashMap<>();
	private final List<String> requests = new CopyOnWriteArrayList<>();
	private Context context;
	private File local;
	private ServerSocket server;
	private FutureTask<Void> task;
	private volatile int denyWrite;

	@Before public void setup() throws Exception {
		connections.set(0);
		disconnect = true;
		manifestFailure = false;
		logonResult = 1;
		context = RuntimeEnvironment.getApplication();
		server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
		task = new FutureTask<>(() -> {
			while (!server.isClosed()) {
				Socket request;
				try { request = server.accept(); }
				catch (IOException error) { if (server.isClosed()) break; throw error; }
				request(request);
			}
			return null;
		});
		new Thread(task, "test-dav").start();
		WebDavSettings.saveConnection(context, url(), "tester", "private-password", "slot");
		WebDavSettings.setCloudMode(context, WebDavSettings.CLOUD_MODE_FULL_AUTO);
		local = new File(new LaunchProfileManager(context).getSelectedAccountRootDir(), PATH);
		Files.createDirectories(local.getParentFile().toPath());
		writeLocal(LOCAL);
	}

	private String url() { return "http://127.0.0.1:" + server.getLocalPort() + "/dav/"; }

	@After public void close() throws Exception {
		server.close();
		task.get(5, TimeUnit.SECONDS);
	}

	private String readLocal() throws IOException { return new String(Files.readAllBytes(local.toPath()), StandardCharsets.UTF_8); }
	private void writeLocal(String value) throws IOException { Files.write(local.toPath(), value.getBytes(StandardCharsets.UTF_8)); }
	private static String readUtf8(java.nio.file.Path path) throws IOException { return new String(Files.readAllBytes(path), StandardCharsets.UTF_8); }
	private static void writeUtf8(java.nio.file.Path path, String value) throws IOException { Files.write(path, value.getBytes(StandardCharsets.UTF_8)); }

	private void request(Socket socket) throws IOException {
		try (socket) {
			socket.setSoTimeout(5000);
			DataInputStream input = new DataInputStream(socket.getInputStream());
			String[] request = input.readLine().split(" ");
			String method = request[0];
			String path = request[1];
			requests.add(method + " " + path);
			int length = 0;
			String line;
			while (!(line = input.readLine()).isEmpty()) {
				if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) length = Integer.parseInt(line.substring(15).trim());
			}
			byte[] data = input.readNBytes(length);
			String relative = path.startsWith(ROOT) ? path.substring(ROOT.length()) : "";
			int code = 200;
			String body = "";
			switch (method) {
				case "PROPFIND" -> {
					code = 207;
					StringBuilder xml = new StringBuilder("<d:multistatus xmlns:d=\"DAV:\">");
					files.forEach((name, contents) -> {
						if (!name.startsWith(".sts2re/")) xml.append("<d:response><d:href>").append(ROOT).append(name)
							.append("</d:href><d:getcontentlength>").append(contents.length())
							.append("</d:getcontentlength><d:getetag>").append(contents.hashCode()).append("</d:getetag></d:response>");
					});
					body = xml.append("</d:multistatus>").toString();
				}
				case "GET" -> {
					if (!files.containsKey(relative)) code = 404;
					else body = files.get(relative);
				}
				case "PUT" -> {
					if (denyWrite != 0) code = denyWrite;
					else files.put(relative, new String(data, StandardCharsets.UTF_8));
				}
				case "MKCOL" -> code = 201;
				default -> code = 405;
			}
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			String headers = "HTTP/1.1 " + code + " Test\r\nContent-Length: " + bytes.length + "\r\nConnection: close\r\n\r\n";
			socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
			socket.getOutputStream().write(bytes);
		}
	}

	private void steam() {
		context.getSharedPreferences("sts2_steam_auth", Context.MODE_PRIVATE).edit()
			.putString("account_name", "account-one").putString("refresh_token", "private-token").commit();
		SteamSettings.setCloudMode(context, SteamSettings.CLOUD_MODE_FULL_AUTO);
	}

	private CloudSyncQueue queue(Provider provider) { return new CloudSyncQueue(new CloudSaveSession(context, provider)); }

	private Result sync(Action action, CloudSaveSession.Review approval) {
		return CloudSyncQueue.run(context, Provider.WEBDAV, action, approval != null, approval,
			approval == null ? null : approval.key, PROGRESS);
	}

	@Test public void cloudTransferErrorsAndSuccessLeaveLoginFailureAlone() {
		steam();
		disconnect = false;
		SteamAuthStore.recordFailure(context, "replacement login failed");
		manifestFailure = true;
		Result failed = CloudSyncQueue.run(context, Provider.STEAM, Action.REFRESH, false, null, null, PROGRESS);
		assertNotNull(failed.error);
		SteamAuthStore.AuthSnapshot checked = SteamAuthStore.readSnapshot(context);
		assertEquals("replacement login failed", checked.lastError);
		assertTrue(checked.isVerified());
		assertEquals(0L, checked.lastManifestAtMs);
		manifestFailure = false;
		Result success = CloudSyncQueue.run(context, Provider.STEAM, Action.REFRESH, false, null, null, PROGRESS);
		assertNull(success.message, success.error);
		SteamAuthStore.AuthSnapshot refreshed = SteamAuthStore.readSnapshot(context);
		assertTrue(refreshed.lastManifestAtMs > 0);
		assertEquals("replacement login failed", refreshed.lastError);
		assertEquals(2, connections.get()); // One actual token logon per operation, not a verification preflight.
	}

	@Test public void typedCloudLogonTimeoutIsNotTokenRejectionAndNeitherIsReplayed() {
		steam();
		disconnect = false;
		logonResult = 16;
		Result timeout = CloudSyncQueue.run(context, Provider.STEAM, Action.REFRESH, false, null, null, PROGRESS);
		assertEquals(Failure.TIMEOUT, Failure.classify(timeout.error));
		assertFalse(SteamAuthStore.readSnapshot(context).needsLogin());
		assertFalse(timeout.message.contains("private-token"));
		logonResult = 27;
		Result expired = CloudSyncQueue.run(context, Provider.STEAM, Action.REFRESH, false, null, null, PROGRESS);
		assertEquals(Failure.AUTH, Failure.classify(expired.error));
		assertTrue(SteamAuthStore.readSnapshot(context).needsLogin());
		assertFalse(expired.message.contains("private-token"));
		assertEquals(2, connections.get());
	}

	@Test public void rejectedTokenBlocksAutomaticSyncAndExplainsWhyTheRequiredPullCannotRun() throws Exception {
		steam();
		WebDavSettings.setCloudMode(context, WebDavSettings.CLOUD_MODE_MANUAL);
		CloudSaveSession original = new CloudSaveSession(context, Provider.STEAM);
		SteamAuthStore.recordAccessFailure(context, SteamAuthStore.readAuthMaterial(context),
			new SteamAuthenticationException(26, "revoked", null));
		assertThrows(CloudSaveSession.Changed.class, original::beginWrite);
		String reason = context.getString(R.string.steam_health_rejected_detail);
		List<Result> automatic = CloudSyncQueue.uploads(context, false, PROGRESS);
		assertEquals(1, automatic.size());
		assertNotNull(automatic.get(0).error);
		assertEquals(reason, automatic.get(0).message);
		Result pull = CloudSyncQueue.run(context, Provider.STEAM, Action.PULL, false, null, null, PROGRESS);
		assertNotNull(pull.error);
		assertEquals(reason, pull.message);
		assertEquals(0, connections.get());
		assertEquals(LOCAL, readLocal());
		try (var host = Robolectric.buildActivity(WebDavCloudActivity.class)) {
			host.get().setTheme(R.style.Theme_Sts2ExtraSettings);
			host.setup();
			new CloudSaveDialog(host.get()).show();
			AlertDialog dashboard = (AlertDialog) ShadowDialog.getLatestDialog();
			View root = dashboard.getWindow().getDecorView();
			await(() -> find(root, reason) != null);
			assertNull(find(root, context.getString(R.string.cloud_compare, "Steam Cloud")));
			dashboard.dismiss();
		}
	}

	@Test public void steamDisconnectDoesNotSkipDavOrClaimAnAuthTransaction() throws Exception {
		steam();
		List<Result> results = CloudSyncQueue.uploads(context, false, PROGRESS);
		assertEquals(2, results.size());
		assertEquals(2, connections.get());
		assertTrue(results.get(0).message.contains(context.getString(R.string.cloud_network_error)));
		assertFalse(results.get(0).message.contains("login"));
		assertNull(results.get(1).message, results.get(1).error);
		assertEquals(LOCAL, files.get(PATH));
		assertEquals(1, requests.stream().filter(s -> s.equals("MKCOL /dav/SlayTheSpire2/")).count());
		assertEquals(Failure.NETWORK, queue(Provider.STEAM).pending(Action.PUSH));
		assertTrue(queue(Provider.WEBDAV).lastSuccess(Action.PUSH) > 0);
		assertTrue(queue(Provider.STEAM).automatic());
		assertFalse(context.getSharedPreferences("cloud_sync_queue", 0).getAll().toString().contains("private-"));
		assertEquals(1, CloudSyncQueue.uploads(context, true, PROGRESS).size());
		assertTrue(CloudSyncQueue.uploads(context, true, PROGRESS).isEmpty());
		assertEquals(4, connections.get());
		assertEquals(1, requests.stream().filter(r -> r.equals("PUT " + ROOT + PATH)).count());
	}

	@Test public void retryIsBoundToAccountSettingsAndOriginalCleanExitBytes() throws Exception {
		steam();
		WebDavSettings.setCloudMode(context, WebDavSettings.CLOUD_MODE_MANUAL);
		CloudSyncQueue.uploads(context, false, PROGRESS);
		SteamSettings.setSyncSettingsSave(context, true);
		assertTrue(CloudSyncQueue.uploads(context, true, PROGRESS).isEmpty());
		SteamSettings.setSyncSettingsSave(context, false);
		context.getSharedPreferences("sts2_steam_auth", 0).edit().putString("account_name", "other").commit();
		assertNull(queue(Provider.STEAM).pending(Action.PUSH));
		assertTrue(CloudSyncQueue.uploads(context, true, PROGRESS).isEmpty());
		steam();
		writeLocal(CLOUD);
		List<Result> retried = CloudSyncQueue.uploads(context, true, PROGRESS);
		assertEquals(1, retried.size());
		assertEquals(Failure.CHANGED, queue(Provider.STEAM).pending(Action.PUSH));
		assertEquals(2, connections.get());
		assertFalse(CloudSyncQueue.hasAutomatic(context));
	}

	@Test public void queuedOperationCannotCrossDavSlotsOrUseAnUnboundBaseline() throws Exception {
		CloudSaveSession original = new CloudSaveSession(context, Provider.WEBDAV);
		CloudSyncQueue queue = new CloudSyncQueue(original);
		queue.record(Action.PULL, Failure.NETWORK, false);
		assertNull(original.scoped(new org.json.JSONObject().put("profile_id", original.profileId)));
		WebDavSettings.saveConnection(context, url(), "tester", "private-password", "another");
		assertNull(queue(Provider.WEBDAV).pending(Action.PULL));
		Result result = CloudSyncQueue.run(context, Provider.WEBDAV, Action.PULL, false, null, original.queueKey, PROGRESS);
		assertEquals(Failure.CHANGED, Failure.classify(result.error));
		assertTrue(requests.isEmpty());
		assertEquals(Failure.NETWORK, queue.pending(Action.PULL));
	}

	@Test public void onlyCleanExitBeforeAnyWriteCanArmOneRetry() {
		CloudSaveSession session = new CloudSaveSession(context, Provider.WEBDAV);
		session.uploadRevision = "clean";
		CloudSyncQueue queue = new CloudSyncQueue(session);
		queue.record(Action.PUSH, Failure.NETWORK, false);
		assertFalse(queue.automatic());
		queue.record(Action.PUSH, Failure.AUTH, true);
		assertFalse(queue.automatic());
		session.writeStarted = true;
		queue.record(Action.PUSH, Failure.NETWORK, true);
		assertFalse(queue.automatic());
		session.writeStarted = false;
		queue.record(Action.PULL, Failure.CONFLICT, false);
		queue.record(Action.PUSH, Failure.TIMEOUT, true);
		assertFalse(queue.automatic());
		queue.dismiss(Action.PULL);
		queue.record(Action.PUSH, Failure.TIMEOUT, true);
		assertTrue(queue.automatic());
		StartupHealthTracker.markGameLaunchStarted(context);
		assertFalse(queue.automatic());
		assertEquals(Failure.TIMEOUT, queue.pending(Action.PUSH));
		assertEquals(Failure.TIMEOUT, Failure.classify(new IOException("transport", new SocketTimeoutException())));
	}

	@Test public void restoredNetworkUsesFreshPlanAndStopsOnConflict() throws Exception {
		CloudSaveSession session = new CloudSaveSession(context, Provider.WEBDAV);
		Result committed = sync(Action.PUSH, null);
		assertNull(committed.message, committed.error);
		writeLocal("{\"total_playtime\":800}");
		denyWrite = 403;
		Result denied = sync(Action.PUSH, null);
		assertEquals(Failure.AUTH, Failure.classify(denied.error));
		assertFalse(CloudSyncQueue.hasAutomatic(context));
		session.uploadRevision = denied.session.uploadRevision;
		new CloudSyncQueue(session).record(Action.PUSH, Failure.NETWORK, true);
		denyWrite = 0;
		files.put(PATH, CLOUD);
		requests.clear();
		List<Result> results = CloudSyncQueue.uploads(context, true, PROGRESS);
		assertEquals(1, results.size());
		assertEquals(Failure.CONFLICT, Failure.classify(results.get(0).error));
		assertFalse(requests.stream().anyMatch(s -> s.startsWith("PUT ")));
		assertEquals(CLOUD, files.get(PATH));
		assertFalse(CloudSyncQueue.hasAutomatic(context));
	}

	@Test public void comparisonIsReadOnlyAndFetchesOnlyNewestHistoryThenRejectsStaleConsent() throws Exception {
		files.put(PATH, CLOUD);
		files.put("modded/profile2/saves/history/8.run", "{}");
		files.put("modded/profile2/saves/history/12.run", "{\"build_id\":\"0.115.0\"}");
		files.put("unrelated.txt", "private");
		WebDavSyncManager dav = new WebDavSyncManager(context);
		CloudSaveSession.Review preview = dav.preview();
		assertNotNull(preview.local);
		assertNotNull(preview.remote);
		assertEquals(3, preview.count);
		assertEquals(2, preview.remoteOnly);
		assertTrue(requests.contains("GET " + ROOT + "modded/profile2/saves/history/12.run"));
		assertFalse(requests.stream().anyMatch(s -> s.endsWith("/8.run") || s.endsWith("unrelated.txt") || s.startsWith("MKCOL") || s.startsWith("PUT")));
		assertFalse(dav.getStatus().hasBaseline);
		assertEquals(LOCAL, readLocal());
		Result conflict = sync(Action.PULL, null);
		assertEquals(Failure.CONFLICT, Failure.classify(conflict.error));
		assertNotNull(conflict.session.conflict.remote);
		files.put(PATH, "{\"total_playtime\":900}");
		Result stale = sync(Action.PULL, conflict.session.conflict);
		assertEquals(Failure.CHANGED, Failure.classify(stale.error));
		assertEquals(LOCAL, readLocal());
		Result fresh = sync(Action.PULL, null);
		Result approved = sync(Action.PULL, fresh.session.conflict);
		assertNull(approved.message, approved.error);
		assertEquals(files.get(PATH), readLocal());
		assertTrue(dav.getStatus().hasBaseline);
		assertNull(queue(Provider.WEBDAV).pending(Action.PULL));
		WebDavSettings.saveConnection(context, url(), "other", "", "slot");
		assertFalse(new WebDavSyncManager(context).getStatus().hasBaseline);
	}

	@Test public void completedRunAndItsBackupStayOutOfRepeatedPullsWithoutDeletingCloudFiles() throws Exception {
		String slot = "modded/profile2/saves/";
		String current = slot + "current_run.save";
		String backup = current + ".backup";
		String history = slot + "history/100.run";
		String game = "{\"start_time\":100,\"rng\":{\"seed\":\"same\"},\"run_time\":80}";
		String prior = game.replace(":80", ":45");
		String end = "{\"start_time\":100,\"seed\":\"same\",\"win\":false,\"was_abandoned\":true}";
		File account = new CloudSaveSession(context, Provider.WEBDAV).accountRoot;
		File save = new File(account, current);
		File previous = new File(account, backup);
		files.put(current, game);
		files.put(backup, prior);
		assertNull(sync(Action.PULL, null).error);
		assertEquals(game, readUtf8(save.toPath()));
		assertEquals(prior, readUtf8(previous.toPath()));
		Files.delete(save.toPath());
		Files.delete(previous.toPath());
		Files.createDirectories(new File(account, slot + "history").toPath());
		writeUtf8(new File(account, history).toPath(), end);
		assertNull(sync(Action.PUSH, null).error);
		files.put(slot + "prefs.save", "{}");
		for (int pass = 0; pass < 2; pass++) {
			Result result = sync(Action.PULL, null);
			assertNull(result.message, result.error);
			assertTrue(result.message.contains(context.getString(R.string.cloud_finished_run_skipped, 2)));
			assertFalse(save.exists());
			assertFalse(previous.exists());
			assertEquals(game, files.get(current));
			assertEquals(prior, files.get(backup));
			assertEquals(end, files.get(history));
			assertEquals("{}", readUtf8(new File(account, slot + "prefs.save").toPath()));
		}
		// A conflicting change to progress still requires fresh consent. Selecting cloud wins.
		files.put(PATH, CLOUD);
		writeLocal("{\"total_playtime\":999}");
		Result conflict = sync(Action.PULL, null);
		assertEquals(Failure.CONFLICT, Failure.classify(conflict.error));
		assertFalse(save.exists());
		Result forced = sync(Action.PULL, conflict.session.conflict);
		assertNull(forced.message, forced.error);
		assertEquals(game, readUtf8(save.toPath()));
		assertEquals(prior, readUtf8(previous.toPath()));
		assertEquals(CLOUD, readLocal());
	}

	@Test public void missingMultiplayerRunNeedsMatchingLocalHistoryAndUnchangedBoundCloudBytes() throws Exception {
		String slot = "modded/profile2/saves/";
		String current = slot + "current_run_mp.save";
		String game = "{\"start_time\":200,\"rng\":{\"seed\":\"ABC\"},\"run_time\":10}";
		String end = "{\"start_time\":200,\"seed\":\"ABC\",\"win\":true}";
		File account = new CloudSaveSession(context, Provider.WEBDAV).accountRoot;
		File save = new File(account, current);
		File record = new File(account, slot + "history/200.run");
		Files.createDirectories(record.getParentFile().toPath());
		writeUtf8(record.toPath(), end);
		files.put(current, game);
		assertNull(sync(Action.PULL, null).error); // No common baseline yet.
		assertEquals(game, readUtf8(save.toPath()));
		Files.delete(save.toPath());
		assertNull(sync(Action.PULL, null).error);
		assertFalse(save.exists());
		File other = new File(account, "profile2/saves/history/200.run");
		Files.createDirectories(other.getParentFile().toPath());
		Files.move(record.toPath(), other.toPath());
		assertNull(sync(Action.PULL, null).error);
		assertEquals(game, readUtf8(save.toPath()));
		for (String unrelated : List.of(end.replace("ABC", "abc"), end.replace("200", "201"),
				end.replace("true", "null"), end + "{")) {
			Files.delete(save.toPath());
			writeUtf8(record.toPath(), unrelated);
			assertNull(sync(Action.PULL, null).error);
			assertEquals(game, readUtf8(save.toPath()));
		}
		Files.delete(save.toPath());
		writeUtf8(record.toPath(), end);
		String changed = game.replace(":10", ":20");
		files.put(current, changed);
		assertNull(sync(Action.PULL, null).error);
		assertEquals(changed, readUtf8(save.toPath()));
		Files.delete(save.toPath());
		WebDavSettings.saveConnection(context, url(), "other", "", "slot");
		assertNull(sync(Action.PULL, null).error);
		assertEquals(changed, readUtf8(save.toPath()));
	}

	@Test public void invalidRemoteAndLocalNeverReplaceGoodProgress() throws Exception {
		files.put(PATH, "{\"total_playtime\":");
		Result conflict = sync(Action.PULL, null);
		assertTrue(conflict.session.conflict.remote.hasDamage());
		assertNotNull(sync(Action.PULL, conflict.session.conflict).error);
		assertEquals(LOCAL, readLocal());
		files.clear();
		writeLocal("{");
		assertNotNull(sync(Action.PUSH, null).error);
		assertFalse(files.containsKey(PATH));
		assertFalse(CloudSyncQueue.hasAutomatic(context));
	}

	@Test public void networkCallbackWaitsForValidationAndIgnoresLateEvents() {
		CloudSaveSession session = new CloudSaveSession(context, Provider.WEBDAV);
		session.uploadRevision = "saved";
		new CloudSyncQueue(session).record(Action.PUSH, Failure.NETWORK, true);
		ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
		var callbacks = shadowOf(manager).getNetworkCallbacks();
		int original = callbacks.size();
		AtomicInteger resumed = new AtomicInteger();
		CloudRetryMonitor monitor = new CloudRetryMonitor(resumed::incrementAndGet);
		monitor.start(context);
		var registered = shadowOf(manager).getNetworkCallbacks();
		assertEquals(original + 1, registered.size());
		ConnectivityManager.NetworkCallback callback = registered.iterator().next();
		Network network = manager.getActiveNetwork();
		assertNotNull(network);
		callback.onCapabilitiesChanged(network, new NetworkCapabilities());
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(0, resumed.get());
		NetworkCapabilities valid = new NetworkCapabilities();
		shadowOf(valid).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
		callback.onCapabilitiesChanged(network, valid);
		callback.onCapabilitiesChanged(network, valid);
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(1, resumed.get());
		assertEquals(original, shadowOf(manager).getNetworkCallbacks().size());
		monitor.start(context);
		monitor.stop();
		callback.onCapabilitiesChanged(network, valid);
		shadowOf(Looper.getMainLooper()).idle();
		assertEquals(1, resumed.get());
	}

	@Test public void selectingCloudRequiresFreshConsentAndBacksUpBeforeReplacing() throws Exception {
		files.put(PATH, CLOUD);
		try (var host = Robolectric.buildActivity(WebDavCloudActivity.class)) {
			host.get().setTheme(R.style.Theme_Sts2ExtraSettings);
			host.setup();
			find(host.get().getWindow().getDecorView(), context.getString(R.string.webdav_cloud_pull)).performClick();
			((AlertDialog) ShadowDialog.getLatestDialog()).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
			// AlertDialog posts the click to the paused main looper. Dispatch it before waiting for I/O.
			shadowOf(Looper.getMainLooper()).idle();
			String keep = context.getString(R.string.webdav_cloud_conflict_keep_cloud);
			await(() -> find(ShadowDialog.getLatestDialog().getWindow().getDecorView(), keep) != null);
			View comparison = ShadowDialog.getLatestDialog().getWindow().getDecorView();
			assertNotNull(find(comparison, context.getString(R.string.save_preview_slot, context.getString(R.string.save_preview_modded), 2)));
			String stats = context.getString(R.string.cloud_differences, 0, 0, 1, 0);
			assertNull(find(comparison, stats));
			assertNull(find(comparison, context.getString(R.string.save_preview_explanation)));
			assertNull(find(comparison, PATH));
			AlertDialog decision = (AlertDialog) ShadowDialog.getLatestDialog();
			find(comparison, context.getString(R.string.cloud_conflict_details, 1)).performClick();
			AlertDialog details = (AlertDialog) ShadowDialog.getLatestDialog();
			View full = details.getWindow().getDecorView();
			assertNotNull(find(full, stats));
			assertNotNull(find(full, PATH));
			assertNotNull(find(full, context.getString(R.string.save_preview_explanation)));
			details.dismiss();
			assertTrue(decision.isShowing());
			find(comparison, keep).performClick();
			assertEquals(LOCAL, readLocal());
			((AlertDialog) ShadowDialog.getLatestDialog()).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
			shadowOf(Looper.getMainLooper()).idle();
			await(() -> queue(Provider.WEBDAV).lastSuccess(Action.PULL) != 0);
			assertEquals(CLOUD, readLocal());
			File backups = new File(new WebDavSyncManager(context).getStatus().cloudRoot, "backups");
			try (var zip = new java.util.zip.ZipFile(backups.listFiles()[0])) {
				assertEquals(LOCAL, new String(zip.getInputStream(zip.getEntry(PATH)).readAllBytes(), StandardCharsets.UTF_8));
			}
			shadowOf(Looper.getMainLooper()).idle();
		}
	}

	@Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "zh-rCN-w320dp-h568dp-mdpi")
	public void smallScreenShowsBothCopiesAndFailedLocalChoiceIsAnUpload() throws Exception {
		files.put(PATH, CLOUD);
		denyWrite = 403;
		try (var host = Robolectric.buildActivity(WebDavCloudActivity.class)) {
			host.get().setTheme(R.style.Theme_Sts2ExtraSettings);
			host.setup();
			AtomicReference<Result> finished = new AtomicReference<>();
			new CloudSaveDialog.Operation(host.get(), Provider.WEBDAV, busy -> {}, finished::set).run(Action.PULL, false);
			String keep = context.getString(R.string.webdav_cloud_conflict_keep_local);
			await(() -> find(ShadowDialog.getLatestDialog().getWindow().getDecorView(), keep) != null);
			shadowOf(Looper.getMainLooper()).idle();
			View root = ShadowDialog.getLatestDialog().getWindow().getDecorView();
			root.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(568, View.MeasureSpec.EXACTLY));
			root.layout(0, 0, 320, 568);
			for (String text : List.of(keep, context.getString(R.string.webdav_cloud_conflict_keep_cloud),
					context.getString(R.string.save_preview_time, 0, 10), context.getString(R.string.save_preview_time, 0, 5))) {
				View item = find(root, text);
				assertNotNull(text, item);
				Rect visible = new Rect();
				assertTrue(text, item.getGlobalVisibleRect(visible));
				assertEquals(text, item.getHeight(), visible.height());
			}
			find(root, keep).performClick();
			AlertDialog confirmation = (AlertDialog) ShadowDialog.getLatestDialog();
			assertNotNull(find(confirmation.getWindow().getDecorView(), context.getString(R.string.cloud_confirm_upload)));
			assertFalse(requests.stream().anyMatch(request -> request.startsWith("PUT")));
			confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
			shadowOf(Looper.getMainLooper()).idle();
			await(() -> finished.get() != null);
			assertEquals(Action.PUSH, finished.get().action);
			assertEquals(Failure.AUTH, Failure.classify(finished.get().error));
			AtomicInteger launches = new AtomicInteger();
			CloudSaveDialog.launchFailure(host.get(), finished.get(), () -> fail("wrong destination"), launches::incrementAndGet);
			View failure = ShadowDialog.getLatestDialog().getWindow().getDecorView();
			assertNotNull(find(failure, context.getString(R.string.cloud_upload_failed)));
			assertNull(find(failure, context.getString(R.string.cloud_download_failed)));
			find(failure, context.getString(R.string.cloud_launch_local)).performClick();
			assertEquals(1, launches.get());
			assertEquals(LOCAL, readLocal());
			assertEquals(CLOUD, files.get(PATH));
		}
	}

	@Test public void unchangedPendingSaveUploadsOnRecoveryAndClearsOnlyItsOwnFailure() throws Exception {
		denyWrite = 403;
		Result upload = sync(Action.PUSH, null);
		assertEquals(Failure.AUTH, Failure.classify(upload.error));
		denyWrite = 0;
		CloudSaveSession session = new CloudSaveSession(context, Provider.WEBDAV);
		session.uploadRevision = upload.session.uploadRevision;
		CloudSyncQueue queue = new CloudSyncQueue(session);
		queue.record(Action.REFRESH, Failure.TIMEOUT, false);
		queue.record(Action.PUSH, Failure.NETWORK, true);
		List<Result> replay = CloudSyncQueue.uploads(context, true, PROGRESS);
		assertEquals(1, replay.size());
		assertNull(replay.get(0).message, replay.get(0).error);
		assertEquals(LOCAL, files.get(PATH));
		assertNull(queue.pending(Action.PUSH));
		assertEquals(Failure.TIMEOUT, queue.pending(Action.REFRESH));
		assertFalse(CloudSyncQueue.hasAutomatic(context));
	}

	@Test public void automaticRetryCannotResurrectADeletedRemoteSave() throws Exception {
		Result original = sync(Action.PUSH, null);
		assertNull(original.message, original.error);
		files.clear();
		CloudSaveSession session = new CloudSaveSession(context, Provider.WEBDAV);
		session.uploadRevision = original.session.uploadRevision;
		CloudSyncQueue queue = new CloudSyncQueue(session);
		queue.record(Action.PUSH, Failure.NETWORK, true);
		CloudSyncQueue.uploads(context, true, PROGRESS);
		assertTrue(files.isEmpty());
		assertEquals(Failure.CHANGED, queue.pending(Action.PUSH));
	}

	@Test public void overviewShowsPendingDavAndLetsPlayerDismissWithoutSyncing() throws Exception {
		queue(Provider.WEBDAV).record(Action.PULL, Failure.CONFLICT, false);
		try (var host = Robolectric.buildActivity(WebDavCloudActivity.class)) {
			host.get().setTheme(R.style.Theme_Sts2ExtraSettings);
			host.setup();
			find(host.get().getWindow().getDecorView(), context.getString(R.string.cloud_dashboard)).performClick();
			AlertDialog dashboard = (AlertDialog) ShadowDialog.getLatestDialog();
			View root = dashboard.getWindow().getDecorView();
			String dismiss = context.getString(R.string.cloud_dismiss);
			await(() -> find(root, dismiss) != null);
			assertNotNull(find(root, context.getString(R.string.cloud_pending, context.getString(R.string.cloud_pull), context.getString(R.string.cloud_conflicts))));
			assertNotNull(find(root, context.getString(R.string.steam_not_logged_in)));
			find(root, dismiss).performClick();
			assertNull(queue(Provider.WEBDAV).pending(Action.PULL));
			assertTrue(requests.isEmpty());
			find(root, context.getString(R.string.cloud_compare, "WebDAV")).performClick();
			await(() -> find(root, context.getString(R.string.cloud_differences, 1, 0, 0, 0)) != null);
			assertTrue(requests.stream().allMatch(s -> s.startsWith("PROPFIND") || s.startsWith("GET")));
			dashboard.dismiss();
		}
	}

	@Test public void unreadableSteamAuthStorageReportsResetGuidanceWithoutSyncing() throws Exception {
		File prefs = new File(context.getDataDir(), "shared_prefs");
		assertTrue(prefs.isDirectory() || prefs.mkdirs());
		File stored = new File(prefs, "sts2_steam_auth.xml");
		Files.write(stored.toPath(), "restored-encrypted".getBytes(StandardCharsets.UTF_8));
		SteamAuthPreferencesShadow.setRestoredKeysetMismatch(true);
		try {
			Result result = CloudSyncQueue.run(context, Provider.STEAM, Action.REFRESH, false, null, null, PROGRESS);
			assertNotNull(result.error);
			assertEquals(context.getString(R.string.steam_health_storage_detail), result.message);
			assertEquals(0, connections.get());
		} finally {
			SteamAuthPreferencesShadow.setRestoredKeysetMismatch(false);
			context.getApplicationContext().deleteSharedPreferences("sts2_steam_auth");
		}
	}

	private static View find(View view, String text) {
		if (view instanceof TextView label && text.contentEquals(label.getText())) return view;
		if (view instanceof ViewGroup group) {
			for (int i = 0; i < group.getChildCount(); i++) {
				View match = find(group.getChildAt(i), text);
				if (match != null) return match;
			}
		}
		return null;
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
			Thread.sleep(5);
			shadowOf(Looper.getMainLooper()).idle();
		}
		assertTrue(condition.getAsBoolean());
	}
}
