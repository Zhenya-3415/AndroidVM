package ru.zhenya3415.androidvm

import android.view.Choreographer
import android.view.animation.PathInterpolator
import kotlin.math.abs
import kotlin.math.min

// Пружина как в iOS: задаётся «откликом» (за сколько секунд примерно доходит) и затуханием.
// damping = 1 — без отскока (переходы между экранами), меньше 1 — упругий отскок (док, тумблеры).
// Перезапуск на лету сохраняет скорость, поэтому прерванные анимации не дёргаются.
// Только главный поток
class Spring(
    response: Float,
    damping: Float,
    private val restDelta: Float = 0.001f,
    private val onUpdate: (Float) -> Unit,
) {
    private var stiffness = (2 * Math.PI / response).let { (it * it).toFloat() }
    private var drag = (4 * Math.PI * damping / response).toFloat()

    var value = 0f
        private set
    var velocity = 0f
        private set
    var onEnd: (() -> Unit)? = null

    val isRunning: Boolean get() = running

    // Куда пружина идёт сейчас (у остановившейся — где стоит)
    val targetValue: Float get() = target

    // Меняет упругость на лету: значение и скорость сохраняются
    fun tune(response: Float, damping: Float) {
        stiffness = (2 * Math.PI / response).let { (it * it).toFloat() }
        drag = (4 * Math.PI * damping / response).toFloat()
    }

    private var target = 0f
    private var running = false
    private var lastNanos = 0L
    private val frame = Choreographer.FrameCallback { step(it) }

    fun snapTo(v: Float) {
        stop()
        value = v
        target = v
        velocity = 0f
        onUpdate(v)
    }

    // initialVelocity — в единицах значения за секунду; null — сохранить текущую
    fun animateTo(to: Float, initialVelocity: Float? = null) {
        target = to
        if (initialVelocity != null) velocity = initialVelocity
        if (!running) {
            running = true
            lastNanos = 0L
            Choreographer.getInstance().postFrameCallback(frame)
        }
    }

    fun stop() {
        if (running) {
            running = false
            Choreographer.getInstance().removeFrameCallback(frame)
        }
    }

    private fun step(nanos: Long) {
        if (!running) return
        val dt = if (lastNanos == 0L) 1f / 60f else min((nanos - lastNanos) / 1e9f, 0.05f)
        lastNanos = nanos
        // Мелкими шагами: так пружина устойчива и при просадках кадров
        var left = dt
        while (left > 0f) {
            val h = min(left, 1f / 240f)
            val accel = -stiffness * (value - target) - drag * velocity
            velocity += accel * h
            value += velocity * h
            left -= h
        }
        if (abs(value - target) < restDelta && abs(velocity) < restDelta * 10f) {
            running = false
            value = target
            velocity = 0f
            onUpdate(value)
            onEnd?.invoke()
            return
        }
        onUpdate(value)
        Choreographer.getInstance().postFrameCallback(frame)
    }
}

object Motion {
    // Кривая iOS для листов и навигации: быстрый старт, длинное мягкое торможение
    val ios = PathInterpolator(0.32f, 0.72f, 0f, 1f)
}
