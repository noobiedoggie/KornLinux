package org.kornlinux

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.URLUtil
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.Executors

/** Téléchargements du navigateur. Hors des écrans : ils continuent si l'on change d'appli ou d'onglet. */
object Downloads {
    private const val PREFIX = ".telechargement-"
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private var cleaned = false

    /** Un fichier en cours d'écriture, caché jusqu'à sa fin. */
    class Part(private val linux: Linux) {
        private val file: File
        private val output: java.io.OutputStream

        init {
            linux.downloads.mkdirs()
            clean(linux.downloads)
            file = File.createTempFile(PREFIX, null, linux.downloads)
            output = file.outputStream()
        }

        fun write(bytes: ByteArray) = output.write(bytes)
        fun write(input: InputStream) { input.use { it.copyTo(output, 1 shl 16) } }
        fun cancel() { runCatching { output.close() }; file.delete() }

        /** Donne son nom au fichier, numéroté s'il est déjà pris. */
        fun finish(name: String): File = synchronized(Downloads) {
            output.close()
            val safe = safe(name)
            val extension = Regex("(\\.tar)?\\.[^.]+$").find(safe)?.value.orEmpty()
            val target = generateSequence(1) { it + 1 }
                .map { File(linux.downloads, if (it == 1) safe else "${safe.removeSuffix(extension)} ($it)$extension") }.first { !it.exists() }
            if (!file.renameTo(target)) throw IOException("Impossible de renommer $file")
            target
        }
    }

    /** Télécharge une adresse http(s), « data: » ou de projet. [page] est la page qui la contient. */
    fun fetch(shell: Shell, url: String, name: String?, disposition: String?, mime: String?, agent: String, page: String) {
        started(shell)
        pool.execute {
            val result = runCatching {
                when {
                    url.startsWith("data:", true) -> {
                        val head = url.substringBefore(",").drop(5)
                        val body = Uri.decode(url.substringAfter(",", ""))
                        val bytes = if (head.endsWith(";base64", true)) Base64.decode(body, Base64.DEFAULT) else body.toByteArray()
                        save(shell.linux, name ?: guess("https://a/fichier", null, head.substringBefore(";")), bytes.inputStream())
                    }
                    ProjectSite.owns(Uri.parse(url)) -> ProjectSite.file(Uri.parse(url)).let { save(shell.linux, name ?: it.name, it.inputStream()) }
                    else -> {
                        val connection = connect(url, agent, page)
                        try {
                            save(
                                shell.linux,
                                name ?: guess(
                                    connection.url.toString(),
                                    disposition?.ifEmpty { null } ?: connection.getHeaderField("Content-Disposition"),
                                    mime?.ifEmpty { null } ?: connection.contentType?.substringBefore(";")?.trim(),
                                ),
                                connection.inputStream,
                            )
                        } finally { connection.disconnect() }
                    }
                }
            }
            main.post { result.fold({ done(shell, it) }, { failed(shell, it) { fetch(shell, url, name, disposition, mime, agent, page) } }) }
        }
    }

    fun started(shell: Shell) = shell.notice(shell.activity.getString(R.string.browser_downloading))

    fun done(shell: Shell, file: File) = shell.notice(shell.activity.getString(R.string.browser_downloaded, file.name), shell.activity.getString(R.string.browser_open)) {
        shell.open(Apps.FILES, shell.linux.path(shell.linux.downloads))
    }

    fun failed(shell: Shell, error: Throwable, retry: () -> Unit) {
        shell.linux.log("Téléchargement : $error")
        shell.notice(shell.activity.getString(R.string.browser_download_failed), shell.activity.getString(R.string.retry), retry)
    }

    private fun save(linux: Linux, name: String, input: InputStream): File {
        val part = Part(linux)
        try {
            part.write(input)
            return part.finish(name)
        } catch (e: Throwable) {
            part.cancel()
            throw e
        }
    }

    /** Suit les redirections à la main : chaque site ne doit recevoir que ses propres cookies. */
    // shortcut: un fichier demandé par un formulaire (POST) est redemandé sans lui, à revoir si un site en a besoin.
    private fun connect(url: String, agent: String, page: String): HttpURLConnection {
        val from = Uri.parse(page).takeIf { it.scheme in listOf("http", "https") && !ProjectSite.owns(it) }
        var address = URL(url)
        repeat(10) {
            if (address.protocol !in listOf("http", "https")) throw IOException("Adresse refusée : ${address.protocol}")
            val connection = (address.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", agent)
                setRequestProperty("Accept-Encoding", "identity")
                CookieManager.getInstance().getCookie(address.toString())?.let { setRequestProperty("Cookie", it) }
                if (from != null) setRequestProperty("Referer", "${from.scheme}://${from.host}/")
            }
            when (val code = connection.responseCode) {
                200 -> return connection
                301, 302, 303, 307, 308 -> {
                    address = URL(address, connection.getHeaderField("Location") ?: throw IOException("Redirection sans adresse"))
                    connection.disconnect()
                }
                else -> { connection.disconnect(); throw IOException("Le site a répondu $code") }
            }
        }
        throw IOException("Trop de redirections")
    }

    /** Le nom proposé par le site, sinon tiré de l'adresse. */
    fun guess(url: String, disposition: String?, mime: String?): String {
        if (disposition != null) {
            Regex("filename\\*\\s*=\\s*\"?([\\w-]+)'[^']*'([^;\"\\s]+)", RegexOption.IGNORE_CASE).find(disposition)?.destructured?.let { (charset, value) ->
                runCatching { return URLDecoder.decode(value.replace("+", "%2B"), charset) }
            }
            Regex("filename\\s*=\\s*(?:\"([^\"]+)\"|([^;\\s]+))", RegexOption.IGNORE_CASE).find(disposition)
                ?.let { return it.groupValues[1].ifEmpty { it.groupValues[2] } }
        }
        return URLUtil.guessFileName(url, null, mime)
    }

    /** Un nom sans dossier, sans caractère piégé, ni caché, ni trop long pour Linux. */
    private fun safe(name: String): String {
        val clean = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\p{C}:*?\"<>|]"), "_").trim(' ', '.')
        val extension = clean.substringAfterLast('.', "").take(10)
        val short = if (clean.length <= 80) clean else clean.take(70).trimEnd() + if (extension.isEmpty()) "" else ".$extension"
        return short.ifEmpty { "fichier" }
    }

    /** Efface une fois les restes de téléchargements coupés par la fermeture de KornLinux. */
    @Synchronized private fun clean(folder: File) {
        if (cleaned) return
        cleaned = true
        folder.listFiles { file -> file.name.startsWith(PREFIX) }?.forEach { it.delete() }
    }
}
