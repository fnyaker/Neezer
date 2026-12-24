# Providers, access, accounts

Reference notes for agents working on this area. Read [CLAUDE.md](../../CLAUDE.md) first: its process and rules apply here. Other areas: [docs/agents/](./).

**Providers (multi-provider, lots A–N)** (`neezer/providers/`, `neezer/sources.py`, reference `docs/multi-provider.md`).
Deezer and YouTube are two instances of one interface. Lot A laid the ground; the later lots wired
it to the hot paths, and the rules below are the current contract:

- `providers/base.py` is the interface (`Provider`: id of at most 16 lowercase letters/digits, `role`
  main|fallback, `capabilities`, `available()` with no network, `health()`, `config_schema()`; values are plain
  dicts), `errors.py` carries the rule "a failure is never a verdict" (only `NotFound`/`Gone` may mark a
  SOURCE unavailable), `registry.py` is `app.providers` (order and switches in `Meta` `prov.order` /
  `prov.<id>.on`, third parties through the `neezer.providers` entry points, a broken one is logged and
  skipped), `fake.py` is the test provider (real 0.2 s WAV, `gone`, outages, a per-method call counter;
  `tests/multi_helpers.py`). `app.deezer` is untouched.
- Schema `20261020`: `track_source` (PK `(provider, ref)`, index on `track`), `entity_ref` (`(kind, provider,
  ref)` to a UUID, no FK) and `provider_account`, filled from `deezer_id` / `youtube_id` by plain
  `INSERT ... SELECT` (idempotent; no existing row is touched). The legacy columns stay and are written too.
- `sources.attach` is the ONE general writer (idempotent, a ref belongs to one title, fills an empty legacy
  column); the importers use `attach_new` / `attach_entity`, one conflict-ignoring `INSERT` each and only when
  a row is CREATED (a first import costs one statement more per track, a re-sync none). **Lists never read
  `track_source`**; `for_tracks` is one statement per 500 ids.
- Identity: `ids.entity_uuid(provider, kind, ref)` gives Deezer's and YouTube's exact historical UUIDs
  (pinned by literals) and `uuid5(NS_PROVIDER, "<p>:<kind>:<ref>")` to anyone else;
  `webui/refs.resolve_ref` prefers what `track_source`/`entity_ref` know, and `resolve_tracks` accepts
  `<provider>:<ref>` beside UUIDs and Deezer ids in at most two statements.

## Ajouter une source

One file: a class that extends `providers.base.Provider`, its `id` (at most 16 lowercase letters/digits, for good: the
UUIDs derive from it), `name`, `role`, `capabilities`, and an entry point `neezer.providers` in its package. Nothing
else is written: no screen, route, migration or client names it. The least there is (`search`, `offers`, `fetch`) is
`tests/toy_source/sifflet.py`, under 30 lines; `tests/test_toy_source.py` installs it, uses it and counts what else names it (0),
the native core plays it (`real_one_source.rs`), and `tests/test_source_names.py` (the clients: `test_client_names.py`) lists every name of a built-in source left in
the server and the clients, with its reason: a new one fails. It is opened to everyone once, when first seen; the
admin's grants decide after that. `providers/fake.py` is the example, `tests/test_one_source.py` (`FakeAlone`) the proof:
a real server on it alone, from the invitation to the releases, without one request to anybody else.

| Write | And it brings |
|---|---|
| `search`, `offers`, `fetch` (SEARCH, AUDIO) | search, play, like, playlists, download, offline, Subsonic, cast, party, the fallback order, auto-match, the import of anybody's playlist |
| `fetch_cover` | its titles' covers |
| `open_stream` | the first play heard from its first bytes instead of once whole |
| `get_album`, `get_artist`, `get_artist_albums`, `get_playlist` (CATALOG) | the pages of what the library does not hold (`webui/catalogpage.py`) |
| `parse_link`, `get_playlist` (LINKS) | its links pasted in the search box or in « Importer une playlist » |
| `artist_releases`, `similar_artists`, `artist_top` (RELATED) | the « Nouveautés » shelf, the artists and titles to discover, the far end of the Flow, « who is close » |
| `search_playlists`, `playlist_titles` | the Explorer's finds by style |
| `popular_artists`, `fetch_artist_picture`, `fetch_album_cover` | its artists in the onboarding, their portraits, the covers of what is not here |
| `sign_in`, `library` (LIBRARY) | an account linked from « Mes comptes » and its library imported |
| `track_by_isrc` | an imported line matched without a search |
| `archive`, `queue_archive`, `first_play`, `adopt` | only for a pipeline of its own (Deezer, YouTube): the defaults (`keep.py`) archive, queue and tail |

Errors are the contract: `Gone`/`NotFound` only when the source ANSWERED so, `ProviderUnavailable` for the rest. Never a
name matching the detach guard (`tests/test_detach_guard.py`). The reference auto-match compares with stays
Deezer's, for its 30 s excerpts. The native apps have no form for a third
source's account yet (the web has).

- **A row's mark is the web's rule in one place per side**: `lib/sources.js` (`offMain`, `localFile`, `sourceTitle`) and
  `Core::source_marks` (same words). Any source but the main one, by the server's list; YouTube says « YT ».
- **What the screens show of a source's catalogue goes through `neezer/catalogues.py`**: Deezer's number is its id, any
  other's is the UUID its row will have, and its images are served by us (the page's policy allows no third party's).
  Before it, a fake source's releases were stored every night and shown to nobody: the screens read `"deezer"` rows only.
- **An id a screen got opens after a restart, and an id nobody gave costs nothing.** `catalogues.listed` keeps on disk
  what no table holds (a search, a page) with its picture's address; `_tables` lists what the job stored at most once a
  minute, so fifty random UUIDs cost one listing (`tests/test_source_catalogue.py`), not fifty scans.
- **YouTube Music's pages** (`providers/ytcatalog.py`) serve only where YouTube LEADS (`registry.catalogues`): behind
  Deezer it is asked nothing more. One `get_artist` kept an hour gives the artist, five top titles (no duration), the
  neighbours and the releases; those carry a YEAR only, so a release's day is its first title's `publishDate`
  (`get_song`), two requests once per release, 8 releases per artist and round.
- **A picture's address is somebody else's text.** A source declares `image_hosts` once; `Provider.picture_url`
  (`providers/pictures.py`) holds every address to them in `hits.clean`, `catalogues.listed` and `catalogues.entry` (what
  the tables or an older file kept), and `pictures.fetch` follows no redirect and stops at 4 MB and 16 megapixels in
  every format. YouTube's four hosts were counted on its real answers. No host declared: no picture by address
  (`tests/test_pictures.py`).
- **The same walk, in the native core**: `mobile/rust/crates/nz-core/tests/real_one_source.rs` on `tests/solo_server.py`
  (search, pages, hearts, download, Nouveautés, Explorer, Flow, sound). It found `/api/artist/<id>/discography` answering
  404 for an artist the library does not hold: every such page lost its « Dernières sorties » and its singles.
- **No excerpt: the Explorer asks what playlists agree on** (`neezer/stylelists.py`, `search_playlists` +
  `playlist_titles`): one search and six playlists at most, one request each, for the five levels and everybody, kept a
  week. Measured on YouTube Music: 7 requests, 2.3 to 3.4 s. Only a playlist NAMED after the style is read (« House »
  brings « House of Gucci » first), a somebody's upload is no title (its artist is a channel), a title archived here is
  judged by its analysis. Nothing was heard, so there is no `matched` and no screen says « vérifiés ».
- **Whoever names a source outside `providers/` and `deezer/` says why** (`tests/test_source_names.py`: 232 names, 40
  files, each with its reason and its number). Raise a number only for what no `Provider` method can say.

**Providers, lot B: the three built-in adapters** (`providers/{deezer,youtube,local,builtin,http}.py`). They WRAP
what exists; `/stream` now goes through them (lot E).

- `DeezerAdapter(get_provider)` calls `app.deezer` through a getter on EVERY use (an admin saving a new ARL swaps the
  object; nothing is re-registered). Translation rule: transport failure (cause chain, `is_transport_failure`) is
  `ProviderUnavailable`, a dead ARL `ProviderAuth`, `TrackUnavailable` / `ShowUnavailable` (Deezer ANSWERED) `Gone`, any
  other Deezer answer a plain `ProviderError` that condemns nothing. Refs are checked numeric before any request.
  `get_album` / `get_playlist` return the FULL tracklist; `import_account` is a read-only generator (the import's own
  four calls). `offers` come from the gateway's `FILESIZE_*` and the licence. Reads: `[deezer] arl`, `DEEZER_ARL` and the
  server ARL encrypted (AES-GCM, prefix `server-arl:`) in `ProviderAccount.secret` on the
  `mode=server` row; the old plaintext `Meta.deezer_arl` is read once, re-encrypted and deleted.
- `YoutubeAdapter` (role `fallback`, `leads_alone`) adds no request: `search` is `youtube.search`, `offers` asks nobody (Opus ~133k),
  `fetch` / `open_stream` download on a play (`download_audio`), a hold becomes `ProviderHeld`. Only
  `YoutubeUnavailable` is `Gone`. `LocalProvider` is AUDIO only, ref = the Track's UUID, path read from the database.
- **`Provider.configured()` is not `available()`**: "has what it needs" versus "reachable now". A provider nobody ever
  switched is on iff `configured()`, so an outage never reads as a provider that was never set up. **A provider's own
  switch** (`switch()` / `toggle(on)`, YouTube's `yt.enabled`) commands `enabled()` and `set_enabled()` writes it, so the
  Réglages switch and the registry cannot disagree.
- `providers/http.session(provider_id, hosts)` is the shared HTTP (timeout + per-host breaker); `reachable` / `retry_in`
  read the breaker with no request. The built-ins are registered outside tests only (`web.py`); tests call
  `register_builtin(registry, getter)`. `tests/test_detach_guard.py` has a list of allowed calls per provider and
  fails if the interface grows a write verb.

**Who may use a provider, for what (multi-provider §15, lot P1)** (`neezer/providers/features.py`,
`neezer/access.py`, `webui/accessapi.py`, `components/AccessSettings.svelte` + `WhoPicker.svelte`, Réglages →
*Sources*). A provider declares FEATURES (`features.CATALOGUE`: shared ones such as search, stream, browse, track_info,
artist_info…, and PERSONAL ones, my_tracks / my_artists / my_playlists…), what each needs (`none` / `account`), the
fields an info feature gives, its login modes (`auth_modes`) and whether it runs without an account. Info providers
(MusicBrainz, AcoustID, LRCLIB) are registered with role `info`. Rules: everything on disk is everybody's; a personal
feature serves the account's holder only and is never lent; a shared feature serves the holder and whoever a grant
names (`provider_grant`: `all`, `g:<group>`, `u:<user>`; feature `*` is the whole account, a per-feature row overrides
it). Groups are the admin's (`user_group`, `user_group_member`). `access.snapshot()` is read once and kept until Meta
`acc.v` moves (checked at most once a second): a check is dictionary lookups, no statement. The FIRST run on a server
(`acc.boot`) grants the server's Deezer account (a `provider_account` row of mode `server`, its
ARL encrypted in that row's `secret`)
and YouTube's anonymous use to `all`, so an upgrade changes nothing. A server account that already existed
BEFORE the grants (or whose rows were written before this default) is lent to `all` once by
`access.ensure_default_server_grant()` (Meta `acc.server_grant`), on the next snapshot after the upgrade:
without it a newly invited member could not even fetch a sound the admin had just linked. An admin who
closes the account afterwards stays closed — the key is written once. **`access.py` names no source**: each declares
`anonymous_use`, `anonymous_key` (YouTube's is `acc.boot`, any other `acc.anon.<id>`), `server_account` and
`server_running/configured/holder`. A source just installed is therefore open to `all` for what it answers without an
account, once, unless somebody already said who may use it (a grant row for it exists). Enforcement: `webui._provider()` through the
`DEEZER_FEATURE` endpoint table (a refused person gets the route's local answer; a Deezer-only page is a 403
`X-NS-Error: deezer-denied`), `webui/youtube.allowed`, and Subsonic's stream (`api/media._may_use`). `/api/me` carries
`access` and the SPA hides what would be refused (`lib/access.js`). `tests/test_access.py`.

**« The holder only » for ONE feature is a `none` row** (`access.NOBODY`). A feature with no row
follows `*`, so `set_grants(…, [])` stored nothing and « Seulement le titulaire » came back as
« Comme le compte »; unticking the last person even WIDENED the feature to everyone the account is
open to. `none` is in nobody's subjects (`_granted` is unchanged), `grants_of` reads it as `[]`
(older SPAs and the native core show « none » too), `parse_subject` refuses it from a client, and
`*` keeps storing no row. The picker's « Certains » sends nothing until a first person is ticked:
it sent `[]`, which cut every member off the account at the tap (`tests/test_audit_grants.py`).

**No user-scoped Deezer call ever runs for somebody else** (Deezer's own Flow, its user mixes, favourites,
user playlists, profile tabs — everything under `get_user_*`). The server account's shared grant covers only
CATALOGUE and SOUND features (search, browse, stream, track_info…): a personal feature is resolved before the grant table
and stays the holder's (`Snapshot.serving`, `F.is_personal`). `myaccounts` re-checks `ProviderAccount.user`
against the caller on every listing/import/unlink, so even an admin cannot open another person's account
picker; `DeezerAdapter.import_account` is the admin/CLI one-off and is never reachable from a shared route.
A test (`test_a_member_cannot_read_the_server_accounts_own_library`) pins the server-account case. When a
route starts using a `get_user_*` method, it belongs to `my_*` and MUST be refused to every non-owner.

**Each person's own account and their library (lot P2)** (`neezer/libraryimport.py`, `webui/myaccounts.py`,
`components/MyAccounts.svelte` + `AccountPicker.svelte`, Réglages → Sources → *Mes comptes*). A person links their own
Deezer (an ARL typed, or read off Deezer's login page by the Android app; checked by signing in, stored encrypted in
`provider_account.secret`, refused when it IS the server's account) or their YouTube Music (the export's pasted headers:
linking or unlinking one links or unlinks the other); the holder of the server account imports from that one. What the
account lists — followed artists, loved tracks, saved albums, playlists — is read through `library(kind)` and made into
THEIR rows: artists starred (so followed for Nouveautés; a YouTube channel matched by name to an existing artist and its
ref kept in `entity_ref`, which `youtube._artist_row` then reuses), tracks starred, albums with their tracklist,
playlists merged (one of the same id that is somebody else's is never touched). Membership in a
Neezer playlist is not a provider grant: groups never widen it, and an account import writes an
`owner` member row only for its own holder. The onboarding account step reuses the same
`myaccounts.link_deezer`/`link_youtube_headers` engines, says `deezer_disabled`, `deezer_denied`,
`absent` or `disabled` instead of pretending the option exists, and never writes to the provider.
Any other source with `LIBRARY` and `sign_in` is linked from the same screen with one credential
(`linkable`, `POST /me/accounts/source/<id>`) and imported by `HitSource`, which YouTube's class extends; switched off,
its accounts stay, are not run, and are never marked refused. `tests/test_source_people.py`. The credential crosses
once, web and native: never in a log, a saved state or a file of the phone (`wire_settings.rs` reads them all).
Rules: each item is imported ONCE
(`library_item`), so the local library counts after that; one unticked in the picker (`excluded`) is never imported and
an artist's or album's star comes off; nothing is written to the account and nothing is downloaded. **One DEFAULT
platform per person** (`options.primary`, `PUT /me/accounts/default`, Réglages → Mes comptes): only that account is
re-read daily (`start_watcher` → `run_due`; an hour after an outage; stopped by a refused credential until relinked;
never under test unless `LIBRARY_IMPORT_INLINE`); choosing it imports at once, any other account imports only from its
button; never chosen = their Deezer, and linking a second account writes the current choice down (`keep_default`) so
it does not take over. **An upgrade never re-creates what was removed here**: the server account's first run, for a
kind its holder already holds Deezer rows of (what the old nightly sync mirrored), is a BASELINE (`_mirrored_before`):
everything listed is recorded as seen, nothing imported (`last.kept`). A run is batches (`BATCH`), each its own short
transaction and remembered as done, reniced, with `workload.quiet_wait` between two; `status` carries `phase`, `kind`,
`done`, `total` for the progress bar. There is ONE account import: the old forgetful one-off
(`/deezer/import-account`, `DeezerImporter.import_account` / `sync_favorites`, one transaction over thousands of rows)
is gone — `api.js` once held two `importAccount` keys and the later, old one won, so "Importer maintenant" put every
removed favourite back; `test/dupkeys.test.mjs` refuses a key named twice in any object of the web app. The CLI
`deezer import-account` runs this import on the server account. Options and the last report live in `provider_account.options` (schema
`20261027`). Every route is the holder's own and `NEVER` for a remote session. `tests/test_library_import.py`.
One run per account at a time, and nothing a person does during it is lost or raced: items ticked while the account's
run is in flight are held (`_pending`) and taken by that run before it ends (`imported: false` in the answer means
queued, not refused); the watcher runs the due accounts `DUE_AT_ONCE` = 2 at a time, not all together; an account
unlinked while a batch ran stops the run with `reason: "gone"` and nothing is written back for it. A YouTube channel is
matched to an existing artist on a name lowered in PYTHON: SQLite's `LOWER` folds A–Z only, so an accented name never
matched its own row and a second artist was created.
The picker shows an artist the person dislikes as off (`disliked: true`), « Tout cocher » leaves it, and ONE artist ticked is a
choice: the dislike goes and it is followed. The listing held in memory is what the ACCOUNT holds, so an import never drops it:
it did, and the second item ticked in the open picker was then found nowhere and never imported.

**Which Deezer serves a person (lot P3)** (`neezer/deezer/accounts.py`, `access.Snapshot.serving`,
`webui._provider`, `api/media._deezer_for`). Per request and per feature, the first account that can: the person's
OWN, then the server's (held or granted), then a personal one lent to them, then the ANONYMOUS use — the public API
alone (`accounts.public_api`, signed in as nobody), only for a feature the provider declares `auth: none`. An
account whose status is `auth`, or that Deezer refused at its last sign-in, is passed over. The SOUND only goes
through an account that may stream FLAC (`can_stream_lossless`, recorded at linking in `provider_account.options`,
asked once for older rows): a Free account serves search and pages, the archive stays FLAC. The anonymous Deezer use
is granted to `all` ONCE (Meta `acc.anon.deezer`) so an admin's closing it sticks. With
no account the album, playlist and discography pages are built from the public API (`_public_album_page`, paged by
`next`); what needs the gateway is a 403 `deezer-denied`, never an outage. Deezer switched off on the server is no
public API either. `tests/test_multi_p3.py`.

**Archiving goes through the provider** (`Provider.archive` / `queue_archive`, dispatched by
`neezer/archiver.py`). A like, a playlist add, the sweep, « Télécharger » and the archive counts name ROWS; the
archiver finds each row's source (legacy columns, else `track_source`, one statement per 500) and calls it. A provider
with only AUDIO writes nothing: `providers/keep.py` does it from `offers` + `fetch` (staged, checked to be audio,
then published). Deezer and YouTube override `archive` with their own pipeline.
**One download queue** (`neezer/downloads.py`, `downloads.of(app)`) takes the background work of every source and the
podcast episodes, Subsonic's included; there were five (two of Deezer's, YouTube's, `keep.py`'s, `api/podcast`'s), each
with its own order and bound, so a tap on a YouTube title could wait while Deezer's bulk ran. Its rules, all in that
file: `USER` > `PREFETCH` > `BULK`, arrival order between equals; one job per title, at its most urgent; 5 000 waiting
at most *as urgent as the new one or more*, so a full bulk never refuses a tap; `download_workers` places plus
`preload_count` that only the next title takes; a source runs `archive_seats` at once (one unless it declares more:
YouTube refuses whoever takes several); an outage holds that source and gives the place back (the job used to sleep up
to 60 s in it); a job standing aside for a person's stream gives its place to a person's job. A new source plugs in
with `queue_archive` or nothing at all; never start a worker of your own. `tests/test_workload.py` (`OneLineTestCase`).
**The next titles are asked of any source** (`archiver.play_ahead`): on a play, and on an opened list only when the
source bears several downloads at once. **What nobody asked for is asked of the source that leads only** (`archiver.automatic`): a like never makes
a server with Deezer download from YouTube, `/api/download` without `why=prefetch` does. `tests/test_archiver.py`.
**A walk on one source** (`tests/test_one_source.py`: a real process, no Deezer, search to replay after a restart)
runs the SAME steps on YouTube and on `fake.py` installed as a third party's: nothing in the walk is written for one.
The same with eyes: `webapp/test/onesource/run.mjs`, every screen in Chromium. It found what routes hide: « Aucun
résultat » over an answer, a heart that said 404, « Lire » that played nothing, « Deezer » on a server without it.
**One play path** (`neezer/hits.py`, `webui/coldplay.py`, `livefile.py`). A hit is remembered under the UUID its row will
have (`Provider.remember_hits`/`recall_hit`, memory + disk cache) and becomes that row on a play, a like, an add or a
download (`archiver.materialize`), without asking the source. A title with no file is archived BY its first play:
`Provider.first_play` gives a `LiveFile`, its listeners follow it from the first byte, a second one joins, one who leaves
stops nothing. The default (`keep.LiveArchive`) writes what `open_stream` yields; a source that only has `fetch`
(`NotImplementedError`) is heard once whole; MP4 is never tailed (its index may be last). A title that failed is not
asked for again for 60 s (`keep.FAIL_SECONDS`). Deezer's live FLAC is a `LiveFile` too (`deezer/archive._LiveArchive`,
its `first_play`) and adds what it needs: tags before the file is served, and a download that stops 1 s after its last
listener left, the rest queued at BULK (five skipped titles must not hold the link). `/api/stream` opens it itself, with
the account of the person who plays (`first_play` names nobody) and the transcode cache; Subsonic still waits for the
whole FLAC. `/api/download` refuses with the codes of the play (`coldplay.refused`). So a new
source needs `search`, `offers`, `open_stream` or `fetch`, `fetch_cover`, and nothing outside its file.
`tests/test_first_play.py`: a gate holds the second half of the title back, so « heard before it is whole » is a fact.
**One search path** (`webui/sourcesearch.py`, `lib/sourcesearch.js`, `nz-core` `search_sources`/`source_hits`). `/api/search`
is the library and the source whose whole page it carries (`whole_page`, Deezer); any other is asked by itself at
`/api/search/source/<id>` (`wide=1` when it declares `wide`): the one that leads, then the FIRST fallback that can be
searched. A client reads which from `/me` (`sources[].search`, `.wide`), never from a name. **The library waits for no
source**: `wait=800` answers it alone with `pending: true` past 800 ms, and the same request without `wait` joins the calls
already flying (5 Deezer calls for the two requests, not 10); 800 ms is under the 1 s past which a person loses the thread
(Nielsen, *Response Times: The 3 Important Limits*) and over Deezer's ordinary answer, so an ordinary search paints once.
A refusal is `X-NS-Error: <id>-disabled|denied|unreachable`, never `[]`; 60 searches a minute per person and source.
An older client sends neither `wait` nor `lead=0` and gets one whole answer, as before. `tests/test_source_search.py`.

**A shared link is matched against the sources in that same order** (`webui/playlist_import.py`, `Matcher`;
`sourcesearch.chain`). The library, then each source this person may search, the next only when the one before had
nothing. The link's own titles are the answer of the source they come from: at once when it is made to lead, in its turn
when it is a fallback. A whole catalogue is asked twice (« artist title », then the title), a fallback once. One that
stops answering is left alone for the rest of the import and named in it. A source reads its own links with `parse_link`
(text only) and `read_link` (by default `get_playlist`/`get_album`/`get_track`), saves a search with `track_by_isrc`, and
the search box shows the title of its links. An import's threads hold no database connection: `_hit_track`, never a row.
`tests/test_source_import.py`.

**Order of the sources: main, then fallbacks** (`registry.sound/main/fallbacks/by_quality/set_sources`,
`webui/sourcesapi.py`, `webapp/src/lib/sources.js`, `SourceOrder.svelte`). The main source is the first one ON that
can lead (`role == main`: a whole catalogue). **With none ON, the first that declares `leads_alone = True` leads**
(the owner's rule: YouTube with no Deezer runs the whole app). It is a declaration read by `Registry.main` /
`can_lead` / `stands_first`, never an `if youtube`; with Deezer on nothing moves. The others ON are the fallbacks, asked in order, ONE at a time, the next
only when the one before had nothing (`availability._fallback_closest`, through each source's own
`search`). Nobody ordered: those that can lead first, then the best
`ceiling` (the best offer a provider can deliver, `quality.py`). Between two equally safe matches the better quality
wins and the order only breaks ties (Sonarr's "quality trumps all", indexer priority as tie-breaker; Music
Assistant has no such rule and its users complain of lossy picked over FLAC). A provider whose switch would change
nothing (`switchable = False`, Deezer) has none in Réglages. **No screen writes a source's name for the role it
plays**: the names and places come with the person (`user.sources` in `/me` and the login, no request of its own,
kept for an offline launch) and `nameOf`/`sourceTitle`/`chain` say them; an icon per id is the only per-provider
table in the web app. The old answers (`youtube=1`, `youtube`, `youtube_auto`) are kept beside the new ones
(`fallbacks=1`, `fallback`, `fallback_auto`). `tests/test_source_order.py`.

**Mes comptes never fails whole**: each account is built on its own (`myaccounts._safe_account_json`: an unreadable
one is listed `broken` with its cause, logged), `li.options` reads anything that is not a JSON object as the
defaults, and the page says WHY it could not load (`api.failureCause`: network, session, HTTP status and the
server's message), never a bare "Impossible de lire".
