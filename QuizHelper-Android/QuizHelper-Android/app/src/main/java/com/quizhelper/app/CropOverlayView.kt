package com.quizhelper.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Khung hiển thị ảnh chụp màn hình toàn màn hình, cho phép kéo ngón tay để khoanh vùng câu hỏi.
 * - Kéo ở vùng trống: tạo khung mới.
 * - Kéo bên trong khung: di chuyển khung.
 * - Kéo ở 4 góc: đổi kích thước khung.
 */
class CropOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Được gọi khi khung chọn chuyển giữa hợp lệ (đủ lớn) và chưa hợp lệ. */
    var onSelectionChanged: ((Boolean) -> Unit)? = null

    private enum class DragMode { NONE, CREATE, MOVE, RESIZE }

    private val density: Float = resources.displayMetrics.density

    private var bitmap: Bitmap? = null
    private val destination = RectF()
    private val selection = RectF()
    private val selectionAtTouchStart = RectF()

    private var selectionValid = false
    private var dragMode = DragMode.NONE
    private var anchorX = 0f
    private var anchorY = 0f
    private var touchStartX = 0f
    private var touchStartY = 0f

    private val minimumSize: Float = 56f * density
    private val handleTouchRadius: Float = 32f * density
    private val handleDrawRadius: Float = 8f * density

    private val dimPaint = Paint().apply {
        color = Color.argb(150, 0, 0, 0)
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }

    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7C5CFF")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private val hintBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 15, 21, 53)
        style = Paint.Style.FILL
    }

    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            15f,
            resources.displayMetrics
        )
    }

    fun setBitmap(newBitmap: Bitmap) {
        bitmap = newBitmap
        selection.setEmpty()
        if (selectionValid) {
            selectionValid = false
            onSelectionChanged?.invoke(false)
        }
        invalidate()
    }

    fun hasValidSelection(): Boolean = selectionValid

    /**
     * Trả về vùng đã chọn theo tọa độ điểm ảnh của ảnh chụp gốc,
     * hoặc null nếu chưa có vùng chọn hợp lệ.
     */
    fun getSelectionInBitmapPixels(): Rect? {
        val source = bitmap ?: return null
        if (!selectionValid || width <= 0 || height <= 0) {
            return null
        }
        val scaleX = source.width.toFloat() / width.toFloat()
        val scaleY = source.height.toFloat() / height.toFloat()
        val left = (selection.left * scaleX).roundToInt().coerceIn(0, source.width - 1)
        val top = (selection.top * scaleY).roundToInt().coerceIn(0, source.height - 1)
        val right = (selection.right * scaleX).roundToInt().coerceIn(left + 1, source.width)
        val bottom = (selection.bottom * scaleY).roundToInt().coerceIn(top + 1, source.height)
        return Rect(left, top, right, bottom)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        destination.set(0f, 0f, viewWidth, viewHeight)

        val current = bitmap
        if (current != null) {
            canvas.drawBitmap(current, null, destination, null)
        }

        val hasRectangle = selection.width() > 1f && selection.height() > 1f
        if (hasRectangle) {
            canvas.drawRect(0f, 0f, viewWidth, selection.top, dimPaint)
            canvas.drawRect(0f, selection.bottom, viewWidth, viewHeight, dimPaint)
            canvas.drawRect(0f, selection.top, selection.left, selection.bottom, dimPaint)
            canvas.drawRect(selection.right, selection.top, viewWidth, selection.bottom, dimPaint)
            canvas.drawRect(selection, borderPaint)
            drawHandle(canvas, selection.left, selection.top)
            drawHandle(canvas, selection.right, selection.top)
            drawHandle(canvas, selection.left, selection.bottom)
            drawHandle(canvas, selection.right, selection.bottom)
        } else {
            canvas.drawRect(destination, dimPaint)
            drawHint(canvas, viewWidth, viewHeight)
        }
    }

    private fun drawHandle(canvas: Canvas, centerX: Float, centerY: Float) {
        canvas.drawCircle(centerX, centerY, handleDrawRadius, handleFillPaint)
        canvas.drawCircle(centerX, centerY, handleDrawRadius, handleStrokePaint)
    }

    private fun drawHint(canvas: Canvas, viewWidth: Float, viewHeight: Float) {
        val text = context.getString(R.string.crop_hint)
        val textWidth = hintTextPaint.measureText(text)
        val horizontalPadding = 18f * density
        val verticalPadding = 12f * density
        val textHeight = hintTextPaint.fontMetrics.descent - hintTextPaint.fontMetrics.ascent
        val centerX = viewWidth / 2f
        val centerY = viewHeight * 0.16f
        val box = RectF(
            centerX - textWidth / 2f - horizontalPadding,
            centerY - textHeight / 2f - verticalPadding,
            centerX + textWidth / 2f + horizontalPadding,
            centerY + textHeight / 2f + verticalPadding
        )
        canvas.drawRoundRect(box, 20f * density, 20f * density, hintBackgroundPaint)
        val baseline = centerY - (hintTextPaint.fontMetrics.ascent + hintTextPaint.fontMetrics.descent) / 2f
        canvas.drawText(text, centerX, baseline, hintTextPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x.coerceIn(0f, width.toFloat())
        val y = event.y.coerceIn(0f, height.toFloat())
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                beginDrag(x, y)
            }
            MotionEvent.ACTION_MOVE -> updateDrag(x, y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishDrag()
        }
        return true
    }

    private fun beginDrag(x: Float, y: Float) {
        touchStartX = x
        touchStartY = y
        selectionAtTouchStart.set(selection)

        val hasRectangle = selection.width() > 1f && selection.height() > 1f
        if (hasRectangle) {
            val corner = findNearestCorner(x, y)
            if (corner != null) {
                val isLeft = corner.first
                val isTop = corner.second
                anchorX = if (isLeft) selectionAtTouchStart.right else selectionAtTouchStart.left
                anchorY = if (isTop) selectionAtTouchStart.bottom else selectionAtTouchStart.top
                dragMode = DragMode.RESIZE
                return
            }
            if (selection.contains(x, y)) {
                dragMode = DragMode.MOVE
                return
            }
        }

        anchorX = x
        anchorY = y
        selection.set(x, y, x, y)
        dragMode = DragMode.CREATE
        refreshValidity()
        invalidate()
    }

    private fun findNearestCorner(x: Float, y: Float): Pair<Boolean, Boolean>? {
        val corners = listOf(
            Triple(selection.left, selection.top, Pair(true, true)),
            Triple(selection.right, selection.top, Pair(false, true)),
            Triple(selection.left, selection.bottom, Pair(true, false)),
            Triple(selection.right, selection.bottom, Pair(false, false))
        )
        var bestDistance = Float.MAX_VALUE
        var best: Pair<Boolean, Boolean>? = null
        for (corner in corners) {
            val distance = hypot(x - corner.first, y - corner.second)
            if (distance <= handleTouchRadius && distance < bestDistance) {
                bestDistance = distance
                best = corner.third
            }
        }
        return best
    }

    private fun updateDrag(x: Float, y: Float) {
        when (dragMode) {
            DragMode.CREATE, DragMode.RESIZE -> {
                selection.set(
                    min(anchorX, x),
                    min(anchorY, y),
                    max(anchorX, x),
                    max(anchorY, y)
                )
            }
            DragMode.MOVE -> {
                val rectangleWidth = selectionAtTouchStart.width()
                val rectangleHeight = selectionAtTouchStart.height()
                val maxLeft = max(0f, width - rectangleWidth)
                val maxTop = max(0f, height - rectangleHeight)
                val newLeft = (selectionAtTouchStart.left + x - touchStartX).coerceIn(0f, maxLeft)
                val newTop = (selectionAtTouchStart.top + y - touchStartY).coerceIn(0f, maxTop)
                selection.set(newLeft, newTop, newLeft + rectangleWidth, newTop + rectangleHeight)
            }
            DragMode.NONE -> Unit
        }
        refreshValidity()
        invalidate()
    }

    private fun finishDrag() {
        if (!selectionValid) {
            selection.setEmpty()
        }
        dragMode = DragMode.NONE
        invalidate()
    }

    private fun refreshValidity() {
        val valid = selection.width() >= minimumSize && selection.height() >= minimumSize
        if (valid != selectionValid) {
            selectionValid = valid
            onSelectionChanged?.invoke(valid)
        }
    }
}
