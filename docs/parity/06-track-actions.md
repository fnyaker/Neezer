# 06 — Track / album / artist action menu: web ↔ native BACKEND parity

Settled 2026-12-24: every row is SAME, native-only, or a difference kept on purpose with its reason.
Row texts say what the WEB does; the verdict is the row's `Status`. Paths relative to /home/user/Neezer.

Abbreviations
- WEB = webapp/src. `api.js` = lib/api.js (`req`, lines 115-302). `actions.js` = lib/actions.js. `trackmenu.js` = lib/trackmenu.js.
- CORE = mobile/rust/crates/nz-core/src. `actions/mod.rs`, `actions/wire.rs`, `actions/menu.rs`, `actions/lanes.rs`.
- API = desktop/crates/nz-api/src (`client.rs`, `endpoints/*.rs`).
- KT = mobile/android/feature/trackactions/src/main/java/fr/neezer/mobile/feature/trackactions (`TrackActionsModel.kt`, `ShareSheetModel.kt`, `ReplaceSheet.kt`, `EntityActions.kt`, `TrackActionsPorts.kt`).
- "fake" = unit tests in `actions/mod.rs` against `testing.rs`'s fake server (`server.routes()` gives the exact SEQUENCE, but it is NOT the real server).

## G. Transport-level facts that apply to EVERY row (read first)

| # | Web (`api.js#req`) | Native (`client.rs`) | Status |
|---|---|---|---|
| G1 | Per-request deadline: GET 30 s (`GET_DEADLINE_MS`, api.js:60), `SLOW_GET` 120 s for `/replace/candidates/*` (api.js:63,1121,1125); **mutations have NO deadline** (api.js:56-58, 142). | `ANSWER_TIMEOUT = 12 s` on EVERY request incl. POST/DELETE (`client.rs:194`, applied at `client.rs:1649`). | **SAME, with two final native choices better on a phone.** GET 30 s, 120 s on the same `SLOW_GET` routes (a test reads them out of `api.js`), copy after 8 s while the request finishes; none for a mutation. (a) Connect 10 s in all, once (was 4 s x 4 tries: 18.8 s on a dead link, and no room for DNS + TCP + TLS at a 1.3 s round trip); the web waits its 30 s. (b) A mutation on a dead link ends in 30 s through `TCP_USER_TIMEOUT`, while a server at work is waited for (measured under `iptables DROP`: 30.7 s on an open connection, 10.0 s on a new one, 45 s of live work answered). The web cannot see the socket, so its switches (heart, « je n'aime pas », follow) take `timeout: 30 s`. Proven by: `nz-api/tests/deadlines.rs`, `audit-api.test.mjs` |
| G2 | GET retried on network failure / 502-504: `attempt < 3` ⇒ up to **4** tries, backoff `min(400·2^n,6000)+jitter` (api.js:14, 199-201, 253-256). Not retried when the deadline fired, when hard-offline, or background. | `MAX_GET_ATTEMPTS = 3` tries (`error.rs:255`), same backoff idea, `Lane::User` GET only (`client.rs:1565-1573`). | **SAME** — `MAX_GET_ATTEMPTS = 4`, same backoff, on a network failure or 502-504, never after a deadline. With a copy on the device a dead link is asked ONCE and the copy served (both). Background GET: a native Prefetch/Bulk repeats once, after the server's own `Retry-After` (kept: a download would otherwise fail on « busy »; the web's warmer comes back by itself). Proven by: `nz-api/tests/deadlines.rs` |
| G3 | Headers: `X-NS-Background: 1` only when a caller sets it (cache warmer). **No action of this area sets it.** | The header follows the lane (`Bulk`/`Prefetch`); a save the person asked for keeps the Bulk lane on the device and sends NO header (`download_asked_to`). | **SAME** since lot 2b — contracts `trackactions/share-clip`, `share-file`, `replace-upload` |
| G4 | After a mutation the web refetches through stores (`invalidatePlaylists()` = debounced 600 ms `GET /me/playlists`, `loadFavorites(true)` = `GET /me/favorite-ids`). | The core does the same after the same writes (`library/life.rs`, `actions/mod.rs`). | **SAME** since lot 2a — contracts of rows 9, 11, 12, 15, 18 |
| G5 | JSON body key order / names: `{id,on}`, `{from,to}`, `{tracks}` (+`version` only when given), `{title,tracks,folder}`. | Same names (`nz-api` endpoints/library.rs:70,107; entities.rs:315; playlists.rs:36,133). serde_json default map ⇒ alphabetical keys; irrelevant to the server. | SAME |
| G6 | Track ref sent: `trackRef(t) = String(t.id \|\| t.deezer_id)` (trackkey.js). | `reference_of(key)` strips a known `<source>:` prefix (`ROW_SOURCES`); a key without one IS the id. | **SAME** — uuid asserted by `a_replacement_sends_what_the_web_sends`; the prefixes by reading (`ROW_SOURCES`) |

Web cache facts (`apicache.js`): disk-cached GET prefixes `/me/playlists, /me/favorites, /me/favorite-ids, /me/local, /playlist/, /album/, /artist/, /moods, /lyrics/, /credits/person` + `/track/<id>/credits`; never `/replace/*`, `/track/<id>/share`, `/share/*`, `/analysis/*`, `/genre/*`. Native `is_cacheable` mirrors the same list (`cache_trait.rs:42-72`) ⇒ SAME.

## Rows

Format: **N. Action** — web entry · web requests · native · status · proven by.

### Queue verbs (no request on either side)

**1. « Lire ensuite »** — trackmenu.js:155-158 → `player.playNext` (stores.js:1312). Web requests: none (toast « Sera lu ensuite »). Native: `MenuAction::PlayNext` → `PlayerCommand.PlayNext` (KT TrackActionsModel.kt:~325, Ports.kt:270). Requests: none from the action itself. Toast text differs (« Lira ensuite « X » »). **SAME** (0 req). Proven by: fake `the_menu_costs_no_request_at_all` (mod.rs:1315) → 0 requests (COUNT); player follow-up requests (preload) are another inventory.

**2. « Ajouter à la file »** — trackmenu.js:156-158 → `player.addToQueue` (stores.js:1240, toast « Ajouté à la file » / « N titres ajoutés »). Native: `MenuAction::AddToQueue` → `PlayerCommand.AddToQueue`. 0 req. **SAME**. Proven: as row 1.

**3. « Retirer de la file »** (queue surface, only index > playhead) — trackmenu.js:71-84, 147-153. Native: `MenuAction::RemoveFromQueue{key}` (menu.rs `removable()`; Kotlin removes by key + index). 0 req. **SAME**. Proven: menu unit tests (menu.rs tests), none real.

**4. « Lire ensuite sur le lecteur de X » / « Ajouter à la file de X »** — no web equivalent in trackmenu.js (the web remote controller routes through `commands.js`, not this menu). Native: `loan_entries` (menu.rs ~330) → `NzLoan.send`. **NATIVE-ONLY** (belongs to the remote/party inventory). Proven: none here.

### Heart / thumb

**5. « Ajouter aux favoris » / « Retirer des favoris »** (track) — entry trackmenu.js:239-244 → `toggleFavorite` actions.js:702-729.
- Status (2026-12-21, lot 2a): **SAME** — `POST /api/favorite {id,on}`, ONE request. Proven by: contract `trackactions/favorite`, `wire_trackactions.rs::the_heart_sends_what_the_web_sends`.
- Web: guard `CAN_KEEP`; optimistic `favorites.add/remove` + `updateFavTracksCache` (inserts/removes the row in the loaded favourites list store) + `heartTouched` overlay while an id-read is in flight; then `laneWrite("fav:<key>")` ⇒ **`POST /api/favorite` body `{id:<trackRef>, on}`** (api.js:935); ordered per heart, an overtaken tap is not sent; toast « Ajouté aux favoris » only if latest. On error (not superseded): rollback of store + favTracks cache, toast « Le favori n'a pas pu être mis à jour : <cause>. » (no retry button). No refetch after success; disk copies of `/me/favorites` / `/me/favorite-ids` are NOT invalidated.
- Status (2026-12-24): the menu closes at the tap, before the answer, like the web (JVM `a_write_from_the_menu_closes_it_before_the_answer`). Kept: the toast follows the answer (the web's too), a refusal offers « Réessayer ». The open Favoris list gaining or losing the row: [02](02-library-offline.md).

**6. « Je n'aime pas » / « Retirer de « Je n'aime pas » »** — trackmenu.js:245-252 → `toggleDislike` actions.js:739-794.
- Status (2026-12-21, lot 2a): **SAME** — `POST /api/dislike {id,on}` (contract `trackactions/dislike`, `a_dislike_sends_what_the_web_sends`). The title PLAYING in a generated queue (`flow`, `radio`, `artist-radio`, `reco`, `genre-radio`, the web's `GENERATED`) is skipped first (`PlayerCommand.Next`), « Titre passé, il ne sera plus proposé » — JVM `a_dislike_of_the_title_playing_in_the_flow_skips_it` (no contract: the bench builds no generated queue).
- Web: guard `CAN_KEEP`; optimistic `disliked` store + overlay; **if the disliked title is the one playing in a generated queue (`flow, radio, artist-radio, reco, genre-radio`) the player skips it at once (`player.next()`)** (actions.js:753-759); then `laneWrite("dislike:<key>")` ⇒ **`POST /api/dislike` `{id:<trackRef>, on}`** (api.js:930); toast variants (« Titre passé… » if skipped); on error rollback + « Le titre n'a pas pu être écarté : cause ».
- Status (2026-12-24): **SAME** — the core holds the disliked set (`Core::track_disliked`): the thumb given on one screen shows in every menu of that title, and a refusal takes it back. Proven by: `real_dislikes.rs::a_disliked_title_says_so_in_every_menu_on_the_real_server`, unit `a_dislike_reaches_every_menu_of_the_title` (both red on the old menu).

**7. « Annuler » (toast after a dislike)** — actions.js:776-781 → `toggleDislike(track,{quiet:true})` ⇒ `POST /api/dislike {id,on:false}`, **no toast**.
- Status (2026-12-21, lot 2a): **SAME** — `undoDislike()` = ONE `POST /api/dislike {id,on:false}`, no toast (`toggleDislike(track,{quiet:true})`). Proven by: contract `trackactions/dislike-undo`, `a_dislike_undone_sends_what_the_web_sends`; JVM `the_thumb_is_its_own_write_with_an_undo`, `a_refused_undo_names_its_cause`.

**8. « Ne plus le recommander »** (toast action on 3rd dislike of an artist) — actions.js:765-774 → **`POST /api/discover/mute` `{provider,id}`** (api.js:450); success toast « <name> ne sera plus recommandé », error toast with cause (no retry). Native: KT `muteArtist` (TrackActionsModel.kt:~516) → `Core::mute_artist` (discovery/mod.rs:1140) ⇒ `POST /discover/mute {provider,id}` (discovery/wire.rs:277), adds « Réessayer ». **SAME** (request). Proven by: real `real_dislikes.rs` (COUNT = 1, accepted by real server, not shown again).

### Playlists (request side only)

**9. « Ajouter à « <dernière> » » (one tap) and a tick in the picker** — trackmenu.js:166-177 (entry only if the `playlists` store holds that playlist and `editable`), PlaylistPicker.svelte:169-182 → `addTrackToPlaylist` actions.js:903-937.
- Status (2026-12-21, lot 2a): **SAME** — `POST /api/playlist/{id}/tracks {tracks}`, then ONE `GET /api/me/playlists` (INM) 600 ms later. Proven by: contract `trackactions/add-to-last`, `the_one_tap_add_sends_what_the_web_sends`.
- Web: BEFORE any request: `lastPlaylist.set`, toast « Ajouté à « X » » (2.4 s), `bumpPlaylistCount(+1)`. Then **`POST /api/playlist/<id>/tracks` body `{tracks:[String(trackRef)]}`** (api.js:975; `version` omitted for the cross-screen picker). Success: `invalidatePlaylists()` ⇒ debounced (600 ms, coalesced) **`GET /api/me/playlists`** (also resets `warmPlaylists` chain: after list load, `warmPlaylists` fires `X-NS-Background` GETs of `/me/favorites` + up to 25 `/playlist/<id>` 10 s later, 1.5 s apart, api.js/actions.js:560-592). Error: count rolled back; 409 conflict ⇒ `invalidatePlaylists()` + toast with « Réessayer » (retry sends no version); other ⇒ toast « Échec de l'ajout à « X » » + « Réessayer ».
- Status (2026-12-24): the one-tap add closes the menu and says « Ajouté à « X » » at the tap, a tick in the picker leaves it open. Kept: the last playlist is remembered once the server took the title and forgotten on 403/404, so the menu never offers a list that refused.

**10. « Ajouter à une playlist… » (opening the picker)** — trackmenu.js:180-184 → PlaylistPicker.svelte `loadList` → `userPlaylists(force=false)` actions.js:93-124.
- Status (2026-12-21, lot 2a): **SAME** — 0 request for the lists on a warm store; since 2026-12-26 one `GET /api/track/<id>/playlists` marks those that hold the title. Proven by: contract `trackactions/picker-open`, `the_picker_opens_with_one_request_like_the_web`.
- Web: **0 requests when the `playlists` store is already loaded** (returns the store), else **1 `GET /api/me/playlists`** (shared in-flight; also refreshed on tab focus ≤ 1/min, actions.js:149-155); result also feeds `playlistFolders` and `warmPlaylists`. Failure: store stays null ⇒ `listFailed` + retry.

**11. « Créer et ajouter » (new playlist containing this title)** — PlaylistPicker.svelte:205-215 → `createPlaylistFrom` actions.js:967-984 → `postNewPlaylist` 945-960.
- Status (2026-12-21, lot 2a): **SAME** — `POST /api/playlists {folder,title,tracks}` then `GET /api/me/playlists` (INM); an EMPTY new playlist no longer becomes the one-tap target (`postNewPlaylist` sets `lastPlaylist` only with titles). Proven by: contract `trackactions/picker-create`, `a_playlist_made_from_the_picker_sends_what_the_web_sends`, unit `only_a_playlist_made_with_titles_is_the_next_one_tap_target`.
- Web: **`POST /api/playlists` `{title, tracks:[trackRef], folder:null}`** (api.js:964); then `upsertPlaylistLocal` + `lastPlaylist.set` + `invalidatePlaylists()` (⇒ debounced `GET /me/playlists`). Toast « Ajouté à « X » ». Error: toast with « Réessayer ».

**12. « Enregistrer la file en playlist »** — PlaylistPicker `mode="queue"` → `saveQueueAsPlaylist` actions.js:988-1003 ⇒ same `POST /api/playlists {title,tracks:[all queue refs in order],folder:null}` + `invalidatePlaylists()`.
- Status (2026-12-21, lot 2a): **SAME** — the same 2 requests, the queue's titles in order. Proven by: contract `trackactions/queue-save`, `saving_the_queue_sends_what_the_web_sends` (asserts the stored order).

### Replace a dead / wrong title (admin; `isAdmin && CAN_KEEP`, trackmenu.js:186-194 / menu.rs `ctx.admin && ctx.can_keep`)

**13. « Remplacer le titre… » — open sheet = candidates** — ReplaceSheet.svelte `load` (lines 112-135): **`GET /api/replace/candidates/<trackRef>`** (+`?q=<text>` if a manual query) (api.js:1116-1122, `SLOW_GET` 120 s). One request; if the server answers `fallback_auto` the sheet adopts it. Error ⇒ `loadError` + Réessayer. Opening the menu itself costs 0.
Native: `Core::replace_candidates` (mod.rs:451-478) ⇒ `GET /replace/candidates/<ref>[?fallbacks=1][&q=]` (entities.rs:288); KT `loadCandidates`. **SAME** requests. Proven by: fake `the_replacement_sheet_asks_its_candidates_once` (mod.rs:1495, SEQUENCE + query params `q`, `fallbacks=1`); no real-server test of `/replace/candidates/<id>` without `best` (`real_replace.rs` covers only `?best=2`).

**14. Search box « Chercher » / « Chercher aussi ailleurs »** — ReplaceSheet `submitSearch` (re-`load(target, text)`), `searchFallbacks` (lines 77-100): `GET /replace/candidates/<ref>?fallbacks=1&q=<activeQ>` (query order fallbacks, q). Native: `replace_candidates(key, query, fallbacks=true)` (same param order, API entities.rs:296-300). Web skips a new request when the text equals the current query and not loading; **SAME**. Proven: fake (query + `fallbacks` asserted), no real test.
- Status (2026-12-24): **SAME** — a search already on screen is not asked again, and « Chercher aussi ailleurs » sends `q` only when the person typed one: it sent the server's own wording, which drops the server's search by title alone. Proven by: JVM `the_fallback_search_asks_what_the_person_typed_and_nothing_else`; route and parameters: unit `the_replacement_sheet_asks_its_candidates_once`.

**15. « Remplacer » (commit)** — ReplaceSheet `replaceWith` → lib/replace.js `applyReplacement` 71-92.
- Status (2026-12-21, lot 2a): **SAME** — `GET /replace/candidates/{id}`, `POST /replace {from,to}` (`to` = the candidate ROW's uuid, no longer its deezer_id), `GET /me/favorite-ids` (INM), `GET /me/playlists` (INM), `GET /replace/status/{id}` one beat (1 s) after the write, `GET /me/playlists`: 6 requests, the web's order. Failed reads back off `min(15 s, 1 s·2^n)`, 6 misses or 40 reads end the watch, 401/403/404 at once. Proven by: contract `trackactions/replace`, `a_replacement_sends_what_the_web_sends` (uuid asserted against the bench: a contract logs keys, not values); unit `a_replacement_rereads_the_hearts_like_the_web`, `a_stand_in_is_named_by_its_row_uuid_like_the_web`; JVM `a_job_is_first_read_one_beat_after_the_write_like_the_web`, `a_failing_job_read_backs_off_like_the_web`, `a_forgotten_job_is_not_asked_again`. Old core: `to`="3000005".
Web sequence: `stopPreview()`; **`POST /api/replace` `{from:trackRef(target), to:trackRef(candidate)}`** (api.js:1126); on success **immediately** `clearUnavailable`, `invalidatePlaylists()` (debounced `GET /me/playlists`), **`loadFavorites(true)` (`GET /api/me/favorite-ids`)**, success toast; if `r.job`: `watchJob` ⇒ `jobpoll` first read after 1000 ms then `GET /api/replace/status/<job>` every 1 s, doubling delay on failure (cap 15 s), stop after 40 reads or 6 failures (`pollJob max:40,maxFailures:6`, replace.js:197-200); on `ok`: `unavailableChanged()`, toast « Mis à jour dans N playlists et favoris », `invalidatePlaylists()` again; on failure toast « Le remplacement a échoué côté serveur ». POST failure ⇒ toast `e.message`.

**16. « Utiliser un fichier à moi » (replace by upload)** — ReplaceSheet.svelte:166-185 `onFile`: `api.upload(files)` (`POST /api/upload`, multipart) then `replaceWith(r.imported[0])` ⇒ `POST /api/replace`.
- Status (2026-12-21, lot 2b): **SAME** — « Importer mon fichier » (ReplaceSheet.kt, the system file picker): `POST /api/upload` with NO `X-NS-Background` (`Api::upload_file_asked`, Bulk lane on the device), then the replace flow of row 15: 7 requests, the web's order. Proven by: contract `trackactions/replace-upload`, `wire_trackactions.rs::a_replacement_by_my_own_file_sends_what_the_web_sends` (the playlist row reads « Mon titre » after); JVM `TrackActionsModelTest` (7). The picked file is copied under `cache/upload/`, then deleted.

**17. Écoute d'un remplaçant (audition)** — lib/replace.js:35-69 `togglePreview`: `Audio` element on **`GET /api/stream/<trackRef>?q=<quality>`** (api.js:1160), volume from track gain.
- Status (2026-12-21, lot 2b): **SAME** — « Écouter » / « Arrêter l'écoute » on a candidate: ONE `GET /api/stream/{id}?q=<listening quality>`, volume `10^(gain/20)` with normalisation; one candidate at a time, stopped by a second one, a commit, closing or back. Proven by: contract `trackactions/replace-audition`, `a_candidate_heard_sends_what_the_web_sends`. « Auto » maps to no `q` (the web has no « Auto »).

**18. « Supprimer ce titre » (confirm twice)** — ReplaceSheet.svelte:198-225 `removeTrack`: **`DELETE /api/track/<trackRef>`** no body (api.js:1136); success ⇒ `clearUnavailable`, `invalidatePlaylists()`, `loadFavorites(true)`, toast « « X » retiré de la bibliothèque », then `watchJob(job, "La suppression a échoué côté serveur")` (same polling as 15). 409 ⇒ « Ce titre est en fait disponible — rien n'a été supprimé »; other ⇒ « Suppression impossible : cause ».
- Status (2026-12-21, lot 2a): **SAME** — the 6 requests of row 15 with `DELETE /api/track/{id}` (no body); `/me/favorite-ids` is re-read (was missing: 5 requests). Proven by: contract `trackactions/delete`, `a_deletion_sends_what_the_web_sends`.

**19. Suggestions « meilleures remplaçantes » inline in « Indisponibles »** (UnavailableList.svelte `pump`) — **`GET /api/replace/candidates/<id>?best=2`** (api.js:1125, rows on screen, 2 at a time) then apply via row 15. Native: `Core::best_replacements` (mod.rs:483-505) ⇒ `GET …?best=<n>`. **SAME** (request). Proven by: real `real_replace.rs` (COUNT = 1 per row, ≤ n results) and fake `the_safest_stand_ins_are_one_request_with_best` (SEQUENCE).

### Genre / analysis from the menu (admin)

**20. « Étiqueter le genre… »** — trackmenu.js:200-204 → GenreTagSheet.svelte: open: `Promise.all([GET /api/genre/status, GET /api/genre/track/<ref>(errors→null)])` (lines 76-79); tap: **`POST /api/genre/label` `{track:<trackRef>, tag:<id\|null>}`** (api.js:523), toast, then **`GET /api/analysis/<verdictId>`** (`refreshVerdict`, line 146) to push the new verdict to the player; close.
- Status (2026-12-21, lot 2b): **SAME** — `GET /api/genre/track/{id}` and `GET /api/genre/status` TOGETHER (`tokio::join!`; a failed track read opens the sheet untagged), then `POST /api/genre/label {tag,track}`, then `GET /api/analysis/{uuid}` (`label_from_sheet`, `GenresService.sheetLabel`). Proven by: contract `trackactions/genre-tag` (order stable over 4 runs), `a_genre_tagged_from_the_menu_sends_what_the_web_sends` (`hold_until` proves the overlap); JVM `aRowsChipRereadsItsVerdictLikeTheWeb`.

**21. « Télécharger » / « Télécharger en… » / « Retirer le téléchargement »** — trackmenu.js:209-230 → offline.js `downloadTrack` (`GET /api/stream/<ref>?q=<quality>` fetched yielding to playback, then `GET /gain`). Native: `TrackDownloads.download` (offline lot). Offline area; only the menu gating (`ctx.offline && !ctx.remote`) is identical. Proven: none here.
- Status (2026-12-24): **SAME** — settled in [02](02-library-offline.md), A21 and A24.

### Share (ShareSheet.svelte / ShareSheetModel.kt)

**22. « Partager… » — sheet opens, link read** — trackmenu.js:233; ShareSheet.svelte `loadLink` 205-221 on open for a non-episode: **`GET /api/track/<encodeURIComponent(ref)>/share`** (api.js:1031, not cached). Native: `Core::track_share` (mod.rs:696-704) ⇒ `GET /track/<ref>/share`. One request on open, nothing minted. **SAME**. (Web opens on tab "link"; for an episode no link read, on "clip" tab instead — native same per ShareSheetModel doc.) Proven: fake `the_share_sheet_reads_mints_and_downloads_one_request_each` (mod.rs:1688, SEQUENCE); no real test.

**23. « Partager le lien »** — ShareSheet.svelte `shareLink` 252-275: `link || createLink()` ⇒ **`POST /api/track/<ref>/share` body `{}`** only when no live link, then Web Share / copy (« Lien copié »). Native: `Core::create_track_share` (mod.rs:709-722) ⇒ `POST /track/<ref>/share {}` (media.rs:96), then system share sheet. **SAME** sequence. Proven: fake (SEQUENCE); no real test. NB: `Core::share_link("track")` (mod.rs:608-615) does GET-then-POST and is NOT used by the Kotlin sheet (unused code path).

**24. « Révoquer ce lien »** — ShareSheet.svelte `revokeLink` 278: **`DELETE /api/track/<ref>/share`** (api.js:1036, no body), toast « Lien révoqué ». Native: `Core::revoke_track_share` (mod.rs:681-695) ⇒ `DELETE /track/<ref>/share` no body (media.rs:111). **SAME**. Proven: fake only.

**25. « Extrait » — timeline** — ShareSheet.svelte `loadWave` 128-150, only when the clip/file tab opens: **`GET /api/share/waveform/<ref>`** (api.js:886). Native: `Core::share_waveform` (mod.rs:769-800) ⇒ `GET /share/waveform/<ref>` (media.rs:81). **SAME**. Proven: fake `a_clip_reads_its_timeline_once…` (SEQUENCE).

**26. « Extrait » — pré-écoute** — web: an `Audio` element on **`GET /api/stream/<ref>`** (api.js:1160, ShareSheet.svelte:347) routed through the audio graph, plus `primeGains` (`POST /api/gains`, gaincache.js) when not on the link tab (`ensurePreviewGain`).
- Status (2026-12-21, lot 2b): **SAME** — the preview STREAMS the title (`actions/audition.rs`: `GET /api/stream/{id}` on the User lane, 4 MiB read-ahead, a seek past the bytes re-asks with `Range`, never `X-NS-Background`), `POST /api/gains` once per process when normalising. 1 request per sheet (was one clip transcode per range change); 2 after a far seek. Proven by: contracts `trackactions/share-preview`, `share-preview-normalized`, `a_clip_preview_streams_the_title_like_the_web`, `a_normalized_preview_learns_its_loudness_like_the_web`, `a_far_seek_in_a_preview_asks_from_its_byte`; JVM `ShareSheetModelTest` (6).

**27. « Extrait » — enregistrer / envoyer** — web: `shareUrl = api.shareClipUrl(ref, selStart, selEnd, fmt)` = `/api/share/clip/<ref>?start=<x.xxx>&end=<y.yyy>&fmt=<mp3\|m4a\|flac>` (api.js:889-893) used by an `<a download>` navigation or `fetch(url,{credentials})` (ShareSheet.svelte:910-980) or `NSNative.shareFile(url)` (WebView fetches itself); **no `X-NS-Background`**.
- Status (2026-12-21, lot 2b): **SAME** — waveform, then `GET /api/share/clip/…?start=&end=&fmt=` with NO header (`download_asked_to`: Bulk lane on the device for a save, User for a preview). Proven by: contract `trackactions/share-clip`, `a_clip_saved_sends_what_the_web_sends` (old core: `X-NS-Background: 1`).

**28. « Fichier complet »** — `shareFileUrl(ref, fmt)` = `/api/share/file/<ref>[?fmt=mp3\|m4a\|flac]` (api.js:887); `fmt` omitted for « Original ».
- Status (2026-12-21, lot 2b): **SAME** — waveform read first (was missing), then `GET /api/share/file/{id}[?fmt=]` with NO header (`download_asked_to`, Bulk lane on the device). Proven by: contract `trackactions/share-file`, `a_whole_file_saved_sends_what_the_web_sends`.

**29. Episode markers shown on the clip timeline** — ShareSheet.svelte:119 `loadEpisodeMarkers(id)` ⇒ `GET /api/podcast/episode/<id>/markers`. Native: `podcastLoadEpisodeMarkers` ⇒ `GET /podcast/episode/<id>/markers` (podcasts/mod.rs:579). **SAME**. Proven: none.
- Status (2026-12-24): **SAME** — read when the sheet opens on an episode (`ShareSheetModel.kt`), like `loadEpisodeMarkers`. By reading only.

**30. « Liens partagés » (Réglages) list + revoke by id** — SharedLinks.svelte:25,46 ⇒ `GET /api/track-shares`, `DELETE /api/track-shares/<id>`. Native: `Core::shared_links`, `revoke_shared_link` (mod.rs:632-675) ⇒ same routes (media.rs:104,124). **SAME**. Proven: fake `the_shared_links_list_in_one_request_and_revoke_in_one` (mod.rs:1791).

### Radio / credits / navigation / lyrics

**31. « Lancer la radio »** — trackmenu.js:234-238 → `startTrackRadio` actions.js:859-875: **`GET /api/radio/track/<trackRef>`** (api.js:615), then `player.playQueue([track, ...rest(minus seed)], 0, {kind:"radio", id:key})`, toast « Radio lancée » / « Rien à proposer pour cette radio » / « Impossible de lancer la radio : cause ». Playing the queue then triggers the player's own top-ups (`POST /radio/next`…, player inventory).
- Status (2026-12-21, lot 3): **SAME** — `Command::StartTrackRadio {seed}` (FFI `PlayerCommand.StartTrackRadio`): `GET /api/radio/track/<id>` first, the seed plays first, the station's rows follow; Kotlin `TrackActionsPorts.startRadio` now sends it (old: the station's first title played instead of the seed). Proven by: contract `playback/radio`, `wire_playback.rs::a_radio_from_a_title_sends_what_the_web_sends`.
- Status (2026-12-24): « Radio lancée » is said, as on the web. Kept: the context id is `track:<id>`, because a radio's context is `<kind>:<id>` natively (`player/flow.rs`) and that id picks the station.

**32. « Voir les crédits »** — trackmenu.js:255-256 (`CAN_BROWSE`) → CreditsSheet.svelte:35: `api.swr("/track/<trackRef>/credits")` = paint disk copy, **`GET /api/track/<ref>/credits`** (cacheable path) ⇒ 1 request. Native: `Core::track_credits` (entity/mod.rs:478) ⇒ `GET /track/<id>/credits`, copy kept; KT paints `cached_track_credits` first. **SAME**.  Proven: none real (entity unit tests).
- Status (2026-12-24): **SAME** — a library row's id is its `trackRef`. By reading only.

**33. « Aller à l'artiste »** (1 credit = item, ≥2 = submenu) — trackmenu.js:260-276 ⇒ router push `/artist/<entity ref>`; no request itself. Native: `MenuAction::GoToArtist{id}` from `ctx.artists` or `row.artist_refs` (menu.rs ~560-600); same single/sub shape. **SAME** (0 req; the destination screen's requests belong to the entity inventory). Proven: menu unit tests.

**34. « Aller à l'album »** — trackmenu.js:277-282 ⇒ `/album/<ref>`. Native: `GoToAlbum{id: row.album_id}` (shown only if `album_id` non-empty). **SAME**. Proven: menu unit tests.

**35. Paroles (lyrics fetch for the panel / card source)** — lib/lyrics.js:29-42: on the **`playable` ladder signal** (lib/ladder.js, after the audio is under way) **`GET /api/lyrics/<id>`** (cacheable).
- Status (2026-12-21, lot 2b): **SAME, not wire-proven** — the native asks `/lyrics/<id>` only for the title playing with the player open, on the User lane with no header, like the web after `playable`; `Prefetch` would add `X-NS-Background`, which the web does not send. No contract recorded.

**36. Carte à paroles (LyricCard, lyriccard.js)** — pure logic + canvas render, **no network** (cover read from caches). Native: `card_lines/card_toggle/card_texts` (nowplaying/mod.rs:~236-262) port the same rules. **SAME** (0 req). Proven: nowplaying card unit tests.
- Status (2026-12-24): **SAME** — the rules are held by the unit tests of `nowplaying/card.rs`; the web's fixtures are not replayed.

**37. « Signaler / corriger les métadonnées »** — **does not exist in the web menu** (`trackmenu.js` has no such entry; grep of `webapp/src` finds no metadata-report route). **N/A** (neither side).

**38. « Analyser » déclenché depuis le menu** — **does not exist in the web menu**. The only menu-adjacent analysis calls are `GET /api/analysis/<id>` after tagging (row 20) and `trackverdict.js`/`analysis.js` for the player's genre chip. `refusal.js` (sentence map for `X-NS-Error` causes) and `linkrescue.js` (URL rewrite on boot) send no request. **N/A**. Native equivalents: `track_style` (nowplaying/mod.rs:180) player-only.

### Album / artist / playlist cards (buildEntityMenu) and podcast cards

**39. « Lire » (album / playlist / artist card)** — trackmenu.js:291 → `playEntity` actions.js:1073-1087: album ⇒ `GET /api/album/<id>`, playlist ⇒ `GET /api/playlist/<id>`, artist ⇒ `GET /api/radio/artist/<id>`; `player.playQueue(tracks,0,{kind,id})`; empty ⇒ toast « Rien à lire ici »; error ⇒ « Lecture impossible ». Native: `PlayerCommand.PlayEntity` ⇒ `Filler::entity` (player/flow.rs:100-131): same three routes (+ favorites/local/podcast/genre kinds). **SAME**. Proven: none real.
- Status (2026-12-24): **SAME** — the same three routes; an empty set or a failure is said by the player's fault toast. By reading only.

**40. « Ouvrir »** — router push `/<kind>/<ref>`; 0 req. **SAME**.

**41. « Télécharger » (album / playlist)** — actions.js:1061-1070 `downloadEntity` (GET album/playlist then concurrent `downloadTrack`×4). Native: `NzEntityActionsPort.download` ⇒ `downloads.downloadSet`. Offline area.
- Status (2026-12-24): **SAME** — settled in [02](02-library-offline.md), A30.

**42. « Ajouter aux favoris » (album / playlist with `deezer_id`) / « Suivre » (artist)** — trackmenu.js:318-331 → `toggleEntityFavorite` actions.js:811-824: **`POST /api/favorite/<kind>` body `{...meta, <deezer_id\|id>: ref, on}`** (key `deezer_id` when ref is all digits) (api.js:942-947), toast « Ajouté à vos favoris » / « Échec de la mise à jour ».
- Status (2026-12-21, lot 2a): **SAME** — `entity::set_favorite` accepts `playlist` (lot 1d's `set_playlist_favorite`): `POST /api/favorite/playlist {id,on,title}`. Proven by: contract `trackactions/entity-favorite-playlist`, `a_playlist_cards_heart_sends_what_the_web_sends` (old core: « Type inconnu : playlist », no request).
- Status (2026-12-24): a heart just given from a card's menu offers its way back (« Ne plus suivre », « Retirer des favoris ») on the same card, like `entityHeart` (`NzHearts.kept`). Proven by: JVM `aHeartJustGivenOffersItsWayBackOnTheSameCard`.

**43. « Déplacer vers un dossier… » / « Retirer du dossier » (playlist card)** — `movePlaylistTo` ⇒ `PUT /api/playlist-folders/<id|root>/order` (api.js:970). Other area (playlist-management inventory; KT EntityActions states the library's own menu owns them).
- Status (2026-12-24): **SAME** — settled in [01](01-playlists.md), row 34.

**44. Podcast card: « S'abonner et ouvrir » / « S'abonner »** — trackmenu.js:340-364 → `subscribeToPodcast` actions.js:829-843: **`POST /api/podcasts` `{url:"https://www.deezer.com/show/<id>"}`**.
- Status (2026-12-21, lot 2a): **SAME** — a catalogue show card's long press offers « S'abonner et ouvrir » and « S'abonner » (`buildPodcastMenu`); both are ONE `POST /api/podcasts {url: https://www.deezer.com/show/<id>}`, only the first opens. Proven by: JVM `aShowCardOffersTheWebsTwoSubscriptions`, `subscribingIsOneCallAndOnlyOneOfThemOpens` (no contract: `/search/podcasts` needs Deezer).

## Counts

Total inventoried: **44** (rows 1-44).
- SAME: **41** — every row but 4, 37 and 38. By reading or unit test only, no contract: 1-3, 8, 13, 14, 19, 22-25, 29, 30, 32-36, 39-41, 44.
- NATIVE-ONLY: **1** — row 4.
- N/A (on neither side): **2** — rows 37, 38.

## Real-server proof

- `wire_trackactions.rs`: 20 tests against the contracts recorded from the web (heart, thumb and undo, picker, adds, replace, delete, upload, audition, share clip/file/preview, genre tag, card heart, artist dislike).
- `real_dislikes.rs`: one request per tap, the hint on the third, and the thumb in every menu of the title.
- `real_replace.rs`: `?best=2`, the real 409 of a delete. `real_playlists.rs`: picker, create, add. `wire_playback.rs`: the radio of a title.
- On a fake server only: share link GET/POST/DELETE, waveform, « Liens partagés », credits.
