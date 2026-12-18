// Линза Liquid Glass из KernelSU 3.3.1 (ui/component/liquid/Lens.kt).
// Оригинал: Kyant0/AndroidLiquidGlass (Apache 2.0) → compose-miuix-ui → KernelSU.
// Шейдеры AGSL ниже скопированы без изменений; Compose-обвязка заменена на RenderEffect для View.
package ru.zhenya3415.androidvm

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.annotation.TargetApi

// RuntimeShader дорого компилировать, поэтому экземпляры живут один раз на процесс.
// Значения uniform «запекаются» в RenderEffect в момент его создания, так что общий экземпляр безопасен
@TargetApi(33)
private object LensShaders {
    val plain by lazy(LazyThreadSafetyMode.NONE) { RuntimeShader(ROUNDED_RECT_REFRACTION_SHADER) }
    val dispersion by lazy(LazyThreadSafetyMode.NONE) { RuntimeShader(ROUNDED_RECT_REFRACTION_WITH_DISPERSION_SHADER) }
}

// Аналог BackdropEffectScope.lens(...) из KernelSU. Размеры и отступы в пикселях.
// [pad] — запас вокруг панели в узле-источнике (должен быть не меньше refractionAmount).
// На Android 12 (API 31–32) AGSL-шейдеров нет: вернётся null, и остаётся размытое стекло
fun lensEffect(
    width: Float,
    height: Float,
    pad: Float,
    refractionHeight: Float,
    refractionAmount: Float,
    depthEffect: Boolean = false,
    chromaticAberration: Float = 0f,
): RenderEffect? {
    if (Build.VERSION.SDK_INT < 33) return null
    if (refractionHeight <= 0f || refractionAmount <= 0f) return null
    return lensEffect33(width, height, pad, refractionHeight, refractionAmount, depthEffect, chromaticAberration)
}

@TargetApi(33)
private fun lensEffect33(
    width: Float,
    height: Float,
    pad: Float,
    refractionHeight: Float,
    refractionAmount: Float,
    depthEffect: Boolean,
    chromaticAberration: Float,
): RenderEffect {
    val dispersion = chromaticAberration > 0f
    val shader = if (dispersion) LensShaders.dispersion else LensShaders.plain
    // В KernelSU скругление берётся из формы (CircleShape → половина меньшей стороны)
    val radius = minOf(width, height) / 2f
    shader.setFloatUniform("size", width, height)
    shader.setFloatUniform("offset", -pad, -pad)
    shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
    shader.setFloatUniform("refractionHeight", refractionHeight)
    shader.setFloatUniform("refractionAmount", -refractionAmount)
    shader.setFloatUniform("depthEffect", if (depthEffect) 1f else 0f)
    if (dispersion) shader.setFloatUniform("chromaticAberration", chromaticAberration)
    return RenderEffect.createRuntimeShaderEffect(shader, "content")
}

internal const val ROUNDED_RECT_SDF = """
float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}
"""

internal const val ROUNDED_RECT_REFRACTION_SHADER = """
uniform shader content;

uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;

$ROUNDED_RECT_SDF

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);

    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);

    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));

    float2 refractedCoord = coord + d * grad;
    return content.eval(refractedCoord);
}
"""

internal const val ROUNDED_RECT_REFRACTION_WITH_DISPERSION_SHADER = """
uniform shader content;

uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float chromaticAberration;

$ROUNDED_RECT_SDF

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);

    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);

    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));

    float2 refractedCoord = coord + d * grad;
    float dispersionIntensity = chromaticAberration * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
    float2 dispersedCoord = d * grad * dispersionIntensity;

    half4 color = half4(0.0);

    half4 red = content.eval(refractedCoord + dispersedCoord);
    color.r += red.r / 3.5;
    color.a += red.a / 7.0;

    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
    color.r += orange.r / 3.5;
    color.g += orange.g / 7.0;
    color.a += orange.a / 7.0;

    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
    color.r += yellow.r / 3.5;
    color.g += yellow.g / 3.5;
    color.a += yellow.a / 7.0;

    half4 green = content.eval(refractedCoord);
    color.g += green.g / 3.5;
    color.a += green.a / 7.0;

    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
    color.g += cyan.g / 3.5;
    color.b += cyan.b / 3.0;
    color.a += cyan.a / 7.0;

    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
    color.b += blue.b / 3.0;
    color.a += blue.a / 7.0;

    half4 purple = content.eval(refractedCoord - dispersedCoord);
    color.r += purple.r / 7.0;
    color.b += purple.b / 3.0;
    color.a += purple.a / 7.0;

    return color;
}
"""
