export function duration(sec) {
  // A negative or missing duration (a seek past the start, a row without one)
  // reads « 0:00 », never « -1:-5 ».
  sec = Math.max(0, Math.floor(sec || 0));
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = sec % 60;
  // Podcast episodes and long albums run past an hour — show h:mm:ss then,
  // otherwise m:ss (never a bare "92:15").
  if (h > 0) return `${h}:${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
  return m + ":" + String(s).padStart(2, "0");
}

const GROUPED = new Intl.NumberFormat("fr-FR");

/** « 8 000 »: grouped the French way, which never breaks across a line. */
export const formatCount = (n) => GROUPED.format(Number(n) || 0);

/** « 1 titre », « 8 000 titres »: a count and its noun, 0 and 1 singular as
 *  French has it. Never « titre(s) »: the app knows how many there are. */
export const counted = (n, one, many = `${one}s`) => `${formatCount(n)} ${Math.abs(Number(n)) >= 2 ? many : one}`;

/** How long a LIST lasts, in words: « 45 s », « 37 min », « 1 h 05 », « 285 h ».
 *  `4000 titres · 285:34:27` read as a clock; nobody needs its seconds, and past
 *  ten hours nobody needs its minutes. A track keeps `m:ss`. */
export function span(sec) {
  sec = Math.max(0, Math.round(Number(sec) || 0));
  if (sec > 0 && sec < 60) return `${sec}\u00a0s`;
  const min = Math.round(sec / 60);
  if (min < 60) return `${min}\u00a0min`;
  if (min >= 600) return `${formatCount(Math.round(min / 60))}\u00a0h`;
  const rest = min % 60;
  return `${Math.floor(min / 60)}\u00a0h${rest ? "\u00a0" + String(rest).padStart(2, "0") : ""}`;
}

/** The right end of a progress bar: the length, or `-m:ss` still to go. Whole
 *  seconds on both sides, so the two ends of the bar always add up. */
export function timeEnd(played, total, left) {
  if (!left || !(total > 0)) return duration(total);
  return "-" + duration(Math.floor(total) - Math.floor(played || 0));
}

// The credited artists of a track, normalized to [{id, deezer_id, name, role}].
//
// `artists` is what the API sends for every track shape, but a track can reach
// us from elsewhere — an offline record written before credits existed, a queue
// entry restored from an old session — so an absent list falls back to the
// single primary artist. Callers never have to special-case it.
export function credits(track) {
  const list = track && Array.isArray(track.artists) ? track.artists.filter((a) => a && a.name) : [];
  if (list.length) return list;
  return track && track.artist && track.artist.name
    ? [{ id: track.artist.id, deezer_id: track.artist.deezer_id, name: track.artist.name, role: "Main" }]
    : [];
}

// The credit line as one string: "A", or "A feat. B, C". Prefers the ready-made
// `display_artist` from the API and only rebuilds it for tracks that lack one.
export function artistLine(track) {
  if (track && track.display_artist) return track.display_artist;
  const list = credits(track);
  if (!list.length) return "";
  const main = list.filter((a) => a.role === "Main").map((a) => a.name);
  const feat = list.filter((a) => a.role !== "Main").map((a) => a.name);
  // Nobody credited as Main (an unmapped role, a compilation): list everyone
  // plainly rather than promoting the first one and then repeating them after
  // a "feat." that has no primary to hang off.
  if (!main.length) return feat.join(", ");
  return feat.length ? `${main.join(", ")} feat. ${feat.join(", ")}` : main.join(", ");
}

// Every credited name as one lowercase haystack, so filtering a list finds a
// track by its FEATURED artist too. Deliberately not `artistLine`: that one
// carries the literal word "feat.", which would match every track with a guest.
//
// This runs once per track on every keystroke of a list filter — 4000 times for
// a big favourites page — so it deliberately avoids `credits()` and builds no
// intermediate arrays for the overwhelmingly common one-artist case.
export function artistSearch(track) {
  const list = track && track.artists;
  if (!Array.isArray(list) || list.length === 0)
    return ((track && track.artist && track.artist.name) || "").toLowerCase();
  if (list.length === 1) return ((list[0] && list[0].name) || "").toLowerCase();
  let s = "";
  for (const a of list) if (a && a.name) s += (s ? " " : "") + a.name;
  return s.toLowerCase();
}

export function artists(track) {
  return artistLine(track);
}

// Human-readable byte size, e.g. 1536 -> « 1,5 Ko », 2 ** 30 -> « 1 Go ».

export function bytes(n) {
  n = Number(n) || 0;
  const units = ["o", "Ko", "Mo", "Go", "To"];
  let i = 0;
  while (n >= 1024 && i < units.length - 1) {
    n /= 1024;
    i++;
  }
  const shown = n < 10 && i > 0 ? n.toFixed(1).replace(".0", "").replace(".", ",") : Math.round(n);
  return `${shown}\u00a0${units[i]}`;
}

// Deezer CDN covers embed their dimensions in the path, e.g.
// .../cover/<md5>/500x500-000000-80-0-0.jpg. The API hands us 500px art, which
// upscales (blurry) in the full-screen now-playing views, so bump the size in
// the URL for those. Leaves non-Deezer / local covers untouched.
export function hiResCover(url, size = 1000) {
  if (!url || typeof url !== "string") return url;
  return url.replace(/\/\d+x\d+(-[^/]*\.(?:jpg|jpeg|png|webp))/i, `/${size}x${size}$1`);
}

// The canonical rendered size of a Deezer cover — the 500px art the API hands
// out and that the browser HTTP-caches from browsing/notifications. Used as an
// offline fallback for the full-screen views' hi-res URL, whose bumped size was
// never fetched online and so isn't in the cache. Non-Deezer URLs pass through.
export function baseCover(url, size = 500) {
  if (!url || typeof url !== "string") return url;
  return url.replace(/\/\d+x\d+(-[^/]*\.(?:jpg|jpeg|png|webp))/i, `/${size}x${size}$1`);
}

// A resolution-independent key for a Deezer cover: collapses the embedded WxH
// so every size of the same art (the 500px we cache, the 1000/1500px the
// full-screen views request) maps to ONE offline-cache entry. Non-Deezer URLs
// (local covers) are returned unchanged.
export function coverKey(url) {
  if (!url || typeof url !== "string") return url;
  return url.replace(/\/\d+x\d+(-[^/]*\.(?:jpg|jpeg|png|webp))/i, "/x$1");
}

// Resolve a cover URL to the best available source: the offline cache blob for
// that art (any resolution) if we have it, else the URL itself. `covers` is the
// offlineCovers map. Used for CSS backgrounds that can't go through Cover.svelte.
export function resolveCover(covers, url) {
  if (!url) return url;
  return (covers && covers[coverKey(url)]) || url;
}

// A safe CSS `url(…)` value for an inline style. An UNQUOTED url() is invalid
// as soon as the URL contains a parenthesis, a space or a quote — and an empty
// one (`url()`) drops the whole declaration — so backdrops silently vanished on
// perfectly ordinary art. Quotes + escapes, and `none` when there's no image.
export function cssUrl(u) {
  if (!u) return "none";
  return `url("${String(u).replace(/[\\"]/g, "\\$&").replace(/[\n\r]/g, "")}")`;
}

// True for a LOCAL entity id (a uuid) as opposed to a numeric Deezer id.
// `/api/cover/<id>` resolves a uuid to whatever local row owns it (album,
// artist, playlist, podcast, track) but treats a NUMERIC id as a *track* id —
// so only a uuid is a safe cover fallback for a non-track entity.
export function isLocalId(id) {
  return typeof id === "string" && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-/i.test(id);
}

// A tiny variant of a Deezer cover, used as an instant low-quality placeholder
// while the full-size art loads (it downloads in a few KB). Returns null when
// the URL has no Deezer dimensions to shrink (local / non-Deezer covers), so
// the caller can skip the placeholder.
export function loResCover(url, size = 48) {
  if (!url || typeof url !== "string") return null;
  const out = url.replace(/\/\d+x\d+(-[^/]*\.(?:jpg|jpeg|png|webp))/i, `/${size}x${size}$1`);
  return out === url ? null : out;
}

/** 1 234 567 -> "1,2 M": a count as a person would say it (French style). */
export function compactNumber(n) {
  const v = Number(n);
  if (!Number.isFinite(v)) return "";
  try {
    return new Intl.NumberFormat("fr", { notation: "compact", maximumFractionDigits: 1 }).format(v);
  } catch {
    return String(Math.round(v));
  }
}
