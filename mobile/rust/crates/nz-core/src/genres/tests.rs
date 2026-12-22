//! The studio's behaviour, proven against a fake server that speaks its routes
//! and COUNTS them: the SPA's request budget, the optimistic writes, the tree's
//! whole-answer contract, the ranking, the trainer's head — and the acceptance's
//! own number, a real engine that never underruns while a training run works.

use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use super::testing::{GenreServer, TempDir, cluster_vector};
use super::train::{self, MeasureSink, MeasureState, TrainingSink};
use super::*;

// --- the bench -----------------------------------------------------------------

/// One test's whole world, torn down in the order worker rule 5 demands: the
/// studio's job threads are joined BEFORE the runtime they borrow is dropped.
struct Bench {
    dir: TempDir,
    server: Arc<GenreServer>,
    /// Kept alive for the studio's own reads; a test switches the person on it.
    core: Arc<Core>,
    studio: Arc<Studio>,
    runtime: tokio::runtime::Runtime,
}

impl Bench {
    fn start(tag: &str) -> Bench {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .expect("a test runtime");
        let dir = TempDir::new(tag);
        let server = Arc::new(GenreServer::start());
        let core = runtime.block_on(server.core(&dir));
        // The bench's own setup (a version probe and a login) is not the studio's
        // budget: the counts start at zero.
        server.forget();
        let studio = Studio::start(Arc::clone(&core));
        Bench {
            dir,
            server,
            core,
            studio,
            runtime,
        }
    }

    /// Twelve labelled rows (six a genre) with their vectors: two artists a
    /// genre, so the trainer holds whole artists out.
    fn with_vectors(self) -> Bench {
        for index in 0..6 {
            self.server
                .store_vector(&format!("ht{index}"), &vector(index, 0));
            self.server
                .store_vector(&format!("fc{index}"), &vector(index, 1));
        }
        self.server.store_vector("p1", &vector(1, 0));
        self.server.store_vector("p2", &vector(1, 1));
        self
    }
}

impl Drop for Bench {
    fn drop(&mut self) {
        self.studio.shutdown();
    }
}

fn vector(index: usize, genre: usize) -> Vec<f32> {
    cluster_vector(index, genre)
}

// --- the request budget ----------------------------------------------------------

/// The first screen's own two reads, and a warm open that asks NOTHING.
#[test]
fn the_studio_costs_the_pages_own_two_requests() {
    let bench = Bench::start("studio-budget");
    let studio = &bench.studio;
    let status = bench.runtime.block_on(studio.studio()).expect("the status");
    assert_eq!(status.tags.len(), 7);
    assert_eq!(status.labelled, 74);
    assert!(status.model.is_none());
    assert!(status.extractor.available);
    assert_eq!(
        status.tags[0].count, 30,
        "the counts ride with the vocabulary"
    );
    let page = bench
        .runtime
        .block_on(studio.candidates(SORT_PLAYS, None))
        .expect("the candidates");
    assert_eq!(page.rows.len(), 2);
    assert_eq!(page.rows[0].reference, "1001");
    assert_eq!(page.rows[0].duration_s, 212);
    // The SPA's own two, and no more.
    assert_eq!(
        bench.server.routes(),
        [
            "GET /api/genre/status".to_owned(),
            "GET /api/genre/candidates".to_owned(),
        ],
        "cold open = 2 requests"
    );

    // Warm: both cards paint from the device's copy, in ZERO requests.
    bench.server.forget();
    assert_eq!(studio.cached_studio().expect("the copy").tags.len(), 7);
    assert_eq!(
        studio
            .cached_candidates(SORT_PLAYS)
            .expect("the page's copy")
            .rows
            .len(),
        2
    );
    assert_eq!(bench.server.count(), 0, "a warm open asks nothing");
}

/// The ranking reads the CANDIDATES' scores, not a second request.
#[test]
fn the_ranking_reads_the_page_it_already_has() {
    let bench = Bench::start("rank");
    let studio = &bench.studio;
    bench.runtime.block_on(studio.studio()).expect("the status");
    bench
        .runtime
        .block_on(studio.candidates(SORT_PLAYS, None))
        .expect("the candidates");
    bench.server.forget();
    let ranked = studio.ranked("1001", "");
    assert_eq!(ranked.len(), 7);
    assert_eq!(ranked[0].name, "Hardtek", "{ranked:?}");
    assert_eq!(ranked[0].head, Some(0.44));
    assert_eq!(ranked[1].name, "Frenchcore");
    // No opinion: the library's own use, then the name.
    assert_eq!(ranked[2].name, "Hardcore");
    let core_page = studio.ranked("1001", "core");
    let found: Vec<&str> = core_page.iter().map(|row| row.name.as_str()).collect();
    assert_eq!(found, ["Frenchcore", "Hardcore"]);
    let top = studio.ranked("1001", "FRENCHCORE");
    let accents: Vec<&str> = top.iter().map(|row| row.name.as_str()).collect();
    assert_eq!(accents, ["Frenchcore"]);
    assert_eq!(bench.server.count(), 0, "ranking a reference is local");
}

/// One tag applied is ONE write, and removing it is another — the SPA's rhythm of
/// one round trip per track (`Genres.svelte#label`).
#[test]
fn a_tag_is_one_write_and_its_removal_is_another() {
    let bench = Bench::start("label");
    bench
        .runtime
        .block_on(bench.studio.label("1001", Some(4)))
        .expect("the tag");
    bench
        .runtime
        .block_on(bench.studio.label("1001", None))
        .expect("the removal");
    assert_eq!(bench.server.count(), 2);
    assert_eq!(
        bench.server.labels(),
        [("1001".to_owned(), Some(4)), ("1001".to_owned(), None)]
    );
}

/// The tag sheet of one track (`GenreTagSheet.svelte#load`): the vocabulary
/// and the track's own read go out TOGETHER on every opening — the fake holds
/// the status until the track's read arrived, which only concurrent code sends
/// — and the ranking is kept so the sheet's search costs nothing after.
#[test]
fn the_tag_sheet_asks_its_two_reads_together_and_then_ranks_locally() {
    let bench = Bench::start("tag-sheet");
    bench
        .server
        .hold_until("/api/genre/status", &["/api/genre/track/1001"]);
    let sheet = bench
        .runtime
        .block_on(bench.studio.track("1001"))
        .expect("the sheet");
    assert_eq!(sheet.reference, "1001");
    assert_eq!(
        sheet.tag.as_ref().map(|tag| tag.name.as_str()),
        Some("Hardtek")
    );
    assert_eq!(
        bench.server.overlapped(),
        1,
        "the two were in flight at once"
    );
    let mut routes = bench.server.routes();
    routes.sort();
    assert_eq!(
        routes,
        ["GET /api/genre/status", "GET /api/genre/track/1001"]
    );
    let ranked = bench.studio.ranked("1001", "french");
    assert_eq!(ranked.len(), 1);
    assert_eq!(ranked[0].name, "Frenchcore");
    assert_eq!(bench.server.count(), 2);
    // A second sheet: the web reads the vocabulary again (2, never 1).
    bench.server.forget();
    bench
        .runtime
        .block_on(bench.studio.track("1002"))
        .expect("the second sheet");
    assert_eq!(bench.server.count(), 2);
}

/// A track read that fails is the web's `.catch(() => null)`: the sheet opens
/// on the vocabulary, with no tag and no ranking of its own — never closed.
#[test]
fn a_failing_track_read_still_opens_the_sheet() {
    let bench = Bench::start("tag-sheet-lenient");
    bench
        .server
        .break_code("/api/genre/track/1001", 500, "boom");
    let sheet = bench
        .runtime
        .block_on(bench.studio.track("1001"))
        .expect("the sheet opens anyway");
    assert_eq!(sheet.reference, "1001");
    assert!(sheet.tag.is_none());
    assert!(sheet.scores.is_empty());
    assert!(
        !bench.studio.ranked("1001", "").is_empty(),
        "the vocabulary is there to pick from"
    );
    // The vocabulary IS the sheet: its failure fails the sheet.
    bench.server.break_code("/api/genre/status", 500, "boom");
    assert!(bench.runtime.block_on(bench.studio.track("1002")).is_err());
}

/// The sheet's chip (`GenreTagSheet.svelte#apply`): the label, then the verdict
/// re-read for a row UUID (`refreshVerdict`); a provider id names no verdict.
#[test]
fn a_tag_from_the_sheet_rereads_the_verdict_of_a_row() {
    let bench = Bench::start("tag-sheet-verdict");
    let uuid = "1015e283-00ff-5d55-8dc7-91d2c78960bd";
    bench
        .runtime
        .block_on(bench.studio.label_from_sheet(uuid, Some(4)))
        .expect("labelled");
    assert_eq!(
        bench.server.routes(),
        [
            "POST /api/genre/label".to_owned(),
            format!("GET /api/analysis/{uuid}")
        ]
    );
    bench.server.forget();
    bench
        .runtime
        .block_on(bench.studio.label_from_sheet("1001", None))
        .expect("removed");
    assert_eq!(bench.server.routes(), ["POST /api/genre/label"]);
}

/// The studio outlives the person: another account signing in (or another
/// server) never ranks the last one's genres, never sends its tag ids, never
/// pushes its head. The vocabulary is read again for the new person
/// (MOBILERS02-12).
#[test]
fn another_person_never_sees_the_last_ones_vocabulary() {
    let bench = Bench::start("studio-owner").with_vectors();
    bench
        .runtime
        .block_on(bench.studio.studio())
        .expect("the status");
    bench
        .runtime
        .block_on(bench.studio.candidates(SORT_PLAYS, None))
        .expect("the candidates");
    assert_eq!(bench.studio.ranked("1001", "").len(), 7);

    let other: crate::core::Me =
        serde_json::from_str(r#"{"user":{"id":"u-other","name":"Autre","admin":true}}"#)
            .expect("a person");
    bench.core.set_me(Some(other));
    assert!(
        bench.studio.ranked("1001", "").is_empty(),
        "the last person's genres are not ranked for this one"
    );
    bench.server.forget();
    bench
        .runtime
        .block_on(bench.studio.track("1002"))
        .expect("the sheet");
    let mut routes = bench.server.routes();
    routes.sort();
    assert_eq!(
        routes,
        ["GET /api/genre/status", "GET /api/genre/track/1002"],
        "the new person's vocabulary is read with the sheet"
    );
}

/// Every tree write answers the WHOLE tree, and undo puts it back — the screen
/// paints the server's answer, never its own guess.
#[test]
fn a_tree_edit_answers_the_whole_tree_and_undo_puts_it_back() {
    let bench = Bench::start("tree");
    let studio = &bench.studio;
    let tree = bench.runtime.block_on(studio.tree()).expect("the tree");
    assert_eq!(tree.nodes, 6);
    assert_eq!(tree.edges, 5);
    assert!(tree.default_tree);
    assert_eq!(tree.roots, ["Hardcore", "Hardhouse"]);
    assert!(!tree.can_undo);

    let moved = bench
        .runtime
        .block_on(studio.tree_add("Hardstyle", "Hardcore", 1.0))
        .expect("the link");
    assert_eq!(moved.edges, 6, "the answer is the whole tree");
    assert!(moved.can_undo);
    assert_eq!(
        bench.server.last_body_of("POST", "/api/genre/tree/edge"),
        Some(r#"{"child":"Hardstyle","parent":"Hardcore","weight":1.0}"#.to_owned())
    );

    let undone = bench
        .runtime
        .block_on(studio.tree_undo())
        .expect("the undo");
    assert_eq!(undone.edges, 5);
    assert_eq!(
        bench.server.routes().len(),
        3,
        "read, write, undo — no more"
    );
}

/// A genre cannot be its own parent, and the server is never asked: a cycle is
/// refused before the request.
#[test]
fn a_genre_is_never_its_own_parent() {
    let bench = Bench::start("tree-cycle");
    let error = bench
        .runtime
        .block_on(bench.studio.tree_add("Gabber", "Gabber", 1.0))
        .expect_err("the refusal");
    assert_eq!(error.kind(), "invalid");
    assert_eq!(bench.server.count(), 0);
}

/// The rows a list draws are flattened from the copy: expanding a branch or
/// typing a search costs ZERO requests.
#[test]
fn the_tree_rows_are_local() {
    let bench = Bench::start("tree-rows");
    bench
        .runtime
        .block_on(bench.studio.tree())
        .expect("the tree");
    bench.server.forget();
    let closed = bench.studio.tree_rows(Vec::new(), "");
    assert_eq!(closed.len(), 2, "Hardcore and Hardhouse have no parent");
    let mut open = vec!["Hardcore".to_owned()];
    let rows = bench.studio.tree_rows(open.clone(), "");
    assert_eq!(rows[0].name, "Hardcore");
    assert!(rows[0].open);
    assert_eq!(rows.len(), 5, "{rows:?}");
    open.push("Hardcore/Gabber".to_owned());
    let deep = bench.studio.tree_rows(open, "");
    assert!(deep.iter().any(|row| row.key == "Hardcore/Gabber/Hardtek"));
    // A search keeps the match under EVERY parent it sits under, plus the chain
    // above each — the page's `shown` walks paths, not names.
    let searched = bench.studio.tree_rows(Vec::new(), "hardtek");
    assert_eq!(searched.len(), 4, "{searched:?}");
    assert_eq!(bench.server.count(), 0, "the tree is local after one read");
}

/// A refusal reaches the caller with the server's own code, not a bare status.
#[test]
fn a_refusal_keeps_its_cause() {
    let bench = Bench::start("refusal");
    bench
        .server
        .break_code("/api/genre/tree/reset", 409, "cycle");
    let error = bench
        .runtime
        .block_on(bench.studio.tree_reset())
        .expect_err("the refusal");
    assert_eq!(error.kind(), "conflict", "{error}");
    assert!(format!("{error}").contains("cycle"), "{error}");
}

/// The *Modèle* tab: two reads cold, zero warm.
#[test]
fn the_model_tab_costs_two_requests_then_nothing() {
    let bench = Bench::start("model-tab");
    bench
        .runtime
        .block_on(bench.studio.studio())
        .expect("the status");
    bench.server.forget();
    let tab = bench
        .runtime
        .block_on(bench.studio.model_tab())
        .expect("the tab");
    assert!(!tab.relabel.expect("relabel").running);
    assert_eq!(tab.construction.expect("construction").missing, 2);
    assert_eq!(bench.server.count(), 2);
    bench.server.forget();
    let warm = bench.studio.cached_model_tab();
    assert_eq!(warm.construction.expect("the copy").measured, 50);
    assert_eq!(bench.server.count(), 0);
}

/// The tab's two reads go out TOGETHER, as the page's `onMount` fires them:
/// the fake holds `/genre/relabel` until the other has arrived, which
/// only concurrent code sends (MOBILERS02-09). One round trip, not two.
#[test]
fn the_model_tab_asks_its_two_reads_together() {
    let bench = Bench::start("model-tab-together");
    bench
        .server
        .hold_until("/api/genre/relabel", &["/api/genre/construction"]);
    let tab = bench
        .runtime
        .block_on(bench.studio.model_tab())
        .expect("the tab");
    assert!(tab.relabel.is_some() && tab.construction.is_some());
    assert_eq!(
        bench.server.overlapped(),
        1,
        "the two were in flight at once"
    );
    assert_eq!(bench.server.count(), 2);
}

/// One card's read failing does not blank the other: each card stands on
/// its own answer, as each of the page's loaders has its own `catch`.
#[test]
fn a_failed_card_leaves_the_other() {
    let bench = Bench::start("model-tab-partial");
    bench.server.break_code("/api/genre/relabel", 500, "boom");
    let tab = bench
        .runtime
        .block_on(bench.studio.model_tab())
        .expect("one card out of two");
    assert!(tab.relabel.is_none());
    assert_eq!(tab.construction.expect("construction").missing, 2);
    let warm = bench.studio.cached_model_tab();
    assert!(warm.construction.is_some(), "kept");

    // Both failing is the tab's own failure, with its cause.
    let bench = Bench::start("model-tab-down");
    for route in ["/api/genre/relabel", "/api/genre/construction"] {
        bench.server.break_code(route, 403, "forbidden");
    }
    let error = bench
        .runtime
        .block_on(bench.studio.model_tab())
        .expect_err("nothing to show");
    assert!(format!("{error}").contains("administrateurs"), "{error}");
}

/// The embed job says what it is doing while it runs, and its failures keep their
/// causes (rule 2): a stateless fake would never exercise the second poll.
#[test]
fn the_embed_job_is_polled_until_it_ends() {
    let bench = Bench::start("embed");
    let started = bench
        .runtime
        .block_on(bench.studio.embed_start(false))
        .expect("start");
    assert!(started.running, "the first answer is the running job");
    let next = bench
        .runtime
        .block_on(bench.studio.embed())
        .expect("the poll");
    assert!(next.running, "still running on the first poll");
    let done = bench
        .runtime
        .block_on(bench.studio.embed())
        .expect("the poll");
    assert!(!done.running, "and finished on the second");
    assert_eq!(done.done, 119);
    assert_eq!(done.failed, 1);
    assert_eq!(done.causes[0].reason, "ffmpeg a disparu");
    assert_eq!(done.failures[0].title, "Casse");
}

/// The scope is what `webui/genre.py#_bulk_tracks` reads: an artist alone, or
/// the page's tracks alone. Both, or neither, never travels.
#[test]
fn a_bulk_scope_is_tracks_or_an_artist_never_both() {
    let bench = Bench::start("bulk");
    bench
        .runtime
        .block_on(
            bench
                .studio
                .bulk_preview_scope(&[], Some("77"), "Frenchcore"),
        )
        .expect("an artist's preview");
    assert_eq!(
        bench.server.last_body_of("POST", "/api/genre/bulk/preview"),
        Some(r#"{"artist":"77","tag":"Frenchcore"}"#.to_owned())
    );
    let before = bench.server.count();
    for (tracks, artist) in [(vec![], None), (vec!["2001".to_owned()], Some("77"))] {
        let refused = bench.runtime.block_on(bench.studio.bulk_preview_scope(
            &tracks,
            artist,
            "Frenchcore",
        ));
        assert!(refused.is_err(), "{tracks:?} with {artist:?} is refused");
    }
    assert_eq!(bench.server.count(), before, "nothing travelled");
}

/// The bulk sheet: the preview says which tracks disagree, and applying is one
/// write of the tracks the person kept.
#[test]
fn a_bulk_preview_names_the_disagreements() {
    let bench = Bench::start("bulk");
    let preview = bench
        .runtime
        .block_on(bench.studio.bulk_preview_scope(
            &["2001".to_owned(), "2002".to_owned(), "2003".to_owned()],
            None,
            "Frenchcore",
        ))
        .expect("the preview");
    assert_eq!(preview.rows.len(), 3);
    assert!(preview.rows[0].same);
    assert_eq!(preview.rows[1].disagree, "tag");
    assert_eq!(preview.rows[1].current.as_deref(), Some("Gabber"));
    assert_eq!(preview.rows[2].disagree, "model");
    assert_eq!(preview.rows[2].opinion.as_deref(), Some("Hardtek"));
    assert_eq!(preview.counts.other_tag, 1);
    assert!(!preview.head_active, "no head yet: the counting says so");
    assert_eq!(
        bench.server.last_body_of("POST", "/api/genre/bulk/preview"),
        Some(r#"{"tag":"Frenchcore","tracks":["2001","2002","2003"]}"#.to_owned())
    );
    let applied = bench
        .runtime
        .block_on(
            bench
                .studio
                .bulk_apply(&["2002".to_owned(), "2003".to_owned()], "Frenchcore"),
        )
        .expect("the apply");
    assert_eq!(applied.applied, 2);
    assert_eq!(applied.missing, 0);
    let empty = bench
        .runtime
        .block_on(bench.studio.bulk_apply(&[], "Frenchcore"))
        .expect_err("an empty apply is refused");
    assert_eq!(empty.kind(), "invalid");
}

/// « Arrêter » (or leaving the screen) cuts the vectors' download: the run ends
/// while their request is still unanswered, not after every batch.
#[test]
fn a_stopped_run_does_not_wait_for_its_vectors() {
    let bench = Bench::start("train-stop").with_vectors();
    let waiter = Arc::new(Waiter::default());
    bench
        .studio
        .subscribe_training(Arc::clone(&waiter) as Arc<dyn TrainingSink>);
    let mut held = crate::core::gate::hold(&bench.server.base(), "POST /api/genre/embeddings");
    bench.runtime.block_on(async {
        bench
            .studio
            .start_training(TrainMode::Auto, true)
            .expect("the run starts");
        held.arrived().await;
    });
    bench.studio.stop_training();
    assert_eq!(waiter.wait().as_deref(), Some("entraînement interrompu"));
    assert!(!bench.studio.training().running);
    held.release();
}

/// The trainer: twelve labelled rows with two clusters, two artists a genre. It
/// learns them, reports PROGRESS, says what it did, and its head is accepted by
/// the server.
#[test]
fn the_trainer_learns_the_labels_and_says_what_it_did() {
    let bench = Bench::start("train").with_vectors();
    let studio = Arc::clone(&bench.studio);
    let progress = Arc::new(AtomicUsize::new(0));
    let waiter = Arc::new(Waiter::default());
    studio.subscribe_training(Arc::clone(&progress_sink(&progress)) as Arc<dyn TrainingSink>);
    studio.subscribe_training(Arc::clone(&waiter) as Arc<dyn TrainingSink>);
    bench.runtime.block_on(async {
        studio
            .start_training(TrainMode::Auto, true)
            .expect("the run starts");
    });
    assert_eq!(waiter.wait(), None, "the run produced a head");
    let training = studio.training();
    assert!(!training.running);
    assert_eq!(training.stage, "terminé");
    assert!(
        progress.load(Ordering::SeqCst) > 0,
        "the run reported progress"
    );
    assert_eq!(training.examples, 12);
    let head = training.head.expect("a head");
    assert_eq!(head.examples, 12);
    assert_eq!(head.classes, 2);
    assert_eq!(head.dim, 2560);
    assert!(
        head.grouped,
        "two artists a genre: whole artists are held out"
    );
    assert!(head.balanced > 0.9, "balanced {}", head.balanced);
    assert!(head.fit_balanced > 0.9);
    assert_eq!(head.health.level, "good", "{:?}", head.health);
    assert_eq!(head.per_class.len(), 2);
    assert!(head.cleanup.is_empty(), "{:?}", head.cleanup);
    assert_eq!(
        head.seed, 1,
        "the driver pins the seed: a run repeats exactly"
    );

    // The server takes the head, and its relabel is the answer.
    let sent = bench
        .runtime
        .block_on(studio.send_head())
        .expect("the send");
    assert_eq!(sent.labels, 2);
    assert!(sent.relabel.expect("a relabel").running);
    let body = bench
        .server
        .last_body_of("PUT", "/api/genre/model")
        .expect("the put");
    assert!(body.contains("\"weights\""), "{body}");
    // No tree was read, so no family is claimed: a head with no family votes for
    // nothing rather than guessing one.
    assert!(!body.contains("families"), "{body}");

    // What the run cost: the labels, the vectors, the pool and its vectors.
    let routes = bench.server.routes();
    assert_eq!(routes[0], "GET /api/genre/labelled");
    assert_eq!(routes[1], "POST /api/genre/embeddings");
    assert_eq!(routes[2], "GET /api/genre/pool");
    assert_eq!(routes[3], "POST /api/genre/embeddings");
    assert_eq!(routes[4], "PUT /api/genre/model");
    assert_eq!(routes.len(), 5, "{routes:?}");
}

/// The head ships its labels' FAMILIES when the studio has read the tree: the
/// server then serves the family instead of falling back to its rules.
#[test]
fn a_sent_head_carries_the_trees_families() {
    let bench = Bench::start("train-families").with_vectors();
    bench
        .runtime
        .block_on(bench.studio.tree())
        .expect("the tree");
    let studio = Arc::clone(&bench.studio);
    let waiter = Arc::new(Waiter::default());
    studio.subscribe_training(Arc::clone(&waiter) as Arc<dyn TrainingSink>);
    bench.runtime.block_on(async {
        studio
            .start_training(TrainMode::Linear, false)
            .expect("the run starts");
    });
    assert_eq!(waiter.wait(), None);
    bench
        .runtime
        .block_on(studio.send_head())
        .expect("the send");
    let body = bench
        .server
        .last_body_of("PUT", "/api/genre/model")
        .expect("the put");
    assert!(body.contains("\"Frenchcore\":\"Hardcore\""), "{body}");
    assert!(
        !body.contains("\"Hardtek\":"),
        "Hardtek has no family: {body}"
    );
}

/// A second run while one is going is REFUSED, never silently doubled.
#[test]
fn a_second_run_is_refused_while_one_is_going() {
    let bench = Bench::start("train-twice").with_vectors();
    let studio = Arc::clone(&bench.studio);
    let waiter = Arc::new(Waiter::default());
    studio.subscribe_training(Arc::clone(&waiter) as Arc<dyn TrainingSink>);
    bench.runtime.block_on(async {
        studio
            .start_training(TrainMode::Linear, false)
            .expect("the first starts");
        let second = studio.start_training(TrainMode::Linear, false);
        assert!(second.is_err(), "a second run must be refused");
    });
    assert_eq!(waiter.wait(), None);
}

/// A job thread that cannot start (a process out of threads) leaves the job
/// NOT running, with its cause: the next start is accepted instead of being
/// refused « déjà en cours » until the app is killed (MOBILERS02-11).
#[test]
fn a_job_that_could_not_start_can_be_started_again() {
    let bench = Bench::start("spawn-failure");
    let studio = Arc::clone(&bench.studio);
    bench.runtime.block_on(async {
        super::FAIL_NEXT_SPAWN.with(|fail| fail.set(true));
        let refused = studio.start_measure().expect_err("no thread");
        assert_eq!(refused.kind(), "internal");
        assert!(
            !studio.measure().running,
            "a pass with no thread is not running"
        );
        assert!(studio.measure().stopped.is_some(), "its cause is kept");

        super::FAIL_NEXT_SPAWN.with(|fail| fail.set(true));
        studio
            .start_training(TrainMode::Linear, false)
            .expect_err("no thread");
        let training = studio.training();
        assert!(!training.running);
        assert_eq!(training.stage, "échec");
        assert!(training.cause.expect("a cause").contains("n'a pas démarré"));
    });
    let waiter = Arc::new(MeasureWaiter::default());
    studio.subscribe_measure(Arc::clone(&waiter) as Arc<dyn MeasureSink>);
    bench.runtime.block_on(async {
        studio.start_measure().expect("the next start is accepted");
    });
    waiter.wait();
}

/// A training run with no labels says so in French, as a CAUSE.
#[test]
fn a_run_without_labels_names_its_cause() {
    // A server whose `/genre/labelled` is empty: the studio has nothing to learn
    // from, and the sentence is the run's own (not a bare "failed").
    let bench = Bench::start("train-empty");
    bench.server.no_labels();
    let studio = Arc::clone(&bench.studio);
    let waiter = Arc::new(Waiter::default());
    studio.subscribe_training(Arc::clone(&waiter) as Arc<dyn TrainingSink>);
    bench.runtime.block_on(async {
        studio
            .start_training(TrainMode::Linear, false)
            .expect("starts");
    });
    let cause = waiter.wait().expect("the run failed with a cause");
    assert!(
        cause.contains("étiqueté") || cause.contains("empreinte"),
        "{cause}"
    );
    assert!(studio.training().head.is_none());
}

/// A sink that parks the test on the run's own END, never on a duration.
#[derive(Default)]
struct Waiter {
    done: Mutex<Option<Option<String>>>,
    changed: Condvar,
}

impl TrainingSink for Waiter {
    fn progress(&self, _stage: &str, _fraction: f64) {}

    fn finished(&self, _ok: bool, cause: Option<&str>) {
        let mut done = self.done.lock().unwrap_or_else(|err| err.into_inner());
        *done = Some(cause.map(str::to_owned));
        self.changed.notify_all();
    }
}

impl Waiter {
    fn wait(&self) -> Option<String> {
        let deadline = Instant::now() + Duration::from_secs(180);
        let mut done = self.done.lock().unwrap_or_else(|err| err.into_inner());
        while done.is_none() {
            let left = deadline.saturating_duration_since(Instant::now());
            assert!(!left.is_zero(), "the run never ended");
            let (next, timeout) = self
                .changed
                .wait_timeout(done, left)
                .unwrap_or_else(|err| err.into_inner());
            done = next;
            assert!(
                !timeout.timed_out() || done.is_some(),
                "the run never ended"
            );
        }
        done.clone().unwrap_or_default()
    }
}

/// A sink that only counts the progress messages.
fn progress_sink(counter: &Arc<AtomicUsize>) -> Arc<Counting> {
    Arc::new(Counting(Arc::clone(counter)))
}

struct Counting(Arc<AtomicUsize>);

impl TrainingSink for Counting {
    fn progress(&self, _stage: &str, _fraction: f64) {
        self.0.fetch_add(1, Ordering::SeqCst);
    }

    fn finished(&self, _ok: bool, _cause: Option<&str>) {}
}

// --- the measure pass ---------------------------------------------------------------

/// The measure pass on a server with nothing to measure: it ends at once, says
/// so, and its state is clean — the shape the card draws. Resuming is the
/// server's own cursor (`/analysis/todo?after=`), which `nz-analysis` owns.
#[test]
fn the_measure_pass_ends_on_an_empty_todo_list() {
    let bench = Bench::start("measure");
    let waiter = Arc::new(MeasureWaiter::default());
    bench
        .studio
        .subscribe_measure(Arc::clone(&waiter) as Arc<dyn MeasureSink>);
    bench.runtime.block_on(async {
        bench.studio.start_measure().expect("the measure starts");
    });
    waiter.wait();
    let state = bench.studio.measure();
    assert!(!state.running);
    assert_eq!(state.failed, 0, "{state:?}");
    assert!(state.causes.is_empty(), "{state:?}");
    // The plan gives the count the card shows, then one page of the list.
    assert_eq!(
        bench.server.routes(),
        ["GET /api/analysis/plan", "GET /api/analysis/todo"]
    );
}

/// The same refusal on every track is this device's, not the tracks': the pass
/// stops at the fifth instead of downloading the whole library's FLAC to fail
/// (`runner.js#SAME_MEASURE_FAILURES`). The count comes from the plan at once.
#[test]
fn the_same_measure_failure_five_times_ends_the_pass() {
    let bench = Bench::start("measure-same-failure");
    bench.server.set_unreadable(9);
    let waiter = Arc::new(MeasureWaiter::default());
    bench
        .studio
        .subscribe_measure(Arc::clone(&waiter) as Arc<dyn MeasureSink>);
    bench.runtime.block_on(async {
        bench.studio.start_measure().expect("the measure starts");
    });
    waiter.wait();
    let state = bench.studio.measure();
    assert_eq!((state.done, state.failed, state.total), (0, 5, 12));
    assert_eq!(state.causes.len(), 1, "{state:?}");
    let stopped = state.stopped.expect("the pass says why it ended");
    assert!(stopped.contains("5 échecs identiques"), "{stopped}");
    let streamed = bench
        .server
        .routes()
        .iter()
        .filter(|route| route.starts_with("GET /api/stream/"))
        .count();
    assert_eq!(streamed, 5, "no sixth FLAC");
}

/// Started while music plays, the pass downloads no track and says it waits;
/// the music stopping lets it go.
#[test]
fn the_pass_waits_while_music_plays() {
    let bench = Bench::start("measure-listening");
    bench.server.set_unreadable(1);
    bench.studio.set_listening(true);
    let gate = Arc::new(MeasureWaiter::default());
    bench
        .studio
        .subscribe_measure(Arc::clone(&gate) as Arc<dyn MeasureSink>);
    bench.runtime.block_on(async {
        bench.studio.start_measure().expect("the measure starts");
    });
    let state = bench.studio.measure();
    assert!(state.running && state.paused, "{state:?}");
    let streams = |bench: &Bench| {
        bench
            .server
            .routes()
            .iter()
            .filter(|route| route.starts_with("GET /api/stream/"))
            .count()
    };
    std::thread::sleep(Duration::from_millis(300));
    assert_eq!(streams(&bench), 0, "a FLAC travelled under the music");
    bench.studio.set_listening(false);
    gate.wait();
    assert_eq!(streams(&bench), 1);
    assert!(!bench.studio.measure().paused);
}

/// A screen opened AFTER the pass started (the person left the studio and came
/// back: a new model, a new listener) still sees it move and end. The pass is
/// held on its first event by a gate, the late listener subscribes, then the
/// gate opens: an event, not a clock (MOBILERS02-08).
#[test]
fn a_listener_subscribed_during_the_pass_sees_it_end() {
    let bench = Bench::start("measure-late");
    let gate = Arc::new(Gate::default());
    bench
        .studio
        .subscribe_measure(Arc::clone(&gate) as Arc<dyn MeasureSink>);
    bench.runtime.block_on(async {
        bench.studio.start_measure().expect("the measure starts");
    });
    gate.wait_entered();
    let late = Arc::new(MeasureWaiter::default());
    bench
        .studio
        .subscribe_measure(Arc::clone(&late) as Arc<dyn MeasureSink>);
    gate.open();
    late.wait();
    assert!(!bench.studio.measure().running);
}

/// A screen that closed takes its listener away: the next pass never calls it
/// (each studio visit is a new screen; without this every visit leaked one).
#[test]
fn an_unsubscribed_listener_is_never_called_again() {
    let bench = Bench::start("measure-unsubscribe");
    let gone = Arc::new(CountingMeasure::default());
    let token = bench
        .studio
        .subscribe_measure(Arc::clone(&gone) as Arc<dyn MeasureSink>);
    let kept = Arc::new(MeasureWaiter::default());
    bench
        .studio
        .subscribe_measure(Arc::clone(&kept) as Arc<dyn MeasureSink>);
    bench.studio.unsubscribe_measure(token);
    bench.studio.unsubscribe_measure(token);
    bench.runtime.block_on(async {
        bench.studio.start_measure().expect("the measure starts");
    });
    kept.wait();
    assert_eq!(
        gone.0.load(Ordering::SeqCst),
        0,
        "a closed screen was called"
    );

    let training = Arc::new(Counting(Arc::new(AtomicUsize::new(0))));
    let token = bench
        .studio
        .subscribe_training(Arc::clone(&training) as Arc<dyn TrainingSink>);
    bench.studio.unsubscribe_training(token);
    assert!(bench.studio.inner.train_sinks.lock().unwrap().is_empty());
}

#[derive(Default)]
struct CountingMeasure(AtomicUsize);

impl MeasureSink for CountingMeasure {
    fn changed(&self, _state: &MeasureState) {
        self.0.fetch_add(1, Ordering::SeqCst);
    }
}

/// A listener that parks the pass on its first event until the test opens it.
#[derive(Default)]
struct Gate {
    state: Mutex<(bool, bool)>,
    changed: Condvar,
}

impl MeasureSink for Gate {
    fn changed(&self, _state: &MeasureState) {
        let mut state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        state.0 = true;
        self.changed.notify_all();
        let deadline = Instant::now() + Duration::from_secs(60);
        while !state.1 {
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return;
            }
            state = self
                .changed
                .wait_timeout(state, left)
                .unwrap_or_else(|err| err.into_inner())
                .0;
        }
    }
}

impl Gate {
    fn wait_entered(&self) {
        let deadline = Instant::now() + Duration::from_secs(60);
        let mut state = self.state.lock().unwrap_or_else(|err| err.into_inner());
        while !state.0 {
            let left = deadline.saturating_duration_since(Instant::now());
            assert!(!left.is_zero(), "the pass never reported");
            state = self
                .changed
                .wait_timeout(state, left)
                .unwrap_or_else(|err| err.into_inner())
                .0;
        }
    }

    fn open(&self) {
        self.state.lock().unwrap_or_else(|err| err.into_inner()).1 = true;
        self.changed.notify_all();
    }
}

#[derive(Default)]
struct MeasureWaiter {
    done: Mutex<bool>,
    changed: Condvar,
}

impl MeasureSink for MeasureWaiter {
    fn changed(&self, state: &MeasureState) {
        if state.running {
            return;
        }
        let mut done = self.done.lock().unwrap_or_else(|err| err.into_inner());
        *done = true;
        self.changed.notify_all();
    }
}

impl MeasureWaiter {
    fn wait(&self) {
        let deadline = Instant::now() + Duration::from_secs(60);
        let mut done = self.done.lock().unwrap_or_else(|err| err.into_inner());
        while !*done {
            let left = deadline.saturating_duration_since(Instant::now());
            assert!(!left.is_zero(), "the measure pass never ended");
            let (next, _) = self
                .changed
                .wait_timeout(done, left)
                .unwrap_or_else(|err| err.into_inner());
            done = next;
        }
    }
}

// --- the acceptance: no underrun while training ---------------------------------------

/// A real engine, fed the way a device's callback feeds it, never underruns while
/// a training run works. The number is the mixer's own counter (`underruns`), not
/// a clock and not the RSS of a shared test process.
#[test]
fn a_training_run_never_starves_the_engine() {
    use std::sync::Arc as StdArc;

    use nz_audio::{
        ByteStream, Engine, EngineConfig, Quality, SourceError, StreamOpener, StreamReady,
    };

    struct Files(std::path::PathBuf);

    impl StreamOpener for Files {
        fn open(
            &self,
            _id: &str,
            _quality: Quality,
            _start: Option<f64>,
            _from_byte: Option<u64>,
            _lane: nz_audio::Lane,
        ) -> Result<Box<dyn ByteStream>, SourceError> {
            Err(SourceError::Message("bench: local files only".into()))
        }

        fn ready(&self, _id: &str, _quality: Quality) -> Result<StreamReady, SourceError> {
            Ok(StreamReady {
                ready: true,
                ranges: Some("bytes".to_owned()),
                ..StreamReady::default()
            })
        }

        fn local(&self, id: &str, _quality: Quality) -> Option<std::path::PathBuf> {
            (id == "tone").then(|| self.0.clone())
        }
    }

    let bench = Bench::start("underruns").with_vectors();
    let fixture = bench.dir.path().join("tone.flac");
    std::fs::write(
        &fixture,
        include_bytes!("../player/tests/fixtures/tone440.flac"),
    )
    .expect("the fixture");
    let (engine, mut sink) = Engine::new_external(
        EngineConfig {
            spool_dir: bench.dir.path().join("spool"),
            ..EngineConfig::default()
        },
        StdArc::new(Files(fixture)),
    );
    engine.load("tone", Quality::Flac, None);
    engine.set_volume(0.05);
    engine.play();

    // A matrix built ONCE, then trained again and again while the audio plays: the
    // work that could starve the mixer is the arithmetic, not the network.
    let matrix = bench
        .runtime
        .block_on(train::build_matrix(bench.studio.core(), false))
        .expect("the matrix");
    let stop = StdArc::new(AtomicBool::new(false));
    let runs = StdArc::new(AtomicUsize::new(0));
    let trainer_stop = StdArc::clone(&stop);
    let trainer_runs = StdArc::clone(&runs);
    let sleeper = bench.runtime.handle().clone();
    let worker = std::thread::Builder::new()
        .name("nz-genre-train".into())
        .stack_size(4 * 1024 * 1024)
        .spawn(move || {
            // The same niceness the job thread asks for (rule 1).
            let _ = nz_analysis::lower_priority(train::THREAD_NICE);
            while !trainer_stop.load(Ordering::SeqCst) {
                let again = train::Matrix {
                    prepared: matrix.prepared.clone(),
                    pool: Vec::new(),
                    pool_rows: 0,
                };
                let trainer = train::Trainer {
                    control: StdArc::new(nz_analysis::Control::default()),
                    sink: StdArc::new(Silent),
                };
                let _ = train::run_training(sleeper.clone(), again, TrainMode::Linear, &trainer);
                trainer_runs.fetch_add(1, Ordering::SeqCst);
            }
        })
        .expect("the trainer thread");

    // Feed the sink the way a device's callback does: 10 ms buffers, real time.
    let started = Instant::now();
    let mut peak = 0.0_f32;
    let mut rendered = 0usize;
    while started.elapsed() < Duration::from_secs(2) {
        let mut buffer = vec![0.0_f32; 480 * 2];
        sink.render(&mut buffer);
        for sample in &buffer {
            peak = peak.max(sample.abs());
        }
        rendered += 1;
        std::thread::sleep(Duration::from_millis(4));
    }
    let underruns = engine.underruns();
    stop.store(true, Ordering::SeqCst);
    engine.shutdown();
    let _ = worker.join();
    let done = runs.load(Ordering::SeqCst);
    println!(
        "acceptance: {rendered} buffers, peak {peak:.3}, {done} training runs, \
         underruns {underruns}"
    );
    assert!(peak > 0.001, "the tone played (peak {peak})");
    assert!(done > 0, "a training run happened while the audio played");
    assert_eq!(underruns, 0, "the training starved the mixer");
}

/// A sink nobody listens to.
struct Silent;

impl TrainingSink for Silent {
    fn progress(&self, _stage: &str, _fraction: f64) {}

    fn finished(&self, _ok: bool, _cause: Option<&str>) {}
}

// --- the model as a file, the extractor file, the explorer ----------------------
//
// `Genres.svelte`'s « Partager le modèle », `GenreExtractor.svelte`'s import and
// removal, `GenreLibrary.svelte`'s « Exploration automatique »: the SAME method,
// path and body as the page, and the page's count per gesture.

/// « Exporter »: ONE `GET /genre/share/export`, the body written to the file
/// the screen asked for, byte for byte.
#[test]
fn exporting_the_model_is_one_request_written_to_the_file() {
    let bench = Bench::start("share-export");
    let destination = bench.dir.path().join("exports/modele.nsgenre.json");
    let bytes = bench
        .runtime
        .block_on(bench.studio.share_export(&destination.to_string_lossy()))
        .expect("the export");
    assert_eq!(
        bench.server.routes(),
        ["GET /api/genre/share/export".to_owned()]
    );
    let written = std::fs::read_to_string(&destination).expect("the file");
    assert_eq!(written, super::testing::SHARE_FILE);
    assert_eq!(bytes, super::testing::SHARE_FILE.len() as u64);
    // The `.part` is gone: a reader never sees half a file.
    let leftovers: Vec<_> = std::fs::read_dir(destination.parent().expect("a folder"))
        .expect("the folder")
        .filter_map(Result::ok)
        .filter(|entry| entry.file_name().to_string_lossy().ends_with(".part"))
        .collect();
    assert!(leftovers.is_empty(), "{leftovers:?}");
}

/// A refused export carries the server's cause, and leaves no file behind.
#[test]
fn a_refused_export_says_why_and_writes_nothing() {
    let bench = Bench::start("share-export-refused");
    bench
        .server
        .break_code("/api/genre/share/export", 403, "forbidden");
    let destination = bench.dir.path().join("exports/modele.nsgenre.json");
    let error = bench
        .runtime
        .block_on(bench.studio.share_export(&destination.to_string_lossy()))
        .expect_err("refused");
    assert!(
        format!("{error:?}").contains("Réservé aux administrateurs"),
        "{error:?}"
    );
    assert!(!destination.exists());
    assert_eq!(bench.server.count(), 1);
}

/// Picking a file: the preview is ONE `POST /genre/share/preview` whose body IS
/// the parsed file; then « Importer » is ONE `POST /genre/share/import` with
/// `{file, head, tags}`; then the job is followed by polls until it ends —
/// preview + import + N polls, nothing else.
#[test]
fn preview_then_import_then_polls_send_the_pages_bodies() {
    let bench = Bench::start("share-import");
    let path = bench.dir.path().join("pick.nsgenre.json");
    std::fs::write(&path, super::testing::SHARE_FILE).expect("the picked file");
    let path = path.to_string_lossy().into_owned();
    let file: serde_json::Value =
        serde_json::from_str(super::testing::SHARE_FILE).expect("the file");

    let preview = bench
        .runtime
        .block_on(
            bench
                .studio
                .share_preview(&path, "modele-genres-2026-12-21.nsgenre.json"),
        )
        .expect("the preview");
    assert_eq!(
        bench.server.routes(),
        ["POST /api/genre/share/preview".to_owned()]
    );
    let sent: serde_json::Value = serde_json::from_str(
        &bench
            .server
            .last_body_of("POST", "/api/genre/share/preview")
            .expect("a body"),
    )
    .expect("JSON");
    assert_eq!(sent, file, "the preview's body is the file itself");
    assert_eq!(preview.name, "modele-genres-2026-12-21.nsgenre.json");
    assert_eq!(
        (
            preview.tags_total,
            preview.tags_local,
            preview.tags_deezer,
            preview.tags_already
        ),
        (3, 2, 1, 1)
    );
    assert_eq!(preview.new_genres, vec!["Zaag".to_owned()]);
    let head = preview.head.expect("the file's head");
    assert!(head.compatible);
    assert_eq!((head.labels, head.examples), (2, Some(120)));
    assert_eq!(head.balanced, Some(0.82));

    bench.server.forget();
    let imported = bench
        .runtime
        .block_on(bench.studio.share_import(&path, true, true))
        .expect("the import");
    assert_eq!(
        bench.server.routes(),
        ["POST /api/genre/share/import".to_owned()]
    );
    let sent: serde_json::Value = serde_json::from_str(
        &bench
            .server
            .last_body_of("POST", "/api/genre/share/import")
            .expect("a body"),
    )
    .expect("JSON");
    assert_eq!(
        sent,
        serde_json::json!({ "file": file, "head": true, "tags": true }),
        "the SPA's `{{file, ...opts}}`, not the file's keys at the top"
    );
    assert!(imported.head, "the head was stored");
    let mut job = imported.job.expect("the labels' job");
    assert!(job.running);

    bench.server.forget();
    let mut polls = 0;
    while job.running {
        polls += 1;
        assert!(polls < 10, "the job never ended");
        job = bench
            .runtime
            .block_on(bench.studio.share_status())
            .expect("a poll");
    }
    assert_eq!(polls, 2, "the fake's job takes two steps");
    assert_eq!(bench.server.count(), polls, "one request per poll");
    assert!(
        bench
            .server
            .routes()
            .iter()
            .all(|route| route == "GET /api/genre/share/import")
    );
    assert_eq!((job.done, job.total, job.failed), (3, 3, 1));
}

/// The page's two local refusals cost ZERO requests: a file over 48 MB and one
/// that is not JSON; and nothing chosen is refused before the wire too.
#[test]
fn a_file_the_page_refuses_sends_nothing() {
    let bench = Bench::start("share-refusals");
    let not_json = bench.dir.path().join("notes.txt");
    std::fs::write(&not_json, "pas du json").expect("a file");
    let error = bench
        .runtime
        .block_on(
            bench
                .studio
                .share_preview(&not_json.to_string_lossy(), "notes.txt"),
        )
        .expect_err("refused");
    assert_eq!(
        error,
        CoreError::Invalid {
            detail: SHARE_NOT_A_MODEL.to_owned()
        }
    );
    let big = bench.dir.path().join("big.json");
    let handle = std::fs::File::create(&big).expect("a file");
    handle
        .set_len(SHARE_MAX_BYTES + 1)
        .expect("a sparse 48 MB + 1");
    let error = bench
        .runtime
        .block_on(
            bench
                .studio
                .share_preview(&big.to_string_lossy(), "big.json"),
        )
        .expect_err("too large");
    assert_eq!(
        error,
        CoreError::Invalid {
            detail: SHARE_TOO_LARGE.to_owned()
        }
    );
    let good = bench.dir.path().join("good.json");
    std::fs::write(&good, super::testing::SHARE_FILE).expect("a file");
    let error = bench
        .runtime
        .block_on(
            bench
                .studio
                .share_import(&good.to_string_lossy(), false, false),
        )
        .expect_err("nothing chosen");
    assert!(matches!(error, CoreError::Invalid { .. }), "{error:?}");
    assert_eq!(bench.server.count(), 0, "{:?}", bench.server.routes());
}

/// « Importer le modèle .onnx »: ONE multipart `POST /genre/extractor` whose
/// single part is named `files` and carries the file's bytes; the answer's
/// extractor replaces the device's copy. Then « Supprimer »: ONE `DELETE`,
/// with no body (the page sends none).
#[test]
fn the_extractor_is_uploaded_as_one_files_part_then_removed() {
    let bench = Bench::start("extractor-upload");
    // The status first, so the device's copy exists and can be replaced.
    bench
        .runtime
        .block_on(bench.studio.studio())
        .expect("the status");
    bench.server.forget();
    let onnx = bench.dir.path().join("staged-extractor");
    std::fs::write(&onnx, b"ONNX-BYTES-\x00\x01\x02").expect("the staged file");
    let view = bench
        .runtime
        .block_on(
            bench
                .studio
                .extractor_upload(&onnx.to_string_lossy(), "discogs-effnet-bsdynamic-1.onnx"),
        )
        .expect("installed");
    assert_eq!(
        bench.server.routes(),
        ["POST /api/genre/extractor".to_owned()]
    );
    let hit = bench.server.hits().pop().expect("the upload");
    assert_eq!(
        hit.body.matches("Content-Disposition: form-data;").count(),
        1,
        "ONE part: {}",
        hit.body
    );
    assert!(
        hit.body.contains(
            "Content-Disposition: form-data; name=\"files\"; filename=\"discogs-effnet-bsdynamic-1.onnx\""
        ),
        "{}",
        hit.body
    );
    assert!(
        hit.body.contains("ONNX-BYTES-"),
        "the file's bytes are the part"
    );
    assert_eq!(
        view.model.as_deref(),
        Some("discogs-effnet-bsdynamic-1.onnx")
    );
    assert_eq!(view.model_size, 18_366_619);
    assert_eq!(view.model_source.as_deref(), Some("models"));
    assert!(view.uploadable);
    // The staged file is the caller's: never removed, and no `.form` left.
    assert!(onnx.exists());
    assert!(!bench.dir.path().join("staged-extractor.form").exists());
    let copy = bench.studio.cached_studio().expect("the copy");
    assert_eq!(copy.extractor.model_size, 18_366_619);

    bench.server.forget();
    bench
        .runtime
        .block_on(bench.studio.extractor_delete())
        .expect("removed");
    assert_eq!(
        bench.server.routes(),
        ["DELETE /api/genre/extractor".to_owned()]
    );
    assert_eq!(
        bench
            .server
            .last_body_of("DELETE", "/api/genre/extractor")
            .as_deref(),
        Some(""),
        "no body, as `api.genreExtractorDelete`"
    );
    // A second removal: the server's own refusal, with its cause.
    let error = bench
        .runtime
        .block_on(bench.studio.extractor_delete())
        .expect_err("nothing to remove");
    assert!(
        format!("{error:?}").contains("no uploaded extractor to remove"),
        "{error:?}"
    );
}

/// A file not named `.onnx` is refused with the page's words, ZERO requests;
/// a `413` is the page's « Fichier trop volumineux (limite du serveur) ».
#[test]
fn the_extractor_upload_refuses_like_the_page() {
    let bench = Bench::start("extractor-refusals");
    let file = bench.dir.path().join("staged");
    std::fs::write(&file, b"x").expect("a file");
    let error = bench
        .runtime
        .block_on(
            bench
                .studio
                .extractor_upload(&file.to_string_lossy(), "modele.bin"),
        )
        .expect_err("not onnx");
    assert_eq!(
        error,
        CoreError::Invalid {
            detail: EXTRACTOR_NOT_ONNX.to_owned()
        }
    );
    assert_eq!(bench.server.count(), 0);
    bench
        .server
        .break_code("/api/genre/extractor", 413, "too_large");
    let error = bench
        .runtime
        .block_on(
            bench
                .studio
                .extractor_upload(&file.to_string_lossy(), "m.onnx"),
        )
        .expect_err("too large");
    assert_eq!(
        error,
        CoreError::Invalid {
            detail: EXTRACTOR_TOO_LARGE.to_owned()
        }
    );
    assert_eq!(bench.server.count(), 1, "one try, never retried");
}

/// « Exploration automatique »: ONE `GET /explorer` to show the card, ONE
/// `PUT /explorer` with `{enabled, archive, pool}` per (debounced) change, and
/// its `paused` word reads (a boolean field refused it).
#[test]
fn the_explorer_card_reads_once_and_writes_its_three_keys() {
    let bench = Bench::start("explorer");
    let state = bench
        .runtime
        .block_on(bench.studio.explorer())
        .expect("the explorer");
    assert_eq!(bench.server.routes(), ["GET /api/explorer".to_owned()]);
    assert!(state.enabled && !state.archive);
    assert_eq!((state.pool, state.pool_now), (40, 12));
    assert_eq!(state.paused.as_deref(), Some("listening"));
    bench.server.forget();
    let saved = bench
        .runtime
        .block_on(bench.studio.explorer_save(true, true, state.pool))
        .expect("saved");
    assert_eq!(bench.server.routes(), ["PUT /api/explorer".to_owned()]);
    let sent: serde_json::Value = serde_json::from_str(
        &bench
            .server
            .last_body_of("PUT", "/api/explorer")
            .expect("a body"),
    )
    .expect("JSON");
    assert_eq!(
        sent,
        serde_json::json!({ "enabled": true, "archive": true, "pool": 40 })
    );
    assert!(saved.archive, "the answer is the new state");
}

/// F15: a title tagged while the page flies is not offered again, neither on
/// screen nor by the device's copy.
#[test]
fn a_page_in_flight_never_offers_a_title_tagged_meanwhile() {
    let bench = Bench::start("candidates-in-flight");
    let first = bench
        .runtime
        .block_on(bench.studio.candidates("plays", None))
        .expect("the page");
    let tagged = first.rows[0].reference.clone();
    let page = bench.runtime.block_on(async {
        let mut held = crate::core::gate::hold(&bench.server.base(), "GET /api/genre/candidates");
        let label = async {
            held.arrived().await;
            let answer = bench.studio.label(&tagged, Some(4)).await;
            held.release();
            answer
        };
        let (page, label) = tokio::join!(bench.studio.candidates("plays", None), label);
        label.expect("tagged");
        page.expect("the page")
    });
    assert_eq!(page.rows.len(), first.rows.len() - 1);
    assert!(page.rows.iter().all(|row| row.reference != tagged));
    let kept = bench.studio.cached_candidates("plays").expect("the copy");
    assert!(kept.rows.iter().all(|row| row.reference != tagged));
}
