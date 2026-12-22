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
General proof state: since lot z8 the party and remote-lend rows are recorded in contracts (`party/{start,heartbeat,join-leave,end}`, `remote/lend-cut`, compared with the web's own sequence); every other row: **no test records the web app's request sequence and compares it to native**. nz-core party/remote tests use in-process fakes; `nz-party` / `nz-remote` real-server tests (`webapp/test/party/server.py`, `webapp/test/remote/server.py`) are behavioural.

## 1. Listen party (web `lib/party/*`, `neezer/webui/party.py`; native `desktop/crates/nz-party`, `nz-core/src/party/mod.rs`)

| # | Action | Web entry + requests | Native | Status | Proven by |
|---|---|---|---|---|---|
| P1 | « Lancer une écoute » (host start) | `party/host.js:66 startParty` → `POST /api/party` `{}` (api.partyStart) | `nz-core/party/mod.rs:283 host` → `party_start(None)` (`nz-api endpoints/remote.rs:77`) POST `/party` `{}` | SAME (fixed lot z8: `nz-party host.rs` publishes the idle line once at start) | contract `party/start` (2 requests) + `wire_party` `the_phone_hosts_and_joins_the_party_as_the_web_does` |
| P2 | Resume hosting after launch | `hostbridge.js:79 maybeResumeHosting` (App.svelte:539, once/session, window 25 min): `GET /party/mine`; `host.js:80 resumeHosting` → `POST /party {resume:<saved id>}`; if returned id differs → `DELETE /party/<id>` | `mod.rs:323 resume`: only if `Host::should_ask`; `GET /party/mine`; **never** `POST /party {resume}` | SAME (2026-12-21, party/remote lot) `Host::resume`: `GET /party/mine`, `POST /party {resume}` when the server forgot it, `DELETE` of another id. Deliberate: natively asked only when this account hosted here (0 requests otherwise) | contract `party/resume` + `nz-party` `a_host_comes_back_moves_on_and_says_goodbye` (real server) |
| P3 | Host clock probe | `clock.js`: `GET /api/party/<id>/clock` burst 12 @40 ms, steady 2000 ms (hidden 5000), timeout 5 s, no retry; 404 → idle 4000; other error wait 2000 | `nz-party/clock.rs`: same burst/steady but via `Api::get(Lane::User)` (12 s timeout, retried ×3); any error → burst=0, sleep 8 s; offset used only after MIN_PROBES 4 | SAME (fixed lot z8: 5 s timeout, 404 waits 4 s, other errors 2 s). Deliberate: no hidden-page 5 s cadence, a phone hosts and listens with its screen off | `nz-party` unit tests |
| P4 | Host publish state (track change/seek/pause) | `host.js ~490 flush` → `POST /api/party/<id>/state` body `{track:{id,title,artist,album,duration,podcast,gain},playing,buf,t,p,xfade,next:{track,at,start,fade,gap},norm}` or `{track:null,playing:false}`; one in flight, dirty coalescing | `nz-party/host.rs publish_loop (~855-905)`; body `PartyPublish` (`nz-model/party.rs:183`) | SAME (2026-12-21, party/remote lot) the desktop host sends `next.start` from `AppState::next_lead_in_s()` too | `party::host::tests::the_next_plan_carries_the_trimmed_lead_in`, `nz-party` `a_trimmed_next_track_is_announced_from_where_its_voice_starts` |
| P5 | Publish failure recovery | `s.retry` resend after `publishRetryDelay(n)=min(5000,250·2^min(n,6))` (0.5,1,2,4,5 s) | on non-404 error: sleep 1 s, **no resend** (state believed set; `due` not re-flagged) | SAME (fixed lot z8: retry after `min(5000, 250<<clamp(n,1,6))` ms = 0.5, 1, 2, 4, 5 s like the web `publishRetryDelay`; a newer due publish replaces the retry; a failed heartbeat is not retried) | `nz-party` `a_refused_line_is_said_again_after_the_spas_delays` |
| P6 | Host heartbeat | every 10 s, only if ≥8 s since last send: `POST /state {hb:1}` | `PartyPublish{hb:true, ..Default}` after ≥10 s; serializes (confirmed by scratch cargo run) to `{"track":null,"playing":false,"buf":false,"t":0.0,"p":0.0,"xfade":0.0,"next":null,"norm":"","hb":true}`; server (`party.py:~455 party_publish`) heartbeat branch needs `"track" not in body` → **not recognised, becomes an idle publish** | SAME (was CRITICAL; fixed lot z8: `nz-model` `PartyPublish::wire()` sends `{"hb":1}` alone, `{"track":null,"playing":false}` when idle, else the 8 keys of `host.js#flush`) | contract `party/heartbeat` (native 1 request `["hb"]` 10.1 s after the mark) + `tests/test_party.py` `test_the_guests_keep_the_title_across_the_hosts_heartbeats` + `nz-model` `a_heartbeat_is_hb_alone_and_an_idle_line_two_keys` |
| P7 | 404 on publish (server forgot party) | `recover`: `POST /party {resume:id}`; same id → republish; different id → stop + adopt new party (lost=true) | `recover`: `party_start({resume:id})`; same id ok; different id → `party_end(new)` + shutdown + lost | SAME (2026-12-21, party/remote lot) another id is adopted, `lost` said; a network failure is not a lost party (web fixed too) | contract `party/recover` + `nz-party` `a_host_comes_back_moves_on_and_says_goodbye` |
| P8 | Page close | `pagehide` → `fetch POST /api/party/<id>/state keepalive {track,playing:false,t,p}` | none | SAME in effect (2026-12-21, party/remote lot) the desktop says `playing:false` at quit and at logout, the phone at logout. A swiped-away phone app keeps playing, so there is nothing to say; a system kill gives no callback, like a crashed tab | `nz-party` `a_host_comes_back_moves_on_and_says_goodbye` |
| P9 | « Terminer » (end host) | `host.js:97 endParty`: stop loops, clear saved, `DELETE /api/party/<id>` (errors ignored) | `mod.rs:557 end_host`: stop loops then `party_end` DELETE `/party/<id>` body `{}` | SAME (fixed lot z8) | contract `party/end` (1 request, DELETE) |
| P10 | Guest landing (peek) | `guest.js peekParty` `GET /api/party/<pid>` `no-store`; 404→null; no retry | `mod.rs:376 peek` → `guest::peek` GET `/party/<pid>`; saved to disk; `cached_peek` 0 requests | SAME for cold, native adds disk cache | fake COUNT (peek=1 cold/0 warm) |
| P11 | « Rejoindre » (join) | `joinParty`: **no re-peek**; `POST /party/<pid>/join {name}` (lid in sessionStorage `party.lid.<pid>`) in parallel with poll and clock; join failure ignored (listen seatless) | `mod.rs:402 join`: name trimmed ≤32; **peek again**, then `take_seat` POST `/party/<pid>/join {name}` serialised before `Guest::start`; failure → Phase::Failed, refuses to listen | SAME (2026-12-21, party/remote lot) a refused or lost join costs the seat, not the music; 404 is still « Cette party n'existe plus » | contract `party/join-leave` for the requests; the seatless branch by reading only |
| P12 | Guest poll | `GET /api/party/<pid>?l=<lid>&q=<spread.toFixed(1)>&st=<status>` (params only when known), 1000 ms (FAST 350 when buffering or handover<4 s), timeout 6 s, failure → next poll still 1 s, offline flag after 6 s; 404 → ended; `me===false` → re-join | `nz-party/guest.rs poll_loop`: `party_state(pid,lid,q:u32 rounded,Some(st))`, `st` always sent; failure backoff 1,2,4,8 s; 404 → Ended; `me==Some(false)` → rejoin (POST join) | SAME (fixed lot z8: `q` with 1 decimal as `toFixed(1)`, 6 s bound, a failure keeps the `POLL_MS` cadence). Not checked: the web's FAST 350 ms cadence | `wire_party`: query keys ⊆ {l,q,st}, measured ["l","st"] |
| P13 | Guest chunk fetch | `GET /party/<pid>/chunk/<id>/<k>?f=<opus|flac>&sr=<44100|48000>` timeout 20 s; 503 → Retry-After (min 1, default 2); 404 → null; other retry 3; opus decode failure → FLAC fallback persisted `party.fmt`; lookahead ~20 s | `guest.rs chunk_path`: hard-coded `?f=opus&sr=48000`; ≤2 in flight, lookahead 4 chunks; any error retry fixed 2 s ignoring Retry-After; no FLAC fallback; no sr=44100; `api.bytes(Lane::User)` 12 s+retry | SAME (2026-12-21, party/remote lot) `f`/`sr` asked for this device, `Retry-After` honoured (404 end, 503 default 2 s, other 3 s), 20 s, FLAC when Opus does not decode. Deliberate: that choice is not persisted, the decoder is bundled with the app | `nz-party` `a_missing_chunk_is_asked_again_when_the_page_would`, `the_wanted_chunks_are_the_playheads_and_the_next_tracks_head` |
| P14 | Guest clock | same as P3 on `/party/<pid>/clock` | same as P3 | SAME as P3 (fixed lot z8) | `nz-party` unit tests (as P3) |
| P15 | « Quitter » (leave) | `navigator.sendBeacon(/party/<pid>/leave, {lid})` on pagehide/leave if lid | `guest.rs leave` POST `/party/<pid>/leave {lid}` via `api.send` fire-and-forget | SAME (fixed lot z8: the web explicit « Quitter » is now a fetch keepalive JSON `{lid}` via `guest.js leaveNow()`; `pagehide` still sends a beacon) | contract `party/join-leave` |
| P16 | Party link | `lib/applink.js shortLink("party",id)` = origin+appRoot+`party/<id>` (pure) | `nz-party host.rs begin`: `server + (party.path or /party/<id>)` | SAME (2026-12-21, party/remote lot) origin + path prefix + `party/<id>` | `nz-party` `a_host_comes_back_moves_on_and_says_goodbye` (prefix `/music`) |

## 2. Remote control (web `lib/remote/*`, `components/RemoteSheet.svelte`; native `desktop/crates/nz-remote`, `nz-core/src/remote/*`)

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| R1 | Controller state poll | `controller.js`: `GET /api/remote/state?sv=<sv|"">` timeout 6 s; POLL 1000 / FAST 300 (within 3 s of a command) / HIDDEN 5000; failure backoff `min(8000,500·2^min(f,4))`; 401 → end(restored) | `nz-remote controller.rs read_once`: `api.get(Lane::User,"/remote/state?sv=")` 12 s + GET retry ×3; same cadence constants, `retry(f)=500·2^min(f,4)`; end on Unauthorized/RemoteEnded | SAME (fixed lot z8: controller state timeout 6 s) | `nz-remote` unit tests only |
| R2 | Queue read | `GET /api/remote/queue` timeout 10 s when `state.qv !== qv` | `GET /remote/queue` when `held_qv != read.qv` | SAME (fixed lot z8: queue timeout 10 s) | `nz-remote` unit tests only |
| R3 | Command (play/pause/next/prev/jump/...) | `POST /api/remote/cmd {op,args}` timeout 6 s immediate; after OK `schedulePoll(300)`; failure toast + pollNow; never queued across outage | `flush`: each command POST `/remote/cmd` via `api.send` 12 s; follow-up 300 ms read UNSURE | SAME (fixed lot z8: command timeout 6 s) | `nz-remote` unit tests only |
| R4 | Seek/volume drag | coalesced 150 ms | **no coalescing** | SAME (2026-12-21, party/remote lot) one command per 150 ms, the last value always leaves | `nz-remote` controller tests |
| R5 | « Quitter la télécommande » | `POST /api/remote/leave {}` | `Remote::leave`: stop loop, `POST /remote/leave {}`, `restore()` | SAME — cause: contract not recorded | fake |
| R6 | Host poll (lent device) | `host.js`: `GET /api/remote/host/<dev>/poll?since=<n>&chan=<chan>` timeout 6 s; FAST 700 when controllers else SLOW 1500; failure backoff `min(15000,1000·2^min(f,4))`; 401 stop | `nz-remote host.rs`: same path/cadence via `api.get` (12 s+retry) | SAME (fixed lot z8: host poll timeout 6 s, publish timeout 8 s) | `nz-remote` unit tests only |
| R7 | Host publish state | `POST /api/remote/host/<dev> {chan,qv,sv,ack,state{index,playing,p,duration,volume,muted,shuffle,repeat,status,track,context,fault},[queue],[settings]}` only on change (80 ms debounce), seek jump >1.5 s, status 150 ms, fault, settings 150, after commands 60 ms, ack, heartbeat 15 s; response `need_queue/need_settings`; gzip ≥16 KiB | `host.rs publish_state (~792)` sets `publish_due` on **every** 120 ms tick and `poll_loop` publishes every iteration ⇒ **POST every 0.7–1.5 s**; no gzip; `context` always omitted; null fields dropped | DIFFERENT: no gzip of a body ≥ 16 KiB (a 4 000-title queue is ~1 MB raw); it needs a compressed send in `nz-api`. (2026-12-21, party/remote lot) `context` is published | contract `remote/lend-cut` + `nz-remote` `only_a_change_or_a_seek_is_news` |
| R8 | Settings mirror | `settings.js` MIRRORED 34 keys (viz.*, fx.*, fade.*, player.quality, podcast.speeds, cache.*, offline.*) | `nz-core/remote/settings.rs` MIRRORED 4 keys | SAME for every key that exists natively (2026-12-21, party/remote lot) 26 of 34; `viz.world/quality/showStyle/fullBleed/flash` and `screen.*` have no native setting, and are ignored | `remote::tests::every_shared_setting_is_published_and_can_be_changed_from_afar` |
| R9 | « Prêter » (create link) | `RemoteSheet.svelte:95-185` `POST /api/remote/links {level,device,device_name,label,ttl(default 86400)}` then `startHosting()` | `Remote::create_link` POST `/remote/links` same body | SAME (fixed lot z8) | contract `remote/lend-cut` |
| R10 | List links | `GET /api/remote/links?device=` (every login via `hoststate.js:19 initRemoteHost`, App.svelte:501) | `Remote::links`; startup only when `remote.hosted` flag set | SAME for the request (fixed lot z8). By design native lists links at startup only when it hosted before | contract `remote/lend-cut` |
| R11 | Revoke link | `DELETE /api/remote/links/<id>` (404 = done) | `revoke_link` | SAME (2026-12-21, party/remote lot) 404 on a cut link = done | by reading (`remote/wire.rs#revoke`) |
| R12 | « Tout couper » | `api.remoteRevokeDevice(dev)` first, then stop loops (finally) | `cut_all` stops loops FIRST then DELETE | SAME (fixed lot z8: the web `cutAll` now stops the loops first, then DELETE, as native) | contract `remote/lend-cut` |
| R13 | Claim token | `RemoteClaim.svelte:31 remoteClaim(token)` → `POST /api/remote/claim` then rememberRemote + reloadHome | `Remote::claim` token-shape check, `POST /remote/claim`, `core.restore()` | SAME (extra local shape check) — cause: contract not recorded | none |
| R14 | Command ops table | `commands.js`: play,pause,toggle,next,prev,seek,jump,volume,mute,shuffle,repeat,remove,move,clear,add,play_next,play_queue,shuffle_play,set; MAX_ADD 2000, MAX_QUEUE 5000, `slimTrack` | native ops from `nz-remote` | SAME (2026-12-21, party/remote lot) ops compared one by one; a row is resolved by its key, the ack leaves with the state it made | `remote::tests::a_command_names_its_row_by_key` + `nz-remote` tests |

## 3. Car mode

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| C1 | « Favoris » in car overlay | `lib/car.js`: `api.myFavorites()` GET `/api/me/favorites` (cacheable) then `player.playQueue(tracks,0,{kind:"favorites"})` | `nz-ffi/src/car.rs car_play("favorites")` → `PlayerCommand::PlayEntity{favorites}` resolved in `nz-core/player/flow.rs:121` via `api.my_favorites()` | SAME request (cache differs) | none |
| C2 | Car catalogue / favourite toggle | local pins, `__nsCarFav` | `car_catalogue` = `library_playlists()` + `favorite_ids()`; `car_toggle_favorite` | SAME (2026-12-21, party/remote lot) catalogue = `GET /me/playlists` + `/me/favorite-ids`, one favourite toggle, as `lib/car.js` | `nz-ffi` car request-log tests |
| C3 | Android Auto browse tree | none | `nz-core/src/auto/mod.rs`: GET /me/favorites, /me/playlists, /playlist/<id>, /history?limit=30 on `Lane::Prefetch` (tap on unseen node `Lane::User`), 15 min disk copy, ≤100 children | NATIVE-ONLY | none |

## 4. Récap

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| Q1 | Years list | `lib/recapyears.js`: `GET /api/recap/years` once, TTL 10 min, no request when known offline, shared in-flight; Home.svelte:182 | `nz-core/discovery/mod.rs:838 recap_years` TTL `RECAP_YEARS_TTL_SECS` in memory | SAME (no ETag/304 natively) | unit fake `the_recap_years_are_asked_once_per_ten_minutes`; `tests/live.rs` shape only |
| Q2 | Open a year | `routes/Recap.svelte`: years then `GET /api/recap/<year>`; chips concurrent; bare `/recap` → years then redirect to latest; malformed year never sent | `discovery/mod.rs ~880 recap(year)`: year range 1000..9999, years + year `tokio::join!` | SAME: `RecapModel` asks the years, then opens the latest | `tests/live.rs` |
| Q3 | Home card | `RecapHomeCard.svelte`: 0 requests (reads years answer) | discovery home | SAME: the home card reads the shared ten-minute years memo | `the_recap_years_are_asked_once_per_ten_minutes` |
| Q4 | Revalidation | server ETag → browser 304 | none | SAME: `nz-api` revalidates every JSON GET (`validators.rs`, `If-None-Match` → 304) | `nz-api` validators tests |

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
| V1 | Cover load | `Cover.svelte`: art URL (CDN or `/api/cover/<id>`), hi-res progressive, 5 s stall watchdog → `/api/cover/<fallbackId>`, 2 cache-busted retries, coverqueue admission | `core/covers.rs cover_path`: one fetch (`api.bytes(Lane::User)` for origin or cookieless `*.dzcdn.net`), 300 MB LRU disk, no proxy fallback/watchdog/progressive | SAME in effect (2026-12-21, party/remote lot) a CDN sleeve that fails or stalls 5 s falls back to `/api/cover/<title>` (track rows; an album card has no such copy natively). Retries are `nz-api`'s; admission is `COVERS_IN_FLIGHT` (transport lot). Deliberate: no progressive low-res | `core::covers::tests::a_sleeve_the_provider_does_not_give_comes_from_the_server` |
| V2 | Cover colour | `color.js`: extra 96 px request (`loResCover(url,96)`); `GlobalBackdrop.svelte:150-160` | `viz/palette.rs` from already-fetched pixels, 0 requests | SAME colours, fewer requests: `CoverColor.kt` ports `sampleOfImage`/`levelFactor` on the sleeve already on disk (0 requests, the web fetches a 96 px one) | `CoverColorTest` |

## 8. Leftover routes

| # | Action | Web | Native | Status | Proven by |
|---|---|---|---|---|---|
| X1 | Explorer discover | `ExplorerStyles.svelte:142-146` `POST /api/explorer/discover` + GET poll | `nz-ffi/src/discovery.rs:847/882` | SAME: 2 s poll, 60 polls, then a way out | `ExplorerPollTest` |
| X2 | Version check | `lib/appversion.js:252` `GET /api/version` | `nz-api auth.rs:98` | MISSING: the web says « Une nouvelle version … est disponible » at startup; the phone only checks on « Vérifier les mises à jour ». Needs a version comparison in the core and a notice in the app shell | none |
| X3 | Connectivity probe | `lib/net.js:39` `GET /api/me` every 2 s ×1.6 up to 30 s while offline | platform-fed `Api::set_online`, no probe | SAME in effect (2026-12-21, party/remote lot) `core/reach.rs`: an unreachable server is asked again (`GET /me`, at most every 2 s) when a screen wants something. Deliberate: no timer, nothing wakes a phone in a pocket | `core::reach::tests::a_server_that_came_back_is_noticed_by_the_next_screen` |
| X4 | LAN | `lib/lan.js` direct fetch `/api/lan/*` | `nz-lan` + settings (native `GET /api/flow`, `/api/lan/roster`) | NATIVE-ONLY for the peer exchange; the settings screen uses the same `/api/lan/*` routes | `nz-lan` tests |
| X5 | Shared playlist stream | `SharedPlaylist.svelte:60` `/api/shared/playlist/<token>/stream/<mid>` | none found | SAME: `Api::shared_stream` on `/api/shared/playlist/<token>/stream/<mid>` | `playlist/wire.rs` path test |
| X6 | Native fns without mobile caller (route level) | — | `analysis_backfill_status, analysis_embedding, analysis_live, artist_on_deezer, audio_edges, genre_references*, reference_import, track_gain, lyrics_on, remove_from_playlist, prefetch_*, invite_*` (some live in other agents' wire.rs) | No gap: none is a web action missing on the phone from this zone. `analysis_embedding`, `analysis_live`, `genre_references`, `reference_import`, `remove_from_playlist` have no native caller by that name; the genre/analysis lot owns the first four | by grep |

## 9. Counts (rows above)

Total rows: 16 (P) + 14 (R) + 3 (C) + 4 (Q) + 16 (G) + 4 (A) + 3 (L/V) + 6 (X) = **66**.
Counted from the Status column (leading verdict; before the party/remote lot of 2026-12-21 in brackets): SAME **48** [34] · DIFFERENT **7** [15] (R7, G1, G4, G6, G13, G16, A4) · MISSING **5** [5] (G5, A1, A2, A3, X2) · NATIVE-ONLY **3** [3] (C3, L1, X4) · UNSURE **3** [9] (G10, G11, G15). Total 66. P, R, C, Q, L/V and X hold two open rows: R7 (gzip) and X2 (update notice).

## 10. Top divergences by risk

1. ~~P6 party heartbeat serializes as an idle publish~~ **FIXED lot z8** (`PartyPublish::wire()`; contract `party/heartbeat`).
2. ~~P5 failed party publish is never resent~~ **FIXED lot z8** (`a_refused_line_is_said_again_after_the_spas_delays`).
3. ~~R7 remote host POSTs state every poll cycle~~ **FIXED lot z8** for the request volume (contract `remote/lend-cut`: 1 publish in 6.0 s, was 5 in 6.1 s); `context` fixed since. **Open: gzip** for big queues.
4. **Transport semantic change**: every web raw-fetch loop becomes `Api::get` with 12 s timeout + GET retries ×3; mutations get a 12 s timeout. The party/remote loops (clock, party poll, controller state/queue/cmd, host poll/publish) now carry the web's own timeouts (lot z8: 5-6 s, queue 10 s, publish 8 s); other loops still differ.
5. ~~Guest join/poll/chunk: P11, P12, P13~~ **FIXED** (lot z8, then the party/remote lot).
6. ~~P4 desktop `next.start`, P2/P7 resume and recover, P8 farewell~~ **FIXED party/remote lot** (contracts `party/resume`, `party/recover`).
7. ~~R4 coalescing, R8 settings mirror~~ **FIXED party/remote lot** (150 ms; 26 keys); R12 fixed lot z8.
8. G4/G6 genre follow-up reads differ; G5/A1-A3 analysis verdict/live MISSING; A4 runner lacks plan/embed/embedding.
9. **Open: X2**, the phone never says by itself that a newer version exists. ~~Q4, V1, X3~~ closed (see the rows).

## 11. Unattributed `/api/` routes (not in my area, not read in depth)

`/api/me` (net probe), `/api/version`, `/api/lan/*`, `/api/lan/roster`, `GET /api/flow`, `/api/shared/playlist/<token>/stream/<mid>`, `/api/cover/*`, `/api/stream/*`, `/api/podcast/*`, onboarding/admin/invite/access-groups/accounts-import/replace/automatch/import-playlist/services-export/upload/similar/enrich/credits/releases/history/moods routes — treated as other agents' or UNSURE; their native fns are in `desktop/crates/nz-api/src/endpoints/*.rs` (route list: `grep -n "fn " desktop/crates/nz-api/src/endpoints/*.rs`).
