#!/usr/bin/env node
// The wire contract's WEB half: what the SPA really sends for each action,
// recorded by the server itself (tools/perf_api.py --request-log, tools/wirelog.py).
//
//   node test/wire/run.mjs              check: every contract still matches the SPA
//   node test/wire/run.mjs --update     (re)record the contracts from the SPA
//   node test/wire/run.mjs --only playlists/create
//
// The web app is the reference (the owner's rule): a contract under
// test/wire/contracts/<area>/<action>.json is what the SPA sends for that action,
// and the native core's real-server test asserts the SAME list against the same
// seed (`Bench::assert_wire`). When one side changes, one of the two goes red.
//
// Each action lives in test/wire/actions/<area>.mjs:
//   export const actions = [{ name, web, ignore?, setup?(ctx), run(ctx) }]
// `web` is the file:line of the SPA entry point the action exercises; `run`
// drives the REAL UI (a click, a typed name), never a hand-made fetch, and
// `setup` brings the page to where the action starts. After `run`, the page is
// let go quiet (Playwright's network idle: an event, not a sleep) and the
// lines the server logged since the action began are the recording.
import { mkdtempSync, readFileSync, readdirSync, writeFileSync, mkdirSync, existsSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { loadPlaywright, startServer, login, installSessionPrefix } from "../harness.mjs";
import { counted, contractLine, normalized } from "./normalize.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const update = process.argv.includes("--update");
const onlyAt = process.argv.indexOf("--only");
const only = onlyAt > 0 ? process.argv[onlyAt + 1] : null;

// The SAME seed as the native side's `Bench::start` (nz-core/tests/common/mod.rs):
// the two halves of a contract must see the same library.
export const SEED = ["--tracks", "12", "--playlists", "2", "--favorites", "4", "--big-playlist", "6"];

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
  return only ? out.filter((action) => action.id === only) : out;
}

const actions = await loadActions();
if (actions.length === 0) {
  console.error(only ? `no action ${only}` : "no action under test/wire/actions");
  process.exit(2);
}

const { chromium } = await loadPlaywright();
let failed = 0;
for (const action of actions) {
  // One server per action: a contract never depends on what another action left.
  const work = mkdtempSync(join(tmpdir(), "nz-wire-"));
  const log = join(work, "wire.jsonl");
  const srv = await startServer([...SEED, "--request-log", log, ...(action.server || [])]);
  const browser = await chromium.launch();
  try {
    const context = await browser.newContext({ viewport: { width: 1280, height: 900 } });
    const page = await context.newPage();
    await login(page, srv.base);
    await context.addInitScript(installSessionPrefix);
    // The session cookie is set by login()'s fetch: a reload is what makes the
    // SPA start signed in (a hash change alone keeps its sign-in screen).
    await page.reload();
    const ctx = { page, base: srv.base, ids: srv.ids };
    if (action.setup) await action.setup(ctx);
    await page.waitForLoadState("networkidle");
    const mark = readLog(log).length;
    await action.run(ctx);
    await page.waitForLoadState("networkidle");
    const got = readLog(log)
      .slice(mark)
      .filter((line) => counted(line, action.ignore || []));
    const file = join(here, "contracts", `${action.id}.json`);
    if (update) {
      mkdirSync(dirname(file), { recursive: true });
      const contract = {
        action: action.id,
        web: action.web,
        seed: SEED,
        ignore: action.ignore || [],
        requests: got.map(contractLine),
      };
      writeFileSync(file, JSON.stringify(contract, null, 2) + "\n");
      console.log(`rec  ${action.id}: ${got.length} request(s)`);
    } else {
      const contract = JSON.parse(readFileSync(file, "utf8"));
      const want = contract.requests.map(normalized);
      const have = got.map(normalized);
      const same = want.length === have.length && want.every((line, i) => line === have[i]);
      console.log(`${same ? "ok  " : "FAIL"} ${action.id}: ${have.length} request(s)`);
      if (!same) {
        failed++;
        console.log("  want:\n    " + want.join("\n    ") + "\n  have:\n    " + have.join("\n    "));
      }
    }
  } finally {
    await browser.close();
    await srv.stop();
    rmSync(work, { recursive: true, force: true });
  }
}
if (failed) {
  console.log(`\nFAIL: ${failed} contract(s) differ from what the SPA sends`);
  process.exit(1);
}
console.log(update ? "\ncontracts recorded" : "\nall contracts match the SPA");
