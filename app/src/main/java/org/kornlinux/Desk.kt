package org.kornlinux

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Region
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** Le bureau : l'accueil, les applis ouvertes et le trait blanc de KornLinux. */
@SuppressLint("ViewConstructor")
class Desk(private val shell: Shell, private val create: (App, String?) -> Screen) : FrameLayout(shell.activity) {
    private enum class Place { HOME, APPS, RECENTS }

    /** WATCH : le doigt est posé au bon endroit mais n'a pas encore choisi de direction. */
    private enum class Drag { NONE, WATCH, UP, SIDE, SPLIT }

    /** Une appli ouverte, avec ce qu'elle sait déjà pour ne rien lui dire deux fois. */
    private class Task(val screen: Screen) {
        var shown = false
        var covered = 0
        /** Dernière vue à avoir eu le clavier. */
        var focus: View? = null
    }

    /** Dans l'ordre d'ouverture. */
    private val tasks = mutableListOf<Task>()
    /** Celle qui a le clavier et le geste Retour ; sur l'accueil, la dernière utilisée. */
    private var front: Task? = null
    /** Les deux applis côte à côte, de gauche à droite : elles restent liées quand on va ailleurs. */
    private var pair: Pair<Task, Task>? = null
        set(value) { field = value; stack.requestLayout() }
    /** Part de la largeur prise par celle de gauche. */
    private var split = 0.5f
    private var place = Place.HOME
    /** D'où viennent les applis ouvertes, pour y retourner. */
    private var behind = Place.HOME
    private var running = true
    private var keyboard = 0
    private var known = Apps.all.map { it.id }.toSet()

    private val divider = FrameLayout(context).apply { setBackgroundColor(Color.BLACK); addView(bar(3, 40), LayoutParams(dp(3), dp(40), Gravity.CENTER)) }
    private val stack = Stack()
    private val homeView = HomeView(shell, this)
    private val recentsView = RecentsView(shell, this)
    private val band = FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        addView(bar(TRAIT_WIDTH, TRAIT_HEIGHT), LayoutParams(dp(TRAIT_WIDTH), dp(TRAIT_HEIGHT), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(TRAIT_TOP) })
        // Pour TalkBack seulement : un simple toucher n'arrive jamais jusqu'ici.
        contentDescription = context.getString(R.string.desk_home)
        setOnClickListener { home() }
    }

    private val onApps = {
        val ids = Apps.all.map { it.id }.toSet()
        // Une appli supprimée de l'accueil ne reste pas ouverte. Plus tard : la fermer peut changer la liste qui nous appelle.
        tasks.filter { it.screen.app.id in known && it.screen.app.id !in ids }.forEach { post { close(it.screen) } }
        known = ids
        homeView.sync()
    }
    private val onProgress = { homeView.showProgress() }

    init {
        stack.addView(divider)
        listOf(homeView, stack, recentsView).forEach { view ->
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply { bottomMargin = dp(BAND) })
        }
        addView(band, LayoutParams(LayoutParams.MATCH_PARENT, dp(BAND), Gravity.BOTTOM))
        viewTreeObserver.addOnGlobalFocusChangeListener { _, view -> if (view != null) tasks.find { it.screen.hasFocus() }?.focus = view }
        Apps.listeners += onApps
        Installer.listeners += onProgress
        settle()
    }

    private fun bar(width: Int, height: Int) = View(context).apply {
        background = GradientDrawable().apply { setColor(Ui.WHITE); cornerRadius = dp(min(width, height)) / 2f }
    }

    /**
     * Android ne recalcule pas, pendant une animation, les zones laissées aux logiciels Linux (SurfaceView) : l'accueil et
     * les applis ouvertes y resteraient invisibles. On lui dit donc que tout le bureau est à dessiner.
     */
    override fun gatherTransparentRegion(region: Region?): Boolean {
        region?.setEmpty()
        return true
    }

    // Applis

    fun open(app: App, argument: String?, beside: Boolean) {
        val opened = tasks.find { it.screen.app.id == app.id }
        if (app.id in Installer.progress) return shell.notice(context.getString(R.string.desk_installing, app.name))
        if (opened == null && !Installer.isReady(shell, app)) {
            // Sur l'accueil, l'anneau autour de l'icône le montre déjà.
            if (place != Place.HOME) shell.notice(context.getString(R.string.desk_installing, app.name))
            return Installer.install(shell, app) { post { if (Installer.isReady(shell, app)) open(app, argument, beside) } }
        }
        val task = opened ?: Task(create(app, argument)).also {
            if (it.screen.background == null) it.screen.setBackgroundColor(Color.BLACK)
            it.screen.visibility = INVISIBLE
            tasks += it
            stack.addView(it.screen, 0)
        }
        val other = front?.takeIf { it !== task } ?: tasks.lastOrNull { it !== task }
        if (beside && other != null && other !in unit(task)) {
            split = 0.5f
            // Claude à gauche, ce qu'il construit à droite.
            pair = if (app.kind == Kind.CLAUDE) task to other else other to task
        }
        enter(task)
        if (opened != null && argument != null) task.screen.onArgument(argument)
    }

    fun show(screen: Screen) { tasks.find { it.screen === screen }?.let(::enter) }

    fun close(screen: Screen) {
        val task = tasks.find { it.screen === screen } ?: return
        val index = tasks.indexOf(task)
        val partner = unit(task).find { it !== task }
        if (partner != null) pair = null
        tasks -= task
        if (front === task) front = partner ?: tasks.getOrNull(index - 1) ?: tasks.firstOrNull()
        if (place == Place.APPS && front == null) place = Place.HOME
        if (task.shown) hideKeyboard()
        show(task, false)
        screen.onClose()
        stack.removeView(screen)
        recentsView.remove(screen)
        settle()
    }

    fun isBusy(screen: Screen) = screen.app.kind == Kind.CLAUDE && Claude.isWorking()

    /** Ferme [screen], après confirmation si Claude y travaille. */
    fun closeSafely(screen: Screen, then: () -> Unit = {}) {
        if (!isBusy(screen)) { close(screen); return then() }
        shell.activity.confirm(context.getString(R.string.desk_working), context.getString(R.string.desk_close)) { close(screen); then() }
    }

    fun isOpen(app: App) = tasks.any { it.screen.app.id == app.id }
    /** Vrai si une autre appli est ouverte, à côté de laquelle mettre [app]. */
    fun hasOther(app: App) = tasks.any { it.screen.app.id != app.id }
    fun restart(app: App) { tasks.find { it.screen.app.id == app.id }?.let { closeSafely(it.screen) { shell.open(app) } } }

    /** Geste Retour d'Android. */
    fun back() {
        val task = front
        when (place) {
            Place.HOME -> homeView.cancelMove()
            Place.APPS -> task?.screen?.onBack()
            Place.RECENTS -> if (behind == Place.APPS && task != null) enter(task) else home()
        }
    }

    /** Le clavier couvre [height] pixels du bas du bureau. */
    fun keyboard(height: Int) {
        if (height == keyboard) return
        keyboard = height
        band.animate().translationY(-height.toFloat()).duration = DURATION
        tasks.filter { it.screen.visibility == VISIBLE }.forEach { show(it, true) }
    }

    /** L'activité passe devant ou derrière : prévient les applis visibles. */
    fun active(visible: Boolean) {
        running = visible
        tasks.toList().forEach { show(it, it.screen.visibility == VISIBLE) }
    }

    /** Fermeture de KornLinux. */
    fun closeAll() {
        active(false)       // la voisine d'une appli fermée ne doit pas se réveiller
        place = Place.HOME
        tasks.toList().forEach { close(it.screen) }
        Apps.listeners -= onApps
        Installer.listeners -= onProgress
    }

    /** L'appli seule, ou les deux si elle est dans un côte à côte. */
    private fun unit(task: Task): List<Task> = pair?.toList()?.takeIf { task in it } ?: listOf(task)

    /** Montre ou cache une appli, et ne la prévient que d'un vrai changement. */
    private fun show(task: Task, visible: Boolean) {
        val screen = task.screen
        if (visible && task.covered != keyboard) { task.covered = keyboard; screen.onKeyboard(keyboard) }
        screen.visibility = if (visible) VISIBLE else INVISIBLE
        if (task.shown == (visible && running)) return
        task.shown = !task.shown
        if (task.shown) screen.onShow() else screen.onHide()
    }

    private fun focus(task: Task) { if (!task.screen.hasFocus()) task.focus?.takeIf { it.isShown }?.requestFocus() }

    private fun hideKeyboard() { if (keyboard > 0) windowInsetsController?.hide(WindowInsets.Type.ime()) }

    // Passages d'un endroit à l'autre. L'état change tout de suite, l'animation suit, puis settle() range tout.

    private fun enter(task: Task) {
        stopDrag()
        val old = front?.takeIf { place == Place.APPS }?.let(::unit).orEmpty()
        val unit = unit(task)
        settle()
        if (old.none { it in unit }) hideKeyboard()
        val from = place
        place = Place.APPS
        front = task
        when {
            stack.width == 0 || old.any { it in unit } -> settle()
            from == Place.HOME -> {
                expose(unit)
                val icon = homeView.anchor(task.screen.app)
                pose(stack, icon.height() / stack.height, icon.centerX() - stack.width / 2f, icon.centerY() - stack.height / 2f)
                glide(stack, 1f, 0f, 0f)
            }
            from == Place.RECENTS -> { expose(unit); play(1f, 0f) { recentsView.alpha = it } }
            else -> play(span.toFloat(), 0f) { slide(it, old) }
        }
    }

    fun home() {
        stopDrag()
        if (place == Place.HOME) return
        hideKeyboard()
        val from = place
        place = Place.HOME
        homeView.visibility = VISIBLE
        if (from == Place.RECENTS || stack.width == 0) return play(1f, 0f) { recentsView.alpha = it }
        val icon = homeView.anchor(front?.screen?.app)
        glide(stack, icon.height() / stack.height, icon.centerX() - stack.width / 2f, icon.centerY() - stack.height / 2f)
    }

    private fun showRecents() {
        stopDrag()
        hideKeyboard()
        behind = place
        place = Place.RECENTS
        recentsView.fill(tasks.map { it.screen }, front?.screen)
        recentsView.alpha = 0f
        recentsView.visibility = VISIBLE
        play(0f, 1f) { recentsView.alpha = it }
    }

    /** Met tout à sa place finale : seul ce qui doit se voir reste visible. */
    private fun settle() {
        stopAnimation()
        listOf(homeView, stack, recentsView).forEach { pose(it, 1f, 0f, 0f) }
        recentsView.alpha = 1f
        val task = front.takeIf { place == Place.APPS }
        expose(task?.let(::unit).orEmpty())
        homeView.visibility = if (place == Place.HOME) VISIBLE else INVISIBLE
        recentsView.visibility = if (place == Place.RECENTS) VISIBLE else INVISIBLE
        if (place != Place.HOME) homeView.cancelMove()
        task?.let(::focus)
    }

    private fun expose(unit: List<Task>) {
        tasks.toList().forEach { it.screen.translationX = 0f; show(it, it in unit) }
        divider.translationX = 0f
        divider.visibility = if (unit.size == 2) VISIBLE else INVISIBLE
    }

    /** L'appli visible décalée de [shift] pixels, et [other] juste après elle, du côté que cela découvre. */
    private fun slide(shift: Float, other: List<Task>) {
        val now = unit(front ?: return)
        val away = shift + if (shift < 0) span else -span
        tasks.toList().forEach {
            show(it, it in now || it in other)
            it.screen.translationX = if (it in now) shift else away
        }
        divider.visibility = if (now.size == 2 || other.size == 2) VISIBLE else INVISIBLE
        divider.translationX = if (now.size == 2) shift else away
    }

    private val span get() = stack.width + dp(GAP)

    /** Voisine dans l'ordre d'ouverture : la suivante si le doigt va à gauche, la précédente s'il va à droite. */
    private fun neighbour(dx: Float): List<Task> {
        val units = tasks.map(::unit).distinct()
        val here = units.indexOf(unit(front ?: return emptyList()))
        return units.getOrNull(if (dx < 0) here + 1 else here - 1).orEmpty()
    }

    // Animations

    private var animator: ValueAnimator? = null

    private fun play(from: Float, to: Float, step: (Float) -> Unit) {
        stopAnimation()
        step(from)
        animator = ValueAnimator.ofFloat(from, to).apply {
            duration = DURATION
            interpolator = DecelerateInterpolator()
            addUpdateListener { step(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() { override fun onAnimationEnd(animation: Animator) = settle() })
            start()
        }
    }

    private fun stopAnimation() {
        val old = animator ?: return
        animator = null
        old.removeAllListeners()      // pas de settle() pour une animation coupée
        old.cancel()
    }

    private fun pose(view: View, scale: Float, x: Float, y: Float) {
        view.scaleX = scale
        view.scaleY = scale
        view.translationX = x
        view.translationY = y
    }

    /** Amène [view] d'où elle est à la place donnée. */
    private fun glide(view: View, scale: Float, x: Float, y: Float) {
        val s = view.scaleX
        val left = view.translationX
        val top = view.translationY
        play(0f, 1f) { pose(view, s + (scale - s) * it, left + (x - left) * it, top + (y - top) * it) }
    }

    // Gestes : le trait et la séparation

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val velocity = VelocityTracker.obtain()
    private var drag = Drag.NONE
    /** Le geste est au bureau : les applis ne le voient plus. */
    private var owned = false
    private var onTrait = false
    private var onDivider = false
    private var startX = 0f
    private var startY = 0f
    /** Là où le doigt s'est arrêté, pour reconnaître « maintenir ». */
    private var stillX = 0f
    private var stillY = 0f
    private var holding = false
    private val hold = Runnable {
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        showRecents()
    }

    /** Ce que le trait tire vers le haut. */
    private val pulled: View get() = when (place) { Place.HOME -> homeView; Place.APPS -> stack; Place.RECENTS -> recentsView }
    private val cut get() = stack.width * split

    // Avant les applis, et sans leur voler un simple toucher : le bureau ne prend le geste qu'une fois sa direction connue.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> begin(event)
            // Deux doigts dans une appli : c'est son geste.
            MotionEvent.ACTION_POINTER_DOWN -> if (!owned) drag = Drag.NONE
            MotionEvent.ACTION_MOVE -> if (drag != Drag.NONE) {
                velocity.addMovement(event)
                if (drag == Drag.WATCH) decide(event)
                follow(event.x - startX, event.y - startY)
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finish(event)
        }
        return owned || super.dispatchTouchEvent(event)
    }

    private fun begin(event: MotionEvent) {
        // L'appli que l'on quitte est encore au-dessus pendant l'animation : sans cela, elle recevrait ce toucher.
        if (animator != null) settle()
        startX = event.x
        startY = event.y
        val top = height - keyboard - dp(BAND)
        val sides = pair?.takeIf { place == Place.APPS && front in it.toList() }
        owned = event.y >= top
        onTrait = owned || event.y >= top - dp(REACH) && abs(event.x - width / 2f) < dp(REACH_WIDTH) / 2
        onDivider = !owned && sides != null && abs(event.x - cut) < dp(GRIP) / 2
        // Tout en bas, le geste appartient à Android ; clavier ouvert, la bande n'est plus contre le bord.
        val free = keyboard > 0 || event.y < height - dp(EDGE)
        drag = if (free && (onTrait || onDivider)) Drag.WATCH else Drag.NONE
        velocity.clear()
        velocity.addMovement(event)
        if (!owned && sides != null) {
            val touched = if (event.x < cut) sides.first else sides.second
            if (touched !== front) { front = touched; focus(touched) }
        }
    }

    private fun decide(event: MotionEvent) {
        val dx = event.x - startX
        val dy = event.y - startY
        if (hypot(dx, dy) < slop) return
        drag = when {
            onTrait && -dy > abs(dx) -> Drag.UP
            owned && place == Place.APPS && abs(dx) > abs(dy) -> Drag.SIDE
            onDivider && abs(dx) > abs(dy) -> Drag.SPLIT
            else -> Drag.NONE
        }
        if (drag == Drag.NONE) return
        if (!owned) {
            owned = true
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        settle()
        holding = false
        if (drag == Drag.UP) homeView.visibility = VISIBLE
    }

    /** Le contenu suit le doigt. */
    private fun follow(dx: Float, dy: Float) {
        when (drag) {
            Drag.UP -> {
                val rise = min(dy, 0f)
                if (place == Place.HOME) homeView.translationY = rise / 6
                else {
                    // Le bas de l'appli reste sous le doigt pendant qu'elle rétrécit.
                    val scale = 1 + rise / height * 0.55f
                    pose(pulled, scale, dx, pulled.height * (1 - scale) / 2 + rise)
                }
                watchHold(startX + dx, startY + dy, -rise)
            }
            Drag.SIDE -> neighbour(dx).let { slide(if (it.isEmpty()) dx / 4 else dx, it) }
            Drag.SPLIT -> divider.translationX = (cut + dx).coerceIn(0f, stack.width.toFloat()) - cut
            else -> {}
        }
    }

    private fun watchHold(x: Float, y: Float, rise: Float) {
        if (rise < dp(PULL) || place == Place.RECENTS) {
            holding = false
            removeCallbacks(hold)
        } else if (!holding || hypot(x - stillX, y - stillY) > dp(8)) {
            holding = true
            stillX = x
            stillY = y
            removeCallbacks(hold)
            postDelayed(hold, HOLD)
        }
    }

    private fun stopDrag() {
        drag = Drag.NONE
        removeCallbacks(hold)
    }

    private fun finish(event: MotionEvent) {
        val ended = drag
        stopDrag()
        if (ended == Drag.NONE || ended == Drag.WATCH) return
        val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
        val dx = event.x - startX
        val dy = event.y - startY
        velocity.computeCurrentVelocity(1000)
        // Lâcher en lançant compte, dans un sens comme dans l'autre.
        fun decided(speed: Float, distance: Float, enough: Float) =
            !cancelled && (speed > dp(FLING) || distance > enough && speed > -dp(FLING))
        when (ended) {
            Drag.UP -> if (place != Place.HOME && decided(-velocity.yVelocity, -dy, dp(PULL).toFloat())) home() else glide(pulled, 1f, 0f, 0f)
            Drag.SIDE -> {
                val other = neighbour(dx)
                val old = unit(front ?: return settle())
                if (other.isNotEmpty() && decided(if (dx < 0) -velocity.xVelocity else velocity.xVelocity, abs(dx), stack.width / 4f)) {
                    front = other.first()
                    hideKeyboard()
                    play(dx + if (dx < 0) span else -span, 0f) { slide(it, old) }
                } else play(if (other.isEmpty()) dx / 4 else dx, 0f) { slide(it, other) }
            }
            else -> {
                val at = (cut + dx) / stack.width
                val sides = pair
                if (!cancelled && sides != null) {
                    if (at in CLOSED..1 - CLOSED) {
                        split = at.coerceIn(SMALLEST, 1 - SMALLEST)
                        stack.requestLayout()
                    } else {
                        // Tirée jusqu'au bord : il ne reste que l'appli la plus large, l'autre reste ouverte.
                        hideKeyboard()
                        pair = null
                        front = if (at < CLOSED) sides.second else sides.first
                    }
                }
                settle()
            }
        }
    }

    /** Les applis ouvertes, cachées ou non : chacune garde toujours sa taille, pleine ou partagée. */
    private inner class Stack : ViewGroup(context) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            setMeasuredDimension(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec))
            arrange { view, left, right ->
                view.measure(MeasureSpec.makeMeasureSpec(right - left, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY))
            }
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = arrange { view, left, right -> view.layout(left, 0, right, measuredHeight) }

        private fun arrange(put: (View, Int, Int) -> Unit) {
            val left = ((measuredWidth - dp(GAP)) * split).toInt()
            val right = left + dp(GAP)
            tasks.forEach {
                when (it) {
                    pair?.first -> put(it.screen, 0, left)
                    pair?.second -> put(it.screen, right, measuredWidth)
                    else -> put(it.screen, 0, measuredWidth)
                }
            }
            put(divider, left, right)
        }
    }

    /** Réglages du trait et de la séparation, en dp : à ajuster après l'essai sur le téléphone. */
    private companion object {
        /**
         * Bande du bas réservée au trait : les applis s'arrêtent au-dessus. Android 16 montre son propre trait pour un geste
         * parti des 24 dp du bas : le nôtre est placé au-dessus.
         */
        const val BAND = 34
        /** Le trait, à [TRAIT_TOP] du haut de la bande. */
        const val TRAIT_TOP = 4
        const val TRAIT_WIDTH = 120
        const val TRAIT_HEIGHT = 3
        /** Bas de l'écran laissé à Android : un geste parti de là ne compte pas. */
        const val EDGE = 6
        /** Au-dessus de la bande et au milieu, tirer vers le haut marche aussi ; un toucher y reste à l'appli. */
        const val REACH = 20
        const val REACH_WIDTH = 260
        /** Hauteur à tirer pour quitter l'appli, et à partir de laquelle « maintenir » compte. */
        const val PULL = 56
        /** Vitesse, en dp par seconde, à partir de laquelle lâcher suffit. */
        const val FLING = 500
        /** Espace entre deux applis, et largeur où l'on attrape la séparation. */
        const val GAP = 10
        const val GRIP = 48

        /** Durée sans bouger qui montre les applis ouvertes, puis celle des animations, en millisecondes. */
        const val HOLD = 250L
        const val DURATION = 220L

        /** Plus petite part de la largeur pour une appli, et part sous laquelle le partage se ferme. */
        const val SMALLEST = 0.3f
        const val CLOSED = 0.15f
    }
}
