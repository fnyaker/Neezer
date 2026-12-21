//! The folder orders' debounce: `actions.js#scheduleOrder` and
//! `#flushPlaylistFolderOrders`, ported.
//!
//! A reorder of the folders or of one container (« Sans dossier », a folder)
//! rewrites the tree at once and ARMS a write: [`ORDER_DELAY`] after the LAST
//! gesture on that key — `"folders"`, `"root"` or a folder's id — ONE `PUT`
//! carries the order as it then stands. Three taps on « Monter » are one
//! request, not three, and the last order wins whatever the network does.
//!
//! The timer runs on the runtime, not in the caller's future: a screen that is
//! torn down (Kotlin's scope cancelled) leaves its last order to be sent, like a
//! `setTimeout` survives the component that set it. Leaving the library calls
//! [`Core::flush_folder_orders`], which sends every armed order at once
//! (`Library.svelte#onDestroy`, the organiser's « Terminer »).
//!
//! Who hears what: a gesture that a later one on the same key replaced answers
//! `Ok` at once (its order was never sent, the later one carries it); the last
//! one answers the `PUT`'s outcome. A refusal leaves the tree as the person
//! made it — `putOrder` does not roll back either, it says « Ordre non
//! enregistré » with « Réessayer », and the next gesture sends the whole order
//! again.

use std::collections::HashMap;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use nz_api::Api;
use tokio::runtime::Handle;
use tokio::sync::oneshot;
use tokio::task::AbortHandle;

use crate::core::{Core, CoreError, Meter};

use super::{TAG_LIBRARY, Totals, traffic};

/// `FOLDER_ORDER_DELAY` in `lib/actions.js`.
pub const ORDER_DELAY: Duration = Duration::from_millis(400);

/// What an armed order sends.
#[derive(Clone)]
pub(super) enum Order {
    /// `PUT /playlist-folders/order`.
    Folders(Vec<String>),
    /// `PUT /playlist-folders/{<id>|root}/order`.
    Container(Option<String>, Vec<String>),
}

impl Order {
    /// `scheduleOrder`'s key: `"folders"`, `"root"` or the folder's id.
    fn key(&self) -> &str {
        match self {
            Order::Folders(_) => "folders",
            Order::Container(None, _) => "root",
            Order::Container(Some(folder), _) => folder,
        }
    }
}

type Answer = oneshot::Sender<Result<(), CoreError>>;

struct Armed {
    generation: u64,
    order: Order,
    api: Arc<Api>,
    meter: Arc<Meter>,
    runtime: Handle,
    timer: AbortHandle,
    answer: Answer,
}

#[derive(Default)]
struct Orders {
    next: u64,
    /// By `data_dir|key`: two cores (two accounts in the tests) never share one.
    armed: HashMap<String, Armed>,
}

static ORDERS: Mutex<Option<Orders>> = Mutex::new(None);

fn with<T>(run: impl FnOnce(&mut Orders) -> T) -> T {
    let mut guard = ORDERS.lock().unwrap_or_else(PoisonError::into_inner);
    run(guard.get_or_insert_with(Orders::default))
}

fn owner(core: &Core) -> String {
    core.config().data_dir.display().to_string()
}

/// Arms `order` (replacing the armed one of the same key, whose caller hears
/// `Ok`), and waits for what the `PUT` answers — or for a later gesture to
/// take over.
pub(super) async fn schedule(core: &Core, api: Arc<Api>, order: Order) -> Result<(), CoreError> {
    let slot = format!("{}|{}", owner(core), order.key());
    let runtime = Handle::current();
    let (answer, heard) = oneshot::channel();
    let replaced = with(|orders| {
        orders.next += 1;
        let generation = orders.next;
        let timer = {
            let slot = slot.clone();
            runtime
                .spawn(async move {
                    tokio::time::sleep(ORDER_DELAY).await;
                    fire(&slot, Some(generation)).await;
                })
                .abort_handle()
        };
        orders.armed.insert(
            slot.clone(),
            Armed {
                generation,
                order,
                api,
                meter: core.shared_meter(),
                runtime: runtime.clone(),
                timer,
                answer,
            },
        )
    });
    if let Some(replaced) = replaced {
        replaced.timer.abort();
        let _ = replaced.answer.send(Ok(()));
    }
    // A dropped sender is a flush or a timer whose task the runtime dropped
    // (shutdown): nothing to say, the order is the server's or the next one's.
    heard.await.unwrap_or(Ok(()))
}

/// The timer of `slot` ran out (or a flush took it, `generation` `None`):
/// sends the armed order, if it is still the one this timer was for.
async fn fire(slot: &str, generation: Option<u64>) {
    let armed = with(|orders| {
        let current = orders.armed.get(slot)?;
        if generation.is_some_and(|generation| generation != current.generation) {
            return None;
        }
        orders.armed.remove(slot)
    });
    let Some(armed) = armed else {
        return;
    };
    let answer = send(&armed).await;
    let _ = armed.answer.send(answer);
}

async fn send(armed: &Armed) -> Result<(), CoreError> {
    let before = traffic(&armed.api);
    let answer = match &armed.order {
        Order::Folders(ids) => armed.api.reorder_playlist_folders(ids).await,
        Order::Container(folder, ids) => {
            armed
                .api
                .reorder_playlist_container(folder.as_deref(), ids)
                .await
        }
    };
    book(&armed.meter, &armed.api, before);
    answer.map_err(CoreError::from)
}

/// The same booking as `note_traffic`, from a task that holds no `Core`.
fn book(meter: &Meter, api: &Api, before: Totals) {
    let after = traffic(api);
    let requests = after.requests.saturating_sub(before.requests);
    if requests == 0 {
        return;
    }
    meter.record(
        TAG_LIBRARY,
        after.bytes_in.saturating_sub(before.bytes_in),
        after.bytes_out.saturating_sub(before.bytes_out),
    );
    for _ in 1..requests {
        meter.record(TAG_LIBRARY, 0, 0);
    }
}

impl Core {
    /// `flushPlaylistFolderOrders()`: every order this core armed leaves NOW,
    /// one `PUT` per key, without waiting for its timer. The person is leaving
    /// the library (or closing the organiser).
    ///
    /// Never blocks: callable from Kotlin's main thread, the requests run on
    /// the runtime each order was armed on, and each gesture's caller still
    /// hears its outcome.
    pub fn flush_folder_orders(&self) {
        let prefix = format!("{}|", owner(self));
        let slots: Vec<(String, Handle)> = with(|orders| {
            orders
                .armed
                .iter()
                .filter(|(slot, _)| slot.starts_with(&prefix))
                .map(|(slot, armed)| {
                    armed.timer.abort();
                    (slot.clone(), armed.runtime.clone())
                })
                .collect()
        });
        for (slot, runtime) in slots {
            runtime.spawn(async move { fire(&slot, None).await });
        }
    }
}
