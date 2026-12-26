//! The ONE track-actions spec every list shares: like/dislike, play next, add to
//! queue, radio, add to playlist, credits, replace, share.
//!
//! Owned by **MB10** (docs/agents/mobile.md, "Module and file ownership"): the
//! lot fills this directory and edits no other file of the crate.
//!
//! # What this area is
//!
//! `webapp/src/lib/trackmenu.js` decides WHICH entries a title's menu has, and
//! `lib/actions.js`, `lib/replace.js`, `components/PlaylistPicker.svelte` and
//! `components/ReplaceSheet.svelte` decide what each one DOES. This area is both
//! halves, ported:
//!
//! | This area | The SPA |
//! |---|---|
//! | [`menu`] — the builder, as data | `lib/trackmenu.js` |
//! | [`Core::set_favorite`] | `lib/actions.js#toggleFavorite` |
//! | [`Core::set_dislike`] | `lib/actions.js#toggleDislike` |
//! | [`Core::menu_playlists`], [`Core::add_to_playlist`], [`Core::create_playlist`] | `PlaylistPicker.svelte` + `lib/actions.js` |
//! | [`Core::replace_candidates`], [`Core::replace`], [`Core::replace_status`] | `ReplaceSheet.svelte` + `lib/replace.js` |
//! | [`Core::best_replacements`] | `UnavailableList.svelte`'s inline stand-ins (`?best=2`) |
//! | [`Core::delete_track`] | `ReplaceSheet.svelte#removeTrack` (`DELETE /api/track/<id>`) |
//! | [`Core::delete_uploads`], [`Core::delete_tracks`] | `DELETE /api/local/<id>`, `UnavailableList.svelte#deleteSelected` |
//! | [`Core::share_link`] | the share sheet's link, `playlist_share.py` |
//!
//! Everything that PLAYS (`playNext`, `addToQueue`, `remove`) or LEADS somewhere
//! (`credits`, `artist`, `album`, `podcast`) is a player command or a route, not a
//! request: the menu hands the verb to the Kotlin side, which uses the player the
//! app already has and the shell's `NzNavigator`.
//!
//! # Writes are optimistic, and every list sees it in the same frame
//!
//! A like patches every open [`crate::lists::List`] row carrying the key
//! (`Registry::update_rows`) BEFORE the request is sent, and patches it back when
//! the server refuses — the desktop's rule, and the reason a heart never waits for
//! the link. The patch bumps each list's `version`, so a screen that windows a
//! handle re-reads the row it is drawing; MB10's own listener
//! (`nz-ffi`'s `subscribe_actions`) tells every surface when it happened.
//!
//! # Counted, not timed
//!
//! Every request of this area is booked under [`TAG_ACTIONS`], so
//! `NzCore::stats()` answers what the menu cost: **0 requests to open it** (it is
//! a pure function), 1 for a favourite, 1 to add, 1 to look for a replacement.
//! The picker's list is the library's own (`userPlaylists(false)`, one memo and
//! one request for both screens), so it is booked under `TAG_LIBRARY`: 1 cold,
//! 0 once either screen read it.

mod audition;
mod lanes;
mod menu;
mod shares;
pub(crate) mod store;
mod wire;

#[cfg(test)]
mod testing;

use std::sync::atomic::{AtomicU64, Ordering};

use nz_api::Api;
use nz_model::ArtistHint;

pub(crate) use lanes::{Flag, Ticket, WriteLanes};

pub use audition::{Audition, READ_AHEAD_BYTES, READ_TIMEOUT, SEEK_SLACK_BYTES};
pub use menu::{
    DL_QUALITIES, LastPlaylist, MenuAction, MenuContext, MenuEntry, MenuItem, MenuPerson, Surface,
    build,
};
pub use shares::{SharedLink, TrackShareView, expiry_label, last_listen_label, listened_label};

use crate::core::{Core, CoreError};
use crate::lists::Row;

/// How many titles' loudness [`Core::preview_gain`] keeps per process.
const KNOWN_GAINS_MAX: usize = 512;

/// The loudness learned for the previews, per server, account and title.
fn known_gains() -> &'static std::sync::Mutex<std::collections::HashMap<String, Option<f64>>> {
    static KNOWN: std::sync::OnceLock<
        std::sync::Mutex<std::collections::HashMap<String, Option<f64>>>,
    > = std::sync::OnceLock::new();
    KNOWN.get_or_init(Default::default)
}

/// The tag every request of this area is counted under (`NzCore::stats`).
pub const TAG_ACTIONS: &str = "actions";

/// A playlist the picker offers: only the fields its row draws.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PlaylistChoice {
    pub id: String,
    pub title: String,
    pub cover: Option<String>,
    pub nb_tracks: u32,
    /// The person may write to it: a viewer's list is not a target (the SPA's own
    /// filter, `editableList`).
    pub editable: bool,
    /// `owner`, `editor`, `viewer` — a shared list says whose it is.
    pub role: Option<String>,
    pub owner: Option<String>,
    /// The last playlist used, so its row can carry the « récente » badge.
    pub recent: bool,
    /// The playlist's content counter: what a `409` would carry, and what the
    /// playlist page windows by. Kept so the add can send it when it has one.
    pub version: u32,
}

/// What « Importer mon fichier » did: the imported row's title (the toast's
/// « « titre » remplace … ») and the replacement's own report.
#[derive(Debug, Clone, PartialEq)]
pub struct UploadReplacement {
    pub title: String,
    pub report: MutationReport,
}

/// One stand-in the replacement sheet offers.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct ReplaceCandidate {
    /// The row key a like or a patch would use (`<source>:<id>`).
    pub key: String,
    /// What `/api/replace` names it by (a row UUID, or the provider id of a
    /// catalogue result it will import).
    pub id: String,
    pub title: String,
    pub artists: String,
    pub album: String,
    pub album_id: Option<String>,
    pub duration_s: u32,
    pub cover: Option<String>,
    /// `deezer`, `local`, `youtube` — the sheet's source mark.
    pub source: String,
    /// A file already on this server: it can never go away again.
    pub local: bool,
    /// ReplayGain in dB when the server measured it: « Écouter » plays the
    /// candidate at the player's level (`replace.js#togglePreview`).
    pub gain: Option<f64>,
}

/// `GET /api/replace/candidates/<id>`: the matches, and where the fallback
/// answered on its own.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct ReplaceAnswer {
    /// The query the server actually searched (the sheet's box is pre-filled with
    /// it).
    pub query: String,
    pub candidates: Vec<ReplaceCandidate>,
    /// The fallback source that answered unprompted (`fallback_auto`), when the
    /// main source found nothing.
    pub fallback_auto: Option<String>,
}

/// One title the server refused to delete, and why — never a bare count (rule 2).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Kept {
    pub id: String,
    /// `archived`, `playable`, `error` — the server's own reason key.
    pub reason: String,
}

/// A job's answer: what a replacement or a bulk deletion did.
///
/// The rewrite runs on a server worker, so the first answer carries the handle and
/// nothing else; the screen polls [`Core::replace_status`] /
/// [`Core::delete_status`] until `running` is false, then reads `deleted`/`kept`
/// and the causes.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct MutationReport {
    pub job: Option<String>,
    pub running: bool,
    pub ok: bool,
    /// How many playlists the rewrite touched.
    pub playlists: u32,
    pub favorites: u32,
    /// The titles removed (a bulk deletion), in the server's order.
    pub deleted: Vec<String>,
    /// The titles kept, each with its cause.
    pub kept: Vec<Kept>,
    /// The titles the server never had.
    pub missing: Vec<String>,
    /// How far the job is: `done` of `total`.
    pub done: u32,
    pub total: u32,
    /// The failure's cause, when the job failed as a whole.
    pub error: Option<String>,
}

impl MutationReport {
    /// The handle a mutation answered, before its first status read.
    fn started(job: String) -> MutationReport {
        MutationReport {
            job: Some(job),
            running: true,
            ..MutationReport::default()
        }
    }
}

/// Who is asking, for the menu's own flags: the account's rights and the last
/// playlist used. A platform-shaped record with no FFI type (the FFI converts).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Actor {
    /// The account administers this server (`isAdmin` in the SPA).
    pub admin: bool,
    /// The last playlist a title was added to.
    pub last_playlist: Option<LastPlaylist>,
}

/// What the app's own lists are told when a menu entry changed their rows: the
/// keys, and the counter a screen compares to re-window.
pub trait ActionSink: Send + Sync {
    fn on_rows_changed(&self, keys: Vec<String>, version: u64);
}

/// The count of every `.part`-safe write this area has done — the version a
/// screen re-windows on when its rows changed without a re-fetch.
static ROWS_VERSION: AtomicU64 = AtomicU64::new(0);

/// The counter the listener pushes: it only ever grows, so a screen can compare
/// two readings.
pub fn rows_version() -> u64 {
    ROWS_VERSION.load(Ordering::SeqCst)
}

/// The subscribed surfaces, in a module-level list rather than on `Core`: this
/// lot owns its own files and `core/mod.rs` is MB2's. The core is ONE per process
/// (`NzCore`), so the lifetime is the same.
static ACTION_SINKS: std::sync::Mutex<Vec<std::sync::Arc<dyn ActionSink>>> =
    std::sync::Mutex::new(Vec::new());

/// Subscribes a surface to the "these rows changed" signal, replacing a previous
/// subscription from the same process (the app has ONE shell).
pub fn subscribe(sink: std::sync::Arc<dyn ActionSink>) {
    let mut sinks = ACTION_SINKS
        .lock()
        .unwrap_or_else(|error| error.into_inner());
    sinks.clear();
    sinks.push(sink);
}

fn action_sinks() -> Vec<std::sync::Arc<dyn ActionSink>> {
    ACTION_SINKS
        .lock()
        .unwrap_or_else(|error| error.into_inner())
        .clone()
}

/// The sources a track row's key is prefixed with (`<source>:<id>`, the
/// list's source chip). Nothing else is stripped: an episode's queue key is
/// `<episode>:<index>`, and its index is not a title.
const ROW_SOURCES: [&str; 4] = ["deezer", "youtube", "upload", "local"];

/// The request reference a row key names: `<source>:<id>` → the id the server
/// resolves (`trackkey.js#trackRef` — the row's UUID when it has one, else the
/// provider's id). A key that is already bare (a favourite's row) is itself.
///
/// The server never resolves a row key: `deezer:<row uuid>` is read as a
/// Deezer id and names nothing (lyrics answered `null`, a playlist add dropped
/// the title). Every request built from a key goes through here.
pub fn reference_of(key: &str) -> &str {
    match key.split_once(':') {
        Some((source, id)) if !id.is_empty() && ROW_SOURCES.contains(&source) => id,
        _ => key,
    }
}

/// The formats `GET /api/share/file` transcodes to (`neezer/webui/share.py`'s
/// `_FORMATS`); anything else is refused before a request leaves.
const SHARE_FORMATS: [&str; 3] = ["mp3", "m4a", "flac"];

/// The longest clip the server cuts (`neezer/webui/share.py`'s `CLIP_MAX_SECONDS`).
pub const CLIP_MAX_SECONDS: f64 = 600.0;

/// « Extrait »'s timeline: one peak (0..1) per bucket, and the file's duration.
#[derive(Debug, Clone, PartialEq)]
pub struct ShareWaveform {
    pub peaks: Vec<f32>,
    pub duration: f64,
}

/// The running counters of one tag, so a call can book what it spent.
#[derive(Debug, Clone, Copy, Default)]
struct Totals {
    requests: u64,
    bytes_in: u64,
    bytes_out: u64,
}

fn totals(api: &Api) -> Totals {
    api.stats()
        .into_iter()
        .find(|row| row.tag == TAG_ACTIONS)
        .map(|row| Totals {
            requests: row.requests,
            bytes_in: row.bytes_in,
            bytes_out: row.bytes_out,
        })
        .unwrap_or_default()
}

impl Core {
    /// The menu of `row`, exactly `lib/trackmenu.js#buildTrackMenu` (or the
    /// episode builder). No request; the first one reads the kept hearts back.
    pub fn track_menu(&self, row: &Row, ctx: &MenuContext) -> Vec<MenuEntry> {
        // « Retirer des favoris » or « Ajouter » follows the hearts' truth, not
        // the flag the row had when its list was read: a title liked from the
        // player offered « Ajouter aux favoris » in the list behind it. The same
        // for « Je n'aime pas », which no list's body says (`stores.js#disliked`).
        let mut row = row.clone();
        row.liked = self.track_liked(&[row.key.as_str()]).unwrap_or(row.liked);
        row.disliked = self.track_disliked(&row.key).unwrap_or(row.disliked);
        menu::build(&row, ctx)
    }

    /// The last playlist a title was added to, for the one-tap shortcut.
    ///
    /// Checked against the playlist copy when that copy is newer than the add
    /// (`trackmenu.js`: the shortcut shows only while `playlists` still holds
    /// the list and it is `editable`): a list since deleted offers nothing, and
    /// a list now read-only is no target. Disk only, no request.
    pub fn last_playlist(&self) -> Option<LastPlaylist> {
        let mut last = store::read_last_playlist(self)?;
        let newer = store::playlists_written_ns(self)
            .is_some_and(|written| written > store::last_playlist_at(self));
        if newer && let Some(choices) = self.cached_menu_playlists() {
            let entry = choices.into_iter().find(|choice| choice.id == last.id)?;
            last.editable = entry.editable;
            last.title = entry.title;
        }
        Some(last)
    }

    /// Who is asking: the admin flag from the restored session, and the last
    /// playlist used. **No request** — `/api/me` was read at `restore`.
    pub fn actor(&self) -> Actor {
        Actor {
            admin: self.me().is_some_and(|me| me.user.admin),
            last_playlist: self.last_playlist(),
        }
    }

    /// The playlist list this device last saw — disk only, **0 requests**. `None`
    /// the first time, which is the one moment the picker shows a skeleton.
    pub fn cached_menu_playlists(&self) -> Option<Vec<PlaylistChoice>> {
        if let Some(list) = self.kept_playlist_list() {
            return Some(self.choices(list.playlists.clone()));
        }
        let body = store::read_playlists(self)?;
        let list: nz_model::PlaylistList = nz_model::decode::from_str(&body).ok()?;
        Some(self.choices(list.playlists))
    }

    /// `PlaylistPicker.svelte#loadList` → `userPlaylists(false)`: the list this
    /// process holds, **0 requests** — the SPA's picker reads its store, kept
    /// current by the writes' refresh and the focus refresh — or ONE
    /// `GET /api/me/playlists` the first time and after a write
    /// (`library/life.rs`), kept for the next opening and for a bad link.
    pub async fn menu_playlists(&self) -> Result<Vec<PlaylistChoice>, CoreError> {
        let list = self.playlist_list_now().await?;
        Ok(self.choices(list.playlists.clone()))
    }

    /// `PlaylistPicker.svelte#loadHolding`: the ids of the writable playlists that
    /// already hold `key`, ONE request per opening of the picker. Only a mark
    /// (the yellow box): a failure — offline, a server without the route — is
    /// the caller's to ignore, every box stays usable.
    pub async fn playlists_holding(&self, key: &str) -> Result<Vec<String>, CoreError> {
        self.spend(|api| async move { wire::playlists_holding(&api, reference_of(key)).await })
            .await
    }

    /// `POST /api/favorite` — star or unstar one title. **The rows flip before the
    /// request**, and flip back if the server refuses.
    pub async fn set_track_favorite(&self, key: &str, on: bool) -> Result<(), CoreError> {
        // The process's starred set flips with the rows, and is ANNOUNCED even
        // when no open list holds the title: the player's heart, a row of a
        // list read before, the menu — every heart reads the set, and the
        // title playing is in no `ListHandle` (it stayed « non aimé »).
        let session = self.session_mark();
        let was = self.track_liked(&[key]);
        self.mark_liked(key, on);
        self.announce(vec![key.to_owned()]);
        let result = self
            .patch_and_write(
                Flag::Favorite,
                key,
                |row| row.liked = on,
                |row| row.liked = !on,
                |api| async move { wire::favorite(&api, reference_of(key), on).await },
            )
            .await;
        // A refusal puts the set back — unless a newer tap already moved it, or
        // the set is another person's by now.
        if result.is_err() && self.still(&session).is_ok() && self.track_liked(&[key]) == Some(on) {
            self.mark_liked(key, was.unwrap_or(!on));
            self.announce(vec![key.to_owned()]);
        }
        result
    }

    /// `POST /api/dislike` — the title leaves the Flow, the radios and the mixes.
    /// Optimistic, with the same rollback.
    ///
    /// `Some` names the artist whose third title this is, not muted yet: the
    /// toast then offers « Ne plus le recommander » (`POST /api/discover/mute`).
    pub async fn set_track_dislike(
        &self,
        key: &str,
        on: bool,
    ) -> Result<Option<ArtistHint>, CoreError> {
        // The title's thumb is one, whatever list it was tapped in.
        let session = self.session_mark();
        let was = self.track_disliked(key);
        self.mark_disliked(key, on);
        let result = self
            .patch_and_write(
                Flag::Dislike,
                key,
                |row| row.disliked = on,
                |row| row.disliked = !on,
                |api| async move { wire::dislike(&api, reference_of(key), on).await },
            )
            .await;
        if result.is_err() && self.still(&session).is_ok() && self.track_disliked(key) == Some(on) {
            self.mark_disliked(key, was.unwrap_or(!on));
        }
        result
    }

    /// `POST /api/playlist/<id>/tracks` — append `keys` (one request) and remember
    /// the playlist for the one-tap shortcut.
    pub async fn add_to_playlist(
        &self,
        playlist_id: &str,
        title: &str,
        keys: &[String],
    ) -> Result<u32, CoreError> {
        if keys.is_empty() {
            return Ok(0);
        }
        let added = self
            .spend(|api| {
                let keys = keys.to_vec();
                async move { wire::add_to_playlist(&api, playlist_id, &keys).await }
            })
            .await;
        let added = match added {
            Ok(added) => added,
            Err(cause) => {
                // `addTrackToPlaylist`: a conflict reloads the list too.
                if matches!(cause, CoreError::Conflict { .. }) {
                    self.invalidate_playlists();
                }
                // The list is gone (404) or no longer writable (403): its
                // shortcut must not offer the same refusal on every title.
                if matches!(
                    cause,
                    CoreError::Server {
                        status: 403 | 404,
                        ..
                    }
                ) && store::read_last_playlist(self).is_some_and(|last| last.id == playlist_id)
                {
                    store::forget_last_playlist(self);
                }
                return Err(cause);
            }
        };
        store::write_last_playlist(self, playlist_id, title, true);
        // The lists show track counts: refresh them (debounced).
        self.invalidate_playlists();
        Ok(added)
    }

    /// `POST /api/playlists` — create one with `keys` already in it, and remember
    /// it as the last playlist used (the SPA's `postNewPlaylist`).
    pub async fn create_playlist(
        &self,
        title: &str,
        keys: &[String],
    ) -> Result<PlaylistChoice, CoreError> {
        let created = self
            .spend(|api| {
                let keys = keys.to_vec();
                async move { wire::create_playlist(&api, title, &keys).await }
            })
            .await?;
        // `postNewPlaylist`: `if (list.length) lastPlaylist.set(…)` — an empty
        // playlist is no target the next title's menu offers in one tap.
        if !keys.is_empty() {
            store::write_last_playlist(self, created.id.as_str(), title, true);
        }
        // `postNewPlaylist` → `invalidatePlaylists()`: every list learns it.
        self.invalidate_playlists();
        Ok(self.choice(created))
    }

    /// `GET /api/replace/candidates/<id>` — ONE request. An empty `query` is the
    /// server's own (`"<artist> <title>"`).
    pub async fn replace_candidates(
        &self,
        key: &str,
        query: &str,
        fallbacks: bool,
    ) -> Result<ReplaceAnswer, CoreError> {
        let answer = self
            .spend(|api| {
                let reference = reference_of(key).to_owned();
                let query = query.to_owned();
                async move { wire::replace_candidates(&api, &reference, &query, fallbacks).await }
            })
            .await?;
        let candidates: Vec<ReplaceCandidate> = answer
            .candidates
            .iter()
            .filter_map(wire::candidate)
            .collect();
        Ok(ReplaceAnswer {
            query: answer.query,
            candidates,
            fallback_auto: answer.fallback_auto.or_else(|| {
                answer
                    .youtube_auto
                    .filter(|auto| *auto)
                    .map(|_| "youtube".to_owned())
            }),
        })
    }

    /// `GET /api/replace/candidates/<id>?best=<n>` — ONE request: only the
    /// stand-ins safe enough for a one-click swap (same song, artist, version,
    /// about the same length), best first. What « Indisponibles » shows inline
    /// on a wide screen; the caller bounds how many rows ask at once
    /// (`UnavailableList.svelte`: the rows on screen, two at a time).
    pub async fn best_replacements(
        &self,
        key: &str,
        n: u32,
    ) -> Result<Vec<ReplaceCandidate>, CoreError> {
        let answer = self
            .spend(|api| {
                let reference = reference_of(key).to_owned();
                async move { wire::best_replacements(&api, &reference, n).await }
            })
            .await?;
        Ok(answer
            .candidates
            .iter()
            .filter_map(wire::candidate)
            .collect())
    }

    /// `DELETE /api/track/<id>` — « Supprimer ce titre » of the replacement
    /// sheet. ONE request. The server verified the title gone from both
    /// sources before answering (a `409` otherwise), so a success IS the
    /// removal; its job (followed with [`Core::replace_status`]) only takes it
    /// out of the playlists and favourites.
    pub async fn delete_track(&self, key: &str) -> Result<MutationReport, CoreError> {
        let reference = reference_of(key).to_owned();
        let job = self
            .spend(|api| async move { wire::delete_track(&api, &reference).await })
            .await?;
        self.settle_unavailable(key);
        // `ReplaceSheet.svelte#removeTrack`: the title left the playlists that
        // held it, and the favourites.
        self.invalidate_playlists();
        self.reload_hearts().await;
        Ok(match job {
            Some(job) => MutationReport::started(job),
            None => MutationReport {
                ok: true,
                ..MutationReport::default()
            },
        })
    }

    /// `POST /api/replace` — swap `key` for `candidate` everywhere. ONE request;
    /// the rewrite itself is the server's job (`MutationReport` carries its
    /// handle).
    pub async fn replace(&self, key: &str, candidate: &str) -> Result<MutationReport, CoreError> {
        let from = reference_of(key).to_owned();
        let to = candidate.to_owned();
        let job = self
            .spend(|api| async move { wire::replace(&api, &from, &to).await })
            .await?;
        self.settle_unavailable(key);
        // `replace.js#applyReplacement` refreshes the lists once accepted, and
        // the hearts (the stand-in takes the dead title's place in them).
        self.invalidate_playlists();
        self.reload_hearts().await;
        Ok(MutationReport::started(job))
    }

    /// `stores.js#clearUnavailable`: the dead title was replaced or deleted.
    fn settle_unavailable(&self, key: &str) {
        let cleared =
            self.lists().clear_unavailable(key) + self.lists().clear_unavailable(reference_of(key));
        if cleared > 0 {
            self.announce(vec![key.to_owned()]);
        }
    }

    /// `loadFavorites(true)` after a replacement or a deletion was accepted:
    /// ONE `GET /api/me/favorite-ids`, right after the write and before the
    /// list's debounced refresh — the SPA's order (`replace.js#applyReplacement`,
    /// `ReplaceSheet.svelte#removeTrack`). The write already landed: a failure
    /// here is the web's `catch {}`, the hearts keep what they showed.
    pub(crate) async fn reload_hearts(&self) {
        if let Err(cause) = self.favorite_ids().await {
            tracing::debug!(?cause, "hearts not re-read");
        }
    }

    /// `GET /api/replace/status/<job>` — how the rewrite is going.
    pub async fn replace_status(&self, job: &str) -> Result<MutationReport, CoreError> {
        let answer = self
            .spend(|api| {
                let job = job.to_owned();
                async move { wire::replace_status(&api, &job).await }
            })
            .await?;
        let report = report_of(&answer);
        // `UnavailableList.svelte`: `for (const id of deleted) clearUnavailable(id)`.
        for key in &report.deleted {
            self.settle_unavailable(key);
        }
        // `replace.js#watchJob` / `UnavailableList.svelte`: once the job is
        // over and did something, the playlists hold their new rows.
        if !report.running && report.ok {
            self.invalidate_playlists();
        }
        Ok(report)
    }

    /// `POST /api/tracks/delete` — the bulk deletion of titles gone from both
    /// sources (at most 200 per request; the server re-checks each).
    pub async fn delete_tracks(&self, keys: &[String]) -> Result<MutationReport, CoreError> {
        if keys.is_empty() {
            return Ok(MutationReport::default());
        }
        let answer = self
            .spend(|api| {
                let keys = keys.to_vec();
                async move { wire::delete_tracks(&api, &keys).await }
            })
            .await?;
        let job = answer
            .get("job")
            .and_then(serde_json::Value::as_str)
            .ok_or_else(|| CoreError::Invalid {
                detail: "le serveur n'a pas rendu de travaux".to_owned(),
            })?
            .to_owned();
        let mut report = MutationReport::started(job);
        report.total = answer
            .get("total")
            .and_then(serde_json::Value::as_u64)
            .unwrap_or(keys.len() as u64) as u32;
        Ok(report)
    }

    /// `GET /api/replace/status/<job>` — the bulk deletion's progress and causes.
    pub async fn delete_status(&self, job: &str) -> Result<MutationReport, CoreError> {
        self.replace_status(job).await
    }

    /// `DELETE /api/local/<id>` — one of your own uploads, row and file.
    ///
    /// One request per key, and **each failure keeps its own cause**: a bulk of
    /// five uploads where one belongs to somebody else says so for that one and
    /// removes the other four (rule 2: never just a count).
    pub async fn delete_uploads(&self, keys: &[String]) -> Result<MutationReport, CoreError> {
        let mut report = MutationReport {
            ok: true,
            ..MutationReport::default()
        };
        for key in keys {
            let id = reference_of(key).to_owned();
            let outcome = self
                .spend(|api| async move { wire::delete_upload(&api, &id).await })
                .await;
            match outcome {
                Ok(()) => report.deleted.push(key.clone()),
                Err(cause) => {
                    report.ok = false;
                    report.kept.push(Kept {
                        id: key.clone(),
                        reason: cause.kind().to_owned(),
                    });
                }
            }
        }
        Ok(report)
    }

    /// The address to share for `(kind, id)`:
    ///
    /// - `playlist`: the public read-only page, minted on the first ask and
    ///   reused afterwards (the server's one-link-per-playlist rule);
    /// - `track`: the public page of ONE track (a player and a rich preview),
    ///   minted on the first ask from the title's row and reused afterwards;
    /// - `episode`: `GET /api/share/file/<id>` on this server — the archived
    ///   file, since a podcast episode is not a `Track` row and the public page
    ///   names a track only.
    pub async fn share_link(&self, kind: &str, id: &str) -> Result<String, CoreError> {
        let origin = self.origin().ok_or_else(|| CoreError::Invalid {
            detail: "Aucun serveur n'est configuré".to_owned(),
        })?;
        let origin = origin.as_str().to_owned();
        let kind = kind.trim().to_ascii_lowercase();
        if kind == "playlist" {
            let link = self
                .spend(|api| {
                    let id = id.to_owned();
                    async move { wire::playlist_share_link(&api, &id).await }
                })
                .await?;
            return Ok(absolute(&origin, &link));
        }
        if kind == "track" {
            let reference = reference_of(id).to_owned();
            let link = self
                .spend(|api| {
                    let reference = reference.clone();
                    async move { wire::track_share_link(&api, &reference).await }
                })
                .await?;
            return Ok(absolute(&origin, &link));
        }
        // A podcast episode: the file route, named by what the server resolves.
        Ok(format!(
            "{}/api/share/file/{}",
            origin.trim_end_matches('/'),
            wire::seg(reference_of(id))
        ))
    }

    /// `GET /api/track-shares` — « Liens partagés »: every live link this
    /// account holds, newest first, each made whole against the server's origin.
    pub async fn shared_links(&self) -> Result<Vec<SharedLink>, CoreError> {
        let origin = self.origin().ok_or_else(|| CoreError::Invalid {
            detail: "Aucun serveur n'est configuré".to_owned(),
        })?;
        let origin = origin.as_str().to_owned();
        let answer = self
            .spend(|api| async move { Ok(api.track_shares().await?) })
            .await?;
        Ok(answer
            .links
            .into_iter()
            .map(|entry| shares::row(&origin, entry))
            .collect())
    }

    /// `DELETE /api/track-shares/<id>` — « Révoquer »: the public page stops
    /// answering at once (the server stamps `revoked`).
    pub async fn revoke_shared_link(&self, id: &str) -> Result<(), CoreError> {
        let id = id.trim().to_owned();
        if id.is_empty() {
            return Err(CoreError::Invalid {
                detail: "lien inconnu".to_owned(),
            });
        }
        self.spend(|api| async move { Ok(api.revoke_track_share(&id).await?) })
            .await
    }

    /// The share sheet's « Révoquer » (`ShareSheet.svelte#revokeLink`): ONE
    /// `DELETE /api/track/<id>/share`, the SPA's own route — every live link of
    /// the title, named by the title and not by a link id.
    pub async fn revoke_track_share(&self, key: &str) -> Result<(), CoreError> {
        let reference = reference_of(key).trim().to_owned();
        if reference.is_empty() {
            return Err(CoreError::Invalid {
                detail: "titre inconnu".to_owned(),
            });
        }
        self.spend(|api| async move { Ok(api.revoke_track_shares_of(&reference).await?) })
            .await
    }

    /// The share sheet's « Lien » tab (`ShareSheet.svelte#loadLink`): the title's
    /// live public link, or `None` — ONE `GET`, nothing minted.
    pub async fn track_share(&self, key: &str) -> Result<Option<TrackShareView>, CoreError> {
        let origin = self.share_origin()?;
        let reference = reference_of(key).to_owned();
        let answer = self
            .spend(|api| async move { Ok(api.track_share(&reference).await?) })
            .await?;
        Ok(answer.link.and_then(|link| shares::view(&origin, link)))
    }

    /// « Partager le lien » with no link yet (`ShareSheet.svelte#createLink`):
    /// ONE `POST` mints it (the server hands back the live one if it exists).
    pub async fn create_track_share(&self, key: &str) -> Result<TrackShareView, CoreError> {
        let origin = self.share_origin()?;
        let reference = reference_of(key).to_owned();
        let answer = self
            .spend(|api| async move { Ok(api.create_track_share(&reference).await?) })
            .await?;
        answer
            .link
            .and_then(|link| shares::view(&origin, link))
            .ok_or_else(|| CoreError::Invalid {
                detail: "le serveur n'a pas rendu de lien de partage".to_owned(),
            })
    }

    /// « Fichier complet » (`ShareSheet.svelte#download`/`#share`): `GET
    /// /api/share/file/<id>?fmt=` into `destination`. On the device it rides the
    /// `Bulk` lane — a file to save or send yields to what plays (rule 1), and a
    /// `User` download would hold back every preload for its whole body
    /// (`Gates::acquire`: Prefetch and Bulk wait for `user == 0`). To the SERVER
    /// it is what the person asked for: no `X-NS-Background`, like the SPA's
    /// `<a download>` ([`nz_api::Api::download_asked_to`]; the header would hold
    /// one of the server's background slots for the whole file).
    /// `fmt` is `None` for the archive as it is (FLAC, or a podcast's MP3), or
    /// one of the server's formats. Answers the bytes written.
    pub async fn download_share_file(
        &self,
        key: &str,
        fmt: Option<&str>,
        destination: std::path::PathBuf,
    ) -> Result<u64, CoreError> {
        let fmt = fmt.map(str::trim).filter(|fmt| !fmt.is_empty());
        if let Some(fmt) = fmt
            && !SHARE_FORMATS.contains(&fmt)
        {
            return Err(CoreError::Invalid {
                detail: format!("format inconnu : {fmt}"),
            });
        }
        if let Some(parent) = destination.parent() {
            std::fs::create_dir_all(parent).map_err(|error| CoreError::Internal {
                detail: format!("{} : {error}", parent.display()),
            })?;
        }
        let mut path = format!("/share/file/{}", wire::seg(reference_of(key)));
        if let Some(fmt) = fmt {
            path.push_str("?fmt=");
            path.push_str(fmt);
        }
        let cancel = std::sync::atomic::AtomicBool::new(false);
        self.spend(|api| async move {
            let report = api
                .download_asked_to(
                    nz_api::Lane::Bulk,
                    &path,
                    &destination,
                    |_done, _total| {},
                    &cancel,
                )
                .await?;
            Ok(report.bytes)
        })
        .await
    }

    /// « Extrait »'s timeline (`ShareSheet.svelte#loadWave`): `GET
    /// /api/share/waveform/<id>` — the peaks (0..1) and the duration. Asked
    /// only when the person opens the tab (it costs the server a decode).
    pub async fn share_waveform(&self, key: &str) -> Result<ShareWaveform, CoreError> {
        let reference = reference_of(key).to_owned();
        let answer = self
            .spend(|api| async move { Ok(api.waveform(&reference).await?) })
            .await?;
        let peaks = answer
            .get("peaks")
            .and_then(|peaks| peaks.as_array())
            .map(|peaks| {
                peaks
                    .iter()
                    .map(|peak| peak.as_f64().unwrap_or(0.0).clamp(0.0, 1.0) as f32)
                    .collect()
            })
            .unwrap_or_default();
        let duration = answer
            .get("duration")
            .and_then(|duration| duration.as_f64())
            .filter(|duration| duration.is_finite() && *duration > 0.0)
            .unwrap_or(0.0);
        Ok(ShareWaveform { peaks, duration })
    }

    /// « Extrait » (`ShareSheet.svelte#shareClipUrl`): `GET
    /// /api/share/clip/<id>?start=&end=&fmt=` into `destination`. Saved or sent,
    /// it rides the `Bulk` lane on the device (rule 1) without telling the
    /// server it is background work (the SPA's `<a download>`, as
    /// [`Core::download_share_file`]). `preview` (`User` lane) is the old
    /// sheet's cut-to-hear, kept for an older app: the sheet now hears the
    /// title through [`Core::open_audition`], as the web does. The range is checked here as the
    /// server checks it (`0 ≤ start < end`, at most [`CLIP_MAX_SECONDS`]): a
    /// refused range sends nothing.
    pub async fn download_share_clip(
        &self,
        key: &str,
        start: f64,
        end: f64,
        fmt: &str,
        destination: std::path::PathBuf,
        preview: bool,
    ) -> Result<u64, CoreError> {
        let fmt = fmt.trim();
        if !SHARE_FORMATS.contains(&fmt) {
            return Err(CoreError::Invalid {
                detail: format!("format inconnu : {fmt}"),
            });
        }
        if !(start.is_finite() && end.is_finite())
            || start < 0.0
            || end <= start
            || end - start > CLIP_MAX_SECONDS
        {
            return Err(CoreError::Invalid {
                detail: "extrait hors limites".to_owned(),
            });
        }
        if let Some(parent) = destination.parent() {
            std::fs::create_dir_all(parent).map_err(|error| CoreError::Internal {
                detail: format!("{} : {error}", parent.display()),
            })?;
        }
        let path = format!(
            "/share/clip/{}?start={start:.3}&end={end:.3}&fmt={fmt}",
            wire::seg(reference_of(key))
        );
        let cancel = std::sync::atomic::AtomicBool::new(false);
        self.spend(|api| async move {
            // Neither says « background » to the server: the SPA's
            // `<a download>` sends no header.
            let lane = if preview {
                nz_api::Lane::User
            } else {
                nz_api::Lane::Bulk
            };
            let report = api
                .download_asked_to(lane, &path, &destination, |_done, _total| {}, &cancel)
                .await?;
            Ok(report.bytes)
        })
        .await
    }

    /// « Pré-écoute » (`ShareSheet.svelte#ensurePreview`) and the replacement
    /// sheet's « Écouter » (`replace.js#togglePreview`): the title streamed
    /// for the sheet's own decoder — `GET /api/stream/<id>[?q=]` from the
    /// top, re-asked from a byte only for a seek far from what arrived
    /// ([`Audition`]). `quality` is the `q=` value the web sends (`None`: the
    /// archive as it is — the share sheet always, the replacement sheet at
    /// the web's default FLAC). `scratch` holds what arrived for the life of
    /// the sheet.
    pub async fn open_audition(
        &self,
        key: &str,
        quality: Option<&str>,
        scratch: std::path::PathBuf,
    ) -> Result<Audition, CoreError> {
        let api = self.api()?.with_tag(TAG_ACTIONS);
        let quality = quality.map(str::trim).filter(|q| !q.is_empty());
        Audition::open(api, reference_of(key), quality, scratch).await
    }

    /// The loudness the share sheet's preview is normalized by
    /// (`ShareSheet.svelte#ensurePreviewGain`): the title's gain, learned
    /// once per process — ONE `POST /api/gains {ids:[id]}` the first time
    /// (`gaincache.js#primeGains`), 0 after; a `null` answer is an answer
    /// and is kept too. The caller asks only when normalization is on and
    /// the row carries no gain (the web's two guards). A failure is the
    /// web's `catch {}`: not normalized this time, asked again next time.
    pub async fn preview_gain(&self, key: &str) -> Result<Option<f64>, CoreError> {
        let reference = reference_of(key).to_owned();
        let memo_key = format!(
            "{}|{}|{reference}",
            self.origin()
                .map(|o| o.as_str().to_owned())
                .unwrap_or_default(),
            self.me().map(|me| me.user.name.clone()).unwrap_or_default()
        );
        if let Some(known) = known_gains()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&memo_key)
        {
            return Ok(*known);
        }
        let asked = reference.clone();
        let answer = self
            .spend(|api| async move { Ok(api.track_gains([asked]).await?) })
            .await?;
        let gain = answer.gains.get(&reference).copied().flatten();
        let mut memo = known_gains().lock().unwrap_or_else(|e| e.into_inner());
        if memo.len() >= KNOWN_GAINS_MAX {
            memo.clear();
        }
        memo.insert(memo_key, gain);
        Ok(gain)
    }

    /// « Importer mon fichier » in the replacement sheet
    /// (`ReplaceSheet.svelte#onFile`): the file the person picked goes up
    /// (`POST /api/upload`, one file, no `X-NS-Background` — `api.upload`
    /// sends none), and the row the server imported stands in for `key`
    /// (`replaceWith(r.imported[0])`: [`Core::replace`] by that row's uuid,
    /// its refreshes, its job). `path` is a file on this device (the picker's
    /// `content://` copied first). A file the server set aside (a format it
    /// does not read, the quota) replaces nothing and says so.
    pub async fn replace_with_upload(
        &self,
        key: &str,
        path: &str,
        name: &str,
    ) -> Result<UploadReplacement, CoreError> {
        let file = std::path::PathBuf::from(path);
        let name = name.to_owned();
        let body = self
            .spend(|api| async move { Ok(api.upload_file_asked(&file, &name).await?) })
            .await?;
        let added = wire::imported(&body).ok_or_else(|| CoreError::Invalid {
            detail: "Fichier refusé (format non géré ou quota atteint)".to_owned(),
        })?;
        let report = self.replace(key, &added.id).await?;
        Ok(UploadReplacement {
            title: added.title,
            report,
        })
    }

    fn share_origin(&self) -> Result<String, CoreError> {
        self.origin()
            .map(|origin| origin.as_str().to_owned())
            .ok_or_else(|| CoreError::Invalid {
                detail: "Aucun serveur n'est configuré".to_owned(),
            })
    }

    /// The per-account playlist list, as choices, with the last one marked.
    fn choices(&self, playlists: Vec<nz_model::Playlist>) -> Vec<PlaylistChoice> {
        let last = store::read_last_playlist(self).map(|last| last.id);
        playlists
            .into_iter()
            .map(|playlist| {
                let recent = last.as_deref().is_some_and(|id| id == playlist.id.as_str());
                let mut choice = self.choice(playlist);
                choice.recent = recent;
                choice
            })
            .collect()
    }

    fn choice(&self, playlist: nz_model::Playlist) -> PlaylistChoice {
        PlaylistChoice {
            id: playlist.id.as_str().to_owned(),
            title: playlist.title,
            cover: playlist.cover,
            nb_tracks: playlist.nb_tracks,
            editable: playlist.editable,
            role: playlist.role,
            owner: playlist.owner,
            recent: false,
            version: playlist.version,
        }
    }

    /// Runs one request on the `User` lane under [`TAG_ACTIONS`], and books what it
    /// spent in the core's own meter (rule 3's "counted, not timed").
    async fn spend<T, F, Fut>(&self, run: F) -> Result<T, CoreError>
    where
        F: FnOnce(Api) -> Fut,
        Fut: std::future::Future<Output = Result<T, CoreError>>,
    {
        let session = self.session_mark();
        let api = self.api()?.with_tag(TAG_ACTIONS);
        let before = totals(&api);
        let answer = run(api.clone()).await;
        let after = totals(&api);
        let requests = after.requests.saturating_sub(before.requests);
        if requests > 0 {
            // `Meter::record` counts ONE request and its bytes: the whole run's
            // bytes go with the first, the remaining N−1 are zeros.
            self.meter().record(
                TAG_ACTIONS,
                after.bytes_in.saturating_sub(before.bytes_in),
                after.bytes_out.saturating_sub(before.bytes_out),
            );
            for _ in 1..requests {
                self.meter().record(TAG_ACTIONS, 0, 0);
            }
        }
        // Heard after the person left: nothing of it is kept for the next one.
        // An expiry (a 401) says so itself.
        if answer.is_ok() {
            self.still(&session)?;
        }
        answer
    }

    /// The optimistic write every mutating entry of this area uses: patch every
    /// open list row NOW, tell the surfaces, send the request, and patch back with
    /// the reason when it is refused.
    ///
    /// A tap superseded by a newer one sends nothing and answers `T::default()`.
    async fn patch_and_write<T, P, R, F, Fut>(
        &self,
        flag: Flag,
        key: &str,
        patch: P,
        rollback: R,
        write: F,
    ) -> Result<T, CoreError>
    where
        T: Default,
        P: Fn(&mut Row),
        R: Fn(&mut Row),
        F: FnOnce(Api) -> Fut,
        Fut: std::future::Future<Output = Result<T, CoreError>>,
    {
        // The number is taken before anything awaits: the lane's order is the
        // order of the taps (`lanes.rs`). So is the session.
        let ticket = self.write_lanes().ticket(flag, key);
        let session = self.session_mark();
        let patched = self.lists().update_rows(key, patch);
        if patched > 0 {
            self.announce(vec![key.to_owned()]);
        }
        let gate = ticket.gate();
        let _turn = gate.lock().await;
        if !ticket.is_latest() {
            // A newer tap on this heart is queued behind: it carries what the
            // person wants, so this one is not sent at all.
            return Ok(T::default());
        }
        self.still(&session)?;
        match self.spend(write).await {
            Ok(answer) => Ok(answer),
            Err(cause) => {
                // Only the latest tap owns the row: an older refusal must not
                // undo what a newer tap drew.
                if patched > 0 && ticket.is_latest() && self.still(&session).is_ok() {
                    self.lists().update_rows(key, rollback);
                    self.announce(vec![key.to_owned()]);
                }
                Err(cause)
            }
        }
    }

    /// Tells the subscribed surfaces which rows changed (MB10's listener; a screen
    /// re-windows its handle on the version).
    pub(crate) fn announce(&self, keys: Vec<String>) {
        let version = ROWS_VERSION.fetch_add(1, Ordering::SeqCst) + 1;
        let sinks = action_sinks();
        for sink in sinks {
            sink.on_rows_changed(keys.clone(), version);
        }
    }
}

/// `origin` + a server path, without a doubled slash.
fn absolute(origin: &str, path: &str) -> String {
    if path.starts_with("http://") || path.starts_with("https://") {
        return path.to_owned();
    }
    format!(
        "{}/{}",
        origin.trim_end_matches('/'),
        path.trim_start_matches('/')
    )
}

/// The status body, as the report a screen reads. The server's job dict carries
/// the counters, the lists and the cause of a whole-job failure.
fn report_of(answer: &serde_json::Value) -> MutationReport {
    let flag = |name: &str| answer.get(name).and_then(serde_json::Value::as_bool);
    let number = |name: &str| {
        answer
            .get(name)
            .and_then(serde_json::Value::as_u64)
            .unwrap_or(0) as u32
    };
    let strings = |name: &str| {
        answer
            .get(name)
            .and_then(serde_json::Value::as_array)
            .map(|list| {
                list.iter()
                    .filter_map(|value| value.as_str().map(str::to_owned))
                    .collect()
            })
            .unwrap_or_default()
    };
    let kept = answer
        .get("kept")
        .and_then(serde_json::Value::as_array)
        .map(|list| {
            list.iter()
                .map(|entry| Kept {
                    id: entry
                        .get("id")
                        .and_then(serde_json::Value::as_str)
                        .unwrap_or_default()
                        .to_owned(),
                    reason: entry
                        .get("reason")
                        .and_then(serde_json::Value::as_str)
                        .unwrap_or_default()
                        .to_owned(),
                })
                .collect()
        })
        .unwrap_or_default();
    MutationReport {
        job: answer
            .get("job")
            .and_then(serde_json::Value::as_str)
            .map(str::to_owned),
        running: flag("running").unwrap_or(false),
        ok: flag("ok").unwrap_or(false),
        playlists: number("playlists"),
        favorites: number("favorites"),
        deleted: strings("deleted"),
        kept,
        missing: strings("missing"),
        done: number("done"),
        total: number("total"),
        error: answer
            .get("error")
            .and_then(serde_json::Value::as_str)
            .filter(|error| !error.is_empty())
            .map(str::to_owned),
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;

    use super::*;
    use crate::core::NetworkState;

    fn rows() -> Vec<Row> {
        vec![Row::test_row(0, "Ouverture"), Row::test_row(1, "Suite")]
    }

    static SINK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    /// The acceptance's first line: a like is on every open list BEFORE the
    /// request is answered, one POST leaves, and the version a screen re-windows
    /// on moved.
    #[tokio::test]
    async fn a_like_flips_every_open_list_before_the_request() {
        let (server, _dir, core) = testing::configured().await;
        let registry = core.lists();
        let favourites = registry.open(rows());
        let queue = registry.open(rows());
        let before = favourites.version();
        let version_before = rows_version();
        // The sink is per PROCESS (the app has one shell): one test at a time
        // (together, they lost each other's sink 287 times out of 300).
        let _alone = SINK.lock().await;
        let listening = std::sync::Arc::new(CountingSink::default());
        subscribe(listening.clone());

        core.set_track_favorite("deezer:1", true)
            .await
            .expect("a star the server accepted");

        // One request, and only one.
        assert_eq!(server.routes(), ["POST /api/favorite"]);
        let body = server.last_body("/api/favorite").expect("a body");
        assert!(body.contains(r#""id":"1""#), "{body}");
        assert!(body.contains(r#""on":true"#), "{body}");
        // Every open list carries it, and its version moved.
        assert!(favourites.window(0, 2)[1].liked);
        assert!(queue.window(0, 2)[1].liked);
        assert!(favourites.version() > before);
        assert!(listening.keys().contains(&"deezer:1".to_owned()));
        assert!(
            rows_version() > version_before,
            "the counter a screen compares moved"
        );
        // Counted under this area's tag.
        let stats = core.stats();
        let actions = stats
            .iter()
            .find(|row| row.tag == TAG_ACTIONS)
            .expect("the actions tag");
        assert_eq!(actions.requests, 1);
    }

    /// A refusal puts the row back where it was and answers the cause — never a
    /// heart that stays lit on a failed write.
    #[tokio::test]
    async fn a_refused_like_rolls_back_and_keeps_its_cause() {
        let (server, _dir, core) = testing::configured().await;
        server.break_route("/api/favorite", 500);
        let registry = core.lists();
        let list = registry.open(rows());

        let cause = core
            .set_track_favorite("deezer:1", true)
            .await
            .expect_err("the server refused");
        assert!(matches!(cause, CoreError::Server { status: 500, .. }));
        assert!(!list.window(0, 2)[1].liked, "rolled back");
    }

    /// Three taps in a row on one heart (on, off, on): the writes go one at a
    /// time, the middle one — overtaken while it waited — is never sent, and the
    /// server ends where the screen ends. Before the lanes, three requests left
    /// at once and could land in any order on a mobile link.
    #[tokio::test]
    async fn rapid_taps_on_one_heart_reach_the_server_in_order_and_coalesce() {
        let (server, _dir, core) = testing::configured().await;
        let registry = core.lists();
        let list = registry.open(rows());

        let (first, second, third) = tokio::join!(
            core.set_track_favorite("deezer:1", true),
            core.set_track_favorite("deezer:1", false),
            core.set_track_favorite("deezer:1", true),
        );
        first.expect("the first tap went through");
        second.expect("the overtaken tap answers without a request");
        third.expect("the last tap went through");

        let bodies: Vec<String> = server
            .hits()
            .into_iter()
            .filter(|hit| hit.route() == "/api/favorite")
            .map(|hit| hit.body)
            .collect();
        assert_eq!(bodies.len(), 2, "the middle tap is coalesced: {bodies:?}");
        assert!(bodies[1].contains(r#""on":true"#), "{bodies:?}");
        assert!(list.window(0, 2)[1].liked, "the row shows the last tap");
        assert_eq!(core.write_lanes().len(), 0, "no lane left behind");
    }

    /// The heart of the title PLAYING is in no open list: the process's starred
    /// set flips anyway, and the change is announced, so the player and every
    /// row drawn before re-read it (the player's heart used to stay « non aimé »).
    #[tokio::test]
    async fn a_like_outside_every_open_list_still_flips_the_set_and_is_announced() {
        let _alone = SINK.lock().await;
        let (_server, _dir, core) = testing::configured().await;
        let listening = std::sync::Arc::new(CountingSink::default());
        subscribe(listening.clone());
        assert!(!core.is_track_liked(&["deezer:42"]));

        core.set_track_favorite("deezer:42", true)
            .await
            .expect("a star the server accepted");
        assert!(core.is_track_liked(&["deezer:42"]));
        // The prefix-less form and the old Deezer number name the same title.
        assert!(core.is_track_liked(&["42"]));
        assert!(listening.keys().contains(&"deezer:42".to_owned()));

        core.set_track_favorite("deezer:42", false)
            .await
            .expect("unstarred");
        assert!(!core.is_track_liked(&["deezer:42"]));
    }

    /// One tap on a device with no copy of the ids does not make the set
    /// "known": every other row keeps its own flag (`None` here).
    #[tokio::test]
    async fn one_tap_without_a_copy_leaves_every_other_heart_to_its_row() {
        let (_server, _dir, core) = testing::configured().await;
        assert_eq!(core.track_liked(&["deezer:1"]), None);
        core.set_track_favorite("deezer:1", true)
            .await
            .expect("starred");
        assert_eq!(core.track_liked(&["deezer:1"]), Some(true));
        assert_eq!(core.track_liked(&["deezer:2"]), None, "still unknown");
    }

    /// The menu of a row read BEFORE its title was liked elsewhere offers
    /// « Retirer des favoris », not « Ajouter ».
    #[tokio::test]
    async fn the_menu_follows_a_heart_flipped_elsewhere() {
        let (_server, _dir, core) = testing::configured().await;
        let row = Row::test_row(1, "Ouverture");
        assert!(!row.liked);
        core.set_track_favorite(&row.key, true)
            .await
            .expect("starred");
        let entries = core.track_menu(&row, &MenuContext::own_list());
        let heart = entries
            .iter()
            .find_map(|entry| match entry {
                MenuEntry::Item(item) if matches!(item.action, MenuAction::Favorite { .. }) => {
                    Some(item)
                }
                _ => None,
            })
            .expect("the heart entry");
        assert!(
            matches!(heart.action, MenuAction::Favorite { on: false }),
            "{heart:?}"
        );
        assert_eq!(heart.icon, "heartFilled");
    }

    /// A write still in flight, or still waiting its turn, when the person signs
    /// out: it never leaves with the next person's cookie, and its answer touches
    /// nothing of theirs.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_write_never_lands_under_the_next_account() {
        // A real logout stops the process's one LAN node: not another test's.
        let _one = crate::lan::tests::only_one();
        let (server, _dir, core) = testing::configured().await;
        let core = Arc::new(core);
        let mut held = crate::core::gate::hold(&server.base(), "POST /api/favorite");
        let mut taps = Vec::new();
        for on in [true, false] {
            let core = Arc::clone(&core);
            let (tapped, started) = tokio::sync::oneshot::channel();
            taps.push(tokio::spawn(async move {
                let mut call = Box::pin(core.set_track_favorite("deezer:7", on));
                let first =
                    std::future::poll_fn(|cx| std::task::Poll::Ready(call.as_mut().poll(cx))).await;
                let _ = tapped.send(());
                match first {
                    std::task::Poll::Ready(answer) => answer,
                    std::task::Poll::Pending => call.await,
                }
            }));
            started.await.expect("tapped");
        }
        held.arrived().await;
        let mut adding = crate::core::gate::hold(
            &server.base(),
            "POST /api/playlist/11111111-1111-4111-8111-111111111111/tracks",
        );
        let added = tokio::spawn({
            let core = Arc::clone(&core);
            async move {
                let keys = ["deezer:7".to_owned()];
                core.add_to_playlist("11111111-1111-4111-8111-111111111111", "Route", &keys)
                    .await
            }
        });
        adding.arrived().await;

        let _ = core.logout().await;
        core.login("other", "Bench1").await.expect("another person");
        core.seed_liked(&["deezer:7".to_owned()], &[]);
        held.release();
        adding.release();
        for tap in taps {
            assert_eq!(tap.await.expect("no panic"), Err(CoreError::Session));
        }
        assert_eq!(added.await.expect("no panic"), Err(CoreError::Session));

        let hearts = server.routes();
        let hearts = hearts.iter().filter(|r| *r == "POST /api/favorite").count();
        assert_eq!(hearts, 1, "the tap that waited is not the next person's");
        assert!(core.is_track_liked(&["deezer:7"]), "their heart is theirs");
        assert!(core.last_playlist().is_none(), "and so is their shortcut");
    }

    /// A refusal puts the SET back as well as the rows.
    #[tokio::test]
    async fn a_refused_like_puts_the_set_back() {
        let (server, _dir, core) = testing::configured().await;
        server.break_route("/api/favorite", 500);
        core.set_track_favorite("deezer:7", true)
            .await
            .expect_err("the server refused");
        assert!(!core.is_track_liked(&["deezer:7"]), "rolled back");
    }

    /// `/me/favorite-ids` seeds the set; a logout forgets it (the next account's
    /// hearts are not this one's).
    #[tokio::test]
    async fn the_favorite_ids_seed_the_set_and_a_logout_forgets_it() {
        // A real logout stops the process's one LAN node: not another test's.
        let _one = crate::lan::tests::only_one();
        let (_server, _dir, core) = testing::configured().await;
        // What `favorite_ids()` does with the answer (its parse is
        // `library`'s own test): the set is REPLACED by the server's word.
        core.seed_liked(&["deezer:9".to_owned()], &[]);
        core.seed_liked(&["deezer:3".to_owned()], &[]);
        assert!(!core.is_track_liked(&["deezer:9"]), "replaced, not merged");
        assert_eq!(
            core.track_liked(&["deezer:5"]),
            Some(false),
            "the set is known"
        );
        assert!(core.is_track_liked(&["deezer:3"]));
        assert!(!core.is_track_liked(&["deezer:4"]));
        let _ = core.logout().await;
        assert!(!core.is_track_liked(&["deezer:3"]));
    }

    /// `lib/actions.js#toggleDislike`: the server's `artist_hint` reaches the
    /// surface, which offers « Ne plus le recommander »; an ordinary dislike and
    /// an undo carry none.
    #[tokio::test]
    async fn a_third_dislike_names_its_artist() {
        let (server, _dir, core) = testing::configured().await;
        let hint = core
            .set_track_dislike("deezer:3", true)
            .await
            .expect("disliked")
            .expect("the server named the artist");
        assert_eq!(
            (
                hint.provider.as_str(),
                hint.id.as_str(),
                hint.name.as_str(),
                hint.count
            ),
            ("deezer", "42", "Ascenseur", 3)
        );
        assert_eq!(
            core.set_track_dislike("deezer:1", true)
                .await
                .expect("disliked"),
            None
        );
        assert_eq!(
            core.set_track_dislike("deezer:3", false)
                .await
                .expect("undone"),
            None
        );
        assert_eq!(server.routes(), ["POST /api/dislike"; 3]);
    }

    /// A dislike made in one list shows in the title's menu everywhere else, and
    /// a refused one is put back.
    #[tokio::test]
    async fn a_dislike_reaches_every_menu_of_the_title() {
        let (server, _dir, core) = testing::configured().await;
        // The same title elsewhere: its body never says « Je n'aime pas ».
        let elsewhere = Row::test_row(1, "Suite");
        let offers = |core: &Core| {
            core.track_menu(&elsewhere, &MenuContext::own_list())
                .into_iter()
                .find_map(|entry| match entry {
                    MenuEntry::Item(MenuItem {
                        action: MenuAction::Dislike { on },
                        ..
                    }) => Some(on),
                    _ => None,
                })
                .expect("the menu has a thumb")
        };
        assert!(offers(&core), "« Je n'aime pas »");
        core.set_track_dislike("deezer:1", true)
            .await
            .expect("disliked");
        assert!(!offers(&core), "« Retirer de « Je n'aime pas » »");
        server.break_route("/api/dislike", 500);
        core.set_track_dislike("deezer:1", false)
            .await
            .expect_err("the server refused");
        assert!(!offers(&core), "still disliked");
    }

    /// The heart and the thumb are two flags: disliking a starred title leaves the
    /// star alone (the SPA keeps two stores, and so does this).
    #[tokio::test]
    async fn the_heart_and_the_thumb_are_independent() {
        let (server, _dir, core) = testing::configured().await;
        let registry = core.lists();
        let list = registry.open(rows());
        core.set_track_favorite("deezer:1", true)
            .await
            .expect("starred");
        core.set_track_dislike("deezer:1", true)
            .await
            .expect("disliked");
        let row = list.window(0, 2)[1].clone();
        assert!(row.liked && row.disliked);
        assert_eq!(server.routes(), ["POST /api/favorite", "POST /api/dislike"]);
    }

    /// A dead link answers `Offline` in zero sockets, and the row is put back:
    /// nothing was written, so nothing may stay lit.
    #[tokio::test]
    async fn a_dead_link_answers_offline_without_a_socket() {
        let (server, _dir, core) = testing::configured().await;
        let registry = core.lists();
        let list = registry.open(rows());
        core.set_network(NetworkState::None);
        let cause = core
            .set_track_favorite("deezer:1", true)
            .await
            .expect_err("no link");
        assert!(matches!(cause, CoreError::Offline));
        assert_eq!(server.accepted(), 0, "not one connection");
        assert_eq!(server.count(), 0, "not one request");
        assert!(!list.window(0, 2)[1].liked);
    }

    /// Opening the menu is free — the SPA's own measure — and it is free even on a
    /// dead link, because it asks nothing.
    #[tokio::test]
    async fn the_menu_costs_no_request_at_all() {
        let (server, _dir, core) = testing::configured().await;
        let row = Row::test_row(1, "Ouverture");
        let entries = core.track_menu(&row, &MenuContext::own_list());
        assert!(!entries.is_empty());
        core.set_network(NetworkState::None);
        let offline = core.track_menu(&row, &MenuContext::own_list());
        assert_eq!(entries, offline, "the same menu, with no link");
        assert_eq!(server.count(), 0);
        assert_eq!(server.accepted(), 0);
    }

    /// The picker: ONE request on a cold open, ZERO on the next one (the device's
    /// copy), and a read-only list is still offered (the SCREEN decides what it may
    /// write to; the SPA's shelf shows the list's role).
    #[tokio::test]
    async fn the_picker_asks_once_then_paints_from_the_device() {
        let (server, _dir, core) = testing::configured().await;
        assert!(core.cached_menu_playlists().is_none(), "nothing yet");
        let lists = core.menu_playlists().await.expect("the first answer");
        assert_eq!(server.routes(), ["GET /api/me/playlists"]);
        assert_eq!(lists.len(), 3);
        assert_eq!(lists[0].title, "Route du soir");
        assert!(lists[0].editable);
        assert_eq!(lists[2].role.as_deref(), Some("viewer"));

        // Counted bytes, not a feeling: the one request is the list's own body.
        let actions = core
            .stats()
            .into_iter()
            .find(|row| row.tag == crate::library::TAG_LIBRARY)
            .expect("the library tag: the picker reads the library's own list");
        assert_eq!(actions.requests, 1);
        assert_eq!(
            actions.bytes_in as usize,
            server.playlists_bytes(),
            "one request, and its own bytes ({})",
            server.playlists_bytes()
        );

        server.forget();
        let warm = core.cached_menu_playlists().expect("the device's copy");
        assert_eq!(warm.len(), 3);
        assert_eq!(server.count(), 0, "a warm open asks nothing");
        assert_eq!(
            core.stats()
                .into_iter()
                .find(|row| row.tag == crate::library::TAG_LIBRARY)
                .map(|row| row.requests),
            Some(1),
            "a warm open adds nothing to the meter"
        );
    }

    /// Adding sends the append WITHOUT a version (the cross-screen picker's own
    /// rule: an append is commutative), and the list becomes the one-tap shortcut
    /// — which is then READ by the menu, not by the picker.
    #[tokio::test]
    async fn adding_a_title_appends_once_and_remembers_the_playlist() {
        let (server, _dir, core) = testing::configured().await;
        let added = core
            .add_to_playlist(
                "11111111-1111-4111-8111-111111111111",
                "Route du soir",
                &["deezer:9001".to_owned()],
            )
            .await
            .expect("appended");
        assert_eq!(added, 1);
        assert_eq!(
            server.routes(),
            ["POST /api/playlist/11111111-1111-4111-8111-111111111111/tracks"]
        );
        let body = server
            .last_body("/api/playlist/11111111-1111-4111-8111-111111111111/tracks")
            .expect("a body");
        // The bare id, as the SPA sends it (`trackRef`), never the row's key:
        // the server reads `deezer:<x>` as a Deezer id, so `deezer:<row uuid>`
        // named nothing and the title was silently left out.
        assert!(body.contains(r#""tracks":["9001"]"#), "{body}");
        assert!(
            !body.contains("version"),
            "an append carries no counter: {body}"
        );

        let last = core.last_playlist().expect("remembered");
        assert_eq!(last.id, "11111111-1111-4111-8111-111111111111");
        assert_eq!(last.title, "Route du soir");
        assert!(last.editable);

        // The shortcut is in the menu of the next title, at the top of the
        // playlist group — and opening it still costs nothing.
        server.forget();
        let mut ctx = MenuContext::own_list();
        ctx.last_playlist = core.last_playlist();
        let entries = core.track_menu(&Row::test_row(2, "Suite"), &ctx);
        let labels: Vec<String> = entries
            .iter()
            .filter_map(|entry| match entry {
                MenuEntry::Item(item) => Some(item.label.clone()),
                MenuEntry::Divider => None,
            })
            .collect();
        assert!(labels.contains(&"Ajouter à « Route du soir »".to_owned()));
        assert_eq!(server.count(), 0);
    }

    /// The one-tap shortcut follows the playlist (`trackmenu.js`: shown only
    /// while the list still holds it AND it is editable): a list deleted or no
    /// longer writable drops it, and so does a `404`/`403` on the add itself.
    #[tokio::test]
    async fn the_last_playlist_shortcut_follows_the_playlist() {
        let (server, _dir, core) = testing::configured().await;
        let route = "11111111-1111-4111-8111-111111111111";
        core.add_to_playlist(route, "Route du soir", &["deezer:9001".to_owned()])
            .await
            .expect("added");
        assert!(core.last_playlist().is_some_and(|last| last.editable));

        // The picker reads the list again later: « Route du soir » is now
        // someone else's and only readable.
        let viewer = r#"{"folders":[],"playlists":[
 {"id":"11111111-1111-4111-8111-111111111111","title":"Route du soir (June)","cover":null,
  "editable":false,"role":"viewer","nb_tracks":4,"version":3}]}"#;
        store::write_playlists(&core, viewer).expect("the copy");
        let last = core.last_playlist().expect("still in the list");
        assert!(!last.editable, "a viewer's list is no target");
        assert_eq!(last.title, "Route du soir (June)", "the list's own name");
        assert!(
            core.actor()
                .last_playlist
                .is_some_and(|last| !last.editable)
        );

        // ... and then it is gone from the list.
        store::write_playlists(&core, r#"{"folders":[],"playlists":[]}"#).expect("the copy");
        assert_eq!(
            core.last_playlist(),
            None,
            "a deleted list offers no shortcut"
        );

        // A newer add remembers again, whatever the older copy says.
        core.add_to_playlist(route, "Route du soir", &["deezer:9002".to_owned()])
            .await
            .expect("added");
        assert!(
            core.last_playlist().is_some(),
            "the add is newer than the copy"
        );

        // The server says the list is gone: the shortcut goes with it.
        server.break_route(&format!("/api/playlist/{route}/tracks"), 404);
        core.add_to_playlist(route, "Route du soir", &["deezer:9003".to_owned()])
            .await
            .expect_err("refused");
        assert_eq!(core.last_playlist(), None, "a 404 forgets the shortcut");
    }

    /// Creating from the picker: one POST carrying the title and the title being
    /// added, and the answer is a choice the sheet can close on.
    #[tokio::test]
    async fn creating_a_playlist_answers_the_playlist_it_made() {
        let (server, _dir, core) = testing::configured().await;
        let created = core
            .create_playlist("Ma playlist 4", &["deezer:9001".to_owned()])
            .await
            .expect("created");
        assert_eq!(created.title, "Ma playlist 4");
        assert_eq!(created.nb_tracks, 1);
        assert_eq!(server.routes(), ["POST /api/playlists"]);
        assert_eq!(
            core.last_playlist().map(|last| last.title),
            Some("Ma playlist 4".to_owned())
        );
    }

    /// The replacement sheet: ONE request for the candidates, with the source mark
    /// the sheet draws (a file already here, or a fallback's own id).
    #[tokio::test]
    async fn the_replacement_sheet_asks_its_candidates_once() {
        let (server, _dir, core) = testing::configured().await;
        let answer = core
            .replace_candidates("deezer:9001", "", false)
            .await
            .expect("candidates");
        assert_eq!(server.routes(), ["GET /api/replace/candidates/9001"]);
        assert_eq!(answer.query, "Ascenseur Ouverture");
        assert_eq!(answer.candidates.len(), 2);
        assert!(answer.candidates[0].local);
        assert_eq!(
            answer.candidates[0].key,
            "local:44444444-4444-4444-8444-444444444444"
        );
        assert_eq!(answer.candidates[1].source, "youtube");
        assert_eq!(answer.candidates[1].artists, "Ascenseur");
        assert_eq!(answer.fallback_auto, None);

        // A typed query replaces the server's own, and its fallback answer says
        // where it looked on its own.
        server.forget();
        let typed = core
            .replace_candidates("deezer:9001", "June", true)
            .await
            .expect("a typed search");
        assert_eq!(typed.query, "June");
        assert!(typed.candidates.is_empty());
        assert_eq!(typed.fallback_auto.as_deref(), Some("youtube"));
        assert_eq!(server.count(), 1, "one request: {:?}", server.routes());
        let query = server.hits()[0].query("q");
        assert_eq!(query.as_deref(), Some("June"));
        assert_eq!(server.hits()[0].query("fallbacks").as_deref(), Some("1"));
    }

    /// Replacing answers a job at once (rule 2: the rewrite is the server's), and
    /// the report names what it changed.
    #[tokio::test]
    async fn replacing_a_title_answers_a_job_then_its_report() {
        let (server, _dir, core) = testing::configured().await;
        let started = core
            .replace("deezer:9001", "44444444-4444-4444-8444-444444444444")
            .await
            .expect("accepted");
        assert_eq!(started.job.as_deref(), Some("job-replace"));
        assert!(started.running);
        let body = server.last_body("/api/replace").expect("a body");
        assert!(body.contains(r#""from":"9001""#), "{body}");

        let report = core.replace_status("job-replace").await.expect("a status");
        assert!(!report.running);
        assert!(report.ok);
        assert_eq!(report.playlists, 2);
        assert_eq!(report.favorites, 1);
    }

    /// `replace.js#applyReplacement`: once the swap is accepted, the hearts are
    /// re-read AT ONCE (`loadFavorites(true)`) — the stand-in took the dead
    /// title's place in the favourites — and the lists after their debounce.
    /// The old core sent the POST alone, so every heart of the stand-in stayed
    /// dark until the next sign-in (`wire_trackactions.rs` measured it on the
    /// real server: 5 requests where the SPA sends 6).
    #[tokio::test]
    async fn a_replacement_rereads_the_hearts_like_the_web() {
        let (server, _dir, core) = testing::configured().await;
        let dead = Row {
            key: "deezer:9001".to_owned(),
            id: "9001".to_owned(),
            ..Row::test_row(1, "Hier")
        };
        let open = core.lists().open(vec![dead]);
        core.lists().mark_unavailable("deezer:9001", "9001");
        assert!(open.window(0, 1)[0].unavailable);
        core.replace("deezer:9001", "44444444-4444-4444-8444-444444444444")
            .await
            .expect("accepted");
        assert_eq!(
            server.routes(),
            ["POST /api/replace", "GET /api/me/favorite-ids"]
        );
        // `clearUnavailable(trackKey(target))`: the badge goes with it.
        assert!(!open.window(0, 1)[0].unavailable);
        assert!(
            core.is_track_liked(&["44444444-4444-4444-8444-444444444444"]),
            "the stand-in's heart is the server's word"
        );
    }

    /// `trackRef(candidate)`: a stand-in that is a library row is named by its
    /// row UUID in `POST /replace {to}`, as the SPA names it; a catalogue hit
    /// with no row keeps the provider's id. The body is the REAL answer of
    /// `GET /api/replace/candidates/<id>` on `perf_api.py --lost-upload` (an
    /// archived Deezer row: `id` a UUID, `deezer_id` a number). The old core
    /// sent `3000005`, the SPA `1015e283-…`.
    #[test]
    fn a_stand_in_is_named_by_its_row_uuid_like_the_web() {
        let real = serde_json::json!({
            "album": {"cover": "/api/cover/1f51fa3c-2018-5955-b6d4-e938ec1cb3f1",
                      "deezer_id": "2000008", "title": "Night rain rêve danse 8"},
            "artist": {"deezer_id": "1000007", "name": "Echo 7"},
            "artists": [{"deezer_id": "1000007", "name": "Echo 7", "role": "Main"}],
            "bitrate": 1000, "deezer_id": "3000005", "display_artist": "Echo 7",
            "duration": 324, "explicit": false, "gain": null,
            "id": "1015e283-00ff-5d55-8dc7-91d2c78960bd", "quality": "FLAC",
            "release_date": null, "suffix": "flac", "title": "Hier", "unavailable": false
        });
        let row = wire::candidate(&real).expect("a candidate");
        assert_eq!(row.id, "1015e283-00ff-5d55-8dc7-91d2c78960bd");
        assert_eq!(row.key, "deezer:1015e283-00ff-5d55-8dc7-91d2c78960bd");

        let catalogue = serde_json::json!({
            "deezer_id": "9002", "title": "Ouverture (live)", "duration": 240,
            "artist": {"deezer_id": "42", "name": "Ascenseur"},
            "album": {"deezer_id": "501", "title": "En concert"}
        });
        assert_eq!(wire::candidate(&catalogue).expect("a hit").id, "9002");
    }

    /// `postNewPlaylist`: `if (list.length) lastPlaylist.set(…)` — a playlist made
    /// EMPTY (« Nouvelle playlist » in the Library) is no one-tap target of the
    /// next title's menu; one made with a title is. The old core remembered both.
    #[tokio::test]
    async fn only_a_playlist_made_with_titles_is_the_next_one_tap_target() {
        let (_server, _dir, core) = testing::configured().await;
        core.create_playlist("Vide", &[]).await.expect("created");
        assert!(
            core.last_playlist().is_none(),
            "an empty list is no shortcut"
        );
        let made = core
            .create_playlist("Ma playlist 4", &["deezer:9001".to_owned()])
            .await
            .expect("created");
        assert_eq!(core.last_playlist().map(|last| last.id), Some(made.id));
    }

    /// « Supprimer ce titre » is `DELETE /api/track/<id>`, as the web sends it:
    /// ONE request, no body, and its job is followed with the replacement's
    /// status route. A `409` (a source still has it) is the error the sheet
    /// spells « en fait disponible ».
    #[tokio::test]
    async fn deleting_one_title_is_one_delete_of_its_row() {
        let (server, _dir, core) = testing::configured().await;
        let report = core.delete_track("deezer:9001").await.expect("accepted");
        // `removeTrack` → `loadFavorites(true)`: the hearts re-read at once.
        assert_eq!(
            server.routes(),
            ["DELETE /api/track/9001", "GET /api/me/favorite-ids"]
        );
        assert_eq!(server.last_body("/api/track/9001").as_deref(), Some(""));
        assert_eq!(report.job.as_deref(), Some("job-delete-one"));
        assert!(report.running);

        server.forget();
        let refused = core.delete_track("deezer:9009").await;
        assert!(
            matches!(refused, Err(CoreError::Conflict { .. })),
            "{refused:?}"
        );
        assert_eq!(
            server.count(),
            1,
            "a refusal is not retried: {:?}",
            server.routes()
        );
    }

    /// The inline stand-ins of « Indisponibles »: ONE `?best=2` per row asked,
    /// the server's `best` shape read into the sheet's own candidate.
    #[tokio::test]
    async fn the_safest_stand_ins_are_one_request_with_best() {
        let (server, _dir, core) = testing::configured().await;
        let best = core
            .best_replacements("deezer:9001", 2)
            .await
            .expect("the safest matches");
        assert_eq!(server.routes(), ["GET /api/replace/candidates/9001"]);
        assert_eq!(server.hits()[0].path, "/api/replace/candidates/9001?best=2");
        assert_eq!(best.len(), 1);
        assert!(best[0].local);
        assert_eq!(best[0].id, "44444444-4444-4444-8444-444444444444");
        assert_eq!(best[0].artists, "Ascenseur");
    }

    /// A bulk deletion reports each title it kept WITH its cause, never a count.
    #[tokio::test]
    async fn a_bulk_deletion_names_every_title_it_kept() {
        let (server, _dir, core) = testing::configured().await;
        let report = core
            .delete_tracks(&["deezer:9001".to_owned(), "deezer:9002".to_owned()])
            .await
            .expect("accepted");
        assert_eq!(report.job.as_deref(), Some("job-delete"));
        assert_eq!(report.total, 2);
        assert_eq!(server.routes(), ["POST /api/tracks/delete"]);

        let finished = core.delete_status("job-delete").await.expect("a status");
        assert_eq!(finished.deleted, ["deezer:9001"]);
        assert_eq!(
            finished.kept,
            [Kept {
                id: "deezer:9002".to_owned(),
                reason: "playable".to_owned()
            }]
        );
    }

    /// A deletion refused because another runs says WHICH: its progress and what it
    /// settled are read before this one is asked again.
    #[tokio::test]
    async fn a_deletion_behind_another_one_names_it() {
        let (_server, _dir, core) = testing::configured().await;
        let refused = core.delete_tracks(&["deezer:9099".to_owned()]).await;
        let Err(CoreError::Conflict { job: Some(job), .. }) = refused else {
            panic!("the job already running: {refused:?}");
        };
        let ended = core.delete_status(&job).await.expect("followed");
        assert_eq!(ended.deleted, ["deezer:9001"]);
    }

    /// Deleting an upload is one request per key, and a refusal keeps that key's
    /// cause while the others still go.
    #[tokio::test]
    async fn deleting_uploads_keeps_each_refusals_cause() {
        let (server, _dir, core) = testing::configured().await;
        let report = core
            .delete_uploads(&[
                "local:44444444-4444-4444-8444-444444444444".to_owned(),
                "local:55555555-5555-4555-8555-555555555555".to_owned(),
            ])
            .await
            .expect("walked");
        assert!(report.ok);
        assert_eq!(report.deleted.len(), 2);
        assert_eq!(
            server.routes(),
            [
                "DELETE /api/local/44444444-4444-4444-8444-444444444444",
                "DELETE /api/local/55555555-5555-4555-8555-555555555555",
            ]
        );
    }

    /// A playlist's link is minted on the first ask and reused after: one GET, then
    /// one POST the first time, one GET with nothing else when a link exists.
    #[tokio::test]
    async fn a_playlist_link_is_minted_once_and_then_only_read() {
        let (server, _dir, core) = testing::configured().await;
        let link = core
            .share_link("playlist", "11111111-1111-4111-8111-111111111111")
            .await
            .expect("a link");
        assert_eq!(link, format!("{}/shared/playlist/tok-1", server.base()));
        assert_eq!(
            server.routes(),
            [
                "GET /api/playlist/11111111-1111-4111-8111-111111111111/share",
                "POST /api/playlist/11111111-1111-4111-8111-111111111111/share",
            ]
        );
    }

    /// A title's share address is the PUBLIC TRACK PAGE, minted on the first
    /// ask (one GET, then one POST) and reused afterwards; an episode keeps the
    /// file route and costs no request.
    #[tokio::test]
    async fn a_titles_share_address_is_its_public_page() {
        let (server, _dir, core) = testing::configured().await;
        let link = core
            .share_link("track", "deezer:9001")
            .await
            .expect("a link");
        assert_eq!(link, format!("{}/t/track-token", server.base()));
        assert_eq!(
            server.routes(),
            ["GET /api/track/9001/share", "POST /api/track/9001/share",]
        );
        server.forget();
        let episode = core
            .share_link("episode", "66666666-6666-4666-8666-666666666666")
            .await
            .expect("a link");
        assert!(episode.ends_with("/api/share/file/66666666-6666-4666-8666-666666666666"));
        assert_eq!(server.count(), 0);
        assert_eq!(server.accepted(), 0);
    }

    /// The share sheet reads the live link in ONE `GET` (no link: nothing is
    /// minted), « Partager le lien » mints it in ONE `POST`, and « Fichier
    /// complet » is one `GET` of the file route written to disk.
    #[tokio::test]
    async fn the_share_sheet_reads_mints_and_downloads_one_request_each() {
        let (server, dir, core) = testing::configured().await;
        assert_eq!(core.track_share("deezer:9001").await.expect("read"), None);
        assert_eq!(server.routes(), ["GET /api/track/9001/share"]);

        server.forget();
        let link = core
            .create_track_share("deezer:9001")
            .await
            .expect("minted");
        assert_eq!(server.routes(), ["POST /api/track/9001/share"]);
        assert_eq!(link.id, "track-share");
        assert_eq!(link.url, format!("{}/t/track-token", server.base()));
        assert_eq!(link.expiry, "Sans expiration");
        assert_eq!(link.listened, "Pas encore écouté");

        server.forget();
        core.revoke_track_share("deezer:9001")
            .await
            .expect("revoked");
        assert_eq!(
            server.routes(),
            ["DELETE /api/track/9001/share"],
            "the sheet revokes by the title, the SPA's route"
        );

        server.forget();
        let file = dir.path().join("partage").join("titre.m4a");
        let bytes = core
            .download_share_file("deezer:9001", Some("m4a"), file.clone())
            .await
            .expect("the file");
        assert_eq!(server.routes(), ["GET /api/share/file/9001"]);
        let written = std::fs::read(&file).expect("written");
        assert_eq!(bytes, written.len() as u64);
        assert_eq!(written, b"/api/share/file/9001?fmt=m4a");

        server.forget();
        let original = dir.path().join("titre.flac");
        core.download_share_file("deezer:9001", None, original.clone())
            .await
            .expect("the archive as it is");
        assert_eq!(std::fs::read(&original).unwrap(), b"/api/share/file/9001");

        server.forget();
        assert!(
            core.download_share_file("deezer:9001", Some("wav&x=1"), dir.path().join("x"))
                .await
                .is_err()
        );
        assert_eq!(server.count(), 0, "an unknown format sends nothing");
    }

    /// « Extrait »: the timeline in ONE request, and a clip is one `GET` of
    /// the clip route with its range; a range the server would refuse sends
    /// nothing.
    #[tokio::test]
    async fn a_clip_reads_its_timeline_once_and_checks_its_range_before_asking() {
        let (server, dir, core) = testing::configured().await;
        let wave = core.share_waveform("deezer:9001").await.expect("the peaks");
        assert_eq!(server.routes(), ["GET /api/share/waveform/9001"]);
        assert_eq!(wave.peaks, vec![0.0, 0.5, 1.0, 1.0]);
        assert_eq!(wave.duration, 181.5);

        server.forget();
        let clip = dir.path().join("extrait.mp3");
        core.download_share_clip("deezer:9001", 12.5, 42.0, "mp3", clip.clone(), true)
            .await
            .expect("the clip");
        assert_eq!(server.routes(), ["GET /api/share/clip/9001"]);
        assert_eq!(
            std::fs::read(&clip).unwrap(),
            b"/api/share/clip/9001?start=12.500&end=42.000&fmt=mp3"
        );

        server.forget();
        for (start, end, fmt) in [
            (30.0, 30.0, "mp3"),
            (-1.0, 10.0, "mp3"),
            (0.0, 601.0, "mp3"),
            (0.0, f64::NAN, "mp3"),
            (0.0, 10.0, "wav"),
        ] {
            assert!(
                core.download_share_clip(
                    "deezer:9001",
                    start,
                    end,
                    fmt,
                    dir.path().join("x"),
                    false
                )
                .await
                .is_err(),
                "{start}..{end} {fmt}"
            );
        }
        assert_eq!(server.count(), 0, "a refused range sends nothing");
    }

    /// Two sheets opened one over the other name the same scratch file: each
    /// audition keeps its own title's bytes. Old code: the second truncated and
    /// refilled the file the first was reading.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn two_auditions_on_one_scratch_path_never_share_their_bytes() {
        let (_server, dir, core) = testing::configured().await;
        let scratch = dir.path().join("audition.part");
        let read = |audition: Arc<Audition>| async move {
            tokio::task::spawn_blocking(move || audition.read_at(0, 32 * 1024).expect("read"))
                .await
                .expect("the decoder's thread")
        };
        let mut open = Vec::new();
        for title in ["deezer:9001", "deezer:9002"] {
            let audition = core
                .open_audition(title, None, scratch.clone())
                .await
                .expect("the stream");
            let audition = Arc::new(audition);
            assert!(!read(Arc::clone(&audition)).await.is_empty());
            open.push(audition);
        }
        for (audition, digit) in open.iter().zip(*b"12") {
            let heard = read(Arc::clone(audition)).await;
            assert!(heard.iter().all(|byte| *byte == digit), "another title's");
        }
        // The first one goes, and with it the path: the second still reads.
        open.remove(0).close();
        assert!(!read(Arc::clone(&open[0])).await.is_empty());
    }

    /// « Liens partagés »: ONE request lists every live link, each made whole
    /// and worded as the web words it; « Révoquer » is one DELETE of that id.
    #[tokio::test]
    async fn the_shared_links_list_in_one_request_and_revoke_in_one() {
        let (server, _dir, core) = testing::configured().await;
        let links = core.shared_links().await.expect("the links");
        assert_eq!(server.routes(), ["GET /api/track-shares"]);
        assert_eq!(links.len(), 2);
        assert_eq!(links[0].url, format!("{}/t/abc", server.base()));
        assert_eq!(links[0].title, "Été");
        assert_eq!(links[0].cover.as_deref(), Some("/api/cover/3000168"));
        assert_eq!(links[0].expiry, "Expire le 3 janvier 2027");
        assert_eq!(links[0].listened, "Écouté le 1 déc.");
        assert_eq!(links[1].artist, "");
        assert_eq!(links[1].expiry, "Sans expiration");
        assert_eq!(links[1].listened, "Pas encore écouté");

        server.forget();
        core.revoke_shared_link("9f1c").await.expect("revoked");
        assert_eq!(server.routes(), ["DELETE /api/track-shares/9f1c"]);
        server.forget();
        assert!(core.revoke_shared_link("  ").await.is_err());
        assert_eq!(server.count(), 0, "an empty id sends nothing");
    }

    /// The row key's id part is the reference a request names (the SPA's
    /// `trackkey.js#trackRef`), and a key that is already a reference is kept.
    #[test]
    fn a_row_key_names_the_reference_the_server_resolves() {
        assert_eq!(reference_of("deezer:9001"), "9001");
        assert_eq!(
            reference_of("local:44444444-4444-4444-8444-444444444444"),
            "44444444-4444-4444-8444-444444444444"
        );
        assert_eq!(reference_of("9001"), "9001");
        assert_eq!(reference_of("deezer:"), "deezer:");
    }

    /// A test's listening surface: what a screen would receive.
    #[derive(Default)]
    struct CountingSink {
        keys: std::sync::Mutex<Vec<String>>,
    }

    impl CountingSink {
        fn keys(&self) -> Vec<String> {
            self.keys
                .lock()
                .unwrap_or_else(|error| error.into_inner())
                .clone()
        }
    }

    impl ActionSink for CountingSink {
        fn on_rows_changed(&self, keys: Vec<String>, _version: u64) {
            self.keys
                .lock()
                .unwrap_or_else(|error| error.into_inner())
                .extend(keys);
        }
    }
}
