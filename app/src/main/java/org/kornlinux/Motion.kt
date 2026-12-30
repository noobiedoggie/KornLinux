package org.kornlinux

import android.view.Choreographer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Un ressort : il part de sa position et de sa vitesse actuelles, donc changer d'avis en route ne se voit pas.
 * [step] calcule la position exacte : le mouvement est le même à 60 et à 120 images par seconde.
 */
class Spring(var value: Float = 0f) {
    var velocity = 0f
    var target = value
        private set
    private var omega = 1f
    private var damping = 1f

    /** Vise [target] : [response] est la durée d'une oscillation en secondes, [damping] vaut 1 pour ne jamais dépasser. */
    fun aim(target: Float, response: Float, damping: Float = 1f) {
        this.target = target
        this.damping = damping
        omega = (2 * PI / response).toFloat()
    }

    /** Place sans animer. */
    fun put(value: Float) {
        this.value = value
        target = value
        velocity = 0f
    }

    /** Avance de [dt] secondes. */
    fun step(dt: Float) {
        val from = value - target
        if (damping < 1f) {
            val fall = damping * omega
            val turn = omega * sqrt(1 - damping * damping)
            val b = (velocity + fall * from) / turn
            val left = exp(-fall * dt)
            val c = cos(turn * dt)
            val s = sin(turn * dt)
            value = target + left * (from * c + b * s)
            velocity = left * ((b * turn - fall * from) * c - (from * turn + fall * b) * s)
        } else {
            val b = velocity + omega * from
            val left = exp(-omega * dt)
            value = target + left * (from + b * dt)
            velocity = left * (velocity - omega * b * dt)
        }
    }

    /** Vrai quand le reste du mouvement, à [near] près, ne se verrait plus. */
    fun isStill(near: Float) = abs(value - target) < near && abs(velocity) < near * 40
}

/** Un fondu : va de sa valeur actuelle à une autre en un temps donné, départ et arrivée en douceur. */
class Fade(value: Float = 0f) {
    var value = value
        private set
    private var from = value
    private var to = value
    private var clock = 0f
    private var delay = 0f
    private var time = 0f
    val isStill get() = clock >= delay + time

    fun aim(to: Float, delay: Float, time: Float) {
        from = value
        this.to = to
        this.delay = delay
        this.time = time
        clock = 0f
    }

    fun put(value: Float) {
        this.value = value
        from = value
        to = value
        clock = delay + time
    }

    fun step(dt: Float) {
        clock += dt
        val t = if (time <= 0f) 1f else ((clock - delay) / time).coerceIn(0f, 1f)
        value = from + (to - from) * t * t * (3 - 2 * t)
    }
}

/**
 * Appelle [step] à chaque image de l'écran avec le temps écoulé en secondes, jusqu'à ce qu'il rende faux, puis [end].
 * Une image en retard ne fait pas sauter le mouvement : il reprend où il en était.
 */
class Motor(private val end: () -> Unit = {}, private val step: (Float) -> Boolean) : Choreographer.FrameCallback {
    private val clock = Choreographer.getInstance()
    private var last = 0L
    var isRunning = false
        private set

    fun start() {
        if (isRunning) return
        isRunning = true
        last = 0
        clock.postFrameCallback(this)
    }

    fun stop() {
        isRunning = false
        clock.removeFrameCallback(this)
    }

    override fun doFrame(now: Long) {
        if (!isRunning) return
        val passed = (now - last) / 1e9f
        val dt = if (last == 0L) FRAME else if (passed > LATE) 2 * FRAME else passed
        last = now
        val more = step(dt)
        // [step] a pu tout arrêter.
        if (!isRunning) return
        if (more) return clock.postFrameCallback(this)
        isRunning = false
        end()
    }

    private companion object {
        const val FRAME = 1 / 120f
        const val LATE = 0.034f
    }
}
