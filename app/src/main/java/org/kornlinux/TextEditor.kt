package org.kornlinux

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipboardManager
import android.graphics.Rect
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.TextWatcher
import android.view.ActionMode
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams as LineParams
import android.widget.LinearLayout.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
import android.widget.ScrollView
import java.io.File
import java.nio.charset.Charset
import kotlin.concurrent.thread

/** Un texte lu sur le disque, avec ce qu'il faut pour le réécrire à l'identique : encodage, marque de début et fins de ligne. */
class TextFile private constructor(val file: File, val text: String, private val charset: Charset, private val bom: Boolean, private val crlf: Boolean, private val state: String) {
    /** Un autre programme, Claude par exemple, a modifié ou supprimé le fichier. Bloquant. */
    fun changed(linux: Linux) = state(Places(linux).data(file)) != state

    /** Écrit [text] à la place de l'ancien contenu et rend le nouveau. Bloquant. */
    fun save(linux: Linux, text: String): TextFile {
        val whole = (if (bom) "\uFEFF" else "") + if (crlf) text.replace("\n", "\r\n") else text
        // Un emoji ajouté dans un vieux fichier : l'UTF-8 seul peut le garder.
        val encoding = if (charset.newEncoder().canEncode(whole)) charset else Charsets.UTF_8
        FileWork(linux).write(file, whole.toByteArray(encoding))
        return TextFile(file, text, encoding, bom, crlf, state(file))
    }

    companion object {
        // shortcut: 300 Ko, au-delà le champ de texte d'Android devient lent ; un affichage par morceaux lèverait la limite.
        private const val MAX = 300_000L

        /** Le texte de [file], ou nul s'il est trop grand ou n'est pas du texte. Bloquant. */
        fun read(linux: Linux, file: File): TextFile? {
            val data = Places(linux).data(file)
            if (data.length() > MAX) return null
            val state = state(data)
            val bytes = data.readBytes()
            val wide = when {
                bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> Charsets.UTF_16LE
                bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> Charsets.UTF_16BE
                else -> null
            }
            if (wide == null && 0 in bytes) return null
            // Le premier encodage qui redonne exactement les mêmes octets : enregistrer ne changera rien d'autre que le texte.
            val charset = listOfNotNull(wide, Charsets.UTF_8, Charset.forName("windows-1252"), Charsets.ISO_8859_1)
                .firstOrNull { String(bytes, it).toByteArray(it).contentEquals(bytes) } ?: return null
            val whole = String(bytes, charset)
            val text = whole.removePrefix("\uFEFF")
            // Un mélange de fins de ligne est laissé tel quel.
            val crlf = "\r\n" in text && !Regex("(?<!\r)\n").containsMatchIn(text)
            return TextFile(file, if (crlf) text.replace("\r\n", "\n") else text, charset, whole.length != text.length, crlf, state)
        }

        private fun state(file: File) = Places.stat(file)?.let { "${it.st_ino} ${it.st_size} ${it.st_mtim.tv_sec} ${it.st_mtim.tv_nsec}" }.orEmpty()
    }
}

/** Petit éditeur de texte et de code. Deux doigts sélectionnent, l'appui de 3 s ouvre Copier et Coller. */
@SuppressLint("ViewConstructor")
class TextEditor(private val shell: Shell, private var source: TextFile, private val close: () -> Unit) :
    GestureLayer(shell.activity, LinearLayout(shell.activity)) {
    private val linux = shell.linux
    private val field = EditText(context)
    private val save = context.button(context.getString(R.string.files_save)) { save() }
    private var modified = false
    private var saving = false
    private var loading = false
    private var start = -1

    init {
        val zoom = shell.options.zoom
        field.apply {
            background = null
            gravity = Gravity.TOP
            setPadding(dp(8), dp(24), dp(16), dp(40))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            typeface = resources.getFont(R.font.jetbrains_mono)
            textSize = 13 * zoom
            setTextColor(Ui.WHITE)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(text: Editable) { if (!loading && !modified) { modified = true; refresh() } }
            })
        }
        load(source)
        field.isLongClickable = false       // après tout le reste : les réglages du champ le remettent
        val side = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(24), dp(12), dp(8))
            addView(context.label(source.file.name, 15 * zoom).apply { maxLines = 2; setPadding(dp(8), 0, dp(8), dp(12)) })
            addView(save, LineParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
            addView(context.button(context.getString(R.string.files_close)) { close() }, LineParams(MATCH_PARENT, WRAP_CONTENT))
        }
        (content as LinearLayout).apply {
            addView(ScrollView(context).apply { addView(side) }, LineParams(dp(180 * zoom), MATCH_PARENT))
            addView(ScrollView(context).apply { isFillViewport = true; addView(field) }, LineParams(0, MATCH_PARENT, 1f))
        }
        refresh()
    }

    /** Le clavier s'ouvre : garde visible la ligne où l'on écrit. */
    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        super.onSizeChanged(w, h, oldW, oldH)
        if (field.isFocused) post { field.bringPointIntoView(field.selectionEnd) }
    }

    private fun load(text: TextFile) {
        source = text
        loading = true
        field.setText(text.text)
        loading = false
    }

    private fun refresh() {
        save.isEnabled = modified && !saving
        save.setTextColor(if (save.isEnabled) Ui.WHITE else Ui.GREY)
    }

    /** L'écran revient : montre ce qu'un autre programme a écrit, sauf si l'utilisateur a commencé à modifier. */
    fun update() {
        if (modified || saving) return
        val shown = source
        thread {
            val fresh = runCatching { if (shown.changed(linux)) TextFile.read(linux, shown.file) else null }.getOrNull() ?: return@thread
            post {
                if (modified || saving || source !== shown) return@post
                val cursor = field.selectionStart
                load(fresh)
                field.setSelection(cursor.coerceIn(0, field.length()))
            }
        }
    }

    private fun save(force: Boolean = false, then: () -> Unit = {}) {
        if (saving) return
        val text = field.text.toString()
        val old = source
        saving = true
        modified = false        // redevient vrai si l'utilisateur écrit pendant l'enregistrement
        refresh()
        thread {
            val result = runCatching { if (!force && old.changed(linux)) null else old.save(linux, text) }
            post {
                saving = false
                val saved = result.getOrNull()
                if (saved != null) source = saved else modified = true
                refresh()
                result.exceptionOrNull()?.let { error ->
                    linux.log("Enregistrer ${old.file} : ${error.stackTraceToString()}")
                    val reason = if (error is FileProblem) error.text else R.string.files_error_save
                    return@post shell.notice(context.getString(reason), context.getString(R.string.retry)) { save(force, then) }
                }
                if (saved != null) then()
                else shell.activity.confirm(context.getString(R.string.files_ask_replace), context.getString(R.string.files_replace)) { save(true, then) }
            }
        }
    }

    /** Appelle [then] quand rien ne serait perdu en fermant. */
    fun leave(then: () -> Unit) {
        if (saving) return
        if (!modified) return then()
        AlertDialog.Builder(context).setMessage(R.string.files_ask_save)
            .setPositiveButton(R.string.files_save) { _, _ -> save(then = then) }
            .setNegativeButton(R.string.files_do_not_save) { _, _ -> then() }
            .setNeutralButton(R.string.cancel, null).create().present()
    }

    /** L'appli se ferme sans qu'on puisse demander : le texte non enregistré est rangé à côté du fichier. */
    fun rescue() {
        if (!modified) return
        val bytes = field.text.toString().toByteArray()
        val file = source.file
        val ending = Places.ending(file.name)
        val name = context.getString(R.string.files_unsaved_name, file.name.removeSuffix(ending)) + ending
        thread { runCatching { FileWork(linux).save(bytes.inputStream(), file.parentFile!!, name) }.onFailure { linux.log("Texte non enregistré : $it") } }
    }

    // Gestes

    /** Pas de bulle « Copier » d'Android : le menu de KornLinux la remplace. */
    override fun startActionModeForChild(view: View, callback: ActionMode.Callback, type: Int): ActionMode? = null

    override fun onRightClick(x: Float, y: Float) = openMenu(x, y)

    override fun onGrab(event: MotionEvent): Boolean {
        start = offset(event) ?: return false
        field.requestFocus()
        return true
    }

    override fun onDrag(event: MotionEvent) {
        val end = offset(event) ?: return
        Selection.setSelection(field.text, minOf(start, end), maxOf(start, end))
    }

    override fun onDrop(event: MotionEvent, cancelled: Boolean) { if (!cancelled) openMenu(event.x, event.y) }

    /** Position dans le texte sous le premier doigt, ou nul à gauche du texte. */
    private fun offset(event: MotionEvent): Int? {
        val corner = Rect().also { offsetDescendantRectToMyCoords(field, it) }
        return if (event.x < corner.left) null else field.getOffsetForPosition(event.x - corner.left, event.y - corner.top)
    }

    private fun openMenu(x: Float, y: Float) = popup(x, y, null, buildList {
        fun add(label: Int, action: Int) = add(Item(context.getString(label)) { field.onTextContextMenuItem(action) })
        if (field.hasSelection()) {
            add(R.string.copy, android.R.id.copy)
            add(R.string.files_cut, android.R.id.cut)
        }
        if (context.getSystemService(ClipboardManager::class.java).hasPrimaryClip()) add(R.string.paste, android.R.id.pasteAsPlainText)
        add(R.string.files_select_all, android.R.id.selectAll)
    })
}
