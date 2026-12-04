//! **A manual change drops what the device still holds** (2026-12-04, « trop
//! lent à charger quand j'appuie sur next »).
//!
//! The AAudio buffer is 500 ms–1 s on purpose (battery, bridge 12), and AAudio
//! keeps it topped up from the data callback: when « Suivant » promotes the
//! next voice in the mixer, the device still holds up to a second of the row
//! left behind, and the person hears it out before the row they chose. On a
//! MANUAL change the player asks the engine to flush the output
//! (`Engine::flush_output`); here, the `nz-out-reopen` thread pauses the
//! stream, flushes it and starts it again — AAudio's own sequence (flush is
//! only legal on a paused output stream) — and acknowledges. The buffer size is
//! untouched (no battery cost), and a natural end, a gapless handover and a
//! crossfade never flush (the player only asks for a manual change, and never
//! with « Adoucir les changements manuels », whose fade-out IS that audio).
//!
//! The asking thread (the player's worker) waits for the acknowledgement at
//! most [`FLUSH_WAIT`], so the promotion lands AFTER the pause and the voice the
//! person chose is not itself flushed; past the bound it goes on (a slow HAL
//! must never hold a tap). This handshake is host-tested; the AAudio calls
//! themselves need a device, and are NOT measured on one yet.

use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant};

/// The longest the player's worker waits for the output to be paused and
/// flushed before it hands the change to the mixer anyway.
pub const FLUSH_WAIT: Duration = Duration::from_millis(150);

/// The acknowledgements the output thread gives, by ticket.
#[derive(Default)]
pub struct FlushAcks {
    done: Mutex<u64>,
    changed: Condvar,
}

impl FlushAcks {
    /// The output dropped its buffer for every ask up to `ticket` (or there was
    /// no stream to flush).
    pub fn ack(&self, ticket: u64) {
        let mut done = self.done.lock().unwrap_or_else(|err| err.into_inner());
        if ticket > *done {
            *done = ticket;
        }
        drop(done);
        self.changed.notify_all();
    }

    /// Waits until `ticket` is acknowledged, `bound` at most. Answers whether
    /// it was.
    pub fn wait_for(&self, ticket: u64, bound: Duration) -> bool {
        let deadline = Instant::now() + bound;
        let mut done = self.done.lock().unwrap_or_else(|err| err.into_inner());
        while *done < ticket {
            let now = Instant::now();
            if now >= deadline {
                return false;
            }
            done = self
                .changed
                .wait_timeout(done, deadline - now)
                .unwrap_or_else(|err| err.into_inner())
                .0;
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    /// An acknowledged ask returns at the acknowledgement, not at the bound; an
    /// ask nobody answers returns at the bound, never later.
    #[test]
    fn a_flush_waits_for_its_ack_and_never_past_the_bound() {
        let acks = Arc::new(FlushAcks::default());
        let answering = Arc::clone(&acks);
        let thread = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(20));
            answering.ack(1);
        });
        let asked = Instant::now();
        assert!(acks.wait_for(1, Duration::from_secs(5)));
        let took = asked.elapsed();
        thread.join().unwrap();
        assert!(took < Duration::from_secs(1), "{took:?}");
        // An older ticket is already answered.
        assert!(acks.wait_for(1, Duration::ZERO));
        let asked = Instant::now();
        assert!(!acks.wait_for(2, Duration::from_millis(30)));
        let took = asked.elapsed();
        assert!(
            took >= Duration::from_millis(30) && took < Duration::from_millis(500),
            "{took:?}"
        );
    }
}
