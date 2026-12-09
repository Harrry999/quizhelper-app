package com.quizhelper.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Màn hình chính: hiện số Credit, nhập mã Code, xin quyền và bật/tắt bong bóng nổi.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQUEST_NOTIFICATION = 2001
        private const val REQUEST_PROJECTION = 2002
        private const val TOGGLE_REFRESH_DELAY_MS = 700L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var uid: String

    private lateinit var creditText: TextView
    private lateinit var statusText: TextView
    private lateinit var codeInput: EditText
    private lateinit var btnRedeem: Button
    private lateinit var permOverlayText: TextView
    private lateinit var btnPermOverlay: Button
    private lateinit var permNotificationText: TextView
    private lateinit var btnPermNotification: Button
    private lateinit var btnToggleBubble: Button

    private var waitingForNotificationAnswer = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        uid = DeviceIdentity.getUid(this)

        creditText = findViewById(R.id.creditText)
        statusText = findViewById(R.id.statusText)
        codeInput = findViewById(R.id.codeInput)
        btnRedeem = findViewById(R.id.btnRedeem)
        permOverlayText = findViewById(R.id.permOverlayText)
        btnPermOverlay = findViewById(R.id.btnPermOverlay)
        permNotificationText = findViewById(R.id.permNotificationText)
        btnPermNotification = findViewById(R.id.btnPermNotification)
        btnToggleBubble = findViewById(R.id.btnToggleBubble)
        val btnGetCredit: Button = findViewById(R.id.btnGetCredit)
        val btnRefresh: Button = findViewById(R.id.btnRefresh)
        val btnCopyUid: Button = findViewById(R.id.btnCopyUid)
        val uidText: TextView = findViewById(R.id.uidText)

        uidText.text = uid

        btnGetCredit.setOnClickListener { openGetCreditPage() }
        btnRefresh.setOnClickListener { refreshCredits() }
        btnRedeem.setOnClickListener { redeemCode(codeInput.text.toString()) }
        btnCopyUid.setOnClickListener { copyUidToClipboard() }
        btnPermOverlay.setOnClickListener { openOverlaySettings() }
        btnPermNotification.setOnClickListener { requestNotificationPermission() }
        btnToggleBubble.setOnClickListener { toggleBubble() }

        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatus()
        updateToggleButton()
        refreshCredits()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Deep link quizapp://redeem?code=XXXXXXXX
    // ------------------------------------------------------------------
    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null || incoming.action != Intent.ACTION_VIEW) {
            return
        }
        val data: Uri = incoming.data ?: return
        if (data.scheme != AppConfig.DEEP_LINK_SCHEME || data.host != AppConfig.DEEP_LINK_HOST) {
            return
        }
        val code = data.getQueryParameter("code")?.trim()?.uppercase().orEmpty()
        if (code.isEmpty()) {
            return
        }
        codeInput.setText(code)
        redeemCode(code)
    }

    // ------------------------------------------------------------------
    // Credit
    // ------------------------------------------------------------------
    private fun refreshCredits() {
        creditText.text = getString(R.string.credit_loading)
        scope.launch {
            val result = ApiClient.initDevice(uid)
            if (result.ok && result.credits != null) {
                creditText.text = result.credits.toString()
                hideStatus()
            } else {
                creditText.text = getString(R.string.credit_unavailable)
                showStatus(result.message.ifBlank { getString(R.string.error_unknown) }, true)
            }
        }
    }

    private fun redeemCode(rawCode: String) {
        val code = rawCode.trim().uppercase()
        if (!Regex("^[A-Z0-9]{" + AppConfig.CODE_LENGTH + "}$").matches(code)) {
            showStatus(getString(R.string.redeem_bad_code), true)
            return
        }
        btnRedeem.isEnabled = false
        scope.launch {
            val result = ApiClient.redeem(uid, code)
            btnRedeem.isEnabled = true
            if (result.ok) {
                codeInput.setText("")
                if (result.credits != null) {
                    creditText.text = result.credits.toString()
                }
                showStatus(result.message, false)
            } else {
                showStatus(result.message.ifBlank { getString(R.string.error_unknown) }, true)
            }
            Toast.makeText(
                this@MainActivity,
                result.message.ifBlank { getString(R.string.error_unknown) },
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun openGetCreditPage() {
        val address = Uri.parse(AppConfig.GET_CREDIT_URL_PREFIX + uid)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, address))
        } catch (error: ActivityNotFoundException) {
            Toast.makeText(this, R.string.error_no_browser, Toast.LENGTH_LONG).show()
        }
    }

    private fun copyUidToClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("QuizHelper uid", uid))
        Toast.makeText(this, R.string.uid_copied, Toast.LENGTH_SHORT).show()
    }

    private fun showStatus(message: String, isError: Boolean) {
        statusText.text = message
        statusText.setTextColor(getColor(if (isError) R.color.rose else R.color.mint))
        statusText.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        statusText.visibility = View.GONE
    }

    // ------------------------------------------------------------------
    // Quyền: hiển thị trên ứng dụng khác, thông báo, ghi màn hình
    // ------------------------------------------------------------------
    private fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(this)

    private fun needsNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    private fun hasNotificationPermission(): Boolean {
        if (!needsNotificationPermission()) {
            return true
        }
        return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(intent)
        } catch (error: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun requestNotificationPermission() {
        if (!needsNotificationPermission() || hasNotificationPermission()) {
            updatePermissionStatus()
            return
        }
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATION)
    }

    private fun updatePermissionStatus() {
        val overlayGranted = hasOverlayPermission()
        permOverlayText.text = getString(R.string.perm_overlay_label) + ": " +
            getString(if (overlayGranted) R.string.perm_granted else R.string.perm_not_granted)
        permOverlayText.setTextColor(getColor(if (overlayGranted) R.color.mint else R.color.rose))
        btnPermOverlay.visibility = if (overlayGranted) View.GONE else View.VISIBLE

        if (!needsNotificationPermission()) {
            permNotificationText.text = getString(R.string.perm_notification_label) + ": " +
                getString(R.string.perm_not_needed)
            permNotificationText.setTextColor(getColor(R.color.mint))
            btnPermNotification.visibility = View.GONE
        } else {
            val notificationGranted = hasNotificationPermission()
            permNotificationText.text = getString(R.string.perm_notification_label) + ": " +
                getString(if (notificationGranted) R.string.perm_granted else R.string.perm_not_granted)
            permNotificationText.setTextColor(
                getColor(if (notificationGranted) R.color.mint else R.color.rose)
            )
            btnPermNotification.visibility = if (notificationGranted) View.GONE else View.VISIBLE
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NOTIFICATION) {
            return
        }
        updatePermissionStatus()
        if (waitingForNotificationAnswer) {
            waitingForNotificationAnswer = false
            if (!hasNotificationPermission()) {
                Toast.makeText(this, R.string.error_notification_denied, Toast.LENGTH_LONG).show()
            }
            requestScreenCapture()
        }
    }

    // ------------------------------------------------------------------
    // Bật / tắt bong bóng nổi
    // ------------------------------------------------------------------
    private fun updateToggleButton() {
        if (FloatingService.isRunning) {
            btnToggleBubble.setText(R.string.stop_bubble)
            btnToggleBubble.setBackgroundResource(R.drawable.bg_button_danger)
        } else {
            btnToggleBubble.setText(R.string.start_bubble)
            btnToggleBubble.setBackgroundResource(R.drawable.bg_button_primary)
        }
    }

    private fun toggleBubble() {
        if (FloatingService.isRunning) {
            stopService(Intent(this, FloatingService::class.java))
            handler.postDelayed({ updateToggleButton() }, TOGGLE_REFRESH_DELAY_MS)
            return
        }
        if (!hasOverlayPermission()) {
            Toast.makeText(this, R.string.error_overlay_needed, Toast.LENGTH_LONG).show()
            openOverlaySettings()
            return
        }
        if (needsNotificationPermission() && !hasNotificationPermission()) {
            waitingForNotificationAnswer = true
            requestNotificationPermission()
            return
        }
        requestScreenCapture()
    }

    @Suppress("DEPRECATION")
    private fun requestScreenCapture() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Android 14 trở lên cho phép người dùng chọn "chia sẻ một ứng dụng", khi đó các ứng dụng
        // khác bị chụp ra màu đen. Ép chụp toàn màn hình để tránh lỗi này.
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(captureIntent, REQUEST_PROJECTION)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PROJECTION) {
            return
        }
        if (resultCode == RESULT_OK && data != null) {
            startFloatingService(resultCode, data)
        } else {
            Toast.makeText(this, R.string.error_projection_denied, Toast.LENGTH_LONG).show()
        }
    }

    private fun startFloatingService(resultCode: Int, data: Intent) {
        val serviceIntent = Intent(this, FloatingService::class.java)
        serviceIntent.action = FloatingService.ACTION_START
        serviceIntent.putExtra(FloatingService.EXTRA_RESULT_CODE, resultCode)
        serviceIntent.putExtra(FloatingService.EXTRA_RESULT_DATA, data)
        try {
            startForegroundService(serviceIntent)
        } catch (error: RuntimeException) {
            Toast.makeText(
                this,
                getString(R.string.error_start_failed, error.message ?: error.javaClass.simpleName),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        handler.postDelayed({ updateToggleButton() }, TOGGLE_REFRESH_DELAY_MS)
        moveTaskToBack(true)
    }
}
