//! What kind of music is this, and what is its kick made of — the engine of
//! lib/audio/style.js's classifier, running on the audio thread.
//!
//! The VOCABULARY stays in JavaScript (style.js `FAMILIES`): ids, labels,
//! archetypes, the seven-number look of each family, its tempo range and its
//! RULE, written as data — a product of fuzzy memberships over the frame's
//! descriptors. The table is handed over once (`load_families`) as a flat
//! float array, so the classifier the UI names and the one that runs are the
//! same table by construction, and adding a family is still one line of JS.
//!
//! The arithmetic is the JavaScript's: a tempo-trust damping, weights smoothed
//! over seconds and all but frozen in a quiet passage (the dynamics squared),
//! archetypes and the look vector pooled from the same weights, and a dominant
//! family that changes name only after leading by 20% for a second and a half.
//! What is gone is the garbage: the old classifier built a descriptor object,
//! a list and a sorted copy of every family, ninety times a second.

use crate::util::MinMax;
use crate::util::{above, below, in_range};

pub const N_FEAT: usize = 29;
// Descriptor slots, in the order style.js's RULE_FEATURES names them.
pub const F_BPM: usize = 0;
pub const F_PULSE: usize = 1;
pub const F_KICKPULSE: usize = 2;
pub const F_FLAT: usize = 3;
pub const F_CENTROID: usize = 4;
pub const F_PERC: usize = 5;
pub const F_VOCAL: usize = 6;
/// How SQUASHED the master is: the spread of the level over the last few
/// seconds, in dB (lib.rs). It replaced the spectrum's crest, a peak bin
/// over the bins' RMS that reads 12-18 on every record there is, while the
/// rules written on it asked for "below 3.2" to mean "limitered" — so the
/// families that asked (krach, rawstyle, speedcore, industrial, metal)
/// could never be named at all.
pub const F_RANGE: usize = 7;
pub const F_LEVEL: usize = 8;
pub const F_SUB: usize = 9;
pub const F_MID: usize = 10;
pub const F_AIR: usize = 11;
pub const F_KSOFT: usize = 12;
pub const F_KHARD: usize = 13;
pub const F_KINDUS: usize = 14;
pub const F_MELODY: usize = 15;
pub const F_TONAL: usize = 16;
pub const F_CHORD: usize = 17;
pub const F_DYN: usize = 18;
// What the music is BUILT from, rather than what it averages out to: the
// timbre descriptors above are a mix's overall colour, and genres that are
// made differently can share one (a limitered uptempo drop and a limitered
// Krach drop are equally flat and equally loud). These say what is in it.
/// Where the kick's pitch starts, Hz, averaged over the kicks.
pub const F_KF0: usize = 19;
/// Share of kicks carrying a piep (KickShape::piep).
pub const F_PIEP: usize = 20;
/// How long the kick rings, 0..1 over 0..400 ms (genre.rs `tail`).
pub const F_TAIL: usize = 21;
/// A sustained, pitched lead; a sustained flat one (saw stack, noise wall);
/// hoover and screech attacks (genre.rs).
pub const F_LEAD: usize = 22;
pub const F_BUZZ: usize = 23;
pub const F_SCREECH: usize = 24;
/// How much of the rhythm sits on the offbeat (beat.rs).
pub const F_OFFBEAT: usize = 25;
/// Onsets per beat, 0..1 over 0..4 (genre.rs `density`).
pub const F_DENSITY: usize = 26;
/// How much of the time a kick roll is running, over the last few bars.
pub const F_ROLL: usize = 27;
/// FOUR ON THE FLOOR: the share of recent beats that carried a main kick
/// (pattern.rs), over about two bars. The onset grid's `kickPulse` cannot say
/// it — a techno rumble on every offbeat pulls it down to 0.64, inside the
/// window the broken-beat families were written for.
pub const F_FOUR: usize = 28;

pub const LOOK_N: usize = 7;
/// The specific families' summed rule weight that counts as full evidence:
/// a record whose family fits reads 0.3-1 (its own rule, times the tempo's
/// trust); one on the wrong octave, 0.03-0.1.
const EVIDENCE_FULL: f32 = 0.25;
pub const ARCH_N: usize = 5;

// --- the SERVER-GENRE-SELECTED ANALYSIS PROFILE -------------------------------
//
// THE CLIENT NEVER CLASSIFIES THE GENRE. This table is chosen in JavaScript
// from the SERVER's genre name (`style.js#profileOf` → `genreOf` → family →
// profile id) and handed to the analyser with the family table. With no served
// genre the generic row runs; no reading of the audio ever selects a profile.
//
// A profile owns what genuinely differs by genre and is visible in an
// animation: how a beat marks its bar (beat.rs DOWN_MODELS), which evidence
// may move the grid, whether a kick is published, how hard the kick detector
// must be convinced, what a snare is, how long the kick must be out before its
// return is a DROP, how a rise becomes a BUILD, the expected kick spacing (a
// half-time or one-drop groove), the roll gain, and the genre channel's gains.
#[derive(Clone, Copy)]
pub struct AnalysisProfile {
    /// beat.rs DOWN_MODELS: 0 unknown, 1 four-on-floor, 2 hard dance,
    /// 3 broken beat, 4 live kit.
    pub groove: u8,
    /// Publish kick, roll and drop events (a solo piano has no drum kit).
    pub kicks: bool,
    /// The true tempo is 2x the grid's (dubstep, trap, dnb): a range move
    /// toward the profile's band may go up one octave.
    pub half: bool,
    /// The true tempo is the grid's / 2 (a one-drop tracked at double time).
    pub double: bool,
    /// Do not publish a grid at all (rubato, ambient): the descriptors keep
    /// running, the beat/bar/drop events stop.
    pub beatless: bool,
    /// 0, 3 or 4: pin the meter when the genre is 4/4 (or 3/4) by
    /// construction. A club/hard/bass/urban/rock record is 4/4; leaving the
    /// meter to the noisy 3-vs-4 comparison flipped it mid-track (measured,
    /// house's bar moved 8 times in 33).
    pub meter: u8,
    /// Move the phase onto this profile's strongest evidence once, when the
    /// verdict arrives after the grid already locked. Only a profile whose
    /// phase can sit half a beat off (a one-drop's skank) asks for it; a
    /// double-kick metal grid must keep the phase it found.
    pub rephase: bool,
    /// How close a piece of evidence must be to the grid for the phase fit to
    /// believe it, in beats. A sparse one-drop kick can sit 0.15 beat off the
    /// grid the skank built; 0.13 ignores it and the grid never corrects.
    pub phase_tol: f32,
    /// Only believe a kick this close to the grid, in beats (0 = any). A
    /// one-drop's bass notes are low and struck; they are not kicks, and
    /// 83% of the published kicks on the reggae record were bass notes.
    pub kick_grid: f32,
    /// Beats of lull before a return is a DROP (pattern.rs `drop_lull_beats`).
    pub lull: f32,
    /// The grid's confidence floor for `locked` (beat.rs `eval_at`).
    pub lock_conf: f32,
    /// kick.rs: minimum score, minimum level against the track's kicks, the
    /// beater's dB over what preceded it and the dB that counts as a full
    /// click, and the Hz the pitch must land at or below.
    pub kick_score: f32,
    pub kick_rel: f32,
    pub kick_click: f32,
    pub kick_click_scale: f32,
    pub kick_landed: f32,
    /// kick.rs: the mid-flux floor and the multiple of its variation a snare
    /// must stand out by.
    pub snare_min: f32,
    pub snare_ratio: f32,
    /// pattern.rs: build gain and threshold, expected main-kick spacing
    /// multiplier, roll output multiplier.
    pub build_gain: f32,
    pub build_min: f32,
    pub spacing: f32,
    pub roll_gain: f32,
    /// beat.rs bar cues: chord, kick, low, novelty, snare_down, snare_back,
    /// mid, roll. The five DOWN_MODELS are the default rows; a profile may
    /// name its own, because a house clap and a one-drop kick do not mark the
    /// bar with the same cues.
    pub down: [f32; 8],
    /// The evidence weights that move the grid: kick, low, snare, other
    /// (beat.rs `kind_weight`; mid and roll are bar-only and stay 0).
    pub evidence: [f32; 4],
    /// genre.rs: the eight channel gains (lead, buzz, screech, sub, offbeat,
    /// density, tail, grit).
    pub genre: [f32; crate::genre::N],
}

impl AnalysisProfile {
    pub fn generic() -> AnalysisProfile {
        AnalysisProfile {
            groove: 0,
            kicks: true,
            half: false,
            double: false,
            beatless: false,
            meter: 0,
            rephase: false,
            phase_tol: 0.13,
            kick_grid: 0.0,
            lull: 0.0,
            lock_conf: 0.12,
            kick_score: 0.55,
            kick_rel: 0.4,
            kick_click: 6.0,
            kick_click_scale: 14.0,
            kick_landed: 135.0,
            snare_min: 0.004,
            snare_ratio: 2.2,
            build_gain: 1.0,
            build_min: 0.42,
            spacing: 1.0,
            roll_gain: 1.0,
            down: [1.4, 0.35, 0.25, 0.8, 0.9, 1.0, 0.0, 0.0],
            evidence: [1.0, 0.45, 0.4, 0.22],
            genre: [1.0; crate::genre::N],
        }
    }
}

impl Default for AnalysisProfile {
    fn default() -> Self {
        Self::generic()
    }
}

/// One profile row, flattened by `style.js#profileTable`: 15 scalars, the
/// eight bar cues, the four evidence weights, then the eight genre-channel
/// gains.
pub const PROFILE_FLOATS: usize = 37;

#[derive(Clone, Copy)]
struct Term {
    op: u8,
    a: usize,
    b: usize,
    p1: f32,
    p2: f32,
    p3: f32,
}

struct Family {
    arch: usize,
    tempo_free: bool,
    /// The catch-all: it wins by default and is no evidence of anything.
    fallback: bool,
    look: [f32; LOOK_N],
    range: (f32, f32),
    /// How it builds its groove: beat.rs DOWN_MODELS.
    groove: u8,
    terms: Vec<Term>,
}

// --- the kick's SHAPE ---------------------------------------------------------
// soft / hard / industrial, blended per kick, from what the kick detector
// (kick.rs) measured on the kick itself — never from the mix around it.
//
// The old reading compared the bottom of the spectrum with the top at the
// kick (a "click" ratio) and its thresholds sat three orders of magnitude
// above anything that ratio ever reached, so on every record of the eval the
// three weights stayed at a third each and every rule written on them (the
// uptempo family multiplies by the industrial weight) was running blind.
// Measured instead, per accepted kick, on the eval's 26 records:
//
//   where the pitch starts   160-200 Hz for rawstyle, frenchcore, uptempo,
//                            krach, gabber and speedcore; 50-100 Hz for
//                            techno, house, trap, pop, rock and metal.
//                            Hardstyle's fast sweep reads 105 Hz on its first
//                            full cycle, but falls by a factor of 1.9 — the
//                            DROP is the other half of "pitched".
//   how noisy the body is    spectral flatness over the three frames after
//                            the onset: 0.55-0.61 for uptempo, zaag and krach
//                            against 0.44-0.48 for rawstyle, frenchcore and
//                            gabber — the distortion that makes a kick
//                            "industrial" rather than merely hard.
//
// Neither number means anything for a soft kick (a hi-hat over it moves the
// flatness), which is why grit only splits the HARD share.
pub struct KickShape {
    capturing: bool,
    t0: f64,
    peak_low: f32,
    peak_at: f64,
    decay_at: f64,
    // The kick being measured: its pitch and how reliable that is, and the
    // flatness of the frames after it.
    f0: f32,
    f1: f32,
    trust: f32,
    flat_sum: f32,
    flat_n: f32,
    piep_max: f32,
    /// Frames since the kick whose piep is being judged, or -1.
    piep_age: i32,
    /// The share of this track's kicks that carry a piep, 0..1, and where
    /// its kicks' pitch starts (Hz), both eased kick by kick.
    pub piep: f32,
    pub f0_avg: f32,
    /// How many kicks have been measured: until a few have, the kick-shape
    /// weights are their neutral thirds, not a reading.
    pub measured: u32,
    pub soft: f32,
    pub hard: f32,
    pub indus: f32,
    pub kind: u8,
    pub strength: f32,
    pub attack: f32,
    pub decay: f32,
    pub click: f32,
    pub grit: f32,
    pub hit: bool,
}

/// What the detector said about one kick (lib.rs `Hit::detail`).
#[derive(Clone, Copy, Default)]
pub struct KickSeen {
    pub t: f64,
    pub strength: f32,
    pub f0: f32,
    pub f1: f32,
    /// 1 = found by its pitch sweep, 2 = by the jump in the bottom octave.
    pub path: f32,
    /// The beater's crack, dB over what preceded it.
    pub click: f32,
}

#[inline]
fn ramp(x: f32, lo: f32, hi: f32) -> f32 {
    ((x - lo) / (hi - lo)).clamp(0.0, 1.0)
}

/// One frame's piep reading, 0..1, from features.rs's two numbers: a line
/// standing clear of the harmonics beneath it AND loud enough to be heard
/// next to the kick. The ramps sit between the measured populations (see
/// features.rs `piep`).
pub fn piep_frame(stand: f32, rel: f32) -> f32 {
    ramp(stand, 1.5, 5.5) * ramp(rel, -27.0, -20.0)
}

impl KickShape {
    fn new() -> KickShape {
        KickShape {
            capturing: false,
            t0: 0.0,
            peak_low: 0.0,
            peak_at: 0.0,
            decay_at: 0.0,
            f0: 0.0,
            f1: 0.0,
            trust: 0.0,
            flat_sum: 0.0,
            flat_n: 0.0,
            piep_max: 0.0,
            piep_age: -1,
            piep: 0.0,
            f0_avg: 0.0,
            measured: 0,
            soft: 1.0 / 3.0,
            hard: 1.0 / 3.0,
            indus: 1.0 / 3.0,
            kind: 0,
            strength: 0.0,
            attack: 0.0,
            decay: 0.0,
            click: 0.0,
            grit: 0.0,
            hit: false,
        }
    }

    fn reset(&mut self) {
        *self = KickShape::new();
    }

    /// One output frame: `kick` is the kick this frame carries, if any;
    /// `piep_late` is features.rs's verdict on the frame PIEP_LATE back.
    fn process(
        &mut self,
        kick: Option<KickSeen>,
        low_lin: f32,
        flatness: f32,
        piep_late: f32,
        now: f64,
    ) {
        self.hit = false;
        // The piep starts WITH the kick, so it is read on the three frames
        // after the kick's own — windows ending ~5 to ~37 ms past the onset,
        // which hold its first milliseconds — and each of those frames is
        // judged PIEP_LATE frames later. Not on the kick's frame itself: that
        // window ends at the onset and is the previous beat's audio, where an
        // upward-bending screech's last partials are born and die exactly
        // like a squeak (measured, half the kicks of a 280 BPM speedcore
        // record read as pieps on that frame alone).
        const LATE: i32 = crate::features::PIEP_LATE as i32;
        if self.piep_age >= 0 {
            self.piep_age += 1;
            if self.piep_age > LATE && self.piep_age <= LATE + 3 {
                self.piep_max = self.piep_max.fmax(piep_late);
            }
            if self.piep_age >= LATE + 3 {
                self.piep += (self.piep_max - self.piep) * 0.3;
                self.piep_age = -1;
            }
        }
        if kick.is_some() {
            // A kick before the last one's verdict is in (a roll): judge that
            // one on what has come in, if anything has.
            if self.piep_age > LATE {
                self.piep += (self.piep_max - self.piep) * 0.3;
            }
            self.piep_age = 0;
            self.piep_max = 0.0;
        }
        if let Some(k) = kick {
            if self.capturing {
                self.finish(now);
            }
            self.capturing = true;
            self.t0 = k.t;
            self.peak_low = low_lin;
            self.peak_at = now;
            self.decay_at = 0.0;
            self.f0 = k.f0;
            self.f1 = k.f1;
            // A pitch read cycle by cycle over a sweep is a measurement; one
            // read after a jump in level is an estimate.
            self.trust = if k.path == 1.0 { 1.0 } else { 0.5 };
            self.flat_sum = 0.0;
            self.flat_n = 0.0;
            self.click = (k.click / 40.0).clamp(0.0, 1.0);
            self.strength = k.strength.clamp(0.0, 1.0);
        } else if self.capturing {
            if low_lin > self.peak_low {
                self.peak_low = low_lin;
                self.peak_at = now;
            }
            if self.flat_n < 3.0 {
                self.flat_sum += flatness;
                self.flat_n += 1.0;
            }

            if self.decay_at == 0.0 && low_lin < self.peak_low * 0.25 && now - self.peak_at > 0.01 {
                self.decay_at = now;
            }
            if now - self.t0 > 0.42
                || (self.decay_at > 0.0 && now - self.decay_at > 0.02 && self.flat_n >= 3.0)
            {
                self.finish(now);
            }
        }
        let mut best = 0;
        let s = [self.soft, self.hard, self.indus];
        for k in 1..3 {
            if s[k] > s[best] {
                best = k;
            }
        }
        self.kind = best as u8;
    }

    fn finish(&mut self, now: f64) {
        self.capturing = false;
        if self.flat_n < 1.0 {
            return;
        }
        self.attack = ((self.peak_at - self.t0) as f32).fmax(0.004);
        let end = if self.decay_at > 0.0 {
            self.decay_at
        } else {
            now
        };
        self.decay = (end - self.peak_at) as f32;
        self.grit = self.flat_sum / self.flat_n;
        // Pitched: the sweep starts high, or it starts in the kick range and
        // falls a long way.
        let drop = if self.f1 > 0.0 {
            self.f0 / self.f1
        } else {
            1.0
        };
        let pitched =
            ramp(self.f0, 100.0, 160.0).fmax(ramp(drop, 1.4, 2.0) * ramp(self.f0, 80.0, 110.0));
        let noisy = ramp(self.grit, 0.47, 0.57);
        let soft = 1.0 - pitched;
        let hard = pitched * (1.0 - noisy);
        let indus = pitched * noisy;
        if self.f0 > 0.0 {
            self.f0_avg = if self.f0_avg <= 0.0 {
                self.f0
            } else {
                self.f0_avg + (self.f0 - self.f0_avg) * 0.3
            };
        }
        let k = 0.35 * self.trust;
        self.measured = self.measured.saturating_add(1);
        self.soft += (soft - self.soft) * k;
        self.hard += (hard - self.hard) * k;
        self.indus += (indus - self.indus) * k;
        self.hit = true;
    }
}

pub struct Style {
    families: Vec<Family>,
    profiles: Vec<AnalysisProfile>,
    weights: Vec<f32>,
    raw: Vec<f32>,
    pub s: [f32; N_FEAT],
    pub arche: [f32; ARCH_N],
    pub look: [f32; LOOK_N],
    pub dominant: i32,
    pending: i32,
    pending_since: f64,
    pub confidence: f32,
    /// How much the SPECIFIC families' rules found, smoothed like the weights.
    evidence: f32,
    pub top: [(i32, f32); 3],
    pub kick: KickShape,
    /// THE SERVER'S GENRE, PINNED (`pin`), or -1. The family is then the
    /// served one and nothing votes against it — the classifier's rules are
    /// not run at all — while the kick's shape, the piep and the descriptors
    /// keep being measured: knowing WHAT is playing is the server's answer,
    /// hearing what it is DOING right now stays this side's job.
    pub pinned: i32,
    /// Whether the family RULES run at all. The shipped player turns them
    /// off (`rhythm_set_classify(0)`): the genre is the server's answer and
    /// nothing else — with no served genre there is no genre, the look and
    /// the archetypes ease back to neutral, `dominant` is -1. The rules are
    /// kept (and on by default) for the eval tools that measure them.
    pub classify: bool,
}

impl Style {
    pub fn new() -> Style {
        Style {
            families: Vec::new(),
            profiles: Vec::new(),
            weights: Vec::new(),
            raw: Vec::new(),
            s: [0.0; N_FEAT],
            arche: [0.0, 0.0, 1.0, 0.0, 0.0],
            look: [0.56, 0.58, 0.58, 0.5, 0.5, 0.45, 0.16],
            dominant: -1,
            pending: -1,
            pending_since: 0.0,
            confidence: 0.0,
            evidence: 0.0,
            top: [(-1, 0.0); 3],
            kick: KickShape::new(),
            pinned: -1,
            classify: true,
        }
    }

    /// The family table, flattened by style.js#familyTable:
    ///   [count, then per family: arch, flag, look x7, rangeLo, rangeHi,
    ///    groove, nTerms, then per term: op, a, b, p1, p2, p3]
    pub fn load_families(&mut self, t: &[f32]) -> bool {
        let mut fams = Vec::new();
        let mut i = 0;
        let next = |i: &mut usize| -> Option<f32> {
            let v = t.get(*i).copied();
            *i += 1;
            v
        };
        let count = match next(&mut i) {
            Some(v) if v >= 1.0 && v < 512.0 => v as usize,
            _ => return false,
        };
        for _ in 0..count {
            let arch = next(&mut i).unwrap_or(2.0) as usize;
            let flag = next(&mut i).unwrap_or(0.0);
            let tempo_free = flag > 0.5 && flag < 1.5;
            let fallback = flag > 1.5;
            let mut look = [0f32; LOOK_N];
            for l in look.iter_mut() {
                *l = next(&mut i).unwrap_or(0.5);
            }
            let lo = next(&mut i).unwrap_or(0.0);
            let hi = next(&mut i).unwrap_or(0.0);
            let groove = next(&mut i).unwrap_or(0.0).clamp(0.0, 15.0) as u8;
            let n = next(&mut i).unwrap_or(0.0) as usize;
            if n > 32 {
                return false;
            }
            let mut terms = Vec::with_capacity(n);
            for _ in 0..n {
                let op = next(&mut i).unwrap_or(0.0) as u8;
                let a = (next(&mut i).unwrap_or(0.0) as usize).fmin(N_FEAT - 1);
                let b = (next(&mut i).unwrap_or(0.0) as usize).fmin(N_FEAT - 1);
                let p1 = next(&mut i).unwrap_or(0.0);
                let p2 = next(&mut i).unwrap_or(0.0);
                let p3 = next(&mut i).unwrap_or(0.0);
                terms.push(Term {
                    op,
                    a,
                    b,
                    p1,
                    p2,
                    p3,
                });
            }
            if i > t.len() {
                return false;
            }
            fams.push(Family {
                arch: arch.fmin(ARCH_N - 1),
                tempo_free,
                fallback,
                look,
                range: (lo, hi),
                groove,
                terms,
            });
        }
        // The profiles follow the families (style.js#profileTable). An older
        // caller's table ends here: the generic profile is the only one.
        let mut profiles = Vec::new();
        if i < t.len() {
            let n = next(&mut i).unwrap_or(0.0) as usize;
            if n > 64 {
                return false;
            }
            for _ in 0..n {
                let base = i;
                let get = |k: usize, d: f32| t.get(base + k).copied().unwrap_or(d);
                if base + PROFILE_FLOATS > t.len() {
                    return false;
                }
                let mut p = AnalysisProfile::generic();
                let flags = get(1, 1.0) as u32;
                p.groove = (get(0, 0.0) as u8).fmin(4);
                p.kicks = flags & 1 != 0;
                p.half = flags & 2 != 0;
                p.double = flags & 4 != 0;
                p.beatless = flags & 8 != 0;
                p.rephase = flags & 0x80 != 0;
                p.meter = if flags & 0x10 != 0 {
                    3
                } else if flags & 0x20 != 0 {
                    4
                } else {
                    0
                };
                p.lull = get(2, 0.0).fmax(0.0);
                p.lock_conf = get(3, 0.12).fmax(0.0);
                p.kick_score = get(4, 0.55);
                p.kick_rel = get(5, 0.4);
                p.kick_click = get(6, 6.0);
                p.kick_click_scale = get(7, 14.0).fmax(0.1);
                p.kick_landed = get(8, 135.0);
                p.snare_min = get(9, 0.004);
                p.snare_ratio = get(10, 2.2);
                p.build_gain = get(11, 1.0);
                p.build_min = get(12, 0.42);
                p.spacing = get(13, 1.0).fmax(0.5);
                p.roll_gain = get(14, 1.0);
                for k in 0..8 {
                    p.down[k] = get(15 + k, p.down[k]);
                }
                for k in 0..4 {
                    p.evidence[k] = get(23 + k, p.evidence[k]).fmax(0.0);
                }
                for k in 0..crate::genre::N {
                    p.genre[k] = get(27 + k, 1.0).fmax(0.0);
                }
                p.phase_tol = get(35, 0.13).clamp(0.05, 0.3);
                p.kick_grid = get(36, 0.0).fmax(0.0);
                profiles.push(p);
                i += PROFILE_FLOATS;
            }
        }
        self.weights = vec![0.0; fams.len()];
        self.raw = vec![0.0; fams.len()];
        self.families = fams;
        self.profiles = profiles;
        self.reset();
        true
    }

    /// The server-genre-selected analysis profile, or None for the generic one.
    pub fn profile(&self, id: i32) -> Option<AnalysisProfile> {
        if id >= 0 && (id as usize) < self.profiles.len() {
            Some(self.profiles[id as usize])
        } else {
            None
        }
    }

    pub fn reset(&mut self) {
        self.kick.reset();
        self.weights.iter_mut().for_each(|w| *w = 0.0);
        self.dominant = -1;
        self.pending = -1;
        self.confidence = 0.0;
        self.evidence = 0.0;
        self.top = [(-1, 0.0); 3];
        self.pinned = -1;
        // The look and the archetypes are NOT reset: a new track eases the
        // picture from where the last one left it, rather than snapping it to
        // neutral for the length of a dissolve.
    }

    /// Pin the family to the served one (-1 releases it).
    pub fn pin(&mut self, id: i32) {
        self.pinned = if id >= 0 && (id as usize) < self.families.len() {
            id
        } else {
            -1
        };
    }

    /// How family `id` builds its groove (beat.rs DOWN_MODELS), 0 unknown.
    pub fn groove_of(&self, id: i32) -> u8 {
        self.families.get(id as usize).map_or(0, |f| f.groove)
    }

    pub fn range_of(&self, id: i32) -> Option<(f32, f32)> {
        let f = self.families.get(id as usize)?;
        if f.range.1 > f.range.0 && f.range.0 > 0.0 {
            Some(f.range)
        } else {
            None
        }
    }

    fn eval(&self, f: &Family, tempo_trust: f32) -> f32 {
        let s = &self.s;
        let mut w = 1f32;
        for t in &f.terms {
            let v = match t.op {
                0 => t.p1,
                1 => in_range(s[t.a], t.p1, t.p2, t.p3),
                2 => above(s[t.a], t.p1, t.p2),
                3 => below(s[t.a], t.p1, t.p2),
                4 => s[t.a] * t.p1,
                5 => (s[t.a] * t.p1).fmax(s[t.b] * t.p2),
                _ => 1.0,
            };
            w *= v;
            if w <= 0.0 {
                return 0.0;
            }
        }
        if !f.tempo_free {
            w *= tempo_trust;
        }
        w.fmax(0.0)
    }

    /// One output frame. `s` must already hold this frame's descriptors
    /// except the kick-shape slots, which are filled here.
    pub fn process(&mut self, locked: bool, confidence: f32, dyn_: f32, now: f64, dt: f32) {
        self.s[F_KSOFT] = self.kick.soft;
        self.s[F_KHARD] = self.kick.hard;
        self.s[F_KINDUS] = self.kick.indus;
        self.s[F_KF0] = self.kick.f0_avg;
        self.s[F_PIEP] = self.kick.piep;
        if self.families.is_empty() {
            return;
        }
        let pinned = self.pinned >= 0 && (self.pinned as usize) < self.families.len();
        let silent = !pinned && !self.classify;
        let mut sum = 0f32;
        let mut specific = 0f32;
        if silent {
            // No served genre and no live opinion allowed: every share is
            // zero, the weights decay and the look eases to neutral below.
            self.raw.iter_mut().for_each(|r| *r = 0.0);
        } else if pinned {
            for i in 0..self.families.len() {
                self.raw[i] = if i as i32 == self.pinned { 1.0 } else { 0.0 };
            }
            sum = 1.0;
            specific = 1.0;
        } else {
            let tempo_trust = if locked {
                (confidence * 1.6).clamp(0.25, 1.0)
            } else {
                0.0
            };
            for i in 0..self.families.len() {
                let w = self.eval(&self.families[i], tempo_trust);
                self.raw[i] = w;
                sum += w;
                if !self.families[i].fallback {
                    specific += w;
                }
            }
        }
        // A pinned family is eased in over most of a second whatever the
        // level: it is an answer, not an opinion waiting for evidence.
        let a = if pinned || silent {
            1.0 - (-dt / 0.8).exp()
        } else {
            (1.0 - (-dt / 2.5).exp()) * (0.04 + 0.96 * dyn_ * dyn_)
        };
        // THE SHARES ARE ONLY AS GOOD AS WHAT THEY ARE SHARES OF. Where no
        // rule fits — the grid on the wrong octave, a passage nothing
        // describes — every family reads next to nothing, and normalising
        // hands the whole of it to whichever reads least nothing: measured,
        // speedcore at 0.03 on the kick-only intro of a techno record (the
        // grid at 264, twice its tempo) took the share, read as confident,
        // and set the tempo's range there. So the weights move toward the
        // shares only as fast as there is evidence behind them, and the
        // confidence is capped by that evidence too.
        self.evidence += (specific.fmin(1.0) - self.evidence) * a;
        let ev_now = (specific / EVIDENCE_FULL).clamp(0.0, 1.0);
        if sum < 1e-4 {
            for w in self.weights.iter_mut() {
                *w *= 1.0 - a;
            }
        } else {
            let a = a * ev_now.fmax(0.1);
            for i in 0..self.weights.len() {
                self.weights[i] += (self.raw[i] / sum - self.weights[i]) * a;
            }
        }
        let mut arche = [0f32; ARCH_N];
        let mut look = [0f32; LOOK_N];
        let mut wsum = 0f32;
        let mut top = [(-1i32, -1f32); 3];
        for (i, f) in self.families.iter().enumerate() {
            let w = self.weights[i];
            if w > top[0].1 {
                top[2] = top[1];
                top[1] = top[0];
                top[0] = (i as i32, w);
            } else if w > top[1].1 {
                top[2] = top[1];
                top[1] = (i as i32, w);
            } else if w > top[2].1 {
                top[2] = (i as i32, w);
            }
            if w <= 0.0 {
                continue;
            }
            arche[f.arch] += w;
            for k in 0..LOOK_N {
                look[k] += f.look[k] * w;
            }
            wsum += w;
        }
        // Normalised, the weights of an opinion only just forming are all
        // noise: the first family to clear zero owned the whole look for a
        // frame, and the next one took it over — measured, a single-frame step
        // of 0.22 in the look of an uptempo record. So the neutral groove look
        // is blended out as the evidence (the weights' own total) comes in,
        // and the result is eased over most of a second: a renderer must never
        // see the picture it is blending toward jump.
        const NEUTRAL: [f32; LOOK_N] = [0.56, 0.58, 0.58, 0.5, 0.5, 0.45, 0.16];
        const NEUTRAL_ARCH: [f32; ARCH_N] = [0.0, 0.0, 1.0, 0.0, 0.0];
        let formed = (wsum * 4.0).clamp(0.0, 1.0);
        let norm = if wsum > 1e-6 { 1.0 / wsum } else { 0.0 };
        let a = 1.0 - (-dt / 0.8).exp();
        for k in 0..ARCH_N {
            let target = arche[k] * norm * formed + NEUTRAL_ARCH[k] * (1.0 - formed);
            self.arche[k] += (target - self.arche[k]) * a;
        }
        for k in 0..LOOK_N {
            let target = look[k] * norm * formed + NEUTRAL[k] * (1.0 - formed);
            self.look[k] += (target - self.look[k]) * a;
        }
        self.top = top;
        if pinned {
            self.dominant = self.pinned;
            self.pending = -1;
            self.confidence = 1.0;
            return;
        }
        if silent {
            self.dominant = -1;
            self.pending = -1;
            self.confidence = 0.0;
            self.top = [(-1, 0.0); 3];
            return;
        }
        let (best, best_w) = top[0];
        if self.dominant < 0 {
            self.dominant = best;
        } else if best != self.dominant && best >= 0 {
            let cur = self.weights[self.dominant as usize];
            if best_w > cur * 1.2 {
                if self.pending != best {
                    self.pending = best;
                    self.pending_since = now;
                } else if now - self.pending_since > 1.5 {
                    self.dominant = best;
                    self.pending = -1;
                }
            } else {
                self.pending = -1;
            }
        } else {
            self.pending = -1;
        }
        let t0 = top[0].1.fmax(0.0);
        let t1 = top[1].1.fmax(0.0);
        let backed = ((self.evidence - 0.05) / (EVIDENCE_FULL - 0.05)).clamp(0.0, 1.0);
        self.confidence = (t0 * 2.4 * (0.45 + 0.55 * if t0 > 1e-6 { (t0 - t1) / t0 } else { 0.0 }))
            .clamp(0.0, 1.0)
            * backed;
    }

    /// Every family's smoothed weight, in table order.
    pub fn weights(&self) -> &[f32] {
        &self.weights
    }

    /// The kick-shape half, per output frame.
    pub fn kick_frame(
        &mut self,
        kick: Option<KickSeen>,
        low_lin: f32,
        flatness: f32,
        piep: f32,
        now: f64,
    ) {
        self.kick.process(kick, low_lin, flatness, piep, now);
    }
}

impl Default for Style {
    fn default() -> Self {
        Self::new()
    }
}
