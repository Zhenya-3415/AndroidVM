// Author: @Zhenya3415 (TG)
package ru.zhenya3415.glassphysics

import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** Цвет в линейных долях 0..1 (для яркого источника света допустимо больше 1). */
class Rgb(val r: Float, val g: Float, val b: Float)

/**
 * Материал. [ior] — показатель преломления на 550 нм, [cauchyB] — коэффициент дисперсии формулы Коши
 * n(λ) = n + B/λ², λ в микрометрах (чем больше B, тем сильнее радужная кайма).
 * Поглощение задаётся как в glTF KHR_materials_volume: цвет [attenuationColor] остаётся после пути
 * [attenuationDistance] (в пикселях); отсюда σ = -ln(цвет) / расстояние для закона Бугера–Ламберта–Бера.
 * Значения пресетов справочные, подобраны по таблицам показателей преломления и на глаз для интерфейса.
 */
class GlassMaterial(
    val ior: Float,
    val cauchyB: Float,
    val attenuationColor: Rgb = Rgb(1f, 1f, 1f),
    val attenuationDistance: Float = 600f,
    /** Коэффициент рассеяния в объёме, 1/px: 0 — прозрачное, ~0.03–0.1 — матовое, морозное стекло. */
    val scatter: Float = 0f,
    /** Анизотропия рассеяния g по Хеньи–Гринштейну: 0 — во все стороны, к 1 — почти вперёд (узкий конус, слабее размытие). */
    val scatterAniso: Float = 0.6f,
) {
    init {
        require(ior >= 1f) { "ior must be >= 1" }
        require(attenuationDistance > 0f) { "attenuationDistance must be > 0" }
        require(scatter >= 0f) { "scatter must be >= 0" }
        require(scatterAniso in 0f..0.95f) { "scatterAniso must be in 0..0.95" }
    }

    internal fun sigma(): FloatArray {
        fun s(c: Float) = -ln(c.coerceIn(0.001f, 1f)) / attenuationDistance
        return floatArrayOf(s(attenuationColor.r), s(attenuationColor.g), s(attenuationColor.b))
    }

    companion object {
        val CLEAR_GLASS = GlassMaterial(1.52f, 0.0042f, Rgb(0.93f, 0.99f, 0.96f))
        val WATER = GlassMaterial(1.333f, 0.0030f, Rgb(0.82f, 0.95f, 0.99f))
        val ACRYLIC = GlassMaterial(1.49f, 0.0045f, Rgb(0.97f, 0.99f, 0.99f))
        val ICE = GlassMaterial(1.31f, 0.0030f, Rgb(0.90f, 0.97f, 1.00f))
        val DIAMOND = GlassMaterial(2.417f, 0.0200f, Rgb(0.99f, 0.99f, 0.99f))
        val FROSTED = GlassMaterial(1.52f, 0.0042f, Rgb(0.95f, 0.99f, 0.97f), scatter = 0.06f, scatterAniso = 0.5f)
    }
}

/**
 * Форма плиты в координатах источника (пиксели). [thickness] — толщина плато, [bevel] — ширина скруглённой
 * «губы» по краю, [gap] — расстояние от дна плиты до фона (чем больше, тем сильнее смещение у края).
 */
class GlassShape(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val cornerRadius: Float,
    val bevel: Float = 28f,
    val thickness: Float = 18f,
    val gap: Float = 60f,
)

/** Свет: направление НА источник (x вправо, y вниз, z на зрителя), цвет блика и «небо/земля» для отражений. */
class GlassLighting(
    val lightX: Float = -0.45f,
    val lightY: Float = -0.55f,
    val lightZ: Float = 0.70f,
    val lightColor: Rgb = Rgb(10f, 10f, 10f),
    val specPower: Float = 180f,
    val envTop: Rgb = Rgb(0.95f, 0.97f, 1.00f),
    val envBottom: Rgb = Rgb(0.12f, 0.14f, 0.18f),
    val reflectStrength: Float = 0.8f,
)

/**
 * Фон как поле высот. [depth] — шейдер карты глубины (канал R: 1 — ближе всего к стеклу, на расстоянии gap;
 * 0 — дальше всего, на gap + [depthScale]). Если карты нет, [depthFromLuma] берёт яркость самого фона вместо неё.
 * При [depthScale] = 0 фон плоский.
 */
class GlassScene(
    val depth: Shader? = null,
    val depthScale: Float = 0f,
    val depthFromLuma: Boolean = false,
)

/** Анализатор (поляризатор) перед стеклом; [angleRad] — угол оси пропускания на экране (0 — по оси X). */
class GlassPolarizer(val angleRad: Float)

// RuntimeShader дорого компилировать: один экземпляр на процесс. Значения uniform запекаются в RenderEffect
// в момент его создания, поэтому общий экземпляр безопасен (так же сделано в LiquidLens.kt приложения)
@TargetApi(33)
private object Shaders {
    val glass by lazy(LazyThreadSafetyMode.NONE) { RuntimeShader(PHYSICAL_GLASS_SHADER) }

    // Карта глубины по умолчанию: один белый пиксель (плоский фон), нужна, потому что дочерний шейдер всегда привязан
    val flatDepth: Shader by lazy(LazyThreadSafetyMode.NONE) {
        val bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { setPixel(0, 0, Color.WHITE) }
        BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }
}

object PhysicalGlass {

    /** Есть ли на этом устройстве AGSL (Android 13+). */
    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= 33

    /**
     * Эффект «физического» стекла для узла, внутри которого нарисован фон. Возвращает null на Android 12
     * (там нет AGSL): вызывающий код оставляет обычное размытие.
     * [dispersion] 0..1 — доля дисперсии (радужная кайма), [caustics] 0..1 — сила каустики,
     * [bounces] 1..4 — число проходов луча внутри плиты (многократные отражения; 1 — только первый выход),
     * [scene] — рельеф фона, [polarizer] — анализатор поляризации (null — выключен).
     * Стоимость растёт с [bounces], дисперсией (три пути вместо одного), рассеянием и рельефом фона.
     */
    fun effect(
        shape: GlassShape,
        material: GlassMaterial = GlassMaterial.CLEAR_GLASS,
        lighting: GlassLighting = GlassLighting(),
        dispersion: Float = 1f,
        caustics: Float = 0.5f,
        bounces: Int = 4,
        scene: GlassScene = GlassScene(),
        polarizer: GlassPolarizer? = null,
    ): RenderEffect? {
        if (!isSupported) return null
        val width = shape.right - shape.left
        val height = shape.bottom - shape.top
        if (width <= 0f || height <= 0f) return null
        return effect33(shape, width, height, material, lighting, dispersion, caustics, bounces, scene, polarizer)
    }

    /** Применяет эффект к самому View: стекло накладывается на всё, что View и его дочерние нарисовали. */
    fun applyTo(
        view: View,
        shape: GlassShape,
        material: GlassMaterial = GlassMaterial.CLEAR_GLASS,
        lighting: GlassLighting = GlassLighting(),
        dispersion: Float = 1f,
        caustics: Float = 0.5f,
        bounces: Int = 4,
        scene: GlassScene = GlassScene(),
        polarizer: GlassPolarizer? = null,
    ) {
        view.setRenderEffect(effect(shape, material, lighting, dispersion, caustics, bounces, scene, polarizer))
    }

    @TargetApi(33)
    private fun effect33(
        shape: GlassShape,
        width: Float,
        height: Float,
        material: GlassMaterial,
        lighting: GlassLighting,
        dispersion: Float,
        caustics: Float,
        bounces: Int,
        scene: GlassScene,
        polarizer: GlassPolarizer?,
    ): RenderEffect {
        val s = Shaders.glass
        val half = min(width, height) / 2f
        // Губа не шире половины меньшей стороны, скругление не больше половины меньшей стороны
        val bevel = max(1f, min(shape.bevel, half))
        val sigma = material.sigma()
        s.setFloatUniform("rect", shape.left, shape.top, shape.right, shape.bottom)
        s.setFloatUniform("cornerRadius", shape.cornerRadius.coerceIn(0f, half))
        s.setFloatUniform("bevel", bevel)
        s.setFloatUniform("thickness", max(0.5f, shape.thickness))
        s.setFloatUniform("gap", max(0f, shape.gap))
        s.setFloatUniform("ior", material.ior)
        s.setFloatUniform("cauchyB", material.cauchyB)
        s.setFloatUniform("dispersion", dispersion.coerceIn(0f, 1f))
        s.setFloatUniform("sigma", sigma[0], sigma[1], sigma[2])
        s.setFloatUniform("scatter", material.scatter)
        s.setFloatUniform("scatterAniso", material.scatterAniso)
        s.setFloatUniform("bounces", bounces.coerceIn(1, 4).toFloat())
        s.setFloatUniform("depthScale", max(0f, scene.depthScale))
        s.setFloatUniform("useLumaDepth", if (scene.depthFromLuma) 1f else 0f)
        s.setInputShader("depthMap", scene.depth ?: Shaders.flatDepth)
        s.setFloatUniform("polarizerOn", if (polarizer != null) 1f else 0f)
        s.setFloatUniform("polarizerAngle", polarizer?.angleRad ?: 0f)
        s.setFloatUniform("lightDir", lighting.lightX, lighting.lightY, lighting.lightZ)
        s.setFloatUniform("lightColor", lighting.lightColor.r, lighting.lightColor.g, lighting.lightColor.b)
        s.setFloatUniform("specPower", max(1f, lighting.specPower))
        s.setFloatUniform("envTop", lighting.envTop.r, lighting.envTop.g, lighting.envTop.b)
        s.setFloatUniform("envBottom", lighting.envBottom.r, lighting.envBottom.g, lighting.envBottom.b)
        s.setFloatUniform("reflectStrength", lighting.reflectStrength)
        s.setFloatUniform("causticStrength", caustics.coerceIn(0f, 1f))
        return RenderEffect.createRuntimeShaderEffect(s, "content")
    }
}
