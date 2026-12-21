# 06 — Track / album / artist action menu: web ↔ native BACKEND parity (inventory only)

Read-only inventory. Nothing in the repo was edited. Paths relative to /home/user/Neezer.

Abbreviations
- WEB = webapp/src. `api.js` = lib/api.js (`req`, lines 115-302). `actions.js` = lib/actions.js. `trackmenu.js` = lib/trackmenu.js.
- CORE = mobile/rust/crates/nz-core/src. `actions/mod.rs`, `actions/wire.rs`, `actions/menu.rs`, `actions/lanes.rs`.
- API = desktop/crates/nz-api/src (`client.rs`, `endpoints/*.rs`).
- KT = mobile/android/feature/trackactions/src/main/java/fr/neezer/mobile/feature/trackactions (`TrackActionsModel.kt`, `ShareSheetModel.kt`, `ReplaceSheet.kt`, `EntityActions.kt`, `TrackActionsPorts.kt`).
- "fake" = unit tests in `actions/mod.rs` against `testing.rs`'s fake server (`server.routes()` gives the exact SEQUENCE, but it is NOT the real server).

## G. Transport-level facts that apply to EVERY row (read first)

| # | Web (`api.js#req`) | Native (`client.rs`) | Status |
|---|---|---|---|
| G1 | Per-request deadline: GET 30 s (`GET_DEADLINE_MS`, api.js:60), `SLOW_GET` 120 s for `/replace/candidates/*` (api.js:63,1121,1125); **mutations have NO deadline** (api.js:56-58, 142). | `ANSWER_TIMEOUT = 12 s` on EVERY request incl. POST/DELETE (`client.rs:194`, applied at `client.rs:1649`). | **DIFFERENT, high risk**: replace candidates (server does a live Deezer search + optional yt-dlp), `POST /track/<id>/share` (server archives the title first, api comment media.rs:93), `GET /share/waveform` (ffmpeg decode), `POST /replace`, `DELETE /track/<id>` can all exceed 12 s on a cold server/slow link and fail natively where web succeeds. |
| G2 | GET retried on network failure / 502-504: `attempt < 3` ⇒ up to **4** tries, backoff `min(400·2^n,6000)+jitter` (api.js:14, 199-201, 253-256). Not retried when the deadline fired, when hard-offline, or background. | `MAX_GET_ATTEMPTS = 3` tries (`error.rs:255`), same backoff idea, `Lane::User` GET only (`client.rs:1565-1573`). | DIFFERENT (4 vs 3 tries). Mutations: both never retry. |
| G3 | Headers: `Content-Type: application/json` always (also on bodyless DELETE), `credentials: include`. `X-NS-Background: 1` only when a caller sets it (cache warmer, api.js:556). **No action of this area sets it.** | `Accept`, `Content-Type` only with a body, cookie jar; `X-NS-Background: 1` is added **automatically on `Lane::Bulk/Prefetch`** (`client.rs:1653-1655`). Share file/clip saves use `Lane::Bulk` (`actions/mod.rs:787, 856`). | DIFFERENT for the share-file/clip downloads only (see rows 27-28). All other rows of this area are `Lane::User`, no header = SAME. |
| G4 | After a mutation, the web invalidates NOTHING on disk in `apicache.js`; it refetches through stores (`invalidatePlaylists()` = debounced 600 ms `GET /me/playlists`, `loadFavorites(true)` = `GET /me/favorite-ids`). | Native writes no refetch after add-to-playlist / create-playlist / replace / delete (`actions/mod.rs:373-445,530-545`). Only open `List` rows are patched (`patch_and_write`, mod.rs:915-960) and `last_playlist` is kept in kv. | DIFFERENT (see rows 9, 11, 12, 15, 18). |
| G5 | JSON body key order / names: `{id,on}`, `{from,to}`, `{tracks}` (+`version` only when given), `{title,tracks,folder}`. | Same names (`nz-api` endpoints/library.rs:70,107; entities.rs:315; playlists.rs:36,133). serde_json default map ⇒ alphabetical keys; irrelevant to the server. | SAME |
| G6 | Track ref sent: `trackRef(t) = String(t.id \|\| t.deezer_id)` (trackkey.js:110). | `reference_of(key)` strips the `<source>:` prefix of the row key (`actions/mod.rs:262-267`). For rows with a UUID id both give the UUID. | SAME (UNSURE for a catalogue row whose key has no known prefix — falls back to the key itself). |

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
- Web: guard `CAN_KEEP`; optimistic `favorites.add/remove` + `updateFavTracksCache` (inserts/removes the row in the loaded favourites list store) + `heartTouched` overlay while an id-read is in flight; then `laneWrite("fav:<key>")` ⇒ **`POST /api/favorite` body `{id:<trackRef>, on}`** (api.js:935); ordered per heart, an overtaken tap is not sent; toast « Ajouté aux favoris » only if latest. On error (not superseded): rollback of store + favTracks cache, toast « Le favori n'a pas pu être mis à jour : <cause>. » (no retry button). No refetch after success; disk copies of `/me/favorites` / `/me/favorite-ids` are NOT invalidated.
- Native: `Core::set_track_favorite` (actions/mod.rs:296-326) → `patch_and_write(Flag::Favorite)` (mod.rs:915-960, lanes.rs same coalescing rule) ⇒ **`POST /favorite` `{id: reference_of(key), on}`** (`Api::favorite`, library.rs:70). Optimistic: flips every open `List` row + the process' liked-set, announces to surfaces; rollback on error only if latest. KT `setFavorite` (TrackActionsModel.kt:~402) toasts AFTER success, closes the menu, on failure toast « Échec de la mise à jour du favori : … » **with « Réessayer »** (web has none).
- Differences: (a) web updates the cached favourites LIST (`favTracks`) by insert/remove — native only flips `liked` on rows already open, UNSURE that the Favoris shelf gains/loses the row without a refetch (no code found in actions/ for it); (b) toast timing (web before/after: after for fav, native after); (c) retry button. Request, body, lane order = same.
- **DIFFERENT (minor: list reconciliation + UX)**. Proven by: fake `a_like_flips_every_open_list_before_the_request` (mod.rs:1057) asserts SEQUENCE `["POST /api/favorite"]` + body fields; `rapid_taps_…coalesce` (mod.rs:1119). No real-server test (grep of `nz-core/tests/real_*.rs` finds no `set_track_favorite`).

**6. « Je n'aime pas » / « Retirer de « Je n'aime pas » »** — trackmenu.js:245-252 → `toggleDislike` actions.js:739-794.
- Web: guard `CAN_KEEP`; optimistic `disliked` store + overlay; **if the disliked title is the one playing in a generated queue (`flow, radio, artist-radio, reco, genre-radio`) the player skips it at once (`player.next()`)** (actions.js:753-759); then `laneWrite("dislike:<key>")` ⇒ **`POST /api/dislike` `{id:<trackRef>, on}`** (api.js:930); toast variants (« Titre passé… » if skipped); on error rollback + « Le titre n'a pas pu être écarté : cause ».
- Native: `Core::set_track_dislike` (mod.rs:336-346) ⇒ **`POST /dislike` `{id, on}`** (library.rs:107) via same lane; returns `artist_hint` only when `on` (wire.rs:56). Optimistic only on open `List` rows (`row.disliked`); no process-wide disliked set (only `liked` has `mark_liked`) and **no skip of the playing generated-queue title** (grep: no dislike handling in `player/mod.rs`).
- **DIFFERENT**: missing "skip current title in Flow/radio queue" (changes the following requests: `/flow/next`/`/radio/*` pull); missing global disliked set (other surfaces/player don't flip). Request itself SAME. Proven by: real `real_dislikes.rs` (COUNT = 1 request/tap, hint on 3rd, mute accepted; does not check body fields or skip); fake `a_third_dislike_names_its_artist` (mod.rs:1245).

**7. « Annuler » (toast after a dislike)** — actions.js:776-781 → `toggleDislike(track,{quiet:true})` ⇒ `POST /api/dislike {id,on:false}`, **no toast**. Native: KT `setDislike(false)` (TrackActionsModel.kt:~489) ⇒ same POST, then toast « Ce titre peut de nouveau être proposé ». **DIFFERENT (toast only; request SAME)**. Proven: none.

**8. « Ne plus le recommander »** (toast action on 3rd dislike of an artist) — actions.js:765-774 → **`POST /api/discover/mute` `{provider,id}`** (api.js:450); success toast « <name> ne sera plus recommandé », error toast with cause (no retry). Native: KT `muteArtist` (TrackActionsModel.kt:~516) → `Core::mute_artist` (discovery/mod.rs:1140) ⇒ `POST /discover/mute {provider,id}` (discovery/wire.rs:277), adds « Réessayer ». **SAME** (request). Proven by: real `real_dislikes.rs` (COUNT = 1, accepted by real server, not shown again).

### Playlists (request side only)

**9. « Ajouter à « <dernière> » » (one tap) and a tick in the picker** — trackmenu.js:166-177 (entry only if the `playlists` store holds that playlist and `editable`), PlaylistPicker.svelte:169-182 → `addTrackToPlaylist` actions.js:903-937.
- Web: BEFORE any request: `lastPlaylist.set`, toast « Ajouté à « X » » (2.4 s), `bumpPlaylistCount(+1)`. Then **`POST /api/playlist/<id>/tracks` body `{tracks:[String(trackRef)]}`** (api.js:975; `version` omitted for the cross-screen picker). Success: `invalidatePlaylists()` ⇒ debounced (600 ms, coalesced) **`GET /api/me/playlists`** (also resets `warmPlaylists` chain: after list load, `warmPlaylists` fires `X-NS-Background` GETs of `/me/favorites` + up to 25 `/playlist/<id>` 10 s later, 1.5 s apart, api.js/actions.js:560-592). Error: count rolled back; 409 conflict ⇒ `invalidatePlaylists()` + toast with « Réessayer » (retry sends no version); other ⇒ toast « Échec de l'ajout à « X » » + « Réessayer ».
- Native: `Core::add_to_playlist` (mod.rs:368-406) ⇒ **`POST /playlist/<id>/tracks` `{tracks:[reference_of(key)]}`**, `version=None` (wire.rs:82-91, playlists.rs:133). Records `last_playlist` only AFTER success (web: before). On 403/404 forgets last playlist. KT `addToPlaylist` (TrackActionsModel.kt:~565): toast after success, « Réessayer » on error with cause, in-flight guard. **No `GET /me/playlists` refetch afterwards, no 409 handling** (api error is shown as cause; no conflict toast; no reload).
- **DIFFERENT**: (a) missing post-success `GET /me/playlists` (+ warm chain) ⇒ library/sidebar counts are stale until next open; (b) last-playlist remembered after, not before; (c) no 409 branch. Body/route SAME. Proven by: real `real_playlists.rs:~171` (`costs!` ⇒ COUNT = 1 for the add) + fake `adding_a_title_appends_once_and_remembers_the_playlist` (mod.rs:1373, SEQUENCE on fake). Nothing proves "no refetch" matches web.

**10. « Ajouter à une playlist… » (opening the picker)** — trackmenu.js:180-184 → PlaylistPicker.svelte `loadList` → `userPlaylists(force=false)` actions.js:93-124.
- Web: **0 requests when the `playlists` store is already loaded** (returns the store), else **1 `GET /api/me/playlists`** (shared in-flight; also refreshed on tab focus ≤ 1/min, actions.js:149-155); result also feeds `playlistFolders` and `warmPlaylists`. Failure: store stays null ⇒ `listFailed` + retry.
- Native: `Core::menu_playlists` (mod.rs:262-275) **always 1 `GET /me/playlists`** (even when a copy exists: KT paints `cachedPlaylists()` first, then always asks, TrackActionsModel.kt:~606-640), writes disk copy; does not read folders/`warm`.
- **DIFFERENT**: native costs 1 request per open where web costs 0 when warm; no `warmPlaylists` background pass natively (acceptable, but request set differs). Proven by: real `real_playlists.rs:117` (COUNT 1, `costs!` cites « the web app sends 1 »; true only on a cold store) + fake `the_picker_asks_once_then_paints_from_the_device` (mod.rs:1331, SEQUENCE `GET /api/me/playlists`).

**11. « Créer et ajouter » (new playlist containing this title)** — PlaylistPicker.svelte:205-215 → `createPlaylistFrom` actions.js:967-984 → `postNewPlaylist` 945-960.
- Web: **`POST /api/playlists` `{title, tracks:[trackRef], folder:null}`** (api.js:964); then `upsertPlaylistLocal` + `lastPlaylist.set` + `invalidatePlaylists()` (⇒ debounced `GET /me/playlists`). Toast « Ajouté à « X » ». Error: toast with « Réessayer ».
- Native: `Core::create_playlist` (mod.rs:411-425) ⇒ `POST /playlists {title, tracks:[refs], folder:null}` (playlists.rs:36); writes last_playlist; **no list refetch / no local upsert into the library list** (UNSURE whether Kotlin's `NzLibrary.after(...)` does elsewhere; not in this module).
- **DIFFERENT** (missing refetch). Proven by: real `real_playlists.rs:~140` (COUNT 1 + page shows the 3 titles — checks the server stored them, a genuine real check of the ref format).

**12. « Enregistrer la file en playlist »** — PlaylistPicker `mode="queue"` → `saveQueueAsPlaylist` actions.js:988-1003 ⇒ same `POST /api/playlists {title,tracks:[all queue refs in order],folder:null}` + `invalidatePlaylists()`. Native: KT `saveQueue` → `Core::create_playlist(name, keys)` ⇒ same POST (refs through `references()` wire.rs:78-86). **DIFFERENT** (same refetch gap as 11). Web also reads `get(player).queue` mapped through `trackRef`, native passes keys from the queue snapshot. Proven: as 11 (fake only for the queue mode).

### Replace a dead / wrong title (admin; `isAdmin && CAN_KEEP`, trackmenu.js:186-194 / menu.rs `ctx.admin && ctx.can_keep`)

**13. « Remplacer le titre… » — open sheet = candidates** — ReplaceSheet.svelte `load` (lines 112-135): **`GET /api/replace/candidates/<trackRef>`** (+`?q=<text>` if a manual query) (api.js:1116-1122, `SLOW_GET` 120 s). One request; if the server answers `fallback_auto` the sheet adopts it. Error ⇒ `loadError` + Réessayer. Opening the menu itself costs 0.
Native: `Core::replace_candidates` (mod.rs:451-478) ⇒ `GET /replace/candidates/<ref>[?fallbacks=1][&q=]` (entities.rs:288); KT `loadCandidates`. **SAME** requests; **G1** (12 s vs 120 s). Proven by: fake `the_replacement_sheet_asks_its_candidates_once` (mod.rs:1495, SEQUENCE + query params `q`, `fallbacks=1`); no real-server test of `/replace/candidates/<id>` without `best` (`real_replace.rs` covers only `?best=2`).

**14. Search box « Chercher » / « Chercher aussi ailleurs »** — ReplaceSheet `submitSearch` (re-`load(target, text)`), `searchFallbacks` (lines 77-100): `GET /replace/candidates/<ref>?fallbacks=1&q=<activeQ>` (query order fallbacks, q). Native: `replace_candidates(key, query, fallbacks=true)` (same param order, API entities.rs:296-300). Web skips a new request when the text equals the current query and not loading; native `searchReplace` always reloads (UNSURE: no dedupe found in KT). **SAME** (+G1). Proven: fake (query + `fallbacks` asserted), no real test.

**15. « Remplacer » (commit)** — ReplaceSheet `replaceWith` → lib/replace.js `applyReplacement` 71-92.
Web sequence: `stopPreview()`; **`POST /api/replace` `{from:trackRef(target), to:trackRef(candidate)}`** (api.js:1126); on success **immediately** `clearUnavailable`, `invalidatePlaylists()` (debounced `GET /me/playlists`), **`loadFavorites(true)` (`GET /api/me/favorite-ids`)**, success toast; if `r.job`: `watchJob` ⇒ `jobpoll` first read after 1000 ms then `GET /api/replace/status/<job>` every 1 s, doubling delay on failure (cap 15 s), stop after 40 reads or 6 failures (`pollJob max:40,maxFailures:6`, replace.js:197-200); on `ok`: `unavailableChanged()`, toast « Mis à jour dans N playlists et favoris », `invalidatePlaylists()` again; on failure toast « Le remplacement a échoué côté serveur ». POST failure ⇒ toast `e.message`.
Native: `Core::replace` (mod.rs:525-534) ⇒ `POST /replace {from: reference_of(key), to: candidate.id}` where `candidate.id = track.deezer_id.to_string()` (wire.rs candidate(), doc says "row UUID or provider id" but code always uses deezer_id; for an upload deezer_id is the row UUID per nz-model comment, for a library Deezer row web sends `id` UUID, native sends the Deezer number — server accepts both, UNSURE for local rows with both). KT `commitReplace` (TrackActionsModel.kt:~770): toast « Remplacement en cours… », `watchJob` **polls `GET /replace/status/<job>` immediately (no initial 1 s delay), fixed 1 s beat, 40 polls, gives up after 3 consecutive failures** (web 6, with doubling), final « Le travail continue… » toast on timeout (web silent). **No `GET /me/playlists`, no `GET /me/favorite-ids` refetch, no `unavailableChanged`**.
**DIFFERENT**: missing refetches (playlist counts / hearts stale), first status read timing, failure tolerance 3 vs 6, no backoff, candidate ref value. Proven by: fake `replacing_a_title_answers_a_job_then_its_report` (mod.rs:1532, SEQUENCE POST then status); real: none for `POST /replace` / `/replace/status` (real_replace.rs checks only best/delete/probe/download).

**16. « Utiliser un fichier à moi » (replace by upload)** — ReplaceSheet.svelte:166-185 `onFile`: `api.upload(files)` (`POST /api/upload`, multipart) then `replaceWith(r.imported[0])` ⇒ `POST /api/replace`. Native: no such control in `ReplaceSheet.kt` (grep: no upload/preview text); `Api::upload_file` exists (library/mod.rs:1016) but is not wired to the sheet. **MISSING** (UNSURE only on whether a different surface exposes it). Proven: none.

**17. Écoute d'un remplaçant (audition)** — lib/replace.js:35-69 `togglePreview`: `Audio` element on **`GET /api/stream/<trackRef>?q=<quality>`** (api.js:1160), volume from track gain. Native: not in `ReplaceSheet.kt`. **MISSING**. Proven: none.

**18. « Supprimer ce titre » (confirm twice)** — ReplaceSheet.svelte:198-225 `removeTrack`: **`DELETE /api/track/<trackRef>`** no body (api.js:1136); success ⇒ `clearUnavailable`, `invalidatePlaylists()`, `loadFavorites(true)`, toast « « X » retiré de la bibliothèque », then `watchJob(job, "La suppression a échoué côté serveur")` (same polling as 15). 409 ⇒ « Ce titre est en fait disponible — rien n'a été supprimé »; other ⇒ « Suppression impossible : cause ».
Native: `Core::delete_track` (mod.rs:507-523) ⇒ `DELETE /track/<ref>` no body (entities.rs:332, `send(...None)`); KT `deleteTarget` (TrackActionsModel.kt:~830): toast, `watchJob` polling (same native differences as row 15), 409 → same sentence. Missing the two refetches (`/me/playlists`, `/me/favorite-ids`). **DIFFERENT** (same as 15). Proven by: real `real_replace.rs` (COUNT = 1, real 409 `Conflict` when Deezer cannot confirm, nothing removed) — the success path + job never exercised on the real server.

**19. Suggestions « meilleures remplaçantes » inline in « Indisponibles »** (UnavailableList.svelte `pump`) — **`GET /api/replace/candidates/<id>?best=2`** (api.js:1125, rows on screen, 2 at a time) then apply via row 15. Native: `Core::best_replacements` (mod.rs:483-505) ⇒ `GET …?best=<n>`. **SAME** (request). Proven by: real `real_replace.rs` (COUNT = 1 per row, ≤ n results) and fake `the_safest_stand_ins_are_one_request_with_best` (SEQUENCE).

### Genre / analysis from the menu (admin)

**20. « Étiqueter le genre… »** — trackmenu.js:200-204 → GenreTagSheet.svelte: open: `Promise.all([GET /api/genre/status, GET /api/genre/track/<ref>(errors→null)])` (lines 76-79); tap: **`POST /api/genre/label` `{track:<trackRef>, tag:<id\|null>}`** (api.js:523), toast, then **`GET /api/analysis/<verdictId>`** (`refreshVerdict`, line 146) to push the new verdict to the player; close.
Native: `genres::track` (genres/mod.rs:445-480): if the vocabulary is not loaded, device copy else `GET /genre/status`, then `GET /genre/track/<ref>` — **sequential**, and a failing `genre/track` is fatal (web tolerates it); `genres::label` (mod.rs:490) ⇒ `POST /genre/label {track, tag:<i64\|null>}` (genres/wire.rs:283). No `GET /analysis/<id>` after the label in this module; Kotlin `trackStyle` (`GET /analysis/<id>`, nowplaying/mod.rs:180) is only called by the player — UNSURE it runs after tagging. Entry shown only when the shell installs the genre door (`TrackActions.kt:215`) — UNSURE it is installed in the release app.
**DIFFERENT** (sequential vs parallel reads; missing post-tag verdict refresh; strict failure). Proven: none for this path (`real_genres.rs` is the studio, not the sheet).

**21. « Télécharger » / « Télécharger en… » / « Retirer le téléchargement »** — trackmenu.js:209-230 → offline.js `downloadTrack` (`GET /api/stream/<ref>?q=<quality>` fetched yielding to playback, then `GET /gain`). Native: `TrackDownloads.download` (offline lot). **UNSURE / OUT OF AREA** — belongs to the offline-store inventory; only the menu gating (`ctx.offline && !ctx.remote`) is identical. Proven: none here.

### Share (ShareSheet.svelte / ShareSheetModel.kt)

**22. « Partager… » — sheet opens, link read** — trackmenu.js:233; ShareSheet.svelte `loadLink` 205-221 on open for a non-episode: **`GET /api/track/<encodeURIComponent(ref)>/share`** (api.js:1031, not cached). Native: `Core::track_share` (mod.rs:696-704) ⇒ `GET /track/<ref>/share`. One request on open, nothing minted. **SAME** (+G1). (Web opens on tab "link"; for an episode no link read, on "clip" tab instead — native same per ShareSheetModel doc.) Proven: fake `the_share_sheet_reads_mints_and_downloads_one_request_each` (mod.rs:1688, SEQUENCE); no real test.

**23. « Partager le lien »** — ShareSheet.svelte `shareLink` 252-275: `link || createLink()` ⇒ **`POST /api/track/<ref>/share` body `{}`** only when no live link, then Web Share / copy (« Lien copié »). Native: `Core::create_track_share` (mod.rs:709-722) ⇒ `POST /track/<ref>/share {}` (media.rs:96), then system share sheet. **SAME** sequence (+G1: the server archives the title first, can take > 12 s on a cold track). Proven: fake (SEQUENCE); no real test. NB: `Core::share_link("track")` (mod.rs:608-615) does GET-then-POST and is NOT used by the Kotlin sheet (unused code path).

**24. « Révoquer ce lien »** — ShareSheet.svelte `revokeLink` 278: **`DELETE /api/track/<ref>/share`** (api.js:1036, no body), toast « Lien révoqué ». Native: `Core::revoke_track_share` (mod.rs:681-695) ⇒ `DELETE /track/<ref>/share` no body (media.rs:111). **SAME**. Proven: fake only.

**25. « Extrait » — timeline** — ShareSheet.svelte `loadWave` 128-150, only when the clip/file tab opens: **`GET /api/share/waveform/<ref>`** (api.js:886). Native: `Core::share_waveform` (mod.rs:769-800) ⇒ `GET /share/waveform/<ref>` (media.rs:81). **SAME** (+G1: ffmpeg decode, 12 s is tight). Proven: fake `a_clip_reads_its_timeline_once…` (SEQUENCE).

**26. « Extrait » — pré-écoute** — web: an `Audio` element on **`GET /api/stream/<ref>`** (api.js:1160, ShareSheet.svelte:347) routed through the audio graph, plus `primeGains` (`POST /api/gains`, gaincache.js) when not on the link tab (`ensurePreviewGain`). Native: downloads the **clip** itself `GET /share/clip/<ref>?start=&end=&fmt=` on `Lane::User` (`download_share_clip(..., preview=true)`, mod.rs:821-862) and plays that file with MediaPlayer; no `/stream`, no `/gains`. **DIFFERENT** (different route, different bytes, different cost: a clip transcode on every range change vs. a streamed seek on an already-archived file). Proven: fake only.

**27. « Extrait » — enregistrer / envoyer** — web: `shareUrl = api.shareClipUrl(ref, selStart, selEnd, fmt)` = `/api/share/clip/<ref>?start=<x.xxx>&end=<y.yyy>&fmt=<mp3\|m4a\|flac>` (api.js:889-893) used by an `<a download>` navigation or `fetch(url,{credentials})` (ShareSheet.svelte:910-980) or `NSNative.shareFile(url)` (WebView fetches itself); **no `X-NS-Background`**. Native: `download_share_clip(..., preview=false)` ⇒ same URL (same 3-decimal format, mod.rs:845-850) but on `Lane::Bulk` ⇒ **`X-NS-Background: 1`** + 12 s ANSWER_TIMEOUT cap does not apply to a Bulk download? (`download_to` uses its own path, client.rs:810+; UNSURE). Range checks (0 ≤ start < end ≤ 600 s) done client-side. **DIFFERENT** (header, lane). Arguably intentional per rule 1; but it is not "exactly the same request". Proven: fake `a_clip_reads_its_timeline_once…` (range check + URL; SEQUENCE).

**28. « Fichier complet »** — `shareFileUrl(ref, fmt)` = `/api/share/file/<ref>[?fmt=mp3\|m4a\|flac]` (api.js:887); `fmt` omitted for « Original ». Native: `download_share_file` (mod.rs:733-766) ⇒ `/share/file/<ref>[?fmt=…]` on `Lane::Bulk` (⇒ `X-NS-Background: 1`; web none). **DIFFERENT** (header/lane as 27). Proven: fake.

**29. Episode markers shown on the clip timeline** — ShareSheet.svelte:119 `loadEpisodeMarkers(id)` ⇒ `GET /api/podcast/episode/<id>/markers`. Native: `podcastLoadEpisodeMarkers` ⇒ `GET /podcast/episode/<id>/markers` (podcasts/mod.rs:579). **SAME** (UNSURE on call timing: web calls on open for episodes; KT port `episodeMarkers`). Proven: none.

**30. « Liens partagés » (Réglages) list + revoke by id** — SharedLinks.svelte:25,46 ⇒ `GET /api/track-shares`, `DELETE /api/track-shares/<id>`. Native: `Core::shared_links`, `revoke_shared_link` (mod.rs:632-675) ⇒ same routes (media.rs:104,124). **SAME**. Proven: fake `the_shared_links_list_in_one_request_and_revoke_in_one` (mod.rs:1791).

### Radio / credits / navigation / lyrics

**31. « Lancer la radio »** — trackmenu.js:234-238 → `startTrackRadio` actions.js:859-875: **`GET /api/radio/track/<trackRef>`** (api.js:615), then `player.playQueue([track, ...rest(minus seed)], 0, {kind:"radio", id:key})`, toast « Radio lancée » / « Rien à proposer pour cette radio » / « Impossible de lancer la radio : cause ». Playing the queue then triggers the player's own top-ups (`POST /radio/next`…, player inventory).
Native: KT Ports.kt:284-300 → if the seed is the title playing: `PlayerCommand.StartRadio{kind:"track", id}` ⇒ core `start_radio` (player/mod.rs:2693-2760) ⇒ `GET /radio/track/<id>` (flow.rs:150), **replaces only the upcoming queue and keeps the current title** and filters `exclude`/`heard`; else queues the row itself with the radio context and lets the player append. Request on the tap = SAME route, **but the queue effect and the "no instant play of a non-playing seed before the GET returns" differ** (web: nothing plays until the GET answers; native: the seed plays at once, then the GET) and the native filters already-heard titles. Error toast is a player fault line (« Hors ligne : la radio… »). **DIFFERENT** (behaviour/timing; same first request). Proven: real `real_nowplaying.rs` covers `similar_tracks`? (UNSURE) — no real test of `StartRadio`; unit tests `player/tests/rules.rs:1921,1952`.

**32. « Voir les crédits »** — trackmenu.js:255-256 (`CAN_BROWSE`) → CreditsSheet.svelte:35: `api.swr("/track/<trackRef>/credits")` = paint disk copy, **`GET /api/track/<ref>/credits`** (cacheable path) ⇒ 1 request. Native: `Core::track_credits` (entity/mod.rs:478) ⇒ `GET /track/<id>/credits`, copy kept; KT paints `cached_track_credits` first. **SAME**. UNSURE: the Kotlin credits sheet passes `row.id` vs web `trackRef` (id\|\|deezer_id) — equal for library rows. Proven: none real (entity unit tests).

**33. « Aller à l'artiste »** (1 credit = item, ≥2 = submenu) — trackmenu.js:260-276 ⇒ router push `/artist/<entity ref>`; no request itself. Native: `MenuAction::GoToArtist{id}` from `ctx.artists` or `row.artist_refs` (menu.rs ~560-600); same single/sub shape. **SAME** (0 req; the destination screen's requests belong to the entity inventory). Proven: menu unit tests.

**34. « Aller à l'album »** — trackmenu.js:277-282 ⇒ `/album/<ref>`. Native: `GoToAlbum{id: row.album_id}` (shown only if `album_id` non-empty). **SAME**. Proven: menu unit tests.

**35. Paroles (lyrics fetch for the panel / card source)** — lib/lyrics.js:29-42: on the **`playable` ladder signal** (lib/ladder.js, after the audio is under way) **`GET /api/lyrics/<id>`** (cacheable). Native: `Core::lyrics` (nowplaying/mod.rs:150) ⇒ `GET /lyrics/<reference_of(key)>` via `fetch_text` on **`Lane::User`** (nowplaying/wire.rs:30-35, 62) and Kotlin decides when to ask; `Api::lyrics_on(Lane::Prefetch)` exists (entities.rs:101, documented as the right lane) but is not used. **DIFFERENT** (lane/priority: rule 1 — web waits for `playable`; native competes at User priority; also `api.bytes` bypasses the `get` offline-cache path and keeps its own kv copy). Proven: real `real_nowplaying.rs:56` (decodes real lyrics for favourites + playlist keys; no priority/lane assertion).

**36. Carte à paroles (LyricCard, lyriccard.js)** — pure logic + canvas render, **no network** (cover read from caches). Native: `card_lines/card_toggle/card_texts` (nowplaying/mod.rs:~236-262) port the same rules. **SAME** (0 req). Proven: nowplaying card unit tests (not diffed against `webapp/test` fixtures here — UNSURE).

**37. « Signaler / corriger les métadonnées »** — **does not exist in the web menu** (`trackmenu.js` has no such entry; grep of `webapp/src` finds no metadata-report route). **N/A** (neither side).

**38. « Analyser » déclenché depuis le menu** — **does not exist in the web menu**. The only menu-adjacent analysis calls are `GET /api/analysis/<id>` after tagging (row 20) and `trackverdict.js`/`analysis.js` for the player's genre chip. `refusal.js` (sentence map for `X-NS-Error` causes) and `linkrescue.js` (URL rewrite on boot) send no request. **N/A**. Native equivalents: `track_style` (nowplaying/mod.rs:180) player-only.

### Album / artist / playlist cards (buildEntityMenu) and podcast cards

**39. « Lire » (album / playlist / artist card)** — trackmenu.js:291 → `playEntity` actions.js:1073-1087: album ⇒ `GET /api/album/<id>`, playlist ⇒ `GET /api/playlist/<id>`, artist ⇒ `GET /api/radio/artist/<id>`; `player.playQueue(tracks,0,{kind,id})`; empty ⇒ toast « Rien à lire ici »; error ⇒ « Lecture impossible ». Native: `PlayerCommand.PlayEntity` ⇒ `Filler::entity` (player/flow.rs:100-131): same three routes (+ favorites/local/podcast/genre kinds). **SAME** (UNSURE: toasts/error wording and the artist radio exclusion filter). Proven: none real.

**40. « Ouvrir »** — router push `/<kind>/<ref>`; 0 req. **SAME**.

**41. « Télécharger » (album / playlist)** — actions.js:1061-1070 `downloadEntity` (GET album/playlist then concurrent `downloadTrack`×4). Native: `NzEntityActionsPort.download` ⇒ `downloads.downloadSet`. **UNSURE / OUT OF AREA** (offline inventory).

**42. « Ajouter aux favoris » (album / playlist with `deezer_id`) / « Suivre » (artist)** — trackmenu.js:318-331 → `toggleEntityFavorite` actions.js:811-824: **`POST /api/favorite/<kind>` body `{...meta, <deezer_id\|id>: ref, on}`** (key `deezer_id` when ref is all digits) (api.js:942-947), toast « Ajouté à vos favoris » / « Échec de la mise à jour ». Native: `Core::set_favorite(kind,id,on,meta)` (entity/mod.rs:535-575) ⇒ `Api::favorite_entity` (library.rs:81, same key rule); **only `artist` and `album` accepted — `playlist` returns `Invalid « Type inconnu »`** while `entityEntries` (EntityActions.kt:79-80) offers « Ajouter aux favoris » on a playlist card with a `deezerId`. Meta: web `entityMeta` album = `{title, artist, artist_id}`, artist/playlist = `{title}`; native `favorite_meta` identical. Native also flips the device copy and rolls back. **DIFFERENT** (playlist favourites broken natively; request otherwise SAME). Proven: entity unit tests only; no real test.

**43. « Déplacer vers un dossier… » / « Retirer du dossier » (playlist card)** — `movePlaylistTo` ⇒ `PUT /api/playlist-folders/<id|root>/order` (api.js:970). **OUT OF AREA** (playlist-management inventory; KT EntityActions states the library's own menu owns them).

**44. Podcast card: « S'abonner et ouvrir » / « S'abonner »** — trackmenu.js:340-364 → `subscribeToPodcast` actions.js:829-843: **`POST /api/podcasts` `{url:"https://www.deezer.com/show/<id>"}`**. Native: `Core::subscribe_podcast(url)` (podcasts/mod.rs:169) via SearchModel `openShow` (subscribe + open only). There is **no separate « S'abonner » (subscribe without opening)** native entry (UNSURE: the search card « + »). **DIFFERENT (UNSURE)**; URL building `ShowCard::subscribe_url` not diffed here.

## Counts

Total inventoried: **44** (rows 1-44).
- SAME: **19** — rows 1, 2, 3, 8, 13, 14, 19, 22, 23, 24, 25, 29, 30, 32, 33, 34, 36, 39, 40 (several only modulo G1/G2).
- DIFFERENT: **17** — rows 5, 6, 7, 9, 10, 11, 12, 15, 18, 20, 26, 27, 28, 31, 35, 42, 44.
- MISSING (native lacks a web action): **2** — rows 16, 17.
- NATIVE-ONLY: **1** — row 4.
- UNSURE / out of this area (offline, folders): **3** — rows 21, 41, 43.
- N/A (does not exist on web either): **2** — rows 37, 38.

## Real-server proof coverage (honest)

- `nz-core/tests/real_dislikes.rs`: dislike ×3 + mute + undo, **COUNT** (1 request per tap) + hint shape. No body/route/header sequence assert.
- `nz-core/tests/real_replace.rs`: `?best=2` (COUNT 1), `DELETE /track/<id>` (COUNT 1, real 409), `probe` (COUNT 2), `download([..],"prefetch")` (COUNT 1). **Never** `POST /replace`, `GET /replace/status/<job>`, `GET /replace/candidates/<id>` (without best), upload, nor the success path of the DELETE job.
- `nz-core/tests/real_playlists.rs`: picker `menu_playlists` (COUNT 1), `create_playlist` with 3 refs (COUNT 1 + real page), `add_to_playlist` (COUNT 1). COUNT only, no sequence.
- `nz-core/tests/real_nowplaying.rs`: lyrics for favourites/playlist keys (decode only).
- **No real test** for: favourite/unfavourite track, entity favourite, share link GET/POST/DELETE, waveform, clip/file download, track-shares list, credits sheet, genre-tag sheet, radio from the menu.
- All SEQUENCE assertions (`server.routes()`) are in unit tests on a **fake** server (`actions/testing.rs`), so they prove native-vs-spec, not native-vs-real-server nor native-vs-web.

## Top divergences by risk

1. **G1 — 12 s `ANSWER_TIMEOUT` on every native request vs web 30 s GET / 120 s `SLOW_GET` / no limit on mutations**: replace candidates, `POST /track/<id>/share` (archives first), waveform decode, `POST /replace` and `DELETE /track/<id>` can fail natively on a cold server or mobile link where web succeeds.
2. **Rows 15/18 — replace & delete never refetch `/me/playlists` + `/me/favorite-ids`** (web: right after POST, again at job end) and the job poll differs (first read immediate, flat 1 s, gives up after 3 failed reads vs web 1 s then doubling, 6 failures): counts/hearts stale after a swap; no real test of `POST /replace` or `/replace/status`.
3. **Rows 9/11/12 — add-to-playlist / create-playlist never refetch `GET /me/playlists`** (web: debounced 600 ms refetch + 409 conflict path), last-playlist stored after success not before; picker costs 1 GET per open where web costs 0 when warm.
4. **Row 6 — dislike lacks the "skip the playing title in Flow/radio/reco queue" and the process-wide `disliked` set**; undo toast differs (row 7). Real test checks counts only.
5. **Row 42 — native `set_favorite` rejects `kind=playlist`** while the card menu offers « Ajouter aux favoris » on playlists (guaranteed `Invalid` error). Plus rows 16/17: replace sheet has no « fichier à moi » upload and no audition, and rows 26-28: share preview plays a server-cut clip file instead of `/stream/<ref>`, and clip/file saves go on `Lane::Bulk` with `X-NS-Background: 1` (web sends none). Also row 35: lyrics fetched on `Lane::User` instead of waiting for the `playable` ladder (rule 1).
