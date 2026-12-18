package ru.zhenya3415.androidvm

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import ru.zhenya3415.glassphysics.GlassLighting
import ru.zhenya3415.glassphysics.GlassMaterial
import ru.zhenya3415.glassphysics.GlassShape
import ru.zhenya3415.glassphysics.PhysicalGlass
import ru.zhenya3415.glassphysics.Rgb

// Общие вещи для эффектов «как в KernelSU»: размытие и Liquid Glass (линза — в LiquidLens.kt).
// В KernelSU это делает Compose-библиотека backdrop; здесь то же самое на View:
// содержимое под панелью рисуется в RenderNode, к нему применяется RenderEffect (API 31+)

internal fun Context.px(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

// Нижняя панель без плавающего дока: подъём яркости размытого содержимого и прозрачность поверхности поверх него.
// Поверхность прозрачнее, чем в KernelSU (87%): иначе размытие почти не видно. День 72%, ночь 50% и лёгкий белый налёт
internal const val BAR_NIGHT_BRIGHTNESS = 1.35f
internal const val BAR_SURFACE_ALPHA_DAY = 0.72f
internal const val BAR_SURFACE_ALPHA_NIGHT = 0.5f
internal const val BAR_NIGHT_FROST_ALPHA = 0.05f

internal fun withAlpha(color: Int, alpha: Float): Int =
    (color and 0x00FFFFFF) or ((alpha * 255f).toInt() shl 24)

// Рисует в [owner] размытую копию [source] (то, что находится под панелью)
class BackdropRenderer(private val owner: View) {

    private val node = RenderNode("backdrop")
    private val ownerPos = IntArray(2)
    private val sourcePos = IntArray(2)
    private var appliedEffect: RenderEffect? = null

    // Узел с последним записанным кадром: его можно вложить в другую запись (линза выбранной вкладки)
    val renderNode: RenderNode get() = node

    // Рисует в [canvas] (в координатах владельца) живое содержимое [source] без эффектов
    fun drawSource(canvas: Canvas, source: View) {
        owner.getLocationInWindow(ownerPos)
        source.getLocationInWindow(sourcePos)
        canvas.save()
        canvas.translate((sourcePos[0] - ownerPos[0]).toFloat(), (sourcePos[1] - ownerPos[1]).toFloat())
        source.draw(canvas)
        canvas.restore()
    }

    // [pad] — запас вокруг панели, чтобы размытие у краёв брало настоящие пиксели, а не растягивало край
    fun draw(canvas: Canvas, source: View, background: Int, pad: Int, effect: RenderEffect) {
        if (!canvas.isHardwareAccelerated) return
        val w = owner.width
        val h = owner.height
        if (w <= 0 || h <= 0) return

        owner.getLocationInWindow(ownerPos)
        source.getLocationInWindow(sourcePos)
        val dx = (ownerPos[0] - sourcePos[0]).toFloat()
        val dy = (ownerPos[1] - sourcePos[1]).toFloat()

        val nodeW = w + 2 * pad
        val nodeH = h + 2 * pad
        node.setPosition(0, 0, nodeW, nodeH)
        if (effect !== appliedEffect) {
            node.setRenderEffect(effect)
            appliedEffect = effect
        }

        val recording = node.beginRecording(nodeW, nodeH)
        try {
            recording.drawColor(background)
            recording.translate(pad - dx, pad - dy)
            source.draw(recording)
        } finally {
            node.endRecording()
        }

        canvas.save()
        canvas.clipRect(0f, 0f, w.toFloat(), h.toFloat())
        canvas.translate(-pad.toFloat(), -pad.toFloat())
        canvas.drawRenderNode(node)
        canvas.restore()
    }
}

object BackdropEffects {

    fun blur(sigmaPx: Float): RenderEffect =
        RenderEffect.createBlurEffect(sigmaPx, sigmaPx, Shader.TileMode.CLAMP)

    // Размытие нижней панели (не плавающий док). Само по себе размытое содержимое тёмной темы почти чёрное
    // (страница чёрная, карточки #242424), а сверху лежит тёмная поверхность — выходит темнее сплошного дока.
    // Поэтому, как vibrancy в стекле KernelSU, добавляем насыщенность 1.5, а в тёмной теме ещё и поднимаем яркость
    fun bar(density: Float, night: Boolean): RenderEffect {
        val matrix = ColorMatrix().apply { setSaturation(1.5f) }
        if (night) {
            val k = BAR_NIGHT_BRIGHTNESS
            matrix.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        k, 0f, 0f, 0f, 0f,
                        0f, k, 0f, 0f, 0f,
                        0f, 0f, k, 0f, 0f,
                        0f, 0f, 0f, 1f, 0f,
                    )
                )
            )
        }
        val vibrant = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix))
        val sigma = 14f * density
        return RenderEffect.createBlurEffect(sigma, sigma, vibrant, Shader.TileMode.CLAMP)
    }

    // Liquid Glass как в KernelSU (FloatingBottomBar): vibrancy() → blur(4.dp) → lens(24.dp, 24.dp).
    // vibrancy — насыщенность 1.5; lens — линза из LiquidLens.kt (на Android 12 без неё: просто размытие)
    fun glass(density: Float, width: Int, height: Int, pad: Int, physical: Boolean = false, night: Boolean = false): RenderEffect {
        val saturation = ColorMatrix().apply { setSaturation(1.5f) }
        val vibrant = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(saturation))
        val sigma = 4f * density
        val softened = RenderEffect.createBlurEffect(sigma, sigma, vibrant, Shader.TileMode.CLAMP)
        // Максимальная графика: вместо линзы KernelSU трассировка луча (модуль glassphysics): преломление, Френель,
        // дисперсия, многократные отражения. Панель большая, поэтому проходов 2 и дисперсия вполовину
        if (physical) {
            val half = minOf(width, height) / 2f
            val shape = GlassShape(
                pad.toFloat(), pad.toFloat(), pad + width.toFloat(), pad + height.toFloat(),
                cornerRadius = half,
                bevel = minOf(20f * density, half),
                thickness = 8f * density,
                gap = 22f * density,
            )
            val phys = PhysicalGlass.effect(
                shape, GlassMaterial.CLEAR_GLASS, physicalLighting(night),
                dispersion = 0.5f, caustics = 0.3f, bounces = 2,
            )
            if (phys != null) return RenderEffect.createChainEffect(phys, softened)
        }
        val lens = lensEffect(width.toFloat(), height.toFloat(), pad.toFloat(), 24f * density, 24f * density)
        return if (lens != null) RenderEffect.createChainEffect(lens, softened) else softened
    }

    // Плашка-индикатор вкладки: меньше панели, поэтому полный набор: 4 прохода и полная дисперсия.
    // Сила эффекта растёт с нажатием [press] 0..1. null — нет AGSL или плашка не нажата
    fun physicalIndicator(density: Float, width: Float, height: Float, pad: Float, press: Float, night: Boolean): RenderEffect? {
        if (!PhysicalGlass.isSupported || press <= 0.01f) return null
        val half = minOf(width, height) / 2f
        val shape = GlassShape(
            pad, pad, pad + width, pad + height,
            cornerRadius = half,
            bevel = minOf(14f * density, half),
            thickness = 10f * density * press,
            gap = 12f * density,
        )
        return PhysicalGlass.effect(
            shape, GlassMaterial.CLEAR_GLASS, physicalLighting(night),
            dispersion = 1f, caustics = 0.4f, bounces = 4,
        )
    }

    // Свет и окружение под тему: на тёмной «небо» тусклее, чтобы стекло не светилось
    private fun physicalLighting(night: Boolean) = if (night) {
        GlassLighting(envTop = Rgb(0.30f, 0.33f, 0.40f), envBottom = Rgb(0.02f, 0.02f, 0.03f), reflectStrength = 0.7f)
    } else {
        GlassLighting()
    }
}

// Верхняя панель: без blur — сплошной фон, с blur — размытое содержимое под ней + 87% цвета фона
class BackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var source: View? = null

    var blurEnabled: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val renderer = BackdropRenderer(this)
    private val night: Boolean
        get() = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    private val blurEffect: RenderEffect by lazy { BackdropEffects.bar(resources.displayMetrics.density, night) }

    override fun onDraw(canvas: Canvas) {
        val solid = context.getColor(R.color.screen_background)
        val src = source
        if (blurEnabled && src != null && canvas.isHardwareAccelerated) {
            renderer.draw(canvas, src, solid, context.px(42), blurEffect)
            canvas.drawColor(withAlpha(solid, if (night) BAR_SURFACE_ALPHA_NIGHT else BAR_SURFACE_ALPHA_DAY))
            if (night) canvas.drawColor(withAlpha(Color.WHITE, BAR_NIGHT_FROST_ALPHA))
        } else {
            canvas.drawColor(solid)
        }
    }
}
