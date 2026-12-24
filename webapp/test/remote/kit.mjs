// What the benches of several players share (test/devices, test/cast): the
// remote bench's server (server.py), the app from the Vite dev server, a
// headless Chromium, and one context per device.

import { spawn, execSync } from "node:child_process";
import { createHash } from "node:crypto";
import { existsSync, mkdirSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const webapp = resolve(here, "../..");
const repo = resolve(webapp, "..");

export const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

export async function until(fn, { timeout = 30000, every = 50 } = {}) {
  const t0 = Date.now();
  for (;;) {
    let v = null;
    try {
      v = await fn();
    } catch {
      /* not there yet */
    }
    if (v) return { value: v, ms: Date.now() - t0 };
    if (Date.now() - t0 > timeout) return { value: null, ms: Date.now() - t0 };
    await sleep(every);
  }
}

async function loadPlaywright() {
  const root = execSync("npm root -g", { stdio: ["ignore", "pipe", "ignore"] }).toString().trim();
  for (const name of ["playwright", "playwright-core"]) {
    const p = join(root, name, "index.mjs");
    if (existsSync(p)) return import(pathToFileURL(p).href);
    try {
      return await import(name);
    } catch {
      /* the next one */
    }
  }
  throw new Error("Playwright is not installed (npm i -g playwright).");
}

function startServer(env, port) {
  const py = existsSync(join(repo, ".venv/bin/python")) ? join(repo, ".venv/bin/python") : "python3";
  const proc = spawn(py, [join(here, "server.py")], {
    cwd: repo,
    stdio: ["pipe", "pipe", "pipe"],
    env: { ...process.env, ...env, ...(port ? { BENCH_PORT: String(port) } : {}) },
  });
  proc.stderr.on("data", (d) => {
    for (const line of String(d).split("\n"))
      if (line && !/"(GET|POST|DELETE|PUT|PATCH|HEAD) \//.test(line)) process.stderr.write(line + "\n");
  });
  return new Promise((ok, fail) => {
    let buf = "";
    proc.stdout.on("data", (d) => {
      buf += d;
      const m = buf.match(/READY (\d+) (.*)\n/);
      if (m) ok({ proc, port: +m[1], tracks: JSON.parse(m[2]) });
    });
    proc.on("exit", (code) => fail(new Error(`server exited ${code}`)));
  });
}

async function stopServer(server) {
  const gone = new Promise((res) => (server.proc.exitCode !== null ? res() : server.proc.once("exit", res)));
  server.proc.stdin.end();
  await Promise.race([gone, sleep(5000)]);
  server.proc.kill();
}

export const PC = { width: 1280, height: 820 };
export const PHONE = { width: 390, height: 844 };

export async function startBench({ shots = null, env = {} } = {}) {
  let server = await startServer(env);
  const { createServer } = await import("vite");
  const vite = await createServer({
    root: webapp,
    configFile: resolve(webapp, "vite.config.js"),
    logLevel: "error",
    // The app's own dependencies only: not every bench page of the folder, and
    // not in a cache another checkout shares.
    cacheDir: join(tmpdir(), "nskit-vite-" + createHash("sha1").update(webapp).digest("hex").slice(0, 8)),
    optimizeDeps: { entries: ["index.html"] },
    server: {
      port: 0,
      host: "127.0.0.1",
      hmr: false,
      watch: null,
      proxy: Object.fromEntries(["/api", "/cast", "/tv", "/ecran", "^/t/"].map((p) => [p, `http://127.0.0.1:${server.port}`])),
    },
  });
  await vite.listen();
  const app = vite.resolvedUrls.local[0];
  const { chromium } = await loadPlaywright();
  const browser = await chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] });
  if (shots) mkdirSync(shots, { recursive: true });
  const errors = [];
  const results = [];
  const bench = {
    app,
    origin: new URL(app).origin,
    /** The server itself: what a page outside the SPA is served from. */
    get server() {
      return `http://127.0.0.1:${server.port}`;
    },
    browser,
    errors,
    tracks: server.tracks,
    check(name, ok, detail = "") {
      results.push(!!ok);
      console.log(`${ok ? "ok  " : "FAIL"} ${name}${detail ? "  — " + detail : ""}`);
    },
    /** Every request a page makes from now on: {method, path, at, body}. */
    record(page) {
      const seen = [];
      page.on("request", (r) => {
        const u = new URL(r.url());
        if (/^\/(api|cast)\//.test(u.pathname))
          seen.push({ method: r.method(), path: u.pathname, at: Date.now(), body: r.postData() });
      });
      return seen;
    },
    async shot(page, name) {
      if (!shots) return;
      await sleep(450); // let the transitions land
      await page.screenshot({ path: join(shots, `${name}.png`) });
    },
    async openApp(user, password, viewport = PC, { userAgent } = {}) {
      const small = viewport.width < 500;
      const context = await browser.newContext({ viewport, isMobile: small, hasTouch: small, userAgent });
      context.setDefaultTimeout(120000); // a loaded machine: events, not clocks
      // index.html names /app/theme-boot.js in full, and vite's dev server puts its base before it.
      await context.route("**/app/app/**", (r) => r.fulfill({ contentType: "text/javascript", body: "" }));
      const page = await context.newPage();
      page.on("pageerror", (e) => errors.push(`${user}: ${e}`));
      await page.goto(app);
      await page.evaluate(
        async (b) => {
          const r = await fetch("/api/login", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(b),
          });
          if (!r.ok) throw new Error("login refused");
        },
        { username: user, password }
      );
      await page.reload();
      await page.waitForSelector("footer.player", { state: "attached", timeout: 120000 });
      return { context, page };
    },
    /** The server goes away and comes back on the same port and database. */
    async restartServer(ms = 0) {
      const port = server.port;
      await stopServer(server);
      await sleep(ms);
      server = await startServer(env, port);
    },
    async end(error = null) {
      if (error) console.error(error);
      for (const e of errors) console.log("page error:", e);
      await browser.close();
      await vite.close();
      await stopServer(server);
      const failed = results.filter((x) => !x).length;
      console.log(`\n${results.length - failed}/${results.length} checks passed`);
      process.exit(error || failed || errors.length ? 1 : 0);
    },
  };
  return bench;
}

/** A page's player store, read from the very module instance the app runs on. */
export const playerOf = (page) =>
  page.evaluate(async () => {
    const { player } = await import("/app/src/lib/stores.js");
    let s;
    player.subscribe((v) => (s = v))();
    const t = s.queue[s.index];
    return {
      index: s.index, playing: s.playing, title: t && t.title, id: t && t.id, t: s.currentTime,
      volume: s.volume, shuffle: s.shuffle, repeat: s.repeat, queue: s.queue.map((x) => x.title),
    };
  });

export const arg = (name, dflt = null) => {
  const i = process.argv.indexOf(`--${name}`);
  return i < 0 ? dflt : process.argv[i + 1];
};
