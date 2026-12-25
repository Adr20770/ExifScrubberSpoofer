package com.ADR20770.exifscrubberspoofer

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

/**
 * Bildansicht mit Zwei-Finger-Zoom, Verschieben und Doppeltipp-Zoom (1x <-> 2,5x).
 * Die Matrix wird stets so begrenzt, dass das Bild die Ansicht ausfüllt bzw. zentriert bleibt.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    private val displayMatrix = Matrix()
    private val baseMatrix = Matrix()
    private val baseRect = RectF()
    private val mappedRect = RectF()
    private var baseScale = 1f
    private var userScale = 1f
    private var ready = false
    private val maxScale = 6f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!ready) return false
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
                if (!ready || userScale <= 1.001f || scaleDetector.isInProgress) return false
                displayMatrix.postTranslate(-distanceX, -distanceY)
                fixBounds()
                commit()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!ready) return false
                if (userScale > 1.25f) {
                    resetZoom()
                } else {
                    zoomTo(2.5f, e.x, e.y)
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        ready = false
        userScale = 1f
        if (drawable != null && width > 0 && height > 0) {
            post { resetZoom() }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (drawable != null) resetZoom()
    }

    /** Setzt Zoom und Verschiebung auf die eingepasste Vollbild-Ansicht zurück. */
    fun resetZoom() {
        val d = drawable ?: return
        val dw = d.intrinsicWidth
        val dh = d.intrinsicHeight
        val contentW = width - paddingLeft - paddingRight
        val contentH = height - paddingTop - paddingBottom
        if (dw <= 0 || dh <= 0 || contentW <= 0 || contentH <= 0) return
        baseScale = min(contentW.toFloat() / dw, contentH.toFloat() / dh)
        baseMatrix.reset()
        baseMatrix.postScale(baseScale, baseScale)
        baseMatrix.postTranslate(
            paddingLeft + (contentW - dw * baseScale) / 2f,
            paddingTop + (contentH - dh * baseScale) / 2f
        )
        baseRect.set(0f, 0f, dw.toFloat(), dh.toFloat())
        displayMatrix.set(baseMatrix)
        userScale = 1f
        ready = true
        commit()
    }

    private fun zoomTo(target: Float, focusX: Float, focusY: Float) {
        if (!ready) return
        val clamped = target.coerceIn(1f, maxScale)
        val factor = clamped / userScale
        displayMatrix.postScale(factor, factor, focusX, focusY)
        userScale = clamped
        fixBounds()
        commit()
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
        if (mappedRect.width() <= right - left) {
            dx = (left + right) / 2f - mappedRect.centerX()
        } else if (mappedRect.left > left) {
            dx = left - mappedRect.left
        } else if (mappedRect.right < right) {
            dx = right - mappedRect.right
        }
        if (mappedRect.height() <= bottom - top) {
            dy = (top + bottom) / 2f - mappedRect.centerY()
        } else if (mappedRect.top > top) {
            dy = top - mappedRect.top
        } else if (mappedRect.bottom < bottom) {
            dy = bottom - mappedRect.bottom
        }
        if (dx != 0f || dy != 0f) displayMatrix.postTranslate(dx, dy)
    }

    private fun commit() {
        setImageMatrix(displayMatrix)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!ready) return super.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }
}

/**
 * Video-Ansicht mit Zwei-Finger-Zoom, Verschieben und Doppeltipp-Zoom.
 * Das Seitenverhältnis des Videos wird per TextureView-Matrix eingepasst (Letterboxing).
 */
class ZoomableTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextureView(context, attrs) {

    var onSingleTap: (() -> Unit)? = null

    private val displayMatrix = Matrix()
    private val baseMatrix = Matrix()
    private val contentRect = RectF()
    private val mappedRect = RectF()
    private var videoWidth = 0
    private var videoHeight = 0
    private var userScale = 1f
    private var ready = false
    private val maxScale = 5f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!ready) return false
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
                if (!ready || userScale <= 1.001f || scaleDetector.isInProgress) return false
                displayMatrix.postTranslate(-distanceX, -distanceY)
                fixBounds()
                commit()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!ready) return false
                if (userScale > 1.25f) {
                    resetZoom()
                } else {
                    val clamped = 2.25f.coerceAtMost(maxScale)
                    val factor = clamped / userScale
                    displayMatrix.postScale(factor, factor, e.x, e.y)
                    userScale = clamped
                    fixBounds()
                    commit()
                }
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }
        }
    )

    init {
        isClickable = true
        isOpaque = false
    }

    fun setVideoSize(width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
        resetZoom()
    }

    fun resetZoom() {
        val vw = videoWidth
        val vh = videoHeight
        val w = width
        val h = height
        if (vw <= 0 || vh <= 0 || w <= 0 || h <= 0) {
            ready = false
            return
        }
        val fit = min(w.toFloat() / vw, h.toFloat() / vh)
        val fitW = vw * fit
        val fitH = vh * fit
        // Identity füllt die TextureView vollständig (gestreckt). Die Basismatrix staucht
        // zentriert auf das korrekte Seitenverhältnis; darauf arbeiten Zoom und Pan.
        baseMatrix.reset()
        baseMatrix.setScale(fitW / w, fitH / h, w / 2f, h / 2f)
        contentRect.set(0f, 0f, w.toFloat(), h.toFloat())
        displayMatrix.set(baseMatrix)
        userScale = 1f
        ready = true
        commit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (videoWidth > 0 && videoHeight > 0) resetZoom()
    }

    private fun fixBounds() {
        if (!ready) return
        mappedRect.set(contentRect)
        displayMatrix.mapRect(mappedRect)
        val left = 0f
        val top = 0f
        val right = width.toFloat()
        val bottom = height.toFloat()
        var dx = 0f
        var dy = 0f
        if (mappedRect.width() <= right - left) {
            dx = (left + right) / 2f - mappedRect.centerX()
        } else if (mappedRect.left > left) {
            dx = left - mappedRect.left
        } else if (mappedRect.right < right) {
            dx = right - mappedRect.right
        }
        if (mappedRect.height() <= bottom - top) {
            dy = (top + bottom) / 2f - mappedRect.centerY()
        } else if (mappedRect.top > top) {
            dy = top - mappedRect.top
        } else if (mappedRect.bottom < bottom) {
            dy = bottom - mappedRect.bottom
        }
        if (dx != 0f || dy != 0f) displayMatrix.postTranslate(dx, dy)
    }

    private fun commit() {
        setTransform(displayMatrix)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!ready) {
            if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            return true
        }
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
