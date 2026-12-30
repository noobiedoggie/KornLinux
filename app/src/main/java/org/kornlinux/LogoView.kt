package org.kornlinux

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import kotlin.random.Random

/** Le K glitché, dessiné dans une grille de 100 × 100, avec une fine barre de progression. */
class LogoView(context: Context) : View(context) {
    private class Band(val top: Float, val bottom: Float, val shift: Float, val appearsAt: Long)

    private val bands = listOf(
        Band(0f, 15f, 0f, 165), Band(16.5f, 27f, 13f, 0), Band(28.5f, 43f, 0f, 275), Band(44.5f, 55f, -15f, 110),
        Band(56.5f, 71f, 0f, 220), Band(72.5f, 82f, 9f, 55), Band(83.5f, 100f, 0f, 330),
    )
    private val letter = Path().apply {
        moveTo(12f, 0f)
        listOf(38f to 0f, 38f to 40f, 62f to 0f, 94f to 0f, 62f to 50f, 94f to 100f, 62f to 100f, 38f to 60f, 38f to 100f, 12f to 100f)
            .forEach { (x, y) -> lineTo(x, y) }
        close()
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private var start = 0L
    private var shown = 0f

    /** De 0 à 1, ou null pour ne pas afficher la barre. */
    var progress: Float? = null
        set(value) { field = value; invalidate() }

    init { contentDescription = context.getString(R.string.logo) }

    /** Les morceaux arrivent, sautent une fois, puis se stabilisent. */
    fun appear() = play(0)

    /** Seulement le saut, pour signaler une erreur. */
    fun glitch() = play(GLITCH_START)

    private fun play(from: Long) {
        start = SystemClock.uptimeMillis() - if (ValueAnimator.areAnimatorsEnabled()) from else DURATION
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val time = SystemClock.uptimeMillis() - start
        val size = height * 0.34f
        canvas.save()
        canvas.translate((width - size) / 2, (height - size) / 2)
        canvas.scale(size / 100, size / 100)
        bands.forEachIndexed { i, band ->
            val age = time - band.appearsAt
            if (age < 0) return@forEachIndexed
            val arriving = (1 - age / 170f).coerceAtLeast(0f)
            val jump = if (time in GLITCH_START until GLITCH_END) Random(time / 45 * 31 + i).nextInt(-26, 27) else 0
            canvas.save()
            canvas.translate(band.shift + jump + arriving * arriving * (if (i % 2 == 0) 70 else -70), 0f)
            canvas.clipRect(0f, band.top, 100f, band.bottom)
            canvas.drawPath(letter, paint)
            canvas.restore()
        }
        canvas.restore()

        val target = progress
        if (target != null) {
            shown += (target - shown) * 0.12f
            val density = resources.displayMetrics.density
            val left = width / 2 - 90 * density
            val y = height / 2 + size / 2 + 40 * density
            canvas.drawRect(left, y, left + 180 * density * shown, y + 1.5f * density, paint)
        }
        if (time < DURATION || target != null && target - shown > 0.001f) postInvalidateOnAnimation()
    }

    companion object {
        private const val GLITCH_START = 520L
        private const val GLITCH_END = 720L
        const val DURATION = 900L
    }
}
