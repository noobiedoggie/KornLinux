package org.kornlinux

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** WEB : site ou projet, sans barre. TOOL : commande dans le terminal. DESKTOP : logiciel à fenêtres. */
enum class Kind { CLAUDE, BROWSER, TERMINAL, FILES, CATALOG, SETTINGS, WEB, TOOL, DESKTOP }

/**
 * Une appli. [target] : adresse http(s) ou chemin Linux absolu d'une page (WEB), ou commande bash (TOOL, DESKTOP).
 * Une commande DESKTOP peut utiliser $KORN_SCALE, le grossissement en décimal. [packages] : ce qu'Ubuntu doit installer.
 * [scales] : le logiciel sait grossir lui-même son affichage (Electron, GTK 3, Qt) ; sinon l'écran entier est agrandi.
 */
data class App(
    val id: String,
    val name: String,
    val kind: Kind,
    val target: String = "",
    val packages: List<String> = emptyList(),
    val scales: Boolean = false,
)

/** Les applis de l'accueil, dans l'ordre choisi. À utiliser depuis le fil principal. */
object Apps {
    val CLAUDE = App("claude", "Claude", Kind.CLAUDE)
    val BROWSER = App("navigateur", "Navigateur", Kind.BROWSER)
    val TERMINAL = App("terminal", "Terminal", Kind.TERMINAL)
    val FILES = App("fichiers", "Fichiers", Kind.FILES)
    val CATALOG = App("catalogue", "Catalogue", Kind.CATALOG)
    val SETTINGS = App("reglages", "Réglages", Kind.SETTINGS)

    private lateinit var file: File
    private lateinit var icons: File
    private val apps = mutableListOf<App>()

    /** Appelés après chaque changement de la liste ou d'une icône. */
    val listeners = mutableSetOf<() -> Unit>()
    val all: List<App> get() = apps

    fun load(context: Context) {
        file = File(context.filesDir, "applis.json")
        icons = File(context.filesDir, "icones").apply { mkdirs() }
        apps.clear()
        apps += runCatching { read(file.readText()) }.getOrDefault(listOf(CLAUDE, BROWSER, TERMINAL, FILES))
        listeners.forEach { it() }
    }

    fun find(id: String) = apps.find { it.id == id }
    fun add(app: App) { if (find(app.id) == null) { apps += app; changed() } }
    fun remove(app: App) { apps.removeAll { it.id == app.id }; iconFile(app).delete(); changed() }
    fun rename(app: App, name: String) { val i = apps.indexOfFirst { it.id == app.id }; if (i >= 0) { apps[i] = apps[i].copy(name = name); changed() } }
    fun move(app: App, to: Int) { if (apps.removeAll { it.id == app.id }) { apps.add(to.coerceIn(0, apps.size), app); changed() } }

    fun iconFile(app: App) = File(icons, app.id.replace(Regex("[^a-z0-9-]"), "_") + ".png")
    fun saveIcon(app: App, icon: Bitmap) {
        iconFile(app).outputStream().use { trim(icon).compress(Bitmap.CompressFormat.PNG, 100, it) }
        listeners.toList().forEach { it() }
    }

    /** Enlève la marge transparente de certaines icônes : elles paraîtraient plus petites que les autres. */
    private fun trim(icon: Bitmap): Bitmap {
        val width = icon.width
        val pixels = IntArray(width * icon.height).also { icon.getPixels(it, 0, width, 0, 0, width, icon.height) }
        val solid = pixels.indices.filter { Color.alpha(pixels[it]) > 128 }
        if (solid.isEmpty()) return icon
        val left = solid.minOf { it % width }
        val top = solid.first() / width
        return Bitmap.createBitmap(icon, left, top, solid.maxOf { it % width } - left + 1, solid.last() / width - top + 1)
    }

    /** Icône d'origine, en couleurs ; IconView lui donne la forme commune. */
    fun icon(context: Context, app: App): Drawable {
        BitmapFactory.decodeFile(iconFile(app).path)?.let { return BitmapDrawable(context.resources, it) }
        return context.getDrawable(when (app.kind) {
            Kind.CLAUDE -> R.drawable.app_claude
            Kind.BROWSER, Kind.WEB -> R.drawable.app_browser
            Kind.FILES -> R.drawable.app_files
            Kind.TERMINAL, Kind.TOOL -> R.drawable.app_terminal
            Kind.DESKTOP, Kind.CATALOG, Kind.SETTINGS -> R.drawable.app_generic
        })!!
    }

    private fun changed() {
        val list = JSONArray()
        apps.forEach {
            list.put(JSONObject().put("id", it.id).put("name", it.name).put("kind", it.kind.name).put("target", it.target)
                .put("packages", JSONArray(it.packages)).put("scales", it.scales))
        }
        // Renommer évite une liste à moitié écrite si l'appli est coupée au mauvais moment.
        File(file.path + ".tmp").apply { writeText(list.toString()); renameTo(file) }
        listeners.forEach { it() }
    }

    private fun read(text: String): List<App> {
        val list = JSONArray(text)
        return (0 until list.length()).map { list.getJSONObject(it) }.map { o ->
            val packages = o.getJSONArray("packages")
            App(o.getString("id"), o.getString("name"), Kind.valueOf(o.getString("kind")), o.getString("target"),
                (0 until packages.length()).map { packages.getString(it) }, o.getBoolean("scales"))
        }
    }
}
