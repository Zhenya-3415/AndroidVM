package ru.zhenya3415.androidvm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CompoundButton
import kotlin.math.abs

// Тумблер как в iOS: 51×31 dp, белая «капля» с тенью, при нажатии удлиняется, ходит на пружине
// и тянется пальцем. Это CompoundButton, поэтому isChecked, слушатель и toggle() работают как у Switch
class IosSwitch @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : CompoundButton(context, attrs) {

    private val density = resources.displayMetrics.density
    private val trackW = 51f * density
    private val trackH = 31f * density
    private val thumbH = 27f * density
    private val gap = 2f * density
    private val stretch = 5f * density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private val onColor = context.getColor(R.color.switch_on)
    private val offColor = context.getColor(R.color.switch_off)

    private var position = 0f  // 0 — выключен, 1 — включён
    private var press = 0f
    private val move = Spring(response = 0.32f, damping = 0.78f) {
        position = it
        invalidate()
    }
    private val squeeze = Spring(response = 0.26f, damping = 0.8f) {
        press = it
        invalidate()
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var downX = 0f
    private var startPosition = 0f
    private var dragged = false

    // Поля класса создаются после конструктора CompoundButton, а он сам вызывает setChecked:
    // до конца инициализации (ready) пружины трогать нельзя
    private var ready = false

    init {
        buttonDrawable = null
        background = null
        isClickable = true
        isFocusable = true
        position = if (isChecked) 1f else 0f
        move.snapTo(position)
        ready = true
    }

    // Нажатие на тумблер или на всю строку настроек
    override fun toggle() {
        super.toggle()
        if (ready && isShown) haptic(if (isChecked) Haptic.TOGGLE_ON else Haptic.TOGGLE_OFF)
    }

    override fun setChecked(checked: Boolean) {
        val changed = checked != isChecked
        super.setChecked(checked)
        if (!ready) return
        val target = if (checked) 1f else 0f
        if (isAttachedToWindow && isLaidOut) {
            if (changed || position != target) move.animateTo(target)
        } else {
            move.snapTo(target)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(trackW.toInt(), trackH.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val t = position.coerceIn(0f, 1f)
        paint.color = blend(offColor, onColor, t)
        rect.set(0f, 0f, trackW, trackH)
        canvas.drawRoundRect(rect, trackH / 2, trackH / 2, paint)

        val thumbW = thumbH + stretch * press
        val travel = trackW - 2 * gap - thumbW
        val left = gap + travel * position
        val top = (trackH - thumbH) / 2
        // Тень капли: несколько слоёв, чтобы край был мягким
        paint.color = Color.argb(22, 0, 0, 0)
        rect.set(left - density, top + density, left + thumbW + density, top + thumbH + 3 * density)
        canvas.drawRoundRect(rect, thumbH / 2 + density, thumbH / 2 + density, paint)
        paint.color = Color.argb(30, 0, 0, 0)
        rect.set(left, top + density, left + thumbW, top + thumbH + 1.5f * density)
        canvas.drawRoundRect(rect, thumbH / 2, thumbH / 2, paint)
        paint.color = Color.WHITE
        rect.set(left, top, left + thumbW, top + thumbH)
        canvas.drawRoundRect(rect, thumbH / 2, thumbH / 2, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                startPosition = position
                dragged = false
                squeeze.animateTo(1f)
                move.stop()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                if (!dragged && abs(dx) > slop) {
                    dragged = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragged) {
                    val travel = trackW - 2 * gap - thumbH
                    move.snapTo((startPosition + dx / travel).coerceIn(0f, 1f))
                }
            }
            MotionEvent.ACTION_UP -> {
                squeeze.animateTo(0f)
                if (dragged) {
                    val on = position > 0.5f
                    if (on != isChecked) {
                        isChecked = on
                        haptic(if (on) Haptic.TOGGLE_ON else Haptic.TOGGLE_OFF)
                    } else {
                        move.animateTo(if (on) 1f else 0f)
                    }
                } else {
                    performClick()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                squeeze.animateTo(0f)
                move.animateTo(if (isChecked) 1f else 0f)
            }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        move.stop()
        squeeze.stop()
        super.onDetachedFromWindow()
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(x: Int, y: Int) = (x + (y - x) * t).toInt()
        return Color.argb(
            ch(Color.alpha(a), Color.alpha(b)),
            ch(Color.red(a), Color.red(b)),
            ch(Color.green(a), Color.green(b)),
            ch(Color.blue(a), Color.blue(b)),
        )
    }

    // TalkBack: читается как обычный переключатель («включено / выключено»), а не как безымянная кнопка
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = isChecked
    }
}
