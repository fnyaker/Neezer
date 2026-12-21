//! A playlist shared BY LINK, played by the app's own player
//! (`docs/parity/01-playlists.md` row 45; the web reference is
//! `routes/SharedPlaylist.svelte`, `lib/audio/loudness.js`, `publicchain.js`).
//!
//! # Why the app's player, and where the boundary is
//!
//! The phone has ONE audio path: `nz-audio`'s engine, pulled by
//! `nz-droid-audio`, behind ONE Media3 session (the notification, the lock
//! screen, the headset keys, audio focus). A second engine for a public page
//! would be a second output fighting the first for focus, so the page's queue
//! is the player's queue, and the player keeps it APART from the person's own
//! library with three marks:
//!
//! - every row is an [`Entry`] whose `source` is [`SOURCE`], and the queue's
//!   context is `{kind: "shared", id: <hash of the token>}` ([`context_id`]);
//! - the token lives in memory only, in [`Public`], which the [`PublicOpener`]
//!   reads: never in the queue, a context, the database, a log or a file name;
//! - for those rows the player sends NOTHING of the library's: no listen, no
//!   archive ask, no probe, no gain or silence-bounds request, no head, no warm,
//!   no preload of the next row (the web page has one element), no play-cache
//!   copy, no LAN peer, no queue written to disk (the person's own queue stays
//!   the one a restart brings back). The chain is the page's: its own
//!   normalisation level, volume and mute ([`PublicChoices`], the web's
//!   `neezer.public.*`), the limiter, and none of the person's EQ, bass,
//!   balance, speed, trim or crossfade.
//!
//! # The wire
//!
//! `GET /api/shared/playlist/<token>/stream/<mid>?q=OPUS_128`, and
//! `&start=<s>` (two decimals, past 0.5 s) for a seek the bytes already on the
//! device cannot answer — `nz_api::shared_stream_path`, the page's `streamUrl`.
//! Proven against the web's recording by `tests/wire_shared.rs`.

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, RwLock};

use nz_api::ApiError;
use nz_audio::{ByteStream, Lane, SourceError, StreamOpener, StreamReady};
use nz_player::Entry;
use serde::{Deserialize, Serialize};

use super::quality::Normalization;
use super::source::ServerOpener;

/// The queue's context kind while a shared link plays.
pub const KIND: &str = "shared";
/// The `source` of every row of that queue.
pub const SOURCE: &str = "shared";
/// Where the page's choices live (`kv`): the web's `neezer.public.*`.
pub const KEY_CHOICES: &str = "public.choices";

/// `loudness.js#RG_REFERENCE`: Deezer's gain is the track's LOUDNESS, the
/// ReplayGain that normalises it is `-(gain + 18.4)`.
pub const RG_REFERENCE: f64 = 18.4;
/// `loudness.js#GAIN_MIN_DB` / `GAIN_MAX_DB`.
pub const GAIN_MIN_DB: f64 = -24.0;
pub const GAIN_MAX_DB: f64 = 12.0;

/// The level's target offset (`loudness.js#NORM_OFFSET`): 0 / 2 / 5 / 8 dB.
pub fn offset_db(level: Normalization) -> f64 {
    match level {
        Normalization::Off => 0.0,
        Normalization::Low => 2.0,
        Normalization::Medium => 5.0,
        Normalization::High => 8.0,
    }
}

/// `loudness.js#normalizationDb`, number for number: the static gain (dB) for
/// a title of loudness `gain` at `level`; 0 when the level is off or the
/// loudness unknown — a gain is never invented.
pub fn normalization_db(gain: Option<f64>, level: Normalization) -> f64 {
    let Some(gain) = gain.filter(|gain| gain.is_finite()) else {
        return 0.0;
    };
    if level == Normalization::Off {
        return 0.0;
    }
    (-(gain + RG_REFERENCE) + offset_db(level)).clamp(GAIN_MIN_DB, GAIN_MAX_DB)
}

/// `loudness.js#normalizationGain`: the same, as a linear factor.
pub fn normalization_gain(gain: Option<f64>, level: Normalization) -> f64 {
    10f64.powf(normalization_db(gain, level) / 20.0)
}

/// `publicchain.js#LEVEL_LABELS`.
pub fn level_label(level: Normalization) -> &'static str {
    match level {
        Normalization::Off => "Désactivée",
        Normalization::Low => "Faible",
        Normalization::Medium => "Moyenne",
        Normalization::High => "Élevée",
    }
}

/// What the person chose on a public page, kept on THIS device
/// (`publicchain.js#loadChoices`): « Élevée », full volume, sound on by default.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PublicChoices {
    pub level: Normalization,
    /// `0..=1`.
    pub volume: f32,
    pub muted: bool,
}

impl Default for PublicChoices {
    fn default() -> Self {
        Self {
            level: Normalization::High,
            volume: 1.0,
            muted: false,
        }
    }
}

#[derive(Serialize, Deserialize)]
struct StoredChoices {
    #[serde(default)]
    level: Option<String>,
    #[serde(default)]
    volume: Option<f64>,
    #[serde(default)]
    muted: Option<bool>,
}

impl PublicChoices {
    /// The stored choices, each validated: a value out of range (a hand-edited
    /// key, an older build) falls back to its default, as `loadChoices` does.
    pub fn load(kv: &nz_cache::kv::Kv<'_>) -> PublicChoices {
        let Some(stored) = kv.get::<StoredChoices>(KEY_CHOICES) else {
            return PublicChoices::default();
        };
        let fallback = PublicChoices::default();
        PublicChoices {
            level: match stored.level.as_deref() {
                Some(level @ ("off" | "low" | "medium" | "high")) => Normalization::parse(level),
                _ => fallback.level,
            },
            volume: stored
                .volume
                .filter(|volume| volume.is_finite() && (0.0..=1.0).contains(volume))
                .map(|volume| volume as f32)
                .unwrap_or(fallback.volume),
            muted: stored.muted.unwrap_or(fallback.muted),
        }
    }

    pub fn save(&self, kv: &nz_cache::kv::Kv<'_>) {
        let stored = StoredChoices {
            level: Some(self.level.as_str().to_owned()),
            volume: Some(f64::from(self.volume)),
            muted: Some(self.muted),
        };
        if let Err(error) = kv.set(KEY_CHOICES, &stored) {
            tracing::debug!(%error, "public choices not written");
        }
    }

    /// The gain the volume stage holds (`apply`'s `muted ? 0 : volume`).
    pub fn volume_gain(&self) -> f32 {
        if self.muted {
            0.0
        } else {
            self.volume.clamp(0.0, 1.0)
        }
    }

    /// `toggleMute`: a bar at 0 comes back at half, else the mute flips.
    pub fn toggled_mute(self) -> PublicChoices {
        if self.volume <= 0.0 {
            PublicChoices {
                volume: 0.5,
                muted: false,
                ..self
            }
        } else {
            PublicChoices {
                muted: !self.muted,
                ..self
            }
        }
    }

    /// `onVolume`: moving the bar un-mutes.
    pub fn with_volume(self, volume: f32) -> PublicChoices {
        PublicChoices {
            volume: if volume.is_finite() {
                volume.clamp(0.0, 1.0)
            } else {
                self.volume
            },
            muted: false,
            ..self
        }
    }
}

/// Why a public route refused, in French, and whether « Réessayer » can help
/// (`publicchain.js#failureText`, sentence for sentence). `status` 0 is a link
/// that did not answer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PublicFailure {
    pub text: String,
    pub retry: bool,
}

pub fn failure_text(status: u16, retry_after: Option<u32>) -> PublicFailure {
    let (text, retry) = match status {
        0 => ("Pas de connexion au serveur.".to_owned(), true),
        404 => ("Ce lien n’est plus valide.".to_owned(), false),
        403 => (
            "Le téléchargement est désactivé sur ce serveur.".to_owned(),
            false,
        ),
        409 => ("Ce titre n’est plus sur le serveur.".to_owned(), false),
        429 => {
            let seconds = retry_after.filter(|seconds| *seconds > 0).unwrap_or(60);
            let minutes = seconds.div_ceil(60).max(1);
            (
                format!("Trop de demandes depuis cette connexion. Réessayez dans {minutes} min."),
                true,
            )
        }
        503 => (
            "Le serveur est occupé. Réessayez dans un instant.".to_owned(),
            true,
        ),
        200..=299 => (
            "Ce titre ne peut pas être lu. Téléchargez-le pour l’écouter.".to_owned(),
            false,
        ),
        _ => ("Lecture impossible pour l’instant.".to_owned(), true),
    };
    PublicFailure { text, retry }
}

/// The status a failed public request stands for (`failure_text`'s input):
/// the client types its answers, the page reads a bare status.
pub fn status_of(error: &ApiError) -> (u16, Option<u32>) {
    match error {
        ApiError::Offline | ApiError::Certificate { .. } => (0, None),
        ApiError::Http {
            status,
            retry_after,
            ..
        } => (*status, *retry_after),
        ApiError::NotReady { .. } | ApiError::Conflict { .. } => (409, None),
        ApiError::Busy { retry_after } => (503, Some(*retry_after)),
        ApiError::Provider { status, .. } => (*status, None),
        ApiError::Unauthorized | ApiError::RemoteEnded { .. } => (403, None),
        ApiError::Decode(_) | ApiError::Invalid(_) => (500, None),
    }
}

/// The context id of a shared page: `shared-<hash of the token>`. FNV-1a, 64
/// bits — a name, never a security decision; the token itself never leaves
/// [`Public`].
pub fn context_id(token: &str) -> String {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in token.as_bytes() {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    format!("{KIND}-{hash:016x}")
}

/// The queue id of a shared title: its `mid`, behind a prefix no library id
/// carries. The row is then a stranger to everything keyed by a track id on
/// this device — the play cache, the downloads, the heads, the likes, the
/// spool files, a LAN peer's catalogue — even when the person owns the same
/// Deezer title under that very number.
pub const ID_PREFIX: &str = "shared_";

pub fn queue_id(mid: &str) -> String {
    format!("{ID_PREFIX}{mid}")
}

/// The `mid` a queue id stands for, when it is a shared title's.
pub fn mid_of(id: &str) -> Option<&str> {
    id.strip_prefix(ID_PREFIX).filter(|mid| !mid.is_empty())
}

/// Whether a link's token can name a capability at all: what the server
/// mints is URL-safe (`secrets.token_urlsafe` and an HMAC, joined by a dot),
/// so anything else — a pasted fragment, a stray `/` — is refused here, before
/// a request, as the page refuses a dead link. Never logged.
pub fn valid_token(token: &str) -> bool {
    (16..=128).contains(&token.len())
        && token
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'-' | b'.'))
}

/// Whether a queued row is a shared link's.
pub fn is_public(entry: &Entry) -> bool {
    entry.source.as_deref() == Some(SOURCE) || mid_of(&entry.id).is_some()
}

/// The shared link the player is holding: its capability and each title's
/// loudness, in memory only. Replaced by the next shared page played, kept
/// while the person plays their own music (a row of the shared queue still
/// in the queue may come back).
#[derive(Debug, Clone, Default)]
pub struct Public {
    pub(crate) token: String,
    pub(crate) context: String,
    /// `mid → gain` (the payload's loudness) for every row the page queued.
    pub(crate) gains: HashMap<String, Option<f64>>,
    /// The last refusal of one of its streams, with whether a retry can help:
    /// what the page says under its list.
    pub(crate) failure: Option<PublicFailure>,
}

impl Public {
    pub(crate) fn holds(&self, mid: &str) -> bool {
        self.gains.contains_key(mid)
    }
}

/// The shared state the player, its opener and the FFI read.
pub type PublicSlot = Arc<RwLock<Option<Public>>>;

pub(crate) fn read(slot: &PublicSlot) -> std::sync::RwLockReadGuard<'_, Option<Public>> {
    slot.read().unwrap_or_else(|err| err.into_inner())
}

pub(crate) fn write(slot: &PublicSlot) -> std::sync::RwLockWriteGuard<'_, Option<Public>> {
    slot.write().unwrap_or_else(|err| err.into_inner())
}

/// The engine's opener, with a shared link's titles in FRONT of everything
/// else: a row the [`Public`] holds goes to its capability URL, on the lane
/// the engine asked, and never to the play cache, a download, the RAM slot or
/// a LAN peer (which serve the person's library, not this link). Every other
/// row goes to `inner` unchanged.
pub struct PublicOpener {
    public: PublicSlot,
    server: Arc<ServerOpener>,
    inner: Arc<dyn StreamOpener>,
}

impl PublicOpener {
    pub fn new(
        public: PublicSlot,
        server: Arc<ServerOpener>,
        inner: Arc<dyn StreamOpener>,
    ) -> Arc<PublicOpener> {
        Arc::new(PublicOpener {
            public,
            server,
            inner,
        })
    }

    /// `None`: not a shared title, `inner` serves it. `Some(None)`: a shared
    /// title whose link this player no longer holds (a row a remote command
    /// carried in): refused as the page refuses a dead link.
    fn token_for(&self, id: &str) -> Option<Option<(String, String)>> {
        let mid = mid_of(id)?;
        Some(
            read(&self.public)
                .as_ref()
                .filter(|public| public.holds(mid))
                .map(|public| (public.token.clone(), mid.to_owned())),
        )
    }
}

impl StreamOpener for PublicOpener {
    fn open(
        &self,
        id: &str,
        quality: nz_audio::Quality,
        start: Option<f64>,
        from_byte: Option<u64>,
        lane: Lane,
    ) -> Result<Box<dyn ByteStream>, SourceError> {
        let Some(held) = self.token_for(id) else {
            return self.inner.open(id, quality, start, from_byte, lane);
        };
        let Some((token, mid)) = held else {
            return Err(SourceError::Message(failure_text(404, None).text));
        };
        match self
            .server
            .open_shared(&token, &mid, start, from_byte, lane)
        {
            Ok(body) => {
                if let Some(public) = write(&self.public).as_mut() {
                    public.failure = None;
                }
                Ok(body)
            }
            Err(super::source::SharedOpen::Closed(cause)) => Err(cause),
            Err(super::source::SharedOpen::Refused(error)) => {
                let (status, retry_after) = status_of(&error);
                let failure = failure_text(status, retry_after);
                tracing::debug!(status, "a shared title refused");
                let cause = SourceError::Message(failure.text.clone());
                if let Some(public) = write(&self.public).as_mut() {
                    public.failure = Some(failure);
                }
                self.server.failures().record(id, cause.clone());
                Err(cause)
            }
        }
    }

    /// A shared title is asked as the page asks it: a seek the bytes on the
    /// device cannot answer is ONE request from there (`&start=`), never a
    /// `/ready` poll on a library route the link does not open.
    fn ready(&self, id: &str, quality: nz_audio::Quality) -> Result<StreamReady, SourceError> {
        if mid_of(id).is_some() {
            return Ok(StreamReady {
                offset: true,
                ..StreamReady::default()
            });
        }
        self.inner.ready(id, quality)
    }

    fn local(&self, id: &str, quality: nz_audio::Quality) -> Option<PathBuf> {
        if mid_of(id).is_some() {
            return None;
        }
        self.inner.local(id, quality)
    }

    fn memory(&self, id: &str, quality: nz_audio::Quality) -> Option<Arc<[u8]>> {
        if mid_of(id).is_some() {
            return None;
        }
        self.inner.memory(id, quality)
    }

    fn shutdown(&self) {
        self.inner.shutdown();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The web's numbers (`webapp/test/sharedplaylist/run.mjs`, `share/run.mjs`):
    /// a title of gain −6.2 dB is −(−6.2 + 18.4) + 8 = −4.2 dB at « Élevée »,
    /// 0 dB at « Désactivée », and the other two offsets.
    #[test]
    fn the_gain_is_the_web_pages_to_the_decimal() {
        let close = |a: f64, b: f64| (a - b).abs() < 1e-9;
        assert!(close(
            normalization_db(Some(-6.2), Normalization::High),
            -4.2
        ));
        assert!(close(
            normalization_db(Some(-6.2), Normalization::Medium),
            -7.2
        ));
        assert!(close(
            normalization_db(Some(-6.2), Normalization::Low),
            -10.2
        ));
        assert_eq!(normalization_db(Some(-6.2), Normalization::Off), 0.0);
        // Deezer gain 0 (a loud master): −18.4 at « off »'s formula, −10.4 high.
        assert!(close(
            normalization_db(Some(0.0), Normalization::High),
            -10.4
        ));
        // The clamp: a very quiet title is lifted 12 dB at most, a very loud
        // one cut 24 dB at most.
        assert_eq!(normalization_db(Some(-40.0), Normalization::High), 12.0);
        assert_eq!(normalization_db(Some(30.0), Normalization::Low), -24.0);
        // Unknown loudness is never normalised.
        assert_eq!(normalization_db(None, Normalization::High), 0.0);
        assert_eq!(normalization_db(Some(f64::NAN), Normalization::High), 0.0);
        // The linear factor the GainNode holds: 10^(−4.2/20).
        assert!((normalization_gain(Some(-6.2), Normalization::High) - 0.616_595).abs() < 1e-6);
        assert_eq!(normalization_gain(None, Normalization::High), 1.0);
    }

    /// The engine computes the same gain the page does: `nz-audio`'s own
    /// `gain_db` agrees with `loudness.js` for every level.
    #[test]
    fn the_engine_applies_the_same_gain() {
        for level in [
            Normalization::Off,
            Normalization::Low,
            Normalization::Medium,
            Normalization::High,
        ] {
            for gain in [-40.0, -12.0, -6.2, 0.0, 3.5, 30.0] {
                let engine = nz_audio::gain_db(Some(gain as f32), level.audio());
                let page = normalization_db(Some(gain), level);
                assert!(
                    (engine - page).abs() < 1e-5,
                    "{level:?} {gain}: {engine} vs {page}"
                );
            }
        }
    }

    #[test]
    fn a_refusal_says_what_the_page_says() {
        assert_eq!(failure_text(0, None).text, "Pas de connexion au serveur.");
        assert!(failure_text(0, None).retry);
        assert_eq!(failure_text(404, None).text, "Ce lien n’est plus valide.");
        assert!(!failure_text(404, None).retry);
        assert_eq!(
            failure_text(403, None).text,
            "Le téléchargement est désactivé sur ce serveur."
        );
        assert_eq!(
            failure_text(409, None).text,
            "Ce titre n’est plus sur le serveur."
        );
        assert!(!failure_text(409, None).retry);
        // `Math.ceil((Number(retryAfter) || 60) / 60)`, at least 1.
        assert_eq!(
            failure_text(429, Some(125)).text,
            "Trop de demandes depuis cette connexion. Réessayez dans 3 min."
        );
        assert_eq!(
            failure_text(429, None).text,
            "Trop de demandes depuis cette connexion. Réessayez dans 1 min."
        );
        assert!(failure_text(429, Some(5)).retry);
        assert_eq!(
            failure_text(503, None).text,
            "Le serveur est occupé. Réessayez dans un instant."
        );
        assert_eq!(
            failure_text(500, None).text,
            "Lecture impossible pour l’instant."
        );
        assert!(failure_text(500, None).retry);
        // How the client's typed answers map onto the page's statuses.
        assert_eq!(status_of(&ApiError::Offline), (0, None));
        assert_eq!(
            status_of(&ApiError::Http {
                status: 429,
                message: String::new(),
                code: None,
                retry_after: Some(90),
            }),
            (429, Some(90))
        );
        assert_eq!(status_of(&ApiError::NotReady { retry_after: 2 }).0, 409);
    }

    #[test]
    fn the_choices_default_to_high_and_validate_what_is_stored() {
        let choices = PublicChoices::default();
        assert_eq!(choices.level, Normalization::High);
        assert_eq!(choices.volume, 1.0);
        assert!(!choices.muted);
        // `toggleMute`: at 0 the bar comes back at half.
        let silent = PublicChoices::default().with_volume(0.0);
        assert_eq!(silent.toggled_mute().volume, 0.5);
        assert!(!silent.toggled_mute().muted);
        let muted = PublicChoices::default().toggled_mute();
        assert!(muted.muted);
        assert_eq!(muted.volume_gain(), 0.0);
        // Moving the bar un-mutes; a value out of range is clamped.
        let moved = muted.with_volume(1.7);
        assert!(!moved.muted);
        assert_eq!(moved.volume, 1.0);

        let dir = std::env::temp_dir().join(format!("nz-public-choices-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).expect("a dir");
        let cache = nz_cache::Cache::open(&dir).expect("a cache");
        assert_eq!(PublicChoices::load(&cache.kv()), PublicChoices::default());
        let chosen = PublicChoices {
            level: Normalization::Off,
            volume: 0.5,
            muted: true,
        };
        chosen.save(&cache.kv());
        assert_eq!(PublicChoices::load(&cache.kv()), chosen);
        // A hand-edited key falls back, field by field.
        cache
            .kv()
            .set(
                KEY_CHOICES,
                &serde_json::json!({"level": "loud", "volume": 4.0}),
            )
            .expect("written");
        assert_eq!(PublicChoices::load(&cache.kv()), PublicChoices::default());
        drop(cache);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn the_context_names_the_page_never_the_token() {
        let id = context_id("BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk");
        assert!(id.starts_with("shared-"));
        assert_eq!(id.len(), "shared-".len() + 16);
        assert!(!id.contains("BJCL"));
        assert_ne!(id, context_id("BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wl"));
        assert_eq!(id, context_id("BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk"));
    }

    #[test]
    fn a_token_is_checked_before_any_request() {
        assert!(valid_token("BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk"));
        assert!(!valid_token(""));
        assert!(!valid_token("short"));
        assert!(!valid_token("BJCLrwAFYqQGqHgK/../../api/me"));
        assert!(!valid_token(
            "BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk?x=1"
        ));
        assert!(!valid_token(&"a".repeat(129)));
    }

    #[test]
    fn a_shared_row_is_a_stranger_to_the_library() {
        assert_eq!(queue_id("3000000"), "shared_3000000");
        assert_eq!(mid_of("shared_3000000"), Some("3000000"));
        assert_eq!(mid_of("3000000"), None);
        assert_eq!(mid_of("shared_"), None);
        let entry = Entry {
            id: queue_id("3000000"),
            ..Entry::default()
        };
        assert!(is_public(&entry));
        assert!(!is_public(&Entry {
            id: "3000000".into(),
            ..Entry::default()
        }));
    }

    #[test]
    fn the_stream_path_is_the_pages() {
        assert_eq!(
            nz_api::shared_stream_path("tok", "3000000", None),
            "/shared/playlist/tok/stream/3000000?q=OPUS_128"
        );
        // A seek past half a second asks from there, two decimals.
        assert_eq!(
            nz_api::shared_stream_path("tok", "3000000", Some(164.964)),
            "/shared/playlist/tok/stream/3000000?q=OPUS_128&start=164.96"
        );
        // Under half a second the page plays from the start.
        assert_eq!(
            nz_api::shared_stream_path("tok", "3000000", Some(0.4)),
            "/shared/playlist/tok/stream/3000000?q=OPUS_128"
        );
        assert_eq!(
            nz_api::shared_download_path("tok/en", "a b"),
            "/shared/playlist/tok%2Fen/download/a%20b"
        );
    }
}
