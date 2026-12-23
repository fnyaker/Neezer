//! **« Appareils » and « Diffuser », on the real server.**
//!
//! A phone and a PC of ONE account. The PC is a raw client saying what
//! `webapp/src/lib/remote/here.js` and `host.js` say; the phone is this core.
//! What must hold: taking control sends the PC nothing and shows what IT plays;
//! what drives playback reaches it and nothing else does (a heart is one
//! request, to the server); it can take itself back; and what it changes on the
//! account (a playlist) reaches this phone while it is looked at.

mod common;

use std::sync::Arc;
use std::time::{Duration, Instant};

use common::Bench;
use nz_api::{Api, Lane, Method};
use nz_core::lists::Row;
use nz_core::player::{Command, Errand};
use nz_core::remote::{HostNow, HostPlayer, Remote, Transport};
use serde_json::{Value, json};

const PC: &str = "living-room-pc-0001";

/// The controller is ONE per process: the tests that drive take turns.
static DRIVING: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

/// A phone with nothing in its player.
struct Silent;

impl HostPlayer for Silent {
    fn now(&self) -> HostNow {
        HostNow {
            index: -1,
            status: "idle".to_owned(),
            repeat: "off".to_owned(),
            volume: 1.0,
            ..HostNow::default()
        }
    }

    fn queue_rows(&self) -> Vec<Row> {
        Vec::new()
    }

    fn queue_version(&self) -> u64 {
        1
    }

    fn apply(&self, _: &[Command]) {}
}

async fn ask(api: &Api, method: Method, path: &str, body: Option<Value>) -> Value {
    api.send::<Value, Value>(Lane::User, method, path, body.as_ref())
        .await
        .unwrap_or_else(|error| panic!("{path}: {error}"))
        .unwrap_or(Value::Null)
}

/// The PC says it is there, playing `title`.
async fn pc_here(pc: &Api, title: &str) -> Value {
    let track = json!({ "id": "11", "title": title, "display_artist": "Banc", "duration": 200 });
    let body = json!({
        "device": PC, "label": "PC du salon", "kind": "web", "playing": true,
        "p": 30, "duration": 200, "volume": 0.5, "track": track,
    });
    ask(pc, Method::POST, "/remote/here", Some(body)).await
}

async fn poll(pc: &Api) -> Value {
    ask(
        pc,
        Method::GET,
        &format!("/remote/host/{PC}/poll?since=0"),
        None,
    )
    .await
}

fn ops(polled: &Value) -> Vec<String> {
    polled["cmds"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|command| command["op"].as_str().map(str::to_owned))
        .collect()
}

/// Until `check` holds: an event of another task, bounded only so that a break
/// fails instead of hanging.
async fn until(what: &str, mut check: impl FnMut() -> bool) {
    let limit = Instant::now() + Duration::from_secs(120);
    while !check() {
        assert!(Instant::now() < limit, "never: {what}");
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn a_phone_drives_the_pc_of_its_own_account_on_the_real_server() {
    let _turn = DRIVING.lock().await;
    let bench = Bench::start(&["--admin-users", "1"]);
    let (core, dir) = bench.device("bench", "phone").await;
    let core = Arc::new(core);
    let pc = common::raw_client(&bench, "bench").await;
    let other = common::raw_client(&bench, "membre").await;
    let service = Remote::start(Arc::clone(&core));
    service.attach_player(Arc::new(Silent));
    service.set_label("Pixel");

    // Nobody else yet; then the PC opens, and is one row.
    assert_eq!(service.devices().await.expect("the list").rows, vec![]);
    pc_here(&pc, "Bravo").await;
    let rows = service.devices().await.expect("the list").rows;
    assert_eq!(rows.len(), 1);
    assert_eq!(
        (rows[0].name.as_str(), rows[0].title.as_str()),
        ("PC du salon", "Bravo")
    );
    assert!(rows[0].playing);

    // Taken: its title is on screen, and NOTHING waits for it.
    service.drive(PC, "PC du salon").await.expect("control");
    assert_eq!(service.driving().as_deref(), Some("PC du salon"));
    until("the PC's title on the phone", || {
        service
            .now()
            .track
            .is_some_and(|track| track.title == "Bravo")
    })
    .await;
    assert_eq!(pc_here(&pc, "Bravo").await["driven"], json!(true));
    let polled = poll(&pc).await;
    assert_eq!(ops(&polled), Vec::<String>::new());
    assert_eq!(polled["controllers"][0]["own"], json!(true));

    // The transport goes to the player…
    let mark = bench.wire_mark();
    service.send(Transport::Pause).await.expect("the pause");
    let limit = Instant::now() + Duration::from_secs(60);
    while ops(&poll(&pc).await) != ["pause"] {
        assert!(Instant::now() < limit, "the pause never reached the PC");
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    // …a heart to the server, and to nobody else.
    let small = core
        .playlist(&bench.small_playlist())
        .await
        .expect("a playlist");
    let key = small.rows[0].key.clone();
    core.set_track_favorite(&key, true)
        .await
        .expect("the heart");
    let wires = bench.wire_since(mark, 2);
    let commands = wires
        .iter()
        .filter(|wire| wire.p.contains("/remote/cmd"))
        .count();
    let hearts = wires
        .iter()
        .filter(|wire| wire.p.contains("/favorite"))
        .count();
    assert_eq!(
        (commands, hearts),
        (1, 1),
        "one action, one request: {wires:?}"
    );

    // Another account reaches neither the PC nor its state.
    let path = format!("/remote/state?device={PC}&from=friend-phone-01&attach=1");
    assert!(
        other
            .send::<Value, Value>(Lane::User, Method::GET, &path, None)
            .await
            .is_err()
    );

    // The person at the PC takes it back: the phone is its own player again.
    let path = format!("/remote/links?own=1&device={PC}");
    ask(&pc, Method::DELETE, &path, None).await;
    until("the phone let go", || service.driving().is_none()).await;

    // Taken again, and left by the phone this time.
    service
        .drive(PC, "PC du salon")
        .await
        .expect("control again");
    service.come_back().await.expect("back here");
    assert_eq!(service.driving(), None);
    assert_eq!(
        service.now().track,
        None,
        "nothing of the PC stays on screen"
    );

    service.shutdown();
    let _ = core.logout().await;
    let _ = std::fs::remove_dir_all(dir);
}

/// « File vidée » › « Annuler » while driving: the PC gets back what followed its
/// title, in the order its shuffle had, whatever the length, and only once.
#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn a_cleared_queue_goes_back_to_the_player_driven() {
    let _turn = DRIVING.lock().await;
    let bench = Bench::start(&[]);
    let (core, dir) = bench.device("bench", "phone").await;
    let core = Arc::new(core);
    let pc = common::raw_client(&bench, "bench").await;
    let service = Remote::start(Arc::clone(&core));
    service.attach_player(Arc::new(Silent));
    pc_here(&pc, "Bravo").await;
    service.drive(PC, "PC du salon").await.expect("control");

    // The PC, shuffled: 2 501 titles, the second one playing.
    let order: Vec<String> = (0..2_501)
        .map(|i| (1_000 + i * 7 % 2_501).to_string())
        .collect();
    let queue: Vec<Value> = order
        .iter()
        .map(|id| json!({ "id": id, "title": format!("T{id}"), "duration": 200 }))
        .collect();
    let chan = poll(&pc).await["chan"].clone();
    let publish = |qv: &str, ack: u64, queue: &[Value]| {
        json!({
            "chan": chan, "qv": qv, "sv": "s1", "ack": ack, "queue": queue, "settings": {},
            "state": { "index": 1, "playing": true, "p": 5, "duration": 200, "volume": 1.0,
                       "muted": false, "shuffle": true, "repeat": "off", "track": queue[1] },
        })
    };
    let path = format!("/remote/host/{PC}");
    ask(&pc, Method::POST, &path, Some(publish("q1", 0, &queue))).await;
    until("the PC's queue on the phone", || service.now().len == 2_501).await;

    service.errand(Errand::Clear);
    assert_eq!(service.now().len, 2);
    service.errand(Errand::UndoClear);
    service.errand(Errand::UndoClear);
    assert_eq!(service.now().len, 2_501, "shown at once");
    let limit = Instant::now() + Duration::from_secs(60);
    let polled = loop {
        let polled = poll(&pc).await;
        if ops(&polled).len() >= 3 {
            break polled;
        }
        assert!(Instant::now() < limit, "the PC never heard « Annuler »");
        tokio::time::sleep(Duration::from_millis(100)).await;
    };
    assert_eq!(
        ops(&polled),
        ["clear", "add", "add"],
        "at most 2 000 titles a command"
    );
    let back: Vec<&str> = polled["cmds"]
        .as_array()
        .into_iter()
        .flatten()
        .flat_map(|command| command["args"]["tracks"].as_array().into_iter().flatten())
        .filter_map(|track| track["id"].as_str())
        .collect();
    assert_eq!(back, order[2..]);

    // Cleared, then another list started there: nothing is grafted onto it.
    service.errand(Errand::Clear);
    let other = serde_json::from_value(json!({ "id": "9001", "title": "Autre", "duration": 9 }));
    let other = vec![other.expect("a title")];
    service.errand(Errand::Send(nz_player::Command::play_queue(other, 0, None)));
    service.errand(Errand::UndoClear);
    assert_eq!(service.now().len, 1);

    service.shutdown();
    let _ = core.logout().await;
    let _ = std::fs::remove_dir_all(dir);
}

/// Point 3: a playlist made on the PC reaches the phone in front, by its « here ».
#[tokio::test(flavor = "multi_thread", worker_threads = 3)]
async fn a_playlist_made_on_the_pc_reaches_the_phone_in_front() {
    let bench = Bench::start(&[]);
    let (core, dir) = bench.device("bench", "phone").await;
    let core = Arc::new(core);
    let pc = common::raw_client(&bench, "bench").await;
    core.set_foreground(true);
    let service = Remote::start(Arc::clone(&core));
    service.attach_player(Arc::new(Silent));
    pc_here(&pc, "Bravo").await;
    let mark = bench.wire_mark();
    service.start_here();
    let _ = bench.wire_since(mark, 1); // its first word was heard
    let before = service.elsewhere();
    ask(
        &pc,
        Method::POST,
        "/playlists",
        Some(json!({ "title": "Du PC" })),
    )
    .await;
    until("the change told to the phone", || {
        service.elsewhere() > before
    })
    .await;
    let listed = core.library_playlists().await.expect("the playlists");
    assert!(
        listed
            .playlists
            .iter()
            .any(|playlist| playlist.title == "Du PC")
    );

    service.shutdown();
    let _ = core.logout().await;
    let _ = std::fs::remove_dir_all(dir);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_screen_is_made_set_and_cut_on_the_real_server() {
    let bench = Bench::start(&[]);
    let (core, dir) = bench.device("bench", "phone").await;
    let service = Remote::start(Arc::new(core));

    let made = service.screen_create(None).await.expect("a screen");
    assert!(
        made.url.starts_with(&format!("{}/cast/", bench.base())),
        "{}",
        made.url
    );
    assert!(!made.online && !made.loaded);
    let set = service
        .screen_set(&made.id, Some("Télé"), Some("next"), Some("OPUS_128"))
        .await
        .expect("its settings");
    assert_eq!(
        (set.name.as_str(), set.view.as_str(), set.quality.as_str()),
        ("Télé", "next", "OPUS_128")
    );
    assert_eq!(service.screens().await.expect("the screens"), vec![set]);
    assert!(
        service.screen_create(Some("ZZZZZZ")).await.is_err(),
        "no television shows it"
    );
    service.screen_cut(&made.id).await.expect("cut");
    service
        .screen_cut(&made.id)
        .await
        .expect("cut twice is cut");
    assert_eq!(service.screens().await.expect("the screens"), vec![]);

    service.shutdown();
    let _ = std::fs::remove_dir_all(dir);
}
