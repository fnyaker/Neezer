//! How fast a podcast plays — `webapp/src/lib/speed.js`, ported.
//!
//! The SPA keeps a rate per SHOW, never per episode and never for music: a
//! person who listens at 1,5× wants the next episode of that show at 1,5× too,
//! and nobody wants an album at 1,5×.
//!
//! Three rules, each one from the SPA:
//!
//! - **The key is the SHOW.** `channel_id`, else the album's provider id; an old
//!   queue may lack one, and then the rate is simply not remembered (rather than
//!   remembered for every episode of the app).
//! - **A value is only believed if the engine can play it**: 0.5–4, anything else
//!   reads as 1 (`sane`). A stored value written by a build whose list was
//!   different is a number, not a crash.
//! - **1 forgets the entry** — a rate nobody chose is not a setting to keep.
//!
//! The store is `nz-cache`'s typed key/value table (`core.cache().kv()`), the
//! SPA's `localStorage`: one JSON map under one key, so a change is one row.

use std::collections::BTreeMap;

use crate::core::{Core, CoreError};

/// The kv key the whole map lives under: the SPA's own (`stores.js`), which is
/// also what the desktop app and the migration write.
pub const KV_KEY: &str = "podcast.speeds";
/// Where this app kept them before, so a migrated speed was written to one key
/// and read from the other. Read over [`KV_KEY`] (a speed chosen here since the
/// migration wins) until the next choice folds the two into one row.
const OLD_KEY: &str = "nowplaying.podcast_speeds";
/// The rows every account shared, the older app's last (it wins).
pub(crate) const SHARED: [&str; 2] = [KV_KEY, OLD_KEY];

/// The rates the menu offers — `speed.js#SPEEDS`, smallest first.
pub const SPEEDS: [f32; 8] = [0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0];

/// A stored rate, or 1: the SPA's `sane`, applied on the way IN and on the way
/// OUT (a value written by hand in the kv file is not trusted either).
pub(super) fn sane(rate: f32) -> f32 {
    if rate.is_finite() && (0.5..=4.0).contains(&rate) {
        rate
    } else {
        1.0
    }
}

/// The rate `show` is played at.
pub(super) fn speed_for(core: &Core, show: &str) -> f32 {
    let show = show.trim();
    if show.is_empty() {
        return 1.0;
    }
    map(core).get(show).map(|rate| sane(*rate)).unwrap_or(1.0)
}

/// Every remembered rate, show first — what the reconcile step reads.
pub(super) fn all(core: &Core) -> Vec<(String, f32)> {
    let mut rows: Vec<(String, f32)> = map(core)
        .into_iter()
        .map(|(show, rate)| (show, sane(rate)))
        .collect();
    rows.sort_by(|a, b| a.0.cmp(&b.0));
    rows
}

/// Remembers `rate` for `show`; 1 forgets it.
pub(super) fn set_speed(core: &Core, show: &str, rate: f32) -> Result<(), CoreError> {
    let show = show.trim();
    if show.is_empty() {
        // No show, no key: remembering it would play every episode of the app at
        // this rate, which is exactly what the per-show rule exists to prevent.
        return Ok(());
    }
    let mut speeds = map(core);
    let rate = sane(rate);
    if rate == 1.0 {
        speeds.remove(show);
    } else {
        speeds.insert(show.to_owned(), rate);
    }
    write(core, &key(core), &speeds).map_err(|error| CoreError::Internal {
        detail: format!("{KV_KEY} : {error}"),
    })
}

/// One map per account (the web scopes its `podcast.speeds` the same way); the
/// key every account shared, for nobody.
fn key(core: &Core) -> String {
    core.me()
        .map_or_else(|| KV_KEY.to_owned(), |me| of(me.user.id.as_str()))
}

fn of(id: &str) -> String {
    format!("{KV_KEY}.{id}")
}

/// `speeds` in the row `key`, then the shared rows it was read from go: only
/// once its rates are in the new one.
fn write(core: &Core, key: &str, speeds: &BTreeMap<String, f32>) -> Result<(), nz_cache::Error> {
    let kv = core.cache().kv();
    kv.set(key, speeds)?;
    for shared in SHARED {
        if shared != key {
            kv.delete(shared)?;
        }
    }
    Ok(())
}

/// The speeds an install kept for whoever used it are `id`'s.
pub(crate) fn adopt(core: &Core, id: &str) {
    let speeds = read(core, SHARED);
    if !speeds.is_empty()
        && let Err(error) = write(core, &of(id), &speeds)
    {
        tracing::warn!(%error, "the podcast speeds were not handed over");
    }
}

fn read(core: &Core, keys: [&str; 2]) -> BTreeMap<String, f32> {
    let kv = core.cache().kv();
    let mut speeds = BTreeMap::new();
    for key in keys {
        speeds.extend(kv.get::<BTreeMap<String, f32>>(key).unwrap_or_default());
    }
    speeds
}

/// The whole map, as the device has it (an unreadable entry reads as empty, rule
/// 7: a value written by an older build is not a crash). A shared row still
/// here is this person's: another one's is purged when they sign in.
fn map(core: &Core) -> BTreeMap<String, f32> {
    let mut speeds = read(core, SHARED);
    speeds.extend(
        core.cache()
            .kv()
            .get::<BTreeMap<String, f32>>(&key(core))
            .filter(|_| core.me().is_some())
            .unwrap_or_default(),
    );
    speeds
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::CoreConfig;
    use std::path::PathBuf;

    fn core(tag: &str) -> (PathBuf, Core) {
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../target/nz-nowplaying-tests")
            .join(format!("{}-speed-{tag}", std::process::id()));
        let _ = std::fs::remove_dir_all(&path);
        std::fs::create_dir_all(path.join("data")).expect("data");
        std::fs::create_dir_all(path.join("cache")).expect("cache");
        let core = Core::new(CoreConfig {
            data_dir: path.join("data"),
            cache_dir: path.join("cache"),
            app_version: "0.0.0".into(),
            version_code: 2_000_001,
            sdk_int: 35,
            device_name: "test".into(),
        })
        .expect("the core");
        (path, core)
    }

    /// A rate is remembered per show, 1 forgets it, and an impossible rate is
    /// never stored.
    #[test]
    fn a_rate_belongs_to_its_show() {
        let (dir, core) = core("per-show");
        assert_eq!(speed_for(&core, "show-a"), 1.0);
        set_speed(&core, "show-a", 1.5).expect("store");
        set_speed(&core, "show-b", 2.0).expect("store");
        assert_eq!(speed_for(&core, "show-a"), 1.5);
        assert_eq!(speed_for(&core, "show-b"), 2.0);
        assert_eq!(
            all(&core),
            vec![("show-a".to_owned(), 1.5), ("show-b".to_owned(), 2.0)]
        );

        set_speed(&core, "show-a", 1.0).expect("forget");
        assert_eq!(speed_for(&core, "show-a"), 1.0);
        assert_eq!(all(&core), vec![("show-b".to_owned(), 2.0)]);

        set_speed(&core, "show-c", 9.0).expect("a wild rate");
        assert_eq!(
            speed_for(&core, "show-c"),
            1.0,
            "1 forgets, it does not store 9"
        );
        assert_eq!(speed_for(&core, ""), 1.0, "no show, no rate");

        core.shutdown();
        let _ = std::fs::remove_dir_all(dir);
    }

    /// The value survives a restart: it is the device's own store, not the
    /// process's memory (rule 7).
    #[test]
    fn a_rate_survives_a_reopen() {
        let (dir, core) = core("reopen");
        set_speed(&core, "42", 1.75).expect("store");
        core.shutdown();
        let again = Core::new(CoreConfig {
            data_dir: dir.join("data"),
            cache_dir: dir.join("cache"),
            app_version: "0.0.0".into(),
            version_code: 2_000_001,
            sdk_int: 35,
            device_name: "test".into(),
        })
        .expect("the core again");
        assert_eq!(speed_for(&again, "42"), 1.75);
        again.shutdown();
        let _ = std::fs::remove_dir_all(dir);
    }

    /// The menu's rates are the SPA's own list.
    #[test]
    fn the_offered_rates_are_the_spas() {
        assert_eq!(SPEEDS, [0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0]);
        for rate in SPEEDS {
            assert_eq!(sane(rate), rate);
        }
        assert_eq!(sane(0.2), 1.0);
        assert_eq!(sane(f32::NAN), 1.0);
    }
}
