//! What a title that cannot be played costs, and when the list stops.
//!
//! Owned by **MB3b**, and PORTED — the rule is `NativeRouting.fault`'s
//! (`android/app/src/main/java/org/nsupysonic/app/NativeRouting.kt`), the one
//! the old app needed once its player answered behind a locked screen:
//!
//! ```text
//! retryable                  → retry while retries are left, else stall
//! no next row, repeat-one,   → stall
//! or already three skips
//! otherwise                  → skip this title and start the next one
//! ```
//!
//! Three ideas, each of them paid for:
//!
//! - **A bad moment on the network is not a verdict about a track.** An
//!   `Offline`, a `503 + Retry-After`, a `5xx` reopens the same source, three
//!   times, **2 s, 5 s then 10 s** (android.md: "Network retry while stopped
//!   (2/5/10 s on IO, 5xx retried)"), the server that did not answer at all
//!   once more at once before that. Past that it is a stall, not a skip: the
//!   queue is not burned because the link died.
//! - **A 4xx or a decode failure IS a verdict about that title**, so it costs
//!   that title and not the list: the row is consumed and the next one starts.
//! - **At most three in a row, and never `repeat=one`.** A list whose every row
//!   fails must stop, not spin: the third skip is the last one
//!   (`FAULT_SKIPS_MAX`, unchanged from the old app), and a title the person
//!   asked to hear again is never advanced past.
//!
//! `stall` means **Paused with the cause kept** — a silent, explicit
//! `fault` the notification and the full-screen player both show. The person
//! then has a "Réessayer" and a "Suivant" that work.

use std::time::Duration;

use nz_audio::SourceError;

/// How many titles in a row a fault may consume (the old app's own constant).
pub const FAULT_SKIPS_MAX: u32 = 3;
/// Rows passed in a row on a provider-WIDE refusal (Deezer out, off or
/// refused) before the queue stops. The refusal is the server's own answer
/// and comes in milliseconds, and the rows after it may be ARCHIVED — « tout
/// ce qui est sur le disque marche à pleine vitesse sans Deezer » (CLAUDE.md):
/// the web passes to the next title (`Player.svelte#failCurrentTrack`). Bounded,
/// so a queue that is all Deezer stops in under a second with the sentence.
pub const PROVIDER_SKIPS_MAX: u32 = 10;
/// Seconds between the attempts at one source: "2/5/10 s on IO".
pub const RETRY_DELAYS_S: [u64; 3] = [2, 5, 10];

/// `nz-audio`'s sentence for a voice that ran out long before its duration
/// (`MixerNote::Cut`), and for a body short of its length.
pub const CUT_SENTENCE: &str = "flux coupé avant la fin du titre";

/// The web's sentence for a title the probe found dead (`Player.svelte#probeCurrent`:
/// `failCurrentTrack("Titre indisponible — tu peux le remplacer")`).
pub const UNAVAILABLE_SENTENCE: &str = "Titre indisponible — tu peux le remplacer";

/// What a `GET /api/track/<id>/probe` answer changes, as `Player.svelte#probeCurrent`
/// reads it — in its order:
///
/// 1. a provider's refusal (`cause`: `deezer-*`, the whole queue would meet it)
///    and 2. a YouTube refusal (`youtube-*`, this title alone) — both only when
///    the answer is not itself a verdict (`available !== false`, `refusal.js`):
///    the cause the stream would have carried in `X-NS-Error`, handed to the
///    same policy as if it had;
/// 3. `available: false`: the title is dead — it ends there, no more retries,
///    with [`UNAVAILABLE_SENTENCE`];
/// 4. anything else (available, an unknown cause): `None`, the normal recovery
///    carries on — « a bad minute must never condemn a good track ».
pub fn probe_cause(probe: &nz_model::TrackProbe) -> Option<SourceError> {
    if !probe.available {
        return Some(SourceError::Message(UNAVAILABLE_SENTENCE.to_owned()));
    }
    let code = probe.cause.as_deref()?;
    provider_refusal(code)?;
    Some(SourceError::Provider {
        status: 503,
        message: format!("{code}: probe"),
    })
}

/// Whether the failure already carries the server's own refusal code
/// (`X-NS-Error`): the stream said what a probe would (its `cause` IS that
/// header), so nothing is asked again — the web asks only because an `<audio>`
/// element cannot read the header.
pub fn refused(cause: Option<&SourceError>) -> bool {
    matches!(
        cause,
        Some(SourceError::Provider { message, .. }) if provider_refusal(message).is_some()
    )
}

/// The engine's sentences for a body that stopped (`nz-audio`'s `source.rs`
/// and `decode.rs#classify`): a link that broke, never the title's fault.
fn is_cut(message: &str) -> bool {
    ["lecture impossible", "flux interrompu", "flux coupé"]
        .iter()
        .any(|mark| message.contains(mark))
}

/// What to do about one failure.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Action {
    /// Reopen the same source after this delay.
    Retry(Duration),
    /// Consume the row and start the next one; `cause` is what the snapshot
    /// carries as `fault` while the list goes on.
    Skip,
    /// Pause, keep the position, and say why. The person decides the rest.
    Stall,
}

/// The per-attempt and per-track counters.
#[derive(Debug, Default)]
pub struct Faults {
    /// Attempts already made at the CURRENT source.
    retries: u32,
    /// Titles consumed in a row without one playing.
    skips: u32,
    /// The current source was already asked again at once.
    at_once: bool,
}

impl Faults {
    pub fn new() -> Faults {
        Faults::default()
    }

    /// Whether a failure deserves another attempt rather than a verdict:
    /// `true` for a dead link, a `503 + Retry-After` (a track not archived yet —
    /// "try later", never "failed"), a `5xx`, and an `io` sentence.
    pub fn retryable(cause: Option<&SourceError>) -> bool {
        match cause {
            Some(SourceError::Offline) | Some(SourceError::NotReady { .. }) => true,
            // A provider-wide `X-NS-Error` (Deezer out, off, refused) is FINAL
            // (`webapp/src/lib/api.js`, `nz-api`'s own doc): the server already
            // retried Deezer within its budget, and asking again fetched the
            // same instant refusal three times, 17 s of "chargement" before
            // anything was said (v1.6.10, reported). Any other 5xx is a moment.
            Some(SourceError::Provider { message, .. }) if provider_sentence(message).is_some() => {
                false
            }
            Some(SourceError::Provider { status, .. }) => *status >= 500,
            // A body that STOPPED mid-track (a connection reset, a body short of
            // its length, an Ogg stream without its last page, an end long
            // before the title's duration) is a network moment: the title is
            // fine, the link was not. It used to be read as the title's own
            // failure — one more try, then a SKIP: the title that skipped by
            // itself in the middle (reported 2026-12-01).
            Some(SourceError::Message(message)) if is_cut(message) => true,
            // `SourceError::NotReady`, flattened by the engine.
            Some(SourceError::Message(message)) if message.contains("pas encore archivé") => true,
            // Any other cause the opener never saw (the engine's own decode
            // failure) is not a network moment.
            Some(SourceError::Message(_)) | None => false,
        }
    }

    /// Whether the cause is a body that stopped mid-track (see [`is_cut`]).
    pub fn cut(cause: Option<&SourceError>) -> bool {
        matches!(cause, Some(SourceError::Message(message)) if is_cut(message))
    }

    /// The cause as the French sentence the snapshot carries.
    pub fn cause_text(cause: Option<&SourceError>) -> String {
        match cause {
            Some(SourceError::Provider { message, .. }) if provider_sentence(message).is_some() => {
                provider_sentence(message).unwrap_or_default().to_owned()
            }
            Some(error) => error.to_string(),
            // The engine flattened it before we could read it; its sentence is
            // already the right one (rule 3: a cause, never a code).
            None => "Titre illisible".to_owned(),
        }
    }

    /// The sentence a SKIP carries: the cause, and for a YouTube refusal the
    /// web's own « : titre passé » (`Player.svelte`, `${ytRefusal} : titre
    /// passé`) — a YouTube title is a fallback among Deezer ones, so the person
    /// (or the friend driving this player from the remote, `state.fault`) is
    /// told that the list went on. A stall keeps the bare cause.
    pub fn skip_text(cause: Option<&SourceError>) -> String {
        let text = Self::cause_text(cause);
        let youtube = matches!(
            cause,
            Some(SourceError::Provider { message, .. })
                if provider_refusal(message).is_some_and(|(_, whole)| !whole)
        );
        if youtube {
            format!("{text} : titre passé")
        } else {
            text
        }
    }

    /// Whether the failure is the PROVIDER's (Deezer out, switched off, or
    /// refused for this account) rather than this title's: the next title would
    /// meet the same refusal, so skipping only eats the queue.
    pub fn provider_wide(cause: Option<&SourceError>) -> bool {
        matches!(
            cause,
            Some(SourceError::Provider { message, .. })
                if provider_refusal(message).is_some_and(|(_, whole)| whole)
        )
    }

    /// One failure of the CURRENT track. `has_next` and `repeat_one` are the
    /// queue's answer at that moment.
    pub fn failed(
        &mut self,
        cause: Option<&SourceError>,
        has_next: bool,
        repeat_one: bool,
    ) -> Action {
        if Self::retryable(cause) {
            // The link blinked (a cell handover, Wi-Fi left behind): the web's
            // first reload is immediate too. Only for a request that got no
            // answer: a server in trouble is given its 2 s.
            if matches!(cause, Some(SourceError::Offline)) && !self.at_once {
                self.at_once = true;
                return Action::Retry(Duration::ZERO);
            }
            if self.retries < RETRY_DELAYS_S.len() as u32 {
                let delay = RETRY_DELAYS_S[self.retries as usize];
                self.retries += 1;
                return Action::Retry(Duration::from_secs(delay));
            }
            // The retry budget is spent on a bad link: a stall, never a skip —
            // the queue did nothing wrong.
            return Action::Stall;
        }
        if Self::provider_wide(cause) {
            // The next rows may be on the server's disk: pass to them, like the
            // web, but never more than PROVIDER_SKIPS_MAX in a row.
            if !has_next || repeat_one || self.skips >= PROVIDER_SKIPS_MAX {
                return Action::Stall;
            }
            self.skips += 1;
            self.retries = 0;
            self.at_once = false;
            return Action::Skip;
        }
        if !has_next || repeat_one || self.skips >= FAULT_SKIPS_MAX {
            return Action::Stall;
        }
        self.skips += 1;
        self.retries = 0;
        self.at_once = false;
        Action::Skip
    }

    /// A title started: the skip streak is over, the retry budget is fresh.
    pub fn started(&mut self) {
        self.skips = 0;
        self.retries = 0;
        self.at_once = false;
    }

    /// A new source was asked for (a load, a seek): only the retry budget
    /// resets — a skip streak survives, or a list of unplayable rows would
    /// loop.
    pub fn reloaded(&mut self) {
        self.retries = 0;
        self.at_once = false;
    }

    /// How many titles in a row failed (a test reads it).
    pub fn skips(&self) -> u32 {
        self.skips
    }

    pub fn retries(&self) -> u32 {
        self.retries
    }
}

/// The French sentence of a provider's refusal, from the `X-NS-Error` code
/// `source_error` keeps at the head of the message (`"<code>: <body>"`), and
/// whether it holds for the WHOLE queue: Deezer's does (every row of a Deezer
/// queue would meet it); another source's does not, so the list moves on past
/// that title.
fn provider_refusal(message: &str) -> Option<(&'static str, bool)> {
    let code = message.split(':').next().unwrap_or("").trim();
    match code {
        "deezer-unreachable" => Some(("Deezer est injoignable depuis le serveur", true)),
        "deezer-disabled" => Some(("Deezer est désactivé sur le serveur", true)),
        "deezer-denied" => Some(("Deezer n'est pas autorisé pour ce compte", true)),
        "youtube-unreachable" => Some(("YouTube est injoignable depuis le serveur", false)),
        "youtube-disabled" => Some(("YouTube est désactivé sur le serveur", false)),
        "youtube-denied" => Some(("YouTube n'est pas autorisé pour ce compte", false)),
        // Any other source: the server's code is `<id>-<why>` for all of them.
        _ => match code.rsplit_once('-')? {
            (id, _) if !is_source_id(id) => None,
            (_, "unreachable") => Some((
                "La source de ce titre est injoignable depuis le serveur",
                false,
            )),
            (_, "disabled") => Some(("La source de ce titre est désactivée sur le serveur", false)),
            (_, "denied") => Some((
                "La source de ce titre n'est pas autorisée pour ce compte",
                false,
            )),
            _ => None,
        },
    }
}

/// What the server takes as a source's id (`providers/base.py`, `ID_RE`).
fn is_source_id(id: &str) -> bool {
    (1..=16).contains(&id.len())
        && id
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit())
}

fn provider_sentence(message: &str) -> Option<&'static str> {
    provider_refusal(message).map(|(sentence, _)| sentence)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn io() -> SourceError {
        SourceError::Message("connexion interrompue".into())
    }

    fn not_found() -> SourceError {
        SourceError::Provider {
            status: 404,
            message: "introuvable".into(),
        }
    }

    fn unavailable() -> SourceError {
        SourceError::Provider {
            status: 503,
            message: "pas encore archivé".into(),
        }
    }

    /// **2 s, 5 s, 10 s, then a stall** — the retry ladder is android.md's, and
    /// a dead link never consumes a title.
    #[test]
    fn a_bad_link_is_retried_on_the_old_apps_ladder_then_stalls() {
        let mut faults = Faults::new();
        assert_eq!(
            faults.failed(Some(&SourceError::Offline), true, false),
            Action::Retry(Duration::ZERO),
            "no answer at all: once at once, as the web"
        );
        assert_eq!(
            faults.failed(Some(&SourceError::Offline), true, false),
            Action::Retry(Duration::from_secs(2))
        );
        assert_eq!(
            faults.failed(Some(&SourceError::Offline), true, false),
            Action::Retry(Duration::from_secs(5))
        );
        assert_eq!(
            faults.failed(Some(&unavailable()), true, false),
            Action::Retry(Duration::from_secs(10))
        );
        assert_eq!(
            faults.failed(Some(&SourceError::Offline), true, false),
            Action::Stall
        );
        assert_eq!(faults.skips(), 0, "a bad link never consumed a title");
    }

    /// A 404 or a decode failure costs THAT title: it is skipped, three times
    /// at most, and the fourth stops the list.
    #[test]
    fn three_titles_are_skipped_and_the_fourth_stops_the_list() {
        let mut faults = Faults::new();
        assert_eq!(faults.failed(Some(&not_found()), true, false), Action::Skip);
        assert_eq!(faults.failed(Some(&io()), true, false), Action::Skip);
        assert_eq!(faults.failed(None, true, false), Action::Skip);
        assert_eq!(faults.skips(), FAULT_SKIPS_MAX);
        assert_eq!(
            faults.failed(Some(&not_found()), true, false),
            Action::Stall,
            "a list whose every row is unplayable stops with its cause"
        );
    }

    /// No next row, or a title asked to be heard again: a stall, never an
    /// advance past something the person chose.
    #[test]
    fn the_last_row_and_repeat_one_stall() {
        let mut faults = Faults::new();
        assert_eq!(
            faults.failed(Some(&not_found()), false, false),
            Action::Stall
        );
        assert_eq!(faults.failed(Some(&not_found()), true, true), Action::Stall);
        assert_eq!(faults.skips(), 0);
    }

    /// A title that starts clears the streak, so a single bad row in a long
    /// list does not count against the next ones.
    #[test]
    fn playing_again_clears_the_streak() {
        let mut faults = Faults::new();
        faults.failed(Some(&not_found()), true, false);
        faults.failed(Some(&not_found()), true, false);
        faults.started();
        assert_eq!(faults.skips(), 0);
        assert_eq!(faults.failed(Some(&not_found()), true, false), Action::Skip);
    }

    /// A command of the person (a tap, « Réessayer ») gives the link a fresh
    /// 2/5/10 s ladder, as the old app's `cancelRetry()` did on every command
    /// (`NativeAudio.kt`); the skip streak is only cleared by a title that
    /// plays (`faultSkips = 0` on `STATE_READY`), so a list of unplayable rows
    /// still stops. The caller is `Player::command` (MOBILERS04-07).
    #[test]
    fn a_command_gives_the_link_a_fresh_ladder_and_keeps_the_streak() {
        let mut faults = Faults::new();
        faults.failed(Some(&not_found()), true, false);
        for _ in 0..4 {
            faults.failed(Some(&SourceError::Offline), true, false);
        }
        assert_eq!(
            faults.failed(Some(&SourceError::Offline), true, false),
            Action::Stall
        );
        faults.reloaded();
        assert_eq!(
            faults.failed(Some(&SourceError::Offline), true, false),
            Action::Retry(Duration::ZERO),
            "the person's retry is retried, not stalled at once"
        );
        assert_eq!(faults.skips(), 1, "the streak survives a command");
    }

    /// The probe's answer, read in `Player.svelte#probeCurrent`'s order: a
    /// refusal code first (only when the answer is not a verdict), then the
    /// verdict, else nothing — the recovery goes on.
    #[test]
    fn a_probe_answer_is_read_in_the_webs_order() {
        let probe = |available: bool, cause: Option<&str>| nz_model::TrackProbe {
            available,
            reason: None,
            cause: cause.map(str::to_owned),
        };
        assert_eq!(
            probe_cause(&probe(false, None)),
            Some(SourceError::Message(UNAVAILABLE_SENTENCE.to_owned()))
        );
        // `refusal.js`: a verdict wins over a cause.
        assert_eq!(
            probe_cause(&probe(false, Some("deezer-unreachable"))),
            Some(SourceError::Message(UNAVAILABLE_SENTENCE.to_owned()))
        );
        let deezer = probe_cause(&probe(true, Some("deezer-disabled"))).expect("a refusal");
        assert!(Faults::provider_wide(Some(&deezer)));
        assert_eq!(
            Faults::cause_text(Some(&deezer)),
            "Deezer est désactivé sur le serveur"
        );
        let other = probe_cause(&probe(true, Some("maison-disabled"))).expect("a refusal");
        assert!(!Faults::provider_wide(Some(&other)));
        assert_eq!(
            Faults::cause_text(Some(&other)),
            "La source de ce titre est désactivée sur le serveur"
        );
        let youtube = probe_cause(&probe(true, Some("youtube-denied"))).expect("a refusal");
        assert!(!Faults::provider_wide(Some(&youtube)));
        assert_eq!(
            Faults::skip_text(Some(&youtube)),
            "YouTube n'est pas autorisé pour ce compte : titre passé"
        );
        assert_eq!(probe_cause(&probe(true, None)), None);
        assert_eq!(probe_cause(&probe(true, Some("something-new"))), None);
        // A verdict is final: never retried.
        assert!(!Faults::retryable(
            probe_cause(&probe(false, None)).as_ref()
        ));
        assert!(refused(Some(&deezer)));
        assert!(!refused(Some(&SourceError::Offline)));
    }

    /// The 5xx/4xx distinction is the whole point of keeping the typed cause.
    #[test]
    fn only_a_server_failure_over_500_is_retryable() {
        assert!(Faults::retryable(Some(&SourceError::Offline)));
        assert!(Faults::retryable(Some(&SourceError::NotReady {
            retry_after: 30
        })));
        assert!(Faults::retryable(Some(&unavailable())));
        assert!(!Faults::retryable(Some(&not_found())));
        assert!(!Faults::retryable(Some(&io())));
        assert!(!Faults::retryable(None));
        // Deezer out/off/refused, said by the server itself: final, never
        // retried. The next rows may be ARCHIVED, so the list passes to them
        // (the web's `failCurrentTrack`), PROVIDER_SKIPS_MAX in a row at most,
        // then stops with its sentence; the last row stops at once.
        let deezer_out = SourceError::Provider {
            status: 503,
            message: "deezer-unreachable: Deezer unreachable".into(),
        };
        assert!(!Faults::retryable(Some(&deezer_out)));
        let mut faults = Faults::new();
        for _ in 0..PROVIDER_SKIPS_MAX {
            assert_eq!(faults.failed(Some(&deezer_out), true, false), Action::Skip);
        }
        assert_eq!(faults.failed(Some(&deezer_out), true, false), Action::Stall);
        assert_eq!(
            Faults::new().failed(Some(&deezer_out), false, false),
            Action::Stall
        );
        assert_eq!(
            Faults::cause_text(Some(&deezer_out)),
            "Deezer est injoignable depuis le serveur"
        );
        // YouTube's refusal is final too, but a YouTube title is a fallback
        // among Deezer ones: the list moves on past it.
        let youtube_out = SourceError::Provider {
            status: 503,
            message: "youtube-unreachable: YouTube est injoignable".into(),
        };
        assert!(!Faults::retryable(Some(&youtube_out)));
        assert_eq!(
            Faults::new().failed(Some(&youtube_out), true, false),
            Action::Skip
        );
        assert_eq!(
            Faults::cause_text(Some(&youtube_out)),
            "YouTube est injoignable depuis le serveur"
        );
        assert_eq!(
            Faults::skip_text(Some(&youtube_out)),
            "YouTube est injoignable depuis le serveur : titre passé",
            "the web's sentence when the list goes on"
        );
        assert_eq!(
            Faults::skip_text(Some(&deezer_out)),
            "Deezer est injoignable depuis le serveur",
            "Deezer's sentence is unchanged"
        );
        assert_eq!(
            Faults::cause_text(Some(&not_found())),
            "titre introuvable sur le serveur",
            "a cause the person can read, never a code — and never the server's \
             own English body (nz-audio's `SourceError` Display)"
        );
    }
}
