#!/usr/bin/env python3
"""
The app icon (the heart, "E6") and every file drawn from it, written from one place.

    python3 branding/heart/make.py

writes the SVGs (svg/) and PNGs (png/) beside this script, and the app's own copies: the Android
adaptive icon (background, foreground, themed layer), the web app's icon, favicon and Apple touch
icon, and F-Droid's icons. No dependencies; the PNGs are drawn by a headless Chrome or Chromium if
one is installed (otherwise they're left as they are, and it says so).

The design: a night tile with a soft purple aurora glow at its top left; a solid heart (two
circles of radius 76 joined by straight sides to a softly rounded tip, on a 512 grid), a little
wider than tall, in a pink-lilac to mint gradient; the heartbeat cut through it in the tile's
colour; a white four-point sparkle at the top right.

The apps draw the same heart in-app (web/src/components/HeartMark.tsx,
android/…/ui/you/HeartMark.kt) from HEART, ECG_CUT and the placement below: change them too if
the shape changes (this prints ECG_CUT).
"""

import math
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent

# ---- The design ----

# The heart, on a 512 grid, centred on (256, 254.6): about 274 wide and 250 tall.
HEART = (
    "M237.8 370.9L138.5 255.6A76 76 0 1 1 256 159.4"
    "A76 76 0 1 1 373.5 255.6L274.2 370.9A24 24 0 0 1 237.8 370.9Z"
)
CENTER = (256, 254.6)
# Its lobes and tip, as circles (for the extents): the lobes' centres, and the tip's.
CIRCLES = [((195.165, 204.954), 76), ((316.835, 204.954), 76), ((256, 355.255), 24)]
# Its bounding box (without the stroke).
BOX = (119.165, 128.954, 392.835, 379.255)

# The heartbeat: the old icon's, fitted inside the heart.
ECG_POINTS = [(168, 250), (204, 250), (224, 202), (262, 298), (288, 236), (304, 250), (344, 250)]
# For favicons (16 to 32 px): the spike alone with short ends, so it reads at a few pixels.
ECG_SMALL_POINTS = [(174, 254), (210, 254), (238, 188), (276, 318), (302, 254), (338, 254)]

HEART_STROKE = 20  # the heart's own outline, in its colour: rounds and plumps it a little
ECG_STROKE = 22

NIGHT = "#141a2e"  # the tile, and the heartbeat cut through the heart
GLOW = "#a06cff"  # the aurora at the top left
GLOW_OPACITY = 0.45
HEART_COLORS = ("#e3b8ff", "#7fe3c4")  # pink lilac to mint, top left to bottom right
SPARKLE_COLOR = "#ffffff"

# The heart in-app (no tile): the icon's colours on a dark page; deeper ones on a light page (both
# ends at least 3:1 against the light theme's background, #f5f7fb).
ON_DARK = HEART_COLORS
ON_LIGHT = ("#a24fe0", "#0a8f6c")


class Placement:
    """Where the heart and sparkle sit on the 512 tile."""

    def __init__(self, scale, shift, sparkle, ecg, ecg_stroke=ECG_STROKE, heart_stroke=HEART_STROKE):
        self.scale = scale  # (x, y), about CENTER
        self.shift = shift  # then moved by (x, y)
        self.sparkle = sparkle  # (x, y, radius)
        self.ecg = ecg
        self.ecg_stroke = ecg_stroke
        self.heart_stroke = heart_stroke


# The icon (E6): the heart a little wider, a touch lower and to the left, to make room for the sparkle.
ICON = Placement(scale=(1.1, 1.03), shift=(-4, 10), sparkle=(396, 114, 32), ecg=ECG_POINTS)
# The favicon: the heart larger and the heartbeat bolder, the sparkle bigger, for 16 to 32 px.
SMALL = Placement(scale=(1.2, 1.14), shift=(-14, 24), sparkle=(404, 104, 48), ecg=ECG_SMALL_POINTS, ecg_stroke=30, heart_stroke=24)
# In-app: the icon's heart, no shift and no sparkle.
MARK_SCALE = ICON.scale
# The mark's view box (x, y, width, height): the heart with its stroke and a little room.
MARK_VIEW = (88, 108, 336, 292)

# Android's adaptive icon: a 108 dp canvas, of which launchers show the middle 72 dp (masked), and
# only the middle 66 dp circle is sure to be seen. The tile is that 72 dp.
CANVAS_DP = 108
TILE_DP = 72
SAFE_DP = 66
K = TILE_DP / 512
INSET = (CANVAS_DP - TILE_DP) / 2


# ---- Geometry ----


def num(v: float) -> str:
    s = f"{v:.2f}".rstrip("0").rstrip(".")
    return "0" if s == "-0" else s


def sub(a, b):
    return (a[0] - b[0], a[1] - b[1])


def add(a, b, k=1.0):
    return (a[0] + b[0] * k, a[1] + b[1] * k)


def cross(a, b):
    return a[0] * b[1] - a[1] * b[0]


def dot(a, b):
    return a[0] * b[0] + a[1] * b[1]


def unit(v):
    length = math.hypot(*v)
    return (v[0] / length, v[1] / length)


def pt(p) -> str:
    return f"{num(p[0])} {num(p[1])}"


def ecg_line(points) -> str:
    """The heartbeat as a line (for a stroke)."""
    return "M" + "L".join(pt(p) for p in points)


def stroke_outline(points, width: float) -> str:
    """
    The outline of [points] stroked [width] wide with round joins and caps, as one closed path: so
    the heartbeat can be cut out of the heart (an even-odd fill), where a stroke can't be.
    """
    h = width / 2

    def side(ps):
        """One side (the left, going forward), from the first point's offset to the last's."""
        d = [unit(sub(ps[i + 1], ps[i])) for i in range(len(ps) - 1)]
        n = [(-v[1], v[0]) for v in d]
        out = []
        for i in range(1, len(ps) - 1):
            a, b = add(ps[i], n[i - 1], h), add(ps[i], n[i], h)
            if dot(n[i - 1], d[i]) > 0:  # the inside of the turn: where the two edges meet
                t = cross(sub(b, a), d[i]) / cross(d[i - 1], d[i])
                s = cross(sub(b, a), d[i - 1]) / cross(d[i - 1], d[i])
                if not (-math.dist(ps[i - 1], ps[i]) < t <= 0 <= s < math.dist(ps[i], ps[i + 1])):
                    raise SystemExit(f"The heartbeat turns too sharply at {ps[i]} for its width")
                out.append("L" + pt(add(a, d[i - 1], t)))
            else:  # the outside: round
                out.append("L" + pt(a) + arc(h, cross(n[i - 1], n[i]) > 0, b))
        out.append("L" + pt(add(ps[-1], n[-1], h)))
        return out, d[-1], n[-1]

    def cap(p, d, n):
        """Round the end at [p], from its left offset over the tip to its right."""
        sweep = cross(n, d) > 0
        return arc(h, sweep, add(p, d, h)) + arc(h, sweep, add(p, n, -h))

    there, d_end, n_end = side(points)
    back, d_start, n_start = side(points[::-1])
    d0 = unit(sub(points[1], points[0]))
    n0 = (-d0[1], d0[0])
    return (
        "M" + pt(add(points[0], n0, h)) + "".join(there) + cap(points[-1], d_end, n_end)
        + "".join(back) + cap(points[0], d_start, n_start) + "Z"
    )


def arc(r: float, sweep: bool, to) -> str:
    return f"A{num(r)} {num(r)} 0 0 {1 if sweep else 0} {pt(to)}"


ECG_CUT = stroke_outline(ECG_POINTS, ECG_STROKE)


def sparkle(x: float, y: float, r: float) -> str:
    """A four-point sparkle: its points joined by curves pulled in towards the centre."""
    k = r * 0.22
    return (
        f"M{pt((x, y - r))}Q{pt((x + k, y - k))} {pt((x + r, y))}Q{pt((x + k, y + k))} {pt((x, y + r))}"
        f"Q{pt((x - k, y + k))} {pt((x - r, y))}Q{pt((x - k, y - k))} {pt((x, y - r))}Z"
    )


def gradient_line():
    """
    The heart's gradient, top left to bottom right of its box, in the heart's own units (as SVG's
    x1=0 y1=0 x2=1 y2=1 over the box, so the same in SVG and Android).
    """
    x0, y0, x1, y1 = BOX
    w, h = x1 - x0, y1 - y0
    a = 2 / (1 / w**2 + 1 / h**2)
    return (x0, y0, x0 + a / w, y0 + a / h)


def placed(p: Placement, x: float, y: float):
    """A point of the heart, on the tile."""
    return (
        CENTER[0] + p.shift[0] + (x - CENTER[0]) * p.scale[0],
        CENTER[1] + p.shift[1] + (y - CENTER[1]) * p.scale[1],
    )


def reach(p: Placement) -> float:
    """How far the drawing reaches from the tile's centre, at most (the heart with its stroke, the sparkle's points)."""
    far = 0.0
    for (cx, cy), r in CIRCLES:
        for i in range(720):
            t = i * math.pi / 360
            q = placed(p, cx + (r + p.heart_stroke / 2) * math.cos(t), cy + (r + p.heart_stroke / 2) * math.sin(t))
            far = max(far, math.dist(q, (256, 256)))
    x, y, r = p.sparkle
    for q in [(x, y - r), (x + r, y), (x, y + r), (x - r, y)]:
        far = max(far, math.dist(q, (256, 256)))
    return far


# ---- SVG ----


def svg(body: str, defs: str = "", view: str = "0 0 512 512") -> str:
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{view}">\n'
        + (f"  <defs>\n{defs}  </defs>\n" if defs else "")
        + body
        + "</svg>\n"
    )


def svg_gradient(gid: str, colors) -> str:
    x1, y1, x2, y2 = gradient_line()
    return (
        f'    <linearGradient id="{gid}" gradientUnits="userSpaceOnUse" x1="{num(x1)}" y1="{num(y1)}" x2="{num(x2)}" y2="{num(y2)}">\n'
        f'      <stop offset="0" stop-color="{colors[0]}"/>\n'
        f'      <stop offset="1" stop-color="{colors[1]}"/>\n'
        "    </linearGradient>\n"
    )


def heart_transform(scale, shift=(0, 0)) -> str:
    cx, cy = CENTER
    return f"translate({num(cx + shift[0])} {num(cy + shift[1])}) scale({num(scale[0])} {num(scale[1])}) translate({num(-cx)} {num(-cy)})"


def icon(p: Placement, rounded: bool = True) -> str:
    """The app icon: the night tile and its glow, the heart, its heartbeat, the sparkle. [rounded]: a rounded tile (else full bleed, for Apple's own mask)."""
    rx = ' rx="116"' if rounded else ""
    defs = (
        svg_gradient("h", HEART_COLORS)
        + '    <radialGradient id="g" cx="0.25" cy="0.05" r="0.85">\n'
        f'      <stop offset="0" stop-color="{GLOW}" stop-opacity="{GLOW_OPACITY}"/>\n'
        f'      <stop offset="1" stop-color="{GLOW}" stop-opacity="0"/>\n'
        "    </radialGradient>\n"
    )
    return svg(
        f'  <rect width="512" height="512"{rx} fill="{NIGHT}"/>\n'
        f'  <rect width="512" height="512"{rx} fill="url(#g)"/>\n'
        f'  <g transform="{heart_transform(p.scale, p.shift)}">\n'
        f'    <path d="{HEART}" fill="url(#h)" stroke="url(#h)" stroke-width="{p.heart_stroke}" stroke-linejoin="round"/>\n'
        f'    <path d="{ecg_line(p.ecg)}" fill="none" stroke="{NIGHT}" stroke-width="{p.ecg_stroke}" stroke-linecap="round" stroke-linejoin="round"/>\n'
        "  </g>\n"
        f'  <path d="{sparkle(*p.sparkle)}" fill="{SPARKLE_COLOR}"/>\n',
        defs,
    )


def mark(colors) -> str:
    """The heart on its own for a page, the heartbeat cut out (so the page shows through)."""
    return svg(
        f'  <g transform="{heart_transform(MARK_SCALE)}">\n'
        f'    <path d="{HEART}{ECG_CUT}" fill="url(#h)" fill-rule="evenodd"/>\n'
        f'    <path d="{HEART}" fill="none" stroke="url(#h)" stroke-width="{HEART_STROKE}" stroke-linejoin="round"/>\n'
        "  </g>\n",
        svg_gradient("h", colors),
        " ".join(str(v) for v in MARK_VIEW),
    )


def monochrome() -> str:
    """One colour (currentColor): the heart with its heartbeat cut out, and the sparkle, as on the tile. For themed icons and printing."""
    return svg(
        f'  <g transform="{heart_transform(ICON.scale, ICON.shift)}">\n'
        f'    <path d="{HEART}{ECG_CUT}" fill="currentColor" fill-rule="evenodd"/>\n'
        f'    <path d="{HEART}" fill="none" stroke="currentColor" stroke-width="{HEART_STROKE}" stroke-linejoin="round"/>\n'
        "  </g>\n"
        f'  <path d="{sparkle(*ICON.sparkle)}" fill="currentColor"/>\n'
    )


# ---- Android ----


def argb(color: str, alpha: float = 1.0) -> str:
    return f"#{round(alpha * 255):02X}{color[1:].upper()}"


def vector(comment: str, body: str, aapt: bool = False) -> str:
    ns = '\n    xmlns:aapt="http://schemas.android.com/aapt"' if aapt else ""
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        f"<!-- {comment} Written by branding/heart/make.py. -->\n"
        f'<vector xmlns:android="http://schemas.android.com/apk/res/android"{ns}\n'
        f'    android:width="{CANVAS_DP}dp"\n'
        f'    android:height="{CANVAS_DP}dp"\n'
        f'    android:viewportWidth="{CANVAS_DP}"\n'
        f'    android:viewportHeight="{CANVAS_DP}">\n'
        # The 512 tile, as the middle 72 dp of the canvas.
        f'    <group android:scaleX="{K:g}" android:scaleY="{K:g}" android:translateX="{num(INSET)}" android:translateY="{num(INSET)}">\n'
        + body
        + "    </group>\n"
        "</vector>\n"
    )


def heart_group(body: str) -> str:
    cx, cy = CENTER
    return (
        f'        <group android:pivotX="{num(cx)}" android:pivotY="{num(cy)}" android:scaleX="{num(ICON.scale[0])}" android:scaleY="{num(ICON.scale[1])}"'
        f' android:translateX="{num(ICON.shift[0])}" android:translateY="{num(ICON.shift[1])}">\n'
        + body
        + "        </group>\n"
    )


def android_gradient(attr: str) -> str:
    x1, y1, x2, y2 = gradient_line()
    return (
        f'                <aapt:attr name="android:{attr}">\n'
        f'                    <gradient android:type="linear" android:startX="{num(x1)}" android:startY="{num(y1)}" android:endX="{num(x2)}" android:endY="{num(y2)}">\n'
        f'                        <item android:offset="0" android:color="{argb(HEART_COLORS[0])}" />\n'
        f'                        <item android:offset="1" android:color="{argb(HEART_COLORS[1])}" />\n'
        "                    </gradient>\n"
        "                </aapt:attr>\n"
    )


def background() -> str:
    """The night tile with its glow, over the whole canvas (the glow placed as on the 512 tile)."""
    edge = INSET / K  # the canvas reaches this far past the tile on each side
    rect = f"M{num(-edge)} {num(-edge)}h{num(512 + 2 * edge)}v{num(512 + 2 * edge)}h{num(-512 - 2 * edge)}z"
    return vector(
        "The app icon's background: the night tile, with a soft purple aurora at its top left.",
        f'        <path android:pathData="{rect}" android:fillColor="{argb(NIGHT)}" />\n'
        f'        <path android:pathData="{rect}">\n'
        '            <aapt:attr name="android:fillColor">\n'
        f'                <gradient android:type="radial" android:centerX="128" android:centerY="25.6" android:gradientRadius="435.2">\n'
        f'                    <item android:offset="0" android:color="{argb(GLOW, GLOW_OPACITY)}" />\n'
        f'                    <item android:offset="1" android:color="{argb(GLOW, 0)}" />\n'
        "                </gradient>\n"
        "            </aapt:attr>\n"
        "        </path>\n",
        aapt=True,
    )


def foreground() -> str:
    """The heart, its heartbeat in the tile's colour, the sparkle: inside the 66 dp safe zone."""
    return vector(
        "The app icon's foreground: the heart in pink lilac to mint, the heartbeat in the tile's colour, and a white sparkle, inside the 66dp safe zone.",
        heart_group(
            f'            <path android:pathData="{HEART}" android:strokeWidth="{HEART_STROKE}" android:strokeLineJoin="round">\n'
            + android_gradient("fillColor")
            + android_gradient("strokeColor")
            + "            </path>\n"
            f'            <path android:pathData="{ecg_line(ECG_POINTS)}" android:strokeColor="{argb(NIGHT)}" android:strokeWidth="{ECG_STROKE}"'
            ' android:strokeLineCap="round" android:strokeLineJoin="round" />\n'
        )
        + f'        <path android:pathData="{sparkle(*ICON.sparkle)}" android:fillColor="{argb(SPARKLE_COLOR)}" />\n',
        aapt=True,
    )


def monochrome_layer() -> str:
    """The themed icon's layer (Android 13 and later tint it): the heart with its heartbeat cut out, and the sparkle."""
    return vector(
        "The themed icon's layer (Android 13 and later draw it in the wallpaper's colours): the heart with its heartbeat cut out, and the sparkle, one colour.",
        heart_group(
            f'            <path android:pathData="{HEART}{ECG_CUT}" android:fillColor="#FFFFFFFF" android:fillType="evenOdd" />\n'
            f'            <path android:pathData="{HEART}" android:strokeColor="#FFFFFFFF" android:strokeWidth="{HEART_STROKE}" android:strokeLineJoin="round" />\n'
        )
        + f'        <path android:pathData="{sparkle(*ICON.sparkle)}" android:fillColor="#FFFFFFFF" />\n',
    )


ADAPTIVE = (
    '<?xml version="1.0" encoding="utf-8"?>\n'
    '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
    '    <background android:drawable="@drawable/ic_launcher_background" />\n'
    '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
    '    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />\n'
    "</adaptive-icon>\n"
)


# ---- Writing ----


def write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)
    print(path.relative_to(ROOT))


def chrome():
    for name in ("google-chrome", "chromium", "chromium-browser", "chrome"):
        found = shutil.which(name)
        if found:
            return found
    return None


def render(browser: str, source: Path, out: Path, size: int) -> None:
    """[source] (an SVG) as a [size] px PNG, its corners kept transparent."""
    out.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [
            browser, "--headless", "--disable-gpu", "--no-sandbox", "--hide-scrollbars", "--force-device-scale-factor=1",
            "--default-background-color=00000000", f"--window-size={size},{size}", f"--screenshot={out}", source.as_uri(),
        ],
        check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=120,
    )
    print(out.relative_to(ROOT))


def main() -> None:
    if reach(ICON) * K > SAFE_DP / 2:
        raise SystemExit(f"The icon reaches {reach(ICON) * K:.1f} dp from the centre: past the {SAFE_DP} dp safe zone")
    print(f"The foreground reaches {reach(ICON) * K:.1f} dp from the centre (the safe zone: {SAFE_DP / 2:g} dp).")
    x0, y0, x1, y1 = BOX
    sx, sy = MARK_SCALE
    hs = HEART_STROKE / 2
    vx, vy, vw, vh = MARK_VIEW
    if not (vx < CENTER[0] + (x0 - hs - CENTER[0]) * sx and CENTER[0] + (x1 + hs - CENTER[0]) * sx < vx + vw
            and vy < CENTER[1] + (y0 - hs - CENTER[1]) * sy and CENTER[1] + (y1 + hs - CENTER[1]) * sy < vy + vh):
        raise SystemExit("The mark's view box doesn't hold the heart")

    svgs = HERE / "svg"
    write(svgs / "heart-icon.svg", icon(ICON))
    write(svgs / "heart-icon-full.svg", icon(ICON, rounded=False))
    write(svgs / "heart-icon-small.svg", icon(SMALL))
    write(svgs / "heart-mark-light.svg", mark(ON_LIGHT))
    write(svgs / "heart-mark-dark.svg", mark(ON_DARK))
    write(svgs / "heart-monochrome.svg", monochrome())

    res = ROOT / "android/src/main/res"
    write(res / "drawable/ic_launcher_background.xml", background())
    write(res / "drawable/ic_launcher_foreground.xml", foreground())
    write(res / "drawable/ic_launcher_monochrome.xml", monochrome_layer())
    write(res / "mipmap-anydpi/ic_launcher.xml", ADAPTIVE)
    write(res / "mipmap-anydpi/ic_launcher_round.xml", ADAPTIVE)

    web = ROOT / "web/public"
    write(web / "icon.svg", icon(ICON))
    write(web / "favicon.svg", icon(SMALL))

    browser = chrome()
    if browser is None:
        print("No Chrome or Chromium found: the PNGs are left as they were.", file=sys.stderr)
    else:
        pngs = HERE / "png"
        render(browser, svgs / "heart-icon.svg", pngs / "heart-icon-512.png", 512)
        render(browser, svgs / "heart-icon.svg", pngs / "heart-icon-192.png", 192)
        render(browser, svgs / "heart-icon-full.svg", pngs / "apple-touch-icon-180.png", 180)
        shutil.copyfile(pngs / "apple-touch-icon-180.png", web / "apple-touch-icon.png")
        for to in ("fdroid/repo-icon.png", "fdroid/metadata/app.superawesomemagical.health/en-US/images/icon.png"):
            shutil.copyfile(pngs / "heart-icon-512.png", ROOT / to)
            print(to)

    print(f"\nECG_CUT (the heartbeat's outline, for HeartMark.tsx and HeartMark.kt):\n{ECG_CUT}")


if __name__ == "__main__":
    main()
