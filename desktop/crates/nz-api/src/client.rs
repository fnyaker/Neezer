//! The one HTTP client: `Api`.
//!
//! Everything the app asks the server goes through [`Api`]: the lanes of rule 1
//! ([`crate::lanes`]), the retry and cache rules of the SPA's `lib/api.js#req`
//! ([`Api::get`], [`Api::send`]), the stream contract of
//! `docs/agents/desktop.md` (*Streams*) ([`Api::stream`], [`Api::ready`]), and
//! the session cookie ([`crate::session`]).
//!
//! Three invariants this file exists to keep:
//!
//! - **Nothing bypasses the gates.** Every call takes a [`Lane`] and holds its
//!   slot for exactly as long as the request is in flight.
//! - **A GET retries, a POST never does.** Replaying a mutation could double it;
//!   the optimistic UI rolls back and offers "Réessayer" instead.
//! - **`X-NS-Error` is final.** The server already retried the provider; asking
//!   again only buys the same instant refusal three more times.
//!
//! The client sends neither `Origin` nor `Sec-Fetch-Site`: the server's
//! `same_origin_guard` lets a request without both through, and those headers
//! exist to stop BROWSERS on other origins. Never forge them.
//!
//! Four rules the PHONE needs and the desktop gets for free (`Net.kt`,
//! `Ssl.kt`; SC3):
//!
//! - **A redirect is followed by hand** ([`Api::attempt`]), never by reqwest:
//!   each hop is checked before a socket opens, so a server (or anything in the
//!   path) cannot send the session somewhere else or downgrade it to plaintext.
//!   Cleartext is allowed to the configured origin and to nobody else.
//! - **The session cookie goes to the configured origin only** ([`OriginJar`]),
//!   before a redirect and after one. The jar itself is still origin-keyed;
//!   this is the second lock on the same door.
//! - **A pinned leaf may pass where the platform's store does not**
//!   ([`crate::cert`]): one extra certificate, per origin, and the desktop —
//!   which never pins one — is built exactly as it was.
//! - **Every request is counted per screen tag** ([`Api::with_tag`],
//!   [`Api::stats`]), because rule 3 asks a screen's cost in requests and bytes,
//!   counted, never timed.

use std::collections::HashSet;
use std::io::Write as _;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;

use reqwest::Method;
use reqwest::cookie::CookieStore;
use reqwest::header::{HeaderMap, RETRY_AFTER};
use serde::Serialize;
use serde::de::DeserializeOwned;
use tokio::sync::watch;

use crate::cache_trait::{NoCache, ResponseCache, is_cacheable};
use crate::cert::{PinState, pinned_client_config};
use crate::error::{ApiError, MAX_GET_ATTEMPTS, backoff};
use crate::lanes::{Gates, Lane, bulk_cap_from_stream};
use crate::session::SessionJar;
use crate::stats::{Stats, TAG_NONE, TagStats};

pub use nz_model::{Quality, StreamReady, TrackId};

/// How long a download may go without a byte before its link is called dead
/// (`Streams`: the stream's own 15 s watchdog, reused for every other file).
pub const STALL_TIMEOUT: Duration = Duration::from_secs(15);

/// What a `HEAD` answered ([`Api::head`]).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HeadAnswer {
    pub status: u16,
    /// `Retry-After`, in seconds, when the server sent one (a `429`).
    pub retry_after: Option<u32>,
}

/// One file the API served, written where the caller asked.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DownloadReport {
    pub path: PathBuf,
    pub bytes: u64,
    pub content_type: Option<String>,
}

/// Where a download speaks: the client, and whether the endpoint is this
/// server's own route (`true`, which is what `X-NS-Background` and the session
/// classification apply to) or a pinned third-party host (`false`).
struct Target<'a> {
    http: &'a reqwest::Client,
    api: bool,
    /// Whether a background lane says so to the server (`X-NS-Background`).
    /// `false` for a file the person asked for ([`Api::download_asked_to`]):
    /// it still waits behind what plays on the device, but takes no
    /// background slot on the server.
    announce: bool,
}

/// The `<destination>.part` of a download in flight. Dropping it removes the
/// file, so a future dropped between two chunks leaves nothing behind;
/// [`PartFile::keep`] is for the one path where the file has been renamed.
struct PartFile(Option<PathBuf>);

impl PartFile {
    fn keep(&mut self) {
        self.0 = None;
    }
}

impl Drop for PartFile {
    fn drop(&mut self) {
        if let Some(path) = self.0.take() {
            let _ = std::fs::remove_file(path);
        }
    }
}

/// An IO failure, said in the words a screen can print.
fn write_error(error: std::io::Error) -> ApiError {
    ApiError::Http {
        status: 0,
        message: format!("écriture impossible : {error}"),
        code: Some("io".to_owned()),
        retry_after: None,
    }
}

/// A refusal from a pinned third-party host, kept plain: its status, and at most
/// 200 characters of its body (`Api::download_url_to`). Nothing in it is read as
/// a neezer sentence: no `X-NS-Error`, no session, and a `404` here means "the
/// file moved", never "the route is missing".
fn external_error(status: u16, body: &str) -> ApiError {
    let text = body.trim();
    let message = if text.is_empty() {
        format!("HTTP {status}")
    } else {
        text.chars().take(200).collect::<String>()
    };
    ApiError::Http {
        status,
        message,
        code: None,
        retry_after: None,
    }
}

/// The client every pinned-host download uses ([`Api::download_url_to`]).
///
/// Two properties are structural, not cosmetic:
///
/// - **no `cookie_provider`**: there is no jar in this client, so no `Cookie`
///   and no `Authorization` header can be sent to a third party — before a
///   redirect or after one, on any hop;
/// - **`https_only`**: a plaintext request is refused, and so is a redirect that
///   would downgrade to plaintext. The explicit scheme check in
///   [`Api::download_url_to`] is the first refusal, this one is the second.
///
/// `https_only` is a parameter only so the tests can drive a loopback HTTP
/// server: no production caller passes `false` (there is exactly one call site,
/// with `true`).
fn pinned_client(https_only: bool) -> reqwest::Result<reqwest::Client> {
    reqwest::Client::builder()
        .user_agent(USER_AGENT)
        .connect_timeout(CONNECT_TIMEOUT)
        .redirect(reqwest::redirect::Policy::limited(10))
        .https_only(https_only)
        .build()
}

/// Whether `url` names THIS machine (`localhost`, `127.0.0.0/8`, `::1`).
///
/// The one place a plaintext sleeve is allowed ([`Api::bytes_url`]): a test's
/// stub or a local server on this computer. It cannot reach the LAN or the
/// internet, which is what the https rule exists to prevent.
fn is_loopback_url(url: &reqwest::Url) -> bool {
    url.host_str().is_some_and(|host| {
        host.eq_ignore_ascii_case("localhost")
            || host
                .trim_matches(['[', ']'])
                .parse::<std::net::IpAddr>()
                .is_ok_and(|ip| ip.is_loopback())
    })
}

/// The client of a LOOPBACK `http` sleeve (a test's stub, a server on this
/// machine): the same timeouts, no cookie jar, and a redirect policy that only
/// follows an `https` hop or another loopback one — a provider URL must never
/// become a way to read the LAN or the public internet in clear.
fn loopback_client() -> reqwest::Result<reqwest::Client> {
    reqwest::Client::builder()
        .user_agent(USER_AGENT)
        .connect_timeout(CONNECT_TIMEOUT)
        .redirect(reqwest::redirect::Policy::custom(|attempt| {
            if attempt.previous().len() >= MAX_REDIRECTS {
                return attempt.error("trop de redirections");
            }
            let url = attempt.url();
            if url.scheme() == "https" || (url.scheme() == "http" && is_loopback_url(url)) {
                attempt.follow()
            } else {
                attempt.stop()
            }
        }))
        .build()
}

/// How long a connection may take to establish: DNS, TCP and TLS together.
///
/// Four seconds cut every connection of a link that is merely bad: at a 1.2 s
/// round trip DNS + TCP + TLS is already 3.6 s, and one lost SYN adds 1 s then
/// 2 s (RFC 6298). A GET then restarted its handshake four times without ever
/// finishing one, and a mutation, sent once, failed where the browser's
/// succeeded. Ten seconds is OkHttp's default; the kernel re-sends the SYN at
/// 1, 3 and 7 s inside it. A connection that stays silent this long is a
/// deadline like the others: not asked again, so a dead link costs 10 s and not
/// four connections.
pub const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
/// How long the KERNEL lets a connection carry bytes nobody acknowledges
/// (`TCP_USER_TIMEOUT`, with keep-alive probes every [`KEEPALIVE`] while a
/// request waits for its answer). It is what bounds a mutation, which has no
/// deadline of its own: a tunnel ends a heart in 30 s with its cause, while an
/// import the server works on for ten minutes acknowledges every probe and is
/// waited for. A deadline on the request could not tell the two apart.
pub const DEAD_LINK: Duration = Duration::from_secs(30);
/// The keep-alive probe's delay and interval (see [`DEAD_LINK`]).
const KEEPALIVE: Duration = Duration::from_secs(15);
/// How long a provider's CDN sleeve may take (`Api::bytes_url`), headers and
/// body included: an image from a host nobody here administers.
pub const ANSWER_TIMEOUT: Duration = Duration::from_secs(12);
/// How long a GET to the server may wait for its response HEADERS: the SPA's
/// `GET_DEADLINE_MS` (`webapp/src/lib/api.js`), the server's own budget for a
/// Deezer call plus a margin, so a cold page that is merely slow is not cut.
pub const GET_DEADLINE: Duration = Duration::from_secs(30);
/// How long the person waits for a GET whose answer this device already holds:
/// the copy is then served, and the request finishes behind it to refresh the
/// copy (the SPA's `GET_PATIENCE_MS`).
pub const GET_PATIENCE: Duration = Duration::from_secs(8);
/// The few GETs the server answers by doing the work inline (walking the whole
/// archive, asking YouTube): the SPA's `SLOW_GET_MS`.
pub const SLOW_GET_DEADLINE: Duration = Duration::from_secs(120);
/// The routes the SPA gives [`SLOW_GET_DEADLINE`] (`api.js`, `SLOW_GET`).
pub const SLOW_GETS: [&str; 6] = [
    "/search/source/",
    "/youtube/search",
    "/youtube/video",
    "/archive/cleanup/preview",
    "/storage",
    "/replace/candidates/",
];
/// How long a response BODY may stay silent. The SPA does not time a body (a
/// big library on a slow link is progress, not a failure), and neither does
/// this client: only a body that sends no byte at all for this long — a link
/// gone dead mid-answer, which a browser would also sit on — is given up.
pub const BODY_STALL: Duration = Duration::from_secs(30);

/// The deadline on a request's response headers, as the SPA sets it: a GET
/// [`GET_DEADLINE`] ([`SLOW_GET_DEADLINE`] on its slow routes), a mutation
/// none at all — an import, a sync or an upload may be long, and aborting one
/// does not undo it (`api.js`, *HOW LONG A REQUEST MAY STAY SILENT*).
fn header_deadline(method: &Method, path: &str) -> Option<Duration> {
    if method != Method::GET {
        return None;
    }
    let route = path.split('?').next().unwrap_or(path);
    if SLOW_GETS.iter().any(|slow| {
        route == slow.trim_end_matches('/') || (slow.ends_with('/') && route.starts_with(slow))
    }) {
        Some(SLOW_GET_DEADLINE)
    } else {
        Some(GET_DEADLINE)
    }
}

/// One attempt's failure, and whether asking again is pointless: a wait that
/// already cost a whole deadline (`api.js`: « asking three more times would be
/// two more minutes of the same silence »), or a portal's page.
struct Failed {
    err: ApiError,
    last_word: bool,
}

impl From<ApiError> for Failed {
    fn from(err: ApiError) -> Self {
        Failed {
            err,
            last_word: false,
        }
    }
}

/// Decodes one body into the value its caller waits for (`Api::get_into`).
type Read<'a> = dyn FnMut(&str) -> Result<(), serde_json::Error> + Send + 'a;

/// The server's own answer, read (`false`: it is not the offline copy).
fn read_answer(path: &str, body: &[u8], read: &mut Read<'_>) -> Result<bool, ApiError> {
    read(&String::from_utf8_lossy(body))
        .map(|()| false)
        .map_err(|err| ApiError::Decode(format!("{path}: {err}")))
}

/// What a request carries through its tries besides its own bytes. By default
/// it is sent once: a mutation, or a poll a screen repeats itself
/// (`Api::send` with a `GET`).
#[derive(Clone, Copy, Default)]
struct Asked<'a> {
    /// [`Lane::User`]'s tries: [`MAX_GET_ATTEMPTS`] for a read.
    tries: usize,
    /// The link's state when the FIRST attempt was decided: a GET started while
    /// already dead is not repeated into the void.
    was_online: bool,
    /// The conditional GET's `If-None-Match`.
    etag: Option<&'a str>,
    /// The account whose copy of this path would answer instead: with one on
    /// the device, a dead link is not asked again (`api.js` serves the copy at
    /// the first network failure).
    copy_of: Option<&'a str>,
}
/// The header the server reads to know a request is nobody's priority.
pub const BACKGROUND_HEADER: &str = "X-NS-Background";
/// Sent with [`BACKGROUND_HEADER`] by a download (`Api::stream_wanted`): nobody
/// waits for these bytes, but no play is coming to fetch them either, so a
/// source that is not archived yet (a YouTube title never played) is fetched
/// behind everything else instead of being refused « pas encore » for ever.
pub const DOWNLOAD_HEADER: &str = "X-NS-Download";
/// The header that makes a failure about the PROVIDER, not this server.
pub const NO_RETRY_HEADER: &str = "X-NS-Error";
/// The formats `nz-audio` reads beyond what any browser does. The server sends an
/// uploaded file as it is only to a client that says so, and Opus to the others
/// (`neezer/webui/readable.py`); an older server ignores it.
pub const READS_HEADER: &str = "x-ns-reads";
pub const READS: &str = "aiff, alac";
/// Where the server says an earlier stream actually began (`?start=`).
pub const START_HEADER: &str = "X-NS-Start";
/// How many redirect hops one request may take before it is refused. The same
/// ten reqwest's own policy used, and the reason it is hand-followed: a hop is
/// checked (`Api::hop`) and counted before a socket opens.
pub const MAX_REDIRECTS: usize = 10;

const USER_AGENT: &str = concat!("neezer-desktop/", env!("CARGO_PKG_VERSION"));

/// What one attempt answered: a body, or a `304` to a conditional GET.
///
/// A `304` is a SUCCESS, not a failure: the server said « nothing changed » and
/// sent no body, which is exactly the cheap answer a device asking again for the
/// LAN roster wants (`Api::get_conditional`, `docs/agents/lan-nodes.md` *Trust
/// chain*). Only a request that carried `If-None-Match` can receive one, so
/// every other caller maps it to the `Http 304` it always got.
enum Answer {
    /// The body, and the `ETag` it came with (the next GET's `If-None-Match`).
    Body(Vec<u8>, Option<String>),
    NotModified,
}

impl Answer {
    /// The body, for the callers that never send `If-None-Match`.
    fn into_body(self) -> Result<Vec<u8>, ApiError> {
        match self {
            Answer::Body(bytes, _) => Ok(bytes),
            // Unreachable by construction (the header is only set by
            // `Api::get_conditional` and `Api::get`, which both read a `304`
            // themselves), and a plain `Http` error rather than a panic if a
            // proxy ever answers a 304 to an unconditional GET.
            Answer::NotModified => Err(ApiError::Http {
                status: 304,
                message: "not modified".to_owned(),
                code: None,
                retry_after: None,
            }),
        }
    }
}

/// What an answer is read as. The retry policy and the failure classification
/// are identical for both — a sleeve the server cannot serve is refused the
/// same way a JSON route is — so only the `Accept` header differs.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Want {
    Json,
    Bytes,
}

impl Want {
    fn accept(self) -> &'static str {
        match self {
            // An archived sleeve keeps its own format (`jpg`, `png`, `webp`…),
            // so nothing is claimed about it.
            Want::Bytes => "image/*, */*",
            Want::Json => "application/json",
        }
    }
}

/// A value that also says whether it came off the disk. `from_cache: true`
/// paints at once; the caller may then revalidate (the SPA's `swr`).
#[derive(Debug, Clone, PartialEq)]
pub struct Fresh<T> {
    pub value: T,
    pub from_cache: bool,
}

/// An open audio stream. The body is read with [`StreamResponse::chunk`], which
/// is also where a Bulk download is paced (`Gates::throttle`).
pub struct StreamResponse {
    /// `200` (whole / generated as sent) or `206` (a byte range of a file).
    pub status: u16,
    pub content_type: Option<String>,
    /// Present for a finished file; absent for a body generated as it is sent.
    pub content_length: Option<u64>,
    /// `"none"` for a generated stream, `"bytes"` for a finished file.
    pub accept_ranges: Option<String>,
    pub content_range: Option<String>,
    /// Where the server actually began (`X-NS-Start`), in seconds, when the
    /// request carried `?start=`.
    pub start_s: Option<f64>,
    response: reqwest::Response,
    gates: Arc<Gates>,
    lane: Lane,
    /// The counters this body's bytes belong to, and the tag they count under:
    /// a streamed FLAC is the largest thing a screen ever costs, so it is
    /// counted where it arrives ([`StreamResponse::chunk`]).
    stats: Arc<Stats>,
    tag: String,
}

impl std::fmt::Debug for StreamResponse {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("StreamResponse")
            .field("status", &self.status)
            .field("content_type", &self.content_type)
            .field("content_length", &self.content_length)
            .field("accept_ranges", &self.accept_ranges)
            .field("start_s", &self.start_s)
            .field("lane", &self.lane)
            .finish()
    }
}

impl StreamResponse {
    /// A finished file: it answers byte ranges, so a seek lands anywhere.
    pub fn is_file(&self) -> bool {
        self.accept_ranges.as_deref() == Some("bytes")
    }

    /// Generated as it is sent: no length, no ranges (a first play).
    pub fn is_generated(&self) -> bool {
        self.accept_ranges.as_deref() == Some("none")
    }

    /// `true` when this answer is `206 Partial Content`.
    pub fn is_partial(&self) -> bool {
        self.status == 206
    }

    /// The next piece of the body, or `None` at its end.
    ///
    /// A Bulk stream is paced here: 25 % of the playing stream's throughput,
    /// never under 64 kB/s (`bulk_cap_from_stream`). The chunk is copied out of
    /// reqwest's buffer so this crate needs no `bytes` dependency — a memcpy of
    /// at most 64 kB per chunk, on the network thread, never in the audio
    /// callback.
    pub async fn chunk(&mut self) -> Result<Option<Vec<u8>>, ApiError> {
        // A link that went quiet without closing (a tunnel, a dead radio) left
        // the player's read waiting for ever: no error, no retry, a silent
        // freeze. A body that sends nothing for `STALL_TIMEOUT` is cut like any
        // other dead link, and the player reconnects.
        let next = tokio::time::timeout(STALL_TIMEOUT, self.response.chunk()).await;
        match next {
            Ok(Ok(Some(bytes))) => {
                let len = bytes.len() as u64;
                self.stats.bytes_in(&self.tag, len);
                if self.lane == Lane::Bulk {
                    self.gates.throttle(len).await;
                }
                Ok(Some(bytes.to_vec()))
            }
            Ok(Ok(None)) => Ok(None),
            // A body that stops mid-way is a dead link, not a verdict about the
            // track: the player reconnects (byte range, or `?start=`).
            Ok(Err(_)) | Err(_) => Err(ApiError::Offline),
        }
    }
}

/// The HTTP client of the app.
///
/// Cheap to CLONE, and every clone shares one state: the session jar, the lane
/// gates, the counters and the pin. That is what lets a screen say
/// `api.with_tag("home")` and get a client whose requests are counted as the
/// home screen's without a second connection pool, a second cookie or a second
/// offline copy.
#[derive(Clone)]
pub struct Api {
    base: String,
    base_url: reqwest::Url,
    http: reqwest::Client,
    /// The client of [`Api::download_url_to`]: no cookie jar (a session must not
    /// leave this server), redirects followed (a pinned host answers `302` to its
    /// CDN), same `User-Agent`.
    external: reqwest::Client,
    /// The same for a LOOPBACK `http` sleeve ([`Api::bytes_url`]): no cookie
    /// jar, no `https_only`, and a redirect policy that never leaves `https`
    /// except for this machine.
    external_plain: reqwest::Client,
    jar: Arc<SessionJar>,
    gates: Arc<Gates>,
    cache: Arc<dyn ResponseCache>,
    /// The last `ETag` and body of each JSON GET, so the next one revalidates
    /// like the browser does (`crate::validators`).
    validators: Arc<crate::validators::Validators>,
    /// The paths a background refresh is already asking (`Api::refresh`).
    refreshing: Arc<Mutex<HashSet<String>>>,
    owner: Arc<RwLock<Option<String>>>,
    online: watch::Sender<bool>,
    caching: Arc<AtomicBool>,
    jitter: Arc<AtomicU64>,
    jitter_seed: u64,
    /// What this clone counts under: a screen's tag, [`TAG_NONE`] when the
    /// client was never tagged (`crate::stats`).
    tag: String,
    stats: Arc<Stats>,
    /// The trust-on-first-use pin, when this client installed one
    /// ([`ApiBuilder::pinned_leaf_sha256`]). `None` on the desktop: no pin, no
    /// custom TLS verifier, exactly the client it always built.
    pin: Option<Arc<PinState>>,
}

impl std::fmt::Debug for Api {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // Never the cookie jar's contents, never a token.
        f.debug_struct("Api")
            .field("base", &self.base)
            .field("owner", &self.owner())
            .field("online", &self.is_online())
            .field("tag", &self.tag)
            .field("pinned", &self.pin.is_some())
            .finish()
    }
}

/// The session jar, scoped to the ONE origin it belongs to.
///
/// [`SessionJar`] already keys its cookies by origin, so a redirect to another
/// host would find nothing to send. This wrapper says it structurally, at the
/// client's own boundary (`Net.kt`'s rule): a request to any other origin
/// carries no cookie, and a `Set-Cookie` from any other origin is dropped
/// instead of being written to the person's session file.
struct OriginJar {
    jar: Arc<SessionJar>,
    origin: reqwest::Url,
}

impl CookieStore for OriginJar {
    fn set_cookies(
        &self,
        cookie_headers: &mut dyn Iterator<Item = &reqwest::header::HeaderValue>,
        url: &reqwest::Url,
    ) {
        if url.origin() == self.origin.origin() {
            self.jar.set_cookies(cookie_headers, url);
        }
        // Off-origin `Set-Cookie` headers are dropped: the person's session file
        // is the configured server's, and a redirect target has no business
        // writing into it.
    }

    fn cookies(&self, url: &reqwest::Url) -> Option<reqwest::header::HeaderValue> {
        if url.origin() == self.origin.origin() {
            self.jar.cookies(url)
        } else {
            None
        }
    }
}

/// Builds an [`Api`]: the app adds the cache (`nz-cache`), the session file and
/// the base URL; a test may add an in-memory cache.
pub struct ApiBuilder {
    base: String,
    cache: Option<Arc<dyn ResponseCache>>,
    session: Option<Arc<SessionJar>>,
    pin: Option<Option<[u8; 32]>>,
}

impl Api {
    /// A client for `base` (the server's root: `http://host:port`), with an
    /// in-memory session and no offline cache.
    pub fn new(base: impl Into<String>) -> Result<Self, ApiError> {
        ApiBuilder::new(base).build()
    }

    /// A client with everything the app gives it.
    pub fn builder(base: impl Into<String>) -> ApiBuilder {
        ApiBuilder::new(base)
    }

    /// The server root this client speaks to, without a trailing slash.
    pub fn base_url(&self) -> &str {
        &self.base
    }

    /// A clone of this client that counts under `tag` — a screen's name
    /// (`home`, `search`, `player`), which is what [`Api::stats`] answers per
    /// screen (rule 3). Everything else is shared: the same pool, the same
    /// session, the same lanes, the same pin.
    ///
    /// Cheap by design: a `String` and an `Arc` per screen, and nothing is
    /// allocated per request because the tag lives on the clone.
    pub fn with_tag(&self, tag: impl Into<String>) -> Self {
        let mut clone = self.clone();
        clone.tag = tag.into();
        clone
    }

    /// What this client's requests are counted under ([`TAG_NONE`] when it was
    /// never tagged).
    pub fn tag(&self) -> &str {
        &self.tag
    }

    /// Requests and bytes per screen tag, cumulated since the client was built
    /// (rule 3: counted, not timed). Sorted by tag; empty until a request
    /// leaves.
    pub fn stats(&self) -> Vec<TagStats> {
        self.stats.snapshot()
    }

    /// Forget every counted total: what a bench needs between two measures, so
    /// the second one is not the sum of both.
    pub fn clear_stats(&self) {
        self.stats.clear();
    }

    /// The pinned leaf's SHA-256, colon-separated hex, when this client was told
    /// to pin one ([`ApiBuilder::pinned_leaf_sha256`]).
    pub fn pinned_fingerprint(&self) -> Option<String> {
        self.pin
            .as_ref()
            .and_then(|pin| pin.pin())
            .map(|leaf| crate::cert::hex_fingerprint(&leaf))
    }

    /// The account whose cached answers this client reads and writes: the
    /// `user.id` of `/api/me`. Two accounts never see each other's copy.
    pub fn owner(&self) -> Option<String> {
        self.owner
            .read()
            .unwrap_or_else(|err| err.into_inner())
            .clone()
    }

    /// Set (or forget, with `None`) the account the cache is keyed by. Called
    /// on login, on `/api/me`, and on logout.
    pub fn set_owner(&self, owner: Option<String>) {
        *self.owner.write().unwrap_or_else(|err| err.into_inner()) = owner;
    }

    pub fn is_online(&self) -> bool {
        *self.online.borrow()
    }

    /// Announce reachability: every answer at all proves the server is there,
    /// and a connection failure proves it is not. The app's network indicator
    /// follows this receiver and probes when it says offline.
    pub fn online(&self) -> watch::Receiver<bool> {
        self.online.subscribe()
    }

    /// The app's own verdict (a probe, or the person reconnecting), which also
    /// flips what the cache paths do (`lib/net.js#reportOnline`).
    pub fn set_online(&self, online: bool) {
        self.online.send_if_modified(|was| {
            if *was == online {
                false
            } else {
                *was = online;
                true
            }
        });
    }

    /// Cap a Bulk download at `bytes_per_s` (`None`: no cap). The app derives
    /// it from the playing stream's measured throughput with
    /// [`bulk_cap_from_stream`]; nothing else should call this with a number it
    /// invented.
    pub fn set_bulk_cap(&self, bytes_per_s: Option<u64>) {
        self.gates.set_bulk_cap(bytes_per_s);
    }

    /// The same, from a measured stream throughput
    /// (25 %, never under 64 kB/s). `None` removes the cap.
    pub fn set_bulk_cap_from_stream(&self, stream_bytes_per_s: Option<u64>) {
        self.gates
            .set_bulk_cap(bulk_cap_from_stream(stream_bytes_per_s));
    }

    /// The gates of rule 1, shared with whoever else spends this device's link.
    ///
    /// `nz-lan` takes them for a `Bulk` transfer between two devices
    /// (`docs/agents/lan-nodes.md`, *Rule 1 on the LAN*): a playlist pulled from
    /// a peer waits behind the tapped track exactly like a download from the
    /// server does, and the two never both hold the one Bulk slot. ONE
    /// mechanism, so a second throttle cannot pace the same link differently.
    pub fn gates(&self) -> Arc<Gates> {
        Arc::clone(&self.gates)
    }

    /// `false` while a remote-control loan drives somebody else's library: what
    /// this device reads then must not enter its own offline copy
    /// (`lib/apicache.js`, the `REMOTE` guard).
    pub fn set_caching(&self, enabled: bool) {
        self.caching.store(enabled, Ordering::Relaxed);
    }

    /// `true` when a session cookie is held for this server: the login screen
    /// asks for a password only when there is none.
    pub fn has_session(&self) -> bool {
        !self.jar.is_empty(&self.base_url)
    }

    /// Forget the stored session cookie (logout, or a plain `401`): the jar is
    /// emptied on disk too, and the cache stops being keyed to anybody.
    pub(crate) fn forget_session(&self) {
        self.jar.clear(&self.base_url);
        self.validators.clear();
        self.set_owner(None);
    }

    /// This client's session is over for good: its jar keeps no late cookie
    /// ([`SessionJar::retire`]) and a GET still on its way answers
    /// `Unauthorized`, or the caller would file one person's answer under the
    /// next one's name. The next session gets another client.
    pub fn retire_session(&self) {
        self.jar.retire(&self.base_url);
        self.validators.clear();
        self.set_owner(None);
    }

    /// Forget one cached path (an optimistic mutation just invalidated it).
    ///
    /// Its validator stays, as the browser's HTTP cache keeps an ETag when the
    /// SPA drops its own copy: the next GET still says `If-None-Match`, and the
    /// server answers `200` with the new body since the mutation changed it.
    pub fn forget(&self, path: &str) {
        if let Some(owner) = self.cache_owner(path) {
            self.cache.delete(&owner, path);
        }
    }

    /// Whose validators a GET reads: the account, or `""` before a sign-in
    /// (`/version`, `/setup`), which a sign-in never mixes with an account's.
    fn validator_owner(&self) -> String {
        self.owner().unwrap_or_default()
    }

    fn cache_owner(&self, path: &str) -> Option<String> {
        if !self.caching.load(Ordering::Relaxed) || !is_cacheable(path) {
            return None;
        }
        self.owner()
    }

    /// Whether this device holds a copy of `path` that `read` still decodes.
    fn read_copy(&self, owner: &str, path: &str, read: &mut Read<'_>) -> bool {
        let Some(body) = self.cache.get(owner, path) else {
            return false;
        };
        match read(&body) {
            Ok(()) => true,
            Err(err) => {
                // Rule 7: an older copy of a payload this build reads
                // differently is dropped, not served, and never panics.
                tracing::debug!(path = %loggable(path), error = %err, "a cached answer no longer decodes; dropped");
                self.cache.delete(owner, path);
                false
            }
        }
    }

    /// The absolute URL of one API path (`/me` → `http://host:port/api/me`).
    pub fn url(&self, path: &str) -> String {
        format!("{}/api{}", self.base, path)
    }

    fn jitter(&self) -> u64 {
        // A tiny xorshift over a counter and a per-client seed: the backoff's
        // 0–250 ms of jitter needs no cryptographic source and no new
        // dependency (every pin lives in the workspace).
        let counter = self
            .jitter
            .fetch_add(0x9E37_79B9_7F4A_7C15, Ordering::Relaxed);
        let mut x = counter ^ self.jitter_seed;
        x ^= x >> 33;
        x = x.wrapping_mul(0xff51_afd7_ed55_8ccd);
        x ^= x >> 33;
        x % 251
    }

    fn note_reachable(&self) {
        self.set_online(true);
    }

    fn note_unreachable(&self) {
        self.set_online(false);
    }

    /// A typed GET. Content worth keeping ([`is_cacheable`]) follows the SPA's
    /// `req()`, so a person never waits for what this device already holds
    /// (rule 3):
    ///
    /// - link known dead: the copy at once, and one request behind it, which is
    ///   what finds out that the server is back;
    /// - link that dies on the request: the copy at the first failure;
    /// - link that stays silent: the copy after [`GET_PATIENCE`], while the
    ///   request finishes and refreshes it;
    /// - server restarting (502–504 after every try): the copy (RFC 5861,
    ///   `stale-if-error`).
    pub async fn get<T: DeserializeOwned + Send>(
        &self,
        lane: Lane,
        path: &str,
    ) -> Result<Fresh<T>, ApiError> {
        let mut value = None;
        let from_cache = self
            .get_into(lane, path, &mut |body| {
                value = Some(nz_model::decode::from_str::<T>(body)?);
                Ok(())
            })
            .await?;
        match value {
            Some(value) => Ok(Fresh { value, from_cache }),
            None => Err(ApiError::Decode(format!("{path}: no answer read"))),
        }
    }

    /// [`Api::get`] without its type: `read` decodes the body and keeps the
    /// value, the answer says whether it came from the offline copy. Compiled
    /// ONCE: inside `get<T>` the compiler repeated all of this for every type a
    /// screen reads (`mobile/tools/size-guard.sh`).
    async fn get_into(
        &self,
        lane: Lane,
        path: &str,
        read: &mut Read<'_>,
    ) -> Result<bool, ApiError> {
        let was_online = self.is_online();
        let Some(owner) = self.cache_owner(path) else {
            let asked = Asked {
                tries: MAX_GET_ATTEMPTS,
                was_online,
                ..Asked::default()
            };
            let body = self.revalidating(Want::Json, lane, path, asked).await?;
            return read_answer(path, &body, read);
        };
        if !was_online && self.read_copy(&owner, path, read) {
            self.refresh(lane, path, &owner);
            return Ok(true);
        }

        // Owned by the future, so it can outlive this call; dropped with it when
        // the screen goes away first.
        let mut going =
            Box::pin(
                self.clone()
                    .fetch_and_keep(lane, path.to_owned(), owner.clone(), was_online),
            );
        let fetched = if lane == Lane::User {
            match tokio::time::timeout(GET_PATIENCE, &mut going).await {
                Ok(fetched) => fetched,
                Err(_) if self.read_copy(&owner, path, read) => {
                    tokio::spawn(going);
                    return Ok(true);
                }
                Err(_) => going.await,
            }
        } else {
            going.await
        };
        match fetched {
            Ok(body) => read_answer(path, &body, read),
            // `Invalid` is a redirect this client refuses to follow: a portal's.
            Err(err)
                if (is_transient(&err) || matches!(err, ApiError::Invalid(_)))
                    && self.read_copy(&owner, path, read) =>
            {
                Ok(true)
            }
            Err(err) => Err(err),
        }
    }

    /// One cacheable GET, and what its answer does to the offline copy: a JSON
    /// body replaces it, a refusal erases it (`api.js#REFUSED`: this copy is not
    /// what the server would say).
    async fn fetch_and_keep(
        self,
        lane: Lane,
        path: String,
        owner: String,
        was_online: bool,
    ) -> Result<Vec<u8>, ApiError> {
        let asked = Asked {
            tries: MAX_GET_ATTEMPTS,
            was_online,
            copy_of: Some(&owner),
            ..Asked::default()
        };
        let fetched = self.revalidating(Want::Json, lane, &path, asked).await;
        match &fetched {
            // Never trade a good copy for something that is not JSON.
            Ok(body) if looks_json(body) => {
                self.cache
                    .put(&owner, &path, &String::from_utf8_lossy(body));
            }
            // A retired session refuses nothing: the copy is still theirs.
            Err(err) if is_refusal(err) && !self.jar.is_retired() => {
                self.cache.delete(&owner, &path)
            }
            _ => {}
        }
        fetched
    }

    /// Ask for `path` behind a copy that was just served: one try, one at a time
    /// per path, whatever comes of it.
    fn refresh(&self, lane: Lane, path: &str, owner: &str) {
        let Ok(runtime) = tokio::runtime::Handle::try_current() else {
            return;
        };
        let refreshing = || {
            self.refreshing
                .lock()
                .unwrap_or_else(|err| err.into_inner())
        };
        if !refreshing().insert(path.to_owned()) {
            return;
        }
        let api = self.clone();
        let (path, owner) = (path.to_owned(), owner.to_owned());
        runtime.spawn(async move {
            let done = Arc::clone(&api.refreshing);
            let _ = api.fetch_and_keep(lane, path.clone(), owner, false).await;
            done.lock()
                .unwrap_or_else(|err| err.into_inner())
                .remove(&path);
        });
    }

    /// A typed GET that asks the server whether anything changed: `If-None-Match`
    /// in, `None` out for a `304` (nothing changed, **0 body bytes**).
    ///
    /// This is the LAN roster's cheap half (`docs/agents/lan-nodes.md`, *Trust
    /// chain*: `GET /api/lan/roster` sets `"<roster>-<revocation>"` and answers
    /// `304` when it still matches). It exists as its own entry point because the
    /// offline response cache must not answer it — the durable copy of a trust
    /// blob is `lan.sqlite` (`nz-lan`'s `Store`), not this cache — and because a
    /// `304` is a success the other paths have no shape for.
    ///
    /// Everything else is [`Api::get`]: the same lane slot (so a `Bulk` sync
    /// still yields to the tapped track), the same `X-NS-Background` header, the
    /// same retry policy (four tries on a `User` GET, two on a background one,
    /// and only on a connection failure or a transient 5xx), the same
    /// `ApiError::Offline` when the link is dead. A dead link never serves a
    /// cached body here: the caller already holds its own.
    pub async fn get_conditional<T: DeserializeOwned>(
        &self,
        lane: Lane,
        path: &str,
        etag: &str,
    ) -> Result<Option<T>, ApiError> {
        let asked = Asked {
            tries: MAX_GET_ATTEMPTS,
            was_online: self.is_online(),
            etag: Some(etag),
            copy_of: None,
        };
        match self
            .fetch_want(Want::Json, lane, Method::GET, path, None, asked)
            .await?
        {
            Answer::NotModified => Ok(None),
            Answer::Body(body, _) => {
                let body = String::from_utf8_lossy(&body);
                nz_model::decode::from_str::<T>(&body)
                    .map(Some)
                    .map_err(|err| ApiError::Decode(format!("{path}: {err}")))
            }
        }
    }

    /// A mutation. NEVER retried: replaying a POST/PUT/PATCH/DELETE could
    /// double it (two playlists, two listens). `Ok(None)` is the server's `204`.
    pub async fn send<B: Serialize, T: DeserializeOwned>(
        &self,
        lane: Lane,
        method: Method,
        path: &str,
        body: Option<&B>,
    ) -> Result<Option<T>, ApiError> {
        let payload = match body {
            Some(value) => Some(
                serde_json::to_vec(value)
                    .map_err(|err| ApiError::Decode(format!("{path}: {err}")))?,
            ),
            None => None,
        };
        let answer = self
            .fetch_want(
                Want::Json,
                lane,
                method,
                path,
                payload.as_deref(),
                Asked::default(),
            )
            .await?
            .into_body()?;
        if answer.is_empty() {
            return Ok(None);
        }
        let answer = String::from_utf8_lossy(&answer);
        nz_model::decode::from_str::<T>(&answer)
            .map(Some)
            .map_err(|err| ApiError::Decode(format!("{path}: {err}")))
    }

    /// `POST /api/upload` with ONE audio file (`api.upload`), streamed from disk.
    ///
    /// The SPA's only multipart route a phone needs. `reqwest`'s `multipart`
    /// feature is in neither lockfile (desktop.md, *the two multipart routes*),
    /// and an in-memory form would hold a whole FLAC (30–100 MB) in RAM; so the
    /// form is WRITTEN beside the file — the head, the file copied in 64 KiB
    /// chunks, the tail — and that file is the body (`Body::from(File)`, the
    /// `stream` feature already on), with its exact `Content-Length`. The
    /// wrapper is removed whatever the outcome; `path` itself is left alone.
    ///
    /// One file per request: the screen counts « 2 / 5 », a failure costs one
    /// file, and the server's quota check is per file anyway. Never retried (a
    /// replay would import it twice). The `Bulk` lane: a minutes-long send
    /// must yield to what the person plays (rule 1), and the server renices it
    /// (`X-NS-Background`). The deadline grows with the size (16 KiB/s, at
    /// least a minute, at most two hours): a fixed 12 s cut every real upload.
    pub async fn upload_file(
        &self,
        path: &Path,
        file_name: &str,
    ) -> Result<serde_json::Value, ApiError> {
        self.upload_form("/upload", "files", path, file_name).await
    }

    /// [`Api::upload_file`] for a file the PERSON picked (« Importer des
    /// fichiers audio »): the same `Bulk` lane on the device (a second of
    /// quiet, one in flight: the send yields to what is playing, rule 1), but
    /// no `X-NS-Background` to the server. A background request over the
    /// server's share is refused « busy » (`webui/__init__.py`,
    /// `_admit_by_priority`, 503) — for an upload, AFTER its bytes crossed the
    /// link, and an upload is never replayed: the person's file failed for a
    /// busy server. The SPA sends its uploads the same way (`Library.svelte`,
    /// `onFiles`). `download_asked_to`'s rule, for the other direction.
    pub async fn upload_file_asked(
        &self,
        path: &Path,
        file_name: &str,
    ) -> Result<serde_json::Value, ApiError> {
        self.upload_form_with("/upload", "files", path, file_name, false)
            .await
    }

    /// ONE file streamed from disk as a one-part `multipart/form-data` body,
    /// `fd.append(field, file)` POSTed to `route` — what [`Api::upload_file`]
    /// does for `/upload`, for every route that takes a browser's `FormData`
    /// (`POST /api/genre/extractor`, `api.genreExtractorUpload`).
    ///
    /// The rules are [`Api::upload_file`]'s, all of them: the form is written
    /// beside the file and removed whatever the outcome, never retried, the
    /// `Bulk` lane with `X-NS-Background` (a send of minutes yields to what the
    /// person plays, rule 1), a deadline that grows with the size, no redirect
    /// followed, and the answer decoded through `nz_model::decode`.
    pub(crate) async fn upload_form(
        &self,
        route: &str,
        field: &str,
        path: &Path,
        file_name: &str,
    ) -> Result<serde_json::Value, ApiError> {
        self.upload_form_with(route, field, path, file_name, true)
            .await
    }

    /// [`Api::upload_form`], saying `X-NS-Background` to the server or not.
    async fn upload_form_with(
        &self,
        route: &str,
        field: &str,
        path: &Path,
        file_name: &str,
        background: bool,
    ) -> Result<serde_json::Value, ApiError> {
        let boundary = format!(
            "neezer-{:016x}{:016x}",
            self.jitter(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map_or(0, |d| d.as_nanos() as u64)
        );
        let wrapper = upload_wrapper_path(path);
        let form = Form {
            route,
            field,
            file_name,
            boundary: &boundary,
            background,
        };
        let result = self.upload_through(path, &wrapper, &form).await;
        let _ = tokio::fs::remove_file(&wrapper).await;
        result
    }

    async fn upload_through(
        &self,
        path: &Path,
        wrapper: &Path,
        form: &Form<'_>,
    ) -> Result<serde_json::Value, ApiError> {
        let Form {
            route,
            field,
            file_name,
            boundary,
            background,
        } = *form;
        let local = |error: std::io::Error| {
            ApiError::Invalid(format!("fichier illisible ({file_name}) : {error}"))
        };
        let (head, tail) = multipart_frame(boundary, field, file_name);
        {
            use tokio::io::AsyncWriteExt as _;
            let mut out = tokio::fs::File::create(wrapper).await.map_err(local)?;
            out.write_all(&head).await.map_err(local)?;
            let mut source = tokio::fs::File::open(path).await.map_err(local)?;
            tokio::io::copy(&mut source, &mut out)
                .await
                .map_err(local)?;
            out.write_all(&tail).await.map_err(local)?;
            out.flush().await.map_err(local)?;
        }
        let file = tokio::fs::File::open(wrapper).await.map_err(local)?;
        let length = file.metadata().await.map_err(local)?.len();
        let deadline = Duration::from_secs((length / 16_384).clamp(60, 7_200));

        let guard = self.gates.acquire(Lane::Bulk).await;
        let url = self.hop(self.endpoint(route))?;
        let mut request = self
            .http
            .request(Method::POST, url)
            .header(reqwest::header::ACCEPT, Want::Json.accept())
            .header(
                reqwest::header::CONTENT_TYPE,
                format!("multipart/form-data; boundary={boundary}"),
            )
            .header(reqwest::header::CONTENT_LENGTH, length);
        if background {
            request = request.header(BACKGROUND_HEADER, "1");
        }
        let request = request.timeout(deadline).body(reqwest::Body::from(file));
        self.stats.request(&self.tag, length);
        let mark = self.pin.as_ref().map(|pin| pin.mark());
        let response = send_off_caller(request)
            .await
            .map_err(|failure| self.send_failure(failure, mark))?;
        self.note_reachable();
        let status = response.status().as_u16();
        let headers = response.headers().clone();
        let bytes = response.bytes().await.map_err(|err| {
            if is_network_failure(&err) {
                self.note_unreachable();
                ApiError::Offline
            } else {
                ApiError::Http {
                    status,
                    message: err.to_string(),
                    code: None,
                    retry_after: None,
                }
            }
        })?;
        self.stats.bytes_in(&self.tag, bytes.len() as u64);
        drop(guard);
        let body = String::from_utf8_lossy(&bytes);
        // A redirect is not followed: a multipart body is not replayed to a
        // host the person never chose, and the server never answers one here.
        if !(200..300).contains(&status) {
            return Err(self.classify(status, &headers, &body, Lane::Bulk));
        }
        nz_model::decode::from_str(&body).map_err(|err| ApiError::Decode(format!("{route}: {err}")))
    }

    /// A GET whose answer is BYTES: an archived sleeve (`/api/cover/<id>`).
    ///
    /// D8a added this and nothing else to the client. A cover is an image, and
    /// every route here answers JSON or a typed value, so a screen had no way
    /// to ask for one without building its own HTTP client — which is exactly
    /// what this crate exists to prevent (rule 1's lanes, the session cookie
    /// and rule 3's retry policy all live here). It is a plain GET on a lane:
    /// the same four tries as `get`, the same `Offline`/`Provider` causes, and
    /// no offline copy of its own — `nz-cache` keeps sleeves, not this cache.
    pub async fn bytes(&self, lane: Lane, path: &str) -> Result<Vec<u8>, ApiError> {
        let asked = Asked {
            tries: MAX_GET_ATTEMPTS,
            was_online: self.is_online(),
            ..Asked::default()
        };
        self.revalidating(Want::Bytes, lane, path, asked).await
    }

    /// A GET the way the browser sends it: the last validator of this path
    /// goes out as `If-None-Match`, and a `304` is the kept body again for
    /// 0 bytes. The SPA's every JSON read revalidates like this (the server's
    /// `private, no-cache`), so a native read that did not would be a different
    /// request (`webapp/test/wire`, `docs/agents/testing.md`). A refusal drops
    /// the validator with the copy (`api.js#REFUSED`).
    async fn revalidating(
        &self,
        want: Want,
        lane: Lane,
        path: &str,
        asked: Asked<'_>,
    ) -> Result<Vec<u8>, ApiError> {
        let owner = self.validator_owner();
        let kept = self.validators.get(&owner, path);
        let answer = self
            .fetch_want(
                want,
                lane,
                Method::GET,
                path,
                None,
                Asked {
                    etag: kept.as_ref().map(|kept| kept.etag.as_str()),
                    ..asked
                },
            )
            .await;
        match answer {
            Ok(Answer::Body(body, etag)) => {
                match etag {
                    Some(etag) => self.validators.put(&owner, path, etag, body.clone()),
                    None => self.validators.forget(&owner, path),
                }
                Ok(body)
            }
            Ok(Answer::NotModified) => match kept {
                Some(kept) => Ok(kept.body),
                None => Answer::NotModified.into_body(),
            },
            Err(err) => {
                if is_refusal(&err) {
                    self.validators.forget(&owner, path);
                }
                Err(err)
            }
        }
    }

    /// A GET of an ABSOLUTE sleeve URL that a provider's answer carried
    /// (`https://e-cdns-images.dzcdn.net/…`): the address the SPA puts in an
    /// `<img src>`.
    ///
    /// The `cover` fields of `/releases`, `/search`, `/moods` and their like
    /// are the PROVIDER's own CDN addresses, not this server's
    /// `/api/cover/<id>`; asking the server for `/api/cover/https://…` is a
    /// 404 on every one of them, which is why those screens painted
    /// placeholders. [`Api::bytes`] stays for the same-origin routes.
    ///
    /// The rules of [`Api::download_url_to`] apply, because the host is nobody
    /// here administers: **https only** (an `http` URL on a LOOPBACK host is
    /// the one exception — that is this machine, not a way to scan the LAN), no
    /// URL credentials, and the `external` client with **no cookie jar**, so a
    /// neezer session never leaves its server. The lane gate, the `User` lane's
    /// four tries and the counters are the API ones: a shelf of sleeves still
    /// yields to the track the person just tapped (rule 1).
    pub async fn bytes_url(&self, lane: Lane, url: &str) -> Result<Vec<u8>, ApiError> {
        let parsed = reqwest::Url::parse(url).map_err(|error| ApiError::Http {
            status: 0,
            message: format!("adresse de vignette invalide ({url}) : {error}"),
            code: Some("bad_url".to_owned()),
            retry_after: None,
        })?;
        if parsed.scheme() != "https" && !(parsed.scheme() == "http" && is_loopback_url(&parsed)) {
            return Err(ApiError::Http {
                status: 0,
                message: format!(
                    "adresse de vignette refusée ({url}) : HTTPS seulement, jamais {}",
                    parsed.scheme()
                ),
                code: Some("insecure_url".to_owned()),
                retry_after: None,
            });
        }
        if !parsed.username().is_empty() || parsed.password().is_some() {
            return Err(ApiError::Http {
                status: 0,
                message: "adresse de vignette refusée : identifiants dans l’URL".to_owned(),
                code: Some("credentialed_url".to_owned()),
                retry_after: None,
            });
        }
        let attempts = match lane {
            Lane::User => MAX_GET_ATTEMPTS,
            Lane::Prefetch | Lane::Bulk => 2,
        };
        let client = if parsed.scheme() == "https" {
            &self.external
        } else {
            &self.external_plain
        };
        let mut last = ApiError::Offline;
        for attempt in 0..attempts {
            // A slot per try, never across the backoff, and a host that stayed
            // silent for the whole ANSWER_TIMEOUT is not asked again: six
            // sleeves of a dead CDN used to hold the six User slots for 51 s
            // each, with the tapped track queued behind them (rule 1).
            let guard = self.gates.acquire(lane).await;
            let mut silent = false;
            let request = client
                .get(parsed.clone())
                .header(reqwest::header::ACCEPT, Want::Bytes.accept())
                .timeout(ANSWER_TIMEOUT);
            self.stats.request(&self.tag, 0);
            let answer = match send_off_caller(request).await {
                Ok(mut response) => {
                    let status = response.status().as_u16();
                    if (200..300).contains(&status) {
                        response.bytes().await.map_err(|error| {
                            silent = error.is_timeout();
                            if is_network_failure(&error) {
                                ApiError::Offline
                            } else {
                                ApiError::Http {
                                    status,
                                    message: error.to_string(),
                                    code: None,
                                    retry_after: None,
                                }
                            }
                        })
                    } else {
                        // At most 512 bytes of a refusal: the message a person
                        // may see, never a body of unknown size from a host
                        // nobody here administers.
                        let mut body = Vec::new();
                        while let Ok(Some(chunk)) = response.chunk().await {
                            body.extend_from_slice(&chunk);
                            if body.len() >= 512 {
                                break;
                            }
                        }
                        let text = String::from_utf8_lossy(&body[..body.len().min(512)]);
                        Err(external_error(status, &text))
                    }
                }
                Err(SendFailure::Stopped) => Err(ApiError::Offline),
                Err(SendFailure::Http(error)) => {
                    silent = error.is_timeout();
                    if is_network_failure(&error) {
                        Err(ApiError::Offline)
                    } else {
                        Err(ApiError::Http {
                            status: 0,
                            message: error.to_string(),
                            code: None,
                            retry_after: None,
                        })
                    }
                }
            };
            match answer {
                Ok(bytes) => return Ok(bytes.to_vec()),
                Err(error) => {
                    last = error;
                    if silent
                        || attempt + 1 >= attempts
                        || lane != Lane::User
                        || !is_transient(&last)
                    {
                        return Err(last);
                    }
                }
            }
            drop(guard);
            tokio::time::sleep(backoff(attempt, self.jitter())).await;
        }
        Err(last)
    }

    /// Whether the SERVER has this route at all: what an older server is
    /// missing (`crate::features`).
    ///
    /// `Some(true)` — a registered route (200, or 405 when the route exists for
    /// another method); `Some(false)` — the server answered 404 for it;
    /// `None` — the question could not be asked (offline, a 5xx, a decode
    /// failure), and a feature must never be hidden on a doubt.
    ///
    /// One `OPTIONS` on the `Prefetch` lane: the app asks this at login, once
    /// per feature, and never on a screen's opening path.
    pub async fn has_route(&self, path: &str) -> Option<bool> {
        match self
            .fetch_want(
                Want::Bytes,
                Lane::Prefetch,
                Method::OPTIONS,
                path,
                None,
                Asked::default(),
            )
            .await
        {
            Ok(_) => Some(true),
            Err(ApiError::Http { status: 405, .. }) => Some(true),
            Err(ApiError::Http { status: 404, .. }) => Some(false),
            Err(ApiError::Unauthorized) => Some(true),
            Err(_) => None,
        }
    }

    /// One file served by the API, written to disk as it arrives.
    ///
    /// `GET /api/export/<kind>/<id>?fmt=`, `GET /api/services/list/…` and the
    /// share routes answer a FILE, not JSON: a playlist's ZIP is gigabytes and
    /// rule 3 forbids holding it in memory (`Api::bytes` is for a sleeve). The
    /// body is therefore appended to `<destination>.part` chunk by chunk and
    /// only renamed once the whole file arrived, so a reader never sees half an
    /// archive (the app's own download rule). `on_progress` is called after each
    /// chunk with the bytes written and the length when the server sent one;
    /// `cancel` is read before each chunk, and a cancelled transfer removes its
    /// partial file. A body that stops arriving for [`STALL_TIMEOUT`] is a dead
    /// link, not a verdict about the file: it fails fast with
    /// [`ApiError::Offline`].
    ///
    /// The lane slot is held for the WHOLE body, unlike [`Api::stream`]: an
    /// export is a download, it is never what the person just asked to hear, and
    /// `Lane::Bulk` allows exactly one at a time.
    pub async fn download_to<F>(
        &self,
        lane: Lane,
        path: &str,
        destination: &Path,
        on_progress: F,
        cancel: &AtomicBool,
    ) -> Result<DownloadReport, ApiError>
    where
        F: FnMut(u64, Option<u64>) + Send,
    {
        self.download_from(
            Target {
                http: &self.http,
                api: true,
                announce: true,
            },
            self.url(path),
            lane,
            destination,
            on_progress,
            cancel,
        )
        .await
    }

    /// [`download_to`](Api::download_to) for a file the PERSON asked for — « Exporter »
    /// a playlist's ZIP: on the device it keeps `lane`'s place (a `Lane::Bulk`
    /// export still yields the link to what plays, rule 1), but it sends no
    /// `X-NS-Background`, like the SPA's `<a download>`.
    ///
    /// The server reads that header as « nobody waits for this » and holds one
    /// of its few background slots for the whole response — for a streamed ZIP,
    /// minutes — refusing the next track's preload and the offline warm meanwhile
    /// (`neezer/api/__init__.py#_admit_by_priority`). A person waits for this
    /// file: it is not background work on the server's side.
    pub async fn download_asked_to<F>(
        &self,
        lane: Lane,
        path: &str,
        destination: &Path,
        on_progress: F,
        cancel: &AtomicBool,
    ) -> Result<DownloadReport, ApiError>
    where
        F: FnMut(u64, Option<u64>) + Send,
    {
        self.download_from(
            Target {
                http: &self.http,
                api: true,
                announce: false,
            },
            self.url(path),
            lane,
            destination,
            on_progress,
            cancel,
        )
        .await
    }

    /// One file from an ABSOLUTE `https` URL — a pinned third-party host, not an
    /// API path — written to disk as it arrives.
    ///
    /// [`download_to`](Api::download_to) builds `{base}/api{path}`: handing it
    /// the absolute model URL asked the neezer SERVER for
    /// `/apihttps://huggingface.co/…`, which is a 404 on every whisper model
    /// download in Réglages → Transcription locale (v1.6.0's bug, fixed in
    /// v1.6.1). This entry point takes the URL as it is, and differs from the API
    /// one in three ways that matter for a host nobody here administers:
    ///
    /// - **`https` only.** A `http`, `file`, `ftp` or relative address is refused
    ///   before a byte moves: plaintext would let anything on the path rewrite a
    ///   model body (the pinned SHA-256 would catch it, but only after 874 MB),
    ///   and `file://` would read the person's disk. A URL carrying credentials
    ///   is refused too, so none can reach a log line.
    /// - it uses its own client, which carries NO cookie jar and sends no
    ///   `X-NS-Background` header: a neezer session never leaves the server it
    ///   belongs to (not on the first hop, not after a redirect), and a server
    ///   header means nothing to a CDN;
    /// - it follows the redirects such a host answers with (Hugging Face: `302`
    ///   to its own CDN, with a signed URL). A body is only accepted at the end
    ///   of that chain, a chain longer than ten hops is refused by the client
    ///   instead of looping, and [`pinned_client`]'s `https_only` refuses a hop
    ///   that would downgrade to plaintext.
    ///
    /// The lane, the Bulk token bucket and the stall watchdog are the same ones
    /// [`download_to`](Api::download_to) uses, so a model transfer still waits
    /// for what the person is doing (rule 1). A caller only passes a URL from
    /// its own compile-time table: this is not a proxy for a URL a provider or a
    /// server handed us (that would be an SSRF).
    pub async fn download_url_to<F>(
        &self,
        lane: Lane,
        url: &str,
        destination: &Path,
        on_progress: F,
        cancel: &AtomicBool,
    ) -> Result<DownloadReport, ApiError>
    where
        F: FnMut(u64, Option<u64>) + Send,
    {
        let parsed = reqwest::Url::parse(url).map_err(|error| ApiError::Http {
            status: 0,
            message: format!("adresse du fichier invalide ({url}) : {error}"),
            code: Some("bad_url".to_owned()),
            retry_after: None,
        })?;
        if parsed.scheme() != "https" {
            return Err(ApiError::Http {
                status: 0,
                message: format!(
                    "adresse du fichier refusée ({url}) : HTTPS seulement, jamais {}",
                    parsed.scheme()
                ),
                code: Some("insecure_url".to_owned()),
                retry_after: None,
            });
        }
        if !parsed.username().is_empty() || parsed.password().is_some() {
            return Err(ApiError::Http {
                status: 0,
                message: "adresse du fichier refusée : identifiants dans l’URL".to_owned(),
                code: Some("credentialed_url".to_owned()),
                retry_after: None,
            });
        }
        self.download_from(
            Target {
                http: &self.external,
                api: false,
                announce: false,
            },
            parsed.to_string(),
            lane,
            destination,
            on_progress,
            cancel,
        )
        .await
    }

    /// The body of both download entry points: one URL, one `.part` file, one
    /// verified rename.
    async fn download_from<F>(
        &self,
        target: Target<'_>,
        endpoint: String,
        lane: Lane,
        destination: &Path,
        mut on_progress: F,
        cancel: &AtomicBool,
    ) -> Result<DownloadReport, ApiError>
    where
        F: FnMut(u64, Option<u64>) + Send,
    {
        let Target {
            http,
            api,
            announce,
        } = target;
        let partial = destination.with_extension(format!(
            "{}.part",
            destination
                .extension()
                .and_then(|extension| extension.to_str())
                .unwrap_or("part")
        ));
        if let Some(parent) = destination.parent()
            && let Err(error) = std::fs::create_dir_all(parent)
        {
            return Err(write_error(error));
        }
        let guard = self.gates.acquire(lane).await;
        // The API target's hops are followed HERE (and checked, and counted);
        // a pinned third-party host keeps its own client, which follows its own
        // redirects (`pinned_client`) and is not a screen's traffic.
        let mut endpoint = if api {
            self.hop(reqwest::Url::parse(&endpoint).map_err(|error| {
                ApiError::Invalid(format!("adresse refusée ({endpoint}) : {error}"))
            })?)?
            .to_string()
        } else {
            endpoint
        };
        let mut hops = 0usize;
        let (response, status, headers) = loop {
            let mut request = http
                .request(Method::GET, endpoint.clone())
                // A compressed body would be written compressed under the file's
                // name and the byte count would lie.
                .header(reqwest::header::ACCEPT_ENCODING, "identity")
                .header(reqwest::header::ACCEPT, "*/*");
            if api && announce && guard.lane().is_background() {
                request = request.header(BACKGROUND_HEADER, "1");
            }
            if api {
                self.stats.request(&self.tag, 0);
            }
            let mark = self.pin.as_ref().map(|pin| pin.mark());
            let response = send_off_caller(request).await.map_err(|failure| {
                let err = match failure {
                    SendFailure::Http(err) => err,
                    SendFailure::Stopped => return ApiError::Offline,
                };
                if !api {
                    // A pinned host that does not answer says nothing about THIS
                    // server: the app stays online when a model host is down.
                    return if is_network_failure(&err) {
                        ApiError::Offline
                    } else {
                        ApiError::Http {
                            status: 0,
                            message: err.to_string(),
                            code: None,
                            retry_after: None,
                        }
                    };
                }
                self.send_error(&err, mark)
            })?;
            if api {
                self.note_reachable();
            }
            let status = response.status().as_u16();
            let headers = response.headers().clone();
            if api {
                let current = reqwest::Url::parse(&endpoint)
                    .expect("an endpoint this function just built or checked");
                if let Some(next) = self.redirect(status, &headers, &current)? {
                    if hops == MAX_REDIRECTS {
                        return Err(ApiError::Invalid(format!(
                            "trop de redirections ({MAX_REDIRECTS} au plus)"
                        )));
                    }
                    endpoint = self.hop(next)?.to_string();
                    hops += 1;
                    continue;
                }
            }
            break (response, status, headers);
        };
        if !(200..300).contains(&status) {
            let text = response.text().await.unwrap_or_default();
            if api {
                self.stats.bytes_in(&self.tag, text.len() as u64);
            }
            return Err(if api {
                self.classify(status, &headers, &text, lane)
            } else {
                // Never `classify` here: a third-party `401` is not a neezer
                // session ending, and clearing the jar over it would log the
                // person out of their own server.
                external_error(status, &text)
            });
        }
        let content_type = header_text(&headers, reqwest::header::CONTENT_TYPE);
        let length = header_text(&headers, reqwest::header::CONTENT_LENGTH)
            .and_then(|value| value.parse::<u64>().ok());

        let mut response = response;
        let mut file = match std::fs::File::create(&partial) {
            Ok(file) => file,
            Err(error) => return Err(write_error(error)),
        };
        // Whatever ends this function — an error, a cancel, or the CALLER
        // dropping the future mid-body — takes the half file with it.
        let mut leftover = PartFile(Some(partial.clone()));
        let mut written = 0u64;
        loop {
            if cancel.load(Ordering::Relaxed) {
                drop(file);
                let _ = std::fs::remove_file(&partial);
                return Err(ApiError::Http {
                    status: 0,
                    message: "téléchargement annulé".to_owned(),
                    code: Some("cancelled".to_owned()),
                    retry_after: None,
                });
            }
            let next = tokio::time::timeout(STALL_TIMEOUT, response.chunk()).await;
            let chunk = match next {
                Ok(Ok(Some(chunk))) => chunk,
                Ok(Ok(None)) => break,
                // A body that stops, or a link that dies mid-transfer: the same
                // sentence the stream's own watchdog uses.
                Ok(Err(_)) | Err(_) => {
                    drop(file);
                    let _ = std::fs::remove_file(&partial);
                    if api {
                        self.note_unreachable();
                    }
                    return Err(ApiError::Offline);
                }
            };
            let len = chunk.len() as u64;
            if api {
                self.stats.bytes_in(&self.tag, len);
            }
            if let Err(error) = file.write_all(&chunk) {
                drop(file);
                let _ = std::fs::remove_file(&partial);
                return Err(write_error(error));
            }
            written += len;
            on_progress(written, length);
            if lane == Lane::Bulk {
                self.gates.throttle(len).await;
            }
        }
        drop(file);
        if let Err(error) = std::fs::rename(&partial, destination) {
            return Err(write_error(error));
        }
        leftover.keep();
        drop(guard);
        Ok(DownloadReport {
            path: destination.to_path_buf(),
            bytes: written,
            content_type,
        })
    }

    /// Open one audio stream (`GET /api/stream/<id>?q=&start=`).
    ///
    /// `from_byte` asks for a byte range of a finished file (`Range`); `start`
    /// asks the server to begin encoding at that many seconds (`?start=`, one
    /// request, `X-NS-Start` says where it began). No retry here: a stream that
    /// stops is the player's reconnect decision, with its own byte range.
    ///
    /// The lane slot covers the REQUEST, up to the first byte of the answer, and
    /// is released before the body streams: what bounds a body is the player's
    /// read-ahead cap and, for Bulk, the token bucket in
    /// [`StreamResponse::chunk`], not a slot count.
    pub async fn stream(
        &self,
        lane: Lane,
        id: &TrackId,
        q: Quality,
        start: Option<f64>,
        from_byte: Option<u64>,
    ) -> Result<StreamResponse, ApiError> {
        self.open_stream(lane, stream_path(id, q, start), from_byte, false)
            .await
    }

    /// `GET /api/stream/<id>/head` — the track's first six seconds, Opus 64, as
    /// ONE finished file (`webui#stream_head`, the SPA's `api.streamHeadUrl`).
    ///
    /// What makes the next tap sound at once on a link that could never deliver
    /// the whole title (`lib/playcache.js#prefetchHead`): ~48 KB where the FLAC
    /// is 20–60 MB. The same machinery as [`Api::stream`] — the lane's slot,
    /// `X-NS-Background` on a background lane, no retry — and the same answer
    /// type; a title the server has not archived answers `503` + `Retry-After`
    /// (an `Err` whose [`ApiError::retry_after`] is set), and starts nothing.
    pub async fn stream_head(&self, lane: Lane, id: &TrackId) -> Result<StreamResponse, ApiError> {
        self.open_stream(lane, stream_head_path(id), None, false)
            .await
    }

    /// `GET /api/shared/playlist/<token>/stream/<mid>?q=OPUS_128[&start=]` — a
    /// title of a playlist shared BY LINK, as the public page streams it
    /// (`routes/SharedPlaylist.svelte#streamUrl`): the token is the capability,
    /// the route needs no session, and it serves the ARCHIVED file transcoded
    /// to Opus 128 and nothing else. The same machinery as [`Api::stream`] —
    /// the lane's slot, no retry, the answer typed for the engine.
    pub async fn shared_stream(
        &self,
        lane: Lane,
        token: &str,
        mid: &str,
        start: Option<f64>,
        from_byte: Option<u64>,
    ) -> Result<StreamResponse, ApiError> {
        self.open_stream(
            lane,
            shared_stream_path(token, mid, start),
            from_byte,
            false,
        )
        .await
    }

    /// `HEAD <path>` — what a route WOULD answer, once, with no retry: the
    /// status and its `Retry-After`. The public page asks this before a
    /// download (`publicchain.js#probe`), so a refusal is said in words
    /// instead of an anchor that saves an error page. Any status is an
    /// answer here (never an `Err`); only a link that did not answer is.
    pub async fn head(&self, lane: Lane, path: &str) -> Result<HeadAnswer, ApiError> {
        let guard = self.gates.acquire(lane).await;
        let mut url = self.hop(self.endpoint(path))?;
        for hop in 0..=MAX_REDIRECTS {
            let mut request = self
                .http
                .request(Method::HEAD, url.clone())
                .header(reqwest::header::ACCEPT_ENCODING, "identity")
                .header(reqwest::header::ACCEPT, "*/*");
            if guard.lane().is_background() {
                request = request.header(BACKGROUND_HEADER, "1");
            }
            self.stats.request(&self.tag, 0);
            let mark = self.pin.as_ref().map(|pin| pin.mark());
            let response = send_off_caller(request)
                .await
                .map_err(|failure| self.send_failure(failure, mark))?;
            self.note_reachable();
            let status = response.status().as_u16();
            let headers = response.headers().clone();
            if let Some(next) = self.redirect(status, &headers, &url)? {
                if hop == MAX_REDIRECTS {
                    break;
                }
                url = self.hop(next)?;
                continue;
            }
            let retry_after = header_text(&headers, RETRY_AFTER.as_str())
                .and_then(|value| value.parse::<u32>().ok());
            return Ok(HeadAnswer {
                status,
                retry_after,
            });
        }
        Err(ApiError::Invalid(format!(
            "trop de redirections ({MAX_REDIRECTS} au plus)"
        )))
    }

    /// [`Api::stream`] for a title the person asked to KEEP (a download): the
    /// same lane and the same throttle, plus [`DOWNLOAD_HEADER`] so the server
    /// archives a source it does not hold yet at bulk priority and answers
    /// `503` + `Retry-After` until it is ready. An older server ignores the
    /// header and answers as before.
    pub async fn stream_wanted(
        &self,
        lane: Lane,
        id: &TrackId,
        q: Quality,
        start: Option<f64>,
        from_byte: Option<u64>,
    ) -> Result<StreamResponse, ApiError> {
        self.open_stream(lane, stream_path(id, q, start), from_byte, true)
            .await
    }

    async fn open_stream(
        &self,
        lane: Lane,
        path: String,
        from_byte: Option<u64>,
        wanted: bool,
    ) -> Result<StreamResponse, ApiError> {
        let guard = self.gates.acquire(lane).await;
        let mut url = self.hop(self.endpoint(&path))?;
        // A stream is a GET with no body, so a `307`/`308` hops without
        // changing anything; the `Range`/`start` the caller asked for does,
        // because it describes the FILE, not the address.
        for hop in 0..=MAX_REDIRECTS {
            let mut request = self
                .http
                .request(Method::GET, url.clone())
                // A gzip'd body has no usable byte offsets, and a Range over it
                // is meaningless (`docs/agents/desktop.md`, D2 *Pitfalls*).
                .header(reqwest::header::ACCEPT_ENCODING, "identity")
                .header(reqwest::header::ACCEPT, "*/*");
            if guard.lane().is_background() {
                request = request.header(BACKGROUND_HEADER, "1");
                if wanted {
                    request = request.header(DOWNLOAD_HEADER, "1");
                }
            }
            if let Some(byte) = from_byte {
                request = request.header(reqwest::header::RANGE, format!("bytes={byte}-"));
            }
            self.stats.request(&self.tag, 0);
            let mark = self.pin.as_ref().map(|pin| pin.mark());
            let response = send_off_caller(request)
                .await
                .map_err(|failure| self.send_failure(failure, mark))?;
            self.note_reachable();
            let status = response.status().as_u16();
            let headers = response.headers().clone();

            if let Some(next) = self.redirect(status, &headers, &url)? {
                if hop == MAX_REDIRECTS {
                    return Err(ApiError::Invalid(format!(
                        "trop de redirections ({MAX_REDIRECTS} au plus)"
                    )));
                }
                url = self.hop(next)?;
                continue;
            }
            if !(200..300).contains(&status) {
                let text = response.text().await.unwrap_or_default();
                self.stats.bytes_in(&self.tag, text.len() as u64);
                return Err(self.classify(status, &headers, &text, lane));
            }
            let content_type = header_text(&headers, reqwest::header::CONTENT_TYPE);
            let content_length = header_text(&headers, reqwest::header::CONTENT_LENGTH)
                .and_then(|value| value.parse::<u64>().ok());
            let accept_ranges = header_text(&headers, reqwest::header::ACCEPT_RANGES);
            let content_range = header_text(&headers, reqwest::header::CONTENT_RANGE);
            let start_s =
                header_text(&headers, START_HEADER).and_then(|value| value.parse::<f64>().ok());
            drop(guard);
            return Ok(StreamResponse {
                status,
                content_type,
                content_length,
                accept_ranges,
                content_range,
                start_s,
                response,
                gates: Arc::clone(&self.gates),
                lane,
                stats: Arc::clone(&self.stats),
                tag: self.tag.clone(),
            });
        }
        // Ten hops without an answer, on a request the server keeps moving.
        Err(ApiError::Invalid(format!(
            "trop de redirections ({MAX_REDIRECTS} au plus)"
        )))
    }

    /// `GET /api/stream/<id>/ready?q=` — what a stream would answer right now.
    /// Cheap by contract: it never starts a download.
    pub async fn ready(&self, id: &TrackId, q: Quality) -> Result<StreamReady, ApiError> {
        let mut path = format!("/stream/{}/ready", encode(id.as_str()));
        if let Some(wire) = q.wire() {
            path.push_str(&format!("?q={wire}"));
        }
        Ok(self.get(Lane::User, &path).await?.value)
    }

    /// One answer, with the retry policy applied (`Asked` says why a try may be
    /// pointless).
    ///
    /// The body comes back as BYTES and `want` only decides what is asked for:
    /// a screen reads JSON, a sleeve is an image (`Api::bytes`). One retry
    /// policy for both, because the rules of rule 3 are about the request, not
    /// about what the answer is written in.
    async fn fetch_want(
        &self,
        want: Want,
        lane: Lane,
        method: Method,
        path: &str,
        body: Option<&[u8]>,
        asked: Asked<'_>,
    ) -> Result<Answer, ApiError> {
        let mut online = asked.was_online;
        let mut attempt = 0;
        loop {
            let Failed { err, last_word } = match self
                .attempt(want, lane, method.clone(), path, body, asked.etag)
                .await
            {
                Ok(answer) => return Ok(answer),
                Err(failed) => failed,
            };
            let delay = match &err {
                // Mutations never retry: replaying one could double it.
                _ if last_word || method != Method::GET => None,
                // A background request only ever repeats on the server's own
                // `Retry-After`: one more attempt, never a backoff storm.
                ApiError::Busy { retry_after } if lane.is_background() && attempt == 0 => {
                    Some(Duration::from_secs(u64::from(*retry_after)))
                }
                // The SPA's four tries, for the person's own GET.
                _ if lane != Lane::User || attempt + 1 >= asked.tries || !is_transient(&err) => {
                    None
                }
                ApiError::Offline
                    if !online
                        || asked
                            .copy_of
                            .is_some_and(|owner| self.cache.get(owner, path).is_some()) =>
                {
                    None
                }
                _ => {
                    // A 502 is an answer: the server IS reachable.
                    online |= !matches!(err, ApiError::Offline);
                    Some(backoff(attempt, self.jitter()))
                }
            };
            let Some(delay) = delay else {
                return Err(err);
            };
            tracing::debug!(
                lane = lane.as_str(),
                path = %loggable(path),
                status = err_status(&err),
                wait_ms = delay.as_millis() as u64,
                "retrying"
            );
            tokio::time::sleep(delay).await;
            attempt += 1;
        }
    }

    /// Send one request (holding a lane slot) and classify what came back.
    ///
    /// The redirects are followed HERE, one hop at a time (`Net.kt`'s rule),
    /// not by reqwest: every hop goes through [`Api::hop`] before a socket is
    /// opened, so a `Location` pointing at another origin in cleartext is
    /// refused instead of dialled, and each hop is counted as the request it is.
    /// The semantics reqwest's own policy had are kept, so the desktop sees the
    /// same thing it always did: ten hops at most, `301`/`302`/`303` become a
    /// `GET` without a body, `307`/`308` keep both.
    async fn attempt(
        &self,
        want: Want,
        lane: Lane,
        method: Method,
        path: &str,
        body: Option<&[u8]>,
        etag: Option<&str>,
    ) -> Result<Answer, Failed> {
        let guard = self.gates.acquire(lane).await;
        let deadline = header_deadline(&method, path);
        // Only the reads: a write that was accepted is not sent again.
        let signed = method == Method::GET && !self.jar.is_retired();
        let mut url = self.hop(self.endpoint(path))?;
        let mut method = method;
        let mut body = body;
        for hop in 0..=MAX_REDIRECTS {
            let mut sent_bytes = body.map_or(0, <[u8]>::len);
            let mut request = self
                .http
                .request(method.clone(), url.clone())
                .header(reqwest::header::ACCEPT, want.accept());
            if guard.lane().is_background() {
                request = request.header(BACKGROUND_HEADER, "1");
            }
            if let Some(etag) = etag {
                request = request.header(reqwest::header::IF_NONE_MATCH, etag);
            }
            if let Some(bytes) = body {
                request = request.header(reqwest::header::CONTENT_TYPE, "application/json");
                request = match zipped(path, bytes) {
                    Some(small) => {
                        sent_bytes = small.len();
                        request
                            .header(reqwest::header::CONTENT_ENCODING, "gzip")
                            .body(small)
                    }
                    None => request.body(bytes.to_vec()),
                };
            }
            self.stats.request(&self.tag, sent_bytes as u64);
            let mark = self.pin.as_ref().map(|pin| pin.mark());
            let sent = send_off_caller(request);
            let sent = match deadline {
                Some(deadline) => match tokio::time::timeout(deadline, sent).await {
                    Ok(sent) => sent,
                    Err(_) => return Err(self.dead_link()),
                },
                None => sent.await,
            };
            let mut response = sent.map_err(|failure| Failed {
                last_word: failure.is_timeout(),
                err: self.send_failure(failure, mark),
            })?;
            let status = response.status().as_u16();
            let headers = response.headers().clone();
            // Flask's own `text/html` on an `OPTIONS` is an answer.
            let html = (200..300).contains(&status)
                && method != Method::OPTIONS
                && header_text(&headers, reqwest::header::CONTENT_TYPE)
                    .is_some_and(|kind| kind.starts_with("text/html"));
            // Any answer at all — even a 401 — proves the server is reachable,
            // unless it turns out to be somebody else's page.
            if !html {
                self.note_reachable();
            }
            if let Some(next) = self.redirect(status, &headers, &url)? {
                if hop == MAX_REDIRECTS {
                    return Err(ApiError::Invalid(format!(
                        "trop de redirections ({MAX_REDIRECTS} au plus)"
                    ))
                    .into());
                }
                // The body of a `301`/`302`/`303` is not replayed (a browser
                // turns the follow-up into a plain `GET`); a `307`/`308` keeps
                // it, because the server said the request itself moved.
                if matches!(status, 301..=303) {
                    method = Method::GET;
                    body = None;
                }
                url = self.hop(next)?;
                continue;
            }
            // A conditional GET's `304` is the answer the caller asked for: the
            // validator still matches, so there is no body to read and no byte
            // to count (`Api::get_conditional`).
            if status == 304 && etag.is_some() {
                drop(guard);
                if signed && self.jar.is_retired() {
                    return Err(ApiError::Unauthorized.into());
                }
                return Ok(Answer::NotModified);
            }
            let bytes = self.read_body(&mut response, status).await?;
            self.stats.bytes_in(&self.tag, bytes.len() as u64);
            drop(guard);
            if signed && self.jar.is_retired() {
                return Err(ApiError::Unauthorized.into());
            }
            if html {
                if bytes.trim_ascii_start().starts_with(b"<") {
                    // A captive portal answers every address with its own page
                    // and a 200. Read as an answer, it told a person their heart
                    // was saved, or that the server was « illisible ».
                    return Err(self.dead_link());
                }
                self.note_reachable();
            }

            if (200..300).contains(&status) {
                // Kept only where a browser would ask again: an `ETag` with
                // `no-cache` (the server's JSON GETs, `neezer/web.py`
                // `_validate`). A sleeve's long `max-age` is never re-asked by
                // a browser, and `nz-cache` keeps those bytes already.
                let revalidate = headers
                    .get(reqwest::header::CACHE_CONTROL)
                    .and_then(|value| value.to_str().ok())
                    .is_some_and(|value| value.to_ascii_lowercase().contains("no-cache"));
                let validator = headers
                    .get(reqwest::header::ETAG)
                    .and_then(|value| value.to_str().ok())
                    .filter(|_| revalidate)
                    .map(str::to_owned);
                return Ok(Answer::Body(bytes, validator));
            }
            // A refusal is written in JSON whatever was asked for; a body that
            // is not text still yields the server's status and headers.
            let body = String::from_utf8_lossy(&bytes).into_owned();
            return Err(self.classify(status, &headers, &body, lane).into());
        }
        Err(ApiError::Invalid(format!("trop de redirections ({MAX_REDIRECTS} au plus)")).into())
    }

    /// The server is not at the other end — a deadline ran out with no answer,
    /// or a portal answered in its place: the link is as good as dead, the way
    /// the SPA's `abortAfter` reports it (`reportOffline`), and not retried.
    fn dead_link(&self) -> Failed {
        self.note_unreachable();
        Failed {
            err: ApiError::Offline,
            last_word: true,
        }
    }

    /// The whole body, untimed while bytes keep coming, given up only after
    /// [`BODY_STALL`] of silence.
    async fn read_body(
        &self,
        response: &mut reqwest::Response,
        status: u16,
    ) -> Result<Vec<u8>, Failed> {
        let mut bytes = Vec::with_capacity(
            response
                .content_length()
                .map_or(0, |length| length.min(1 << 20) as usize),
        );
        loop {
            let chunk = match tokio::time::timeout(BODY_STALL, response.chunk()).await {
                Ok(chunk) => chunk,
                Err(_) => return Err(self.dead_link()),
            };
            match chunk {
                Ok(Some(chunk)) => bytes.extend_from_slice(&chunk),
                Ok(None) => return Ok(bytes),
                Err(err) if is_network_failure(&err) => {
                    self.note_unreachable();
                    return Err(Failed {
                        err: ApiError::Offline,
                        last_word: err.is_timeout(),
                    });
                }
                Err(err) => {
                    return Err(ApiError::Http {
                        status,
                        message: err.to_string(),
                        code: None,
                        retry_after: None,
                    }
                    .into());
                }
            }
        }
    }

    /// `{base}/api{path}` as a parsed URL — the first hop of every request.
    fn endpoint(&self, path: &str) -> reqwest::Url {
        // `Url::parse` cannot fail on a string this client built from a base it
        // already parsed, and a panic here would be a bug in this file, not in
        // the server's answer.
        reqwest::Url::parse(&self.url(path)).expect("a URL built from a parsed base")
    }

    /// The ONE gate every hop goes through (`Net.kt`'s rules, `Ssl.kt`'s scope).
    ///
    /// Cleartext is allowed to the configured origin and to nobody else: the
    /// desktop's own base may well be `http://192.168.1.10` (its manifest-free
    /// world has no such rule), but a redirect must not be able to take the
    /// session to a plaintext host, and a phone's app cannot trust the platform
    /// to police it. `http` is refused anywhere but the configured origin,
    /// before DNS, before a socket.
    fn hop(&self, url: reqwest::Url) -> Result<reqwest::Url, ApiError> {
        match url.scheme() {
            "https" => Ok(url),
            "http" if url.origin() == self.base_url.origin() => Ok(url),
            "http" => Err(ApiError::Invalid(format!(
                "adresse refusée ({url}) : le trafic en clair n’est permis que vers le serveur configuré"
            ))),
            other => Err(ApiError::Invalid(format!(
                "adresse refusée ({url}) : {other} n’est pas http ou https"
            ))),
        }
    }

    /// The next hop a `3xx` asks for, when it asks for one.
    ///
    /// `None` — not a redirect, or a `3xx` that carries no usable `Location`:
    /// the answer is then classified like any other (a `3xx` status, which is
    /// what reqwest's policy did with it too).
    fn redirect(
        &self,
        status: u16,
        headers: &HeaderMap,
        current: &reqwest::Url,
    ) -> Result<Option<reqwest::Url>, ApiError> {
        if !matches!(status, 301 | 302 | 303 | 307 | 308) {
            return Ok(None);
        }
        let Some(location) = header_text(headers, reqwest::header::LOCATION) else {
            return Ok(None);
        };
        current.join(&location).map(Some).map_err(|error| {
            ApiError::Invalid(format!("redirection illisible ({location}) : {error}"))
        })
    }

    /// [`send_off_caller`]'s failure, classified as [`Api::send_error`] does.
    fn send_failure(&self, failure: SendFailure, mark: Option<u64>) -> ApiError {
        match failure {
            SendFailure::Http(err) => self.send_error(&err, mark),
            SendFailure::Stopped => ApiError::Offline,
        }
    }

    /// A failed `send`: a certificate this client refused is said as such, and
    /// everything else keeps the classification it always had.
    fn send_error(&self, error: &reqwest::Error, mark: Option<u64>) -> ApiError {
        if let (Some(pin), Some(mark)) = (self.pin.as_ref(), mark)
            && let Some(refusal) = pin.certificate_error(mark)
        {
            // The server DID answer — with a certificate this client refused —
            // so the network indicator must not call the link dead.
            self.note_reachable();
            return refusal;
        }
        if is_network_failure(error) {
            self.note_unreachable();
            ApiError::Offline
        } else {
            ApiError::Http {
                status: 0,
                message: error.to_string(),
                code: None,
                retry_after: None,
            }
        }
    }

    /// The SPA's own failure classification, in the same order.
    fn classify(&self, status: u16, headers: &HeaderMap, body: &str, lane: Lane) -> ApiError {
        if status == 401 {
            let parsed: serde_json::Value = serde_json::from_str(body).unwrap_or_default();
            if parsed.get("error").and_then(|v| v.as_str()) == Some("remote ended") {
                // The loan ended, not the session: the server restored the
                // person's own account and minted a new cookie.
                return ApiError::RemoteEnded {
                    restored: parsed.get("restored").cloned().filter(|v| !v.is_null()),
                };
            }
            self.jar.clear(&self.base_url);
            self.set_owner(None);
            return ApiError::Unauthorized;
        }
        if let Some(code) = header_text(headers, NO_RETRY_HEADER) {
            let parsed: serde_json::Value = serde_json::from_str(body).unwrap_or_default();
            let message = parsed
                .get("error")
                .and_then(|v| v.as_str())
                .map(str::to_owned)
                .unwrap_or_else(|| format!("HTTP {status}"));
            let retry_in = parsed
                .get("retry_in")
                .and_then(|v| v.as_u64())
                .unwrap_or(0)
                .min(u64::from(u32::MAX)) as u32;
            return ApiError::Provider {
                status,
                code,
                message,
                retry_in,
            };
        }
        let retry_after =
            header_text(headers, RETRY_AFTER.as_str()).and_then(|value| value.parse::<u32>().ok());
        if status == 409 {
            // `neezer/webui` uses 409 for two different things, and the header
            // is what tells them apart: `_not_archived` ("nothing on disk yet, a
            // writer is at work") sets `Retry-After`, and every other 409 — a
            // playlist version that moved (`_playlist_conflict`), a track that
            // became available, a group that already exists, a finished file
            // asked for a `?start=` slice — does not. The first is a wait, the
            // second is a verdict: reading them the same way made a playlist
            // screen retry a stale order and called a real conflict "pas encore
            // prêt".
            return match retry_after {
                Some(retry_after) => ApiError::NotReady { retry_after },
                None => {
                    let parsed: serde_json::Value = serde_json::from_str(body).unwrap_or_default();
                    ApiError::Conflict {
                        message: parsed
                            .get("error")
                            .and_then(|v| v.as_str())
                            .map(str::to_owned)
                            .unwrap_or_else(|| format!("HTTP {status}")),
                        code: parsed
                            .get("code")
                            .and_then(|v| v.as_str())
                            .map(str::to_owned),
                        scope: parsed
                            .get("scope")
                            .and_then(|v| v.as_str())
                            .map(str::to_owned),
                        // Empty for the instant between two jobs: no name yet.
                        job: parsed
                            .get("job")
                            .and_then(|v| v.as_str())
                            .filter(|job| !job.is_empty())
                            .map(str::to_owned),
                    }
                }
            };
        }
        if lane.is_background()
            && matches!(status, 429 | 503)
            && let Some(retry_after) = retry_after
        {
            // `_admit_by_priority`, or a cold track queued at prefetch priority:
            // the server said when, exactly.
            return ApiError::Busy { retry_after };
        }
        let parsed: serde_json::Value = serde_json::from_str(body).unwrap_or_default();
        let message = parsed
            .get("error")
            .and_then(|v| v.as_str())
            .map(str::to_owned)
            .unwrap_or_else(|| {
                let text = body.trim();
                if text.is_empty() {
                    format!("HTTP {status}")
                } else if text.starts_with('<') {
                    // An HTML page (a proxy's or Flask's own 500/502 page): its
                    // markup is not a sentence, and a screen printed
                    // `<!doctype html>&#10;<html lang=en>…` as the cause
                    // (bughunt-native, run 46263095774). The status says it.
                    String::new()
                } else {
                    text.chars().take(200).collect()
                }
            });
        let code = parsed
            .get("code")
            .and_then(|v| v.as_str())
            .map(str::to_owned);
        // A throttle that is not for a background request (those are `Busy`):
        // the wait is kept, from the header or from the body.
        let retry_after = if matches!(status, 429 | 503) {
            retry_after.or_else(|| {
                // A full transcription queue says it as `retry_in`. That name
                // alone is not a wait to sit through: the import limit's is an
                // hour (`rate_limited`), and it stays a refusal.
                let named = parsed.get("retry_after").or_else(|| {
                    (code.as_deref() == Some("queue_full"))
                        .then(|| parsed.get("retry_in"))
                        .flatten()
                });
                let seconds = named?.as_f64()?;
                (seconds.is_finite() && seconds >= 0.0)
                    .then(|| seconds.ceil().min(f64::from(u32::MAX)) as u32)
            })
        } else {
            None
        };
        ApiError::Http {
            status,
            message,
            code,
            retry_after,
        }
    }
}

impl ApiBuilder {
    pub fn new(base: impl Into<String>) -> Self {
        Self {
            base: base.into(),
            cache: None,
            session: None,
            pin: None,
        }
    }

    /// The offline copy of cacheable GETs (`nz-cache`).
    pub fn cache(mut self, cache: Arc<dyn ResponseCache>) -> Self {
        self.cache = Some(cache);
        self
    }

    /// A cookie jar, for a test that wants its own.
    pub fn session(mut self, jar: Arc<SessionJar>) -> Self {
        self.session = Some(jar);
        self
    }

    /// Mirror the session to `path` (`$XDG_STATE_HOME/neezer/session.json` by
    /// default; the app passes the real one).
    pub fn session_file(mut self, path: impl Into<PathBuf>) -> Self {
        self.session = Some(Arc::new(SessionJar::at(path)));
        self
    }

    /// Install this client's trust-on-first-use pin (`Ssl.kt`'s model, SC3).
    ///
    /// `Some(leaf)` — the SHA-256 of the certificate the person accepted, as
    /// [`CertificateInfo::sha256`](crate::CertificateInfo::sha256) gave it (or
    /// [`parse_fingerprint`](crate::parse_fingerprint) read it back) — accepts
    /// the platform's own verdict **or** exactly that leaf for the configured
    /// origin, and nothing else; another leaf is
    /// [`ApiError::Certificate`] with `changed: true`.
    ///
    /// `None` installs the same verifier with no pin: the platform's verdict
    /// only, and a chain it refuses is [`ApiError::Certificate`] with
    /// `changed: false`, which is what the setup screen shows before anything
    /// has been pinned. That is the phone's app: it always asks, so a home
    /// server's self-signed certificate never looks like a dead link.
    ///
    /// **Not calling it at all keeps the client exactly as it was** — the
    /// desktop's case: no custom verifier, no extra TLS configuration, the
    /// platform's verdict and nothing else. The pin only ever ADDS one leaf for
    /// one host; it never relaxes another host and never removes a chain a real
    /// CA signed.
    pub fn pinned_leaf_sha256(mut self, pin: Option<[u8; 32]>) -> Self {
        self.pin = Some(pin);
        self
    }

    pub fn build(self) -> Result<Api, ApiError> {
        let base = self.base.trim_end_matches('/').to_owned();
        let base_url = reqwest::Url::parse(&base).map_err(|err| ApiError::Http {
            status: 0,
            message: format!("adresse du serveur invalide ({base}) : {err}"),
            code: None,
            retry_after: None,
        })?;
        let jar = match self.session {
            Some(jar) => jar,
            None => Arc::new(SessionJar::default_jar()),
        };
        // The pin, when one was asked for. Its host is the configured origin's:
        // the only place a pin may relieve, or blame, a certificate.
        let pin = self
            .pin
            .map(|leaf| PinState::new(leaf, base_url.host_str().unwrap_or_default().to_owned()));
        let mut http = reqwest::Client::builder()
            .user_agent(USER_AGENT)
            // On every request: `/ready` must describe what `/stream` will send.
            .default_headers(HeaderMap::from_iter([(
                reqwest::header::HeaderName::from_static(READS_HEADER),
                reqwest::header::HeaderValue::from_static(READS),
            )]))
            // The jar, scoped to the configured origin: a redirect to another
            // host carries no cookie, and no off-origin `Set-Cookie` reaches the
            // person's session file (`Net.kt`'s rule).
            .cookie_provider(Arc::new(OriginJar {
                jar: Arc::clone(&jar),
                origin: base_url.clone(),
            }))
            .connect_timeout(CONNECT_TIMEOUT)
            // reqwest 0.13's own defaults, spelled out because a mutation's
            // only bound is here (`DEAD_LINK`).
            .tcp_keepalive(KEEPALIVE)
            .tcp_keepalive_interval(KEEPALIVE)
            // The hops are followed by hand (`Api::attempt`), which is the only
            // way each one can be checked before a socket opens.
            .redirect(reqwest::redirect::Policy::none())
            // No client-wide timeout: an API answer is bounded per request
            // (`ANSWER_TIMEOUT`) while a stream must be allowed to run.
            ;
        #[cfg(any(target_os = "android", target_os = "linux"))]
        {
            http = http.tcp_user_timeout(DEAD_LINK);
        }
        if let Some(pin) = pin.as_ref() {
            http = http.use_preconfigured_tls(pinned_client_config(pin)?);
        }
        let http = http.build().map_err(|err| ApiError::Http {
            status: 0,
            message: format!("client HTTP impossible : {err}"),
            code: None,
            retry_after: None,
        })?;
        // The model hosts' client: the same timeouts, NO cookie jar (a neezer
        // session never leaves the server it belongs to), the redirects spelled
        // out, and `https_only` so a redirect cannot downgrade the transfer to
        // plaintext either.
        let external = pinned_client(true).map_err(|err| ApiError::Http {
            status: 0,
            message: format!("client HTTP impossible : {err}"),
            code: None,
            retry_after: None,
        })?;
        // The loopback one (`Api::bytes_url`): plaintext is allowed only to
        // this machine, and only the policy below can follow it.
        let external_plain = loopback_client().map_err(|err| ApiError::Http {
            status: 0,
            message: format!("client HTTP impossible : {err}"),
            code: None,
            retry_after: None,
        })?;
        let seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.subsec_nanos() as u64)
            .unwrap_or(0x5EED);
        let (online, _) = watch::channel(true);
        Ok(Api {
            base,
            base_url,
            http,
            external,
            external_plain,
            jar,
            gates: Arc::new(Gates::new()),
            cache: self.cache.unwrap_or_else(|| Arc::new(NoCache)),
            validators: Arc::default(),
            refreshing: Arc::default(),
            owner: Arc::new(RwLock::new(None)),
            online,
            caching: Arc::new(AtomicBool::new(true)),
            jitter: Arc::new(AtomicU64::new(seed | 1)),
            jitter_seed: seed,
            tag: TAG_NONE.to_owned(),
            stats: Arc::new(Stats::default()),
            pin,
        })
    }
}

fn is_network_failure(err: &reqwest::Error) -> bool {
    err.is_connect() || err.is_timeout() || err.is_request() || err.is_body()
}

/// Why [`send_off_caller`] has no response.
enum SendFailure {
    /// reqwest's own error, classified by the caller as it always was.
    Http(reqwest::Error),
    /// The runtime the send was spawned on is shutting down: no answer will come.
    Stopped,
}

impl SendFailure {
    /// The link stayed silent past [`CONNECT_TIMEOUT`] or [`DEAD_LINK`].
    fn is_timeout(&self) -> bool {
        matches!(self, SendFailure::Http(err) if err.is_timeout())
    }
}

/// Aborts the spawned send when the caller stops waiting for it (a screen that
/// went away, a cancelled coroutine), so a dropped request costs no bytes.
struct AbortOnDrop(tokio::task::JoinHandle<Result<reqwest::Response, reqwest::Error>>);

impl Drop for AbortOnDrop {
    fn drop(&mut self) {
        self.0.abort();
    }
}

/// `remote/wire.js#jsonBody`: from this size a published queue goes out gzipped.
const ZIP_FROM: usize = 16 * 1024;

/// The body as the player's publish sends it (`remote/wire.js#jsonBody`): a
/// 4 000-title queue on a phone's uplink. That ONE route inflates it at the server
/// (`remote.py#_read_json_body`); any other would read the bytes as broken JSON.
fn zipped(path: &str, body: &[u8]) -> Option<Vec<u8>> {
    use std::io::Write;
    if body.len() < ZIP_FROM || !path.starts_with("/remote/host/") {
        return None;
    }
    let mut out = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
    out.write_all(body).ok()?;
    out.finish().ok()
}

/// Sends `request` on a task of the ambient tokio runtime, never on the thread
/// that polls the caller's future.
///
/// **Why.** The connection is opened inside the send — DNS, TCP, the TLS
/// handshake and with it the certificate verifier — and an FFI `async fn`
/// (UniFFI's `async_runtime = "tokio"`) is polled on the FOREIGN caller's thread:
/// on Android, a Compose screen's coroutine, i.e. the MAIN thread. There the
/// platform verifier (`rustls-platform-verifier`, which asks
/// `org.rustls.platformverifier.CertificateVerifier` over JNI) checks revocation
/// by downloading the CA's CRL, Android's StrictMode refuses network I/O on the
/// main thread, and the verifier answers "not trusted": every system-trusted
/// server failed with « Hors ligne » / « certificat non accepté » while a pinned
/// one passed (the pin overrides the platform's verdict). Measured on v1.6.6's
/// release APK and on a debug build of the same tree, API 35: `GET /api/version`
/// to `valid-isrgrootx1.letsencrypt.org` failed from thread == pid, while the
/// same chain probed from `spawn_blocking` (`Api::probe_certificate`) was trusted.
/// A handshake on the main thread is also a frozen frame (rule 1) even when it
/// succeeds.
///
/// Outside a runtime (a plain executor in a test) the send runs where it is.
async fn send_off_caller(
    request: reqwest::RequestBuilder,
) -> Result<reqwest::Response, SendFailure> {
    let Ok(runtime) = tokio::runtime::Handle::try_current() else {
        return request.send().await.map_err(SendFailure::Http);
    };
    let mut task = AbortOnDrop(runtime.spawn(request.send()));
    match (&mut task.0).await {
        Ok(answer) => answer.map_err(SendFailure::Http),
        Err(join) if join.is_panic() => std::panic::resume_unwind(join.into_panic()),
        Err(_) => Err(SendFailure::Stopped),
    }
}

/// Where [`Api::upload_file`] writes its form: beside the file, so the copy
/// stays on the same disk (and in the app's own cache directory on a phone).
fn upload_wrapper_path(path: &Path) -> PathBuf {
    let mut name = path
        .file_name()
        .map(|name| name.to_os_string())
        .unwrap_or_default();
    name.push(".form");
    path.with_file_name(name)
}

/// One multipart upload: where it goes, under which field, and its frame.
#[derive(Clone, Copy)]
struct Form<'a> {
    route: &'a str,
    field: &'a str,
    file_name: &'a str,
    boundary: &'a str,
    /// `X-NS-Background` on the request (see [`Api::upload_file_asked`]).
    background: bool,
}

/// The bytes around the file of a one-part `multipart/form-data` body, as a
/// browser's `FormData` writes `fd.append(field, file)`: the name's quotes
/// become `%22` and its line breaks `%0A`/`%0D` (the HTML standard's escape),
/// so a hostile file name cannot close the header or add one. `field` is the
/// caller's own constant (`"files"`), never a person's text.
fn multipart_frame(boundary: &str, field: &str, file_name: &str) -> (Vec<u8>, Vec<u8>) {
    let escaped = file_name
        .replace('"', "%22")
        .replace('\r', "%0D")
        .replace('\n', "%0A");
    let head = format!(
        "--{boundary}\r\nContent-Disposition: form-data; name=\"{field}\"; filename=\"{escaped}\"\r\nContent-Type: application/octet-stream\r\n\r\n"
    );
    let tail = format!("\r\n--{boundary}--\r\n");
    (head.into_bytes(), tail.into_bytes())
}

/// The server refused this content to this account: no copy of it may be shown
/// again (`api.js#REFUSED`).
fn is_refusal(err: &ApiError) -> bool {
    matches!(
        err,
        ApiError::Unauthorized
            | ApiError::Http {
                status: 403 | 404,
                ..
            }
    )
}

/// A JSON document, by its first character (`api.js#looksJson`).
fn looks_json(body: &[u8]) -> bool {
    body.trim_ascii_start().first().is_some_and(|byte| {
        matches!(
            byte,
            b'[' | b'{' | b'"' | b'-' | b'0'..=b'9' | b't' | b'f' | b'n'
        )
    })
}

/// The SPA's `TRANSIENT` set: a restart, a cold worker.
fn is_transient(err: &ApiError) -> bool {
    match err {
        ApiError::Offline => true,
        ApiError::Http { status, .. } => matches!(status, 502..=504),
        _ => false,
    }
}

fn err_status(err: &ApiError) -> u16 {
    match err {
        ApiError::Provider { status, .. } | ApiError::Http { status, .. } => *status,
        _ => 0,
    }
}

fn header_text(headers: &HeaderMap, name: impl reqwest::header::AsHeaderName) -> Option<String> {
    headers
        .get(name)
        .and_then(|value| value.to_str().ok())
        .map(str::to_owned)
}

/// `/stream/<id>?q=&start=` — the SPA's `api.streamUrl` grammar, shared by the
/// request and by the URL the app hands to anything else ([`crate`]'s
/// `stream_url`).
pub(crate) fn stream_path(id: &TrackId, q: Quality, start: Option<f64>) -> String {
    let mut path = format!("/stream/{}", encode(id.as_str()));
    let mut pairs: Vec<String> = Vec::new();
    if let Some(wire) = q.wire() {
        pairs.push(format!("q={wire}"));
    }
    // The SPA's own threshold: below 50 ms the server would slice for nothing.
    if let Some(seconds) = start.filter(|seconds| *seconds > 0.05) {
        pairs.push(format!("start={seconds:.3}"));
    }
    if !pairs.is_empty() {
        path.push('?');
        path.push_str(&pairs.join("&"));
    }
    path
}

/// The quality every public page streams at (`SharedPlaylist.svelte#QUALITY`):
/// the phone-on-a-train compromise, whatever the listener's own settings.
pub const SHARED_QUALITY: &str = "OPUS_128";

/// `SharedPlaylist.svelte#streamUrl`, byte for byte: `?q=OPUS_128`, and
/// `&start=<s>` with two decimals for a seek past half a second (the page's own
/// threshold, not the library's 50 ms).
pub fn shared_stream_path(token: &str, mid: &str, start: Option<f64>) -> String {
    let mut path = format!(
        "/shared/playlist/{}/stream/{}?q={SHARED_QUALITY}",
        encode(token),
        encode(mid)
    );
    if let Some(seconds) = start.filter(|seconds| *seconds > 0.5) {
        path.push_str(&format!("&start={seconds:.2}"));
    }
    path
}

/// A path as a log line may carry it: the capability of a public route
/// (`/shared/<kind>/<token>/…`) is a credential whoever reads the log could
/// open, so it is written `{token}`.
pub(crate) fn loggable(path: &str) -> std::borrow::Cow<'_, str> {
    let Some(rest) = path.strip_prefix("/shared/") else {
        return std::borrow::Cow::Borrowed(path);
    };
    let Some((kind, after)) = rest.split_once('/') else {
        return std::borrow::Cow::Borrowed(path);
    };
    let tail = after.find(['/', '?']).map_or("", |at| &after[at..]);
    std::borrow::Cow::Owned(format!("/shared/{kind}/{{token}}{tail}"))
}

/// `SharedPlaylist.svelte#downloadUrl`: one title as a tagged MP3.
pub fn shared_download_path(token: &str, mid: &str) -> String {
    format!(
        "/shared/playlist/{}/download/{}",
        encode(token),
        encode(mid)
    )
}

/// `/stream/<id>/head` — the SPA's `api.streamHeadUrl` (no query: the head is
/// always Opus 64, whatever quality the title plays at).
pub(crate) fn stream_head_path(id: &TrackId) -> String {
    format!("/stream/{}/head", encode(id.as_str()))
}

/// `encodeURIComponent`, byte for byte: the SPA builds its paths with it, and a
/// style name with a space or an accent must land on the same route.
pub(crate) fn encode(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        match byte {
            b'A'..=b'Z'
            | b'a'..=b'z'
            | b'0'..=b'9'
            | b'-'
            | b'_'
            | b'.'
            | b'!'
            | b'~'
            | b'*'
            | b'\''
            | b'('
            | b')' => out.push(byte as char),
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A link's token is a credential: no debug line writes it.
    #[test]
    fn a_logged_path_never_carries_a_links_token() {
        let token = "AbCdEf0123456789xyz";
        assert_eq!(
            loggable(&shared_stream_path(token, "3000000", Some(164.96))),
            "/shared/playlist/{token}/stream/3000000?q=OPUS_128&start=164.96"
        );
        assert_eq!(
            loggable(&format!("/shared/playlist/{token}")),
            "/shared/playlist/{token}"
        );
        assert_eq!(
            loggable(&shared_download_path(token, "7")),
            "/shared/playlist/{token}/download/7"
        );
        assert_eq!(loggable("/playlists/pl-1"), "/playlists/pl-1");
        assert_eq!(loggable("/shared/"), "/shared/");
    }

    /// **The connection is opened off the thread that polls the request.**
    ///
    /// An FFI `async fn` is polled on the foreign caller's thread — Android's
    /// MAIN thread for a Compose screen — and the platform certificate verifier
    /// runs inside the connection's handshake, where StrictMode refuses its
    /// revocation download (v1.6.6: every system-trusted server answered
    /// « Hors ligne »). `Handle::block_on` from a plain thread polls exactly like
    /// that, and the DNS resolver is the connection's first step: it must run on
    /// a runtime worker. Run against the old `request.send().await` it records the
    /// test's own thread and fails.
    #[test]
    fn a_send_opens_its_connection_off_the_polling_thread() {
        use std::io::{Read as _, Write as _};
        use std::sync::Mutex;
        use std::thread::ThreadId;

        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
        let address = listener.local_addr().expect("address");
        let server = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().expect("accept");
            let mut request = [0u8; 1024];
            let _ = socket.read(&mut request);
            socket
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
                .expect("answer");
        });

        struct Recording {
            threads: Arc<Mutex<Vec<ThreadId>>>,
            address: std::net::SocketAddr,
        }
        impl reqwest::dns::Resolve for Recording {
            fn resolve(&self, _name: reqwest::dns::Name) -> reqwest::dns::Resolving {
                self.threads
                    .lock()
                    .unwrap()
                    .push(std::thread::current().id());
                let address = self.address;
                Box::pin(
                    async move { Ok(Box::new(std::iter::once(address)) as reqwest::dns::Addrs) },
                )
            }
        }
        let threads = Arc::new(Mutex::new(Vec::new()));
        let client = reqwest::Client::builder()
            .dns_resolver(Recording {
                threads: Arc::clone(&threads),
                address,
            })
            .build()
            .expect("client");
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .expect("runtime");

        let caller = std::thread::current().id();
        let request = client.get(format!("http://neezer.test:{}/", address.port()));
        let response = match runtime.handle().block_on(send_off_caller(request)) {
            Ok(response) => response,
            Err(SendFailure::Http(error)) => panic!("the send failed: {error}"),
            Err(SendFailure::Stopped) => panic!("the runtime stopped"),
        };
        assert_eq!(response.status().as_u16(), 200);
        server.join().expect("the server thread");

        let threads = threads.lock().unwrap();
        assert_eq!(threads.len(), 1, "one resolution for one connection");
        assert_ne!(
            threads[0], caller,
            "the connection (and its TLS verifier) ran on the thread that polls the caller"
        );
    }

    #[test]
    fn a_base_url_must_parse_and_keeps_its_root() {
        let api = Api::new("http://127.0.0.1:5000/").expect("a valid base");
        assert_eq!(api.base_url(), "http://127.0.0.1:5000");
        assert_eq!(api.url("/me"), "http://127.0.0.1:5000/api/me");
        assert!(Api::new("not a url").is_err());
    }

    /// The paths the SPA builds with `encodeURIComponent`, checked against its
    /// output for the same inputs (a genre with a space, an id with a slash).
    #[test]
    fn the_path_encoder_matches_encode_uri_component() {
        assert_eq!(encode("Techno"), "Techno");
        assert_eq!(encode("Rap FR"), "Rap%20FR");
        assert_eq!(encode("Électro"), "%C3%89lectro");
        assert_eq!(encode("a/b?c=d&e"), "a%2Fb%3Fc%3Dd%26e");
        assert_eq!(encode("-_.!~*'()"), "-_.!~*'()");
    }

    #[test]
    fn the_client_state_starts_online_with_no_owner_and_no_cache() {
        let api = Api::new("http://127.0.0.1:5000").unwrap();
        assert!(api.is_online());
        assert_eq!(api.owner(), None);
        assert!(*api.online().borrow());
        api.set_online(false);
        assert!(!api.is_online());
        api.set_owner(Some("u1".into()));
        assert_eq!(api.owner().as_deref(), Some("u1"));
        // The Bulk cap follows the stream, never a client's own idea of urgency.
        assert_eq!(bulk_cap_from_stream(Some(800_000)), Some(200_000));
    }

    // --- `download_url_to`: v1.6.0's model downloads were 404s ----------------
    //
    // A loopback server cannot serve HTTPS (that would need a certificate
    // fixture and a second crypto provider), so the wire tests drive
    // `download_from` with `pinned_client(false)` — the PRODUCTION pinned client
    // with only `https_only` off — and the refusals `download_url_to` itself
    // enforces are asserted on their own. `pinned_client(true)` is what
    // `ApiBuilder::build` installs, and one test below proves it refuses
    // plaintext.

    /// One answer of the throwaway server below, plus what the client sent.
    struct Hop {
        status: u16,
        location: Option<&'static str>,
        body: Vec<u8>,
    }

    /// One request the server saw: its target, and its headers lower-cased.
    struct Seen {
        target: String,
        headers: String,
    }

    impl Seen {
        fn header(&self, name: &str) -> Option<&str> {
            self.headers
                .lines()
                .find_map(|line| line.strip_prefix(&format!("{name}:")))
                .map(str::trim)
        }
    }

    /// A local HTTP server that answers `script` in order, one connection per
    /// answer (`Connection: close`), and sends back every request it saw. No port
    /// is assumed and nothing leaves the loopback.
    fn local_server(
        script: Vec<Hop>,
    ) -> (
        String,
        std::sync::mpsc::Receiver<Seen>,
        std::thread::JoinHandle<()>,
    ) {
        use std::io::{Read as _, Write as _};

        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind loopback");
        let address = listener.local_addr().expect("address");
        let (sender, seen) = std::sync::mpsc::channel();
        let handle = std::thread::spawn(move || {
            for hop in script {
                let Ok((mut stream, _)) = listener.accept() else {
                    return;
                };
                let mut head = Vec::new();
                let mut byte = [0u8; 1];
                while !head.ends_with(b"\r\n\r\n") {
                    match stream.read(&mut byte) {
                        Ok(0) | Err(_) => break,
                        Ok(_) => head.push(byte[0]),
                    }
                }
                let text = String::from_utf8_lossy(&head).into_owned();
                let target = text
                    .lines()
                    .next()
                    .unwrap_or_default()
                    .split_whitespace()
                    .nth(1)
                    .unwrap_or_default()
                    .to_owned();
                let _ = sender.send(Seen {
                    target,
                    headers: text.to_lowercase(),
                });
                let mut answer = format!(
                    "HTTP/1.1 {} X\r\nContent-Length: {}\r\nConnection: close\r\n",
                    hop.status,
                    hop.body.len()
                );
                if let Some(location) = hop.location {
                    answer.push_str(&format!("Location: {location}\r\n"));
                }
                answer.push_str("\r\n");
                let _ = stream.write_all(answer.as_bytes());
                let _ = stream.write_all(&hop.body);
            }
        });
        (format!("http://{address}"), seen, handle)
    }

    fn scratch(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("nz-api-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    /// `download_from` with the pinned client on a loopback (plaintext) server.
    async fn pinned_get(
        api: &Api,
        url: &str,
        destination: &Path,
    ) -> Result<DownloadReport, ApiError> {
        api.download_from(
            Target {
                http: &pinned_client(false).expect("the test client"),
                api: false,
                announce: false,
            },
            url.to_owned(),
            Lane::User,
            destination,
            |_, _| {},
            &AtomicBool::new(false),
        )
        .await
    }

    /// v1.6.0's bug, pinned: `download_to` builds `{base}/api{path}`, so a caller
    /// that handed it an absolute URL asked the NEZER SERVER for
    /// `/apihttps://huggingface.co/…` — a 404 on every whisper model in Réglages
    /// → Transcription locale. The pinned path asks the URL as it is, and follows
    /// the `302` the host answers with (that is how Hugging Face serves these
    /// files).
    #[tokio::test]
    async fn an_absolute_url_is_requested_as_it_is_and_its_redirect_is_followed() {
        let body = b"ggml-tiny model bytes".to_vec();
        let (base, seen, server) = local_server(vec![
            Hop {
                status: 302,
                location: Some("/cdn/ggml-tiny.bin?sig=1"),
                body: Vec::new(),
            },
            Hop {
                status: 200,
                location: None,
                body: body.clone(),
            },
        ]);
        let api = Api::new(&base).expect("a client");
        let dir = scratch("download");
        let destination = dir.join("ggml-tiny.bin");
        let url = format!("{base}/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin");
        let report = pinned_get(&api, &url, &destination)
            .await
            .expect("the redirect chain is followed to the body");
        assert_eq!(report.bytes, body.len() as u64);
        assert_eq!(std::fs::read(&destination).expect("the file"), body);
        assert_eq!(
            seen.recv().expect("the first request").target,
            "/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin",
            "the URL is used as it is: prefixed with /api it was a 404 on the neezer server"
        );
        assert_eq!(
            seen.recv().expect("the redirected request").target,
            "/cdn/ggml-tiny.bin?sig=1"
        );
        server.join().expect("the server thread");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// **Guardrail**: no Neezer session reaches a pinned host, before or after a
    /// redirect. The jar holds a cookie for the very origin being downloaded
    /// from, and the pinned client still sends none — while the API client, with
    /// the same jar and the same URL, does: the positive control that proves this
    /// test would catch a regression.
    #[tokio::test]
    async fn no_session_reaches_a_pinned_host_even_after_a_redirect() {
        use reqwest::cookie::CookieStore;

        let body = b"model bytes".to_vec();
        let (base, seen, server) = local_server(vec![
            Hop {
                status: 302,
                location: Some("/cdn/model.bin"),
                body: Vec::new(),
            },
            Hop {
                status: 200,
                location: None,
                body: body.clone(),
            },
            // The control: the API client asking the same origin.
            Hop {
                status: 200,
                location: None,
                body: Vec::new(),
            },
        ]);
        let jar = Arc::new(SessionJar::in_memory());
        let api = Api::builder(&base)
            .session(Arc::clone(&jar))
            .build()
            .expect("a client");
        // The session cookie the server would have set, for THIS origin.
        let value = reqwest::header::HeaderValue::from_static("session=topsecret; Path=/");
        let mut headers = std::iter::once(&value);
        let origin = reqwest::Url::parse(&base).expect("origin");
        jar.set_cookies(&mut headers, &origin);
        assert_eq!(
            CookieStore::cookies(&*jar, &origin)
                .expect("a cookie")
                .to_str()
                .expect("ascii"),
            "session=topsecret"
        );

        let dir = scratch("nocookie");
        let destination = dir.join("model.bin");
        pinned_get(&api, &format!("{base}/model.bin"), &destination)
            .await
            .expect("a complete download");
        for hop in ["the first hop", "the redirected hop"] {
            let request = seen.recv().expect(hop);
            assert!(
                request.header("cookie").is_none(),
                "{hop} carried a session cookie: {:?}",
                request.headers
            );
            assert!(
                request.header("authorization").is_none(),
                "{hop} carried an authorization header"
            );
            assert!(
                request.header("x-ns-background").is_none(),
                "{hop} carried a neezer server header to a third party"
            );
        }
        // The control: the SAME jar, through the API's own client, does send it —
        // so the assertions above are about the pinned client, not about a jar
        // that never held a cookie.
        api.http
            .get(format!("{base}/control"))
            .send()
            .await
            .expect("the control request");
        let control = seen.recv().expect("the control request");
        assert_eq!(
            control.header("cookie"),
            Some("session=topsecret"),
            "the control proves the cookie would be visible if it were sent"
        );
        server.join().expect("the server thread");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// **Guardrail**: HTTPS only, and nothing that is not a plain pinned URL. A
    /// `http`, `file`, `ftp` or relative address, or one carrying credentials, is
    /// refused before a byte moves; the production client refuses plaintext on
    /// its own too, so a redirect cannot downgrade either.
    #[tokio::test]
    async fn a_pinned_url_must_be_https_and_free_of_credentials() {
        let api = Api::new("http://127.0.0.1:1").expect("a client");
        let dir = scratch("schemes");
        for bad in [
            "http://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin",
            "file:///etc/passwd",
            "ftp://huggingface.co/x.bin",
            "/ggerganov/x.bin",
            "https://user:secret@huggingface.co/x.bin",
            "not a url",
        ] {
            let refused = api
                .download_url_to(
                    Lane::User,
                    bad,
                    &dir.join("x.bin"),
                    |_, _| {},
                    &AtomicBool::new(false),
                )
                .await;
            assert!(refused.is_err(), "{bad} must be refused");
            assert!(
                !dir.join("x.bin").exists() && !dir.join("x.bin.part").exists(),
                "{bad} wrote a file"
            );
        }
        // The client the production path uses refuses plaintext by itself.
        let client = pinned_client(true).expect("the pinned client");
        let plain = client.get("http://127.0.0.1:1/x.bin").send().await;
        assert!(
            plain.is_err(),
            "`https_only` must refuse a plaintext request"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// A refused model host says its status and leaves nothing behind — and a
    /// third-party status is never the neezer session's: a `401` from a model
    /// host must not clear the cookie jar and log the person out.
    #[tokio::test]
    async fn a_pinned_host_refusal_is_a_plain_status_and_keeps_the_session() {
        let (base, _seen, server) = local_server(vec![
            Hop {
                status: 404,
                location: None,
                body: b"Entry not found".to_vec(),
            },
            Hop {
                status: 401,
                location: None,
                body: b"unauthorized".to_vec(),
            },
        ]);
        let api = Api::new(&base).expect("a client");
        api.set_owner(Some("u1".to_owned()));
        let dir = scratch("refused");
        let destination = dir.join("ggml-gone.bin");
        let error = pinned_get(&api, &format!("{base}/ggml-gone.bin"), &destination)
            .await
            .expect_err("404");
        match error {
            ApiError::Http {
                status, message, ..
            } => {
                assert_eq!(status, 404);
                assert!(message.contains("Entry not found"), "{message}");
            }
            other => panic!("a third-party 404 is a plain HTTP failure: {other:?}"),
        }
        assert!(
            !destination.exists() && !dir.join("ggml-gone.bin.part").exists(),
            "a refused download writes nothing"
        );
        let unauthorized = pinned_get(&api, &format!("{base}/x.bin"), &dir.join("x.bin"))
            .await
            .expect_err("401");
        assert!(
            matches!(unauthorized, ApiError::Http { status: 401, .. }),
            "{unauthorized:?}"
        );
        assert_eq!(
            api.owner().as_deref(),
            Some("u1"),
            "the session is untouched"
        );
        assert!(api.is_online(), "a third-party failure is not our server");
        server.join().expect("the server thread");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// DESKCRATES02-06 / MOBILERS01-I: a download whose future is DROPPED in the
    /// middle of the body (a screen closed, a task aborted) used to leave
    /// `<destination>.part` behind for ever. The server below sends ten bytes of
    /// a thousand and then holds the connection open; the future is dropped once
    /// the first chunk is on disk.
    #[tokio::test]
    async fn a_dropped_download_leaves_no_part_file() {
        use std::io::{Read as _, Write as _};

        let listener = std::net::TcpListener::bind("127.0.0.1:0").expect("bind loopback");
        let base = format!("http://{}", listener.local_addr().expect("address"));
        let (release, hold) = std::sync::mpsc::channel::<()>();
        let server = std::thread::spawn(move || {
            let Ok((mut stream, _)) = listener.accept() else {
                return;
            };
            let mut head = Vec::new();
            let mut byte = [0u8; 1];
            while !head.ends_with(b"\r\n\r\n") {
                match stream.read(&mut byte) {
                    Ok(0) | Err(_) => break,
                    Ok(_) => head.push(byte[0]),
                }
            }
            let _ = stream
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 1000\r\nConnection: close\r\n\r\n");
            let _ = stream.write_all(&[7u8; 10]);
            let _ = stream.flush();
            let _ = hold.recv();
        });
        let api = Api::new(&base).expect("a client");
        let dir = scratch("dropped");
        std::fs::create_dir_all(&dir).expect("a directory");
        let destination = dir.join("model.bin");
        let (first, mut got_first) = tokio::sync::mpsc::unbounded_channel::<u64>();
        let client = pinned_client(false).expect("the test client");
        let cancel = AtomicBool::new(false);
        let download = api.download_from(
            Target {
                http: &client,
                api: false,
                announce: false,
            },
            format!("{base}/model.bin"),
            Lane::User,
            &destination,
            |written, _| {
                let _ = first.send(written);
            },
            &cancel,
        );
        tokio::select! {
            _ = download => panic!("the body never ends: the download cannot finish"),
            written = got_first.recv() => assert_eq!(written, Some(10)),
        }
        // The future is dropped by the end of the select: nothing may remain.
        assert!(!destination.exists());
        assert!(
            !dir.join("model.bin.part").exists(),
            "a dropped download left its .part file"
        );
        let _ = release.send(());
        server.join().expect("the server thread");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// A deletion already running names its job, which the caller follows; an
    /// older server names none, and the empty name of the instant between the
    /// refusal and the job's birth is none either.
    #[test]
    fn a_conflict_names_the_job_already_at_work() {
        let api = Api::new("http://127.0.0.1:1").expect("a client");
        let job = |body: &str| match api.classify(409, &HeaderMap::new(), body, Lane::User) {
            ApiError::Conflict { job, .. } => job,
            other => panic!("a 409 with no wait is a Conflict: {other:?}"),
        };
        assert_eq!(
            job(r#"{"error":"a deletion is already running","job":"4f1c"}"#),
            Some("4f1c".to_owned())
        );
        for unnamed in [r#"{"error":"busy","job":""}"#, r#"{"error":"busy"}"#, ""] {
            assert_eq!(job(unnamed), None, "{unnamed}");
        }
    }

    /// MOBILERS02-03: a `429`/`503` on the person's own lane keeps the wait the
    /// server named — the `Retry-After` header first, else the body's
    /// `retry_after` (`webui/explorer.py`) — so a caller can wait as told.
    #[test]
    fn a_throttled_answer_keeps_the_wait_it_was_told() {
        let api = Api::new("http://127.0.0.1:1").expect("a client");
        let none = HeaderMap::new();
        let mut header = HeaderMap::new();
        header.insert(RETRY_AFTER, "12".parse().expect("a header value"));
        let wait = |status: u16, headers: &HeaderMap, body: &str| match api.classify(
            status,
            headers,
            body,
            Lane::User,
        ) {
            ApiError::Http {
                status: got,
                retry_after,
                ..
            } => {
                assert_eq!(got, status);
                retry_after
            }
            other => panic!("a user-lane throttle stays an Http failure: {other:?}"),
        };
        assert_eq!(wait(503, &header, ""), Some(12), "the header");
        assert_eq!(wait(429, &header, "{\"retry_after\": 3}"), Some(12));
        assert_eq!(
            wait(429, &none, "{\"error\":\"slow\",\"retry_after\":7}"),
            Some(7),
            "the body, when there is no header"
        );
        assert_eq!(wait(429, &none, "{\"retry_after\":2.2}"), Some(3));
        assert_eq!(wait(503, &none, ""), None, "nothing said, nothing kept");
        assert_eq!(
            wait(503, &none, r#"{"code":"queue_full","retry_in":60}"#),
            Some(60),
            "a full transcription queue names its wait `retry_in`"
        );
        assert_eq!(
            wait(429, &none, r#"{"code":"rate_limited","retry_in":3600}"#),
            None,
            "the import limit's hour is a refusal, not a wait"
        );
        assert_eq!(
            wait(500, &header, ""),
            None,
            "only a throttle carries a wait"
        );
    }
}
