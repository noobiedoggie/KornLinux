package org.kornlinux

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.hypot

/** Gestes de KornLinux par-dessus [content] : appui de 3 s = clic droit, deux doigts = déplacer ou sélectionner. */
@SuppressLint("ViewConstructor")
abstract class GestureLayer(context: Context, protected val content: View) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private var x = 0f
    private var y = 0f
    private var holdStart = 0L
    private var dragging = false
    private var consumed = false

    /** Clic droit au point ([x], [y]) de cette vue. */
    protected abstract fun onRightClick(x: Float, y: Float)

    /** Deux doigts posés, le premier étant event.x, event.y : vrai pour suivre leur déplacement. */
    protected open fun onGrab(event: MotionEvent) = false
    protected open fun onDrag(event: MotionEvent) {}
    protected open fun onDrop(event: MotionEvent, cancelled: Boolean) {}

    private val rightClick = Runnable {
        stopHold()
        consumed = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        cancelContentTouch()
        onRightClick(x, y)
    }

    private val showRing = Runnable { invalidate() }

    init { addView(content) }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                consumed = false
                x = event.x
                y = event.y
                holdStart = SystemClock.uptimeMillis()
                postDelayed(rightClick, HOLD)
                postDelayed(showRing, RING_DELAY)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                stopHold()
                if (!consumed && onGrab(event)) {
                    cancelContentTouch()
                    consumed = true
                    dragging = true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (holdStart != 0L && hypot(event.x - x, event.y - y) > slop) stopHold()
                if (dragging) onDrag(event)
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                stopHold()
                if (dragging) {
                    dragging = false
                    onDrop(event, event.actionMasked == MotionEvent.ACTION_CANCEL)
                }
            }
        }
        return consumed || super.dispatchTouchEvent(event)
    }

    private fun stopHold() {
        removeCallbacks(rightClick)
        removeCallbacks(showRing)
        // Un simple toucher ne redessine rien.
        if (holdStart != 0L && SystemClock.uptimeMillis() - holdStart > RING_DELAY) invalidate()
        holdStart = 0
    }

    private fun cancelContentTouch() {
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, x, y, 0)
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (holdStart == 0L) return
        val held = SystemClock.uptimeMillis() - holdStart
        if (held >= RING_DELAY) {
            val part = (held - RING_DELAY).toFloat() / (HOLD - RING_DELAY)
            // Le cercle se resserre en arrivant sous le doigt.
            val shown = (part * 12).coerceAtMost(1f)
            val r = (44 - 8 * shown) * density
            canvas.drawCircle(x, y, r, ring.apply { alpha = (50 * shown).toInt() })
            ring.alpha = (255 * shown).toInt()
            canvas.drawArc(x - r, y - r, x + r, y + r, -90f, 360f * part, false, ring)
            postInvalidateOnAnimation()
        }
    }

    companion object {
        private const val HOLD = 3000L
        /** Un simple toucher ne doit pas faire clignoter le cercle. */
        private const val RING_DELAY = 250L
    }
}
