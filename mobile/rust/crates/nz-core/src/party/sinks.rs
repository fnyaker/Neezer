//! A listener list that can SHRINK: every `subscribe` answers an id, and
//! `unsubscribe(id)` really drops the listener.
//!
//! Both the party and the remote control used to keep a `Vec` that only ever
//! grew: each Kotlin model that subscribed (one per player sheet opened, one per
//! claim screen) left its listener — and through it the model, its scope and its
//! state — alive in Rust for the life of the process, and every later change was
//! delivered to all of the dead ones too (audit finding 16). `remote` uses this
//! same type (`crate::party::sinks::Sinks`), so both services follow one rule.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

/// The listeners of one service, each under the id `add` answered.
pub(crate) struct Sinks<T: ?Sized> {
    next: AtomicU64,
    list: Mutex<Vec<(u64, Arc<T>)>>,
}

impl<T: ?Sized> Default for Sinks<T> {
    fn default() -> Self {
        Self::new()
    }
}

impl<T: ?Sized> Sinks<T> {
    pub(crate) const fn new() -> Self {
        Sinks {
            next: AtomicU64::new(0),
            list: Mutex::new(Vec::new()),
        }
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, Vec<(u64, Arc<T>)>> {
        self.list
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Registers `sink` and answers its id (never 0, never reused).
    pub(crate) fn add(&self, sink: Arc<T>) -> u64 {
        let id = self.next.fetch_add(1, Ordering::Relaxed) + 1;
        self.lock().push((id, sink));
        id
    }

    /// Drops the listener registered under `id`. `false` when there was none (an
    /// id removed twice, or never handed out): removing is idempotent.
    pub(crate) fn remove(&self, id: u64) -> bool {
        let mut list = self.lock();
        let before = list.len();
        list.retain(|(held, _)| *held != id);
        list.len() != before
    }

    /// The listeners right now, cloned out so that nobody is called under the
    /// lock (a listener may subscribe or unsubscribe from inside its call).
    pub(crate) fn snapshot(&self) -> Vec<Arc<T>> {
        self.lock()
            .iter()
            .map(|(_, sink)| Arc::clone(sink))
            .collect()
    }

    pub(crate) fn len(&self) -> usize {
        self.lock().len()
    }

    pub(crate) fn clear(&self) {
        self.lock().clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    trait Ping: Send + Sync {
        fn ping(&self);
    }

    struct Counter(AtomicU64);

    impl Ping for Counter {
        fn ping(&self) {
            self.0.fetch_add(1, Ordering::Relaxed);
        }
    }

    /// A model that subscribes on open and unsubscribes on dispose, 1 000 times
    /// over (a person opening the player sheet all day): the list ends EMPTY and
    /// never held more than one. The old `Vec::push`-only list ended at 1 000.
    #[test]
    fn a_thousand_subscribe_unsubscribe_cycles_leave_no_listener() {
        let sinks: Sinks<dyn Ping> = Sinks::new();
        let mut peak = 0;
        for _ in 0..1_000 {
            let id = sinks.add(Arc::new(Counter(AtomicU64::new(0))));
            peak = peak.max(sinks.len());
            assert!(sinks.remove(id));
        }
        assert_eq!(sinks.len(), 0, "1 000 cycles, 0 listeners left");
        assert_eq!(peak, 1, "never more than the one live model");
    }

    /// Removing one id leaves the others in place and still called; a second
    /// removal of the same id is a no-op, and ids are never reused.
    #[test]
    fn removing_one_listener_keeps_the_others() {
        let sinks: Sinks<dyn Ping> = Sinks::new();
        let a = Arc::new(Counter(AtomicU64::new(0)));
        let b = Arc::new(Counter(AtomicU64::new(0)));
        let first = sinks.add(a.clone());
        let second = sinks.add(b.clone());
        assert_ne!(first, second);
        assert!(sinks.remove(first));
        assert!(!sinks.remove(first), "a second removal changes nothing");
        for sink in sinks.snapshot() {
            sink.ping();
        }
        assert_eq!(
            a.0.load(Ordering::Relaxed),
            0,
            "the removed one hears nothing"
        );
        assert_eq!(
            b.0.load(Ordering::Relaxed),
            1,
            "the kept one hears the change"
        );
        let third = sinks.add(a.clone());
        assert!(third > second, "an id is never handed out twice");
        sinks.clear();
        assert_eq!(sinks.len(), 0);
    }
}
