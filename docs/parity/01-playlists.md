# Parity inventory 01 — playlists (web `webapp/src` ↔ native `mobile/rust` + Kotlin orchestration)

READ-ONLY inventory. Nothing fixed. Abbreviations:
- **W** = web. **N** = native. `api.js` = `webapp/src/lib/api.js`; `actions.js` = `webapp/src/lib/actions.js`; `Pl.svelte` = `webapp/src/routes/Playlist.svelte`.
- `nz-api/pl` = `desktop/crates/nz-api/src/endpoints/playlists.rs`; `core/pl` = `mobile/rust/crates/nz-core/src/playlist/{mod,wire}.rs`; `PlModel` = `mobile/android/feature/playlist/.../PlaylistModel.kt`; `LibModel` = `mobile/android/feature/library/.../LibraryModel.kt`.
- Kotlin orchestration is counted as "native backend" because it decides WHEN/HOW MANY requests the core sends (debounce, enqueue, refresh after write, probe loop).

## 0. Transport-level facts that apply to every row (read once)

| Aspect | Web (`api.js#req`) | Native (`nz-api/client.rs`) | Verdict |
|---|---|---|---|
| Wire shape of typed routes (method, path, JSON field names) | `api.js:947-1028` | `nz-api/pl` mirrors them one-to-one (checked route by route) | SAME |
| GET retry | up to 4 attempts (attempt 0..3) on network error AND on 502/503/504, backoff `min(400·2^n,6000)+rand(250)`; not for background, not when hard-offline, not after a timeout | `MAX_GET_ATTEMPTS = 3` total attempts (User lane, only when started online), same backoff, transient = Offline or 502..504 (`client.rs:1565-1620`, `error.rs:255-262`) | DIFFERENT (3 vs 4 attempts) |
| Mutation retry | none | none | SAME |
| GET deadline | 30 s no-copy / serve the cached copy after 8 s and finish the request in background (`api.js:46-52,152-170`) | single `ANSWER_TIMEOUT = 12 s`, no "serve copy after 8 s" (`client.rs:194`) | DIFFERENT |
| Offline cache of GETs | IndexedDB, same prefix list (`/me/playlists`, `/playlist/`, …; version probe excluded) (`apicache.js:51-91`); stale-while-revalidate via `api.swr` | same prefix list (`cache_trait.rs:41-76`), used by typed `get_value`. BUT `Api::bytes` (used by `library_playlists`, `menu_playlists`, `read_version`, `read_list_file`) does NOT touch that cache; those screens keep their own on-disk copies (`library::store`, `actions::store`) | DIFFERENT mechanism, same intent |
| Priority header | `X-NS-Background: 1` only on the warm (`actions.js:536`) | sent for every `Prefetch`/`Bulk` lane request (`client.rs:1641`) | N sends it where W does not (see rows 22, 52) |
| Body on body-less DELETEs | none (`deleteFolder`, `deletePlaylist` w/o version, `revokePlaylistShare`) | JSON `{}` body + `Content-Type: application/json` (`nz-api/pl:62-70,98-107,257-262`) | DIFFERENT (harmless if server uses `get_json(silent=True)`; UNSURE, not checked server-side) |
| Redirects | browser | manual, same-origin cleartext only | n/a |

## 1. Action inventory

Row format: **Action** — W entry | W requests | N function/requests | **Status** | **Proven by**.

### A. The list of my playlists

**1. Open Bibliothèque → Playlists (list)**
- W: `Library.svelte:421-425` `onMount → loadMyFavorites(); userPlaylists(); loadUsage()` ⇒ `GET /api/me/favorites`, `GET /api/me/playlists` (via `userPlaylists`, `actions.js:93-120`, shared in-flight, skipped when the `playlists` store is already filled), `GET /api/upload/usage`, whatever the tab. Cacheable (`/me/playlists` prefix), served from IndexedDB when offline/slow. After success: store `playlists`+`playlistFolders` set, then `warmPlaylists(list)` (row 4).
- N: `Core::library_playlists` (`library/mod.rs:605`) → `GET /me/playlists` on `Lane::User` through `Api::bytes`, kept in `library::store`. `cached_library_playlists` paints first (0 req). `LibModel.load/selectLeaf` (`LibraryModel.kt:469-495`): **one leaf = one request**, reads only the opened leaf; re-reads only when `NzLibrary.version(Playlists)` moved.
- Status (2026-12-21): **SAME for the playlist list** — `library_playlists()` is now the web's `userPlaylists(false)` (`library/life.rs`: one memo per account, one shared in-flight request, a pending invalidation served at once by the next read with ONE GET, then the warm of row 4). Still **DIFFERENT** on the mount: W also reads `/me/favorites` and `/upload/usage` whatever the tab (the phone reads only the opened leaf — lot 4).
- Proven by: ``nz-core/tests/wire_playlists.rs::create_then_the_library_read_is_still_one_get`, `open_sends_what_the_web_sends` (method, route, query, body keys, headers, order against `webapp/test/wire/contracts/playlists/*.json`); `real_playlists.rs` count 1 for the cold shelf.
- Status (2026-12-21, lot z4): **SAME for the mount** — the web mount keeps `userPlaylists()` only; `/me/favorites` runs only when Titres is open and `/upload/usage` only on « Mes fichiers »; the phone reads only the opened leaf. Proven by: contracts `library/open-*`, `library/revisit` (see 02 A1).

**2. Refresh of the list when the tab regains focus**
- W: `actions.js:149-167` `refreshPlaylistsIfStale` on `focus`/`visibilitychange`: `GET /me/playlists` at most every 60 s, never offline/hidden/in flight.
- N: none (only `afterSync()` and shelf stamps, `LibraryModel.kt:717-722`, `486-490`).
- Status (2026-12-21): **SAME** — `Core::refresh_playlists_if_stale()` (exported as `NzCore.refreshPlaylistsIfStale`) applies the web's rule (a memo, none in flight, last read ≥60 s ago, online) and is called from `ForegroundWatcher.onStart` (Kotlin, not compiled in this lot). Proven by: `nz-core/src/library/life.rs::tests::the_focus_refresh_keeps_the_webs_sixty_seconds` (0 request before a read, 0 under 60 s, 0 sockets offline, 1 GET past 60 s); no wire contract (the web recorder does not record a focus).

**3. Refetch of `/me/playlists` after any playlist mutation (invalidatePlaylists)**
- W: after addTrack/remove/edit/delete/leave/create/import-save/sync: `invalidatePlaylists()` → `GET /me/playlists` 600 ms later, debounced (`actions.js:137-147`; call sites `Pl.svelte:641,730,771,757,572,…`, `actions.js:912,958`, `Import.svelte:onSaved`).
- N: no request. `NzLibrary.after(NzShelf.Playlists){…}` only bumps a counter for `saveAppend/saveCut/edit/delete/leave` and picker create/add (`PlaylistPorts.kt:218-232`, `TrackActionsPorts.kt:118`); the Library re-reads on next open. `saveOrder` bumps nothing (W does not refetch for reorder either). **Import save does not bump the shelf at all** (`ImportScreen.kt:707-710`, `NZPlaylistService.importSave` has no `after`).
- Status (2026-12-21): **SAME** — the core now invalidates after exactly the web's writes (create, picker add incl. 409, append/« Tout ajouter », rename, remove, delete, leave, import save, track replace/delete, Deezer sync end) and refreshes with ONE `GET /me/playlists` 600 ms after the last one (debounced); reorder and folder writes patch the memo instead, as the web's store. Proven by: ``nz-core/tests/wire_playlists.rs::create_sends_what_the_web_sends`, `add_track_sends_what_the_web_sends`, `rename_sends_what_the_web_sends`, `remove_track_sends_what_the_web_sends`, `delete_sends_what_the_web_sends` (each ends with the debounced GET), `reorder_sends_what_the_web_sends` (no GET).

**4. Background warm of playlists for offline (`warmPlaylists`)**
- W: after row 1: 10 s later, for `/me/favorites` + first 25 playlists, skipping entries <24 h old: `await whenClear()` then `GET /playlist/<id>` with **`X-NS-Background: 1`**, 1.5 s gap (5 s on 503) (`actions.js:560-617`).
- N: nothing. `Api::prefetch_library` exists (`endpoints/library.rs:133`) but has no caller in `mobile/`.
- Status (2026-12-21): **SAME** — `library/life.rs::warm`: 10 s after the first list, `/me/favorites` then the first 25 `/playlist/<id>`, skipping copies younger than 24 h, Bulk lane (`X-NS-Background: 1`, waits for 1 s of User quiet), 1.5 s gap (5 s after a 503), stops on an account change or a dead link. Residual: the Bulk lane retries a 503 once after `Retry-After`; the web's warm does not retry. Proven by: every ``nz-core/tests/wire_playlists.rs::*` test waits for the warm on the wire log (`common::Bench::wait_warm`) before its mark; `open_sends_what_the_web_sends` proves the warmed page is revalidated (`If-None-Match`).

**5. Open a playlist page**
- W: `Pl.svelte:450` `api.swr("/playlist/"+id)` → cached copy first (IndexedDB), then `GET /api/playlist/<id>` (User, cacheable, 4 attempts). Edits wait for the fresh copy (`readyPromise`, `Pl.svelte:104-122,178`). After the fresh paint: recommendations (row 6) if `editable && CAN_KEEP`.
- N: `Core::cached_playlist` (0 req) then `Core::playlist` → `wire::read_page` → `GET /playlist/<id>` User lane via typed get (`playlist/mod.rs:1019-1044`, `wire.rs:150`). Kotlin `PlModel.load` (`screenFlow`).
- Status: **SAME** for the requests (page GET with `If-None-Match` once warmed, then `recommendations?limit=12`). **DIFFERENT** behaviour: N edits are NOT gated on the fresh copy (see row 26).
- Proven by: ``nz-core/tests/wire_playlists.rs::open_sends_what_the_web_sends` (failed on the old core: no warm, so no `If-None-Match`); `real_playlists.rs` count 1.

**6. Recommendations at the bottom of a playlist**
- W: `Pl.svelte:473-530` `GET /playlist/<id>/recommendations?limit=12` once per playlist **per session** (`recsCache` module Map; `recsInflight` dedupe; cache dropped only by `forgetRecommendations` after an add/remove). Only if `editable && CAN_KEEP`. Cacheable (`/playlist/` prefix). Failure ⇒ "failed", retry button.
- N: `Core::playlist_recommendations` (`mod.rs:1047`) → same route, same limit (clamp 1..20); `PlModel.loadRecommendations` (`PlaylistModel.kt:633-662`) called after every non-stale `Ready` (guarded only by `recs` Ready/Loading), state is per `PlaylistModel` instance.
- Status (2026-12-21, lot 1b): **SAME** — `Core::playlist_recommendations` keeps the web's session memo in the core (`playlist/mod.rs`, `RECS`: one answer per account × playlist, a second open while one flies joins it, an answer that landed after an add/remove is not kept, 64 playlists at most); `playlist_append`/`playlist_cut` drop it (`forgetRecommendations`); a failure is never kept. Contracts: `reopen` = 1 request (`GET /playlist/{id}` INM — before: 2, the suggestions again), `reopen-after-remove` = 2 (the page + the suggestions).
- Proven by: `wire_playlists.rs::a_reopen_does_not_ask_the_suggestions_again_like_the_web` (fails on the old core: it re-sent `GET …/recommendations?limit=12`), `a_reopen_after_a_remove_asks_the_suggestions_again_like_the_web`; unit `the_suggestions_are_asked_once_per_playlist_until_an_edit` (1 GET for two opens, +1 after a remove, +1 after an add; fails on the old core).

**7. Add ONE suggestion (+) / 8. « Tout ajouter »**
- W: `Pl.svelte:533-582` → `POST /playlist/<id>/tracks {tracks:[ref], version}` (or `batch.map(trackRef)`), serialized in the FIFO `enqueue`; on success `invalidatePlaylists()` (row 3) and `forgetRecommendations`; on failure `refusalPlan` (row 25).
- N: `PlModel.addRecommendation/addAllRecommendations` → `freshen` (row 27) → `playlist_append` (memory) → `playlist_save_append` → `POST /playlist/<id>/tracks {tracks, version}` (`wire.rs:378`, version = in-memory `state.version()`).
- Status: **SAME** (route, body fields, one request for « Tout ajouter »). Differences only in the surrounding rows 3/25/26/27.
- Proven by: `real_playlists.rs:178-198` count 1 for an append (no body/sequence check); `a_remove…`/`two_adds_in_flight_are_both_sent` unit tests on fakes.

**9. Create a playlist (Bibliothèque « Nouvelle playlist »)**
- W: `Library.svelte:561-571` `POST /api/playlists {title, tracks:[], folder:null}` then `upsertPlaylistLocal`, `GET /me/playlists` (immediate `userPlaylists(true)`), then navigate to the playlist (which does `GET /playlist/<id>`).
- N: `LibModel.newPlaylist` (`LibraryModel.kt:753-766`) → `Screens.createPlaylistFrom(title, [])` → `Core::create_playlist` → `POST /playlists {title, tracks:[], folder:null}` (`actions/wire.rs:116`, `nz-api/pl:36-44`), then `service.tree()` = `GET /me/playlists`; the shell opens the playlist.
- Status: **SAME** (2 requests, same order). Proven by: `real_playlists.rs:57-76` count 1 for the POST; the follow-up GET not asserted.

**10. Create a playlist inside a folder (« Nouvelle playlist ici »)**
- W: `Library.svelte:217-240` `POST /playlists {title, tracks:[], folder:<folderId>}`, `upsertPlaylistLocal`, `invalidatePlaylists()` (debounced), push.
- N: no entry (`grep` finds none); `Core::create_playlist` hard-codes `folder = None`.
- Status (2026-12-21, lot 1d): **SAME** — folder ⋯ → « Nouvelle playlist ici » (first entry, as `sectionMenu`) → `LibraryModel.newPlaylistIn` → `Core::create_playlist_in` (FFI `Screens.createPlaylistIn`): ONE `POST /playlists {title, tracks: [], folder}`, the card upserted first in the folder (`upsertPlaylistLocal`), the page opened, and the core's debounced `GET /me/playlists` 600 ms later — no read in between. Proven by: `wire_playlists.rs::a_playlist_made_in_a_folder_sends_what_the_web_sends` (contract `playlists/folder-new-playlist`, 4 requests; fails when the list is read right after the create: GET `/me/playlists` 2nd instead of last), unit `library::tests::a_playlist_made_in_a_folder_lands_in_it_like_the_web`; JVM `LibraryModelTest.aPlaylistMadeInAFolderOpensWithoutARead`.

**11. Create from the picker with a track / 12. Save the queue as a playlist**
- W: `PlaylistPicker.svelte:205-215` → `createPlaylistFrom(title,[trackRef])` / `saveQueueAsPlaylist(title, refs)` → `POST /playlists {title, tracks:[refs…], folder:null}`; `upsertPlaylistLocal`; `lastPlaylist` set; `invalidatePlaylists()` (debounced GET /me/playlists).
- N: `TrackActionsModel.createPlaylist/saveQueue` (`TrackActionsModel.kt:641-695`) → `Core::create_playlist(title, keys)` → same POST with `references(keys)` (`reference_of`: bare id, same as `trackRef`); `NzLibrary.after(Playlists)`. No GET /me/playlists.
- Status: **SAME** request; **DIFFERENT** refresh (row 3). Proven by: `real_playlists.rs:140` count 1 (create with 3 titles); queue mode not in a real test.

**13. Open the « Ajouter à une playlist » picker (list of targets)**
- W: `PlaylistPicker.svelte:125` `userPlaylists(false)` → **0 requests** when the `playlists` store is filled (it is, from boot/sidebar + focus refresh), else one `GET /me/playlists`.
- N: `TrackActionsModel.readPicker` (`:548-583`) → `cachedPlaylists()` (disk, 0 req) then `Core::menu_playlists` → **always** `GET /me/playlists` (User, via `Api::bytes`) on every opening.
- Status (2026-12-21): **SAME** — `menu_playlists` reads the library's memo (`userPlaylists(false)`): 0 requests once the list was read, one GET cold. Proven by: ``nz-core/tests/wire_playlists.rs::add_track_sends_what_the_web_sends` (failed on the old core: a GET before the POST); `real_playlists.rs` picker count changed 1 → 0 (the web's number).

**14. Add a track to a playlist (tick in picker / « Ajouter à "X" » shortcut)**
- W: `actions.js:903-940` `addTrackToPlaylist` → toast + optimistic count at once, `POST /playlist/<id>/tracks {tracks:[String(trackId)]}` **without `version`** (picker never sends one, §8.5), then `invalidatePlaylists()`. On 409: toast with « Réessayer ». On failure: toast with « Réessayer » (retry without version).
- N: `TrackActionsModel.addToPlaylist` → `Core::add_to_playlist` (`actions/mod.rs:384-418`) → `POST …/tracks {tracks:[ref]}` no version (`actions/wire.rs:84-96`). 403/404 ⇒ forgets `last_playlist`. Toast after answer (not optimistic), sheet closes on success.
- Status (2026-12-21): **SAME** requests (POST without `version`, then the debounced GET of row 3). DIFFERENT: toast after rather than before the answer (UI only).
- Proven by: ``nz-core/tests/wire_playlists.rs::add_track_sends_what_the_web_sends` (body keys `[tracks]`).

**15. « Ajouter des titres » sheet (search then add) on an editable playlist**
- W: `AddTracksSheet.svelte:30-60` 280 ms debounce, `GET /api/search?q=<term>` (any length ≥1) ; each tap on a row calls `onadd(track)` ⇒ **one `POST /playlist/<id>/tracks {tracks:[ref], version}` per picked title** (`Pl.svelte:748-765` `onAdded`), each through `enqueue`, each followed by `invalidatePlaylists()`.
- N: `PlModel.openAddTracks/onAddTerm/searchTracks` (`PlaylistModel.kt:960-1040`): 250 ms debounce, term ≥2 chars, `Screens.search(term, LIBRARY, false)` = `GET /search?q=` (the search module keeps its own snapshot file). `addChosen(rows)` ⇒ **ONE** `POST …/tracks {tracks:[refs…], version}` for all picks.
- Status (2026-12-21, lot 1c): **SAME — the NATIVE was changed, the web is right.** The native sheet was a multi-select behind « Ajouter » (one batch POST). For a phone on a slow link the web's grammar wins: a tap IS the add (the row ticks at once, `AddTracksSheet.svelte#add`), so dismissing the sheet or losing the link mid-way never drops picks the person thinks are saved; each add is one tiny request (`{tracks:[ref], version}`, ~100 B) serialized on the write lane, and at human pace (search, read, tap — seconds apart) taps rarely queue behind one another, so a batch saves almost nothing while costing an extra tap and an all-or-nothing failure; the list's refresh after them is ONE debounced GET either way (row 3). The established players add per tap too (Spotify's « Ajouter à cette playlist » search, Apple Music's « Ajouter de la musique »: from knowledge, not re-fetched for this lot). Native now: `PlaylistModel.addFromSheet(row)` (one `addTracks(listOf(row))` per tap, ticked at once, un-ticked on a refusal, a second tap on a ticked row sends nothing), the sheet stays open, the « Annuler / Ajouter » row is gone; debounce 280 ms (`ADD_DEBOUNCE_MS`). Contract `add-tracks-sheet` (`perf_api.py --audio-all`: the search finds only what is on disk) = `GET /search?q=<term>`, `POST /playlist/{id}/tracks {tracks,version}`, `GET /me/playlists` INM. Residual: a ONE-letter term is still not searched natively (`nz-core` `search::MIN_TERM = 2`, the search area's own row in `03-search-browse-home.md`, lot 5); the web searches from 1.
- Proven by: `wire_playlists.rs::each_tap_in_the_add_sheet_is_one_post_like_the_web` (the core's calls in the Kotlin order; passes on the old core too: the change was Kotlin's); JVM `PlaylistModelTest.each_tap_in_the_add_sheet_is_one_add_like_the_web` (2 taps = 2 appends, 280 ms, sheet open), `a_refused_add_from_the_sheet_unticks_the_row` (compiled and run only by CI: no Gradle here).

**16. Duplicate check**
- W: none server-side. `AddTracksSheet` shows « déjà dans la playlist » from the local `existingIds` set (0 req). Picker never checks membership ("checked box = what THIS opening added").
- N: `AddState.existing` built from the open page (0 req) (`PlaylistModel.kt:960-985`).
- Status: **SAME** (0 requests). Proven by: none.

**17. Rename / edit description (« Renommer »)**
- W: `Pl.svelte:626-657` optimistic, then `PATCH /playlist/<id> {title, description, version}` through `enqueue` (waits for fresh copy, runs after earlier writes). 400 ⇒ « Nom ou description invalide ». Success: `adoptVersion`, `upsertPlaylistLocal`, `invalidatePlaylists()`.
- N: `PlModel.saveMeta` (`:472-499`) → `freshen` → `enqueue` → `Core::playlist_edit` → `PATCH /playlist/<id> {title, description, version}` (`wire.rs:413-440`; both fields always sent by Kotlin, trimmed). 409 ⇒ one `GET /playlist/<id>` resync. Failure ⇒ restore previous name + toast « Réessayer ».
- Status (2026-12-21): **SAME** body fields/route and the debounced refresh. DIFFERENT: not gated on fresh copy (row 26); local length validation 256 (`TEXT_MAX`) before the request (W only `maxlength=256`).
- Cover edit: **no cover editing exists on the web** (only `title`, `description` are PATCHed from the UI; `api.editPlaylist` is called only at `Pl.svelte:639`) ⇒ nothing to compare.
- Proven by: ``nz-core/tests/wire_playlists.rs::rename_sends_what_the_web_sends`; `real_playlists.rs` server state.

**18. Reorder tracks (drag / up-down)**
- W: `Pl.svelte:667-707` rows move now; **debounce 400 ms coalescing** (`orderTimer`), flushed on leave/« Terminé »/before a remove; ONE `PUT /playlist/<id>/order {tracks:[trackRef…], version}` through `enqueue`. 409 ⇒ drop queue + `GET /playlist/<id>` (content scope). No `invalidatePlaylists()`.
- N: `PlModel.move` (`:536-557`) → `Core::playlist_move` (memory) → `armOrderSave` 400 ms (`ORDER_DEBOUNCE_MS`) → `enqueue{saveOrder}` → `Core::playlist_save_order` → `PUT /playlist/<id>/order {tracks:[row.id…], version}` (`wire.rs:361`). 409 ⇒ `resync` (one `GET /playlist/<id>` or members) with the cause.
- Status: **SAME** (route, body, debounce, one PUT).  
- Proven by: ``nz-core/tests/wire_playlists.rs::reorder_sends_what_the_web_sends` (one PUT `{tracks, version}`, no `/me/playlists`); `real_playlists.rs` server state.

**19. Remove a track (edit mode)**
- W: `Pl.svelte:709-735` removes row, `queueOrder()` first (pending reorder flushed BEFORE), then `DELETE /playlist/<id>/tracks {indexes:[index], version}` via `enqueue`; ledger tracks confirmed order; success: `invalidatePlaylists()`.
- N: `PlModel.removeAt` (`:576-602`) → `Core::playlist_cut` (memory) → `enqueue{saveCut}` → `Core::playlist_save_cut` → `DELETE …/tracks {indexes:[i], version}` (`wire.rs:395`). Does NOT call `flushOrder()` first (W calls `queueOrder()` first) — the lane is FIFO but a drag still in its 400 ms window is sent AFTER the delete: UNSURE whether `armOrderSave`'s later `saveOrder` then sends the order of the post-delete rows (it re-reads `state.rows()` at send time, so the order is consistent but the index was resolved by the server against the pre-reorder order ⇒ possible wrong-row delete). **RISK, needs a test.**
- Status (2026-12-21, lot 1c): **SAME**. The risk was real: measured on the old core, a remove tapped inside a drag's 400 ms sent `DELETE` FIRST (on the server's old order: the server removed the title the person had NOT tapped), then the `PUT` of the post-cut rows. The rule now lives in the core: `playlist_move` marks the order unsent (`Playlist.unsaved_order`); `playlist_cut` takes it WITH the cut (the rows as the person saw them, captured at the tap, never at send time — the web's `queueOrder()` reasoning); `playlist_save_cut` sends that order's `PUT` before its `DELETE`; a later `playlist_save_order` with nothing moved sends nothing. A fresh read that lands meanwhile replays the order then the cut, or drops both unsent when the titles changed (`Dead::Moved`). Kotlin's `removeAt` cancels the armed order save (the core already took it). Contract `reorder-then-remove` = `PUT …/order {tracks,version}`, `DELETE …/tracks {indexes,version}`, `GET /me/playlists` INM (old native: DELETE, PUT, GET).
- Proven by: `wire_playlists.rs::a_remove_during_a_reorder_sends_the_order_first_like_the_web` (the wire order AND the server's list: the tapped title is the one gone; fails on the old core with `DELETE` before `PUT`); unit `a_remove_during_a_pending_move_sends_the_order_first` (fails on the old core: 0 PUT); `remove_track_sends_what_the_web_sends` (no pending reorder).

**20. Delete a playlist**
- W: `Pl.svelte:767-787` confirm; `DELETE /playlist/<id>` (NO version, no body); `removePlaylistLocal`, `invalidatePlaylists()`; 404 ⇒ treated as gone.
- N: `PlModel.delete` → `Core::playlist_delete` → `DELETE /playlist/<id>` with `{}` body, no version (`wire.rs:442`, `nz-api/pl:63`); 404 ⇒ leaves; `NzLibrary.after(Playlists)`.
- Status (2026-12-21): **SAME** (body-less DELETE since lot 0, then the debounced GET). Proven by: ``nz-core/tests/wire_playlists.rs::delete_sends_what_the_web_sends`.

**21. Favourite a playlist (heart on a read-only/shared playlist page)**
- W: `Pl.svelte:613-616` `POST /favorite/playlist {id|deezer_id, on, title…}` via `toggleEntityFavorite`.
- N: core has `set_entity_favorite` (`nz-core/src/entity/wire.rs:127`) but `PlaylistEntry.kt` never passes `PlaylistActions.toggleFavorite` (default `null`, `PlaylistScreen.kt:210,422`) ⇒ heart not shown on the playlist page.
- Status (2026-12-21, lot 1d): **SAME** — the heart shows when `!editable` (`PlaylistScreen.ActionLine`, wired by `PlaylistEntry`); `PlaylistModel.toggleFavorite` (optimistic on `writeScope`, rollback + « Échec de la mise à jour : … » + « Réessayer », the web's « Ajouté/Retiré de vos favoris ») → `Core::set_playlist_favorite` (FFI `playlistSetFavorite`): ONE `POST /favorite/playlist {title, id|deezer_id, on}`, nothing re-read. Proven by: `wire_playlists.rs::the_heart_of_a_read_only_playlist_sends_what_the_web_sends` (contract `playlists/favorite`, seed `--member-playlist --member-role viewer --plain-bench`; the old core refused kind `playlist` and sent nothing); JVM `PlaylistModelTest.the_heart_of_a_read_only_playlist_flips_at_once_and_writes_once`, `a_refused_heart_flips_back_with_its_cause`, `an_editable_playlist_sends_no_heart`. Native is optimistic (rule 4), the web waits for the answer: same request.

**22. Live version probe of a collaborative playlist**
- W: `Pl.svelte:252-338` only when `members.length > 1`: `GET /playlist/<id>/version` every 30 s while visible, again on focus/visibility if last probe ≥10 s, never while saving/dragging. Plain User request (no background header), not cacheable.
- N: `PlModel.startProbing/probe` (`PlaylistModel.kt:297-351`) same cadence; `Core::playlist_version` → `wire::read_version` = `Api::bytes(Lane::Bulk, "/playlist/<id>/version")` ⇒ **`X-NS-Background: 1`**, waits for 1 s of User quiet, may get 503 « busy » (retry once on `Retry-After`).
- Status (2026-12-21, lot 1b): **SAME on the wire — the WEB was changed.** Rule 1 decides: the probe is a periodic check nobody tapped and nobody waits for, so it is (c)-class work and must yield to the track playing and its preload; the server's `_admit_by_priority` (`webui/__init__.py`) is the mechanism for that. `api.js#playlistVersion` now sends `X-NS-Background: 1`, like the native `Lane::Bulk`. Contract `version-probe` = `GET /playlist/{id}/version` with `X-NS-Background: 1` (before: no header on the web). Residual, not a wire difference: the native Bulk lane holds one request at a time, so a probe can wait behind an offline download on the device; it retries once on a `503` + `Retry-After` (the web's background request does not retry). The members-moved and `404` branches are unchanged (screen-side).
- Proven by: `wire_playlists.rs::the_version_probe_is_background_like_the_web` (passes on the old core too: the change was the web's); unit `the_version_probe_is_one_read_and_sees_a_bump`.

**23. Content changed → reload (probe saw it / « Modifiée par … actualiser »)**
- W: `pullFresh()` = `GET /playlist/<id>` (shared in-flight); pill when editing/busy.
- N: `PlModel.load()` ⇒ `GET /playlist/<id>`. Status: **SAME**. Proven by: none (real).

### B. Failure and concurrency handling of writes

**24. 409 conflict**
- W: drop queue (epoch), toast `conflictNotice`, ONE `GET /playlist/<id>` (scope content) or `GET /playlist/<id>/members` (scope members), no replay (`Pl.svelte:155-168`, `resyncOnce`).
- N: `wire::Failure.conflict` → `resync` one GET of the scope, queued writes `abandon`ed (`playlist/mod.rs#write_failed`). **SAME**. Contract `remove-conflict`: `DELETE …/tracks {indexes,version}`, then ONE `GET /playlist/{id}` (INM), no replay.
- Proven by: `wire_playlists.rs::a_conflicting_remove_rereads_once_like_the_web` (real server; the other device is a raw client).

**25. 403 / 404 / 5xx / network on a write**
- W (`Pl.svelte:170-250`, `playlistledger.js#refusalPlan`): 403 ⇒ rollback + `GET /playlist/<id>/members` + toast; 404 ⇒ `removePlaylistLocal`, `invalidatePlaylists()` (GET /me/playlists), toast, navigate /library; offline ⇒ rollback, no GET; any other (5xx/429/502) ⇒ rollback to confirmed ledger + ONE `GET /playlist/<id>` (the write may have landed).
- N (2026-12-21, lot 1b): `refusalPlan` ported into the core (`playlist/mod.rs#refused`, `Refusal::of`) for the remove, the add, the rename and the reorder: `403` ⇒ restore the confirmed rows + ONE `GET /playlist/{id}/members`; `404` ⇒ the playlist leaves the device's list (`Core::forget_playlist_locally`) + `invalidatePlaylists()` (one debounced `GET /me/playlists`); offline (and a timeout, a dead session, a certificate) ⇒ restore, NO request; anything else (5xx, 429) ⇒ restore + ONE `GET /playlist/{id}` (the write may have landed). « Confirmed » is a ledger (`Playlist.confirmed`, the server's last list plus the writes it accepted since), not the page before the write.
- Status: **SAME**. Contracts (before → after on the native side): `remove-refused` (`503` forced after the delete) 1 → 2 requests (`DELETE`, `GET /playlist/{id}` INM); `remove-forbidden` (`403`) 1 → 2 (`DELETE`, `GET …/members`); `remove-gone` (deleted by another device) 1 → 2 (`DELETE`, `GET /me/playlists` INM); `remove-offline` 0 → 0. A 401 is classed « offline » natively (the session layer answers it, no doomed re-read); the web would re-read the page.
- Proven by: `wire_playlists.rs::a_refused_remove_rereads_the_page_once_like_the_web`, `a_forbidden_remove_rereads_the_members_like_the_web`, `a_remove_on_a_deleted_playlist_drops_it_like_the_web`, `an_offline_remove_sends_nothing_like_the_web` (the refusal is forced by `perf_api.py --fault-file`, test-only, the same rule on both sides). The first three fail on the old core (it sent the `DELETE` and nothing else).

**26. First edit waits for the fresh copy**
- W: `enqueue` awaits `readyPromise` (`Pl.svelte:104-124`): an edit tapped while only the cached copy is shown is sent with the fresh version.
- N: no equivalent; `freshen` only compares the "changed elsewhere" stamp. An edit on the stale cached page sends the cached `version` ⇒ guaranteed 409 + resync + undone edit when the server moved.
- Status (2026-12-21, lot 1b): **SAME**. The core holds the gate (`Playlist::reading`/`ready`): a write (`playlist_edit`, `playlist_save_append`, `playlist_save_cut`, `playlist_save_order`) waits for a page read in flight and carries the version THAT read adopted. The read REBASES the pending writes on the fresh rows (`Playlist::rebase`, the web's `reconcilePayload` keeping the ledger's pending ops): an append is replayed; a cut is replayed only if the rows at its indexes are still the same titles, else it is dropped unsent (`Dead::Moved`, answered as a content conflict) — sending the index with a fresh version would delete another row. The web had the bug the contract showed: `saveMeta`/`onAdded` captured `pl` before `readyPromise` resolved and sent the STALE version (`rename-before-fresh` recorded `GET, PATCH, GET` = a 409); fixed with `versionOf` (`Playlist.svelte`). Contract `rename-before-fresh` = `GET /playlist/{id}` INM, `PATCH {description,title,version}`, `GET /me/playlists` INM (the list's refresh) — no 409.
- Known residual (no contract): a REMOVE or a REORDER tapped on the stale copy. The web keeps the version the list was built on (`pl.version`, so a list replaced since answers 409 + one GET rather than risking the wrong row); the core replays it with the fresh version when the rows at its indexes are unchanged (one `DELETE`, no 409) and drops it unsent when they moved. Same requests whenever the content moved; the native saves the 409 + GET when only the version did.
- Proven by: `wire_playlists.rs::a_rename_before_the_fresh_copy_waits_for_it_like_the_web` (fails on the old core: 409 + resync); unit `an_add_made_before_the_fresh_copy_survives_it_and_carries_its_version`, `a_remove_whose_row_moved_under_the_fresh_copy_is_never_sent`.

**27. Pre-read before an edit when another screen changed the playlist (`freshen`)**
- W: n/a (page re-mounts and re-GETs; picker adds carry no version).
- N: `PlModel.freshen` (`:372-406`) extra `GET /playlist/<id>` before a write when `NzLibrary.playlistVersion(id)` moved (picker added a track meanwhile).
- Status: **NATIVE-ONLY** (extra request, by design). Proven by: Kotlin `PlaylistWritesTest`; no real test.

### C. Folders (Bibliothèque)

**28. Create folder** — W `actions.js:368-399`: offline guard; local id `crypto.randomUUID`; `POST /playlist-folders {id,title}`. N `Core::create_folder` (`library/mod.rs:634-672`) → `tree_now()` (disk tree or ONE `GET /me/playlists`) then `POST /playlist-folders {id,title}`. **SAME** (client id, `{id,title}`; the tree comes from the memo, 0 GET). Proven by: ``nz-core/tests/wire_playlists.rs::folder_create_sends_what_the_web_sends`.

**29. Rename folder** — W `PATCH /playlist-folders/<id> {title}` (`actions.js:401-425`). N `rename_folder` → same. **SAME**. Proven: ``nz-core/tests/wire_playlists.rs::folder_rename_sends_what_the_web_sends`.

**30. Delete folder** — W `DELETE /playlist-folders/<id>` (no body), toast « Annuler » 8 s. N `delete_folder` → body-less `DELETE`. **SAME**. Proven: ``nz-core/tests/wire_playlists.rs::folder_delete_sends_what_the_web_sends`.

**31. Undo folder deletion (« Annuler »)** — W `actions.js:468-490` `restoreFolder`: `POST /playlist-folders {id, title}` then `PUT /playlist-folders/<id>/order {playlists:[restoredOrder]}` (order taken from the DELETE answer's `playlists`). Status (2026-12-21, lot 1d): **SAME** — `Core::delete_folder` answers `FolderDeleted {tree, id, title, playlists}` (the DELETE answer's order, else the local one); the toast « Dossier supprimé · n playlist(s) déplacée(s) dans « Sans dossier » » carries « Annuler » for 8 s (`NzToasts.show(…, lingerMs)`); `LibraryModel.restoreFolder` (on `NzWrites.scope`: leaving the library does not cut it half-way) → `Core::restore_folder` (FFI `restoreFolder`): `POST /playlist-folders {id, title}` then, if it held some, ONE `PUT /playlist-folders/<id>/order {playlists}`; the tree is patched (no GET), the folder reopens, « Dossier restauré »; offline: « Hors ligne : impossible de modifier les dossiers », nothing sent. Proven by: `wire_playlists.rs::a_folder_undo_sends_what_the_web_sends` (contract `playlists/folder-restore`, 2 requests; fails when the folder is re-created without its id), unit `a_deleted_folder_comes_back_with_its_playlists_like_the_web`, `an_empty_folder_comes_back_with_one_post`, `an_offline_undo_sends_nothing`; JVM `LibraryModelTest.aDeletedFolderOffersAnUndoThatRestoresIt`, `anOfflineUndoSaysSo`, `aRefusedUndoNamesItsCauseAndShowsTheKeptTree`.

**32. Reorder folders** — W `reorderFolders` → debounced **400 ms per key**, last order wins, ONE `PUT /playlist-folders/order {folders:[ids]}`; failure ⇒ notice « Ordre non enregistré · Réessayer » (no rollback); `flushPlaylistFolderOrders` on leave and on « Terminer » (`actions.js#scheduleOrder`, `#flushPlaylistFolderOrders`). N (2026-12-21, lot 1b): the debounce is the core's (`library/order.rs`, `ORDER_DELAY` = 400 ms per key `folders` / `root` / folder id, the timer on the runtime so a torn-down screen still sends its last order, a replaced gesture answers `Ok` at once, the last one answers the `PUT`; a refusal keeps the order drawn), `Core::flush_folder_orders()` (FFI `Screens.flushFolderOrders`) sends every armed order at once. Kotlin `LibraryModel` hands every gesture to the core (no more immediate-then-coalesce) and flushes on « Terminer » and on leaving (`LibraryEntries` `DisposableEffect`). **SAME**: contract `folder-reorder-burst` (3 moves) = 1 PUT `{folders}` (before: 2 natively). Proven: `wire_playlists.rs::a_folder_reorder_burst_is_one_put_like_the_web` (fails on the old core: 3 PUTs for 3 core calls), `leaving_the_library_sends_the_armed_order_at_once` (the PUT leaves before 400 ms), `folder_reorder_sends_what_the_web_sends`; JVM `LibraryModelTest.everyOrderGoesToTheCoreWithTheLatestOrder`, `closingTheOrganizerOrLeavingFlushesTheOrders` (not run here: no Gradle cache or SDK in this container).

**33. Reorder playlists inside a folder/root** — W `PUT /playlist-folders/{<id>|root}/order {playlists:[ids]}` debounced 400 ms per container (`actions.js#reorderContainer`). N `Core::reorder_container` same route/body, debounced per container by the core like row 32 (2026-12-21, lot 1b). **SAME**: contract `container-reorder-burst` (3 moves on « Sans dossier ») = 1 PUT `{playlists}`. Body ids: N builds from the memo (`tree_now()`, the web's live store), W from the live store (partial lists are safe — server appends omitted residents, `playlist_folders.py:29-35`). Proven: `wire_playlists.rs::a_container_reorder_burst_is_one_put_like_the_web` (fails on the old core: 3 PUTs).

**34. Move a playlist to a folder / « Retirer du dossier » (Library sheet, playlist page ⋯, MoveToFolderSheet)** — W `movePlaylistTo` (`actions.js:508-535`): no-op if already there; offline ⇒ no request; ONE `PUT /playlist-folders/{<target>|root}/order {playlists:[…others, pid]}`. N `Core::move_playlist_to` (`library/mod.rs:816-865`) same ONE PUT, same body construction; no-op if already there. **SAME** (2026-12-21: the page's folder model reads the memo, 0 GET, like the web's store). Proven: ``nz-core/tests/wire_playlists.rs::move_to_folder_sends_what_the_web_sends` (failed on the old core: a GET before the PUT).

**35. Create folder from the move sheet (« Nouveau dossier » while moving)** — W `MoveToFolderSheet` → `createFolder` then `movePlaylistTo` = POST + PUT. N `PlaylistFolderModel.createAndMove` → `createFolder` + `move`. **SAME** (POST then PUT). Proven: none for the combined flow.

**36. Folder feature probe** — W: none. N: `Core::folders_supported` → `OPTIONS /playlist-folders` on `Lane::Prefetch` (+ `X-NS-Background: 1`) once per Library open (`LibraryModel.kt:731-738`). **NATIVE-ONLY** request (rule-7 feature gate). Proven: none.

### D. Collaboration (members)

**37. Open the collaborators sheet**
- W: **0 requests** (`PlaylistMembersSheet.svelte` header comment "request on open: none"; list/`members_version` come from the page payload).
- N: Kotlin `PlModel.openMembers` is also 0 requests (page state). The `GET …/members` `real_playlists.rs` counted as « open the members sheet » is the re-read the live probe asks when the members moved (`PlaylistModel.probe`, row 22); the label now says so (2026-12-21, lot 1c).
- Status: **SAME**. Contract `members-open` (`perf_api.py --member-playlist`: « Playlist partagée », owned by `proprio`, bench an editor) = **0 requests**. Proven by: `wire_playlists.rs::opening_the_members_sheet_sends_nothing_like_the_web` (the open page carries the 2 members and bench's `editor` role; nothing leaves after it).

**38. Invite / 39. Change role / 40. Remove member**
- W: `POST /playlist/<id>/members {username, role, members_version}`; `PATCH …/members/<userId> {role, members_version}`; `DELETE …/members/<userId> {members_version}`; answer adopted (`members`, `members_version`). 409 ⇒ `GET …/members` once; 403 ⇒ `GET …/members` once + page capability refresh; 404 « unknown user » ⇒ message. Requires `$online`.
- N: `Core::playlist_invite/set_role/remove_member` → same routes and bodies (`wire.rs:540-590`, `members_version` from `state`), `finish_members`: 409 ⇒ `resync` (GET members), 403 ⇒ `read_members` + denied flag. **SAME**. Proven by: `real_playlists.rs:402,430,444` count 1 each (+ checks the invited account sees it as `shared/editor`); 409/403 branches: unit only.

**41. Leave a playlist** — W `POST /playlist/<id>/leave {}`; 409 ⇒ "owner cannot"; 404 ⇒ gone; `invalidatePlaylists()`. N `Core::playlist_leave` same POST `{}` then the core's debounced refresh (row 3); 409 ⇒ toast. **SAME**. Contract `leave` (`--member-playlist`) = `POST /playlist/{id}/leave {}`, `GET /me/playlists` INM (the Library's mount reads ignored, as in `delete`). Proven: `wire_playlists.rs::leaving_a_shared_playlist_sends_what_the_web_sends` (and the playlist is gone from the list read after).

### E. Public link / shared page

**42. Public link tab: read / create / revoke**
- W `ExportSheet.svelte:84-130`: on open (owner/admin only) `GET /playlist/<id>/share`; « Créer » `POST /playlist/<id>/share {}`; « Révoquer » `DELETE /playlist/<id>/share`.
- N `ExportController.loadLink/createLink/revokeLink` → `Core::playlist_share/create_share/revoke_share` → same three routes (create `{}`, revoke body-less). **SAME**. Proven: ``nz-core/tests/wire_playlists.rs::share_create_sends_what_the_web_sends`, `share_revoke_sends_what_the_web_sends`.

**43. Entity-menu « share playlist link »** — N only: `Core::share_link("playlist", id)` (`actions/mod.rs:608-630`, `actions/wire.rs:204`) = `GET /playlist/<id>/share`, then `POST` if none. W has no such menu entry (link is minted only from the export sheet's button). **NATIVE-ONLY**. Proven: none.

**44. Open a public shared playlist (`#/shared/<token>`)**
- W `SharedPlaylist.svelte:50` `GET /api/shared/playlist/<token>` (no session, not in `apicache` prefixes ⇒ never cached); retry button; 404 ⇒ « lien plus valide ».
- N `Core::shared_playlist` → `GET /shared/playlist/<token>` (`wire.rs:787`); also keeps a snapshot file (last 3 tokens) and `cached_shared_playlist` paints it with 0 req — an offline copy the web does not have. **SAME** request; **NATIVE-ONLY** cache. Proven: `the_public_link_is_minted_revoked_and_the_page_lists_archived_only` (fake); none real.

**45. Shared page: « Lire » / « Mélanger » / next / prev / seek**
- W: `<audio src=/api/shared/playlist/<token>/stream/<mid>>` queue of the streamable rows, shuffle via random sort, auto-advance, prev/next, seek, volume.
- N: `SharedPlaylistScreen.kt` hands each row's `/api/shared/playlist/<token>/stream/<mid>` to the platform viewer (`openSharedStream`); **no queue, no play-all, no shuffle, no auto-advance**.
- Status (2026-12-21, row 45 lot): **SAME** — the native page plays in the app's ONE main player (notification, lock screen, auto-advance, prev/next/seek): « Lire », « Mélanger », a tap, the page's own volume, mute and normalisation (« Élevée » by default, `loudness.js`'s gain to the decimal: −6.2 → −4.2 dB, measured −3.92 dB with the limiter's +0.285 dB make-up), « Télécharger » per title (`HEAD` then `GET …/download/<mid>` into a SAF document), the web's `failureText` sentences with « Réessayer ». The token lives in Rust memory only (`shared_<mid>` queue ids, context `shared-<fnv1a64>`, no cover over Binder, never persisted; `nz-api` logs redact `/shared/<kind>/<token>`). Proven by: contracts `webapp/test/wire/contracts/shared/{play-all,next,seek,download}` = `nz-core/tests/wire_shared.rs` (5 tests; the old screen's `ACTION_VIEW` URL had no `?q=OPUS_128`); unit `player/public.rs` (8), `player/tests/shared.rs` (4); JVM `SharedModelTest` (10). Web fix found on the way: a seek on a live Opus stream asked nothing (`seekable` = `[0, ∞]` while `buffered` stays frozen) — `SharedPlaylist.svelte` and `trackshare.py` now read `seekable` only for a finite duration.

### F. Import from a link

**46. Start import** — W `Import.svelte:77` `POST /import/playlist {url}`. N `Core::playlist_import_start` → same (`nz-api/pl:276`). **SAME**. Proven: unit `the_import_reports_progress_causes_and_saves` (fake); none real.

**47. Poll the import job**
- W: first poll immediately, every **700 ms** while `reading|matching|saving`; skipped while `document.hidden` (resumes on visibility); on failure backoff `failureDelay` 2 s→30 s doubling, cause shown after 2 failures; 404 ⇒ « Cet import a expiré ».
- N `ImportModel.poll` (`ImportScreen.kt:630-665`): every 700 ms; on any failure a fixed `3 × 700 ms` retry **forever**, no doubling, no pause when the app is in background; 404 same message.
- Status (2026-12-21, lot 1c): **SAME** (Kotlin; the loop stays in `ImportModel`: the core has no callback channel for a periodic screen poll, and every request is still one `Core::playlist_import_status`). `ImportModel.poll` now follows `Import.svelte#poll` + `lib/pollbackoff.js`: 700 ms while running; a failed poll waits `failureDelay` = 2 s, 4 s, 8 s, 16 s, then 30 s (cap); from the 2nd failure in a row the screen says « Suivi interrompu : <cause> » with « Réessayer » (`retryPoll`: the count starts over, one poll now); `404` ⇒ « Cet import a expiré » and no more polls; while the screen is not seen (`LifecycleStartEffect` → `setVisible(false)`: the app in the background) the poll that wakes sends nothing, and coming back polls at once (`onVisible`). Measured in virtual time: a dead link costs **6 requests in the first minute** (old: a retry every 2.1 s for ever, 29) and none while hidden. No wire contract: a running import needs a provider link the bench cannot serve.
- Proven by: JVM `ImportModelTest.failed_polls_back_off_like_the_web_and_say_why_from_the_second`, `no_poll_leaves_while_the_screen_is_not_seen`, `retry_polls_at_once_and_starts_the_count_over`, `an_expired_job_stops_the_polls` (compiled and run only by CI: no Gradle here).

**48. Save the import** — W `POST /import/playlist/<id>/save {title}` (`keep` omitted) then immediate poll; on `saved`: `upsertPlaylistLocal` + `invalidatePlaylists()`. N (2026-12-21, lot 1b) `Core::playlist_import_save` → `POST …/save {title}` (empty keep ⇒ omitted) and answers the job as last read with `state: "saving"` (the web's `{ ...job, state: "saving" }`), no GET; Kotlin's `poll` reads it once; `playlist_import_status` invalidates the list when it reads `saved` (`Import.svelte#onSaved` → `invalidatePlaylists()`, one debounced `GET /me/playlists`). **SAME**: POST, GET (+ the list refresh), was POST, GET, GET and no refresh. Proven: unit `the_import_reports_progress_causes_and_saves` (0 GET in the save, 1 on the poll). No wire contract: an import needs a provider link the bench cannot serve, and the poll count depends on the job's timing.

### G. Export / download of a playlist

**49. Open the export sheet** — W `ExportSheet.svelte:70-72`: `GET /export/formats`, `GET /services` (not for podcasts), `GET /playlist/<id>/share` (owner). N `ExportController.open` same three. **SAME**. Proven: `the_export_asks_what_the_sheet_draws` (fake only).

**50. Export to a service + follow the job** — W `POST /services/<svc>/export {kind,id,name,public}`; poll `GET /services/export/<job>` every 800 ms, doubling on failure (cap 15 s), 401/403/404 stop. N `Core::export_to_service` same body; `follow` 800 ms, `800<<failures` cap 15 s, stops on 401/403/404. **SAME**.

**51. Download the list file (CSV/XSPF/text)** — W hidden-frame GET `/services/list/<kind>/<id>?fmt=`. N `Core::export_list_file` `GET` same path, `Lane::User`. **SAME route**.

**52. Download the audio ZIP** — W hidden-frame browser GET `/export/<kind>/<id>?fmt=` (User priority, cookie). N `Core::export_archive` → same path on `Lane::Bulk`. Decided by rule 1 (2026-12-21, lot 1b), the two halves apart: on the DEVICE the ZIP is minutes of bulk bytes and must yield the link to the track playing and its preload, so it keeps the Bulk lane (1 in flight, 1 s quiet, the stream token bucket); on the SERVER, `X-NS-Background` makes `_admit_by_priority` hold one of its 1–4 background slots for the WHOLE streamed response (`stream_with_context`), refusing the next track's preload and the warm with `503` for minutes, and the export's archiving already runs at foreground priority whatever the header — the person asked for this file. So the native sends NO header: `Api::download_asked_to` (nz-api, the Bulk lane without the announcement). **SAME** on the wire: contract `export-zip` = `GET /export/playlist/{id}?fmt=mp3_320`, headers `{}` (before natively: `X-NS-Background: 1`). Proven: `wire_playlists.rs::the_zip_export_is_the_persons_request_like_the_web` (fails on the old core: the header). Not touched: the share downloads (`/share/file`, `/share/clip`) still announce themselves on Bulk.

**53. « Télécharger la liste » (archive on the server)**
- W `TrackBrowser.svelte:55-85`: ids = tracks with `!local && !podcast && source!=="youtube"` mapped to `trackRef`, lots of 2000, `POST /download {ids, why:"bulk"}` one after the other, stop at `busy`, toast.
- N `PlModel.archiveAll` + `archiveInLots` (`ListArchive.kt`) + `Core::archive_tracks` → `POST /download {ids, why:"bulk"}` lots of 2000, same stop rule, same toasts; filter `source=="deezer" && id!=""`. **SAME**. Proven: `real_archive.rs` (count 0 for refs, empty lot, oversize lot; a real lot count). COUNT only; body not asserted.

**54. « Télécharger » on the device (offline copy)**
- W page button: `downloadTracks(data.tracks)` — NO extra `GET /playlist/<id>`; per track `downloadTrack` (stream URL, 4 parallel). W menu/entity path: `downloadEntity` = `GET /playlist/<id>` then tracks.
- N `DownloadButton(context="playlist:<id>")` → `offline/sets.rs:147` `api.playlist(id)` = `GET /playlist/<id>` always, then per-track downloads (offline area).
- Status: **DIFFERENT** for the page button (+1 GET), SAME for the menu path. UNSURE on lane/concurrency (offline area, not read in depth).
- Status (2026-12-21, lot z4): **SAME on the wire** — the page button resolves from the page's copy (`Offline::add_shown_set`, no `GET /playlist/<id>`); serial `GET /stream/{id}` with `X-NS-Background` + `X-NS-Download` on both apps. Proven by: contract `library/download-playlist`, `a_playlist_download_sends_what_the_web_sends` (see 02 A21/A24/A30).

### H. Playback entry points

**55. « Lire » / « Mélanger » a playlist**
- W `Pl.svelte:596-611` `player.playQueue(data.tracks, 0, {kind:"playlist", id})` / `player.shufflePlay(data.tracks, …)` — the WHOLE natural-order list, whatever sort/search is active.
- N `PlModel.playAll/shufflePlay` → `pageRows(rows)` where `rows` is the **filtered/sorted projection handle** (`applyProjection`) ⇒ with a search or sort active, only the visible matches play, in that order; context `playlist:<id>`.
- Status (2026-12-21, lot 1c): **SAME**. `PlaylistModel.playAll/shufflePlay` now read a FRESH handle on the core's rows (`service.rows(id)` = `Screens.playlistRows`, the natural order with the person's own moves, 0 requests) instead of the filtered/sorted projection on screen. A row's tap (`playFrom`) still plays the visible list from that row (the projection the person tapped in). Playback requests themselves belong to the player inventory.
- Proven by: JVM `PlaylistModelTest.play_ignores_the_search_and_the_sort_like_the_web` (« titre 1 » + sort by title: 4 000 titles in their natural order, not the 1 111 shown; compiled and run only by CI).

### I. Out of this area (noted)
- « Donner un genre » (admin, `openGenreBulk`) and « Épingler pour la voiture » exist on the web page menu; N has `tagGenre`/`toggleCar` (genres/car areas). Not inventoried.
- `lib/invite.js`/`InviteSheet.svelte` are **account** invitations (admin), not playlist invitations; playlist « invitation » = rows 38-40.

## 2. Counts

Actions inventoried: **51 entries** (rows numbered 1-55; 7/8, 11/12 and 38-40 are each one entry because they are one code path).

| Status | Count | Rows |
|---|---|---|
| SAME | 46 | 2, 3, 4, 5, 6, 7/8, 9, 10, 11/12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 28, 29, 30, 31, 32, 33, 34, 35, 37, 38-40, 41, 42, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 55 |
| DIFFERENT | 2 | 1, 54 (other areas: lot 4) |
| MISSING | 0 | — |
| NATIVE-ONLY | 3 | 27, 36, 43 |
| UNSURE (flagged inside rows, not a status of their own) | 2 | 3 (does the Library re-read after navigation?), 54 (offline lane) |

Updated 2026-12-21 (rows 1-5, 13, 14, 17-20, 28-34, 42: the playlist-list lifecycle ported into the core, each proven by a `wire_playlists.rs` test; lot 1b: rows 6, 22, 24, 25, 26, 32, 33, 48, 52 — the refusal plan, the fresh-copy gate, the suggestions memo, the folder-order debounce, the import save and the two lanes; lot 1c: rows 15, 19, 47, 55 fixed, rows 37 and 41 proven on a playlist bench is only a member of; lot 1d: rows 10, 21, 31 ported). Primary status only: several SAME rows carry a secondary delta (missing `/me/playlists` refresh, row 3; not gated on fresh copy, row 26; body `{}` on DELETEs).

## 3. Proof situation

- `mobile/rust/crates/nz-core/tests/real_playlists.rs` (real `perf_api.py` server) checks **COUNT of requests per action** (`costs!` macro over `Core::stats()`), plus state read back from the server (order, titles, cut rows, member visibility). It never checks method, route, query, body fields, headers, lane, or the request ORDER. It covers: list, create, picker list, create-with-tracks, add from menu, append, reorder, cut, rename, folder create/move/reorder/rename/delete, members invite/role/remove, share create/revoke, delete.
- `real_archive.rs`: count of the page + archive lots only.
- `wire_playlists.rs` (real server, the web's recorded contract) covers since lot 1b: the 409/403/404/5xx/offline branches of a remove (refusals forced by `perf_api.py --fault-file`), the first edit on a stale copy, the suggestions memo, the folder-order bursts and flush, the version probe's header and the ZIP's request.
- Since lot 1c it also covers: a remove inside a drag's debounce (order and server state), the « Ajouter des titres » tap, the members sheet (0 requests) and « Quitter la playlist », on `perf_api.py --member-playlist` (a second account owns a playlist, bench is its editor) and `--audio-all` (the search finds only what is on disk).
- **No real-server test at all** for: shared page, import (start/poll/save — the poll cadence is a JVM test in virtual time), export formats/services/job/list, `freshen`.

## 4. Top divergences by risk (what is most likely to make native fail where the web works)

1. *(closed 2026-12-21, lot 1b — kept for the record)* **Write failure handling (row 25) + no gate on the fresh copy (row 26)**: after a 5xx/timeout native only undoes locally and never re-reads (the write may have landed ⇒ index-based remove/reorder then hits the wrong row); an edit made on the cached page uses a stale `version` ⇒ forced 409 + lost edit. Web re-reads once and waits for the fresh copy.
2. *(closed 2026-12-21, lot 1c: measured — the old native DID remove the wrong title)* **Pending reorder vs remove ordering (row 19)**: web flushes the pending reorder before an index-based DELETE; native did not.
3. *(closed 2026-12-21, lot 1b)* **Folder/container order PUTs not debounced (rows 32-33)**, built from the on-disk tree (`tree_now`) rather than the live store: more PUTs than web and possible stale partial lists after other-device changes (server appends omitted rows, so non-destructive).
4. *(closed 2026-12-21, lot 1b: the web probe is now background, the native ZIP no longer announces itself)* **Version probe and ZIP export ride the `Bulk` lane ⇒ `X-NS-Background: 1`** (rows 22, 52): the server may answer 503 « busy » to a collaborative-edit probe or to an export the person just tapped; web sends neither with that header.
5. **No `/me/playlists` refresh after writes / on focus / after import-save, and no warm** (rows 2-4, 48): lists and counts stay stale; invitations received while backgrounded don't appear; import-save never marks the Library stale (row 48 closed in lot 1b).
- Runners-up: shared-page « Lire/Mélanger » absent (45), « Annuler » folder undo absent (31), « Nouvelle playlist ici » absent (10), heart on a playlist not wired (21), recommendations re-fetched on every open (6, closed in lot 1b), import poll never backs off (47, closed in lot 1c), picker always re-GETs `/me/playlists` (13).
