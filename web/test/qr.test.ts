// The two-factor QR code (src/lib/qr.ts), made locally with the bundled qrcode-generator (npm test).

import { test } from "node:test";
import assert from "node:assert/strict";
import { qrPath } from "../src/lib/qr.ts";

test("an otpauth address becomes a QR code here, with its finder squares where scanners look", () => {
  const uri = "otpauth://totp/Health:sam?secret=JBSWY3DPEHPK3PXP&issuer=Health&algorithm=SHA1&digits=6&period=30";
  const { size, path } = qrPath(uri);
  // Versions grow four squares a side at a time, from 21.
  assert.ok(size >= 21 && (size - 21) % 4 === 0, `size ${size}`);
  // The top-left finder: a run of seven dark squares on the first row, and one at the top right too.
  assert.ok(path.startsWith("M0 0h7v1h-7z"), path.slice(0, 20));
  assert.ok(path.includes(`M${size - 7} 0h7v1h-7z`));
  // The same text, the same code.
  assert.equal(qrPath(uri).path, path);
  assert.notEqual(qrPath(`${uri}x`).path, path);
});
