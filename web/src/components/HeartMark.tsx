import { useId } from "react";

/*
 * The heart: the app icon's (branding/heart/make.py, "E6"), without its tile and sparkle. Solid, a
 * little wider than tall, with the heartbeat cut out so the page shows through; in the icon's pink
 * lilac to mint on a dark page, deeper ones on a light page (about.css). Filled in New Hampshire's
 * purple lilac, the heartbeat in white, in the little moment seven taps on the version open. Same
 * path data as make.py and the phone app's HeartMark.kt.
 */

/** On a 512 grid, centred on (256, 254.6). */
export const HEART_PATH = "M237.8 370.9L138.5 255.6A76 76 0 1 1 256 159.4A76 76 0 1 1 373.5 255.6L274.2 370.9A24 24 0 0 1 237.8 370.9Z";
export const ECG_PATH = "M168 250L204 250L224 202L262 298L288 236L304 250L344 250";
/** The heartbeat's outline (ECG_PATH stroked 22 wide, round), to cut it out of the heart (even-odd). */
export const ECG_CUT_PATH =
  "M168 261L204 261A11 11 0 0 0 214.15 254.23L223.74 231.23L251.77 302.05A11 11 0 0 0 272.14 302.25L292.24 254.33L296.76 258.28A11 11 0 0 0 304 261L344 261A11 11 0 0 0 355 250A11 11 0 0 0 344 239L308.13 239L295.24 227.72A11 11 0 0 0 277.86 231.75L262.29 268.86L234.23 197.95A11 11 0 0 0 213.85 197.77L196.67 239L168 239A11 11 0 0 0 157 250A11 11 0 0 0 168 261Z";
/** As on the icon: a little wider than tall, about the heart's centre. */
const PLACE = "translate(256 254.6) scale(1.1 1.03) translate(-256 -254.6)";
/** The heart alone, with its stroke and a little room. */
const VIEW = "88 108 336 292";

/**
 * [variant] "mark": the icon's gradient, the heartbeat cut out (light or dark, about.css); "lilac":
 * filled in New Hampshire's purple lilac, the heartbeat in white.
 */
export function HeartMark({ size, variant = "mark", className = "" }: { size: number; variant?: "mark" | "lilac"; className?: string }) {
  const id = useId().replace(/:/g, "");
  const fill = `heart-fill-${id}`;
  const line = `heart-line-${id}`;
  return (
    <svg viewBox={VIEW} width={size} height={(size * 292) / 336} className={`heart-mark heart-${variant} ${className}`} aria-hidden="true" focusable="false">
      <defs>
        <linearGradient id={line} gradientUnits="userSpaceOnUse" x1="119.17" y1="128.95" x2="368.47" y2="401.54">
          <stop offset="0" style={{ stopColor: "var(--heart-a)" }} />
          <stop offset="1" style={{ stopColor: "var(--heart-b)" }} />
        </linearGradient>
        <linearGradient id={fill} gradientUnits="userSpaceOnUse" x1="150" y1="130" x2="330" y2="390">
          <stop offset="0" style={{ stopColor: "var(--lilac-a)" }} />
          <stop offset="1" style={{ stopColor: "var(--lilac-b)" }} />
        </linearGradient>
      </defs>
      <g transform={PLACE}>
        {variant === "mark" ? (
          <>
            <path d={HEART_PATH + ECG_CUT_PATH} fill={`url(#${line})`} fillRule="evenodd" />
            <path d={HEART_PATH} fill="none" stroke={`url(#${line})`} strokeWidth={20} strokeLinejoin="round" />
          </>
        ) : (
          <>
            <path d={HEART_PATH} fill={`url(#${fill})`} stroke={`url(#${fill})`} strokeWidth={20} strokeLinejoin="round" />
            <path d={ECG_PATH} fill="none" stroke="#ffffff" strokeOpacity={0.92} strokeWidth={22} strokeLinecap="round" strokeLinejoin="round" />
          </>
        )}
      </g>
    </svg>
  );
}
