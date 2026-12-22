//! Whose queue rests on this computer (the phone's `nz-core/core/account.rs`,
//! the web's `lib/account.js`).
//!
//! A session that expired keeps it for the same account; « Déconnexion » or
//! another account signing in purges it, with every choice kept under one key
//! for the whole device. A session cookie is the person's whose data rests
//! here: what is saved comes back at launch with it, and waits without it.

use nz_model::Me;
use tracing::warn;

use crate::state::AppState;
use crate::widgets::{flow, speed};

/// The account the saved queue belongs to: its server, then its id.
const RESTING_KEY: &str = "account.last";

/// `account.js#SHARED_PERSONAL`, and what the web scopes by account.
const PERSONAL: &[&str] = &[
    flow::LEVEL_KEY,
    flow::ENERGY_KEY,
    flow::STYLES_KEY,
    flow::SESSION_KEY,
    speed::SPEEDS_KEY,
    crate::wiring::party_guest::NAME_KEY,
    "search.recent",
];

impl AppState {
    fn resting(&self) -> Option<String> {
        self.cache.as_ref()?.kv().get(RESTING_KEY)
    }

    /// The cookie of whoever used this computer last is still here.
    pub(crate) fn restore_kept_queue(&mut self) {
        if self.api.as_ref().is_some_and(|api| api.has_session()) {
            self.keeps_queue = true;
            self.restore_queue();
        }
    }

    /// `me` is signed in. `found`: by the cookie this launch found, whose
    /// person owns a queue an older build saved with no name on it.
    pub(crate) fn account_enters(&mut self, me: &Me, found: bool) {
        if me.remote.is_some() {
            // A loan borrows a friend's session: the person's queue waits.
            self.account_leaves(false);
            return;
        }
        let account = format!("{} {}", self.server, me.user.id.as_str());
        match self.resting() {
            Some(resting) if resting == account => {
                if !self.keeps_queue {
                    self.keeps_queue = true;
                    self.restore_queue();
                }
                return;
            }
            None if found => {}
            _ => self.account_leaves(true),
        }
        self.keeps_queue = true;
        if let Some(cache) = &self.cache
            && let Err(error) = cache.kv().set(RESTING_KEY, &account)
        {
            warn!(%error, "le compte de la file n'a pas pu être enregistré");
        }
    }

    /// The person's queue leaves the memory, and the disk too when they leave
    /// (`purge`); an expired session keeps it as it is now.
    pub(crate) fn account_leaves(&mut self, purge: bool) {
        self.sync_playhead_from_engine();
        {
            // A save already on its way lands before this, or never.
            let mut saves = self.queue_saves.lock().unwrap_or_else(|e| e.into_inner());
            *saves += 1;
            if let Some(cache) = &self.cache {
                let written = if purge {
                    for key in PERSONAL.iter().chain([&RESTING_KEY]) {
                        let _ = cache.kv().delete(key);
                    }
                    cache.queue().clear().map(|_| ())
                } else if self.keeps_queue && !self.player.is_empty() {
                    cache.queue().save(&self.queue_record()).map(|_| ())
                } else {
                    Ok(())
                };
                if let Err(error) = written {
                    warn!(%error, purge, "la file du compte n'a pas pu être rangée");
                }
            }
        }
        self.keeps_queue = false;
        self.dislikes.forget_account();
        self.empty_player();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::state::AppConfig;
    use nz_cache::{Cache, QueueSnapshot};
    use nz_player::Entry;

    struct Desk {
        dir: std::path::PathBuf,
        runtime: tokio::runtime::Runtime,
    }

    const SERVER: &str = "http://127.0.0.1:1";

    impl Desk {
        /// A computer an older build used: a queue, choices, nobody's name.
        fn new(tag: &str) -> Desk {
            let dir = std::env::temp_dir().join(format!("nz-account-{}-{tag}", std::process::id()));
            let _ = std::fs::remove_dir_all(&dir);
            let desk = Desk {
                dir,
                runtime: tokio::runtime::Builder::new_multi_thread()
                    .worker_threads(1)
                    .max_blocking_threads(1)
                    .enable_all()
                    .build()
                    .expect("runtime"),
            };
            let cache = desk.cache();
            let entries = (0..3)
                .map(|n| Entry {
                    id: format!("track-{n}"),
                    duration: 100,
                    ..Entry::default()
                })
                .collect();
            cache
                .queue()
                .save(&QueueSnapshot::new(1, 42_500, None, entries))
                .expect("saved");
            for key in PERSONAL {
                cache.kv().set(key, &1).expect("chosen");
            }
            desk
        }

        fn cache(&self) -> Cache {
            Cache::open_with_cache_dir(self.dir.join("data"), self.dir.join("cache"))
                .expect("cache")
        }

        fn cookie(&self) {
            nz_api::SessionJar::at(self.dir.join("session.json")).seed(SERVER, "session=x");
        }

        fn launch(&self) -> AppState {
            let (events, _) = crate::state::event_channel();
            AppState::new(
                AppConfig {
                    server: Some(SERVER.to_owned()),
                    ..AppConfig::for_test(&self.dir)
                },
                self.runtime.handle().clone(),
                events,
                None,
            )
        }

        fn saved(&self) -> usize {
            self.cache()
                .queue()
                .load::<Entry>()
                .expect("readable")
                .map_or(0, |saved| saved.entries.len())
        }

        fn choices(&self) -> usize {
            let cache = self.cache();
            PERSONAL
                .iter()
                .filter(|key| cache.kv().get::<u32>(key).is_some())
                .count()
        }
    }

    impl Drop for Desk {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.dir);
        }
    }

    fn person(id: &str) -> Me {
        serde_json::from_value(serde_json::json!({
            "user": {"id": id, "name": id, "admin": false}
        }))
        .expect("a person")
    }

    /// Old code: the second account signed in over the first one's queue.
    #[test]
    fn the_queue_of_a_session_that_expired_is_the_same_accounts_only() {
        let desk = Desk::new("expired");
        desk.cookie();
        let mut state = desk.launch();
        assert_eq!(state.player.len(), 3, "the cookie's own, before any answer");
        state.account_enters(&person("a"), true);
        assert_eq!(state.player.len(), 3, "an older build's queue is theirs");

        state.account_leaves(false);
        assert!(state.player.is_empty(), "expired: nobody sees it");
        assert_eq!((desk.saved(), desk.choices()), (3, PERSONAL.len()));
        state.account_enters(&person("a"), false);
        assert_eq!(state.player.len(), 3, "given back");
        assert_eq!(state.player.current_time(), 42.5);

        state.account_leaves(false);
        state.account_enters(&person("b"), false);
        assert!(state.player.is_empty(), "never the other's");
        assert_eq!((desk.saved(), desk.choices()), (0, 0), "purged");
    }

    /// Old code: launched with nobody signed in, the queue was in the player
    /// already.
    #[test]
    fn without_a_cookie_nobody_gets_the_saved_queue() {
        let desk = Desk::new("cookieless");
        let mut state = desk.launch();
        assert!(state.player.is_empty());
        assert_eq!(desk.saved(), 3, "it waits");
        state.account_enters(&person("b"), false);
        assert!(state.player.is_empty());
        assert_eq!(desk.saved(), 0, "nobody's name on it: not the newcomer's");
    }

    /// Old code: a save already handed to a thread put the queue back on the
    /// disk after the sign-out had cleared it.
    #[test]
    fn a_save_on_its_way_never_outlives_the_sign_out() {
        let desk = Desk::new("race");
        desk.cookie();
        let mut state = desk.launch();
        // The one thread that writes is busy until the sign-out is over.
        let (release, busy) = std::sync::mpsc::channel::<()>();
        desk.runtime.spawn_blocking(move || busy.recv());
        state.persist();
        state.account_leaves(true);
        drop(release);
        desk.runtime
            .block_on(state.last_save.take().expect("a save was under way"))
            .expect("the save ended");
        assert_eq!(desk.saved(), 0);
    }
}
