package com.quizhelper.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Dịch vụ chạy nền giữ bong bóng nổi và phiên ghi màn hình (MediaProjection).
 *
 * Quy trình mỗi lần chạm bong bóng:
 * ẩn bong bóng, chụp 1 khung hình, hiện khung kéo cắt, kiểm tra ảnh đen,
 * thu nhỏ và nén JPEG, gửi /api/solve, hiện popup loading rồi hiện đáp án.
 *
 * MediaProjection, VirtualDisplay và ImageReader được tạo đúng 1 lần khi bật bong bóng
 * và giữ nguyên cho tới khi tắt bong bóng, không stop() sau mỗi lần chụp.
 */
class FloatingService : Service() {

    companion object {
        const val ACTION_START = "com.quizhelper.app.action.START"
        const val ACTION_STOP = "com.quizhelper.app.action.STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "quizhelper_floating"
        private const val NOTIFICATION_ID = 1001
        private const val CAPTURE_SETTLE_DELAY_MS = 250L
        private const val CAPTURE_RETRY_DELAY_MS = 80L
        private const val CAPTURE_MAX_ATTEMPTS = 40
        private const val BLACK_SAMPLE_GRID = 100
        private const val SOLVE_MODE_FAST = "normal"
        private const val SOLVE_MODE_DEEP = "high"

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private data class ScreenSize(val width: Int, val height: Int, val densityDpi: Int)

    private sealed class PreparedImage {
        object BlackImage : PreparedImage()
        class Ready(val jpegBytes: ByteArray) : PreparedImage()
    }

    private class ResultViews(
        val title: TextView,
        val loadingRow: View,
        val loadingText: TextView,
        val scroll: View,
        val text: TextView,
        val creditInfo: TextView,
        val closeButton: Button
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var windowManager: WindowManager
    private lateinit var deviceUid: String

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 0
    private var captureHeight = 0

    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var cropRoot: View? = null
    private var resultRoot: View? = null
    private var resultViews: ResultViews? = null
    private var fullBitmap: Bitmap? = null

    private var isBusy = false
    private var isShuttingDown = false

    // ------------------------------------------------------------------
    // Vòng đời dịch vụ
    // ------------------------------------------------------------------
    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        deviceUid = DeviceIdentity.getUid(this)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }

        // Bắt buộc gọi startForeground trước khi lấy MediaProjection.
        postForegroundNotification()

        if (action != ACTION_START || intent == null) {
            shutdown()
            return START_NOT_STICKY
        }
        if (mediaProjection != null) {
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = readResultData(intent)
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Toast.makeText(this, R.string.error_projection_denied, Toast.LENGTH_LONG).show()
            shutdown()
            return START_NOT_STICKY
        }

        try {
            startProjection(resultCode, resultData)
        } catch (error: Exception) {
            val reason = error.message ?: error.javaClass.simpleName
            Toast.makeText(this, getString(R.string.error_start_failed, reason), Toast.LENGTH_LONG).show()
            shutdown()
            return START_NOT_STICKY
        }

        isRunning = true
        addBubble()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isShuttingDown = true
        isRunning = false
        serviceScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        removeView(bubbleView)
        bubbleView = null
        removeView(cropRoot)
        cropRoot = null
        removeView(resultRoot)
        resultRoot = null
        resultViews = null
        fullBitmap?.recycle()
        fullBitmap = null
        releaseProjection()
        super.onDestroy()
    }

    private fun shutdown() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @Suppress("DEPRECATION")
    private fun readResultData(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    // ------------------------------------------------------------------
    // Thông báo chạy nền (foreground)
    // ------------------------------------------------------------------
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_stat_bubble),
            getString(R.string.notification_stop),
            stopIntent
        ).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bubble)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(openIntent)
            .addAction(stopAction)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun postForegroundNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // ------------------------------------------------------------------
    // MediaProjection + ImageReader: tạo 1 lần, giữ suốt lúc bong bóng bật
    // ------------------------------------------------------------------
    private fun readScreenSize(): ScreenSize {
        val densityDpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            ScreenSize(bounds.width(), bounds.height(), densityDpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            ScreenSize(metrics.widthPixels, metrics.heightPixels, densityDpi)
        }
    }

    private fun startProjection(resultCode: Int, resultData: Intent) {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, resultData)
            ?: throw IllegalStateException("Không lấy được phiên ghi màn hình")

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { handleProjectionStopped() }
            }
        }
        // Android 14 trở lên bắt buộc đăng ký callback trước khi tạo VirtualDisplay.
        projection.registerCallback(callback, mainHandler)
        projectionCallback = callback
        mediaProjection = projection

        val size = readScreenSize()
        captureWidth = size.width
        captureHeight = size.height
        val reader = ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "QuizHelperCapture",
            size.width,
            size.height,
            size.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )
    }

    private fun handleProjectionStopped() {
        if (isShuttingDown) {
            return
        }
        Toast.makeText(this, R.string.error_projection_stopped, Toast.LENGTH_LONG).show()
        shutdown()
    }

    private fun releaseProjection() {
        val projection = mediaProjection
        val callback = projectionCallback
        if (projection != null && callback != null) {
            try {
                projection.unregisterCallback(callback)
            } catch (error: Exception) {
                // Callback đã được gỡ trước đó, không cần xử lý thêm.
            }
        }
        projectionCallback = null
        try {
            virtualDisplay?.release()
        } catch (error: Exception) {
            // VirtualDisplay đã được giải phóng trước đó.
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (error: Exception) {
            // ImageReader đã đóng trước đó.
        }
        imageReader = null
        try {
            projection?.stop()
        } catch (error: Exception) {
            // Phiên ghi màn hình đã dừng trước đó.
        }
        mediaProjection = null
    }

    /** Nếu người dùng xoay màn hình, đổi kích thước VirtualDisplay mà không tạo lại MediaProjection. */
    private fun ensureCaptureSize() {
        val size = readScreenSize()
        if (size.width == captureWidth && size.height == captureHeight) {
            return
        }
        val display = virtualDisplay ?: return
        val oldReader = imageReader
        val newReader = ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 2)
        display.resize(size.width, size.height, size.densityDpi)
        display.surface = newReader.surface
        imageReader = newReader
        captureWidth = size.width
        captureHeight = size.height
        try {
            oldReader?.close()
        } catch (error: Exception) {
            // ImageReader cũ đã đóng.
        }
    }

    /** Bỏ các khung hình cũ còn tồn đọng để khung hình lấy sau đó chắc chắn là mới. */
    private fun drainStaleFrames() {
        val reader = imageReader ?: return
        try {
            while (true) {
                val stale = reader.acquireLatestImage() ?: break
                stale.close()
            }
        } catch (error: IllegalStateException) {
            // Không còn khung hình nào để bỏ.
        }
    }

    private suspend fun captureFrame(): Bitmap? {
        ensureCaptureSize()
        for (attempt in 0 until CAPTURE_MAX_ATTEMPTS) {
            val reader = imageReader ?: return null
            val image: Image? = try {
                reader.acquireLatestImage()
            } catch (error: IllegalStateException) {
                null
            }
            if (image != null) {
                return try {
                    withContext(Dispatchers.Default) { imageToBitmap(image) }
                } finally {
                    image.close()
                }
            }
            delay(CAPTURE_RETRY_DELAY_MS)
        }
        return null
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        val result = if (paddedWidth == image.width) {
            padded
        } else {
            val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
            padded.recycle()
            cropped
        }
        result.setHasAlpha(false)
        return result
    }

    // ------------------------------------------------------------------
    // Bong bóng nổi
    // ------------------------------------------------------------------
    private fun createBubbleParams(): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = (16f * resources.displayMetrics.density).toInt()
        params.y = (220f * resources.displayMetrics.density).toInt()
        return params
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addBubble() {
        if (bubbleView != null) {
            return
        }
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_bubble, null)
        val params = bubbleParams ?: createBubbleParams().also { bubbleParams = it }
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false

        view.setOnTouchListener { touchedView, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = (event.rawX - downRawX).toInt()
                    val deltaY = (event.rawY - downRawY).toInt()
                    if (!dragging && (abs(deltaX) > touchSlop || abs(deltaY) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x = startX + deltaX
                        params.y = startY + deltaY
                        windowManager.updateViewLayout(touchedView, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        touchedView.performClick()
                    }
                    true
                }
                else -> false
            }
        }
        view.setOnClickListener { onBubbleTapped() }

        windowManager.addView(view, params)
        bubbleView = view
    }

    private fun removeBubble() {
        removeView(bubbleView)
        bubbleView = null
    }

    private fun removeView(view: View?) {
        if (view == null) {
            return
        }
        try {
            windowManager.removeView(view)
        } catch (error: IllegalArgumentException) {
            // View đã được gỡ khỏi màn hình trước đó.
        }
    }

    // ------------------------------------------------------------------
    // Chạm bong bóng: ẩn bong bóng, chụp 1 khung hình, hiện khung cắt
    // ------------------------------------------------------------------
    private fun onBubbleTapped() {
        if (isBusy || mediaProjection == null) {
            return
        }
        isBusy = true
        drainStaleFrames()
        removeBubble()
        serviceScope.launch {
            delay(CAPTURE_SETTLE_DELAY_MS)
            val bitmap = captureFrame()
            if (bitmap == null) {
                showResultMessage(getString(R.string.error_capture_failed))
            } else if (isMostlyBlack(bitmap)) {
                // Cả màn hình đen: báo ngay thay vì để người dùng khoanh vùng trên ảnh đen.
                bitmap.recycle()
                showResultMessage(getString(R.string.error_black_screen))
            } else {
                showCropOverlay(bitmap)
            }
        }
    }

    private fun createFullScreenParams(): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return params
    }

    private fun showCropOverlay(bitmap: Bitmap) {
        fullBitmap = bitmap
        val root = LayoutInflater.from(this).inflate(R.layout.overlay_crop, null)
        val cropView = root.findViewById<CropOverlayView>(R.id.cropView)
        val cancelButton = root.findViewById<Button>(R.id.btnCropCancel)
        val fastButton = root.findViewById<Button>(R.id.btnCropSolveFast)
        val deepButton = root.findViewById<Button>(R.id.btnCropSolveDeep)

        cropView.setBitmap(bitmap)
        fastButton.isEnabled = false
        fastButton.alpha = 0.4f
        deepButton.isEnabled = false
        deepButton.alpha = 0.4f
        cropView.onSelectionChanged = { hasSelection ->
            fastButton.isEnabled = hasSelection
            fastButton.alpha = if (hasSelection) 1f else 0.4f
            deepButton.isEnabled = hasSelection
            deepButton.alpha = if (hasSelection) 1f else 0.4f
        }
        cancelButton.setOnClickListener {
            closeCropOverlay()
            fullBitmap?.recycle()
            fullBitmap = null
            isBusy = false
            addBubble()
        }
        fastButton.setOnClickListener {
            val selectedRect = cropView.getSelectionInBitmapPixels()
            if (selectedRect != null) {
                onCropConfirmed(selectedRect, SOLVE_MODE_FAST)
            }
        }
        deepButton.setOnClickListener {
            val selectedRect = cropView.getSelectionInBitmapPixels()
            if (selectedRect != null) {
                onCropConfirmed(selectedRect, SOLVE_MODE_DEEP)
            }
        }

        windowManager.addView(root, createFullScreenParams())
        cropRoot = root
    }

    private fun closeCropOverlay() {
        removeView(cropRoot)
        cropRoot = null
    }

    // ------------------------------------------------------------------
    // Cắt ảnh, kiểm tra ảnh đen, thu nhỏ, nén JPEG, gửi /api/solve
    // ------------------------------------------------------------------
    private fun onCropConfirmed(selectedRect: Rect, mode: String) {
        val source = fullBitmap
        closeCropOverlay()
        fullBitmap = null
        if (source == null) {
            showResultMessage(getString(R.string.error_capture_failed))
            return
        }
        val views = openResultPopup()
        showLoading(views, mode == SOLVE_MODE_DEEP)

        serviceScope.launch {
            val prepared = withContext(Dispatchers.Default) { prepareJpeg(source, selectedRect) }
            when (prepared) {
                is PreparedImage.BlackImage -> {
                    showError(views, getString(R.string.error_black_image), null)
                }
                is PreparedImage.Ready -> {
                    val result = ApiClient.solve(deviceUid, prepared.jpegBytes, mode)
                    val answer = result.answer
                    if (result.ok && !answer.isNullOrBlank()) {
                        showAnswer(views, answer, result.credits)
                    } else {
                        val message = result.message.ifBlank { getString(R.string.error_unknown) }
                        showError(views, message, result.credits)
                    }
                }
            }
        }
    }

    private fun prepareJpeg(source: Bitmap, selectedRect: Rect): PreparedImage {
        val left = selectedRect.left.coerceIn(0, source.width - 1)
        val top = selectedRect.top.coerceIn(0, source.height - 1)
        val cropWidth = selectedRect.width().coerceIn(1, source.width - left)
        val cropHeight = selectedRect.height().coerceIn(1, source.height - top)
        val cropped = Bitmap.createBitmap(source, left, top, cropWidth, cropHeight)

        if (isMostlyBlack(cropped)) {
            if (cropped !== source) {
                cropped.recycle()
            }
            source.recycle()
            return PreparedImage.BlackImage
        }

        val finalBitmap = if (cropped.width > AppConfig.MAX_IMAGE_WIDTH) {
            val scaledHeight = max(
                1,
                (cropped.height * AppConfig.MAX_IMAGE_WIDTH.toFloat() / cropped.width).roundToInt()
            )
            Bitmap.createScaledBitmap(cropped, AppConfig.MAX_IMAGE_WIDTH, scaledHeight, true)
        } else {
            cropped
        }

        val output = ByteArrayOutputStream()
        finalBitmap.compress(Bitmap.CompressFormat.JPEG, AppConfig.JPEG_QUALITY, output)
        val bytes = output.toByteArray()

        if (finalBitmap !== cropped) {
            finalBitmap.recycle()
        }
        if (cropped !== source) {
            cropped.recycle()
        }
        source.recycle()
        return PreparedImage.Ready(bytes)
    }

    /** Kiểm tra nhanh: nếu mọi điểm lấy mẫu đều gần như đen thì coi là ảnh bị chặn chụp (FLAG_SECURE). */
    private fun isMostlyBlack(bitmap: Bitmap): Boolean {
        val stepX = max(1, bitmap.width / BLACK_SAMPLE_GRID)
        val stepY = max(1, bitmap.height / BLACK_SAMPLE_GRID)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val brightest = max(Color.red(pixel), max(Color.green(pixel), Color.blue(pixel)))
                if (brightest > AppConfig.BLACK_BRIGHTNESS_LIMIT) {
                    return false
                }
                x += stepX
            }
            y += stepY
        }
        return true
    }

    // ------------------------------------------------------------------
    // Popup kết quả: loading, đáp án hoặc thông báo lỗi
    // ------------------------------------------------------------------
    private fun openResultPopup(): ResultViews {
        removeView(resultRoot)
        resultRoot = null

        val root = LayoutInflater.from(this).inflate(R.layout.overlay_result, null)
        val views = ResultViews(
            root.findViewById(R.id.resultTitle),
            root.findViewById(R.id.loadingRow),
            root.findViewById(R.id.loadingText),
            root.findViewById(R.id.resultScroll),
            root.findViewById(R.id.resultText),
            root.findViewById(R.id.creditInfo),
            root.findViewById(R.id.btnResultClose)
        )
        views.closeButton.setOnClickListener { closeResultAndRestoreBubble() }

        val screen = readScreenSize()
        val maxWidth = (420f * resources.displayMetrics.density).toInt()
        val popupWidth = minOf((screen.width * 0.92f).toInt(), maxWidth)
        val params = WindowManager.LayoutParams(
            popupWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.CENTER

        windowManager.addView(root, params)
        resultRoot = root
        resultViews = views
        return views
    }

    private fun closeResultAndRestoreBubble() {
        removeView(resultRoot)
        resultRoot = null
        resultViews = null
        isBusy = false
        addBubble()
    }

    private fun showLoading(views: ResultViews, deep: Boolean) {
        views.title.setText(R.string.result_title)
        views.loadingText.setText(if (deep) R.string.result_loading_deep else R.string.result_loading)
        views.loadingRow.visibility = View.VISIBLE
        views.scroll.visibility = View.GONE
        views.creditInfo.visibility = View.GONE
    }

    private fun showAnswer(views: ResultViews, answer: String, credits: Int?) {
        views.title.setText(R.string.result_title)
        views.loadingRow.visibility = View.GONE
        views.text.setTextColor(getColor(R.color.white))
        views.text.text = answer
        views.scroll.visibility = View.VISIBLE
        showCredits(views, credits)
    }

    private fun showError(views: ResultViews, message: String, credits: Int?) {
        views.title.setText(R.string.result_error_title)
        views.loadingRow.visibility = View.GONE
        views.text.setTextColor(getColor(R.color.rose))
        views.text.text = message
        views.scroll.visibility = View.VISIBLE
        showCredits(views, credits)
    }

    private fun showCredits(views: ResultViews, credits: Int?) {
        if (credits != null) {
            views.creditInfo.text = getString(R.string.credit_left_format, credits)
            views.creditInfo.visibility = View.VISIBLE
        } else {
            views.creditInfo.visibility = View.GONE
        }
    }

    /** Hiện popup chỉ có thông báo lỗi (ví dụ không chụp được màn hình). */
    private fun showResultMessage(message: String) {
        val views = openResultPopup()
        showError(views, message, null)
    }
}
