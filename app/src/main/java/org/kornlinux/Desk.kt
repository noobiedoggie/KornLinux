package org.kornlinux

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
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
        /** L'appli d'où elle a été ouverte : la fermer y ramène. */
        var origin: Task? = null
    }

    /** Dans l'ordre d'ouverture. */
    private val tasks = mutableListOf<Task>()
    /** Déjà fermées pour tout le monde, mais encore à l'écran le temps de leur animation. */
    private val leaving = mutableListOf<Task>()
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
    private val veil = Veil()
    private val stack = Stack()
    private val homeView = HomeView(shell, this)
    private val recentsView = RecentsView(shell, this)
    private val trait = bar(TRAIT_WIDTH, TRAIT_HEIGHT)
    private val band = FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        addView(trait, LayoutParams(dp(TRAIT_WIDTH), dp(TRAIT_HEIGHT), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(TRAIT_TOP) })
        // Pour TalkBack seulement : le doigt passe par [finish].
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
        stack.addView(veil)
        // Les applis volent au-dessus de l'accueil et des cartes.
        listOf(homeView, recentsView, stack).forEach { view ->
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply { bottomMargin = dp(BAND) })
        }
        addView(band, LayoutParams(LayoutParams.MATCH_PARENT, dp(BAND), Gravity.BOTTOM))
        viewTreeObserver.addOnGlobalFocusChangeListener { _, view -> if (view != null) tasks.find { it.screen.hasFocus() }?.focus = view }
        Apps.listeners += onApps
        Installer.listeners += onProgress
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

    /** L'accueil arrive derrière le logo qui s'efface. */
    fun arrive() {
        dim.put(1f)
        dim.aim(0f, 0.05f, 0.45f)
        cross { homeView.recede(1 - dim.value) }
    }

    // Applis

    fun open(app: App, argument: String?, beside: Boolean) {
        // L'ancienne doit avoir fini de se fermer avant que la nouvelle démarre.
        if (leaving.isNotEmpty()) settle()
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
            if (place == Place.APPS) it.origin = front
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

    /** Ferme [screen] : elle rentre dans son icône, ou laisse la place à l'appli d'où elle venait. */
    fun close(screen: Screen) {
        val task = tasks.find { it.screen === screen } ?: return
        val seen = place == Place.APPS && running && front?.let { task in unit(it) } == true
        if (moving != null && !(flying && task in flown)) settle()
        val index = tasks.indexOf(task)
        val partner = unit(task).find { it !== task }
        val origin = task.origin?.takeIf { it in tasks && it !== partner }
        tasks.forEach { if (it.origin === task) it.origin = origin }
        tasks -= task
        leaving += task
        atEnd += { dispose(task) }
        if (front === task) front = partner ?: origin ?: tasks.getOrNull(index - 1) ?: tasks.firstOrNull()
        when {
            // Elle rentrait déjà dans son icône : elle finit son chemin.
            moving != null && place != Place.APPS -> {}
            !seen -> { if (place == Place.APPS && front == null) place = Place.HOME; settle() }
            partner != null -> { hideKeyboard(); part(task) }
            origin != null && moving == null -> { hideKeyboard(); swipe(-span.toFloat(), listOf(task)) }
            else -> { hideKeyboard(); place = Place.HOME; land(task) }
        }
    }

    private fun dispose(task: Task) {
        if (task in pair?.toList().orEmpty()) pair = null
        leaving -= task
        show(task, false)
        task.screen.onClose()
        stack.removeView(task.screen)
        recentsView.remove(task.screen)
    }

    fun isBusy(screen: Screen) = screen.app.kind == Kind.CLAUDE && Claude.busy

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

    /** Faux, la liste des applis ouvertes ne reçoit plus les touchers, même si elle finit de s'effacer. */
    val isRecents get() = place == Place.RECENTS

    /** Le clavier couvre [height] pixels du bas du bureau. */
    fun keyboard(height: Int) {
        if (height == keyboard) return
        keyboard = height
        if (!keyboardMoving) band.translationY = -height.toFloat()
        tasks.filter { it.screen.visibility == VISIBLE }.forEach { show(it, true) }
    }

    private var keyboardMoving = false

    /** Le clavier va glisser : le trait attend [followKeyboard] au lieu de sauter à sa place. */
    fun holdKeyboard() { keyboardMoving = true }

    /** Le clavier glisse : le trait reste posé dessus, image par image. [height] est nul une fois arrivé. */
    fun followKeyboard(height: Int?) {
        keyboardMoving = height != null
        band.translationY = -(height ?: keyboard).toFloat()
    }

    /** L'activité passe devant ou derrière : prévient les applis visibles. */
    fun active(visible: Boolean) {
        if (moving != null) settle()
        running = visible
        tasks.toList().forEach { show(it, it.screen.visibility == VISIBLE) }
    }

    /** Fermeture de KornLinux. */
    fun closeAll() {
        settle()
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
        if (old == unit && moving != null) return       // elle arrive déjà
        // Elle rentrait dans son icône : elle fait demi-tour sans sauter.
        val turning = flying && moving != null && place == Place.HOME && flown == unit && leaving.isEmpty()
        val from = place
        if (!turning) settle()
        if (old.none { it in unit }) hideKeyboard()
        place = Place.APPS
        front = task
        when {
            stack.width == 0 || old.any { it in unit } -> settle()
            from == Place.APPS -> swipe(span.toFloat(), old)
            else -> {
                if (!turning) {
                    expose(unit)
                    if (from == Place.HOME) goHome(task) else goCard(task)
                    x.put(goal.centerX()); y.put(goal.centerY()); wide.put(goal.width()); tall.put(goal.height()); round.put(goalRadius)
                    fog.put(1f)
                }
                recentsView.visibility = if (from == Place.RECENTS) VISIBLE else INVISIBLE
                homeView.visibility = if (from == Place.HOME) VISIBLE else INVISIBLE
                fly(unit, OPENING, 1f)
            }
        }
    }

    fun home() {
        stopDrag()
        if (place == Place.HOME) return
        hideKeyboard()
        if (moving != null && !(flying && place == Place.APPS)) settle()
        val from = place
        val task = front
        place = Place.HOME
        if (from == Place.RECENTS || task == null || stack.width == 0) {
            homeView.visibility = VISIBLE
            pull.aim(-dp(60).toFloat(), 0.4f)
            dim.put(recentsView.alpha)
            dim.aim(0f, 0f, 0.24f)
            cross { homeView.recede(1 - dim.value) }
        } else land(task)
    }

    private fun showRecents() {
        stopDrag()
        hideKeyboard()
        if (moving != null) settle()
        behind = place
        place = Place.RECENTS
        val task = front
        recentsView.fill(tasks.map { it.screen }, task?.screen)
        recentsView.visibility = VISIBLE
        recentsView.translationY = 0f
        if (behind == Place.HOME || task == null || stack.width == 0) {
            pull.aim(0f, 0.4f)
            dim.put(0f)
            dim.aim(1f, 0f, 0.22f)
            cross { homeView.translationY = pull.value; homeView.recede(1 - dim.value); recentsView.grow(dim.value) }
        } else {
            goCard(task)
            fog.aim(1f, 0.06f, 0.26f)
            dim.put(0f)
            dim.aim(1f, 0f, 0.2f)
            fly(unit(task), CLOSING, 0.9f)
        }
    }

    /** Ce qui reste à faire à la fin de l'animation en cours, même si elle est coupée. */
    private val atEnd = mutableListOf<() -> Unit>()

    /** Met tout à sa place finale : seul ce qui doit se voir reste visible. */
    private fun settle() {
        motor.stop()
        moving = null
        flying = false
        flown = emptyList()
        while (atEnd.isNotEmpty()) atEnd.removeAt(0)()
        stack.pose(width / 2f, stack.height / 2f, stack.width.toFloat(), stack.height.toFloat(), 0f)
        veil.alpha = 0f
        veil.visibility = INVISIBLE
        homeView.away(null)
        homeView.recede(1f)
        homeView.translationY = 0f
        homeView.setLayerType(LAYER_TYPE_NONE, null)
        recentsView.away(null)
        recentsView.grow(1f)
        recentsView.alpha = 1f
        recentsView.translationY = 0f
        listOf(pull, shift).forEach { it.put(0f) }
        dim.put(if (place == Place.RECENTS) 1f else 0f)
        val task = front.takeIf { place == Place.APPS }
        expose(task?.let(::unit).orEmpty())
        homeView.visibility = if (place == Place.HOME) VISIBLE else INVISIBLE
        recentsView.visibility = if (place == Place.RECENTS) VISIBLE else INVISIBLE
        if (place != Place.HOME) homeView.cancelMove()
        task?.let(::focus)
    }

    private fun expose(unit: List<Task>) {
        (tasks + leaving).forEach { it.screen.translationX = 0f; show(it, it in unit) }
        divider.translationX = 0f
        divider.visibility = if (unit.size == 2) VISIBLE else INVISIBLE
    }

    /** L'appli visible décalée de [shift] pixels, et [other] juste après elle, du côté que cela découvre. */
    private fun slide(shift: Float, other: List<Task>) {
        val now = unit(front ?: return)
        val away = shift + if (shift < 0) span else -span
        (tasks + leaving).forEach {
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

    // Animations : une seule à la fois, faite de ressorts que l'on peut attraper ou renvoyer en plein mouvement.

    /** Avance l'animation en cours et rend faux quand elle est finie. */
    private var moving: ((Float) -> Boolean)? = null
    private val motor = Motor(::settle) { dt -> moving?.invoke(dt) ?: false }

    private fun animate(step: (Float) -> Boolean) {
        moving = step
        if (ValueAnimator.areAnimatorsEnabled()) motor.start() else settle()
    }

    /** Le vol : le milieu, la taille et l'arrondi du bloc des applis, entre plein écran et son icône ou sa carte. */
    private var flying = false
    private var flown = emptyList<Task>()
    private val x = Spring()
    private val y = Spring()
    private val wide = Spring()
    private val tall = Spring()
    private val round = Spring()
    /** Où va, ou d'où vient, le bloc. */
    private var goal = RectF()
    private var goalRadius = 0f
    /** L'image de l'icône posée sur l'appli : 1, on ne voit qu'elle. */
    private val fog = Fade()
    /** Présence de la liste des applis ouvertes. */
    private val dim = Fade()
    /** Glissement vertical de l'accueil ou de la liste, et horizontal des applis. */
    private val pull = Spring()
    private val shift = Spring()

    /** Chemin fait vers l'icône : 0 en plein écran, 1 dessus. */
    private val landed get() = ((stack.width - wide.value) / max(1f, stack.width - goal.width())).coerceIn(0f, 1f)

    private fun goHome(task: Task) {
        val app = task.screen.app
        goal = homeView.anchor(app)
        goalRadius = min(goal.width(), goal.height()) * IconView.RADIUS
        veil.show(homeView.face(app), goal)
        homeView.away(app)
        homeView.setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    private fun goCard(task: Task) {
        goal = recentsView.anchor(task.screen) ?: RectF(width / 2f - dp(100), stack.height / 2f - dp(75), width / 2f + dp(100), stack.height / 2f + dp(75))
        goalRadius = dp(RecentsView.RADIUS).toFloat()
        veil.show(recentsView.face(task.screen), goal)
        recentsView.away(task.screen)
    }

    /** [task] rentre dans son icône, d'où qu'elle soit et à la vitesse où elle va. */
    private fun land(task: Task) {
        if (!flying) startFlight()
        homeView.visibility = VISIBLE
        goHome(task)
        fog.aim(1f, 0.05f, 0.22f)
        dim.put(0f)
        fly(unit(task), CLOSING, 0.84f)
    }

    /** Part du plein écran. */
    private fun startFlight() {
        x.put(stack.width / 2f); y.put(stack.height / 2f)
        wide.put(stack.width.toFloat()); tall.put(stack.height.toFloat()); round.put(0f)
        fog.put(0f)
    }

    /** Vole vers le plein écran si l'on va aux applis, sinon vers [goal]. */
    private fun fly(unit: List<Task>, response: Float, damping: Float) {
        flying = true
        flown = unit
        val opening = place == Place.APPS
        if (opening) {
            goalFull(response, damping)
            fog.aim(0f, 0.05f, 0.2f)
        } else {
            x.aim(goal.centerX(), response, damping)
            y.aim(goal.centerY(), response, damping)
            wide.aim(goal.width(), response, damping)
            tall.aim(goal.height(), response, damping)
            round.aim(goalRadius, response)
        }
        flightPose()
        animate { dt ->
            flight.forEach { it.step(dt) }
            fog.step(dt)
            dim.step(dt)
            flightPose()
            flight.any { !it.isStill(0.6f) } || !fog.isStill
        }
    }

    private val flight get() = listOf(x, y, wide, tall, round)

    private fun goalFull(response: Float, damping: Float) {
        x.aim(stack.width / 2f, response, damping)
        y.aim(stack.height / 2f, response, damping)
        wide.aim(stack.width.toFloat(), response, damping)
        tall.aim(stack.height.toFloat(), response, damping)
        round.aim(0f, response)
    }

    private fun flightPose() {
        stack.pose(x.value, y.value, wide.value, tall.value, round.value)
        veil.alpha = fog.value
        veil.visibility = if (fog.value > 0f) VISIBLE else INVISIBLE
        if (homeView.visibility == VISIBLE && place != Place.RECENTS) homeView.recede(landed)
        // La liste s'éteint derrière l'appli qui s'ouvre, et s'allume derrière celle qui se range.
        if (recentsView.visibility == VISIBLE) recentsView.alpha = if (place == Place.RECENTS) dim.value else landed
    }

    /** Fondu entre l'accueil et la liste, [pull] finissant le geste. */
    private fun cross(look: () -> Unit) {
        homeView.setLayerType(LAYER_TYPE_HARDWARE, null)
        val step = {
            recentsView.alpha = dim.value
            if (place == Place.HOME) recentsView.translationY = pull.value
            look()
        }
        step()
        animate { dt ->
            dim.step(dt)
            pull.step(dt)
            step()
            !dim.isStill || place == Place.RECENTS && !pull.isStill(0.6f)
        }
    }

    /** Fait glisser l'appli visible jusqu'à sa place depuis [from], [other] sortant de l'autre côté. */
    private fun swipe(from: Float, other: List<Task>, speed: Float = 0f) {
        shift.put(from)
        shift.velocity = speed
        shift.aim(0f, SLIDING)
        slide(from, other)
        animate { dt -> shift.step(dt); slide(shift.value, other); !shift.isStill(0.6f) }
    }

    /** [task] quitte le côte à côte par son bord. */
    private fun part(task: Task) {
        val left = task === pair?.first
        val way = if (left) -(cut + dp(GAP)) else stack.width - cut + dp(GAP)
        shift.put(0f)
        shift.aim(way, SLIDING)
        animate { dt ->
            shift.step(dt)
            task.screen.translationX = shift.value
            divider.translationX = shift.value
            !shift.isStill(2f)
        }
    }

    /** Ramène à sa place ce que le doigt a tiré, l'accueil ou la liste. */
    private fun release(speed: Float) {
        pull.velocity = speed
        pull.aim(0f, 0.36f, 0.8f)
        animate { dt -> pull.step(dt); pulled(pull.value); !pull.isStill(0.6f) }
    }

    private fun pulled(rise: Float) {
        if (place == Place.HOME) homeView.translationY = rise else {
            recentsView.translationY = rise
            recentsView.alpha = (1 + rise / (height * 0.5f)).coerceIn(0f, 1f)
        }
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

    /** Écart entre le bloc et le doigt quand il a été attrapé en plein vol : il se résorbe avec la distance. */
    private val caught = FloatArray(5)
    private var caughtFog = 0f
    private var caughtShift = 0f
    /** Une appli qui s'ouvre n'est pas encore sous le doigt : ce toucher ne lui est pas destiné. */
    private var early = false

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
        return owned || early || super.dispatchTouchEvent(event)
    }

    private fun begin(event: MotionEvent) {
        startX = event.x
        startY = event.y
        val top = height - keyboard - dp(BAND)
        val sides = pair?.takeIf { place == Place.APPS && front in it.toList() }
        owned = event.y >= top
        early = !owned && flying && place == Place.APPS && landed > 0.02f
        // Presque arrivée, la fin du mouvement ne se voit pas.
        if (!owned && !early && place == Place.APPS && moving != null) settle()
        onTrait = owned || event.y >= top - dp(REACH) && abs(event.x - width / 2f) < dp(REACH_WIDTH) / 2
        onDivider = !owned && sides != null && abs(event.x - cut) < dp(GRIP) / 2
        // Tout en bas, le geste appartient à Android ; clavier ouvert, la bande n'est plus contre le bord.
        val free = keyboard > 0 || event.y < height - dp(EDGE)
        drag = if (free && (onTrait || onDivider)) Drag.WATCH else Drag.NONE
        velocity.clear()
        velocity.addMovement(event)
        if (owned) glow(true)
        if (onTrait && place == Place.APPS) front?.let(::unit)?.forEach { it.screen.onLeaving() }
        if (!owned && !early && sides != null) {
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
        holding = false
        grab(dx, dy)
    }

    /** Le doigt attrape l'appli là où elle est, même en plein mouvement. */
    private fun grab(dx: Float, dy: Float) {
        caught.fill(0f)
        caughtFog = 0f
        caughtShift = 0f
        val task = front
        if (drag != Drag.UP || place != Place.APPS || task == null) {
            val at = shift.value
            val sliding = drag == Drag.SIDE && moving != null && !flying && leaving.isEmpty()
            settle()
            if (sliding) caughtShift = at
            return
        }
        val opening = flying && moving != null
        if (!opening) { settle(); startFlight() }
        motor.stop()
        moving = null
        flying = true
        flown = unit(task)
        val now = flight.map { it.value }
        caughtFog = fog.value
        recentsView.visibility = INVISIBLE
        homeView.visibility = VISIBLE
        goHome(task)
        lift(dx, dy)
        flight.forEachIndexed { i, spring -> caught[i] = now[i] - spring.value }
        lift(dx, dy)
    }

    /** L'appli rétrécit sous le doigt, son bas restant dessous. */
    private fun lift(dx: Float, dy: Float) {
        val rise = min(dy, 0f)
        val scale = (1 + rise / height * 0.62f).coerceAtLeast(0.3f)
        val kept = (1 - hypot(dx, rise) / dp(140)).coerceIn(0f, 1f)
        wide.put(stack.width * scale + caught[2] * kept)
        tall.put(stack.height * scale + caught[3] * kept)
        x.put(stack.width / 2f + dx + caught[0] * kept)
        y.put(stack.height + rise - stack.height * scale / 2 + caught[1] * kept)
        round.put(min(1f, -rise / dp(48)) * dp(26) + caught[4] * kept)
        fog.put(caughtFog * kept)
        flightPose()
    }

    /** Le contenu suit le doigt. */
    private fun follow(dx: Float, dy: Float) {
        when (drag) {
            Drag.UP -> {
                val rise = min(dy, 0f)
                if (place == Place.APPS) lift(dx, dy) else {
                    pull.put(if (place == Place.HOME) rise / 6 else rise / 2)
                    pulled(pull.value)
                }
                watchHold(startX + dx, startY + dy, -rise)
            }
            Drag.SIDE -> sideways(dx).let { at -> neighbour(at).let { slide(if (it.isEmpty()) at / 4 else at, it) } }
            Drag.SPLIT -> divider.translationX = (cut + dx).coerceIn(0f, stack.width.toFloat()) - cut
            else -> {}
        }
    }

    private fun sideways(dx: Float) = dx + caughtShift * (1 - abs(dx) / dp(200)).coerceIn(0f, 1f)

    /** Le trait répond au doigt. */
    private fun glow(on: Boolean) {
        trait.animate().scaleX(if (on) 1.12f else 1f).scaleY(if (on) 1.6f else 1f).setDuration(if (on) 90 else 220)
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
        if (owned) glow(false)
        stopDrag()
        val cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
        if (ended == Drag.NONE) return
        val dx = event.x - startX
        val dy = event.y - startY
        if (ended == Drag.WATCH) {
            // Toucher le trait ramène à l'accueil.
            if (owned && !cancelled && event.actionMasked == MotionEvent.ACTION_UP && abs(event.x - width / 2f) < dp(TRAIT_WIDTH) &&
                event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) home()
            return
        }
        velocity.computeCurrentVelocity(1000, dp(6000).toFloat())
        val vx = velocity.xVelocity
        val vy = velocity.yVelocity
        // Lâcher en lançant compte, dans un sens comme dans l'autre.
        fun decided(speed: Float, distance: Float, enough: Float) =
            !cancelled && (speed > dp(FLING) || distance > enough && speed > -dp(FLING))
        when (ended) {
            Drag.UP -> {
                val leave = place != Place.HOME && decided(-vy, -dy, dp(PULL).toFloat())
                val task = front
                when {
                    place != Place.APPS -> if (leave) home() else release(vy / if (place == Place.HOME) 6 else 2)
                    task == null -> settle()
                    else -> {
                        x.velocity = vx
                        y.velocity = vy
                        if (leave) { hideKeyboard(); place = Place.HOME; land(task) } else fly(unit(task), OPENING, 0.9f)
                    }
                }
            }
            Drag.SIDE -> {
                val at = sideways(dx)
                val other = neighbour(at)
                val old = unit(front ?: return settle())
                if (other.isNotEmpty() && decided(if (at < 0) -vx else vx, abs(at), stack.width / 4f)) {
                    front = other.first()
                    hideKeyboard()
                    swipe(at + if (at < 0) span else -span, old, vx)
                } else swipe(if (other.isEmpty()) at / 4 else at, other, if (other.isEmpty()) vx / 4 else vx)
            }
            else -> {
                val at = (cut + dx) / stack.width
                val sides = pair
                if (cancelled || sides == null) return settle()
                shift.put(divider.translationX)
                shift.velocity = vx
                val open = at in CLOSED..1 - CLOSED
                val to = if (open) at.coerceIn(SMALLEST, 1 - SMALLEST) else if (at < CLOSED) 0f else 1f
                shift.aim(stack.width * to - cut, SLIDING)
                atEnd += {
                    if (open) { split = to; stack.requestLayout() } else {
                        // Tirée jusqu'au bord : il ne reste que l'appli la plus large, l'autre reste ouverte.
                        hideKeyboard()
                        pair = null
                        front = if (at < CLOSED) sides.second else sides.first
                    }
                }
                animate { dt -> shift.step(dt); divider.translationX = shift.value; !shift.isStill(1f) }
            }
        }
    }

    /** Les applis ouvertes, cachées ou non : chacune garde toujours sa taille, pleine ou partagée. */
    private inner class Stack : ViewGroup(context) {
        private val shape = RectF()
        private var radius = 0f

        init {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) =
                    outline.setRoundRect(shape.left.toInt(), shape.top.toInt(), shape.right.toInt(), shape.bottom.toInt(), radius)
            }
        }

        /**
         * Montre le bloc dans un rectangle de ce milieu et de cette taille : il rétrécit sans se déformer, et ce qui dépasse
         * est coupé. Jamais de transparence ici : l'image des logiciels Linux est derrière la fenêtre, et ne se fond pas.
         */
        fun pose(x: Float, y: Float, wide: Float, tall: Float, radius: Float) {
            if (width == 0 || height == 0) return
            val scale = max(wide / width, tall / height).coerceAtLeast(0.001f)
            scaleX = scale
            scaleY = scale
            translationX = x - width / 2f
            translationY = y - height / 2f
            val full = scale >= 1f && radius < 0.5f
            val w = min(width.toFloat(), wide / scale)
            val h = min(height.toFloat(), tall / scale)
            shape.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
            this.radius = max(0f, radius) / scale
            clipToOutline = !full
            if (!full) invalidateOutline()
            veil.cover(w, h)
        }

        /** Les touchers passent au travers dès que l'on quitte les applis, même si elles volent encore. */
        override fun dispatchTouchEvent(event: MotionEvent) = place == Place.APPS && super.dispatchTouchEvent(event)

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
            (tasks + leaving).forEach {
                when (it) {
                    pair?.first -> put(it.screen, 0, left)
                    pair?.second -> put(it.screen, right, measuredWidth)
                    else -> put(it.screen, 0, measuredWidth)
                }
            }
            put(divider, left, right)
            veil.place(this)
        }
    }

    /** L'image de l'icône ou de la carte, au-dessus de l'appli qui y entre ou qui en sort. */
    private inner class Veil : View(context) {
        private var face: Bitmap? = null
        private var w = 1
        private var h = 1

        init { visibility = INVISIBLE; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        /** Sans image, du noir : l'appli s'efface dans le fond de l'accueil. */
        fun show(face: Bitmap?, goal: RectF) {
            this.face = face
            w = max(1, goal.width().toInt())
            h = max(1, goal.height().toInt())
            place(parent as ViewGroup)
            invalidate()
        }

        fun place(parent: ViewGroup) {
            val left = (parent.measuredWidth - w) / 2
            val top = (parent.measuredHeight - h) / 2
            layout(left, top, left + w, top + h)
        }

        /** Recouvre un rectangle de [wide] sur [tall] au milieu. */
        fun cover(wide: Float, tall: Float) {
            val scale = max(wide / w, tall / h) * 1.01f
            scaleX = scale
            scaleY = scale
        }

        override fun hasOverlappingRendering() = false

        override fun onDraw(canvas: Canvas) {
            val face = face
            if (face == null) canvas.drawColor(Color.BLACK) else canvas.drawBitmap(face, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), FILTER)
        }
    }

    // Après tout le reste : settle() se sert de ce qui est déclaré plus haut.
    init { settle() }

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

        /** Durée sans bouger qui montre les applis ouvertes, en millisecondes. */
        const val HOLD = 250L

        /** Souplesse des ressorts, en secondes : ouvrir, fermer et réduire, glisser d'une appli à l'autre. */
        const val OPENING = 0.36f
        const val CLOSING = 0.42f
        const val SLIDING = 0.34f
        val FILTER = Paint(Paint.FILTER_BITMAP_FLAG)

        /** Plus petite part de la largeur pour une appli, et part sous laquelle le partage se ferme. */
        const val SMALLEST = 0.3f
        const val CLOSED = 0.15f
    }
}
