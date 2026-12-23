//! One playlist: its page, its edits, its people, its public link, its
//! recommendations, its export and the import of somebody else's link.
//!
//! Owned by **MB9** (docs/agents/mobile.md, "Module and file ownership"): the
//! lot fills this directory and edits no other file of the crate.
//!
//! The behaviour is `webapp/src/routes/Playlist.svelte` and the sheets it opens,
//! PORTED — not re-invented. What lives where:
//!
//! | This module | The SPA |
//! |---|---|
//! | [`Core::playlist`], [`Core::cached_playlist`] | `Playlist.svelte#load` (the kept copy first, `lib/apicache.js`'s `/playlist/` entry) |
//! | [`Core::playlist_recommendations`] | `Playlist.svelte#loadRecommendations` (after the list, one request) |
//! | [`Core::playlist_move`], [`Core::playlist_save_order`] | `#reorder` then `#queueOrder` (instant, then one coalesced `PUT`) |
//! | [`Core::playlist_add`], [`Core::playlist_remove`] | `#onAdded`, `#removeAt` |
//! | [`Core::playlist_edit`] | `#saveMeta` |
//! | [`Core::playlist_members`] + the three writes | `PlaylistMembersSheet.svelte` |
//! | [`Core::playlist_share`] and its two writes | `ExportSheet.svelte`, tab « Lien public » |
//! | [`Core::export_formats`], [`Core::export_services`], [`Core::export_to_service`], [`Core::export_job`] | `ExportSheet.svelte`, tabs « Audio (ZIP) », « Service », « Liste » |
//! | [`Core::playlist_import_start`], [`Core::playlist_import_status`], [`Core::playlist_import_save`] | `routes/Import.svelte`, `neezer/webui/playlist_import.py` |
//! | [`Core::shared_playlist`] | `routes/SharedPlaylist.svelte` (the public page) |
//! | [`archive_refs`], [`Core::playlist_archive_refs`], [`Core::archive_tracks`] | `components/TrackBrowser.svelte#downloadAll` (« Télécharger la liste ») |
//!
//! # The request budget (rule 3)
//!
//! A 4 000-row playlist opens with **one** request: `GET /api/playlist/<id>`
//! carries the whole tracklist (never a page loop, unlike the SPA's older
//! lists). The recommendations are a SECOND request, made by the screen once the
//! list is on screen — the SPA's own beat, so the page never waits for them.
//! A warm visit paints from the copy `nz-api` kept for `/playlist/<id>`
//! (`lib/apicache.js`'s rule): **0 blocking requests**. Every request here is
//! counted under [`TAG_PLAYLIST`], so `NzCore::stats()` answers what the screen
//! cost.
//!
//! # What is kept in memory, and why
//!
//! A reload of a 4 000-row page per drag would be absurd, so the core keeps the
//! open playlist — meta, capabilities, members, rows, recommendations — in a
//! tiny LRU ([`OPEN_MAX`] entries, the one on screen and the one just left).
//! Every mutation edits that state FIRST (the optimistic write), and a failure
//! puts it back; the counted bytes of the whole registry are
//! [`memory_bytes`] — never a process RSS (worker rule 4).
//!
//! # The conflict rule (`Playlist.svelte`'s 409 machine)
//!
//! Every order-sensitive write carries the `version` (or `members_version`) the
//! screen had. A `409` is **never replayed**: the core drops the optimistic
//! order, makes ONE re-read of the scope the server named (`content` or
//! `members`), and answers a [`Conflict`] alongside the fresh state, so the
//! screen shows the server's truth and says so. [`Core::playlist_move`] is the
//! in-memory half (no request, answers in the frame) and
//! [`Core::playlist_save_order`] the network half (one `PUT`), exactly the SPA's
//! two beats.

pub(crate) mod resume;
#[cfg(test)]
mod testing;
mod wire;

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};

use serde::{Deserialize, Serialize};

use crate::core::{Core, CoreError};
use crate::entity::PLAYLIST_STAR;
use crate::lists::Row;

pub use resume::{Left, ResumedSink, watch};
pub use wire::TAG_PLAYLIST;

/// How many recommendations the screen asks for (`Playlist.svelte`: 12), and the
/// server's own default (`neezer/webui/playlistrecs.py#DEFAULT_LIMIT`).
pub const RECOMMENDATIONS_LIMIT: u32 = 12;

/// How many playlists stay in memory: the one on screen, and the one just left
/// so going back paints at once. A 4 000-row page is ~1 MB of rows, which is
/// what the cap bounds.
pub const OPEN_MAX: usize = 2;

/// The longest title or description the server accepts (`Playlist.svelte`'s
/// `maxlength="256"`, `_playlist_title`).
pub const TEXT_MAX: usize = 256;

/// How many ids one `POST /api/download` carries: the server's own cap
/// (`_DOWNLOAD_BATCH_MAX`; it dropped the rest without a word), which is
/// `TrackBrowser.svelte`'s `LOT`. A longer list is sent in lots, one after the
/// other — the screen's loop, so a partial failure can say what was queued.
pub const ARCHIVE_LOT: usize = 2_000;

/// What ONE `POST /api/download` lot answered (`{queued, dropped, busy}`).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct ArchiveLot {
    pub queued: u32,
    /// Ids the server's full archive queue refused.
    pub dropped: u32,
    /// The queue is full: the next lot would be refused too.
    pub busy: bool,
}

/// The ids « Télécharger la liste » sends, in the list's order
/// (`TrackBrowser.svelte#downloadAll`): every Deezer title, by the ref a
/// request names it with (`trackkey.js#trackRef`, the row's `id`). An upload,
/// a local file, a podcast episode or a YouTube fallback is already on the
/// server's disk — sending them made the server queue nothing and the toast
/// say « 0 titres ».
pub fn archive_refs<'a>(rows: impl IntoIterator<Item = &'a Row>) -> Vec<String> {
    rows.into_iter()
        .filter(|row| row.source == "deezer" && !row.id.is_empty())
        .map(|row| row.id.clone())
        .collect()
}

/// Who the caller is on this playlist, as the server named it (`role_for`).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum Role {
    #[default]
    Owner,
    Editor,
    Viewer,
    /// A server admin: everything an owner may do, on anybody's playlist.
    Admin,
    /// A reader of the public link: no members, no history, nothing to keep.
    Public,
}

impl Role {
    /// The server's own word (`_playlist_guard`'s `role`).
    pub fn parse(text: &str) -> Role {
        match text {
            "editor" => Role::Editor,
            "viewer" => Role::Viewer,
            "admin" => Role::Admin,
            "public" => Role::Public,
            _ => Role::Owner,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Role::Owner => "owner",
            Role::Editor => "editor",
            Role::Viewer => "viewer",
            Role::Admin => "admin",
            Role::Public => "public",
        }
    }

    /// Whether the list may be changed (`playlist_access.role_can_edit`).
    pub fn can_edit(self) -> bool {
        matches!(self, Role::Owner | Role::Editor | Role::Admin)
    }

    /// Whether the playlist itself may be renamed, deleted, shared.
    pub fn can_manage(self) -> bool {
        matches!(self, Role::Owner | Role::Admin)
    }
}

/// One collaborator, as the sheet draws them.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct MemberRow {
    pub id: String,
    pub name: String,
    pub role: Role,
    /// ISO date the server added them, when it says.
    pub added: Option<String>,
}

/// The header of a playlist: what the page draws above the list.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Meta {
    pub id: String,
    pub deezer_id: Option<String>,
    pub title: String,
    pub description: String,
    /// A relative server path (`/api/cover/<id>`), or `None` for the grooves.
    pub cover: Option<String>,
    /// The owner's name (the first member, as the server orders them).
    pub owner: String,
    /// The caller's visible row count.
    pub nb_tracks: u32,
    /// Somebody else's private upload: counted, never listed
    /// (`playlist.private_tracks`), and only for a manager.
    pub private_tracks: u32,
    pub is_favorite: bool,
    /// The optimistic-concurrency token every write carries.
    pub version: u32,
    pub members_version: u32,
    pub last_edited_by: Option<String>,
    pub last_edited_at: Option<String>,
}

/// What the bottom of a playlist shows: library titles near its own, and the
/// state of that read (`Playlist.svelte#recsState`).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum RecState {
    /// Nothing asked yet.
    #[default]
    Idle,
    Loading,
    Ready,
    /// The read failed: the screen offers « Réessayer » (rule 3).
    Failed,
}

/// The recommendations and where their read stands.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Recommendations {
    pub state: RecState,
    pub rows: Vec<Row>,
}

impl Recommendations {
    fn memory_bytes(&self) -> u64 {
        self.rows.iter().map(row_bytes).sum()
    }
}

/// The counted bytes of one row: the strings it owns, plus the row itself.
///
/// `lists::Row` keeps its own counter private to MB2's module (one writer per
/// file), so this is the same arithmetic on the same fields — the number
/// `NzCore::memory()`'s playlist line reports (worker rule 4: counted bytes,
/// never a process RSS).
fn row_bytes(row: &Row) -> u64 {
    (std::mem::size_of::<Row>()
        + row.key.len()
        + row.id.len()
        + row.title.len()
        + row.artists.len()
        + row.album.len()
        + row.album_id.as_deref().map_or(0, str::len)
        + row.cover.as_deref().map_or(0, str::len)
        + row.source.len()) as u64
}

/// A tracklist as the core holds it: the ROWS are shared between the list on
/// screen, the server's last known one and what undoes a write, so an edit
/// copies pointers, never titles (4 000 rows of nine strings each, for one that
/// moved).
///
/// A row's place is its index here: its own `position` is only what it was when
/// the row was read, and [`Rows::to_rows`] numbers the copy a screen opens.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Rows(Arc<Vec<Arc<Row>>>);

impl Rows {
    fn of(rows: Vec<Row>) -> Rows {
        Rows(Arc::new(rows.into_iter().map(Arc::new).collect()))
    }

    pub fn len(&self) -> usize {
        self.0.len()
    }

    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }

    pub fn iter(&self) -> impl ExactSizeIterator<Item = &Row> {
        self.0.iter().map(Arc::as_ref)
    }

    /// The rows a screen owns, numbered in this order.
    pub fn to_rows(&self) -> Vec<Row> {
        let mut rows: Vec<Row> = self.iter().cloned().collect();
        for (position, row) in rows.iter_mut().enumerate() {
            row.position = position as u32;
        }
        rows
    }

    /// The same list to edit: pointers.
    fn edited(&self) -> Vec<Arc<Row>> {
        Vec::clone(&self.0)
    }
}

impl From<Vec<Arc<Row>>> for Rows {
    fn from(rows: Vec<Arc<Row>>) -> Rows {
        Rows(Arc::new(rows))
    }
}

impl<'a> IntoIterator for &'a Rows {
    type Item = &'a Row;
    type IntoIter = std::iter::Map<std::slice::Iter<'a, Arc<Row>>, fn(&'a Arc<Row>) -> &'a Row>;

    fn into_iter(self) -> Self::IntoIter {
        self.0.iter().map(Arc::as_ref)
    }
}

impl std::ops::Index<usize> for Rows {
    type Output = Row;

    fn index(&self, at: usize) -> &Row {
        &self.0[at]
    }
}

/// Which half of a playlist a `409` was about (`{"scope": "content"|"members"}`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ConflictScope {
    /// The tracklist, its order, its title: re-read the page.
    Content,
    /// The collaborators: re-read the members only (a few hundred bytes).
    Members,
}

impl ConflictScope {
    pub fn as_str(self) -> &'static str {
        match self {
            ConflictScope::Content => "content",
            ConflictScope::Members => "members",
        }
    }

    pub fn parse(text: &str) -> ConflictScope {
        if text == "members" {
            ConflictScope::Members
        } else {
            ConflictScope::Content
        }
    }
}

/// The whole page, as one answer.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Data {
    pub meta: Meta,
    pub role: Role,
    pub editable: bool,
    pub can_manage: bool,
    pub admin: bool,
    pub members: Vec<MemberRow>,
    /// The tracklist in its own order — the FFI opens a `ListHandle` over it,
    /// never a 4 000-record copy across the boundary.
    pub rows: Rows,
    pub recommendations: Recommendations,
}

impl Data {
    /// Whether the caller may add/remove/reorder (the SPA's `editable`).
    pub fn editable(&self) -> bool {
        self.editable
    }

    /// Whether this is a collaborative playlist — more than one member, the only
    /// case where the live probe is worth a request (`Playlist.svelte`).
    pub fn collaborative(&self) -> bool {
        self.members.len() > 1
    }

    /// The counted bytes this answer's rows occupy in the core.
    pub fn memory_bytes(&self) -> u64 {
        self.rows.iter().map(row_bytes).sum()
    }
}

/// What a write answers: the fresh state, and whether the world had moved.
///
/// A `409` is NOT an error here: the core re-read the scope the server named,
/// so the screen gets the server's truth in the same answer plus the cause it
/// prints ("Modifiée entre-temps — la liste a été rechargée"). A real failure
/// (offline, `403`, `500`) is an [`CoreError`] and the core has already put its
/// state back.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Write {
    pub data: Data,
    /// The write lost its race; the state above is the server's.
    pub conflict: Option<ConflictScope>,
}

/// What a reorder answers.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Order {
    /// The row order now in memory (a screen swaps its handle for these).
    pub rows: Rows,
    /// The order the server confirmed, or the one it had before a conflict.
    pub version: u32,
    pub conflict: Option<ConflictScope>,
}

/// What [`Core::playlist_shuffle`] answers.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Shuffled {
    pub order: Order,
    /// Puts the former order back; `None` after an undo or a conflict.
    pub undo: Option<u64>,
}

/// The collaborators and what the caller may do — the shape every membership
/// answer has (`playlist_members.py#_members_answer`, plus the capabilities).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct MembersWrite {
    pub members: Vec<MemberRow>,
    pub members_version: u32,
    pub role: Role,
    pub can_edit: bool,
    pub can_manage: bool,
    pub admin: bool,
    pub conflict: Option<ConflictScope>,
    /// The server refused the right (`403`): the capabilities above are the
    /// refreshed ones, and the screen says the right is gone.
    pub denied: bool,
}

/// `GET /api/playlist/<id>/version`: what changed on the server since the page
/// was read (`Playlist.svelte#probe`). Never a cached copy: a probe that answered
/// from the disk would hide the very change it looks for.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct VersionProbe {
    pub version: u32,
    pub members_version: u32,
    pub nb_tracks: u32,
    pub last_edited_by: Option<String>,
    pub last_edited_at: Option<String>,
}

/// The public read-only link of one playlist.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ShareLink {
    pub token: String,
    /// The path under the server's origin (`/pl/<token>`).
    pub url: String,
    pub created: Option<String>,
    pub expires: Option<String>,
}

/// One format the bulk (ZIP) export can produce.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExportFormat {
    pub id: String,
    pub label: String,
    pub ext: String,
}

/// The formats and the one the sheet starts on (`/api/export/formats`).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ExportFormats {
    pub default: String,
    pub formats: Vec<ExportFormat>,
}

/// One service the export can reach (`/api/services`).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ServiceRow {
    pub id: String,
    pub name: String,
    /// The credential is in place: an export can run.
    pub ready: bool,
    pub linked: bool,
    pub account: Option<String>,
    /// A service with no door: it exports a list FILE instead.
    pub file_only: bool,
}

/// The services and the list formats, as the sheet draws them.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Services {
    pub services: Vec<ServiceRow>,
    pub formats: Vec<ExportFormat>,
}

/// One title the export could not find on the other service, with its artist —
/// the sheet lists them and offers to copy the list.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct MissingTitle {
    pub title: String,
    pub artist: String,
}

/// One export job, as the sheet follows it (a poll every 800 ms, the SPA's own).
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ExportJob {
    pub service: String,
    pub stage: String,
    pub running: bool,
    pub total: u32,
    pub done: u32,
    pub matched: u32,
    /// How many titles are missing in all (the list below is capped by the
    /// server at `MISSING_SHOWN`).
    pub missing_count: u32,
    pub missing: Vec<MissingTitle>,
    /// The other service's page, once the playlist was created there.
    pub url: Option<String>,
    /// Why it failed, in the server's own words.
    pub error: Option<String>,
    /// The other service must be linked again (Réglages → Comptes).
    pub relink: bool,
}

impl ExportJob {
    /// `0..=100`, the number the progress bar reads.
    pub fn percent(&self) -> u32 {
        percent(self.done, self.total)
    }
}

/// `done / total` as `0..=100`: 0 while the total is not known yet (an import
/// reads its link before it counts the lines), never a division by zero.
fn percent(done: u32, total: u32) -> u32 {
    if total == 0 {
        return 0;
    }
    (u64::from(done) * 100 / u64::from(total)).min(100) as u32
}

/// One line of a shared playlist, as the import read it.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ImportLine {
    pub title: String,
    pub artists: Vec<String>,
    pub album: Option<String>,
    pub duration_s: u32,
}

/// One line's outcome: the sound this server will play for it, when there is
/// one, and how sure the match is.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct ImportItem {
    pub line: ImportLine,
    /// `None` — no safe version: the list below is what the person searches for.
    pub track: Option<Row>,
    /// `local`, or the source's name (`deezer`, `youtube`).
    pub via: String,
    /// False when the match is close but not certain ("À vérifier" in the SPA).
    pub sure: bool,
}

/// What an import job answers while it runs and when it ends
/// (`playlist_import.py#_snapshot`).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct ImportStatus {
    pub id: String,
    /// `reading`, `matching`, `saving`, `done`, `error`, `saved`.
    pub state: String,
    pub source: String,
    pub source_label: String,
    pub kind: String,
    pub url: String,
    pub name: String,
    pub cover: Option<String>,
    pub total: u32,
    /// The link held more lines than `linkimport.MAX_TRACKS`.
    pub truncated: bool,
    pub done: u32,
    pub matched: u32,
    /// Why the job failed, in the server's words (rule 2: a cause, not a count).
    pub error: Option<String>,
    /// Present once the import was kept.
    pub playlist_id: Option<String>,
    /// How many lines were found where: `local`, a source's name, or `none`.
    pub counts: Vec<(String, u32)>,
    /// Every line's outcome — only once the read is complete, which is the
    /// server's own rule (a 1 000-line import is not re-sent as it grows).
    pub items: Vec<ImportItem>,
}

impl ImportStatus {
    /// Whether the job is still doing something (the poll's own question).
    pub fn running(&self) -> bool {
        matches!(self.state.as_str(), "reading" | "matching" | "saving")
    }

    /// The matched titles, in the link's order: what « Lire » queues.
    pub fn rows(&self) -> Vec<Row> {
        self.items
            .iter()
            .filter_map(|item| item.track.clone())
            .collect()
    }

    /// `0..=100` for the progress bar (`done / total`, 0 while reading).
    pub fn percent(&self) -> u32 {
        percent(self.done, self.total)
    }
}

/// The header of a public page: no ids, no members, no role.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SharedHeader {
    pub title: String,
    pub description: String,
    pub cover: Option<String>,
    pub nb_tracks: u32,
    pub owner: String,
}

/// One row of a public page. Its `mid` is the id the capability stream takes,
/// and `streamable` says whether the file is on disk NOW — an unarchived title
/// is listed and not playable, never a `409` on a tap.
#[derive(Debug, Clone, PartialEq)]
pub struct SharedRow {
    pub row: Row,
    pub mid: Option<String>,
    pub streamable: bool,
    /// The capability URL this row streams from (`/api/shared/playlist/<token>/
    /// stream/<mid>`), built once so a screen never assembles one.
    pub stream_path: Option<String>,
    /// The title's measured loudness (`Track.gain`, dB), `None` when unknown:
    /// what the public page's normalisation reads (`loudness.js`), never
    /// invented.
    pub gain: Option<f64>,
}

/// What the public page draws (`routes/SharedPlaylist.svelte`).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct SharedData {
    pub header: SharedHeader,
    pub rows: Vec<SharedRow>,
    /// The token the page was opened with — the stream's capability.
    pub token: String,
    /// Whether the admin lets the page offer « Télécharger » (the payload's
    /// `download`; `false` from an older server).
    pub download: bool,
}

impl SharedData {
    /// The rows a player may queue: the archived ones only.
    pub fn playable(&self) -> Vec<&SharedRow> {
        self.rows.iter().filter(|row| row.streamable).collect()
    }

    /// The id the player's context carries while this page plays: a hash of
    /// the token, never the token (a context is shown, published to a remote
    /// and compared by every list header).
    pub fn context_id(&self) -> String {
        crate::player::public::context_id(&self.token)
    }
}

// -- the open playlists -------------------------------------------------------

/// One playlist, open: the single source of truth a screen's writes edit first.
#[derive(Debug)]
pub struct Playlist {
    meta: RwLock<Meta>,
    role: RwLock<Role>,
    access: RwLock<Access>,
    members: RwLock<Vec<MemberRow>>,
    rows: RwLock<Rows>,
    /// The order the SERVER is known to hold (`lib/playlistledger.js`): the
    /// last list it answered, with every write it accepted since replayed on
    /// it. A refused write puts the rows back on THIS, never on a guess: a
    /// removal is sent as an index, and a row left painted that the server
    /// does not hold makes the next index name another title.
    confirmed: RwLock<Rows>,
    recommendations: RwLock<Recommendations>,
    /// How to put the list back after each write that has not landed yet,
    /// oldest first: a screen applies its instant halves at once and sends the
    /// network halves one after the other, in the same order (`PlaylistModel`'s
    /// `lane`), so several can be pending at a time.
    undo: Mutex<Pending>,
    /// The page reads in flight ([`Core::playlist`]): a write waits for them
    /// (`Playlist.svelte#enqueue` awaits `readyPromise`), so an edit made on the
    /// kept copy is sent with the version of the FRESH one.
    reads: tokio::sync::watch::Sender<usize>,
    /// Bumped on every in-memory change; a screen re-windows when it moves.
    epoch: AtomicU64,
    /// A move changed the rows and its order has not been sent
    /// (`Playlist.svelte`'s `pendingOrder`): a cut takes it with it, a save
    /// sends it, and a save with nothing moved sends nothing.
    unsaved_order: AtomicBool,
    /// Where the person had left the list when they shuffled its order: the
    /// draw forgets it, its undo gives it back.
    left_before: Mutex<Option<resume::Mark>>,
}

/// The list as it was before a write in flight, so a failure is an exact undo
/// and not a second read (which a dead link cannot make).
#[derive(Debug)]
enum Undo {
    Appended {
        /// Where they went: a place in the list (a removal undone), or its end.
        at: Option<usize>,
        /// The rows it added, in order: their ids are what its `POST` sends.
        rows: Vec<Arc<Row>>,
    },
    Cut {
        /// The rows removed, with the index each occupied.
        removed: Vec<(usize, Arc<Row>)>,
        /// The order a move left unsent when the cut was made: it is sent
        /// FIRST (`Playlist.svelte#removeAt` → `queueOrder()`), because the
        /// server resolves the index against its own order, which must be the
        /// one the person saw. Taken at the cut, never at send time: an order
        /// read later would already miss the removed row.
        order: Option<Rows>,
    },
}

/// Why a write still in the queue will never be sent.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Dead {
    /// A write before it failed: it named rows of a list that is gone.
    Dropped,
    /// A fresh read showed the server moved under it: the row it removed is
    /// no longer where the person tapped (the server would take another).
    Moved,
}

#[derive(Debug)]
struct Entry {
    undo: Undo,
    dead: Option<Dead>,
}

/// The writes applied in memory whose request has not answered yet.
///
/// One slot was not enough: an add made while another add was in flight was
/// never sent (the first one's success emptied the slot the second had just
/// filled), and a remove that failed after an earlier one landed was not put
/// back. When a write fails (or meets a `409`), every write queued behind it is
/// taken back with it, and their requests answer with a cause instead of being
/// sent against a list that no longer holds what they named.
#[derive(Debug, Default)]
struct Pending {
    writes: std::collections::VecDeque<Entry>,
}

/// The cause a request answers when the write before it failed and took it back.
fn dropped_write() -> CoreError {
    CoreError::Invalid {
        detail: "la modification précédente n'a pas été enregistrée".to_owned(),
    }
}

#[derive(Debug, Clone, Copy, Default)]
struct Access {
    editable: bool,
    can_manage: bool,
    admin: bool,
}

/// What a refused write calls for, by cause (`playlistledger.js#refusalPlan`,
/// `Playlist.svelte#failed`). A `409` has its own path (one re-read of the
/// scope the server named) and never comes here.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Refusal {
    /// `404`: the playlist is gone. It leaves every list, which refetch.
    Gone,
    /// `403`: the right went away. The confirmed list, and ONE read of the
    /// members says what the person may do now.
    Forbidden,
    /// No request reached the server (no link, a dead one, a deadline): the
    /// confirmed list, and nothing sent into a network that just failed.
    Offline,
    /// Anything else (`5xx`, `429`, a proxy's answer, a body that would not
    /// parse): nothing says whether the write landed. The confirmed list, then
    /// ONE read of the playlist takes the truth.
    Refused,
}

impl Refusal {
    fn of(cause: &CoreError) -> Refusal {
        match cause {
            CoreError::Server { status: 404, .. } => Refusal::Gone,
            CoreError::Server { status: 403, .. } => Refusal::Forbidden,
            // `{status: 0, offline: true}` on the web: the request never reached
            // the server, or its answer never came back. A session that ended,
            // a refused certificate or a check made before any request would
            // only make the re-read fail the same way.
            CoreError::Offline
            | CoreError::Timeout
            | CoreError::Session
            | CoreError::RemoteEnded { .. }
            | CoreError::Certificate { .. }
            | CoreError::Invalid { .. } => Refusal::Offline,
            _ => Refusal::Refused,
        }
    }
}

/// Holds one page read open on a [`Playlist`]: writes wait while any is.
struct Reading<'a>(&'a Playlist);

impl Drop for Reading<'_> {
    fn drop(&mut self) {
        self.0
            .reads
            .send_modify(|count| *count = count.saturating_sub(1));
    }
}

impl Playlist {
    fn new(data: Data) -> Playlist {
        Playlist {
            meta: RwLock::new(data.meta),
            role: RwLock::new(data.role),
            access: RwLock::new(Access {
                editable: data.editable,
                can_manage: data.can_manage,
                admin: data.admin,
            }),
            members: RwLock::new(data.members),
            confirmed: RwLock::new(data.rows.clone()),
            rows: RwLock::new(data.rows),
            recommendations: RwLock::new(data.recommendations),
            undo: Mutex::new(Pending::default()),
            reads: tokio::sync::watch::Sender::new(0),
            epoch: AtomicU64::new(1),
            unsaved_order: AtomicBool::new(false),
            left_before: Mutex::new(None),
        }
    }

    /// The id this state is about.
    pub fn id(&self) -> String {
        self.meta
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .id
            .clone()
    }

    /// The header as it stands now.
    pub fn meta(&self) -> Meta {
        self.meta
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    fn data(&self) -> Data {
        let access = *self.access.read().unwrap_or_else(|err| err.into_inner());
        Data {
            meta: self.meta(),
            role: *self.role.read().unwrap_or_else(|err| err.into_inner()),
            editable: access.editable,
            can_manage: access.can_manage,
            admin: access.admin,
            members: self
                .members
                .read()
                .unwrap_or_else(|err| err.into_inner())
                .clone(),
            rows: self.rows(),
            recommendations: self
                .recommendations
                .read()
                .unwrap_or_else(|err| err.into_inner())
                .clone(),
        }
    }

    fn rows(&self) -> Rows {
        self.rows
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    fn confirmed(&self) -> Rows {
        self.confirmed
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    fn set_confirmed(&self, rows: Rows) {
        *self
            .confirmed
            .write()
            .unwrap_or_else(|err| err.into_inner()) = rows;
    }

    fn version(&self) -> u32 {
        self.meta
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .version
    }

    fn members_version(&self) -> u32 {
        self.meta
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .members_version
    }

    /// A page read starts: every write waits for it until the guard drops.
    fn reading(&self) -> Reading<'_> {
        self.reads.send_modify(|count| *count += 1);
        Reading(self)
    }

    /// `await readyAt`: no page read in flight, so the version read next is the
    /// freshest this device can know. A read that fails releases the writes too
    /// (`settleReady` in the SPA's `catch`): they go with the kept copy's.
    async fn ready(&self) {
        let mut reads = self.reads.subscribe();
        let _ = reads.wait_for(|count| *count == 0).await;
    }

    /// Replaces everything with an authoritative answer (a read or a write),
    /// and replays on it the writes still waiting for their answer — the
    /// person's own edits made on the copy this answer replaces. A removal is
    /// replayed only where its row still is; otherwise it, and every write
    /// queued after it, will not be sent (the server moved under the tap).
    fn adopt(&self, data: Data) {
        *self.meta.write().unwrap_or_else(|err| err.into_inner()) = data.meta;
        *self.role.write().unwrap_or_else(|err| err.into_inner()) = data.role;
        *self.access.write().unwrap_or_else(|err| err.into_inner()) = Access {
            editable: data.editable,
            can_manage: data.can_manage,
            admin: data.admin,
        };
        *self.members.write().unwrap_or_else(|err| err.into_inner()) = data.members;
        let rows = self.rebase(&data.rows);
        *self
            .confirmed
            .write()
            .unwrap_or_else(|err| err.into_inner()) = data.rows;
        *self.rows.write().unwrap_or_else(|err| err.into_inner()) = rows;
        {
            let mut held = self
                .recommendations
                .write()
                .unwrap_or_else(|err| err.into_inner());
            // A re-read of the PAGE keeps the suggestions already on screen (the
            // SPA's module cache does the same): only their own read replaces
            // them. A page answer carries `Idle`, which means "unchanged here".
            if data.recommendations.state != RecState::Idle || held.rows.is_empty() {
                *held = data.recommendations;
            }
        }
        self.bump();
    }

    /// The pending writes, replayed on `base` (the server's list), in order.
    fn rebase(&self, base: &Rows) -> Rows {
        let mut rows = base.edited();
        let mut pending = self.pending();
        let mut moved = false;
        for entry in pending.writes.iter_mut() {
            if entry.dead.is_some() {
                continue;
            }
            if moved {
                entry.dead = Some(Dead::Moved);
                continue;
            }
            match &mut entry.undo {
                Undo::Appended { at, rows: added } => put_in(&mut rows, *at, added),
                Undo::Cut { removed, order } => {
                    // The order queued before the cut is replayed first: the
                    // indexes were read on it. A fresh list that does not hold
                    // the same titles cannot take it.
                    if let Some(order) = order.as_ref() {
                        match permuted(&rows, order) {
                            Some(reordered) => rows = reordered,
                            None => {
                                moved = true;
                                entry.dead = Some(Dead::Moved);
                                continue;
                            }
                        }
                    }
                    let still = removed
                        .iter()
                        .all(|(index, row)| rows.get(*index).is_some_and(|at| at.key == row.key));
                    if still {
                        for (index, _) in removed.iter().rev() {
                            rows.remove(*index);
                        }
                    } else {
                        moved = true;
                        entry.dead = Some(Dead::Moved);
                    }
                }
            }
        }
        rows.into()
    }

    /// Adopts an answer that only moved the counters (an add, a reorder).
    fn adopt_counters(&self, version: Option<u32>, nb_tracks: Option<u32>) {
        {
            let mut meta = self.meta.write().unwrap_or_else(|err| err.into_inner());
            if let Some(version) = version {
                meta.version = version;
            }
            if let Some(nb_tracks) = nb_tracks {
                meta.nb_tracks = nb_tracks;
            }
        }
        self.bump();
    }

    fn bump(&self) {
        self.epoch.fetch_add(1, Ordering::SeqCst);
    }

    /// The heart's state in the page this process holds.
    fn set_favorite(&self, on: bool) {
        self.meta
            .write()
            .unwrap_or_else(|err| err.into_inner())
            .is_favorite = on;
        self.bump();
    }

    /// Puts the rows back after a failed write.
    fn set_rows(&self, rows: Rows) {
        *self.rows.write().unwrap_or_else(|err| err.into_inner()) = rows;
        self.bump();
    }

    /// Moves one row, in memory only. The frame's answer.
    fn move_row(&self, from: u32, to: u32) -> Rows {
        let mut rows = self.rows().edited();
        let len = rows.len();
        let (from, to) = (from as usize, to as usize);
        if from < len && to < len && from != to {
            let row = rows.remove(from);
            rows.insert(to, row);
            *self.rows.write().unwrap_or_else(|err| err.into_inner()) = rows.into();
            self.unsaved_order.store(true, Ordering::SeqCst);
            self.bump();
        }
        self.rows()
    }

    /// The order the oldest pending write (a cut) must send before itself, if
    /// a move left one: taken out, so it is sent once.
    fn take_queued_order(&self) -> Option<Rows> {
        match self.pending().writes.front_mut() {
            Some(Entry {
                undo: Undo::Cut { order, .. },
                dead: None,
            }) => order.take(),
            _ => None,
        }
    }

    fn pending(&self) -> std::sync::MutexGuard<'_, Pending> {
        self.undo.lock().unwrap_or_else(|err| err.into_inner())
    }

    /// Remembers how to undo a write just applied in memory.
    fn remember_undo(&self, undo: Undo) {
        self.pending().writes.push_back(Entry { undo, dead: None });
    }

    /// The request about to be sent belongs to a write that will never be sent
    /// (an earlier failure took it back, or a fresh read moved its row): it
    /// leaves the queue and says why.
    fn take_dropped(&self) -> Option<Dead> {
        let mut pending = self.pending();
        let dead = pending.writes.front().and_then(|entry| entry.dead)?;
        pending.writes.pop_front();
        Some(dead)
    }

    /// The rows the oldest pending write added and their place, if it is an add.
    fn appended_rows(&self) -> (Option<usize>, Vec<Arc<Row>>) {
        match self.pending().writes.front() {
            Some(Entry {
                undo: Undo::Appended { at, rows },
                dead: None,
            }) => (*at, rows.clone()),
            _ => (None, Vec::new()),
        }
    }

    /// The oldest pending write landed: the confirmed list takes it too.
    fn landed(&self) {
        let Some(entry) = self.pending().writes.pop_front() else {
            return;
        };
        if entry.dead.is_some() {
            return;
        }
        let mut confirmed = self.confirmed().edited();
        match entry.undo {
            Undo::Appended { at, rows } => put_in(&mut confirmed, at, &rows),
            Undo::Cut { removed, .. } => {
                for (index, _) in removed.iter().rev() {
                    if *index < confirmed.len() {
                        confirmed.remove(*index);
                    }
                }
            }
        }
        self.set_confirmed(confirmed.into());
    }

    /// An order the server accepted: what the rows were when it was sent.
    fn landed_order(&self, rows: &Rows) {
        self.set_confirmed(rows.clone());
    }

    /// The oldest pending write will never land: it leaves the queue, and every
    /// write queued behind it will answer with a cause, never sent.
    fn abandon(&self) {
        let mut pending = self.pending();
        pending.writes.pop_front();
        for entry in pending.writes.iter_mut() {
            entry.dead.get_or_insert(Dead::Dropped);
        }
    }

    /// `dropQueue()` for a write that is not in the queue (an order, a name):
    /// every queued write will answer with a cause, never sent.
    fn abandon_all(&self) {
        for entry in self.pending().writes.iter_mut() {
            entry.dead.get_or_insert(Dead::Dropped);
        }
    }

    /// `restoreConfirmed()`: the rows are the server's last known list — every
    /// optimistic edit after it, unsaved moves included, goes.
    fn restore(&self) {
        self.unsaved_order.store(false, Ordering::SeqCst);
        self.set_rows(self.confirmed());
    }

    fn memory_bytes(&self) -> u64 {
        let rows: u64 = self.rows().iter().map(row_bytes).sum();
        let members: u64 = self
            .members
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .iter()
            .map(|member| (member.id.len() + member.name.len()) as u64 + 32)
            .sum();
        let recs = self
            .recommendations
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .memory_bytes();
        rows + members + recs
    }
}

/// The open playlists, most recently used first, keyed by the install they
/// belong to and the playlist's id.
///
/// Module-level on purpose: the core's own object graph belongs to MB2, and a
/// screen looks at ONE playlist at a time — so a two-entry LRU PER INSTALL is
/// the whole state, bounded in bytes. The key carries the data directory so two
/// accounts (this app's own `<filesDir>/neezer` per profile) never share a page,
/// and so a test's server never answers another test's playlist.
static OPEN: Mutex<Vec<(String, Arc<Playlist>)>> = Mutex::new(Vec::new());

/// `"<data dir>|<playlist id>"`: the one key a page is held under.
fn key_of(core: &Core, id: &str) -> String {
    format!("{}|{id}", core.config().data_dir.display())
}

fn held(core: &Core, id: &str) -> Option<Arc<Playlist>> {
    let key = key_of(core, id);
    let mut open = OPEN.lock().unwrap_or_else(|err| err.into_inner());
    let at = open.iter().position(|(held, _)| *held == key)?;
    let (key, found) = open.remove(at);
    open.insert(0, (key, Arc::clone(&found)));
    Some(found)
}

/// The heart of the page this process holds, if it holds it.
pub(crate) fn star_of(data_dir: &std::path::Path, id: &str) -> Option<bool> {
    Some(page_at(data_dir, id)?.meta().is_favorite)
}

/// Draws it; a page nobody holds needs nothing.
pub(crate) fn write_star(data_dir: &std::path::Path, id: &str, on: bool) {
    if let Some(state) = page_at(data_dir, id)
        && state.meta().is_favorite != on
    {
        state.set_favorite(on);
    }
}

/// [`held`] for a task that holds no `Core`, the order of the pages untouched.
fn page_at(data_dir: &std::path::Path, id: &str) -> Option<Arc<Playlist>> {
    let key = format!("{}|{id}", data_dir.display());
    let open = OPEN.lock().unwrap_or_else(|err| err.into_inner());
    open.iter()
        .find(|(held, _)| *held == key)
        .map(|(_, state)| Arc::clone(state))
}

fn adopt(core: &Core, state: Arc<Playlist>) {
    let key = key_of(core, &state.id());
    let owner = key.split('|').next().unwrap_or_default().to_owned();
    let mut open = OPEN.lock().unwrap_or_else(|err| err.into_inner());
    open.retain(|(held, _)| *held != key);
    open.insert(0, (key, state));
    // At most [`OPEN_MAX`] pages per install: the ones behind the person, oldest
    // first, are dropped.
    let mut seen = 0usize;
    open.retain(|(held, _)| {
        if !held.starts_with(&format!("{owner}|")) {
            return true;
        }
        seen += 1;
        seen <= OPEN_MAX
    });
}

fn forget(core: &Core, id: &str) {
    let key = key_of(core, id);
    let mut open = OPEN.lock().unwrap_or_else(|err| err.into_inner());
    open.retain(|(held, _)| *held != key);
}

/// Somebody else is about to be the person: a shared playlist they open too is
/// not drawn with the last one's rights and heart.
pub(crate) fn forget_pages(core: &Core) {
    let install = key_of(core, "");
    let mut open = OPEN.lock().unwrap_or_else(|err| err.into_inner());
    open.retain(|(held, _)| !held.starts_with(&install));
}

/// The counted bytes of every open playlist (`NzCore::memory`'s playlist line).
pub fn memory_bytes() -> u64 {
    let open = OPEN.lock().unwrap_or_else(|err| err.into_inner());
    open.iter()
        .map(|(_, playlist)| playlist.memory_bytes())
        .sum()
}

/// How many pages are open right now (the LRU's own invariant: ≤ [`OPEN_MAX`]
/// per install). A test's assertion, and what a diagnostic screen would print.
pub fn open_pages() -> usize {
    let open = OPEN.lock().unwrap_or_else(|err| err.into_inner());
    open.len()
}

/// `base`'s rows in `order`'s order (by key), or `None` when the two do not
/// hold the same titles — an order made on another list.
fn permuted(base: &[Arc<Row>], order: &Rows) -> Option<Vec<Arc<Row>>> {
    if base.len() != order.len() {
        return None;
    }
    let mut by_key: std::collections::HashMap<&str, std::collections::VecDeque<&Arc<Row>>> =
        std::collections::HashMap::new();
    for row in base {
        by_key.entry(row.key.as_str()).or_default().push_back(row);
    }
    let mut out = Vec::with_capacity(order.len());
    for row in order.iter() {
        out.push(by_key.get_mut(row.key.as_str())?.pop_front()?.clone());
    }
    Some(out)
}

/// `added` at the place `at` of `rows`, or at their end.
fn put_in(rows: &mut Vec<Arc<Row>>, at: Option<usize>, added: &[Arc<Row>]) {
    let at = at.unwrap_or(rows.len()).min(rows.len());
    rows.splice(at..at, added.iter().cloned());
}

/// The playlist a write is about, or the cause the screen prints.
fn open_state(core: &Core, id: &str) -> Result<Arc<Playlist>, CoreError> {
    held(core, id).ok_or_else(|| CoreError::Invalid {
        detail: "cette playlist n'est plus ouverte".to_owned(),
    })
}

/// What the membership calls share: adopt the answer, or turn the refusal into
/// what the sheet draws (a `409` says which half moved, a `403` that the right
/// is gone — `PlaylistMembersSheet.svelte#handle`).
async fn finish_members(
    core: &Core,
    id: &str,
    state: &Arc<Playlist>,
    answer: Result<wire::MemberAnswer, wire::Failure>,
) -> Result<MembersWrite, CoreError> {
    match answer {
        Ok(answer) => {
            adopt_members(state, &answer);
            Ok(answer_with(state, None, false))
        }
        Err(failure) => {
            if let Some(scope) = failure.conflict {
                resync(core, state, scope).await?;
                return Ok(answer_with(state, Some(scope), false));
            }
            if matches!(failure.cause, CoreError::Server { status: 403, .. }) {
                // The right went away under the sheet: one small GET says what the
                // caller may do now, and the sheet closes itself.
                if let Ok(answer) = wire::read_members(core, id).await {
                    adopt_members(state, &answer);
                }
                return Ok(answer_with(state, None, true));
            }
            Err(failure.cause)
        }
    }
}

/// One re-read of the scope the server named — the SPA's `resyncOnce`, with no
/// replay and no merge: what the server holds becomes what the screen shows.
async fn resync(core: &Core, state: &Arc<Playlist>, scope: ConflictScope) -> Result<(), CoreError> {
    let id = state.id();
    match scope {
        ConflictScope::Content => {
            state.adopt(read_data(core, &id).await?);
        }
        ConflictScope::Members => {
            let answer = wire::read_members(core, &id).await.map_err(cause_of)?;
            adopt_members(state, &answer);
        }
    }
    Ok(())
}

/// Which writes of the queue a refused request takes back with it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Queue {
    /// The request was the oldest queued write's (an append, a remove).
    Front,
    /// The request was not a queued write (an order, a name): all of them go.
    All,
}

/// `Playlist.svelte#failed` for every refusal but a `409`: the confirmed list
/// comes back and the queue is dropped, then what the cause calls for
/// ([`Refusal`]) — so what the core holds ends equal to what the server holds.
/// Answers the cause, for the screen to print.
async fn refused(core: &Core, state: &Arc<Playlist>, cause: CoreError, queue: Queue) -> CoreError {
    let id = state.id();
    let plan = Refusal::of(&cause);
    tracing::debug!(?plan, kind = cause.kind(), "a playlist write was refused");
    match queue {
        Queue::Front => state.abandon(),
        Queue::All => state.abandon_all(),
    }
    match plan {
        Refusal::Gone => {
            // `markGone`: out of every list now, and the lists refetch.
            forget(core, &id);
            core.forget_playlist_locally(&id);
            core.invalidate_playlists();
        }
        Refusal::Forbidden => {
            state.restore();
            // `onForbidden` → `resyncOnce(members)`: one small GET says what the
            // person may do now (the page stops offering the edits).
            if let Ok(answer) = wire::read_members(core, &id).await {
                adopt_members(state, &answer);
            }
        }
        Refusal::Offline => state.restore(),
        Refusal::Refused => {
            state.restore();
            // The write may have landed: ONE read takes the truth.
            if let Ok(data) = read_data(core, &id).await {
                state.adopt(data);
            }
        }
    }
    cause
}

/// The answer of a queued write that will never be sent ([`Dead`]).
fn dead_write(state: &Arc<Playlist>, dead: Dead) -> Result<Write, CoreError> {
    match dead {
        Dead::Dropped => Err(dropped_write()),
        // The fresh read already took the truth: the screen says the list moved.
        Dead::Moved => Ok(Write {
            data: state.data(),
            conflict: Some(ConflictScope::Content),
        }),
    }
}

// -- the suggestions, once per playlist per session ---------------------------

/// The answer a suggestions request in flight shares (`recsInflight`).
type RecsAnswer = Option<Result<Vec<Row>, CoreError>>;

/// What the session keeps of one playlist's suggestions (`recsCache`,
/// `recsInflight`, `recsStale`).
enum RecsEntry {
    Kept(Vec<Row>),
    Flight(tokio::sync::watch::Receiver<RecsAnswer>),
}

#[derive(Default)]
struct RecsMemo {
    /// Oldest first; at most [`RECS_KEPT`] playlists.
    entries: Vec<(String, RecsEntry)>,
    /// Asked while an add or a remove dropped them: that answer is not kept.
    stale: std::collections::HashSet<String>,
}

/// How many playlists' suggestions a session keeps (12 rows each).
const RECS_KEPT: usize = 64;

static RECS: Mutex<Option<RecsMemo>> = Mutex::new(None);

fn recs_memo() -> std::sync::MutexGuard<'static, Option<RecsMemo>> {
    RECS.lock().unwrap_or_else(|err| err.into_inner())
}

/// `"<data dir>|<account>|<playlist>"`: another account never reads them.
fn recs_key(core: &Core, id: &str) -> Option<String> {
    let me = core.me()?;
    Some(format!(
        "{}|{}|{id}",
        core.config().data_dir.display(),
        me.user.id.as_str()
    ))
}

enum RecsStep {
    Kept(Vec<Row>),
    Wait(tokio::sync::watch::Receiver<RecsAnswer>),
    /// This caller sends the request; `Some` shares its answer.
    Fetch(Option<tokio::sync::watch::Sender<RecsAnswer>>),
}

fn recs_step(key: &str) -> RecsStep {
    let mut guard = recs_memo();
    let memo = guard.get_or_insert_with(RecsMemo::default);
    match memo.entries.iter().find(|(held, _)| held == key) {
        Some((_, RecsEntry::Kept(rows))) => return RecsStep::Kept(rows.clone()),
        Some((_, RecsEntry::Flight(answer))) => return RecsStep::Wait(answer.clone()),
        None => {}
    }
    // This answer will be the fresh one.
    memo.stale.remove(key);
    let (sender, answer) = tokio::sync::watch::channel(None);
    memo.entries
        .push((key.to_owned(), RecsEntry::Flight(answer)));
    if memo.entries.len() > RECS_KEPT {
        memo.entries.remove(0);
    }
    RecsStep::Fetch(Some(sender))
}

fn recs_landed(key: &str, answer: &Result<Vec<Row>, CoreError>) {
    let mut guard = recs_memo();
    let memo = guard.get_or_insert_with(RecsMemo::default);
    memo.entries.retain(|(held, _)| held != key);
    if let Ok(rows) = answer
        && !memo.stale.contains(key)
    {
        memo.entries
            .push((key.to_owned(), RecsEntry::Kept(rows.clone())));
    }
}

/// A request in flight whose sender went away (its future was dropped): its
/// entry goes, so the next caller asks.
fn recs_abandoned(key: &str) {
    let mut guard = recs_memo();
    let memo = guard.get_or_insert_with(RecsMemo::default);
    memo.entries.retain(|(held, entry)| {
        held != key || !matches!(entry, RecsEntry::Flight(answer) if answer.has_changed().is_err())
    });
}

/// `forgetRecommendations(id)`: an add or a remove changed what they were
/// computed from; the next open asks again, and an answer already on its way
/// is not kept.
fn forget_recommendations(core: &Core, id: &str) {
    let Some(key) = recs_key(core, id) else {
        return;
    };
    let mut guard = recs_memo();
    let memo = guard.get_or_insert_with(RecsMemo::default);
    memo.entries
        .retain(|(held, entry)| held != &key || matches!(entry, RecsEntry::Flight(_)));
    memo.stale.insert(key);
}

/// The state's suggestions after their read: `Ready` with the rows, or `Failed`
/// (the screen's « Réessayer »).
fn settle_recommendations(
    state: &Arc<Playlist>,
    answer: Result<Vec<Row>, CoreError>,
) -> Result<Recommendations, CoreError> {
    match answer {
        Ok(rows) => {
            let answer = Recommendations {
                state: RecState::Ready,
                rows,
            };
            *state
                .recommendations
                .write()
                .unwrap_or_else(|err| err.into_inner()) = answer.clone();
            state.bump();
            Ok(answer)
        }
        Err(cause) => {
            let mut held = state
                .recommendations
                .write()
                .unwrap_or_else(|err| err.into_inner());
            held.state = RecState::Failed;
            drop(held);
            state.bump();
            Err(cause)
        }
    }
}

/// A 404 on a delete or a leave: the list was already gone.
fn is_gone<T>(answer: &Result<T, CoreError>) -> bool {
    matches!(answer, Err(CoreError::Server { status: 404, .. }))
}

/// The last status read of the import on screen: what a save answers, as
/// « saving », until the poll reads the next one.
static LAST_IMPORT: Mutex<Option<ImportStatus>> = Mutex::new(None);

fn remember_import(status: &ImportStatus) {
    *LAST_IMPORT.lock().unwrap_or_else(|err| err.into_inner()) = Some(status.clone());
}

/// `{ ...job, state: "saving" }`: the job as last read, now saving.
fn saving_import(job: &str) -> ImportStatus {
    let last = LAST_IMPORT
        .lock()
        .unwrap_or_else(|err| err.into_inner())
        .clone()
        .filter(|status| status.id == job);
    ImportStatus {
        state: "saving".to_owned(),
        error: None,
        ..last.unwrap_or_else(|| ImportStatus {
            id: job.to_owned(),
            ..ImportStatus::default()
        })
    }
}

/// `Import.svelte#onSaved`: a kept import is a new playlist in every list.
fn saved_import(core: &Core, status: &ImportStatus) {
    if status.state == "saved" {
        core.invalidate_playlists();
    }
}

/// The page as the server has it, its heart as the person left it: one tapped
/// (or whose import ended) while the page flew knows better, and one whose
/// playlist is still being imported is lit.
async fn read_data(core: &Core, id: &str) -> Result<Data, CoreError> {
    let star = core.edits().mark(PLAYLIST_STAR, id);
    let page = wire::read_page(core, id).await.map_err(cause_of)?;
    core.playlist_heard_of(id, page.resume.as_ref());
    let mut data = wire::data(page);
    let served = data.meta.is_favorite;
    data.meta.is_favorite = core
        .tapped_star(&star, "playlist", id, served)
        .unwrap_or(served || core.heart_pending(id));
    Ok(data)
}

fn cause_of(failure: wire::Failure) -> CoreError {
    failure.cause
}

fn adopt_members(state: &Arc<Playlist>, answer: &wire::MemberAnswer) {
    if !answer.members.is_empty() || answer.members_version != 0 {
        *state.members.write().unwrap_or_else(|err| err.into_inner()) = answer.members.clone();
    }
    {
        let mut meta = state.meta.write().unwrap_or_else(|err| err.into_inner());
        if answer.members_version != 0 {
            meta.members_version = answer.members_version;
        }
    }
    if let Some(role) = answer.role {
        *state.role.write().unwrap_or_else(|err| err.into_inner()) = role;
    }
    if answer.has_access {
        *state.access.write().unwrap_or_else(|err| err.into_inner()) = Access {
            editable: answer.can_edit,
            can_manage: answer.can_manage,
            admin: answer.admin,
        };
    }
    state.bump();
}

fn answer_with(
    state: &Arc<Playlist>,
    conflict: Option<ConflictScope>,
    denied: bool,
) -> MembersWrite {
    let access = *state.access.read().unwrap_or_else(|err| err.into_inner());
    MembersWrite {
        members: state
            .members
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone(),
        members_version: state.members_version(),
        role: *state.role.read().unwrap_or_else(|err| err.into_inner()),
        can_edit: access.editable,
        can_manage: access.can_manage,
        admin: access.admin,
        conflict,
        denied,
    }
}

impl Core {
    /// The playlist this device already has on disk for `id`, and nothing else:
    /// **0 requests**. This is what a warm visit paints before a socket opens
    /// (`nz-api` kept the answer to `/playlist/<id>`, `lib/apicache.js`'s rule).
    pub fn cached_playlist(&self, id: &str) -> Option<Data> {
        if let Some(state) = held(self, id) {
            return Some(state.data());
        }
        let page = wire::cached_page(self, id)?;
        let mut data = wire::data(page);
        data.meta.is_favorite |= self.heart_pending(id);
        adopt(self, Arc::new(Playlist::new(data.clone())));
        Some(data)
    }

    /// `GET /api/playlist/<id>` — the whole page in ONE request (a 4 000-row
    /// playlist is not a page loop), on the `User` lane, counted under
    /// [`TAG_PLAYLIST`].
    ///
    /// While it flies, every write on this page waits for it (the SPA's
    /// `readyPromise`): an edit made on the kept copy is sent with the version
    /// this answer carries, and the person's pending edits are replayed on it.
    pub async fn playlist(&self, id: &str) -> Result<Data, CoreError> {
        let held_state = held(self, id);
        let reading = held_state.as_ref().map(|state| state.reading());
        let data = read_data(self, id).await?;
        let answer = match held(self, id).or(held_state.clone()) {
            Some(state) => {
                state.adopt(data);
                let answer = state.data();
                adopt(self, state);
                answer
            }
            None => {
                adopt(self, Arc::new(Playlist::new(data.clone())));
                data
            }
        };
        drop(reading);
        Ok(answer)
    }

    /// `GET /api/playlist/<id>/recommendations?limit=` — the bottom of the page,
    /// asked AFTER the list is on screen (the SPA's own beat): ONE request per
    /// playlist per session (`Playlist.svelte`'s `recsCache`), shared by a
    /// second open while it flies (`recsInflight`). An add or a remove on that
    /// playlist drops the kept answer, so the next open asks again
    /// (`forgetRecommendations`); a failure is never kept.
    pub async fn playlist_recommendations(
        &self,
        id: &str,
        limit: u32,
    ) -> Result<Recommendations, CoreError> {
        let state = open_state(self, id)?;
        let limit = limit.clamp(1, 20);
        let key = recs_key(self, id);
        loop {
            let step = key
                .as_deref()
                .map(recs_step)
                .unwrap_or(RecsStep::Fetch(None));
            match step {
                RecsStep::Kept(rows) => {
                    let answer = Recommendations {
                        state: RecState::Ready,
                        rows,
                    };
                    *state
                        .recommendations
                        .write()
                        .unwrap_or_else(|err| err.into_inner()) = answer.clone();
                    state.bump();
                    return Ok(answer);
                }
                RecsStep::Wait(mut flight) => {
                    {
                        let mut held = state
                            .recommendations
                            .write()
                            .unwrap_or_else(|err| err.into_inner());
                        held.state = RecState::Loading;
                    }
                    let got = flight
                        .wait_for(Option::is_some)
                        .await
                        .ok()
                        .and_then(|answer| answer.clone());
                    match got {
                        Some(answer) => {
                            return settle_recommendations(&state, answer);
                        }
                        // The request died with the screen that sent it: ask again.
                        None => {
                            if let Some(key) = key.as_deref() {
                                recs_abandoned(key);
                            }
                            continue;
                        }
                    }
                }
                RecsStep::Fetch(sender) => {
                    {
                        let mut held = state
                            .recommendations
                            .write()
                            .unwrap_or_else(|err| err.into_inner());
                        held.state = RecState::Loading;
                    }
                    let answer = wire::read_recommendations(self, id, limit)
                        .await
                        .map_err(|failure| failure.cause);
                    if let (Some(key), Some(sender)) = (key.as_deref(), sender) {
                        recs_landed(key, &answer);
                        let _ = sender.send(Some(answer.clone()));
                    }
                    return settle_recommendations(&state, answer);
                }
            }
        }
    }

    /// The state of the open playlist, for a lot that needs its counters (a test
    /// and MB9's own measurements; nothing on a screen calls it).
    pub fn playlist_state(&self, id: &str) -> Option<Arc<Playlist>> {
        held(self, id)
    }

    /// The reorder's FIRST beat: the rows move now, in memory, and nothing is
    /// sent (`Playlist.svelte#reorder`). The screen swaps its handle for the new
    /// order, so the drag answers in the frame.
    pub fn playlist_move(&self, id: &str, from: u32, to: u32) -> Result<Order, CoreError> {
        let state = open_state(self, id)?;
        if !state.data().editable {
            return Err(CoreError::Server {
                status: 403,
                detail: "lecture seule".to_owned(),
            });
        }
        let rows = state.move_row(from, to);
        Ok(Order {
            rows,
            version: state.version(),
            conflict: None,
        })
    }

    /// The reorder's SECOND beat: ONE `PUT /api/playlist/<id>/order` carrying the
    /// version the screen had. A `409` drops the order, re-reads the page once
    /// (never a replay) and answers the server's order with the cause
    /// (`Playlist.svelte#onConflict`); any other refusal goes through
    /// [`refused`] (`#failed`).
    pub async fn playlist_save_order(&self, id: &str) -> Result<Order, CoreError> {
        let state = open_state(self, id)?;
        let session = self.session_mark();
        state.ready().await;
        self.still(&session)?;
        // Nothing moved since the last order left (a remove took it with it,
        // or none was made): nothing to send (`queueOrder` with no
        // `pendingOrder`).
        if !state.unsaved_order.swap(false, Ordering::SeqCst) {
            return Ok(Order {
                rows: state.rows(),
                version: state.version(),
                conflict: None,
            });
        }
        let sent = state.rows();
        let refs: Vec<String> = sent.iter().map(|row| row.id.clone()).collect();
        if refs.is_empty() {
            return Err(CoreError::Invalid {
                detail: "aucun ordre à enregistrer".to_owned(),
            });
        }
        match wire::put_order(self, id, &refs, state.version()).await {
            Ok(counters) => {
                state.adopt_counters(counters.version, None);
                state.landed_order(&sent);
                Ok(Order {
                    rows: state.rows(),
                    version: state.version(),
                    conflict: None,
                })
            }
            Err(failure) => match failure.conflict {
                Some(scope) => {
                    // One re-read of the scope the server named; the order it holds
                    // replaces ours, and the person drags again from the truth.
                    // What was queued behind it named rows of a list that is gone.
                    state.abandon_all();
                    if let Err(cause) = resync(self, &state, scope).await {
                        state.restore();
                        return Err(cause);
                    }
                    Ok(Order {
                        rows: state.rows(),
                        version: state.version(),
                        conflict: Some(scope),
                    })
                }
                None => Err(refused(self, &state, failure.cause, Queue::All).await),
            },
        }
    }

    /// Appends `added` to the rows NOW, in memory, and remembers how to undo it
    /// (`Playlist.svelte#onAdded`'s instant half). Answers the new order; nothing
    /// is sent.
    pub fn playlist_append(&self, id: &str, added: &[Row]) -> Result<Order, CoreError> {
        self.playlist_put(id, added, None)
    }

    /// The same at the place `at`: a removal undone, the title back exactly
    /// where it was. [`Core::playlist_save_append`] sends it like any add.
    pub fn playlist_put(
        &self,
        id: &str,
        added: &[Row],
        at: Option<u32>,
    ) -> Result<Order, CoreError> {
        let state = open_state(self, id)?;
        if added.is_empty() {
            return Err(CoreError::Invalid {
                detail: "aucun titre à ajouter".to_owned(),
            });
        }
        let mut rows = state.rows().edited();
        let at = at.map(|at| (at as usize).min(rows.len()));
        let added: Vec<Arc<Row>> = added.iter().cloned().map(Arc::new).collect();
        put_in(&mut rows, at, &added);
        state.set_rows(rows.into());
        state.remember_undo(Undo::Appended { at, rows: added });
        // `addRecommendation` / `addAllRecommendations`: the suggestions were
        // computed without these titles.
        forget_recommendations(self, id);
        Ok(Order {
            rows: state.rows(),
            version: state.version(),
            conflict: None,
        })
    }

    /// `POST /api/playlist/<id>/tracks` — the appended rows in ONE request; a
    /// `409` re-reads the page, any other refusal goes through [`refused`].
    pub async fn playlist_save_append(&self, id: &str) -> Result<Write, CoreError> {
        let state = open_state(self, id)?;
        let session = self.session_mark();
        state.ready().await;
        self.still(&session)?;
        if let Some(dead) = state.take_dropped() {
            return dead_write(&state, dead);
        }
        let (at, appended) = state.appended_rows();
        let appended: Vec<String> = appended.iter().map(|row| row.id.clone()).collect();
        if appended.is_empty() {
            return Err(CoreError::Invalid {
                detail: "aucun titre à ajouter".to_owned(),
            });
        }
        match wire::post_tracks(self, id, &appended, state.version(), at).await {
            Ok(counters) => {
                state.adopt_counters(counters.version, counters.nb_tracks);
                state.landed();
                // `onAdded` → `invalidatePlaylists()` and `forgetRecommendations`.
                self.invalidate_playlists();
                forget_recommendations(self, id);
                Ok(Write {
                    data: state.data(),
                    conflict: None,
                })
            }
            Err(failure) => self.write_failed(&state, failure).await,
        }
    }

    /// Removes the rows at `indexes` NOW, in memory, and remembers them
    /// (`#removeAt`'s instant half). The indexes are the caller's VISIBLE
    /// positions, which is what the server maps onto its stored rows.
    pub fn playlist_cut(&self, id: &str, indexes: &[u32]) -> Result<Order, CoreError> {
        let state = open_state(self, id)?;
        if indexes.is_empty() {
            return Err(CoreError::Invalid {
                detail: "aucun titre à retirer".to_owned(),
            });
        }
        let before = state.rows();
        let mut sorted: Vec<usize> = indexes
            .iter()
            .map(|index| *index as usize)
            .filter(|index| *index < before.len())
            .collect();
        sorted.sort_unstable();
        sorted.dedup();
        if sorted.is_empty() {
            return Err(CoreError::Invalid {
                detail: "aucun titre à retirer".to_owned(),
            });
        }
        let removed: Vec<(usize, Arc<Row>)> = sorted
            .iter()
            .map(|index| (*index, Arc::clone(&before.0[*index])))
            .collect();
        let mut rows = before.edited();
        for index in sorted.iter().rev() {
            rows.remove(*index);
        }
        // `queueOrder()` before the remove: a move still in its debounce is
        // sent first, in the order the person saw when they tapped.
        let order = state
            .unsaved_order
            .swap(false, Ordering::SeqCst)
            .then(|| before.clone());
        state.set_rows(rows.into());
        state.remember_undo(Undo::Cut { removed, order });
        // `removeAt` → `forgetRecommendations`: they were computed with it.
        forget_recommendations(self, id);
        Ok(Order {
            rows: state.rows(),
            version: state.version(),
            conflict: None,
        })
    }

    /// `DELETE /api/playlist/<id>/tracks` — one request for those indexes; a
    /// `409` re-reads the page, any other refusal goes through [`refused`].
    pub async fn playlist_save_cut(&self, id: &str, indexes: &[u32]) -> Result<Write, CoreError> {
        let state = open_state(self, id)?;
        let session = self.session_mark();
        state.ready().await;
        self.still(&session)?;
        if let Some(dead) = state.take_dropped() {
            return dead_write(&state, dead);
        }
        // A fresh read that landed since the instant half replayed the cut where
        // its rows still are (the same indexes), or dropped it (`Dead::Moved`).
        let mut sorted: Vec<usize> = indexes.iter().map(|index| *index as usize).collect();
        sorted.sort_unstable();
        sorted.dedup();
        if sorted.is_empty() {
            return Err(CoreError::Invalid {
                detail: "aucun titre à retirer".to_owned(),
            });
        }
        // The order a move left unsent leaves first, in its own `PUT`: the
        // index below names a row of THAT order.
        if let Some(order) = state.take_queued_order() {
            let refs: Vec<String> = order.iter().map(|row| row.id.clone()).collect();
            match wire::put_order(self, id, &refs, state.version()).await {
                Ok(counters) => {
                    state.adopt_counters(counters.version, None);
                    state.landed_order(&order);
                }
                // Refused: the cut it carried is refused with it (the web's
                // queue drops what was behind a failed write).
                Err(failure) => return self.write_failed(&state, failure).await,
            }
            self.still(&session)?;
        }
        match wire::delete_indexes(self, id, &sorted, state.version()).await {
            Ok(counters) => {
                state.adopt_counters(counters.version, counters.nb_tracks);
                state.landed();
                // `removeAt` → `invalidatePlaylists()`: the lists' track counts follow.
                self.invalidate_playlists();
                Ok(Write {
                    data: state.data(),
                    conflict: None,
                })
            }
            Err(failure) => self.write_failed(&state, failure).await,
        }
    }

    /// A refused append or remove: a `409` drops the queue and re-reads the
    /// scope the server named (`#onConflict`); any other cause is [`refused`].
    async fn write_failed(
        &self,
        state: &Arc<Playlist>,
        failure: wire::Failure,
    ) -> Result<Write, CoreError> {
        match failure.conflict {
            Some(scope) => {
                // The server's page replaces ours: what was queued behind this
                // write named rows of a list that is gone.
                state.abandon();
                if let Err(cause) = resync(self, state, scope).await {
                    state.restore();
                    return Err(cause);
                }
                Ok(Write {
                    data: state.data(),
                    conflict: Some(scope),
                })
            }
            None => Err(refused(self, state, failure.cause, Queue::Front).await),
        }
    }

    /// « Mélanger l'ordre des titres »: `POST /api/playlist/<id>/shuffle`, ONE
    /// request whatever the length, the order drawn by the server. `undo` is
    /// what the draw answered ([`Shuffled::undo`]): sent back, it puts the exact
    /// former order back. A move left unsaved leaves first, like before a
    /// removal; the writes queued behind are replayed on the new order.
    pub async fn playlist_shuffle(
        &self,
        id: &str,
        undo: Option<u64>,
    ) -> Result<Shuffled, CoreError> {
        let state = open_state(self, id)?;
        let session = self.session_mark();
        let saved = self.playlist_save_order(id).await?;
        self.still(&session)?;
        if saved.conflict.is_some() {
            return Ok(Shuffled {
                order: saved,
                undo: None,
            });
        }
        let conflict = match wire::shuffle(self, id, state.version(), undo).await {
            Ok(answer) => {
                let base = state.confirmed();
                let rows: Option<Vec<Arc<Row>>> = (answer.order.len() == base.len())
                    .then(|| {
                        let place = |old: &u32| base.0.get(*old as usize).map(Arc::clone);
                        answer.order.iter().map(place).collect()
                    })
                    .flatten();
                match rows {
                    Some(rows) => {
                        let rows = Rows::from(rows);
                        state.adopt_counters(answer.version, None);
                        let shown = state.rebase(&rows);
                        state.set_confirmed(rows);
                        state.set_rows(shown);
                    }
                    // Not the list this device holds: the server's, in one read.
                    None => resync(self, &state, ConflictScope::Content).await?,
                }
                self.playlist_order_drawn(id, &state.left_before, undo.is_some());
                self.invalidate_playlists(); // a list's cover follows its first titles
                return Ok(Shuffled {
                    order: Order {
                        rows: state.rows(),
                        version: state.version(),
                        conflict: None,
                    },
                    undo: answer.undo,
                });
            }
            Err(failure) => match failure.conflict {
                Some(scope) => scope,
                None => return Err(refused(self, &state, failure.cause, Queue::All).await),
            },
        };
        state.abandon_all();
        if let Err(cause) = resync(self, &state, conflict).await {
            state.restore();
            return Err(cause);
        }
        Ok(Shuffled {
            order: Order {
                rows: state.rows(),
                version: state.version(),
                conflict: Some(conflict),
            },
            undo: None,
        })
    }

    /// The rows of an open playlist, as they stand in memory: **0 requests**.
    /// What a screen asks after a write it does not own (a failed save that put
    /// the list back).
    pub fn playlist_rows(&self, id: &str) -> Option<Rows> {
        held(self, id).map(|state| state.rows())
    }

    /// `PATCH /api/playlist/<id>` — the title and/or the description, optimistic
    /// and version-guarded (`Playlist.svelte#saveMeta`). It waits for a page
    /// read in flight and carries ITS version (row 26).
    pub async fn playlist_edit(
        &self,
        id: &str,
        title: Option<String>,
        description: Option<String>,
    ) -> Result<Write, CoreError> {
        let state = open_state(self, id)?;
        let title_text = title.as_deref().map(str::trim);
        if let Some(title) = title_text
            && (title.is_empty() || title.chars().count() > TEXT_MAX)
        {
            return Err(CoreError::Invalid {
                detail: "nom ou description invalide".to_owned(),
            });
        }
        if let Some(description) = description.as_deref()
            && description.trim().chars().count() > TEXT_MAX
        {
            return Err(CoreError::Invalid {
                detail: "nom ou description invalide".to_owned(),
            });
        }
        // `enqueue` awaits `readyPromise`: the fresh copy first, so the PATCH
        // carries its version and the name is not overwritten by its answer.
        let session = self.session_mark();
        state.ready().await;
        self.still(&session)?;
        let previous = state.meta();
        {
            let mut meta = state.meta.write().unwrap_or_else(|err| err.into_inner());
            if let Some(title) = title_text {
                meta.title = title.to_owned();
            }
            if let Some(description) = description.as_deref() {
                meta.description = description.trim().to_owned();
            }
        }
        state.bump();
        let description_text = description.as_deref().map(str::trim);
        match wire::patch_meta(self, id, title_text, description_text, previous.version).await {
            Ok(counters) => {
                state.adopt_counters(counters.version, None);
                // `saveMeta` → `invalidatePlaylists()`: every list shows the name.
                self.invalidate_playlists();
                Ok(Write {
                    data: state.data(),
                    conflict: None,
                })
            }
            Err(failure) => match failure.conflict {
                Some(scope) => {
                    // `onConflict` → `dropQueue()`: nothing queued is replayed.
                    state.abandon_all();
                    resync(self, &state, scope).await?;
                    Ok(Write {
                        data: state.data(),
                        conflict: Some(scope),
                    })
                }
                None => {
                    *state.meta.write().unwrap_or_else(|err| err.into_inner()) = previous;
                    state.bump();
                    Err(refused(self, &state, failure.cause, Queue::All).await)
                }
            },
        }
    }

    /// `DELETE /api/playlist/<id>` — terminal, no version (`#deletePlaylist`).
    pub async fn playlist_delete(&self, id: &str) -> Result<(), CoreError> {
        let answer = wire::delete_playlist(self, id).await.map_err(cause_of);
        // `deletePlaylist`: gone (or already gone, 404) → the lists refetch.
        if answer.is_ok() || is_gone(&answer) {
            self.invalidate_playlists();
        }
        answer?;
        forget(self, id);
        Ok(())
    }

    /// `POST /api/playlist/<id>/leave` — stop being a member; the owner cannot.
    pub async fn playlist_leave(&self, id: &str) -> Result<(), CoreError> {
        let answer = wire::leave_playlist(self, id).await.map_err(cause_of);
        // `leavePlaylist` / `onLeft`: the list is no longer the person's.
        if answer.is_ok() || is_gone(&answer) {
            self.invalidate_playlists();
        }
        answer?;
        forget(self, id);
        Ok(())
    }

    /// `GET /api/playlist/<id>/members` — who is on it and what the caller may
    /// do. One request; the sheet paints the page's own list until then.
    pub async fn playlist_members(&self, id: &str) -> Result<MembersWrite, CoreError> {
        let state = open_state(self, id)?;
        let answer = wire::read_members(self, id).await;
        finish_members(self, id, &state, answer).await
    }

    /// `POST /api/playlist/<id>/members` — invite one EXACT account name.
    pub async fn playlist_invite(
        &self,
        id: &str,
        username: &str,
        role: Role,
    ) -> Result<MembersWrite, CoreError> {
        let state = open_state(self, id)?;
        let name = username.trim();
        if name.is_empty() {
            return Err(CoreError::Invalid {
                detail: "indique un nom d'utilisateur".to_owned(),
            });
        }
        let answer = wire::post_member(self, id, name, role, Some(state.members_version())).await;
        finish_members(self, id, &state, answer).await
    }

    /// `PATCH /api/playlist/<id>/members/<user>` — change somebody's role.
    pub async fn playlist_set_role(
        &self,
        id: &str,
        user_id: &str,
        role: Role,
    ) -> Result<MembersWrite, CoreError> {
        let state = open_state(self, id)?;
        let answer =
            wire::patch_member(self, id, user_id, role, Some(state.members_version())).await;
        finish_members(self, id, &state, answer).await
    }

    /// `DELETE /api/playlist/<id>/members/<user>` — remove somebody.
    pub async fn playlist_remove_member(
        &self,
        id: &str,
        user_id: &str,
    ) -> Result<MembersWrite, CoreError> {
        let state = open_state(self, id)?;
        let answer = wire::delete_member(self, id, user_id, Some(state.members_version())).await;
        finish_members(self, id, &state, answer).await
    }

    /// `GET /api/playlist/<id>/version` — the live probe of a shared list
    /// (`Playlist.svelte#probe`): a few bytes, on the background lane so a
    /// tapped track never waits behind it, and never served from the disk.
    pub async fn playlist_version(&self, id: &str) -> Result<VersionProbe, CoreError> {
        wire::read_version(self, id).await.map_err(cause_of)
    }

    /// `GET /api/playlist/<id>/share` — the live public link, if any.
    pub async fn playlist_share(&self, id: &str) -> Result<Option<ShareLink>, CoreError> {
        wire::read_share(self, id).await.map_err(cause_of)
    }

    /// `POST /api/playlist/<id>/share` — mint the link (or hand back the live
    /// one; one per playlist is enough).
    pub async fn playlist_create_share(
        &self,
        id: &str,
        ttl_s: Option<u32>,
    ) -> Result<ShareLink, CoreError> {
        wire::create_share(self, id, ttl_s).await.map_err(cause_of)
    }

    /// `DELETE /api/playlist/<id>/share` — dead on the very next public request.
    pub async fn playlist_revoke_share(&self, id: &str) -> Result<(), CoreError> {
        wire::revoke_share(self, id).await.map_err(cause_of)
    }

    /// `GET /api/export/formats` — what this server can produce (ffmpeg may be
    /// missing, so the list is the server's, never a constant).
    pub async fn export_formats(&self) -> Result<ExportFormats, CoreError> {
        wire::read_formats(self).await.map_err(cause_of)
    }

    /// `GET /api/services` — the linked services and the list formats.
    pub async fn export_services(&self) -> Result<Services, CoreError> {
        wire::read_services(self).await.map_err(cause_of)
    }

    /// `POST /api/services/<service>/export` — match the list on the other
    /// service and create it there; the job is followed by [`Self::export_job`].
    pub async fn export_to_service(
        &self,
        service: &str,
        kind: &str,
        id: &str,
        name: &str,
        public: bool,
    ) -> Result<String, CoreError> {
        wire::start_export(self, service, kind, id, name, public)
            .await
            .map_err(cause_of)
    }

    /// `GET /api/services/export/<job>` — one poll.
    pub async fn export_job(&self, job: &str) -> Result<ExportJob, CoreError> {
        wire::read_export_job(self, job).await.map_err(cause_of)
    }

    /// `GET /api/services/list/<kind>/<id>?fmt=` — the LIST file (CSV, XSPF,
    /// plain text), small enough to hand to the share sheet as text.
    pub async fn export_list_file(
        &self,
        kind: &str,
        id: &str,
        fmt: &str,
    ) -> Result<String, CoreError> {
        wire::read_list_file(self, kind, id, fmt)
            .await
            .map_err(cause_of)
    }

    /// `GET /api/export/<kind>/<id>?fmt=` into `destination` — the audio ZIP,
    /// streamed on the `Bulk` lane so an export never competes with what the
    /// person is listening to (rule 1). Answers the bytes written.
    pub async fn export_archive(
        &self,
        kind: &str,
        id: &str,
        fmt: &str,
        destination: std::path::PathBuf,
        cancel: Arc<std::sync::atomic::AtomicBool>,
    ) -> Result<u64, CoreError> {
        wire::download_export(self, kind, id, fmt, destination, cancel)
            .await
            .map_err(cause_of)
    }

    /// `POST /api/import/playlist` — read and match somebody else's shared link
    /// as a server job (rule 2): answers the job's id, never the answer.
    pub async fn playlist_import_start(&self, url: &str) -> Result<String, CoreError> {
        wire::start_import(self, url).await.map_err(cause_of)
    }

    /// `GET /api/import/playlist/<job>` — progress, the per-line causes, and the
    /// items once the read is complete.
    pub async fn playlist_import_status(&self, job: &str) -> Result<ImportStatus, CoreError> {
        let status = wire::read_import(self, job).await.map_err(cause_of)?;
        saved_import(self, &status);
        remember_import(&status);
        Ok(status)
    }

    /// `POST /api/import/playlist/<job>/save` — keep the matched lines as a local
    /// playlist. `keep` names the item indexes, `None` keeps every matched line.
    pub async fn playlist_import_save(
        &self,
        job: &str,
        title: &str,
        keep: Option<Vec<u32>>,
    ) -> Result<ImportStatus, CoreError> {
        wire::save_import(self, job, title, keep)
            .await
            .map_err(cause_of)?;
        // `Import.svelte#keep`: `job = { ...job, state: "saving" }`, then the
        // poll — the next `playlist_import_status` — follows it to « saved »
        // (which invalidates the lists). No read here: it was the poll's second.
        Ok(saving_import(job))
    }

    /// The ids « Télécharger la liste » archives for an open playlist: the
    /// WHOLE list as it stands in memory, never the filtered view on screen
    /// (the web sends `data.tracks`) — **0 requests**. `None` when the page is
    /// not open.
    pub fn playlist_archive_refs(&self, id: &str) -> Option<Vec<String>> {
        held(self, id).map(|state| archive_refs(&state.rows()))
    }

    /// `POST /api/download {ids, why: "bulk"}` — ONE lot of
    /// « Télécharger la liste » (`api.js#download`). Queueing is instant, which
    /// is why it rides the `User` lane: what it QUEUES is the server's
    /// background work (rule 1). More than [`ARCHIVE_LOT`] ids is the caller's
    /// mistake and is refused here rather than silently cut by the server; an
    /// empty lot costs no request.
    pub async fn archive_tracks(&self, ids: &[String]) -> Result<ArchiveLot, CoreError> {
        if ids.is_empty() {
            return Ok(ArchiveLot::default());
        }
        if ids.len() > ARCHIVE_LOT {
            return Err(CoreError::Invalid {
                detail: format!("au plus {ARCHIVE_LOT} titres par envoi"),
            });
        }
        wire::archive(self, ids).await.map_err(cause_of)
    }

    /// `GET /api/shared/playlist/<token>` — the public, read-only page. No
    /// session is needed; the token IS the capability.
    pub async fn shared_playlist(&self, token: &str) -> Result<SharedData, CoreError> {
        wire::read_shared(self, token).await.map_err(cause_of)
    }

    /// The public page this device kept, and nothing else: **0 requests**.
    pub fn cached_shared_playlist(&self, token: &str) -> Option<SharedData> {
        wire::cached_shared(self, token)
    }

    /// « Télécharger » one title of a public page: `HEAD` (a refusal said in
    /// the page's words), then the tagged MP3 written to `destination` on the
    /// `Bulk` lane. Answers the bytes written, or why not and whether
    /// « Réessayer » can help (`publicchain.js#failureText`).
    pub async fn shared_download(
        &self,
        token: &str,
        mid: &str,
        destination: std::path::PathBuf,
        cancel: Arc<std::sync::atomic::AtomicBool>,
    ) -> Result<u64, crate::player::public::PublicFailure> {
        wire::download_shared(self, token, mid, destination, cancel).await
    }
}

#[cfg(test)]
mod tests {
    use super::testing::{PlaylistServer, TRACKS};
    use super::*;

    /// The import job starts at `total = 0` while it reads the link
    /// (`playlist_import.py`), and the progress bar polls `percent()` all
    /// along: it is 0, never a division by zero (a panic, which UniFFI hands
    /// the poll back as an `InternalException` every 800 ms).
    /// « Télécharger la liste » sends the Deezer titles only, by their row ref,
    /// in the list's order (`TrackBrowser.svelte#downloadAll`'s filter): an
    /// upload, a local file or a YouTube fallback is already on the server.
    #[test]
    fn the_archive_refs_are_the_deezer_titles_in_order() {
        let mut rows: Vec<Row> = (1..=5)
            .map(|n| Row::test_row(n, &format!("titre {n}")))
            .collect();
        rows[1].source = "upload".to_owned();
        rows[2].source = "youtube".to_owned();
        rows[3].source = "local".to_owned();
        let mut nameless = Row::test_row(6, "sans id");
        nameless.id = String::new();
        rows.push(nameless);
        assert_eq!(archive_refs(&rows), vec!["1".to_owned(), "5".to_owned()]);
        assert!(archive_refs(&[]).is_empty());
    }

    #[test]
    fn a_job_with_no_total_yet_is_at_zero_percent() {
        let reading = ImportStatus {
            state: "reading".to_owned(),
            ..ImportStatus::default()
        };
        assert_eq!(reading.percent(), 0);
        let export = ExportJob::default();
        assert_eq!(export.percent(), 0);
        let half = ImportStatus {
            total: 4,
            done: 2,
            ..ImportStatus::default()
        };
        assert_eq!(half.percent(), 50);
        let over = ExportJob {
            total: 2,
            done: 3,
            ..ExportJob::default()
        };
        assert_eq!(over.percent(), 100, "never past the end of the bar");
    }

    /// What the screen costs, held to the numbers the lot's PR claims:
    /// **one** request for a 4 000-row page, and the whole tracklist in it.
    #[tokio::test]
    async fn a_four_thousand_row_playlist_opens_with_one_request() {
        let server = PlaylistServer::start(TRACKS);
        let core = server.core("one-request").await;

        let data = core.playlist(server.id()).await.expect("the page");
        assert_eq!(data.rows.len(), TRACKS);
        assert_eq!(data.meta.nb_tracks, TRACKS as u32);
        assert_eq!(data.role, Role::Owner);
        assert!(data.editable);
        assert_eq!(
            server.gets(&server.path()),
            1,
            "a 4 000-row playlist is ONE request, never a page loop"
        );
        assert_eq!(data.rows[0].title, "Titre 0");
        assert_eq!(data.rows[0].position, 0);
        assert_eq!(data.rows[TRACKS - 1].position, (TRACKS - 1) as u32);

        // The meter is the core's own answer: one request, the server's bytes.
        let stats: Vec<_> = core
            .stats()
            .into_iter()
            .filter(|row| row.tag == TAG_PLAYLIST)
            .collect();
        assert_eq!(stats.len(), 1, "one tag, one row");
        assert_eq!(stats[0].requests, 1);
        assert!(
            stats[0].bytes_in > 4_000 * 100,
            "a 4 000-row page carries its rows: {} bytes",
            stats[0].bytes_in
        );
    }

    /// The open page is kept in memory: a second read costs one request (the
    /// SPA re-reads too), and the warm copy on disk costs none.
    #[tokio::test]
    async fn the_page_is_kept_on_disk_and_reads_warm_with_no_request() {
        let server = PlaylistServer::start(64);
        let core = server.core("warm").await;
        core.playlist(server.id()).await.expect("the first read");
        let before = server.accepted();

        // Offline: the kept copy paints, and not one socket is opened.
        core.set_network(crate::core::NetworkState::None);
        let kept = core.cached_playlist(server.id()).expect("the kept page");
        assert_eq!(kept.rows.len(), 64);
        assert_eq!(kept.meta.title, "Playlist de 64 titres");
        assert_eq!(server.accepted(), before, "the kept copy opened no socket");

        // A page this device never opened has no copy: a cause, not a blank page.
        assert!(core.cached_playlist("jamais-ouverte").is_none());
        assert_eq!(
            core.playlist("jamais-ouverte").await.expect_err("offline"),
            CoreError::Offline
        );
        assert_eq!(server.accepted(), before, "still not one socket");
    }

    /// The acceptance's reorder: the move answers in memory (no request), and a
    /// A shared list both people open: the page the first one left in memory
    /// carried their rights and their heart to the second.
    #[tokio::test]
    async fn the_next_person_never_opens_the_last_ones_page() {
        // A real logout stops the process's one LAN node: not another test's.
        let _one = crate::lan::tests::only_one();
        let server = PlaylistServer::start(4);
        let core = server.core("two-people").await;
        core.playlist(server.id()).await.expect("ada's page");
        core.logout().await.expect("logout");
        assert!(core.cached_playlist(server.id()).is_none());
        core.login("other", "Bench1").await.expect("another person");
        assert!(core.cached_playlist(server.id()).is_none());
        core.logout().await.expect("logout");
        core.login("bench", "Bench1").await.expect("ada again");
        assert!(core.cached_playlist(server.id()).is_some(), "from the disk");
    }

    /// `409` from another editor is survived — the server's order replaces ours
    /// after ONE re-read, and the screen is told which half moved.
    #[tokio::test]
    async fn a_reorder_answers_at_once_and_survives_a_409_with_one_re_read() {
        let server = PlaylistServer::start(64);
        let core = server.core("reorder").await;
        core.playlist(server.id()).await.expect("the page");
        let gets = server.gets(&server.path());
        let puts = server.mutations("PUT", &server.path());

        // The frame's answer: row 0 goes to position 2, nothing is sent.
        let order = core.playlist_move(server.id(), 0, 2).expect("the move");
        assert_eq!(
            server.mutations("PUT", &server.path()),
            puts,
            "a move sends nothing"
        );
        assert_eq!(server.gets(&server.path()), gets);
        assert_eq!(order.rows[0].title, "Titre 1");
        assert_eq!(
            order.rows[2].title, "Titre 0",
            "the dragged row landed there"
        );
        assert_eq!(
            order.rows.to_rows()[2].position,
            2,
            "positions are renumbered"
        );

        // Another editor saved first: our version is stale from now on.
        server.bump_version();

        // The network half: ONE PUT, a 409, ONE re-read — never a replay.
        let outcome = core
            .playlist_save_order(server.id())
            .await
            .expect("the answer");
        assert_eq!(
            outcome.conflict,
            Some(ConflictScope::Content),
            "the race is named"
        );
        assert_eq!(
            server.mutations("PUT", &server.path()),
            puts + 1,
            "one PUT, no replay"
        );
        assert_eq!(
            server.gets(&server.path()),
            gets + 1,
            "a 409 costs exactly ONE re-read, not another PUT"
        );
        // The server's order is what the person sees now (it swapped 0 and 1).
        assert_eq!(
            outcome.rows[0].title, "Titre 1",
            "the server's order replaced the stale optimistic one"
        );
        assert!(outcome.version > 1, "the adopted version is the server's");
    }

    /// The other half of the same machine: a reorder with the right version is
    /// one `PUT`, and the version it answers is what the next write carries.
    #[tokio::test]
    async fn a_reorder_with_the_right_version_is_one_put_and_adopts_the_answer() {
        let server = PlaylistServer::start(8);
        let core = server.core("reorder-ok").await;
        let page = core.playlist(server.id()).await.expect("the page");
        core.playlist_move(server.id(), 0, 1).expect("the move");
        let outcome = core.playlist_save_order(server.id()).await.expect("saved");
        assert_eq!(outcome.conflict, None);
        assert_eq!(server.mutations("PUT", &server.path()), 1);
        let open = core.playlist_state(server.id()).expect("open");
        assert_eq!(open.version(), outcome.version);
        assert!(
            outcome.version > page.meta.version,
            "a write bumps the version"
        );
        assert_eq!(
            server.order()[..2],
            ["t1", "t0"],
            "the server has our order"
        );
        assert_eq!(server.last_body()["tracks"][0], "t1");
    }

    /// 4 000 rows, one moved: every title stays where it is in memory, only the
    /// list of pointers is redone. Judged by what is copied and against the copy
    /// of the list it used to make (alternated on the same rows), never by the
    /// clock: a loaded machine measured 34 ms for work that is one frame's.
    ///
    /// Old code: the 4 000 rows copied and renumbered, ratio 1.0.
    #[test]
    fn a_four_thousand_row_move_stays_inside_a_frame() {
        let server = PlaylistServer::start(TRACKS);
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("a runtime");
        let core = runtime.block_on(server.core("reorder-budget"));
        let data = runtime
            .block_on(core.playlist(server.id()))
            .expect("the page");
        assert_eq!(data.rows.len(), TRACKS);

        let order = core
            .playlist_move(server.id(), 12, 3_998)
            .expect("the move");
        assert_eq!(order.rows[3_998].title, "Titre 12");
        assert_eq!(order.rows[3].title, "Titre 3", "the rest kept their places");
        assert_eq!(order.rows[3_997].title, "Titre 3998", "slid up by one");
        let before: std::collections::HashSet<*const Row> =
            data.rows.iter().map(std::ptr::from_ref).collect();
        let copied = order
            .rows
            .iter()
            .filter(|row| !before.contains(&std::ptr::from_ref(*row)))
            .count();
        assert_eq!(copied, 0, "a move copies no title");
        // What the screen opens is numbered in the new order.
        let opened = order.rows.to_rows();
        assert!((0..TRACKS).all(|at| opened[at].position == at as u32));

        let (mut moves, mut copies, mut ratios) = (Vec::new(), Vec::new(), Vec::new());
        for turn in 0..21u32 {
            let started = std::time::Instant::now();
            let order = core
                .playlist_move(server.id(), 12 + turn, 3_998 - turn)
                .expect("the move");
            let moved = started.elapsed().as_secs_f64();
            let started = std::time::Instant::now();
            let copy = order.rows.to_rows();
            let copied = started.elapsed().as_secs_f64();
            assert_eq!(copy.len(), TRACKS);
            moves.push(moved);
            copies.push(copied);
            ratios.push(moved / copied);
        }
        let median = |values: &mut Vec<f64>| {
            values.sort_by(f64::total_cmp);
            values[values.len() / 2]
        };
        let ratio = median(&mut ratios);
        println!(
            "MB9 measure: a move over {TRACKS} rows = {:.3} ms, a copy of them {:.3} ms, ratio {ratio:.3}",
            median(&mut moves) * 1_000.0,
            median(&mut copies) * 1_000.0,
        );
        assert!(ratio < 0.5, "a move costs a copy of the list: {ratio:.3}");
    }

    /// An add is optimistic and appended at once, in ONE request; a `409` re-reads
    /// the page and says so; a dead link puts the list back and is a cause.
    #[tokio::test]
    async fn an_add_is_optimistic_and_a_failure_puts_the_list_back() {
        let server = PlaylistServer::start(4);
        let core = server.core("add").await;
        let page = core.playlist(server.id()).await.expect("the page");
        let added: Vec<Row> = (0..2).map(|n| server.row(100 + n)).collect();

        // The instant half: the rows are in the list, and nothing was sent.
        let order = core.playlist_append(server.id(), &added).expect("appended");
        assert_eq!(order.rows.len(), 6);
        assert_eq!(order.rows[5].title, "Titre 101");
        assert_eq!(
            server.mutations("POST", &server.path()),
            0,
            "a frame, no request"
        );

        let write = core.playlist_save_append(server.id()).await.expect("saved");
        assert_eq!(write.data.rows.len(), 6);
        assert!(write.data.meta.version > page.meta.version);
        assert_eq!(
            server.mutations("POST", &server.path()),
            1,
            "both refs in ONE request"
        );
        assert_eq!(
            server.last_body()["tracks"].as_array().map(Vec::len),
            Some(2),
            "the body names them both"
        );

        // Another editor moved the list: the 409 re-reads and answers the truth.
        server.bump_version();
        core.playlist_append(server.id(), &[server.row(200)])
            .expect("appended");
        let raced = core
            .playlist_save_append(server.id())
            .await
            .expect("an answer");
        assert_eq!(raced.conflict, Some(ConflictScope::Content));
        assert_eq!(
            raced.data.rows.len(),
            6,
            "the server never took the append; its page is what we show"
        );
        assert!(
            !raced.data.rows.iter().any(|row| row.title == "Titre 200"),
            "the raced row was never stored"
        );

        // A dead link is a real failure: the optimistic rows are gone, with a cause.
        core.set_network(crate::core::NetworkState::None);
        core.playlist_append(server.id(), &added).expect("appended");
        assert!(core.playlist_save_append(server.id()).await.is_err());
        assert_eq!(
            core.playlist_state(server.id()).expect("open").rows().len(),
            6,
            "the appended rows are gone"
        );
    }

    /// Row 19: a remove tapped while a move waits in its debounce sends the
    /// move's order FIRST (`Playlist.svelte#removeAt` → `queueOrder()`), so the
    /// server resolves the index against the order the person saw. The old
    /// core sent the `DELETE` alone and the server removed ANOTHER title.
    #[tokio::test]
    async fn a_remove_during_a_pending_move_sends_the_order_first() {
        let server = PlaylistServer::start(6);
        let core = server.core("move-then-remove").await;
        core.playlist(server.id()).await.expect("the page");

        core.playlist_move(server.id(), 0, 1).expect("the move");
        let order = core.playlist_cut(server.id(), &[0]).expect("cut");
        assert_eq!(order.rows[0].title, "Titre 0", "Titre 1 left the screen");
        let write = core
            .playlist_save_cut(server.id(), &[0])
            .await
            .expect("saved");
        assert!(write.conflict.is_none());
        assert_eq!(
            server.mutations("PUT", &server.path()),
            1,
            "the order, once"
        );
        assert_eq!(server.mutations("DELETE", &server.path()), 1);
        assert_eq!(
            server.order(),
            ["t0", "t2", "t3", "t4", "t5"],
            "the title the person removed is the one gone"
        );
        // The order armed by the move fires later: it has nothing left to send.
        core.playlist_save_order(server.id()).await.expect("no-op");
        assert_eq!(server.mutations("PUT", &server.path()), 1, "no second PUT");
    }

    /// A remove is by the index the person tapped, instantaneous in memory, and a
    /// failed save puts the row back exactly where it was.
    #[tokio::test]
    async fn a_remove_takes_the_index_the_person_tapped() {
        let server = PlaylistServer::start(6);
        let core = server.core("remove").await;
        let page = core.playlist(server.id()).await.expect("the page");
        let title = page.rows[2].title.clone();

        let order = core.playlist_cut(server.id(), &[2]).expect("cut");
        assert_eq!(order.rows.len(), 5);
        assert!(!order.rows.iter().any(|row| row.title == title));
        assert_eq!(order.rows[2].title, "Titre 3", "the next row slid up");
        assert_eq!(server.mutations("DELETE", &server.path()), 0);

        let write = core
            .playlist_save_cut(server.id(), &[2])
            .await
            .expect("saved");
        assert_eq!(write.data.rows.len(), 5);
        assert_eq!(server.last_body()["indexes"][0], 2);

        // Offline: the row comes back at its own index.
        core.set_network(crate::core::NetworkState::None);
        core.playlist_cut(server.id(), &[0]).expect("cut");
        assert!(core.playlist_save_cut(server.id(), &[0]).await.is_err());
        let rows = core.playlist_rows(server.id()).expect("open");
        assert_eq!(rows.len(), 5);
        assert_eq!(rows[0].title, "Titre 0", "the removed row is back first");
    }

    /// The list a screen draws keeps the LAST sort it was given: clearing the
    /// search does not undo it, only asking for the natural order does. The
    /// native page skipped that call for « Ordre d'origine », so the rows stayed
    /// sorted while « Modifier » sent their visible indexes: the server moved and
    /// removed other titles than the ones under the finger.
    #[tokio::test]
    async fn after_a_sort_the_natural_order_is_asked_for_before_an_edit() {
        use crate::lists::{List, SortKey};

        let server = PlaylistServer::start(6);
        let core = server.core("sort-then-edit").await;
        let page = core.playlist(server.id()).await.expect("the page");
        let list = List::new(page.rows.to_rows());
        let shown = |at: u32| list.window(at, 1)[0].id.clone();

        list.sort(SortKey::Title, true);
        assert_eq!(shown(0), "t5");
        // What the page did: the search cleared, no sort asked for.
        list.filter("");
        assert_eq!(shown(0), "t5", "still sorted under « Ordre d'origine »");
        assert_ne!(
            shown(0),
            core.playlist_rows(server.id()).expect("open")[0].id,
            "so index 0 is another title for the server"
        );

        // What it does now.
        list.sort(SortKey::Position, false);
        let (dragged, removed) = (shown(0), shown(3));
        core.playlist_move(server.id(), 0, 2).expect("the move");
        core.playlist_save_order(server.id()).await.expect("saved");
        assert_eq!(server.last_body()["tracks"][2], dragged.as_str());
        assert_eq!(server.order(), ["t1", "t2", "t0", "t3", "t4", "t5"]);

        core.playlist_cut(server.id(), &[3]).expect("cut");
        core.playlist_save_cut(server.id(), &[3])
            .await
            .expect("saved");
        assert_eq!(server.last_body()["indexes"][0], 3);
        assert_eq!(removed, "t3");
        assert_eq!(
            server.order(),
            ["t1", "t2", "t0", "t4", "t5"],
            "the title under the finger is the one gone"
        );
    }

    /// Renaming is optimistic, version-guarded, and refuses what the server would
    /// refuse before spending a request (`#saveMeta`'s 400).
    #[tokio::test]
    async fn a_rename_is_optimistic_and_guarded() {
        let server = PlaylistServer::start(2);
        let core = server.core("rename").await;
        core.playlist(server.id()).await.expect("the page");
        let write = core
            .playlist_edit(
                server.id(),
                Some("Nouveau nom".into()),
                Some("Une description".into()),
            )
            .await
            .expect("renamed");
        assert_eq!(write.data.meta.title, "Nouveau nom");
        assert_eq!(write.data.meta.description, "Une description");
        assert_eq!(server.mutations("PATCH", &server.path()), 1);

        let before = core.playlist_state(server.id()).expect("open").meta().title;
        assert!(
            core.playlist_edit(server.id(), Some("   ".into()), None)
                .await
                .is_err()
        );
        assert_eq!(
            core.playlist_state(server.id()).expect("open").meta().title,
            before,
            "an invalid name never reaches the state"
        );
        let long = "x".repeat(TEXT_MAX + 1);
        assert!(
            core.playlist_edit(server.id(), Some(long), None)
                .await
                .is_err()
        );
    }

    /// Two adds before the first one's request answered (two « + » on the
    /// suggestions over a slow link): BOTH are sent, each with its own refs.
    /// One undo slot sent the second add's row with the first request, then
    /// answered the second with « aucun titre à ajouter »: the first row never
    /// reached the server.
    #[tokio::test]
    async fn two_adds_in_flight_are_both_sent() {
        let server = PlaylistServer::start(4);
        let core = server.core("two-adds").await;
        core.playlist(server.id()).await.expect("the page");
        let first = server.row(100);
        let second = server.row(101);
        core.playlist_append(server.id(), std::slice::from_ref(&first))
            .expect("appended");
        core.playlist_append(server.id(), std::slice::from_ref(&second))
            .expect("appended");

        let one = core.playlist_save_append(server.id()).await;
        let body_one = server.last_body();
        let two = core.playlist_save_append(server.id()).await;
        println!(
            "MEASURE two adds: first {:?} body {}, second {:?}, server order tail {:?}",
            one.as_ref().map(|_| "ok"),
            body_one["tracks"],
            two.as_ref().map(|_| "ok"),
            &server.order()[4..]
        );
        assert!(one.is_ok() && two.is_ok(), "both adds are saved");
        assert_eq!(body_one["tracks"][0].as_str(), Some(first.id.as_str()));
        assert_eq!(server.order()[4..], [first.id.clone(), second.id.clone()]);
        assert_eq!(server.mutations("POST", &server.path()), 2);
    }

    /// A remove that fails after an earlier one landed is put back: the screen
    /// never hides a row the server still holds.
    #[tokio::test]
    async fn a_failed_remove_after_a_landed_one_is_put_back() {
        let server = PlaylistServer::start(6);
        let core = server.core("two-cuts").await;
        core.playlist(server.id()).await.expect("the page");
        core.playlist_cut(server.id(), &[1]).expect("cut t1");
        core.playlist_cut(server.id(), &[1]).expect("cut t2");
        core.playlist_save_cut(server.id(), &[1])
            .await
            .expect("the first lands");
        core.set_network(crate::core::NetworkState::None);
        assert!(core.playlist_save_cut(server.id(), &[1]).await.is_err());
        let rows = core.playlist_rows(server.id()).expect("open");
        let titles: Vec<&str> = rows.iter().map(|row| row.title.as_str()).collect();
        println!(
            "MEASURE failed second cut: rows {titles:?}, server {:?}",
            server.order()
        );
        assert_eq!(rows.len(), 5, "only the landed remove is gone");
        assert_eq!(
            rows[1].title, "Titre 2",
            "the failed remove is back where it was"
        );
        assert_eq!(server.order().len(), 5);
    }

    /// A failure undoes every write queued behind it, and their requests are
    /// never sent against a list that no longer holds what they named.
    #[tokio::test]
    async fn a_failure_takes_back_the_writes_queued_behind_it() {
        let server = PlaylistServer::start(6);
        let core = server.core("cut-queue").await;
        core.playlist(server.id()).await.expect("the page");
        core.playlist_cut(server.id(), &[0]).expect("cut t0");
        core.playlist_cut(server.id(), &[0]).expect("cut t1");
        core.set_network(crate::core::NetworkState::None);
        assert!(core.playlist_save_cut(server.id(), &[0]).await.is_err());
        let rows = core.playlist_rows(server.id()).expect("open");
        assert_eq!(rows.len(), 6, "both removes are taken back");
        assert_eq!(rows[0].title, "Titre 0");
        assert_eq!(rows[1].title, "Titre 1");
        core.set_network(crate::core::NetworkState::Wifi { metered: false });
        let deletes = server.mutations("DELETE", &server.path());
        assert!(
            core.playlist_save_cut(server.id(), &[0]).await.is_err(),
            "the queued request answers with a cause"
        );
        assert_eq!(
            server.mutations("DELETE", &server.path()),
            deletes,
            "and is never sent: index 0 is t0 again, not the row it named"
        );
        assert_eq!(server.order().len(), 6);
        // The next write is a fresh one and goes through.
        core.playlist_cut(server.id(), &[0]).expect("cut t0 again");
        core.playlist_save_cut(server.id(), &[0])
            .await
            .expect("saved");
        assert_eq!(server.order()[0], "t1");
    }

    /// Row 26's ledger: an add made on the kept copy, before the fresh copy
    /// came in, is REPLAYED on that copy (`Playlist.svelte#reconcilePayload`
    /// keeps the pending writes) and then sent with the fresh version — one
    /// `POST`, no `409`.
    #[tokio::test]
    async fn an_add_made_before_the_fresh_copy_survives_it_and_carries_its_version() {
        let server = PlaylistServer::start(4);
        let core = server.core("rebase-add").await;
        core.playlist(server.id()).await.expect("the page");
        server.bump_version();
        core.playlist_append(server.id(), &[server.row(100)])
            .expect("appended");

        let fresh = core.playlist(server.id()).await.expect("the fresh copy");
        assert_eq!(
            fresh.rows.len(),
            5,
            "the pending add is drawn on the fresh copy"
        );
        assert_eq!(fresh.rows[4].title, "Titre 100");
        let write = core.playlist_save_append(server.id()).await.expect("saved");
        assert!(write.conflict.is_none(), "it carried the fresh version");
        assert_eq!(server.mutations("POST", &server.path()), 1);
        assert_eq!(server.order().len(), 5);
    }

    /// The same for a remove whose row MOVED under the fresh copy (another
    /// device removed the first title): sending the index would remove the
    /// wrong row with a version the server accepts, so the remove is never
    /// sent and the screen hears the list moved.
    #[tokio::test]
    async fn a_remove_whose_row_moved_under_the_fresh_copy_is_never_sent() {
        let server = PlaylistServer::start(6);
        let core = server.core("rebase-cut").await;
        let other = server.core("rebase-cut-other").await;
        core.playlist(server.id()).await.expect("the page");
        other.playlist(server.id()).await.expect("the other's page");
        other
            .playlist_cut(server.id(), &[0])
            .expect("cut elsewhere");
        other
            .playlist_save_cut(server.id(), &[0])
            .await
            .expect("removed elsewhere");
        let deletes = server.mutations("DELETE", &server.path());

        core.playlist_cut(server.id(), &[0])
            .expect("the instant cut");
        let fresh = core.playlist(server.id()).await.expect("the fresh copy");
        assert_eq!(
            fresh.rows.len(),
            5,
            "the server's list, the moved cut dropped"
        );
        assert_eq!(fresh.rows[0].title, "Titre 1");
        let write = core
            .playlist_save_cut(server.id(), &[0])
            .await
            .expect("answered");
        assert_eq!(write.conflict, Some(ConflictScope::Content));
        assert_eq!(
            server.mutations("DELETE", &server.path()),
            deletes,
            "index 0 is now another title: nothing is sent"
        );
        assert_eq!(server.order().len(), 5);
    }

    /// Row 6: the suggestions are ONE request per playlist per session — a
    /// second open reads the kept answer — and an add or a remove drops them
    /// (`forgetRecommendations`), so the next open asks again.
    #[tokio::test]
    async fn the_suggestions_are_asked_once_per_playlist_until_an_edit() {
        let server = PlaylistServer::start(6);
        let core = server.core("recs-memo").await;
        let recs = format!("{}/recommendations", server.path());
        core.playlist(server.id()).await.expect("the page");
        core.playlist_recommendations(server.id(), 12)
            .await
            .expect("the suggestions");
        core.playlist_recommendations(server.id(), 12)
            .await
            .expect("the suggestions again");
        assert_eq!(
            server.gets(&recs),
            1,
            "the second open reads the kept answer"
        );

        core.playlist_cut(server.id(), &[0]).expect("cut");
        core.playlist_save_cut(server.id(), &[0])
            .await
            .expect("removed");
        core.playlist_recommendations(server.id(), 12)
            .await
            .expect("asked again");
        assert_eq!(server.gets(&recs), 2, "a remove dropped them");

        core.playlist_append(server.id(), &[server.row(100)])
            .expect("appended");
        core.playlist_recommendations(server.id(), 12)
            .await
            .expect("asked again");
        assert_eq!(server.gets(&recs), 3, "an add dropped them");
    }

    /// The collaborators: the owner invites by exact name, a stale
    /// `members_version` re-reads the members only (never the page), and a
    /// viewer's invite comes back as a refreshed, denied answer.
    #[tokio::test]
    async fn the_members_are_role_driven_and_a_409_re_reads_the_members_only() {
        let server = PlaylistServer::start(4);
        let core = server.core("members").await;
        let page = core.playlist(server.id()).await.expect("the page");
        assert_eq!(page.members.len(), 1);
        assert_eq!(page.members[0].role, Role::Owner);

        let write = core
            .playlist_invite(server.id(), "camille", Role::Editor)
            .await
            .expect("invited");
        assert_eq!(write.members.len(), 2);
        assert_eq!(write.conflict, None);
        assert_eq!(server.mutations("POST", &server.path()), 1);

        // Somebody else refreshed the members: ONE members GET, no page re-read.
        server.bump_members();
        let pages = server.gets(&server.path());
        let members = server.gets(&server.members_path());
        let race = core
            .playlist_invite(server.id(), "june", Role::Viewer)
            .await
            .expect("the cause, not an error");
        assert_eq!(race.conflict, Some(ConflictScope::Members));
        assert_eq!(server.gets(&server.path()), pages, "no page re-read");
        assert_eq!(server.gets(&server.members_path()), members + 1);
        assert_eq!(
            race.members.len(),
            3,
            "the server's list, after the re-read"
        );

        // A viewer's invite is refused: the capabilities are refreshed, not faked.
        server.set_role("viewer");
        let denied = core
            .playlist_invite(server.id(), "sam", Role::Viewer)
            .await
            .expect("a refusal is an answer");
        assert!(denied.denied);
        assert!(!denied.can_edit);
        assert!(!denied.can_manage);
    }

    /// The live probe (`Playlist.svelte#probe`): one small read per call, the
    /// server's versions and who edited last, and a bump seen on the next call
    /// (never an answer kept from the first).
    #[tokio::test]
    async fn the_version_probe_is_one_read_and_sees_a_bump() {
        let server = PlaylistServer::start(6);
        let core = server.core("probe").await;
        core.playlist(server.id()).await.expect("the page");
        let probe_path = format!("{}/version", server.path());

        let first = core.playlist_version(server.id()).await.expect("probe");
        assert_eq!(first.version, 1);
        assert_eq!(first.members_version, 1);
        assert_eq!(first.nb_tracks, 6);
        assert_eq!(first.last_edited_by.as_deref(), Some("bench"));
        assert_eq!(server.gets(&probe_path), 1);

        server.bump_version();
        server.bump_members();
        let second = core.playlist_version(server.id()).await.expect("probe");
        assert_eq!(second.version, 2);
        assert_eq!(second.members_version, 2);
        assert_eq!(server.gets(&probe_path), 2, "one request per probe");
    }

    /// The public link: read, mint, revoke — and the public page itself, whose
    /// unarchived rows are listed but not playable. The page is kept on disk.
    #[tokio::test]
    async fn the_public_link_is_minted_revoked_and_the_page_lists_archived_only() {
        let server = PlaylistServer::start(6);
        let core = server.core("share").await;
        core.playlist(server.id()).await.expect("the page");
        assert!(
            core.playlist_share(server.id())
                .await
                .expect("read")
                .is_none()
        );

        let link = core
            .playlist_create_share(server.id(), Some(86_400))
            .await
            .expect("minted");
        assert!(link.url.starts_with("/pl/"), "{}", link.url);
        assert_eq!(link.expires.as_deref(), Some("2026-12-01T00:00:00"));
        let again = core.playlist_share(server.id()).await.expect("read");
        assert_eq!(
            again.expect("a live link").token,
            link.token,
            "one link per playlist is enough"
        );

        let page = core
            .shared_playlist(&link.token)
            .await
            .expect("the public page");
        assert_eq!(page.rows.len(), 6);
        assert_eq!(page.rows[0].mid.as_deref(), Some("t0"));
        assert!(page.rows[0].streamable);
        assert!(
            !page.rows[4].streamable,
            "an unarchived row is listed, not playable"
        );
        assert_eq!(page.playable().len(), 4);
        assert_eq!(page.header.title, "Partagée");

        // The page is kept: a warm open costs nothing.
        let reads = server.gets("/api/shared/");
        assert!(core.cached_shared_playlist(&link.token).is_some());
        assert_eq!(server.gets("/api/shared/"), reads, "0 requests warm");
        assert!(core.cached_shared_playlist("un-autre-jeton").is_none());

        core.playlist_revoke_share(server.id())
            .await
            .expect("revoked");
        assert_eq!(server.mutations("DELETE", &server.path()), 1);
    }

    /// The export sheet's four questions: the formats, the services, the job's
    /// progress with its missing titles, and the list file.
    #[tokio::test]
    async fn the_export_asks_what_the_sheet_draws() {
        let server = PlaylistServer::start(4);
        let core = server.core("export").await;
        core.playlist(server.id()).await.expect("the page");

        let formats = core.export_formats().await.expect("formats");
        assert_eq!(formats.default, "opus320");
        assert_eq!(formats.formats.len(), 2);
        let services = core.export_services().await.expect("services");
        assert_eq!(services.services.len(), 2);
        assert!(services.services[0].linked);
        assert!(services.services[1].file_only);
        assert_eq!(services.formats[0].id, "csv");

        let job = core
            .export_to_service("spotify", "playlist", server.id(), "Ma playlist", false)
            .await
            .expect("the job");
        let first = core.export_job(&job).await.expect("poll");
        assert!(first.running);
        assert_eq!(first.percent(), 0);
        server.finish_export();
        let done = core.export_job(&job).await.expect("poll");
        assert!(!done.running);
        assert_eq!(done.matched, 3);
        assert_eq!(done.missing_count, 1);
        assert_eq!(done.missing[0].title, "Absent");
        assert!(
            done.url
                .as_deref()
                .unwrap_or_default()
                .starts_with("https://open.spotify")
        );

        let file = core
            .export_list_file("playlist", server.id(), "csv")
            .await
            .expect("the list");
        assert!(file.contains("Artiste 1 - Titre 1"), "{file}");
    }

    /// The import of somebody else's link: a job with progress, a per-line cause,
    /// the matched titles, and keeping it (`routes/Import.svelte`).
    #[tokio::test]
    async fn the_import_reports_progress_causes_and_saves() {
        let server = PlaylistServer::start(2);
        let core = server.core("import").await;
        let job = core
            .playlist_import_start("https://open.spotify.com/playlist/abc")
            .await
            .expect("started");
        assert_eq!(job, "job-import");
        let running = core.playlist_import_status(&job).await.expect("status");
        assert_eq!(running.state, "matching");
        assert!(running.running());
        assert_eq!(running.total, 4);
        assert_eq!(running.done, 1);
        assert_eq!(running.items.len(), 0, "no item list while it grows");

        server.finish_import();
        let done = core.playlist_import_status(&job).await.expect("done");
        assert_eq!(done.state, "done");
        assert!(!done.running());
        assert_eq!(done.items.len(), 4);
        assert_eq!(done.rows().len(), 3, "three lines found a sound");
        assert_eq!(done.counts[0], ("deezer".to_owned(), 2));
        let unsure = done
            .items
            .iter()
            .filter(|item| item.track.is_some() && !item.sure)
            .count();
        assert_eq!(unsure, 1, "one line was matched closely, not surely");
        assert!(
            done.items.iter().any(|item| item.track.is_none()),
            "one line has no safe version, and says so"
        );
        assert_eq!(done.source_label, "Spotify");

        // [48] « Enregistrer »: ONE POST, and the poll's ONE GET follows it — the
        // web's `keep` then `schedule(0)` (the old save read the job itself, and
        // the screen's poll read it again: two GETs).
        let job_path = "/api/import/playlist/job-import";
        let reads = server.gets(job_path);
        let saving = core
            .playlist_import_save(&job, "Ma playlist importée", None)
            .await
            .expect("saving");
        assert_eq!(saving.state, "saving");
        assert!(saving.running(), "the screen polls it to the end");
        assert_eq!(saving.items.len(), 4, "the job as last read, still drawn");
        assert_eq!(server.gets(job_path), reads, "the save reads nothing");
        let saved = core.playlist_import_status(&job).await.expect("saved");
        assert_eq!(saved.state, "saved");
        assert_eq!(saved.playlist_id.as_deref(), Some("playlist-importee"));
        assert_eq!(server.gets(job_path), reads + 1, "one poll, one GET");
    }

    /// The counted bytes of what the lot holds, and the LRU's cap: a third page
    /// drops the first, so a 4 000-row playlist cannot pile up behind a screen.
    #[tokio::test]
    async fn the_open_pages_count_their_bytes_and_the_cap_drops_the_oldest() {
        let server = PlaylistServer::start(TRACKS);
        let core = server.core("memory").await;
        let data = core.playlist(server.id()).await.expect("the page");
        let state = core.playlist_state(server.id()).expect("open");
        let counted = state.memory_bytes();
        assert!(
            counted >= data.memory_bytes(),
            "the page counts at least its rows: {counted} >= {}",
            data.memory_bytes()
        );
        assert!(
            counted > 4_000 * 100,
            "4 000 rows count their own strings: {counted}"
        );

        // A second and a third page on THIS install: the LRU keeps two, so the
        // oldest is dropped — and re-read from the server when asked for again.
        core.playlist("pl-deux").await.expect("a second page");
        core.playlist("pl-trois").await.expect("a third page");
        assert!(
            core.playlist_state(server.id()).is_none(),
            "the cap drops the oldest page: {} open",
            open_pages()
        );
        let gets = server.gets(&server.path());
        core.playlist(server.id()).await.expect("back to the first");
        assert!(
            server.gets(&server.path()) > gets,
            "a dropped page is re-read, never served from nowhere"
        );
    }

    /// A playlist of somebody else's is read-only, and a move says so instead of
    /// pretending: the viewer's answer is the SPA's "Lecture seule" block.
    #[tokio::test]
    async fn a_read_only_playlist_refuses_the_move_with_a_cause() {
        let server = PlaylistServer::start(4);
        server.set_role("viewer");
        let core = server.core("read-only").await;
        let data = core.playlist(server.id()).await.expect("the page");
        assert!(!data.editable);
        assert_eq!(data.role, Role::Viewer);
        match core.playlist_move(server.id(), 0, 2) {
            Err(CoreError::Server { status, .. }) => assert_eq!(status, 403),
            other => panic!("a viewer's move is refused, not applied: {other:?}"),
        }
    }

    /// A page asked before a tap on its heart, and answered after it.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_page_in_flight_keeps_the_heart_just_tapped() {
        let server = PlaylistServer::start(4);
        let core = Arc::new(server.core("heart").await);
        let id = server.id().to_owned();
        core.playlist(&id).await.expect("the page");
        let route = format!("GET {}", server.path());
        let mut held = crate::core::gate::hold(&server.base(), &route);
        let reading = {
            let core = Arc::clone(&core);
            let id = id.clone();
            tokio::spawn(async move { core.playlist(&id).await })
        };
        held.arrived().await;
        let mut tap = Box::pin(core.set_favorite("playlist", &id, true, serde_json::json!({})));
        let sent = std::future::poll_fn(|cx| std::task::Poll::Ready(tap.as_mut().poll(cx))).await;
        assert!(sent.is_pending(), "the write is on its way");
        // This server answers one request at a time.
        held.release();
        let page = reading.await.expect("no panic").expect("the page");
        assert!(page.meta.is_favorite, "the older page erased the tap");
        tap.await;
        assert!(core.cached_playlist(&id).expect("kept").meta.is_favorite);
    }

    /// The same on the very first read of the page, the heart tapped on a card.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn the_very_first_page_keeps_a_heart_tapped_on_its_card() {
        let server = PlaylistServer::start(4);
        let core = Arc::new(server.core("card-heart").await);
        let id = server.id().to_owned();
        let route = format!("GET {}", server.path());
        let mut held = crate::core::gate::hold(&server.base(), &route);
        let reading = {
            let core = Arc::clone(&core);
            let id = id.clone();
            tokio::spawn(async move { core.playlist(&id).await })
        };
        held.arrived().await;
        let mut tap = Box::pin(core.set_favorite("playlist", &id, true, serde_json::json!({})));
        let sent = std::future::poll_fn(|cx| std::task::Poll::Ready(tap.as_mut().poll(cx))).await;
        assert!(sent.is_pending(), "the write is on its way");
        // This server answers one request at a time.
        held.release();
        let page = reading.await.expect("no panic").expect("the page");
        assert!(page.meta.is_favorite, "the first page erased the tap");
        tap.await;
        assert!(core.cached_playlist(&id).expect("kept").meta.is_favorite);
    }

    /// Every write of a playlist waits for the page read in flight. Signed out
    /// meanwhile, none of them leaves with the next person's cookie.
    #[tokio::test]
    async fn a_waiting_write_never_leaves_under_the_next_account() {
        // A real logout stops the process's one LAN node: not another test's.
        let _one = crate::lan::tests::only_one();
        let server = PlaylistServer::start(4);
        let core = server.core("next-account").await;
        let id = server.id().to_owned();
        for write in ["order", "append", "cut", "shuffle", "edit"] {
            core.playlist(&id).await.expect("the page");
            let state = held(&core, &id).expect("open");
            let read = state.reading();
            match write {
                "order" | "shuffle" => drop(core.playlist_move(&id, 0, 2).expect("moved")),
                "append" => drop(core.playlist_append(&id, &[server.row(9)]).expect("added")),
                "cut" => drop(core.playlist_cut(&id, &[1]).expect("cut")),
                _ => {}
            }
            let mut call: std::pin::Pin<Box<dyn Future<Output = Option<CoreError>> + '_>> =
                match write {
                    "order" => Box::pin(async { core.playlist_save_order(&id).await.err() }),
                    "append" => Box::pin(async { core.playlist_save_append(&id).await.err() }),
                    "cut" => Box::pin(async { core.playlist_save_cut(&id, &[1]).await.err() }),
                    "shuffle" => Box::pin(async { core.playlist_shuffle(&id, None).await.err() }),
                    _ => Box::pin(async {
                        let title = Some("Autre".to_owned());
                        core.playlist_edit(&id, title, None).await.err()
                    }),
                };
            let first =
                std::future::poll_fn(|cx| std::task::Poll::Ready(call.as_mut().poll(cx))).await;
            assert!(first.is_pending(), "{write} waits for the page");
            let _ = core.logout().await;
            core.login("other", "Bench1").await.expect("another person");
            drop(read);
            assert_eq!(call.await, Some(CoreError::Session), "{write}");
        }
        for method in ["PUT", "POST", "DELETE", "PATCH"] {
            assert_eq!(server.mutations(method, &server.path()), 0, "{method}");
        }
    }
}
