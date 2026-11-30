import { useMemo } from "react";
import { qrPath } from "../lib/qr";

/**
 * A QR code drawn as an SVG, dark squares on white in every theme (so any camera reads it), with
 * the quiet margin scanners need. Made in the browser by lib/qr.ts: nothing is sent anywhere.
 */
export function QrCode({ text, label, size = 208 }: { text: string; label: string; size?: number }) {
  const qr = useMemo(() => qrPath(text), [text]);
  const margin = 4;
  const box = qr.size + margin * 2;
  return (
    <svg className="qr-code" role="img" aria-label={label} width={size} height={size} viewBox={`0 0 ${box} ${box}`} shapeRendering="crispEdges">
      <rect width={box} height={box} fill="#ffffff" />
      <path d={qr.path} transform={`translate(${margin} ${margin})`} fill="#111827" />
    </svg>
  );
}
