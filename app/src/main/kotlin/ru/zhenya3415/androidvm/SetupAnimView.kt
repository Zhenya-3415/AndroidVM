package ru.zhenya3415.androidvm

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

// Плавная анимация экранов приветствия и завершения: расходящиеся кольца вокруг круга со значком.
// Значок появляется с лёгким «пружинным» увеличением, кольца пульсируют, пока экран открыт
class SetupAnimView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val accent = context.getColor(R.color.dock_active)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2f
        color = accent
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accent
    }
    private var icon: Drawable? = null

    private var phase = 0f
    private var intro = 1f
    private val loop = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 3600
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }
    private val introAnim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 900
        interpolator = OvershootInterpolator(1.4f)
        addUpdateListener {
            intro = it.animatedValue as Float
            invalidate()
        }
    }

    fun setIcon(resId: Int) {
        icon = context.getDrawable(resId)?.mutate()?.also { it.setTint(0xFFFFFFFF.toInt()) }
        invalidate()
    }

    // Проиграть появление значка заново (при смене шага)
    fun replayIntro() {
        intro = 0f
        introAnim.cancel()
        introAnim.start()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        loop.start()
    }

    override fun onDetachedFromWindow() {
        loop.cancel()
        introAnim.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val base = min(width, height) * 0.17f

        // Три кольца с разным сдвигом фазы: расходятся и гаснут
        val fade = intro.coerceIn(0f, 1f)
        for (i in 0 until 3) {
            val t = (phase + i / 3f) % 1f
            val radius = base * (1.15f + 2.0f * t)
            val inv = 1f - t
            ring.alpha = (255 * 0.40f * inv * inv * fade).toInt()
            canvas.drawCircle(cx, cy, radius, ring)
        }

        // Круг дышит еле заметно
        val breathe = 1f + 0.03f * sin(2.0 * PI * phase).toFloat()
        val scale = intro.coerceAtLeast(0f)
        val r = base * breathe * scale
        fill.alpha = (255 * fade).toInt()
        canvas.drawCircle(cx, cy, r, fill)

        icon?.let {
            val half = (base * 0.55f * scale).toInt()
            it.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            it.alpha = (255 * fade).toInt()
            it.draw(canvas)
        }
    }
}
