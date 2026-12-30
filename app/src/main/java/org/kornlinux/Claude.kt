package org.kornlinux

import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.net.URL

/** L'appli Claude officielle pour Linux et Claude Code, son secours. */
object Claude {
    /**
     * Le défilement suit déjà le doigt : celui de l'appli, qui l'adoucit encore, prendrait du retard.
     * Sans isolation : celle de l'appli ne marche ni dans PRoot ni pour cet utilisateur de Linux. Le dessin se fait sans
     * carte graphique, le trousseau garde la connexion, et les boîtes de fichiers restent celles de l'appli : celles du
     * bureau ont besoin d'un service qui ne marche pas ici.
     */
    const val COMMAND = "claude-desktop --no-sandbox --disable-gpu --disable-smooth-scrolling " +
        "--force-device-scale-factor=\$KORN_SCALE --gtk-version=3 --password-store=gnome-libsecret --xdg-portal-required-version=1000"

    private const val SITE = "https://downloads.claude.ai"
    private const val KEY = "/usr/share/keyrings/claude-desktop-archive-keyring.asc"

    fun isInstalled(linux: Linux) = linux.hasPackage("claude-desktop")

    /**
     * Installe l'écran graphique, l'appli Claude et Claude Code. Bloquant, à appeler hors du fil principal.
     * Claude demande une corbeille : sans libglib2.0-bin, Ubuntu choisit celle de KDE et 170 paquets de plus.
     */
    fun install(linux: Linux, progress: (Float) -> Unit) {
        linux.installPackages(*LinuxScreen.PACKAGES, "ca-certificates", "gnome-keyring", "git", "curl", "libglib2.0-bin") { progress(it * 0.4f) }
        val key = URL("$SITE/claude-desktop/key.asc").openConnection().apply { connectTimeout = 20_000; readTimeout = 20_000 }
        linux.file(KEY).apply { parentFile!!.mkdirs(); writeBytes(key.getInputStream().use { it.readBytes() }) }
        listOf("claude-desktop", "claude-code").forEach {
            linux.file("/etc/apt/sources.list.d/$it.list").writeText("deb [arch=arm64 signed-by=$KEY] $SITE/$it/apt/stable stable main\n")
        }
        linux.installPackages("claude-desktop", "claude-code") { progress(0.4f + it * 0.6f) }
        saveIcon(linux)
    }

    /** L'icône officielle remplace celle fournie en attendant. */
    private fun saveIcon(linux: Linux) {
        val icon = linux.file("/usr/share/icons/hicolor").walk().maxDepth(3)
            .filter { it.extension == "png" && it.name.startsWith("claude") }.maxByOrNull { it.length() } ?: return
        val image = BitmapFactory.decodeFile(icon.path) ?: return
        Handler(Looper.getMainLooper()).post { Apps.saveIcon(Apps.CLAUDE, image) }
    }

    /** Claude Code dans le terminal, dans le dossier [path]. */
    fun openInTerminal(shell: Shell, path: String = "/root/Projets") =
        shell.open(Apps.TERMINAL, "cd '${path.replace("'", "'\\''")}' && claude")

    private var sampledAt = 0L
    private var sampledTime = 0L
    @Volatile private var activeAt = 0L

    /** La dernière réponse de [isWorking], sans rien mesurer : pour le fil principal. KeepAliveService la tient à jour. */
    val busy get() = activeAt.let { it != 0L && SystemClock.elapsedRealtime() - it < 5 * 60_000 }

    /**
     * Vrai tant que Claude calcule : l'écran éteint ne doit alors rien couper. Appelable de n'importe quel fil.
     * shortcut: déduit du temps de processeur, avec 5 min de marge pour les longues réponses, à remplacer si Claude donne un jour son état.
     */
    @Synchronized fun isWorking(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - sampledAt >= 10_000) {
            val time = processorTime()
            // En centièmes de seconde : plus de 3 % d'un cœur depuis la dernière mesure.
            if (time - sampledTime > (now - sampledAt) / 10 * 3 / 100) activeAt = now
            if (time == 0L) activeAt = 0
            sampledAt = now
            sampledTime = time
        }
        return busy
    }

    /** Temps de processeur pris par tous les processus de Claude, zéro s'il n'y en a pas. */
    private fun processorTime() = File("/proc").listFiles { file -> file.name[0].isDigit() }.orEmpty().sumOf { process ->
        runCatching {
            if ("claude" !in File(process, "cmdline").readText().substringBefore('\u0000')) 0L
            // Le nom entre parenthèses peut contenir des espaces : on compte après lui.
            else File(process, "stat").readText().substringAfterLast(") ").split(" ").let { it[11].toLong() + it[12].toLong() }
        }.getOrDefault(0L)
    }

    /** Versions encore téléchargeables, de la plus récente à la plus ancienne. Bloquant. */
    fun versions(linux: Linux): List<String> = buildList {
        linux.run("apt-cache madison claude-desktop") { line -> line.split("|").getOrNull(1)?.trim()?.let { if (it !in this) add(it) } }
    }

    fun currentVersion(linux: Linux): String? {
        var version: String? = null
        linux.run("dpkg-query -W -f='\${Version}\\n' claude-desktop") { if (version == null && it.firstOrNull()?.isDigit() == true) version = it.trim() }
        return version
    }

    /** Met la version choisie. Les mises à jour laissent ensuite une version ancienne en place. Bloquant. */
    fun installVersion(linux: Linux, version: String) = synchronized(Linux.aptLock) {
        linux.run("apt-mark unhold claude-desktop")
        linux.apt("install", "--allow-downgrades", "claude-desktop=$version", progress = {})
        if (version != versions(linux).firstOrNull()) linux.run("apt-mark hold claude-desktop")
    }
}
