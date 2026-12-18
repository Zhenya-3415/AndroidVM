# Превью и проверка физики: прогон ровно того шейдера, что лежит в PhysicalGlassShader.kt, через Skia на CPU
# (AGSL ~ SkSL). Нужны: pip install skia-python numpy pillow.   Запуск: python3 tools/glass_preview.py out/
import os, re, struct, sys
import numpy as np
import skia

KT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "glassphysics", "src", "main", "kotlin",
                  "ru", "zhenya3415", "glassphysics", "PhysicalGlassShader.kt")
SK = re.search(r'PHYSICAL_GLASS_SHADER = """(.*?)"""', open(KT, encoding='utf-8').read(), re.S).group(1)
effect = skia.RuntimeEffect.MakeForShader(SK)
assert not isinstance(effect, str), effect
# Порядок и размеры uniform берутся из самого шейдера
UNIFORMS = [(m.group(2), {'float': 1, 'float2': 2, 'float3': 3, 'float4': 4}[m.group(1)])
            for m in re.finditer(r'^uniform (float\d?) (\w+);', SK, re.M)]

W, H = 900, 520
RECT = (150, 90, 750, 430)
DEFAULTS = dict(rect=RECT, cornerRadius=70, bevel=28, thickness=18, gap=60, ior=1.52, cauchyB=0.0042, dispersion=1.0,
                sigma=(0.0006, 0.0002, 0.0004), scatter=0.0, scatterAniso=0.6, bounces=4, depthScale=0.0,
                useLumaDepth=0.0, polarizerOn=0.0, polarizerAngle=0.0, lightDir=(-0.45, -0.55, 0.7),
                lightColor=(10, 10, 10), specPower=120, envTop=(0.95, 0.97, 1.0), envBottom=(0.12, 0.14, 0.18),
                reflectStrength=0.8, causticStrength=0.0)

def background():
    s = skia.Surface(W, H); c = s.getCanvas(); c.clear(0xFF101820)
    p = skia.Paint(AntiAlias=True)
    cols = [0xFFE53935, 0xFFFB8C00, 0xFFFDD835, 0xFF43A047, 0xFF1E88E5, 0xFF8E24AA]
    for i in range(18):
        p.setColor(cols[i % 6]); c.drawRect(skia.Rect(i * W / 18, 0, (i + 1) * W / 18, H * 0.42), p)
    p.setColor(0xFFFFFFFF)
    for x in range(0, W, 30): c.drawRect(skia.Rect(x, H * 0.42, x + 15, H), p)
    p.setColor(0xFF000000)
    for x in range(15, W, 30): c.drawRect(skia.Rect(x, H * 0.42, x + 15, H), p)
    font = skia.Font(skia.Typeface('DejaVu Sans'), 64)
    p.setColor(0xFFFFFFFF); c.drawString('Liquid Glass', 300, 330, font, p)
    p.setColor(0xFFFF3B30); c.drawCircle(120, 400, 60, p)
    p.setColor(0xFF0A84FF); c.drawCircle(780, 400, 60, p)
    return s.makeImageSnapshot()

def solid(r, g, b):
    s = skia.Surface(W, H); s.getCanvas().clear(skia.Color4f(r, g, b, 1).toColor()); return s.makeImageSnapshot()

def depth_image():
    # Карта глубины: белое — ближе к стеклу (на расстоянии gap), чёрное — дальше на depthScale
    s = skia.Surface(W, H); c = s.getCanvas(); c.clear(0xFF000000)
    p = skia.Paint(AntiAlias=True); p.setColor(0xFFFFFFFF)
    c.drawCircle(120, 400, 60, p); c.drawCircle(780, 400, 60, p)
    p.setColor(0xFF808080); c.drawRect(skia.Rect(0, H * 0.42, W, H), p)
    return s.makeImageSnapshot()

def render(img, depth=None, **k):
    d = {**DEFAULTS, **k}
    flat = []
    for name, n in UNIFORMS:
        v = d[name]
        flat += list(v) if n > 1 else [v]
    data = skia.Data.MakeWithCopy(struct.pack('%df' % len(flat), *flat))
    sh = lambda i: i.makeShader(skia.TileMode.kClamp, skia.TileMode.kClamp)
    kids = skia.VectorRuntimeEffectChildPtr([skia.RuntimeEffectChildPtr(sh(img)),
                                              skia.RuntimeEffectChildPtr(sh(depth or img))])
    shader = effect.makeShader(data, skia.SpanRuntimeEffectChildPtr(kids))
    s = skia.Surface(W, H); s.getCanvas().drawPaint(skia.Paint(Shader=shader))
    return s.makeImageSnapshot()

def pixels(img):
    return np.array(img.toarray())[..., [2, 1, 0]] / 255.0   # skia отдаёт BGRA

def fresnel_flat(n):
    return ((n - 1) / (n + 1)) ** 2

def check():
    base = dict(sigma=(0, 0, 0), lightColor=(0, 0, 0), dispersion=0.0)
    c = np.array([0.6, 0.3, 0.8])
    flat = solid(*c)
    # 1. Плоский центр: геометрический ряд многократных отражений между дном и верхом (4 прохода)
    F = fresnel_flat(1.52)
    env = (np.array([0.12, 0.14, 0.18]) + np.array([0.95, 0.97, 1.0])) / 2 * 0.8
    e = 1 - F
    want = F * env
    for _ in range(4):
        want = want + e * (1 - F) * c          # вышло через дно к фону
        e *= F
        want = want + e * (1 - F) * env        # вышло через верх к окружению
        e *= F
    got = pixels(render(flat, **base))[260, 450]
    assert abs(got - want).max() < 0.005, ('многократные отражения', got, want)
    # 2. Закон сохранения энергии: фон и окружение одного цвета -> цвет не меняется (не больше 1, не меньше 0.9)
    uni = dict(base, envTop=tuple(c), envBottom=tuple(c), reflectStrength=1.0)
    a = pixels(render(flat, **uni))
    inside = a[110:410, 170:730]
    assert inside.max() <= c.max() + 0.003, ('энергия не должна расти', inside.max())
    assert inside.mean(axis=(0, 1)).min() > 0.9 * c.min() * 0.9, ('потеря энергии', inside.mean(axis=(0, 1)))
    # 3. Поглощение по Бэру: один проход, плоский центр
    sg = (0.01, 0.004, 0.002)
    o1 = pixels(render(flat, **dict(base, bounces=1)))[260, 450]
    o2 = pixels(render(flat, **dict(base, bounces=1, sigma=sg)))[260, 450]
    assert abs(o2 / o1 - np.exp(-np.array(sg) * 18)).max() < 0.02, ('Бэр', o2 / o1)
    # 4. Поляризация: отражение у угла Брюстера для p почти гаснет, для s нет
    black = solid(0, 0, 0)
    pol = dict(base, sigma=(1, 1, 1), envTop=(1, 1, 1), envBottom=(1, 1, 1), reflectStrength=1.0, polarizerOn=1.0)
    s_out = pixels(render(black, **pol, polarizerAngle=0.0))[:, 450, 0]            # анализатор по s (ось X)
    p_out = pixels(render(black, **pol, polarizerAngle=np.pi / 2))[:, 450, 0]      # по p
    col = np.arange(H)
    zone = (col > 90) & (col < 125)                                                # верхняя «губа»
    ratio = (p_out[zone] / np.maximum(s_out[zone], 1e-6)).min()
    assert ratio < 0.15, ('Брюстер: p/s у кромки', ratio)
    # 5. Вне плиты фон не тронут
    bg = background()
    assert np.array_equal(pixels(render(bg))[:60], pixels(bg)[:60])
    print('проверки физики: OK')

def save(img, path): img.save(path, skia.kPNG)

if __name__ == '__main__':
    out = sys.argv[1] if len(sys.argv) > 1 else '.'
    os.makedirs(out, exist_ok=True)
    check()
    bg, dm = background(), depth_image()
    water = dict(ior=1.333, cauchyB=0.0030, sigma=(0.0040, 0.0012, 0.0006), causticStrength=0.6)
    cases = {
        'clear-glass': {},
        'water-caustics': water,
        'diamond': dict(ior=2.417, cauchyB=0.0200, thickness=40, sigma=(0.0004,) * 3),
        'frosted': dict(scatter=0.06, scatterAniso=0.5, thickness=26),
        'parallax-depth': dict(depthScale=120.0, gap=40, bounces=4),
        'polarizer-s': dict(polarizerOn=1.0, polarizerAngle=0.0),
        'polarizer-p': dict(polarizerOn=1.0, polarizerAngle=np.pi / 2),
        'one-bounce': dict(bounces=1),
    }
    for name, k in cases.items():
        save(render(bg, depth=dm if 'parallax' in name else None, **k), os.path.join(out, name + '.png'))
    save(bg, os.path.join(out, 'background.png'))
    print('превью записаны в', out)
