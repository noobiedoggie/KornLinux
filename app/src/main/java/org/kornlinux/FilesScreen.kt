package org.kornlinux

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.icu.text.Collator
import android.icu.text.RuleBasedCollator
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.FileObserver
import android.provider.Settings
import android.system.ErrnoException
import android.system.OsConstants
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.LruCache
import android.util.Size
import android.view.ActionMode
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams as LineParams
import android.widget.LinearLayout.LayoutParams.MATCH_PARENT
import android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
import android.widget.ProgressBar
import android.widget.ScrollView
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** L'appli Fichiers : les quatre emplacements à gauche, le dossier ouvert à droite. */
@SuppressLint("ViewConstructor")
class FilesScreen(shell: Shell, app: App, argument: String?) : Screen(shell, app) {
    /** [target] : ce que [file] désigne vraiment, un raccourci pouvant mener hors des emplacements visibles (nul). */
    private class Entry(val file: File, val target: File?, val name: String, val folder: Boolean, val size: Long, val date: Long, val detail: String) {
        val kind = if (folder) FileKind.FOLDER else FileKind.of(name)
    }

    private class Listing(val entries: List<Entry>, val page: File?)

    private val linux = shell.linux
    private val places = Places(linux)
    private val zoom = shell.options.zoom
    private val names = mapOf(
        linux.projects to R.string.files_projects, linux.downloads to R.string.files_downloads,
        linux.shared to R.string.files_phone, places.trash to R.string.files_trash,
    )

    // Ce qui est affiché
    private var folder = linux.projects
    private var entries = emptyList<Entry>()
    /** Page à lancer si le dossier est un projet web. */
    private var page: File? = null
    private var spot: File? = null
    private var choosing = false
    private val chosen = mutableSetOf<File>()
    /** Texte cherché, nul hors de la recherche. */
    private var query: String? = null
    private var searching: FileWork? = null
    private var loads = 0
    private var closed = false
    private var editor: TextEditor? = null
    private var observer: FileObserver? = null
    @Volatile private var reloading = false
    /** Travaux en cours et leur nom. */
    private val works = linkedMapOf<FileWork, Int>()

    private val thumbs = object : LruCache<String, Bitmap>(8 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val painters = Executors.newFixedThreadPool(2)

    // Vues
    private val rows = listOf(R.drawable.ic_files_projects, R.drawable.ic_files_downloads, R.drawable.ic_files_phone, R.drawable.ic_files_trash)
        .zip(places.all) { icon, place -> placeRow(icon, place) }
    private val statusLabel = context.label("", 13 * zoom)
    private val statusBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        progressTintList = ColorStateList.valueOf(Ui.WHITE)
        indeterminateTintList = ColorStateList.valueOf(Ui.WHITE)
    }
    private val status = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
            addView(statusLabel)
            addView(statusBar, LineParams(MATCH_PARENT, dp(10)))
        }, LineParams(0, WRAP_CONTENT, 1f))
        addView(iconButton(R.drawable.ic_files_close, R.string.files_cancel_work) { works.keys.firstOrNull()?.stop() })
    }
    private val showStatus = Runnable {
        works.values.firstOrNull()?.let { statusLabel.text = context.getString(it) }
        status.visibility = if (works.isEmpty()) GONE else VISIBLE
    }
    private val side = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(4), dp(24), dp(4), dp(24))
        addView(ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; rows.forEach { addView(it) } })
        }, LineParams(MATCH_PARENT, 0, 1f))
        addView(status)
    }
    private val trail = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val trailScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(trail)
        // Un long chemin montre sa fin : le dossier ouvert.
        trail.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> scrollTo(view.width, 0) }
    }
    private val field = EditText(context).apply {
        background = surface()
        setPadding(dp(16), 0, dp(16), 0)
        hint = context.getString(R.string.files_search)
        setHintTextColor(Ui.GREY)
        setTextColor(Ui.WHITE)
        textSize = 15 * zoom
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_SEARCH
        isLongClickable = false
        // La touche Entrée range le clavier pour laisser la place aux résultats.
        setOnEditorActionListener { view, _, _ -> view.windowInsetsController?.hide(WindowInsets.Type.ime()); true }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(text: Editable) { removeCallbacks(search); if (query != null) postDelayed(search, 250) }
        })
    }
    private val search: Runnable = Runnable { find(field.text.toString()) }
    private val actions = LinearLayout(context)
    private val toggle = iconButton(R.drawable.ic_files_search, R.string.files_search) {
        if (choosing) stopChoosing() else if (query != null) go(folder) else startSearch()
    }
    private val cells = Cells()
    private val grid = GridView(context).apply {
        numColumns = GridView.AUTO_FIT
        columnWidth = dp(210 * zoom)
        stretchMode = GridView.STRETCH_COLUMN_WIDTH
        clipToPadding = false
        setPadding(0, 0, 0, dp(40))
        adapter = cells
        setOnItemClickListener { _, _, position, _ -> entries.getOrNull(position)?.let { if (choosing) choose(it) else open(it) } }
    }
    private val message = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; visibility = GONE }
    private val layer = Layer(LinearLayout(context).apply {
        addView(side, LineParams(dp(180 * zoom), MATCH_PARENT))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // Rien contre le bord haut : un glissement y montre les barres d'Android.
            setPadding(dp(8), dp(20), dp(4), 0)
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(trailScroll, LineParams(0, dp(48), 1f))
                addView(field, LineParams(0, dp(48), 1f))
                addView(actions)
                addView(toggle)
            })
            addView(FrameLayout(context).apply { addView(grid); addView(message) }, LineParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })
        }, LineParams(0, MATCH_PARENT, 1f))
    })

    init {
        addView(layer)
        if (argument == null) go(folder) else onArgument(argument)
    }

    // Vie de l'écran

    override fun onShow() {
        watch()
        load()
        editor?.update()
    }

    override fun onHide() { observer?.stopWatching() }

    override fun onClose() {
        closed = true
        observer?.stopWatching()
        searching?.stop()
        if (works.isNotEmpty()) {
            // Les copies à moitié faites sont effacées, les originaux gardés.
            works.keys.forEach { it.stop() }
            shell.notice(context.getString(R.string.files_stopped))
        }
        painters.shutdownNow()
        editor?.rescue()
    }

    override fun onArgument(argument: String) = leaveEditor {
        background({ places.real(linux.file(argument))?.let { it to Places.isFolder(it) } }) { found ->
            when {
                found == null -> {
                    shell.notice(context.getString(R.string.files_not_yours))
                    if (loads == 0) go(folder)
                }
                found.second || found.first in places.all -> go(found.first)
                else -> go(found.first.parentFile!!, found.first)
            }
        }
    }

    override fun onBack() {
        when {
            editor != null -> leaveEditor {}
            choosing -> stopChoosing()
            query != null -> go(folder)
            folder !in places.all -> go(folder.parentFile!!, folder)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        super.onSizeChanged(w, h, oldW, oldH)
        // À côté d'une autre appli, la place manque : les emplacements ne gardent que leur icône.
        if (w != oldW) post {
            val narrow = w < dp(600)
            side.layoutParams = side.layoutParams.apply { width = if (narrow) dp(64) else dp(180 * zoom) }
            (rows.map { it.getChildAt(1) } + status.getChildAt(0)).forEach { it.visibility = if (narrow) GONE else VISIBLE }
        }
    }

    // Dossier affiché

    /** Affiche [to] ; [spot] est l'élément à mettre en évidence. */
    private fun go(to: File, spot: File? = null) {
        removeCallbacks(search)
        searching?.stop()
        if (query != null || to != folder) show(emptyList(), null)
        query = null
        hideKeyboard()
        choosing = false
        chosen.clear()
        folder = to
        this.spot = spot
        header()
        watch()
        load()
    }

    private fun load() {
        if (query != null || closed) return
        if (folder.startsWith(linux.shared) && !phoneAllowed()) {
            loads++
            show(emptyList(), R.string.files_phone_locked, R.string.files_allow) { allowPhone() }
            return
        }
        val asked = folder
        val turn = ++loads
        background({ read(asked) }) { found ->
            if (turn != loads || query != null) return@background
            // Dossier supprimé pendant qu'on le regardait.
            if (found == null) return@background go(asked.parentFile!!)
            page = found.page
            show(found.entries, if (asked == places.trash) R.string.files_empty_trash else R.string.files_empty)
            header()
            val index = entries.indexOfFirst { it.file == spot }
            if (index >= 0) {
                if (index !in grid.firstVisiblePosition..grid.lastVisiblePosition) grid.setSelection(index)
                postDelayed({ spot = null; cells.notifyDataSetChanged() }, 1500)
            }
        }
    }

    /** Le contenu de [from], ou nul s'il n'existe plus. */
    private fun read(from: File): Listing? {
        // Remplacé par un lien vers ailleurs pendant qu'on le regardait.
        if (places.real(from) != from) return if (from in places.all) Listing(emptyList(), null) else null
        val found = from.list().orEmpty().filter { !it.startsWith(".") }.mapNotNull { entry(File(from, it), null) }
        if (found.isEmpty() && from !in places.all && !from.isDirectory) return null
        if (from == places.trash) return Listing(found.sortedByDescending { it.date }, null)
        // « page 2 » avant « page 10 », et « é » à côté de « e ».
        val order = (Collator.getInstance(Locale.FRENCH) as RuleBasedCollator).apply { numericCollation = true }
        val pages = found.filter { it.kind == FileKind.PAGE }
        val page = if (from in places.all) null else pages.find { it.name == "index.html" } ?: pages.singleOrNull()
        return Listing(found.sortedWith(compareBy<Entry> { !it.folder }.thenBy(order) { it.name }), page?.target)
    }

    /** Lit un élément ; [detail] remplace sa taille et sa date. Nul s'il vient de disparaître. */
    private fun entry(file: File, detail: String?): Entry? {
        val own = Places.stat(file) ?: return null
        val real = if (OsConstants.S_ISLNK(own.st_mode)) places.real(file) else file
        val stat = if (real == null) null else if (real === file) own else Places.stat(places.data(real))
        val trashed = if (file.parentFile == places.trash) places.trashed(file) else null
        val folder = stat != null && OsConstants.S_ISDIR(stat.st_mode)
        val date = trashed?.date ?: Places.date(stat ?: own)
        val day = DateUtils.formatDateTime(context, date, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
        val size = stat?.st_size ?: 0
        return Entry(
            file, real.takeIf { stat != null }, trashed?.origin?.name ?: file.name, folder, size, date,
            detail ?: if (trashed != null) context.getString(R.string.files_deleted_on, day)
            else if (folder) day else "${Formatter.formatShortFileSize(context, size)} · $day",
        )
    }

    /** Remplace le contenu affiché ; [text] et son bouton ne sont montrés que s'il est vide. */
    private fun show(list: List<Entry>, text: Int?, label: Int? = null, action: () -> Unit = {}) {
        entries = list
        if (list.isEmpty()) page = null
        if (choosing) {
            chosen.retainAll(list.map { it.file }.toSet())
            choosing = chosen.isNotEmpty()
            header()
        }
        cells.notifyDataSetChanged()
        message.removeAllViews()
        message.visibility = if (list.isEmpty() && text != null) VISIBLE else GONE
        if (text != null) message.addView(context.label(context.getString(text), 15 * zoom, Ui.GREY).apply { gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), dp(16)) })
        if (label != null) message.addView(context.button(context.getString(label)) { action() }, LineParams(WRAP_CONTENT, WRAP_CONTENT))
    }

    private fun watch() {
        observer?.stopWatching()
        val events = FileObserver.CREATE or FileObserver.DELETE or FileObserver.MOVED_FROM or FileObserver.MOVED_TO or
            FileObserver.CLOSE_WRITE or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
        observer = object : FileObserver(folder, events) {
            override fun onEvent(event: Int, path: String?) {
                // Une installation change un dossier des centaines de fois par seconde.
                if (reloading || path?.startsWith(".") == true) return
                reloading = true
                postDelayed({ reloading = false; load() }, 400)
            }
        }.apply { startWatching() }
    }

    /** Le haut du contenu : chemin, recherche ou sélection, et les boutons du dossier. */
    private fun header() {
        val browsing = query == null && !choosing
        field.visibility = if (query != null && !choosing) VISIBLE else GONE
        trailScroll.visibility = if (query != null && !choosing) GONE else VISIBLE
        trail.removeAllViews()
        actions.removeAllViews()
        rows.forEach { it.background = if (query == null && folder.startsWith(it.tag as File)) it.surface() else it.surface(color = Color.TRANSPARENT) }
        if (choosing) trail.addView(context.label(count(R.plurals.files_chosen, chosen.size), 16 * zoom).apply { setPadding(dp(8), 0, 0, 0) })
        if (browsing) {
            path(folder).forEachIndexed { i, part ->
                if (i > 0) trail.addView(context.label("›", 16 * zoom, Ui.GREY))
                trail.addView(context.label(name(part), 16 * zoom, if (part == folder) Ui.WHITE else Ui.GREY).apply {
                    tag = part
                    gravity = Gravity.CENTER
                    minWidth = dp(48)
                    setPadding(dp(8), 0, dp(8), 0)
                    background = surface(color = Color.TRANSPARENT)
                    setOnClickListener { go(part) }
                }, LineParams(WRAP_CONTENT, dp(48)))
            }
            page?.let { page ->
                action(R.string.files_run) { shell.open(Apps.BROWSER, linux.path(page)) }
                if (Apps.all.none { it.target == linux.path(page) }) action(R.string.files_add_home) { addHome(page) }
            }
            if (folder == places.trash && entries.isNotEmpty()) action(R.string.files_empty_action) { emptyTrash() }
        }
        toggle.setImageResource(if (browsing) R.drawable.ic_files_search else R.drawable.ic_files_close)
        toggle.contentDescription = context.getString(if (browsing) R.string.files_search else R.string.files_close)
    }

    private fun action(label: Int, action: () -> Unit) = actions.addView(
        context.button(context.getString(label)) { action() }, LineParams(WRAP_CONTENT, dp(48)).apply { marginStart = dp(8) })

    /** De l'emplacement jusqu'à [to]. */
    private fun path(to: File): List<File> {
        val place = places.of(to)
        return generateSequence(to) { it.parentFile }.takeWhile { it.startsWith(place) }.toList().asReversed()
    }

    private fun name(folder: File) = names[folder]?.let(context::getString) ?: folder.name

    // Recherche

    private fun startSearch() {
        observer?.stopWatching()
        query = ""
        show(emptyList(), null)
        header()
        field.setText("")
        field.requestFocus()
        field.windowInsetsController?.show(WindowInsets.Type.ime())
    }

    private fun hideKeyboard() {
        if (!field.hasFocus()) return
        field.windowInsetsController?.hide(WindowInsets.Type.ime())
        field.clearFocus()
    }

    private fun find(text: String) {
        searching?.stop()
        if (closed) return
        query = text
        val wanted = fold(text.trim())
        if (wanted.isEmpty()) return show(emptyList(), null)
        val phone = phoneAllowed()
        val work = FileWork(linux)
        searching = work
        thread {
            val found = ArrayList<Entry>()
            var sent = 0L
            fun send(finished: Boolean) {
                sent = System.currentTimeMillis()
                val list = found.toList()
                post { if (searching === work && query != null && !closed) show(list, if (finished) R.string.files_nothing_found else null) }
            }
            runCatching {
                for (place in places.all) if (place != linux.shared || phone) work.visit(place) { file, _ ->
                    if (file == place) return@visit true
                    if (file.name.startsWith(".")) return@visit false
                    val name = if (place == places.trash) places.trashed(file).origin?.name ?: file.name else file.name
                    if (wanted in fold(name)) entry(file, path(file.parentFile!!).joinToString(" › ", transform = ::name))?.let { found += it }
                    if (found.size >= MAX_FOUND) work.stop()
                    if (found.isNotEmpty() && System.currentTimeMillis() - sent > 200) send(false)
                    place != places.trash
                }
            }
            send(true)
        }
    }

    /** Sans accents ni majuscules. */
    private fun fold(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD).replace(ACCENTS, "").lowercase()

    // Ouvrir

    private fun open(entry: Entry) {
        val target = entry.target
        when {
            entry.file.parentFile == places.trash ->
                shell.notice(context.getString(R.string.files_restore_first), context.getString(R.string.files_restore)) { restore(listOf(entry.file)) }
            target == null -> shell.notice(context.getString(R.string.files_leads_out))
            entry.folder -> go(target)
            else -> open(target)
        }
    }

    private fun open(file: File) {
        when (FileKind.of(file.name)) {
            FileKind.ARCHIVE -> shell.activity.confirm(context.getString(R.string.files_ask_extract, file.name), context.getString(R.string.files_extract)) { extract(file) }
            FileKind.PAGE, FileKind.SOUND, FileKind.VIDEO -> shell.open(Apps.BROWSER, linux.path(file))
            FileKind.IMAGE -> if (FileKind.extension(file.name) in WEB_IMAGES) shell.open(Apps.BROWSER, linux.path(file)) else FileShare.view(shell, file)
            else -> background({ if (FileKind.extension(file.name) in DOCUMENTS) null else TextFile.read(linux, file) }) { text ->
                if (text == null) FileShare.view(shell, file) else if (editor == null) edit(text)
            }
        }
    }

    private fun edit(text: TextFile) {
        hideKeyboard()
        layer.visibility = GONE
        editor = TextEditor(shell, text) { leaveEditor {} }.also { addView(it) }
    }

    /** Ferme l'éditeur s'il est ouvert, en demandant quoi faire des changements, puis appelle [then]. */
    private fun leaveEditor(then: () -> Unit) {
        val open = editor ?: return then()
        open.leave {
            open.windowInsetsController?.hide(WindowInsets.Type.ime())
            removeView(open)
            editor = null
            layer.visibility = VISIBLE
            then()
        }
    }

    private fun addHome(page: File) {
        val project = page.parentFile!!
        val path = linux.path(page)
        // Identifiant tiré du chemin : ajouter deux fois le même projet ne donne qu'une icône.
        Installer.install(shell, App("projet-${UUID.nameUUIDFromBytes(path.toByteArray())}", project.name, Kind.WEB, path))
        shell.notice(context.getString(R.string.files_added_home, project.name))
        header()
    }

    // Menus et sélection

    private fun choose(entry: Entry) {
        if (!chosen.remove(entry.file)) chosen += entry.file
        if (chosen.isEmpty()) return stopChoosing()
        header()
        cells.notifyDataSetChanged()
    }

    private fun stopChoosing() {
        choosing = false
        chosen.clear()
        header()
        cells.notifyDataSetChanged()
    }

    private fun startChoosing(files: List<File>) {
        hideKeyboard()
        choosing = true
        chosen += files
        header()
        cells.notifyDataSetChanged()
    }

    private fun MutableList<Item>.add(label: Int, action: () -> Unit) = add(Item(context.getString(label), action))

    /** Le clic droit sur [picked], un élément ou la sélection. */
    private fun menu(picked: List<Entry>): List<Item> = buildList {
        val files = picked.map { it.file }
        val one = picked.singleOrNull()
        if (files.any { it.parentFile == places.trash }) {
            // Une recherche peut mêler la Corbeille et le reste : seul ce qui est à la Corbeille s'efface.
            val trashed = files.filter { it.parentFile == places.trash }
            add(R.string.files_restore) { restore(trashed) }
            add(R.string.files_erase) {
                shell.activity.confirm(count(R.plurals.files_ask_erase, trashed.size), context.getString(R.string.files_erase_action)) {
                    start(R.string.files_deleting, { erase(trashed) })
                }
            }
        } else {
            if (one != null) add(R.string.files_open) { open(one) }
            if (one?.folder == true && one.target != null) add(R.string.files_open_claude) { shell.open(Apps.CLAUDE, linux.path(one.target)) }
            add(R.string.copy) { clip = files; cut = false; stopChoosing() }
            add(R.string.files_cut) { clip = files; cut = true; stopChoosing() }
            if (one?.folder == true && one.target != null && clip.isNotEmpty()) add(R.string.paste) { paste(one.target) }
            if (one != null) add(R.string.files_rename) { rename(one.file) }
            add(R.string.files_delete) { trash(files) }
            if (picked.all { it.target != null }) add(R.string.files_share) { share(picked.map { it.target!! }) }
            if (one?.kind == FileKind.ARCHIVE && one.target != null) add(R.string.files_extract) { extract(one.target) }
            else add(R.string.files_compress) { compress(files) }
        }
        if (!choosing) add(R.string.files_select) { startChoosing(files) }
    }

    /** Le clic droit sur le vide. */
    private fun menu(): List<Item> = buildList {
        if (query != null || folder.startsWith(linux.shared) && !phoneAllowed()) return@buildList
        if (folder != places.trash) {
            if (clip.isNotEmpty()) add(R.string.paste) { paste(folder) }
            add(R.string.files_new_folder) { create(isFolder = true) }
            add(R.string.files_new_file) { create(isFolder = false) }
        }
        if (entries.isNotEmpty()) add(R.string.files_select_all) { startChoosing(entries.map { it.file }) }
    }

    // Actions

    private fun create(isFolder: Boolean) {
        val into = folder
        val title = context.getString(if (isFolder) R.string.files_new_folder else R.string.files_new_file)
        shell.activity.ask(title, if (isFolder) title else context.getString(R.string.files_new_file_name), context.getString(R.string.files_create)) { name ->
            start(null, { create(into, name, isFolder) }) { reveal(it) }
        }
    }

    private fun rename(file: File) = shell.activity.ask(context.getString(R.string.files_rename), file.name, context.getString(R.string.files_rename)) { name ->
        start(null, { rename(file, name) }) { reveal(it) }
    }

    private fun paste(into: File) {
        if (into.startsWith(linux.shared) && !phoneAllowed()) return go(linux.shared)
        val files = clip
        if (cut) start(R.string.files_moving, { move(files, into) }) { if (clip === files) clip = emptyList(); reveal(it.firstOrNull()) }
        else start(R.string.files_copying, { copy(files, into) }) { reveal(it.firstOrNull()) }
    }

    private fun trash(files: List<File>) = start(R.string.files_deleting, { trash(files) }) { trashed ->
        shell.notice(count(R.plurals.files_trashed, trashed.size), context.getString(R.string.cancel)) { restore(trashed) }
    }

    private fun restore(files: List<File>) = start(R.string.files_restoring, { files.map { places.trashed(it).origin == null } to restore(files) }) { (lost, restored) ->
        if (lost.any { it }) shell.notice(context.getString(R.string.files_restored_elsewhere), context.getString(R.string.files_open)) {
            shell.open(app, linux.path(linux.downloads))
        }
        reveal(restored.firstOrNull())
    }

    private fun emptyTrash() = shell.activity.confirm(context.getString(R.string.files_ask_empty), context.getString(R.string.files_empty_action)) {
        start(R.string.files_deleting, { emptyTrash() })
    }

    private fun compress(files: List<File>) {
        val into = files.first().parentFile!!
        val name = files.singleOrNull()?.let { if (Places.isFolder(it)) it.name else it.name.removeSuffix(Places.ending(it.name)) } ?: name(into)
        start(R.string.files_compressing, { zip(files, into, "$name.zip") }) { reveal(it) }
    }

    private fun extract(archive: File) = start(R.string.files_extracting, { extract(archive, archive.parentFile!!) }) { reveal(it) }

    /** Une appli ne sait recevoir que des fichiers : un dossier est compressé, comme une très longue liste. */
    private fun share(files: List<File>) = start(R.string.files_compressing, {
        if (files.size > 100) listOf(zip(files, places.outbox, "KornLinux.zip"))
        else files.map { if (Places.isFolder(it)) zip(listOf(it), places.outbox, "${it.name}.zip") else it }
    }) { FileShare.share(shell, it) }

    /** Met en évidence le résultat d'une action, s'il est dans le dossier affiché. */
    private fun reveal(file: File?) {
        if (file != null && file.parentFile == folder && query == null) { spot = file; load() }
    }

    /**
     * Lance un travail et suit son avancement, sous le nom [label] ; [then] reçoit son résultat.
     * Nul : trop court pour être montré.
     */
    private fun <T> start(label: Int?, job: FileWork.() -> T, then: (T) -> Unit = {}) {
        lateinit var work: FileWork
        work = FileWork(linux) { value ->
            post { if (works.keys.firstOrNull() === work) { statusBar.isIndeterminate = false; statusBar.progress = (value * 1000).toInt() } }
        }
        if (choosing) stopChoosing()
        if (label != null) works[work] = label
        if (label != null && works.size == 1) {
            statusBar.isIndeterminate = true
            postDelayed(showStatus, 300)
        }
        FileWork.threads.execute {
            val result = runCatching { work.job() }
            shell.activity.runOnUiThread {
                works.remove(work)
                if (shell.activity.isDestroyed) return@runOnUiThread
                if (works.isEmpty()) removeCallbacks(showStatus)
                if (works.isEmpty() || status.isShown) { statusBar.isIndeterminate = true; showStatus.run() }
                query?.let(::find) ?: load()
                result.onSuccess {
                    then(it)
                    if (work.skipped > 0) shell.notice(count(R.plurals.files_skipped, work.skipped))
                }.onFailure { fail(it) { start(label, job, then) } }
            }
        }
    }

    /** Travail court hors du fil principal, dont le résultat ne sert que si l'écran existe encore. */
    private fun <T> background(job: () -> T, then: (T) -> Unit) {
        thread {
            val result = runCatching(job)
            post { if (!closed) result.onSuccess(then).onFailure { fail(it) { background(job, then) } } }
        }
    }

    private fun fail(error: Throwable, again: () -> Unit) {
        if (error is FileStopped) return
        linux.log("Fichiers : ${error.stackTraceToString()}")
        val code = generateSequence(error) { it.cause }.filterIsInstance<ErrnoException>().firstOrNull()?.errno
        val text = when {
            error is FileProblem -> error.text
            code == OsConstants.ENOSPC -> R.string.files_error_space
            code == OsConstants.ENOENT -> R.string.files_error_gone
            else -> R.string.files_error
        }
        when (text) {
            R.string.files_error_space -> shell.notice(context.getString(text), context.getString(R.string.files_trash)) { shell.open(app, linux.path(places.trash)) }
            R.string.files_error, R.string.files_error_changed -> shell.notice(context.getString(text), context.getString(R.string.retry), again)
            else -> shell.notice(context.getString(text))
        }
    }

    // Téléphone

    private fun phoneAllowed() = context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun allowPhone() = shell.requestPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) { granted ->
        if (granted) background({ linux.shared.mkdirs() }) { watch(); load() }
        // Après deux refus, Android ne pose plus la question : seuls ses réglages peuvent l'autoriser.
        else shell.notice(context.getString(R.string.files_phone_refused), context.getString(R.string.files_android_settings)) {
            shell.activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
        }
    }

    // Vues

    private fun count(plural: Int, number: Int) = resources.getQuantityString(plural, number, number)

    private fun iconButton(icon: Int, description: Int, action: () -> Unit) = ImageView(context).apply {
        setImageResource(icon)
        contentDescription = context.getString(description)
        scaleType = ImageView.ScaleType.CENTER
        background = surface(24f, Color.TRANSPARENT)
        layoutParams = LineParams(dp(48), dp(48))
        setOnClickListener { action() }
    }

    private fun placeRow(icon: Int, place: File) = LinearLayout(context).apply {
        tag = place
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(52)
        setPadding(dp(16), 0, dp(8), 0)
        contentDescription = context.getString(names.getValue(place))
        addView(ImageView(context).apply { setImageResource(icon) })
        addView(context.label(contentDescription, 15 * zoom).apply { maxLines = 1; setPadding(dp(14), 0, 0, 0) })
        setOnClickListener { go(place) }
    }

    private inner class Cells : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, old: View?, parent: ViewGroup): View = (old as? Cell ?: Cell()).apply { bind(entries[position]) }
    }

    private inner class Cell : LinearLayout(context) {
        lateinit var entry: Entry
        private val icon = ImageView(context)
        private val name = context.label("", 14 * zoom).apply { maxLines = 2 }
        private val detail = context.label("", 12 * zoom, Ui.GREY).apply { maxLines = 1 }

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = AbsListView.LayoutParams(MATCH_PARENT, dp(68 * zoom))
            addView(icon, LineParams(dp(44), dp(44)))
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(8), 0, 0, 0)
                addView(name)
                addView(detail)
            }, LineParams(0, WRAP_CONTENT, 1f))
        }

        fun bind(entry: Entry) {
            this.entry = entry
            val picked = entry.file in chosen
            name.text = entry.name
            detail.text = entry.detail
            isSelected = picked
            alpha = if (cut && entry.file in clip) 0.4f else 1f
            background = if (picked || entry.file == spot) surface() else null
            foreground = null
            icon.scaleType = ImageView.ScaleType.FIT_CENTER
            icon.setPadding(dp(7), dp(7), dp(7), dp(7))
            icon.setImageResource(if (picked) R.drawable.ic_files_check else entry.kind.icon)
            val key = "${entry.file.path} ${entry.date} ${entry.size}"
            icon.tag = key
            if (picked || entry.kind != FileKind.IMAGE || entry.target == null || entry.size > 30_000_000) return
            thumbs[key]?.let { return draw(it) }
            if (closed) return
            painters.execute {
                if (icon.tag != key) return@execute     // la case montre déjà autre chose
                // Throwable : une image démesurée peut manquer de mémoire, elle garde alors son icône.
                val image = try { ThumbnailUtils.createImageThumbnail(places.data(entry.target), Size(dp(44), dp(44)), null) } catch (_: Throwable) { return@execute }
                thumbs.put(key, image)
                post { if (icon.tag == key) draw(image) }
            }
        }

        private fun draw(image: Bitmap) {
            icon.setPadding(0, 0, 0, 0)
            icon.scaleType = ImageView.ScaleType.CENTER_CROP
            icon.setImageBitmap(image)
        }
    }

    // Gestes

    private inner class Layer(content: View) : GestureLayer(context, content) {
        private var dragged = emptyList<Entry>()
        private var ghost: View? = null
        private var hovered: View? = null
        /** Le dossier sous le doigt. */
        private var aim: File? = null
        /** Rester un instant au-dessus d'un dossier y entre. */
        private val enter = Runnable { aim?.takeIf { it != folder && it != places.trash }?.let { hover(null); go(it) } }

        /** Pas de bulle « Copier » d'Android. */
        override fun startActionModeForChild(view: View, callback: ActionMode.Callback, type: Int): ActionMode? = null

        override fun onRightClick(x: Float, y: Float) {
            if (!under(grid, x, y) && !under(message, x, y)) return
            val entry = entryAt(x, y)
            val picked = if (chosen.isNotEmpty()) entries.filter { it.file in chosen } else listOfNotNull(entry)
            val items = if (picked.isEmpty()) menu() else menu(picked)
            if (items.isNotEmpty()) popup(x, y, picked.singleOrNull()?.name ?: count(R.plurals.files_chosen, picked.size).takeIf { picked.isNotEmpty() }, items)
        }

        override fun onGrab(event: MotionEvent): Boolean {
            val entry = entryAt(event.getX(0), event.getY(0)) ?: entryAt(event.getX(1), event.getY(1)) ?: return false
            dragged = if (entry.file in chosen) entries.filter { it.file in chosen } else listOf(entry)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            ghost = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = surface(16f, Color.parseColor("#222222"))
                setPadding(dp(12), dp(8), dp(16), dp(8))
                addView(ImageView(context).apply { setImageResource(entry.kind.icon) })
                addView(context.label(if (dragged.size == 1) entry.name else count(R.plurals.files_chosen, dragged.size), 14 * zoom)
                    .apply { maxLines = 1; maxWidth = dp(220); setPadding(dp(10), 0, 0, 0) })
                elevation = dp(8).toFloat()
                alpha = 0f
                animate().alpha(0.95f).setDuration(150)
            }.also { addView(it, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)) }
            onDrag(event)
            return true
        }

        override fun onDrag(event: MotionEvent) {
            val x = event.x
            val y = event.y
            ghost?.let { it.translationX = x - it.width / 2f; it.translationY = y - it.height - dp(28) }     // visible au-dessus du doigt
            val view = folderViews().firstOrNull { under(it, x, y) }
            // Une case peut avoir changé de contenu, ou perdu son contour, si le dossier vient d'être relu.
            if (view !== hovered || view != null && (folderOf(view) != aim || view.foreground == null)) hover(view)
            if (under(grid, x, y)) {
                val top = Rect().also { offsetDescendantRectToMyCoords(grid, it) }.top
                if (y < top + dp(36)) grid.scrollListBy(-dp(6)) else if (y > top + grid.height - dp(48)) grid.scrollListBy(dp(6))
            }
        }

        override fun onDrop(event: MotionEvent, cancelled: Boolean) {
            // Dans le vide : le dossier affiché, où l'on a pu entrer en route.
            val into = aim ?: folder.takeIf { query == null && (under(grid, event.x, event.y) || under(message, event.x, event.y)) }
            val files = dragged.map { it.file }
            hover(null)
            dragged = emptyList()
            ghost?.let { view -> view.animate().alpha(0f).setDuration(150).withEndAction { removeView(view) } }
            ghost = null
            if (cancelled || into == null || files.all { it.parentFile == into }) return
            when {
                into == places.trash -> files.filter { it.parentFile != places.trash }.let { if (it.isNotEmpty()) trash(it) }
                into.startsWith(linux.shared) && !phoneAllowed() -> go(linux.shared)
                else -> start(R.string.files_moving, { move(files, into) }) { reveal(it.firstOrNull()) }
            }
        }

        private fun hover(view: View?) {
            removeCallbacks(enter)
            hovered?.foreground = null
            hovered = view
            aim = view?.let(::folderOf)
            if (view == null) return
            view.foreground = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#22FFFFFF")); setStroke(dp(2), Ui.WHITE) }
            postDelayed(enter, 900)
        }

        /** Ce qui peut recevoir des fichiers : emplacements, chemin et dossiers affichés. */
        private fun folderViews() = (rows + (0 until trail.childCount).map(trail::getChildAt) + (0 until grid.childCount).map(grid::getChildAt))
            .filter { folderOf(it) != null }

        private fun folderOf(view: View): File? = if (view is Cell) view.entry.takeIf { entry ->
            entry.folder && entry.file.parentFile != places.trash && dragged.none { it.file == entry.file }
        }?.target else view.tag as? File

        private fun under(view: View, x: Float, y: Float): Boolean {
            if (!view.isShown) return false
            val area = Rect(0, 0, view.width, view.height)
            offsetDescendantRectToMyCoords(view, area)
            return area.contains(x.toInt(), y.toInt())
        }

        private fun entryAt(x: Float, y: Float): Entry? {
            if (!under(grid, x, y)) return null
            val corner = Rect().also { offsetDescendantRectToMyCoords(grid, it) }
            return entries.getOrNull(grid.pointToPosition(x.toInt() - corner.left, y.toInt() - corner.top))
        }
    }

    private companion object {
        const val MAX_FOUND = 500
        val ACCENTS = Regex("\\p{M}+")
        val WEB_IMAGES = setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "ico", "avif")
        /** Formats en partie lisibles comme du texte, mais faits pour une autre appli. */
        val DOCUMENTS = setOf("pdf", "rtf")

        /** Fichiers copiés ou coupés : gardés si l'écran est fermé puis rouvert. */
        var clip = emptyList<File>()
        var cut = false
    }
}
