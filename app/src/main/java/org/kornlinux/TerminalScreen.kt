package org.kornlinux

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.os.SystemClock
import android.util.Log
import android.view.ActionMode
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient

/** Le terminal, ou une commande seule comme htop : une vue, plusieurs sessions et la rangée de touches. */
@SuppressLint("ViewConstructor")
class TerminalScreen(shell: Shell, app: App, argument: String?) : Screen(shell, app), TerminalViewClient, TerminalSessionClient {
    private val linux = shell.linux
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val terminal = TerminalView(context, null)
    private val keys = KeyRow(context, ::pressKey, ::show) { open(app.target) }
    private val sessions = running.getOrPut(app.id) { mutableListOf() }
    private var current = 0

    init {
        terminal.setTerminalViewClient(this)
        terminal.setTextSize((13 * shell.options.zoom * resources.displayMetrics.scaledDensity).toInt())
        terminal.setTypeface(resources.getFont(R.font.jetbrains_mono))
        terminal.isFocusableInTouchMode = true
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(Gestures(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(keys)
        })
        sessions.forEach { it.updateTerminalSessionClient(this) }
        if (argument != null || sessions.isEmpty()) open(argument ?: app.target) else show(sessions.lastIndex)
    }

    private inner class Gestures : GestureLayer(context, terminal) {
        private var start: IntArray? = null
        override fun onRightClick(x: Float, y: Float) = openMenu(x, y)
        override fun onGrab(event: MotionEvent): Boolean {
            if (terminal.mEmulator == null) return false
            start = terminal.getColumnAndRow(event, true)
            return true
        }
        override fun onDrag(event: MotionEvent) { start?.let { terminal.dragTextSelection(it, event) } }
        override fun onDrop(event: MotionEvent, cancelled: Boolean) { if (!cancelled) openMenu(event.x, event.y) }

        /** Pas de bulle « Copier » d'Android, qui suit les couleurs du téléphone : le menu de KornLinux la remplace. */
        override fun startActionModeForChild(view: View, callback: ActionMode.Callback, type: Int): ActionMode? = null

        private fun openMenu(x: Float, y: Float) = popup(x, y, null, buildList {
            terminal.selectedText?.let { text ->
                add(Item(context.getString(R.string.copy)) { context.copy(text); terminal.stopTextSelectionMode() })
            }
            if (clipboard.hasPrimaryClip()) add(Item(context.getString(R.string.paste)) { paste() })
            add(Item(context.getString(R.string.copy_log)) { context.copy(linux.journal()) })
        })
    }

    override fun onShow() { terminal.requestFocus() }
    override fun onArgument(argument: String) = open(argument)
    override fun onClose() {
        running.remove(app.id)
        val closing = sessions.toList()
        sessions.clear()
        closing.forEach { it.finishIfRunning() }
    }

    /** Nouvelle session : [command] seule, ou un bash si elle est vide. Un bash ouvert dans un dossier : « cd … ». */
    private fun open(command: String) {
        val arguments = if (command.isEmpty()) arrayOf("/bin/bash", "--login") else arrayOf("/bin/bash", "--login", "-c", command)
        sessions += TerminalSession(linux.proot, "/", linux.arguments(*arguments), linux.prootEnv, 5000, this)
        show(sessions.lastIndex)
    }

    private fun show(index: Int) {
        current = index
        terminal.stopTextSelectionMode()
        terminal.attachSession(sessions[index])
        terminal.onScreenUpdated()
        terminal.requestFocus()
        keys.showSessions(sessions.size, index)
    }

    private fun pressKey(code: Int) {
        terminal.onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))
    }

    private fun paste() {
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)
        if (!text.isNullOrEmpty()) terminal.mEmulator?.paste(text.toString())
    }

    // Sessions

    override fun setTerminalShellPid(session: TerminalSession, pid: Int) { startedAt[session.mHandle] = SystemClock.elapsedRealtime() }

    override fun onTextChanged(session: TerminalSession) { if (session == terminal.mTermSession) terminal.onScreenUpdated() }

    override fun onSessionFinished(session: TerminalSession) {
        val lived = SystemClock.elapsedRealtime() - (startedAt.remove(session.mHandle) ?: 0)
        val index = sessions.indexOf(session)
        if (index < 0) return       // fermée par onClose
        sessions.remove(session)
        // Un arrêt immédiat avec une erreur : Linux n'a pas démarré, il ne faut pas fermer sans rien dire.
        if (session.exitStatus != 0 && lived < 3000) {
            linux.log("Session arrêtée après $lived ms, code ${session.exitStatus} :\n${session.emulator.screen.transcriptText}")
            shell.notice(context.getString(R.string.error_start), context.getString(R.string.copy_log)) { context.copy(linux.journal()) }
        }
        if (sessions.isEmpty()) shell.close(this)
        else show(if (index <= current) (current - 1).coerceAtLeast(0) else current)
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) { context.copy(text) }
    override fun onPasteTextFromClipboard(session: TerminalSession?) = paste()
    override fun onTitleChanged(session: TerminalSession) {}
    override fun onBell(session: TerminalSession) {}
    override fun onColorsChanged(session: TerminalSession) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun getTerminalCursorStyle(): Int? = null

    // Clavier et toucher

    override fun onSingleTapUp(e: MotionEvent) { windowInsetsController?.show(WindowInsets.Type.ime()) }
    override fun onScale(scale: Float) = 1f                      // pas de zoom
    override fun onLongPress(event: MotionEvent) = true          // remplacé par l'appui de 3 s de GestureLayer
    override fun shouldEnforceCharBasedInput() = true            // coupe la correction et les majuscules automatiques
    override fun shouldBackButtonBeMappedToEscape() = false
    override fun shouldUseCtrlSpaceWorkaround() = false
    override fun isTerminalViewSelected() = true
    override fun copyModeChanged(copyMode: Boolean) {}
    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession) = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent) = false
    override fun readControlKey() = keys.takeCtrl()
    override fun readAltKey() = keys.takeAlt()
    override fun readShiftKey() = false
    override fun readFnKey() = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession) = false
    override fun onEmulatorSet() {}

    // Messages des modules Termux

    override fun logError(tag: String, message: String) { Log.e(tag, message); linux.log("$tag : $message") }
    override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
    override fun logInfo(tag: String, message: String) {}
    override fun logDebug(tag: String, message: String) {}
    override fun logVerbose(tag: String, message: String) {}
    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) = logError(tag, "$message\n${e.stackTraceToString()}")
    override fun logStackTrace(tag: String, e: Exception) = logError(tag, e.stackTraceToString())
    override fun hasLogLevelDebug() = false
    override fun hasLogLevelVerbose() = false

    companion object {
        /** Gardées hors de l'écran, par appli : elles survivent s'il est recréé. */
        private val running = mutableMapOf<String, MutableList<TerminalSession>>()
        private val startedAt = mutableMapOf<String, Long>()
    }
}
