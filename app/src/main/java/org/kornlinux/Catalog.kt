package org.kornlinux

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.Normalizer

/** Une ligne du catalogue. [size] : place prise au plus, en Mo. [icon] : celle d'un logiciel déjà dans Linux. */
class CatalogEntry(val app: App, val text: String, val color: Int = 0, val size: Int = 0, val icon: Bitmap? = null)

/** Un logiciel décrit par Ubuntu dans /usr/share/applications. */
class LinuxProgram(val id: String, val name: String, val command: String, val icon: String, val terminal: Boolean, val visible: Boolean)

/** Ce qu'on peut ajouter à l'accueil. Les noms viennent de l'index arm64 d'Ubuntu 24.04. */
object Catalog {
    /** Traductions et images des menus, qu'Ubuntu ne donne qu'en option. */
    private val GTK = listOf("language-pack-gnome-fr", "librsvg2-common")
    private val QT = listOf("language-pack-fr", "qttranslations5-l10n")

    fun entries(context: Context): List<CatalogEntry> {
        fun entry(app: App, text: Int, color: Long, size: Int = 0) = CatalogEntry(app, context.getString(text), color.toInt(), size)
        fun site(id: String, name: String, address: String, text: Int, color: Long) = entry(App(id, name, Kind.WEB, address), text, color)
        fun tool(id: String, name: String, command: String, text: Int, color: Long, size: Int, vararg packages: String) =
            entry(App(id, name, Kind.TOOL, command, packages.toList()), text, color, size)
        fun software(id: String, name: String, command: String, text: Int, color: Long, size: Int, packages: List<String>, scales: Boolean = true) =
            entry(App(id, name, Kind.DESKTOP, "env LANG=fr_FR.UTF-8 $command", packages, scales), text, color, size)
        // Ces outils n'ont pas d'écran à eux : un exemple, puis la ligne de commande.
        fun prompt(folder: String, hint: Int) = "cd $folder; echo '${context.getString(hint)}'; exec bash"
        return listOf(
            site("github", "GitHub", "https://github.com", R.string.catalog_github, 0xFF24292F),
            site("youtube", "YouTube", "https://www.youtube.com", R.string.catalog_youtube, 0xFFE60000),
            site("wikipedia", "Wikipédia", "https://fr.wikipedia.org", R.string.catalog_wikipedia, 0xFF54595D),
            site("traduction", "Traduction", "https://translate.google.com", R.string.catalog_translate, 0xFF3B78E7),
            site("excalidraw", "Excalidraw", "https://excalidraw.com", R.string.catalog_excalidraw, 0xFF6965DB),
            site("mdn", "MDN", "https://developer.mozilla.org/fr/", R.string.catalog_mdn, 0xFF0069C2),

            tool("htop", "htop", "htop", R.string.catalog_htop, 0xFF2E7D32, 1, "htop"),
            tool("neovim", "Neovim", "nvim", R.string.catalog_neovim, 0xFF3B8A3E, 35, "neovim"),
            tool("ffmpeg", "FFmpeg", prompt("~/Downloads", R.string.catalog_ffmpeg_hint), R.string.catalog_ffmpeg, 0xFF007808, 420, "ffmpeg"),
            tool("git", "Git", prompt("~/Projets", R.string.catalog_git_hint), R.string.catalog_git, 0xFFD9431E, 90, "git", "ca-certificates", "less", "openssh-client"),
            tool("python", "Python", "cd ~/Projets; python3", R.string.catalog_python, 0xFF3776AB, 45, "python3", "python3-pip", "python3-venv"),
            tool("node", "Node.js", prompt("~/Projets", R.string.catalog_node_hint), R.string.catalog_node, 0xFF3C873A, 230, "nodejs", "npm", "ca-certificates"),
            tool("nano", "nano", "cd ~/Projets; nano", R.string.catalog_nano, 0xFF6A1B9A, 1, "nano"),
            tool("ncdu", "ncdu", "ncdu -x /", R.string.catalog_ncdu, 0xFF00838F, 1, "ncdu"),

            entry(Apps.BRAVE, R.string.catalog_brave, 0xFFFB542B, 650),
            // Le vrai programme : le script « code » rend la main aussitôt, ce qui fermerait l'écran graphique.
            software("vscode", "VS Code", "/usr/share/code/code --no-sandbox --disable-gpu --password-store=basic --user-data-dir=/root/.config/Code " +
                "--disable-smooth-scrolling --locale=fr --force-device-scale-factor=\$KORN_SCALE --gtk-version=3", R.string.catalog_vscode, 0xFF0078D4, 1400, GTK + listOf("code", "git")),
            software("libreoffice", "LibreOffice", "SAL_USE_VCLPLUGIN=gtk3 libreoffice", R.string.catalog_libreoffice, 0xFF18A303, 680,
                GTK + listOf("libreoffice-writer", "libreoffice-calc", "libreoffice-impress", "libreoffice-gtk3", "libreoffice-l10n-fr",
                    "hunspell-fr", "fonts-liberation", "fonts-crosextra-carlito", "fonts-crosextra-caladea")),
            // GTK 2 : il ne sait pas grossir seul.
            software("gimp", "GIMP", "gimp-2.10", R.string.catalog_gimp, 0xFF6B5E4C, 430, GTK + "gimp", scales = false),
            software("inkscape", "Inkscape", "inkscape", R.string.catalog_inkscape, 0xFF37474F, 450,
                GTK + listOf("inkscape", "python3-lxml", "python3-numpy", "python3-cssselect", "python3-scour")),
            software("krita", "Krita", "krita", R.string.catalog_krita, 0xFFA64AC9, 970, QT + listOf("krita", "krita-l10n")),
            software("xournal", "Xournal++", "xournalpp", R.string.catalog_xournal, 0xFF2A6FB0, 260, GTK + "xournalpp"),
            software("filezilla", "FileZilla", "filezilla", R.string.catalog_filezilla, 0xFFBF0000, 270, GTK + "filezilla"),
            software("sqlite", "DB Browser", "sqlitebrowser", R.string.catalog_sqlite, 0xFF4B7BA6, 370, QT + "sqlitebrowser"),
        )
    }

    /** Sans accents ni majuscules, pour la recherche. */
    fun plain(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase()

    // Sites

    /** L'adresse complète d'un site tapé ou collé, ou nul si ce n'en est pas une. */
    fun address(text: String): String? {
        val typed = text.trim()
        val scheme = when {
            Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(typed) -> ""
            Regex("(localhost|127\\.0\\.0\\.1)([:/].*)?").matches(typed) -> "http://"
            else -> "https://"
        }
        val uri = Uri.parse(scheme + typed).normalizeScheme()
        val host = uri.host.orEmpty()
        val valid = (uri.scheme == "http" || uri.scheme == "https") && ('.' in host.trim('.') || host == "localhost") &&
            '@' !in uri.authority.orEmpty() && typed.none { it.isWhitespace() || it.isISOControl() }
        return if (valid) uri.toString() else null
    }

    fun site(context: Context, address: String): App =
        entries(context).map { it.app }.find { it.kind == Kind.WEB && it.target.trimEnd('/') == address.trimEnd('/') }
            ?: App("site-" + address.hashCode().toUInt().toString(36), Uri.parse(address).host!!.removePrefix("www."), Kind.WEB, address)

    // Déjà dans Linux

    /** Logiciels présents dans Linux, à proposer pour l'accueil. À appeler hors du fil principal. */
    fun present(context: Context, linux: Linux): List<CatalogEntry> =
        programs(linux).filter { it.visible && program(it.command) !in listOf("claude-desktop", "brave-browser-stable") }.map {
            // shortcut: l'écran entier est agrandi, donc un peu moins net ; à affiner en lisant si le logiciel utilise GTK 3 ou Qt.
            CatalogEntry(App("linux-" + it.id, it.name, if (it.terminal) Kind.TOOL else Kind.DESKTOP, it.command),
                context.getString(R.string.catalog_present_text), icon = AppIcons.file(linux, it.icon))
        }

    /** La commande [name] si elle existe dans Linux. */
    fun command(context: Context, linux: Linux, name: String): CatalogEntry? {
        if (!Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}").matches(name)) return null
        // Beaucoup sont des liens absolus, que seul Linux sait suivre : leur présence suffit.
        val path = listOf("/usr/bin", "/usr/local/bin", "/usr/games").map { "$it/$name" }
            .find { Files.exists(linux.file(it).toPath(), LinkOption.NOFOLLOW_LINKS) } ?: return null
        // Une commande qui finit tout de suite laisse le temps de lire sa réponse.
        return CatalogEntry(App("commande-$name", name, Kind.TOOL, "$path; [ \$SECONDS -gt 3 ] || exec bash"), context.getString(R.string.catalog_command, name))
    }

    /** Le nom du programme lancé par [command], sans son dossier ni ses réglages. */
    fun program(command: String) =
        words(command).dropWhile { it == "env" || '=' in it }.firstOrNull().orEmpty().removeSuffix(";").trim('\'').substringAfterLast('/')

    /** À appeler hors du fil principal. */
    fun programs(linux: Linux): List<LinuxProgram> = linux.file("/usr/share/applications").listFiles().orEmpty()
        .filter { it.extension == "desktop" && it.isFile && it.length() < 500_000 }.sorted()
        .mapNotNull { runCatching { read(it) }.getOrNull() }

    /** Ces fichiers viennent de n'importe quel logiciel : rien n'y est pris tel quel. */
    private fun read(file: File): LinuxProgram? {
        val keys = mutableMapOf<String, String>()
        var inside = false
        file.forEachLine { line ->
            if (line.startsWith("[")) inside = line.trim() == "[Desktop Entry]"
            else if (inside && '=' in line) keys[line.substringBefore('=').trim()] = clean(line.substringAfter('='))
        }
        val name = (keys["Name[fr]"] ?: keys["Name"]).orEmpty().take(60)
        // « %f », « %U »… : la place des fichiers à ouvrir, ajoutés par KornLinux lui-même.
        val command = words(keys["Exec"].orEmpty()).filterNot { Regex(".*%[a-zA-Z]").matches(it) }.joinToString(" ") { quote(it.replace("%%", "%")) }
        if (name.isEmpty() || command.isEmpty() || keys["Type"] != "Application") return null
        return LinuxProgram(
            file.nameWithoutExtension.lowercase().replace(Regex("[^a-z0-9]+"), "-"), name, command, keys["Icon"].orEmpty(),
            terminal = keys["Terminal"] == "true",
            visible = keys["NoDisplay"] != "true" && keys["Hidden"] != "true" && "OnlyShowIn" !in keys,
        )
    }

    private fun clean(text: String) =
        text.map { if (it.isISOControl() || it.category == CharCategory.FORMAT) ' ' else it }.joinToString("").trim()

    /** Découpe une commande sans l'interpréter : un « ; » ou un « $ » écrit dans un de ces fichiers reste du texte. */
    private fun words(command: String) = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"|\\S+").findAll(command)
        .map { it.groups[1]?.value?.replace(Regex("\\\\(.)"), "$1") ?: it.value }.toList()

    private fun quote(word: String) =
        if (Regex("[A-Za-z0-9_./:=@%+,-]+").matches(word)) word else "'" + word.replace("'", "'\\''") + "'"
}
