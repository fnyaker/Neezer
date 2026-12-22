//! « Je n'aime pas » — a title or an artist (`webapp/src/lib/actions.js`:
//! `toggleDislike`, `toggleArtistDislike`, `dropArtistAhead`).
//!
//! One place for every screen: the tap paints at once, the queue the server
//! chose loses what the person no longer wants, the writes about one title or
//! one artist leave in the order of the taps and only the last one speaks. A
//! refusal goes back to what the server is known to hold, with its cause.

use std::collections::HashMap;

use gpui_kit::Context;
use nz_api::{ApiError, Lane};
use nz_model::{ArtistDislikeAnswer, DislikeAnswer, FavoriteIds, Track};
use nz_player::{Command, Effect, Entry, IndexArgs, Repeat};

use crate::state::{AppEvent, AppState};
use crate::toast::{Action, ToastKind};

/// `actions.js#GENERATED`: the queues the server chose, title after title.
const GENERATED: [&str; 5] = ["flow", "radio", "artist-radio", "reco", "genre-radio"];

/// An artist as « Je n'aime pas » names it: every id a list may hold for it,
/// the catalogue's last (it is the one the server is given).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Person {
    ids: Vec<String>,
    pub name: String,
}

impl Person {
    /// `None` without an id: nothing the server could be told.
    pub fn new(
        ids: impl IntoIterator<Item = impl Into<String>>,
        name: impl Into<String>,
    ) -> Option<Self> {
        let mut ids: Vec<String> = ids
            .into_iter()
            .map(Into::into)
            .filter(|id| !id.is_empty())
            .collect();
        ids.sort_by_key(|id| id.bytes().all(|byte| byte.is_ascii_digit()));
        ids.dedup();
        (!ids.is_empty()).then(|| Self {
            ids,
            name: name.into(),
        })
    }

    fn sent(&self) -> &str {
        self.ids.last().map_or("", String::as_str)
    }
}

/// A title: the key the lists hold it by, and what a request calls it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Title {
    key: String,
    reference: String,
}

impl Title {
    pub fn of(track: &Track) -> Option<Self> {
        let entry = crate::state::entry_from_track(track);
        let reference = entry.reference().filter(|id| !id.is_empty())?.to_owned();
        Some(Self {
            key: entry.key().to_owned(),
            reference,
        })
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Subject {
    Artist(Person),
    Title(Title),
}

impl Subject {
    fn lane(&self) -> String {
        match self {
            Subject::Artist(person) => format!("artist:{}", person.sent()),
            Subject::Title(title) => format!("title:{}", title.key),
        }
    }
}

/// One tap.
#[derive(Clone, Debug)]
struct Tap {
    subject: Subject,
    on: bool,
    /// « Annuler » and the lists of Réglages: the gesture is its own answer.
    quiet: bool,
    /// An undo gives back the follow the dislike ended.
    follow: bool,
    /// The title playing was theirs and was left.
    skipped: bool,
}

/// What is on its way about one subject.
struct Flight {
    /// What the server holds, as far as this session knows.
    server: bool,
    /// The last tap made meanwhile: it leaves when this one lands.
    next: Option<Tap>,
}

/// What the server answered.
#[derive(Debug)]
enum Answer {
    Artist(ArtistDislikeAnswer),
    Title(DislikeAnswer),
}

/// A write that landed, or the list read at login.
#[derive(Debug)]
pub struct Landed {
    session: u64,
    what: What,
}

#[derive(Debug)]
enum What {
    Write(Tap, Result<Answer, ApiError>),
    Known(FavoriteIds),
}

/// A follow another action moved: the dislike ended it, or its undo gave it
/// back. An open artist page follows.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FollowMoved {
    pub ids: Vec<String>,
    pub on: bool,
}

impl gpui_kit::EventEmitter<FollowMoved> for AppState {}

/// This account's « Je n'aime pas », for the session.
#[derive(Default)]
pub struct Dislikes {
    artists: HashMap<String, bool>,
    titles: HashMap<String, bool>,
    /// A title was taken off the list in this session.
    retired: bool,
    flights: HashMap<String, Flight>,
    /// Which account the answers belong to: an older one's are dropped.
    session: u64,
    /// Bumped by every tap and every landing: a list read before one of them
    /// may not speak over it.
    moves: u64,
    /// The title playing must be left as soon as something follows it.
    leave: Option<String>,
}

impl Dislikes {
    /// `None` when nothing was read or done about this artist.
    pub fn artist<'a>(&self, ids: impl IntoIterator<Item = &'a str>) -> Option<bool> {
        let mut known = None;
        for id in ids {
            match self.artists.get(id) {
                Some(true) => return Some(true),
                Some(false) => known = Some(false),
                None => {}
            }
        }
        known
    }

    pub fn title(&self, track: &Track) -> bool {
        Title::of(track).is_some_and(|title| self.holds(&title.key))
    }

    /// Taken off « Je n'aime pas » in this session.
    pub fn left(&self, track: &Track) -> bool {
        // Asked of every row at every paint: nothing is built until one left.
        self.retired
            && Title::of(track).is_some_and(|title| self.titles.get(&title.key) == Some(&false))
    }

    fn holds(&self, key: &str) -> bool {
        self.titles.get(key).copied().unwrap_or(false)
    }

    /// A page or a list asked now may be read with [`Dislikes::learn_artist`].
    pub fn asked(&self) -> u64 {
        self.moves
    }

    /// What a page says of an artist, unless a tap happened since it was asked.
    pub fn learn_artist<'a>(
        &mut self,
        ids: impl IntoIterator<Item = &'a str>,
        disliked: bool,
        asked_at: u64,
    ) {
        if asked_at == self.moves {
            for id in ids.into_iter().filter(|id| !id.is_empty()) {
                self.artists.insert(id.to_owned(), disliked);
            }
        }
    }

    pub fn learn_title(&mut self, track: &Track, asked_at: u64) {
        if asked_at == self.moves
            && let Some(title) = Title::of(track)
        {
            self.titles.insert(title.key, true);
        }
    }

    /// Following an artist takes the dislike back (the server says which ids).
    pub fn forgive_artist(&mut self, ids: &[String]) {
        if !ids.is_empty() {
            self.moves += 1;
            for id in ids {
                self.artists.insert(id.clone(), false);
            }
        }
    }

    fn mark(&mut self, subject: &Subject, on: bool) {
        self.moves += 1;
        match subject {
            Subject::Artist(person) => {
                for id in &person.ids {
                    self.artists.insert(id.clone(), on);
                }
            }
            Subject::Title(title) => {
                self.titles.insert(title.key.clone(), on);
                self.retired |= !on;
            }
        }
    }

    pub(crate) fn forget_account(&mut self) {
        *self = Self {
            session: self.session + 1,
            ..Self::default()
        };
    }

    fn theirs(&self, entry: &Entry) -> bool {
        entry.artist.as_ref().is_some_and(|artist| {
            self.artist(
                [artist.id.as_deref(), artist.deezer_id.as_deref()]
                    .into_iter()
                    .flatten(),
            ) == Some(true)
        })
    }
}

/// « Je n'aime pas » goes to the server the person is on: an older one has no
/// such route, and its bare 404 would say nothing.
fn cause(error: &ApiError, subject: &Subject) -> String {
    match (error, subject) {
        (
            ApiError::Http {
                status: 404 | 405, ..
            },
            Subject::Artist(person),
        ) if person.sent().bytes().all(|byte| byte.is_ascii_digit()) => {
            "ce serveur est trop ancien, il faut le mettre à jour".to_owned()
        }
        _ => error.cause_fr(),
    }
}

impl AppState {
    /// « Je n'aime pas cet artiste », or back.
    pub fn dislike_artist(&mut self, person: Person, on: bool, cx: &mut Context<Self>) {
        self.tap(Subject::Artist(person), on, false, false, cx);
    }

    /// « Je n'aime pas » on a title, or back, from what is known of it.
    pub fn toggle_title_dislike(&mut self, track: &Track, cx: &mut Context<Self>) {
        let Some(title) = Title::of(track) else {
            return;
        };
        let on = !self.dislikes.holds(&title.key);
        self.tap(Subject::Title(title), on, false, false, cx);
    }

    /// « Aimer »: said when the server has it, or why it does not.
    pub fn like_title(&self, track: &Track) {
        let (Some(title), Some(api)) = (Title::of(track), self.api.clone()) else {
            return;
        };
        let events = self.events.clone();
        self.runtime.spawn(async move {
            let answer = api.favorite(&title.reference, true).await;
            events.send(AppEvent::Liked(answer));
        });
    }

    /// « Retirer », from a list of what the person does not like: the row that
    /// leaves is the answer, and it comes back if the server refuses.
    pub fn retire_dislike(&mut self, subject: Subject, cx: &mut Context<Self>) {
        self.tap(subject, false, true, false, cx);
    }

    /// The button of a toast (« Annuler », « Ne plus le recommander »).
    pub fn run_toast_action(&mut self, id: u64, cx: &mut Context<Self>) {
        let action = self
            .toasts
            .items()
            .iter()
            .find(|toast| toast.id == id)
            .and_then(|toast| toast.action.clone());
        self.toasts.dismiss(id);
        match action {
            Some(Action::Undo { subject, follow }) => self.tap(subject, false, true, follow, cx),
            Some(Action::DislikeArtist(person)) => self.dislike_artist(person, true, cx),
            None => {}
        }
        cx.notify();
    }

    fn tap(
        &mut self,
        subject: Subject,
        on: bool,
        quiet: bool,
        follow: bool,
        cx: &mut Context<Self>,
    ) {
        if self.api.is_none() {
            return;
        }
        self.dislikes.mark(&subject, on);
        let skipped = on && self.drop_ahead(&subject, cx);
        let tap = Tap {
            subject,
            on,
            quiet,
            follow,
            skipped,
        };
        match self.dislikes.flights.get_mut(&tap.subject.lane()) {
            Some(flight) => flight.next = Some(tap),
            None => self.take_off(tap, !on),
        }
        cx.notify();
    }

    fn take_off(&mut self, tap: Tap, server: bool) {
        let Some(api) = self.api.clone() else {
            return;
        };
        self.dislikes
            .flights
            .insert(tap.subject.lane(), Flight { server, next: None });
        let events = self.events.clone();
        let session = self.dislikes.session;
        self.runtime.spawn(async move {
            let answer = match &tap.subject {
                Subject::Artist(person) => api
                    .dislike_artist(person.sent(), tap.on, &person.name, tap.follow)
                    .await
                    .map(Answer::Artist),
                Subject::Title(title) => api
                    .dislike(&title.reference, tap.on)
                    .await
                    .map(Answer::Title),
            };
            events.send(AppEvent::Disliked(Box::new(Landed {
                session,
                what: What::Write(tap, answer),
            })));
        });
    }

    /// The ids this account does not like, once per session and behind what
    /// the screens ask: a menu then offers the right way round.
    pub(crate) fn read_dislikes(&self) {
        let Some(api) = self.api.clone() else {
            return;
        };
        let events = self.events.clone();
        let session = self.dislikes.session;
        self.runtime.spawn(async move {
            if let Ok(fresh) = api
                .get::<FavoriteIds>(Lane::Prefetch, "/me/favorite-ids")
                .await
            {
                events.send(AppEvent::Disliked(Box::new(Landed {
                    session,
                    what: What::Known(fresh.value),
                })));
            }
        });
    }

    pub(crate) fn on_disliked(&mut self, landed: Landed, cx: &mut Context<Self>) {
        if landed.session != self.dislikes.session {
            return;
        }
        match landed.what {
            What::Write(tap, answer) => self.landed(tap, answer, cx),
            What::Known(ids) => {
                // What was done or read since wins, id by id. A title comes by
                // its catalogue number, and the lists hold it by its row.
                for id in ids.disliked {
                    let key = nz_player::migrate_key(&id);
                    self.dislikes.titles.entry(key).or_insert(true);
                }
                for id in ids.disliked_artists {
                    self.dislikes.artists.entry(id).or_insert(true);
                }
            }
        }
        cx.notify();
    }

    fn landed(&mut self, tap: Tap, answer: Result<Answer, ApiError>, cx: &mut Context<Self>) {
        let Some(flight) = self.dislikes.flights.remove(&tap.subject.lane()) else {
            return;
        };
        self.dislikes.moves += 1;
        if let Some(next) = flight.next {
            // The last tap speaks for both; this one only says what is held.
            let server = if answer.is_ok() {
                tap.on
            } else {
                flight.server
            };
            self.take_off(next, server);
            return;
        }
        let answer = match answer {
            Ok(answer) => answer,
            Err(error) => {
                self.dislikes.mark(&tap.subject, flight.server);
                let what = match (&tap.subject, tap.on) {
                    (Subject::Artist(_), true) => "L'artiste n'a pas pu être écarté",
                    (Subject::Artist(_), false) => "L'artiste n'a pas pu être rétabli",
                    (Subject::Title(_), true) => "Le titre n'a pas pu être écarté",
                    (Subject::Title(_), false) => "Le titre n'a pas pu être rétabli",
                };
                self.toasts.push(
                    ToastKind::Error,
                    format!("{what} : {}.", cause(&error, &tap.subject)),
                );
                return;
            }
        };
        let mut follow = false;
        let mut hint = None;
        match answer {
            Answer::Artist(answer) => {
                for id in &answer.keys {
                    self.dislikes.artists.insert(id.clone(), tap.on);
                }
                follow = tap.on && answer.unfollowed;
                if (follow || (!tap.on && tap.follow))
                    && let Subject::Artist(person) = &tap.subject
                {
                    let mut ids = person.ids.clone();
                    ids.extend(answer.keys);
                    cx.emit(FollowMoved { ids, on: !tap.on });
                }
            }
            Answer::Title(answer) => hint = answer.artist_hint.filter(|_| tap.on),
        }
        if tap.quiet {
            return;
        }
        if let Some(hint) = hint
            && let Some(person) = Person::new([hint.id], hint.name.clone())
        {
            self.toasts.push_action(
                format!("{} titres de {} que tu n'aimes pas", hint.count, hint.name),
                Action::DislikeArtist(person),
            );
            return;
        }
        let said = match (&tap.subject, tap.on, tap.skipped) {
            (Subject::Artist(_), true, true) => "Titre passé, cet artiste ne sera plus proposé",
            (Subject::Artist(_), true, false) => "Cet artiste ne sera plus proposé",
            (Subject::Artist(_), false, _) => "Cet artiste peut de nouveau être proposé",
            (Subject::Title(_), true, true) => "Titre passé, il ne sera plus proposé",
            (Subject::Title(_), true, false) => "Ce titre ne sera plus proposé",
            (Subject::Title(_), false, _) => "Ce titre peut de nouveau être proposé",
        };
        if tap.on {
            self.toasts.push_action(
                said,
                Action::Undo {
                    subject: tap.subject,
                    follow,
                },
            );
        } else {
            self.toasts.push(ToastKind::Info, said);
        }
    }

    // --- the queue ----------------------------------------------------------

    /// A queue the server chose, unless it is the radio started ON this artist:
    /// that one is what the person asked for, and it plays on.
    fn chosen_without(&self, ids: Option<&[String]>) -> bool {
        self.player.context().is_some_and(|context| {
            GENERATED.contains(&context.kind.as_str())
                && !(context.kind == "artist-radio"
                    && context
                        .id
                        .as_ref()
                        .is_some_and(|id| ids.is_some_and(|ids| ids.contains(id))))
        })
    }

    /// What is ahead of a disliked artist leaves, and the title playing if it
    /// is theirs (or the disliked title). Returns whether it was left.
    fn drop_ahead(&mut self, subject: &Subject, cx: &mut Context<Self>) -> bool {
        let ids = match subject {
            Subject::Artist(person) => Some(person.ids.as_slice()),
            Subject::Title(_) => None,
        };
        if !self.chosen_without(ids) {
            return false;
        }
        if ids.is_some() {
            let after = (self.player.index() + 1).max(0) as usize;
            let gone: Vec<usize> = (after..self.player.len())
                .rev()
                .filter(|at| self.dislikes.theirs(&self.player.queue()[*at]))
                .collect();
            let now = self.now_ms();
            let mut last = Vec::new();
            for at in gone {
                last.append(&mut self.player.apply(
                    Command::RemoveAt {
                        args: IndexArgs {
                            i: at as i64,
                            id: None,
                        },
                    },
                    now,
                ));
            }
            // One preload and one save for the whole gesture.
            let preload = last
                .iter()
                .rposition(|effect| matches!(effect, Effect::PreloadNext(_)));
            let save = last
                .iter()
                .rposition(|effect| matches!(effect, Effect::Persist));
            let mut at = 0;
            last.retain(|effect| {
                let keep = match effect {
                    Effect::PreloadNext(_) => preload == Some(at),
                    Effect::Persist => save == Some(at),
                    _ => true,
                };
                at += 1;
                keep
            });
            self.apply_effects(last);
            self.sync_mpris();
        }
        let leaves = self.player.current().is_some_and(|entry| match subject {
            Subject::Artist(_) => self.dislikes.theirs(entry),
            Subject::Title(title) => entry.key() == title.key,
        });
        if !leaves {
            return false;
        }
        if self.player.next_entry().is_some() || self.player.repeat() == Repeat::All {
            self.command(Command::next(), cx);
            return true;
        }
        // Nothing follows yet: a « suivant » here would stop the music. The
        // station is being asked for more, and the title is left as it answers.
        self.dislikes.leave = self.player.current().map(|entry| entry.key().to_owned());
        false
    }

    /// The rows a station answered, without the artists set aside while it was
    /// choosing them.
    pub(crate) fn wanted_rows(&self, rows: Vec<Track>) -> Vec<Track> {
        let own = self
            .player
            .context()
            .filter(|context| context.kind == "artist-radio")
            .and_then(|context| context.id.as_deref());
        rows.into_iter()
            .filter(|track| {
                let id = track.artist.deezer_id.as_str();
                Some(id) == own || self.dislikes.artist([id]) != Some(true)
            })
            .collect()
    }

    /// The station answered: the disliked title that was the last one is left.
    pub(crate) fn leave_disliked(&mut self, cx: &mut Context<Self>) {
        let Some(key) = self.dislikes.leave.take() else {
            return;
        };
        if self
            .player
            .current()
            .is_some_and(|entry| entry.key() == key)
        {
            if self.player.next_entry().is_some() {
                self.command(Command::next(), cx);
            } else {
                self.dislikes.leave = Some(key);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::widgets::card::stub::{self, Stub};
    use gpui_kit::{Entity, IntoElement, Render, Window, div};

    const ME: &str =
        r#"{"user":{"id":"u1","name":"bench","admin":false,"access":{},"sources":[]}}"#;
    const MUTE: &str = "/api/discover/mute";
    const SET_ASIDE: &str =
        r#"{"ok":true,"disliked":true,"keys":["42","row-42"],"unfollowed":true}"#;

    struct Blank;

    impl Render for Blank {
        fn render(&mut self, _: &mut Window, _: &mut Context<Self>) -> impl IntoElement {
            div()
        }
    }

    fn track(id: &str, artist: &str) -> Track {
        serde_json::from_str(&format!(
            r#"{{"deezer_id":"{id}","title":"Titre {id}","duration":200,
                "artist":{{"deezer_id":"{artist}","name":"Artiste {artist}"}},
                "album":{{"deezer_id":"9","title":"Album","cover":null}}}}"#
        ))
        .expect("a track")
    }

    fn kaya() -> Person {
        Person::new(["42"], "Kaya Project").expect("an artist")
    }

    /// `(title, artist)` rows playing as `kind`.
    fn play(state: &mut AppState, kind: &str, id: &str, rows: &[(&str, &str)]) {
        let entries = rows
            .iter()
            .map(|(id, artist)| crate::state::entry_from_track(&track(id, artist)))
            .collect();
        let context = nz_player::Context {
            kind: kind.to_owned(),
            id: Some(id.to_owned()),
            title: None,
        };
        let now = state.now_ms();
        state
            .player
            .apply(Command::play_queue(entries, 0, Some(context)), now);
    }

    fn titles(state: &AppState) -> Vec<String> {
        state
            .player
            .queue()
            .iter()
            .map(|entry| entry.title.clone())
            .collect()
    }

    fn said(state: &AppState) -> Vec<String> {
        state
            .toasts
            .items()
            .iter()
            .map(|toast| toast.message.to_string())
            .collect()
    }

    struct Desk<'a> {
        stub: Stub,
        state: Entity<AppState>,
        runtime: tokio::runtime::Runtime,
        cx: &'a mut gpui::VisualTestContext,
    }

    impl<'a> Desk<'a> {
        fn open(cx: &'a mut gpui::TestAppContext, routes: &[(&str, &str)]) -> Self {
            let mut all = vec![("/api/login", ME), ("/api/me", ME)];
            all.extend_from_slice(routes);
            let stub = Stub::start(&all);
            let (state, runtime) = stub::logged_in(cx, &stub);
            let (_, cx) = cx.add_window_view(|_, _| Blank);
            Self {
                stub,
                state,
                runtime,
                cx,
            }
        }

        fn act(&mut self, act: impl FnOnce(&mut AppState, &mut Context<AppState>)) {
            let state = self.state.clone();
            self.cx.update(|_, cx| state.update(cx, act));
        }

        fn read<T>(&mut self, read: impl FnOnce(&AppState) -> T) -> T {
            let state = self.state.clone();
            self.cx.update(|_, cx| read(state.read(cx)))
        }

        /// Until nothing is on its way.
        fn settle(&mut self) {
            let state = self.state.clone();
            stub::until(&self.runtime, self.cx, "the writes", |cx| {
                state.read(cx).dislikes.flights.is_empty()
            });
        }
    }

    impl Drop for Desk<'_> {
        fn drop(&mut self) {
            self.stub.stop();
        }
    }

    /// `actions.js#toggleArtistDislike`, from the tap to « Annuler ».
    #[gpui::test]
    async fn an_artist_leaves_the_flow_at_once_and_annuler_gives_the_follow_back(
        cx: &mut gpui::TestAppContext,
    ) {
        let mut desk = Desk::open(cx, &[(MUTE, SET_ASIDE)]);
        let moved = std::rc::Rc::new(std::cell::RefCell::new(Vec::new()));
        let seen = std::rc::Rc::clone(&moved);
        let state = desk.state.clone();
        desk.cx.update(|_, cx| {
            cx.subscribe(&state, move |_, event: &FollowMoved, _| {
                seen.borrow_mut().push(event.clone());
            })
            .detach();
        });
        desk.act(|state, cx| {
            play(
                state,
                "flow",
                "sid",
                &[
                    ("1", "42"),
                    ("2", "42"),
                    ("3", "7"),
                    ("4", "42"),
                    ("5", "8"),
                ],
            );
            state.dislike_artist(kaya(), true, cx);
            // Nothing was sent yet: the screen and the queue already moved.
            assert_eq!(state.dislikes.artist(["42"]), Some(true));
            assert_eq!(titles(state), ["Titre 1", "Titre 3", "Titre 5"]);
            assert_eq!(state.player.current().expect("playing").title, "Titre 3");
        });
        desk.settle();
        assert_eq!(
            desk.read(said),
            ["Titre passé, cet artiste ne sera plus proposé"]
        );
        assert_eq!(desk.read(|s| s.dislikes.artist(["row-42"])), Some(true));
        let (id, life) = desk.read(|s| (s.toasts.items()[0].id, s.toasts.items()[0].life));
        assert_eq!(life.as_secs(), 6);

        desk.stub
            .serve(MUTE, r#"{"disliked":false,"keys":["42","row-42"]}"#);
        desk.act(|state, cx| {
            state.run_toast_action(id, cx);
            assert_eq!(state.dislikes.artist(["42"]), Some(false));
        });
        desk.settle();
        assert!(desk.read(said).is_empty(), "the undo is its own answer");
        assert_eq!(desk.read(|s| s.dislikes.artist(["row-42"])), Some(false));
        let writes = desk.stub.writes(MUTE);
        assert_eq!(writes.len(), 2);
        assert_eq!(writes[0].0, "POST");
        assert!(writes[0].1.contains("Kaya Project"), "{}", writes[0].1);
        assert_eq!(writes[1].0, "DELETE");
        assert!(writes[1].1.contains(r#""follow":true"#), "{}", writes[1].1);
        assert_eq!(
            moved.borrow().iter().map(|m| m.on).collect::<Vec<_>>(),
            [false, true]
        );
    }

    /// What the person opened themselves plays on, and so does the radio they
    /// started on this artist.
    #[gpui::test]
    async fn a_queue_the_person_chose_is_left_alone(cx: &mut gpui::TestAppContext) {
        let mut desk = Desk::open(cx, &[(MUTE, SET_ASIDE)]);
        for (kind, id) in [("album", "9"), ("artist-radio", "42")] {
            desk.act(|state, cx| {
                play(state, kind, id, &[("1", "42"), ("2", "42")]);
                state.dislike_artist(kaya(), true, cx);
                assert_eq!(titles(state).len(), 2, "{kind}");
                assert_eq!(state.player.index(), 0, "{kind}");
            });
            desk.settle();
        }
        assert_eq!(desk.read(said), ["Cet artiste ne sera plus proposé"]);
    }

    /// An older server has no such route: the tap is taken back, and the
    /// sentence says what to do about it.
    #[gpui::test]
    async fn a_server_without_the_route_says_why(cx: &mut gpui::TestAppContext) {
        let mut desk = Desk::open(cx, &[]);
        desk.act(|state, cx| state.dislike_artist(kaya(), true, cx));
        desk.settle();
        assert_eq!(desk.read(|s| s.dislikes.artist(["42"])), Some(false));
        assert_eq!(
            desk.read(said),
            [
                "L'artiste n'a pas pu être écarté : ce serveur est trop ancien, il faut le mettre à jour."
            ]
        );
    }

    /// Three quick taps: the writes leave in order, the last one speaks.
    #[gpui::test]
    async fn the_last_tap_wins_and_speaks_alone(cx: &mut gpui::TestAppContext) {
        let mut desk = Desk::open(cx, &[(MUTE, SET_ASIDE)]);
        desk.act(|state, cx| {
            state.dislike_artist(kaya(), true, cx);
            state.dislike_artist(kaya(), false, cx);
            state.dislike_artist(kaya(), true, cx);
            state.dislike_artist(kaya(), false, cx);
        });
        desk.settle();
        let methods: Vec<String> = desk.stub.writes(MUTE).into_iter().map(|w| w.0).collect();
        assert_eq!(methods, ["POST", "DELETE"]);
        assert_eq!(
            desk.read(said),
            ["Cet artiste peut de nouveau être proposé"]
        );
        assert_eq!(desk.read(|s| s.dislikes.artist(["42"])), Some(false));
    }

    /// With nothing after it, « suivant » would stop the music: the title is
    /// left when the station answers, and the late rows of the artist never
    /// enter.
    #[gpui::test]
    async fn the_last_title_is_left_when_the_station_answers(cx: &mut gpui::TestAppContext) {
        let mut desk = Desk::open(cx, &[(MUTE, SET_ASIDE)]);
        desk.act(|state, cx| {
            play(state, "flow", "sid", &[("1", "42")]);
            state.dislike_artist(kaya(), true, cx);
            assert!(state.player.playing(), "the music goes on");
            let rows = state.wanted_rows(vec![track("2", "42"), track("3", "7")]);
            assert_eq!(rows.len(), 1);
            let now = state.now_ms();
            state.player.extend(
                rows.iter().map(crate::state::entry_from_track).collect(),
                now,
            );
            state.leave_disliked(cx);
            assert_eq!(state.player.current().expect("playing").title, "Titre 3");
        });
        desk.settle();
        assert_eq!(desk.read(said), ["Cet artiste ne sera plus proposé"]);
    }

    /// `actions.js#toggleDislike`: the title, its « Annuler », and the third
    /// one of an artist.
    #[gpui::test]
    async fn a_title_is_left_undone_and_its_artist_offered(cx: &mut gpui::TestAppContext) {
        const DISLIKE: &str = "/api/dislike";
        let mut desk = Desk::open(cx, &[(MUTE, SET_ASIDE)]);
        // Refused (this server has no such route): taken back, with the cause.
        desk.act(|state, cx| state.toggle_title_dislike(&track("1", "42"), cx));
        desk.settle();
        assert!(!desk.read(|s| s.dislikes.title(&track("1", "42"))));
        assert!(desk.read(said)[0].starts_with("Le titre n'a pas pu être écarté : "));
        desk.act(|state, _| state.toasts = Default::default());

        desk.stub.serve(DISLIKE, r#"{"disliked":true}"#);
        desk.act(|state, cx| {
            play(state, "radio", "1", &[("1", "42"), ("2", "42")]);
            state.toggle_title_dislike(&track("1", "42"), cx);
            assert_eq!(state.player.current().expect("playing").title, "Titre 2");
        });
        desk.settle();
        assert_eq!(desk.read(said), ["Titre passé, il ne sera plus proposé"]);
        assert!(desk.read(|s| s.dislikes.title(&track("1", "42"))));
        let id = desk.read(|s| s.toasts.items()[0].id);
        desk.act(|state, cx| state.run_toast_action(id, cx));
        desk.settle();
        assert!(!desk.read(|s| s.dislikes.title(&track("1", "42"))));

        desk.stub.serve(
            DISLIKE,
            r#"{"disliked":true,"artist_hint":{"provider":"deezer","id":"42",
                "name":"Kaya Project","count":3}}"#,
        );
        desk.act(|state, cx| state.toggle_title_dislike(&track("3", "42"), cx));
        desk.settle();
        assert_eq!(
            desk.read(said),
            ["3 titres de Kaya Project que tu n'aimes pas"]
        );
        let id = desk.read(|s| s.toasts.items()[0].id);
        desk.act(|state, cx| state.run_toast_action(id, cx));
        desk.settle();
        assert_eq!(desk.read(|s| s.dislikes.artist(["42"])), Some(true));
    }

    /// The ids read at login never speak over a tap, and never cross accounts.
    #[gpui::test]
    async fn what_is_read_late_does_not_undo_a_tap(cx: &mut gpui::TestAppContext) {
        const IDS: &str = "/api/me/favorite-ids";
        let mut desk = Desk::open(
            cx,
            &[
                (MUTE, SET_ASIDE),
                (IDS, r#"{"disliked":["1"],"disliked_artists":["42","7"]}"#),
            ],
        );
        desk.act(|state, cx| state.dislike_artist(kaya(), false, cx));
        let state = desk.state.clone();
        stub::until(&desk.runtime, desk.cx, "the ids", |cx| {
            state.read(cx).dislikes.artist(["7"]) == Some(true)
        });
        desk.settle();
        assert!(desk.read(|s| s.dislikes.title(&track("1", "42"))));
        assert_eq!(
            desk.read(|s| s.dislikes.artist(["42"])),
            Some(false),
            "the tap wins"
        );
        assert_eq!(desk.stub.count(IDS), 1, "one read per session");

        desk.act(|state, cx| {
            state.dislike_artist(Person::new(["8"], "").expect("an id"), true, cx);
            state.dislikes.forget_account();
            let landed = Landed {
                session: 0,
                what: What::Known(FavoriteIds {
                    disliked_artists: vec!["7".into()],
                    ..FavoriteIds::default()
                }),
            };
            state.on_disliked(landed, cx);
            assert_eq!(state.dislikes.artist(["7"]), None);
            assert_eq!(state.dislikes.artist(["8"]), None);
        });
    }
}
