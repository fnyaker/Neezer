// The wire contract's normalisation (test/wire/normalize.mjs) and its native
// mirror (nz-core/tests/common/mod.rs, `Wire::normalized`, `id_shape`) must
// agree to the character: the same table is pinned on the Rust side by
// `wire_normalisation_matches_the_web` (nz-core/tests/wire_shape.rs).

import test from "node:test";
import assert from "node:assert/strict";

const { idShape, counted, normalized, contractLine, unheaded } = await import("./wire/normalize.mjs");

export const SHAPES = [
  ["0b3f0c1e-5a7d-4c2b-9d61-1f2e3a4b5c6d", "{id}"],
  ["5d41402abc4b2a76b9719d911017c592", "{id}"],
  ["123", "{id}"],
  ["4", "{id}"],
  ["playlists", "playlists"],
  ["deadbeefdeadbeef", "deadbeefdeadbeef"],
  ["", ""],
  // A public link's capability (playlist_share.py#_TOKEN_RE): minted per run.
  ["BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk", "{token}"],
  ["BJCLrwAFYqQGqHgK.short", "BJCLrwAFYqQGqHgK.short"],
  ["tone.flac", "tone.flac"],
];

// In the query, a number is a limit or an offset: compared as itself.
export const QUERY_SHAPES = [
  ["100", "100"],
  ["0b3f0c1e-5a7d-4c2b-9d61-1f2e3a4b5c6d", "{id}"],
];

test("an id is compared by its shape, a word by itself", () => {
  for (const [input, shape] of SHAPES) assert.equal(idShape(input), shape, input);
  for (const [input, shape] of QUERY_SHAPES) assert.equal(idShape(input, false), shape, input);
});

test("only API requests count, minus the contract's ignored prefixes", () => {
  assert.equal(counted({ p: "/api/me" }), true);
  assert.equal(counted({ p: "/rest/ping.view" }), true);
  assert.equal(counted({ p: "/app/assets/index.js" }), false);
  assert.equal(counted({ p: "/api/deezer/health" }, ["/api/deezer/health"]), false);
  // An ignored prefix names a capability by its shape.
  const cover = "/api/shared/playlist/BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk/cover/3000000";
  assert.equal(counted({ p: cover }, ["/api/shared/playlist/{token}/cover/"]), false);
  assert.equal(counted({ p: cover.replace("/cover/", "/stream/") }, ["/api/shared/playlist/{token}/cover/"]), true);
  // A rule names an id by its shape too, and `$` holds it to one exact path.
  const party = "/api/party/00000000000000000000000000000001";
  assert.equal(counted({ p: `${party}/clock` }, ["/api/party/{id}/clock"]), false);
  assert.equal(counted({ p: party }, ["/api/party/{id}$"]), false);
  assert.equal(counted({ p: `${party}/join` }, ["/api/party/{id}$"]), true);
  assert.equal(counted({ p: `${party}/join` }, ["/api/party/{id}/clock"]), true);
});

test("a contract never stores a capability, and a loose header is dropped", () => {
  const line = { m: "GET", p: "/api/shared/playlist/BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk/stream/3000000", h: { Range: "bytes=0-" } };
  assert.equal(contractLine(line).p, "/api/shared/playlist/{token}/stream/3000000");
  assert.deepEqual(unheaded(line, ["Range"]).h, {});
  assert.deepEqual(unheaded(line).h, { Range: "bytes=0-" });
});

test("one line prints exactly as the native assertion prints it", () => {
  const line = {
    m: "POST",
    p: "/api/playlists/0b3f0c1e-5a7d-4c2b-9d61-1f2e3a4b5c6d/tracks",
    q: { limit: ["50"], offset: ["100"] },
    b: ["ids", "position"],
    h: { Priority: "u=1", "X-NS-Background": "1" },
    s: 200,
  };
  assert.equal(
    normalized(line),
    'POST /api/playlists/{id}/tracks?limit=50&offset=100 body=["ids","position"] headers={"Priority":"u=1","X-NS-Background":"1"}',
  );
  assert.equal(normalized({ m: "GET", p: "/api/me" }), "GET /api/me? body=null headers={}");
});
