package org.kornlinux

import android.animation.LayoutTransition
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.max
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
        if (width == 0) return
        // Tout de suite : l'appli que l'on quitte a besoin de savoir où est sa carte pour y voler.
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        layout(left, top, right, bottom)
        cards().find { it.screen === front }?.let { scroll.scrollTo(it.left - (width - it.width) / 2, 0) }
    }

    private fun card(screen: Screen) = cards().find { it.screen === screen }

    /** Où est la carte de [screen]. */
    fun anchor(screen: Screen) = card(screen)?.takeIf { it.width > 0 }?.let {
        val x = it.left - scroll.scrollX.toFloat()
        RectF(x, it.top.toFloat(), x + it.width, it.top + it.height.toFloat())
    }

    /** L'image de sa carte. */
    fun face(screen: Screen) = card(screen)?.takeIf { it.width > 0 }?.let {
        val face = Bitmap.createBitmap(it.width, it.height, Bitmap.Config.ARGB_8888)
        it.draw(Canvas(face).apply { drawColor(Ui.SURFACE) })
        face
    }

    /** Cache la carte de [screen] pendant que l'appli y vole ou en sort ; nul : elles sont toutes là. */
    fun away(screen: Screen?) = cards().forEach { it.alpha = if (it.screen === screen) 0f else 1f }

    /** Arrivée depuis l'accueil, de 0 à 1. */
    fun grow(t: Float) {
        scroll.scaleX = 0.92f + 0.08f * t
        scroll.scaleY = scroll.scaleX
    }

    /** Une liste qui s'efface laisse passer les touchers. */
    override fun dispatchTouchEvent(event: MotionEvent) = desk.isRecents && super.dispatchTouchEvent(event)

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
        private val speed = VelocityTracker.obtain()
        /** Hauteur de la carte sous le doigt, puis son retour ou son envol. */
        private val rise = Spring()
        private var leaving = false
        private val motor = Motor({ if (leaving) desk.close(screen) }) { dt ->
            rise.step(dt)
            follow()
            if (leaving) rise.value > -bottom.toFloat() else !rise.isStill(0.5f)
        }

        private fun follow() {
            translationY = rise.value
            alpha = (1 + rise.value / max(1, bottom) * 0.8f).coerceIn(0f, 1f)
        }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = surface(RADIUS.toFloat())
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
            if (event.actionMasked == MotionEvent.ACTION_DOWN) speed.clear()
            val seen = MotionEvent.obtain(event).apply { setLocation(event.rawX, event.rawY) }
            speed.addMovement(seen)
            seen.recycle()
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
                    if (lifting) {
                        // Vers le bas, elle résiste.
                        rise.put(if (dy < 0) dy else min(dy / 5, dp(16).toFloat()))
                        follow()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (lifting) {
                    lifting = false
                    speed.computeCurrentVelocity(1000)
                    val up = -speed.yVelocity
                    // Lancée ou tirée assez haut ; relancée vers le bas, elle reste.
                    val close = event.actionMasked == MotionEvent.ACTION_UP && (up > dp(FLING) || -dy > height / 3 && up > -dp(FLING))
                    rise.velocity = speed.yVelocity
                    if (close && !desk.isBusy(screen)) {
                        isEnabled = false       // toucher la carte pendant qu'elle part ne doit pas rouvrir l'appli
                        leaving = true
                        rise.aim(-bottom - dp(80).toFloat(), 0.4f)
                    } else {
                        rise.aim(0f, 0.36f, 0.72f)
                        if (close) desk.closeSafely(screen)
                    }
                    motor.start()
                    return true
                }
            }
            return lifting || super.onTouchEvent(event)
        }
    }

    companion object {
        /** Arrondi d'une carte, et vitesse vers le haut qui suffit à la fermer, en dp. */
        const val RADIUS = 18
        private const val FLING = 500
    }
}
