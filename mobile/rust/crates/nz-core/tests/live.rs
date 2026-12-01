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

    let _ = std::fs::remove_dir_all(dir);
    assert!(
        fails.is_empty(),
        "{} read(s) failed:\n{}",
        fails.len(),
        fails.join("\n")
    );
}
