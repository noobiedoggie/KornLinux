package org.kornlinux

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.View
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
    private val shape = Path()
    private val line = Path()
    private val measure = PathMeasure()
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
        color = Ui.GREY
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }

    /** Installation en cours, de 0 à 1, ou null. */
    var progress: Float? = null
        set(value) { if (field != value) { field = value; invalidate() } }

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

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val image = image ?: return
        val installed = progress
        val inset = if (installed == null) 0f else 2 * ring.strokeWidth      // place de l'anneau
        val middle = width / 2f
        outline(shape, inset)
        canvas.save()
        canvas.clipPath(shape)
        canvas.drawColor(Ui.SURFACE)
        val w = max(image.intrinsicWidth, 1)
        val h = max(image.intrinsicHeight, 1)
        val room = width - 2 * inset
        // Une image sans fond tient entière dans la forme ; les autres la remplissent.
        val scale = if (loose) room * 0.8f / max(w, h) else room / min(w, h)
        image.setBounds((middle - w * scale / 2).roundToInt(), (middle - h * scale / 2).roundToInt(),
            (middle + w * scale / 2).roundToInt(), (middle + h * scale / 2).roundToInt())
        image.draw(canvas)
        if (installed != null) canvas.drawColor(0xAA000000.toInt()) else if (isPressed) canvas.drawColor(0x55000000)
        canvas.restore()
        if (dark) {
            outline(line, inset + edge.strokeWidth / 2)
            canvas.drawPath(line, edge)
        }
        if (installed != null) {
            outline(shape, ring.strokeWidth / 2)
            ring.alpha = 60
            canvas.drawPath(shape, ring)
            ring.alpha = 255
            measure.setPath(shape, false)
            line.rewind()
            measure.getSegment(0f, measure.length * installed.coerceIn(0f, 1f), line, true)
            canvas.rotate(90f, middle, middle)      // le tracé commence en bas à gauche : l'anneau part ainsi du haut
            canvas.drawPath(line, ring)
        }
    }

    private fun outline(path: Path, inset: Float) {
        val radius = (width - 2 * inset) * RADIUS
        path.rewind()
        path.addRoundRect(inset, inset, width - inset, height - inset, radius, radius, Path.Direction.CW)
    }

    private companion object {
        const val RADIUS = 0.22f
        /** Luminance sous laquelle le bord se confond avec le fond noir, soit un gris d'environ #303030. */
        const val DARK = 0.03
    }
}
