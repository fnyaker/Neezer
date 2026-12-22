//! The show pages this process already parsed, so a windowed list does not
//! re-read and re-deserialise a whole show on every viewport report.
//!
//! Measured before this file (`a_scrolled_show_reads_its_copy_from_disk_once`):
//! one `episode_cards` call read the stored show from disk and parsed it — 40
//! windows over a 2 000-episode show were 40 reads of a ~2 MB JSON body, on the
//! scrolling thread. Now the parsed page is kept in memory next to the file it
//! came from: **0** disk reads while the file is unchanged.
//!
//! Three rules keep the memory copy honest:
//!
//! - every write of a show goes through [`write`] and every removal through
//!   [`forget`], which update the memory copy in the same call;
//! - a read compares the file's length and modification time with the ones the
//!   copy was taken at (one `stat`, no read), so a file changed or removed
//!   behind this module's back (a cache wipe, another process) is read again
//!   or answered `None`;
//! - the key is the file's PATH, which already holds the cache directory, the
//!   account and the show — another person on the device never sees this
//!   one's page, and two cores over two directories never share one.
//!
//! Bounded: the last [`KEPT`] shows (the page being read, the player's episode
//! panel, the one just left), never every show ever opened.

use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::SystemTime;

use super::store;
use super::views::ShowPage;
use crate::core::Core;

/// How many parsed shows the process keeps (most recent first).
const KEPT: usize = 3;

/// What a file looked like when its copy was taken.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Stamp {
    len: u64,
    modified: Option<SystemTime>,
}

struct Entry {
    path: PathBuf,
    stamp: Stamp,
    page: Arc<ShowPage>,
}

static PAGES: Mutex<Vec<Entry>> = Mutex::new(Vec::new());

fn pages() -> MutexGuard<'static, Vec<Entry>> {
    PAGES
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn stamp(path: &Path) -> Option<Stamp> {
    let meta = std::fs::metadata(path).ok()?;
    Some(Stamp {
        len: meta.len(),
        modified: meta.modified().ok(),
    })
}

fn remember(path: PathBuf, stamp: Stamp, page: Arc<ShowPage>) {
    let mut pages = pages();
    pages.retain(|entry| entry.path != path);
    pages.insert(0, Entry { path, stamp, page });
    pages.truncate(KEPT);
}

fn drop_path(path: &Path) {
    pages().retain(|entry| entry.path != path);
}

/// The stored page of show `id`, parsed once per version of its file.
pub(super) fn read(core: &Core, id: &str) -> Option<Arc<ShowPage>> {
    let path = store::path_of(core, store::SHOW, id);
    let Some(now) = stamp(&path) else {
        drop_path(&path);
        return None;
    };
    {
        let mut pages = pages();
        if let Some(at) = pages.iter().position(|entry| entry.path == path) {
            if pages[at].stamp == now {
                let entry = pages.remove(at);
                let page = Arc::clone(&entry.page);
                pages.insert(0, entry);
                return Some(page);
            }
            pages.remove(at);
        }
    }
    // The stamp is taken BEFORE the read: a file rewritten in between is kept
    // under the older stamp, so the next read sees a mismatch and reads again
    // (never the other way round).
    let body = store::read(core, store::SHOW, id)?;
    let page: ShowPage = nz_model::decode::from_str(&body).ok()?;
    let page = Arc::new(page);
    remember(path, now, Arc::clone(&page));
    Some(page)
}

/// Keeps `page` on disk and in memory, under its show's id.
pub(super) fn write(core: &Core, page: &ShowPage) {
    let id = page.show.id.as_str();
    let path = store::path_of(core, store::SHOW, id);
    let written = serde_json::to_string(page)
        .ok()
        .is_some_and(|body| store::write(core, store::SHOW, id, &body).is_ok());
    match stamp(&path) {
        Some(now) if written => remember(path, now, Arc::new(page.clone())),
        // Not written: whatever the disk holds is the truth, read it next time.
        _ => drop_path(&path),
    }
}

/// Changes what the device holds of show `id`, as it stands NOW: a request that
/// read the page before leaving must not write that old page back over what
/// landed meanwhile. `None` when the device holds nothing (nothing is written).
pub(super) fn update(
    core: &Core,
    id: &str,
    change: impl FnOnce(&mut ShowPage),
) -> Option<ShowPage> {
    static ONE_AT_A_TIME: Mutex<()> = Mutex::new(());
    let _turn = ONE_AT_A_TIME
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    let mut page = ShowPage::clone(&*read(core, id)?);
    change(&mut page);
    write(core, &page);
    Some(page)
}

/// Forgets show `id` on disk and in memory.
pub(super) fn forget(core: &Core, id: &str) {
    store::forget(core, store::SHOW, id);
    drop_path(&store::path_of(core, store::SHOW, id));
}
