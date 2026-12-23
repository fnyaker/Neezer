# Deploying and running Neezer

Everything about installing, configuring, upgrading and operating a Neezer server, plus how to get
the apps. The [README](../README.md) only shows the shortest path; this page is the full one.

- [Docker Compose](#docker-compose) · [One `docker run`](#one-docker-run) · [Portainer](#portainer) · [Build the image yourself](#build-the-image-yourself)
- [First steps](#first-steps) · [Configuration](#configuration) · [Your Deezer `arl`](#your-deezer-arl) · [Database](#database)
- [Behind a reverse proxy](#behind-a-reverse-proxy) · [Updating](#updating) · [Upgrading from NSupySonic](#upgrading-from-nsupysonic)
- [Android app](#android-app) · [Desktop app](#desktop-app) · [Running without Docker](#running-without-docker) · [Security](#security)

## Docker Compose

The recommended way. Every push to `master` publishes a multi-arch image (amd64 + arm64) to
`ghcr.io/fnyaker/neezer:latest`; it is public, there is nothing to log into.

```sh
git clone https://github.com/fnyaker/Neezer.git
cd Neezer
cp .env.example .env          # set NEEZER_ADMIN_PASSWORD, POSTGRES_PASSWORD and DEEZER_ARL
docker compose up -d          # pulls the image, starts the app and its PostgreSQL
```

The app listens on port **5722**. Everything that matters (the database, the caches and the FLAC
archive) lives in Docker volumes and survives updates.

## One `docker run`

To try it out without PostgreSQL, keep everything in SQLite on one volume:

```sh
docker run -d --name neezer -p 5722:5722 \
  -e NEEZER_ADMIN_PASSWORD=change-me \
  -e DEEZER_ARL=your_arl_cookie \
  -e DATABASE_URI=sqlite:////data/neezer.db \
  -v neezer-data:/data \
  ghcr.io/fnyaker/neezer:latest
```

The image's built-in default points at the compose file's PostgreSQL service, so a standalone
container needs that `DATABASE_URI`.

## Portainer

In Portainer a deployment is a **Stack**.

1. **Stacks → Add stack**, name it `neezer`, and paste:

   ```yaml
   services:
     neezer:
       image: ghcr.io/fnyaker/neezer:latest
       container_name: neezer
       restart: unless-stopped
       ports:
         - "5722:5722"
       environment:
         NEEZER_ADMIN_USER: ${NEEZER_ADMIN_USER:-admin}
         NEEZER_ADMIN_PASSWORD: ${NEEZER_ADMIN_PASSWORD}
         DEEZER_ARL: ${DEEZER_ARL}
         DATABASE_URI: sqlite:////data/neezer.db
       volumes:
         - neezer-data:/data
   volumes:
     neezer-data:
   ```

2. Under **Environment variables**, add `NEEZER_ADMIN_PASSWORD` and `DEEZER_ARL`.
3. **Deploy the stack.** To update later: open the stack, then **Pull and redeploy**.

For PostgreSQL, paste the repository's [`docker-compose.yml`](../docker-compose.yml) instead and
add `POSTGRES_PASSWORD` to the variables.

## Build the image yourself

In `docker-compose.yml`, comment the `image:` line and uncomment `build: .`, then
`docker compose up -d --build`. The build compiles the Rust analysers to WebAssembly, builds the
Svelte app and bundles both into the image. `docker/smoke.sh <image>` boots a built image and checks
that it answers.

## First steps

| | |
| --- | --- |
| **Web player** | `http://<server>:5722/app` |
| **Subsonic API** | `http://<server>:5722/rest`, for any Subsonic client |
| **Admin pages** | `http://<server>:5722/` |

1. Sign in with the admin account from your `.env` (it is created on first boot).
2. **Réglages → Sources**: check that your `arl` works, or paste one.
3. **Bibliothèque → + → Synchroniser depuis Deezer** imports your playlists, favourites and followed
   artists **once**. From then on they are yours: nothing is written back to the Deezer account,
   and nothing breaks if the account goes away.
4. **Réglages → Utilisateurs** invites the rest of the household; each person gets their own
   library, favourites, history and recommendations.

The web player installs like an app on a phone or a computer (*Add to home screen* / *Install*).

## Configuration

Two ways, which can be combined. Most day-to-day settings (archive rules, cleanup, qualities,
downloads, providers, API keys, the `arl` itself) live in **Réglages** in the app, take effect
without a restart, and override the file.

### Environment variables

Set them in `.env` (read by Docker Compose) or with `-e`. Every one is annotated in
[`.env.example`](../.env.example).

| Variable | Default | What it does |
| --- | --- | --- |
| `NEEZER_ADMIN_USER` | `admin` | Admin account, created on first boot. |
| `NEEZER_ADMIN_PASSWORD` | `changeme` | **Change it.** |
| `DEEZER_ARL` | *(empty)* | Your Deezer `arl` cookie. Empty runs without Deezer: everything already on disk still plays, and YouTube becomes the main source. |
| `NEEZER_ARCHIVE_DIR` | `/data/archive` | Folder where the music is kept, whatever the source. `DEEZER_ARCHIVE_DIR` is still read. |
| `DEEZER_QUALITY` | `FLAC` | What is archived. Keep `FLAC`; lower qualities are transcoded from it. |
| `DEEZER_SYNC_AT` | `04:00` | Daily maintenance time (podcast refresh, scan of the archive for dropped files). |
| `DATABASE_URI` | *(bundled PostgreSQL)* | Point at an external PostgreSQL or MySQL, or at SQLite. |
| `POSTGRES_PASSWORD` | `supysonic` | Password of the bundled PostgreSQL. **Change it.** |
| `GUNICORN_THREADS` / `GUNICORN_TIMEOUT` | `8` / `120` | Web server concurrency. Keep a single worker. |
| `NEEZER_PROXY_HOPS` | *(0)* | Number of reverse proxies in front of the app. |
| `NEEZER_SESSION_COOKIE_SECURE` | *(off)* | `yes` behind HTTPS. |
| `NEEZER_SECRETS_ENV_ONLY` and `NEEZER_SECRET_*` | *(off)* | Keep the server's secrets out of the database (see `.env.example`). |
| `ANDROID_VERSION_NAME` / `ANDROID_NATIVE_VERSION_NAME` / `ANDROID_DOWNLOAD_URL` | *(image release)* | Which app version clients are offered, and where it is downloaded from. |

### A config file

For full control (transcoders, archive paths, sync options), copy `config/neezer.conf.example` to
`config/neezer.conf`, edit it, and uncomment the volume line in `docker-compose.yml`. The complete,
annotated option set is [`config.sample`](../config.sample). The file is gitignored because it holds
your `arl`.

### Local music

Mount a folder on `/data/music` and it is scanned next to the Deezer archive. Files can also be
uploaded from the app (**Bibliothèque → + → Importer des fichiers**).

## Your Deezer `arl`

The `arl` is the session cookie that signs you in to Deezer. FLAC needs a Deezer Premium (HiFi)
subscription.

1. Sign in at <https://www.deezer.com> in a browser.
2. Open the developer tools, then **Application** (or **Storage**) → **Cookies** → `https://www.deezer.com`.
3. Copy the value of the cookie named **`arl`**.

The Android app skips this: its Deezer sign-in (**Réglages → Sources**) opens Deezer's own page and
keeps only the cookie, never your password.

An `arl` expires every few months. The app says so, and an admin pastes a new one in
**Réglages → Sources**: it is checked against Deezer before it is saved, overrides
`DEEZER_ARL`, and applies at once. While it is dead, everything already archived keeps playing.

> [!WARNING]
> **The `arl` is a full-account credential.** Never commit or share it. `.env`, `config/neezer.conf`
> and `*.har` captures are gitignored and kept out of the Docker build context for that reason.

## Database

PostgreSQL is the default: `docker compose up` starts a bundled `db` service and the app connects to
it. To use an external server, remove the `db` service and set `DATABASE_URI`. SQLite and MySQL are
supported too. Schema migrations run by themselves on boot, for all three; a legacy SQLite database
found on the data volume is moved to PostgreSQL automatically.

## Behind a reverse proxy

Put any reverse proxy (Caddy, nginx, Traefik) in front of port 5722 and set:

```sh
NEEZER_PROXY_HOPS=1                 # one proxy in front of the app
NEEZER_SESSION_COOKIE_SECURE=yes    # the site is served over HTTPS
```

Allow long requests (downloads and exports stream for minutes) and don't buffer `/api/stream`.
The listen party, remote control and share links use the address the browser sees, so serve the
app on its public name.

## Updating

```sh
docker compose pull && docker compose up -d
```

An update keeps the database, the archive and every device's state. Older apps and browser tabs keep
working against a newer server; the apps offer their own update when the server publishes one.

## Upgrading from NSupySonic

The old `SUPYSONIC_*` variables, a config mounted at `/etc/supysonic` (or `config/supysonic.conf`),
the `supysonic-cli` / `supysonic-server` commands and the `ghcr.io/fnyaker/nsupysonic` image tag
are still accepted, so an existing deployment upgrades in place. The PostgreSQL database and volume
names stay `supysonic` on purpose: they are the identity of the data on disk, not the brand.

## Android app

Every release attaches the native app as **`neezer-native.apk`** (universal) and
`neezer-native-<abi>.apk` (smaller, per CPU). Install it, enter your server's address, sign in.
At startup the app compares its version with the one your server publishes and offers the update
when it is older.

The first, WebView-based app (`android/`, released as `neezer.apk`) still ships and can be
installed beside it; its notes are in [android/README.md](../android/README.md).

## Desktop app

A native Linux app (Rust, GPUI), attached to every release in five formats:

| Your distribution | Install |
| --- | --- |
| Arch, Omarchy | `sudo pacman -U neezer-desktop-<version>-x86_64.pkg.tar.zst` |
| Debian 13+, Ubuntu 24.04+ | `sudo apt install ./neezer-desktop-<version>-x86_64.deb` |
| Fedora, RHEL 9+ | `sudo dnf install ./neezer-desktop-<version>-x86_64.rpm` |
| Any other distribution | `chmod +x neezer-desktop-<version>-x86_64.AppImage && ./neezer-desktop-<version>-x86_64.AppImage` |
| Sandboxed | `flatpak install --user ./neezer-desktop-<version>-x86_64.flatpak`, then `flatpak run fr.neezer.Desktop` |

Every package installs the app, its transcription sidecar, the launcher entry and the icon. The
Flatpak pulls its runtime (`org.freedesktop.Platform` 25.08) from Flathub on first install. How
each package is built and tested: [desktop/packaging/README.md](../desktop/packaging/README.md).

## Running without Docker

Neezer is a Python package (3.10+). It needs `ffmpeg` with `libopus` on the machine.

```sh
pip install . gunicorn
neezer-cli user add MyUser -p MyPassword
neezer-cli user setroles MyUser -A

# add a [deezer] section to your config (see config.sample), then:
neezer-cli deezer login-test              # check the arl
cd webapp && npm install && npm run build && cd ..   # the web player (Docker does this for you)
neezer-server                             # serves on :5722
```

Useful batch commands: `neezer-cli deezer lyrics` (archive lyrics for what you already have),
`deezer analyze` (measure tempo and style), `deezer embed` (genre embeddings). The optional extra
`pip install 'neezer[embedding]'` adds the audio feature extractor the genre studio can use.

Podcast transcription runs in a separate container: [podcast-media.md](podcast-media.md).

## Security

- The `arl` lives only in `.env`, the config file or the database, and is never shown again after
  it is saved (only its last four characters).
- Every `/api` route requires a login. Listen party, remote control and share links are
  capabilities: an unguessable id that opens only what its owner published, and they expire or can
  be revoked.
- Sessions use `HttpOnly` + `SameSite=Lax` cookies; set `NEEZER_SESSION_COOKIE_SECURE=yes` behind
  HTTPS.
- Podcast feeds are third-party content: their URLs are restricted to public addresses, and the
  connection is pinned to the address that was checked.
- The last security pass and its findings: [audit-securite.md](audit-securite.md).
