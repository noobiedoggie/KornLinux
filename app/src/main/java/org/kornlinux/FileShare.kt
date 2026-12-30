package org.kornlinux

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Prête un fichier, en lecture seule, à une appli d'Android que l'utilisateur a choisie : content://org.kornlinux.files/<chemin Linux>.
 * Android ne laisse passer que les adresses données avec FLAG_GRANT_READ_URI_PERMISSION, et seuls les fichiers visibles
 * dans l'appli Fichiers sont servis : la connexion à Claude est enregistrée ailleurs dans Ubuntu.
 */
class FileShare : ContentProvider() {
    private val linux by lazy { Linux(context!!.applicationContext) }
    private val places by lazy { Places(linux) }

    override fun onCreate() = true

    /** Appelable sans permission : ne regarde que le nom. */
    override fun getType(uri: Uri) = FileKind.mime(uri.lastPathSegment.orEmpty()) ?: "application/octet-stream"

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor {
        val file = find(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            addRow(columns.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> file.name
                    OpenableColumns.SIZE -> places.data(file).length()
                    else -> null
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Lecture seule")
        return ParcelFileDescriptor.open(places.data(find(uri)), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun find(uri: Uri): File = uri.path?.let { places.real(linux.file(it), places.all + places.outbox) }
        ?.takeIf { places.data(it).isFile } ?: throw FileNotFoundException("Fichier inaccessible")

    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = throw UnsupportedOperationException()

    companion object {
        private fun address(linux: Linux, file: File): Uri =
            Uri.Builder().scheme("content").authority("org.kornlinux.files").path(linux.path(file)).build()

        /** Ouvre [file] dans une appli d'Android. */
        fun view(shell: Shell, file: File) {
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(address(shell.linux, file), FileKind.mime(file.name) ?: "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try { shell.activity.startActivity(intent) } catch (_: ActivityNotFoundException) {
                shell.notice(shell.activity.getString(R.string.files_no_app), shell.activity.getString(R.string.files_share)) { share(shell, listOf(file)) }
            }
        }

        /** Bouton Partager d'Android, pour des fichiers seulement. */
        fun share(shell: Shell, files: List<File>) {
            if (files.isEmpty()) return
            val addresses = files.map { address(shell.linux, it) }
            val type = files.map { FileKind.mime(it.name) ?: "application/octet-stream" }.distinct().singleOrNull() ?: "*/*"
            val intent = Intent(if (files.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).setType(type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (files.size == 1) intent.putExtra(Intent.EXTRA_STREAM, addresses[0])
            else intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(addresses))
            // L'autorisation de lire ne suit que ce qui est dans ClipData.
            intent.clipData = ClipData(null, arrayOf(type), ClipData.Item(addresses[0])).apply { addresses.drop(1).forEach { addItem(ClipData.Item(it)) } }
            shell.activity.startActivity(Intent.createChooser(intent, null)
                .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(shell.activity, MainActivity::class.java))))
        }
    }
}
