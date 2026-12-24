//! The library: playlists and their folders, favourites, followed artists,
//! kept albums, uploads (and the quota), dislikes, unavailable titles, the
//! listening history and the person's own files. Owned by **MB8**
//! (docs/agents/mobile.md, "Module and file ownership"): the lot fills this
//! directory and edits no other file of the crate.
//!
//! The behaviour is the SPA's library, PORTED — not re-invented. What that
//! means, file by file and section by section:
//!
//! | This module | The SPA |
//! |---|---|
//! | [`Core::library_playlists`] | `routes/Library.svelte#onMount` → `userPlaylists()` |
//! | [`LibraryTree::sections`] | `lib/playlistfolders.js#groupPlaylists` + `Library.svelte#buildSections` |
//! | [`Core::create_folder`] … [`Core::move_playlist_to`] | `lib/actions.js#createFolder`/`#renameFolder`/`#deleteFolder`/`#reorderFolders`/`#reorderContainer`/`#movePlaylistTo` |
//! | [`Core::favorites`] | `#onMount` → `loadMyFavorites()` |
//! | [`Core::favorite_ids`] | the light route the hearts and the car's counter read |
//! | [`Core::artists`], [`Core::albums`] | the two lazily-opened leaves |
//! | [`Core::local`], [`Core::upload_usage`] | « Mes fichiers » and the quota bar |
//! | [`Core::dislikes`] | `components/DislikedTracks.svelte#load` |
//! | [`Core::unavailable`] | the « Indisponibles » leaf, `#loadGone` |
//! | [`Core::history`] | `routes/History.svelte#loadFirst`/`#loadMore` |
//!
//! # The request budget (rule 3)
//!
//! One leaf of the library costs **one** request, never the four the SPA fires
//! on mount: `Library.svelte` loads the favourites, the playlists, the local
//! files and the upload usage together whatever leaf is open (its `onMount`),
//! while a phone opens ONE leaf and pays only for it. Tags are the screen's own
//! ([`TAG_LIBRARY`]), so `NzCore::stats()` answers what the leaf cost: an 8 000
//! title favourites list is **1** request cold, and **0** before it can be drawn
//! on a warm open (the copy is painted, then revalidated in the background —
//! exactly what `loadMyFavorites()` does).
//!
//! # Optimism, and what is inside it
//!
//! The folder writes are the SPA's: the tree is rewritten **before** the request
//! (`actions.js#movePlaylistTo` moves locally then sends the destination's
//! order), the one request carries the whole desired order, and a refusal rolls
//! the answer back — the caller gets `Err` and keeps the tree it drew, which is
//! what "rolls back with Réessayer" means for a person. The two reorders are
//! the SPA's exception: debounced per container and never rolled back
//! (`library/order.rs`).
//!
//! `Core` has no field this lot may add (`core/mod.rs` is MB2's file, worker rule
//! 3), so the tree's optimistic copy lives in the store under the CACHE
//! directory: a mutation rewrites that file, sends, and puts the previous body
//! back on failure. That is also what makes the tree survive a restart, which a
//! `static` in this module would not.
//!
//! # What is not here, and whose it is
//!
//! Play tracks (the queue), the heart on a row, "Télécharger" and the context
//! menu are other lots' (`PlayerApi`, MB10, MB15); this screen hands them what
//! they draw and asks them by their MB0 stubs. Uploading NEW files from the
//! phone is not ported (see the lot's section of the note for the cause).

mod life;
pub(crate) use life::{book, totals};
mod order;
mod stars;
pub(crate) use stars::Stars;
mod store;
#[cfg(test)]
mod testing;
mod wire;

pub use order::ORDER_DELAY;

pub use life::{
    FOCUS_AGE, ListLife, REFRESH_DELAY, WARM_BUSY_GAP, WARM_GAP, WARM_MAX, WARM_MAX_AGE,
    WARM_START_DELAY,
};

use std::sync::Arc;

use nz_api::Api;
use nz_api::features::Feature;
use nz_model::{FavoriteIds, History, PlaylistList};

use crate::core::{Core, CoreError};
use crate::lists::Row;

/// The tag every request of this area is counted under (`NzCore::stats`).
pub const TAG_LIBRARY: &str = "library";

/// The offline warm of the playlists (`library/life.rs`): nobody tapped it, so
/// it is not any screen's cost.
pub const TAG_WARM: &str = "warm";

/// How many history events one page asks for (`History.svelte#PAGE`).
pub const HISTORY_PAGE: u32 = 50;

/// The cap the server itself applies to « Mes fichiers » (`/me/local`).
pub const LOCAL_MAX: u32 = 5_000;

// -- the playlist tree --------------------------------------------------------

/// One folder of playlists, as the « Playlists » leaf's section header draws it.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct FolderCard {
    pub id: String,
    pub title: String,
    /// The server's stored position; local reorders renumber it 0..n-1.
    pub position: i64,
    /// How many of this person's playlists it holds (`nb_playlists`).
    pub count: u32,
}

/// One playlist card (`components/Card.svelte`, kind `playlist`).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PlaylistCard {
    pub id: String,
    /// The provider's id when the list came from Deezer — what makes it
    /// « Depuis Deezer » rather than a local list.
    pub deezer_id: Option<String>,
    pub title: String,
    pub cover: Option<String>,
    pub tracks: u32,
    /// `lib/actions.js#isSharedPlaylist`: somebody else's role than `owner`.
    pub shared: bool,
    pub role: String,
    pub owner: String,
    pub editable: bool,
    pub can_manage: bool,
    /// `None` at the root — `folder_id` is null on the wire for both "unfiled"
    /// and "no placement row", exactly as `/me/playlists` reports it.
    pub folder_id: Option<String>,
    pub position: Option<i64>,
}

/// Which of the four kinds a section is (`Library.svelte#buildSections`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SectionKind {
    /// A folder, in the person's own order.
    Folder,
    /// « Sans dossier » — the unfiled, unshared lists.
    Root,
    /// « Partagées avec moi » — any list somebody else owns.
    Shared,
    /// « Depuis Deezer » — imported and not filed.
    Imported,
}

/// One section of the « Playlists » leaf: a folder, the root, or one of the two
/// derived shelves.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Section {
    pub kind: SectionKind,
    /// `folder:<id>`, `root`, `shared`, `imported` — the UI's key.
    pub key: String,
    pub title: String,
    /// The number the header states (a folder's own count, not the rows it shows).
    pub count: u32,
    pub rows: Vec<PlaylistCard>,
}

/// What « Supprimer le dossier » answers: the tree without the folder, and
/// what its toast's « Annuler » re-applies ([`Core::restore_folder`]) — the
/// SPA's `deleteFolder` closes over the same three (`restoreFolder(folder,
/// restoredOrder)`).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct FolderDeleted {
    pub tree: LibraryTree,
    /// The folder's own id: the undo re-creates it with THIS id.
    pub id: String,
    pub title: String,
    /// The playlists it held, in their order: the `DELETE`'s answer
    /// (`r.playlists`), else the order this device drew (`|| order`).
    pub playlists: Vec<String>,
}

/// Everything `GET /api/me/playlists` answers, grouped the way the SPA groups
/// it: the folders in the person's order, the playlists in the server's render
/// order, and the sections both of them make.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LibraryTree {
    pub folders: Vec<FolderCard>,
    pub playlists: Vec<PlaylistCard>,
    /// `sections` is what the screen draws; it is derived from the two lists
    /// above on every change, so it can never disagree with them.
    pub sections: Vec<Section>,
}

impl LibraryTree {
    /// Builds the tree from the server's answer.
    pub fn new(folders: Vec<FolderCard>, playlists: Vec<PlaylistCard>) -> LibraryTree {
        let mut tree = LibraryTree {
            folders,
            playlists,
            sections: Vec::new(),
        };
        tree.regroup();
        tree
    }

    /// Recomputes the sections (`groupPlaylists` + `buildSections`) and each
    /// folder's badge from the playlists it really holds: a local move must move
    /// the count with the row (`groupPlaylists`'s `group.count`).
    pub fn regroup(&mut self) {
        self.sections = sections(&self.folders, &self.playlists, false);
        // The folder sections come first, one per folder, in the folders' order.
        let counts: Vec<u32> = self
            .sections
            .iter()
            .filter(|section| section.kind == SectionKind::Folder)
            .map(|section| section.rows.len() as u32)
            .collect();
        for (folder, count) in self.folders.iter_mut().zip(counts) {
            folder.count = count;
        }
        // The sections were built with the badge the server sent: rebuild them
        // so a heading and its folder agree after a local move.
        self.sections = sections(&self.folders, &self.playlists, false);
    }

    /// The folder with `id`, when it is one of the person's.
    pub fn folder(&self, id: &str) -> Option<&FolderCard> {
        self.folders.iter().find(|folder| folder.id == id)
    }

    /// The playlists one container holds, in the tree's order (`root` for the
    /// `None` container).
    pub fn container(&self, folder: Option<&str>) -> Vec<&PlaylistCard> {
        self.playlists
            .iter()
            .filter(|playlist| container_of(playlist, &self.folders) == folder)
            .collect()
    }

    /// Counted bytes of what this answer holds in memory, for the lot's own
    /// measure (worker rule 4): real string lengths, never a process RSS.
    pub fn memory_bytes(&self) -> u64 {
        let mut total = std::mem::size_of::<LibraryTree>() as u64;
        for folder in &self.folders {
            total += 40 + (folder.id.len() + folder.title.len()) as u64;
        }
        for playlist in &self.playlists {
            total += 64
                + (playlist.id.len()
                    + playlist.title.len()
                    + playlist.role.len()
                    + playlist.owner.len()
                    + playlist.deezer_id.as_deref().map_or(0, str::len)
                    + playlist.cover.as_deref().map_or(0, str::len)
                    + playlist.folder_id.as_deref().map_or(0, str::len)) as u64;
        }
        total
    }
}

/// The container a playlist belongs to, as the SPA decides it
/// (`playlistfolders.js#containerOf`): only a folder this person owns counts, and
/// anything else is the root.
fn container_of<'tree>(
    playlist: &'tree PlaylistCard,
    folders: &'tree [FolderCard],
) -> Option<&'tree str> {
    let folder = playlist.folder_id.as_deref()?;
    folders
        .iter()
        .find(|candidate| candidate.id == folder)
        .map(|candidate| candidate.id.as_str())
}

/// `playlistfolders.js#groupPlaylists`, then `Library.svelte#buildSections`:
/// the folders in the person's order, « Sans dossier », « Partagées avec moi »,
/// « Depuis Deezer ». `filtering` keeps only the sections that have rows, which
/// is what a search does.
pub fn sections(
    folders: &[FolderCard],
    playlists: &[PlaylistCard],
    filtering: bool,
) -> Vec<Section> {
    use std::collections::HashMap;
    let mut groups: Vec<Section> = folders
        .iter()
        .map(|folder| Section {
            kind: SectionKind::Folder,
            key: format!("folder:{}", folder.id),
            title: folder.title.clone(),
            count: folder.count,
            rows: Vec::new(),
        })
        .collect();
    // `byId` in `groupPlaylists`: a folder id the client names must be one the
    // tree holds, or the row is unfiled.
    let index: HashMap<&str, usize> = folders
        .iter()
        .enumerate()
        .map(|(at, folder)| (folder.id.as_str(), at))
        .collect();
    let mut unfiled: Vec<PlaylistCard> = Vec::new();
    let mut imported: Vec<PlaylistCard> = Vec::new();
    for playlist in playlists {
        match playlist
            .folder_id
            .as_deref()
            .and_then(|folder| index.get(folder))
        {
            Some(at) => groups[*at].rows.push(playlist.clone()),
            None if playlist.folder_id.is_none() && playlist.deezer_id.is_some() => {
                imported.push(playlist.clone());
            }
            None => unfiled.push(playlist.clone()),
        }
    }
    let shared: Vec<PlaylistCard> = unfiled
        .iter()
        .chain(imported.iter())
        .filter(|playlist| playlist.shared)
        .cloned()
        .collect();
    let root: Vec<PlaylistCard> = unfiled
        .into_iter()
        .filter(|playlist| !playlist.shared)
        .collect();
    let imported: Vec<PlaylistCard> = imported
        .into_iter()
        .filter(|playlist| !playlist.shared)
        .collect();

    let mut out = groups;
    if !root.is_empty() {
        out.push(Section {
            kind: SectionKind::Root,
            key: "root".to_owned(),
            title: "Sans dossier".to_owned(),
            count: root.len() as u32,
            rows: root,
        });
    }
    if !shared.is_empty() {
        out.push(Section {
            kind: SectionKind::Shared,
            key: "shared".to_owned(),
            title: "Partagées avec moi".to_owned(),
            count: shared.len() as u32,
            rows: shared,
        });
    }
    if !imported.is_empty() {
        out.push(Section {
            kind: SectionKind::Imported,
            key: "imported".to_owned(),
            title: "Depuis Deezer".to_owned(),
            count: imported.len() as u32,
            rows: imported,
        });
    }
    if filtering {
        out.retain(|section| !section.rows.is_empty());
    }
    out
}

/// `playlistfolders.js#moveItem`: one row moved, both ends clamped.
pub fn move_item<T: Clone>(list: &[T], from: usize, to: usize) -> Vec<T> {
    if list.is_empty() {
        return Vec::new();
    }
    let from = from.min(list.len() - 1);
    let to = to.min(list.len() - 1);
    let mut next = list.to_vec();
    if from == to {
        return next;
    }
    let item = next.remove(from);
    next.insert(to, item);
    next
}

/// `playlistfolders.js#idsOf`.
pub fn ids_of<T: HasId>(rows: &[T]) -> Vec<String> {
    rows.iter()
        .map(HasId::id)
        .filter(|id| !id.is_empty())
        .collect()
}

/// What `ids_of` reads: a folder row and a playlist row both have one.
pub trait HasId {
    fn id(&self) -> String;
}

impl HasId for FolderCard {
    fn id(&self) -> String {
        self.id.clone()
    }
}

impl HasId for PlaylistCard {
    fn id(&self) -> String {
        self.id.clone()
    }
}

/// `playlistfolders.js#orderFolders`: the ids' order first, anything the list did
/// not name keeps its place at the end (`Infinity`, then the old index).
pub fn order_folders(folders: &[FolderCard], ids: &[String]) -> Vec<FolderCard> {
    let mut indexed: Vec<(usize, &FolderCard)> = folders.iter().enumerate().collect();
    let rank = |folder: &FolderCard, index: usize| {
        ids.iter()
            .position(|id| *id == folder.id)
            .unwrap_or(ids.len() + index)
    };
    indexed.sort_by_key(|(index, folder)| rank(folder, *index));
    indexed
        .into_iter()
        .enumerate()
        .map(|(position, (_, folder))| FolderCard {
            position: position as i64,
            ..folder.clone()
        })
        .collect()
}

/// `playlistfolders.js#orderContainer`: the target container's rows in `ids`
/// order, then any resident the list omitted; every other container keeps its
/// own rows in its own order, and the whole answer is folders first (in folder
/// order) then the root — exactly the buckets the SPA rebuilds.
///
/// A playlist NAMED by `ids` but sitting in another container moves into the
/// target one: that is how a move is sent (the destination's complete order).
pub fn order_container(
    playlists: &[PlaylistCard],
    folders: &[FolderCard],
    folder: Option<&str>,
    ids: &[String],
) -> Vec<PlaylistCard> {
    use std::collections::HashMap;
    // A container that is not in `folders` (deleted on another device while
    // this screen still showed it) is the root: the rows named for it must land
    // somewhere `emit` walks, never vanish from the tree.
    let folder = folder.filter(|id| folders.iter().any(|known| known.id == *id));
    // Each row's new container and rank: named rows go to the target at their
    // `ids` rank; every other row keeps its container and its order (ranked
    // after the named ones, which no bucket can see).
    let rank: HashMap<&str, usize> = ids
        .iter()
        .enumerate()
        .map(|(at, id)| (id.as_str(), at))
        .collect();
    let mut rows: Vec<(Option<String>, usize, usize, &PlaylistCard)> = playlists
        .iter()
        .enumerate()
        .map(|(index, playlist)| {
            let named = rank.get(playlist.id.as_str());
            let container = match named {
                Some(_) => folder.map(str::to_owned),
                None => container_of(playlist, folders).map(str::to_owned),
            };
            let place = named.copied().unwrap_or(ids.len() + index);
            (container, place, index, playlist)
        })
        .collect();
    rows.sort_by_key(|(_, place, index, _)| (*place, *index));

    // The SPA's bucket order: the folders as they are, then the root.
    let mut out: Vec<PlaylistCard> = Vec::with_capacity(playlists.len());
    let emit = |container: Option<&str>, out: &mut Vec<PlaylistCard>| {
        for (position, (_, _, _, playlist)) in rows
            .iter()
            .filter(|(row_container, _, _, _)| row_container.as_deref() == container)
            .enumerate()
        {
            out.push(PlaylistCard {
                folder_id: container.map(str::to_owned),
                position: Some(position as i64),
                ..(*playlist).clone()
            });
        }
    };
    for group in folders {
        emit(Some(group.id.as_str()), &mut out);
    }
    emit(None, &mut out);
    out
}

/// `playlistfolders.js#containerIds`: the ids of one container, in its order.
pub fn container_ids(tree: &LibraryTree, folder: Option<&str>) -> Vec<String> {
    tree.container(folder)
        .into_iter()
        .map(|playlist| playlist.id.clone())
        .filter(|id| !id.is_empty())
        .collect()
}

// -- the other lists ----------------------------------------------------------

/// One followed artist (`/me/artists`), as the « Artistes » grid draws it.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ArtistRow {
    pub id: String,
    pub name: String,
    /// `/api/cover/<id>`, or `None` for the initialled disc.
    pub picture: Option<String>,
    pub tracks: u32,
    pub plays: u32,
    /// When it was followed (ISO date-time) — what « Ajoutés récemment » sorts by.
    pub starred: String,
}

/// One kept album (`/me/albums`), as its card draws it.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct AlbumCard {
    pub id: String,
    pub title: String,
    pub cover: Option<String>,
    pub artist: String,
    pub year: String,
    pub tracks: u32,
}

/// `/api/upload/usage` — the quota bar.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct UploadUsageRow {
    pub used: u64,
    pub quota: u64,
    pub unlimited: bool,
}

/// What one `POST /api/upload` did (`Library.svelte#onFiles`'s three toasts).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct UploadOutcome {
    /// Files the server imported (`count`).
    pub imported: u32,
    /// Names it set aside: a format it does not read, or over the quota.
    pub skipped: Vec<String>,
    /// The quota stopped at least one of them.
    pub quota_exceeded: bool,
}

impl UploadUsageRow {
    /// How full the bar is, 0…100 (`Library.svelte#usagePct`).
    pub fn percent(&self) -> f64 {
        if self.quota == 0 {
            return 0.0;
        }
        ((self.used as f64 / self.quota as f64) * 100.0).min(100.0)
    }
}

/// `/api/me/favorite-ids` — the ids only, for the hearts and the car's counter.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct FavoriteIdSet {
    pub tracks: Vec<String>,
    pub albums: Vec<String>,
    pub artists: Vec<String>,
    pub playlists: Vec<String>,
    /// A dislike is NOT a star (`FavoriteIds`'s own comment).
    pub disliked: Vec<String>,
    pub disliked_artists: Vec<String>,
}

/// One event of the listening history, with the row a tap plays.
#[derive(Debug, Clone, PartialEq)]
pub struct HistoryEventRow {
    pub id: i64,
    /// The server's local ISO time, kept as text: the UI groups by the DEVICE's
    /// day, and the core owns no calendar.
    pub at: String,
    pub listened: u32,
    /// `1` a listen, `-1` a skip, `0` neither (`listening.py`'s verdict).
    pub outcome: i32,
    pub source: Option<String>,
    pub track: Row,
}

/// The keyset cursor of the next page: BOTH halves travel together.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct HistoryCursorRow {
    pub before: String,
    pub before_id: i64,
}

/// One artist of the 30-day summary.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TopArtist {
    pub id: String,
    pub name: String,
    pub cover: Option<String>,
    pub count: u32,
}

/// One title of the 30-day summary.
#[derive(Debug, Clone, PartialEq)]
pub struct TopTrack {
    pub row: Row,
    pub count: u32,
}

/// The last 30 days, in figures — what the history screen's first card states.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct HistorySummaryRow {
    pub days: u32,
    pub listens: u32,
    pub skips: u32,
    pub minutes: u32,
    pub top_artists: Vec<TopArtist>,
    pub top_tracks: Vec<TopTrack>,
}

impl HistorySummaryRow {
    /// `History.svelte#emptyHistory`: a history with nothing at all needs the
    /// empty state, not a 30-day card full of zeros.
    pub fn is_empty(&self) -> bool {
        self.listens == 0
            && self.skips == 0
            && self.minutes == 0
            && self.top_artists.is_empty()
            && self.top_tracks.is_empty()
    }
}

/// One page of the history, with the cursor of the next one.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct HistoryPage {
    pub events: Vec<HistoryEventRow>,
    pub next: Option<HistoryCursorRow>,
    pub summary: HistorySummaryRow,
}

// -- what a screen asks -------------------------------------------------------

impl Core {
    // -- playlists and folders ------------------------------------------------

    /// The playlist tree as this device last saw it — the list this process
    /// holds, else the CACHE directory's copy; no request.
    pub fn cached_library_playlists(&self) -> Option<LibraryTree> {
        if let Some(list) = self.kept_playlist_list() {
            return Some(tree_of(&list));
        }
        let body = store::read(self, store::PLAYLISTS, "")?;
        let answer = wire::parse_playlists(&body).ok()?;
        Some(tree_of(&answer))
    }

    /// `userPlaylists()`: the tree this process holds (**0 requests**), or ONE
    /// `GET /api/me/playlists` on the `User` lane — the first time, and after a
    /// write changed it (`library/life.rs`). Every caller asking while it flies
    /// shares it; the answer is kept for the next visit and a restart.
    pub async fn library_playlists(&self) -> Result<LibraryTree, CoreError> {
        let list = self.playlist_list_now().await?;
        Ok(tree_of(&list))
    }

    /// Whether this server has the playlist-folder routes at all (rule 7): one
    /// `OPTIONS` on the `Prefetch` lane asks the route's existence, never a
    /// screen's opening path, and `None` (a doubt) must not hide the feature.
    pub async fn folders_supported(&self) -> Option<bool> {
        let api = self.api().ok()?;
        api.has_route(Feature::Folders.probe()).await
    }

    /// `POST /api/playlist-folders` — a new folder, with the id THIS client
    /// chose (`actions.js#newFolderId`, so a retried POST returns the same
    /// folder instead of making a second one).
    ///
    /// The local tree gains the folder at the end first, the way the SPA's store
    /// does; a refusal answers `Err` and the caller keeps the tree it drew.
    pub async fn create_folder(&self, title: &str) -> Result<LibraryTree, CoreError> {
        let title = title.trim();
        if title.is_empty() {
            return Err(CoreError::Invalid {
                detail: "Le nom du dossier ne peut pas être vide".to_owned(),
            });
        }
        let api = self.api()?;
        let mut tree = self.tree_now().await?;
        let _writing = self.playlist_list().writing();
        let id = new_folder_id();
        let position = tree
            .folders
            .iter()
            .map(|folder| folder.position)
            .max()
            .unwrap_or(-1)
            + 1;
        tree.folders.push(FolderCard {
            id: id.clone(),
            title: title.to_owned(),
            position,
            count: 0,
        });
        tree.regroup();
        let restore = Drawn::new(self, &tree, |now| {
            now.folders.retain(|folder| folder.id != id);
            // Something was moved into it meanwhile: back to « Sans dossier ».
            for playlist in &mut now.playlists {
                playlist.folder_id.take_if(|folder| *folder == id);
            }
        });
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            api.create_playlist_folder(title, Some(&id)).await?;
            Ok::<_, CoreError>(tree)
        }
        .await;
        note_traffic(self, &api, before);
        answer.map(|tree| restore.accepted(tree))
    }

    /// `PATCH /api/playlist-folders/<id>` — rename one of the person's folders.
    pub async fn rename_folder(&self, id: &str, title: &str) -> Result<LibraryTree, CoreError> {
        let title = title.trim();
        if title.is_empty() {
            return Err(CoreError::Invalid {
                detail: "Le nom du dossier ne peut pas être vide".to_owned(),
            });
        }
        let api = self.api()?;
        let mut tree = self.tree_now().await?;
        let _writing = self.playlist_list().writing();
        let folder = tree
            .folders
            .iter_mut()
            .find(|folder| folder.id == id)
            .ok_or_else(|| CoreError::Invalid {
                detail: "Ce dossier n'existe plus".to_owned(),
            })?;
        let previous = std::mem::replace(&mut folder.title, title.to_owned());
        tree.regroup();
        let restore = Drawn::new(self, &tree, |now| {
            let folder = now.folders.iter_mut().find(|folder| folder.id == id);
            if let Some(folder) = folder.filter(|folder| folder.title == title) {
                folder.title = previous;
            }
        });
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            api.rename_playlist_folder(id, title).await?;
            Ok::<_, CoreError>(tree)
        }
        .await;
        note_traffic(self, &api, before);
        answer.map(|tree| restore.accepted(tree))
    }

    /// `DELETE /api/playlist-folders/<id>` — the folder goes, its playlists move
    /// to « Sans dossier » (the server cascades the placements; the local tree
    /// mirrors it, `actions.js#deleteFolder`).
    ///
    /// The answer carries what « Annuler » needs ([`FolderDeleted`]): the
    /// folder's id and title, and the order of the playlists it held — the
    /// server's (`r?.playlists`), else the one this device drew.
    pub async fn delete_folder(&self, id: &str) -> Result<FolderDeleted, CoreError> {
        let api = self.api()?;
        let mut tree = self.tree_now().await?;
        let _writing = self.playlist_list().writing();
        let Some(folder) = tree.folders.iter().find(|folder| folder.id == id).cloned() else {
            return Err(CoreError::Invalid {
                detail: "Ce dossier n'existe plus".to_owned(),
            });
        };
        // What it held, BEFORE the folder goes: `actions.js#deleteFolder` sends
        // them to the END of « Sans dossier », and their count is what the toast
        // states.
        let released = container_ids(&tree, Some(id));
        let at = tree
            .folders
            .iter()
            .position(|folder| folder.id == id)
            .unwrap_or_default();
        let mut root_ids = container_ids(&tree, None);
        root_ids.extend(released.iter().cloned());
        tree.folders.retain(|folder| folder.id != id);
        tree.playlists = order_container(&tree.playlists, &tree.folders, None, &root_ids);
        tree.regroup();
        let back = (folder.clone(), released.clone());
        let restore = Drawn::new(self, &tree, move |now| {
            let (folder, held) = back;
            let id = folder.id.clone();
            if now.folder(&id).is_none() {
                now.folders.insert(at.min(now.folders.len()), folder);
            }
            // What it held comes back, but for what was filed elsewhere since.
            let root = container_ids(now, None);
            let held: Vec<String> = held.into_iter().filter(|id| root.contains(id)).collect();
            now.playlists = order_container(&now.playlists, &now.folders, Some(&id), &held);
        });
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            let held = api.delete_playlist_folder(id).await?;
            Ok::<_, CoreError>(FolderDeleted {
                tree,
                id: folder.id,
                title: folder.title,
                playlists: held.unwrap_or(released),
            })
        }
        .await;
        note_traffic(self, &api, before);
        answer.map(|mut deleted| {
            deleted.tree = restore.accepted(std::mem::take(&mut deleted.tree));
            deleted
        })
    }

    /// « Annuler » after « Supprimer le dossier » (`actions.js#restoreFolder`):
    /// `POST /api/playlist-folders {id, title}` with the folder's OWN id, then —
    /// when it held playlists — ONE `PUT /api/playlist-folders/<id>/order
    /// {playlists}` with the order the deletion answered. Nothing is re-read:
    /// the tree is patched the way the SPA's store is (the folder at the end,
    /// open, its playlists back in it in that order).
    ///
    /// Offline it is refused before anything moves (`offlineFolders()`). A
    /// refused `POST` changes nothing; a `PUT` refused after the folder came
    /// back keeps the folder (the SPA does not roll it back either): the `Err`
    /// is « Impossible de restaurer le dossier », and the tree this device
    /// keeps ([`Core::cached_library_playlists`]) holds the folder.
    pub async fn restore_folder(
        &self,
        id: &str,
        title: &str,
        playlists: &[String],
    ) -> Result<LibraryTree, CoreError> {
        let api = self.api()?;
        let mut tree = self.tree_now().await?;
        let _writing = self.playlist_list().writing();
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let created = api.create_playlist_folder(title, Some(id)).await;
        note_traffic(self, &api, before);
        created?;
        // As it is now: the request may have flown beside another change.
        tree = self.cached_library_playlists().unwrap_or(tree);
        // `playlistFolders.update([...list, {...folder, nb_playlists}])`, then
        // `orderContainer(replaced, folders, folder.id, order)`.
        if !tree.folders.iter().any(|folder| folder.id == id) {
            let position = tree
                .folders
                .iter()
                .map(|folder| folder.position)
                .max()
                .unwrap_or(-1)
                + 1;
            tree.folders.push(FolderCard {
                id: id.to_owned(),
                title: title.to_owned(),
                position,
                count: playlists.len() as u32,
            });
        }
        tree.playlists = order_container(&tree.playlists, &tree.folders, Some(id), playlists);
        tree.regroup();
        self.keep_tree(&tree);
        if !playlists.is_empty() {
            let before = traffic(&api);
            let put = api.reorder_playlist_container(Some(id), playlists).await;
            note_traffic(self, &api, before);
            put?;
        }
        Ok(self.cached_library_playlists().unwrap_or(tree))
    }

    /// « Nouvelle playlist ici » on a folder's ⋯ (`Library.svelte#newPlaylistIn`):
    /// ONE `POST /api/playlists {title, tracks: [], folder}`, then the card is
    /// upserted at the head of the list in that folder (`upsertPlaylistLocal`,
    /// newest first like the server) and the list's debounced refetch is armed
    /// (`invalidatePlaylists()`): no read in between. Answers the new
    /// playlist's id (the page the screen opens) and the patched tree.
    ///
    /// Nothing is optimistic before the answer: a name without a playlist would
    /// be a lie, and the id is the server's.
    pub async fn create_playlist_in(
        &self,
        title: &str,
        folder: Option<&str>,
    ) -> Result<(String, LibraryTree), CoreError> {
        let title = title.trim();
        if title.is_empty() {
            return Err(CoreError::Invalid {
                detail: "Le nom de la playlist ne peut pas être vide".to_owned(),
            });
        }
        let api = self.api()?;
        let mut tree = self.tree_now().await?;
        let _writing = self.playlist_list().writing();
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let created = api.create_playlist(title, &[], folder).await;
        note_traffic(self, &api, before);
        let created = created?;
        // As it is now: the request may have flown beside another change.
        tree = self.cached_library_playlists().unwrap_or(tree);
        let id = created.id.as_str().to_owned();
        let folder_id = created
            .folder_id
            .clone()
            .or_else(|| folder.map(str::to_owned))
            .filter(|folder| tree.folder(folder).is_some());
        match tree.playlists.iter_mut().find(|card| card.id == id) {
            Some(card) => {
                card.title = title.to_owned();
                card.folder_id = folder_id;
            }
            None => tree.playlists.insert(
                0,
                PlaylistCard {
                    id: id.clone(),
                    deezer_id: created.deezer_id.clone(),
                    title: title.to_owned(),
                    cover: None,
                    tracks: 0,
                    shared: false,
                    role: "owner".to_owned(),
                    owner: String::new(),
                    editable: true,
                    can_manage: true,
                    folder_id,
                    position: None,
                },
            ),
        }
        tree.regroup();
        self.keep_tree(&tree);
        self.invalidate_playlists();
        Ok((id, tree))
    }

    /// `actions.js#reorderFolders`: the tree takes the order at once, and ONE
    /// `PUT /api/playlist-folders/order` leaves [`ORDER_DELAY`] after the LAST
    /// reorder of the folders, carrying the order as it then stands
    /// (`scheduleOrder("folders", …)`, `library/order.rs`).
    ///
    /// A call a later one replaced answers `Ok` at once; the last one answers
    /// the request's outcome. A refusal keeps the tree as the person made it
    /// (`putOrder` does not roll back: « Ordre non enregistré », « Réessayer »).
    pub async fn reorder_folders(&self, ids: &[String]) -> Result<LibraryTree, CoreError> {
        let api = self.api()?;
        let mut tree = self.tree_now().await?;
        let _writing = self.playlist_list().writing();
        tree.folders = order_folders(&tree.folders, ids);
        tree.regroup();
        self.keep_tree(&tree);
        let ids: Vec<String> = tree
            .folders
            .iter()
            .map(|folder| folder.id.clone())
            .collect();
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        order::schedule(self, api, order::Order::Folders(ids)).await?;
        Ok(tree)
    }

    /// `actions.js#reorderContainer`: the same for ONE container — the order of
    /// « Sans dossier » (`folder` `None`) or of one folder, keyed by it, so a
    /// burst on two containers is two requests and a burst on one is one.
    pub async fn reorder_container(
        &self,
        folder: Option<&str>,
        ids: &[String],
    ) -> Result<LibraryTree, CoreError> {
        let api = self.api()?;
        let mut tree = self.tree_now().await?;
        let _writing = self.playlist_list().writing();
        // The same guard as `move_playlist_to`: a folder that is gone is a
        // cause, not a request the server can only refuse.
        if let Some(folder) = folder
            && tree.folder(folder).is_none()
        {
            return Err(CoreError::Invalid {
                detail: "Ce dossier n'existe plus".to_owned(),
            });
        }
        tree.playlists = order_container(&tree.playlists, &tree.folders, folder, ids);
        tree.regroup();
        self.keep_tree(&tree);
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let order = order::Order::Container(folder.map(str::to_owned), ids.to_vec());
        order::schedule(self, api, order).await?;
        Ok(tree)
    }

    /// `actions.js#movePlaylistTo`: the playlist goes to the END of its new
    /// container locally, and the ONE request is the destination's order (a move
    /// into a folder is the same call as reordering it — the server's own rule).
    ///
    /// Offline this answers `Offline` **before the local move**, exactly like
    /// `movePlaylistTo`'s `if (!get(online)) { offlineFolders(); return false; }`
    /// — which is the acceptance's "the move rolls back with Réessayer".
    pub async fn move_playlist_to(
        &self,
        playlist_id: &str,
        folder: Option<&str>,
    ) -> Result<LibraryTree, CoreError> {
        let api = self.api()?;
        let mut tree = self.tree_now().await?;
        let _writing = self.playlist_list().writing();
        if let Some(folder) = folder
            && tree.folder(folder).is_none()
        {
            return Err(CoreError::Invalid {
                detail: "Ce dossier n'existe plus".to_owned(),
            });
        }
        let playlist = tree
            .playlists
            .iter()
            .find(|playlist| playlist.id == playlist_id)
            .cloned()
            .ok_or_else(|| CoreError::Invalid {
                detail: "Cette playlist n'existe plus".to_owned(),
            })?;
        if container_of(&playlist, &tree.folders) == folder {
            // Already there: no request at all (`movePlaylistTo` returns true).
            return Ok(tree);
        }
        let from = container_of(&playlist, &tree.folders).map(str::to_owned);
        let at = container_ids(&tree, from.as_deref())
            .iter()
            .position(|id| id == playlist_id)
            .unwrap_or_default();
        let ids: Vec<String> = container_ids(&tree, folder)
            .into_iter()
            .filter(|id| id != playlist_id)
            .chain(std::iter::once(playlist_id.to_owned()))
            .collect();
        tree.playlists = order_container(&tree.playlists, &tree.folders, folder, &ids);
        tree.regroup();
        let restore = Drawn::new(self, &tree, |now| {
            let here = now
                .playlists
                .iter()
                .find(|playlist| playlist.id == playlist_id)
                .is_some_and(|playlist| container_of(playlist, &now.folders) == folder);
            // Moved again since: that move is the person's last word.
            if here {
                let mut ids = container_ids(now, from.as_deref());
                ids.insert(at.min(ids.len()), playlist_id.to_owned());
                now.playlists =
                    order_container(&now.playlists, &now.folders, from.as_deref(), &ids);
            }
        });
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            api.reorder_playlist_container(folder, &ids).await?;
            Ok::<_, CoreError>(tree)
        }
        .await;
        note_traffic(self, &api, before);
        answer.map(|tree| restore.accepted(tree))
    }

    // -- favourites and the light ids -----------------------------------------

    /// The favourites as this device last saw them — disk only, no request. The
    /// 8 000 rows are rebuilt from the kept body by the same converter a live
    /// answer goes through.
    pub fn cached_favorites(&self) -> Option<Vec<Row>> {
        let body = store::read(self, store::FAVORITES, "")?;
        let mut rows = wire::parse_favorites(&body).ok()?;
        self.over_kept_stars(&mut rows);
        Some(rows)
    }

    /// `GET /api/me/favorites` — ONE request for the whole list (the server
    /// answers every star in one query), kept for the next visit.
    pub async fn favorites(&self) -> Result<Vec<Row>, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            let session = self.session_mark();
            let asked = crate::offline::now_ms();
            let body = wire::fetch_favorites(&api).await?;
            let mut rows = wire::parse_favorites(&body)?;
            self.still(&session)?;
            keep(self, store::FAVORITES, "", &body);
            self.over_fresh_stars(&mut rows, asked);
            Ok::<_, CoreError>(rows)
        }
        .await;
        note_traffic(self, &api, before);
        answer
    }

    /// The starred ids, from the device's copy when there is one.
    pub fn cached_favorite_ids(&self) -> Option<FavoriteIdSet> {
        let body = store::read(self, store::FAVORITE_IDS, "")?;
        let answer: FavoriteIds = wire::parse("/me/favorite-ids", &body).ok()?;
        Some(wire::favorite_ids_from(&answer))
    }

    /// `GET /api/me/favorite-ids` — the light route: four short arrays, no
    /// titles. The car's tiles count it, and every heart reads it.
    pub async fn favorite_ids(&self) -> Result<FavoriteIdSet, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            let body = wire::fetch_favorite_ids(&api).await?;
            let parsed: FavoriteIds = wire::parse("/me/favorite-ids", &body)?;
            keep(self, store::FAVORITE_IDS, "", &body);
            let ids = wire::favorite_ids_from(&parsed);
            self.seed_liked(&ids.tracks, &ids.disliked_artists);
            Ok::<_, CoreError>(ids)
        }
        .await;
        note_traffic(self, &api, before);
        answer
    }

    // -- artists, albums, uploads, dislikes, unavailable ----------------------

    pub fn cached_artists(&self) -> Option<Vec<ArtistRow>> {
        let body = store::read(self, store::ARTISTS, "")?;
        let answer: nz_model::ArtistList = wire::parse("/me/artists", &body).ok()?;
        Some(wire::artist_rows(&answer))
    }

    /// `GET /api/me/artists` — the followed artists, ONE request.
    pub async fn artists(&self) -> Result<Vec<ArtistRow>, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            let body = wire::fetch_artists(&api).await?;
            let parsed: nz_model::ArtistList = wire::parse("/me/artists", &body)?;
            keep(self, store::ARTISTS, "", &body);
            Ok::<_, CoreError>(wire::artist_rows(&parsed))
        }
        .await;
        note_traffic(self, &api, before);
        answer
    }

    pub fn cached_albums(&self) -> Option<Vec<AlbumCard>> {
        let body = store::read(self, store::ALBUMS, "")?;
        let answer: nz_model::AlbumList = wire::parse("/me/albums", &body).ok()?;
        Some(wire::album_cards(&answer))
    }

    /// `GET /api/me/albums` — the kept albums, ONE request.
    pub async fn albums(&self) -> Result<Vec<AlbumCard>, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            let body = wire::fetch_albums(&api).await?;
            let parsed: nz_model::AlbumList = wire::parse("/me/albums", &body)?;
            keep(self, store::ALBUMS, "", &body);
            Ok::<_, CoreError>(wire::album_cards(&parsed))
        }
        .await;
        note_traffic(self, &api, before);
        answer
    }

    /// « Mes fichiers » as this device last saw them.
    pub fn cached_local(&self) -> Option<Vec<Row>> {
        let body = store::read(self, store::LOCAL, "")?;
        wire::parse_local(&body).ok()
    }

    /// `GET /api/me/local` — the person's own files, ONE request.
    pub async fn local(&self) -> Result<Vec<Row>, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            let body = wire::fetch_local(&api).await?;
            let rows = wire::parse_local(&body)?;
            keep(self, store::LOCAL, "", &body);
            Ok::<_, CoreError>(rows)
        }
        .await;
        note_traffic(self, &api, before);
        answer
    }

    /// The upload quota as this device last saw it.
    pub fn cached_upload_usage(&self) -> Option<UploadUsageRow> {
        let body = store::read(self, store::UPLOAD_USAGE, "")?;
        let answer: nz_model::UploadUsage = wire::parse("/upload/usage", &body).ok()?;
        Some(UploadUsageRow::from(&answer))
    }

    /// `GET /api/upload/usage` — this person's uploads against their cap.
    pub async fn upload_usage(&self) -> Result<UploadUsageRow, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            let body = wire::fetch_upload_usage(&api).await?;
            let parsed: nz_model::UploadUsage = wire::parse("/upload/usage", &body)?;
            keep(self, store::UPLOAD_USAGE, "", &body);
            Ok::<_, CoreError>(UploadUsageRow::from(&parsed))
        }
        .await;
        note_traffic(self, &api, before);
        answer
    }

    /// `POST /api/upload` — ONE audio file the person picked (`api.upload`).
    ///
    /// `path` is a file on this device (the app copies what the picker gave it
    /// into its cache first: a `content://` address is not a path); the server
    /// imports it on the spot as one of « Mes fichiers ». One file per call, so
    /// the screen counts « 2 / 5 » and a failure costs one file. Sent on the
    /// Bulk lane: it yields to what is playing (rule 1) — on the DEVICE. The
    /// server is not told « background » (`Api::upload_file_asked`): it would
    /// answer « busy » once the bytes had crossed the link, and the file would
    /// fail. The SPA sends each file the same way (`Library.svelte#onFiles`).
    pub async fn upload_file(&self, path: &str, name: &str) -> Result<UploadOutcome, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = api
            .upload_file_asked(std::path::Path::new(path), name)
            .await;
        note_traffic(self, &api, before);
        let body = answer?;
        // « Mes fichiers » and the quota changed: the copies on disk are stale.
        store::forget(self, store::UPLOAD_USAGE, "");
        store::forget(self, store::LOCAL, "");
        Ok(wire::upload_outcome(&body))
    }

    /// `POST /api/sync` — « Synchroniser depuis Deezer » (admin): the server
    /// starts its own background sync; [`Core::deezer_sync_running`] follows it.
    pub async fn deezer_sync_start(&self) -> Result<(), CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = api.sync().await;
        note_traffic(self, &api, before);
        answer.map(|_| ()).map_err(CoreError::from)
    }

    /// `GET /api/sync/status` — is the server's sync still running?
    pub async fn deezer_sync_running(&self) -> Result<bool, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = api.sync_status().await;
        note_traffic(self, &api, before);
        let running = answer
            .map(|status| status.running)
            .map_err(CoreError::from)?;
        // `actions.js#runDeezerSync`: the sync is over, the playlists and the
        // hearts are read again.
        if !running {
            self.invalidate_playlists();
            self.reload_hearts().await;
        }
        Ok(running)
    }

    /// The dislikes as this device last saw them.
    pub fn cached_dislikes(&self) -> Option<Vec<Row>> {
        let body = store::read(self, store::DISLIKES, "")?;
        wire::parse_tracks("/me/dislikes", &body).ok()
    }

    /// `GET /api/me/dislikes` — the titles the person said they do not like.
    pub async fn dislikes(&self) -> Result<Vec<Row>, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            // A title removed while the list flew is still in the answer: asked
            // once more, then the device's copy (which lost it) speaks.
            let mut rows = Vec::new();
            for _ in 0..2 {
                let mark = self.edits().mark(store::DISLIKES, "");
                let body = wire::fetch_dislikes(&api).await?;
                rows = wire::parse_tracks("/me/dislikes", &body)?;
                if self.edits().settled(&mark) {
                    keep(self, store::DISLIKES, "", &body);
                    return Ok(rows);
                }
            }
            Ok::<_, CoreError>(self.cached_dislikes().unwrap_or(rows))
        }
        .await;
        note_traffic(self, &api, before);
        answer
    }

    /// « Retirer » on the dislikes list (`DislikedTracks.svelte#remove`): the
    /// menu's own write, on the title's own lane (a tap in the player and one
    /// here keep their order). ONE request: the title leaves the kept list
    /// instead of the list being asked again, so the next visit paints without
    /// it, with or without a link.
    pub async fn remove_dislike(&self, key: &str) -> Result<(), CoreError> {
        let _edit = self.edits().begin(store::DISLIKES, "");
        self.set_track_dislike(key, false).await?;
        if let Some(body) = store::read(self, store::DISLIKES, "") {
            match wire::without_track(&body, crate::actions::reference_of(key)) {
                Some(left) => {
                    let _ = store::write(self, store::DISLIKES, "", &left);
                }
                // Not a body this build reads: never a copy that lies.
                None => store::forget(self, store::DISLIKES, ""),
            }
        }
        Ok(())
    }

    /// The ids « Télécharger la liste » archives for the favourites
    /// (`Library.svelte#archiveFavorites`): the whole list this device holds,
    /// Deezer titles only — **0 requests**. Sent by lots
    /// ([`Core::archive_tracks`]).
    pub fn favorites_archive_refs(&self) -> Vec<String> {
        crate::playlist::archive_refs(&self.cached_favorites().unwrap_or_default())
    }

    /// The unavailable rows as this device last saw them.
    pub fn cached_unavailable(&self) -> Option<Vec<Row>> {
        let body = store::read(self, store::UNAVAILABLE, "")?;
        wire::parse_tracks("/unavailable", &body).ok()
    }

    /// « dans {playlists} » of each dead row (`UnavailableList.svelte`), in the
    /// rows' own order: the playlists the server named for it (only those the
    /// person may open, `availability.py#_unavailable_entry`), joined with
    /// « , »; empty for a row in none. Read from the copy [`Self::unavailable`]
    /// kept — no request.
    pub fn unavailable_places(&self) -> Vec<String> {
        store::read(self, store::UNAVAILABLE, "")
            .map(|body| wire::unavailable_places(&body))
            .unwrap_or_default()
    }

    /// `GET /api/unavailable` — the titles their provider no longer has, ONE
    /// request, asked when the leaf opens (never on the library's own load).
    pub async fn unavailable(&self) -> Result<Vec<Row>, CoreError> {
        let api = self.api()?;
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let before = traffic(&api);
        let answer = async {
            let body = wire::fetch_unavailable(&api).await?;
            let rows = wire::parse_tracks("/unavailable", &body)?;
            keep(self, store::UNAVAILABLE, "", &body);
            Ok::<_, CoreError>(rows)
        }
        .await;
        note_traffic(self, &api, before);
        answer
    }

    // -- history --------------------------------------------------------------

    /// The first page of the history for `outcome` (`""`: everything), from the
    /// device's copy.
    ///
    /// Only the FIRST page is kept: a cursor page is a position in a live log,
    /// not "the list" (`apicache.js` refuses `/history` for the same reason).
    pub fn cached_history(&self, outcome: &str) -> Option<HistoryPage> {
        let body = store::read(self, store::HISTORY, outcome)?;
        let answer: History = wire::parse("/history", &body).ok()?;
        Some(wire::history_page(&answer))
    }

    /// `GET /api/history?…` — one page of the person's own listens, newest
    /// first, with the 30-day summary. `before`/`before_id` are the cursor the
    /// previous page answered; both or neither.
    pub async fn history(
        &self,
        outcome: Option<&str>,
        before: Option<&str>,
        before_id: Option<i64>,
        limit: u32,
    ) -> Result<HistoryPage, CoreError> {
        let api = self.api()?;
        let limit = limit.clamp(1, 200);
        let filter = outcome.unwrap_or("");
        let path = wire::history_path(outcome, before, before_id, limit);
        let first_page = before.is_none() && before_id.is_none();
        let api = Arc::new(api.with_tag(TAG_LIBRARY));
        let started = traffic(&api);
        let answer = async {
            let body = wire::fetch_history(&api, &path).await?;
            let parsed: History = wire::parse(&path, &body)?;
            if first_page {
                keep(self, store::HISTORY, filter, &body);
            }
            Ok::<_, CoreError>(wire::history_page(&parsed))
        }
        .await;
        note_traffic(self, &api, started);
        answer
    }

    // -- internals ------------------------------------------------------------

    /// The tree a mutation starts from: the device's copy, or ONE request when
    /// this device never opened the leaf (the SPA's `userPlaylists()` would ask
    /// it too).
    async fn tree_now(&self) -> Result<LibraryTree, CoreError> {
        // The list in memory even when a refresh waits: the SPA's folder writes
        // work on its store as it stands (`actions.js#createFolder`).
        match self.cached_library_playlists() {
            Some(tree) => Ok(tree),
            None => self.library_playlists().await,
        }
    }

    /// Keeps the optimistic tree on the device: the next visit — and a restart —
    /// paints what the person just did, before any request answers.
    fn keep_tree(&self, tree: &LibraryTree) {
        // What the server said of each playlist and the tree does not carry (a
        // version, a description): kept from the list in memory.
        let known: std::collections::HashMap<String, nz_model::Playlist> = self
            .kept_playlist_list()
            .map(|list| {
                list.playlists
                    .iter()
                    .map(|playlist| (playlist.id.as_str().to_owned(), playlist.clone()))
                    .collect()
            })
            .unwrap_or_default();
        let answer = PlaylistList {
            folders: tree
                .folders
                .iter()
                .map(|folder| nz_model::PlaylistFolder {
                    id: folder.id.clone(),
                    title: folder.title.clone(),
                    position: Some(folder.position),
                    nb_playlists: Some(folder.count),
                })
                .collect(),
            playlists: tree
                .playlists
                .iter()
                .map(|playlist| nz_model::Playlist {
                    id: nz_model::PlaylistId::new(&playlist.id),
                    deezer_id: playlist.deezer_id.clone(),
                    title: playlist.title.clone(),
                    cover: playlist.cover.clone(),
                    owner: Some(playlist.owner.clone()),
                    role: Some(playlist.role.clone()),
                    editable: playlist.editable,
                    can_manage: playlist.can_manage,
                    nb_tracks: playlist.tracks,
                    folder_id: playlist.folder_id.clone(),
                    position: playlist.position,
                    ..known.get(&playlist.id).cloned().unwrap_or_default()
                })
                .collect(),
        };
        let body = match serde_json::to_string(&answer) {
            Ok(body) => body,
            Err(error) => {
                tracing::debug!(%error, "the library tree was not written");
                return;
            }
        };
        // The SPA's folder writes patch its `playlists`/`playlistFolders` stores
        // and refetch nothing: the list in memory says what the person did.
        // Memory first: from here a read in flight no longer writes the file.
        self.patch_playlist_list(answer);
        self.playlist_list()
            .on_disk(|| keep(self, store::PLAYLISTS, "", &body));
    }
}

/// The tree from the server's answer, grouped.
fn tree_of(answer: &PlaylistList) -> LibraryTree {
    LibraryTree::new(
        answer.folders.iter().map(FolderCard::from).collect(),
        answer.playlists.iter().map(PlaylistCard::from).collect(),
    )
}

/// Keeps one body, reporting a cache that cannot write at debug level only: the
/// answer is already in hand and the next visit asks again.
fn keep(core: &Core, kind: &str, key: &str, body: &str) {
    if let Err(cause) = store::write(core, kind, key, body) {
        tracing::debug!(%cause, "a library cache file was not written");
    }
}

/// Takes ONE optimistic folder write back, unless [`Drawn::accepted`] said the
/// server took it. A refusal, a dead link mid-request or a dropped future (a
/// cancelled coroutine) all undo: the device's copy never holds a folder or a
/// move the server did not make.
///
/// Nothing serialises these writes (« Déplacer » while a folder is being
/// deleted): the tree from before is put back whole only when nobody touched it
/// since, else `undo` takes back this write's own folder or playlist.
struct Drawn<'a, F: FnOnce(&mut LibraryTree)> {
    core: &'a Core,
    /// Whose list it is: the next account's is never touched.
    generation: u64,
    /// The body before the write; `None` when the device had no copy.
    previous: Option<String>,
    /// The list in memory before the write, then as this write left it.
    memo: Option<Arc<PlaylistList>>,
    drawn: Option<Arc<PlaylistList>>,
    undo: Option<F>,
}

impl<'a, F: FnOnce(&mut LibraryTree)> Drawn<'a, F> {
    /// Keeps `tree`, the write already in it.
    fn new(core: &'a Core, tree: &LibraryTree, undo: F) -> Drawn<'a, F> {
        let previous = store::read(core, store::PLAYLISTS, "");
        let memo = core.kept_playlist_list();
        core.keep_tree(tree);
        Drawn {
            core,
            generation: core.playlist_list().generation(),
            previous,
            memo,
            drawn: core.kept_playlist_list(),
            undo: Some(undo),
        }
    }

    /// Whether the list is still the one this write drew.
    fn alone(&self) -> bool {
        match (self.core.kept_playlist_list(), &self.drawn) {
            (Some(now), Some(drawn)) => Arc::ptr_eq(&now, drawn),
            _ => false,
        }
    }

    /// The server accepted the write: the optimistic copy stays. Answers the
    /// tree as it is NOW, with what was done while the request flew.
    fn accepted(mut self, tree: LibraryTree) -> LibraryTree {
        self.undo = None;
        if self.alone() {
            return tree;
        }
        self.core.cached_library_playlists().unwrap_or(tree)
    }
}

impl<F: FnOnce(&mut LibraryTree)> Drop for Drawn<'_, F> {
    fn drop(&mut self) {
        let Some(undo) = self.undo.take() else {
            return;
        };
        if self.core.playlist_list().generation() != self.generation {
            return;
        }
        if !self.alone() {
            if let Some(mut tree) = self.core.cached_library_playlists() {
                undo(&mut tree);
                tree.regroup();
                self.core.keep_tree(&tree);
            }
            return;
        }
        self.core.restore_playlist_list(self.memo.take());
        self.core
            .playlist_list()
            .on_disk(|| match self.previous.as_deref() {
                Some(body) => keep(self.core, store::PLAYLISTS, "", body),
                None => store::forget(self.core, store::PLAYLISTS, ""),
            });
    }
}

// `nz_model::PlaylistId::new` exists for the tests' own fixtures; the tree it
// rebuilds is what `keep_tree` writes.

/// What one tag spent, as `nz-api` counts it (SC3).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
struct Totals {
    requests: u64,
    bytes_in: u64,
    bytes_out: u64,
}

fn traffic(api: &Api) -> Totals {
    api.stats()
        .into_iter()
        .find(|row| row.tag == TAG_LIBRARY)
        .map(|row| Totals {
            requests: row.requests,
            bytes_in: row.bytes_in,
            bytes_out: row.bytes_out,
        })
        .unwrap_or_default()
}

/// Books one leaf's traffic in the core's meter, so `NzCore::stats()` answers
/// what this screen cost without the UI counting anything itself.
fn note_traffic(core: &Core, api: &Api, before: Totals) {
    let after = traffic(api);
    let requests = after.requests.saturating_sub(before.requests);
    if requests == 0 {
        return;
    }
    core.meter().record(
        TAG_LIBRARY,
        after.bytes_in.saturating_sub(before.bytes_in),
        after.bytes_out.saturating_sub(before.bytes_out),
    );
    for _ in 1..requests {
        core.meter().record(TAG_LIBRARY, 0, 0);
    }
}

/// A v4-shaped UUID, chosen by this client so a retried `POST` cannot make two
/// folders (`actions.js#newFolderId`).
///
/// The bytes come from the clock, the process and a counter, mixed with FNV-1a:
/// no dependency for four lines, and the id must only be UNIQUE per client, not
/// unguessable (the server checks it belongs to the caller).
fn new_folder_id() -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|since| since.as_nanos() as u64)
        .unwrap_or(0);
    let mixed = store::fnv1a(
        &format!(
            "{nanos}-{}-{}",
            std::process::id(),
            COUNTER.fetch_add(1, Ordering::Relaxed)
        )
        .into_bytes(),
    );
    let other = store::fnv1a(&mixed.to_le_bytes());
    let mut bytes = [0u8; 16];
    bytes[..8].copy_from_slice(&mixed.to_be_bytes());
    bytes[8..].copy_from_slice(&other.to_be_bytes());
    // Version 4, variant 1 (`RFC 4122`, what the server's own `uuid.UUID` parses).
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    let hex: String = bytes.iter().map(|byte| format!("{byte:02x}")).collect();
    format!(
        "{}-{}-{}-{}-{}",
        &hex[0..8],
        &hex[8..12],
        &hex[12..16],
        &hex[16..20],
        &hex[20..32]
    )
}

#[cfg(test)]
mod tests;
