import { readdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { brotliCompressSync, constants, gzipSync } from "node:zlib";

/**
 * A Vite plugin: Brotli and gzip copies of the built files that compress (scripts, styles, the
 * page, icons), next to each one, so the server sends the smallest a browser takes
 * (server/.../App.kt, `preCompressed`) without compressing anything as it's asked for. Fonts are
 * compressed already. Plain JavaScript, as the web app's TypeScript has no Node types.
 *
 * @returns {import("vite").Plugin}
 */
export function precompress() {
  let outDir = "dist";
  return {
    name: "samh-precompress",
    apply: "build",
    configResolved(config) {
      outDir = config.build.outDir;
    },
    closeBundle() {
      /** @param {string} dir @returns {string[]} */
      const walk = (dir) =>
        readdirSync(dir).flatMap((name) => {
          const path = join(dir, name);
          return statSync(path).isDirectory() ? walk(path) : [path];
        });
      for (const file of walk(outDir)) {
        if (!/\.(js|mjs|css|html|svg|json|txt)$/.test(file)) continue;
        const body = readFileSync(file);
        if (body.length < 1024) continue;
        writeFileSync(`${file}.br`, brotliCompressSync(body, { params: { [constants.BROTLI_PARAM_QUALITY]: 11, [constants.BROTLI_PARAM_SIZE_HINT]: body.length } }));
        writeFileSync(`${file}.gz`, gzipSync(body, { level: 9 }));
      }
    },
  };
}
