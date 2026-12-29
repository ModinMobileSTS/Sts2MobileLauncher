package com.godot.game;

import android.app.Application;
import android.content.Context;

import com.godot.game.CloudSaveSession.Provider;
import com.godot.game.CloudSyncQueue.Action;
import com.godot.game.CloudSyncQueue.Failure;
import com.godot.game.CloudSyncQueue.Result;
import com.godot.game.steam.auth.SteamAuthPreferencesShadow;
import com.godot.game.steam.auth.SteamAuthStore;
import com.godot.game.steam.auth.SteamLoginCoordinator;
import com.godot.game.steam.cloud.Sts2SteamCloudClient;
import com.godot.game.steam.cloud.Sts2SteamCloudClient.RemoteFileRecord;
import com.godot.game.steam.cloud.Sts2SteamCloudClient.UploadBatch;
import com.godot.game.steam.cloud.Sts2SteamCloudSyncManager;
import com.godot.game.steam.core.SteamSettings;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import in.dragonbra.javasteam.base.ClientMsgProtobuf;
import in.dragonbra.javasteam.base.PacketClientMsgProtobuf;
import in.dragonbra.javasteam.enums.EMsg;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Response;
import in.dragonbra.javasteam.steam.handlers.steamcloud.FileUploadBlockDetails;
import in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.callback.ServiceMethodResponse;

import static org.junit.Assert.*;

/** Only the authenticated transport is substituted. Run the real file, batch, baseline and queue decisions. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class,
	shadows = {AndroidLinuxTestShadow.class, SteamAuthPreferencesShadow.class, SteamCloudUploadTest.Login.class,
		SteamCloudUploadTest.Transport.class}, instrumentedPackages = {"com.godot.game.steam.auth", "com.godot.game.steam.cloud"})
public class SteamCloudUploadTest {
	private static final String PROFILE = "profile.save";
	private static final String PROGRESS = "profile1/saves/progress.save";
	private static final ArrayDeque<List<RemoteFileRecord>> lists = new ArrayDeque<>();
	private static final List<String> begins = new ArrayList<>(), transfers = new ArrayList<>(), commits = new ArrayList<>();
	private static final List<EResult> batches = new ArrayList<>();
	private static boolean cleanupFailure;
	private Context context;
	private File account, baseline;
	private CloudSyncQueue queue;
	private RemoteFileRecord profile;

	@Implements(value = SteamLoginCoordinator.class, isInAndroidSdk = false)
	public static class Login {
		@Implementation protected static Sts2SteamCloudClient connect(Context context, SteamAuthStore.AuthSnapshot expected) {
			return new Sts2SteamCloudClient(context);
		}
	}

	@Implements(value = Sts2SteamCloudClient.class, isInAndroidSdk = false)
	public static class Transport {
		@Implementation protected List<RemoteFileRecord> listFiles(int appId) throws IOException {
			if (lists.isEmpty()) throw new IOException("Steam disconnected during GetAppFileChangelist");
			return lists.remove();
		}
		@Implementation protected UploadBatch beginUploadBatch(int appId, List<String> paths) {
			return ReflectionHelpers.callConstructor(UploadBatch.class, ClassParameter.from(long.class, 45L), ClassParameter.from(long.class, 99L));
		}
		@Implementation protected ServiceMethodResponse<CCloud_ClientBeginFileUpload_Response.Builder> requestUpload(
				CCloud_ClientBeginFileUpload_Request request) throws IOException {
			assertFalse("must not replay the same file", begins.contains(request.getFilename()));
			begins.add(request.getFilename());
			ClientMsgProtobuf<CCloud_ClientBeginFileUpload_Response.Builder> packet =
				new ClientMsgProtobuf<>(CCloud_ClientBeginFileUpload_Response.class, EMsg.ServiceMethodResponse);
			packet.getProtoHeader().setEresult(EResult.DuplicateRequest.code());
			if (request.getFilename().equals(PROGRESS)) packet.getBody().addBlockRequestsBuilder().setBlockLength(request.getFileSize());
			return new ServiceMethodResponse<>(CCloud_ClientBeginFileUpload_Response.class,
				new PacketClientMsgProtobuf(EMsg.ServiceMethodResponse, packet.serialize()));
		}
		@Implementation protected void uploadClientFileBlocks(File source, String path, List<FileUploadBlockDetails> blocks) {
			assertEquals(source.length(), blocks.get(0).getBlockLength());
			transfers.add(path);
		}
		@Implementation protected boolean commitClientFileUpload(boolean success, int appId, byte[] hash, String path) {
			if (success) commits.add(path);
			return success;
		}
		@Implementation protected void completeUploadBatch(int appId, long batch, EResult result) throws IOException {
			batches.add(result);
			if (cleanupFailure) throw new IOException("batch cleanup failed");
		}
	}

	@Before public void setup() throws Exception {
		lists.clear(); begins.clear(); transfers.clear(); commits.clear(); batches.clear(); cleanupFailure = false;
		context = RuntimeEnvironment.getApplication();
		context.getSharedPreferences("sts2_steam_auth", 0).edit().putString("account_name", "test").putString("refresh_token", "test").commit();
		SteamSettings.setCloudMode(context, SteamSettings.CLOUD_MODE_FULL_AUTO);
		CloudSaveSession session = new CloudSaveSession(context, Provider.STEAM);
		queue = new CloudSyncQueue(session);
		account = session.accountRoot;
		baseline = new File(new Sts2SteamCloudSyncManager(session).getStatus().cloudRoot, "baseline.json");
		profile = local(PROFILE, "{\"last_profile_id\":1}");
	}

	private RemoteFileRecord local(String path, String contents) throws Exception {
		File file = new File(account, path);
		Files.createDirectories(file.getParentFile().toPath());
		byte[] bytes = contents.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		Files.write(file.toPath(), bytes);
		return remote(path, bytes.length, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes)));
	}

	private RemoteFileRecord remote(String path, long size, String sha) {
		return new RemoteFileRecord(path, size, 1000L, "", "Persisted", sha);
	}

	private Result push() {
		return CloudSyncQueue.run(context, Provider.STEAM, Action.PUSH, false, null, null, (percent, text) -> {});
	}

	@Test public void verifiedDuplicateSkipsTransferAndContinuesWithBlocksOnNextFile() throws Exception {
		RemoteFileRecord progress = local(PROGRESS, "{\"total_playtime\":3600}");
		lists.add(List.of());
		lists.add(List.of(profile));
		lists.add(List.of(profile, progress));
		Result result = push();
		assertNull(result.message, result.error);
		assertEquals(List.of(PROFILE, PROGRESS), begins);
		assertEquals(List.of(PROGRESS), transfers);
		assertEquals(List.of(PROGRESS), commits);
		assertEquals(List.of(EResult.OK), batches);
		assertNull(queue.pending(Action.PUSH));
		String saved = new String(Files.readAllBytes(baseline.toPath()), java.nio.charset.StandardCharsets.UTF_8);
		assertEquals(2, new JSONObject(saved).getJSONArray("entries").length());
	}

	@Test public void wrongRemotePathSizeOrDigestCannotAdvanceBaseline() throws Exception {
		long size = profile.getRawFileSize();
		String sha = profile.getSha1();
		for (RemoteFileRecord other : List.of(remote("modded/profile.save", size, sha), remote("%GameInstall%/profile.save", size, sha),
				remote(PROFILE, size + 1, sha), remote(PROFILE, -1, sha), remote(PROFILE, size, ""), remote(PROFILE, size, "0".repeat(40)))) {
			begins.clear(); batches.clear();
			lists.add(List.of());
			lists.add(List.of(other));
			Result result = push();
			assertEquals(result.message, Failure.UNVERIFIED, queue.pending(Action.PUSH));
			assertEquals(List.of(EResult.Fail), batches);
			assertTrue(commits.isEmpty());
			assertFalse(baseline.exists());
			assertEquals(0, queue.lastSuccess(Action.PUSH));
		}
	}

	@Test public void missingDuplicateSurvivesFailedCleanupAndDoesNotReplay() {
		cleanupFailure = true;
		lists.add(List.of());
		lists.add(List.of());
		Result result = push();
		assertTrue(result.error instanceof Sts2SteamCloudSyncManager.UnverifiedUpload);
		assertEquals(List.of(EResult.Fail), batches);
		assertEquals(Failure.UNVERIFIED, queue.pending(Action.PUSH));
		assertFalse(queue.automatic());
	}

	@Test public void verificationDisconnectAfterBeginNeverReplaysCleanExitUpload() {
		lists.add(List.of());
		Result result = CloudSyncQueue.uploads(context, false, (percent, text) -> {}).get(0);
		assertEquals(Failure.NETWORK, Failure.classify(result.error));
		assertEquals(List.of(PROFILE), begins);
		assertEquals(List.of(EResult.Fail), batches);
		assertFalse(queue.automatic());
		assertFalse(baseline.exists());
	}

	@Test public void postBatchMismatchKeepsPreviousAgreementAndPendingUpload() throws Exception {
		lists.add(List.of(profile));
		assertNull(push().error);
		byte[] original = Files.readAllBytes(baseline.toPath());
		RemoteFileRecord updated = local(PROFILE, "{\"last_profile_id\":2}");
		lists.add(List.of(profile));
		lists.add(List.of(updated));
		lists.add(List.of(profile));
		Result result = push();
		assertEquals(List.of(EResult.OK), batches);
		assertEquals(Failure.UNVERIFIED, Failure.classify(result.error));
		assertEquals(Failure.UNVERIFIED, queue.pending(Action.PUSH));
		assertArrayEquals(original, Files.readAllBytes(baseline.toPath()));
	}
}
