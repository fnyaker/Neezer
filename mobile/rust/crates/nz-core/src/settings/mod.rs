//! Réglages, the person's own sections. Owned by **MB16** (docs/agents/mobile.md,
//! "Module and file ownership", and its **MB16** paragraph): the lot fills this
//! directory and edits no other file of the crate.
//!
//! The behaviour is `webapp/src/routes/Settings.svelte` and the components it
//! draws, PORTED — never re-invented. What that means, section by section:
//!
//! | This module | The SPA |
//! |---|---|
//! | [`LocalSettings`], [`Core::set_local_setting`] | `lib/stores.js`'s `persisted(...)`, one key each |
//! | [`Core::settings_sources`], [`Core::save_sources`] | `components/SourceOrder.svelte`, `lib/sources.js` |
//! | [`Core::settings_accounts`], [`Core::import_account`] | `components/MyAccounts.svelte` |
//! | [`Core::settings_access`], [`Core::set_grants`] | `components/AccessSettings.svelte` |
//! | [`Core::settings_services`], [`Core::disconnect_service`] | `components/ServicesSettings.svelte` |
//! | [`Core::settings_server`], [`Core::save_server_settings`] | `Settings.svelte`'s ARL card + `api.getSettings` |
//! | [`Core::disliked_tracks`], [`Core::set_disliked`] | `components/DislikedTracks.svelte` |
//! | [`Core::diagnostic_report`] | `lib/log.js` + `Settings.svelte`'s *Assistance* |
//!
//! # The request budget (rule 3)
//!
//! Each section is ONE screen-open, and it asks what the SPA's own component asks
//! on mount and nothing else: `Sources` is `/sources` + `/me/accounts` +
//! `/access` (three, plus `/settings` and `/deezer/status` for an administrator —
//! exactly the SPA's two admin cards), `Compte` is `/services`, `Découverte` is
//! `/me/dislikes` and the discovery level MB5 already owns, and the appearance,
//! animations, downloads and assistance sections ask NOTHING: they are this
//! device's own preferences. All of it runs on the `User` lane, counted under
//! [`TAG_SETTINGS`].
//!
//! A WARM open of a section asks zero: [`wire::Snapshot`] holds each section as
//! it was last read, so the screen paints at once and refreshes behind the
//! first frame.
//!
//! # What is a "local" setting and what is the server's
//!
//! The theme, the accent, the animations, the download quality, the prefetch and
//! the play cache are THIS device's, stored in the `kv` table exactly as the SPA
//! stored them in `localStorage` ([`local`]). The sources' order, the accounts,
//! the grants, the services and the Deezer credential are the SERVER's: they are
//! read back after every write (rule 6 — a value set in the UI overrides the
//! file, and what the screen shows is what the server holds).

mod local;
mod view;
mod wire;

pub(crate) use wire::{fetch_deezer_status, fetch_server_settings, save_server_settings};

#[cfg(test)]
mod testing;

use nz_api::{Api, Lane, Method};
use nz_model::{
    Access, AccessGroup, DeezerStatus, MyAccounts, ServerSettings, Services, Sources, Track,
};
use serde_json::Value;

pub use local::{
    CACHE_LIMITS, DEFAULT_THEME, KNOWN, LocalSettings, PREFETCH_MAX, QUALITIES, THEMES, VIZ_FPS,
    VIZ_MODES,
};
pub use view::{
    AccessAccountView, AccessView, AccountItemView, AccountItemsView, AccountView, AccountsView,
    CountView, DeezerCardView, DeezerStatusView, FeatureView, GrantView, GroupView, LastView,
    PICKABLE, PersonView, ProviderView, RunningView, ServerSettingsView, ServiceView, ServicesView,
    SourceView, SourcesView, access_view, account_items_view, account_view, accounts_view,
    deezer_status_view, server_settings_view, service_view, services_view, source_view,
    sources_view,
};

use crate::core::{Core, CoreError};
use crate::entity::ArtistCard;
use crate::lists::Row;

/// The tag every request of this screen is counted under (`NzCore::stats`).
pub const TAG_SETTINGS: &str = "settings";

/// The place a source holds, as `/api/sources` spells it (`providers/registry.py`):
/// the one asked first, one of the fallbacks in their order, or switched off.
pub const PLACE_MAIN: &str = "main";
pub const PLACE_FALLBACK: &str = "fallback";
pub const PLACE_OFF: &str = "off";

impl Core {
    // --- local settings ----------------------------------------------------

    /// This device's settings (see [`local`]). Disk only: the first frame of a
    /// launch can already be Papier when the person chose Papier.
    pub fn settings(&self) -> LocalSettings {
        self.local_settings()
    }

    /// One local key as its JSON text, for the Aide dump and for a lot that
    /// reads a key of its own.
    pub fn setting_json(&self, key: &str) -> Option<String> {
        self.local_setting(key)
    }

    /// Writes one local key (validated against [`KNOWN`] and its own shape).
    pub fn set_setting_json(&self, key: &str, value: Value) -> Result<Value, CoreError> {
        self.set_local_setting(key, value)
    }

    /// Writes one local key from the JSON TEXT a screen sent (the FFI carries a
    /// `String`; the parse and the validation happen here, once).
    pub fn set_setting_text(&self, key: &str, text: &str) -> Result<(), CoreError> {
        let parsed: Value = serde_json::from_str(text).map_err(|error| CoreError::Invalid {
            detail: format!("{key} : {error}"),
        })?;
        self.set_local_setting(key, parsed).map(|_| ())
    }

    // --- sources -----------------------------------------------------------

    /// The device's copy of `/api/sources`, for the first frame.
    pub fn cached_settings_sources(&self) -> Option<Sources> {
        wire::Snapshot::read(self).sources
    }

    /// `GET /api/sources` — the order, the places and why a source rests.
    pub async fn settings_sources(&self) -> Result<Sources, CoreError> {
        let api = self.settings_api()?;
        let mark = self.edits().mark("settings.sources", "");
        let before = wire::totals(&api);
        let answer = wire::fetch_sources(&api).await;
        self.note_settings_traffic(&api, before);
        let sources = answer?;
        // Changed while this read flew: the answer is older than the change.
        if !self.edits().settled(&mark)
            && let Some(kept) = self.cached_settings_sources()
        {
            return Ok(kept);
        }
        wire::Snapshot::write(self, |snapshot| {
            snapshot.sources = Some(sources.clone());
        });
        Ok(sources)
    }

    /// `PUT /api/sources` — the admin's order and switches, then the server's
    /// own answer (never a guess: a refused order puts the old one back).
    pub async fn save_sources(&self, change: Value) -> Result<Sources, CoreError> {
        let _edit = self.edits().begin("settings.sources", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = wire::save_sources(&api, &change).await;
        self.note_settings_traffic(&api, before);
        let sources = answer?;
        wire::Snapshot::write(self, |snapshot| {
            snapshot.sources = Some(sources.clone());
        });
        Ok(sources)
    }

    // --- the person's accounts ---------------------------------------------

    pub fn cached_settings_accounts(&self) -> Option<MyAccounts> {
        wire::Snapshot::read(self).accounts
    }

    /// `GET /api/me/accounts` — the person's own accounts and their imports.
    pub async fn settings_accounts(&self) -> Result<MyAccounts, CoreError> {
        let api = self.settings_api()?;
        let mark = self.edits().mark("settings.accounts", "");
        let before = wire::totals(&api);
        let answer = wire::fetch_accounts(&api).await;
        self.note_settings_traffic(&api, before);
        let accounts = answer?;
        // Changed while this read flew: the answer is older than the change.
        if !self.edits().settled(&mark)
            && let Some(kept) = self.cached_settings_accounts()
        {
            return Ok(kept);
        }
        wire::Snapshot::write(self, |snapshot| {
            snapshot.accounts = Some(accounts.clone());
        });
        Ok(accounts)
    }

    /// `POST /api/me/accounts/deezer` — link the person's own Deezer account.
    pub async fn link_deezer_account(
        &self,
        arl: &str,
        mode: Option<&str>,
    ) -> Result<MyAccounts, CoreError> {
        let _edit = self.edits().begin("settings.accounts", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        // The SPA always names the mode (`MyAccounts.svelte#link(mode = "arl")`):
        // a pasted ARL is `"arl"`, never `null` (docs/parity/07 row 23).
        api.link_deezer(arl, Some(mode.unwrap_or("arl"))).await?;
        self.note_settings_traffic(&api, before);
        self.refresh_accounts(&api).await
    }

    /// `POST /api/me/accounts/source/<id>`: links the person's own account at any
    /// other source (`linkable`). The credential crosses once: never written on
    /// the device, never in a trace.
    pub async fn link_source_account(
        &self,
        id: &str,
        secret: &str,
    ) -> Result<MyAccounts, CoreError> {
        let _edit = self.edits().begin("settings.accounts", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        api.link_source(id, secret.trim()).await?;
        self.note_settings_traffic(&api, before);
        self.refresh_accounts(&api).await
    }

    /// `DELETE /api/me/accounts/<id>` — unlink (the imported library stays).
    pub async fn unlink_account(&self, id: &str) -> Result<MyAccounts, CoreError> {
        let _edit = self.edits().begin("settings.accounts", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        api.unlink_account(id).await?;
        self.note_settings_traffic(&api, before);
        self.refresh_accounts(&api).await
    }

    /// `PUT /api/me/accounts/<id>` — what one kind imports automatically.
    pub async fn set_account_auto(
        &self,
        id: &str,
        kinds: Vec<String>,
        on: bool,
    ) -> Result<MyAccounts, CoreError> {
        let _edit = self.edits().begin("settings.accounts", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.set_account_auto(id, &kinds, on).await;
        self.note_settings_traffic(&api, before);
        self.adopt_account(&api, answer?).await
    }

    /// `PUT /api/me/accounts/default` — which account leads. `None` is the
    /// SPA's "Aucune" (`{account: null}`), which `set_default_account`'s typed
    /// form cannot spell.
    pub async fn set_default_account(&self, id: Option<&str>) -> Result<MyAccounts, CoreError> {
        let _edit = self.edits().begin("settings.accounts", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let body = serde_json::json!({ "account": id });
        let answer = api
            .send::<Value, MyAccounts>(Lane::User, Method::PUT, "/me/accounts/default", Some(&body))
            .await;
        self.note_settings_traffic(&api, before);
        // The answer IS the list (`my_accounts_payload`), and the SPA adopts it
        // (`chooseDefault` → `adopt(await api.setDefaultAccount(id))`): nothing
        // is read back (docs/parity/07 row 20).
        match answer? {
            Some(accounts) => {
                wire::Snapshot::write(self, |snapshot| {
                    snapshot.accounts = Some(accounts.clone());
                });
                Ok(accounts)
            }
            None => self.refresh_accounts(&api).await,
        }
    }

    /// `POST /api/me/accounts/<id>/import` — a background job on the server
    /// (rule 2): this answers at once, the screen polls `settings_accounts`.
    pub async fn import_account(
        &self,
        id: &str,
        kinds: Option<Vec<String>>,
    ) -> Result<MyAccounts, CoreError> {
        let _edit = self.edits().begin("settings.accounts", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.import_account(id, kinds.as_deref()).await;
        self.note_settings_traffic(&api, before);
        self.adopt_account(&api, answer?).await
    }

    /// `MyAccounts.svelte#announce`: an import ended and brought something in.
    /// The hearts are read again at once and the playlists by their debounced
    /// refetch, so what came in shows everywhere without a restart.
    pub async fn import_landed(&self) {
        self.invalidate_playlists();
        self.reload_hearts().await;
    }

    /// `GET /api/me/accounts/<id>/library/<kind>` — what that account lists,
    /// for « Choisir ce qui est importé ». The server answers its last listing
    /// at once and refreshes it on ONE worker behind (`refreshing`): the sheet
    /// reads again while that flag holds, at most 20 times. Never kept on the
    /// device: a listing is the account's, read while the sheet is open.
    pub async fn account_items(
        &self,
        id: &str,
        kind: &str,
        fresh: bool,
    ) -> Result<AccountItemsView, CoreError> {
        check_pick(id, kind)?;
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.account_library(id, kind, fresh).await;
        self.note_settings_traffic(&api, before);
        Ok(account_items_view(kind, &answer?))
    }

    /// `PUT /api/me/accounts/<id>/library/<kind>` — tick or untick any number
    /// of items in ONE request (« Tout cocher » included). Answers whether a
    /// ticked item's import started now (`false`: a run in flight takes it).
    pub async fn set_account_items(
        &self,
        id: &str,
        kind: &str,
        refs: Vec<String>,
        on: bool,
    ) -> Result<bool, CoreError> {
        check_pick(id, kind)?;
        let refs: Vec<String> = refs
            .into_iter()
            .filter(|r| !r.is_empty() && r.len() <= 64)
            .collect();
        if refs.is_empty() || refs.len() > MAX_PICKED {
            return Err(CoreError::Invalid {
                detail: "Aucun élément à changer.".to_owned(),
            });
        }
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.set_account_items(id, kind, &refs, on).await;
        self.note_settings_traffic(&api, before);
        Ok(answer?
            .get("imported")
            .and_then(Value::as_bool)
            .unwrap_or(false))
    }

    // --- the LAN exchange, server side (admin) -----------------------------

    /// `GET /api/lan/settings` + `GET /api/lan/status` — the administrator's
    /// « Serveur » card of « Appareils et amis » (`LanSettings.svelte`): the
    /// switch, the lifetime of a device credential, and the key that signs
    /// them. Two requests; nothing kept on the device (an admin's settings are
    /// the server's, read while the card is open).
    pub async fn lan_server(&self) -> Result<LanServerView, CoreError> {
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let settings = api.lan_settings().await;
        let status = match &settings {
            Ok(_) => api.lan_status().await.ok(),
            Err(_) => None,
        };
        self.note_settings_traffic(&api, before);
        Ok(lan_server_view(&settings?, status.as_ref(), None))
    }

    /// `PUT /api/lan/settings` with the ONE field that changed (the web's
    /// `saveSettings({enabled})` / `({credential_days})`): the other is never
    /// sent from a stale copy. The lifetime is 7–90 days; outside, nothing is
    /// sent.
    pub async fn save_lan_server(
        &self,
        enabled: Option<bool>,
        credential_days: Option<u32>,
    ) -> Result<LanServerView, CoreError> {
        let mut body = serde_json::Map::new();
        if let Some(on) = enabled {
            body.insert("enabled".to_owned(), Value::Bool(on));
        }
        if let Some(days) = credential_days {
            if !(LAN_DAYS_MIN..=LAN_DAYS_MAX).contains(&days) {
                return Err(CoreError::Invalid {
                    detail: format!("Entre {LAN_DAYS_MIN} et {LAN_DAYS_MAX} jours."),
                });
            }
            body.insert("credential_days".to_owned(), Value::from(days));
        }
        if body.is_empty() {
            return Err(CoreError::Invalid {
                detail: "Rien à enregistrer.".to_owned(),
            });
        }
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let saved = api
            .send::<Value, nz_model::LanServerSettings>(
                Lane::User,
                Method::PUT,
                "/lan/settings",
                Some(&Value::Object(body)),
            )
            .await;
        self.note_settings_traffic(&api, before);
        let saved = saved?.ok_or_else(|| CoreError::Invalid {
            detail: "Le serveur n'a rien répondu.".to_owned(),
        })?;
        Ok(lan_server_view(&saved, None, None))
    }

    /// `POST /api/lan/rotate` — a new server key signs the device credentials
    /// from now on (the previous one stays valid 90 days), then the status is
    /// read again for the key now in service. Never retried: a replay would
    /// rotate twice.
    pub async fn rotate_lan_key(&self) -> Result<LanServerView, CoreError> {
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let rotated = api
            .send::<(), Value>(Lane::User, Method::POST, "/lan/rotate", None)
            .await;
        let rotated = match rotated {
            Ok(answer) => answer,
            Err(error) => {
                self.note_settings_traffic(&api, before);
                return Err(error.into());
            }
        };
        let settings = api.lan_settings().await;
        let status = api.lan_status().await.ok();
        self.note_settings_traffic(&api, before);
        let kid = rotated
            .as_ref()
            .and_then(|answer| answer.get("kid"))
            .and_then(Value::as_str)
            .map(short_kid);
        Ok(lan_server_view(&settings?, status.as_ref(), kid))
    }

    /// A write that answers `{account}` (`PUT /me/accounts/<id>`,
    /// `POST …/import`): the row is merged into the list this device last read,
    /// as the SPA merges it (`Object.assign(live(a), r.account)`), and nothing is
    /// read back (docs/parity/07 rows 21, 22). With no list kept, or a row the
    /// list does not hold, the list is read: there is nothing to merge into.
    async fn adopt_account(&self, api: &Api, answer: Value) -> Result<MyAccounts, CoreError> {
        let row: Option<nz_model::Account> = answer
            .get("account")
            .cloned()
            .and_then(|row| nz_model::decode::from_value(row).ok());
        let kept = wire::Snapshot::read(self).accounts;
        let (Some(row), Some(mut accounts)) = (row, kept) else {
            return self.refresh_accounts(api).await;
        };
        let Some(slot) = accounts.accounts.iter_mut().find(|a| a.id == row.id) else {
            return self.refresh_accounts(api).await;
        };
        *slot = row;
        wire::Snapshot::write(self, |snapshot| {
            snapshot.accounts = Some(accounts.clone());
        });
        Ok(accounts)
    }

    /// The accounts after a write, and the device's copy refreshed with them.
    async fn refresh_accounts(&self, api: &Api) -> Result<MyAccounts, CoreError> {
        let accounts = wire::fetch_accounts(api).await?;
        wire::Snapshot::write(self, |snapshot| {
            snapshot.accounts = Some(accounts.clone());
        });
        Ok(accounts)
    }

    /// `PUT /api/sources` with the whole order, main first — the arrows and
    /// *classer par qualité*.
    pub async fn save_sources_order(&self, order: Vec<String>) -> Result<Sources, CoreError> {
        self.save_sources(serde_json::json!({ "order": order }))
            .await
    }

    /// `PUT /api/sources` with one switch.
    pub async fn set_source_enabled(&self, id: &str, on: bool) -> Result<Sources, CoreError> {
        let mut enabled = serde_json::Map::new();
        enabled.insert(id.to_owned(), Value::Bool(on));
        self.save_sources(serde_json::json!({ "enabled": enabled }))
            .await
    }

    // --- who may use what ---------------------------------------------------

    pub fn cached_settings_access(&self) -> Option<Access> {
        wire::Snapshot::read(self).access
    }

    /// `GET /api/access` — every provider, its accounts, and the groups a grant
    /// can name.
    pub async fn settings_access(&self) -> Result<Access, CoreError> {
        let api = self.settings_api()?;
        let mark = self.edits().mark("settings.access", "");
        let before = wire::totals(&api);
        let answer = wire::fetch_access(&api).await;
        self.note_settings_traffic(&api, before);
        let access = answer?;
        // Changed while this read flew: the answer is older than the change.
        if !self.edits().settled(&mark)
            && let Some(kept) = self.cached_settings_access()
        {
            return Ok(kept);
        }
        wire::Snapshot::write(self, |snapshot| {
            snapshot.access = Some(access.clone());
        });
        Ok(access)
    }

    /// The device's copy of `/api/access` follows a write: a read that was in
    /// flight answers this copy, and a warm reopening paints it.
    fn patch_access(&self, change: impl FnOnce(&mut Access)) {
        wire::Snapshot::write(self, |snapshot| {
            if let Some(access) = snapshot.access.as_mut() {
                change(access);
            }
        });
    }

    /// `PUT /api/access/grants` — grant or revoke one feature for a set of
    /// subjects. Answers the account's new grants, as the SPA patches its row.
    pub async fn set_grants(
        &self,
        provider: &str,
        account: &str,
        feature: &str,
        subjects: Vec<String>,
    ) -> Result<Value, CoreError> {
        let _edit = self.edits().begin("settings.access", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.set_grants(provider, account, feature, &subjects).await;
        self.note_settings_traffic(&api, before);
        let answer = answer?;
        if let Some(grants) = grants_of(&answer) {
            self.patch_access(|access| {
                let Some(row) = access.providers.iter_mut().find(|row| row.id == provider) else {
                    return;
                };
                // « Sans compte » has no account row: its grants sit on the provider.
                if account.is_empty() {
                    if let Some(anonymous) = row.anonymous_use.as_mut() {
                        anonymous.grants = grants;
                    }
                } else if let Some(held) = row.accounts.iter_mut().find(|held| held.id == account) {
                    held.grants = grants;
                }
            });
        }
        Ok(answer)
    }

    /// `POST /api/groups` — a named set of people.
    pub async fn create_group(&self, name: &str) -> Result<Value, CoreError> {
        let _edit = self.edits().begin("settings.access", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.create_group(name, &[]).await;
        self.note_settings_traffic(&api, before);
        let answer = answer?;
        if let Ok(group) = nz_model::decode::from_value::<AccessGroup>(answer.clone()) {
            self.patch_access(|access| access.groups.push(group));
        }
        Ok(answer)
    }

    /// `PUT /api/groups/<id>` — rename, or change the members.
    pub async fn update_group(&self, id: &str, change: Value) -> Result<Value, CoreError> {
        let _edit = self.edits().begin("settings.access", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.update_group(id, &change).await;
        self.note_settings_traffic(&api, before);
        let answer = answer?;
        if let Ok(group) = nz_model::decode::from_value::<AccessGroup>(answer.clone()) {
            self.patch_access(|access| {
                if let Some(kept) = access.groups.iter_mut().find(|kept| kept.id == id) {
                    if !group.name.is_empty() {
                        kept.name = group.name;
                    }
                    if group.members.is_some() {
                        kept.members = group.members;
                    }
                }
            });
        }
        Ok(answer)
    }

    /// `DELETE /api/groups/<id>`.
    pub async fn delete_group(&self, id: &str) -> Result<(), CoreError> {
        let _edit = self.edits().begin("settings.access", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.delete_group(id).await;
        self.note_settings_traffic(&api, before);
        answer?;
        self.patch_access(|access| access.groups.retain(|kept| kept.id != id));
        Ok(())
    }

    /// `PUT /api/access/grants`, answering the account's new grants as rows.
    pub async fn set_grants_view(
        &self,
        provider: &str,
        account: &str,
        feature: &str,
        subjects: Vec<String>,
    ) -> Result<Vec<GrantView>, CoreError> {
        let answer = self
            .set_grants(provider, account, feature, subjects)
            .await?;
        Ok(view::grants(&grants_of(&answer).unwrap_or_default()))
    }

    /// `PUT /api/groups/<id>` with the members a grant can then name.
    pub async fn set_group_members(
        &self,
        id: &str,
        members: Vec<String>,
    ) -> Result<Vec<PersonView>, CoreError> {
        let answer = self
            .update_group(id, serde_json::json!({ "members": members }))
            .await?;
        Ok(answer
            .get("members")
            .and_then(|members| members.as_array().cloned())
            .unwrap_or_default()
            .into_iter()
            .filter_map(|member| {
                Some(PersonView {
                    id: member.get("id")?.as_str()?.to_owned(),
                    name: member.get("name")?.as_str()?.to_owned(),
                })
            })
            .collect())
    }

    // --- the services a playlist can be exported to -------------------------

    pub fn cached_settings_services(&self) -> Option<Services> {
        wire::Snapshot::read(self).services
    }

    /// `GET /api/services` — the export targets and the list formats.
    pub async fn settings_services(&self) -> Result<Services, CoreError> {
        let api = self.settings_api()?;
        let mark = self.edits().mark("settings.services", "");
        let before = wire::totals(&api);
        let answer = wire::fetch_services(&api).await;
        self.note_settings_traffic(&api, before);
        let services = answer?;
        // Changed while this read flew: the answer is older than the change.
        if !self.edits().settled(&mark)
            && let Some(kept) = self.cached_settings_services()
        {
            return Ok(kept);
        }
        wire::Snapshot::write(self, |snapshot| {
            snapshot.services = Some(services.clone());
        });
        Ok(services)
    }

    /// `DELETE /api/services/<id>` — unlink a service. It cannot touch the
    /// archive (nothing here ever does).
    pub async fn disconnect_service(&self, id: &str) -> Result<Services, CoreError> {
        let _edit = self.edits().begin("settings.services", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        api.disconnect_service(id).await?;
        self.note_settings_traffic(&api, before);
        let services = wire::fetch_services(&api).await?;
        wire::Snapshot::write(self, |snapshot| {
            snapshot.services = Some(services.clone());
        });
        Ok(services)
    }

    /// `PUT /api/services/spotify/app` — the operator's own Spotify app.
    pub async fn set_spotify_app(&self, client_id: &str) -> Result<Services, CoreError> {
        let _edit = self.edits().begin("settings.services", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        api.set_spotify_app(client_id).await?;
        self.note_settings_traffic(&api, before);
        let services = wire::fetch_services(&api).await?;
        wire::Snapshot::write(self, |snapshot| {
            snapshot.services = Some(services.clone());
        });
        Ok(services)
    }

    /// `POST /api/services/youtube/connect` — YouTube Music linked with the
    /// request headers a browser signed in to it sends (`YoutubeConnect.svelte`).
    /// The server checks them, stores them encrypted, and also creates the « Mes
    /// comptes » YouTube account (and starts its import), so BOTH copies are read
    /// back: three requests, the headers in the first one only. Nothing of them is
    /// kept on this device — `nz-model`'s records have no field for them.
    pub async fn connect_youtube(
        &self,
        headers: &str,
    ) -> Result<(Services, MyAccounts), CoreError> {
        let headers = headers.trim();
        if headers.is_empty() {
            return Err(CoreError::Invalid {
                detail: "Colle les en-têtes de la requête.".to_owned(),
            });
        }
        let _edit = self.edits().begin("settings.services", "");
        let _edit = self.edits().begin("settings.accounts", "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        api.connect_youtube(&Value::String(headers.to_owned()))
            .await?;
        self.note_settings_traffic(&api, before);
        let services = wire::fetch_services(&api).await?;
        wire::Snapshot::write(self, |snapshot| {
            snapshot.services = Some(services.clone());
        });
        let accounts = self.refresh_accounts(&api).await?;
        Ok((services, accounts))
    }

    /// `GET /api/services/spotify/authorize` — the consent URL to open in the
    /// platform's browser (an app never types a password for somebody else).
    pub async fn spotify_authorize(&self) -> Result<String, CoreError> {
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.spotify_authorize().await;
        self.note_settings_traffic(&api, before);
        let answer = answer?;
        Ok(answer
            .get("url")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_owned())
    }

    // --- the server's own settings (admin) ---------------------------------

    pub fn cached_settings_server(&self) -> Option<ServerSettings> {
        wire::Snapshot::read(self).server
    }

    /// `GET /api/settings` — the upload quota and the Deezer credential's state.
    /// A member is refused by the server (`403`); the screen shows the cause and
    /// draws no card.
    pub async fn settings_server(&self) -> Result<ServerSettings, CoreError> {
        let api = self.settings_api()?;
        let mark = self.edits().mark("settings.server", "");
        let before = wire::totals(&api);
        let answer = wire::fetch_server_settings(&api).await;
        self.note_settings_traffic(&api, before);
        let server = answer?;
        // Changed while this read flew: the answer is older than the change.
        if !self.edits().settled(&mark)
            && let Some(kept) = self.cached_settings_server()
        {
            return Ok(kept);
        }
        wire::Snapshot::write(self, |snapshot| {
            snapshot.server = Some(server.clone());
        });
        Ok(server)
    }

    /// `POST /api/settings` — the ARL travels here ONCE and is verified by the
    /// server before it is stored; it never comes back, and never touches this
    /// device (CLAUDE.md, *Config & secrets*).
    pub async fn save_server_settings(&self, fields: Value) -> Result<ServerSettings, CoreError> {
        let _edit = self.edits().begin("settings.server", "");
        // Another credential: a verdict asked before it is about the old one.
        let _arl = fields
            .get("deezer_arl")
            .map(|_| self.edits().begin("settings.arl", ""));
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = wire::save_server_settings(&api, &fields).await;
        self.note_settings_traffic(&api, before);
        let server = answer?;
        wire::Snapshot::write(self, |snapshot| {
            snapshot.server = Some(server.clone());
        });
        Ok(server)
    }

    /// `POST /api/settings` with `{upload_quota_gb}` (0 = no limit).
    pub async fn save_upload_quota(&self, gb: f64) -> Result<ServerSettings, CoreError> {
        self.save_server_settings(serde_json::json!({ "upload_quota_gb": gb }))
            .await
    }

    /// `POST /api/settings` with `{deezer_arl}`, its shape checked first (MB4's
    /// rule) and stored on the SERVER only. The answer is the card's new state:
    /// nothing is read back.
    pub async fn replace_deezer_arl(&self, arl: &str) -> Result<ServerSettings, CoreError> {
        let arl = crate::setup::deezer::checked_arl(arl)?;
        self.save_server_settings(serde_json::json!({ "deezer_arl": arl }))
            .await
    }

    /// `POST /api/settings` with `{deezer_arl: ""}` — back to the ARL the
    /// server's own configuration carries (what the SPA's *Revenir à l'ARL du
    /// serveur* does).
    pub async fn clear_deezer_arl(&self) -> Result<ServerSettings, CoreError> {
        self.save_server_settings(serde_json::json!({ "deezer_arl": "" }))
            .await
    }

    pub fn cached_deezer_status(&self) -> Option<DeezerStatus> {
        wire::Snapshot::read(self).deezer
    }

    /// `GET /api/deezer/status` — is the credential still good? `force` re-tests
    /// the login instead of reading the server's cached verdict.
    pub async fn deezer_status(&self, force: bool) -> Result<DeezerStatus, CoreError> {
        let api = self.settings_api()?;
        // A verdict yields to a credential saved since it was asked, and the
        // server's cached one to a test run since.
        let saved = self.edits().mark("settings.arl", "");
        let tested = (!force).then(|| self.edits().mark("settings.deezer", ""));
        let _test = force.then(|| self.edits().begin("settings.deezer", ""));
        let before = wire::totals(&api);
        let answer = wire::fetch_deezer_status(&api, force).await;
        self.note_settings_traffic(&api, before);
        let status = answer?;
        let late = !self.edits().settled(&saved)
            || tested.is_some_and(|mark| !self.edits().settled(&mark));
        if late && let Some(kept) = self.cached_deezer_status() {
            return Ok(kept);
        }
        wire::Snapshot::write(self, |snapshot| {
            snapshot.deezer = Some(status.clone());
        });
        Ok(status)
    }

    // --- "Je n'aime pas" ----------------------------------------------------

    /// The rows of the person's dislike list, as the list draws them. The CACHE
    /// copy is used by [`Core::cached_disliked_tracks`].
    pub fn cached_disliked_tracks(&self) -> Option<Vec<Row>> {
        wire::Snapshot::read(self).dislikes.map(|tracks| {
            tracks
                .iter()
                .enumerate()
                .map(|(i, t)| track_row(t, i as u32))
                .collect()
        })
    }

    /// The artists of the same list, newest first: what [`Core::disliked_tracks`]
    /// last read, or left there by a removal. Disk only.
    pub fn cached_disliked_artists(&self) -> Vec<ArtistCard> {
        wire::Snapshot::read(self)
            .disliked_artists
            .unwrap_or_default()
            .into_iter()
            .filter(|artist| !artist.request_id().as_str().is_empty())
            .map(|artist| ArtistCard {
                id: artist
                    .id
                    .clone()
                    .unwrap_or_else(|| artist.request_id().to_string()),
                name: artist.name,
                picture: artist.picture,
            })
            .collect()
    }

    /// « Retirer »: the artist leaves the device's copy with the write.
    pub(crate) fn forget_disliked_artist(&self, keys: &[String]) {
        wire::Snapshot::write(self, |snapshot| {
            if let Some(artists) = snapshot.disliked_artists.as_mut() {
                artists.retain(|artist| {
                    !keys.iter().any(|key| {
                        artist.id.as_ref() == Some(key) || artist.deezer_id.as_str() == key
                    })
                });
            }
        });
    }

    /// `GET /api/me/dislikes` — the titles the person said they do not like, and
    /// their artists ([`Core::cached_disliked_artists`]).
    pub async fn disliked_tracks(&self) -> Result<Vec<Row>, CoreError> {
        let api = self.settings_api()?;
        let mark = self.edits().mark(crate::entity::DISLIKES, "");
        let before = wire::totals(&api);
        let answer = wire::fetch_dislikes(&api).await;
        self.note_settings_traffic(&api, before);
        let nz_model::MyDislikes { tracks, artists } = answer?;
        // Changed while this read flew: the answer is older than the change.
        if !self.edits().settled(&mark)
            && let Some(kept) = self.cached_disliked_tracks()
        {
            return Ok(kept);
        }
        wire::Snapshot::write(self, |snapshot| {
            snapshot.dislikes = Some(tracks.clone());
            snapshot.disliked_artists = Some(artists);
        });
        Ok(tracks
            .iter()
            .enumerate()
            .map(|(index, track)| track_row(track, index as u32))
            .collect())
    }

    /// `POST /api/dislike` with `on = false` — the row comes back into the Flow.
    pub async fn set_disliked(&self, id: &str, on: bool) -> Result<(), CoreError> {
        let _edit = self.edits().begin(crate::entity::DISLIKES, "");
        let api = self.settings_api()?;
        let before = wire::totals(&api);
        let answer = api.dislike(id, on).await;
        self.note_settings_traffic(&api, before);
        answer?;
        self.mark_disliked(id, on);
        // The device's copy follows the write: a warm reopening must not show
        // the title the person just took back (audit mobilers07-08).
        if !on {
            wire::Snapshot::write(self, |snapshot| {
                if let Some(tracks) = snapshot.dislikes.as_mut() {
                    // The row's id, or the provider's for a row without one:
                    // what `track_row` calls `id`.
                    tracks.retain(|track| {
                        let own = track.id.as_ref().map(ToString::to_string);
                        own.unwrap_or_else(|| track.deezer_id.to_string()) != id
                    });
                }
            });
        }
        Ok(())
    }

    // --- Assistance --------------------------------------------------------

    /// What *Assistance* shows and shares: the two versions, the server, the
    /// device, the counters of what this app spent, and the settings in force.
    ///
    /// The SPA's `lib/log.js` keeps a ring buffer in the page; a native app has
    /// no page, so the journal is logcat (`adb logcat -s neezer`, installed by
    /// MB2) and this report is the part a person can attach to a bug report
    /// without a cable. Nothing secret: no cookie, no ARL, no password.
    pub fn diagnostic_report(&self) -> String {
        let settings = self.settings();
        let mut out = String::new();
        out.push_str("Neezer — diagnostic\n");
        out.push_str(&format!("application : {}\n", self.config().app_version));
        out.push_str(&format!("noyau Rust : {}\n", crate::version()));
        out.push_str(&format!("appareil : {}\n", self.config().device_name));
        out.push_str(&format!("API Android : {}\n", self.config().sdk_int));
        match self.server() {
            Some(server) => {
                out.push_str(&format!("serveur : {}\n", server.origin.as_str()));
                out.push_str(&format!(
                    "version du serveur : {}\n",
                    if server.version.is_empty() {
                        "inconnue"
                    } else {
                        &server.version
                    }
                ));
                out.push_str(&format!(
                    "certificat épinglé : {}\n",
                    server.pinned_sha256.as_deref().unwrap_or("aucun")
                ));
            }
            None => out.push_str("serveur : aucun\n"),
        }
        out.push_str(&format!(
            "réseau : {:?}\n",
            if self.network().is_online() {
                "en ligne"
            } else {
                "hors ligne"
            }
        ));
        let memory = self.memory();
        out.push_str(&format!(
            "mémoire comptée : file {} o, listes {} o\n",
            memory.queue_bytes, memory.lists_bytes
        ));
        out.push_str(&format!("rebuffers : {}\n", self.rebuffers()));
        out.push_str("requêtes par écran :\n");
        for stats in self.stats() {
            out.push_str(&format!(
                "  {} : {} requêtes, {} o reçus, {} o envoyés\n",
                stats.tag, stats.requests, stats.bytes_in, stats.bytes_out
            ));
        }
        out.push_str(&format!(
            "réglages : thème {}, accent {}, éco {}, qualité {}, téléchargement {}, préchargement {} ×{}\n",
            settings.theme,
            settings.accent.as_deref().unwrap_or("thème"),
            if settings.eco { "oui" } else { "non" },
            settings.quality,
            settings.download_quality,
            if settings.prefetch { "oui" } else { "non" },
            settings.prefetch_count
        ));
        // The photosensitivity warning's acceptance (M12's `viz.flash.ack`): the
        // person wants to SEE whether this device ever accepted it, and the key
        // is not typed in [`LocalSettings`], so it is read on its own.
        let flash_ack = self
            .setting_json("viz.flash.ack")
            .and_then(|text| text.parse::<u64>().ok())
            .is_some_and(|stamp| stamp > 0);
        out.push_str(&format!(
            "viz.flash.ack : {}\n",
            if flash_ack { "oui" } else { "non" }
        ));
        out
    }
}

/// One title of "Je n'aime pas", as the shared list draws it. Marked
/// `disliked`, so the row can say it without asking the server again.
fn track_row(track: &Track, position: u32) -> Row {
    let row_id = track.id.as_ref().map(ToString::to_string);
    let provider_id = track.deezer_id.to_string();
    let source = crate::lists::source_of(track, "upload");
    Row {
        artist_refs: crate::lists::artist_refs(track),
        key: row_id.clone().unwrap_or_else(|| provider_id.clone()),
        id: row_id.unwrap_or(provider_id),
        title: track.title.clone(),
        artists: artist_line(track),
        album: track.album.title.clone(),
        album_id: (!track.album.deezer_id.to_string().is_empty())
            .then(|| track.album.deezer_id.to_string()),
        duration_s: track.duration,
        cover: crate::core::covers::sleeve(track),
        explicit: track.explicit,
        liked: false,
        disliked: true,
        unavailable: track.unavailable,
        downloaded: track.is_archived(),
        source: source.to_owned(),
        position,
        played_at: 0,
        added_at: 0,
        gain: track.gain,
    }
}

/// `format.js#artistLine`: the credited line when the server sent one, else the
/// main artist's name.
fn artist_line(track: &Track) -> String {
    if let Some(line) = track
        .display_artist
        .as_deref()
        .map(str::trim)
        .filter(|line| !line.is_empty())
    {
        return line.to_owned();
    }
    let credited: Vec<&str> = track
        .artists
        .iter()
        .map(|credit| credit.name.trim())
        .filter(|name| !name.is_empty())
        .collect();
    if !credited.is_empty() {
        return credited.join(", ");
    }
    track.artist.name.trim().to_owned()
}

/// `lan.js#CREDENTIAL_DAYS_MIN/MAX`: a device credential lives 7 to 90 days.
pub const LAN_DAYS_MIN: u32 = 7;
pub const LAN_DAYS_MAX: u32 = 90;

/// The administrator's LAN card, screen-shaped.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LanServerView {
    pub enabled: bool,
    pub credential_days: u32,
    /// The key in service, `n° 56475aa7` (`lan.js#keyLabel`); `None` when the
    /// status could not be read.
    pub key: Option<String>,
    /// After a renewal: the new key's label.
    pub rotated: Option<String>,
}

fn short_kid(kid: &str) -> String {
    format!("n° {}", kid.chars().take(8).collect::<String>())
}

fn lan_server_view(
    settings: &nz_model::LanServerSettings,
    status: Option<&nz_model::LanStatus>,
    rotated: Option<String>,
) -> LanServerView {
    LanServerView {
        enabled: settings.enabled,
        credential_days: settings.credential_days,
        key: status
            .and_then(|status| status.keys.first())
            .map(|key| key.kid.as_str())
            .filter(|kid| !kid.is_empty())
            .map(short_kid),
        rotated,
    }
}

/// `libraryimport.MAX_ITEMS`: the server refuses a longer list in one request.
const MAX_PICKED: usize = 20_000;

/// The ids a listing route takes: the server answers 404 for any other kind.
fn check_pick(id: &str, kind: &str) -> Result<(), CoreError> {
    if id.is_empty() || !PICKABLE.contains(&kind) {
        return Err(CoreError::Invalid {
            detail: "Ce compte ne liste pas cela.".to_owned(),
        });
    }
    Ok(())
}

/// The grants a write answers; `None` when the body carries none.
fn grants_of(answer: &Value) -> Option<std::collections::BTreeMap<String, Vec<String>>> {
    nz_model::decode::from_value(answer.get("grants")?.clone()).ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::NetworkState;

    /// The number the acceptance is held to: opening *Sources* costs the SPA's
    /// own three reads (`SourceOrder`, `MyAccounts`, `AccessSettings` each fire
    /// theirs on mount), a WARM open costs ZERO, and the core's meter says so.
    #[tokio::test]
    async fn a_cold_sources_section_costs_three_and_a_warm_one_none() {
        let (server, _dir, core) = testing::configured().await;

        // --- cold, the SPA's three -------------------------------------------
        core.settings_sources().await.expect("sources");
        core.settings_accounts().await.expect("accounts");
        core.settings_access().await.expect("access");
        assert_eq!(
            server.routes(),
            vec![
                "GET /api/sources",
                "GET /api/me/accounts",
                "GET /api/access",
            ],
            "one request per section, and nothing else"
        );
        let counted = core
            .stats()
            .into_iter()
            .find(|row| row.tag == TAG_SETTINGS)
            .expect("the tag is counted");
        assert_eq!(counted.requests, 3, "NzCore::stats() says what it cost");
        assert!(counted.bytes_in > 0);

        // --- warm, the device's copy -----------------------------------------
        server.forget();
        assert!(core.cached_settings_sources().is_some());
        assert!(core.cached_settings_accounts().is_some());
        assert!(core.cached_settings_access().is_some());
        assert_eq!(server.count(), 0, "a warm open asks nothing");
    }

    /// The grants cross as the server writes them (`access.grants_of`): the
    /// KEY is a feature or `*`, the values are subjects (`all`, `g:<id>`,
    /// `u:<id>`). Audit mobilers07-01 found the key shipped as a subject.
    #[tokio::test]
    async fn grants_cross_as_feature_and_subjects() {
        let (_server, _dir, core) = testing::configured().await;
        let access = core.settings_access().await.expect("access");
        let view = access_view(&access);
        let account = &view.providers[0].accounts[0];
        let of = |feature: &str| {
            account
                .grants
                .iter()
                .find(|grant| grant.feature == feature)
                .map(|grant| grant.subjects.clone())
        };
        assert_eq!(of("*"), Some(vec!["all".to_owned()]));
        assert_eq!(of("search"), Some(vec!["g:g1".to_owned()]));
        assert_eq!(
            of("stream"),
            Some(Vec::new()),
            "a `none` row is an empty list"
        );
        assert_eq!(of("other"), None, "no row: the feature follows the account");
        let anonymous = &view.providers[1].anonymous_grants;
        assert_eq!(anonymous.len(), 1);
        assert_eq!(anonymous[0].feature, "*");
        assert_eq!(anonymous[0].subjects, vec!["u:u2".to_owned()]);

        // The PUT's answer is read the same way.
        let after = core
            .set_grants_view("deezer", "acc-1", "stream", vec!["u:u2".into()])
            .await
            .expect("grants");
        let stream = after
            .iter()
            .find(|grant| grant.feature == "stream")
            .unwrap();
        assert_eq!(stream.subjects, vec!["u:u2".to_owned()]);
    }

    /// The three *Sources* reads answer together: every section must survive
    /// and the file must parse (audit mobilers07-02). 8 threads x 60 writes.
    #[tokio::test]
    async fn concurrent_section_writes_never_lose_a_section() {
        let (_server, _dir, core) = testing::configured().await;
        std::thread::scope(|scope| {
            for worker in 0..8usize {
                let core = &core;
                scope.spawn(move || {
                    for _ in 0..60 {
                        match worker % 3 {
                            0 => wire::Snapshot::write(core, |s| {
                                s.sources = Some(Default::default())
                            }),
                            1 => wire::Snapshot::write(core, |s| {
                                s.accounts = Some(Default::default())
                            }),
                            _ => {
                                wire::Snapshot::write(core, |s| s.access = Some(Default::default()))
                            }
                        }
                    }
                });
            }
        });
        let kept = wire::Snapshot::read(&core);
        assert!(kept.sources.is_some(), "sources survived");
        assert!(kept.accounts.is_some(), "accounts survived");
        assert!(kept.access.is_some(), "access survived");
    }

    /// Taking a dislike back takes it out of the device's copy too, so a warm
    /// reopening does not show it again (audit mobilers07-08).
    #[tokio::test]
    async fn an_undone_dislike_leaves_the_device_copy() {
        let (_server, _dir, core) = testing::configured().await;
        let rows = core.disliked_tracks().await.expect("the list");
        assert_eq!(core.cached_disliked_tracks().expect("copy").len(), 2);
        core.set_disliked(&rows[0].id, false).await.expect("undone");
        let kept = core.cached_disliked_tracks().expect("the copy stays");
        assert_eq!(kept.len(), 1);
        assert_ne!(kept[0].id, rows[0].id);
    }

    /// The administrator's cards are the SPA's two: the quota/ARL state and the
    /// provider's own verdict.
    #[tokio::test]
    async fn the_admin_card_asks_the_spas_two_routes() {
        let (server, _dir, core) = testing::configured().await;
        core.settings_server().await.expect("the server's settings");
        let status = core.deezer_status(true).await.expect("the status");
        assert!(status.ok);
        assert_eq!(
            server.routes(),
            vec!["GET /api/settings", "GET /api/deezer/status"]
        );
        assert!(server.hits()[1].path.contains("force=1"), "Tester re-tests");
    }

    /// A dead link keeps the copy the person already saw, and names the cause
    /// instead of emptying the section (rule 3).
    #[tokio::test]
    async fn a_failure_keeps_the_copy_and_names_its_cause() {
        let (server, _dir, core) = testing::configured().await;
        let first = core.settings_sources().await.expect("the first read");
        assert_eq!(first.main.as_deref(), Some("deezer"));

        server.break_route("/api/sources", 503);
        let failed = core.settings_sources().await.expect_err("a 503");
        assert!(
            matches!(
                failed,
                CoreError::NotReady { .. } | CoreError::Server { .. }
            ),
            "{failed:?}"
        );
        let kept = core.cached_settings_sources().expect("the copy stays");
        assert_eq!(kept.sources.len(), 3);
        assert_eq!(kept.main.as_deref(), Some("deezer"));

        // And with no link at all, the gate answers before a socket is opened.
        core.set_network(NetworkState::None);
        server.forget();
        assert_eq!(
            core.settings_sources().await.expect_err("offline"),
            CoreError::Offline
        );
        assert_eq!(server.count(), 0, "not one socket while offline");
        assert!(core.cached_settings_sources().is_some());
    }

    /// Rule 6: the order shown after a save is the SERVER's answer — the PUT's
    /// own (`sources_payload()`, `admin` included, as the SPA adopts it), never
    /// the body we hoped it would take, and never a second read.
    #[tokio::test]
    async fn a_saved_order_is_the_servers_answer() {
        let (server, _dir, core) = testing::configured().await;
        let saved = core
            .save_sources(serde_json::json!({ "order": ["youtube", "deezer"] }))
            .await
            .expect("saved");
        assert_eq!(
            server.routes(),
            vec!["PUT /api/sources"],
            "the write, whose answer is the server's own state"
        );
        assert!(
            server
                .last_body_of("PUT", "/api/sources")
                .is_some_and(|body| body.contains("youtube")),
            "the order really travelled"
        );
        // The fake answers its own order; the screen draws THAT, not the request.
        assert_eq!(saved.main.as_deref(), Some("deezer"));
        assert_eq!(
            core.cached_settings_sources()
                .expect("cached")
                .main
                .as_deref(),
            Some("deezer")
        );
    }

    /// M12's key has to be visible in *Réglages → Assistance*: the report says
    /// `non` until this device accepted the warning, then `oui`.
    #[tokio::test]
    async fn the_report_names_the_photosensitivity_acceptance() {
        let (_server, _dir, core) = testing::configured().await;
        assert!(
            core.diagnostic_report().contains("viz.flash.ack : non"),
            "never accepted, so the assistance dump says so"
        );
        core.set_local_setting("viz.flash.ack", Value::from(1_720_000_000_000_u64))
            .expect("un horodatage");
        assert!(
            core.diagnostic_report().contains("viz.flash.ack : oui"),
            "the acceptance is in the dump"
        );
    }

    /// `ui.motionOff` is its own switch: eco stays off, and a device that never
    /// set it (an upgrade) reads `false`.
    #[tokio::test]
    async fn animations_off_is_stored_apart_from_eco() {
        let (_server, _dir, core) = testing::configured().await;
        assert!(
            !core.local_settings().motion_off,
            "an upgraded device animates"
        );
        core.set_local_setting("ui.motionOff", Value::Bool(true))
            .expect("un booléen");
        let read = core.local_settings();
        assert!(read.motion_off);
        assert!(!read.eco, "eco is another switch");
        assert!(
            core.set_local_setting("ui.motionOff", Value::from("oui"))
                .is_err(),
            "a non-boolean is refused"
        );
    }

    /// The ARL travels ONCE to the server and is never stored on this device,
    /// never echoed back: the screen only ever shows the masked hint.
    #[tokio::test]
    async fn the_arl_is_posted_once_and_never_kept_here() {
        let (server, _dir, core) = testing::configured().await;
        let server_settings = core
            .save_server_settings(serde_json::json!({ "deezer_arl": "super-secret-arl" }))
            .await
            .expect("saved");
        assert_eq!(
            server.last_body_of("POST", "/api/settings").as_deref(),
            Some(r#"{"deezer_arl":"super-secret-arl"}"#),
            "the credential is in the request, and only there"
        );
        assert_eq!(
            server_settings.deezer.arl_hint.as_deref(),
            Some("…a1b2"),
            "what comes back is the masked hint"
        );
        assert_eq!(server_settings.upload_quota_gb, 12.5);
        // The device's copy holds what the server answered — which cannot carry
        // the credential, because `nz-model`'s record has no field for it.
        let body = std::fs::read_to_string(wire::snapshot_path_for_test(&core))
            .expect("the copy is on disk");
        assert!(!body.contains("super-secret-arl"), "{body}");
        assert!(body.contains("…a1b2"), "{body}");
    }

    /// « Relier YouTube Music »: the pasted headers travel once, as the string
    /// the server parses (`{"headers": "<text>"}`), then the services and the
    /// accounts are read back; an empty paste costs no request; the headers are
    /// never written to the device's copy.
    #[tokio::test]
    async fn youtube_headers_are_posted_once_and_both_lists_read_back() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();
        let refused = core.connect_youtube("   ").await.expect_err("empty");
        assert!(matches!(refused, CoreError::Invalid { .. }), "{refused:?}");
        assert_eq!(server.count(), 0, "an empty paste costs no request");

        let headers = "cookie: SAPISID=very-secret\nx-goog-authuser: 0";
        core.connect_youtube(headers).await.expect("linked");
        assert_eq!(
            server.routes(),
            vec![
                "POST /api/services/youtube/connect",
                "GET /api/services",
                "GET /api/me/accounts",
            ]
        );
        assert_eq!(
            server
                .last_body_of("POST", "/api/services/youtube/connect")
                .as_deref(),
            Some(r#"{"headers":"cookie: SAPISID=very-secret\nx-goog-authuser: 0"}"#)
        );
        let body = std::fs::read_to_string(wire::snapshot_path_for_test(&core))
            .expect("the copy is on disk");
        assert!(!body.contains("very-secret"), "{body}");
    }

    /// « Choisir ce qui est importé »: a listing is ONE read (`fresh=1` only on
    /// « Réessayer »), a tick of any number of items ONE write naming them all,
    /// and a kind the server does not list costs no request. Nothing of it is
    /// kept on the device.
    #[tokio::test]
    async fn an_accounts_items_are_one_read_and_a_tick_one_write() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();
        let refused = core
            .account_items("acc-1", "tracks", false)
            .await
            .expect_err("tracks are not picked one by one");
        assert!(matches!(refused, CoreError::Invalid { .. }), "{refused:?}");
        assert_eq!(server.count(), 0);

        let items = core
            .account_items("acc-1", "artists", false)
            .await
            .expect("the listing");
        assert_eq!(
            server.routes(),
            vec!["GET /api/me/accounts/acc-1/library/artists"]
        );
        assert_eq!(items.items.len(), 2);
        assert!(items.refreshing);
        assert!(!items.items[1].on);
        core.account_items("acc-1", "artists", true)
            .await
            .expect("a fresh listing");
        assert!(
            server
                .hits()
                .last()
                .expect("hit")
                .path
                .ends_with("?fresh=1")
        );

        server.forget();
        let imported = core
            .set_account_items("acc-1", "artists", vec!["27".into(), "75".into()], true)
            .await
            .expect("ticked");
        assert!(imported);
        assert_eq!(
            server.routes(),
            vec!["PUT /api/me/accounts/acc-1/library/artists"]
        );
        assert_eq!(
            server
                .last_body_of("PUT", "/api/me/accounts/acc-1/library/artists")
                .as_deref(),
            Some(r#"{"on":true,"refs":["27","75"]}"#)
        );
        let none = core
            .set_account_items("acc-1", "artists", vec![], false)
            .await
            .expect_err("nothing to change");
        assert!(matches!(none, CoreError::Invalid { .. }), "{none:?}");
        assert_eq!(server.count(), 1);
        let body = std::fs::read_to_string(wire::snapshot_path_for_test(&core)).unwrap_or_default();
        assert!(!body.contains("Justice"), "a listing is not kept: {body}");
    }

    /// The administrator's LAN card: opening it is 2 reads; a switch sends
    /// ONLY `enabled`; a lifetime outside 7–90 days costs 0 requests; a renewal
    /// is one POST, then the settings and the status read back.
    #[tokio::test]
    async fn the_lan_server_card_sends_one_field_and_a_renewal_once() {
        let (server, _dir, core) = testing::configured().await;
        server.forget();
        let card = core.lan_server().await.expect("the card");
        assert_eq!(
            server.routes(),
            vec!["GET /api/lan/settings", "GET /api/lan/status"]
        );
        assert!(card.enabled);
        assert_eq!(card.credential_days, 30);
        assert_eq!(card.key.as_deref(), Some("n° 56475aa7"));

        server.forget();
        core.save_lan_server(Some(false), None)
            .await
            .expect("switched");
        assert_eq!(
            server.last_body_of("PUT", "/api/lan/settings").as_deref(),
            Some(r#"{"enabled":false}"#)
        );
        let refused = core
            .save_lan_server(None, Some(120))
            .await
            .expect_err("too long");
        assert!(matches!(refused, CoreError::Invalid { .. }), "{refused:?}");
        assert_eq!(server.count(), 1);

        server.forget();
        let renewed = core.rotate_lan_key().await.expect("renewed");
        assert_eq!(
            server.routes(),
            vec![
                "POST /api/lan/rotate",
                "GET /api/lan/settings",
                "GET /api/lan/status"
            ]
        );
        assert_eq!(renewed.rotated.as_deref(), Some("n° 9f00d1e2"));
    }

    /// "Je n'aime pas" crosses as rows the shared list draws, each marked
    /// disliked so the row can say it without asking again.
    #[tokio::test]
    async fn the_dislikes_are_rows_the_list_draws() {
        let (server, _dir, core) = testing::configured().await;
        let rows = core.disliked_tracks().await.expect("the list");
        assert_eq!(server.routes(), vec!["GET /api/me/dislikes"]);
        assert_eq!(rows.len(), 2);
        assert_eq!(rows[0].title, "Bof");
        assert_eq!(rows[0].artists, "Ascenseur");
        assert_eq!(rows[0].album, "Le matin");
        assert!(rows[0].disliked);
        assert_eq!(rows[0].key, "22222222-2222-4222-8222-111111111111");
        assert_eq!(
            core.cached_disliked_tracks().expect("the copy").len(),
            2,
            "a warm open paints the same two rows"
        );

        core.set_disliked(&rows[0].id, false).await.expect("undone");
        assert_eq!(
            server.last_body("/api/dislike").as_deref(),
            Some(r#"{"id":"22222222-2222-4222-8222-111111111111","on":false}"#),
            "the SPA's own body (`api.dislike(trackRef(t), false)`)"
        );
    }

    /// The same answer names the artists: one request for the card, and an
    /// artist taken back leaves the device's copy, by either of its ids.
    #[tokio::test]
    async fn the_disliked_artists_come_with_the_list_and_leave_it() {
        let (server, _dir, core) = testing::configured().await;
        assert!(core.cached_disliked_artists().is_empty());
        core.disliked_tracks().await.expect("the list");
        assert_eq!(server.routes(), vec!["GET /api/me/dislikes"]);
        let artists = core.cached_disliked_artists();
        let names: Vec<_> = artists.iter().map(|artist| artist.name.as_str()).collect();
        assert_eq!(names, ["Ascenseur", "June"]);
        assert_eq!(artists[1].id, "43", "no row: its Deezer id names it");

        core.set_artist_dislike("42", false, "", false).await;
        let left = core.cached_disliked_artists();
        assert_eq!(left.len(), 1);
        assert_eq!(left[0].name, "June");
    }
    /// F18: the screen's read leaves first and lands last. The order the admin
    /// just saved, and the title just taken back, are what stays.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_read_in_flight_never_undoes_a_saved_setting() {
        let (server, _dir, core) = testing::configured().await;
        let core = std::sync::Arc::new(core);
        core.settings_sources().await.expect("the copy");
        let mut held = crate::core::gate::hold(&server.base(), "GET /api/sources");
        let reading = tokio::spawn({
            let core = std::sync::Arc::clone(&core);
            async move { core.settings_sources().await }
        });
        held.arrived().await;
        core.save_sources(serde_json::json!({ "main": "youtube" }))
            .await
            .expect("saved");
        held.release();
        let painted = reading.await.expect("no panic").expect("the sources");
        assert_eq!(painted.main.as_deref(), Some("youtube"));
        let kept = core.cached_settings_sources().expect("the copy");
        assert_eq!(kept.main.as_deref(), Some("youtube"));

        let rows = core.disliked_tracks().await.expect("the list");
        let mut held = crate::core::gate::hold(&server.base(), "GET /api/me/dislikes");
        let reading = tokio::spawn({
            let core = std::sync::Arc::clone(&core);
            async move { core.disliked_tracks().await }
        });
        held.arrived().await;
        core.set_disliked(&rows[0].id, false).await.expect("undone");
        held.release();
        let painted = reading.await.expect("no panic").expect("the list");
        assert_eq!(painted.len(), rows.len() - 1);
        assert_eq!(
            core.cached_disliked_tracks().expect("the copy").len(),
            rows.len() - 1
        );
    }

    /// A read of `/api/access` that left before a grant or a group change never
    /// undoes it, on the screen nor in the device's copy.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_access_read_in_flight_never_undoes_a_grant_or_a_group() {
        let (server, _dir, core) = testing::configured().await;
        let core = std::sync::Arc::new(core);
        core.settings_access().await.expect("the copy");
        let mut held = crate::core::gate::hold(&server.base(), "GET /api/access");
        let reading = tokio::spawn({
            let core = std::sync::Arc::clone(&core);
            async move { core.settings_access().await }
        });
        held.arrived().await;
        core.set_grants_view("deezer", "acc-1", "stream", vec!["u:u2".into()])
            .await
            .expect("granted");
        core.set_grants_view("youtube", "", "stream", vec!["u:u2".into()])
            .await
            .expect("granted without an account");
        let left = core
            .set_group_members("g1", Vec::new())
            .await
            .expect("the members");
        assert!(left.is_empty());
        core.create_group("Bureau").await.expect("a group");
        held.release();
        let painted = reading.await.expect("no panic").expect("the access");
        for access in [painted, core.cached_settings_access().expect("the copy")] {
            let granted = vec!["u:u2".to_owned()];
            assert_eq!(access.providers[0].accounts[0].grants["stream"], granted);
            let anonymous = access.providers[1].anonymous_use.as_ref().expect("a block");
            assert_eq!(anonymous.grants["stream"], granted);
            assert_eq!(access.groups[0].members, Some(Vec::new()));
            assert_eq!(access.groups[0].name, "Maison");
            assert_eq!(access.groups[1].id, "g2");
        }
        core.delete_group("g2").await.expect("deleted");
        assert_eq!(
            core.cached_settings_access()
                .expect("the copy")
                .groups
                .len(),
            1
        );
    }

    /// The verdict asked at the opening is about the OLD credential once another
    /// one is saved: it never lands over the test that followed the save.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_verdict_in_flight_never_covers_a_newer_credential() {
        let (server, _dir, core) = testing::configured().await;
        let core = std::sync::Arc::new(core);
        // The opening's verdict (`expired`), then « Tester » alone, then a save.
        for save in [false, true] {
            server.expire_deezer(true);
            assert!(!core.deezer_status(false).await.expect("the copy").ok);
            let mut held = crate::core::gate::hold(&server.base(), "GET /api/deezer/status");
            let reading = tokio::spawn({
                let core = std::sync::Arc::clone(&core);
                // A test in flight is not older than a save alone: it too yields.
                async move { core.deezer_status(save).await }
            });
            held.arrived().await;
            server.expire_deezer(false);
            if save {
                core.save_deezer_arl(&"a".repeat(64)).await.expect("saved");
            }
            assert!(core.deezer_status(true).await.expect("tested").ok);
            held.release();
            let painted = reading.await.expect("no panic").expect("a verdict");
            assert!(painted.ok, "save={save}");
            assert!(core.cached_deezer_status().expect("the copy").ok);
        }
    }

    /// The card's read that left before the ARL was saved never puts the old hint back.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_settings_read_in_flight_never_undoes_a_saved_credential() {
        let (server, _dir, core) = testing::configured().await;
        let core = std::sync::Arc::new(core);
        core.settings_server().await.expect("the copy");
        let mut held = crate::core::gate::hold(&server.base(), "GET /api/settings");
        let reading = tokio::spawn({
            let core = std::sync::Arc::clone(&core);
            async move { core.settings_server().await }
        });
        held.arrived().await;
        core.save_deezer_arl(&"a".repeat(64)).await.expect("saved");
        let fresh = core.settings_server().await.expect("read back");
        assert_eq!(fresh.deezer.arl_hint.as_deref(), Some("…aaaa"));
        held.release();
        let painted = reading.await.expect("no panic").expect("the settings");
        for settings in [painted, core.cached_settings_server().expect("the copy")] {
            assert_eq!(settings.deezer.arl_hint.as_deref(), Some("…aaaa"));
        }
    }
}
