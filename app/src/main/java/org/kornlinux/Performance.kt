package org.kornlinux

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Réglage d'Android qui arrête les programmes au-delà d'une trentaine, toutes applis confondues. */
private const val PROCESS_LIMIT = "settings_enable_monitor_phantom_procs"

/** Lancé par Shizuku dans un processus à part, avec plus de droits que KornLinux : il ne sait faire que ces actions. */
class PerformanceService : IPerformance.Stub() {
    override fun destroy() = exitProcess(0)
    override fun closeApps() = run("/system/bin/am", "kill-all")
    override fun liftProcessLimit(lifted: Boolean) =
        if (lifted) run("/system/bin/settings", "put", "global", PROCESS_LIMIT, "false")
        else run("/system/bin/settings", "delete", "global", PROCESS_LIMIT)

    private fun run(vararg command: String): String? {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        val code = process.waitFor()
        return if (code == 0 && "xception" !in text) null else "${command.joinToString(" ")} : code $code $text"
    }
}

/** Le mode performances, par Shizuku. Sans Shizuku, KornLinux marche entièrement. */
object Performance {
    enum class State { ABSENT, STOPPED, REFUSED, READY }

    private const val LIFTED = "limite levée"
    private val main = Handler(Looper.getMainLooper())
    private var opened = false

    fun state(context: Context): State = when {
        runCatching { Shizuku.pingBinder() && !Shizuku.isPreV11() }.getOrDefault(false) -> if (isAllowed()) State.READY else State.REFUSED
        opener(context) != null -> State.STOPPED
        else -> State.ABSENT
    }

    /** Ouvre l'appli Shizuku ; null si elle n'est pas installée. */
    fun opener(context: Context) = context.packageManager.getLaunchIntentForPackage(ShizukuProvider.MANAGER_APPLICATION_ID)

    fun isLimitLifted(context: Context) =
        runCatching { Settings.Global.getString(context.contentResolver, PROCESS_LIMIT) == "false" }.getOrDefault(false)

    private fun isAllowed() = runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    /** Demande l'autorisation dans la fenêtre de Shizuku. */
    fun request(then: (Boolean) -> Unit) {
        if (isAllowed()) return then(true)
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(code: Int, result: Int) {
                Shizuku.removeRequestPermissionResultListener(this)
                then(result == PackageManager.PERMISSION_GRANTED)
            }
        }
        Shizuku.addRequestPermissionResultListener(listener, main)
        runCatching { Shizuku.requestPermission(1) }.onFailure { listener.onRequestPermissionResult(1, PackageManager.PERMISSION_DENIED) }
    }

    /** Applique le mode une fois par lancement de KornLinux, dès que Shizuku se présente. */
    fun open(shell: Shell) {
        if (opened) return
        opened = true
        Shizuku.addBinderReceivedListenerSticky(object : Shizuku.OnBinderReceivedListener {
            override fun onBinderReceived() {
                Shizuku.removeBinderReceivedListener(this)
                if (isAllowed()) if (shell.options.performance) activate(shell) else restore(shell)
            }
        }, main)
    }

    /** Ferme les applis d'Android en arrière-plan et lève la limite de programmes. [done] reçoit l'erreur, ou null. */
    fun activate(shell: Shell, done: (String?) -> Unit = {}) = call(shell, "ouverture", { service ->
        val closed = service.closeApps()
        // Déjà levée par l'utilisateur : ce ne sera pas à KornLinux de la remettre.
        val lifted = if (isLimitLifted(shell.activity)) null else service.liftProcessLimit(true).also {
            if (it == null) Modes.state(shell.activity).edit().putBoolean(LIFTED, true).apply()
        }
        closed ?: lifted
    }, done)

    /** Remet la limite d'Android si c'est KornLinux qui l'avait levée. */
    fun restore(shell: Shell) {
        val store = Modes.state(shell.activity)
        if (!store.getBoolean(LIFTED, false) || state(shell.activity) != State.READY) return
        call(shell, "fermeture", { it.liftProcessLimit(false) }) { error -> if (error == null) store.edit().remove(LIFTED).apply() }
    }

    private fun call(shell: Shell, name: String, action: (IPerformance) -> String?, done: (String?) -> Unit) {
        val service = Shizuku.UserServiceArgs(ComponentName(shell.activity.packageName, PerformanceService::class.java.name))
            .daemon(false).processNameSuffix(name).tag(name).version(BuildConfig.VERSION_CODE)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(component: ComponentName, binder: IBinder) {
                thread {
                    val error = runCatching { action(IPerformance.Stub.asInterface(binder)) }.getOrElse { it.toString() }
                    runCatching { Shizuku.unbindUserService(service, this, true) }
                    if (error != null) shell.linux.log("Shizuku, $name : $error")
                    main.post { if (!shell.activity.isDestroyed) done(error) }
                }
            }
            override fun onServiceDisconnected(component: ComponentName) {}
        }
        runCatching { Shizuku.bindUserService(service, connection) }.onFailure { shell.linux.log("Shizuku, $name : $it"); done(it.toString()) }
    }
}
