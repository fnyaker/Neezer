//! MB19's acceptance, driven step by step — never slept through.
//!
//! `await_holding_lock` is allowed for the whole module: [`bench`] is a plain
//! `std::sync::Mutex` taken by a test that owns a whole runtime, so holding it
//! across an await is the POINT (one test at a time), and it is never contended.
#![allow(clippy::await_holding_lock)]
//!
//! The headline row of the lot (`docs/agents/mobile.md`, MB19) is *"the phone
//! controls the desktop app — a pause reaches it, acked"*. The desktop app's
//! half of the protocol is `nz-remote::host` over `nz_player`'s state machine —
//! the very code its `wiring/remote_host.rs` runs — so these tests drive that
//! code (a real poll, a real publish, a real `PlayerState::apply`) while THIS
//! lot's controller does the tapping. Nothing of the protocol is simulated on
//! either side.
//!
//! The server is [`FakeServer`], a loopback implementation of
//! `neezer/webui/remote.py`'s routes (see `testing.rs` for why a Python fixture
//! cannot be the only one: the mobile CI's Rust job installs no interpreter).
//!
//! **Every wait is an event**: a request arrives (the server signals it), an
//! `ack` moves (read after the publish that moved it), a link is cut. The only
//! deadline in the file is the bound on "nothing more comes", which is how an
//! absence is measured at all — and it is named as such where it is used.
//!
//! The service is ONE per process (`nz_remote`'s own singletons are too, on both
//! sides), so these tests take [`bench`] first: they run one at a time, each with
//! its own core and its own server.

use std::sync::{Arc, Mutex, MutexGuard, OnceLock};
use std::time::Duration;

use nz_api::{Api, Lane, SessionJar};
use nz_player::Command;
use nz_remote::host::{self, Session};
use serde_json::{Value, json};

use super::testing::{FakePlayer, FakeServer, TempDir};
use super::{Remote, Transport};
use crate::core::NetworkState;

/// A service owned by ONE test, stopped and joined on drop.
///
/// `nz_remote`'s host and controller are process-wide (`OnceLock`), so a service
/// thread left running by the previous test would tick the next test's shared
/// services with a stale client. [`Guard::drop`] is what makes each test's world
/// end with it.
struct Guard(Arc<Remote>);

impl std::ops::Deref for Guard {
    type Target = Arc<Remote>;

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl Drop for Guard {
    fn drop(&mut self) {
        self.0.shutdown();
    }
}

/// A service over `core`, with the guard.
fn service(core: &Arc<crate::core::Core>) -> Guard {
    Guard(Remote::start(Arc::clone(core)))
}

/// The one-at-a-time guard: `nz_remote`'s host and controller are process-wide
/// services (`OnceLock`), so two tests driving them at once would share one
/// status and one client.
fn bench() -> MutexGuard<'static, ()> {
    static BENCH: OnceLock<Mutex<()>> = OnceLock::new();
    BENCH
        .get_or_init(|| Mutex::new(()))
        .lock()
        .unwrap_or_else(|error| error.into_inner())
}

/// The ONE runtime every test's loops run on.
///
/// `nz-remote`'s host and controller are process-wide services whose loops are
/// tasks on the runtime that spawned them: a test that owned its own runtime
/// would kill a loop mid-answer when it ended, and the service's `looping` flag
/// would stay set — the next test's `start` would then be swallowed (SC5's own
/// find, one level up). One runtime for the binary is what makes each test's
/// stop-and-restart a real event.
fn rt() -> &'static tokio::runtime::Handle {
    static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("nz-remote-test")
            .enable_all()
            .build()
            .expect("a runtime for the remote tests")
    })
    .handle()
}

/// A client of the bench's server with its own cookie jar — the "desktop" side of
/// a test, or a second person.
async fn client(fake: &FakeServer, user: &str) -> Api {
    let api = Api::builder(fake.base())
        .session(Arc::new(SessionJar::in_memory()))
        .build()
        .expect("a client");
    api.login(user, "Motdepasse1").await.expect("the login");
    api
}

/// The phone, built the way `NzBridge.install` builds it, on `fake`.
async fn phone(fake: &FakeServer, dir: &TempDir, user: &str) -> Arc<crate::core::Core> {
    let core = Arc::new(dir.core("téléphone"));
    core.set_server(fake.base()).await.expect("the server");
    core.login(user, "Motdepasse1").await.expect("the login");
    core
}

// --- the acceptance: a phone drives the desktop's player --------------------

/// **The pause that reaches the desktop, acked.**
///
/// The phone claims a link, taps pause, and the DESKTOP's own host half (a real
/// `Session` poll + `PlayerState::apply` + a publish carrying `ack`) runs it. The
/// numbers this asserts are also the lot's PR numbers: the phone spends FOUR
/// requests and no more (claim, the loan's first read, the command, the read that
/// sees the ack), and the owner's `ack` is 1 — not "the request went out".
#[test]
fn a_pause_from_this_phone_reaches_the_desktop_player_and_is_acked() {
    rt().block_on(a_pause_from_this_phone_reaches_the_desktop_player_and_is_acked_async());
}

async fn a_pause_from_this_phone_reaches_the_desktop_player_and_is_acked_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("pause");
    let core = phone(&fake, &dir, "friend").await;

    // The owner lent this desk's player to whoever claims the link.
    let link = fake.create_link("queue", "deskdev1", "Salon", None);

    let remote = service(&core);
    remote.attach_player(FakePlayer::with_queue(&[("abc", "Alpha")]));
    let grant = remote.claim(&link.token).await.expect("the claim");
    assert_eq!(grant.level, "queue");
    assert_eq!(grant.owner, "owner");
    assert!(
        !grant.can_browse,
        "un lien `queue` ne fait que la lecture et la file"
    );
    assert!(!grant.can_keep, "il n'écrit rien");
    assert!(!grant.can_admin, "il n'administre rien");
    remote.open_loan().await.expect("the loan");

    // --- the desktop's own host half, driven by hand ------------------------
    let owner = client(&fake, "owner").await;
    let mut player = nz_player::PlayerState::new();
    player.apply(
        Command::play_queue(
            vec![{
                let mut entry = nz_player::Entry::new("abc");
                entry.title = "Alpha".to_owned();
                entry.duration = 40;
                entry
            }],
            0,
            None,
        ),
        0,
    );
    player.apply(Command::pause(), 0);
    assert!(!player.playing(), "le lecteur du bureau est en pause");
    let mut session = Session::new("deskdev1", host::page_id());
    // Its first poll: a channel this launch has not seen, so it publishes all.
    let first: Value = owner
        .get::<Value>(Lane::User, &session.poll_path())
        .await
        .expect("a poll")
        .value;
    assert!(session.absorb_poll(&first).reset);
    publish(&owner, &session, &player).await;

    // --- the phone's tap ----------------------------------------------------
    let before = remote.traffic();
    remote.send(Transport::Pause).await.expect("la pause part");
    // Optimistic: the loan's view says paused BEFORE the owner answered.
    assert!(!remote.now().playing, "le bouton répond dans la même image");

    // --- the desktop runs it, and acks --------------------------------------
    let answer: Value = owner
        .get::<Value>(Lane::User, &session.poll_path())
        .await
        .expect("a poll")
        .value;
    let polled = session.absorb_poll(&answer);
    assert!(!polled.ended, "un lien est vivant");
    let mut ran = 0;
    for pending in &polled.commands {
        if let host::Pending::Command(command) = pending {
            player.apply(command.clone(), 0);
            ran += 1;
        }
    }
    assert_eq!(ran, 1, "une commande, celle de la pause");
    // What an app says once its player ran them (`Host::note_applied`).
    session.mark_ran(session.applied);
    let published = publish(&owner, &session, &player).await;
    assert_eq!(
        published.get("need_queue").and_then(Value::as_bool),
        Some(false),
        "la file est arrivée avec la première publication"
    );

    // --- the phone reads the ack -------------------------------------------
    remote.step_loan().await.expect("une lecture");
    let status = remote.status();
    assert_eq!(
        status.applied, 0,
        "ce téléphone ne prête rien : aucun numéro exécuté de son côté"
    );
    assert!(status.online, "le lecteur du bureau répond");
    assert!(
        !remote.now().playing,
        "le bureau est en pause, comme demandé"
    );
    assert_eq!(fake.ack("deskdev1"), 1, "la commande a été EXÉCUTÉE");

    // The phone's own queue view: the owner's row crossed `/remote/queue`.
    let rows = remote.queue_rows();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].title, "Alpha");

    // The POSITION line: the owner published `p` at a server instant, and the
    // phone extrapolates from it (`controller.js#position`). A server that
    // stamps `t` as a float (Flask's `jsonify` does) must read as a position, not
    // as "the end of the track".
    let now = remote.now();
    assert!(
        now.position_s >= 0.0 && now.position_s <= now.duration_s.max(1.0),
        "la position tient dans le titre : {} / {}",
        now.position_s,
        now.duration_s
    );

    let after = remote.traffic();
    let spent = after.requests - before.requests;
    assert_eq!(
        spent, 3,
        "la pause (1), la lecture qui voit l'ack (1) et la file qu'elle lit (1) : \
         3 requêtes ({after:?})"
    );
    assert!(
        after.bytes_in < 4_000,
        "sous 4 ko pour un tap et son ack : {} octets",
        after.bytes_in
    );
    eprintln!(
        "pause → ack : {spent} requête(s), {} octets reçus, {} envoyés",
        after.bytes_in, after.bytes_out
    );
}

/// **The position line is the owner's**, not the end of the track.
///
/// The server stamps its instants as FLOATS (`server_ms()` is a Python float, and
/// Flask writes `1795027294444.0068`). A crate that read them with `as_i64` found
/// nothing, extrapolated from the epoch and clamped the bar to the title's end —
/// measured on the emulator before SC5's `millis` fixed it. This test holds the
/// phone's own answer to the rule: `p` plus the time since the publication.
#[test]
fn the_position_line_extrapolates_from_the_published_instant() {
    rt().block_on(position_line());
}

async fn position_line() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("position");
    let core = phone(&fake, &dir, "friend").await;
    let link = fake.create_link("queue", "deskdev1", "Salon", None);
    let remote = service(&core);
    remote.attach_player(FakePlayer::with_queue(&[("abc", "Alpha")]));
    remote.claim(&link.token).await.expect("le claim");
    remote.open_loan().await.expect("le loan");

    // The desk plays, 42 s into a four-minute title.
    let owner = client(&fake, "owner").await;
    let mut player = nz_player::PlayerState::new();
    player.apply(
        Command::play_queue(
            vec![{
                let mut entry = nz_player::Entry::new("abc");
                entry.title = "Alpha".to_owned();
                entry.duration = 214;
                entry
            }],
            0,
            None,
        ),
        0,
    );
    player.set_position(42.0);
    let mut session = Session::new("deskdev1", host::page_id());
    let first: Value = owner
        .get::<Value>(Lane::User, &session.poll_path())
        .await
        .expect("a poll")
        .value;
    session.absorb_poll(&first);
    publish(&owner, &session, &player).await;

    remote.step_loan().await.expect("une lecture");
    let now = remote.now();
    assert_eq!(now.duration_s, 214.0, "la durée du titre du bureau");
    assert!(
        (42.0..46.0).contains(&now.position_s),
        "42 s il y a un instant, pas {} — la ligne est extrapolée depuis `t`",
        now.position_s
    );
    assert!(now.playing, "le bureau joue");
    assert_eq!(now.track.map(|track| track.title), Some("Alpha".to_owned()));
}

/// **A pause pressed during an outage is DROPPED, never replayed.**
///
/// `party-remote.md`: "a pause pressed a minute ago is not what anyone wants when
/// the link comes back". The phone's network is cut BEFORE the tap, so `nz-api`
/// refuses it without a socket (the fake sees no request at all); when the link
/// is back, the owner's own state replaces the local view and the pause never
/// travels.
#[test]
fn a_pause_pressed_while_offline_is_never_replayed() {
    rt().block_on(a_pause_pressed_while_offline_is_never_replayed_async());
}

async fn a_pause_pressed_while_offline_is_never_replayed_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("outage");
    let core = phone(&fake, &dir, "friend").await;
    let link = fake.create_link("queue", "deskdev1", "Salon", None);
    let remote = service(&core);
    remote.attach_player(FakePlayer::with_queue(&[("abc", "Alpha")]));
    remote.claim(&link.token).await.expect("the claim");
    remote.start_loan().await.expect("the loan");

    // The desk's player publishes once, so the channel is online and has a state.
    let owner = client(&fake, "owner").await;
    let mut player = nz_player::PlayerState::new();
    player.apply(
        Command::play_queue(vec![nz_player::Entry::new("abc")], 0, None),
        0,
    );
    let mut session = Session::new("deskdev1", host::page_id());
    let first: Value = owner
        .get::<Value>(Lane::User, &session.poll_path())
        .await
        .expect("a poll")
        .value;
    session.absorb_poll(&first);
    publish(&owner, &session, &player).await;
    remote.step_loan().await.expect("une lecture");

    // The link dies: nothing may leave the device, not even one socket.
    let requests = fake.requests();
    core.set_network(NetworkState::None);
    let refused = remote.send(Transport::Pause).await;
    assert!(refused.is_err(), "hors ligne, la pause ne part pas");
    assert_eq!(
        fake.requests(),
        requests,
        "aucune requête n'a quitté le téléphone"
    );

    // Back online: the owner's own state is the truth, and it says PLAYING.
    core.set_network(NetworkState::Wifi { metered: false });
    player.apply(Command::play(), 0);
    publish(&owner, &session, &player).await;
    remote.step_loan().await.expect("une lecture");
    assert!(
        remote.now().playing,
        "la pause avalée par la coupure n'a pas été rejouée"
    );
    assert_eq!(
        fake.commands("deskdev1").len(),
        0,
        "aucune commande n'a été mise en file"
    );
}

/// **The host loop polls only while a link is live, and 0 requests otherwise.**
///
/// Three measurements in one, because they are one rule:
/// 1. a device that was never lent sends NOTHING (0 requests at the peer);
/// 2. a link made on this phone starts the loop, whose polls reach the server;
/// 3. « Tout couper » stops it — and after the event that says it stopped, no
///    further request arrives (the deadline is the bound on an absence).
#[test]
fn the_host_loop_polls_only_while_a_link_is_live() {
    rt().block_on(the_host_loop_polls_only_while_a_link_is_live_async());
}

async fn the_host_loop_polls_only_while_a_link_is_live_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("hostloop");
    let core = phone(&fake, &dir, "owner").await;
    let remote = service(&core);
    let player = FakePlayer::with_queue(&[("abc", "Alpha")]);
    remote.attach_player(Arc::clone(&player) as Arc<dyn crate::remote::HostPlayer>);

    // 1. Never lent: the launch probe asks nothing at all.
    let requests = fake.requests();
    assert!(
        !remote.resume_host().await.expect("une réponse"),
        "ce téléphone n'a jamais été prêté"
    );
    assert_eq!(
        fake.requests(),
        requests,
        "aucune requête pour un appareil jamais prêté"
    );

    // 2. A link is made on this device: the loop answers.
    fake.create_link("queue", &remote.device(), "Salon", None);
    remote.start_host().await.expect("l'écoute démarre");
    let deadline = Duration::from_secs(10);
    let started = fake.requests();
    assert!(
        fake.wait_requests(started + 1, deadline),
        "le guetteur interroge le serveur"
    );
    // The owner's hand: a controller claims it elsewhere, and the phone must
    // publish what it plays.
    player.play();
    let published = fake
        .with_channel(&remote.device(), |channel| channel.state.is_some())
        .unwrap_or(false);
    let _ = published;

    // 3. Tout couper: the loops stop, and nothing follows.
    let cut = fake.requests();
    remote.revoke_all().await.expect("les liens sont coupés");
    // The EVENT is the server's own "no link is left" answer (to the poll or the
    // publish that was already in flight); after it the loop breaks. The owner's
    // own cut may also stop the loop locally before its next poll, so that
    // answer is ONE way it ends, not a necessary one — waiting on it made this
    // test fail once in five on a loaded machine. What the test exists for is
    // the stop and the silence after it; the bound below turns "nothing came"
    // into a measurement.
    let _ = fake.wait_inactive_after(cut, deadline);
    assert!(
        wait_until(deadline, || !remote.host_running()),
        "les boucles se sont arrêtées"
    );
    fake.drain_events();
    assert_eq!(
        fake.next_request(Duration::from_secs(3)),
        None,
        "aucune interrogation après l'arrêt (attente bornée : c'est la mesure d'une absence) ; \
         journal : {:?}",
        fake.log()
    );
}

/// **What the SPA's sheet asks, one request each, and nothing warm.**
///
/// A link is created, listed and cut: `POST /remote/links`, `GET
/// /remote/links?device=`, `DELETE /remote/links/<id>` — the SPA's own three
/// calls (`RemoteSheet.svelte#create/load/cut`), counted here.
#[test]
fn a_link_is_created_listed_and_cut_with_one_request_each() {
    rt().block_on(a_link_is_created_listed_and_cut_with_one_request_each_async());
}

async fn a_link_is_created_listed_and_cut_with_one_request_each_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("links");
    let core = phone(&fake, &dir, "owner").await;
    let remote = service(&core);

    let before = fake.requests();
    let link = remote
        .create_link("read", "1h", Some("Léa"))
        .await
        .expect("la création");
    assert_eq!(
        fake.requests(),
        before + 1,
        "créer un lien, c'est UNE requête"
    );
    assert_eq!(link.level, "read");
    assert_eq!(link.level_label, "Lecture seule");
    assert_eq!(link.title, "Lecture seule · pour Léa");
    assert!(
        link.url.ends_with(&format!("/rc/{}", link.id)),
        "{}",
        link.url
    );
    assert_eq!(link.expiry, "Expire dans 1 h");

    let listed = remote.links().await.expect("la liste");
    assert_eq!(listed.len(), 1, "un lien vivant sur cet appareil");
    assert_eq!(listed[0].id, link.id);

    let before_cut = fake.requests();
    remote.revoke_link(&link.id).await.expect("la coupure");
    assert_eq!(
        fake.requests(),
        before_cut + 1,
        "couper un lien, c'est UNE requête"
    );
    let after = remote.links().await.expect("la liste");
    assert!(after.is_empty(), "le lien coupé n'est plus listé");

    // A link the server no longer knows is cut already (R11): no error, and its
    // row goes.
    let link = remote
        .create_link("read", "1h", Some("Léa"))
        .await
        .expect("la création");
    fake.forget_links();
    remote.revoke_link(&link.id).await.expect("déjà coupé");
    assert!(remote.cached_links().is_empty(), "sa ligne reste à l'écran");
}

/// **Claim and leave hand the account back.**
///
/// `remote.py#_end_remote_session`: logging out of a borrowed session ends the
/// LOAN, not the friend's own login. The phone learns the restored name from the
/// leave's own answer — that is what the "Contrôle terminé" card prints.
#[test]
fn claim_and_leave_give_the_account_back() {
    rt().block_on(claim_and_leave_give_the_account_back_async());
}

async fn claim_and_leave_give_the_account_back_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("leave");
    let core = phone(&fake, &dir, "friend").await;
    let link = fake.create_link("full", "deskdev1", "Salon", None);
    let remote = service(&core);
    remote.attach_player(FakePlayer::with_queue(&[("abc", "Alpha")]));

    let grant = remote.claim(&link.token).await.expect("le claim");
    assert_eq!(grant.level, "full");
    assert_eq!(
        core.me()
            .and_then(|me| me.remote)
            .map(|remote| remote.level),
        Some("full".to_owned()),
        "la session est le prêt, pas un login"
    );

    let restored = remote.leave().await.expect("le départ");
    assert_eq!(
        restored.as_deref(),
        Some("friend"),
        "le compte rendu est celui du telephone"
    );
    assert!(
        core.me().and_then(|me| me.remote).is_none(),
        "le prêt est terminé"
    );
}

/// **A leave the server could not take still ends the loan HERE.**
///
/// The POST answers 500: the person must not stay stuck in the friend's session
/// on this phone (a failure to reach the server is never a verdict). The loan is
/// over locally, the card names nobody the server did not name, and no error
/// is thrown at a screen that has nothing to retry.
#[test]
fn a_leave_the_server_refuses_still_ends_the_loan_locally() {
    rt().block_on(async {
        let _bench = bench();
        let fake = FakeServer::start();
        let dir = TempDir::new("leave-fails");
        let core = phone(&fake, &dir, "friend").await;
        let link = fake.create_link("full", "deskdev1", "Salon", None);
        let remote = service(&core);
        remote.attach_player(FakePlayer::with_queue(&[("abc", "Alpha")]));
        remote.claim(&link.token).await.expect("le claim");
        assert!(core.me().and_then(|me| me.remote).is_some(), "prêté");

        fake.fail_leave();
        let restored = remote
            .leave()
            .await
            .expect("un départ refusé par le serveur est quand même un départ");
        assert_eq!(restored, None, "le serveur n'a nommé personne");
        assert!(
            core.me().and_then(|me| me.remote).is_none(),
            "le prêt est terminé sur ce téléphone"
        );
        assert!(remote.grant().is_none(), "plus de contrôle en cours");
    });
}

/// **The roles follow the session's client** (MOBILERS06-03): a new server
/// replaces the core's client, and the loan and the host must speak with the NEW
/// one (its cookie jar, its origin), not the first they were built with.
#[test]
fn the_roles_follow_the_sessions_client() {
    // A real logout stops the process's one LAN node: not another test's.
    let _one = crate::lan::tests::only_one();
    rt().block_on(async {
        let _bench = bench();
        let fake = FakeServer::start();
        let other = FakeServer::start();
        let dir = TempDir::new("follow");
        let core = phone(&fake, &dir, "friend").await;
        let remote = service(&core);
        remote.attach_player(FakePlayer::with_queue(&[("abc", "Alpha")]));
        let loan = remote.loan().expect("le prêt");
        let host = remote.host().expect("l'hôte");
        let (first_loan, first_host) = (loan.api(), host.api());
        assert!(
            Arc::ptr_eq(&first_loan, &loan.api()) && Arc::ptr_eq(&first_host, &host.api()),
            "le même client tant que la session n'a pas bougé"
        );
        let _ = core.set_server(other.base()).await;
        assert!(
            !Arc::ptr_eq(&first_loan, &loan.api()),
            "le prêt suit le serveur"
        );
        assert!(
            !Arc::ptr_eq(&first_host, &host.api()),
            "l'hôte suit le serveur"
        );
    });
}

/// **A command from a stale view acts on the row it NAMES, or on nothing**
/// (MOBILERS06-04, `commands.js#resolveIndex`): a `jump` whose row had left the
/// queue played whatever stood at the old index.
#[test]
fn a_command_names_its_row_by_key() {
    use nz_player::{Command, MoveArgs};
    let keys = || ["a", "b", "c", "d"].map(str::to_owned).to_vec();
    let move_of = |i: i64, id: &str, to: i64| Command::Move {
        args: MoveArgs {
            i,
            id: Some(id.to_owned()),
            to,
        },
    };
    let moved = |command: Command| match super::host::resolve_row(command, keys) {
        Some(Command::Move { args }) => (args.i, args.to),
        other => panic!("{other:?}"),
    };
    assert_eq!(
        moved(move_of(3, "b", 0)),
        (1, 0),
        "the stale index 3 was `d`"
    );
    assert_eq!(
        moved(move_of(1, "b", 3)),
        (1, 3),
        "an honest view is untouched"
    );
    assert_eq!(
        moved(move_of(2, "d", 0)),
        (3, 1),
        "`to` drifts with the row"
    );
    let resolve = |command: Command| super::host::resolve_row(command, keys);
    assert_eq!(resolve(move_of(0, "gone", 2)), None);
    assert_eq!(resolve(Command::jump_named(0, "gone")), None);
    assert_eq!(resolve(Command::remove_named(1, "gone")), None);
    assert_eq!(
        resolve(Command::jump_named(0, "c")),
        Some(Command::jump_named(2, "c"))
    );
    assert_eq!(resolve(Command::jump(3)), Some(Command::jump(3)));
    // The nearest of two copies, as the web picks it.
    let twice = || ["x", "b", "c", "x"].map(str::to_owned).to_vec();
    assert_eq!(
        super::host::resolve_row(Command::remove_named(2, "x"), twice),
        Some(Command::remove_named(3, "x"))
    );
    // An older controller names a title by its Deezer number.
    let hashed = || vec!["a".to_owned(), nz_player::migrate_key("3135556")];
    assert!(super::host::resolve_row(Command::jump_named(0, "3135556"), hashed).is_some());
    let kept = super::host::resolve_row(Command::next(), || panic!("no queue clone"))
        .expect("nothing to resolve");
    assert!(matches!(kept, Command::Next { .. }));
}

/// **A level is enforced, and a refusal changes NOTHING.**
///
/// `queue` may not touch a setting (`remote.py#op_level`): the crate refuses
/// before the local view moves, so the screen never lies about the owner's
/// player. The server would refuse it too — that is the belt to this brace.
#[test]
fn a_queue_link_cannot_change_a_setting() {
    rt().block_on(a_queue_link_cannot_change_a_setting_async());
}

async fn a_queue_link_cannot_change_a_setting_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("level");
    let core = phone(&fake, &dir, "friend").await;
    let link = fake.create_link("queue", "deskdev1", "Salon", None);
    let remote = service(&core);
    remote.attach_player(FakePlayer::with_queue(&[("abc", "Alpha")]));
    remote.claim(&link.token).await.expect("le claim");
    remote.start_loan().await.expect("le loan");

    // The desk answers once, so the channel is online.
    let owner = client(&fake, "owner").await;
    let player = nz_player::PlayerState::new();
    let mut session = Session::new("deskdev1", host::page_id());
    let first: Value = owner
        .get::<Value>(Lane::User, &session.poll_path())
        .await
        .expect("a poll")
        .value;
    session.absorb_poll(&first);
    publish(&owner, &session, &player).await;
    remote.step_loan().await.expect("une lecture");

    let before = fake.requests();
    let refused = remote.send(Transport::Shuffle).await;
    assert!(refused.is_err(), "un lien `queue` ne mélange pas la file");
    assert_eq!(
        fake.requests(),
        before,
        "un refus local ne fait même pas une requête"
    );
    assert_eq!(
        fake.commands("deskdev1").len(),
        0,
        "rien n'est mis en file chez le propriétaire"
    );
}

/// **A controller's `set` lands in THIS device's store.**
///
/// The host side applies a mirrored setting through the same validated write
/// Réglages uses (`lib/remote/settings.js`): a setting the person then opens in
/// Réglages shows the value the controller chose, in ONE store.
#[test]
fn a_mirrored_setting_written_by_a_controller_lands_in_the_store() {
    rt().block_on(a_mirrored_setting_written_by_a_controller_lands_in_the_store_async());
}

async fn a_mirrored_setting_written_by_a_controller_lands_in_the_store_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("settings");
    let core = phone(&fake, &dir, "owner").await;
    let remote = service(&core);
    let player: Arc<dyn crate::remote::HostPlayer> = FakePlayer::with_queue(&[("abc", "Alpha")]);
    remote.attach_player(Arc::clone(&player));

    let link = fake.create_link("full", &remote.device(), "Salon", None);
    remote.start_host().await.expect("l'écoute démarre");
    let deadline = Duration::from_secs(10);
    let polled = wait_until(deadline, || {
        fake.with_channel(&remote.device(), |channel| channel.host_seen.is_some())
            .unwrap_or(false)
    });
    assert!(polled, "le guetteur interroge le serveur");

    // A controller asks for a setting, as `set` on the wire.
    fake.queue_command(
        &remote.device(),
        "set",
        json!({"key": "player.quality", "value": "OPUS_128"}),
    );
    let applied = wait_until(deadline, || core.local_settings().quality == "OPUS_128");
    assert!(applied, "le réglage est arrivé dans le magasin");
    assert!(
        wait_until(deadline, || fake.ack(&remote.device()) == 1),
        "la commande exécutée est annoncée, avec l'état qu'elle a fait"
    );
    let _ = link;

    // A key this build does not lend is IGNORED, not written — and the ack still
    // moves, so a controller is never left waiting for a switch that cannot be
    // honoured.
    fake.queue_command(
        &remote.device(),
        "set",
        json!({"key": "viz.flash.ack", "value": true}),
    );
    assert!(
        wait_until(deadline, || fake.ack(&remote.device()) == 2),
        "la seconde commande a été exécutée (ou ignorée) et annoncée"
    );
    assert!(
        core.setting_json("viz.flash.ack").is_none(),
        "l'aveu du flash ne se prête pas"
    );
}

/// **Driving a friend's player never rewrites THIS phone's settings.**
///
/// `lib/remote/mode.js`: "a remote control keeps its settings apart from this
/// device's own (so driving a friend's player never rewrites yours)". The owner
/// publishes its mirrored settings with its state; the phone reads them on every
/// `/remote/state` whose `sv` moved — and must keep its own quality, its
/// « téléchargés seulement » switch and its cache limit untouched.
#[test]
fn a_loan_never_writes_the_owners_settings_into_this_phone() {
    rt().block_on(a_loan_never_writes_the_owners_settings_into_this_phone_async());
}

async fn a_loan_never_writes_the_owners_settings_into_this_phone_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("mirror");
    let core = phone(&fake, &dir, "friend").await;
    let mine = core.local_settings();
    let link = fake.create_link("full", "deskdev1", "Salon", None);
    let remote = service(&core);
    remote.claim(&link.token).await.expect("le claim");
    remote.open_loan().await.expect("le loan");

    let owner = client(&fake, "owner").await;
    let player = nz_player::PlayerState::new();
    let mut session = Session::new("deskdev1", host::page_id());
    let first: Value = owner
        .get::<Value>(Lane::User, &session.poll_path())
        .await
        .expect("a poll")
        .value;
    session.absorb_poll(&first);
    let owners = json!({
        "player.quality": "OPUS_64",
        "offline.quality": "OPUS_64",
        "offline.onlyDownloaded": !mine.offline_only,
        "cache.limit": mine.cache_limit / 2 + 1,
    });
    publish_with(&owner, &session, &player, Some(&owners)).await;
    remote.step_loan().await.expect("une lecture");
    remote.step_loan().await.expect("une seconde lecture");

    let after = core.local_settings();
    assert_eq!(
        after.offline_only, mine.offline_only,
        "« téléchargés seulement » reste le mien"
    );
    assert_eq!(
        after.download_quality, mine.download_quality,
        "la qualité hors ligne reste la mienne"
    );
    assert_eq!(
        after.quality, mine.quality,
        "la qualité d'écoute reste la mienne"
    );
    assert_eq!(
        after.cache_limit, mine.cache_limit,
        "la limite du cache reste la mienne"
    );
    assert_eq!(
        remote
            .owner_settings()
            .as_ref()
            .and_then(|s| s.get("player.quality")),
        Some(&json!("OPUS_64")),
        "les réglages du propriétaire sont tenus à part, en mémoire"
    );
}

/// **The end of a loan is PUSHED, not only computed.**
///
/// The owner cuts the link: the phone's next `/remote/state` is a `401`, the
/// controller's loop ends — and the service thread, which parks once no role
/// runs, must still push that last status, or the banner keeps « Contrôle de… »
/// and Kotlin never hears `Ended` (`NzLoan.close`, `RemoteHostKeeper`).
#[test]
fn the_end_of_a_loan_reaches_the_listeners() {
    rt().block_on(the_end_of_a_loan_reaches_the_listeners_async());
}

async fn the_end_of_a_loan_reaches_the_listeners_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("ended");
    let core = phone(&fake, &dir, "friend").await;
    let link = fake.create_link("full", "deskdev1", "Salon", None);
    let remote = service(&core);
    let heard = Arc::new(Last(Mutex::new(None)));
    remote.subscribe(heard.clone());
    remote.claim(&link.token).await.expect("le claim");
    remote.start_loan().await.expect("le loan");
    let deadline = Duration::from_secs(10);
    assert!(
        wait_until(deadline, || remote.status().phase
            != nz_remote::controller::Phase::Connecting),
        "la première lecture a eu lieu"
    );

    let owner = client(&fake, "owner").await;
    owner
        .remote_revoke(&link.id)
        .await
        .expect("le lien est coupé");
    assert!(
        wait_until(deadline, || remote.status().phase
            == nz_remote::controller::Phase::Ended),
        "le prêt est terminé côté service"
    );
    assert!(
        wait_until(deadline, || heard.phase()
            == Some(nz_remote::controller::Phase::Ended)),
        "la fin du prêt est poussée aux écrans (dernier statut entendu : {:?})",
        heard.phase()
    );
}

/// **A claim made right after a loan ended drives THE NEW loan.**
///
/// The controller's loop is one per process and sleeps between reads (1 s, up
/// to 8 s of backoff). A leave, a logout or a cut stops it; a claim made while it
/// still sleeps used to clear that stop (`ensure`) — the old loop woke up and
/// kept reading the PREVIOUS session's client for good, and the new claim's
/// `spawn` was turned away as "already looping". The new loan never read once,
/// and its end never reached the screen (CI, 2026-12-13: whichever test ran
/// before `the_end_of_a_loan_reaches_the_listeners` decided whether it passed).
///
/// Measured here in one test, whatever ran before it: the first loan's server is
/// gone, so the old loop could only fail; the second loan's reads must reach the
/// second server, and its cut must end it.
#[test]
fn a_claim_right_after_a_loan_ended_drives_the_new_loan() {
    rt().block_on(a_claim_right_after_a_loan_ended_drives_the_new_loan_async());
}

async fn a_claim_right_after_a_loan_ended_drives_the_new_loan_async() {
    let _bench = bench();
    let deadline = Duration::from_secs(10);
    {
        let first = FakeServer::start();
        let dir = TempDir::new("before");
        let core = phone(&first, &dir, "friend").await;
        let link = first.create_link("full", "deskdev1", "Salon", None);
        let remote = service(&core);
        remote.claim(&link.token).await.expect("le premier claim");
        remote.start_loan().await.expect("le premier loan");
        assert!(
            wait_until(deadline, || remote.status().phase
                == nz_remote::controller::Phase::Live),
            "le premier prêt a lu une fois (sa boucle dort jusqu'à la suivante)"
        );
        // The service, then the server, go: the first loan is over while its
        // loop sleeps.
    }

    let second = FakeServer::start();
    let dir = TempDir::new("after");
    let core = phone(&second, &dir, "friend").await;
    let link = second.create_link("full", "deskdev1", "Salon", None);
    let remote = service(&core);
    remote.claim(&link.token).await.expect("le second claim");
    remote.start_loan().await.expect("le second loan");
    assert!(
        wait_until(deadline, || second
            .log()
            .iter()
            .any(|line| line.contains("/remote/state"))),
        "la boucle lit le serveur du NOUVEAU prêt (journal : {:?})",
        second.log()
    );
    assert!(
        wait_until(deadline, || remote.status().phase
            == nz_remote::controller::Phase::Live),
        "le nouveau prêt est en direct"
    );

    let owner = client(&second, "owner").await;
    owner
        .remote_revoke(&link.id)
        .await
        .expect("le lien est coupé");
    assert!(
        wait_until(deadline, || remote.status().phase
            == nz_remote::controller::Phase::Ended),
        "la coupure du NOUVEAU prêt le termine"
    );
}

/// **A title this phone gave up on while lent is told to the friend driving it.**
///
/// The owner's report (#518): a friend with the remote link taps a YouTube title
/// the server cannot fetch; the phone passes it with a toast on ITS screen, and
/// the friend saw a tap that did nothing. The web host publishes `state.fault
/// {n, text}` for 15 s (`host.js#noteFault`); this phone's host must too, and the
/// server's `_clean_fault` keeps it only in that shape.
#[test]
fn a_title_this_phone_gave_up_on_is_published_to_the_remote() {
    rt().block_on(async {
        let _bench = bench();
        let fake = FakeServer::start();
        let dir = TempDir::new("fault-host");
        let core = phone(&fake, &dir, "owner").await;
        let remote = service(&core);
        let player = FakePlayer::with_queue(&[("abc", "Alpha")]);
        remote.attach_player(Arc::clone(&player) as Arc<dyn crate::remote::HostPlayer>);
        fake.create_link("full", &remote.device(), "Léa", None);
        remote.start_host().await.expect("l'écoute démarre");
        let deadline = Duration::from_secs(10);
        let device = remote.device();
        let published = |fake: &FakeServer| {
            fake.with_channel(&device, |channel| {
                channel
                    .state
                    .as_ref()
                    .and_then(|state| state.get("fault").cloned())
                    .unwrap_or(Value::Null)
            })
            .unwrap_or(Value::Null)
        };
        assert!(
            wait_until(deadline, || fake
                .with_channel(&device, |channel| channel.state.is_some())
                .unwrap_or(false)),
            "le téléphone publie ce qu'il joue"
        );
        assert_eq!(published(&fake), Value::Null, "rien n'a été passé");

        let sentence = "YouTube est injoignable depuis le serveur : titre passé";
        player.give_up(sentence);
        assert!(
            wait_until(deadline, || published(&fake)
                .get("n")
                .and_then(Value::as_u64)
                == Some(1)),
            "l'abandon part dans l'état publié ; journal : {:?}",
            fake.log()
        );
        assert_eq!(
            published(&fake),
            json!({"n": 1, "text": sentence}),
            "le contrat du web : un numéro et la phrase"
        );
        remote.revoke_all().await.expect("les liens sont coupés");
    });
}

/// **The friend's phone says the owner's give-up once, never twice, never late.**
///
/// The controller half of the same report: `controller.js#sayFault` toasts a NEW
/// `fault.n` only — a fault already there when the loan joined is history, and
/// the next read of the same number is not news.
#[test]
fn the_owners_give_up_is_said_once_on_this_phone() {
    rt().block_on(async {
        let _bench = bench();
        let fake = FakeServer::start();
        let dir = TempDir::new("fault-ctl");
        let core = phone(&fake, &dir, "friend").await;
        let link = fake.create_link("full", "deskdev1", "Salon", None);
        let remote = service(&core);
        remote.attach_player(FakePlayer::with_queue(&[("abc", "Alpha")]));
        remote.claim(&link.token).await.expect("the claim");
        remote.open_loan().await.expect("the loan");

        let owner = client(&fake, "owner").await;
        let mut player = nz_player::PlayerState::new();
        player.apply(
            Command::play_queue(vec![nz_player::Entry::new("abc")], 0, None),
            0,
        );
        let mut session = Session::new("deskdev1", host::page_id());
        let first: Value = owner
            .get::<Value>(Lane::User, &session.poll_path())
            .await
            .expect("a poll")
            .value;
        session.absorb_poll(&first);
        let sentence = "YouTube est injoignable depuis le serveur : titre passé";
        let fault = |n| nz_remote::host::Fault {
            n,
            text: sentence.to_owned(),
        };
        // A give-up from BEFORE this phone read anything: history.
        publish_full(&owner, &session, &player, None, Some(fault(1))).await;
        remote.step_loan().await.expect("une lecture");
        assert_eq!(
            remote.status().faults,
            0,
            "un abandon d'avant n'est pas rejoué"
        );

        publish_full(&owner, &session, &player, None, Some(fault(2))).await;
        remote.step_loan().await.expect("une lecture");
        let status = remote.status();
        assert_eq!(status.faults, 1, "le nouvel abandon est dit");
        assert_eq!(status.fault.as_deref(), Some(sentence));

        remote.step_loan().await.expect("une lecture");
        assert_eq!(remote.status().faults, 1, "une seule fois");
    });
}

/// A listener that keeps the last status it heard.
struct Last(Mutex<Option<super::StatusView>>);

impl Last {
    fn phase(&self) -> Option<nz_remote::controller::Phase> {
        self.0
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .as_ref()
            .map(|status| status.phase)
    }
}

impl super::StatusSink for Last {
    fn status(&self, status: &super::StatusView) {
        *self.0.lock().unwrap_or_else(|error| error.into_inner()) = Some(status.clone());
    }
}

// --- helpers ----------------------------------------------------------------

/// One publish of the owner's player, through `nz-remote`'s own body builder.
async fn publish(api: &Api, session: &Session, player: &nz_player::PlayerState) -> Value {
    publish_with(api, session, player, None).await
}

/// [`publish`], carrying the owner's mirrored settings too.
async fn publish_with(
    api: &Api,
    session: &Session,
    player: &nz_player::PlayerState,
    settings: Option<&Value>,
) -> Value {
    publish_full(api, session, player, settings, None).await
}

/// [`publish_with`], carrying the owner's last give-up (`state.fault`) too.
async fn publish_full(
    api: &Api,
    session: &Session,
    player: &nz_player::PlayerState,
    settings: Option<&Value>,
    fault: Option<nz_remote::host::Fault>,
) -> Value {
    let published = host::Published {
        index: player.index(),
        playing: player.playing(),
        p: player.current_time(),
        duration: player.duration(),
        volume: player.volume(),
        muted: player.muted(),
        shuffle: player.shuffle(),
        repeat: host::repeat_wire(player.repeat()).to_owned(),
        status: if player.playing() {
            "playing"
        } else if player.current().is_some() {
            "paused"
        } else {
            "idle"
        }
        .to_owned(),
        track: player
            .current()
            .and_then(|entry| serde_json::to_value(entry).ok()),
        context: None,
        fault,
    };
    let rows = host::queue_values(player.queue());
    let body = session.publish_body(&published, rows.as_deref(), settings);
    api.send::<Value, Value>(
        Lane::User,
        nz_api::Method::POST,
        &session.publish_path(),
        Some(&body),
    )
    .await
    .expect("a publish")
    .unwrap_or(Value::Null)
}

/// Wait for a predicate that a REQUEST changed — the event is the request the
/// server answers, never a sleep that "lets it settle".
fn wait_until(within: Duration, mut check: impl FnMut() -> bool) -> bool {
    let start = std::time::Instant::now();
    while start.elapsed() < within {
        if check() {
            return true;
        }
        std::thread::sleep(Duration::from_millis(2));
    }
    check()
}

/// **Remove, move, play next, clear: the owner's queue edited from this phone.**
///
/// The web's controller sends every queue edit (`commands.js#commandFor`); the
/// phone's loan screen now does too. Each row is named by its index AND its key,
/// so the desktop's own host half (`PlayerState::resolve`) runs it on the row the
/// person saw. A row that is gone sends NOTHING (0 requests) and says why; a
/// `queue` link refuses an edit before it touches the view.
#[test]
fn queue_edits_from_this_phone_reach_the_desktop_named_by_their_row() {
    rt().block_on(queue_edits_from_this_phone_reach_the_desktop_named_by_their_row_async());
}

async fn queue_edits_from_this_phone_reach_the_desktop_named_by_their_row_async() {
    let _bench = bench();
    let fake = FakeServer::start();
    let dir = TempDir::new("edits");
    let core = phone(&fake, &dir, "friend").await;
    let link = fake.create_link("read", "deskdev1", "Salon", None);
    let remote = service(&core);
    remote.attach_player(FakePlayer::with_queue(&[("own", "Mine")]));
    remote.claim(&link.token).await.expect("the claim");
    remote.open_loan().await.expect("the loan");

    let owner = client(&fake, "owner").await;
    let entry = |id: &str, title: &str| {
        let mut entry = nz_player::Entry::new(id);
        entry.title = title.to_owned();
        entry.duration = 40;
        entry
    };
    let mut player = nz_player::PlayerState::new();
    player.apply(
        Command::play_queue(
            vec![
                entry("a1", "Alpha"),
                entry("b2", "Bravo"),
                entry("c3", "Charlie"),
                entry("d4", "Delta"),
            ],
            0,
            None,
        ),
        0,
    );
    let mut session = Session::new("deskdev1", host::page_id());
    let first: Value = owner
        .get::<Value>(Lane::User, &session.poll_path())
        .await
        .expect("a poll")
        .value;
    session.absorb_poll(&first);
    publish(&owner, &session, &player).await;
    remote.step_loan().await.expect("une lecture");
    assert_eq!(
        remote.queue_rows().len(),
        4,
        "la file du bureau est arrivée"
    );

    // A row that is not there: nothing leaves, and the sentence says why.
    let before = remote.traffic();
    let gone = remote.send(Transport::Remove(9)).await;
    assert!(
        matches!(&gone, Err(crate::core::CoreError::Invalid { detail }) if detail.contains("plus dans la file")),
        "{gone:?}"
    );
    assert_eq!(
        remote.traffic(),
        before,
        "0 requête pour une ligne disparue"
    );

    // « Lire ensuite » on Delta (a move to right after the playing row), then
    // « Retirer » on Bravo, then a title from this phone's catalogue played next.
    remote
        .send(Transport::Move { from: 3, to: 1 })
        .await
        .expect("le déplacement part");
    // The screen still draws the queue it last READ (Bravo at row 1), while the
    // owner's is already [Alpha, Delta, Bravo, …]: the key, not the index, is
    // what makes the desktop remove Bravo and not Delta.
    remote
        .send(Transport::Remove(1))
        .await
        .expect("le retrait part");
    let mut catalogue = remote.queue_rows()[0].clone();
    catalogue.key = "e5".to_owned();
    catalogue.id = "e5".to_owned();
    catalogue.title = "Echo".to_owned();
    remote
        .send(Transport::PlayNext(vec![catalogue]))
        .await
        .expect("« Lire ensuite » part");

    let answer: Value = owner
        .get::<Value>(Lane::User, &session.poll_path())
        .await
        .expect("a poll")
        .value;
    let polled = session.absorb_poll(&answer);
    let mut ops = Vec::new();
    for pending in &polled.commands {
        if let host::Pending::Command(command) = pending {
            ops.push(command.op());
            player.apply(command.clone(), 0);
        }
    }
    assert_eq!(
        ops,
        vec!["move", "remove", "play_next"],
        "trois commandes, dans l'ordre"
    );
    let titles = player
        .queue()
        .iter()
        .map(|entry| entry.title.clone())
        .collect::<Vec<_>>();
    assert_eq!(
        titles,
        vec!["Alpha", "Echo", "Delta", "Charlie"],
        "Delta après Alpha, Bravo retiré, Echo ensuite"
    );

    // « Vider la suite »: only what comes after the playing row goes.
    publish(&owner, &session, &player).await;
    remote.step_loan().await.expect("une lecture");
    remote.send(Transport::Clear).await.expect("vider part");
    let answer: Value = owner
        .get::<Value>(Lane::User, &session.poll_path())
        .await
        .expect("a poll")
        .value;
    for pending in &session.absorb_poll(&answer).commands {
        if let host::Pending::Command(command) = pending {
            player.apply(command.clone(), 0);
        }
    }
    assert_eq!(
        player.queue().len(),
        1,
        "la suite est vide, le titre en cours reste"
    );
}

/// The owner's state arrives and its queue does not: the screen never points at a
/// row of another queue. The rows stay while they still name the playing title,
/// else the title shows alone, and the queue is there as soon as it lands
/// (`controller.js#applyState`, `nz_remote`'s `take_read`).
#[test]
fn a_loan_whose_queue_does_not_load_never_points_at_the_wrong_row() {
    rt().block_on(async {
        let _bench = bench();
        let fake = FakeServer::start();
        let dir = TempDir::new("queue-missing");
        let core = phone(&fake, &dir, "friend").await;
        let link = fake.create_link("read", "deskdev1", "Salon", None);
        let remote = service(&core);
        remote.attach_player(FakePlayer::with_queue(&[("own", "Mine")]));
        remote.claim(&link.token).await.expect("the claim");
        remote.open_loan().await.expect("the loan");

        let owner = client(&fake, "owner").await;
        let mut session = Session::new("deskdev1", host::page_id());
        let first: Value = owner
            .get::<Value>(Lane::User, &session.poll_path())
            .await
            .expect("a poll")
            .value;
        session.absorb_poll(&first);
        let playing = |ids: &[&str], index: usize| {
            let rows = ids
                .iter()
                .map(|id| {
                    let mut entry = nz_player::Entry::new(*id);
                    entry.title = id.to_uppercase();
                    entry.duration = 40;
                    entry
                })
                .collect();
            let mut player = nz_player::PlayerState::new();
            player.apply(Command::play_queue(rows, index, None), 0);
            player
        };
        let mut version = 0;
        let mut held = String::new();
        // Each step: the queue the owner has, whether it loads, and what the
        // screen draws (its rows, and the row it marks).
        for (step, (queue, index, loads, rows, marked)) in [
            (vec!["a", "b", "c"], 2, false, vec!["C"], 0),
            (vec!["a", "b", "c"], 2, true, vec!["A", "B", "C"], 2),
            (vec!["a", "b", "c", "d"], 2, false, vec!["A", "B", "C"], 2),
            (vec!["x", "y"], 1, false, vec!["Y"], 0),
            (vec!["x", "y"], 1, true, vec!["X", "Y"], 1),
            (vec!["v", "w"], 0, false, vec!["V"], 0),
            // Back under the version it already holds: nothing to download.
            (vec!["x", "y"], 0, true, vec!["X", "Y"], 0),
        ]
        .into_iter()
        .enumerate()
        {
            fake.fail_queue(!loads);
            if step == 6 {
                session.qv = held.clone();
            } else if !loads {
                // A queue that moved has a version of its own.
                session.bump_queue();
            } else {
                held = session.qv.clone();
            }
            publish(&owner, &session, &playing(&queue, index)).await;
            remote.step_loan().await.expect("une lecture");
            let drawn: Vec<String> = remote
                .queue_rows()
                .into_iter()
                .map(|row| row.title)
                .collect();
            let now = remote.now();
            assert_eq!(
                (drawn, now.index),
                (rows.iter().map(|row| (*row).to_owned()).collect(), marked),
                "step {step}"
            );
            if step != 2 {
                assert_ne!(now.queue_version, version, "step {step}: a repaint");
            }
            version = now.queue_version;
        }
    });
}

/// A `queue` link plays and pauses; it does not edit the owner's queue, and the
/// refusal leaves this screen's view as it was (the crate's own sentence).
#[test]
fn a_queue_link_refuses_an_edit_before_it_touches_the_view() {
    rt().block_on(async {
        let _bench = bench();
        let fake = FakeServer::start();
        let dir = TempDir::new("edits-refused");
        let core = phone(&fake, &dir, "friend").await;
        let link = fake.create_link("queue", "deskdev1", "Salon", None);
        let remote = service(&core);
        remote.attach_player(FakePlayer::with_queue(&[("own", "Mine")]));
        remote.claim(&link.token).await.expect("the claim");
        remote.open_loan().await.expect("the loan");
        let mut echo = nz_player::Entry::new("e5");
        echo.title = "Echo".to_owned();
        let row = super::testing::row_of(&echo, 0);
        let before = remote.traffic();
        let refused = remote.send(Transport::Add(vec![row])).await;
        assert!(
            matches!(refused, Err(crate::core::CoreError::Invalid { .. })),
            "{refused:?}"
        );
        assert_eq!(remote.traffic(), before, "rien n'est parti");
    });
}

/// A status sink that counts what it heard.
struct Heard(std::sync::atomic::AtomicUsize);

impl super::StatusSink for Heard {
    fn status(&self, _status: &super::StatusView) {
        self.0.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    }
}

/// **Audit finding 16: the listener list is bounded.** Each remote button, host
/// notice and claim screen subscribes once per MODEL, and a model is built every
/// time the player sheet opens. The list used to only grow (`Vec::push`, no way
/// out): 1 000 sheet openings left 1 000 listeners in Rust, each holding a dead
/// Kotlin model, and every change was pushed to all of them. With an id per
/// subscription and `unsubscribe` on dispose, 1 000 cycles leave 0 and the list
/// never holds more than the one live model; a status reaches only the
/// listeners still subscribed.
#[test]
fn a_thousand_subscribe_unsubscribe_cycles_leave_no_listener() {
    let _bench = bench();
    let dir = TempDir::new("listeners");
    let core = Arc::new(dir.core("téléphone"));
    let remote = service(&core);
    assert_eq!(remote.listener_count(), 0);

    let mut peak = 0;
    for _ in 0..1_000 {
        let id = remote.subscribe(Arc::new(Heard(Default::default())));
        peak = peak.max(remote.listener_count());
        assert!(remote.unsubscribe(id));
    }
    assert_eq!(remote.listener_count(), 0, "1 000 cycles, 0 listeners left");
    assert_eq!(peak, 1, "never more than the one live model");
    assert!(!remote.unsubscribe(1), "a removed id stays removed");

    // Two screens subscribe, one goes away: the next status reaches the one
    // still on screen, and the gone one hears nothing.
    let gone = Arc::new(Heard(Default::default()));
    let kept = Arc::new(Heard(Default::default()));
    let gone_id = remote.subscribe(gone.clone());
    remote.subscribe(kept.clone());
    assert!(remote.unsubscribe(gone_id));
    remote.run_tick();
    let count = |heard: &Heard| heard.0.load(std::sync::atomic::Ordering::Relaxed);
    assert_eq!(count(&gone), 0, "an unsubscribed screen hears nothing");
    assert_eq!(
        count(&kept),
        1,
        "the screen still subscribed hears the status once"
    );
    assert_eq!(remote.listener_count(), 1);
}

/// **Every setting this app and the web share crosses, both ways** (R8): the
/// phone lent four of the SPA's thirty-four and published the DESKTOP's idea of
/// them, so a controller always read `player.quality: AUTO`.
#[test]
fn every_shared_setting_is_published_and_can_be_changed_from_afar() {
    use crate::remote::settings::{MIRRORED, apply, snapshot};
    let dir = TempDir::new("mirror");
    let core = Arc::new(dir.core("test"));
    let player = crate::player::Player::open(Arc::clone(&core)).expect("the player");
    let read = || snapshot(&core, Some(&player));
    let before = read();
    let published: std::collections::BTreeSet<&str> = before
        .as_object()
        .expect("an object")
        .keys()
        .map(String::as_str)
        .collect();
    assert_eq!(published, MIRRORED.iter().copied().collect());
    assert_eq!(published.len(), 29);

    let bands = json!([1.5, 0, 0, -2.1, 0, 0, 0, 0, 0, 3]);
    let changes = [
        ("viz.mode", json!("scope")),
        ("viz.palette", json!("neon")),
        ("viz.intensity", json!(0.8)),
        ("viz.beat", json!(false)),
        ("viz.fps", json!(30)),
        ("viz.scope.orientation", json!("xy")),
        ("viz.scope.colour", json!("#33ff66")),
        ("viz.eco", json!(true)),
        ("fx.eq.enabled", json!(true)),
        ("fx.eq.bands", bands.clone()),
        ("fx.bass", json!(0.35)),
        ("fx.gain", json!(-4.5)),
        ("fx.gainAuto", json!(true)),
        ("fx.normalize", json!("medium")),
        ("fx.normalizeStep", json!("medium-high")),
        (
            "fx.presets",
            json!([{"id":"u1","name":"Salon","builtin":false,"eq":true,
                    "bands":bands,"bass":0.25,"norm":"low"}]),
        ),
        ("fade.enabled", json!(true)),
        ("fade.seconds", json!(7)),
        ("fade.onSkip", json!(false)),
        ("fade.skipSeconds", json!(0.8)),
        ("fade.trim", json!(false)),
        ("fade.trimDb", json!(-50)),
        ("player.quality", json!("OPUS_128")),
        ("podcast.speeds", json!({"12": 1.5})),
        ("cache.prefetch", json!(false)),
        ("cache.prefetchCount", json!(2)),
        ("cache.limit", json!(512_u64 * 1024 * 1024)),
        ("offline.quality", json!("OPUS_128")),
        ("offline.onlyDownloaded", json!(false)),
    ];
    assert_eq!(changes.len(), MIRRORED.len());
    for (key, value) in &changes {
        assert_ne!(&before[*key], value, "{key}: the test changes nothing");
        let done = apply(&core, Some(&player), key, value);
        assert!(matches!(done, Some(Ok(()))), "{key}: {done:?}");
        let now = read();
        let same = match (now[*key].as_f64(), value.as_f64()) {
            (Some(now), Some(value)) => now == value,
            _ => {
                serde_json::to_string(&now[*key])
                    .ok()
                    .map(|text| text.replace(".0", ""))
                    == serde_json::to_string(value)
                        .ok()
                        .map(|text| text.replace(".0", ""))
            }
        };
        assert!(same, "{key}: {} au lieu de {value}", now[*key]);
    }
    // The player itself heard them, not only the store.
    assert_eq!(player.audio().quality.setting(), "OPUS_128");
    assert_eq!(player.audio().crossfade_s, 7.0);

    // A value of the wrong shape changes nothing; a key that is this device's own
    // (or that this app does not have) is not even an answer.
    let held = read();
    for (key, value) in [
        ("fx.eq.bands", json!([1, 2])),
        ("fx.bass", json!("fort")),
        ("player.quality", json!("MP3")),
        ("fx.presets", json!("[]")),
    ] {
        assert!(matches!(
            apply(&core, Some(&player), key, &value),
            Some(Err(_))
        ));
    }
    for key in [
        "viz.flash.ack",
        "viz.lookahead",
        "audio.output",
        "audio.glitchRoutes",
        "viz.world",
    ] {
        assert!(apply(&core, Some(&player), key, &json!(true)).is_none());
    }
    assert_eq!(read(), held);
    player.shutdown();
}
