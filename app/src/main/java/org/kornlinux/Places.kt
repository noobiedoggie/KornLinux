package org.kornlinux

import android.net.Uri
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId

/** Type d'un élément, d'après son nom. */
enum class FileKind(val icon: Int) {
    FOLDER(R.drawable.ic_files_folder), PAGE(R.drawable.ic_files_page), IMAGE(R.drawable.ic_files_image),
    SOUND(R.drawable.ic_files_sound), VIDEO(R.drawable.ic_files_video), ARCHIVE(R.drawable.ic_files_archive),
    TEXT(R.drawable.ic_files_text), OTHER(R.drawable.ic_files_file);

    companion object {
        val ARCHIVES = Regex("\\.(zip|tar|tar\\.gz|tgz)$", RegexOption.IGNORE_CASE)
        private val PAGES = setOf("html", "htm", "xhtml")
        private val CODE = ("js mjs cjs ts mts cts tsx jsx json css scss vue svelte py sh bash kt kts java gradle c h cpp hpp cs rs go rb php " +
            "lua sql yml yaml toml ini conf cfg properties md txt csv xml log").split(" ").toSet()

        fun mime(name: String): String? = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension(name))
        fun extension(name: String) = name.substringAfterLast('.', "").lowercase()

        fun of(name: String): FileKind {
            val mime = mime(name).orEmpty()
            return when {
                ARCHIVES.containsMatchIn(name) -> ARCHIVE
                extension(name) in PAGES -> PAGE
                // Avant les types d'Android : pour lui, « .ts » est une vidéo.
                extension(name) in CODE || mime.startsWith("text/") -> TEXT
                mime.startsWith("image/") -> IMAGE
                mime.startsWith("audio/") -> SOUND
                mime.startsWith("video/") -> VIDEO
                else -> OTHER
            }
        }
    }
}

/** Les quatre emplacements visibles. Le reste d'Ubuntu et de KornLinux est hors de portée. */
class Places(private val linux: Linux) {
    /** La Corbeille de freedesktop, partagée avec les logiciels Linux. */
    val trash = File(linux.root, "root/.local/share/Trash/files")
    val all = listOf(linux.projects, linux.downloads, linux.shared, trash)

    /** Dossiers compressés avant un partage : jamais montrés, mais lisibles par l'appli qui les reçoit. */
    val outbox = File(linux.root, "root/.cache/kornlinux/partage")

    /**
     * [file] débarrassé des liens et des « .. », s'il est dans un emplacement visible ; sinon nul.
     * L'emplacement lui-même n'est pas suivi : s'il était remplacé par un lien, plus rien n'y serait visible.
     */
    fun real(file: File, among: List<File> = all): File? = try {
        val link = if (isLink(file)) readLink(file) else null
        val path = when {
            // Un lien physique de PRoot est un fichier ordinaire : seul son dossier est à vérifier.
            link != null && hardLink(file) != null -> File(file.parentFile!!.canonicalFile, file.name)
            // Un raccourci créé dans Linux donne un chemin de Linux, qui n'a pas de sens pour Android.
            link?.startsWith("/") == true -> linux.file(link).canonicalFile
            else -> file.canonicalFile
        }
        among.firstNotNullOfOrNull { place ->
            val base = if (place == linux.shared) place.canonicalFile else File(linux.root.canonicalFile, place.relativeTo(linux.root).path)
            if (path.startsWith(base)) File(place, path.relativeTo(base).path) else null
        }
    } catch (_: IOException) { null }

    /** L'emplacement qui contient [file]. */
    fun of(file: File) = all.first { file.startsWith(it) }

    /**
     * Android interdit les liens physiques, dont Git se sert : PRoot les remplace par un lien vers « .l2s.nom0001 », lui-même
     * un lien vers les données, « .l2s.nom0001.0002 » (le nombre de noms). Rend ces données, ou nul pour un vrai raccourci.
     */
    fun hardLink(file: File): File? {
        val first = File(readLink(file)?.takeIf { "/.l2s." in it } ?: return null)
        if (!first.name.startsWith(".l2s.")) return null
        val middle = if (readLink(first) != null) first else {
            // Un dossier a été renommé : PRoot a noté l'ancien chemin, mais le lien et ses données ont bougé ensemble.
            var gone = first.parentFile!!
            if (gone.exists()) gone = first
            while (gone.parentFile?.exists() == false) gone = gone.parentFile!!
            val below = if (gone == first) first.name else first.relativeTo(gone).path
            generateSequence(file.parentFile) { it.parentFile }.map { File(it, below) }.firstOrNull { readLink(it) != null } ?: return null
        }
        val last = File(readLink(middle) ?: return null)
        return listOf(last, File(middle.parentFile, last.name))
            .firstOrNull { it.name.startsWith(first.name + ".") && LINKED.matches(it.name) && it.isFile }
    }

    /** Le fichier qui contient vraiment les données de [file]. */
    fun data(file: File) = if (isLink(file)) hardLink(file) ?: file else file

    // Corbeille

    class Trashed(val origin: File?, val date: Long)

    fun info(file: File) = File(trash.parentFile, "info/${file.name}.trashinfo")

    /** D'où vient [file], un élément de la Corbeille. [Trashed.origin] est nul si ce n'est pas un endroit visible. */
    fun trashed(file: File): Trashed {
        // La fiche peut venir de n'importe quel logiciel Linux.
        val lines = info(file).takeIf { it.length() in 1..20_000 }?.let { runCatching { it.readLines() }.getOrNull() }.orEmpty()
        fun value(key: String) = lines.firstOrNull { it.startsWith("$key=") }?.substringAfter("=")
        val origin = value("Path")?.let(Uri::decode)?.takeIf { it.startsWith("/") }?.let { real(linux.file(it)) }
            ?.takeIf { it !in all && !it.startsWith(trash) }
        val date = runCatching { LocalDateTime.parse(value("DeletionDate")!!.trim()).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }
        return Trashed(origin, date.getOrElse { file.lastModified() })
    }

    companion object {
        /** Les données d'un lien physique de PRoot ; le groupe 1 est le nombre de noms. */
        val LINKED = Regex("\\.l2s\\..*\\d{4}\\.(\\d{4,9})")

        /** Ce que dit le disque de [file] lui-même, sans suivre un lien ; nul s'il n'existe pas. */
        fun stat(file: File): StructStat? = try { Os.lstat(file.path) } catch (_: ErrnoException) { null }
        fun readLink(file: File): String? = try { Os.readlink(file.path) } catch (_: ErrnoException) { null }
        fun exists(file: File) = stat(file) != null
        fun isFolder(file: File) = stat(file)?.let { OsConstants.S_ISDIR(it.st_mode) } == true
        fun isLink(file: File) = stat(file)?.let { OsConstants.S_ISLNK(it.st_mode) } == true
        fun date(stat: StructStat) = stat.st_mtim.tv_sec * 1000 + stat.st_mtim.tv_nsec / 1_000_000

        /** [name], ou « nom (2) » s'il est déjà pris. */
        fun unique(name: String, folder: Boolean, taken: (String) -> Boolean): String {
            if (!taken(name)) return name
            val ending = if (folder) "" else ending(name)
            val base = name.removeSuffix(ending)
            return generateSequence(2) { it + 1 }.map { "$base ($it)$ending" }.first { !taken(it) }
        }

        /** « .txt », « .tar.gz »… ou rien. */
        fun ending(name: String) = Regex("(\\.tar)?\\.[^. ]{1,10}$").find(name, 1)?.value.orEmpty()

        /** Un nom que l'utilisateur peut donner : il resterait invisible avec un point devant. */
        fun isValid(name: String) = '/' !in name && !name.startsWith(".") && name.none { it.isISOControl() } && name.toByteArray().size <= 255

        /** Un nom sûr tiré de [name], venu d'une autre appli. */
        fun safe(name: String): String {
            val clean = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\p{Cntrl}<>:\"|?*]"), "_").trim().trimStart('.')
            return short(clean).ifEmpty { "fichier" }
        }

        /** Laisse de la place pour « (2) » ou « .trashinfo » : un nom ne dépasse pas 255 octets. */
        fun short(name: String) = if (name.toByteArray().size <= 230) name else name.take(50) + ending(name)
    }
}
