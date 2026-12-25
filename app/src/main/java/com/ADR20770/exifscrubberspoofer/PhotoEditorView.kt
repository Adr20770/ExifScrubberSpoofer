package com.ADR20770.exifscrubberspoofer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Freihand-Pinselstrich in normalisierten Bildkoordinaten (0..1 relativ zu Breite/Höhe). */
data class EditorStroke(
    val points: MutableList<PointF>,
    val color: Int,
    val widthFraction: Float
)

/**
 * Editor-Vorschau: zoom-/verschiebbares Bild, Zuschneide-Overlay mit 4 Griffen und
 * FreiHand-Zeichnen. Alle Änderungen (Filter, Zuschnitt, Striche) werden erst beim Speichern
 * in ein Ausgabebild gerendert; das Arbeitsbild bleibt unverändert.
 */
class PhotoEditorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { VIEW, CROP, DRAW }

    var onStrokeFinished: ((EditorStroke) -> Unit)? = null

    private var bitmap: Bitmap? = null
    private var previewFilter: ColorFilter? = null
    private var strokes: MutableList<EditorStroke> = mutableListOf()
    private var currentStroke: EditorStroke? = null
    private var mode = Mode.VIEW

    private val displayMatrix = Matrix()
    private val mappedRect = RectF()
    private val baseRect = RectF()
    private val pixelPoints = FloatArray(2)
    private var baseScale = 1f
    private var userScale = 1f
    private var ready = false
    private val maxScale = 6f

    var brushColor: Int = Color.RED
    var brushWidthFraction: Float = 0.012f

    private var cropRect = RectF(0f, 0f, 1f, 1f)
    private var cropAspect: Float? = null
    private var activeHandle = -2
    private var lastX = 0f
    private var lastY = 0f

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val handleTouchRadius = 32f * density
    private val handleLength = 22f * density

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!ready || mode != Mode.VIEW) return false
                val target = (userScale * detector.scaleFactor).coerceIn(1f, maxScale)
                val factor = target / userScale
                if (factor != 1f) {
                    displayMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                    userScale = target
                    fixBounds()
                    commit()
                }
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (!ready || mode != Mode.VIEW || userScale <= 1.001f || scaleDetector.isInProgress) return false
                displayMatrix.postTranslate(-distanceX, -distanceY)
                fixBounds()
                commit()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!ready || mode != Mode.VIEW) return false
                if (userScale > 1.25f) {
                    resetZoom()
                } else {
                    val clamped = 2.5f.coerceAtMost(maxScale)
                    val factor = clamped / userScale
                    displayMatrix.postScale(factor, factor, e.x, e.y)
                    userScale = clamped
                    fixBounds()
                    commit()
                }
                return true
            }
        }
    )

    init {
        isClickable = true
    }

    fun setBitmap(newBitmap: Bitmap?) {
        bitmap = newBitmap
        currentStroke = null
        resetZoom()
        invalidate()
    }

    fun setPreviewFilter(filter: ColorFilter?) {
        previewFilter = filter
        invalidate()
    }

    fun setStrokes(list: MutableList<EditorStroke>) {
        strokes = list
        currentStroke = null
        invalidate()
    }

    fun getMode(): Mode = mode

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        activeHandle = -2
        currentStroke = null
        resetZoom()
        invalidate()
    }

    fun getCropRect(): RectF = RectF(cropRect)

    fun resetCropFull() {
        cropAspect = null
        cropRect.set(0f, 0f, 1f, 1f)
        invalidate()
    }

    /** Setzt das Zuschneide-Rechteck auf das größte zentrierte Rechteck im gewünschten Seitenverhältnis. */
    fun applyCropAspect(aspect: Float?) {
        cropAspect = aspect
        val bmp = bitmap
        if (aspect == null || bmp == null || bmp.width <= 0 || bmp.height <= 0) {
            invalidate()
            return
        }
        val ratio = bmp.width.toFloat() / bmp.height.toFloat()
        val w: Float
        val h: Float
        if (aspect >= ratio) {
            w = 1f
            h = ratio / aspect
        } else {
            w = aspect / ratio
            h = 1f
        }
        cropRect.set((1f - w) / 2f, (1f - h) / 2f, (1f + w) / 2f, (1f + h) / 2f)
        invalidate()
    }

    fun notifyStrokesChanged() {
        invalidate()
    }

    /** Setzt Zoom und Verschiebung auf die eingepasste Ansicht zurück. */
    fun resetZoom() {
        val bmp = bitmap
        val w = width - paddingLeft - paddingRight
        val h = height - paddingTop - paddingBottom
        if (bmp == null || bmp.width <= 0 || bmp.height <= 0 || w <= 0 || h <= 0) {
            ready = false
            return
        }
        baseScale = min(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
        val dx = paddingLeft + (w - bmp.width * baseScale) / 2f
        val dy = paddingTop + (h - bmp.height * baseScale) / 2f
        displayMatrix.reset()
        displayMatrix.postScale(baseScale, baseScale)
        displayMatrix.postTranslate(dx, dy)
        baseRect.set(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
        userScale = 1f
        ready = true
        mappedRect.set(baseRect)
        displayMatrix.mapRect(mappedRect)
        commit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetZoom()
    }

    private fun fixBounds() {
        if (!ready) return
        mappedRect.set(baseRect)
        displayMatrix.mapRect(mappedRect)
        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val right = (width - paddingRight).toFloat()
        val bottom = (height - paddingBottom).toFloat()
        var dx = 0f
        var dy = 0f
        if (mappedRect.width() <= right - left) dx = (left + right) / 2f - mappedRect.centerX()
        else if (mappedRect.left > left) dx = left - mappedRect.left
        else if (mappedRect.right < right) dx = right - mappedRect.right
        if (mappedRect.height() <= bottom - top) dy = (top + bottom) / 2f - mappedRect.centerY()
        else if (mappedRect.top > top) dy = top - mappedRect.top
        else if (mappedRect.bottom < bottom) dy = bottom - mappedRect.bottom
        if (dx != 0f || dy != 0f) displayMatrix.postTranslate(dx, dy)
    }

    private fun commit() {
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return true
        if (!ready) return true
        return when (mode) {
            Mode.VIEW -> {
                scaleDetector.onTouchEvent(event)
                gestureDetector.onTouchEvent(event)
                true
            }
            Mode.CROP -> {
                handleCropTouch(event)
                true
            }
            Mode.DRAW -> {
                handleDrawTouch(event)
                true
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Zeichnen
    // ---------------------------------------------------------------------------------------------

    private fun handleDrawTouch(event: MotionEvent): Boolean {
        val bmp = bitmap ?: return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val nx = (event.x - mappedRect.left) / mappedRect.width()
                val ny = (event.y - mappedRect.top) / mappedRect.height()
                if (nx in 0f..1f && ny in 0f..1f) {
                    currentStroke = EditorStroke(
                        mutableListOf(PointF(nx, ny)),
                        brushColor,
                        brushWidthFraction
                    )
                    invalidate()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val stroke = currentStroke ?: return true
                // Historische Punkte zusammenfassen (Events können sehr dicht kommen).
                for (i in 0 until event.historySize) {
                    addStrokePoint(stroke, event.getHistoricalX(i), event.getHistoricalY(i))
                }
                addStrokePoint(stroke, event.x, event.y)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val stroke = currentStroke
                currentStroke = null
                if (stroke != null) {
                    if (stroke.points.size >= 2 || (bmp.width > 0 && bmp.height > 0)) {
                        onStrokeFinished?.invoke(stroke)
                    } else {
                        invalidate()
                    }
                }
            }
        }
        return true
    }

    private fun addStrokePoint(stroke: EditorStroke, x: Float, y: Float) {
        val nx = ((x - mappedRect.left) / mappedRect.width()).coerceIn(-0.05f, 1.05f)
        val ny = ((y - mappedRect.top) / mappedRect.height()).coerceIn(-0.05f, 1.05f)
        val last = stroke.points.lastOrNull()
        if (last == null || abs(last.x - nx) > 0.0015f || abs(last.y - ny) > 0.0015f) {
            stroke.points.add(PointF(nx, ny))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Zuschneiden
    // ---------------------------------------------------------------------------------------------

    private fun cropViewRect(): RectF {
        val bmp = bitmap ?: return RectF()
        val r = RectF(cropRect)
        return RectF(
            mappedRect.left + r.left * mappedRect.width(),
            mappedRect.top + r.top * mappedRect.height(),
            mappedRect.left + r.right * mappedRect.width(),
            mappedRect.top + r.bottom * mappedRect.height()
        )
    }

    private fun handleCropTouch(event: MotionEvent) {
        val bmp = bitmap ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val vr = cropViewRect()
                val corners = arrayOf(
                    PointF(vr.left, vr.top), PointF(vr.right, vr.top),
                    PointF(vr.right, vr.bottom), PointF(vr.left, vr.bottom)
                )
                var best = -1
                var bestDist = handleTouchRadius
                for (i in corners.indices) {
                    val d = hypot(corners[i].x - event.x, corners[i].y - event.y)
                    if (d <= bestDist) {
                        best = i
                        bestDist = d
                    }
                }
                activeHandle = if (best >= 0) best else if (vr.contains(event.x, event.y)) -1 else -2
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeHandle == -2) return
                if (activeHandle == -1) {
                    val dx = (event.x - lastX) / mappedRect.width()
                    val dy = (event.y - lastY) / mappedRect.height()
                    lastX = event.x
                    lastY = event.y
                    val w = cropRect.width()
                    val h = cropRect.height()
                    val newLeft = (cropRect.left + dx).coerceIn(0f, 1f - w)
                    val newTop = (cropRect.top + dy).coerceIn(0f, 1f - h)
                    cropRect.offsetTo(newLeft, newTop)
                    invalidate()
                } else {
                    dragCropCorner(activeHandle, event.x, event.y)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeHandle = -2
            }
        }
    }

    private fun dragCropCorner(handle: Int, viewX: Float, viewY: Float) {
        val bmp = bitmap ?: return
        val px = ((viewX - mappedRect.left) / mappedRect.width()).coerceIn(0f, 1f)
        val py = ((viewY - mappedRect.top) / mappedRect.height()).coerceIn(0f, 1f)

        val fixedX: Float
        val fixedY: Float
        val signX: Float
        val signY: Float
        when (handle) {
            0 -> { fixedX = cropRect.right; fixedY = cropRect.bottom; signX = -1f; signY = -1f }
            1 -> { fixedX = cropRect.left; fixedY = cropRect.bottom; signX = 1f; signY = -1f }
            2 -> { fixedX = cropRect.left; fixedY = cropRect.top; signX = 1f; signY = 1f }
            else -> { fixedX = cropRect.right; fixedY = cropRect.top; signX = -1f; signY = 1f }
        }
        val bmpW = bmp.width.toFloat()
        val bmpH = bmp.height.toFloat()
        val minPx = 48f * density
        val maxW = if (signX > 0) 1f - fixedX else fixedX
        val maxH = if (signY > 0) 1f - fixedY else fixedY
        if (maxW <= 0f || maxH <= 0f) return

        var newW: Float
        var newH: Float
        val aspect = cropAspect
        if (aspect == null) {
            val dxPx = abs(px - fixedX) * bmpW
            val dyPx = abs(py - fixedY) * bmpH
            val wPx = dxPx.coerceIn(min(minPx, maxW * bmpW), maxW * bmpW)
            val hPx = dyPx.coerceIn(min(minPx, maxH * bmpH), maxH * bmpH)
            newW = wPx / bmpW
            newH = hPx / bmpH
        } else {
            val dxPx = abs(px - fixedX) * bmpW
            val dyPx = abs(py - fixedY) * bmpH
            // Dominante Bewegungsrichtung bestimmt die Größe; das Seitenverhältnis bleibt fix.
            var widthPx = max(dxPx, dyPx * aspect)
            val minWidthPx = max(minPx, minPx * aspect)
            widthPx = widthPx.coerceAtLeast(min(minWidthPx, min(maxW * bmpW, maxH * bmpH * aspect)))
            widthPx = widthPx.coerceAtMost(min(maxW * bmpW, maxH * bmpH * aspect))
            if (widthPx <= 0f) return
            newW = widthPx / bmpW
            newH = (widthPx / aspect) / bmpH
        }
        if (newW <= 0f || newH <= 0f) return
        val left: Float
        val right: Float
        val top: Float
        val bottom: Float
        if (signX > 0) {
            left = fixedX
            right = (fixedX + newW).coerceAtMost(1f)
        } else {
            right = fixedX
            left = (fixedX - newW).coerceAtLeast(0f)
        }
        if (signY > 0) {
            top = fixedY
            bottom = (fixedY + newH).coerceAtMost(1f)
        } else {
            bottom = fixedY
            top = (fixedY - newH).coerceAtLeast(0f)
        }
        cropRect.set(left, top, right, bottom)
        invalidate()
    }

    private fun hypot(dx: Float, dy: Float): Float = kotlin.math.sqrt(dx * dx + dy * dy)

    // ---------------------------------------------------------------------------------------------
    // Zeichnen der Vorschau
    // ---------------------------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap ?: return
        if (!ready) return

        bitmapPaint.colorFilter = previewFilter
        canvas.drawBitmap(bmp, displayMatrix, bitmapPaint)

        // Freihandstriche
        val matrixScale = displayMatrixValuesScale()
        val minDim = min(bmp.width, bmp.height).toFloat()
        drawStroke(canvas, currentStroke, matrixScale, minDim)
        for (stroke in strokes) drawStroke(canvas, stroke, matrixScale, minDim)

        if (mode == Mode.CROP) drawCropOverlay(canvas)
    }

    private fun drawStroke(canvas: Canvas, stroke: EditorStroke?, matrixScale: Float, minDim: Float) {
        if (stroke == null || stroke.points.isEmpty()) return
        strokePaint.color = stroke.color
        strokePaint.strokeWidth = max(1.5f, stroke.widthFraction * minDim * matrixScale)
        if (stroke.points.size == 1) {
            val p = stroke.points[0]
            val mapped = mapNormalizedToView(p.x, p.y)
            canvas.drawCircle(mapped.x, mapped.y, strokePaint.strokeWidth / 2f, strokePaint.apply { style = Paint.Style.FILL })
            strokePaint.style = Paint.Style.STROKE
            return
        }
        val path = Path()
        val arr = FloatArray(2)
        for (i in stroke.points.indices) {
            val p = stroke.points[i]
            arr[0] = p.x * bitmap!!.width
            arr[1] = p.y * bitmap!!.height
            displayMatrix.mapPoints(arr)
            if (i == 0) path.moveTo(arr[0], arr[1]) else path.lineTo(arr[0], arr[1])
        }
        canvas.drawPath(path, strokePaint)
    }

    private fun mapNormalizedToView(nx: Float, ny: Float): PointF {
        val bmp = bitmap ?: return PointF()
        val arr = floatArrayOf(nx * bmp.width, ny * bmp.height)
        displayMatrix.mapPoints(arr)
        return PointF(arr[0], arr[1])
    }

    private fun displayMatrixValuesScale(): Float {
        val values = FloatArray(9)
        displayMatrix.getValues(values)
        return kotlin.math.sqrt(abs(values[Matrix.MSCALE_X] * values[Matrix.MSCALE_Y]))
    }

    private fun drawCropOverlay(canvas: Canvas) {
        val vr = cropViewRect()
        if (vr.width() <= 0f || vr.height() <= 0f) return
        // Außenbereich abdunkeln
        overlayPaint.style = Paint.Style.FILL
        overlayPaint.color = 0xA6000000.toInt()
        if (vr.top > 0f) canvas.drawRect(0f, 0f, width.toFloat(), vr.top, overlayPaint)
        if (vr.bottom < height) canvas.drawRect(0f, vr.bottom, width.toFloat(), height.toFloat(), overlayPaint)
        if (vr.left > 0f) canvas.drawRect(0f, vr.top, vr.left, vr.bottom, overlayPaint)
        if (vr.right < width) canvas.drawRect(vr.right, vr.top, width.toFloat(), vr.bottom, overlayPaint)

        // Drittel-Raster
        overlayPaint.style = Paint.Style.STROKE
        overlayPaint.strokeWidth = 1f * density
        overlayPaint.color = 0x99FFFFFF.toInt()
        for (i in 1..2) {
            val x = vr.left + vr.width() * i / 3f
            val y = vr.top + vr.height() * i / 3f
            canvas.drawLine(x, vr.top, x, vr.bottom, overlayPaint)
            canvas.drawLine(vr.left, y, vr.right, y, overlayPaint)
        }

        // Rahmen
        overlayPaint.strokeWidth = 2f * density
        overlayPaint.color = Color.WHITE
        canvas.drawRect(vr, overlayPaint)

        // Eckgriffe (L-Form, nach innen)
        overlayPaint.strokeWidth = 4f * density
        overlayPaint.strokeCap = Paint.Cap.SQUARE
        val len = min(handleLength, min(vr.width(), vr.height()) / 3f)
        canvas.drawLine(vr.left, vr.top, vr.left + len, vr.top, overlayPaint)
        canvas.drawLine(vr.left, vr.top, vr.left, vr.top + len, overlayPaint)
        canvas.drawLine(vr.right, vr.top, vr.right - len, vr.top, overlayPaint)
        canvas.drawLine(vr.right, vr.top, vr.right, vr.top + len, overlayPaint)
        canvas.drawLine(vr.left, vr.bottom, vr.left + len, vr.bottom, overlayPaint)
        canvas.drawLine(vr.left, vr.bottom, vr.left, vr.bottom - len, overlayPaint)
        canvas.drawLine(vr.right, vr.bottom, vr.right - len, vr.bottom, overlayPaint)
        canvas.drawLine(vr.right, vr.bottom, vr.right, vr.bottom - len, overlayPaint)
        overlayPaint.strokeCap = Paint.Cap.BUTT
    }
}
