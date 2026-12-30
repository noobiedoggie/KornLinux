package org.kornlinux

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.io.File
import kotlin.concurrent.thread

/**
 * Depuis Android 12, au-delà de 32 programmes lancés par les applis, Android en arrête au hasard. Claude et Brave ouverts ensemble
 * suffisent. Avec Shizuku, [Performance] lève cette limite tout seul ; sinon, c'est un réglage d'Android à changer une fois.
 */
object ProcessLimit {
    /** Prévient un peu avant 32 : les programmes des autres applis du téléphone comptent aussi. */
    private const val NEAR = 26
    private val main = Handler(Looper.getMainLooper())
    private var warned = false
    private var tried = false
    /** L'utilisateur est parti dans les réglages d'Android faire la première étape. */
    private var waiting = false

    /** Vrai si Android peut arrêter les logiciels Linux. */
    fun applies(context: Context) = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !Performance.isLimitLifted(context)

    /** Programmes de Linux en route : Android ne montre à une appli que les siens. Quelques millisecondes. */
    fun count() = File("/proc").listFiles { file -> file.name[0].isDigit() }.orEmpty().count { process ->
        // Vide : un programme fini, que personne n'a encore relevé.
        runCatching { File(process, "cmdline").readText().let { it.isNotEmpty() && !it.startsWith(BuildConfig.APPLICATION_ID) } }.getOrDefault(false)
    }

    /** Prévient, une fois par lancement, quand la limite approche. */
    fun check(shell: Shell) {
        if (warned) return
        thread {
            if (count() >= NEAR) main.post {
                if (warned || shell.activity.isDestroyed) return@post
                warned = true
                fix(shell, shell.activity.getString(R.string.settings_limit_near))
            }
        }
    }

    /** Android vient d'arrêter [app]. */
    fun explain(shell: Shell, app: App) = fix(shell, shell.activity.getString(R.string.settings_limit_killed, app.name))

    private fun fix(shell: Shell, text: String) = shell.notice(text, shell.activity.getString(R.string.settings_limit_fix)) { ask(shell) }

    /** Proposé une seule fois ; ensuite, c'est dans les réglages. */
    fun suggest(shell: Shell) {
        val store = Modes.state(shell.activity)
        if (!applies(shell.activity) || Performance.state(shell.activity) == Performance.State.READY || store.getBoolean("limite proposée", false)) return
        store.edit().putBoolean("limite proposée", true).apply()
        ask(shell)
    }

    /** Lève la limite avec Shizuku ; sinon explique quoi changer et ouvre le bon écran d'Android. */
    fun ask(shell: Shell) {
        val activity = shell.activity
        if (Performance.state(activity) == Performance.State.READY && !tried) {
            tried = true
            return Performance.lift(shell) { error -> if (error != null) ask(shell) }
        }
        // Les options pour les développeurs sont d'abord à activer.
        val developer = isDeveloper(activity)
        val text = if (developer) R.string.settings_limit_question else R.string.settings_limit_developer
        activity.confirm(activity.getString(text), activity.getString(R.string.settings_continue)) {
            waiting = !developer
            val screen = if (developer) Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS else Settings.ACTION_DEVICE_INFO_SETTINGS
            runCatching { activity.startActivity(Intent(screen)) }.onFailure { waiting = false; shell.notice(activity.getString(R.string.settings_no_screen)) }
        }
    }

    /** De retour de la première étape : passe à la seconde. Vrai si la question s'affiche. */
    fun resume(shell: Shell): Boolean {
        if (!waiting) return false
        waiting = false
        if (!isDeveloper(shell.activity) || !applies(shell.activity)) return false
        ask(shell)
        return true
    }

    private fun isDeveloper(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
}
