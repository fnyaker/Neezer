//! **The track menu and the card menus: the phone sends what the web sends.**
//! Each test runs the core calls the Kotlin model makes for one action
//! (`mobile/android/feature/trackactions/.../TrackActionsModel.kt`, cited by
//! function), against the real server, and asserts the server's own log equals
//! the web app's recording of the same action
//! (`webapp/test/wire/contracts/trackactions/*.json`, made by
//! `webapp/test/wire/run.mjs` from the real SPA, actions in
//! `webapp/test/wire/actions/trackactions.mjs`). Inventory:
//! `docs/parity/06-track-actions.md` (the row numbers below).
//!
//! Every test starts where the recorder starts: signed in, the starred ids read
//! once (`NzLikes.refresh` at sign-in, the SPA's boot `loadFavorites`), the list
//! of playlists read and its offline warm over, then « Playlist 1 »'s page open
//! (`PlaylistModel.load`) — the screen whose first row's ⋯ every action opens.
//! Opening the menu itself is `Core::actor` + `Core::track_menu`: no request.

mod common;

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use common::Bench;
use nz_core::actions::{MenuContext, MutationReport};
use nz_core::core::Core;

/// `trackactions.mjs#archivedAll`: every title archived as one silent WAV of
/// 60 s (8 kHz, 8 bits, mono: 480 044 bytes), so the share routes answer bytes.
const ARCHIVED_ALL: [&str; 3] = ["--audio-all", "--audio-all-seconds", "60"];

/// The WAV `--audio-all` writes for 60 s: a 44-byte header, then one byte per
/// sample.
const WAV_60_S: u64 = 44 + 8000 * 60;

/// What Android's `MediaPlayer` asks of a `MediaDataSource` at a time.
const DECODER_READ: u32 = 64 * 1024;

/// `PlaylistModel.RECOMMENDATIONS`, the SPA's `limit=12`.
const RECOMMENDATIONS: u32 = 12;

/// `TrackActionsModel.WATCH_BEAT_MS`: the first status read of a server job
/// comes one beat after the write (`replace.js#followJobToEnd` → `later(every)`),
/// then one per beat while it runs. The model's own timer, reproduced.
const WATCH_BEAT: Duration = Duration::from_millis(1000);

/// The recorder's state before an action (`run.mjs`), with « Playlist 1 »'s
/// page open. `playlists` is the size of bench's list on this seed.
async fn on_the_page(bench: &Bench, playlists: usize) -> (Core, PathBuf, nz_core::playlist::Data) {
    let (core, dir) = bench.device("bench", "phone").await;
    // `NzLikes.refresh` (NzLikes.kt): the starred ids, once a session exists.
    core.favorite_ids().await.expect("the starred ids");
    bench.warm_at_once(&core);
    let from = bench.wire_mark();
    let tree = core
        .library_playlists()
        .await
        .expect("the list of playlists");
    let ids: Vec<String> = tree.playlists.iter().map(|card| card.id.clone()).collect();
    assert_eq!(ids.len(), playlists, "the seed's playlists");
    bench.wait_warm(from, &ids);
    core.playlists_settled().await;
    let id = bench.small_playlist();
    let _ = core.cached_playlist(&id);
    let page = core.playlist(&id).await.expect("the playlist page");
    core.playlist_recommendations(&id, RECOMMENDATIONS)
        .await
        .expect("its suggestions");
    (core, dir, page)
}

/// `TrackActionsModel.open` (the ⋯): `service.actor()` and `service.menu(…)` —
/// built in the core, no request.
fn open_menu(core: &Core, row: &nz_core::lists::Row) {
    let actor = core.actor();
    let ctx = MenuContext {
        admin: actor.admin,
        can_keep: true,
        last_playlist: actor.last_playlist,
        ..MenuContext::default()
    };
    assert!(
        !core.track_menu(row, &ctx).is_empty(),
        "the menu has entries"
    );
}

/// `TrackActionsModel.watchJob`: one beat, then a status read per beat until
/// the job is over.
async fn watch(core: &Core, report: MutationReport) -> MutationReport {
    let job = report.job.clone().expect("the write answered a job");
    loop {
        tokio::time::sleep(WATCH_BEAT).await;
        let status = core.replace_status(&job).await.expect("the job's status");
        if !status.running {
            return status;
        }
    }
}

/// `ShareSheetModel` opening on the first row: `TrackActionsModel.open` (the
/// ⋯), then `port.link(row.id)` — the sheet's one read, before the action.
async fn open_share(core: &Core, row: &nz_core::lists::Row) {
    open_menu(core, row);
    let _ = core.track_share(&row.key).await.expect("the link read");
}

/// What the sheet's decoder does with an audition (`AuditionDataSource.readAt`,
/// on `MediaPlayer`'s own thread): reads in order from `from` until `upto`
/// bytes or the end of the file. Answers what it read.
async fn listen(audition: Arc<nz_core::actions::Audition>, from: u64, upto: u64) -> Vec<u8> {
    tokio::task::spawn_blocking(move || {
        let mut out = Vec::new();
        let mut at = from;
        while (out.len() as u64) < upto {
            let chunk = audition
                .read_at(at, DECODER_READ as usize)
                .expect("the decoder's read");
            if chunk.is_empty() {
                break;
            }
            at += chunk.len() as u64;
            out.extend_from_slice(&chunk);
        }
        out
    })
    .await
    .expect("the decoder thread")
}

fn scratch(dir: &std::path::Path, name: &str) -> PathBuf {
    dir.join("cache").join(name)
}

fn done(core: Core, dir: PathBuf) {
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

/// [5] ⋯ → « Ajouter aux favoris » (or « Retirer des favoris »):
/// `TrackActionsModel.setFavorite` → `service.like/unlike` → ONE
/// `POST /favorite {id, on}`, nothing re-read.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_heart_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let liked = core.is_track_liked(&[row.key.as_str()]);
    core.set_track_favorite(&row.key, !liked)
        .await
        .expect("the heart moved");
    bench.assert_wire(mark, "trackactions/favorite");
    done(core, dir);
}

/// [6] ⋯ → « Je n'aime pas »: `TrackActionsModel.setDislike(true)` → ONE
/// `POST /dislike {id, on}`. Nothing plays here, so nothing is skipped.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_dislike_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    core.set_track_dislike(&row.key, true)
        .await
        .expect("disliked");
    bench.assert_wire(mark, "trackactions/dislike");
    done(core, dir);
}

/// [7] The dislike's toast → « Annuler »: `TrackActionsModel.undoDislike` →
/// ONE `POST /dislike {id, on:false}`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_dislike_undone_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    open_menu(&core, &row);
    core.set_track_dislike(&row.key, true)
        .await
        .expect("disliked");

    let mark = bench.wire_mark();
    core.set_track_dislike(&row.key, false)
        .await
        .expect("undone");
    bench.assert_wire(mark, "trackactions/dislike-undo");
    done(core, dir);
}

/// The artist page's « … » → « Je n'aime pas cet artiste » →
/// `EntityMenuRunner`: ONE `POST /discover/mute {provider, id, name}`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_artist_dislike_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let artist = page.rows[0].artist_refs[0].clone();
    core.artist(&artist.id).await.expect("the artist's page");

    let mark = bench.wire_mark();
    let answer = core
        .set_artist_dislike(&artist.id, true, &artist.name, false)
        .await;
    assert_eq!(answer.cause, None);
    bench.assert_wire(mark, "trackactions/artist-dislike");
    done(core, dir);
}

/// Its toast → « Annuler »: ONE `DELETE /discover/mute`, the follow asked back.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_artist_dislike_undone_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let artist = page.rows[0].artist_refs[0].clone();
    core.artist(&artist.id).await.expect("the artist's page");
    let answer = core
        .set_artist_dislike(&artist.id, true, &artist.name, false)
        .await;
    assert!(answer.unfollowed, "the seed follows this artist");

    let mark = bench.wire_mark();
    let undone = core
        .set_artist_dislike(&artist.id, false, &artist.name, answer.unfollowed)
        .await;
    assert_eq!(undone.cause, None);
    bench.assert_wire(mark, "trackactions/artist-dislike-undo");
    done(core, dir);
}

/// [10] ⋯ → « Ajouter à une playlist… »: `TrackActionsModel.openPicker` →
/// `cachedPlaylists()` then `playlists()` — the list this process holds,
/// 0 requests (the SPA's store) — and `playlistsHolding(key)`: the ONE read that
/// says which of them already hold the title (`loadHolding`, the yellow box).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_picker_opens_with_one_request_like_the_web() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let _ = core.cached_menu_playlists();
    let choices = core.menu_playlists().await.expect("the picker's list");
    assert_eq!(choices.len(), 2);
    let holding = core
        .playlists_holding(&row.key)
        .await
        .expect("which lists hold it");
    assert!(
        holding.contains(&bench.small_playlist()),
        "the title comes from this very list: {holding:?}"
    );
    bench.assert_wire(mark, "trackactions/picker-open");
    done(core, dir);
}

/// [9] The one-tap « Ajouter à « Playlist 0 … » » the menu offers after a
/// title went there: `TrackActionsModel.addToPlaylist(last.id, last.title)` →
/// `POST /playlist/<id>/tracks {tracks}`, then the core's debounced
/// `GET /me/playlists`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_one_tap_add_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    // The setup's picker tick, as the recorder's.
    let choices = core.menu_playlists().await.expect("the picker's list");
    let big = choices
        .iter()
        .find(|choice| choice.id == bench.big_playlist())
        .expect("« Playlist 0 » is a target");
    core.add_to_playlist(&big.id, &big.title, &[page.rows[0].key.clone()])
        .await
        .expect("added once");
    core.playlists_settled().await;
    let row = page.rows[1].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let last = core.actor().last_playlist.expect("the menu's shortcut");
    assert_eq!(last.id, bench.big_playlist());
    core.add_to_playlist(&last.id, &last.title, std::slice::from_ref(&row.key))
        .await
        .expect("added in one tap");
    bench.assert_wire(mark, "trackactions/add-to-last");
    done(core, dir);
}

/// [11] The picker's « Nouvelle playlist » → « Créer et ajouter »:
/// `TrackActionsModel.createPlaylist` → `POST /playlists {title, tracks, folder}`,
/// then the debounced refresh.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_playlist_made_from_the_picker_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let _ = core.cached_menu_playlists();
    core.menu_playlists().await.expect("the picker's list");
    core.playlists_holding(&row.key)
        .await
        .expect("which lists hold it");
    let made = core
        .create_playlist("Contrat", std::slice::from_ref(&row.key))
        .await
        .expect("created");
    assert_eq!(made.title, "Contrat");
    bench.assert_wire(mark, "trackactions/picker-create");
    assert_eq!(
        core.actor().last_playlist.map(|last| last.id),
        Some(made.id),
        "a playlist made WITH a title is the next one-tap target"
    );
    done(core, dir);
}

/// [12] The queue's « Enregistrer en playlist » → a name → OK:
/// `TrackActionsModel.openQueueSave(keys)` then `saveQueue` →
/// `service.createPlaylist(name, keys)` — the queue's keys IN ORDER (here the
/// playlist, which the recorder played then paused), ONE `POST /playlists`,
/// then the debounced refresh. The player's own requests are not this row's
/// (the contract ignores them; nothing plays on this side).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn saving_the_queue_sends_what_the_web_sends() {
    let bench = Bench::start(&["--audio-all", "--audio-all-seconds", "600"]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let queue: Vec<String> = page.rows.iter().map(|row| row.key.clone()).collect();
    assert!(queue.len() > 1, "a queue of several titles");

    let mark = bench.wire_mark();
    let _ = core.cached_menu_playlists();
    core.menu_playlists().await.expect("the picker's list");
    let made = core
        .create_playlist("Ma file", &queue)
        .await
        .expect("saved");
    bench.assert_wire(mark, "trackactions/queue-save");
    let saved = core.playlist(&made.id).await.expect("the new playlist");
    let order: Vec<String> = saved.rows.iter().map(|row| row.key.clone()).collect();
    assert_eq!(order, queue, "the queue's titles, in its order");
    done(core, dir);
}

/// [15] ⋯ → « Remplacer le titre… » → « Remplacer »:
/// `TrackActionsModel.openReplace` (`loadCandidates`: ONE
/// `GET /replace/candidates/<ref>`), then `commitReplace`: `POST /replace
/// {from, to}` (`to` = the candidate's row UUID), the hearts re-read, the
/// list's debounced refresh, the job's status one beat later, and the list's
/// refresh again once the job is over.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_replacement_sends_what_the_web_sends() {
    let bench = Bench::start(&["--lost-upload"]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    let lost = &bench.ids["lost"];
    assert_eq!(
        nz_core::actions::reference_of(&row.key),
        lost["id"].as_str().expect("the lost upload's id"),
        "the first row is the lost upload"
    );

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let answer = core
        .replace_candidates(&row.key, "", false)
        .await
        .expect("the candidates");
    let twin = answer
        .candidates
        .first()
        .expect("the archived twin is a stand-in")
        .clone();
    assert_eq!(
        twin.id,
        lost["twin"].as_str().expect("the twin's id"),
        "`to` is the candidate's row UUID (`trackRef`), not its Deezer id"
    );
    let started = core.replace(&row.key, &twin.id).await.expect("accepted");
    let report = watch(&core, started).await;
    assert!(report.ok, "the server's job swapped the title: {report:?}");
    bench.assert_wire(mark, "trackactions/replace");
    done(core, dir);
}

/// [18] ⋯ → « Remplacer le titre… » → « Supprimer ce titre » twice:
/// `TrackActionsModel.deleteTarget` → `DELETE /track/<ref>` (no body), then the
/// same refreshes and job following as a replacement.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_deletion_sends_what_the_web_sends() {
    let bench = Bench::start(&["--lost-upload"]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    core.replace_candidates(&row.key, "", false)
        .await
        .expect("the candidates");
    let started = core.delete_track(&row.key).await.expect("deleted");
    let report = watch(&core, started).await;
    assert!(report.ok, "the server's job removed the title: {report:?}");
    bench.assert_wire(mark, "trackactions/delete");
    done(core, dir);
}

/// [42] A playlist card from Deezer → « Ajouter aux favoris »:
/// `EntityMenuRunner.run(Favorite)` → `NzEntityActionsPort.favorite` →
/// `Screens.setEntityFavorite("playlist", …)` → ONE
/// `POST /favorite/playlist {title, id, on}`. The old core refused the kind.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_playlist_cards_heart_sends_what_the_web_sends() {
    let bench = Bench::start(&["--deezer-playlist"]);
    let (core, dir) = bench.device("bench", "phone").await;
    core.favorite_ids().await.expect("the starred ids");
    bench.warm_at_once(&core);
    let from = bench.wire_mark();
    let tree = core.library_playlists().await.expect("the list");
    let ids: Vec<String> = tree.playlists.iter().map(|card| card.id.clone()).collect();
    bench.wait_warm(from, &ids);
    core.playlists_settled().await;
    let card = tree
        .playlists
        .iter()
        .find(|card| card.id == bench.small_playlist())
        .expect("« Playlist 1 »'s card")
        .clone();

    let mark = bench.wire_mark();
    let meta = Core::favorite_meta("playlist", &card.title, None, None);
    let heart = core.set_favorite("playlist", &card.id, true, meta).await;
    assert_eq!(heart.cause, None, "starred");
    bench.assert_wire(mark, "trackactions/entity-favorite-playlist");
    done(core, dir);
}

/// [28] « Partager… » → « Fichier complet » → « Télécharger »:
/// `ShareSheetModel.setMode(Full)` reads the timeline (`loadWave`, the web's
/// tab shows it too), then `save` → `port.downloadFile(id, null, path)` →
/// `GET /share/file/<id>` with no `fmt` — and no `X-NS-Background`: the SPA's
/// `<a download>` is the person's own request, not background work.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_whole_file_saved_sends_what_the_web_sends() {
    let bench = Bench::start(&ARCHIVED_ALL);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    open_share(&core, &row).await;

    let mark = bench.wire_mark();
    core.share_waveform(&row.key).await.expect("the timeline");
    let bytes = core
        .download_share_file(&row.key, None, scratch(&dir, "whole.wav"))
        .await
        .expect("the file");
    assert_eq!(bytes, WAV_60_S, "the archive as it is, every byte");
    bench.assert_wire(mark, "trackactions/share-file");
    done(core, dir);
}

/// [27] « Partager… » → « Extrait » → « Télécharger »: the timeline, then the
/// default selection (nothing plays: `ClipSelection.initial(duration, null)`
/// = 0 → 30 s, the web's `defaultSelection`) in MP3 — `GET /share/clip/<id>?start=
/// 0.000&end=30.000&fmt=mp3`, no `X-NS-Background`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_clip_saved_sends_what_the_web_sends() {
    let bench = Bench::start(&ARCHIVED_ALL);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    open_share(&core, &row).await;

    let mark = bench.wire_mark();
    let wave = core.share_waveform(&row.key).await.expect("the timeline");
    assert!(
        wave.duration > 30.0,
        "a timeline longer than the default clip: {}",
        wave.duration
    );
    let bytes = core
        .download_share_clip(&row.key, 0.0, 30.0, "mp3", scratch(&dir, "clip.mp3"), false)
        .await
        .expect("the clip");
    assert!(bytes > 0, "the server cut a clip");
    bench.assert_wire(mark, "trackactions/share-clip");
    done(core, dir);
}

/// [26] « Extrait » → « Pré-écoute »: `ShareSheetModel.togglePreview` opens
/// the title's audition — `GET /stream/<id>`, no `q` (the archive as it is,
/// `api.streamUrl(ref)`), never a `/share/clip` cut — and the decoder reads it
/// in order. ONE request for the whole listen: the file honours ranges, so
/// nothing else is asked while what plays has arrived. Normalization off (the
/// web's default): no `/gains`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_clip_preview_streams_the_title_like_the_web() {
    let bench = Bench::start(&ARCHIVED_ALL);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    open_share(&core, &row).await;
    core.share_waveform(&row.key)
        .await
        .expect("the tab's timeline");

    let mark = bench.wire_mark();
    let audition = Arc::new(
        core.open_audition(&row.key, None, scratch(&dir, "preview.part"))
            .await
            .expect("the stream"),
    );
    assert_eq!(
        audition.size(),
        Some(WAV_60_S),
        "a finished file: its length is known"
    );
    let heard = listen(Arc::clone(&audition), 0, u64::MAX).await;
    assert_eq!(
        heard.len() as u64,
        WAV_60_S,
        "the decoder read the whole title"
    );
    assert_eq!(&heard[..4], b"RIFF", "the archive's own bytes");
    // A second listen of the clip (the edges moved): the bytes are here.
    let again = listen(Arc::clone(&audition), 44 + 8000 * 10, 8000 * 5).await;
    assert!(again.iter().all(|b| *b == 0x80), "the silent samples");
    assert_eq!(audition.requests(), 1, "one request for both listens");
    audition.close();
    bench.assert_wire(mark, "trackactions/share-preview");
    done(core, dir);
}

/// [26] The same with normalization on: `setMode(Clip)` asks the title's
/// loudness with the timeline (`ensurePreviewGain` → ONE `POST /gains`, the
/// row has none), then « Pré-écoute » streams it. A second sheet on the same
/// title asks nothing more for its loudness (`gaincache.js`'s kept answer).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_normalized_preview_learns_its_loudness_like_the_web() {
    let bench = Bench::start(&ARCHIVED_ALL);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    open_share(&core, &row).await;

    let mark = bench.wire_mark();
    let (gain, wave) = tokio::join!(core.preview_gain(&row.key), core.share_waveform(&row.key));
    assert_eq!(
        gain.expect("the loudness read"),
        None,
        "the bench measured none"
    );
    wave.expect("the timeline");
    let audition = Arc::new(
        core.open_audition(&row.key, None, scratch(&dir, "preview.part"))
            .await
            .expect("the stream"),
    );
    listen(Arc::clone(&audition), 0, 256 * 1024).await;
    audition.close();
    bench.assert_wire(mark, "trackactions/share-preview-normalized");

    let after = bench.wire_mark();
    assert_eq!(core.preview_gain(&row.key).await.expect("kept"), None);
    assert!(
        bench.wire_since(after, 0).is_empty(),
        "the kept answer costs no request"
    );
    done(core, dir);
}

/// [26] A seek far past what arrived (a tap at the end of a long title on a
/// slow link) re-asks the server from that byte — `Range: bytes=<n>-`, what a
/// browser's element does — and the bytes it answers are the file's. The read
/// ahead stops [`nz_core::actions::READ_AHEAD_BYTES`] past the decoder, so the
/// first request never brought them.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_far_seek_in_a_preview_asks_from_its_byte() {
    let bench = Bench::start(&["--audio-all", "--audio-all-seconds", "1200"]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    let size = 44 + 8000 * 1200;
    let audition = Arc::new(
        core.open_audition(&row.key, None, scratch(&dir, "seek.part"))
            .await
            .expect("the stream"),
    );
    assert_eq!(audition.size(), Some(size));
    listen(Arc::clone(&audition), 0, 64 * 1024).await;
    let mark = bench.wire_mark();
    let tail = listen(Arc::clone(&audition), size - 4000, u64::MAX).await;
    assert_eq!(tail.len(), 4000, "up to the last byte");
    assert!(tail.iter().all(|b| *b == 0x80), "the file's own samples");
    assert_eq!(audition.requests(), 2, "the start, then the seek");
    let asked = bench.wire_since(mark, 1);
    let seek = asked
        .iter()
        .find(|line| line.p.starts_with("/api/stream/"))
        .expect("the seek's request");
    assert!(seek.h.contains_key("Range"), "asked from a byte: {seek:?}");
    assert!(
        !seek.h.contains_key("X-NS-Background"),
        "the person's own listen"
    );
    audition.close();
    done(core, dir);
}

/// [17] ⋯ → « Remplacer le titre… » → a candidate's « Écouter »:
/// `TrackActionsModel.toggleAudition` → the candidate's audition at the web's
/// quality (FLAC: no `q`, `replace.js#togglePreview` with `get(quality)`), its
/// level from the candidate's gain (no `/gains`), then « Arrêter l'écoute ».
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_candidate_heard_sends_what_the_web_sends() {
    let bench = Bench::start(&["--lost-upload", "--audio-all", "--audio-all-seconds", "60"]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    open_menu(&core, &row);
    let answer = core
        .replace_candidates(&row.key, "", false)
        .await
        .expect("the candidates");
    let twin = answer.candidates.first().expect("the twin").clone();

    let mark = bench.wire_mark();
    let audition = Arc::new(
        core.open_audition(&twin.key, None, scratch(&dir, "audition.part"))
            .await
            .expect("the candidate's stream"),
    );
    listen(Arc::clone(&audition), 0, 128 * 1024).await;
    audition.close();
    bench.assert_wire(mark, "trackactions/replace-audition");
    done(core, dir);
}

/// The file the person picks in `trackactions.mjs#OWN_FILE`: 3 s of a tone,
/// tagged, as FLAC.
fn own_file(dir: &std::path::Path) -> PathBuf {
    let path = dir.join("mon-titre.flac");
    let made = std::process::Command::new("ffmpeg")
        .args([
            "-v",
            "error",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=3",
        ])
        .args(["-metadata", "title=Mon titre", "-metadata", "artist=Moi"])
        .arg(&path)
        .status()
        .expect("ffmpeg is on PATH");
    assert!(made.success(), "ffmpeg could not make the file");
    path
}

/// [16] ⋯ → « Remplacer le titre… » → « Importer mon fichier »:
/// `TrackActionsModel.replaceWithFile` → `replace_with_upload` — `POST
/// /upload` (multipart, no `X-NS-Background`: `api.upload` sends none), then
/// the imported row replaces the title (row 15's `POST /replace` and its
/// refreshes and job).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_replacement_by_my_own_file_sends_what_the_web_sends() {
    let bench = Bench::start(&["--lost-upload"]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    let file = own_file(&dir);

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    core.replace_candidates(&row.key, "", false)
        .await
        .expect("the candidates");
    let started = core
        .replace_with_upload(&row.key, &file.display().to_string(), "mon-titre.flac")
        .await
        .expect("uploaded and accepted");
    assert_eq!(
        started.title, "Mon titre",
        "the toast names the imported row"
    );
    let report = watch(&core, started.report).await;
    assert!(report.ok, "the server's job swapped the title: {report:?}");
    bench.assert_wire(mark, "trackactions/replace-upload");
    let after = core
        .playlist(&bench.small_playlist())
        .await
        .expect("the playlist again");
    assert_eq!(
        after.rows[0].title, "Mon titre",
        "the person's own file took the title's place"
    );
    done(core, dir);
}

/// [20] ⋯ → « Étiqueter le genre… »: `GenreTagHost` → `GenresModel.openSheet`
/// → `trackSheet` — the vocabulary and the title's own read TOGETHER — then
/// the first chip: `sheetLabel` → `genre_sheet_label` → `POST /genre/label
/// {track, tag}` and the verdict re-read (`GET /analysis/<uuid>`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_genre_tagged_from_the_menu_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir, page) = on_the_page(&bench, 2).await;
    let row = page.rows[0].clone();
    let core = Arc::new(core);
    let studio = nz_core::genres::Studio::start(Arc::clone(&core));

    let mark = bench.wire_mark();
    open_menu(&core, &row);
    let sheet = studio.track(&row.id).await.expect("the sheet");
    let first = studio
        .ranked(&sheet.reference, "")
        .into_iter()
        .next()
        .expect("a genre to pick");
    studio
        .label_from_sheet(&row.id, Some(first.id))
        .await
        .expect("labelled");
    bench.assert_wire(mark, "trackactions/genre-tag");
    drop(studio);
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
