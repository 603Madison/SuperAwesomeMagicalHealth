# The heart logo (a draft)

A rounded heart with the current logo's heartbeat inside, in the family's Aurora (purple into
green), drawn with the current icon's white strokes. **The app icon hasn't changed yet**: this
folder holds everything needed to switch, for when the owner decides. The heart already shows in
the apps, on You › About and in the little moment seven taps on its version open.

Everything here is written by `make.py` (no dependencies) from one heart and one heartbeat, so
change the shapes there and run it again:

```bash
python3 branding/heart/make.py
```

The apps draw the same path data themselves (`web/src/components/HeartMark.tsx`,
`android/…/ui/you/HeartMark.kt`): change those too if the shape changes.

## What's here

| File | What it is |
| --- | --- |
| `svg/heart-icon.svg` | The app icon: the Aurora tile with the heart in white (replaces `web/public/icon.svg`). |
| `svg/heart-icon-small.svg` | The same for 16 to 32 px (the favicon): the heart a little larger, the heartbeat's ends shorter, so it never runs into the sides. |
| `svg/heart-mark-light.svg`, `svg/heart-mark-dark.svg` | The heart on its own in the Aurora gradient, for a light or a dark page. |
| `svg/heart-monochrome.svg` | One colour (`currentColor`), no fill: themed icons, printing. |
| `android/res/drawable/ic_launcher_foreground.xml` | The adaptive icon's foreground: the heart in white inside the 66 dp safe zone. |
| `android/res/drawable/ic_launcher_monochrome.xml` | The themed icon's layer (Android 13 and later). |
| `android/res/drawable/heart_mark_light.xml`, `heart_mark_dark.xml` | The heart mark as vector drawables, for a light or a dark background. |
| `android/res/mipmap-anydpi/ic_launcher.xml`, `ic_launcher_round.xml` | The adaptive icon, pointing its monochrome layer at its own drawable. |
| `png/heart-icon-512.png`, `png/heart-icon-192.png` | The app icon as bitmaps (F-Droid wants a 512 px PNG). |

The background layer doesn't change: `android/src/main/res/drawable/ic_launcher_background.xml`
is already the Aurora gradient.

## Switching the app icon to the heart

1. **Android** (adaptive and themed icons): copy the launcher files over the app's own.

   ```bash
   cp branding/heart/android/res/drawable/ic_launcher_foreground.xml android/src/main/res/drawable/
   cp branding/heart/android/res/drawable/ic_launcher_monochrome.xml android/src/main/res/drawable/
   cp branding/heart/android/res/mipmap-anydpi/ic_launcher*.xml android/src/main/res/mipmap-anydpi/
   ```

   Today `ic_launcher.xml` uses the foreground as its monochrome layer too; the heart has a layer of
   its own (no fill), so the themed icon is a clean outline.

2. **Web** (favicon, Apple touch icon, the sidebar and sign-in logos, web push notifications all
   use `/icon.svg`; there's no web manifest): replace `web/public/icon.svg` with
   `svg/heart-icon.svg`. For a crisper favicon, also copy `svg/heart-icon-small.svg` to
   `web/public/favicon.svg` and point `<link rel="icon">` in `web/index.html` at it (leave
   `apple-touch-icon` on `/icon.svg`).

3. **F-Droid**: the app's icon and the repository's icon are both the 512 px PNG.

   ```bash
   cp branding/heart/png/heart-icon-512.png fdroid/metadata/app.superawesomemagical.health/en-US/images/icon.png
   cp branding/heart/png/heart-icon-512.png fdroid/repo-icon.png
   ```

   `fdroid/build.py` copies `repo-icon.png` into the repository and onto its page (`icon.png`).

4. Run the checks in CLAUDE.md, look at the launcher icon on a phone (light and dark wallpaper,
   and themed icons on), and mention the new icon in the release notes.

The Pebble watch app's menu icon (`pebble/resources/images/menu_icon.png`, 25 px) isn't part of
this draft.
