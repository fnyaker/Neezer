// The comparable form of one logged request (tools/wirelog.py), shared by the
// recorder (run.mjs) and mirrored, rule for rule, by the native side
// (mobile/rust/crates/nz-core/tests/common/mod.rs, `Wire::normalized`,
// `id_shape`). Change one, change both: wire.test.mjs pins the shared cases.

/** A public link's capability (`playlist_share.py#_TOKEN_RE`: the share id, a
 *  dot, its 24-character MAC): minted per run, and never written to a contract
 *  as it is (`contractLine`). */
const TOKEN = /^[A-Za-z0-9_-]{16,24}\.[A-Za-z0-9_-]{24}$/;

/** `{id}` for an id, `{token}` for a link's capability, the text otherwise. A UUID or a long hex is an id
 *  anywhere; a number only in the PATH (`/api/album/1234`): in
 *  the query a number is a limit, an offset or a position, and two clients
 *  that page differently must not compare equal. */
export function idShape(part, inPath = true) {
  const s = String(part);
  if (TOKEN.test(s)) return "{token}";
  const hex = s.length >= 16 && /^[0-9a-fA-F-]+$/.test(s) && /[0-9]/.test(s);
  const number = inPath && /^[0-9]+$/.test(s);
  return hex || number ? "{id}" : s;
}

/** Only what a client asks of the API counts: the SPA's own files do not. */
export function counted(line, ignore = []) {
  const p = tokenShaped(line.p || "");
  // « Appareils »: the page says it is here at the pace the SERVER sets, whatever
  // the person does meanwhile. Its own counts are test/remote-here.test.mjs's.
  if (p === "/api/remote/here") return false;
  const shaped = idShaped(p);
  return (p.startsWith("/api/") || p.startsWith("/rest/")) && !ignore.some((rule) => ignored(rule, p, shaped));
}

/** The path with every id as `{id}` too (`idShape`, in the path). */
export function idShaped(p) {
  return p
    .split("/")
    .map((part) => idShape(part, true))
    .join("/");
}

/** One `ignore` rule: a prefix of the path as logged (`/api/cover/`), or of the
 *  path with its ids shaped (`/api/party/{id}/clock`: a party minted per run);
 *  a rule ending in `$` is ONE exact path (`/api/party/{id}$`: a guest's poll,
 *  not its `/join` beneath it). Mirrored by `Bench::assert_wire`. */
function ignored(rule, p, shaped) {
  if (rule.endsWith("$")) {
    const exact = rule.slice(0, -1);
    return p === exact || shaped === exact;
  }
  return p.startsWith(rule) || shaped.startsWith(rule);
}

/** The path with each capability as `{token}`: what a contract stores, and what
 *  an `ignore` prefix is matched against (`/api/shared/playlist/{token}/cover/`). */
export function tokenShaped(p) {
  return p
    .split("/")
    .map((part) => (TOKEN.test(part) ? "{token}" : part))
    .join("/");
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
  const p = tokenShaped(line.p || "");
  const out = { m: line.m, p, q: line.q || {}, b: line.b ?? null, h: line.h || {} };
  return out;
}

/** The line without the headers a contract leaves loose (`loose` in an action):
 *  their value is the client's transport, not the action. */
export function unheaded(line, loose = []) {
  if (!loose.length || !line.h) return line;
  const h = Object.fromEntries(Object.entries(line.h).filter(([key]) => !loose.includes(key)));
  return { ...line, h };
}
