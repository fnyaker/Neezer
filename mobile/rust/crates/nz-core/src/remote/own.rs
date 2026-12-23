//! « Appareils »: the players open on one account, and taking control of one.
//!
//! `webapp/src/lib/remote/here.js` and `driving.js`, ported; the routes are
//! `neezer/webui/devices.py`'s. Between two devices of one account nothing is
//! lent: each keeps its own session, and each request names the player it is
//! about (`nz_remote::controller::Aim`). The channel, the commands and the ack
//! are the remote control's.
//!
//! - **Here**: this device says it is there while it plays or is looked at, and
//!   the SERVER sets the pace (`next`: 120 s alone on the account, 20 s with
//!   others, 60 s for a player behind a locked screen on mobile data). Silent
//!   and out of sight it says one last word, then nothing at all.
//! - **Driving**: taking control sends the other player nothing. This one is
//!   paused, its queue stays where it is, and until [`Remote::come_back`] every
//!   command of the app goes to the other ([`crate::player::Player::set_driver`]).
//!   A heart, a playlist, a search go to the server as they always did.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use nz_api::{Api, ApiError, Lane, Method};
use nz_remote::controller::{self, Aim, Controller, Phase};
use serde_json::{Value, json};
use tokio::sync::Notify;

use super::{Remote, lock, wire};
use crate::core::CoreError;
use crate::player::{self, Errand};

/// `here.js#CHANGE_MS`: a track change moves several fields at once.
const CHANGE: Duration = Duration::from_millis(400);
/// `here.js#RETRY_MS`.
const RETRY: Duration = Duration::from_secs(60);

/// One player of the account, as the list draws it.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct DeviceView {
    pub device: String,
    pub name: String,
    /// `web`, `app`, `desktop`, or `cast` for a screen of « Diffuser ».
    pub kind: String,
    /// The link's id, for a screen.
    pub id: String,
    pub online: bool,
    pub playing: bool,
    pub title: String,
    pub artists: String,
    pub cover: Option<String>,
    /// Who drives it already.
    pub driver: Option<String>,
}

/// What `GET /api/remote/devices` answers.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct DevicesView {
    /// This device's own name on the account.
    pub name: String,
    /// The other players, then the screens somebody opened.
    pub rows: Vec<DeviceView>,
}

/// One screen of « Diffuser », as its sheet draws it (`GET /api/cast/links`).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct ScreenView {
    pub id: String,
    pub device: String,
    pub name: String,
    pub url: String,
    /// `title`, `next`, `animation`.
    pub view: String,
    pub quality: String,
    pub online: bool,
    /// It has something to play already.
    pub loaded: bool,
}

/// This side's state, one per service.
#[derive(Default)]
pub(super) struct Own {
    /// The name of the player this device drives.
    pub(super) driving: Mutex<Option<String>>,
    /// What this phone is called before the person names it (its model).
    label: Mutex<String>,
    /// Something changed: say it.
    bell: Notify,
    /// The « here » loop runs.
    talking: std::sync::atomic::AtomicBool,
    /// Bumped when another device changed the hearts or the playlists while
    /// somebody looks at this one.
    pub(super) elsewhere: AtomicU64,
}

fn text(value: &Value, key: &str) -> String {
    value
        .get(key)
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_owned()
}

fn flag(value: &Value, key: &str) -> bool {
    value.get(key).and_then(Value::as_bool) == Some(true)
}

fn device_view(row: &Value, kind: &str) -> DeviceView {
    let track = row
        .get("track")
        .and_then(|track| nz_model::decode::from_value::<nz_player::Entry>(track.clone()).ok());
    DeviceView {
        device: text(row, "device"),
        name: text(row, "name"),
        kind: if kind.is_empty() {
            text(row, "kind")
        } else {
            kind.to_owned()
        },
        id: text(row, "id"),
        online: kind.is_empty() || flag(row, "online"),
        playing: flag(row, "playing"),
        title: track.as_ref().map(|t| t.title.clone()).unwrap_or_default(),
        artists: track
            .as_ref()
            .map(player::entry_artist_line)
            .unwrap_or_default(),
        cover: track.and_then(|t| t.cover),
        driver: row.get("driver").and_then(Value::as_str).map(str::to_owned),
    }
}

/// The list the sheet shows: every other player, and the screens that are open
/// or that hold something to play (`DevicesSheet.svelte#rows`).
pub(super) fn devices_view(answer: &Value) -> DevicesView {
    let rows = |key: &str| {
        answer
            .get(key)
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default()
    };
    let mut out: Vec<DeviceView> = rows("devices")
        .iter()
        .map(|row| device_view(row, ""))
        .collect();
    out.extend(
        rows("screens")
            .iter()
            .map(|row| device_view(row, "cast"))
            .filter(|row| row.online || !row.title.is_empty()),
    );
    out.retain(|row| !row.device.is_empty());
    DevicesView {
        name: text(answer, "name"),
        rows: out,
    }
}

fn screen_view(api: &Api, row: &Value) -> ScreenView {
    // From the address this app reaches the server by, its prefix included
    // (`nz_remote::host::link_url`).
    let path = text(row, "path");
    let token = path.rsplit('/').next().unwrap_or_default();
    ScreenView {
        id: text(row, "id"),
        device: text(row, "device"),
        name: text(row, "name"),
        url: format!("{}/cast/{token}", api.base_url()),
        view: text(row, "view"),
        quality: text(row, "quality"),
        online: flag(row, "online"),
        loaded: row.get("track").is_some_and(|track| !track.is_null()),
    }
}

async fn ask(
    api: &Api,
    method: Method,
    path: &str,
    body: Option<Value>,
) -> Result<Value, ApiError> {
    Ok(api
        .send::<Value, Value>(Lane::User, method, path, body.as_ref())
        .await?
        .unwrap_or(Value::Null))
}

impl Remote {
    fn wired(&self) -> Result<Arc<Api>, CoreError> {
        Ok(wire::client(&self.inner.core.api()?))
    }

    fn me_and(&self, target: &str) -> Aim {
        Aim {
            device: target.to_owned(),
            from: self.device(),
        }
    }

    /// The name of the player this device drives, while it does.
    pub fn driving(&self) -> Option<String> {
        lock(&self.inner.own.driving).clone()
    }

    /// The other players of the account. Asked while the list is on screen.
    pub async fn devices(&self) -> Result<DevicesView, CoreError> {
        let path = format!("/remote/devices?device={}", self.device());
        let answer = ask(&*self.wired()?, Method::GET, &path, None).await?;
        Ok(devices_view(&answer))
    }

    /// This device's name for the others; empty gives it its own back.
    pub async fn rename(&self, name: &str) -> Result<String, CoreError> {
        let path = format!("/remote/devices/{}", self.device());
        let body = json!({ "name": name.trim() });
        let answer = ask(&*self.wired()?, Method::PATCH, &path, Some(body)).await?;
        Ok(text(&answer, "name"))
    }

    /// Takes control of `device`: what IT plays is on screen, and nothing is
    /// sent to it. This phone's own player is paused, its queue untouched.
    pub async fn drive(&self, device: &str, name: &str) -> Result<(), CoreError> {
        let api = self.wired()?;
        let aim = self.me_and(device);
        // Asked before anything changes here: a player that does not answer
        // costs this one nothing.
        let reached = controller::attach(&api, &aim).await?;
        if !(reached.online || reached.screen) {
            return Err(CoreError::Invalid {
                detail: format!("{name} ne répond plus"),
            });
        }
        let loan = self.loan().ok_or_else(|| CoreError::Unsupported {
            feature: "remote:loan".to_owned(),
        })?;
        let local = self.player().and_then(|player| player.player());
        if let Some(local) = &local {
            local.set_driver(None);
            if local.snapshot().state != player::PlayState::Stopped {
                local.command(player::Command::Pause, 0);
            }
        }
        loan.start_own(aim, name, tokio::runtime::Handle::current());
        *lock(&self.inner.own.driving) = Some(name.to_owned());
        if let Some(local) = local {
            let service = Remote {
                inner: Arc::clone(&self.inner),
            };
            local.set_driver(Some(Arc::new(move |errand| service.errand(errand))));
        }
        // It is no player of its own while it drives.
        let _ = ask(
            &api,
            Method::POST,
            "/remote/here",
            Some(json!({ "device": self.device(), "away": true })),
        )
        .await;
        self.wake();
        Ok(())
    }

    /// What the app asked of its player while this device drives another one.
    pub fn errand(&self, errand: Errand) {
        if let Some(loan) = self.loan() {
            let _ = match errand {
                Errand::Send(command) => loan.submit(command),
                Errand::Clear => loan.clear_upcoming(),
                Errand::UndoClear => loan.undo_clear(),
            };
        }
        self.wake();
    }

    /// « Y lancer ma file »: `device` has nothing to play, and this phone's own
    /// queue starts there where it was.
    pub async fn drive_with_queue(&self, device: &str, name: &str) -> Result<(), CoreError> {
        let mine = self.player().map(|player| {
            let now = player.now();
            let queue = match player.player() {
                Some(player) => player.queue_entries(),
                None => Vec::new(),
            };
            (now, queue)
        });
        self.drive(device, name).await?;
        let (Some((now, queue)), Some(loan)) = (mine, self.loan()) else {
            return Ok(());
        };
        if queue.is_empty() {
            return Ok(());
        }
        let rows = queue.iter().map(|entry| (**entry).clone()).collect();
        let start = usize::try_from(now.index).unwrap_or(0);
        loan.submit(player::play_queue_for(rows, start, None, now.context))?;
        if now.p > 3.0 {
            loan.submit(nz_player::Command::seek(now.p))?;
        }
        self.wake();
        Ok(())
    }

    /// Back to this device: its own queue, where it was, paused.
    pub async fn come_back(&self) -> Result<(), CoreError> {
        let aim = Controller::get().and_then(|controller| controller.aim());
        if !self.let_go() {
            return Ok(());
        }
        if let (Some(aim), Ok(api)) = (aim, self.wired()) {
            let body = json!({ "device": aim.device, "from": aim.from });
            // Not delivered: the other player forgets us by itself in 20 s.
            let _ = ask(&api, Method::POST, "/remote/leave", Some(body)).await;
        }
        Ok(())
    }

    /// This device is its own player again, whoever ended it. `false` when it
    /// drove nothing.
    pub(super) fn let_go(&self) -> bool {
        if lock(&self.inner.own.driving).take().is_none() {
            return false;
        }
        if let Some(player) = self.player().and_then(|player| player.player()) {
            player.set_driver(None);
        }
        if let Some(controller) = Controller::get() {
            controller.forget();
        }
        self.inner.own.bell.notify_one();
        self.wake();
        true
    }

    /// The other player took the hand back, or is gone: read by the service's
    /// thread. The sentence to say, once.
    pub(super) fn ended_by_the_other(&self) -> Option<String> {
        let name = self.driving()?;
        let status = Controller::get()?.status();
        if status.phase() != Phase::Ended {
            return None;
        }
        self.let_go();
        Some(match status.gone {
            true => format!("{name} n'est plus disponible"),
            false => format!("{name} a repris la main"),
        })
    }

    /// The person takes this player back from the device that drives it. The
    /// links that were lent stay.
    pub async fn take_back(&self) -> Result<(), CoreError> {
        let path = format!("/remote/links?own=1&device={}", self.device());
        ask(&*self.wired()?, Method::DELETE, &path, None).await?;
        Ok(())
    }

    // -- « Diffuser » ----------------------------------------------------------------

    /// The screens this account drives.
    pub async fn screens(&self) -> Result<Vec<ScreenView>, CoreError> {
        let api = self.wired()?;
        let answer = ask(&api, Method::GET, "/cast/links", None).await?;
        let rows = answer.get("links").and_then(Value::as_array).cloned();
        Ok(rows
            .unwrap_or_default()
            .iter()
            .map(|row| screen_view(&api, row))
            .collect())
    }

    /// A new screen: its link, or the television that shows `code`.
    pub async fn screen_create(&self, code: Option<&str>) -> Result<ScreenView, CoreError> {
        let api = self.wired()?;
        let body = match code {
            Some(code) => json!({ "code": code }),
            None => json!({}),
        };
        let row = ask(&api, Method::POST, "/cast/links", Some(body)).await?;
        Ok(screen_view(&api, &row))
    }

    /// `name`, `view`, `quality`: what is `Some` changes.
    pub async fn screen_set(
        &self,
        id: &str,
        name: Option<&str>,
        view: Option<&str>,
        quality: Option<&str>,
    ) -> Result<ScreenView, CoreError> {
        let api = self.wired()?;
        let mut body = serde_json::Map::new();
        for (key, value) in [("name", name), ("view", view), ("quality", quality)] {
            if let Some(value) = value {
                body.insert(key.to_owned(), Value::from(value));
            }
        }
        let path = format!("/cast/links/{}", nz_remote::host::query_value(id));
        let row = ask(&api, Method::PATCH, &path, Some(Value::Object(body))).await?;
        Ok(screen_view(&api, &row))
    }

    /// The screen stops, its link is dead.
    pub async fn screen_cut(&self, id: &str) -> Result<(), CoreError> {
        let path = format!("/cast/links/{}", nz_remote::host::query_value(id));
        match ask(&*self.wired()?, Method::DELETE, &path, None).await {
            Err(ApiError::Http { status: 404, .. }) => Ok(()),
            answer => answer.map(|_| ()).map_err(CoreError::from),
        }
    }

    // -- « here » --------------------------------------------------------------------

    /// This phone's model, what it is called until the person names it.
    pub fn set_label(&self, label: &str) {
        *lock(&self.inner.own.label) = label.trim().to_owned();
    }

    /// Something the others should hear of changed: another title, playing or
    /// not, the app shown or hidden.
    pub fn stirred(&self) {
        self.inner.own.bell.notify_one();
    }

    /// How many times another device changed the hearts or the playlists.
    pub fn elsewhere(&self) -> u64 {
        self.inner.own.elsewhere.load(Ordering::Acquire)
    }

    /// Say « here » from now on. One loop per process; called on a runtime.
    pub fn start_here(&self) {
        if self.inner.own.talking.swap(true, Ordering::AcqRel) {
            return;
        }
        let service = Remote {
            inner: Arc::clone(&self.inner),
        };
        tokio::spawn(async move { service.talk().await });
    }

    fn word(&self) -> Option<(String, Value)> {
        let now = self.player()?.now();
        let core = &self.inner.core;
        let track = now.current.as_ref().map(super::host::slim_track);
        let key = now.current.as_ref().map(|row| row.key.clone());
        let label = lock(&self.inner.own.label).clone();
        let body = json!({
            "device": self.device(),
            "label": if label.is_empty() { super::device_label() } else { label },
            "kind": "app",
            "playing": now.playing,
            "p": (now.p * 10.0).round() / 10.0,
            "duration": now.duration,
            "volume": now.volume,
            "muted": now.muted,
            "shuffle": now.shuffle,
            "repeat": now.repeat,
            "track": track,
            "far": !core.is_foreground() && core.network().metered(),
        });
        let shape = format!("{}|{}", key.unwrap_or_default(), now.playing);
        Some((shape, body))
    }

    /// Whether this device is worth finding: it plays, or somebody looks at it.
    fn awake(&self) -> bool {
        self.inner.core.is_foreground() || self.player().is_some_and(|player| player.now().playing)
    }

    async fn talk(&self) {
        let own = &self.inner.own;
        let mut said = String::new(); // the last title and transport told
        let mut there = false; // the server believes this device is awake
        let mut rev: Option<u64> = None;
        let mut wait = Duration::from_secs(3); // not a word before the first screen
        loop {
            // A change shortens the wait; asleep, only a change ends it.
            let due = tokio::time::Instant::now() + wait;
            loop {
                let silent = !self.awake() && !there || self.driving().is_some();
                let rung = tokio::select! {
                    () = tokio::time::sleep_until(due), if !silent => false,
                    () = own.bell.notified() => true,
                };
                if self.inner.stop.load(Ordering::Acquire) {
                    return;
                }
                if !rung {
                    break;
                }
                tokio::time::sleep(CHANGE).await;
                let Some((shape, _)) = self.word() else {
                    continue;
                };
                let shown = self.inner.core.is_foreground();
                // Asleep and awake again, back in front, or another title: said now.
                if self.driving().is_none()
                    && (!there && self.awake()
                        || there && !self.awake()
                        || shown && rev.is_none()
                        || shape != said)
                {
                    break;
                }
            }
            if self.driving().is_some() || self.inner.core.me().is_none() {
                there = false;
                wait = RETRY;
                continue;
            }
            let (Some((shape, body)), Ok(api)) = (self.word(), self.wired()) else {
                wait = RETRY;
                continue;
            };
            if !self.awake() {
                // One last word, then nothing.
                let away = json!({ "device": self.device(), "away": true });
                let _ = ask(&api, Method::POST, "/remote/here", Some(away)).await;
                there = false;
                rev = None;
                wait = RETRY;
                continue;
            }
            said = shape;
            match ask(&api, Method::POST, "/remote/here", Some(body)).await {
                Ok(answer) => {
                    there = true;
                    let next = answer.get("next").and_then(Value::as_f64).unwrap_or(60.0);
                    wait = Duration::from_secs_f64(next.clamp(1.0, 600.0));
                    if flag(&answer, "driven")
                        && let Some(host) = self.host()
                    {
                        host.answer(tokio::runtime::Handle::current());
                        self.wake();
                    }
                    if self.inner.core.is_foreground() {
                        let now = answer.get("rev").and_then(Value::as_u64);
                        if rev.is_some() && now.is_some() && rev != now {
                            self.catch_up().await;
                        }
                        rev = now.or(rev);
                    }
                }
                // An older server has no such route: never again in this process.
                Err(ApiError::Http { status: 404, .. }) => return,
                Err(error) => {
                    tracing::debug!(%error, "« here » not said");
                    there = false;
                    wait = RETRY;
                }
            }
        }
    }

    /// Another device changed the hearts or the playlists: the kept copies are
    /// read again, by the mechanism a write of this device uses.
    async fn catch_up(&self) {
        self.inner.core.invalidate_playlists();
        self.inner.core.reload_hearts().await;
        self.inner.own.elsewhere.fetch_add(1, Ordering::AcqRel);
        self.wake();
    }
}
