//! **A playlist shared by link, played by the phone: the phone sends what the
//! web page sends.** Each test runs what the native page does for one action
//! (`SharedPlaylistScreen.kt`'s model → `Player::play_shared`, the transport,
//! `Core::shared_download`) against the real server, and asserts the server's
//! own log of the requests equals the web page's recording of the same action
//! (`webapp/test/wire/contracts/shared/*.json`, made by `run.mjs` from
//! `routes/SharedPlaylist.svelte`; docs/parity/01-playlists.md row 45).
//!
//! The seed is the recorder's: `--audio <180 s of pink noise>` archives the
//! first twelve titles as that real FLAC (so `?q=OPUS_128` is real ffmpeg and
//! `&start=` the server's own slice), `--audio-gain -6.2` gives them a known
//! loudness, `--share-playlist` makes « Nuits d'été » (those twelve, then eight
//! unarchived). The link is minted in the setup, by the owner, as the share
//! sheet does it; the page is read before the mark, as the web's `goto` is.
//!
//! The engine is pulled by the test as a device's callback pulls it (10 ms
//! buffers in real time), and every wait is on an event: the player's own
//! clock past a mark on the row the machine names.

mod common;

use std::path::PathBuf;
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use common::Bench;
use nz_core::core::Core;
use nz_core::player::{Command, Player};
use nz_core::playlist::SharedData;

/// `shared.mjs#SEEK_TO_S`: a seek far past what a phone holds a second after
/// « Lire ». The bar spans the LISTED length on both sides (177 s for the
/// seed's first title), in thousandths: `round(165 / 177 × 1000) / 1000 × 177`
/// = 164.964 s, which the page and the core both send as `164.96`.
const SEEK_TO_S: f64 = 165.0;

/// The same audio `shared.mjs` generates: 180 s of pink noise, mono 22 kHz, so
/// its Opus 128 runs at the full rate and the engine's 2 MiB read-ahead
/// (`READ_AHEAD_ON_BYTES`, ≈ 131 s of it) stops well before the seek's target —
/// the device's case, without a throttled link.
fn noise() -> PathBuf {
    let ffmpeg = std::process::Command::new("ffmpeg")
        .arg("-version")
        .output()
        .is_ok_and(|out| out.status.success());
    assert!(
        ffmpeg,
        "ffmpeg is not on PATH: the server cannot transcode a title"
    );
    let dir = std::env::temp_dir().join(format!("nz-wire-shared-{}", std::process::id()));
    std::fs::create_dir_all(&dir).expect("a dir for the noise");
    let flac = dir.join("noise.flac");
    if !flac.exists() {
        let made = std::process::Command::new("ffmpeg")
            .args(["-v", "error", "-y", "-f", "lavfi", "-i"])
            .arg("anoisesrc=d=180:c=pink:r=22050:a=0.3")
            .args(["-ac", "1"])
            .arg(&flac)
            .status()
            .expect("run ffmpeg");
        assert!(made.success(), "ffmpeg could not make the noise");
    }
    flac
}

fn bench() -> Bench {
    let flac = noise();
    Bench::start(&[
        "--audio",
        &flac.display().to_string(),
        "--audio-gain",
        "-6.2",
        "--share-playlist",
    ])
}

/// `shared.mjs#openShared`: the owner mints the link (`POST …/share`, as the
/// share sheet does), then the page is read as its holder does
/// (`SharedModel.load`: the copy, then `GET /api/shared/playlist/<token>`).
async fn open_shared(bench: &Bench) -> (Arc<Core>, PathBuf, SharedData) {
    let playlist = bench.ids["share"]["playlist"]
        .as_str()
        .unwrap_or_else(|| panic!("no shared playlist in the seed: {}", bench.ids))
        .to_owned();
    let (core, dir) = bench.device("bench", "shared").await;
    let link = core
        .playlist_create_share(&playlist, None)
        .await
        .expect("the owner's link")
        .token;
    let _ = core.cached_shared_playlist(&link);
    let page = core.shared_playlist(&link).await.expect("the public page");
    assert_eq!(page.token, link);
    assert_eq!(page.playable().len(), 12, "the twelve archived titles");
    assert_eq!(
        page.rows[0].gain,
        Some(-6.2),
        "the payload's loudness reaches the row"
    );
    (Arc::new(core), dir, page)
}

/// Renders 10 ms buffers in real time until `done()` holds.
fn pump_until(
    sink: &mut nz_audio::ExternalSink,
    seconds: f64,
    what: &str,
    mut done: impl FnMut() -> bool,
) {
    let deadline = Instant::now() + Duration::from_secs_f64(seconds);
    let mut next = Instant::now();
    let mut buffer = vec![0.0f32; 480 * 2];
    while !done() {
        assert!(Instant::now() < deadline, "never happened: {what}");
        sink.render(&mut buffer);
        next += Duration::from_millis(10);
        if let Some(wait) = next.checked_duration_since(Instant::now()) {
            thread::sleep(wait);
        } else {
            next = Instant::now();
        }
    }
}

/// `shared.mjs#sounding`: the row at `index` is the one playing and its clock
/// is past `s`.
fn sounding(player: &Player, index: u32, s: f64) -> bool {
    let snapshot = player.snapshot();
    let position = player.position();
    snapshot.index == Some(index) && position.playing && position.position_s > s
}

fn runtime() -> tokio::runtime::Runtime {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("a runtime")
}

fn cleanup(dir: PathBuf) {
    let _ = std::fs::remove_dir_all(dir);
}

/// « Lire » (`SharedPlaylist.svelte:205` `playAll`): ONE request, the first
/// title as Opus 128 on the person's lane — no gain request (the page's
/// payload carried it), no silence bounds, no head, no listen, no archive ask
/// for the next row, no preload of it (the page has one `<audio>`).
// A plain test: the player owns a runtime, which may not be dropped inside
// another one's context; the core's own calls run on a runtime of the test.
#[test]
fn play_all_streams_the_first_title_as_the_page_does() {
    let bench = bench();
    let runtime = runtime();
    let (core, dir, page) = runtime.block_on(open_shared(&bench));
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    let mark = bench.wire_mark();

    assert!(player.play_shared(&page, None, false, 1));
    let snapshot = player.snapshot();
    assert_eq!(snapshot.context_kind.as_deref(), Some("shared"));
    assert_eq!(snapshot.context_id, Some(page.context_id()));
    assert!(
        !snapshot
            .context_id
            .unwrap_or_default()
            .contains(&page.token),
        "the context names the page, never its token"
    );
    assert_eq!(snapshot.len, 12, "the streamable rows, in the page's order");
    pump_until(&mut sink, 60.0, "the first title sounds", || {
        sounding(&player, 0, 0.3)
    });
    bench.assert_wire(mark, "shared/play-all");
    assert!(player.shared_failure().is_none());
    player.shutdown();
    cleanup(dir);
}

/// « Titre suivant » (`SharedPlaylist.svelte:249` `next`): the next title,
/// asked only when it is reached.
// A plain test: the player owns a runtime, which may not be dropped inside
// another one's context; the core's own calls run on a runtime of the test.
#[test]
fn next_asks_the_next_title_only_when_it_is_reached() {
    let bench = bench();
    let runtime = runtime();
    let (core, dir, page) = runtime.block_on(open_shared(&bench));
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    assert!(player.play_shared(&page, None, false, 1));
    pump_until(&mut sink, 60.0, "the first title sounds", || {
        sounding(&player, 0, 0.3)
    });
    // `run.mjs` waits for the page to go quiet between setup and run.
    let quiet = Instant::now() + common::WIRE_QUIET;
    pump_until(&mut sink, 10.0, "quiet", || Instant::now() >= quiet);
    let mark = bench.wire_mark();

    player.command(Command::Next, 2);
    pump_until(&mut sink, 60.0, "the second title sounds", || {
        sounding(&player, 1, 0.3)
    });
    bench.assert_wire(mark, "shared/next");
    player.shutdown();
    cleanup(dir);
}

/// « Lire », then the bar dropped far ahead (`SharedPlaylist.svelte:285`
/// `seekTo`): the bytes on the device cannot answer, so the title is asked
/// again FROM there, `&start=164.96` — one request, no `/ready` poll (the
/// library's route, not this link's).
// A plain test: the player owns a runtime, which may not be dropped inside
// another one's context; the core's own calls run on a runtime of the test.
#[test]
fn a_seek_past_the_bytes_held_asks_from_there() {
    let bench = bench();
    let runtime = runtime();
    let (core, dir, page) = runtime.block_on(open_shared(&bench));
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    let mark = bench.wire_mark();

    assert!(player.play_shared(&page, None, false, 1));
    pump_until(&mut sink, 60.0, "the first title sounds", || {
        sounding(&player, 0, 0.3)
    });
    let listed = f64::from(page.rows[0].row.duration_s);
    assert_eq!(listed, 177.0, "the seed's listed length");
    let at = (SEEK_TO_S / listed * 1000.0).round() / 1000.0 * listed;
    player.command(Command::Seek { s: at }, 2);
    pump_until(&mut sink, 60.0, "the slice sounds", || {
        sounding(&player, 0, at + 0.3)
    });
    bench.assert_wire(mark, "shared/seek");
    println!(
        "MEASURE seek: asked {at:.3} s, playing at {:.3} s",
        player.position().position_s
    );
    player.shutdown();
    cleanup(dir);
}

/// A row's « Télécharger » (`SharedPlaylist.svelte:398` `download`): `HEAD`
/// first (a refusal said in words), then the tagged MP3 — with no background
/// header on either, as the page's `<a download>`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_download_probes_then_fetches_the_tagged_file() {
    let bench = bench();
    let (core, dir, page) = open_shared(&bench).await;
    let row = &page.rows[3];
    let mid = row.mid.clone().expect("the fourth row's mid");
    assert!(page.download, "the bench lets the page offer downloads");
    let destination = dir.join("downloads").join("titre.mp3");
    let mark = bench.wire_mark();

    let bytes = core
        .shared_download(
            &page.token,
            &mid,
            destination.clone(),
            Arc::new(std::sync::atomic::AtomicBool::new(false)),
        )
        .await
        .expect("the title is saved");
    bench.assert_wire(mark, "shared/download");
    let head = std::fs::read(&destination).expect("the file");
    assert_eq!(head.len() as u64, bytes);
    assert!(
        head.starts_with(b"ID3") || head.starts_with(&[0xFF, 0xFB]),
        "a tagged MP3: {:?}",
        &head[..head.len().min(4)]
    );
    println!("MEASURE download: {bytes} bytes");

    // A title the link does not hold is refused by the HEAD, in the page's
    // words (`failureText(404)`), and nothing is left on disk. (The seed's
    // twelve titles are all archived: the 409 sentence is the unit test's.)
    let refused = dir.join("downloads").join("absent.mp3");
    let failure = core
        .shared_download(
            &page.token,
            "9999999",
            refused.clone(),
            Arc::new(std::sync::atomic::AtomicBool::new(false)),
        )
        .await
        .expect_err("not in the list");
    assert_eq!(failure.text, "Ce lien n’est plus valide.");
    assert!(!failure.retry);
    assert!(!refused.exists());
    cleanup(dir);
}

/// A token no server mints is refused before any request.
// A plain test: the player owns a runtime, which may not be dropped inside
// another one's context; the core's own calls run on a runtime of the test.
#[test]
fn a_malformed_link_asks_nothing() {
    let bench = bench();
    let runtime = runtime();
    let (core, dir, mut page) = runtime.block_on(open_shared(&bench));
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let mark = bench.wire_mark();
    page.token = "../../api/me".to_owned();
    assert!(!player.play_shared(&page, None, false, 1));
    let failure = runtime
        .block_on(core.shared_download(
            &page.token,
            "3000000",
            dir.join("x.mp3"),
            Arc::new(std::sync::atomic::AtomicBool::new(false)),
        ))
        .expect_err("refused");
    assert_eq!(failure.text, "Ce lien n’est plus valide.");
    thread::sleep(common::WIRE_QUIET);
    let sent: Vec<String> = bench
        .wire_since(mark, 0)
        .iter()
        .map(|wire| format!("{} {}", wire.m, wire.p))
        .collect();
    assert!(sent.is_empty(), "{sent:?}");
    player.shutdown();
    cleanup(dir);
}
