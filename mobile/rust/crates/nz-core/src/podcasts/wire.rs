//! The wire: every route this area reads, and the counter that says what it
//! spent.
//!
//! Each call goes through `nz-api`'s TYPED endpoints, which run on the `User`
//! lane — a show being opened is the action just taken, never behind a prefetch
//! or a download (rule 1). Nothing here decides a rule: the shapes are
//! `nz-model`'s (the same records the desktop decodes) and the SPA's own
//! component calls (`routes/Podcasts.svelte`, `routes/Show.svelte`,
//! `lib/markers.js`, `lib/chapters.js`, `lib/transcript.js`) name which route
//! each one is.
//!
//! The traffic is booked per request in the core's meter under
//! [`TAG_PODCASTS`](super::TAG_PODCASTS), so `NzCore::stats()` answers what a
//! podcast screen cost without the UI counting anything.

use std::sync::Arc;

use nz_api::{Api, ApiError, Lane, PodcastAutoArchive};
use nz_model::{
    EpisodeMarkers, EpisodeTranscript, Marker, PodcastList, PodcastPage, PodcastProgress,
    PodcastSearch, ShowMarkers, TranscribeSettings, TranscribeStatus, TranscriptSearch,
};
use serde::Deserialize;
use serde_json::Value;

use super::TAG_PODCASTS;
use crate::core::{Core, CoreError};

/// What one tag spent, as `nz-api` counts it (SC3): requests really sent, and
/// the response bodies' bytes.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub(super) struct Totals {
    pub requests: u64,
    pub bytes_in: u64,
    pub bytes_out: u64,
}

/// The tag's running totals on this client.
pub(super) fn totals(api: &Api) -> Totals {
    api.stats()
        .into_iter()
        .find(|row| row.tag == TAG_PODCASTS)
        .map(|row| Totals {
            requests: row.requests,
            bytes_in: row.bytes_in,
            bytes_out: row.bytes_out,
        })
        .unwrap_or_default()
}

// --- the subscriptions -------------------------------------------------------

/// `GET /api/podcasts` — the shows this server holds.
pub(super) async fn fetch_shows(api: &Api) -> Result<PodcastList, CoreError> {
    Ok(api.podcasts().await?)
}

/// `GET /api/search/podcasts?q=` — the provider's catalogue.
pub(super) async fn search_podcasts(api: &Api, q: &str) -> Result<PodcastSearch, CoreError> {
    Ok(api.search_podcasts(q).await?)
}

/// `POST /api/podcasts {url}` — the answer is the whole show page, episodes
/// included (`_channel(c, with_episodes=True)`), so a subscribe is ONE request
/// and the page it lands on needs none.
pub(super) async fn subscribe(api: &Api, url: &str) -> Result<PodcastPage, CoreError> {
    let answer: Value = api.subscribe_podcast(url).await?;
    nz_model::decode::from_value(answer).map_err(|error| CoreError::Internal {
        detail: format!("podcast souscrit illisible : {error}"),
    })
}

/// `DELETE /api/podcast/<id>` — the archive stays.
pub(super) async fn unsubscribe(api: &Api, id: &str) -> Result<(), CoreError> {
    Ok(api.unsubscribe_podcast(id).await?)
}

/// `GET /api/podcast/<id>?limit=&cursor=` — one page of its episodes.
pub(super) async fn fetch_show(
    api: &Api,
    id: &str,
    limit: u32,
    cursor: Option<&str>,
) -> Result<PodcastPage, CoreError> {
    Ok(api.podcast(id, limit, cursor).await?)
}

/// `POST /api/podcast/<id>/auto_archive` — the show plus what it queued.
pub(super) async fn auto_archive(
    api: &Api,
    id: &str,
    on: bool,
) -> Result<PodcastAutoArchive, CoreError> {
    Ok(api.set_podcast_auto_archive(id, on).await?)
}

/// `POST /api/podcast/<id>/transcribe` — the show's language and auto-start.
/// The answer carries the show, the backlog mode, `queued` and `skipped`, which
/// the screen says out loud (rule 2: a job says what it did).
pub(super) async fn set_show_transcribe(
    api: &Api,
    id: &str,
    payload: &Value,
) -> Result<Value, CoreError> {
    Ok(api.set_show_transcribe(id, payload).await?)
}

// --- the person's positions and markers --------------------------------------

/// `GET /api/podcast/progress` — every episode this person has started.
pub(super) async fn fetch_progress(api: &Api) -> Result<PodcastProgress, CoreError> {
    Ok(api.podcast_progress().await?)
}

/// `GET /api/podcast/<id>/markers` — every marker of a show, by episode.
pub(super) async fn show_markers(api: &Api, channel_id: &str) -> Result<ShowMarkers, CoreError> {
    Ok(api.show_markers(channel_id).await?)
}

/// `GET /api/podcast/episode/<id>/markers`.
pub(super) async fn episode_markers(
    api: &Api,
    episode_id: &str,
) -> Result<EpisodeMarkers, CoreError> {
    Ok(api.episode_markers(episode_id).await?)
}

/// `POST /api/podcast/episode/<id>/markers` — through `nz-api`'s typed
/// `add_marker`, which sends the SECONDS the server stores and reads the marker
/// out of `{"ok": true, "marker": {…}}`. This used to be a private copy that
/// sent the screen's milliseconds raw (a 10:00 marker became 166 hours on the
/// web) because the shared function then decoded the wrong shape; both are
/// fixed there now, once (2026-12-20).
pub(super) async fn add_marker(
    api: &Api,
    episode_id: &str,
    position_ms: u32,
    label: Option<&str>,
) -> Result<Marker, CoreError> {
    Ok(api.add_marker(episode_id, position_ms, label).await?)
}

/// `encodeURIComponent`, byte for byte — the ids this area puts in a path are
/// the server's own (`nz-api`'s `encode` is crate-private, and a route argument
/// must never be able to add a segment to the path).
fn encode_path(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        match byte {
            b'A'..=b'Z'
            | b'a'..=b'z'
            | b'0'..=b'9'
            | b'-'
            | b'_'
            | b'.'
            | b'!'
            | b'~'
            | b'*'
            | b'\''
            | b'('
            | b')' => out.push(byte as char),
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

/// `DELETE /api/podcast/marker/<id>`.
pub(super) async fn delete_marker(api: &Api, marker_id: &str) -> Result<(), CoreError> {
    Ok(api.delete_marker(marker_id).await?)
}

// --- chapters ----------------------------------------------------------------

/// `GET /api/podcast/episode/<id>/chapters` — seconds, from the archived file.
///
/// Read as bytes rather than through `nz-api`'s typed `episode_chapters`: the
/// route answers `"end": null` for a chapter that does not declare one
/// (`podcast_chapters.py`'s `_payload`), and `nz-model::Chapter::end` is an
/// `f64`, so the typed decode refuses the whole answer. The tolerant shape is
/// this route's, and the cause is in the lot's section of the note so the
/// shared crate can be corrected without this lot touching it.
pub(super) async fn chapters(api: &Api, episode_id: &str) -> Result<ChaptersAnswer, CoreError> {
    let path = format!("/podcast/episode/{}/chapters", encode_path(episode_id));
    let answer = api.get::<RawChapters>(Lane::User, &path).await?;
    let answer = answer.value;
    Ok(ChaptersAnswer {
        episode_id: if answer.episode_id.is_empty() {
            episode_id.to_owned()
        } else {
            answer.episode_id
        },
        chapters: answer
            .chapters
            .into_iter()
            .map(|chapter| (chapter.index, chapter.start, chapter.end, chapter.title))
            .collect(),
        duration_s: answer.duration,
        archived: answer.archived,
        scanned: answer.scanned,
        source: answer.source,
    })
}

/// One episode's chapters as the route sends them: `end` is an `Option`, which
/// is the whole point of not decoding `nz-model::Chapter` here.
#[derive(Debug, Clone, Default, PartialEq)]
pub(super) struct ChaptersAnswer {
    pub episode_id: String,
    /// `(index, start, end, title)` in SECONDS, `end` possibly absent.
    pub chapters: Vec<(u32, f64, Option<f64>, String)>,
    pub duration_s: u32,
    pub archived: bool,
    pub scanned: bool,
    pub source: Option<String>,
}

/// `/api/podcast/episode/<id>/chapters`, tolerantly: `end` may be `null`, an
/// integer or a float, and an unarchived episode holds no chapters at all.
#[derive(Debug, Clone, Default, Deserialize)]
struct RawChapters {
    #[serde(default)]
    episode_id: String,
    #[serde(default)]
    chapters: Vec<RawChapter>,
    #[serde(default)]
    duration: u32,
    #[serde(default)]
    archived: bool,
    #[serde(default)]
    scanned: bool,
    #[serde(default)]
    source: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
struct RawChapter {
    #[serde(default)]
    index: u32,
    #[serde(default)]
    start: f64,
    #[serde(default)]
    end: Option<f64>,
    #[serde(default)]
    title: String,
}

// --- transcripts -------------------------------------------------------------

/// `GET /api/podcast/episode/<id>/transcript` — one page, by offset or by `at`,
/// or the lines that match `q`.
pub(super) async fn transcript(
    api: &Api,
    episode_id: &str,
    offset: Option<u32>,
    limit: Option<u32>,
    at: Option<f64>,
    q: Option<&str>,
) -> Result<EpisodeTranscript, CoreError> {
    Ok(api
        .episode_transcript(episode_id, offset, limit, at, q)
        .await?)
}

/// `GET /api/podcast/<id>/transcript/search?q=` — inside one show.
pub(super) async fn search_show_transcripts(
    api: &Api,
    channel_id: &str,
    q: &str,
    limit: u32,
) -> Result<TranscriptSearch, CoreError> {
    Ok(api.show_transcript_search(channel_id, q, limit).await?)
}

/// `GET /api/transcribe/settings` — availability, languages, the queue.
pub(super) async fn transcribe_settings(
    api: &Api,
    probe: bool,
) -> Result<TranscribeSettings, CoreError> {
    Ok(api.transcribe_settings(probe).await?)
}

/// `GET /api/transcribe/status` — the engine’s queue and its daily budget.
pub(super) async fn transcribe_status(api: &Api) -> Result<TranscribeStatus, CoreError> {
    Ok(api.transcribe_status().await?)
}

/// `POST /api/podcast/episode/<id>/transcribe` — a server JOB (rule 2): it
/// answers at once and the panel polls the transcript.
pub(super) async fn start_transcript(
    api: &Api,
    episode_id: &str,
    options: &Value,
) -> Result<(), CoreError> {
    match api.start_episode_transcript(episode_id, options).await {
        Ok::<Value, _>(_) => Ok(()),
        Err(error) => Err(start_refusal(error)),
    }
}

/// The refusals `Show.svelte#transcribeError` has a sentence for.
const START_REFUSALS: [&str; 6] = [
    "too_long",
    "not_archived",
    "no_duration",
    "queue_full",
    "already_running",
    "no_worker",
];

/// A refused start, its `detail` the server's CODE alone: the screen decides on
/// it (`startBatch` counts `already_running` as taken; a full queue is its own
/// failure, with the seconds the panel counts down),
/// and the ordinary conversion drops a `409`'s code and reads any dated `503`
/// as a wait.
fn start_refusal(error: ApiError) -> CoreError {
    let Some(code) = error
        .code()
        .filter(|code| START_REFUSALS.contains(code))
        .map(str::to_owned)
    else {
        return error.into();
    };
    match error {
        ApiError::Http { retry_after, .. } if code == "queue_full" => CoreError::QueueFull {
            retry_after_s: retry_after.unwrap_or(0),
        },
        ApiError::Http { status, .. } => CoreError::Server {
            status,
            detail: code,
        },
        _ => CoreError::Conflict {
            detail: code,
            job: None,
        },
    }
}

/// `POST /api/podcast/episode/<id>/transcribe/stop`.
pub(super) async fn stop_transcript(api: &Api, episode_id: &str) -> Result<(), CoreError> {
    Ok(api.stop_episode_transcript(episode_id).await?)
}

/// `DELETE /api/podcast/episode/<id>/transcript`.
pub(super) async fn delete_transcript(api: &Api, episode_id: &str) -> Result<(), CoreError> {
    Ok(api.delete_episode_transcript(episode_id).await?)
}

impl Core {
    /// The tagged client of one podcasts read. The offline gate is the core's,
    /// so a dead link answers `Offline` in zero sockets.
    pub(super) fn podcasts_api(&self) -> Result<Arc<Api>, CoreError> {
        Ok(Arc::new(self.api()?.with_tag(TAG_PODCASTS)))
    }

    /// Books one read's traffic in the core's meter, so `NzCore::stats()`
    /// answers what this screen cost.
    pub(super) fn note_podcasts_traffic(&self, api: &Api, before: Totals) {
        let after = totals(api);
        let requests = after.requests.saturating_sub(before.requests);
        if requests == 0 {
            return;
        }
        self.meter().record(
            TAG_PODCASTS,
            after.bytes_in.saturating_sub(before.bytes_in),
            after.bytes_out.saturating_sub(before.bytes_out),
        );
        for _ in 1..requests {
            self.meter().record(TAG_PODCASTS, 0, 0);
        }
    }
}

// --- the show's transcript export --------------------------------------------

/// `GET /api/podcast/<id>/transcripts/seasons` — `{"seasons": […], "all": {…}}`
/// (`transcribe.py#show_transcript_seasons`), every field tolerant: a season
/// the server names without a count is a season with nothing ready.
#[derive(Debug, Clone, Default, Deserialize)]
pub(super) struct RawSeasons {
    #[serde(default)]
    pub seasons: Vec<RawSeason>,
    #[serde(default)]
    pub all: RawSeasonCount,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub(super) struct RawSeason {
    #[serde(default)]
    pub key: String,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub episodes: u32,
    #[serde(default)]
    pub transcribed: u32,
}

#[derive(Debug, Clone, Copy, Default, Deserialize)]
pub(super) struct RawSeasonCount {
    #[serde(default)]
    pub episodes: u32,
    #[serde(default)]
    pub transcribed: u32,
}

pub(super) async fn transcript_seasons(
    api: &Api,
    channel_id: &str,
) -> Result<RawSeasons, CoreError> {
    let path = format!("/podcast/{}/transcripts/seasons", encode_path(channel_id));
    Ok(api.get::<RawSeasons>(Lane::User, &path).await?.value)
}

/// `GET /api/podcast/<id>/transcripts/export?season=&format=` into `destination`,
/// on the `Bulk` lane: a ZIP the person keeps, never what they are listening to
/// (rule 1). The body lands in `<destination>.part` and is renamed whole.
pub(super) async fn download_transcripts(
    api: &Api,
    channel_id: &str,
    season: &str,
    fmt: &str,
    destination: &std::path::Path,
    cancel: &std::sync::atomic::AtomicBool,
) -> Result<u64, CoreError> {
    let path = format!(
        "/podcast/{}/transcripts/export?season={}&format={}",
        encode_path(channel_id),
        encode_path(season),
        encode_path(fmt)
    );
    let report = api
        .download_to(Lane::Bulk, &path, destination, |_done, _total| {}, cancel)
        .await?;
    Ok(report.bytes)
}

/// `GET /api/podcast/episode/<id>/transcript/export?format=` into
/// `destination` (`api.js#transcriptExportUrl`): ONE episode's text, rendered by
/// the server, landing in `<destination>.part` and renamed whole.
///
/// On the `User` lane, unlike the show's ZIP: the person just tapped
/// « Exporter » and waits for this one file, which is a few dozen kB of text
/// (rule 1a), not a download they leave running. `Bulk` would queue it behind
/// a running ZIP or an offline sync for as long as those take, and hold it a
/// whole second after any screen request (`BULK_QUIET`).
pub(super) async fn download_episode_transcript(
    api: &Api,
    episode_id: &str,
    fmt: &str,
    destination: &std::path::Path,
    cancel: &std::sync::atomic::AtomicBool,
) -> Result<u64, CoreError> {
    let path = format!(
        "/podcast/episode/{}/transcript/export?format={}",
        encode_path(episode_id),
        encode_path(fmt)
    );
    let report = api
        .download_to(Lane::User, &path, destination, |_done, _total| {}, cancel)
        .await?;
    Ok(report.bytes)
}
