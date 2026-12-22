//! **The genre studio: the phone sends what the web sends.** Each test runs the
//! core calls the Kotlin model makes for one action
//! (`mobile/android/feature/genres/.../GenresModel.kt`, cited by function),
//! against the real server, and asserts the server's own log equals the web
//! app's recording of the same action (`webapp/test/wire/contracts/genres/*.json`,
//! made by `webapp/test/wire/run.mjs` from the real SPA, actions in
//! `webapp/test/wire/actions/genres.mjs`). Inventory:
//! `docs/parity/08-party-remote-misc.md` section 5 (the row numbers below), and
//! Q4 for the Récap.

mod common;

use std::path::PathBuf;
use std::sync::Arc;

use common::Bench;
use nz_core::core::{Core, CoreConfig};
use nz_core::genres::Studio;

/// `genres.mjs#SCORES`: three labelled titles, one candidate.
const SCORES: [&str; 1] = ["--seed-genre-scores"];

/// The studio open, as the recorder's `openStudio` leaves it
/// (`GenresModel.open`: the status, then the candidates).
struct Open {
    bench: Bench,
    core: Arc<Core>,
    studio: Arc<Studio>,
    dir: PathBuf,
}

impl Open {
    async fn new() -> Self {
        let bench = Bench::start(&SCORES);
        let (core, dir) = bench.device("bench", "genres-wire").await;
        let core = Arc::new(core);
        let studio = Studio::start(Arc::clone(&core));
        Self {
            bench,
            core,
            studio,
            dir,
        }
    }

    async fn open() -> Self {
        let this = Self::new().await;
        this.studio.studio().await.expect("the status");
        this.studio
            .candidates("plays", None)
            .await
            .expect("the candidates");
        this
    }

    /// `genres.mjs#openOwnTree`: « Banc » under « Techno », the tree on screen.
    async fn tree() -> Self {
        let this = Self::new().await;
        let api = common::raw_client(&this.bench, "bench").await;
        api.genre_tag_create("Banc", None, None)
            .await
            .expect("the bench's genre");
        api.genre_tree_edge("Banc", "Techno", 1.0, "POST".parse().expect("a method"))
            .await
            .expect("its link");
        this.studio.studio().await.expect("the status");
        let tree = this.studio.tree().await.expect("the tree");
        assert!(tree.roots.iter().all(|root| root != "Banc"), "{tree:?}");
        this
    }

    fn done(self) {
        self.studio.shutdown();
        drop(self.core);
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

/// Where « Banc » is, in the core's own rows (a search shows the tree open).
fn parents_of_banc(studio: &Studio) -> Vec<(String, u64)> {
    studio
        .tree_rows(Vec::new(), "Banc")
        .into_iter()
        .filter(|row| row.name == "Banc")
        .map(|row| {
            (
                row.parent.unwrap_or_default(),
                (row.weight * 100.0).round() as u64,
            )
        })
        .collect()
}

/// [G1, G2, G9] The studio's five reads. The phone sends the first two at the
/// opening and the *Modèle* tab's three when it is opened (`GenresModel.selectTab`):
/// the same requests, none for a tab nobody looks at.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_studio_and_its_model_tab_ask_the_pages_five_reads() {
    let open = Open::new().await;
    let mark = open.bench.wire_mark();
    open.studio.studio().await.expect("the status");
    let page = open
        .studio
        .candidates("plays", None)
        .await
        .expect("the candidates");
    assert_eq!(page.rows.len(), 1, "one untagged title with a vector");
    open.studio.model_tab().await.expect("the model tab");
    open.studio.share_status().await.expect("the import's job");
    open.bench.assert_wire(mark, "genres/open");
    open.done();
}

/// [G2] `GenresModel.label`: the write, then the emptied queue asked again with
/// the genre just chosen.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_label_then_the_next_candidates() {
    let open = Open::open().await;
    let row = open
        .studio
        .cached_candidates("plays")
        .and_then(|page| page.rows.into_iter().next())
        .expect("the candidate");
    let tag = open
        .studio
        .ranked(&row.reference, "")
        .into_iter()
        .next()
        .expect("a ranked genre");
    let mark = open.bench.wire_mark();
    open.studio
        .label(&row.reference, Some(tag.id))
        .await
        .expect("the label");
    let next = open
        .studio
        .candidates("plays", Some(&tag.name))
        .await
        .expect("the next candidates");
    assert!(next.rows.is_empty(), "the only title is labelled");
    open.bench.assert_wire(mark, "genres/label");
    open.done();
}

/// [G2] `GenresModel.setSort`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_uncertain_order_is_asked_from_the_server() {
    let open = Open::open().await;
    let mark = open.bench.wire_mark();
    open.studio
        .candidates("active", None)
        .await
        .expect("the uncertain titles");
    open.bench.assert_wire(mark, "genres/sort-active");
    open.done();
}

/// [G6] `GenresModel.loadTree`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_tree_is_one_read() {
    let open = Open::open().await;
    let mark = open.bench.wire_mark();
    open.studio.tree().await.expect("the tree");
    open.bench.assert_wire(mark, "genres/tree-open");
    open.done();
}

/// [G7] `GenresModel.treeCreate`, under a parent and as a root: then the
/// studio's vocabulary.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_genre_is_created_in_the_tree() {
    let open = Open::open().await;
    open.studio.tree().await.expect("the tree");
    let mark = open.bench.wire_mark();
    open.studio
        .tree_create("Banc", Some("Techno"))
        .await
        .expect("the genre");
    let status = open.studio.studio().await.expect("the vocabulary");
    assert!(status.tags.iter().any(|tag| tag.name == "Banc"));
    assert_eq!(
        parents_of_banc(&open.studio),
        [("Techno".to_owned(), 100)],
        "under the parent picked"
    );
    open.bench.assert_wire(mark, "genres/tree-create");

    let mark = open.bench.wire_mark();
    let tree = open
        .studio
        .tree_create("Racine", None)
        .await
        .expect("a root");
    open.studio.studio().await.expect("the vocabulary");
    assert!(tree.roots.iter().any(|root| root == "Racine"));
    open.bench.assert_wire(mark, "genres/tree-create-root");
    open.done();
}

/// [G7] `GenresModel.treeRename`, then `treeRemove`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_tree_row_is_renamed_then_removed() {
    let open = Open::tree().await;
    let mark = open.bench.wire_mark();
    open.studio
        .tree_rename("Banc", "Banc deux")
        .await
        .expect("renamed");
    open.studio.studio().await.expect("the vocabulary");
    open.bench.assert_wire(mark, "genres/tree-rename");

    let mark = open.bench.wire_mark();
    open.studio.tree_remove("Banc deux").await.expect("removed");
    let status = open.studio.studio().await.expect("the vocabulary");
    assert!(status.tags.iter().all(|tag| !tag.name.starts_with("Banc")));
    open.bench.assert_wire(mark, "genres/tree-remove");
    open.done();
}

/// [G7] The four edits of a link, each ONE write answering the whole tree:
/// `treeSecondParent`, `treeWeight`, `treeMove`, `treeCut`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn every_edit_of_a_link_is_one_write() {
    let open = Open::tree().await;
    let studio = &open.studio;

    let mark = open.bench.wire_mark();
    studio
        .tree_add("Banc", "Ambient", 0.5)
        .await
        .expect("a second parent");
    let mut parents = parents_of_banc(studio);
    parents.sort();
    assert_eq!(
        parents,
        [("Ambient".to_owned(), 50), ("Techno".to_owned(), 100)]
    );
    open.bench.assert_wire(mark, "genres/tree-second-parent");

    let mark = open.bench.wire_mark();
    studio
        .tree_weight("Banc", "Ambient", 0.95)
        .await
        .expect("the link's weight");
    assert!(parents_of_banc(studio).contains(&("Ambient".to_owned(), 95)));
    open.bench.assert_wire(mark, "genres/tree-weight");

    let mark = open.bench.wire_mark();
    studio
        .tree_cut("Banc", "Ambient")
        .await
        .expect("the link cut");
    assert_eq!(parents_of_banc(studio), [("Techno".to_owned(), 100)]);
    open.bench.assert_wire(mark, "genres/tree-cut");

    let mark = open.bench.wire_mark();
    studio
        .tree_move("Banc", Some("Ambient"), Some("Techno"))
        .await
        .expect("moved");
    assert_eq!(
        parents_of_banc(studio)
            .into_iter()
            .map(|(parent, _)| parent)
            .collect::<Vec<_>>(),
        ["Ambient"],
        "out of the row's own parent, under the other"
    );
    open.bench.assert_wire(mark, "genres/tree-move");

    // « Aucun parent (racine) » is the same request with a null parent.
    let mark = open.bench.wire_mark();
    let tree = studio
        .tree_move("Banc", None, Some("Ambient"))
        .await
        .expect("a root");
    assert!(tree.roots.iter().any(|root| root == "Banc"));
    open.bench.assert_wire(mark, "genres/tree-move");
    open.done();
}

/// [G7] A loop is refused by the server, and said in the page's own words.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_loop_is_refused_in_the_pages_words() {
    let open = Open::tree().await;
    let error = open
        .studio
        .tree_move("Techno", Some("Banc"), None)
        .await
        .expect_err("« Techno » is above « Banc »");
    assert!(
        format!("{error:?}").contains("Impossible : ce genre est déjà sous celui-là."),
        "{error:?}"
    );
    assert!(
        !open
            .studio
            .tree_parents(Some("Techno"), "")
            .contains(&"Banc".to_owned()),
        "and the picker never offered it"
    );
    open.done();
}

/// [G10] `GenresModel.disableHead`: the relabel and the status, nothing else.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn disabling_the_model_rereads_the_relabel_and_the_status() {
    let open = Open::new().await;
    let api = common::raw_client(&open.bench, "bench").await;
    api.genre_model_put(&serde_json::json!({
        "labels": ["Hardtek", "Ambient"],
        // `genres.mjs#HEAD`: 18 float16 zeros.
        "weights": "A".repeat(48),
        "dim": 8,
        "kind": "linear",
        "hidden": 0,
        "metrics": {},
    }))
    .await
    .expect("a model in service");
    while api.genre_relabel().await.expect("the relabel").running {
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    let status = open.studio.studio().await.expect("the status");
    assert!(status.model.is_some(), "the model is in service");
    open.studio.model_tab().await.expect("the model tab");
    let mark = open.bench.wire_mark();
    open.studio.disable_head().await.expect("disabled");
    open.studio.relabel().await.expect("the relabel");
    let status = open.studio.studio().await.expect("the status");
    assert!(status.model.is_none(), "no model any more");
    open.bench.assert_wire(mark, "genres/model-disable");
    open.done();
}

/// [G8] `GenreBulkHost`: the vocabulary, the review, then the ticked titles in
/// one write (`GenresModel.openBulkPick`, `chooseBulkTag`, `applyBulk`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_playlist_is_tagged_after_its_review() {
    let open = Open::new().await;
    let page = open
        .core
        .playlist(&open.bench.small_playlist())
        .await
        .expect("the playlist");
    let tracks: Vec<String> = page.rows.iter().map(|row| row.id.clone()).collect();
    let mark = open.bench.wire_mark();
    open.studio.studio().await.expect("the vocabulary");
    let review = open
        .studio
        .bulk_preview_scope(&tracks, None, "Hardtek")
        .await
        .expect("the review");
    let ticked: Vec<String> = review
        .rows
        .iter()
        .filter(|row| row.disagree.is_empty() && !row.same)
        .map(|row| row.reference.clone())
        .collect();
    let done = open.studio.bulk_apply(&ticked, "Hardtek").await;
    assert_eq!(done.expect("tagged").applied as usize, ticked.len());
    open.bench.assert_wire(mark, "genres/bulk-playlist");
    open.done();
}

/// [G8] An artist is named, never listed.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_artist_is_reviewed_by_name() {
    let open = Open::new().await;
    let page = open
        .core
        .playlist(&open.bench.small_playlist())
        .await
        .expect("the playlist");
    let artist = page.rows[0].artist_refs[0].id.as_str();
    let mark = open.bench.wire_mark();
    open.studio.studio().await.expect("the vocabulary");
    let review = open
        .studio
        .bulk_preview_scope(&[], Some(artist), "Hardtek")
        .await
        .expect("the review");
    assert!(!review.rows.is_empty(), "the artist has titles here");
    open.bench.assert_wire(mark, "genres/bulk-artist");
    open.done();
}

/// [G12] `GenresModel.exportShare`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_model_file_is_one_read() {
    let open = Open::new().await;
    let file = open.dir.join("banc.nsgenre.json");
    let mark = open.bench.wire_mark();
    open.studio
        .share_export(&file.to_string_lossy())
        .await
        .expect("the file");
    open.bench.assert_wire(mark, "genres/share-export");
    open.done();
}

/// [G12] `pickShare`, `runImport` and `watchShare`, the labels alone: the job is
/// followed once a second and the studio read again at its end.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_labels_of_a_file_are_imported_and_followed() {
    let open = Open::new().await;
    let file = open.dir.join("banc.nsgenre.json");
    let file = file.to_string_lossy();
    open.studio.share_export(&file).await.expect("the file");
    open.studio.studio().await.expect("the status");
    let mark = open.bench.wire_mark();
    let review = open.studio.share_preview(&file, "banc").await;
    assert!(review.expect("the review").tags_total > 0);
    let sent = open.studio.share_import(&file, false, true).await;
    let mut job = sent.expect("imported").job.expect("its job");
    open.studio.studio().await.expect("the status");
    while job.running {
        tokio::time::sleep(std::time::Duration::from_secs(1)).await;
        job = open.studio.share_status().await.expect("the job");
    }
    open.studio.studio().await.expect("the status, again");
    open.bench.assert_wire(mark, "genres/share-import-tags");
    open.done();
}

/// [G12] The model alone (`runImport`, then `watchRelabel` and `loadStudio`).
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_model_of_a_file_is_put_in_service() {
    let open = Open::new().await;
    let api = common::raw_client(&open.bench, "bench").await;
    api.genre_model_put(&serde_json::json!({
        "labels": ["Hardtek", "Ambient"],
        // `genres.mjs#REAL_HEAD`: 7 682 float16 zeros.
        "weights": format!("{}AA==", "A".repeat(20_484)),
        "dim": 3840,
        "kind": "linear",
        "hidden": 0,
        "metrics": {},
    }))
    .await
    .expect("a model in service");
    while api.genre_relabel().await.expect("the relabel").running {
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    let file = open.dir.join("banc.nsgenre.json");
    let file = file.to_string_lossy();
    open.studio.share_export(&file).await.expect("the file");
    open.studio.studio().await.expect("the status");
    let mark = open.bench.wire_mark();
    let review = open.studio.share_preview(&file, "banc").await;
    assert!(review.expect("the review").head.expect("a head").compatible);
    let sent = open.studio.share_import(&file, true, false).await;
    assert!(sent.expect("imported").head);
    open.studio.relabel().await.expect("the relabel");
    open.studio.studio().await.expect("the status");
    open.bench.assert_wire(mark, "genres/share-import-head");
    let read = open.bench.wire_since(mark, 0);
    assert!(
        read.iter()
            .any(|wire| wire.m == "GET" && wire.p == "/api/genre/relabel"),
        "the relabel is followed"
    );
    open.done();
}

/// [G14] `GenresModel.saveExplorer`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_explorer_is_one_write() {
    let open = Open::open().await;
    let explorer = open.studio.explorer().await.expect("the explorer");
    let mark = open.bench.wire_mark();
    open.studio
        .explorer_save(!explorer.enabled, explorer.archive, explorer.pool)
        .await
        .expect("saved");
    open.bench.assert_wire(mark, "genres/explorer-save");
    open.done();
}

/// [Q4] A year of the Récap opened twice: the second read is conditional, as the
/// browser's cache makes the page's, and a `304` answers the kept year.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_recap_year_opened_again_is_conditional() {
    let bench = Bench::start(&[]);
    let (core, dir) = bench.device("bench", "recap-wire").await;
    let first = core.recap(2026).await.expect("the year");
    let mark = bench.wire_mark();
    let again = core.recap(2026).await.expect("the year again");
    bench.assert_wire(mark, "genres/recap-reopen");
    assert_eq!(format!("{first:?}"), format!("{again:?}"));
    drop(core);
    let _ = std::fs::remove_dir_all(&dir);
}

/// [A1] A genre given on another device: the title already in hand here shows it
/// at the next play after a restart, for the page's own two requests
/// (`lib/analysis.js#primeAnalyses`): the generation, then the title.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_genre_given_elsewhere_shows_here() {
    let bench = Bench::start(&SCORES);
    let (core, dir) = bench.device("bench", "genres-elsewhere").await;
    let other = common::raw_client(&bench, "bench").await;
    let page = other
        .genre_candidates(1, Some("plays"), None)
        .await
        .expect("a title with a vector");
    let id = page.candidates[0]["id"]
        .as_str()
        .expect("its id")
        .to_owned();
    other.genre_label(&id, "Hardtek").await.expect("a genre");
    let kept = core.track_style(&format!("deezer:{id}")).await;
    assert_eq!(kept.expect("the genre").label, "Hardtek");

    other.genre_label(&id, "Techno").await.expect("another");
    drop(core);
    // The same phone, opened again: its files elsewhere, so that nothing this
    // process remembers of them counts.
    let moved = dir.with_extension("restarted");
    std::fs::rename(&dir, &moved).expect("the phone's files");
    let core = Core::new(CoreConfig {
        data_dir: moved.join("data"),
        cache_dir: moved.join("cache"),
        app_version: "0.0.0-real".to_owned(),
        version_code: 2_000_001,
        sdk_int: 35,
        device_name: "restarted".to_owned(),
    })
    .expect("a core");
    let mark = bench.wire_mark();
    let style = core.track_style(&id).await.expect("the new genre");
    assert_eq!(style.label, "Techno");
    // The generation, then the title: `nowplaying` tests read the two bodies,
    // which the server's log leaves out.
    let asked: Vec<_> = bench
        .wire_since(mark, 2)
        .into_iter()
        .map(|wire| format!("{} {}", wire.m, wire.p))
        .collect();
    assert_eq!(asked, ["POST /api/analyses"; 2]);
    // Heard a moment ago: the next play asks nothing at all.
    let mark = bench.wire_mark();
    core.track_style(&id).await.expect("kept");
    assert_eq!(bench.wire_since(mark, 0).len(), 0);
    drop(core);
    let _ = std::fs::remove_dir_all(&moved);
}
