// The benches' route matchers decide on the request's HOST or PATH. A name that appears in a
// query is not that host, and a host whose letters merely end with a name is not that host
// either: a bench that matched on the whole URL string could intercept (or block) a request it
// never meant (CodeQL js/regex/missing-regexp-anchor).
import test from "node:test";
import assert from "node:assert/strict";
import { join } from "node:path";
import { checker, deezerApi, dzcdn, deezerHost, pathOn } from "./harness.mjs";

const u = (s) => new URL(s);

test("Deezer's hosts are matched by name", () => {
  assert.ok(deezerApi(u("https://api.deezer.com/album/1")));
  assert.ok(dzcdn(u("https://e-cdns-images.dzcdn.net/images/cover/x/1000x1000.jpg")));
  assert.ok(dzcdn(u("https://dzcdn.net/x")));
  assert.ok(deezerHost(u("https://api.deezer.com/x")));
  assert.ok(deezerHost(u("https://cdns-images.dzcdn.net/x")));
});

test("a URL whose query names Deezer is not Deezer", () => {
  assert.equal(deezerHost(u("http://127.0.0.1:5000/app/?next=api.deezer.com")), false);
  assert.equal(dzcdn(u("http://127.0.0.1:5000/app/?cover=e-cdns-images.dzcdn.net")), false);
});

test("a host that merely ends with the name's letters is not Deezer", () => {
  assert.equal(dzcdn(u("https://notdzcdn.net/x")), false);
  assert.equal(dzcdn(u("https://dzcdn.net.evil.test/x")), false);
  assert.equal(deezerApi(u("https://api.deezer.com.evil.test/x")), false);
});

test("a path matcher reads the pathname only", () => {
  const stream = pathOn("/api/stream/");
  assert.ok(stream(u("http://127.0.0.1:5000/api/stream/abc")));
  assert.equal(stream(u("http://127.0.0.1:5000/app/?u=/api/stream/")), false);
  assert.equal(stream(u("http://127.0.0.1:5000/api/stream")), false);
});

test("login throws when the account is refused, and passes when it is not", async () => {
  const { login } = await import("./harness.mjs");
  const page = (result) => ({ on: () => {}, goto: async () => {}, evaluate: async () => result });
  await assert.rejects(login(page({ status: 401, uid: null }), "http://x"), /status 401/);
  await assert.rejects(login(page({ status: 200, uid: null }), "http://x"), /account id null/);
  await login(page({ status: 200, uid: 7 }), "http://x");
});

test("a bench that throws does not orphan its server", async () => {
  const { mkdtempSync, writeFileSync, chmodSync, readFileSync, rmSync, existsSync } = await import("node:fs");
  const { tmpdir } = await import("node:os");
  const { spawnSync } = await import("node:child_process");
  const dir = mkdtempSync(join(tmpdir(), "nsharness-"));
  try {
    const pidFile = join(dir, "pid");
    const fake = join(dir, "python");
    // Stands in for tools/perf_api.py: says READY, then lives until it is told to go.
    writeFileSync(fake, `#!/bin/sh\necho $$ > "${pidFile}"\necho 'READY 1 []'\nexec sleep 120\n`);
    chmodSync(fake, 0o755);
    const script = `import { startServer } from ${JSON.stringify(new URL("./harness.mjs", import.meta.url).href)};
      await startServer();
      throw new Error("a step timed out");`;
    const run = spawnSync(process.execPath, ["--input-type=module", "-e", script], {
      env: { ...process.env, PYTHON: fake },
      encoding: "utf8",
    });
    assert.notEqual(run.status, 0, "the bench script failed");
    assert.ok(existsSync(pidFile));
    const pid = Number(readFileSync(pidFile, "utf8"));
    let alive = true;
    for (let i = 0; i < 200 && alive; i++) {
      try {
        process.kill(pid, 0);
        await new Promise((r) => setTimeout(r, 25));
      } catch {
        alive = false;
      }
    }
    if (alive) process.kill(pid, "SIGKILL");
    assert.equal(alive, false, "the server was still running after the bench died");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("checker counts what it checked, so a bench can refuse to pass on nothing", () => {
  const log = console.log;
  console.log = () => {};
  try {
    const { check, state } = checker();
    assert.equal(state.checked, 0);
    check(true, "a");
    check(false, "b");
    assert.deepEqual({ failed: state.failed, checked: state.checked }, { failed: 1, checked: 2 });
  } finally {
    console.log = log;
  }
});
