//! **The head of the next title: a tap sounds at once** — the SPA's
//! `lib/playcache.js#prefetchHead` and `Player.svelte#startHeadHandover`,
//! ported (`docs/agents/playback.md`, *A tap on a track whose head is on the
//! device makes a sound at once*).
//!
//! The head is the track's first [`HEAD_SECONDS`], Opus 64, as ONE finished
//! file (`GET /api/stream/<id>/head`, `webui#stream_head`): ~48 KB on real
//! music, where the whole FLAC is 20–60 MB and cannot arrive at all on a slow
//! link. Two halves:
//!
//! - **The warmer asks for it first** (`warm.rs`), for the NEXT row only,
//!   before that row's whole file, on the `Prefetch` lane (`X-NS-Background`,
//!   held back while a `User` request is in flight) — skipped when the row is
//!   already on the device (a download, a complete play-cache file) or its head
//!   already is. A `503` (not archived yet) is silently skipped: the whole-file
//!   fetch that follows is what queues the archive. A body that is not Ogg is
//!   never stored.
//! - **A cold tap plays it** (`Player::load`): a row that starts from silence
//!   with nothing better on the device starts on the head, and the engine opens
//!   the rest at [`HANDOVER_S`] (`?start=5.700`, the web's `HEAD_SECONDS -
//!   HEAD_SWITCH_AHEAD`) and hands over in the same buffer
//!   (`nz_audio::Engine::load_head`). No hand-over within [`HANDOVER_WAIT`]
//!   keeps the head to its end, which continues at the same point; a seek past
//!   [`SEEK_LEAVES_S`] leaves it at once; a new row drops it.
//!
//! **Stored like the web stores it**: in the play cache (its cap, its LRU, its
//! size in Réglages), under a key of its own — `head:<id>` — which no row is
//! ever named, so the play cache can never hand a six-second file out as the
//! track (the web's `HEAD:<q>:6` quality tag does the same job).

use std::sync::Arc;

/// `playcache.js#HEAD_SECONDS`: what the server's `/head` holds.
pub(crate) const HEAD_SECONDS: f64 = 6.0;
/// Where the head hands over: `HEAD_SECONDS - HEAD_SWITCH_AHEAD` (0.3 s), so
/// the rest is opened at the same `?start=` the web opens it at.
pub(crate) const HANDOVER_S: f64 = HEAD_SECONDS - 0.3;
/// A seek past this leaves the head for the stream at the target at once
/// (`performSeek`: `t > HEAD_SECONDS - 0.5`).
pub(crate) const SEEK_LEAVES_S: f64 = HEAD_SECONDS - 0.5;
/// The rest not queued by then: abandoned, the head plays to its end
/// (`startHeadHandover`'s 8 s).
pub(crate) const HANDOVER_WAIT: std::time::Duration = std::time::Duration::from_secs(8);
/// The rung the server encodes a head at (`HEAD_KBPS`).
pub(crate) const HEAD_QUALITY: nz_api::Quality = nz_api::Quality::Opus64;
/// A head is ~48 KB; anything far larger is not one (a misrouted answer) and
/// is never kept.
const HEAD_MAX_BYTES: usize = 512 * 1024;

/// The play-cache key of `id`'s head: never a row's name.
pub(crate) fn key(id: &str) -> nz_model::TrackId {
    nz_model::TrackId::new(format!("head:{id}"))
}

/// Whether `id`'s head is on the device (no recency change).
pub(crate) fn cached(cache: &nz_cache::Cache, id: &str) -> bool {
    cache.play_cache().contains(&key(id), HEAD_QUALITY)
}

/// `id`'s head, read once (it bumps its recency, as `getCachedHeadURL`
/// does), or `None` when there is none or it is not an Ogg file.
pub(crate) fn read(cache: &nz_cache::Cache, id: &str) -> Option<Arc<[u8]>> {
    let path = cache
        .play_cache()
        .lookup(&key(id), HEAD_QUALITY)
        .ok()
        .flatten()?;
    let bytes = std::fs::read(path).ok()?;
    (is_ogg(&bytes) && bytes.len() <= HEAD_MAX_BYTES).then(|| Arc::from(bytes))
}

/// `playcache.js#isOgg`: an Ogg stream or nothing.
pub(crate) fn is_ogg(bytes: &[u8]) -> bool {
    bytes.starts_with(b"OggS")
}

/// What one ask for a head came to.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Fetched {
    /// Kept on the device, this many bytes.
    Kept(u64),
    /// Not kept: a refusal (the `503` of a title not archived yet), a body that
    /// is not a head, the plan moving on. Never retried: a head is a shortcut.
    Missed,
    /// The link is gone (offline): the warmer stops as it does for a file.
    Offline,
}

/// `prefetchHead`: one `GET /api/stream/<id>/head` on `lane`, the body read
/// while `current()` holds, kept only when it is an Ogg file of a head's size.
pub(crate) async fn fetch(
    api: &nz_api::Api,
    cache: &nz_cache::Cache,
    id: &str,
    lane: nz_api::Lane,
    current: &impl Fn() -> bool,
) -> Fetched {
    let track = nz_api::TrackId::from(id);
    let mut response = match api.stream_head(lane, &track).await {
        Ok(response) => response,
        Err(nz_api::ApiError::Offline) => return Fetched::Offline,
        // 503 + Retry-After is the server saying « not archived yet »: the
        // whole-file fetch that follows queues the archive, and the next pass
        // has a head. Anything else is a missed head.
        Err(_) => return Fetched::Missed,
    };
    if response.status != 200 {
        return Fetched::Missed;
    }
    let mut body: Vec<u8> = Vec::with_capacity(64 * 1024);
    loop {
        if !current() {
            return Fetched::Missed;
        }
        match response.chunk().await {
            Ok(Some(chunk)) => {
                if body.len() + chunk.len() > HEAD_MAX_BYTES {
                    return Fetched::Missed;
                }
                body.extend_from_slice(&chunk);
            }
            Ok(None) => break,
            Err(nz_api::ApiError::Offline) => return Fetched::Offline,
            Err(_) => return Fetched::Missed,
        }
    }
    // An Ogg stream or nothing: a proxy's page, a stale route, a bench that
    // fakes the whole-file stream must never be stored as a head, or the
    // player would play a six-second file as the track.
    if body.is_empty() || !is_ogg(&body) || !current() {
        return Fetched::Missed;
    }
    match store(cache, id, &body) {
        true => Fetched::Kept(body.len() as u64),
        false => Fetched::Missed,
    }
}

/// Publishes `bytes` as `id`'s head in the play cache (reserved, written,
/// completed — a crash in between leaves a reservation, never a half head),
/// then holds the cap.
pub(crate) fn store(cache: &nz_cache::Cache, id: &str, bytes: &[u8]) -> bool {
    let play_cache = cache.play_cache();
    let key = key(id);
    let Ok(reserved) = play_cache.reserve(&key, HEAD_QUALITY) else {
        return false;
    };
    if std::fs::write(&reserved, bytes).is_err() {
        let _ = std::fs::remove_file(&reserved);
        return false;
    }
    if play_cache
        .complete(&key, HEAD_QUALITY, bytes.len() as u64)
        .is_err()
    {
        return false;
    }
    let cap = cache
        .kv()
        .get::<i64>(nz_offline::PLAY_CACHE_CAP_KEY)
        .filter(|cap| *cap > 0)
        .unwrap_or(nz_offline::DEFAULT_PLAY_CACHE_CAP);
    let _ = play_cache.evict_to(cap);
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The web's numbers: the rest opens at 5.7 s, a seek past 5.5 s leaves.
    #[test]
    fn the_hand_over_points_are_the_webs() {
        assert!((HANDOVER_S - 5.7).abs() < 1e-9);
        assert!((SEEK_LEAVES_S - 5.5).abs() < 1e-9);
        assert_eq!(HANDOVER_WAIT.as_secs(), 8);
    }

    /// A head never shares a name with a row (the play cache must never hand
    /// it out as the track), and only an Ogg body is one.
    #[test]
    fn a_head_has_its_own_key_and_must_be_ogg() {
        assert_eq!(key("3000168").as_str(), "head:3000168");
        assert_ne!(key("3000168").as_str(), "3000168");
        assert!(is_ogg(b"OggS\0\x02"));
        assert!(!is_ogg(b"fLaC\0\0"));
        assert!(!is_ogg(b"<html>"));
    }
}
