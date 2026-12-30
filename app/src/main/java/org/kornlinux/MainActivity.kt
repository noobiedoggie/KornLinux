package org.kornlinux

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Insets
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowInsetsController
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import kotlin.concurrent.thread

class MainActivity : Activity(), Shell {
    override val activity get() = this
    override lateinit var linux: Linux
    override lateinit var options: Options
    private lateinit var stage: FrameLayout
    private var desk: Desk? = null
    private var glitchSound: MediaPlayer? = null
    private var notice: View? = null
    private val results = mutableMapOf<Int, (Int, Intent?) -> Unit>()
    private val permissions = mutableMapOf<Int, (Boolean) -> Unit>()
    private var nextRequest = 1

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        linux = Linux(applicationContext)
        options = Options(applicationContext)
        logCrashes()
        Apps.load(this)
        stage = FrameLayout(this)
        setContentView(stage)
        goFullscreen()
        // Le dossier partagé avec le téléphone en a besoin ; refusé, KornLinux marche sans lui.
        requestPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) { start(withIntro = true) }
    }

    private fun start(withIntro: Boolean) {
        val logo = LogoView(this)
        show(logo)
        logo.appear()
        if (withIntro) playGlitch()
        Modes.holding = true
        Modes.lock(this)
        val began = SystemClock.uptimeMillis()
        thread {
            val error = runCatching {
                val firstLaunch = !linux.root.isDirectory
                linux.prepare { value -> logo.post { logo.progress = if (firstLaunch) value * LINUX_SHARE else value } }
                if (firstLaunch) {
                    // Sans réseau, l'accueil s'ouvre quand même : toucher Claude relancera son installation.
                    runCatching { Claude.install(linux) { value -> logo.post { logo.progress = LINUX_SHARE + value * (1 - LINUX_SHARE) } } }
                        .onFailure { linux.log(it.stackTraceToString()) }
                }
                Thread.sleep((began + LogoView.DURATION - SystemClock.uptimeMillis()).coerceAtLeast(0))
            }.exceptionOrNull()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (error == null) showDesk() else {
                    linux.log(error.stackTraceToString())
                    showError(R.string.error_install)
                }
            }
        }
    }

    private fun showDesk() {
        KeepAlive.start(this)
        Bus.start(this)
        val desk = Desk(this, ::create)
        this.desk = desk
        // Le logo s'efface en grandissant un peu, et l'accueil arrive derrière lui.
        val logo = stage.getChildAt(0)
        stage.addView(desk, 0)
        logo.animate().alpha(0f).scaleX(1.12f).scaleY(1.12f).setDuration(280).setInterpolator(SMOOTH).withEndAction { stage.removeView(logo) }
        desk.arrive()
        stage.requestApplyInsets()
        Modes.enter(this)
        handle(intent)
    }

    private fun create(app: App, argument: String?): Screen = when (app.kind) {
        Kind.CLAUDE, Kind.DESKTOP -> LinuxScreen(this, app, argument)
        Kind.BROWSER, Kind.WEB -> BrowserScreen(this, app, argument)
        Kind.TERMINAL, Kind.TOOL -> TerminalScreen(this, app, argument)
        Kind.FILES -> FilesScreen(this, app, argument)
        Kind.CATALOG -> CatalogScreen(this, app, argument)
        Kind.SETTINGS -> SettingsScreen(this, app, argument)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (desk != null) handle(intent)
    }

    /** Retour de connexion de Claude, ou fichiers partagés par une autre appli. */
    private fun handle(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme == "claude" }?.let { open(Apps.CLAUDE, it.toString()) }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> Sharing.receive(this, intent)
        }
        // Une rotation ou un retour ne doit pas traiter deux fois la même demande.
        setIntent(Intent(this, javaClass))
    }

    // Shell

    override fun open(app: App, argument: String?, beside: Boolean) { desk?.open(app, argument, beside) }
    override fun close(screen: Screen) { desk?.close(screen) }
    override fun home() { desk?.home() }

    override fun notice(text: String, label: String?, action: () -> Unit) {
        notice?.let(::dismiss)
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = surface(16f)
            setPadding(dp(18), dp(8), dp(8), dp(8))
            minimumHeight = dp(56)
            addView(label(text), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, 1f))
            if (label != null) addView(button(label) { dismiss(this); action() })
            else setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnClickListener { dismiss(this) }
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        notice = row
        stage.addView(row, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = stage.dp(if (openKeyboard > 0) 12 else 48) + openKeyboard     // jamais caché derrière le clavier
        })
        row.alpha = 0f
        row.scaleX = 0.94f
        row.scaleY = 0.94f
        row.translationY = row.dp(28).toFloat()
        row.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(320).interpolator = SMOOTH
        row.postDelayed({ dismiss(row) }, if (label == null) 4000 else 10_000)
    }

    private fun dismiss(row: View) {
        if (notice === row) notice = null
        if (!row.isEnabled || row.parent == null) return
        row.isEnabled = false       // un second toucher pendant qu'elle part ne compte pas
        row.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).translationY(row.dp(16).toFloat()).setDuration(180).setInterpolator(SMOOTH)
            .withEndAction { stage.removeView(row) }
    }

    /** Un écran d'une autre appli ne s'ouvre pas tant que KornLinux est verrouillé ; ceux qui répondent s'ouvrent par-dessus. */
    override fun startActivityForResult(intent: Intent, request: Int, options: Bundle?) {
        if (request < 0) Modes.pause(this)
        @Suppress("DEPRECATION") super.startActivityForResult(intent, request, options)
    }

    override fun startForResult(intent: Intent, then: (Int, Intent?) -> Unit) {
        results[nextRequest] = then
        @Suppress("DEPRECATION") startActivityForResult(intent, nextRequest++)
    }

    @Deprecated("L'API AndroidX demanderait une dépendance de plus")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) { results.remove(request)?.invoke(result, data) }

    override fun requestPermission(permission: String, then: (Boolean) -> Unit) {
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return then(true)
        permissions[nextRequest] = then
        requestPermissions(arrayOf(permission), nextRequest++)
    }

    override fun onRequestPermissionsResult(request: Int, names: Array<String>, results: IntArray) {
        permissions.remove(request)?.invoke(results.firstOrNull() == PackageManager.PERMISSION_GRANTED)
    }

    // Écrans de démarrage et d'erreur

    private fun showError(message: Int) {
        Modes.holding = false
        Modes.pause(this)
        val logo = LogoView(this)
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_error) })
            addView(label(getString(message)).apply { setPadding(dp(16), 0, dp(16), 0) })
            addView(button(getString(R.string.retry)) { start(withIntro = false) })
            addView(View(context), dp(16), 0)
            addView(button(getString(R.string.copy_log)) { copy(linux.journal()) })
        }
        show(logo)
        stage.addView(row, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        logo.glitch()
        getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createWaveform(longArrayOf(0, 60, 80, 60), -1))
    }

    private fun show(view: View) {
        stage.removeAllViews()
        stage.addView(view)
    }

    /** Son système : il suit le volume du téléphone, et se tait en mode silencieux ou vibreur. */
    private fun playGlitch() {
        if (getSystemService(AudioManager::class.java).ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        val sound = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        glitchSound = MediaPlayer.create(this, R.raw.glitch, sound, AudioManager.AUDIO_SESSION_ID_GENERATE)?.apply {
            setOnCompletionListener { it.release() }
            start()
        }
    }

    // Plein écran

    /** Barres d'Android cachées : un glissement les montre, un second les ouvre. */
    private fun goFullscreen() {
        window.setDecorFitsSystemWindows(false)
        stage.setOnApplyWindowInsetsListener { view, insets ->
            val used: Insets = insets.getInsets(WindowInsets.Type.displayCutout())
            val corners = view.dp(20)     // coins arrondis de l'écran
            view.setPadding(maxOf(used.left, corners), used.top, maxOf(used.right, corners), used.bottom)
            desk?.let {
                it.keyboard(keyboard(insets))
                if (insets.isVisible(WindowInsets.Type.ime())) SmallKeyboard.suggest(this)
            }
            // Certains téléphones remettent les barres après un message ou une question d'Android.
            if (insets.isVisible(WindowInsets.Type.statusBars()) || insets.isVisible(WindowInsets.Type.navigationBars())) view.postDelayed(::hideBars, 150)
            WindowInsets.CONSUMED
        }
        stage.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(DISPATCH_MODE_STOP) {
            private var moving: WindowInsetsAnimation? = null
            override fun onPrepare(animation: WindowInsetsAnimation) {
                if (animation.typeMask and WindowInsets.Type.ime() == 0) return
                moving = animation
                desk?.holdKeyboard()
            }
            override fun onProgress(insets: WindowInsets, running: List<WindowInsetsAnimation>): WindowInsets {
                if (moving != null) desk?.followKeyboard(keyboard(insets))
                return insets
            }
            override fun onEnd(animation: WindowInsetsAnimation) {
                if (animation !== moving) return
                moving = null
                desk?.followKeyboard(null)
            }
        })
        display?.supportedModes?.filter { it.physicalWidth == display!!.mode.physicalWidth }?.maxByOrNull { it.refreshRate }
            ?.let { window.attributes = window.attributes.apply { preferredDisplayModeId = it.modeId } }
        hideBars()
    }

    private val openKeyboard get() = stage.rootWindowInsets?.let(::keyboard) ?: 0

    /** Hauteur prise par le clavier au bas du bureau. */
    private fun keyboard(insets: WindowInsets) =
        (insets.getInsets(WindowInsets.Type.ime()).bottom - insets.getInsets(WindowInsets.Type.displayCutout()).bottom).coerceAtLeast(0)

    private fun hideBars() {
        window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        hideBars()
        // La suite d'un réglage commencé dans Android d'abord : le verrou attend que sa question se referme.
        val asks = away && (SmallKeyboard.resume(this) || ProcessLimit.resume(this))
        away = false
        if (!asks) Modes.lock(this)
    }

    /** Un écran d'Android est passé devant. Une fenêtre qui se ferme rend aussi la main, mais ce n'est pas un retour. */
    private var away = false

    override fun onPause() {
        away = true
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        desk?.let { it.active(true); Modes.enter(this) }
    }

    override fun onStop() {
        desk?.active(false)
        Modes.leave(this)
        super.onStop()
    }

    override fun onDestroy() {
        Modes.holding = false
        desk?.closeAll()
        Bus.stop()
        KeepAlive.stop(this)
        super.onDestroy()
    }

    /** Retour agit dans l'appli ouverte, mais ne ferme jamais KornLinux. */
    @Deprecated("Suffisant tant que targetSdk vaut 28")
    override fun onBackPressed() { desk?.back() }

    private fun logCrashes() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            linux.log("Plantage :\n${error.stackTraceToString()}")
            previous?.uncaughtException(thread, error)
        }
    }

    companion object {
        /** Part de la barre de progression du premier lancement prise par Linux, le reste étant Claude. */
        const val LINUX_SHARE = 0.3f
        /** Part vite, arrive en douceur. */
        val SMOOTH = PathInterpolator(0.2f, 0f, 0f, 1f)
    }
}
