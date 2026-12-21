// The comparable form of one logged request (tools/wirelog.py), shared by the
// recorder (run.mjs) and mirrored, rule for rule, by the native side
// (mobile/rust/crates/nz-core/tests/common/mod.rs, `Wire::normalized`,
// `id_shape`). Change one, change both: wire.test.mjs pins the shared cases.

/** `{id}` for an id, the text otherwise. A UUID or a long hex is an id
 *  anywhere; a number of 3+ digits only in the PATH (`/api/album/1234`): in
 *  the query a number is a limit, an offset or a position, and two clients
 *  that page differently must not compare equal. */
export function idShape(part, inPath = true) {
  const s = String(part);
  const hex = s.length >= 16 && /^[0-9a-fA-F-]+$/.test(s) && /[0-9]/.test(s);
  const number = inPath && s.length >= 3 && /^[0-9]+$/.test(s);
  return hex || number ? "{id}" : s;
}

/** Only what a client asks of the API counts: the SPA's own files do not. */
export function counted(line, ignore = []) {
  const p = line.p || "";
  return (p.startsWith("/api/") || p.startsWith("/rest/")) && !ignore.some((prefix) => p.startsWith(prefix));
}

/** One line, as the native assertion prints it (the status is the server's, left out). */
export function normalized(line) {
  const query = Object.keys(line.q || {})
    .sort()
    .map((key) => `${key}=${line.q[key].map((value) => idShape(value, false)).join(",")}`)
    .join("&");
  const path = (line.p || "").split("/").map((part) => idShape(part, true)).join("/");
  const headers = JSON.stringify(sortKeys(line.h || {}));
  return `${line.m} ${path}?${query} body=${JSON.stringify(line.b ?? null)} headers=${headers}`;
}

function sortKeys(object) {
  return Object.fromEntries(Object.keys(object).sort().map((key) => [key, object[key]]));
}

/** What a contract keeps of a line: no status, nothing else the server chose. */
export function contractLine(line) {
  const out = { m: line.m, p: line.p, q: line.q || {}, b: line.b ?? null, h: line.h || {} };
  return out;
}
