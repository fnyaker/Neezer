//! The app on a server that never had Deezer: `tests/solo_server.py` with ONE
//! other source leading, its rows named by UUIDs and nothing of Deezer's shapes.
//! The core walks what a person does on it, screen by screen, so every body is
//! decoded as that server writes it (the web's half is `test/onesource/run.mjs`).

mod common;

use std::future::Future;
use std::sync::Arc;
use std::time::{Duration, Instant};

use common::{Bench, SOLO_PASSWORD, hear};
use nz_core::core::Core;
use nz_core::discovery::DiscoverPhase;
use nz_core::entity::{DiscographyKind, HeartState};
use nz_core::home::TrackCard;
use nz_core::lists::Row;
use nz_core::player::Player;
use nz_core::search::{Scope, SearchData};

/// Asks until `ask` answers, or fails with `what`.
async fn until<T, F: Future<Output = Option<T>>>(what: &str, mut ask: impl FnMut() -> F) -> T {
    let deadline = Instant::now() + Duration::from_secs(120);
    loop {
        if let Some(found) = ask().await {
            return found;
        }
        assert!(Instant::now() < deadline, "never happened: {what}");
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

#[track_caller]
fn assert_uuid(id: &str) {
    let shape: Vec<usize> = id.split('-').map(str::len).collect();
    assert_eq!(shape, [8, 4, 4, 4, 12], "not a row's own id: {id:?}");
}

fn titles(rows: &[Row]) -> Vec<&str> {
    rows.iter().map(|row| row.title.as_str()).collect()
}

fn card_titles(cards: &[TrackCard]) -> Vec<&str> {
    cards.iter().map(|card| card.title.as_str()).collect()
}

/// What the search screen does: the library, then each source at its own route,
/// woven into the same answer.
async fn find(core: &Core, term: &str) -> SearchData {
    let mut found = core
        .search(term, Scope::Library, true)
        .await
        .expect("a search");
    for source in core.search_sources() {
        found = core
            .source_hits(term, &source.id)
            .await
            .expect("the source's hits");
    }
    found
}

/// What the walk leaves for the player: a searched title and one the Flow chose.
async fn walk(core: &Arc<Core>) -> Vec<(String, String)> {
    let name = core
        .main_source_name()
        .expect("the server names its source");
    assert_ne!(name, "Deezer");
    assert!(!core.source_is_on("deezer"));

    // The box: titles, the artist and the album, each with an id of its own.
    let found = find(core, "daft punk").await;
    assert_eq!(
        titles(&found.tracks),
        ["One More Time", "Aerodynamic", "Voyager"]
    );
    found.tracks.iter().for_each(|row| assert_uuid(&row.key));
    let (one, liked) = (found.tracks[0].clone(), found.tracks[1].clone());
    let album = one.album_id.clone().expect("its album");
    let artist = one.artist_refs.first().expect("its artist").id.clone();
    assert_uuid(&album);
    assert_uuid(&artist);

    // The two pages, their second halves and their actions.
    let page = core.artist(&artist).await.expect("the artist");
    assert_eq!(page.name, "Daft Punk");
    let groups = core
        .discography(&artist, DiscographyKind::Groups, None)
        .await
        .expect("the discography");
    let rest = core
        .discography(&artist, DiscographyKind::OnDeezer, None)
        .await
        .expect("« Disponible sur … »");
    assert!(rest.on_deezer_loaded);
    assert!(
        groups
            .all
            .iter()
            .chain(&rest.on_deezer)
            .any(|card| card.title == "Discovery"),
        "{groups:?} {rest:?}"
    );
    core.artist_tracks(&artist).await.expect("their titles");
    let radio = core.artist_radio(&artist).await.expect("their radio");
    assert!(!radio.is_empty());
    let sleeve = core.album(&album).await.expect("the album");
    assert_eq!(sleeve.title, "Discovery");
    let more = core
        .album_on_deezer(&album)
        .await
        .expect("its other titles");
    assert!(
        sleeve
            .tracks
            .iter()
            .chain(&more)
            .any(|row| row.title == "One More Time")
    );
    let url = sleeve.cover.clone().expect("a sleeve");
    let kept = core.cover_path(&url, 320).await.expect("the image");
    assert!(std::fs::metadata(&kept).is_ok_and(|meta| meta.len() > 0));

    // Hearts, on a title nobody played and on the artist.
    core.set_track_favorite(&liked.key, true)
        .await
        .expect("a liked title");
    let favorites = core.favorites().await.expect("the favourites");
    assert_eq!(titles(&favorites), ["Aerodynamic"]);
    let justice = find(core, "justice").await.tracks[0].artist_refs[0]
        .id
        .clone();
    for (who, name) in [(&artist, "Daft Punk"), (&justice, "Justice")] {
        let heart = core
            .set_favorite("artist", who, true, serde_json::json!({"title": name}))
            .await;
        assert_eq!(heart.state, HeartState::Done, "{heart:?}");
    }
    assert_eq!(core.artists().await.expect("my artists").len(), 2);

    // Kept on the phone: the server fetches, then the device does.
    let offline = nz_core::offline::Offline::start(Arc::clone(core));
    offline.start_session().await;
    offline
        .add_shown_set("album", &album, "")
        .await
        .expect("queued");
    until("the album is kept on the phone", || async {
        offline
            .progress("album", &album)
            .filter(|set| set.complete())
    })
    .await;
    offline.shutdown();
    drop(offline);

    // Nouveautés.
    core.check_releases().await.expect("a check");
    until("the check ends", || async {
        let settings = core.release_settings().await.expect("its settings");
        (!settings.running).then_some(())
    })
    .await;
    let new = core.releases().await.expect("Nouveautés");
    assert_eq!(card_titles(&new.tracks), ["Neverender"]);
    let card = new.releases.first().expect("its release");
    assert_eq!(card.title, "Hyperdrama");
    let page = core.album(&card.key).await.expect("the new album");
    assert_eq!(page.title, "Hyperdrama");

    // The Explorer: playlists named after the style, none of them « vérifiés ».
    core.explorer_styles().await.expect("the styles");
    core.explorer_discover("House", 3).await.expect("a dig");
    let dug = until("the dig ends", || async {
        let dug = core.explorer_poll("House", 3).await.expect("its state");
        (dug.phase != Some(DiscoverPhase::Pending)).then_some(dug)
    })
    .await;
    assert_eq!(dug.phase, Some(DiscoverPhase::Ready), "{dug:?}");
    let list = dug
        .playlists
        .iter()
        .find(|list| list.title == "House 2026")
        .expect("the closest name");
    assert!(
        !list.count_label.contains("vérifié"),
        "{}",
        list.count_label
    );
    assert!(card_titles(&list.tracks).contains(&"Nuit blanche"));

    // The home screen, then the Flow it starts.
    core.home().await.expect("the home screen");
    let flow = core.start_flow(false).await.expect("the Flow");
    let first = flow.tracks.first().expect("a title to play");
    assert_uuid(&first.key);

    vec![
        (one.key, one.title),
        (first.key.clone(), first.title.clone()),
    ]
}

#[test]
fn the_app_walks_a_server_that_never_had_deezer() {
    let bench = Bench::solo("fake");
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("a runtime");
    let (core, dir) = runtime.block_on(bench.device_as("alice", SOLO_PASSWORD, "solo"));
    let core = Arc::new(core);
    let songs = runtime.block_on(walk(&core));

    // Heard, for real: the player owns a runtime, so it runs outside of ours.
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    for (id, title) in &songs {
        hear(&player, &mut sink, id, title);
    }
    drop(player);

    let asked = bench.asked_outside();
    assert!(asked.iter().any(|line| line.starts_with("fake:")));
    let elsewhere: Vec<_> = asked
        .iter()
        .filter(|line| !line.starts_with("fake:"))
        // The open catalogue the tags of a new title are read from, once the
        // server is quiet (`neezer/enrich`): no source of music.
        .filter(|line| !line.starts_with("https://musicbrainz.org/"))
        .collect();
    assert!(elsewhere.is_empty(), "asked somebody else: {elsewhere:?}");
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

/// A source nobody here has heard of, installed on the server as one file
/// (`tests/toy_source/sifflet.py`): the app names it, finds its titles, says
/// where they come from and plays them, a WAV each.
#[test]
fn the_app_uses_a_source_it_never_heard_of() {
    let bench = Bench::solo("toy");
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("a runtime");
    let (core, dir) = runtime.block_on(bench.device_as("alice", SOLO_PASSWORD, "toy"));
    let core = Arc::new(core);
    assert_eq!(core.main_source_name().as_deref(), Some("Sifflet"));
    let found = runtime.block_on(find(&core, "siffleur")).tracks;
    assert_eq!(titles(&found), ["Le la", "Le mi", "Le do"]);
    assert!(found.iter().all(|row| row.source == "sifflet"), "{found:?}");

    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    for row in &found {
        hear(&player, &mut sink, &row.key, &row.title);
    }
    drop(player);
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
