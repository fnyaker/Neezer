# 02 — Library (except playlists) + offline: web ↔ native backend parity inventory

Read-only audit, 2026-12-21. Repo `/home/user/Neezer`. Nothing in the repo was edited.

Abbreviations. **W** = web (`webapp/src`). **N** = native (Rust core `mobile/rust/crates/nz-core/src`, HTTP client `desktop/crates/nz-api/src`, downloader `desktop/crates/nz-offline/src`, Kotlin in `mobile/android`). Paths below are relative to those roots. `core:` = `mobile/rust/crates/nz-core/src`, `api:` = `desktop/crates/nz-api/src`, `off:` = `desktop/crates/nz-offline/src`, `kt:` = `mobile/android/feature/library/src/main/java/fr/neezer/mobile/feature/library`.

Status vocabulary: SAME / DIFFERENT / MISSING (native has no equivalent) / NATIVE-ONLY / UNSURE.

"Proven by": there is NO `real_*.rs` that covers any library or offline action except: `real_archive.rs` (a PLAYLIST page's server-archive, `POST /download`, request COUNT only), `real_replace.rs` (`core.unavailable()` decodes + the player's `download([next],"prefetch")` is listed; COUNT only), `real_nowplaying.rs` (`core.favorites()` is called, no request counted) and `live.rs::every_screen_reads_a_real_server` (`#[ignore]`, needs `NZ_LIVE_URL`; calls `favorites/favorite_ids/artists/albums/local/upload_usage/dislikes/history(None,None,None,50)` once each and only checks "decodes", no sequence). `tests/common/mod.rs` has a sequence checker (`Bench::assert_wire`, compares native requests to `webapp/test/wire/contracts/<name>.json`) but **no test calls it and the directory `webapp/test/wire/` does not exist** — so no request SEQUENCE is proven anywhere in my area. Offline has only fake-server unit tests (`core:offline/tests.rs`, `off:tests.rs`), no real server.

---------------------------------------------------------------------------------------------------

## 0. Cross-cutting transport differences (apply to every GET/POST below unless a row says otherwise)

| # | Web (`lib/api.js#req`) | Native (`api:client.rs`) | Status |
|---|---|---|---|
| T1 | GET attempts: first + 3 retries = **4** tries, on network failure (only if online at start, not hard-offline, not timed-out, not background) and on 502/503/504, backoff `min(400·2^n,6000)+rand(0..250)` ms (api.js:95-100, 224-245). | `MAX_GET_ATTEMPTS = 3` tries total (`error.rs:255`, `client.rs:1555-1578`), same backoff formula (`error.rs:259`), User lane + started online only; Prefetch/Bulk lanes = 2 tries and repeat only on server `Retry-After`. The doc comment itself admits « `lib/api.js` allows a fourth fetch ». | **SAME** — `MAX_GET_ATTEMPTS = 4`, same backoff, on a network failure or 502-504, never after a deadline. With a copy on the device a dead link is asked ONCE and the copy served (both). Background GET: a native Prefetch/Bulk repeats once, after the server's own `Retry-After` (kept: a download would otherwise fail on « busy »; the web's warmer comes back by itself). Proven by: `nz-api/tests/deadlines.rs` |
| T2 | GET deadline `GET_DEADLINE_MS = 30 s`; if a cached copy exists, after `GET_PATIENCE_MS = 8 s` the copy is served and the request finishes in background to refresh it (api.js:60-61,150-175). `SLOW_GET` = 120 s for `/storage` etc. | `ANSWER_TIMEOUT = 12 s` per attempt (`client.rs:194`), no "serve the copy after 8 s" step. The library screens use `Api::bytes(Lane::User, path)` (`core:library/wire.rs:45`) which has **no ResponseCache path at all** (comment `client.rs:935-941`); their offline copy is a private file (`core:library/store.rs`) read BEFORE the request by `screenFlow` (`mobile/android/bridge/.../ScreenState.kt:68`): copy painted → fresh request → on failure the copy is kept `stale`. | **SAME, with two final native choices better on a phone.** GET 30 s, 120 s on the same `SLOW_GET` routes (a test reads them out of `api.js`), copy after 8 s while the request finishes; none for a mutation. (a) Connect 10 s in all, once (was 4 s x 4 tries: 18.8 s on a dead link, and no room for DNS + TCP + TLS at a 1.3 s round trip); the web waits its 30 s. (b) A mutation on a dead link ends in 30 s through `TCP_USER_TIMEOUT`, while a server at work is waited for (measured under `iptables DROP`: 30.7 s on an open connection, 10.0 s on a new one, 45 s of live work answered). The web cannot see the socket, so its switches (heart, « je n'aime pas », follow) take `timeout: 30 s`. Proven by: `nz-api/tests/deadlines.rs`, `audit-api.test.mjs`. The library screens need no patience step: their own copy is painted before the request leaves |
| T3 | Known offline: cacheable GET answered from IndexedDB with no fetch, then refreshed in background (api.js:131-138). | `Api::get` does the same for cacheable paths (`client.rs:650-672`) but library lists don't use `get` (see T2); they always send the request (1 attempt when link known dead, `fetch_want` `was_online=false`). | **SAME** — the copy at once and one refresh behind it (native: at most one per path in flight; before, nothing asked again and a page the phone held could stay « hors ligne »). Library lists paint their file first, then always ask. Proven by: `nz-api/tests/lanes.rs` |
| T4 | Cacheable paths (`lib/apicache.js:57-71`): `/me/playlists, /me/favorites, /me/favorite-ids, /me/local, /playlist/, /album/, /artist/, /moods, /lyrics/, /credits/person`, `/track/<id>/credits`; **NOT cached**: `/me/artists`, `/me/albums`, `/me/dislikes`, `/upload/usage`, `/unavailable`, `/history`, `/podcast/*`. Max 400 rows (+400 per-track), owner-scoped, text bodies. | Same list in `nz-cache/api_cache.rs:28-40` (used by `Api::get`) — but the library screens ALSO keep a raw-body file copy of `artists, albums, dislikes, unavailable, upload-usage, history(first page)` (`core:library/store.rs:46-55`), so native paints a copy for leaves the web never caches. | **DIFFERENT, final** — native keeps more leaves so that they open without a network (rule 3), including page 1 of the history: the app's private directory is not a browser profile shared on a computer, and each copy is keyed by the account |
| T5 | `fetch` default headers: `Content-Type: application/json` on EVERY request (even GET), `Accept: */*`, browser adds `Origin/Sec-Fetch-*/Referer/Cookie`. | `Accept: application/json` (`Want::accept`), JSON `Content-Type` only on bodies, `X-NS-Background: 1` on Prefetch/Bulk lanes, no Origin/Sec-Fetch (deliberate, `client.rs:20-23`). Cookie via `SessionJar`. | **DIFFERENT, final** — no effect on the server, and `Origin`/`Sec-Fetch-*` must not be forged |
| T6 | Query strings through `URLSearchParams` (space → `+`) or hand-concatenation. | `api:endpoints::query` percent-encodes (`%20`); `core:library/wire.rs::enc`. | **DIFFERENT, final** — `+` and `%20` decode to the same value |
| T7 | 401 → `user.set(null)`; `X-NS-Error` = final (no retry). | `ApiError::Unauthorized`; `X-NS-Error` → `Provider` error, not transient (`is_transient`, `client.rs:2160`). | **SAME** |
| T8 | Mutations never retried; no default deadline. | Mutations 1 attempt (`client.rs:1576`), 12 s timeout (`ANSWER_TIMEOUT`) on JSON mutations; uploads: `max(60 s, len/16 KiB/s)` ≤ 2 h. | **SAME** — never replayed on either side, no deadline on a long job; dead link: see T2. A portal's HTML page answered with a 200 is a dead link natively too, never a saved heart |

---------------------------------------------------------------------------------------------------

## 1. Library (Bibliothèque) leaves

### A1. Open the library (screen mount)
- **Web entry**: `routes/Library.svelte:421-425` `onMount(() => { loadMyFavorites(); userPlaylists(); loadUsage(); })` — fired whatever leaf is open.
- **Web requests, in order**: (1) `GET /api/me/favorites` (cacheable; SWR: `api.peek` paints the IndexedDB copy first, `actions.js:657-698`; if `favTracks` already in memory it is refreshed anyway, `refreshFavTracks`, shared in-flight promise `favTracksInFlight`); (2) `GET /api/me/playlists` (`userPlaylists()`, only if the store is empty; on success `warmPlaylists` — see A38); (3) `GET /api/upload/usage` (`loadUsage`, Library.svelte:124-130, error → `usage=null`, uncached). No priority header, all foreground.
- **Native**: `LibraryModel.load(leaf)` (`kt:LibraryModel.kt:451-458`) → `probeFolders()` + `selectLeaf(leaf)` (465-484): ONE leaf-specific read (`core:library/mod.rs:877/927/949/971`…), "a tab never opened reads nothing". Docs `core:library/mod.rs:17-31`: deliberate « one request per leaf, never the four the SPA fires on mount ».
- **Status**: DIFFERENT. Web = 3 requests on every mount; native = 1 (leaf) + 1 `OPTIONS` probe (A43). Native re-reads a leaf only when its shelf version moved (`NzLibrary.version`, `LibraryModel.kt:469-484`), web re-GETs `/me/favorites` on every mount.
- **Proven by**: none (`live.rs` reads each once; no sequence).
- Status (2026-12-21, lot z4): **SAME** — both apps read only the opened leaf; the web mount keeps `userPlaylists()` only (0 requests once filled). Proven by: contracts `library/open-*` and `library/revisit`, `wire_library.rs` (5 leaf tests). Residual: the native `OPTIONS` probe (A43).

### A2. Titres leaf — load favourites list
- **Web**: `Library.svelte:421` → `loadMyFavorites` `lib/actions.js:657`, `refreshFavTracks` 677, `api.myFavorites` `lib/api.js:923`.
- **Web requests**: `GET /api/me/favorites` (no query, no body, no priority header). IndexedDB copy painted first; response merged by `reconcileList` (`lib/reconcile.js`). Cached via apicache (T4), deadline/patience T2, retries T1. Error → `favTracksError` + LoadFailed « Réessayer » = `loadMyFavorites(true)` (one request).
- **Native**: `Core::cached_favorites` (disk, 0 req) then `Core::favorites` `core:library/mod.rs:877-890` → `wire::fetch_favorites` (wire.rs:84) = `GET /api/me/favorites` via `Api::bytes(Lane::User)`; body kept in `store::FAVORITES` file (RAW). Kotlin `LibraryModel.loadFavorites` `kt:507-525` uses `screenFlow(cached, fresh)`.
- **Status**: SAME request (method/route/no params/lane User, no `X-NS-Background`). DIFFERENT only through T1–T4 (3 vs 4 tries, 12 s vs 30 s, no `Api.get` cache). Re-read policy differs (A1). Search/sort/reverse on the list = local, 0 requests, on both (`createProjector` vs `applyFavoriteTools` `kt:548`).
- **Proven by**: `real_nowplaying.rs` (calls `core.favorites()` on `--favorites 12`, no request counting); `live.rs` (ignored). COUNT: none. SEQUENCE: none.
- Status (2026-12-21, lot z4): **SAME** — ONE `GET /me/favorites` (INM). Proven by: contract `library/open-favorites`, `the_titles_leaf_reads_what_the_web_reads`.

### A3. Titres — « Télécharger la liste » (server pre-archive)
- **Web**: `Library.svelte:520-539` `archiveFavorites`. Filter: `!t.local && !t.podcast && t.source !== "youtube"` → `trackRef(t)` (`id || deezer_id`). None → toast « Rien à archiver ».
- **Web requests**: one `POST /api/download` body `{"ids":[…all refs…],"why":"bulk"}` (`lib/api.js:1048`, default `why="bulk"`), User lane, **NOT chunked** (no 2 000 cap here, unlike `TrackBrowser.svelte:51-85` which chunks 2 000 and stops on `busy`). Toast « Téléchargement de N titres lancé ». Nothing re-fetched.
- **Native**: no equivalent on the Favourites leaf. `kt:LibraryScreen.kt:391,659` mounts `DownloadButton(context = "favorites:me")` = the DEVICE download set (A31), not a server archive. The server-archive call exists only for playlist/import pages: `Api::download` `api:endpoints/library.rs:119-129` `{"ids","why"}`, `core:playlist/wire.rs:137`, `PlaylistModel.kt:530`, `ImportScreen.kt:728` (2 000 lot `ARCHIVE_LOT`).
- **Status**: DIFFERENT (semantics): web archives on the server only; native downloads to the phone. Native has no `POST /download` for favourites.
- **Proven by**: `real_archive.rs` proves the PLAYLIST page's archive (1 request per lot, COUNT only, bench refuses with `deezer-disabled`) — not the favourites button.
- Status (2026-12-21, lot offline): **SAME** — the web sent every id in one request, of which the server takes 2 000 (the rest was refused, and the toast did not say so): it now shares `TrackBrowser`'s lots (`actions.js#archiveTracks`). The phone has the same button beside the sort (`LibraryModel.archiveFavorites` → `archiveInLots`, the ids from the list in hand); the DEVICE download next to it (A31) reads « Télécharger ». Proven by: contract `library/archive-favorites`, `the_favourites_archive_sends_what_the_web_sends`, JVM `theFavouritesAreArchivedByLots` (4 500 titles: 2 000 + 2 000 + 500).

### A4. Heart a track / un-heart (favourite toggle)
- **Web**: `lib/actions.js:702-731` `toggleFavorite`; `api.favorite` `lib/api.js:935`; lane `lib/writelane.js`.
- **Web requests**: `POST /api/favorite` body `{"id": trackRef(track), "on": bool}`; per-key write lane (`fav:<trackKey>`): taps serialized, an overtaken tap is NOT sent (latest wins), failure → rollback only if no newer tap. Optimistic: `favorites` store + `updateFavTracksCache` (adds the track at the top of `favTracks` with `added=now`, or removes it) — no refetch after success. Toast « Ajouté aux favoris / Retiré des favoris » (only for the latest). A tap during an in-flight `GET /me/favorite-ids` is overlaid on its answer (`heartTouched`, actions.js:588-600).
- **Native**: `Core::set_track_favorite` `core:actions/mod.rs:350-374` → `patch_and_write(Flag::Favorite…)` (915-956) → `wire::favorite` (`actions/wire.rs:63`) → `Api::favorite` `api:endpoints/library.rs:62` = `POST /api/favorite` `{"id": reference_of(key), "on": bool}`. Same lane rule (`actions/lanes.rs`: ticket, gate mutex, latest-only, rollback only by latest). `liked` set overlay `core/mod.rs:496-560` (`touched` wins over a late `/me/favorite-ids`). Kotlin `LibraryModel.toggleLike` `kt:1356-1378`, `NzLikes.touch` bumps shelf `Favorites` (bridge `NzLikes.kt:77`).
- **Status**: SAME request and ordering semantics (1 POST per effective tap, same body fields, never retried, 12 s deadline vs none). DIFFERENT after-effects: native does not insert/remove the row in the open Favourites list (rows are patched `liked=…` only; the leaf is re-GET `/me/favorites` on next visit because `NzLikes.touch → NzLibrary.changed(Favorites)` forces `loadFavorites(force=true)`, `kt:469-474`) while web edits `favTracks` in memory and still re-GETs at next mount. `reference_of(key)` strips a `deezer:`/`youtube:`/`upload:`/`local:` prefix; web `trackRef` is `id||deezer_id` — equal for a library row (UUID); UNSURE for a row key that is already a bare Deezer number in a search result (both send the number).
- **Proven by**: `core:actions` fake-server unit tests only; `real_dislikes.rs` proves the sibling `POST /dislike` is "one request per tap" (COUNT). No real test of `POST /favorite`.

### A5. Read the favourite ids (hearts), at boot and after changes
- **Web**: `lib/actions.js:621-648` `loadFavorites(force)`; `api.favoriteIds` `lib/api.js:927`; called from `App.svelte:448,489,530,587` (session ready), and `loadFavorites(true)` after: Deezer sync (actions.js:70), account import (`MyAccounts.svelte:104`), replace/delete (`replace.js:82`, `ReplaceSheet.svelte:207`, `UnavailableList.svelte:232`, `AutomatchPanel.svelte:91`).
- **Web requests**: `GET /api/me/favorite-ids` (cacheable, shared in-flight, `force` bypasses the single-flight; answer `{ids, disliked}` overlaid with taps made during the read). Errors swallowed.
- **Native**: `Core::favorite_ids` `core:library/mod.rs:901-916` → `GET /api/me/favorite-ids` (User lane) + `seed_liked`; `NzLikes.refresh(core)` at session start (`mobile/android/bridge/.../NzLikes.kt`, once). After a heart/replace the shelf version moves; no forced `/me/favorite-ids` re-read after sync/replace/delete (native instead refetches the lists that were opened, e.g. `afterSync` A20, `deleteDead` re-GETs `/unavailable` + `/me/favorites`, `kt:1145-1180`).
- **Status**: SAME for the boot read. DIFFERENT for the "force after X" triggers (web re-reads ids after sync/account import/replace; native re-reads the list leaf instead or nothing).
- **Proven by**: `live.rs` only (decode). none for sequence.
- Status (2026-12-21, lot offline): **SAME** but for one trigger — replace and delete re-read the ids (06, rows 15 and 18), and so does the end of a Deezer sync (A20). The end of an ACCOUNT IMPORT re-reads them too (2026-12-22, lot offline 2): `Core::import_landed`, contract `settings/accounts-import-landed`, `an_import_that_landed_reads_what_the_web_reads`. Proven by: contracts `trackactions/*`, `the_end_of_a_sync_reads_the_hearts_again`.

### A6. Artistes leaf
- **Web**: `Library.svelte:327-335` `api.swr("/me/artists", cb)` — fired the first time the leaf is shown per mount (`artistsAsked`), `lib/api.js:359-376` swr.
- **Web requests**: `GET /api/me/artists`. `peek` finds nothing (path not cacheable, T4), so no stale paint; response `d.artists`. Error → `LoadFailed` + `retryArtists` (one request). Filter/sort local (`plays` = server order, `name`, `recent` = `starred` desc).
- **Native**: `Core::artists` `core:library/mod.rs:927-939` → `GET /api/me/artists` (User); copy file `store::ARTISTS`; Kotlin `loadArtists` `kt:655-668` `screenFlow`.
- **Status**: SAME request. DIFFERENT: native paints a stored copy first (web paints nothing, cannot); native re-read only when shelf `Artists` changed.
- **Proven by**: `live.rs` (ignored). none.
- Status (2026-12-21, lot z4): **SAME** — ONE `GET /me/artists` (INM after the Home shelf). Proven by: contract `library/open-artists`, `the_artists_leaf_reads_what_the_web_reads`. Residual: the native still paints a stored copy.

### A7. Albums leaf
- Identical to A6 with `GET /api/me/albums` (`Library.svelte:336-343`; `core:library/mod.rs:949-962`; `kt:674-689`). **Status**: SAME request, DIFFERENT caching (native keeps a copy, web does not). **Proven by**: `live.rs` (ignored), none.
- Status (2026-12-21, lot z4): **SAME** — ONE `GET /me/albums`. Proven by: contract `library/open-albums`, `the_albums_leaf_reads_what_the_web_reads`. Residual: same stored copy.

### A8. Follow / unfollow an artist, album, playlist (« Suivre », « Ajouter aux favoris »)
- **Web**: `lib/actions.js:811-824` `toggleEntityFavorite` → `api.favoriteEntity` `lib/api.js:942`: `POST /api/favorite/<kind>` body `{...meta(title,artist,artist_id), ("deezer_id" if /^[0-9]+$/ else "id"): ref, "on": bool}`. No lane, no optimistic list edit; toast; no refetch.
- **Native**: `Core::set_favorite` `core:entity/mod.rs:533-580` → `entity/wire.rs:121-129` → `Api::favorite_entity` `api:endpoints/library.rs:78-103`: same key rule (digits → `deezer_id`), same `meta`, `on`. Patches the cached entity page, NzLibrary shelf bump (Albums/Artists) → next Library visit re-GETs the leaf (A6/A7).
- **Status**: SAME request. **Proven by**: unit tests with fake server only (`entity/mod.rs:1100-1140`). none real.

### A9. Historique — first page
- **Web**: `routes/History.svelte:227-248` `loadFirst`; `api.history` `lib/api.js:431-439`. `PAGE = 50`.
- **Web requests**: `GET /api/history?limit=50[&outcome=listen|skip]` (URLSearchParams order: `before, before_id, limit, outcome, summary`; none of cursor/summary on page 1). Not cacheable (T4), no stale paint, no SWR. Error → LoadFailed « Réessayer » (`retry`).
- **Native**: `Core::history` `core:library/mod.rs:1141-1167`, path `wire::history_path` `core:library/wire.rs:127-154` → `GET /api/history?limit=50[&outcome=x]`; Kotlin `HistoryModel.load` `kt:HistoryModel.kt:140-180` with `screenFlow(cached = service.cached(filter), fresh = page(...))`; first page body stored in `store::HISTORY` per filter (doc line `mod.rs:1125-1131` claims « `apicache.js` refuses `/history` for the same reason » — true that web does not cache it; native nevertheless keeps and paints it).
- **Status**: SAME request (page 1). DIFFERENT: native paints a persisted copy of a personal log (web: « Personal history is never written to localStorage », History.svelte:10-11) → privacy/caching divergence. Limit clamp 1..200 on native only (no effect at 50).
- **Proven by**: `live.rs` (`history(None,None,None,50)`, ignored). none.
- Status (2026-12-21, lot z4): **SAME** — `GET /history?limit=50`. Proven by: contract `library/open-history` (`perf_api.py --history-events 120`), `the_history_leaf_reads_what_the_web_reads`. Residual: the native keeps a copy of page 1.

### A10. Historique — « Charger plus » (next page)
- **Web**: `History.svelte:250-275`. `GET /api/history?before=<next.before>&before_id=<next.before_id>&limit=50[&outcome=x]&summary=0` (this exact param ORDER). Guard `if (!next || loading) return`; dedup by event id; error → `moreError` + « Réessayer » `retry`.
- **Native**: `HistoryModel.loadMore` `kt:190-229` → `history_path`: `?limit=50[&outcome=x]&before=…&before_id=N&summary=0`.
- **Status**: DIFFERENT only in query-parameter ORDER (`limit,outcome,before,before_id,summary` vs `before,before_id,limit,outcome,summary`) and percent-encoding (T6). Semantically identical server-side; not byte-identical. Cursor requires both halves on both sides.
- **Proven by**: none.
- Status (2026-12-21, lot z4): **SAME** — the native query is in the web's order (`before, before_id, limit, outcome, summary=0`). Proven by: contract `library/history-more`, `the_history_next_page_asks_what_the_web_asks`, the `history_path` unit test (the contract sorts query keys; the unit test holds the exact string).

### A11. Historique — change filter (Tout / Écoutes / Sauts)
- **Web**: `History.svelte:276-285` `setFilter`: `events=null`, `loadFirst()` → A9 with `outcome=`. 1 request, no cache.
- **Native**: `HistoryModel.setFilter` `kt:182-188` cancels the in-flight first/more jobs then `load(filter)` → `cached(filter)` paint + A9 request. Skips the request if the same filter is shown and not stale (`kt:143-146`).
- **Status**: SAME request (outcome ids identical `""|listen|skip`). **Proven by**: none.
- Status (2026-12-21, lot z4): **SAME**. Proven by: contract `library/history-filter`, `the_history_filter_asks_what_the_web_asks`.

### A12. Historique — tap an event / a top track
- **Web**: `History.svelte:306-308` `playThenRadio(ev.track)` → `player.playQueue([track],0,{kind:"radio", id, artist})` (0 request at the tap; the player's refill later asks the radio). **Native**: `HistoryModel.play/playTrack` `kt:241-247` `player.play(listOf(row),0,"radio",row.id)`.
- **Status**: UNSURE — belongs to the player/radio inventory (queue refill requests). The `artist` field of the web context (`trackEntityRef`) has no visible native counterpart (`context` is `"radio"`, `row.id`).
- **Proven by**: none for this action.
- Status (2026-12-21, lot offline): **SAME** — 0 requests at the tap on both; the refill's seed carries the title's artist on the phone too, read from the queue's row instead of the context (`player/mod.rs`, `artist_of`).

### A13. Téléchargés leaf (list of device downloads)
- **Web**: `Library.svelte:427-457` `loadOffline` → `offline.js:426` `listDownloads()` = IndexedDB `meta` store only, filtered by owner, sorted by `lastPlayedAt` desc; refreshed (200 ms coalesced) whenever `$downloads` changes. **0 network requests**. Error → « Les téléchargements n'ont pas pu être lus ».
- **Native**: `LibraryModel.refreshDownloaded` `kt:1064-1078` → `OfflineApi::downloads` `core:offline/mod.rs:521-562` (in-memory labels + published set, no SQLite, no network); sorted by `added_at` desc then title; quality/bytes filled only for the visible page via `facts()` (565-590).
- **Status**: SAME on requests (0). DIFFERENT order: web = most recently PLAYED first (`touch` writes `lastPlayedAt` on play, offline.js:445-456); native = most recently ADDED first (no `lastPlayedAt`). A download made by an older/other path whose label was lost shows its id (native) vs a slim track (web).
- **Proven by**: `core:offline/tests.rs` (fake). none real.
- Status (2026-12-21, lot z4): **SAME** (0 requests). Proven by: contract `library/open-downloaded`, `the_downloads_leaf_reads_nothing_like_the_web`. Residual: the sort order (played vs added).

### A14. Téléchargés — « Tout lire »
- Web `Library.svelte:458-460` `player.playQueue(offline,0,{kind:"downloads"})`; native `LibraryModel.playAll(Downloaded)` `kt:636`. 0 requests at the tap both sides. Status: SAME (player inventory covers the plays). Proven by: none.

### A15. Mes fichiers leaf (uploads)
- **Web**: `Library.svelte:463-478` `loadLocal` on first open of the leaf; `api.myLocal` `lib/api.js:926` → `GET /api/me/local` (cacheable T4, SWR-less: plain `req`, offline fallback by T2/T3).
- **Native**: `Core::local` `core:library/mod.rs:971-983` → `GET /api/me/local` (User); copy `store::LOCAL`; `kt:LibraryModel.kt:1035-1062` `loadLocal`: `screenFlow` then — in the SAME job, after the list lands — `cachedUsage()` then `GET /api/upload/usage` (A16).
- **Status**: SAME request; DIFFERENT context (usage ordering, A16).
- **Proven by**: `live.rs` (ignored). none.
- Status (2026-12-21, lot z4): **SAME** — `GET /me/local` then `GET /upload/usage`, on the leaf only, on both apps. Proven by: contract `library/open-local`, `the_files_leaf_reads_what_the_web_reads`.

### A16. Quota bar (`GET /upload/usage`)
- **Web**: `Library.svelte:124-130` `loadUsage()` on EVERY library mount (A1) and after each upload (A17); `GET /api/upload/usage`; uncached; errors → bar hidden.
- **Native**: `Core::upload_usage` `core:library/mod.rs:994-1006` `GET /api/upload/usage` (User), but only when the « Mes fichiers » leaf opens (`kt:1049-1056`), a stored copy paints first.
- **Status**: DIFFERENT (when it is asked: every mount vs only the Local leaf; order vs `/me/local`: web usage-first at mount, native list-then-usage). Same route/params.
- **Proven by**: `live.rs` (ignored). none.
- Status (2026-12-21, lot z4): **SAME** — `GET /upload/usage` after `/me/local`, only on « Mes fichiers » (the quota bar shows only there). Proven by: contract `library/open-local`.

### A17. Importer des fichiers audio (upload)
- **Web**: `Library.svelte:481-506` `onFiles`; `api.upload(files)` `lib/api.js:1057-1074`.
- **Web requests**: ONE `POST /api/upload` multipart, field `files` repeated for each file (all files in a single request), `credentials: include`, no custom headers, **no `X-NS-Background`**, no deadline; 413 → « Fichiers trop volumineux » . After success, sequentially: `GET /api/me/local` (`await loadLocal()`) then `GET /api/upload/usage` (`await loadUsage()`), then `choose("local")`. Toasts: `r.count`, `r.quota_exceeded`, `r.skipped`.
- **Native**: `LibraryImports.upload` `kt:LibraryImports.kt:130-158` loops the picked files; `Core::upload_file` `core:library/mod.rs:1016-1028` → `Api::upload_file`/`upload_form` `api:client.rs:812-935`: **one `POST /api/upload` per file**, multipart field `files`, Bulk lane (≥1 s of quiet before it starts, one at a time, `X-NS-Background: 1`, `Content-Length` known, deadline `len/16 KiB/s` clamp 60 s…2 h), never retried; staged copy + wrapper file on disk. Then `afterUpload` `kt:711-715`: `loadLocal(force)` = `GET /api/me/local` then `GET /api/upload/usage`, then select leaf Local. Cached copies of local/usage are forgotten first.
- **Status**: DIFFERENT — N POSTs vs 1, `X-NS-Background: 1` on native only, native waits behind the Bulk gate, per-file failure causes. Refresh sequence after upload is the SAME (local → usage).
- **Proven by**: none.
- Status (2026-12-21, lot z4): **SAME** — one `POST /upload` per file, in order, no `X-NS-Background`, then `GET /me/local`, then `GET /upload/usage`. Web fixed (per file, each after `whenClear()`, « n / m », per-file toast with cause); native dropped the header (`Api::upload_file_asked`). Proven by: contract `library/upload`, `an_upload_sends_what_the_web_sends` (old core: `X-NS-Background` on both POSTs).

### A18. Indisponibles leaf
- **Web**: `Library.svelte:386-398` `loadGone` on first open of the leaf, `api.unavailableTracks` `lib/api.js:1110` → `GET /api/unavailable` (uncached); re-fetched when `unavailableVersion` moves after a replace (`seenVersion`, 413-417); a resolved title is filtered out locally at once.
- **Native**: `Core::unavailable` `core:library/mod.rs:1110-1129` → `GET /api/unavailable` (User), copy `store::UNAVAILABLE`; `kt:loadUnavailable` 1080-1112; delete flow re-GETs it (`1145-1180`).
- **Status**: SAME request; DIFFERENT caching (native stores a copy). The actions inside the leaf (replace, delete, probe, best-3 stand-ins) are a separate area (`DELETE /track/<id>`, `POST /tracks/delete`, `?best=2`…).
- **Proven by**: `real_replace.rs` (`core.unavailable()` + `delete_track` + probe + archive; COUNT = 1 per action, no sequence).

### A19. « Je n'aime pas » list (web: Réglages → Découverte; native: Library leaf)
- **Web**: `components/DislikedTracks.svelte:22-31` `api.myDislikes` → `GET /api/me/dislikes` (uncached, once on mount, errors → text). Remove: `remove(t)` `35-49` → `toggleDislike(t,{quiet:true})` = `POST /api/dislike {"id": trackRef, "on": false}` through the `dislike:<key>` write lane, row removed locally, put back on refusal; **no re-GET**.
- **Native**: `Core::dislikes` `core:library/mod.rs:1057-1071` `GET /api/me/dislikes` (+ copy); `Core::remove_dislike` `1077-1088` → `api.dislike(ref,false)` = same POST, **no write lane** (not through `patch_and_write`), then `store::forget(DISLIKES)` and Kotlin `removeDislike` `kt:1381-1396` **re-GETs `/me/dislikes`** (`reloadDislikes`), documented as « this port's one deliberate difference ».
- **Status**: DIFFERENT (extra `GET /me/dislikes` after each removal; no per-key lane for this POST; leaf location differs).
- **Proven by**: `real_dislikes.rs` proves `POST /dislike` (via `set_track_dislike`, not `remove_dislike`) + `/discover/mute`, COUNT only.
- Status (2026-12-21, lot offline): **SAME** — « Retirer » takes the row out at the tap, sends ONE `POST /dislike` on the title's own write lane, reads nothing after it and puts the row back if refused; the kept copy loses the title too. The list stays in the Library on the phone (its leaf also carries the menu). Proven by: `library/tests.rs` (one route), JVM `removingADislikeTakesTheRowOutAtOnceAndReadsNothing`, `aRefusedRemovalSaysSoAndPutsTheRowBack`.

### A20. « Synchroniser depuis Deezer » (admin, + menu)
- **Web**: `Library.svelte:553-557,586-589` → `lib/actions.js:44-79` `runDeezerSync`: `POST /api/sync`, then every 3 s `GET /api/sync/status` (up to 5 consecutive failed polls → « état inconnu »), then `invalidatePlaylists()` (debounced `GET /api/me/playlists` after 600 ms) and `await loadFavorites(true)` (`GET /api/me/favorite-ids`). Guarded by the `syncing` store.
- **Native**: `LibraryImports.syncDeezer` `kt:164-198`: `POST /sync` (`Core::deezer_sync_start` `core:library/mod.rs:1031`), 3 s `GET /sync/status` (`1041`); a failed status poll ends the follow-up at the FIRST failure (web tolerates 5). On end: `afterSync` `kt:721-725` → `GET /me/favorites` (if loaded) and `GET /me/playlists` (if loaded) instead of web's `/me/favorite-ids` + debounced playlists.
- **Status**: DIFFERENT (post-sync refresh set; failed-poll tolerance 1 vs 5; no `syncing` global).
- **Proven by**: none.

---------------------------------------------------------------------------------------------------
- Status (2026-12-21, lot offline): **SAME** — five statuses failed in a row end the follow-up, an answer starts the count again; the end reads `/me/favorite-ids`, then the playlists. The phone also re-reads the leaf on screen. No wire contract: a real sync needs Deezer. Proven by: `the_end_of_a_sync_reads_the_hearts_again`, JVM `aSyncSurvivesLostStatusesAndNeverClaimsToBeDone`.

## 2. Device downloads (offline)

Web model: per-track download in the page (`lib/offline.js`), blobs in IndexedDB (or the Android WebView bridge), in-process queue, 4 parallel for sets, lost on reload. Native model: persisted queue of « sets » (`kind:id`) in SQLite (`nz-cache`), one worker thread `nz-bulk` niced +10 draining `Lane::Bulk`, resumes after a kill (`core:offline/mod.rs:1-30`, `off:service.rs`).

### A21. Download one track (« Télécharger » in the track menu)
- **Web**: `lib/trackmenu.js:219,126` → `actions.js:1007-1016` `downloadTrackTo(track, quality=null→$downloadQuality)` → `offline.js:661-732` `downloadTrack`. Skips if `isDownloaded` or in flight.
- **Web requests, in order**: `await whenClear()` (waits while the player/prefetch holds the link, `lib/netyield.js`); then `GET /api/stream/<trackRef>[?q=<QUALITY if not FLAC>]` — id is `trackRef` = row UUID (`id||deezer_id`), header `Range: bytes=N-` only on resume, **no `X-NS-Background`, no `X-NS-Download`** (so the server sees it as a foreground stream) ; body read by `fetchYielding` (offline.js:502-616); then `primeGain(track)` → `POST /api/gains {"ids":[key]}` ONLY if the track carries no numeric `gain` (usually 0 requests); then `GET /api/cover/<trackRef>` for the album cover if not already stored (`cacheCover` offline.js:239-270, foreground, once per distinct cover URL). Toasts « Téléchargement de « t »… » → « disponible hors-ligne » / « Échec du téléchargement » (cause only in the log).
- **Native**: `OfflineApi::add_set("track", id, quality, titleHint, artistHint)` `core:offline/mod.rs:758-870` (no resolve request for a track, `sets.rs:209`) → worker `off:service.rs::step` `1464` → `ApiDownloader::fetch` `off:download.rs:301-455` → `Api::stream_wanted(Lane::Bulk, id, q, None, from)` `api:client.rs:1440` = `GET /api/stream/<deezer/stream id>[?q=<wire>]` with `X-NS-Background: 1` and `X-NS-Download: 1` (+ `Range: bytes=N-` on resume), `Accept-Encoding: identity`; Bulk gate: ≥1 s without User traffic, 1 in flight, body paced at 25 % of the playing stream's throughput (floor 64 kB/s) (`api:lanes.rs`, `core:offline/rate.rs`). No gain request, no cover request.
- **Status**: DIFFERENT — (a) headers: native sends `X-NS-Background` + `X-NS-Download`, web sends neither (web downloads compete as foreground); (b) stream id: native uses the Deezer/stream id (`Resolved::push` `sets.rs:73-76`: `track.deezer_id`), web uses the row UUID; (c) native fetches no gain (A36) and no cover (A35); (d) quality list 4 rungs vs 6 (A22); (e) yield mechanism: web aborts+Range-resumes / trickles 4 KB/s (netyield.js), native waits at the gate and caps by token bucket.
- **Proven by**: none real (`off:tests.rs` fake; `real_*` none).
- Status (2026-12-21, lot z4): **SAME on the wire** — serial `GET /stream/{id}?q=OPUS_320` with `X-NS-Background: 1` and `X-NS-Download: 1` (the web was a foreground play, 4 in parallel; it is now serial, background). Proven by: contract `library/download-playlist` (12 streams, `--audio-all`; ignores `/api/cover/` and `/api/gains`), `a_playlist_download_sends_what_the_web_sends`; web `offline-download-lane.test.mjs` (5 tests, 4 fail on the old `offline.js`). Residual: the stream id is the Deezer id natively and the uuid on the web (both `{id}`; the server resolves both to one row).

### A22. « Télécharger en… » (pick a quality for one track)
- **Web**: `trackmenu.js:222-230` sub-menu `DL_QUALITIES` = FLAC, Opus 320/256/192/128/64 → `downloadTrackTo(track, q.id)` → `?q=OPUS_xxx` (FLAC = no `q`). **Native**: `DownloadButton` quality sheet (`feature/offline/DownloadButton.kt:109-113`, `requalify`, `Offline::requalify_set` `core:offline/mod.rs:663`) offers only `QUALITIES` = FLAC, Opus 320, 128, 64 (`off:settings.rs:41-45`; `QUALITIES` comment in `off:lib.rs` calls it « the one deliberate difference »).
- **Status**: DIFFERENT (Opus 256/192 not offered natively; native adds « Retélécharger en… » for a whole set). **Proven by**: none.
- Status (2026-12-21, lot offline): **SAME** — stale: the phone offers the web's six rungs (`DownloadsModel.QUALITIES`, `menu.rs#DL_QUALITIES`). The desktop too (2026-12-22, lot offline 2): `the_picker_offers_the_webs_six_and_keeps_each`, `an_opus_256_download_plays`.

### A23. Download an album (album page « Télécharger »)
- **Web**: `routes/Album.svelte:92-100` → `actions.js:1030-1058` `downloadTracks(data.tracks)` — tracks already in memory: **0 list requests**; filters `!isDownloaded`; toast « Téléchargement de N titre(s)… »; **4 parallel workers** (`DL_CONCURRENCY = 4`), each = A21 per track; final toast `ok/total`. Not persisted (page close / reload loses the queue).
- **Native**: `DownloadButton(context="album:<id>")` → `add_set("album", id)` → `sets::resolve` `core:offline/sets.rs:158-172`: `GET /api/album/<id>` (User lane, tag `offline`, goes through `Api::get` ⇒ cacheable + stored) = **1 extra request** the page already made; then labels written (one kv statement), set queued; transfers serial on Bulk (A21 per title), persisted, resumable.
- **Status**: DIFFERENT — +1 `GET /album/<id>`; concurrency 1 (native) vs 4 (web); native persists the queue and survives a kill; native failures are 8-step deferred (A33) while web gives up on first error.
- **Proven by**: none.
- Status (2026-12-21, lot z4): **DIFFERENT, narrowed** — an album page's button now resolves from the page's copy (`add_shown_set("album")`, no re-read). Proven by: none — no contract was recorded for an album page.
- Status (2026-12-21, lot offline): **SAME on the wire** — the page's titles, no read, one `POST /gains` (background), then the streams one at a time. Proven by: contract `library/download-album`, `an_album_download_sends_what_the_web_sends`.

### A24. Download a playlist (playlist page « Télécharger »)
- Web `routes/Playlist.svelte:600-607` → `downloadTracks(data.tracks)` (0 list request, 4 parallel). Native `playlist:<id>` → `GET /api/playlist/<id>` (`sets.rs:147-157`, +1 request, User lane, cacheable) then Bulk transfers. Same status/notes as A23: DIFFERENT. Not to be confused with the read-only list's server-archive button (`TrackBrowser.downloadAll` / `playlist/wire.rs`), proven by `real_archive.rs` (COUNT).
- **Proven by**: none.
- Status (2026-12-21, lot z4): **SAME on the wire** — a page's « Télécharger » reads nothing more (old core: +1 `GET /playlist/{id}` with INM); gain priming costs one `POST /gains` per 100 titles on the web. Proven by: contract `library/download-playlist`, `a_playlist_download_sends_what_the_web_sends`. Residual: a card menu still reads the page once on both apps (`downloadEntity` / `addSet`).

### A25. Download an album/playlist from a card's context menu
- **Web**: `lib/trackmenu.js:311-315` → `actions.js:1061-1071` `downloadEntity`: `GET /api/album/<id>` or `GET /api/playlist/<id>` (cached by apicache) then `downloadTracks` (A23). Toast « Téléchargement impossible » on any failure (no cause).
- **Native**: same `add_set` as A23/A24 (1 `GET`). **Status**: SAME for the list read (1 GET) — DIFFERENT for the rest as A23. **Proven by**: none.
- Status (2026-12-21, lot offline): **SAME on the wire** — ONE read of the list, then as A23. Proven by: contract `library/download-card`, `a_card_download_sends_what_the_web_sends`.

### A26. Download every episode of a show (« Tout télécharger »)
- **Web**: `routes/Show.svelte:608-651`: episodes already on screen are downloaded ONE AT A TIME via `downloadTrack(ep, null)`; when the last one on screen is reached and a cursor exists: `GET /api/podcast/<id>?limit=50&cursor=<c>` (lazy, one page ahead, `lib/api.js:658-662`); a failed page read stops with « la suite … n'a pas pu être lue ».
- **Native**: `add_set("show", id)` → `sets::resolve` `core:offline/sets.rs:184-208`: **all pages are read BEFORE anything is queued**: `GET /api/podcast/<id>?limit=100[&cursor=…]` up to `EPISODE_PAGES_MAX = 200` requests (`api:endpoints/podcasts.rs:39-55`), then Bulk transfers.
- **Status**: DIFFERENT (limit 100 vs 50; read-all-first vs lazy; sequential per-episode download on both but native queued up front and persisted).
- **Proven by**: none.
- Status (2026-12-21, lot offline): **DIFFERENT, final** — the phone's queue survives the process, so it needs the whole list and its total before it starts: every page is read first, by 100 (half the web's round trips). A page that fails queues nothing and says so.

### A27. Remove one download (« Retirer le téléchargement », Réglages bin)
- **Web**: `actions.js:1018-1021` `undownloadTrack` / `routes/Settings.svelte:710-714` → `offline.js:734-757` `removeTrack(key)`: IndexedDB delete (+ app storage `nativeRemove`), `downloads` / `downloadsSize` stores, cover garbage collected. **0 requests**, toast « Téléchargement retiré ».
- **Native**: `OfflineApi::remove_download` `core:offline/mod.rs:919-957` (alias-resolved; honest `Invalid` « Ce titre n'est pas téléchargé » if not held) → `worker.drop_track`; file deleted by the worker. 0 requests.
- **Status**: SAME (0 requests). Native also removes it from every set's label list. **Proven by**: none real.

### A28. Remove a whole set (album/playlist downloaded as a set)
- No web equivalent (web has no sets; it removes tracks one by one or « Tout effacer »). Native: `remove_set` `core:offline/mod.rs:879-917`, 0 requests. **Status**: NATIVE-ONLY. **Proven by**: none.

### A29. « Tout effacer » (clear all downloads)
- **Web**: `Settings.svelte:715-721` confirm → `offline.js:760-791` `clearAll` (one IndexedDB transaction, covers GC). 0 requests. **Native**: `remove_all_downloads` `core:offline/mod.rs:959-988` removes every set then every downloaded title through the worker. 0 requests. **Status**: SAME (0 requests). **Proven by**: none.

### A30. Download queue — concurrency, priorities, yielding to the player (rule 1)
- **Web**: concurrency 4 for a set (`actions.js:1026`), 1 at a time for a show; each download first `await whenClear()` (`netyield.js`: the player's element needs the link when `<15 s` buffered, released at `30 s`; the prefetch holds it); in-flight yield: a resumable file (Accept-Ranges+Length) aborts and resumes by `Range` once free, a non-resumable body is read at a 4 KB/s trickle; the Android bridge is told `NSNative.offYield(45 s lease)`. No `X-NS-Background`, so the SERVER does not deprioritise downloads. Cover repair + warm use `X-NS-Background`.
- **Native**: ONE Bulk request in flight (`BULK_MAX_IN_FLIGHT = 1`), starts only after 1 s without User traffic (`BULK_QUIET`), 25 % of the measured stream throughput (min 64 kB/s), `X-NS-Background: 1`, worker thread `nice 10` (`off:service.rs:790`); Prefetch lane = 1 in flight, 250 ms quiet (`api:lanes.rs`). The server sees downloads as background.
- **Status**: DIFFERENT (different mechanism, parallelism 4 vs 1, header present vs absent). No request-level test compares them.
- **Proven by**: `api:lanes.rs` + `off:tests.rs` unit tests (fake). Nothing real.
- Status (2026-12-21, lot z4): **SAME on the wire** — one title at a time on both apps, `X-NS-Background` + `X-NS-Download` on each stream. Proven by: contract `library/download-playlist`, `a_playlist_download_sends_what_the_web_sends`. Residual: the web's Android-bridge download (`nativeDownload`) cannot carry the headers.

### A31. Download the favourites on the device (« Télécharger la liste » on the native Titres leaf)
- Native `DownloadButton("favorites:me")` → `add_set("favorites","me")` → `sets::resolve` `core:offline/sets.rs:173-183`: `GET /api/me/favorites` (User lane, tag `offline`, via `Api::get` = cached + a SECOND copy of the 8 000-row body) then Bulk transfers for every title (A21).
- Web: no device-download of favourites exists (the web button is the server archive, A3).
- **Status**: NATIVE-ONLY (and it replaces A3's behaviour on that button). **Proven by**: none.

### A32. Retry a failed download / pause / resume / re-download at another quality
- Web: none (a failed track toasts once, nothing is kept; `downloadTrack` returns false). Native: `retry`/`retry_all` `core:offline/mod.rs:990-1028` (« Aucun échec à réessayer » when nothing failed), `pause`/`resume` 1031-1043, `requalify_set` 663, `set_prefer_server_quality` 653. No requests of their own (they re-queue Bulk fetches). **Status**: NATIVE-ONLY. **Proven by**: none.

### A33. Resume of a cut download / server-busy handling
- **Web**: `fetchYielding` offline.js:502-616: on a connection drop with bytes already read, waits 1 s / 3 s / 8 s (`RESUME_WAITS`) then for `online` (≤30 s), then re-requests with `Range: bytes=<received>-`; accepts only `206` + `Content-Range` starting at that byte else restarts; 3 resumes (`RESUMES`), earned back after 256 KiB; a failure before the first byte throws at once. A `503` is an ERROR → `downloadTrack` returns false (no retry, no « Retry-After » handling for downloads).
- **Native**: `ApiDownloader::fetch` `off:download.rs:301-455`: cut body kept in `<part>.resume`, next attempt `Range: bytes=<kept>-`, appended only on `206` with `Content-Range` start = offset and the same total, else restart; `Accept-Ranges: bytes` + `Content-Length` required to resume; 15 s stall watchdog (`STALL_TIMEOUT`); a `503`+`Retry-After` / `409 not ready` = « later » (`Outcome::Later`, `classify` 457-): the row goes BEHIND the queue and is asked again after `max(Retry-After,1s)·2^(n-1)` capped at 10 min, 8 deferrals (≈36 min) then a failure with its cause (`service.rs:88-145`); `410` = removed from the set; dead link = pending, worker waits `IDLE_POLL` 2 s.
- **Status**: DIFFERENT — same Range-resume rule and same « bytes must start where we left » check, but waits/limits differ (web 1/3/8 s ×3 vs native stall watchdog + deferrals up to 36 min) and the 503/Retry-After retry exists only natively. **Proven by**: none real.
- Status (2026-12-21, lot z4): **DIFFERENT, narrowed** — the web honours `503/409 + Retry-After` as « later » with the native policy (wait `max(1 s, Retry-After)·2^(n-1)`, capped 10 min, 8 attempts; in a set the title goes to the back of the queue). Proven by: `offline-download-lane.test.mjs` (no wire contract). Residual: the resume waits still differ (web 1/3/8 s vs the native stall watchdog).
- Status (2026-12-21, lot offline): **DIFFERENT, final** — same `Range` rule and same « later » policy; only the waits differ. The web counts three resumes because a page has no worker; the phone's keeps the part on disk and asks again when the link is back.

### A34. Resume after app restart
- Web: `loadOfflineIndex` `offline.js:113-139` rebuilds `downloads/downloadsSize` from IndexedDB `meta` (owner-scoped, legacy-owner claim), `reconcileNative` drops records whose file is gone / files with no record (Android bridge only), `migrateStoredKeys`, `moveDownloadsToApp`; in-flight downloads are lost. 0 requests.
- Native: queue rows `active/pending` survive in `nz-cache` SQLite and are re-driven on start (`Offline::start_session` `core:offline/mod.rs:745-755`); `.part` files are never listed; a record is published by rename after the length is read back. 0 requests at start.
- **Status**: DIFFERENT behaviour (native resumes an unfinished queue; web does not), SAME on requests (0). **Proven by**: none.
- Status (2026-12-21, lot offline): **DIFFERENT, final** — the phone resumes its queue after a restart (0 requests to know it); a web page cannot run once closed. Proven by: `a_kill_mid_download_resumes_without_refetching_finished_titles`.

### A35. Offline cover copy kept with a download
- Web: `offline.js:239-270` `cacheCover` stores a PRIVATE copy (own IndexedDB `covers` row, key = cover URL) per downloaded track so the sleeve still shows in airplane mode; `GET /api/cover/<trackRef>` (foreground when part of a download).
- Native: no cover request in the downloader (`grep cover` in `off:service.rs` = only the 300 MB cap `COVERS_CAP_BYTES`, `off:settings.rs:27`, enforced by `sweep`). Covers come from the general cover cache (`core:core/covers.rs`, `GET /api/cover/<id>` or the dzcdn host on `Lane::User`, LRU 300 MB) which can evict the sleeve of a downloaded title.
- **Status**: MISSING (no cover pinned to a download; request not issued at download time). **Proven by**: none.
- Status (2026-12-21, lot offline): **SAME** — each picture of the titles on the device is kept once, pinned beside the downloads (`filesDir`), out of the cover LRU and of the system's cache clean-up, and given back when no download uses it. Asked on the Bulk lane, 0 requests when a screen already had it. When it is asked is each app's own, so the contracts ignore `/api/cover/`. Proven by: `a_download_keeps_its_sleeve_and_its_loudness`.

### A36. Replay-gain priming at download time
- Web: `offline.js:667-672` → `gaincache.js:primeGains` `POST /api/gains {"ids":[uuid…]}` (≤100 ids, one request, only when the track has no numeric `gain` and none cached, and online).
- Native: none in the downloader; rows carry `gain` from the list payloads. **Status**: MISSING (a track downloaded from a payload without `gain` is stored without it; the player's own gain fetch is the player inventory's). **Proven by**: none.
- Status (2026-12-21, lot offline): **SAME** — one `POST /gains` per 100 titles of a set, kept with the set and applied by the player with no link; a `null` is asked again after 7 days, an episode never. The web now marks it `X-NS-Background` like the download it belongs to, and the phone asks it beside the first title instead of before it (a slow answer holds no audio back). Proven by: contracts `library/download-*`, `a_kept_loudness_is_applied_with_no_request`.

### A37. Cover repair for downloads that lost their art
- Web: `offline.js:290-340` — 20 s after launch (or when `online` returns) `repairMissingCovers`: for each download with no cover row, sequential `GET /api/cover/<id>` with `X-NS-Background: 1`; stops when offline. **Native**: none. **Status**: MISSING. **Proven by**: none.
- Status (2026-12-21, lot offline): **SAME** — 20 s after a launch, and when the link returns, what is missing is asked one at a time on the Bulk lane; a refusal is not asked again in the same process. It is also the upgrade: the downloads of an older build get their sleeves and their loudness, no title is fetched again. Proven by: `the_downloads_of_an_older_build_stay_and_get_their_sleeves`.

### A38. Background « warm » of favourites and playlists for offline browsing
- Web: `actions.js:560-600` `warmPlaylists(list)` after `/me/playlists` loads: after 10 s, ONE at a time, spaced 1.5 s: `GET /api/me/favorites` then `GET /api/playlist/<id>` for the first 25 playlists, each `X-NS-Background: 1` (a `503` → wait 5 s), skipping entries cached < 24 h, `whenClear()` before each, stops offline. Purpose: every list browsable offline.
- Native: none (`nz-api::prefetch_library` exists, `api:endpoints/library.rs:133`, but nothing in `mobile/rust` calls it). Library lists are cached only after they were opened (A2/A6…); playlist pages by `Api::get` when opened.
- **Status**: MISSING. **Proven by**: none.
- Status (2026-12-21, lot offline): **SAME** — stale: `library/life.rs` warms the favourites then 25 playlists (10 s, 1.5 s apart, copies under 24 h skipped, `X-NS-Background`). Proven by: `life.rs` tests, `Bench::wait_warm`.

### A39. Download quality default + « offline only » + play-cache settings
- Web: `stores.js:359` `downloadQuality` persisted `offline.quality` default `OPUS_320`, 6 choices (Settings.svelte:861); `offlineOnlyDownloaded`, `prefetchEnabled`, `playCacheLimit` — localStorage, 0 requests. Native: `off:settings.rs` same keys `offline.quality` (default Opus 320), `offline.onlyDownloaded`, `cache.limit`; stored in `nz-cache` kv + `follow_setting`. 0 requests. **Status**: SAME keys/default, DIFFERENT choice set (4 vs 6). **Proven by**: none.
- Status (2026-12-21, lot offline): **SAME** — see A22 (six rungs on the phone and the desktop, same keys and default).

### A40. Storage usage (what the downloads weigh)
- Web: `downloadsSize` store = sum of IndexedDB `meta.size`, shown « N Mo utilisés sur cet appareil » (`Settings.svelte:874,745,952`), `playCacheSize`; the server-side disk gauge `GET /api/storage` (admin, 120 s deadline, Settings.svelte:654) is a different thing. 0 requests for the device numbers.
- Native: `StorageView` in `OfflineApi::state` `core:offline/mod.rs:326-440`: `downloads_bytes` = snapshot byte sum, `cache_bytes` (play cache), `covers_bytes`, `tracks`, `free_bytes: 0` (always 0 in the view), per-title `facts()` (stat per visible row). 0 requests.
- **Status**: SAME (0 requests); native adds a covers-bytes figure and never reports free space. **Proven by**: none.

### A41. LAN peer downloads
- Native `Offline::configure` `core:offline/mod.rs:284-325` `crate::lan::peer_downloader(...)`: a peer on the local network is asked before the server for a title (still Bulk gates). Web: none. **Status**: NATIVE-ONLY. **Proven by**: `core:lan/tests.rs` (fake peers). none real.

### A42. Pre-archive of the NEXT track on the server (`POST /download why:"prefetch"`)
- Web: `components/Player.svelte:4012` after `ARCHIVE_DELAY`, `api.download([nextRef],"prefetch")`; native: `core:player/mod.rs:3476` `api.download([id],"prefetch")`. Player inventory owns it; listed here because it shares the route with A3. **Status**: SAME route/body (UNSURE for the delay/conditions — player area). **Proven by**: `real_replace.rs` (header comment table; asserts the request count of that POST in-source `player/tests/rules.rs:2461` on the fake bench) — COUNT.

### A43. Folder-capability probe (`OPTIONS`)
- Native: `LibraryModel.probeFolders` `kt:731` → `Core::folders_supported` `core:library/mod.rs:623` → `Api::has_route("/playlist-folders")` = one `OPTIONS` (rule 7, older servers). Web: no such request. **Status**: NATIVE-ONLY. **Proven by**: none.

---------------------------------------------------------------------------------------------------

## 3. Counts

Actions inventoried: **43** (A1–A43). "SAME" = identical request(s) (method, route, params, body fields, lane/priority header, refetch rule), transport table T1–T8 applying to everything; "DIFFERENT" = anything else.

| Status | Count | Actions |
|---|---|---|
| SAME | 35 | A1, A2, A3, A4, A5, A6, A7, A8, A9, A10, A11, A12, A13, A14, A15, A16, A17, A18, A19, A20, A21, A22, A23, A24, A25, A27, A29, A30, A35, A36, A37, A38, A39, A40, A42 (A21/A23/A24/A25/A30 SAME on the wire only) |
| DIFFERENT | 3 | A26, A33, A34 (all final: the phone's choice is better there) |
| NATIVE-ONLY | 5 | A28, A31, A32, A41, A43 |

Real-server proof coverage (lot z4): 11 web contracts (`library/*`) and 10 `wire_library.rs` tests check the request SEQUENCE of A1, A2, A6, A7, A9–A11, A13, A15–A17, A21, A24, A30; before it, 0 of 43 did; 2 have a COUNT on a real server only for a neighbour (A3 via playlists in `real_archive.rs`, A19's `POST /dislike` in `real_dislikes.rs`, A18 in `real_replace.rs`); 8 leaves are only "decode OK" in the ignored `live.rs`.

---------------------------------------------------------------------------------------------------

## 4. Top divergences by risk

As first inventoried; what was decided since is the last Status line of each row.

1. **Device downloads send different requests than the web** (A21/A23/A30/A33): native `GET /stream/<deezer id>` + `X-NS-Background:1` + `X-NS-Download:1`, Bulk-gated, 1 at a time, with a 503/Retry-After deferral queue; web `GET /stream/<row uuid>` with NO background/download header, 4 parallel, no 503 handling, plus the web's per-download `GET /cover/<id>` and conditional `POST /gains` that native never sends. Nothing proves either against a real server.
2. **« Télécharger la liste » on Titres** (A3 vs A31): web = `POST /download {ids, why:"bulk"}` (server pre-archive, filtered `!local && !podcast && source!=youtube`, unchunked); native = device download set of favourites (extra `GET /me/favorites` + N Bulk streams). The web action has no native equivalent on that leaf.
3. **Library mount fan-out** (A1/A16/A5): web = `/me/favorites` + `/me/playlists` + `/upload/usage` on every mount and `/me/favorite-ids` after sync/replace/import; native = one request per opened leaf, re-read only on shelf changes — plus a native-only `OPTIONS` probe (A43). Different counts per screen.
4. **Upload** (A17): web = one multipart `POST /upload` with all files, no priority header; native = one `POST /upload` per file on the Bulk lane with `X-NS-Background:1` and a `len/16 KiB/s` deadline.
5. **Cache/copy semantics** (T2/T3/T4): native paints and keeps stored copies of `/me/artists`, `/me/albums`, `/me/dislikes`, `/unavailable`, `/upload/usage` and `/history` (the web refuses to cache them, and keeps the personal history out of storage on purpose); native library GETs bypass `Api::get`'s offline fallback; 3 vs 4 attempts; 12 s vs 30 s deadlines; 12 s deadline on POSTs where the web has none.
6. Missing web background work: `warmPlaylists` (A38), cover repair (A37), per-download cover pin (A35), gain priming (A36).
7. Smaller: history « Charger plus » query-parameter order (A10), dislike removal re-GET + no write lane (A19), Deezer-sync refresh set and failed-poll tolerance (A20), show download pages (limit 100 read-all-first vs 50 lazy, A26), Téléchargés ordering (A13), 4 vs 6 download qualities (A22/A39).

## 5. UNSURE / not verified
- A4: whether Kotlin always passes the bare UUID as the row key to `set_track_favorite` for rows that came from a search result (web sends `id||deezer_id` of the track object).
- A12/A42: play-from-library and prefetch-archive conditions belong to the player inventory; only the request shape was read here.
- A21/A23: native sends the Deezer number as stream id for Deezer rows (`Resolved::push` uses `track.deezer_id`); the server accepts both, but the paths differ from the web's UUID. Whether uploaded/local rows (deezer_id = UUID per `nz-model/track.rs`) download correctly on native was not exercised.
- No request log of either client was captured; every claim is from code reading (file:line above).

## Constat du lot 1 (2026-12-21) — à traiter dans ce lot

**Défaut des deux côtés, web d'abord.** Chaque montage de la Bibliothèque web relit `GET /me/favorites`
et `GET /upload/usage`, quel que soit l'onglet ouvert (`Library.svelte:421-425`), y compris en y
revenant après la suppression d'une playlist. Le commentaire du SPA lui-même (`actions.js:664`) dit
que `/me/favorites` coûte au serveur deux allers-retours Deezer : sur un lien mobile lent, c'est le
coût de la règle 3, payé à chaque visite. Les deux lectures partent dans le même tick et arrivent
dans un ordre ou l'autre (1 fois sur 4). Le contrat `playlists/delete` les ignore pour cette raison
(elles sont le coût d'« ouvrir la Bibliothèque », pas de la suppression) ; le contrat
`library/open` de ce lot doit trancher : ne lire que ce que l'onglet montre, et le natif suit.

**Corrigé côté web (lot 1, à la demande du propriétaire).** Les deux lectures suivent la règle que
la liste des playlists suit déjà (`PLAYLIST_FOCUS_AGE`) : une copie de moins d'une minute est la
vérité (`FAVORITES_FRESH_AGE`, `USAGE_FRESH_AGE` dans `actions.js`) ; un cœur la corrige sur place,
un envoi de fichiers relit le quota à l'instant. Prouvé par le contrat `library/revisit` (revenir
d'une playlist à la Bibliothèque) : 2 requêtes avec l'ancien SPA, 0 avec le nouveau. Le natif ne
lit déjà que la feuille ouverte (ligne 1) ; son contrat est pour ce lot.
