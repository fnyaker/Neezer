//! **While another device is driven, this player plays nothing.** « Appareils »
//! (`remote/own.rs`): the screens of the app call the player as they always do,
//! and each command leaves for the other one, in the wire's own words; its own
//! queue stays where it was.

use nz_player::Command as Wire;

use super::latest::{keys, play};
use super::*;
use crate::player::{Command, Driver, Errand};

#[test]
fn every_command_leaves_for_the_player_driven_and_the_queue_here_stays() {
    let dir = TempDir::new("driver");
    let bench = Bench::start();
    let (_core, player) = core_and_player(&dir, bench.base());
    player.command(play(&["1", "2", "3"]), 0);
    player.command(Command::Pause, 0);
    let mine = keys(&player);

    let sent: Arc<Mutex<Vec<Errand>>> = Arc::default();
    let held = Arc::clone(&sent);
    let driver: Driver = Arc::new(move |errand| held.lock().unwrap().push(errand));
    player.set_driver(Some(driver));
    let tracks = vec![track_ref("8"), track_ref("9")];
    for command in [
        Command::Play,
        Command::Next,
        Command::Seek { s: 12.0 },
        Command::SetVolume { v: 0.5 },
        Command::CycleRepeat,
        Command::AddToQueue {
            tracks: tracks.clone(),
        },
        Command::ReplaceUpcoming { tracks },
        Command::ClearUpcoming,
        Command::UndoClear,
        play(&["7", "8"]),
    ] {
        player.command(command, 0);
    }
    let ops: Vec<String> = sent
        .lock()
        .unwrap()
        .iter()
        .map(|errand| match errand {
            Errand::Send(command) => {
                let wire = serde_json::to_value(command).expect("the wire's form");
                wire["op"].as_str().unwrap_or_default().to_owned()
            }
            Errand::Clear => "« Vider »".to_owned(),
            Errand::UndoClear => "« Annuler »".to_owned(),
        })
        .collect();
    assert_eq!(
        ops,
        [
            "play",
            "next",
            "seek",
            "volume",
            "repeat",
            "add",
            "clear",
            "add",
            "« Vider »",
            "« Annuler »",
            "play_queue"
        ]
    );
    assert_eq!(
        keys(&player),
        mine,
        "this phone's own queue waits, unchanged"
    );
    assert_ne!(player.snapshot().state, crate::player::PlayState::Playing);

    // Back here: the same queue answers again.
    player.set_driver(None);
    player.command(Command::Next, 0);
    assert_eq!(sent.lock().unwrap().len(), ops.len());
    assert_eq!(keys(&player), mine);
}

/// A list longer than the wire takes is cut AROUND the title tapped.
#[test]
fn a_long_list_is_cut_around_the_title_tapped() {
    let rows: Vec<_> = (0..nz_player::MAX_QUEUE + 500)
        .filter_map(|i| track_ref(&format!("{}", i + 1)).entry())
        .collect();
    let at = nz_player::MAX_QUEUE + 100;
    let wanted = rows[at].id.clone();
    let Wire::PlayQueue { args } = crate::player::play_queue_for(rows, at, None, None) else {
        panic!("a queue to play");
    };
    assert_eq!(args.tracks.len(), nz_player::MAX_QUEUE);
    assert_eq!(args.tracks[args.start].id, wanted);
}

/// **« Reprendre » and « Depuis le début » say one thing, wherever it plays.**
/// The same playlist waits here, paused and shuffled, while another player is
/// driven. Old code: a queue, then this phone's own shuffle turned off, which
/// crossed as a TOGGLE and turned the other one's over.
#[test]
fn a_list_gone_on_with_never_turns_the_other_players_shuffle_over() {
    let dir = TempDir::new("driver-at");
    let bench = Bench::start();
    let (_core, player) = core_and_player(&dir, bench.base());
    let context = nz_player::Context {
        kind: "playlist".to_owned(),
        id: Some("p".to_owned()),
        title: None,
    };
    let ids: Vec<String> = (1..=30).map(|n| n.to_string()).collect();
    let tracks: Vec<_> = ids.iter().map(|id| track_ref(id)).collect();
    let shuffled = Command::ShufflePlay {
        tracks: tracks.clone(),
        context: Some(context.clone()),
    };
    player.command(shuffled.clone(), 0);
    player.command(Command::Pause, 0);

    let sent: Arc<Mutex<Vec<Errand>>> = Arc::default();
    let held = Arc::clone(&sent);
    player.set_driver(Some(Arc::new(move |errand| {
        held.lock().unwrap().push(errand);
    })));
    let at = Command::PlayAt {
        tracks,
        start: 3,
        at_s: 42.0,
        context: Some(context),
    };
    player.command(shuffled.clone(), 0);
    player.command(at, 0);
    let sent = std::mem::take(&mut *sent.lock().unwrap());
    let [Errand::Send(mixed), Errand::Send(on)] = &sent[..] else {
        panic!("one command for each button: {sent:?}");
    };
    assert_eq!(mixed.op(), "shuffle_play");
    assert_eq!(on.op(), "play_queue");
    assert_eq!(
        serde_json::to_value(on).expect("the wire")["args"]["at"],
        42.0
    );

    // What the player driven does with it, shuffled as it is.
    player.set_driver(None);
    player.command(shuffled, 0);
    for command in crate::remote::host::core_commands(on.clone(), true) {
        player.command(command, 0);
    }
    let now = player.snapshot();
    assert!(!now.shuffle, "a place in a list is a place in its order");
    assert_eq!(now.index, Some(3));
    assert_eq!(keys(&player), ids);
    let kept = player.position().position_s;
    assert!((41.0..45.0).contains(&kept), "from that second: {kept}");
}
