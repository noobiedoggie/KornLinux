package org.kornlinux

import android.app.ActivityManager
import android.app.AutomaticZenRule
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.service.notification.Condition
import android.service.notification.ZenPolicy
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Ce qui garde KornLinux et Claude actifs : notification permanente et veille du processeur. */
object KeepAlive {
    /** À appeler quand Linux est prêt. */
    fun start(context: Context) { context.startForegroundService(Intent(context, KeepAliveService::class.java)) }
    fun stop(context: Context) { context.stopService(Intent(context, KeepAliveService::class.java)) }

    /** Comme le bouton « Quitter » de la notification, inaccessible quand les menus d'Android sont bloqués. */
    fun quit(context: Context) { context.startService(Intent(context, KeepAliveService::class.java).setAction(KeepAliveService.QUIT)) }

    /** Android laisse KornLinux travailler écran éteint. */
    fun isUnrestricted(context: Context) =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    fun unrestrictedRequest(context: Context) =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
}

/** Tourne tant que KornLinux est ouvert, même derrière une autre appli ou écran éteint. */
class KeepAliveService : Service() {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private lateinit var wake: PowerManager.WakeLock

    /** Claude peut avoir commencé juste avant : le processeur ne doit pas s'endormir avec l'écran. */
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { executor.execute(::check) }
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Importance basse : ni son ni bulle. Android 13 et plus demande ici l'autorisation d'afficher des notifications.
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.settings_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val quit = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(QUIT), PendingIntent.FLAG_IMMUTABLE)
        startForeground(1, Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_settings_notification)
            .setContentTitle(getString(R.string.settings_running))
            .setContentText(getString(R.string.settings_running_detail))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null as Icon?, getString(R.string.settings_quit), quit).build())
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true).setShowWhen(false).build())
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KornLinux:travail")
        wake.setReferenceCounted(false)
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        executor.scheduleWithFixedDelay(::check, 0, 15, TimeUnit.SECONDS)
    }

    /** Garde le processeur éveillé une minute de plus tant qu'un travail est en cours ; ensuite, il est libéré tout seul. */
    private fun check() {
        val working = runCatching { Claude.isWorking() }.getOrDefault(false)
        if (working || Work.text != null || Installer.progress.isNotEmpty()) wake.acquire(60_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        if (intent?.action == QUIT) {
            getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** KornLinux a été fermé depuis les applis récentes d'Android. */
    override fun onTaskRemoved(intent: Intent?) = stopSelf()

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        executor.shutdownNow()
        wake.release()
        Work.cancel()
        exitWhenClosed(Handler(mainLooper), tries = 10)
        super.onDestroy()
    }

    /**
     * Sans fenêtre, plus rien ne doit tourner : en arrêtant ce processus, Android arrête aussi tous les programmes de Linux.
     * Les applis ont d'abord le temps de se fermer, et une sauvegarde annulée celui d'effacer son fichier.
     */
    private fun exitWhenClosed(main: Handler, tries: Int) {
        main.postDelayed({
            if (getSystemService(ActivityManager::class.java).appTasks.isNotEmpty()) return@postDelayed
            if (Work.text != null && tries > 0) exitWhenClosed(main, tries - 1) else Process.killProcess(Process.myPid())
        }, 1000)
    }

    companion object {
        private const val CHANNEL = "ouvert"
        const val QUIT = "quitter"
    }
}

/** Modes Concentration, Verrouillé et Performances. */
object Modes {
    /** La question d'Android a déjà été posée pour cette visite : ne pas insister après un refus. */
    private var asked = false
    private var shizukuAsked = false
    /** L'accueil est là : avant lui, « Réglages » n'existe pas encore, et dire comment sortir n'aurait pas de sens. */
    private var atHome = false
    /** Du logo à la fermeture. Faux si le démarrage échoue : rien ne doit retenir l'utilisateur sur cet écran. */
    var holding = false

    /** KornLinux passe devant : applique les modes choisis. */
    fun enter(shell: Shell) {
        atHome = true
        focus(shell, shell.options.focus)
        lock(shell)
        if (isLocked(shell.activity)) explain(shell)
        Performance.open(shell)
        SmallKeyboard.enter(shell)
        if (!suggestBattery(shell)) suggestLimit(shell, 60)
    }

    /** KornLinux passe derrière ou se ferme : remet les réglages du téléphone. */
    fun leave(shell: Shell) {
        focus(shell, false)
        Performance.release()
    }

    fun canFocus(context: Context) = context.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted

    /**
     * Active ou coupe une règle « Ne pas déranger » propre à KornLinux. Elle s'ajoute aux réglages du téléphone sans jamais
     * les changer : la couper suffit à retrouver exactement ceux d'avant, même si KornLinux avait été arrêté d'un coup.
     */
    fun focus(shell: Shell, on: Boolean) {
        val context = shell.activity
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!canFocus(context)) return
        runCatching {
            val condition = Condition.newId(context).appendPath("concentration").build()
            val rule = manager.automaticZenRules.keys.firstOrNull() ?: if (!on) return else {
                // Médias et sons système permis : sinon Android couperait aussi le son des vidéos et des jeux.
                val policy = ZenPolicy.Builder().disallowAllSounds().allowCalls(ZenPolicy.PEOPLE_TYPE_ANYONE).allowRepeatCallers(true)
                    .allowAlarms(true).allowMedia(true).allowSystem(true).hideAllVisualEffects().build()
                manager.addAutomaticZenRule(AutomaticZenRule("KornLinux", null, ComponentName(context, MainActivity::class.java),
                    condition, policy, NotificationManager.INTERRUPTION_FILTER_PRIORITY, true))
            }
            manager.setAutomaticZenRuleState(rule, Condition(condition, "KornLinux", if (on) Condition.STATE_TRUE else Condition.STATE_FALSE))
        }.onFailure { shell.linux.log("Concentration : ${it.stackTraceToString()}") }
    }

    fun isLocked(context: Context) =
        context.getSystemService(ActivityManager::class.java).lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE

    /**
     * Rend inaccessibles les menus du haut et le geste du bas, et cache leur barre. Avec Shizuku, sans question ; sinon par
     * l'épinglage d'Android, qui demande confirmation. À rappeler à chaque retour devant : sans effet si c'est déjà fait.
     */
    fun lock(shell: Shell) {
        val activity = shell.activity
        if (!holding || !shell.options.locked || !activity.hasWindowFocus()) return
        when (Performance.state(activity)) {
            Performance.State.READY -> if (!isLocked(activity) || !Performance.isGuarding) Performance.guard(shell) { error ->
                if (error != null) shell.linux.log("Verrouillé, Shizuku : $error")
                if (isLocked(activity)) explain(shell) else if (error != null) pin(shell)
            }
            // Une seule fois par lancement, et seulement si Shizuku tourne : il évite la question d'Android à chaque ouverture.
            Performance.State.REFUSED -> if (shizukuAsked) pin(shell) else {
                shizukuAsked = true
                Performance.request { lock(shell) }
            }
            else -> pin(shell)
        }
    }

    /** Épingle l'écran : Android demande confirmation, une fois par visite. */
    private fun pin(shell: Shell) {
        if (asked || isLocked(shell.activity)) return
        asked = true
        // Android refuse tant que KornLinux n'est pas vraiment devant.
        later(shell, 500) {
            if (!holding || !shell.options.locked) return@later
            runCatching { shell.activity.startLockTask() }.onFailure { shell.linux.log("Verrouillé : $it") }
            remind(shell, 60)
        }
        // Shizuku met parfois quelques secondes à répondre : il prend alors le relais.
        Performance.whenReady { lock(shell) }
    }

    /** Attend la réponse à la question d'Android, qui n'est pas transmise à l'appli. */
    private fun remind(shell: Shell, tries: Int) {
        if (isLocked(shell.activity)) explain(shell) else if (tries > 0) later(shell, 1000) { remind(shell, tries - 1) }
    }

    /** Dit une seule fois comment sortir. */
    private fun explain(shell: Shell) {
        val store = state(shell.activity)
        if (!atHome || store.getBoolean("sortie expliquée", false)) return
        store.edit().putBoolean("sortie expliquée", true).apply()
        shell.notice(shell.activity.getString(R.string.settings_locked_reminder), shell.activity.getString(R.string.settings_ok))
    }

    /** Laisse passer un écran d'Android demandé par l'utilisateur ; tout se reverrouille au retour. */
    fun pause(shell: Shell) {
        asked = false
        if (Performance.release()) return
        if (isLocked(shell.activity)) runCatching { shell.activity.stopLockTask() }.onFailure { shell.linux.log("Verrouillé : $it") }
    }

    fun unlock(shell: Shell) {
        shell.options.locked = false
        pause(shell)
    }

    /** Demande avant de tout fermer : un travail de Claude serait perdu. */
    fun confirmQuit(shell: Shell) = shell.activity.run {
        confirm(getString(if (Claude.busy) R.string.settings_exit_working else R.string.settings_exit_question), getString(R.string.settings_quit)) { quit(shell) }
    }

    /** Ferme KornLinux et tout ce qui tourne dans Linux. */
    fun quit(shell: Shell) {
        pause(shell)
        KeepAlive.quit(shell.activity)
    }

    private fun later(shell: Shell, delay: Long, action: () -> Unit) {
        shell.activity.window.decorView.postDelayed({ if (!shell.activity.isDestroyed) action() }, delay)
    }

    /** Proposé une seule fois, au premier lancement ; ensuite, c'est dans les réglages. Vrai si la question vient d'être posée. */
    private fun suggestBattery(shell: Shell): Boolean {
        val store = state(shell.activity)
        if (store.getBoolean("batterie proposée", false)) return false
        store.edit().putBoolean("batterie proposée", true).apply()
        if (KeepAlive.isUnrestricted(shell.activity)) return false
        shell.activity.confirm(shell.activity.getString(R.string.settings_battery_question), shell.activity.getString(R.string.settings_allow)) {
            runCatching { shell.activity.startActivity(KeepAlive.unrestrictedRequest(shell.activity)) }
        }
        return true
    }

    /** Une question à la fois : celle d'Android sur l'épinglage passe d'abord. */
    private fun suggestLimit(shell: Shell, tries: Int): Unit = later(shell, 2500) {
        if (tries > 0 && shell.options.locked && !isLocked(shell.activity)) suggestLimit(shell, tries - 1)
        else if (shell.activity.hasWindowFocus()) ProcessLimit.suggest(shell)
    }

    /** Ce que KornLinux retient de lui-même, à part des réglages : cela ne va pas dans la sauvegarde. */
    fun state(context: Context): SharedPreferences = context.getSharedPreferences("etat", Context.MODE_PRIVATE)
}
