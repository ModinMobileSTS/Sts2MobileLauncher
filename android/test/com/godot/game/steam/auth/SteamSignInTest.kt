package com.godot.game.steam.auth

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.godot.game.AndroidLinuxTestShadow
import com.godot.game.R
import com.godot.game.SteamAccountActivity
import com.godot.game.steam.auth.SteamAuthForegroundService.Stage
import com.godot.game.steam.core.SteamSettings
import com.google.protobuf.ByteString
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import top.apricityx.workshop.steam.proto.CAuthentication_BeginAuthSessionViaQR_Response
import top.apricityx.workshop.steam.proto.CAuthentication_PollAuthSessionStatus_Response
import top.apricityx.workshop.steam.protocol.SteamGuardChallengeType.*
import top.apricityx.workshop.steam.protocol.SteamServiceMethodException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w360dp-h640dp-mdpi",
    shadows = [AndroidLinuxTestShadow::class, SteamAuthPreferencesShadow::class],
    instrumentedPackages = ["com.godot.game.steam.auth"])
@LooperMode(LooperMode.Mode.PAUSED)
class SteamSignInTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var fixture: SteamAuthTestFixture
    private val binder get() = fixture.binder
    private val state get() = binder.getSnapshot()

    @Before fun setUp() {
        SteamAuthStore.clear(app)
        SteamSettings.markAccountSafetyNoticeSeen(app)
        fixture = SteamAuthTestFixture()
    }

    @After fun tearDown() {
        fixture.close()
        SteamAuthStore.clear(app)
    }

    @Test fun lostBeginResponseIsNotReplayedOrIncludedInDiagnostics() {
        fixture.intercept = { if (it == BEGIN) throw IOException("private steamId=9876543210 token=secret") else null }
        binder.begin("private-user", "private-password")
        fixture.drain()
        assertEquals(Stage.FAILED, state.stage)
        assertEquals(app.getString(R.string.steam_signin_uncertain), state.message)
        assertEquals(1, fixture.calls.count { it == BEGIN })
        assertNull(SteamAuthStore.readPendingAuthTransaction(app))
        val diagnostics = binder.diagnostics()
        assertTrue(diagnostics, diagnostics.contains("phase=BEGIN"))
        assertFalse(diagnostics.contains("private"))
        assertFalse(diagnostics.contains("9876543210"))
        assertFalse(diagnostics.contains("secret"))
        fixture.close()
        fixture = SteamAuthTestFixture()
        assertEquals(diagnostics, binder.diagnostics())
    }

    @Test fun cancellationWhileCreatingSessionStopsWorkBeforeNextLogin() {
        val started = CountDownLatch(1)
        fixture.intercept = {
            if (it == BEGIN) {
                started.countDown()
                awaitCancellation()
            }
            null
        }
        binder.begin("old-user", "secret")
        assertTrue(started.await(5, TimeUnit.SECONDS))
        binder.beginQr()
        binder.cancel()
        fixture.drain()
        assertEquals(Stage.CANCELLED, state.stage)
        assertEquals(1, fixture.calls.count { it.startsWith("Authentication.Begin") })
        assertTrue(fixture.sessions.single().closed)
        fixture.intercept = { null }
        fixture.complete("next-user")
        assertEquals("next-user", SteamAuthStore.readSnapshot(app).accountName)
    }

    @Test fun mobileApprovalCanSwitchToOfferedCodeAndBackWithoutNewBeginOrDeadline() {
        fixture.challengeType = DeviceConfirmation
        fixture.alternatives = listOf(DeviceCode, EmailConfirmation)
        fixture.intercept = { if (it == POLL) pending else null }
        binder.begin("alice", "private-password")
        fixture.drain()
        val id = state.transactionId!!
        val deadline = state.deadlineEpochMillis
        assertEquals(Stage.WAITING_CONFIRMATION, state.stage)
        assertTrue(state.availableChallenges.contains(DeviceCode))
        binder.selectChallenge(id, EmailCode)
        binder.selectChallenge("stale", DeviceCode)
        fixture.drain()
        assertEquals(DeviceConfirmation, state.challengeType)
        binder.selectChallenge(id, EmailConfirmation)
        fixture.drain()
        assertEquals(app.getString(R.string.steam_signin_email_confirmation), state.message)
        binder.selectChallenge(id, DeviceCode)
        fixture.drain()
        assertEquals(Stage.WAITING_CODE, state.stage)
        assertEquals(DeviceCode, SteamAuthStore.readPendingAuthTransaction(app)!!.selectedChallengeType)
        fixture.intercept = { if (it == SUBMIT) throw SteamServiceMethodException(it, 88, "secret") else null }
        binder.submitGuardCode(id, DeviceCode, "ABCDE")
        fixture.drain()
        assertTrue(state.previousCodeRejected)
        assertEquals(deadline, state.deadlineEpochMillis)
        assertEquals(id, state.transactionId)
        fixture.intercept = { null }
        binder.selectChallenge(id, DeviceConfirmation)
        fixture.drain()
        assertEquals(Stage.SUCCESS, state.stage)
        assertEquals(1, fixture.calls.count { it == BEGIN })
        assertFalse(binder.diagnostics().contains("ABCDE"))
        assertFalse(binder.diagnostics().contains("alice"))
    }

    @Test fun ambiguousCodeSubmissionPollsOnceInsteadOfSendingTheCodeAgain() {
        val id = fixture.begin().transactionId
        fixture.intercept = { method -> when (method) {
            SUBMIT -> throw IOException("lost after submission")
            POLL -> pending
            else -> null
        } }
        binder.submitGuardCode(id, DeviceCode, "ABCDE")
        fixture.drain()
        assertEquals(listOf(SUBMIT, POLL), fixture.calls.dropWhile { it != SUBMIT })
        assertEquals(Stage.WAITING_CODE, state.stage)
        assertEquals(id, state.transactionId)
        fixture.intercept = { null }
        binder.submitGuardCode(id, DeviceCode, "ZYXWV")
        fixture.drain()
        assertEquals(Stage.SUCCESS, state.stage)
        assertEquals(1, fixture.calls.count { it == BEGIN })
    }

    @Test fun rejectedPollHasSafeGuidanceAndLeavesPreviousLoginIntact() {
        fixture.complete("original")
        fixture.challengeType = DeviceConfirmation
        fixture.intercept = { if (it == POLL) throw SteamServiceMethodException(it, 9, "secret") else null }
        binder.begin("replacement", "secret")
        fixture.drain()
        assertEquals(Stage.FAILED, state.stage)
        assertEquals(app.getString(R.string.steam_signin_not_accepted), state.message)
        assertTrue(binder.diagnostics().contains("EResult=9"))
        assertFalse(binder.diagnostics().contains("secret"))
        assertEquals("original", SteamAuthStore.readSnapshot(app).accountName)
        assertNull(SteamAuthStore.readPendingAuthTransaction(app))
    }

    @Test fun qrRotationSurvivesServiceRestartWithoutIssuingAnotherChallenge() {
        fixture.intercept = { method -> when (method) {
            QR -> CAuthentication_BeginAuthSessionViaQR_Response.newBuilder().setClientId(11L)
                .setRequestId(ByteString.copyFromUtf8("private-routing")).setInterval(30f)
                .setChallengeUrl("https://s.team/q/1/11").build()
            POLL -> pending.toBuilder().setNewClientId(77L).setNewChallengeUrl("https://s.team/q/1/77").build()
            else -> error("Unexpected $method")
        } }
        binder.beginQr()
        fixture.drain()
        assertEquals(Stage.WAITING_CONFIRMATION, state.stage)
        assertEquals("https://s.team/q/1/77", state.qrChallengeUrl)
        assertFalse(binder.diagnostics().contains("s.team"))
        assertFalse(binder.diagnostics().contains(state.transactionId!!))
        assertEquals(77L, SteamAuthStore.readPendingAuthTransaction(app)!!.effectiveClientId)
        fixture.close()
        fixture = SteamAuthTestFixture()
        val id = "76561198000000001"
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"sub\":\"$id\"}".toByteArray())
        fixture.intercept = { method ->
            check(method == POLL)
            pending.toBuilder().setAccountName("qr-user").setRefreshToken("e30.$payload.c2ln").build()
        }
        fixture.resume()
        assertEquals(Stage.SUCCESS, state.stage)
        assertEquals("qr-user", SteamAuthStore.readSnapshot(app).accountName)
        assertEquals(id, SteamAuthStore.readSnapshot(app).steamId64)
        assertNull(SteamAuthStore.readPendingAuthTransaction(app))
        assertNull(state.qrChallengeUrl)
        assertFalse(binder.diagnostics().contains(payload))
    }

    @Test fun downloadAfterLoginRequiresAnotherTapEvenWhenApprovalArrivesInBackground() {
        val main = shadowOf(Looper.getMainLooper())
        shadowOf(app).setComponentNameAndServiceForBindService(ComponentName(app, SteamAuthForegroundService::class.java), binder)
        Robolectric.buildActivity(SteamAccountActivity::class.java).use { controller ->
            val activity = controller.get()
            activity.setTheme(R.style.Theme_Sts2ExtraSettings)
            controller.setup()
            main.idle()
            val root = activity.window.decorView
            val download = texts(root).first { it.isShown && it.text == activity.getString(R.string.steam_payload_download_button) }
            download.performClick()
            main.idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            val inputs = texts(dialog.window!!.decorView).filterIsInstance<EditText>().toList()
            inputs[0].setText("synthetic")
            inputs[1].setText("private-password")
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            fixture.drain()
            assertTrue(inputs[1].text.isEmpty())
            assertEquals(Stage.WAITING_CODE, state.stage)
            controller.pause().stop()
            binder.submitGuardCode(state.transactionId!!, DeviceCode, "12345")
            fixture.drain()
            controller.restart().start().resume().visible()
            main.idle()
            val next = activity.getString(R.string.steam_signin_continue, "public")
            assertTrue(texts(root).any { it.text == next && it.isShown && it.isEnabled })
            assertTrue(download.isShown && download.isEnabled)
        }
    }

    @Test fun signInEntryAndMobileConfirmationRemainActionableAfterBackgrounding() {
        val main = shadowOf(Looper.getMainLooper())
        val component = ComponentName(app, SteamAuthForegroundService::class.java)
        shadowOf(app).setComponentNameAndServiceForBindService(component, binder)
        val intent = Intent(app, SteamAccountActivity::class.java).putExtra(SteamAccountActivity.EXTRA_ACCOUNT_IF_NEEDED, true)
        Robolectric.buildActivity(SteamAccountActivity::class.java, intent).use { controller ->
            val activity = controller.get()
            activity.setTheme(R.style.Theme_Sts2ExtraSettings)
            controller.setup()
            main.idle()
            val root = activity.window.decorView
            fun action(label: Int) = texts(root).firstOrNull { it.isShown && it.text.toString() == activity.getString(label) }
            assertNotNull(action(R.string.steam_signin_password))
            assertNotNull(action(R.string.steam_signin_qr))
            assertNull(action(R.string.steam_verify_login))
            assertNull(action(R.string.steam_logout))
            fixture.challengeType = DeviceConfirmation
            fixture.alternatives = listOf(DeviceCode)
            fixture.intercept = { if (it == POLL) pending else null }
            binder.begin("synthetic", "secret")
            fixture.drain()
            val id = state.transactionId
            assertTrue(action(R.string.steam_guard_confirmation_open_button)!!.performClick())
            assertNotNull(action(R.string.steam_guard_confirmation_open_button))
            controller.pause().stop()
            assertEquals(id, SteamAuthStore.readPendingAuthTransaction(app)!!.transactionId)
            controller.restart().start().resume().visible()
            main.idle()
            assertNotNull(action(R.string.steam_guard_confirmation_open_button))
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertTrue(action(R.string.steam_guard_cancel_login_button)!!.performClick())
            fixture.drain()
            assertTrue(action(R.string.steam_signin_password)!!.isEnabled)
            assertNull(action(R.string.steam_guard_confirmation_open_button))
            assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    @Test fun inaccessibleStorageOffersAccountNavigationWithoutClearingTheLogin() {
        app.getSharedPreferences("sts2_steam_auth", Context.MODE_PRIVATE).edit()
            .putString("account_name", "previous-install").commit()
        SteamAuthPreferencesShadow.setRestoredKeysetMismatch(true)
        try {
            Robolectric.buildActivity(SteamAccountActivity::class.java).use { controller ->
                val activity = controller.get()
                activity.setTheme(R.style.Theme_Sts2ExtraSettings)
                controller.setup()
                val root = activity.window.decorView
                val main = shadowOf(Looper.getMainLooper())
                fun shown(label: Int) = texts(root).first { it.isShown && it.text.toString() == activity.getString(label) }
                fun click(label: Int) {
                    val target = generateSequence<View>(shown(label)) { it.parent as? View }.first { it.isClickable }
                    target.performClick()
                    main.idle()
                }
                fun recovery(accept: Boolean) {
                    val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                    assertTrue(dialog.isShowing)
                    val body = dialog.findViewById<TextView>(android.R.id.message)!!
                    assertEquals(activity.getString(R.string.steam_health_storage_detail), body.text.toString())
                    val open = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                    assertEquals(activity.getString(R.string.steam_health_open_account), open.text.toString())
                    if (accept) open.performClick() else dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
                    main.idle()
                    assertFalse(dialog.isShowing)
                    assertTrue(SteamAuthStore.readSnapshot(app).storageUnavailable)
                    if (accept) {
                        assertTrue((shown(R.string.steam_center_tab_account) as android.widget.Checkable).isChecked)
                        assertTrue(shown(R.string.steam_storage_reset_button).isEnabled)
                        assertFalse(shown(R.string.steam_signin_qr).isEnabled)
                    }
                }
                click(R.string.steam_branch_custom_label)
                click(R.string.steam_custom_mode_manifest)
                recovery(false)
                click(R.string.steam_manifest_refresh)
                recovery(true)
                click(R.string.steam_center_tab_cloud)
                click(R.string.steam_cloud_refresh)
                recovery(true)
                click(R.string.steam_center_tab_download)
                click(R.string.steam_manifest_refresh)
                recovery(true)
                click(R.string.steam_storage_reset_button)
                (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
                main.idle()
                click(R.string.steam_center_tab_download)
                assertTrue(shown(R.string.steam_manifest_list_login_required).isShown)
                assertTrue(SteamAuthStore.readSnapshot(app).needsLogin())
            }
        } finally {
            SteamAuthPreferencesShadow.setRestoredKeysetMismatch(false)
        }
    }

    @Test fun restoredEncryptedStorageCanBeResetFromAccountPage() {
        app.getSharedPreferences("sts2_steam_auth", Context.MODE_PRIVATE).edit()
            .putString("account_name", "old-account").putString("refresh_token", "old-token").commit()
        SteamAuthPreferencesShadow.setRestoredKeysetMismatch(true)
        val intent = Intent(app, SteamAccountActivity::class.java).putExtra(SteamAccountActivity.EXTRA_ACCOUNT_IF_NEEDED, true)
        try {
            Robolectric.buildActivity(SteamAccountActivity::class.java, intent).use { controller ->
                val activity = controller.get()
                activity.setTheme(R.style.Theme_Sts2ExtraSettings)
                controller.setup()
                shadowOf(Looper.getMainLooper()).idle()
                val root = activity.window.decorView
                fun action(label: Int) = texts(root).firstOrNull { it.isShown && it.text.toString() == activity.getString(label) }
                assertTrue(SteamAuthStore.readSnapshot(app).storageUnavailable)
                // A login-required entry must land on the account page even while storage is unreadable.
                assertNotNull(action(R.string.steam_health_storage))
                assertFalse(action(R.string.steam_signin_qr)!!.isEnabled)
                assertNull(action(R.string.steam_logout))
                val reset = action(R.string.steam_storage_reset_button)
                assertNotNull(reset)
                reset!!.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                val recovered = SteamAuthStore.readSnapshot(app)
                assertFalse(recovered.storageUnavailable)
                assertTrue(recovered.needsLogin())
                assertNull(SteamAuthStore.readAuthMaterial(app))
                assertNull(action(R.string.steam_storage_reset_button))
                assertTrue(action(R.string.steam_signin_qr)!!.isEnabled)
                assertTrue(action(R.string.steam_signin_password)!!.isEnabled)
            }
        } finally {
            SteamAuthPreferencesShadow.setRestoredKeysetMismatch(false)
        }
    }

    private fun texts(root: View): Sequence<TextView> = sequence {
        if (root is TextView) yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(texts(root.getChildAt(index)))
    }

    private companion object {
        const val BEGIN = "Authentication.BeginAuthSessionViaCredentials#1"
        const val QR = "Authentication.BeginAuthSessionViaQR#1"
        const val SUBMIT = "Authentication.UpdateAuthSessionWithSteamGuardCode#1"
        const val POLL = "Authentication.PollAuthSessionStatus#1"
        val pending = CAuthentication_PollAuthSessionStatus_Response.getDefaultInstance()
    }
}
