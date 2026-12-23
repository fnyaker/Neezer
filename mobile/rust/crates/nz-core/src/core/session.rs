//! The session: login, restore, logout, and the event the shell listens to.
//! Owned by **MB2**.
//!
//! The contract is `lib/api.js`'s and the desktop's (`docs/agents/desktop.md`,
//! *Auth*): `POST /api/login` sets a signed cookie that lives in
//! `filesDir/neezer/session.json` (app-private, one entry per origin),
//! `GET /api/me` restores it after a restart, and a `401` means the session
//! ended — the cookie is dropped and the shell is told, once, through
//! [`SessionSink`]. Nothing here logs a password or a cookie.
//!
//! Three decisions:
//!
//! - **A wrong password is not an expired session.** `login`'s `401` is the
//!   credentials being refused (`Invalid`, shown on the form), while a `401` on
//!   a call made with a session this launch already established is the session
//!   being gone (`Session` + `SessionEnded`, the shell goes back to the login
//!   screen). Reading them the same way is how a person is told "session
//!   expirée" right after mistyping their password.
//! - **A launch never claims a session it never had.** `restore()` on a cookie
//!   the server no longer knows answers `None` (nobody to restore, the setup
//!   screen shows the login) instead of a scary sentence.
//! - **Logout always succeeds locally.** Offline, the server cannot be told, so
//!   the stored cookie is deleted: the next launch must not sign the person back
//!   in (rule 2's "a button that seems to do nothing is a bug", read the other
//!   way). Online or not, the jar and the client end with the session
//!   (`end_client`): an answer still flying carries the cookie again.

use std::sync::Arc;

use nz_api::Lane;
use nz_model::Me;

use super::account::Left;
use super::{Core, CoreError, KEY_ME, KEY_VERSION, Origin, SessionEvent, TAG_SESSION};

/// The person kept on the device, with the server that vouched for them.
#[derive(serde::Serialize, serde::Deserialize)]
struct RememberedMe {
    origin: String,
    me: Me,
}

impl Core {
    /// `POST /api/login` — the session cookie is set and the answer is
    /// `/api/me`'s own body, so no second request is needed to know who this is.
    pub async fn login(&self, username: &str, password: &str) -> Result<Me, CoreError> {
        let api = self.api()?;
        let sent = credentials_len(username, password);
        let answer = api.login(username, password).await;
        self.meter().record(TAG_SESSION, 0, sent);
        match answer {
            Ok(me) => {
                self.set_me(Some(me.clone()));
                Ok(me)
            }
            // The server refused the credentials: a form error, never
            // "session expirée" (see the module note).
            Err(nz_api::ApiError::Unauthorized) => Err(CoreError::Invalid {
                detail: "Nom d'utilisateur ou mot de passe refusé".to_owned(),
            }),
            Err(error) => Err(self.classify(error)),
        }
    }

    /// A session cookie is held for the configured server: the jar only, no
    /// socket, true even offline. M1's start route reads it before the first
    /// frame, so a launch never waits on `GET /api/me` to paint.
    pub fn has_session(&self) -> bool {
        self.api_snapshot().is_some_and(|api| api.has_session())
    }

    /// `GET /api/me` with the stored cookie. `None` means "nobody to restore":
    /// no server configured, no cookie, or a link that is down — in each case
    /// without inventing a person and without opening a socket.
    pub async fn restore(&self) -> Result<Option<Me>, CoreError> {
        if self.server().is_none() {
            return Ok(None);
        }
        // Before the offline exit: this is also the runtime they start on when
        // Kotlin's main thread says the link is back or the app is shown.
        self.follow_pending_hearts();
        // Offline: one look at the jar, zero sockets. MB4's first screen decides
        // what to show; the SPA does the same (its `user` store is in memory).
        if !self.is_online() {
            return Ok(None);
        }
        let api = self.api()?;
        if !api.has_session() {
            // Another request heard the `401` and dropped the cookie.
            if self.me().is_some() {
                self.end_client();
            }
            self.set_me(None);
            return Ok(None);
        }
        // A person read back from the device at launch is not a session THIS
        // launch established: a dead cookie then is "nobody", not an ending.
        let had_person = self.me_confirmed.load(std::sync::atomic::Ordering::SeqCst);
        let asked_for = (self.jar(), self.origin());
        let answer = api.bytes(Lane::User, "/me").await;
        if !Arc::ptr_eq(&asked_for.0, &self.jar()) || asked_for.1 != self.origin() {
            // Signed out meanwhile (or another server): this answer names nobody.
            return Ok(self.me());
        }
        match answer {
            Ok(body) => {
                self.meter().record(TAG_SESSION, body.len() as u64, 0);
                let me: Me =
                    nz_model::decode::from_slice(&body).map_err(|error| CoreError::Internal {
                        detail: format!("profil illisible : {error}"),
                    })?;
                api.set_owner(Some(me.user.id.as_str().to_owned()));
                self.adopt_positions(me.user.id.as_str());
                self.claim_unnamed(&me);
                self.set_me(Some(me.clone()));
                Ok(Some(me))
            }
            // A cookie the server no longer knows: nz-api already cleared it
            // (`classify`'s 401). On a launch that is "nobody to restore"; with
            // a person this core already had, it is the session ending.
            Err(nz_api::ApiError::Unauthorized) if !had_person => {
                self.meter().record(TAG_SESSION, 0, 0);
                // Quietly: nobody was signed in on this launch as far as the
                // server is concerned, so the shell hears nothing.
                self.forget_me(false);
                Ok(None)
            }
            Err(error) => {
                self.meter().record(TAG_SESSION, 0, 0);
                Err(self.classify(error))
            }
        }
    }

    /// `POST /api/logout`, then the cookie is gone whatever the link did.
    pub async fn logout(&self) -> Result<(), CoreError> {
        // The music stops at the press, not after three requests.
        self.account_leaves(Left::SignedOut);
        // The LAN identity is this session's: revoked and wiped while the session
        // can still say so (lan-nodes.md, *Logout*).
        crate::lan::end_session(self).await;
        // The party's guests too are told while the session can.
        crate::party::end_session(self).await;
        // The next account's hearts are not this one's.
        self.forget_liked();
        self.purge_pending_hearts();
        let had_session = self
            .api_snapshot()
            .map(|api| api.has_session())
            .unwrap_or(false);
        if self.is_online()
            && let Ok(api) = self.api()
        {
            match api.logout().await {
                Ok(()) => {
                    self.meter().record(TAG_SESSION, 0, 0);
                }
                // A dead link is not a reason to keep the person signed in on
                // this device: fall through to the local clear below.
                Err(error) => {
                    self.meter().record(TAG_SESSION, 0, 0);
                    if !matches!(error, nz_api::ApiError::Offline) {
                        tracing::debug!(%error, "logout: the server could not be told");
                    }
                }
            }
        }
        self.end_client();
        self.set_me(None);
        if had_session {
            tracing::info!("logged out");
        }
        Ok(())
    }

    /// The current client, when there is one, without the offline gate: logout
    /// and restore ask the jar even on a dead link, and the downloads worker is
    /// pointed at it with no link at all (it reads the disk, and resumes by
    /// itself when `set_network` brings the client back online).
    pub(crate) fn api_snapshot(&self) -> Option<Arc<nz_api::Api>> {
        self.api
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    /// Stores the person and tells the shell, only when it really changed:
    /// every `/me` answers the same body, and a push per request would be the
    /// old app's tick again.
    ///
    /// `pub(crate)` for MB5b's redeemed invitation: the server answers the new
    /// account's own `user` (no `/me` to ask), so the invite flow adopts that
    /// session here instead of paying a second request. One line, named in the
    /// lot's section of `docs/agents/mobile.md`.
    ///
    /// The person is also KEPT on the device (`session.me`, with the origin),
    /// so a launch with no link still knows whose downloads are on it; a
    /// `None` forgets that copy. A person read back at launch counts as a
    /// change the first time the server confirms them, so the shell hears the
    /// same `Me` a launch always produced.
    pub(crate) fn set_me(&self, me: Option<Me>) {
        use std::sync::atomic::Ordering;
        // A loan ended on this device alone (`Loan::end_locally`) still names
        // the friend: not somebody signing in.
        let loan_over = me.as_ref().is_some_and(|next| {
            self.me().is_some_and(|now| {
                now.remote.is_some() && next.remote.is_none() && now.user.id == next.user.id
            })
        });
        match me.as_ref() {
            Some(_) if loan_over => {}
            Some(next) => self.account_enters(next),
            None => self.account_leaves(Left::Expired),
        }
        let was_confirmed = self.me_confirmed.swap(me.is_some(), Ordering::SeqCst);
        let changed = {
            let mut slot = self.me.write().unwrap_or_else(|err| err.into_inner());
            let same_person = slot.as_ref().map(|current| current.user.id.clone())
                == me.as_ref().map(|next| next.user.id.clone())
                && slot.as_ref().map(|current| current.user.name.as_str())
                    == me.as_ref().map(|next| next.user.name.as_str())
                && slot.is_some() == me.is_some();
            let differs = slot.as_ref() != me.as_ref();
            *slot = me.clone();
            (
                !same_person || (me.is_some() && !was_confirmed),
                differs || !was_confirmed,
            )
        };
        let (announce, store) = changed;
        if let Some(me) = me.as_ref() {
            self.claim_liked(me.user.id.as_str());
        }
        self.positions_owner_is(me.as_ref().map(|me| me.user.id.as_str()));
        // The client keys its copies (and the downloads worker its queue) by
        // the person: a logout must not leave the last one's id on it.
        if let Some(api) = self.api_snapshot() {
            api.set_owner(me.as_ref().map(|me| me.user.id.as_str().to_owned()));
        }
        if store {
            self.remember_me(me.as_ref());
        }
        if !loan_over && let Some(account) = self.account() {
            self.account_entered(&account);
        }
        if announce {
            // Theirs are asked for again; nobody's when they signed out.
            self.follow_pending_hearts();
            self.emit(SessionEvent::Me(me));
        }
    }

    /// Forget the person, in memory and on the device; `announce` tells the
    /// shell (a new server does, a dead cookie at launch does not).
    pub(crate) fn forget_me(&self, announce: bool) {
        self.account_leaves(if announce {
            Left::SignedOut
        } else {
            Left::Expired
        });
        // Another server, or a launch whose cookie died: nobody's hearts are
        // known any more (MOBILERS02-01).
        self.forget_liked();
        self.positions_owner_is(None);
        self.me_confirmed
            .store(false, std::sync::atomic::Ordering::SeqCst);
        *self.me.write().unwrap_or_else(|err| err.into_inner()) = None;
        self.follow_pending_hearts();
        if let Some(api) = self.api_snapshot() {
            api.set_owner(None);
        }
        self.remember_me(None);
        if announce {
            self.emit(SessionEvent::Me(None));
        }
    }

    /// Keep (or drop) the person on the device, for the next launch.
    fn remember_me(&self, me: Option<&Me>) {
        let saved = match (me, self.origin()) {
            (Some(me), Some(origin)) => self.cache().kv().set(
                KEY_ME,
                &RememberedMe {
                    origin: origin.as_str().to_owned(),
                    me: me.clone(),
                },
            ),
            _ => self.cache().kv().delete(KEY_ME).map(|_| ()),
        };
        if let Err(error) = saved {
            tracing::warn!(%error, "the signed-in person could not be kept on the device");
        }
    }

    /// The upgrade to the saved queue's owner (`account.rs`).
    pub(super) fn claim_kept(&self) {
        if let Some(kept) = self.cache().kv().get::<RememberedMe>(KEY_ME) {
            self.claim_unnamed_at_launch(&kept.origin, &kept.me);
        }
    }

    /// The person kept by the last launch, when it is still this origin's and
    /// the session cookie is still in the jar: what `Core::new` restores with
    /// no network at all.
    pub(super) fn remembered_me(&self, origin: &Origin, api: &nz_api::Api) -> Option<Me> {
        if !api.has_session() {
            return None;
        }
        let kept = self.cache().kv().get::<RememberedMe>(KEY_ME)?;
        (kept.origin == origin.as_str()).then_some(kept.me)
    }

    /// Reads a failure the way the shell must see it, and fires the one event a
    /// dead session owes: `SessionEnded`, so the app goes back to the login
    /// screen instead of failing every screen one by one.
    fn classify(&self, error: nz_api::ApiError) -> CoreError {
        let error = CoreError::from(error);
        if error == CoreError::Session {
            // The shell draws from the first event it hears.
            self.account_leaves(Left::Expired);
            self.emit(SessionEvent::Ended(error.clone()));
            // Another read's late `401` would drop the next session's cookie.
            self.end_client();
            self.set_me(None);
        }
        error
    }

    /// The session is over: its client and its jar are retired and the next
    /// session starts on new ones, or an answer still on its way signed the
    /// person back in, over whoever came next.
    fn end_client(&self) {
        if let Some(api) = self.api_snapshot() {
            api.retire_session();
        }
        let jar = Arc::new(nz_api::SessionJar::at(self.data_path("session.json")));
        if let Some(origin) = self.origin()
            && let Ok(api) = self.build_api_with(&origin, jar.clone())
        {
            *self.api.write().unwrap_or_else(|err| err.into_inner()) = Some(api);
        }
        self.set_jar(jar);
    }

    /// The version the server reported at the last `set_server`, shown in Aide.
    pub fn server_version(&self) -> String {
        self.cache()
            .kv()
            .get::<String>(KEY_VERSION)
            .unwrap_or_default()
    }
}

/// The length of the JSON body `POST /api/login` sends, in bytes — the request
/// size the counter attributes to the session tag. The body itself is built and
/// sent by `nz-api`; this never leaves this process and is never logged.
fn credentials_len(username: &str, password: &str) -> u64 {
    #[derive(serde::Serialize)]
    struct Credentials<'a> {
        username: &'a str,
        password: &'a str,
    }
    serde_json::to_vec(&Credentials { username, password })
        .map(|body| body.len() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::testing::{Bench, TempDir, sink::Recorder};

    /// Login, then the person is the answer, once: the shell hears one `Me`.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn login_sets_the_session_and_tells_the_shell_once() {
        let bench = Bench::start(false);
        let dir = TempDir::new("login");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("set_server");
        let (recorder, events) = Recorder::new();
        core.subscribe_session(Arc::new(recorder));

        let me = core.login("bench", "Bench1").await.expect("login");
        assert_eq!(me.user.name, "bench");
        assert!(me.user.admin, "the bench account is an admin");
        match recv(&events).expect("one Me event") {
            SessionEvent::Me(Some(seen)) => assert_eq!(seen.user.id, me.user.id),
            other => panic!("expected Me(Some), got {other:?}"),
        }
        assert_eq!(core.me().map(|me| me.user.name), Some("bench".to_owned()));

        // The counters: two session requests (the probe and the login), and the
        // login's body counted on the way out.
        let stats = core.stats();
        let session = stats
            .iter()
            .find(|s| s.tag == TAG_SESSION)
            .expect("session row");
        assert_eq!(session.requests, 2, "{stats:?}");
        assert_eq!(
            session.bytes_in,
            bench.version_body_len(),
            "the version probe's own bytes"
        );
        assert_eq!(session.bytes_out, credentials_len("bench", "Bench1"));
    }

    /// The session survives a new core on the same directories: that is what
    /// "restore" means (rule 7 for the device's own data).
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn restore_uses_the_saved_cookie_and_origin() {
        let bench = Bench::start(false);
        let dir = TempDir::new("restore");
        {
            let core = dir.core("test");
            core.set_server(&bench.base()).await.expect("set_server");
            core.login("bench", "Bench1").await.expect("login");
        }
        let again = dir.core("test");
        assert_eq!(
            again.server().map(|server| server.origin.as_str()),
            Some(bench.base()),
            "the origin is remembered before anything is asked"
        );
        let me = again.restore().await.expect("restore").expect("somebody");
        assert_eq!(me.user.name, "bench");
        assert!(
            again
                .stats()
                .iter()
                .any(|s| s.tag == TAG_SESSION && s.requests > 0)
        );
    }

    /// M1: the start route reads the jar, never the network.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn has_session_reads_the_jar_without_a_socket() {
        let bench = Bench::start(false);
        let dir = TempDir::new("has-session");
        {
            let core = dir.core("test");
            assert!(!core.has_session(), "no server, no session");
            core.set_server(&bench.base()).await.expect("set_server");
            assert!(!core.has_session(), "a server without a login");
            core.login("bench", "Bench1").await.expect("login");
            assert!(core.has_session());
        }
        let again = dir.core("test");
        again.set_network(crate::core::NetworkState::None);
        assert!(again.has_session(), "the saved cookie, read offline");
        assert!(
            again.stats().iter().all(|s| s.requests == 0),
            "has_session opened no socket: {:?}",
            again.stats()
        );
    }

    /// A wrong password is a form error, never "session expirée", and it fires
    /// no `SessionEnded`.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_refused_password_is_not_an_ended_session() {
        let bench = Bench::start(false);
        let dir = TempDir::new("bad-password");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("set_server");
        let (recorder, events) = Recorder::new();
        core.subscribe_session(Arc::new(recorder));

        let error = core.login("bench", "wrong").await.expect_err("refused");
        assert!(matches!(error, CoreError::Invalid { .. }), "{error:?}");
        assert!(events.try_recv().is_err(), "no event for a form error");
    }

    /// Logout clears the cookie, online or not: the next restore finds nobody.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn logout_clears_the_jar_even_offline() {
        // A real logout stops the process's one LAN node: not another test's.
        let _one = crate::lan::tests::only_one();
        let bench = Bench::start(false);
        let dir = TempDir::new("logout");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("set_server");
        core.login("bench", "Bench1").await.expect("login");
        assert!(core.api().unwrap().has_session());

        core.logout().await.expect("logout");
        assert!(!core.api().unwrap().has_session(), "the cookie is gone");
        assert!(core.me().is_none());
        assert!(core.restore().await.expect("restore").is_none());

        // And a restart does not sign the person back in.
        let again = dir.core("test");
        assert!(again.restore().await.expect("restore").is_none());

        // The same, with the link down: the LOCAL cookie must still go.
        core.set_network(crate::core::NetworkState::None);
        core.login("bench", "Bench1")
            .await
            .expect_err("login is offline");
        core.set_network(crate::core::NetworkState::Wifi { metered: false });
        core.login("bench", "Bench1").await.expect("login again");
        core.set_network(crate::core::NetworkState::None);
        core.logout().await.expect("offline logout");
        assert!(
            !core.api_snapshot().expect("a client").has_session(),
            "an offline logout still forgets the cookie"
        );
        let restored = {
            core.set_network(crate::core::NetworkState::Wifi { metered: false });
            core.restore().await.expect("restore")
        };
        assert!(restored.is_none(), "offline logout signed nobody back in");
    }

    /// The server signs its cookie on EVERY answer: one still on its way when the
    /// person signed out put their session back in the jar and in the file, over
    /// the next person's, and filed their accounts under that person's name.
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn an_answer_still_flying_never_undoes_a_logout() {
        // A real logout stops the process's one LAN node: not another test's.
        let _one = crate::lan::tests::only_one();
        let bench = Bench::fake();
        let dir = TempDir::new("late-answer");
        let core = Arc::new(dir.core("test"));
        core.set_server(&bench.base()).await.expect("set_server");
        core.login("bench", "Bench1").await.expect("login");
        let ada = core.me().expect("ada").user.id;
        let mut held = crate::core::gate::hold(&bench.base(), "GET /api/me/accounts");
        let flying = tokio::spawn({
            let core = Arc::clone(&core);
            async move { core.settings_accounts().await }
        });
        held.arrived().await;
        let mut restoring = crate::core::gate::hold(&bench.base(), "GET /api/me");
        let restored = tokio::spawn({
            let core = Arc::clone(&core);
            async move { core.restore().await }
        });
        restoring.arrived().await;

        core.logout().await.expect("logout");
        core.login("other", "Bench1").await.expect("another person");
        let bob = core.me().expect("bob").user.id;
        assert_ne!(ada, bob);
        held.release();
        restoring.release();
        let late = flying.await.expect("the read ends");
        let who = restored.await.expect("the restore ends").expect("no error");

        assert_eq!(who.map(|me| me.user.id), Some(bob.clone()));
        assert_eq!(core.me().map(|me| me.user.id), Some(bob.clone()));
        assert!(late.is_err(), "ada's accounts are not bob's: {late:?}");
        assert!(core.cached_settings_accounts().is_none());
        // What the server hears from now on, and after a restart.
        let again = dir.core("test");
        let me = again.restore().await.expect("restore").expect("bob");
        assert_eq!(me.user.id, bob);

        // Nobody comes next: nobody is signed in.
        let mut held = crate::core::gate::hold(&bench.base(), "GET /api/me/accounts");
        let flying = tokio::spawn({
            let core = Arc::clone(&core);
            async move { core.settings_accounts().await }
        });
        held.arrived().await;
        core.logout().await.expect("logout");
        held.release();
        let _ = flying.await;
        assert!(!core.has_session());
        assert!(dir.core("test").restore().await.expect("restore").is_none());
    }

    /// Everything the device keeps is named after its account: the next person
    /// reads none of it, and the first finds it again.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn the_next_person_reads_nothing_of_the_last_one() {
        // A real logout stops the process's one LAN node: not another test's.
        let _one = crate::lan::tests::only_one();
        let bench = Bench::fake();
        let dir = TempDir::new("two-people");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("set_server");
        core.login("bench", "Bench1").await.expect("login");
        core.note_search("Ascenseur");
        let mut heard = nz_player::Entry::new("t1");
        heard.title = "Titre".to_owned();
        heard.album = Some(nz_player::EntryAlbum {
            id: Some("al1".to_owned()),
            title: "Album".to_owned(),
            ..Default::default()
        });
        core.note_recent(&heard);
        core.settings_accounts().await.expect("accounts");
        assert_eq!(core.recent_searches(), vec!["Ascenseur".to_owned()]);
        assert_eq!(core.recent_tracks().len(), 1);

        core.logout().await.expect("logout");
        assert!(core.recent_searches().is_empty());
        core.login("other", "Bench1").await.expect("another person");
        assert!(core.recent_searches().is_empty());
        assert!(core.recent_tracks().is_empty());
        assert!(core.cached_settings_accounts().is_none());

        core.logout().await.expect("logout");
        core.login("bench", "Bench1").await.expect("ada again");
        assert_eq!(core.recent_searches(), vec!["Ascenseur".to_owned()]);
        assert!(core.cached_settings_accounts().is_some());
    }

    /// A `401` on a session this core already established fires
    /// `SessionEnded` once, and the shell can go back to the login screen.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_401_on_a_live_session_ends_it_once() {
        // perf_api's session is a signed cookie: only the controlled server can
        // refuse one that was valid a moment ago.
        let bench = Bench::fake();
        let dir = TempDir::new("session-ended");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("set_server");
        core.login("bench", "Bench1").await.expect("login");
        let (recorder, events) = Recorder::new();
        core.subscribe_session(Arc::new(recorder));

        bench.invalidate_session();

        let error = core.restore().await.expect_err("the session ended");
        assert_eq!(error, CoreError::Session);
        assert!(core.me().is_none(), "nobody is signed in any more");
        // The cause first, then the state: the shell shows the sentence and
        // drops the person's chip in the same frame.
        match recv(&events).expect("the cause") {
            SessionEvent::Ended(CoreError::Session) => {}
            other => panic!("expected Ended(Session), got {other:?}"),
        }
        match recv(&events).expect("the state") {
            SessionEvent::Me(None) => {}
            other => panic!("expected Me(None), got {other:?}"),
        }
        assert!(events.try_recv().is_err(), "and nothing more");
    }

    /// A launch with a cookie the server no longer knows answers `None` (the
    /// setup screen), not "session expirée".
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_launch_with_a_dead_cookie_answers_nobody() {
        let bench = Bench::fake();
        let dir = TempDir::new("dead-cookie");
        {
            let core = dir.core("test");
            core.set_server(&bench.base()).await.expect("set_server");
            core.login("bench", "Bench1").await.expect("login");
        }
        bench.invalidate_session();
        let again = dir.core("test");
        let (recorder, events) = Recorder::new();
        again.subscribe_session(Arc::new(recorder));
        assert!(again.restore().await.expect("restore answers").is_none());
        // Nobody was signed in on this launch, so nothing CHANGED: no `Me`
        // chip and no scary "session expirée" — the setup screen just asks.
        assert!(
            events.try_recv().is_err(),
            "a launch with a dead cookie pushes nothing"
        );
    }

    /// A bounded wait, so a wrong expectation fails the test instead of
    /// hanging the suite (a missing event is the failure, not the delay).
    fn recv(
        events: &std::sync::mpsc::Receiver<SessionEvent>,
    ) -> Result<SessionEvent, std::sync::mpsc::RecvTimeoutError> {
        events.recv_timeout(std::time::Duration::from_secs(30))
    }
}
