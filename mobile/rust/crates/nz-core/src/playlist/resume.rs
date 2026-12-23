//! Where each playlist was left: the title, its place in the list, the second.
//! `webapp/src/lib/resume.js`, for the phone.
//!
//! The server keeps it per person (`neezer/webui/playlist_marks.py`), so the way
//! back works from another device; this device keeps its own copy (`kv`), so it
//! works offline and after a process that was killed. The latest of the two wins.
//!
//! **Nothing is sent while music simply goes on**: the `/listen` of every change
//! of title already moves the server's bookmark. One `PUT` leaves when the music
//! stops for good (a pause that lasts, another queue), when the link comes back
//! and at the next start, and only when it says more than the server knows.
//!
//! **A shuffled listening has no place in the list**: it neither reads nor moves
//! the bookmark. The switch (`play.resumePlaylists`, on by default) hides it, the
//! place is still kept.
//!
//! The player is only watched ([`Watch`], one more [`Sink`]): what it says goes
//! to a thread of this module's own, so neither its worker nor a press ever
//! waits for the disk here.

use std::collections::HashMap;
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex, PoisonError, Weak};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use super::{Rows, wire};
use crate::core::{Core, CoreError};
use crate::player::{PlayState, Player, Sink, Snapshot};
use nz_api::{Api, ApiError};

/// The person's switch, the web's own key.
pub const KEY_ON: &str = "play.resumePlaylists";
/// Playlists remembered on the device; the oldest go first.
const MAX: usize = 200;
/// Seconds the server may be behind before it is worth a request.
const STEP: u32 = 10;
/// This close to its end, a title gives way to the next one.
const TAIL: u32 = 10;
/// The first seconds of the first title are not worth a resume.
const HEAD: u32 = 15;
/// A pause shorter than this is not a stop.
const PAUSE: Duration = Duration::from_secs(3);
/// How often the second is read while a playlist plays (memory only: the
/// player keeps its own on disk, which a killed process finds again).
const TICK: Duration = Duration::from_secs(10);
/// What one reconnection may send.
const MAX_SENDS: usize = 10;

/// One bookmark, as this device keeps it.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub(crate) struct Mark {
    /// The title to go on with; `None`: only its place is known.
    #[serde(default)]
    id: Option<String>,
    place: u32,
    t: u32,
    /// Epoch milliseconds.
    at: u64,
    /// The second the server is known to hold for this very title.
    #[serde(default)]
    sent: Option<u32>,
}

impl Mark {
    fn unsent(&self) -> bool {
        self.sent.is_none_or(|sent| sent.abs_diff(self.t) >= STEP)
    }
}

type Kept = HashMap<String, Mark>;

/// Where a playlist goes on: a row of the list as it is NOW, and the second.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Left {
    pub index: u32,
    pub at_s: u32,
    pub title: String,
}

/// Where a mark falls in `rows`, or `None` when the list starts from its top.
/// The title may have moved (its copy nearest to where it was), have left (what
/// took its place), or be past the end: heard through. The rule of
/// `resume.js#whereLeft`.
fn where_left(mark: &Mark, rows: &Rows) -> Option<Left> {
    let copy = mark.id.as_deref().and_then(|id| {
        (0..rows.len())
            .filter(|index| rows[*index].id == id)
            .min_by_key(|index| index.abs_diff(mark.place as usize))
    });
    let mut at = if copy.is_some() { mark.t } else { 0 };
    let mut index = copy.unwrap_or(mark.place as usize);
    let length = rows.0.get(index)?.duration_s;
    if length > 0 && at + TAIL >= length {
        at = 0;
        index += 1;
    }
    let row = rows.0.get(index)?;
    (index > 0 || at >= HEAD).then(|| Left {
        index: index as u32,
        at_s: at,
        title: row.title.clone(),
    })
}

/// Who says « Reprise à… » when a playlist was played away from its page.
pub trait ResumedSink: Send + Sync {
    fn resumed(&self, id: &str, title: &str);
}

/// The bookmarks' part of the [`Core`]: one writer at a time, and the watcher's
/// ear.
#[derive(Default)]
pub(crate) struct Marks {
    kept: Mutex<()>,
    watcher: Mutex<Option<Sender<News>>>,
    resumed: Mutex<Option<Arc<dyn ResumedSink>>>,
}

impl Marks {
    /// The link is back, somebody signed in: what could not be said goes out.
    pub(crate) fn wake(&self) {
        self.tell(News::Link);
    }

    fn tell(&self, news: News) {
        if let Some(watcher) = lock(&self.watcher).as_ref() {
            let _ = watcher.send(news);
        }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |elapsed| elapsed.as_millis() as u64)
}

/// A Deezer playlist the library does not hold has no page of ours to mark.
fn ours(id: &str) -> bool {
    !id.is_empty() && !id.bytes().all(|byte| byte.is_ascii_digit())
}

impl Core {
    /// Where the open playlist `id` goes on, on this device or another, or
    /// `None`: never begun, heard through, or switched off. **0 requests.**
    pub fn playlist_left(&self, id: &str) -> Option<Left> {
        self.left_in(id, || self.playlist_rows(id))
    }

    fn left_in(&self, id: &str, rows: impl FnOnce() -> Option<Rows>) -> Option<Left> {
        if !self.setting::<bool>(KEY_ON).unwrap_or(true) {
            return None;
        }
        where_left(self.marks_kept().get(id)?, &rows()?)
    }

    /// `GET /api/playlist/<id>` for a play away from its page (a card, the
    /// search, the car): its titles, and where the person left it.
    pub(crate) async fn playlist_to_play(
        &self,
        api: &Api,
        id: &str,
    ) -> Result<(Vec<nz_model::Track>, Option<Left>), ApiError> {
        let page = wire::ask_page(api, id).await?;
        self.playlist_heard_of(id, page.resume.as_ref());
        let left = self.left_in(id, || Some(Rows::of(wire::rows_of(&page.tracks))));
        Ok((page.tracks, left))
    }

    /// One listener, the shell's: a card has no line to say it on.
    pub fn subscribe_resumed(&self, sink: Arc<dyn ResumedSink>) {
        *lock(&self.marks.resumed) = Some(sink);
    }

    pub(crate) fn playlist_resumed(&self, id: &str, title: &str) {
        let sink = lock(&self.marks.resumed).clone();
        if let Some(sink) = sink {
            sink.resumed(id, title);
        }
    }

    fn marks_kept(&self) -> Kept {
        self.signed_in()
            .and_then(|owner| self.cache().kv().get(&key(&owner)))
            .unwrap_or_default()
    }

    /// One change of the device's copy, read and written under one lock.
    fn edit_marks<T>(&self, edit: impl FnOnce(&mut Kept) -> T) -> Option<T> {
        let owner = self.signed_in()?;
        let _one = lock(&self.marks.kept);
        let mut kept = self.marks_kept();
        let before = kept.clone();
        let answer = edit(&mut kept);
        while kept.len() > MAX {
            let oldest = kept.iter().min_by_key(|(_, mark)| mark.at);
            let Some(oldest) = oldest.map(|(id, _)| id.clone()) else {
                break;
            };
            kept.remove(&oldest);
        }
        if kept != before
            && let Err(error) = self.cache().kv().set(&key(&owner), &kept)
        {
            // The server has its own.
            tracing::warn!(%error, "where a playlist was left was not kept");
        }
        Some(answer)
    }

    /// The server's bookmark, as a page or a write answers it.
    pub(super) fn playlist_heard_of(&self, id: &str, resume: Option<&wire::Resume>) {
        if let Some(resume) = resume {
            self.edit_marks(|kept| {
                if kept.get(id).is_some_and(|mine| mine.at > resume.at) {
                    return;
                }
                let mark = Mark {
                    id: resume.id.clone(),
                    place: resume.place,
                    t: resume.position,
                    at: resume.at,
                    sent: Some(resume.position),
                };
                kept.insert(id.to_owned(), mark);
            });
        }
        self.marks.wake();
    }

    /// The person drew a new order to hear it from its first title; undone, they
    /// are back where they had left it (`resume.js#takeMark`, `#giveMark`).
    pub(super) fn playlist_order_drawn(&self, id: &str, taken: &Mutex<Option<Mark>>, undone: bool) {
        self.edit_marks(|kept| {
            let mut taken = lock(taken);
            if !undone {
                *taken = kept.remove(id);
            } else if let Some(mark) = taken.take() {
                let back = Mark {
                    at: now_ms(),
                    sent: None,
                    ..mark
                };
                kept.insert(id.to_owned(), back);
            }
        });
        if undone {
            self.marks.wake();
        }
    }

    /// `PUT /api/playlist/<id>/resume`, unless the server already knows.
    async fn send_mark(&self, id: &str) {
        let due = self.edit_marks(|kept| {
            let mark = kept.get_mut(id).filter(|mark| mark.unsent())?;
            let asked = mark.clone();
            mark.sent = Some(mark.t); // asked once: the answer says the rest
            Some(asked)
        });
        let Some(asked) = due.flatten() else {
            return;
        };
        let age = now_ms().saturating_sub(asked.at) / 1000;
        let body = serde_json::json!({
            "id": asked.id, "place": asked.place, "position": asked.t, "age": age,
        });
        let session = self.session_mark();
        let answer = wire::put_resume(self, id, &body).await;
        // The marks are the next person's by now: this answer is not about them.
        if self.still(&session).is_err() {
            return;
        }
        match answer {
            Ok(resume) => self.playlist_heard_of_quietly(id, resume),
            Err(cause) => {
                self.edit_marks(|kept| match cause {
                    // Gone, or no longer ours to read: nothing to say again.
                    CoreError::Server {
                        status: 400 | 404, ..
                    } => {
                        kept.remove(id);
                    }
                    _ => {
                        if let Some(mark) = kept.get_mut(id)
                            && mark.at == asked.at
                        {
                            mark.sent = asked.sent;
                        }
                    }
                });
            }
        }
    }

    /// The answer of a `PUT`: a later one, from another device, wins.
    fn playlist_heard_of_quietly(&self, id: &str, resume: Option<wire::Resume>) {
        let Some(resume) = resume else { return };
        self.edit_marks(|kept| {
            if let Some(mine) = kept.get_mut(id)
                && resume.at > mine.at
                && (resume.id != mine.id || resume.position.abs_diff(mine.t) >= STEP)
            {
                *mine = Mark {
                    id: resume.id,
                    place: resume.place,
                    t: resume.position,
                    at: resume.at,
                    sent: Some(resume.position),
                };
            }
        });
    }

    async fn send_marks_due(&self) {
        let mut due: Vec<(u64, String)> = self
            .marks_kept()
            .into_iter()
            .filter(|(_, mark)| mark.unsent())
            .map(|(id, mark)| (mark.at, id))
            .collect();
        due.sort_unstable_by(|a, b| b.cmp(a));
        for (_, id) in due.into_iter().take(MAX_SENDS) {
            self.send_mark(&id).await;
        }
    }
}

fn key(owner: &str) -> String {
    format!("playlist.marks.{owner}")
}

// -- following the player ------------------------------------------------------

/// What the watcher's thread hears.
enum News {
    Player(Box<Snapshot>),
    Link,
}

/// The player's listener: it hands over and returns.
struct Watch {
    news: Sender<News>,
}

impl Sink for Watch {
    fn on_snapshot(&self, snapshot: Snapshot) {
        let _ = self.news.send(News::Player(Box::new(snapshot)));
    }
    fn on_queue_changed(&self, _version: u64) {}
    fn on_fault(&self, _cause: String) {}
}

/// Follows `player` from here on, for as long as it lives.
pub fn watch(core: &Arc<Core>, player: &Arc<Player>) {
    let (news, heard) = std::sync::mpsc::channel();
    *lock(&core.marks.watcher) = Some(news.clone());
    player.subscribe(Arc::new(Watch { news: news.clone() }));
    let _ = news.send(News::Player(Box::new(player.snapshot())));
    let watcher = Watcher {
        core: Arc::downgrade(core),
        player: Arc::downgrade(player),
        last: None,
        pause: None,
    };
    let thread = std::thread::Builder::new().name("nz-marks".to_owned());
    if let Err(error) = thread.spawn(move || watcher.run(&heard)) {
        tracing::warn!(%error, "the playlists' places are not followed");
    }
}

/// The last look at a playlist being played.
#[derive(Debug, Clone, PartialEq)]
struct Heard {
    playlist: String,
    id: String,
    index: u32,
    length: u32,
    t: u32,
    playing: bool,
}

struct Watcher {
    core: Weak<Core>,
    player: Weak<Player>,
    last: Option<Heard>,
    /// When the pause that began becomes a stop.
    pause: Option<Instant>,
}

impl Watcher {
    fn run(mut self, news: &Receiver<News>) {
        loop {
            let wait = match (self.pause, &self.last) {
                (Some(at), _) => Some(at.saturating_duration_since(Instant::now())),
                (None, Some(last)) if last.playing => Some(TICK),
                _ => None,
            };
            let heard = match wait {
                Some(wait) => news.recv_timeout(wait),
                None => news.recv().map_err(|_| RecvTimeoutError::Disconnected),
            };
            let (Some(core), Some(player)) = (self.core.upgrade(), self.player.upgrade()) else {
                return;
            };
            match heard {
                Ok(News::Player(snapshot)) => {
                    let at = player.position().position_s.max(0.0) as u32;
                    self.look(&core, &player, &snapshot, at);
                }
                Ok(News::Link) => spawn(&core, None),
                Err(RecvTimeoutError::Timeout) if self.pause.is_some() => self.settle(&core),
                Err(RecvTimeoutError::Timeout) => {
                    let at = player.position().position_s.max(0.0) as u32;
                    if let Some(last) = self.last.as_mut() {
                        last.t = at;
                    }
                    // Near its end the next title is what matters, and only the
                    // queue as it is now says which.
                    if let Some(last) = &self.last
                        && last.length > 0
                        && at + TAIL + TICK.as_secs() as u32 >= last.length
                    {
                        note(&core, last, next_of(&player, last));
                    }
                }
                Err(RecvTimeoutError::Disconnected) => return,
            }
        }
    }

    /// One snapshot of the player (`resume.js#follow`).
    fn look(&mut self, core: &Arc<Core>, player: &Player, snapshot: &Snapshot, at: u32) {
        let playing = matches!(snapshot.state, PlayState::Playing | PlayState::Buffering);
        let now = heard(snapshot, at, playing);
        if let Some(last) = &self.last
            && now.as_ref().is_none_or(|now| now.playlist != last.playlist)
        {
            // Another queue took the player: its last second was read at the
            // last tick, the next title it had is no longer anybody's.
            note(core, last, None);
            self.settle(core);
            self.last = None;
        }
        let Some(mut now) = now else { return };
        let Some(last) = self.last.take() else {
            if playing {
                note(core, &now, next_of(player, &now));
            } else {
                // A queue given back after a restart is where it was: only the
                // second a killed process could not say is new.
                recover(core, &now);
                spawn(core, None);
            }
            self.last = Some(now);
            return;
        };
        let moved = last.id != now.id || last.index != now.index;
        let stopped = last.playing && !playing;
        if moved && !stopped {
            now.t = 0; // the clock may still be the last voice's
        }
        if moved || stopped || now.t.abs_diff(last.t) >= STEP {
            note(core, &now, next_of(player, &now));
        }
        if stopped {
            self.pause = Some(Instant::now() + PAUSE);
        } else if playing {
            self.pause = None;
        }
        self.last = Some(now);
    }

    /// The music stopped, or left: tell the server if it knows less.
    fn settle(&mut self, core: &Arc<Core>) {
        self.pause = None;
        if let Some(last) = &self.last {
            spawn(core, Some(last.playlist.clone()));
        }
    }
}

/// What of a snapshot has a place in a playlist.
fn heard(snapshot: &Snapshot, t: u32, playing: bool) -> Option<Heard> {
    let playlist = snapshot.context_id.as_deref().filter(|id| ours(id))?;
    let now = snapshot.current.as_ref()?;
    let length = now.duration_s.max(0.0) as u32;
    (snapshot.context_kind.as_deref() == Some("playlist") && !snapshot.shuffle).then(|| Heard {
        playlist: playlist.to_owned(),
        id: now.id.clone(),
        index: snapshot.index.unwrap_or(0),
        length,
        t: if snapshot.state == PlayState::Ended {
            length
        } else {
            t
        },
        playing,
    })
}

/// The id of the title queued behind this one.
fn next_of(player: &Player, heard: &Heard) -> Option<String> {
    let near = heard.length > 0 && heard.t + TAIL + TICK.as_secs() as u32 >= heard.length;
    near.then(|| {
        player
            .queue_entries()
            .get(heard.index as usize + 1)
            .and_then(|entry| entry.reference())
            .map(str::to_owned)
    })
    .flatten()
}

fn note(core: &Core, heard: &Heard, next: Option<String>) {
    let over = heard.length > TAIL && heard.t + TAIL >= heard.length;
    let (id, place, t) = if over {
        (next, heard.index + 1, 0)
    } else {
        (Some(heard.id.clone()), heard.index, heard.t)
    };
    let online = core.network().is_online();
    core.edit_marks(|kept| {
        // A title reached by itself is known to the server through its /listen.
        let sent = match kept.get(&heard.playlist).filter(|mark| mark.id == id) {
            Some(known) => known.sent,
            None => online.then_some(0),
        };
        let mark = Mark {
            id,
            place,
            t,
            at: now_ms(),
            sent,
        };
        kept.insert(heard.playlist.clone(), mark);
    });
}

/// The process was killed while it played: the title is the mark's, the second
/// is the player's own copy. It was true at least that long after the mark.
fn recover(core: &Core, heard: &Heard) {
    core.edit_marks(|kept| {
        if let Some(mark) = kept.get_mut(&heard.playlist)
            && mark.id.as_deref() == Some(&heard.id)
            && heard.t > mark.t
        {
            mark.at = (mark.at + u64::from(heard.t - mark.t) * 1000).min(now_ms());
            mark.t = heard.t;
        }
    });
}

/// Sends one playlist's bookmark, or all that are due, off this thread. With no
/// runtime yet (nothing was asked since the start) or no link, it stays due.
fn spawn(core: &Arc<Core>, playlist: Option<String>) {
    let Some(runtime) = core.pending_hearts().runtime() else {
        return;
    };
    if !core.network().is_online() {
        return;
    }
    let core = Arc::clone(core);
    runtime.spawn(async move {
        match playlist {
            Some(id) => core.send_mark(&id).await,
            None => core.send_marks_due().await,
        }
    });
}

#[cfg(test)]
mod tests {
    use super::super::testing::PlaylistServer;
    use super::*;
    use crate::player::Command;

    fn mark(id: Option<&str>, place: u32, t: u32) -> Mark {
        Mark {
            id: id.map(str::to_owned),
            place,
            t,
            ..Mark::default()
        }
    }

    fn list(server: &PlaylistServer, numbers: &[usize]) -> Rows {
        Rows::of(numbers.iter().map(|number| server.row(*number)).collect())
    }

    /// The table of `webapp/test/resume.test.mjs`, the same rule on both sides.
    #[test]
    fn the_mark_follows_its_title() {
        let server = PlaylistServer::start(4);
        let find = |mark: Mark, numbers: &[usize]| {
            where_left(&mark, &list(&server, numbers)).map(|left| (left.index, left.at_s))
        };
        let abc = [0, 1, 2, 3];
        assert_eq!(find(mark(Some("t2"), 2, 50), &abc), Some((2, 50)));
        // Moved, held twice (the nearest copy), gone (what took its place).
        assert_eq!(find(mark(Some("t2"), 2, 50), &[2, 1, 0, 3]), Some((0, 50)));
        assert_eq!(find(mark(Some("t1"), 3, 50), &[1, 0, 2, 1]), Some((3, 50)));
        assert_eq!(find(mark(Some("t9"), 2, 50), &abc), Some((2, 0)));
        // Past the end, or the last title heard through: it starts again.
        assert_eq!(find(mark(None, 4, 0), &abc), None);
        assert_eq!(find(mark(Some("t3"), 3, 180), &abc), None);
        // A title heard through gives way to the next one.
        assert_eq!(find(mark(Some("t1"), 1, 175), &abc), Some((2, 0)));
        // The first seconds of the first title are the start.
        assert_eq!(find(mark(Some("t0"), 0, 14), &abc), None);
        assert_eq!(find(mark(Some("t0"), 0, 15), &abc), Some((0, 15)));
        assert_eq!(find(mark(Some("t0"), 0, 40), &[]), None);
    }

    fn snapshot(of: &Player, id: &str, index: u32, state: PlayState) -> Snapshot {
        Snapshot {
            state,
            current: Some(crate::player::NowPlaying {
                id: format!("t{index}"),
                duration_s: 200.0,
                ..Default::default()
            }),
            index: Some(index),
            context_kind: Some("playlist".to_owned()),
            context_id: Some(id.to_owned()),
            ..of.snapshot()
        }
    }

    /// What the watcher keeps, without a sound: each look at the player is given.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn the_place_is_kept_as_the_player_moves() {
        let server = PlaylistServer::start(6);
        let core = Arc::new(server.core("marks").await);
        let id = server.id().to_owned();
        core.playlist(&id).await.expect("the page");
        let player = tokio::task::block_in_place(|| Player::open(Arc::clone(&core))).expect("one");
        let mut watcher = Watcher {
            core: Arc::downgrade(&core),
            player: Arc::downgrade(&player),
            last: None,
            pause: None,
        };
        let left = || core.playlist_left(&id).map(|left| (left.index, left.at_s));
        let snapshot = |index, state| snapshot(&player, &id, index, state);
        let mut look = |shot: &Snapshot, at| watcher.look(&core, &player, shot, at);
        use PlayState::{Ended, Paused, Playing};

        look(&snapshot(2, Playing), 0);
        assert_eq!(left(), Some((2, 0)));
        look(&snapshot(2, Paused), 62);
        assert_eq!(left(), Some((2, 62)), "a pause says where");
        // A title chosen by hand moves it; the clock is still the last voice's.
        look(&snapshot(4, Playing), 62);
        assert_eq!(left(), Some((4, 0)));
        // A shuffled listening neither moves it nor loses it.
        let mut shuffled = snapshot(1, Playing);
        shuffled.shuffle = true;
        look(&shuffled, 80);
        assert_eq!(left(), Some((4, 0)));
        // A queue given back after a killed process: only the second is new.
        look(&snapshot(4, Paused), 71);
        assert_eq!(left(), Some((4, 71)));
        // Off: hidden, still kept.
        core.set_setting_text(KEY_ON, "false").expect("off");
        assert_eq!(left(), None);
        core.set_setting_text(KEY_ON, "true").expect("on");
        assert_eq!(left(), Some((4, 71)));
        // The last title heard through: the next « Lire » starts again.
        look(&snapshot(5, Playing), 0);
        look(&snapshot(5, Ended), 0);
        assert_eq!(left(), None);
        tokio::task::block_in_place(|| {
            player.command(Command::Pause, 1);
            player.shutdown();
            drop(player);
        });
    }
}
