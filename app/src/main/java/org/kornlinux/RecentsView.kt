package org.kornlinux

import android.animation.LayoutTransition
import android.annotation.SuppressLint
import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.min

/** Les applis ouvertes : toucher une carte y va, la glisser vers le haut la ferme. */
@SuppressLint("ViewConstructor")
class RecentsView(shell: Shell, private val desk: Desk) : GestureLayer(shell.activity, HorizontalScrollView(shell.activity)) {
    private val scroll = content as HorizontalScrollView
    private val row = LinearLayout(context).apply { gravity = Gravity.CENTER }
    private val empty = context.label(context.getString(R.string.desk_empty), color = Ui.GREY)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true      // rien ne doit passer aux vues du dessous
        scroll.isFillViewport = true
        scroll.isHorizontalScrollBarEnabled = false
        scroll.addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(empty, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    /** Montre [screens], avec [front] au milieu. */
    fun fill(screens: List<Screen>, front: Screen?) {
        row.layoutTransition = null
        row.removeAllViews()
        screens.forEach { row.addView(Card(it), LinearLayout.LayoutParams(dp(200), dp(150)).apply { setMargins(dp(8), 0, dp(8), 0) }) }
        // Quand une carte part, les autres se resserrent.
        row.layoutTransition = LayoutTransition().apply {
            setDuration(200)
            setStartDelay(LayoutTransition.CHANGE_DISAPPEARING, 0)
            setAnimateParentHierarchy(false)
        }
        empty.visibility = if (screens.isEmpty()) VISIBLE else INVISIBLE
        post { cards().find { it.screen === front }?.let { scroll.scrollTo(it.left - (width - it.width) / 2, 0) } }
    }

    fun remove(screen: Screen) {
        cards().find { it.screen === screen }?.let(row::removeView)
        if (row.childCount == 0) empty.visibility = VISIBLE
    }

    private fun cards() = (0 until row.childCount).map { row.getChildAt(it) as Card }

    override fun onRightClick(x: Float, y: Float) {
        val screen = cards().find { x + scroll.scrollX in it.left.toFloat()..it.right.toFloat() && y in it.top.toFloat()..it.bottom.toFloat() }?.screen ?: return
        popup(x, y, screen.title, buildList {
            if (desk.hasOther(screen.app)) add(Item(context.getString(R.string.desk_beside)) { desk.open(screen.app, null, beside = true) })
            add(Item(context.getString(R.string.desk_close)) { desk.closeSafely(screen) })
        })
    }

    private inner class Card(val screen: Screen) : LinearLayout(context) {
        private var startX = 0f
        private var startY = 0f
        private var lifting = false

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = surface(16f)
            contentDescription = screen.title
            addView(IconView(context).apply { show(screen.app); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LayoutParams(dp(64), dp(64)))
            addView(context.label(screen.title).apply {
                setSingleLine()
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(14), dp(16), 0)
            })
            setOnClickListener { desk.show(screen) }
        }

        // Coordonnées de l'écran : celles de la carte bougent avec elle.
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val dy = event.rawY - startY
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startX = event.rawX; startY = event.rawY; lifting = false }
                MotionEvent.ACTION_MOVE -> {
                    if (!lifting && dy < -slop && -dy > abs(event.rawX - startX)) {
                        lifting = true
                        parent.requestDisallowInterceptTouchEvent(true)
                        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                        super.onTouchEvent(cancel)      // ce n'est plus un toucher
                        cancel.recycle()
                    }
                    if (lifting) translationY = min(dy, 0f)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (lifting) {
                    lifting = false
                    val close = event.actionMasked == MotionEvent.ACTION_UP && -dy > height / 3
                    if (close && !desk.isBusy(screen)) {
                        isEnabled = false       // toucher la carte pendant qu'elle part ne doit pas rouvrir l'appli
                        animate().translationY(-bottom.toFloat()).setDuration(150).withEndAction { desk.close(screen) }
                    } else {
                        animate().translationY(0f).duration = 150
                        if (close) desk.closeSafely(screen)
                    }
                    return true
                }
            }
            return lifting || super.onTouchEvent(event)
        }
    }
}
