package ru.zhenya3415.androidvm

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.roundToInt

// Текст меняется плавно: старое гаснет, новое проявляется. Не мигает, если значение то же
fun TextView.setTextSmooth(value: CharSequence) {
    val pending = getTag(R.id.tag_pending_text) as? CharSequence
    val current = pending ?: text
    if (current.toString() == value.toString()) return
    if (!isLaidOut || !isShown) {
        setTag(R.id.tag_pending_text, null)
        animate().cancel()
        alpha = 1f
        text = value
        return
    }
    setTag(R.id.tag_pending_text, value)
    if (pending != null) return  // гашение уже идёт, в конце возьмётся последнее значение
    animate().alpha(0f).setDuration(110).withEndAction {
        (getTag(R.id.tag_pending_text) as? CharSequence)?.let { text = it }
        setTag(R.id.tag_pending_text, null)
        animate().alpha(1f).setDuration(220).setInterpolator(Motion.ios).start()
    }.start()
}

// Раскрытие и сворачивание блока (описание параметра, скрытая строка). Один аниматор на всё сразу:
// высота блока, прозрачность, отступ и поворот стрелки идут от одной доли 0..1 на кривой iOS.
// Всё, что ниже блока, смещается вместе с ним в том же кадре (это обычный проход макета, а не отдельная
// анимация соседей), поэтому ничего не отстаёт и не прыгает. Прерывание на лету продолжается с текущего места
class Collapsible(
    private val view: View,
    private val arrow: View? = null,
    private val arrowDegrees: Float = 180f,
) {
    private val baseTopMargin = (view.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0
    private var fraction = 1f
    private var natural = 0
    private var animator: ValueAnimator? = null

    fun set(expanded: Boolean, animate: Boolean) {
        animator?.cancel()
        animator = null
        val target = if (expanded) 1f else 0f
        val parentWidth = (view.parent as? View)?.width ?: 0
        if (!animate || !view.isLaidOut || parentWidth == 0) {
            settle(target)
            return
        }
        // Высота «по содержимому» при данной ширине: нужна заранее, чтобы анимировать число, а не wrap_content
        view.measure(
            View.MeasureSpec.makeMeasureSpec(parentWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        natural = view.measuredHeight
        if (view.visibility != View.VISIBLE) {
            apply(fraction)
            view.visibility = View.VISIBLE
        }
        animator = ValueAnimator.ofFloat(fraction, target).apply {
            duration = DURATION
            interpolator = Motion.ios
            addUpdateListener { apply(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: Animator) { cancelled = true }
                override fun onAnimationEnd(a: Animator) {
                    if (!cancelled) settle(target)
                }
            })
            start()
        }
    }

    private fun apply(f: Float) {
        fraction = f
        val lp = view.layoutParams as ViewGroup.MarginLayoutParams
        lp.height = (natural * f).roundToInt()
        lp.topMargin = (baseTopMargin * f).roundToInt()
        view.layoutParams = lp
        view.alpha = f
        arrow?.rotation = arrowDegrees * f
    }

    // Конечное состояние без промежуточных высот: раскрыт — wrap_content, свёрнут — gone
    private fun settle(f: Float) {
        fraction = f
        val lp = view.layoutParams as ViewGroup.MarginLayoutParams
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
        lp.topMargin = baseTopMargin
        view.layoutParams = lp
        view.alpha = 1f
        view.visibility = if (f > 0f) View.VISIBLE else View.GONE
        arrow?.rotation = arrowDegrees * f
    }

    private companion object {
        const val DURATION = 360L
    }
}

// iOS-подсветка нажатия: элемент быстро тускнеет и плавно возвращается
fun View.pressFade(minAlpha: Float = 0.4f) {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate().alpha(minAlpha).setDuration(60).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().alpha(1f).setDuration(260).start()
        }
        false
    }
}

// Тактильный отклик как в iOS. Система сама учитывает пользовательскую настройку вибрации.
// SELECT — выбор пункта и смена вкладки, TOGGLE — переключатель (on = включили), CONFIRM — подтверждение действия
enum class Haptic { SELECT, TOGGLE_ON, TOGGLE_OFF, CONFIRM }

fun View.haptic(kind: Haptic) {
    val constant = when (kind) {
        Haptic.SELECT ->
            if (android.os.Build.VERSION.SDK_INT >= 34) android.view.HapticFeedbackConstants.SEGMENT_TICK
            else android.view.HapticFeedbackConstants.CLOCK_TICK
        Haptic.TOGGLE_ON ->
            if (android.os.Build.VERSION.SDK_INT >= 34) android.view.HapticFeedbackConstants.TOGGLE_ON
            else android.view.HapticFeedbackConstants.CONFIRM
        Haptic.TOGGLE_OFF ->
            if (android.os.Build.VERSION.SDK_INT >= 34) android.view.HapticFeedbackConstants.TOGGLE_OFF
            else android.view.HapticFeedbackConstants.CLOCK_TICK
        Haptic.CONFIRM -> android.view.HapticFeedbackConstants.CONFIRM
    }
    performHapticFeedback(constant)
}
