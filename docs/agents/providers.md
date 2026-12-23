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
closes the account afterwards stays closed — the key is written once. Enforcement: `webui._provider()` through the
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

**Which Deezer serves a person (lot P3)** (`neezer/deezer/accounts.py`, `access.Snapshot.serving`,
`webui._provider`, `api/media._deezer_for`). Per request and per feature, the first account that can: the person's
OWN, then the server's (held or granted), then a personal one lent to them, then the ANONYMOUS use — the public API
alone (`accounts.public_api`, signed in as nobody), only for a feature the provider declares `auth: none`. An
account whose status is `auth`, or that Deezer refused at its last sign-in, is passed over. The SOUND only goes
through an account that may stream FLAC (`can_stream_lossless`, recorded at linking in `provider_account.options`,
asked once for older rows): a Free account serves search and pages, the archive stays FLAC. The anonymous Deezer use
is granted to `all` ONCE (`access.LATER_ANONYMOUS`, Meta `acc.anon.deezer`) so an admin's closing it sticks. With
no account the album, playlist and discography pages are built from the public API (`_public_album_page`, paged by
`next`); what needs the gateway is a 403 `deezer-denied`, never an outage. Deezer switched off on the server is no
public API either. `tests/test_multi_p3.py`.

**Archiving goes through the provider** (`Provider.archive` / `queue_archive` / `archive_pending`, dispatched by
`neezer/archiver.py`). A like, a playlist add, the sweep, « Télécharger » and the archive counts name ROWS; the
archiver finds each row's source (legacy columns, else `track_source`, one statement per 500) and calls it. A provider
with only AUDIO writes nothing: `providers/keep.py` does it from `offers` + `fetch` (staged, checked to be audio,
then published; bounded at 512, next title before bulk, behind `quiet_wait`). Deezer and YouTube override with their
own pools. **What nobody asked for is asked of the source that leads only** (`archiver.automatic`): a like never makes
a server with Deezer download from YouTube, `/api/download` without `why=prefetch` does. `tests/test_archiver.py`.
**A walk on one source** (`tests/test_one_source.py`: a real process, no Deezer, search to replay after a restart)
runs on YouTube and on `fake.py`; what the fake cannot do yet is asserted there, so the lot that gives it shows.
`/api/search` asks the source that leads when that is not Deezer; `lead=0` is a page that asks it itself.

**Order of the sources: main, then fallbacks** (`registry.sound/main/fallbacks/by_quality/set_sources`,
`webui/sourcesapi.py`, `webapp/src/lib/sources.js`, `SourceOrder.svelte`). The main source is the first one ON that
can lead (`role == main`: a whole catalogue). **With none ON, the first that declares `leads_alone = True` leads**
(the owner's rule: YouTube with no Deezer runs the whole app). It is a declaration read by `Registry.main` /
`can_lead` / `stands_first`, never an `if youtube`; with Deezer on nothing moves. The others ON are the fallbacks, asked in order, ONE at a time, the next
only when the one before had nothing (`availability._fallback_closest`, `FALLBACK_SEARCH` maps a source to how it is
searched: a source without an entry is not asked). Nobody ordered: those that can lead first, then the best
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
