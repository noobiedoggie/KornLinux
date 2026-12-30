package org.kornlinux

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.inputmethod.InputMethodManager

/** Met en place le petit clavier ([KeyboardService]). Avec Shizuku, tout seul ; sinon Android demande de l'activer, une fois. */
object SmallKeyboard {
    private var suggested = false
    private var choosing = false

    private fun manager(context: Context) = context.getSystemService(InputMethodManager::class.java)
    private fun id(context: Context) = ComponentName(context, KeyboardService::class.java).flattenToShortString()

    /** Permis dans les réglages d'Android. */
    private fun isAllowed(context: Context) = manager(context).enabledInputMethodList.any { it.packageName == context.packageName }

    /** Choisi en ce moment. */
    fun isActive(context: Context) = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) == id(context)

    /** KornLinux passe devant. */
    fun enter(shell: Shell) {
        suggested = false
        if (shell.options.smallKeyboard && !isActive(shell.activity) && Performance.state(shell.activity) == Performance.State.READY) activate(shell)
    }

    /** Le clavier du téléphone vient de s'ouvrir : propose le petit, une fois par visite. */
    fun suggest(shell: Shell) {
        if (suggested || !shell.options.smallKeyboard || isActive(shell.activity)) return
        suggested = true
        shell.notice(shell.activity.getString(R.string.settings_keyboard_ready), shell.activity.getString(R.string.settings_keyboard_use)) { activate(shell) }
    }

    fun activate(shell: Shell) {
        val activity = shell.activity
        when {
            Performance.state(activity) == Performance.State.READY -> Performance.keyboard(shell, id(activity)) { error -> if (error != null) ask(shell) }
            else -> ask(shell)
        }
    }

    private fun ask(shell: Shell) {
        val activity = shell.activity
        if (isAllowed(activity)) return manager(activity).showInputMethodPicker()
        activity.confirm(activity.getString(R.string.settings_keyboard_question), activity.getString(R.string.settings_continue)) {
            choosing = true
            runCatching { activity.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
                .onFailure { choosing = false; shell.notice(activity.getString(R.string.settings_no_screen)) }
        }
    }

    /** De retour de la liste d'Android : il reste à choisir le clavier. Vrai si sa question s'affiche. */
    fun resume(shell: Shell): Boolean {
        if (!choosing) return false
        choosing = false
        if (!isAllowed(shell.activity) || isActive(shell.activity)) return false
        manager(shell.activity).showInputMethodPicker()
        return true
    }

    /** Le réglage vient d'être coupé : Android propose les autres claviers. */
    fun stop(shell: Shell) { if (isActive(shell.activity)) manager(shell.activity).showInputMethodPicker() }
}
