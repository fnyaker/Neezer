//! A heart tapped anywhere enters or leaves the favourites at once: the open
//! list and the kept copy, with **no request** (`actions.js#updateFavTracksCache`).
//!
//! The kept body of 8 000 titles is not rewritten at each tap: the taps are kept
//! beside it, and laid over it when it is read. A fresh answer that agrees with
//! a tap makes it useless; one that does not may have left the server before the
//! write landed, so a recent tap ([`LANDING_MS`]) is laid over it too.

use std::sync::{Arc, Mutex, MutexGuard, PoisonError, Weak};

use serde::{Deserialize, Serialize};

use super::store;
use crate::core::{Core, liked_key};
use crate::lists::{List, Row};

/// How long a write may still be on its way: the client gives a dead link up
/// after 30 s, twice that leaves room for the one before it on the same heart.
const LANDING_MS: i64 = 60_000;

/// The favourites' taps, and the lists that show them.
#[derive(Default)]
pub(crate) struct Stars {
    state: Mutex<State>,
}

#[derive(Default)]
struct State {
    /// The taps of this account were read back from the device.
    read: bool,
    /// Oldest first, one per title.
    taps: Vec<Tap>,
    /// The favourites on a screen.
    open: Vec<Weak<List>>,
    /// Hearts whose title no list on the device could give.
    missed: u64,
}

#[derive(Serialize, Deserialize)]
struct Tap {
    key: String,
    on: bool,
    at: i64,
    /// What the list shows of it, for a heart lit.
    row: Option<Row>,
}

impl Stars {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Somebody else's favourites from now on; theirs stay on the device.
    pub(crate) fn reset(&self) {
        let mut state = self.lock();
        let missed = state.missed;
        *state = State {
            missed,
            ..State::default()
        };
    }
}

impl State {
    fn read(&mut self, core: &Core) {
        if self.read {
            return;
        }
        self.read = true;
        self.taps = store::read(core, store::FAVORITE_TAPS, "")
            .and_then(|body| nz_model::decode::from_str(&body).ok())
            .unwrap_or_default();
    }

    fn keep(&self, core: &Core) {
        if self.taps.is_empty() {
            store::forget(core, store::FAVORITE_TAPS, "");
        } else if let Ok(body) = serde_json::to_string(&self.taps) {
            super::keep(core, store::FAVORITE_TAPS, "", &body);
        }
    }

    /// The rows as the taps leave them.
    fn over(&self, rows: &mut Vec<Row>) {
        if self.taps.is_empty() {
            return;
        }
        for tap in &self.taps {
            let at = rows.iter().position(|row| named(row, &tap.key));
            match (tap.on, at, &tap.row) {
                (false, Some(at), _) => {
                    rows.remove(at);
                }
                (true, None, Some(row)) => rows.insert(0, row.clone()),
                _ => {}
            }
        }
        for (position, row) in rows.iter_mut().enumerate() {
            row.position = position as u32;
        }
    }

    fn lists(&mut self) -> Vec<Arc<List>> {
        self.open.retain(|list| list.strong_count() > 0);
        self.open.iter().filter_map(Weak::upgrade).collect()
    }
}

/// Whether `row` is the title [`liked_key`] names `key`.
fn named(row: &Row, key: &str) -> bool {
    row.key == key || liked_key(&row.key) == key
}

impl Core {
    /// A heart was tapped, or a refused one put back.
    pub(crate) fn star_tapped(&self, key: &str, on: bool) {
        let key = liked_key(key);
        let mut state = self.stars().lock();
        state.read(self);
        let lists = state.lists();
        let before = state.taps.iter().position(|tap| tap.key == key);
        let mut row = before.and_then(|at| state.taps.remove(at).row);
        if !on {
            for list in &lists {
                row = list.take(|row| named(row, &key)).or(row);
            }
        } else {
            row = self.lists().find(|row| named(row, &key)).or(row);
            if let Some(row) = &mut row {
                row.key = key.clone();
                row.liked = true;
                row.added_at = 0;
            } else {
                state.missed += 1;
            }
        }
        if let (true, Some(row)) = (on, &mut row) {
            for list in &lists {
                list.put_first(row.clone(), |other| named(other, &key));
            }
            // What the device holds is asked again each time the list opens.
            row.downloaded = false;
        }
        state.taps.push(Tap {
            key,
            on,
            at: crate::offline::now_ms(),
            row,
        });
        state.keep(self);
    }

    /// The kept favourites, as the taps since leave them.
    pub(super) fn over_kept_stars(&self, rows: &mut Vec<Row>) {
        let mut state = self.stars().lock();
        state.read(self);
        state.over(rows);
    }

    /// A fresh answer, asked at `asked` (ms): the taps it already holds are
    /// forgotten, the ones it may not have heard of are laid over it.
    pub(super) fn over_fresh_stars(&self, rows: &mut Vec<Row>, asked: i64) {
        let mut state = self.stars().lock();
        state.read(self);
        let before = state.taps.len();
        if before > 0 {
            let held: std::collections::HashSet<String> =
                rows.iter().map(|row| liked_key(&row.key)).collect();
            state
                .taps
                .retain(|tap| tap.on != held.contains(&tap.key) && tap.at > asked - LANDING_MS);
        }
        if state.taps.len() != before {
            state.keep(self);
        }
        state.over(rows);
    }

    /// Opens the favourites for a screen: a list the hearts tapped anywhere
    /// enter and leave.
    pub fn open_favorites(&self, mut rows: Vec<Row>) -> Arc<List> {
        let mut state = self.stars().lock();
        state.read(self);
        state.over(&mut rows);
        let list = self.lists().open(rows);
        state.lists();
        state.open.push(Arc::downgrade(&list));
        list
    }

    /// How many hearts were lit whose title nothing on the device could show: the
    /// favourites are to be read again when this moves. 0 requests otherwise.
    pub fn favorites_missed(&self) -> u64 {
        self.stars().lock().missed
    }
}
