package org.kornlinux

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.InputStream
import java.security.SecureRandom

/**
 * Les pages des projets, servies depuis une adresse https propre à leur dossier : les modules JavaScript et fetch marchent,
 * localStorage reste lié au dossier, et le reste de Linux est invisible. Aucun vrai serveur n'existe derrière ces adresses.
 */
object ProjectSite {
    private const val DOMAIN = ".projet.korn"
    private val ORIGIN = Regex("https://[0-9a-f]{16}\\.projet\\.korn")
    private val TYPES = mapOf(
        "js" to "text/javascript", "mjs" to "text/javascript", "json" to "application/json", "map" to "application/json",
        "wasm" to "application/wasm", "webmanifest" to "application/manifest+json", "md" to "text/plain", "log" to "text/plain",
    )

    private lateinit var linux: Linux
    /** Chemin Linux d'un dossier → son nom d'hôte, tiré au hasard pour qu'aucun site ne puisse le deviner. */
    private lateinit var hosts: SharedPreferences
    private lateinit var missingText: String

    fun load(shell: Shell) {
        linux = shell.linux
        hosts = shell.activity.applicationContext.getSharedPreferences("projets", Context.MODE_PRIVATE)
        missingText = shell.activity.getString(R.string.browser_missing)
        ServiceWorkerController.getInstance().apply {
            serviceWorkerWebSettings.allowFileAccess = false
            serviceWorkerWebSettings.allowContentAccess = false
            setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest) = if (owns(request.url)) serve(request) else null
            })
        }
    }

    fun owns(url: Uri) = url.scheme == "https" && url.host.orEmpty().endsWith(DOMAIN)

    /** L'adresse qui montre le fichier ou le dossier [path] ; null s'il est hors de Linux et du dossier partagé. */
    fun address(path: String): String? = runCatching {
        val file = linux.file(path).normalize()
        if (!allowed(file.canonicalFile)) return null
        val scope = scope(file)
        val key = linux.path(scope)
        val host = hosts.getString(key, null) ?: "%016x".format(SecureRandom().nextLong()).also { hosts.edit().putString(key, it).apply() }
        val url = Uri.Builder().scheme("https").authority(host + DOMAIN)
        file.relativeTo(base(scope)).path.split("/").filter { it.isNotEmpty() }.forEach { url.appendPath(it) }
        return url.build().toString() + if (file.isDirectory) "/" else ""
    }.getOrNull()

    /** Le chemin Linux derrière une adresse de projet, l'inverse de [address]. */
    fun path(url: Uri): String? = scopeOf(url)?.let { linux.path(File(base(it), url.path.orEmpty()).normalize()) }

    /** Le nom à montrer : celui du projet pour sa première page, sinon celui du fichier. */
    fun label(url: Uri): String = url.lastPathSegment?.takeIf { it != "index.html" } ?: scopeOf(url)?.name.orEmpty()

    /** Remplace les adresses techniques d'un message par les vrais chemins, que Claude comprend. */
    fun readable(text: String) = ORIGIN.replace(text) { match -> path(Uri.parse(match.value)) ?: match.value }

    /** Le fichier derrière une adresse de projet, pour le télécharger. */
    fun file(url: Uri): File = resolve(url)?.takeIf { it.isFile } ?: throw FileNotFoundException(url.path)

    /** Ce que la page peut voir : le dossier de son site, ou le fichier seul s'il est dans un dossier fourre-tout. */
    private fun scope(file: File): File {
        if (file.isDirectory) return file
        val folder = file.parentFile!!
        if (folder == linux.downloads || folder == linux.projects.parentFile || folder == linux.shared) return file
        if (file.name == "index.html") return folder
        // « pages/contact.html » utilise souvent « ../style.css » : le site commence au dossier qui a un index.html.
        return generateSequence(folder) { it.parentFile }.takeWhile { it.startsWith(linux.projects) && it != linux.projects }
            .firstOrNull { File(it, "index.html").isFile } ?: folder
    }

    private fun base(scope: File) = if (scope.isDirectory) scope else scope.parentFile!!
    private fun scopeOf(url: Uri): File? {
        val host = url.host.orEmpty().removeSuffix(DOMAIN)
        return hosts.all.entries.find { it.value == host }?.let { linux.file(it.key) }
    }

    private fun allowed(file: File) = file.startsWith(linux.root.canonicalFile) || file.startsWith(linux.shared.canonicalFile)

    /** Le fichier demandé, seulement s'il reste dans le dossier de la page, liens symboliques suivis. */
    private fun resolve(url: Uri, path: String = url.path.orEmpty()): File? = runCatching {
        // « .env », « .git », « .claude » : jamais utiles à une page.
        if (url.pathSegments.any { it.startsWith(".") }) return null
        val scope = scopeOf(url) ?: return null
        val root = scope.canonicalFile
        val file = File(base(scope), path).canonicalFile
        return file.takeIf { allowed(root) && if (scope.isDirectory) it.startsWith(root) else it == root }
    }.getOrNull()

    /** Appelé hors du fil principal. */
    fun serve(request: WebResourceRequest): WebResourceResponse {
        val path = request.url.path.orEmpty()
        var file = resolve(request.url)
        if (file?.isDirectory == true) {
            // Une redirection est interdite ici, et sans « / » final les adresses relatives seraient fausses.
            if (!path.endsWith("/")) return page(200, "OK", "<script>location.replace(location.pathname+'/'+location.search+location.hash)</script>")
            file = resolve(request.url, path + "index.html")
        }
        if (file?.isFile != true || request.method !in listOf("GET", "HEAD")) return missing()
        return runCatching { send(file, request.requestHeaders.entries.find { it.key.equals("Range", true) }?.value) }.getOrElse { missing() }
    }

    fun missing() = page(404, "Not Found", "<body style=\"font:18px sans-serif;margin:2em\">$missingText")

    private fun page(code: Int, reason: String, html: String) =
        WebResourceResponse("text/html", "utf-8", code, reason, mapOf("Cache-Control" to "no-store"), "<!doctype html>$html".byteInputStream())

    private fun send(file: File, range: String?): WebResourceResponse {
        val length = file.length()
        val extension = file.extension.lowercase()
        val type = TYPES[extension] ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        // no-cache : après une modification de Claude, recharger doit montrer la nouvelle version.
        val headers = mutableMapOf("Accept-Ranges" to "bytes", "Cache-Control" to "no-cache")
        // Pas d'encodage annoncé : la page garde celui de sa balise meta, et UTF-8 est celui par défaut.
        fun answer(code: Int, reason: String, end: Long) = WebResourceResponse(type, null, code, reason, headers, Head(file.inputStream(), end))

        val (from, to) = range?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it.trim()) }?.destructured?.let { (a, b) -> a.toLongOrNull() to b.toLongOrNull() }
            ?: (null to null)
        if (from == null && to == null) return answer(200, "OK", length)
        val first = from ?: (length - to!!).coerceAtLeast(0)
        val last = if (from == null || to == null) length - 1 else to.coerceAtMost(length - 1)
        if (first > last) {
            headers["Content-Range"] = "bytes */$length"
            return answer(416, "Range Not Satisfiable", 0)
        }
        headers["Content-Range"] = "bytes $first-$last/$length"
        // La WebView saute elle-même jusqu'à « first » : le flux doit partir du début du fichier.
        return answer(206, "Partial Content", last + 1)
    }

    /** Les [left] premiers octets d'un fichier. */
    // shortcut: available() plafonne à 2 Go, à revoir si l'on ouvre des vidéos plus grosses.
    private class Head(input: InputStream, private var left: Long) : FilterInputStream(input) {
        override fun available() = left.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        override fun read(): Int = if (left <= 0) -1 else super.read().also { if (it >= 0) left-- }
        override fun read(buffer: ByteArray, offset: Int, count: Int): Int =
            if (left <= 0) -1 else super.read(buffer, offset, minOf(count.toLong(), left).toInt()).also { if (it > 0) left -= it }
        override fun skip(count: Long) = super.skip(minOf(count, left)).also { left -= it }
    }
}
