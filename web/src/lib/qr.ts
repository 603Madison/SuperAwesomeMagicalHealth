import qrcode from "qrcode-generator";

/*
 * A QR code, made here in the browser (qrcode-generator, pinned in package.json and bundled): the
 * two-factor secret in its otpauth:// address never goes to a QR service or anywhere else. The
 * picture is one SVG path of dark squares, drawn by components/QrCode.tsx.
 */

/** The code for [text]: how many squares a side, and an SVG path (one unit a square) of the dark ones. */
export function qrPath(text: string): { size: number; path: string } {
  // Medium error correction: plenty for a screen, and a smaller code than High.
  const qr = qrcode(0, "M");
  qr.addData(text, "Byte");
  qr.make();
  const size = qr.getModuleCount();
  const parts: string[] = [];
  for (let row = 0; row < size; row++) {
    let col = 0;
    while (col < size) {
      if (!qr.isDark(row, col)) { col++; continue; }
      // A run of dark squares along the row is one rectangle.
      let end = col;
      while (end < size && qr.isDark(row, end)) end++;
      parts.push(`M${col} ${row}h${end - col}v1h-${end - col}z`);
      col = end;
    }
  }
  return { size, path: parts.join("") };
}
