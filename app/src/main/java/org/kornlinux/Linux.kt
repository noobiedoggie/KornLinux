package org.kornlinux

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Le système Ubuntu : installation, lancement par PRoot et journal d'erreurs. */
class Linux(private val context: Context) {
    private val home = context.filesDir
    /** Racine d'Ubuntu vue d'Android. */
    val root = File(home, "rootfs")
    val projects = File(root, "root/Projets")
    val downloads = File(root, "root/Downloads")
    /** Dossier KornLinux du téléphone, vu dans Linux sous /root/Telephone. */
    val shared = File(Environment.getExternalStorageDirectory(), "KornLinux")
    private val fakeProc = File(home, "proc")
    private val tmp = File(home, "tmp")
    val log = File(home, "journal.txt")
    private val lib = context.applicationInfo.nativeLibraryDir

    val proot = "$lib/libproot.so"
    val prootEnv = arrayOf("PROOT_TMP_DIR=$tmp", "PROOT_LOADER=$lib/libproot-loader.so")

    /**
     * Installe Ubuntu si besoin ; [progress] n'est appelé que dans ce cas. Bloquant : à appeler hors du fil
     * principal. Le verrou évite deux installations à la fois si l'appli est relancée pendant la première.
     */
    fun prepare(progress: (Float) -> Unit) = synchronized(Linux) {
        if (log.length() > 500_000) log.delete()
        tmp.mkdirs()
        writeFakeProc()
        if (!clockStarted) {
            clockStarted = true
            // shortcut: une petite écriture par seconde tant que l'appli vit, à couper en arrière-plan si la batterie en souffre.
            thread(isDaemon = true) {
                while (true) {
                    Thread.sleep(1000)
                    runCatching { writeClock() }.onFailure { log("Compteurs : $it") }
                    // Les logiciels écrivent aussi dans le journal : vidé sans être supprimé, ils continuent dedans.
                    if (log.length() > 2_000_000) FileOutputStream(log).close()
                }
            }
        }
        if (!root.isDirectory) install { progress(it * INSTALL_SHARE) }
        listOf(projects, downloads, File(root, PHONE)).forEach { it.mkdirs() }
        shared.mkdirs()
        copyTools()
        hasPackage("")      // lue ici : le premier toucher d'une icône n'attend pas
        // Sans liste de paquets, « apt install » ne trouve rien. Hors ligne, on réessaiera au prochain lancement.
        if (File(root, "var/lib/apt/lists").list().orEmpty().none { "_Packages" in it }) updatePackages(progress)
    }

    private fun install(progress: (Float) -> Unit) {
        val partial = File(home, "rootfs.partial")
        // rm et pas deleteRecursively(), qui suivrait les liens vers l'extérieur.
        exec("/system/bin/rm", "-rf", partial.path)
        partial.mkdirs()
        val tar = ProcessBuilder("/system/bin/tar", "-xzf", "-", "-C", partial.path)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start()
        val asset = context.assets.openFd("rootfs.bin")
        var done = 0L
        try {
            asset.createInputStream().use { input ->
                tar.outputStream.use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        progress(done.toFloat() / asset.length)
                    }
                }
            }
        } catch (e: IOException) {
            log("Envoi vers tar : $e")
        }
        val code = tar.waitFor()
        if (code != 0) throw IOException("tar s'est arrêté avec le code $code, espace libre : ${home.usableSpace shr 20} Mo")
        nameAndroidGroups(File(partial, "etc/group"))
        // Le dossier final n'existe que si tout est installé.
        if (!partial.renameTo(root)) throw IOException("Impossible de renommer $partial")
    }

    /** Android ajoute ses propres groupes au processus : sans nom, bash affiche un avertissement à chaque session. */
    private fun nameAndroidGroups(file: File) {
        val known = file.readLines().mapNotNull { it.split(":").getOrNull(2) }
        File("/proc/self/status").readLines().first { it.startsWith("Groups:") }
            .removePrefix("Groups:").trim().split(" ").filter { it.isNotEmpty() && it !in known }
            .forEach { file.appendText("android_$it:x:$it:\n") }
    }

    /**
     * Le fichier Android derrière un chemin Linux absolu, et l'inverse. Un chemin venu d'une page web ou d'une autre
     * appli doit en plus être vérifié avec canonicalFile : « .. » n'est pas filtré ici.
     */
    fun file(path: String) = if (path == PHONE || path.startsWith("$PHONE/")) File(shared, path.removePrefix(PHONE)) else File(root, path)
    fun path(file: File): String {
        val inShared = file.startsWith(shared)
        val inside = file.relativeTo(if (inShared) shared else root).path
        return (if (inShared) PHONE else "") + if (inside.isEmpty() && inShared) "" else "/$inside"
    }

    /** Copie dans Ubuntu les fichiers de KornLinux (assets/linux), à chaque nouvelle version de l'appli. */
    private fun copyTools() {
        val stamp = File(home, "outils.txt")
        val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
        if (stamp.exists() && stamp.readText() == version) return
        fun copy(path: String) {
            val children = context.assets.list("linux$path").orEmpty()
            val target = File(root, path)
            if (children.isNotEmpty()) { target.mkdirs(); children.forEach { copy("$path/$it") } }
            else {
                target.delete()
                context.assets.open("linux$path").use { input -> target.outputStream().use { input.copyTo(it) } }
                target.setExecutable(true, false)
            }
        }
        copy("")
        stamp.writeText(version)
    }

    /** Lance [command] dans Ubuntu, en arrière-plan. Sa sortie va au journal, sauf si [output] vaut vrai. */
    fun start(vararg command: String, env: Map<String, String> = emptyMap(), output: Boolean = false): Process {
        val variables = if (env.isEmpty()) emptyArray() else arrayOf("env") + env.map { "${it.key}=${it.value}" }
        return ProcessBuilder(listOf(proot) + arguments(*variables, *command).drop(1)).redirectErrorStream(true).apply {
            if (!output) redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            prootEnv.forEach { environment()[it.substringBefore("=")] = it.substringAfter("=") }
        }.start().apply { outputStream.close() }
    }

    /** Exécute un script bash dans Ubuntu et rend son code. Bloquant. [onLine] reçoit chaque ligne au lieu du journal. */
    fun run(script: String, onLine: ((String) -> Unit)? = null): Int {
        val process = start("/bin/bash", "-c", script, output = onLine != null)
        if (onLine != null) process.inputStream.bufferedReader().forEachLine(onLine)
        return process.waitFor()
    }

    private class Packages(val date: Long, val size: Long, val names: Set<String>)
    @Volatile private var packages = Packages(-1, -1, emptySet())

    /** Vrai si ce paquet Ubuntu est installé. La liste, de plusieurs Mo, n'est relue que si Ubuntu l'a changée. */
    fun hasPackage(name: String): Boolean {
        val status = File(root, "var/lib/dpkg/status")
        val date = status.lastModified()
        val size = status.length()
        packages.takeIf { it.date == date && it.size == size }?.let { return name in it.names }
        val names = mutableSetOf<String>()
        var current = ""
        if (size > 0) status.forEachLine { line ->
            if (line.startsWith("Package: ")) current = line.substring(9)
            // « hold » aussi : une version choisie dans les réglages reste installée, même si Ubuntu ne la met plus à jour.
            else if (line.startsWith("Status: ") && line.endsWith(" ok installed")) names += current
        }
        packages = Packages(date, size, names)
        return name in names
    }

    /**
     * Installe des paquets Ubuntu. Bloquant ; une seule installation à la fois.
     * [progress] avance de 0 à 1 : la première moitié télécharge, la seconde installe.
     */
    fun installPackages(vararg packages: String, progress: (Float) -> Unit = {}) = synchronized(aptLock) {
        apt("update", progress = {})
        // Une installation coupée au milieu bloquerait celle-ci.
        apt("install", "--fix-broken", progress = {})
        apt("install", *packages, progress = progress)
    }

    /** Une commande apt-get, sans question. À appeler avec le verrou [aptLock]. */
    fun apt(vararg command: String, progress: (Float) -> Unit) {
        val lines = ArrayDeque<String>()
        // L'attente du verrou laisse finir un apt lancé à la main dans le terminal.
        val code = run(
            "export DEBIAN_FRONTEND=noninteractive; dpkg --configure -a >/dev/null 2>&1; " +
                "apt-get -y --no-install-recommends -o Acquire::Retries=3 -o DPkg::Lock::Timeout=300 -o APT::Status-Fd=1 " +
                "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold " + command.joinToString(" ") { "'$it'" }
        ) { line ->
            val parts = line.split(":")
            val percent = parts.getOrNull(2)?.toFloatOrNull()
            when {
                parts[0] == "dlstatus" && percent != null -> progress(percent / 200)
                parts[0] == "pmstatus" && percent != null -> progress(0.5f + percent / 200)
                else -> { lines += line; if (lines.size > 60) lines.removeFirst() }
            }
        }
        if (code != 0) throw IOException("apt-get ${command.joinToString(" ")} : code $code\n${lines.joinToString("\n")}")
    }

    private fun updatePackages(progress: (Float) -> Unit) {
        val apt = start("apt-get", "update", "-o", "Acquire::Retries=0", "-o", "Acquire::http::Timeout=15")
        var value = INSTALL_SHARE
        // Pas de limite totale : sur un réseau lent c'est long, et apt abandonne seul un serveur muet.
        while (!apt.waitFor(500, TimeUnit.MILLISECONDS)) {
            value += (1 - value) * 0.02f     // durée inconnue : la barre avance de moins en moins vite
            progress(value)
        }
        log("apt-get update : code ${apt.exitValue()}")
        progress(1f)
    }

    /** Arguments de PRoot, nom du programme compris, pour lancer [command] dans Ubuntu. */
    fun arguments(vararg command: String): Array<String> = buildList {
        add("proot")
        addAll(listOf("--kill-on-exit", "--link2symlink", "--sysvipc", "-L", "-0", "-r", root.path, "-w", "/root"))
        listOf("/dev", "/proc", "/sys", "/dev/urandom:/dev/random", "/proc/self/fd:/dev/fd", "$root/tmp:/dev/shm")
            .forEach { add("-b"); add(it) }
        if (shared.canWrite()) { add("-b"); add("$shared:$PHONE") }
        // Android cache ces fichiers aux applis, mais htop, uptime et d'autres en ont besoin.
        fakeProc.walk().filter { it.isFile }.forEach {
            val real = "/proc/${it.relativeTo(fakeProc)}"
            if (!File(real).canRead()) { add("-b"); add("$it:$real") }
        }
        addAll(listOf(
            "/usr/bin/env", "-i", "HOME=/root", "USER=root", "LOGNAME=root", "SHELL=/bin/bash", "LANG=C.UTF-8",
            "TERM=xterm-256color", "COLORTERM=truecolor", "TMPDIR=/tmp", "BROWSER=/usr/local/bin/xdg-open", "TZ=${TimeZone.getDefault().id}",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games",
        ))
        addAll(command)
    }.toTypedArray()

    private fun writeFakeProc() {
        mapOf(
            "loadavg" to "0.10 0.10 0.10 1/100 1000",
            "version" to "Linux version ${System.getProperty("os.version")} (android) #1 SMP PREEMPT",
            "vmstat" to "nr_free_pages 100000\npgpgin 0\npgpgout 0\npswpin 0\npswpout 0",
            "sys/kernel/cap_last_cap" to "40",
            "sys/fs/inotify/max_user_watches" to "65536",
        ).forEach { (name, text) -> File(fakeProc, name).apply { parentFile!!.mkdirs(); writeText("$text\n") } }
        writeClock()
    }

    /** Le temps passé, en centièmes de seconde et tout en repos : htop en a besoin pour calculer les pourcentages. */
    private fun writeClock() {
        val cpus = Runtime.getRuntime().availableProcessors()
        val ticks = SystemClock.elapsedRealtime() / 10
        val uptime = "%d.%02d".format(Locale.ROOT, ticks / 100, ticks % 100)
        val boot = System.currentTimeMillis() / 1000 - ticks / 100
        mapOf(
            "uptime" to "$uptime $uptime",
            "stat" to "cpu  0 0 0 ${ticks * cpus} 0 0 0 0 0 0\n" +
                (0 until cpus).joinToString("") { "cpu$it 0 0 0 $ticks 0 0 0 0 0 0\n" } +
                "intr 1\nctxt 1\nbtime $boot\nprocesses 1000\nprocs_running 1\nprocs_blocked 0",
        ).forEach { (name, text) ->
            // Renommer évite qu'un programme lise un fichier à moitié écrit.
            File(tmp, "proc-$name").apply { writeText("$text\n"); renameTo(File(fakeProc, name)) }
        }
    }

    private fun exec(vararg command: String) {
        val code = ProcessBuilder(*command).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start().waitFor()
        if (code != 0) throw IOException("${command.joinToString(" ")} : code $code")
    }

    @Synchronized fun log(text: String) = log.appendText("$text\n")

    /** Journal à copier, avec de quoi identifier le téléphone. */
    fun journal(): String {
        val lines = if (log.exists()) log.readText().takeLast(60_000) else ""
        val limit = if (ProcessLimit.applies(context)) "limite d'Android active" else "sans limite"
        return "KornLinux ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} " +
            "(${Build.DISPLAY}) · noyau ${System.getProperty("os.version")} · ${home.usableSpace shr 20} Mo libres · ${ProcessLimit.count()} programmes, $limit\n${exits()}\n$lines"
    }

    /** Les derniers arrêts des processus de KornLinux, et leur raison selon Android. */
    private fun exits() = runCatching {
        context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 8).joinToString("") {
            "Arrêt %tF %<tT · ${it.processName} · raison ${it.reason}, état ${it.status}, ${it.rss shr 10} Mo · ${it.description.orEmpty()}\n".format(it.timestamp)
        }
    }.getOrDefault("")

    companion object {
        private const val PHONE = "/root/Telephone"
        /** Part de la barre de progression prise par l'extraction, le reste étant le téléchargement des listes. */
        private const val INSTALL_SHARE = 0.7f
        private var clockStarted = false
        /** apt refuse deux opérations à la fois. */
        val aptLock = Any()
    }
}
