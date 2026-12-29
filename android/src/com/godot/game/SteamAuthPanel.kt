package com.godot.game

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import com.godot.game.ExtraSettingsUi as Ui
import com.godot.game.steam.auth.SteamAuthForegroundService.Snapshot
import com.godot.game.steam.auth.SteamAuthForegroundService.Stage
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.zxing.BarcodeFormat
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter
import top.apricityx.workshop.steam.protocol.SteamGuardChallengeType as Challenge

/** The service owns the transaction. This view only retains the current prompt while visible. */
class SteamAuthPanel(private val activity: SteamAccountActivity, private val actions: Actions) {
    interface Actions {
        fun openSteam()
        fun cancel()
        fun retry()
        fun copyDiagnostics()
        fun select(transactionId: String, type: Challenge)
        fun submit(transactionId: String, type: Challenge, code: String)
    }

    private val card = Ui.card(activity)
    val view: View get() = card
    private val title = Ui.sectionTitle(activity, R.string.steam_guard_title)
    private val countdown = Ui.label(activity, R.string.steam_guard_title)
    private val message = Ui.body(activity, "")
    private val controls = Ui.vertical(activity)
    private val qr = ImageView(activity)
    private val field = TextInputLayout(activity)
    private val code = TextInputEditText(field.context)
    private val submit = Ui.filledButton(activity, R.string.steam_panel_submit, R.drawable.ic_check_circle_24)
    private val open = Ui.filledButton(activity, R.string.steam_guard_confirmation_open_button, R.drawable.ic_open_in_new_24)
    private val retry = Ui.filledButton(activity, R.string.steam_panel_retry, R.drawable.ic_ms_refresh_24)
    private val cancel = Ui.textButton(activity, activity.getString(R.string.steam_guard_cancel_login_button), 0)
    private val diagnostics = Ui.textButton(activity, activity.getString(R.string.steam_auth_copy_diagnostics), R.drawable.ic_content_copy_24)
    private val alternatives = Ui.vertical(activity)
    private var current: Snapshot? = null
    private val tick = Runnable { updateCountdown() }

    init {
        card.visibility = View.GONE
        card.isSaveFromParentEnabled = false
        if (Build.VERSION.SDK_INT >= 26) card.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 29) card.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = updateCountdown()
            override fun onViewDetachedFromWindow(v: View) = clear()
        })

        val row = Ui.responsiveRow(activity)
        Ui.cardContent(activity, card).addView(row, MATCH_PARENT, WRAP_CONTENT)
        val status = Ui.vertical(activity)
        row.addView(status, Ui.responsiveItemParams(activity, 0))
        row.addView(controls, Ui.responsiveItemParams(activity, 1))
        val header = Ui.horizontal(activity)
        header.addView(Ui.iconCircle(activity, R.drawable.ic_steam_24, Ui.COLOR_PRIMARY_CONTAINER, Ui.COLOR_ON_PRIMARY_CONTAINER))
        val labels = Ui.vertical(activity)
        labels.addView(title)
        labels.addView(countdown)
        header.addView(labels, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = Ui.dp(activity, 12f) })
        status.addView(header)
        message.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        Ui.addSmallSpacing(status, message)

        qr.contentDescription = activity.getString(R.string.steam_panel_qr_title)
        qr.isSaveEnabled = false
        if (Build.VERSION.SDK_INT >= 29) qr.isForceDarkAllowed = false
        controls.addView(qr, MATCH_PARENT, Ui.dp(activity, 212f))
        configureCodeField()
        controls.addView(field, MATCH_PARENT, WRAP_CONTENT)
        addAction(submit) { submitCode() }
        addAction(open) { actions.openSteam() }
        addAction(retry) { actions.retry() }
        controls.addView(alternatives, MATCH_PARENT, WRAP_CONTENT)
        addAction(cancel) {
            clearCode()
            actions.cancel()
        }
        cancel.setTextColor(Ui.COLOR_ERROR)
        addAction(diagnostics) { actions.copyDiagnostics() }
    }

    private fun addAction(button: MaterialButton, parent: LinearLayout = controls, onClick: () -> Unit) {
        button.setSingleLine(false)
        button.maxLines = Int.MAX_VALUE
        button.ellipsize = null
        button.minHeight = Ui.dp(activity, 48f)
        button.setOnClickListener { if (it.isShown) onClick() }
        Ui.addSmallSpacing(parent, button)
    }

    private fun configureCodeField() {
        field.hint = activity.getString(R.string.steam_guard_code_hint)
        field.boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        field.boxBackgroundColor = Ui.COLOR_SURFACE
        code.setSingleLine(true)
        code.setTextColor(Ui.COLOR_ON_SURFACE)
        code.isSaveEnabled = false
        code.isSaveFromParentEnabled = false
        if (Build.VERSION.SDK_INT >= 26) code.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        code.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        code.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        code.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (field.error != null) field.error = null
            }
        })
        code.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            submitCode()
            true
        }
        field.addView(code, MATCH_PARENT, WRAP_CONTENT)
    }

    fun render(snapshot: Snapshot) {
        val stage = snapshot.stage
        if (stage == Stage.IDLE || stage == Stage.SUCCESS || stage == Stage.CANCELLED) {
            clear()
            return
        }
        val previous = current
        current = snapshot
        val challenge = snapshot.challengeType
        val enteringCode = stage == Stage.WAITING_CODE
        val confirming = stage == Stage.WAITING_CONFIRMATION
        val usingQr = confirming && challenge == null
        val failed = !snapshot.isActive
        if (previous?.stage == Stage.WAITING_CODE && (!enteringCode || previous.transactionId != snapshot.transactionId ||
            previous.challengeType != challenge || previous.previousCodeRejected != snapshot.previousCodeRejected)) {
            clearCode()
        }
        field.visible(enteringCode)
        submit.visible(enteringCode)
        open.visible(confirming && challenge == Challenge.DeviceConfirmation)
        retry.visible(failed)
        cancel.visible(!failed)
        showAlternatives(if (enteringCode || confirming && !usingQr) snapshot else null)

        // The protocol validates the Steam URL. Never put it in a label, view tag or diagnostic.
        val url = if (usingQr) snapshot.qrChallengeUrl?.takeIf { it.isNotBlank() } else null
        if (url == null) {
            qr.setImageDrawable(null)
        } else if (previous?.stage != stage || previous.qrChallengeUrl != url) {
            qr.setImageDrawable(encodeQr(url))
        }
        qr.visible(qr.drawable != null)
        val unavailable = usingQr && qr.drawable == null
        diagnostics.visible(failed || unavailable || stage == Stage.RECONNECTING)
        card.strokeColor = if (failed || unavailable) Ui.COLOR_ERROR else Ui.COLOR_PRIMARY
        title.setText(when {
            usingQr -> R.string.steam_panel_qr_title
            confirming && challenge == Challenge.DeviceConfirmation -> R.string.steam_guard_confirmation_title
            confirming && challenge == Challenge.EmailConfirmation -> R.string.steam_panel_email_title
            enteringCode -> R.string.steam_guard_title
            else -> R.string.steam_auth_notification_channel
        })
        message.setTextColor(when {
            failed || unavailable -> Ui.COLOR_ERROR
            snapshot.previousCodeRejected || stage == Stage.RECONNECTING -> Ui.COLOR_WARNING
            else -> Ui.COLOR_ON_SURFACE_VARIANT
        })
        val prompt = if (unavailable) activity.getString(R.string.steam_panel_qr_unavailable) else snapshot.message
        if (message.text != prompt) message.text = prompt
        card.visibility = View.VISIBLE
        updateCountdown()
    }

    private fun showAlternatives(snapshot: Snapshot?) {
        val choices = snapshot?.availableChallenges.orEmpty()
        if (snapshot?.transactionId == null || choices.isEmpty()) {
            alternatives.visibility = View.GONE
            return
        }
        if (alternatives.childCount == 0) {
            addAlternative(Challenge.DeviceConfirmation, R.string.steam_panel_switch_device_confirmation)
            addAlternative(Challenge.DeviceCode, R.string.steam_panel_switch_device_code)
            addAlternative(Challenge.EmailCode, R.string.steam_panel_switch_email_code)
            addAlternative(Challenge.EmailConfirmation, R.string.steam_panel_switch_email_confirmation)
        }
        for (i in 0 until alternatives.childCount) {
            val button = alternatives.getChildAt(i)
            val type = button.tag as Challenge
            button.visible(type != snapshot.challengeType && type in choices)
        }
        alternatives.visibility = View.VISIBLE
    }

    private fun addAlternative(type: Challenge, label: Int) {
        val button = Ui.outlineButton(activity, label, 0)
        button.tag = type
        addAction(button, alternatives) {
            val id = current?.transactionId ?: return@addAction
            clearCode()
            actions.select(id, type)
        }
    }

    private fun submitCode() {
        val snapshot = current ?: return
        if (snapshot.stage != Stage.WAITING_CODE) return
        val id = snapshot.transactionId ?: return
        val type = snapshot.challengeType ?: return
        val value = code.text?.trim() ?: ""
        if (value.length != 5 || value.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' }) {
            field.error = activity.getString(R.string.steam_panel_invalid_code)
            code.requestFocus()
            return
        }
        val normalized = value.toString().uppercase()
        clearCode()
        actions.submit(id, type, normalized)
    }

    private fun updateCountdown() {
        card.removeCallbacks(tick)
        val snapshot = current ?: return
        val timed = snapshot.isActive && snapshot.deadlineEpochMillis > 0
        countdown.visible(timed)
        if (!timed) return
        val remaining = snapshot.deadlineEpochMillis - System.currentTimeMillis()
        if (remaining <= 0) {
            // Invalidate the prompt immediately; the service publishes the terminal result.
            current = null
            clearCode()
            qr.setImageDrawable(null)
            qr.visibility = View.GONE
            field.visibility = View.GONE
            submit.visibility = View.GONE
            open.visibility = View.GONE
            alternatives.visibility = View.GONE
            countdown.visibility = View.GONE
            message.setText(R.string.steam_error_timeout)
            return
        }
        val seconds = (remaining - 1) / 1000 + 1
        countdown.text = activity.getString(R.string.steam_panel_time_left, seconds / 60, seconds % 60)
        countdown.setTextColor(if (seconds <= 30) Ui.COLOR_WARNING else Ui.COLOR_PRIMARY)
        if (card.isAttachedToWindow) card.postDelayed(tick, (remaining - 1) % 1000 + 1)
    }

    private fun clearCode() {
        if (code.hasFocus()) {
            activity.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(code.windowToken, 0)
            code.clearFocus()
        }
        // Replace the editable (including its undo history), even if the last character was erased.
        code.setText("")
        field.error = null
    }

    fun clear() {
        card.removeCallbacks(tick)
        if (current?.stage == Stage.WAITING_CODE) clearCode()
        current = null
        card.visibility = View.GONE
        qr.setImageDrawable(null)
        message.text = ""
    }

    private fun View.visible(show: Boolean) {
        visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun encodeQr(url: String): BitmapDrawable? {
        val modules = try {
            QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 0, 0)
        } catch (_: WriterException) {
            return null
        }
        // One pixel per module, including the quiet zone. Scale without interpolation on screen.
        val size = modules.width
        val pixels = IntArray(size * size) { if (modules[it % size, it / size]) Color.BLACK else Color.WHITE }
        val bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.RGB_565)
        return BitmapDrawable(activity.resources, bitmap).apply { isFilterBitmap = false }
    }
}
