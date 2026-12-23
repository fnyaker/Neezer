//! **The queue belongs to an account** (`core/account.rs`), and so does every
//! choice kept under one key for the whole device.

use super::latest::{asked, hear, keys, play, pump_while, sounds};
use super::*;
use crate::core::SessionEvent;
use crate::player::{Command, PlayState};

fn wait<T>(future: impl std::future::Future<Output = T>) -> T {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("a runtime")
        .block_on(future)
}

fn bench_of(dir: &TempDir) -> Bench {
    let bench = Bench::start();
    let noise = Fixture::Noise45.write(dir.path());
    for id in ["a", "b", "c", "x"] {
        bench.track(id, &noise);
    }
    bench
}

/// `bench` heard « b » at 12 s of `a, b, c`, and it is on the disk.
fn heard(player: &Player, sink: &mut nz_audio::ExternalSink) {
    player.command(play(&["a", "b", "c"]), 1);
    pump_while(sink, "« a » heard", || sounds(player, "a"));
    player.command(Command::Next, 2);
    pump_while(sink, "« b » heard", || sounds(player, "b"));
    player.command(Command::Seek { s: 12.0 }, 3);
    pump_while(sink, "the seek heard", || {
        player.position().position_s > 12.1
    });
}

fn saved(core: &Core) -> usize {
    core.cache()
        .queue()
        .load::<nz_player::Entry>()
        .ok()
        .flatten()
        .map_or(0, |saved| saved.entries.len())
}

/// Nothing of the queue anywhere a screen, the lock screen or the home reads.
fn assert_empty(core: &Core, player: &Player, who: &str) {
    assert_eq!(keys(player), Vec::<String>::new(), "{who}: the queue");
    let snapshot = player.snapshot();
    assert!(snapshot.current.is_none(), "{who}: the mini player");
    assert!(
        snapshot.state != PlayState::Playing,
        "{who}: it still plays"
    );
    assert_eq!(player.position().position_s, 0.0, "{who}: the bar");
    assert!(core.home_resume().is_none(), "{who}: « Reprendre »");
}

const CHOICES: &[&str] = &[
    "actions.last-playlist",
    "actions.last-playlist.at",
    "flow.energy",
    "flow.styles",
    "discover.level",
    "flow.session",
    "party.name",
];

fn choose(core: &Core) {
    for key in CHOICES {
        core.cache().kv().set(key, &1).expect("chosen");
    }
}

fn chosen(core: &Core) -> Vec<&'static str> {
    let has = |key: &&&str| core.cache().kv().get::<u32>(key).is_some();
    CHOICES.iter().filter(has).copied().collect()
}

/// Old code: `b` signed in over `a, b, c`, still playing, and « Reprendre »
/// offered it.
#[test]
fn a_sign_out_leaves_nothing_to_the_next_person() {
    // A real logout stops the process's one LAN node: not another test's.
    let _one = crate::lan::tests::only_one();
    let dir = TempDir::new("account-out");
    let bench = bench_of(&dir);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    heard(&player, &mut sink);
    choose(&core);
    // What the shell draws at the first word it gets of the sign-out.
    let (sender, seen) = std::sync::mpsc::channel();
    core.subscribe_session(Arc::new(Watch {
        player: Arc::clone(&player),
        sender,
    }));

    // A radio they asked for, whose answer comes to the next person.
    bench.radio(&["r1", "r2"]);
    let radio = bench.hold("/api/radio/track/a");
    let seed = track_ref_of("a", 45);
    player.command(Command::StartTrackRadio { seed }, 4);
    pump_while(&mut sink, "the radio asked", || {
        asked(&bench, "/api/radio/track/a") == 1
    });
    wait(core.logout()).expect("signed out");
    assert_eq!(seen.recv().expect("an event"), 0, "drawn at the sign-out");
    assert_empty(&core, &player, "signed out");
    assert_eq!(saved(&core), 0, "the disk");
    assert_eq!(chosen(&core), Vec::<&str>::new());

    wait(core.login("autre", "Autre1")).expect("the other signs in");
    assert_empty(&core, &player, "the other");
    radio.open();
    // And their own queue is theirs.
    player.command(play(&["x"]), 5);
    pump_while(&mut sink, "« x » heard", || sounds(&player, "x"));
    pump_while(&mut sink, "« x » saved", || saved(&core) > 0);
    // (What follows « x » is its own top-up.)
    assert_eq!(keys(&player)[0], "x");
    player.shutdown();
}

struct Watch {
    player: Arc<Player>,
    sender: std::sync::mpsc::Sender<usize>,
}

impl crate::core::SessionSink for Watch {
    fn publish(&self, _: SessionEvent) {
        let _ = self.sender.send(keys(&self.player).len());
    }
}

/// Old code: the queue stayed in memory, for whoever came next.
#[test]
fn an_expired_session_gives_the_queue_back_to_the_same_person_only() {
    let dir = TempDir::new("account-expired");
    let bench = bench_of(&dir);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    wait(core.restore()).expect("confirmed");
    heard(&player, &mut sink);
    choose(&core);
    let expire = || {
        bench.state.expired.store(true, Ordering::SeqCst);
        wait(core.restore()).expect_err("the session is over");
        assert_empty(&core, &player, "expired");
        assert_eq!(saved(&core), 3, "kept on the disk");
        assert_eq!(chosen(&core), CHOICES);
    };

    expire();
    wait(core.login("bench", "Bench1")).expect("the same person");
    assert_eq!(keys(&player), ["a", "b", "c"]);
    let back = player.snapshot();
    assert_eq!(back.current.map(|row| row.key), Some("b".to_owned()));
    assert!(back.state != PlayState::Playing, "it waits for a press");
    let at = player.position().position_s;
    assert!((12.0..14.0).contains(&at), "given back at {at:.1} s");
    player.command(Command::Play, 5);
    pump_while(&mut sink, "« b » heard from there", || {
        player.engine.position_of("b").is_some_and(|at| at > 12.0)
    });

    expire();
    wait(core.login("autre", "Autre1")).expect("another person");
    assert_empty(&core, &player, "the other");
    assert_eq!(saved(&core), 0, "purged");
    assert_eq!(chosen(&core), Vec::<&str>::new());
    player.shutdown();
}

/// Old code: the first server's queue played on under the second.
#[test]
fn another_server_is_another_account() {
    // A real logout stops the process's one LAN node: not another test's.
    let _one = crate::lan::tests::only_one();
    let dir = TempDir::new("account-server");
    let (bench, second) = (bench_of(&dir), bench_of(&dir));
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    heard(&player, &mut sink);
    wait(core.set_server(second.base())).expect("the second server");
    assert_empty(&core, &player, "the second server");
    // The same id there is somebody else.
    wait(core.login("bench", "Bench1")).expect("signed in");
    assert_empty(&core, &player, "its account");
    assert_eq!(saved(&core), 0);
    player.shutdown();
}

/// An install from before this rule: no name on the queue, one in
/// `session.me`. Then the same launch, with no link at all, once their cookie
/// is gone and another person signs in.
#[test]
fn a_queue_with_no_owner_is_the_person_kept_on_the_device() {
    let dir = TempDir::new("account-upgrade");
    let bench = bench_of(&dir);
    {
        let (core, player) = core_and_player(&dir, bench.base());
        let (_, mut sink) = player.take_sink().expect("the sink");
        heard(&player, &mut sink);
        choose(&core);
        core.cache()
            .kv()
            .set(
                "nowplaying.podcast_speeds",
                &serde_json::json!({"show": 1.5}),
            )
            .expect("the shared map of an older build");
        player.shutdown();
        core.cache().kv().delete("account.last").expect("older");
    }
    // Launched with no link: theirs at once, in the player and on the home.
    let core = Arc::new(dir.core());
    core.set_network(crate::core::NetworkState::None);
    let player = Player::open(Arc::clone(&core)).expect("opened");
    // « b » is not on the device: it fails to open, and stays the one.
    let (_, mut sink) = player.take_sink().expect("the sink");
    pump_while(&mut sink, "« b » refused by the dead link", || {
        player.snapshot().error.is_some()
    });
    assert_eq!(keys(&player), ["a", "b", "c"]);
    assert_eq!(player.snapshot().index, Some(1));
    assert_eq!(
        core.home_resume().map(|card| card.key),
        Some("b".to_owned())
    );
    assert_eq!(core.podcast_speed("show"), 1.5);
    assert_eq!(chosen(&core), CHOICES);
    player.shutdown();
    drop((player, core));

    // Their cookie is gone: nobody sees it, and it waits.
    std::fs::remove_file(dir.path().join("data/session.json")).expect("no cookie");
    let core = Arc::new(dir.core());
    let player = Player::open(Arc::clone(&core)).expect("opened");
    assert_empty(&core, &player, "nobody");
    assert_eq!(saved(&core), 3, "kept");
    wait(core.login("autre", "Autre1")).expect("another person");
    assert_empty(&core, &player, "the other");
    assert_eq!(saved(&core), 0, "purged");
    assert_eq!(core.podcast_speed("show"), 1.0);
    player.shutdown();
}

/// Old code: the listen of what the first person heard was posted under the
/// second one's session, when they changed title.
#[test]
fn a_listen_of_one_person_is_never_sent_as_the_next() {
    // A real logout stops the process's one LAN node: not another test's.
    let _one = crate::lan::tests::only_one();
    let dir = TempDir::new("account-listen");
    let bench = bench_of(&dir);
    let (core, player) = core_and_player(&dir, bench.base());
    let (_, mut sink) = player.take_sink().expect("the sink");
    player.command(play(&["a", "b"]), 1);
    hear(&mut sink, "« a » heard long enough to count", || {
        player.engine.position_of("a").is_some_and(|at| at > 6.0)
    });
    wait(core.logout()).expect("signed out");
    wait(core.login("autre", "Autre1")).expect("the other signs in");
    player.command(play(&["x", "c"]), 2);
    hear(&mut sink, "« x » heard", || {
        player.engine.position_of("x").is_some_and(|at| at > 6.0)
    });
    player.command(Command::Next, 3);
    pump_while(&mut sink, "a listen sent", || !bench.listens().is_empty());
    let sent: Vec<String> = bench
        .listens()
        .iter()
        .map(|body| serde_json::from_str::<nz_model::ListenPayload>(body).expect("json"))
        .map(|listen| listen.id.to_string())
        .collect();
    assert_eq!(sent, ["x"], "« a » sent as the other person");
    player.shutdown();
}
