// On-device playback cache — ephemeral, LRU, size-capped.
//
// This is NOT the permanent downloads store (see offline.js). Its job is
// resilience: while a track plays, the NEXT track's audio (and cover) is
// prefetched here, so playback rides out a network drop and re-buffers are
// served locally. Everything is auto-managed — once the total goes over the
// cap, the least-recently-used entries are evicted. Audio and covers live in
// one IndexedDB database, keyed and byte-accounted separately.

import { get } from "svelte/store";
import { api } from "./api.js";
import { online } from "./net.js";
import { coverKey } from "./format.js";
import {
  cachedIds,
  offlineCovers,
  playCacheLimit,
  playCacheSize,
} from "./stores.js";
import { isDownloaded, fetchYielding } from "./offline.js";
import { blobDecodes } from "./imagebytes.js";
import { logInfo } from "./log.js";
import { primeGain } from "./gaincache.js";
import { primeAnalyses } from "./analysis.js";
import { migrateKey, trackKey, trackRef } from "./trackkey.js";
import { holding, playerWantsLink, whenPlayerFree } from "./netyield.js";

const DB_NAME = "nsupy-playcache";
const DB_VERSION = 1;
let dbPromise = null;

function openDB() {
  if (dbPromise) return dbPromise;
  dbPromise = new Promise((resolve, reject) => {
    const req = indexedDB.open(DB_NAME, DB_VERSION);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains("audio")) db.createObjectStore("audio", { keyPath: "id" });
      if (!db.objectStoreNames.contains("covers")) db.createObjectStore("covers", { keyPath: "url" });
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
  return dbPromise;
}

function tx(db, stores, mode) {
  return db.transaction(stores, mode);
}
function done(t) {
  return new Promise((resolve, reject) => {
    t.oncomplete = () => resolve();
    t.onerror = () => reject(t.error);
    t.onabort = () => reject(t.error);
  });
}
function reqp(request) {
  return new Promise((resolve, reject) => {
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

// Cover URLs we own in the shared `offlineCovers` map, so eviction only revokes
// ours (permanent-download covers are owned by offline.js).
const ownedCovers = new Set();
// Track ids whose prefetch is in flight, to dedupe concurrent triggers.
const inFlight = new Set();
// The tracks whose HEAD is on the device (lib/playcache.js#prefetchHead). Kept
// in memory next to `cachedIds`: the head is a different thing from the track's
// audio — it is the first seconds only — so it lives under its own key in the
// same store and never makes `isCached()` true.
const cachedHeads = new Set();
const headsInFlight = new Set();

/** The track's first seconds, Opus 64, one finished file — see the server's /head. */
export const HEAD_SECONDS = 6;
const headKey = (id) => "head:" + id;
// Entries written before the app keyed on UUIDs sit under their Deezer id until
// `migrateStoredKeys` renames them; the index answers to the UUID meanwhile.
const storedAs = new Map(); // key (uuid) -> the id on disk, while it differs
// The quality each cached track was fetched at. `getCachedAudioURL` refuses a
// copy at another quality while online (the person changed the setting), so
// the prefetch must not take that copy for "already here": it did, and after a
// change of quality every recently played title started cold at each « suivant »
// until the LRU happened to push its old copy out — up to the whole cache.
const cachedQuality = new Map(); // key (uuid) -> quality

/** Cached, and at a quality the player will accept (any, when none is asked). */
function cachedAt(id, quality) {
  id = String(id);
  if (!isCached(id)) return false;
  // An id the index holds but this map never saw is trusted as it was before.
  return !quality || !cachedQuality.has(id) || cachedQuality.get(id) === quality;
}

// Load the index at startup: total size, cached-id set, and merge cover object
// URLs into the shared map (without clobbering permanent-download covers).
export async function initPlayCache() {
  try {
    const db = await openDB();
    const audio = await reqp(tx(db, "audio", "readonly").objectStore("audio").getAll());
    const covers = await reqp(tx(db, "covers", "readonly").objectStore("covers").getAll());
    let size = 0;
    const ids = new Set();
    for (const a of audio) {
      const key = migrateKey(a.id);
      if (key !== a.id) storedAs.set(key, a.id);
      if (key.startsWith("head:")) cachedHeads.add(key.slice(5));
      else {
        ids.add(key);
        cachedQuality.set(key, a.quality);
      }
      size += a.size || 0;
    }
    const add = {};
    for (const c of covers) {
      size += c.size || 0;
      const k = c.url ? coverKey(c.url) : null;
      if (k && c.blob && !get(offlineCovers)[k]) {
        add[k] = URL.createObjectURL(c.blob);
        ownedCovers.add(k);
      }
    }
    cachedIds.set(ids);
    playCacheSize.set(size);
    if (Object.keys(add).length) offlineCovers.update((m) => ({ ...m, ...add }));
  } catch {
    /* IndexedDB unavailable — the cache just stays empty */
  }
}

// What the prefetcher may fetch: a Deezer track of the library. An upload is
// already on the server's disk, a podcast episode or a YouTube hit is fetched
// when it is played.
const streamable = (track) => !!track && !track.local && !track.podcast && track.source !== "youtube";

export function isCached(id) {
  return get(cachedIds).has(String(id));
}

// Read a cached audio blob → object URL (caller revokes). Bumps LRU recency.
// Pass the desired `quality` to reject a mismatched bitrate while ONLINE (the
// user changed quality since the prefetch — stream fresh instead of silently
// playing the old bitrate); offline, any cached bitrate still beats silence.
export async function getCachedAudioURL(id, quality = null) {
  id = storedAs.get(String(id)) ?? String(id);
  try {
    const db = await openDB();
    const rec = await reqp(tx(db, "audio", "readonly").objectStore("audio").get(id));
    if (!rec || !rec.blob) return null;
    if (quality && rec.quality !== quality && get(online)) return null;
    // Best-effort recency bump (don't block playback on it).
    touchAudio(id).catch(() => {});
    return URL.createObjectURL(rec.blob);
  } catch {
    return null;
  }
}

async function touchAudio(id) {
  const db = await openDB();
  const t = tx(db, "audio", "readwrite");
  const store = t.objectStore("audio");
  const rec = await reqp(store.get(id));
  if (rec) {
    rec.ts = Date.now();
    store.put(rec);
  }
  await done(t);
}

// The cached HEAD of a track → object URL (caller revokes), or null. A head is
// the track's first HEAD_SECONDS as one finished Opus file: enough for the tap
// to make a sound at once on a link that could never deliver the track, and the
// player hands over to the full stream before it runs out. It is deliberately
// NOT the track: `getCachedAudioURL` never sees it, and neither does `isCached`.
export async function getCachedHeadURL(id) {
  const key = String(id);
  if (!cachedHeads.has(key)) return null;
  try {
    const db = await openDB();
    const rec = await reqp(tx(db, "audio", "readonly").objectStore("audio").get(headKey(key)));
    if (!rec || !rec.blob || !rec.head) {
      cachedHeads.delete(key);
      return null;
    }
    touchAudio(headKey(key)).catch(() => {});
    return URL.createObjectURL(rec.blob);
  } catch {
    return null;
  }
}

/**
 * Prefetch just the HEAD of the next track: its first `HEAD_SECONDS`, Opus 64,
 * as one finished file (~48 KB on real music — a tap's worth of link at 64 KB/s,
 * where the whole FLAC cannot arrive at all).
 *
 * Same yielding rules as the full preload: it holds the link as the NEXT track's
 * preload does, never starts while a playing element wants it, and steps aside
 * by abort + Range when it does. It runs before the full prefetch, so the head
 * is in hand long before the full file could be — and it is skipped outright
 * when the track is already on the device (a download or a complete blob).
 */
export async function prefetchHead(track, quality, stillWanted = () => true) {
  const id = trackKey(track);
  if (!id || !streamable(track)) return;
  if (isDownloaded(id) || cachedAt(id, quality) || cachedHeads.has(id) || headsInFlight.has(id)) return;
  headsInFlight.add(id);
  try {
    const got = await holding(() =>
      fetchYielding(api.streamHeadUrl(trackRef(track)), null, {
        headers: { "X-NS-Background": "1" },
        mustYield: playerWantsLink,
        whenFree: whenPlayerFree,
        stillWanted: () => stillWanted(track),
      })
    );
    if (!got || !got.blob || !got.blob.size) return;
    // An Ogg stream or nothing: a misrouted answer — a proxy, a stale service
    // worker, a bench that fakes the whole-file stream — must never be stored as
    // a head, or the player would swap a six-second file for the track.
    if (!(await isOgg(got.blob))) return;
    await putHead(id, got.blob, quality);
  } catch {
    // 503 is the server saying "not archived yet" — expected on a first pass,
    // and the full preload that follows is what queues the archive. Anything
    // else is a missed head: a head is only ever a shortcut.
  } finally {
    headsInFlight.delete(id);
  }
}

async function putHead(id, blob, quality) {
  const db = await openDB();
  const t = tx(db, "audio", "readwrite");
  t.objectStore("audio").put({
    id: headKey(id),
    blob,
    size: blob.size,
    // Never matches a real quality on purpose: the head is not the track at
    // any bitrate, and `getCachedAudioURL` must never hand it out as one.
    quality: `HEAD:${quality || ""}:${HEAD_SECONDS}`,
    type: blob.type || "audio/ogg",
    head: true,
    ts: Date.now(),
  });
  await done(t);
  cachedHeads.add(id);
  playCacheSize.update((n) => n + blob.size);
}

// Prefetch a track's audio (+ cover) into the cache. Skips a track that's
// downloaded, already cached, or in flight. Best-effort and quiet.
//
// `stillWanted(track)` is re-asked before every request and every chunk, so a
// skip or a queue edit abandons the download at once instead of filling the
// cache with a track nobody is going to hear.
export async function prefetchTrack(track, quality, stillWanted = () => true) {
  const id = trackKey(track);
  if (!id || !streamable(track)) return; // library tracks only (local files are on disk)
  // A copy at ANOTHER quality is not this track (see `cachedQuality`): it is
  // fetched again and replaces the old one.
  if (isDownloaded(id) || cachedAt(id, quality) || inFlight.has(id)) return;
  inFlight.add(id);
  try {
    // NOBODY IS WAITING FOR THIS. Saying so is what stops a prefetch from
    // taking a server thread away from the person who IS waiting: the server
    // caps background requests to a fraction of its pool, and answers 503 for a
    // track it would have had to download first (queueing it at prefetch
    // priority instead of holding a thread for the minute that takes). A
    // refusal is not an error here — it means "not cached yet", and the retry
    // in `fetchPrefetch` asks again once the archive has had time to land.
    const blob = await fetchPrefetch(track, quality, () => stillWanted(track));
    if (!blob || !blob.size) return;
    await putAudio(id, blob, quality, blob.type || "audio/ogg");
    await cacheCover(track.album && track.album.cover, trackRef(track));
    // The gain belongs with the audio: a track whose bytes are on the device
    // must never have to ask the network how loud it is when it starts.
    primeGain(track).catch(() => {});
    // The verdict belongs with them too. Caching a track is the earliest moment
    // we know it is coming, so this is where the server gets the most warning
    // to measure it: by the time it plays, the genre and the tempo are already
    // in hand and the animation starts on the right foot instead of guessing
    // for a bar. Asking for the whole prefetch run here also queues anything
    // the server can measure but has not, which is what makes a cached track
    // arrive with a genre even on the very first play.
    primeAnalyses([id]);
    await enforce(get(playCacheLimit));
  } catch {
    /* network/decoding hiccup — a missed prefetch is harmless */
  } finally {
    inFlight.delete(id);
  }
}

// Prefetch a RUN of upcoming tracks, nearest first. Sequential on purpose: the
// track you're listening to gets the bandwidth it needs, and the next one lands
// before the one after it — a parallel fan-out would deliver the least useful
// track just as often as the most useful one.
//
// `stillWanted(track)` is re-asked before every download so a skip or a queue
// edit abandons the rest of the batch immediately, and a newer batch supersedes
// an older one outright.
let batchSeq = 0;
export async function prefetchUpcoming(tracks, quality, stillWanted = () => true) {
  const mine = ++batchSeq;
  const limit = get(playCacheLimit) || 0;
  // One batch may never fill the whole cache. Eviction is oldest-first, which
  // is exactly the order we fetch in — so a batch that overflows the cap evicts
  // the track that is about to PLAY to make room for one ten tracks away. Three
  // quarters leaves room for what's already there and for cover art.
  const budget = limit > 0 ? limit * 0.75 : Infinity;
  let spent = 0;
  for (const track of tracks) {
    if (mine !== batchSeq || !get(online)) return;
    const id = trackKey(track);
    if (!id || !streamable(track)) continue;
    if (isDownloaded(id) || cachedAt(id, quality)) continue;
    if (!stillWanted(track)) return;
    const before = get(playCacheSize);
    // The NEXT track is part of what the person is doing (it plays the moment
    // this one ends), so its preload holds the link against downloads; the
    // ones after it are background like them (lib/netyield.js).
    if (track === tracks[0]) await holding(() => prefetchTrack(track, quality, stillWanted));
    else await prefetchTrack(track, quality, stillWanted);
    spent += Math.max(0, get(playCacheSize) - before);
    if (spent >= budget) return;
  }
}

const PREFETCH_ATTEMPTS = 4;

/** Whether a body starts with Ogg's capture pattern ("OggS"). */
async function isOgg(blob) {
  try {
    const b = new Uint8Array(await blob.slice(0, 4).arrayBuffer());
    return b[0] === 0x4f && b[1] === 0x67 && b[2] === 0x67 && b[3] === 0x53;
  } catch {
    return false;
  }
}

/** Retry-After in ms: the server's own answer, 5 s when missing or odd, clamped 2–30 s. */
function retryAfterMs(seconds) {
  const s = Number(seconds);
  return Math.min(30, Math.max(2, Number.isFinite(s) && s > 0 ? s : 5)) * 1000;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/**
 * The stream read, retried while the server answers "not archived yet"
 * (503 + `Retry-After`). A cold library answers 503 to a background request on
 * purpose — it queues the archive at prefetch priority instead of holding a
 * request thread for the minute that takes — so giving up on the first answer
 * is why the prefetch never worked on a first pass. Four attempts at most, and
 * only while the track is still wanted and the app is online.
 *
 * The read itself is `offline.js#fetchYielding` with the prefetch's own rules:
 * it never starts while an element wants the link, steps aside by aborting and
 * resuming with `Range` (never a trickle — 4 KB/s of a 16 KB/s link still cost
 * the playing track 27 %), and returns null as soon as the track stops being
 * wanted. Nothing is written on a null.
 */
async function fetchPrefetch(track, quality, stillWanted) {
  const url = api.streamUrl(trackRef(track), quality);
  for (let attempt = 1; attempt <= PREFETCH_ATTEMPTS; attempt++) {
    try {
      const got = await fetchYielding(url, null, {
        headers: { "X-NS-Background": "1" },
        mustYield: playerWantsLink,
        whenFree: whenPlayerFree,
        stillWanted,
      });
      return got && got.blob;
    } catch (e) {
      if (e.status !== 503) throw e;
      if (attempt === PREFETCH_ATTEMPTS || !stillWanted() || !get(online)) return null;
      await sleep(retryAfterMs(e.retryAfter));
    }
  }
  return null;
}

async function putAudio(id, blob, quality, type) {
  const db = await openDB();
  const t = tx(db, "audio", "readwrite");
  const store = t.objectStore("audio");
  // A copy that is REPLACED (same track, another quality) gives its bytes
  // back: the total used to count both, and only a restart put it right. The
  // record keeps the key it has on disk (an entry not yet renamed to its UUID).
  const key = storedAs.get(id) ?? id;
  let replaced = 0;
  const old = store.get(key);
  old.onsuccess = () => {
    replaced = (old.result && old.result.size) || 0;
    store.put({ id: key, blob, size: blob.size, quality, type, ts: Date.now() });
  };
  await done(t);
  cachedQuality.set(id, quality);
  cachedIds.update((s) => new Set(s).add(id));
  playCacheSize.update((n) => Math.max(0, n + blob.size - replaced));
}

// Cache a cover (from the same-origin archived-cover route), unless a permanent
// download already provides it. Keyed by the remote URL the UI renders.
async function cacheCover(coverUrl, ref, background = true) {
  if (!coverUrl) return;
  const key = coverKey(coverUrl);
  if (get(offlineCovers)[key]) return;
  try {
    // The art of the track PLAYING is on screen and in the notification, so it
    // is foreground. The art of a track being prefetched is not.
    const res = await fetch(api.coverUrl(ref), {
      credentials: "include",
      headers: background ? { "X-NS-Background": "1" } : {},
    });
    if (!res.ok) return;
    const blob = await res.blob();
    if (!blob || !blob.size) return;
    const db = await openDB();
    const t = tx(db, "covers", "readwrite");
    t.objectStore("covers").put({ url: coverUrl, blob, size: blob.size, ts: Date.now() });
    await done(t);
    playCacheSize.update((n) => n + blob.size);
    ownedCovers.add(key);
    offlineCovers.update((m) => ({ ...m, [key]: URL.createObjectURL(blob) }));
  } catch {
    /* best effort */
  }
}

// Cache just the artwork of a track — no audio. Called when a track starts
// playing: the player fetches that art anyway for the OS notification, and
// keeping it means the full-screen player still shows the real (1000px,
// server-archived) pochette in airplane mode, for everything you have listened
// to, not only for what the prefetcher happened to pull ahead.
export async function cacheCoverFor(track) {
  const id = trackRef(track);
  const url = track && track.album && track.album.cover;
  if (!id || !url) return;
  if (get(offlineCovers)[coverKey(url)]) return; // already have this art
  if (!get(online)) return;
  await cacheCover(url, id, false);
  await enforce(get(playCacheLimit));
}

// Evict least-recently-used entries (audio + covers) until under `limit` bytes.
//
// Called after every prefetch and at every track start (the cover). Reading
// both stores in full each time — every audio record and every cover, cloned —
// is the cost of a 1 GB cache on each title, so it is skipped while the running
// total says the cache fits. That total is exact for this tab's own writes and
// evictions; only ANOTHER tab's writes escape it, which is why a full look is
// still taken every ENFORCE_FULL_MS.
const ENFORCE_FULL_MS = 10 * 60 * 1000;
let enforcedAt = 0;
export async function enforce(limit) {
  if (!limit || limit <= 0) return;
  const now = Date.now();
  if (get(playCacheSize) <= limit && enforcedAt && now - enforcedAt < ENFORCE_FULL_MS) return;
  enforcedAt = now;
  try {
    const db = await openDB();
    const audio = await reqp(tx(db, "audio", "readonly").objectStore("audio").getAll());
    const covers = await reqp(tx(db, "covers", "readonly").objectStore("covers").getAll());
    let size =
      audio.reduce((n, a) => n + (a.size || 0), 0) +
      covers.reduce((n, c) => n + (c.size || 0), 0);
    if (size <= limit) return;
    // Oldest first, across both stores.
    const entries = [
      ...audio.map((a) => ({ kind: "audio", key: a.id, size: a.size || 0, ts: a.ts || 0 })),
      ...covers.map((c) => ({ kind: "cover", key: c.url, size: c.size || 0, ts: c.ts || 0 })),
    ].sort((a, b) => a.ts - b.ts);
    for (const e of entries) {
      if (size <= limit) break;
      await evictEntry(e);
      size -= e.size;
    }
  } catch {
    /* best effort */
  }
}

// Drop a cover blob that turned out not to DECODE, so a later session re-fetches
// it instead of re-serving the same bad bytes.
//
// Without this, one corrupt write (a truncated download, a quota eviction that
// left a partial blob) is permanent: the UI notices the failure with an
// in-memory flag that resets on every re-render, so the broken blob is handed
// back on every cover change, every playback and every launch. Deleting it is
// what turns a permanently artless album into one that fixes itself.
//
// But only what really does not decode. An <img> fails for reasons that have
// nothing to do with its bytes — a page policy refusing blob: images did, for
// every cover, and this function then deleted each one and the player fetched
// it again on the next play, forever. So the stored bytes are decoded first
// (lib/imagebytes.js) and a picture that decodes is kept, blob URL and all.
//
// Resolves true when the playback cache OWNED this art (the caller then leaves
// the permanent downloads' copy alone).
const forgetting = new Map(); // key -> in-flight forget, shared by every caller
const keptNoted = new Set(); // keys already logged as "refused but intact"
export function forgetCachedCover(coverUrl) {
  if (!coverUrl) return Promise.resolve(false);
  const key = coverKey(coverUrl);
  // Every Cover showing this art fails at once; one check answers all of them.
  if (forgetting.has(key)) return forgetting.get(key);
  const p = forgetCover(key).finally(() => forgetting.delete(key));
  forgetting.set(key, p);
  return p;
}

async function forgetCover(key) {
  const owned = ownedCovers.has(key);
  let kept = false;
  try {
    const db = await openDB();
    // Match by the RESOLUTION-INDEPENDENT key: the row was stored under the
    // 500px URL the lists use, while the full-screen views ask for 1000px — the
    // exact string would never match, and the bad blob would survive.
    const rows = (
      await reqp(tx(db, "covers", "readonly").objectStore("covers").getAll())
    ).filter((row) => coverKey(row.url) === key);
    // Decoded outside any transaction: an IndexedDB transaction commits as soon
    // as it has nothing pending, and a decode is not an IndexedDB request.
    const bad = [];
    for (const row of rows) {
      if (await blobDecodes(row.blob)) kept = true;
      else bad.push(row);
    }
    if (bad.length) {
      const t = tx(db, "covers", "readwrite");
      for (const row of bad) t.objectStore("covers").delete(row.url);
      await done(t);
      const freed = bad.reduce((n, row) => n + (row.size || 0), 0);
      playCacheSize.update((n) => Math.max(0, n - freed));
    }
  } catch {
    /* best effort — the in-memory flag still gets the caller past it */
  }
  if (kept) {
    if (!keptNoted.has(key)) {
      keptNoted.add(key);
      logInfo("cover", "page refused a cached cover whose bytes decode — kept it", key.slice(-44),
              { important: true });
    }
    return owned;
  }
  // The object URL on screen may be the permanent downloads' (offline.js mints
  // those): theirs to judge against their own copy, which may well be intact.
  // Re-read, not `owned`: an eviction during the decode already dropped it.
  if (!ownedCovers.has(key)) return owned;
  ownedCovers.delete(key);
  offlineCovers.update((m) => {
    const n = { ...m };
    if (n[key]) {
      try {
        URL.revokeObjectURL(n[key]);
      } catch {
        /* ignore */
      }
      delete n[key];
    }
    return n;
  });
  return true;
}

async function evictEntry(e) {
  const db = await openDB();
  if (e.kind === "audio") {
    const t = tx(db, "audio", "readwrite");
    t.objectStore("audio").delete(e.key);
    await done(t);
    if (String(e.key).startsWith("head:")) {
      cachedHeads.delete(String(e.key).slice(5));
    } else {
      const key = migrateKey(e.key); // an entry not yet renamed is indexed by its UUID
      storedAs.delete(key);
      cachedQuality.delete(key);
      cachedIds.update((s) => {
        const n = new Set(s);
        n.delete(key);
        return n;
      });
    }
  } else {
    const t = tx(db, "covers", "readwrite");
    t.objectStore("covers").delete(e.key);
    await done(t);
    const key = coverKey(e.key);
    if (ownedCovers.has(key)) {
      ownedCovers.delete(key);
      offlineCovers.update((m) => {
        const n = { ...m };
        if (n[key]) {
          try {
            URL.revokeObjectURL(n[key]);
          } catch {
            /* ignore */
          }
          delete n[key];
        }
        return n;
      });
    }
  }
  playCacheSize.update((n) => Math.max(0, n - e.size));
}

// Wipe the whole playback cache (Settings action).
export async function clearPlayCache() {
  try {
    const db = await openDB();
    const t = tx(db, ["audio", "covers"], "readwrite");
    t.objectStore("audio").clear();
    t.objectStore("covers").clear();
    await done(t);
    cachedIds.set(new Set());
    cachedHeads.clear();
    cachedQuality.clear();
    playCacheSize.set(0);
    offlineCovers.update((m) => {
      const n = { ...m };
      for (const url of ownedCovers) {
        if (n[url]) {
          try {
            URL.revokeObjectURL(n[url]);
          } catch {
            /* ignore */
          }
          delete n[url];
        }
      }
      return n;
    });
    ownedCovers.clear();
    return true;
  } catch {
    return false;
  }
}

// Rename, once, the audio written under a Deezer id (see `storedAs`). Quiet
// background work: until it is done the index already finds those entries.
export async function migrateStoredKeys() {
  if (!storedAs.size) return 0;
  const db = await openDB();
  let moved = 0;
  for (const [key, old] of [...storedAs]) {
    const t = tx(db, "audio", "readwrite");
    const store = t.objectStore("audio");
    const [rec, have] = await Promise.all([reqp(store.get(old)), reqp(store.get(key))]);
    if (rec && !have) store.put({ ...rec, id: key });
    store.delete(old);
    await done(t);
    storedAs.delete(key);
    moved++;
    await new Promise((r) => setTimeout(r, 0));
  }
  return moved;
}
