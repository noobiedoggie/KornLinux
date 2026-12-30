package org.kornlinux

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.InsetDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.util.stream.Collectors
import kotlin.concurrent.thread

/** Le navigateur, avec ses onglets et sa barre en bas ; ou une appli web, la même vue sans barre ([Kind.WEB]). */
@SuppressLint("ViewConstructor")
class BrowserScreen(shell: Shell, app: App, argument: String?) : Screen(shell, app) {
    private class Favorite(val url: String, val title: String)

    private val bare = app.kind == Kind.WEB
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val keyboard = context.getSystemService(InputMethodManager::class.java)
    private val store = File(context.filesDir, "navigateur.json")
    private val tabs = mutableListOf<BrowserTab>()
    private val favorites = mutableListOf<Favorite>()
    lateinit var current: BrowserTab
        private set

    /** Appli web : les sites qui restent dans la vue. */
    private val homes = mutableSetOf<String>()
    private var landed = false
    private var closed = false

    private val stage = FrameLayout(context)
    /** Page de départ ou panne, par-dessus la page. */
    private val cover = FrameLayout(context).apply { setBackgroundColor(Color.BLACK); isClickable = true }
    private val progress = View(context).apply { setBackgroundColor(Color.WHITE); pivotX = 0f }
    /** Fond noir : une ligne blanche seule serait invisible sur une page blanche. */
    private val progressLine = FrameLayout(context).apply { setBackgroundColor(Color.BLACK); alpha = 0f; addView(progress) }
    private val back = icon(R.drawable.ic_browser_back, R.string.browser_back) { current.page?.goBack() }
    private val unsafe = context.label(context.getString(R.string.browser_http), 13f, Ui.GREY).apply { setPadding(0, 0, dp(10), 0) }
    private val address = context.label("").apply {
        isSingleLine = true
        // La fin du nom d'un site est la partie qui dit chez qui on est.
        ellipsize = TextUtils.TruncateAt.START
        gravity = Gravity.CENTER_VERTICAL
        setOnClickListener { edit() }
    }
    private val field = EditText(context).apply {
        isSingleLine = true
        textSize = 15f
        gravity = Gravity.CENTER_VERTICAL
        hint = context.getString(R.string.browser_hint)
        background = null
        setPadding(0, 0, 0, 0)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        isLongClickable = false
        visibility = GONE
        setOnEditorActionListener { _, _, event ->
            if (event == null || event.action == KeyEvent.ACTION_DOWN) { val typed = text.toString(); stopEditing(); go(typed) }
            true
        }
        // Toucher la page termine la saisie.
        setOnFocusChangeListener { _, focused -> if (!focused) stopEditing() }
    }
    private val count = context.label("", 11f).apply {
        gravity = Gravity.CENTER
        background = InsetDrawable(context.getDrawable(R.drawable.ic_browser_tabs), dp(12))
        setOnClickListener { openTabs() }
    }
    private val menu = icon(R.drawable.ic_browser_menu, R.string.browser_menu) { openMenu(it) }
    private val bar = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.BLACK)
        isClickable = true
        addView(back, dp(BAR), dp(BAR))
        addView(unsafe)
        addView(address, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        addView(field, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        addView(count, dp(BAR), dp(BAR))
        addView(menu, dp(BAR), dp(BAR))
    }
    private val root = FrameLayout(context).apply {
        stage.addView(cover)
        addView(stage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { bottomMargin = if (bare) 0 else dp(BAR) })
        if (!bare) addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, dp(BAR), Gravity.BOTTOM))
        addView(progressLine, FrameLayout.LayoutParams(MATCH_PARENT, dp(2), Gravity.BOTTOM).apply { bottomMargin = if (bare) 0 else dp(BAR - 2) })
    }
    private val gestures = Gestures()
    private var panel: Panel? = null
    private var fullscreen: View? = null
    private var leaveFullscreen: WebChromeClient.CustomViewCallback? = null
    private var keyboardHeight = 0

    private var barShown = true
    private var scrolled = 0
    private var quietUntil = 0L
    private val saver = Runnable { save() }
    private val panelRefresh = Runnable { panel?.refill() }

    override val title get() = if (bare || current.blank) app.name else current.name

    init {
        ProjectSite.load(shell)
        addView(gestures)
        if (bare) {
            current = BrowserTab(this).also { tabs += it }
            destination(app.target)?.let { homes += siteOf(Uri.parse(it)) }
            onArgument(argument ?: app.target)
        } else {
            restore()
            if (argument != null) onArgument(argument) else display(current)
        }
    }

    // Vie de l'écran

    override fun onShow() {
        tabs.forEach { it.zoom() }
        current.page?.onResume()
        current.page?.requestFocus()
        // Recharge une page libérée pendant l'absence, et cherche les sites lancés par Claude entre-temps.
        render()
    }

    override fun onHide() {
        stopEditing()
        current.page?.onPause()
        CookieManager.getInstance().flush()
        if (!bare) save()
    }

    override fun onArgument(argument: String) {
        val address = destination(argument) ?: return refuse()
        closePanel()
        exitFullscreen()
        if (bare) {
            tabs.drop(1).forEach { close(it) }
            return current.load(address)
        }
        val open = tabs.find { it.url.trimEnd('/') == address.trimEnd('/') }
        when {
            open != null -> {
                val alive = open.page != null
                display(open)
                if (alive) open.reload()
            }
            current.blank -> { display(current); current.load(address) }
            else -> newTab(address)
        }
    }

    override fun onBack() {
        val page = current.page
        when {
            panel != null -> closePanel()
            field.visibility == VISIBLE -> stopEditing()
            fullscreen != null -> exitFullscreen()
            page?.canGoBack() == true -> page.goBack()
            // Une fenêtre ouverte par une appli web n'a pas d'autre bouton pour se fermer.
            bare && tabs.size > 1 -> close(current)
        }
    }

    override fun onKeyboard(height: Int) {
        super.onKeyboard(height)
        val hidden = keyboardHeight > 0 && height == 0
        keyboardHeight = height
        if (hidden) stopEditing()
        if (height == 0) return
        showBar(true)
        // Une fois la page rétrécie, le champ actif doit rester visible.
        if (field.visibility != VISIBLE) current.page?.let { page ->
            postDelayed({ if (page === current.page) page.evaluateJavascript(SHOW_FIELD, null) }, 250)
        }
    }

    override fun onClose() {
        if (!bare) save()
        closed = true
        removeCallbacks(saver)
        exitFullscreen()
        tabs.forEach { it.destroy() }
    }

    /** Vrai si [tab] est sous les yeux : seule une page visible peut poser une question. */
    fun shows(tab: BrowserTab) = !closed && tab === current && isShown && !shell.activity.isFinishing

    // Onglets

    private fun newTab(address: String = "") = add(BrowserTab(this, address))

    fun add(tab: BrowserTab) {
        tabs.add(tabs.indexOf(current) + 1, tab)
        display(tab)
    }

    fun close(tab: BrowserTab) {
        val index = tabs.indexOf(tab)
        if (index < 0) return
        tabs.removeAt(index)
        if (tab === current) exitFullscreen()
        tab.destroy()
        tabs.forEach { if (it.opener === tab) it.opener = null }
        if (tabs.isEmpty()) {
            if (bare) return shell.close(this)
            tabs += BrowserTab(this)
        }
        if (tab === current) display(tab.opener?.takeIf { it in tabs } ?: tabs[index.coerceAtMost(tabs.lastIndex)]) else updateBar()
        changed()
    }

    private fun display(tab: BrowserTab) {
        if (tab !== current) { exitFullscreen(); current.hide() }
        current = tab
        tab.shownAt = SystemClock.uptimeMillis()
        tab.page?.onResume()
        progressLine.alpha = 0f
        showBar(true)
        render()
        // Chaque page vivante coûte cher en mémoire : les plus anciennes se rechargeront quand on y reviendra.
        tabs.filter { it.page != null && it !== current }.sortedByDescending { it.shownAt }.drop(ALIVE - 1).forEach { it.sleep() }
        changed()
    }

    /** Montre l'onglet courant : sa page, une panne, ou la page de départ. */
    fun render() {
        val tab = current
        val failure = tab.failure
        if (failure == null) tab.wake()
        tab.page?.let {
            if (it.parent == null) stage.addView(it, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            it.visibility = if (failure == null) VISIBLE else INVISIBLE
        }
        cover.removeAllViews()
        if (failure != null) cover.addView(failureView(failure)) else if (tab.page == null) cover.addView(startView())
        cover.visibility = if (cover.childCount > 0) VISIBLE else GONE
        updateBar()
    }

    private fun failureView(text: Int) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        addView(context.label(context.getString(text), 17f).apply { gravity = Gravity.CENTER; setPadding(dp(24), 0, dp(24), dp(20)) })
        addView(context.button(context.getString(R.string.retry)) { current.reload() }, WRAP_CONTENT, WRAP_CONTENT)
    }

    /** Favoris et sites que Claude fait tourner, rien d'autre. */
    private fun startView(): View {
        val locals = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        findLocals { found -> found.forEach { url -> locals.addView(row(null, describe(url), context.getString(R.string.browser_local)) { current.load(url) }) } }
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(40), dp(24), dp(40), dp(24))
            addView(locals)
            favorites.forEach { addView(row(SiteIcons.get(context, it.url), it.title, describe(it.url)) { current.load(it.url) }) }
        }
        return ScrollView(context).apply { addView(list) }
    }

    // Ce que les onglets signalent

    fun onPage(tab: BrowserTab, started: Boolean = false) {
        changed()
        if (tab !== current) return
        updateBar()
        if (started) showBar(true)
    }

    fun onProgress(tab: BrowserTab, value: Int) {
        if (tab !== current) return
        progress.scaleX = value / 100f
        progressLine.animate().cancel()
        if (value < 100) progressLine.alpha = 1f else progressLine.animate().alpha(0f).setDuration(200)
    }

    fun onErrors(tab: BrowserTab) {
        if (tab !== current || panel == null) return
        // Une page peut en produire des centaines par seconde.
        removeCallbacks(panelRefresh)
        postDelayed(panelRefresh, 200)
    }

    /** Première page d'une appli web : « twitter.com » mène à « x.com », qui est alors chez lui. */
    fun landed(url: String) {
        if (!bare || landed || !isWeb(url)) return
        landed = true
        if (!BrowserTab.isLogin(Uri.parse(url))) homes += siteOf(Uri.parse(url))
    }

    fun isHome(url: Uri) = siteOf(url) in homes

    fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullscreen != null) return callback.onCustomViewHidden()
        fullscreen = view
        leaveFullscreen = callback
        view.setBackgroundColor(Color.BLACK)
        root.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    fun exitFullscreen() {
        val view = fullscreen ?: return
        val callback = leaveFullscreen
        fullscreen = null
        leaveFullscreen = null
        root.removeView(view)
        callback?.onCustomViewHidden()
    }

    // Barre

    private fun updateBar() {
        if (bare) return
        val url = Uri.parse(current.url)
        val shown = if (current.blank) "" else describe(current.url)
        address.text = shown.ifEmpty { context.getString(R.string.browser_hint) }
        address.setTextColor(if (shown.isEmpty()) Ui.GREY else Ui.WHITE)
        unsafe.visibility = if (url.scheme == "http" && !isLocal(url.host) && field.visibility != VISIBLE) VISIBLE else GONE
        back.isEnabled = current.page?.canGoBack() == true
        back.alpha = if (back.isEnabled) 1f else 0.3f
        count.text = tabs.size.toString()
        count.contentDescription = context.getString(R.string.browser_tabs_count, tabs.size)
    }

    private fun edit() {
        closePanel()
        field.setText(if (current.blank) "" else current.address)
        address.visibility = GONE
        unsafe.visibility = GONE
        field.visibility = VISIBLE
        field.requestFocus()
        field.selectAll()
        field.post { keyboard.showSoftInput(field, 0) }
    }

    private fun stopEditing() {
        if (field.visibility != VISIBLE) return
        keyboard.hideSoftInputFromWindow(field.windowToken, 0)
        field.visibility = GONE
        address.visibility = VISIBLE
        updateBar()
        current.page?.requestFocus()
    }

    private fun showBar(show: Boolean) {
        if (bare || barShown == show) return
        barShown = show
        scrolled = 0
        // Changer la taille de la page la fait défiler : ce mouvement ne compte pas.
        quietUntil = SystemClock.uptimeMillis() + 400
        if (!show) reserveBar(false)
        progressLine.animate().cancel()
        progressLine.alpha = 0f
        bar.animate().translationY(if (show) 0f else bar.height.toFloat()).setDuration(180).withEndAction { if (barShown) reserveBar(true) }
    }

    /** La page ne change de taille qu'une fois par mouvement de la barre. */
    private fun reserveBar(reserve: Boolean) {
        val params = stage.layoutParams as FrameLayout.LayoutParams
        params.bottomMargin = if (reserve) dp(BAR) else 0
        stage.layoutParams = params
    }

    /** Défiler vers le bas cache la barre ; c'est le doigt qui la rappelle, même si la page est devenue trop courte pour défiler. */
    fun onScrolled(distance: Int) {
        if (SystemClock.uptimeMillis() < quietUntil || keyboardHeight > 0 || field.visibility == VISIBLE) return
        scrolled = if (distance < 0) 0 else scrolled + distance
        if (scrolled > dp(24)) showBar(false)
    }

    // Menus

    private fun openMenu(anchor: View) {
        val tab = current
        val page = !tab.blank
        val favorite = favorites.find { it.url == tab.url }
        anchor.popup(0f, 0f, null, buildList {
            add(item(R.string.browser_new_tab) { newTab() })
            add(item(R.string.browser_favorites) { openFavorites() })
            if (page && favorite == null) add(item(R.string.browser_favorite_add) { favorites += Favorite(tab.url, tab.name); changed() })
            if (favorite != null) add(item(R.string.browser_favorite_remove) { favorites -= favorite; changed() })
            add(item(R.string.browser_downloads) { shell.open(Apps.FILES, shell.linux.path(shell.linux.downloads)) })
            if (page) add(Item((if (tab.desktop) "✓ " else "") + context.getString(R.string.browser_desktop)) { tab.switchDesktop() })
            add(item(R.string.browser_local) { openLocal(anchor) })
            if (page) {
                add(Item(errorsLabel()) { openErrors() })
                add(item(R.string.browser_home) { addToHome() })
            }
        })
    }

    private fun item(label: Int, action: () -> Unit) = Item(context.getString(label), action)
    private fun errorsLabel() = context.getString(R.string.browser_errors) + if (current.errors.isEmpty()) "" else " (${current.errors.size})"

    private fun openLocal(anchor: View) = findLocals { found ->
        when (found.size.takeIf { isShown }) {
            null -> {}      // parti ailleurs pendant la recherche
            0 -> shell.notice(context.getString(R.string.browser_no_local))
            1 -> onArgument(found[0])
            else -> anchor.popup(0f, 0f, null, found.map { url -> Item(describe(url)) { onArgument(url) } })
        }
    }

    private fun addToHome() {
        val target = current.address
        if (Apps.all.any { it.kind == Kind.WEB && it.target == target }) return shell.notice(context.getString(R.string.browser_home_already))
        val name = current.name.split(" - ", " | ", " · ", " – ", " — ").first().trim().take(30)
        shell.activity.ask(context.getString(R.string.browser_home_name), name, context.getString(R.string.browser_add)) {
            Installer.install(shell, App(appId(target), it, Kind.WEB, target))
        }
    }

    /** Clic droit au point ([x], [y]). */
    private fun rightClick(x: Float, y: Float) {
        val page = current.page
        when {
            fullscreen != null || panel != null -> return
            y >= stage.height -> gestures.popup(x, y, null, barItems())
            page == null || current.failure != null -> return
            else -> {
                val editable = page.hitTestResult.type == WebView.HitTestResult.EDIT_TEXT_TYPE
                // Android a retenu ce qui se trouvait sous le doigt au moment où il s'est posé.
                val answer = Handler(Looper.getMainLooper()) { hit ->
                    val link = hit.data.getString("url")
                    val image = hit.data.getString("src")
                    page.evaluateJavascript(SELECTION) { selection ->
                        if (page === current.page && !closed) gestures.popup(x, y, null, pageItems(page, x, y, editable, link, image, BrowserTab.decode(selection)))
                    }
                    true
                }
                page.requestFocusNodeHref(answer.obtainMessage())
            }
        }
    }

    private fun barItems() = buildList {
        val editing = field.visibility == VISIBLE
        val chosen = if (editing && field.hasSelection()) field.text.substring(minOf(field.selectionStart, field.selectionEnd), maxOf(field.selectionStart, field.selectionEnd)) else ""
        if (chosen.isNotEmpty()) add(item(R.string.copy) { context.copy(chosen) })
        if (!editing && !current.blank) add(item(R.string.browser_address_copy) { context.copy(current.address) })
        if (clipboard.hasPrimaryClip()) add(
            if (editing) item(R.string.paste) {
                // Le menu a pu fermer le clavier, donc la saisie.
                if (field.visibility != VISIBLE) edit()
                clipboardText()?.let { field.text.replace(minOf(field.selectionStart, field.selectionEnd), maxOf(field.selectionStart, field.selectionEnd), it) }
            }
            else item(R.string.browser_paste_go) { clipboardText()?.let(::go) }
        )
    }

    private fun pageItems(page: BrowserTab.Page, x: Float, y: Float, editable: Boolean, link: String?, image: String?, selection: String) = buildList {
        val tab = current
        if (selection.isNotEmpty()) add(item(R.string.copy) { context.copy(selection) })
        if (editable && clipboard.hasPrimaryClip()) add(item(R.string.paste) { paste(page, x, y) })
        if (!link.isNullOrEmpty()) {
            if (isWeb(link)) {
                add(if (bare) item(R.string.browser_link_browser) { shell.open(Apps.BROWSER, readableAddress(link)) } else item(R.string.browser_link_tab) { newTab(link) })
                add(item(R.string.browser_beside) { openBeside(link) })
            }
            add(item(R.string.browser_link_copy) { context.copy(readableAddress(link)) })
        }
        if (!image.isNullOrEmpty()) add(item(R.string.browser_image_save) { tab.download(image, hinted = false) })
        if (isEmpty() || bare) {
            add(item(R.string.browser_reload) { tab.reload() })
            if (page.canGoBack()) add(item(R.string.browser_back) { page.goBack() })
            if (bare && tab.errors.isNotEmpty()) add(Item(errorsLabel()) { openErrors() })
        }
    }

    /** Une appli ne peut pas être à côté d'elle-même : le lien s'ouvre comme une appli web, sans barre. */
    private fun openBeside(link: String) {
        val target = readableAddress(link)
        shell.open(App(appId(target), describe(link), Kind.WEB, target), target, beside = true)
    }

    private fun clipboardText() = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.takeIf { it.isNotEmpty() }

    private fun paste(page: BrowserTab.Page, x: Float, y: Float) {
        val text = clipboardText() ?: return
        page.evaluateJavascript("$PASTE(${point(page, x, y)},${JSONObject.quote(text)})") { done ->
            if (done == "true" || page !== current.page) return@evaluateJavascript
            // Champ dans un cadre d'un autre site : seule la page y a accès, par son raccourci clavier.
            page.requestFocus()
            val now = SystemClock.uptimeMillis()
            listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).forEach { page.dispatchKeyEvent(KeyEvent(now, now, it, KeyEvent.KEYCODE_V, 0, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)) }
        }
    }

    // Gestes

    /** Un point de la vue, en part de sa largeur et de sa hauteur : la page le convertit dans sa propre échelle. */
    private fun point(page: View, x: Float, y: Float) = "${x / page.width.coerceAtLeast(1)},${y / page.height.coerceAtLeast(1)}"

    private inner class Gestures : GestureLayer(context, root) {
        private var top = 0f
        /** La page gère elle-même plusieurs doigts : un jeu, une carte. */
        private var multitouch = false
        private var busy = false

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    top = event.y
                    multitouch = false
                    val page = current.page
                    if (page != null && onPage(event)) page.evaluateJavascript("$MULTITOUCH(${point(page, event.x, event.y)})") { multitouch = it == "true" }
                }
                MotionEvent.ACTION_MOVE -> {
                    top = minOf(top, event.y)
                    if (event.y - top > dp(24)) showBar(true)
                }
            }
            return super.dispatchTouchEvent(event)
        }

        private fun onPage(event: MotionEvent) = fullscreen == null && panel == null && current.failure == null && event.y < stage.height

        override fun onRightClick(x: Float, y: Float) = rightClick(x, y)

        override fun onGrab(event: MotionEvent): Boolean {
            if (multitouch || current.page == null || !onPage(event)) return false
            busy = false
            onDrag(event)
            return true
        }

        override fun onDrag(event: MotionEvent) {
            val page = current.page ?: return
            if (busy || event.pointerCount < 2) return
            busy = true
            page.evaluateJavascript(select(page, event)) { busy = false }
        }

        override fun onDrop(event: MotionEvent, cancelled: Boolean) {
            val page = current.page ?: return
            if (cancelled || event.pointerCount < 2) return
            val (x, y) = event.getX(1) to event.getY(1)
            page.evaluateJavascript(select(page, event)) { result ->
                val text = BrowserTab.decode(result)
                if (text.isNotEmpty() && page === current.page && !closed) popup(x, y, null, listOf(item(R.string.copy) { context.copy(text) }))
            }
        }

        private fun select(page: View, event: MotionEvent) =
            "$SELECT(${point(page, event.getX(0), event.getY(0))},${point(page, event.getX(1), event.getY(1))})"
    }

    // Volets

    /** Volet à droite, pour les listes. Toucher à côté le ferme. */
    private inner class Panel(title: Int, footer: View?, private val fill: LinearLayout.() -> Unit) : FrameLayout(context) {
        private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        init {
            setOnClickListener { closePanel() }
            val side = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Ui.SURFACE)
                isClickable = true
                setPadding(dp(16), dp(16), dp(16), dp(12))
                addView(context.label(context.getString(title), 13f, Ui.GREY).apply { setPadding(dp(8), 0, 0, dp(8)) })
                addView(ScrollView(context).apply { addView(list) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                footer?.let { addView(it) }
            }
            val width = minOf(dp(420), root.width.takeIf { it > 0 } ?: dp(420))
            addView(side, LayoutParams(width, MATCH_PARENT, Gravity.END))
            side.translationX = width.toFloat()
            side.animate().translationX(0f).setDuration(180)
            refill()
        }

        fun refill() { list.removeAllViews(); list.fill() }
    }

    private fun openPanel(title: Int, footer: View?, fill: LinearLayout.() -> Unit) {
        stopEditing()
        closePanel()
        panel = Panel(title, footer, fill).also { root.addView(it) }
    }

    private fun closePanel() {
        val closing = panel ?: return
        panel = null
        closing.animate().alpha(0f).setDuration(150).withEndAction { root.removeView(closing) }
    }

    private fun openTabs() = openPanel(R.string.browser_tabs, context.button(context.getString(R.string.browser_new_tab)) { closePanel(); newTab() }) {
        tabs.toList().forEach { tab ->
            val icon = if (tab.blank) null else SiteIcons.get(context, tab.url)
            addView(row(icon, tab.name, null, R.string.browser_close_tab to { close(tab); panel?.refill() }, dim = tab !== current) { closePanel(); if (tab in tabs) display(tab) })
        }
    }

    private fun openFavorites() = openPanel(R.string.browser_favorites, null) {
        if (favorites.isEmpty()) addView(context.label(context.getString(R.string.browser_no_favorite), color = Ui.GREY).apply { setPadding(dp(8), dp(8), dp(8), dp(8)) })
        favorites.toList().forEach { favorite ->
            val remove = { favorites -= favorite; changed(); panel?.refill(); if (current.page == null) render() }
            addView(row(SiteIcons.get(context, favorite.url), favorite.title, describe(favorite.url), R.string.browser_favorite_remove to remove) { closePanel(); onArgument(favorite.url) })
        }
    }

    private fun openErrors() = openPanel(R.string.browser_errors, context.button(context.getString(R.string.browser_send)) { sendErrors() }) {
        val errors = current.errors
        if (errors.isEmpty()) addView(context.label(context.getString(R.string.browser_no_error), color = Ui.GREY).apply { setPadding(dp(8), dp(8), dp(8), dp(8)) })
        errors.forEach { text ->
            addView(context.label(text, 12f).apply { typeface = resources.getFont(R.font.jetbrains_mono); ellipsize = null; setPadding(dp(8), dp(8), dp(8), dp(8)) })
        }
    }

    private fun sendErrors() {
        val list = current.errors.joinToString("\n") { "- $it" }.ifEmpty { context.getString(R.string.browser_no_error) }
        context.copy(context.getString(R.string.browser_report, current.address, list))
        closePanel()
        shell.open(Apps.CLAUDE)
        shell.notice(context.getString(R.string.browser_sent))
    }

    private fun row(icon: Bitmap?, title: String, detail: String?, remove: Pair<Int, () -> Unit>? = null, dim: Boolean = false, action: () -> Unit) =
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(8), 0, 0, 0)
            background = surface(12f, Color.TRANSPARENT)
            setOnClickListener { action() }
            addView(ImageView(context).apply { if (icon != null) setImageBitmap(icon) else setImageResource(R.drawable.ic_browser_site) }, dp(24), dp(24))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(6), dp(8), dp(6))
                addView(context.label(title, color = if (dim) Ui.GREY else Ui.WHITE).apply { isSingleLine = true })
                if (detail != null && detail != title) addView(context.label(detail, 12f, Ui.GREY).apply { isSingleLine = true })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (remove != null) addView(icon(R.drawable.ic_browser_close, remove.first) { remove.second() }, dp(48), dp(48))
        }

    private fun icon(image: Int, description: Int, action: (View) -> Unit) = ImageView(context).apply {
        setImageResource(image)
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = context.getString(description)
        background = surface(24f, Color.TRANSPARENT)
        setOnClickListener(action)
    }

    // Adresses

    /** Ce qu'on tape dans la barre. */
    private fun go(text: String) {
        if (text.isBlank()) return
        if (OUTSIDE.containsMatchIn(text.trim())) return openOutside(Uri.parse(text.trim()), true, current)
        val address = destination(text) ?: return refuse()
        if (address == current.url) current.reload() else current.load(address)
    }

    private fun refuse() = shell.notice(context.getString(R.string.browser_refused))

    /** Une adresse ou un chemin s'ouvre, le reste devient une recherche. Null : adresse refusée. */
    private fun destination(text: String): String? {
        val typed = text.trim()
        return when {
            typed.startsWith("/") -> ProjectSite.address(typed)
            isWeb(typed) -> typed
            REFUSED.containsMatchIn(typed) -> null
            LOCAL.matches(typed) -> "http://$typed"
            else -> {
                val site = SITE.matchEntire(typed)
                when {
                    // « three.js » est une recherche, pas un site.
                    site == null || site.groupValues[1].lowercase() in NOT_SITES -> "https://duckduckgo.com/?q=" + Uri.encode(typed)
                    // Un port précisé est presque toujours un serveur de développement, sans chiffrement.
                    site.groupValues[2].isNotEmpty() -> "http://$typed"
                    else -> "https://$typed"
                }
            }
        }
    }

    fun isWeb(url: String) = Regex("https?://\\S+", RegexOption.IGNORE_CASE).matches(url)
    fun isLocal(host: String?) = host != null && (host == "localhost" || host.endsWith(".localhost") || host in listOf("::1", "[::1]", "0.0.0.0") || Regex("127(\\.\\d{1,3}){3}").matches(host))

    /** Ce qu'on montre d'une adresse : le nom du site, ou celui du projet. */
    fun describe(url: String): String {
        val uri = Uri.parse(url)
        return if (ProjectSite.owns(uri)) ProjectSite.label(uri) else uri.authority.orEmpty().substringAfterLast('@').removePrefix("www.")
    }

    private fun readableAddress(url: String) = ProjectSite.path(Uri.parse(url)) ?: url

    /** Le site sans ses sous-domaines. Sert seulement à choisir où s'ouvre un lien, jamais à autoriser quelque chose. */
    private fun siteOf(url: Uri): String {
        val host = url.host.orEmpty().lowercase()
        if (ProjectSite.owns(url) || isLocal(host) || Regex("[\\d.:\\[\\]]+").matches(host)) return host
        val parts = host.split(".")
        // « exemple.co.uk », « exemple.gouv.fr »
        val long = parts.size > 2 && parts.last().length == 2 && parts[parts.size - 2] in listOf("co", "com", "org", "net", "gov", "gouv", "ac", "edu")
        return parts.takeLast(if (long) 3 else 2).joinToString(".")
    }

    private fun appId(target: String) =
        "web-" + MessageDigest.getInstance("SHA-256").digest(target.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    /** Liens qui ne sont pas des pages : Claude, courriel, téléphone et applis d'Android. [touched] : l'utilisateur l'a voulu. */
    fun openOutside(link: Uri, touched: Boolean, from: BrowserTab) {
        val claude = link.scheme.equals("claude", true)
        val host = Uri.parse(if (from.blank) from.opener?.url.orEmpty() else from.url).host.orEmpty()
        // Après la connexion, la page de Claude rappelle l'appli toute seule.
        val official = CLAUDE_SITES.any { host == it || host.endsWith(".$it") }
        if (claude && (touched || official)) return shell.open(Apps.CLAUDE, link.toString())
        if (!touched) {
            if (!shows(from)) return
            return shell.notice(context.getString(if (claude) R.string.browser_leave_claude else R.string.browser_leave_app), context.getString(R.string.browser_open)) { openOutside(link, true, from) }
        }
        val asked = if (link.scheme.equals("intent", true)) runCatching { Intent.parseUri(link.toString(), Intent.URI_INTENT_SCHEME) }.getOrNull() else Intent(Intent.ACTION_VIEW, link)
        // Refaite à neuf : ni composant, ni sélecteur, ni droit de lecture glissés par la page.
        val intent = Intent(asked?.action ?: Intent.ACTION_VIEW, asked?.data).setPackage(asked?.`package`)
            .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = asked != null && intent.scheme?.lowercase() !in listOf("file", "content", "javascript") && launch(intent)
        if (opened) return
        val fallback = asked?.getStringExtra("browser_fallback_url")
        if (fallback != null && isWeb(fallback)) (if (from in tabs) from else current).load(fallback)
        else shell.notice(context.getString(R.string.browser_no_app))
    }

    fun openInChrome(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!launch(Intent(intent).setPackage("com.android.chrome")) && !launch(intent)) shell.notice(context.getString(R.string.browser_no_app))
    }

    private fun launch(intent: Intent) = try {
        shell.activity.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) { false } catch (_: SecurityException) { false }

    /** Cherche les sites lancés dans Linux : il partage le réseau du téléphone, ils répondent donc sur localhost. */
    private fun findLocals(then: (List<String>) -> Unit) {
        thread {
            val found = PORTS.parallelStream().filter { answers(it) }.collect(Collectors.toList()).map { "http://localhost:$it/" }
            shell.activity.runOnUiThread { if (!closed) then(found) }
        }
    }

    private fun answers(port: Int) = listOf("127.0.0.1", "[::1]").any { host ->
        runCatching {
            val connection = URL("http://$host:$port/").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            connection.connectTimeout = 300
            connection.readTimeout = 3000
            connection.instanceFollowRedirects = false
            try { connection.responseCode > 0 } finally { connection.disconnect() }
        }.getOrDefault(false)
    }

    // Enregistrement

    private fun changed() {
        if (bare || closed) return
        removeCallbacks(saver)
        postDelayed(saver, 500)
    }

    private fun save() {
        removeCallbacks(saver)
        val saved = tabs.filter { !it.blank }
        val json = JSONObject().put("current", saved.indexOf(current))
            .put("tabs", JSONArray(saved.map { JSONObject().put("url", it.url).put("title", it.title).put("phone", !it.desktop) }))
            .put("favorites", JSONArray(favorites.map { JSONObject().put("url", it.url).put("title", it.title) }))
        // Renommer évite un fichier à moitié écrit si KornLinux est coupé au mauvais moment.
        runCatching { File(store.path + ".tmp").apply { writeText(json.toString()); renameTo(store) } }
            .onFailure { shell.linux.log("Onglets : $it") }
    }

    private fun restore() {
        val json = runCatching { JSONObject(store.readText()) }.getOrDefault(JSONObject())
        fun list(name: String) = json.optJSONArray(name)?.let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it) } }.orEmpty().filter { isWeb(it.optString("url")) }
        list("favorites").forEach { favorites += Favorite(it.getString("url"), it.optString("title")) }
        list("tabs").forEach { tabs += BrowserTab(this, it.getString("url"), it.optString("title"), !it.optBoolean("phone")) }
        // La page de départ était affichée : elle revient, après les onglets gardés.
        if (json.optInt("current", -1) !in tabs.indices) tabs += BrowserTab(this)
        current = tabs[json.optInt("current", -1).takeIf { it in tabs.indices } ?: tabs.lastIndex]
    }

    private companion object {
        const val BAR = 48
        /** Pages gardées en mémoire, celle affichée comprise. */
        const val ALIVE = 4
        val PORTS = listOf(3000, 3001, 3002, 4000, 4173, 4200, 4321, 5000, 5173, 5174, 5500, 6006, 8000, 8080, 8081, 8888, 9000)
        val CLAUDE_SITES = listOf("claude.ai", "claude.com", "anthropic.com")

        val OUTSIDE = Regex("^(claude|mailto|tel|sms):\\S", RegexOption.IGNORE_CASE)
        val REFUSED = Regex("^(javascript|file|data|content|blob|about|filesystem|view-source|intent|chrome)\\s*:", RegexOption.IGNORE_CASE)
        val LOCAL = Regex("(localhost|\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9a-f:]+])(:\\d+)?([/?#]\\S*)?", RegexOption.IGNORE_CASE)
        val SITE = Regex("(?:[\\p{L}\\p{N}-]+\\.)+(\\p{L}{2,})(:\\d+)?(?:[/?#]\\S*)?")
        val NOT_SITES = setOf("js", "ts", "jsx", "tsx", "html", "css", "json", "txt", "php")

        /** Position dans la page d'un point donné en part de la vue, quelle que soit l'échelle. */
        const val AT = "var v=visualViewport,X=function(x){return v.offsetLeft+x*v.width},Y=function(y){return v.offsetTop+y*v.height};"
        const val SELECTION = "(function(){var e=document.activeElement;try{if(e&&e.type!='password'&&e.selectionStart!=e.selectionEnd)return e.value.substring(e.selectionStart,e.selectionEnd)}catch(x){}return getSelection().toString()})()"
        // shortcut: ne sélectionne pas dans les champs ni dans les cadres d'autres sites, le clavier du téléphone sait le faire.
        const val SELECT = "(function(a,b,c,d){${AT}var p=document.caretRangeFromPoint(X(a),Y(b)),q=document.caretRangeFromPoint(X(c),Y(d));" +
            "if(p&&q)getSelection().setBaseAndExtent(p.startContainer,p.startOffset,q.startContainer,q.startOffset);return getSelection().toString()})"
        const val MULTITOUCH = "(function(a,b){${AT}for(var e=document.elementFromPoint(X(a),Y(b));e;e=e.parentElement)if(e.tagName=='CANVAS'||getComputedStyle(e).touchAction=='none')return true;return false})"
        const val PASTE = "(function(a,b,text){${AT}var e=document.elementFromPoint(X(a),Y(b)),f=document.activeElement;e=e&&e.closest('input,textarea,[contenteditable]');" +
            "if(!e)return false;if(!f||f==document.body||!f.contains(e))e.focus();return document.execCommand('insertText',false,text)})"
        const val SHOW_FIELD = "(function(e){if(e&&e!=document.body&&e.scrollIntoViewIfNeeded)e.scrollIntoViewIfNeeded()})(document.activeElement)"
    }
}

/** Icônes des sites, dans le cache qu'Android vide s'il manque de place. */
object SiteIcons {
    private val memory = LruCache<String, Bitmap>(64)

    private fun file(context: Context, url: String) =
        File(context.cacheDir, "sites/" + Uri.parse(url).authority.orEmpty().lowercase().replace(Regex("[^a-z0-9.-]"), "_").take(200) + ".png")

    fun get(context: Context, url: String): Bitmap? {
        val file = file(context, url)
        return memory[file.name] ?: BitmapFactory.decodeFile(file.path)?.also { memory.put(file.name, it) }
    }

    fun put(context: Context, url: String, icon: Bitmap) {
        val file = file(context, url)
        memory.put(file.name, icon)
        thread { runCatching { file.parentFile!!.mkdirs(); file.outputStream().use { icon.compress(Bitmap.CompressFormat.PNG, 100, it) } } }
    }
}
