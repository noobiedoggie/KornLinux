package org.kornlinux

import android.net.Uri
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.S_ISDIR
import android.system.OsConstants.S_ISLNK
import android.system.OsConstants.S_ISREG
import android.system.StructStat
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Une erreur dont la phrase, [text], peut être montrée telle quelle. */
class FileProblem(val text: Int) : IOException()

/** L'utilisateur a arrêté le travail. */
class FileStopped : IOException()

/**
 * Un travail sur des fichiers : copier, déplacer, supprimer, compresser… Toutes ses fonctions bloquent, à appeler hors du
 * fil principal, avec des fichiers sans lien ni « .. » (voir [Places.real]). Rien n'est jamais écrasé, et ce qui est en
 * cours se fait à part : le résultat n'apparaît qu'une fois complet. [onProgress] reçoit de 0 à 1.
 */
class FileWork(private val linux: Linux, private val onProgress: (Float) -> Unit = {}) {
    private val places = Places(linux)
    @Volatile private var stopped = false
    private var total = 0L
    private var done = 0L
    private var limit = Long.MAX_VALUE
    private var lastCheck = 0L
    private var room = linux.root
    private val buffer by lazy { ByteArray(1 shl 18) }

    /** Raccourcis laissés de côté : ni le stockage du téléphone ni un .zip ne savent les garder. */
    var skipped = 0
        private set

    /** Appelable de n'importe quel fil. */
    fun stop() { stopped = true }

    // Copier et déplacer

    /** Copie [sources] dans [folder] et rend les copies. */
    fun copy(sources: List<File>, folder: File) = transfer(sources, folder, move = false)

    /** Déplace [sources] dans [folder] ; ce qui sort de la Corbeille reprend son nom d'origine. */
    fun move(sources: List<File>, folder: File) = transfer(sources.filter { it.parentFile != folder }, folder, move = true)

    private fun transfer(sources: List<File>, folder: File, move: Boolean): List<File> {
        if (sources.any { folder.startsWith(it) }) throw FileProblem(R.string.files_error_inside)
        folder.mkdirs()
        expect(sources.filter { !move || !sameDisk(it, folder) }, folder)
        return sources.map { source ->
            val trashed = source.parentFile == places.trash
            place(source, folder, if (trashed) places.trashed(source).origin?.name ?: source.name else source.name, move)
                .also { if (trashed && !Places.exists(source)) places.info(source).delete() }
        }
    }

    /** Met [source] dans [folder] sous le nom [name], ou un nom voisin s'il est pris. */
    private fun place(source: File, folder: File, name: String, move: Boolean): File {
        folder.mkdirs()
        if (move && sameDisk(source, folder)) {
            keepOutsideNames(source)
            return settle(source, folder, name)
        }
        return staged(folder) { temp ->
            val began = System.currentTimeMillis()
            val before = skipped
            val copy = File(temp, "copie")
            duplicate(source, copy)
            if (move) verify(source, copy, began)
            val target = settle(copy, folder, name)
            // Un raccourci laissé de côté n'existe que dans l'original : il est alors gardé.
            if (move && skipped == before) try {
                keepOutsideNames(source)
                wipe(source)
            } catch (e: Exception) {
                linux.log("Original gardé, $source : $e")
                throw FileProblem(R.string.files_error_original)
            }
            target
        }
    }

    private fun duplicate(source: File, target: File) {
        val data = places.data(source)
        val stat = Os.lstat(data.path)
        when {
            S_ISLNK(stat.st_mode) -> {
                try { Os.symlink(Os.readlink(source.path), target.path) } catch (_: ErrnoException) { skipped++ }
                return
            }
            S_ISDIR(stat.st_mode) -> {
                if (!target.mkdir()) throw IOException("Impossible de créer $target")
                children(source).forEach { duplicate(it, File(target, it.name)) }
            }
            S_ISREG(stat.st_mode) -> FileInputStream(data).use { pour(it, target) }
            else -> return      // prise ou tube d'un programme : rien à copier
        }
        dress(target, stat)
        advance(ENTRY)
    }

    /** Avant d'effacer un original : tout est dans la copie, et rien n'a changé pendant qu'on la faisait. */
    private fun verify(source: File, copy: File, began: Long) {
        val data = places.data(source)
        val stat = Os.lstat(data.path)
        val complete = when {
            S_ISDIR(stat.st_mode) -> copy.isDirectory
            S_ISREG(stat.st_mode) -> copy.isFile && copy.length() == stat.st_size
            else -> return
        }
        if (!complete || stat.st_ctim.tv_sec * 1000 + stat.st_ctim.tv_nsec / 1_000_000 > began) throw FileProblem(R.string.files_error_changed)
        if (S_ISDIR(stat.st_mode)) children(source).forEach { verify(it, File(copy, it.name), began) }
    }

    private fun children(folder: File) =
        (folder.list() ?: throw IOException("Dossier illisible : $folder")).filter { !it.startsWith(".l2s.") }.map { File(folder, it) }

    /** Droits et date de l'original. Le stockage du téléphone ne garde pas les droits. */
    private fun dress(file: File, stat: StructStat) {
        runCatching { Os.chmod(file.path, stat.st_mode and 0x1FF) }
        file.setLastModified(Places.date(stat))
    }

    /**
     * Les données d'un lien physique sont à côté de son premier nom (voir [Places.hardLink]). Avant de déplacer ou d'effacer
     * le dossier [tree] qui les contient, chaque nom resté ailleurs, par exemple après un « git clone » local, en reçoit une copie.
     */
    private fun keepOutsideNames(tree: File) {
        if (!Places.isFolder(tree)) return
        val outside = HashMap<File, Int>()
        visit(tree) { file, stat ->
            if (S_ISREG(stat.st_mode)) {
                Places.LINKED.matchEntire(file.name)?.let { outside.merge(file.canonicalFile, it.groupValues[1].toInt()) { a, b -> a + b } }
            } else if (S_ISLNK(stat.st_mode) && !file.name.startsWith(".l2s.")) {
                places.hardLink(file)?.let { outside.merge(it.canonicalFile, -1) { a, b -> a + b } }
            }
            true
        }
        val wanted = outside.filterValues { it > 0 }.keys
        if (wanted.isEmpty()) return
        for (place in places.all) visit(place) { file, stat ->
            if (S_ISLNK(stat.st_mode) && !file.name.startsWith(".l2s.")) {
                places.hardLink(file)?.takeIf { it.canonicalFile in wanted }?.let { data ->
                    replace(file, data) { target -> FileInputStream(data).use { pour(it, target) } }
                }
            }
            file != tree
        }
    }

    // Corbeille

    /** Met [files] à la Corbeille et rend leur nouvelle place, à donner à [restore] pour annuler. */
    fun trash(files: List<File>): List<File> {
        places.trash.mkdirs()
        File(places.trash.parentFile, "info").mkdirs()
        expect(files.filter { !sameDisk(it, places.trash) }, places.trash)
        return files.map { file ->
            val name = Places.unique(Places.short(file.name), Places.isFolder(file)) { name ->
                File(places.trash, name).let { Places.exists(it) || places.info(it).exists() }
            }
            val trashed = File(places.trash, name)
            // La fiche d'abord, comme le veut freedesktop : elle réserve le nom.
            val date = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))
            val text = "[Trash Info]\nPath=${Uri.encode(linux.path(file), "/")}\nDeletionDate=$date\n"
            Files.write(places.info(trashed).toPath(), text.toByteArray(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            try { place(file, places.trash, name, move = true) } finally { if (!Places.exists(trashed)) places.info(trashed).delete() }
        }
    }

    /** Remet [files], des éléments de la Corbeille, à leur place d'origine, ou dans Téléchargements si elle n'est pas visible. */
    fun restore(files: List<File>): List<File> = files.map { file ->
        val origin = places.trashed(file).origin
        val folder = origin?.parentFile ?: linux.downloads
        if (!folder.mkdirs() && !folder.isDirectory) throw IOException("Dossier inaccessible : $folder")
        if (!sameDisk(file, folder)) expect(listOf(file), folder)
        place(file, folder, origin?.name ?: file.name, move = true).also { if (!Places.exists(file)) places.info(file).delete() }
    }

    /** Efface pour toujours [files], des éléments de la Corbeille. */
    fun erase(files: List<File>) = files.forEach { file ->
        if (stopped) throw FileStopped()
        keepOutsideNames(file)
        wipe(file)
        places.info(file).delete()
    }

    fun emptyTrash() {
        erase(places.trash.listFiles().orEmpty().toList())
        // Fiches restées seules.
        File(places.trash.parentFile, "info").listFiles().orEmpty()
            .filter { !Places.exists(File(places.trash, it.name.removeSuffix(".trashinfo"))) }.forEach { it.delete() }
    }

    /**
     * Efface sans jamais suivre un lien.
     * shortcut: effacer un seul nom d'un lien physique laisse ses données cachées à côté, à compter si la place en souffre.
     */
    private fun wipe(file: File) {
        val stat = Places.stat(file) ?: return
        if (S_ISDIR(stat.st_mode)) {
            if (stat.st_mode and 0x1C0 != 0x1C0) Os.chmod(file.path, 0x1C0)     // dossier en lecture seule
            file.listFiles()?.forEach(::wipe)
        }
        if (!file.delete() && Places.exists(file)) throw IOException("Impossible d'effacer $file")
    }

    // Créer, renommer, écrire

    fun create(folder: File, name: String, isFolder: Boolean): File {
        if (!Places.isValid(name)) throw FileProblem(R.string.files_error_name)
        folder.mkdirs()
        val file = File(folder, name)
        if (!(if (isFolder) file.mkdir() else file.createNewFile())) {
            if (Places.exists(file)) throw FileProblem(R.string.files_error_taken)
            throw IOException("Impossible de créer $file")
        }
        return file
    }

    fun rename(file: File, name: String): File {
        if (name == file.name) return file
        if (!Places.isValid(name)) throw FileProblem(R.string.files_error_name)
        val target = File(file.parentFile, name)
        // Le stockage du téléphone confond majuscules et minuscules : changer seulement la casse est permis.
        val taken = Places.stat(target)
        if (taken != null && taken.st_ino != Os.lstat(file.path).st_ino) throw FileProblem(R.string.files_error_taken)
        keepOutsideNames(file)
        Os.rename(file.path, target.path)
        return target
    }

    /** Remplace le contenu de [file] d'un seul coup : une coupure laisse l'ancien ou le nouveau, jamais un mélange. */
    fun write(file: File, bytes: ByteArray) = replace(file, places.data(file)) { target -> bytes.inputStream().use { pour(it, target) } }

    /** Remplace [file] par ce que [fill] écrit, avec les droits de [model]. */
    private fun replace(file: File, model: File, fill: (File) -> Unit) = staged(file.parentFile!!) { temp ->
        val target = File(temp, "nouveau")
        fill(target)
        Places.stat(model)?.let { stat -> runCatching { Os.chmod(target.path, stat.st_mode and 0x1FF) } }
        Os.rename(target.path, file.path)
    }

    /** Range dans [folder] ce qui vient d'ailleurs, sous un nom sûr. */
    fun save(input: InputStream, folder: File, name: String): File = staged(folder) { temp ->
        val copy = File(temp, "copie")
        pour(input, copy)
        settle(copy, folder, Places.safe(name))
    }

    // Archives

    /** Compresse [sources] dans [folder]. */
    fun zip(sources: List<File>, folder: File, name: String): File {
        expect(sources, null)
        return staged(folder) { temp ->
            folder.mkdirs()
            val archive = File(temp, "archive")
            ZipOutputStream(archive.outputStream().buffered(1 shl 16)).use { zip ->
                val used = mutableSetOf<String>()
                for (source in sources) {
                    // Une recherche peut donner deux éléments du même nom.
                    val top = Places.unique(source.name, Places.isFolder(source)) { it in used }.also { used += it }
                    visit(source) { file, stat ->
                        val path = if (file == source) top else "$top/${file.relativeTo(source).path}"
                        val data = places.data(file)
                        when {
                            file.name.startsWith(".l2s.") -> {}
                            S_ISDIR(stat.st_mode) -> {
                                if (!file.canRead()) throw IOException("Dossier illisible : $file")
                                zip.putNextEntry(ZipEntry("$path/").apply { time = Places.date(stat) })
                                zip.closeEntry()
                            }
                            S_ISREG(stat.st_mode) || data != file -> {
                                zip.putNextEntry(ZipEntry(path).apply { time = data.lastModified() })
                                FileInputStream(data).use { input -> drain(input) { zip.write(buffer, 0, it) } }
                                zip.closeEntry()
                            }
                            S_ISLNK(stat.st_mode) -> skipped++
                        }
                        advance(ENTRY)
                        true
                    }
                }
            }
            settle(archive, folder, name)
        }
    }

    /** Extrait [archive] dans un nouveau dossier de [folder], qui porte son nom. */
    fun extract(archive: File, folder: File): File = staged(linux.projects) { temp ->
        val target = File(temp, "contenu").apply { mkdir() }
        // Une petite archive peut en cacher une immense.
        val space = temp.usableSpace - MARGIN
        if (space < places.data(archive).length()) throw FileProblem(R.string.files_error_space)
        limit = minOf(space, (1L shl 30) + 100 * places.data(archive).length())
        if (archive.name.endsWith(".zip", ignoreCase = true)) unzip(places.data(archive), target) else untar(archive, target)
        limit = Long.MAX_VALUE
        if (!sameDisk(target, folder)) expect(listOf(target), folder)
        place(target, folder, archive.name.replace(FileKind.ARCHIVES, "").ifEmpty { archive.name }, move = true)
    }

    private fun unzip(archive: File, target: File) = try {
        // Les .zip de Windows ne disent pas toujours l'encodage de leurs noms.
        val file = try { ZipFile(archive) } catch (e: Exception) {
            if (!Charset.isSupported("IBM850")) throw e
            ZipFile(archive, Charset.forName("IBM850"))
        }
        file.use { zip ->
            if (zip.size() > MAX_ENTRIES) throw FileProblem(R.string.files_error_big)
            total = zip.entries().asSequence().sumOf { it.size.coerceAtLeast(0) }
            // Java écrit un lien comme un petit fichier ordinaire : il ne peut donc mener nulle part.
            for (entry in zip.entries()) {
                val path = entry.name.replace('\\', '/')
                val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
                if (parts.any { it == ".." || '\u0000' in it }) throw FileProblem(R.string.files_error_archive)
                if (parts.isEmpty() || parts.any { it.startsWith(".l2s.") }) continue
                val file = File(target, parts.joinToString("/"))
                if (path.endsWith("/")) { file.mkdirs(); continue }
                val parent = file.parentFile!!.apply { mkdirs() }
                val copy = File(parent, Places.unique(file.name, folder = false) { Places.exists(File(parent, it)) })
                zip.getInputStream(entry).use { pour(it, copy) }
                if (entry.time > 0) copy.setLastModified(entry.time)
            }
        }
    } catch (e: Exception) {
        if (e !is ZipException && e !is EOFException && e !is IllegalArgumentException) throw e
        linux.log("Archive $archive : $e")
        throw FileProblem(R.string.files_error_archive)
    }

    /** GNU tar refuse lui-même les « .. », retire les « / » du début et n'écrit pas à travers un lien. */
    private fun untar(archive: File, target: File) {
        val tar = linux.start("tar", "--force-local", "--no-same-owner", "--exclude=.l2s.*", "-xf", linux.path(archive), "-C", linux.path(target))
        val free = target.usableSpace
        try {
            while (!tar.waitFor(200, TimeUnit.MILLISECONDS)) {
                if (stopped) throw FileStopped()
                if (free - target.usableSpace > limit) throw FileProblem(R.string.files_error_big)
            }
        } finally {
            // PRoot ignore destroy() : seul SIGKILL l'arrête, et tar avec lui.
            if (tar.isAlive) Regex("pid=(\\d+)").find(tar.toString())?.let { android.os.Process.killProcess(it.groupValues[1].toInt()) }
            tar.waitFor()
        }
        if (tar.exitValue() != 0) throw FileProblem(R.string.files_error_archive)
        val base = target.canonicalFile
        visit(target) { file, stat ->
            val fine = S_ISDIR(stat.st_mode) || S_ISREG(stat.st_mode) || S_ISLNK(stat.st_mode) && file.canonicalFile.startsWith(base)
            if (!fine) { file.delete(); skipped++ }
            fine
        }
    }

    // Briques

    /** Parcourt [top] et tout son contenu sans suivre les liens ; [each] rend faux pour ne pas entrer dans un dossier. */
    fun visit(top: File, each: (File, StructStat) -> Boolean) {
        val left = ArrayDeque(listOf(top))
        while (left.isNotEmpty()) {
            if (stopped) throw FileStopped()
            val file = left.removeLast()
            val stat = Places.stat(file) ?: continue        // disparu entre-temps
            if (each(file, stat) && S_ISDIR(stat.st_mode)) file.list()?.forEach { left += File(file, it) }
        }
    }

    /** Ajoute [sources] à ce qu'il reste à faire et vérifie qu'il y a la place dans [folder]. */
    private fun expect(sources: List<File>, folder: File?) {
        if (sources.isEmpty()) return
        sources.forEach { source -> visit(source) { _, stat -> total += stat.st_size + ENTRY; true } }
        if (folder != null && total - done + MARGIN > folder.usableSpace) throw FileProblem(R.string.files_error_space)
    }

    private fun pour(input: InputStream, target: File) = FileOutputStream(target).use { output ->
        drain(input) { output.write(buffer, 0, it) }
        output.fd.sync()        // l'original peut être effacé juste après
    }

    private fun drain(input: InputStream, write: (Int) -> Unit) {
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            write(n)
            advance(n.toLong())
        }
    }

    private fun advance(bytes: Long) {
        if (stopped) throw FileStopped()
        done += bytes
        if (done > limit) throw FileProblem(R.string.files_error_big)
        val now = SystemClock.uptimeMillis()
        if (now - lastCheck < 100) return
        lastCheck = now
        if (room.usableSpace < MARGIN) throw FileProblem(R.string.files_error_space)
        if (total > 0) onProgress((done.toFloat() / total).coerceAtMost(1f))
    }

    private fun sameDisk(a: File, b: File) = Os.lstat(a.path).st_dev == Os.lstat(b.path).st_dev

    /** Donne à [file] sa place définitive dans [folder], sur le même disque. Le verrou évite que deux travaux prennent le même nom. */
    private fun settle(file: File, folder: File, name: String): File = synchronized(FileWork) {
        val target = File(folder, Places.unique(name, Places.isFolder(file)) { Places.exists(File(folder, it)) })
        Os.rename(file.path, target.path)
        target
    }

    /**
     * Donne à [job] un dossier vide et caché, sur le même disque que [folder] pour que le résultat y soit renommé d'un coup.
     * Il est effacé à la fin, et au lancement suivant si KornLinux a été coupé.
     */
    private fun <T> staged(folder: File, job: (File) -> T): T {
        val inLinux = File(linux.root, "root/.cache/kornlinux")
        val onPhone = File(linux.shared, ".en-cours")
        synchronized(FileWork) {
            if (!cleaned) listOf(inLinux, onPhone).forEach { old -> runCatching { wipe(old) }.onFailure { linux.log("Ménage : $it") } }
            cleaned = true
        }
        val temp = File(if (folder.startsWith(linux.shared)) onPhone else inLinux, UUID.randomUUID().toString())
        if (!temp.mkdirs()) throw IOException("Impossible de créer $temp")
        room = temp.parentFile!!
        try { return job(temp) } finally { runCatching { wipe(temp) }.onFailure { linux.log("Ménage : $it") } }
    }

    companion object {
        /** Place toujours laissée libre : un téléphone plein ne marche plus. */
        private const val MARGIN = 100L shl 20
        /** Ce que compte un élément en plus de son contenu, pour que mille petits fichiers fassent avancer la barre. */
        private const val ENTRY = 4096L
        private const val MAX_ENTRIES = 200_000
        private var cleaned = false

        /** Grande pile : les dossiers peuvent être très imbriqués. */
        val threads: Executor = Executors.newCachedThreadPool { Thread(null, it, "fichiers", 8L shl 20) }
    }
}
