//! What a background transfer on the LAN owes the person (rule 1), on both ends
//! of a connection.
//!
//! [`Gates`] decides who STARTS: a `Bulk` transfer already admitted kept the
//! radio while a screen opened, and kept the one `Bulk` lane for as long as its
//! peer said nothing (the connection's idle timeout, 30 s), so no other download
//! of the device could go. A [`Turn`] gives both back: between two chunks it
//! waits out a `User` or a `Prefetch` request, and a silent peer loses the lane.

use std::future::Future;
use std::pin::pin;
use std::time::Duration;

use nz_api::lanes::{Gates, Lane, LaneGuard};

/// How long a peer may say nothing before the lane goes to somebody else. The
/// largest answer that is not a file (a 480 KB inventory) is well under a second.
pub(crate) const SILENT: Duration = Duration::from_secs(2);

/// The longest one chunk waits for the person. A third of the connection's idle
/// timeout: a transfer that sends nothing at all would lose its connection.
const STEP_ASIDE: Duration = Duration::from_secs(10);

/// The one `Bulk` lane, as a transfer holds it.
pub(crate) struct Turn<'a> {
    gates: &'a Gates,
    lane: Option<LaneGuard<'a>>,
}

impl<'a> Turn<'a> {
    pub(crate) async fn take(gates: &'a Gates) -> Turn<'a> {
        let lane = Some(gates.acquire(Lane::Bulk).await);
        Turn { gates, lane }
    }

    /// Before a chunk: the lane again if a silence lost it, then the person first.
    pub(crate) async fn next(&mut self) {
        let turn = async {
            if self.lane.is_none() {
                self.lane = Some(self.gates.acquire(Lane::Bulk).await);
            }
            quiet(self.gates).await;
        };
        let _ = tokio::time::timeout(STEP_ASIDE, turn).await;
    }

    /// Waits for the peer, the lane given back once it is [`SILENT`]. The question
    /// itself goes on: a peer that was only slow is still heard.
    pub(crate) async fn hear<T>(&mut self, answer: impl Future<Output = T>) -> T {
        let mut answer = pin!(answer);
        match tokio::time::timeout(SILENT, &mut answer).await {
            Ok(heard) => heard,
            Err(_) => {
                self.lane = None;
                answer.await
            }
        }
    }
}

/// Returns between two chunks once nothing the person waits for is on the link,
/// or after [`STEP_ASIDE`].
pub(crate) async fn step_aside(gates: &Gates) {
    let _ = tokio::time::timeout(STEP_ASIDE, quiet(gates)).await;
}

/// The `Prefetch` lane is free exactly when no `User` and no `Prefetch` request
/// is in flight: asked for, and given back at once.
async fn quiet(gates: &Gates) {
    drop(gates.acquire(Lane::Prefetch).await);
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::time::Instant;

    /// Both of the person's lanes hold the next chunk back, and only them.
    #[tokio::test(start_paused = true)]
    async fn a_chunk_waits_for_the_person_then_goes() {
        let gates = Gates::new();
        let mut turn = Turn::take(&gates).await;
        let free = Instant::now();
        turn.next().await;
        assert_eq!(free.elapsed(), Duration::ZERO, "nobody waits: no pause");
        for lane in [Lane::User, Lane::Prefetch] {
            let person = gates.acquire(lane).await;
            assert!(
                tokio::time::timeout(Duration::from_secs(5), turn.next())
                    .await
                    .is_err(),
                "a chunk left beside a {lane:?} request"
            );
            drop(person);
            turn.next().await;
        }
    }

    /// However long the person takes, the connection never idles to its end.
    #[tokio::test(start_paused = true)]
    async fn a_long_wait_still_lets_a_chunk_through() {
        let gates = Gates::new();
        let mut turn = Turn::take(&gates).await;
        let _person = gates.acquire(Lane::User).await;
        let asked = Instant::now();
        turn.next().await;
        assert!(asked.elapsed() < crate::transport::IDLE_TIMEOUT / 2);
    }

    /// A peer that says nothing leaves the lane to another download; heard again,
    /// the transfer takes its turn back.
    #[tokio::test(start_paused = true)]
    async fn a_silent_peer_gives_the_lane_back() {
        let gates = Gates::new();
        let mut turn = Turn::take(&gates).await;
        let (peer, answer) = tokio::sync::oneshot::channel();
        let other = async {
            drop(gates.acquire(Lane::Bulk).await);
            let _ = peer.send(7);
        };
        let (heard, ()) = tokio::join!(turn.hear(answer), other);
        assert_eq!(heard, Ok(7));
        assert!(turn.lane.is_none());
        turn.next().await;
        assert!(turn.lane.is_some());
    }
}
