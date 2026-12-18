package ru.zhenya3415.androidvm

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

// Вложенная страница (О приложении, Тема и стиль): рисует тень по левому краю и отдаёт жест «назад свайпом»
class PageLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    interface SwipeListener {
        fun onSwipeStart()
        fun onSwipeMove(dx: Float)
        fun onSwipeEnd(velocityX: Float, cancelled: Boolean)
    }

    var swipeListener: SwipeListener? = null

    // 0..1: насколько страница открыта (тень гаснет вместе с ней)
    var shown = 1f
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val shadowPaint = Paint()
    private var shadowShader: Shader? = null
    private var downX = 0f
    private var downY = 0f
    private var swiping = false
    private var tracker: VelocityTracker? = null

    init {
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (shown <= 0f || translationX <= 0.5f) return
        val w = 14f * density
        if (shadowShader == null) {
            shadowShader = LinearGradient(
                -w, 0f, 0f, 0f, Color.TRANSPARENT, Color.argb(46, 0, 0, 0), Shader.TileMode.CLAMP,
            )
            shadowPaint.shader = shadowShader
        }
        shadowPaint.alpha = (255 * shown).toInt()
        canvas.drawRect(-w, 0f, 0f, height.toFloat(), shadowPaint)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                swiping = false
                tracker?.recycle()
                tracker = VelocityTracker.obtain().also { track(it, ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                tracker?.let { track(it, ev) }
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                // Вправо и заметно горизонтальнее, чем вертикально: вертикальная прокрутка остаётся за списком
                if (!swiping && dx > slop && dx > abs(dy) * 1.5f) {
                    swiping = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    swipeListener?.onSwipeStart()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release()
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_MOVE -> {
                tracker?.let { track(it, ev) }
                if (swiping) swipeListener?.onSwipeMove(ev.rawX - downX - slop)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (swiping) {
                    tracker?.let { track(it, ev) }
                    tracker?.computeCurrentVelocity(1000)
                    val vx = tracker?.xVelocity ?: 0f
                    swiping = false
                    swipeListener?.onSwipeEnd(vx, ev.actionMasked == MotionEvent.ACTION_CANCEL)
                }
                release()
            }
        }
        return true
    }

    // Страница сама едет за пальцем, поэтому её собственные координаты (ev.x) «плывут» и дают обратную связь:
    // и смещение, и скорость берутся в экранных координатах
    private fun track(tracker: VelocityTracker, ev: MotionEvent) {
        val raw = MotionEvent.obtain(ev)
        raw.setLocation(ev.rawX, ev.rawY)
        tracker.addMovement(raw)
        raw.recycle()
    }

    private fun release() {
        tracker?.recycle()
        tracker = null
    }
}

// Стек вложенных страниц с переходами как в UINavigationController: страница выезжает справа,
// нижний слой сдвигается на треть и затемняется, закрытие можно тянуть пальцем
class SubPageHost(
    private val base: View,
    private val scrim: View,
    private val onFrame: () -> Unit,
) {
    private val spring = Spring(response = 0.42f, damping = 1f) { setProgress(it) }
    private var page: PageLayout? = null
    private var closing = false

    // Страница, «убранная» при уходе на другую вкладку: вернёмся на вкладку — она вернётся на место
    private var parked: PageLayout? = null
    private var parkAnimator: ValueAnimator? = null

    val current: PageLayout? get() = page
    val parkedPage: PageLayout? get() = parked
    val hasOpen: Boolean get() = page != null
    val hasParked: Boolean get() = parked != null

    private val width: Float get() = base.width.toFloat().coerceAtLeast(1f)

    init {
        spring.onEnd = {
            if (closing) finishClose()
        }
    }

    fun open(target: PageLayout, animate: Boolean = true) {
        if (page === target) {
            // Открыта (или закрывается): если закрывается — разворачиваем обратно с текущего места
            if (closing) {
                closing = false
                spring.animateTo(1f)
            }
            return
        }
        parkAnimator?.cancel()
        parked?.let { finishPark(it) }
        parked = null
        // Если уже открыта другая страница, она закрывается мгновенно
        if (page != null && page !== target) finishClose()
        page = target
        closing = false
        target.swipeListener = swipe
        target.visibility = View.VISIBLE
        scrim.visibility = View.VISIBLE
        if (animate) {
            spring.snapTo(0f)
            spring.animateTo(1f)
        } else {
            spring.snapTo(1f)
        }
    }

    fun close(target: PageLayout, animate: Boolean = true) {
        if (page === target) closeTop(animate)
    }

    fun closeTop(animate: Boolean = true) {
        val p = page ?: return
        if (!animate) {
            spring.stop()
            finishClose()
            return
        }
        if (closing) return
        closing = true
        p.visibility = View.VISIBLE
        spring.animateTo(0f)
    }

    // Уход на другую вкладку: страница не закрывается, а растворяется и запоминается (как стек вкладки в iOS)
    fun park(animate: Boolean = true) {
        val p = page ?: return
        if (closing) {
            finishClose()
            return
        }
        val progress = spring.value.coerceIn(0f, 1f)
        spring.stop()
        parkAnimator?.cancel()
        parked = p
        page = null
        if (!animate) {
            finishPark(p)
            return
        }
        val startAlpha = p.alpha
        parkAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = Motion.ios
            addUpdateListener {
                val k = 1f - it.animatedValue as Float
                p.alpha = startAlpha * k
                base.translationX = -progress * width * 0.3f * k
                scrim.alpha = progress * 0.18f * k
                onFrame()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: Animator) { cancelled = true }
                override fun onAnimationEnd(a: Animator) {
                    if (!cancelled) finishPark(p)
                }
            })
            start()
        }
    }

    // Возврат на вкладку: страница проявляется на том же месте, где её оставили
    fun unpark(animate: Boolean = true) {
        val p = parked ?: return
        parkAnimator?.cancel()
        parkAnimator = null
        val startAlpha = if (animate) p.alpha else 1f
        parked = null
        page = p
        closing = false
        p.swipeListener = swipe
        p.visibility = View.VISIBLE
        scrim.visibility = View.VISIBLE
        spring.snapTo(1f)
        p.translationX = 0f
        if (!animate) {
            p.alpha = 1f
            return
        }
        fun apply(t: Float) {
            p.alpha = t
            base.translationX = -t * width * 0.3f
            scrim.alpha = t * 0.18f
            onFrame()
        }
        apply(startAlpha)
        parkAnimator = ValueAnimator.ofFloat(startAlpha, 1f).apply {
            duration = 260
            interpolator = Motion.ios
            addUpdateListener { apply(it.animatedValue as Float) }
            start()
        }
    }

    private fun finishPark(p: PageLayout) {
        p.visibility = View.GONE
        p.alpha = 1f
        p.translationX = 0f
        p.shown = 1f
        base.translationX = 0f
        scrim.alpha = 0f
        scrim.visibility = View.GONE
        onFrame()
    }

    private fun finishClose() {
        spring.stop()
        closing = false
        page?.let {
            it.visibility = View.GONE
            it.translationX = 0f
            it.shown = 1f
        }
        page = null
        base.translationX = 0f
        scrim.alpha = 0f
        scrim.visibility = View.GONE
        onFrame()
    }

    private fun setProgress(p: Float) {
        val pg = page ?: return
        pg.translationX = (1f - p) * width
        pg.shown = p.coerceIn(0f, 1f)
        base.translationX = -p * width * 0.3f
        scrim.alpha = (p * 0.18f).coerceIn(0f, 1f)
        onFrame()
    }

    private val swipe = object : PageLayout.SwipeListener {
        override fun onSwipeStart() {
            spring.stop()
            closing = false
        }

        override fun onSwipeMove(dx: Float) {
            spring.snapTo((1f - dx / width).coerceIn(0f, 1f))
        }

        override fun onSwipeEnd(velocityX: Float, cancelled: Boolean) {
            val progress = spring.value
            val close = !cancelled && (velocityX > 900f || progress < 0.5f && velocityX > -400f)
            val v = -velocityX / width  // скорость прогресса в долях ширины за секунду
            if (close) {
                closing = true
                spring.animateTo(0f, v)
            } else {
                closing = false
                spring.animateTo(1f, v)
            }
        }
    }
}
