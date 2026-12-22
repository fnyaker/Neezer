//! The full-screen player's data: the lyrics of the playing title, the lyric
//! card's rules, and the podcast speed a show is remembered at.
//!
//! Owned by **MB11** (docs/agents/mobile.md, "Module and file ownership"): the
//! lot fills this directory and edits no other file of the crate. The player
//! itself — queue, transport, position, the sleep timer's countdown — is MB3b's
//! `nz-core::player`, and this area never keeps a second copy of it.
//!
//! # What a screen asks, and what it costs
//!
//! | Screen | Cold | Warm (to paint) | The SPA's file |
//! |---|---|---|---|
//! | Paroles (the lyrics view, the current line on the player) | 1 | 0 | `lib/lyrics.js#api.lyrics` (`GET /api/lyrics/<id>`) |
//! | Créer une carte (the lyric card) | 0 | 0 | `lib/lyriccard.js` (rules only, no request) |
//! | « À propos » → Titres similaires | 1 | 0 | `NowPlayingMore.svelte#api.trackRadio` (`GET /api/radio/track/<id>`) |
//! | Vitesse d'un podcast | 0 | 0 | `lib/speed.js` (a value in the device's own store) |
//!
//! **The lyrics are asked for ONCE per title, and not before the audio is under
//! way.** `lib/lyrics.js` fetches on the `playable` signal, not on the track
//! change: nobody reads along before the song starts, and a lyrics request that
//! races its own audio spends the first second of a mobile link on words the
//! person is not looking at yet. The FFI keeps both halves (`cached_lyrics`,
//! `lyrics`) and the Kotlin side decides WHEN to ask — that ordering is the
//! screen's, exactly as `ladder.js` is the SPA's.
//!
//! # What is kept, and where
//!
//! The server's own body, per account, in the CACHE directory ([`store`]): a
//! revisit and a second device paint the words with **zero requests**, and the
//! `.lrc` sidecar the server reads is the server's own business. The key is a
//! TRACK REF (a Deezer number or a row UUID), never a path, and the file name is
//! a hash of it ([`store`]).
//!
//! # The lyric card is RULES here, pixels on the device
//!
//! `lib/lyriccard.js` is the pure half of the SPA's card: which lines a card can
//! offer, which one it opens on, what a tap does at the limit, the file's name.
//! That half is ported here ([`card`]) and held by tests. The other half —
//! `LyricCard.svelte` — draws a 1080×1350 canvas with the app's own fonts and
//! saves a PNG; on the phone that is Android's `Canvas` and `Bitmap.compress`,
//! because the text metrics the layout needs are the platform's and the mobile
//! Rust workspace carries no text rasteriser (see the lot's section of
//! `docs/agents/mobile.md`: the measured reason, and what it costs).
//!
//! # Podcast speed is per show, never for music
//!
//! `lib/speed.js`: a rate is remembered under the SHOW (`channel_id`, else the
//! album's provider id), a value outside 0.5–4 is not believed, and 1 forgets
//! the entry. Music is never played faster — the player applies the rate it is
//! given, so the reconcile step only ever runs for an episode and puts 1 back
//! when music starts.

pub mod card;
pub(crate) mod speed;
mod store;
mod wire;

#[cfg(test)]
mod testing;

pub use speed::SPEEDS;

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{LazyLock, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use tokio::sync::broadcast;

use crate::actions::reference_of;
use crate::core::{Core, CoreError};
use crate::lists::Row;

/// The tag every request of this area is counted under (`NzCore::stats`).
pub const TAG_NOWPLAYING: &str = "nowplaying";

/// One synced line of a song's words (`parse_lrc`'s own shape: milliseconds).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LyricLine {
    pub time_ms: u32,
    pub text: String,
}

/// `/api/lyrics/<id>`: the two shapes the server answers (and both at once for a
/// `.lrc` that carries timestamps).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Lyrics {
    /// Empty for plain words: the screen then prints [Lyrics::plain] as text.
    pub synced: Vec<LyricLine>,
    /// The whole song on several lines, timestamped or not.
    pub plain: String,
    /// `archive` when the words came from the track's own `.lrc` sidecar.
    pub source: String,
}

impl Lyrics {
    /// Nothing to show: the view says « Paroles indisponibles pour ce titre ».
    pub fn is_empty(&self) -> bool {
        self.synced.is_empty() && self.plain.trim().is_empty()
    }

    /// The bytes this answer holds, counted (worker rule 4).
    pub fn memory_bytes(&self) -> usize {
        std::mem::size_of::<Self>()
            + self.plain.capacity()
            + self.source.capacity()
            + self
                .synced
                .iter()
                .map(|line| std::mem::size_of::<LyricLine>() + line.text.capacity())
                .sum::<usize>()
    }
}

/// `/api/analysis/<id>`: the genre the server serves for a title, and its tempo —
/// what the SPA's player header prints (`MobileNowPlaying.svelte`'s `ctx-s`,
/// `lib/trackverdict.js#servedStyleLabel`). Empty when there is none yet.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TrackStyle {
    /// `styleLabel`, else `style`; empty for no verdict.
    pub label: String,
    /// Rounded beats per minute; 0 when unmeasured.
    pub bpm: u32,
}

/// When the header's verdict is asked again (`lib/analysis.js`).
struct Cadence {
    /// While the server measures: `POLL_DELAYS`, its last one twice, as `pollDue`
    /// walks them — six questions in 72 s.
    polls: [Duration; 6],
    /// `REVALIDATE_MS`: a verdict in hand asks for the generation alone, at most
    /// this often.
    revalidate: Duration,
}

const CADENCE: Cadence = Cadence {
    polls: [
        Duration::from_millis(1_500),
        Duration::from_secs(3),
        Duration::from_secs(6),
        Duration::from_secs(12),
        Duration::from_secs(25),
        Duration::from_secs(25),
    ],
    revalidate: Duration::from_secs(30),
};

/// How long a verdict is believed, a title with none, and one with only its
/// published tempo (`VERDICT_TTL`, `MISS_TTL`, `REASK_MS`).
const VERDICT_TTL: Duration = Duration::from_secs(24 * 3600);
const MISS_TTL: Duration = Duration::from_secs(5 * 60);
const REASK: Duration = Duration::from_secs(10 * 60);

/// What this process remembers of the verdicts it asked for. A restart asks
/// again, as the page's reload does.
#[derive(Default)]
struct Asked {
    /// The titles with no genre, and until when they are left alone.
    misses: HashMap<PathBuf, Instant>,
    /// When each account last heard its generation.
    heard: HashMap<PathBuf, Instant>,
}

fn asked() -> MutexGuard<'static, Asked> {
    static ASKED: LazyLock<Mutex<Asked>> = LazyLock::new(Mutex::default);
    ASKED.lock().unwrap_or_else(|err| err.into_inner())
}

/// The verdicts that a genre chosen on this device just moved.
fn moved() -> &'static broadcast::Sender<PathBuf> {
    static MOVED: LazyLock<broadcast::Sender<PathBuf>> = LazyLock::new(|| broadcast::channel(16).0);
    &MOVED
}

/// What one tag spent, as `nz-api` counts it (SC3): requests really sent, and the
/// response bodies' bytes.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
struct Totals {
    requests: u64,
    bytes_in: u64,
    bytes_out: u64,
}

/// The `nowplaying` tag's running totals on this client.
fn totals(api: &nz_api::Api) -> Totals {
    api.stats()
        .into_iter()
        .find(|row| row.tag == TAG_NOWPLAYING)
        .map(|row| Totals {
            requests: row.requests,
            bytes_in: row.bytes_in,
            bytes_out: row.bytes_out,
        })
        .unwrap_or_default()
}

impl Core {
    // -- the words of a title -------------------------------------------------

    /// The lyrics as this device last saw them — disk only, **0 requests**. `None`
    /// before the first read; a title the server has no words for is kept too
    /// (an EMPTY answer is an answer: the SPA marks it tried and stops asking).
    pub fn cached_lyrics(&self, key: &str) -> Option<Lyrics> {
        wire::lyrics(&store::read(self, store::LYRICS, key)?).ok()
    }

    /// `GET /api/lyrics/<id>` — ONE request on the `User` lane, kept for the next
    /// visit. A route the server does not have yet is `Unsupported`, which the
    /// screen shows as « pas de paroles » rather than as a failure (rule 7).
    pub async fn lyrics(&self, key: &str) -> Result<Lyrics, CoreError> {
        let api = self.api()?.with_tag(TAG_NOWPLAYING);
        let before = totals(&api);
        let answer = async {
            let body = wire::fetch_lyrics(&api, key).await?;
            let lyrics = wire::lyrics(&body)?;
            keep(self, store::LYRICS, key, &body);
            Ok(lyrics)
        }
        .await;
        book(self, &api, before);
        answer
    }

    // -- the genre of a title --------------------------------------------------

    /// The genre as this device last saw it — disk only, **0 requests**. One
    /// decided under an older generation is over.
    pub fn cached_style(&self, key: &str) -> Option<TrackStyle> {
        let body = store::read(self, store::STYLE, reference_of(key))?;
        let known = self.style_generation();
        if known.is_some() && wire::generation_of(&body) != known {
            return None;
        }
        match wire::verdict(&body) {
            Ok(wire::Verdict::Measured(style)) => Some(style),
            _ => None,
        }
    }

    /// The genre and tempo of a title (`lib/analysis.js#primeAnalyses`): `POST
    /// /api/analyses {ids: [<id>]}`, the verdict kept for the next visit.
    ///
    /// - Known already: at most one empty question per 30 s, for the generation
    ///   alone; the title is asked again only if it moved, so a tag set on
    ///   another device shows at the next play and not a day later.
    /// - Being measured, or known by its published tempo only: asked again at
    ///   the page's widening delays, for as long as the header waits (the
    ///   caller's cancellation ends it), so the genre lands on the playing title.
    /// - Nobody measures it: left alone for five minutes.
    ///
    /// A failure gives back what the device kept.
    pub async fn track_style(&self, key: &str) -> Result<TrackStyle, CoreError> {
        self.track_style_at(key, &CADENCE)
            .await
            .or_else(|cause| self.cached_style(key).ok_or(cause))
    }

    async fn track_style_at(&self, key: &str, cadence: &Cadence) -> Result<TrackStyle, CoreError> {
        let id = reference_of(key);
        let title = store::path(self, store::STYLE, id);
        let api = self.api()?.with_tag(TAG_NOWPLAYING);
        let before = totals(&api);
        if self.style_known(id, &title) {
            let account = store::path(self, store::GENERATION, "");
            let due = {
                let mut asked = asked();
                let due = asked
                    .heard
                    .get(&account)
                    .is_none_or(|at| at.elapsed() > cadence.revalidate);
                if due {
                    asked.heard.insert(account, Instant::now());
                }
                due
            };
            if due && let Ok(answer) = wire::fetch_analyses(&api, None).await {
                self.hear_generation(answer.generation);
            }
            // Still known: the generation did not move.
            if self.style_known(id, &title) {
                book(self, &api, before);
                return Ok(self.cached_style(id).unwrap_or_default());
            }
        }
        let mut verdict = self.read_style(&api, id).await;
        for wait in cadence.polls {
            if !matches!(
                verdict,
                Ok(wire::Verdict::Pending | wire::Verdict::Provisional(_))
            ) {
                break;
            }
            tokio::time::sleep(wait).await;
            verdict = match (self.read_style(&api, id).await, verdict) {
                // A lost question says nothing about the title: it counts, and
                // the next one is later. A published tempo stays until better.
                (Err(_), held) => held,
                (Ok(wire::Verdict::Pending | wire::Verdict::Nothing), held)
                    if matches!(held, Ok(wire::Verdict::Provisional(_))) =>
                {
                    held
                }
                (fresh, _) => fresh,
            };
        }
        book(self, &api, before);
        let (style, silence) = match verdict? {
            wire::Verdict::Measured(style) => return Ok(style),
            wire::Verdict::Provisional(style) => (style, REASK),
            wire::Verdict::Pending | wire::Verdict::Nothing => (TrackStyle::default(), MISS_TTL),
        };
        store::forget(self, store::STYLE, id);
        let mut asked = asked();
        asked.misses.retain(|_, until| *until > Instant::now());
        asked.misses.insert(title, Instant::now() + silence);
        Ok(style)
    }

    /// Whether the title needs no question of its own now.
    fn style_known(&self, id: &str, title: &Path) -> bool {
        (self.cached_style(id).is_some() && store::fresh(self, store::STYLE, id, VERDICT_TTL))
            || asked()
                .misses
                .get(title)
                .is_some_and(|until| *until > Instant::now())
    }

    fn style_generation(&self) -> Option<u64> {
        store::read(self, store::GENERATION, "")?.parse().ok()
    }

    /// `noteGeneration`: a generation that moved ends every verdict kept under
    /// the last one, and every miss with them.
    fn hear_generation(&self, heard: Option<u64>) {
        let Some(heard) = heard else { return };
        let known = self.style_generation();
        let mut asked = asked();
        asked
            .heard
            .insert(store::path(self, store::GENERATION, ""), Instant::now());
        if known == Some(heard) {
            return;
        }
        if known.is_some() {
            asked.misses.clear();
        }
        keep(self, store::GENERATION, "", &heard.to_string());
    }

    async fn read_style(&self, api: &nz_api::Api, id: &str) -> Result<wire::Verdict, CoreError> {
        let answer = wire::fetch_analyses(api, Some(id)).await?;
        self.hear_generation(answer.generation);
        let verdict = wire::verdict(&answer.body)?;
        if matches!(verdict, wire::Verdict::Measured(_)) {
            keep(self, store::STYLE, id, &answer.body);
        }
        Ok(verdict)
    }

    /// The verdict of a title whose genre was just chosen on this device
    /// (`GenreTagSheet.svelte#refreshVerdict`): asked whatever was known before,
    /// and told to the header ([`Core::style_changed`]).
    pub(crate) async fn refresh_style(&self, key: &str) -> Result<(), CoreError> {
        let id = reference_of(key);
        let api = self.api()?.with_tag(TAG_NOWPLAYING);
        let before = totals(&api);
        let answer = wire::fetch_analysis(&api, id).await;
        book(self, &api, before);
        let body = answer?;
        let title = store::path(self, store::STYLE, id);
        asked().misses.remove(&title);
        if matches!(wire::verdict(&body)?, wire::Verdict::Measured(_)) {
            let decided = wire::decided_under(&body, self.style_generation());
            keep(self, store::STYLE, id, &decided);
        } else {
            // No verdict any more (the genre was removed): the kept one is over.
            store::forget(self, store::STYLE, id);
        }
        // Nobody listens when no player is open.
        let _ = moved().send(title);
        Ok(())
    }

    /// Waits until the title's genre is changed on this device, and gives the new
    /// one (empty when it was removed). No request: `onAnalysis`, for the header.
    pub async fn style_changed(&self, key: &str) -> TrackStyle {
        let mut changes = moved().subscribe();
        let title = store::path(self, store::STYLE, reference_of(key));
        loop {
            match changes.recv().await {
                Ok(changed) if changed != title => continue,
                // `Lagged`: it may have been one of the lost ones.
                Ok(_) | Err(broadcast::error::RecvError::Lagged(_)) => {
                    return self.cached_style(key).unwrap_or_default();
                }
                // The sender is a static: it never closes.
                Err(broadcast::error::RecvError::Closed) => std::future::pending().await,
            }
        }
    }

    // -- what sounds like the playing title -----------------------------------

    /// `GET /api/radio/track/<id>` — one request for the « Titres similaires »
    /// section of « À propos ». The seed is left IN the list: the SPA filters the
    /// playing row out of the section itself, and a radio that arrives without
    /// its seed would answer a different question on every call.
    pub async fn similar_tracks(&self, key: &str) -> Result<Vec<Row>, CoreError> {
        let api = self.api()?.with_tag(TAG_NOWPLAYING);
        let before = totals(&api);
        let answer = async {
            let body = wire::fetch_track_radio(&api, key).await?;
            wire::track_rows(&body)
        }
        .await;
        book(self, &api, before);
        answer
    }

    // -- the lyric card -------------------------------------------------------

    /// The lines a card can offer, from either shape of an answer — the whole of
    /// `lib/lyriccard.js#lyricLines`, and the reason a blank marker between two
    /// verses must not shift the selection by one.
    pub fn card_lines(&self, lyrics: &Lyrics) -> Vec<card::CardLine> {
        card::lines(lyrics)
    }

    /// One tap on a line: the new selection, or the reason nothing changed.
    pub fn card_toggle(&self, selected: &[u32], index: u32) -> card::Selection {
        card::toggle(selected, index)
    }

    /// The text of the selected lines, in LYRIC order, at most three.
    pub fn card_texts(&self, lyrics: &Lyrics, selected: &[u32]) -> Vec<String> {
        card::choose(&card::lines(lyrics), selected)
    }

    /// `neezer-<artist>-<title>.png`, safe on every filesystem and share target.
    pub fn card_filename(&self, artist: &str, title: &str) -> String {
        card::filename(artist, title)
    }

    /// Which line the card opens on: the one being heard, else the first.
    pub fn card_default_line(&self, lyrics: &Lyrics, active_source: i64) -> u32 {
        card::default_line(&card::lines(lyrics), active_source)
    }

    // -- a podcast's rate -----------------------------------------------------

    /// The rate the show is played at: 1 unless a sane one was chosen.
    pub fn podcast_speed(&self, show: &str) -> f32 {
        speed::speed_for(self, show)
    }

    /// Remembers [rate] for [show]; 1 forgets the entry (a rate nobody chose is
    /// not a setting to keep). A rate the engine cannot play is not stored.
    pub fn set_podcast_speed(&self, show: &str, rate: f32) -> Result<(), CoreError> {
        speed::set_speed(self, show, rate)
    }

    /// Every remembered rate, as `(show, rate)` — the reconcile step's own read.
    pub fn podcast_speeds(&self) -> Vec<(String, f32)> {
        speed::all(self)
    }
}

// -- the book keeping (the entity area's two helpers, for THIS tag) -----------
//
// Free functions and not `Core` methods: an inherent `impl Core` elsewhere in
// the crate already owns `keep`/`book` for the entity area, and two inherent
// methods of one name on one type do not compile.

/// Keeps one body in the area's cache; a cache that cannot be written never
/// costs the screen (the fresh answer is already in hand).
fn keep(core: &Core, kind: &str, key: &str, body: &str) {
    if let Err(cause) = store::write(core, kind, key, body) {
        tracing::debug!(%cause, "a nowplaying cache file was not written");
    }
}

/// Books one call's counted cost, so `NzCore::stats` answers what the screen
/// spent even when the answer failed.
fn book(core: &Core, api: &nz_api::Api, before: Totals) {
    let after = totals(api);
    let requests = after.requests.saturating_sub(before.requests);
    if requests == 0 {
        return;
    }
    // `Meter::record` counts ONE request and its bytes: the whole run's bytes go
    // with the first, the remaining N−1 are zeros.
    core.meter().record(
        TAG_NOWPLAYING,
        after.bytes_in.saturating_sub(before.bytes_in),
        after.bytes_out.saturating_sub(before.bytes_out),
    );
    for _ in 1..requests {
        core.meter().record(TAG_NOWPLAYING, 0, 0);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// **One request for the words, one for the similar titles, and NOTHING on a
    /// warm open** — the screen standard's rule 1, counted (the SPA's own
    /// `lib/lyrics.js` asks once per title and paints the copy first).
    ///
    /// The bytes are the server's own answer sizes, so the PR's figures are the
    /// ones this test holds.
    fn quick(revalidate: Duration) -> Cadence {
        Cadence {
            polls: [Duration::from_millis(1); 6],
            revalidate,
        }
    }

    const ASK: &str = "POST /api/analyses";

    #[tokio::test]
    async fn the_genre_costs_one_request_and_is_kept() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();
        // The player's key and the tag sheet's bare id name ONE title.
        let style = core.track_style("deezer:9001").await.expect("the verdict");
        assert_eq!(server.routes(), [ASK]);
        assert_eq!(
            style,
            TrackStyle {
                label: "Ambient".into(),
                bpm: 120
            }
        );
        assert_eq!(core.cached_style("9001"), Some(style.clone()));
        assert_eq!(core.track_style("9001").await, Ok(style.clone()));
        assert_eq!(server.count(), 1, "just heard: nothing is asked");

        // A day later it is asked again, and a lost link gives the kept one back.
        let kept = store::path(&core, store::STYLE, "9001");
        let old = std::time::SystemTime::now() - VERDICT_TTL - Duration::from_secs(60);
        std::fs::File::options()
            .append(true)
            .open(&kept)
            .and_then(|file| file.set_modified(old))
            .expect("an old copy");
        core.track_style("9001").await.expect("asked again");
        assert_eq!(server.count(), 2);
        core.set_network(crate::core::NetworkState::None);
        assert_eq!(core.track_style("9001").await, Ok(style));
    }

    /// `primeAnalyses` on a title in hand: one empty question, and the title's own
    /// only when a tag set elsewhere moved the generation.
    #[tokio::test]
    async fn a_tag_set_elsewhere_shows_at_the_next_play() {
        let (server, _dir, core) = testing::configured().await;
        let soon = quick(Duration::ZERO);
        core.track_style("9001").await.expect("the verdict");
        core.track_style_at("9005", &soon).await.expect("no genre");
        server.forget();
        let same = core.track_style_at("9001", &soon).await;
        assert_eq!(same.expect("kept").label, "Ambient");
        assert_eq!(server.bodies(), [r#"{"ids":[]}"#]);

        server.tag_elsewhere();
        server.forget();
        let tagged = core.track_style_at("9001", &soon).await;
        assert_eq!(tagged.expect("asked").label, "Hardcore");
        assert_eq!(server.bodies(), [r#"{"ids":[]}"#, r#"{"ids":["9001"]}"#]);
        // A copy an older build kept says no generation: it is asked again once.
        keep(&core, store::STYLE, "9001", r#"{"ready":true,"style":"x"}"#);
        assert_eq!(core.cached_style("9001"), None);
        // The titles that had no genre are asked again too.
        server.forget();
        core.track_style("9005").await.expect("asked");
        assert_eq!(server.bodies(), [r#"{"ids":["9005"]}"#]);
    }

    /// `lib/analysis.js#pollDue`: a title being measured is asked again until its
    /// genre lands, a limited number of times, then left alone for five minutes.
    #[tokio::test]
    async fn a_title_being_measured_is_followed_to_its_genre() {
        let (server, _dir, core) = testing::configured().await;
        let cadence = quick(CADENCE.revalidate);
        server.forget();
        let style = core.track_style_at("9003", &cadence).await;
        assert_eq!(style.expect("the genre").label, "Hardtek");
        assert_eq!(server.routes(), [ASK; 3]);
        assert!(core.cached_style("9003").is_some(), "kept once measured");

        server.forget();
        let nothing = core.track_style_at("9002", &cadence).await;
        assert_eq!(nothing, Ok(TrackStyle::default()));
        assert_eq!(server.count(), 7, "one read, six questions, no more");
        assert_eq!(core.cached_style("9002"), None);
        core.track_style("9002").await.expect("nothing yet");
        assert_eq!(server.count(), 7, "a miss is not asked again at once");
    }

    /// The published tempo is not the last word: the genre is waited for, on the
    /// title that plays, and the tempo itself is never kept — kept, it hid the
    /// measured genre for good on this device.
    #[tokio::test]
    async fn the_genre_follows_a_published_tempo() {
        let (server, _dir, core) = testing::configured().await;
        let cadence = quick(CADENCE.revalidate);
        server.forget();
        let style = core.track_style_at("9004", &cadence).await;
        assert_eq!(style.expect("the genre").label, "Hardtek");
        assert_eq!(server.routes(), [ASK; 3]);

        let tempo = core.track_style_at("9006", &cadence).await.expect("tempo");
        assert_eq!((tempo.label.as_str(), tempo.bpm), ("", 174));
        assert_eq!(core.cached_style("9006"), None);
        // A copy an older build kept is not believed either.
        keep(
            &core,
            store::STYLE,
            "9006",
            r#"{"ready":true,"provisional":true,"bpm":174}"#,
        );
        assert_eq!(core.cached_style("9006"), None);
    }

    /// The tag sheet over the player: the header takes the new genre with no
    /// request of its own, and nobody else's.
    #[tokio::test]
    async fn a_genre_chosen_here_reaches_the_open_player() {
        let (server, _dir, core) = testing::configured().await;
        let waiting = core.style_changed("deezer:9001");
        tokio::pin!(waiting);
        assert!(futures_poll(&mut waiting).await.is_none());
        core.refresh_style("9007").await.expect("another title");
        assert!(futures_poll(&mut waiting).await.is_none());
        server.forget();
        core.refresh_style("9001").await.expect("this title");
        assert_eq!(waiting.await.label, "Ambient");
        assert_eq!(server.routes(), ["GET /api/analysis/9001"]);

        // Kept like any verdict: a tag set elsewhere later ends it too.
        core.track_style("9005").await.expect("the generation");
        core.refresh_style("9001").await.expect("again");
        assert!(core.cached_style("9001").is_some());
        server.tag_elsewhere();
        core.track_style_at("9001", &quick(Duration::ZERO))
            .await
            .expect("asked");
        assert_eq!(core.cached_style("9001").expect("kept").label, "Hardcore");
    }

    /// The future's value if it has one now.
    async fn futures_poll<F: Future + Unpin>(future: &mut F) -> Option<F::Output> {
        tokio::select! {
            biased;
            value = future => Some(value),
            () = std::future::ready(()) => None,
        }
    }

    #[tokio::test]
    async fn the_words_cost_one_request_and_a_warm_open_none() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();

        let lyrics = core.lyrics("9001").await.expect("the words");
        assert_eq!(server.count(), 1, "the lyrics view: ONE request");
        assert_eq!(lyrics.synced.len(), 3);
        assert_eq!(lyrics.synced[2].text, "Paris s'éveille");
        assert_eq!(lyrics.synced[2].time_ms, 24_000);
        assert_eq!(lyrics.plain, "Il est cinq heures\n♪\nParis s'éveille");
        assert_eq!(lyrics.source, "archive");
        let cold_bytes = testing::LYRICS.len();
        let row = core
            .stats()
            .into_iter()
            .find(|row| row.tag == TAG_NOWPLAYING)
            .expect("the tag is counted");
        println!(
            "MEASURE lyrics cold: {} request, {} bytes in (the answer is {cold_bytes})",
            row.requests, row.bytes_in
        );
        assert_eq!(row.requests, 1);
        assert_eq!(row.bytes_in as usize, cold_bytes);

        // Warm: the copy answers, no socket, no request.
        server.forget();
        let sockets = server.accepted();
        let again = core.cached_lyrics("9001").expect("the copy");
        assert_eq!(again, lyrics);
        assert_eq!(server.count(), 0, "a warm open asks nothing");
        assert_eq!(server.accepted(), sockets, "and opens no socket");

        // A title without words is an ANSWER, kept: the view says so once.
        server.forget();
        let none = core.lyrics("9002").await.expect("a null answer");
        assert!(none.is_empty());
        assert_eq!(server.count(), 1);
        assert!(
            core.cached_lyrics("9002").is_some(),
            "kept, like any answer"
        );

        // « Titres similaires »: one request, the seed included.
        server.forget();
        let similar = core.similar_tracks("9001").await.expect("the radio");
        assert_eq!(server.routes(), vec!["GET /api/radio/track/9001"]);
        assert_eq!(similar.len(), 2, "the seed is in the server's own list");
        assert_eq!(similar[1].title, "Blizzard");
        assert_eq!(similar[1].artists, "Fauve");
        let row = core
            .stats()
            .into_iter()
            .find(|row| row.tag == TAG_NOWPLAYING)
            .expect("the tag");
        println!("MEASURE nowplaying totals: {row:?}");
        core.shutdown();
    }

    /// A dead link fails fast, opens NO socket, and keeps what the person saw.
    #[tokio::test]
    async fn a_dead_link_opens_no_socket_and_the_copy_still_paints() {
        let (server, _dir, core) = testing::configured().await;
        core.lyrics("9001").await.expect("one good visit");
        assert!(core.cached_lyrics("9001").is_some());

        core.set_network(crate::core::NetworkState::None);
        server.forget();
        let before = server.accepted();
        let error = core.lyrics("9001").await.expect_err("offline");
        assert_eq!(error, CoreError::Offline);
        assert_eq!(
            server.accepted(),
            before,
            "the gate answered in zero sockets"
        );
        assert_eq!(server.count(), 0);
        assert!(
            core.cached_lyrics("9001").is_some(),
            "the copy stays for the view"
        );
        core.shutdown();
    }

    /// A refused route keeps its cause: the server's answer, not a sentence.
    #[tokio::test]
    async fn a_broken_answer_names_its_status() {
        let (server, _dir, core) = testing::configured().await;
        server.break_route("/api/lyrics/9001", 500);
        let error = core.lyrics("9001").await.expect_err("a 500");
        assert!(
            matches!(error, CoreError::Server { status: 500, .. }),
            "{error:?}"
        );
        assert!(core.cached_lyrics("9001").is_none(), "nothing to keep");
        core.shutdown();
    }

    /// A `.lrc` answer: the synced list and the plain text come out of ONE body,
    /// and an empty answer is a keepable answer.
    #[test]
    fn the_two_shapes_of_an_answer_are_read_from_the_same_body() {
        let body = r#"{"lyrics":{"text":"Bonjour\nBonsoir","synced":[
            {"time":0,"text":"Bonjour"},{"time":4000,"text":"Bonsoir"}],
            "source":"archive"}}"#;
        let lyrics = wire::lyrics(body).expect("the answer parses");
        assert_eq!(lyrics.synced.len(), 2);
        assert_eq!(lyrics.synced[1].time_ms, 4_000);
        assert_eq!(lyrics.plain, "Bonjour\nBonsoir");
        assert_eq!(lyrics.source, "archive");
        assert!(!lyrics.is_empty());

        let none = wire::lyrics(r#"{"lyrics":null}"#).expect("a null answer");
        assert!(none.is_empty(), "no words is a state, not a failure");
    }

    /// A hostile or truncated body is an internal fault with the route in it, not
    /// a silent empty view.
    #[test]
    fn a_broken_body_names_its_route() {
        let error = wire::lyrics("{not json").expect_err("garbage");
        assert!(error.to_string().contains("lyrics"), "{error}");
    }
}
