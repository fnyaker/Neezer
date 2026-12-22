//! **Hearing a title before acting on it**: the share sheet's « Pré-écoute »
//! (`ShareSheet.svelte#ensurePreview`) and the replacement sheet's « Écouter »
//! (`lib/replace.js#togglePreview`).
//!
//! The web gives each its OWN `Audio` element on `GET /api/stream/<ref>[?q=]`
//! — never the player's queue — and lets the element do what a browser does
//! with a media URL: ONE request from the top, a new `Range: bytes=<n>-`
//! request when a seek lands where nothing arrived yet, and nothing more for a
//! seek inside what is already in. The archived file honours byte ranges, so a
//! seek is instant and a second listen of the same title costs nothing.
//!
//! [`Audition`] is that element's network half for the phone's own decoder
//! (Android's `MediaPlayer` through a `MediaDataSource`): `read_at(pos, len)`
//! answers the bytes at `pos` from what arrived, waits while the running
//! request is about to bring them, and only re-asks the server, from `pos`,
//! when they are far from it. What arrived is kept in ONE scratch file for the
//! life of the sheet, so moving the clip's edges re-reads nothing.
//!
//! The old phone asked the server to CUT the clip (`/share/clip`, a transcode)
//! on every change of the range and played that file: another route, other
//! bytes, a server-side encode per drag.
//!
//! Rules it keeps:
//! - **What the person pressed**: the `User` lane, and no `X-NS-Background`
//!   (the web's element sends none). The lane's slot is released once the
//!   answer's headers are in ([`nz_api::Api::stream`]), so a long body never
//!   holds the link against the next tap.
//! - **A slow link pays only for what is heard** (rule 3): the request stops
//!   reading [`READ_AHEAD_BYTES`] past the decoder's last read (TCP holds the
//!   rest at the server) and resumes when the decoder moves on.
//! - **Fails fast, says why**: a read that sees no byte arrive for
//!   [`READ_TIMEOUT`] fails with the link's cause instead of hanging the
//!   decoder.

use std::path::PathBuf;
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use nz_api::{Api, Lane, StreamResponse};
use nz_model::{Quality, TrackId};

use crate::core::CoreError;

/// How far past the decoder's last read the request keeps reading: a few
/// seconds of FLAC, a minute of Opus. A browser's element reads ahead the
/// same way and stops; the person who listens for ten seconds never pays for
/// the whole file.
pub const READ_AHEAD_BYTES: u64 = 4 * 1024 * 1024;

/// A read at most this far past the running request's head waits for it
/// instead of re-asking from there: the next chunks are already on their way.
pub const SEEK_SLACK_BYTES: u64 = 512 * 1024;

/// A read that sees no byte for this long fails (a dead link, never a hang).
pub const READ_TIMEOUT: Duration = Duration::from_secs(20);

/// One title, heard through its own decoder. Dropping the last handle stops
/// the request and removes the scratch file.
pub struct Audition {
    shared: Arc<Shared>,
}

struct Shared {
    state: Mutex<State>,
    /// Readers wait here for bytes.
    arrived: Condvar,
    /// The request waits here for the decoder to move (the read-ahead cap).
    moved: tokio::sync::Notify,
    api: Api,
    id: TrackId,
    quality: Quality,
    file: std::fs::File,
    path: PathBuf,
    runtime: tokio::runtime::Handle,
}

#[derive(Default)]
struct State {
    /// The file's whole length, when the server said it (a finished file).
    size: Option<u64>,
    /// The server answers byte ranges (`Accept-Ranges: bytes` / a `206`).
    ranged: bool,
    /// What arrived, as merged `[start, end)` ranges of the file.
    covered: Vec<(u64, u64)>,
    /// Where the running request writes next; `None` when none runs.
    head: Option<u64>,
    /// Bumped on every new request: an older one stops at its next chunk.
    generation: u64,
    /// The decoder's last read, for the read-ahead cap.
    read_point: u64,
    /// A generated stream (no length, no ranges) read to its end.
    ended: bool,
    /// The last request's failure, said to the next read that needs it.
    failed: Option<CoreError>,
    closed: bool,
    /// Every request this audition sent (`requests()`), for the tests' counts.
    requests: u32,
}

impl State {
    fn cover(&mut self, start: u64, end: u64) {
        if end <= start {
            return;
        }
        self.covered.push((start, end));
        self.covered.sort_unstable();
        let mut merged: Vec<(u64, u64)> = Vec::with_capacity(self.covered.len());
        for (a, b) in self.covered.drain(..) {
            match merged.last_mut() {
                Some(last) if a <= last.1 => last.1 = last.1.max(b),
                _ => merged.push((a, b)),
            }
        }
        self.covered = merged;
    }

    /// The end of the arrived range holding `pos`, if one does.
    fn covered_end(&self, pos: u64) -> Option<u64> {
        self.covered
            .iter()
            .find(|(a, b)| *a <= pos && pos < *b)
            .map(|(_, b)| *b)
    }
}

impl Shared {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }
}

impl Drop for Shared {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.path);
    }
}

impl Audition {
    /// `GET /api/stream/<id>[?q=]` from the top, as the web's element opens
    /// it: answers once the headers are in, so [`Audition::size`] is known
    /// before the decoder asks. `quality` is the `q=` value (`None`: the
    /// archive as it is, the web's FLAC). `scratch` is where what arrives is
    /// kept; it is replaced, and removed with the audition.
    pub(crate) async fn open(
        api: Api,
        reference: &str,
        quality: Option<&str>,
        scratch: PathBuf,
    ) -> Result<Audition, CoreError> {
        let quality = Quality::parse(quality).ok_or_else(|| CoreError::Invalid {
            detail: format!("qualité inconnue : {}", quality.unwrap_or_default()),
        })?;
        if let Some(parent) = scratch.parent() {
            std::fs::create_dir_all(parent).map_err(|error| CoreError::Internal {
                detail: format!("{} : {error}", parent.display()),
            })?;
        }
        // Every audition of the app names the same path: the one still closing
        // keeps ITS file (unlinked, its handle stays good), this one gets its
        // own. Truncated in place, two of them wrote into each other's title.
        let _ = std::fs::remove_file(&scratch);
        let file = std::fs::OpenOptions::new()
            .create_new(true)
            .read(true)
            .write(true)
            .open(&scratch)
            .map_err(|error| CoreError::Internal {
                detail: format!("{} : {error}", scratch.display()),
            })?;
        let id = TrackId::new(reference);
        let response = api.stream(Lane::User, &id, quality, None, None).await?;
        let shared = Arc::new(Shared {
            state: Mutex::new(State {
                requests: 1,
                ..State::default()
            }),
            arrived: Condvar::new(),
            moved: tokio::sync::Notify::new(),
            api,
            id,
            quality,
            file,
            path: scratch,
            runtime: tokio::runtime::Handle::current(),
        });
        let offset = shared.adopt(&response, 0);
        let generation = {
            let mut state = shared.lock();
            state.head = Some(offset);
            state.generation
        };
        shared
            .runtime
            .spawn(pump(Arc::clone(&shared), response, offset, generation));
        Ok(Audition { shared })
    }

    /// The file's length, `None` while the server streams a body it is still
    /// generating (a first transcode): the decoder then reads it in order.
    pub fn size(&self) -> Option<u64> {
        self.shared.lock().size
    }

    /// How many requests this audition sent (1 for a listen without a far seek).
    pub fn requests(&self) -> u32 {
        self.shared.lock().requests
    }

    /// Up to `len` bytes at `pos`, BLOCKING until they arrived (the decoder's
    /// own thread calls it). Empty at the end of the file. A read far from
    /// what arrives re-asks the server from `pos` (`Range: bytes=<pos>-`).
    pub fn read_at(&self, pos: u64, len: usize) -> Result<Vec<u8>, CoreError> {
        let shared = &self.shared;
        let mut quiet_since = Instant::now();
        let mut seen_head = None;
        let mut state = shared.lock();
        loop {
            if state.closed {
                return Err(CoreError::Invalid {
                    detail: "pré-écoute arrêtée".to_owned(),
                });
            }
            if len == 0 || state.size.is_some_and(|size| pos >= size) {
                return Ok(Vec::new());
            }
            if let Some(end) = state.covered_end(pos) {
                let n = (end - pos).min(len as u64) as usize;
                state.read_point = pos + n as u64;
                drop(state);
                shared.moved.notify_one();
                let mut out = vec![0u8; n];
                read_exact_at(&shared.file, &mut out, pos).map_err(|error| {
                    CoreError::Internal {
                        detail: format!("pré-écoute illisible : {error}"),
                    }
                })?;
                return Ok(out);
            }
            if state.ended && state.head.is_none() && !state.ranged {
                // A generated body read to its end: nothing lies past it.
                return Ok(Vec::new());
            }
            // Not here yet. The decoder now reads HERE: the cap follows it.
            state.read_point = pos;
            shared.moved.notify_one();
            let near = state
                .head
                .is_some_and(|head| head <= pos && pos - head <= SEEK_SLACK_BYTES);
            if !near {
                if let Some(error) = state.failed.take()
                    && state.head.is_none()
                {
                    return Err(error);
                }
                if state.ranged {
                    state = self.restart(state, pos);
                } else if state.head.is_none() {
                    // No ranges and no request: what is not here never will be.
                    return Ok(Vec::new());
                }
            } else if let Some(error) = state.failed.take() {
                return Err(error);
            }
            if seen_head != state.head {
                seen_head = state.head;
                quiet_since = Instant::now();
            }
            let left = READ_TIMEOUT.saturating_sub(quiet_since.elapsed());
            if left.is_zero() {
                return Err(CoreError::Offline);
            }
            state = shared
                .arrived
                .wait_timeout(state, left.min(Duration::from_millis(250)))
                .unwrap_or_else(|e| e.into_inner())
                .0;
        }
    }

    /// A new request from `pos`; the running one stops at its next chunk.
    fn restart<'a>(&'a self, mut state: MutexGuard<'a, State>, pos: u64) -> MutexGuard<'a, State> {
        state.generation += 1;
        state.head = Some(pos);
        state.failed = None;
        state.requests += 1;
        let generation = state.generation;
        drop(state);
        self.shared.moved.notify_waiters();
        let shared = Arc::clone(&self.shared);
        self.shared.runtime.spawn(async move {
            let answer = shared
                .api
                .stream(Lane::User, &shared.id, shared.quality, None, Some(pos))
                .await;
            match answer {
                Ok(response) => {
                    let offset = shared.adopt(&response, pos);
                    {
                        let mut state = shared.lock();
                        if state.generation != generation || state.closed {
                            return;
                        }
                        state.head = Some(offset);
                    }
                    pump(shared, response, offset, generation).await;
                }
                Err(error) => {
                    let mut state = shared.lock();
                    if state.generation == generation {
                        state.head = None;
                        state.failed = Some(CoreError::from(error));
                    }
                    drop(state);
                    shared.arrived.notify_all();
                }
            }
        });
        self.shared.lock()
    }

    /// The sheet closed or the listen stopped for good: the request stops, the
    /// scratch file goes with the last handle.
    pub fn close(&self) {
        let mut state = self.shared.lock();
        state.closed = true;
        state.generation += 1;
        drop(state);
        self.shared.moved.notify_waiters();
        self.shared.arrived.notify_all();
    }
}

impl Drop for Audition {
    fn drop(&mut self) {
        self.close();
    }
}

impl Shared {
    /// Reads what an answer says about the file, and where its body starts:
    /// a `206` from its `Content-Range`, a `200` from the top (a server that
    /// ignored the `Range` sends the whole file again).
    fn adopt(&self, response: &StreamResponse, asked: u64) -> u64 {
        let mut state = self.lock();
        let range = response
            .content_range
            .as_deref()
            .and_then(parse_content_range);
        let (offset, total) = match (response.status, range) {
            (206, Some((start, total))) => (start, total),
            (206, None) => (asked, None),
            _ => (0, response.content_length),
        };
        if total.is_some() {
            state.size = total;
        }
        state.ranged = response.status == 206
            || response
                .accept_ranges
                .as_deref()
                .is_some_and(|value| value.eq_ignore_ascii_case("bytes"));
        offset
    }
}

/// `bytes <start>-<end>/<total>` → `(start, total)`; `*` is an unknown total.
fn parse_content_range(value: &str) -> Option<(u64, Option<u64>)> {
    let rest = value.trim().strip_prefix("bytes")?.trim();
    let (span, total) = rest.split_once('/')?;
    let start = span.split_once('-')?.0.trim().parse().ok()?;
    let total = total.trim().parse().ok();
    Some((start, total))
}

/// The body of one request, written where it belongs, until it ends, fails,
/// is replaced by a newer request, or runs [`READ_AHEAD_BYTES`] past the
/// decoder.
async fn pump(shared: Arc<Shared>, mut response: StreamResponse, mut at: u64, generation: u64) {
    loop {
        // The cap: wait for the decoder to come closer (or for a stop).
        loop {
            let wait = shared.moved.notified();
            {
                let state = shared.lock();
                if state.generation != generation || state.closed {
                    return;
                }
                if at.saturating_sub(state.read_point) <= READ_AHEAD_BYTES {
                    break;
                }
            }
            wait.await;
        }
        let chunk = response.chunk().await;
        let mut state = shared.lock();
        if state.generation != generation || state.closed {
            return;
        }
        match chunk {
            Ok(Some(bytes)) => {
                drop(state);
                let written = write_all_at(&shared.file, &bytes, at);
                let mut state = shared.lock();
                if state.generation != generation || state.closed {
                    return;
                }
                if let Err(error) = written {
                    state.head = None;
                    state.failed = Some(CoreError::Internal {
                        detail: format!("pré-écoute : {error}"),
                    });
                    drop(state);
                    shared.arrived.notify_all();
                    return;
                }
                let end = at + bytes.len() as u64;
                state.cover(at, end);
                at = end;
                state.head = Some(at);
                drop(state);
                shared.arrived.notify_all();
            }
            Ok(None) => {
                state.head = None;
                if state.size.is_none() {
                    // A generated body: its end IS the file's length.
                    state.size = Some(at);
                    state.ended = true;
                }
                drop(state);
                shared.arrived.notify_all();
                return;
            }
            Err(error) => {
                state.head = None;
                state.failed = Some(CoreError::from(error));
                drop(state);
                shared.arrived.notify_all();
                return;
            }
        }
    }
}

#[cfg(unix)]
fn write_all_at(file: &std::fs::File, bytes: &[u8], at: u64) -> std::io::Result<()> {
    use std::os::unix::fs::FileExt as _;
    file.write_all_at(bytes, at)
}

#[cfg(unix)]
fn read_exact_at(file: &std::fs::File, out: &mut [u8], at: u64) -> std::io::Result<()> {
    use std::os::unix::fs::FileExt as _;
    file.read_exact_at(out, at)
}

#[cfg(not(unix))]
fn write_all_at(file: &std::fs::File, bytes: &[u8], at: u64) -> std::io::Result<()> {
    use std::io::{Seek as _, SeekFrom, Write as _};
    let mut file = file;
    file.seek(SeekFrom::Start(at))?;
    file.write_all(bytes)
}

#[cfg(not(unix))]
fn read_exact_at(file: &std::fs::File, out: &mut [u8], at: u64) -> std::io::Result<()> {
    use std::io::{Read as _, Seek as _, SeekFrom};
    let mut file = file;
    file.seek(SeekFrom::Start(at))?;
    file.read_exact(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn arrived_ranges_merge_and_answer_where_they_end() {
        let mut state = State::default();
        state.cover(0, 100);
        state.cover(300, 400);
        state.cover(100, 150);
        assert_eq!(state.covered, vec![(0, 150), (300, 400)]);
        assert_eq!(state.covered_end(120), Some(150));
        assert_eq!(state.covered_end(150), None);
        assert_eq!(state.covered_end(399), Some(400));
        state.cover(140, 310);
        assert_eq!(state.covered, vec![(0, 400)]);
    }

    #[test]
    fn a_content_range_names_where_the_body_starts_and_the_whole_length() {
        assert_eq!(
            parse_content_range("bytes 1000-1999/5000"),
            Some((1000, Some(5000)))
        );
        assert_eq!(parse_content_range("bytes 7-9/*"), Some((7, None)));
        assert_eq!(parse_content_range("items 1-2/3"), None);
    }
}
