package org.kornlinux

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** L'icône d'une appli : ses couleurs d'origine, dans une forme commune à toutes. */
class IconView(context: Context) : View(context) {
    lateinit var app: App
        private set
    private var image: Drawable? = null
    private var date = -1L
    private var dark = false
    private var loose = false

    /** L'image prête à dessiner, à la taille exacte : le carré entier, sans ses coins arrondis. */
    var face: Bitmap? = null
        private set
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
    }
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAA000000.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val shape = Path()
    private val line = Path()
    private val measure = PathMeasure()

    /** Installation en cours, de 0 à 1, ou null. */
    var progress: Float? = null
        set(value) {
            if (field == value) return
            if (field == null) reached = value ?: 0f
            field = value
            motor.start()
            invalidate()
        }
    /** Avancée montrée : elle rejoint la vraie en douceur. */
    private var reached = 0f
    /** L'icône s'enfonce sous le doigt. */
    private val press = Spring(1f)
    private val motor = Motor { dt ->
        press.step(dt)
        val left = (progress ?: reached) - reached
        reached += left * min(1f, dt * 6)
        invalidate()
        !press.isStill(0.0005f) || abs(left) > 0.002f
    }

    fun show(app: App) {
        val known = ::app.isInitialized && this.app.id == app.id
        this.app = app
        contentDescription = app.name
        val saved = Apps.iconFile(app).lastModified()
        if (known && saved == date) return
        date = saved
        image = Apps.icon(context, app).also {
            (it as? BitmapDrawable)?.setMipMap(true)      // net même très réduit
            examine(it)
        }
        paintFace()
        invalidate()
    }

    /** Regarde le bord d'une petite version : trop sombre, il faut un contour ; transparent, l'image n'a pas de fond. */
    private fun examine(image: Drawable) {
        val size = 16
        val small = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        image.setBounds(0, 0, size, size)
        image.draw(Canvas(small))
        val border = (0 until size).flatMap { listOf(small.getPixel(it, 0), small.getPixel(it, size - 1), small.getPixel(0, it), small.getPixel(size - 1, it)) }
        small.recycle()
        loose = border.map { Color.alpha(it) }.average() < 128
        dark = border.map {
            val opacity = Color.alpha(it) / 255f
            Color.luminance(it) * opacity + Color.luminance(Ui.SURFACE) * (1 - opacity)
        }.average() < DARK
    }

    /** Dessine l'image une fois pour toutes à la taille de la vue : ensuite, l'afficher ne coûte presque rien. */
    private fun paintFace() {
        val image = image ?: return
        val size = width
        if (size == 0) return
        val face = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(face)
        canvas.drawColor(Ui.SURFACE)
        val w = max(image.intrinsicWidth, 1)
        val h = max(image.intrinsicHeight, 1)
        // Une image sans fond tient entière dans la forme ; les autres la remplissent.
        val scale = if (loose) size * 0.8f / max(w, h) else size.toFloat() / min(w, h)
        val middle = size / 2f
        image.setBounds((middle - w * scale / 2).roundToInt(), (middle - h * scale / 2).roundToInt(),
            (middle + w * scale / 2).roundToInt(), (middle + h * scale / 2).roundToInt())
        image.draw(canvas)
        fill.shader = BitmapShader(face, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        // Une lumière venue du haut, sur le bord ; plus marquée quand l'image se confond avec le fond noir.
        rim.shader = LinearGradient(0f, 0f, 0f, size.toFloat(),
            if (dark) 0x80FFFFFF.toInt() else 0x4DFFFFFF, if (dark) 0x38FFFFFF else 0x0DFFFFFF, Shader.TileMode.CLAMP)
        this.face = face
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) { if (w != oldW) paintFace() }

    override fun setPressed(pressed: Boolean) {
        if (pressed != isPressed) {
            press.aim(if (pressed) PRESSED else 1f, if (pressed) 0.18f else 0.32f, if (pressed) 1f else 0.55f)
            motor.start()
        }
        super.setPressed(pressed)
    }

    override fun onDetachedFromWindow() { motor.stop(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        if (face == null) return
        val installing = progress != null
        val size = width.toFloat()
        val middle = size / 2
        canvas.save()
        canvas.scale(press.value, press.value, middle, middle)
        // L'anneau a besoin de place autour.
        if (installing) canvas.scale(1 - 4 * ring.strokeWidth / size, 1 - 4 * ring.strokeWidth / size, middle, middle)
        canvas.drawRoundRect(0f, 0f, size, size, size * RADIUS, size * RADIUS, fill)
        if (installing) canvas.drawRoundRect(0f, 0f, size, size, size * RADIUS, size * RADIUS, shade)
        val half = rim.strokeWidth / 2
        canvas.drawRoundRect(half, half, size - half, size - half, size * RADIUS - half, size * RADIUS - half, rim)
        canvas.restore()
        if (installing) {
            val edge = ring.strokeWidth / 2
            val radius = (size - 2 * edge) * RADIUS
            shape.rewind()
            shape.addRoundRect(edge, edge, size - edge, size - edge, radius, radius, Path.Direction.CW)
            ring.alpha = 60
            canvas.drawPath(shape, ring)
            ring.alpha = 255
            measure.setPath(shape, false)
            line.rewind()
            measure.getSegment(0f, measure.length * reached.coerceIn(0f, 1f), line, true)
            canvas.rotate(90f, middle, middle)      // le tracé commence en bas à gauche : l'anneau part ainsi du haut
            canvas.drawPath(line, ring)
        }
    }

    companion object {
        /** Arrondi des coins, en part de la taille. */
        const val RADIUS = 0.235f
        private const val PRESSED = 0.9f
        /** Luminance sous laquelle le bord se confond avec le fond noir, soit un gris d'environ #303030. */
        private const val DARK = 0.03
    }
}
