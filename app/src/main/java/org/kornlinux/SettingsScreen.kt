package org.kornlinux

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.format.DateFormat
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.io.File
import java.time.LocalDate
import java.util.Date
import kotlin.concurrent.thread

/** Les réglages : une page qui défile, redessinée à chaque retour pour toujours montrer l'état réel du téléphone. */
@SuppressLint("ViewConstructor", "UseSwitchCompatOrMaterialCode")
class SettingsScreen(shell: Shell, app: App, argument: String?) : Screen(shell, app) {
    private val linux = shell.linux
    private val options = shell.options
    private val activity = shell.activity
    private val trash = linux.file("/root/.local/share/Trash")

    private val pages = FrameLayout(context)
    private val main = column()
    private val status = LinearLayout(context)
    private val onWork = { showWork(); if (Work.text == null) { measure(); refresh() } }

    /** Place prise, dans l'ordre de l'écran ; vide pendant le calcul. */
    private var sizes = emptyList<Long>()
    private var measuring = false
    private var claude: String? = null

    init {
        status.gravity = Gravity.CENTER_VERTICAL
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(pages, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(status)
        })
        push(main)
        refresh()
        measure()
        showWork()
        Work.listeners += onWork
    }

    override fun onShow() = refresh()

    /** Retour d'un écran d'Android ou d'une fenêtre : un accord a pu être donné ou refusé. */
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) refresh()
    }

    override fun onBack() {
        if (pages.childCount == 1) return shell.close(this)
        pages.removeViewAt(pages.childCount - 1)
        pages.getChildAt(pages.childCount - 1).visibility = VISIBLE
    }

    override fun onClose() { Work.listeners -= onWork }

    // La page

    private fun refresh() {
        main.removeAllViews()
        main.title(app.name)
        if (System.currentTimeMillis() - options.lastBackup > 7 * 24 * 3600_000L)
            main.row(s(R.string.settings_backup_reminder), "${lastBackup()} ${s(R.string.settings_backup_reminder_detail)}", ::backup).apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_error, 0, 0, 0)
                compoundDrawablePadding = dp(16)
            }

        main.group(R.string.settings_display)
        main.sizeChoice()
        main.toggle(R.string.settings_sharp, s(R.string.settings_sharp_detail), options.sharp) {
            options.sharp = it
            shell.notice(s(R.string.settings_reopen))
        }

        main.group(R.string.settings_apps)
        main.row(s(R.string.settings_update), s(R.string.settings_update_detail), ::update)
        val version = claude
        if (sizes.isEmpty()) main.row(s(R.string.settings_claude), "…")
        else if (version == null) main.row(s(R.string.settings_claude), s(R.string.settings_claude_missing))
        else main.row(s(R.string.settings_claude), s(R.string.settings_claude_version, version), ::chooseClaude)
        main.row(s(R.string.settings_isolation))

        main.group(R.string.settings_files)
        main.storage()
        main.row(s(R.string.settings_clean), s(R.string.settings_clean_detail), ::clean)
        main.row(s(R.string.settings_backup), "${s(R.string.settings_backup_detail)} ${lastBackup()}", ::backup)
        main.row(s(R.string.settings_restore), s(R.string.settings_restore_detail), ::restore)
        main.row(s(R.string.settings_reset), s(R.string.settings_reset_detail), ::reset)

        main.group(R.string.settings_performance)
        main.background()
        main.toggle(R.string.settings_boost, s(R.string.settings_boost_detail), options.performance, ::boost)
        if (options.performance && Performance.state(context) != Performance.State.READY)
            main.row(s(R.string.settings_boost_waiting)) { boost(true) }

        main.group(R.string.settings_modes)
        main.toggle(R.string.settings_focus, s(R.string.settings_focus_detail), options.focus, ::focus)
        if (options.focus && !Modes.canFocus(context)) main.row(s(R.string.settings_focus_waiting), action = ::askFocus)
        main.toggle(R.string.settings_locked, s(R.string.settings_locked_detail), options.locked) {
            options.locked = it
            if (it) Modes.lock(shell) else Modes.unlock(shell)
        }
        if (options.locked && Performance.state(context) != Performance.State.READY)
            main.row(s(R.string.settings_locked_shizuku), s(R.string.settings_locked_shizuku_detail)) {
                if (Performance.state(context) == Performance.State.REFUSED) Performance.request { granted -> refresh(); if (granted) Modes.lock(shell) }
                else openShizuku()
            }
        main.toggle(R.string.settings_keyboard, s(R.string.settings_keyboard_detail), options.smallKeyboard) {
            options.smallKeyboard = it
            if (it) SmallKeyboard.activate(shell) else SmallKeyboard.stop(shell)
        }
        if (options.smallKeyboard && !SmallKeyboard.isActive(context)) main.row(s(R.string.settings_keyboard_waiting)) { SmallKeyboard.activate(shell) }
        if (options.smallKeyboard) {
            main.toggle(R.string.settings_correction, s(R.string.settings_correction_detail), options.correction) { options.correction = it; refresh() }
            val kept = File(context.filesDir, KeyboardService.KEPT)
            if (options.correction && kept.exists()) main.row(s(R.string.settings_correction_forget), s(R.string.settings_correction_forget_detail)) { kept.delete(); refresh() }
        }
        main.row(s(R.string.settings_exit), s(R.string.settings_exit_detail), ::exit)

        main.group(R.string.settings_about)
        main.row(s(R.string.settings_version, BuildConfig.VERSION_NAME), s(R.string.settings_version_detail))
        main.row(s(R.string.settings_journal), s(R.string.settings_journal_detail)) {
            context.copy(linux.journal())
            shell.notice(s(R.string.settings_journal_copied))
        }
        main.row(s(R.string.settings_licenses), s(R.string.settings_licenses_detail), ::showLicenses)
    }

    /** Ce qui empêche HyperOS et Android d'arrêter KornLinux en arrière-plan. */
    private fun LinearLayout.background() {
        val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        if (KeepAlive.isUnrestricted(context)) row(s(R.string.settings_battery), s(R.string.settings_allowed))
        else row(s(R.string.settings_battery), s(R.string.settings_battery_detail)) {
            launch(KeepAlive.unrestrictedRequest(context), Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), details)
        }
        if (Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) {
            if (autostart() == true) row(s(R.string.settings_autostart), s(R.string.settings_allowed))
            else row(s(R.string.settings_autostart), s(R.string.settings_autostart_detail)) {
                launch(Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")), details)
            }
        }
        val limited = ProcessLimit.applies(context)
        if (Performance.state(context) == Performance.State.READY && (limited || options.unlimited))
            toggle(R.string.settings_limit, s(R.string.settings_limit_toggle), !limited) { on ->
                options.unlimited = on
                val done = { error: String? -> refresh(); if (error != null) ProcessLimit.ask(shell) }
                if (on) Performance.lift(shell, done) else Performance.restore(shell, done)
            }
        else if (limited) row(s(R.string.settings_limit), s(R.string.settings_limit_detail)) { ProcessLimit.ask(shell) }
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) row(s(R.string.settings_limit), s(R.string.settings_limit_lifted))
        if (!context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
            row(s(R.string.settings_notifications), s(R.string.settings_notifications_detail)) {
                launch(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName), details)
            }
    }

    /** Démarrage automatique de HyperOS (10008), absent de l'API d'Android : null si le téléphone ne veut pas répondre. */
    private fun autostart(): Boolean? = runCatching {
        AppOpsManager::class.java.getMethod("checkOpNoThrow", Int::class.java, Int::class.java, String::class.java)
            .invoke(context.getSystemService(AppOpsManager::class.java), 10008, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
    }.getOrNull()

    /** Calcule la place prise et la version de Claude, en arrière-plan. */
    private fun measure() {
        if (measuring) return
        measuring = true
        thread {
            val projects = folderSize(linux.projects)
            val downloads = folderSize(linux.downloads)
            val deleted = folderSize(trash)
            val total = folderSize(context.dataDir)
            val version = runCatching { Claude.currentVersion(linux) }.getOrNull()
            activity.runOnUiThread {
                measuring = false
                sizes = listOf((total - projects - downloads - deleted).coerceAtLeast(0), projects, downloads, deleted, context.filesDir.usableSpace)
                claude = version
                refresh()
            }
        }
    }

    /** Le travail en cours, en bas de l'écran. */
    private fun showWork() {
        val text = Work.text
        status.visibility = if (text == null) GONE else VISIBLE
        if (text == null) return
        if (status.tag != text) {
            status.tag = text
            status.removeAllViews()
            status.addView(context.label(text, 15f * options.zoom))
            status.addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(16); marginEnd = dp(16) })
            if (Work.cancellable) status.addView(context.button(s(R.string.cancel)) { Work.cancel() })
        }
        (status.getChildAt(1) as ProgressBar).apply {
            isIndeterminate = Work.progress < 0
            progress = (Work.progress * 100).toInt()
        }
    }

    // Mises à jour

    private fun update() {
        if (Work.isBusy(shell)) return
        if (isClaudeOpen()) activity.confirm(s(R.string.settings_update_claude_open), s(R.string.settings_continue), ::startUpdate) else startUpdate()
    }

    private fun startUpdate() {
        val restart = isClaudeOpen()
        Work.start(shell, s(R.string.settings_updating), work = {
            synchronized(Linux.aptLock) {
                // Sans cette option, apt dit que tout va bien même sans Internet.
                linux.apt("update", "-o", "APT::Update::Error-Mode=any") { Work.step(it * 0.1f) }
                // Accepte les nouvelles dépendances d'une mise à jour, mais ne supprime jamais rien, contrairement à dist-upgrade.
                linux.apt("upgrade", "--with-new-pkgs") { Work.step(0.1f + it * 0.9f) }
            }
        }) { result ->
            result.onSuccess { shell.notice(s(if (restart) R.string.settings_updated_restart else R.string.settings_updated)) }
                .onFailure { failed(it, R.string.settings_update_failed, ::update) }
        }
    }

    private fun chooseClaude() = Work.start(shell, s(R.string.settings_claude_searching), work = { Claude.versions(linux) }) { result ->
        // Rangées de la plus récente à la plus ancienne : seules celles d'après la version installée sont « précédentes ».
        val older = result.getOrDefault(emptyList()).dropWhile { it != claude }.drop(1)
        when {
            result.isFailure -> shell.notice(s(R.string.settings_claude_search_failed), s(R.string.settings_retry), ::chooseClaude)
            older.isEmpty() -> shell.notice(s(R.string.settings_claude_no_version))
            else -> AlertDialog.Builder(activity).setTitle(R.string.settings_claude_choose)
                .setItems(older.toTypedArray()) { _, i ->
                    activity.confirm(s(R.string.settings_claude_confirm, older[i]), s(R.string.settings_claude_replace)) { installClaude(older[i]) }
                }
                .setNegativeButton(R.string.cancel, null).create().present()
        }
    }

    private fun installClaude(version: String) {
        val done = if (isClaudeOpen()) R.string.settings_claude_installed_restart else R.string.settings_claude_installed
        Work.start(shell, s(R.string.settings_claude_installing, version), work = { Claude.installVersion(linux, version) }) { result ->
            result.onSuccess { shell.notice(s(done, version)) }.onFailure { failed(it, R.string.settings_claude_failed_version) { installClaude(version) } }
        }
    }

    /** Une appli ouverte reste attachée à la fenêtre, même cachée. */
    private fun isClaudeOpen(view: View = activity.window.decorView): Boolean =
        view is Screen && view.app.kind == Kind.CLAUDE || view is ViewGroup && (0 until view.childCount).any { isClaudeOpen(view.getChildAt(it)) }

    // Stockage et sauvegarde

    private fun clean() {
        if (Work.isBusy(shell)) return
        // Le cache est commun à toutes les pages ouvertes par KornLinux ; les connexions aux sites sont gardées.
        runCatching { WebView(context).apply { clearCache(true); destroy() } }.onFailure { linux.log("Cache du navigateur : $it") }
        Work.start(shell, s(R.string.settings_cleaning), work = {
            synchronized(Linux.aptLock) { linux.apt("clean") {} }
            erase(Backup.folder(context))
            folderSize(trash)
        }) { result ->
            result.onSuccess { size ->
                if (size == 0L) shell.notice(s(R.string.settings_cleaned))
                else activity.confirm(s(R.string.settings_trash_question, format(size)), s(R.string.settings_trash_empty), ::emptyTrash)
            }.onFailure { shell.notice(s(R.string.settings_clean_failed), s(R.string.settings_retry), ::clean) }
        }
    }

    private fun emptyTrash() = Work.start(shell, s(R.string.settings_cleaning), work = { FileWork(linux).emptyTrash() }) { result ->
        result.onSuccess { shell.notice(s(R.string.settings_cleaned)) }
            .onFailure { shell.notice(s(R.string.settings_clean_failed), s(R.string.settings_retry), ::emptyTrash) }
    }

    private fun backup() {
        pick(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip").putExtra(Intent.EXTRA_TITLE, "KornLinux ${LocalDate.now()}.zip")) { uri ->
            Work.start(shell, s(R.string.settings_backup_running), cancellable = true, work = { Backup.save(context, linux, options, uri) }) { result ->
                result.onSuccess { missing ->
                    if (missing == 0) shell.notice(s(R.string.settings_backup_done))
                    else shell.notice(s(R.string.settings_backup_partial, missing), s(R.string.copy_log)) { context.copy(linux.journal()) }
                }.onFailure {
                    if (it is Work.Cancelled) shell.notice(s(R.string.settings_backup_cancelled)) else failed(it, R.string.settings_backup_failed, ::backup)
                }
            }
        }
    }

    private fun restore() {
        if (Work.isBusy(shell)) return
        activity.confirm(s(R.string.settings_restore_warning), s(R.string.settings_restore_choose)) {
            // Tous les types : certains stockages en ligne ne reconnaissent pas un zip.
            pick(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")) { uri ->
                Work.start(shell, s(R.string.settings_restore_running), cancellable = true, work = {
                    Backup.read(context, linux, uri).also { Backup.place(linux, it); runCatching { erase(Backup.folder(context)) } }
                }) { result ->
                    result.onSuccess { content ->
                        val question = s(R.string.settings_restore_question) + if (content.incomplete) "\n\n" + s(R.string.settings_restore_incomplete) else ""
                        activity.confirm(question, s(R.string.settings_restore_replace)) { Backup.apply(shell, content); refresh() }
                    }.onFailure {
                        if (it is Work.Cancelled) shell.notice(s(R.string.settings_restore_cancelled)) else failed(it, R.string.settings_restore_failed, ::restore)
                    }
                }
            }
        }
    }

    private fun reset() = activity.confirm(s(R.string.settings_reset_question), s(R.string.settings_continue)) {
        activity.confirm(s(R.string.settings_reset_again), s(R.string.settings_reset_confirm)) {
            Modes.leave(shell)
            if (!activity.getSystemService(ActivityManager::class.java).clearApplicationUserData()) shell.notice(s(R.string.settings_reset_failed))
        }
    }

    /** Fait choisir un fichier dans la fenêtre d'Android. */
    private fun pick(intent: Intent, then: (Uri) -> Unit) {
        if (Work.isBusy(shell)) return
        try {
            shell.startForResult(intent.addCategory(Intent.CATEGORY_OPENABLE)) { _, data -> data?.data?.let(then) }
        } catch (e: ActivityNotFoundException) { shell.notice(s(R.string.settings_no_screen)) }
    }

    private fun lastBackup() =
        if (options.lastBackup == 0L) s(R.string.settings_backup_never)
        else s(R.string.settings_backup_last, DateFormat.getLongDateFormat(context).format(Date(options.lastBackup)))

    /** Une phrase simple ; le détail est déjà dans le journal. */
    private fun failed(error: Throwable, text: Int, retry: () -> Unit) {
        val full = listOf("free space", "No space", "ENOSPC").any { it in error.message.orEmpty() } || error is Backup.NoSpace
        if (full) shell.notice(s(R.string.settings_no_space), s(R.string.settings_clean), ::clean) else shell.notice(s(text), s(R.string.settings_retry), retry)
    }

    // Performances et modes

    private fun boost(on: Boolean) {
        if (!on) {
            options.performance = false
            return refresh()
        }
        when (Performance.state(context)) {
            Performance.State.ABSENT, Performance.State.STOPPED -> openShizuku()
            else -> activity.confirm(s(R.string.settings_boost_question), s(R.string.settings_continue)) {
                Performance.request { granted ->
                    options.performance = granted
                    refresh()
                    if (!granted) shell.notice(s(R.string.settings_boost_refused), s(R.string.settings_open)) { openShizuku() }
                    else Performance.activate(shell) { error ->
                        refresh()
                        if (error == null) shell.notice(s(R.string.settings_boost_done))
                        else shell.notice(s(R.string.settings_boost_failed), s(R.string.settings_open)) { launch(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                    }
                }
            }
        }
        refresh()
    }

    private fun openShizuku() {
        val opener = Performance.opener(context)
        if (opener == null) shell.notice(s(R.string.settings_boost_absent), s(R.string.settings_install)) {
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
        } else shell.notice(s(R.string.settings_boost_stopped), s(R.string.settings_open)) { launch(opener) }
    }

    private fun focus(on: Boolean) {
        options.focus = on
        if (on && !Modes.canFocus(context)) askFocus() else Modes.focus(shell, on)
    }

    private fun askFocus() = activity.confirm(s(R.string.settings_focus_question), s(R.string.settings_continue)) {
        launch(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
    }

    /** Ouvre le premier de ces écrans d'Android qui existe et accepte de s'ouvrir. */
    private fun launch(vararg intents: Intent) {
        val opened = intents.any { runCatching { activity.startActivity(it) }.isSuccess }
        if (!opened) shell.notice(s(R.string.settings_no_screen))
    }

    private fun exit() = Modes.confirmQuit(shell)

    // Licences

    private class License(val name: String, val detail: Int, val text: Int?, val site: String)

    private fun showLicenses() = push(column().apply {
        title(s(R.string.settings_licenses), back = true)
        listOf(
            License("KornLinux ${BuildConfig.VERSION_NAME}", R.string.settings_license_korn, R.raw.license_gpl3, "https://www.gnu.org/licenses/gpl-3.0.html"),
            License("PRoot, version Termux 2977dee", R.string.settings_license_proot, R.raw.license_gpl2, "https://github.com/termux/proot"),
            License("talloc 2.4.2", R.string.settings_license_talloc, R.raw.license_lgpl3, "https://talloc.samba.org"),
            License("Termux terminal-emulator, terminal-view e61a5be", R.string.settings_license_termux, R.raw.license_apache2, "https://github.com/termux/termux-app"),
            License("Termux:X11 13d796d", R.string.settings_license_x11, R.raw.license_gpl3, "https://github.com/termux/termux-x11"),
            License("X.Org", R.string.settings_license_xorg, R.raw.license_xorg, "https://gitlab.freedesktop.org/xorg/xserver"),
            License("Ubuntu 24.04", R.string.settings_license_ubuntu, null, "https://ubuntu.com/legal/intellectual-property-policy"),
            License("Mots : wordfreq 3.1.1, wfrench 1.2.7, SCOWL 2020.12.07", R.string.settings_license_words, R.raw.license_words, "https://github.com/rspeer/wordfreq"),
            License("Inter", R.string.settings_license_inter, R.raw.license_inter, "https://github.com/rsms/inter"),
            License("JetBrains Mono", R.string.settings_license_mono, R.raw.license_jetbrains_mono, "https://github.com/JetBrains/JetBrainsMono"),
            License("Shizuku API 13.1.5", R.string.settings_license_shizuku, R.raw.license_shizuku, "https://github.com/RikkaApps/Shizuku-API"),
            License("AndroidX WebKit 1.18.0", R.string.settings_license_webkit, R.raw.license_apache2, "https://developer.android.com/jetpack/androidx/releases/webkit"),
            License("Kotlin 2.2.21", R.string.settings_license_kotlin, R.raw.license_apache2, "https://github.com/JetBrains/kotlin"),
        ).forEach { license ->
            row(license.name, s(license.detail)) {
                if (license.text == null) shell.open(Apps.BROWSER, license.site) else push(column().apply {
                    title(license.name, back = true)
                    row(s(R.string.settings_license_site), license.site) { shell.open(Apps.BROWSER, license.site) }
                    addView(context.label(resources.openRawResource(license.text).bufferedReader().use { it.readText() }, 12f * options.zoom).apply {
                        typeface = resources.getFont(R.font.jetbrains_mono)
                        setPadding(0, dp(16), 0, 0)
                    })
                })
            }
        }
    })

    // Briques

    private fun s(id: Int, vararg values: Any) = resources.getString(id, *values)
    private fun format(size: Long) = Formatter.formatShortFileSize(context, size)
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    /** Affiche [page] par-dessus la précédente, qui garde sa position. */
    private fun push(page: LinearLayout) {
        if (pages.childCount > 0) pages.getChildAt(pages.childCount - 1).visibility = GONE
        pages.addView(ScrollView(context).apply { clipToPadding = false; addView(page) })
        margins(width)
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        post { margins(width) }
    }

    /** Une ligne de texte ne dépasse pas 680 dp, même sur toute la largeur du téléphone. */
    private fun margins(width: Int) {
        val side = maxOf(dp(20), (width - dp(680)) / 2)
        (0 until pages.childCount).forEach { pages.getChildAt(it).setPadding(side, dp(16), side, dp(48)) }
        status.setPadding(side, dp(8), side, dp(32))
    }

    private fun LinearLayout.title(text: String, back: Boolean = false) = addView(context.label(text, 24f * options.zoom).apply {
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(48)
        isAccessibilityHeading = true
        if (back) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_settings_back, 0, 0, 0)
            compoundDrawablePadding = dp(8)
            contentDescription = "${s(R.string.settings_back)}, $text"
            setOnClickListener { onBack() }
        }
    })

    private fun LinearLayout.group(text: Int) = addView(context.label(s(text), 14f * options.zoom, Ui.GREY).apply {
        isAccessibilityHeading = true
        setPadding(dp(18), dp(24), 0, dp(8))
    })

    private fun LinearLayout.row(title: String, detail: String? = null, action: (() -> Unit)? = null) =
        context.label(lines(title, detail)).also { if (action != null) it.setOnClickListener { action() }; card(it) }

    private fun LinearLayout.toggle(title: Int, detail: String, on: Boolean, change: (Boolean) -> Unit) = card(Switch(context).apply {
        fun colors(on: Int, off: Int) = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(on, off))
        text = lines(s(title), detail)
        thumbTintList = colors(Ui.WHITE, Ui.GREY)
        trackTintList = colors(Ui.WHITE, Ui.GREY)
        switchPadding = dp(16)
        isChecked = on
        // Remis à juste après : [change] peut redessiner la page, donc retirer ce bouton.
        setOnCheckedChangeListener { _, value -> post { change(value) } }
    })

    private fun LinearLayout.sizeChoice() = card(LinearLayout(context).apply {
        addView(text(context.label(s(R.string.settings_size))), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        listOf(R.string.settings_size_small, R.string.settings_size_normal, R.string.settings_size_large).forEachIndexed { i, name ->
            addView(text(RadioButton(context).apply {
                this.text = s(name)
                minHeight = dp(48)
                setPadding(0, 0, dp(12), 0)
                isChecked = options.size == i
                setOnClickListener {
                    options.size = i
                    refresh()
                    shell.notice(s(R.string.settings_reopen))
                }
            }))
        }
    })

    private fun LinearLayout.storage() = card(LinearLayout(context).apply {
        listOf(R.string.settings_used_linux, R.string.settings_used_projects, R.string.settings_used_downloads, R.string.settings_used_trash, R.string.settings_used_free)
            .forEachIndexed { i, name ->
                addView(text(context.label(lines(sizes.getOrNull(i)?.let(::format) ?: "…", s(name)))), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
    })

    /** Un titre blanc, et son explication en gris dessous. */
    private fun lines(title: String, detail: String?) = SpannableStringBuilder(title).apply {
        if (detail == null) return@apply
        append("\n").append(detail)
        setSpan(ForegroundColorSpan(Ui.GREY), title.length, length, 0)
        setSpan(RelativeSizeSpan(0.87f), title.length, length, 0)
    }

    private fun <T : TextView> text(view: T) = view.apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f * options.zoom)
        setTextColor(Ui.WHITE)
    }

    private fun LinearLayout.card(view: View) {
        if (view is TextView) text(view)
        if (view is LinearLayout) view.gravity = Gravity.CENTER_VERTICAL
        else (view as TextView).gravity = Gravity.CENTER_VERTICAL
        view.minimumHeight = dp(56)
        view.setPadding(dp(18), dp(10), dp(18), dp(10))
        view.background = view.surface(14f)
        addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(4) })
    }
}
