package ru.zhenya3415.androidvm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs

// Ползунок как в настройках KernelSU (Miuix Slider): толстая капсула, заливка слева, значок-«бусина»
// на конце заливки, точки ключевых значений, «магнит» к ним и тактильный отклик на каждом шаге.
// Параметры названы так же, как у Slider в KernelSU: valueRange, keyPoints, magnetThreshold,
// onValueChange / onValueChangeFinished.
// Сама Miuix в архиве с исходниками KernelSU отсутствует (это внешняя библиотека), поэтому вид
// воспроизведён по её использованию в ColorPaletteScreenMiuix.kt
class MiuixSlider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var minValue = 0f
        set(v) { field = v; invalidate() }
    var maxValue = 1f
        set(v) { field = v; invalidate() }

    // Точки на дорожке; «магнит» притягивает значение к ближайшей, если она ближе порога
    var keyPoints: List<Float> = emptyList()
        set(v) { field = v; invalidate() }
    var showKeyPoints = false
        set(v) { field = v; invalidate() }
    var magnetThreshold = 0f

    // Значение меняется пальцем; второй вызов — когда палец отпущен
    var onValueChange: ((Float) -> Unit)? = null
    var onValueChangeFinished: (() -> Unit)? = null

    var value: Float = 0f
        private set

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()

    private val trackColor = context.getColor(R.color.slider_track)
    private val fillColor = context.getColor(R.color.slider_fill)
    private val dotOnFill = context.getColor(R.color.slider_dot_on_fill)
    private val dotOnTrack = context.getColor(R.color.slider_dot_on_track)
    private val thumbColor = context.getColor(R.color.slider_thumb)

    // Заливка догоняет значение на пружине: рывки между шагами выглядят плавно
    private var shown = 0f
    private val spring = Spring(response = 0.2f, damping = 1f, restDelta = 0.0005f) {
        shown = it
        invalidate()
    }

    private var tracking = false

    init {
        isFocusable = true
        isClickable = true
    }

    fun setValue(v: Float, animate: Boolean) {
        value = v.coerceIn(minValue, maxValue)
        if (animate && isLaidOut) spring.animateTo(fraction(value)) else spring.snapTo(fraction(value))
    }

    private fun fraction(v: Float): Float =
        if (maxValue > minValue) ((v - minValue) / (maxValue - minValue)).coerceIn(0f, 1f) else 0f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = resources.getDimensionPixelSize(R.dimen.slider_height)
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(h, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f

        rect.set(0f, 0f, w, h)
        paint.color = trackColor
        canvas.drawRoundRect(rect, r, r, paint)

        // Центр бусины ходит от r до w - r, заливка всегда доходит до её правого края
        val span = w - 2f * r
        val thumbX = r + shown * span

        canvas.save()
        clip.reset()
        clip.addRoundRect(rect, r, r, Path.Direction.CW)
        canvas.clipPath(clip)

        paint.color = fillColor
        canvas.drawRect(0f, 0f, thumbX + r, h, paint)

        if (showKeyPoints) {
            val dot = 2f * density
            for (k in keyPoints) {
                val x = r + fraction(k) * span
                paint.color = if (x <= thumbX) dotOnFill else dotOnTrack
                canvas.drawCircle(x, h / 2f, dot, paint)
            }
        }
        canvas.restore()

        // Бусина: светлый кружок на конце заливки
        paint.color = thumbColor
        canvas.drawCircle(thumbX, h / 2f, r - 4f * density, paint)
    }

    private fun valueAt(x: Float): Float {
        val r = height / 2f
        val span = (width - 2f * r).coerceAtLeast(1f)
        val frac = ((x - r) / span).coerceIn(0f, 1f)
        val raw = minValue + frac * (maxValue - minValue)
        // Магнит: ближайшая ключевая точка в пределах порога
        val near = keyPoints.minByOrNull { abs(it - raw) }
        return if (near != null && abs(near - raw) <= magnetThreshold) near else raw
    }

    private fun move(x: Float) {
        val next = valueAt(x)
        spring.animateTo(fraction(next))
        if (next == value) return
        value = next
        performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
            else HapticFeedbackConstants.CLOCK_TICK,
        )
        onValueChange?.invoke(value)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = true
                // Экран с прокруткой не должен перехватывать жест у ползунка
                parent?.requestDisallowInterceptTouchEvent(true)
                move(event.x)
            }
            MotionEvent.ACTION_MOVE -> if (tracking) move(event.x)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (tracking) {
                tracking = false
                parent?.requestDisallowInterceptTouchEvent(false)
                onValueChangeFinished?.invoke()
            }
        }
        return true
    }

    // Стрелки на клавиатуре и в TalkBack: на один шаг между ключевыми точками (или 1/20 диапазона)
    private fun step(direction: Int) {
        val sorted = keyPoints.sorted()
        val next = when {
            sorted.isEmpty() -> value + direction * (maxValue - minValue) / 20f
            direction > 0 -> sorted.firstOrNull { it > value + 1e-4f } ?: maxValue
            else -> sorted.lastOrNull { it < value - 1e-4f } ?: minValue
        }.coerceIn(minValue, maxValue)
        if (next == value) return
        setValue(next, animate = true)
        onValueChange?.invoke(value)
        onValueChangeFinished?.invoke()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> { step(-1); true }
        KeyEvent.KEYCODE_DPAD_RIGHT -> { step(1); true }
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, minValue, maxValue, value,
        )
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
                val target = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE) ?: return false
                val near = keyPoints.minByOrNull { abs(it - target) } ?: target
                setValue(near, animate = true)
                onValueChange?.invoke(value)
                onValueChangeFinished?.invoke()
                return true
            }
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id -> { step(1); return true }
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id -> { step(-1); return true }
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun onDetachedFromWindow() {
        spring.stop()
        super.onDetachedFromWindow()
    }
}
