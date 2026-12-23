//! Audio effects: the equalizer, the bass lift, the gain and its forecast, mono
//! and balance, the output's verdict — the SPA's `AudioEffects.svelte` and the rules
//! behind it, on the phone's own player.
//!
//! Owned by **MB12** (docs/agents/mobile.md, "Module and file ownership").
//!
//! # What is where
//!
//! - The SOUND is `nz-audio`'s chain — the same `nscore::dsp::Chain` the desktop
//!   uses (`docs/agents/playback.md`, D6). Nothing here filters a sample: this
//!   module owns the SETTINGS (what the person chose, persisted) and the meter's
//!   session. Whether they can saturate is `nz_audio`'s forecast, the page's
//!   formula (`docs/agents/playback.md`, « La prévision de saturation »).
//! - The SETTINGS the player already persists live in `player.audio()`
//!   (`AudioSettings`, MB3b) and are written through it, never around it: one
//!   copy, applied by the player's worker, so a fader reaches the sound without
//!   the screen waiting on the mixer.
//! - What `AudioSettings` does not carry — the equalizer's switch, the curve
//!   while it is off, the crossfade's length while it is off, the skip fade, the
//!   output mode and the verdicts — lives in `kv` under the SPA's own key names,
//!   so a person who migrated from the web app finds their setup where they left
//!   it (rule 7).
//!
//! # The order of a change
//!
//! 1. the new value goes to `kv` (one write, the SPA's key);
//! 2. `player.audio()` is patched and handed to `Player::set_audio`, which applies
//!    it to the engine's atomics at once and persists it on its own worker — the
//!    mixer reads those atomics at the top of the next buffer, which is what
//!    makes "a fader changes the sound within one buffer" true;
//! 3. the screen is answered with the state it should draw, computed from what
//!    was written.

pub mod account;
pub mod meter;
pub mod output;
pub mod pan;
pub mod presets;

use std::sync::{Arc, Mutex};

use crate::core::Core;
use crate::player::{AudioSettings, Normalization, Player, TRIM_DB, TRIM_DB_MAX, TRIM_DB_MIN};

pub use account::Synced;
pub use meter::{
    BAND_CEIL_DB, BAND_FLOOR_DB, BANDS, EQ_FREQS, MeterFrame, MeterSession, MeterSink,
};
pub use output::{
    Glitch, Mode, Path, Plan, Route, Verdict, Verdicts, Why, kind_label, normalize_route,
};
pub use pan::{describe_balance, describe_pan};
pub use presets::{
    AppliedChain, Builtin, Chain, EQ_BAND_COUNT, EQ_MAX_DB, EQ_MIN_DB, Preset, active_preset_id,
    apply_preset, is_builtin, preset_items, preset_needs_update, save_preset, updated_preset,
};

/// The device's own keys, the SPA's spelling (`stores.js`, `pan.js`,
/// `output.js`). A key outside this list is never written.
pub const KEY_EQ_ENABLED: &str = "fx.eq.enabled";
pub const KEY_EQ_BANDS: &str = "fx.eq.bands";
pub const KEY_BASS: &str = "fx.bass";
/// The « Gain » bar in dB, and « Gain automatique ».
pub const KEY_GAIN: &str = "fx.gain";
pub const KEY_GAIN_AUTO: &str = "fx.gainAuto";
/// The level every version knows; an in-between is stored as its lower
/// neighbour here plus its own name in [`KEY_NORMALIZE_STEP`].
pub const KEY_NORMALIZE: &str = "fx.normalize";
pub const KEY_NORMALIZE_STEP: &str = "fx.normalizeStep";
/// The notch the switch comes back to (`stores.js#lastNormalization`).
pub const KEY_NORMALIZE_LAST: &str = "fx.normalizeLast";
pub const KEY_MONO: &str = "audio.mono";
pub const KEY_BALANCE: &str = "audio.balance";
pub const KEY_FADE_ENABLED: &str = "fade.enabled";
pub const KEY_FADE_SECONDS: &str = "fade.seconds";
pub const KEY_FADE_ON_SKIP: &str = "fade.onSkip";
pub const KEY_FADE_SKIP_SECONDS: &str = "fade.skipSeconds";
pub const KEY_TRIM: &str = "fade.trim";
pub const KEY_TRIM_DB: &str = "fade.trimDb";
pub const KEY_OUTPUT: &str = "audio.output";
pub const KEY_PRESETS: &str = "fx.presets";
/// When each preset was last chosen on this phone (id → ms): the sheet's order.
pub const KEY_PRESETS_USED: &str = "fx.presetsUsed";
pub const KEY_VERDICTS: &str = "audio.glitchRoutes";

/// The bass lift's ceiling: the SPA stores 0..1 and the graph asks for
/// `bass * 12` dB of shelf (`graph.js#bassDb`).
pub const BASS_MAX_DB: f32 = 12.0;
/// The « Gain » bar: ±20 dB by half decibels (`loudness.js#clampPreamp`).
pub const GAIN_MAX_DB: f32 = 20.0;
pub fn clamp_gain(db: f32) -> f32 {
    if db.is_finite() {
        ((db * 2.0).round() / 2.0).clamp(-GAIN_MAX_DB, GAIN_MAX_DB)
    } else {
        0.0
    }
}
/// The crossfade's range in seconds (`AudioEffects.svelte`'s slider: 0..12).
pub const CROSSFADE_MAX_S: f32 = 12.0;
/// …and the skip fade's: 0..5 (`crossfadeSkipSeconds`).
pub const SKIP_FADE_MAX_S: f32 = 5.0;

/// Unique across devices, and across two saves of the same millisecond.
fn new_preset_id() -> String {
    static COUNT: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
    let salt = std::hash::BuildHasher::hash_one(
        &std::collections::hash_map::RandomState::new(),
        COUNT.fetch_add(1, std::sync::atomic::Ordering::Relaxed),
    );
    format!("p{}{:05x}", now_ms() as u64, salt & 0xf_ffff)
}

/// The audio-effects settings, resolved: every field is a real value, the SPA's
/// default when the person never chose one.
#[derive(Debug, Clone, PartialEq)]
pub struct FxSettings {
    /// The equalizer's switch (`fx.eq.enabled`, default off).
    pub eq_enabled: bool,
    /// The ten band gains in dB, ±16 (`fx.eq.bands`), kept while the switch is
    /// off — that is what makes the switch reversible.
    pub bands: Vec<f32>,
    /// The bass lift, 0..1 (`fx.bass`).
    pub bass: f32,
    /// The « Gain » bar, in dB (`fx.gain`), kept while the automatic one holds it.
    pub gain_db: f32,
    /// « Gain automatique » (`fx.gainAuto`).
    pub gain_auto: bool,
    /// `off` or one of the five notches, `low` … `high` (`loudness.js#NORM_NOTCHES`).
    pub normalization: String,
    /// The mono fold (`audio.mono`).
    pub mono: bool,
    /// −1 … 1 (`audio.balance`).
    pub balance: f32,
    /// `fade.enabled`.
    pub crossfade_enabled: bool,
    /// The overlap in seconds, remembered while the switch is off
    /// (`fade.seconds`, default 6).
    pub crossfade_s: f32,
    /// `fade.onSkip`.
    pub crossfade_on_skip: bool,
    /// The manual skip's overlap, 0..5 (`fade.skipSeconds`, default 1.5).
    pub crossfade_skip_s: f32,
    /// `fade.trim` (the SPA's default is ON).
    pub trim: bool,
    /// The silence threshold, dBFS, −70…−25 (`fade.trimDb`, default −45).
    pub trim_db: f32,
    /// `auto` | `direct` | `graph` (`audio.output`).
    pub output: String,
}

impl Default for FxSettings {
    fn default() -> Self {
        FxSettings {
            eq_enabled: false,
            bands: vec![0.0; BANDS],
            bass: 0.0,
            gain_db: 0.0,
            gain_auto: false,
            normalization: "off".to_owned(),
            mono: false,
            balance: 0.0,
            crossfade_enabled: false,
            crossfade_s: 6.0,
            crossfade_on_skip: true,
            crossfade_skip_s: 1.5,
            trim: true,
            trim_db: TRIM_DB as f32,
            output: "auto".to_owned(),
        }
    }
}

impl FxSettings {
    /// Every value in range, whatever a stored row or a caller said.
    pub fn clamped(mut self) -> FxSettings {
        if self.bands.len() != BANDS {
            self.bands = vec![0.0; BANDS];
        }
        for band in self.bands.iter_mut() {
            *band = if band.is_finite() {
                band.clamp(EQ_MIN_DB, EQ_MAX_DB)
            } else {
                0.0
            };
        }
        self.bass = if self.bass.is_finite() {
            self.bass.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.gain_db = clamp_gain(self.gain_db);
        self.balance = pan::clamp_balance(f64::from(self.balance)) as f32;
        self.crossfade_s = if self.crossfade_s.is_finite() {
            self.crossfade_s.clamp(0.0, CROSSFADE_MAX_S)
        } else {
            0.0
        };
        self.crossfade_skip_s = if self.crossfade_skip_s.is_finite() {
            self.crossfade_skip_s.clamp(0.0, SKIP_FADE_MAX_S)
        } else {
            0.0
        };
        self.normalization = Normalization::parse(&self.normalization)
            .as_str()
            .to_owned();
        self.trim_db = if self.trim_db.is_finite() {
            self.trim_db.round().clamp(TRIM_DB_MIN, TRIM_DB_MAX)
        } else {
            TRIM_DB as f32
        };
        if !matches!(self.output.as_str(), "auto" | "direct" | "graph") {
            self.output = "auto".to_owned();
        }
        self
    }

    /// The chain a preset is compared to (`eqpresets.js#chain`).
    pub fn chain(&self) -> Chain<'_> {
        Chain {
            eq: self.eq_enabled,
            bands: &self.bands,
            bass: self.bass,
            gain: self.gain_db,
            gain_auto: self.gain_auto,
            norm: &self.normalization,
        }
    }

    /// The ten bands the ENGINE is given: the curve while the equalizer is on,
    /// silence (a flat, bypassed chain) while it is off.
    pub fn effective_bands(&self) -> Vec<f32> {
        if self.eq_enabled {
            self.bands.clone()
        } else {
            vec![0.0; BANDS]
        }
    }

    /// Patch what the player persists from these settings, keeping the fields
    /// this card does not own (the quality, the podcast speed, the metered cap).
    pub fn to_audio(&self, current: &AudioSettings) -> AudioSettings {
        AudioSettings {
            eq_db: self.effective_bands(),
            eq_preset: None,
            bass_db: self.bass * BASS_MAX_DB,
            gain_db: self.gain_db,
            gain_auto: self.gain_auto,
            mono: self.mono,
            balance: self.balance,
            normalization: Normalization::parse(&self.normalization),
            crossfade_s: if self.crossfade_enabled {
                self.crossfade_s
            } else {
                0.0
            },
            skip_fade_s: if self.crossfade_on_skip {
                self.crossfade_skip_s
            } else {
                0.0
            },
            trim_silence: self.trim,
            trim_db: self.trim_db,
            ..current.clone()
        }
    }
}

/// `(fx.normalize, fx.normalizeStep)` for an effective level.
pub fn split_norm(level: &str) -> (&'static str, &'static str) {
    let (base, step) = Normalization::parse(level).audio().split();
    (base.as_str(), step)
}

/// The effective level behind a stored or received pair.
pub fn join_norm(level: &str, step: &str) -> &'static str {
    nz_audio::Normalization::join(level, step).as_str()
}

/// The stored level, `None` when the person never chose one on this device.
fn stored_norm(kv: &nz_cache::Kv<'_>) -> Option<String> {
    let level = kv.get::<String>(KEY_NORMALIZE)?;
    let step = kv.get::<String>(KEY_NORMALIZE_STEP).unwrap_or_default();
    Some(join_norm(&level, &step).to_owned())
}

/// The state the card draws, all in one record: what it costs one read.
#[derive(Debug, Clone, PartialEq)]
pub struct FxState {
    pub settings: FxSettings,
    /// The presets in the card's order (the five built-ins, then the person's).
    pub presets: Vec<Preset>,
    /// The preset the chain matches, if any.
    pub active_preset: Option<String>,
    /// When each was last chosen on this phone (id → ms).
    pub presets_used: std::collections::BTreeMap<String, i64>,
    /// The route playing now, and what the app decided to do with it.
    pub route: Route,
    pub plan: Plan,
    /// The stored verdicts still on record, newest first.
    pub verdicts: Vec<Verdict>,
    /// The silence threshold the server is asked to measure at, dBFS (the
    /// settings' own, whole dB).
    pub trim_db: i32,
    /// The notch the normalisation's switch comes back to.
    pub normalization_last: String,
    /// What the « Gain » bar holds for the title playing, dB: its own value, or
    /// the automatic one.
    pub gain_shown: f64,
    /// `none` | `possible` | `sure`.
    pub risk: &'static str,
}

/// The audio-effects service, over the core and the ONE player.
///
/// Built per call (it holds two `Arc`s and no state); the meter's thread lives in
/// [`AudioFx::start_meter`]'s session, which the caller keeps — the app keeps one
/// per process.
pub struct AudioFx {
    core: Arc<Core>,
    player: Arc<Player>,
}

impl AudioFx {
    pub fn new(core: Arc<Core>, player: Arc<Player>) -> AudioFx {
        AudioFx { core, player }
    }

    pub fn core(&self) -> &Arc<Core> {
        &self.core
    }

    pub fn player(&self) -> &Arc<Player> {
        &self.player
    }

    /// This device's settings: `kv` first, then the fields the player persists
    /// (the quality, the speed) where the card does not own them.
    pub fn settings(&self) -> FxSettings {
        let kv = self.core.cache().kv();
        let audio = self.player.audio();
        let bands: Vec<f32> = kv
            .get::<Vec<f32>>(KEY_EQ_BANDS)
            .unwrap_or_else(|| vec![0.0; BANDS]);
        let stored_enabled = kv.get::<bool>(KEY_EQ_ENABLED).unwrap_or(false);
        FxSettings {
            eq_enabled: stored_enabled,
            bands,
            bass: kv.get::<f64>(KEY_BASS).unwrap_or(0.0) as f32,
            gain_db: kv.get::<f64>(KEY_GAIN).unwrap_or(audio.gain_db.into()) as f32,
            gain_auto: kv.get::<bool>(KEY_GAIN_AUTO).unwrap_or(audio.gain_auto),
            normalization: stored_norm(&kv)
                .unwrap_or_else(|| audio.normalization.as_str().to_owned()),
            mono: kv.get::<bool>(KEY_MONO).unwrap_or(audio.mono),
            balance: kv.get::<f64>(KEY_BALANCE).unwrap_or(audio.balance as f64) as f32,
            crossfade_enabled: kv
                .get::<bool>(KEY_FADE_ENABLED)
                .unwrap_or(audio.crossfade_s > 0.0),
            crossfade_s: kv.get::<f64>(KEY_FADE_SECONDS).map(|v| v as f32).unwrap_or(
                if audio.crossfade_s > 0.0 {
                    audio.crossfade_s
                } else {
                    6.0
                },
            ),
            crossfade_on_skip: kv
                .get::<bool>(KEY_FADE_ON_SKIP)
                .unwrap_or(audio.skip_fade_s > 0.0),
            crossfade_skip_s: kv
                .get::<f64>(KEY_FADE_SKIP_SECONDS)
                .map(|v| v as f32)
                .unwrap_or(if audio.skip_fade_s > 0.0 {
                    audio.skip_fade_s
                } else {
                    1.5
                }),
            // The SPA's own default is ON (`stores.js#trimSilence`), so a device
            // that never chose reads ON, not the player's own quieter default.
            trim: kv.get::<bool>(KEY_TRIM).unwrap_or(true),
            trim_db: kv
                .get::<f64>(KEY_TRIM_DB)
                .map(|v| v as f32)
                .unwrap_or(audio.trim_db),
            output: kv
                .get::<String>(KEY_OUTPUT)
                .unwrap_or_else(|| "auto".to_owned()),
        }
        .clamped()
    }

    /// The crossfade block as the card shows it, from `kv` (the SPA's keys) over
    /// what the player holds: `(crossfade_s, skip_fade_s)` for
    /// [`AudioSettings`]. The player calls it when it opens, so a fade the web
    /// app or the migration left in `kv` is the one the engine plays with — the
    /// card read `kv` and showed « Fondu enchaîné » ON while the player kept its
    /// own `crossfade_s = 0` until the person happened to touch the card.
    pub(crate) fn stored_fade(kv: &nz_cache::Kv<'_>, audio: &AudioSettings) -> (f32, f32) {
        let settings = FxSettings {
            crossfade_enabled: kv
                .get::<bool>(KEY_FADE_ENABLED)
                .unwrap_or(audio.crossfade_s > 0.0),
            crossfade_s: kv.get::<f64>(KEY_FADE_SECONDS).map(|v| v as f32).unwrap_or(
                if audio.crossfade_s > 0.0 {
                    audio.crossfade_s
                } else {
                    6.0
                },
            ),
            crossfade_on_skip: kv
                .get::<bool>(KEY_FADE_ON_SKIP)
                .unwrap_or(audio.skip_fade_s > 0.0),
            crossfade_skip_s: kv
                .get::<f64>(KEY_FADE_SKIP_SECONDS)
                .map(|v| v as f32)
                .unwrap_or(if audio.skip_fade_s > 0.0 {
                    audio.skip_fade_s
                } else {
                    1.5
                }),
            ..FxSettings::default()
        }
        .clamped();
        let fade = settings.to_audio(audio);
        (fade.crossfade_s, fade.skip_fade_s)
    }

    /// The silence trim as the card shows it (`fade.trim`, the SPA's default ON,
    /// and `fade.trimDb`), for the player to PLAY with: `(trim, trim_db)`. The
    /// card read `kv` and showed « Couper les silences » ON while a player that
    /// never had the card touched kept its own `trim_silence = false` — so the
    /// phone never asked `/api/audio/edges/<id>` where the web asks it on every
    /// title (docs/parity/04-playback.md A9). Same rule as [`Self::stored_fade`].
    pub(crate) fn stored_trim(kv: &nz_cache::Kv<'_>, audio: &AudioSettings) -> (bool, f32) {
        let trim = kv.get::<bool>(KEY_TRIM).unwrap_or(true);
        let trim_db = kv
            .get::<f64>(KEY_TRIM_DB)
            .map(|v| v as f32)
            .unwrap_or(audio.trim_db);
        let trim_db = if trim_db.is_finite() {
            trim_db.round().clamp(TRIM_DB_MIN, TRIM_DB_MAX)
        } else {
            audio.trim_db
        };
        (trim, trim_db)
    }

    /// The equaliser, the bass lift and the normalisation as the card shows them:
    /// a migrated curve was drawn ON over an engine that stayed flat.
    pub(crate) fn stored_chain(kv: &nz_cache::Kv<'_>, audio: AudioSettings) -> AudioSettings {
        let enabled = kv.get::<bool>(KEY_EQ_ENABLED);
        let bass = kv.get::<f64>(KEY_BASS);
        let level = stored_norm(kv);
        let gain = kv.get::<f64>(KEY_GAIN);
        let gain_auto = kv.get::<bool>(KEY_GAIN_AUTO);
        let chain = FxSettings {
            eq_enabled: enabled.unwrap_or(false),
            bands: kv
                .get::<Vec<f32>>(KEY_EQ_BANDS)
                .unwrap_or_else(|| vec![0.0; BANDS]),
            bass: bass.unwrap_or(0.0) as f32,
            gain_db: gain.unwrap_or(audio.gain_db.into()) as f32,
            gain_auto: gain_auto.unwrap_or(audio.gain_auto),
            normalization: level.clone().unwrap_or_default(),
            ..FxSettings::default()
        }
        .clamped()
        .to_audio(&audio);
        AudioSettings {
            eq_db: enabled.map_or(audio.eq_db, |_| chain.eq_db),
            bass_db: bass.map_or(audio.bass_db, |_| chain.bass_db),
            gain_db: chain.gain_db,
            gain_auto: chain.gain_auto,
            normalization: level.map_or(audio.normalization, |_| chain.normalization),
            ..audio
        }
    }

    /// Write one setting and apply it. The screen answers from what was written.
    pub fn save(&self, settings: FxSettings) -> FxSettings {
        let settings = settings.clamped();
        let kv = self.core.cache().kv();
        // One write per key, the SPA's own names: a failure here is the device's
        // storage, and the value still applies for this session (the SPA's own
        // rule for a private-mode localStorage).
        let _ = kv.set(KEY_EQ_ENABLED, &settings.eq_enabled);
        let _ = kv.set(KEY_EQ_BANDS, &settings.bands);
        let _ = kv.set(KEY_BASS, &f64::from(settings.bass));
        let _ = kv.set(KEY_GAIN, &f64::from(settings.gain_db));
        let _ = kv.set(KEY_GAIN_AUTO, &settings.gain_auto);
        let (level, step) = split_norm(&settings.normalization);
        let _ = kv.set(KEY_NORMALIZE, &level);
        let _ = kv.set(KEY_NORMALIZE_STEP, &step);
        if level != "off" {
            let _ = kv.set(KEY_NORMALIZE_LAST, &settings.normalization);
        }
        let _ = kv.set(KEY_MONO, &settings.mono);
        let _ = kv.set(KEY_BALANCE, &f64::from(settings.balance));
        let _ = kv.set(KEY_FADE_ENABLED, &settings.crossfade_enabled);
        let _ = kv.set(KEY_FADE_SECONDS, &f64::from(settings.crossfade_s));
        let _ = kv.set(KEY_FADE_ON_SKIP, &settings.crossfade_on_skip);
        let _ = kv.set(KEY_FADE_SKIP_SECONDS, &f64::from(settings.crossfade_skip_s));
        let _ = kv.set(KEY_TRIM, &settings.trim);
        let _ = kv.set(KEY_TRIM_DB, &f64::from(settings.trim_db));
        let _ = kv.set(KEY_OUTPUT, &settings.output);
        // The player applies it to the engine's atomics at once and persists it
        // on its own worker: the next buffer carries the new curve.
        let audio = settings.to_audio(&self.player.audio());
        self.player.set_audio(audio);
        settings
    }

    /// The notch the normalisation's switch comes back to.
    pub fn last_normalization(&self) -> String {
        let stored = self.core.cache().kv().get::<String>(KEY_NORMALIZE_LAST);
        match stored.as_deref().map(Normalization::parse) {
            None | Some(Normalization::Off) => "medium".to_owned(),
            Some(level) => level.as_str().to_owned(),
        }
    }

    /// The whole card's state, including the presets and the output's verdict.
    pub fn state(&self) -> FxState {
        let settings = self.settings();
        let trim_db = settings.trim_db.round() as i32;
        let custom = self.custom_presets();
        let items = preset_items(&custom);
        let active = active_preset_id(&items, settings.chain());
        let route = self.route();
        let verdicts = self.verdicts();
        let plan = output::decide_output(
            true,
            Mode::parse(&settings.output),
            &route,
            &verdicts,
            now_ms(),
        );
        let (risk, gain_shown) = self.player.sound_forecast();
        FxState {
            settings,
            presets: items,
            active_preset: active,
            presets_used: self.presets_used(),
            route,
            plan,
            verdicts: verdicts
                .active(now_ms())
                .into_iter()
                .map(|(_, v)| v)
                .collect(),
            trim_db,
            normalization_last: self.last_normalization(),
            gain_shown,
            risk: risk.as_str(),
        }
    }

    /// This device's own presets, in the card's order.
    pub fn custom_presets(&self) -> Vec<Preset> {
        account::stored(self.core.cache())
    }

    pub fn write_presets(&self, custom: &[Preset]) {
        account::write(self.core.cache(), custom, now_ms() as i64);
    }

    /// Exchange the presets with the account (`account::exchange`). A remote
    /// control's loan is not a person: nothing leaves, nothing comes.
    pub async fn sync_presets(&self) -> Result<Synced, crate::core::CoreError> {
        let Some(me) = self.core.me().filter(|me| me.remote.is_none()) else {
            return Ok(Synced::default());
        };
        account::exchange(self.core.cache(), &*self.core.api()?, &me.user.id).await
    }

    /// Does the account miss something this phone changed?
    pub fn presets_unsent(&self) -> bool {
        account::waiting(self.core.cache()).is_some()
    }

    /// When each preset was last chosen here.
    pub fn presets_used(&self) -> std::collections::BTreeMap<String, i64> {
        let kv = self.core.cache().kv();
        kv.get(KEY_PRESETS_USED).unwrap_or_default()
    }

    /// The preset was chosen: first in the sheet. Forgets the deleted ones.
    pub fn use_preset_now(&self, id: &str) {
        let custom = self.custom_presets();
        let mut used = self.presets_used();
        used.retain(|k, _| custom.iter().any(|p| &p.id == k));
        if custom.iter().any(|p| p.id == id) {
            used.insert(id.to_owned(), now_ms() as i64);
        }
        let _ = self.core.cache().kv().set(KEY_PRESETS_USED, &used);
    }

    /// « Renommer »: the same preset, under a name nobody else has.
    pub fn rename_preset(&self, id: &str, name: &str) -> bool {
        let mut custom = self.custom_presets();
        let Some(index) = custom.iter().position(|p| p.id == id) else {
            return false;
        };
        if name.trim().is_empty() {
            return false;
        }
        let others: Vec<Preset> = custom.iter().filter(|p| p.id != id).cloned().collect();
        custom[index].name = presets::free_name(name, &others);
        self.write_presets(&custom);
        true
    }

    pub fn favourite_preset(&self, id: &str, on: bool) -> bool {
        let mut custom = self.custom_presets();
        let Some(preset) = custom.iter_mut().find(|p| p.id == id) else {
            return false;
        };
        preset.fav = on;
        self.write_presets(&custom);
        true
    }

    /// « Dupliquer »: a built-in's copy is a preset of mine.
    pub fn copy_preset(&self, id: &str) -> Option<Preset> {
        let mut custom = self.custom_presets();
        let items = preset_items(&custom);
        let source = items.iter().find(|p| p.id == id)?;
        let copy = Preset {
            id: new_preset_id(),
            name: presets::free_name(&source.name, &items),
            fav: false,
            builtin: false,
            bass: source.bass.or(Some(0.0)),
            gain: source.gain.or(Some(0.0)),
            ..source.clone()
        };
        custom.push(copy.clone());
        self.write_presets(&custom);
        Some(copy)
    }

    /// « Annuler » after « Supprimer »: the row as it was, where it was.
    pub fn restore_preset(&self, preset: Preset, index: usize) {
        let mut custom = self.custom_presets();
        if custom.iter().all(|p| p.id != preset.id) {
            custom.insert(index.min(custom.len()), preset);
            self.write_presets(&custom);
        }
    }

    /// "Enregistrer comme…": the whole chain, under a name.
    pub fn save_preset(&self, name: &str) -> Option<Preset> {
        let mut custom = self.custom_presets();
        let settings = self.settings();
        let id = new_preset_id();
        let saved = {
            let chain = settings.chain();
            presets::save_preset(&mut custom, name, chain, &id)
        }?;
        self.write_presets(&custom);
        // Selecting the stored row: a re-save keeps the stored id, not the one
        // that was just proposed.
        Some(
            custom
                .iter()
                .find(|p| p.name.eq_ignore_ascii_case(&saved.name))
                .cloned()
                .unwrap_or(saved),
        )
    }

    /// "Mettre à jour": the curve and the lift into the person's own preset.
    pub fn update_preset(&self, id: &str) -> Option<Preset> {
        let mut custom = self.custom_presets();
        let current = self.settings();
        let chain = current.chain();
        let stored = custom.iter().find(|p| p.id == id)?.clone();
        let next = updated_preset(&stored, chain)?;
        let index = custom.iter().position(|p| p.id == id)?;
        custom[index] = next.clone();
        self.write_presets(&custom);
        Some(next)
    }

    /// "Supprimer": forget one of the person's own.
    pub fn delete_preset(&self, id: &str) -> bool {
        let mut custom = self.custom_presets();
        let before = custom.len();
        custom.retain(|p| p.id != id);
        let removed = custom.len() != before;
        if removed {
            self.write_presets(&custom);
        }
        removed
    }

    /// Apply a preset: its curve, its switch, its lift and its level — then the
    /// settings are written like any other change.
    pub fn apply_preset(&self, id: &str) -> Option<FxSettings> {
        let custom = self.custom_presets();
        let items = preset_items(&custom);
        let preset = items.iter().find(|p| p.id == id)?.clone();
        let mut settings = self.settings();
        let applied: AppliedChain = apply_preset(&preset, &settings.bands);
        settings.eq_enabled = applied.eq;
        settings.bands = applied.bands;
        settings.bass = applied.bass;
        settings.normalization = applied.norm;
        settings.gain_db = applied.gain;
        settings.gain_auto = applied.gain_auto.unwrap_or(settings.gain_auto);
        Some(self.save(settings))
    }

    /// The route the platform reported (`Player::set_route` wrote it).
    pub fn route(&self) -> Route {
        let route = self.player.route();
        let mut normalized = normalize_route(&route.kind, &route.name, &route.conn, "native");
        if route.kind.is_empty() {
            normalized = Route::default();
        }
        normalized
    }

    /// The output's mode, as stored.
    pub fn mode(&self) -> Mode {
        Mode::parse(&self.settings().output)
    }

    pub fn verdicts(&self) -> Verdicts {
        let stored = self.core.cache().kv().get::<String>(KEY_VERDICTS);
        output::parse_verdicts(stored.as_deref())
    }

    pub fn write_verdicts(&self, verdicts: &Verdicts) {
        let _ = self
            .core
            .cache()
            .kv()
            .set(KEY_VERDICTS, &output::verdicts_json(verdicts));
    }

    /// A fault measured on the output playing now. Answers whether that changes
    /// what plays (only in `auto`).
    pub fn report_glitch(&self, why: String, ratio: Option<f64>) -> bool {
        let mut verdicts = self.verdicts();
        let route = self.route();
        let changed = output::report_glitch(
            &mut verdicts,
            &route,
            Glitch { why, ratio },
            now_ms(),
            self.mode(),
        );
        self.write_verdicts(&verdicts);
        changed
    }

    /// At a track change: retry the processed path if the verdict is due.
    pub fn retry_if_due(&self) -> bool {
        let mut verdicts = self.verdicts();
        let route = self.route();
        let retried = output::retry_if_due(&mut verdicts, &route, now_ms(), self.mode());
        if retried {
            self.write_verdicts(&verdicts);
        }
        retried
    }

    /// "Réessayer maintenant" on the card.
    pub fn retry_now(&self) {
        let mut verdicts = self.verdicts();
        let route = self.route();
        output::retry_now(&mut verdicts, &route.key, now_ms());
        self.write_verdicts(&verdicts);
    }

    /// Forget one output's verdict.
    pub fn forget_glitch(&self, key: &str) {
        let mut verdicts = self.verdicts();
        output::forget(&mut verdicts, key, now_ms());
        self.write_verdicts(&verdicts);
    }

    /// Start the meter: the card's own tap subscription, its own thread. The
    /// caller keeps the session and stops it when the card leaves.
    ///
    /// The chain measures its peak and reduction only while a card holds the
    /// meter: the session switches it back off when it stops or is dropped
    /// (MB12: "nothing at all while the card is closed"). Two cards open at
    /// once share it, and the last one to leave switches it off.
    pub fn start_meter(&self, sink: Arc<dyn MeterSink>) -> Option<MeterSession> {
        let tap = self.player.subscribe_tap()?;
        meter_hold(&self.player);
        let holder = Arc::clone(&self.player);
        let release: Box<dyn FnOnce() + Send> = Box::new(move || meter_release(&holder));
        let player = Arc::clone(&self.player);
        let chain: meter::ChainReading = Arc::new(move || {
            let meter = player.chain_meter();
            (meter.peak_db, meter.reduction_db)
        });
        // The forecast is worked out again only when a setting, the title or the
        // volume moved: the readings come at the display's rate.
        let player = Arc::clone(&self.player);
        let kept = Mutex::new(None);
        let forecast: meter::ForecastReading = Arc::new(move || {
            let key = (player.audio(), player.sound_key());
            let mut kept = kept.lock().unwrap_or_else(|err| err.into_inner());
            match &*kept {
                Some((of, answer)) if *of == key => *answer,
                _ => {
                    let (risk, gain) = player.sound_forecast();
                    *kept = Some((key, (risk.as_str(), gain)));
                    (risk.as_str(), gain)
                }
            }
        });
        Some(MeterSession::start(tap, chain, forecast, sink).on_stop(release))
    }
}

/// How many cards hold each player's chain meter, by the player's address. A
/// holder keeps its `Arc<Player>` until it releases, so an address is never
/// reused while it is counted here.
static METER_USERS: Mutex<Vec<(usize, usize)>> = Mutex::new(Vec::new());

fn meter_key(player: &Player) -> usize {
    std::ptr::from_ref(player) as usize
}

/// One more card reads the chain: the first one switches it on.
fn meter_hold(player: &Player) {
    let mut users = METER_USERS.lock().unwrap_or_else(|err| err.into_inner());
    let key = meter_key(player);
    match users.iter_mut().find(|(k, _)| *k == key) {
        Some((_, count)) => *count += 1,
        None => {
            users.push((key, 1));
            player.set_meter(true);
        }
    }
}

/// One card left: the last one switches the chain's measuring off.
fn meter_release(player: &Player) {
    let mut users = METER_USERS.lock().unwrap_or_else(|err| err.into_inner());
    let key = meter_key(player);
    if let Some(index) = users.iter().position(|(k, _)| *k == key) {
        users[index].1 -= 1;
        if users[index].1 == 0 {
            users.swap_remove(index);
            player.set_meter(false);
        }
    }
}

/// How many cards hold this player's chain meter right now (0: it is off).
pub fn meter_users(player: &Player) -> usize {
    let users = METER_USERS.lock().unwrap_or_else(|err| err.into_inner());
    let key = meter_key(player);
    users
        .iter()
        .find(|(k, _)| *k == key)
        .map_or(0, |(_, count)| *count)
}

/// Milliseconds since the epoch: the same clock the SPA's `Date.now()` uses, so a
/// verdict stored by the web app and one stored here compare.
pub fn now_ms() -> f64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as f64)
        .unwrap_or(0.0)
}

#[cfg(test)]
mod tests;
