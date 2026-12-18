package ru.zhenya3415.androidvm

import android.animation.ArgbEvaluator
import android.content.res.Configuration
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sqrt

// Нижний док. Режимы:
//  • плавающий — таблетка с отступами; с Liquid Glass вместо плашки стекло как в KernelSU
//    (FloatingBottomBar): vibrancy + blur + линза, поверхность 40% и блик по кромке;
//  • обычный — панель во всю ширину; с blur под ней размытое содержимое.
// Выбранная вкладка подсвечивается плашкой на пружине: она тянется за пальцем, при быстром
// движении растягивается, а цвет значка и подписи перетекает вместе с ней.
// В режиме Liquid Glass всё как в KernelSU (FloatingBottomBar): панель вырастает и «резиново» тянется за пальцем,
// на ней живой блик, плашка при нажатии становится линзой (вкладки внутри неё увеличены и преломляются),
// плашка растягивается по скорости, блик по кромке поворачивается за наклоном телефона
class DockLayout @JvmOverloads constructor(
    context: android.content.Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    // Что рисуется под доком (сцена: страницы и вложенные экраны)
    var backdropSource: View? = null

    // Вкладка выбрана перетаскиванием плашки
    var onTabDragged: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val renderer = BackdropRenderer(this)

    private var floating = true
    private var glass = false
    private var physical = false   // максимальная графика: физическое стекло вместо линзы KernelSU
    private var blurBar = false
    // Прозрачность стекла 0..1 (ползунок как в KernelSU): 0.5 — те же 40% поверхности, что в KernelSU,
    // 1 — почти чистая линза
    private var clarity = 0.5f

    private val blurEffect: RenderEffect by lazy { BackdropEffects.bar(density, night) }
    private var glassEffect: RenderEffect? = null
    private var glassW = 0
    private var glassH = 0

    private val rect = RectF()
    private val path = Path()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val linePaint = Paint()
    private val argb = ArgbEvaluator()
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }
    private val tabsPaint = Paint()
    private val panelClip = Path()
    private val easeOut = PathInterpolator(0f, 0f, 0.58f, 1f)

    // Отступ узла панели (запас под размытие и линзу) и узел линзы выбранной вкладки
    private val panelPad = context.px(40)
    private val indicatorPad = context.px(24)
    private val indicatorNode = RenderNode("dock-indicator")
    private val edgeMatrix = Matrix()
    private var panelEdge: SweepGradient? = null
    private var indicatorEdge: SweepGradient? = null
    private var dropShadowFilter: BlurMaskFilter? = null
    private var glowGradient: RadialGradient? = null
    private var glowRadius = 0f
    private val innerShadowNode = RenderNode("dock-inner-shadow")
    private val innerA = Path()
    private val innerB = Path()
    private val innerDiff = Path()
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var innerRadius = -1f

    // Угол блика по наклону телефона (KernelSU: rememberQuantizedGravityAngle)
    private val tilt = GravityLight(context, { display?.rotation ?: 0 }) {
        panelEdge = null
        indicatorEdge = null
        if (glass) invalidate()
    }

    private var selected = 0
    private var position = 0f
    private var press = 0f
    // Пружины KernelSU (DampedDragAnimation) переводятся в «отклик/затухание» так: отклик = 2π/√жёсткость
    private val positionSpring = Spring(response = 0.36f, damping = 0.78f, restDelta = 0.0005f) {
        position = it
        applyTints()
        checkRelease()
        invalidate()
    }
    private val pressSpring = Spring(response = 0.3f, damping = 0.62f) {
        press = it
        applyTints()
        invalidate()
    }
    // Размер плашки при нажатии: по X и по Y пружины разные, поэтому плашка слегка «дышит» (78/56 от покоя)
    private var pressScaleX = 1f
    private var pressScaleY = 1f
    private val pressScaleXSpring = Spring(response = responseOf(250f), damping = 0.6f) {
        pressScaleX = it
        invalidate()
    }
    private val pressScaleYSpring = Spring(response = responseOf(250f), damping = 0.7f) {
        pressScaleY = it
        invalidate()
    }
    // Подсветка панели под пальцем (InteractiveHighlight)
    private var highlight = 0f
    private val highlightSpring = Spring(response = responseOf(300f), damping = 0.5f) {
        highlight = it
        invalidate()
    }
    // Резиновое смещение всей панели за пальцем (offsetAnimation): накопленный сдвиг в px
    private var dragOffset = 0f
    private val offsetSpring = Spring(response = responseOf(300f), damping = 0.5f, restDelta = 0.5f) {
        dragOffset = it
        applyPanelOffset()
    }
    private var dragTarget = 0f
    private var lastRawX = 0f
    // Нажатие гаснет только когда плашка почти доехала (DampedDragAnimation.release)
    private var releasePending = false

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var dragging = false
    private var tracker: VelocityTracker? = null
    private var pressedItem: View? = null

    init {
        setWillNotDraw(false)
        // Линза выбранной вкладки и увеличенные значки выходят за границы дока
        clipChildren = false
        clipToPadding = false
        pressScaleXSpring.snapTo(1f)
        pressScaleYSpring.snapTo(1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (glass) tilt.start()
    }

    override fun onDetachedFromWindow() {
        tilt.stop()
        super.onDetachedFromWindow()
    }

    private val night: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    // Нужен ли док живой снимок содержимого (чтобы перерисовывать его при прокрутке)
    val needsBackdrop: Boolean get() = glass || blurBar

    fun configure(
        floating: Boolean,
        blur: Boolean,
        liquidGlass: Boolean,
        bottomInset: Int,
        clarity: Float = 0.5f,
        physicalGlass: Boolean = false,
    ) {
        this.clarity = clarity.coerceIn(0f, 1f)
        this.floating = floating
        this.glass = floating && liquidGlass
        this.physical = this.glass && physicalGlass
        this.blurBar = !floating && blur
        tuneSprings()
        if (isAttachedToWindow) { if (glass) tilt.start() else tilt.stop() }
        if (!glass) {
            offsetSpring.snapTo(0f)
            pressScaleXSpring.snapTo(1f)
            pressScaleYSpring.snapTo(1f)
            highlightSpring.snapTo(0f)
        }

        val lp = layoutParams as FrameLayout.LayoutParams
        lp.topMargin = 0
        if (floating) {
            lp.marginStart = context.px(20)
            lp.marginEnd = context.px(20)
            lp.bottomMargin = context.px(20)
        } else {
            // Обычный док уходит под жестовую полосу/кнопки навигации
            lp.marginStart = 0
            lp.marginEnd = 0
            lp.bottomMargin = -bottomInset
        }
        layoutParams = lp

        val pad = context.px(4)
        setPadding(pad, pad, pad, if (floating) pad else pad + bottomInset)
        // Стекло рисует свою тень сам (dropShadow из KernelSU), системная тень ему не нужна
        elevation = if (floating && !glass) context.px(8).toFloat() else 0f
        // В режиме стекла плашка при нажатии вырастает за пределы дока
        clipChildren = !glass
        clipToPadding = !glass
        // Тень мягкая и неплотная: на светлой теме док «парит», а не лежит на сером пятне
        // (в KernelSU: dropShadow radius 10dp, чёрный с alpha 0.2 на тёмной и 0.1 на светлой теме)
        outlineAmbientShadowColor = Color.argb(if (night) 50 else 14, 0, 0, 0)
        outlineSpotShadowColor = Color.argb(if (night) 120 else 52, 0, 0, 0)

        background = when {
            floating && !glass -> context.getDrawable(R.drawable.dock_background)
            !floating && !blurBar -> context.getDrawable(R.drawable.dock_docked_background)
            else -> null
        }
        outlineProvider = if (glass) null else android.view.ViewOutlineProvider.BACKGROUND
        glassEffect = null
        dropShadowFilter = null
        panelEdge = null
        indicatorEdge = null
        invalidateOutline()
        applyTints()
        invalidate()
    }

    fun setSelectedIndex(index: Int, animate: Boolean) {
        val changed = index != selected
        selected = index
        dragTarget = index.toFloat()
        if (!animate || !isLaidOut || width == 0) {
            positionSpring.snapTo(index.toFloat())
        } else {
            positionSpring.animateTo(index.toFloat())
            // KernelSU: смена вкладки (animateToValue) — это press() + release(): плашка «вспухает» и оседает.
            // После перетаскивания выбранный индекс уже совпадает, поэтому второй раз плашка не вспухает
            if (glass && changed) {
                pressAll()
                scheduleRelease()
            }
        }
    }

    // Пружины стекла — как у DampedDragAnimation в KernelSU: значение и нажатие spring(1, 1000)
    private fun tuneSprings() {
        if (glass) {
            positionSpring.tune(responseOf(1000f), 1f)
            pressSpring.tune(responseOf(1000f), 1f)
        } else {
            positionSpring.tune(0.36f, 0.78f)
            pressSpring.tune(0.3f, 0.62f)
        }
    }

    private fun pressAll() {
        pressSpring.animateTo(1f)
        pressScaleXSpring.animateTo(PRESSED_SCALE)
        pressScaleYSpring.animateTo(PRESSED_SCALE)
    }

    private fun releaseAll() {
        pressSpring.animateTo(0f)
        pressScaleXSpring.animateTo(1f)
        pressScaleYSpring.animateTo(1f)
    }

    private fun scheduleRelease() {
        releasePending = true
        checkRelease()
    }

    private fun checkRelease() {
        if (!releasePending) return
        val span = (childCount - 1).coerceAtLeast(1)
        val near = abs(position - positionSpring.targetValue) < span * 0.025f
        if (near || !positionSpring.isRunning) {
            releasePending = false
            releaseAll()
        }
    }

    // Панель резиново сдвигается за пальцем не больше чем на 4dp (EaseOut по доле ширины)
    private fun applyPanelOffset() {
        val total = width.toFloat()
        if (!glass || total <= 0f) {
            translationX = 0f
            return
        }
        val fraction = (dragOffset / total).coerceIn(-1f, 1f)
        translationX = 4f * density * sign(fraction) * easeOut.getInterpolation(abs(fraction))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        applyTints()
    }

    // Цвет значка и подписи зависит от того, насколько плашка рядом с вкладкой
    private fun applyTints() {
        val active = context.getColor(R.color.dock_active)
        val inactive = context.getColor(R.color.dock_inactive)
        for (i in 0 until childCount) {
            val item = getChildAt(i) as? ViewGroup ?: continue
            val t = (1f - abs(position - i)).coerceIn(0f, 1f)
            // Увеличение ×1.2 под линзой рисует сама линза (копия вкладок внутри неё), сами вкладки не масштабируются
            item.scaleX = 1f
            item.scaleY = 1f
            val color = argb.evaluate(t, inactive, active) as Int
            (item.getChildAt(0) as? ImageView)?.setColorFilter(color, PorterDuff.Mode.SRC_IN)
            (item.getChildAt(1) as? TextView)?.setTextColor(color)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val source = backdropSource
        if (source != null && canvas.isHardwareAccelerated) {
            if (glass) drawGlass(canvas, source) else if (blurBar) drawBlurBar(canvas, source)
        }
        if (!glass) drawIndicator(canvas)
    }

    // В режиме стекла плашка лежит поверх вкладок (как в KernelSU), поэтому рисуется после детей
    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (glass && canvas.isHardwareAccelerated) drawGlassIndicator(canvas)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidateOutline()
        applyPanelOffset()
    }

    private fun pillPath(w: Float, h: Float) {
        rect.set(0f, 0f, w, h)
        path.reset()
        path.addRoundRect(rect, h / 2f, h / 2f, Path.Direction.CW)
    }

    // Стекло как в KernelSU (FloatingBottomBar): мягкая тень (dropShadow 10dp), снимок содержимого под доком проходит
    // vibrancy (насыщенность 1.5), blur 4dp и линзу 24dp/24dp (см. BackdropEffects.glass), сверху поверхность
    // surfaceContainer с прозрачностью 40% (ползунок меняет её), подсветка под пальцем и блик по кромке с двумя
    // источниками света. При нажатии вся панель вырастает на 16dp (layerBlock в KernelSU)
    private fun drawGlass(canvas: Canvas, source: View) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()

        if (glassEffect == null || glassW != w || glassH != h) {
            glassEffect = BackdropEffects.glass(density, w, h, panelPad, physical, night)
            glassW = w
            glassH = h
        }

        drawDropShadow(canvas, wf, hf)

        // Рост панели при нажатии: scale = 1 + 16dp / ширина * progress, вокруг центра
        val s = 1f + 16f * density * press.coerceIn(0f, 1f) / wf
        val cx = wf / 2f
        val cy = hf / 2f
        val hw = wf / 2f * s
        val hh = hf / 2f * s
        rect.set(cx - hw, cy - hh, cx + hw, cy + hh)
        val pl = rect.left
        val pt = rect.top
        val pr = rect.right
        val pb = rect.bottom
        panelClip.reset()
        panelClip.addRoundRect(rect, hh, hh, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(panelClip)
        renderer.draw(canvas, source, context.getColor(R.color.screen_background), panelPad, glassEffect!!)
        fillPaint.shader = null
        fillPaint.color = withAlpha(context.getColor(R.color.dock_surface), surfaceAlpha())
        canvas.drawRect(pl, pt, pr, pb, fillPaint)
        drawPanelHighlight(canvas, wf, hf, pl, pt, pr, pb)
        canvas.restore()

        // Блик кромки панели: основной свет сверху слева и поворачивается за наклоном, слабый снизу (baseHighlight, alpha 0.75)
        val edge = panelEdge ?: edgeGradient(primaryDeg = tilt.degrees - 45f, secondaryDeg = 90f, secondary = 0.4f)
            .also { panelEdge = it }
        drawEdge(canvas, edge, cx, cy, pl, pt, pr, pb, 0.75f)
    }

    // dropShadow KernelSU: радиус 10dp, чёрный с alpha 0.2 на тёмной теме и 0.1 на светлой; рисуется только снаружи
    // панели, чтобы не темнить стекло изнутри
    private fun drawDropShadow(canvas: Canvas, wf: Float, hf: Float) {
        val filter = dropShadowFilter
            ?: BlurMaskFilter(10f * density, BlurMaskFilter.Blur.NORMAL).also { dropShadowFilter = it }
        shadowPaint.maskFilter = filter
        shadowPaint.color = Color.argb(if (night) 51 else 26, 0, 0, 0)
        pillPath(wf, hf)
        canvas.save()
        canvas.clipOutPath(path)
        rect.set(0f, 0f, wf, hf)
        canvas.drawRoundRect(rect, hf / 2f, hf / 2f, shadowPaint)
        canvas.restore()
    }

    // InteractiveHighlight KernelSU: пока палец на панели, вся она светлеет на 6% (режим Plus) и под плашкой
    // горит мягкое пятно радиусом 1.2 высоты (белый 12%, smoothstep от 0.5 до 1 радиуса)
    private fun drawPanelHighlight(canvas: Canvas, wf: Float, hf: Float, l: Float, t: Float, r: Float, b: Float) {
        val p = highlight.coerceIn(0f, 1f)
        if (p <= 0.001f) return
        highlightPaint.shader = null
        highlightPaint.color = Color.argb((255f * 0.06f * p).toInt(), 255, 255, 255)
        canvas.drawRect(l, t, r, b, highlightPaint)

        val count = childCount.coerceAtLeast(1)
        val tabW = (wf - paddingLeft - paddingRight) / count
        val radius = min(wf, hf) * 1.2f
        val gradient = glowGradient?.takeIf { glowRadius == radius } ?: run {
            val n = 8
            val colors = IntArray(n + 1)
            val pos = FloatArray(n + 1)
            for (i in 0..n) {
                val tt = i.toFloat() / n
                val x = if (tt <= 0.5f) 1f else 1f - (tt - 0.5f) / 0.5f
                val k = if (tt <= 0.5f) 1f else x * x * (3f - 2f * x)
                colors[i] = Color.argb((k * 255f).toInt(), 255, 255, 255)
                pos[i] = tt
            }
            RadialGradient(0f, 0f, radius, colors, pos, Shader.TileMode.CLAMP).also {
                glowGradient = it
                glowRadius = radius
            }
        }
        val px = ((position + 0.5f) * tabW + translationX).coerceIn(0f, wf)
        edgeMatrix.setTranslate(px, hf / 2f)
        gradient.setLocalMatrix(edgeMatrix)
        highlightPaint.shader = gradient
        highlightPaint.alpha = (255f * 0.12f * p).toInt()
        canvas.drawRect(l, t, r, b, highlightPaint)
        highlightPaint.shader = null
    }

    // В KernelSU поверхность — surfaceContainer с alpha 0.4. Ползунок: 0.5 → 0.4, левее плотнее, правее прозрачнее
    private fun surfaceAlpha(): Float =
        if (clarity <= 0.5f) 0.85f + (0.4f - 0.85f) * (clarity / 0.5f)
        else 0.4f + (0.04f - 0.4f) * ((clarity - 0.5f) / 0.5f)

    // Градиент блика по кромке (аналог BloomStroke с dualPeak из KernelSU): базовая белая линия 12%
    // и два пика, где кромка «смотрит» на источник света. Углы: 0° — вправо, 90° — вниз, по часовой
    private fun edgeGradient(primaryDeg: Float, secondaryDeg: Float, secondary: Float): SweepGradient {
        val base = 0.12f
        val n = 36
        val colors = IntArray(n + 1)
        val pos = FloatArray(n + 1)
        for (i in 0..n) {
            val deg = 360f * i / n
            val a = (base + (1f - base) * (peak(deg, primaryDeg) + secondary * peak(deg, secondaryDeg))).coerceIn(0f, 1f)
            colors[i] = Color.argb((a * 255f).toInt(), 255, 255, 255)
            pos[i] = i.toFloat() / n
        }
        return SweepGradient(0f, 0f, colors, pos)
    }

    private fun peak(deg: Float, center: Float): Float {
        var d = abs(deg - center) % 360f
        if (d > 180f) d = 360f - d
        val sigma = 38f
        return exp(-(d * d) / (2f * sigma * sigma))
    }

    // Рисует кромку капсулы [l,t,r,b]: резкая линия 1dp и мягкое свечение внутрь (innerBlurRadius 2dp)
    private fun drawEdge(
        canvas: Canvas, shader: SweepGradient, cx: Float, cy: Float,
        l: Float, t: Float, r: Float, b: Float, alpha: Float,
    ) {
        if (alpha <= 0.01f) return
        edgeMatrix.setTranslate(cx, cy)
        shader.setLocalMatrix(edgeMatrix)
        strokePaint.shader = shader
        val h = b - t

        var inset = 1.5f * density
        strokePaint.strokeWidth = 3f * density
        strokePaint.alpha = (alpha * 0.3f * 255f).toInt()
        rect.set(l + inset, t + inset, r - inset, b - inset)
        canvas.drawRoundRect(rect, h / 2f - inset, h / 2f - inset, strokePaint)

        inset = 0.5f * density
        strokePaint.strokeWidth = density
        strokePaint.alpha = (alpha * 255f).toInt()
        rect.set(l + inset, t + inset, r - inset, b - inset)
        canvas.drawRoundRect(rect, h / 2f - inset, h / 2f - inset, strokePaint)
        strokePaint.shader = null
        strokePaint.alpha = 255
    }

    private fun drawBlurBar(canvas: Canvas, source: View) {
        val surface = context.getColor(R.color.dock_surface)
        renderer.draw(canvas, source, context.getColor(R.color.screen_background), context.px(42), blurEffect)
        canvas.drawColor(withAlpha(surface, if (night) BAR_SURFACE_ALPHA_NIGHT else BAR_SURFACE_ALPHA_DAY))
        if (night) canvas.drawColor(withAlpha(Color.WHITE, BAR_NIGHT_FROST_ALPHA))
        linePaint.color = context.getColor(R.color.dock_stroke)
        canvas.drawRect(0f, 0f, width.toFloat(), density, linePaint)
    }

    // Плашка обычных режимов (без стекла): тянется за пальцем и растягивается при быстром движении
    private fun drawIndicator(canvas: Canvas) {
        val count = childCount
        if (count == 0) return
        val first = getChildAt(0)
        if (first.width == 0) return

        val contentLeft = paddingLeft.toFloat()
        val tabW = (width - paddingLeft - paddingRight).toFloat() / count
        // Быстро летящая плашка растягивается, как капля жидкости
        val speed = abs(positionSpring.velocity)
        val squash = min(speed * 0.05f, 0.16f) * tabW
        val grow = press * 5f * density
        var left = contentLeft + position * tabW - squash / 2f - grow
        var right = left + tabW + squash + 2 * grow
        val top = first.top.toFloat() - grow * 0.6f
        val bottom = first.bottom.toFloat() + grow * 0.6f
        // Плашка не выходит за таблетку: у края она сплющивается, а не вылезает наружу
        val limit = density
        if (left < limit) left = limit
        if (right > width - limit) right = width - limit
        if (right - left < tabW * 0.6f) return
        rect.set(left, top.coerceAtLeast(limit), right, bottom.coerceAtMost(height - limit))

        val radius = rect.height() / 2f
        canvas.save()
        if (floating) {
            pillPath(width.toFloat(), height.toFloat())
            canvas.clipPath(path)
        }
        fillPaint.shader = null
        fillPaint.color = context.getColor(R.color.dock_pill)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        canvas.restore()
    }

    // Размер и положение стеклянной плашки (DampedDragAnimation + layerBlock KernelSU): ширина вкладки × 56dp,
    // при нажатии растёт до 78/56 (по X и Y разными пружинами), а при движении тянется вдоль скорости
    private fun updateGlassRect(): Boolean {
        val count = childCount
        if (count == 0) return false
        val first = getChildAt(0)
        if (first.width == 0) return false
        val tabW = (width - paddingLeft - paddingRight).toFloat() / count
        val cx = paddingLeft + (position + 0.5f) * tabW
        val cy = (first.top + first.bottom) / 2f
        val span = (count - 1).coerceAtLeast(1).toFloat()
        val velocity = positionSpring.velocity / span / 10f
        val sx = pressScaleX / (1f - (velocity * 0.75f).coerceIn(-0.2f, 0.2f))
        val sy = pressScaleY * (1f - (velocity * 0.25f).coerceIn(-0.2f, 0.2f))
        val hw = tabW * sx / 2f
        val hh = first.height * sy / 2f
        rect.set(cx - hw, cy - hh, cx + hw, cy + hh)
        return true
    }

    // Выбранная вкладка как в KernelSU: в покое — прозрачная плашка 10% (чёрная на светлой теме, белая на тёмной);
    // при нажатии вырастает и становится линзой (lens 10dp/14dp с дисперсией 0.5, depthEffect), поверхность гаснет,
    // по кромке появляется блик и внутренняя тень
    private fun drawGlassIndicator(canvas: Canvas) {
        if (!updateGlassRect()) return
        val l = rect.left
        val t = rect.top
        val r = rect.right
        val b = rect.bottom
        val radius = (b - t) / 2f
        val pc = press.coerceIn(0f, 1f)

        // 1) линза: рисуется только пока плашка нажата
        if (pc > 0.02f) drawIndicatorLens(canvas, l, t, r, b, pc)

        // 2) поверхность
        val c = if (night) 255 else 0
        rect.set(l, t, r, b)
        fillPaint.shader = null
        fillPaint.color = Color.argb((255f * 0.10f * (1f - pc)).toInt(), c, c, c)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        fillPaint.color = Color.argb((255f * 0.03f * pc).toInt(), 0, 0, 0)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        // 3) блик по кромке: pillHighlight, свет справа (поворачивается за наклоном) и слабый снизу; alpha = прогресс нажатия
        val edge = indicatorEdge ?: edgeGradient(primaryDeg = tilt.degrees + 90f, secondaryDeg = 90f, secondary = 0.4f)
            .also { indicatorEdge = it }
        drawEdge(canvas, edge, (l + r) / 2f, (t + b) / 2f, l, t, r, b, pc)

        // 4) внутренняя тень: радиус 8dp, чёрный 15%, сдвиг вниз на радиус, растёт с нажатием
        drawInnerShadow(canvas, l, t, r, b, pc)
    }

    // Линза над содержимым под плашкой. В KernelSU это combinedBackdrop: сцена + стекло панели + копия вкладок
    // (tabsBackdrop) в цвете акцента с масштабом 1.2. Здесь в отдельный узел пишется то же самое: сцена, поверх неё
    // готовый узел панели с поверхностью, затем вкладки: значок и подпись перекрашены в акцент и увеличены.
    // Линзе нужен AGSL (Android 13+), на 12 плашка остаётся без преломления
    private fun drawIndicatorLens(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, pc: Float) {
        if (Build.VERSION.SDK_INT < 33 || !canvas.isHardwareAccelerated) return
        val source = backdropSource ?: return
        val w = r - l
        val h = b - t
        val pad = indicatorPad.toFloat()
        val effect = (if (physical) BackdropEffects.physicalIndicator(density, w, h, pad, pc, night) else null)
            ?: lensEffect(
                w, h, pad,
                refractionHeight = 10f * density * pc,
                refractionAmount = 14f * density * pc,
                depthEffect = true,
                chromaticAberration = 0.5f,
            ) ?: return

        val nodeW = ceil(w + 2f * pad).toInt()
        val nodeH = ceil(h + 2f * pad).toInt()
        indicatorNode.setPosition(0, 0, nodeW, nodeH)
        indicatorNode.setRenderEffect(effect)
        val rec = indicatorNode.beginRecording(nodeW, nodeH)
        try {
            rec.drawColor(context.getColor(R.color.screen_background))
            // Дальше координаты дока: левый верхний угол плашки лежит в (pad, pad) узла
            rec.translate(pad - l, pad - t)
            renderer.drawSource(rec, source)
            rec.save()
            rec.clipPath(panelClip)
            rec.translate(-panelPad.toFloat(), -panelPad.toFloat())
            rec.drawRenderNode(renderer.renderNode)
            rec.translate(panelPad.toFloat(), panelPad.toFloat())
            fillPaint.shader = null
            fillPaint.color = withAlpha(context.getColor(R.color.dock_surface), surfaceAlpha())
            rec.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)
            rec.restore()

            // Копия вкладок в акценте (LocalContentColor = primary), масштаб lerp(1, 1.2, progress)
            tabsPaint.colorFilter = PorterDuffColorFilter(context.getColor(R.color.dock_active), PorterDuff.Mode.SRC_IN)
            val lift = 1f + 0.2f * pc
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                rec.save()
                rec.translate(child.left.toFloat(), child.top.toFloat())
                rec.scale(lift, lift, child.width / 2f, child.height / 2f)
                rec.saveLayer(0f, 0f, child.width.toFloat(), child.height.toFloat(), tabsPaint)
                child.draw(rec)
                rec.restore()
                rec.restore()
            }
        } finally {
            indicatorNode.endRecording()
        }

        rect.set(l, t, r, b)
        path.reset()
        path.addRoundRect(rect, h / 2f, h / 2f, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)
        canvas.translate(l - pad, t - pad)
        canvas.drawRenderNode(indicatorNode)
        canvas.restore()
    }

    // InnerShadow KernelSU: полумесяц между формой и той же формой, сдвинутой вниз на радиус, размывается на радиус
    // и обрезается формой; цвет чёрный 15%, прозрачность и радиус растут с нажатием
    private fun drawInnerShadow(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, pc: Float) {
        if (pc < 0.02f) return
        val radius = (8f * density * pc).coerceAtLeast(1f)
        val w = r - l
        val h = b - t
        val nodeW = ceil(w).toInt()
        val nodeH = ceil(h).toInt()
        innerShadowNode.setPosition(0, 0, nodeW, nodeH)
        if (abs(radius - innerRadius) > 0.1f) {
            innerShadowNode.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL))
            innerRadius = radius
        }
        innerShadowNode.setAlpha(pc)

        rect.set(0f, 0f, w, h)
        innerA.reset()
        innerA.addRoundRect(rect, h / 2f, h / 2f, Path.Direction.CW)
        innerB.reset()
        innerB.addPath(innerA, 0f, radius)
        innerDiff.reset()
        innerDiff.op(innerA, innerB, Path.Op.DIFFERENCE)
        innerPaint.color = Color.argb((255f * 0.15f).toInt(), 0, 0, 0)
        val rec = innerShadowNode.beginRecording(nodeW, nodeH)
        try {
            rec.drawPath(innerDiff, innerPaint)
        } finally {
            innerShadowNode.endRecording()
        }

        canvas.save()
        canvas.translate(l, t)
        canvas.clipPath(innerA)
        canvas.drawRenderNode(innerShadowNode)
        canvas.restore()
    }

    // ---- Жесты: нажатие подсвечивает вкладку, плашку можно тянуть в любом режиме ----

    private fun itemAt(x: Float): View? {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (x >= c.left && x <= c.right) return c
        }
        return null
    }

    private fun setPressedItem(item: View?) {
        if (pressedItem === item) return
        pressedItem?.animate()?.alpha(1f)?.setDuration(260)?.start()
        pressedItem = item
        item?.animate()?.alpha(0.55f)?.setDuration(60)?.start()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                dragging = false
                tracker?.recycle()
                tracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                if (glass) pressGlass(ev.x, ev.rawX) else setPressedItem(itemAt(ev.x))
            }
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(ev)
                if (!dragging && abs(ev.x - downX) > touchSlop) {
                    startDrag(ev)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (!dragging) {
                setPressedItem(null)
                releaseGlass(cancelled = ev.actionMasked == MotionEvent.ACTION_CANCEL)
                tracker?.recycle()
                tracker = null
            }
        }
        return dragging
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                dragging = false
                tracker?.recycle()
                tracker = VelocityTracker.obtain().also { it.addMovement(ev) }
                if (glass) pressGlass(ev.x, ev.rawX) else setPressedItem(itemAt(ev.x))
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(ev)
                if (!dragging && abs(ev.x - downX) > touchSlop) startDrag(ev)
                if (dragging) dragTo(ev)
            }
            MotionEvent.ACTION_UP -> {
                tracker?.addMovement(ev)
                if (dragging) finishDrag(true) else {
                    setPressedItem(null)
                    releaseGlass(cancelled = false)
                }
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) finishDrag(false) else {
                setPressedItem(null)
                releaseGlass(cancelled = true)
            }
        }
        return true
    }

    private fun tabWidth(): Float =
        (width - paddingLeft - paddingRight).toFloat() / childCount.coerceAtLeast(1)

    // Liquid Glass: плашка оживает сразу при касании и прыгает под палец, а панель подсвечивается (как в KernelSU)
    private fun pressGlass(x: Float, rawX: Float) {
        val count = childCount
        if (count == 0) return
        lastRawX = rawX
        releasePending = false
        // Позиция пальца в системе дока без учёта резинового сдвига самой панели
        val index = ((x + translationX - paddingLeft) / tabWidth()).toInt().coerceIn(0, count - 1)
        dragTarget = index.toFloat()
        pressAll()
        highlightSpring.animateTo(1f)
        positionSpring.animateTo(dragTarget)
    }

    // Палец отпущен без перетаскивания: нажатие гаснет; при отмене плашка возвращается на выбранную вкладку
    private fun releaseGlass(cancelled: Boolean) {
        if (!glass) return
        highlightSpring.animateTo(0f)
        offsetSpring.animateTo(0f)
        if (cancelled) {
            dragTarget = selected.toFloat()
            positionSpring.animateTo(dragTarget)
        }
        scheduleRelease()
    }

    private fun startDrag(ev: MotionEvent) {
        dragging = true
        setPressedItem(null)
        parent?.requestDisallowInterceptTouchEvent(true)
        if (glass) {
            // Сдвиг считается от касания, а не от момента выхода за touchSlop
            pressAll()
            dragGlass(ev.rawX)
            return
        }
        positionSpring.stop()
        pressSpring.animateTo(1f)
        dragTo(ev)
    }

    private fun dragTo(ev: MotionEvent) {
        if (glass) dragGlass(ev.rawX) else dragPlain(ev.x)
    }

    // Стекло, как DampedDragAnimation в KernelSU: значение копит сдвиг пальца в долях вкладки и идёт к цели пружиной
    // (поэтому у плашки есть скорость и она растягивается); сама панель резиново тянется за пальцем не больше чем на 4dp
    private fun dragGlass(rawX: Float) {
        val dx = rawX - lastRawX
        lastRawX = rawX
        if (dx == 0f || childCount == 0) return
        val tabW = tabWidth()
        if (tabW <= 0f) return
        dragTarget = (dragTarget + dx / tabW).coerceIn(0f, (childCount - 1).toFloat())
        positionSpring.animateTo(dragTarget)
        dragOffset += dx
        offsetSpring.snapTo(dragOffset)
    }

    // Плашка идёт за пальцем; у краёв «резиновая»: тянется втрое слабее
    private fun dragPlain(x: Float) {
        val count = childCount
        if (count == 0) return
        val tabW = tabWidth()
        val raw = (x - paddingLeft) / tabW - 0.5f
        val max = (count - 1).toFloat()
        val value = when {
            raw < 0f -> raw * 0.33f
            raw > max -> max + (raw - max) * 0.33f
            else -> raw
        }
        positionSpring.snapTo(value)
    }

    private fun finishDrag(commit: Boolean) {
        dragging = false
        val count = childCount
        val tabW = tabWidth()
        tracker?.computeCurrentVelocity(1000)
        val tabsPerSecond = (tracker?.xVelocity ?: 0f) / tabW
        tracker?.recycle()
        tracker = null
        if (glass) {
            highlightSpring.animateTo(0f)
            offsetSpring.animateTo(0f)
            val target = if (commit) dragTarget.roundToInt().coerceIn(0, count - 1) else selected
            dragTarget = target.toFloat()
            positionSpring.animateTo(dragTarget)
            if (commit) {
                selected = target
                onTabDragged?.invoke(target)
            }
            scheduleRelease()
            return
        }
        pressSpring.animateTo(0f)
        // Бросок учитывается: плашка может проскочить на соседнюю вкладку
        val target = if (commit) {
            (position + tabsPerSecond * 0.12f).roundToInt().coerceIn(0, count - 1)
        } else selected
        positionSpring.animateTo(target.toFloat(), if (commit) tabsPerSecond else 0f)
        if (commit) {
            selected = target
            onTabDragged?.invoke(target)
        }
    }

    private companion object {
        // Плашка при нажатии растёт с 56dp до 78dp (pressedScale в KernelSU)
        const val PRESSED_SCALE = 78f / 56f

        // Пружина Compose spring(damping, stiffness) → «отклик» для Spring: 2π / √жёсткость
        fun responseOf(stiffness: Float): Float = (2.0 * Math.PI / sqrt(stiffness.toDouble())).toFloat()
    }
}
