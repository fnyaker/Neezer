//! THIS device driving somebody else's player: the controlling side.
//!
//! The protocol is `nz_remote::controller`'s (`SC5`, extracted from the desktop's
//! `wiring/remote_controller.rs`): the read of `/api/remote/state` (the position
//! line, the `ack` hold that keeps a tap from flickering back, the queue read
//! once per `qv`), the outbox and its rule "a command is never carried over an
//! outage", the grant and its levels, the reconnect loop, and the token a pasted
//! link yields. What lives here is the half that knows this app:
//!
//! - [`Loan`], the local VIEW of the owner's player — `nz_player`'s state
//!   machine, whose effects are DROPPED (`mode.js`: a controller sounds nothing,
//!   reports nothing and stores nothing of the owner's). It is what the "Contrôle
//!   distant" screen draws, next to the owner's queue;
//! - [`Loan::send`], one transport command from that screen: applied locally at
//!   once (a tap answers in the same frame), then POSTed; a level that refuses it
//!   changes NOTHING and returns the sentence the toast prints;
//! - [`Loan::tick`]: what the owner said (adopted) and the playhead along the
//!   published line. The owner's mirrored settings are KEPT IN MEMORY
//!   ([`Loan::owner_settings`]) and never written to this device's store
//!   (`mode.js`: driving a friend's player never rewrites yours).
//!
//! # Why a screen rather than rebinding the whole app
//!
//! The SPA rebinds its player store (`controller.js#rebindPlayer`), so every
//! screen drives the owner's player. The desktop deliberately does not, for a
//! reason that holds on the phone too: the shell's player goes through ONE action
//! path (`PlaybackConnection`, the Media3 session, the notification) that a lot
//! may not replace, and a loan that leaves the phone's own queue playing in the
//! background must not be reachable by a stray tap. The loan's transport
//! therefore lives in its own screen — the desktop's `Contrôle distant`, the
//! phone's `Routes.RemoteClaim` — with the owner's queue under it, and the
//! banner says whose player it drives everywhere else (party-remote.md).

use std::sync::{Arc, Mutex, MutexGuard};

use nz_api::Api;
use nz_player::{Command as WireCommand, PlayerState};
use nz_remote::controller::{self, Controller, Grant, Phase, Sent};

use crate::core::{Core, CoreError};
use crate::lists::Row;

use super::view::{GrantView, NowView, StatusView};

/// How long a lease on the view is held: nothing waits inside these calls, so a
/// poisoned lock is a bug, not a state a screen must handle.
fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|error| error.into_inner())
}

/// The controller side of the service.
pub(crate) struct Loan {
    core: Arc<Core>,
    api: super::wire::Follow,
    /// The owner's player as this device sees it. Replaced wholesale by every
    /// read (`nz_remote::controller::adopt`), never mutated in place.
    view: Mutex<PlayerState>,
    /// The rows the screen draws.
    queue: Mutex<Rows>,
    /// The owner's mirrored settings as its last read published them: the
    /// owner's, held apart from this device's own store.
    owner_settings: Mutex<Option<serde_json::Value>>,
    /// What the last « Vider la file » dropped of the driven queue, in the order
    /// it was shown, and the title it was behind.
    cleared: Mutex<Option<(String, Vec<Arc<nz_player::Entry>>)>>,
}

/// The owner's queue as the screen draws it.
#[derive(Default)]
struct Rows {
    /// The `qv` of the queue the controller held when these were taken.
    qv: String,
    /// Moves with every change of the rows.
    version: u64,
    rows: Vec<Row>,
    /// Taken from the view while a queue could not be downloaded.
    stand_in: bool,
}

impl Loan {
    /// The client of the session as it is NOW (see [`super::wire::Follow`]).
    pub(crate) fn api(&self) -> Arc<Api> {
        self.api.current(&self.core)
    }

    pub(crate) fn new(core: Arc<Core>, api: Arc<Api>) -> Loan {
        Loan {
            core,
            api: super::wire::Follow::new(api),
            view: Mutex::new(PlayerState::new()),
            queue: Mutex::new(Rows::default()),
            owner_settings: Mutex::new(None),
            cleared: Mutex::new(None),
        }
    }

    /// The loan `/api/me` reports, if this session is one. `None` for every
    /// ordinary login — which is how a screen knows it is on its own app.
    pub(crate) fn grant(&self) -> Option<Grant> {
        let me = self.core.me()?;
        Grant::from_me(&me)
    }

    /// Wire the process's controller to a grant WITHOUT starting its loop: the
    /// banner paints before the first read, and a test drives `flush` /
    /// `read_once` itself.
    pub(crate) fn wire(self: &Arc<Self>, grant: Grant, runtime: tokio::runtime::Handle) {
        Controller::ensure(self.api(), runtime, grant);
    }

    /// Drive one of the account's own devices, already reached (`own.rs`).
    pub(crate) fn start_own(
        &self,
        aim: controller::Aim,
        name: &str,
        runtime: tokio::runtime::Handle,
    ) {
        *lock(&self.view) = PlayerState::new();
        *lock(&self.queue) = Rows::default();
        *lock(&self.cleared) = None;
        let api = self.api();
        Controller::ensure_own(Arc::clone(&api), runtime, aim, name).spawn(api);
    }

    /// One command for the driven player, shown here at once; the loop posts it.
    pub(crate) fn submit(&self, command: WireCommand) -> Result<(), CoreError> {
        let controller = Controller::get().ok_or_else(|| CoreError::Unsupported {
            feature: "remote:loan".to_owned(),
        })?;
        let now = controller::now_ms().max(0) as u64;
        match controller.submit(&mut lock(&self.view), command, now) {
            Sent::Sent => Ok(()),
            Sent::Refused(refusal) => Err(CoreError::Invalid {
                detail: refusal.to_owned(),
            }),
        }
    }

    /// « Vider la file » of the driven player.
    pub(crate) fn clear_upcoming(&self) -> Result<(), CoreError> {
        let kept = {
            let view = lock(&self.view);
            let after = usize::try_from(view.index() + 1).unwrap_or(0);
            let rows = view.queue().iter().skip(after).cloned().collect();
            view.current()
                .map(|playing| (playing.key().to_owned(), rows))
        };
        self.submit(WireCommand::clear_upcoming())?;
        *lock(&self.cleared) = kept;
        Ok(())
    }

    /// « Annuler »: those rows go back behind the title they followed, once,
    /// without the ones that are there again (`controller.js#putBack`). Behind
    /// another title, they belong to a queue that is gone.
    pub(crate) fn undo_clear(&self) -> Result<(), CoreError> {
        let Some((playing, rows)) = lock(&self.cleared).take() else {
            return Ok(());
        };
        let back: Vec<nz_player::Entry> = {
            let view = lock(&self.view);
            if view.current().is_none_or(|now| now.key() != playing) {
                return Ok(());
            }
            let have: std::collections::HashSet<&str> =
                view.queue().iter().map(|row| row.key()).collect();
            rows.iter()
                .filter(|row| row.is_playable() && !have.contains(row.key()))
                .map(|row| nz_player::Entry::clone(row))
                .collect()
        };
        for some in back.chunks(nz_player::MAX_ADD) {
            self.submit(WireCommand::add_to_queue(some.to_vec()))?;
        }
        Ok(())
    }

    /// Start (or resume) the traffic for this grant: the process's one controller,
    /// on the session's client, with the rules of the crate's own loop.
    pub(crate) fn start(self: &Arc<Self>, grant: Grant, runtime: tokio::runtime::Handle) {
        let api = self.api();
        let controller = Controller::ensure(Arc::clone(&api), runtime, grant);
        controller.spawn(api);
    }

    pub(crate) fn controller(&self) -> Option<Controller> {
        Controller::get()
    }

    /// The banner: phase, whether the owner's player answers, the grant, the last
    /// cause, and what the person may do.
    pub(crate) fn status(&self, restored: Option<String>) -> StatusView {
        let mut view = StatusView {
            restored,
            ..StatusView::default()
        };
        let Some(controller) = Controller::get() else {
            return view;
        };
        let status = controller.status();
        view.phase = status.phase();
        view.online = status.online;
        view.error = status.error.clone();
        view.fault = status.fault.clone();
        view.faults = status.faults;
        view.grant = status.grant.as_ref().map(GrantView::from);
        view.version = status.version;
        view
    }

    /// Where the owner's track is right now, on the owner's published line
    /// (`controller.js#position`): the hot read the progress bar calls per frame,
    /// and nothing is pushed while the screen is off.
    pub fn position(&self) -> f64 {
        Controller::get()
            .map(|controller| controller.position())
            .unwrap_or(0.0)
    }

    /// The loan's view, as the "Contrôle distant" screen draws it.
    pub(crate) fn now(&self) -> NowView {
        let (position, online, qv) = match Controller::get() {
            Some(controller) => (
                controller.position(),
                controller.status().online,
                controller.queue_version(),
            ),
            None => (0.0, false, String::new()),
        };
        let view = lock(&self.view);
        let track = view.current().map(row_of);
        let read = lock(&self.queue);
        NowView {
            track,
            playing: view.playing(),
            index: view.index(),
            len: view.len() as u32,
            position_s: position,
            duration_s: view.duration(),
            volume: view.volume(),
            muted: view.muted(),
            shuffle: view.shuffle(),
            repeat: repeat_wire(view.repeat()),
            status: if view.current().is_none() {
                "idle".to_owned()
            } else if view.playing() {
                "playing".to_owned()
            } else {
                "paused".to_owned()
            },
            online,
            queue_version: if read.qv == qv {
                read.version
            } else {
                read.version.wrapping_add(1)
            },
            context: view.context().cloned(),
        }
    }

    /// The owner's queue, as the rows a windowed list draws — read once per `qv`
    /// the server reports (`controller.js#loadQueue`).
    pub(crate) fn queue(&self) -> Vec<Row> {
        lock(&self.queue).rows.clone()
    }

    /// One transport command from the loan's screen: applied at ONCE, then sent.
    ///
    /// The local application is the SPA's `rebindPlayer`, and it happens BEFORE
    /// the network so the button answers in the same frame. A command the grant
    /// does not allow is refused before it touches the view, so a `queue`-only
    /// link can never make this screen lie about the owner's player.
    pub(crate) fn send(&self, transport: Transport) -> Result<(), CoreError> {
        let Some(controller) = Controller::get() else {
            return Err(CoreError::Unsupported {
                feature: "remote:loan".to_owned(),
            });
        };
        let refusal = match &transport {
            Transport::Add(_) | Transport::PlayNext(_) => {
                "Aucun de ces titres ne peut être envoyé à ce lecteur."
            }
            _ => "Ce titre n'est plus dans la file de ce lecteur.",
        };
        let Some(wire) = transport.wire(&self.queue()) else {
            return Err(CoreError::Invalid {
                detail: refusal.to_owned(),
            });
        };
        let now = controller::now_ms().max(0) as u64;
        let mut view = lock(&self.view);
        match controller.submit(&mut view, wire, now) {
            Sent::Sent => Ok(()),
            // The refusal is a French sentence from the crate's own table: the UI
            // shows it and nothing changed.
            Sent::Refused(refusal) => Err(CoreError::Invalid {
                detail: refusal.to_owned(),
            }),
        }
    }

    /// Send what is waiting, now (the tap's own POST). A refusal is the server's
    /// and is reported, never retried.
    ///
    /// Waits for a held drag (`COALESCE`) with it: the loop posts it too, and
    /// whoever comes first finds it due.
    pub(crate) async fn flush(&self) {
        let Some(controller) = Controller::get() else {
            return;
        };
        while let Some(due) = controller.due_in() {
            tokio::time::sleep(due).await;
            controller.flush(&self.api()).await;
        }
    }

    /// One step of the owner's traffic, for a test that owns the events: read
    /// `/remote/state`, adopt, follow the line.
    pub(crate) async fn read_once(&self) -> controller::ReadStep {
        let Some(controller) = Controller::get() else {
            return controller::ReadStep::Failed;
        };
        let step = controller.read_once(&self.api()).await;
        self.adopt();
        step
    }

    /// Take what the owner said and apply it to the view; then move the playhead
    /// along the published line at the shell's own rate (`controller.js#tick`).
    /// Returns whether anything moved, so the screen repaints once per change.
    pub(crate) fn tick(&self) -> bool {
        let Some(controller) = Controller::get() else {
            return false;
        };
        let now = controller::now_ms().max(0) as u64;
        let mut changed = self.adopt();
        if controller.follow_line(&mut lock(&self.view)) {
            changed = true;
        }
        let _ = now;
        changed
    }

    /// Adopt the owner's state, and hold the owner's mirrored settings apart.
    ///
    /// The settings are the OWNER's: on the phone the loan is a screen and this
    /// device's own player keeps playing with its own Réglages, so they are kept
    /// in memory ([`Loan::owner_settings`]) and never written to the device's
    /// store (`lib/remote/mode.js`, "driving a friend's player never rewrites
    /// yours"). A read costs zero writes.
    fn adopt(&self) -> bool {
        let Some(controller) = Controller::get() else {
            return false;
        };
        let now = controller::now_ms().max(0) as u64;
        let (outcome, stand_in) = {
            let mut view = lock(&self.view);
            let outcome = controller.take_read(&mut view, now);
            // The queue did not load: the rows are the view's, so that its index
            // names one of them (`controller.js#applyState`).
            let stand_in: Option<Vec<Row>> = outcome
                .queue_missing
                .then(|| view.queue().iter().map(|entry| row_of(entry)).collect());
            (outcome, stand_in)
        };
        if let Some(settings) = outcome.settings.filter(serde_json::Value::is_object) {
            *lock(&self.owner_settings) = Some(settings);
        }
        // The queue only when its version moved: 4 000 rows are cloned once per
        // change, never once per read.
        let qv = controller.queue_version();
        let landed = {
            let held = lock(&self.queue);
            held.qv != qv || (held.stand_in && outcome.adopted)
        };
        let rows = match stand_in {
            Some(rows) => Some((rows, true)),
            None if landed => Some((controller.queue().iter().map(row_of).collect(), false)),
            None => None,
        };
        if let Some((rows, stand_in)) = rows {
            let mut held = lock(&self.queue);
            held.qv = qv;
            held.version = held.version.wrapping_add(1);
            held.rows = rows;
            held.stand_in = stand_in;
        }
        outcome.adopted
    }

    /// The owner's mirrored settings as its player last published them, for a
    /// screen that shows « Réglages du lecteur de … ». `None` before the first
    /// read that carried them.
    pub(crate) fn owner_settings(&self) -> Option<serde_json::Value> {
        lock(&self.owner_settings).clone()
    }

    /// `POST /api/remote/leave`: the loan ends here, and nothing is sent anywhere
    /// afterwards. The answer names the account the server handed back, which the
    /// "Contrôle terminé" card prints.
    pub(crate) async fn leave(&self) -> Result<Option<String>, CoreError> {
        if let Some(controller) = Controller::get() {
            controller.stop();
        }
        let left = super::wire::leave(&self.api()).await?;
        // Only the account the SERVER names: with none, the person has no
        // session of their own to go back to, and the owner's name is not it.
        Ok(left.restored)
    }

    /// The loan ends on THIS device whatever the server said: a leave that could
    /// not be delivered (a 500, a cut link) must not keep the person inside the
    /// friend's session here. The loop is stopped (by [`Loan::leave`]) and the
    /// grant is dropped from the session in memory; the server's own end of the
    /// loan lapses with its token.
    pub(crate) fn end_locally(&self) {
        if let Some(mut me) = self.core.me() {
            me.remote = None;
            self.core.set_me(Some(me));
        }
    }

    /// Stop the loop without touching the server (a logout, a cut).
    pub(crate) fn stop(&self) {
        if let Some(controller) = Controller::get() {
            controller.stop();
        }
    }
}

/// The wire's spelling of a repeat mode (`host::repeat_wire`, `remote.py`).
pub(crate) fn repeat_wire(repeat: nz_player::Repeat) -> String {
    nz_remote::host::repeat_wire(repeat).to_owned()
}

/// A wire entry as the row a list draws.
fn row_of(entry: &nz_player::Entry) -> Row {
    let artists = {
        let names = entry
            .artists
            .iter()
            .map(|artist| artist.name.as_str())
            .filter(|name| !name.is_empty())
            .collect::<Vec<_>>()
            .join(", ");
        if names.is_empty() {
            entry.artist_name().to_owned()
        } else {
            names
        }
    };
    Row {
        artist_refs: Vec::new(),
        key: entry.key().to_owned(),
        id: entry.reference().unwrap_or_default().to_owned(),
        title: entry.title.clone(),
        artists,
        album: entry
            .album
            .as_ref()
            .map(|album| album.title.clone())
            .unwrap_or_default(),
        album_id: entry
            .album
            .as_ref()
            .and_then(|album| album.id.clone().or_else(|| album.deezer_id.clone())),
        duration_s: entry.duration,
        cover: entry.cover.clone(),
        explicit: entry.is_explicit(),
        liked: false,
        disliked: false,
        unavailable: entry.is_unavailable(),
        downloaded: entry.is_local(),
        source: entry.source_name().to_owned(),
        position: 0,
        played_at: 0,
        added_at: 0,
        gain: entry.gain,
    }
}

/// One transport command from the loan's screen, in the phone's own vocabulary.
///
/// `commands.js#commandFor`'s table is the SPA's; this is what the "Contrôle
/// distant" screen offers, and it names no op that table does not have. What a
/// level refuses is the crate's to say (`Grant::allows`), never this file's.
#[derive(Debug, Clone, PartialEq)]
pub enum Transport {
    Play,
    Pause,
    Toggle,
    Next,
    Prev,
    /// A drag on the seek bar (`controller.js#watchSeek`).
    Seek(f64),
    /// A tap on the owner's queue.
    Jump(u32),
    /// A drag on the volume fader — the crate's own 150 ms coalescing keeps a
    /// burst of these to one request.
    Volume(f64),
    Mute,
    Shuffle,
    Repeat,
    /// « Retirer de la file » on a row of the owner's queue.
    Remove(u32),
    /// A row moved (« Lire ensuite » moves it right after the playing one).
    Move {
        from: u32,
        to: u32,
    },
    /// « Vider la suite »: everything after the playing row.
    Clear,
    /// « Ajouter à la file de … »: titles at the end of the owner's queue.
    Add(Vec<Row>),
    /// « Lire ensuite sur … »: titles right after the owner's playing one.
    PlayNext(Vec<Row>),
}

impl Transport {
    /// The wire command this button means, against the owner's queue as this
    /// screen last read it, or `None` when it means nothing to send (a row that
    /// is no longer there, a list with nothing the server could name —
    /// `commandFor` returns `null` for both).
    ///
    /// A row is named by its index AND its key (`commands.js#resolveIndex`):
    /// between this screen reading the queue and the command landing, the owner
    /// may have moved it (a Flow top-up, their own edit), and a jump to the wrong
    /// title is worse than none.
    pub fn wire(self, queue: &[Row]) -> Option<WireCommand> {
        let named = |i: u32| -> Option<String> {
            queue
                .get(i as usize)
                .map(|row| row.key.clone())
                .filter(|key| !key.is_empty())
        };
        Some(match self {
            Transport::Play => WireCommand::play(),
            Transport::Pause => WireCommand::pause(),
            Transport::Toggle => WireCommand::toggle(),
            Transport::Next => WireCommand::next(),
            Transport::Prev => WireCommand::prev(),
            Transport::Seek(s) => WireCommand::seek(s.max(0.0)),
            Transport::Jump(index) => match named(index) {
                Some(key) => WireCommand::jump_named(index as usize, key),
                None => WireCommand::jump(index as usize),
            },
            Transport::Volume(v) => WireCommand::set_volume(v.clamp(0.0, 1.0)),
            Transport::Mute => WireCommand::toggle_mute(),
            Transport::Shuffle => WireCommand::toggle_shuffle(),
            Transport::Repeat => WireCommand::cycle_repeat(),
            Transport::Remove(index) => WireCommand::remove_named(index as usize, named(index)?),
            Transport::Move { from, to } => WireCommand::Move {
                args: nz_player::MoveArgs {
                    i: i64::from(from),
                    id: Some(named(from)?),
                    to: i64::from(to),
                },
            },
            Transport::Clear => WireCommand::clear_upcoming(),
            Transport::Add(rows) => WireCommand::add_to_queue(entries(&rows)?),
            Transport::PlayNext(rows) => WireCommand::play_next(entries(&rows)?),
        })
    }
}

/// The titles a list sends, as `commands.js` packs them: only what can stand in
/// a URL path segment (the server drops any other), at most `MAX_ADD` of them.
fn entries(rows: &[Row]) -> Option<Vec<nz_player::Entry>> {
    let out = rows
        .iter()
        .map(super::host::entry_of)
        .filter(nz_player::Entry::is_playable)
        .take(nz_player::MAX_ADD)
        .collect::<Vec<_>>();
    (!out.is_empty()).then_some(out)
}

/// The phase a banner prints as one word, for the Kotlin side's own copy test.
pub fn phase_label(phase: Phase, online: bool) -> &'static str {
    phase.label(online)
}
