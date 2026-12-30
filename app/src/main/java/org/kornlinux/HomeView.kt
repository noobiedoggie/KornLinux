package org.kornlinux

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.TextClock
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/** L'accueil : l'heure et les icônes. */
@SuppressLint("ViewConstructor")
class HomeView(private val shell: Shell, private val desk: Desk) : GestureLayer(shell.activity, IconGrid(shell.activity)) {
    private val grid = content as IconGrid
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    // Suit seul le format 12/24 h, et ne se réveille que s'il est visible.
    private val clock = TextClock(context).apply {
        textSize = 28f
        setTextColor(Ui.WHITE)
        fontFeatureSettings = "tnum"        // les chiffres gardent leur place d'une minute à l'autre
        gravity = Gravity.CENTER
        minWidth = dp(140)
        setOnClickListener { shell.open(Apps.SETTINGS) }
    }
    private val plus = ImageView(context).apply {
        setImageResource(R.drawable.ic_desk_add)
        imageTintList = ColorStateList.valueOf(Ui.GREY)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = context.getString(R.string.desk_add)
        setOnClickListener { shell.open(Apps.CATALOG) }
    }
    /** Toujours sous les yeux : en mode Verrouillé, les gestes d'Android ne font pas sortir de KornLinux. */
    private val quit = ImageView(context).apply {
        setImageResource(R.drawable.ic_desk_quit)
        imageTintList = ColorStateList.valueOf(Ui.GREY)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = context.getString(R.string.settings_exit)
        setOnClickListener { Modes.confirmQuit(shell) }
    }
    /** Déplacement à deux doigts, suivi par GestureLayer ; sinon c'est le doigt posé après « Déplacer ». */
    private var grabbed = false
    private var following = false
    private var lastX = 0f
    private var lastY = 0f
    /** Bord touché pendant un déplacement : -1 à gauche, 1 à droite, 0 aucun. */
    private var side = 0

    init {
        addView(clock, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(10) })
        addView(plus, LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.END))
        addView(quit, LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.START))
        grid.onPage = ::invalidate
        sync()
    }

    /** Reprend la liste des applis : les icônes glissent à leur nouvelle place. */
    fun sync() {
        if (grid.lifted != null) return       // refait à la fin du déplacement
        val old = grid.icons.associateBy { it.app.id }
        val now = Apps.all.map { app -> (old[app.id] ?: newIcon()).apply { show(app) } }
        (old.values - now.toSet()).forEach(grid::removeView)
        grid.icons.clear()
        grid.icons += now
        showProgress()
        grid.arrange(animate = isShown)
        invalidate()
    }

    private fun newIcon() = IconView(context).also { icon ->
        icon.pivotX = 0f
        icon.pivotY = 0f
        icon.setOnClickListener { shell.open(icon.app) }
        grid.addView(icon)
    }

    fun showProgress() = grid.icons.forEach { it.progress = Installer.progress[it.app.id] }

    /** Ce qui représente [app] sur la page visible de l'accueil. */
    private fun view(app: App?): View? = when (app?.kind) {
        null -> null
        Kind.SETTINGS -> clock
        Kind.CATALOG -> plus
        else -> grid.icons.find { it.app.id == app.id }?.takeIf { it.x - grid.scrollX in 0f..width.toFloat() }
    }

    /** L'image de son icône, si elle est visible. */
    fun face(app: App): Bitmap? = (view(app) as? IconView)?.face

    /** Cache l'icône de [app] pendant que son écran y rentre ou en sort ; nul : elles sont toutes là. */
    fun away(app: App?) {
        hidden?.alpha = 1f
        hidden = view(app)?.apply { alpha = 0f }
    }
    private var hidden: View? = null

    /** L'accueil derrière une appli, à 0 : plus petit et plus sombre. À 1, il est à sa place. */
    fun recede(t: Float) {
        scaleX = 0.88f + 0.12f * t
        scaleY = scaleX
        alpha = 0.2f + 0.8f * t
    }

    /** Où se trouve [app] sur l'accueil : son écran en sort et y retourne. */
    fun anchor(app: App?): RectF {
        val view = view(app)
        val left = if (view is IconView) view.x - grid.scrollX else view?.x ?: -1f
        if (view == null) return RectF(width / 2f - dp(28), height / 2f - dp(28), width / 2f + dp(28), height / 2f + dp(28))
        return RectF(left, view.y, left + view.width, view.y + view.height)
    }

    override fun onRightClick(x: Float, y: Float) {
        val icon = grid.iconAt(x, y) ?: return
        val app = icon.app
        val idle = app.id !in Installer.progress
        popup(x, y, app.name, buildList {
            fun item(label: Int, action: () -> Unit) = add(Item(context.getString(label), action))
            item(R.string.desk_move) { grid.lift(icon) }
            if (idle && desk.isOpen(app)) item(R.string.desk_restart) { desk.restart(app) }
            if (idle && desk.hasOther(app)) item(R.string.desk_beside) { shell.open(app, beside = true) }
            if (idle && (app.kind == Kind.CLAUDE || app.packages.isNotEmpty())) item(R.string.desk_repair) { Installer.repair(shell, app) }
            if (app.kind !in BASE) item(R.string.desk_remove) { Installer.remove(shell, app) }
        })
    }

    // Déplacer une icône

    override fun onGrab(event: MotionEvent): Boolean {
        grid.lift(grid.iconAt(event.x, event.y) ?: return false)
        grabbed = true
        return true
    }
    override fun onDrag(event: MotionEvent) = drag(event.x, event.y)
    override fun onDrop(event: MotionEvent, cancelled: Boolean) { grabbed = false; if (cancelled) cancelMove() else drop() }

    /** Après « Déplacer », l'icône détachée suit le doigt suivant, où qu'il se pose. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (grid.lifted == null || grabbed) return super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { following = true; drag(event.x, event.y) }
            MotionEvent.ACTION_MOVE -> if (following) drag(event.x, event.y)
            MotionEvent.ACTION_UP -> if (following) drop()
            MotionEvent.ACTION_CANCEL -> cancelMove()
        }
        return true
    }

    private fun drag(x: Float, y: Float) {
        if (grid.lifted == null) return
        lastX = x
        lastY = y
        grid.carry(x, y)
        val edge = if (x < dp(48)) -1 else if (x > width - dp(48)) 1 else 0
        if (edge == side) return
        side = edge
        removeCallbacks(turn)
        if (edge != 0) postDelayed(turn, TURN_DELAY)
    }

    private val turn: Runnable = object : Runnable {
        override fun run() {
            if (grid.lifted == null || !grid.showPage(grid.page + side)) return
            grid.carry(lastX, lastY)
            postDelayed(this, 2 * TURN_DELAY)
        }
    }

    private fun drop() {
        val icon = endMove() ?: return
        Apps.move(icon.app, grid.icons.indexOf(icon))
        sync()      // la liste a pu changer pendant le déplacement
    }

    /** Remet l'icône en cours de déplacement à sa place. */
    fun cancelMove() { if (endMove() != null) sync() }

    private fun endMove(): IconView? {
        removeCallbacks(turn)
        side = 0
        following = false
        return grid.lifted?.also { it.translationZ = 0f; grid.lifted = null }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (grid.pages < 2) return
        val step = dp(12)
        val unit = resources.displayMetrics.density
        dot.color = Ui.WHITE
        repeat(grid.pages) {
            // Le point de la page qui arrive grossit avec elle.
            val near = (1 - abs(grid.position - it)).coerceIn(0f, 1f)
            dot.alpha = (110 + 145 * near).toInt()
            canvas.drawCircle(width / 2f + step * (it - (grid.pages - 1) / 2f), height - 8 * unit, (2 + near) * unit, dot)
        }
    }

    private companion object {
        /** Les quatre applis de base ne se suppriment pas. */
        val BASE = setOf(Kind.CLAUDE, Kind.BROWSER, Kind.TERMINAL, Kind.FILES)
        const val TURN_DELAY = 500L
    }
}

/** Les pages d'icônes, toutes de la même taille : la plus grande qui tient avec des marges égales. */
class IconGrid(context: Context) : ViewGroup(context) {
    /** Dans l'ordre affiché. */
    val icons = mutableListOf<IconView>()
    /** Icône détachée, en cours de déplacement. */
    var lifted: IconView? = null
    var onPage: () -> Unit = {}
    var page = 0
        private set
    val pages get() = ((icons.size + PAGE - 1) / PAGE).coerceAtLeast(1)

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val smooth = DecelerateInterpolator()
    private val speed = VelocityTracker.obtain()
    private val scroll = Spring()
    private val motor = Motor { dt ->
        scroll.step(dt)
        val still = scroll.isStill(0.5f)
        scrollX = (if (still) scroll.target else scroll.value).roundToInt()
        !still
    }
    /** Page affichée, à virgule pendant un glissement. */
    val position get() = if (width == 0) 0f else scrollX.toFloat() / width
    private var columns = 3
    private var rows = 1
    private var size = 0
    private var gap = 0f
    private var top = 0f
    private var startX = 0f
    private var startScroll = 0
    /** Attrapée en plein mouvement, une page ne laisse pas toucher ses icônes. */
    private var caught = false

    /** Calcule la grille et y place chaque icône. */
    fun arrange(animate: Boolean) {
        if (width == 0) return
        val count = icons.size
        columns = when { count <= 3 -> 3; count <= 8 -> 4; count <= 15 -> 5; else -> 6 }
        rows = ((min(count, PAGE) + columns - 1) / columns).coerceAtLeast(1)
        val room = width - 2f * dp(SIDE)
        val tall = height - dp(TOP) - dp(BOTTOM)
        size = min(room / (columns + (columns + 1) * GAP), tall / (rows + (rows + 1) * GAP)).toInt().coerceAtLeast(dp(SMALLEST))
        // À la taille minimale, les marges cèdent un peu pour que tout rentre.
        gap = minOf(size * GAP, (room - columns * size) / (columns + 1), (tall - rows * size).toFloat() / (rows + 1)).coerceAtLeast(0f)
        top = dp(TOP) + (tall - rows * size - (rows - 1) * gap) / 2
        icons.forEachIndexed { i, icon -> if (icon !== lifted) place(icon, i, animate) }
        if (page >= pages) showPage(pages - 1)
    }

    /** Glisse et change de taille par l'échelle : la vraie taille change d'un coup, sans que cela se voie. */
    private fun place(icon: IconView, index: Int, animate: Boolean) {
        val x = left(index)
        val y = top + index % PAGE / columns * (size + gap)
        icon.animate().cancel()
        if (icon.width == 0) {      // une nouvelle icône grandit sur place
            icon.translationX = x + size / 2f
            icon.translationY = y + size / 2f
        }
        val scale = icon.width * icon.scaleX / size
        // Tout de suite : un second changement avant le prochain affichage doit partir de la bonne taille.
        icon.layout(0, 0, size, size)
        if (animate) {
            icon.scaleX = scale
            icon.scaleY = scale
            icon.animate().translationX(x).translationY(y).scaleX(1f).scaleY(1f).setDuration(220).interpolator = smooth
        } else {
            icon.translationX = x
            icon.translationY = y
            icon.scaleX = 1f
            icon.scaleY = 1f
        }
    }

    /** Bord gauche de la place [index]. La dernière ligne est centrée. */
    private fun left(index: Int): Float {
        val inLine = lineSize(index)
        val lineWidth = inLine * size + (inLine - 1) * gap
        return index / PAGE * width + (width - lineWidth) / 2 + index % PAGE % columns * (size + gap)
    }

    private fun lineSize(index: Int): Int {
        val lineStart = index - index % PAGE % columns
        return min(columns, min(icons.size, (index / PAGE + 1) * PAGE) - lineStart)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = icons.forEach { it.layout(0, 0, size, size) }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        motor.stop()
        arrange(animate = false)
        scrollTo(page * w, 0)
    }

    fun iconAt(x: Float, y: Float) = icons.find { x + scrollX - it.x in 0f..size.toFloat() && y - it.y in 0f..size.toFloat() }

    // Déplacement d'une icône

    fun lift(icon: IconView) {
        lifted = icon
        icon.translationZ = 1f      // au-dessus des autres
        val grown = size * (LIFT - 1) / 2
        icon.animate().translationXBy(-grown).translationYBy(-grown).scaleX(LIFT).scaleY(LIFT).setDuration(150).interpolator = smooth
    }

    /** L'icône détachée se centre sous le doigt et les autres s'écartent. */
    fun carry(x: Float, y: Float) {
        val icon = lifted ?: return
        icon.animate().cancel()
        icon.scaleX = LIFT
        icon.scaleY = LIFT
        icon.translationX = x + scrollX - size * LIFT / 2
        icon.translationY = y - size * LIFT / 2
        val last = min(icons.size, (page + 1) * PAGE) - 1
        val line = ((y - top + gap / 2) / (size + gap)).toInt().coerceIn(0, last % PAGE / columns)
        val lineStart = page * PAGE + line * columns
        val column = ((x + scrollX - left(lineStart) + gap / 2) / (size + gap)).toInt().coerceIn(0, lineSize(lineStart) - 1)
        val to = lineStart + column
        if (icons[to] === icon) return
        icons.remove(icon)
        icons.add(to, icon)
        arrange(animate = true)
    }

    override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
        super.onScrollChanged(x, y, oldX, oldY)
        lifted?.let { it.translationX += x - oldX }     // elle reste sous le doigt
        onPage()
    }

    // Pages

    /** Glisse vers la page [to] à partir de la vitesse du doigt ; faux si elle n'existe pas. */
    fun showPage(to: Int, from: Float = 0f): Boolean {
        if (to !in 0 until pages) return false
        page = to
        onPage()
        scroll.put(scrollX.toFloat())
        scroll.velocity = from
        scroll.aim(to * width.toFloat(), 0.36f)
        motor.start()
        return true
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) start(event)
        return caught || event.actionMasked == MotionEvent.ACTION_MOVE && pages > 1 && abs(event.x - startX) > slop
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (pages < 2) return true
        if (event.actionMasked != MotionEvent.ACTION_DOWN) speed.addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (!caught) start(event)
            MotionEvent.ACTION_MOVE -> {
                motor.stop()
                val at = startScroll + startX - event.x
                val inside = at.coerceIn(0f, (pages - 1) * width.toFloat())
                // Au bout, la page résiste.
                scrollX = (inside + (at - inside) / 3).roundToInt()
            }
            MotionEvent.ACTION_UP -> {
                speed.computeCurrentVelocity(1000, dp(4000).toFloat())
                val pace = -speed.xVelocity
                val moved = startX - event.x
                val turn = when {
                    abs(pace) > dp(300) -> sign(pace).toInt()
                    abs(moved) > width / 3 -> sign(moved).toInt()
                    else -> 0
                }
                showPage((page + turn).coerceIn(0, pages - 1), pace)
            }
            MotionEvent.ACTION_CANCEL -> showPage(page)
        }
        return true
    }

    private fun start(event: MotionEvent) {
        caught = motor.isRunning && abs(scroll.value - scroll.target) > slop
        if (caught) motor.stop()
        startX = event.x
        startScroll = scrollX
        speed.clear()
        speed.addMovement(event)
    }

    private companion object {
        /** Icônes par page. */
        const val PAGE = 24
        /** Marge entre les icônes, en part de leur taille. */
        const val GAP = 0.25f
        const val LIFT = 1.12f
        // En dp : plus petite icône, place de l'heure en haut, du repère de page en bas, des boutons sur les côtés.
        const val SMALLEST = 56
        const val TOP = 62
        const val BOTTOM = 16
        const val SIDE = 56
    }
}
