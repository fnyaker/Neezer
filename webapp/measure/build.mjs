#!/usr/bin/env node
// Build the whole-track measures (webapp/measure) into src/lib/measure/measure.wasm,
// which the client-PC analysis loads (lib/analysis/client.js, measure.js, embed.js;
// docs/agents/analysis-genre.md, "Analysis on the client PC"). Unlike the other wasm
// binaries it is NOT committed (gitignored): CI (webapp.yaml) and the Dockerfile build it
// from this crate, so a local SPA build needs `npm run wasm` first. test/measure.test.mjs
// fails if the binary on disk no longer matches the source next to it.
import { execFileSync } from "node:child_process";
import { copyFileSync, mkdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const out = join(here, "../src/lib/measure");
mkdirSync(out, { recursive: true });
execFileSync(
  "cargo",
  ["build", "--release", "--target", "wasm32-unknown-unknown", "--target-dir", join(here, "target")],
  { cwd: here, stdio: "inherit" }
);
copyFileSync(join(here, "target/wasm32-unknown-unknown/release/measure.wasm"), join(out, "measure.wasm"));
console.log("measure: measure.wasm");
