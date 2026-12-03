import { useId } from "react";

/*
 * The heart: a rounded heart with the logo's heartbeat inside (branding/heart, a draft of a new
 * logo). Drawn on About's header in the Aurora gradient, and filled in lilac in the little moment
 * seven taps on the version open. Same path data as branding/heart/make.py and the phone app's
 * HeartMark.kt.
 */

/** On a 512 grid, centred on (256, 254.6). */
export const HEART_PATH = "M237.8 370.9L138.5 255.6A76 76 0 1 1 256 159.4A76 76 0 1 1 373.5 255.6L274.2 370.9A24 24 0 0 1 237.8 370.9Z";
export const ECG_PATH = "M168 250h36l20-48 38 96 26-62 16 14h40";
/** The heart alone, with its stroke and a little room. */
const VIEW = "96 104 320 300";

/**
 * [variant] "mark": outlined in the Aurora gradient (light or dark, about.css); "lilac": filled in
 * New Hampshire's purple lilac, the heartbeat in white.
 */
export function HeartMark({ size, variant = "mark", className = "" }: { size: number; variant?: "mark" | "lilac"; className?: string }) {
  const id = useId().replace(/:/g, "");
  const fill = `heart-fill-${id}`;
  const line = `heart-line-${id}`;
  return (
    <svg viewBox={VIEW} width={size} height={(size * 300) / 320} className={`heart-mark heart-${variant} ${className}`} aria-hidden="true" focusable="false">
      <defs>
        <linearGradient id={line} gradientUnits="userSpaceOnUse" x1="120" y1="130" x2="392" y2="380">
          <stop offset="0" style={{ stopColor: "var(--heart-a)" }} />
          <stop offset="1" style={{ stopColor: "var(--heart-b)" }} />
        </linearGradient>
        <linearGradient id={fill} gradientUnits="userSpaceOnUse" x1="150" y1="130" x2="330" y2="390">
          <stop offset="0" style={{ stopColor: "var(--lilac-a)" }} />
          <stop offset="1" style={{ stopColor: "var(--lilac-b)" }} />
        </linearGradient>
      </defs>
      {variant === "mark" ? (
        <>
          <path d={HEART_PATH} fill={`url(#${line})`} fillOpacity={0.14} stroke={`url(#${line})`} strokeWidth={28} strokeLinejoin="round" />
          <path d={ECG_PATH} fill="none" stroke={`url(#${line})`} strokeWidth={24} strokeLinecap="round" strokeLinejoin="round" />
        </>
      ) : (
        <>
          <path d={HEART_PATH} fill={`url(#${fill})`} stroke={`url(#${fill})`} strokeWidth={28} strokeLinejoin="round" />
          <path d={ECG_PATH} fill="none" stroke="#ffffff" strokeOpacity={0.92} strokeWidth={22} strokeLinecap="round" strokeLinejoin="round" />
        </>
      )}
    </svg>
  );
}
