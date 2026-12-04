//! **The next title, kept in RAM** — the person's own ask (2026-12-04, from a
//! phone on a mobile link): « on pourrait se permettre de précharger le son en
//! RAM… au minimum le son suivant… ça permettrait d'accélérer un skip ».
//!
//! ONE slot, holding the next row's ENCODED bytes — the file the server sent,
//! never decoded PCM (four minutes of f32 stereo at 48 kHz is ~92 MB; the same
//! four minutes of Opus 320 is ~9.6 MB, of Opus 128 ~3.8 MB). It is filled
//! without a single new request (rule 1 and rule 3):
//!
//! - from the warmer's own fetch of the next row (`warm.rs`, already on the
//!   `Prefetch` lane that yields to `User`): the body is kept while it is
//!   written to disk;
//! - or by one `fs::read` when the next row is already on the device (a
//!   download, the play cache), which the warmer reaches only after the current
//!   row is playable and its 3 s delay — never during a load.
//!
//! The engine asks the slot BEFORE the disk and the network
//! (`StreamOpener::memory`), so a voice built for that row — the preload, or a
//! load when the preload was lost — reads RAM.
//!
//! **Bounded.** [`SLOT_MAX_BYTES`] (16 MiB): a FLAC above it stays on disk. The
//! slot lets go when its row is neither next nor the row opening (a skip, a new
//! queue), at [`NextInRam::clear`] (shutdown, Android's `onTrimMemory`). A voice
//! that is still decoding from those bytes keeps them alive until it ends, and
//! they are still COUNTED until then ([`NextInRam::bytes`]): worker rule 4,
//! counted bytes, never a guess.

use std::sync::{Arc, Mutex, MutexGuard, Weak};

/// The most one slot holds: a 4 min Opus 320 fits, a FLAC usually does not.
pub(crate) const SLOT_MAX_BYTES: usize = 16 * 1024 * 1024;

struct Held {
    id: String,
    /// The rung the bytes are. `None` is a download: the opener serves a
    /// download whatever rung is asked (`ServerOpener::local`), so does RAM.
    quality: Option<nz_api::Quality>,
    bytes: Arc<[u8]>,
}

#[derive(Default)]
struct Slots {
    held: Option<Held>,
    /// Bytes the slot let go while a voice still decodes them: counted while
    /// they live.
    retired: Vec<Weak<[u8]>>,
}

/// The one RAM slot, shared by the warmer (fills), the opener (reads) and the
/// player (counts, trims).
#[derive(Default)]
pub(crate) struct NextInRam {
    slots: Mutex<Slots>,
}

impl NextInRam {
    pub(crate) fn new() -> Arc<NextInRam> {
        Arc::new(NextInRam::default())
    }

    fn lock(&self) -> MutexGuard<'_, Slots> {
        self.slots.lock().unwrap_or_else(|err| err.into_inner())
    }

    /// Keeps `bytes` as row `id`'s whole file. Refused past the cap, or empty.
    pub(crate) fn put(&self, id: &str, quality: Option<nz_api::Quality>, bytes: Vec<u8>) -> bool {
        if bytes.is_empty() || bytes.len() > SLOT_MAX_BYTES {
            return false;
        }
        let mut slots = self.lock();
        Self::retire(&mut slots);
        slots.held = Some(Held {
            id: id.to_owned(),
            quality,
            bytes: Arc::from(bytes),
        });
        true
    }

    /// Row `id`'s bytes, at whatever rung they are. `quality` is the rung the
    /// engine asks now: the Auto ladder or a metered ceiling may have moved
    /// since the bytes were fetched, and bytes already in memory cost the link
    /// nothing more — playing them beats a new open at the new rung (the same
    /// rule as promoting the preloaded voice). Logged when they differ.
    pub(crate) fn get(&self, id: &str, quality: nz_api::Quality) -> Option<Arc<[u8]>> {
        let slots = self.lock();
        let held = slots.held.as_ref()?;
        if held.id != id {
            return None;
        }
        if held.quality.is_some_and(|rung| rung != quality) {
            tracing::debug!(id, held = ?held.quality, asked = ?quality, "RAM slot served at its own rung");
        }
        Some(Arc::clone(&held.bytes))
    }

    /// Whether the slot holds row `id` (at any rung).
    pub(crate) fn holds(&self, id: &str) -> bool {
        self.lock().held.as_ref().is_some_and(|held| held.id == id)
    }

    /// Lets go of the slot unless it is one of `keep` (the next row, and the
    /// row still opening from it).
    pub(crate) fn keep_only(&self, keep: &[&str]) {
        let mut slots = self.lock();
        if slots
            .held
            .as_ref()
            .is_some_and(|held| !keep.contains(&held.id.as_str()))
        {
            Self::retire(&mut slots);
        }
    }

    /// Lets go of the slot (shutdown, `onTrimMemory`). A voice decoding from it
    /// keeps its own reference until it ends.
    pub(crate) fn clear(&self) {
        let mut slots = self.lock();
        Self::retire(&mut slots);
    }

    /// The bytes held in memory because of this slot: the slot itself, plus
    /// what a voice still decodes from a slot it let go.
    pub(crate) fn bytes(&self) -> u64 {
        let mut slots = self.lock();
        slots.retired.retain(|weak| weak.strong_count() > 0);
        let held = slots
            .held
            .as_ref()
            .map(|held| held.bytes.len())
            .unwrap_or(0);
        let retired: usize = slots
            .retired
            .iter()
            .filter_map(Weak::upgrade)
            .map(|bytes| bytes.len())
            .sum();
        (held + retired) as u64
    }

    fn retire(slots: &mut Slots) {
        if let Some(held) = slots.held.take() {
            slots.retired.retain(|weak| weak.strong_count() > 0);
            if Arc::strong_count(&held.bytes) > 1 {
                slots.retired.push(Arc::downgrade(&held.bytes));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The cap holds, a voice's reference keeps the bytes counted after the
    /// slot lets go, and they stop counting when the voice ends.
    #[test]
    fn the_slot_is_capped_counted_and_released() {
        let ram = NextInRam::default();
        assert!(!ram.put("big", None, vec![0u8; SLOT_MAX_BYTES + 1]));
        assert_eq!(ram.bytes(), 0);
        assert!(ram.put("b", Some(nz_api::Quality::Opus320), vec![1u8; 1000]));
        assert!(
            ram.get("c", nz_api::Quality::Opus320).is_none(),
            "another row"
        );
        assert!(ram.get("b", nz_api::Quality::Opus64).is_some(), "any rung");
        let voice = ram.get("b", nz_api::Quality::Opus320).expect("held");
        assert_eq!(ram.bytes(), 1000);
        ram.keep_only(&["c"]);
        assert!(!ram.holds("b"));
        assert_eq!(ram.bytes(), 1000, "the voice still decodes them");
        drop(voice);
        assert_eq!(ram.bytes(), 0);
        assert!(ram.put("d", None, vec![2u8; 10]));
        assert!(
            ram.get("d", nz_api::Quality::Flac).is_some(),
            "a download, any rung"
        );
        ram.clear();
        assert_eq!(ram.bytes(), 0);
    }
}
