//! What a download keeps besides its audio: its sleeve and its loudness.
//!
//! The SPA stores both with the file (`lib/offline.js#downloadOnce`: `primeGain`
//! then `cacheCover`), puts back a sleeve that went missing 20 s after a launch
//! (`repairMissingCovers`), and asks the loudness of a set by lots of 100
//! (`actions.js#downloadTracks`). Without them a phone in a plane played its
//! downloads at uneven volumes, behind grooves for sleeves.
//!
//! One thread, `nz-keep`, walks what is missing: the loudness of the titles
//! queued (`POST /gains`), then one sleeve per picture of the titles that ARE on
//! the device. Everything goes on `Lane::Bulk`: one request at a time, behind
//! the person's own and flagged `X-NS-Background` (rule 1). It is a thread
//! joined at the shutdown for the reason `nz-bulk` is one (`nz_offline::Stop`).
//! With nothing missing a pass costs no request.

use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Duration;

use nz_api::{Api, Lane, Method};
use nz_model::Gains;
use serde::{Deserialize, Serialize};
use tracing::{debug, warn};

use super::{Inner, lock, now_ms};

/// What the walk is counted under: never the player's own (untagged) bytes,
/// which the link meter reads.
pub const TAG_KEEP: &str = "downloads.keep";

/// One set's loudness, under `offline.gain.<kind>:<id>`. Its own key, like the
/// aliases: a store written by an older build reads unchanged, and the first
/// pass asks for what it lacks.
pub(super) const KEY_GAIN_PREFIX: &str = "offline.gain.";

/// `REPAIR_DELAY_MS`: the first screen has the link to itself. A download asked
/// meanwhile starts the walk at once.
const START_DELAY: Duration = Duration::from_secs(20);
/// `GAIN_BATCH`: what one `POST /gains` carries, the server's own bound.
const GAIN_BATCH: usize = 100;
/// `NULL_TTL`: « no loudness known » is an answer, asked again after a week.
const NULL_TTL_MS: i64 = 7 * 24 * 60 * 60 * 1000;

/// The loudness of one title, and when it was learnt.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub(super) struct KeptGain {
    pub id: String,
    #[serde(default)]
    pub gain: Option<f64>,
    #[serde(default)]
    pub at: i64,
}

impl KeptGain {
    fn fresh(&self, now: i64) -> bool {
        self.gain.is_some() || now - self.at < NULL_TTL_MS
    }
}

pub(super) type KeptGains = HashMap<String, Vec<KeptGain>>;

/// The thread's own memory: what it need not look at again.
#[derive(Default)]
struct Seen {
    /// Pinned, or refused by the server for this process.
    covers: HashSet<String>,
    /// Asked and failed in this process: a server that refuses is not stormed.
    gains: HashSet<String>,
}

pub(super) fn run(inner: &Arc<Inner>) {
    let mut seen = Seen::default();
    inner.keep_bell.wait(START_DELAY);
    while !inner.keep_stop.stopped() {
        pass(inner, &mut seen);
        // Rung by a queued set, a landed title, a removal and the link's return.
        inner.keep_bell.wait(Duration::MAX);
    }
}

fn pass(inner: &Arc<Inner>, seen: &mut Seen) {
    release_covers(inner, seen);
    let Some(handle) = lock(&inner.runtime).clone() else {
        return;
    };
    // `None`: the app is closing. `Some(())`: done, or the link went; it rings.
    let _ = inner.keep_stop.drive(&handle, async {
        let Ok(api) = inner.core.api() else {
            return;
        };
        let api = api.with_tag(TAG_KEEP);
        while api.is_online() && ask_gains(inner, &api, seen).await {}
        // Listed again after each: a title that landed meanwhile joins.
        while api.is_online()
            && let Some(url) = next_cover(inner, seen)
        {
            match inner.core.keep_cover(&api, &url).await {
                Err(cause) if api.is_online() => {
                    debug!(%cause, url, "a downloaded sleeve was not kept");
                }
                // The link went: this one is asked again when it is back.
                Err(_) => return,
                Ok(()) => {}
            }
            seen.covers.insert(url);
        }
    });
}

/// One lot of the loudness nobody knows yet. `false` = nothing left to ask.
async fn ask_gains(inner: &Arc<Inner>, api: &Api, seen: &mut Seen) -> bool {
    let now = now_ms();
    let wanted: Vec<(String, String)> = {
        let labels = lock(&inner.labels);
        let gains = lock(&inner.gains);
        labels
            .iter()
            // An episode has no loudness (`gaincache.js#keyOf`).
            .filter(|(context, _)| !context.starts_with("show:"))
            .flat_map(|(context, queued)| {
                let known: HashSet<&str> = gains
                    .get(context)
                    .into_iter()
                    .flatten()
                    .filter(|kept| kept.fresh(now))
                    .map(|kept| kept.id.as_str())
                    .collect();
                queued
                    .tracks
                    .iter()
                    .filter(|label| {
                        !known.contains(label.id.as_str()) && !seen.gains.contains(&label.id)
                    })
                    .map(|label| (context.clone(), label.id.clone()))
                    .collect::<Vec<_>>()
            })
            .take(GAIN_BATCH)
            .collect()
    };
    if wanted.is_empty() {
        return false;
    }
    let mut ids: Vec<String> = Vec::with_capacity(wanted.len());
    for (_, id) in &wanted {
        if !ids.contains(id) {
            ids.push(id.clone());
        }
    }
    let body = serde_json::json!({ "ids": ids });
    let answer: Gains = match api
        .send(Lane::Bulk, Method::POST, "/gains", Some(&body))
        .await
    {
        Ok(answer) => answer.unwrap_or_default(),
        Err(cause) => {
            debug!(%cause, "the loudness of the downloads was not learnt");
            if api.is_online() {
                seen.gains.extend(ids);
            }
            return false;
        }
    };
    let mut learnt: KeptGains = HashMap::new();
    for (context, id) in wanted {
        let gain = answer.gains.get(&id).copied().flatten();
        learnt
            .entry(context)
            .or_default()
            .push(KeptGain { id, gain, at: now });
    }
    for (context, kept) in learnt {
        // The set may have been taken back while the answer travelled.
        if lock(&inner.labels).contains_key(&context) {
            store_gains(inner, &context, kept);
        }
    }
    true
}

/// The sleeve of a title on the device that is not kept yet.
fn next_cover(inner: &Inner, seen: &Seen) -> Option<String> {
    let downloaded = Arc::clone(&inner.worker.snapshot().downloaded);
    lock(&inner.labels)
        .values()
        .flat_map(|queued| queued.tracks.iter())
        .filter(|label| downloaded.contains(&label.id))
        .filter_map(|label| label.cover.as_ref())
        .find(|url| !url.is_empty() && !seen.covers.contains(*url))
        .cloned()
}

/// `gcCovers`: the sleeves no download uses any more go back to the LRU.
fn release_covers(inner: &Inner, seen: &mut Seen) {
    let released = std::mem::take(&mut *lock(&inner.released));
    if released.is_empty() {
        return;
    }
    let used: HashSet<String> = lock(&inner.labels)
        .values()
        .flat_map(|queued| queued.tracks.iter())
        .filter_map(|label| label.cover.clone())
        .collect();
    for url in released.difference(&used) {
        seen.covers.remove(url);
        if let Err(cause) = inner.core.release_cover(url) {
            debug!(%cause, url, "a sleeve was not given back");
        }
    }
}

/// Adds what was learnt about `context` to its blob (one statement), and hands
/// it to the player ([`crate::core::Core::kept_gain`]).
pub(super) fn store_gains(inner: &Inner, context: &str, learnt: Vec<KeptGain>) {
    {
        let mut gains = lock(&inner.gains);
        let kept = gains.entry(context.to_owned()).or_default();
        let fresh: HashSet<&str> = learnt.iter().map(|gain| gain.id.as_str()).collect();
        kept.retain(|gain| !fresh.contains(gain.id.as_str()));
        kept.extend(learnt);
        let key = format!("{KEY_GAIN_PREFIX}{context}");
        if let Err(error) = inner.core.cache().kv().set(&key, &*kept) {
            warn!(context, %error, "loudness of the downloads not stored");
        }
    }
    publish(inner);
}

pub(super) fn forget_gains(inner: &Inner, context: &str) {
    if lock(&inner.gains).remove(context).is_some() {
        let key = format!("{KEY_GAIN_PREFIX}{context}");
        if let Err(error) = inner.core.cache().kv().delete(&key) {
            warn!(context, %error, "loudness of a removed set not dropped");
        }
    }
}

pub(super) fn load_gains<'a>(
    cache: &nz_cache::Cache,
    contexts: impl Iterator<Item = &'a String>,
) -> KeptGains {
    contexts
        .filter_map(|context| {
            let kept = cache
                .kv()
                .get::<Vec<KeptGain>>(&format!("{KEY_GAIN_PREFIX}{context}"))?;
            Some((context.clone(), kept))
        })
        .collect()
}

/// The numbers the player reads, by stream id AND by row id: a queue holds
/// either.
pub(super) fn publish(inner: &Inner) {
    let mut known: HashMap<String, f32> = lock(&inner.gains)
        .values()
        .flatten()
        .filter_map(|kept| Some((kept.id.clone(), kept.gain? as f32)))
        .collect();
    for (stream, row) in lock(&inner.aliases).values().flatten() {
        if let Some(gain) = known.get(stream).copied() {
            known.insert(row.clone(), gain);
        }
    }
    inner.core.set_kept_gains(known);
}
