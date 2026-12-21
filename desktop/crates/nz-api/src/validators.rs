//! The browser's revalidation, for the native client: every JSON GET whose last
//! answer carried an `ETag` is asked again with `If-None-Match`, and a `304`
//! serves the body kept here — 0 body bytes for a list that did not change.
//!
//! The server gives every JSON GET a weak validator and `private, no-cache`
//! (`neezer/web.py`, `_validate`), so the web app's browser revalidates on its
//! own; a 4 000-title favourites page is ~200 KB of gzip to say nothing
//! changed. The native core sent every GET unconditionally: the wire contract
//! `playlists/create` caught it (`webapp/test/wire/contracts`), the SPA's list
//! re-read carrying `If-None-Match`, the phone's not.
//!
//! In memory only, like a browser tab's working set, and bounded by count and
//! by bytes: the durable copy of what a screen shows offline is the response
//! cache (`cache_trait.rs`), not this. Keyed by account, so one person's
//! validator never answers for another.

use std::collections::{HashMap, VecDeque};
use std::sync::Mutex;

/// At most this many validators are kept…
const MAX_ENTRIES: usize = 256;
/// …and at most this many body bytes in all (a favourites page is ~2 MB of JSON).
const MAX_BYTES: usize = 32 * 1024 * 1024;

#[derive(Clone)]
pub(crate) struct Validated {
    pub etag: String,
    pub body: Vec<u8>,
}

#[derive(Default)]
struct Inner {
    entries: HashMap<(String, String), Validated>,
    /// Least recently used first.
    order: VecDeque<(String, String)>,
    bytes: usize,
}

#[derive(Default)]
pub(crate) struct Validators {
    inner: Mutex<Inner>,
}

impl Validators {
    pub fn get(&self, owner: &str, path: &str) -> Option<Validated> {
        let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
        let key = (owner.to_owned(), path.to_owned());
        let found = inner.entries.get(&key).cloned()?;
        touch(&mut inner.order, &key);
        Some(found)
    }

    pub fn put(&self, owner: &str, path: &str, etag: String, body: Vec<u8>) {
        if body.len() > MAX_BYTES {
            return;
        }
        let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
        let key = (owner.to_owned(), path.to_owned());
        let size = body.len();
        if let Some(old) = inner.entries.insert(key.clone(), Validated { etag, body }) {
            inner.bytes -= old.body.len();
        }
        inner.bytes += size;
        touch(&mut inner.order, &key);
        while inner.entries.len() > MAX_ENTRIES || inner.bytes > MAX_BYTES {
            let Some(oldest) = inner.order.pop_front() else {
                break;
            };
            if let Some(gone) = inner.entries.remove(&oldest) {
                inner.bytes -= gone.body.len();
            }
        }
    }

    /// A path whose kept body must not answer again (a refusal, a write that
    /// changed it, a body that no longer decodes).
    pub fn forget(&self, owner: &str, path: &str) {
        let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
        let key = (owner.to_owned(), path.to_owned());
        if let Some(gone) = inner.entries.remove(&key) {
            inner.bytes -= gone.body.len();
            inner.order.retain(|kept| kept != &key);
        }
    }

    /// Everything, at a sign-out.
    pub fn clear(&self) {
        let mut inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
        *inner = Inner::default();
    }

    #[cfg(test)]
    fn len(&self) -> (usize, usize) {
        let inner = self.inner.lock().unwrap_or_else(|error| error.into_inner());
        (inner.entries.len(), inner.bytes)
    }
}

fn touch(order: &mut VecDeque<(String, String)>, key: &(String, String)) {
    order.retain(|kept| kept != key);
    order.push_back(key.clone());
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_validator_is_per_account_and_per_path() {
        let kept = Validators::default();
        kept.put("1", "/me/playlists", "W/\"a\"".into(), b"[1]".to_vec());
        assert_eq!(kept.get("1", "/me/playlists").unwrap().etag, "W/\"a\"");
        assert!(kept.get("2", "/me/playlists").is_none(), "another account");
        assert!(kept.get("1", "/me/favorites").is_none(), "another path");
        kept.forget("1", "/me/playlists");
        assert!(kept.get("1", "/me/playlists").is_none());
        assert_eq!(kept.len(), (0, 0));
    }

    #[test]
    fn the_oldest_goes_first_when_the_count_is_full() {
        let kept = Validators::default();
        for n in 0..MAX_ENTRIES + 10 {
            kept.put("1", &format!("/p/{n}"), "e".into(), vec![0; 4]);
        }
        // A read keeps an entry young.
        assert!(kept.get("1", "/p/10").is_some());
        kept.put("1", "/p/new", "e".into(), vec![0; 4]);
        assert!(kept.get("1", "/p/10").is_some(), "the one just read stays");
        assert!(kept.get("1", "/p/11").is_none(), "the oldest left");
        assert_eq!(kept.len().0, MAX_ENTRIES);
    }

    #[test]
    fn the_byte_budget_holds_and_a_replace_counts_once() {
        let kept = Validators::default();
        kept.put("1", "/a", "e".into(), vec![0; MAX_BYTES / 2]);
        kept.put("1", "/a", "f".into(), vec![0; MAX_BYTES / 2]);
        assert_eq!(kept.len(), (1, MAX_BYTES / 2));
        kept.put("1", "/b", "e".into(), vec![0; MAX_BYTES / 2 + 1]);
        assert!(
            kept.get("1", "/a").is_none(),
            "over the budget, the oldest left"
        );
        assert_eq!(kept.len(), (1, MAX_BYTES / 2 + 1));
        kept.put("1", "/huge", "e".into(), vec![0; MAX_BYTES + 1]);
        assert!(
            kept.get("1", "/huge").is_none(),
            "a body over the budget is not kept"
        );
    }
}
