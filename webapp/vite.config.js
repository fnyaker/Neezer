import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { brotliCompressSync, constants as zlibConstants, gzipSync } from "node:zlib";
import { join } from "node:path";
import { defineConfig } from "vite";
import { svelte } from "@sveltejs/vite-plugin-svelte";

const pkg = JSON.parse(readFileSync(new URL("./package.json", import.meta.url), "utf8"));

// One identity per build, compiled INTO the bundle and written NEXT TO it.
// The running app knows which build it is (__APP_BUILD__) and the server knows
// which build it serves (dist/version.json), so "is there a new version?" is an
// exact comparison instead of a guess about cache freshness. CI can pin it with
// NSUPY_BUILD_ID; otherwise every build gets a fresh timestamped id.
const BUILD_ID =
  process.env.NSUPY_BUILD_ID || `${pkg.version}+${Date.now().toString(36)}`;

function buildStamp() {
  let outDir = "dist";
  let assets = [];
  return {
    name: "neezer-build-stamp",
    configResolved(config) {
      outDir = config.build.outDir;
    },
    // EVERY file the build emitted, not just the ones index.html points at.
    //
    // The service worker used to discover a build's assets by scraping href=
    // and src= out of index.html, which is exactly the set of files Vite
    // statically preloads — and says nothing about a chunk reached through a
    // dynamic import(). The moment anything is code-split (a route, the
    // animation engine), those chunks exist, are needed, and would never be
    // staged: the app installs, goes offline, and the first navigation to a
    // split route fails. So the manifest is written here, where the whole
    // bundle is known, and sw.js stages what it lists.
    generateBundle(_options, bundle) {
      assets = Object.keys(bundle)
        .map((k) => bundle[k].fileName)
        .filter((f) => f && f !== "index.html")
        // onnxruntime-web's 11 MB runtime is only for the admin's client analysis, which needs the
        // network anyway: it is fetched when a run starts, never staged on every phone.
        .filter((f) => !/^assets\/ort-wasm.*\.(wasm|mjs)$/.test(f))
        .map((f) => `/app/${f}`)
        .sort();
    },
    // Rollup calls closeBundle after a FAILED build too, with the error: nothing
    // was emitted, the previous bundle is still in outDir, and a manifest
    // written then names a new build over the old files (every client would be
    // told to update to what it already runs).
    closeBundle(error) {
      if (error || !assets.length) return;
      writeFileSync(
        join(outDir, "version.json"),
        JSON.stringify({ build: BUILD_ID, version: pkg.version, ts: Date.now(), assets })
      );
    },
  };
}

// Precompress what the server hands out as files — the bundles, the styles,
// the WebAssembly — so spa.py can answer with the smallest encoding the
// browser accepts. Those responses are sent as files (direct passthrough), so
// the server's own on-the-fly gzip never saw them: the main bundle went out as
// 460 kB, on every first visit and every update the service worker stages.
// Compressed once, at build time, at the highest setting: it costs the build a
// second or two and the server nothing.
function precompress() {
  const EXT = /\.(js|mjs|css|html|wasm|svg|json|webmanifest|txt)$/;
  let outDir = "dist";
  return {
    name: "neezer-precompress",
    apply: "build",
    configResolved(config) {
      outDir = config.build.outDir;
    },
    writeBundle(_options, bundle) {
      const names = new Set(Object.values(bundle).map((f) => f.fileName));
      // index.html and what public/ copied are files too.
      // theme-boot.js is the blocking pre-paint script: 6.8 kB plain, on every first load.
      const screen = ["formats.js", "cast.js", "cast.css", "qrcode.js"].map((f) => "screen/" + f);
      for (const extra of ["index.html", "sw.js", "theme-boot.js", ...screen]) if (existsSync(join(outDir, extra))) names.add(extra);
      for (const name of names) {
        if (!EXT.test(name) || name === "version.json") continue;
        const path = join(outDir, name);
        const raw = readFileSync(path);
        if (raw.length < 1024) continue;
        const br = brotliCompressSync(raw, {
          params: {
            [zlibConstants.BROTLI_PARAM_QUALITY]: 11,
            [zlibConstants.BROTLI_PARAM_SIZE_HINT]: raw.length,
          },
        });
        const gz = gzipSync(raw, { level: 9 });
        // Only where it saves something: a file that does not compress is
        // served plain rather than larger.
        if (br.length < raw.length * 0.9) writeFileSync(path + ".br", br);
        if (gz.length < raw.length * 0.9) writeFileSync(path + ".gz", gz);
      }
    },
  };
}

// The stylesheet, moved from <head> to just before #app: a sheet in the head
// holds the first paint for its whole download, and the boot frame above it needs
// none of it. #app and the module script still wait for it (a sheet in the body
// blocks what follows, scripts included).
function paintBeforeStyles() {
  return {
    name: "neezer-paint-before-styles",
    enforce: "post",
    transformIndexHtml: {
      order: "post",
      handler(html) {
        const links = [];
        const rest = html.replace(/\n?\s*<link rel="stylesheet"[^>]*>/g, (m) => (links.push(m.trim()), ""));
        return rest.replace('<div id="app">', links.join("\n    ") + '\n    <div id="app">');
      },
    },
  };
}

// Served by Flask under /app, so assets must be referenced from /app/.
// Build output goes straight into the Python package so it ships in Docker.
// Svelte preprocessing (incl. TS) is configured in svelte.config.js.
export default defineConfig({
  plugins: [svelte(), paintBeforeStyles(), buildStamp(), precompress()],
  base: "/app/",
  define: {
    __APP_BUILD__: JSON.stringify(BUILD_ID),
    __APP_VERSION__: JSON.stringify(pkg.version),
  },
  // Module workers: the client analysis worker loads onnxruntime-web on demand, and a worker
  // that imports lazily needs code-splitting, which the default "iife" cannot do.
  worker: { format: "es" },
  build: {
    outDir: "../neezer/webui/dist",
    emptyOutDir: true,
  },
  server: {
    // `npm run dev` proxies API calls to a locally running neezer.
    proxy: {
      "/api": "http://localhost:5000",
    },
  },
});
