package org.kornlinux

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/** Rangée au-dessus du clavier : touches absentes de Gboard, sessions, et curseur en glissant le doigt. */
@SuppressLint("ViewConstructor")
class KeyRow(
    context: Context,
    private val onKey: (Int) -> Unit,
    private val onSession: (Int) -> Unit,
    private val onNewSession: () -> Unit,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val sessions = LinearLayout(context)
    private val ctrl = toggle("Ctrl")
    private val alt = toggle("Alt")
    private var lastX = 0f

    init {
        setBackgroundColor(Color.BLACK)
        key("Échap", KeyEvent.KEYCODE_ESCAPE)
        key("Tab", KeyEvent.KEYCODE_TAB)
        addView(ctrl)
        addView(alt)
        key("←", KeyEvent.KEYCODE_DPAD_LEFT, R.string.left)
        key("↑", KeyEvent.KEYCODE_DPAD_UP, R.string.up)
        key("↓", KeyEvent.KEYCODE_DPAD_DOWN, R.string.down)
        key("→", KeyEvent.KEYCODE_DPAD_RIGHT, R.string.right)
        addView(View(context), LayoutParams(0, 0, 1f))
        addView(sessions)
    }

    /** Ctrl et Alt ne valent que pour la touche suivante. */
    fun takeCtrl() = take(ctrl)
    fun takeAlt() = take(alt)

    private fun take(view: TextView): Boolean = view.isActivated.also { if (it) activate(view, false) }

    fun showSessions(count: Int, current: Int) {
        sessions.removeAllViews()
        if (count > 1) repeat(count) { i ->
            sessions.addView(button("${i + 1}") { onSession(i) }.apply {
                contentDescription = context.getString(R.string.session, i + 1)
                isSelected = i == current
                setTextColor(if (isSelected) Color.WHITE else GREY)
            })
        }
        sessions.addView(button("+") { onNewSession() }.apply { contentDescription = context.getString(R.string.new_session) })
    }

    private fun key(label: String, code: Int, description: Int? = null) =
        addView(button(label) { onKey(code) }.apply { description?.let { contentDescription = context.getString(it) } })

    private fun toggle(label: String) = button(label) { activate(it as TextView, !it.isActivated) }

    private fun activate(view: TextView, on: Boolean) {
        view.isActivated = on
        view.setTextColor(if (on) Color.BLACK else Color.WHITE)
        view.setBackgroundColor(if (on) Color.WHITE else Color.TRANSPARENT)
    }

    private fun button(label: String, action: (View) -> Unit) = TextView(context).apply {
        text = label
        textSize = 14f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        minWidth = (52 * density).toInt()
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, (42 * density).toInt())
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            action(it)
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) lastX = event.x
        return event.actionMasked == MotionEvent.ACTION_MOVE && abs(event.x - lastX) > slop
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> lastX = event.x
            MotionEvent.ACTION_MOVE -> {
                val step = 12 * density
                while (abs(event.x - lastX) >= step) {
                    val right = event.x > lastX
                    onKey(if (right) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
                    lastX += if (right) step else -step
                }
            }
        }
        return true
    }

    companion object { private val GREY = Color.parseColor("#8A8A8A") }
}
