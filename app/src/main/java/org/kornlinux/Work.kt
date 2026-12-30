package org.kornlinux

import android.os.Handler
import android.os.Looper
import kotlin.concurrent.thread
import kotlin.math.abs

/** Le travail long des réglages : un seul à la fois, et il continue si l'on quitte l'écran. À lancer depuis le fil principal. */
object Work {
    class Cancelled : Exception()

    /** Ce qui est en cours, en une phrase ; null si rien ne tourne. */
    @Volatile var text: String? = null
        private set

    /** De 0 à 1, ou négatif si la durée est inconnue. */
    @Volatile var progress = -1f
        private set
    var cancellable = false
        private set

    /** Appelés à chaque avancée et à la fin. */
    val listeners = mutableSetOf<() -> Unit>()

    @Volatile private var cancelled = false
    private val main = Handler(Looper.getMainLooper())

    /** Fait [work] hors du fil principal, puis appelle [then] sur le fil principal si KornLinux est encore ouvert. */
    fun <T> start(shell: Shell, text: String, cancellable: Boolean = false, work: () -> T, then: (Result<T>) -> Unit) {
        if (isBusy(shell)) return
        this.text = text
        this.cancellable = cancellable
        progress = -1f
        cancelled = false
        changed()
        thread {
            val result = runCatching(work)
            result.exceptionOrNull()?.let { if (it !is Cancelled) shell.linux.log("$text\n${it.stackTraceToString()}") }
            main.post {
                this.text = null
                changed()
                if (!shell.activity.isDestroyed) then(result)
            }
        }
    }

    /** Vrai, avec une phrase à l'écran, si un autre travail n'est pas fini. */
    fun isBusy(shell: Shell): Boolean {
        if (text != null) shell.notice(shell.activity.getString(R.string.settings_busy))
        return text != null
    }

    /** À appeler pendant le travail : note l'avancement, ou s'arrête ici si le travail a été annulé. */
    fun step(value: Float) {
        if (cancelled) throw Cancelled()
        if (abs(value - progress) < 0.005f) return
        progress = value
        main.post { changed() }
    }

    fun cancel() { cancelled = cancellable }

    private fun changed() = listeners.toList().forEach { it() }
}
