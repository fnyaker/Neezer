//! The admin screens' payloads: users and invitations, the analysis/genre
//! workers, the auto-match, and the replacement sheet.
//!
//! Everything here is behind `@admin_required` on the server except the
//! replacement sheet, so the desktop shows these screens to an admin only —
//! and the server refuses anyway.

use serde::{Deserialize, Deserializer, Serialize};
use std::collections::BTreeMap;

use crate::ids::{ArtistId, UserId};

/// A moment a job reports (`started`, `finished`, `at`), as Unix seconds.
///
/// The server stamps most of its jobs with `now().isoformat()` — NAIVE local
/// time, `"2026-11-01T17:14:55"` — and a few with a number, and a job that never
/// ran says `null`. The first version of these models read an integer only, so
/// every screen whose job had run once answered « Erreur interne : invalid type:
/// string "2026-11-01T17:14:55", expected i64 » (Voisins sonores, on the
/// phone, 2026-12-17) while the fixtures, taken from a server that had never run
/// anything, were all `null`. Anything unreadable is `None`: a stamp is a label,
/// never a reason to lose the whole payload. A text with no zone is read as UTC:
/// it is the server's own clock, good to order and to age, not an absolute time.
fn stamp<'de, D: Deserializer<'de>>(deserializer: D) -> Result<Option<i64>, D::Error> {
    let value = serde_json::Value::deserialize(deserializer)?;
    Ok(match value {
        serde_json::Value::Number(number) => number
            .as_i64()
            .or_else(|| number.as_f64().filter(|f| f.is_finite()).map(|f| f as i64)),
        serde_json::Value::String(text) => parse_stamp(&text),
        _ => None,
    })
}

/// `"1700000000"`, `"2026-11-01T17:14:55"`, `"2026-11-01 17:14:55.123456"`,
/// `"2026-11-01T17:14:55Z"`, `"2026-11-01T19:14:55+02:00"` → Unix seconds.
fn parse_stamp(text: &str) -> Option<i64> {
    let text = text.trim();
    if let Ok(seconds) = text.parse::<i64>() {
        return Some(seconds);
    }
    let (date, rest) = text.split_once(['T', ' '])?;
    let mut parts = date.split('-');
    let year: i64 = parts.next()?.parse().ok()?;
    let month: i64 = parts.next()?.parse().ok()?;
    let day: i64 = parts.next()?.parse().ok()?;
    if parts.next().is_some() || !(1..=12).contains(&month) || !(1..=31).contains(&day) {
        return None;
    }
    // The clock, then an optional zone: `Z`, `+hh:mm`, `-hh:mm`.
    let (clock, offset) = match rest.find(['Z', 'z', '+', '-']) {
        Some(at) => {
            let (clock, zone) = rest.split_at(at);
            let sign = match zone.as_bytes()[0] {
                b'+' => 1,
                b'-' => -1,
                _ => 0,
            };
            let digits = zone.get(1..).unwrap_or("").replace(':', "");
            let shifted = if sign == 0 || digits.len() < 4 {
                0
            } else {
                let hours: i64 = digits.get(0..2)?.parse().ok()?;
                let minutes: i64 = digits.get(2..4)?.parse().ok()?;
                sign * (hours * 3600 + minutes * 60)
            };
            (clock, shifted)
        }
        None => (rest, 0),
    };
    let mut clock = clock.split(':');
    let hour: i64 = clock.next()?.parse().ok()?;
    let minute: i64 = clock.next()?.parse().ok()?;
    let second: i64 = clock
        .next()
        .map(|part| part.split('.').next().unwrap_or("0"))
        .map_or(Some(0), |part| part.parse().ok())?;
    if !(0..24).contains(&hour) || !(0..60).contains(&minute) || !(0..61).contains(&second) {
        return None;
    }
    Some(days_from_civil(year, month, day) * 86_400 + hour * 3600 + minute * 60 + second - offset)
}

/// Days since 1970-01-01 of a proleptic Gregorian date (Howard Hinnant's algorithm).
fn days_from_civil(year: i64, month: i64, day: i64) -> i64 {
    let year = if month <= 2 { year - 1 } else { year };
    let era = year.div_euclid(400);
    let year_of_era = year - era * 400;
    let day_of_year = (153 * (month + if month > 2 { -3 } else { 9 }) + 2) / 5 + day - 1;
    let day_of_era = year_of_era * 365 + year_of_era / 4 - year_of_era / 100 + day_of_year;
    era * 146_097 + day_of_era - 719_468
}

/// One account in `/api/admin/users`.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct AdminUser {
    pub id: UserId,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub admin: bool,
    #[serde(default)]
    pub disabled: bool,
    /// The jukebox role (Subsonic's own).
    #[serde(default)]
    pub jukebox: bool,
    #[serde(default)]
    pub last_login: Option<String>,
    #[serde(default)]
    pub mail: Option<String>,
    /// Where the person's onboarding stands.
    #[serde(default)]
    pub onboarding: Option<String>,
}

/// `/api/admin/users?q=&after=&limit=` — one page of accounts.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct AdminUsers {
    #[serde(default)]
    pub users: Vec<AdminUser>,
    #[serde(default)]
    pub total: u32,
    /// The keyset cursor of the next page, `null` on the last one.
    #[serde(default)]
    pub next: Option<serde_json::Value>,
}

/// One invitation in `/api/admin/invites`.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct AdminInvite {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub note: Option<String>,
    #[serde(default)]
    pub created: Option<String>,
    #[serde(default)]
    pub expires: Option<String>,
    /// `"pending"`, `"used"`, `"expired"`, `"revoked"`.
    #[serde(default)]
    pub state: String,
    #[serde(default)]
    pub created_by: Option<String>,
    #[serde(default)]
    pub used_by: Option<String>,
    #[serde(default)]
    pub used_at: Option<String>,
}

/// `/api/admin/invites?state=&limit=&after_created=&after_id=`.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct AdminInvites {
    #[serde(default)]
    pub invites: Vec<AdminInvite>,
    /// The keyset cursor of the next page (`after_created` + `after_id`).
    #[serde(default)]
    pub next: Option<serde_json::Value>,
}

/// A background job's progress, as every long worker reports it.
///
/// `/api/analysis/backfill`, `/api/genre/embed`, `/api/similar/rebuild`,
/// `/api/enrich/backfill`, `/api/credits/backfill` and `/api/archive/migrate`
/// share this body; each fills the counters it has.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct JobStatus {
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub scanned: u32,
    #[serde(default)]
    pub done: u32,
    #[serde(default)]
    pub failed: u32,
    #[serde(default)]
    pub skipped: u32,
    #[serde(default)]
    pub total: u32,
    /// Unix seconds, `null` before the run started.
    #[serde(default, deserialize_with = "stamp")]
    pub started: Option<i64>,
    #[serde(default, deserialize_with = "stamp")]
    pub finished: Option<i64>,
    #[serde(default)]
    pub error: Option<String>,
    /// Why each failure failed: the CAUSE, counted (rule 2 forbids a bare count).
    #[serde(default)]
    pub failure_reasons: BTreeMap<String, u32>,
    /// The failures' own rows, which the screen lists.
    #[serde(default)]
    pub failures: Vec<serde_json::Value>,
}

/// `/api/analysis/backfill` — the measure-all job (tempo, style, vectors).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct AnalysisBackfill {
    #[serde(flatten)]
    pub job: JobStatus,
    #[serde(default)]
    pub force: bool,
    #[serde(default)]
    pub workers: u32,
    #[serde(default)]
    pub workers_setting: u32,
    #[serde(default)]
    pub workers_auto: u32,
    #[serde(default)]
    pub embed_done: u32,
    /// The stage the job is in (`"measure"`, `"embed"`, …).
    #[serde(default)]
    pub stage: Option<String>,
    #[serde(default)]
    pub mode: Option<String>,
    /// Paused asks the job to stop at the next track (rule 1).
    #[serde(default)]
    pub paused: Option<bool>,
    #[serde(default)]
    pub cancel: bool,
}

/// The nightly analysis window.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct AnalysisSchedule {
    #[serde(default)]
    pub enabled: bool,
    /// `HH:MM`, server local time.
    #[serde(default)]
    pub at: String,
    /// How long the window may run.
    #[serde(default)]
    pub hours: u32,
}

/// `/api/analysis/plan` — what is out of date, and where the measuring happens.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct AnalysisPlan {
    /// `"server"`, `"client"` or `"off"`: who measures.
    #[serde(default)]
    pub r#where: String,
    #[serde(default)]
    pub version: u32,
    #[serde(default)]
    pub total: u32,
    #[serde(default)]
    pub todo: u32,
    #[serde(default)]
    pub stale_measure: u32,
    #[serde(default)]
    pub stale_embed: u32,
    #[serde(default)]
    pub stale_decide: u32,
    #[serde(default)]
    pub unmeasured: u32,
    #[serde(default)]
    pub current: u32,
    /// The extractor version the library was measured with.
    #[serde(default)]
    pub embed_version: u32,
    /// The frozen ONNX extractor is installed.
    #[serde(default)]
    pub extractor: bool,
    #[serde(default)]
    pub schedule: AnalysisSchedule,
}

/// `/api/analysis/todo?limit=&embed=&after=` — the next tracks a CLIENT should
/// measure (client-side analysis, D16).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct AnalysisTodo {
    #[serde(default)]
    pub tracks: Vec<serde_json::Value>,
    /// The keyset cursor of the next page.
    #[serde(default)]
    pub next: Option<String>,
    /// How many seconds of audio the pending tempo work represents.
    #[serde(default)]
    pub tempo_seconds: u64,
    #[serde(default)]
    pub spectral_seconds: u64,
    #[serde(default)]
    pub version: u32,
    #[serde(default)]
    pub extractor: Option<String>,
}

/// `/api/explorer` — the background explorer's switches and counters.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Explorer {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub archive: bool,
    #[serde(default)]
    pub running: bool,
    /// Why it waits, as a word (`listening`, `download`, `load`), `null` when
    /// it does not (`explorer.py`'s `throttle.reason`). A string, never a
    /// boolean: a `bool` refused the whole status while it was paused.
    #[serde(default)]
    pub paused: Option<String>,
    #[serde(default)]
    pub pool: u32,
    #[serde(default)]
    pub pool_now: u32,
    #[serde(default)]
    pub rejected_total: u32,
    #[serde(default)]
    pub last: Option<serde_json::Value>,
    #[serde(default)]
    pub last_error: Option<String>,
}

/// `/api/automatch` — the audio auto-match's switch and last run.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Automatch {
    #[serde(default)]
    pub available: bool,
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub switched_off: bool,
    #[serde(default)]
    pub youtube: bool,
    /// The similarity a match must reach to be applied.
    #[serde(default)]
    pub threshold: f64,
    #[serde(default)]
    pub job: Option<serde_json::Value>,
    #[serde(default)]
    pub last: Option<serde_json::Value>,
    #[serde(default)]
    pub recent: Vec<serde_json::Value>,
}

/// `/api/credits/backfill` — the credits/enrich workers' counters.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct CreditsBackfill {
    #[serde(flatten)]
    pub job: JobStatus,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub tracks: u32,
    #[serde(default)]
    pub completed: bool,
    #[serde(default)]
    pub counts: BTreeMap<String, u32>,
}

/// `/api/enrich/backfill` — the MusicBrainz facts' coverage.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct EnrichStatus {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub acoustid: bool,
    #[serde(default, deserialize_with = "stamp")]
    pub started: Option<i64>,
    #[serde(default)]
    pub coverage: EnrichCoverage,
}

/// How much of the library the enrichment has covered.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct EnrichCoverage {
    #[serde(default)]
    pub tried: u32,
    #[serde(default)]
    pub untried: u32,
    #[serde(default)]
    pub found: BTreeMap<String, u32>,
    #[serde(default)]
    pub status: BTreeMap<String, u32>,
}

/// `/api/similar/rebuild` — the neighbours index's state.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct SimilarStatus {
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub tracks: u32,
    #[serde(default, deserialize_with = "stamp")]
    pub started: Option<i64>,
    /// When the index was last rebuilt (Unix seconds).
    #[serde(default, deserialize_with = "stamp")]
    pub at: Option<i64>,
}

/// `/api/genre/status` — the vocabulary, its counts and its archetypes.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreStatus {
    /// The archetypes a tag may be given (`"groove"`, `"voice"`, …).
    #[serde(default)]
    pub archetypes: Vec<String>,
    /// `{genre name: how many library tracks carry it}`.
    #[serde(default)]
    pub counts: BTreeMap<String, u32>,
    /// How many tracks carry a hand label.
    #[serde(default)]
    pub labelled: u32,
    /// The trained head, `null` when nobody has trained one yet.
    #[serde(default)]
    pub model: Option<serde_json::Value>,
    /// The tag vocabulary, with each tag's colour and archetype.
    #[serde(default)]
    pub tags: Vec<GenreNode>,
    /// The frozen ONNX extractor's own state.
    #[serde(default)]
    pub extractor: ExtractorInfo,
}

/// Whether the frozen ONNX extractor is installed, and what it is.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ExtractorInfo {
    #[serde(default)]
    pub available: bool,
    /// The vector's dimension.
    #[serde(default)]
    pub dim: u32,
    /// The model file in place, `null` when it is not: `{filename, size,
    /// source}` (`embedding.model_info()`). A bare file name (what this field
    /// was first typed as) still reads, so an older copy on disk keeps working;
    /// the object refused the WHOLE `/genre/status` as soon as an extractor was
    /// installed.
    #[serde(default, deserialize_with = "extractor_model")]
    pub model: Option<ExtractorModel>,
    /// Where the model would come from, when it has to be fetched.
    #[serde(default)]
    pub model_url: Option<String>,
    /// The ONNX runtime is installed (a BOOLEAN, not a version).
    #[serde(default)]
    pub onnxruntime: bool,
    /// Why it is not available, in the server's words (`"numpy is not installed"`).
    #[serde(default)]
    pub reason: Option<String>,
    /// The extractor's own version counter.
    #[serde(default)]
    pub version: u32,
    /// `"ok"`, `"broken"`… — whether the operator's own model loaded.
    #[serde(default)]
    pub session_state: Option<String>,
    #[serde(default)]
    pub session_error: Option<String>,
    /// The operator may upload their own copy of the model.
    #[serde(default)]
    pub uploadable: bool,
}

/// The extractor file the server uses (`embedding.model_info()`).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ExtractorModel {
    #[serde(default)]
    pub filename: String,
    /// Its size in bytes.
    #[serde(default)]
    pub size: u64,
    /// `"config"` (named by `[deezer] embed_model`: the studio never removes
    /// it) or `"models"` (uploaded on this server).
    #[serde(default)]
    pub source: Option<String>,
}

/// `ExtractorInfo::model`: the server's object, or a bare file name; anything
/// else is « no model », never a reason to lose the status.
fn extractor_model<'de, D: Deserializer<'de>>(
    deserializer: D,
) -> Result<Option<ExtractorModel>, D::Error> {
    let value = serde_json::Value::deserialize(deserializer)?;
    Ok(match value {
        serde_json::Value::String(filename) => Some(ExtractorModel {
            filename,
            ..ExtractorModel::default()
        }),
        object @ serde_json::Value::Object(_) => ExtractorModel::deserialize(object).ok(),
        _ => None,
    })
}

/// One node of the genre tree.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreNode {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub family: Option<String>,
    #[serde(default)]
    pub archetype: Option<String>,
    /// `#rrggbb`, the colour the studio paints the node with.
    #[serde(default)]
    pub color: Option<String>,
}

/// One parent→child link of the genre tree.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreEdge {
    #[serde(default)]
    pub child: String,
    #[serde(default)]
    pub parent: String,
    #[serde(default)]
    pub weight: f64,
}

/// `/api/genre/tree` — the hierarchy and its version (edits are optimistic).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreTree {
    #[serde(default)]
    pub nodes: Vec<GenreNode>,
    #[serde(default)]
    pub edges: Vec<GenreEdge>,
    #[serde(default)]
    pub roots: Vec<String>,
    #[serde(default)]
    pub version: String,
    /// No edit is pending: the tree is the default one.
    #[serde(default)]
    pub default: bool,
    /// An edit can be undone.
    #[serde(default)]
    pub can_undo: bool,
}

/// `/api/genre/candidates` — the tracks to label next.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreCandidates {
    /// The candidate rows; the studio's own shape (D16).
    #[serde(default)]
    pub candidates: Vec<serde_json::Value>,
    /// How many tracks already carry a hand label.
    #[serde(default)]
    pub labelled: u32,
    /// `"plays"` or `"active"` — why these rows, in this order.
    #[serde(default)]
    pub sort: String,
    /// The scan stopped on its own cap: there may be more.
    #[serde(default)]
    pub truncated: bool,
}

/// `/api/genre/labelled` — the hand-labelled tracks.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreLabelled {
    #[serde(default)]
    pub labelled: Vec<serde_json::Value>,
}

/// `/api/genre/pool?limit=` — untagged tracks with a vector, for self-training.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenrePool {
    #[serde(default)]
    pub ids: Vec<String>,
    #[serde(default)]
    pub scanned: u32,
}

/// One score of `/api/genre/track/<id>` and of the studio's candidates: the
/// vocabulary ranked for one track.
///
/// The server sends a TUPLE, not an object — `[label, score, head, proto]`
/// (`neezer/deezer/genre.py#rank_scores`, served by `genre.py#_scores_json`) —
/// and this type declared fields, which no fixture caught because the bench had
/// nothing labelled and the list was always `[]`. `score` (0..1) only ORDERS the
/// vocabulary; `head` is the trained head's calibrated probability and `proto`
/// the nearest prototype's share, each `null` when that opinion does not exist.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(from = "GenreScoreWire", into = "GenreScoreWire")]
pub struct GenreScore {
    pub label: String,
    pub score: f64,
    pub head: Option<f64>,
    pub proto: Option<f64>,
}

/// The wire shape: one JSON array of four, which is what the route sends.
type GenreScoreWire = (String, f64, Option<f64>, Option<f64>);

impl From<GenreScoreWire> for GenreScore {
    fn from((label, score, head, proto): GenreScoreWire) -> Self {
        Self {
            label,
            score,
            head,
            proto,
        }
    }
}

impl From<GenreScore> for GenreScoreWire {
    fn from(score: GenreScore) -> Self {
        (score.label, score.score, score.head, score.proto)
    }
}

/// `/api/genre/track/<id>` — one track's tag and the vocabulary ranked for it.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreTrack {
    #[serde(default)]
    pub track: String,
    /// The tag the track wears, as the server sends it (`_tag_json`: an OBJECT,
    /// not its name — this field declared a `String` until a fixture carried one).
    #[serde(default)]
    pub tag: Option<GenreTag>,
    #[serde(default)]
    pub scores: Vec<GenreScore>,
}

/// One genre tag, as `_tag_json` writes it: what a chip draws.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreTag {
    #[serde(default)]
    pub id: i64,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub color: Option<String>,
    #[serde(default)]
    pub archetype: Option<String>,
}

/// `/api/genre/model` — whether a trained head is in place.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreModel {
    #[serde(default)]
    pub ready: bool,
}

/// `/api/genre/relabel` — re-deciding the stored verdicts (no re-measure).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreRelabel {
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub scanned: u32,
    #[serde(default)]
    pub total: u32,
    #[serde(default)]
    pub changed: u32,
    #[serde(default)]
    pub tag: u32,
    #[serde(default)]
    pub model: u32,
    #[serde(default)]
    pub heuristic: u32,
    #[serde(default)]
    pub family: u32,
    #[serde(default, deserialize_with = "stamp")]
    pub started: Option<i64>,
    #[serde(default, deserialize_with = "stamp")]
    pub finished: Option<i64>,
    #[serde(default)]
    pub error: Option<String>,
}

/// `/api/genre/embed` — measuring every archived track that has no vector.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreEmbed {
    #[serde(flatten)]
    pub job: JobStatus,
    #[serde(default)]
    pub force: bool,
    #[serde(default)]
    pub workers: u32,
}

/// `/api/genre/construction` — how much of the library has a construction
/// summary (D16's client-side analysis).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreConstruction {
    #[serde(default)]
    pub labelled: u32,
    #[serde(default)]
    pub measured: u32,
    /// The labels with no measurement yet: `{"id", "bpm"}` each (this declared a
    /// list of plain ids until a bench with hand labels was captured).
    #[serde(default)]
    pub missing: Vec<GenreConstructionMissing>,
}

/// One label waiting for its measurement (`/genre/construction`).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreConstructionMissing {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub bpm: Option<f64>,
}

/// `/api/genre/references` — the genres a reference lookup can be asked about.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreReferences {
    #[serde(default)]
    pub genres: Vec<String>,
}

/// `/api/genre/references?genre=` — the well-known recordings of one genre.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreReferencesFor {
    #[serde(default)]
    pub genre: String,
    /// Deezer's own answer is available (the provider is reachable).
    #[serde(default)]
    pub listed: bool,
    #[serde(default)]
    pub artists: Vec<ArtistId>,
    #[serde(default)]
    pub tracks: Vec<serde_json::Value>,
}

/// `/api/genre/extractor/test` — the ONNX extractor's sanity check.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ExtractorTest {
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub ok: Option<bool>,
    #[serde(default)]
    pub error: Option<String>,
    #[serde(default, deserialize_with = "stamp")]
    pub started: Option<i64>,
    /// The per-track lines the check printed.
    #[serde(default)]
    pub progress: Vec<String>,
    #[serde(default)]
    pub result: Option<serde_json::Value>,
}

/// `/api/genre/share/import` — a shared model's import job.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct GenreShareStatus {
    #[serde(default)]
    pub running: bool,
    #[serde(default)]
    pub done: u32,
    #[serde(default)]
    pub total: u32,
    #[serde(default)]
    pub failed: u32,
    #[serde(default)]
    pub kept: u32,
    #[serde(default)]
    pub tagged: u32,
    #[serde(default)]
    pub already: u32,
    #[serde(default)]
    pub not_found: u32,
    #[serde(default)]
    pub stopped: bool,
    #[serde(default, deserialize_with = "stamp")]
    pub finished: Option<i64>,
}

/// One candidate of `/api/replace/candidates/<id>`.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ReplaceCandidate {
    /// The candidate's own row shape (the sheet's, D8a).
    #[serde(flatten)]
    pub row: BTreeMap<String, serde_json::Value>,
}

/// `/api/replace/candidates/<id>` — the other sources' answers for a dead track.
///
/// Two shapes come back from one route: with `best=n` the server answers
/// `fallback`/`youtube`, without it `fallback_auto`/`youtube_auto`. Both are
/// optional here so either answer parses.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ReplaceCandidates {
    #[serde(default)]
    pub query: String,
    #[serde(default)]
    pub candidates: Vec<serde_json::Value>,
    /// The source reached for on its own, `null` when none was.
    #[serde(default)]
    pub fallback: Option<String>,
    #[serde(default)]
    pub fallback_auto: Option<String>,
    /// The `best=n` answer: whether the fallback was YouTube.
    #[serde(default)]
    pub youtube: Option<bool>,
    #[serde(default)]
    pub youtube_auto: Option<bool>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_shared_job_status_parses_the_counters_every_worker_sends() {
        let embed: GenreEmbed = serde_json::from_str(
            r#"{"done":0,"error":null,"failed":0,"failure_reasons":{},"failures":[],
                "finished":null,"force":false,"running":false,"scanned":0,"skipped":0,
                "started":null,"total":300,"workers":4}"#,
        )
        .expect("embed status");
        assert_eq!(embed.job.total, 300);
        assert_eq!(embed.workers, 4);
    }

    /// A ranked genre is a TUPLE on the wire, and the type had fields: the bench
    /// answered `[]` (nothing labelled), so the fixture never said otherwise.
    /// This pins the server's own list, `neezer/deezer/genre.py#rank_scores`:
    /// `[label, score, head, proto]`, `head`/`proto` possibly null.
    #[test]
    fn a_genre_score_is_the_servers_tuple_not_an_object() {
        let answer: GenreTrack = serde_json::from_str(
            r#"{"track":"3f7c1d2e-9a4b-5c6d-8e0f-1a2b3c4d5e6f",
                "tag":null,
                "scores":[["Hardtek",0.62,0.7,0.4],["Ambient",0.21,null,0.21],
                          ["Techno",0.17,0.12,null]]}"#,
        )
        .expect("the route's answer");
        assert_eq!(answer.scores.len(), 3);
        assert_eq!(answer.scores[0].label, "Hardtek");
        assert_eq!(answer.scores[0].score, 0.62);
        assert_eq!(answer.scores[0].head, Some(0.7));
        assert_eq!(answer.scores[1].head, None, "the head does not know it");
        assert_eq!(answer.scores[2].proto, None, "no prototype for it");

        // And it goes back out as the same array: a PUT carries what a GET read.
        let wire = serde_json::to_value(&answer.scores[0]).expect("serialise");
        assert_eq!(wire, serde_json::json!(["Hardtek", 0.62, 0.7, 0.4]));

        // The object shape the type used to declare is NOT the server's, and
        // must fail loudly rather than parse into a silently empty ranking.
        assert!(serde_json::from_str::<GenreScore>(r#"{"name":"Hardtek","score":0.6}"#).is_err());
    }

    #[test]
    fn the_two_replacement_answers_parse_with_one_type() {
        let plain: ReplaceCandidates = serde_json::from_str(
            r#"{"query":"Blue","candidates":[],"fallback_auto":null,"youtube_auto":false}"#,
        )
        .expect("plain answer");
        assert!(plain.fallback.is_none());

        let best: ReplaceCandidates = serde_json::from_str(
            r#"{"query":"Blue","candidates":[],"fallback":"youtube","youtube":true}"#,
        )
        .expect("best=n answer");
        assert_eq!(best.fallback.as_deref(), Some("youtube"));
        assert_eq!(best.youtube, Some(true));
    }
}

/// One track's measured verdict, as the player reads it (tempo, style, energy).
///
/// This payload is the API's only camelCase one (`deezer/analysis.py#payload_for`),
/// so every field carries the name the server writes.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TrackVerdict {
    #[serde(default)]
    pub bpm: Option<f64>,
    #[serde(default)]
    pub bpm_confidence: f64,
    #[serde(default)]
    pub bpm_source: Option<String>,
    /// The style's machine name (`"techno"`).
    #[serde(default)]
    pub style: Option<String>,
    /// The French label to show.
    #[serde(default)]
    pub style_label: Option<String>,
    #[serde(default)]
    pub style_confidence: f64,
    #[serde(default)]
    pub archetype: Option<String>,
    /// `{archetype: share}`.
    #[serde(default)]
    pub archetypes: BTreeMap<String, f64>,
    /// `"measured"`, `"tag"`, `"file"`, `"provisional"`…
    #[serde(default)]
    pub style_source: Option<String>,
    #[serde(default)]
    pub embedded: bool,
    /// The measured pulse (0..1).
    #[serde(default)]
    pub pulse: f64,
    #[serde(default)]
    pub lufs: Option<f64>,
    #[serde(default)]
    pub lra: Option<f64>,
    #[serde(default)]
    pub version: u32,
    #[serde(default)]
    pub analysed: bool,
}

/// `/api/analyses` (POST) — the verdicts of a whole run of tracks.
///
/// `pending` is the client's to-do list: tracks the server has just queued to
/// measure itself, which the player polls for.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Analyses {
    #[serde(default)]
    pub analyses: BTreeMap<String, TrackVerdict>,
    #[serde(default)]
    pub pending: Vec<String>,
    /// The verdicts' generation: when a new head is applied, the client drops
    /// what it kept on the device.
    #[serde(default, rename = "gen")]
    pub generation: u32,
}

/// `/api/analysis/<id>` — one track's verdict, or `ready: false`.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct TrackAnalysis {
    #[serde(default)]
    pub ready: bool,
    #[serde(flatten)]
    pub verdict: TrackVerdict,
    #[serde(default)]
    pub pending: Vec<String>,
}

#[cfg(test)]
mod stamp_tests {
    use super::*;

    #[test]
    fn an_iso_text_a_number_and_a_null_all_read() {
        assert_eq!(parse_stamp("1970-01-01T00:00:00"), Some(0));
        assert_eq!(parse_stamp("2026-11-01T17:14:55"), Some(1_793_553_295));
        assert_eq!(
            parse_stamp("2026-11-01 17:14:55.123456"),
            Some(1_793_553_295)
        );
        assert_eq!(parse_stamp("2026-11-01T17:14:55Z"), Some(1_793_553_295));
        assert_eq!(
            parse_stamp("2026-11-01T19:14:55+02:00"),
            Some(1_793_553_295)
        );
        assert_eq!(parse_stamp("2026-11-01T12:14:55-0500"), Some(1_793_553_295));
        assert_eq!(parse_stamp("1793553295"), Some(1_793_553_295));
        // Leap day, and a day far from the epoch.
        assert_eq!(parse_stamp("2024-02-29T00:00:00"), Some(1_709_164_800));
    }

    #[test]
    fn nothing_unreadable_loses_the_payload() {
        for bad in [
            "",
            "hier",
            "2026-13-01T00:00:00",
            "2026-11-01T25:00:00",
            "2026-11",
        ] {
            assert_eq!(parse_stamp(bad), None, "{bad:?}");
        }
        let status: SimilarStatus =
            serde_json::from_str(r#"{"running":false,"tracks":3,"started":true,"at":"bientôt"}"#)
                .expect("a stamp that cannot be read is an absent one");
        assert_eq!((status.started, status.at, status.tracks), (None, None, 3));
    }

    /// The bug itself: the body the server sends once a rebuild has run.
    #[test]
    fn a_job_that_has_run_decodes_whatever_its_stamps_look_like() {
        let similar: SimilarStatus = serde_json::from_str(
            r#"{"running":false,"tracks":1204,"started":"2026-11-01T17:10:02","at":"2026-11-01T17:14:55"}"#,
        )
        .expect("ISO text stamps");
        assert_eq!(similar.at, Some(1_793_553_295));
        assert_eq!(similar.started, Some(1_793_553_002));
        let numbers: SimilarStatus =
            serde_json::from_str(r#"{"tracks":2,"started":1793553002,"at":1793553295.5}"#)
                .expect("numeric stamps still read");
        assert_eq!(
            (numbers.started, numbers.at),
            (Some(1_793_553_002), Some(1_793_553_295))
        );
    }
}

#[cfg(test)]
mod extractor_tests {
    use super::*;

    /// The server's own `_extractor_status` once a model is installed: the
    /// object form, which a `String` field refused (the whole studio then read
    /// « Erreur interne »). Taken from `webui/genre.py` + `embedding.model_info`.
    #[test]
    fn an_installed_extractor_reads_as_its_file() {
        let body = r#"{"available":true,"reason":null,"dim":1280,"version":3,
            "onnxruntime":true,"uploadable":true,"session_state":"ok",
            "session_error":null,"model_url":"https://x/m.onnx",
            "model":{"filename":"discogs-effnet-bsdynamic-1.onnx","size":18366619,"source":"models"}}"#;
        let info: ExtractorInfo = crate::decode::from_str(body).expect("the object form");
        let model = info.model.expect("a model");
        assert_eq!(model.filename, "discogs-effnet-bsdynamic-1.onnx");
        assert_eq!(model.size, 18_366_619);
        assert_eq!(model.source.as_deref(), Some("models"));
        // A bare name (an older copy) and `null` both still read.
        let old: ExtractorInfo = crate::decode::from_str(r#"{"model":"a.onnx"}"#).expect("a name");
        assert_eq!(old.model.expect("kept").filename, "a.onnx");
        let none: ExtractorInfo = crate::decode::from_str(r#"{"model":null}"#).expect("null");
        assert!(none.model.is_none());
        // And it round-trips through the device's copy (serialize, read back).
        let copy = serde_json::to_string(&ExtractorInfo {
            model: Some(model),
            ..ExtractorInfo::default()
        })
        .expect("serialize");
        let back: ExtractorInfo = crate::decode::from_str(&copy).expect("read back");
        assert_eq!(back.model.expect("kept").size, 18_366_619);
    }

    /// `explorer.status()` while it waits: `paused` is the throttle's reason.
    #[test]
    fn a_paused_explorer_reads() {
        let body = r#"{"enabled":true,"archive":false,"pool":40,"running":false,
            "last":null,"last_error":null,"paused":"listening","pool_now":12,"rejected_total":3}"#;
        let explorer: Explorer = crate::decode::from_str(body).expect("a paused explorer");
        assert_eq!(explorer.paused.as_deref(), Some("listening"));
        assert_eq!(explorer.pool_now, 12);
    }
}
