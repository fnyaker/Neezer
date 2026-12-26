//! The open lists' registry and the windowed list handles every long screen
//! draws (rule 4). Owned by **MB2**.
//!
//! A 4 000-row queue or an 8 000-track library never crosses the boundary
//! whole: Rust keeps the rows, the screen keeps a `ListHandle`, and
//! `window(start, count)` hands it the pages it is about to paint. Three things
//! follow from that, and each is measured in this file's tests:
//!
//! - **Filtering and sorting are `appcore`'s**, not a second spelling of them:
//!   every row's searchable text is folded ONCE (`appcore::fold`, the web app's
//!   own table, so "beyonce" finds "Beyoncé" and É sorts with the E's), and a
//!   keystroke is one pass over folded bytes.
//! - **A change reaches every visible list in the same frame.** `Registry`
//!   holds WEAK references to the open lists (a list the screen dropped must
//!   not be kept alive by the registry), and `update_rows(key, f)` patches the
//!   row in every list that carries it and bumps each list's `version`, so a
//!   like/dislike (MB10) or a finished download (MB15) redraws without a
//!   re-fetch.
//! - **Memory is counted, in bytes.** The rows, their strings and the folded
//!   text are the list's own (`List::memory_bytes`), which is what
//!   `NzCore::memory()` reports — never the RSS of a shared test process.

use std::collections::HashSet;
use std::sync::{Arc, Mutex, RwLock, Weak};

use appcore::fold::{contains, fold_into};

/// One row of any track list, shaped the way the row is DRAWN: title, subtitle,
/// duration, cover key, flags. Not the server's JSON — the feature lots convert.
#[derive(Debug, Clone, PartialEq, serde::Serialize, serde::Deserialize)]
pub struct Row {
    /// `<source>:<id>` for a track, or a queue position the server has no id
    /// for. `nz-ffi`'s `TrackRow::key` is this value verbatim.
    pub key: String,
    pub id: String,
    pub title: String,
    /// Already joined for display ("A, B"), never a list of names to rebuild.
    pub artists: String,
    pub album: String,
    pub album_id: Option<String>,
    pub duration_s: u32,
    /// A cover URL or a cached file's path; `None` draws the Sillon grooves.
    pub cover: Option<String>,
    pub explicit: bool,
    pub liked: bool,
    pub disliked: bool,
    /// The provider cannot serve it right now — shown, not hidden.
    pub unavailable: bool,
    pub downloaded: bool,
    /// `deezer`, `youtube`, `upload`, `local` — what the source chip says.
    pub source: String,
    /// Position in the underlying list, so a drag can name a target index.
    pub position: u32,
    /// When it was last played, in milliseconds, for `SortKey::Played`. Not
    /// drawn, and 0 for a row that never was.
    pub played_at: u64,
    /// When it was added, in milliseconds, for `SortKey::Added`.
    pub added_at: u64,
    /// Each credited artist with the id its page opens, main first: what the
    /// menu's « Aller à l'artiste » needs (`trackmenu.js` reads `artists[]`).
    /// Empty for a row whose payload names no artist page.
    pub artist_refs: Vec<ArtistRef>,
    /// The title's loudness, dB, when the server's row says it: the queue takes
    /// it along, so nobody asks `POST /api/gains` for it (`gaincache.js`).
    pub gain: Option<f64>,
}

/// One credited artist: the id the artist route accepts, and the name.
#[derive(Debug, Clone, PartialEq, Eq, Default, serde::Serialize, serde::Deserialize)]
pub struct ArtistRef {
    pub id: String,
    pub name: String,
}

pub use nz_player::is_other_source;

/// The `source` of a track's row: the id of the source it comes from, `own` for
/// a file of the library, `deezer` for the catalogue.
pub fn source_of<'a>(track: &'a nz_model::Track, own: &'a str) -> &'a str {
    match track.source.as_deref() {
        Some(id) if is_other_source(id) => id,
        Some("deezer") => "deezer",
        Some("local" | "upload") => own,
        _ if track.local => own,
        _ => "deezer",
    }
}

/// `format.js#credits`: the track's `artists[]`, main credits first, else its
/// one `artist`; a credit without a page (a YouTube label) is left out.
pub fn artist_refs(track: &nz_model::Track) -> Vec<ArtistRef> {
    let mut refs: Vec<(bool, ArtistRef)> = track
        .artists
        .iter()
        .filter(|credit| !credit.name.is_empty() && !credit.deezer_id.as_str().is_empty())
        .map(|credit| {
            (
                !credit.role.eq_ignore_ascii_case("main"),
                ArtistRef {
                    id: credit.deezer_id.as_str().to_owned(),
                    name: credit.name.clone(),
                },
            )
        })
        .collect();
    if refs.is_empty()
        && !track.artist.deezer_id.as_str().is_empty()
        && !track.artist.name.is_empty()
    {
        refs.push((
            false,
            ArtistRef {
                id: track.artist.deezer_id.as_str().to_owned(),
                name: track.artist.name.clone(),
            },
        ));
    }
    // Stable: the server's order within each group.
    refs.sort_by_key(|(featured, _)| *featured);
    let mut seen = std::collections::HashSet::new();
    refs.into_iter()
        .map(|(_, credit)| credit)
        .filter(|credit| seen.insert(credit.id.clone()))
        .collect()
}

impl Row {
    /// What a search matches, folded once: the title, the credited names and
    /// the album, separated exactly as `appcore`'s track index separates them
    /// (U+001F between fields) so a query never runs two fields together.
    fn haystack(&self) -> Vec<u8> {
        let mut folded =
            Vec::with_capacity(self.title.len() + self.artists.len() + self.album.len() + 2);
        for (index, field) in [&self.title, &self.artists, &self.album]
            .into_iter()
            .enumerate()
        {
            if index > 0 {
                folded.push(0x1F);
            }
            fold_into(field.as_bytes(), &mut folded);
        }
        folded
    }

    /// A row a test or a bench builds without the server: the shape only, with
    /// a key of the shape real lists give (`deezer:<id>`, a playlist row), so a
    /// request built from it is the one a phone sends.
    pub fn test_row(number: usize, title: &str) -> Row {
        Row {
            artist_refs: Vec::new(),
            key: format!("deezer:{number}"),
            id: number.to_string(),
            title: title.to_owned(),
            artists: format!("Artiste {number}"),
            album: format!("Album {number}"),
            album_id: Some(format!("album-{number}")),
            duration_s: 180 + (number as u32 % 120),
            cover: None,
            explicit: false,
            liked: false,
            disliked: false,
            unavailable: false,
            downloaded: false,
            source: "deezer".to_owned(),
            position: number as u32,
            played_at: 0,
            added_at: number as u64,
            gain: None,
        }
    }

    /// The bytes this row owns BEYOND its struct, counted (strings by capacity):
    /// the struct itself is in the `Vec`'s capacity, counted once by the list.
    fn memory_bytes(&self) -> usize {
        self.key.capacity()
            + self.id.capacity()
            + self.title.capacity()
            + self.artists.capacity()
            + self.album.capacity()
            + self.album_id.as_ref().map_or(0, String::capacity)
            + self.cover.as_ref().map_or(0, String::capacity)
            + self.source.capacity()
            + self
                .artist_refs
                .iter()
                .map(|credit| {
                    std::mem::size_of::<ArtistRef>() + credit.id.capacity() + credit.name.capacity()
                })
                .sum::<usize>()
    }
}

/// The order a list is shown in. `appcore`'s five sorts, plus the list's own
/// order and the last-played order the history screen needs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SortKey {
    Title,
    Artist,
    Album,
    Duration,
    Added,
    Position,
    Played,
}

impl SortKey {
    /// The folded field a real sort compares, or `None` for a sort that reads a
    /// number (`Duration`, `Added`, `Played`) or the list's own order.
    fn folded_field(self) -> Option<fn(&Prepared) -> &[u8]> {
        match self {
            SortKey::Title => Some(|row: &Prepared| row.title.as_slice()),
            SortKey::Artist => Some(|row: &Prepared| row.artists.as_slice()),
            SortKey::Album => Some(|row: &Prepared| row.album.as_slice()),
            SortKey::Duration | SortKey::Added | SortKey::Position | SortKey::Played => None,
        }
    }

    fn number(self, row: &Row) -> u64 {
        match self {
            SortKey::Duration => u64::from(row.duration_s),
            SortKey::Added => row.added_at,
            SortKey::Played => row.played_at,
            _ => 0,
        }
    }
}

/// One row as sorting needs it: its folded keys and its position in the list.
#[derive(Debug, Clone)]
struct Prepared {
    /// The row's position in `List::rows`.
    at: usize,
    hay: Vec<u8>,
    title: Vec<u8>,
    artists: Vec<u8>,
    album: Vec<u8>,
}

impl Prepared {
    /// The folded keys of the row at `at`.
    fn of(at: usize, row: &Row) -> Prepared {
        Prepared {
            at,
            hay: row.haystack(),
            title: fold(&row.title),
            artists: fold(&row.artists),
            album: fold(&row.album),
        }
    }
}

/// What a list holds, behind one lock so a patch is one frame.
#[derive(Debug)]
struct State {
    rows: Vec<Row>,
    /// One entry per row, in the list's own order.
    prepared: Vec<Prepared>,
    /// The query as it was last folded, empty when nothing is filtered.
    folded_query: Vec<u8>,
    /// The row positions the screen may draw, in display order.
    visible: Vec<u32>,
    sort: SortKey,
    descending: bool,
    version: u64,
}

impl State {
    /// Recomputes the folded text of every row (a new list).
    fn prepare(&mut self) {
        self.prepared = self
            .rows
            .iter()
            .enumerate()
            .map(|(at, row)| Prepared::of(at, row))
            .collect();
    }

    /// Recomputes the display order from the query and the sort. Stable, and
    /// ties keep the list's own order in BOTH directions — `appcore`'s rule, so
    /// a reversed title sort is not also a reversed playlist.
    fn reorder(&mut self) {
        let mut visible: Vec<u32> = (0..self.rows.len() as u32).collect();
        if !self.folded_query.is_empty() {
            visible.retain(|at| contains(&self.prepared[*at as usize].hay, &self.folded_query));
        }
        if self.sort != SortKey::Position {
            let descending = self.descending;
            let field = self.sort.folded_field();
            let prepared = &self.prepared;
            visible.sort_by(|left, right| {
                let left = &prepared[*left as usize];
                let right = &prepared[*right as usize];
                let order = match field {
                    Some(field) => {
                        let (a, b) = (field(left), field(right));
                        if descending { b.cmp(a) } else { a.cmp(b) }
                    }
                    None => {
                        let (a, b) = (
                            self.sort.number(&self.rows[left.at]),
                            self.sort.number(&self.rows[right.at]),
                        );
                        if descending { b.cmp(&a) } else { a.cmp(&b) }
                    }
                };
                // Ties keep the list's order, in both directions.
                order.then(left.at.cmp(&right.at))
            });
        } else if self.descending {
            // The list's own order, reversed — the SPA's `SORT_DEFAULT` in the
            // other direction.
            visible.reverse();
        }
        self.visible = visible;
        self.version += 1;
    }

    /// A row came or went: each names its place again, no text is refolded.
    fn renumber(&mut self) {
        for (at, row) in self.rows.iter_mut().enumerate() {
            row.position = at as u32;
        }
        for (at, prepared) in self.prepared.iter_mut().enumerate() {
            prepared.at = at;
        }
        self.reorder();
    }

    fn memory_bytes(&self) -> usize {
        self.rows.iter().map(Row::memory_bytes).sum::<usize>()
            + self.rows.capacity() * std::mem::size_of::<Row>()
            + self.prepared.capacity() * std::mem::size_of::<Prepared>()
            + self
                .prepared
                .iter()
                .map(|row| {
                    row.hay.capacity()
                        + row.title.capacity()
                        + row.artists.capacity()
                        + row.album.capacity()
                })
                .sum::<usize>()
            + self.folded_query.capacity()
            + self.visible.capacity() * std::mem::size_of::<u32>()
    }
}

fn fold(text: &str) -> Vec<u8> {
    let mut folded = Vec::with_capacity(text.len());
    fold_into(text.as_bytes(), &mut folded);
    folded
}

/// A windowed handle over one list. All methods are cheap and thread-safe: the
/// UI calls `window` from its own thread while a network answer patches rows on
/// the runtime's.
#[derive(Debug)]
pub struct List {
    state: RwLock<State>,
}

impl List {
    /// A list over `rows`, in the order given.
    pub fn new(rows: Vec<Row>) -> List {
        let mut state = State {
            rows,
            prepared: Vec::new(),
            folded_query: Vec::new(),
            visible: Vec::new(),
            sort: SortKey::Position,
            descending: false,
            version: 1,
        };
        state.prepare();
        state.visible = (0..state.rows.len() as u32).collect();
        List {
            state: RwLock::new(state),
        }
    }

    /// The number of rows the list has NOW (after a filter).
    pub fn len(&self) -> usize {
        self.state
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .visible
            .len()
    }

    /// Whether nothing is shown. A sibling of `len`, not a second spelling of
    /// it: the FFI asks `len() == 0`.
    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// `count` rows from `start` in display order, at most the list's length.
    pub fn window(&self, start: u32, count: u32) -> Vec<Row> {
        let state = self.state.read().unwrap_or_else(|err| err.into_inner());
        let start = start as usize;
        if start >= state.visible.len() || count == 0 {
            return Vec::new();
        }
        let end = (start + count as usize).min(state.visible.len());
        state.visible[start..end]
            .iter()
            .map(|at| state.rows[*at as usize].clone())
            .collect()
    }

    /// `count` rows from `start` in the order the list was OPENED in, whatever
    /// the filter and the sort: « Tout lire » plays the whole list from its
    /// first row (`Library.svelte#playOffline`, `playLocal`, `playFavorites`
    /// pass the list itself, never the `TrackBrowser`'s projection), where a
    /// tap on a row plays what the screen shows ([`List::window`]).
    pub fn source_window(&self, start: u32, count: u32) -> Vec<Row> {
        let state = self.state.read().unwrap_or_else(|err| err.into_inner());
        let start = start as usize;
        if start >= state.rows.len() || count == 0 {
            return Vec::new();
        }
        let end = (start + count as usize).min(state.rows.len());
        state.rows[start..end].to_vec()
    }

    /// Seconds of the rows AFTER display position `index` (`-1`: of them all),
    /// what « À suivre · 24 titres · 1 h 35 » says. Summed here, under one lock
    /// and without a copy: the screen holds a window of 64 rows, never 4 000.
    pub fn seconds_after(&self, index: i32) -> u64 {
        let state = self.state.read().unwrap_or_else(|err| err.into_inner());
        let from = usize::try_from(i64::from(index) + 1).unwrap_or(0);
        state
            .visible
            .iter()
            .skip(from)
            .map(|at| u64::from(state.rows[*at as usize].duration_s))
            .sum()
    }

    /// How many rows the list was opened with, whatever the filter.
    pub fn source_len(&self) -> usize {
        let state = self.state.read().unwrap_or_else(|err| err.into_inner());
        state.rows.len()
    }

    /// Seconds of the whole list, whatever the filter.
    pub fn source_seconds(&self) -> u64 {
        let state = self.state.read().unwrap_or_else(|err| err.into_inner());
        state.rows.iter().map(|row| u64::from(row.duration_s)).sum()
    }

    /// The display position of the row carrying `key`, or `None` when the
    /// filter hid it (or the list never had it).
    pub fn index_of(&self, key: &str) -> Option<u32> {
        let state = self.state.read().unwrap_or_else(|err| err.into_inner());
        state
            .visible
            .iter()
            .position(|at| state.rows[*at as usize].key == key)
            .map(|position| position as u32)
    }

    /// Folds the list with `appcore::fold` and returns the new length. An empty
    /// query clears the filter.
    pub fn filter(&self, query: &str) -> usize {
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        state.folded_query = fold(query.trim());
        state.reorder();
        state.visible.len()
    }

    /// Sorts by `by`, keeping the current filter, and returns the new length.
    pub fn sort(&self, by: SortKey, descending: bool) -> usize {
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        state.sort = by;
        state.descending = descending;
        state.reorder();
        state.visible.len()
    }

    /// Changes on every filter, sort or patch; the UI re-windows when it moves.
    pub fn version(&self) -> u64 {
        self.state
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .version
    }

    /// The counted bytes this list holds (`NzCore::memory`'s `lists_bytes`).
    pub fn memory_bytes(&self) -> usize {
        self.state
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .memory_bytes()
    }

    /// Applies `f` to every row carrying `key`, recomputes the folded text when
    /// one changed, and bumps the version. Answers how many rows changed.
    ///
    /// The sorted order is kept: patching `liked` must not make a list jump.
    pub fn patch(&self, key: &str, f: &mut dyn FnMut(&mut Row)) -> usize {
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        let targets: Vec<usize> = state
            .prepared
            .iter()
            .filter(|prepared| state.rows[prepared.at].key == key)
            .map(|prepared| prepared.at)
            .collect();
        for at in &targets {
            f(&mut state.rows[*at]);
        }
        if !targets.is_empty() {
            // Only the patched rows are refolded: `prepared[at]` is the row at
            // `at` (built in list order, never reordered), and a like on one
            // row of 8 000 must not refold the other 7 999.
            for at in &targets {
                let prepared = Prepared::of(*at, &state.rows[*at]);
                state.prepared[*at] = prepared;
            }
            if !state.folded_query.is_empty() {
                state.reorder();
            } else {
                state.version += 1;
            }
        }
        targets.len()
    }

    /// Adds `row` at the top of the list's own order, unless a row `is` it.
    pub(crate) fn put_first(&self, row: Row, is: impl Fn(&Row) -> bool) {
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        if state.rows.iter().any(is) {
            return;
        }
        state.prepared.insert(0, Prepared::of(0, &row));
        state.rows.insert(0, row);
        state.renumber();
    }

    /// Takes the row that `is` out of the list.
    pub(crate) fn take(&self, is: impl Fn(&Row) -> bool) -> Option<Row> {
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        let at = state.rows.iter().position(is)?;
        state.prepared.remove(at);
        let row = state.rows.remove(at);
        state.renumber();
        Some(row)
    }

    /// The first row that `is`, whatever the filter.
    fn find(&self, is: &impl Fn(&Row) -> bool) -> Option<Row> {
        let state = self.state.read().unwrap_or_else(|err| err.into_inner());
        state.rows.iter().find(|row| is(row)).cloned()
    }

    /// Follows the device's kept set: a row whose key or id is in `added`
    /// says « téléchargé », one in `removed` (and not re-added) no longer
    /// does. One pass, no re-fold (the flag is neither searched nor sorted
    /// on), and the version moves only when a row changed. Answers how many.
    ///
    /// Never CLEARS a flag on a row the diff does not name: a builder may have
    /// set it for its own reason (the genre tree's open node rides this flag).
    pub fn mark_downloaded(&self, added: &HashSet<String>, removed: &HashSet<String>) -> usize {
        if added.is_empty() && removed.is_empty() {
            return 0;
        }
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        let mut changed = 0;
        for row in &mut state.rows {
            if mark_row(row, added, removed) {
                changed += 1;
            }
        }
        if changed > 0 {
            state.version += 1;
        }
        changed
    }

    /// Sets the flag of the rows whose key or id is `named`; one pass, no
    /// re-fold, and the version moves only when a row changed.
    fn mark_unavailable(&self, gone: bool, named: &dyn Fn(&str) -> bool) -> usize {
        let mut state = self.state.write().unwrap_or_else(|err| err.into_inner());
        let mut changed = 0;
        for row in &mut state.rows {
            let ours = [&row.key, &row.id]
                .into_iter()
                .any(|name| !name.is_empty() && named(name));
            if ours && row.unavailable != gone {
                row.unavailable = gone;
                changed += 1;
            }
        }
        if changed > 0 {
            state.version += 1;
        }
        changed
    }
}

/// What the server said of a title DURING this session: it exists nowhere any
/// more (`stores.js#unavailableIds`). Each of its two names (a row's key, the
/// id it streams by) points at both, so one is enough to forget it.
type Gone = std::collections::HashMap<String, [String; 2]>;

/// Whether `row` is named by `set`, by its key or by its id (a row's key is
/// its UUID when the server sent one; the device's set holds the stream id
/// AND the row ids a download was queued with, see `offline::device_keys`).
fn names(set: &HashSet<String>, row: &Row) -> bool {
    !set.is_empty()
        && ((!row.key.is_empty() && set.contains(&row.key))
            || (!row.id.is_empty() && set.contains(&row.id)))
}

/// Applies one diff of the kept set to one row; `true` when its flag moved.
fn mark_row(row: &mut Row, added: &HashSet<String>, removed: &HashSet<String>) -> bool {
    if !row.downloaded && names(added, row) {
        row.downloaded = true;
        return true;
    }
    if row.downloaded && names(removed, row) && !names(added, row) {
        row.downloaded = false;
        return true;
    }
    false
}

/// Every open list, by WEAK reference: the registry never keeps a list a screen
/// dropped alive, and a patch reaches the ones still on a screen.
#[derive(Debug, Default)]
pub struct Registry {
    lists: Mutex<Vec<Weak<List>>>,
    /// What the device keeps, as the offline service last published it (the
    /// stream ids and the row ids they were queued under): a list built after
    /// a download landed says « téléchargé » from its first window, and one
    /// already open is patched by [`Registry::set_downloaded`]. Empty until
    /// the service published once.
    downloaded: RwLock<Arc<HashSet<String>>>,
    /// The titles the player's probe found dead. Always taken inside `lists`,
    /// so a list being opened never misses a verdict.
    gone: Mutex<Gone>,
}

impl Registry {
    pub fn new() -> Registry {
        Registry::default()
    }

    /// Registers a list the caller keeps (the FFI handle owns the strong `Arc`).
    ///
    /// Rows the device keeps are marked « téléchargé » here, at build time,
    /// whatever lot built them: no builder has to know about downloads.
    pub fn open(&self, mut rows: Vec<Row>) -> std::sync::Arc<List> {
        let seen = self.downloaded();
        let none = HashSet::new();
        for row in &mut rows {
            mark_row(row, &seen, &none);
        }
        let list = std::sync::Arc::new(List::new(rows));
        self.register(&list, &seen);
        list
    }

    /// Registers a list somebody else built, marking the rows the device keeps.
    pub fn adopt(&self, list: &std::sync::Arc<List>) {
        self.register(list, &Arc::new(HashSet::new()));
    }

    /// Registers `list`, already marked against `seen`. Under the registry's
    /// lock, so a kept set published while the list was being built is not
    /// missed: the difference is applied here, before any patch can skip it.
    fn register(&self, list: &std::sync::Arc<List>, seen: &Arc<HashSet<String>>) {
        let mut lists = self.lists.lock().unwrap_or_else(|err| err.into_inner());
        let now = self.downloaded();
        if !Arc::ptr_eq(&now, seen) {
            let added: HashSet<String> = now.difference(seen).cloned().collect();
            let removed: HashSet<String> = seen.difference(&now).cloned().collect();
            list.mark_downloaded(&added, &removed);
        }
        {
            let gone = self.gone.lock().unwrap_or_else(|err| err.into_inner());
            if !gone.is_empty() {
                list.mark_unavailable(true, &|name| gone.contains_key(name));
            }
        }
        lists.retain(|weak| weak.strong_count() > 0);
        lists.push(std::sync::Arc::downgrade(list));
    }

    /// The server's own verdict on a title that just failed
    /// (`stores.js#markUnavailable`): every open list shows it, and every list
    /// opened later in this session. Never called for a failure to ask.
    pub fn mark_unavailable(&self, key: &str, id: &str) -> usize {
        let live = {
            let lists = self.lists.lock().unwrap_or_else(|err| err.into_inner());
            let mut gone = self.gone.lock().unwrap_or_else(|err| err.into_inner());
            for name in [key, id].into_iter().filter(|name| !name.is_empty()) {
                gone.insert(name.to_owned(), [key.to_owned(), id.to_owned()]);
            }
            lists.iter().filter_map(Weak::upgrade).collect::<Vec<_>>()
        };
        live.iter()
            .map(|list| list.mark_unavailable(true, &|name| name == key || name == id))
            .sum()
    }

    /// Replaced or deleted (`stores.js#clearUnavailable`): the badge goes. Only
    /// what this session marked: the server's own flag leaves with its list.
    pub fn clear_unavailable(&self, name: &str) -> usize {
        let (names, live) = {
            let lists = self.lists.lock().unwrap_or_else(|err| err.into_inner());
            let mut gone = self.gone.lock().unwrap_or_else(|err| err.into_inner());
            let Some(names) = gone.remove(name) else {
                return 0;
            };
            for other in &names {
                gone.remove(other);
            }
            let live: Vec<_> = lists.iter().filter_map(Weak::upgrade).collect();
            (names, live)
        };
        live.iter()
            .map(|list| list.mark_unavailable(false, &|name| names.iter().any(|gone| gone == name)))
            .sum()
    }

    /// Another account, maybe another server: its verdicts are not ours.
    pub fn forget_unavailable(&self) {
        let _lists = self.lists.lock().unwrap_or_else(|err| err.into_inner());
        self.gone
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .clear();
    }

    /// The kept set as last published.
    pub fn downloaded(&self) -> Arc<HashSet<String>> {
        Arc::clone(
            &self
                .downloaded
                .read()
                .unwrap_or_else(|err| err.into_inner()),
        )
    }

    /// The device's kept set changed (a download landed, one was removed):
    /// every open row it names follows, in one pass per list. Answers how many
    /// rows changed in total — 0 when the set is the same, so a publish that
    /// moved only a byte counter costs a comparison, never a walk.
    pub fn set_downloaded(&self, kept: HashSet<String>) -> usize {
        let (added, removed, live) = {
            // The lists' lock first, as `register` takes it: a list is either
            // registered before the swap (and patched below) or marks against
            // the new set.
            let lists = self.lists.lock().unwrap_or_else(|err| err.into_inner());
            let mut slot = self
                .downloaded
                .write()
                .unwrap_or_else(|err| err.into_inner());
            if **slot == kept {
                return 0;
            }
            let added: HashSet<String> = kept.difference(&slot).cloned().collect();
            let removed: HashSet<String> = slot.difference(&kept).cloned().collect();
            *slot = Arc::new(kept);
            let live: Vec<std::sync::Arc<List>> = lists.iter().filter_map(Weak::upgrade).collect();
            (added, removed, live)
        };
        live.iter()
            .map(|list| list.mark_downloaded(&added, &removed))
            .sum()
    }

    /// Applies `f` to every open row carrying `key` — what MB10's like/dislike
    /// and MB15's "downloaded" flag call, so every visible list changes in the
    /// same frame without a re-fetch. Answers how many rows changed in total.
    pub fn update_rows(&self, key: &str, mut f: impl FnMut(&mut Row)) -> usize {
        let live: Vec<std::sync::Arc<List>> = {
            let lists = self.lists.lock().unwrap_or_else(|err| err.into_inner());
            lists.iter().filter_map(Weak::upgrade).collect()
        };
        let mut changed = 0;
        for list in live {
            changed += list.patch(key, &mut f);
        }
        changed
    }

    /// A title as an open list draws it (the queue is one), the newest first.
    pub(crate) fn find(&self, is: impl Fn(&Row) -> bool) -> Option<Row> {
        let live: Vec<std::sync::Arc<List>> = {
            let lists = self.lists.lock().unwrap_or_else(|err| err.into_inner());
            lists.iter().rev().filter_map(Weak::upgrade).collect()
        };
        live.iter().find_map(|list| list.find(&is))
    }

    /// The number of lists a screen still holds.
    pub fn live(&self) -> usize {
        let mut lists = self.lists.lock().unwrap_or_else(|err| err.into_inner());
        lists.retain(|weak| weak.strong_count() > 0);
        lists.len()
    }

    /// The counted bytes of every live list.
    pub fn memory_bytes(&self) -> usize {
        let live: Vec<std::sync::Arc<List>> = {
            let lists = self.lists.lock().unwrap_or_else(|err| err.into_inner());
            lists.iter().filter_map(Weak::upgrade).collect()
        };
        live.iter().map(|list| list.memory_bytes()).sum()
    }
}

#[cfg(test)]
mod tests {
    /// `format.js#credits`: main credits first, then the guests in the server's
    /// order; a credit with no page (a YouTube label) or twice is left out, and
    /// a payload with no `artists[]` falls back to its one `artist`.
    #[test]
    fn the_credits_are_main_first_and_each_names_a_page() {
        let track: nz_model::Track = serde_json::from_value(serde_json::json!({
            "deezer_id": "1",
            "title": "Titre",
            "artist": {"deezer_id": "27", "name": "Daft Punk"},
            "artists": [
                {"deezer_id": "99", "name": "Pharrell", "role": "Featured"},
                {"deezer_id": "27", "name": "Daft Punk", "role": "Main"},
                {"deezer_id": "", "name": "Label YouTube", "role": "Main"},
                {"deezer_id": "27", "name": "Daft Punk", "role": "Featured"},
            ],
        }))
        .unwrap();
        let refs = super::artist_refs(&track);
        let ids: Vec<&str> = refs.iter().map(|r| r.id.as_str()).collect();
        assert_eq!(ids, ["27", "99"]);

        let lone: nz_model::Track = serde_json::from_value(serde_json::json!({
            "deezer_id": "2",
            "title": "Seul",
            "artist": {"deezer_id": "5", "name": "Air"},
        }))
        .unwrap();
        assert_eq!(super::artist_refs(&lone)[0].name, "Air");

        let youtube: nz_model::Track = serde_json::from_value(serde_json::json!({
            "deezer_id": "3",
            "title": "Reprise",
            "artist": {"deezer_id": "", "name": "Chaîne"},
        }))
        .unwrap();
        assert!(super::artist_refs(&youtube).is_empty());
    }

    use super::*;
    use std::sync::Arc;

    fn rows(count: usize) -> Vec<Row> {
        (0..count)
            .map(|n| Row::test_row(n, &format!("Titre {n}")))
            .collect()
    }

    /// « Tout lire » reads the list as it was opened: a search and a reversed
    /// sort change what the screen windows, never what the source hands out.
    #[test]
    fn the_source_window_ignores_the_filter_and_the_sort() {
        let list = List::new(rows(300));
        assert_eq!(list.filter("Titre 29"), 11); // 29, 290..=299
        list.sort(SortKey::Title, true);
        assert_eq!(list.len(), 11);
        assert_eq!(list.source_len(), 300);
        let head = list.source_window(0, 3);
        let titles: Vec<&str> = head.iter().map(|r| r.title.as_str()).collect();
        assert_eq!(titles, ["Titre 0", "Titre 1", "Titre 2"]);
        assert_eq!(list.source_window(298, 10).len(), 2);
        assert!(list.source_window(300, 10).is_empty());
        assert!(list.source_window(0, 0).is_empty());
    }

    /// The acceptance: 8 000 rows, one window of 64, and the count `appcore`'s
    /// own fold answers for the same query.
    #[test]
    fn eight_thousand_rows_window_in_pages_and_filter_like_appcore() {
        let list = List::new(rows(8_000));
        assert_eq!(list.len(), 8_000);
        let window = list.window(0, 64);
        assert_eq!(window.len(), 64, "a page is what the UI asked for");
        assert_eq!(window[0].position, 0);
        assert_eq!(window[63].position, 63);
        // Past the end: what is left, never a panic.
        assert_eq!(list.window(7_990, 64).len(), 10);
        assert!(list.window(8_000, 64).is_empty());
        assert!(list.window(0, 0).is_empty());

        // The expected count, computed the way appcore computes it.
        let query = "titre 1";
        let mut folded = Vec::new();
        fold_into(query.as_bytes(), &mut folded);
        let expected = rows(8_000)
            .iter()
            .filter(|row| contains(&row.haystack(), &folded))
            .count();
        assert_eq!(list.filter(query), expected);
        assert_eq!(list.len(), expected);
        assert!(expected > 0);
        // An empty query clears the filter.
        assert_eq!(list.filter(""), 8_000);
    }

    /// The accent rules are `appcore`'s own (`fold.rs`), which is the whole
    /// reason the phone uses that crate instead of `toLowerCase`.
    #[test]
    fn a_search_without_accents_finds_them_and_ligatures_are_spelled_out() {
        let mut rows = rows(0);
        rows.push(Row {
            artist_refs: Vec::new(),
            title: "Beyoncé".to_owned(),
            artists: "Beyoncé Jay-Z".to_owned(),
            album: "Lemonade".to_owned(),
            ..Row::test_row(0, "Beyoncé")
        });
        rows.push(Row {
            artist_refs: Vec::new(),
            title: "Été".to_owned(),
            artists: "Œil".to_owned(),
            album: "Album".to_owned(),
            ..Row::test_row(1, "Été")
        });
        let list = List::new(rows);
        assert_eq!(list.filter("beyonce"), 1);
        assert_eq!(list.index_of("deezer:0"), Some(0));
        assert_eq!(list.filter("OEIL"), 1, "the ligature is spelled out");
        assert_eq!(list.index_of("deezer:1"), Some(0), "the filter's own order");
        assert_eq!(list.filter("jay-z"), 1, "a featured name is findable");
        assert_eq!(list.filter("calbum"), 0, "fields never run together");
    }

    /// Sorting is folded-byte order, ties keep the list's order in BOTH
    /// directions, and the filter survives a sort.
    #[test]
    fn sort_uses_folded_keys_and_keeps_ties_in_list_order() {
        let mut rows = rows(0);
        for (title, position) in [
            ("Zazie", 0u32),
            ("Éric", 1),
            ("abc", 2),
            ("Été", 3),
            ("abc", 4),
        ] {
            rows.push(Row {
                artist_refs: Vec::new(),
                title: title.to_owned(),
                artists: String::new(),
                album: String::new(),
                position,
                ..Row::test_row(position as usize, title)
            });
        }
        let list = List::new(rows);
        assert_eq!(list.len(), 5);
        let titles = |list: &List| -> Vec<String> {
            list.window(0, 16)
                .into_iter()
                .map(|row| row.title)
                .collect()
        };
        assert_eq!(list.sort(SortKey::Title, false), 5);
        assert_eq!(titles(&list), ["abc", "abc", "Éric", "Été", "Zazie"]);
        assert_eq!(
            list.sort(SortKey::Title, true),
            5,
            "the length does not change"
        );
        assert_eq!(titles(&list), ["Zazie", "Été", "Éric", "abc", "abc"]);

        // A filter, then a sort: the filter is kept.
        assert_eq!(list.filter("e"), 3, "Éric, Été and Zazie are the e's");
        assert_eq!(list.sort(SortKey::Title, false), 3);
        assert_eq!(titles(&list), ["Éric", "Été", "Zazie"]);
        assert_eq!(list.sort(SortKey::Position, false), 3);
        // The list's own order for those three rows is Zazie (0), Éric (1),
        // Été (3) — a sort back to "position" restores it.
        assert_eq!(
            titles(&list),
            ["Zazie", "Éric", "Été"],
            "the list's own order"
        );
    }

    /// A patch reaches every open list in the same frame and bumps the version,
    /// without a re-fetch and without the registry keeping a dropped list alive.
    #[test]
    fn a_patch_reaches_every_open_list_and_no_dropped_one() {
        let registry = Registry::new();
        let favourites = registry.open(rows(3));
        let queue = registry.open(rows(3));
        assert_eq!(registry.live(), 2);

        let before = favourites.version();
        let changed = registry.update_rows("deezer:1", |row| row.liked = true);
        assert_eq!(changed, 2, "one row in each list");
        assert!(favourites.version() > before, "the UI re-windows");
        assert!(favourites.window(0, 3)[1].liked);
        assert!(queue.window(0, 3)[1].liked);

        // A key nobody shows changes nothing.
        let quiet = registry.update_rows("deezer:99", |row| row.liked = false);
        assert_eq!(quiet, 0);

        // A dropped list is forgotten, and the registry does not keep it alive.
        drop(queue);
        assert_eq!(registry.live(), 1);
        let changed = registry.update_rows("deezer:1", |row| row.downloaded = true);
        assert_eq!(changed, 1, "only the screen that still shows it");
    }

    /// Fix 7 of the 2026-12-03 audit: « disponible hors-ligne » never showed
    /// on any list, because every builder wrote `downloaded: false` and nothing
    /// told an open list a download had landed. The kept set now reaches BOTH:
    /// a list built after it (marked at `open`) and a list already on screen
    /// (patched by `set_downloaded`, its version bumped so the UI re-windows).
    /// A row matches by its key OR its id — the UUID a download was queued
    /// under is an alias of the stream id (`offline::device_keys`).
    #[test]
    fn the_kept_set_marks_new_lists_and_patches_open_ones() {
        let registry = Registry::new();
        let open = registry.open(rows(4));
        let before = open.version();
        // Nothing is kept yet: no row says downloaded, no version moves.
        assert_eq!(registry.set_downloaded(HashSet::new()), 0);
        assert_eq!(open.version(), before);

        // A download lands: rows 1 (by key) and 2 (by id) are kept.
        let kept: HashSet<String> = ["deezer:1".to_owned(), "2".to_owned()].into();
        assert_eq!(
            registry.set_downloaded(kept.clone()),
            2,
            "2 rows of 4 change"
        );
        assert!(open.version() > before, "the open list re-windows");
        let flags: Vec<bool> = open.window(0, 4).iter().map(|row| row.downloaded).collect();
        assert_eq!(flags, [false, true, true, false]);

        // The same set again walks nothing and moves no version.
        let settled = open.version();
        assert_eq!(registry.set_downloaded(kept), 0);
        assert_eq!(open.version(), settled);

        // A list built NOW says it from its first window.
        let fresh = registry.open(rows(4));
        let flags: Vec<bool> = fresh
            .window(0, 4)
            .iter()
            .map(|row| row.downloaded)
            .collect();
        assert_eq!(flags, [false, true, true, false], "marked at build time");

        // One is removed: both lists follow, the other row stays.
        let kept: HashSet<String> = ["2".to_owned()].into();
        assert_eq!(
            registry.set_downloaded(kept),
            2,
            "row 1 in each of the 2 lists"
        );
        assert!(!open.window(1, 1)[0].downloaded);
        assert!(fresh.window(2, 1)[0].downloaded);
    }

    /// A flag a builder set for its own reason (the genre tree's open node
    /// rides `downloaded`) is never cleared by a set that does not name it.
    #[test]
    fn a_builders_own_flag_survives_the_kept_set() {
        let registry = Registry::new();
        let mut own = rows(2);
        own[0].downloaded = true;
        let list = registry.open(own);
        registry.set_downloaded(["deezer:1".to_owned()].into());
        registry.set_downloaded(HashSet::new());
        assert!(list.window(0, 1)[0].downloaded, "row 0 was never named");
        assert!(!list.window(1, 1)[0].downloaded, "row 1 came and went");
    }

    /// `stores.js#markUnavailable` / `clearUnavailable`: the verdict reaches the
    /// open list, the one opened later and the one a builder hands over, by
    /// either of the title's names; one name is enough to take it back.
    #[test]
    fn a_verdict_reaches_open_and_later_lists_until_it_is_taken_back() {
        let registry = Registry::new();
        let mut built = rows(3);
        built[1].id = "stream-1".to_owned();
        let key = built[1].key.clone();
        let flags = |list: &List| -> Vec<bool> {
            list.window(0, 3)
                .iter()
                .map(|row| row.unavailable)
                .collect()
        };
        let open = registry.open(built.clone());
        let version = open.version();
        assert_eq!(registry.mark_unavailable(&key, "stream-1"), 1);
        assert_eq!(flags(&open), [false, true, false]);
        assert_ne!(open.version(), version, "the screen re-reads its window");
        let later = registry.open(built.clone());
        // A list that names it otherwise (a search hit has no row uuid).
        built[1].key = "autre".to_owned();
        let handed = Arc::new(List::new(built));
        registry.adopt(&handed);
        assert_eq!(flags(&later), [false, true, false]);
        assert_eq!(flags(&handed), [false, true, false]);

        assert_eq!(registry.clear_unavailable("jamais vu"), 0);
        assert_eq!(registry.clear_unavailable("stream-1"), 3);
        assert_eq!(flags(&handed), [false; 3]);
        assert_eq!(flags(&registry.open(rows(3))), [false; 3]);
    }

    /// Memory is counted from the rows themselves, and a dropped list counts 0.
    #[test]
    fn memory_is_the_lists_own_counted_bytes() {
        let registry = Registry::new();
        let list = registry.open(rows(1_000));
        let counted = list.memory_bytes();
        assert!(
            counted > 1_000 * std::mem::size_of::<Row>(),
            "1 000 rows count at least their own size: {counted}"
        );
        assert_eq!(registry.memory_bytes(), counted);
        drop(list);
        assert_eq!(registry.memory_bytes(), 0);
    }

    /// Each row is counted ONCE: its struct is in the `Vec`'s capacity, and
    /// `Row::memory_bytes` adds only what it owns beyond that (audit 2026-12-08,
    /// MOBILERS03-15: the struct was counted twice, ≈ 1,6 MB too many for
    /// 8 000 rows).
    #[test]
    fn a_rows_struct_is_counted_once() {
        let empty = |number: usize| Row {
            key: String::new(),
            id: String::new(),
            title: String::new(),
            artists: String::new(),
            album: String::new(),
            album_id: None,
            cover: None,
            source: String::new(),
            ..Row::test_row(number, "")
        };
        let count = 1_000;
        let list = List::new((0..count).map(empty).collect());
        let counted = list.memory_bytes();
        let rows = count * std::mem::size_of::<Row>();
        let prepared = count * std::mem::size_of::<Prepared>();
        let visible = count * std::mem::size_of::<u32>();
        assert!(
            counted < 2 * rows,
            "{counted} B counted for {count} empty rows of {} B",
            std::mem::size_of::<Row>()
        );
        assert!(counted >= rows + prepared + visible, "{counted} B");
    }

    /// A patch refolds only the rows it changed, and a search finds exactly
    /// what the rows say afterwards (MOBILERS03-O2): the new title is found,
    /// the old one is gone, every other row is still found.
    #[test]
    fn a_patch_refolds_its_row_and_the_search_follows() {
        let list = List::new(rows(8_000));
        assert_eq!(list.filter("titre 4242"), 1);
        assert_eq!(list.filter(""), 8_000);
        let started = std::time::Instant::now();
        let changed = list.patch("deezer:4242", &mut |row| {
            row.title = "Été indien".to_owned()
        });
        let spent = started.elapsed();
        println!("MEASURE patch of 1 row in 8 000: {spent:?}");
        assert_eq!(changed, 1);
        assert_eq!(list.filter("ete indien"), 1, "the new title is folded");
        assert_eq!(list.index_of("deezer:4242"), Some(0));
        assert_eq!(list.filter("titre 4242"), 0, "the old title is gone");
        assert_eq!(list.filter("titre 4241"), 1, "a neighbour is untouched");
        assert_eq!(
            list.filter("artiste 4242"),
            1,
            "its other fields still match"
        );
        assert_eq!(list.filter(""), 8_000);
    }

    /// `window` hands out copies: a later patch does not rewrite a row a screen
    /// is drawing, so Compose's `TrackRow` never changes under its own key.
    #[test]
    fn a_window_is_a_copy_not_a_view() {
        let registry = Registry::new();
        let list: Arc<List> = registry.open(rows(2));
        let page = list.window(0, 2);
        registry.update_rows("deezer:0", |row| row.title = "Changé".to_owned());
        assert_eq!(page[0].title, "Titre 0");
        assert_eq!(list.window(0, 1)[0].title, "Changé");
    }
}
