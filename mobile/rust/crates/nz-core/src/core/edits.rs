//! A read in flight never overwrites what the person did meanwhile.
//!
//! Every kept body (a page, a list) has two writers: the answer of a read, and
//! an action of the person that patches it. On a slow link the read may have
//! been answered by the server BEFORE the action, and land after it: written as
//! it is, it takes the action back (a switch that flips back, a removed title
//! that returns). So a read takes a [`Mark`] when it leaves, an action holds an
//! [`Edit`] for as long as it runs, and the read asks [`Edits::settled`] before
//! it writes.

use std::collections::HashMap;
use std::sync::{Mutex, MutexGuard, PoisonError};

#[derive(Default, Clone, Copy)]
struct Entry {
    /// Actions running now.
    running: u32,
    /// Actions that ended.
    ended: u64,
    /// The flag the last action left, where the body has one ([`Edits::leave`]).
    left: Option<bool>,
}

/// The actions of the person on each kept body, by its key.
#[derive(Default)]
pub(crate) struct Edits {
    entries: Mutex<HashMap<String, Entry>>,
}

/// What a read saw of its body's actions when it left.
pub(crate) struct Mark {
    key: String,
    /// `None`: an action was already running, the server may not have it yet.
    ended: Option<u64>,
}

/// The same for every body of one kind.
pub(crate) struct Marks {
    prefix: String,
    seen: HashMap<String, Entry>,
}

/// An action on one kept body, from before its patch to after its answer
/// (a cancelled call ends it too).
pub(crate) struct Edit<'a> {
    edits: &'a Edits,
    key: String,
}

impl Edits {
    fn lock(&self) -> MutexGuard<'_, HashMap<String, Entry>> {
        self.entries.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// `kind` and `id` name the body, as the caller's own store does.
    fn key(kind: &str, id: &str) -> String {
        format!("{kind}|{id}")
    }

    pub fn begin(&self, kind: &str, id: &str) -> Edit<'_> {
        let key = Edits::key(kind, id);
        self.lock().entry(key.clone()).or_default().running += 1;
        Edit { edits: self, key }
    }

    pub fn mark(&self, kind: &str, id: &str) -> Mark {
        let key = Edits::key(kind, id);
        let entry = self.lock().get(&key).copied().unwrap_or_default();
        Mark {
            key,
            ended: (entry.running == 0).then_some(entry.ended),
        }
    }

    /// The marks of every body of `kind`, for a read that learns only from its
    /// answer which ones it holds (a page of rows).
    pub fn marks(&self, kind: &str) -> Marks {
        let prefix = Edits::key(kind, "");
        Marks {
            seen: self
                .lock()
                .iter()
                .filter(|(key, _)| key.starts_with(&prefix))
                .map(|(key, entry)| (key.clone(), *entry))
                .collect(),
            prefix,
        }
    }

    /// [`Edits::settled`] for body `id` of a [`Marks`].
    pub fn settled_among(&self, marks: &Marks, id: &str) -> bool {
        let key = format!("{}{id}", marks.prefix);
        let seen = marks.seen.get(&key).copied().unwrap_or_default();
        self.settled(&Mark {
            key,
            ended: (seen.running == 0).then_some(seen.ended),
        })
    }

    /// The flag of this body as its running action leaves it, for a read that
    /// lands with no kept copy to look at. `None`: the action does not know.
    pub fn leave(&self, kind: &str, id: &str, flag: Option<bool>) {
        self.lock().entry(Edits::key(kind, id)).or_default().left = flag;
    }

    /// The flag to draw over an answer that is older than an action; `None`:
    /// the answer's own.
    pub fn left_since(&self, mark: &Mark) -> Option<bool> {
        if self.settled(mark) {
            return None;
        }
        self.lock().get(&mark.key)?.left
    }

    /// Somebody else signs in: what the last person tapped is not theirs.
    pub fn forget_left(&self) {
        self.lock().values_mut().for_each(|entry| entry.left = None);
    }

    /// Whether nothing touched the body since `mark`: the answer is the truth.
    pub fn settled(&self, mark: &Mark) -> bool {
        let entry = self.lock().get(&mark.key).copied().unwrap_or_default();
        entry.running == 0 && mark.ended == Some(entry.ended)
    }
}

impl Drop for Edit<'_> {
    fn drop(&mut self) {
        if let Some(entry) = self.edits.lock().get_mut(&self.key) {
            entry.running = entry.running.saturating_sub(1);
            entry.ended += 1;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_answer_is_the_truth_only_when_nothing_ran_beside_it() {
        let edits = Edits::default();
        let mark = edits.mark("show", "1");
        assert!(edits.settled(&mark));

        let edit = edits.begin("show", "1");
        assert!(!edits.settled(&mark), "an action runs");
        let during = edits.mark("show", "1");
        drop(edit);
        assert!(!edits.settled(&mark), "it ran while the read flew");
        assert!(!edits.settled(&during), "the read left beside it");
        assert!(edits.settled(&edits.mark("show", "1")), "a later read");
        assert!(edits.settled(&edits.mark("show", "2")), "another body");

        let marks = edits.marks("show");
        assert!(edits.settled_among(&marks, "1"));
        drop(edits.begin("show", "2"));
        assert!(edits.settled_among(&marks, "1"));
        assert!(!edits.settled_among(&marks, "2"), "new since the marks");
    }

    #[test]
    fn a_flag_left_by_an_action_is_drawn_over_an_older_answer_only() {
        let edits = Edits::default();
        let before = edits.mark("star", "1");
        let edit = edits.begin("star", "1");
        edits.leave("star", "1", Some(true));
        assert_eq!(edits.left_since(&before), Some(true));
        drop(edit);
        assert_eq!(edits.left_since(&before), Some(true));
        assert_eq!(edits.left_since(&edits.mark("star", "1")), None, "newer");
        edits.forget_left();
        assert_eq!(edits.left_since(&before), None, "another person");
    }
}
