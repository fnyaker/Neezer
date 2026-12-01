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
    check!(fails, "start flow", core.start_flow().await);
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
