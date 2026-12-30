package org.kornlinux

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import java.io.FileInputStream
import kotlin.concurrent.thread

/** Messages des logiciels Linux vers KornLinux, une ligne chacun, par un tube dans /tmp. */
@SuppressLint("StaticFieldLeak")
object Bus {
    const val PATH = "/tmp/korn-bus"

    /** Les écrans graphiques ouverts, par nom d'écran X (« :1 »). */
    val screens = mutableMapOf<String, LinuxScreen>()
    private val main = Handler(Looper.getMainLooper())
    private var shell: Shell? = null
    private var listening = false

    fun start(shell: Shell) {
        this.shell = shell
        if (listening) return
        listening = true
        thread(isDaemon = true) {
            runCatching {
                val pipe = shell.linux.file(PATH)
                pipe.delete()
                Os.mkfifo(pipe.path, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
                // Ouvert aussi en écriture : sans cela, la lecture s'arrêterait dès que plus personne n'écrit.
                FileInputStream(Os.open(pipe.path, OsConstants.O_RDWR, 0)).bufferedReader().forEachLine { main.post { handle(it) } }
            }.onFailure { shell.linux.log("Messages de Linux : ${it.stackTraceToString()}") }
        }
    }

    fun stop() { shell = null }

    private fun handle(line: String) {
        val value = line.substringAfter(' ', "")
        when (line.substringBefore(' ')) {
            "module" -> screens[value]?.detectsFields = true
            "texte" -> screens[value]?.onTextField(true)
            "rien" -> screens[value]?.onTextField(false)
            "reduit" -> screens[value]?.onMinimized()
            "ferme" -> screens[value]?.onEmptied()
            "vide" -> screens[value]?.onWindows(false)
            "fenetre" -> screens[value]?.onWindows(true)
            "ouvrir" -> shell?.let { open(it, value) }
        }
    }

    /** Remplace xdg-open : un logiciel Linux demande d'ouvrir une adresse ou un fichier. */
    private fun open(shell: Shell, target: String) {
        val uri = Uri.parse(target)
        val host = uri.host.orEmpty()
        val path = if (target.startsWith("/")) target else uri.path.takeIf { uri.scheme == "file" }
        when {
            path != null -> if (path.endsWith(".html")) shell.open(Apps.BROWSER, path, beside = true) else shell.open(Apps.FILES, path)
            // Fin de la connexion à Claude faite dans Brave.
            uri.scheme == "claude" -> shell.open(Apps.CLAUDE, target)
            uri.scheme != "http" && uri.scheme != "https" -> shell.linux.log("Lien refusé : ${uri.scheme}")
            host == "localhost" || host == "127.0.0.1" -> shell.open(Apps.BROWSER, target, beside = true)
            // La connexion se fait dans le navigateur du téléphone : KornLinux ne voit jamais le mot de passe.
            LOGIN.any { host == it || host.endsWith(".$it") } -> try {
                shell.activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            } catch (_: ActivityNotFoundException) { shell.open(Apps.BROWSER, target) }
            else -> shell.open(Apps.BROWSER, target)
        }
    }

    private val LOGIN = listOf("claude.ai", "claude.com", "anthropic.com", "accounts.google.com")
}
