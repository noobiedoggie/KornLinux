package org.kornlinux

import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Installe et supprime les applis de l'accueil. À utiliser depuis le fil principal. */
object Installer {
    /** Avancement de 0 à 1 des installations en cours, par identifiant d'appli. */
    val progress = mutableMapOf<String, Float>()

    /** Appelés à chaque avancée. */
    val listeners = mutableSetOf<() -> Unit>()

    /** [added] : l'icône vient d'arriver sur l'accueil et n'a encore jamais servi. */
    private class Job(val shell: Shell, val app: App, val added: Boolean, val repair: Boolean, val done: () -> Unit) {
        var shown = 0f
        @Volatile var cancelled = false
    }

    private val main = Handler(Looper.getMainLooper())
    /** Ubuntu n'installe qu'une chose à la fois : le reste attend son tour. */
    private val queue = Executors.newSingleThreadExecutor()
    private val jobs = mutableMapOf<String, Job>()
    private val failed = mutableListOf<Job>()

    /** Ajoute [app] à l'accueil puis installe ce qu'il lui faut en arrière-plan. */
    fun install(shell: Shell, app: App, done: () -> Unit = {}) {
        if (app.id in jobs) return
        val added = app.kind != Kind.CLAUDE && (Apps.find(app.id) == null || failed.any { it.app.id == app.id && it.added })
        Apps.add(app)
        if (hasOwnIcon(app) && app.id != Apps.BRAVE.id && !Apps.iconFile(app).exists()) Apps.saveIcon(app, AppIcons.letter(shell.activity, app))
        if (isReady(shell, app)) { findIcon(shell, app); done() } else start(Job(shell, app, added, repair = false, done))
    }

    /** Réinstalle ce dont [app] a besoin, pour une appli bloquée ou abîmée. Ses fichiers sont gardés. */
    fun repair(shell: Shell, app: App) {
        if (app.id in jobs) return
        if (app.kind == Kind.CLAUDE || app.kind == Kind.TOOL || app.kind == Kind.DESKTOP) start(Job(shell, app, added = false, repair = true) {})
        else findIcon(shell, app)
    }

    /** Demande confirmation, retire [app] de l'accueil et libère la place. */
    fun remove(shell: Shell, app: App) {
        val activity = shell.activity
        val text = when {
            app.packages.isNotEmpty() -> R.string.catalog_delete_app
            app.kind == Kind.WEB && app.target.startsWith("/") -> R.string.catalog_remove_project
            app.kind == Kind.TOOL || app.kind == Kind.DESKTOP -> R.string.catalog_remove_program
            else -> R.string.catalog_remove_app
        }
        val action = if (app.packages.isNotEmpty()) R.string.catalog_delete else R.string.catalog_remove
        activity.confirm(activity.getString(text, app.name), activity.getString(action)) { discard(shell, app) }
    }

    /** Faux si l'installation n'a jamais fini, par exemple si KornLinux a été coupé : il faut alors repasser par [install]. */
    fun isReady(shell: Shell, app: App) = when {
        app.kind == Kind.CLAUDE -> Claude.isInstalled(shell.linux)
        needs(app).isEmpty() -> true
        else -> shell.linux.hasPackage(bundleName(app))
    }

    private fun hasOwnIcon(app: App) = app.kind == Kind.WEB || app.kind == Kind.TOOL || app.kind == Kind.DESKTOP

    private fun changed() = listeners.toList().forEach { it() }

    /** Remplace la lettre par l'icône officielle, si elle existe. */
    private fun findIcon(shell: Shell, app: App) {
        if (!hasOwnIcon(app)) return
        thread {
            val icon = runCatching { AppIcons.find(shell.linux, app) }.onFailure { shell.linux.log("Icône de ${app.name} : $it") }.getOrNull() ?: return@thread
            main.post { if (Apps.find(app.id) != null) Apps.saveIcon(app, icon) }
        }
    }

    // Installations

    private fun start(job: Job) {
        val id = job.app.id
        failed.removeAll { it.app.id == id }
        job.shown = 0f
        jobs[id] = job
        progress[id] = 0f
        changed()
        queue.execute {
            if (job.cancelled) return@execute
            val error = runCatching { work(job) }.exceptionOrNull()
            if (error != null) job.shell.linux.log("${job.app.name} : ${error.stackTraceToString()}")
            main.post {
                if (job.cancelled) return@post
                jobs.remove(id)
                progress.remove(id)
                changed()
                if (error == null) { findIcon(job.shell, job.app); job.done() } else fail(job, error)
            }
        }
    }

    private fun report(job: Job, value: Float) {
        if (value - job.shown < 0.01f) return
        job.shown = value
        main.post { if (jobs[job.app.id] === job) { progress[job.app.id] = value; changed() } }
    }

    private fun fail(job: Job, error: Throwable) {
        failed += job
        main.removeCallbacks(forget)
        main.postDelayed(forget, 10_500)     // juste après la phrase, affichée 10 s
        val activity = job.shell.activity
        job.shell.notice(activity.getString(reason(job, error), job.app.name), activity.getString(R.string.retry)) {
            main.removeCallbacks(forget)
            failed.toList().forEach(::start)
        }
    }

    /** « Réessayer » n'a pas été touché : les icônes d'applis jamais installées s'en vont. */
    private val forget = Runnable {
        val given = failed.filter { it.added }
        failed.clear()
        // Personne n'a pu lire la phrase si KornLinux était caché : l'icône reste, la toucher relance l'installation.
        given.filter { it.shell.activity.hasWindowFocus() }.forEach { discard(it.shell, it.app) }
    }

    private fun reason(job: Job, error: Throwable): Int {
        val text = error.message.orEmpty()
        val online = job.shell.activity.getSystemService(ConnectivityManager::class.java).activeNetwork != null
        val network = Regex("^\\s*(E|W|Err)\\b.*(resolv|connect|timed out|unreachable)", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
        return when {
            "No space left" in text || "enough free space" in text -> R.string.catalog_error_space
            !online || error is UnknownHostException || error is SocketException || error is SocketTimeoutException || network.containsMatchIn(text) -> R.string.catalog_error_network
            job.repair -> R.string.catalog_error_repair
            else -> R.string.catalog_error_install
        }
    }

    // Travail dans Ubuntu, hors du fil principal

    private fun work(job: Job) {
        val linux = job.shell.linux
        val app = job.app
        val half = if (job.repair) 0.5f else 1f
        val first = { value: Float -> report(job, value * half) }
        val second = { value: Float -> report(job, half + value * (1 - half)) }
        if (!job.repair) checkSpace(job)
        // Finit une installation coupée au milieu, qui bloquerait toutes les autres.
        apt(linux, "install", "--fix-broken")
        if (app.kind == Kind.CLAUDE) {
            Claude.install(linux, first)
            if (job.repair) apt(linux, "install", "--reinstall", "claude-desktop", progress = second)
        } else {
            val isVsCode = "code" in app.packages
            val source = SOURCES.find { it.name in app.packages }
            try {
                if (source != null) add(linux, source)
                if (needs(app).isNotEmpty()) {
                    val bundle = makeBundle(linux, app)
                    linux.installPackages(bundle, progress = first)
                    linux.file(bundle).delete()
                }
            } catch (e: Throwable) {
                // Une source inutilisable empêcherait toutes les installations suivantes.
                if (source != null && !linux.hasPackage(source.name)) linux.file(source.file).delete()
                throw e
            }
            if (job.repair && app.packages.isNotEmpty()) apt(linux, "install", "--reinstall", *app.packages.toTypedArray(), progress = second)
            // Sans sa traduction, VS Code marche quand même, en anglais.
            if (isVsCode) linux.run("timeout 180 /usr/share/code/bin/code --no-sandbox --user-data-dir=/root/.config/Code --install-extension MS-CEINTL.vscode-language-pack-fr")
        }
        apt(linux, "clean")
        linux.hasPackage("")        // relit la liste ici : le fil principal la trouvera prête
    }

    private fun apt(linux: Linux, vararg command: String, progress: (Float) -> Unit = {}) =
        synchronized(Linux.aptLock) { linux.apt(*command, progress = progress) }

    private fun checkSpace(job: Job) {
        val size = Catalog.entries(job.shell.activity).find { it.app.id == job.app.id }?.size ?: 0
        // Les fichiers téléchargés prennent environ un tiers de plus, le temps de l'installation.
        val needed = (size * 4L / 3 + 200) * 1_000_000
        val free = job.shell.linux.root.usableSpace
        if (free < needed) throw IOException("No space left : ${free / 1_000_000} Mo libres sur ${needed / 1_000_000}")
    }

    /** Ce qu'Ubuntu doit installer pour [app], écran graphique compris. */
    private fun needs(app: App): List<String> = if (app.kind == Kind.DESKTOP) app.packages + LinuxScreen.PACKAGES else app.packages

    private fun bundleName(app: App) = BUNDLE + app.id.lowercase().replace(Regex("[^a-z0-9.+-]"), "-")

    /**
     * Un paquet vide qui dépend de tout ce qu'il faut à [app]. S'il est installé, tout le reste l'est aussi ; et quand
     * l'appli s'en va, Ubuntu sait seul ce qui ne sert plus à aucune autre.
     */
    private fun makeBundle(linux: Linux, app: App): String {
        val name = bundleName(app)
        val folder = linux.file("/var/tmp/$name/DEBIAN").apply { mkdirs() }
        // La version monte à chaque fois : apt refuse sinon de remplacer un paquet par un plus ancien.
        File(folder, "control").writeText(
            "Package: $name\nVersion: ${System.currentTimeMillis()}\nArchitecture: all\nMaintainer: KornLinux\n" +
                "Depends: ${needs(app).joinToString(", ")}\nDescription: KornLinux\n"
        )
        // Android donne des dossiers fermés aux autres, que dpkg-deb refuse.
        val code = linux.run("cd /var/tmp && chmod -R u=rwX,go=rX $name && dpkg-deb -b $name && rm -r $name")
        if (code != 0) throw IOException("dpkg-deb $name : code $code")
        return "/var/tmp/$name.deb"
    }

    /** Ajoute un dépôt et sa clé, qui ne vaut que pour lui : écrite dans le fichier, ou à part dans [Source.ring]. */
    private fun add(linux: Linux, source: Source) {
        val file = linux.file(source.file)
        if (file.parentFile!!.listFiles().orEmpty().any { it.isFile && source.site in it.readText() }) return
        if (!linux.hasPackage("ca-certificates")) linux.installPackages("ca-certificates")
        val key = AppIcons.download(URL(source.key))?.second ?: throw IOException("Clé de ${source.name} introuvable")
        val signed = if (source.ring != null) {
            // Une clé binaire commence par un octet au bit fort ; une page d'erreur, jamais.
            if (key.isEmpty() || key[0] >= 0) throw IOException("Clé de ${source.name} illisible")
            linux.file(source.ring).apply { parentFile!!.mkdirs(); writeBytes(key); setReadable(true, false) }
            " ${source.ring}"
        } else {
            val text = String(key)
            if ("BEGIN PGP PUBLIC KEY BLOCK" !in text) throw IOException("Clé de ${source.name} illisible")
            "\n" + text.trim().lines().joinToString("\n") { " " + it.trim().ifEmpty { "." } }
        }
        // Renommer évite un fichier à moitié écrit, qui bloquerait apt.
        File(file.path + ".tmp").apply {
            writeText("Types: deb\nURIs: ${source.site}\nSuites: stable\nComponents: main\nArchitectures: arm64\nSigned-By:$signed\n")
            if (!renameTo(file)) throw IOException("Impossible d'écrire $file")
        }
    }

    // Suppressions

    /** Ferme [app], la retire de l'accueil et libère sa place. */
    private fun discard(shell: Shell, app: App) {
        screens(shell.activity.window.decorView).filter { it.app.id == app.id }.forEach(shell::close)
        jobs.remove(app.id)?.cancelled = true
        progress.remove(app.id)
        failed.removeAll { it.app.id == app.id }
        Apps.remove(app)
        changed()
        if (app.kind == Kind.CLAUDE || needs(app).isEmpty()) return
        val kept = Apps.all.map(::bundleName).toSet()
        queue.execute { runCatching { free(shell.linux, kept) }.onFailure { shell.linux.log(it.stackTraceToString()) } }
    }

    /** Une appli ouverte reste attachée à la fenêtre : c'est là qu'on la retrouve. */
    private fun screens(view: View): List<Screen> = when (view) {
        is Screen -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { screens(view.getChildAt(it)) }
        else -> emptyList()
    }

    /** Désinstalle ce qui n'est plus utile à aucune appli : [kept] sont les paquets vides de celles de l'accueil. */
    private fun free(linux: Linux, kept: Set<String>) = synchronized(Linux.aptLock) {
        // Marqués « voulus », ceux de Claude et de l'écran graphique ne partent jamais.
        val shared = SHARED.filter(linux::hasPackage)
        if (shared.isNotEmpty() && linux.run("apt-mark manual ${shared.joinToString(" ")}") != 0) throw IOException("apt-mark a échoué")
        val unused = linux.file("/var/lib/dpkg/info").list().orEmpty()
            .filter { it.startsWith(BUNDLE) && it.endsWith(".list") }.map { it.removeSuffix(".list") } - kept
        // « SuggestsImportant » garderait presque tout, pour un logiciel qui en cite simplement un autre.
        linux.apt("remove", "--purge", "--auto-remove", "-o", "APT::AutoRemove::SuggestsImportant=false", *unused.toTypedArray()) {}
        linux.apt("clean") {}
    }

    private const val BUNDLE = "korn-"

    /** Un dépôt officiel hors d'Ubuntu, pour le paquet [name]. Fichiers nommés comme ceux de l'éditeur : il n'en ajoute pas d'autre. */
    private class Source(val name: String, val site: String, val key: String, val file: String, val ring: String? = null)
    private val SOURCES = listOf(
        Source("code", "https://packages.microsoft.com/repos/code", "https://packages.microsoft.com/keys/microsoft.asc", "/etc/apt/sources.list.d/vscode.sources"),
        Source("brave-browser", "https://brave-browser-apt-release.s3.brave.com", "https://brave-browser-apt-release.s3.brave.com/brave-browser-archive-keyring.gpg",
            "/etc/apt/sources.list.d/brave-browser-release.sources", "/usr/share/keyrings/brave-browser-archive-keyring.gpg"),
    )
    private val SHARED = LinuxScreen.PACKAGES.toList() + listOf("ca-certificates", "gnome-keyring", "git", "curl", "claude-desktop", "claude-code")
}
