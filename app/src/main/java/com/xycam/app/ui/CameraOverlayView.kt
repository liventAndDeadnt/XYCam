package com.xycam.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.xycam.app.gl.CropMatrixCalculator
import com.xycam.app.settings.CompositionGuide
import com.xycam.app.settings.FrameGuideStyle
import com.xycam.app.settings.OutputMode
import com.xycam.app.settings.PreviewLayout
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Lightweight 2D Canvas overlay rendering:
 * - High-clarity Landscape (yellow #FFC400, "Landscape 16:9") and Portrait (white, "Portrait 9:16")
 *   crop boundaries with stronger outside dimming in single modes and union-only dimming in Both mode
 * - Optional composition guides (off by default)
 * - Optional Horizon Level indicator (green within ±1.2° of level)
 * - Tap-to-Focus reticle + vertical EV exposure slider (auto-fades after 2s)
 */
class CameraOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    var outputMode: OutputMode = OutputMode.DUAL
        set(value) {
            field = value
            invalidate()
        }

    var compositionGuide: CompositionGuide = CompositionGuide.OFF
        set(value) {
            field = value
            invalidate()
        }

    var frameGuideStyle: FrameGuideStyle = FrameGuideStyle.DIMMED
        set(value) {
            field = value
            invalidate()
        }

    var previewLayout: PreviewLayout = PreviewLayout.OVERLAY
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var landscapeOffsetY: Float = 0f
        set(value) {
            val clamped = value.coerceIn(-1f, 1f)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var deviceOrientationDegrees: Int = 0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var horizonEnabled: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var horizonValid: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (horizonEnabled) invalidate()
            }
        }

    var horizonTiltDegrees: Float = 0f
        set(value) {
            field = value
            if (horizonEnabled && horizonValid) invalidate()
        }

    private var showFocusUi = false
    private var focusX = 0f
    private var focusY = 0f
    private var evNormalized = 0f
    private val hideFocusRunnable = Runnable {
        showFocusUi = false
        invalidate()
    }

    val isFocusUiVisible: Boolean get() = showFocusUi

    private val dimBothPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val dimSinglePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val dimPath = Path()

    private val frameXPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ACCENT_YELLOW
        style = Paint.Style.STROKE
        strokeWidth = dp(2.0f)
    }

    private val frameYPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(2.0f)
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(11.5f)
        isFakeBoldText = true
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(0.9f)
    }

    private val guideDashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(135, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(1.0f)
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }

    private val horizonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        strokeCap = Paint.Cap.ROUND
    }

    private val horizonRefPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }

    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ACCENT_YELLOW
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
    }

    private val evTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        strokeCap = Paint.Cap.ROUND
    }

    private val evSunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ACCENT_YELLOW
        style = Paint.Style.FILL
    }

    private val rectX = RectF()
    private val rectY = RectF()
    private val activeGuideRect = RectF()
    private val panHandleCenter = floatArrayOf(0f, 0f)
    private var panHandleVisible = false

    val isUsingSplitLayout: Boolean
        get() = outputMode == OutputMode.DUAL && previewLayout != PreviewLayout.OVERLAY

    fun isPointOnLandscapePanHandle(x: Float, y: Float): Boolean {
        if (!panHandleVisible) return false
        val hitRadius = dp(28f)
        val dx = x - panHandleCenter[0]
        val dy = y - panHandleCenter[1]
        if (dx * dx + dy * dy <= hitRadius * hitRadius) return true
        // In split mode, dragging anywhere vertically inside the landscape preview box also pans cleanly
        return isUsingSplitLayout && rectX.contains(x, y)
    }

    fun showFocusAt(x: Float, y: Float, currentEvNormalized: Float) {
        focusX = x.coerceIn(dp(36f), (width - dp(36f)).coerceAtLeast(dp(36f)))
        focusY = y.coerceIn(dp(36f), (height - dp(36f)).coerceAtLeast(dp(36f)))
        evNormalized = currentEvNormalized.coerceIn(-1f, 1f)
        showFocusUi = true
        scheduleFocusAutoFade()
        invalidate()
    }

    fun updateEvNormalized(normalized: Float) {
        evNormalized = normalized.coerceIn(-1f, 1f)
        if (showFocusUi) {
            scheduleFocusAutoFade()
            invalidate()
        }
    }

    private fun scheduleFocusAutoFade() {
        removeCallbacks(hideFocusRunnable)
        postDelayed(hideFocusRunnable, 2_000L)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = dp(8f)
        val strokeInset = dp(1f)
        panHandleVisible = false

        if (isUsingSplitLayout) {
            val boxes = CropMatrixCalculator.computeSplitPreviewBoxes(
                surfaceWidth = width,
                surfaceHeight = height,
                portraitOnTop = previewLayout == PreviewLayout.PORTRAIT_TOP,
                gapPx = dp(8f).toInt()
            )
            rectY.set(
                boxes.portraitBox.left.toFloat(),
                boxes.portraitBox.top.toFloat(),
                boxes.portraitBox.right.toFloat(),
                boxes.portraitBox.bottom.toFloat()
            )
            rectX.set(
                boxes.landscapeBox.left.toFloat(),
                boxes.landscapeBox.top.toFloat(),
                boxes.landscapeBox.right.toFloat(),
                boxes.landscapeBox.bottom.toFloat()
            )

            // Draw optional composition guide inside both split previews
            if (compositionGuide != CompositionGuide.OFF) {
                drawCompositionGuide(canvas, rectY)
                drawCompositionGuide(canvas, rectX)
            }

            // Crisp borders and labels for both split frames
            canvas.drawRect(rectY.left + strokeInset, rectY.top + strokeInset, rectY.right - strokeInset, rectY.bottom - strokeInset, frameYPaint)
            drawFrameBadge(canvas, rectY.left + pad, rectY.top + pad, "Portrait 9:16", Color.WHITE)

            canvas.drawRect(rectX.left + strokeInset, rectX.top + strokeInset, rectX.right - strokeInset, rectX.bottom - strokeInset, frameXPaint)
            drawFrameBadge(canvas, rectX.left + pad, rectX.top + pad, "Landscape 16:9", ACCENT_YELLOW)

            // Draw movable pan handle (↕) on the right side of the 16:9 frame
            drawLandscapePanHandle(canvas, rectX.right - dp(22f), rectX.centerY())

            if (horizonEnabled && horizonValid) {
                drawHorizonLevel(canvas, rectY.centerX(), rectY.centerY())
            }
            if (showFocusUi) {
                drawFocusAndEvSlider(canvas)
            }
            return
        }

        val frames = CropMatrixCalculator.computeOverlayFrames(
            viewfinderAspect = w / h,
            deviceOrientationDegrees = deviceOrientationDegrees,
            landscapeOffsetYNormalized = landscapeOffsetY
        )
        rectX.set(
            frames.landscapeX.left * w,
            frames.landscapeX.top * h,
            frames.landscapeX.right * w,
            frames.landscapeX.bottom * h
        )
        rectY.set(
            frames.portraitY.left * w,
            frames.portraitY.top * h,
            frames.portraitY.right * w,
            frames.portraitY.bottom * h
        )

        // 1. Dimmed Mask outside active crop bounds
        if (frameGuideStyle == FrameGuideStyle.DIMMED) {
            drawDimmedMask(canvas, w, h)
        }

        // 2. Optional Composition Guide fitted to active frame
        computeActiveGuideBounds()
        if (compositionGuide != CompositionGuide.OFF) {
            drawCompositionGuide(canvas, activeGuideRect)
        }

        // 3. Crop Outlines and High-Contrast Non-Overlapping Labels
        if (outputMode.includesPortrait) {
            canvas.drawRect(
                rectY.left + strokeInset,
                rectY.top + strokeInset,
                rectY.right - strokeInset,
                rectY.bottom - strokeInset,
                frameYPaint
            )
            drawFrameBadge(
                canvas = canvas,
                anchorX = rectY.left + pad,
                anchorY = rectY.top + pad,
                text = "Portrait 9:16",
                textColor = Color.WHITE
            )
        }
        if (outputMode.includesLandscape) {
            canvas.drawRect(
                rectX.left + strokeInset,
                rectX.top + strokeInset,
                rectX.right - strokeInset,
                rectX.bottom - strokeInset,
                frameXPaint
            )
            drawFrameBadge(
                canvas = canvas,
                anchorX = rectX.left + pad,
                anchorY = rectX.top + pad,
                text = "Landscape 16:9",
                textColor = ACCENT_YELLOW
            )
            // Show vertical pan handle (↕) when phone is held vertically (16:9 has vertical travel room)
            val isPhoneHorizontal = deviceOrientationDegrees == 90 || deviceOrientationDegrees == 270
            if (!isPhoneHorizontal) {
                drawLandscapePanHandle(canvas, rectX.right - dp(22f), rectX.centerY())
            }
        }

        // 4. Optional Horizon Level Indicator (auto-hides when device lies flat)
        if (horizonEnabled && horizonValid) {
            drawHorizonLevel(canvas, w * 0.5f, h * 0.5f)
        }

        // 5. Tap-to-Focus Reticle + EV Slider
        if (showFocusUi) {
            drawFocusAndEvSlider(canvas)
        }
    }

    private fun drawLandscapePanHandle(canvas: Canvas, cx: Float, cy: Float) {
        panHandleVisible = true
        panHandleCenter[0] = cx
        panHandleCenter[1] = cy

        val r = dp(14f)
        canvas.drawCircle(cx, cy, r, badgeBgPaint)
        canvas.drawCircle(cx, cy, r, focusPaint)

        // Draw crisp up/down vertical arrows inside circle
        val arrowH = dp(6f)
        val arrowW = dp(3.5f)
        canvas.drawLine(cx, cy - arrowH, cx, cy + arrowH, focusPaint)
        // Top chevron
        canvas.drawLine(cx - arrowW, cy - arrowH + arrowW, cx, cy - arrowH, focusPaint)
        canvas.drawLine(cx + arrowW, cy - arrowH + arrowW, cx, cy - arrowH, focusPaint)
        // Bottom chevron
        canvas.drawLine(cx - arrowW, cy + arrowH - arrowW, cx, cy + arrowH, focusPaint)
        canvas.drawLine(cx + arrowW, cy + arrowH - arrowW, cx, cy + arrowH, focusPaint)
    }

    private fun drawDimmedMask(canvas: Canvas, w: Float, h: Float) {
        dimPath.reset()
        dimPath.fillType = Path.FillType.EVEN_ODD
        dimPath.addRect(0f, 0f, w, h, Path.Direction.CW)
        when (outputMode) {
            OutputMode.LANDSCAPE -> {
                dimPath.addRect(rectX, Path.Direction.CW)
                canvas.drawPath(dimPath, dimSinglePaint)
            }
            OutputMode.PORTRAIT -> {
                dimPath.addRect(rectY, Path.Direction.CW)
                canvas.drawPath(dimPath, dimSinglePaint)
            }
            OutputMode.DUAL -> {
                val unionPath = Path().apply {
                    addRect(rectX, Path.Direction.CW)
                    op(Path().apply { addRect(rectY, Path.Direction.CW) }, Path.Op.UNION)
                }
                dimPath.addPath(unionPath)
                canvas.drawPath(dimPath, dimBothPaint)
            }
        }
    }

    private fun computeActiveGuideBounds() {
        when (outputMode) {
            OutputMode.LANDSCAPE -> activeGuideRect.set(rectX)
            OutputMode.PORTRAIT -> activeGuideRect.set(rectY)
            OutputMode.DUAL -> {
                activeGuideRect.set(
                    maxOf(rectX.left, rectY.left),
                    maxOf(rectX.top, rectY.top),
                    minOf(rectX.right, rectY.right),
                    minOf(rectX.bottom, rectY.bottom)
                )
            }
        }
    }

    private fun drawFrameBadge(
        canvas: Canvas,
        anchorX: Float,
        anchorY: Float,
        text: String,
        textColor: Int
    ) {
        badgeTextPaint.color = textColor
        val textW = badgeTextPaint.measureText(text)
        val padH = dp(8f)
        val badgeW = textW + padH * 2f
        val badgeH = dp(22f)
        val bgRect = RectF(anchorX, anchorY, anchorX + badgeW, anchorY + badgeH)

        canvas.drawRoundRect(bgRect, dp(4f), dp(4f), badgeBgPaint)
        val fm = badgeTextPaint.fontMetrics
        val baselineY = bgRect.centerY() - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(text, anchorX + padH, baselineY, badgeTextPaint)
    }

    private fun drawCompositionGuide(canvas: Canvas, r: RectF) {
        when (compositionGuide) {
            CompositionGuide.OFF -> Unit
            CompositionGuide.RULE_OF_THIRDS -> {
                val dx = r.width() / 3f
                val dy = r.height() / 3f
                canvas.drawLine(r.left + dx, r.top, r.left + dx, r.bottom, guidePaint)
                canvas.drawLine(r.left + dx * 2f, r.top, r.left + dx * 2f, r.bottom, guidePaint)
                canvas.drawLine(r.left, r.top + dy, r.right, r.top + dy, guidePaint)
                canvas.drawLine(r.left, r.top + dy * 2f, r.right, r.top + dy * 2f, guidePaint)
            }
            CompositionGuide.GOLDEN_RATIO -> {
                val x1 = r.left + r.width() * 0.382f
                val x2 = r.left + r.width() * 0.618f
                val y1 = r.top + r.height() * 0.382f
                val y2 = r.top + r.height() * 0.618f
                canvas.drawLine(x1, r.top, x1, r.bottom, guidePaint)
                canvas.drawLine(x2, r.top, x2, r.bottom, guidePaint)
                canvas.drawLine(r.left, y1, r.right, y1, guidePaint)
                canvas.drawLine(r.left, y2, r.right, y2, guidePaint)
            }
            CompositionGuide.GOLDEN_SPIRAL -> drawGoldenSpiral(canvas, r)
            CompositionGuide.CROSSHAIR -> {
                val cx = r.centerX()
                val cy = r.centerY()
                val arm = dp(14f)
                canvas.drawLine(cx - arm, cy, cx + arm, cy, guidePaint)
                canvas.drawLine(cx, cy - arm, cx, cy + arm, guidePaint)
            }
            CompositionGuide.DIAGONAL -> {
                canvas.drawLine(r.left, r.top, r.right, r.bottom, guidePaint)
                canvas.drawLine(r.right, r.top, r.left, r.bottom, guidePaint)
                val dx = r.width()
                val dy = r.height()
                val lenSq = dx * dx + dy * dy
                if (lenSq > 0f) {
                    val t1 = (dx * dx) / lenSq
                    canvas.drawLine(r.right, r.top, r.left + t1 * dx, r.top + t1 * dy, guideDashedPaint)
                    val t2 = (dy * dy) / lenSq
                    canvas.drawLine(r.left, r.bottom, r.left + t2 * dx, r.top + t2 * dy, guideDashedPaint)
                }
            }
            CompositionGuide.SAFE_AREA -> {
                val actionInsetX = r.width() * 0.05f
                val actionInsetY = r.height() * 0.05f
                canvas.drawRect(
                    r.left + actionInsetX,
                    r.top + actionInsetY,
                    r.right - actionInsetX,
                    r.bottom - actionInsetY,
                    guidePaint
                )
                val titleInsetX = r.width() * 0.10f
                val titleInsetY = r.height() * 0.10f
                canvas.drawRect(
                    r.left + titleInsetX,
                    r.top + titleInsetY,
                    r.right - titleInsetX,
                    r.bottom - titleInsetY,
                    guideDashedPaint
                )
            }
        }
    }

    private fun drawGoldenSpiral(canvas: Canvas, bounds: RectF) {
        val phi = 1.6180339f
        var left = bounds.left
        var top = bounds.top
        var right = bounds.right
        var bottom = bounds.bottom
        val arcRect = RectF()

        for (step in 0 until 7) {
            val w = right - left
            val h = bottom - top
            if (w < dp(4f) || h < dp(4f)) break
            when (step % 4) {
                0 -> {
                    val sq = min(h, w / phi)
                    arcRect.set(left, top, left + sq * 2f, top + sq * 2f)
                    canvas.drawArc(arcRect, 180f, 90f, false, guidePaint)
                    left += sq
                }
                1 -> {
                    val sq = min(w, h / phi)
                    arcRect.set(right - sq * 2f, top, right, top + sq * 2f)
                    canvas.drawArc(arcRect, 270f, 90f, false, guidePaint)
                    top += sq
                }
                2 -> {
                    val sq = min(h, w / phi)
                    arcRect.set(right - sq * 2f, bottom - sq * 2f, right, bottom)
                    canvas.drawArc(arcRect, 0f, 90f, false, guidePaint)
                    right -= sq
                }
                else -> {
                    val sq = min(w, h / phi)
                    arcRect.set(left, bottom - sq * 2f, left + sq * 2f, bottom)
                    canvas.drawArc(arcRect, 90f, 90f, false, guidePaint)
                    bottom -= sq
                }
            }
        }
    }

    private fun drawHorizonLevel(canvas: Canvas, cx: Float, cy: Float) {
        val isLevel = abs(horizonTiltDegrees) <= 1.2f
        val baseLen = dp(48f)
        val tickGap = dp(56f)

        canvas.drawLine(cx - tickGap - dp(10f), cy, cx - tickGap, cy, horizonRefPaint)
        canvas.drawLine(cx + tickGap, cy, cx + tickGap + dp(10f), cy, horizonRefPaint)

        horizonPaint.color = if (isLevel) Color.rgb(52, 199, 89) else Color.WHITE
        val rad = Math.toRadians((-horizonTiltDegrees).toDouble())
        val dx = (cos(rad) * baseLen).toFloat()
        val dy = (sin(rad) * baseLen).toFloat()
        canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, horizonPaint)
    }

    private fun drawFocusAndEvSlider(canvas: Canvas) {
        val half = dp(30f)
        val reticle = RectF(focusX - half, focusY - half, focusX + half, focusY + half)
        canvas.drawRoundRect(reticle, dp(4f), dp(4f), focusPaint)

        val tick = dp(6f)
        canvas.drawLine(focusX, reticle.top, focusX, reticle.top + tick, focusPaint)
        canvas.drawLine(focusX, reticle.bottom - tick, focusX, reticle.bottom, focusPaint)
        canvas.drawLine(reticle.left, focusY, reticle.left + tick, focusY, focusPaint)
        canvas.drawLine(reticle.right - tick, focusY, reticle.right, focusY, focusPaint)

        val sliderX = if (focusX + half + dp(28f) < width) {
            focusX + half + dp(20f)
        } else {
            focusX - half - dp(20f)
        }
        val trackHalf = dp(48f)
        val trackTop = (focusY - trackHalf).coerceAtLeast(dp(20f))
        val trackBottom = (focusY + trackHalf).coerceAtMost(height - dp(20f))
        canvas.drawLine(sliderX, trackTop, sliderX, trackBottom, evTrackPaint)

        val t = (1f - evNormalized) * 0.5f
        val sunY = trackTop + t * (trackBottom - trackTop)
        val sunRadius = dp(5.5f)
        canvas.drawCircle(sliderX, sunY, sunRadius, evSunPaint)

        val rayInner = dp(7.5f)
        val rayOuter = dp(10f)
        for (i in 0 until 8) {
            val angle = i * (Math.PI / 4.0)
            canvas.drawLine(
                sliderX + (cos(angle) * rayInner).toFloat(),
                sunY + (sin(angle) * rayInner).toFloat(),
                sliderX + (cos(angle) * rayOuter).toFloat(),
                sunY + (sin(angle) * rayOuter).toFloat(),
                focusPaint
            )
        }
    }

    companion object {
        private val ACCENT_YELLOW = Color.rgb(18, 214, 160) // Mint Teal #12D6A0
    }
}
