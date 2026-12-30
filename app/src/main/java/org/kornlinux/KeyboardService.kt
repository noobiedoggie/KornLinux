package org.kornlinux

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.SparseArray
import android.view.HapticFeedbackConstants
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import java.io.File
import java.util.Locale

/**
 * Le petit clavier : un tiers de l'écran, avec les touches d'un PC. Il ne sert que dans KornLinux ; ailleurs, il rend la main
 * au clavier du téléphone. Dans son propre processus : il reste fluide quand une appli travaille, et peut l'interroger sans la bloquer.
 */
class KeyboardService : InputMethodService(), KeysView.Listener {
    private var keys: KeysView? = null
    private val info get() = currentInputEditorInfo

    // Correction

    private enum class Field { NONE, ANDROID, LINUX }
    private var field = Field.NONE
    private var typing: Typing? = null
    private val worker by lazy { Handler(HandlerThread("correction").apply { start() }.looper) }
    private val main = Handler(Looper.getMainLooper())
    private val keptFile by lazy { File(filesDir, KEPT) }

    override fun onCreate() {
        super.onCreate()
        worker.post {
            runCatching { Typing(Speller(resources.openRawResource(R.raw.words).use { it.readBytes() }), readKept()) }
                .onSuccess { main.post { typing = it } }
        }
    }

    override fun onDestroy() { worker.looper.quitSafely(); super.onDestroy() }

    private fun readKept() = runCatching { keptFile.readLines().filter { it.isNotEmpty() }.toSet() }.getOrDefault(emptySet())

    /** Les champs où corriger : du texte ordinaire. Ni mot de passe, ni adresse, ni code, ni ce qui le refuse. */
    private fun fieldOf(info: EditorInfo?): Field {
        val type = info?.inputType ?: return Field.NONE
        @Suppress("DEPRECATION") // Le réglage se change dans l'autre processus : il faut le relire.
        if (!getSharedPreferences("reglages", MODE_MULTI_PROCESS).getBoolean("correction", true)) return Field.NONE
        if (info.privateImeOptions == PROSE) return Field.LINUX
        val plain = type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS == 0
        return if (plain && type and InputType.TYPE_MASK_VARIATION in TEXTS) Field.ANDROID else Field.NONE
    }

    /** Montre sur la barre d'espace ce qu'elle va écrire. */
    private fun preview() {
        val typing = typing.takeIf { field != Field.NONE }
        val word = typing?.word
        val view = keys ?: return
        // Un mot de passe est un premier mot : dans une appli Linux, qui ne dit pas ce qu'est son champ, il n'est pas montré.
        if (word == null || field == Field.LINUX && typing.isFirst) return view.preview(null)
        val guess = typing.guess(view.azerty) ?: return
        worker.post { guess().let { main.post { if (typing.word == word) view.preview(it) } } }
    }

    /** Remplace un mot déjà écrit. Faux si le champ ne contient pas ce qui était attendu : rien n'est alors changé. */
    private fun apply(edit: Typing.Edit): Boolean {
        val target = currentInputConnection ?: return false
        if (field == Field.LINUX) {
            val same = edit.old.commonPrefixWith(edit.new).length
            target.beginBatchEdit()
            if (same < edit.old.length) target.deleteSurroundingText(edit.old.length - same, 0)
            if (same < edit.new.length) target.commitText(edit.new.substring(same), 1)
            target.endBatchEdit()
            return true
        }
        val before = target.getTextBeforeCursor(edit.old.length + 1, 0)?.toString() ?: return false
        // Des espaces insécables à la place des nôtres : certains éditeurs de sites les changent.
        val real = before.replace('\u00a0', ' ')
        if (!real.endsWith(edit.old) || real.length > edit.old.length && real.first().isLetterOrDigit()) return false
        val text = target.getExtractedText(ExtractedTextRequest(), 0)
        target.beginBatchEdit()
        if (text != null && text.selectionStart == text.selectionEnd) {
            val end = text.startOffset + text.selectionStart
            target.setComposingRegion(end - edit.old.length, end)
        } else target.deleteSurroundingText(edit.old.length, 0)
        target.commitText(edit.new, 1)
        target.endBatchEdit()
        return true
    }

    private fun moved() { typing?.moved(); keys?.preview(null) }

    /** KornLinux prévient : le doigt a touché l'écran Linux, le curseur n'est plus où il était. */
    override fun onAppPrivateCommand(action: String?, data: Bundle?) { if (action == MOVED) moved() }

    override fun onCreateInputView(): View = KeysView(this, this).also { keys = it }
    override fun onEvaluateFullscreenMode() = false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        val from = attribute?.packageName ?: return
        if (from != packageName && attribute.inputType != InputType.TYPE_NULL) switchToPreviousInputMethod()
        field = fieldOf(attribute)
        if (restarting) moved() else { typing?.reset(); keys?.preview(null) }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        // La barre d'Android sous les claviers prendrait de la place pour rien : la touche « fermer » est déjà là.
        window.window?.insetsController?.hide(WindowInsets.Type.navigationBars() or WindowInsets.Type.captionBar())
        if (!restarting) keys?.reset()
        // « Oublier les mots gardés », dans Réglages, efface le fichier.
        typing?.let { if (it.kept.isNotEmpty() && !keptFile.exists()) it.forget() }
        capitals()
    }

    override fun onFinishInputView(finishing: Boolean) { keys?.reset(); super.onFinishInputView(finishing) }

    /** La place des bulles, au-dessus des touches, laisse voir et toucher l'appli. */
    override fun onComputeInsets(insets: Insets) {
        super.onComputeInsets(insets)
        val view = keys?.takeIf { it.isShown } ?: return
        val place = IntArray(2).also(view::getLocationInWindow)
        insets.contentTopInsets = place[1] + view.bubble
        insets.visibleTopInsets = insets.contentTopInsets
        insets.touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
    }

    /** Majuscule en début de phrase, dans les champs qui la demandent. */
    private fun capitals() {
        val type = info?.inputType ?: return
        val wanted = InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_CAP_WORDS or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT || type and wanted == 0) return
        if ((currentInputConnection?.getCursorCapsMode(type) ?: 0) != 0) keys?.suggestCapital()
    }

    override fun onText(text: String, control: Boolean) {
        val code = if (control) MAP.getEvents(text.lowercase().toCharArray())?.firstOrNull { !KeyEvent.isModifierKey(it.keyCode) }?.keyCode else null
        if (code != null) return onKey(code, control = true, shift = false)
        val typing = typing.takeIf { field != Field.NONE }
        if (text == " " && typing != null) {
            val edit = typing.space(keys?.azerty == true)
            if (edit == null || !apply(edit)) {
                if (edit != null) typing.moved()
                currentInputConnection?.commitText(text, 1)
            }
        } else {
            currentInputConnection?.commitText(text, 1)
            typing?.add(text)
        }
        preview()
        capitals()
    }

    override fun onEnter(control: Boolean, shift: Boolean) {
        val options = info?.imeOptions ?: 0
        val action = options and EditorInfo.IME_MASK_ACTION
        val acts = options and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED
        if (acts && !control && !shift) { typing?.reset(); keys?.preview(null); currentInputConnection?.performEditorAction(action) }
        else onKey(KeyEvent.KEYCODE_ENTER, control, shift)
        capitals()
    }

    /** Les logiciels Linux ne lisent pas l'état de Ctrl et de Maj dans l'événement : elles sont enfoncées pour de vrai. */
    override fun onKey(code: Int, control: Boolean, shift: Boolean) {
        val target = currentInputConnection ?: return
        if (code == KeyEvent.KEYCODE_DEL && !control && !shift && field != Field.NONE) {
            // Juste après une correction : rend le mot tapé, et le garde pour toujours.
            val edit = typing?.erase()
            if (edit != null && apply(edit)) { saveKept(); return preview() }
            preview()
        } else if (code == KeyEvent.KEYCODE_ENTER && !control) { typing?.reset(); keys?.preview(null) } else moved()
        val now = SystemClock.uptimeMillis()
        val state = (if (control) KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0) or (if (shift) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0)
        fun send(action: Int, key: Int) = target.sendKeyEvent(KeyEvent(now, now, action, key, 0, state, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE))
        val held = listOfNotNull(KeyEvent.KEYCODE_CTRL_LEFT.takeIf { control }, KeyEvent.KEYCODE_SHIFT_LEFT.takeIf { shift })
        held.forEach { send(KeyEvent.ACTION_DOWN, it) }
        send(KeyEvent.ACTION_DOWN, code)
        send(KeyEvent.ACTION_UP, code)
        held.reversed().forEach { send(KeyEvent.ACTION_UP, it) }
    }

    private fun saveKept() {
        val words = typing?.kept?.toList()?.takeLast(500) ?: return
        worker.post { runCatching { keptFile.writeText(words.joinToString("\n")) } }
    }

    override fun onHide() = requestHideSelf(0)
    override fun onPhoneKeyboard() { if (!switchToPreviousInputMethod()) getSystemService(InputMethodManager::class.java).showInputMethodPicker() }

    companion object {
        private val MAP: KeyCharacterMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        private val TEXTS = listOf(InputType.TYPE_TEXT_VARIATION_NORMAL, InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT, InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE,
            InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE, InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT)
        /** Marque des champs Linux où l'on écrit des phrases : Claude et Brave. */
        const val PROSE = "org.kornlinux.PHRASES"
        const val MOVED = "org.kornlinux.TOUCHE"
        /** Les mots rendus par la touche Effacer, un par ligne. Ils ne quittent pas le téléphone. */
        const val KEPT = "mots-gardes.txt"
    }
}

/** Les touches, dessinées d'un seul coup : une seule vue, rien à remettre en page pendant la frappe. */
@SuppressLint("ViewConstructor")
class KeysView(context: Context, private val listener: Listener) : View(context) {
    interface Listener {
        fun onText(text: String, control: Boolean)
        fun onKey(code: Int, control: Boolean, shift: Boolean)
        fun onEnter(control: Boolean, shift: Boolean)
        fun onHide()
        fun onPhoneKeyboard()
    }

    private enum class Kind { TEXT, SPACE, SHIFT, CONTROL, ENTER, CODE, PAGE, MORE, PHONE, HIDE }
    private class Key(val kind: Kind, val label: String, val units: Float, val code: Int = 0, val icon: Drawable? = null, val turn: Float = 0f, val extras: String = "") {
        val cell = RectF()      // toute la place qui répond au doigt : il n'y a pas de trou entre les touches
        val face = RectF()
    }
    private class Press(var key: Key, var x: Float) { var done = false; var picked = -1; val since = SystemClock.uptimeMillis() }

    private val store = context.getSharedPreferences("clavier", Context.MODE_PRIVATE)
    var azerty = store.getBoolean("azerty", Locale.getDefault().language == "fr")
        private set
    private var preview: String? = null
    private var page = 0
    private var shift = false
    private var shiftByHand = false
    private var locked = false
    private var control = false
    private var lastShift = 0L
    private var rows = emptyList<List<Key>>()
    private val presses = SparseArray<Press>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = resources.getFont(R.font.inter) }

    /** Hauteur transparente au-dessus des touches, pour les accents de la première rangée. */
    val bubble = dp(46)
    private val gap = dp(4).toFloat()
    private val radius = dp(7).toFloat()
    private val choice = dp(44).toFloat()

    init {
        isHapticFeedbackEnabled = true
        setPadding(dp(10), 0, dp(10), dp(4))
        build()
    }

    private fun icon(id: Int) = context.getDrawable(id)!!.mutate()

    private fun build() {
        val shapes = mapOf("DEL" to R.drawable.ic_key_delete, "ENTER" to R.drawable.ic_key_enter, "SHIFT" to R.drawable.ic_key_shift,
            "PHONE" to R.drawable.ic_keyboard, "HIDE" to R.drawable.ic_key_hide)
        fun key(name: String, digit: Int): Key = when (name) {
            "DEL" -> Key(Kind.CODE, "", EDGE, KeyEvent.KEYCODE_DEL, icon(shapes[name]!!))
            "ENTER" -> Key(Kind.ENTER, "", EDGE, icon = icon(shapes[name]!!))
            "SHIFT" -> Key(Kind.SHIFT, "", EDGE, icon = icon(shapes[name]!!))
            "PHONE" -> Key(Kind.PHONE, "", 1f, icon = icon(shapes[name]!!))
            "HIDE" -> Key(Kind.HIDE, "", 1f, icon = icon(shapes[name]!!))
            "SPACE" -> Key(Kind.SPACE, if (azerty) "AZERTY" else "QWERTY", 3.8f)
            "CTRL" -> Key(Kind.CONTROL, "Ctrl", 1f)
            "PAGE" -> Key(Kind.PAGE, if (page == 0) "?123" else "ABC", EDGE)
            "MORE" -> Key(Kind.MORE, if (page == 1) "~[<" else "?123", EDGE)
            "LEFT", "UP", "RIGHT", "DOWN" -> listOf("LEFT", "UP", "RIGHT", "DOWN").indexOf(name).let {
                Key(Kind.CODE, "", 0.8f, ARROWS[it], icon(R.drawable.ic_key_arrow), it * 90f)
            }
            in CODES -> Key(Kind.CODE, name, 1f, CODES[name]!!)
            else -> Key(Kind.TEXT, name, 1f, extras = if (page == 0) ACCENTS[name[0]].orEmpty() + "1234567890".getOrElse(digit) { ' ' }.toString().trim() else "")
        }
        val lines = when (page) { 0 -> if (azerty) AZERTY else QWERTY; 1 -> SYMBOLS; else -> MORE_SYMBOLS } + BOTTOM
        rows = lines.mapIndexed { row, line -> line.split(' ').mapIndexed { i, name -> key(name, if (row == 0) i else -1) } }
        place()
        invalidate()
    }

    // Taille

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val screen = resources.displayMetrics.heightPixels
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), bubble + (screen * SHARE).toInt().coerceIn(dp(126), dp(196)) + paddingBottom)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val cutout = insets.getInsets(WindowInsets.Type.displayCutout())
        setPadding(maxOf(cutout.left, dp(10)), 0, maxOf(cutout.right, dp(10)), dp(4))
        place()
        invalidate()
        return super.onApplyWindowInsets(insets)
    }

    override fun onConfigurationChanged(configuration: Configuration) { super.onConfigurationChanged(configuration); requestLayout() }
    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) = place()

    private fun place() {
        if (width == 0) return
        val top = bubble + gap
        val tall = (height - paddingBottom - top) / rows.size
        rows.forEachIndexed { index, row ->
            val unit = (width - paddingLeft - paddingRight) / row.sumOf { it.units.toDouble() }.toFloat()
            var x = paddingLeft.toFloat()
            row.forEach { key ->
                key.cell.set(x, top + index * tall, x + key.units * unit, top + (index + 1) * tall)
                key.face.set(key.cell)
                key.face.inset(gap / 2, gap / 2)
                x += key.units * unit
            }
        }
    }

    // État

    fun reset() {
        presses.clear()
        removeCallbacks(repeat); removeCallbacks(hold)
        shift = false; shiftByHand = false; locked = false; control = false
        if (page != 0) { page = 0; build() } else invalidate()
    }

    /** Ce que la barre d'espace va écrire à la place du mot tapé. */
    fun preview(text: String?) { if (preview != text) { preview = text; invalidate() } }

    /** Le champ attend une majuscule. */
    fun suggestCapital() { if (!shift && !locked) { shift = true; shiftByHand = false; invalidate() } }

    // Dessin

    override fun onDraw(canvas: Canvas) {
        paint.color = Color.BLACK
        canvas.drawRect(0f, bubble.toFloat(), width.toFloat(), height.toFloat(), paint)
        for (row in rows) for (key in row) drawKey(canvas, key)
        for (i in 0 until presses.size()) presses.valueAt(i).takeIf { it.picked >= 0 }?.let { drawChoices(canvas, it) }
    }

    private fun isPressed(key: Key): Boolean { for (i in 0 until presses.size()) if (presses.valueAt(i).key === key) return true; return false }

    private fun drawKey(canvas: Canvas, key: Key) {
        val lit = key.kind == Kind.SHIFT && (shift || locked) || key.kind == Kind.CONTROL && control
        paint.color = when { lit -> Color.WHITE; isPressed(key) -> PRESSED; key.kind == Kind.TEXT || key.kind == Kind.SPACE -> LETTER; else -> SPECIAL }
        canvas.drawRoundRect(key.face, radius, radius, paint)
        val ink = if (lit) Color.BLACK else Color.WHITE
        val x = key.face.centerX()
        val y = key.face.centerY()
        if (key.icon != null) {
            val half = (minOf(key.face.height() * 0.62f, dp(20).toFloat()) / 2).toInt()
            key.icon.setBounds(-half, -half, half, half)
            key.icon.setTint(ink)
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(key.turn)
            key.icon.draw(canvas)
            // Verrouillée en majuscules : un trait sous la flèche.
            if (key.kind == Kind.SHIFT && locked) { paint.color = ink; canvas.drawRect(-half * 0.45f, half * 0.95f, half * 0.45f, half * 1.1f, paint) }
            canvas.restore()
            return
        }
        val big = minOf(key.face.height() * 0.6f, dp(19).toFloat())
        val preview = preview
        if (key.kind == Kind.SPACE && preview != null) {
            paint.color = Color.WHITE
            paint.textSize = big * 0.85f
            val wide = paint.measureText(preview)
            return text(canvas, preview, x, y, big * 0.85f * minOf(1f, (key.face.width() - dp(16)) / wide))
        }
        paint.color = if (key.kind == Kind.SPACE) Ui.GREY else ink
        text(canvas, if (key.kind == Kind.TEXT) shown(key.label) else key.label, x, y, if (key.kind == Kind.TEXT) big else big * 0.68f)
        if (key.extras.isNotEmpty()) {
            paint.color = HINT
            // Le chiffre s'il y en a un, sinon le premier accent.
            text(canvas, (key.extras.last().takeIf { it.isDigit() } ?: key.extras.first()).toString(), key.face.right - dp(8), key.face.top + dp(8), big * 0.48f)
        }
    }

    private fun text(canvas: Canvas, text: String, x: Float, y: Float, size: Float) {
        paint.textSize = size
        canvas.drawText(text, x, y - (paint.ascent() + paint.descent()) / 2, paint)
    }

    private fun shown(text: String) = if (shift || locked) text.uppercase() else text

    private fun choicesLeft(press: Press): Float {
        val wide = press.key.extras.length * choice
        return (press.key.face.centerX() - choice / 2).coerceIn(paddingLeft.toFloat(), maxOf(paddingLeft.toFloat(), width - paddingRight - wide))
    }

    private fun drawChoices(canvas: Canvas, press: Press) {
        val left = choicesLeft(press)
        val bottom = press.key.face.top - gap
        val top = bottom - dp(40)
        paint.color = PRESSED
        canvas.drawRoundRect(left, top, left + press.key.extras.length * choice, bottom, radius, radius, paint)
        press.key.extras.forEachIndexed { i, letter ->
            val x = left + i * choice
            if (i == press.picked) { paint.color = Color.WHITE; canvas.drawRoundRect(x, top, x + choice, bottom, radius, radius, paint) }
            paint.color = if (i == press.picked) Color.BLACK else Color.WHITE
            text(canvas, shown(letter.toString()), x + choice / 2, (top + bottom) / 2, dp(19).toFloat())
        }
    }

    // Toucher

    private fun keyAt(x: Float, y: Float): Key? {
        val row = rows.firstOrNull { y < it[0].cell.bottom } ?: rows.last()
        return if (y < bubble) null else row.firstOrNull { x < it.cell.right } ?: row.last()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val index = event.actionIndex
        val id = event.getPointerId(index)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                // Frappe rapide : la lettre d'avant compte dès que le doigt suivant se pose.
                for (i in 0 until presses.size()) finish(presses.valueAt(i))
                keyAt(event.getX(index), event.getY(index))?.let { press(id, it, event.getX(index)) }
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) presses[event.getPointerId(i)]?.let { move(it, event.getX(i), event.getY(i)) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                presses[id]?.let(::finish)
                presses.remove(id)
                removeCallbacks(repeat); removeCallbacks(hold)
            }
            MotionEvent.ACTION_CANCEL -> { presses.clear(); removeCallbacks(repeat); removeCallbacks(hold) }
        }
        invalidate()
        return true
    }

    private fun press(id: Int, key: Key, x: Float) {
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        val press = Press(key, x)
        presses.put(id, press)
        removeCallbacks(repeat); removeCallbacks(hold)
        when (key.kind) {
            Kind.TEXT, Kind.SPACE -> { held = press; postDelayed(hold, HOLD) }
            Kind.CODE -> { press.done = true; type(key); held = press; postDelayed(repeat, HOLD + 80) }
            Kind.SHIFT -> { press.done = true; pressShift() }
            Kind.CONTROL -> { press.done = true; control = !control }
            else -> {}      // au relâchement
        }
    }

    private fun pressShift() {
        val now = SystemClock.uptimeMillis()
        val twice = now - lastShift < 320
        lastShift = now
        when {
            locked -> { locked = false; shift = false }
            twice -> { locked = true; shift = false }
            else -> { shift = !shift; shiftByHand = shift }
        }
    }

    private fun move(press: Press, x: Float, y: Float) {
        if (press.picked >= 0) {
            press.picked = ((x - choicesLeft(press)) / choice).toInt().coerceIn(0, press.key.extras.lastIndex)
            return
        }
        if (press.done || press.key.kind != Kind.TEXT) return
        val slop = dp(8)
        val cell = press.key.cell
        if (x > cell.left - slop && x < cell.right + slop && y > cell.top - slop && y < cell.bottom + slop) return
        val next = keyAt(x, y)?.takeIf { it.kind == Kind.TEXT } ?: return
        press.key = next
        removeCallbacks(hold)
        held = press
        postDelayed(hold, HOLD)
    }

    private var held: Press? = null

    /** Appui long : les accents d'une lettre, ou l'autre disposition sur la barre d'espace. */
    private val hold = Runnable {
        val press = held?.takeIf { !it.done } ?: return@Runnable
        if (press.key.kind == Kind.SPACE) {
            press.done = true
            azerty = !azerty
            store.edit().putBoolean("azerty", azerty).apply()
            build()
        } else if (press.key.extras.isNotEmpty()) press.picked = 0 else return@Runnable
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
    }

    private val repeat = object : Runnable {
        override fun run() {
            type(held?.key ?: return)
            postDelayed(this, 45)
        }
    }

    private fun finish(press: Press) {
        if (press.done) return
        press.done = true
        val key = press.key
        when (key.kind) {
            Kind.TEXT -> {
                val text = shown(if (press.picked >= 0) key.extras[press.picked].toString() else key.label)
                press.picked = -1
                listener.onText(text.also { used() }, controlled)
            }
            Kind.SPACE -> { used(); listener.onText(" ", controlled) }
            Kind.ENTER -> { val byHand = shift && shiftByHand; used(); listener.onEnter(controlled, byHand) }
            Kind.PAGE -> { page = if (page == 0) 1 else 0; build() }
            Kind.MORE -> { page = if (page == 1) 2 else 1; build() }
            Kind.PHONE -> listener.onPhoneKeyboard()
            Kind.HIDE -> listener.onHide()
            else -> {}
        }
    }

    /** Ctrl au moment de la touche qui vient d'être tapée. */
    private var controlled = false

    /** Maj et Ctrl ne valent que pour une touche. */
    private fun used() { controlled = control; control = false; shift = false; shiftByHand = false }

    private fun type(key: Key) {
        val byHand = locked || shift && shiftByHand
        val auto = shift && !shiftByHand
        used()
        if (auto) shift = true
        listener.onKey(key.code, controlled, byHand && key.code != KeyEvent.KEYCODE_DEL)
    }

    private companion object {
        /** Part de l'écran prise par les touches. */
        const val SHARE = 0.36f
        const val HOLD = 300L
        const val EDGE = 1.3f
        val LETTER = Color.parseColor("#232327")
        val SPECIAL = Color.parseColor("#131316")
        val PRESSED = Color.parseColor("#4A4A52")
        val HINT = Color.parseColor("#77777F")
        val AZERTY = listOf("a z e r t y u i o p DEL", "q s d f g h j k l m ENTER", "SHIFT w x c v b n , . ' ?")
        val QWERTY = listOf("q w e r t y u i o p DEL", "a s d f g h j k l ' ENTER", "SHIFT z x c v b n m , . ?")
        val SYMBOLS = listOf("1 2 3 4 5 6 7 8 9 0 DEL", "@ # € & _ - + ( ) / ENTER", "MORE * \" ' : ; ! ? , . =")
        val MORE_SYMBOLS = listOf("~ ` | • ° { } [ ] \\ DEL", "< > = ^ % $ £ § « » ENTER", "MORE Échap Tab Suppr Début Fin … – × ÷ ¿")
        val BOTTOM = listOf("PAGE CTRL PHONE SPACE LEFT UP DOWN RIGHT HIDE")
        val ARROWS = intArrayOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN)
        val CODES = mapOf("Échap" to KeyEvent.KEYCODE_ESCAPE, "Tab" to KeyEvent.KEYCODE_TAB, "Suppr" to KeyEvent.KEYCODE_FORWARD_DEL,
            "Début" to KeyEvent.KEYCODE_MOVE_HOME, "Fin" to KeyEvent.KEYCODE_MOVE_END)
        val ACCENTS = mapOf('a' to "àâäæ", 'e' to "éèêë€", 'i' to "îïí", 'o' to "ôöœó", 'u' to "ùûüú", 'c' to "ç", 'n' to "ñ", 'y' to "ÿ",
            ',' to ";:", '.' to "…:!", '?' to "!", '\'' to "\"`-")
    }
}
