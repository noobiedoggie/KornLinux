package org.kornlinux

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import kotlin.concurrent.thread

/** Le catalogue : une recherche, une liste courte, et une fiche avec un seul bouton. */
@SuppressLint("ViewConstructor")
class CatalogScreen(shell: Shell, app: App, argument: String?) : Screen(shell, app) {
    private val entries = Catalog.entries(context)
    /** Logiciels trouvés dans Linux, lus en arrière-plan. */
    private var present = emptyList<CatalogEntry>()
    private val search = EditText(context)
    private val list = LinearLayout(context)
    private val icons = mutableMapOf<String, Drawable>()
    private var columns = 0
    private var closed = false
    private var loading = false
    /** Les icônes sont dessinées : la liste peut se construire sans retenir l'écran. */
    private var ready = false

    /** La fiche ouverte et son bouton. */
    private var sheet: View? = null
    private var shown: CatalogEntry? = null
    private var action: TextView? = null

    private val onApps: () -> Unit = { icons.keys.removeAll { Apps.find(it) != null }; build(); refresh() }
    private val onProgress: () -> Unit = { refresh() }

    init {
        search.apply {
            hint = context.getString(R.string.catalog_search)
            setHintTextColor(Ui.GREY)
            setTextColor(Ui.WHITE)
            textSize = 16f
            background = surface(24f)
            setPadding(dp(20), 0, dp(20), 0)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            isLongClickable = false     // remplacé par l'appui de 3 s
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(text: Editable) = build()
            })
        }
        list.orientation = LinearLayout.VERTICAL
        list.setPadding(0, 0, 0, dp(48))
        val field = SearchField()
        // La marge laisse la place au cercle de l'appui de 3 s.
        search.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, dp(48)).apply { setMargins(dp(4), dp(16), dp(4), dp(8)) }
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            addView(field)
            addView(ScrollView(context).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        Apps.listeners += onApps
        Installer.listeners += onProgress
    }

    private inner class SearchField : GestureLayer(context, search) {
        override fun onRightClick(x: Float, y: Float) {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            if (!clipboard.hasPrimaryClip()) return
            popup(x, y, null, listOf(Item(context.getString(R.string.paste)) {
                search.setText(clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().trim())
                search.setSelection(search.text.length)
            }))
        }
    }

    override fun onShow() = load()

    override fun onBack() {
        when {
            sheet != null -> closeSheet()
            search.text.isNotEmpty() -> search.setText("")
            else -> shell.close(this)
        }
    }

    override fun onClose() {
        closed = true
        Apps.listeners -= onApps
        Installer.listeners -= onProgress
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        val fitting = (width / dp(270)).coerceAtLeast(1)
        if (fitting != columns) { columns = fitting; post(::build) }
    }

    /** Un logiciel a pu être installé à la main depuis la dernière fois. */
    private fun load() {
        if (loading) return
        loading = true
        val drawn = icons.keys.toSet()
        thread {
            fun draw(all: List<CatalogEntry>) = all.filter { it.app.id !in drawn }.associate { it.app.id to newIcon(it) }
            val first = draw(entries)
            post { icons += first; if (!ready) { ready = true; build() } }
            val found = runCatching { Catalog.present(context, shell.linux) }.onFailure { shell.linux.log("Logiciels de Linux : $it") }.getOrDefault(emptyList())
            val more = draw(found)
            post {
                loading = false
                icons += more
                if (found.map { it.app.id } != present.map { it.app.id }) { present = found; build() }
            }
        }
    }

    // Liste

    private fun build() {
        if (columns == 0 || closed || !ready) return
        list.removeAllViews()
        val typed = search.text.toString().trim()
        val query = Catalog.plain(typed)
        fun cells(all: List<CatalogEntry>) = all.filter { query in Catalog.plain(it.app.name) || query in Catalog.plain(it.text) }
            .map { entry -> cell(icon(entry), entry.app.name, entry.text) { show(entry) } }

        val software = cells(entries.filter { it.app.kind == Kind.DESKTOP })
        val tools = cells(entries.filter { it.app.kind == Kind.TOOL })
        val listed = entries.map { Catalog.program(it.app.target) }
        val command = Catalog.command(context, shell.linux, typed)?.takeIf { it.app.name !in listed }
        val others = cells((present + listOfNotNull(command)).filter { Apps.find(it.app.id) == null && it.app.target.substringAfterLast('/') !in listed })
        var sites = cells(entries.filter { it.app.kind == Kind.WEB })

        val nothing = sites.isEmpty() && tools.isEmpty() && software.isEmpty() && others.isEmpty()
        if (nothing) list.addView(context.label(context.getString(R.string.catalog_nothing), 15f, Ui.GREY).apply { setPadding(dp(8), dp(16), dp(8), dp(8)) })
        if (query.isEmpty() || nothing || Catalog.address(typed) != null) {
            sites = sites + cell(context.getDrawable(R.drawable.ic_catalog_add)!!, context.getString(R.string.catalog_add_site), context.getString(R.string.catalog_add_site_text)) {
                addSite(if (Catalog.address(typed) != null) typed else "")
            }
        }
        section(R.string.catalog_sites, sites)
        section(R.string.catalog_tools, tools)
        section(R.string.catalog_software, software)
        section(R.string.catalog_present, others)
    }

    private fun icon(entry: CatalogEntry) = icons.getOrPut(entry.app.id) { newIcon(entry) }

    private fun newIcon(entry: CatalogEntry): Drawable =
        if (entry.app.id == Apps.BRAVE.id || Apps.iconFile(entry.app).exists()) Apps.icon(context, entry.app)
        else BitmapDrawable(resources, entry.icon ?: AppIcons.letter(context, entry.app, entry.color.takeIf { it != 0 }))

    private fun section(title: Int, cells: List<View>) {
        if (cells.isEmpty()) return
        list.addView(context.label(context.getString(title), 14f, Ui.GREY).apply {
            setPadding(dp(8), dp(12), dp(8), dp(4))
            isAccessibilityHeading = true
        })
        cells.chunked(columns).forEach { cells ->
            val row = LinearLayout(context)
            repeat(columns) {
                row.addView(cells.getOrNull(it) ?: Space(context), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
            list.addView(row)
        }
    }

    private fun cell(icon: Drawable, name: String, text: String, onClick: () -> Unit): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(72)
        background = surface(16f)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        addView(picture(icon), LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(context.label(name, 16f).apply { maxLines = 1 })
            addView(context.label(text, 13f, Ui.GREY).apply { maxLines = 2 })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        setOnClickListener { onClick() }
    }

    private fun picture(icon: Drawable) = ImageView(context).apply {
        setImageDrawable(icon)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, view.width * IconView.RADIUS)
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO     // le nom est écrit à côté
    }

    // Fiche

    private fun show(entry: CatalogEntry) {
        if (sheet != null) return
        windowInsetsController?.hide(WindowInsets.Type.ime())
        search.clearFocus()
        val button = context.button("") { act() }.apply { background = surface(12f, Ui.WHITE); setTextColor(Color.BLACK) }
        val details = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(context.label(entry.app.name, 22f).apply { maxLines = 2 })
            addView(context.label(entry.text, 15f, Ui.GREY))
            if (entry.size > 0) addView(context.label(context.getString(R.string.catalog_size, Formatter.formatShortFileSize(context, entry.size * 1_000_000L)), 13f, Ui.GREY))
            addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)).apply { topMargin = dp(16) })
        }
        val card = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = surface(20f).getDrawable(0)     // sans réaction au toucher
            isClickable = true      // toucher à côté ferme la fiche, pas dedans
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(picture(icon(entry)), LinearLayout.LayoutParams(dp(96), dp(96)))
            addView(details, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(24) })
        }
        shown = entry
        action = button
        refresh()
        sheet = FrameLayout(context).apply {
            setBackgroundColor(0xCC000000.toInt())
            setOnClickListener { closeSheet() }
            addView(card, FrameLayout.LayoutParams(minOf(dp(440), this@CatalogScreen.width - dp(32)), WRAP_CONTENT, Gravity.CENTER))
            alpha = 0f
            card.scaleX = 0.94f
            card.scaleY = 0.94f
            this@CatalogScreen.addView(this)
            animate().alpha(1f).duration = 160
            card.animate().scaleX(1f).scaleY(1f).setDuration(260).interpolator = MainActivity.SMOOTH
        }
    }

    private fun closeSheet() {
        val view = sheet ?: return
        sheet = null
        shown = null
        view.isClickable = false
        view.animate().alpha(0f).setDuration(150).withEndAction { removeView(view) }
    }

    private fun refresh() {
        val entry = shown ?: return
        val action = action ?: return
        val busy = entry.app.id in Installer.progress
        action.text = context.getString(when {
            busy -> R.string.catalog_installing
            Apps.find(entry.app.id) != null -> R.string.catalog_open
            entry.app.kind != Kind.WEB && entry.app.packages.isEmpty() -> R.string.catalog_add
            else -> R.string.catalog_install
        })
        action.isEnabled = !busy
        action.alpha = if (busy) 0.5f else 1f
    }

    private fun act() {
        val entry = shown ?: return
        val home = Apps.find(entry.app.id)
        closeSheet()
        if (home != null && Installer.isReady(shell, home)) shell.open(home) else install(home ?: entry.app)
    }

    /** L'accueil montre l'icône et son anneau. */
    private fun install(app: App) {
        Installer.install(shell, app)
        shell.home()
    }

    private fun addSite(proposed: String) {
        shell.activity.ask(context.getString(R.string.catalog_add_site), proposed, context.getString(R.string.catalog_add)) { text ->
            val address = Catalog.address(text)
            if (address != null) install(Catalog.site(context, address))
            else shell.notice(context.getString(R.string.catalog_bad_address), context.getString(R.string.catalog_fix)) { addSite(text) }
        }
    }
}
