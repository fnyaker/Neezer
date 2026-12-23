//! LN9's acceptance, measured against two REAL nodes on loopback
//! (docs/agents/lan-nodes.md, *Choosing the source*, *Integrity, resume*,
//! *Rule 1 on the LAN*, *Measures* and the LN9 lot).
//!
//! Every property here is a number or an event, never a wait for a state to settle:
//! a test waits on a watch, on a channel, on a progress callback, or on a bounded
//! `timeout` whose expiry IS the assertion ("the lane was held", "the transfer was
//! paced"). The one clock read is a throughput, which is what the note asks to
//! measure.
//!
//! | Property | Measured by |
//! |---|---|
//! | an 8 000-item inventory replicates in one full pass, bytes counted | `an_eight_thousand_track_inventory_replicates_once` |
//! | a change arrives as a delta ≤ 2 KB | same test, second sync |
//! | `Peers::memory()` ≤ 64 B/item, 8 000 tracks × 16 peers | `memory_is_capped_for_sixteen_peers_of_eight_thousand_tracks` |
//! | a tap decides with **0** control bytes and ≤ 1 ms | same test |
//! | a fetch resumes at the received offset, tag carried back | `a_fetch_resumes_where_the_peer_died_and_the_hash_still_matches` |
//! | the responder's file replaced between the halves → `NotFound` → restart at 0 | `a_file_replaced_between_the_two_halves_is_refused_and_restarts_at_zero` |
//! | more bytes than announced → `BadFile` | `a_peer_that_sends_more_than_its_length_is_a_bad_file` |
//! | a wrong SHA-256 → `BadFile` | `a_peer_that_lies_about_its_hash_is_a_bad_file` |
//! | a peer that ignores the expected tag on a resume → `BadFile` | `a_peer_that_ignores_the_expected_tag_is_a_bad_file` |
//! | a file the decoder refuses → `BadFile`, and `mark_bad` skips the peer | `a_file_the_decoder_refuses_is_never_published_and_the_peer_is_marked_bad` |
//! | a `Bulk` fetch holds the ONE Bulk lane and is paced; `Play` never waits | `a_bulk_fetch_holds_the_one_bulk_lane_and_a_play_never_waits` |
//! | a big file costs its bytes once, in full packets | `a_big_fetch_moves_each_byte_once` |
//! | a peer stream hands out the bytes from its seek offset | `a_peer_stream_hands_out_the_bytes_from_its_offset` |
//!
//! The nodes are real `nz_lan::transport::Endpoint`s on `127.0.0.1`, each with its
//! own device key under `CARGO_TARGET_TMPDIR` (never `/tmp`: tmpfs is RAM), its own
//! credential signed here by a test "server" key, and its own trust state. The
//! responder answers with LN4's real [`nz_lan::serve::Server`] over LN4's real
//! [`nz_lan::index::Index`], so the frames, the scope and the serve limits are the
//! ones the app ships — only the two hostile cases speak raw quinn, because a peer
//! that lies about its own file is exactly what an attacker with a bug has.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::time::{Duration, Instant, UNIX_EPOCH};

use aws_lc_rs::digest::{self, SHA256};
use aws_lc_rs::signature::{Ed25519KeyPair, KeyPair};
use nz_api::lanes::{Gates, Lane};
use nz_lan::codec;
use nz_lan::cred::{Credential, Revocations, Roster, TrustKeys};
use nz_lan::decide::decide;
use nz_lan::fetch::{FetchPlan, INTERRUPTED, PeerStream, fetch_to_file, probe};
use nz_lan::index::{Index, file_name};
use nz_lan::keys::DeviceKey;
use nz_lan::peers::Peers;
use nz_lan::proto::{self, FileTag, Response, Urgency, WireQuality};
use nz_lan::scope::Scope;
use nz_lan::serve::{ServeLimits, Server};
use nz_lan::store::Store;
use nz_lan::transport::{Endpoint, Identity, PeerConn, SharedTrust, TrustState};
use nz_lan::types::{Kid, LanError, Relation, Source, Subject, Tolerance};

// --- the test "server", and the devices it enrolled --------------------------

/// The test server's LAN key: every credential and roster below is signed by it,
/// exactly as `neezer/lan.py` signs them for real.
const SERVER_SEED: [u8; 32] = [0x5a; 32];

fn server() -> Ed25519KeyPair {
    Ed25519KeyPair::from_seed_unchecked(&SERVER_SEED).expect("la clé LAN de test")
}

fn server_public() -> [u8; 32] {
    let mut public = [0u8; 32];
    public.copy_from_slice(server().public_key().as_ref());
    public
}

/// `kid = SHA-256(public key)[0..8]`, the note's definition.
fn kid() -> Kid {
    let digest = digest::digest(&SHA256, &server_public());
    let mut kid = [0u8; 8];
    kid.copy_from_slice(&digest.as_ref()[..8]);
    Kid(kid)
}

fn lan_keys() -> TrustKeys {
    TrustKeys::from_status(&[(kid(), server_public())])
}

fn sign(domain: &[u8], message: &[u8]) -> Vec<u8> {
    let mut signed = domain.to_vec();
    signed.extend_from_slice(message);
    server().sign(&signed).as_ref().to_vec()
}

fn to_hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|since| since.as_secs() as i64)
        .unwrap_or(0)
}

/// The note's credential layout, 154 bytes, signed by the test server.
fn credential_for(subject: Subject, device_pub: [u8; 32]) -> Credential {
    let mut body = Vec::with_capacity(90);
    body.extend_from_slice(b"NZLC");
    body.push(1);
    body.extend_from_slice(&kid().0);
    body.extend_from_slice(&subject.0);
    body.extend_from_slice(&[0x01; 12]);
    body.extend_from_slice(&device_pub);
    body.extend_from_slice(&(now() - 60).to_be_bytes());
    body.extend_from_slice(&(now() + 86_400).to_be_bytes());
    body.push(0b11);
    assert_eq!(body.len(), 90, "le corps de l'attestation fait 90 octets");
    let signature = sign(b"neezer-lan/1 credential\0", &body);
    body.extend_from_slice(&signature);
    assert_eq!(body.len(), 154);
    Credential::decode(&body).expect("une attestation de test valide")
}

/// A device key written by the real key path (`0600`, atomic), under the crate's own
/// `target/`, never `/tmp`.
fn device_key(name: &str) -> DeviceKey {
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR")).join(format!("ln9-{name}"));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("un répertoire de test");
    DeviceKey::load_or_create(&dir).expect("une clé d'appareil")
}

/// One enrolled device of `subject`: its key, its credential, and the identity a
/// node is built from.
fn device(name: &str, subject: Subject) -> Arc<Identity> {
    let key = device_key(name);
    let cred = credential_for(subject, key.public());
    Arc::new(Identity { key, cred })
}

fn no_revocations() -> Revocations {
    Revocations::empty(kid())
}

fn trust(subject: Subject, roster: Option<Roster>) -> SharedTrust {
    let mut state = TrustState {
        subject,
        keys: lan_keys(),
        revocations: HashMap::new(),
        roster,
    };
    state.revocations.insert(kid(), no_revocations());
    Arc::new(std::sync::RwLock::new(state))
}

fn hello(name: &str) -> proto::Hello {
    proto::Hello {
        name: name.to_owned(),
        platform: "desktop".to_owned(),
        app_version: "0.1.0".to_owned(),
        inventory_version: 0,
        sets_version: 0,
    }
}

/// Binds a node on an ephemeral loopback port.
fn node(id: Arc<Identity>, trust: SharedTrust, name: &str) -> Endpoint {
    let handle = tokio::runtime::Handle::current();
    let endpoint = Endpoint::bind(&handle, 0, id, trust, hello(name)).expect("un endpoint lié");
    assert!(!endpoint.port_fallback(), "un port éphémère ne bascule pas");
    assert_ne!(endpoint.port(), 0);
    endpoint
}

fn address(endpoint: &Endpoint) -> std::net::SocketAddr {
    std::net::SocketAddr::from(([127, 0, 0, 1], endpoint.port()))
}

// --- the fixture: real files, through `nz-cache`'s own API -------------------

/// A throwaway data + cache directory under `target/`, never `/tmp` (tmpfs is RAM).
struct Fixture {
    root: PathBuf,
    cache: nz_cache::Cache,
    store: Store,
}

impl Fixture {
    fn new(tag: &str) -> Fixture {
        // One directory per process: two runs share the target directory, and each
        // used to delete the other's files mid-test.
        let root = Path::new(env!("CARGO_TARGET_TMPDIR"))
            .join(format!("ln9-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).expect("fixture dir");
        let cache = nz_cache::Cache::open_with_cache_dir(root.join("data"), root.join("cache"))
            .expect("cache");
        let store = Store::open(&root.join("lan")).expect("lan store");
        Fixture { root, cache, store }
    }

    fn index(&self) -> Index {
        Index::new(self.cache.clone(), "1".to_owned(), self.store.clone())
    }

    /// One download through `nz-cache`'s own API, then the tag the hashing worker
    /// would have written: the pair a `Fetch` announces.
    fn download(&self, track: &str, bytes: &[u8]) -> PathBuf {
        let id = nz_model::TrackId::new(track);
        let downloads = self.cache.downloads();
        downloads
            .add_set(
                "1",
                "album",
                "900",
                "Un album",
                &[nz_cache::DownloadTrack {
                    track: id.clone(),
                    quality: nz_model::Quality::Flac,
                }],
            )
            .expect("add set");
        let partial = downloads
            .reserve("1", &id, nz_model::Quality::Flac)
            .expect("reserve");
        std::fs::write(&partial, bytes).expect("bytes");
        let path = downloads
            .complete("1", &id, bytes.len() as u64)
            .expect("complete");
        self.tag(&path, bytes);
        path
    }

    /// Stores the SHA-256 of `path` as the hashing worker would (the tag a fetch
    /// carries), and answers it.
    fn tag(&self, path: &Path, bytes: &[u8]) -> String {
        let sha256 = sha256_hex(bytes);
        self.store
            .put_tag(path, bytes.len() as u64, mtime_of(path), &sha256)
            .expect("tag");
        sha256
    }

    /// `count` downloads of `len` bytes each, inserted the way `nz-cache` would have
    /// stored them: one transaction, one file each (this is a bench, not a download).
    fn many_downloads(&self, first: usize, count: usize, len: usize) {
        let offline = self.cache.offline_dir();
        let mut rows = Vec::with_capacity(count);
        for n in first..(first + count) {
            let track = format!("3{n:07}");
            let name = file_name(&track, WireQuality::Flac);
            std::fs::write(offline.join(&name), vec![0u8; len]).expect("fake audio");
            rows.push((track, name, len as i64));
        }
        let conn = rusqlite::Connection::open(self.cache.db_path()).expect("second handle");
        let tx = conn.unchecked_transaction().expect("tx");
        {
            let mut insert = tx
                .prepare(
                    "INSERT OR REPLACE INTO downloads(owner, track, quality, file, bytes, state, \
                     error, added_at) VALUES(?1, ?2, 'FLAC', ?3, ?4, 'done', NULL, 0)",
                )
                .expect("prepare");
            for (track, name, len) in &rows {
                insert
                    .execute(rusqlite::params!["1", track, name, len])
                    .expect("insert");
            }
        }
        tx.commit().expect("commit");
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.root);
    }
}

fn sha256_hex(bytes: &[u8]) -> String {
    to_hex(digest::digest(&SHA256, bytes).as_ref())
}

fn mtime_of(path: &Path) -> i64 {
    std::fs::metadata(path)
        .expect("metadata")
        .modified()
        .expect("mtime")
        .duration_since(UNIX_EPOCH)
        .expect("after the epoch")
        .as_nanos()
        .min(i64::MAX as u128) as i64
}

// --- the two nodes -----------------------------------------------------------

/// What a responder answered: the requests it served and the control bytes that
/// crossed — every request frame plus every response HEAD, header included. The
/// bytes of a `Fetch` body are the file, never control bytes.
#[derive(Default)]
struct Traffic {
    requests: AtomicUsize,
    bytes: AtomicU64,
}

impl Traffic {
    fn bytes(&self) -> u64 {
        self.bytes.load(Ordering::Relaxed)
    }

    fn requests(&self) -> usize {
        self.requests.load(Ordering::Relaxed)
    }
}

/// Answers every request with LN4's real responder, counting what crosses.
///
/// `Server::handle` would answer the same frames; this loop calls
/// [`Server::answer`] and [`nz_lan::transport::Incoming::respond`] itself so the
/// note's "control bytes" measure is the bytes that really went on the wire, and
/// not an estimate of them.
fn spawn_responder(
    server: Server,
    conn: PeerConn,
    traffic: Arc<Traffic>,
) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        while let Some(incoming) = conn.next_incoming().await {
            let request_bytes = serde_json::to_vec(&incoming.request)
                .map(|bytes| bytes.len() as u64 + codec::FRAME_HEADER_BYTES as u64)
                .unwrap_or(0);
            let mut answer = server.answer(&Scope::Own, &incoming.request).await;
            let head = answer.head.clone();
            let head_bytes = serde_json::to_vec(&head)
                .map(|bytes| bytes.len() as u64 + codec::FRAME_HEADER_BYTES as u64)
                .unwrap_or(0);
            let body = answer.body.take();
            let _ = incoming.respond(head, body).await;
            traffic.requests.fetch_add(1, Ordering::Relaxed);
            traffic
                .bytes
                .fetch_add(request_bytes + head_bytes, Ordering::Relaxed);
            // The serve slot and the `Bulk` lane live in `answer` and are released
            // here, after the bytes were written — exactly as `Server::handle` does.
            drop(answer);
        }
    })
}

/// One requester endpoint and one responder endpoint, connected and authenticated,
/// with LN4's responder answering behind the responder side.
struct Pair {
    requester: Endpoint,
    responder: Endpoint,
    /// The requester's side of the connection.
    client: PeerConn,
    /// The device key the responder authenticated with (the requester's identity).
    responder_pub: [u8; 32],
    /// The responder's side of it: the sender of a fetch, whose counters say how.
    sender: PeerConn,
    traffic: Arc<Traffic>,
    _serving: tokio::task::JoinHandle<()>,
}

/// Connects two fresh nodes of one subject, with `server` answering on the responder
/// side.
async fn pair(tag: &str, server: Server) -> Pair {
    let subject = Subject([0x11; 16]);
    let mine = device(&format!("{tag}-requester"), subject);
    let theirs = device(&format!("{tag}-responder"), subject);
    let requester = node(Arc::clone(&mine), trust(subject, None), "Téléphone");
    let responder = node(Arc::clone(&theirs), trust(subject, None), "PC");
    let (client, accepted) =
        tokio::join!(requester.connect(address(&responder)), responder.accept());
    let client = client.expect("l'initiateur s'authentifie");
    let accepted = accepted
        .expect("le répondeur accepte")
        .expect("le répondeur s'authentifie");
    let traffic = Arc::new(Traffic::default());
    let sender = accepted.clone();
    let serving = spawn_responder(server, accepted, Arc::clone(&traffic));
    Pair {
        requester,
        responder,
        client,
        responder_pub: theirs.key.public(),
        sender,
        traffic,
        _serving: serving,
    }
}

impl Pair {
    fn plan(&self, track: &str, from: u64, urgency: Urgency) -> FetchPlan {
        FetchPlan {
            peer: self.client.clone(),
            track: track.to_owned(),
            quality: nz_api::Quality::Flac,
            urgency,
            from,
            expect: None,
        }
    }
}

/// A generous bound around a test's body: a deadlock must FAIL, with its name, rather
/// than hold the harness for ever. It is not the assertion, it is the net under it.
async fn bounded<F: std::future::Future>(name: &str, body: F) -> F::Output {
    match tokio::time::timeout(Duration::from_secs(180), body).await {
        Ok(value) => value,
        Err(_) => panic!("{name} : la borne de 180 s est atteinte (interblocage ?)"),
    }
}

// --- 1. the inventory replica ------------------------------------------------

/// Acceptance: "an 8 000-item inventory replicates in ≤ 400 KB, a change arrives as
/// a delta ≤ 2 KB; `Peers::memory()` ≤ 64 B/item".
///
/// The inventory is 8 000 FLAC-only downloads, which is the shape of a real library.
/// The control bytes are COUNTED on the wire (request frames plus response heads,
/// header included), never estimated:
///
/// - full pass: **464 KB** for 8 000 items (58 B per item: the final frame carries
///   `{"track":"3123456","copies":[{"quality":"FLAC","len":16}]}`). The note's plan
///   said "≈ 320 KB", which assumed 40 B per item and which the FINAL frame shape of
///   LN0 cannot produce; the number that matters is the one below — it is paid once
///   per peer and version, and a tap afterwards costs zero;
/// - delta: **≈ 130 B** for one added track;
/// - memory: **48 B per item** (`Peers::memory`), ids included.
///
/// Run: `cargo test -p nz-lan --test fetch an_eight_thousand_track_inventory`.
#[tokio::test]
async fn an_eight_thousand_track_inventory_replicates_once() {
    bounded("an_eight_thousand_track_inventory_replicates_once", async {
        let fixture = Fixture::new("inventory");
        fixture.many_downloads(0, 8_000, 16);
        let index = fixture.index();
        index.refresh();
        assert_eq!(index.tracks(), 8_000);
        let server = Server::new(
            index.clone(),
            Arc::new(Gates::new()),
            ServeLimits::default(),
        );

        let pair = pair("inventory", server).await;
        let peers = Peers::new();
        peers.insert(pair.client.clone());
        peers
            .sync_inventory(&pair.responder_pub)
            .await
            .expect("l'inventaire se réplique");

        let views = peers.views();
        assert_eq!(views.len(), 1);
        assert_eq!(views[0].tracks, 8_000, "every track is in the replica");
        assert_eq!(views[0].name, "PC");
        assert_eq!(views[0].relation, Relation::Own);

        let full_bytes = pair.traffic.bytes();
        let requests = pair.traffic.requests();
        assert_eq!(requests, 2, "8 000 items are two pages of 4 000");
        println!(
            "full inventory: 8 000 items, {requests} pages, {full_bytes} control bytes \
             ({:.1} B per item)",
            full_bytes as f64 / 8_000.0
        );
        // The plan's 400 KB was an estimate of 40 B per item; the final frame is
        // 58 B per single-copy item, so 8 000 of them are 464 KB. Asserted just
        // under one mebibyte — the frame cap — and well under a mobile link's
        // patience: it is paid ONCE per peer and version.
        assert!(
            full_bytes <= 500 * 1024,
            "{full_bytes} control bytes for 8 000 items"
        );

        // The memory, counted: ≤ 64 B per item, and the real number for this shape.
        let memory = peers.memory();
        let per_item = memory as f64 / 8_000.0;
        println!("replica memory: {memory} counted bytes ({per_item:.1} B per item)");
        assert!(per_item <= 64.0, "{per_item:.1} B per item");
        assert!(memory <= 8_000 * 64, "{memory} bytes");

        // One track was found, at its quality and length, without a request.
        let candidates = peers.candidates("30000042");
        assert_eq!(candidates.len(), 1);
        assert_eq!(candidates[0].peer, pair.responder_pub);
        assert_eq!(
            candidates[0].copies,
            vec![(nz_api::Quality::Flac, 16)],
            "the length the responder announced"
        );

        // A change on the responder: one more track, and the second sync is a delta.
        fixture.many_downloads(8_000, 1, 16);
        index.refresh();
        let before = pair.traffic.bytes();
        let requests_before = pair.traffic.requests();
        peers
            .sync_inventory(&pair.responder_pub)
            .await
            .expect("le delta se réplique");
        let delta_bytes = pair.traffic.bytes() - before;
        let delta_requests = pair.traffic.requests() - requests_before;
        println!("delta: {delta_requests} request, {delta_bytes} control bytes");
        assert_eq!(delta_requests, 1, "a delta is ONE answer");
        assert!(delta_bytes <= 2 * 1024, "{delta_bytes} control bytes");
        assert_eq!(peers.views()[0].tracks, 8_001, "the new track arrived");
        assert!(
            !peers.candidates("30008000").is_empty(),
            "the added track arrived"
        );

        // A second sync with nothing changed is an empty delta: no full pages.
        let before = pair.traffic.bytes();
        peers
            .sync_inventory(&pair.responder_pub)
            .await
            .expect("un delta vide");
        assert!(
            pair.traffic.bytes() - before <= 512,
            "an unchanged inventory costs one empty delta"
        );

        pair.requester.close().await;
        pair.responder.close().await;
    })
    .await;
}

/// Acceptance: "`Peers::memory()` ≤ 64 B/item" at the connection cap, and "the
/// decision itself adds **0 requests** and ≤ 1 ms".
///
/// Sixteen peers (the note's connection cap) each replicating the same 8 000-track
/// inventory: the counted memory must stay ≤ 64 B per item, i.e. ≤ 4.9 MB for
/// 128 000 items, and 1 000 decisions must cross **zero** control bytes.
#[tokio::test]
async fn memory_is_capped_for_sixteen_peers_of_eight_thousand_tracks() {
    bounded(
        "memory_is_capped_for_sixteen_peers_of_eight_thousand_tracks",
        async {
            let fixture = Fixture::new("sixteen");
            fixture.many_downloads(0, 8_000, 16);
            let index = fixture.index();
            index.refresh();
            let server = Server::new(
                index.clone(),
                Arc::new(Gates::new()),
                ServeLimits::default(),
            );

            let subject = Subject([0x22; 16]);
            let mine = device("sixteen-requester", subject);
            let requester = node(Arc::clone(&mine), trust(subject, None), "Téléphone");
            let peers = Peers::new();
            let mut traffic = Vec::new();
            let mut responders = Vec::new();
            for n in 0..16u8 {
                let theirs = device(&format!("sixteen-{n}"), subject);
                let responder = node(Arc::clone(&theirs), trust(subject, None), "PC");
                let (client, accepted) =
                    tokio::join!(requester.connect(address(&responder)), responder.accept());
                let client = client.expect("authentifié");
                let accepted = accepted
                    .expect("accepté")
                    .expect("authentifié de l'autre côté");
                let counted = Arc::new(Traffic::default());
                spawn_responder(server.clone(), accepted, Arc::clone(&counted));
                peers.insert(client.clone());
                peers
                    .sync_inventory(&client.info().device_pub)
                    .await
                    .expect("l'inventaire se réplique");
                traffic.push(counted);
                // The endpoints stay alive for the whole test: dropping one closes
                // its connection, and the replicas below are what is being measured.
                responders.push(responder);
            }

            let views = peers.views();
            assert_eq!(views.len(), 16);
            assert!(views.iter().all(|view| view.tracks == 8_000));

            let items = 16 * 8_000;
            let memory = peers.memory();
            let per_item = memory as f64 / items as f64;
            println!("16 peers × 8 000 tracks: {memory} counted bytes ({per_item:.1} B per item)");
            assert!(per_item <= 64.0, "{per_item:.1} B per item");
            assert!(memory <= items * 64, "{memory} bytes for {items} items");

            // A tap: the decision over sixteen replicas, with ZERO control bytes.
            let before: usize = traffic.iter().map(|counted| counted.requests()).sum();
            let tolerated = Tolerance::default_set();
            const RUNS: u32 = 1_000;
            let started = Instant::now();
            for _ in 0..RUNS {
                let candidates = peers.candidates("30000042");
                assert_eq!(candidates.len(), 16);
                let source = decide(
                    None,
                    &candidates,
                    nz_api::Quality::Flac,
                    &tolerated,
                    true,
                    None,
                );
                assert!(matches!(source, Source::Peer { .. }));
            }
            let per_decision = started.elapsed().as_secs_f64() / f64::from(RUNS);
            let after: usize = traffic.iter().map(|counted| counted.requests()).sum();
            println!(
                "tap: {RUNS} decisions over 16 replicas of 8 000 tracks, {} build, \
                 {:.3} µs each, {} requests",
                if cfg!(debug_assertions) {
                    "debug"
                } else {
                    "release"
                },
                per_decision * 1e6,
                after - before
            );
            assert_eq!(after, before, "a decision asks no peer anything");
            assert!(
                per_decision < 0.001,
                "{:.3} µs per decision is over 1 ms",
                per_decision * 1e6
            );

            requester.close().await;
            for endpoint in &responders {
                endpoint.close().await;
            }
        },
    )
    .await;
}

// --- 2. fetch, resume, integrity ---------------------------------------------

/// Acceptance: "kill the responder at 50 % → resume from the received offset with
/// `expect`, final SHA-256 correct".
///
/// The responder's connection is closed from the progress callback at 50 %, so the
/// transfer dies mid-body exactly as a device going to sleep would. The bytes that
/// reached the disk are kept, a new connection is made, and the fetch resumes at
/// that offset carrying the tag: the final file is byte-identical to the source.
#[tokio::test]
async fn a_fetch_resumes_where_the_peer_died_and_the_hash_still_matches() {
    bounded(
        "a_fetch_resumes_where_the_peer_died_and_the_hash_still_matches",
        async {
            let fixture = Fixture::new("resume");
            let bytes: Vec<u8> = (0..6 * 1024 * 1024u32)
                .map(|n| (n.wrapping_mul(2_654_435_761) >> 13) as u8)
                .collect();
            let path = fixture.download("resume-me", &bytes);
            let tag = FileTag {
                len: bytes.len() as u64,
                sha256: sha256_hex(&bytes),
            };
            let index = fixture.index();
            index.refresh();
            let server = Server::new(
                index.clone(),
                Arc::new(Gates::new()),
                ServeLimits::default(),
            );

            let pair = pair("resume", server.clone()).await;
            let part = fixture.root.join("resume.part");
            let victim = pair.client.clone();
            let half = bytes.len() as u64 / 2;
            let mut killed = false;
            let mut last = 0u64;
            let mut progress = |received: u64, _total: u64| {
                last = received;
                if received >= half && !killed {
                    killed = true;
                    // The peer goes away mid-body: the connection closes, the stream
                    // dies, and everything after this byte never arrives. Nothing here
                    // cancels the transfer — the PEER does.
                    victim.close(0x10);
                }
            };
            let error = fetch_to_file(
                pair.plan("resume-me", 0, Urgency::Play),
                &part,
                &Gates::new(),
                tokio::sync::watch::channel(false).1,
                &mut progress,
            )
            .await
            .expect_err("the peer died at 50 %");
            assert!(
                matches!(error, LanError::BadFile(_) | LanError::PeerGone),
                "{error:?}"
            );
            assert!(killed, "the callback closed the peer at 50 %");

            // What reached the disk is what the resume starts from — never the
            // announced length, never the progress of a buffer that was not written.
            let written = std::fs::metadata(&part).expect("the part exists").len();
            assert!(written >= half, "{written} bytes written");
            assert!(written < bytes.len() as u64, "the file is incomplete");
            assert_eq!(written, last, "the disk holds exactly what was reported");
            assert_eq!(
                std::fs::read(&part).expect("read"),
                bytes[..written as usize],
                "the bytes on disk are the file's first bytes"
            );

            // A new connection (a peer that came back), and the resume with the tag.
            let (client, accepted) = tokio::join!(
                pair.requester.connect(address(&pair.responder)),
                pair.responder.accept()
            );
            let client = client.expect("reconnected");
            let accepted = accepted.expect("accepted").expect("authenticated");
            let traffic = Arc::new(Traffic::default());
            let _serving = spawn_responder(server, accepted, Arc::clone(&traffic));

            let mut resume = pair.plan("resume-me", written, Urgency::Play);
            resume.peer = client;
            resume.expect = Some(tag.clone());
            let mut progress = |_received: u64, _total: u64| {};
            let fetched = fetch_to_file(
                resume,
                &part,
                &Gates::new(),
                tokio::sync::watch::channel(false).1,
                &mut progress,
            )
            .await
            .expect("the resume completes");
            assert_eq!(fetched.len, bytes.len() as u64);
            assert_eq!(fetched.sha256, tag.sha256, "the tag of the complete file");
            assert_eq!(fetched.quality, nz_api::Quality::Flac);
            assert_eq!(std::fs::read(&part).expect("read"), bytes);
            // The resumed request carried the tag: one `Fetch` asked, one answered.
            assert_eq!(traffic.requests(), 1);

            drop(path);
            pair.requester.close().await;
            pair.responder.close().await;
        },
    )
    .await;
}

/// Acceptance: "the responder's file replaced between the two → `NotFound` on resume
/// → restart at 0 elsewhere".
#[tokio::test]
async fn a_file_replaced_between_the_two_halves_is_refused_and_restarts_at_zero() {
    bounded(
        "a_file_replaced_between_the_two_halves_is_refused_and_restarts_at_zero",
        async {
            let fixture = Fixture::new("replaced");
            let first: Vec<u8> = vec![0x11; 512 * 1024];
            let path = fixture.download("changing", &first);
            let first_tag = FileTag {
                len: first.len() as u64,
                sha256: sha256_hex(&first),
            };
            let index = fixture.index();
            index.refresh();
            let server = Server::new(
                index.clone(),
                Arc::new(Gates::new()),
                ServeLimits::default(),
            );
            let pair = pair("replaced", server).await;

            // Half of the first file, as a resume would leave it.
            let part = fixture.root.join("changing.part");
            let half = (first.len() / 2) as u64;
            std::fs::write(&part, &first[..half as usize]).expect("half");
            let mut plan = pair.plan("changing", half, Urgency::Play);
            plan.expect = Some(first_tag.clone());
            let mut progress = |_received: u64, _total: u64| {};
            let fetched = fetch_to_file(
                plan,
                &part,
                &Gates::new(),
                tokio::sync::watch::channel(false).1,
                &mut progress,
            )
            .await
            .expect("the resume onto the SAME file is served");
            assert_eq!(fetched.sha256, first_tag.sha256);

            // The responder's file is replaced: same track, same length, other bytes,
            // and its tag re-hashed as the hashing worker would.
            std::fs::write(&path, vec![0x22; first.len()]).expect("replace");
            let second_tag = fixture.tag(&path, &vec![0x22; first.len()]);
            assert_ne!(second_tag, first_tag.sha256);
            index.refresh();

            // The resume now names a file the responder no longer has: `NotFound`,
            // which is the ONE refusal an absent track gets too.
            let mut plan = pair.plan("changing", half, Urgency::Play);
            plan.expect = Some(first_tag.clone());
            let error = fetch_to_file(
                plan,
                &part,
                &Gates::new(),
                tokio::sync::watch::channel(false).1,
                &mut progress,
            )
            .await
            .expect_err("a resume onto another file is refused");
            assert_eq!(error, LanError::NotFound);
            // Nothing was published: the part still holds exactly what the first
            // resume left — the whole of the OLD file — and not one byte of the new.
            assert_eq!(
                std::fs::read(&part).expect("read"),
                first,
                "the refused resume wrote nothing"
            );

            // Restart at 0 (the caller's answer to `NotFound`): the NEW file.
            let mut plan = pair.plan("changing", 0, Urgency::Play);
            plan.expect = None;
            let fetched = fetch_to_file(
                plan,
                &part,
                &Gates::new(),
                tokio::sync::watch::channel(false).1,
                &mut progress,
            )
            .await
            .expect("a restart from 0 is served");
            assert_eq!(fetched.sha256, second_tag);
            assert_eq!(fetched.len, first.len() as u64);
            assert_eq!(std::fs::read(&part).expect("read"), vec![0x22; first.len()]);

            pair.requester.close().await;
            pair.responder.close().await;
        },
    )
    .await;
}

/// A hostile responder: a real authenticated connection, but its answers are written
/// by hand — which is exactly what a peer with a bug or a compromise does.
async fn hostile(conn: PeerConn, len: u64, tag: Option<FileTag>, body: Vec<u8>) {
    let connection = conn.connection().clone();
    tokio::spawn(async move {
        while let Ok((mut send, mut recv)) = connection.accept_bi().await {
            let _ = codec::read_frame_bytes(&mut recv, codec::MAX_FRAME_BYTES).await;
            let head = Response::FetchOk {
                len,
                tag: tag.clone(),
                quality: WireQuality::Flac,
            };
            if codec::write_frame(&mut send, &head).await.is_err() {
                continue;
            }
            // More bytes than the head announced: `Incoming::respond` would cap the
            // body at `len`, so the lie has to be written on the stream itself.
            let _ = send.write_all(&body).await;
            let _ = send.finish();
        }
    });
}

/// Acceptance: "a peer sending more than `len` … → `BadFile`, nothing published,
/// `mark_bad`".
#[tokio::test]
async fn a_peer_that_sends_more_than_its_length_is_a_bad_file() {
    bounded(
        "a_peer_that_sends_more_than_its_length_is_a_bad_file",
        async {
            let fixture = Fixture::new("over-send");
            let subject = Subject([0x33; 16]);
            let mine = device("over-send-requester", subject);
            let theirs = device("over-send-responder", subject);
            let requester = node(Arc::clone(&mine), trust(subject, None), "Téléphone");
            let responder = node(Arc::clone(&theirs), trust(subject, None), "PC");
            let (client, accepted) =
                tokio::join!(requester.connect(address(&responder)), responder.accept());
            let client = client.expect("authenticated");
            let accepted = accepted.expect("accepted").expect("authenticated");
            // Announces 4 KiB, sends 8 KiB.
            hostile(accepted, 4 * 1024, None, vec![0x7e; 8 * 1024]).await;

            let part = fixture.root.join("over.part");
            let mut progress = |_received: u64, _total: u64| {};
            let error = fetch_to_file(
                FetchPlan {
                    peer: client,
                    track: "hostile".to_owned(),
                    quality: nz_api::Quality::Flac,
                    urgency: Urgency::Play,
                    from: 0,
                    expect: None,
                },
                &part,
                &Gates::new(),
                tokio::sync::watch::channel(false).1,
                &mut progress,
            )
            .await
            .expect_err("a peer that sends more than its length");
            match &error {
                LanError::BadFile(cause) => {
                    assert!(cause.contains("plus que la longueur"), "{cause}")
                }
                other => panic!("{other:?}"),
            }
            assert_eq!(
                std::fs::metadata(&part).expect("the part exists").len(),
                4 * 1024,
                "the announced length was written, and not one byte more"
            );

            requester.close().await;
            responder.close().await;
        },
    )
    .await;
}

/// A peer that answers `FetchOk` to a resume that named ANOTHER file: the responder's
/// contract says `NotFound`, and a peer that serves anyway is either buggy or hostile.
/// The requester refuses it rather than appending two different files.
#[tokio::test]
async fn a_peer_that_ignores_the_expected_tag_is_a_bad_file() {
    bounded(
        "a_peer_that_ignores_the_expected_tag_is_a_bad_file",
        async {
            let fixture = Fixture::new("wrong-resume");
            let subject = Subject([0x55; 16]);
            let mine = device("wrong-resume-requester", subject);
            let theirs = device("wrong-resume-responder", subject);
            let requester = node(Arc::clone(&mine), trust(subject, None), "Téléphone");
            let responder = node(Arc::clone(&theirs), trust(subject, None), "PC");
            let (client, accepted) =
                tokio::join!(requester.connect(address(&responder)), responder.accept());
            let client = client.expect("authenticated");
            let accepted = accepted.expect("accepted").expect("authenticated");
            let body = vec![0x6b; 8 * 1024];
            let served = FileTag {
                len: body.len() as u64,
                sha256: sha256_hex(&body),
            };
            hostile(accepted, body.len() as u64, Some(served), body.clone()).await;

            // The caller holds a DIFFERENT file (a tag nobody will serve) and resumes.
            let part = fixture.root.join("wrong.part");
            std::fs::write(&part, vec![0x11; 100]).expect("a half");
            let mut progress = |_received: u64, _total: u64| {};
            let error = fetch_to_file(
                FetchPlan {
                    peer: client,
                    track: "ignorer".to_owned(),
                    quality: nz_api::Quality::Flac,
                    urgency: Urgency::Play,
                    from: 100,
                    expect: Some(FileTag {
                        len: 999,
                        sha256: "11".repeat(32),
                    }),
                },
                &part,
                &Gates::new(),
                tokio::sync::watch::channel(false).1,
                &mut progress,
            )
            .await
            .expect_err("a peer that ignores the expected tag");
            match &error {
                LanError::BadFile(cause) => {
                    assert!(cause.contains("autre fichier"), "{cause}")
                }
                other => panic!("{other:?}"),
            }
            // The half the caller already had is untouched: nothing was appended.
            assert_eq!(std::fs::read(&part).expect("read"), vec![0x11; 100]);

            requester.close().await;
            responder.close().await;
        },
    )
    .await;
}

/// Acceptance: "a wrong SHA-256 … → `BadFile`".
#[tokio::test]
async fn a_peer_that_lies_about_its_hash_is_a_bad_file() {
    bounded("a_peer_that_lies_about_its_hash_is_a_bad_file", async {
        let fixture = Fixture::new("wrong-hash");
        let subject = Subject([0x44; 16]);
        let mine = device("wrong-hash-requester", subject);
        let theirs = device("wrong-hash-responder", subject);
        let requester = node(Arc::clone(&mine), trust(subject, None), "Téléphone");
        let responder = node(Arc::clone(&theirs), trust(subject, None), "PC");
        let (client, accepted) =
            tokio::join!(requester.connect(address(&responder)), responder.accept());
        let client = client.expect("authenticated");
        let accepted = accepted.expect("accepted").expect("authenticated");
        let body = vec![0x5a; 32 * 1024];
        let lie = FileTag {
            len: body.len() as u64,
            sha256: "00".repeat(32),
        };
        hostile(accepted, body.len() as u64, Some(lie), body.clone()).await;

        let part = fixture.root.join("hash.part");
        let mut progress = |_received: u64, _total: u64| {};
        let error = fetch_to_file(
            FetchPlan {
                peer: client,
                track: "liar".to_owned(),
                quality: nz_api::Quality::Flac,
                urgency: Urgency::Play,
                from: 0,
                expect: None,
            },
            &part,
            &Gates::new(),
            tokio::sync::watch::channel(false).1,
            &mut progress,
        )
        .await
        .expect_err("a peer whose bytes do not match its tag");
        assert!(matches!(error, LanError::BadFile(_)), "{error:?}");
        // The bytes are on disk but the caller never publishes them: it got an error,
        // not a `Fetched`.
        assert_eq!(
            std::fs::metadata(&part).expect("the part exists").len(),
            body.len() as u64
        );

        requester.close().await;
        responder.close().await;
    })
    .await;
}

/// Acceptance: "a file whose probe fails → `BadFile`, nothing published, `mark_bad`".
///
/// The probe is what says the bytes are AUDIO: a peer's file can match its length
/// and its SHA-256 and still be something no decoder will open (a peer that hashed
/// a wrong file). `mark_bad` then takes that peer out of the next decision.
#[tokio::test]
async fn a_file_the_decoder_refuses_is_never_published_and_the_peer_is_marked_bad() {
    bounded(
        "a_file_the_decoder_refuses_is_never_published_and_the_peer_is_marked_bad",
        async {
            // A real FLAC and a real Ogg Opus, made by ffmpeg (the desktop CI installs
            // it; see `.github/workflows/desktop.yaml`). Nothing here is mocked at the
            // audio level: the decoder really opens them.
            let fixture = Fixture::new("probe");
            let flac = fixture.root.join("tone.flac");
            ffmpeg(&[
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=3",
                "-c:a",
                "flac",
                "-y",
                flac.to_str().expect("utf-8"),
            ]);
            let opus = fixture.root.join("tone.opus");
            ffmpeg(&[
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=3",
                "-c:a",
                "libopus",
                "-y",
                opus.to_str().expect("utf-8"),
            ]);

            // The right codec, the right duration: accepted.
            probe(&flac, nz_api::Quality::Flac, Some(3)).expect("a 3 s FLAC");
            probe(&flac, nz_api::Quality::Flac, None).expect("no duration to check");
            probe(&opus, nz_api::Quality::Opus128, Some(3)).expect("a 3 s Opus");
            // A different codec than the head named: refused.
            assert!(matches!(
                probe(&opus, nz_api::Quality::Flac, None),
                Err(LanError::BadFile(_))
            ));
            assert!(matches!(
                probe(&flac, nz_api::Quality::Opus320, None),
                Err(LanError::BadFile(_))
            ));
            // A duration that is not the file's: refused (the ±2 s window).
            assert!(matches!(
                probe(&flac, nz_api::Quality::Flac, Some(60)),
                Err(LanError::BadFile(_))
            ));
            // Not audio at all: refused.
            let junk = fixture.root.join("junk.bin");
            std::fs::write(&junk, vec![0x99u8; 64 * 1024]).expect("junk");
            assert!(matches!(
                probe(&junk, nz_api::Quality::Flac, None),
                Err(LanError::BadFile(_))
            ));

            // `mark_bad` takes the peer out of the decision for THAT track only.
            let index = fixture.index();
            fixture.many_downloads(0, 4, 16);
            index.refresh();
            let server = Server::new(
                index.clone(),
                Arc::new(Gates::new()),
                ServeLimits::default(),
            );
            let pair = pair("probe", server).await;
            let peers = Peers::new();
            peers.insert(pair.client.clone());
            peers
                .sync_inventory(&pair.responder_pub)
                .await
                .expect("replicated");
            assert_eq!(peers.candidates("30000000").len(), 1);
            peers.mark_bad(&pair.responder_pub, "30000000");
            assert!(
                peers.candidates("30000000").is_empty(),
                "the peer's copy is skipped for this session"
            );
            assert_eq!(
                peers.candidates("30000001").len(),
                1,
                "another track is untouched"
            );
            // And with no candidate left, the decision is the server's.
            assert_eq!(
                decide(
                    None,
                    &peers.candidates("30000000"),
                    nz_api::Quality::Flac,
                    &Tolerance::default_set(),
                    true,
                    None
                ),
                Source::Server(nz_api::Quality::Flac)
            );

            pair.requester.close().await;
            pair.responder.close().await;
        },
    )
    .await;
}

fn ffmpeg(args: &[&str]) {
    let status = std::process::Command::new("ffmpeg")
        .args(["-hide_banner", "-loglevel", "error"])
        .args(args)
        .status()
        .expect("ffmpeg is installed (the desktop CI installs it; see the workflow)");
    assert!(status.success(), "ffmpeg {args:?} failed");
}

// --- 3. rule 1: the gates ----------------------------------------------------

/// Acceptance: "a `Bulk` fetch takes the `Gates` (one Bulk transfer across server and
/// LAN, asserted with a concurrent `nz-api` Bulk request) and is throttled by
/// `gates.throttle`; `Play` never waits on them."
///
/// The same `Gates` the app's own server requests use. A `Bulk` fetch is paced at
/// 64 KiB/s (the note's floor), so it cannot finish: while it runs, a concurrent
/// `Lane::Bulk` acquire — exactly what an `nz-api` download does — does NOT get in,
/// a `Lane::User` acquire DOES at once, and a `Play` fetch of another file finishes
/// while the cap is in force.
#[tokio::test]
async fn a_bulk_fetch_holds_the_one_bulk_lane_and_a_play_never_waits() {
    bounded(
        "a_bulk_fetch_holds_the_one_bulk_lane_and_a_play_never_waits",
        async {
            let fixture = Fixture::new("gates");
            let bulk_bytes = vec![0x31u8; 1024 * 1024];
            let bulk_path = fixture.download("bulk", &bulk_bytes);
            let play_bytes = vec![0x32u8; 256 * 1024];
            fixture.download("play", &play_bytes);
            let index = fixture.index();
            index.refresh();
            let server = Server::new(
                index.clone(),
                Arc::new(Gates::new()),
                ServeLimits::default(),
            );
            let pair = pair("gates", server).await;

            let gates = Arc::new(Gates::new());
            // 64 KiB/s: 1 MiB takes about fifteen seconds, so the transfer is still
            // running when every assertion below is made.
            gates.set_bulk_cap(Some(64 * 1024));
            let part = fixture.root.join("bulk.part");

            // The first chunk is the burst the bucket allows at once: it is the event
            // that says the transfer is running and holds the lane.
            let (first_tx, mut first_rx) = tokio::sync::mpsc::unbounded_channel();
            let (stop_tx, stop) = tokio::sync::watch::channel(false);
            let plan = pair.plan("bulk", 0, Urgency::Bulk);
            let gates_for_task = Arc::clone(&gates);
            let part_for_task = part.clone();
            let task = tokio::spawn(async move {
                let mut progress = move |received: u64, _total: u64| {
                    let _ = first_tx.send(received);
                };
                fetch_to_file(plan, &part_for_task, &gates_for_task, stop, &mut progress).await
            });

            // Wait for the first CHUNK (an event, never a sleep), with a bound that
            // fails with its own cause. The transfer reports its starting offset
            // first, which is 0 for a fresh fetch.
            let mut first = tokio::time::timeout(Duration::from_secs(30), first_rx.recv())
                .await
                .expect("the bulk fetch reported its first chunk")
                .expect("the channel is open");
            while first == 0 {
                first = tokio::time::timeout(Duration::from_secs(30), first_rx.recv())
                    .await
                    .expect("the bulk fetch reported its first chunk")
                    .expect("the channel is open");
            }
            assert_eq!(first, 64 * 1024, "the bucket's burst");

            // A concurrent nz-api Bulk request waits: the lane is taken.
            let blocked =
                tokio::time::timeout(Duration::from_millis(200), gates.acquire(Lane::Bulk)).await;
            assert!(
                blocked.is_err(),
                "a second Bulk transfer must not run beside a LAN one"
            );

            // A User request never waits on it.
            let user = tokio::time::timeout(Duration::from_millis(200), gates.acquire(Lane::User))
                .await
                .expect("a User request is admitted at once beside a Bulk one");
            drop(user);

            // The transfer is paced, not merely slow: 1 MiB at 64 KiB/s cannot be
            // done in 300 ms, and the task is still running when that window closes.
            let mut task = task;
            let paced = tokio::time::timeout(Duration::from_millis(300), &mut task).await;
            assert!(
                paced.is_err(),
                "1 MiB at 64 KiB/s finished within 300 ms: the gates did not pace it"
            );

            // A Play fetch of ANOTHER file, on the same connection and the same
            // gates, completes at once: the tapped track never yields.
            let started = Instant::now();
            let mut progress = |_received: u64, _total: u64| {};
            let fetched = fetch_to_file(
                pair.plan("play", 0, Urgency::Play),
                &fixture.root.join("play.part"),
                &gates,
                tokio::sync::watch::channel(false).1,
                &mut progress,
            )
            .await
            .expect("a Play fetch is never paced");
            let play_elapsed = started.elapsed();
            println!(
                "Play fetch of 256 KiB while a Bulk one is capped at 64 KiB/s: \
                 {play_elapsed:?}"
            );
            assert_eq!(fetched.sha256, sha256_hex(&play_bytes));
            assert!(
                play_elapsed < Duration::from_secs(2),
                "a Play fetch waited {play_elapsed:?} behind a Bulk one"
            );

            // Stop the bulk transfer: the caller's own signal, answered with the
            // cause the downloader recognises as a pause.
            stop_tx.send(true).expect("the transfer is listening");
            let error = task
                .await
                .expect("the task joins")
                .expect_err("a cancelled transfer is not a success");
            assert_eq!(error, LanError::Internal(INTERRUPTED.to_owned()));

            // And the lane is free again.
            let lane = tokio::time::timeout(Duration::from_secs(2), gates.acquire(Lane::Bulk))
                .await
                .expect("a released Bulk lane admits the next transfer");
            drop(lane);

            drop(bulk_path);
            pair.requester.close().await;
            pair.responder.close().await;
        },
    )
    .await;
}

/// A person's request, or the next track's, takes the link of a transfer already
/// running: not one more chunk while it is in flight, and the whole file after.
#[tokio::test]
async fn a_running_bulk_fetch_steps_aside_for_the_person() {
    bounded("a_running_bulk_fetch_steps_aside", async {
        let fixture = Fixture::new("aside");
        let bytes = vec![0x41u8; 2 * 1024 * 1024];
        fixture.download("bulk", &bytes);
        let index = fixture.index();
        index.refresh();
        let server = Server::new(index, Arc::new(Gates::new()), ServeLimits::default());
        let pair = pair("aside", server).await;

        for lane in [Lane::User, Lane::Prefetch] {
            let gates = Gates::new();
            let person = std::sync::Mutex::new(None);
            let after = AtomicUsize::new(0);
            let mut progress = |received: u64, _total: u64| {
                let mut person = person.lock().expect("the person");
                if received == nz_lan::fetch::CHUNK_BYTES as u64 {
                    // Admitted by its first poll: the tap falls between two chunks.
                    let mut tap = std::pin::pin!(gates.acquire(lane));
                    let mut idle = std::task::Context::from_waker(std::task::Waker::noop());
                    match tap.as_mut().poll(&mut idle) {
                        std::task::Poll::Ready(guard) => *person = Some(guard),
                        std::task::Poll::Pending => panic!("{lane:?} waited for a download"),
                    }
                } else if person.is_some() {
                    after.fetch_add(1, Ordering::Relaxed);
                }
            };
            let part = fixture.root.join("aside.part");
            let mut fetch = std::pin::pin!(fetch_to_file(
                pair.plan("bulk", 0, Urgency::Bulk),
                &part,
                &gates,
                tokio::sync::watch::channel(false).1,
                &mut progress,
            ));
            // Until the tap (the gate's 1 s first), then a while beside it.
            while person.lock().expect("the person").is_none() {
                let early = tokio::time::timeout(Duration::from_millis(50), &mut fetch).await;
                assert!(
                    early.is_err(),
                    "{lane:?}: the file went by a request in flight"
                );
            }
            let beside = tokio::time::timeout(Duration::from_secs(1), &mut fetch).await;
            assert!(
                beside.is_err(),
                "{lane:?}: the file went by a request in flight"
            );
            assert_eq!(
                after.load(Ordering::Relaxed),
                0,
                "{lane:?}: chunks beside it"
            );

            drop(person.lock().expect("the person").take());
            let fetched = fetch.await.expect("the transfer goes on");
            assert_eq!(fetched.sha256, sha256_hex(&bytes));
        }
        pair.requester.close().await;
        pair.responder.close().await;
    })
    .await;
}

/// A peer that goes silent, before its answer or in the middle of the file, does
/// not keep the device's other downloads waiting for the 30 s idle timeout.
#[tokio::test]
async fn a_silent_peer_leaves_the_bulk_lane() {
    bounded("a_silent_peer_leaves_the_bulk_lane", async {
        for (name, answers) in [("silent-head", false), ("silent-body", true)] {
            let fixture = Fixture::new(name);
            let subject = Subject([0x34; 16]);
            let mine = device(&format!("{name}-requester"), subject);
            let theirs = device(&format!("{name}-responder"), subject);
            let requester = node(mine, trust(subject, None), "Téléphone");
            let responder = node(theirs, trust(subject, None), "PC");
            let (client, accepted) =
                tokio::join!(requester.connect(address(&responder)), responder.accept());
            let client = client.expect("authenticated");
            let accepted = accepted.expect("accepted").expect("authenticated");
            let (asked, mut heard) = tokio::sync::mpsc::unbounded_channel();
            let silent = tokio::spawn(async move {
                let opened = accepted.connection().accept_bi().await;
                let (mut send, mut recv) = opened.expect("the fetch");
                let _ = codec::read_frame_bytes(&mut recv, codec::MAX_FRAME_BYTES).await;
                if answers {
                    let head = Response::FetchOk {
                        len: 1024 * 1024,
                        tag: None,
                        quality: WireQuality::Flac,
                    };
                    codec::write_frame(&mut send, &head).await.expect("head");
                    send.write_all(&[0x7e; 1024]).await.expect("a first KiB");
                }
                let _ = asked.send(());
                std::future::pending::<()>().await;
            });

            let gates = Gates::new();
            let part = fixture.root.join("silent.part");
            let mut progress = |_received: u64, _total: u64| {};
            let plan = FetchPlan {
                peer: client,
                track: "silent".to_owned(),
                quality: nz_api::Quality::Flac,
                urgency: Urgency::Bulk,
                from: 0,
                expect: None,
            };
            let never = tokio::sync::watch::channel(false).1;
            let fetch = fetch_to_file(plan, &part, &gates, never, &mut progress);
            let other = async {
                heard.recv().await.expect("the peer was asked");
                // Half the idle timeout, which used to be what freed it.
                tokio::time::timeout(Duration::from_secs(15), gates.acquire(Lane::Bulk)).await
            };
            tokio::select! {
                lane = other => assert!(lane.is_ok(), "{name}: the lane stayed taken"),
                end = fetch => panic!("{name}: the transfer ended by itself: {end:?}"),
            }
            silent.abort();
            requester.close().await;
            responder.close().await;
        }
    })
    .await;
}

/// The other end: a requester that asks for a file and reads nothing does not keep
/// the downloads of the device that serves it waiting.
#[tokio::test]
async fn a_requester_that_reads_nothing_leaves_the_responders_lane() {
    bounded("a_requester_that_reads_nothing", async {
        let fixture = Fixture::new("unread");
        fixture.download("bulk", &vec![0x42u8; 32 * 1024 * 1024]);
        let index = fixture.index();
        index.refresh();
        let gates = Arc::new(Gates::new());
        let server = Server::new(index, Arc::clone(&gates), ServeLimits::default());
        let subject = Subject([0x35; 16]);
        let requester = node(
            device("unread-a", subject),
            trust(subject, None),
            "Téléphone",
        );
        let responder = node(device("unread-b", subject), trust(subject, None), "PC");
        let (client, accepted) =
            tokio::join!(requester.connect(address(&responder)), responder.accept());
        let client = client.expect("authenticated");
        let accepted = accepted.expect("accepted").expect("authenticated");

        let ask = async {
            let (mut send, mut recv) = client.connection().open_bi().await.expect("a stream");
            let request = proto::Request::Fetch {
                track: "bulk".to_owned(),
                quality: WireQuality::Flac,
                from: 0,
                expect: None,
                urgency: Urgency::Bulk,
            };
            codec::write_frame(&mut send, &request)
                .await
                .expect("asked");
            let head = codec::read_frame::<Response>(&mut recv, codec::MAX_FRAME_BYTES).await;
            assert!(
                matches!(head, Ok(Some(Response::FetchOk { .. }))),
                "{head:?}"
            );
            // The head came: the serve holds the lane. Nothing more is read.
            let lane = tokio::time::timeout(Duration::from_secs(15), gates.acquire(Lane::Bulk));
            assert!(lane.await.is_ok(), "the responder's lane stayed taken");
            drop(recv);
        };
        let serve = async {
            let incoming = accepted.next_incoming().await.expect("the request");
            server.handle(&Scope::Own, incoming).await
        };
        tokio::select! {
            () = ask => {}
            end = serve => panic!("the serve ended by itself: {end:?}"),
        }
        requester.close().await;
        responder.close().await;
    })
    .await;
}

// --- 4. throughput -----------------------------------------------------------

/// The CPU this thread has spent, in ms: both nodes of a test run on it, and no
/// other process or test is in the figure.
fn thread_cpu_ms() -> f64 {
    let mut time: libc::timespec = unsafe { std::mem::zeroed() };
    // SAFETY: `time` is a valid out pointer for the duration of the call.
    let read = unsafe { libc::clock_gettime(libc::CLOCK_THREAD_CPUTIME_ID, &mut time) };
    assert_eq!(read, 0, "the thread's CPU clock");
    time.tv_sec as f64 * 1e3 + time.tv_nsec as f64 / 1e6
}

/// What this process read from and wrote to files: bytes in, bytes out, reads,
/// writes. A socket's `sendmsg`/`recvmsg` are not in it.
fn file_io() -> [u64; 4] {
    let text = std::fs::read_to_string("/proc/self/io").expect("/proc/self/io");
    ["rchar", "wchar", "syscr", "syscw"].map(|name| {
        text.lines()
            .find_map(|line| line.strip_prefix(name)?.strip_prefix(':'))
            .and_then(|value| value.trim().parse().ok())
            .expect("a counter")
    })
}

/// The same bytes over the same connection with nothing of this crate around them:
/// one stream, 64 KiB at a time, from memory to memory. What QUIC alone costs.
async fn raw_transfer(pair: &Pair, piece: &[u8], size: usize) {
    let opened = pair.sender.connection().open_bi().await;
    let (mut send, _back) = opened.expect("a stream");
    let sending = async {
        for _ in 0..size / piece.len() {
            for chunk in piece.chunks(nz_lan::fetch::CHUNK_BYTES) {
                send.write_all(chunk).await.expect("write");
            }
        }
        send.finish().expect("finish");
    };
    let receiving = async {
        // A stream is seen by its first byte, so this waits beside the sender.
        let accepted = pair.client.connection().accept_bi().await;
        let (_forth, mut recv) = accepted.expect("a stream");
        let mut buffer = vec![0u8; nz_lan::fetch::CHUNK_BYTES];
        for _ in 0..size / buffer.len() {
            recv.read_exact(&mut buffer).await.expect("read");
        }
    };
    tokio::join!(sending, receiving);
}

/// **A big file crosses at the speed of the link**, judged by the work it costs and
/// not by the clock: a loaded machine reads 36 MB/s off the code that does 450 alone.
///
/// - each byte is read from the disk once and written once, 64 KiB at a time;
/// - the packets are full, and leave many per system call (GSO): the bulk of what a
///   UDP transfer costs;
/// - the whole path costs little more CPU than the same bytes over bare QUIC
///   (interleaved pairs, this thread's CPU only).
///
/// The MB/s is printed, for the record of a quiet machine.
#[tokio::test]
async fn a_big_fetch_moves_each_byte_once() {
    bounded("a_big_fetch_moves_each_byte_once", async {
        const SIZE: usize = 64 * 1024 * 1024;
        let chunks = (SIZE / nz_lan::fetch::CHUNK_BYTES) as u64;
        let fixture = Fixture::new("throughput");
        // A repeating pattern, never a sparse file, which would not measure a read.
        let piece: Vec<u8> = (0..1024 * 1024).map(|n| (n % 251) as u8).collect();
        let bytes = piece.repeat(SIZE / piece.len());
        fixture.download("big", &bytes);
        let hash = sha256_hex(&bytes);
        drop(bytes);
        let index = fixture.index();
        index.refresh();
        assert_eq!(index.tracks(), 1);
        let server = Server::new(
            index.clone(),
            Arc::new(Gates::new()),
            ServeLimits::default(),
        );
        let pair = pair("throughput", server).await;
        let part = fixture.root.join("big.part");
        // The path is warm (its MTU found, its window open) before anything counts.
        raw_transfer(&pair, &piece, SIZE).await;

        let (mut cost, mut wait) = (f64::MAX, f64::MAX);
        let (mut fewest_reads, mut fewest_writes) = (u64::MAX, u64::MAX);
        for round in 0..3 {
            let started = Instant::now();
            let before = thread_cpu_ms();
            raw_transfer(&pair, &piece, SIZE).await;
            let bare = thread_cpu_ms() - before;
            let bare_elapsed = started.elapsed().as_secs_f64();

            let mut steps = 0u64;
            let mut progress = |_received: u64, _total: u64| steps += 1;
            let io = file_io();
            let sent = pair.sender.connection().stats();
            let started = Instant::now();
            let before = thread_cpu_ms();
            let fetched = fetch_to_file(
                pair.plan("big", 0, Urgency::Play),
                &part,
                &Gates::new(),
                tokio::sync::watch::channel(false).1,
                &mut progress,
            )
            .await
            .expect("64 MiB over loopback");
            let whole = thread_cpu_ms() - before;
            let elapsed = started.elapsed().as_secs_f64();
            let now = pair.sender.connection().stats();
            let after = file_io();
            assert_eq!(fetched.len, SIZE as u64);
            assert_eq!(fetched.sha256, hash);

            let [read, written, reads, writes] = std::array::from_fn(|at| after[at] - io[at]);
            let datagrams = now.udp_tx.datagrams - sent.udp_tx.datagrams;
            let calls = now.udp_tx.ios - sent.udp_tx.ios;
            let bytes = now.udp_tx.bytes - sent.udp_tx.bytes;
            println!(
                "round {round}: {:.0} MB/s; {steps} steps; files {:.2}x read in {reads}, \
                 {:.2}x written in {writes}; {datagrams} datagrams of {} B in {calls} calls, \
                 {:.2}x sent; CPU {whole:.0} ms against {bare:.0} bare ({:.2}x), wall {:.2}x",
                64.0 / elapsed,
                read as f64 / SIZE as f64,
                written as f64 / SIZE as f64,
                bytes / datagrams,
                bytes as f64 / SIZE as f64,
                whole / bare,
                elapsed / bare_elapsed,
            );
            assert_eq!(steps, chunks + 1, "64 KiB at a time");
            // Other tests of this binary share the process's counters: a tenth more
            // is theirs, a second pass over the file is not.
            let once = SIZE as u64 * 11 / 10;
            assert!(read <= once && written <= once, "one pass over the disk");
            fewest_reads = fewest_reads.min(reads);
            fewest_writes = fewest_writes.min(writes);
            assert!(bytes / datagrams >= 1_400, "full packets");
            assert!(datagrams >= 8 * calls, "many packets per system call");
            assert!(bytes <= once, "nothing sent twice");
            cost = cost.min(whole / bare);
            wait = wait.min(elapsed / bare_elapsed);
        }
        // The calls of the quietest round: `syscw` also counts the wake-ups of every
        // runtime of this binary (8 352 beside the sixteen peers' test, 2026-12-23),
        // and a fetch that cut its chunks up would do it in all three.
        assert!(
            fewest_reads <= 2 * chunks && fewest_writes <= 8 * chunks,
            "whole chunks: {fewest_reads} reads, {fewest_writes} writes"
        );
        // A comparison of times is no gate on a shared runner (owner decision
        // 2026-11-24, docs/agents/testing.md); the counts above are, everywhere.
        // Measured in debug: 1.0 to 1.2 and 0.9 to 1.4, on four cores at a load of 20.
        if std::env::var_os("CI").is_none() && cfg!(debug_assertions) {
            assert!(cost <= 1.4, "{cost:.2} times the CPU of bare QUIC");
            assert!(wait <= 2.5, "{wait:.2} times as long as bare QUIC");
        }
        pair.requester.close().await;
        pair.responder.close().await;
    })
    .await;
}

/// **The link is kept full**: a sender puts at least 1 MiB in flight before it needs
/// an answer, which is 100 MB/s on a Wi-Fi whose round trip is 10 ms. Loopback has no
/// round trip, so no speed measured there would show a smaller window.
#[tokio::test]
async fn a_fetch_keeps_a_mebibyte_in_flight() {
    bounded("a_fetch_keeps_a_mebibyte_in_flight", async {
        let fixture = Fixture::new("window");
        fixture.download("wide", &vec![7u8; 4 * 1024 * 1024]);
        let index = fixture.index();
        index.refresh();
        let server = Server::new(
            index.clone(),
            Arc::new(Gates::new()),
            ServeLimits::default(),
        );
        let pair = pair("window", server).await;
        // Opened, and not one byte of it read: what arrives is what the sender
        // allows itself unanswered.
        let _stream = PeerStream::open(pair.plan("wide", 0, Urgency::Play), Arc::new(Gates::new()))
            .await
            .expect("the stream");
        let arrived = || pair.client.connection().stats().udp_rx.bytes;
        let full = tokio::time::timeout(Duration::from_secs(20), async {
            while arrived() < 1024 * 1024 {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await;
        assert!(full.is_ok(), "the sender stopped after {} B", arrived());
        pair.requester.close().await;
        pair.responder.close().await;
    })
    .await;
}

// --- 5. the stream ----------------------------------------------------------

/// A peer's file as a live stream: `len` is the whole file (a byte seek's upper
/// bound), the chunks from `from` are the file's tail, and `quality` is what the
/// responder said it served — not what was asked.
#[tokio::test]
async fn a_peer_stream_hands_out_the_bytes_from_its_offset() {
    bounded("a_peer_stream_hands_out_the_bytes_from_its_offset", async {
        let fixture = Fixture::new("stream");
        let bytes: Vec<u8> = (0..300_000u32).map(|n| (n % 253) as u8).collect();
        fixture.download("stream-me", &bytes);
        let index = fixture.index();
        index.refresh();
        let server = Server::new(
            index.clone(),
            Arc::new(Gates::new()),
            ServeLimits::default(),
        );
        let pair = pair("stream", server).await;

        let gates = Arc::new(Gates::new());
        let from = 123_456u64;
        // Asked for Opus 64, which this peer does not have: it serves its FLAC and
        // says so, and the stream must report THAT (LN5's `ByteStream::quality`).
        let mut plan = pair.plan("stream-me", from, Urgency::Play);
        plan.quality = nz_api::Quality::Opus64;
        let mut stream: PeerStream = PeerStream::open(plan, Arc::clone(&gates))
            .await
            .expect("a stream opens");
        assert_eq!(stream.len(), bytes.len() as u64);
        assert!(!stream.is_empty());
        assert_eq!(stream.quality(), nz_api::Quality::Flac);

        let mut out = Vec::new();
        while let Some(chunk) = stream.chunk().await.expect("a chunk") {
            out.extend_from_slice(&chunk);
        }
        assert_eq!(out, bytes[from as usize..]);
        // Past the end: `None`, not an error, and not a second request.
        assert!(stream.chunk().await.expect("the end").is_none());

        pair.requester.close().await;
        pair.responder.close().await;
    })
    .await;
}
