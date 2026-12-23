#!/usr/bin/env node
// Runs the browser benches of a CI job (webapp.yaml), or the ones named:
//
//   npm run build && node test/benches.mjs screens    a CI job's list
//   node test/benches.mjs audio
//   node test/benches.mjs queue menu --lanes 1        some of them, one by one
//   node test/benches.mjs --list
//
// Every bench is its own process with its own server on a free port and its own
// browser, so those that count (requests, elements, positions, colours) run
// LANES at a time. The ones marked `alone` measure TIME (audio samples, blur,
// finger speed): they run after the others, one by one, with the machine to
// themselves. All of them run whatever fails: one run says all there is to fix.
import { spawn } from "node:child_process";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));

// `s`: seconds on a CI runner (median of 8 runs, 2026-12-22), only to start the
// longest first. A wrong number costs a few seconds, never a check.
const BENCHES = {
  // The contextual menu on every surface (title, album, playlist, artist, show,
  // episode, history, queue), desktop and phone: its items, the keyboard, the
  // focus given back, and 0 request to open it. It was red for weeks (5 checks,
  // 2026-12-21) because nothing in CI ran it.
  menu: { group: "screens", s: 118 },
  // Answers held until the person has moved on (another sheet, queue, show,
  // page, account): 39 of its 58 checks were red on the build of 2026-12-21.
  late: { group: "screens", s: 102 },
  // The screens held to one another: the first title above the mini player at
  // 360x740, one-line actions, one title scale, one card, Retour in the top
  // bar, contrasts, no layout shift in Réglages (57 red on 2026-12-22's master).
  layout: { group: "screens", s: 84 },
  // The shell as a person meets it (web audit 2026-12): toasts leaving at their
  // own size, header bands on the three themes, an unknown address, a menu at
  // the bottom edge, a screen recovering after a cut, the frame painted before
  // the bundle, an empty phone player, a long press on an iPhone.
  shell: { group: "screens", s: 51 },
  // Escape under a finger, reorder, far end, clear.
  queue: { group: "screens", s: 36, args: ["--phone"] },
  // The anonymous players of a shared link, with real audio: 0 audio byte
  // before play, the loudness level heard at « Élevée », the volume, a tagged
  // MP3 320 download, Opus (and the archived file for a browser without Opus),
  // phone and desktop layouts.
  sharedplaylist: { group: "screens", s: 33 },
  share: { group: "screens", s: 26 },
  // Remote control between two browsers: « Suivant », reorder and « Vider » from
  // the controller were never sent (5/34 red on master, audit 2026-12).
  remote: { group: "screens", s: 30 },
  // The genre tree at 1280, 412 and 360 px. A notice hung under the top bar hid
  // the page's tabs on a narrow phone for as long as it stayed (the click on
  // « Arbre » timed out, 2026-12-22): it covers no control now.
  genretree: { group: "screens", s: 30 },
  // Left edges, a leaving notice, the light theme's job cards: 8 of its checks
  // were red on the build of 2026-12-22.
  align: { group: "screens", s: 26 },
  // The full-screen player always opens again: an exception while it is built
  // left the bar's tap dead (12 of those 16 checks were red on the build
  // of 2026-12-22), then a seeded walk over the app.
  door: { group: "screens", s: 120 },
  // Every action and chip on a 412 px screen.
  import: { group: "screens", s: 24, args: ["--phone"] },
  // The one glass ladder on the painted pixels: contrast of the smallest line on
  // every surface, one blur at a time, none in eco, three themes, desktop and
  // phone. Nothing ran it, and two texts had gone under 4.5:1 unseen (1.32:1 in
  // the queue's head).
  glass: { group: "screens", s: 328, alone: true },
  // Real touch events at a real cadence: the sheet, the cover strip, a row's
  // « lire ensuite », the recap deck.
  swipe: { group: "screens", s: 41, alone: true },

  // The crossfade was inert in the Flow: a tap during the head handover
  // duplicated an element in the pool, the screen named the wrong title (83/185
  // samples) and « Suivant » was heard after 3.15-6.55 s.
  flowfade: { group: "audio", s: 451, alone: true },
  // What is HEARD at a pause and at a change of title, measured on the graph's
  // output: a softened pause/play is a ramp, a skip in the middle of a fade
  // never steps a title's gain, a burst of « Suivant » fetches and plays only
  // the last one (6/25 red on master, 2026-12-13).
  gainramp: { group: "audio", s: 78, alone: true },
  // The collapsed player card on a 390 px touch phone, real CDP touches: a tap
  // (the artist's name included) or a swipe up opens the full player, left =
  // next, right = the title before; play/pause stays a tap (5/16 red on the old
  // card).
  mini: { group: "audio", s: 40, alone: true },
  // The sleep timer on the audio elements the browser really plays. Its « À la
  // fin du titre » check was red on master and no job ran it: the transport
  // effect restarted the finished track and the next one played.
  player: { group: "audio", s: 26, alone: true },
  // One tap on « Suivant » in the Flow skipped two titles (the Flow's own
  // end-of-queue request and the player's continuation both moved the queue),
  // and nothing followed the playing title for most of each track.
  flow: { group: "audio", s: 26, alone: true },
};

// Longer than any bench on a runner; a hung one says what it printed.
const TIMEOUT_MS = 12 * 60 * 1000;

const args = process.argv.slice(2);
const lanesAt = args.indexOf("--lanes");
const lanes = lanesAt >= 0 ? Number(args.splice(lanesAt, 2)[1]) : 2;
if (args[0] === "--list") {
  for (const [name, b] of Object.entries(BENCHES)) console.log(`${b.group.padEnd(8)} ${name}${b.alone ? " (alone)" : ""}`);
  process.exit(0);
}
const groups = new Set(Object.values(BENCHES).map((b) => b.group));
const unknown = args.filter((a) => !groups.has(a) && !BENCHES[a]);
const picked = Object.entries(BENCHES).filter(([name, b]) => args.includes(name) || args.includes(b.group));
if (unknown.length || !picked.length || !(Number.isInteger(lanes) && lanes >= 1)) {
  console.error(`usage: node test/benches.mjs <${[...groups].join("|")}|bench…> [--lanes n]`);
  if (unknown.length) console.error(`unknown: ${unknown.join(", ")}`);
  process.exit(2);
}

const running = new Set();
process.on("exit", () => running.forEach((p) => p.kill("SIGTERM")));
for (const signal of ["SIGINT", "SIGTERM"]) process.on(signal, () => process.exit(1));

const red = [];
function run([name, bench]) {
  const started = Date.now();
  return new Promise((done) => {
    const child = spawn(process.execPath, [join(here, name, "run.mjs"), ...(bench.args || [])], {
      cwd: dirname(here),
      stdio: ["ignore", "pipe", "pipe"],
    });
    running.add(child);
    const said = [];
    child.stdout.on("data", (d) => said.push(d));
    child.stderr.on("data", (d) => said.push(d));
    let late = false;
    const timer = setTimeout(() => {
      late = true;
      child.kill("SIGTERM");
    }, TIMEOUT_MS);
    child.on("close", (code, signal) => {
      clearTimeout(timer);
      running.delete(child);
      const ok = code === 0;
      const text = Buffer.concat(said).toString();
      const verdict = `${ok ? "ok  " : "FAIL"} ${name} (${((Date.now() - started) / 1000).toFixed(0)} s${late ? ", timed out" : signal ? `, ${signal}` : ""})`;
      if (ok && process.env.CI) console.log(`::group::${verdict}\n${text}\n::endgroup::`);
      else console.log(`\n──── ${verdict}\n${text}`);
      if (!ok) {
        // The lines that matter, next to one another at the end of the log too.
        red.push([name, text.split("\n").filter((l) => l.startsWith("FAIL")), text.trimEnd().split("\n").slice(-6)]);
      }
      done();
    });
  });
}

const start = Date.now();
const longestFirst = picked.sort((a, b) => b[1].s - a[1].s);
const together = longestFirst.filter(([, b]) => !b.alone);
await Promise.all(
  Array.from({ length: lanes }, async () => {
    for (let next = together.shift(); next; next = together.shift()) await run(next);
  }),
);
for (const one of longestFirst.filter(([, b]) => b.alone)) await run(one);

console.log(`\n${picked.length} benches in ${((Date.now() - start) / 1000).toFixed(0)} s, ${red.length} red`);
for (const [name, fails, tail] of red) console.log(`FAIL ${name}\n  ${(fails.length ? fails : tail).join("\n  ")}`);
process.exit(red.length ? 1 : 0);
