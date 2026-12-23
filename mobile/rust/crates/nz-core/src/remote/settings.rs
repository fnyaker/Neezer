//! The settings a controller may MIRROR — and the ones it may never touch.
//!
//! `webapp/src/lib/remote/settings.js`'s rule, ported to the phone's store: the
//! controlled player publishes the device settings it lends, the controller shows
//! them in its own Réglages and sends back what it changes there. The list is
//! EXPLICIT — a setting is lent only by being named in [`MIRRORED`] — and it is
//! the SPA's own, less the eight that set something this app does not have: the
//! worlds and the projector (`viz.world`, `viz.quality`, `viz.showStyle`,
//! `viz.fullBleed`, `viz.flash`, `viz.screen.*`). A controller only shows what
//! the player published, so a key that is not here is not offered, and one that
//! arrives anyway changes nothing.
//!
//! Never lent, whatever the level: `viz.flash.ack`, `viz.lookahead` (a latency of
//! THIS device's output path), `audio.output`/`audio.glitchRoutes` (which path the
//! sound takes to THIS device's speakers), `ui.*` and `recent.*` (this device's
//! look and this person's history) and the transport (`player.volume`,
//! `player.muted`, `player.shuffle`, `player.repeat`), which travels as commands.
//!
//! Every write takes the path the phone's own screens take — `AudioFx::save` for
//! the sound, `Player::set_audio` for the rung, [`Core::set_local_setting`] for
//! the rest — so the player hears it now and a value of the wrong SHAPE is
//! refused with the cause Réglages gives.

use std::collections::BTreeMap;
use std::sync::Arc;

use serde_json::{Value, json};

use crate::audiofx::{self, AudioFx};
use crate::core::{Core, CoreError};
use crate::player::{Player, Quality};
use crate::settings::LocalSettings;

/// The device settings a controller may see and change, in the SPA's spelling.
pub const MIRRORED: &[&str] = &[
    // the pictures — a `read` loan may choose these
    "viz.mode",
    "viz.palette",
    "viz.intensity",
    "viz.beat",
    "viz.fps",
    "viz.scope.orientation",
    "viz.scope.colour",
    "viz.eco",
    // the sound and the stream — `full`
    audiofx::KEY_EQ_ENABLED,
    audiofx::KEY_EQ_BANDS,
    audiofx::KEY_BASS,
    audiofx::KEY_GAIN,
    audiofx::KEY_GAIN_AUTO,
    audiofx::KEY_NORMALIZE,
    audiofx::KEY_NORMALIZE_STEP,
    audiofx::KEY_PRESETS,
    audiofx::KEY_FADE_ENABLED,
    audiofx::KEY_FADE_SECONDS,
    audiofx::KEY_FADE_ON_SKIP,
    audiofx::KEY_FADE_SKIP_SECONDS,
    audiofx::KEY_TRIM,
    audiofx::KEY_TRIM_DB,
    "player.quality",
    "podcast.speeds",
    "cache.prefetch",
    "cache.prefetchCount",
    "cache.limit",
    "offline.quality",
    "offline.onlyDownloaded",
];

/// The level a setting needs: the animations from `read`, everything else from
/// `full` (`remote.py#READ_SETTING_PREFIXES`).
pub fn setting_level(key: &str) -> &'static str {
    if key.starts_with("viz.") {
        "read"
    } else {
        "full"
    }
}

/// A gain or a duration as the SPA writes it: an `f32` widened as it is prints
/// `0.10000000149`, which never compares equal to what the controller sent.
fn tidy(value: f32) -> f64 {
    (f64::from(value) * 1000.0).round() / 1000.0
}

/// Every mirrored setting as this device holds it, in the SPA's shape and
/// spellings — what a host publishes (`snapshotSettings`).
///
/// An unset key publishes its DEFAULT: a controller that opens its own Réglages
/// on a fresh player shows the values the owner's would, instead of an empty
/// card. The sound's keys need the player, which owns them.
pub fn snapshot(core: &Arc<Core>, player: Option<&Arc<Player>>) -> Value {
    let local = LocalSettings::read(core);
    let speeds: BTreeMap<String, f64> = core
        .podcast_speeds()
        .into_iter()
        .map(|(show, rate)| (show, tidy(rate)))
        .collect();
    let mut out = json!({
        "viz.mode": local.viz_mode,
        "viz.palette": local.viz_palette,
        "viz.intensity": local.viz_intensity,
        "viz.beat": local.viz_beat,
        "viz.fps": local.viz_fps,
        "viz.scope.orientation": local.viz_scope_orientation,
        "viz.scope.colour": local.viz_scope_colour,
        "viz.eco": local.eco,
        "player.quality": local.quality,
        "podcast.speeds": speeds,
        "cache.prefetch": local.prefetch,
        "cache.prefetchCount": local.prefetch_count,
        "cache.limit": local.cache_limit,
        "offline.quality": local.download_quality,
        "offline.onlyDownloaded": local.offline_only,
    });
    if let Some(player) = player {
        let audio = AudioFx::new(Arc::clone(core), Arc::clone(player));
        let fx = audio.settings();
        out["player.quality"] = json!(player.audio().quality.setting());
        out[audiofx::KEY_EQ_ENABLED] = json!(fx.eq_enabled);
        out[audiofx::KEY_EQ_BANDS] = fx.bands.iter().map(|db| tidy(*db)).collect();
        out[audiofx::KEY_BASS] = json!(tidy(fx.bass));
        out[audiofx::KEY_GAIN] = json!(tidy(fx.gain_db));
        out[audiofx::KEY_GAIN_AUTO] = json!(fx.gain_auto);
        let (level, step) = audiofx::split_norm(&fx.normalization);
        out[audiofx::KEY_NORMALIZE] = json!(level);
        out[audiofx::KEY_NORMALIZE_STEP] = json!(step);
        let mut presets = json!(audio.custom_presets());
        for preset in presets.as_array_mut().into_iter().flatten() {
            for db in preset["bands"].as_array_mut().into_iter().flatten() {
                *db = json!(db.as_f64().map(|db| tidy(db as f32)));
            }
            preset["bass"] = json!(preset["bass"].as_f64().map(|bass| tidy(bass as f32)));
        }
        out[audiofx::KEY_PRESETS] = presets;
        out[audiofx::KEY_FADE_ENABLED] = json!(fx.crossfade_enabled);
        out[audiofx::KEY_FADE_SECONDS] = json!(tidy(fx.crossfade_s));
        out[audiofx::KEY_FADE_ON_SKIP] = json!(fx.crossfade_on_skip);
        out[audiofx::KEY_FADE_SKIP_SECONDS] = json!(tidy(fx.crossfade_skip_s));
        out[audiofx::KEY_TRIM] = json!(fx.trim);
        out[audiofx::KEY_TRIM_DB] = json!(tidy(fx.trim_db));
    }
    out
}

/// Apply one `set` a controller sent. `None` for a key this build does not lend.
pub fn apply(
    core: &Arc<Core>,
    player: Option<&Arc<Player>>,
    key: &str,
    value: &Value,
) -> Option<Result<(), CoreError>> {
    if !MIRRORED.contains(&key) {
        return None;
    }
    let done = match player {
        Some(player) if key == "player.quality" => value
            .as_str()
            .and_then(Quality::from_setting)
            .map(|quality| {
                let mut audio = player.audio();
                audio.quality = quality;
                player.set_audio(audio);
            }),
        _ if key == "podcast.speeds" => speeds(core, value),
        _ if key.starts_with("fx.") || key.starts_with("fade.") => {
            player.and_then(|player| sound(core, player, key, value))
        }
        _ => return Some(core.set_local_setting(key, value.clone()).map(|_| ())),
    };
    Some(done.ok_or_else(|| CoreError::Invalid {
        detail: format!("{key} : valeur refusée"),
    }))
}

/// One key of the audio-effects card, through the card's own save (which clamps
/// it and hands it to the engine). `None` when the value has not its shape
/// (`commands.js#acceptableSetting`).
fn sound(core: &Arc<Core>, player: &Arc<Player>, key: &str, value: &Value) -> Option<()> {
    let audio = AudioFx::new(Arc::clone(core), Arc::clone(player));
    if key == audiofx::KEY_PRESETS {
        value.as_array()?;
        audio.write_presets(&audiofx::presets::parse_presets(Some(&value.to_string())));
        return Some(());
    }
    let mut fx = audio.settings();
    let before = fx.clone();
    let number = || value.as_f64().map(|number| number as f32);
    match key {
        audiofx::KEY_EQ_ENABLED => fx.eq_enabled = value.as_bool()?,
        audiofx::KEY_EQ_BANDS => {
            let bands = value.as_array()?;
            if bands.len() != fx.bands.len() {
                return None;
            }
            fx.bands = bands
                .iter()
                .map(|db| db.as_f64().map(|db| db as f32))
                .collect::<Option<_>>()?;
        }
        audiofx::KEY_BASS => fx.bass = number()?,
        audiofx::KEY_GAIN => fx.gain_db = number()?,
        audiofx::KEY_GAIN_AUTO => fx.gain_auto = value.as_bool()?,
        // The two halves of one level arrive as two writes, the step first for
        // an in-between (`stores.js#normalization`): each is stored, and the
        // pair is what plays.
        audiofx::KEY_NORMALIZE | audiofx::KEY_NORMALIZE_STEP => {
            core.cache().kv().set(key, &value.as_str()?).ok()?;
            fx.normalization = audio.settings().normalization;
            if key == audiofx::KEY_NORMALIZE_STEP && fx.normalization == before.normalization {
                return Some(());
            }
        }
        audiofx::KEY_FADE_ENABLED => fx.crossfade_enabled = value.as_bool()?,
        audiofx::KEY_FADE_SECONDS => fx.crossfade_s = number()?,
        audiofx::KEY_FADE_ON_SKIP => fx.crossfade_on_skip = value.as_bool()?,
        audiofx::KEY_FADE_SKIP_SECONDS => fx.crossfade_skip_s = number()?,
        audiofx::KEY_TRIM => fx.trim = value.as_bool()?,
        audiofx::KEY_TRIM_DB => fx.trim_db = number()?,
        _ => return None,
    }
    audio.save(fx);
    Some(())
}

/// The shows' rates, whole (the SPA's store is one map): a show the controller
/// left out is back at 1.
fn speeds(core: &Core, value: &Value) -> Option<()> {
    let wanted = value.as_object()?;
    for (show, _) in core.podcast_speeds() {
        if !wanted.contains_key(&show) {
            core.set_podcast_speed(&show, 1.0).ok()?;
        }
    }
    for (show, rate) in wanted {
        core.set_podcast_speed(show, rate.as_f64()? as f32).ok()?;
    }
    Some(())
}
