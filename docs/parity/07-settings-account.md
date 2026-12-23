# 07 — Réglages, compte, session, onboarding, invitations, admin, LAN (web ↔ native BACKEND parity)

Read-only inventory (§« Status after lot z7 »: lot z7 status lines, 17 contracts `settings/*`). Repo: /home/user/Neezer (HEAD as checked out). Paths are relative to the repo root.
Web client core = `webapp/src/lib/api.js` `req()`; native client core = `desktop/crates/nz-api/src/client.rs` (+ `endpoints/*.rs`), reached through `mobile/rust/crates/nz-core` and `nz-ffi`, driven by Kotlin models in `mobile/android/feature/*`.

Legend. Status: SAME / DIFFERENT / MISSING / NATIVE-ONLY. "Proven by": what exists under `mobile/rust/crates/nz-core/tests/`.
**Important and global: NOTHING in this area is proven by a real-server test under `nz-core/tests/`.** That directory holds `live.rs` (ignored unless `NZ_LIVE_URL`; only parses `release_settings`, `upload_usage`, `dislikes` — OK/FAIL, no request sequence), `real_*.rs` (archive, dislikes, episode_transcript, genres, head, nowplaying, playlists, podcasts, replace — only `common/mod.rs::login` touches this area, as set-up, no assertion) and `decode_guard.rs`. What exists instead:
 - unit tests with a hand-written fake server INSIDE `src/` (`settings/testing.rs` `SettingsServer` logs `{method,path,body}`; same idea in `admin/testing.rs`, `onboarding/testing.rs`, `core/testing.rs`, `lan/tests.rs`). They record the sequence (`server.routes()`), but against what the author believes the server says, not the real one.
 - `desktop/crates/nz-api/tests/bench.rs` (real `perf_api.py --serve` server, outside nz-core/tests): `login_me_and_401_round_trip_against_the_bench`, `an_optional_route_is_told_apart_from_a_missing_one`, `a_not_ready_and_a_conflict_are_told_apart_by_the_real_server`, `the_accounts_auto_payload_is_the_shape_the_server_reads` (PUT /me/accounts/<id> {auto:{kind:bool}}). Those are the only real-server proofs touching this area.
So every "Proven by" below is "none (real server)" plus the fake-server unit test where one exists (checked = I opened it; "(not opened)" = name only).

---------------------------------------------------------------------------------------------------
## 0. Transport-level differences that apply to EVERY row (web `api.js req()` vs native `nz-api client.rs`)

| # | Web (`webapp/src/lib/api.js`) | Native (`desktop/crates/nz-api/src/client.rs`) | Status |
|---|---|---|---|
| G1 | GET deadline `GET_DEADLINE_MS`=30 s (api.js:60), 8 s patience when a cached copy exists (:59); `SLOW_GET` 120 s for `/storage`, `/archive/cleanup/preview`, `/replace/candidates`, `/youtube/*` (:63-64, :1097, :1104). **Mutations: NO timeout** (:56-58, :142). | `ANSWER_TIMEOUT` = 12 s on EVERY request incl. mutations and `/storage` / cleanup preview (client.rs:194, `attempt()` `.timeout(ANSWER_TIMEOUT)`); `CONNECT_TIMEOUT` 4 s (:190). | **SAME, with two final native choices better on a phone.** GET 30 s, 120 s on the same `SLOW_GET` routes (a test reads them out of `api.js`), copy after 8 s while the request finishes; none for a mutation. (a) Connect 10 s in all, once (was 4 s x 4 tries: 18.8 s on a dead link, and no room for DNS + TCP + TLS at a 1.3 s round trip); the web waits its 30 s. (b) A mutation on a dead link ends in 30 s through `TCP_USER_TIMEOUT`, while a server at work is waited for (measured under `iptables DROP`: 30.7 s on an open connection, 10.0 s on a new one, 45 s of live work answered). The web cannot see the socket, so its switches (heart, « je n'aime pas », follow) take `timeout: 30 s`. Proven by: `nz-api/tests/deadlines.rs`, `audit-api.test.mjs` |
| G2 | A timed-out GET is **not retried** (`!timedOut`, api.js:199) and keeps the cached copy. | A timeout is `is_network_failure` → `ApiError::Offline` (client.rs:2066, :1794-1797) → `is_transient` true (:2160) → GET on User lane retried up to `MAX_GET_ATTEMPTS`=3 with `backoff(400·2^n ≤6000 +jitter≤250)` (:1555-1590) AND `note_unreachable()` flips the whole app offline. So a slow `/storage` or `/archive/cleanup/preview` (inline archive walk) costs 3×12 s and marks the app offline; web waits up to 120 s once. | **SAME** — a timeout is never asked again and the slow routes have 120 s. Proven by: `nz-api/tests/deadlines.rs` |
| G3 | Retry: GET only, 3 retries on network failure (not on timeout / known-offline `wasOnline`) and on 502/503/504, backoff `min(400·2^a,6000)+rand(250)` (api.js:14, :199, :253). `X-NS-Error` responses never retried (:234-252). | Same numbers for `Lane::User` GET started online (client.rs:1558-1590, error.rs:255-262); `X-NS-Error` → `ApiError::Provider`, not retried (classify :1822). Background lanes: 2 attempts, only on `Retry-After`. | **SAME** — `MAX_GET_ATTEMPTS = 4`, same backoff, on a network failure or 502-504, never after a deadline. With a copy on the device a dead link is asked ONCE and the copy served (both). Background GET: a native Prefetch/Bulk repeats once, after the server's own `Retry-After` (kept: a download would otherwise fail on « busy »; the web's warmer comes back by itself). Proven by: `nz-api/tests/deadlines.rs` |
| G4 | Every request carries `Content-Type: application/json` (even GET) and `credentials: include`; no `Accept`. | `Accept` always; `Content-Type` only when a body exists (client.rs:1637-1646). `User-Agent: neezer-desktop/<ver>`. `X-NS-Background: 1` only on Prefetch/Bulk lanes. | **DIFFERENT, final** — cosmetic, no effect on the server |
| G5 | Mutations send a body only when the caller gives one: `logout`, `sync`, `releases/check`, `archive/cleanup`, `cache/flush`, `lan/rotate`, `onboarding/feed/retry`, `onboarding/artists/done` (non-skip), `onboarding/account/done`, invite `renew`/`revoke`, DELETE of group/service/account/device/friend/track-share → **no body** (api.js:386, :396, :400, :453-457, :1052, :1098, :1105, lan.js:78-80/112/150/236). | Native `send_none(DELETE, …, &json!({}))` sends **`{}`** for `delete_group`, `unlink_account`, `disconnect_service`, `lan_revoke`, `lan_remove_friend` (endpoints/auth.rs:79, accounts.rs:35, settings.rs:~188, lan.rs:83-90/118-124). `post_feed_retry`, `post_artists_done(skip=false)`, `post_account_done`, `rotate_lan_key` send **`{}`** (onboarding/wire.rs:527-570, settings/mod.rs:343-352). `post_action`/`post_value` (logout, sync, cache/flush, cleanup, invite renew/revoke) send no body ✓. | **SAME** — no body where the web sends none (`send_empty`); the `{}` left (`/leave`, `/transcribe/stop`, `/track/<id>/share`) are the web's own |
| G6 | JSON `null`/`undefined`: `body({arl, mode})` with `mode` undefined omits the key. | `serde_json::json!({"arl":…,"mode": mode})` with `None` → `"mode":null` (accounts.rs:27-33). | **SAME** — `mode` is left out when there is none, and so is `n` of `/radio/next`; the other `null`s (`folder`, `color`, `archetype`, `old_parent`, `label`) are sent by the web too |
| G7 | Query strings built with `URLSearchParams` (spaces → `+`, insertion order) or `encodeURIComponent`. | `nz_api::endpoints::query` uses `encode` (%20) in the order written in each fn; onboarding builds its own strings. | **DIFFERENT, final** — the encoding only; an order that differs is noted per row |
| G8 | A 401 sets `user=null` (and drops the cached copy); `remote ended` 401 is special (api.js:209-226). | 401 clears the jar + owner, `ApiError::Unauthorized`; `remote ended` → `RemoteEnded` (client.rs:1809-1820); `core/session.rs` emits `SessionEvent` once. | SAME |
| G9 | `/api/<settings routes>` are never in the offline GET cache (`isCacheable` lists /me/playlists, /me/favorites, /me/favorite-ids, /me/local, /playlist/, /album/, /artist/, /moods, /lyrics/, /credits/person, track credits). | Same list (`cache_trait.rs:42-58`); the settings/admin/onboarding screens additionally keep their OWN snapshot files (`settings/wire.rs::Snapshot`, `admin/wire.rs::Snapshot`, `onboarding/wire.rs`) painted first, then the SAME request is still sent by Kotlin (`screenFlow` cached→fresh). | SAME on the wire; extra local copy |

---------------------------------------------------------------------------------------------------
## 1. Session, boot, setup, updates

### 1. Connexion (login form)
- Web: `routes/Login.svelte:30` → `api.login` (api.js:384): `POST /api/login` body `{username,password}`; no retry; answer `{user}` → `user.set`. Errors: 401 "Nom d'utilisateur ou mot de passe incorrect", 429, offline text (Login.svelte:16-24). After `user` set: App.svelte:424-436 fires loadFavorites, initPodcastProgress, startHealthWatch, party/remote hosting (not this area).
- Native: `core/session.rs:44` `Core::login` → `Api::login` (endpoints/auth.rs:23) `POST /login` `{username,password}`; answer is `/me` body, no second request; `set_me`. 401 → `CoreError::Invalid "Nom d'utilisateur ou mot de passe refusé"`.
- Status: SAME (requests). Timeout 12 s vs none on web (G1).
- Proven by: none (real server). `nz-api/tests/bench.rs::login_me_and_401_round_trip…` (real, outside nz-core/tests) checks login+me+logout; `core/session.rs::login_sets_the_session_and_tells_the_shell_once`, `a_refused_password_is_not_an_ended_session` (fake server, COUNT/event).

### 2. Démarrage : restauration de la session (`GET /me`)
- Web: `App.svelte:421 bootSession` (api.me at :438). Offline + saved user (`localStorage auth.user`) → NO request, `user=saved`, `bootedOffline`. Online: `GET /api/me` (GET retries 3×, 30 s deadline). `r.remote` → rebuild as remote control. `r.user.onboarding` done/empty → `loadFavorites()`. On 401 → `user=null`. On any other error with a saved user → keep `saved`, set `bootProblem`, `armRevalidate()`. No saved user → `bootProblem=e` (screen "Réessayer").
- Native: `core/session.rs:73 Core::restore`: no server → none; **offline → returns None with 0 request**; jar empty → None, 0 request; else `GET /me` through `api.bytes(User,"/me")` (same 3-try policy, but 12 s timeout, G1/G2); 401 with no person confirmed this launch → quiet None; any other error → `Err`. Kotlin `SetupModel.restore` (`feature/setup/SetupModel.kt:293-301`) does `runCatching{service.restore()}.getOrNull()` → **any error is "nobody"** → the person lands on the login/setup screen instead of staying signed in with a saved user. The kept person (`session.me`, `remember_me`) is only used for downloads ownership.
- Status: DIFFERENT. (a) no "saved user + server error → stay signed in" path, (b) no `bootProblem`/Réessayer, (c) `r.remote` (remote-control claim) not handled here (out of area), (d) offline launch yields None vs web's saved session.
- Proven by: none (real server). `core/session.rs::restore_uses_the_saved_cookie_and_origin`, `has_session_reads_the_jar_without_a_socket`, `a_launch_with_a_dead_cookie_answers_nobody` (fake server, COUNT).

### 3. Revalidation de la session après un échec / retour réseau
- Web: `App.svelte:560-590 armRevalidate/revalidate`: after a non-401 failure with a saved session: `GET /api/me` at 5, 10, 20, 40, 60, 60 s (`failureDelay(n,5000,60000)`), never while hidden, max 6 tries, then the banner "Réessayer"; also `bootedOffline && $online` → one `revalidate()`. Success → `user.set`, `loadFavorites()`.
- Native: none. No equivalent loop in `nz-core` or Kotlin (grep `armRevalidate|revalidate` in `mobile/android` → 0 hits).
- Status: MISSING. Proven by: none.

### 4. Déconnexion
- Web: `Settings.svelte:724`, `components/Sidebar.svelte:153`, `Invite.svelte:263`: `POST /api/logout` (no body, no retry); failure ignored; `user.set(null)` regardless (Invite.svelte shows an error and stays signed in instead). REMOTE → `leaveRemote` (POST /remote/leave, other area).
- Native: `core/session.rs:120 Core::logout`: FIRST `lan::end_session` (lan/mod.rs:501 → `nz_lan::enroll::forget` → `DELETE /api/lan/devices/self` when a LAN identity exists and the link is up), then `forget_liked`, then `POST /logout` **only if online**; offline → local cookie wipe only; `set_me(None)`; never an error.
- Status: DIFFERENT — extra request `DELETE /lan/devices/self` before logout (conditional on a LAN identity); offline logout sends nothing (web would try and fail). Body-less POST ✓.
- Proven by: none (real server). `core/session.rs::logout_clears_the_jar_even_offline` (fake, jar only); `nz-api/tests/bench.rs` real logout (jar + 401 afterwards).

### 5. Session expirée en cours d'usage (401 ≠ échec de connexion)
- Web: `api.js:209-226`: 401 → `user.set(null)` → App shows Login; cached copy of that path dropped.
- Native: `client.rs:1809` + `core/session.rs:267 classify`: jar cleared, `SessionEnded` once to the shell; login's own 401 is `Invalid`.
- Status: SAME (behaviour, no request). Proven by: `core/session.rs::a_401_on_a_live_session_ends_it_once` (fake).

### 6. Choisir le serveur et le sonder (écran d'installation)
- Web: none (same-origin). 
- Native: `setup/probe.rs:138 probe_server` (TLS handshake probe sending nothing + `GET /version` User lane, `api.bytes`), `core/server.rs:79 set_server` (stores origin, `GET /version` via `probe_version` :147, only if online; offline → `Offline`, 0 request).
- Status: NATIVE-ONLY. Proven by: none (real). `core/server.rs` tests (TLS, fake).

### 7. Épingler un certificat / sonde TLS
- Web: none. Native: `core/server.rs:168 pin_certificate`, `:217 probe_certificate`; no HTTP route. Status: NATIVE-ONLY. Proven by: `core/server.rs` unit tests with a TLS fixture.

### 8. Migration depuis l'ancienne app WebView
- Web: none. Native: `setup/migration.rs:303 run_migration` (may call `set_server` → `GET /version`; otherwise local files/kv). Status: NATIVE-ONLY. Proven by: unit tests in `setup/migration.rs`.

### 9. Mise à jour du SPA (`/app/version.json`)
- Web: `lib/appversion.js` `initVersionWatch` (:359) → `checkForUpdate` (:158) `fetch("/app/version.json",{cache:"no-store"})` at start, every 30 min (`CHECK_INTERVAL`), and on foreground when >10 min old; stages the build through the service worker; auto-reload ≤2× within 90 s of boot.
- Native: none (no SPA bundle). Status: MISSING (not applicable by design). Proven by: n/a.

### 10. Vérifier la version de l'app Android (avis "nouvelle version")
- Web: `appversion.js:249 checkAndroidUpdate`: only inside the Android WebView shell; once per launch `GET /api/version` (via fetch, not `api.req`), compares `android.version` with `NSNative.appVersion`; notice "Installer"/"Télécharger" (`bridgeVersion>=2` → in-place install).
- Native: `setup/update.rs:83 native_update_version`: `GET /version` on **Bulk lane** (X-NS-Background), reads `android.native.{apk,version}` (the web reads `android.{version,apk,url}`); triggered by the user from `feature/setup/UpdateCard.kt`/`Updater.kt` — **no automatic once-per-launch check** (UNSURE: I did not read where the Settings "versions" row or the shell call it).
- Status: DIFFERENT (different JSON branch, lane/header, trigger). Proven by: `setup/update.rs` unit tests (fake loopback), none real.

### 11. Télécharger et installer l'APK natif
- Web: bridge `NSNative.installUpdate()` / external link (appversion.js:186-215), no route of its own beyond `/api/android/apk` served by the shell.
- Native: `setup/update.rs:101 fetch_update`: channel check `GET /version` (Bulk) then `GET /android/native-apk?abi=<arm64-v8a|armeabi-v7a|x86_64>` (Bulk, `download_to`), 3 attempts, 5 s wait on a 202 JSON body, 64 KiB–200 MiB, ZIP magic check.
- Status: NATIVE-ONLY. Proven by: unit tests in `setup/update.rs` (fake server: 202→200, truncated, old server).

### 12. Migration des clés locales (`keys.v2`)
- Web: `lib/keymigrate.js:25 migrateKeysOnce` (idle callback after boot, `App.svelte:~410`): renames IndexedDB records from Deezer ids to track UUIDs; **no HTTP request**.
- Native: n/a (own stores). Status: MISSING (not applicable; zero requests). Proven by: n/a.

### 13. Veille de l'état du compte Deezer (notice « Deezer est injoignable », ARL expiré)
- Web: `lib/deezerhealth.js:138 initDeezerHealth` started for EVERY signed-in user (`App.svelte:511 startHealthWatch`): `GET /api/deezer/status` (no `force`) at start, every 15 min (`INTERVAL`), after any 5xx (`onServerError`, api.js:238/257, ≥60 s apart `MIN_GAP`), and re-armed at `retry_in*1000+2000` clamped 30 s…5 min while `reason:"network"`. Pushes notices (admin gets "Réglages" action → `/settings/sources`). Skipped while offline.
- Native: none. `deezer_status` exists only inside the Settings (`settings/mod.rs:643`) and Serveur (`admin/mod.rs:432`) screens. grep `deezer_status|DeezerStatus` outside settings/admin → nothing. No 5xx hook.
- Status: MISSING. Proven by: none.

---------------------------------------------------------------------------------------------------
## 2. Réglages shell and local-only categories

### 14. Ouverture de Réglages : sonde « Appareils et amis »
- Web: `Settings.svelte:107` (non-remote): `lanFeature()` (lib/lan.js:93) = `GET /api/lan/status` through `api.get` (User lane, no background header), result memoised for the page load (one request per page load); 404/401/403 cached as "not supported", network failure not cached. Decides whether the category is drawn.
- Native: `lan/mod.rs:627 start` → `api.has_route("/lan/status")` = **`OPTIONS /api/lan/status`** on the **Prefetch lane (X-NS-Background: 1)** (client.rs:1078-1101), once per login/feature; `Some(false)` ⇒ `LanError::Unsupported`. Then enrolment (`lan_status` on Prefetch, `lan_enroll` POST /lan/enroll Bulk, `lan_roster` GET /lan/roster with If-None-Match, Bulk) — node-only traffic, see row 62.
- Status: DIFFERENT (method OPTIONS vs GET, background header, trigger).
- Proven by: none real; `desktop/crates/nz-api/tests/bench.rs::an_optional_route_is_told_apart_from_a_missing_one` (real server, `has_route`).

### 15. Catégories purement locales (Lecture & son : effets/EQ, Apparence/thème, Animations, Téléchargements : qualité par défaut / cache de lecture / préchargement / « seulement téléchargés », Titres téléchargés, Assistance journal)
- Web: `Settings.svelte:859-955`, `AudioEffects/AppearanceSettings/VisualizerSettings.svelte`: `persisted()` stores in `localStorage` (`offline.quality`, `cache.limit`, `cache.prefetchCount`, `fx.eq.*`, `ui.theme`, …) and IndexedDB; **no request**. EQ presets are local (stores.js:111-112, :280).
- Native: `settings/local.rs` `LocalSettings` over `kv` (`Core::set_local_setting`), Kotlin `SettingsModel.localWrite/setDownloadQuality/…`; Assistance = `Core::diagnostic_report` (settings/mod.rs:719), no request.
- Status: SAME (no request on either side). Proven by: `settings/mod.rs::animations_off_is_stored_apart_from_eco`, `the_report_names_the_photosensitivity_acceptance` (local).

---------------------------------------------------------------------------------------------------
## 3. Réglages → Sources

### 16. Ouverture de « Sources » (cartes ordre, comptes, accès, + ARL/statut Deezer pour l'admin)
- Web: `Settings.svelte:309-322` (reactive, admin only: `GET /api/settings`, `GET /api/deezer/status` via `loadSettings`/`refreshDeezerStatus`, fired synchronously at component init) + children `SourceOrder.svelte:25` (`GET /sources`), `MyAccounts.svelte:89` (`GET /me/accounts`), `AccessSettings.svelte:29` (`GET /access`). Non-admin: only the last three. Gate = `$user.admin` (from /me).
- Native: `SettingsModel.kt:260 loadSources`: `/sources`, `/me/accounts`, `/access` launched concurrently; only after `/access` answers with `admin==true` → `admin()` (:304): `GET /settings` then (if it succeeded) `GET /deezer/status` (`deezerStatus(false)`), serial.
- Status: DIFFERENT — same request SET (3 / 5 for admin) but different order (web admin: settings,status first, then the three; native: three concurrent, then settings, then status), gate comes from `/access.admin` not `/me`, and native skips `/deezer/status` when `/settings` fails. (UNSURE: exact web fetch order — inferred from Svelte init order.)
- Proven by: none real. `settings/mod.rs::a_cold_sources_section_costs_three_and_a_warm_one_none` (opened: asserts route LIST `GET /api/sources, /me/accounts, /access` in that order — SEQUENCE for the three; says a warm open asks 0 at the core, Kotlin still re-asks), `the_admin_card_asks_the_spas_two_routes` (not opened).

### 17. Ordre des sources — lecture
- Web: `SourceOrder.svelte:18 load` → `loadSources` (`lib/sources.js:86`) `GET /api/sources`; also writes `user.sources` brief list (adopt).
- Native: `settings/mod.rs:116 settings_sources` → `GET /sources`. Status: SAME. Proven by: row 16 test (SEQUENCE).

### 18. Ordre des sources — enregistrer (flèches, « Principale », « Classer par qualité », interrupteur)
- Web: `SourceOrder.svelte:61-72 save` → `saveSources` (sources.js:87): `PUT /api/sources` body `{order:[lead,...fallbacks,...off]}` or `{enabled:{<id>:bool}}`; the PUT's answer IS the new state (`adopt(full)`). Optimistic preview, rollback + toast on failure; guarded by `saving`.
- Native: `settings/mod.rs:130 save_sources` / `:379 save_sources_order` / `:385 set_source_enabled` → `PUT /sources` same bodies, **then `GET /sources`** (`wire.rs:69-78`, because "the answer carries no admin").
- Status: DIFFERENT (extra GET per save; UNSURE whether web's PUT answer really lacks `admin` — web `adopt` keeps `data` from the PUT answer and reads `data.admin`, so the server probably returns it).
- Proven by: `settings/mod.rs::a_saved_order_is_read_back_from_the_server` (fake, opened by name only).

### 19. Mes comptes — lecture
- Web: `MyAccounts.svelte:54 load` → `GET /api/me/accounts`; numbered reads (stale answers dropped); `schedule()` re-reads every 1.5 s while any account `running`, never while the page is hidden, one `visibilitychange` re-read when visible & running (:89-96).
- Native: `settings/mod.rs:149 settings_accounts` → `GET /me/accounts`; Kotlin `pollImports` (`SettingsModel.kt:424`): `pollJob` cadence 1.5 s while running, doubling to 30 s on failures (web: keeps cadence 1.5 s, no doubling, `if (!data) failed=…`). Not stopped on hidden (UNSURE; Compose lifecycle not read).
- Status: SAME for the request; DIFFERENT for the failure cadence (backoff 3,6,12,24,30 s vs fixed 1.5 s).
- Proven by: row 16 test (sequence for the open); polling none.

### 20. Mes comptes — choisir la plateforme par défaut (segment)
- Web: `MyAccounts.svelte:163 chooseDefault` → `api.setDefaultAccount` (api.js:403) `PUT /api/me/accounts/default` body `{account:id|null}`; answer adopted (no re-read); then `schedule()` (imports start on the server).
- Native: `settings/mod.rs:200 set_default_account` → `PUT /me/accounts/default {account}` then **`GET /me/accounts`** (`refresh_accounts`), then Kotlin `pollImports`.
- Status: DIFFERENT (extra GET). Proven by: none (not opened).

### 21. Mes comptes — import automatique (interrupteur par type)
- Web: `MyAccounts.svelte:184 toggleAuto` → `PUT /api/me/accounts/<id>` body `{auto:{<kind>:bool}}`; answer `r.account` merged; no re-read.
- Native: `settings/mod.rs:184 set_account_auto` → `api.set_account_auto(id,[kind],on)` body `{auto:{<kind>:on}}` (Kotlin passes `listOf(kind)`, SettingsModel.kt:484) ✓ then **`GET /me/accounts`**.
- Status: DIFFERENT (extra GET; body identical). Proven by: REAL `desktop/crates/nz-api/tests/bench.rs::the_accounts_auto_payload_is_the_shape_the_server_reads` (payload only, outside nz-core/tests).

### 22. Mes comptes — « Importer maintenant » + suivi
- Web: `MyAccounts.svelte:200 importNow` → `POST /api/me/accounts/<id>/import` body `{}` (no `kinds` unless given); answer `r.account` merged, then `schedule(true)` → first `GET /me/accounts` after **1.5 s**, repeated every 1.5 s while any `running`; on end `announce()` (toasts) + `invalidatePlaylists()` + `loadFavorites(true)` if anything was added.
- Native: `settings/mod.rs:212 import_account` → `POST /me/accounts/<id>/import` body `{}` (kinds `None`) / `{kinds:[..]}` — Kotlin passes `account.kinds` (SettingsModel.kt:408) so the body is `{kinds:[…all…]}`, **not `{}`** — then immediate `GET /me/accounts`, then `pollJob` (delay then GET every 1.5 s).
- Status: DIFFERENT (body `{kinds:[…]}` vs `{}`, immediate re-read vs +1.5 s, no favourites/playlists invalidation seen in this area — UNSURE, belongs to Library lane).
- Proven by: none real; `settings/mod.rs` tests (not opened).
- Status (2026-12-22, lot offline 2): the END of an import now does what `MyAccounts.svelte#announce` does: the same toasts, then the playlists and the hearts are read again if anything was added. Proven by: contract `settings/accounts-import-landed`, `an_import_that_landed_reads_what_the_web_reads`, JVM `an_import_that_ends_is_announced_and_the_library_follows`.

### 23. Mes comptes — relier Deezer (ARL collé / « Se connecter avec Deezer »)
- Web: `MyAccounts.svelte:225 link` → `POST /api/me/accounts/deezer` body `{arl,mode}` (`mode` = "arl" typed, "browser" from `nativeDeezerLogin`, :249), then `load()` = `GET /me/accounts` (and starts polling).
- Native: `settings/mod.rs:162 link_deezer_account` → `POST /me/accounts/deezer {arl,mode}` where Kotlin `linkDeezer(arl)` passes `mode=null` for a typed ARL (SourcesSections.kt:557) → body `"mode":null`, "browser" for the login screen (:499); then `GET /me/accounts`; then `pollImports`.
- Status: DIFFERENT (`mode:null` vs `"arl"`; server treats both as arl; request count same). Proven by: none.

### 24. Mes comptes — délier un compte
- Web: `MyAccounts.svelte:256 unlink` (two-tap confirm 4 s) → `DELETE /api/me/accounts/<id>` no body, then `load()` `GET /me/accounts`.
- Native: `settings/mod.rs:175 unlink_account` → `DELETE /me/accounts/<id>` **with body `{}`** (G5), then `GET /me/accounts`.
- Status: DIFFERENT (body). Proven by: none.

### 25. « Choisir ce qui est importé » — lecture d'un type (artistes/albums/playlists…)
- Web: `AccountPicker.svelte:42 fetchKind` → `GET /api/me/accounts/<id>/library/<kind>` (+`?fresh=1` on the first read only if asked), `pollJob` every 1.5 s while `refreshing`, ≤20 reads (`MAX_READS`), failure with a list on screen → retry; closing the sheet → `load()` `GET /me/accounts` (MyAccounts.svelte:411).
- Native: `settings/mod.rs:229 account_items` → same route/query (`encode(kind)`); Kotlin `AccountPicker.kt` POLL_MS 1.5 s / MAX_POLLS 20 (:221-223); closing → `GET /me/accounts` + `pollImports` (SettingsModel.kt:505-509).
- Status: SAME. Proven by: `settings/mod.rs::an_accounts_items_are_one_read_and_a_tick_one_write` (fake; one read).

### 26. « Choisir ce qui est importé » — cocher / tout cocher
- Web: `AccountPicker.svelte:118 change` → `PUT /api/me/accounts/<id>/library/<kind>` body `{refs:[...],on}`; optimistic, rollback+toast. 
- Native: `settings/mod.rs:246 set_account_items` same route/body; extra local guards (refs non-empty, ≤64 chars, ≤20 000). Status: SAME. Proven by: same test (one write).

### 27. Sources et accès — lecture
- Web: `AccessSettings.svelte:21` `GET /api/access`. Native: `settings/mod.rs:400 settings_access` `GET /access`. Status: SAME. Proven by: row 16 test.

### 28. Accès — accorder/retirer une fonction à des sujets
- Web: `AccessSettings.svelte:44 setWho` → `PUT /api/access/grants` body `{provider,account,feature,subjects}`; answer's `grants` patched into the row (no re-read).
- Native: `settings/mod.rs:414 set_grants` → same body (`account` "" for anonymous use, per Kotlin — UNSURE), answer read as rows, no re-read. Status: SAME.
- Proven by: `settings/mod.rs::grants_cross_as_feature_and_subjects` (fake; checks request body/answer mapping).

### 29. Accès — créer un groupe
- Web: `AccessSettings.svelte:59 addGroup`: `POST /api/groups` `{name,members:[]}` then `load()` = `GET /access`, opens the editor on `g.id`.
- Native: `settings/mod.rs:429 create_group` `POST /groups {name,members:[]}`; Kotlin `createGroup` (SettingsModel.kt:564) then `service.access()` = `GET /access`. Status: SAME. Proven by: none (not opened).

### 30. Accès — membres d'un groupe
- Web: `AccessSettings.svelte:74 toggleMember` → `PUT /api/groups/<id>` `{members:[ids]}`, answer `r.members` patched. Native: `settings/mod.rs:438 update_group` / `:474 set_group_members` same. Status: SAME.

### 31. Accès — supprimer un groupe
- Web: `AccessSettings.svelte:88 removeGroup` (two-tap) → `DELETE /api/groups/<id>` no body, then `load()` `GET /access`.
- Native: `settings/mod.rs:447 delete_group` → `DELETE /groups/<id>` body **`{}`** (auth.rs:79), then Kotlin `GET /access` (SettingsModel.kt:604-606). Status: DIFFERENT (body only).

### 32. Carte Deezer (admin) — « Tester » le compte
- Web: `Settings.svelte:402 refreshDeezerStatus(true)` → `GET /api/deezer/status?force=1`. Native: `settings/mod.rs:643 deezer_status(force)` / `admin/mod.rs:420 admin_test_deezer` → `GET /deezer/status?force=1`; Kotlin `testDeezer` (SettingsModel.kt:811). Status: SAME. Proven by: `admin/mod.rs::testing_the_account_forces_the_server_to_re_check_it` (fake).

### 33. Carte Deezer (admin) — Enregistrer un ARL collé
- Web: `Settings.svelte:425 saveArl` → `applyArl` (:416): `POST /api/settings` body `{deezer_arl}` (server verifies; refusal 400 with sentence), answer `r.deezer` adopted, `clearDeezerNotice()`, then `GET /api/deezer/status?force=1`. No local shape check.
- Native: `setup/deezer.rs:48 save_deezer_arl` (local check 32–255 chars `[0-9A-Za-z._-]` before any request) `POST /settings {deezer_arl}`; `nz-ffi/src/settings.rs:1044` then **`GET /settings`**; Kotlin `saveDeezerArl` (SettingsModel.kt:781) then `refreshDeezer(force=true)` = `GET /deezer/status?force=1`. No `clearDeezerNotice` equivalent (no notice exists, row 13).
- Status: DIFFERENT (extra `GET /settings`; local validation the web lacks). Proven by: `settings/mod.rs::the_arl_is_posted_once_and_never_kept_here` (fake), `setup/deezer.rs` tests.

### 34. Carte Deezer (admin) — « Se connecter avec mon compte Deezer » (login natif)
- Web: `Settings.svelte:444 linkDeezerAccount` → `nativeDeezerLogin()` (WebView bridge) → same `applyArl` path as row 33.
- Native: Kotlin `saveDeezerLogin` (SettingsModel.kt:796) → same as row 33. Status: DIFFERENT (same as 33: extra `GET /settings`).

### 35. Carte Deezer — « Revenir à l'ARL du serveur »
- Web: `Settings.svelte:458 clearArl` (confirm dialog) `POST /api/settings {deezer_arl:""}`, `dz=r.deezer`, `GET /deezer/status?force=1`.
- Native: `settings/mod.rs:632 clear_deezer_arl` → `POST /settings {deezer_arl:""}` + `GET /settings`; Kotlin then `GET /deezer/status?force=1`. Status: DIFFERENT (extra GET /settings).

### 36. Serveur — Quota d'upload (admin)
- Web: `Settings.svelte:677 saveQuota` → `POST /api/settings {upload_quota_gb:n}`; answer's `upload_quota_gb` shown; no re-read.
- Native: `settings/mod.rs:623 save_upload_quota` and `admin/mod.rs:450 admin_save_quota` → `POST /settings {upload_quota_gb}` then `GET /settings` (`wire::save_server_settings`, admin/wire.rs:384). Status: DIFFERENT (extra GET). Proven by: `admin/mod.rs::the_upload_quota_is_one_field_and_keeps_the_verdict` (fake).

---------------------------------------------------------------------------------------------------
## 4. Réglages → Compte (+ services)

### 37. Carte « Compte » (nom, rôle) / « Quitter le contrôle »
- Web: reads `$user` (from /me or login), no request; remote → `leaveRemote` (other area). Native: `nz-ffi settings.rs:723 identity()` from `Core::me()`, no request. Status: SAME.

### 38. Services de streaming — lecture
- Web: `ServicesSettings.svelte:22 firstLoad` `GET /api/services` (every mount); `lib/services.js:49` also re-reads on **every** `visibilitychange→visible` while the store is loaded (Spotify/YouTube round trips).
- Native: `settings/mod.rs:503 settings_services` `GET /services` when "Compte" opens (`SettingsModel.kt:612 loadServices`); re-read only in `onResumed` after a Spotify consent was launched (:758). Status: DIFFERENT (web re-reads on each foreground; native only after consent). Proven by: row-16-style test (not opened).

### 39. Relier Spotify
- Web: `ServicesSettings.svelte:54 connect` → `linkSpotify` (services.js:29) `GET /api/services/spotify/authorize` → `window.location.href=url`; back: `?svc=…` toast + `GET /services` (visibility). Native: `settings/mod.rs:573 spotify_authorize` `GET /services/spotify/authorize` → system browser; `onResumed` → `GET /services` + toast "Compte … relié". Status: SAME on requests (re-read trigger differs, see 38).

### 40. Relier YouTube Music (coller les en-têtes)
- Web: `YoutubeConnect.svelte:21` → `linkYoutube(headers)` (services.js:34): `POST /api/services/youtube/connect` body `{headers:<string as pasted>}` then `GET /services` (`loadServices(true)`). 2 requests.
- Native: `settings/mod.rs:548 connect_youtube`: `headers.trim()`; `POST /services/youtube/connect {headers}` then `GET /services` **then `GET /me/accounts`** (3 requests; comment says the server also creates the "Mes comptes" YouTube account).
- Status: DIFFERENT (trimmed string, +1 request). Proven by: `settings/mod.rs::youtube_headers_are_posted_once_and_both_lists_read_back` (fake).

### 40 bis. Relier un compte d'une autre source (`linkable`)
- Web: `MyAccounts.svelte linkOther` → `POST /api/me/accounts/source/<id>` body `{secret}`, then `GET /me/accounts`. Native: `settings/mod.rs link_source_account`, the same two. Status: SAME. Proven by: contract `settings/accounts-link-source`, `wire_settings.rs::linking_a_source_sends_what_the_web_sends_and_keeps_no_credential`.

### 41. Délier un service
- Web: `ServicesSettings.svelte:66 disconnect` → `unlink` (services.js:40): `DELETE /api/services/<id>` no body, `GET /services`. Native: `settings/mod.rs:517 disconnect_service` `DELETE /services/<id>` body **`{}`** then `GET /services`. Status: DIFFERENT (body).

### 42. Application Spotify du serveur (admin, client_id)
- Web: Réglages → Serveur, administrators only, a card that loads, fails and retries on its own (`SpotifyApp.svelte:44 save`): `PUT /api/services/spotify/app {client_id}` then `GET /services`. Native: `SpotifyAppCard` on the same page, `SettingsModel.saveSpotifyApp` → `settings/mod.rs set_spotify_app` same + `GET /services`. Status: SAME. Proven by: `wire_settings.rs::the_spotify_app_sends_what_the_web_sends`, `SettingsModelTest.the_server_page_loads_the_spotify_app_for_an_administrator_only`, golden `settings-spotify-app-360dp`.

### 43. Liens partagés (liste, révoquer)
- Web: `SharedLinks.svelte:25` `GET /api/track-shares`; revoke `DELETE /api/track-shares/<id>` (404 = already gone). Native: Kotlin `SharedLinksSection.kt`/`SettingsModel.kt:627 loadSharedLinks`, `:646 revokeSharedLink` → core `actions/shares.rs` (belongs to the track-actions lane; NOT compared in detail). Status: UNSURE (route likely same; owner is the actions area).

---------------------------------------------------------------------------------------------------
## 5. Réglages → Découverte

### 44. Niveau de découverte (curseur)
- Web: `DiscoverySlider.svelte:12 onMount` → `loadDiscovery()` (lib/discovery.js:44): `GET /api/discover/prefs` once per page load; change → 450 ms settle (`SETTLE_MS`) then `PUT /api/discover/prefs {level}`; retunes a playing Flow.
- Native: Kotlin `SettingsModel.kt:937 readDiscoveryLevel` reads the Home store (no request on opening Découverte); `setDiscoveryLevel` (:944) 450 ms (`SETTLE_MS`) then `prefs.setLevel` → core `home/wire.rs` `PUT /discover/prefs {level}` (and `NzShelf.Discovery` invalidation).
- Status: DIFFERENT (no `GET /discover/prefs` on Settings open — relies on Home having read it; PUT same). Proven by: none (home area).

### 45. Titres que vous n'aimez pas — liste
- Web: `DislikedTracks.svelte:26` `GET /api/me/dislikes`. Native: `settings/mod.rs:670 disliked_tracks` `GET /me/dislikes`. Status: SAME. Proven by: `tests/real_dislikes.rs` (REAL server; covers the dislike flow — not opened, name only) and `live.rs` "dislikes" (parse only).

### 46. Titres que vous n'aimez pas — retirer
- Web: `DislikedTracks.svelte:36 remove` → `toggleDislike` (lib/actions.js, per-title write lane, favourite-ids overlay) → `POST /api/dislike {id,on:false}`. Native: `settings/mod.rs:687 set_disliked` → `POST /dislike {id,on}` (`api.dislike`); copy updated. Status: SAME on the request (UNSURE: web's write-lane serialisation/`/me/favorite-ids` interplay not ported here). Proven by: `tests/real_dislikes.rs` (real, name only), `settings/mod.rs::an_undone_dislike_leaves_the_device_copy`.

### 47. Nouveautés (Last.fm) — lecture des réglages (admin)
- Web: `Settings.svelte:330 loadReleases` (tab "discovery", admin): `GET /api/releases/settings`; if `running` → `watchReleases`.
- Native: Kotlin `SettingsModel.kt:844 loadReleases` → `discovery/wire.rs:63` `GET /releases/settings`; polling only after « Vérifier ». Status: SAME for the open (UNSURE: native does not follow a check already running on open, web does — `if (rel?.running) watchReleases()`).
- Proven by: `tests/live.rs` "release settings" (REAL server, parse only, ignored).

### 48. Nouveautés — enregistrer un réglage (case, nombre, clé Last.fm, « oublier la clé »)
- Web: `Settings.svelte:347 saveReleases(key,value)` → `PUT /api/releases/settings {<key>:value}`; the answer replaces `rel`; on failure toast + `GET /releases/settings` + restore control. Last.fm key checked locally `/^[0-9a-fA-F]{32}$/` (:365).
- Native: `discovery/wire.rs:70 save_release_settings` → `PUT /releases/settings` then **`GET /releases/settings`**; Kotlin same 32-hex check (:886). Status: DIFFERENT (extra GET per save).

### 49. Nouveautés — « Vérifier maintenant »
- Web: `Settings.svelte:372 checkReleases` → `POST /api/releases/check` (no body), answer = status; then `watchReleases` (:384): wait **2 s**, `GET /releases/settings`, repeat 2 s after each ANSWER while `running`; stops on the first failure or when the page is left.
- Native: `discovery/wire.rs:80 check_releases` → `POST /releases/check` then immediate `GET /releases/settings`; Kotlin `pollJob` cadence `RELEASES_POLL_MS`=2000 ms, delay-first, backoff on failure (never stops on a miss).
- Status: DIFFERENT (immediate extra GET; failure behaviour). 

---------------------------------------------------------------------------------------------------
## 6. Réglages → Serveur (admin)

### 50. Ouverture de « Serveur »
- Web: `Settings.svelte:277 loadServer` (once, `loaded.server`): `GET /settings`, `GET /deezer/status`, `GET /storage` (120 s deadline), `GET /archive/rules`, `GET /archive/cleanup/preview` (120 s), `GET /archive/status` then `GET /archive/migrate` (serial inside loadArchive; polls start if `running`) + child mounts `EnrichBackfill` (`GET /enrich/backfill`, pollJob 1.5 s), `CreditsBackfill` (`GET /credits/backfill`), `TranscribeSettings` (`GET /transcribe/settings`). Errors collected in `serverError` with one « Réessayer » (`retryServer` re-runs all).
- Native: `AdminModel.kt:728-740` launches 13 reads concurrently: `serverCard` (= `GET /settings` then `GET /deezer/status`), `/storage`, `/archive/rules`, `/archive/cleanup/preview`, `/archive/status`, `/archive/migrate`, **`/analysis/plan`, `/analysis/backfill`**, `/enrich/backfill`, `/credits/backfill`, **`/similar/rebuild`, `/automatch`**, `/transcribe/settings`. Each card has its own « Réessayer » (`retryCard`).
- Status: DIFFERENT — 4 extra reads (plan, analysis job, similar, automatch: they belong to web's Genres/Indisponibles pages, `GenreLibrary.svelte`, `UnavailableList.svelte`), all concurrent vs the web's partly serial, no 120 s deadline (G1/G2: `/storage` and cleanup preview can time out at 12 s → retried ×3 + app flagged offline).
- Proven by: none real. `admin/mod.rs::a_cold_server_page_costs_the_spas_reads_and_a_warm_one_none` (fake; module doc claims "Twelve" while the Kotlin list launches 13 — UNSURE which is current).

### 51. Archive du serveur — « Tout archiver / Favoris / Playlists / Podcasts » + suivi
- Web: `Settings.svelte:481 startBackfill(scope)` `POST /api/archive/backfill {scope}` → toast → `pollJob` (:491): `GET /archive/status` immediately then every 1.5 s until `!running`; a failed read ends the follow-up silently (job continues server-side); end: toast with counts, `loadStorage()` (`GET /storage`).
- Native: `admin/wire.rs:151 start_archive` `POST /archive/backfill {scope}` then `GET /archive/status` (the web's first poll read); Kotlin `poll(JOB_ARCHIVE)` 1.5 s delay-first, bounded backoff on misses (never ends on a miss), end → toast + `refreshStorage` (`GET /storage`). Scopes validated against `all|favorites|playlists|podcasts`.
- Status: SAME sequence on the happy path; DIFFERENT on failures (native keeps following; web stops).
- Proven by: `admin/mod.rs::a_job_starts_returns_at_once_and_its_failures_carry_their_cause` (fake).

### 52. Mettre à niveau les fichiers (migration d'archive)
- Web: `Settings.svelte:523 startMigrate` `POST /api/archive/migrate {force:false}` then `pollMigrate` (:533) `GET /archive/migrate` immediately, every 2 s until done; toast.
- Native: `admin/wire.rs:196 start_migrate` `POST /archive/migrate {force}` + `GET /archive/migrate`; Kotlin `poll(JOB_MIGRATE)` 2 s. Status: SAME (happy path).

### 53. Règles d'archivage — modifier un champ
- Web: `Settings.svelte:597 saveRule(key,value)` `POST /api/archive/rules {<key>:value}`; answer `r.rules` is the new state; if `key` starts with `clean` → `loadCleanup()` (`GET /archive/cleanup/preview`).
- Native: `admin/mod.rs:502 admin_save_rule` → `POST /archive/rules {field:value}` then **`GET /archive/rules`** (admin/wire.rs:166); Kotlin then `refreshCleanup()` when `field.startsWith("clean")` (AdminModel.kt:863). Status: DIFFERENT (extra `GET /archive/rules`). Proven by: `admin/mod.rs::one_rule_is_saved_at_a_time_and_an_unknown_one_never_travels` (fake).

### 54. Nettoyage automatique — prévisualiser
- Web: `loadCleanup` (:621) `GET /api/archive/cleanup/preview` (120 s deadline). Native: `admin/mod.rs:532 admin_cleanup` same route, 12 s + retries (G1/G2). Status: DIFFERENT (timeout/retry). Proven by: `admin/mod.rs::the_cleanup_previews_then_deletes_and_says_what_it_freed` (fake).

### 55. Nettoyage automatique — « Libérer maintenant »
- Web: `Settings.svelte:630 runCleanup` `POST /api/archive/cleanup` (no body, no timeout); then `Promise.all([loadCleanup(), loadStorage()])` (concurrent). Native: `admin/mod.rs:547` `POST /archive/cleanup` (no body ✓, but 12 s timeout, mutation not retried); Kotlin then `refreshCleanup()` + `refreshStorage()` (AdminModel.kt:887-906). Status: DIFFERENT only by the 12 s cap (a long inline cleanup would be reported as failed while the server finishes it).

### 56. Stockage serveur — lecture / « Vider le cache »
- Web: `loadStorage` `GET /api/storage` (120 s); `flushCaches` (:663) `POST /api/cache/flush` then `loadStorage()`. Native: `admin/mod.rs:384 admin_storage` `GET /storage` (12 s), `:467 admin_flush_cache` `POST /cache/flush` then Kotlin `refreshStorage`. Status: DIFFERENT (timeout G1/G2 on /storage).

### 57. Enrichissement MusicBrainz / Crédits — lecture et « Compléter »
- Web: `EnrichBackfill.svelte:35` `pollJob` (lib/jobpoll.js: read now on mount, `every` 1.5 s while running, failure backoff `min(15000, 1500·2^n)`), start `POST /api/enrich/backfill[?force=1]` then `poll.later()` (+1.5 s); `CreditsBackfill` same with `/credits/backfill`. 403 → card hidden.
- Native: `admin/mod.rs:770/784` and `:805/818`: start = POST then immediate GET; Kotlin cadence 1.5 s with backoff cap 30 s. Status: DIFFERENT (immediate read after POST, cap 30 s vs 15 s; `force` query form UNSURE — see `nz-api` `enrich_backfill`).

### 58. Transcription (moteur) — lecture / enregistrer un champ / tester
- Web: `TranscribeSettings.svelte:42` `GET /api/transcribe/settings`; save `PUT /api/transcribe/settings {<key>:value}` chained, answer = new state; probe `GET /transcribe/settings?probe=1`. Native: `admin/mod.rs:940/955/…` → `PUT` then **`GET /transcribe/settings`** (wire.rs:368-374); probe `?probe=1`. Status: DIFFERENT (extra GET after save).

### 59. Analyse / Similaires / Automatch (cartes « Serveur » natives)
- Web: not in Réglages → they live on `routes/Genres.svelte` (GenreLibrary, SimilarRebuild) and `UnavailableList.svelte` (AutomatchPanel). Native renders them under Réglages → Serveur (`admin/mod.rs:642-930`). Status: NATIVE-ONLY placement (the requests belong to the Genres / Unavailable inventories).

### 60. Synchroniser depuis Deezer (admin) — job
- Web: `lib/actions.js:43 runDeezerSync` (Sidebar, Library): `POST /api/sync` (no body), then `GET /sync/status` after **3 s**, every 3 s until `!running`; ≥5 consecutive failed polls → "état inconnu"; end: `invalidatePlaylists()` + `loadFavorites(true)`.
- Native: `library/mod.rs:1031 deezer_sync_start` `POST /sync` (no body) + `:1041 deezer_sync_running` `GET /sync/status`; Kotlin `LibraryImports.kt:166-190`: 3 s, **the first failed poll aborts** the follow-up (web tolerates 5), end: `Change.Account`. Status: DIFFERENT (failure tolerance).

---------------------------------------------------------------------------------------------------
## 7. Réglages → Utilisateurs (admin) and invitations

### 61a. Utilisateurs — première page + invitations en attente
- Web: `AdminUsers.svelte:122-136`: module-level `cache` ≤60 s (`CACHE_TTL`) → no request when fresh; else `GET /api/admin/users?limit=25` (+`q=` when searching; order q, after, limit) then `GET /api/admin/invites?state=pending&limit=200` (once, serial).
- Native: `admin/mod.rs:128 admin_users` `GET /admin/users[?q=][&after=]&limit=25` (same order, endpoints/admin.rs:38-45) and `:275 admin_invites` `GET /admin/invites?state=pending&limit=200`; launched concurrently (`AdminModel.kt:282-289`), always re-read (no 60 s TTL).
- Status: DIFFERENT (no TTL skip; concurrent vs serial). Proven by: `admin/mod.rs::a_cold_users_page_costs_two_and_a_warm_one_none` (fake).

### 61b. Utilisateurs — recherche, « Charger plus », rafraîchir
- Web: debounce 300 ms, ≥2 chars (`scheduleSearch` :313-330); `loadMore` `GET /admin/users?q&after=<next>&limit=25` (stops at `MAX_ROWS`=250); `refresh` `GET /admin/users?q&limit=clamp(rows,25,200)` then `loadInvites(true)`.
- Native: `admin/mod.rs:128` (limit clamp 1..250), Kotlin `loadMore` (:430), `refresh` (:462, limit `coerceIn(25,200)`); debounce in Kotlin (UNSURE: not read). Status: SAME (requests; UNSURE debounce value). Proven by: `admin/mod.rs::the_second_page_continues_the_cursor_and_the_search_travels` (fake).

### 62. Utilisateurs — détail avant suppression / rôle / désactiver / réactiver / supprimer
- Web: `loadDeleteInfo` `GET /api/admin/users/<id>` (only when the delete dialog opens, AdminUsers.svelte:523); `PATCH /api/admin/users/<id>` `{admin:bool}` / `{disabled:bool}` (answer `data.user` replaces the row); `DELETE /api/admin/users/<id>` body `{confirm:<typed name>}` (answer carries `uploads_reassigned`, `podcasts_reassigned`).
- Native: `admin/mod.rs:147 admin_user` (`AdminModel.kt:530` — trigger UNSURE: opened at delete dialog?), `:181/:191 admin_set_role/admin_set_disabled` `PATCH` same bodies, `:240 admin_delete_user` `DELETE {confirm:name}`; optimistic copy + rollback.
- Status: SAME (requests). Proven by: `admin/mod.rs::the_two_account_switches_post_one_field_and_draw_the_servers_row`, `a_refused_switch_rolls_the_copy_back_and_keeps_its_code`, `deleting_an_account_confirms_its_name_and_says_what_moved` (fake).

### 63. Invitations — créer / renouveler / révoquer
- Web: `InviteSheet.svelte:70-79`: `POST /api/admin/invites` body `{note?: <trimmed or omitted>, expires_in: 3600|86400|604800|2592000}`; renew `POST /api/admin/invites/<id>/renew` (no body); revoke `POST /api/admin/invites/<id>/revoke` (no body); link shown = `inviteUrl(token)`.
- Native: `admin/wire.rs:114-136` same bodies (note trimmed/omitted, `expires_in` clamped 3600..2592000), renew/revoke POST without body (admin.rs:97-110 ✓); `invite_url(core, token)` builds the SPA's `/#/invite/<token>` (UNSURE: format not diffed against `inviteUrl`). Status: SAME.
- Proven by: `admin/mod.rs::an_invitation_link_is_the_spas_own_shape`, `a_renewed_invitation_replaces_the_revoked_row` (fake).

### 64. Invitation — page publique « Rejoindre Neezer » : vérifier le lien
- Web: `Invite.svelte:81 inspect` (on mount and on `online` when in error phase): token shape check first (0 request if bad), `POST /api/invites/inspect {token}`; 404 → "plus valide"; 429 message.
- Native: `onboarding/mod.rs:429 inspect_invite` → `wire.rs:360` `POST /invites/inspect {token}`, same shape guard, 404 → `valid:false`; draft name merged. Status: SAME. Proven by: `onboarding/mod.rs::inspecting_an_invitation_costs_one_request_and_a_bad_shape_none`, `a_rate_limited_inspection_carries_the_wait` (fake).

### 65. Invitation — créer son compte
- Web: `Invite.svelte:195` `POST /api/invites/redeem` body `{token,username:<folded>,password,password_confirm:<typed confirm>,request_id}` (request id kept 10 min in sessionStorage so a replay is the same attempt); success → `user.set(r.user)`, `replace(landingFor(user))` (`/onboarding` if `onboarding!="done"`).
- Native: `onboarding/mod.rs:452 redeem_invite` → `wire.rs:382` same body but `password_confirm = password` (confirm compared in UI), same request id/draft (kv, 10 min), `set_me` adopts the session without `GET /me`; 400 `field` → per-field message, 404 → invalid + draft cleared. Status: SAME.
- Proven by: `onboarding/mod.rs::redeeming_costs_one_request_and_signs_the_person_in`, `a_refused_form_names_its_field`, `the_draft_never_holds_the_password_and_expires` (fake).

### 66. Invitation — « utiliser cette invitation » (se déconnecter du compte courant)
- Web: `Invite.svelte:263` `POST /api/logout`; on failure stays signed-in with an error; success → `user=null`. Native: uses `Core::logout` (row 4: LAN identity wipe, offline = local clear only) — Kotlin screen path UNSURE. Status: DIFFERENT (see row 4).

---------------------------------------------------------------------------------------------------
## 8. Onboarding (premier lancement)

### 67. Ouverture de l'étape « artistes »
- Web: `Onboarding.svelte:133-179`: reads sessionStorage copies (list 30 min, liked, queue, search); `load()` (:179): `GET /api/onboarding`; if `step==="done"` → stop (reload to home); if the route is the account step → no more requests; if a search term is restored → `runSearch` (+`loadPage` if empty list); else empty list → `GET /api/onboarding/artists?limit=36`; non-empty cached list → `revalidate` `GET /api/onboarding/artists?limit=36`. Serial (state first).
- Native: `onboarding/mod.rs:544 Core::onboarding` → `tokio::join!` **concurrent** `GET /onboarding` and `GET /onboarding/artists?limit=36` (wire.rs:441 builds `?limit=36[&after=…]`); always both, warm or cold (Kotlin `start()` paints the device copy then calls `service.load()`); module doc claims "0 warm" — that is the painted copy only.
- Status: DIFFERENT — concurrent vs serial; extra artists read when the person is already `done` or on the account step; `?limit=…&after=…` vs web `?after=…&limit=…` param ORDER (api.js:781-792).
- Proven by: `onboarding/mod.rs::the_artists_step_costs_two_requests_cold_and_none_warm` (fake; COUNT), `a_server_older_than_the_feature_is_unsupported`, `a_failed_refresh_keeps_the_copy_and_says_so`.

### 68. Artistes — page suivante (défilement)
- Web: `Onboarding.svelte:248 loadPage` `GET /api/onboarding/artists?after=<cursor>&limit=24`. Native: `wire.rs:441` `GET /onboarding/artists?limit=24&after=<cursor>` (order differs; `encode`d). Status: DIFFERENT (param order only).

### 69. Artistes — recherche
- Web: debounce 350 ms, ≥2 chars (`SEARCH_MIN_CHARS`), `GET /api/onboarding/search?q=<…>&limit=25` (URLSearchParams ⇒ spaces as `+`), stale answers dropped by `searchSeq`; Enter searches at once.
- Native: `onboarding/mod.rs:588 onboarding_search` same route/order (`?q=…&limit=25`, `%20`), query normalised in Rust (`normalize_query`), `<2` chars → 0 request; new call cancels the old (future dropped); debounce in Kotlin (`SEARCH_DEBOUNCE_MS`, value UNSURE). Status: SAME (encoding of spaces differs `+` vs `%20`). Proven by: `onboarding/mod.rs::a_search_is_one_request_and_a_short_term_is_none` (fake).

### 70. Artistes — j'aime / je n'aime plus
- Web: `like` (:430) `POST /api/onboarding/artists/like` body `{deezer_id:String(id), seen:[≤200 ids]}` (`seen` omitted when empty); answer `related` merged. `unlike` (:451) `DELETE /api/onboarding/artists/<id>/like` (no body). Offline: queued (sessionStorage `queue`), flushed serially later (`flushQueue` :587) with drop on 400/404/410/422, abort on `onboarding_done`, then `GET /onboarding` to refresh the count.
- Native: `wire.rs:478 post_like` same body (`seen` ≤200), `:502 delete_like` no body ✓. Queue/flush in Kotlin `OnboardingModel.kt` (offline queue semantic UNSURE — not read). Status: SAME (requests). Proven by: `onboarding/mod.rs::a_like_costs_one_request_and_brings_its_neighbours` (fake).

### 71. Artistes — voisins (related) : suivi d'un « pending »
- Web: `pollRelated` (:540): `GET /api/onboarding/artists/<id>/related[?seen=<comma list>]` first read 900 ms after the like answered `pending`, then after 1.8, 3.6, 7.2, 14.4 and 28.8 s (`lib/onboarding.js#RELATED_WAITS`: 6 requests, 56.7 s), paused while the tab is hidden; failure → slot "failed" + `retryRelated`.
- Native: `wire.rs:509 fetch_related` same route (`?seen=<encoded csv>`); Kotlin `OnboardingModel.kt:319-350` the same six waits (`RELATED_WAITS_MS`). Status: SAME.

### 72. Artistes — suivi de la construction du flux (feed building)
- Web: `startBuildPoll` (:319): while the list is empty and `building`: `GET /api/onboarding` every 2 s, ≤15 tries (`BUILD_TRIES`), only while visible; when `feed.state==="ready"` → `loadPage`; give-up → "la sélection n'est pas encore prête".
- Native: `onboarding/mod.rs:563 onboarding_state` + Kotlin `OnboardingModel.kt:605` 2 s / 15 tries, then `page(null,36)`. Status: SAME (UNSURE: visibility pause not read). 

### 73. Artistes — « Réessayer » le flux
- Web: `retryFeed` (:359): `POST /api/onboarding/feed/retry` (no body); 429 message; `onboarding_done` → home; then `GET /onboarding/artists?limit=36`, then build poll if empty.
- Native: `wire.rs:548` `POST /onboarding/feed/retry` body **`{}`**; Kotlin then `page(null,36)` (:568). Status: DIFFERENT (body `{}`).

### 74. Artistes — « Terminer » / « Passer »
- Web: `finishArtists` (:786) `POST /api/onboarding/artists/done` **no body**; `passArtists` (:815) body `{skip:true}`; answer `step` ("account"/"done"); guarded by `finishBlocked` (min liked, pending, queued, online).
- Native: `wire.rs:527 post_artists_done`: `{skip:true}` ✓ / **`{}`** for finish; Kotlin `OnboardingModel.kt:664/687`. Status: DIFFERENT (`{}` vs no body on finish). Proven by: `onboarding/mod.rs::the_steps_tell_the_server_where_they_are`, `a_refused_finish_is_the_servers_own_sentence` (fake).

### 75. Étape « compte » — options
- Web: `OnboardingAccount.svelte`: uses `record.account` from the `/onboarding` answer as `options` when it is "rich"; else `loadOptions({retries:1})` `GET /api/onboarding/account/options` (one extra attempt after 1.5 s on a non-401/403/404 failure). While an account import runs: re-read `GET /onboarding/account/options` every 1.5 s for 5 min, then every 15 s, ×2 per consecutive failure up to 60 s, paused while hidden, `accountTrouble` after 3 misses.
- Native: `onboarding/mod.rs:679 account_options` always `GET /onboarding/account/options` (one request, Kotlin `loadOptions` :721 on entering the step, no retry); poll `ACCOUNT_POLL_MS`=1.5 s (`OnboardingModel.kt:899`; the 5 min→15 s step-down not found — UNSURE).
- Status: DIFFERENT (always one extra request; no retry; poll schedule UNSURE). Proven by: `onboarding/mod.rs::the_account_step_is_one_request_and_shows_the_running_import` (fake).

### 76. Étape « compte » — relier Deezer / YouTube Music
- Web: `link` (:183) `POST /api/onboarding/account/link` body `{provider:"deezer",arl}` or `{provider:"youtube",headers}` (both trimmed); answer `options` adopted; then `watchAccounts(true)`.
- Native: `wire.rs:583 post_account_link` same bodies (secret NOT trimmed here — UNSURE, Kotlin may trim); answer `options`. Status: SAME. Proven by: `onboarding/mod.rs::linking_an_account_is_one_request`.

### 77. Étape « compte » — importer une playlist par lien
- Web: `startImport` (:222) `POST /api/onboarding/account/import {url}`; then `startPolling` `GET /api/import/playlist/<jobId>` every 1.5 s (first read +1.5 s), ≤5 min (`POLL_MAX`), failed read → +3 s, 404 → "L'analyse a expiré"; hidden tab pauses.
- Native: `wire.rs:608 post_import` same; `:631 fetch_import` same route; Kotlin `IMPORT_POLL_MS`=1.5 s, backoff `IMPORT_POLL_BACKOFF_MS` (value UNSURE). Status: SAME (UNSURE cadence details). Proven by: `onboarding/mod.rs::an_import_starts_in_one_request_and_reports_each_line`, `an_expired_import_says_so`.

### 78. Étape « compte » — enregistrer la playlist importée
- Web: `save` (:248) `POST /api/import/playlist/<id>/save {title, keep:null}` then `startPolling(0)` (immediate `GET /import/playlist/<id>`).
- Native: `wire.rs:647 post_import_save` same body; extra `GET /import/playlist/<id>` only if the answer lacks `id`; Kotlin then polls. Status: SAME (UNSURE for the immediate read).

### 79. Étape « compte » — Terminer
- Web: `finishAccount` (:835): offline → message; a running import arms a second tap; `POST /api/onboarding/account/done` **no body**; 409-ish `artists_not_done` → back to artists. Then `location.reload()`.
- Native: `wire.rs:559` `POST /onboarding/account/done` body **`{}`**; Kotlin `OnboardingModel.kt:930`. Status: DIFFERENT (body).

---------------------------------------------------------------------------------------------------
## 9. LAN (« Appareils et amis »)

### 80. Ouverture de l'écran (appareils, amis, + serveur pour l'admin)
- Web: `LanSettings.svelte:81`: `Promise.allSettled([GET /api/lan/devices, GET /api/lan/friends, lanFeature()])` (the probe is memoised ⇒ usually no 3rd request), then admin → `GET /api/lan/settings`.
- Native: `LanModel.kt` loads devices/friends (`lan/mod.rs:938 devices`, `:966 friends`, User lane) and the admin card via `settings/mod.rs:280 lan_server`: `GET /lan/settings` then `GET /lan/status` — **`lan_status` is a Prefetch-lane call (X-NS-Background: 1)** (lan.rs:46); plus the node start/enrolment (`POST /lan/enroll`, `GET /lan/roster`) which the SPA never does.
- Status: DIFFERENT (admin card reads status again; background header; node traffic). Proven by: `settings/mod.rs::the_lan_server_card_sends_one_field_and_a_renewal_once` (fake), `lan/tests.rs` (not opened).

### 81. Renommer / révoquer un appareil
- Web: `lan.js:70` `PATCH /api/lan/devices/<id|self> {name:trimmed}` (raw `fetch`, no timeout); `:76` `DELETE /api/lan/devices/<id>` no body. Native: `lan/mod.rs:951 rename` (`PATCH {name}`, 1–64 chars check), `:945 revoke` (`DELETE` with `{}` body). Status: DIFFERENT (DELETE body, 12 s timeout).

### 82. Amis de confiance — ajouter / portée / retirer
- Web: `lan.js:90` `POST /lan/friends {name:trimmed}`; `:107` `PATCH /lan/friends/<userId>` body only the changed field (`{all}` or `{playlists:[ids]}`); `:113` `DELETE /lan/friends/<userId>` no body; picker reads `/me/playlists` from the offline cache (0 request when visited).
- Native: `lan/mod.rs:973/990/1007` same bodies (PATCH carries only the set field via `LanScope{all,playlists}` — assuming serde skips `None`; UNSURE), `DELETE` body `{}`. Status: DIFFERENT (DELETE body; picker source UNSURE).

### 83. Serveur LAN (admin) — interrupteur, durée des identifiants
- Web: `LanSettings.svelte:281/301` `PUT /api/lan/settings` with ONE field `{enabled}` or `{credential_days}` (7–90); answer adopted.
- Native: `settings/mod.rs:296 save_lan_server` same single-field `PUT` (7–90 validated), answer typed `LanServerSettings` — no re-read ✓. Status: SAME. Proven by: `settings/mod.rs::the_lan_server_card_sends_one_field_and_a_renewal_once` (fake).

### 84. Serveur LAN (admin) — « Renouveler la clé »
- Web: `LanSettings.svelte:314 renewKey` `POST /api/lan/rotate` (no body), then `lanFeature({refresh:true})` = `GET /api/lan/status`. 2 requests.
- Native: `settings/mod.rs:339 rotate_lan_key`: `POST /lan/rotate` body **`{}`**, then `GET /lan/settings` **and** `GET /lan/status` (3 requests; status on Prefetch lane). Status: DIFFERENT (body, +1 GET /lan/settings, header).

### 85. Identité LAN d'un appareil — inscription, roster, révocation à la déconnexion
- Web: none (the SPA is not a node). Native: `POST /lan/enroll` (Bulk), `GET /lan/roster` + `If-None-Match` (Bulk), `GET /lan/status` (Prefetch), `DELETE /lan/devices/self` on logout. Status: NATIVE-ONLY.

## Status after lot z7 (2026-12-21)

Lines follow the rows of the sections above (kept here, not inside them). Contracts are
`webapp/test/wire/contracts/settings/<id>.json` (17, recorded from the real SPA, all 17 identical to the web without `--update`);
native halves are `mobile/rust/crates/nz-core/tests/wire_settings.rs` (17 tests, real `perf_api.py --serve` bench). 6 of them failed on the old core, each by an extra read-back GET.

- Rows 16, 17, 19, 27 — Status (2026-12-21, lot z7): **SAME** — 5 reads in one tick for an admin (Kotlin fires `admin()` at once when `sessionAdmin`; `deezerStatus` runs alongside `/settings`, cancelled if `/settings` fails with no copy). Proven by: contract `settings/sources-open` (unordered), `wire_settings.rs::opening_sources_sends_what_the_web_sends` (passes on the old core too: the order fix is Kotlin only, no JVM test, `AppAdmin.service()` is null there).
- Row 18 — Status (2026-12-21, lot z7): **SAME** (was DIFFERENT) — `PUT /sources` answers `sources_payload()` with `admin` (`sourcesapi.py`), so the core adopts it and no longer re-reads `GET /sources`. Proven by: unit `settings/mod.rs::a_saved_order_is_the_servers_answer`. No contract: the bench has no configured source (the web's switch and arrows are disabled).
- Row 20 — Status (2026-12-21, lot z7): **SAME** — one `PUT /me/accounts/default {account}`, its answer decoded as the list. Proven by: contract `settings/accounts-default`, `wire_settings.rs::choosing_no_default_sends_what_the_web_sends` (old core: PUT + GET).
- Row 21 — Status (2026-12-21, lot z7): **SAME** — one `PUT {auto}`, the answer's `{account}` row merged into the kept list (`adopt_account`; GET only without a kept list or for an unknown row). Proven by: contract `settings/accounts-auto`, `one_auto_switch_sends_what_the_web_sends` (old core: +GET).
- Row 22 — Status (2026-12-21, lot z7): **SAME** — `POST …/import {}` (`importNow` passes `emptyList()`), then ONE `GET /me/accounts` 1.5 s later (`pollImports(force = true)`, even when the answer shows the import over). Proven by: contract `settings/accounts-import`, `importing_now_sends_what_the_web_sends` (old core: 3 requests); JVM `an_import_is_followed_once_even_when_it_ended_at_once`.
- Row 23 — Status (2026-12-21, lot z7): **SAME** — body `mode:"arl"` for a pasted ARL (was `null`). No contract: linking needs Deezer.
- Row 24 — Status (2026-12-21, lot z7): **SAME** — Proven by: contract `settings/accounts-unlink`, `unlinking_sends_what_the_web_sends`.
- Rows 29, 30, 31 — Status (2026-12-21, lot z7): **SAME** — Proven by: contracts `settings/group-create`, `settings/group-member`, `settings/group-delete`; `a_new_group_sends_what_the_web_sends`, `a_member_chip_sends_what_the_web_sends`, `deleting_a_group_sends_what_the_web_sends`.
- Row 4 — Status (2026-12-21, lot z7): **SAME** (no LAN identity enrolled: one body-less `POST /logout`; the conditional `DELETE /lan/devices/self` of an enrolled phone is unchanged, zone 8). Proven by: contract `settings/logout`, `signing_out_sends_what_the_web_sends`.
- Rows 38, 42 — Status (2026-12-21, lot z7): opening Compte (`GET /services`, `GET /track-shares`) and the Spotify app (PUT then `GET /services`) are **SAME**. Proven by: contracts `settings/account-open`, `settings/spotify-app`; `opening_the_account_sends_what_the_web_sends`, `the_spotify_app_sends_what_the_web_sends`. Row 38's foreground re-read stays DIFFERENT.
- Row 36 — Status (2026-12-21, lot z7): **SAME** — one `POST /settings`, its answer `{ok, upload_quota_gb, public_download, deezer}` adopted (`settings::wire` and `admin::wire` `save_server_settings`). Proven by: contract `settings/server-quota`, `the_upload_quota_sends_what_the_web_sends` (old core: +GET).
- Row 35 — Status (2026-12-21, lot z7): **SAME** in the core (`clear_deezer_arl` goes through `save_server_settings`, no `GET /settings`); not contracted.
- Row 53 — Status (2026-12-21, lot z7): **SAME** — one `POST /archive/rules`, the answer's `rules` merged into the kept `ArchiveRules` (vocabulary kept). Proven by: contract `settings/server-rule`, `one_archive_rule_sends_what_the_web_sends` (old core: +GET).
- Row 58 — Status (2026-12-21, lot z7): **SAME** — one `PUT /transcribe/settings`, the answer (`_settings_payload()`) adopted. Proven by: contract `settings/transcribe-save`, `one_transcription_field_sends_what_the_web_sends` (old core: +GET).
- Row 61a — Status (2026-12-21, lot z7): **DIFFERENT** — order fixed (`GET /admin/users?limit=25`, then `GET /admin/invites?state=pending&limit=200`; the fresh invitations read waits for the page, the cached copy still paints at once, `AdminModel.loadUsers`, no JVM test); the 60 s TTL skip is still missing. Proven by: contract `settings/users-open`, `opening_users_sends_what_the_web_sends`.
- Rows 62, 63 — Status (2026-12-21, lot z7): **SAME** — Proven by: contracts `settings/user-disable`, `settings/invite-create`; `disabling_an_account_sends_what_the_web_sends`, `a_new_invitation_sends_what_the_web_sends`.
- Row 67 — Status (2026-12-21, lot z7): **DIFFERENT** (narrowed) — `GET /onboarding` first, `/onboarding/artists` only on the artists step (serial, step-gated; `gotoArtists()` reloads when the list is empty); the `?limit=&after=` param order is not re-checked. Proven by: unit `onboarding/mod.rs::the_artists_step_costs_two_requests_cold_and_none_warm` (asserts the order), JVM `back_to_artists_from_an_account_visit_reads_the_list`. No contract: a bench person in onboarding needs a redeemed invite and a new boot.

Still open (precise change):
- Rows 2, 3, 13 — MISSING/DIFFERENT: session revalidation and the Deezer health watch are app-shell work (the phone's `sources-open` therefore does one `GET /deezer/status` before the mark, to carry the `If-None-Match` the web's watch gives).
- Rows 33, 34 — DIFFERENT: FFI `save_deezer_arl` (`nz-ffi/src/settings.rs`) still re-reads `GET /settings`; the bench cannot verify an ARL.
- Row 40 — DIFFERENT: YouTube connect makes one extra `GET /me/accounts`; needs ytmusic to contract.
- Rows 48, 49 — DIFFERENT, forbidden zone: `nz-core/src/discovery/wire.rs` `save_release_settings` and `check_releases` must adopt the PUT/POST answer and drop the immediate GET (web: 2 s, then one GET).
- Row 50 — DIFFERENT: Serveur open sends 4 reads that belong to other pages (plan, analysis, similar, automatch).
- Row 57 — DIFFERENT: the immediate read after a POST.
- Rows 68, 73–75, 79 — DIFFERENT: no onboarding contracts; the account options (row 75) cost an extra request.
- Rows 14, 80–84 — LAN, zone 8.

---------------------------------------------------------------------------------------------------
## Counts

86 rows (61 split into 61a/61b). Tally by row number, after lot z7 (by the latest Status lines, §« Status after lot z7 »):
- SAME 47: 1, 4, 5, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25-31, 32, 35, 36, 37, 39, 42, 45, 46, 47, 51, 52, 53, 58, 61b, 62-65, 69-72, 76-78, 83 (51/52 only on the happy path; 47 UNSURE on "follow a running check"; 4 only without a LAN identity; 16/17/19/27 Kotlin order not JVM-tested; 18, 23, 35 not contracted).
- DIFFERENT 28: all the other numbered rows not listed under another status (61a and 67 narrowed, still open).
- MISSING 4: 3, 9 (n/a by design), 12 (n/a, no requests), 13.
- NATIVE-ONLY 6: 6, 7, 8, 11, 59, 85.
- UNSURE 1: 43.
(Before lot z7: SAME 33, DIFFERENT 42.)
Transport table G1-G9 is separate (G1, G2, G4-G7 DIFFERENT; G3, G8, G9 SAME).

## Top divergences by risk

1. **Client timeout / retry model (G1+G2)**: native 12 s on every request (mutations too) and a timeout is treated as "offline" (3 GET retries, flips the app offline) vs web 30 s GET / 120 s for `/storage` & `/archive/cleanup/preview` / none for mutations. A slow archive walk or cleanup looks like a dead link on the phone.
2. **Extra read-back GET after nearly every write** (rows 18, 20, 21, 22, 33–36, 48, 49, 53, 58, 84): the web adopts the write's answer; native re-GETs (`/sources`, `/me/accounts`, `/settings`, `/archive/rules`, `/releases/settings`, `/transcribe/settings`, `/lan/settings`). Same server effect, ≠ "exactly the same requests".
3. **No Deezer health watch (row 13) and no session revalidation (row 3) / saved-session fallback (row 2)**: web checks `/deezer/status` for every user at login, every 15 min and on any 5xx, and keeps a saved session through a server error; native does neither (a transient `/me` error looks signed-out).
4. **Body-less vs `{}` bodies and `mode:null` (G5/G6)**: DELETE group/service/account/LAN device/friend, POST feed retry / artists done / account done / lan rotate send `{}`; `link_deezer` sends `"mode":null`; `import_account` sends `{kinds:[…]}` instead of `{}`.
5. **Order/shape differences**: onboarding opens with concurrent `/onboarding` + `/onboarding/artists` (always both, even when `done`/account step) and `?limit=&after=` order; Réglages→Sources reads settings/status after the three cards; Serveur opens 13 concurrent reads (4 belong to other pages); LAN probe is `OPTIONS /lan/status` on a background lane (+ `DELETE /lan/devices/self` at logout).
6. **Proof gap**: zero real-server tests under `nz-core/tests/` for any row; only fake-server unit tests in `src/` (with route lists) and four real-server tests in `nz-api/tests/bench.rs`.
