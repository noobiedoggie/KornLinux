package org.kornlinux

import android.app.AlertDialog
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

/** Échanges de fichiers avec les applis d'Android. */
object Sharing {
    /** Fichiers reçus par le bouton Partager d'Android : demande dans quel projet les ranger. */
    fun receive(shell: Shell, intent: Intent) {
        // Ce que contient la demande vient d'une autre appli : illisible, elle est traitée comme vide.
        val addresses = runCatching { addresses(intent) }.getOrDefault(emptyList())
        val files = addresses.filter(::isOutside)
        val text = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }
        if (files.size < addresses.size || files.isEmpty() && text == null) return shell.notice(shell.activity.getString(R.string.files_error_receive))
        val subject = runCatching { intent.getStringExtra(Intent.EXTRA_SUBJECT) }.getOrNull()?.takeIf { it.isNotBlank() }
        choose(shell) { folder ->
            if (files.isNotEmpty()) save(shell, folder, files, null)
            else save(shell, folder, files, "${subject ?: shell.activity.getString(R.string.files_shared_text)}.txt" to text!!)
        }
    }

    @Suppress("DEPRECATION")
    private fun addresses(intent: Intent): List<Uri> =
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty().filterNotNull()
        else listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))

    /**
     * KornLinux lit [address] avec ses propres droits : une appli ne doit pas pouvoir lui faire ranger, dans un dossier
     * partagé, un fichier privé de KornLinux ou la connexion à Claude.
     */
    private fun isOutside(address: Uri): Boolean = when (address.scheme) {
        // « 0@ », devant l'autorité, désigne un utilisateur d'Android.
        ContentResolver.SCHEME_CONTENT -> address.authority?.substringAfterLast('@')?.startsWith("org.kornlinux", ignoreCase = true) == false
        ContentResolver.SCHEME_FILE -> address.path?.let { path ->
            @Suppress("DEPRECATION") val storage = Environment.getExternalStorageDirectory()
            runCatching { File(path).canonicalFile.startsWith(storage.canonicalFile) }.getOrDefault(false)
        } == true
        else -> false
    }

    /** Demande où ranger : un projet, un nouveau projet ou Téléchargements. */
    private fun choose(shell: Shell, then: (File) -> Unit) {
        val activity = shell.activity
        FileWork.threads.execute {
            val projects = shell.linux.projects.listFiles().orEmpty()
                .filter { !it.name.startsWith(".") && Places.isFolder(it) }.sortedByDescending { it.lastModified() }
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                // Les deux choix fixes d'abord : une longue liste de projets les cacherait.
                val labels = listOf(activity.getString(R.string.files_new_project), activity.getString(R.string.files_downloads)) + projects.map { it.name }
                AlertDialog.Builder(activity).setTitle(R.string.files_put_in).setNegativeButton(R.string.cancel, null)
                    .setItems(labels.toTypedArray()) { _, choice ->
                        when (choice) {
                            0 -> askProject(shell, then)
                            1 -> then(shell.linux.downloads)
                            else -> then(projects[choice - 2])
                        }
                    }.create().present()
            }
        }
    }

    private fun askProject(shell: Shell, then: (File) -> Unit) {
        val activity = shell.activity
        val title = activity.getString(R.string.files_new_project)
        activity.ask(title, title, activity.getString(R.string.files_create)) { name ->
            FileWork.threads.execute {
                val result = runCatching { FileWork(shell.linux).create(shell.linux.projects, name, isFolder = true) }
                activity.runOnUiThread {
                    if (activity.isDestroyed) return@runOnUiThread
                    result.onSuccess(then).onFailure { error ->
                        shell.linux.log("Nouveau projet : $error")
                        val reason = if (error is FileProblem) error.text else R.string.files_error
                        shell.notice(activity.getString(reason), activity.getString(R.string.retry)) { askProject(shell, then) }
                    }
                }
            }
        }
    }

    /** Copie [addresses], ou [note] (nom et texte), dans [folder]. */
    private fun save(shell: Shell, folder: File, addresses: List<Uri>, note: Pair<String, String>?) {
        val activity = shell.activity
        shell.notice(activity.getString(R.string.files_receiving))
        FileWork.threads.execute {
            val work = FileWork(shell.linux)
            val saved = mutableListOf<File>()
            val error = runCatching {
                note?.let { (name, text) -> saved += work.save(text.byteInputStream(), folder, name) }
                for (address in addresses) {
                    val input = activity.contentResolver.openInputStream(address) ?: throw IOException("Rien à lire : $address")
                    saved += input.use { work.save(it, folder, name(activity.contentResolver, address)) }
                }
            }.exceptionOrNull()
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                if (error != null) {
                    shell.linux.log("Partage reçu : ${error.stackTraceToString()}")
                    val reason = if (error is FileProblem) error.text else R.string.files_error_receive
                    // Ce qui est déjà rangé ne l'est pas une seconde fois.
                    return@runOnUiThread shell.notice(activity.getString(reason), activity.getString(R.string.retry)) {
                        save(shell, folder, addresses.drop(saved.size), note)
                    }
                }
                val place = if (folder == shell.linux.downloads) activity.getString(R.string.files_downloads) else folder.name
                val text = saved.singleOrNull()?.let { activity.getString(R.string.files_received_one, it.name, place) }
                    ?: activity.resources.getQuantityString(R.plurals.files_received, saved.size, saved.size, place)
                shell.notice(text, activity.getString(R.string.files_open)) { shell.open(Apps.FILES, shell.linux.path(saved.last())) }
            }
        }
    }

    /** Le nom donné par l'autre appli ; [FileWork.save] le rend sûr. */
    private fun name(resolver: ContentResolver, address: Uri): String {
        val given = if (address.scheme != ContentResolver.SCHEME_CONTENT) null else runCatching {
            resolver.query(address, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        return given ?: address.lastPathSegment.orEmpty()
    }
}
