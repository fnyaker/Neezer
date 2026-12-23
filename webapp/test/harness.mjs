// What the browser tests share (test/queue/run.mjs, test/player/run.mjs): a
// real server on a big synthetic library, Playwright, and audio to play.
//
// Not a test itself (npm test only picks up *.test.mjs).
import { spawn, execSync } from "node:child_process";
import { dirname, join, resolve } from "node:path";
import { existsSync, readFileSync } from "node:fs";
import { fileURLToPath, pathToFileURL } from "node:url";

/** A real sleeve (420 px JPEG), for a route that answers covers. Never one pixel:
 *  that is the server saying « being fetched », and Cover.svelte asks again. */
export const COVER_JPG = readFileSync(new URL("../../tests/assets/cover.jpg", import.meta.url));

/** An init script: a link nobody may measure (« économie de données », as on a
 *  phone). Loopback is measured fast enough for the archived FLAC otherwise. */
export const dataSaver = () =>
  Object.defineProperty(navigator, "connection", { configurable: true, value: { saveData: true, addEventListener() {} } });

export async function loadPlaywright() {
  for (const spec of ["playwright", "playwright-core"]) {
    try {
      return await import(spec);
    } catch {
      /* try the next */
    }
  }
  const root = execSync("npm root -g", { stdio: ["ignore", "pipe", "ignore"] }).toString().trim();
  for (const name of ["playwright", "playwright-core"]) {
    const p = join(root, name, "index.mjs");
    if (existsSync(p)) return import(pathToFileURL(p).href);
  }
  throw new Error("Playwright is not installed (npm i -g playwright).");
}

/**
 * tools/perf_api.py --serve: 8 000 tracks, a 4 000-track playlist, Deezer off,
 * against the BUILT SPA (npm run build first). Login: bench / Bench1.
 * Resolves { base, ids, stop }.
 */
export async function startServer(extra = []) {
  const repo = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
  const py =
    process.env.PYTHON || (existsSync(join(repo, ".venv/bin/python")) ? join(repo, ".venv/bin/python") : "python3");
  // DIST=/path/to/dist serves a build made elsewhere (`vite build --outDir …`),
  // so a bench never has to replace neezer/webui/dist another agent is using.
  const dist = process.env.DIST ? ["--dist", resolve(process.env.DIST)] : [];
  const srv = spawn(py, [join(repo, "tools/perf_api.py"), "--runs", "1", "--serve", ...dist, ...extra], {
    stdio: ["pipe", "pipe", "pipe"],
  });
  // The server's last words, kept (bounded) for the one case they matter: it
  // died before READY, and « server exited » alone named no cause (run
  // 50860705963). Drained always, so a chatty server never blocks on a full pipe.
  let said = "";
  srv.stderr.on("data", (d) => {
    said = (said + d).slice(-4000);
  });
  const ready = await new Promise((res, rej) => {
    let buf = "";
    srv.stdout.on("data", (d) => {
      buf += d;
      const m = buf.match(/READY (\d+) (.*)\n/);
      if (m) res({ port: +m[1], ids: JSON.parse(m[2]) });
    });
    srv.on("exit", (code, signal) =>
      rej(new Error(`server exited (${signal || code}) before READY:\n${said.trim() || "(nothing on stderr)"}`))
    );
  });
  // `stop` is fire-and-forget (a `process.on("exit")` handler cannot await) and
  // a promise at the same time, for the callers that want to see the server go.
  // A bench most often FAILS by a rejected top-level await, which skips its last
  // line (`stop()`): the exit handler still sends the SIGTERM (synchronous), so
  // the server removes its library instead of orphaning it in /tmp (RAM).
  process.on("exit", () => {
    stopServer(srv);
  });
  return { base: `http://127.0.0.1:${ready.port}`, ids: ready.ids, stop: () => stopServer(srv) };
}

/** How long a bench server gets between SIGTERM and SIGKILL. */
const STOP_GRACE_MS = 15000;

// Route matchers for the benches. Playwright hands a matcher the request's `URL`, and these
// decide on the HOST or the PATH — never on the whole URL string, where `?next=api.deezer.com`
// would match Deezer's name by accident (CodeQL js/regex/missing-regexp-anchor).

/** Deezer's API. */
export const deezerApi = (u) => u.hostname === "api.deezer.com";

/** Deezer's image CDN (`e-cdns-images.dzcdn.net` and its siblings). */
export const dzcdn = (u) => u.hostname === "dzcdn.net" || u.hostname.endsWith(".dzcdn.net");

/** Every Deezer host a bench keeps the app away from. */
export const deezerHost = (u) => deezerApi(u) || dzcdn(u);

/** A path on the app's own server: `pathOn("/api/stream/")`. */
export const pathOn = (prefix) => (u) => u.pathname.startsWith(prefix);

/** A notice on every page of `ctx`: the server says the Deezer account is lost.
 *  Asked for real, the bench server's answer is the NETWORK's: a refused account
 *  on a CI runner, a request that hangs in a sandbox (no notice for 30 s). */
export const raiseNotice = (ctx) =>
  ctx.route(pathOn("/api/deezer/status"), (r) =>
    r.fulfill({ json: { ok: false, reason: "expired", message: "Le compte Deezer n'est plus accessible.", admin: true } })
  );

/**
 * Stop a bench server the way `tools/perf_api.py` expects: SIGTERM first — it
 * removes its 5 MB to 2.3 GB library on SIGTERM, and `/tmp` is RAM — with
 * SIGKILL only as the last resort, which leaves the directory for the next
 * launch's sweep. Safe to call twice, and from `process.on("exit")`.
 * Returns a promise that resolves true once the child is gone.
 */
export function stopServer(srv) {
  if (srv.exitCode !== null || srv.signalCode !== null) return Promise.resolve(true);
  srv.kill("SIGTERM");
  return new Promise((res) => {
    const timer = setTimeout(() => {
      if (srv.exitCode === null && srv.signalCode === null) srv.kill("SIGKILL");
      res(srv.exitCode !== null || srv.signalCode !== null);
    }, STOP_GRACE_MS);
    timer.unref();
    srv.once("exit", () => {
      clearTimeout(timer);
      res(true);
    });
  });
}

/** Silence as a WAV (8 kHz, 8-bit, mono) — the tracks in that library have no audio. */
export function silence(seconds = 60) {
  const rate = 8000;
  const n = rate * seconds;
  const h = Buffer.alloc(44);
  h.write("RIFF", 0);
  h.writeUInt32LE(36 + n, 4);
  h.write("WAVEfmt ", 8);
  h.writeUInt32LE(16, 16);
  h.writeUInt16LE(1, 20);
  h.writeUInt16LE(1, 22);
  h.writeUInt32LE(rate, 24);
  h.writeUInt32LE(rate, 28);
  h.writeUInt16LE(1, 32);
  h.writeUInt16LE(8, 34);
  h.write("data", 36);
  h.writeUInt32LE(n, 40);
  return Buffer.concat([h, Buffer.alloc(n, 128)]);
}

/**
 * Sign the page in as the bench account. A refused login THROWS: a bench that
 * carried on anonymous would pass every « nothing happened » check on the
 * login screen.
 */
export async function login(page, base) {
  watchRequests(page);
  await page.goto(base + "/app/");
  const got = await page.evaluate(async () => {
    const r = await fetch("/api/login", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ username: "bench", password: "Bench1" }),
    });
    if (!r.ok) return { status: r.status, uid: null };
    const me = await fetch("/api/me").then((x) => x.json());
    if (me?.user?.id) sessionStorage.setItem("__uid", String(me.user.id));
    return { status: r.status, uid: me?.user?.id ?? null };
  });
  if (!got || got.status < 200 || got.status >= 300 || got.uid == null) {
    throw new Error(`login refused by ${base}: status ${got?.status}, account id ${got?.uid}`);
  }
}

/** Page script (ctx.addInitScript, BEFORE the injection one): personal values
 *  live under the account's id, not a name (lib/account.js). login() leaves
 *  that id in sessionStorage, so an injected queue lands where the app reads
 *  it, whatever account the bench runs as. */
export function installSessionPrefix() {
  const uid = sessionStorage.getItem("__uid");
  window.__nsPkey = (k) => `neezer:${location.origin}/${uid ? "id:" + uid : "bench"}:${k}`;
}

/**
 * Press an action of a page's action row (components/CollectionActions.svelte)
 * by its LABEL: it stands in the row on a desktop, behind « … » on a phone.
 */
export async function pressAction(page, label) {
  await page.locator("main .actions .btn-primary").first().waitFor({ timeout: 30000 });
  const inRow = page.locator("main .actions button:visible", { hasText: label }).first();
  if (await inRow.count()) return inRow.click();
  await page.locator("main .actions .more").first().click();
  await page.getByRole("menuitem", { name: label, exact: true }).click();
}

/** Page → the requests the screen still waits for (audio, covers and the
 *  background lane are not the screen's). */
const flying = new WeakMap();
export function watchRequests(page) {
  if (flying.has(page)) return;
  const open = new Set();
  flying.set(page, open);
  let leaving = false;
  page.on("request", (r) => {
    if (r.isNavigationRequest() && r.frame() === page.mainFrame()) leaving = true;
    // The API's answers and the code of a screen; not the audio, not a cover
    // (it fills its own box, and one refused by the CSP never ends), not the
    // `.wasm` (Chromium never says that a streamed one is over).
    const path = new URL(r.url()).pathname;
    const api = path.startsWith("/api/") && !/^\/api\/(stream|cover)\//.test(path) && r.resourceType() !== "eventsource";
    if (r.headers()["x-ns-background"] || !(api || r.resourceType() === "script")) return;
    open.add(r);
  });
  // A new document is there: what the last one still waited for never ends. (A
  // change of hash is « navigated » too, with no request of its own.)
  page.on("framenavigated", (f) => {
    if (leaving && f === page.mainFrame()) {
      open.clear();
      leaving = false;
    }
  });
  const over = (r) => open.delete(r);
  page.on("requestfinished", over);
  page.on("requestfailed", over);
}

/**
 * Wait until the screen is at REST: no request of its own is under way (`login`
 * starts counting them), no transition or animation with an end is running (a
 * spinner has none), and nothing was added, removed or re-classed for `quiet` ms
 * AND `frames` painted frames. A cover is left out: it fills its own box, and a
 * bench that refuses Deezer's CDN has them retried for minutes. A fixed wait is too long on a quick machine and too short on a loaded
 * one; this one follows the page. Wait for the thing itself first (a selector):
 * what has not begun cannot be waited for here. After `cap` ms it says what
 * was still moving and goes on: the check that follows is the judge.
 */
export async function still(page, { quiet = 120, frames = 4, cap = 20000 } = {}) {
  const until = Date.now() + cap;
  const open = flying.get(page) || new Set();
  let moving;
  do {
    while (open.size && Date.now() < until) await new Promise((r) => setTimeout(r, 20));
    moving = await rest(page, { quiet, frames, cap: Math.max(1, until - Date.now()) });
  } while (open.size && Date.now() < until);
  if (open.size) moving = [...open].map((r) => `${r.resourceType()} ${r.url().slice(-80)}`).join(", ");
  if (moving) console.log(`note: not at rest after ${cap / 1000} s: ${moving}`);
}

const rest = (page, args) =>
  page.evaluate(
    ({ quiet, frames, cap }) =>
      new Promise((done) => {
        let since = performance.now();
        let kept = 0;
        let touched = "";
        const changed = () => {
          since = performance.now();
          kept = 0;
        };
        const seen = new MutationObserver((all) => {
          const m = all.find((x) => !x.target.closest?.(".cover"));
          if (!m) return;
          touched = `${m.type} of ${m.target.nodeName} ${m.target.className?.baseVal ?? m.target.className ?? ""}`;
          changed();
        });
        seen.observe(document, { subtree: true, childList: true, attributes: true, attributeFilter: ["class", "hidden", "open"] });
        const busy = () => {
          const a = document.getAnimations().find((x) => x.playState === "running" && Number.isFinite(x.effect?.getComputedTiming().endTime));
          if (a) return `an animation of ${a.effect.target?.className || a.effect.target?.tagName}`;
          return "";
        };
        const end = (said) => {
          clearTimeout(late);
          seen.disconnect();
          done(said);
        };
        // A page that paints nothing calls no frame: the cap is a timer's.
        const late = setTimeout(() => end(busy() || touched || "no frame was painted"), cap);
        const look = () => {
          const now = performance.now();
          const what = busy();
          if (what) changed();
          else kept++;
          if (kept >= frames && now - since >= quiet) end("");
          else requestAnimationFrame(look);
        };
        requestAnimationFrame(look);
      }),
    args
  );

export function checker() {
  const state = { failed: 0, checked: 0 };
  const check = (ok, what, extra = "") => {
    state.checked++;
    console.log(`${ok ? "ok  " : "FAIL"} ${what}${extra ? "  — " + extra : ""}`);
    if (!ok) state.failed++;
  };
  return { check, state };
}
