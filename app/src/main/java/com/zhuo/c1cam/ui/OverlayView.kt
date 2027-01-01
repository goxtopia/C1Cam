package com.zhuo.c1cam.ui

import com.zhuo.c1cam.xpan.CropFrameGuideRect
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val FOCUS_INDICATOR_DURATION_MS = 900L
    }

    var onDoubleTapListener: (() -> Unit)? = null
    var onSingleTapListener: ((x: Float, y: Float) -> Unit)? = null

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            onDoubleTapListener?.invoke()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (!isEditMode) {
                onSingleTapListener?.invoke(e.x, e.y)
                return true
            }
            return false
        }
    })

    private val paintPoint = Paint().apply {
        color = Color.YELLOW
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val paintLine = Paint().apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 5f
        isAntiAlias = true
    }

    private val path = Path()
    private val cropFrameRect = RectF()
    private val cropFramePath = Path()
    private val cropFrameCornerPath = Path()
    private val cropFrameMaskPaint = Paint().apply {
        color = Color.argb(72, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val focusIndicatorPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }
    private val cropFramePaint = Paint().apply {
        color = Color.argb(185, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        isAntiAlias = true
    }
    private val cropFrameGridPaint = Paint().apply {
        color = Color.argb(72, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(0.75f)
        isAntiAlias = true
    }
    private val cropFrameCornerPaint = Paint().apply {
        color = Color.rgb(214, 255, 66)
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        strokeCap = Paint.Cap.ROUND
        isAntiAlias = true
    }
    private val cropFrameLabelBackgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 8, 10, 12)
        style = Paint.Style.FILL
    }
    private val cropFrameLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(214, 255, 66)
        textSize = dp(10f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    // 4 points in view coordinates
    private val points = mutableListOf<PointF>()
    private var pendingNormalizedPoints: List<PointF>? = null
    private var isInitialized = false
    private var selectedPointIndex = -1
    private val touchRadius = 50f
    private var focusIndicatorPoint: PointF? = null
    private var focusIndicatorStartMs: Long = 0L
    private var focusIndicatorColor: Int = Color.WHITE

    var isEditMode = false
        set(value) {
            field = value
            selectedPointIndex = -1
            parent?.requestDisallowInterceptTouchEvent(false)
            invalidate()
        }

    var isOverlayVisible = true
        set(value) {
            field = value
            invalidate()
        }

    var isCropFrameGuideVisible = false
        set(value) {
            field = value
            invalidate()
        }

    var cropFrameGuideRect: CropFrameGuideRect? = null
        set(value) {
            field = value
            invalidate()
        }

    var cropFrameGuideLabel: String? = null
        set(value) {
            field = value
            invalidate()
        }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            val pending = pendingNormalizedPoints
            if (pending != null && pending.size == 4) {
                pendingNormalizedPoints = null
                points.clear()
                points.addAll(pending.map { PointF(it.x * w, it.y * h) })
                isInitialized = true
                invalidate()
            } else if (points.isEmpty()) {
                val margin = 100f
                points.add(PointF(margin, margin))
                points.add(PointF(w.toFloat() - margin, margin))
                points.add(PointF(w.toFloat() - margin, h.toFloat() - margin))
                points.add(PointF(margin, h.toFloat() - margin))
                isInitialized = true
                invalidate()
            } else if (oldw > 0 && oldh > 0) {
                val scaleX = w.toFloat() / oldw.toFloat()
                val scaleY = h.toFloat() / oldh.toFloat()
                points.forEach {
                    it.x *= scaleX
                    it.y *= scaleY
                }
                invalidate()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (isCropFrameGuideVisible) {
            drawCropFrameGuide(canvas)
        }

        if (isOverlayVisible && isInitialized && points.size == 4) {
            path.rewind()
            path.moveTo(points[0].x, points[0].y)
            for (i in 1 until 4) {
                path.lineTo(points[i].x, points[i].y)
            }
            path.close()

            canvas.drawPath(path, paintLine)

            if (isEditMode) {
                paintPoint.color = Color.RED
            } else {
                paintPoint.color = Color.YELLOW
            }

            for (p in points) {
                canvas.drawCircle(p.x, p.y, 20f, paintPoint)
            }
        }

        drawFocusIndicator(canvas)
    }

    private fun drawCropFrameGuide(canvas: Canvas) {
        val rect = cropFrameGuideRect ?: return
        if (width <= 0 || height <= 0) return

        cropFrameRect.set(
            rect.left.coerceIn(0f, 1f) * width,
            rect.top.coerceIn(0f, 1f) * height,
            rect.right.coerceIn(0f, 1f) * width,
            rect.bottom.coerceIn(0f, 1f) * height
        )

        if (cropFrameRect.width() <= 1f || cropFrameRect.height() <= 1f) return

        val edgeInset = dp(1.5f)
        cropFrameRect.inset(edgeInset, edgeInset)

        canvas.drawRect(0f, 0f, width.toFloat(), cropFrameRect.top, cropFrameMaskPaint)
        canvas.drawRect(0f, cropFrameRect.bottom, width.toFloat(), height.toFloat(), cropFrameMaskPaint)
        canvas.drawRect(0f, cropFrameRect.top, cropFrameRect.left, cropFrameRect.bottom, cropFrameMaskPaint)
        canvas.drawRect(cropFrameRect.right, cropFrameRect.top, width.toFloat(), cropFrameRect.bottom, cropFrameMaskPaint)

        cropFramePath.rewind()
        cropFramePath.addRect(cropFrameRect, Path.Direction.CW)
        canvas.drawPath(cropFramePath, cropFramePaint)

        val thirdX = cropFrameRect.width() / 3f
        val thirdY = cropFrameRect.height() / 3f
        canvas.drawLine(
            cropFrameRect.left + thirdX,
            cropFrameRect.top,
            cropFrameRect.left + thirdX,
            cropFrameRect.bottom,
            cropFrameGridPaint
        )
        canvas.drawLine(
            cropFrameRect.left + thirdX * 2f,
            cropFrameRect.top,
            cropFrameRect.left + thirdX * 2f,
            cropFrameRect.bottom,
            cropFrameGridPaint
        )
        canvas.drawLine(
            cropFrameRect.left,
            cropFrameRect.top + thirdY,
            cropFrameRect.right,
            cropFrameRect.top + thirdY,
            cropFrameGridPaint
        )
        canvas.drawLine(
            cropFrameRect.left,
            cropFrameRect.top + thirdY * 2f,
            cropFrameRect.right,
            cropFrameRect.top + thirdY * 2f,
            cropFrameGridPaint
        )

        val cornerLength = (minOf(cropFrameRect.width(), cropFrameRect.height()) * 0.13f)
            .coerceAtLeast(dp(22f))
            .coerceAtMost(dp(54f))

        cropFrameCornerPath.rewind()
        addCornerMarks(cropFrameCornerPath, cropFrameRect, cornerLength)
        canvas.drawPath(cropFrameCornerPath, cropFrameCornerPaint)

        drawCropFrameLabel(canvas)
    }

    private fun drawCropFrameLabel(canvas: Canvas) {
        val label = cropFrameGuideLabel?.takeIf { it.isNotBlank() } ?: return
        val horizontalPadding = dp(10f)
        val labelHeight = dp(25f)
        val labelWidth = cropFrameLabelPaint.measureText(label) + horizontalPadding * 2f
        val left = (cropFrameRect.left + dp(10f))
            .coerceAtMost((cropFrameRect.right - labelWidth - dp(6f)).coerceAtLeast(cropFrameRect.left))
        val top = cropFrameRect.top + dp(10f)
        val labelRect = RectF(left, top, left + labelWidth, top + labelHeight)

        canvas.drawRoundRect(labelRect, labelHeight / 2f, labelHeight / 2f, cropFrameLabelBackgroundPaint)
        val baseline = labelRect.centerY() -
            (cropFrameLabelPaint.ascent() + cropFrameLabelPaint.descent()) / 2f
        canvas.drawText(label, labelRect.left + horizontalPadding, baseline, cropFrameLabelPaint)
    }

    private fun addCornerMarks(path: Path, rect: RectF, length: Float) {
        path.moveTo(rect.left, rect.top + length)
        path.lineTo(rect.left, rect.top)
        path.lineTo(rect.left + length, rect.top)

        path.moveTo(rect.right - length, rect.top)
        path.lineTo(rect.right, rect.top)
        path.lineTo(rect.right, rect.top + length)

        path.moveTo(rect.right, rect.bottom - length)
        path.lineTo(rect.right, rect.bottom)
        path.lineTo(rect.right - length, rect.bottom)

        path.moveTo(rect.left + length, rect.bottom)
        path.lineTo(rect.left, rect.bottom)
        path.lineTo(rect.left, rect.bottom - length)
    }

    private fun drawFocusIndicator(canvas: Canvas) {
        val point = focusIndicatorPoint ?: return
        val elapsed = SystemClock.uptimeMillis() - focusIndicatorStartMs
        if (elapsed >= FOCUS_INDICATOR_DURATION_MS) {
            focusIndicatorPoint = null
            return
        }

        val progress = elapsed.toFloat() / FOCUS_INDICATOR_DURATION_MS
        val alpha = ((1f - progress) * 255).toInt().coerceIn(0, 255)
        val radius = 48f - progress * 12f
        val halfCross = 20f - progress * 4f
        val gap = 12f

        focusIndicatorPaint.alpha = alpha
        focusIndicatorPaint.color = focusIndicatorColor
        canvas.drawCircle(point.x, point.y, radius, focusIndicatorPaint)
        canvas.drawLine(point.x - gap - halfCross, point.y, point.x - gap, point.y, focusIndicatorPaint)
        canvas.drawLine(point.x + gap, point.y, point.x + gap + halfCross, point.y, focusIndicatorPaint)
        canvas.drawLine(point.x, point.y - gap - halfCross, point.x, point.y - gap, focusIndicatorPaint)
        canvas.drawLine(point.x, point.y + gap, point.x, point.y + gap + halfCross, focusIndicatorPaint)
        postInvalidateOnAnimation()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Editing owns the whole gesture: GestureDetector.onDown consumes DOWN,
        // so dispatching there first prevents a corner from ever being selected.
        if (!isEditMode || !isOverlayVisible) {
            gestureDetector.onTouchEvent(event)
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                selectedPointIndex = -1
                var bestDist = Float.MAX_VALUE
                var bestIndex = -1
                for (i in points.indices) {
                    val dx = event.x - points[i].x
                    val dy = event.y - points[i].y
                    val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

                    if (dist < touchRadius * 2 && dist < bestDist) {
                        bestDist = dist
                        bestIndex = i
                    }
                }
                if (bestIndex != -1) {
                    selectedPointIndex = bestIndex
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (selectedPointIndex != -1) {
                    val x = event.x.coerceIn(0f, width.toFloat())
                    val y = event.y.coerceIn(0f, height.toFloat())
                    points[selectedPointIndex].set(x, y)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                selectedPointIndex = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    @Synchronized
    fun getNormalizedPoints(): List<PointF> {
        if (!isInitialized || width == 0 || height == 0) return emptyList()
        // Return a copy to avoid modification
        return points.map { PointF(it.x / width, it.y / height) }
    }

    fun showFocusIndicator(x: Float, y: Float, color: Int = Color.WHITE) {
        focusIndicatorPoint = PointF(
            x.coerceIn(0f, width.toFloat().coerceAtLeast(0f)),
            y.coerceIn(0f, height.toFloat().coerceAtLeast(0f))
        )
        focusIndicatorColor = color
        focusIndicatorStartMs = SystemClock.uptimeMillis()
        invalidate()
        postInvalidateOnAnimation()
    }

    fun setNormalizedPoints(normalizedPoints: List<PointF>) {
        if (normalizedPoints.size != 4) return
        val copy = normalizedPoints.map { PointF(it.x, it.y) }
        if (width > 0 && height > 0) {
            pendingNormalizedPoints = null
            points.clear()
            points.addAll(copy.map { PointF(it.x * width, it.y * height) })
            isInitialized = true
            invalidate()
        } else {
            // Preserve calibration even if view is currently hidden or not yet measured.
            pendingNormalizedPoints = copy
            post {
                val pending = pendingNormalizedPoints
                if (pending != null && width > 0 && height > 0) {
                    pendingNormalizedPoints = null
                    points.clear()
                    points.addAll(pending.map { PointF(it.x * width, it.y * height) })
                    isInitialized = true
                    invalidate()
                }
            }
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
