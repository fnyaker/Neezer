//! A fake server's answer held back until a test lets it go: the server has
//! read the request (its answer is what it knew THEN), the client waits. How a
//! test writes « the read left first and landed last » without a clock.

use std::collections::HashMap;
use std::net::TcpStream;
use std::sync::{Mutex, OnceLock, PoisonError, mpsc};

use tokio::sync::watch;

struct Waiting {
    arrived: watch::Sender<bool>,
    release: mpsc::Receiver<()>,
}

type Gates = Mutex<HashMap<String, Waiting>>;

fn gates() -> &'static Gates {
    static GATES: OnceLock<Gates> = OnceLock::new();
    GATES.get_or_init(Gates::default)
}

/// The ONE next answer to `route` ("GET /api/x") of the server at `base`.
pub(crate) struct Held {
    arrived: watch::Receiver<bool>,
    release: mpsc::Sender<()>,
}

pub(crate) fn hold(base: &str, route: &str) -> Held {
    let port = base.rsplit(':').next().unwrap_or_default();
    let (arrived_tx, arrived) = watch::channel(false);
    let (release, release_rx) = mpsc::channel();
    gates()
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .insert(
            format!("{port} {route}"),
            Waiting {
                arrived: arrived_tx,
                release: release_rx,
            },
        );
    Held { arrived, release }
}

impl Held {
    /// The server has the request.
    pub async fn arrived(&mut self) {
        let _ = self.arrived.wait_for(|here| *here).await;
    }

    pub fn release(self) {
        let _ = self.release.send(());
    }
}

/// Called by a fake server between computing its answer and sending it.
pub(crate) fn pass(stream: &TcpStream, method: &str, route: &str) {
    let Ok(address) = stream.local_addr() else {
        return;
    };
    let waiting = gates()
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .remove(&format!("{} {method} {route}", address.port()));
    if let Some(waiting) = waiting {
        let _ = waiting.arrived.send(true);
        // A dropped `Held` lets it go too.
        let _ = waiting.release.recv();
    }
}
