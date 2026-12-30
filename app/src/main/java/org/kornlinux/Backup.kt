package org.kornlinux

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Place prise par [folder], sans suivre les liens. Bloquant. */
fun folderSize(folder: File): Long {
    var total = 0L
    if (folder.isDirectory) Files.walkFileTree(folder.toPath(), object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult { total += attributes.size(); return FileVisitResult.CONTINUE }
        override fun visitFileFailed(file: Path, error: IOException) = FileVisitResult.CONTINUE
        override fun postVisitDirectory(folder: Path, error: IOException?) = FileVisitResult.CONTINUE
    })
    return total
}

/** Efface [file] sans suivre les liens, même s'il contient des dossiers en lecture seule. Bloquant. */
fun erase(file: File) {
    ProcessBuilder("/system/bin/sh", "-c", "chmod -R u+rwX \"\$0\"; rm -rf \"\$0\"", file.path)
        .redirectErrorStream(true).redirectOutput(File("/dev/null")).start().waitFor()
    if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) throw IOException("Impossible d'effacer $file")
}

/**
 * La sauvegarde : un fichier zip avec les projets, les applis de l'accueil et les réglages. Rien d'autre n'y entre, donc
 * jamais la connexion à Claude. Tout est bloquant, sauf [apply], et se fait dans un [Work].
 */
object Backup {
    class NoSpace : IOException("Pas assez de place")

    /** Une sauvegarde lue et vérifiée, encore à part dans [folder]. */
    class Content(private val folder: File) {
        val projects = File(folder, "projets")
        val icons = File(folder, "icones")
        var options: JSONObject? = null
        var apps = emptyList<App>()
        var bitmaps = emptyMap<String, Bitmap>()

        /** Des applis ou des liens douteux ont été laissés de côté. */
        var incomplete = false
    }

    private const val HEADER = "kornlinux.json"
    private const val OPTIONS = "reglages.json"
    private const val APPS = "applis.json"
    private const val ICONS = "icones/"
    private const val PROJECTS = "projets/"
    private val ICON = Regex("[A-Za-z0-9_-]{1,200}\\.png")

    /** Toujours en dernier : s'il manque, le fichier a été coupé. */
    private const val END = "fin"

    // Nature d'un élément, dans le champ libre du zip, qui ne sait garder ni les droits ni les liens.
    private const val FILE = 0
    private const val PROGRAM = 1
    private const val LINK = 2

    private const val MAX_ENTRIES = 2_000_000

    /** Place prise par un fichier, même vide. */
    private const val BLOCK = 4096L

    /** Le zip ne sait pas noter une date d'avant 1980. */
    private const val OLDEST = 315_662_400_000L

    /** Place toujours laissée au téléphone. */
    private const val RESERVE = 500_000_000L

    /** Un seul [Work] tourne à la fois : un seul tampon suffit, même pour cent mille petits fichiers. */
    private val buffer = ByteArray(1 shl 16)

    /** Extraction en cours, effacée ensuite. */
    fun folder(context: Context) = File(context.filesDir, "restauration")

    /** Écrit la sauvegarde dans [uri] puis la relit. Rend le nombre de fichiers illisibles, donc absents. */
    fun save(context: Context, linux: Linux, options: Options, uri: Uri): Int = try {
        val (missing, entries, bytes) = write(context, linux, options, uri)
        verify(context, uri, entries, bytes)
        options.lastBackup = System.currentTimeMillis()
        missing
    } catch (e: Throwable) {
        // Une moitié de sauvegarde donnerait une fausse sécurité.
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.onFailure { linux.log("Sauvegarde à effacer : $it") }
        throw e
    }

    private fun write(context: Context, linux: Linux, options: Options, uri: Uri): Triple<Int, Int, Long> {
        val root = linux.projects.toPath()
        val realRoot = root.toRealPath()
        val total = folderSize(linux.projects)
        var missing = 0
        var entries = 0
        var bytes = 0L
        val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Fichier refusé : $uri")
        ZipOutputStream(output.buffered(1 shl 16)).use { zip ->
            zip.setLevel(Deflater.BEST_SPEED)

            fun add(name: String, input: InputStream, kind: Int = FILE, time: Long = System.currentTimeMillis()) {
                zip.putNextEntry(ZipEntry(name).apply { this.time = time.coerceAtLeast(OLDEST); extra = byteArrayOf('K'.code.toByte(), 'L'.code.toByte(), 1, 0, kind.toByte()) })
                input.use { copy(it, zip) { n -> bytes += n; Work.step((bytes / (total + 1f)).coerceAtMost(1f) * 0.7f) } }
                zip.closeEntry()
                entries++
            }

            fun skip(name: String, reason: Any?) { missing++; linux.log("Absent de la sauvegarde : $name ($reason)") }

            fun addFile(name: String, file: Path, attributes: BasicFileAttributes) {
                val input = try { Files.newInputStream(file, NOFOLLOW_LINKS) } catch (e: IOException) { return skip(name, e) }
                add(name, input, if (Files.isExecutable(file)) PROGRAM else FILE, attributes.lastModifiedTime().toMillis())
            }

            add(HEADER, JSONObject().put("version", 1).put("size", total).toString().byteInputStream())
            add(OPTIONS, JSONObject().put("taille", options.size).put("net", options.sharp).put("performances", options.performance)
                .put("concentration", options.focus).put("bloque", options.locked)
                .put("petit clavier", options.smallKeyboard).put("correction", options.correction).put("programmes", options.unlimited).toString().byteInputStream())
            File(context.filesDir, "applis.json").takeIf { it.exists() }?.let { add(APPS, it.inputStream()) }
            File(context.filesDir, "icones").listFiles().orEmpty().filter { it.name.matches(ICON) }.forEach { add(ICONS + it.name, it.inputStream()) }

            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(folder: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (folder != root) add("$PROJECTS${root.relativize(folder)}/", ByteArray(0).inputStream())
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    if (isHardLinkPart(file)) return FileVisitResult.CONTINUE
                    val name = "$PROJECTS${root.relativize(file)}"
                    when {
                        attributes.isSymbolicLink -> {
                            val target = try { Files.readSymbolicLink(file) } catch (e: IOException) { skip(name, e); return FileVisitResult.CONTINUE }
                            if (!isHardLinkPart(target)) add(name, target.toString().byteInputStream(), LINK)
                            else {
                                // Un lien physique imité par PRoot : c'est son contenu qui compte, s'il est bien dans les projets.
                                val real = runCatching { file.toRealPath() }.getOrNull()
                                if (real != null && real.startsWith(realRoot) && Files.isRegularFile(real, NOFOLLOW_LINKS))
                                    addFile(name, real, Files.readAttributes(real, BasicFileAttributes::class.java, NOFOLLOW_LINKS))
                                else skip(name, target)
                            }
                        }
                        attributes.isRegularFile -> addFile(name, file, attributes)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, error: IOException): FileVisitResult { skip(file.toString(), error); return FileVisitResult.CONTINUE }
                override fun postVisitDirectory(folder: Path, error: IOException?): FileVisitResult {
                    if (error != null) skip(folder.toString(), error)
                    return FileVisitResult.CONTINUE
                }
            })
            add(END, ByteArray(0).inputStream())
        }
        return Triple(missing, entries, bytes)
    }

    private fun isHardLinkPart(file: Path) = file.fileName?.toString()?.startsWith(".l2s.") == true

    /** Relit tout : ZipInputStream compare la somme de contrôle de chaque élément. */
    private fun verify(context: Context, uri: Uri, entries: Int, bytes: Long) {
        var last = ""
        var count = 0
        var read = 0L
        open(context, uri).use { zip ->
            while (true) {
                last = (zip.nextEntry ?: break).name
                count++
                copy(zip, null) { n -> read += n; Work.step(0.7f + 0.3f * read / (bytes + 1f)) }
            }
        }
        if (last != END || count != entries || read != bytes) throw IOException("Relecture : $count éléments sur $entries, $read octets sur $bytes")
    }

    /** Lit [uri] dans un dossier à part, sans rien changer ailleurs. Il vient de l'extérieur : rien n'y est cru sur parole. */
    fun read(context: Context, linux: Linux, uri: Uri): Content {
        val folder = folder(context)
        erase(folder)
        try {
            return Content(folder).also { extract(context, linux, uri, it) }
        } catch (e: Throwable) {
            runCatching { erase(folder) }
            throw e
        }
    }

    private fun extract(context: Context, linux: Linux, uri: Uri, content: Content) {
        if (!content.projects.mkdirs() || !content.icons.mkdirs()) throw IOException("Dossier refusé : ${content.projects}")
        val limit = context.filesDir.usableSpace - RESERVE
        val links = mutableListOf<Pair<File, String>>()
        var apps: String? = null
        var bytes = 0L
        var count = 0
        open(context, uri).use { zip ->
            if (zip.nextEntry?.name != HEADER) throw IOException("Pas une sauvegarde")
            val header = JSONObject(small(zip))
            if (header.getInt("version") != 1) throw IOException("Version inconnue")
            val total = header.getLong("size")
            if (total > limit) throw NoSpace()

            /** Refuse d'écrire par-dessus un fichier déjà extrait, et de remplir le téléphone. */
            fun extractTo(file: File) = Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                copy(zip, output) { n ->
                    bytes += n
                    if (bytes + count * BLOCK > limit) throw NoSpace()
                    Work.step((bytes / (total + 1f)).coerceAtMost(1f))
                }
            }

            while (true) {
                val entry = zip.nextEntry ?: throw IOException("Sauvegarde coupée")
                val name = entry.name
                if (++count > MAX_ENTRIES) throw IOException("Trop d'éléments")
                when {
                    name == END -> break
                    name == OPTIONS -> content.options = JSONObject(small(zip))
                    name == APPS -> apps = small(zip)
                    name.startsWith(ICONS) -> {
                        val icon = name.removePrefix(ICONS)
                        if (!icon.matches(ICON)) throw IOException("Icône refusée : $name")
                        extractTo(File(content.icons, icon))
                    }
                    name.startsWith(PROJECTS) -> {
                        val path = name.removePrefix(PROJECTS).removeSuffix("/")
                        if (path.split("/").any { it.isEmpty() || it == "." || it == ".." || '\u0000' in it }) throw IOException("Chemin refusé : $name")
                        val file = File(content.projects, path)
                        file.parentFile!!.mkdirs()
                        val kind = entry.extra?.takeIf { it.size >= 5 && it[0] == 'K'.code.toByte() && it[1] == 'L'.code.toByte() }?.get(4)?.toInt() ?: FILE
                        when {
                            name.endsWith("/") -> if (!file.isDirectory && !file.mkdir()) throw IOException("Dossier refusé : $name")
                            // Créés à la fin : d'ici là, aucun fichier ne peut passer par un lien pour sortir du dossier.
                            kind == LINK -> links += file to small(zip, 4096)
                            else -> {
                                extractTo(file)
                                if (kind == PROGRAM) file.setExecutable(true, false)
                                file.setLastModified(entry.time)
                            }
                        }
                    }
                    else -> throw IOException("Élément inconnu : $name")
                }
            }
        }
        val (safe, unsafe) = links.partition { (file, target) -> isSafe(file.relativeTo(content.projects).path, target) }
        // Tous les dossiers d'abord : si un lien porte le nom de l'un d'eux, sa création échoue et tout est refusé.
        safe.forEach { (file, _) -> file.parentFile!!.mkdirs() }
        safe.forEach { (file, target) -> Files.createSymbolicLink(file.toPath(), Paths.get(target)) }
        unsafe.forEach { (file, target) -> linux.log("Lien laissé de côté : $file -> $target") }

        val list = JSONArray(apps ?: "[]")
        content.apps = (0 until minOf(list.length(), 300)).mapNotNull { list.optJSONObject(it)?.let(::app) }.distinctBy { it.id }
        content.incomplete = unsafe.isNotEmpty() || content.apps.size < list.length()
        content.bitmaps = content.apps.mapNotNull { app -> icon(File(content.icons, Apps.iconFile(app).name))?.let { app.id to it } }.toMap()
    }

    /** Un lien ne peut mener qu'aux projets ou aux programmes de Linux, jamais aux fichiers privés. [link] part du dossier des projets. */
    private fun isSafe(link: String, target: String): Boolean {
        // « .. » après un nom pourrait remonter à travers un autre lien.
        if (target.isEmpty() || '\u0000' in target || target.split("/").dropWhile { it == ".." || it == "." || it.isEmpty() }.any { it == ".." }) return false
        val full = Paths.get("/root/Projets", link).parent.resolve(target).normalize()
        return listOf("/root/Projets", "/usr", "/bin", "/opt").any { full.startsWith(it) }
    }

    /** Une appli de la sauvegarde, ou null si elle a l'air fausse : sa commande et ses paquets seront lancés un jour. */
    private fun app(o: JSONObject): App? {
        val id = o.optString("id")
        val name = o.optString("name").trim()
        val target = o.optString("target")
        val packages = o.optJSONArray("packages") ?: JSONArray()
        val names = (0 until minOf(packages.length(), 200)).map { packages.optString(it) }
        if (name.isEmpty() || name.length > 100 || target.length > 4000 || (name + target).any { it.isISOControl() }) return null
        listOf(Apps.CLAUDE, Apps.BROWSER, Apps.BRAVE, Apps.TERMINAL, Apps.FILES, Apps.CATALOG, Apps.SETTINGS).find { it.id == id }?.let { return it.copy(name = name) }
        if (!id.matches(Regex("[A-Za-z0-9][\\w.:/+@-]{0,199}")) || ".." in id) return null
        // Un tiret à la fin voudrait dire « supprimer » pour apt.
        if (!names.all { it.matches(Regex("[a-z0-9][a-z0-9.+-]{0,99}")) && !it.endsWith("-") }) return null
        val kind = when (o.optString("kind")) {
            "WEB" -> Kind.WEB.takeIf {
                target.startsWith("https://") || target.startsWith("http://") ||
                    listOf("/root/Projets/", "/root/Downloads/", "/root/Telephone/").any { target.startsWith(it) } && ".." !in target.split("/")
            }
            "TOOL" -> Kind.TOOL
            "DESKTOP" -> Kind.DESKTOP
            else -> null
        } ?: return null
        return App(id, name, kind, target, names, o.optBoolean("scales"))
    }

    private fun icon(file: File): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, size)
        return if (size.outWidth in 1..1024 && size.outHeight in 1..1024) BitmapFactory.decodeFile(file.path) else null
    }

    /** Range les projets de [content] à côté de ceux d'ici : aucun n'est écrasé, un nom déjà pris devient « nom (2) ». */
    fun place(linux: Linux, content: Content) {
        content.projects.listFiles().orEmpty().forEach { file ->
            val dot = if (file.isDirectory) -1 else file.name.lastIndexOf('.')
            val (base, end) = if (dot > 0) file.name.substring(0, dot) to file.name.substring(dot) else file.name to ""
            val target = generateSequence(1) { it + 1 }.map { File(linux.projects, if (it == 1) file.name else "$base ($it)$end") }
                .first { !Files.exists(it.toPath(), NOFOLLOW_LINKS) }
            if (!file.renameTo(target)) throw IOException("Impossible de ranger $file")
        }
    }

    /** Remplace les réglages et remet les applis qui manquent à l'accueil, dans l'ordre de la sauvegarde. Sur le fil principal. */
    fun apply(shell: Shell, content: Content) {
        val options = shell.options
        content.options?.let {
            options.size = it.optInt("taille", options.size).coerceIn(0, 2)
            options.sharp = it.optBoolean("net", options.sharp)
            options.performance = it.optBoolean("performances", options.performance)
            options.focus = it.optBoolean("concentration", options.focus)
            options.locked = it.optBoolean("bloque", options.locked)
            options.smallKeyboard = it.optBoolean("petit clavier", options.smallKeyboard)
            options.correction = it.optBoolean("correction", options.correction)
            options.unlimited = it.optBoolean("programmes", options.unlimited)
        }
        content.apps.forEach { app ->
            content.bitmaps[app.id]?.let { Apps.saveIcon(app, it) }
            val here = Apps.find(app.id)
            if (here == null) Installer.install(shell, app) else if (here.name != app.name) Apps.rename(here, app.name)
        }
        content.apps.forEachIndexed { index, app -> Apps.find(app.id)?.let { Apps.move(it, index) } }
        Modes.enter(shell)
    }

    private fun open(context: Context, uri: Uri) =
        ZipInputStream((context.contentResolver.openInputStream(uri) ?: throw IOException("Fichier refusé : $uri")).buffered(1 shl 16))

    private fun small(zip: InputStream, max: Int = 2_000_000): String {
        val output = ByteArrayOutputStream()
        copy(zip, output) { n -> if (output.size() + n > max) throw IOException("Élément trop grand") }
        return output.toString("UTF-8")
    }

    /** Copie jusqu'au bout ; [onChunk] reçoit la taille de chaque morceau avant son écriture. */
    private inline fun copy(input: InputStream, output: OutputStream?, onChunk: (Int) -> Unit) {
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return
            onChunk(n)
            output?.write(buffer, 0, n)
        }
    }
}
