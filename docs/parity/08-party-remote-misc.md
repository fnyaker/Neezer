# 08 — Party / Remote / Car / Récap / Genre studio / Analysis / App links / Covers / leftovers

Inventory only (read-only on the repo). Web = `webapp/src`, native shared client = `desktop/crates/nz-api` (`Api`), mobile core = `mobile/rust/crates/nz-core` (wraps desktop crates `nz-party`, `nz-remote`, `nz-analysis`).
Paths are relative to `/home/user/Neezer`. Lines are approximate (±5) where written `~`.

## 0. Cross-cutting transport differences (apply to every row below)

| Topic | Web | Native |
|---|---|---|
| party/remote loops | raw `fetch` / `lib/remote/wire.js`: per-call timeout (probe 5 s, party poll 6 s, remote 6 s, queue 10 s), **no retry**, `cache:no-store`, never throws | `Api::get(Lane::User)`: **12 s** timeout (`ANSWER_TIMEOUT`), GET retried up to **3×** on Offline/transient 5xx with backoff (`nz-api`) |
| mutations | no default timeout, never retried | 12 s timeout on mutations too |
| gzip bodies | `jsonBody` gzips ≥16 KiB (`Content-Encoding: gzip`) | none in nz-api / nz-remote |
| validators | browser HTTP cache (ETag/304 on `/recap*` etc.) | none (full body each time) |
| background | `X-NS-Background` only when `background:true` (never remote/party) | `Lane::Bulk`/`Prefetch` add `X-NS-Background: 1` |

Status legend: SAME / DIFFERENT / MISSING / NATIVE-ONLY / UNSURE. "Proven by": SEQUENCE (ordered requests asserted), COUNT (number of requests asserted), none.
General proof state: **no test anywhere records the web app's request sequence and compares it to native**. nz-core party/remote tests use in-process fakes; `nz-party` / `nz-remote` real-server tests (`webapp/test/party/server.py`, `webapp/test/remote/server.py`) are behavioural.

## 1. Listen party (web `lib/party/*`, `neezer/webui/party.py`; native `desktop/crates/nz-party`, `nz-core/src/party/mod.rs`)

| # | Action | Web entry + requests | Native | Status | Proven by |
|---|---|---|---|---|---|
| P1 | « Lancer une écoute » (host start) | `party/host.js:66 startParty` → `POST /api/party` `{}` (api.partyStart) | `nz-core/party/mod.rs:283 host` → `party_start(None)` (`nz-api endpoints/remote.rs:77`) POST `/party` `{}` | SAME | fake COUNT (`party/tests.rs`) |
| P2 | Resume hosting after launch | `hostbridge.js:79 maybeResumeHosting` (App.svelte:539, once/session, window 25 min): `GET /party/mine`; `host.js:80 resumeHosting` → `POST /party {resume:<saved id>}`; if returned id differs → `DELETE /party/<id>` | `mod.rs:323 resume`: only if `Host::should_ask`; `GET /party/mine`; **never** `POST /party {resume}` | DIFFERENT (web asks `/party/mine` on every session login; native only when a saved hosting exists; no resume POST) | none |
| P3 | Host clock probe | `clock.js`: `GET /api/party/<id>/clock` burst 12 @40 ms, steady 2000 ms (hidden 5000), timeout 5 s, no retry; 404 → idle 4000; other error wait 2000 | `nz-party/clock.rs`: same burst/steady but via `Api::get(Lane::User)` (12 s timeout, retried ×3); any error → burst=0, sleep 8 s; offset used only after MIN_PROBES 4 | DIFFERENT (timeout, retry, error wait, 404 handling) | none |
| P4 | Host publish state (track change/seek/pause) | `host.js ~490 flush` → `POST /api/party/<id>/state` body `{track:{id,title,artist,album,duration,podcast,gain},playing,buf,t,p,xfade,next:{track,at,start,fade,gap},norm}` or `{track:null,playing:false}`; one in flight, dirty coalescing | `nz-party/host.rs publish_loop (~855-905)`; body `PartyPublish` (`nz-model/party.rs:183`) | DIFFERENT: `next.start` always `0.0` (web: trimmed `plan.start`); `xfade` = `fade if position<fade` (web: `source.xfading()` at change) | none |
| P5 | Publish failure recovery | `s.retry` resend after `publishRetryDelay(n)=min(5000,250·2^min(n,6))` (0.5,1,2,4,5 s) | on non-404 error: sleep 1 s, **no resend** (state believed set; `due` not re-flagged) | DIFFERENT (HIGH) | none |
| P6 | Host heartbeat | every 10 s, only if ≥8 s since last send: `POST /state {hb:1}` | `PartyPublish{hb:true, ..Default}` after ≥10 s; serializes (confirmed by scratch cargo run) to `{"track":null,"playing":false,"buf":false,"t":0.0,"p":0.0,"xfade":0.0,"next":null,"norm":"","hb":true}`; server (`party.py:~455 party_publish`) heartbeat branch needs `"track" not in body` → **not recognised, becomes an idle publish** | DIFFERENT (CRITICAL: guests lose the track whenever 10 s pass with no other publish; not run on a live server) | none |
| P7 | 404 on publish (server forgot party) | `recover`: `POST /party {resume:id}`; same id → republish; different id → stop + adopt new party (lost=true) | `recover`: `party_start({resume:id})`; same id ok; different id → `party_end(new)` + shutdown + lost | DIFFERENT (web adopts, native ends) | none |
| P8 | Page close | `pagehide` → `fetch POST /api/party/<id>/state keepalive {track,playing:false,t,p}` | none | MISSING (UNSURE: app-lifecycle may call `end_host`) | none |
| P9 | « Terminer » (end host) | `host.js:97 endParty`: stop loops, clear saved, `DELETE /api/party/<id>` (errors ignored) | `mod.rs:557 end_host`: stop loops then `party_end` DELETE `/party/<id>` body `{}` | SAME (body `{}` extra) | fake COUNT (`party/tests.rs` host) |
| P10 | Guest landing (peek) | `guest.js peekParty` `GET /api/party/<pid>` `no-store`; 404→null; no retry | `mod.rs:376 peek` → `guest::peek` GET `/party/<pid>`; saved to disk; `cached_peek` 0 requests | SAME for cold, native adds disk cache | fake COUNT (peek=1 cold/0 warm) |
| P11 | « Rejoindre » (join) | `joinParty`: **no re-peek**; `POST /party/<pid>/join {name}` (lid in sessionStorage `party.lid.<pid>`) in parallel with poll and clock; join failure ignored (listen seatless) | `mod.rs:402 join`: name trimmed ≤32; **peek again**, then `take_seat` POST `/party/<pid>/join {name}` serialised before `Guest::start`; failure → Phase::Failed, refuses to listen | DIFFERENT (extra GET, serialised, failure fatal) | fake COUNT |
| P12 | Guest poll | `GET /api/party/<pid>?l=<lid>&q=<spread.toFixed(1)>&st=<status>` (params only when known), 1000 ms (FAST 350 when buffering or handover<4 s), timeout 6 s, failure → next poll still 1 s, offline flag after 6 s; 404 → ended; `me===false` → re-join | `nz-party/guest.rs poll_loop`: `party_state(pid,lid,q:u32 rounded,Some(st))`, `st` always sent; failure backoff 1,2,4,8 s; 404 → Ended; `me==Some(false)` → rejoin (POST join) | DIFFERENT (q integer vs 1 decimal, st always, backoff, 12 s+retry) | none |
| P13 | Guest chunk fetch | `GET /party/<pid>/chunk/<id>/<k>?f=<opus|flac>&sr=<44100|48000>` timeout 20 s; 503 → Retry-After (min 1, default 2); 404 → null; other retry 3; opus decode failure → FLAC fallback persisted `party.fmt`; lookahead ~20 s | `guest.rs chunk_path`: hard-coded `?f=opus&sr=48000`; ≤2 in flight, lookahead 4 chunks; any error retry fixed 2 s ignoring Retry-After; no FLAC fallback; no sr=44100; `api.bytes(Lane::User)` 12 s+retry | DIFFERENT | desktop `nz-party/src/tests/{guest,end_to_end}.rs` real server (chunk route + audio sync, not sequence) |
| P14 | Guest clock | same as P3 on `/party/<pid>/clock` | same as P3 | DIFFERENT | none |
| P15 | « Quitter » (leave) | `navigator.sendBeacon(/party/<pid>/leave, {lid})` on pagehide/leave if lid | `guest.rs leave` POST `/party/<pid>/leave {lid}` via `api.send` fire-and-forget | SAME (sendBeacon vs fetch) | fake COUNT (leave) |
| P16 | Party link | `lib/applink.js shortLink("party",id)` = origin+appRoot+`party/<id>` (pure) | `nz-party host.rs begin`: `server + (party.path or /party/<id>)` | UNSURE (no request; format may differ) | none |

## 2. Remote control (web `lib/remote/*`, `components/RemoteSheet.svelte`; native `desktop/crates/nz-remote`, `nz-core/src/remote/*`)

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| R1 | Controller state poll | `controller.js`: `GET /api/remote/state?sv=<sv|"">` timeout 6 s; POLL 1000 / FAST 300 (within 3 s of a command) / HIDDEN 5000; failure backoff `min(8000,500·2^min(f,4))`; 401 → end(restored) | `nz-remote controller.rs read_once`: `api.get(Lane::User,"/remote/state?sv=")` 12 s + GET retry ×3; same cadence constants, `retry(f)=500·2^min(f,4)`; end on Unauthorized/RemoteEnded | DIFFERENT (timeout/retry stack on top of backoff) | `nz-remote/src/testing.rs` real server (behavioural) + nz-core fake |
| R2 | Queue read | `GET /api/remote/queue` timeout 10 s when `state.qv !== qv` | `GET /remote/queue` when `held_qv != read.qv` | SAME (timeout differs) | same |
| R3 | Command (play/pause/next/prev/jump/...) | `POST /api/remote/cmd {op,args}` timeout 6 s immediate; after OK `schedulePoll(300)`; failure toast + pollNow; never queued across outage | `flush`: each command POST `/remote/cmd` via `api.send` 12 s; follow-up 300 ms read UNSURE | UNSURE/DIFFERENT | none |
| R4 | Seek/volume drag | coalesced 150 ms | **no coalescing** | DIFFERENT | none |
| R5 | « Quitter la télécommande » | `POST /api/remote/leave {}` | `Remote::leave`: stop loop, `POST /remote/leave {}`, `restore()` | SAME | fake |
| R6 | Host poll (lent device) | `host.js`: `GET /api/remote/host/<dev>/poll?since=<n>&chan=<chan>` timeout 6 s; FAST 700 when controllers else SLOW 1500; failure backoff `min(15000,1000·2^min(f,4))`; 401 stop | `nz-remote host.rs`: same path/cadence via `api.get` (12 s+retry) | DIFFERENT (transport) | real server behavioural |
| R7 | Host publish state | `POST /api/remote/host/<dev> {chan,qv,sv,ack,state{index,playing,p,duration,volume,muted,shuffle,repeat,status,track,context,fault},[queue],[settings]}` only on change (80 ms debounce), seek jump >1.5 s, status 150 ms, fault, settings 150, after commands 60 ms, ack, heartbeat 15 s; response `need_queue/need_settings`; gzip ≥16 KiB | `host.rs publish_state (~792)` sets `publish_due` on **every** 120 ms tick and `poll_loop` publishes every iteration ⇒ **POST every 0.7–1.5 s**; no gzip; `context` always omitted; null fields dropped | DIFFERENT (HIGH: request volume 5–20× web while lent) | none |
| R8 | Settings mirror | `settings.js` MIRRORED 34 keys (viz.*, fx.*, fade.*, player.quality, podcast.speeds, cache.*, offline.*) | `nz-core/remote/settings.rs` MIRRORED 4 keys | DIFFERENT | none |
| R9 | « Prêter » (create link) | `RemoteSheet.svelte:95-185` `POST /api/remote/links {level,device,device_name,label,ttl(default 86400)}` then `startHosting()` | `Remote::create_link` POST `/remote/links` same body | SAME | none |
| R10 | List links | `GET /api/remote/links?device=` (every login via `hoststate.js:19 initRemoteHost`, App.svelte:501) | `Remote::links`; startup only when `remote.hosted` flag set | DIFFERENT (startup condition) | none |
| R11 | Revoke link | `DELETE /api/remote/links/<id>` (404 = done) | `revoke_link` | SAME (404 UNSURE) | none |
| R12 | « Tout couper » | `api.remoteRevokeDevice(dev)` first, then stop loops (finally) | `cut_all` stops loops FIRST then DELETE | DIFFERENT (order) | none |
| R13 | Claim token | `RemoteClaim.svelte:31 remoteClaim(token)` → `POST /api/remote/claim` then rememberRemote + reloadHome | `Remote::claim` token-shape check, `POST /remote/claim`, `core.restore()` | SAME (extra local shape check) | none |
| R14 | Command ops table | `commands.js`: play,pause,toggle,next,prev,seek,jump,volume,mute,shuffle,repeat,remove,move,clear,add,play_next,play_queue,shuffle_play,set; MAX_ADD 2000, MAX_QUEUE 5000, `slimTrack` | native ops from `nz-remote` | UNSURE (not diffed op by op) | none |

## 3. Car mode

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| C1 | « Favoris » in car overlay | `lib/car.js`: `api.myFavorites()` GET `/api/me/favorites` (cacheable) then `player.playQueue(tracks,0,{kind:"favorites"})` | `nz-ffi/src/car.rs car_play("favorites")` → `PlayerCommand::PlayEntity{favorites}` resolved in `nz-core/player/flow.rs:121` via `api.my_favorites()` | SAME request (cache differs) | none |
| C2 | Car catalogue / favourite toggle | local pins, `__nsCarFav` | `car_catalogue` = `library_playlists()` + `favorite_ids()`; `car_toggle_favorite` | UNSURE | none |
| C3 | Android Auto browse tree | none | `nz-core/src/auto/mod.rs`: GET /me/favorites, /me/playlists, /playlist/<id>, /history?limit=30 on `Lane::Prefetch` (tap on unseen node `Lane::User`), 15 min disk copy, ≤100 children | NATIVE-ONLY | none |

## 4. Récap

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| Q1 | Years list | `lib/recapyears.js`: `GET /api/recap/years` once, TTL 10 min, no request when known offline, shared in-flight; Home.svelte:182 | `nz-core/discovery/mod.rs:838 recap_years` TTL `RECAP_YEARS_TTL_SECS` in memory | SAME (no ETag/304 natively) | unit fake `the_recap_years_are_asked_once_per_ten_minutes`; `tests/live.rs` shape only |
| Q2 | Open a year | `routes/Recap.svelte`: years then `GET /api/recap/<year>`; chips concurrent; bare `/recap` → years then redirect to latest; malformed year never sent | `discovery/mod.rs ~880 recap(year)`: year range 1000..9999, years + year `tokio::join!` | SAME (UNSURE redirect) | live.rs shape only |
| Q3 | Home card | `RecapHomeCard.svelte`: 0 requests (reads years answer) | discovery home | SAME (UNSURE) | none |
| Q4 | Revalidation | server ETag → browser 304 | none | DIFFERENT (bandwidth) | none |

## 5. Genre studio (web `routes/Genres.svelte`, `components/Genre*`; native `nz-core/src/genres/*`)

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| G1 | Open studio | `GET /api/genre/status`; re-poll 2 s up to 8× while extractor `session_state=="checking"` | `Studio::studio` 1 GET | DIFFERENT (re-poll UNSURE) | `real_genres.rs` COUNT |
| G2 | Candidates | `GET /genre/candidates?limit=40[&sort=active][&last=<name>]` | same | SAME | none |
| G3 | Label a track / undo | optimistic then `POST /genre/label {track,tag}` (skipped if same) | same body | SAME | none |
| G4 | Tag sheet open | `Promise.all([GET /genre/status, GET /genre/track/<id>])` | `track()`: vocabulary from disk copy (0 requests) else 1 status, then GET /genre/track | DIFFERENT | none |
| G5 | After tagging | `GET /analysis/<id>` (`refreshVerdict`, `putAnalysis`) | no caller of `track_analysis` | MISSING | none |
| G6 | Vocabulary create/rename/delete | `POST /genre/tags` (+`POST /genre/tree/edge` if parent) / `PATCH /genre/tags/<id>` / `DELETE`, then `GET /genre/tree` | `write_then_vocabulary`: write then `GET /genre/status` | DIFFERENT (follow-up read) | none |
| G7 | Tree edits (move/edge add/cut, undo, reset) | `POST /genre/tree/move {child,parent,old_parent,weight}`, `POST/PATCH/DELETE /genre/tree/edge`, undo/reset POST; each returns whole tree | `tree_write` same routes, one request | SAME (UNSURE: edge weight `PATCH` – native enum Add/Cut/Move only) | none |
| G8 | Bulk tag | `POST /genre/bulk/preview {scope,tag}` then `POST /genre/bulk {tracks,tag}` | same | SAME | none |
| G9 | Model tab open | relabel/embed/construction GETs | `model_tab` joins same three | SAME (UNSURE) | none |
| G10 | Send model | `PUT /genre/model {labels,weights,dim,kind,hidden,metrics{…,families}}` then `refresh` GET /genre/status and relabel poll `GET /genre/relabel` every 1200 ms | `send_head` PUT only (follow-ups screen's) | UNSURE | none |
| G11 | Disable model / relabel | `DELETE /genre/model` + refresh; `POST /genre/relabel` + poll | native one request per call | UNSURE | none |
| G12 | Share export/preview/import | `GET /genre/share/export` (raw fetch Genres.svelte:828); `POST /genre/share/preview <file>`; `POST /genre/share/import {file,head,tags}`; then head `GET /genre/relabel` poll, tags `GET /genre/share/import` poll 1000 ms, refresh | one request per call, poll per gesture | SAME per request | `real_genres.rs` COUNT |
| G13 | Extractor upload/delete/test | multipart `files`; DELETE; POST/GET test | upload on `Bulk` lane (`X-NS-Background`) | DIFFERENT (lane header) | `real_genres.rs` COUNT |
| G14 | Explorer settings | `GET/PUT /explorer {enabled,archive,pool}` (debounce 300 ms) | admin_* fns | SAME (debounce UNSURE) | `real_genres.rs` COUNT |
| G15 | Library plan/backfill poll | `GET /analysis/plan` + `GET /analysis/backfill` every 1500 ms running else 15 s | admin fns | UNSURE (cadence) | `admin/mod.rs` SEQUENCE vs fake |
| G16 | Training matrix | `GET /genre/labelled` → `POST /genre/embeddings` batches of 200 sequential (user lane) → `GET /genre/pool?limit=600` + batches | `train.rs read_matrix` same order/batch (EMBED_BATCH 200, POOL_MAX 600) but `Lane::Bulk` (`X-NS-Background`); no ≥2-genres filter at fetch | DIFFERENT (lane) | none |

## 6. Server-side analysis

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| A1 | Verdict prime/poll | `lib/analysis.js`: `POST /analyses {ids}`, poll delays [1500,3000,6000,12000,25000], revalidate 30 s (`POST /analyses {ids:[]}`), reask 10 min | no caller of `track_analyses` | MISSING | none |
| A2 | Single verdict | `GET /analysis/<id>` | no caller of `track_analysis` | MISSING | none |
| A3 | Live summary | `POST /analysis/<id>/live` keepalive (`audio/engine.js:1169`, `genre/measure.js:227`) | no caller of `analysis_live` | MISSING | none |
| A4 | Measure runner | `runner.js`: `GET /analysis/plan`, `GET /analysis/todo?limit=20[&embed=1][&after=]`, download original via Range blocks `t.url`, `POST /analysis/<id>/measures {version,…[embedding]}` or `POST /analysis/<id>/embedding`; 409 → version error | `nz-analysis analysis.rs`: `GET /analysis/todo?limit=20[&after=]` on Bulk (no embed=1, no plan), stream Flac via `api.stream(Lane::Bulk)`, `POST …/measures` Bulk; 409 re-read; no `/embedding` | DIFFERENT | none |

## 7. App links, covers, palette

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| L1 | Parse/share links | `lib/applink.js` pure | `nz-core/links/mod.rs parse`, `share.rs` | NATIVE-ONLY logic (no requests) | unit |
| V1 | Cover load | `Cover.svelte`: art URL (CDN or `/api/cover/<id>`), hi-res progressive, 5 s stall watchdog → `/api/cover/<fallbackId>`, 2 cache-busted retries, coverqueue admission | `core/covers.rs cover_path`: one fetch (`api.bytes(Lane::User)` for origin or cookieless `*.dzcdn.net`), 300 MB LRU disk, no proxy fallback/watchdog/progressive | DIFFERENT (UNSURE for Coil on Android) | none |
| V2 | Cover colour | `color.js`: extra 96 px request (`loResCover(url,96)`); `GlobalBackdrop.svelte:150-160` | `viz/palette.rs` from already-fetched pixels, 0 requests | DIFFERENT (fewer requests, UNSURE same colours) | none |

## 8. Leftover routes

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| X1 | Explorer discover | `ExplorerStyles.svelte:142-146` `POST /api/explorer/discover` + GET poll | `nz-ffi/src/discovery.rs:847/882` | SAME (UNSURE cadence) | none |
| X2 | Version check | `lib/appversion.js:252` `GET /api/version` | `nz-api auth.rs:98` | UNSURE | none |
| X3 | Connectivity probe | `lib/net.js:39` `GET /api/me` every 2 s ×1.6 up to 30 s while offline | platform-fed `Api::set_online`, no probe | DIFFERENT (UNSURE; other agent) | none |
| X4 | LAN | `lib/lan.js` direct fetch `/api/lan/*` | `nz-lan` + settings (native `GET /api/flow`, `/api/lan/roster`) | NATIVE-ONLY/UNSURE | none |
| X5 | Shared playlist stream | `SharedPlaylist.svelte:60` `/api/shared/playlist/<token>/stream/<mid>` | none found | UNSURE | none |
| X6 | Native fns without mobile caller (route level) | — | `analysis_backfill_status, analysis_embedding, analysis_live, artist_on_deezer, audio_edges, genre_references*, reference_import, track_gain, lyrics_on, remove_from_playlist, prefetch_*, invite_*` (some live in other agents' wire.rs) | UNSURE | none |

## 9. Counts (rows above)

Total rows: 16 (P) + 14 (R) + 3 (C) + 4 (Q) + 16 (G) + 4 (A) + 3 (L/V) + 6 (X) = **66**.
Approximate status counts: SAME ≈ 19 · DIFFERENT ≈ 29 · MISSING ≈ 5 (P8, G5, A1, A2, A3) · NATIVE-ONLY ≈ 2-3 · UNSURE ≈ 11 (several rows carry mixed SAME/UNSURE).

## 10. Top divergences by risk

1. **P6 party heartbeat serializes as an idle publish** (`"track":null` present) → guests lose the track after ≤10 s of steady playback.
2. **P5 failed party publish is never resent** (web resends 0.5→5 s).
3. **R7 remote host POSTs state every poll cycle** (0.7–1.5 s) and has no gzip for big queues.
4. **Transport semantic change**: every web raw-fetch loop (clock, party poll, remote poll/state/queue/cmd) becomes `Api::get` with 12 s timeout + GET retries ×3; mutations get a 12 s timeout.
5. **Guest join/poll/chunk**: P11 re-peek + fatal join failure; P12 backoff/q format; P13 hard-coded `f=opus&sr=48000`, no FLAC fallback, Retry-After ignored.
6. P4 `next.start=0` and `xfade` computation; P2/P7 resume/recover differences; P8 no pagehide state.
7. R4 no seek/volume coalescing; R8 settings mirror 4 vs 34 keys; R12 `cut_all` order.
8. G4/G6 genre follow-up reads differ; G5/A1-A3 analysis verdict/live MISSING; A4 runner lacks plan/embed/embedding.
9. Q4 no ETag/304 on recap; V1/V2 cover fallback/watchdog and palette request differences.

## 11. Unattributed `/api/` routes (not in my area, not read in depth)

`/api/me` (net probe), `/api/version`, `/api/lan/*`, `/api/lan/roster`, `GET /api/flow`, `/api/shared/playlist/<token>/stream/<mid>`, `/api/cover/*`, `/api/stream/*`, `/api/podcast/*`, onboarding/admin/invite/access-groups/accounts-import/replace/automatch/import-playlist/services-export/upload/similar/enrich/credits/releases/history/moods routes — treated as other agents' or UNSURE; their native fns are in `desktop/crates/nz-api/src/endpoints/*.rs` (route list: `grep -n "fn " desktop/crates/nz-api/src/endpoints/*.rs`).
