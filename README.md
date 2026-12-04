<div align="center">

<img src="mobile/brand/logo.svg" alt="" width="104">

# Neezer

**Your Deezer library, lossless, on your own server, on every device.**

[![Container](https://img.shields.io/badge/ghcr.io-neezer%3Alatest-2496ED?logo=docker&logoColor=white)](https://github.com/fnyaker/Neezer/pkgs/container/neezer)
[![Release](https://img.shields.io/github/v/release/fnyaker/Neezer?color=d2ff3c&labelColor=0c0c0b)](https://github.com/fnyaker/Neezer/releases/latest)
[![Tests](https://github.com/fnyaker/Neezer/actions/workflows/tests.yaml/badge.svg)](https://github.com/fnyaker/Neezer/actions/workflows/tests.yaml)
![License](https://img.shields.io/badge/license-AGPL--3.0-green.svg)

</div>

<img src="docs/screenshots/web-player.jpg" alt="The full-screen player: synced lyrics, the queue, and the cover's colours behind it">

Neezer is a self-hosted music app that turns your Deezer account into a library of your own. Every
track you play is fetched once in **FLAC**, kept on your server, and streamed from there to a fast
web player, a native **Android** app and a native **Linux desktop** app. Playlists, favourites,
mixes and podcasts all come along, and none of it stops working the day Deezer does.

It is a front end and an archive in one: Deezer supplies the music, Neezer owns the experience.

> [!NOTE]
> For personal use with your own Deezer account. FLAC needs a Deezer Premium subscription.
> The interface is in French.

## Highlights

- **Lossless, then yours.** Tracks are archived once in FLAC with their cover, lyrics and credits,
  then streamed as FLAC or Opus (320, 128 or 64 kb/s) to suit the connection. Your library keeps
  playing with Deezer unreachable or the account gone.
- **Listen together, in sync.** Start a listen party, share a link or a QR code, and every phone in
  the room plays the same music at the same instant, to within a millisecond. Guests need no
  account.
- **Remote control.** Hand a link to a friend and they drive your player from their own phone, with
  the same screens, from queue-only to full control. Links expire and can be cut at any time.
- **Every device, one library.** A web app that installs on any phone or computer, a native Android
  app (lock screen, Bluetooth, car display, offline downloads) and a native Linux app (MPRIS, media
  keys, gapless audio). The native apps even trade downloaded tracks over your home network.
- **Recommendations computed at home.** Flow with a mood dial, track and artist radios, genre
  stations, mixes from the measured energy and tempo of your own music, a yearly Récap. Nothing is
  borrowed from Deezer's algorithms.
- **Sound taken seriously.** Crossfade with silence trimming, volume normalisation, a 10-band
  equaliser, and output-latency compensation for Bluetooth speakers and TVs.
- **The rest of a real music app.** Synced lyrics, podcasts with chapters and transcripts,
  collaborative playlists, public playlist links, lyric cards and excerpts to share, export to
  Spotify or YouTube Music, uploads of your own files, and 50 audio-reactive animations.
- **For the whole household.** Invite people; each one gets their own library, history and
  recommendations. Any Subsonic client (Symfonium, DSub, Tempo…) can play the same library too.

## A look around

<img src="docs/screenshots/web-home.jpg" alt="Home: the mood dial, Flow, and new releases from the artists you follow">

<table>
  <tr>
    <td width="50%"><img src="docs/screenshots/web-playlist.jpg" alt="A playlist"></td>
    <td width="50%"><img src="docs/screenshots/listen-together.jpg" alt="Listen party and remote control, each behind one QR code"></td>
  </tr>
  <tr>
    <td align="center"><sub>Playlists, favourites and the library, instant at thousands of tracks</sub></td>
    <td align="center"><sub>Listen party and remote control: one QR code each</sub></td>
  </tr>
</table>

### Android

<img src="docs/screenshots/android.jpg" alt="The native Android app: home, full-screen player and library">

### Desktop

<img src="docs/screenshots/desktop.jpg" alt="The native Linux desktop app: synced lyrics, the player and the queue">

<sub>Every artist, title and cover shown here is invented for these screenshots
([`tools/showcase.py`](tools/showcase.py) builds that library).</sub>

## Get started

You need Docker, a Deezer account and its `arl` cookie
([how to find it](docs/deploy.md#your-deezer-arl)).

```sh
git clone https://github.com/fnyaker/Neezer.git && cd Neezer
cp .env.example .env      # set NEEZER_ADMIN_PASSWORD, POSTGRES_PASSWORD and DEEZER_ARL
docker compose up -d
```

Open **http://localhost:5722/app** and sign in with the admin account from `.env`. Update later with
`docker compose pull && docker compose up -d`.

**Apps:** the Android APK (`neezer-native.apk`) and the desktop packages (Arch, Debian/Ubuntu,
Fedora, AppImage, Flatpak) are attached to every [release](https://github.com/fnyaker/Neezer/releases/latest).

Configuration, Portainer, reverse proxies, the database, upgrades and running without Docker:
**[docs/deploy.md](docs/deploy.md)**.

## Contributing

[CLAUDE.md](CLAUDE.md) is the working process and the project's rules; [docs/](docs/README.md) maps
the rest, including the engineering notes for each part of the code and the commands that build and
test it. The roadmap is [todo.md](todo.md).

## Credits

Neezer began as a fork of [Supysonic](https://github.com/spl0k/supysonic), the Python Subsonic
server by Louis-Philippe Véronneau and Alban Féron. Its Deezer client is based on
[deezer-py](https://pypi.org/project/deezer-py/) by RemixDev, lyrics come from
[LRCLIB](https://lrclib.net), and the listen party's clock follows
[beatsync](https://github.com/freeman-jiang/beatsync).

Distributed under the **GNU AGPL-3.0-only** license. See [LICENSE](LICENSE).
