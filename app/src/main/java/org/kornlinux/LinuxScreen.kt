package org.kornlinux

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.widget.ImageView
import android.widget.OverScroller
import com.termux.x11.ICmdEntryInterface
import com.termux.x11.LorieView
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

/** Un logiciel Linux à fenêtres, Claude compris : son écran graphique, les gestes et le clavier du téléphone. */
@SuppressLint("ViewConstructor")
class LinuxScreen(shell: Shell, app: App, private var argument: String?) : Screen(shell, app) {
    private val linux = shell.linux
    private val isClaude = app.kind == Kind.CLAUDE
    private val command = if (isClaude) Claude.COMMAND else app.target
    private val number = (1..DisplayService.all.size).firstOrNull { ":$it" !in Bus.screens && it !in closing }

    /** Points du téléphone par point de Linux : tout serait minuscule sans agrandir. */
    private val zoom = (resources.displayMetrics.density * 0.8f * shell.options.zoom).let {
        // Un navigateur a besoin d'une largeur d'ordinateur, sinon les sites passent à leur version étroite.
        if (app.id == Apps.BRAVE.id) minOf(it, resources.displayMetrics.run { maxOf(widthPixels, heightPixels) } / BROWSER_WIDTH) else it
    }
    private val scalesItself = (isClaude || app.scales) && shell.options.sharp

    private var server: ICmdEntryInterface? = null
    private val picture = LorieView(context) { surface -> runCatching { server?.windowChanged(surface) } }
    private val gestures = Gestures()
    private val loading = IconView(context)
    /** L'image de l'appli, posée dessus quand la vraie manque : fenêtre qui se réduit ou se ferme, écran qui se rallume. */
    private val frozen = ImageView(context)
    private var shot: Bitmap? = null
    private var shotAt = 0L
    private val main = Handler(Looper.getMainLooper())
    private val keyboard = ImageView(context)
    private var process: Process? = null
    private var visible = false
    private var closed = false
    private var paused = false
    /** Toutes ses fenêtres sont fermées, mais le logiciel tourne encore, comme Claude après la croix. */
    private var windowless = false

    /** Le logiciel dit quand un champ de texte est touché : pas besoin du bouton du clavier. */
    var detectsFields = false
        set(value) { field = value; if (value) keyboard.visibility = GONE }
    private var fieldActive = false
    private var keyboardWanted = false
    private var lastTap = 0L
    /** Dernier toucher tout en haut, là où sont les boutons de la fenêtre. */
    private var lastTitleTap = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val server = ICmdEntryInterface.Stub.asInterface(binder)
            // Attend que le serveur soit prêt.
            thread {
                val fd = runCatching { server.xConnection.detachFd() }.getOrNull()
                post {
                    if (closed) return@post
                    if (fd == null) return@post fail()
                    this@LinuxScreen.server = server
                    picture.attach(fd)
                    if (process == null) launch()
                }
            }
        }

        /** Le serveur s'est arrêté seul : ses logiciels sont perdus avec lui. */
        override fun onServiceDisconnected(name: ComponentName) {
            if (closed) return
            linux.log("${app.name} : écran graphique arrêté")
            if (process == null) fail() else crashed()
        }
    }

    init {
        // Ailleurs, comme dans VS Code, on tape surtout du code : rien à corriger.
        if (isClaude || app.id == Apps.BRAVE.id) picture.keyboardOptions = KeyboardService.PROSE
        addView(gestures)
        addView(frozen.apply { scaleType = ImageView.ScaleType.FIT_XY; visibility = GONE }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(loading.apply { show(app) }, LayoutParams(dp(76), dp(76), Gravity.CENTER))
        addView(keyboard.apply {
            setImageResource(R.drawable.ic_keyboard)
            contentDescription = context.getString(R.string.keyboard)
            scaleType = ImageView.ScaleType.CENTER
            background = surface(24f)
            visibility = GONE
            setOnClickListener { picture.toggleKeyboard() }
        }, LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(12), dp(12)) })
        if (number == null) post { shell.notice(context.getString(R.string.too_many_apps)); shell.close(this) }
        else {
            Bus.screens[":$number"] = this
            val service = Intent(context, DisplayService.all[number - 1].java)
            context.applicationContext.bindService(service, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            pulse()
            postDelayed(::watchPicture, 300)
            // Un serveur qui s'arrête avant d'avoir répondu ne prévient personne.
            postDelayed({ if (!closed && process == null) fail() }, 20_000)
        }
    }

    // Lancement

    private fun environment() = buildMap {
        val scale = if (scalesItself) zoom else 1f
        fun text(value: Float) = "%.2f".format(Locale.ROOT, value)
        put("DISPLAY", ":$number")
        put("KORN_BUS", Bus.PATH)
        put("KORN_SCALE", text(scale))
        if (isClaude || app.scales) {
            // GTK n'agrandit que par nombres entiers ; le reste passe par la taille du texte.
            val whole = scale.toInt().coerceAtLeast(1)
            put("GDK_SCALE", "$whole")
            put("GDK_DPI_SCALE", text(scale / whole))
            put("QT_SCALE_FACTOR", text(scale))
            put("QT_FONT_DPI", "96")
            put("GTK_IM_MODULE", "korn")
            put("GTK_IM_MODULE_FILE", "/usr/local/lib/korn/immodules.cache")
        }
    }

    private fun launch() {
        val argument = argument
        val opened = argument.takeUnless { isClaude && it?.startsWith("/") == true }
        val began = SystemClock.elapsedRealtime()
        val process = linux.start("/usr/local/bin/korn-run", command, *listOfNotNull(opened).toTypedArray(), env = environment())
        this.process = process
        thread {
            val code = process.waitFor()
            val lived = SystemClock.elapsedRealtime() - began
            post {
                if (closed) return@post
                linux.log("${app.name} : code $code après $lived ms")
                when {
                    // Arrêté net par quelqu'un d'autre : presque toujours Android, et réparer l'appli n'y changerait rien.
                    code == 128 + OsConstants.SIGKILL && ProcessLimit.applies(context) -> { ProcessLimit.explain(shell, app); shell.close(this) }
                    code != 0 && lived < 60_000 -> fail()
                    // 128 et plus : arrêté par un signal, donc planté et pas quitté.
                    code >= 128 -> crashed()
                    else -> shell.close(this)
                }
            }
        }
        // Le temps que le logiciel lance tous ses programmes.
        postDelayed(count, 25_000)
        if (isClaude) {
            if (!shell.options.isolationSeen) {
                shell.notice(context.getString(R.string.claude_isolation), context.getString(R.string.understood)) { shell.options.isolationSeen = true }
            }
            if (opened != argument) openFolder(argument!!)
        }
    }

    private val count = object : Runnable {
        override fun run() {
            if (closed || !ProcessLimit.applies(context)) return
            if (visible) ProcessLimit.check(shell)
            postDelayed(this, 60_000)
        }
    }

    private fun fail() {
        if (isClaude) shell.notice(context.getString(R.string.claude_failed), context.getString(R.string.open_in_terminal)) { Claude.openInTerminal(shell) }
        else shell.notice(context.getString(R.string.app_failed, app.name), context.getString(R.string.repair)) { Installer.repair(shell, app) }
        shell.close(this)
    }

    private fun crashed() {
        shell.notice(context.getString(R.string.app_crashed, app.name), context.getString(R.string.reopen)) { shell.open(app) }
        shell.close(this)
    }

    override fun onArgument(argument: String) {
        if (process == null) { this.argument = argument; return }
        if (isClaude && argument.startsWith("/")) return openFolder(argument)
        // Un deuxième lancement transmet le lien ou le fichier au logiciel déjà ouvert, puis s'arrête.
        linux.start("/bin/bash", "-c", "$command \"\$@\"", "korn", argument, env = environment())
    }

    /** L'appli Claude n'a pas de lien officiel pour ouvrir un dossier : le chemin est copié, ou Claude Code l'ouvre. */
    private fun openFolder(path: String) {
        context.copy(path)
        shell.notice(context.getString(R.string.claude_folder), context.getString(R.string.open_in_terminal)) { Claude.openInTerminal(shell, path) }
    }

    /** L'icône respire jusqu'à la première image du logiciel. */
    private fun pulse() {
        if (closed || loading.visibility != VISIBLE) return
        loading.animate().alpha(if (loading.alpha < 1f) 1f else 0.4f).setDuration(700).withEndAction(::pulse)
    }

    private fun watchPicture() {
        if (closed || loading.visibility != VISIBLE) return
        look { drawn ->
            if (!drawn) return@look run { postDelayed(::watchPicture, 150) }
            loading.animate().cancel()
            loading.animate().alpha(0f).scaleX(1.15f).scaleY(1.15f).setDuration(200).withEndAction {
                loading.visibility = GONE
                loading.scaleX = 1f
                loading.scaleY = 1f
            }
        }
    }

    /** Dit si l'écran du logiciel montre quelque chose : un écran vide est tout noir. */
    private fun look(then: (Boolean) -> Unit) {
        val surface = picture.picture.holder.surface
        if (!visible || surface == null || !surface.isValid) return then(false)
        val sample = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888)
        PixelCopy.request(picture.picture, sample, { result ->
            val pixels = IntArray(32 * 16).also { sample.getPixels(it, 0, 32, 0, 0, 32, 16) }
            then(result == PixelCopy.SUCCESS && pixels.any { it and 0xFFFFFF != 0 })
        }, main)
    }

    // Image gardée

    /** Garde une image de l'écran, à la moitié de sa taille : quelques millisecondes, hors du fil principal. */
    override fun onLeaving() {
        val surface = picture.picture.holder.surface
        if (!visible || windowless || frozen.visibility == VISIBLE || loading.visibility == VISIBLE || surface == null || !surface.isValid) return
        val (w, h) = picture.width / 2 to picture.height / 2
        if (w == 0 || h == 0) return
        val image = shot?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        PixelCopy.request(picture.picture, image, { result ->
            if (result == PixelCopy.SUCCESS) { shot = image; shotAt = SystemClock.uptimeMillis() }
        }, main)
    }

    private fun freeze() {
        val image = shot ?: return
        frozen.animate().cancel()
        frozen.alpha = 1f
        frozen.setImageBitmap(image)
        frozen.visibility = VISIBLE
    }

    /** Retire l'image gardée dès que la vraie est là, en fondu. */
    private fun thaw(tries: Int = 25) {
        if (closed || frozen.visibility != VISIBLE) return
        look { drawn ->
            if (!visible) return@look
            if (drawn || tries == 0) frozen.animate().alpha(0f).setDuration(140).withEndAction { frozen.visibility = GONE }
            else postDelayed({ thaw(tries - 1) }, 60)
        }
    }

    // Affichage

    override fun onShow() {
        visible = true
        removeCallbacks(pause)
        if (paused) signal(OsConstants.SIGCONT)
        paused = false
        picture.setActive(true)
        if (windowless) {
            // L'ouvrir une deuxième fois lui fait remontrer sa fenêtre.
            linux.start("/bin/bash", "-c", command, env = environment())
            loading.alpha = 1f
            loading.visibility = VISIBLE
            pulse()
            watchPicture()
        } else if (loading.visibility != VISIBLE) {
            freeze()
            thaw()
        }
    }

    /** Il n'y a pas de barre des tâches : réduire ramène à l'accueil, et la fenêtre est déjà remise pour le retour. */
    fun onMinimized() {
        if (!visible) return
        if (SystemClock.uptimeMillis() - shotAt < 3000) freeze()
        shell.home()
    }

    /** Sa dernière fenêtre vient de partir. Si c'est la croix qui a été touchée, pas besoin d'attendre pour rentrer. */
    fun onEmptied() {
        if (!visible) return
        val now = SystemClock.uptimeMillis()
        if (now - shotAt < 3000) freeze()
        if (now - lastTitleTap < 2000) postDelayed(empty, 300)
    }

    private val empty = Runnable { onWindows(false) }

    fun onWindows(any: Boolean) {
        removeCallbacks(empty)
        val back = any && windowless
        windowless = !any
        if (any) { if (!back) thaw() } else if (visible) shell.home()
    }

    override fun onHide() {
        visible = false
        // Fermée, son ancienne image ne doit pas revenir.
        if (windowless) { frozen.visibility = GONE; shot = null }
        picture.setKeyboardVisible(false)
        picture.setActive(false)
        // Claude continue de travailler ; les autres logiciels s'arrêtent là où ils en sont.
        if (!isClaude) postDelayed(pause, 30_000)
    }

    private val pause = Runnable { paused = true; signal(OsConstants.SIGSTOP) }

    override fun onKeyboard(height: Int) {
        picture.setObscuredBottom(height)
        keyboard.translationY = -height.toFloat()
    }

    /** Changer la taille d'un écran Linux est lent : on attend que le partage de l'écran ne bouge plus. */
    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        removeCallbacks(resize)
        shot = null
        frozen.visibility = GONE
        if (oldWidth == 0) post(resize) else postDelayed(resize, 250)
    }

    private val resize = Runnable {
        // La fenêtre de Claude demande 600 points de large : sur une moitié d'écran, tout rapetisse un peu.
        val fit = if (isClaude) (width / (600 * zoom)).coerceAtMost(1f) else 1f
        picture.setScale(((if (scalesItself) 1f else zoom) * fit * 100).toInt())
        gestures.layoutParams = LayoutParams(width, height)
    }

    // Clavier

    /** Un champ de texte de Linux vient de prendre ou de perdre la main. */
    fun onTextField(active: Boolean) {
        fieldActive = active
        picture.tellKeyboard(KeyboardService.MOVED)
        // Un champ activé sans toucher, comme au lancement ou au changement de page, n'ouvre pas le clavier tout seul.
        if (active) keyboardWanted = SystemClock.uptimeMillis() - lastTap < 700
        followField()
    }

    /** Laisse le temps à un champ de passer la main au suivant sans fermer le clavier. */
    private fun followField() {
        removeCallbacks(applyField)
        postDelayed(applyField, 200)
    }

    private val applyField = Runnable {
        // Sans la main, le clavier ouvert appartient à une autre appli.
        if (visible && picture.isFocused) {
            if (!fieldActive) picture.setKeyboardVisible(false)
            else if (keyboardWanted) { keyboardWanted = false; picture.setKeyboardVisible(true) }
        }
    }

    // Gestes

    private fun movePointer(x: Float, y: Float): FloatArray {
        val point = floatArrayOf(x, y)
        picture.toScreen(point)
        picture.movePointer(point[0], point[1])
        return point
    }

    private fun click(button: Int) { picture.sendButton(button, true); picture.sendButton(button, false); picture.tellKeyboard(KeyboardService.MOVED) }

    /** Fait défiler de ([dx], [dy]) points du téléphone ; un cran de molette vaut environ 53 points de Linux. */
    private fun scroll(dx: Float, dy: Float) = picture.scroll(dx * 120 / (53 * zoom), dy * 120 / (53 * zoom))

    @SuppressLint("ClickableViewAccessibility")
    private inner class Gestures : GestureLayer(context, picture) {
        private val scroller = OverScroller(context)
        private var sideways = false
        private var scrolling = false
        private var flung = 0

        private val fling = object : Runnable {
            override fun run() {
                if (!scroller.computeScrollOffset()) return
                val step = (scroller.currY - flung).toFloat()
                flung = scroller.currY
                if (sideways) scroll(step, 0f) else scroll(0f, step)
                postOnAnimation(this)
            }
        }

        private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                scroller.forceFinished(true)
                scrolling = false
                picture.requestFocus()
                // Avant que le bouton « réduire » ou la croix ne fasse partir la fenêtre.
                if (e.y < dp(TITLE)) onLeaving()
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val y = movePointer(e.x, e.y)[1]
                click(LorieView.BUTTON_LEFT)
                picture.keepVisible(y)
                lastTap = SystemClock.uptimeMillis()
                if (e.y < dp(TITLE)) lastTitleTap = lastTap
                keyboardWanted = true
                if (detectsFields) followField() else if (loading.visibility != VISIBLE) keyboard.visibility = VISIBLE
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (!scrolling) {
                    // Le défilement garde le sens de son début, et agit là où le doigt s'est posé.
                    scrolling = true
                    sideways = abs(dx) > abs(dy)
                    movePointer(e1?.x ?: e2.x, e1?.y ?: e2.y)
                }
                if (sideways) scroll(dx, 0f) else scroll(0f, dy)
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (!scrolling) return false
                flung = 0
                scroller.fling(0, 0, 0, -(if (sideways) vx else vy).toInt(), 0, 0, Int.MIN_VALUE / 2, Int.MAX_VALUE / 2)
                postOnAnimation(fling)
                return true
            }
        }).apply { setIsLongpressEnabled(false) }

        init { picture.setOnTouchListener { _, event -> detector.onTouchEvent(event); true } }

        override fun onRightClick(x: Float, y: Float) { movePointer(x, y); click(LorieView.BUTTON_RIGHT) }

        override fun onGrab(event: MotionEvent): Boolean {
            movePointer(event.x, event.y)
            picture.sendButton(LorieView.BUTTON_LEFT, true)
            return true
        }
        override fun onDrag(event: MotionEvent) { movePointer(event.x, event.y) }
        override fun onDrop(event: MotionEvent, cancelled: Boolean) = picture.sendButton(LorieView.BUTTON_LEFT, false)
    }

    // Fermeture

    /** Android ne donne le numéro d'un processus lancé que dans son texte. */
    private fun signal(signal: Int) {
        val pid = Regex("pid=(\\d+)").find(process.toString())?.groupValues?.get(1)?.toInt() ?: return
        runCatching { Os.kill(pid, signal) }.onFailure { linux.log("${app.name}, signal $signal : $it") }
    }

    override fun onClose() {
        closed = true
        // Un arrêt programmé ici figerait le logiciel pendant qu'il se ferme.
        listOf(pause, resize, applyField, empty, count).forEach { removeCallbacks(it) }
        if (number == null) return
        Bus.screens.remove(":$number")
        closing += number
        if (paused) signal(OsConstants.SIGCONT)
        val process = process
        val service = context.applicationContext
        thread {
            if (process != null) {
                // D'abord poliment, pour que le logiciel enregistre son état ; PRoot n'obéit qu'à SIGQUIT.
                runCatching { Os.kill(linux.file("/tmp/korn-$number/pid").readText().trim().toInt(), OsConstants.SIGTERM) }
                if (!process.waitFor(4, TimeUnit.SECONDS)) signal(OsConstants.SIGQUIT)
                if (!process.waitFor(2, TimeUnit.SECONDS)) signal(OsConstants.SIGKILL)
            }
            main.post { service.unbindService(connection); closing -= number }
        }
    }

    companion object {
        /** Ce qu'il faut à tout logiciel à fenêtres, en plus de ses propres paquets. */
        val PACKAGES = arrayOf("xkb-data", "openbox", "dbus-daemon", "dbus-x11", "adwaita-icon-theme", "fonts-dejavu-core", "fonts-noto-color-emoji")

        /** Largeur de Brave en plein écran : sa barre de côté retirée, une page garde les 1280 de Navigateur. */
        private const val BROWSER_WIDTH = 1332f
        /** Hauteur, en dp, où un logiciel met les boutons de sa fenêtre. */
        private const val TITLE = 64

        /** Numéros d'écran dont le logiciel est encore en train de se fermer. */
        private val closing = mutableSetOf<Int>()
    }
}
