# 04 — PLAYBACK parity inventory (web SPA vs native Rust core)

Read-only audit. Web = `webapp/src` (paths below relative to it). Native = `mobile/rust/crates/nz-core/src` (NC), `desktop/crates/nz-api/src` (API), `desktop/crates/nz-audio/src` (AUD).
Line numbers are from the tree at audit time; function names are the stable anchor.

Legend: SAME / DIFFERENT / MISSING / NATIVE-ONLY / UNSURE.
"Proven by" says whether an existing real-server test checks the request SEQUENCE, only a COUNT, or none. No test diffs a captured web trace against native, so "SAME" means SAME BY CODE READING unless a test is named.

## 0. Transport rules that apply to every row

| Rule | Web | Native | Status |
|---|---|---|---|
| GET retry | `lib/api.js#req` l.115: 4 fetches (first + `attempt<3`), only 502/503/504, backoff `min(400·2^n,6000)+rand(0..250)` (l.14), never when `X-NS-Error` present, never when request carries `X-NS-Background:1` | `API client.rs#fetch_want` l.1555: User lane `MAX_GET_ATTEMPTS=3` total, same backoff formula (error.rs l.255/259) | **SAME** — `MAX_GET_ATTEMPTS = 4`, same backoff, on a network failure or 502-504, never after a deadline. With a copy on the device a dead link is asked ONCE and the copy served (both). Background GET: a native Prefetch/Bulk repeats once, after the server's own `Retry-After` (kept: a download would otherwise fail on « busy »; the web's warmer comes back by itself). Proven by: `nz-api/tests/deadlines.rs` |
| Background retry | none (503 bg is final) | Prefetch/Bulk: 2 attempts, honours `Retry-After` on Busy | **DIFFERENT, final** — one repeat, after the `Retry-After` the server named |
| Timeouts | GET deadline 30 s (`GET_DEADLINE_MS` l.60), patience 8 s for cacheable GETs (l.59); POST/PUT/DELETE no timeout, no retry | connect 4 s, answer 12 s on EVERY request incl. POST; mutations never retry | **SAME, with two final native choices better on a phone.** GET 30 s, 120 s on the same `SLOW_GET` routes (a test reads them out of `api.js`), copy after 8 s while the request finishes; none for a mutation. (a) Connect 10 s in all, once (was 4 s x 4 tries: 18.8 s on a dead link, and no room for DNS + TCP + TLS at a 1.3 s round trip); the web waits its 30 s. (b) A mutation on a dead link ends in 30 s through `TCP_USER_TIMEOUT`, while a server at work is waited for (measured under `iptables DROP`: 30.7 s on an open connection, 10.0 s on a new one, 45 s of live work answered). The web cannot see the socket, so its switches (heart, « je n'aime pas », follow) take `timeout: 30 s`. Proven by: `nz-api/tests/deadlines.rs`, `audit-api.test.mjs` |
| Headers | `Content-Type: application/json` always, `credentials:include`; `<audio>` adds browser `Range: bytes=0-` and cookies implicitly | `Accept: */*`, `Accept-Encoding: identity`, `X-NS-Background: 1` on Prefetch/Bulk lanes, `Range: bytes=N-` only when `from_byte` (no initial Range) | **DIFFERENT, final** — cosmetic (server ignores them); the background header is proven per action by the contracts |
| Offline | request started offline fails fast | same (`reportListen` skipped offline in both) | **SAME** |
| Provider refusal | `X-NS-Error` ⇒ never retried | `classify` → `ApiError::Provider`, never retried | **SAME** |

Priority: web ladder (`lib/ladder.js`: audio → ART → VERDICT → EXTRA, one rung at a time, `AUDIO_TIMEOUT` 6000 ms, `RUNG_BUDGET_MS` 8000 ms) + `netyield.js`. Native: lanes (`lanes.rs`): User ≤6 in flight; Prefetch 1 in flight after 250 ms without User traffic; Bulk 1 in flight after 1 s quiet, 25 % of stream speed (≥64 kB/s). No ladder-equivalent ordering of art/verdict/extra on native.

## 1. Actions

Columns: **Web** (entry, requests, ladder, cache) · **Native** (fn, requests) · **Status** · **Proven by**.

### A1. Tap a track (cold, nothing cached), default quality
- **Web**: `Player.svelte#loadTrackInner` l.1225 → `resolveSource` l.976 (downloaded blob → cached blob → head blob → URL). Order: `ensureGain` l.832 / `maybePrimeGains` l.797 (POST `/gains` `{ids}` for the 9-id window index..index+9, only ids unknown to IndexedDB `nsupy-gains`, null TTL 7 d, BATCH_MAX 100; `lib/gaincache.js`; list `track.gain` used with no request) **non-blocking**; `<audio src=api.streamUrl>` = `GET /api/stream/<ref>` (`api.js#streamUrl` l.1160: `q=` OMITTED for FLAC, the web default; `start=` only if >0.05) with `preload="none"` only when first load+paused. Edges read from `localStorage audio.edges.v3` cache only; fetched on EXTRA rung (A9).
- **Native**: `NC player/mod.rs#load` l.1984 → `prime` l.2432: BLOCKING before open: POST `/gains` (current + 7, `PRIME_WINDOW=8`, User lane, when normalization≠off, always asked, gain in lists ignored `Entry.gain=None`, memory only), GET `/audio/edges/<id>?db=` (User lane for current, Prefetch for next) when trim on; then `source.rs#ServerOpener::open` l.122 → `GET /api/stream/<ref>?q=OPUS_320` (Auto default, `quality.rs`; ≥600 kB/s→320, ≥200→128, else 64).
- **Status**: DIFFERENT. (1) default quality: web FLAC (no `q`), native Auto → `q=OPUS_320`; (2) native blocks the stream open on gains+edges round trips, web does not; (3) native asks gains for ids web already has cached/in lists, no persistence; (4) no initial `Range: bytes=0-`.
- **Proven by**: none for the sequence. `real_head.rs` covers only the head path (A3).
- Status (2026-12-21, lot 3): **SAME** — `GET /api/stream/<id>` with no `q` (FLAC), then the bounds of current + next `?db=-45` beside the start, the next's head/whole [bg], `POST /download`. Proven by: contract `playback/tap`, `wire_playback.rs::a_tap_sends_what_the_web_sends` (first sound 31–41 ms after the tap, 1 request before it; old code 90 ms, the preload stream sent before the tapped one, `q=OPUS_320` on every stream). Residual: no initial `Range`.
- Burst guard (lot 3): `BURST_SETTLE_S` = 0.3 — a manual start of a different title within 300 ms of the previous one waits up to 300 ms, and a newer tap cancels it; a lone tap or the first of a burst never waits (Android `ViewConfiguration.getDoubleTapTimeout`, 300 ms). Proven by: in-crate `skip::a_burst_of_next_plays_only_the_last_row_asked` (0 titles fetched or heard in between, last title audible 715 ms after the last tap; was 1 068 ms, and 2 820 ms on the reported bug).

### A2. Quality / format choice
- **Web**: `lib/stores.js#quality` default `"FLAC"`; options FLAC/OPUS_320/256/192/128/64, no Auto. `q` query as above (FLAC omitted).
- **Native**: `quality.rs` Auto default; AUD `source.rs` maps Flac → no `q`, `OPUS_320/128/64`; no 256/192; metered cap; EWMA of 3 streams. `promotable/effective_quality/quality_locked` l.3834–3880.
- **Status**: DIFFERENT (Auto = NATIVE-ONLY ladder; 256/192 MISSING natively).
- **Proven by**: none against web.
- Status (lot 3): **SAME** default (FLAC, no `q`: `Quality::default()` and `AudioSettings::default()` are FLAC with trim on; a stored "AUTO" is kept, other unknown values migrate to Flac). Auto stays a NATIVE-ONLY choice; the metered cap (Opus128) stays native-only; 256/192 MISSING.

### A3. Head (first 6 s) fast start + handover
- **Web**: only in browser (not on the native-element WebView). `startHeadHandover` l.1038: `GET /stream/<id>/head` (bg header via `fetchYielding` from `prefetchHead` playcache l.206, OggS check) done earlier; on tap plays blob, opens rest on idle element `GET /api/stream/<ref>?start=5.700`, non-bg, 8 s abandon; `finishHead` l.1155 at the handover → `?start=6.000`.
- **Native**: `player/head.rs` (`HEAD_SECONDS 6`, `HANDOVER_S 5.7`, ≤512 KiB, OggS check) `fetch` → `stream_head()` API l.1430 (Prefetch lane → `X-NS-Background:1`); `load_from_head` NC l.2195; AUD `engine.rs#load_head` l.646: rest `?start=5.7`, `HANDOVER_WAIT 8 s`.
- **Status**: SAME (by design; same grammar `stream_head_path`).
- **Proven by**: `nz-core/tests/real_head.rs` — real `perf_api.py --serve` behind recording proxy: asserts ONE head ask, background flag, head before the whole file, no request for next row already on device, 503 head keeps nothing, cold tap `?start=5.700` exactly once and non-background (SEQUENCE+flags, not a web diff). Plus in-crate `player/tests/head.rs`.

### A4. Error recovery ladder (generic stream failure: timeout, 404, 5xx, cut body)
- **Web**: `onElError` l.520 → `recoverPlayback` l.570: `RECOVER_MAX=4`, retry delay `min(800·n,4000)`, per-attempt deadline `RECOVER_DEADLINE_MS=12000`; watchdogs `STALL_MS=6000`, `COLD_START_MS=30000`, `STUCK_MS=2500`; `probeCurrent` l.1550 fired in parallel once per track (verdict → skip now + `markUnavailable`). Each retry = a new `GET /api/stream/<ref>[?start=pos]`.
- **Native**: `player/fault.rs`: retry ladder 2/5/10 s for Offline/NotReady/5xx Provider/cut body, then stall (never skips on a bad link); 4xx/decode ⇒ immediate Skip (max `FAULT_SKIPS_MAX=3`, never on repeat-one), NO probe on skip (a 404 is never marked unavailable); `on_error` NC l.3143; cut body inside the engine: `MAX_RESUMES=3` immediate `Range: bytes=N-` resume, no delay (AUD `source.rs`).
- **Status**: DIFFERENT (attempt count 4 vs 3+stall, delays 800n vs 2/5/10 s, probe-on-error missing, Range-resume vs full restart).
- **Proven by**: in-crate fault tests (counts of ladder steps), none against the web.

### A5. 503 / X-NS-Error `deezer-*` refusal (disabled / unreachable / denied), YouTube refusals
- **Web**: stream element errors → `recoverPlayback` runs → probe in parallel → `passRefused` l.1526 (`PROVIDER_SKIPS_MAX=10`, one toast per run). Sequence: stream (+ retries) + `GET /track/<id>/probe`.
- **Native**: `fault.rs`: header read straight from the stream response; provider-wide ⇒ no retry, skip ≤10 (`PROVIDER_SKIPS_MAX=10`); YouTube refusal skip "titre passé"; `refused()` suppresses the probe when the stream already carried `X-NS-Error`.
- **Status**: DIFFERENT (web: stream×N + probe; native: stream once, no probe). Documented as intended; must be confirmed by the owner.
- **Proven by**: in-crate rules.rs (counts), none vs web.

### A6. Probe of a dead track
- **Web**: `api.probeTrack` l.1109 `GET /track/<id>/probe`, once per track, triggered from `recoverPlayback`.
- **Native**: `probe_once` NC l.3367 (once per row, not offline/podcast/downloaded/already-refused); `probed` l.3402; API `probe_track` l.275.
- **Status**: SAME route and conditions; trigger differs (see A4/A5) → DIFFERENT on trigger.
- **Proven by**: `real_replace.rs` (probe ×2 = 2 requests, COUNT); in-crate `a_dead_title_is_probed_once…` rules.rs l.2328 (COUNT).

### A7. Restore on launch (queue restored, paused)
- **Web**: `preload="none"` on first load + paused ⇒ NO `/stream` request; ladder side requests still fire after the 6 s audio timeout.
- **Native**: restore → `Effect::Load{autoplay:false}` → `engine.load` opens the stream while paused (+ `prime` requests).
- **Status**: DIFFERENT (UNSURE until traced on a real server: my reading says native opens a stream, web does not).
- **Proven by**: none.

### A8. Resume at a position / cold seek
- **Web**: `performSeek` l.1628: seek past head → `?start=t` single request; in a finished file the browser sends `Range` implicitly (exact form UNSURE); generated stream → seek chase `startSeekChase` l.1723: first poll after 600 ms of `GET /stream/<id>/ready?q=` (`pollReady` l.1763; `lib/audio/seekplan.js#readiness`: 409+ranges=bytes→ready, 400→stop, ≥500→wait 1500 ms, `ready`→ready, `offset`→offset, else wait 1000 ms/1500 if `streaming`; 90 s cap), then `reloadForChase` l.1796 `?start=`.
- **Native**: AUD `engine.rs` seek (~l.1670–1760): `ready` loop immediately (`seek_poll_limit` 30 s, `StreamReady::retry_delay` 1000/1500), ready Err ⇒ seek fails (no 409/400/5xx special cases); open (~2290–2420): `direct && target` → `?start=`, otherwise `GET /ready` then `?start=` if `offset`; finished file → `Range: bytes=N-` one request; `source.rs#ready` l.176; `/ready` through the retrying GET (3 attempts).
- **Status**: DIFFERENT (poll start 0 vs 600 ms, error handling, caps 30 vs 90 s). Seek past head: SAME (`?start=t`).
- **Proven by**: in-crate `a_seek_in_a_finished_file_lands_with_one_byte_range` (rules.rs l.795, COUNT/shape), none for the chase.

### A9. Edges (silence trim) fetch
- **Web**: EXTRA rung `primeEdgesAround` l.2696; `GET /audio/edges/<id>?db=` plain request, also for the next track, NO bg header; `localStorage audio.edges.v3`, 400 entries keyed by threshold (`lib/edges.js`).
- **Native**: `prime` (A1): current User lane, next Prefetch lane (adds `X-NS-Background:1`); memory only.
- **Status**: DIFFERENT (timing blocking, bg header on next, cache).
- **Proven by**: none.
- Status (lot 3): **SAME** timing and lane (after the start, User lane, no bg header, not waited for; contracts `playback/tap`, `playback/next`). Residual: no cross-launch cache (the web keeps `localStorage audio.edges.v3`).

### A10. Gains / ReplayGain
- **Web**: `maybePrimeGains` window 9 ids (`GAIN_WINDOW=8`), POST `/gains` `{ids}` only unknown ids, IndexedDB (7 d null TTL), `track.gain` in lists = zero request.
- **Native**: `prime` window current+7, POST `/gains`, always asked, no persistence; `track_gains` ENT l.112.
- **Status**: DIFFERENT.
- **Proven by**: none.
- Status (lot 3): **DIFFERENT (narrower)** — gains asked async (`Job::Gains`, 2 s late grace `GAIN_LATE_GRACE_S`), only the unknown ids of the moved window (`regain_window`). Residual: no disk cache, the list rows' `track.gain` unused. Proven by: in-crate audio/rules tests.

### A11. Analysis verdict (genre/tempo)
- **Web**: VERDICT rung `primeAnalyses` (`lib/analysis.js` l.295): `POST /analyses {ids}`, poll delays [1500,3000,6000,12000,25000], TTL 24 h, MISS 5 min, REASK 10 min, generation check `trackAnalyses([])` after 30 s. `GET /analysis/<id>` only for GenreTagSheet.
- **Native**: `nowplaying/mod.rs#track_style` single `GET /analysis/<id>`, no polling, disk-kept.
- **Status**: DIFFERENT (route, cadence, cache).
- **Proven by**: none.

### A12. Lyrics
- **Web**: `lib/lyrics.js`: `GET /lyrics/<trackKey>` for EVERY track once `playable` (not gated on the sheet), apicache `/lyrics/`.
- **Native**: `nowplaying/mod.rs` same route `reference_of` key, User lane, disk cache; Kotlin `NowPlaying.kt` l.464 only when state PLAYING AND the full-screen player is open.
- **Status**: DIFFERENT (trigger/timing), route SAME.
- **Proven by**: `real_nowplaying.rs` (content only, not requests).

### A13. Chapters (podcasts)
- **Web**: `lib/chapters.js` → `api.swr("/podcast/episode/<id>/chapters")`, 40 in-memory entries; `LIVE_PATHS` ⇒ not offline cached; callers ChapterSheet/PodcastEpisodePanel/TranscriptPanel/Show.
- **Native**: `podcasts/chapters.rs` GET User lane, 40-entry disk cache; `NowPlayingModel.loadChapters`.
- **Status**: SAME route; trigger UNSURE.
- **Proven by**: none.

### A14. Credits / similar / artist about (now-playing sheet)
- **Web**: `NowPlayingMore.svelte` (always on desktop, only when sheet open on mobile): `swr /track/<ref>/credits`, `GET /radio/track/<id>` (memo 30), `swr /artist/<aid>`.
- **Native**: `AboutModel.kt` + ENT l.170 credits, l.191 `track_radio`; no artist "about" request.
- **Status**: credits/similar SAME; `GET /artist/<id>` MISSING (UNSURE: may be fed by another screen).
- **Proven by**: none.

### A15. Next-track head prefetch
- **Web**: `runPrefetch` waits for `playable` (re-poll 2 s) then `prefetchHead(upcoming[0])` (browser only): `GET /stream/<id>/head` + `X-NS-Background:1`, `fetchYielding` (Range resume ×3, waits 1/3/8 s, 256 KiB earned).
- **Native**: `head.rs`/`warm.rs` row 0 on Prefetch lane, head before whole file.
- **Status**: SAME. **Proven by**: `real_head.rs` (SEQUENCE+flags).
- Status (lot 3): **SAME** — contracts `playback/tap`, `playback/next`.

### A16. Next-track whole-file prefetch
- **Web**: `PREFETCH_DELAY=3000`, `prefetchTrack`/`fetchPrefetch` (`PREFETCH_ATTEMPTS=4`, 503 → wait `Retry-After` clamp 2–30 s, 5 s default), `X-NS-Background:1`; budget 0.75× cache; afterwards `cacheCover` (bg) + `primeGain` + `primeAnalyses([id])`; yields by Range resume.
- **Native**: `warm.rs` `START_DELAY 3 s` after playable, `ATTEMPTS 4`, Retry-After clamp 2–30, `BUDGET 0.75`; row 0 Prefetch lane, later rows Bulk lane; no cover/gain/analysis after; yields by abort+restart (no Range resume).
- **Status**: DIFFERENT in detail (post-prefetch extras absent, resume mechanism, delay anchor), same core.
- **Proven by**: `real_head.rs` partially (next-row-not-on-device); in-crate preload/warm tests (COUNT).
- Status (lot 3): **SAME** — contracts `playback/tap`, `playback/next`.

### A17. Archive-ahead `POST /download {ids:[next], why:"prefetch"}`
- **Web**: `ARCHIVE_DELAY=4000` (Player ~3965–4040), regardless of `prefetchEnabled`.
- **Native**: `arm_archive` l.3432 / `archive_next` l.3457: 4000 ms, online, not downloaded, once per next row.
- **Status**: SAME. **Proven by**: rules.rs `the_next_row_is_archived_once_four_seconds_after_it_became_next` (l.2438, asserts body); `real_replace.rs` (1 request, COUNT).
- Status (lot 3): **SAME** — `POST /download` after 4 s, inside both contracts.

### A18. Early voice preload of next row (gapless)
- **Web**: crossfade incoming element loads ≈ fade+4 s before the end (`maybeCrossfade` l.2771, `XFADE_PRELOAD=4`, `armCrossfade` l.2797, `resolveSource head:false`): plain `GET /api/stream/<ref>` non-bg.
- **Native**: AUD `engine.rs#preload_next` l.818 at row START, Prefetch lane (bg header), 512 KiB cap.
- **Status**: NATIVE-ONLY early request (and bg header) — different from web timing. **Proven by**: `real_head.rs` (no extra request for a next row already on device), in-crate preload.rs.
- Status (lot 3): **SAME** — no early network voice: the next voice opens from the warm on-device copy, or `PRELOAD_LEAD_S` (20 s) + the crossfade before the end. Proven by: contract `playback/next` (« Suivant » onto a preloaded title sounds 170–218 µs after the tap, 0 stream requests); in-crate `preload::the_next_voice_waits_for_the_end_of_the_row_or_its_copy`.

### A19. Crossfade / skip-crossfade
- **Web**: `armCrossfade` l.2797, `startSkipCrossfade` l.2927, `onEnded` l.3696; same stream URL grammar.
- **Native**: audio engine mixes preloaded voice; skip → `load` (A1).
- **Status**: UNSURE (request side equivalent to A18/A1; no separate request). **Proven by**: none.

### A20. Mid-track quality switch
- **Web**: `switchQuality` l.1850: second element at new `q`, `?start=pos`, 8 s fail timer, swap.
- **Native**: none; applies at next load.
- **Status**: MISSING. **Proven by**: none.

### A21. Listen report `POST /listen`
- **Web**: `closeListen` l.748 / `flushListen` l.760; flushed at the next track's EXTRA rung and on pagehide (`keepalive:true`, `api.js#reportListen` l.1149); also sent for 0-s/never-sounded rows; payload with the full context store object; skipped offline.
- **Native**: `perform` NC l.1893 ReportListen; ListenOutbox `listen.rs`: sent after next row sounds or 3 s `LISTEN_DEFER`, one attempt, 0-s listens of rows that never sounded dropped; payload `{id, listened, next_id, context{kind,id,title,artist:None}, shuffle}`; API `send_none` POST.
- **Status**: DIFFERENT (minor: zero-listen rule, context shape, timing, no keepalive equivalent).
- **Proven by**: in-crate listen tests (COUNT/body), none vs web.
- Status (lot 3): **SAME** keys `{context,id,listened,next_id,shuffle}` (contract `playback/next`). Residual: the values (0 s rule, context object).

### A22. Scrobble / now-playing / server queue sync
- Neither side sends any. Queue persistence: web `localStorage player.session`; native local DB every 5 s (`persist_when` l.3554, `PERSIST_EVERY_MS 5000`, `persist.rs`).
- **Status**: SAME (none). **Proven by**: none needed.

### A23. Podcast progress
- **Web**: `lib/podcastProgress.js`: local save every 5 s; push `POST /podcast/progress` throttled 15 s (`SYNC_MIN_MS`), forced on pause/pagehide/destroy/finish; `MIN_SAVE 8`, `DONE_TAIL 15`; login `GET /podcast/progress`, merge, push ≤25.
- **Native**: `report_progress` NC l.3514 every 15 s playing, forced on pause/quit; `listen.rs` push via `block_on` (blocks the worker); offline → `pending_progress`, flush backoff 2·2^n s cap 60 s, batches of 25.
- **Status**: SAME route/body/thresholds; DIFFERENT in blocking behaviour and offline queue.
- **Proven by**: none for requests.
- Status (lot 3): a failed position write is re-sent after 3 s and leaving the foreground forces one write (see 05 row 22). Verdict stays **DIFFERENT** (blocking `block_on`, offline queue).

### A24. Autoplay top-up
- **Web**: `ensureUpcoming` l.3912: when `index >= queue.length-3`, min gap 5 s, "exhausted" memo, autoplay setting; `POST /radio/next` `{seed, recent, skipped, exclude}` (`nextBatch` l.3874).
- **Native**: `need_more` NC l.2532: only when playing row is last (`should_ask_more`); body adds `"n": null`, exclude ≤400; `/radio/genre/next` variant.
- **Status**: DIFFERENT (trigger threshold, body shape, genre route native-only).
- **Proven by**: in-crate tests (COUNT).

### A25. Cover / artwork (player, notification)
- **Web**: ART rung `cacheCoverFor` (no bg header) `GET /api/cover/<trackRef>`; `notificationArt` l.4054 (2 attempts, 800·(n+1) ms); prefetched covers via `cacheCover` with bg header; `<img>` via `coverqueue.js` (MAX_INFLIGHT 6, AHEAD_SLOTS 3, STALL_MS 4000).
- **Native**: `core/covers.rs#cover_path` User lane `api.bytes` (`Accept: image/*, */*`), disk cache hit = 0 request; URL as carried by track data (e.g. `/api/cover/<album>`); Coil + `NzBitmapLoader`.
- **Status**: DIFFERENT/UNSURE (id kind, no ART-rung ordering, no 2-attempt notification retry).
- **Proven by**: none.

### A26. Sleep timer / playback speed
- Local in both (`lib/sleep.js` fade 15 s; `player/sleep.rs`; `lib/speed.js`). No requests.
- **Status**: SAME. **Proven by**: in-crate unit tests only.

### A27. Priority ladder / ordering of side requests after a tap
- **Web**: strictly audio → ART → VERDICT → EXTRA, one rung at a time (`ladder.js`).
- **Native**: no ladder: blocking prime, listen deferral, Kotlin lyrics trigger; background lanes (250 ms / 1 s quiet).
- **Status**: DIFFERENT (mechanism). **Proven by**: `real_head.rs` for background-yield only.

## 2. Counts
Actions inventoried: **27**. Recounted after lot 3 (2026-12-21) from the Status lines.
SAME: 13 (A1, A2, A3, A6*, A9, A13*, A15, A16, A17, A18, A21, A22, A26) — * route/conditions same, trigger UNSURE/differs.
DIFFERENT: 11 (A4, A5, A7, A8, A10, A11, A12, A23, A24, A25, A27).
MISSING: 2 (A20, A14 artist-about).
NATIVE-ONLY: 0.
UNSURE: 1 (A19).
(Before lot 3: SAME 7, DIFFERENT 16, MISSING 2, NATIVE-ONLY 1, UNSURE 1. A2 still carries the NATIVE-ONLY Auto choice and MISSING 256/192.)

## 3. Top divergences by risk
1. ~~Default quality~~ **FIXED lot 3** (FLAC, no `q`). Was: native Auto sends `?q=OPUS_320`/128/64 where web sends no `q` (FLAC). Different bytes, archive/transcode path.
2. Generic errors: native retries 3× with a 12 s answer timeout (also on POST) and skips 4xx at once without probing; web retries 4× with a 30 s deadline, no POST timeout, and probes in parallel. A 404 never marks a track unavailable natively.
3. ~~Track start blocks on POST `/gains` + GET `/audio/edges` (User lane) natively, non-blocking on web; gains never cached.~~ **FIXED lot 3** (bounds beside the start, gains async; gains still not cached).
4. Restore-on-launch opens a stream while paused natively; web sends nothing (`preload="none"`).
5. Seek chase: `/ready` handling (no 409/400/5xx cases, no 600 ms start) differs; `/analysis` vs `/analyses`, lyrics trigger, autoplay top-up threshold (last row vs last 3), early voice preload of next row (bg header) round off the list.
No automated test compares a native request trace to the web's; "Proven by" above is limited to head/probe/archive counts.
