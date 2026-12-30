package org.kornlinux

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.SystemClock
import android.text.Html
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Les icônes d'origine des applis, en couleurs. */
object AppIcons {
    private const val SMALLEST = 48
    private const val LARGEST = 512
    private const val MAX_BYTES = 4_000_000
    private val LINK = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val ATTRIBUTE = Regex("([a-zA-Z-]+)\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)")

    /** En attendant l'icône officielle : la première lettre sur la couleur de l'appli, adoucie. */
    fun letter(context: Context, app: App, known: Int? = null): Bitmap {
        val bright = known ?: Catalog.entries(context).find { it.app.id == app.id }?.color
            ?: Color.HSVToColor(floatArrayOf((app.id.hashCode() and 0xFFFF) % 360f, 0.55f, 0.55f))
        val soft = blend(bright, 0xFF5A5C64.toInt(), 0.18f)
        val side = 256
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = side * 0.5f
            typeface = bold(context)
        }
        val letter = (app.name.firstOrNull { it.isLetterOrDigit() } ?: '•').uppercase()
        Canvas(bitmap).apply {
            drawPaint(Paint().apply {
                shader = LinearGradient(side * 0.22f, 0f, side * 0.78f, side.toFloat(), blend(soft, Color.WHITE, 0.08f), blend(soft, Color.BLACK, 0.34f), Shader.TileMode.CLAMP)
                isDither = true
            })
            drawText(letter, side / 2f, side / 2f - (paint.ascent() + paint.descent()) / 2, paint)
        }
        return bitmap
    }

    /** Préparer cette graisse de la police prend plus de temps que dessiner l'icône : une seule fois suffit. */
    @Synchronized private fun bold(context: Context) = bold ?: Paint().run {
        typeface = context.resources.getFont(R.font.inter)
        fontVariationSettings = "'wght' 600"
        typeface.also { bold = it }
    }
    private var bold: Typeface? = null

    private fun blend(a: Int, b: Int, part: Float): Int {
        fun mix(x: Int, y: Int) = (x + (y - x) * part).toInt()
        return Color.rgb(mix(Color.red(a), Color.red(b)), mix(Color.green(a), Color.green(b)), mix(Color.blue(a), Color.blue(b)))
    }

    /** La vraie icône de [app], ou nul. À appeler hors du fil principal. */
    fun find(linux: Linux, app: App): Bitmap? = when {
        app.kind != Kind.WEB -> program(linux, app)
        app.target.startsWith("/") -> project(linux.file(app.target))
        else -> site(app.target)
    }

    // Sites et projets

    private fun site(address: String): Bitmap? {
        val page = download(URL(address))
        return best(page?.first ?: URL(address), page?.second?.let { String(it) }.orEmpty()) { download(it)?.second }
    }

    private fun project(target: File): Bitmap? {
        val page = if (target.isDirectory) File(target, "index.html") else target
        val folder = page.parentFile!!.canonicalFile
        fun inside(file: File) = file.canonicalFile.takeIf { it.startsWith(folder) && it.isFile && it.length() < MAX_BYTES }
        val html = inside(page)?.readText().orEmpty()
        return best(page.toURI().toURL(), html) { url ->
            val path = Uri.decode(url.path)
            // « /icone.png » part du dossier du projet, pas de la racine de Linux.
            if (url.protocol == "file") (inside(File(path)) ?: inside(File(folder, path)))?.readBytes() else null
        }
    }

    /** La plus grande icône annoncée par une page, puis les noms habituels. [read] ne rend que ce que la page a le droit de lire. */
    private fun best(base: URL, html: String, read: (URL) -> ByteArray?): Bitmap? {
        val found = mutableListOf<Pair<Int, String>>()
        fun add(from: URL, address: String, sizes: String?, usual: Int) {
            if (address.substringBefore('?').endsWith(".svg", ignoreCase = true)) return
            val size = Regex("\\d{1,4}").findAll(sizes.orEmpty()).maxOfOrNull { it.value.toInt() } ?: usual
            runCatching { found += size to URL(from, address).toString() }
        }
        for (tag in LINK.findAll(html).take(200)) {
            val values = ATTRIBUTE.findAll(tag.value).associate { it.groupValues[1].lowercase() to Html.fromHtml(it.groupValues[2].trim('"', '\''), 0).toString().trim() }
            val address = values["href"] ?: continue
            val kinds = values["rel"].orEmpty().lowercase().split(Regex("\\s+"))
            when {
                "manifest" in kinds -> runCatching {
                    val url = URL(base, address)
                    val icons = JSONObject(String(read(url)!!)).getJSONArray("icons")
                    for (i in 0 until icons.length()) icons.getJSONObject(i).let {
                        // Une icône « monochrome » n'a que sa forme, sans ses couleurs.
                        if (it.optString("purpose") != "monochrome") add(url, it.getString("src"), it.optString("sizes"), 0)
                    }
                }
                kinds.any { it.startsWith("apple-touch-icon") } -> add(base, address, values["sizes"], 180)
                "icon" in kinds -> add(base, address, values["sizes"], 32)
            }
        }
        listOf("/apple-touch-icon.png", "/favicon.png", "/icon.png", "/favicon.ico").forEach { add(base, it, null, 1) }
        val end = SystemClock.elapsedRealtime() + 30_000
        return found.sortedByDescending { it.first }.map { it.second }.distinct().take(10).firstNotNullOfOrNull { address ->
            if (SystemClock.elapsedRealtime() > end) null else runCatching { read(URL(address))?.let(::decode) }.getOrNull()
        }
    }

    /** L'adresse finale et son contenu, ou nul. Bloquant ; lève une exception sans connexion. */
    fun download(address: URL): Pair<URL, ByteArray>? {
        var url = address
        val end = SystemClock.elapsedRealtime() + 20_000
        repeat(6) {
            // Une redirection ne doit pas mener à un fichier du téléphone.
            if (url.protocol != "http" && url.protocol != "https") return null
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Mobile Safari/537.36")
                if (connection.responseCode !in 300..399) {
                    if (connection.responseCode != 200) return null
                    val bytes = ByteArrayOutputStream()
                    val buffer = ByteArray(1 shl 14)
                    connection.inputStream.use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) return url to bytes.toByteArray()
                            bytes.write(buffer, 0, n)
                            if (bytes.size() > MAX_BYTES || SystemClock.elapsedRealtime() > end) return null
                        }
                    }
                }
                url = URL(url, connection.getHeaderField("Location") ?: return null)
            } finally {
                connection.disconnect()
            }
        }
        return null
    }

    // Logiciels

    private fun program(linux: Linux, app: App): Bitmap? {
        if (app.id == Apps.BRAVE.id) return file(linux, "/opt/brave.com/brave/product_logo_256.png")
        val name = Catalog.program(app.target)
        val icon = Catalog.programs(linux).filter { it.icon.isNotEmpty() && (it.command == app.target || Catalog.program(it.command) == name) }
            // Plusieurs fichiers lancent LibreOffice : le plus court est celui de la suite entière.
            .minByOrNull { if (it.command == app.target) 0 else it.command.length }?.icon ?: return null
        return file(linux, icon)
    }

    /** L'icône [name] d'un logiciel d'Ubuntu : un nom, ou le chemin d'une image. Un SVG seul est ignoré. */
    fun file(linux: Linux, name: String): Bitmap? {
        if (name.isEmpty()) return null
        val file = name.removeSuffix(".png") + ".png"
        val paths = if (name.startsWith("/")) listOf(file) else listOf(512, 256, 192, 128, 96, 64, 48).map { "/usr/share/icons/hicolor/${it}x$it/apps/$file" } + "/usr/share/pixmaps/$file"
        val root = linux.root.canonicalFile
        return paths.firstNotNullOfOrNull { path ->
            runCatching { linux.file(path).canonicalFile.takeIf { it.startsWith(root) && it.isFile && it.length() < MAX_BYTES }?.let { decode(it.readBytes()) } }.getOrNull()
        }
    }

    /** Une image venue d'ailleurs : sa taille est vérifiée avant de la charger. */
    private fun decode(data: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        val largest = maxOf(options.outWidth, options.outHeight)
        if (minOf(options.outWidth, options.outHeight) < SMALLEST || largest > 8192) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = maxOf(1, largest / LARGEST)
        return BitmapFactory.decodeByteArray(data, 0, data.size, options)
    }
}
