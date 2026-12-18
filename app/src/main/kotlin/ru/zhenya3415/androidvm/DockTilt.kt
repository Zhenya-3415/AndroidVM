package ru.zhenya3415.androidvm

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.roundToInt

// Наклон телефона для блика Liquid Glass. В KernelSU это rememberQuantizedGravityAngle (FloatingBottomBar.kt):
// основной источник света у блика поворачивается за направлением «вверх», угол округляется до 3°,
// а при почти плоском положении (|g_xy| ≤ 0.1, ≈ 6° наклона) свет возвращается наверх.
// [rotation] — текущий поворот экрана (Surface.ROTATION_*), [onChange] вызывается только когда угол сменился
class GravityLight(
    context: Context,
    private val rotation: () -> Int,
    private val onChange: () -> Unit,
) : SensorEventListener {

    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? =
        manager?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var started = false

    // Угол света в радианах, экранные координаты: 0 — вправо, π/2 — вниз; по умолчанию вверх
    var angle: Float = REST_ANGLE
        private set

    val degrees: Float get() = Math.toDegrees(angle.toDouble()).toFloat()

    fun start() {
        val s = sensor ?: return
        if (started) return
        started = manager?.registerListener(this, s, SensorManager.SENSOR_DELAY_UI) == true
    }

    fun stop() {
        if (!started) return
        manager?.unregisterListener(this)
        started = false
        set(REST_ANGLE)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val vx = event.values[0] / SensorManager.GRAVITY_EARTH
        val vy = event.values[1] / SensorManager.GRAVITY_EARTH
        // Вектор «вверх» из осей устройства в оси экрана (y вниз) с учётом поворота экрана
        val sx: Float
        val sy: Float
        when (rotation()) {
            Surface.ROTATION_90 -> { sx = -vy; sy = -vx }
            Surface.ROTATION_180 -> { sx = -vx; sy = vy }
            Surface.ROTATION_270 -> { sx = vy; sy = vx }
            else -> { sx = vx; sy = -vy }
        }
        val next = if (sx * sx + sy * sy > THRESHOLD_SQ) {
            (atan2(sy, sx) / STEP).roundToInt() * STEP
        } else REST_ANGLE
        set(next)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun set(value: Float) {
        if (value == angle) return
        angle = value
        onChange()
    }

    private companion object {
        const val REST_ANGLE = (-PI / 2).toFloat()
        const val STEP = (3.0 * PI / 180.0).toFloat()
        const val THRESHOLD_SQ = 0.01f
    }
}
