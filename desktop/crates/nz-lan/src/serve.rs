//! The responder: answering a peer's `Inventory`, `Sets`, `Meta`, `Cover` and
//! `Fetch`, within that peer's [`Scope`] and within this device's own serve limits
//! (docs/agents/lan-nodes.md, *Rule 1 on the LAN*).
//!
//! **LN4 filled it.** Serving a peer is BACKGROUND work for this device (rule 1):
//! at most [`ServeLimits::default`]'s two `Play`, one `Prefetch` and one `Bulk`
//! transfer at once across all peers, a `Bulk` serve waits on this node's own
//! [`nz_api::lanes::Gates`] so it never slows what the person is listening to, and
//! a request beyond those limits is answered `Busy { retry_in_ms }` rather than
//! queued for ever. Reads go in 64 KiB chunks.
//!
//! Every handler takes `&Scope`: there is no handler without it, and an out-of-
//! scope request is answered by `Answer::absent()` — the ONE function that builds
//! `Response::NotFound` — so a friend cannot tell an unshared track from a track
//! this node does not have (T7, compared byte for byte in `tests/serve.rs`).
//!
//! # `handle` and `answer`
//!
//! [`Server::handle`] is the whole request: the answer, then the bytes, then the
//! slot. [`Server::answer`] is the decision alone (head + body, no transport), so a
//! test drives every scope and every limit without a QUIC connection — LN4's tests
//! build no `Incoming` at all, and LN6's transport feeds the same function.

use std::io::SeekFrom;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::Duration;

use tokio::io::{AsyncRead, AsyncSeekExt, ReadBuf};
use tokio::time::Instant;
use tracing::debug;

use crate::index::Index;
use crate::proto;
use crate::scope::Scope;
use crate::transport::Incoming;
use crate::turn::{SILENT, step_aside};
use crate::types::{LanError, Urgency};

/// How long a requester is told to wait when this device serves what it will.
///
/// Two seconds, not a spin's worth: a peer that answers `Busy` waits exactly this,
/// asks again if the track is still wanted, and a long transfer therefore costs
/// one request per two seconds rather than a storm (rule 3).
pub const BUSY_RETRY_MS: u32 = 2_000;

/// How much one read of a served file takes (the note's 64 KiB).
pub const CHUNK_BYTES: usize = 64 * 1024;

/// How long a `Bulk` serve stays silent after a `Play` serve read its file.
///
/// Both leave by the same link, disk and thread. A tapped track is asked for in
/// one burst, then a chunk every half second or more once the player is ahead: the
/// download waits out the burst and fits in the gaps (rule 1).
const PLAY_QUIET: Duration = Duration::from_millis(100);

/// How many transfers one device serves at once, per urgency.
///
/// Two `Play` (two of the person's own devices can tap a track at the same moment)
/// and one each of the rest: a third simultaneous `Play` gets `Busy`, which the
/// requester honours exactly.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ServeLimits {
    pub play: usize,
    pub prefetch: usize,
    pub bulk: usize,
}

impl Default for ServeLimits {
    fn default() -> Self {
        ServeLimits {
            play: 2,
            prefetch: 1,
            bulk: 1,
        }
    }
}

/// The transfers being served right now, per urgency.
#[derive(Debug, Default)]
struct Counts {
    play: AtomicUsize,
    prefetch: AtomicUsize,
    bulk: AtomicUsize,
    /// When a `Play` serve last read its file.
    played_at: Mutex<Option<Instant>>,
    /// When a `Bulk` serve last read its file.
    bulk_at: Mutex<Option<Instant>>,
    /// A `Bulk` serve waits for this device's own person, not for its requester.
    bulk_waits: AtomicBool,
}

impl Counts {
    fn take<'a>(&'a self, urgency: Urgency, limits: &ServeLimits) -> Option<Slot<'a>> {
        let (counter, cap) = match urgency {
            Urgency::Play => (&self.play, limits.play),
            Urgency::Prefetch => (&self.prefetch, limits.prefetch),
            Urgency::Bulk => (&self.bulk, limits.bulk),
        };
        let mut current = counter.load(Ordering::Relaxed);
        loop {
            if current >= cap {
                return None;
            }
            match counter.compare_exchange_weak(
                current,
                current + 1,
                Ordering::AcqRel,
                Ordering::Relaxed,
            ) {
                Ok(_) => {
                    return Some(Slot {
                        counts: self,
                        urgency,
                    });
                }
                Err(seen) => current = seen,
            }
        }
    }

    fn release(&self, urgency: Urgency) {
        let counter = match urgency {
            Urgency::Play => &self.play,
            Urgency::Prefetch => &self.prefetch,
            Urgency::Bulk => &self.bulk,
        };
        counter.fetch_sub(1, Ordering::AcqRel);
    }

    fn played(&self) {
        *self.played_at.lock().unwrap_or_else(|e| e.into_inner()) = Some(Instant::now());
    }

    /// Whether a `Bulk` serve still gets somewhere: a chunk read within `last`, or
    /// one it holds back itself.
    fn bulk_moves(&self, last: Duration) -> bool {
        let read = *self.bulk_at.lock().unwrap_or_else(|e| e.into_inner());
        self.bulk_waits.load(Ordering::Acquire) || read.is_some_and(|at| at.elapsed() < last)
    }

    /// When a `Bulk` serve may go on: `None` when no `Play` serve is moving.
    fn quiet_at(&self) -> Option<Instant> {
        if self.play.load(Ordering::Acquire) == 0 {
            return None;
        }
        let played = (*self.played_at.lock().unwrap_or_else(|e| e.into_inner()))?;
        Some(played + PLAY_QUIET).filter(|quiet| *quiet > Instant::now())
    }

    fn read(&self) -> (usize, usize, usize) {
        (
            self.play.load(Ordering::Relaxed),
            self.prefetch.load(Ordering::Relaxed),
            self.bulk.load(Ordering::Relaxed),
        )
    }
}

/// One transfer's slot: dropping it frees the count.
struct Slot<'a> {
    counts: &'a Counts,
    urgency: Urgency,
}

impl Drop for Slot<'_> {
    fn drop(&mut self) {
        self.counts.release(self.urgency);
    }
}

/// The responder: the local index, the gates it yields to, and the serve counts.
#[derive(Clone)]
pub struct Server {
    index: Index,
    gates: Arc<nz_api::lanes::Gates>,
    limits: ServeLimits,
    counts: Arc<Counts>,
}

impl std::fmt::Debug for Server {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Server")
            .field("limits", &self.limits)
            .field("counts", &self.counts.read())
            .field("index", &self.index)
            .finish()
    }
}

/// One request's answer: the head frame, the bytes that follow it, and the two
/// permits (a serve slot, a `Bulk` lane) held until the bytes are written.
pub struct Answer<'a> {
    pub head: proto::Response,
    pub body: Option<Box<dyn AsyncRead + Unpin + Send>>,
    /// The serve count, held while the transfer runs. `Option` because an answer
    /// that is not a transfer (`Ping`, a `NotFound`) takes none.
    slot: Option<Slot<'a>>,
    /// The `Bulk` lane, held while a background transfer writes. A `Play` or
    /// `Prefetch` serve takes none: those are never slowed down.
    lane: Option<nz_api::lanes::LaneGuard<'a>>,
}

impl Answer<'_> {
    /// A small answer with no body and no transfer slot.
    fn short(head: proto::Response) -> Answer<'static> {
        Answer {
            head,
            body: None,
            slot: None,
            lane: None,
        }
    }

    /// The refusal: **one** function, so "this track is not here", "this track is
    /// not shared with you", "the offset is past the end" and "the file changed"
    /// all produce the same bytes. A friend must not learn anything from the
    /// difference (T7).
    pub fn absent() -> Answer<'static> {
        Answer::short(proto::Response::NotFound)
    }

    /// How many body bytes follow, `0` for an answer without a body.
    pub fn has_body(&self) -> bool {
        self.body.is_some()
    }
}

impl Server {
    /// A responder over `index`, sharing this device's `gates` (the SAME
    /// `nz-api` gates the app's own requests take, so one Bulk slot covers server
    /// and LAN), with `limits` as its own serve budget.
    pub fn new(index: Index, gates: Arc<nz_api::lanes::Gates>, limits: ServeLimits) -> Server {
        Server {
            index,
            gates,
            limits,
            counts: Arc::new(Counts::default()),
        }
    }

    /// Answers one request, and answers the number of body bytes written.
    ///
    /// A request that hits a limit answers `Busy` and writes no body; one this
    /// peer may not see answers the same `NotFound` an absent file does.
    pub async fn handle(&self, scope: &Scope, incoming: Incoming) -> Result<u64, LanError> {
        let request = incoming.request.clone();
        // A `Bulk` answer can wait long for this device's own person, holding the
        // one Bulk slot: a peer that gave up meanwhile frees it at once, or its
        // next request would be told `Busy` because of the one it abandoned.
        let Answer {
            head,
            body,
            slot,
            mut lane,
        } = tokio::select! {
            answer = self.answer(scope, &request) => answer,
            () = incoming.abandoned() => return Err(LanError::PeerGone),
        };
        let mut sending = std::pin::pin!(incoming.respond(head, body));
        // A requester that reads nothing keeps its slot, not this device's downloads.
        let written = loop {
            if lane.is_none() {
                break sending.await;
            }
            match tokio::time::timeout(SILENT, &mut sending).await {
                Ok(written) => break written,
                Err(_) if self.counts.bulk_moves(SILENT) => {}
                Err(_) => lane = None,
            }
        };
        // The permits live until the bytes are written, and not one statement
        // longer: a peer that hangs up frees its slot here too.
        drop(slot);
        drop(lane);
        written
    }

    /// The decision alone: what this request is answered with, and the bytes that
    /// follow.
    ///
    /// Split from [`Server::handle`] so every scope and every limit is testable
    /// without a transport: LN4's tests build no `Incoming`.
    pub async fn answer<'a>(&'a self, scope: &Scope, request: &proto::Request) -> Answer<'a> {
        match request {
            proto::Request::Ping => Answer::short(proto::Response::Pong),
            proto::Request::Inventory { since, page } => {
                Answer::short(self.index.inventory(scope, *since, *page))
            }
            proto::Request::Sets { page } => Answer::short(self.index.sets(scope, *page)),
            proto::Request::Meta { tracks } => Answer::short(self.index.meta(scope, tracks)),
            proto::Request::Cover { url } => self.cover(scope, url).await,
            proto::Request::Fetch {
                track,
                quality,
                from,
                expect,
                urgency,
            } => {
                self.fetch(scope, track, *quality, *from, expect.as_ref(), *urgency)
                    .await
            }
        }
    }

    /// How many transfers are being served right now: `(play, prefetch, bulk)`.
    /// The screens show it and the tests count it; nothing else reads it.
    pub fn counts(&self) -> (usize, usize, usize) {
        self.counts.read()
    }

    /// Answers `Cover`: the file, or the refusal.
    async fn cover<'a>(&'a self, scope: &Scope, url: &str) -> Answer<'a> {
        // The index validates the URL's shape AND checks that a track in `scope`
        // references it; a URL outside the scope never reaches the cover store.
        let Some(path) = self.index.cover(scope, url) else {
            return Answer::absent();
        };
        let file = match tokio::fs::File::open(&path).await {
            Ok(file) => file,
            // The LRU may have taken it between the row and the open: an absent
            // cover, never an error a peer can tell apart from an unshared one.
            Err(error) => {
                debug!(%error, "a cached cover vanished between its row and its open");
                return Answer::absent();
            }
        };
        let Ok(meta) = file.metadata().await else {
            return Answer::absent();
        };
        let Ok(len) = u32::try_from(meta.len()) else {
            return Answer::absent();
        };
        Answer {
            head: proto::Response::Cover {
                mime: mime_of(&path).to_owned(),
                len,
            },
            body: Some(Box::new(file)),
            slot: None,
            lane: None,
        }
    }

    /// Answers `Fetch`: the file from `from`, or the refusal.
    async fn fetch<'a>(
        &'a self,
        scope: &Scope,
        track: &str,
        quality: proto::WireQuality,
        from: u64,
        expect: Option<&proto::FileTag>,
        urgency: Urgency,
    ) -> Answer<'a> {
        // Scope first, and the same `absent()` at the end whatever fails: the
        // refusal must not encode WHY (T7).
        if !scope.allows(track) {
            return Answer::absent();
        }
        // Then the serve budget: a third simultaneous `Play` is told to come back,
        // never queued behind a transfer that may last minutes (rule 1 on THIS
        // device's resources).
        let Some(slot) = self.counts.take(urgency, &self.limits) else {
            return Answer::short(proto::Response::Busy {
                retry_in_ms: BUSY_RETRY_MS,
            });
        };
        // The asked-for quality, or the best copy this node has (the answer names
        // what it serves, which is what makes that honest).
        let wanted = nz_api::Quality::from(quality);
        let Some(local) = self
            .index
            .local(track, wanted)
            .or_else(|| self.index.best_local(track))
        else {
            return Answer::absent();
        };
        if from > local.len {
            return Answer::absent();
        }
        // A resume must land on the SAME file: `expect` names it. Without a tag
        // (hashing has not run yet) a resume cannot be honoured — a wrong file is
        // worse than a restart — but a fetch from 0 can.
        if let Some(expect) = expect {
            let matches = local.tag.as_ref().is_some_and(|tag| {
                tag.len == expect.len && tag.sha256.eq_ignore_ascii_case(&expect.sha256)
            });
            if !matches && (from > 0 || local.tag.is_some()) {
                return Answer::absent();
            }
        }

        let mut file = match tokio::fs::File::open(&local.path).await {
            Ok(file) => file,
            // The play cache evicts and a download can be removed between the
            // inventory and the fetch: `NotFound`, never an error (the pitfall the
            // note names).
            Err(error) => {
                debug!(%error, "a listed file vanished between the index and its open");
                return Answer::absent();
            }
        };
        if let Err(error) = file.seek(SeekFrom::Start(from)).await {
            debug!(%error, "a served file could not be seeked");
            return Answer::absent();
        }

        // A background transfer waits for the person: this is the one await that
        // can be long, and the slot above is already counted, so a second `Bulk`
        // request is answered `Busy` instead of piling up.
        let lane = match urgency {
            Urgency::Bulk => Some(self.gates.acquire(nz_api::lanes::Lane::Bulk).await),
            Urgency::Play | Urgency::Prefetch => None,
        };
        let body = ServedBody {
            file,
            remaining: local.len - from,
            gates: matches!(urgency, Urgency::Bulk).then(|| Arc::clone(&self.gates)),
            tapped: matches!(urgency, Urgency::Play),
            counts: Arc::clone(&self.counts),
            paid: 0,
            wait: None,
        };
        Answer {
            head: proto::Response::FetchOk {
                len: local.len,
                tag: local.tag.clone(),
                // What is SERVED, which is the asked-for quality unless this node
                // had to fall back: the requester records this
                // (`ByteStream::quality`, LN5) and must not be told the wrong one.
                quality: proto::WireQuality::from(local.quality),
            },
            body: Some(Box::new(body)),
            slot: Some(slot),
            lane,
        }
    }
}

/// The bytes of a served file: 64 KiB reads, and — for a `Bulk` serve only — the
/// same token bucket the server's own downloads take, so a playlist pulled from
/// this device yields to the track the person is listening to (rule 1).
struct ServedBody {
    file: tokio::fs::File,
    remaining: u64,
    /// `Some` for a `Bulk` serve, `None` for a `Play`/`Prefetch` one: a tapped
    /// track is never paced.
    gates: Option<Arc<nz_api::lanes::Gates>>,
    /// A `Play` serve: its reads hold the `Bulk` ones back ([`PLAY_QUIET`]).
    tapped: bool,
    counts: Arc<Counts>,
    /// Bytes already paid to the bucket and not read yet. A share is paid ONCE:
    /// the wait that ends, or a file read that is not ready, comes back to this
    /// credit instead of paying again (a second payment is a second wait, and a
    /// serve that never sent its second chunk).
    paid: usize,
    /// The share being waited for, and how many bytes it pays.
    wait: Option<(usize, Throttle)>,
}

impl Drop for ServedBody {
    fn drop(&mut self) {
        if self.gates.is_some() {
            self.counts.bulk_waits.store(false, Ordering::Release);
        }
    }
}

/// One wait on the Bulk bucket.
type Throttle = Pin<Box<dyn std::future::Future<Output = ()> + Send>>;

impl AsyncRead for ServedBody {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<std::io::Result<()>> {
        let this = self.get_mut();
        if this.remaining == 0 || buf.remaining() == 0 {
            return Poll::Ready(Ok(()));
        }
        let mut want = buf
            .remaining()
            .min(CHUNK_BYTES)
            .min(usize::try_from(this.remaining).unwrap_or(usize::MAX));
        if let Some(gates) = &this.gates {
            if this.paid == 0 {
                let (share, wait) = this.wait.get_or_insert_with(|| {
                    let gates = Arc::clone(gates);
                    let counts = Arc::clone(&this.counts);
                    let pay = async move {
                        while let Some(quiet) = counts.quiet_at() {
                            tokio::time::sleep_until(quiet).await;
                        }
                        step_aside(&gates).await;
                        gates.throttle(want as u64).await;
                    };
                    (want, Box::pin(pay))
                });
                if wait.as_mut().poll(cx).is_pending() {
                    this.counts.bulk_waits.store(true, Ordering::Release);
                    return Poll::Pending;
                }
                this.paid = *share;
                this.wait = None;
                this.counts.bulk_waits.store(false, Ordering::Release);
                *this
                    .counts
                    .bulk_at
                    .lock()
                    .unwrap_or_else(|e| e.into_inner()) = Some(Instant::now());
            }
            want = want.min(this.paid);
        }
        if this.tapped {
            this.counts.played();
        }
        let read = {
            let unfilled = buf.initialize_unfilled();
            let want = want.min(unfilled.len());
            let mut scratch = ReadBuf::new(&mut unfilled[..want]);
            match Pin::new(&mut this.file).poll_read(cx, &mut scratch) {
                Poll::Pending => return Poll::Pending,
                Poll::Ready(Err(error)) => return Poll::Ready(Err(error)),
                Poll::Ready(Ok(())) => scratch.filled().len(),
            }
        };
        buf.advance(read);
        this.remaining -= read as u64;
        this.paid = this.paid.saturating_sub(read);
        Poll::Ready(Ok(()))
    }
}

/// The MIME type of a cover file, from the extension `nz-cache` sniffed from the
/// bytes when it stored it.
fn mime_of(path: &std::path::Path) -> &'static str {
    match path.extension().and_then(|extension| extension.to_str()) {
        Some("jpg") | Some("jpeg") => "image/jpeg",
        Some("png") => "image/png",
        Some("gif") => "image/gif",
        Some("webp") => "image/webp",
        _ => "application/octet-stream",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The note's serve budget: 2 Play, 1 Prefetch, 1 Bulk. A bigger number here
    /// is a device that serves four peers and stutters its own playback.
    #[test]
    fn the_default_serve_limits_are_two_one_one() {
        let limits = ServeLimits::default();
        assert_eq!((limits.play, limits.prefetch, limits.bulk), (2, 1, 1));
    }

    /// The budget is per urgency and it is released by dropping the slot: three
    /// Play at once is two served and one refused, and a released slot admits the
    /// next request.
    #[test]
    fn the_third_play_is_refused_and_a_released_slot_admits_the_next() {
        let limits = ServeLimits::default();
        let counts = Counts::default();
        let first = counts.take(Urgency::Play, &limits).expect("first");
        let second = counts.take(Urgency::Play, &limits).expect("second");
        assert!(counts.take(Urgency::Play, &limits).is_none(), "the third");
        assert_eq!(counts.read(), (2, 0, 0));
        drop(first);
        let replacement = counts.take(Urgency::Play, &limits).expect("the freed slot");
        assert_eq!(counts.read(), (2, 0, 0));
        drop(replacement);
        drop(second);
    }

    /// A refusal is one frame, whatever the reason: `absent()` is the only
    /// constructor, and its bytes are the wire's `NotFound`.
    #[test]
    fn every_refusal_is_the_same_frame() {
        let bytes = serde_json::to_string(&Answer::absent().head).expect("json");
        assert_eq!(bytes, r#"{"t":"NotFound"}"#);
        assert!(!Answer::absent().has_body());
    }

    /// The MIME types the four formats `nz-cache` writes get.
    #[test]
    fn a_cover_says_what_it_is() {
        use std::path::Path;
        assert_eq!(mime_of(Path::new("a.jpg")), "image/jpeg");
        assert_eq!(mime_of(Path::new("a.png")), "image/png");
        assert_eq!(mime_of(Path::new("a.gif")), "image/gif");
        assert_eq!(mime_of(Path::new("a.webp")), "image/webp");
        assert_eq!(mime_of(Path::new("a.img")), "application/octet-stream");
        assert_eq!(mime_of(Path::new("a")), "application/octet-stream");
    }
}
