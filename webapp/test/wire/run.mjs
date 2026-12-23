#!/usr/bin/env node
// The wire contract's WEB half: what the SPA really sends for each action,
// recorded by the server itself (tools/perf_api.py --request-log, tools/wirelog.py).
//
//   node test/wire/run.mjs              check: every contract still matches the SPA
//   node test/wire/run.mjs --update     (re)record the contracts from the SPA
//   node test/wire/run.mjs --only playlists/create
//   node test/wire/run.mjs --shard 2/4    the 2nd quarter of the actions (CI's matrix)
//   node test/wire/run.mjs --jobs 3       that many actions at once (default 1)
//
// The web app is the reference (the owner's rule): a contract under
// test/wire/contracts/<area>/<action>.json is what the SPA sends for that action,
// and the native core's real-server test asserts the SAME list against the same
// seed (`Bench::assert_wire`). When one side changes, one of the two goes red.
//
// Each action lives in test/wire/actions/<area>.mjs:
//   export const actions = [{ name, web, ignore?, loose?, unordered?, until?, server?, setup?(ctx), run(ctx) }]
// `ctx` is { page, base, ids, fault(rule) }: `fault` arms one test-only failure
// of the server (tools/wirelog.py#Faults), for the contracts of a failed write.
// `web` is the file:line of the SPA entry point the action exercises; `run`
// drives the REAL UI (a click, a typed name), never a hand-made fetch, and
// `setup` brings the page to where the action starts. `loose` names headers
// whose value a contract does not compare (an audio element's `Range`, which a
// browser adds to every media request and a native engine sends only to
// resume): they are dropped from both halves, here and in `Bench::assert_wire`.
// `until(line)` ends the recording at the first line it accepts, left out: for
// an action after which the page starts something else on a timer of its own.
// After `run`, the page is
// let go quiet (`quiet()` below: no request of the page in flight for QUIET_MS)
// and the lines the server logged since the action began are the recording.
//
// Not Playwright's "networkidle": it is a load-state, reached ONCE per
// document, and the SPA navigates by hash — after the first load it resolved
// at once, with the action's requests still flying (measured: it returned in
// under 70 ms while the covers of the edit list were being asked for).
import { mkdtempSync, readFileSync, readdirSync, writeFileSync, mkdirSync, existsSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { loadPlaywright, startServer, login, installSessionPrefix } from "../harness.mjs";
import { counted, contractLine, normalized, unheaded } from "./normalize.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const update = process.argv.includes("--update");
const onlyAt = process.argv.indexOf("--only");
const only = onlyAt > 0 ? process.argv[onlyAt + 1] : null;
// `--shard k/n`: every n-th action from the k-th (1-based), so CI runs the
// contracts as n parallel jobs. Round-robin over the sorted ids, not slices:
// an area's actions (which cost alike) spread over every shard.
const shardAt = process.argv.indexOf("--shard");
const shard = (() => {
  if (shardAt < 0) return null;
  const m = /^(\d+)\/(\d+)$/.exec(process.argv[shardAt + 1] || "");
  const k = m ? Number(m[1]) : 0;
  const n = m ? Number(m[2]) : 0;
  if (!(n >= 1 && k >= 1 && k <= n)) {
    console.error(`--shard wants k/n with 1 <= k <= n, not ${process.argv[shardAt + 1]}`);
    process.exit(2);
  }
  return { k, n };
})();

// `--jobs n`: n actions at once, each with its own server, browser and log, so
// nothing is shared but the CPU. An action is mostly waiting (the warm's gaps,
// then 1.5 s of silence twice).
const jobsAt = process.argv.indexOf("--jobs");
const jobs = jobsAt > 0 ? Number(process.argv[jobsAt + 1]) : 1;
if (!(Number.isInteger(jobs) && jobs >= 1)) {
  console.error(`--jobs wants a whole number from 1, not ${process.argv[jobsAt + 1]}`);
  process.exit(2);
}

// NOTHING LEAVES THE MACHINE. The seed's covers carry made-up hashes, and the
// page asks Deezer's image CDN for them (`hiResCover`, 1000x1000): a request
// this server never sees, whose answer depends on somebody else's. One of them
// hung past QUIET_CAP_MS on CI (job 157884900197) and failed a contract it is
// no part of. An unknown host now fails at once, as the CDN's 404 did. Not
// `page.route`: it would switch the page's HTTP cache off, and with it every
// `If-None-Match` a contract holds.
const LOCAL_ONLY = ["--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost"];

// The SAME seed as the native side's `Bench::start` (nz-core/tests/common/mod.rs):
// the two halves of a contract must see the same library.
export const SEED = ["--tracks", "12", "--playlists", "2", "--favorites", "4", "--big-playlist", "6"];

// No request of the page in flight for this long = the page is quiet. Longer
// than the SPA's own short timers that chain one request to another (the
// cover queue's 1 s re-check, lib/coverqueue.js RECHECK_MS), so what an action
// sets off is in its recording, every run.
const QUIET_MS = 1500;
const QUIET_CAP_MS = 30000;

/** Counts the page's requests in flight; `quiet()` resolves once there has
 *  been none for QUIET_MS (the events are the page's own request events). */
function networkWatch(page) {
  const inflight = new Set();
  let last = Date.now();
  const touch = () => (last = Date.now());
  page.on("request", (r) => {
    // A redirect the page's CSP refuses is failed, but the request it came from is
    // never told finished: the page then « never went quiet » (30 s, then red).
    if (r.redirectedFrom()) inflight.delete(r.redirectedFrom());
    inflight.add(r);
    touch();
  });
  const done = (r) => {
    inflight.delete(r);
    touch();
  };
  page.on("requestfinished", done);
  page.on("requestfailed", done);
  return async function quiet() {
    const start = Date.now();
    while (inflight.size || Date.now() - last < QUIET_MS) {
      if (Date.now() - start > QUIET_CAP_MS) {
        const open = [...inflight].map((r) => `${r.method()} ${new URL(r.url()).pathname}`);
        throw new Error(`the page never went quiet; in flight: ${open.join(", ") || "none"}`);
      }
      await new Promise((r) => setTimeout(r, 50));
    }
  };
}

// The SPA's offline warm (lib/actions.js#warmPlaylists): WARM_START_DELAY
// (10 s) after the list of playlists arrives, it reads each of the first
// WARM_MAX (25) playlists not read yet, one at a time, X-NS-Background. It is
// a timer of its own, unrelated to any action, and it landed in the middle of
// whichever action happened to be running ten seconds after the boot. So each
// action starts once it is OVER — an event per playlist, not a sleep: every
// listed playlist has been answered (by the warm, or by an earlier read of the
// page, which the warm then skips). Once done, it never sends again for the
// same lists (it skips what is less than 24 h old).
//
// Its 10 s of patience are cut to nothing for the boot of a bench: they were half
// of an action's 20 s, 150 times. Only that delay, and only until the warm is over:
// then the page has its own timers back, and a reload by the action keeps them.
const WARM_MAX = 25;
const WARM_START_DELAY = 10000; // lib/actions.js
const hurryWarm = (delay) => {
  if (sessionStorage.getItem("wire-warmed")) return;
  const real = window.setTimeout;
  // Switched off, never put back: another patch may stand over this one
  // (keepToastActions), and restoring the page's own timer took it away too.
  let hurry = true;
  window.setTimeout = (fn, ms, ...rest) => real(fn, hurry && ms === delay ? 0 : ms, ...rest);
  window.__timersBack = () => {
    hurry = false;
    sessionStorage.setItem("wire-warmed", "1");
  };
};
function warmWatch(page) {
  const answered = new Set();
  let ids = null;
  let wake = () => {};
  page.on("response", (r) => {
    if (r.request().method() !== "GET") return;
    const path = new URL(r.url()).pathname;
    answered.add(path);
    if (ids === null && path === "/api/me/playlists" && r.status() === 200) {
      r.json()
        .then((body) => {
          if (ids === null) ids = (body.playlists || []).slice(0, WARM_MAX).map((p) => `/api/playlist/${p.id}`);
          wake();
        })
        .catch(() => {});
    }
    wake();
  });
  return async function warmed(timeout = 60000) {
    const pending = () => ids === null || ids.some((path) => !answered.has(path));
    const timer = setTimeout(() => wake(true), timeout);
    try {
      while (pending()) {
        const timedOut = await new Promise((r) => (wake = r));
        if (timedOut === true && pending()) throw new Error("the SPA's playlist warm never finished");
      }
    } finally {
      clearTimeout(timer);
      wake = () => {};
    }
  };
}

/** No contract holds a picture: the covers are the SCREEN's, sent by a queue of
 *  their own (lib/coverqueue.js) and asked again on a timer (Cover.svelte: 0.5 s,
 *  1 s, 15 s, 60 s) when the seed's made-up ones fail, whatever the page does then.
 *  test/requests counts them. 38 contracts went red for them alone. */
const ART = ["/api/cover/"];

/** The lines in the order of their normalized form (an `unordered` contract). */
function sortedLines(lines) {
  return [...lines].sort((a, b) => (normalized(a) < normalized(b) ? -1 : normalized(a) > normalized(b) ? 1 : 0));
}

function readLog(path) {
  if (!existsSync(path)) return [];
  return readFileSync(path, "utf8")
    .split("\n")
    .filter((line) => line.trim())
    .map((line) => JSON.parse(line));
}

async function loadActions() {
  const dir = join(here, "actions");
  const out = [];
  for (const file of readdirSync(dir).filter((name) => name.endsWith(".mjs")).sort()) {
    const area = file.replace(/\.mjs$/, "");
    const mod = await import(pathToFileURL(join(dir, file)).href);
    for (const action of mod.actions) out.push({ ...action, id: `${area}/${action.name}` });
  }
  const picked = only ? out.filter((action) => action.id === only) : out;
  return shard ? picked.filter((_, i) => i % shard.n === shard.k - 1) : picked;
}

const actions = await loadActions();
if (actions.length === 0) {
  console.error(only ? `no action ${only}` : shard ? `no action in shard ${shard.k}/${shard.n}` : "no action under test/wire/actions");
  process.exit(2);
}

// harness.mjs#startServer adds one `exit` listener per server (its SIGTERM on
// a failed await), and this runs one server per action: past ten actions Node
// warned of a leak that is not one.
process.setMaxListeners(Math.max(10, actions.length + 5));

// An action starts waiting for its answer BEFORE it clicks: when the click never
// lands, that wait fails with nobody listening yet. It is the click's own error,
// with its log, that says why; without this the whole run died there, mute.
process.on("unhandledRejection", (e) => console.log(`  a wait nobody was at yet failed: ${e?.message || e}`));

const { chromium } = await loadPlaywright();
let failed = 0;

/** A toast's « Annuler » stays 6 s (`stores.js#toasts`), less than a loaded
 *  runner takes to go quiet before the click: here it stays until it is used. */
function keepToastActions() {
  const later = window.setTimeout;
  window.setTimeout = (fn, ms, ...rest) => later(fn, ms === 6000 ? 600_000 : ms, ...rest);
}

/** Runs one action; its verdict is printed in one block, whatever runs beside it. */
async function runAction(action) {
  // One server per action: a contract never depends on what another action left.
  const work = mkdtempSync(join(tmpdir(), "nz-wire-"));
  const log = join(work, "wire.jsonl");
  // The test-only failures (tools/wirelog.py#Faults): `ctx.fault(rule)` makes the
  // server fail ONE request the way a contract about a failed write needs.
  const faults = join(work, "faults.json");
  const srv = await startServer([...SEED, "--runs", "0", "--request-log", log, "--fault-file", faults, ...(action.server || [])]);
  const browser = await chromium.launch({ args: LOCAL_ONLY });
  try {
    const context = await browser.newContext({ viewport: { width: 1280, height: 900 } });
    const page = await context.newPage();
    await login(page, srv.base);
    await context.addInitScript(installSessionPrefix);
    await page.addInitScript(hurryWarm, WARM_START_DELAY);
    await context.addInitScript(keepToastActions);
    const warmed = warmWatch(page);
    // The session cookie is set by login()'s fetch: a reload is what makes the
    // SPA start signed in (a hash change alone keeps its sign-in screen).
    // Counted from here: login()'s own fetch (its body never read) would stay
    // "in flight" across the reload for good.
    const quiet = networkWatch(page);
    await page.reload();
    await warmed();
    await page.evaluate(() => window.__timersBack());
    await quiet();
    // The server wrote `[]` there when it started (wirelog.Faults): one read,
    // no existence check first (a check-then-read is a race for nothing).
    const fault = (rule) => {
      const rules = JSON.parse(readFileSync(faults, "utf8") || "[]");
      writeFileSync(faults, JSON.stringify([...rules, rule]));
    };
    const ctx = { page, base: srv.base, ids: srv.ids, fault };
    if (action.setup) await action.setup(ctx);
    await quiet();
    const mark = readLog(log).length;
    await action.run(ctx);
    await quiet();
    const since = readLog(log).slice(mark);
    const end = action.until ? since.findIndex(action.until) : -1;
    const logged = (end < 0 ? since : since.slice(0, end))
      .filter((line) => counted(line, [...ART, ...(action.ignore || [])]))
      .map((line) => unheaded(line, action.loose || []));
    // `unordered`: reads fired in one tick, logged as their answers leave; the
    // contract is their set, kept sorted (Bench::assert_wire sorts the same way).
    const got = action.unordered ? sortedLines(logged) : logged;
    const file = join(here, "contracts", `${action.id}.json`);
    if (update) {
      mkdirSync(dirname(file), { recursive: true });
      const contract = {
        action: action.id,
        web: action.web,
        seed: SEED,
        ignore: action.ignore || [],
        ...(action.loose ? { loose: action.loose } : {}),
        ...(action.unordered ? { unordered: true } : {}),
        requests: got.map(contractLine),
      };
      writeFileSync(file, JSON.stringify(contract, null, 2) + "\n");
      console.log(`rec  ${action.id}: ${got.length} request(s)`);
    } else {
      const contract = JSON.parse(readFileSync(file, "utf8"));
      const want = (contract.unordered ? sortedLines(contract.requests) : contract.requests).map(normalized);
      const have = got.map(normalized);
      const same = want.length === have.length && want.every((line, i) => line === have[i]);
      if (!same) failed++;
      console.log(
        `${same ? "ok  " : "FAIL"} ${action.id}: ${have.length} request(s)` +
          (same ? "" : "\n  want:\n    " + want.join("\n    ") + "\n  have:\n    " + have.join("\n    ")),
      );
    }
  } finally {
    await browser.close();
    await srv.stop();
    rmSync(work, { recursive: true, force: true });
  }
}

// An action that THROWS (a click with no target, a page that never goes quiet)
// fails alone: the others still run, so one run says all there is to fix.
const waiting = [...actions];
await Promise.all(
  Array.from({ length: Math.min(jobs, waiting.length) }, async () => {
    for (let action = waiting.shift(); action; action = waiting.shift()) {
      try {
        await runAction(action);
      } catch (e) {
        failed++;
        console.log(`FAIL ${action.id}: ${e?.stack || e}`);
      }
    }
  }),
);
if (failed) {
  console.log(`\nFAIL: ${failed} contract(s) differ from what the SPA sends, or could not be recorded`);
  process.exit(1);
}
console.log(update ? "\ncontracts recorded" : "\nall contracts match the SPA");
