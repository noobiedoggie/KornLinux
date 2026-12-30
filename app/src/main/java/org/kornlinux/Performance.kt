package org.kornlinux

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

    override fun keyboard(id: String) = run("/system/bin/ime", "enable", id) ?: run("/system/bin/ime", "set", id)

    /** Android rend tout seul ses menus quand ce jeton disparaît : même un arrêt brutal ne laisse pas le téléphone bloqué. */
    private val token = Binder()

    override fun guard(task: Int): String? {
        val on = task >= 0
        val bar = attempt {
            val type = "com.android.internal.statusbar.IStatusBarService"
            val service = system("statusbar", type)
            listOf("disable" to (if (on) MENUS else 0), "disable2" to (if (on) MENUS_2 else 0)).forEach { (name, flags) ->
                Class.forName(type).getMethod(name, Int::class.java, IBinder::class.java, String::class.java).invoke(service, flags, token, "org.kornlinux")
            }
        }
        val pin = attempt {
            val type = "android.app.IActivityTaskManager"
            val service = system("activity_task", type)
            if (on) Class.forName(type).getMethod("startSystemLockTaskMode", Int::class.java).invoke(service, task)
            else Class.forName(type).getMethod("stopSystemLockTaskMode").invoke(service)
        }
        return pin ?: bar
    }

    /** Un service d'Android, par son nom : ces classes ne sont pas dans l'API publique. */
    private fun system(name: String, type: String): Any {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name)
        return Class.forName("$type\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
    }

    private fun attempt(action: () -> Unit): String? = try { action(); null } catch (e: InvocationTargetException) { e.targetException.toString() } catch (e: Throwable) { e.toString() }

    private companion object {
        /** Ouvrir les menus du haut, accueil, applis récentes, recherche, et ce que montrerait la barre du haut. Retour reste. */
        const val MENUS = 0x00010000 or 0x00020000 or 0x00040000 or 0x00100000 or 0x00200000 or 0x00800000 or 0x01000000 or 0x02000000
        /** Réglages rapides, icônes du système, volet des notifications. */
        const val MENUS_2 = 1 or 2 or 4
    }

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

    // Menus et gestes d'Android

    /** Un seul fil : bloquer et débloquer arrivent dans l'ordre. */
    private val guards = Executors.newSingleThreadExecutor()
    private var guard: IPerformance? = null
    private var binding = false
    /** La tâche à bloquer, ou -1. */
    @Volatile private var guarded = -1

    val isGuarding get() = guarded >= 0 && guard?.asBinder()?.isBinderAlive == true

    /** Bloque les menus et les gestes d'Android, sans question. [done] reçoit l'erreur, ou null. */
    fun guard(shell: Shell, done: (String?) -> Unit) {
        guarded = shell.activity.taskId
        val service = guard
        if (service != null && service.asBinder().isBinderAlive) return guards.execute {
            val error = if (guarded < 0) null else runCatching { service.guard(guarded) }.getOrElse { it.toString() }
            main.post { if (!shell.activity.isDestroyed) done(error) }
        }
        if (binding) return
        binding = true
        val connection = object : ServiceConnection {
            override fun onServiceConnected(component: ComponentName, binder: IBinder) {
                binding = false
                guard = IPerformance.Stub.asInterface(binder)
                if (guarded >= 0) guard(shell, done)
            }
            override fun onServiceDisconnected(component: ComponentName) { binding = false; guard = null }
        }
        runCatching { Shizuku.bindUserService(service("menus"), connection) }.onFailure { binding = false; done(it.toString()) }
    }

    /**
     * Rend les menus et les gestes, et attend que ce soit fait : l'écran d'Android demandé juste après doit pouvoir s'ouvrir.
     * Faux si ce n'est pas Shizuku qui les bloquait.
     */
    fun release(): Boolean {
        val service = guard.takeIf { isGuarding }
        guarded = -1
        return service != null && runCatching { guards.submit { service.guard(-1) }.get(1, TimeUnit.SECONDS) }.isSuccess
    }

    /** Appelle [action] quand Shizuku se présente, s'il se présente. */
    fun whenReady(action: () -> Unit) {
        Shizuku.addBinderReceivedListenerSticky(object : Shizuku.OnBinderReceivedListener {
            override fun onBinderReceived() { Shizuku.removeBinderReceivedListener(this); action() }
        }, main)
    }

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
        whenReady {
            if (!isAllowed()) return@whenReady
            if (shell.options.performance) activate(shell)
            if (shell.options.unlimited) lift(shell) else restore(shell)
        }
    }

    /** Ferme les applis d'Android en arrière-plan. [done] reçoit l'erreur, ou null. */
    fun activate(shell: Shell, done: (String?) -> Unit = {}) = call(shell, "ouverture", { it.closeApps() }, done)

    /** Lève la limite de programmes, sans question. [done] reçoit l'erreur, ou null. */
    fun lift(shell: Shell, done: (String?) -> Unit = {}) {
        // Déjà levée par l'utilisateur : ce ne sera pas à KornLinux de la remettre.
        if (!ProcessLimit.applies(shell.activity)) return done(null)
        call(shell, "limite", { it.liftProcessLimit(true) }) { error ->
            if (error == null) Modes.state(shell.activity).edit().putBoolean(LIFTED, true).apply()
            done(error)
        }
    }

    /** Remet la limite d'Android si c'est KornLinux qui l'avait levée. */
    fun restore(shell: Shell, done: (String?) -> Unit = {}) {
        val store = Modes.state(shell.activity)
        if (!store.getBoolean(LIFTED, false) || state(shell.activity) != State.READY) return done(null)
        call(shell, "fermeture", { it.liftProcessLimit(false) }) { error ->
            if (error == null) store.edit().remove(LIFTED).apply()
            done(error)
        }
    }

    /** Choisit le clavier [id], sans question. [done] reçoit l'erreur, ou null. */
    fun keyboard(shell: Shell, id: String, done: (String?) -> Unit) = call(shell, "clavier", { it.keyboard(id) }, done)

    private fun service(name: String) = Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, PerformanceService::class.java.name))
        .daemon(false).processNameSuffix(name).tag(name).version(BuildConfig.VERSION_CODE)

    private fun call(shell: Shell, name: String, action: (IPerformance) -> String?, done: (String?) -> Unit) {
        val service = service(name)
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
