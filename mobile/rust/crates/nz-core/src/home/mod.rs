//! Home: hero, resume card, moods, releases card, recap card, Flow picker and
//! controls, energy picker. Owned by **MB5** (docs/agents/mobile.md, "Module and
//! file ownership"): the lot fills this directory and edits no other file of the
//! crate.
//!
//! The behaviour is `webapp/src/routes/Home.svelte` and the components it draws,
//! PORTED — not re-invented. What that means, section by section:
//!
//! | This module | The SPA |
//! |---|---|
//! | [`HomeData`], [`Core::home`] | `routes/Home.svelte#loadAll` |
//! | [`Core::cached_home`] | the device's copy a warm start paints |
//! | [`prefs`] (notch, styles, level) | `lib/flow.js`, `lib/discovery.js` |
//! | [`Core::start_flow`], [`Core::flow_feedback`] | `flow.js#startFlow`, `#moreLikeThis`, `#lessLikeThis` |
//! | [`Core::mood_tracks`] | `Home.svelte#playMood` |
//! | [`Core::more_suggestions`] | `Home.svelte#refreshReco` |
//!
//! # The request budget (rule 3)
//!
//! A cold home asks **seven** requests, the SPA's own list and nothing more:
//! `/releases`, `/me/artists`, `/moods`, `/discover/prefs`, `/recommend`,
//! `/recap/years`, `/flow/styles`. They run CONCURRENTLY on the `User` lane
//! (the SPA fires them together too) and the tag is [`TAG_HOME`], so
//! `NzCore::stats()` answers what this screen cost ([`Core::note_home_traffic`]).
//! Covers are not on this list on purpose: a sleeve is drawn by
//! [`Core::cover_path`], counted under `cover`, and asked for by the view that
//! shows it.
//!
//! # What is kept, and where
//!
//! [`Core::cached_home`] answers from `home-<user hash>.json` in the CACHE
//! directory (evictable, like every cache): the sections as they were, plus the
//! device's own Flow state. A warm open therefore paints before any request, and
//! a dead link still shows today's home, flagged "Hors ligne · version
//! mémorisée" by the screen. The file name is a hash of the account, never a
//! server string, and it lives beside the covers rather than in the shared
//! SQLite schema (a lot never edits `nz-cache`'s migrations).

mod wire;

#[cfg(test)]
mod testing;

pub mod prefs;
pub mod recent;

use std::path::PathBuf;
use std::sync::Arc;

use nz_api::Api;
use serde::{Deserialize, Serialize};

pub use prefs::{
    DEFAULT_LEVEL, DiversityStep, EnergyStep, NOTCHES, PICK_AHEAD_S, Prefs, STYLES_MAX, Session,
    aim_short, aim_summary, discovery_step, diversity_index, diversity_step, energy_name,
    energy_steps,
};

use crate::core::{Core, CoreError};
use crate::lists::Row;

pub use wire::FlowStyleRow;

/// The tag every request of this screen is counted under (`NzCore::stats`).
pub const TAG_HOME: &str = "home";
/// `Home.svelte#NEW_ROWS`: six sleeves, one per release, at a glance.
pub const NEW_ROWS: usize = 6;
/// `Home.svelte#RECO_ROWS`: "Pour toi" shows six titles; the answer holds 20.
pub const RECO_ROWS: usize = 6;
/// `Home.svelte#ARTISTS_SHOWN`: twelve portraits before "Tout afficher".
pub const ARTISTS_SHOWN: usize = 12;
/// `flow.js#startFlow`: one start asks three titles — two queued, one reserve.
pub const FLOW_START_N: u8 = 3;
/// How many titles of a start are queued; the rest is the reserve.
pub const FLOW_QUEUED: usize = 2;
/// `flow.js#PICK_N`: a pick asks the next title and a reserve.
pub const FLOW_PICK_N: u8 = 2;

/// The person's name and the Flow's opening decision (`HomeHero.svelte`).
///
/// The weekday under "Bonjour" is the DEVICE's clock, so it is built by the UI:
/// this core owns no calendar and the greeting is the only thing that needs one.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Hero {
    /// The signed-in person's name, `""` before `/me`.
    pub name: String,
    /// The notch the Flow starts from (`None`: "Libre").
    pub energy: Option<f64>,
    /// Its French name, so the row never prints a number.
    pub energy_name: String,
    /// The six notches, in the row's order.
    pub energy_steps: Vec<EnergyStep>,
    /// `discovery.js#stepOf`'s name for the tuning chip ("Voisin").
    pub discovery_name: String,
    /// The playing queue is this device's Flow (`flow.js#flowLive`).
    pub flow_live: bool,
}

/// "Reprendre": what was playing, from the player's OWN saved queue — no
/// request, and true after a reload (`ResumeCard.svelte`).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ResumeCard {
    pub key: String,
    pub id: String,
    pub title: String,
    /// Already joined for display ("A, B").
    pub artists: String,
    pub album: String,
    pub cover: Option<String>,
    pub duration_s: u32,
    /// Where the playhead sits, in seconds — the card's "0:42 · 3:10".
    pub position_s: f64,
}

/// One sleeve of "Nouveautés": a RELEASE, and the index of its first title in
/// the list "Tout lire" plays (`Home.svelte#newShown`, `#playRelease`).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ReleaseCard {
    /// The release's id (`deezer_id`), the card's key.
    pub key: String,
    pub title: String,
    pub cover: Option<String>,
    pub artist: String,
    /// Where its first title sits in [`ReleasesCard::tracks`].
    pub track_index: u32,
}

/// "Nouveautés": the count of new titles, the unseen badge, and the sleeves.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ReleasesCard {
    /// Every new title — the count the section's header states.
    pub count: u32,
    /// Releases the person has not opened yet (`/releases`' `unseen`).
    pub unseen: u32,
    /// Releases the server is still checking (`/releases`' `pending`).
    pub pending: u32,
    pub releases: Vec<ReleaseCard>,
    /// What "Tout lire" queues, in order.
    pub tracks: Vec<TrackCard>,
}

/// One favourite artist (`/me/artists`), drawn as a portrait and a name.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ArtistCard {
    pub id: String,
    pub name: String,
    /// `/api/cover/<id>`, or `null` for the initialled disc.
    pub picture: Option<String>,
    /// How many titles of theirs the library holds, and how much was played.
    pub tracks: u32,
    pub plays: u32,
}

/// A title the screen draws and queues: the screen-shaped row, not the server's
/// JSON (`TrackRow` in `nz-ffi`).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct TrackCard {
    /// The queue's own key: the row's UUID when it has one, else the provider's
    /// id — the same value `nz-player`'s `Entry::key()` holds, so a tap and a
    /// Flow pick name one row (`trackkey.js#trackRef`).
    pub key: String,
    pub id: String,
    pub title: String,
    pub artists: String,
    pub album: String,
    pub album_id: Option<String>,
    pub duration_s: u32,
    pub cover: Option<String>,
    pub explicit: bool,
    pub unavailable: bool,
    /// `deezer`, `youtube`, `upload` — what the source chip says.
    pub source: String,
    /// The release it came from, when the server named one — "Nouveautés" groups
    /// by it.
    pub release: Option<String>,
    /// Each credited artist with its page, main first (`lists::artist_refs`):
    /// a home or release row opens the artist tapped, as every list does.
    /// Defaulted: a home cached by an older build reads without them (rule 7).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub artist_refs: Vec<crate::lists::ArtistRef>,
    /// The title's loudness, dB, when the server's row says it ([`Row::gain`]).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub gain: Option<f64>,
}

/// "Ton année 2025, en cours · 1 204 écoutes · 3 890 minutes".
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct RecapCard {
    pub year: i32,
    pub listens: u32,
    pub minutes: u32,
    /// The running year: the numbers grow until 31 December.
    pub partial: bool,
}

/// One "Mix d'ambiance" card (`MoodCard.svelte`).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct MoodCard {
    pub id: String,
    pub name: String,
    pub subtitle: String,
    /// The matching titles, a COUNT — the card's "40 titres".
    pub tracks: u32,
    /// Enough measured titles to offer the card at all.
    pub ready: bool,
    pub cover: Option<String>,
}

/// The title the Flow is about to play, when it has one.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct FlowNext {
    pub key: String,
    pub title: String,
    pub artists: String,
}

/// What the Flow's picker, controls and "up next" note draw
/// (`FlowControls.svelte`, `FlowPicker.svelte`, `FlowUpNext.svelte`).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct FlowState {
    /// The playing queue is this device's Flow: the steering row is shown.
    pub live: bool,
    /// The notch a Flow STARTS from: the hero's.
    pub energy: Option<f64>,
    pub energy_name: String,
    /// The notch of the Flow that plays: the controls' (`flowSession.energy`).
    #[serde(default)]
    pub session_energy: Option<f64>,
    #[serde(default)]
    pub session_energy_name: String,
    /// The genres the Flow rests on (`[]`: the whole taste).
    pub styles: Vec<String>,
    /// How far it may stray, 0…1.
    pub level: f64,
    /// "Techno, House +1 · Voisin" — the door's label.
    pub aim: String,
    /// "2 genres · Voisin" — the same, for a 150 px button.
    pub aim_short: String,
    /// The queue's next row, when there is one ("the Flow holds the playing
    /// title and AT MOST the next").
    pub up_next: Option<FlowNext>,
    /// Live, with nothing after the playing title: `FlowUpNext`'s sentence.
    pub waiting: bool,
    /// The six stops of the panel's « Diversité » (`flow.js#DIVERSITY_STEPS`),
    /// here so the player's panel has them without reading the home: it showed
    /// no stop at all (reported 2026-12-03: « le contrôleur de Flow ouvert
    /// depuis le lecteur doit intégrer proprement le niveau de diversité »).
    pub diversity_steps: Vec<DiversityStep>,
    /// The stop the level falls on (`flow.js#diversityIndex`): ONE chip lit.
    pub diversity_index: u32,
    /// That stop's name (« Voisin »).
    pub diversity: String,
}

/// The discovery level and its ladder (the hero's tuning panel, `FlowPicker`'s
/// "Diversité", Réglages › Découverte).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct DiscoveryState {
    pub level: f64,
    /// `discovery.js#stepOf`'s name ("Voisin").
    pub name: String,
    /// That step's sentence.
    pub hint: String,
    /// The four steps the chip names, and the six the Flow's panel uses.
    pub steps: Vec<DiversityStep>,
    pub flow_steps: Vec<DiversityStep>,
}

/// Everything the home draws, in one answer (`HomeData` in `nz-ffi`).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct HomeData {
    pub hero: Hero,
    pub resume: Option<ResumeCard>,
    pub releases: Option<ReleasesCard>,
    pub artists: Vec<ArtistCard>,
    /// "Pour toi": at most [`RECO_ROWS`] rows are drawn, the answer holds the
    /// server's twenty (`Home.svelte#refreshReco`).
    pub reco: Vec<TrackCard>,
    pub recap: Option<RecapCard>,
    pub moods: Vec<MoodCard>,
    /// « Écoutés récemment »: the device's own history ([`recent`]), no request.
    /// `default`: a home cached by an older app has no such field.
    #[serde(default)]
    pub recent: Vec<recent::RecentAlbum>,
    pub flow: FlowState,
    pub discovery: DiscoveryState,
    /// How many of the three sections that CAN fail did (`Home.svelte#failures`):
    /// releases, artists, "Pour toi". Moods and the recap card never condemn the
    /// home, which is why they are not counted.
    pub failures: u32,
}

impl HomeData {
    /// `Home.svelte#empty`: nothing to draw at all.
    pub fn is_empty(&self) -> bool {
        self.releases
            .as_ref()
            .is_none_or(|card| card.tracks.is_empty())
            && self.artists.is_empty()
            && self.reco.is_empty()
            && self.recent.is_empty()
            && self.moods.is_empty()
    }

    /// `Home.svelte#allFailed`: nothing to draw AND three sections refused —
    /// the "l'accueil n'a pas pu se charger" card with "Réessayer".
    pub fn all_failed(&self) -> bool {
        self.is_empty() && self.failures >= 3
    }

    /// Counted bytes of what this answer holds in memory, for the lot's own
    /// measure (worker rule 4): the sum of the strings' bytes and a fixed cost
    /// per record, never a process RSS.
    pub fn memory_bytes(&self) -> u64 {
        let mut total = std::mem::size_of::<HomeData>() as u64;
        let strings = [
            &self.hero.name,
            &self.hero.energy_name,
            &self.hero.discovery_name,
        ];
        for text in strings {
            total += text.len() as u64;
        }
        for step in &self.hero.energy_steps {
            total += record_bytes(&step.name, &step.hint);
        }
        if let Some(resume) = &self.resume {
            total += record_bytes(&resume.title, &resume.artists)
                + record_bytes(&resume.album, resume.cover.as_deref().unwrap_or(""))
                + 64;
        }
        if let Some(releases) = &self.releases {
            for card in &releases.releases {
                total += record_bytes(&card.title, &card.artist)
                    + record_bytes(card.cover.as_deref().unwrap_or(""), "")
                    + 48;
            }
            for track in &releases.tracks {
                total += track.memory_bytes();
            }
        }
        for artist in &self.artists {
            total += record_bytes(&artist.name, artist.picture.as_deref().unwrap_or("")) + 32;
        }
        for track in &self.reco {
            total += track.memory_bytes();
        }
        for album in &self.recent {
            total += record_bytes(&album.title, &album.artist)
                + record_bytes(&album.id, album.cover.as_deref().unwrap_or(""));
        }
        for mood in &self.moods {
            total += record_bytes(&mood.name, &mood.subtitle)
                + record_bytes(mood.cover.as_deref().unwrap_or(""), "")
                + 40;
        }
        if let Some(next) = &self.flow.up_next {
            total += record_bytes(&next.title, &next.artists) + 24;
        }
        for style in &self.flow.styles {
            total += style.len() as u64;
        }
        total
    }
}

impl TrackCard {
    /// A title's own counted bytes.
    pub fn memory_bytes(&self) -> u64 {
        record_bytes(&self.title, &self.artists)
            + record_bytes(&self.album, self.cover.as_deref().unwrap_or(""))
            + record_bytes(&self.key, "")
            + record_bytes(&self.id, "")
            + self
                .artist_refs
                .iter()
                .map(|credit| record_bytes(&credit.id, &credit.name))
                .sum::<u64>()
            + 96
    }

    /// The queue's own row: what a tap hands the player.
    pub fn to_row(&self, position: u32) -> Row {
        Row {
            artist_refs: self.artist_refs.clone(),
            key: self.key.clone(),
            id: self.id.clone(),
            title: self.title.clone(),
            artists: self.artists.clone(),
            album: self.album.clone(),
            album_id: self.album_id.clone(),
            duration_s: self.duration_s,
            cover: self.cover.clone(),
            explicit: self.explicit,
            liked: false,
            disliked: false,
            unavailable: self.unavailable,
            downloaded: false,
            source: if self.source.is_empty() {
                "deezer".to_owned()
            } else {
                self.source.clone()
            },
            position,
            played_at: 0,
            added_at: 0,
            gain: self.gain,
        }
    }
}

fn record_bytes(a: &str, b: &str) -> u64 {
    (a.len() + b.len()) as u64
}

/// What `start_flow` answered: the session's id (the queue's context) and the
/// titles to play — the first, and the reserve, exactly as `flow.js#startFlow`
/// asks for two.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct FlowStart {
    pub sid: String,
    pub tracks: Vec<TrackCard>,
}

/// One press of the Flow's controls (`FlowControls.svelte`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FlowFeedback {
    /// "Plus comme ça": its neighbours join the pool, and the next is chosen again.
    More,
    /// "Moins comme ça": the same title makes way for a fresh choice.
    Less,
    /// The notch or the level moved: choose again, keep playing this title.
    Reaim,
}

impl std::fmt::Display for FlowFeedback {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            FlowFeedback::More => "more",
            FlowFeedback::Less => "less",
            FlowFeedback::Reaim => "reaim",
        })
    }
}

impl Core {
    /// The home as this device last saw it — the CACHE directory's copy, no
    /// request at all. `None` the first time, which is what makes the hero paint
    /// from local state while the sections load.
    ///
    /// The Flow's steering is overlaid from the device's own prefs, so the
    /// hero's notches are the person's even on the very first frame.
    pub fn cached_home(&self) -> Option<HomeData> {
        let mut data = wire::read_snapshot(self)?;
        let prefs = self.home_prefs();
        self.apply_local(&mut data, &prefs);
        Some(data)
    }

    /// The home, refreshed: the seven requests of `Home.svelte#loadAll`, on the
    /// `User` lane, concurrently, counted under [`TAG_HOME`].
    ///
    /// A dead link answers `Offline` before a socket is opened (the screen keeps
    /// its cached copy); a section that fails costs its own sentence, never the
    /// whole screen, except when there is nothing else to draw
    /// ([`HomeData::all_failed`]).
    pub async fn home(&self) -> Result<HomeData, CoreError> {
        // The gate: offline answers in zero sockets, and the screen keeps the
        // copy it already painted.
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_HOME));
        let before = wire::totals(&api);
        let prefs = self.home_prefs();

        let (releases, artists, moods, recap, prefs_and_reco) = tokio::join!(
            self.fetch_releases(&api),
            self.fetch_artists(&api),
            self.fetch_moods(&api),
            self.fetch_recap(&api),
            self.fetch_prefs_then_reco(&api, prefs.level),
        );
        self.note_home_traffic(&api, before);

        let mut failures = 0;
        let releases = match releases {
            Ok(card) => card,
            Err(cause) => {
                tracing::debug!(%cause, "the releases shelf failed");
                failures += 1;
                None
            }
        };
        let artists = match artists {
            Ok(list) => list,
            Err(cause) => {
                tracing::debug!(%cause, "the artists row failed");
                failures += 1;
                Vec::new()
            }
        };
        // Moods and the recap card are accessories: a failure leaves the row
        // absent and the home whole (`Home.svelte`'s own comment).
        let moods = moods.unwrap_or_else(|cause| {
            tracing::debug!(%cause, "the moods row failed");
            Vec::new()
        });
        let recap = recap.unwrap_or_else(|cause| {
            tracing::debug!(%cause, "the recap card failed");
            None
        });
        let reco = match prefs_and_reco {
            Ok(reco) => reco,
            Err(cause) => {
                tracing::debug!(%cause, "the discovery prefs or 'pour toi' failed");
                failures += 1;
                Vec::new()
            }
        };

        // What the device holds NOW: the account's copy, adopted as soon as it
        // answered, or what the person chose while the shelves were on their way.
        let prefs = self.home_prefs();

        let mut data = HomeData {
            releases,
            artists,
            reco,
            recap,
            moods,
            failures,
            ..HomeData::default()
        };
        self.apply_local(&mut data, &prefs);
        if let Err(error) = wire::write_snapshot(self, &data) {
            // A cache that cannot be written never costs the screen: the fresh
            // answer is already in memory.
            tracing::debug!(%error, "the home snapshot was not written");
        }
        Ok(data)
    }

    /// The genres a Flow can rest on, from the device's copy (asked once per
    /// session by the SPA, `StylePicker.svelte#loadStyleRows`).
    pub fn cached_flow_styles(&self) -> Vec<FlowStyleRow> {
        wire::read_styles(self).unwrap_or_default()
    }

    /// `GET /flow/styles` — one request; the answer is kept for the next screen
    /// (the home's chips and Explorer's tiles name the same styles).
    ///
    /// ONCE per session (`StylePicker.svelte#loadStyleRows`'s module promise):
    /// a later home or picker reads the session's answer for 0 requests; a
    /// failure is forgotten, so the next open asks again.
    pub async fn flow_styles(&self) -> Result<Vec<FlowStyleRow>, CoreError> {
        if let Some(rows) = home_session(self, |session| session.styles.clone()) {
            return Ok(rows);
        }
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_HOME));
        let before = wire::totals(&api);
        let answer = async {
            let styles = wire::fetch_styles(&api).await?;
            let rows = wire::style_rows(&styles);
            // The copy is a convenience: the answer is in hand whatever the
            // disk says (`write_json` already logs the cause).
            let _ = wire::write_styles(self, &rows);
            home_session(self, |session| session.styles = Some(rows.clone()));
            Ok::<_, CoreError>(rows)
        }
        .await;
        self.note_home_traffic(&api, before);
        answer
    }

    /// The discovery level the device paints first.
    pub fn discovery_level(&self) -> f64 {
        self.home_prefs().level
    }

    /// The Flow's own state for the picker, the controls and "up next": no
    /// request, read from the device and the saved queue.
    pub fn flow_state(&self) -> FlowState {
        self.flow_state_with(&self.home_prefs())
    }

    /// Moves the discovery level: the device first (the slider answers at once),
    /// then `PUT /api/discover/prefs`, which is what the desktop reads too.
    ///
    /// One call is ONE request: the slider calls this when the hand settles
    /// (`discovery.js#SETTLE_MS` is 450 ms), never per pixel of a drag.
    pub async fn save_discovery_level(&self, level: f64) -> Result<f64, CoreError> {
        let level = prefs::clamp_level(level);
        let _edit = self.edits().begin(prefs::KEY_LEVEL, "");
        self.store_level(level);
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_HOME));
        let before = wire::totals(&api);
        let answer = async {
            wire::put_discovery_level(&api, level).await?;
            Ok::<_, CoreError>(level)
        }
        .await;
        self.note_home_traffic(&api, before);
        answer
    }

    /// Moves the Flow's starting notch: the device first, then the account's
    /// copy (`flow.js#setStartEnergy`).
    pub async fn save_energy(&self, energy: Option<f64>) -> Result<Option<f64>, CoreError> {
        let energy = energy.map(prefs::clamp_level);
        let _edit = self.edits().begin(prefs::KEY_ENERGY, "");
        self.store_energy(energy);
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_HOME));
        let before = wire::totals(&api);
        let answer = async {
            wire::put_energy(&api, energy).await?;
            Ok::<_, CoreError>(energy)
        }
        .await;
        self.note_home_traffic(&api, before);
        answer
    }

    /// Remembers the styles the Flow rests on — the device's own, no request
    /// (`flow.js#setStartStyles`).
    pub fn save_styles(&self, styles: &[String]) {
        self.store_styles(styles);
    }

    /// One notch up (`direction > 0`) or down, from the session's own notch or —
    /// from "Libre" — the playing title's energy when it has one
    /// (`flow.js#nudgeEnergy`). It moves THIS Flow only: the notch the next one
    /// starts from is the home's. Local: the caller re-aims with
    /// [`Core::flow_feedback`].
    pub fn nudge_energy(&self, direction: i32) -> Option<f64> {
        let prefs = self.home_prefs();
        if direction == 0 {
            return self.flow_session().aim(&prefs).energy;
        }
        let playing = self.playing_energy();
        let session = prefs::update_session(self, |session| {
            let mut aim = session.aim(&prefs);
            aim.energy = Some(prefs::nudged(aim.energy, playing, direction));
            session.aim = Some(aim);
        });
        session.aim(&prefs).energy
    }

    /// "Lancer le Flow": the SPA's OWN body (`flow.js#startFlow`), so the notch,
    /// the level and the styles really steer the first pick. One request,
    /// `n: 3` (the phone asked 2): the first title plays, the second is queued
    /// (it preloads, and a « suivant » finds it), the third is the RESERVE,
    /// held off the queue ([`Core::take_flow_reserve`]).
    ///
    /// The queue then holds the playing title and AT MOST the next; the player's
    /// own refill asks for more at the end of each row, with the level the
    /// server now holds for this account.
    ///
    /// `again`: the steering panel relaunches what plays, so a Flow launched
    /// from a list stays on it.
    pub async fn start_flow(&self, again: bool) -> Result<FlowStart, CoreError> {
        let from = again.then(|| self.flow_session().from).flatten();
        let (session, body) = self.flow_start_body(None, from);
        home_session(self, |kept| kept.reserve = None);
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_HOME));
        let before = wire::totals(&api);
        let answer = async {
            let mut tracks = self.measured(wire::flow_pick(&api, &body).await?);
            let reserve = (tracks.len() > FLOW_QUEUED).then(|| tracks.remove(FLOW_QUEUED));
            tracks.truncate(FLOW_QUEUED);
            home_session(self, |kept| {
                kept.reserve = reserve.map(|card| (session.sid.clone(), card));
            });
            Ok::<_, CoreError>(FlowStart {
                sid: session.sid.clone(),
                tracks,
            })
        }
        .await;
        self.note_home_traffic(&api, before);
        answer
    }

    /// One press of the Flow's controls. Answers the title to play next, when
    /// the server had one — the caller replaces what is queued (and, for "moins
    /// comme ça", skips the playing title).
    pub async fn flow_feedback(&self, kind: FlowFeedback) -> Result<Option<TrackCard>, CoreError> {
        let prefs = self.home_prefs();
        let playing = self.playing_row();
        let key = playing.as_ref().map(|row| row.key().to_owned());
        let session = prefs::update_session(self, |session| {
            if session.sid.is_empty() {
                session.sid = Session::new_sid();
            }
            if let Some(key) = key.as_deref() {
                match kind {
                    FlowFeedback::More => session.press(true, key),
                    FlowFeedback::Less => session.press(false, key),
                    FlowFeedback::Reaim => {}
                }
            }
        });
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_HOME));
        let before = wire::totals(&api);
        // `flow.js`: « plus comme ça » and a re-aim are a pick (`PICK_N` = 2:
        // the next title and a new reserve); « moins comme ça » asks ONE (`lessLikeThis` → `ask(1)`). The phone asked 1
        // for all three. The reserve was chosen before the press: it goes in
        // every case (`reserve = null`), or a failed pick would play it.
        let n = match kind {
            FlowFeedback::More | FlowFeedback::Reaim => FLOW_PICK_N,
            FlowFeedback::Less => 1,
        };
        home_session(self, |kept| {
            kept.reserve = None;
            kept.presses += 1;
        });
        let sid = session.sid.clone();
        let answer = async {
            let exclude = self.queued_keys();
            let body = self.flow_body(&prefs, &session, n, &exclude);
            let picked = wire::flow_pick(&api, &body).await?;
            let mut tracks = self.measured(picked).into_iter();
            let next = tracks.next();
            if let Some(reserve) = tracks.next() {
                home_session(self, |kept| kept.reserve = Some((sid, reserve)));
            }
            Ok::<_, CoreError>(next)
        }
        .await;
        self.note_home_traffic(&api, before);
        answer
    }

    /// How many times the Flow's controls were pressed: a title chosen before
    /// the last press, wherever it is held, is not to be played after it
    /// (`flow.js`'s `gen`).
    pub(crate) fn flow_presses(&self) -> u64 {
        home_session(self, |kept| kept.presses)
    }

    /// Remembers the energies a pick came with, for the first notch from
    /// « Libre » ([`Core::nudge_energy`]).
    pub(crate) fn note_flow_energies(&self, titles: Vec<(String, Option<f64>)>) {
        if titles.iter().any(|(_, energy)| energy.is_some()) {
            prefs::update_session(self, |session| session.measured(titles));
        }
    }

    fn measured(&self, picked: Vec<(TrackCard, Option<f64>)>) -> Vec<TrackCard> {
        let titles = picked
            .iter()
            .map(|(card, energy)| (card.key.clone(), *energy));
        self.note_flow_energies(titles.collect());
        picked.into_iter().map(|(card, _)| card).collect()
    }

    /// The Flow's reserve (`flow.js`'s `reserve`): the title a start (the
    /// third of `n: 3`) or a pick (the second of `n: 2`) held OFF the queue,
    /// for an instant « suivant » and for when the next pick fails. Taken
    /// once, and only by the Flow session `sid` it was chosen for.
    pub fn take_flow_reserve(&self, sid: &str) -> Option<TrackCard> {
        home_session(self, |kept| match kept.reserve.take() {
            Some((owner, card)) if owner == sid && !sid.is_empty() => Some(card),
            other => {
                kept.reserve = other.filter(|(owner, _)| owner != sid);
                None
            }
        })
    }

    /// `GET /api/moods/<id>` — the mix a card starts, one request per tap
    /// (`Home.svelte#playMood`). A mix that is not ready answers nothing, and the
    /// screen says why.
    pub async fn mood_tracks(&self, id: &str) -> Result<Vec<TrackCard>, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_HOME));
        let before = wire::totals(&api);
        let answer = async {
            let mood = wire::fetch_mood(&api, id).await?;
            Ok::<_, CoreError>(mood.tracks.iter().map(wire::track_card).collect())
        }
        .await;
        self.note_home_traffic(&api, before);
        answer
    }

    /// "Autres suggestions": `/recommend` again, at the current level and with a
    /// new seed, exactly like `Home.svelte#refreshReco`.
    pub async fn more_suggestions(&self) -> Result<Vec<TrackCard>, CoreError> {
        let level = self.discovery_level();
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_HOME));
        let before = wire::totals(&api);
        let answer = async {
            let seed = wire::seed();
            let answer = wire::fetch_recommend(&api, level, Some(&seed)).await?;
            Ok::<_, CoreError>(answer.tracks.iter().map(wire::track_card).collect())
        }
        .await;
        self.note_home_traffic(&api, before);
        answer
    }

    /// « Pour toi » at a level the person just chose (`Home.svelte`'s
    /// `onDiscoverySettled(lv => loadReco(lv))`): `GET /recommend?d=<lv>`, no
    /// seed, ONE request. The phone kept the old level's rows until the next
    /// home open.
    pub async fn suggestions_at(&self, level: f64) -> Result<Vec<TrackCard>, CoreError> {
        let level = prefs::clamp_level(level);
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_HOME));
        let before = wire::totals(&api);
        let answer = async {
            let answer = wire::fetch_recommend(&api, level, None).await?;
            Ok::<_, CoreError>(answer.tracks.iter().map(wire::track_card).collect())
        }
        .await;
        self.note_home_traffic(&api, before);
        answer
    }

    // -- internals ------------------------------------------------------------

    /// Fills what the device knows: the hero, the resume card, the Flow and the
    /// discovery ladder. Never touches the network.
    fn apply_local(&self, data: &mut HomeData, prefs: &Prefs) {
        let name = self
            .me()
            .map(|me| me.user.name.clone())
            .filter(|name| !name.is_empty())
            .unwrap_or_default();
        let (resume, _, live) = self.queue_view();
        data.hero = Hero {
            name,
            energy: prefs.energy,
            energy_name: energy_name(prefs.energy),
            energy_steps: energy_steps(),
            discovery_name: discovery_step(prefs.level).name,
            flow_live: live,
        };
        data.resume = resume;
        data.recent = self.recent_albums();
        data.flow = self.flow_state_with(prefs);
        data.discovery = DiscoveryState {
            level: prefs.level,
            name: discovery_step(prefs.level).name,
            hint: discovery_step(prefs.level).hint,
            steps: prefs::discovery_steps(),
            flow_steps: prefs::diversity_steps(),
        };
    }

    fn flow_state_with(&self, prefs: &Prefs) -> FlowState {
        let (_, up_next, live) = self.queue_view();
        let session_energy = self.flow_session().aim(prefs).energy;
        FlowState {
            live,
            energy: prefs.energy,
            energy_name: energy_name(prefs.energy),
            session_energy,
            session_energy_name: energy_name(session_energy),
            styles: prefs.styles.clone(),
            level: prefs.level,
            aim: aim_summary(&prefs.styles, prefs.level),
            aim_short: aim_short(&prefs.styles, prefs.level),
            waiting: live && up_next.is_none(),
            up_next,
            diversity_steps: prefs::diversity_steps(),
            diversity_index: prefs::diversity_index(prefs.level) as u32,
            diversity: prefs::diversity_step(prefs.level).name,
        }
    }

    /// « Reprendre » as the saved queue says it NOW: the title and where its
    /// playhead was last saved. Disk only — the home asks it again each time it
    /// is shown, so the card follows what was heard since the home was read
    /// (reported 2026-12-03: the card stayed on the title of the app's launch).
    pub fn home_resume(&self) -> Option<ResumeCard> {
        self.queue_view().0
    }

    /// What the saved queue says: the resume card, the row after the playing
    /// one, and whether the queue is this device's Flow. Disk only.
    fn queue_view(&self) -> (Option<ResumeCard>, Option<FlowNext>, bool) {
        let Some(snapshot) = self.saved_queue() else {
            return (None, None, false);
        };
        if snapshot.is_empty() {
            return (None, None, false);
        }
        let live = snapshot
            .context
            .as_deref()
            .is_some_and(|context| context.starts_with("flow"));
        let current = snapshot.entries.get(snapshot.index);
        let resume = current.map(|entry| ResumeCard {
            key: entry.key().to_owned(),
            id: entry.id.clone(),
            title: entry.title.clone(),
            artists: entry_artists(entry),
            album: entry
                .album
                .as_ref()
                .map(|album| album.title.clone())
                .unwrap_or_default(),
            cover: entry
                .cover
                .clone()
                .or_else(|| entry.album.as_ref().and_then(|album| album.cover.clone())),
            duration_s: entry.duration,
            position_s: snapshot.position_ms as f64 / 1000.0,
        });
        let up_next = snapshot
            .entries
            .get(snapshot.index + 1)
            .map(|entry| FlowNext {
                key: entry.key().to_owned(),
                title: entry.title.clone(),
                artists: entry_artists(entry),
            });
        (resume, up_next, live)
    }

    /// The playing entry, for the feedback's `more`/`less` ids.
    fn playing_row(&self) -> Option<nz_player::Entry> {
        let snapshot = self.saved_queue()?;
        snapshot.entries.get(snapshot.index).cloned()
    }

    /// The playing title's energy as the server measured it, when it came with
    /// a Flow pick (`flow.js#nudgeEnergy`'s starting point from "Libre").
    fn playing_energy(&self) -> Option<f64> {
        let playing = self.playing_row()?;
        let energies = self.flow_session().energies;
        let mine = |key: &String| key == playing.key() || Some(key.as_str()) == playing.reference();
        energies.iter().find(|(key, _)| mine(key)).map(|row| row.1)
    }

    /// What the queue holds, so a Flow does not hand back what it already has
    /// (`flow.js#body`'s `exclude`, the SPA's own 400).
    fn queued_keys(&self) -> Vec<String> {
        let Some(snapshot) = self.saved_queue() else {
            return Vec::new();
        };
        let mut keys: Vec<String> = snapshot
            .entries
            .iter()
            .rev()
            .take(wire::EXCLUDE_MAX)
            .map(|entry| entry.key().to_owned())
            .collect();
        keys.reverse();
        keys
    }

    /// A NEW Flow session and the body of its first pick (`flow.js#startFlow`):
    /// a fresh id, nothing heard, no press, three titles (the two queued and
    /// the reserve). `style` is a start aimed at one genre (a station, the car):
    /// it stands in for the styles the person chose on the home.
    /// `from` is the list it is launched from ([`Session::from`]).
    pub(crate) fn flow_start_body(
        &self,
        style: Option<&str>,
        from: Option<String>,
    ) -> (Session, serde_json::Value) {
        let mut prefs = self.home_prefs();
        if let Some(style) = style.filter(|style| !style.is_empty()) {
            prefs.styles = vec![style.to_owned()];
        }
        let session = prefs::update_session(self, |session| {
            *session = Session {
                sid: Session::new_sid(),
                from,
                aim: Some(prefs.aim()),
                ..Session::default()
            };
        });
        let body = self.flow_body(&prefs, &session, FLOW_START_N, &[]);
        (session, body)
    }

    /// The body of the PLAYER's refill (`flow.js#pickNext`): the session the
    /// queue was started with — its notch, level, styles, presses and what it
    /// heard — so the third title of a Flow is chosen like the first. Until
    /// this the refill sent `sid`, `d` and `energy` as null and no styles: past
    /// the two titles of the start, a « Techno · Prudent » Flow became the
    /// whole taste at the account's level, and a « moins comme ça » was
    /// forgotten at once.
    ///
    /// `sid` is the queue's context id. A Flow queue that is not this
    /// session's (started on another device, restored from an older app) goes
    /// on with the person's notch, level and styles, but no presses.
    pub(crate) fn flow_refill_body(
        &self,
        sid: Option<&str>,
        exclude: &[String],
        n: u8,
    ) -> serde_json::Value {
        let prefs = self.home_prefs();
        let stored = self.flow_session();
        let session = match sid {
            Some(sid) if !sid.is_empty() && sid == stored.sid => stored,
            _ => Session {
                heard: stored.heard,
                ..Session::default()
            },
        };
        self.flow_body(&prefs, &session, n, exclude)
    }

    /// The player's report of a title heard in a Flow (`flow.js#noteHeard`).
    pub(crate) fn note_flow_heard(&self, id: &str, seconds: u32) {
        prefs::update_session(self, |session| session.hear(id, seconds));
    }

    /// The body `discover.py#flow_next` reads, built the way `flow.js#body`
    /// builds it — this is the whole point of the lot: the notch, the level and
    /// the styles the person chose really reach the pick.
    fn flow_body(
        &self,
        prefs: &Prefs,
        session: &Session,
        n: u8,
        exclude: &[String],
    ) -> serde_json::Value {
        // Two decimals: the server rounds to its own notch (`flow.js#body`
        // sends `Number(level.toFixed(2))`).
        let level = (prefs.level * 100.0).round() / 100.0;
        let aim = session.aim(prefs);
        let mut body = serde_json::json!({
            "sid": if session.sid.is_empty() { serde_json::Value::Null } else { session.sid.clone().into() },
            "d": level,
            "energy": aim.energy,
            "styles": aim.styles,
            "heard": session
                .heard
                .iter()
                .map(|(id, seconds)| serde_json::json!({"id": id, "s": seconds}))
                .collect::<Vec<_>>(),
            "more": session.more,
            "less": session.less,
            "exclude": exclude,
            "n": n,
        });
        if let Some(from) = &session.from {
            body["from"] = from.clone().into();
        }
        body
    }

    /// Books one screen-open's traffic in the core's meter, so `NzCore::stats()`
    /// answers what this screen cost without the UI counting anything itself.
    fn note_home_traffic(&self, api: &Api, before: wire::Totals) {
        let after = wire::totals(api);
        let requests = after.requests.saturating_sub(before.requests);
        if requests == 0 {
            return;
        }
        // `Meter::record` counts ONE request and its bytes; the bytes of the
        // whole run go with the first, the rest are zeros.
        self.meter().record(
            TAG_HOME,
            after.bytes_in.saturating_sub(before.bytes_in),
            after.bytes_out.saturating_sub(before.bytes_out),
        );
        for _ in 1..requests {
            self.meter().record(TAG_HOME, 0, 0);
        }
    }

    async fn fetch_releases(&self, api: &Api) -> Result<Option<ReleasesCard>, CoreError> {
        let answer = wire::fetch_releases(api).await?;
        // One card per release, newest first: its first title is what the card
        // plays (`Home.svelte#newShown`).
        let tracks: Vec<TrackCard> = answer.tracks.iter().map(wire::track_card).collect();
        let mut seen = std::collections::BTreeSet::new();
        let mut cards = Vec::new();
        for (index, track) in tracks.iter().enumerate() {
            let release = track
                .release
                .clone()
                .unwrap_or_else(|| track.album_id.clone().unwrap_or_else(|| track.id.clone()));
            if !seen.insert(release.clone()) {
                continue;
            }
            cards.push(ReleaseCard {
                key: release,
                title: if track.album.is_empty() {
                    track.title.clone()
                } else {
                    track.album.clone()
                },
                cover: track.cover.clone(),
                artist: track.artists.clone(),
                track_index: index as u32,
            });
            if cards.len() >= NEW_ROWS {
                break;
            }
        }
        Ok(Some(ReleasesCard {
            count: tracks.len() as u32,
            unseen: answer.unseen,
            pending: answer.pending,
            releases: cards,
            tracks,
        }))
    }

    async fn fetch_artists(&self, api: &Api) -> Result<Vec<ArtistCard>, CoreError> {
        let answer = wire::fetch_artists(api).await?;
        Ok(answer
            .artists
            .iter()
            .take(ARTISTS_SHOWN)
            .map(|artist| ArtistCard {
                id: artist
                    .id
                    .clone()
                    .filter(|id| !id.is_empty())
                    .unwrap_or_else(|| artist.deezer_id.to_string()),
                name: artist.name.clone(),
                picture: artist.picture.clone(),
                tracks: artist.tracks.unwrap_or(0),
                plays: artist.plays.unwrap_or(0),
            })
            .collect())
    }

    async fn fetch_moods(&self, api: &Api) -> Result<Vec<MoodCard>, CoreError> {
        let answer = wire::fetch_moods(api).await?;
        // Only the mixes that are ready: an unavailable card is a promise the
        // server cannot keep (`Home.svelte#readyMoods`).
        Ok(answer
            .moods
            .iter()
            .filter(|mood| mood.ready)
            .map(|mood| MoodCard {
                id: mood.id.clone(),
                name: mood.name.clone(),
                subtitle: mood.subtitle.clone(),
                tracks: mood.tracks,
                ready: mood.ready,
                cover: mood.cover.clone(),
            })
            .collect())
    }

    /// The Récap card: `recapyears.js#loadRecapYears`'s memo, shared with the
    /// Récap screen — ONE `GET /recap/years` per ten minutes, not one per home
    /// open (contract `search/home-reopen`).
    async fn fetch_recap(&self, api: &Api) -> Result<Option<RecapCard>, CoreError> {
        let answer = match self.fresh_recap_years() {
            Some(kept) => kept,
            None => self.fetch_recap_years_on(api).await?,
        };
        // The home's own pick (`recap.js#advertisedYear`), on the kept years.
        let years = nz_model::RecapYears {
            years: answer.years,
            latest: answer.latest,
            now_year: answer.now_year,
            min_year: answer.min_year,
            ..nz_model::RecapYears::default()
        };
        Ok(wire::advertised_year(&years).map(|row| RecapCard {
            year: row.year,
            listens: row.listens,
            minutes: row.minutes,
            partial: row.partial,
        }))
    }

    /// `/discover/prefs` then `/recommend`: the second asks with the level the
    /// first just answered, which is what `Home.svelte#loadAll` chains.
    ///
    /// The prefs failing is not « Pour toi » failing: `discovery.js#loadDiscovery`
    /// swallows that error and `Home.svelte` still asks `/recommend` at the
    /// device's own level, so this does too — and a `/recommend` that then fails
    /// is the section's failure, counted by the caller.
    async fn fetch_prefs_then_reco(
        &self,
        api: &Api,
        local_level: f64,
    ) -> Result<Vec<TrackCard>, CoreError> {
        // `discovery.js#loadDiscovery`: the account's prefs are read ONCE per
        // session (a failure is forgotten, so the next open asks again); after
        // that the device's copy, which adopted them, is the level.
        let mut level = local_level;
        if !home_session(self, |session| session.prefs_read) {
            let level_mark = self.edits().mark(prefs::KEY_LEVEL, "");
            let energy_mark = self.edits().mark(prefs::KEY_ENERGY, "");
            let account = self.account();
            match wire::fetch_prefs(api).await {
                // Another person signed in meanwhile: not their level.
                Ok(_) if self.account() != account => {}
                Ok(answer) => {
                    home_session(self, |session| session.prefs_read = true);
                    // The account's copy wins over the device's, but for a
                    // notch or a level moved while this read flew.
                    if self.edits().settled(&level_mark) {
                        self.store_level(prefs::clamp_level(answer.level));
                    }
                    if self.edits().settled(&energy_mark) {
                        self.store_energy(answer.energy.map(prefs::clamp_level));
                    }
                }
                Err(cause) => {
                    tracing::debug!(%cause, "the discovery prefs failed; the device's level is used");
                }
            }
            level = self.home_prefs().level;
        }
        let mut answer = wire::fetch_recommend(api, level, None).await?;
        // Another level chosen meanwhile: these titles are the old one's.
        let now = self.home_prefs().level;
        if now != level {
            answer = wire::fetch_recommend(api, now, None).await?;
        }
        Ok(answer.tracks.iter().map(wire::track_card).collect())
    }
}

/// What the SPA keeps for the life of its page (`discovery.js`'s `loaded`,
/// `StylePicker.svelte`'s `rowsPromise`), kept here for the life of the
/// process, per device directory and account (a sign-out is a new key).
#[derive(Default)]
struct HomeSession {
    /// `/discover/prefs` answered once: the device's copy is the level since.
    prefs_read: bool,
    /// `/flow/styles`' answer.
    styles: Option<Vec<FlowStyleRow>>,
    /// The Flow's reserve and the session it was chosen for.
    reserve: Option<(String, TrackCard)>,
    /// [`Core::flow_presses`].
    presses: u64,
}

fn home_session<T>(core: &Core, use_it: impl FnOnce(&mut HomeSession) -> T) -> T {
    static SESSIONS: std::sync::OnceLock<
        std::sync::Mutex<std::collections::HashMap<String, HomeSession>>,
    > = std::sync::OnceLock::new();
    let key = format!("{}|{}", core.config().data_dir.display(), owner(core));
    let mut sessions = SESSIONS
        .get_or_init(Default::default)
        .lock()
        .unwrap_or_else(|err| err.into_inner());
    use_it(sessions.entry(key).or_default())
}

/// Where the snapshot lives: the CACHE directory (evictable), named after a hash
/// of the account so two accounts never read each other's home (rule 3: a path
/// from the server is never trusted; this one is a hash of the person's id).
fn snapshot_name(owner: &str) -> String {
    format!("home-{:016x}.json", fnv1a(owner.as_bytes()))
}

fn snapshot_path(core: &Core, owner: &str) -> PathBuf {
    core.cache_path(&snapshot_name(owner))
}

/// The account the device's copy belongs to: `/me`'s id, `""` before a session.
fn owner(core: &Core) -> String {
    core.me()
        .map(|me| me.user.id.to_string())
        .filter(|id| !id.is_empty())
        .unwrap_or_default()
}

/// A queue entry's performer line: what it was given, else its first credited
/// artist (`format.js#artistLine`).
fn entry_artists(entry: &nz_player::Entry) -> String {
    if let Some(line) = entry
        .display_artist
        .as_deref()
        .map(str::trim)
        .filter(|line| !line.is_empty())
    {
        return line.to_owned();
    }
    if let Some(artist) = entry.artist.as_ref().map(|artist| artist.name.trim())
        && !artist.is_empty()
    {
        return artist.to_owned();
    }
    let names: Vec<&str> = entry
        .artists
        .iter()
        .map(|artist| artist.name.trim())
        .filter(|name| !name.is_empty())
        .collect();
    names.join(", ")
}

/// FNV-1a, 64 bits — the same rule `nz-cache` uses for a file name: stable
/// across runs and platforms, which is what keeps a snapshot readable after an
/// upgrade.
fn fnv1a(bytes: &[u8]) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0100_0000_01b3);
    }
    hash
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The two empty states, as `Home.svelte` decides them: an empty library is
    /// a sentence with a door, a refused one is the cause with "Réessayer".
    #[test]
    fn an_empty_home_says_whether_it_is_empty_or_broken() {
        let empty = HomeData::default();
        assert!(empty.is_empty());
        assert!(!empty.all_failed(), "nothing failed: the library is empty");

        let refused = HomeData {
            failures: 3,
            ..HomeData::default()
        };
        assert!(refused.is_empty());
        assert!(
            refused.all_failed(),
            "three sections refused and nothing to draw"
        );

        let partly = HomeData {
            failures: 3,
            artists: vec![ArtistCard {
                name: "Nina".into(),
                ..ArtistCard::default()
            }],
            ..HomeData::default()
        };
        assert!(!partly.is_empty());
        assert!(!partly.all_failed(), "one section is enough for a home");
    }

    /// The snapshot's name is a hash, stable across runs, and one account never
    /// reads another's.
    #[test]
    fn a_snapshot_is_named_after_a_hash_of_the_account() {
        let a = snapshot_name("user-a");
        assert_eq!(a, snapshot_name("user-a"), "stable");
        assert_ne!(a, snapshot_name("user-b"));
        assert!(a.starts_with("home-") && a.ends_with(".json"));
        assert!(a.chars().skip(5).take(16).all(|ch| ch.is_ascii_hexdigit()));
    }

    /// Counted bytes: the measure of "what the home holds in memory" is a sum of
    /// real string lengths, never a process RSS (worker rule 4).
    #[test]
    fn memory_is_counted_from_what_the_answer_really_holds() {
        let card = TrackCard {
            key: "deezer:1".into(),
            id: "1".into(),
            title: "Titre".into(),
            artists: "Artiste".into(),
            album: "Album".into(),
            cover: Some("/api/cover/1".into()),
            ..TrackCard::default()
        };
        let one = card.memory_bytes();
        assert!(one >= 96 + 5 + 7 + 5 + 13);

        let data = HomeData {
            reco: vec![card.clone(), card],
            ..HomeData::default()
        };
        let bytes = data.memory_bytes();
        assert!(bytes > 2 * one, "the rows are counted, one by one: {bytes}");
        assert!(
            bytes < 4_096,
            "two rows are a few hundred bytes, not a megabyte: {bytes}"
        );
    }

    /// F13: a notch moved and a level chosen while the first home loads are not
    /// put back by the account's prefs, read before them; « Pour toi » is the
    /// level's. Before the prefs answered, then after (the shelves still fly).
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_first_home_in_flight_never_undoes_a_flow_choice() {
        for slow in ["GET /api/discover/prefs", "GET /api/releases"] {
            let (server, _dir, core) = testing::configured().await;
            let core = Arc::new(core);
            server.forget();
            let mut held = crate::core::gate::hold(&server.base(), slow);
            // Held second: once it is asked, the prefs are adopted.
            let mut reco = crate::core::gate::hold(&server.base(), "GET /api/recommend");
            let loading = tokio::spawn({
                let core = Arc::clone(&core);
                async move { core.home().await }
            });
            held.arrived().await;
            if slow == "GET /api/releases" {
                reco.arrived().await;
            }
            core.save_energy(Some(0.9)).await.expect("the notch");
            core.save_discovery_level(0.8).await.expect("the level");
            held.release();
            reco.release();
            let data = loading.await.expect("no panic").expect("the home");
            assert_eq!(core.home_prefs().energy, Some(0.9), "{slow}");
            assert_eq!(core.home_prefs().level, 0.8, "{slow}");
            assert_eq!(data.hero.energy, Some(0.9), "{slow}: painted");
            assert_eq!(data.discovery.level, 0.8, "{slow}: painted");
            let last = server
                .hits()
                .into_iter()
                .rfind(|hit| hit.path.starts_with("/api/recommend"))
                .expect("« Pour toi »");
            assert_eq!(last.query("d").as_deref(), Some("0.80"), "{slow}");
        }
    }
}

/// The lot's own tests: the screen's request budget, its failure shapes and its
/// Flow — against a server that COUNTS, never against a duration.
#[cfg(test)]
mod lot_tests {
    use super::*;
    use crate::core::NetworkState;

    /// The seven routes `Home.svelte#loadAll` asks for, sorted.
    const SPA_ROUTES: [&str; 7] = [
        "GET /api/discover/prefs",
        "GET /api/flow/styles",
        "GET /api/me/artists",
        "GET /api/moods",
        "GET /api/recap/years",
        "GET /api/recommend",
        "GET /api/releases",
    ];

    /// A cold home costs the SPA's SEVEN requests and not one more (measured on
    /// `Home.svelte`'s endpoint list — `webapp/test/requests/run.mjs` has no home
    /// bench), and a warm one costs ZERO: the snapshot is on the device.
    ///
    /// Numbers this test holds: 6 requests for the sections + 1 for the style
    /// chips = 7 cold, 0 warm, and one `home` row in `NzCore::stats()` with 7.
    #[tokio::test]
    async fn a_cold_home_asks_the_spas_seven_requests_and_a_warm_one_asks_none() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();

        // The screen's two calls, in the order the ViewModel makes them.
        let data = core.home().await.expect("a home");
        let styles = core.flow_styles().await.expect("the style chips");
        assert_eq!(styles.len(), 4);
        let mut asked = server.routes();
        asked.sort();
        assert_eq!(
            asked,
            SPA_ROUTES,
            "exactly the SPA's list: 7 requests ({})",
            server.count()
        );
        assert_eq!(data.failures, 0, "nothing to apologise for");
        assert_eq!(data.hero.name, "Nadia", "the greeting names the person");
        assert_eq!(
            data.releases.as_ref().map(|card| card.releases.len()),
            Some(2),
            "two releases, three titles"
        );
        assert_eq!(data.releases.as_ref().map(|card| card.count), Some(3));
        assert_eq!(data.releases.as_ref().map(|card| card.unseen), Some(2));
        assert_eq!(
            data.releases
                .as_ref()
                .map(|card| card.releases[0].track_index),
            Some(0),
            "the first card plays the first title"
        );
        assert_eq!(data.artists.len(), 2);
        assert_eq!(
            data.artists[0].picture.as_deref(),
            Some("/api/cover/aaaaaaaa-1111-4111-8111-111111111111")
        );
        assert_eq!(data.reco.len(), 1);
        assert_eq!(data.reco[0].title, "Pour toi");
        assert_eq!(
            data.moods.len(),
            1,
            "the mix that is not ready is not offered"
        );
        assert_eq!(data.moods[0].id, "calme");
        assert_eq!(data.moods[0].tracks, 40);
        assert_eq!(
            data.recap.as_ref().map(|card| card.year),
            Some(2025),
            "the last enough year, not the empty 2024"
        );
        assert_eq!(
            data.discovery.level, 0.6,
            "the account's level, not the device's 0.35"
        );
        assert_eq!(data.hero.energy, Some(0.3), "the account's notch");
        assert_eq!(data.hero.energy_steps.len(), 6);

        let row = core
            .stats()
            .into_iter()
            .find(|row| row.tag == TAG_HOME)
            .expect("one home row");
        assert_eq!(row.requests, 7, "NzCore::stats() counts the same seven");
        assert!(
            row.bytes_in > 0,
            "the response bodies are counted, not timed: {} bytes",
            row.bytes_in
        );
        println!(
            "MEASURE home cold: {} requests, {} bytes in, {} bytes out",
            row.requests, row.bytes_in, row.bytes_out
        );

        // A warm open paints from the device: no request at all.
        server.forget();
        let cached = core.cached_home().expect("the snapshot the visit wrote");
        assert_eq!(server.count(), 0, "a warm home asks nothing");
        assert_eq!(cached.releases.as_ref().map(|card| card.count), Some(3));
        assert_eq!(cached.hero.name, "Nadia");
        assert_eq!(
            cached.hero.energy,
            Some(0.3),
            "the local copy carries the notch the account gave"
        );
    }

    /// A dead link fails fast and keeps what the person already saw: the cache
    /// answers, and NO socket is opened to learn there is no link.
    #[tokio::test]
    async fn a_dead_link_opens_no_socket_and_the_snapshot_still_paints() {
        let (server, _dir, core) = testing::configured().await;
        core.home().await.expect("one good visit");
        let warm = core.cached_home().expect("the visit's copy");
        assert!(!warm.is_empty());

        server.forget();
        let before = server.accepted();
        core.set_network(NetworkState::None);
        assert_eq!(
            core.home().await.expect_err("offline"),
            CoreError::Offline,
            "the cause is the link, not a timeout"
        );
        assert_eq!(server.accepted(), before, "not one socket was opened");
        assert_eq!(server.count(), 0);
        assert!(
            core.cached_home().is_some(),
            "the copy is what the screen keeps"
        );
    }

    /// A section that refuses costs its own sentence: the moods row (an
    /// accessory) never condemns the home, and only when the three real sections
    /// are down does the screen say "l'accueil n'a pas pu se charger".
    #[tokio::test]
    async fn a_refused_section_leaves_the_rest_of_the_home_standing() {
        let (server, _dir, core) = testing::configured().await;
        server.break_route("/api/moods", 500);
        let data = core.home().await.expect("the home still opens");
        assert!(data.moods.is_empty(), "the row is simply absent");
        assert_eq!(data.failures, 0, "a mood is not a section that condemns it");
        assert_eq!(data.artists.len(), 2);

        let (server, _dir, core) = testing::configured().await;
        server.break_route("/api/releases", 503);
        server.break_route("/api/me/artists", 503);
        server.break_route("/api/recommend", 503);
        // The SPA's `empty` also needs no mood: a home with a mix row is not an
        // empty home, even when its three real sections refused.
        server.break_route("/api/moods", 503);
        let data = core.home().await.expect("the answer, not an error");
        assert_eq!(data.failures, 3);
        assert!(data.is_empty());
        assert!(
            data.all_failed(),
            "three sections refused and nothing to draw: the card with Réessayer"
        );
    }

    /// The genres a Flow can rest on answer even when the device's copy cannot be
    /// written: the cache is a convenience, never the screen's failure
    /// (audit 2026-12-08, MOBILERS03-04).
    #[tokio::test]
    async fn the_flow_genres_answer_even_when_the_copy_cannot_be_written() {
        let (_server, _dir, core) = testing::configured().await;
        // A directory where the copy goes: the rename onto it fails.
        let path = core.cache_path(&format!(
            "flow-styles-{:016x}.json",
            fnv1a(owner(&core).as_bytes())
        ));
        std::fs::create_dir_all(&path).expect("a directory in the copy's place");
        let rows = core
            .flow_styles()
            .await
            .expect("the genres, whatever the disk says");
        assert!(!rows.is_empty());
    }

    /// The discovery prefs failing is not « Pour toi » failing: the device's own
    /// level asks `/recommend` anyway (`discovery.js#loadDiscovery` swallows the
    /// prefs error and `Home.svelte` still asks), and a `/recommend` that fails
    /// then counts as the section's failure — so a server answering 502 to
    /// everything is the « Réessayer » card, never « Ta bibliothèque est vide »
    /// (audit 2026-12-08, MOBILERS03-03).
    #[tokio::test]
    async fn the_prefs_failing_still_asks_pour_toi_and_a_dead_server_is_not_an_empty_library() {
        let (server, _dir, core) = testing::configured().await;
        server.break_route("/api/discover/prefs", 503);
        server.forget();
        let data = core.home().await.expect("the home still opens");
        let asked: Vec<String> = server
            .hits()
            .iter()
            .filter(|hit| hit.route() == "/api/recommend")
            .filter_map(|hit| hit.query("d"))
            .collect();
        assert_eq!(asked.len(), 1, "« Pour toi » asked once: {asked:?}");
        let level: f64 = asked[0].parse().expect("a level");
        assert!(
            (level - core.home_prefs().level).abs() < 0.01,
            "the device's level, {level} vs {}",
            core.home_prefs().level
        );
        assert!(!data.reco.is_empty(), "« Pour toi » is drawn");
        assert_eq!(data.failures, 0);

        let (server, _dir, core) = testing::configured().await;
        for route in [
            "/api/releases",
            "/api/me/artists",
            "/api/discover/prefs",
            "/api/recommend",
            "/api/moods",
        ] {
            server.break_route(route, 502);
        }
        let data = core.home().await.expect("the answer, not an error");
        assert_eq!(data.failures, 3, "releases, artists and « Pour toi »");
        assert!(
            data.all_failed(),
            "a server down everywhere is the card with Réessayer, not an empty library"
        );
    }

    /// The notch is the person's: it reaches the account's copy in ONE request,
    /// and a restart still paints it.
    #[tokio::test]
    async fn the_notch_reaches_the_server_in_one_request_and_survives_a_restart() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();
        core.save_energy(Some(0.7)).await.expect("saved");
        let hits = server.routes();
        assert_eq!(
            hits,
            vec!["PUT /api/discover/prefs".to_owned()],
            "one request"
        );
        let body = server.last_body("/api/discover/prefs").expect("a body");
        assert!(body.contains("0.7"), "the notch travels: {body}");
        assert_eq!(core.home_prefs().energy, Some(0.7));
        assert_eq!(prefs::energy_name(core.home_prefs().energy), "Énergique");
    }

    /// The discovery level is one PUT per released drag, and the Flow's panel
    /// reads it back.
    #[tokio::test]
    async fn the_discovery_level_is_one_round_trip_and_reads_back() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();
        let level = core.save_discovery_level(0.9).await.expect("saved");
        assert_eq!(level, 0.9);
        assert_eq!(server.routes(), vec!["PUT /api/discover/prefs".to_owned()]);
        assert_eq!(core.discovery_level(), 0.9);
        assert_eq!(core.flow_state().aim_short, "Tous les styles · Large");
        assert_eq!(core.save_discovery_level(4.0).await.expect("clamped"), 1.0);
    }

    /// The player's Flow panel reads its « Diversité » from the device's Flow
    /// state, without the home: the six stops and the ONE the level falls on
    /// (it showed none, reported 2026-12-03).
    #[tokio::test]
    async fn the_flow_state_carries_its_diversity_stops() {
        let (_server, _dir, core) = testing::configured().await;
        let state = core.flow_state();
        let names: Vec<_> = state
            .diversity_steps
            .iter()
            .map(|s| s.name.as_str())
            .collect();
        assert_eq!(
            names,
            [
                "Prudent",
                "Proche",
                "Voisin",
                "Exploration",
                "Aventure",
                "Large"
            ]
        );
        assert_eq!(
            state.diversity_steps[state.diversity_index as usize].name,
            state.diversity
        );
        core.save_discovery_level(0.5).await.expect("saved");
        let state = core.flow_state();
        assert_eq!(
            (state.diversity_index, state.diversity.as_str()),
            (3, "Exploration"),
            "ties go up"
        );
    }

    /// "Lancer le Flow" sends the SPA's OWN body: the notch, the level and the
    /// styles the person chose — which is the whole reason this lot owns them.
    #[tokio::test]
    async fn the_flow_start_carries_the_notch_the_level_and_the_styles() {
        let (server, _dir, core) = testing::configured().await;
        core.save_styles(&["Techno".to_owned(), "House".to_owned()]);
        core.store_energy(Some(0.7));
        core.store_level(0.8);
        server.forget();

        let start = core.start_flow(false).await.expect("a Flow");
        assert_eq!(
            server.routes(),
            vec!["POST /api/flow/next".to_owned()],
            "one request"
        );
        let body = server.last_body("/api/flow/next").expect("a body");
        let sent: serde_json::Value = serde_json::from_str(&body).expect("the body is JSON");
        assert_eq!(sent["energy"], 0.7, "the notch steers the first pick");
        assert_eq!(sent["d"], 0.8, "the level travels as two decimals");
        assert_eq!(sent["styles"], serde_json::json!(["Techno", "House"]));
        assert_eq!(
            sent["n"], 3,
            "two titles queued and the reserve (flow.js#startFlow)"
        );
        assert_eq!(
            sent["sid"].as_str().map(str::len),
            Some(16),
            "a session id, so the server can steer the rest"
        );
        assert_eq!(start.tracks.len(), 2, "the queue gets two");
        assert_eq!(start.tracks[0].title, "Flow 1");
        assert_eq!(start.sid, sent["sid"].as_str().unwrap_or_default());
        assert!(
            core.take_flow_reserve("another-session").is_none(),
            "another session's reserve is not this one's"
        );
        assert_eq!(
            core.take_flow_reserve(&start.sid).map(|card| card.title),
            Some("Flow 3".to_owned()),
            "the third title is held off the queue"
        );
        assert!(core.take_flow_reserve(&start.sid).is_none(), "taken once");
    }

    /// "Plus / moins comme ça" sends the session's own vocabulary and answers the
    /// next title; the queue's tail is excluded so it does not come back.
    #[tokio::test]
    async fn the_flow_feedback_records_the_press_and_asks_the_webs_counts() {
        let (server, _dir, core) = testing::configured().await;
        core.cache()
            .queue()
            .save(&nz_cache::QueueSnapshot::new(
                0,
                42_000,
                Some("flow:abcdef0123456789".to_owned()),
                vec![
                    nz_player::Entry::new("11111111-1111-4111-8111-555555555555"),
                    nz_player::Entry::new("11111111-1111-4111-8111-666666666666"),
                ],
            ))
            .expect("a saved queue");

        let state = core.flow_state();
        assert!(state.live, "the queue is this device's Flow");
        assert_eq!(
            state.up_next.as_ref().map(|next| next.key.as_str()),
            Some("11111111-1111-4111-8111-666666666666"),
            "the Flow holds the playing title and at most the next"
        );
        assert!(!state.waiting);

        server.forget();
        let next = core
            .flow_feedback(FlowFeedback::More)
            .await
            .expect("an answer");
        assert!(next.is_some(), "a title to queue");
        assert_eq!(server.routes(), vec!["POST /api/flow/next".to_owned()]);
        let body: serde_json::Value =
            serde_json::from_str(&server.last_body("/api/flow/next").expect("a body"))
                .expect("JSON");
        assert_eq!(
            body["more"],
            serde_json::json!(["11111111-1111-4111-8111-555555555555"]),
            "the playing title is what 'plus comme ça' names"
        );
        assert_eq!(
            body["n"], 2,
            "a pick: the next title and a reserve (PICK_N)"
        );
        assert_eq!(
            core.take_flow_reserve(body["sid"].as_str().unwrap_or_default())
                .map(|card| card.title),
            Some("Flow 2".to_owned()),
            "the second title is the new reserve"
        );
        assert_eq!(
            body["exclude"],
            serde_json::json!([
                "11111111-1111-4111-8111-555555555555",
                "11111111-1111-4111-8111-666666666666"
            ]),
            "what the queue holds never comes back"
        );

        core.flow_feedback(FlowFeedback::Less)
            .await
            .expect("an answer");
        let body: serde_json::Value =
            serde_json::from_str(&server.last_body("/api/flow/next").expect("a body"))
                .expect("JSON");
        assert_eq!(
            body["less"],
            serde_json::json!(["11111111-1111-4111-8111-555555555555"])
        );
        assert_eq!(
            body["n"], 1,
            "« moins comme ça » asks one (lessLikeThis → ask(1))"
        );
    }

    /// The resume card is the player's own saved queue: no request, and true
    /// after a restart (`ResumeCard.svelte`).
    #[tokio::test]
    async fn the_resume_card_reads_the_saved_queue_without_a_request() {
        let (server, _dir, core) = testing::configured().await;
        let mut entry = nz_player::Entry::new("11111111-1111-4111-8111-555555555555");
        entry.title = "Titre en cours".to_owned();
        entry.duration = 210;
        entry.cover = Some("/api/cover/501".to_owned());
        entry.album = Some(nz_player::EntryAlbum {
            title: "Le matin".to_owned(),
            cover: Some("/api/cover/501".to_owned()),
            ..Default::default()
        });
        core.cache()
            .queue()
            .save(&nz_cache::QueueSnapshot::new(
                0,
                42_000,
                Some("album:501".to_owned()),
                vec![entry],
            ))
            .expect("a saved queue");

        server.forget();
        let data = core.home().await.expect("a home");
        let resume = data.resume.expect("the card");
        assert_eq!(resume.title, "Titre en cours");
        assert_eq!(resume.album, "Le matin");
        assert_eq!(resume.position_s, 42.0, "the playhead, in seconds");
        assert_eq!(resume.duration_s, 210);
        assert!(!data.flow.live, "an album queue is not a Flow");
        assert_eq!(server.count(), 6, "the queue cost no request of its own");
    }

    /// A mood tap is ONE request (`Home.svelte#playMood`), and the mix arrives
    /// as queue rows.
    #[tokio::test]
    async fn a_mood_tap_is_one_request_and_a_finite_list() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();
        let tracks = core.mood_tracks("calme").await.expect("the mix");
        assert_eq!(server.routes(), vec!["GET /api/moods/calme".to_owned()]);
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].title, "Mix 1");
        let row = tracks[0].to_row(0);
        assert_eq!(row.source, "deezer");
        assert_eq!(row.cover.as_deref(), Some("/api/cover/501"));
    }

    /// The styles are asked ONCE for the session and kept: the home's chips and
    /// Explorer's tiles must not each pay for them (`StylePicker.svelte`).
    #[tokio::test]
    async fn the_styles_are_asked_once_and_kept_on_the_device() {
        let (server, _dir, core) = testing::configured().await;
        assert!(core.cached_flow_styles().is_empty(), "nothing yet");
        server.forget();
        let rows = core.flow_styles().await.expect("the genres");
        assert_eq!(server.routes(), vec!["GET /api/flow/styles".to_owned()]);
        assert_eq!(rows.len(), 4);
        assert_eq!(rows[0].name, "Techno");
        assert_eq!(rows[3].parent.as_deref(), Some("Techno"));

        server.forget();
        let kept = core.cached_flow_styles();
        assert_eq!(kept.len(), 4);
        assert_eq!(server.count(), 0, "the second screen pays nothing");
        // `StylePicker.svelte#loadStyleRows`: a second ask in the session is
        // the session's answer, 0 requests (a new HomeModel asked again).
        let again = core.flow_styles().await.expect("the genres again");
        assert_eq!(again.len(), 4);
        assert_eq!(server.count(), 0, "once per session");
    }

    /// `discovery.js#loadDiscovery` and `recapyears.js`: a second home in the
    /// session asks neither `/discover/prefs` nor `/recap/years` again — four
    /// requests, not six (contract `search/home-reopen`).
    #[tokio::test]
    async fn a_second_home_asks_the_prefs_and_the_years_once_per_session() {
        let (server, _dir, core) = testing::configured().await;
        core.home().await.expect("a first home");
        server.forget();
        let data = core.home().await.expect("a second home");
        let mut asked = server.routes();
        asked.sort();
        assert_eq!(
            asked,
            vec![
                "GET /api/me/artists".to_owned(),
                "GET /api/moods".to_owned(),
                "GET /api/recommend".to_owned(),
                "GET /api/releases".to_owned(),
            ]
        );
        assert_eq!(data.discovery.level, 0.6, "the level the session adopted");
        assert_eq!(
            data.recap.as_ref().map(|card| card.year),
            Some(2025),
            "the card from the kept years"
        );
    }

    /// A level just chosen reads « Pour toi » at it, no seed, the web's
    /// `toFixed(2)` (0.625 is `d=0.63`, not Rust's tie-to-even `0.62`).
    #[tokio::test]
    async fn the_level_chosen_reads_pour_toi_at_it() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();
        let rows = core.suggestions_at(0.625).await.expect("rows");
        assert_eq!(rows.len(), 1);
        let hit = server.hits().pop().expect("the hit");
        assert_eq!(hit.query("d").as_deref(), Some("0.63"));
        assert_eq!(hit.query("seed"), None);
    }

    /// "Autres suggestions" asks again with a seed, as `Home.svelte#refreshReco`
    /// does: one request, and it carries the level.
    #[tokio::test]
    async fn another_suggestion_is_one_request_at_the_current_level() {
        let (server, _dir, core) = testing::configured().await;
        core.store_level(0.55);
        server.forget();
        let rows = core.more_suggestions().await.expect("rows");
        assert_eq!(rows.len(), 1);
        assert_eq!(server.routes(), vec!["GET /api/recommend".to_owned()]);
        let hit = server.hits().pop().expect("the hit");
        assert_eq!(hit.query("d").as_deref(), Some("0.55"));
        assert!(
            hit.query("seed").is_some(),
            "a new seed, so the pool is redrawn"
        );
    }

    /// The controls step one notch at a time, in the Flow that plays: the notch
    /// the next one starts from stays the home's (`flow.js#nudgeEnergy` writes
    /// `flowSession`, never `startEnergy`).
    #[test]
    fn a_notch_nudge_steps_one_notch_of_this_flow_alone() {
        let dir = testing::TempDir::new("home-nudge");
        let core = dir.core();
        // From "Libre" with nothing playing the SPA starts at the middle notch
        // (0.5) and takes one step UP from it (`flow.js#nudgeEnergy`).
        assert_eq!(core.nudge_energy(1), Some(0.7), "from Libre, up from 0.5");
        assert_eq!(core.home_prefs().energy, None, "the start notch is Libre");
        assert_eq!(core.nudge_energy(1), Some(0.9));
        assert_eq!(core.nudge_energy(1), Some(0.9), "the loudest notch holds");
        assert_eq!(core.nudge_energy(-1), Some(0.7));
        assert_eq!(core.nudge_energy(0), Some(0.7), "read, not moved");
        let state = core.flow_state();
        assert_eq!((state.energy, state.session_energy), (None, Some(0.7)));
        assert_eq!(state.energy_name, "Libre");
        assert_eq!(state.session_energy_name, "Énergique");
        for _ in 0..4 {
            core.nudge_energy(-1);
        }
        assert_eq!(core.nudge_energy(-1), Some(0.1), "the softest notch holds");
    }

    /// A Flow keeps what it was started with: its style (a station's) and its
    /// notch reach the refill, whatever the home is set to meanwhile.
    #[tokio::test]
    async fn a_flow_keeps_its_own_aim_to_its_last_title() {
        let (_server, _dir, core) = testing::configured().await;
        core.store_energy(Some(0.3));
        core.save_styles(&["Techno".to_owned()]);
        let (session, _) = core.flow_start_body(Some("Fado"), None);
        core.store_energy(Some(0.9));
        core.save_styles(&["House".to_owned()]);

        let refill = core.flow_refill_body(Some(&session.sid), &[], 1);
        assert_eq!(refill["energy"], 0.3);
        assert_eq!(refill["styles"], serde_json::json!(["Fado"]));
        core.nudge_energy(1);
        let refill = core.flow_refill_body(Some(&session.sid), &[], 1);
        assert_eq!(refill["energy"], 0.5);
        assert_eq!(refill["styles"], serde_json::json!(["Fado"]));

        // Another device's Flow, and a session an older app wrote: the home's.
        let foreign = core.flow_refill_body(Some("another"), &[], 1);
        assert_eq!(foreign["styles"], serde_json::json!(["House"]));
        prefs::update_session(&core, |session| session.aim = None);
        let old = core.flow_refill_body(Some(&session.sid), &[], 1);
        assert_eq!(old["energy"], 0.9);
        assert_eq!(old["styles"], serde_json::json!(["House"]));
    }

    /// A press drops the title chosen before it: when the pick that follows
    /// fails, nothing the person just steered away from is left to play.
    #[tokio::test]
    async fn a_press_drops_the_reserve_chosen_before_it() {
        for kind in [FlowFeedback::More, FlowFeedback::Less, FlowFeedback::Reaim] {
            let (server, _dir, core) = testing::configured().await;
            let start = core.start_flow(false).await.expect("a Flow");
            server.break_route("/api/flow/next", 503);
            core.flow_feedback(kind).await.expect_err("the pick failed");
            assert!(core.take_flow_reserve(&start.sid).is_none(), "{kind:?}");
        }
    }
}
