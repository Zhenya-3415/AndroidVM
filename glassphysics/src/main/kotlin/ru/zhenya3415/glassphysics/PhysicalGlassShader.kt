// Author: @Zhenya3415 (TG)
package ru.zhenya3415.glassphysics

// Шейдер AGSL: трассировка луча через плиту стекла и фон с рельефом. Один путь на пиксель (три при дисперсии).
// Все длины в пикселях, ось Z смотрит на зрителя.
//
//  1. Верхняя поверхность — поле высот: плато толщиной [thickness] и скруглённая «губа» шириной [bevel]
//     (четверть окружности); нормаль из градиента высоты. Дно плоское.
//  2. Преломление по закону Снеллиуса (refract) на каждой границе; показатель по цветам — формула Коши
//     n(λ) = n + B/λ² (дисперсия): три полных пути — красный, зелёный, синий.
//  3. Многократные отражения внутри плиты: на дне и на верхней поверхности луч делится по Френелю на вышедший
//     и отражённый, отражённый идёт дальше (до [bounces] проходов). Верхняя поверхность ищется маршем по полю
//     высот с бинарным уточнением, поэтому каждый отскок честно попадает в свою точку кривой «губы».
//     Полное внутреннее отражение получается само, когда sin выходит за 1.
//  4. Поляризация: интенсивность ведётся раздельно для s и p (точные амплитудные формулы Френеля). Плоскость
//     падения считается неизменной вдоль луча — точно для прямых краёв и плоской части, приближённо в углах.
//     Поляризатор-анализатор перед стеклом ([polarizerOn], [polarizerAngle]) показывает угол Брюстера.
//  5. Поглощение по Бугеру–Ламберту–Биру exp(-σa·L) по полному пути; рассеяние в объёме (мутное, морозное
//     стекло): доля exp(-μs·L) идёт без рассеяния, остальное даёт размытый конус фона (его ширина зависит от
//     анизотропии g по Хеньи–Гринштейну) и подсвеченное рассеянным светом свечение.
//  6. Фон — не плоскость, а поле высот: карта глубины [depthMap] (или яркость фона при [useLumaDepth]); выходной
//     луч ищет пересечение с рельефом маршем и линейным уточнением, ближние объекты перекрывают дальние (параллакс).
//  7. Отражение окружения: градиент «небо/земля» и блик источника света по отражённому направлению.
//  8. Каустика: яркость × 1/|det J| (J — якобиан отображения «точка стекла → точка фона» первого прохода).
//
// Не моделируется: изменение плоскости падения между отскоками в углах (см. п. 4), рассеяние в самом фоне,
// свет, зашедший в стекло через боковую грань (боковой выход учитывается только как выход к окружению).
internal const val PHYSICAL_GLASS_SHADER = """
uniform shader content;
uniform shader depthMap;
uniform float4 rect;
uniform float cornerRadius;
uniform float bevel;
uniform float thickness;
uniform float gap;
uniform float ior;
uniform float cauchyB;
uniform float dispersion;
uniform float3 sigma;
uniform float scatter;
uniform float scatterAniso;
uniform float bounces;
uniform float depthScale;
uniform float useLumaDepth;
uniform float polarizerOn;
uniform float polarizerAngle;
uniform float3 lightDir;
uniform float3 lightColor;
uniform float specPower;
uniform float3 envTop;
uniform float3 envBottom;
uniform float reflectStrength;
uniform float causticStrength;

float sdPanel(float2 p) {
    float2 c = (rect.xy + rect.zw) * 0.5;
    float2 hs = (rect.zw - rect.xy) * 0.5;
    float2 q = abs(p - c) - (hs - float2(cornerRadius));
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - cornerRadius;
}

float2 sdGrad(float2 p) {
    float e = 0.75;
    float2 g = float2(sdPanel(p + float2(e, 0.0)) - sdPanel(p - float2(e, 0.0)),
                      sdPanel(p + float2(0.0, e)) - sdPanel(p - float2(0.0, e)));
    float l = length(g);
    return l > 0.00001 ? g / l : float2(0.0);
}

float heightAt(float2 p) {
    float d = max(-sdPanel(p), 0.0);
    float u = 1.0 - clamp(d / bevel, 0.0, 1.0);
    return thickness * sqrt(max(1.0 - u * u, 0.0));
}

// Высота стекла h и внешняя нормаль n в точке p
void surface(float2 p, out float h, out float3 n) {
    float d = max(-sdPanel(p), 0.0);
    float t = clamp(d / bevel, 0.0, 1.0);
    float u = 1.0 - t;
    float r = sqrt(max(1.0 - u * u, 0.0));
    h = thickness * r;
    float slope = t < 1.0 ? thickness / bevel * u / max(r, 0.15) : 0.0;
    n = normalize(float3(sdGrad(p) * slope, 1.0));
}

// Точное отражение Френеля раздельно для s и p (интенсивности); cosi — косинус угла падения, n1 -> n2.
// Полное внутреннее отражение: (1, 1)
float2 fresnelSP(float cosi, float n1, float n2) {
    float sint = n1 / n2 * sqrt(max(1.0 - cosi * cosi, 0.0));
    if (sint >= 1.0) return float2(1.0);
    float cost = sqrt(1.0 - sint * sint);
    float rs = (n1 * cosi - n2 * cost) / (n1 * cosi + n2 * cost);
    float rp = (n2 * cosi - n1 * cost) / (n2 * cosi + n1 * cost);
    return float2(rs * rs, rp * rp);
}

// Свет окружения в направлении d: градиент «небо/земля» и блик источника света
float3 environment(float3 d) {
    float3 dn = normalize(d);
    float3 sky = mix(envBottom, envTop, clamp(0.5 - dn.y, 0.0, 1.0)) * reflectStrength;
    float sp = pow(max(dot(dn, normalize(lightDir)), 0.0), specPower);
    return sky + lightColor * sp;
}

float depthAt(float2 q) {
    if (useLumaDepth > 0.5) return dot(content.eval(q).rgb, float3(0.299, 0.587, 0.114));
    return depthMap.eval(q).r;
}

// Точка фона, которую видит луч, вышедший из дна в точке pos по направлению E. Фон — поле высот:
// глубина поверхности gap + depthScale·(1 − d), d = 1 у ближних точек. Марш по глубине + линейное уточнение
float2 backgroundHit(float2 pos, float3 E) {
    float tz = max(-E.z, 0.05);
    float2 dxy = E.xy / tz;
    float2 q0 = pos + dxy * gap;
    if (depthScale <= 0.0) return q0;
    float prevRay = 0.0;
    float prevSurf = depthScale * (1.0 - depthAt(q0));
    if (prevSurf <= 0.0) return q0;
    for (int k = 1; k <= 12; k++) {
        float ray = depthScale * float(k) / 12.0;
        float surf = depthScale * (1.0 - depthAt(pos + dxy * (gap + ray)));
        float diff = ray - surf;
        if (diff >= 0.0) {
            float prevDiff = prevRay - prevSurf;
            float frac = prevDiff / (prevDiff - diff);
            return pos + dxy * (gap + prevRay + (ray - prevRay) * frac);
        }
        prevRay = ray;
        prevSurf = surf;
    }
    return pos + dxy * (gap + depthScale);
}

float hgPhase(float c, float g) {
    float g2 = g * g;
    return (1.0 - g2) / pow(1.0 + g2 - 2.0 * g * c, 1.5);
}

// Что видно через дно: фон с поглощением и рассеянием в объёме. path — полный путь в стекле
float3 backgroundRadiance(float2 pos, float3 E, float path) {
    float2 hit = backgroundHit(pos, E);
    float3 sharp = content.eval(hit).rgb;
    float3 absorbed = exp(-sigma * path);
    if (scatter <= 0.0) return absorbed * sharp;
    float fs = 1.0 - exp(-scatter * path);
    // Рассеяние вперёд размывает конусом: чем меньше анизотропия g, тем шире конус
    float radius = path * (1.0 - scatterAniso) * 0.8 + 0.5;
    float3 blur = float3(0.0);
    for (int i = 0; i < 8; i++) {
        float a = 2.39996 * float(i);
        float rr = sqrt((float(i) + 0.5) / 8.0) * radius;
        blur += content.eval(hit + rr * float2(cos(a), sin(a))).rgb;
    }
    blur *= 0.125;
    // Свечение: рассеянный окружением свет и свет источника в направлении зрителя (фаза Хеньи–Гринштейна)
    float3 L = normalize(lightDir);
    float3 glow = mix(envBottom, envTop, 0.5) * reflectStrength * 0.12
                + lightColor * 0.004 * hgPhase(L.z, scatterAniso);
    return absorbed * ((1.0 - fs) * sharp + fs * blur + fs * glow);
}

// Где луч, идущий вверх из дна в pos0 по dir, встречает верхнюю поверхность (параметр вдоль луча)
float topHit(float2 pos0, float3 dir) {
    float tmax = thickness / max(dir.z, 0.05);
    float lo = 0.0;
    float hi = tmax;
    float prev = 0.0;
    for (int i = 1; i <= 8; i++) {
        float t = tmax * float(i) / 8.0;
        if (dir.z * t >= heightAt(pos0 + dir.xy * t)) {
            lo = prev;
            hi = t;
            break;
        }
        prev = t;
    }
    for (int j = 0; j < 4; j++) {
        float mid = 0.5 * (lo + hi);
        if (dir.z * mid >= heightAt(pos0 + dir.xy * mid)) hi = mid; else lo = mid;
    }
    return hi;
}

// Полный путь луча для показателя eta: яркость, ушедшая в s- и p-компоненте (с учётом половины интенсивности
// неполяризованного света на каждую). Ls, Lp — по цветам
void traceRay(float2 p, float eta, out float3 Ls, out float3 Lp) {
    float h;
    float3 n;
    surface(p, h, n);
    float3 dir = refract(float3(0.0, 0.0, -1.0), n, 1.0 / eta);
    float2 R0 = fresnelSP(n.z, 1.0, eta);
    float Es = 0.5 * (1.0 - R0.x);
    float Ep = 0.5 * (1.0 - R0.y);
    float2 pos = p;
    float z = h;
    float path = 0.0;
    Ls = float3(0.0);
    Lp = float3(0.0);
    for (int b = 0; b < 4; b++) {
        if (float(b) >= bounces) break;
        // Вниз до дна
        float tz = max(-dir.z, 0.05);
        float s = z / tz;
        pos += dir.xy * s;
        path += s;
        float2 Rb = fresnelSP(tz, eta, 1.0);
        if (Rb.x < 1.0 || Rb.y < 1.0) {
            float3 E = refract(dir, float3(0.0, 0.0, 1.0), eta);
            float3 bg = backgroundRadiance(pos, E, path);
            Ls += Es * (1.0 - Rb.x) * bg;
            Lp += Ep * (1.0 - Rb.y) * bg;
        }
        Es *= Rb.x;
        Ep *= Rb.y;
        if (Es + Ep < 0.003) break;
        // Отражённый луч идёт вверх до верхней поверхности
        dir = float3(dir.x, dir.y, -dir.z);
        float t = topHit(pos, dir);
        pos += dir.xy * t;
        path += t;
        if (sdPanel(pos) > -0.5) {
            // Вышел через боковую грань: виден свет окружения
            float3 envSide = environment(dir) * exp(-sigma * path);
            Ls += Es * envSide;
            Lp += Ep * envSide;
            break;
        }
        float hh;
        float3 nt;
        surface(pos, hh, nt);
        float cin = clamp(dot(dir, nt), 0.0, 1.0);
        float2 Rt = fresnelSP(cin, eta, 1.0);
        if (Rt.x < 1.0 || Rt.y < 1.0) {
            float3 Et = refract(dir, -nt, eta);
            float3 envOut = environment(Et) * exp(-sigma * path);
            Ls += Es * (1.0 - Rt.x) * envOut;
            Lp += Ep * (1.0 - Rt.y) * envOut;
        }
        Es *= Rt.x;
        Ep *= Rt.y;
        dir = reflect(dir, -nt);
        dir.z = min(dir.z, -0.02);
        dir = normalize(dir);
        z = hh;
        if (Es + Ep < 0.003) break;
    }
}

// Смещение первого прохода (для каустики): плоский фон на расстоянии gap
float2 primaryShift(float2 p, float eta) {
    float h;
    float3 n;
    surface(p, h, n);
    float3 T = refract(float3(0.0, 0.0, -1.0), n, 1.0 / eta);
    float tz = max(-T.z, 0.05);
    float2 s = T.xy / tz * h;
    float3 E = refract(T, float3(0.0, 0.0, 1.0), eta);
    if (dot(E, E) < 0.5) return s;
    return s + E.xy / max(-E.z, 0.05) * gap;
}

half4 main(float2 coord) {
    float sd = sdPanel(coord);
    half4 base = content.eval(coord);
    if (sd > 1.0) return base;

    float h;
    float3 n;
    surface(coord, h, n);

    // Показатель преломления по цветам (формула Коши): 1/λ² при λ = 0.65, 0.55, 0.45 мкм
    float3 etas = float3(ior) + dispersion * cauchyB * float3(-0.9389, 0.0, 1.6325);

    float3 Ls;
    float3 Lp;
    if (dispersion > 0.0) {
        float3 sR; float3 pR;
        float3 sG; float3 pG;
        float3 sB; float3 pB;
        traceRay(coord, etas.x, sR, pR);
        traceRay(coord, etas.y, sG, pG);
        traceRay(coord, etas.z, sB, pB);
        Ls = float3(sR.r, sG.g, sB.b);
        Lp = float3(pR.r, pG.g, pB.b);
    } else {
        traceRay(coord, ior, Ls, Lp);
    }

    if (causticStrength > 0.0) {
        float e = 1.0;
        float2 sG0 = primaryShift(coord, etas.y);
        float2 dx = primaryShift(coord + float2(e, 0.0), etas.y) - sG0;
        float2 dy = primaryShift(coord + float2(0.0, e), etas.y) - sG0;
        float det = (1.0 + dx.x / e) * (1.0 + dy.y / e) - (dy.x / e) * (dx.y / e);
        float focus = 1.0 / clamp(abs(det), 0.55, 1.8);
        float k = mix(1.0, focus, causticStrength);
        Ls *= k;
        Lp *= k;
    }

    // Отражение от верхней поверхности снаружи (раздельно s и p)
    float2 R1 = fresnelSP(n.z, 1.0, ior);
    float3 envR = environment(reflect(float3(0.0, 0.0, -1.0), n));
    Ls += 0.5 * R1.x * envR;
    Lp += 0.5 * R1.y * envR;

    // Анализатор: s — перпендикулярно плоскости падения (она содержит ось Z и направление нормали)
    float wS = 0.5;
    if (polarizerOn > 0.5) {
        float l = length(n.xy);
        float2 sdir = l > 0.0001 ? float2(-n.y, n.x) / l : float2(1.0, 0.0);
        float c = dot(float2(cos(polarizerAngle), sin(polarizerAngle)), sdir);
        wS = mix(0.5, c * c, smoothstep(0.0, 0.05, l));
    }
    float3 color = clamp(2.0 * (Ls * wS + Lp * (1.0 - wS)), 0.0, 1.0);

    float mask = clamp(0.5 - sd, 0.0, 1.0);
    return half4(half3(mix(float3(base.rgb), color, mask)), 1.0);
}
"""
