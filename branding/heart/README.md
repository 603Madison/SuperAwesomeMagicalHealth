# The app icon: the heart

A night tile (`#141a2e`) with a soft purple aurora glow at its top left (`#a06cff`); a solid heart,
a little wider than tall, in a pink lilac to mint gradient (`#e3b8ff` → `#7fe3c4`); the heartbeat
cut through it in the tile's colour; and a white four-point sparkle at the top right. (The owner
chose it as "E6" from a set of drafts.)

Everything is written by `make.py` (no dependencies) from one heart, one heartbeat and one
placement, so change them there and run it again:

```bash
python3 branding/heart/make.py
```

It writes this folder's SVGs and PNGs **and the app's own copies** (below), checks that the
Android foreground stays inside the 66 dp safe zone, and prints the heartbeat's outline for the
in-app heart. The PNGs are drawn by a headless Chrome or Chromium if one is installed; without
one, they're left as they are.

The apps draw the heart themselves too, without the tile or sparkle
(`web/src/components/HeartMark.tsx`, `android/…/ui/you/HeartMark.kt`: About's header and the little
moment seven taps on its version open), with the heartbeat cut out so the page shows through: the
icon's colours on a dark page, deeper ones on a light page (`#a24fe0` → `#0a8f6c`, both at least
3:1 against it). If the shape changes, copy its path data, `ECG_CUT`, the placement and the view
box there.

## What it writes

| File | What it is |
| --- | --- |
| `svg/heart-icon.svg` | The app icon: the rounded tile, the heart, the sparkle. |
| `svg/heart-icon-full.svg` | The same with square corners, for Apple's own mask. |
| `svg/heart-icon-small.svg` | The favicon (16 to 32 px): the heart and sparkle larger, a bolder heartbeat that's just the spike. |
| `svg/heart-mark-light.svg`, `svg/heart-mark-dark.svg` | The heart on its own, heartbeat cut out, for a light or a dark page. |
| `svg/heart-monochrome.svg` | One colour (`currentColor`): the heart with its heartbeat cut out, and the sparkle. Themed icons, printing. |
| `png/heart-icon-512.png`, `png/heart-icon-192.png` | The app icon as bitmaps, corners transparent. |
| `png/apple-touch-icon-180.png` | The square-cornered icon at 180 px. |

And in the app:

| File | From |
| --- | --- |
| `android/src/main/res/drawable/ic_launcher_background.xml` | The adaptive icon's background: the night tile and its glow (a radial gradient), over the whole 108 dp canvas. |
| `android/src/main/res/drawable/ic_launcher_foreground.xml` | Its foreground: the heart, heartbeat and sparkle, placed as on the tile (the tile is the middle 72 dp), all inside the 66 dp safe zone so no launcher's mask clips the sparkle. Also the Android 12+ splash screen's icon. |
| `android/src/main/res/drawable/ic_launcher_monochrome.xml` | The themed icon's layer (Android 13+): the heart with its heartbeat cut out (even-odd), and the sparkle. |
| `android/src/main/res/mipmap-anydpi/ic_launcher.xml`, `ic_launcher_round.xml` | The adaptive icon (minSdk is 28, so no bitmap mipmaps). |
| `web/public/icon.svg` | The web app's icon: its sidebar and sign-in logos, and web push notifications. |
| `web/public/favicon.svg` | `svg/heart-icon-small.svg`: the browser tab (`web/index.html`). |
| `web/public/apple-touch-icon.png` | `png/apple-touch-icon-180.png`: the home screen icon on iPhones and iPads. |
| `fdroid/repo-icon.png`, `fdroid/metadata/app.superawesomemagical.health/en-US/images/icon.png` | `png/heart-icon-512.png`: F-Droid's app icon, and the repository's (`fdroid/build.py` also puts it on its page). |

The splash screen's background is the tile's colour (`@color/splash`, set in both themes'
`Theme.Health`), so the app opens on the heart over the night tile.

The Pebble watch app's menu icon (`pebble/resources/images/menu_icon.png`, 25 px) is already a
small purple heart with a heartbeat; it isn't drawn from here.
