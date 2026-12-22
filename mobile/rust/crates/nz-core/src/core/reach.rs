//! Whether the SERVER answers again, when the phone's own link never dropped
//! (`lib/net.js#probeOnce`).
//!
//! `nz-api` calls the server unreachable at the first dead connection, and from
//! then on a cacheable read with a copy on disk is that copy, with no request:
//! nothing would ever notice that the server came back, since Android's network
//! callback only knows about the radio.
//!
//! The SPA asks `GET /me` on a timer. Here it is asked when a screen wants
//! something, at most once per [`AGAIN`]: nothing wakes the radio of a phone in
//! a pocket, and the person's next gesture is live again.

use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use nz_api::{Api, Lane};

/// `lib/net.js`'s first delay.
const AGAIN: Duration = Duration::from_secs(2);

/// Asks an unreachable server whether it is back, beside the caller's own read.
/// Any answer at all, a `401` included, tells `nz-api` that it is.
pub(super) fn ask_again(api: &Arc<Api>, last: &Mutex<Option<Instant>>) {
    if api.is_online() {
        return;
    }
    let Ok(runtime) = tokio::runtime::Handle::try_current() else {
        return;
    };
    {
        let mut last = last.lock().unwrap_or_else(|err| err.into_inner());
        if last.is_some_and(|at| at.elapsed() < AGAIN) {
            return;
        }
        *last = Some(Instant::now());
    }
    let api = Arc::clone(api);
    runtime.spawn(async move {
        let _ = api.bytes(Lane::User, "/me").await;
    });
}

#[cfg(test)]
mod tests {
    use crate::core::testing::{Bench, TempDir};
    use std::time::Duration;

    /// The server went away and came back while the Wi-Fi stayed up: the next
    /// screens served from the disk notice it. Before, they were served from the
    /// disk for as long as nothing uncached was asked.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_server_that_came_back_is_noticed_by_the_next_screen() {
        let bench = Bench::start(true);
        let dir = TempDir::new("reach");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("server");
        core.login("bench", "Bench1").await.expect("login");
        let api = core.api().expect("a client");
        api.my_playlists().await.expect("kept on the disk");
        // What one dead connection leaves behind.
        api.set_online(false);
        let mut online = api.online();
        online.borrow_and_update();

        let again = core.api().expect("a client");
        again.my_playlists().await.expect("the copy, at once");
        tokio::time::timeout(Duration::from_secs(10), online.changed())
            .await
            .expect("nobody asked the server again")
            .expect("the client");
        assert!(api.is_online());
    }
}
