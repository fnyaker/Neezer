//! **The person's own playlists: the phone sends what the web sends.** Each test
//! runs the core calls a native screen makes for one action, against the real
//! server, and asserts the server's own log of the requests equals the web app's
//! recording of the same action (`webapp/test/wire/contracts/playlists/*.json`,
//! made by `webapp/test/wire/run.mjs` from the real SPA). The web is the
//! reference: a difference here is a native bug, or a web one to fix on both.

mod common;

use common::Bench;

/// « Nouvelle playlist » from the Bibliothèque: `LibraryModel.newPlaylist`
/// creates (`createPlaylistFrom(title, [])`) then re-reads the tree, as the
/// SPA's `createPlaylistFrom` → `invalidatePlaylists()` → `userPlaylists(true)`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn create_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, _dir) = bench.device("bench", "phone").await;
    // The screen is open: its tree was read once, as the web's was before the click.
    core.library_playlists().await.expect("the shelf");

    let mark = bench.wire_mark();
    core.create_playlist("Contrat", &[]).await.expect("created");
    core.library_playlists().await.expect("the tree re-read");
    bench.assert_wire(mark, "playlists/create");
}
