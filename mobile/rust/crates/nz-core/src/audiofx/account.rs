//! The account's copy of the presets (`presetsync.js`): what to send, and what
//! the phone holds after an answer. The rows in `kv` stay what the card reads and
//! writes, offline or not; this file compares them with the state the account last
//! gave, so a change is seen whoever made it (the card, a remote control).
//!
//! The browser's half is the same code, line for line: both answer
//! `webapp/test/vectors/presetsync.json` with the same words. The server's half is
//! `neezer/webui/soundpresets.py`: the last write wins, a deletion is dated.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

use super::KEY_PRESETS;
use super::presets::{self, Preset};
use crate::core::CoreError;
use nz_api::Api;
use nz_cache::Cache;

/// What the phone knows of the account (`kv`).
pub const KEY_SYNC: &str = "fx.presetsSync";

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Known {
    #[serde(default)]
    pub at: i64,
    #[serde(default)]
    pub sig: String,
}

/// A change the account does not have yet.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Waiting {
    #[serde(default)]
    pub at: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sig: Option<String>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub gone: bool,
    /// The account is full: kept here, not sent again until it changes.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub refused: bool,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Sync {
    #[serde(default)]
    pub user: Option<String>,
    #[serde(default)]
    pub base: BTreeMap<String, Known>,
    #[serde(default)]
    pub pending: BTreeMap<String, Waiting>,
    #[serde(default)]
    pub last: i64,
}

/// One preset on the wire: the stored row and its date.
#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct Row {
    #[serde(default)]
    pub at: i64,
    #[serde(flatten)]
    pub preset: Preset,
}

/// What the account answers, to a read as to a write.
#[derive(Debug, Clone, Default, PartialEq, Deserialize)]
pub struct Answer {
    #[serde(default)]
    pub presets: Vec<Row>,
    #[serde(default)]
    pub limit: u32,
    #[serde(default)]
    pub refused: Vec<String>,
}

fn n3(v: f32) -> String {
    let text = format!("{:.3}", if v.is_finite() { v } else { 0.0 });
    if text == "-0.000" {
        "0.000".to_owned()
    } else {
        text
    }
}

/// What a preset IS, in one comparable line: its name, its mark, its sound.
pub fn signature(p: &Preset) -> String {
    let flag = |on: bool| if on { "1" } else { "0" };
    let bands: Vec<String> = p.bands.iter().flatten().map(|v| n3(*v)).collect();
    [
        if p.name.is_empty() {
            "Sans nom"
        } else {
            &p.name
        },
        flag(p.fav),
        flag(p.eq),
        &bands.join(","),
        &n3(p.bass.unwrap_or(0.0)),
        &p.gain.map_or("-".to_owned(), n3),
        p.gain_auto.map_or("-", flag),
        if p.norm.is_empty() { "off" } else { &p.norm },
        &p.norm_step,
    ]
    .join("|")
}

/// Another account on this phone: the presets the last one holds safely leave
/// with it, the ones it never received stay.
pub fn for_user(state: Option<Sync>, list: Vec<Preset>, user: &str) -> (Sync, Vec<Preset>) {
    let fresh = Sync {
        user: Some(user.to_owned()),
        ..Sync::default()
    };
    match state {
        Some(s) if s.user.as_deref() == Some(user) => (s, list),
        Some(s) if s.user.is_some() => {
            let kept = list
                .into_iter()
                .filter(|p| s.base.get(&p.id).is_none_or(|k| k.sig != signature(p)))
                .collect();
            (fresh, kept)
        }
        _ => (fresh, list),
    }
}

/// Compare the list with what the account holds; what differs is dated `now`.
pub fn note(state: &Sync, list: &[Preset], now: i64) -> Sync {
    // The first meeting: the presets were here before the account had any. They
    // are dated from before everything, so an old one never beats a deletion.
    let first = state.last == 0 && state.base.is_empty();
    let mut last = state.last;
    let mut at = || {
        last = if first { 1 } else { now.max(last + 1) };
        last
    };
    let mut pending = BTreeMap::new();
    let mut seen = std::collections::BTreeSet::new();
    for p in list {
        if !seen.insert(p.id.as_str()) {
            continue;
        }
        let sig = signature(p);
        if state.base.get(&p.id).is_some_and(|k| k.sig == sig) {
            continue;
        }
        let was = state
            .pending
            .get(&p.id)
            .filter(|w| w.sig.as_ref() == Some(&sig));
        let next = was.cloned().unwrap_or_else(|| Waiting {
            at: at(),
            sig: Some(sig),
            ..Waiting::default()
        });
        pending.insert(p.id.clone(), next);
    }
    for id in state.base.keys().filter(|id| !seen.contains(id.as_str())) {
        let was = state.pending.get(id).filter(|w| w.gone);
        let next = was.cloned().unwrap_or_else(|| Waiting {
            at: at(),
            gone: true,
            ..Waiting::default()
        });
        pending.insert(id.clone(), next);
    }
    Sync {
        pending,
        last,
        ..state.clone()
    }
}

/// Is there anything the account does not know (and did not refuse as it is)?
pub fn unsent(state: &Sync) -> bool {
    state.pending.values().any(|w| !w.refused)
}

/// The rows of the request, or `None`: then a read is enough. The deletions
/// first: they make the room the others may need.
pub fn outgoing(state: &Sync, list: &[Preset]) -> Option<Vec<serde_json::Value>> {
    if !unsent(state) {
        return None;
    }
    let mut gone: Vec<(&String, &Waiting)> = state.pending.iter().filter(|(_, w)| w.gone).collect();
    gone.sort_by(|a, b| (a.1.at, a.0).cmp(&(b.1.at, b.0)));
    let mut rows: Vec<serde_json::Value> = gone
        .into_iter()
        .map(|(id, w)| serde_json::json!({ "id": id, "at": w.at, "gone": true }))
        .collect();
    let mut seen = std::collections::BTreeSet::new();
    for p in list {
        let Some(w) = state.pending.get(&p.id).filter(|w| !w.gone) else {
            continue;
        };
        if !seen.insert(p.id.as_str()) {
            continue;
        }
        if let Ok(serde_json::Value::Object(mut row)) = serde_json::to_value(p) {
            row.remove("builtin");
            row.insert("at".to_owned(), w.at.into());
            rows.push(serde_json::Value::Object(row));
        }
    }
    Some(rows)
}

/// The phone's list and state after `answer`. `sent` is the state the request
/// was made from: what changed since then is kept, and still to send. The phone's
/// order is kept, what other devices added comes after.
pub fn merged(state: &Sync, list: &[Preset], answer: &Answer, sent: &Sync) -> (Sync, Vec<Preset>) {
    let theirs = || answer.presets.iter().filter(|r| !r.preset.id.is_empty());
    let mut base = BTreeMap::new();
    let mut last = state.last;
    for row in theirs() {
        base.insert(
            row.preset.id.clone(),
            Known {
                at: row.at,
                sig: signature(&row.preset),
            },
        );
        last = last.max(row.at);
    }
    let mut pending = BTreeMap::new();
    for (id, w) in &state.pending {
        if sent.pending.get(id).is_none_or(|was| was.at != w.at) {
            pending.insert(id.clone(), w.clone());
        } else if answer.refused.contains(id) {
            pending.insert(
                id.clone(),
                Waiting {
                    refused: true,
                    ..w.clone()
                },
            );
        }
    }
    let mut next: Vec<Preset> = Vec::new();
    for p in list {
        if pending.get(&p.id).is_some_and(|w| !w.gone) {
            next.push(p.clone());
        } else if let Some(row) = theirs().find(|r| r.preset.id == p.id) {
            next.push(row.preset.clone());
        }
    }
    for row in theirs() {
        let id = &row.preset.id;
        if !next.iter().any(|p| &p.id == id) && !pending.get(id).is_some_and(|w| w.gone) {
            next.push(row.preset.clone());
        }
    }
    let state = Sync {
        user: state.user.clone(),
        base,
        pending,
        last,
    };
    (state, next)
}

// -- the phone's store and the request -------------------------------------------

/// What an exchange did.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Synced {
    /// The phone's list moved.
    pub changed: bool,
    /// The account's limit when it is full and refused some, 0 otherwise.
    pub refused: u32,
}

/// This device's own presets, in the card's order.
pub fn stored(cache: &Cache) -> Vec<Preset> {
    // The card keeps JSON text; the SPA's store, and so a migration, the list.
    let stored = cache
        .kv()
        .get::<serde_json::Value>(KEY_PRESETS)
        .map(|stored| match stored {
            serde_json::Value::String(text) => text,
            list => list.to_string(),
        });
    presets::parse_presets(stored.as_deref())
}

fn keep(cache: &Cache, list: &[Preset]) {
    let _ = cache.kv().set(KEY_PRESETS, &presets::presets_json(list));
}

fn state_of(cache: &Cache) -> Option<Sync> {
    cache.kv().get::<Sync>(KEY_SYNC)
}

fn keep_state(cache: &Cache, state: &Sync) {
    let _ = cache.kv().set(KEY_SYNC, state);
}

/// The person changed the list: kept, and dated for the account.
pub fn write(cache: &Cache, list: &[Preset], now: i64) {
    keep(cache, list);
    if let Some(state) = state_of(cache).filter(|s| s.user.is_some()) {
        keep_state(cache, &note(&state, list, now));
    }
}

/// Whose changes wait on this phone, if any do.
pub fn waiting(cache: &Cache) -> Option<String> {
    state_of(cache).filter(unsent).and_then(|s| s.user)
}

/// Exchange the presets with the account: ONE request, a read when nothing
/// changed here, the changes otherwise; both answer the whole list. Offline, or
/// with a server that does not know the route yet, the changes wait on the phone.
pub async fn exchange(cache: &Cache, api: &Api, user: &str) -> Result<Synced, CoreError> {
    // One at a time: two exchanges would each settle the other's changes.
    static TURN: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());
    let _turn = TURN.lock().await;
    let before = stored(cache);
    let (state, list) = for_user(state_of(cache), before.clone(), user);
    if list != before {
        keep(cache, &list);
    }
    let sent = note(&state, &list, super::now_ms() as i64);
    keep_state(cache, &sent);
    let answer = match outgoing(&sent, &list) {
        Some(rows) => api.sound_presets_put(&rows).await?,
        None => api.sound_presets().await?,
    };
    let answer: Answer = nz_model::decode::from_value(answer).map_err(|e| CoreError::Invalid {
        detail: format!("préréglages du compte illisibles : {e}"),
    })?;
    // What the person changed while the answer travelled is in `kv`.
    let now = state_of(cache).unwrap_or_else(|| sent.clone());
    let (state, list) = merged(&now, &stored(cache), &answer, &sent);
    keep(cache, &list);
    keep_state(cache, &state);
    Ok(Synced {
        changed: list != before,
        refused: if !answer.refused.is_empty() && answer.presets.len() >= answer.limit as usize {
            answer.limit
        } else {
            0
        },
    })
}

/// The app came back, or its link did: what was changed offline leaves, a few
/// seconds after what the person is waiting for. Nothing waiting, no request.
pub(crate) fn send_waiting(
    runtime: &tokio::runtime::Handle,
    cache: Cache,
    api: std::sync::Arc<Api>,
    user: String,
) {
    runtime.spawn(async move {
        if waiting(&cache).as_deref() != Some(&user) {
            return;
        }
        tokio::time::sleep(std::time::Duration::from_secs(5)).await;
        if waiting(&cache).as_deref() == Some(&user)
            && let Err(error) = exchange(&cache, &api, &user).await
        {
            tracing::debug!(%error, "the presets still wait for the account");
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn list(v: &Value) -> Vec<Preset> {
        super::super::presets::parse_presets(Some(&v.to_string()))
    }
    fn state(v: &Value) -> Sync {
        serde_json::from_value(v.clone()).expect("a state")
    }

    /// The browser's own conversation (`webapp/test/presetsync.test.mjs`), step
    /// by step: two devices, an account, a deletion, a late clock, a full account.
    #[test]
    fn the_phone_answers_like_the_browser() {
        let steps: Vec<Value> = serde_json::from_str(include_str!(concat!(
            env!("CARGO_MANIFEST_DIR"),
            "/../../../../webapp/test/vectors/presetsync.json"
        )))
        .expect("the vectors");
        assert!(steps.len() > 40, "{} steps", steps.len());
        for (i, s) in steps.iter().enumerate() {
            let out = &s["out"];
            let mine = list(&s["list"]);
            match s["op"].as_str().unwrap() {
                "forUser" => {
                    let was = (!s["state"].is_null()).then(|| state(&s["state"]));
                    let (st, l) = for_user(was, mine, s["user"].as_str().unwrap());
                    assert_eq!(
                        (st, l),
                        (state(&out["state"]), list(&out["list"])),
                        "step {i}"
                    );
                }
                "note" => {
                    let got = note(&state(&s["state"]), &mine, s["now"].as_i64().unwrap());
                    assert_eq!(got, state(out), "step {i}");
                }
                "outgoing" => {
                    let got = outgoing(&state(&s["state"]), &mine);
                    let ids = |rows: &[Value]| -> Vec<(Value, Value, bool)> {
                        rows.iter()
                            .map(|r| (r["id"].clone(), r["at"].clone(), r["gone"] == true))
                            .collect()
                    };
                    assert_eq!(
                        got.as_deref().map(ids),
                        out.as_array().map(|rows| ids(rows)),
                        "step {i}"
                    );
                    if let (Some(got), Some(want)) = (got, out.as_array()) {
                        assert_eq!(list(&got.into()), list(&want.clone().into()), "step {i}");
                    }
                }
                "merged" => {
                    let answer: Answer =
                        nz_model::decode::from_value(s["answer"].clone()).expect("an answer");
                    let (st, l) = merged(&state(&s["state"]), &mine, &answer, &state(&s["sent"]));
                    assert_eq!(
                        (st, l),
                        (state(&out["state"]), list(&out["list"])),
                        "step {i}"
                    );
                }
                other => panic!("{other}"),
            }
        }
    }

    /// A server that answers nulls costs a field, never the list.
    #[test]
    fn a_null_field_is_not_the_end_of_the_list() {
        let answer: Answer = nz_model::decode::from_str(
            r#"{"presets":[{"id":"p1","name":"Casque","at":5,"fav":null,"gain":null,"normStep":null,"bands":[0,0,0,0,0,0,0,0,0,0]}],"refused":null,"limit":200}"#,
        )
        .expect("read");
        assert_eq!(answer.presets[0].preset.name, "Casque");
        assert_eq!(answer.presets[0].at, 5);
    }

    /// Two phones of one person and the real server (`tools/perf_api.py`): what
    /// one saves the other gets, what one deletes does not come back, and a
    /// visit where nothing changed is a read. Without the server, not run.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn two_phones_and_the_real_server() {
        use crate::core::testing::{Bench, TempDir};
        let bench = Bench::start(false);
        if matches!(bench, Bench::Fake(_)) {
            eprintln!("no python server here: not run");
            return;
        }
        let dirs = [TempDir::new("presets-a"), TempDir::new("presets-b")];
        let mut phones = Vec::new();
        for dir in &dirs {
            let core = dir.core("test");
            core.set_server(&bench.base()).await.expect("set_server");
            core.login("bench", "Bench1").await.expect("login");
            phones.push(core);
        }
        let user = phones[0].me().unwrap().user.id.to_string();
        let sync = |i: usize| {
            let (cache, api) = (phones[i].cache().clone(), phones[i].api().unwrap());
            let user = user.clone();
            async move { exchange(&cache, &api, &user).await.expect("exchanged") }
        };
        let names = |i: usize| -> Vec<String> {
            stored(phones[i].cache())
                .into_iter()
                .map(|p| p.name)
                .collect()
        };
        let mut mine = Preset {
            id: "pa1".into(),
            name: "Casque".into(),
            builtin: false,
            bass: Some(0.2),
            gain: Some(-3.0),
            gain_auto: Some(true),
            norm: "low".into(),
            norm_step: "low-medium".into(),
            ..presets::preset_items(&[])[1].clone()
        };
        write(phones[0].cache(), std::slice::from_ref(&mine), 1_000);
        // The same preset, saved on the other phone before either had an account.
        mine.id = "pb1".into();
        let night = Preset {
            id: "pb2".into(),
            name: "Nuit".into(),
            fav: true,
            ..mine.clone()
        };
        write(phones[1].cache(), &[mine.clone(), night.clone()], 1_000);

        assert!(!sync(0).await.changed);
        assert!(sync(1).await.changed, "« Casque » is the account's row now");
        assert_eq!(names(1).len(), 2, "{:?}", names(1));
        assert!(sync(0).await.changed);
        assert_eq!(names(0), ["Casque", "Nuit"]);
        let got = stored(phones[0].cache());
        assert_eq!(got[1], night, "every value of it, through the server");
        assert!(
            waiting(phones[0].cache()).is_none(),
            "the next visit is a read"
        );

        write(phones[0].cache(), &got[1..], super::super::now_ms() as i64);
        assert_eq!(waiting(phones[0].cache()), Some(user.clone()));
        sync(0).await;
        sync(1).await;
        assert_eq!(names(1), ["Nuit"], "deleted on one, gone from the other");
    }
}
