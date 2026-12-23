//! Cover art: the encoded file, fetched on a lane, cached on disk, handed to
//! Android as a PATH. Owned by **MB2**.
//!
//! Rust fetches and keeps the bytes; **Android decodes** (`docs/agents/mobile.md`,
//! *Caches*): copying RGBA across JNI costs more than the platform decoder, and
//! Coil already downsamples to the view's size with hardware bitmaps. So the
//! answer here is a file name, and its cache is `nz-cache`'s 300 MB LRU — the
//! same store the desktop paints from.
//!
//! # The allow-list (`CarCovers`' rule)
//!
//! A cover URL comes from a server payload, so it is hostile until checked: the
//! app sends a request to the **configured origin** (its `/api/cover/<id>`,
//! carrying the session) or to `https://*.dzcdn.net` (the provider's CDN, no
//! cookie), and to nothing else. A private IP literal is refused on the CDN
//! branch — an album row naming `http://10.0.0.1/x.jpg` must not turn the phone
//! into a probe of the person's own network. A refused URL opens **no socket**
//! and says so in French (`Invalid`), which is what the cover acceptance counts.

use std::collections::{BTreeMap, HashMap};
use std::sync::{Arc, Mutex, Weak};
use std::time::{Duration, Instant};

use nz_api::{Api, Lane};

use super::{Core, CoreError, TAG_COVER, Url};

/// The cover cache's cap, in bytes — `docs/agents/desktop.md`, *Caches*.
/// `nz-cache`'s own default; named here because the phone evicts inline (there
/// is no `Bulk` worker yet to do it).
pub const COVER_CAP_BYTES: i64 = nz_cache::covers::DEFAULT_CAP_BYTES;

/// How many sleeves may be on the link at once. They travel on the `User` lane
/// (they are on screen), which holds six requests in all: a grid of thirty used
/// to take the six, and the title tapped meanwhile queued behind whole pictures
/// (rule 1). Two slots are now never theirs — the web keeps the same distance
/// with `lib/coverqueue.js` and the browser's own image priority. First asked,
/// first served; a sleeve scrolled away leaves the queue with its future.
pub(super) const COVERS_IN_FLIGHT: usize = 4;

/// The provider's CDN. The SPA's `CarCovers` allow-list, unchanged: the
/// configured origin or these hosts over HTTPS, nothing else.
const DZCDN: &str = "dzcdn.net";

/// A provider's sleeve still not there after this long gets the server's own copy
/// asked for BESIDE it (`Cover.svelte#STALL_MS`): the first to land is shown.
const COVER_STALL: Duration = Duration::from_secs(5);

/// Which title a provider's sleeve belongs to: the server serves the same art
/// from `/api/cover/<title>` when the CDN does not answer (`Cover.svelte`'s
/// `fallbackId`). A sleeve crosses to the view as its address alone, so the title
/// is kept here, for the last few thousand rows drawn.
static TITLE_OF: Mutex<BTreeMap<String, String>> = Mutex::new(BTreeMap::new());
const TITLES_KEPT: usize = 4_096;

/// The fetch of one picture under way: how the last one failed, and when.
pub(super) type Flight = tokio::sync::Mutex<Option<(Instant, CoreError)>>;
pub(super) type Flights = Mutex<HashMap<String, Weak<Flight>>>;

fn title_of(url: &str) -> Option<String> {
    TITLE_OF
        .lock()
        .unwrap_or_else(|err| err.into_inner())
        .get(url)
        .cloned()
}

/// The sleeve of a track's row, with what replaces it noted ([`TITLE_OF`]). A row
/// that names none still has a title, and the server finds its album's picture.
pub(crate) fn sleeve(track: &nz_model::Track) -> Option<String> {
    let title = track
        .id
        .as_ref()
        .map_or_else(|| track.deezer_id.to_string(), ToString::to_string);
    let Some(url) = track.album.cover.clone().filter(|url| !url.is_empty()) else {
        return (!title.is_empty()).then(|| format!("/api/cover/{title}"));
    };
    if url.starts_with("https://") {
        let mut titles = TITLE_OF.lock().unwrap_or_else(|err| err.into_inner());
        if !titles.contains_key(&url) {
            if titles.len() >= TITLES_KEPT {
                titles.clear();
            }
            titles.insert(url.clone(), title);
        }
    }
    Some(url)
}

/// Where one cover may be asked for.
#[derive(Debug, Clone, PartialEq, Eq)]
enum CoverRoute {
    /// Our own server: an API path without its `/api` prefix (`/cover/42?x=1`),
    /// asked with the session cookie.
    Api(String),
    /// The provider's CDN: an absolute HTTPS URL, asked with no cookie.
    External,
}

impl Core {
    /// The cached file for `url`, fetching it if needed.
    ///
    /// `size_px` is what the VIEW will draw the cover at: Rust does not resize
    /// (`nz-cache`'s `variant` would, and the note says Android decodes), so the
    /// value travels in the journal and in Coil's cache key. A cover scrolled
    /// away cancels the UniFFI future, which drops the `await` before anything is
    /// written — every step below is cancellation-safe.
    pub async fn cover_path(&self, url: &str, size_px: u32) -> Result<String, CoreError> {
        let url = url.trim();
        if url.is_empty() {
            return Err(CoreError::Invalid {
                detail: "Pochette sans adresse".to_owned(),
            });
        }
        let url = self.absolute_cover(url)?;
        let url = url.as_str();
        // A hit costs no request at all, which is what a scrolling list needs.
        if let Some(path) = self.cache().covers().get(url) {
            tracing::trace!(size_px, path = %path.display(), "cover hit");
            return Ok(path.display().to_string());
        }

        // An address the allow-list refuses is never asked; the title it stands
        // for has the server's own copy.
        let route = match (self.cover_route(url), title_of(url)) {
            (Ok(route), _) => route,
            (Err(_), Some(title)) => CoverRoute::Api(format!("/cover/{title}")),
            (Err(error), None) => return Err(error),
        };
        // An album's rows all ask for ONE picture: one of them fetches it, the
        // others wait for what it got, its failure included.
        let asked = Instant::now();
        let only = self.cover_flight(url);
        let mut failed = only.lock().await;
        if let Some((at, error)) = failed.as_ref()
            && *at >= asked
        {
            return Err(error.clone());
        }
        let got = self.fetch_cover(url, size_px, route).await;
        *failed = got
            .as_ref()
            .err()
            .map(|error| (Instant::now(), error.clone()));
        got
    }

    /// The one flight of `url`, shared by whoever asks while it lasts.
    fn cover_flight(&self, url: &str) -> Arc<Flight> {
        let mut flights = self
            .cover_flights
            .lock()
            .unwrap_or_else(|err| err.into_inner());
        flights.retain(|_, flight| flight.strong_count() > 0);
        if let Some(flight) = flights.get(url).and_then(Weak::upgrade) {
            return flight;
        }
        let flight = Arc::<Flight>::default();
        flights.insert(url.to_owned(), Arc::downgrade(&flight));
        flight
    }

    async fn fetch_cover(
        &self,
        url: &str,
        size_px: u32,
        route: CoverRoute,
    ) -> Result<String, CoreError> {
        // Never closed, so never refused; held until the bytes are on the disk.
        let _turn = self.cover_turns.acquire().await.ok();
        // The same sleeve may have landed while this one waited.
        if let Some(path) = self.cache().covers().get(url) {
            return Ok(path.display().to_string());
        }
        let bytes = match route {
            CoverRoute::Api(path) => {
                // Our own server: the session cookie goes with it, on the lane
                // the visible item asked for.
                let api = self.api()?;
                api.bytes(Lane::User, &path).await?
            }
            CoverRoute::External => self.fetch_beside(url, COVER_STALL).await?,
        };
        self.meter().record(TAG_COVER, bytes.len() as u64, 0);

        let path = self.cache().covers().put(url, &bytes)?;
        self.evict_covers()?;
        tracing::debug!(
            size_px,
            bytes = bytes.len(),
            path = %path.display(),
            "cover stored"
        );
        Ok(path.display().to_string())
    }

    /// The server names its own sleeves by a ROOT-RELATIVE path
    /// (`/api/cover/<album>`, the SPA's convention, in every payload a screen
    /// draws). It is the configured origin's by definition, so it is made
    /// absolute against that origin — which also keys the disk cache per
    /// server. Measured on v1.6.6 against perf_api: every home card handed
    /// `/api/cover/…` here, the allow-list refused it as "not an origin",
    /// and no cover was ever requested. `//host/…` is protocol-relative,
    /// another host, and stays refused below.
    fn absolute_cover(&self, url: &str) -> Result<String, CoreError> {
        if url.starts_with('/') && !url.starts_with("//") {
            let origin = self.origin().ok_or_else(refused)?;
            return Ok(format!("{}{url}", origin.as_str()));
        }
        Ok(url.to_owned())
    }

    /// A download's own copy of its sleeve (`offline.js#cacheCover`), pinned: no
    /// LRU and no short disk takes it. The very address the row draws, so what a
    /// screen already fetched costs 0 requests; else one, on `Lane::Bulk` — a
    /// download is nobody's picture on screen.
    pub(crate) async fn keep_cover(&self, api: &Api, url: &str) -> Result<(), CoreError> {
        let url = self.absolute_cover(url.trim())?;
        let covers = self.cache().covers();
        if covers.file(&url).is_some() {
            return Ok(covers.pin(&url)?);
        }
        let bytes = match self.cover_route(&url)? {
            CoverRoute::Api(path) => api.bytes(Lane::Bulk, &path).await?,
            CoverRoute::External => api.bytes_url(Lane::Bulk, &url).await?,
        };
        if bytes.is_empty() {
            return Err(CoreError::Internal {
                detail: "pochette vide".to_owned(),
            });
        }
        self.meter().record(TAG_COVER, bytes.len() as u64, 0);
        covers.put_pinned(&url, &bytes)?;
        Ok(())
    }

    /// No download uses this sleeve any more: the LRU's again.
    pub(crate) fn release_cover(&self, url: &str) -> Result<(), CoreError> {
        let url = self.absolute_cover(url.trim())?;
        Ok(self.cache().covers().unpin(&url)?)
    }

    /// Where a cover URL may be asked for, or the French cause why not.
    fn cover_route(&self, url: &str) -> Result<CoverRoute, CoreError> {
        let parsed = Url::parse(url).ok_or_else(refused)?;
        if parsed.userinfo {
            return Err(refused());
        }
        if let Some(origin) = self.origin()
            && parsed.origin() == origin
        {
            // Our server: `/api/cover/<id>` is the only cover route, and the
            // client adds `/api` back itself.
            let Some(rest) = parsed.path.strip_prefix("/api") else {
                return Err(refused());
            };
            if !rest.starts_with('/') {
                return Err(refused());
            }
            return Ok(CoverRoute::Api(format!("{rest}{}", query_suffix(&parsed))));
        }
        // The provider's CDN, over HTTPS only, and never an IP literal.
        if parsed.scheme == "https"
            && parsed.host_is_or_under(DZCDN)
            && !parsed.origin().host_is_ip_literal()
        {
            return Ok(CoverRoute::External);
        }
        Err(refused())
    }

    /// The provider's sleeve, or the server's copy of it when the provider fails
    /// (after `nz-api`'s own tries) or has not answered within `stall`.
    async fn fetch_beside(&self, url: &str, stall: Duration) -> Result<Vec<u8>, CoreError> {
        let title = title_of(url);
        let theirs = self.fetch_external(url);
        let Some(title) = title else {
            return theirs.await;
        };
        let mut theirs = std::pin::pin!(theirs);
        let failed = match tokio::time::timeout(stall, &mut theirs).await {
            Ok(Ok(bytes)) => return Ok(bytes),
            Ok(Err(error)) => Some(error),
            Err(_) => None,
        };
        let api = self.api()?;
        let path = format!("/cover/{title}");
        let mut ours = std::pin::pin!(api.bytes(Lane::User, &path));
        if let Some(error) = failed {
            return ours.await.map_err(|_| error);
        }
        tokio::select! {
            theirs = &mut theirs => match theirs {
                Ok(bytes) => Ok(bytes),
                Err(error) => ours.await.map_err(|_| error),
            },
            answer = &mut ours => match answer {
                Ok(bytes) => Ok(bytes),
                Err(_) => theirs.await,
            },
        }
    }

    /// One cover from a third-party HTTPS host: no cookie (a session never
    /// leaves the server it belongs to), in memory.
    ///
    /// `Api::bytes_url` is the entry point made for these sleeves: the
    /// cookieless external client, HTTPS only, no URL credentials, the lane
    /// gate and the `User` lane's tries. The body never touches the disk before
    /// `covers().put`, so a cover scrolled away (its future dropped mid-body)
    /// leaves nothing behind. The old path went through a `fetch-*` temporary
    /// whose `.part` stayed in the cover directory on every cancel, uncounted
    /// by the cap and never swept.
    async fn fetch_external(&self, url: &str) -> Result<Vec<u8>, CoreError> {
        let api = self.api()?;
        let bytes = api.bytes_url(Lane::User, url).await?;
        if bytes.is_empty() {
            return Err(CoreError::Internal {
                detail: "pochette vide".to_owned(),
            });
        }
        Ok(bytes)
    }

    /// Keeps the cover directory inside its cap. Called after a store, so the
    /// list a person scrolls never pushes the disk past 300 MB.
    fn evict_covers(&self) -> Result<(), CoreError> {
        let removed = self.cache().covers().evict_to(COVER_CAP_BYTES)?;
        if removed > 0 {
            tracing::debug!(removed, "covers evicted");
        }
        Ok(())
    }
}

fn refused() -> CoreError {
    CoreError::Invalid {
        detail: "Adresse de pochette refusée".to_owned(),
    }
}

/// `?query` as it came, or an empty string.
fn query_suffix(url: &Url) -> String {
    match &url.query {
        Some(query) => format!("?{query}"),
        None => String::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::testing::{Bench, TempDir};

    /// The allow-list, byte for byte: our origin, `*.dzcdn.net` over HTTPS, and
    /// nothing else — including a private address that would probe the LAN.
    #[tokio::test]
    async fn the_allow_list_refuses_everything_else() {
        // A real logout stops the process's one LAN node: not another test's.
        let _one = crate::lan::tests::only_one();
        let bench = Bench::start(false);
        let dir = TempDir::new("covers-allow");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("a server");
        // A LAN install is a valid origin too (HTTP to the configured host).
        core.set_server("http://192.168.1.10:5000")
            .await
            .expect_err("no server there, but the origin is stored");

        // Ours, with the session: an API path without its `/api`.
        assert_eq!(
            core.cover_route("http://192.168.1.10:5000/api/cover/42?size=big"),
            Ok(CoverRoute::Api("/cover/42?size=big".to_owned()))
        );

        // The CDN, no cookie, HTTPS only.
        assert_eq!(
            core.cover_route("https://e-cdns-images.dzcdn.net/images/cover/ab/264x264.jpg"),
            Ok(CoverRoute::External)
        );
        assert!(
            core.cover_route("http://e-cdns-images.dzcdn.net/x.jpg")
                .is_err(),
            "cleartext never leaves for a CDN"
        );

        // Everything hostile, refused before a socket exists.
        for bad in [
            "http://10.0.0.1/x.jpg",
            "https://evil.example/x.jpg",
            "https://dzcdn.net.evil.example/x.jpg",
            "https://evil-dzcdn.net/x.jpg",
            "file:///etc/passwd",
            "/api/cover/1",
            "https://user:pw@e-cdns-images.dzcdn.net/x.jpg",
            "",
        ] {
            let error = core.cover_route(bad).expect_err(bad);
            assert!(matches!(error, CoreError::Invalid { .. }), "{bad}");
        }
    }

    /// A refused cover opens NO socket and records NO request: the acceptance's
    /// "0 sockets" for the cover path.
    #[tokio::test]
    async fn a_refused_cover_costs_nothing_at_all() {
        let bench = Bench::start(false);
        let dir = TempDir::new("covers-refused");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("server");
        let before = core.stats().iter().map(|row| row.requests).sum::<u64>();
        let error = core
            .cover_path("http://10.0.0.1/x.jpg", 128)
            .await
            .expect_err("refused");
        assert!(matches!(error, CoreError::Invalid { .. }), "{error:?}");
        assert!(
            core.stats().iter().all(|row| row.tag != TAG_COVER),
            "a refused cover records no request"
        );
        assert_eq!(
            core.stats().iter().map(|row| row.requests).sum::<u64>(),
            before,
            "nothing at all was counted"
        );
    }

    /// A cover is fetched once, then read from the disk with ZERO requests —
    /// what a scrolling list costs, counted.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_cover_is_fetched_once_then_read_from_disk() {
        let bench = Bench::start(true);
        let dir = TempDir::new("covers-cache");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("server");
        core.login("bench", "Bench1").await.expect("login");

        let (url, sent_bytes) = bench.cover().await;
        let first = core.cover_path(&url, 128).await.expect("a cover");
        let bytes = std::fs::read(&first).expect("the file exists");
        assert_eq!(
            bytes.len(),
            sent_bytes,
            "the stored file is exactly what the server sent"
        );
        let cover = core
            .stats()
            .into_iter()
            .find(|stats| stats.tag == TAG_COVER)
            .expect("a cover row");
        assert_eq!(cover.requests, 1);
        assert_eq!(cover.bytes_in, sent_bytes as u64);

        // A second ask, same URL: the same path, no new request.
        let second = core.cover_path(&url, 128).await.expect("the same cover");
        assert_eq!(first, second);
        let cover = core
            .stats()
            .into_iter()
            .find(|stats| stats.tag == TAG_COVER)
            .expect("a cover row");
        assert_eq!(cover.requests, 1, "a hit is not a request");

        // And it survives a restart of the core (the file and its row).
        let expected = again_path(&dir, &url);
        assert_eq!(expected, Some(second));
    }

    /// The path a SCREEN hands over is the server's own root-relative one
    /// (`/api/cover/<album>`): it is asked of the configured origin, with the
    /// session, exactly once — and a protocol-relative `//host/…` is another
    /// host and costs nothing. Before the fix the relative path was refused and
    /// the home drew grooves only.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_root_relative_cover_is_asked_of_the_configured_origin() {
        let bench = Bench::start(true);
        let dir = TempDir::new("covers-relative");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("server");
        core.login("bench", "Bench1").await.expect("login");

        let (absolute, sent_bytes) = bench.cover().await;
        let relative = &absolute[absolute.find("/api/").expect("an API cover")..];
        let path = core.cover_path(relative, 128).await.expect("a cover");
        assert_eq!(
            std::fs::read(&path).expect("the file").len(),
            sent_bytes,
            "the configured origin's bytes"
        );
        let requests = |core: &crate::core::Core| {
            core.stats()
                .into_iter()
                .find(|stats| stats.tag == TAG_COVER)
                .map_or(0, |row| row.requests)
        };
        assert_eq!(requests(&core), 1);

        let error = core
            .cover_path("//evil.example/api/cover/1", 128)
            .await
            .expect_err("protocol-relative is another host");
        assert!(matches!(error, CoreError::Invalid { .. }), "{error:?}");
        assert_eq!(requests(&core), 1, "a refused cover is not a request");
    }

    /// A cover scrolled away drops its future mid-body (Coil cancels the fetch,
    /// `bridge/Covers.kt`). Nothing of it may stay in the cover directory: the
    /// cap counts the INDEXED rows only, so a stray file there would never be
    /// counted or evicted. The host is a loopback stand-in for the CDN that
    /// sends the headers and the first kilobyte, then holds the body.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_cancelled_external_cover_leaves_no_file_behind() {
        use std::io::{Read, Write};
        let bench = Bench::start(false);
        let dir = TempDir::new("covers-cancel");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("server");

        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("a port");
        let url = format!(
            "http://{}/images/cover/ab/264x264.jpg",
            listener.local_addr().expect("addr")
        );
        let (started_tx, started_rx) = std::sync::mpsc::channel::<()>();
        let (stop_tx, stop_rx) = std::sync::mpsc::channel::<()>();
        let host = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().expect("the cover request");
            let mut request = [0u8; 2048];
            let _ = stream.read(&mut request);
            let _ = stream.write_all(
                b"HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: 200000\r\n\r\n",
            );
            let _ = stream.write_all(&[0xFF; 1024]);
            let _ = stream.flush();
            let _ = started_tx.send(());
            // Hold the body until the test is done: the client is mid-transfer.
            let _ = stop_rx.recv();
        });

        // An upper bound on an EVENT, not a measured time: it only keeps a
        // broken fetch from parking the runtime's blocking pool forever.
        let started = tokio::task::spawn_blocking(move || {
            started_rx
                .recv_timeout(std::time::Duration::from_secs(30))
                .is_ok()
        });
        let in_flight = tokio::select! {
            outcome = core.fetch_external(&url) => {
                panic!("the fetch must still be in flight when its body starts: {outcome:?}")
            }
            started = started => started.expect("the host thread"),
        };
        assert!(in_flight, "the stand-in host sent the first kilobyte");
        // The `select!` above dropped the fetch future: that is the cancel.
        let _ = stop_tx.send(());
        host.join().expect("the host");

        let strays: Vec<String> = std::fs::read_dir(core.cache().covers_dir())
            .map(|entries| {
                entries
                    .flatten()
                    .map(|entry| entry.file_name().to_string_lossy().into_owned())
                    .collect()
            })
            .unwrap_or_default();
        assert!(strays.is_empty(), "a cancelled cover left {strays:?}");
    }

    /// The provider's CDN hangs or refuses: the server's copy of the same title's
    /// art is shown (`Cover.svelte`'s watchdog and `fallbackId`), against the
    /// REAL server. Before, the row kept its groove.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_sleeve_the_provider_does_not_give_comes_from_the_server() {
        let bench = Bench::start(true);
        let dir = TempDir::new("covers-beside");
        let core = dir.core("test");
        core.set_server(&bench.base()).await.expect("server");
        core.login("bench", "Bench1").await.expect("login");
        let (absolute, sent_bytes) = bench.cover().await;
        let title = absolute.rsplit('/').next().expect("an id").to_owned();

        // One host that accepts and never answers, one that is not there.
        let silent = std::net::TcpListener::bind("127.0.0.1:0").expect("a port");
        let gone = std::net::TcpListener::bind("127.0.0.1:0").expect("a port");
        let addresses = [&silent, &gone]
            .map(|host| format!("http://{}/264x264.jpg", host.local_addr().expect("addr")));
        drop(gone);
        for url in &addresses {
            TITLE_OF
                .lock()
                .expect("the titles")
                .insert(url.clone(), title.clone());
            let bytes = core
                .fetch_beside(url, Duration::from_millis(200))
                .await
                .expect("the server's copy");
            assert_eq!(bytes.len(), sent_bytes, "{url}");
        }
        drop(silent);
    }

    /// A grid of sleeves never takes the whole `User` lane: with twelve asked and
    /// not one answered, the title the person taps is still answered at once.
    /// Before, the six slots all held a picture and the tap waited for one.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_grid_of_sleeves_leaves_room_for_the_tapped_title() {
        use std::io::{Read, Write};
        use std::sync::Arc;
        use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
        use std::time::Duration;
        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("a port");
        let base = format!("http://{}", listener.local_addr().expect("addr"));
        let (holding, open) = (
            Arc::new(AtomicUsize::new(0)),
            Arc::new(AtomicBool::new(false)),
        );
        let (held, release) = (Arc::clone(&holding), Arc::clone(&open));
        std::thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let (held, release) = (Arc::clone(&held), Arc::clone(&release));
                std::thread::spawn(move || {
                    let mut stream = stream;
                    let mut request = [0u8; 4096];
                    let read = stream.read(&mut request).unwrap_or(0);
                    if request[..read].starts_with(b"GET /api/cover/") {
                        held.fetch_add(1, Ordering::SeqCst);
                        while !release.load(Ordering::SeqCst) {
                            std::thread::sleep(Duration::from_millis(5));
                        }
                    }
                    let _ = stream.write_all(
                        b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: 17\r\n\r\n{\"version\":\"9.9\"}",
                    );
                });
            }
        });
        let dir = TempDir::new("covers-grid");
        let core = Arc::new(dir.core("test"));
        core.set_server(&base).await.expect("server");

        let grid: Vec<_> = (0..12)
            .map(|n| {
                let core = Arc::clone(&core);
                tokio::spawn(async move { core.cover_path(&format!("/api/cover/{n}"), 128).await })
            })
            .collect();
        // An event, bounded: the first pictures are on the link.
        for _ in 0..2_000 {
            if holding.load(Ordering::SeqCst) >= COVERS_IN_FLIGHT {
                break;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        let api = core.api().expect("a client");
        let tapped = tokio::time::timeout(
            Duration::from_secs(5),
            api.bytes(Lane::User, "/album/tapped"),
        )
        .await;
        let on_the_link = holding.load(Ordering::SeqCst);
        open.store(true, Ordering::SeqCst);
        tapped
            .expect("the tap waited behind the pictures")
            .expect("an answer");
        assert_eq!(on_the_link, COVERS_IN_FLIGHT);
        for cover in grid {
            cover.await.expect("the task").expect("every sleeve lands");
        }
    }

    /// A new album whose titles name no picture (`cover: null`), or one the phone
    /// refuses: the server's copy of the title is what is drawn. Twelve rows asking
    /// for one picture together cost one request. Before: no picture at all.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_title_without_a_picture_gets_the_servers_one_once() {
        let bench = Bench::start(true);
        let dir = TempDir::new("covers-none");
        let core = Arc::new(dir.core("test"));
        core.set_server(&bench.base()).await.expect("server");
        core.login("bench", "Bench1").await.expect("login");
        let (absolute, sent_bytes) = bench.cover().await;
        let title = absolute.rsplit('/').next().expect("an id").to_owned();
        let row = |cover: Option<&str>| -> nz_model::Track {
            serde_json::from_value(serde_json::json!({
                "id": title, "deezer_id": "", "title": "T", "artist": {"name": "A"},
                "album": {"title": "B", "cover": cover},
            }))
            .expect("a title")
        };
        let none = sleeve(&row(None)).expect("a sleeve without an address");
        let asks: Vec<_> = (0..12)
            .map(|_| {
                let (core, none) = (Arc::clone(&core), none.clone());
                tokio::spawn(async move { core.cover_path(&none, 128).await })
            })
            .collect();
        for ask in asks {
            let path = ask.await.expect("the task").expect("a picture");
            assert_eq!(std::fs::read(path).expect("the file").len(), sent_bytes);
        }
        let requests = core
            .stats()
            .into_iter()
            .find(|stats| stats.tag == TAG_COVER)
            .map_or(0, |stats| stats.requests);
        assert_eq!(requests, 1, "one picture, one request");

        let refused = "https://api.deezer.com/album/1154760871/image";
        let url = sleeve(&row(Some(refused))).expect("an address");
        assert_eq!(url, refused);
        let path = core.cover_path(&url, 128).await.expect("the server's copy");
        assert_eq!(std::fs::read(path).expect("the file").len(), sent_bytes);
    }

    fn again_path(dir: &TempDir, url: &str) -> Option<String> {
        let again = dir.core("test");
        again
            .cache()
            .covers()
            .get(url)
            .map(|path| path.display().to_string())
    }
}
