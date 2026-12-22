//! One write lane per (flag, title): the taps on one heart reach the server in
//! the order they were made, and only the LAST one is sent.
//!
//! Two taps in a row on a heart launched two requests at once; on a mobile link
//! they can land in either order (two sockets, a retry), and the server ended
//! on the first tap while the screen showed the second. The lane serializes the
//! writes of one key and coalesces what is queued: a tap that a newer tap has
//! overtaken while it waited is not sent at all (latest wins — what a person
//! means by tapping twice), and a refusal only rolls the row back when no newer
//! tap has moved it since (the newer one owns the row).

use std::collections::HashMap;
use std::sync::{Arc, Mutex};

/// Which flag a lane carries: the heart and the thumb are independent writes,
/// and the heart of an album, an artist or a playlist is none of a title's.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub(crate) enum Flag {
    Favorite,
    Dislike,
    /// Keyed `<kind>:<id>` (`entity/heart.rs`).
    Entity,
    /// « Je n'aime pas cet artiste » (`entity/dislike.rs`).
    ArtistDislike,
}

#[derive(Default)]
struct Lane {
    /// Held across the request: one write of this key on the wire at a time.
    gate: Arc<tokio::sync::Mutex<()>>,
    /// The number of the latest tap.
    latest: u64,
    /// Taps not yet finished; the lane is dropped at zero (the map stays small).
    pending: u32,
    /// What the server is known to hold while taps are pending: what the first
    /// of them found (or a page that lands beside them), then each accepted write.
    server: Option<bool>,
}

#[derive(Default)]
pub(crate) struct WriteLanes {
    lanes: Mutex<HashMap<(Flag, String), Lane>>,
}

/// A tap's place in its lane.
pub(crate) struct Ticket<'a> {
    lanes: &'a WriteLanes,
    id: (Flag, String),
    number: u64,
    gate: Arc<tokio::sync::Mutex<()>>,
}

impl WriteLanes {
    /// Takes a number for a new tap (synchronously, so the order is the order of
    /// the calls, not of the scheduler).
    pub(crate) fn ticket(&self, flag: Flag, key: &str) -> Ticket<'_> {
        let id = (flag, key.to_owned());
        let mut lanes = self.lanes.lock().unwrap_or_else(|e| e.into_inner());
        let lane = lanes.entry(id.clone()).or_default();
        lane.latest += 1;
        lane.pending += 1;
        Ticket {
            lanes: self,
            number: lane.latest,
            gate: lane.gate.clone(),
            id,
        }
    }

    /// A page says what the server holds, for taps that found nothing to know it.
    pub(crate) fn served(&self, flag: Flag, key: &str, on: bool) {
        let mut lanes = self.lanes.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(lane) = lanes.get_mut(&(flag, key.to_owned())) {
            lane.server.get_or_insert(on);
        }
    }

    fn latest(&self, id: &(Flag, String)) -> u64 {
        let lanes = self.lanes.lock().unwrap_or_else(|e| e.into_inner());
        lanes.get(id).map_or(0, |lane| lane.latest)
    }

    /// Taps of this key still running (tests).
    #[cfg(test)]
    pub(crate) fn len(&self) -> usize {
        self.lanes.lock().unwrap_or_else(|e| e.into_inner()).len()
    }
}

impl Ticket<'_> {
    pub(crate) fn gate(&self) -> Arc<tokio::sync::Mutex<()>> {
        self.gate.clone()
    }

    /// Whether no tap came after this one.
    pub(crate) fn is_latest(&self) -> bool {
        self.lanes.latest(&self.id) == self.number
    }

    /// What the flag was before this tap, if anything here says it; an earlier
    /// tap still pending knows better (what is on screen is then its own
    /// optimism).
    pub(crate) fn found(&self, on: Option<bool>) {
        self.with_lane(|lane| lane.server = lane.server.or(on));
    }

    /// The server took this write.
    pub(crate) fn landed(&self, on: bool) {
        self.with_lane(|lane| lane.server = Some(on));
    }

    /// What the flag must show as this tap leaves: the server's word, `None`
    /// inside when nothing here ever said it. `None` while a newer tap owns it.
    pub(crate) fn owed(&self) -> Option<Option<bool>> {
        let lanes = self.lanes.lanes.lock().unwrap_or_else(|e| e.into_inner());
        let lane = lanes.get(&self.id)?;
        // Alone: the newer tap was cancelled before it was sent.
        (lane.latest == self.number || lane.pending == 1).then_some(lane.server)
    }

    fn with_lane(&self, change: impl FnOnce(&mut Lane)) {
        let mut lanes = self.lanes.lanes.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(lane) = lanes.get_mut(&self.id) {
            change(lane);
        }
    }
}

impl Drop for Ticket<'_> {
    fn drop(&mut self) {
        let mut lanes = self.lanes.lanes.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(lane) = lanes.get_mut(&self.id) {
            lane.pending = lane.pending.saturating_sub(1);
            if lane.pending == 0 {
                lanes.remove(&self.id);
            }
        }
    }
}
