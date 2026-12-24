//! Every screen read against a REAL server — the shapes the hand-written
//! fixtures cannot vouch for. Ignored unless `NZ_LIVE_URL` names a server
//! (`python tools/perf_api.py --serve --podcasts`), so CI and `cargo test` skip it:
//!
//! ```sh
//! NZ_LIVE_URL=http://127.0.0.1:18431 cargo test -p nz-core --test live -- --ignored --nocapture
//! ```
//!
//! Each read prints `OK` or the error the screen would show; the test fails when
//! any read fails, so a parse mismatch is a red line, not a blank page on a phone.

use nz_core::core::{Core, CoreConfig};

fn core() -> (Core, std::path::PathBuf) {
    let dir = std::env::temp_dir().join(format!("nz-live-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(dir.join("data")).unwrap();
    std::fs::create_dir_all(dir.join("cache")).unwrap();
    let core = Core::new(CoreConfig {
        data_dir: dir.join("data"),
        cache_dir: dir.join("cache"),
        app_version: "0.0.0-live".to_owned(),
        version_code: 2_000_001,
        sdk_int: 35,
        device_name: "live".to_owned(),
    })
    .expect("a core");
    (core, dir)
}

macro_rules! check {
    ($fails:ident, $name:expr, $e:expr) => {{
        match $e {
            Ok(v) => {
                println!("OK   {}", $name);
                Some(v)
            }
            Err(e) => {
                println!("FAIL {} -> {:?}", $name, e);
                $fails.push(format!("{}: {:?}", $name, e));
                None
            }
        }
    }};
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs NZ_LIVE_URL (a running server)"]
async fn every_screen_reads_a_real_server() {
    let Ok(url) = std::env::var("NZ_LIVE_URL") else {
        return;
    };
    let user = std::env::var("NZ_LIVE_USER").unwrap_or_else(|_| "bench".into());
    let pass = std::env::var("NZ_LIVE_PASS").unwrap_or_else(|_| "Bench1".into());
    let (core, dir) = core();
    let mut fails: Vec<String> = Vec::new();
    core.set_server(&url).await.expect("server");
    core.login(&user, &pass).await.expect("login");

    // -- podcasts -----------------------------------------------------------
    let shows = check!(fails, "podcasts", core.podcasts().await);
    check!(fails, "podcast progress", core.progress().await);
    check!(fails, "transcribe status", core.transcribe_status().await);
    println!(
        "     transcription supported: {:?}",
        core.transcription_supported().await
    );
    if let Some(show) = shows.as_ref().and_then(|s| s.first()) {
        println!("     show {} ({})", show.title, show.id);
        if let Some(page) = check!(fails, "show", core.show(&show.id).await) {
            let cards = core.episode_cards(&show.id, 0, 20);
            println!("     {} episode cards", cards.len());
            if let Some(ep) = cards.first() {
                check!(fails, "chapters", core.chapters(&ep.id).await);
                check!(
                    fails,
                    "episode markers",
                    core.load_episode_markers(&ep.id).await
                );
            }
            let _ = page;
        }
        check!(fails, "show markers", core.show_markers(&show.id).await);
    } else {
        println!("     no show to open");
    }
    check!(
        fails,
        "search podcasts",
        core.search_podcasts("radio").await
    );

    // -- home, Flow, discovery --------------------------------------------------
    let artist = std::env::var("NZ_LIVE_ARTIST").unwrap_or_else(|_| "1000000".into());
    let album = std::env::var("NZ_LIVE_ALBUM").unwrap_or_else(|_| "2000000".into());
    check!(fails, "home", core.home().await);
    check!(fails, "flow styles", core.flow_styles().await);
    check!(fails, "start flow", core.start_flow(false).await);
    check!(fails, "more suggestions", core.more_suggestions().await);
    check!(fails, "releases", core.releases().await);
    check!(fails, "release settings", core.release_settings().await);
    check!(fails, "recap years", core.recap_years().await);
    check!(fails, "recap 2026", core.recap(2026).await);
    let moods = check!(fails, "moods", core.moods().await);
    if let Some(mood) = moods.as_ref().and_then(|m| m.first()) {
        check!(fails, "mood mix", core.mood_mix(&mood.id).await);
    }
    check!(fails, "explorer styles", core.explorer_styles().await);
    check!(fails, "station styles", core.station_styles().await);
    check!(fails, "recommendations", core.recommendations(0.5).await);

    // -- search ----------------------------------------------------------------
    check!(
        fails,
        "search library",
        core.search("love", nz_core::search::Scope::Library, false)
            .await
    );
    check!(
        fails,
        "search transcripts",
        core.search("memoire", nz_core::search::Scope::Podcasts, false)
            .await
    );

    // -- library ---------------------------------------------------------------
    check!(fails, "library playlists", core.library_playlists().await);
    check!(fails, "favorites", core.favorites().await);
    check!(fails, "favorite ids", core.favorite_ids().await);
    check!(fails, "artists", core.artists().await);
    check!(fails, "albums", core.albums().await);
    check!(fails, "local files", core.local().await);
    check!(fails, "upload usage", core.upload_usage().await);
    check!(fails, "dislikes", core.dislikes().await);
    check!(fails, "history", core.history(None, None, None, 50).await);

    // -- entities ----------------------------------------------------------------
    check!(fails, "artist", core.artist(&artist).await);
    check!(fails, "artist tracks", core.artist_tracks(&artist).await);
    check!(fails, "album", core.album(&album).await);

    let _ = std::fs::remove_dir_all(dir);
    assert!(
        fails.is_empty(),
        "{} read(s) failed:\n{}",
        fails.len(),
        fails.join("\n")
    );
}

/// The device hunt's « Rafale Suivant » against a REAL server: 21 « Suivant »
/// 100 ms apart on an album of long titles, then the player must be PLAYING
/// with its clock moving. Prints the state second by second so a stall shows
/// where it sits.
#[test]
#[ignore = "needs NZ_LIVE_URL (a running server with audio)"]
fn a_burst_of_next_against_a_real_server_ends_playing() {
    let Ok(url) = std::env::var("NZ_LIVE_URL") else {
        return;
    };
    let ids: Vec<String> = std::env::var("NZ_LIVE_TRACKS")
        .unwrap_or_else(|_| {
            (3_000_000..3_000_030)
                .map(|n| n.to_string())
                .collect::<Vec<_>>()
                .join(",")
        })
        .split(',')
        .map(str::to_owned)
        .collect();
    let (core, dir) = core();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    runtime.block_on(async {
        core.set_server(&url).await.expect("server");
        core.login("bench", "Bench1").await.expect("login");
    });
    let player = nz_core::player::Player::open(std::sync::Arc::new(core)).expect("player");
    let (_, mut sink) = player.take_sink().expect("sink");
    let mut pump = |seconds: f64| {
        let n = (seconds / 0.01) as usize;
        for _ in 0..n {
            let mut buffer = vec![0.0f32; 480 * 2];
            sink.render(&mut buffer);
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    };
    let tracks = ids
        .iter()
        .map(|id| nz_core::player::TrackRef {
            key: id.clone(),
            id: id.clone(),
            title: id.clone(),
            artists: "a".into(),
            album: "b".into(),
            album_id: None,
            artist_id: None,
            cover: None,
            duration_s: 180,
            episode: false,
            liked: false,
            artist_refs: Vec::new(),
            source: None,
            gain: None,
        })
        .collect();
    player.command(
        nz_core::player::Command::PlayQueue {
            tracks,
            start: 0,
            context: None,
        },
        1,
    );
    for _ in 0..200 {
        pump(0.1);
        if player.position().position_s > 0.3 {
            break;
        }
    }
    println!(
        "before burst: {:?} at {:.2}",
        player.snapshot().state,
        player.position().position_s
    );
    for n in 0..21 {
        player.command(nz_core::player::Command::Next, 2 + n);
        pump(0.1);
    }
    for second in 0..15 {
        pump(1.0);
        let s = player.snapshot();
        println!(
            "+{:>2}s {:?} index {:?} pos {:.2} fault {:?} error {:?}",
            second + 1,
            s.state,
            s.index,
            player.position().position_s,
            s.fault,
            s.error
        );
    }
    let at = player.position().position_s;
    pump(1.5);
    let later = player.position().position_s;
    player.shutdown();
    let _ = std::fs::remove_dir_all(dir);
    assert!(
        later > at,
        "the clock does not move after the burst: {at} -> {later}"
    );
}

/// The device hunt's Flow (« Lancer le Flow ») against a REAL server: start it,
/// listen 20 s, print every state, fault and error — the hunt measured the
/// player paused on « erreur du serveur (HTTP 500) » 5 s after the start.
#[test]
#[ignore = "needs NZ_LIVE_URL (a running server with audio)"]
fn a_flow_against_a_real_server_keeps_playing() {
    let Ok(url) = std::env::var("NZ_LIVE_URL") else {
        return;
    };
    let (core, dir) = core();
    let runtime = tokio::runtime::Runtime::new().unwrap();
    runtime.block_on(async {
        core.set_server(&url).await.expect("server");
        core.login("bench", "Bench1").await.expect("login");
    });
    let player_core = std::sync::Arc::new(core);
    let player =
        nz_core::player::Player::open(std::sync::Arc::clone(&player_core)).expect("player");
    let (_, mut sink) = player.take_sink().expect("sink");
    let mut pump = |seconds: f64| {
        let n = (seconds / 0.01) as usize;
        for _ in 0..n {
            let mut buffer = vec![0.0f32; 480 * 2];
            sink.render(&mut buffer);
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    };
    // The phone's own path (`HomeModel.launchFlow`): the home's start route,
    // then the rows played as a queue whose context is the Flow's session.
    let start = runtime
        .block_on(player_core.start_flow(false))
        .expect("the Flow's first titles");
    println!(
        "start: sid {} with {} titles",
        start.sid,
        start.tracks.len()
    );
    let tracks = start
        .tracks
        .iter()
        .map(|card| nz_core::player::TrackRef {
            key: card.key.clone(),
            id: card.id.clone(),
            title: card.title.clone(),
            artists: card.artists.clone(),
            album: card.album.clone(),
            album_id: card.album_id.clone(),
            artist_id: None,
            cover: card.cover.clone(),
            duration_s: card.duration_s,
            episode: false,
            liked: false,
            artist_refs: Vec::new(),
            source: None,
            gain: None,
        })
        .collect();
    player.command(
        nz_core::player::Command::PlayQueue {
            tracks,
            start: 0,
            context: Some(nz_core::player::Context {
                kind: "flow".into(),
                id: Some(start.sid.clone()),
                title: None,
            }),
        },
        1,
    );
    let mut faulted = None;
    for second in 0..25 {
        // « Suivant » at 3 s: the last row of the Flow starts, so the player asks
        // the server for the next one (the top-up the hunt's burst triggers).
        if second == 3 {
            player.command(nz_core::player::Command::Next, 2);
        }
        pump(1.0);
        let s = player.snapshot();
        println!(
            "+{:>2}s {:?} index {:?}/{} pos {:.2} fault {:?} error {:?}",
            second + 1,
            s.state,
            s.index,
            s.len,
            player.position().position_s,
            s.fault,
            s.error
        );
        if faulted.is_none() {
            faulted = s.fault.clone().or(s.error.clone());
        }
    }
    player.shutdown();
    let _ = std::fs::remove_dir_all(dir);
    assert!(faulted.is_none(), "the Flow faulted: {faulted:?}");
}
