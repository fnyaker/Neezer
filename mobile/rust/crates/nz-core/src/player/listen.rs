//! What the player reports back: listens, and an episode's position.
//!
//! Owned by **MB3b**. Two reports, both ported, both fire-and-forget — a lost
//! report is never allowed to surface as an error on the person's screen
//! (`webapp/src/lib/api.js#reportListen`: *never let it break playback*).
//!
//! # The listen
//!
//! `POST /api/listen {id, listened, next_id, context, shuffle}` on every track
//! change, with **the seconds actually PLAYED** — pauses excluded, and the
//! accounting is `nz-player`'s: `now_ms` closes the mark, and only playing time
//! counts. The player never sends a listen for a row it did not play, and it
//! sends none while offline: a doomed POST per track change is just noise on a
//! bad link (the SPA's own rule, and `Api::report_listen` skips it too).
//!
//! **Off the skip's path** ([`ListenOutbox`]). The listen of the row left
//! behind used to be POSTed and AWAITED on the player's worker before the
//! skip's own load: one mobile round trip — up to 4 s connect + 12 s answer — in
//! front of a next row that was already decoded (measured: a 2 s `/api/listen`
//! made « Suivant » 2 000 ms late). It is queued now, in order, on the player's
//! runtime, and sent once the row the person chose has SOUNDED (or
//! [`LISTEN_DEFER`] later, whichever comes first), so its request never shares
//! the link with the tapped row's open (rule 1: the action just taken first).
//! Still one attempt per listen, as before; a quit first drains the queue
//! (bounded), as the blocking POST used to finish before the worker moved on.
//!
//! # The episode's position
//!
//! `POST /api/podcast/progress {episode_id, position, duration, finished}` on
//! **pause, every 15 s while playing, and at quit** (`podcastProgress.js`), with
//! the SPA's two thresholds, and **when the row changes in the middle of it**
//! ([`Reports::podcast_left`], behind the next row like a listen): below [`MIN_SAVE_S`] (8 s) a position is a mistaken
//! tap and is ignored; within [`DONE_TAIL_S`] (15 s) of the end the episode is
//! `finished`, so a completed episode never offers to resume from the credits.
//!
//! **A write the server refused** is kept and sent again [`PROGRESS_RETRY`]
//! (3 s) later, the web's `pushToServer` retry; **the app leaving the
//! foreground** forces one out at once, the web's `pagehide` (`Player::tick`).
//!
//! **Offline, the write goes to `pending_progress`** (`nz-cache`) and is sent on
//! reconnection, last write wins — the server keeps the authoritative copy, the
//! phone keeps the instant one. The local mirror is one `kv` map per account
//! (`Core::episode_mirror`), capped at [`MAX_REMEMBERED`] episodes, which is what
//! the player reads to RESUME an episode where it was left, days later. An
//! episode still playing when the account changes stays the listener's who
//! started it ([`Reports::follow`]).

use std::collections::BTreeMap;
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

use nz_cache::Cache;
use serde::{Deserialize, Serialize};

/// The SPA's cap on remembered episodes (`podcastProgress.js` `MAX`).
pub const MAX_REMEMBERED: usize = 400;
/// A position below this is an accidental tap, not a place to resume.
pub const MIN_SAVE_S: f64 = 8.0;
/// Within this many seconds of the end, an episode is finished.
pub const DONE_TAIL_S: f64 = 15.0;
/// How often a playing episode pushes its position — the web's `SYNC_MIN_MS`
/// (`podcastProgress.js`), 15 s. It read 30 s here while saying it was the web's
/// value: a phone killed by Android lost up to 30 s of an episode, not 15.
pub const SYNC_EVERY_MS: u64 = 15_000;

/// One remembered position, exactly as the SPA keeps it.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct EpisodeProgress {
    /// Seconds into the episode.
    pub t: f64,
    /// The episode's length, when it is known.
    pub d: f64,
    /// When it was written, in milliseconds — the merge's "newest wins".
    pub at: u64,
    /// The episode played to its end: never offer to resume.
    pub done: bool,
}

/// How many kept positions one flush sends: a catch-up, not a bulk import.
const FLUSH_BATCH: usize = 25;

/// The longest a listen waits for the next row to sound before it is sent
/// anyway (an end of queue, a pause right after the skip, a row that fails).
pub const LISTEN_DEFER: Duration = Duration::from_secs(3);

/// What the outbox sends once the row the person chose has sounded.
enum Report {
    /// With the account that heard it: one person's listen is never another's,
    /// and the request waits long enough for a sign-in to fall in between.
    Listen(nz_model::ListenPayload, Option<String>),
    /// The position of an episode just left. `pending_progress` holds the same
    /// `text` under `owner` until the server has it.
    Position {
        owner: String,
        id: String,
        body: PendingBody,
        text: String,
    },
}

/// The listens, and the position of an episode left for another row, sent in
/// order on the player's runtime, never on its worker.
pub struct ListenOutbox {
    /// Each report with the `sounded` count it was queued at.
    queue: tokio::sync::mpsc::UnboundedSender<(Report, u64)>,
    /// Bumped when a row starts (`EngineEvent::Started`) and by a drain: a
    /// listen goes once it moved past the count it was queued at — a count,
    /// not a `Notify`, whose stored permit (the row left behind's OWN start)
    /// released the listen at once, in front of the tapped row's open.
    sounded: tokio::sync::watch::Sender<u64>,
    /// Listens queued and not yet answered (or dropped), for the quit's drain.
    pending: Arc<(Mutex<usize>, Condvar)>,
}

impl ListenOutbox {
    /// The sender task, on `runtime`. It ends when the outbox is dropped, and
    /// gives up a request in flight when the player closes (`gone`).
    pub fn start(
        core: Arc<crate::core::Core>,
        runtime: &tokio::runtime::Handle,
        gone: tokio::sync::watch::Receiver<bool>,
    ) -> Arc<ListenOutbox> {
        let (queue, mut queued) = tokio::sync::mpsc::unbounded_channel::<(Report, u64)>();
        let (sounded, _) = tokio::sync::watch::channel(0u64);
        let pending = Arc::new((Mutex::new(0usize), Condvar::new()));
        {
            let mut heard = sounded.subscribe();
            let pending = Arc::clone(&pending);
            let mut gone = gone;
            runtime.spawn(async move {
                while let Some((report, at)) = queued.recv().await {
                    if !*gone.borrow() {
                        tokio::select! {
                            biased;
                            _ = heard.wait_for(|count| *count > at) => {}
                            _ = tokio::time::sleep(LISTEN_DEFER) => {}
                            _ = gone.wait_for(|stop| *stop) => {}
                        }
                    }
                    match (core.api(), report) {
                        (Err(_), _) => tracing::debug!("offline: no report sent"),
                        (Ok(_), _) if *gone.borrow() => {}
                        (
                            Ok(api),
                            Report::Position {
                                owner,
                                id,
                                body,
                                text,
                            },
                        ) => {
                            // The row is gone or newer once the episode was
                            // played again: this would move it back. Not sent
                            // (another person signed in, the link), it stays
                            // with the ones the tick flushes.
                            let pending = core.cache().pending_progress();
                            let kept = || {
                                pending
                                    .pending(&owner)
                                    .is_ok_and(|rows| rows.contains(&(id.clone(), text.clone())))
                            };
                            let mine = core.me().is_some_and(|me| me.user.id.to_string() == owner);
                            let answer = if mine && kept() {
                                tokio::select! {
                                    biased;
                                    _ = gone.wait_for(|stop| *stop) => None,
                                    answer = api.save_podcast_progress(
                                        &id, body.position, body.duration, body.finished,
                                    ) => Some(answer),
                                }
                            } else {
                                None
                            };
                            let settled = match answer {
                                Some(Ok(())) => true,
                                Some(Err(error)) => refused_for_good(&error),
                                None => false,
                            };
                            if settled && kept() {
                                let _ = pending.sent(&owner, &id);
                            }
                        }
                        (Ok(_), Report::Listen(payload, Some(account)))
                            if core.account().as_ref() != Some(&account) =>
                        {
                            tracing::debug!(id = %payload.id, "another account now: listen dropped");
                        }
                        (Ok(api), Report::Listen(payload, _)) => {
                            let answer = tokio::select! {
                                biased;
                                _ = gone.wait_for(|stop| *stop) => None,
                                answer = api.report_listen(&payload) => Some(answer),
                            };
                            match answer {
                                Some(Ok(())) => tracing::debug!(
                                    id = %payload.id,
                                    listened = payload.listened,
                                    "listen sent"
                                ),
                                Some(Err(error)) => tracing::debug!(%error, "listen refused"),
                                None => {}
                            }
                        }
                    }
                    let (count, changed) = &*pending;
                    let mut count = count.lock().unwrap_or_else(|err| err.into_inner());
                    *count = count.saturating_sub(1);
                    changed.notify_all();
                }
            });
        }
        Arc::new(ListenOutbox {
            queue,
            sounded,
            pending,
        })
    }

    /// Queues one listen. Returns at once.
    pub fn send(&self, payload: nz_model::ListenPayload, account: Option<String>) {
        self.enqueue(Report::Listen(payload, account));
    }

    fn enqueue(&self, report: Report) {
        let (count, _) = &*self.pending;
        *count.lock().unwrap_or_else(|err| err.into_inner()) += 1;
        let at = *self.sounded.borrow();
        if self.queue.send((report, at)).is_err() {
            let (count, changed) = &*self.pending;
            let mut count = count.lock().unwrap_or_else(|err| err.into_inner());
            *count = count.saturating_sub(1);
            changed.notify_all();
        }
    }

    /// The row the person chose is heard: the listen waiting may use the link.
    pub fn sounded(&self) {
        self.sounded.send_modify(|count| *count += 1);
    }

    /// Sends what is queued now and waits for it, `bound` at most (the quit:
    /// the blocking POST this replaced had always finished by then). Answers
    /// whether the queue drained.
    pub fn drain(&self, bound: Duration) -> bool {
        let deadline = std::time::Instant::now() + bound;
        let (count, changed) = &*self.pending;
        let mut count = count.lock().unwrap_or_else(|err| err.into_inner());
        while *count > 0 {
            // Releases the one waiting for a row to sound.
            self.sounded.send_modify(|count| *count += 1);
            let now = std::time::Instant::now();
            if now >= deadline {
                return false;
            }
            let (next, _) = changed
                .wait_timeout(count, (deadline - now).min(Duration::from_millis(20)))
                .unwrap_or_else(|err| err.into_inner());
            count = next;
        }
        true
    }

    /// Listens queued and not yet answered.
    pub fn pending(&self) -> usize {
        *self.pending.0.lock().unwrap_or_else(|err| err.into_inner())
    }
}

/// The reports, over the core's own client.
pub struct Reports {
    cache: Cache,
    core: Arc<crate::core::Core>,
    runtime: tokio::runtime::Handle,
    gone: tokio::sync::watch::Receiver<bool>,
    listens: Arc<ListenOutbox>,
    /// The account whose `pending_progress` is known EMPTY: the worker's 1 s
    /// tick then costs no SQLite read. Cleared by every write to the table.
    drained_for: Option<String>,
    /// After a failed flush, when the next may try (the tick runs every
    /// second; a server answering 503 must not get one POST a second).
    flush_after: Option<std::time::Instant>,
    /// How many flushes in a row failed, for the back-off.
    flush_failures: u32,
    /// The positions on their way ([`Reports::send`]).
    sending: Option<Sending>,
    /// A position written while others were on their way: sent as soon as they
    /// are answered.
    again: bool,
    /// The episode being played, whether it sounds, and whose listen it is.
    listening: Option<(String, bool, Option<String>)>,
    /// Whose position is being written, when it is not the signed-in person's.
    writing_for: Option<String>,
}

/// Positions being sent, off the player's worker, one after the other.
struct Sending {
    owner: String,
    /// One position the player just wrote, not the tick's catch-up.
    fresh: bool,
    task: tokio::task::JoinHandle<Answered>,
}

/// What the server answered them.
struct Answered {
    /// Accepted, or refused for good: they need not be kept.
    settled: Vec<(String, String)>,
    /// One met a bad moment, and those behind it were not sent.
    failed: bool,
}

/// How long after a failed position write it is sent again: the web's
/// `podcastProgress.js#pushToServer`, whose failure leaves the next save 3 s
/// away instead of a whole `SYNC_MIN_MS`.
pub const PROGRESS_RETRY: Duration = Duration::from_secs(3);

/// How long the tick's flush leaves an episode's last position to the outbox:
/// its wait for the next row, then the request.
const LEFT_GRACE: Duration = Duration::from_secs(10);

/// The pause after the n-th failed flush in a row: 2, 4, 8 … capped at 60 s.
fn flush_backoff(failures: u32) -> Duration {
    let exponent = failures.saturating_sub(1).min(5);
    Duration::from_secs((2u64 << exponent).min(60))
}

/// A refusal the server will repeat for the same body (the episode is gone, a
/// position it rejects): drop the row, or it blocks every position behind it.
/// A lost link, a 5xx, an ended session keep it for the next flush.
fn refused_for_good(error: &nz_api::ApiError) -> bool {
    match error {
        nz_api::ApiError::Http { status, .. } => {
            (400..500).contains(status) && !matches!(status, 401 | 403 | 408 | 429)
        }
        nz_api::ApiError::Conflict { .. } => true,
        _ => false,
    }
}

impl Reports {
    pub fn new(
        core: Arc<crate::core::Core>,
        runtime: tokio::runtime::Handle,
        gone: tokio::sync::watch::Receiver<bool>,
        listens: Arc<ListenOutbox>,
    ) -> Reports {
        let cache = core.cache().clone();
        Reports {
            cache,
            core,
            runtime,
            gone,
            listens,
            drained_for: None,
            flush_after: None,
            flush_failures: 0,
            sending: None,
            again: false,
            listening: None,
            writing_for: None,
        }
    }

    /// The episode in the player, at every tick: it belongs to who was signed in
    /// when it was started or resumed. A sign-out under it, then another
    /// sign-in, must not write (or send) its position under the new account.
    pub fn follow(&mut self, id: &str, playing: bool) {
        match &mut self.listening {
            Some((heard, was_playing, _)) if heard == id && (*was_playing || !playing) => {
                *was_playing = playing;
            }
            _ => self.listening = Some((id.to_owned(), playing, self.signed_in())),
        }
    }

    /// Runs `write` for the account the playing episode belongs to.
    pub fn for_listener(&mut self, write: impl FnOnce(&mut Reports)) {
        self.writing_for = self
            .listening
            .as_ref()
            .and_then(|(_, _, owner)| owner.clone());
        write(self);
        self.writing_for = None;
    }

    fn signed_in(&self) -> Option<String> {
        self.core.me().map(|me| me.user.id.to_string())
    }

    fn owner(&self) -> Option<String> {
        self.writing_for.clone().or_else(|| self.signed_in())
    }

    /// `POST /api/listen`, with the seconds the row was actually heard: queued
    /// on the [`ListenOutbox`], never awaited here.
    pub fn listen(&mut self, payload: &nz_model::ListenPayload, account: Option<String>) {
        if self.core.api().is_err() {
            tracing::debug!(id = %payload.id, "offline: no listen sent");
            return;
        }
        self.listens.send(payload.clone(), account);
    }

    /// One episode's position: the local mirror first (it is the instant one),
    /// then the server — or `pending_progress` when there is no link.
    pub fn podcast_position(&mut self, id: &str, t: f64, d: f64, now_ms: u64) {
        let Some(entry) = self.remember_and_store(id, t, d, now_ms) else {
            return;
        };
        self.push(id, &entry);
    }

    /// The person left this episode for another row (« Suivant », a tap), or it
    /// stopped on an error. Kept on the device at once; the server hears of it
    /// BEHIND the row chosen ([`ListenOutbox`]), so the skip waits for nothing.
    /// A pause already said the same position: then nothing is sent again.
    pub fn podcast_left(&mut self, id: &str, t: f64, d: f64, now_ms: u64) {
        let before = self.map().get(id).cloned();
        let Some(entry) = self.remember_and_store(id, t, d, now_ms) else {
            return;
        };
        if before.is_some_and(|old| old.done == entry.done && (old.t - entry.t).abs() < 1.0) {
            return;
        }
        let Some(owner) = self.owner() else {
            return;
        };
        let body = PendingBody::of(&entry);
        self.remember_pending(Some(owner.clone()), id, &body);
        let Ok(text) = serde_json::to_string(&body) else {
            return;
        };
        // The tick's flush leaves it to the outbox, unless that fails.
        let flush = std::time::Instant::now() + LEFT_GRACE;
        if self.flush_after.is_none_or(|at| at < flush) {
            self.flush_after = Some(flush);
        }
        self.listens.enqueue(Report::Position {
            owner,
            id: id.to_owned(),
            body,
            text,
        });
    }

    /// One episode finished by itself: `finished: true`, kept so the show page
    /// can say "Terminé" and no resume is offered into the credits.
    ///
    /// An unknown length (0: a menu's « Marquer comme écouté » on a row that
    /// did not carry it) keeps the one the mirror already knows.
    pub fn podcast_finished(&mut self, id: &str, d: f64, now_ms: u64) {
        let mut map = self.map();
        let d = if d.is_finite() && d > 0.0 {
            d
        } else {
            map.get(id).map(|entry| entry.d).unwrap_or(0.0)
        };
        let entry = EpisodeProgress {
            t: d,
            d,
            at: now_ms,
            done: true,
        };
        map.insert(id.to_owned(), entry.clone());
        self.store(map);
        self.push(id, &entry);
    }

    /// « Marquer comme non écouté » (`podcastProgress.js#markEpisodeUnplayed`):
    /// back to the start on every device. A position of 0, not a deleted row,
    /// so the newest-wins merge carries it to the others.
    pub fn podcast_unplayed(&mut self, id: &str, d: f64, now_ms: u64) {
        if id.is_empty() {
            return;
        }
        let mut map = self.map();
        let d = if d.is_finite() && d > 0.0 {
            d
        } else {
            map.get(id).map(|entry| entry.d).unwrap_or(0.0)
        };
        let entry = EpisodeProgress {
            t: 0.0,
            d,
            at: now_ms,
            done: false,
        };
        map.insert(id.to_owned(), entry.clone());
        self.store(map);
        self.push(id, &entry);
    }

    /// Where an episode should resume, or `None` for "from the start": never
    /// inside the first 8 s, never inside the last 15, never a finished one.
    pub fn resume_point(&self, id: &str, duration_s: f64) -> Option<f64> {
        let map = self.map();
        let entry = map.get(id)?;
        if entry.done || entry.t < MIN_SAVE_S {
            return None;
        }
        if duration_s > 0.0 && entry.t >= duration_s - DONE_TAIL_S {
            return None;
        }
        Some(entry.t)
    }

    /// Sends every pending position, last write wins. Called when the link comes
    /// back and once at the start of a session; bounded, because it is a
    /// catch-up, not a bulk import.
    ///
    /// A row the server accepted is DELETED (`PendingProgress::sent`): an
    /// upsert of the same body kept it, and the worker's 1 s tick re-POSTed
    /// the same 25 positions every second, forever, never reaching the 26th.
    pub fn flush_pending(&mut self) {
        self.flush_pending_at(std::time::Instant::now());
    }

    fn flush_pending_at(&mut self, now: std::time::Instant) {
        if !self.settle(now) {
            return;
        }
        let Some(owner) = self.signed_in() else {
            return;
        };
        if self.drained_for.as_deref() == Some(owner.as_str()) {
            return;
        }
        if self.flush_after.is_some_and(|at| now < at) {
            return;
        }
        let Ok(api) = self.core.api() else {
            return;
        };
        let mut rows = self
            .cache
            .pending_progress()
            .pending(&owner)
            .unwrap_or_default();
        if rows.is_empty() {
            self.drained_for = Some(owner);
            return;
        }
        rows.truncate(FLUSH_BATCH);
        self.send(api, owner, rows, false);
    }

    /// Sends kept positions on the player's runtime: the worker, which opens
    /// the title the person taps, never waits for the answer (it did: up to
    /// 30 s of a dead link in front of a tap). [`Reports::settle`] reads it.
    fn send(
        &mut self,
        api: Arc<nz_api::Api>,
        owner: String,
        rows: Vec<(String, String)>,
        fresh: bool,
    ) {
        let mut gone = self.gone.clone();
        let task = self.runtime.spawn(async move {
            let mut answered = Answered {
                settled: Vec::new(),
                failed: false,
            };
            for (episode, body) in rows {
                let row: PendingBody = nz_model::decode::from_str(&body).unwrap_or_default();
                let answer = tokio::select! {
                    biased;
                    // The player closed: what is not settled is kept.
                    _ = gone.wait_for(|stop| *stop) => break,
                    answer = api.save_podcast_progress(
                        &episode, row.position, row.duration, row.finished,
                    ) => answer,
                };
                if let Err(error) = &answer
                    && !refused_for_good(error)
                {
                    tracing::debug!(%error, "position kept for later");
                    answered.failed = true;
                    break;
                }
                answered.settled.push((episode, body));
            }
            answered
        });
        self.sending = Some(Sending { owner, fresh, task });
    }

    /// Reads what the server answered; `false` while it has not. Only the
    /// worker deletes, and only the very position that was sent: one written
    /// meanwhile stays, and goes next.
    fn settle(&mut self, now: std::time::Instant) -> bool {
        let Some(sending) = &self.sending else {
            return true;
        };
        if !sending.task.is_finished() {
            return false;
        }
        let Some(Sending { owner, fresh, task }) = self.sending.take() else {
            return true;
        };
        let Ok(answered) = self.runtime.block_on(task) else {
            return true;
        };
        let pending = self.cache.pending_progress();
        if !answered.settled.is_empty() {
            let kept = pending.pending(&owner).unwrap_or_default();
            for row in answered.settled.iter().filter(|row| kept.contains(row)) {
                let _ = pending.sent(&owner, &row.0);
            }
        }
        if answered.failed {
            // A fresh one is tried again [`PROGRESS_RETRY`] later (the web's
            // `lastSync = now - SYNC_MIN_MS + 3000`); the catch-up backs off.
            let wait = if fresh {
                PROGRESS_RETRY
            } else {
                self.flush_failures = self.flush_failures.saturating_add(1);
                flush_backoff(self.flush_failures)
            };
            let at = now + wait;
            if !fresh || self.flush_after.is_none_or(|after| after < at) {
                self.flush_after = Some(at);
            }
        } else if !fresh || self.again {
            self.flush_failures = 0;
            self.flush_after = None;
        }
        self.again = false;
        true
    }

    /// Waits for the server's answers, as the ticks would read them.
    #[cfg(test)]
    fn answered(&mut self) {
        while let Some(sending) = &self.sending {
            while !sending.task.is_finished() {
                std::thread::sleep(Duration::from_millis(1));
            }
            let again = self.again;
            self.settle(std::time::Instant::now());
            if again {
                self.flush_pending();
            }
        }
    }

    /// Remembers a position WITHOUT the network, and says whether it was
    /// rememberable at all (the two thresholds). The podcast screens read it
    /// back through [`Reports::resume_point`] and the mirror.
    pub fn remember_only(&mut self, id: &str, t: f64, d: f64, now_ms: u64) -> bool {
        self.remember_and_store(id, t, d, now_ms).is_some()
    }

    /// The whole mirror, for the show page's resume bars (a cheap read).
    pub fn mirror(&self) -> BTreeMap<String, EpisodeProgress> {
        self.map()
    }

    /// Keeps the position on the device, then sends it, off the worker.
    fn push(&mut self, id: &str, entry: &EpisodeProgress) {
        let owner = self.owner();
        let body = PendingBody::of(entry);
        self.remember_pending(owner.clone(), id, &body);
        // The session's cookie is the signed-in person's: another listener's
        // position waits for them, with the ones that found no link.
        let theirs = owner == self.signed_in();
        let (true, Some(owner), Ok(api)) = (theirs, owner, self.core.api()) else {
            return;
        };
        if !self.settle(std::time::Instant::now()) {
            self.again = true;
            return;
        }
        let Ok(text) = serde_json::to_string(&body) else {
            return;
        };
        self.send(api, owner, vec![(id.to_owned(), text)], true);
    }

    fn remember_pending(&mut self, owner: Option<String>, id: &str, body: &PendingBody) {
        let Some(owner) = owner else {
            return;
        };
        self.drained_for = None;
        let Ok(text) = serde_json::to_string(body) else {
            return;
        };
        let _ = self.cache.pending_progress().put(&owner, id, &text);
    }

    fn remember_and_store(
        &mut self,
        id: &str,
        t: f64,
        d: f64,
        now_ms: u64,
    ) -> Option<EpisodeProgress> {
        let mut map = self.map();
        let entry = Self::remember(&mut map, id, t, d, now_ms)?;
        self.store(map);
        Some(entry)
    }

    /// The SPA's two thresholds, in one place: `None` means "do not remember".
    fn remember(
        map: &mut BTreeMap<String, EpisodeProgress>,
        id: &str,
        t: f64,
        d: f64,
        now_ms: u64,
    ) -> Option<EpisodeProgress> {
        if !t.is_finite() || id.is_empty() {
            return None;
        }
        let d = if d.is_finite() && d > 0.0 { d } else { 0.0 };
        // A clip shorter than the done tail would be "finished" at its first
        // second: only a real episode length can be near its own end.
        if d > DONE_TAIL_S && t >= d - DONE_TAIL_S {
            let entry = EpisodeProgress {
                t: d,
                d,
                at: now_ms,
                done: true,
            };
            map.insert(id.to_owned(), entry.clone());
            return Some(entry);
        }
        if t < MIN_SAVE_S {
            return None;
        }
        let entry = EpisodeProgress {
            t,
            d,
            at: now_ms,
            done: false,
        };
        map.insert(id.to_owned(), entry.clone());
        Some(entry)
    }

    fn map(&self) -> BTreeMap<String, EpisodeProgress> {
        self.owner()
            .map(|owner| self.core.episode_mirror(&owner))
            .unwrap_or_default()
    }

    /// Writes the mirror back, newest first when the cap is reached (the SPA
    /// drops the oldest-touched entries exactly this way).
    fn store(&self, map: BTreeMap<String, EpisodeProgress>) {
        let mut map = map;
        if map.len() > MAX_REMEMBERED {
            let mut rows: Vec<(String, EpisodeProgress)> = map.into_iter().collect();
            rows.sort_by_key(|(_, entry)| std::cmp::Reverse(entry.at));
            rows.truncate(MAX_REMEMBERED);
            map = rows.into_iter().collect();
        }
        if let Some(owner) = self.owner() {
            self.core.set_episode_mirror(&owner, &map);
        }
    }
}

/// What `pending_progress` holds: the POST body, reduced to what `save_
/// podcast_progress` re-sends.
#[derive(Debug, Clone, Copy, Default, Serialize, Deserialize)]
struct PendingBody {
    #[serde(default)]
    position: u32,
    #[serde(default)]
    duration: u32,
    #[serde(default)]
    finished: bool,
}

impl PendingBody {
    fn of(entry: &EpisodeProgress) -> PendingBody {
        PendingBody {
            position: entry.t.round().max(0.0) as u32,
            duration: entry.d.round().max(0.0) as u32,
            finished: entry.done,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn remember(id: &str, t: f64, d: f64) -> Option<EpisodeProgress> {
        let mut map = BTreeMap::new();
        Reports::remember(&mut map, id, t, d, 1_000)
    }

    /// The SPA's two thresholds: under 8 s is a tap, within 15 s of the end is
    /// finished, and the end is stored with its duration so a resume is never
    /// offered from the credits.
    #[test]
    fn a_position_is_remembered_between_the_two_thresholds() {
        assert!(remember("e", 3.0, 600.0).is_none(), "a mistaken tap");
        let entry = remember("e", 8.0, 600.0).expect("eight seconds is a position");
        assert_eq!(entry.t, 8.0);
        assert!(!entry.done);

        let near_end = remember("e", 590.0, 600.0).expect("finished");
        assert!(near_end.done);
        assert_eq!(near_end.t, 600.0, "a finished episode sits at its duration");

        assert!(remember("", 100.0, 600.0).is_none());
        assert!(remember("e", f64::NAN, 600.0).is_none());
    }

    /// A Reports over a signed-in core, as the player's worker owns one.
    fn reports_for(
        core: &Arc<crate::core::Core>,
        runtime: &tokio::runtime::Runtime,
    ) -> (Reports, tokio::sync::watch::Sender<bool>) {
        let (stop, gone) = tokio::sync::watch::channel(false);
        let listens = ListenOutbox::start(Arc::clone(core), runtime.handle(), gone.clone());
        let reports = Reports::new(Arc::clone(core), runtime.handle().clone(), gone, listens);
        (reports, stop)
    }

    fn owner(core: &crate::core::Core) -> String {
        core.me().expect("signed in").user.id.to_string()
    }

    fn episodes_posted(bodies: &[String]) -> Vec<String> {
        bodies
            .iter()
            .map(|body| {
                let value: serde_json::Value = serde_json::from_str(body).expect("json");
                value["episode_id"].as_str().unwrap_or_default().to_owned()
            })
            .collect()
    }

    /// An episode's menu (`podcastProgress.js`): « Marquer comme écouté »
    /// sends `{position: d, duration: d, finished: true}`, « non écouté »
    /// `{position: 0, duration: d, finished: false}` — ONE push each, the web's
    /// body — and the mirror says the same at once: no resume offered after
    /// the first, a fresh start after the second. A menu row without a length
    /// keeps the one the mirror knew.
    #[test]
    fn an_episode_is_marked_heard_then_unheard_with_the_webs_bodies() {
        use crate::player::tests::{Bench, TempDir, core_for};
        let dir = TempDir::new("progress-marked");
        let bench = Bench::start();
        let core = Arc::new(core_for(&dir, bench.base()));
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .expect("runtime");
        let (mut reports, _stop) = reports_for(&core, &runtime);

        reports.podcast_position("ep-1", 100.0, 600.0, 1_000);
        reports.answered();
        reports.podcast_finished("ep-1", 0.0, 2_000);
        reports.answered();
        let heard = reports.mirror()["ep-1"].clone();
        assert!(heard.done);
        assert_eq!(heard.d, 600.0, "the length the mirror knew");
        assert_eq!(reports.resume_point("ep-1", 600.0), None);

        reports.podcast_unplayed("ep-1", 0.0, 3_000);
        reports.answered();
        let fresh = reports.mirror()["ep-1"].clone();
        assert!(!fresh.done);
        assert_eq!(fresh.t, 0.0);
        assert_eq!(fresh.d, 600.0);
        assert_eq!(reports.resume_point("ep-1", 600.0), None, "from the start");

        let bodies: Vec<serde_json::Value> = bench
            .progress()
            .iter()
            .map(|body| serde_json::from_str(body).expect("json"))
            .collect();
        assert_eq!(bodies.len(), 3, "one push per write: {bodies:?}");
        assert_eq!(bodies[1]["position"], 600);
        assert_eq!(bodies[1]["duration"], 600);
        assert_eq!(bodies[1]["finished"], true);
        assert_eq!(bodies[2]["episode_id"], "ep-1");
        assert_eq!(bodies[2]["position"], 0);
        assert_eq!(bodies[2]["duration"], 600);
        assert_eq!(bodies[2]["finished"], false);
        let owner = owner(&core);
        assert!(
            core.cache()
                .pending_progress()
                .pending(&owner)
                .unwrap_or_default()
                .is_empty(),
            "nothing waits once the server took them"
        );
    }

    /// MOBILERS04-00: a position the server ACCEPTED leaves `pending_progress`.
    /// It used to be re-written there (an upsert), so the worker's 1 s tick
    /// re-POSTed it forever. Five ticks after one accepted push: still ONE
    /// POST, and nothing waits.
    #[test]
    fn an_accepted_position_is_never_sent_again() {
        use crate::player::tests::{Bench, TempDir, core_for};
        let dir = TempDir::new("progress-sent");
        let bench = Bench::start();
        let core = Arc::new(core_for(&dir, bench.base()));
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .expect("runtime");
        let (mut reports, _stop) = reports_for(&core, &runtime);

        reports.podcast_position("ep-1", 100.0, 600.0, 1_000);
        reports.answered();
        assert_eq!(bench.progress().len(), 1, "the pause pushes once");
        for _ in 0..5 {
            reports.flush_pending();
            reports.answered();
        }
        let posted = bench.progress().len();
        println!("POSTs after 1 push + 5 ticks: {posted}");
        assert_eq!(posted, 1, "an accepted position is not resent by the ticks");
        assert_eq!(
            core.cache().pending_progress().len(&owner(&core)).unwrap(),
            0,
            "nothing waits once the server accepted it"
        );

        // A later offline write re-arms the flush (the "known empty" shortcut
        // must not swallow it), and it is sent once.
        crate::player::tests::offline(&core);
        reports.podcast_position("ep-2", 200.0, 600.0, 2_000);
        crate::player::tests::online(&core);
        for _ in 0..3 {
            reports.flush_pending();
            reports.answered();
        }
        assert_eq!(episodes_posted(&bench.progress()), vec!["ep-1", "ep-2"]);
    }

    /// A refusal the server would repeat is dropped (it would block every row
    /// behind it); a lost link, a 5xx and an ended session keep the row.
    #[test]
    fn only_a_final_refusal_drops_a_kept_position() {
        use nz_api::ApiError;
        let http = |status| ApiError::Http {
            status,
            message: String::new(),
            code: None,
            retry_after: None,
        };
        assert!(refused_for_good(&http(404)), "the episode is gone");
        assert!(refused_for_good(&http(400)), "a position it rejects");
        for status in [401, 403, 408, 429, 500, 503] {
            assert!(!refused_for_good(&http(status)), "{status} is not final");
        }
        assert!(!refused_for_good(&ApiError::Offline));
        assert!(!refused_for_good(&ApiError::Unauthorized));
    }

    /// The failed flush backs off 2, 4, 8, 16, 32, then 60 s: the 1 s tick
    /// never turns a server in trouble into one POST a second.
    #[test]
    fn a_failed_flush_backs_off() {
        let waits: Vec<u64> = (1..=8).map(|n| flush_backoff(n).as_secs()).collect();
        assert_eq!(waits, vec![2, 4, 8, 16, 32, 60, 60, 60]);
    }

    /// MOBILERS04-00: thirty positions written offline are ALL sent once the
    /// link is back — the 25-per-flush bound spreads them over two ticks — and
    /// the ticks after that send nothing. The old code sent the same first 25
    /// on every tick (125 POSTs over five) and never the last five.
    #[test]
    fn positions_kept_offline_are_each_sent_once_past_the_first_batch() {
        use crate::player::tests::{Bench, TempDir, core_for, offline, online};
        let dir = TempDir::new("progress-batch");
        let bench = Bench::start();
        let core = Arc::new(core_for(&dir, bench.base()));
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .expect("runtime");
        let (mut reports, _stop) = reports_for(&core, &runtime);

        offline(&core);
        for i in 0..30u64 {
            reports.podcast_position(&format!("ep-{i:02}"), 100.0, 600.0, 1_000 + i);
        }
        assert!(bench.progress().is_empty(), "nothing goes out offline");
        assert_eq!(
            core.cache().pending_progress().len(&owner(&core)).unwrap(),
            30
        );

        online(&core);
        for _ in 0..5 {
            reports.flush_pending();
            reports.answered();
        }
        let mut posted = episodes_posted(&bench.progress());
        println!("POSTs after 5 ticks: {}", posted.len());
        assert_eq!(
            posted.len(),
            30,
            "each kept position exactly once: {posted:?}"
        );
        posted.sort();
        posted.dedup();
        assert_eq!(posted.len(), 30, "thirty different episodes");
        assert_eq!(
            core.cache().pending_progress().len(&owner(&core)).unwrap(),
            0
        );
    }

    /// Positions written while the server is still answering the first: the
    /// worker waits for none of them, and the server ends on the newest. The
    /// answer used to be awaited there, in front of any tap.
    #[test]
    fn a_position_never_waits_for_the_answer_of_the_one_before() {
        use crate::player::tests::{Bench, TempDir, core_for};
        let dir = TempDir::new("progress-held");
        let bench = Bench::start();
        let core = Arc::new(core_for(&dir, bench.base()));
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .expect("runtime");
        let (mut reports, _stop) = reports_for(&core, &runtime);
        let gate = bench.hold("/api/podcast/progress");
        reports.podcast_position("ep-1", 100.0, 600.0, 1_000);
        reports.podcast_position("ep-1", 130.0, 600.0, 2_000);
        reports.flush_pending();
        assert!(bench.progress().is_empty(), "nothing was answered yet");
        gate.open();
        reports.answered();
        reports.answered();
        let positions: Vec<serde_json::Value> = bench
            .progress()
            .iter()
            .map(|body| serde_json::from_str::<serde_json::Value>(body).expect("json"))
            .map(|body| body["position"].clone())
            .collect();
        assert_eq!(positions, vec![100, 130], "each once, the newest last");
        assert_eq!(
            core.cache().pending_progress().len(&owner(&core)).unwrap(),
            0
        );
    }

    /// The listen payload is the server's own shape (`nz-model`'s), and an
    /// absent `next_id` is ABSENT rather than `null`.
    #[test]
    fn the_listen_payload_is_the_servers_shape() {
        let payload = nz_model::ListenPayload {
            id: "abc".into(),
            listened: 42,
            next_id: None,
            context: None,
            shuffle: false,
        };
        let value = serde_json::to_value(&payload).expect("serialises");
        assert_eq!(value["id"], serde_json::json!("abc"));
        assert_eq!(value["listened"], serde_json::json!(42));
        assert!(
            value["next_id"].is_null(),
            "an absent next id is null, never a made-up row: {value}"
        );
    }

    /// An episode left playing through a sign-out and another person's sign-in:
    /// its position stays its listener's, waiting for them on the device, and
    /// nothing goes to the server under the new account. Resumed by the new
    /// person, it is theirs.
    #[test]
    fn an_episode_left_playing_is_not_written_under_the_next_account() {
        use crate::player::tests::{Bench, TempDir, core_for};
        let dir = TempDir::new("progress-listener");
        let bench = Bench::start();
        let core = Arc::new(core_for(&dir, bench.base()));
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .expect("runtime");
        let (mut reports, _stop) = reports_for(&core, &runtime);
        let sent = || {
            bench
                .recorded()
                .iter()
                .filter(|request| {
                    request.method == "POST" && request.path == "/api/podcast/progress"
                })
                .count()
        };
        let first = owner(&core);
        reports.follow("ep-1", true);

        let other = r#"{"user":{"id":"other","name":"other"}}"#;
        core.set_me(None);
        core.set_me(Some(serde_json::from_str(other).expect("a person")));
        reports.follow("ep-1", true);
        reports.for_listener(|reports| reports.podcast_position("ep-1", 100.0, 600.0, 1_000));
        assert_eq!(sent(), 0, "not under the wrong account");
        assert!(reports.mirror().is_empty(), "nor shown to it");
        assert_eq!(core.episode_mirror(&first)["ep-1"].t, 100.0);
        assert_eq!(core.cache().pending_progress().len(&first).unwrap(), 1);

        reports.follow("ep-1", false);
        reports.follow("ep-1", true);
        reports.for_listener(|reports| reports.podcast_position("ep-1", 120.0, 600.0, 2_000));
        reports.answered();
        assert_eq!(sent(), 1);
        assert_eq!(reports.mirror()["ep-1"].t, 120.0);
        assert_eq!(core.episode_mirror(&first)["ep-1"].t, 100.0);
    }

    /// A failed position write is sent again [`PROGRESS_RETRY`] (3 s) later,
    /// as the web's `pushToServer` does (`lastSync = now - SYNC_MIN_MS +
    /// 3000`), and once: not at the next 1 s tick, which asked a server that
    /// had just failed again a second later. Old code: the tick 1 s after the
    /// failure re-POSTed it (2 attempts at +1 s); new: 1 attempt until +3 s,
    /// then the retry lands.
    #[test]
    fn a_failed_position_is_sent_again_three_seconds_later() {
        use crate::player::tests::{Bench, TempDir, core_for};
        let dir = TempDir::new("progress-retry");
        let bench = Bench::start();
        let core = Arc::new(core_for(&dir, bench.base()));
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .expect("runtime");
        let (mut reports, _stop) = reports_for(&core, &runtime);
        let attempts = || {
            bench
                .recorded()
                .iter()
                .filter(|request| {
                    request.method == "POST" && request.path == "/api/podcast/progress"
                })
                .count()
        };

        bench.fail_progress(1);
        let failed_at = std::time::Instant::now();
        reports.podcast_position("ep-1", 100.0, 600.0, 1_000);
        reports.answered();
        assert_eq!(attempts(), 1, "the write is tried once");
        assert!(bench.progress().is_empty(), "the server refused it");

        for tick in 1..=2u64 {
            reports.flush_pending_at(failed_at + Duration::from_secs(tick));
        }
        let early = attempts();
        for late in [1, 2] {
            reports.flush_pending_at(failed_at + PROGRESS_RETRY + Duration::from_secs(late));
            reports.answered();
        }
        println!(
            "MEASURE failed position: {early} attempt(s) by +2 s, {} by +4 s, accepted {:?}",
            attempts(),
            episodes_posted(&bench.progress())
        );
        assert_eq!(early, 1, "the ticks before 3 s asked the server again");
        assert_eq!(attempts(), 2, "one retry, once");
        assert_eq!(episodes_posted(&bench.progress()), vec!["ep-1"]);
    }
}
