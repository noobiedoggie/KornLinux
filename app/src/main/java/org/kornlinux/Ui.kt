package org.kornlinux

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView

/** Les quelques briques d'interface communes, en noir et blanc. */
object Ui {
    val WHITE = Color.WHITE
    val GREY = Color.parseColor("#8A8A8A")
    val SURFACE = Color.parseColor("#111111")
}

fun View.dp(value: Number) = (value.toFloat() * resources.displayMetrics.density).toInt()

fun Context.label(text: CharSequence, size: Float = 15f, color: Int = Ui.WHITE) = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(color)
    ellipsize = TextUtils.TruncateAt.END
}

/** Bouton : texte blanc sur presque noir, coins arrondis, au moins 48 dp de haut. */
fun Context.button(text: CharSequence, action: (View) -> Unit) = label(text).apply {
    gravity = Gravity.CENTER
    minHeight = dp(48)
    setPadding(dp(18), 0, dp(18), 0)
    background = surface(12f)
    setOnClickListener(action)
}

/** Fond presque noir qui réagit au toucher. */
fun View.surface(radius: Float = 12f, color: Int = Ui.SURFACE): RippleDrawable {
    fun shape(color: Int) = GradientDrawable().apply { cornerRadius = dp(radius).toFloat(); setColor(color) }
    return RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), shape(color), shape(Ui.WHITE))
}

/** Une entrée de menu. */
class Item(val label: String, val action: () -> Unit)

/** Petit menu du clic droit, ouvert au point ([x], [y]) de cette vue. */
fun View.popup(x: Float, y: Float, title: String?, items: List<Item>) {
    setOnCreateContextMenuListener { menu, _, _ ->
        if (title != null) menu.add(title).isEnabled = false
        items.forEach { item -> menu.add(item.label).setOnMenuItemClickListener { item.action(); true } }
    }
    // Un appui long d'Android ne doit pas ouvrir ce menu : seul l'appui de 3 s le fait.
    isLongClickable = false
    showContextMenu(x, y)
    setOnCreateContextMenuListener(null)
    isLongClickable = false
}

/** Affiche une fenêtre sans faire revenir les barres d'Android. */
fun <T : Dialog> T.present(): T = apply {
    window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    show()
    window?.insetsController?.apply {
        systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsets.Type.systemBars())
    }
    window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
}

fun Activity.confirm(text: String, action: String, onConfirm: () -> Unit) {
    AlertDialog.Builder(this).setMessage(text).setPositiveButton(action) { _, _ -> onConfirm() }
        .setNegativeButton(R.string.cancel, null).create().present()
}

/** Demande un texte court ; [onText] ne reçoit jamais un texte vide. */
fun Activity.ask(title: String, value: String, action: String, onText: (String) -> Unit) {
    val field = EditText(this).apply {
        setText(value)
        setSelectAllOnFocus(true)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_DONE
    }
    val frame = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(field) }
    AlertDialog.Builder(this).setTitle(title).setView(frame).setNegativeButton(R.string.cancel, null)
        .setPositiveButton(action) { _, _ -> field.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onText) }
        .create().apply { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE) }.present()
    field.requestFocus()
}

fun Context.copy(text: CharSequence) =
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("KornLinux", text))
