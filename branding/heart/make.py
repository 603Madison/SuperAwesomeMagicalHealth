#!/usr/bin/env python3
"""
The heart logo's sources, written from one place so every file draws the same heart.

    python3 branding/heart/make.py

writes the SVGs (svg/) and the Android vector drawables (android/res/) beside this script. No
dependencies. The PNGs in png/ are rendered from svg/ (see README.md).

The heart is two circles (the lobes, radius 76) joined by straight sides to a softly rounded tip,
on a 512 grid, with the current logo's heartbeat line inside it. The same path data is drawn in the
apps (web/src/components/HeartMark.tsx, android/…/ui/you/HeartMark.kt): change it there too.
"""

from pathlib import Path

HERE = Path(__file__).resolve().parent

# The heart, on a 512 grid: about 272 wide and 250 tall, centred on (256, 254.6).
HEART = (
    "M237.8 370.9L138.5 255.6A76 76 0 1 1 256 159.4"
    "A76 76 0 1 1 373.5 255.6L274.2 370.9A24 24 0 0 1 237.8 370.9Z"
)
# The heartbeat (the current icon's, fitted inside the heart).
ECG = "M168 250h36l20-48 38 96 26-62 16 14h40"
# For the smallest sizes (favicons): the spike with short ends, so it never runs into the sides at 16 to 32 px.
ECG_SMALL = "M190 254h28l24-58 36 108 26-50h18"

CENTER = (256, 254.6)

# The family's Aurora: the icon's purple into its green, and the themes' own for marks on a page.
TILE = ("#5b3fd1", "#0f9d77")
GLOW = "#b9a6ff"
ON_LIGHT = ("#6a3fd6", "#00805e")  # Aurora's light-theme primary and accent
ON_DARK = ("#cdbdff", "#62e0b3")  # Aurora's dark-theme primary and accent

STROKE = 28
ECG_STROKE = 24

# The heart alone, with its stroke and a little room: for the marks (16 wide by 15 tall).
MARK_VIEW = "96 104 320 300"


def svg(body: str, defs: str = "", view: str = "0 0 512 512") -> str:
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{view}">\n'
        + (f"  <defs>\n{defs}  </defs>\n" if defs else "")
        + body
        + "</svg>\n"
    )


def tile(stroke: int, ecg_stroke: int, ecg: str, scale: float = 1.0) -> str:
    """The app icon: the Aurora tile, its soft glow, and the heart in white ([scale]d up for favicons)."""
    defs = (
        '    <linearGradient id="a" x1="0" y1="0" x2="1" y2="1">\n'
        f'      <stop offset="0" stop-color="{TILE[0]}"/>\n'
        f'      <stop offset="1" stop-color="{TILE[1]}"/>\n'
        "    </linearGradient>\n"
        '    <radialGradient id="g" cx="0.2" cy="0.1" r="0.9">\n'
        f'      <stop offset="0" stop-color="{GLOW}" stop-opacity="0.55"/>\n'
        f'      <stop offset="1" stop-color="{GLOW}" stop-opacity="0"/>\n'
        "    </radialGradient>\n"
    )
    body = (
        '  <rect width="512" height="512" rx="116" fill="url(#a)"/>\n'
        '  <rect width="512" height="512" rx="116" fill="url(#g)"/>\n'
    )
    heart = (
        f'<path d="{HEART}" fill="#ffffff" fill-opacity="0.16" stroke="#ffffff" stroke-width="{stroke}" stroke-linejoin="round"/>\n'
        f'<path d="{ecg}" fill="none" stroke="#ffffff" stroke-width="{ecg_stroke}" stroke-linecap="round" stroke-linejoin="round"/>\n'
    )
    if scale == 1.0:
        body += "".join(f"  {line}\n" for line in heart.splitlines())
    else:
        cx, cy = CENTER
        body += f'  <g transform="translate({cx} {cy}) scale({scale}) translate({-cx} {-cy})">\n'
        body += "".join(f"    {line}\n" for line in heart.splitlines())
        body += "  </g>\n"
    return svg(body, defs)


def mark(colors: tuple[str, str]) -> str:
    """The heart on its own, in the Aurora gradient: for a page (light or dark)."""
    defs = (
        '    <linearGradient id="h" gradientUnits="userSpaceOnUse" x1="120" y1="130" x2="392" y2="380">\n'
        f'      <stop offset="0" stop-color="{colors[0]}"/>\n'
        f'      <stop offset="1" stop-color="{colors[1]}"/>\n'
        "    </linearGradient>\n"
    )
    body = (
        f'  <path d="{HEART}" fill="url(#h)" fill-opacity="0.14" stroke="url(#h)" stroke-width="{STROKE}" stroke-linejoin="round"/>\n'
        f'  <path d="{ECG}" fill="none" stroke="url(#h)" stroke-width="{ECG_STROKE}" stroke-linecap="round" stroke-linejoin="round"/>\n'
    )
    return svg(body, defs, MARK_VIEW)


def monochrome() -> str:
    """One colour (currentColor), no fill: for themed icons, notifications and printing."""
    body = (
        f'  <path d="{HEART}" fill="none" stroke="currentColor" stroke-width="{STROKE}" stroke-linejoin="round"/>\n'
        f'  <path d="{ECG}" fill="none" stroke="currentColor" stroke-width="{ECG_STROKE}" stroke-linecap="round" stroke-linejoin="round"/>\n'
    )
    return svg(body, view=MARK_VIEW)


# ---- Android ----

# The adaptive icon's foreground is 108 dp with a 66 dp safe zone: the heart's farthest point
# (a lobe's edge, with its stroke) is 167 units from its centre, so 0.175 keeps it 29 dp out
# (a little inside the 33 dp safe zone, about as wide as the current ring).
SCALE = 0.175
TX = round(54 - CENTER[0] * SCALE, 3)
TY = round(54 - CENTER[1] * SCALE, 3)

VECTOR_HEAD = (
    '<?xml version="1.0" encoding="utf-8"?>\n'
    "{comment}"
    '<vector xmlns:android="http://schemas.android.com/apk/res/android"{aapt}\n'
    '    android:width="{size}dp"\n'
    '    android:height="{size}dp"\n'
    '    android:viewportWidth="{viewport}"\n'
    '    android:viewportHeight="{viewport}">\n'
)


def foreground(monochrome_layer: bool) -> str:
    what = (
        "The themed icon's layer (Android 13 and later draw it in the wallpaper's colours): the heart and its heartbeat, one colour."
        if monochrome_layer
        else "A heart with the heartbeat inside, in white over the Aurora background, inside the 66dp safe zone."
    )
    fill = "" if monochrome_layer else '\n            android:fillColor="#29FFFFFF"'
    return (
        VECTOR_HEAD.format(comment=f"<!-- {what} -->\n", aapt="", size=108, viewport=108)
        + f'    <group android:scaleX="{SCALE}" android:scaleY="{SCALE}" android:translateX="{TX}" android:translateY="{TY}">\n'
        "        <path\n"
        f'            android:pathData="{HEART}"{fill}\n'
        '            android:strokeColor="#FFFFFFFF"\n'
        f'            android:strokeWidth="{STROKE}"\n'
        '            android:strokeLineJoin="round" />\n'
        "        <path\n"
        f'            android:pathData="{ECG}"\n'
        '            android:strokeColor="#FFFFFFFF"\n'
        f'            android:strokeWidth="{ECG_STROKE}"\n'
        '            android:strokeLineCap="round"\n'
        '            android:strokeLineJoin="round" />\n'
        "    </group>\n"
        "</vector>\n"
    )


def gradient(colors: tuple[str, str], alpha: str = "FF") -> str:
    return (
        '            <aapt:attr name="android:{attr}">\n'
        '                <gradient android:type="linear" android:startX="120" android:startY="130" android:endX="392" android:endY="380">\n'
        f'                    <item android:offset="0" android:color="#{alpha}{colors[0][1:].upper()}" />\n'
        f'                    <item android:offset="1" android:color="#{alpha}{colors[1][1:].upper()}" />\n'
        "                </gradient>\n"
        "            </aapt:attr>\n"
    )


def android_mark(colors: tuple[str, str], scheme: str) -> str:
    return (
        VECTOR_HEAD.format(
            comment=f"<!-- The heart in the Aurora gradient, for a {scheme} background (an About page, a splash). -->\n",
            aapt='\n    xmlns:aapt="http://schemas.android.com/aapt"', size=96, viewport=512,
        )
        + "    <path\n"
        f'        android:pathData="{HEART}"\n'
        f'        android:strokeWidth="{STROKE}"\n'
        '        android:strokeLineJoin="round">\n'
        + gradient(colors, "24").format(attr="fillColor")
        + gradient(colors).format(attr="strokeColor")
        + "    </path>\n"
        "    <path\n"
        f'        android:pathData="{ECG}"\n'
        f'        android:strokeWidth="{ECG_STROKE}"\n'
        '        android:strokeLineCap="round"\n'
        '        android:strokeLineJoin="round">\n'
        + gradient(colors).format(attr="strokeColor")
        + "    </path>\n"
        "</vector>\n"
    )


ADAPTIVE = (
    '<?xml version="1.0" encoding="utf-8"?>\n'
    '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
    '    <background android:drawable="@drawable/ic_launcher_background" />\n'
    '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
    '    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />\n'
    "</adaptive-icon>\n"
)


def write(path: str, text: str) -> None:
    out = HERE / path
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(text)
    print(out.relative_to(HERE))


if __name__ == "__main__":
    write("svg/heart-icon.svg", tile(STROKE, ECG_STROKE, ECG))
    write("svg/heart-icon-small.svg", tile(32, 30, ECG_SMALL, 1.14))
    write("svg/heart-mark-light.svg", mark(ON_LIGHT))
    write("svg/heart-mark-dark.svg", mark(ON_DARK))
    write("svg/heart-monochrome.svg", monochrome())
    write("android/res/drawable/ic_launcher_foreground.xml", foreground(False))
    write("android/res/drawable/ic_launcher_monochrome.xml", foreground(True))
    write("android/res/drawable/heart_mark_light.xml", android_mark(ON_LIGHT, "light"))
    write("android/res/drawable/heart_mark_dark.xml", android_mark(ON_DARK, "dark"))
    write("android/res/mipmap-anydpi/ic_launcher.xml", ADAPTIVE)
    write("android/res/mipmap-anydpi/ic_launcher_round.xml", ADAPTIVE)
