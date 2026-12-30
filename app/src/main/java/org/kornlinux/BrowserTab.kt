package org.kornlinux

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewRenderProcess
import android.webkit.WebViewRenderProcessClient
import android.widget.EditText
import android.widget.LinearLayout
import androidx.webkit.ScriptHandler
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/** Un onglet : son adresse, et sa page tant qu'elle est en mémoire. [opener] est l'onglet dont il vient. */
class BrowserTab(
    private val screen: BrowserScreen,
    var url: String = "",
    var title: String = "",
    /** Version ordinateur des sites : KornLinux est un PC. */
    var desktop: Boolean = true,
    var opener: BrowserTab? = null,
) {
    private val shell = screen.shell
    private val context = shell.activity
    var page: Page? = null
        private set
    /** Phrase à montrer à la place de la page. */
    var failure: Int? = null
        private set
    var shownAt = 0L
    /** Messages d'erreur de la page affichée. */
    val errors = mutableListOf<String>()

    private var history: Bundle? = null
    private var computer: ScriptHandler? = null
    /** Adresse de la page réellement affichée ; [url] peut encore être celle demandée. */
    private var arrivedUrl = ""
    private var failed = false
    private var unsafeHost: String? = null
    /** L'erreur HTTP de la page arrive parfois avant son début, qui vide la liste. */
    private var pageError: Pair<String, String>? = null
    /** Dernière page hors de la connexion Google, à rouvrir dans Chrome. */
    private var site = ""
    private var googleOffered = false

    /** Change à chaque page : les autorisations et les boîtes ne valent que pour elle. */
    private var visit = 0
    private val answers = mutableMapOf<String, Boolean>()
    private val boxes = mutableSetOf<AlertDialog>()
    private var boxCount = 0
    private var muted = false
    /** Fichiers rendus par la page, avec leur canal : sans référence, il pourrait être fermé en route. */
    private val blobs = mutableMapOf<Downloads.Part, WebMessagePort>()

    /** Hôtes de la page demandée et de la page affichée, lus hors du fil principal. */
    @Volatile private var askedHost = ""
    @Volatile private var shownHost = ""

    val blank get() = url.isEmpty() || url == "about:blank"
    val name get() = title.ifEmpty { if (blank) context.getString(R.string.browser_new_tab) else screen.describe(url) }
    /** Ce que l'on copie ou enregistre : un chemin pour un projet, jamais son adresse technique. */
    val address get() = ProjectSite.path(Uri.parse(url)) ?: url

    // Vie de la page

    fun load(address: String) {
        url = address
        title = ""
        history = null
        page?.loadUrl(address) ?: run { failure = null }
        screen.render()
    }

    fun reload() {
        page?.reload() ?: run { failure = null; screen.render() }
    }

    /** Crée la page si elle n'existe pas encore, ou si la mémoire l'a libérée. */
    fun wake() {
        if (page != null || url.isEmpty()) return
        val page = create()
        if (history?.let { page.restoreState(it) } == null) page.loadUrl(url)
        history = null
    }

    /** Libère la mémoire ; la page se rechargera quand on la montrera. */
    fun sleep() {
        val page = page ?: return
        history = Bundle().also { page.saveState(it) }
        destroy()
    }

    fun hide() {
        page?.onPause()
        page?.visibility = View.GONE
    }

    fun destroy() {
        boxes.toList().forEach { it.dismiss() }
        dropBlobs()
        page?.let {
            page = null
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
    }

    /** Fenêtre ouverte par une page : Android y charge lui-même l'adresse, et le lien avec la page d'origine est gardé. */
    private fun adopt(request: Message) {
        val page = create()
        page.touchedAt = opener?.page?.touchedAt ?: 0
        (request.obj as WebView.WebViewTransport).webView = page
        request.sendToTarget()
    }

    fun zoom() {
        page?.settings?.textZoom = (100 * shell.options.zoom * context.resources.configuration.fontScale).roundToInt()
    }

    fun switchDesktop() {
        desktop = !desktop
        page?.let { applyDesktop(it) }
        reload()
    }

    private fun applyDesktop(page: WebView) {
        page.settings.run {
            setUserAgentString(if (desktop) desktopAgent(context) else null)
            useWideViewPort = desktop
            loadWithOverviewMode = desktop
            // Sans cela, Android annonce toujours un mobile, quel que soit le nom donné au navigateur.
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                WebSettingsCompat.setUserAgentMetadata(this, if (desktop) desktopIdentity(context) else UserAgentMetadata.Builder().build())
            }
        }
        computer?.remove()
        computer = if (desktop && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
            WebViewCompat.addDocumentStartJavaScript(page, desktopScript(context), setOf("*")) else null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(): Page = Page(context).also { page ->
        this.page = page
        // Ni Android ni HyperOS ne doivent recolorer les sites.
        page.isForceDarkAllowed = false
        page.settings.apply {
            @Suppress("DEPRECATION") forceDark = WebSettings.FORCE_DARK_OFF
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false         // autorisé par défaut avec targetSdk 28
            allowContentAccess = false
            setSupportZoom(false)
            setSupportMultipleWindows(true)
        }
        // Refusés par défaut, mais beaucoup de connexions et de paiements intégrés en ont besoin, comme dans Chrome.
        CookieManager.getInstance().setAcceptThirdPartyCookies(page, true)
        applyDesktop(page)
        zoom()
        page.webViewClient = Client()
        page.webChromeClient = Chrome()
        page.onScrolled = { if (screen.current === this) screen.onScrolled(it) }
        page.setDownloadListener { address, agent, disposition, mime, _ ->
            if (SystemClock.uptimeMillis() - page.touchedAt < TOUCH_DELAY) download(address, disposition, mime, agent)
            else shell.notice(context.getString(R.string.browser_download_ask), context.getString(R.string.browser_download)) { download(address, disposition, mime, agent) }
            url = arrivedUrl
            // Un onglet ouvert seulement pour ce fichier n'a rien à montrer.
            if (blank && !address.startsWith("blob:") && (opener != null || screen.app.kind == Kind.BROWSER)) screen.post { screen.close(this) }
            else screen.onPage(this)
        }
        page.setWebViewRenderProcessClient(object : WebViewRenderProcessClient() {
            override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
                if (screen.shows(this@BrowserTab)) shell.notice(context.getString(R.string.browser_frozen), context.getString(R.string.browser_stop)) { renderer?.terminate() }
            }
            override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) {}
        })
    }

    /** Une page sans appui long d'Android : seul l'appui de 3 s ouvre un menu. */
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    class Page(context: Context) : WebView(context) {
        var onScrolled: (Int) -> Unit = {}
        var touchedAt = 0L

        override fun performLongClick() = true
        override fun onScrollChanged(left: Int, top: Int, oldLeft: Int, oldTop: Int) {
            super.onScrollChanged(left, top, oldLeft, oldTop)
            onScrolled(top - oldTop)
        }
        override fun onTouchEvent(event: MotionEvent): Boolean {
            touchedAt = SystemClock.uptimeMillis()
            return super.onTouchEvent(event)
        }
    }

    // Navigation

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val link = request.url
            return when (link.scheme?.lowercase()) {
                "http", "https" -> request.isForMainFrame && leaves(request)
                "about", "blob" -> false
                "data" -> request.isForMainFrame
                "javascript", "file", "content", "filesystem", null -> true
                else -> {
                    // Une publicité dans un cadre n'a pas à proposer d'ouvrir une appli.
                    if (request.isForMainFrame || request.hasGesture()) screen.openOutside(link, request.hasGesture(), this@BrowserTab)
                    if (opener != null && blank) screen.post { screen.close(this@BrowserTab) }
                    true
                }
            }
        }

        /** Appli web : un lien vers un autre site va dans le navigateur, sauf s'il sert à se connecter. */
        private fun leaves(request: WebResourceRequest): Boolean {
            val link = request.url
            if (screen.app.kind != Kind.WEB || screen.isHome(link) || isLogin(link)) return false
            if (opener != null && blank) screen.post { screen.close(this@BrowserTab) }
            else if (request.isRedirect || !request.hasGesture() || !screen.isHome(Uri.parse(url))) return false
            // Plus tard : cet écran va être caché, et la page attend encore notre réponse.
            screen.post { shell.open(Apps.BROWSER, link.toString()) }
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val host = request.url.host.orEmpty()
            if (request.isForMainFrame) askedHost = host
            if (!ProjectSite.owns(request.url)) return null
            // Un autre site ne doit pas pouvoir charger les fichiers d'un projet.
            return if (host == askedHost || host == shownHost) ProjectSite.serve(request) else ProjectSite.missing()
        }

        override fun onPageStarted(view: WebView, address: String, icon: Bitmap?) {
            url = address
            shownHost = Uri.parse(address).host.orEmpty()
            failed = false
            errors.clear()
            pageError?.let { (page, text) -> if (page == address) errors += text }
            visit++
            answers.clear()
            boxCount = 0
            muted = false
            boxes.toList().forEach { it.dismiss() }
            dropBlobs()
            screen.onErrors(this@BrowserTab)
            screen.onPage(this@BrowserTab, started = true)
        }

        override fun doUpdateVisitedHistory(view: WebView, address: String, isReload: Boolean) {
            url = address
            arrivedUrl = address
            val host = Uri.parse(address).host.orEmpty()
            shownHost = host
            if (host != GOOGLE_LOGIN) {
                googleOffered = false
                if (screen.isWeb(address) && !ProjectSite.owns(Uri.parse(address))) site = address
            } else if (!googleOffered && screen.shows(this@BrowserTab)) {
                googleOffered = true
                // Google refuse les navigateurs intégrés. La page de départ, elle, pourra aller au bout dans Chrome.
                val start = site.ifEmpty { opener?.site?.ifEmpty { null } ?: address }
                shell.notice(context.getString(R.string.browser_google), context.getString(R.string.browser_chrome)) { screen.openInChrome(start) }
            }
            screen.onPage(this@BrowserTab)
        }

        override fun onPageCommitVisible(view: WebView, address: String) {
            view.evaluateJavascript(DOWNLOAD_HELP, null)
            // Vieille WebView : la page n'a pas pu être préparée avant son affichage.
            if (desktop && computer == null) view.evaluateJavascript(desktopScript(context), null)
            arrived()
        }

        override fun onPageFinished(view: WebView, address: String) {
            pageError = null
            unsafeHost = null
            arrived()
            if (!failed) screen.landed(address)
            screen.onPage(this@BrowserTab)
        }

        /** La nouvelle page est là : le message de panne peut partir. */
        private fun arrived() {
            if (failed || failure == null) return
            failure = null
            if (screen.current === this@BrowserTab) screen.render()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            note("${error.description} — ${request.url}")
            if (!request.isForMainFrame) return
            failed = true
            fail(when {
                request.url.host == unsafeHost -> R.string.browser_unsafe
                screen.isLocal(request.url.host) -> R.string.browser_local_stopped
                else -> R.string.browser_unreachable
            })
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            // Beaucoup de sites n'ont pas d'icône : ce n'est pas une erreur de la page.
            if (request.url.path == "/favicon.ico") return
            val text = "HTTP ${response.statusCode} — ${request.url}"
            if (request.isForMainFrame) pageError = request.url.toString() to ProjectSite.readable(text)
            note(text)
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val host = Uri.parse(error.url).host
            if (screen.isLocal(host)) return handler.proceed()
            unsafeHost = host
            note("Certificat refusé — ${error.url}")
            handler.cancel()
        }

        override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String?) {
            val user = field(context.getString(R.string.browser_user), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            val password = field(context.getString(R.string.browser_password), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            box(host, context.getString(R.string.browser_login), R.string.browser_enter, R.string.cancel, listOf(user, password)) { agreed ->
                if (agreed) handler.proceed(user.text.toString(), password.text.toString()) else handler.cancel()
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            shell.linux.log("Page arrêtée : $url, plantage ${detail.didCrash()}")
            if (view !== page) { view.destroy(); return true }
            val visible = screen.shows(this@BrowserTab)
            screen.exitFullscreen()
            destroy()
            // Cachée, elle se rechargera toute seule quand on la montrera.
            if (visible) fail(R.string.browser_crashed)
            return true
        }
    }

    private fun fail(message: Int) {
        failure = message
        if (screen.current === this) screen.render()
    }

    private fun note(text: String) {
        val clean = ProjectSite.readable(text).take(2000)
        if (clean in errors) return
        errors += clean
        if (errors.size > 200) errors.removeAt(0)
        screen.onErrors(this)
    }

    // Demandes de la page

    private inner class Chrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView, value: Int) = screen.onProgress(this@BrowserTab, value)

        override fun onReceivedTitle(view: WebView, text: String?) {
            // Sans titre, Android donne l'adresse technique.
            title = text.orEmpty().takeIf { !ProjectSite.owns(Uri.parse(url)) || ".projet.korn" !in it }.orEmpty()
            screen.onPage(this@BrowserTab)
        }

        override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
            if (icon != null) SiteIcons.put(context, url, icon)
        }

        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            if (message.messageLevel() in listOf(ConsoleMessage.MessageLevel.ERROR, ConsoleMessage.MessageLevel.WARNING)) {
                note(message.message() + message.sourceId().orEmpty().let { if (it.isEmpty()) "" else "\n$it:${message.lineNumber()}" })
            }
            return true
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, result: Message): Boolean {
            if (!isUserGesture) return false
            val tab = BrowserTab(screen, desktop = desktop, opener = this@BrowserTab)
            tab.adopt(result)
            screen.add(tab)
            return true
        }

        // Jamais tout de suite : la page qui appelle ne doit pas être détruite pendant son propre appel.
        override fun onCloseWindow(window: WebView) { screen.post { screen.close(this@BrowserTab) } }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) = screen.enterFullscreen(view, callback)
        override fun onHideCustomView() = screen.exitFullscreen()

        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            val types = params.acceptTypes.orEmpty().flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotEmpty() }
                .map { if (it.startsWith(".")) MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.drop(1).lowercase()) ?: "*/*" else it }.distinct()
            val intent = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(types.singleOrNull() ?: "*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
            if (types.size > 1 && "*/*" !in types) intent.putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            try {
                shell.startForResult(intent) { code, data ->
                    val clip = data?.clipData
                    val files = if (clip != null) (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } else listOfNotNull(data?.data)
                    // Une appli piégée pourrait répondre avec un fichier privé de KornLinux.
                    val safe = files.filter { it.scheme == "content" && !it.authority.orEmpty().substringAfterLast('@').startsWith(context.packageName) }
                    callback.onReceiveValue(safe.toTypedArray().takeIf { code == Activity.RESULT_OK && it.isNotEmpty() })
                }
            } catch (_: ActivityNotFoundException) {
                callback.onReceiveValue(null)
                shell.notice(context.getString(R.string.browser_no_picker))
            }
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            val needs = Need.entries.filter { it.resource in request.resources }
            if (needs.isEmpty()) return request.deny()
            permit(request.origin, needs) { if (it) request.grant(needs.map { need -> need.resource }.toTypedArray()) else request.deny() }
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) =
            permit(Uri.parse(origin), listOf(Need.POSITION)) { callback.invoke(origin, it, false) }

        override fun onJsAlert(view: WebView, address: String, message: String, result: JsResult) =
            dialog(address, message, R.string.browser_ok, null, result)

        override fun onJsConfirm(view: WebView, address: String, message: String, result: JsResult) =
            dialog(address, message, R.string.browser_ok, R.string.cancel, result)

        override fun onJsBeforeUnload(view: WebView, address: String, message: String?, result: JsResult) =
            dialog(address, context.getString(R.string.browser_unload), R.string.browser_leave, R.string.browser_stay, result)

        override fun onJsPrompt(view: WebView, address: String, message: String, value: String?, result: JsPromptResult): Boolean {
            val field = field("", InputType.TYPE_CLASS_TEXT).apply { setText(value) }
            box(screen.describe(address), message, R.string.browser_ok, R.string.cancel, listOf(field)) { if (it) result.confirm(field.text.toString()) else result.cancel() }
            return true
        }

        private fun dialog(address: String, message: String, yes: Int, no: Int?, result: JsResult): Boolean {
            box(screen.describe(address), message, yes, no) { if (it) result.confirm() else result.cancel() }
            return true
        }
    }

    /** Ce qu'un site peut demander, et la permission d'Android qu'il faut en plus. */
    private enum class Need(val resource: String, val label: Int, val permission: String?) {
        CAMERA(PermissionRequest.RESOURCE_VIDEO_CAPTURE, R.string.browser_camera, Manifest.permission.CAMERA),
        MICRO(PermissionRequest.RESOURCE_AUDIO_CAPTURE, R.string.browser_micro, Manifest.permission.RECORD_AUDIO),
        PROTECTED(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID, R.string.browser_protected, null),
        POSITION("", R.string.browser_position, Manifest.permission.ACCESS_FINE_LOCATION),
    }

    private fun permit(origin: Uri, needs: List<Need>, then: (Boolean) -> Unit) {
        val asked = visit
        val key = "$origin $needs"
        answers[key]?.let { return then(it) }
        if (!screen.shows(this)) return then(false)
        val site = screen.describe(origin.toString())
        val things = needs.joinToString(context.getString(R.string.browser_and)) { context.getString(it.label) }
        box(site, context.getString(R.string.browser_permission, site, things), R.string.browser_allow, R.string.browser_deny) { agreed ->
            if (!agreed) {
                if (asked == visit) answers[key] = false
                return@box then(false)
            }
            askAndroid(needs.mapNotNull { it.permission }) { granted ->
                if (asked == visit) answers[key] = granted
                then(granted && asked == visit)
                if (!granted) shell.notice(context.getString(R.string.browser_android_denied, things), context.getString(R.string.browser_android_settings)) {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                }
            }
        }
    }

    private fun askAndroid(permissions: List<String>, then: (Boolean) -> Unit) {
        val first = permissions.firstOrNull() ?: return then(true)
        shell.requestPermission(first) { granted ->
            // Android permet de ne donner qu'une position approximative, ce qui suffit.
            val approximate = first == Manifest.permission.ACCESS_FINE_LOCATION &&
                context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (granted || approximate) askAndroid(permissions.drop(1), then) else then(false)
        }
    }

    private fun field(hint: String, type: Int) = EditText(context).apply {
        this.hint = hint
        inputType = type
        imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }

    /** Boîte de la page ; la fermer autrement que par [yes] vaut refus. Une page cachée n'en montre pas. */
    private fun box(title: String, text: String, yes: Int, no: Int?, fields: List<EditText> = emptyList(), answer: (Boolean) -> Unit) {
        if (muted || !screen.shows(this)) return answer(false)
        var agreed = false
        val builder = AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton(yes) { _, _ -> agreed = true }
        if (no != null) builder.setNegativeButton(no, null)
        // Une page qui en ouvre sans fin ne doit pas bloquer tout KornLinux.
        if (++boxCount > 3) builder.setNeutralButton(R.string.browser_mute) { _, _ -> muted = true }
        if (fields.isNotEmpty()) builder.setView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            fields.forEach { addView(it) }
        })
        val dialog = builder.create()
        dialog.setOnDismissListener { boxes -= dialog; answer(agreed) }
        if (fields.isNotEmpty()) dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        boxes += dialog
        dialog.present()
        fields.firstOrNull()?.requestFocus()
    }

    // Téléchargements

    /** Télécharge [address]. [hinted] : la page a pu donner un nom au fichier, avec l'attribut « download » d'un lien. */
    fun download(address: String, disposition: String? = null, mime: String? = null, agent: String? = null, hinted: Boolean = true) {
        val page = page
        val blob = address.startsWith("blob:")
        fun start(name: String?) {
            if (!blob) return Downloads.fetch(shell, address, name, disposition, mime, agent ?: page?.settings?.userAgentString.orEmpty(), url)
            if (page != null && page === this.page) saveBlob(page, address, name, mime)
        }
        if (page != null && hinted && (blob || address.startsWith("data:"))) page.evaluateJavascript(DOWNLOAD_NAME) { start(decode(it).ifEmpty { null }) }
        else start(null)
    }

    /** Un « blob: » n'existe que dans sa page : elle le rend morceau par morceau, par un canal privé que les sites ne voient pas. */
    private fun saveBlob(page: WebView, address: String, name: String?, mime: String?) {
        Downloads.started(shell)
        val retry = { download(address, hinted = false) }
        val part = runCatching { Downloads.Part(shell.linux) }.getOrElse { return Downloads.failed(shell, it, retry) }
        val key = UUID.randomUUID().toString()
        val (mine, theirs) = page.createWebMessageChannel()
        blobs[part] = mine
        var type = mime
        mine.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                if (part !in blobs) return
                try {
                    val data = message.data.orEmpty()
                    if (data == "!") throw IOException("La page n'a pas rendu le fichier")
                    if (data.isEmpty()) {
                        val file = part.finish(name ?: Downloads.guess("https://a/fichier", null, type))
                        blobs.remove(part)?.close()
                        return Downloads.done(shell, file)
                    }
                    // Le premier message donne le type du fichier, les suivants son contenu.
                    if (data.startsWith("=")) type = data.drop(1).substringBefore(";").ifEmpty { type }
                    else part.write(Base64.decode(data, Base64.DEFAULT))
                    port.postMessage(WebMessage(""))
                } catch (e: Exception) {
                    blobs.remove(part)?.close()
                    part.cancel()
                    Downloads.failed(shell, e, retry)
                }
            }
        })
        page.evaluateJavascript(
            """(function(){
                addEventListener('message', function listen(e) {
                    if (e.data !== '$key') return;
                    e.stopImmediatePropagation();
                    removeEventListener('message', listen, true);
                    var port = e.ports[0], failed = function() { port.postMessage('!') };
                    fetch(${JSONObject.quote(address)}).then(function(r) { return r.blob() }).then(function(blob) {
                        var at = 0, next = function() {
                            if (at >= blob.size) return port.postMessage('');
                            var reader = new FileReader();
                            reader.onload = function() { port.postMessage(reader.result.split(',')[1]) };
                            reader.onerror = failed;
                            reader.readAsDataURL(blob.slice(at, at += 786432));
                        };
                        port.onmessage = next;
                        port.postMessage('=' + blob.type);
                    }).catch(failed);
                }, true);
            })()"""
        ) { if (page === this.page) page.postWebMessage(WebMessage(key, arrayOf(theirs)), Uri.parse("*")) }
    }

    /** La page s'en va avec ses « blob: » : les fichiers à moitié écrits aussi. */
    private fun dropBlobs() {
        if (blobs.isEmpty()) return
        blobs.forEach { (part, port) -> port.close(); part.cancel() }
        blobs.clear()
        shell.notice(context.getString(R.string.browser_download_failed))
    }

    companion object {
        private const val GOOGLE_LOGIN = "accounts.google.com"
        /** Largeur d'une page en plein écran, comme sur un petit ordinateur portable. */
        private const val DESKTOP_WIDTH = 1200
        /** Un téléchargement lancé plus longtemps après le dernier toucher demande d'abord. */
        private const val TOUCH_DELAY = 5000

        private val LOGIN = Regex(
            "(^|[./_-])(login|log-in|signin|sign-in|sign_in|signup|oauth2?|authorize|auth|sso|saml2?|openid|accounts?|idp|connexion|passport)([./?_-]|$)" +
                "|[?&](client_id|redirect_uri|samlrequest|return_to)=",
            RegexOption.IGNORE_CASE,
        )
        fun isLogin(url: Uri) = LOGIN.containsMatchIn("${url.host}${url.path}?${url.encodedQuery.orEmpty()}")

        private fun chromeVersion(context: Context) =
            Regex("Chrome/([\\d.]+)").find(WebSettings.getDefaultUserAgent(context))?.groupValues?.get(1) ?: "140.0.0.0"

        private fun desktopAgent(context: Context) =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/${chromeVersion(context)} Safari/537.36"

        /** La même identité, pour les sites qui la demandent à la façon moderne. */
        private fun desktopIdentity(context: Context): UserAgentMetadata {
            val version = chromeVersion(context)
            fun brand(name: String, full: String) =
                UserAgentMetadata.BrandVersion.Builder().setBrand(name).setMajorVersion(full.substringBefore('.')).setFullVersion(full).build()
            return UserAgentMetadata.Builder()
                .setBrandVersionList(listOf(brand("Chromium", version), brand("Not A(Brand", "99.0.0.0")))
                .setFullVersion(version).setPlatform("Linux").setPlatformVersion("").setArchitecture("x86").setBitness(64).setModel("").setMobile(false)
                .build()
        }

        /**
         * Donne à la page une largeur d'ordinateur, même si elle demande celle d'un téléphone. L'échelle est fixe : sur une moitié
         * d'écran, la page a une moitié de largeur, comme une fenêtre de PC.
         */
        private fun desktopScript(context: Context): String {
            val screen = context.resources.displayMetrics.run { maxOf(widthPixels, heightPixels) / density }
            val scale = "%.3f".format(Locale.ROOT, (screen / DESKTOP_WIDTH).coerceAtMost(1f))
            return DESKTOP_SCRIPT.replace("SCALE", scale)
        }
        private const val DESKTOP_SCRIPT = """(function(){
            Object.defineProperty(Navigator.prototype, 'platform', {configurable: true, enumerable: true, get: function() { return 'Linux x86_64' }});
            if (window !== top) return;
            var wanted = 'width=device-width,initial-scale=SCALE', fix = function() {
                document.querySelectorAll('meta[name=viewport i]').forEach(function(m) { if (m.content !== wanted) m.content = wanted });
            }, watch = new MutationObserver(fix);
            fix();
            watch.observe(document, {childList: true, subtree: true});
            addEventListener('DOMContentLoaded', function() {
                watch.disconnect();
                fix();
                if (document.head) watch.observe(document.head, {childList: true, subtree: true, attributeFilter: ['content']});
            });
        })()"""

        /** Un texte rendu par evaluateJavascript arrive en JSON. */
        fun decode(json: String?) = runCatching { JSONTokener(json).nextValue() as? String }.getOrNull().orEmpty()

        /**
         * Android ne transmet pas le nom donné par « download », et beaucoup de pages révoquent leur « blob: » dès le clic :
         * on retient le nom et on retarde la révocation.
         */
        private const val DOWNLOAD_HELP = """(function(){
            var key = Symbol.for('korn');
            if (window[key]) return;
            var last = window[key] = {name: '', at: 0}, keep = function(name) { last.name = String(name); last.at = Date.now() };
            var revoke = URL.revokeObjectURL;
            URL.revokeObjectURL = function(url) { setTimeout(function() { revoke.call(URL, url) }, 10000) };
            var link = HTMLAnchorElement.prototype, own = Object.getOwnPropertyDescriptor(link, 'download');
            Object.defineProperty(link, 'download', {configurable: true, enumerable: true, get: own.get, set: function(name) { keep(name); own.set.call(this, name) }});
            addEventListener('click', function(e) {
                var a = e.target.closest && e.target.closest('a[download]');
                if (a && a.download) keep(a.download);
            }, true);
        })()"""
        private const val DOWNLOAD_NAME = "(function(o){return o&&Date.now()-o.at<10000?o.name:''})(window[Symbol.for('korn')])"
    }
}
