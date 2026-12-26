// Thin wrapper around the Deezer-native /api backend.
// Session-cookie auth, so every request includes credentials.

import { get } from "svelte/store";
import { user } from "./stores.js";
import { online, reportOnline, reportOffline } from "./net.js";
import { isCacheable, cacheGet, cachePut, cacheDelete } from "./apicache.js";
import {
  duringSession,
  leaveAccount,
  onSessionEnd,
  sessionEpoch,
  signOutPending,
  signOutTold,
  signOutUndone,
  signedIn,
  unanswered,
} from "./account.js";
import { REMOTE } from "./remote/mode.js";

const BASE = "/api";

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
// Exponential backoff with jitter, capped — enough to ride out a brief blip
// (lift, tunnel, wifi/cellular handover) without hammering the server.
const backoff = (attempt) =>
  Math.min(400 * 2 ** attempt, 6000) + Math.floor(Math.random() * 250);

// Transient server states worth retrying a GET on (a restart, a cold worker).
const TRANSIENT = new Set([502, 503, 504]);

// Notified when the server itself fails a call (5xx). The Deezer health watcher
// hooks in here to find out that the account credential died at the moment it
// breaks something, rather than at the next scheduled poll. Registered from the
// outside so this module keeps no dependency on it.
let serverErrorHook = null;
// Told when a remote-control session ends under a request (lib/remote/controller.js).
let remoteEndedHook = null;
export function onRemoteEnded(fn) {
  remoteEndedHook = fn;
}
export function remoteEnded(restored) {
  if (remoteEndedHook) remoteEndedHook(restored || null);
}
export function onServerError(fn) {
  serverErrorHook = fn;
}
function reportServerError(status, path) {
  if (!serverErrorHook) return;
  try {
    serverErrorHook(status, path);
  } catch {
    /* a diagnostic hook must never break the request that triggered it */
  }
}

// HOW LONG A REQUEST MAY STAY SILENT. `fetch` has no deadline of its own, and a
// mobile link that accepts the connection and then goes quiet (a lift, a
// tunnel, a captive Wi-Fi) does not reject for minutes — while the cached
// copy, the « hors ligne » state and « Réessayer » are all reached only
// through a rejection. So a GET waits for the response HEADERS:
//  - GET_PATIENCE_MS when this device holds a copy of the answer: the copy is
//    then served and the request is left to finish (it refreshes the copy);
//  - GET_DEADLINE_MS otherwise, then it fails like any network failure — once,
//    with no retry into a link that has just proved dead. 30 s is the server's
//    own budget for a Deezer call (deezerpy NET_BUDGET, 20 s) plus a margin, so
//    a cold page that is merely slow is not cut.
// A mutation has NO default deadline (an import, a sync, an upload may be
// long, and aborting one does not undo it); `timeout` (ms, 0 = none) sets one
// per call, which the person's own switches do (SWITCH_MS below). The body is not timed: a big library on a slow link is progress.
export const GET_PATIENCE_MS = 8000;
export const GET_DEADLINE_MS = 30000;
// The few GETs the server answers by doing the work inline: walking the whole
// archive (`/storage`, the cleanup preview) or asking YouTube (yt-dlp).
export const SLOW_GET_MS = 120000;
const SLOW_GET = { timeout: SLOW_GET_MS };
// A heart, a « je n'aime pas », a follow: a switch the person just flipped, not
// a long job. Without a deadline, a tap made in a tunnel stayed drawn for as
// long as the browser held the socket (minutes), and every later tap on the
// same heart queued behind it (writelane.js). It says where it should be
// (`on`), so tapping again after an unknown outcome cannot double anything.
const SWITCH_MS = GET_DEADLINE_MS;

// A JSON document, by its first character: what tells an API answer from the
// HTML page a captive portal serves with a 200. Cheap on purpose (no parse).
const looksJson = (text) => /^\s*[[{"\-0-9tfn]/.test(text);

// Keep the answer of a request nobody is waiting for any more as the cached
// copy for next time; any response at all proves the server is reachable.
function storeWhenItLands(path, going) {
  const mine = sessionEpoch();
  going
    .then(async (res) => {
      if (mine !== sessionEpoch()) return;
      reportOnline();
      if (!res.ok) {
        if (REFUSED.has(res.status)) cacheDelete(path).catch(() => {});
        return;
      }
      const text = await res.text();
      // Never trade a good copy for a login page.
      if (looksJson(text) && mine === sessionEpoch()) cachePut(path, null, text).catch(() => {});
    })
    .catch(() => {});
}

// THE REQUESTS ON THEIR WAY when the account leaves (lib/account.js#duringSession
// silences their answers). A read is cut at once. A write is given WRITE_GRACE_MS
// to land, under the account that made it, before the server is told of the
// sign-out; then it is cut too. Cutting matters beyond the bytes: any signed
// answer carries that account's cookie, and one landing after the next person's
// sign-in would put them back in the first one's session.
const WRITE_GRACE_MS = 5000;
const flying = new Set(); // { ctl, write: null | promise }
onSessionEnd(() => {
  for (const f of flying) if (!f.write) f.ctl.abort();
});
function track(ctl, going, write) {
  const f = { ctl, write: null };
  const out = () => flying.delete(f);
  const over = going.then(out, out);
  if (write) f.write = over;
  flying.add(f);
}
function sendFiles(path, form) {
  const ctl = new AbortController();
  const going = fetch(BASE + path, { method: "POST", credentials: "include", body: form, signal: ctl.signal });
  track(ctl, going, true);
  return going;
}
async function writesLanded() {
  const writes = [...flying].filter((f) => f.write);
  if (!writes.length) return;
  let timer = null;
  await Promise.race([
    Promise.all(writes.map((f) => f.write)),
    new Promise((resolve) => (timer = setTimeout(resolve, WRITE_GRACE_MS))),
  ]);
  clearTimeout(timer);
  for (const f of writes) if (flying.has(f)) f.ctl.abort();
}

function abortAfter(ms) {
  const ctl = new AbortController();
  const state = { ctl, timedOut: false, timer: null };
  state.timer = setTimeout(() => {
    state.timedOut = true;
    ctl.abort();
  }, ms);
  return state;
}

// Refresh a cached GET in the background (stale-while-revalidate): if it
// succeeds we're back online and the cache gets the fresh copy for next time.
function refreshInBackground(path) {
  const limit = abortAfter(GET_DEADLINE_MS);
  const going = fetch(BASE + path, { credentials: "include", signal: limit.ctl.signal });
  const clear = () => clearTimeout(limit.timer);
  going.then(clear, clear);
  track(limit.ctl, going, false);
  storeWhenItLands(path, going);
}

// SIGNING OUT. The device lets go of the account at once; the server is told as
// soon as it can be (now, when the link is back, at the next launch), because
// only its answer drops the session cookie, which no script can touch. Until
// then NOTHING else goes out on that cookie: `req` settles the sign-out first,
// so the next `/me` cannot sign the person back in, and a sign-in is never
// undone by a sign-out landing after it (the native core drops its cookie jar:
// nz-core `core/session.rs#logout`).
const SIGNOUT_DEADLINE_MS = 15000;
let settling = null;
export function settleSignOut() {
  if (REMOTE || !signOutPending()) return Promise.resolve(true);
  if (!settling)
    settling = (async () => {
      await writesLanded();
      const limit = abortAfter(SIGNOUT_DEADLINE_MS);
      try {
        const res = await fetch(BASE + "/logout", {
          method: "POST",
          credentials: "include",
          headers: { "Content-Type": "application/json" },
          signal: limit.ctl.signal,
        });
        reportOnline();
        if (res.status >= 500) return false;
        signOutTold();
        return true;
      } catch {
        reportOffline();
        return false;
      } finally {
        clearTimeout(limit.timer);
        settling = null;
      }
    })();
  return settling;
}
// Told as soon as the link is back, whatever the screen is doing.
if (!REMOTE) online.subscribe((up) => up && settleSignOut());
export function signOut() {
  leaveAccount();
  user.set(null);
  return settleSignOut();
}
// Who is signed in. Every signed answer renews the session cookie, the app's own
// scripts included: one that was on its way when the sign-out reached the server
// hands the session back. Nobody has signed in since (`opened` would have said
// it), so the account that left is signed out again, never shown.
async function whoAmI() {
  for (let i = 0; i < 3; i++) {
    const r = await req("/me");
    if (REMOTE || r?.remote || !signOutUndone()) return r;
  }
  throw { status: 401, message: "signed out" };
}
// A session just opened (sign-in, invitation): the last sign-out is history.
const opened = (answer) => {
  signedIn();
  return answer;
};

const REFUSED = new Set([401, 403, 404]);
const PATIENCE = Symbol("patience");

// `wasOnline` records whether we believed the network was up when the FIRST
// attempt started, and is threaded through the retries: a blip that began
// online gets the full backoff budget, but a request started while already
// known-offline fails fast (retrying into a dead network just burned ~12s per
// call — one per track change for lyrics, for instance).
//
// Every call belongs to the account that made it: once it has left, nothing is
// sent and nothing settles. What opens a session, or needs none (the pages a
// stranger's link opens), is asked whoever is there.
const NO_SESSION = /^\/(?:login|logout|me|invites\/(?:inspect|redeem)|shared\/[^?]*|remote\/claim)(?:\?|$)/;
function req(path, opts) {
  if (!NO_SESSION.test(path)) return duringSession(() => send(path, opts));
  return send(path, opts);
}

async function send(path, opts = {}, attempt = 0, wasOnline = null, mine = sessionEpoch()) {
  // The account that asked is gone. The boot waits on `/me`: told, not left.
  const over = () => {
    if (mine === sessionEpoch()) return null;
    if (path !== "/me") return unanswered();
    throw { status: 401, message: "signed out" };
  };
  if (path !== "/logout" && signOutPending() && !(await settleSignOut()))
    throw { status: 0, message: "network", offline: true };
  if (mine !== sessionEpoch()) return over();
  if (wasOnline === null) wasOnline = get(online);
  const method = (opts.method || "GET").toUpperCase();
  // Only GETs are safe to auto-retry: replaying a POST/PUT/DELETE could double
  // a mutation. Mutations fail fast and let the optimistic UI roll back.
  const retriable = method === "GET";
  // Content GETs are mirrored to an offline cache so playlists/albums/etc. stay
  // browsable without a network.
  const cacheable = method === "GET" && isCacheable(path);
  // A request nobody is looking at (`X-NS-Background`, the cache warmer): the
  // server may answer « busy » (503) to keep its threads for somebody who is
  // waiting. That is "not now", not a failure: it is neither asked again here
  // nor reported, and its caller comes back later.
  const background = !!(opts.headers && opts.headers["X-NS-Background"] === "1");

  // Known offline: serve the cached copy INSTANTLY (no fetch, no retries — the
  // old path burned ~12s of backoff before even looking at the cache), and
  // revalidate in the background so recovery is picked up without blocking.
  if (cacheable && !get(online)) {
    const cached = await cacheGet(path);
    if (cached != null) {
      refreshInBackground(path);
      return cached;
    }
  }

  const { timeout, signal: outer, ...init } = opts;
  const ms = timeout != null ? Math.max(0, +timeout || 0) : method === "GET" ? GET_DEADLINE_MS : 0;
  const limit = ms ? abortAfter(ms) : null;
  const ctl = limit ? limit.ctl : new AbortController();
  if (outer) {
    if (outer.aborted) ctl.abort();
    else outer.addEventListener("abort", () => ctl.abort(), { once: true });
  }
  let res;
  try {
    const going = fetch(BASE + path, {
      credentials: "include",
      ...init,
      // Spread opts FIRST so its own `headers` (if any) can't clobber the merged
      // header object — then merge, letting a caller override individual headers.
      headers: { "Content-Type": "application/json", ...(opts.headers || {}) },
      signal: ctl.signal,
    });
    track(ctl, going, method !== "GET");
    if (limit) {
      const clear = () => clearTimeout(limit.timer);
      going.then(clear, clear);
    }
    if (limit && cacheable && ms > GET_PATIENCE_MS) {
      let soft = null;
      const first = await Promise.race([
        going,
        new Promise((resolve) => {
          soft = setTimeout(() => resolve(PATIENCE), GET_PATIENCE_MS);
        }),
      ]);
      clearTimeout(soft);
      if (first === PATIENCE) {
        const cached = await cacheGet(path);
        if (mine !== sessionEpoch()) return over();
        if (cached != null) {
          storeWhenItLands(path, going);
          return cached;
        }
        res = await going;
      } else res = first;
    } else res = await going;
  } catch (e) {
    if (mine !== sessionEpoch()) return over();
    const timedOut = !!(limit && limit.timedOut);
    // The caller's own abort is not the network's doing: no « hors ligne ».
    if (outer && outer.aborted && !timedOut) throw e;
    // Network-level failure: offline, DNS, reset, CORS-less abort, or a link
    // that stayed silent past the deadline.
    reportOffline();
    // Serve the last cached copy right away rather than retrying into the void;
    // the next online request refreshes it.
    if (cacheable) {
      const cached = await cacheGet(path);
      if (cached != null) return cached;
    }
    // navigator.onLine === false is definitive (airplane mode): retries are
    // pointless, fail fast so the UI can settle into its offline state.
    const hardOffline = typeof navigator !== "undefined" && navigator.onLine === false;
    // A deadline that ran out already cost the person the whole wait: asking
    // three more times would be two more minutes of the same silence.
    if (retriable && !hardOffline && wasOnline && attempt < 3 && !timedOut && !background) {
      await sleep(backoff(attempt));
      return send(path, opts, attempt + 1, wasOnline, mine);
    }
    throw { status: 0, message: "network", offline: true, ...(timedOut ? { timeout: true } : {}) };
  }

  if (mine !== sessionEpoch()) return over();
  // We reached the server — we're online (a 401/4xx still proves reachability).
  reportOnline();

  if (res.status === 401) {
    if (cacheable) cacheDelete(path).catch(() => {});
    // A remote-control grant that just ended (the owner cut it, it expired) is
    // not a logged-out user: the controller says so and offers the account
    // this browser had before, if the server gave it back.
    let info = null;
    try {
      info = await res.json();
    } catch {
      /* not JSON: an ordinary 401 */
    }
    if (mine !== sessionEpoch()) return over(); // late: it says nothing of who is here now
    if (info && info.error === "remote ended" && remoteEndedHook) {
      remoteEndedHook(info.restored || null);
      throw { status: 401, message: "remote ended", remoteEnded: true };
    }
    user.set(null);
    throw { status: 401, message: "unauthorized" };
  }
  if (!res.ok) {
    if (cacheable && REFUSED.has(res.status)) cacheDelete(path).catch(() => {});
    // A failure the server has already classified as Deezer's (unreachable,
    // or the proxy switched off) is FINAL here. Reaching Deezer again is the
    // server's job — its calls retry within their own budget and its breaker
    // probes Deezer once the cooldown is over — so re-asking would only fetch
    // the same instant refusal three more times, ~3 s of backoff later.
    const code = res.headers.get("X-NS-Error");
    if (code) {
      // The Deezer health watcher still hears of it: it is what raises the
      // "Deezer est injoignable" notice and re-checks when the server says.
      if (res.status >= 500) reportServerError(res.status, path);
      let info = {};
      try {
        info = (await res.json()) || {};
      } catch {
        /* the header says enough */
      }
      throw {
        status: res.status,
        code,
        message: info.error || res.statusText,
        retryIn: info.retry_in || 0,
        body: info,
      };
    }
    if (retriable && TRANSIENT.has(res.status) && attempt < 3 && !background) {
      await sleep(backoff(attempt));
      return send(path, opts, attempt + 1, true, mine); // the server IS reachable
    }
    if (res.status >= 500 && !background) reportServerError(res.status, path);
    // A server that is restarting (its proxy answers for it): the copy this
    // device holds beats an error page (RFC 5861, `stale-if-error`).
    if (cacheable && !background && TRANSIENT.has(res.status)) {
      const cached = await cacheGet(path);
      if (cached != null) return cached;
    }
    let info = null;
    try {
      info = await res.json();
    } catch {
      /* ignore */
    }
    const message = (info && info.error) || res.statusText;
    throw {
      status: res.status,
      message,
      body: info,
      code: info && info.code,
      retryIn: Number((info && info.retry_in) || 0),
    };
  }
  if (res.status === 204) return null;
  // The offline cache stores the response's TEXT (apicache.js#cachePut): a
  // string copy where the parsed object cost a deep clone. Read from a clone
  // of the response, and after the caller has had its data — the parsed copy
  // comes from res.json(), which parses straight from the bytes (measured,
  // text() + JSON.parse on the critical path cost more than it saved).
  const copy = cacheable ? res.clone() : null;
  let data;
  try {
    data = await res.json();
  } catch {
    // A 200 that is not JSON is not this server's answer (a captive portal's
    // page, a proxy's, a body cut mid-way): the copy on the device if there is
    // one, else a network failure the screen can retry — never a SyntaxError,
    // and never that page stored as the copy.
    if (cacheable) {
      const cached = await cacheGet(path);
      if (cached != null) return cached;
    }
    throw { status: 0, message: "network", offline: true, invalid: true };
  }
  if (copy)
    setTimeout(() => {
      copy
        .text()
        .then((text) => mine === sessionEpoch() && cachePut(path, null, text))
        .catch(() => {});
    }, 0);
  return data;
}

const body = (b) => (b === undefined ? undefined : JSON.stringify(b));

const artistRef = (artist) => {
  if (artist && typeof artist === "object")
    return String(artist.deezer_id || artist.id || artist.entity_id || "");
  return artist == null ? "" : String(artist);
};

export function apiError(err) {
  return (err && err.body) || null;
}

// A page only Deezer has, asked while Deezer is out (see `X-NS-Error` above):
// a screen says "Deezer est injoignable" instead of "introuvable".
export const DEEZER_UNREACHABLE = "deezer-unreachable";
export function isDeezerUnreachable(err) {
  return !!err && err.code === DEEZER_UNREACHABLE;
}

// A page only Deezer has, for somebody the server's Deezer account is not lent
// to (plan multi-provider §15): a refusal, not an outage — nothing to retry.
export const DEEZER_DENIED = "deezer-denied";
export function isDeezerDenied(err) {
  return !!err && err.code === DEEZER_DENIED;
}

// Why a request failed, in a few words a person can act on ("Impossible de
// lire vos comptes" alone told nobody whether to wait, sign in or report it).
export function failureCause(err) {
  if (!err) return "";
  if (err.status === 0) return "le serveur ne répond pas (réseau)";
  if (err.status === 401) return "session expirée : reconnecte-toi";
  if (err.status === 403) return "accès refusé";
  const msg = err.message && err.message !== "network" ? ` : ${err.message}` : "";
  if (err.status >= 500) return `erreur du serveur (HTTP ${err.status}${msg})`;
  return err.status ? `HTTP ${err.status}${msg}` : err.message || "";
}

// The last cached copy of a content GET, read straight from disk with no
// network at all. Returns null when there's nothing cached (or the path isn't
// cacheable).
function peek(path) {
  if (!isCacheable(path)) return Promise.resolve(null);
  return duringSession(() => cacheGet(path).catch(() => null));
}

// Stale-while-revalidate: paint the last-seen copy the instant it comes off
// disk, then again with the fresh one. This is what turns "the favorites show
// up in four seconds on a slow link" into "the favorites are already there and
// quietly correct themselves" — /me/favorites in particular costs the server
// two live Deezer round-trips, which no amount of client tuning can shorten.
//
// `onData(data, stale)` is called at most twice: once with the cached copy (only
// if it lands BEFORE the network does, and only if there is one), then once with
// the network copy. Returns the network promise, so callers still handle errors.
function swr(path, onData) {
  let fresh = false;
  peek(path).then((cached) => {
    if (cached != null && !fresh) onData(cached, true);
  });
  const p = req(path);
  p.then(
    (data) => {
      fresh = true;
      onData(data, false);
    },
    () => {
      fresh = true; // a late cache read must not overwrite an error state
    }
  );
  return p;
}

export const api = {
  peek,
  swr,
  // Raw cached GET, for callers that build their own path (the offline warmer).
  get: (path, opts) => req(path, opts),

  // auth
  login: (username, password) =>
    req("/login", { method: "POST", body: body({ username, password }) }).then(opened),
  logout: () => req("/logout", { method: "POST" }),
  me: whoAmI,

  // who may use which provider (plan multi-provider §15)
  access: () => req("/access"),
  setGrants: (provider, account, feature, subjects) =>
    req("/access/grants", { method: "PUT", body: body({ provider, account, feature, subjects }) }),
  createGroup: (name, members) => req("/groups", { method: "POST", body: body({ name, members }) }),
  updateGroup: (id, changes) =>
    req("/groups/" + encodeURIComponent(id), { method: "PUT", body: body(changes) }),
  deleteGroup: (id) => req("/groups/" + encodeURIComponent(id), { method: "DELETE" }),
  // Each person's own accounts and what they bring into the library (lot P2).
  myAccounts: () => req("/me/accounts"),
  linkDeezer: (arl, mode) => req("/me/accounts/deezer", { method: "POST", body: body({ arl, mode }) }),
  linkSource: (id, secret) =>
    req("/me/accounts/source/" + encodeURIComponent(id), { method: "POST", body: body({ secret }) }),
  unlinkAccount: (id) => req("/me/accounts/" + encodeURIComponent(id), { method: "DELETE" }),
  setAccountAuto: (id, auto) =>
    req("/me/accounts/" + encodeURIComponent(id), { method: "PUT", body: body({ auto }) }),
  setDefaultAccount: (id) => req("/me/accounts/default", { method: "PUT", body: body({ account: id }) }),
  importAccount: (id, kinds) =>
    req("/me/accounts/" + encodeURIComponent(id) + "/import", { method: "POST", body: body(kinds ? { kinds } : {}) }),
  accountLibrary: (id, kind, fresh) =>
    req("/me/accounts/" + encodeURIComponent(id) + "/library/" + kind + (fresh ? "?fresh=1" : "")),
  setAccountItems: (id, kind, refs, on) =>
    req("/me/accounts/" + encodeURIComponent(id) + "/library/" + kind, { method: "PUT", body: body({ refs, on }) }),

  // discovery
  // The Flow's next title(s), chosen now with what the session said
  // (lib/flow.js builds the body).
  // The genres a Flow can be set to, with what the library holds of each.
  flowStyles: () => req("/flow/styles"),
  flowPick: (payload, opts) => req("/flow/next", { ...opts, method: "POST", body: body(payload) }),
  // The Flow's starting energy notch (null: "Libre").
  setFlowEnergy: (energy) => req("/discover/prefs", { method: "PUT", body: body({ energy }) }),
  recommend: (level, seed) =>
    req(
      "/recommend?d=" + encodeURIComponent(Number(level).toFixed(2)) +
        (seed ? "&seed=" + encodeURIComponent(seed) : "")
    ),
  discoverPrefs: () => req("/discover/prefs"),
  setDiscoverLevel: (level) =>
    req("/discover/prefs", { method: "PUT", body: body({ level }) }),
  // A person's own listening history: the rows the player already reports
  // (neezer/listening.py), newest first, with a summary of the last 30 days.
  // `summary: false` on a « load more »: the summary does not depend on the
  // cursor and the first page already brought it (four statements saved a page).
  history: ({ before = null, beforeId = null, limit = 50, outcome = null, summary = true } = {}) => {
    const q = new URLSearchParams();
    if (before) q.set("before", before);
    if (beforeId != null) q.set("before_id", String(beforeId));
    q.set("limit", String(limit));
    if (outcome) q.set("outcome", outcome);
    if (!summary) q.set("summary", "0");
    return req("/history?" + q.toString());
  },
  // A person's year in review (neezer/recap.py): the years that hold at least
  // one event, then one bounded year payload. Personal history, so neither call
  // is cacheable offline (lib/apicache.js refuses `/recap*`). The server's ETag
  // makes the second visit a 304.
  recapYears: () => req("/recap/years"),
  recap: (year) => req("/recap/" + encodeURIComponent(Number(year))),
  // Mood mixes built from the measured energy, tempo and spectral colour of
  // the archived library; no provider is asked.
  moods: () => req("/moods"),
  mood: (id, opts) => req("/moods/" + encodeURIComponent(id), opts),
  // « Je n'aime pas cet artiste » / back: named by its Deezer id (digits) or its
  // row. `name` for one the library does not hold, `follow` gives back, on an
  // undo, the follow the dislike ended.
  dislikeArtist: (id, on, extra = {}) =>
    req("/discover/mute", {
      method: on ? "POST" : "DELETE",
      body: body({ ...extra, provider: /^[0-9]+$/.test(String(id)) ? "deezer" : "local", id: String(id) }),
      timeout: SWITCH_MS,
    }),
  releases: () => req("/releases"),
  releasesSeen: () => req("/releases/seen", { method: "POST" }),
  releasesSettings: () => req("/releases/settings"),
  saveReleasesSettings: (values) =>
    req("/releases/settings", { method: "PUT", body: body(values) }),
  releasesCheck: () => req("/releases/check", { method: "POST" }),
  // `lead: false`: the caller asks the main source itself (lib/sourcesearch.js),
  // so the library's answer does not wait for it. `wait` (ms): how long it may
  // wait for the source it does carry; past it the library comes alone, with
  // `pending: true`, and the same search without `wait` is the whole answer.
  search: (q, { lead = true, wait = null } = {}) =>
    req("/search?q=" + encodeURIComponent(q) + (lead ? "" : "&lead=0") + (wait == null ? "" : "&wait=" + wait)),
  // One source's own hits; `wide`: everything it has, not only its songs.
  sourceSearch: (id, q, { wide = false } = {}) =>
    req("/search/source/" + encodeURIComponent(id) + "?q=" + encodeURIComponent(q) + (wide ? "&wide=1" : ""), SLOW_GET),

  // entities
  artist: (id) => req("/artist/" + id),
  artistTracks: (id) => req("/artist/" + id + "/tracks"),
  discography: (id) => req("/artist/" + id + "/discography"),
  // The part of a library page that only Deezer has, asked once the page is shown.
  artistOnDeezer: (id) => req("/artist/" + id + "/on-deezer"),
  albumOnDeezer: (id) => req("/album/" + id + "/on-deezer"),
  album: (id, opts) => req("/album/" + id, opts),
  playlist: (id, opts) => req("/playlist/" + id, opts),
  lyrics: (id) => req("/lyrics/" + id),
  // The account's equalizer presets (lib/presetaccount.js): a read, or the
  // changes; both answer the whole list.
  soundPresets: () => req("/sound/presets"),
  soundPresetsPut: (rows) => req("/sound/presets", { method: "PUT", body: body({ rows }) }),

  // ReplayGain for volume normalization; backfilled + cached server-side.
  trackGain: (id) => req("/gain/" + id),
  // A whole run of tracks in one call — see lib/gaincache.js.
  trackGains: (ids, { background = false } = {}) =>
    req("/gains", {
      method: "POST",
      body: body({ ids: (ids || []).map(String) }),
      ...(background ? { headers: { "X-NS-Background": "1" } } : {}),
    }),

  // Tempo + style for a whole run of tracks, measured server-side once per
  // file — see neezer/deezer/analysis.py and lib/analysis.js.
  trackAnalyses: (ids) =>
    req("/analyses", { method: "POST", body: body({ ids: (ids || []).map(String) }) }),
  // The same verdict for ONE track, plus `pending` when the server has just put
  // it on its own background queue. Used after a tag, to pick the new verdict up
  // without waiting for the next play.
  trackAnalysis: (id) => req("/analysis/" + encodeURIComponent(id)),

  // (Re)measure the whole library server-side — tempo, style, embeddings — with
  // a chosen parallelism. Admin-only; the studio polls the job.
  analysisBackfill: (force, workers) =>
    req("/analysis/backfill", { method: "POST", body: body({ force, workers }) }),
  analysisBackfillStatus: () => req("/analysis/backfill"),
  // The background explorer: state, and its switches (admin).
  explorer: (settings) =>
    settings ? req("/explorer", { method: "PUT", body: body(settings) }) : req("/explorer"),
  // Analysis on the client PC: what to measure, the measures coming back, who measures.
  analysisTodo: (after, embed) =>
    req("/analysis/todo?limit=20" + (embed ? "&embed=1" : "") + (after ? "&after=" + encodeURIComponent(after) : "")),
  analysisEmbedding: (id, v) =>
    req("/analysis/" + encodeURIComponent(id) + "/embedding", { method: "POST", body: body(v) }),
  analysisMeasures: (id, m) =>
    req("/analysis/" + encodeURIComponent(id) + "/measures", { method: "POST", body: body(m) }),
  analysisWhere: (where) => req("/analysis/where", { method: "PUT", body: body({ where }) }),
  analysisBackfillStop: () => req("/analysis/backfill/stop", { method: "POST" }),
  // What is out of date and at which step (SQL counts), plus the nightly window.
  analysisPlan: () => req("/analysis/plan"),
  analysisSchedule: (settings) =>
    req("/analysis/schedule", { method: "PUT", body: body(settings) }),

  // Where the audio actually starts and stops inside the archived file, for
  // the crossfade's silence trimming. Answers {ready:false} rather than an
  // error when the file isn't archived — see neezer/webui/edges.py.
  audioEdges: (id, db) => req("/audio/edges/" + id + "?db=" + encodeURIComponent(db)),

  // -- the genre studio (admin) ----------------------------------------------
  // Your own genre vocabulary, your labels, and the small head trained from
  // them in the browser. See neezer/webui/genre.py.
  genreStatus: () => req("/genre/status"),
  genreTagCreate: (name, color, archetype) =>
    req("/genre/tags", { method: "POST", body: body({ name, color, archetype }) }),
  genreTagEdit: (id, patch) =>
    req("/genre/tags/" + id, { method: "PATCH", body: body(patch) }),
  genreTagDelete: (id) => req("/genre/tags/" + id, { method: "DELETE" }),
  // (Re)add the engine's own genres as tags — only ever adds what is missing.
  genreDefaults: () => req("/genre/tags/defaults", { method: "POST" }),
  genreLabel: (track, tag) =>
    req("/genre/label", { method: "POST", body: body({ track, tag }) }),
  genreCandidates: (limit = 40, sort = null, last = null) =>
    req(
      "/genre/candidates?limit=" + limit + (sort ? "&sort=" + sort : "") +
        (last ? "&last=" + encodeURIComponent(last) : ""),
    ),
  genreLabelled: () => req("/genre/labelled"),
  // The genre hierarchy (nodes, links, version) and its edits (admin).
  genreTree: () => req("/genre/tree"),
  genreTreeEdge: (child, parent, weight = 1, method = "POST") =>
    req("/genre/tree/edge", { method, body: body({ child, parent, weight }) }),
  genreTreeCut: (child, parent) =>
    req("/genre/tree/edge", { method: "DELETE", body: body({ child, parent }) }),
  genreTreeMove: (child, parent, oldParent = null, weight = 1) =>
    req("/genre/tree/move", { method: "POST", body: body({ child, parent, old_parent: oldParent, weight }) }),
  genreTreeUndo: () => req("/genre/tree/undo", { method: "POST" }),
  genreTreeReset: () => req("/genre/tree/reset", { method: "POST" }),
  // Untagged tracks with a vector, for self-training (lib/genre/core.js `pseudo`).
  genrePool: (limit = 600) => req("/genre/pool?limit=" + limit),
  // One track's tag and the vocabulary ranked for it (the tag sheet).
  genreTrack: (id) => req("/genre/track/" + encodeURIComponent(id)),
  genreEmbeddings: (ids) =>
    req("/genre/embeddings", { method: "POST", body: body({ ids: (ids || []).map(String) }) }),
  genreModel: () => req("/genre/model"),
  genreModelPut: (payload) =>
    req("/genre/model", { method: "PUT", body: body(payload) }),
  genreModelDelete: () => req("/genre/model", { method: "DELETE" }),
  // A model as a file (neezer/webui/genreshare.py): what it would do, then do it.
  genreSharePreview: (file) => req("/genre/share/preview", { method: "POST", body: body(file) }),
  genreShareImport: (file, opts) =>
    req("/genre/share/import", { method: "POST", body: body({ file, ...opts }) }),
  genreShareStatus: () => req("/genre/share/import"),
  // Re-deciding the stored verdicts under the active head (no re-measure).
  genreRelabel: () => req("/genre/relabel"),
  // How a track is built, as the analyser heard it (lib/genre/construction.js).
  analysisLive: (id, summary) =>
    req(`/analysis/${encodeURIComponent(id)}/live`, { method: "POST", body: body(summary), keepalive: true }),
  genreRelabelStart: () => req("/genre/relabel", { method: "POST" }),
  genreConstruction: () => req("/genre/construction"),
  // Well-known recordings per genre, looked up on Deezer (deezer/references.py).
  genreReferenceGenres: () => req("/genre/references"),
  genreReferences: (genre) => req("/genre/references?genre=" + encodeURIComponent(genre)),
  genreReferenceImport: (deezerId, tag) =>
    req("/genre/references/import", { method: "POST", body: body({ deezer_id: deezerId, tag }) }),
  // A whole album / playlist / artist: what tagging it would do, then do it.
  genreBulkPreview: (scope, tag) =>
    req("/genre/bulk/preview", { method: "POST", body: body({ ...scope, tag }) }),
  genreBulk: (tracks, tag) => req("/genre/bulk", { method: "POST", body: body({ tracks, tag }) }),

  // The frozen ONNX extractor: install the operator's own copy of the model
  // from the browser, remove it, or run the built-in sanity check on real
  // tracks. The upload is multipart, so it bypasses the JSON `req` helper.
  genreExtractorUpload: (file) => duringSession(async () => {
    const fd = new FormData();
    fd.append("files", file);
    const res = await sendFiles("/genre/extractor", fd);
    const data = await res.json().catch(() => ({}));
    if (!res.ok)
      throw {
        status: res.status,
        message:
          data.error ||
          (res.status === 413
            ? "Fichier trop volumineux (limite du serveur)"
            : "envoi impossible"),
      };
    return data;
  }),
  genreExtractorDelete: () => req("/genre/extractor", { method: "DELETE" }),
  genreExtractorTest: () => req("/genre/extractor/test", { method: "POST" }),
  genreExtractorTestStatus: () => req("/genre/extractor/test"),

  // The slow one: measure every archived track that has no embedding yet, in a
  // server-side worker the studio polls. Admin-only.
  genreEmbed: (force = false) =>
    req("/genre/embed" + (force ? "?force=1" : ""), { method: "POST" }),
  genreEmbedStatus: () => req("/genre/embed"),
  // The tracks that sound alike (what the radio, the flow and the home read).
  similarRebuild: (force = false) =>
    req("/similar/rebuild" + (force ? "?force=1" : ""), { method: "POST" }),
  similarStatus: () => req("/similar/rebuild"),
  // Facts from MusicBrainz for the archived library (admin, state only).
  enrichStatus: () => req("/enrich/backfill"),

  // radios
  // `opts.signal`: a start another choice superseded drops its request
  // (stores.js#starting).
  trackRadio: (id, opts) => req("/radio/track/" + id, opts),
  trackCredits: (id) => req("/track/" + id + "/credits"),
  // Every track of the library a person is credited on (not as performer).
  personCreditsPath: (name) => "/credits/person?name=" + encodeURIComponent(name),
  // The credits of the library completed in the background (admin, worker + poll).
  creditsBackfill: (force = false) =>
    req("/credits/backfill" + (force ? "?force=1" : ""), { method: "POST" }),
  creditsBackfillStatus: () => req("/credits/backfill"),
  artistRadio: (id, opts) => req("/radio/artist/" + id, opts),
  // The next titles of a radio already playing: its ORIGINAL seed and the
  // session (heard through, skipped, queued) — never the queue's last title,
  // which made the radio drift a neighbour of a neighbour at a time.
  radioNext: (seed, { recent = [], skipped = [], exclude = [] } = {}, opts = {}) =>
    req("/radio/next", {
      ...opts,
      method: "POST",
      body: body({
        seed,
        recent: recent.map(String),
        skipped: skipped.map(String),
        exclude: exclude.map(String),
      }),
    }),
  // A genre station: continuous, anchored on one style of the tree. The style
  // is the node's name (spaces and accents included) and is URL-encoded.
  genreRadio: (style, level = null, opts = {}) =>
    req("/radio/genre/" + encodeURIComponent(style) + (level == null ? "" : "?d=" + encodeURIComponent(level)), opts),
  genreRadioNext: (style, { recent = [], skipped = [], exclude = [] } = {}) =>
    req("/radio/genre/next", {
      method: "POST",
      body: body({
        style,
        recent: recent.map(String),
        skipped: skipped.map(String),
        exclude: exclude.map(String),
      }),
    }),
  // The bottom of a playlist: library titles near its whole tracklist, minus
  // what it already holds. Playlist-only, one request per open.
  playlistRecommendations: (id, limit = 12) =>
    req("/playlist/" + id + "/recommendations?limit=" + limit),

  // podcasts
  podcasts: () => req("/podcasts"),
  podcast: (id, { limit = 50, cursor = null, signal } = {}) => {
    const q = new URLSearchParams({ limit: String(limit) });
    if (cursor) q.set("cursor", cursor);
    return req("/podcast/" + id + "?" + q.toString(), { signal });
  },
  searchPodcasts: (q) => req("/search/podcasts?q=" + encodeURIComponent(q)),
  // The YouTube fallback: opt-in per search (lib/youtube.js). Its hits are
  // ordinary tracks whose id is the row they become once played or kept.
  youtubeSearch: (q) => req("/youtube/search?q=" + encodeURIComponent(q), SLOW_GET),
  // « Chercher plus largement sur YouTube »: videos too, not only songs (ONE
  // request, cached a day on the server apart from the songs).
  youtubeWide: (q) => req("/youtube/search?wide=1&q=" + encodeURIComponent(q), SLOW_GET),
  // A YouTube link (or an 11-character id) as the one track it plays:
  // {track}, 400 not a video link, 404 gone, 503 + X-NS-Error.
  youtubeVideo: (url) => req("/youtube/video?url=" + encodeURIComponent(url), SLOW_GET),

  // A playlist somebody shared (Deezer, Spotify, YouTube, Apple Music): read
  // and matched on the server as a job — see neezer/webui/playlist_import.py.
  importPlaylist: (url) => req("/import/playlist", { method: "POST", body: body({ url }) }),
  importStatus: (id) => req("/import/playlist/" + encodeURIComponent(id)),
  importSave: (id, title, keep) =>
    req("/import/playlist/" + encodeURIComponent(id) + "/save", {
      method: "POST",
      body: body({ title, keep }),
    }),
  // The sources of sound in their order (lib/sources.js).
  sources: () => req("/sources"),
  setSources: (change) => req("/sources", { method: "PUT", body: body(change) }),
  subscribePodcast: (url) =>
    req("/podcasts", { method: "POST", body: body({ url }) }),
  unsubscribePodcast: (id) => req("/podcast/" + id, { method: "DELETE" }),
  setPodcastAutoArchive: (id, on) =>
    req("/podcast/" + id + "/auto_archive", { method: "POST", body: body({ on }) }),

  transcribeStatus: () => req("/transcribe/status"),
  transcribeSettings: (options = {}) =>
    req("/transcribe/settings" + (options && options.probe ? "?probe=1" : "")),
  saveTranscribeSettings: (fields) =>
    req("/transcribe/settings", { method: "PUT", body: body(fields) }),
  setShowTranscribe: (id, payload) =>
    req("/podcast/" + encodeURIComponent(id) + "/transcribe", {
      method: "POST",
      body: body(payload || {}),
    }),
  startEpisodeTranscript: (id, options = {}) =>
    req("/podcast/episode/" + encodeURIComponent(id) + "/transcribe", {
      method: "POST",
      body: body(options || {}),
    }),
  stopEpisodeTranscript: (id) =>
    req("/podcast/episode/" + encodeURIComponent(id) + "/transcribe/stop", {
      method: "POST",
      body: body({}),
    }),
  deleteEpisodeTranscript: (id) =>
    req("/podcast/episode/" + encodeURIComponent(id) + "/transcript", {
      method: "DELETE",
    }),
  episodeTranscript: (id, options = {}) => {
    const qs = new URLSearchParams();
    const source = options || {};
    if (source.offset != null) qs.set("offset", String(source.offset));
    if (source.limit != null) qs.set("limit", String(source.limit));
    if (source.at != null && source.at !== "") qs.set("at", String(source.at));
    if (source.q) qs.set("q", String(source.q));
    const suffix = qs.toString();
    return req(
      "/podcast/episode/" + encodeURIComponent(id) + "/transcript" + (suffix ? "?" + suffix : ""),
    );
  },
  showTranscriptSearch: (id, q, limit = 50) => {
    const qs = new URLSearchParams({ q: String(q == null ? "" : q) });
    if (limit != null) qs.set("limit", String(limit));
    return req(
      "/podcast/" + encodeURIComponent(id) + "/transcript/search?" + qs.toString(),
    );
  },
  searchTranscripts: (q, limit = 20) => {
    const qs = new URLSearchParams({ q: String(q == null ? "" : q) });
    if (limit != null) qs.set("limit", String(limit));
    return req("/transcripts/search?" + qs.toString());
  },
  // Exporting the text: one episode as a file, or a season / the whole show as
  // one ZIP. Both are plain downloads (window.location), never a blob — the
  // archive is built as it streams server-side.
  transcriptSeasons: (id) =>
    req("/podcast/" + encodeURIComponent(id) + "/transcripts/seasons"),
  transcriptExportUrl: (id, fmt) =>
    BASE +
    "/podcast/episode/" +
    encodeURIComponent(id) +
    "/transcript/export?format=" +
    encodeURIComponent(fmt),
  showTranscriptsExportUrl: (id, season, fmt) =>
    BASE +
    "/podcast/" +
    encodeURIComponent(id) +
    "/transcripts/export?season=" +
    encodeURIComponent(season) +
    "&format=" +
    encodeURIComponent(fmt),

  // podcasts — per-user progress & markers (server-side, follow you anywhere).
  // Saves are fire-and-forget (keepalive survives a page unload) — losing one
  // position tick must never surface as an error.
  podcastProgress: () => req("/podcast/progress"),
  savePodcastProgress: (episode_id, position, duration, finished = false) =>
    req("/podcast/progress", {
      method: "POST",
      keepalive: true,
      body: body({ episode_id, position, duration, finished }),
    }),
  showMarkers: (channelId) => req("/podcast/" + channelId + "/markers"),
  episodeMarkers: (episodeId) => req("/podcast/episode/" + episodeId + "/markers"),
  episodeChapters: (id) => req("/podcast/episode/" + encodeURIComponent(id) + "/chapters"),
  addMarker: (episodeId, position, label = null) =>
    req("/podcast/episode/" + episodeId + "/markers", {
      method: "POST",
      body: body({ position, label }),
    }),
  deleteMarker: (markerId) => req("/podcast/marker/" + markerId, { method: "DELETE" }),

  onboardingState: () => req("/onboarding"),
  onboardingArtists: ({ after = null, limit = null, cursor = null, q = "" } = {}) => {
    if (q) {
      const search = new URLSearchParams({ q: String(q) });
      if (limit != null) search.set("limit", String(limit));
      return req("/onboarding/search?" + search.toString());
    }
    const qs = new URLSearchParams();
    const pos = after == null ? cursor : after;
    if (pos != null && pos !== "") qs.set("after", String(pos));
    if (limit != null) qs.set("limit", String(limit));
    const s = qs.toString();
    return req("/onboarding/artists" + (s ? "?" + s : ""));
  },
  onboardingSearch: (q, limit = null) => {
    const qs = new URLSearchParams({ q: String(q == null ? "" : q) });
    if (limit != null) qs.set("limit", String(limit));
    return req("/onboarding/search?" + qs.toString());
  },
  onboardingLike: (artist, seen = null) => {
    const payload = { deezer_id: artistRef(artist) };
    if (Array.isArray(seen) && seen.length) payload.seen = seen.map(String);
    return req("/onboarding/artists/like", { method: "POST", body: body(payload) });
  },
  onboardingUnlike: (artist) =>
    req("/onboarding/artists/" + encodeURIComponent(artistRef(artist)) + "/like", {
      method: "DELETE",
    }),
  onboardingRelated: (id, seen = null) => {
    const list = Array.isArray(seen) ? seen.map(String).filter(Boolean) : [];
    return req(
      "/onboarding/artists/" + encodeURIComponent(id) + "/related" +
        (list.length ? "?seen=" + encodeURIComponent(list.join(",")) : "")
    );
  },
  onboardingArtistsDone: (payload) =>
    req("/onboarding/artists/done", {
      method: "POST",
      body: payload ? body(payload) : undefined,
    }),
  onboardingFeedRetry: () => req("/onboarding/feed/retry", { method: "POST" }),
  onboardingAccountOptions: () => req("/onboarding/account/options"),
  onboardingAccountLink: (payload) =>
    req("/onboarding/account/link", { method: "POST", body: body(payload) }),
  onboardingAccountImport: (payload) =>
    req("/onboarding/account/import", { method: "POST", body: body(payload) }),
  onboardingAccountDone: () => req("/onboarding/account/done", { method: "POST" }),

  inviteInspect: (token) =>
    req("/invites/inspect", { method: "POST", body: body({ token }) }),
  inviteRedeem: (payload) =>
    req("/invites/redeem", { method: "POST", body: body(payload) }).then(opened),

  adminUsers: ({ q = "", after = null, limit = 50 } = {}) => {
    const qs = new URLSearchParams();
    if (q) qs.set("q", q);
    if (after != null && after !== "") qs.set("after", String(after));
    qs.set("limit", String(limit));
    return req("/admin/users?" + qs.toString());
  },
  adminUser: (id) => req("/admin/users/" + encodeURIComponent(id)),
  adminUserPatch: (id, payload) =>
    req("/admin/users/" + encodeURIComponent(id), { method: "PATCH", body: body(payload) }),
  adminUserDelete: (id, name) =>
    req("/admin/users/" + encodeURIComponent(id), {
      method: "DELETE",
      body: body({ confirm: name }),
    }),
  adminInvites: ({ state = null, limit = 50, afterCreated = null, afterId = null } = {}) => {
    const qs = new URLSearchParams();
    if (state) qs.set("state", state);
    qs.set("limit", String(limit));
    if (afterCreated && afterId) {
      qs.set("after_created", afterCreated);
      qs.set("after_id", afterId);
    }
    return req("/admin/invites?" + qs.toString());
  },
  adminInviteCreate: (payload) =>
    req("/admin/invites", { method: "POST", body: body(payload) }),
  adminInviteRevoke: (id) =>
    req("/admin/invites/" + encodeURIComponent(id) + "/revoke", { method: "POST" }),
  adminInviteRenew: (id) =>
    req("/admin/invites/" + encodeURIComponent(id) + "/renew", { method: "POST" }),

  // remote control — the OWNER's side (links onto one of their players). The
  // live traffic (the player's publish/poll, the controller's state/commands)
  // runs on its own loops in lib/remote/, with its own timeouts and backoff.
  remoteLinks: (device) =>
    req("/remote/links" + (device ? "?device=" + encodeURIComponent(device) : "")),
  remoteCreate: (opts) => req("/remote/links", { method: "POST", body: body(opts) }),
  remoteRevoke: (id) => req("/remote/links/" + encodeURIComponent(id), { method: "DELETE" }),
  remoteRevokeDevice: (device) =>
    req("/remote/links?device=" + encodeURIComponent(device), { method: "DELETE" }),
  remoteTakeBack: (device) =>
    req("/remote/links?own=1&device=" + encodeURIComponent(device), { method: "DELETE" }),
  remoteRename: (device, name) =>
    req("/remote/devices/" + encodeURIComponent(device), { method: "PATCH", body: body({ name }) }),
  // « Diffuser »: the screens this account drives (neezer/webui/cast.py).
  castLinks: () => req("/cast/links"),
  castCreate: (fields) => req("/cast/links", { method: "POST", body: body(fields) }),
  castSet: (id, fields) => req("/cast/links/" + id, { method: "PATCH", body: body(fields) }),
  castCut: (id) => req("/cast/links/" + id, { method: "DELETE" }),
  remoteClaim: (token) => req("/remote/claim", { method: "POST", body: body({ token }) }),
  remoteLeave: () => req("/remote/leave", { method: "POST" }),

  // listen party — the HOST's side (guests have no session and talk to the
  // public /api/party/<id>/... endpoints directly, see routes/Party.svelte).
  partyStart: (opts) => req("/party", { method: "POST", body: body(opts || {}) }),
  partyMine: () => req("/party/mine"),
  partyEnd: (id) => req("/party/" + id, { method: "DELETE" }),
  partyPublish: (id, state) => req("/party/" + id + "/state", { method: "POST", body: body(state) }),

  // sharing — waveform peaks + downloadable file/clip URLs (the server sets
  // Content-Disposition, so navigating to them downloads with a nice name).
  waveform: (id) => req("/share/waveform/" + id),
  shareFileUrl: (id, fmt = null) =>
    BASE + "/share/file/" + id + (fmt ? "?fmt=" + fmt : ""),
  shareClipUrl: (id, start, end, fmt = "mp3") =>
    BASE +
    "/share/clip/" +
    id +
    `?start=${(+start).toFixed(3)}&end=${(+end).toFixed(3)}&fmt=${fmt}`,

  // bulk export (whole playlist / album / favorites as one ZIP). The URL is
  // handed to the browser's download manager rather than fetched, so a
  // multi-gigabyte archive streams to disk instead of into memory.
  exportFormats: () => req("/export/formats"),
  exportUrl: (kind, id, fmt) =>
    BASE + "/export/" + kind + "/" + encodeURIComponent(id) + "?fmt=" + encodeURIComponent(fmt),

  // export to another streaming service (neezer/webui/services.py): the
  // user's own linked accounts, the job that matches and creates, and the
  // list file for every service there is no door to (Apple Music…).
  services: () => req("/services"),
  setSpotifyApp: (clientId) =>
    req("/services/spotify/app", { method: "PUT", body: body({ client_id: clientId }) }),
  spotifyAuthorize: () => req("/services/spotify/authorize"),
  connectYoutube: (headers) =>
    req("/services/youtube/connect", { method: "POST", body: body({ headers }) }),
  disconnectService: (id) => req("/services/" + id, { method: "DELETE" }),
  exportToService: (service, kind, id, name, isPublic) =>
    req("/services/" + service + "/export", {
      method: "POST",
      body: body({ kind, id: String(id), name, public: !!isPublic }),
    }),
  serviceExportJob: (job) => req("/services/export/" + encodeURIComponent(job)),
  listFileUrl: (kind, id, fmt) =>
    BASE + "/services/list/" + kind + "/" + encodeURIComponent(id) + "?fmt=" + encodeURIComponent(fmt),

  // library
  myPlaylists: () => req("/me/playlists"),
  myFavorites: (opts) => req("/me/favorites", opts),
  myArtists: () => req("/me/artists"),
  myAlbums: () => req("/me/albums"),
  myLocal: () => req("/me/local"),
  favoriteIds: () => req("/me/favorite-ids"),
  // "Je n'aime pas": the title leaves the Flow, the radios and the mixes, with
  // what sounds almost the same; `on` false brings it back.
  dislike: (ref, on) =>
    req("/dislike", { method: "POST", body: body({ id: ref, on }), timeout: SWITCH_MS }),
  myDislikes: () => req("/me/dislikes"),

  // mutations
  // `ref` names the track the way the server resolves it (trackkey.js#trackRef).
  favorite: (ref, on) =>
    req("/favorite", { method: "POST", body: body({ id: ref, on }), timeout: SWITCH_MS }),
  // `meta` ({ title, artist, artist_id }) names the entity for the server when
  // it has never imported it (a star is local, the row is made from this).
  // `ref` is the entity's id, or the provider id of a catalogue result the
  // library does not hold yet (digits): the server accepts both, by the key
  // that says which.
  favoriteEntity: (kind, ref, on, meta = {}) =>
    req("/favorite/" + kind, {
      method: "POST",
      body: body({ ...meta, [/^[0-9]+$/.test(String(ref)) ? "deezer_id" : "id"]: ref, on }),
      timeout: SWITCH_MS,
    }),
  // The hearts waiting for their playlist's import (lib/pendinghearts.js).
  pendingFavorites: () => req("/favorites/pending", { headers: { "X-NS-Background": "1" } }),
  createPlaylist: (title, tracks, folder = null) =>
    req("/playlists", { method: "POST", body: body({ title, tracks, folder }) }),
  editPlaylist: (id, fields, version = null) =>
    req("/playlist/" + id, {
      method: "PATCH",
      body: body(version == null ? fields : { ...fields, version }),
    }),
  deletePlaylist: (id, version = null) =>
    req("/playlist/" + id, {
      method: "DELETE",
      ...(version == null ? {} : { body: body({ version }) }),
    }),
  createPlaylistFolder: (title, id) =>
    req("/playlist-folders", {
      method: "POST",
      body: body(id ? { id, title } : { title }),
    }),
  renamePlaylistFolder: (id, title) =>
    req("/playlist-folders/" + id, { method: "PATCH", body: body({ title }) }),
  deletePlaylistFolder: (id) =>
    req("/playlist-folders/" + id, { method: "DELETE" }),
  reorderPlaylistFolders: (folders) =>
    req("/playlist-folders/order", { method: "PUT", body: body({ folders }) }),
  reorderPlaylistContainer: (folderId, playlists) =>
    req(folderId ? "/playlist-folders/" + folderId + "/order" : "/playlist-folders/root/order", {
      method: "PUT",
      body: body({ playlists }),
    }),
  // `at` gives a title removed by mistake its place back.
  // Which of the person's own lists already hold a title (the picker's marks).
  trackPlaylists: (id) => req("/track/" + encodeURIComponent(id) + "/playlists"),
  addToPlaylist: (id, tracks, version = null, at = null) =>
    req("/playlist/" + id + "/tracks", {
      method: "POST",
      body: body({ tracks, ...(version == null ? {} : { version }), ...(at == null ? {} : { at }) }),
    }),
  removeFromPlaylist: (id, tracks, version = null) =>
    req("/playlist/" + id + "/tracks", {
      method: "DELETE",
      body: body(version == null ? { tracks } : { tracks, version }),
    }),
  removePlaylistIndexes: (id, indexes, version = null) =>
    req("/playlist/" + id + "/tracks", {
      method: "DELETE",
      body: body(version == null ? { indexes } : { indexes, version }),
    }),
  // Where this person stopped in it (lib/resume.js). It leaves with the page.
  playlistResume: (id, mark) =>
    req("/playlist/" + id + "/resume", { method: "PUT", keepalive: true, body: body(mark) }),
  // The stored order shuffled for good: { version, order, undo } back, `order[i]`
  // the old place of the title now at `i`. With `undo`, the exact former order.
  shufflePlaylist: (id, version, undo = null) =>
    req("/playlist/" + id + "/shuffle", {
      method: "POST",
      body: body(undo == null ? { version } : { version, undo }),
    }),
  reorderPlaylist: (id, tracks, version = null) =>
    req("/playlist/" + id + "/order", {
      method: "PUT",
      body: body(version == null ? { tracks } : { tracks, version }),
    }),
  // The 30 s probe of a collaborative page: nobody waits for its answer, so it
  // says so (X-NS-Background) and the server may answer « busy » to keep its
  // threads for a person — the next tick asks again (Playlist.svelte#probe).
  // The native core sends it on its background lane too (docs/parity row 22).
  playlistVersion: (id) => req("/playlist/" + id + "/version", { headers: { "X-NS-Background": "1" } }),
  playlistMembers: (id) => req("/playlist/" + id + "/members"),
  invitePlaylistMember: (id, username, role, membersVersion = null) =>
    req("/playlist/" + id + "/members", {
      method: "POST",
      body: body(
        membersVersion == null ? { username, role } : { username, role, members_version: membersVersion }
      ),
    }),
  setPlaylistMemberRole: (id, userId, role, membersVersion = null) =>
    req("/playlist/" + id + "/members/" + encodeURIComponent(userId), {
      method: "PATCH",
      body: body(
        membersVersion == null ? { role } : { role, members_version: membersVersion }
      ),
    }),
  removePlaylistMember: (id, userId, membersVersion = null) =>
    req("/playlist/" + id + "/members/" + encodeURIComponent(userId), {
      method: "DELETE",
      ...(membersVersion == null
        ? { body: body({}) }
        : { body: body({ members_version: membersVersion }) }),
    }),
  leavePlaylist: (id) => req("/playlist/" + id + "/leave", { method: "POST", body: body({}) }),
  // A public read-only link to one playlist: create/rotate, read, revoke. The
  // link is a capability; the public page reads it without a session.
  playlistShare: (id) => req("/playlist/" + id + "/share"),
  createPlaylistShare: (id, ttl = null) =>
    req("/playlist/" + id + "/share", {
      method: "POST",
      body: body(ttl == null ? {} : { ttl }),
    }),
  revokePlaylistShare: (id) => req("/playlist/" + id + "/share", { method: "DELETE" }),
  sharedPlaylist: (token) => req("/shared/playlist/" + encodeURIComponent(token)),
  // A public link to ONE track: the public page is server-rendered (a preview
  // bot reads its Open Graph tags) and the link is a revocable capability.
  trackShare: (ref) => req("/track/" + encodeURIComponent(ref) + "/share"),
  createTrackShare: (ref) => req("/track/" + encodeURIComponent(ref) + "/share", {
    method: "POST",
    body: body({}),
  }),
  revokeTrackShare: (ref) =>
    req("/track/" + encodeURIComponent(ref) + "/share", { method: "DELETE" }),
  trackShares: () => req("/track-shares"),
  revokeTrackShareById: (id) =>
    req("/track-shares/" + encodeURIComponent(id), { method: "DELETE" }),
  // `why` says what this archive request IS, so the server can order its queue:
  // "prefetch" is the track about to play, "bulk" (the default) is "archive
  // this playlist/artist, whenever". Never a number — every caller would claim
  // to be the urgent one.
  // Not itself marked background: queueing is instant, and refusing it would
  // silently lose a playlist the user asked to download. It is what it QUEUES
  // that is background.
  download: (ids, why = "bulk") =>
    req("/download", { method: "POST", body: body({ ids, why }) }),

  // manual Deezer refresh (admin) — kicks off a background sync, then poll status
  sync: () => req("/sync", { method: "POST" }),
  syncStatus: () => req("/sync/status"),

  // upload local audio files into the archive (multipart; let the browser set
  // the Content-Type/boundary, so this bypasses the JSON `req` helper).
  upload: (files) => duringSession(async () => {
    const fd = new FormData();
    for (const f of files) fd.append("files", f);
    const res = await sendFiles("/upload", fd).catch(() => {
      throw { status: 0, message: "network", offline: true };
    });
    if (!res.ok)
      throw {
        status: res.status,
        message:
          res.status === 413
            ? "Fichiers trop volumineux (limite du serveur)"
            : "upload failed",
      };
    return res.json();
  }),
  // Current user's upload usage + cap (bytes; quota 0 / unlimited => no limit).
  uploadUsage: () => req("/upload/usage"),

  // Admin-only server settings (upload quota, Deezer ARL).
  getSettings: () => req("/settings"),
  setSettings: (fields) => req("/settings", { method: "POST", body: body(fields) }),

  // Deezer account health — is the ARL still valid? `force` re-tests the login
  // instead of reading the cached verdict (admin only, server-side).
  deezerStatus: (force = false) => req("/deezer/status" + (force ? "?force=1" : "")),

  // Archive everything of mine that isn't on disk yet (favorites, playlists,
  // podcasts). Adds only — it can never delete an archived file.
  archiveBackfill: (scope = "all") =>
    req("/archive/backfill", { method: "POST", body: body({ scope }) }),
  archiveStatus: () => req("/archive/status"),
  // Admin: which events archive, how much of an artist to take, and the
  // cleanup policy (the only thing that can delete archived audio).
  archiveRules: () => req("/archive/rules"),
  setArchiveRules: (fields) =>
    req("/archive/rules", { method: "POST", body: body(fields) }),
  // What a cleanup would delete right now. Deletes nothing.
  cleanupPreview: () => req("/archive/cleanup/preview", SLOW_GET),
  runCleanup: () => req("/archive/cleanup", { method: "POST" }),
  // Admin: the files brought to the current format by the night (state only).
  archiveMigrateStatus: () => req("/archive/migrate"),
  // Admin: what the archive costs and what's left of the disk.
  storage: () => req("/storage", SLOW_GET),
  flushCache: () => req("/cache/flush", { method: "POST" }),

  // Availability & replacement. `probe` answers the question the <audio>
  // element can't: is this track dead, or was that just a bad moment?
  probeTrack: (id) => req("/track/" + id + "/probe"),
  unavailableTracks: () => req("/unavailable"),
  // `fallbacks`: also ask the fallback sources, in their order (the sheet's
  // opt-in button); the server stops at the first that has something.
  // `q`: the sheet's search box replaces the query. The fallbacks are also
  // asked, unprompted, when the main source finds nothing (`fallback_auto`,
  // the id of the one that answered).
  replacementCandidates: (id, { fallbacks = false, q = "" } = {}) => {
    const qs = new URLSearchParams();
    if (fallbacks) qs.set("fallbacks", "1");
    if (q) qs.set("q", q);
    const s = qs.toString();
    return req("/replace/candidates/" + id + (s ? "?" + s : ""), SLOW_GET);
  },
  // Only the matches safe enough to apply in one click (same song, artist,
  // version and length), best first — what the library list shows inline.
  bestReplacements: (id, n = 2) => req("/replace/candidates/" + id + "?best=" + n, SLOW_GET),
  replaceTrack: (from, to) =>
    req("/replace", { method: "POST", body: body({ from, to }) }),
  replaceStatus: (job) => req("/replace/status/" + job),
  // The audio auto-match (admin): its switch, the library-wide run, the report.
  automatch: () => req("/automatch"),
  automatchSettings: (enabled) =>
    req("/automatch/settings", { method: "PUT", body: body({ enabled }) }),
  automatchRun: () => req("/automatch/run", { method: "POST" }),
  automatchCancel: () => req("/automatch/cancel", { method: "POST" }),
  // Drop a track that exists neither on Deezer nor on disk. The server
  // re-checks both before it removes anything, and answers 409 if either one
  // still has it — "gone from Deezer" is not "gone".
  deleteTrack: (id) => req("/track/" + id, { method: "DELETE" }),
  // The same, for a selection (≤ 200): one job, each track re-checked in turn;
  // the job reports `deleted` ids and `kept` [{id, reason}].
  deleteTracks: (ids) => req("/tracks/delete", { method: "POST", body: body({ ids }) }),

  // Build identity of the served app (+ the Android release it expects).
  version: () => req("/version"),

  // telemetry — fire-and-forget; never let it break playback. It only counts the
  // play on this server; nothing goes to Deezer. Skipped entirely while
  // offline (a doomed POST per track change is just noise).
  reportListen: (payload) => {
    if (!get(online)) return Promise.resolve();
    return req("/listen", { method: "POST", keepalive: true, body: body(payload) }).catch(
      () => {}
    );
  },

  // playback (returned as a URL for the <audio> element)
  // `start` (seconds) asks the server to begin the stream there: it answers the
  // audio from that time (Accept-Ranges: none, no length, X-NS-Start), for a
  // source a byte range cannot seek. Omitted, the URL is the one it always was.
  streamUrl: (id, quality, start) => {
    const q = quality && quality !== "FLAC" ? "q=" + quality : "";
    const at = +start > 0.05 ? "start=" + (+start).toFixed(3) : "";
    const qs = [q, at].filter(Boolean).join("&");
    return BASE + "/stream/" + id + (qs ? "?" + qs : "");
  },

  // Whether the stream would now be a finished FILE (length + ranges: a seek lands anywhere)
  // and not a first-play stream generated as it is sent. Never starts a download.
  streamReady: (id, quality) =>
    req("/stream/" + encodeURIComponent(id) + "/ready" + (quality && quality !== "FLAC" ? "?q=" + quality : "")),

  // The track's first seconds, Opus 64, as a FINISHED file (a length and byte
  // ranges, unlike a cold track's stream). The preload starts a tapped track on
  // it and hands over to the full stream before it runs out — see
  // lib/playcache.js#prefetchHead and the route's own docstring.
  streamHeadUrl: (id) => BASE + "/stream/" + encodeURIComponent(id) + "/head",

  // archived cover art (same-origin) for any track id — used to cache pochettes
  // for offline playback.
  coverUrl: (id) => BASE + "/cover/" + id,
};
