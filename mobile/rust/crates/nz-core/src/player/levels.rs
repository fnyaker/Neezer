//! What the server measured about a title, kept on the device: its loudness
//! (`webapp/src/lib/gaincache.js`) and its silence bounds (`lib/edges.js`).
//!
//! Kept across restarts, because a gain is only right from the FIRST sample: a
//! title played again after one used to start before `POST /api/gains`
//! answered, un-normalised, then jumped to its level under the listener.
//!
//! A real value is known for good. An « absent » (`null`: the server has not
//! measured the file yet) is remembered for this process only, and a list read
//! since that says the value wins over it. A real value is never replaced by an
//! absent one. The oldest leave past the caps.

use std::collections::{HashMap, HashSet};

use nz_cache::kv::Kv;
use serde::{Deserialize, Serialize};

const KEY_GAINS: &str = "player.gains";
const KEY_EDGES: &str = "player.edges";

/// Titles kept: ~40 bytes each, one write per title that brought news.
pub(super) const GAINS_MAX: usize = 4_000;
/// `edges.js#MAX`.
pub(super) const EDGES_MAX: usize = 400;

/// A track and the threshold its bounds were measured at, in whole dB.
pub(super) type EdgesKey = (String, i32);

#[derive(Clone, Copy, Serialize, Deserialize)]
struct Gain {
    g: f32,
    /// When it was learned, Unix seconds.
    t: u64,
}

#[derive(Clone, Serialize, Deserialize)]
struct Bounds {
    id: String,
    db: i32,
    start: f64,
    end: f64,
    duration: f64,
}

#[derive(Default)]
pub(super) struct Levels {
    gains: HashMap<String, Gain>,
    /// Answered « absent », which is not « not asked ».
    absent: HashSet<String>,
    /// Newest last.
    edges: Vec<Bounds>,
    gains_moved: bool,
    edges_moved: bool,
}

impl Levels {
    pub fn load(kv: &Kv) -> Self {
        Self {
            gains: kv.get(KEY_GAINS).unwrap_or_default(),
            edges: kv.get(KEY_EDGES).unwrap_or_default(),
            ..Self::default()
        }
    }

    /// Writes what moved since the last call: nothing at all most of the time.
    pub fn keep(&mut self, kv: &Kv) {
        if std::mem::take(&mut self.gains_moved) {
            if self.gains.len() > GAINS_MAX {
                let mut ages: Vec<u64> = self.gains.values().map(|gain| gain.t).collect();
                ages.sort_unstable();
                // The oldest eighth goes in one time, not one title per write.
                let floor = ages[ages.len() - GAINS_MAX * 7 / 8];
                self.gains.retain(|_, gain| gain.t >= floor);
            }
            if let Err(error) = kv.set(KEY_GAINS, &self.gains) {
                tracing::debug!(%error, "gains not kept");
            }
        }
        if std::mem::take(&mut self.edges_moved) {
            let over = self.edges.len().saturating_sub(EDGES_MAX);
            self.edges.drain(..over);
            if let Err(error) = kv.set(KEY_EDGES, &self.edges) {
                tracing::debug!(%error, "silence bounds not kept");
            }
        }
    }

    pub fn has_gain(&self, id: &str) -> bool {
        self.gains.contains_key(id) || self.absent.contains(id)
    }

    /// The loudness of `id`; `None` when it is absent or was never asked.
    pub fn gain(&self, id: &str) -> Option<f32> {
        self.gains.get(id).map(|gain| gain.g)
    }

    pub fn learn_gain(&mut self, id: &str, g: Option<f32>) {
        let Some(g) = g else {
            if !self.gains.contains_key(id) {
                self.absent.insert(id.to_owned());
            }
            return;
        };
        if self.gain(id) != Some(g) {
            self.absent.remove(id);
            self.gains.insert(id.to_owned(), Gain { g, t: now_s() });
            self.gains_moved = true;
        }
    }

    /// The loudness a list row carried, for a title nobody measured yet here.
    /// `keep`: written to the device, which is worth a write only to somebody
    /// whose sound depends on it.
    pub fn learn_listed(&mut self, id: &str, g: f32, keep: bool) {
        if self.gain(id).is_none() {
            let moved = self.gains_moved;
            self.learn_gain(id, Some(g));
            self.gains_moved = moved || keep;
        }
    }

    /// The gains a request for `ids` brought: an id it does not name is absent.
    pub fn learn_gains(&mut self, ids: &[String], gains: Vec<(String, Option<f32>)>) {
        for (id, gain) in gains {
            self.learn_gain(&id, gain);
        }
        for id in ids {
            self.learn_gain(id, None);
        }
    }

    pub fn has_edges(&self, key: &EdgesKey) -> bool {
        self.edges(key).is_some()
    }

    pub fn edges(&self, key: &EdgesKey) -> Option<nz_audio::Edges> {
        let bounds = self.edges.iter().find(|bounds| same(bounds, key))?;
        Some(nz_audio::Edges {
            start: bounds.start,
            end: bounds.end,
            duration: bounds.duration,
        })
    }

    pub fn learn_edges(&mut self, key: &EdgesKey, edges: nz_audio::Edges) {
        self.edges.retain(|bounds| !same(bounds, key));
        self.edges.push(Bounds {
            id: key.0.clone(),
            db: key.1,
            start: edges.start,
            end: edges.end,
            duration: edges.duration,
        });
        self.edges_moved = true;
    }
}

fn same(bounds: &Bounds, key: &EdgesKey) -> bool {
    bounds.db == key.1 && bounds.id == key.0
}

fn now_s() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |since| since.as_secs())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn kv(tag: &str) -> (crate::player::tests::TempDir, nz_cache::Cache) {
        let dir = crate::player::tests::TempDir::new(tag);
        let cache = nz_cache::Cache::open(dir.path()).expect("the cache opens");
        (dir, cache)
    }

    #[test]
    fn a_measure_survives_a_restart_and_an_absent_one_is_asked_again() {
        let (_dir, cache) = kv("levels-restart");
        let kv = cache.kv();
        let mut levels = Levels::load(&kv);
        levels.learn_gains(
            &["a".into(), "b".into(), "c".into()],
            vec![("a".into(), Some(-7.5)), ("b".into(), None)],
        );
        levels.learn_gain("a", None);
        assert!(levels.has_gain("b") && levels.gain("b").is_none());
        assert!(
            levels.has_gain("c"),
            "an id the answer does not name is absent"
        );
        levels.keep(&kv);
        let levels = Levels::load(&kv);
        assert_eq!(levels.gain("a"), Some(-7.5));
        assert!(!levels.has_gain("b") && !levels.has_gain("c"));
    }

    #[test]
    fn nothing_is_written_when_nothing_moved() {
        let (_dir, cache) = kv("levels-still");
        let kv = cache.kv();
        let mut levels = Levels::load(&kv);
        levels.learn_gain("a", Some(1.0));
        assert!(levels.gains_moved);
        levels.keep(&kv);
        levels.learn_gain("a", Some(1.0));
        levels.learn_gain("a", None);
        assert!(!levels.gains_moved && !levels.edges_moved);
    }

    #[test]
    fn a_listed_loudness_fills_what_is_not_known_and_is_written_for_whom_it_serves() {
        let mut levels = Levels::default();
        levels.learn_listed("a", -7.5, false);
        assert_eq!(levels.gain("a"), Some(-7.5));
        assert!(!levels.gains_moved, "normalisation off: no write");
        levels.learn_gain("b", None);
        levels.learn_listed("b", -3.0, true);
        assert_eq!(levels.gain("b"), Some(-3.0), "a later list has measured it");
        assert!(levels.gains_moved);
        levels.learn_listed("b", -9.0, true);
        assert_eq!(levels.gain("b"), Some(-3.0), "what is known stands");
    }

    #[test]
    fn the_oldest_leave_past_the_cap() {
        let (_dir, cache) = kv("levels-cap");
        let kv = cache.kv();
        let mut levels = Levels::load(&kv);
        for at in 0..=GAINS_MAX as u64 {
            levels.gains.insert(at.to_string(), Gain { g: 0.0, t: at });
        }
        levels.gains_moved = true;
        let edges = nz_audio::Edges {
            start: 0.5,
            end: 9.5,
            duration: 10.0,
        };
        for at in 0..=EDGES_MAX {
            levels.learn_edges(&(at.to_string(), -60), edges);
        }
        levels.keep(&kv);
        let levels = Levels::load(&kv);
        assert!(levels.gains.len() <= GAINS_MAX);
        assert!(levels.has_gain(&GAINS_MAX.to_string()) && !levels.has_gain("0"));
        assert!(!levels.has_edges(&("0".into(), -60)));
        assert_eq!(levels.edges(&(EDGES_MAX.to_string(), -60)), Some(edges));
        assert!(!levels.has_edges(&(EDGES_MAX.to_string(), -50)));
    }
}
