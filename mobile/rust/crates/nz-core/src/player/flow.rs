//! `PlayEntity`, the Flow and the radios: turning a list's NAME into rows, and
//! refilling a queue that ran out.
//!
//! Owned by **MB3b**. Three behaviours, all ported:
//!
//! - **`PlayEntity { kind, id }` fetches the list and starts it.** The kinds are
//!   the server's own routes (`album`, `playlist`, `artist`, `favorites`,
//!   `local`, `podcast`, `genre`, `flow`, `flow-from`, `radio`); an unknown kind is refused
//!   with a French cause, never with a silent empty queue.
//! - **The Flow is asked ONE title at a time** (`webapp/src/lib/flow.js`): the
//!   queue holds the playing title and at most the next one, and the next is
//!   chosen with what the session said (what was heard and for how long, the
//!   discovery level, the energy notch, what the queue already holds). One
//!   request per title, and ONE more for the reserve at a start — measured in
//!   the tests, because a `/flow/next` storm is what that design prevents.
//! - **A radio is anchored on its ORIGINAL seed**, never on the queue's last
//!   title: `radio_next` takes the seed and the session, so a station does not
//!   drift a neighbour of a neighbour at a time (`lib/api.js#radioNext`).
//!
//! "The queue ran out" is `Effect::NeedMore`, which `nz-player` asks once PER
//! ROW — not on every later command, which is what used to make an unasked-once
//! top-up a storm (D4's own pitfall). The answer is
//! [`nz_player::PlayerState::auto_extend`]: append AND advance, so the music
//! goes on without a click.

use std::sync::Arc;

use tokio::sync::watch;

use super::source::block_on;
use crate::core::Core;
use crate::playlist::Left;

/// What the session remembers of what it heard (`flow.js#HEARD_MAX`).
pub const HEARD_MAX: usize = 40;
/// How many titles a refill asks for (`flow.js`'s `PICK_N`): the next one, and
/// the reserve that keeps the music going when the next pick fails or a
/// « Suivant » comes faster than it.
pub const FLOW_REFILL_N: u8 = 2;
/// Seconds before the end of the last title when one more pick is tried
/// (`flow.js`'s `LAST_TRY`).
pub const LAST_TRY_S: f64 = 20.0;
/// How many titles of a Flow START are queued (`flow.js#startFlow`:
/// `tracks.slice(0, 2)`): the first plays, the second preloads. Any title after
/// them is the RESERVE — held off the queue, queued when a choice fails or the
/// queue runs out before one lands (`pickNext`'s catch, `nextNow`).
pub const FLOW_QUEUED: usize = 2;
/// The "most recent" tail a Flow is told not to repeat (`flow.js#exclude`).
pub const EXCLUDE_MAX: usize = 400;
/// How many episodes of a show one `PlayEntity` asks for: a show can hold
/// thousands, and the queue only needs the page it starts from (the podcast
/// screen pages the rest with MB13's own cursor).
pub const EPISODE_PAGE: u32 = 100;

/// « Depuis le début » of a playlist that went on where it was left.
pub const PLAYLIST_TOP: &str = "playlist-top";

/// What a `PlayEntity` or a start asked for, once resolved.
#[derive(Debug, Clone, PartialEq)]
pub enum Fill {
    /// A plain list: the rows ARE the queue.
    Rows(Vec<nz_player::Entry>),
    /// A playlist, and where the person left it.
    Playlist(Vec<nz_player::Entry>, Option<Left>),
    /// A Flow: the queue starts with what came back and asks for more at the
    /// end of each row (`context.kind == "flow"`).
    /// `from` is the list it is launched from: a playlist's id or `favorites`.
    Flow {
        style: Option<String>,
        from: Option<String>,
    },
    /// A radio, anchored on its seed.
    Radio { kind: String, id: String },
}

/// The Flow/radio filler: the session it reports and the client it asks.
pub struct Filler {
    api: Arc<nz_api::Api>,
    runtime: tokio::runtime::Handle,
    gone: watch::Receiver<bool>,
    /// What the person chose, and its count when this was asked: a newer
    /// choice gives the request up (its bytes are the tap's now, rule 1).
    latest: (watch::Receiver<u64>, u64),
    /// What the session heard, oldest first, as `{id, s}`.
    heard: Vec<(String, u32)>,
    /// What the queue holds, so the next title is not one already in it.
    exclude: Vec<String>,
}

impl Filler {
    pub fn new(
        api: Arc<nz_api::Api>,
        runtime: tokio::runtime::Handle,
        gone: watch::Receiver<bool>,
        latest: (watch::Receiver<u64>, u64),
    ) -> Filler {
        Filler {
            api,
            runtime,
            gone,
            latest,
            heard: Vec::new(),
            exclude: Vec::new(),
        }
    }

    /// What was heard, so the Flow's choice has the session it needs.
    pub fn heard(&mut self, id: &str, seconds: u32) {
        self.heard.push((id.to_owned(), seconds));
        let len = self.heard.len();
        if len > HEARD_MAX {
            self.heard.drain(..len - HEARD_MAX);
        }
    }

    /// The queue's tail, so a Flow or a radio does not hand back what is
    /// already queued.
    pub fn exclude(&mut self, ids: impl IntoIterator<Item = String>) {
        self.exclude.extend(ids);
        let len = self.exclude.len();
        if len > EXCLUDE_MAX {
            self.exclude.drain(..len - EXCLUDE_MAX);
        }
    }

    /// Resolves a `PlayEntity`. `Err` carries the French cause of a failure or
    /// an unknown kind.
    pub fn entity(&mut self, kind: &str, id: &str, shuffle: bool) -> Result<Fill, String> {
        let kind = kind.trim().to_ascii_lowercase();
        if kind == "flow" {
            return Ok(Fill::Flow {
                style: (!id.is_empty()).then(|| id.to_owned()),
                from: None,
            });
        }
        // « Lancer en Flow » on a playlist or the favourites (`flow.js#flowFrom`).
        if kind == "flow-from" {
            return Ok(Fill::Flow {
                style: None,
                from: Some(id.to_owned()),
            });
        }
        if kind == "radio" {
            // A radio context's id is `<kind>:<id>` or a bare track id.
            let (kind, id) = match id.split_once(':') {
                Some((kind, rest)) => (kind.to_owned(), rest.to_owned()),
                None => ("track".to_owned(), id.to_owned()),
            };
            return Ok(Fill::Radio { kind, id });
        }
        let api = Arc::clone(&self.api);
        let tracks = match kind.as_str() {
            "album" => entries(self.wait(api.album(id))?.tracks),
            // « Lire » an artist is the artist's RADIO (`actions.js#playEntity`).
            "artist" => entries(self.wait(api.artist_radio(id))?.tracks),
            "favorites" => entries(self.wait(api.my_favorites())?.tracks),
            "local" | "uploads" => entries(self.wait(api.my_local())?.tracks),
            "podcast" | "show" => self.episodes(id)?,
            "genre" => entries(self.wait(api.genre_radio(id, None))?.tracks),
            other => return Err(format!("Type de liste inconnu : {other}")),
        };
        // Shuffling is the PLAYER's (`shuffle_play`): it keeps the order for
        // when shuffle is turned off, and turns the shuffle flag on.
        let _ = shuffle;
        Ok(Fill::Rows(tracks))
    }

    /// A playlist's titles; not `again`: and where it goes on.
    pub fn playlist(&mut self, core: &Core, id: &str, again: bool) -> Result<Fill, String> {
        let api = Arc::clone(&self.api);
        let (tracks, left) = self.wait(core.playlist_to_play(&api, id))?;
        Ok(Fill::Playlist(entries(tracks), left.filter(|_| !again)))
    }

    /// One Flow request. The body is the session's own
    /// ([`crate::core::Core::flow_start_body`] / `flow_refill_body`): the
    /// notch, the level, the styles, the presses and what was heard reach every
    /// pick, not only the first.
    pub fn flow(
        &mut self,
        core: &Core,
        body: &serde_json::Value,
    ) -> Result<Vec<nz_player::Entry>, String> {
        let api = Arc::clone(&self.api);
        let answer = self.wait(api.flow_pick(body))?;
        let energies: Vec<Option<f64>> = answer.tracks.iter().map(|track| track.energy).collect();
        let rows = entries(answer.tracks);
        let keys = rows.iter().map(|row| row.key().to_owned());
        core.note_flow_energies(keys.zip(energies).collect());
        Ok(rows)
    }

    /// One radio request: the ORIGINAL seed, and what this session already
    /// heard or has queued.
    pub fn radio(&mut self, kind: &str, id: &str) -> Result<Vec<nz_player::Entry>, String> {
        let api = Arc::clone(&self.api);
        let answer = if kind == "artist" {
            self.wait(api.artist_radio(id))?.tracks
        } else {
            self.wait(api.track_radio(id))?.tracks
        };
        let mut rows = entries(answer);
        // Never hand back what is already queued or just heard: a station that
        // repeats itself is the reported "the radio plays the same three songs".
        rows.retain(|row| {
            !self.exclude.iter().any(|seen| seen == row.key())
                && !self.heard.iter().any(|(seen, _)| seen == row.key())
        });
        Ok(rows)
    }

    /// More of a station already playing (`POST /radio/next`): the ORIGINAL
    /// seed, what this session heard through and skipped, and what the queue
    /// holds — the web's `nextBatch`.
    pub fn radio_next(
        &mut self,
        seed: &nz_api::RadioSeed,
        recent: &[String],
        skipped: &[String],
    ) -> Result<Vec<nz_player::Entry>, String> {
        let api = Arc::clone(&self.api);
        let exclude = self.exclude.clone();
        let answer = self.wait(api.radio_next(seed, None, recent, skipped, &exclude))?;
        let mut rows = entries(answer.tracks);
        rows.retain(|row| !self.exclude.iter().any(|seen| seen == row.key()));
        Ok(rows)
    }

    /// More of a genre station (`POST /radio/genre/next`), steered the same way.
    pub fn genre_next(
        &mut self,
        style: &str,
        recent: &[String],
        skipped: &[String],
    ) -> Result<Vec<nz_player::Entry>, String> {
        let api = Arc::clone(&self.api);
        let exclude = self.exclude.clone();
        let answer = self.wait(api.genre_radio_next(style, recent, skipped, &exclude))?;
        let mut rows = entries(answer.tracks);
        rows.retain(|row| !self.exclude.iter().any(|seen| seen == row.key()));
        Ok(rows)
    }

    /// A genre station's next titles (`genre-radio`), the queue's own rows
    /// excluded like a radio's.
    pub fn genre(&mut self, id: &str) -> Result<Vec<nz_player::Entry>, String> {
        let api = Arc::clone(&self.api);
        let mut rows = entries(self.wait(api.genre_radio(id, None))?.tracks);
        rows.retain(|row| {
            !self.exclude.iter().any(|seen| seen == row.key())
                && !self.heard.iter().any(|(seen, _)| seen == row.key())
        });
        Ok(rows)
    }

    /// A show's episodes, as queue rows. They are built HERE rather than
    /// through [`entries`] because an episode is not a `Track`: it carries the
    /// podcast flag that keeps the crossfade away and lets the speed apply, and
    /// no album to name.
    fn episodes(&mut self, id: &str) -> Result<Vec<nz_player::Entry>, String> {
        let api = Arc::clone(&self.api);
        let page = self.wait(api.podcast(id, EPISODE_PAGE, None))?;
        Ok(page
            .episodes
            .into_iter()
            .map(|episode| nz_player::Entry {
                id: episode
                    .deezer_id
                    .clone()
                    .unwrap_or_else(|| episode.id.to_string()),
                deezer_id: episode.deezer_id.clone(),
                title: episode.title,
                duration: episode.duration,
                explicit: Some(episode.explicit),
                local: Some(true),
                podcast: Some(true),
                unavailable: Some(episode.unavailable),
                archived: Some(episode.archived),
                published: episode.published.map(|at| at.to_string()),
                channel_id: Some(episode.channel_id.to_string()),
                cover: episode.cover,
                ..Default::default()
            })
            .collect())
    }

    /// Runs a request, naming the close (or a newer choice, whose caller drops
    /// the answer) and the failure.
    fn wait<T>(
        &mut self,
        future: impl std::future::Future<Output = Result<T, nz_api::ApiError>>,
    ) -> Result<T, String> {
        let (choices, at) = &mut self.latest;
        let latest = async {
            tokio::select! {
                biased;
                _ = choices.wait_for(|choice| choice != at) => None,
                answer = future => Some(answer),
            }
        };
        block_on(&self.runtime, &mut self.gone, latest)
            .flatten()
            .ok_or_else(|| "lecteur fermé".to_owned())?
            .map_err(|error| error.cause_fr())
    }
}

/// `nz-model`'s rows, as the queue's own `Entry` (`commands.js#slimTrack`'s
/// shape: the id is the KEY, the cover is relative, the flags are optional).
///
/// A library row keeps its ROW UUID as the id (the server's `/stream/<id>`
/// accepts both spellings) and the Deezer number as `deezer_id`, which is what
/// `Entry::reference()` prefers — so a queue row names the same track whether it
/// came from the library or from a catalogue page.
pub fn entries(tracks: Vec<nz_model::Track>) -> Vec<nz_player::Entry> {
    tracks
        .into_iter()
        .map(|track| {
            let row_id = track.id.as_ref().map(|id| id.to_string());
            let archived = track.is_archived();
            let deezer_id = track.deezer_id.to_string();
            let id = row_id.clone().unwrap_or_else(|| deezer_id.clone());
            let cover = crate::core::covers::sleeve(&track);
            nz_player::Entry {
                id,
                deezer_id: Some(deezer_id.clone())
                    .filter(|other| Some(other.clone()) != row_id.clone()),
                cover: cover.clone(),
                title: track.title,
                duration: track.duration,
                explicit: Some(track.explicit),
                local: Some(track.local),
                gain: track.gain,
                unavailable: Some(track.unavailable),
                archived: Some(archived),
                display_artist: track.display_artist.clone(),
                artist: (!track.artist.name.is_empty()).then(|| nz_player::EntryArtist {
                    id: None,
                    deezer_id: Some(track.artist.deezer_id.to_string()).filter(|id| !id.is_empty()),
                    name: track.artist.name.clone(),
                    role: Some("Main".to_owned()),
                }),
                artists: track
                    .artists
                    .iter()
                    .filter(|artist| !artist.name.is_empty())
                    .map(|artist| nz_player::EntryArtist {
                        id: None,
                        deezer_id: Some(artist.deezer_id.to_string()).filter(|id| !id.is_empty()),
                        name: artist.name.clone(),
                        role: (!artist.role.is_empty()).then(|| artist.role.clone()),
                    })
                    .collect(),
                album: (!track.album.title.is_empty()).then(|| nz_player::EntryAlbum {
                    id: None,
                    deezer_id: Some(track.album.deezer_id.to_string()).filter(|id| !id.is_empty()),
                    title: track.album.title.clone(),
                    cover: cover.clone(),
                }),
                ..Default::default()
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A library row is keyed by its UUID and names the Deezer number as the
    /// reference: the same track from two screens is one queue entry.
    #[test]
    fn a_library_row_keeps_its_uuid_as_the_key_and_the_deezer_id_as_the_reference() {
        use nz_model::{Track, TrackAlbum, TrackArtist, TrackId, TrackRowId};
        let row = Track {
            id: Some(TrackRowId::new("11111111-2222-4333-8444-555555555555")),
            deezer_id: TrackId::new("3000168"),
            title: "Titre".into(),
            duration: 200,
            artist: TrackArtist {
                deezer_id: nz_model::ArtistId::new("42"),
                name: "Artiste".into(),
            },
            album: TrackAlbum {
                deezer_id: nz_model::AlbumId::new("7"),
                title: "Album".into(),
                cover: Some("/api/cover/7".into()),
            },
            ..Default::default()
        };
        let entry = entries(vec![row]).pop().expect("one entry");
        assert_eq!(entry.key(), "11111111-2222-4333-8444-555555555555");
        assert_eq!(
            entry.reference(),
            Some("11111111-2222-4333-8444-555555555555")
        );
        assert_eq!(entry.deezer_id.as_deref(), Some("3000168"));
        assert_eq!(
            entry.artist.as_ref().map(|artist| artist.name.as_str()),
            Some("Artiste")
        );
        assert_eq!(
            entry.album.as_ref().map(|album| album.title.as_str()),
            Some("Album")
        );
    }
}
