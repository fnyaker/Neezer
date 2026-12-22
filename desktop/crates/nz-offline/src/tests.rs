//! The rules of the queue, proven: a set fetched track by track, a cause kept
//! and shown, a dead link that is not a verdict, a restart mid-file that
//! resumes, and rule 1 measured on a shared link.
//!
//! Moved here with the worker (SC4). The two benches that play real audio
//! through the engine's opener stayed in the desktop app with that adapter, and
//! the `#[gpui::test]` one too: this crate links no GPUI and no output device.

use std::sync::Arc;
use std::time::{Duration, Instant};

use nz_api::{Api, Lane, Quality, TrackId};
use nz_cache::{DownloadState, DownloadTrack};

use super::*;
use crate::testing::*;

/// A chosen playlist is downloaded track by track, and the files land in
/// the person's own directory (never the LRU's).
#[test]
fn a_chosen_playlist_is_fetched_track_by_track() {
    let scratch = Scratch::new("fetch");
    let store = scratch.store();
    let ids = ["d1", "d2", "d3", "d4", "d5"];
    let server = TestServer::start(Link::new(None), body_map(&ids, 4096));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());

    service.choose("playlist", "p1", "Soirée", choices(&ids));
    assert!(
        wait_for(Duration::from_secs(20), || {
            service.snapshot().progress.done == ids.len()
        }),
        "the five tracks were fetched: {:?}",
        service.snapshot().progress
    );

    let snapshot = service.snapshot();
    assert_eq!(snapshot.sets.len(), 1);
    assert_eq!(snapshot.sets[0].done, ids.len());
    assert_eq!(snapshot.sets[0].title, "Soirée");
    assert_eq!(snapshot.progress.bytes, 5 * 4096);
    assert!(snapshot.failures.is_empty());
    for id in ids {
        let path = service.local(id).map(|(path, _)| path);
        assert!(path.is_some_and(|path| path.is_file()), "{id} is on disk");
    }
    // The file is under the offline directory, which no cache cap reaches.
    let offline = store.offline_dir();
    assert!(
        service
            .local("d1")
            .is_some_and(|(path, _)| path.starts_with(&offline)),
        "downloads live in their own directory"
    );
}

/// A server verdict is the track's cause, kept with the row and printed
/// (rule 2) — and the worker moves on to the next track.
#[test]
fn a_failure_keeps_its_cause_and_the_queue_moves_on() {
    let scratch = Scratch::new("failure");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["ok"], 2048));
    server.script(
        "gone",
        Script {
            status: 404,
            headers: Vec::new(),
            body: r#"{"error":"no such track"}"#.to_owned(),
        },
    );
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());

    service.choose("album", "a1", "Album", choices(&["gone", "ok"]));
    assert!(wait_for(Duration::from_secs(20), || {
        let snapshot = service.snapshot();
        snapshot.progress.failed == 1 && snapshot.progress.done == 1
    }));

    let snapshot = service.snapshot();
    assert_eq!(snapshot.failures.len(), 1);
    assert_eq!(snapshot.failures[0].track, "gone");
    assert!(
        snapshot.failures[0].cause.contains("404"),
        "the cause is the server's own: {}",
        snapshot.failures[0].cause
    );
    assert_eq!(snapshot.failures[0].title, "Titre gone");

    // « Réessayer » really re-asks the server (and the same cause comes
    // back, which is the point: the cause is the server's, not a count).
    let asked = server.hits("gone");
    service.retry_failures();
    assert!(
        wait_for(Duration::from_secs(10), || {
            let snapshot = service.snapshot();
            snapshot.progress.failed == 1 && server.hits("gone") > asked
        }),
        "« Réessayer » re-asked the server and kept the cause"
    );
    assert_eq!(service.snapshot().failures.len(), 1);
    assert!(service.snapshot().failures[0].cause.contains("404"));
}

/// A title the server says has NO playable source (`410`) is a final verdict,
/// and not a red failure that stays in the list: the row and its set membership
/// leave, the note names it, the queue moves on and the set can finish.
#[test]
fn an_unavailable_title_leaves_the_queue_instead_of_staying_a_failure() {
    let scratch = Scratch::new("unavailable");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["ok"], 2048));
    server.script(
        "dead",
        Script {
            status: 410,
            headers: vec![("Content-Type".to_owned(), "application/json".to_owned())],
            body: r#"{"error":"track unavailable","unavailable":true}"#.to_owned(),
        },
    );
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());

    service.choose("album", "a1", "Album", choices(&["dead", "ok"]));
    assert!(wait_for(Duration::from_secs(20), || {
        let snapshot = service.snapshot();
        snapshot.progress.done == 1 && snapshot.progress.pending == 0
    }));
    let snapshot = service.snapshot();
    assert_eq!(
        snapshot.progress.failed, 0,
        "an unavailable title is not a failure"
    );
    assert!(snapshot.failures.is_empty(), "{:?}", snapshot.failures);
}

/// Deezer being unreachable says nothing about the TITLE: the server's own
/// `retry_in` makes it a « later », never a stored failure.
#[test]
fn a_provider_that_cannot_be_reached_is_a_wait_not_a_failure() {
    let scratch = Scratch::new("provider-later");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["cold"], 2048));
    for _ in 0..2 {
        server.script(
            "cold",
            Script {
                status: 503,
                headers: vec![
                    ("X-NS-Error".to_owned(), "deezer-unreachable".to_owned()),
                    ("Content-Type".to_owned(), "application/json".to_owned()),
                ],
                body: r#"{"error":"deezer unreachable","retry_in":1}"#.to_owned(),
            },
        );
    }
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());
    service.set_retry_policy_for_test(crate::service::RetryPolicy {
        floor: Duration::from_millis(100),
        cap: Duration::from_millis(300),
        attempts: 8,
    });

    service.choose("playlist", "p1", "Froid", choices(&["cold"]));
    assert!(
        wait_for(Duration::from_secs(40), || service.snapshot().progress.done
            == 1),
        "the title came once the provider answered: hits={} {:?}",
        server.hits("cold"),
        service.snapshot().progress
    );
    assert_eq!(service.snapshot().progress.failed, 0);
}

/// A server that says "later" is not a verdict about the track: the row
/// stays pending and the download completes once the answer comes.
#[test]
fn a_queued_track_is_retried_and_never_marked_failed() {
    let scratch = Scratch::new("queued");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["cold"], 3072));
    for _ in 0..2 {
        server.script(
            "cold",
            Script {
                status: 503,
                headers: vec![
                    ("Retry-After".to_owned(), "1".to_owned()),
                    ("Content-Type".to_owned(), "application/json".to_owned()),
                ],
                body: r#"{"queued":true}"#.to_owned(),
            },
        );
    }
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());

    service.choose("playlist", "p1", "Froid", choices(&["cold"]));
    assert!(
        wait_for(Duration::from_secs(30), || {
            service.snapshot().progress.done == 1
        }),
        "the queued track was fetched: hits={} {:?}",
        server.hits("cold"),
        service.snapshot().progress
    );
    let snapshot = service.snapshot();
    assert_eq!(snapshot.progress.failed, 0, "a 503 is never a failure");
    assert!(
        server.hits("cold") >= 3,
        "one refusal, one repeat, then the body: {} arrivals",
        server.hits("cold")
    );
}

/// A dead link keeps the work PENDING and the state says so: nothing is
/// lost, nothing is marked failed, and the worker waits for the network.
#[test]
fn a_dead_link_keeps_the_work_queued() {
    let scratch = Scratch::new("dead");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["d1"], 1024));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api.clone(), runtime.handle().clone());

    service.choose("playlist", "p1", "Hors ligne", choices(&["d1"]));
    assert!(wait_for(Duration::from_secs(20), || {
        service.snapshot().progress.done == 1
    }));

    // The link goes: the next job cannot start.
    api.set_online(false);
    service.choose("playlist", "p2", "Encore", choices(&["d2"]));
    assert!(
        wait_for(Duration::from_secs(5), || {
            service.snapshot().state == WorkerState::Offline
        }),
        "the state names the link: {:?}",
        service.snapshot().state
    );
    let snapshot = service.snapshot();
    assert_eq!(snapshot.progress.failed, 0, "a dead link is not a verdict");
    assert_eq!(snapshot.progress.pending, 1);
}

/// A pause stops the queue between two tracks, and resuming picks it up.
#[test]
fn a_pause_stops_the_queue_and_a_resume_continues_it() {
    let scratch = Scratch::new("pause");
    let store = scratch.store();
    let ids: Vec<String> = (0..60).map(|index| format!("t{index}")).collect();
    let borrowed: Vec<&str> = ids.iter().map(String::as_str).collect();
    let server = TestServer::start(Link::new(Some(200_000.0)), body_map(&borrowed, 4096));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());

    service.choose("playlist", "p1", "Long", choices(&borrowed));
    assert!(wait_for(Duration::from_secs(10), || {
        service.snapshot().progress.done >= 1
    }));
    service.pause();
    assert!(wait_for(Duration::from_secs(10), || {
        matches!(
            service.snapshot().state,
            WorkerState::Paused | WorkerState::Pausing
        )
    }));
    std::thread::sleep(Duration::from_millis(600));
    let stopped = service.snapshot().progress.done;
    std::thread::sleep(Duration::from_millis(800));
    assert_eq!(
        service.snapshot().progress.done,
        stopped,
        "a paused worker fetches nothing"
    );
    assert!(stopped < borrowed.len(), "the pause came before the end");

    service.resume();
    assert!(wait_for(Duration::from_secs(60), || {
        service.snapshot().progress.done == borrowed.len()
    }));
}

/// Taking a set back deletes its files, and only its files.
#[test]
fn a_removed_set_takes_its_files_back() {
    let scratch = Scratch::new("remove");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["keep", "drop"], 2048));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());

    service.choose("playlist", "p1", "Gardée", choices(&["keep"]));
    service.choose("playlist", "p2", "Retirée", choices(&["drop"]));
    assert!(wait_for(Duration::from_secs(20), || {
        service.snapshot().progress.done == 2
    }));
    let dropped = service.local("drop").map(|(path, _)| path).expect("a file");

    service.drop_set("playlist", "p2");
    assert!(wait_for(Duration::from_secs(10), || {
        service.snapshot().sets.len() == 1
    }));
    assert!(!dropped.exists(), "the removed set's file is gone");
    assert!(service.local("keep").is_some(), "the other set survives");
    assert_eq!(service.snapshot().progress.done, 1);
}

/// A job interrupted by a restart is `active` in the store: the next start of
/// the worker picks it up instead of starting the set over (rule 2).
#[test]
fn an_interrupted_download_resumes_after_a_restart() {
    let scratch = Scratch::new("restart");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["done", "cut"], 4096));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);

    // What the previous process left: one published track, one row the crash
    // caught mid-write.
    let downloads = store.downloads();
    downloads
        .add_set(
            "42",
            "playlist",
            "p1",
            "Voyage",
            &[
                DownloadTrack {
                    track: TrackId::new("done"),
                    quality: Quality::Opus320,
                },
                DownloadTrack {
                    track: TrackId::new("cut"),
                    quality: Quality::Opus320,
                },
            ],
        )
        .expect("the set");
    let partial = downloads
        .reserve("42", &TrackId::new("done"), Quality::Opus320)
        .expect("reserve");
    std::fs::write(&partial, vec![1u8; 4096]).expect("write");
    downloads
        .complete("42", &TrackId::new("done"), 4096)
        .expect("complete");
    downloads
        .mark("42", &TrackId::new("cut"), DownloadState::Active, None)
        .expect("mark");

    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());
    assert!(
        wait_for(Duration::from_secs(20), || {
            service.snapshot().progress.done == 2
        }),
        "the interrupted row was fetched: {:?}",
        service.snapshot().progress
    );
    assert_eq!(
        server.hits("done"),
        0,
        "what was published is never fetched again"
    );
    assert!(server.hits("cut") >= 1, "the interrupted track was resumed");
    assert_eq!(service.snapshot().progress.failed, 0);
}

/// The play cache's cap holds: one sweep brings it back under, and it never
/// reaches a download.
#[test]
fn the_play_cache_cap_is_enforced_and_never_touches_a_download() {
    let scratch = Scratch::new("cap");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["kept"], 8192));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());

    service.choose("playlist", "p1", "Hors ligne", choices(&["kept"]));
    assert!(wait_for(Duration::from_secs(20), || {
        service.snapshot().progress.done == 1
    }));
    let download = service.local("kept").map(|(path, _)| path).expect("a file");

    // Three play-cache entries of 256 kB against a 512 kB cap.
    for index in 0..3 {
        let track = TrackId::new(format!("cached-{index}"));
        let partial = store
            .play_cache()
            .reserve(&track, Quality::Opus320)
            .expect("reserve");
        std::fs::write(&partial, vec![7u8; 256 * 1024]).expect("write");
        store
            .play_cache()
            .complete(&track, Quality::Opus320, 256 * 1024)
            .expect("complete");
    }
    let before = store.play_cache().total_bytes().expect("bytes");
    assert_eq!(before, 3 * 256 * 1024);

    service.set_play_cache_cap(512 * 1024);
    assert!(
        wait_for(Duration::from_secs(10), || {
            store.play_cache().total_bytes().unwrap_or(before) <= 512 * 1024
        }),
        "the sweep brought the cache under its cap"
    );
    assert!(
        download.is_file(),
        "a cap on the play cache never deletes a download"
    );
    assert!(service.snapshot().play_cache_bytes <= 512 * 1024);
}

/// The offline-only filter keeps what is on the device, by the entry's own
/// reference (what the queue builders call when the link is down).
#[test]
fn the_offline_only_filter_keeps_the_downloaded_tracks() {
    let scratch = Scratch::new("filter");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["here"], 2048));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());
    service.choose("playlist", "p1", "Sur l'appareil", choices(&["here"]));
    assert!(wait_for(Duration::from_secs(20), || {
        service.snapshot().progress.done == 1
    }));

    let entries = vec!["here".to_owned(), "elsewhere".to_owned()];
    let kept = keep_downloaded_with(Some(&service), entries.clone(), |entry| Some(entry.clone()));
    assert_eq!(kept, vec!["here".to_owned()], "seul le titre local reste");
    // No service: the filter is transparent (nothing is known to be local).
    let all = keep_downloaded_with(None, entries.clone(), |entry| Some(entry.clone()));
    assert_eq!(all.len(), 2);
}

/// **A restart mid-download.** The worker is stopped while a track is being
/// written (the app quitting), and a NEW worker over the same store finishes
/// the set: the interrupted row is `active`, never published, and the file it
/// was writing is fetched again rather than trusted.
#[test]
fn a_restart_mid_download_resumes_the_set() {
    in_its_own_process("tests::the_restart_bench_in_its_own_process");
}

#[test]
#[ignore = "run by its parent, a process of its own (RSS neighbours)"]
fn the_restart_bench_in_its_own_process() {
    let scratch = Scratch::new("mid-restart");
    let store = scratch.store();
    let ids: Vec<String> = (0..40).map(|index| format!("r{index}")).collect();
    let borrowed: Vec<&str> = ids.iter().map(String::as_str).collect();
    // A link slow enough to catch the worker in the middle of a body.
    let server = TestServer::start(Link::new(Some(120_000.0)), body_map(&borrowed, 64 * 1024));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);

    let first = Offline::start(store.clone());
    first.configure(api.clone(), runtime.handle().clone());
    first.choose("playlist", "p1", "Voyage", choices(&borrowed));
    assert!(
        wait_for(Duration::from_secs(20), || {
            let progress = first.snapshot().progress;
            progress.done >= 1 && progress.pending > 1
        }),
        "the set is being downloaded: {:?}",
        first.snapshot().progress
    );
    first.shutdown();
    let stopped_at = first.snapshot().progress.done;
    // A stopped worker publishes nothing more.
    std::thread::sleep(Duration::from_millis(600));
    assert_eq!(first.snapshot().progress.done, stopped_at);
    drop(first);
    // The interruption landed mid-body: exactly one row is `active` in the
    // store, which is what the next start resumes (a row published before
    // the stop is `done` and is never fetched again).
    let jobs = store.downloads().pending("42", 100).expect("the queue");
    let active = jobs
        .iter()
        .filter(|job| job.state == DownloadState::Active)
        .count();
    assert_eq!(active, 1, "one track was interrupted while being written");
    // What the SERVER says it sent, per track: the acceptance counts bytes
    // fetched, never a file's size on disk (a published file looks the same
    // whether it came down once or twice).
    let published: Vec<String> = ids
        .iter()
        .filter(|id| {
            store
                .downloads()
                .local("42", &TrackId::new((*id).clone()))
                .expect("the store")
                .is_some()
        })
        .cloned()
        .collect();
    let before: Vec<(String, usize, u64)> = published
        .iter()
        .map(|id| (id.clone(), server.hits(id), server.delivered(id)))
        .collect();
    println!(
        "interrompu : {active} titre actif, {stopped_at} publiés, {} restants, \
             {} octets déjà livrés pour eux",
        jobs.len(),
        before.iter().map(|(_, _, bytes)| *bytes).sum::<u64>()
    );

    let second = Offline::start(store.clone());
    second.configure(api, runtime.handle().clone());
    assert!(
        wait_for(Duration::from_secs(60), || {
            second.snapshot().progress.done == borrowed.len()
        }),
        "the restarted worker finished the set: {:?}",
        second.snapshot().progress
    );
    assert_eq!(
        second.snapshot().progress.failed,
        0,
        "an interruption is not a failure"
    );
    // A file that was published before the stop costs neither a request nor
    // a byte the second time (`an_interrupted_download_resumes_after_a_restart`
    // proves the store's half; this is the server's own count).
    for (id, hits, bytes) in &before {
        assert_eq!(
            server.hits(id),
            *hits,
            "{id} was published before the stop and is never asked again"
        );
        assert_eq!(server.delivered(id), *bytes, "{id} cost no further byte");
    }
    // The row the crash caught was resumed, and no track was fetched twice.
    for id in &ids {
        assert!(
            second.local(id).is_some(),
            "{id} is on disk after the restart"
        );
    }
}
/// **A session change mid-download does NOT touch the runtime.**
///
/// Signing out and in again swaps the `Api` (`Offline::configure`) and leaves
/// the thread and the runtime it borrows alone: only the app CLOSING joins it,
/// which is why a logout cannot panic `nz-bulk` — the shared panic is a
/// lifetime, not a session. The two people's queues also stay apart (the store
/// keys a row by owner), so the new session never fetches the previous
/// person's row.
#[test]
fn a_session_change_mid_download_keeps_the_worker_and_separates_the_queues() {
    in_its_own_process("tests::the_account_bench_in_its_own_process");
}

#[test]
#[ignore = "run by its parent, a process of its own (a panic hook is process-wide)"]
fn the_account_bench_in_its_own_process() {
    let panics = Panics::install();
    let scratch = Scratch::new("account");
    let store = scratch.store();
    let mine = ["mine1", "mine2"];
    let server = TestServer::start(
        Link::new(Some(50_000.0)),
        body_map(&["mine1", "mine2", "theirs"], 64 * 1024),
    );
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch); // owner 42
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());
    service.choose("playlist", "p1", "Ma liste", choices(&mine));
    assert!(
        wait_for(Duration::from_secs(20), || {
            service.snapshot().running.is_some()
        }),
        "the first account's queue runs: {:?}",
        service.snapshot().progress
    );

    // Somebody else signs in: `configure` swaps the client, nothing else.
    let theirs = api_for(&server, &store, &scratch);
    theirs.set_owner(Some("7".to_owned()));
    service.configure(theirs, runtime.handle().clone());
    service.choose_track(Choice::new("theirs", "Leur titre"));
    assert!(
        wait_for(Duration::from_secs(20), || service
            .local("theirs")
            .is_some()),
        "the new session's download runs: {:?}",
        service.snapshot().progress
    );
    // The previous person's queue is untouched, and their remaining track was
    // not fetched with the new session.
    let left = store.downloads().pending("42", 100).expect("the queue");
    assert!(
        left.iter()
            .any(|job| job.track.as_str() == "mine2" && job.state == DownloadState::Pending),
        "the previous account's queue is kept: {:?}",
        left.iter()
            .map(|job| (job.track.as_str(), job.state))
            .collect::<Vec<_>>()
    );
    assert!(
        store
            .downloads()
            .local("42", &TrackId::new("mine2"))
            .expect("the store")
            .is_none(),
        "the new session does not download into the previous account's library"
    );
    println!(
        "changement de compte : « theirs » téléchargé, {} ligne(s) gardées pour 42",
        left.len()
    );
    service.shutdown();
    drop(runtime);
    assert!(
        panics.take().is_empty(),
        "a session change must not panic the worker"
    );
}
/// The gates get 25 % of the stream's rate, not 25 % of 25 %: the client takes the
/// share, so the meter hands it the rate. And a stream that ended gives the link
/// back even when the queue is paused (a LAN serve is Bulk work too).
#[test]
fn the_gates_cap_is_a_quarter_of_the_stream_and_ends_with_it() {
    let scratch = Scratch::new("cap-once");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&[], 0));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api.clone(), runtime.handle().clone());
    service.pause();

    // A rate far above the 64 kB/s floor, whatever this machine is doing.
    service.note_stream(1);
    std::thread::sleep(Duration::from_millis(260));
    service.note_stream(400_000_000);
    let rate = service.stream_rate_for_test();
    assert!(rate > 4 * nz_api::lanes::BULK_MIN_BYTES_PER_S);
    assert_eq!(api.gates().bulk_cap(), Some(rate * 25 / 100));

    service.age_stream_for_test(Duration::from_secs(5));
    assert!(
        wait_for(Duration::from_secs(10), || api.gates().bulk_cap().is_none()),
        "a finished stream still caps a paused queue: {:?}",
        api.gates().bulk_cap()
    );
    service.shutdown();
}

/// The stream ends while a title is coming down at the cap: the cap goes with the
/// stream, not with the title (30 MB at 64 kB/s is eight minutes).
#[test]
fn a_title_in_progress_drops_the_cap_of_a_stream_that_ended() {
    let scratch = Scratch::new("cap-mid-title");
    let store = scratch.store();
    // 8 MiB at the 64 kB/s floor is two minutes: it only ends if the cap goes.
    let server = TestServer::start(Link::new(None), body_map(&["long"], 8 * 1024 * 1024));
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api.clone(), runtime.handle().clone());
    service.note_stream(1);
    std::thread::sleep(Duration::from_millis(260));
    service.note_stream(1);
    assert_eq!(
        api.gates().bulk_cap(),
        Some(nz_api::lanes::BULK_MIN_BYTES_PER_S)
    );
    service.choose("track", "long", "Long", choices(&["long"]));
    assert!(
        wait_for(Duration::from_secs(20), || service
            .snapshot()
            .running
            .is_some_and(|running| running.bytes > 0)),
        "the title is coming down"
    );
    service.age_stream_for_test(Duration::from_secs(5));
    assert!(
        wait_for(Duration::from_secs(20), || service.is_downloaded("long")),
        "the rest came at full speed: {:?}",
        service.snapshot().running
    );
    service.shutdown();
}

// --- the acceptance ----------------------------------------------------

/// **Rule 1, measured.** A 200-track playlist is downloaded through
/// `Lane::Bulk` while a stream is being read like the player reads one: the
/// stream keeps its share of the link (the drop is under 30 %), because the
/// meter feeds the Bulk cap at 25 % of it.
///
/// The link is a shared token bucket (400 kB/s) rather than loopback's
/// unlimited bandwidth, so the measurement is the rule and not the kernel.
#[test]
fn a_two_hundred_track_download_keeps_the_playing_streams_share() {
    in_its_own_process("tests::the_share_bench_in_its_own_process");
}

/// The bench itself: see the parent above for why it has a process of its
/// own.
#[test]
#[ignore = "run by its parent, a process of its own (RSS neighbours)"]
fn the_share_bench_in_its_own_process() {
    let scratch = Scratch::new("share");
    let store = scratch.store();
    let ids: Vec<String> = (0..200).map(|index| format!("bulk{index}")).collect();
    let borrowed: Vec<&str> = ids.iter().map(String::as_str).collect();
    let mut bodies = body_map(&borrowed, 8 * 1024);
    bodies.insert("alone".to_owned(), filler(6 * 1024 * 1024, 1));
    bodies.insert("shared".to_owned(), filler(6 * 1024 * 1024, 2));
    let server = TestServer::start(Link::new(Some(800_000.0)), bodies);
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api.clone(), runtime.handle().clone());

    // Phase 1: the stream has the link to itself.
    // Four seconds, not two: the first half second of phase 2 still has the
    // cap the ALONE phase measured, and a short window weighs that
    // transient far too heavily (measured 38 % at 2 s, 22–29 % at 3–4 s).
    let window = Duration::from_secs(4);
    let alone = read_stream(&runtime, &api, &service, "alone", window);

    // Phase 2: 200 tracks download at the same time.
    service.choose("playlist", "p1", "Voyage", choices(&borrowed));
    assert!(
        wait_for(Duration::from_secs(10), || {
            let snapshot = service.snapshot();
            snapshot.progress.pending > 0 || snapshot.progress.active > 0
        }),
        "the queue started"
    );
    // Let the meter converge before measuring: the cap still carries the
    // ALONE phase's rate for the first few hundred milliseconds, and the two
    // sockets' buffers absorb a burst on top of it. What this test is about
    // is the steady state, which is what a person lives through.
    std::thread::sleep(Duration::from_secs(1));
    let shared = read_stream(&runtime, &api, &service, "shared", window);

    // The mechanism, on its own: the cap the meter armed is a quarter of the
    // stream it measured, never under 64 kB/s.
    let cap = api.gates().bulk_cap().expect("the meter armed the cap");
    let quarter = (alone / 4.0) as u64;
    println!(
        "bulk cap armed at {cap} B/s for a stream measured at {alone:.0} B/s (quarter {quarter})"
    );
    assert!(
        cap <= quarter + quarter / 10,
        "the Bulk cap is 25 % of the playing stream: {cap} against {quarter}"
    );

    let drop = (1.0 - shared / alone) * 100.0;
    println!(
        "playing stream: {alone:.0} B/s alone, {shared:.0} B/s while 200 tracks download \
             ({drop:.1} % drop, budget 30 %)"
    );
    assert!(
        drop < 30.0,
        "the playing stream kept at least 70 % of its throughput (measured {drop:.1} % drop)"
    );
    assert!(
        drop > 5.0,
        "the downloads really were competing (measured {drop:.1} % drop)"
    );
    let snapshot = service.snapshot();
    assert!(
        snapshot.progress.done > 0,
        "the bulk lane made progress: {:?}",
        snapshot.progress
    );
    // Close like the app does: the worker is joined before its runtime goes
    // (`NetRuntime::drop`), which is the contract this bench used to break.
    service.shutdown();
}

/// Read a `Lane::User` stream the way a player does — chunk by chunk, for
/// `window` — and answer the average throughput, feeding the meter the
/// player's reader feeds in the app.
fn read_stream(
    runtime: &tokio::runtime::Runtime,
    api: &Api,
    service: &Offline,
    id: &str,
    window: Duration,
) -> f64 {
    let mut response = runtime
        .block_on(api.stream(Lane::User, &TrackId::new(id), Quality::Opus320, None, None))
        .expect("a stream");
    let started = Instant::now();
    let mut bytes = 0u64;
    while started.elapsed() < window {
        match runtime.block_on(response.chunk()) {
            Ok(Some(chunk)) => {
                bytes += chunk.len() as u64;
                service.note_stream(chunk.len() as u64);
            }
            Ok(None) => break,
            Err(error) => panic!("stream {id}: {}", error.cause_fr()),
        }
    }
    let elapsed = started.elapsed().as_secs_f64();
    bytes as f64 / elapsed
}

/// **A process ending mid-download: the last `Offline` clone joins `nz-bulk`
/// before the runtime it borrows goes.**
///
/// This is D13's pitfall in the crate's own words (the fix PR #246 landed): the
/// worker owns its thread, `shutdown` and `Drop` both join it, `Stop` abandons a
/// body in flight through `select!`, and nothing `catch_unwind`s the panic away.
/// The desktop's `NetRuntime` bench proves the app's global does the same; this
/// one proves the CRATE's contract, which is what the mobile core relies on when
/// it drops its runtime.
#[test]
fn dropping_the_worker_joins_it_before_its_runtime_goes() {
    in_its_own_process("tests::the_drop_bench_in_its_own_process");
}

#[test]
#[ignore = "run by its parent, a process of its own (a panic hook is process-wide)"]
fn the_drop_bench_in_its_own_process() {
    let panics = Panics::install();
    let scratch = Scratch::new("drop");
    let store = scratch.store();
    let ids: Vec<String> = (0..20).map(|index| format!("d{index}")).collect();
    let borrowed: Vec<&str> = ids.iter().map(String::as_str).collect();
    // A body in flight, and a Bulk cap that makes the worker SLEEP between its
    // chunks: that sleep is the timer tokio asserts on once its runtime goes.
    let server = TestServer::start(Link::new(Some(400_000.0)), body_map(&borrowed, 128 * 1024));
    let runtime = Arc::new(runtime());
    let api = api_for(&server, &store, &scratch);
    api.set_bulk_cap_from_stream(Some(8_000));
    let service = Offline::start(store.clone());
    service.configure(Arc::clone(&api), runtime.handle().clone());
    service.choose("playlist", "p1", "Voyage", choices(&borrowed));
    assert!(
        wait_for(Duration::from_secs(20), || {
            service
                .snapshot()
                .running
                .as_ref()
                .is_some_and(|running| running.bytes > 0)
        }),
        "a body is being written: {:?}",
        service.snapshot().running
    );

    // The process ends: the last handle goes, and only then its runtime.
    let closing = Instant::now();
    drop(service);
    let closed = closing.elapsed();
    drop(runtime);
    // A worker that outlived the drop would poll a shutdown runtime HERE.
    std::thread::sleep(Duration::from_millis(300));

    let recorded = panics.take();
    println!(
        "fermeture par le dernier handle : rendue en {closed:?}, {} panique(s)",
        recorded.len()
    );
    assert!(
        recorded.is_empty(),
        "no thread may panic while the process ends: {recorded:?}"
    );
    assert!(
        closed < Duration::from_millis(500),
        "the drop answered in {closed:?}, not behind the body in flight"
    );
    // The interrupted row stays `active` and its `.part` is on disk: the next
    // start resumes it, and an interruption is not a verdict (rule 2).
    let jobs = store.downloads().pending("42", 100).expect("the queue");
    assert_eq!(
        jobs.iter()
            .filter(|job| job.state == DownloadState::Active)
            .count(),
        1,
        "exactly the body in flight is interrupted: {jobs:?}"
    );
}

/// The picker is the SPA's (`Settings.svelte#QUALITIES`), and the settings keep
/// each of its six choices across a restart. It used to offer four.
#[test]
fn the_picker_offers_the_webs_six_and_keeps_each() {
    let offered: Vec<&str> = QUALITIES
        .iter()
        .map(|(quality, _, _)| quality.wire().unwrap_or("FLAC"))
        .collect();
    assert_eq!(
        offered,
        [
            "FLAC", "OPUS_320", "OPUS_256", "OPUS_192", "OPUS_128", "OPUS_64"
        ]
    );
    let scratch = Scratch::new("six-qualities");
    let store = scratch.store();
    for (quality, label, _) in QUALITIES {
        assert_eq!(quality_label(quality), label);
        let settings = Settings {
            quality,
            ..Settings::default()
        };
        settings.write(&store);
        assert_eq!(Settings::read(&store), settings, "{label}");
    }
}

/// The engine's window on a downloads directory and nothing else: no network.
struct OnlyTheDownload(std::path::PathBuf);

impl nz_audio::StreamOpener for OnlyTheDownload {
    fn open(
        &self,
        _id: &str,
        _quality: nz_audio::Quality,
        _start: Option<f64>,
        _from_byte: Option<u64>,
        _lane: nz_audio::Lane,
    ) -> Result<Box<dyn nz_audio::ByteStream>, nz_audio::SourceError> {
        Err(nz_audio::SourceError::Offline)
    }

    fn ready(
        &self,
        _id: &str,
        _quality: nz_audio::Quality,
    ) -> Result<nz_audio::StreamReady, nz_audio::SourceError> {
        Err(nz_audio::SourceError::Offline)
    }

    fn local(&self, _id: &str, _quality: nz_audio::Quality) -> Option<std::path::PathBuf> {
        Some(self.0.clone())
    }
}

/// Opus 256 has no rung in `nz_audio::Quality`, which is why the picker used to
/// leave it out. A real one is downloaded and heard, with the link cut.
#[test]
fn an_opus_256_download_plays() {
    let scratch = Scratch::new("opus-256");
    let store = scratch.store();
    let source = scratch.dir().join("tone.opus");
    let encoded = std::process::Command::new("ffmpeg")
        .args([
            "-hide_banner",
            "-loglevel",
            "error",
            "-y",
            "-f",
            "lavfi",
            "-i",
        ])
        .arg("aevalsrc=0.2*cos(2*PI*440*t):s=48000:d=5:c=stereo")
        .args(["-c:a", "libopus", "-b:a", "256k"])
        .arg(&source)
        .status()
        .is_ok_and(|status| status.success());
    if !encoded {
        assert!(
            std::env::var_os("NS_REQUIRE_FFMPEG").is_none(),
            "ffmpeg is required here"
        );
        return;
    }
    let bodies = [(
        "t256".to_owned(),
        Payload::Bytes(std::fs::read(&source).expect("the tone")),
    )]
    .into();
    let server = TestServer::start(Link::new(None), bodies);
    let runtime = runtime();
    let service = Offline::start(store.clone());
    service.configure(api_for(&server, &store, &scratch), runtime.handle().clone());
    service.set_quality(Quality::Opus256);
    service.choose("track", "t256", "Titre", choices(&["t256"]));
    assert!(wait_for(Duration::from_secs(20), || {
        service.snapshot().progress.done == 1
    }));
    let (path, quality) = service.local("t256").expect("on disk");
    assert_eq!(quality, Quality::Opus256);
    drop(server);

    let config = nz_audio::EngineConfig {
        spool_dir: store.audio_dir(),
        ..nz_audio::EngineConfig::default()
    };
    let (engine, mut sink) = nz_audio::Engine::new_offline(config, Arc::new(OnlyTheDownload(path)));
    engine.load("t256", nz_audio::Quality::Opus320, None);
    engine.play();
    let mut buffer = vec![0f32; 960];
    assert!(
        wait_for(Duration::from_secs(20), || {
            sink.render(&mut buffer);
            buffer.iter().any(|sample| sample.abs() > 0.05)
        }),
        "the tone is heard from the 256 kb/s file"
    );
}

/// A publication reaches a waiter through `events`, without a poll and without
/// a clock: the signal carries the `version` the snapshot now has.
#[test]
fn a_publication_wakes_a_waiter_with_its_version() {
    let scratch = Scratch::new("events");
    let service = Offline::start(scratch.store());
    let runtime = runtime();
    let mut events = service.events();
    let before = service.snapshot().version;

    service.set_quality(Quality::Opus128);
    assert!(
        runtime.block_on(events.changed()).is_ok(),
        "the publication wakes the waiter"
    );
    let seen = service.snapshot();
    assert_eq!(
        *events.borrow_and_update(),
        seen.version,
        "the signal IS the snapshot's version"
    );
    assert!(seen.version > before, "and it moved");
    assert_eq!(seen.settings.quality, Quality::Opus128);
    service.shutdown();
}

/// A fetcher that NAMES its source: the LAN's shape, where a peer can serve the
/// queue with no server at all (`docs/agents/lan-nodes.md`, LN11's addendum).
struct WithSource {
    has_source: bool,
    fetched: Arc<std::sync::atomic::AtomicUsize>,
}

impl Downloader for WithSource {
    fn reachable(&self) -> bool {
        self.has_source
    }

    fn fetch(
        &self,
        _track: &TrackId,
        _quality: Quality,
        part: &std::path::Path,
        _stop: &Stop,
        progress: &mut dyn Progress,
    ) -> Result<Fetched, Outcome> {
        self.fetched
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        std::fs::write(part, vec![0x22u8; 1024])
            .map_err(|error| Outcome::Failed(format!("écriture : {error}")))?;
        progress.total(Some(1024));
        progress.written(1024);
        Ok(Fetched {
            bytes: 1024,
            quality: Quality::Flac,
        })
    }
}

/// **A fetcher that has no source keeps the queue offline even with the link up.**
///
/// The gate asks the FETCHER, not `Api::is_online()`: a fetcher with nowhere to
/// fetch from must not spin, and must not be asked (0 calls).
#[test]
fn a_fetcher_with_no_source_keeps_the_queue_offline() {
    let scratch = Scratch::new("no-source");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["n1"], 1024));
    let api = api_for(&server, &store, &scratch);
    assert!(
        api.is_online(),
        "le lien est bon : c'est la SOURCE qui manque"
    );
    let downloaded = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let service = Offline::start(store.clone());
    service.configure_with(
        api,
        Arc::new(WithSource {
            has_source: false,
            fetched: Arc::clone(&downloaded),
        }),
    );
    service.choose("playlist", "p1", "Sans source", choices(&["n1"]));
    assert!(
        wait_for(Duration::from_secs(10), || {
            service.snapshot().state == WorkerState::Offline
        }),
        "the state names the missing source: {:?}",
        service.snapshot().state
    );
    assert_eq!(
        downloaded.load(std::sync::atomic::Ordering::Relaxed),
        0,
        "un fetcher sans source ne doit pas être appelé"
    );
    service.shutdown();
}

/// **A fetcher that HAS a source runs with the server unreachable**: this is the
/// trip without data, and the LAN is the source.
///
/// Measured: 1 track fetched, 1 published file, state never `Offline`.
#[test]
fn a_fetcher_that_has_a_source_runs_with_the_server_unreachable() {
    let scratch = Scratch::new("lan-source");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["n1"], 1024));
    let api = api_for(&server, &store, &scratch);
    api.set_online(false);
    let downloaded = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let service = Offline::start(store.clone());
    service.configure_with(
        api,
        Arc::new(WithSource {
            has_source: true,
            fetched: Arc::clone(&downloaded),
        }),
    );
    service.choose("playlist", "p1", "Depuis un pair", choices(&["n1"]));
    assert!(
        wait_for(Duration::from_secs(20), || {
            service.snapshot().progress.done == 1
        }),
        "le pair a servi la file : {:?}",
        service.snapshot()
    );
    assert_eq!(downloaded.load(std::sync::atomic::Ordering::Relaxed), 1);
    assert_ne!(
        service.snapshot().state,
        WorkerState::Offline,
        "un fetcher avec une source ne se déclare pas hors ligne"
    );
    service.shutdown();
}

/// A 503 that never ends, scripted `count` times for `id`.
fn refuse_forever(server: &TestServer, id: &str, retry_after: &str, count: usize) {
    for _ in 0..count {
        server.script(
            id,
            Script {
                status: 503,
                headers: vec![
                    ("Retry-After".to_owned(), retry_after.to_owned()),
                    ("Content-Type".to_owned(), "application/json".to_owned()),
                ],
                body: r#"{"error":"not archived yet","queued":true}"#.to_owned(),
            },
        );
    }
}

/// **Head-of-line blocking, gone.** The server answers a Bulk request for a
/// title it has not archived `503 Retry-After: 30`; one that can never be
/// archived is answered that forever. The worker used to wait up to 30 s and
/// then take the SAME oldest row again, so the title behind it never came.
///
/// Measured (this machine): title B lands in **~1.2 s** while A is still
/// refused (old code: B not fetched after 8 s — A was asked again every 30 s and
/// nothing else moved); A is never marked failed after one « later », and the
/// set says it is still working (`set_running`).
#[test]
fn a_title_the_server_cannot_serve_yet_does_not_block_the_queue() {
    let scratch = Scratch::new("head-of-line");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["b"], 4096));
    refuse_forever(&server, "a", "30", 50);
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());

    let started = Instant::now();
    service.choose("album", "a1", "Album", choices(&["a", "b"]));
    assert!(
        wait_for(Duration::from_secs(8), || service.local("b").is_some()),
        "B was fetched while A waits for the server: hits a={} b={} {:?}",
        server.hits("a"),
        server.hits("b"),
        service.snapshot().progress
    );
    println!(
        "B publié en {:.2} s, A demandé {} fois",
        started.elapsed().as_secs_f64(),
        server.hits("a")
    );
    assert_eq!(
        server.hits("a"),
        1,
        "A is not asked again before its wait (30 s)"
    );
    let snapshot = service.snapshot();
    assert_eq!(
        snapshot.progress.failed, 0,
        "one « later » is not a verdict"
    );
    assert_eq!(snapshot.progress.pending + snapshot.progress.active, 1);
    assert!(wait_for(Duration::from_secs(5), || service
        .snapshot()
        .waiting
        == 1));
    assert!(
        service.snapshot().set_running("album", "a1"),
        "the set still has a title to fetch"
    );
    service.shutdown();
}

/// **A title refused again and again becomes a failure WITH its cause**, after
/// a bounded number of spaced attempts (never a storm, never a queue that waits
/// forever). The policy is shortened for the test; the real one is 8 attempts
/// from the server's `Retry-After`, doubling to 10 min (~36 min in all).
///
/// Measured: 3 requests for A (the policy's 3 attempts), then
/// `failed == 1` with « le serveur n'a pas pu préparer ce titre (3 essais en
/// 0 s) », and the set is settled (`set_running` false) so its « Réessayer »
/// is reachable.
#[test]
fn a_title_refused_again_and_again_fails_with_its_cause() {
    let scratch = Scratch::new("refused");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&[], 0));
    refuse_forever(&server, "a", "0", 20);
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.set_retry_policy_for_test(crate::service::RetryPolicy {
        floor: Duration::from_millis(50),
        cap: Duration::from_millis(200),
        attempts: 3,
    });
    service.configure(api, runtime.handle().clone());
    service.choose("album", "a1", "Album", choices(&["a"]));
    assert!(
        wait_for(Duration::from_secs(20), || service
            .snapshot()
            .progress
            .failed
            == 1),
        "A became a failure: hits={} {:?}",
        server.hits("a"),
        service.snapshot()
    );
    let snapshot = service.snapshot();
    println!("cause : {}", snapshot.failures[0].cause);
    assert_eq!(server.hits("a"), 3, "exactly the policy's attempts");
    assert!(
        snapshot.failures[0]
            .cause
            .contains("le serveur n'a pas pu préparer ce titre"),
        "{}",
        snapshot.failures[0].cause
    );
    assert!(!snapshot.set_running("album", "a1"), "settled, not running");
    assert_eq!(snapshot.waiting, 0, "its history went with the verdict");
    service.shutdown();
}

/// **A cut body resumes with `Range`** (rule 3: a flaky link). The server
/// serves an archived file (`Accept-Ranges: bytes`, a length) and cuts the
/// first body at 50 %: the second request asks `bytes=150000-` and appends.
///
/// Measured: **300 000 bytes** served for a 300 000-byte file (old code:
/// 450 000 = 1.5×, the `.part` was deleted and the title fetched again whole),
/// 2 requests, and the published file is byte-for-byte the server's pattern.
#[test]
fn a_cut_body_resumes_from_where_it_stopped() {
    const SIZE: usize = 300_000;
    let scratch = Scratch::new("resume-range");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["r"], SIZE));
    server.serve_ranges();
    server.cut_once("r", SIZE / 2);
    let runtime = runtime();
    let api = api_for(&server, &store, &scratch);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());
    service.choose("album", "a1", "Album", choices(&["r"]));
    assert!(
        wait_for(Duration::from_secs(30), || service.local("r").is_some()),
        "the title landed: {:?}",
        service.snapshot()
    );
    let served = server.delivered("r");
    println!(
        "servis : {served} octets pour {SIZE}, {} requêtes",
        server.hits("r")
    );
    assert!(
        served <= SIZE as u64 + 64 * 1024,
        "the cut half was not fetched again: {served} bytes for {SIZE}"
    );
    assert_eq!(server.hits("r"), 2, "the cut, then the resume");
    let (path, _) = service.local("r").expect("published");
    let bytes = std::fs::read(path).expect("the file");
    assert_eq!(bytes.len(), SIZE);
    assert!(
        bytes
            .iter()
            .enumerate()
            .all(|(index, byte)| *byte == (index as u8)),
        "the two halves are the server's one file, in order"
    );
    let leftovers: Vec<String> = std::fs::read_dir(store.offline_dir())
        .expect("dir")
        .filter_map(|entry| entry.ok())
        .map(|entry| entry.file_name().to_string_lossy().to_string())
        .filter(|name| name.contains(".part"))
        .collect();
    assert!(
        leftovers.is_empty(),
        "no `.part` nor stash left: {leftovers:?}"
    );
    service.shutdown();
}

/// **Cold start without a link**: what is on the disk is published at once —
/// the sets, the published titles, the bytes — with no network at all. The
/// worker used to describe the store only after a download step, which never
/// came offline: nothing downloaded was visible.
///
/// Measured: `downloaded = {"c1"}`, `progress.done = 1` within the first
/// loop, state « Hors ligne : reprise automatique », 0 requests while offline
/// (old code: `downloaded` empty after 5 s).
#[test]
fn a_cold_start_without_a_link_shows_what_is_on_the_device() {
    let scratch = Scratch::new("cold-offline");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["c1"], 2048));
    let runtime = runtime();
    {
        let api = api_for(&server, &store, &scratch);
        let service = Offline::start(store.clone());
        service.configure(api, runtime.handle().clone());
        service.choose("album", "a1", "Album", choices(&["c1"]));
        assert!(wait_for(Duration::from_secs(20), || service
            .local("c1")
            .is_some()));
        service.shutdown();
    }
    let hits = server.hits("c1");
    let api = api_for(&server, &store, &scratch);
    api.set_online(false);
    let service = Offline::start(store.clone());
    service.configure(api, runtime.handle().clone());
    assert!(
        wait_for(Duration::from_secs(5), || service
            .snapshot()
            .downloaded
            .contains("c1")),
        "the published title is listed offline: {:?}",
        service.snapshot()
    );
    let snapshot = service.snapshot();
    assert_eq!(snapshot.progress.done, 1);
    assert_eq!(snapshot.sets.len(), 1);
    assert!(service.local("c1").is_some(), "and playable");
    assert_eq!(server.hits("c1"), hits, "no request while offline");
    service.shutdown();
}

/// A fetcher that panics on one title and serves the others.
struct PanicsOn {
    track: &'static str,
    fetched: Arc<std::sync::atomic::AtomicUsize>,
}

impl Downloader for PanicsOn {
    fn fetch(
        &self,
        track: &TrackId,
        _quality: Quality,
        part: &std::path::Path,
        _stop: &Stop,
        progress: &mut dyn Progress,
    ) -> Result<Fetched, Outcome> {
        if track.as_str() == self.track {
            panic!("corps illisible");
        }
        self.fetched
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        std::fs::write(part, vec![0x33u8; 1024])
            .map_err(|error| Outcome::Failed(format!("écriture : {error}")))?;
        progress.total(Some(1024));
        progress.written(1024);
        Ok(Fetched {
            bytes: 1024,
            quality: Quality::Flac,
        })
    }
}

/// **A download that panics fails ITS title, with the panic as the cause, and
/// the queue goes on** — the owner's rule: a download that goes wrong never
/// takes the app (or the rest of the queue) down.
///
/// Measured: the panicking title is `failed` with « erreur interne du
/// téléchargement (corps illisible) », the two others are `done` (2 fetches),
/// and a title queued AFTER the panic still downloads — the `nz-bulk` thread is
/// alive. Before the fix the thread died on the panic: 0 titles after it.
#[test]
fn a_panicking_download_fails_its_title_and_the_queue_goes_on() {
    let scratch = Scratch::new("panicking-fetch");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["p1"], 1024));
    let api = api_for(&server, &store, &scratch);
    let fetched = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let service = Offline::start(store.clone());
    service.configure_with(
        api,
        Arc::new(PanicsOn {
            track: "boom",
            fetched: Arc::clone(&fetched),
        }),
    );
    service.choose(
        "playlist",
        "p1",
        "Avec un titre cassé",
        choices(&["a", "boom", "b"]),
    );
    assert!(
        wait_for(Duration::from_secs(20), || {
            let snapshot = service.snapshot();
            snapshot.progress.done == 2 && snapshot.progress.failed == 1
        }),
        "the queue went past the panicking title: {:?}",
        service.snapshot().progress
    );
    let failures = service.snapshot().failures;
    assert_eq!(failures.len(), 1);
    assert_eq!(failures[0].track, "boom");
    assert!(
        failures[0].cause.contains("corps illisible"),
        "the cause is the panic's own message: {}",
        failures[0].cause
    );

    // The worker thread survived: a title queued after the panic is fetched.
    service.choose_track(choices(&["c"]).remove(0));
    assert!(
        wait_for(Duration::from_secs(20), || service.snapshot().progress.done
            == 3),
        "a title queued after the panic still downloads: {:?}",
        service.snapshot().progress
    );
    assert_eq!(fetched.load(std::sync::atomic::Ordering::Relaxed), 3);
    service.shutdown();
}

/// Serves whatever quality it is asked for, and counts the asks per quality.
#[derive(Default)]
struct AtAskedQuality {
    asked: std::sync::Mutex<Vec<Quality>>,
}

impl Downloader for AtAskedQuality {
    fn fetch(
        &self,
        _track: &TrackId,
        quality: Quality,
        part: &std::path::Path,
        _stop: &Stop,
        progress: &mut dyn Progress,
    ) -> Result<Fetched, Outcome> {
        self.asked.lock().unwrap().push(quality);
        std::fs::write(part, vec![0x44u8; 256])
            .map_err(|error| Outcome::Failed(format!("écriture : {error}")))?;
        progress.total(Some(256));
        progress.written(256);
        Ok(Fetched {
            bytes: 256,
            quality,
        })
    }
}

/// **« Retélécharger en… »**: a set downloaded at Opus 128 is fetched again at
/// Opus 320 — every title asked once more at the new rung, the published files
/// now Opus 320, and the title stayed playable (listed as downloaded) the whole
/// time.
#[test]
fn a_set_downloads_again_at_another_quality() {
    let scratch = Scratch::new("requalify");
    let store = scratch.store();
    let server = TestServer::start(Link::new(None), body_map(&["r1"], 256));
    let api = api_for(&server, &store, &scratch);
    let fetcher = Arc::new(AtAskedQuality::default());
    let service = Offline::start(store.clone());
    service.configure_with(api, Arc::clone(&fetcher) as Arc<dyn Downloader>);

    let tracks: Vec<Choice> = ["r1", "r2"]
        .iter()
        .map(|id| {
            let mut choice = choices(&[id]).remove(0);
            choice.quality = Some(Quality::Opus128);
            choice
        })
        .collect();
    service.choose("playlist", "q1", "Deux titres", tracks);
    assert!(wait_for(Duration::from_secs(20), || service
        .snapshot()
        .progress
        .done
        == 2));
    assert_eq!(service.local("r1").map(|(_, q)| q), Some(Quality::Opus128));

    service.requalify_set("playlist", "q1", Quality::Opus320);
    assert!(
        wait_for(Duration::from_secs(20), || {
            fetcher.asked.lock().unwrap().len() == 4 && service.snapshot().progress.done == 2
        }),
        "both titles asked again: {:?}",
        fetcher.asked.lock().unwrap()
    );
    assert!(
        wait_for(Duration::from_secs(10), || {
            service.local("r1").map(|(_, q)| q) == Some(Quality::Opus320)
                && service.local("r2").map(|(_, q)| q) == Some(Quality::Opus320)
        }),
        "the new files are published at the new rung"
    );
    assert_eq!(
        &fetcher.asked.lock().unwrap()[2..],
        &[Quality::Opus320, Quality::Opus320]
    );
    service.shutdown();
}
