import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import { precompress } from "./precompress.js";

// `npm run dev` serves the web app on :5173 and passes the API to a server on :8080.
export default defineConfig({
  plugins: [react(), precompress()],
  build: {
    outDir: "dist",
    sourcemap: false,
    // Every page is its own chunk (App.tsx); this warns if one grows past what a page should be.
    chunkSizeWarningLimit: 400,
    rolldownOptions: {
      output: {
        codeSplitting: {
          groups: [
            // React, the router and the store change only with an upgrade: one chunk that stays cached across releases.
            { name: "vendor", test: /node_modules[\\/](react|react-dom|scheduler|react-router|react-router-dom|zustand|cookie|set-cookie-parser)[\\/]/ },          ],
        },
      },
    },
  },
  server: {
    proxy: {
      "/api": { target: "http://localhost:8080", changeOrigin: false },
    },
  },
});
