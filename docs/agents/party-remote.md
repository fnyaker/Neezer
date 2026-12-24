# Listen party and remote control

Reference notes for agents working on this area. Read [CLAUDE.md](../../CLAUDE.md) first: its process and rules apply here. Other areas: [docs/agents/](./).

**Listen party** (`neezer/webui/party.py`, `webapp/src/lib/party/`, `routes/Party.svelte`,
`components/PartySheet.svelte`). The host shares a link (`/party/<id>`, with a QR code in the sheet);
whoever opens it — no account needed — hears what the host plays, **at the same instant**, to the
sample on each device. Modelled on beatsync (github.com/freeman-jiang/beatsync): NTP-style clock,
one shared timeline, Web Audio scheduling. What differs, and why:

- **Polling, never a held connection.** A socket or long-poll per listener pins one of the worker's
  16 threads for the whole party. Guests poll the in-memory state (~1 s, 350 ms near a predicted
  handover). Continuous playback does not care: it is extrapolated from the anchor.
- **The host is the reference, and is only WATCHED.** `lib/party/host.js` reads the active
  `<audio>` element four times a second against the party clock, fits the readings to one line
  (`anchor.js`, median — a single `currentTime` read is only good to a few ms) and publishes the
  anchor `{t, p}` only when the player leaves it (track, pause, seek, stall ≥ 400 ms, or 2.5 ms of
  drift). An element routed through the Web Audio graph is heard AFTER it — the context's lag
  behind the listener AT THAT INSTANT (read together with the element's `currentTime`: both move
  in the same render bursts, to ±1.5 ms, so the burst cancels), the look-ahead and the two
  compressors (their lookahead measured once per browser, `lib/party/latency.js`) — and the
  device's trim on top (`lib/audio/latency.js#elementLag`). It used to subtract
  `baseLatency + outputLatency`, the far end of the burst's swing: every guest was heard **8-21 ms
  after the host** (`test/party/run.mjs`), and each reading scattered by a whole burst. A probe that
  once measured the element 12 ms ahead of the graph was measuring the two compressors, already
  counted — the element itself adds nothing for FLAC, MP3 or WAV (resampling adds ~1.8 ms and an Ogg
  Opus stream reads ~5 ms behind: measured, not modelled). The player itself is untouched; it hands over its element and
  its own plan for the next track (`Player.svelte#partyPlan`, which must follow exactly the rules
  of `maybeCrossfade`/`maybeTrimEnding`/`loadTrack`).
- **The next track is announced**: where this track hands over (`at`), the next one's trimmed
  start, the crossfade, and `gap` — how late this player usually is to actually start it, learnt
  from its own previous handovers. Guests start it on the beat instead of a poll late; a cut ends
  the old track at `at`, a crossfade fades it from `at`.
- **Audio as CHUNKS, not a stream, not whole files.** `/party/<id>/chunk/<track>/<k>` is
  `[k·6 s, (k+1)·6 s + 50 ms)` cut by ffmpeg, Ogg Opus 192k (FLAC at the device's rate when
  `decodeAudioData` refuses Opus — the first refusal decides, remembered). Measured, `-ss` before
  `-i` lands at ZERO lag on FLAC, Ogg and MP4 — and 32 ms off on a VBR MP3 whatever `-usetoc` says,
  so an MP3 (every podcast) is first re-encoded into an exact-seek Ogg master in the background
  (1 sample off, measured). Joining costs one chunk, memory is flat whatever the length, and each
  seam is crossfaded IN TIME over the overlap — which makes every seam a point where the guest
  re-aligns to the shared clock, so two devices' audio clocks never drift apart by more than one
  chunk's worth.
- **The guest engine** (`engine.js`) schedules `AudioBufferSourceNode.start(when, offset)` on the
  AudioContext clock. Voices (one run of one track, own gain) and nodes (one chunk, own seam
  envelope). Corrections follow ONE rule (`timeline.correctionFor`): ≤ 3 ms nothing, ≤ 30 ms at the
  next seam, behind → jump forward now, **ahead → fall silent and resume the SAME audio, never
  repeat what the room heard** (also what a resume after an overshot pause does) — but only up to
  `WAIT_MAX_MS` (2.5 s): further ahead than any stall is the host going BACK, and waiting it out
  was thirty seconds of silence after a thirty-second rewind.
- **Every voice is accounted for, not just the current one.** The bug a listener reported — skip
  on the host, and the old track carries on under the new one, through pauses, to its end — was a
  predicted next track being PROMOTED when the host merely skipped to it: the old track kept the
  end planned for it minutes away, was no longer `cur`, and pause/stop/new-track only ever
  silenced `cur` and `pending`. So a prediction is promoted only when the host's line lands within
  `PROMOTE_TOL` of it (and the old track then ends where the new one really starts, if that is
  sooner); a pause, a new track or the end silences EVERY voice (`silence`); and `stopVoice` can
  bring a planned end forward. `engine.sounding()` (in `__nsParty.guest()`) lists every voice
  audible right now with the gain the audio thread computes — the one diagnostic that sees it.
- **The host never publishes a track's name with another track's position**
  (`lib/party/hostrules.js`, pure, tested). On a skip the store names the new track at once while
  the element still plays the old one (the source is resolved, and on a softened skip faded,
  first): a reading then published the new track two minutes in. The player hands over the id
  its element actually CARRIES (`loaded`, null while a source is being attached), and until the
  element runs it the track goes out as loading (`buf`: guests stop the old one now, say
  "Chargement chez …" and poll fast). The one exception is the handover guests were TOLD about —
  they are already playing it on their prediction — which is held, publishing nothing, for up to
  `HANDOVER_HOLD_MS` until its real line confirms it; a rebuffer of a few hundred ms is held the
  same way instead of republishing a frozen position. And a line only goes out once three readings
  40 ms apart agree on it: the first reading after a start was measured 23 ms off (the element
  says it plays before its clock moves), which guests then played until their next seam.
- **The audio-clock mapping is measured, and it MOVES** (`makeClockBridge`). Both lessons came from
  the real-browser run, not the simulation: the first `getOutputTimestamp()` after creation is
  ~140 ms off and a starting context's clock stands still (so only readings from a running,
  advancing context count, median of recent ones, outliers dropped, nothing scheduled before
  three agree); and a mapping that held to ±0.2 ms **stepped by exactly 20 ms** three seconds in
  and stayed there. Chunks already placed on the old mapping were then 20 ms off until a seam that
  could not absorb it. `PartyEngine.checkMapping` re-places them: every node remembers the server
  instant it was placed for; stale future nodes are dropped and placed again, the playing one is
  re-placed at once past `MAP_NOW_MS` (8 ms). The listener's latency setting is the same path. It
  steps mid-track too, whenever a callback is late: so the guest reads the clock every 50 ms for the
  whole party, believes a move on the second agreeing reading (`MAP_AGREE`), stays usable right
  after it (a bridge back to "not ready" gave the re-place no clock, and it silently did nothing),
  and re-places at once rather than at the next tick. The host samples its own output clock ten
  times a second and restarts its line when that clock moves (`outputClockGeneration`): a median fit
  took 4.5 s to walk across a 21.6 ms step, and the guests followed the wrong line meanwhile.
- **The id is the capability**: 128 random bits, and it opens only what the host published
  (current + next + a few previous tracks, vetted as the HOST — a private upload the host may
  read, never anything else), their art (`cover_response(vetted=True)`) and their chunks. Guests
  never control anything; they see each other's names, never each other's listener ids (which
  authorise `leave`). One party per host; one TAB publishes (Web Locks); a restarted server is
  handled by the host re-creating the party under the same id (`resume`), so guests' links live on.
- **Measured on what the devices PLAY** (`webapp/test/party/run.mjs`: a real server with two click
  tracks, host and guest in separate Chromium contexts, a click detector on each one's OUTPUT, both
  mapped to the wall clock through their own output timestamps — comparing the two pages' own
  position figures, as the check below did, can only ever see whether they agree with each other):
  the guest is heard within **0.5 ms** of the host after a seek, a pause and a skip, and within the
  host's 2.5 ms republish threshold in between, FLAC or Opus chunks alike; the host's published line
  is where the host is heard to ±0.1 ms. What remains are audio dropouts: a guest whose own clock
  steps is re-placed within ~0.1 s; a step on the HOST moves the line, and a guest less than 30 ms
  off it waits for its next chunk seam (≤ 6 s) — the rule, since a seam is the one point it can
  correct at without a click. The bench lists every such click with the clock step behind it.
- Measured end to end earlier (Chromium, host and guest in separate contexts, real server, positions
  compared on the shared clock): joining ~0.4 s; |error| ≤ 0.6 ms steady, after a seek (back in
  sync in 0.3 s), after pause/resume and across a handover. Skips (to the announced next, any
  other, back, two in 250 ms), a 25 s rewind and a natural handover: the guest alone on the host's
  track 0.6–1.3 s after the click, |error| ≤ 0.5 ms, nothing else sounding. With the crossfade on,
  the host's element is wired into Web Audio and — measured in headless Chromium — its
  `currentTime` runs 373 ppm fast against both real time and the context clock (a direct element:
  −12 ppm); the host re-anchors every 2.5 ms of drift and guests sit 2–5 ms off between seams. Physical output latency is outside
  what some devices report — a Bluetooth speaker that does not tell the OS — which is what the
  *Décalage* setting (the device's `outputTrim`) is for. The page shows what the OS does report
  (`bridge.outputLag()`, "déjà compensée") and only offers the "Bluetooth (~150 ms)" shortcut when
  that is under 100 ms: a link the OS already counts would otherwise be counted twice.
  `window.__nsParty.host()` / `.guest()` expose those positions for exactly this check.

**A public playlist link is the THIRD capability** (`neezer/webui/playlist_share.py`, table
`playlist_share` schema `20261113`, `/pl/<token>` in `spa.py`). Same shape as the remote-control
link: `<id>.<hmac>` under `secret_key`, a short HTML page with the OG title and a meta refresh into
the SPA,
`no-store`/`noindex`/`no-referrer`, a calm dead-link page. It is read-only and ARCHIVED-ONLY: the
public page lists the playlist and streams only files already on disk, never archives, transcodes or
asks a provider; another person's private upload is excluded from both the list and the stream. One
live link per playlist; revocation/expiry is a 404 on the next request. 120 stream requests / 10 min
per (token, IP). `remote.POLICY`: the three owner routes are `NEVER`, the three public routes
`queue` — a remote controller never mints or cuts a public link.

**Remote control** (`neezer/webui/remote.py`, `webapp/src/lib/remote/`, `components/RemoteSheet.svelte`,
`RemoteHostChip.svelte`, `RemoteBanner.svelte`, `routes/RemoteClaim.svelte`). The owner makes a
link on the device that PLAYS (the remote button next to the party's, in every player view) and
hands it over as a URL or a QR code; whoever opens it drives that player from their own phone,
**in the same app** — the same screens, the same components, pointed at another player. There is no
second interface to keep in step with the first, and that is the whole design:

- **A command is a player-store method said over the wire** (`commands.js`). On a controller the
  player store's methods are rebound (`controller.js#rebindPlayer`) to send `commandFor(name, args)`
  AND do it locally at once, so a tap answers instantly; on the controlled device `runCommand` calls
  the very same method on its own store, so the engine, the crossfade, the queue top-ups and the
  lock screen follow as if the owner had tapped. Seeking goes through `seekTo`, the engine's inbox,
  on both sides — which is why the player bar was split out of `Player.svelte` into
  `PlayerBar.svelte`: a controller mounts the bar and the full-screen views and **no audio engine
  at all** (`App.svelte`). Anything waiting on "this track can play" (`ladder.js`: the lyrics) is
  released by the controller per track, since no element will ever say so.
- **Four levels, each a superset of the last** (`LEVELS`): `queue` (transport, volume, the queue —
  opens straight onto the full-screen player with nothing behind it), `read` (the whole app
  read-only: browse, search, add to the queue, choose the animations), `full` (everything but
  administration, genre tagging included), `admin`. The UI hides what a level cannot do
  (`mode.js#CAN_BROWSE/CAN_KEEP/CAN_ADMIN`), but **the server's `POLICY` is the enforcement**: one
  table naming the lowest level for EVERY `/api` endpoint (by method where it splits), whatever
  blueprint serves it (the key is the view function without its prefix), closed by default — an
  unlisted endpoint is refused to every remote session and a test fails until the new route is
  classified. What no level gets, because it takes the owner's hand off their own player:
  making or cutting links, the host's side of the channel, hosting a party, reporting plays, and
  starting the Explorer's Deezer work (`explorer_discover` is NEVER; reading the parent styles is
  `read`).
- **The token is the capability**: `<id>.<HMAC(secret, id)[:24]>`. The row (`RemoteLink`) names the
  grant; only this process can mint or check a token, and a copy of the table opens nothing.
  Claiming is rate-limited. A claimed session IS the owner's (`uid`, `epoch`) plus `rc`, so what the
  holder sees is what the owner sees, narrowed by level on every request (`enforce_remote_scope`,
  installed ONCE on the application in `neezer/web.py` so the Explorer's separate `/api` blueprint
  cannot escape it); the
  browser's own account is kept aside (`rc_prev`) and handed back on leave, on a cut and on
  `/logout` — logging out of a borrowed session ends the loan, not the holder's own login. The
  legacy admin pages read another session key, so a remote session is never a login to them.
- **The owner keeps the hand.** A chip over their player ("Contrôlé par 1 appareil", `Couper`) for
  as long as anybody drives it, every link listed in the sheet with its own cut, "Tout couper", and
  the owner's own buttons work as they always did (last action wins). A cut ends the sessions it
  opened on their very next request; so do an expiry and a new password (the epoch).
- **Polling, never a held connection** — the listen party's rule, for the same reason. The host
  (`host.js`, fetched only once a live link points at this device — `hoststate.js` is all a launch
  carries) publishes its state on change plus a heartbeat and asks for commands every 0.7 s while a
  controller is there, 1.5 s otherwise, and stops when the server says no link is left. The
  controller reads the state about once a second (0.3 s right after a tap, 5 s hidden) and
  extrapolates the position from `{p, t}` on the server clock; `ack` (the last command the player
  ran) is what keeps a tap from flickering back — the LAST tap's: only the answer to the newest
  command ends the wait, or « Suivant » twice shows the title of one skip again. Measured end to end (`test/remote/run.mjs`): a tap
  lands on the owner's player in 0.55-0.7 s, a cut ends the controller in ~0.3 s.
- **It resumes on its own.** Both loops back off to a few seconds and ask at once on `online` /
  `visibilitychange`; a server restart is repaired by the host (a new channel `boot` id → it
  publishes everything again, its cursor kept in sessionStorage across a reload), and a command
  sent while it reconnects still lands. Commands are NOT queued across an outage — a pause pressed a
  minute ago is not what anyone wants — so one older than `CMD_TTL` (8 s) is dropped and a tap while
  offline says so. Measured: the controller is live again 60 ms after the network comes back.
- **The device's settings are mirrored, not shared** (`settings.js#MIRRORED`, from the persisted
  stores `stores.js` registers). A controller keeps its own under a `remote:` namespace so driving a
  friend's player never rewrites yours, and changes there are sent back as `set` commands (the
  animations at `read`, the rest at `full`, each value checked against the shape it holds). Never
  lent: `viz.flash.ack` — unleashed flashing is accepted on the device, by whoever is in front of it
  — and the output latency. A controller also restores no playback session, keeps no offline
  cache of the owner's library, records no history and draws no animation.
- **Links**: 1 h / 1 day / 7 days / unlimited, an optional name ("Salon"), at most 24 live per
  owner. `/rc/<token>` is the short link the QR carries (`spa.py`: a preview for link unfurlers,
  then `/app/#/rc/<token>`, relative so a path prefix survives), 404 for a malformed token. Both
  short links are built from the app's ROOT (`lib/applink.js#shortLink`: whatever precedes its
  `/app/` segment), never as `../rc/` from the page: a page whose path was not exactly `/app/`
  handed out `/app/rc/<token>`, which the SPA's file route took for a missing file (the token has
  a dot) and answered 404. Those links still open — the server serves both pages under `/app/`
  too, and where the service worker answers the navigation, `lib/linkrescue.js` (main.js's FIRST
  import, before the router reads the location) turns the path back into its hash route.

**« Appareils »: the account's own players** (`neezer/webui/devices.py`, `lib/remote/{here,driving}.js`,
`DevicesSheet.svelte`; native `nz-core/src/remote/own.rs`, `DevicesSheet.kt`). The remote's channel,
commands and `ack`, between two devices of ONE account, with no link and no loan: each request names
the player it is about (`?device=&from=`). A lent session (`rc`) can never name one.

- **Who takes control shows what the OTHER plays, never the reverse** (owner's rule, both ways round).
  `attach` posts no command; the taker's own player is paused and its queue waits untouched until
  « Revenir ici ». The one exception is asked for by name: « Y lancer ma file » on a screen with nothing.
- **One action, one request, to the one it concerns.** The player gets what touches playback or its
  queue (transport, volume, queue, modes, sound and animation settings); hearts, dislikes, playlists,
  downloads, tags, search and account settings go to the server and are not relayed. The table and
  the count per action are `test/remote-actions.test.mjs`, which fails on an unclassified action.
- **« Annuler » on « File vidée » is `add`s**: the driver keeps what it dropped and sends it back after
  the clearing, 2 000 titles a command, in the order shown (a shuffle's own). Once, only behind the
  same title, and never after letting go (it landed in the driver's own queue). What `add` cannot say
  stays lost: the order from before the shuffle, and the endless continuation the clearing ended.
- **The server sets the pace** (`next` in `POST /api/remote/here`), so a new cadence never waits for
  the apps: 120 s alone on the account, 20 s with others, 8 s with a page looked at, 60 s behind a
  locked screen on mobile data, 1.5 s while a list is open. Silent and hidden: one last word, then
  nothing. Measured (`test/remote-here.test.mjs`), requests an hour: one device playing 35, two
  playing 189, a phone with its screen off on mobile data 69, silent on screen 30 then none after
  ten minutes untouched, silent and hidden 1. Before: 0.
- **`rev`, in the same answer, is what makes a heart or a playlist made on one device show on the
  other**: a write under `/api/` that others may be showing bumps it (`SHOWN_ELSEWHERE`), and a page
  in FRONT re-reads with the stores' own functions. Lists used to wait for a focus older than 60 s,
  hearts for a reload (`test/devices/sync.mjs`: 26 s without a change before; 3.4 s, 8.0 s and
  7.6 s for a heart, a playlist and a title of the open playlist after; nothing in the background).
- **The played history is the target's**: it plays, it writes it, once.
- Taking a player back is `DELETE /api/remote/links?own=1&device=`; the driver reads a 410 `released`.
  Signing out forgets the device; a new password or a disabled account ends both sides at the next
  request (401), with no code of its own.

- **A button decides on the player it commands.** The web's `$player` IS the driven one; the native
  snapshot stays this phone's, so what decides there reads `NzLoan.driven` first (« Lire » / « Pause »
  of a list, an episode's seek, the skip of a refused Flow title). The same playlist waiting here,
  paused and shuffled, turned the OTHER player's shuffle over (« Reprendre », « Depuis le début ») or
  sent it a bare `play`. A list gone on with is ONE command, `play_queue` with `at` (the second; the
  player that gets it turns its own shuffle off): never a queue, then a shuffle, then a seek.

**« Diffuser »: a link that MAKES a player** (`neezer/webui/{cast,castplayer}.py`,
`webapp/public/screen/`, `ScreenSheet.svelte`, table `cast_link`, dead rows purged once a day by `cast.purge`). Whatever opens `/cast/<token>`
becomes a player of this account's, driven like a device. `/tv` shows a six-sign code for a
television nobody wants to type a token on (the OAuth device flow, RFC 8628).

- **The queue lives on the SERVER** (`castplayer.py`), as a Cast receiver's does: the phone that
  started it can leave. The screen asks one small question (`sync`: what is on, how loud, what next)
  every 1 s driven or while the owner's list is open (10 s after its last read), 5 s otherwise, 15 s
  after 10 min of silence: at 15 s from the start, « Y lancer ma file » took 14.3 s, now 2.5 s. No shared clock: two screens are not in step.
- **What the link opens**: the current title, the previous one (its end is still playing) and the
  next ones only when the view shows them. Media are named by a key made from the link AND the title,
  never by a track id; the page has no session, no name of the account, no other route. One screen at
  a time per link; a second one waits for the place, a
  restart included (`rid` is saved with the queue).
- **A link that is cut stops the body it already opened** (`cutoff.guarded`, around every audio answer
  of a screen, a shared title and a shared playlist): checked only when the request came in, a slow
  reader of a revoked link got its 48 MB to the last byte. The link is read again every 2 s of sending, and the
  body is cut, never ended as if it were whole. The same place marks somebody as listening: those
  routes are not `/api/stream`, and the night's jobs did not stand aside for a television.
- **What a stranger posts is bounded by `request.max_content_length`**, never by a look at
  `content_length`: a chunked body has none (32 MB were read where 4 kB were meant).
- **The loudness factor never exceeds 1**: an element cannot be louder than its file, and a quiet
  title's 3.98 left the volume at « 30 % » at full.
- **The page is ES5 and three small files, outside the SPA and its service worker**: a television's
  engine does not move for its whole life (webOS 3 is Chromium 38, Tizen 2018 Chromium 56). The remote
  control's keys and focus, sizes in `vw`/`vh`, no hover; a refused autoplay is one big button, and
  the driver reads « Active le son sur l'écran ».
- Plays are written by the server, on the driver's account, bounded by its own clock.

**A television's code is scanned, wherever the person is** (`/ecran/<code>`, `lib/screencode.js`,
`QrScan.svelte`, `QrScanner.kt`; bench `test/scan`). The QR code of `/tv` is a short link of its own.
- **In `App.svelte`, `location` is the router's store**: `location.hash` was `undefined`, so the scanned link opened
  the app and did nothing, from the day it shipped, with no bench to follow it. Write `window.location`
  (`screencode.test.mjs` holds it). The code is read at the start, after the sign-in, and on `hashchange`.
- **A self-hosted server has no verified App Links** (the host is unknown at build time, and Android 12+ sends an
  unverified https link to the browser). On Android the page offers the app through `intent://…;package=…;
  S.browser_fallback_url=…`: followed from a TAP only, and the browser goes on by itself without the app.
- **The code is tried on the configured server, whatever host the link names**: the same server is reached by its LAN
  address and its public one. A code it does not know says « Code inconnu ou expiré ».
- **The camera**: `Permissions-Policy` was `camera=()` for the whole site (now `(self)`). jsQR, fetched with the first
  scan, because `BarcodeDetector` is missing from Firefox, Safari and desktop Chromium off macOS; a page in plain http
  has no camera, so a phone there takes a photo and a computer shows no button. Natively CameraX and ZXing: Google's
  scanner needs Play services. Permission asked by the tap, never at the start.

**What a guest's browser can play is asked, then tried** (`webapp/public/screen/formats.js`, one
file for the shared title, the shared playlist and the screen; `neezer/webui/formats.py`). FLAC when
the chosen quality allows it and the link was measured fast enough, else Opus, AAC, and MP3 last.
`canPlayType` lies both ways (Safari plays Opus in Ogg only from 18.4), so a real clip is loaded
once, and a title that fails to play falls to the next format, remembered. AAC and MP3 are whole
files made from the archived FLAC, cached, two encodes at most, behind everything a person waits for.
A title not on disk is fetched by the provider that holds it (`cast.py#_source`), whichever is on, with
the link owner's rights (« stream »): USER when the screen waits for it, PREFETCH for the next one, and
only from a source that allows an automatic fetch. An outage answers « later », never « gone ».

**The desktop app is the fourth client of this contract** (`desktop/` D15a
[wiring/remote_host.rs](../..//desktop/app/src/wiring/remote_host.rs) and
`remote_controller.rs`; the plan is in [desktop.md](desktop.md)). It speaks the same routes with
the same bodies: `POST /api/remote/host/<device>` + `poll?since=&chan=` for the player that is lent,
`/api/remote/{claim,state,queue,cmd}` for the one that drives, and `PlayerState::apply` on both
sides because `nz_player::Command`'s serde tags ARE `commands.js`'s op names. Two differences, both
deliberate: a desktop has no URL to open, so a controller CLAIMS by pasting the link into
« Piloter un autre lecteur » instead of `#/rc/<token>`; and a loan's transport lives in the
Contrôle distant screen (with the owner's queue) rather than rebinding the whole app's player
store, because the desktop's keys and player bar go through one shell action path that a screen
may not replace. The level's table, the polling cadence, the `ack` rule, the position line and the
TTL semantics are the SPA's, unchanged.

**The desktop app also hosts and joins the listen party** (`desktop/` D15b:
`app/src/wiring/party_host.rs`, `party_guest.rs`, `screens/party.rs`). The routes, the line and the
correction rule are the ones above, unchanged:

- **The host** publishes `{t, p}` fitted from the engine's own clock (`AnchorFit`, the median of the
  readings it hears; a new track or a device-mapping step restarts the line), the next handover with
  its `gap` learnt from its own previous ones, and nothing but a heartbeat between two moves. A server
  restart is repaired by taking the same id back (`{resume}`), and an APP restart is repaired by the
  one `party.host` entry in the store plus `POST /api/party/mine` at launch — the guests' link
  survives both.
- **The guest** schedules each `[k·6 s, (k+1)·6 s + 50 ms)` chunk on the OUTPUT clock rather than on a
  timer: `nz-audio`'s `PartyChannel` takes a run of PCM with the stream position it must be HEARD at,
  which the device's own `playback` timestamp anchors. Its audio goes through the app's DSP chain and
  output, and the person's own player is taken over (their queue keeps its place) while a party plays.
  Seven seconds of look-ahead, two chunk requests in flight, seams that reset the drift, and the same
  four-band correction — with a 40 s outage rejoining on the line within one 100 ms tick.
- **What a desktop cannot do**: open the host's `/party/<id>` link (it pastes the link or the id into
  the « Rejoindre » pane) and show a QR code for the phones in the room (no camera to scan its own
  screen); the link with « Copier » and the invitation's text are what it has instead.
- **Expired remote commands are dropped when the channel is touched** (`webui/remote.py`): up to 64
  stayed for ever, each possibly a whole queue. The queue is cleaned outside the module-wide lock.
- **A body key is a verdict, and a heartbeat is its own wire shape.** The server reads `"track" in body`
  (even `null`) as a new line, so a heartbeat built as a defaulted struct and serialised whole became an idle
  publish and guests lost the title after ≤ 10 s of steady playback. `PartyPublish::wire()` sends `{"hb":1}`
  alone, `{"track":null,"playing":false}` idle, else the 8 keys of `host.js#flush`; contract `party/heartbeat`
  now shows ONE request `["hb"]` 10.1 s after the mark, and `tests/test_party.py` checks the guests keep the
  title across heartbeats.
- **Gate a publish on a shape, and never clear the shape in a reset.** The remote host published on every
  120 ms tick (5 POSTs in 6.1 s while lent); it now publishes on a change of shape or a seek > 1.5 s behind an
  80 ms debounce (1 in 6.0 s, the web: 1 in 6.7 s; `lend-cut`). Clearing the shape inside a reset cost 2
  publishes instead of 1, and a resend after a reset must re-send the queue and settings bodies, not wipe
  them. The host keeps the last queue body after sending (~1 MB for 4 000 rows).
- **Wire contracts need comparable bodies and ids.** `sendBeacon` records as `bytes`, so the explicit
  « Quitter » is a `fetch` keepalive with a JSON `{lid}` (`guest.js#leaveNow`; `pagehide` stays a beacon).
  `token_urlsafe` party ids defeat the bench's `idShape`: pin them with `tools/perf_api.py --party-ids`
  (numbered as hex) rather than loosening the normaliser.
- **One loop per party role, bounded waits** (`lib/party/*`): `soloLoop` keeps a single loop (a
  `visibilitychange` started a second one); the guest poll and the clock probe give up after 5 s / 6 s
  so « hors ligne » shows instead of a frozen loop; a refused publish backs off 0.5 → 5 s (18 POSTs in
  1.6 s before, 1 after); the host republishes on a real change only (6 republishes per 6 progress
  ticks above 1.5 s RTT, 0 after); the « ailleurs » tab takes over when the host tab goes; `party.host`
  carries its `owner`, so another account on the device does not resume it.
- **A YouTube title crosses as one** (`commands.js#slimTrack` carries `source`, `youtube_id`,
  `bitrate`): dropped, a hit a friend sent played on the owner's device as an anonymous row (no « YT »
  chip, no real bitrate). **A title the player gives up on is said on the remote too**: the player's
  toast is on ITS screen, so `failCurrentTrack`/`passRefused` bump `playbackFault`, the host publishes
  it for 15 s as `state.fault {n, text}` (server: `_clean_fault`, ≤ 200 chars), and the controller
  toasts each new `n` once (not one from before it joined). Before, a tap on a YouTube title the
  server could not fetch did nothing visible on the friend's phone (`test/remote-youtube*.test.mjs`).
- **The native apps speak the same `fault` and the same YouTube row** (#518, the host was most likely
  the Android app). `nz_player::Entry` carries `source`, `youtube_id`, `bitrate` (serde default,
  tolerant: a non-string or a negative rate reads as absent, so an old peer or a hand-made row never
  breaks a queue; fixture `youtube_track` generated by the SPA's own `slimTrack`). The host half
  (`nz_remote::host::FaultNews`, `Published.fault`) numbers each give-up and publishes it 15 s
  (`FAULT_NEWS`, ≤ 200 chars); on the phone the player's `on_fault` feeds it (`nz-ffi` `Feed`), the
  desktop app publishes none yet (its player has no give-up counter). The controller half
  (`nz_remote::controller::Status::{fault, faults}`) says each new `n` once: the first read of a
  loan only sets the mark, a repeat is silent, a new loan resets it; mobile `StatusView`/`RemoteStatus`
  carry it, Kotlin toasts it ONCE per process (`RemoteFaults`: several `RemoteModel`s listen at
  once), the desktop toasts it from the loan's tick. Tests: `nz-remote`
  `a_title_the_owners_player_gave_up_on_is_said_once_on_the_remote` (real server),
  `nz-core` `a_title_this_phone_gave_up_on_is_published_to_the_remote`,
  `the_owners_give_up_is_said_once_on_this_phone`; both mobile ones fail with the wiring removed.
- **Remote control: one read of the state at a time**, web (`controller.js#poll`) and native. A read asked for
  meanwhile follows the one under way; only a new link (back online, page shown) drops it. Two at once let the
  older answer land last (`test/remote-onepoll.test.mjs`).
- **A loan whose queue does not load never points at another queue's row** (`ReadOutcome::queue_missing`):
  the phone keeps rows of its own (`nz-core` `Loan`), so it takes them from the view then. Test:
  `a_loan_whose_queue_does_not_load_never_points_at_the_wrong_row`.
- **Remote control: a new loan starts from nothing** (`nz_remote` `Controller::begin`). The controller
  is one per process: a tap of the LAST loan still « in flight » hid the new owner's title for 2.5 s
  (`ACK_WAIT`), and an answer of the ended loan could land in the new one. Tests:
  `a_new_loan_owes_nothing_to_the_last_one`, `a_slow_read_never_lands_over_a_newer_one`.
- **Remote control: the controller rebinds `skipNext`, `move` and `clearUpcoming`** (« Suivant »,
  reorder and « Vider » were never sent). No new wire command: `next`, `move`, `clear` already exist in
  `remote.py` OPS, the web host, desktop `nz-player` and mobile `host.rs`.
- **Sleep timer with the native Android player**: `sleep.js` checks the deadline on every player update, so
  a throttled page stops on time; a FROZEN page with the native player still plays on — `NativeAudio.kt` has
  no sleep op (bridge op + `nativeplayer.js` + `Player.svelte` needed; to do).
- **A stall is held before it is said, and the gap is learnt at the handover only** (`hostrules.js`,
  `nz-party/host.rs`): under 400 ms nothing is published, an announced handover holds up to 3 s. Probing the
  gap at any other moment learnt nothing.
- **An ack travels with the state it made** (`nz-remote/host.rs#mark_ran`): acking on receipt let a controller
  drop its optimistic value and paint the old state for a poll.
- **Drags are one command per 150 ms, the last value always sent; a held seek dies with the title** (next,
  prev, jump, a new queue), on the web too.
- **A row a remote command names is found by its KEY**, the index only confirms it: the owner's queue may have
  moved since the controller read it.
- **A queue that failed to load is not adopted as the truth**: until its rows land the rows on screen stay if
  they still name the playing title, else the title shows alone, and the next read adopts them (native and web;
  native used to keep one title for ever). **A second link keeps the host's wire session**: a new session has
  no channel, and the server replays the commands of the last 8 s to it (a skip ran twice).
- **`party.host` carries its owner natively too, and logging out ends the session** (`party::end_session`): the
  next account on the device used to inherit the party.
- **Read the body of a refused answer** (`clock.js`, `guest.js`): an unread 404 keeps its connection, and three of
  them held 3 of the browser's 6 to the server.
- **The guest's chunks are keyed by (track, chunk) and evicted outside the wanted window**: an hour of episode kept
  whole is over 1 GB decoded.
- **A lost or refused seat never costs the music**: the guest listens without one, only a 404 ends it.
