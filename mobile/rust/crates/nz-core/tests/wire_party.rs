//! **The listen party, hosted and joined by the phone: the phone sends what the
//! web page sends.** Each step runs what the native screens do for one action
//! (`PartyModel` → `nz_core::party::Party`: `host`, `leave`, `join`) against
//! the real server, and asserts the server's own log of the requests equals the
//! web page's recording of the same action (`webapp/test/wire/contracts/party/
//! *.json`, made by `run.mjs` from `components/PartySheet.svelte`,
//! `routes/Party.svelte`; docs/parity/08-party-remote-misc.md P1, P6, P9, P11,
//! P15).
//!
//! The seed is the recorder's plus `--party-ids` (the party's ids numbered, so
//! hex, so compared by shape). The contracts leave out the clock probes and the
//! guest's once-a-second poll (their count is the run's timing); the poll's
//! query is asserted here against the web's rule instead.
//!
//! ONE test, in order: the party service and the host service are the
//! process's own (`party::attach`, `nz_party::Host`), bound to the first core —
//! the phone has exactly one — so a second test in this binary would share them.

mod common;

use std::sync::Arc;
use std::time::{Duration, Instant};

use common::{Bench, Wire};
use nz_core::party;
use nz_core::player::Player;

/// The requests since `mark`, until `pred` holds for one of them (bounded: the
/// deadline only bounds a hang, every wait is on the server's own log).
fn wait_for(bench: &Bench, mark: usize, what: &str, pred: impl Fn(&Wire) -> bool) -> Wire {
    let deadline = Instant::now() + Duration::from_secs(30);
    loop {
        if let Some(line) = bench
            .wire_since(mark, 0)
            .into_iter()
            .find(|line| pred(line))
        {
            return line;
        }
        assert!(
            Instant::now() < deadline,
            "{what} never reached the server: {:?}",
            bench
                .wire_since(mark, 0)
                .iter()
                .map(|line| format!("{} {}", line.m, line.p))
                .collect::<Vec<_>>()
        );
        std::thread::sleep(Duration::from_millis(20));
    }
}

#[test]
fn the_phone_hosts_and_joins_the_party_as_the_web_does() {
    let bench = Bench::start(&["--party-ids"]);
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("a runtime");
    let (core, dir) = runtime.block_on(bench.device("bench", "party"));
    let core = Arc::new(core);
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let party = party::attach(&core, Some(Arc::clone(&player)));

    // --- « Démarrer la party »: the POST, then — nothing plays — the idle
    // line `{track: null, playing: false}` once the clock knows the server.
    let mark = bench.wire_mark();
    let link = runtime.block_on(party.host()).expect("the party starts");
    assert!(
        link.ends_with("/party/00000000000000000000000000000001"),
        "{link}"
    );
    bench.assert_wire(mark, "party/start");
    println!("MEASURE party/start: 2 requests (POST /party, POST /state idle), clock probes aside");

    // --- the heartbeat, ten seconds after the last line: `{hb: 1}` ALONE. The
    // body this phone used to send named `track` (null) and cleared the title
    // on every guest's screen.
    let mark = bench.wire_mark();
    let since = Instant::now();
    bench.assert_wire(mark, "party/heartbeat");
    let beat = wait_for(&bench, mark, "the heartbeat", |line| {
        line.m == "POST" && line.p.ends_with("/state")
    });
    assert_eq!(beat.b, serde_json::json!(["hb"]), "a heartbeat is hb alone");
    println!(
        "MEASURE party/heartbeat: 1 request, body keys {}, {:.1} s after the mark",
        beat.b,
        since.elapsed().as_secs_f64()
    );

    // --- the server forgets the party (a restart): the refused heartbeat takes
    // the SAME id back, and the line goes out again.
    let owner = core.api().expect("a client");
    let id = link.rsplit('/').next().expect("an id").to_owned();
    runtime.block_on(owner.party_end(&id)).expect("forgotten");
    let mark = bench.wire_mark();
    bench.assert_wire(mark, "party/recover");

    // --- the app is killed, the server forgets, the app comes back: the link
    // the guests hold works again. It used to ask `/party/mine` and stop there.
    party.stop();
    runtime.block_on(owner.party_end(&id)).expect("forgotten");
    let mark = bench.wire_mark();
    let back = runtime.block_on(party.resume()).expect("a relaunch");
    assert_eq!(back.as_deref(), Some(link.as_str()), "the same link");
    bench.assert_wire(mark, "party/resume");
    println!("MEASURE party/resume: 3 requests (GET mine, POST /party resume, POST /state)");

    // --- « Terminer la party »: ONE DELETE, no body.
    let mark = bench.wire_mark();
    runtime.block_on(party.leave()).expect("the party ends");
    bench.assert_wire(mark, "party/end");
    println!("MEASURE party/end: 1 request (DELETE)");

    // --- a guest: the owner's party made by a second client (the fixture, as
    // `party.mjs#openAsGuest` does it), a paused title on it, and the landing
    // card read BEFORE the mark, as the web's `goto` is.
    let api = core.api().expect("a client");
    let pid = runtime.block_on(async {
        let started = api.party_start(None).await.expect("the fixture's party");
        let favorites = core.favorites().await.expect("the favourites");
        let first = favorites.first().expect("a favourite to publish").clone();
        let state = api
            .party_state(&started.id, None, None, None)
            .await
            .expect("the server's clock");
        let line = nz_model::PartyPublish {
            track: Some(nz_model::PartyTrack {
                id: first.id.clone(),
                title: first.title.clone(),
                duration: 180.0,
                ..nz_model::PartyTrack::default()
            }),
            playing: false,
            t: state.now,
            p: 42.5,
            norm: "off".to_owned(),
            ..nz_model::PartyPublish::default()
        };
        api.party_publish(&started.id, &line)
            .await
            .expect("the fixture's line");
        let card = party
            .peek(&started.id)
            .await
            .expect("the card")
            .expect("a live party");
        assert_eq!(
            card.track.as_ref().map(|track| track.title.as_str()),
            Some(first.title.as_str()),
            "the card names the host's title"
        );
        started.id
    });

    // « Rejoindre l'écoute », a poll that carries the seat, « Quitter ».
    let mark = bench.wire_mark();
    let view = runtime
        .block_on(party.join(&pid, "Salon"))
        .expect("the seat");
    let seated = wait_for(&bench, mark, "a poll with the seat", |line| {
        line.m == "GET" && line.p == format!("/api/party/{pid}") && line.q.contains_key("l")
    });
    // The contract leaves the poll out (`/api/party/{id}$`), and a second read
    // of the card has the poll's path: the web asks nothing before the seat
    // (`guest.js#joinParty`), so neither does the phone.
    let before_seat: Vec<String> = bench
        .wire_since(mark, 0)
        .into_iter()
        .take_while(|line| !(line.m == "POST" && line.p.ends_with("/join")))
        .filter(|line| !line.p.ends_with("/clock"))
        .map(|line| format!("{} {} {:?}", line.m, line.p, line.q))
        .collect();
    assert!(
        before_seat.is_empty(),
        "the seat is the first request of « Rejoindre », as on the web: {before_seat:?}"
    );
    // The poll's query, the web's rule (`guest.js#poll`): `l` once seated, `q`
    // once the clock has an estimate, `st` once the engine runs.
    let keys: Vec<&String> = seated.q.keys().collect();
    println!("MEASURE party poll query keys: {keys:?}");
    assert!(
        seated
            .q
            .keys()
            .all(|key| ["l", "q", "st"].contains(&key.as_str())),
        "{keys:?}"
    );
    // The guest names the host's title: the heartbeat no longer clears it.
    let deadline = Instant::now() + Duration::from_secs(10);
    while party.view().track.is_none() && Instant::now() < deadline {
        std::thread::sleep(Duration::from_millis(20));
    }
    let titled = party.view().track.map(|track| track.title);
    assert!(
        titled.is_some(),
        "the guest shows the title: {:?}",
        party.view()
    );
    println!(
        "MEASURE party guest: phase {:?} → title {:?}",
        view.phase, titled
    );
    runtime.block_on(party.leave()).expect("leaving");
    bench.assert_wire(mark, "party/join-leave");
    println!(
        "MEASURE party/join-leave: 2 requests (POST /join, POST /leave), polls and clock aside"
    );

    party.shutdown();
    player.shutdown();
    drop(runtime);
    let _ = std::fs::remove_dir_all(dir);
}

/// An idle player, as the phone's is with nothing queued: what the lent
/// player's tick reads every 120 ms (`HostPlayer`, `nz-ffi/src/remote.rs`).
struct IdlePlayer;

impl nz_core::remote::host::HostPlayer for IdlePlayer {
    fn now(&self) -> nz_core::remote::host::HostNow {
        nz_core::remote::host::HostNow {
            index: -1,
            volume: 1.0,
            repeat: "off".to_owned(),
            ..nz_core::remote::host::HostNow::default()
        }
    }
    fn queue_rows(&self) -> Vec<nz_core::lists::Row> {
        Vec::new()
    }
    fn queue_version(&self) -> u64 {
        1
    }
    fn apply(&self, _commands: &[nz_core::player::Command]) {}
}

/// **Lending the phone's player** (`RemoteModel` → `nz_core::remote::Remote`):
/// the sheet's list, « Créer le lien », the lent player sitting idle for six
/// seconds, the sheet again, « Tout couper » — against the web's recording
/// `remote/lend-cut` (R7, R9, R10, R12). The lent player publishes ONCE: its
/// tick hands a state over every 120 ms, and each one used to be marked due —
/// a POST on every poll.
#[test]
fn the_phone_lends_its_player_as_the_web_does() {
    const DEVICE: &str = "0123456789abcdef01";
    let bench = Bench::start(&[]);
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("a runtime");
    let (core, dir) = runtime.block_on(bench.device("bench", "lend"));
    let core = Arc::new(core);
    // `remote.mjs` pins the page's `remote.device` the same way.
    core.cache()
        .kv()
        .set("remote.device", &DEVICE.to_owned())
        .expect("the device id");
    let remote = nz_core::remote::Remote::start(Arc::clone(&core));
    remote.attach_player(Arc::new(IdlePlayer));
    assert_eq!(remote.device(), DEVICE);
    // The web read the list at its login (`hoststate.js#initRemoteHost`), which
    // is why its sheet's read revalidates: the same read, before the mark.
    runtime.block_on(remote.links()).expect("the list");

    let mark = bench.wire_mark();
    let started = Instant::now();
    runtime.block_on(async {
        remote.links().await.expect("the sheet's list");
        remote
            .create_link("queue", "1d", None)
            .await
            .expect("the link");
        remote.start_host().await.expect("the lent player answers");
    });
    let host_path = format!("/api/remote/host/{DEVICE}");
    wait_for(&bench, mark, "the lent player's first publish", |line| {
        line.m == "POST" && line.p == host_path
    });
    // The idle window the web's action sits through (`remote.mjs`, 6 s).
    std::thread::sleep(Duration::from_secs(6));
    runtime.block_on(async {
        remote.links().await.expect("the sheet's list again");
        remote.revoke_all().await.expect("everything cut");
    });
    let lines = bench.wire_since(mark, 0);
    let publishes = lines
        .iter()
        .filter(|line| line.m == "POST" && line.p == host_path)
        .count();
    let polls = lines
        .iter()
        .filter(|line| line.p.ends_with("/poll"))
        .count();
    println!(
        "MEASURE remote/lend-cut: {publishes} publish(es), {polls} polls in {:.1} s lent",
        started.elapsed().as_secs_f64()
    );
    bench.assert_wire(mark, "remote/lend-cut");
    assert!(!remote.host_running(), "the loops stopped with the cut");

    remote.shutdown();
    drop(runtime);
    let _ = std::fs::remove_dir_all(dir);
}

/// [R7] A long queue is published gzipped (`nz-api`, `client.rs#zipped`): the REAL
/// server inflates it, and lacks nothing after it.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_long_queue_published_gzipped_is_read_by_the_server() {
    use serde_json::{Value, json};
    let bench = Bench::start(&[]);
    let (core, dir) = bench.device("bench", "phone").await;
    let api = core.api().expect("a client").with_tag("test.publish");
    let post = nz_api::Method::POST;
    let link = json!({ "level": "full", "device": "phone-gz-1", "device_name": "Phone" });
    api.send::<_, Value>(
        nz_api::Lane::User,
        post.clone(),
        "/remote/links",
        Some(&link),
    )
    .await
    .expect("a link: the server reads a publish only with one");
    let before: u64 = api.stats().iter().map(|tag| tag.bytes_out).sum();
    let queue: Vec<Value> = (0..1_000)
        .map(|i| json!({ "id": format!("{i}"), "title": format!("Titre {i}"), "duration": 200 }))
        .collect();
    let body = json!({ "chan": "", "qv": "q1", "sv": "", "ack": 0, "state": {}, "queue": queue });
    let answer = api
        .send::<_, Value>(
            nz_api::Lane::User,
            post,
            "/remote/host/phone-gz-1",
            Some(&body),
        )
        .await
        .expect("published")
        .expect("an answer");
    assert_eq!(answer["active"], true, "{answer}");
    assert_eq!(answer["need_queue"], false, "the queue was read: {answer}");
    let sent = api.stats().iter().map(|tag| tag.bytes_out).sum::<u64>() - before;
    let plain = body.to_string().len() as u64;
    println!("MEASURE published queue: {sent} bytes of {plain}");
    assert!(sent * 5 < plain, "gzipped: {sent} of {plain}");
    drop(api);
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
