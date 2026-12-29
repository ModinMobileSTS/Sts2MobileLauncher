package com.godot.game

import android.app.Application
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.godot.game.steam.auth.SteamAuthForegroundService.Snapshot
import com.godot.game.steam.auth.SteamAuthForegroundService.Stage
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import top.apricityx.workshop.steam.protocol.SteamGuardChallengeType as Challenge

@RunWith(RobolectricTestRunner::class)
@Config(
    manifest = Config.NONE, sdk = [35], application = Application::class,
    shadows = [AndroidLinuxTestShadow::class], instrumentedPackages = ["com.godot.game"],
)
@LooperMode(LooperMode.Mode.PAUSED)
class SteamAuthPanelTest : SteamAuthPanel.Actions {
    private lateinit var activity: SteamAccountActivity
    private lateinit var host: FrameLayout
    private lateinit var panel: SteamAuthPanel
    private val events = mutableListOf<String>()
    private var selected: Pair<String, Challenge>? = null
    private var submitted: Triple<String, Challenge, String>? = null
    private var revision = 0L

    @Before fun mountPanel() {
        // Attach real Material views without starting the account page's workers or service.
        val controller = Robolectric.buildActivity(SteamAccountActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.Theme_Sts2ExtraSettings)
        host = FrameLayout(activity)
        panel = SteamAuthPanel(activity, this)
        host.addView(panel.view)
        activity.setContentView(host)
        controller.visible()
    }

    @After fun detachWindow() {
        activity.windowManager.removeViewImmediate(activity.window.decorView)
    }

    @Test fun guardDraftSurvivesRepublishButNotSubmissionOrTransactionChange() {
        show(Stage.WAITING_CODE, Challenge.DeviceCode)
        val code = visible<TextInputEditText>().single()
        val field = visible<TextInputLayout>().single()
        assertFalse(code.isSaveEnabled)
        assertFalse(code.isSaveFromParentEnabled)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, code.importantForAutofill)
        assertTrue(code.requestFocus())
        code.setText("ab")
        show(Stage.WAITING_CODE, Challenge.DeviceCode)
        assertTrue(code.isFocused && code.text.toString() == "ab")
        click(R.string.steam_panel_submit)
        assertNotNull(field.error)
        assertNull(submitted)
        code.setText("ab!23")
        click(R.string.steam_panel_submit)
        assertNull(submitted)
        code.setText(" ab123 ")
        code.onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertTrue(submitted == Triple("first", Challenge.DeviceCode, "AB123"))
        assertTrue(code.text.isNullOrEmpty())
        assertNull(field.error)

        show(Stage.SUBMITTING_CODE, Challenge.DeviceCode)
        assertTrue(visible<TextInputEditText>().none())
        val rejected = activity.getString(R.string.steam_guard_device_code_retry)
        show(Stage.WAITING_CODE, Challenge.DeviceCode, rejected = true, message = rejected)
        assertTrue(hasText(rejected))
        code.setText("xy")
        show(Stage.WAITING_CODE, Challenge.DeviceCode, rejected = true, message = rejected)
        assertTrue(code.text.toString() == "xy")
        show(Stage.WAITING_CODE, Challenge.DeviceCode, transaction = "next", rejected = true)
        assertTrue(code.text.isNullOrEmpty())
        code.setText("xy")
        host.removeView(panel.view)
        assertTrue(code.text.isNullOrEmpty())
    }

    @Test fun switchOnlyBetweenOfferedMethodsAndNeverOpenSteamForEmail() {
        val options = listOf(Challenge.DeviceConfirmation, Challenge.EmailCode, Challenge.EmailConfirmation, Challenge.Unknown)
        show(Stage.WAITING_CONFIRMATION, Challenge.DeviceConfirmation, choices = options)
        click(R.string.steam_guard_confirmation_open_button)
        assertTrue(panel.view.isShown)
        assertFalse(hasButton(R.string.steam_panel_switch_device_confirmation))
        assertFalse(hasButton(R.string.steam_panel_switch_device_code))
        click(R.string.steam_panel_switch_email_code)
        assertTrue(selected == ("first" to Challenge.EmailCode))
        show(Stage.WAITING_CODE, Challenge.EmailCode, choices = options)
        val code = visible<TextInputEditText>().single()
        code.setText("xyz")
        click(R.string.steam_panel_switch_email_confirmation)
        assertTrue(code.text.isNullOrEmpty())
        assertTrue(selected == ("first" to Challenge.EmailConfirmation))
        show(Stage.WAITING_CONFIRMATION, Challenge.EmailConfirmation, choices = options)
        assertFalse(hasButton(R.string.steam_guard_confirmation_open_button))
        assertTrue(hasText(activity.getString(R.string.steam_panel_email_title)))
        assertTrue(hasButton(R.string.steam_panel_switch_device_confirmation))
        assertFalse(hasButton(R.string.steam_panel_switch_email_confirmation))
        click(R.string.steam_guard_cancel_login_button)
        assertEquals(listOf("open", "cancel"), events)
    }

    @Test fun localQrRotatesOnlyWhenChangedAndLeavesNoStaleImageOrLink() {
        val first = "https://s.team/q/1/101"
        val next = "https://s.team/q/1/102"
        show(Stage.WAITING_CONFIRMATION, url = first)
        val qr = visible<ImageView>().single { it.drawable is BitmapDrawable }
        val initial = qr.drawable
        assertTrue(decode(qr) == first)
        assertFalse(hasButton(R.string.steam_guard_confirmation_open_button))
        show(Stage.WAITING_CONFIRMATION, url = first)
        assertSame(initial, qr.drawable)
        show(Stage.WAITING_CONFIRMATION, url = next)
        assertTrue(decode(qr) == next)
        assertTrue(visible<TextView>().none { it.text.contains(next) })
        assertFalse(qr.contentDescription.toString().contains(next))
        show(Stage.RECONNECTING, url = next)
        assertNull(qr.drawable)
        show(Stage.WAITING_CONFIRMATION, url = next)
        assertTrue(decode(qr) == next)
        show(Stage.WAITING_CONFIRMATION)
        assertNull(qr.drawable)
        assertTrue(hasText(activity.getString(R.string.steam_panel_qr_unavailable)))
        assertTrue(hasButton(R.string.steam_guard_cancel_login_button))
        show(Stage.WAITING_CONFIRMATION, url = next)
        panel.clear()
        assertNull(qr.drawable)
        assertFalse(panel.view.isShown)
    }

    @Test fun countdownExpiresThePromptAndTerminalFailurePersistsUntilReplaced() {
        // The panel runs on Robolectric's paused clock, while the test class is not instrumented.
        show(Stage.WAITING_CODE, Challenge.EmailCode, deadline = org.robolectric.shadows.ShadowSystem.currentTimeMillis() + 2000L)
        val code = visible<TextInputEditText>().single()
        code.setText("abc")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(visible<TextView>().map { it.text }.toList().toString(), hasText(activity.getString(R.string.steam_panel_time_left, 0, 1)))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(code.isShown)
        assertTrue(code.text.isNullOrEmpty())
        for (stage in listOf(Stage.EXPIRED, Stage.NEEDS_CREDENTIALS, Stage.FAILED)) {
            show(stage, message = "Sign in again")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            assertTrue(hasText("Sign in again"))
            assertFalse(hasButton(R.string.steam_guard_cancel_login_button))
            assertTrue(hasButton(R.string.steam_panel_retry))
        }
        click(R.string.steam_auth_copy_diagnostics)
        click(R.string.steam_panel_retry)
        assertEquals(listOf("copy", "retry"), events)
        for (stage in listOf(Stage.SUCCESS, Stage.CANCELLED, Stage.IDLE)) {
            show(Stage.STARTING)
            assertTrue(panel.view.isShown)
            show(stage)
            assertFalse(panel.view.isShown)
        }
    }

    private fun show(
        stage: Stage, type: Challenge? = null, choices: List<Challenge> = emptyList(),
        url: String? = null, rejected: Boolean = false, transaction: String = "first",
        message: String = "Checking sign-in", deadline: Long = 0,
    ) {
        panel.render(Snapshot(++revision, stage, transaction, type, null, deadline, message, rejected, choices, url))
    }

    private fun decode(qr: ImageView): String {
        val bitmap = (qr.drawable as BitmapDrawable).bitmap
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        val image = BinaryBitmap(HybridBinarizer(source))
        return QRCodeReader().decode(image, mapOf(DecodeHintType.PURE_BARCODE to true)).text
    }

    private fun views(root: View): Sequence<View> = sequence {
        if (root.visibility != View.VISIBLE) return@sequence
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
    }

    private inline fun <reified T : View> visible() = views(panel.view).filterIsInstance<T>()
    private fun hasText(value: String) = visible<TextView>().any { it.text.toString() == value }
    private fun hasButton(label: Int) = visible<MaterialButton>().any { it.text.toString() == activity.getString(label) }
    private fun click(label: Int) {
        visible<MaterialButton>().single { it.text.toString() == activity.getString(label) }.performClick()
    }

    override fun openSteam() { events.add("open") }
    override fun cancel() { events.add("cancel") }
    override fun retry() { events.add("retry") }
    override fun copyDiagnostics() { events.add("copy") }
    override fun select(transactionId: String, type: Challenge) { selected = transactionId to type }
    override fun submit(transactionId: String, type: Challenge, code: String) { submitted = Triple(transactionId, type, code) }
}
