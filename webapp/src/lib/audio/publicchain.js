// The output chain of a PUBLIC page (the shared playlist, `routes/SharedPlaylist.svelte`):
// the app's own order (playback.md, *THE ORDER OF THE CHAIN*), reduced to what a
// visitor with no account can change —
//
//   <audio> → normalisation (static gain per track) → volume → limiter → destination
//
// Both gains are scalars BEFORE the brick-wall limiter, so their order between
// themselves changes nothing and the limiter still has the last word. The
// volume is a GainNode, not `element.volume`: iOS ignores the element's volume
// (Apple, *iOS-specific considerations*), and a routed element plays at 1.
//
// The graph is built on the FIRST play, inside the person's gesture (an
// AudioContext created outside one starts suspended on Safari and Chrome), and
// resumed on every later play and when the page comes back to the foreground
// (iOS reports an `interrupted` context after the lock screen; WebKit bugs
// 261554 / 283419). Without Web Audio the element's own volume carries the
// product, capped at 1 — never an invented boost.
//
// The person's choices live on THIS device (`neezer.public.*` in localStorage),
// shared with the server-rendered track page (`neezer/webui/trackshare.py`),
// which reads the same keys.
import { NORM_LEVELS, makeLimiter, normalizationGain } from "./loudness.js";

export const PUBLIC_KEYS = { norm: "neezer.public.norm", volume: "neezer.public.volume", muted: "neezer.public.muted" };
export const DEFAULT_LEVEL = "high";
export const LEVEL_LABELS = { off: "Désactivée", low: "Faible", medium: "Moyenne", high: "Élevée" };
const TAU = 0.01; // s: a drag on the volume never steps (the app's volumeNode)

function read(storage, key, fallback) {
  try {
    const v = storage?.getItem(key);
    return v === null || v === undefined ? fallback : v;
  } catch {
    return fallback;
  }
}

function write(storage, key, value) {
  try {
    storage?.setItem(key, String(value));
  } catch {
    /* private mode or a full quota: the choice holds for this visit only */
  }
}

/** The stored choices, each one validated (a hand-edited key falls back). */
export function loadChoices(storage = globalThis.localStorage) {
  const level = read(storage, PUBLIC_KEYS.norm, DEFAULT_LEVEL);
  const volume = Number(read(storage, PUBLIC_KEYS.volume, 1));
  return {
    level: NORM_LEVELS.includes(level) ? level : DEFAULT_LEVEL,
    volume: Number.isFinite(volume) && volume >= 0 && volume <= 1 ? volume : 1,
    muted: read(storage, PUBLIC_KEYS.muted, "0") === "1",
  };
}

export function saveChoices({ level, volume, muted }, storage = globalThis.localStorage) {
  if (level !== undefined) write(storage, PUBLIC_KEYS.norm, level);
  if (volume !== undefined) write(storage, PUBLIC_KEYS.volume, volume);
  if (muted !== undefined) write(storage, PUBLIC_KEYS.muted, muted ? 1 : 0);
}

/**
 * The chain for one element. `apply({ gainDb, level, volume, muted }, snap)`
 * sets both gains (ramped, or at once with `snap`); `ensure()` builds the graph
 * (call it in the play gesture); `wake()` resumes a suspended context.
 */
export function createPublicChain(el, { AudioContextClass } = {}) {
  const AC =
    AudioContextClass ??
    (typeof window !== "undefined" ? window.AudioContext || window.webkitAudioContext : null);
  let ctx = null;
  let norm = null;
  let vol = null;
  let last = { gainDb: null, level: DEFAULT_LEVEL, volume: 1, muted: false };

  function ensure() {
    if (ctx || !AC || !el) return !!ctx;
    try {
      const c = new AC();
      const source = c.createMediaElementSource(el);
      const n = c.createGain();
      const v = c.createGain();
      const limiter = makeLimiter(c);
      source.connect(n);
      n.connect(v);
      v.connect(limiter);
      limiter.connect(c.destination);
      ctx = c;
      norm = n;
      vol = v;
      apply(last, true);
      return true;
    } catch {
      ctx = null;
      return false;
    }
  }

  function apply(next, snap = false) {
    last = { ...last, ...next };
    const n = normalizationGain(last.gainDb, last.level);
    const v = last.muted ? 0 : last.volume;
    if (ctx) {
      const t = ctx.currentTime;
      if (snap) {
        norm.gain.value = n;
        vol.gain.value = v;
      } else {
        norm.gain.setTargetAtTime(n, t, TAU);
        vol.gain.setTargetAtTime(v, t, TAU);
      }
      if (el) el.volume = 1;
    } else if (el) {
      try {
        el.volume = Math.min(1, v * n);
      } catch {
        /* a read-only volume (iOS): the device's buttons carry the level */
      }
    }
  }

  function wake() {
    if (ctx && ctx.state !== "running") {
      try {
        const p = ctx.resume();
        if (p && p.catch) p.catch(() => {});
      } catch {
        /* resumed on the next gesture */
      }
    }
  }

  return {
    ensure,
    apply,
    wake,
    get routed() {
      return !!ctx;
    },
    /** For the benches and the tests: the two gains as they are now. */
    gains() {
      return ctx ? { norm: norm.gain.value, volume: vol.gain.value } : null;
    },
  };
}

/** Why a public route refused (a HEAD's status), in French, and whether a
 *  retry can help. Shared by the play and the download failures. */
export function failureText(status, retryAfter) {
  if (status === 0) return { text: "Pas de connexion au serveur.", retry: true };
  if (status === 404) return { text: "Ce lien n’est plus valide.", retry: false };
  if (status === 403) return { text: "Le téléchargement est désactivé sur ce serveur.", retry: false };
  if (status === 409) return { text: "Ce titre n’est plus sur le serveur.", retry: false };
  if (status === 429) {
    const min = Math.max(1, Math.ceil((Number(retryAfter) || 60) / 60));
    return { text: `Trop de demandes depuis cette connexion. Réessayez dans ${min} min.`, retry: true };
  }
  if (status === 503) return { text: "Le serveur est occupé. Réessayez dans un instant.", retry: true };
  if (status >= 200 && status < 300)
    return { text: "Ce navigateur ne sait pas lire ce titre. Téléchargez-le pour l’écouter.", retry: false };
  return { text: "Lecture impossible pour l’instant.", retry: true };
}

/** HEAD `url` and resolve `{ ok, status, retryAfter }`; never rejects. */
export async function probe(url, fetchImpl = globalThis.fetch) {
  try {
    const r = await fetchImpl(url, { method: "HEAD", cache: "no-store", credentials: "omit" });
    return { ok: r.ok, status: r.status, retryAfter: r.headers.get("Retry-After") };
  } catch {
    return { ok: false, status: 0, retryAfter: null };
  }
}
