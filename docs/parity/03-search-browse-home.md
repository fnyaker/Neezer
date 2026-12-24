# Parity inventory 03 — home, search, album/artist, browse, radios, discovery, releases

Scope: web `webapp/src` vs native `mobile/rust/crates/nz-core` (+ `desktop/crates/nz-api`) and the Kotlin
models that sequence the calls (`mobile/android/feature/*`). READ-ONLY inventory; nothing was edited.
Line numbers are from the checkout of 2026-12-21.

Legend — **Status**: SAME / DIFFERENT / MISSING / NATIVE-ONLY / UNSURE.
**Proven by**: "none" = no real-server test. "fake: …" = a unit test in `src/*/testing.rs` against a hand-written
fake server (it proves the author's belief, not the server). Real-server tests that exist under
`mobile/rust/crates/nz-core/tests/`: `real_archive`, `real_dislikes`, `real_episode_transcript`, `real_genres`
(genre STUDIO, not browse), `real_head`, `real_nowplaying`, `real_playlists`, `real_podcasts`, `real_replace`;
`live.rs` (`#[ignore]`, needs `NZ_LIVE_URL`) only checks that each read DECODES (no count, no sequence).
`common/mod.rs::assert_wire` (compares the native request sequence to `webapp/test/wire/contracts/<c>.json`)
is now called by `wire_search.rs` (lot z5), and `webapp/test/wire/` exists (`contracts/search/*.json`, `actions/search.mjs`).
=> Outside the rows with a lot z5 Status line, nothing proves the request SEQUENCE against a real server. Only `live.rs` (shape) and
fake-server counts exist.

---------------------------------------------------------------------------------------------------
## 0. Cross-cutting HTTP-client differences (apply to every row below)

| # | Web (`webapp/src/lib/api.js`, `apicache.js`) | Native (`desktop/crates/nz-api/src/client.rs`, `error.rs`) | Status |
|---|---|---|---|
| G1 GET retry count | `req()` retries a failed GET while `attempt < 3` (api.js:198-201, :243) => **up to 4 requests** (1 + 3 retries), backoff `min(400·2^a,6000)+rand(0..250)` (api.js:16-17) | `MAX_GET_ATTEMPTS = 3` (error.rs:255) => **3 requests** total; same backoff formula (error.rs:259) | **SAME** — `MAX_GET_ATTEMPTS = 4`, same backoff, on a network failure or 502-504, never after a deadline. With a copy on the device a dead link is asked ONCE and the copy served (both). Background GET: a native Prefetch/Bulk repeats once, after the server's own `Retry-After` (kept: a download would otherwise fail on « busy »; the web's warmer comes back by itself). Proven by: `nz-api/tests/deadlines.rs` |
| G2 Deadline / timeout | GET deadline 30 s (`GET_DEADLINE_MS` api.js:50); for cacheable paths after 8 s (`GET_PATIENCE_MS`) the cached copy is served and the request finishes in background (api.js:166-181); `SLOW_GET` 120 s for `/youtube/*` (api.js:57,666); **a timeout is NOT retried** (api.js:198 `!timedOut`) | `ANSWER_TIMEOUT` = 12 s for every route (client.rs:~190, :1642 `.timeout(ANSWER_TIMEOUT)`); a timeout becomes `ApiError::Offline` (client.rs:2066 `is_timeout`) and **is retried** (`is_transient`, client.rs:2160) => up to 3×12 s + backoff before the failure shows; no patience-then-cache; no longer deadline for YouTube | **SAME, with two final native choices better on a phone.** GET 30 s, 120 s on the same `SLOW_GET` routes (a test reads them out of `api.js`), copy after 8 s while the request finishes; none for a mutation. (a) Connect 10 s in all, once (was 4 s x 4 tries: 18.8 s on a dead link, and no room for DNS + TCP + TLS at a 1.3 s round trip); the web waits its 30 s. (b) A mutation on a dead link ends in 30 s through `TCP_USER_TIMEOUT`, while a server at work is waited for (measured under `iptables DROP`: 30.7 s on an open connection, 10.0 s on a new one, 45 s of live work answered). The web cannot see the socket, so its switches (heart, « je n'aime pas », follow) take `timeout: 30 s`. Proven by: `nz-api/tests/deadlines.rs`, `audit-api.test.mjs` |
| G3 Request headers | every request (GET too) carries `Content-Type: application/json` (api.js:150); `credentials: include`; no `Accept` | `Accept: application/json` (or bytes) on every request; `Content-Type` only when there is a body (client.rs:1643-1660); `X-NS-Background: 1` only for Prefetch/Bulk lanes (client.rs:1645). **No request in this area is background on either side** (web has no `X-NS-Background` in these screens; native uses `Lane::User` everywhere in home/search/entity/discovery) | SAME on the wire that matters (server ignores both) |
| G4 Response cache | `apicache.js` CACHE_PREFIXES: `/me/playlists,/me/favorites,/me/favorite-ids,/me/local,/playlist/,/album/,/artist/,/moods,/lyrics/,/credits/person`, `/track/<id>/credits`. `/releases`, `/me/artists`, `/recommend`, `/search`, `/flow/styles`, `/explorer/*` are **never** cached by the web. Known-offline => cache served instantly; cached copy erased on 401/403/404 (api.js:104,232) | `cache_trait.rs:42` same 10 prefixes (`api.get`). BUT the entity pages read via `Api::bytes()` (entity/wire.rs:38) which bypasses that cache; `nz-core` keeps its own raw JSON copy per page (entity/store.rs). Home/search/discovery keep JSON **snapshots** of answers the web never keeps (`/releases`, `/me/artists`, `/recommend`, `/search`, `/flow/styles`, `/explorer/styles`). Extra persistence, no extra requests | **DIFFERENT, final** (2026-12-22, lot offline 2) — a phone's app is killed and relaunched, often with no link: the kept page paints at once (rule 3), and the SAME requests still go out behind it. Kept per account; copying the web would only show an empty screen where there is one today |
| G5 Failure semantics | `X-NS-Error` => final, no retry (api.js:215-235); 502/503/504 retried (3x) unless background; 401 => logout (remote-ended special case) | same classification (`classify`, client.rs:1808; `is_transient` 502..504) | SAME |
| G6 Background GET | background GET never retried (api.js:198) | Prefetch/Bulk GET: 2 attempts, second only after `Retry-After` (client.rs:1568). Unused in this area | n/a |

Proven by (all G rows): `nz-api` unit tests only (fake); no real-server test of retry/timeout parity.

---------------------------------------------------------------------------------------------------
## 1. HOME (`routes/Home.svelte` ↔ `nz-core/src/home` + `HomeModel.kt`)

### H1 Open the home (« Nouveautés », « Tes artistes », « Pour toi », « Mixes d'ambiance »)
1. Web entry: `Home.svelte:178 loadAll()` from `onMount` (Home.svelte:221).
2. Web requests (all GET, no body, no special header, concurrent, same tick):
   `GET /api/recap/years` (via `loadRecapYears`, see H3) · `GET /api/releases` (swr; **not cached**) ·
   `GET /api/me/artists` (swr; not cached) · `GET /api/moods` (cached by apicache, offline-served) ·
   `loadDiscovery()` → `GET /api/discover/prefs` (see H2) **then** `GET /api/recommend?d=<level.toFixed(2)>`.
   Children mount first (Svelte): `StylePicker` → `GET /api/flow/styles` fires BEFORE the parent's (see H4).
   No paging. Retry/backoff = G1/G2. Home never calls `POST /releases/seen`.
   Per-section failure flags; « Réessayer » (`LoadFailed`) re-runs `loadAll` (Home.svelte:178).
3. Native: `Core::home` (home/mod.rs:451) → `tokio::join!` of `fetch_releases` (`api.releases()`), `fetch_artists`
   (`api.my_artists()`), `fetch_moods` (`api.moods()`), `fetch_recap` (`api.recap_years()`),
   `fetch_prefs_then_reco` (`/discover/prefs` then `/recommend?d=%.2f`) — all `Lane::User`, tag `home`.
   Kotlin: `HomeModel.load()` (HomeModel.kt:125) → `screenFlow` (cached snapshot then **always** fresh).
   `home.rs` keeps a snapshot `home-<hash>.json` and paints it first.
4. Status: **SAME** for the four section requests (routes, query `d=%.2f` == `toFixed(2)`, no body). Order inside the tick
   differs (web: recap,releases,artists,moods,prefs; native: releases,artists,moods,recap,prefs) — concurrent on both, wire
   order not guaranteed on either. Per-section failure model SAME (native: `failures` count, `all_failed`). Retry differs per G1/G2.
5. Proven by: fake `home/mod.rs::a_cold_home_asks_the_spas_seven_requests…` (COUNT, fake server); `live.rs` "home" (decode only). No real-server sequence test.
- Status (2026-12-21, lot z5): **SAME** — 7 reads without `If-None-Match` on a cold device (discover/prefs, flow/styles, me/artists, moods, recap/years, `recommend?d=0.35`, releases), the style chips now asked beside the sections even when the home fails. Proven by: contract `search/home-cold` (`unordered`, cold HTTP cache), `wire_search.rs::a_cold_home_sends_what_the_web_sends`; JVM `theStyleChipsAreAskedEvenWhenTheHomeFails`. Residual: the order between lanes is not proven.

### H2 `GET /discover/prefs` (level + energy adoption)
1. Web: `lib/discovery.js:44 loadDiscovery()` — guarded by module flag `loaded`: **once per page load** (reset only if it failed). Also called by `FlowPicker.svelte`, `DiscoverySlider.svelte`.
2. Web: `GET /api/discover/prefs` once per session; result adopted (`adoptPrefs`, flow.js:165) and copied to localStorage.
3. Native: `home/mod.rs:1071 fetch_prefs_then_reco` runs on **every** `Core::home()` call (every home open and every « Réessayer »).
4. Status: **DIFFERENT** — extra `GET /discover/prefs` on each home open after the first (web: 0). Failure of prefs does not stop `/recommend` on either side (SAME).
5. Proven by: fake only (`the_prefs_failing_still_asks_pour_toi…`).
- Status (2026-12-21, lot z5): **SAME** (H2 + H3 + H4) — a home shown again sends 4 reads, all with `If-None-Match` (me/artists, moods, recommend, releases); prefs, `flow/styles` and `recap/years` are read once per session; no skeleton on a revisit (`HomeModel.revisit()`). Proven by: contract `search/home-reopen` (`unordered`), `wire_search.rs::a_home_shown_again_sends_what_the_web_sends`; lib `a_second_home_asks_the_prefs_and_the_years_once_per_session`; JVM `aHomeShownAgainReadsItsSectionsWithoutASkeleton`. Residual: session memos are statics keyed by data_dir|owner.

### H3 `GET /recap/years` (seasonal « Ton année » card)
1. Web: `lib/recapyears.js:31 loadRecapYears()` — kept **10 min** (`TTL`), in-flight shared, skipped entirely when `online` is false; shared with the Récap screen.
2. Web: `GET /api/recap/years`, ≤ once per 10 min per session.
3. Native: home calls `wire::fetch_recap_years` directly (home/mod.rs:1054, home/wire.rs:81) — **bypasses** the 10-min memo that exists in `discovery/mod.rs:838 recap_years()` (`RECAP_YEARS_TTL_SECS`). Not skipped when offline-known (the core errors `Offline`).
4. Status: **DIFFERENT** — a `GET /recap/years` on every home open (web: at most one per 10 min). Home card pick rule (`advertised_year`) SAME as `recap.js:296`.
5. Proven by: none (fake counts "seven" requests, which encodes the divergence).

### H4 Style chips under the hero (`StylePicker`)
1. Web: `StylePicker.svelte:80 onMount → loadStyleRows()` (module memo, once per session; failure forgotten).
2. Web: `GET /api/flow/styles` — fired by the child, i.e. **before** the other home requests, even if the rest fails.
3. Native: `HomeModel.loadStyles()` (HomeModel.kt:461) after `Ready` only; guarded by `stylesJob`/`styles.isNotEmpty()`; `Core::flow_styles` (home/mod.rs:541) has no once-per-session memo of its own, so a new `HomeModel` instance asks again.
4. Status: **DIFFERENT** — position in the sequence (after the other six vs first), not asked when the home failed entirely, once-per-session guarantee depends on the Kotlin ViewModel lifetime (UNSURE). Route/params SAME.
5. Proven by: fake `the_styles_are_asked_once…` (COUNT); none real.

### H5 « Autres suggestions » (refresh « Pour toi »)
1. Web: `Home.svelte:98 refreshReco` → `loadReco(level, String(Date.now()%1e9))` (:86).
2. Web: `GET /api/recommend?d=<lvl.toFixed(2)>&seed=<ms mod 1e9>` (api.js:419). Button disabled while in flight; on failure toast with cause.
3. Native: `Core::more_suggestions` (home/mod.rs:721) → `api.recommend(level, Some(seed))` → `GET /recommend?d=0.35&seed=<nanos mod 1e9>` (nz-api discovery.rs:47); `HomeModel.refreshReco` (HomeModel.kt:370).
4. Status: **SAME** (seed is a different number but the same kind: opaque digit string, server uses it only to shuffle).
5. Proven by: fake `another_suggestion_is_one_request…`; `live.rs` "more suggestions" (decode).

### H6 Move the discovery level (slider / ladder stop)
1. Web: `DiscoverySlider.svelte:33`, `FlowPicker.svelte:72,133` → `discovery.js:72 setDiscovery` → 450 ms settle (`SETTLE_MS`) → `settle()` (:84).
2. Web: after 450 ms of rest: `PUT /api/discover/prefs {level}` (fire-and-forget) AND every listener fires: Home → `loadReco(lv)` = `GET /api/recommend?d=<lv>` (no seed); AND if a Flow is playing → `retune()` → a Flow pick (`POST /flow/next`, n=2, replaceUpcoming).
3. Native: `HomeModel.chooseDiscovery` (HomeModel.kt:261) → `Core::save_discovery_level` (home/mod.rs:574) → `PUT /discover/prefs {level}` **immediately per stop** (the UI is a ladder of 6 stops, no debounce needed) then `reaimIfLive()` → `pressFlow(REAIM)` = `POST /flow/next` n=1.
4. Status: **DIFFERENT** — (a) native never refetches `/recommend?d=` after the level changes (web does; « Pour toi » stays at the old level until the next home open); (b) retune pick n=1 vs n=2 (see H11); (c) PUT body SAME (`{level}`), method SAME.
5. Proven by: fake `the_discovery_level_is_one_round_trip_and_reads_back`; none real.
- Status (2026-12-21, lot z5): **SAME** — `GET /api/recommend?d=0.63` (no seed) then `PUT /api/discover/prefs {level}`; the chips send the web's mid-band levels; ties round up like `toFixed(2)` (`nz-api::to_fixed_2`; Rust `{:.2}` gave 0.62). Proven by: contract `search/discovery-level` (`unordered`), `wire_search.rs::a_discovery_level_sends_what_the_web_sends`; nz-api `a_tie_rounds_up_like_the_web`; JVM `aLevelChosenReadsPourToiAgainAtIt`, `theTuneStopsSaveTheWebsLevels`. Residual: the web's retune `POST /flow/next` while a Flow plays is not contracted.

### H7 Pick the energy notch (« Libre … Intense »)
1. Web: `EnergyPicker.svelte:21` → `flow.js:157 setStartEnergy` (localStorage + fire-and-forget PUT).
2. Web: `PUT /api/discover/prefs {energy}` (api.js:416); failure swallowed.
3. Native: `HomeModel.chooseNotch` (HomeModel.kt:234) → `Core::save_energy` (home/mod.rs:591) → `PUT /discover/prefs {energy}` (nz-api discovery.rs:41); failure rolls the chip back + toast.
4. Status: **SAME** (request). UI error handling differs (native surfaces it; web swallows) — not a wire difference.
5. Proven by: fake `the_notch_reaches_the_server_in_one_request…` (checks last body); none real.

### H8 Style chip tap / « Tout » (Flow aim)
Web: `StylePicker.svelte` `setStartStyles` — localStorage only, **0 requests**. Native: `HomeModel.pickStyle/clearStyles` → `Core::save_styles` — device only, 0 requests (cap `STYLES_MAX=6` both). Status **SAME**. Proven by: fake `home/prefs.rs` unit tests.

### H9 « Lancer le Flow » (hero, TopBar, FlowControls)
1. Web: `HomeHero.svelte:34`, `TopBar.svelte:73`, `FlowControls.svelte:101` → `flow.js:261 startFlow()`.
2. Web: ONE `POST /api/flow/next` body `{sid, d: Number(level.toFixed(2)), energy, styles, heard:[], more:[], less:[], exclude:[], n: 3}` (flow.js:237 body + :261). Plays tracks[0..1] (`playQueue(tracks.slice(0,2))`, context `{kind:"flow", id:sid}`), keeps tracks[2] as the **reserve** (held off the queue). Empty answer → toast « Rien à proposer… ».
3. Native: `Core::start_flow` (home/mod.rs:653) / `player::start_flow` (player/mod.rs:2766) → `flow_start_body` (home/mod.rs:877) → `flow_body` (:929): `{sid, d, energy, styles, heard:[], more:[], less:[], exclude:[], n: 2}`; one request; queue = the two titles; **no reserve**.
4. Status: **DIFFERENT** — `n` = 2 (native) vs 3 (web); the third title (reserve used for an instant « suivant » and as fallback when the next pick fails) does not exist natively. Other body keys SAME (`sid` serialised null when empty natively, always a 16-hex string at a start on both).
5. Proven by: fake `the_flow_start_carries_the_notch_the_level_and_the_styles` (inspects body of a fake); `live.rs::a_flow_against_a_real_server_keeps_playing` (plays, counts nothing).
- Status (2026-12-21, lot z5): **SAME for the request** — `POST /api/flow/next` body keys `[d,energy,exclude,heard,less,more,n,sid,styles]`, `n=3` (2 queued, the third kept as reserve; More/Reaim ask 2, Less asks 1 and clears the reserve). Proven by: contract `search/flow-start`, `wire_search.rs::the_flow_start_sends_what_the_web_sends`. Status (2026-12-21, lot 3): the player now queues the home's reserve too (`Player::take_flow_reserve` falls back to `Core::take_flow_reserve`), and its own start keeps 2 queued + the third as reserve (`flow::FLOW_QUEUED = 2`). Proven by: in-crate `rules::a_flow_the_home_started_queues_the_homes_reserve`, `rules::a_flow_start_keeps_its_third_title_as_the_reserve`. The refill: H10.

### H10 The Flow keeps going (next title chosen while the playing one is the last)
1. Web: `flow.js:369 tick()` (called by `Player.svelte` ~4×/s while `context.kind==="flow"`, Player.svelte:~3925): as soon as the playing title is the LAST of the queue, one pick (`pickNext`, flow.js:285): `POST /api/flow/next` with `n: 2` (PICK_N), `exclude` = last 400 queue refs, `heard` (≤40 `{id,s}`), `more`/`less` (≤20), `sid`, session `energy`, `d`. One attempt per playing title (+ one more « late » attempt when ≤ 20 s remain). The 2nd answer title becomes the reserve. In background (Android WebView) `prefetchAhead(10)` asks `n = 10 - have`.
2. Web retry: none beyond the late attempt; a failed pick queues the reserve.
3. Native: nz-player emits `NeedMore` when `index+1 == len` once per row (`desktop/crates/nz-player/src/state.rs:1148 should_ask_more`); `player/mod.rs:2565 flow_refill_body(ctx.id, exclude, FLOW_REFILL_N=1)` → `POST /flow/next` `{… "n": 1}`; session (heard/more/less) from `home/prefs.rs` `Session` (caps 40/20 SAME).
4. Status: **DIFFERENT** — n=1 vs 2 (no reserve ⇒ a slow pick = gap), no "late" second attempt, no `prefetchAhead` batch for background, `exclude` built from the queue snapshot (same 400 cap). Body keys SAME. Retry-after-failure behaviour UNSURE (native: `publish_fault`, no reserve fallback).
5. Proven by: `live.rs::a_flow_against_a_real_server_keeps_playing` (plays only); fake `player/flow.rs`; none counts/sequences.
- Status (2026-12-23): **SAME for what is heard** — a refill asks 2, the second is the reserve: queued when a pick fails, played at once when « Suivant » goes faster than the pick (which lands behind it); one more try 20 s before the end. `prefetchAhead` is final, not ported: the web batches 10 titles because its page freezes in the background, the native service goes on choosing one at a time with what was just heard. Proven by: `player/tests/parity.rs` `a_next_faster_than_the_flows_pick_plays_the_reserve`, `a_flow_whose_pick_failed_tries_once_more_before_the_end`.

### H11 Flow controls: « Plus comme ça », « Moins comme ça », énergie ± , re-aim
1. Web: `FlowControls.svelte:151-175` → `flow.js:406 moreLikeThis` (→ `feedbackChanged` → `pickNext({replace})`, **n=2**), `:416 lessLikeThis` (`ask(1)` then replaceUpcoming + `player.next()`), `:442 nudgeEnergy` (session energy only; `feedbackChanged`; **no PUT**).
2. Web: `POST /api/flow/next` with the updated `more`/`less`/`energy` (session copies, `slice(-20)`).
3. Native: `Core::flow_feedback(kind)` (home/mod.rs:673) → always `n: 1`; `nudge_energy` (home/mod.rs:616) writes the **device/account notch** (`store_energy`) rather than a session-only energy.
4. Status: **DIFFERENT** — More/Reaim ask 1 title (web 2); web's session energy and the persisted start notch are two values (a `nudge` never changes the start notch), native collapses them (a nudge changes the stored notch used by the next « Lancer le Flow »; no PUT though). Less: both ask 1 and skip.
5. Proven by: fake `the_flow_feedback_records_the_press_and_asks_one_title`; none real.
- Status (2026-12-23): **SAME** — the Flow that plays owns its aim (`home/prefs.rs#Aim`, `flowSession`'s `energy` and `styles`): a nudge moves it and neither the hero's notch nor the account's; a Flow started from one style keeps it at every refill; every press drops the reserve chosen before it. Proven by: `real_flow.rs::a_nudge_steers_this_flow_and_leaves_the_accounts_notch`, `home::a_flow_keeps_its_own_aim_to_its_last_title`, `a_press_drops_the_reserve_chosen_before_it`; JVM `aNudgeFromThePlayerNamesTheNotchAndTheHomeCardFollows`. From « Libre » the first step leaves from the playing title's measured energy, and a press drops the player's own copy of the reserve: `player/tests/parity.rs` `from_libre_the_first_step_leaves_from_the_title_playing`, `a_press_drops_the_reserve_the_player_holds`.

### H11b « Lancer en Flow » (playlist, sa carte, Favoris)
`POST /api/flow/next` as H9 plus `from: <playlist id>|"favorites"`, at the start and at every refill, on both sides. Web `flow.js#flowFrom`; native `PlayEntity{kind:"flow-from"}` (player/flow.rs). Status **SAME**. Proven by: `flow.test.mjs`, `rules.rs::a_flow_from_a_list_names_it_at_every_request`.

### H12 « Mix d'ambiance » card tap
1. Web: `Home.svelte:127 playMood` → `api.mood(id)`. 2. `GET /api/moods/<id>` (cached by apicache); newer tap supersedes; empty → toasts by `reason`; autoplay disabled afterwards.
3. Native: `Core::mood_tracks` (home/mod.rs:706) → `api.mood(id)` → `GET /moods/<id>`; `HomeModel.playMood` (HomeModel.kt:395); finite queue.
4. **SAME**. 5. Proven by: fake `a_mood_tap_is_one_request_and_a_finite_list`; `live.rs` "mood mix" (decode).

### H13 Local-only home actions (« Tout lire » / sleeve of Nouveautés, « Écoutés récemment », « Tes artistes » tile, recap card)
Web `Home.svelte:56-70,108-122` build queues from the already-loaded `/releases` list; recent albums derive from the `recent` store; the recap card reads the `/recap/years` answer. **0 requests** each. Native: `playRelease`/`playAllNew` (HomeModel.kt:348-360), `recent_albums` (home/recent.rs): 0 requests. Release grouping rule (first title of each release, `NEW_ROWS=6`, `ARTISTS_SHOWN=12`, `RECO_ROWS=6`) SAME. Status **SAME**. Proven by: fake only.

### H14 « Pour toi » row tap (title alone, then its radio)
1. Web: `TrackList radio` → `actions.js:852 playThenRadio` → `playQueue([track],0,{kind:"radio", id:ref, artist})`; `Player.svelte:3912 ensureUpcoming` (queue ≤ 3 left, `MIN_EXTEND_GAP` 5 s) → `POST /api/radio/next {seed:{kind:"track",id,artist?}, recent:[], skipped:[], exclude:[ref]}`.
2/3. Native: `HomeModel.playReco` (HomeModel.kt:362) → `player.play(listOf(row),0,"radio",row.id)` → `NeedMore` (last row) → `Filler::radio_next` (player/flow.rs:163) → `nz_api::radio_next` (entities.rs:212) `POST /radio/next {seed:{kind,id,artist?}, n:null, recent, skipped, exclude}`.
4. Status: **SAME** for a 1-title queue (one POST, immediate). Body difference: native always sends `"n": null` (web omits it); the server reads `int(data.get("n") or _RADIO_SIZE)` so null is harmless (neezer/webui/__init__.py:3049). 
5. Proven by: none real.

---------------------------------------------------------------------------------------------------
## 2. SEARCH (`routes/Search.svelte`, `lib/searchrank.js`, `lib/queryradio.js` ↔ `nz-core/src/search` + `SearchModel.kt`)

### S1 Open Explorer (empty box): « Récents » + style tiles
Web: `Search.svelte` shows `ExplorerStyles` → `ExplorerStyles.svelte:341 loadStyles` = `GET /api/explorer/styles` (paints localStorage `explorer.styles.v1` first; not apicache). Native: `discovery/mod.rs:993 explorer_styles` → `GET /explorer/styles` (snapshot first). Recents are local (S9). Status **SAME**. Proven by: fake `discovery/testing.rs`; `live.rs` "explorer styles" (decode).
- Status (2026-12-21, lot z5): **SAME** — first open sends `GET /api/explorer/styles`. Proven by: contract `search/explorer-open`, `wire_search.rs::explorer_opened_sends_what_the_web_sends`. Residual: the web sends one GET on every landing mount, the native 0 on a re-open (audit 13, `ExplorerHoistTest`) — the owner must pick the right one.

### S2 Type in the box (as-you-type library search, « Rechercher »)
1. Web: `Search.svelte:427 onInput` → 280 ms debounce → `run(term)` (:544).
2. Web: `GET /api/search?q=<encodeURIComponent(term)>` (api.js:458), **any non-empty trimmed term** (1 character is searched), no `limit`, not cached. Late answers dropped by `seq`; the previous in-flight request is not aborted. A pasted playlist link or empty term → no request. Failure → `LoadFailed`.
3. Native: `SearchModel.onQuery` (SearchModel.kt:267): `delay(250)` then `Core::search` (search/mod.rs:365) → `api.search` → `GET /search?q=` (nz-api discovery.rs:145); `loadJob.cancel()` cancels the previous coroutine (and drops the in-flight request). Terms `< MIN_TERM = 2` chars → no request; a keystroke that leaves the trimmed term unchanged (trailing space) → no request.
4. Status: **DIFFERENT** — debounce 250 vs 280 ms; 1-char queries are searched by the web and not natively; native cancels in-flight request on the next key (web lets it finish). Route/params SAME.
5. Proven by: fake `a_settled_query_costs_the_spas_two_requests…` (COUNT); `live.rs` "search" (decode). None real sequence.
- Status (2026-12-21, lot z5): **SAME** — debounce 280 ms (`SearchModel.DEBOUNCE_MS`), one `GET /api/search?q=nuit`; a single letter searches library and shows (`MIN_TERM = 1`), passages and the car keep 2. Proven by: contracts `search/type`, `search/one-letter`, `wire_search.rs::a_word_typed_sends_what_the_web_sends`, `one_letter_sends_what_the_web_sends` (the Podcasts scope with "n" sends 0); JVM `theListWaitsTheWebsTwoHundredEightyMilliseconds`, `oneLetterIsASearchLikeTheWeb`. Residual: the native still cancels the in-flight request on the next key.

### S3 Press Enter / tap a recent term / deep link `#/search/<q>`
1. Web: `onKey` (Search.svelte:361): clears timers; `run(term)` **always** (even if this term was just answered), `runYoutube()` **immediately**, `noteSearch`, blur. `useRecent` (:181) = `run` + `runYoutube` + `noteSearch`. Deep link `applyParam` (:~395) = `run` + `runYoutube` at once.
2. Web requests: `GET /search?q=` and (parallel, no wait) `GET /youtube/search?q=` (if fallback available & chip on).
3. Native: `SearchModel.submit()` (SearchModel.kt:300): a term already answered is **not** re-asked (only the fallback if it never answered); otherwise `load(term, askFallbackNow=true)` = `GET /search` first, then, after the list is on screen, `askFallback(wait=false)` = `GET /youtube/search`. Sequential, not parallel.
4. Status: **DIFFERENT** — web: 2 parallel requests at Enter, repeated on every Enter; native: sequential (fallback waits for the list answer), and no repeat when already answered.
5. Proven by: fake only.
- Status (2026-12-21, lot z5): **SAME for `/search`** — Enter on a term already answered sends nothing (the web re-sent it: fixed in `Search.svelte#onKey`, `resultsFor === term && !loading && !loadError`). Proven by: contract `search/enter-again` = [], `wire_search.rs::enter_on_an_answered_term_sends_what_the_web_sends`. Residual: the parallel `GET /youtube/search` at Enter is unproven (the bench has no YouTube fallback).

### S4 YouTube fallback, automatic (« + YouTube » chip on)
1. Web: reactive block Search.svelte:~270 arms `setTimeout(runYoutube, YT_DELAY=800)` from the **last keystroke**, independent of `/search` latency; `runYoutube` (:233): `GET /api/youtube/search?q=` via `api.youtubeSearch` = `SLOW_GET` (**120 s deadline**, api.js:666). Gate: source configured as fallback + `access.can("youtube","search")`; term answered once is never re-asked (`ytFor`), failed term not re-armed; a failure is a state with « Réessayer » (`runYoutube(true)`).
2. Native: `SearchModel.armFallback/askFallback` (SearchModel.kt:638-668): armed only **after** the list answer, then `delay(800)` more, then `Core::youtube_hits` (search/mod.rs:456) → `GET /youtube/search?q=` with `ANSWER_TIMEOUT` 12 s. If no kept answer exists for the term the core re-asks `/search` first (mod.rs:462).
3. Status: **DIFFERENT** — (a) timing: web fires 800 ms after the last key, native 800 ms **after the list lands** (slow link: fallback starts later); (b) deadline 12 s vs 120 s (yt-dlp searches routinely exceed 12 s → native fails where web waits); (c) up to 3 attempts of 12 s on timeout (G2). Gate (`youtube_available`: source `place==fallback` + `youtube:search`, empty access list = allowed) SAME as `access.js`.
4. Proven by: fake `a_refused_fallback_keeps_the_list_and_says_why`.
- Status (2026-12-22, one search path): the two sides ask each source at `GET /api/search/source/<id>?q=`, the one that leads then the first fallback, side by side (`Search.svelte#askSource`, `SearchModel.askFallback` → `Core::source_hits`); `GET /search?q=…&wait=800` answers the library alone when its source is slow, and one `GET /search?q=…` completes it. Proven by: `wire_search.rs`, `each_source_is_asked_by_itself_and_keeps_what_the_other_found`, `a_slow_source_leaves_the_library_on_screen_then_completes_it`; `/youtube/search` stays for older apps, and for a server without the new route.
- Status (2026-12-23): **SAME** — the beat is 800 ms from the last key, and the deadline of the source routes is 120 s on both sides (`nz-api::SLOW_GETS`). Better on a phone, kept: a list slower than the beat is waited for, so the library's bytes have the thin link first (the server answers it in 800 ms at most, `wait=800`), then the source is asked at once. Proven by: JVM `theFallbackIsAskedEightHundredMillisecondsAfterTheLastKey`, `aSlowListIsNotFollowedByAnotherWait`.

### S5 YouTube chip toggle (off/on) and « Réessayer » of the fallback
Web `toggleYoutube` (Search.svelte:~300): off = 0 requests (re-rank without hits); on = `runYoutube(ytErrorHere)` (asks only if not answered / failed). Native `toggleYoutube` (SearchModel.kt:425): off = re-read of kept file, 0 requests; on = no request if answered, else `askFallback(wait=false)`. « Réessayer » = one `GET /youtube/search`. Status **SAME** (modulo S4 timeout). Proven by: fake.

### S6 A YouTube link pasted in the box
1. Web: `videoLink(term)` (lib/youtube.js) → `run()` sends **no** `/search`; `runYoutube` calls `LINKERS.youtube` = `GET /api/youtube/video?url=<the whole typed term>` (api.js:669), asked at once (0 ms), result shown first.
2. Native: the search box has no video-link branch (`Core::search` only guards playlist links, search/mod.rs:372). `Core::youtube_video` exists but is only wired to the Android share sheet (sends the extracted 11-char id, `?url=<id>`).
3. Status: **MISSING** in the search box (a pasted link is searched as words: `GET /search?q=<url>` + `GET /youtube/search?q=<url>`). 
4. Proven by: fake `a_shared_youtube_link_is_one_request…` (share sheet only).
- Status (2026-12-23): **SAME** — the box reads the link itself (`links::pasted_video`, the web's two tables of forms): no `/search`, one `GET /youtube/video` at once, the video is the list; no wide offer, no radio, nothing in « Récents »; a failure says why instead of « Aucun résultat ». Different for good: `?url=` carries the 11-character id alone, never the link's `si=` (who shared it), and no other source is asked for a URL. Proven by: `real_search.rs::a_pasted_youtube_link_is_that_one_video` (1 request, no YouTube search), `share::a_link_pasted_in_the_box_is_read_like_the_web`; JVM `aPastedVideoLinkAsksForThatVideoAtOnce`, `aPastedVideoThatFailsSaysWhy`, `theChipHidesAndShowsAPastedVideoWithoutAsking`.

### S7 « Chercher plus largement sur YouTube »
1. Web: `runWide` (Search.svelte:326) → `GET /api/youtube/search?wide=1&q=<term>` (api.js:669, 120 s deadline); offered when `mixed.promoted+appended < WIDE_UNDER(3)`; double tap = one request (`wideBusyFor`).
2. Native: `SearchModel.searchWide` (SearchModel.kt:462) → `Core::youtube_wide` (search/mod.rs:509) → `GET /youtube/search?q=<term>&wide=1` (search/wire.rs:152), 12 s.
3. Status: **DIFFERENT** — query-parameter ORDER (`wide=1&q=` vs `q=&wide=1`; same semantics, a byte-exact wire diff would flag it) and the 12 s vs 120 s deadline.
4. Proven by: fake `the_wide_search_is_one_request…`.
- Status (2026-12-23): **SAME** — one route on both sides, `GET /search/source/<id>?q=&wide=1`, and one deadline, 120 s.

### S8 Tabs (Tout/Titres/Artistes/Albums/Playlists), best result, ranking, promoted videos
Web: pure (`searchrank.js` `topResult/rankSearchResults/wideResults/mixPodcasts`, `TOP_TRACKS=10`). Native: `search/rank.rs` port (`CATALOGUE_MIN 0.5`, `YOUTUBE_MIN 0.65`, `SHOWS_AFTER 2`, `TOP_TRACKS 10`, `WIDE_OFFER_BELOW 3` — constants identical). 0 requests either side. Status **SAME** (constants identical; the scoring body of `match_score`/`recording_key`/variant lists was NOT line-diffed — UNSURE on exact parity). Proven by: Rust unit tests with the SPA's fixtures (fake data only).

### S9 Recent searches (« Récents », « Effacer »)
Web: `localStorage search.recent`, 5 terms, case-insensitive dedupe, ≥2 chars, saved on Enter / recent tap / leaving the screen if the box holds the searched term. Native: `Core::note_search/recent_searches/clear_recent_searches` (search/mod.rs:635-670) in the account's kv store; same rules (5, ≥2 chars, not a playlist link; also not a video link on the web). 0 requests. Status **SAME** (storage scope: web per device, native per account; web also skips a YouTube link — native doesn't since S6 missing). Proven by: fake `the_recent_searches_are_kept_newest_first_and_capped`.

### S10 Podcasts chip → « Passages » (transcript search)
1. Web: `Search.svelte:479 runTranscriptSearch`, armed 300 ms after typing (:~560), term ≥ 2 chars, only when `scope==="podcasts" && canPodcastMode && podsTab==="passages"`; `GET /api/transcripts/search?q=<term>&limit=20` (api.js:735); offline → local IndexedDB search; 429 → countdown retry.
2. Native: `Scope::Podcasts` → `fetch_transcripts` (search/wire.rs:187) → `GET /transcripts/search?q=<term>&limit=20` (nz-api podcasts.rs:266); 404 → `Unsupported`. Debounce is the shared 250 ms.
3. Status: **DIFFERENT** (minor) — debounce 250 vs 300 ms; web additionally runs `/search` for an admin in the same scope (S11). Route/params SAME.
4. Proven by: fake `the_podcasts_scope_asks_the_transcripts_once`; `live.rs` "memoire" Podcasts search (decode).
- Status (2026-12-21, lot z5): **SAME** — the passages wait 300 ms (`TRANSCRIPT_DEBOUNCE_MS`). Proven by: JVM `thePassagesWaitTheWebsThreeHundredMilliseconds` and, since 2026-12-22, lot offline 2, contract `search/passages`, `the_passages_send_what_the_web_sends`. Residual: the admin `/search` of S11.

### S11 Podcasts chip → « Émissions » (admin only)
1. Web: the shows come from the **`/search` answer's `podcasts` field** (`podcasts = $isAdmin ? results.podcasts`, Search.svelte:~690); in podcasts scope an admin's typing still runs `run(term)` = `GET /api/search?q=`.
2. Native: `Scope::Shows` → `fetch_shows` → `GET /search/podcasts?q=` (search/wire.rs:172, nz-api podcasts.rs:57) — a different route (the web uses that one only on the Podcasts screen, `Podcasts.svelte:64`).
3. Status: **DIFFERENT** (different route). 4. Proven by: fake `the_shows_tab_asks_the_shows_once`; none real.
- Status (2026-12-23): **Different for good** — `GET /search/podcasts` is the same server search with the shows alone, asked when « Émissions » is opened; the web reads them from the whole five-family `/search`.

### S12 `GET /transcribe/status` on opening Explorer (non-admin)
Web: `Search.svelte:600 loadTranscribeStatus()` (memoised once ready, module store). Native: `SearchModel.readTranscriptsReady` (SearchModel.kt:252) "ONE status read per screen" → `GET /transcribe/status`. Status: **UNSURE** — probably one extra GET on each Explorer visit vs web once per session (depends on whether `Core::transcripts_ready` memoises). Proven by: none.
- Status (2026-12-22, lot offline 2): **SAME** — once per session, asked again neither after a failure nor for a term handed over later. Proven by: contract `search/member-explorer-twice`, `a_member_asks_the_transcripts_status_like_the_web`, JVM `aMemberAsksForTheTranscriptsStatusOncePerSession`.

### S13 « Lancer la radio » (≥ 30 distinct results)
1. Web: `queryradio.js:createRadioLauncher.run` (:281-): `play(relevantTracks)` first, then if `queue.length >= 30` or `≤ 3` (Player tops it up) **0 requests**, else `POST /api/radio/next {seed:{kind,id,artist?}, recent:[], skipped:[], exclude:[trackRefs]}` (api.js:627) to extend; double-click guard 600 ms.
2. Native: `SearchModel.launchRadio` → `Core::search_as_radio` (search/mod.rs:590): builds the same tracks/seed/context from the kept answer, **0 requests** (documented difference, radio.rs header); the player's `NeedMore` (last row only) then asks `POST /radio/next` one batch at a time.
3. Status: **DIFFERENT** (intentional): web issues one extra `POST /radio/next` for a queue of 4…29 rows, native none; first top-up timing differs (web: when ≤3 left, native: on the last row). Seed rule (`radioSeed`, `radioContext`) ported.
4. Proven by: fake `a_launch_plays_from_the_screens_answer_and_asks_nothing`.
- Status (2026-12-23): **Different for good** — a launch asks nothing: the player asks for the next titles when it needs them, one request fewer. Seed rules same.

### S14 Pasted playlist link (Deezer/Spotify/…)
Web `playlistLink(q)` → import offer, no `/search`, no YouTube. Native `link::playlist_link` + `Core::search` returns empty → 0 requests; import offer via `importOffer`. Status **SAME**. Proven by: fake `a_pasted_playlist_link_costs_no_request`.

### S15 Car mode search (`bias=car`)
Web: none (the server supports `bias=car`, `neezer/webui/__init__.py:2373`, but `webapp/src` never sends it). Native: `Core::search_car` (search/mod.rs:414) → `GET /search?q=<term>&bias=car` (search/wire.rs:104), own snapshot. Status **NATIVE-ONLY** (server-supported; no web twin to compare). Proven by: fake `the_car_search_asks_the_strong_bias_once…`.

### S16 Come back to the screen (back navigation) / restored query
Web: `nav.js rememberScreen/recallScreen` keeps query, tab, results **in memory**; on return it asks only if `resultsFor !== q` (`restoredNeedsSearch`, :~140). Native: `cachedSearch` paints the disk copy then `Core::search` **always** goes to the network (SearchModel.load, :546-558). Status: **DIFFERENT** — 1 extra `GET /search` (+ fallback gate) on each return to a completed search. Proven by: fake only.
- Status (2026-12-21, lot z5): **SAME** — coming back to a search sends nothing. Proven by: contract `search/return` = [], `wire_search.rs::coming_back_to_a_search_sends_what_the_web_sends`.
- Tab (owner, 2026-12-24): **SAME** — from another tab, Explorer is found as it was left; tapped again, it goes back to its styles. Proven by: `test/late explorerTab`, `SearchModelTest.theTabTappedAgainGoesBackToTheStyles`.

---------------------------------------------------------------------------------------------------
## 3. ALBUM / ARTIST (`routes/Album.svelte`, `routes/Artist.svelte` ↔ `nz-core/src/entity` + `AlbumModel.kt`, `ArtistModel.kt`)

### A1 Open an album
1. Web: `Album.svelte:37 load` — `api.swr("/album/<id>")` (cache paint then network, always asks), then, when `data.library` is true, `GET /api/album/<id>/on-deezer` (only after the page is on screen; failure = « Deezer est injoignable »).
2. Both cacheable (`/album/` prefix): web serves the copy on offline/8 s patience (G2/G4).
3. Native: `Core::album` (entity/mod.rs:433) `GET /album/<id>` via `Api::bytes` (+own copy); `AlbumModel.load` (AlbumModel.kt:92) → `screenFlow` then `if library → Core::album_on_deezer` (`GET /album/<id>/on-deezer`).
4. Status: **SAME** (same two routes, same gate and order). Differences only through G1/G2/G4 (native copy is not the shared ApiCache).
5. Proven by: fake `entity/mod.rs` tests (counts 2 cold / 0 warm-to-paint); `live.rs` "album" (decode).

### A2 Album: heart, « Mélanger », « Lire », « Télécharger »
Heart: web `toggleEntityFavorite` → `POST /api/favorite/album {title, artist, artist_id: album.artist.deezer_id, deezer_id|id: ref, on}` (api.js:942, trackmenu.js:48). Native `Core::set_favorite` → `POST /favorite/album` same keys via `favorite_entity` (library.rs:81; key `deezer_id` iff digits else `id`). Status **SAME** except `artist_id`: native sends `AlbumData.artist_id = entity_id(row_id, deezer_id)` (entity/wire.rs:239) i.e. the artist's **row UUID when the library has one**, web always the **Deezer id**; the server only accepts digits there (`_valid_id`, neezer/webui/__init__.py:4268) and otherwise falls back to a name lookup (UNSURE of impact: only when the album row does not exist yet). Play/shuffle = local (0 requests, context `{kind:"album", id}`) SAME. « Télécharger » is the offline-store area (not inventoried). Proven by: fake `entity/mod.rs` favorite tests (body keys), none real.

### A3 Open an artist (« Aperçu »: Dernières sorties, Titres populaires, Albums, Disponible sur Deezer, Singles & EP, Apparaît dans, Artistes similaires, Biographie)
1. Web: `Artist.svelte:73 load` — `swr("/artist/<id>")`; then `if data.library` `GET /artist/<id>/on-deezer` (:118); **then, unconditionally** (even if the page failed or is not a library artist) `GET /artist/<id>/discography` (:105-111). Order on the wire: artist → on-deezer → discography. Top tracks, related, bio, albums come from the `/artist/<id>` body (0 extra requests); « Dernières sorties » from `discography.all`.
2. Native: `ArtistModel.load` (ArtistModel.kt:147-157): after `Ready` → `loadDiscography` **first** (`GET /artist/<id>/discography`), then `if library → loadOnDeezer` (`GET /artist/<id>/on-deezer`) via `Core::discography(kind)` (entity/mod.rs:351). Both only on a successful page.
3. Status: **DIFFERENT** — (a) request ORDER discography↔on-deezer reversed; (b) native sends no `/discography` when the page failed or never reached `Ready` (web does, harmlessly, with `disco = null`). Counts SAME (3 cold).
4. Proven by: fake counts (`entity/mod.rs` header table: Artiste 3 / 0); `live.rs` "artist" (decode).
- Status (2026-12-23): **Different for good** — the same requests, the two halves side by side once the page is there, so neither waits for the other; none when the page failed (the web still asks `/discography`, for a page it cannot draw).

### A4 Artist « Titres » tab
Web: lazy `GET /api/artist/<id>/tracks` on first open (Artist.svelte:53), error → « Réessayer » (one request per press). Native `Core::artist_tracks` (entity/mod.rs:397) `GET /artist/<id>/tracks`, `ArtistModel` line 233. Status **SAME**. Proven by: fake; `live.rs` "artist tracks" (decode).

### A5 Artist « Crédits » tab
Web: `PersonCredits.svelte:34 api.swr("/credits/person?name=<enc>")` (cacheable). Native `Core::person_credits` (entity/mod.rs:499) → `GET /credits/person?name=…` (`Api::person_credits_path`). Role chips local. Status **SAME**. Proven by: fake.

### A6 Artist « Radio »
Web: `actions.js:879 startArtistRadio` → `GET /api/radio/artist/<id>` → `playQueue(tracks,0,{kind:"artist-radio", id})`; toast « Radio lancée ». Native: `ArtistModel.startRadio` → `Core::artist_radio` (entity/mod.rs:413) `GET /radio/artist/<id>` → `player.play(rows,0,"radio","artist:<id>")`. Status **SAME** request; context label differs but both refill with seed `{kind:"artist", id}` (`radio_seed`, player/mod.rs:4165). Proven by: fake only.

### A7 Artist « Lire » (top tracks) / « Tout lire » (Titres tab) / follow heart
Play: local queue, 0 requests, context `{kind:"artist", id}` both. Heart: `POST /favorite/artist {title, deezer_id|id, on}` both (SAME). Proven by: fake.

### A8 Related artists / biography / « Apparaît dans » — no extra requests (part of `/artist/<id>` and `/discography`) on both sides. SAME.

---------------------------------------------------------------------------------------------------
## 4. GENRE BROWSE / STATIONS (Explorer; genre STUDIO excluded)

### B1 Explorer style tiles — see S1 (`GET /explorer/styles`). SAME.

### B2 « Découvrir » on a style (sweep start) and its poll
1. Web: `ExplorerStyles.svelte:552 discover` → raw `fetch` (NOT `api.req`): `POST /api/explorer/discover {style, level}` (30 s deadline, never retried), then `GET /api/explorer/discover?style=<enc>&level=<n>` every `POLL_MS=1000`, ≤ `MAX_POLLS=120`, 15 s deadline, **one attempt per poll**, `Accept: application/json`; `429/503 + Retry-After` = wait state.
2. Native: `Core::explorer_discover` (discovery/mod.rs:1027) `POST /explorer/discover {style, level}`; `Core::explorer_poll` (:1055) `GET /explorer/discover?style=&level=` via `send(GET)` = **single attempt** (`was_online=false` ⇒ 1 try, client.rs:1565); constants `POLL_MS`/`MAX_POLLS` exported (explorer.rs). Busy ↔ `DiscoverPhase::Busy`.
3. Status: **SAME** (routes, bodies, poll cadence, no retry); deadlines 12 s vs 30 s/15 s (G2).
4. « Annuler »: both send ONE `DELETE /explorer/discover?style=&level=` and stop polling; each poll paints the
   playlists found so far and `progress {done,total}`. Proven by: `a_discovery_is_one_post_then_polls`,
   `ExplorerModelTest.aSweepShowsWhatItHasAndCanBeCancelled`; the sweep itself by a fake (`discovery/testing.rs`).

### B3 Start a genre station (tile, « toutes les stations » row)
Web: `startStation` (ExplorerStyles.svelte:622) → `GET /api/radio/genre/<encodeURIComponent(style)>` (no `d`), context `{kind:"genre-radio", id:<canonical>, title:"Station <name>"}` (genrestation.js:16). Native: `Core::genre_station` (discovery/mod.rs:1109) `GET /radio/genre/<enc>`; context kind `genre-radio` (explorer.rs `STATION_KIND`); also `PlayEntity("genre")` → `genre_radio(id, None)` (player/flow.rs). Status **SAME**. Proven by: fake; none real.

### B4 « Toutes les stations » sheet
Web: `loadStations` (ExplorerStyles.svelte:669) `GET /api/flow/styles` (localStorage copy first). Native: `Core::station_styles` (discovery/mod.rs:1083) `GET /flow/styles` (snapshot first). Status **SAME**. Proven by: fake; `live.rs` "station styles" (decode).

### B5 Play a discovered playlist (« Découvrir » result)
Web: uses the playlist's embedded `tracks` (0 requests), else `playEntity("playlist", id)` (`GET /playlist/<id>`). Native: UNSURE (not traced). Status: **UNSURE**.

### B6 Station continuation
Web: `Player.svelte:3874 nextBatch` → `POST /api/radio/genre/next {style, recent, skipped, exclude}` (seed.kind genre). Native: `Filler::genre_next` (player/flow.rs:182) → `genre_radio_next` (entities.rs:246) same body. Status **SAME** on the wire; timing see R2.

---------------------------------------------------------------------------------------------------
## 5. RADIOS

### R1 « Lancer la radio » on a title (menu / now playing)
Web: `actions.js:859 startTrackRadio` → `GET /api/radio/track/<ref>` → queue `[track, …rest]`, context `{kind:"radio", id}`; also `NowPlayingMore.svelte:90`. Native: `player::start_radio` (player/mod.rs:2690) → `Filler::radio` → `GET /radio/track/<id>` (or `/radio/artist/<id>`), same ordering (seed first). Status **SAME**. Proven by: fake; none real.

### R2 Radio / genre-station / "any list" continuation (`POST /radio/next`, `/radio/genre/next`)
1. Web: `Player.svelte:3912 ensureUpcoming` fires when `index >= queue.length - 3`, ≥ 5 s apart (`MIN_EXTEND_GAP`), skips a queue already shown `exhausted`, offline, podcasts, Flow; `nextBatch` (:3874): body `{seed:{kind,id,artist?}, recent: ≤20 heard, skipped: ≤30 (<30 s), exclude: last 400 refs}`; for non-radio contexts the seed is the LAST title when the queue first needed more, then kept (`sessionFor`).
2. Native: `NeedMore` only when the playing row is the **last** (state.rs:1148), once per row; same body keys (+ `n:null`), same caps (player/mod.rs:4194).
3. Status: **DIFFERENT** — top-up trigger point (web: 3 rows before the end; native: on the last row ⇒ the answer may land after the song ends), no min gap/`exhausted` bookkeeping (UNSURE), `n:null` extra key. Seed rules SAME.
4. Proven by: none real; fake `player/flow.rs`.
- Status (2026-12-23): **SAME** — asked from three titles before the end, once per row (at most one per title played, where the web spaces them by 5 s); an empty answer is remembered for that queue. Proven by: `player/tests/parity.rs` `a_station_is_refilled_before_its_last_title`, `a_refill_that_brings_nothing_is_silent_and_not_repeated`.
- Status (2026-12-23): **DIFFERENT**, in the player's files: the refill leaves on the LAST row (web: 3 rows before the end, 5 s apart at least), so on a slow link the music can stop before the answer.

---------------------------------------------------------------------------------------------------
## 6. NEW RELEASES / RECAP / MUTE / LINKS

### N1 Open « Nouveautés » (`#/releases`)
1. Web: `Releases.svelte:277 onMount`: in-memory feed (module scope, per user) painted at once; `GET /api/releases` only if no feed or older than `FEED_FRESH_MS=5 min`; `loadReleasesFeed` (:48): after the answer, if `unseen` → `POST /api/releases/seen` (errors swallowed) and the shared feed's `unseen` set to 0. Two shelves (« Tes artistes », « Découverte ») computed locally (`buildReleaseShelves`).
2. Native: `Core::releases` (discovery/mod.rs:685) `GET /releases` then `POST /releases/seen` when `unseen>0` (error swallowed); Kotlin `ReleasesModel.load` (ReleasesModel.kt:97) uses `screenFlow`, which **always** runs `fresh`. `FEED_FRESH_SECS` (mod.rs:78) is defined but never read.
3. Status: **DIFFERENT** — web: 0 requests when the in-memory feed is < 5 min old (e.g. back navigation); native: `GET /releases` on every open. Sequence on a cold open SAME (GET, then POST seen iff unseen).
4. Proven by: fake `discovery/testing.rs` (count 1+1); `live.rs` "releases" (decode).
- Status (2026-12-21, lot z5): **SAME** — open = `GET /api/releases` (INM) then `POST /api/releases/seen`; reopened within 5 minutes = 0 (`Session.releases_at`, `FEED_FRESH_SECS`). Proven by: contracts `search/releases-open`, `search/releases-reopen`, `wire_search.rs::the_releases_open_sends_what_the_web_sends`, `the_releases_again_send_what_the_web_sends`; lib `a_second_visit_within_five_minutes_asks_nothing`.

### N2 Open a release shelf (`#/releases/shelf/<kind>`, « Tes artistes » / « Découverte »)
1. Web: `ReleaseShelf.svelte:58 load` — **0 requests** when the feed is in memory (`if (!feed) load()`); else `loadReleasesFeed()` (GET + seen).
2. Native: `ReleasesModel`/shelf model `freshPage()` (ReleasesModel.kt:288) → `service.releases()` on every open (`GET /releases`, + `POST /seen` if unseen) even though the core doc claims "zero requests" (`discovery/mod.rs:28`).
3. Status: **DIFFERENT** (1 extra GET per shelf open). Proven by: fake counts the doc's claim, not the Kotlin path.
- Status (2026-12-21, lot z5): **SAME** — the shelf sends 0 (`ReleasesModel.seenOnShelf()` removed; `DiscoveryEntries.openShelf` only navigates). Proven by: contract `search/release-shelf`, `wire_search.rs::a_release_shelf_sends_what_the_web_sends`; JVM `theScreenNeverPostsTheBadgeItself`.

### N3 Release settings / « Vérifier maintenant » (Réglages)
Web: `GET /releases/settings`, `PUT /releases/settings`, `POST /releases/check` (api.js:454-457). Native: `release_settings/save_release_settings/check_releases` (discovery/mod.rs:741-785) same three routes. Status: **UNSURE** (routes identical; bodies/response handling not diffed; Réglages area belongs to another inventory).

### N4 Récap screen (`#/recap[/year]`)
Web `Recap.svelte:140-215`: `#/recap` → `loadRecapYears()` (10-min memo) then redirect to `/recap/<latest>`; a year route → `loadRecapYears()` (not awaited) **and** `GET /api/recap/<year>` concurrently, malformed year never sent. Native `Core::recap(year)` (discovery/mod.rs:883): years (memo, 10 min) + `GET /recap/<year>` joined, year range guarded (1000-9999 vs web `YEAR_RE`). Status **SAME** for a year route; the « latest » redirect step: **UNSURE** (Kotlin not traced). Proven by: fake; `live.rs` "recap years"/"recap 2026" (decode).

### N5 « Ne plus recommander cet artiste » (mute)
Web `actions.js muteArtist` → `POST /api/discover/mute {provider, id}`; native `Core::mute_artist` → same body. Status **SAME**. Proven by: **real** `real_dislikes.rs` (hint → mute accepted with what the hint named, one request per tap).

### N6 App links / deep links (`neezer://…`, `/app/#/…`)
`webapp/src/lib/applink.js` vs `nz-core/src/links` — pure parsing, 0 requests on both. Status **SAME**. Proven by: unit tests.

### N7 Background genre-tree refresh on the web (`lib/analysis.js:169 → genretree.js:144 refreshTree → GET /api/genre/tree`)
Out of this area's screens but triggered silently from the player's analysis path; native only reads `/genre/tree` inside the genre studio. Status **UNSURE/MISSING** (no native twin found; the tree there only feeds style shelves for visualisation). Proven by: none.

---------------------------------------------------------------------------------------------------
## 7. Summary

Actions inventoried: **53 action rows** (H1-H14 = 14, S1-S16 = 16, A1-A8 = 8, B1-B6 = 6, R1-R2 = 2, N1-N7 = 7), plus 6 cross-cutting HTTP-client rows (G1-G6, section 0) that apply to all of them.

Counts per status (action rows only):
- SAME: 46 (H10, R2, S4, S6, S7, H11, S12, H1, H2, H3, H4, H5, H6, H7, H8, H9, H12, H13, H14, S1, S2, S3, S5, S8, S9, S10, S14, S16, N1, N2, A1, A2, A4, A5, A6, A7, A8, B1, B2, B3, B4, B6, R1, N4, N5, N6). Caveats inside the rows: S8 scoring bodies not line-diffed; S9 storage scope; A2 `artist_id` value; N4 « latest » redirect not traced.
- DIFFERENT for good, better on a phone (2026-12-23): 3 (S11, S13, A3)
- MISSING: 0
- NATIVE-ONLY: 1 (S15, `bias=car`)
- UNSURE: 3 (B5, N3, N7)
G rows: G1 DIFFERENT, G2 DIFFERENT, G3 SAME, G4 DIFFERENT, final, G5 SAME, G6 n/a.
Wire-contract proof of SEQUENCE (lot z5, 12 contracts): S1, S2, S3, S16, H1, H2-H4, H6, H9 (request), N1, N2. Real-server test touching it at all: `real_dislikes.rs` (N5 only); `live.rs` (shape only, ignored by default).

## 8. Top divergences by risk

Written before the lots of 2026-12-21 to 2026-12-23: the « Status » lines of the rows are the truth. Nothing is left of this list.

1. **Client timeouts/retries (G1+G2)** — native 12 s for everything (web 30 s, 120 s for YouTube searches) and timeouts retried 3×; 3 total tries vs web's 4. Direct cause of « the fallback/wide YouTube search always fails on the phone » and of slow failures on bad links (S4, S7, whole area).
2. **Flow batch size / reserve (H9, H10, H11)** — start asks n=2 (web 3), refills n=1 (web 2) and only when the playing row is last, no reserve title, no « late » retry, no background batch prefetch: any slow `/flow/next` becomes an audible gap (web masks it).
3. **Home sends requests the web memoises (H2, H3, H4)** — `/discover/prefs`, `/recap/years` (10-min TTL on web) and `/flow/styles` (ordered first on web, last natively) every home open; plus no `/recommend?d=` refresh when the level changes (H6).
4. **Search timing/guards (S2, S3, S4, S6, S16)** — 250 vs 280 ms, 2-char minimum, fallback starts 800 ms after the list lands (web: from the last key), Enter does not re-run `/search`, a pasted YouTube link in the box is searched as words (web: `GET /youtube/video`), re-entering a finished search always re-requests.
5. **Releases screens always hit the network (N1, N2)** — `FEED_FRESH_SECS` unused and `screenFlow` always runs `fresh`; every shelf/Nouveautés open = `GET /releases` (+ `POST /releases/seen`) where the web asks 0 within 5 min; plus radio top-up fires on the last row (R2) vs 3 rows before on the web.
Other: artist page order discography/on-deezer reversed (A3); Émissions tab uses `/search/podcasts` instead of `/search` (S11); wide search param order (S7); `artist_id` in album heart may be a UUID (A2); no wire-contract tests exist (`webapp/test/wire/` missing, `assert_wire` unused).
