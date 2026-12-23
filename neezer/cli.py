# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2013-2023 Alban 'spl0k' Féron
#
# Distributed under terms of the GNU AGPLv3 license.

import click
import sys
import time

from click.exceptions import ClickException

from . import archiveroot
from .config import IniConfig
from .daemon.client import DaemonClient
from .daemon.exceptions import DaemonUnavailableError
from .db import Folder, User, init_database, open_read_only, release_database
from .managers.folder import FolderManager
from .managers.user import (
    InvalidUserName,
    LastAdmin,
    ServerAccountHolder,
    UserManager,
    UserNameTaken,
)
from .scanner import Scanner


class TimedProgressDisplay:
    def __init__(self, interval=5):
        self.__stdout = click.get_text_stream("stdout")
        self.__interval = interval
        self.__last_display = 0
        self.__last_len = 0

    def __call__(self, name, scanned):
        if time.time() - self.__last_display > self.__interval:
            progress = f"Scanning '{name}': {scanned} files scanned"
            self.__stdout.write("\b" * self.__last_len)
            self.__stdout.write(progress)
            self.__stdout.flush()

            self.__last_len = len(progress)
            self.__last_display = time.time()


@click.group()
def cli():
    """Neezer management command line interface"""
    pass


@cli.group()
def folder():
    """Folder management commands"""
    pass


@folder.command("list")
def folder_list():
    """Lists folders."""

    click.echo("Name\t\tPath\n----\t\t----")
    for f in Folder.select().where(Folder.root):
        click.echo(f"{f.name: <16}{f.path}")


@folder.command("add")
@click.argument("name")
@click.argument(
    "path",
    type=click.Path(exists=True, file_okay=False, dir_okay=True, resolve_path=True),
)
def folder_add(name, path):
    """Adds a folder.

    NAME can be anything but must be unique.
    PATH must point to an existing readable directory on the filesystem.

    If the daemon is running it will start to listen for changes in this folder but will
    not scan files already present in the folder.
    """

    try:
        FolderManager.add(name, path)
        click.echo(f"Folder '{name}' added")
    except ValueError as e:
        raise ClickException(str(e)) from e


@folder.command("delete")
@click.argument("name")
def folder_delete(name):
    """Deletes a folder.

    NAME is the name of the folder to delete.
    """

    try:
        FolderManager.delete_by_name(name)
        click.echo(f"Deleted folder '{name}'")
    except Folder.DoesNotExist as e:
        raise ClickException(f"Folder '{name}' does not exist.") from e


@folder.command("scan")
@click.argument(
    "folder",
    nargs=-1,
)
@click.option(
    "-f",
    "--force",
    is_flag=True,
    default=False,
    help="Force scan of already known files even if they haven't changed",
)
@click.option(
    "--background",
    "mode",
    flag_value="background",
    help="Scan the folder(s) in the background. Requires the daemon to be running.",
)
@click.option(
    "--foreground",
    "mode",
    flag_value="foreground",
    help="Scan the folder(s) in the foreground, blocking the processus while the scan is running.",
)
@click.pass_obj
def folder_scan(config, folder, force, mode):
    """Run a scan on specified folders.

    FOLDER is the name of the folder to scan. Multiple can be specified. If ommitted,
    all folders are scanned.
    """

    daemon = DaemonClient(config.DAEMON["socket"])

    # quick and dirty shorthand calls
    scan_bg = lambda: daemon.scan(folder, force)
    scan_fg = lambda: _folder_scan_foreground(config, daemon, folder, force)

    auto = not mode
    if auto:
        try:
            scan_bg()
        except DaemonUnavailableError:
            click.echo(
                "Couldn't connect to the daemon, scanning in foreground", err=True
            )
            scan_fg()
    elif mode == "background":
        try:
            scan_bg()
        except DaemonUnavailableError as e:
            raise ClickException(
                "Couldn't connect to the daemon, please use the '--foreground' option",
            ) from e
    elif mode == "foreground":
        scan_fg()


def _folder_scan_foreground(config, daemon, folders, force):
    try:
        progress = daemon.get_scanning_progress()
        if progress is not None:
            raise ClickException(
                "The daemon is currently scanning, can't start a scan now"
            )
    except DaemonUnavailableError:
        pass

    extensions = config.BASE["scanner_extensions"]
    if extensions:
        extensions = extensions.split(" ")

    def unwatch_folder(folder):
        try:
            daemon.remove_watched_folder(folder.path)
        except DaemonUnavailableError:
            pass

    def watch_folder(folder):
        try:
            daemon.add_watched_folder(folder.path)
        except DaemonUnavailableError:
            pass

    scanner = Scanner(
        force=force,
        extensions=extensions,
        follow_symlinks=config.BASE["follow_symlinks"],
        progress=TimedProgressDisplay(),
        on_folder_start=unwatch_folder,
        on_folder_end=watch_folder,
    )

    if folders:
        fstrs = folders
        folders = [
            f
            for f, in Folder.select(Folder.name)
            .where(Folder.root, Folder.name.in_(fstrs))
            .tuples()
        ]
        notfound = set(fstrs) - set(folders)
        if notfound:
            click.echo("No such folder(s): " + " ".join(notfound))
        for folder in folders:
            scanner.queue_folder(folder)
    else:
        for (folder,) in Folder.select(Folder.name).where(Folder.root).tuples():
            scanner.queue_folder(folder)

    scanner.run()
    stats = scanner.stats()

    click.echo("\nScanning done")
    click.echo(
        "Added: {0.artists} artists, {0.albums} albums, {0.tracks} tracks".format(
            stats.added
        )
    )
    click.echo(
        "Deleted: {0.artists} artists, {0.albums} albums, {0.tracks} tracks".format(
            stats.deleted
        )
    )
    if stats.errors:
        click.echo("Errors in:")
        for err in stats.errors:
            click.echo("- " + err)


@cli.group("user")
def user():
    """User management commands"""
    pass


@user.command("list")
def user_list():
    """Lists users."""

    click.echo("Name\t\tAdmin\tJukebox\tEmail")
    click.echo("----\t\t-----\t-------\t-----")
    for u in User.select():
        click.echo(
            "{: <16}{}\t{}\t{}".format(
                u.name, "*" if u.admin else "", "*" if u.jukebox else "", u.mail
            )
        )


@user.command("add")
@click.argument("name")
# A plain option, NOT click.password_option: that one prompts before the body
# runs, so --password-stdin never got a look in — the prompt ate the password
# line and aborted on the confirmation. The body prompts itself when neither
# source was given.
@click.option(
    "-p", "--password", default=None, help="Specifies the user's password"
)
@click.option(
    "--password-stdin",
    is_flag=True,
    help="Read the password from standard input instead of the command line "
    "(keeps it out of the process list and the shell history)",
)
@click.option("-e", "--email", default="", help="Sets the user's email address")
def user_add(name, password, password_stdin, email):
    """Adds a new user.

    NAME is the name (or login) of the new user.
    """
    if password_stdin:
        password = sys.stdin.readline().rstrip("\n")
    elif password is None:
        password = click.prompt("Password", hide_input=True, confirmation_prompt=True)

    try:
        UserManager.add(name, password, mail=email)
    except ValueError as e:
        raise ClickException(str(e)) from e


@user.command("delete")
@click.argument("name")
def user_delete(name):
    """Deletes a user.

    NAME is the name of the user to delete.
    """

    try:
        target = User.get(name=name)
    except User.DoesNotExist as e:
        raise ClickException(f"User '{name}' does not exist.") from e
    actor = (
        User.select()
        .where(
            (User.admin == True)  # noqa: E712
            & (User.disabled == False)  # noqa: E712
            & (User.id != target.id)
        )
        .order_by(User.id)
        .first()
    )
    if actor is None:
        raise ClickException("Cannot delete the last active administrator.")
    try:
        UserManager.delete_guarded(target.id, actor)
        click.echo(f"Deleted user '{name}'")
    except (LastAdmin, ServerAccountHolder) as e:
        raise ClickException(str(e)) from e


def _echo_role_change(username, name, value):
    click.echo(
        "{} '{}' {} rights".format("Granted" if value else "Revoked", username, name)
    )


@user.command("setroles")
@click.argument("name")
@click.option(
    "-A/-a", "--admin/--noadmin", default=None, help="Grant or revoke admin rights"
)
@click.option(
    "-J/-j",
    "--jukebox/--nojukebox",
    default=None,
    help="Grant or revoke jukebox rights",
)
def user_roles(name, admin, jukebox):
    """Enable/disable rights for a user.

    NAME is the login of the user to which grant or revoke rights.
    """

    try:
        user = User.get(name=name)
    except User.DoesNotExist as e:
        raise ClickException("No such user") from e

    if admin is not None:
        user.admin = admin
        _echo_role_change(name, "admin", admin)
    if jukebox is not None:
        user.jukebox = jukebox
        _echo_role_change(name, "jukebox", jukebox)
    user.save()


@user.command("changepass")
@click.argument("name")
@click.password_option("-p", "--password", help="New password")
def user_changepass(name, password):
    """Changes a user's password.

    NAME is the login of the user to which change the password.
    """

    try:
        UserManager.change_password2(name, password)
        click.echo(f"Successfully changed '{name}' password")
    except User.DoesNotExist as e:
        raise ClickException(f"User '{name}' does not exist.") from e


@user.command("rename")
@click.argument("name")
@click.argument("newname")
def user_rename(name, newname):
    """Renames a user.

    User NAME will then be known as NEWNAME.
    """

    if not name or not newname:
        raise ClickException("Missing user current name or new name")

    if name == newname:
        return

    try:
        UserManager.rename(name, newname)
    except User.DoesNotExist as e:
        raise ClickException("No such user") from e
    except (InvalidUserName, UserNameTaken) as e:
        raise ClickException(str(e)) from e
    click.echo(f"User '{name}' renamed to '{newname}'")


@cli.group("audit")
def audit_group():
    """Administrative audit trail"""
    pass


@audit_group.command("list")
@click.option("-n", "--limit", default=50, type=click.IntRange(1, 500))
def audit_list(limit):
    """The last administrative actions, newest first."""
    from .db import AuditLog

    for row in AuditLog.select().order_by(AuditLog.id.desc()).limit(limit):
        stamp = row.at.strftime("%Y-%m-%d %H:%M:%S") if row.at else "?"
        click.echo(
            "{}\t{}\t{}\t{}\t{}\t{}".format(
                stamp,
                row.actor or "-",
                row.action,
                row.target or "-",
                row.result or "ok",
                row.detail or "",
            )
        )


@cli.group("deezer")
def deezer():
    """Deezer proxy management commands"""
    pass


def _require_provider(config):
    from .deezer import get_provider

    provider = get_provider(config)
    if provider is None:
        raise ClickException(
            "Deezer proxy is disabled or misconfigured (check the [deezer] "
            "section: 'enabled', 'arl' and 'archive_dir')."
        )
    return provider


@deezer.command("login-test")
@click.pass_obj
def deezer_login_test(config):
    """Check that the configured ARL can log in to Deezer."""

    provider = _require_provider(config)
    try:
        provider.dz  # triggers the lazy login
    except Exception as e:
        raise ClickException(f"Login failed: {e}") from e

    click.echo(f"Logged in as '{provider.dz.current_user.get('name')}' (id {provider.user_id})")
    click.echo(f"Lossless (FLAC) available: {'yes' if provider.can_lossless else 'no'}")
    click.echo(f"Archive dir: {provider.archive_dir}")
    click.echo(f"Default quality: {provider.default_quality}")


@deezer.command("import")
@click.argument("ref")
@click.pass_obj
def deezer_import(config, ref):
    """Import a Deezer TRACK, ALBUM, PLAYLIST or SHOW (podcast) into the library.

    REF is a deezer.com URL or a 'track|album|playlist|show|episode <id>'
    reference. The audio is fetched lazily on first play; this only imports the
    metadata. Importing a podcast (show/episode) requires 'sync_user' to be set.
    """

    provider = _require_provider(config)
    from .deezer.archive import (
        parse_deezer_ref,
        import_track,
        import_album,
        import_playlist_tracks,
        import_show,
    )

    try:
        kind, did = parse_deezer_ref(ref)
    except ValueError as e:
        raise ClickException(str(e)) from e

    def _podcast_owner():
        sync_user = config.DEEZER.get("sync_user")
        if not sync_user:
            raise ClickException(
                "Importing a podcast requires 'sync_user' in the [deezer] config."
            )
        try:
            return User.get(name=sync_user)
        except User.DoesNotExist as e:
            raise ClickException(f"sync_user '{sync_user}' does not exist.") from e

    try:
        if kind == "track":
            import_track(provider, did)
            click.echo(f"Imported track {did}")
        elif kind == "album":
            tracks = import_album(provider, did)
            click.echo(f"Imported album {did}: {len(tracks)} tracks")
        elif kind == "playlist":
            tracks = import_playlist_tracks(provider, did)
            click.echo(f"Imported playlist {did}: {len(tracks)} tracks")
        elif kind in ("show", "episode"):
            user = _podcast_owner()
            show_id = did
            if kind == "episode":
                # Resolve the parent show; importing it pulls in this episode.
                info = provider.dz.api.get_episode(did)
                show_id = (info.get("podcast") or {}).get("id") or info.get("podcast_id")
                if not show_id:
                    raise ClickException(f"Could not resolve show for episode {did}")
            channel = import_show(provider, user, show_id)
            n = channel.episodes.count()
            click.echo(f"Imported podcast '{channel.title}' ({n} episodes)")
        else:
            raise ClickException(f"Cannot import a Deezer {kind}")
    except ClickException:
        raise
    except Exception as e:
        raise ClickException(str(e)) from e


@deezer.command("import-account")
@click.pass_obj
def deezer_import_account(config):
    """Import what is new in the server's Deezer account (its holder's favourites,
    followed artists…): the same import as Réglages → Sources → Mes comptes, so
    nothing removed here is put back, and nothing is removed."""

    provider = _require_provider(config)
    from . import access, libraryimport

    owner = None
    sync_user = config.DEEZER.get("sync_user")
    if sync_user:
        owner = User.get_or_none(User.name == sync_user)
        if owner is None:
            raise ClickException(f"sync_user '{sync_user}' does not exist.")
    row = access.ensure_server_account(owner=owner)
    if row.user_id is None:
        raise ClickException("The server's Deezer account has no holder: set 'sync_user' in [deezer].")

    class _App:
        deezer = provider
        testing = False

    _App.config = {"DEEZER": config.DEEZER}
    out = libraryimport.run(_App, row.id, kinds=list(libraryimport.KINDS))
    for kind, n in (out.get("added") or {}).items():
        click.echo(f"{kind}: {n} added")
    for kind, n in (out.get("kept") or {}).items():
        click.echo(f"{kind}: {n} already handled here, left as they are")
    if out.get("error"):
        raise ClickException(out["error"])


@deezer.command("sync")
@click.pass_obj
def deezer_sync(config):
    """Import Deezer playlists, favorites and recommendations into neezer."""

    provider = _require_provider(config)
    cfg = config.DEEZER
    sync_user = cfg.get("sync_user")
    if not sync_user:
        raise ClickException("Set 'sync_user' in the [deezer] config to a neezer username.")

    from .deezer.importer import DeezerImporter

    try:
        importer = DeezerImporter(provider, sync_user, progress=click.echo)
    except User.DoesNotExist as e:
        raise ClickException(
            f"sync_user '{sync_user}' does not exist (create it with 'neezer-cli user add')."
        ) from e

    click.echo("Logging in to Deezer...")
    try:
        provider.dz  # trigger login now so failures surface immediately
    except Exception as e:
        raise ClickException(f"Deezer login failed: {e}") from e
    click.echo(f"Logged in as '{provider.dz.current_user.get('name')}'.")

    try:
        out = importer.sync(cfg)
    except Exception as e:
        raise ClickException(str(e)) from e

    if "playlists" in out:
        click.echo(f"Playlists synced: {out['playlists']}")
    if "favorites" in out:
        click.echo(f"Favorite tracks: {out['favorites']}")
    if "recommendations" in out:
        click.echo(f"Recommendations: {out['recommendations']}")


def _lyrics_command(config, overwrite, limit):
    from .deezer.lyrics import backfill_archived_lyrics

    click.echo("Archiving lyrics for archived tracks (LRCLIB)...")
    stats = backfill_archived_lyrics(
        None, overwrite=overwrite, limit=limit, progress=click.echo
    )
    click.echo(
        "Done. synced={synced} plain={plain} none={missing} "
        "(scanned {scanned}, {skipped} already had a sidecar).".format(**stats)
    )


@cli.command("lyrics")
@click.option("--overwrite", is_flag=True, help="Re-fetch even tracks that already have a .lrc sidecar.")
@click.option("--limit", type=int, default=None, help="Stop after N processed tracks.")
@click.pass_obj
def lyrics_cmd(config, overwrite, limit):
    """Fetch and archive synced lyrics for every archived track that lacks them.

    Writes a '.lrc' sidecar next to each archived audio file (from the public
    LRCLIB API) and embeds the plain text in the file's tags. Tracks whose
    audio isn't archived yet are skipped.
    """
    _lyrics_command(config, overwrite, limit)


@deezer.command("lyrics")
@click.option("--overwrite", is_flag=True, help="Re-fetch even tracks that already have a .lrc sidecar.")
@click.option("--limit", type=int, default=None, help="Stop after N processed tracks.")
@click.pass_obj
def deezer_lyrics(config, overwrite, limit):
    """Alias of `neezer-cli lyrics`."""
    _lyrics_command(config, overwrite, limit)


@cli.command("enrich")
@click.option("--force", is_flag=True, help="Ask again even for tracks already tried.")
@click.option("--limit", type=int, default=None, help="Stop after N processed tracks.")
@click.pass_obj
def enrich_cmd(config, force, limit):
    """Complete the facts of archived tracks from MusicBrainz.

    Tries the ISRC, then AcoustID (needs 'fpcalc' and [enrich] acoustid_key),
    then a strict title/artist/length search, at the services' own pace (one
    request a second for MusicBrainz). Safe to interrupt and to run again.
    """
    from .enrich import backfill, queue as enrich_queue

    enrich_queue.configure(getattr(config, "ENRICH", None))
    job = backfill.make_job(force)
    click.echo("Enriching archived tracks (MusicBrainz)...")
    job.run(limit=limit)
    snap = job.snapshot()
    cov = backfill.coverage()
    click.echo(
        "Done. processed={done} failed={failed}. Library: {tried} tried, "
        "{untried} not yet, found by method {found}, outcomes {status}.".format(
            done=snap["done"], failed=snap["failed"], **cov
        )
    )
    if snap.get("failure_reasons"):
        for reason, n in sorted(snap["failure_reasons"].items(), key=lambda kv: -kv[1]):
            click.echo(f"  {n} x {reason}")


@deezer.command("migrate-disk")
@click.option("--force", is_flag=True, help="Start over instead of resuming an interrupted run.")
@click.option("--no-bpm", is_flag=True, help="Do not ask Deezer for the tempo of the tracks missing it.")
@click.pass_obj
def deezer_migrate_disk(config, force, no_bpm):
    """Bring the archives already on disk to the current format.

    Rewrites each archive's sidecar (no Deezer gain or rank, a facts block) and
    its tags (no Deezer ReplayGain, the oldest release date), outside the
    published file, and learns Deezer's published tempo where it is missing.
    Safe to run again and to interrupt: a second run changes nothing.
    """
    from .deezer import diskmigrate, get_provider

    provider = None if no_bpm else get_provider(config)
    job = diskmigrate.make_job(provider, force)
    click.echo("Migrating archived tracks...")
    stats = job.run()
    c = diskmigrate._counts
    click.echo(
        "Done. migrated={done} failed={failed} (sidecars {sidecar}, tags {tags}, "
        "tempos {bpm}).".format(**stats, **{k: c.get(k, 0) for k in ("sidecar", "tags", "bpm")})
    )
    _echo_failures(stats)


def _echo_failures(stats):
    """Print WHY a library job failed, not only how many times.

    "failed=37" on its own is a number to go looking for an explanation for;
    the ledger the job keeps already has one per track, so print the tally and
    the files rather than making the operator turn on debug logging and run the
    whole thing again.
    """
    reasons = stats.get("failure_reasons") or {}
    if not reasons:
        return
    click.echo("Failures, by cause:")
    for reason, n in sorted(reasons.items(), key=lambda kv: -kv[1]):
        click.echo(f"  {n:>5}x  {reason}")
    sample = stats.get("failures") or []
    if sample:
        click.echo("Failing tracks:")
        for f in sample:
            click.echo(f"  {f.get('track')}: {f.get('reason')}")
        hidden = stats.get("failed", 0) - len(sample)
        if hidden > 0:
            click.echo(f"  ... and {hidden} more (the job keeps a sample).")


@deezer.command("analyze")
@click.option("--force", is_flag=True, help="Re-measure even tracks that already have a verdict.")
@click.option("--limit", type=int, default=None, help="Stop after N measured tracks.")
@click.option(
    "--workers",
    type=int,
    default=0,
    help="Analyse this many tracks at once. 0 (the default) sizes it from the machine.",
)
@click.pass_obj
def deezer_analyze(config, force, limit, workers):
    """Measure tempo and style for every archived track that lacks them.

    The player is handed these instead of working them out live from the first
    seconds of each track. Normally this happens on its own the moment a track
    is archived; this is the catch-up for tracks that predate it, and the way to
    re-measure everything after the analysis itself improves.

    Parallel by default: half the machine's cores, so the other half keeps
    streaming and answering the database. Above one worker the Deezer bpm lookup
    is skipped (its session is not meant to be hammered from several threads)
    and the tempo is measured from the files instead.

    Resumable: the run checkpoints after every page, so a server that is
    restarted mid-library picks up where it stopped rather than starting over.
    """
    from .deezer import get_provider
    from .deezer.analysis import backfill

    # Optional: Deezer publishes a bpm per track, which is exact and free, so
    # with a provider the tempo comes from there and only the descriptors are
    # measured. Without one, everything is measured from the files.
    provider = get_provider(config)
    if provider is None:
        click.echo("Deezer proxy disabled; measuring tempo from the files.")

    click.echo("Analysing archived tracks...")
    stats = backfill(
        provider, force=force, limit=limit, progress=click.echo, workers=workers
    )
    click.echo(
        "Done. analysed={done} skipped={skipped} failed={failed} "
        "(scanned {scanned}).".format(**stats)
    )
    _echo_failures(stats)


@deezer.command("measure-compare")
@click.option("--limit", type=int, default=200, show_default=True,
              help="How many archived tracks to measure (spread evenly over the library).")
@click.option("--style", "styles", multiple=True,
              help="Only tracks whose genre is this one or under it in the tree "
                   "(repeatable): e.g. --style Hardcore --style Hardstyle.")
@click.option("--out", type=click.Path(dir_okay=False), default="measure-compare.csv",
              show_default=True, help="Where to write the per-track CSV.")
@click.pass_obj
def deezer_measure_compare(config, limit, styles, out):
    """Measure tracks with ffmpeg's filters AND with our own spectral code.

    The client-side analysis can only reuse the server's classifier if its numbers
    agree with ffmpeg's. They do for centroid, spread, rolloff and flux; flatness
    and entropy do not (they depend on ffmpeg's FFT noise floor and on a definition
    we could not recover), and the classifier's hard-dance rules read both. This
    writes the two sets side by side, with the tagged genre, so the mapping (or new
    thresholds) can be fitted on YOUR music. Read-only: nothing is stored.
    """
    import csv
    import json
    import os
    import shutil
    import subprocess  # nosec B404 - ffmpeg on a fixed argument list, no shell

    import numpy as np

    from .db import Track, TrackAnalysis
    from .deezer import analysis as ana
    from .deezer import measure as M

    # The full path, not the bare name: a "ffmpeg" picked off $PATH by execvp is
    # whatever a compromised or careless PATH puts first (B607).
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        raise ClickException("ffmpeg is not installed (or not on PATH)")

    query = (Track.select().join(TrackAnalysis, on=(TrackAnalysis.track == Track.id))
             .where(Track.last_modification > 0))
    if styles:
        from . import discover, genretree

        nodes = [n for n in (genretree.get().node(x) for x in styles) if n]
        if not nodes:
            raise ClickException("unknown style: " + ", ".join(styles))
        query = query.where(TrackAnalysis.style.in_(list(discover.style_names(nodes))))
    rows = list(query.order_by(Track.id))
    rows = [t for t in rows if t.path and os.path.isfile(t.path)]
    if not rows:
        raise ClickException("no archived, analysed track to measure")
    step = max(1, len(rows) // limit)
    rows = rows[::step][:limit]
    keys = ("centroid", "spread", "flatness", "flatness_hi", "rolloff", "flux_peak", "entropy")
    written = 0
    with open(out, "w", newline="") as fp:
        w = csv.writer(fp)
        w.writerow(["track", "style", "rate", "channels"] + [f"ffmpeg_{k}" for k in keys]
                   + [f"own_{k}" for k in keys])
        for i, t in enumerate(rows, 1):
            try:
                rate, ch = ana.probe_audio(t.path)
                ref = ana._spectral(t.path)
                raw = subprocess.run(  # nosec B603 - a fixed argument list, no shell
                    [ffmpeg, "-v", "0", "-t", str(ana.MAX_SECONDS), "-i", t.path,
                     "-map", "0:a:0", "-f", "f32le", "pipe:1"],
                    capture_output=True, check=True).stdout
                a = np.frombuffer(raw, np.float32).reshape(-1, ch)
                mine = M.measure([a[:, c] for c in range(ch)], rate)
                style = t.analysis.get().style if t.analysis.count() else ""
                w.writerow([t.title, style, rate, ch] + [round(ref[k], 5) for k in keys]
                           + [round(mine[k], 5) for k in keys])
                written += 1
            except Exception as exc:
                click.echo(f"  skipped {t.path}: {exc}")
            if i % 10 == 0:
                click.echo(f"  {i}/{len(rows)}")
    if not written:
        raise ClickException(
            "no track could be measured (see the reasons above): nothing worth keeping in " + out
        )
    click.echo(f"Wrote {written} tracks to {out}")


@deezer.command("measure-verdicts")
@click.option("--titles", type=click.IntRange(1, 500), default=40, show_default=True,
              help="How many lossless titles to compare, spread evenly over the library.")
@click.option("--lossy", type=click.IntRange(0, 200), default=10, show_default=True,
              help="How many lossy ones, as a control.")
@click.option("--minutes", type=click.FloatRange(0.1, 240), default=15, show_default=True,
              help="Stop after this long, waiting included.")
def deezer_measure_verdicts(titles, lossy, minutes):
    """Would our own spectral code change a track's genre or gain?

    Measures the same titles with ffmpeg's filters and with our code, and compares the
    final verdicts. Read-only: the database connection refuses writes. Runs behind
    everything else and waits while somebody listens.
    """
    try:
        from .deezer import measurecompare
    except ImportError as exc:
        raise ClickException("numpy is not installed") from exc

    found = measurecompare.compare(titles, lossy, minutes, say=click.echo)
    if not any(c["titles"] for c in found.values()):
        raise ClickException("nothing was compared")


@deezer.command("bpm-audit")
@click.option("--limit", type=int, default=200, show_default=True,
              help="How many archived tracks to check, most played first.")
@click.pass_obj
def deezer_bpm_audit(config, limit):
    """Check Deezer's published tempo against your own files.

    For the most-played archived tracks: Deezer's figure, the tempo measured
    from the file, and how the two relate. The measurement can be wrong too,
    so every disagreement is listed for you to listen to. Nothing is written.
    """
    from .deezer import get_provider
    from .deezer.analysis import audit_published_tempo

    provider = get_provider(config)
    click.echo(f"Checking Deezer's tempo against up to {limit} archived tracks...")
    s = audit_published_tempo(provider, limit=limit, progress=click.echo)
    if s["error"] and not s["scanned"]:
        raise ClickException(s["error"])
    measured = s["agree"] + s["half"] + s["double"] + s["triplet"] + s["other"]

    def pct(n, of):
        return f"{100 * n / of:.0f}%" if of else "-"

    click.echo(f"Checked {s['scanned']} tracks.")
    click.echo(f"  Deezer publishes a tempo for {s['published']} ({pct(s['published'], s['scanned'])}); "
               f"none for {s['none']}.")
    click.echo(f"  The file's own reading was too unsure to judge {s['unsure']} of them.")
    click.echo(f"  Of the {measured} left:")
    for key, what in (
        ("agree", "agree with the file"),
        ("half", "are HALF the file's tempo (listed an octave low)"),
        ("double", "are DOUBLE the file's tempo"),
        ("triplet", "are 3:2 or 2:3 off"),
        ("other", "disagree otherwise"),
    ):
        click.echo(f"    {s[key]:>5} ({pct(s[key], measured):>4}) {what}")
    if s["by_style"]:
        click.echo("  By style (agreeing / checked):")
        for style, per in sorted(s["by_style"].items(), key=lambda kv: -kv[1]["total"]):
            click.echo(f"    {style:<22} {per['agree']:>4} / {per['total']:<4} "
                       f"({pct(per['agree'], per['total'])})")
    if s["disagree"]:
        click.echo("  Disagreements (listen before trusting either figure):")
        for d in s["disagree"]:
            click.echo(f"    {d['track']} [{d['style']}]: Deezer {d['deezer']:g}, "
                       f"file {d['file']:g} (confidence {d['confidence']:.2f}, {d['relation']})")
    if s["error"]:
        click.echo(f"Stopped early: {s['error']}")


@deezer.command("embed")
@click.option("--force", is_flag=True, help="Re-extract even tracks that already have a vector.")
@click.option("--limit", type=int, default=None, help="Stop after N extracted tracks.")
@click.option("--self-test", is_flag=True, help="Only check the extractor is set up correctly.")
@click.option(
    "--workers",
    type=int,
    default=0,
    help="Extract this many tracks at once. 0 (the default) sizes it from the machine.",
)
@click.pass_obj
def deezer_embed(config, force, limit, self_test, workers):
    """Extract the audio embedding used by the genre tagging studio.

    Needs onnxruntime and a copy of the ONNX feature extractor. Import one in
    the web UI's genre studio ("Extracteur" card) — it lands in
    <cache_dir>/models/ — or point [deezer] embed_model at a copy of your own.

    Get the DYNAMIC-batch export (the "-bs64" one has a fixed batch of 64 and
    will be refused):
    https://essentia.upf.edu/models/feature-extractors/discogs-effnet/discogs-effnet-bsdynamic-1.onnx

    The model is a third-party artefact with its own licence, so it is never
    downloaded for you.

    Run --self-test FIRST. A mel front-end that does not match what the model was
    trained on does not crash — it produces vectors that look healthy and mean
    nothing, and everything downstream then learns nothing. The test catches
    that without needing a reference: two halves of the same track must embed
    closer together than two different tracks do.
    """
    from .db import Track
    from .deezer.analysis import backfill_embeddings
    from .deezer.embedding import self_test as run_self_test
    from .deezer.embedding import why_unavailable

    why = why_unavailable()
    if why:
        click.echo(f"Extractor unavailable: {why}")
        raise SystemExit(1)

    if self_test:
        paths = [
            t.path
            for t in Track.select().where(Track.last_modification > 0).limit(30)
            if t.path
        ]
        click.echo("Checking the extractor on your own tracks...")
        res = run_self_test(paths, progress=click.echo)
        if res.get("ok"):
            click.echo(
                "OK — same track {same_track}, different tracks {different_tracks} "
                "(margin {margin}, {tracks} tracks).".format(**res)
            )
            return
        click.echo(f"FAILED: {res.get('reason')}")
        raise SystemExit(1)

    click.echo("Extracting embeddings...")
    stats = backfill_embeddings(
        force=force, limit=limit, workers=workers, progress=click.echo
    )
    click.echo(
        "Done. embedded={done} skipped={skipped} failed={failed} "
        "(scanned {scanned}).".format(**stats)
    )
    _echo_failures(stats)


@deezer.command("scan-local")
@click.pass_obj
def deezer_scan_local(config):
    """Import user-dropped audio files from the archive dir as local tracks.

    Any audio file you copy into archive_dir becomes a normal library track
    (searchable, playlistable, streamable) tagged as local — the Deezer sync
    leaves it alone. Runs automatically on each sync too.
    """
    cfg = config.DEEZER
    archive = cfg.get("archive_dir")
    if not archive:
        raise ClickException("Set 'archive_dir' in the [base] config.")
    from .deezer import local

    out = local.scan_local(archive)
    click.echo(f"Local scan: {out['added']} added, {out['removed']} removed.")


@cli.group("podcast")
def podcast_group():
    """Podcast management commands"""
    pass


@podcast_group.command("chapters")
@click.option("--force", is_flag=True, help="Scan again even episodes already scanned.")
@click.option(
    "--urls",
    is_flag=True,
    help="Also follow the chapters URL the publisher embedded in the file.",
)
@click.option("--limit", type=int, default=None, help="Stop after N scanned episodes.")
@click.pass_obj
def podcast_chapters(config, force, urls, limit):
    """Extract the chapters of every archived podcast episode.

    Reads the archived file itself (sidecar, MP4 chpl, ID3 CHAP/CTOC), never a
    provider, and does not depend on the Réglages extraction switch: the command
    is explicit. Safe to interrupt and to run again: an episode already scanned
    is skipped unless --force. --urls makes one SSRF-guarded request per episode
    whose file names a chapters URL, off unless asked here or switched on in
    Réglages.
    """
    from .db import PodcastChapter
    from .deezer import chapters

    click.echo("Extracting podcast chapters...")
    job = chapters.make_job(force=force, allow_url=urls, page_size=50)
    job.run(limit=limit)
    stats = job.snapshot()
    click.echo(
        "Done. scanned={done} failed={failed} chapters={n}.".format(
            **stats, n=PodcastChapter.select().count()
        )
    )
    _echo_failures(stats)


@cli.group("transcribe")
def transcribe_group():
    """Speech-to-text management commands"""
    pass


def _admin_user():
    admin = User.select().where(User.admin == True).order_by(User.id).first()  # noqa: E712
    if admin is None:
        raise ClickException(
            "Aucun compte admin : la transcription manuelle a besoin d'un "
            "demandeur (crées-en un avec 'neezer-cli user add')."
        )
    return admin


def _mmss(milliseconds):
    seconds = max(0, int(milliseconds or 0)) // 1000
    return f"{seconds // 60}:{seconds % 60:02d}"


def _print_transcribe_status(state):
    click.echo(
        "Transcription : {state} (runner {runner}{reason}).".format(
            state="activée" if state["enabled"] else "désactivée",
            runner=state["runner"],
            reason="" if state["available"] else f", indisponible : {state['reason']}",
        )
    )
    counts = state["counts"]
    click.echo(
        "File : {queued} en attente, {leased} loués, {running} en cours, "
        "{ready} prêts, {error} en échec, {stopped} arrêtés.".format(**counts)
    )
    budget = state["budget"]
    if budget["limit_ms"]:
        click.echo(
            "Budget automatique : {used:.0f} / {limit:.0f} min sur 24 h.".format(
                used=budget["used_ms"] / 60000.0,
                limit=budget["limit_ms"] / 60000.0,
            )
        )
    else:
        click.echo("Budget automatique : illimité.")
    for item in state["active"]:
        click.echo(
            "  {status:<8} {progress:>5.1f}%  {done}/{duration}  {title}".format(
                status=item["status"],
                progress=(item["progress"] or 0.0) * 100.0,
                done=_mmss(item["done_ms"]),
                duration=_mmss(item["duration_ms"]),
                title=item["title"],
            )
        )
        if item.get("error"):
            click.echo(f"           cause : {item['error']}")
    others = state.get("active_total", 0) - len(state["active"])
    if others > 0:
        click.echo(f"  … et {others} autres")


def _print_episode_status(item):
    line = "{title} : {status}".format(
        title=item.get("title") or item["episode_id"], status=item["status"]
    )
    if item.get("duration_ms"):
        line += " ({progress:.1f} %, {done}/{duration}, {n} segments)".format(
            progress=(item.get("progress") or 0.0) * 100.0,
            done=_mmss(item.get("done_ms")),
            duration=_mmss(item.get("duration_ms")),
            n=item.get("n_segments") or 0,
        )
    click.echo(line)
    if item.get("language"):
        click.echo(f"  langue {item['language']}, moteur {item.get('engine') or '?'}")
    if item.get("error"):
        click.echo(f"  cause : {item['error']} {item.get('error_message') or ''}".rstrip())
    if item.get("transcript_path"):
        click.echo(f"  sidecar : {item['transcript_path']}")


@podcast_group.command("transcribe")
@click.option("--all", "all_", is_flag=True,
              help="Mettre en file le fonds des émissions marquées (budget et reprise).")
@click.option("--episode", "episodes", multiple=True, metavar="ID",
              help="Mettre en file cet épisode archivé (répétable).")
@click.option("--stop", is_flag=True, help="Arrêter ce qui est en file ou en cours.")
@click.option("--status", is_flag=True, help="Afficher la file et les causes d'échec.")
@click.option("--limit", type=int, default=None,
              help="Avec --all : ne mettre en file que N épisodes.")
@click.pass_obj
def podcast_transcribe(config, all_, episodes, stop, status, limit):
    """Queue or inspect podcast transcription (never runs the engine).

    The work happens on the background runner: a new archived episode of a show
    marked "Transcrire automatiquement" is queued on its own, and this command
    is the explicit catch-up. `--all` queues the backlog as an automatic
    (budgeted, resumable) job; `--episode` queues a manual one, which passes
    ahead of the automatic jobs. Re-running either is idempotent.
    """
    from .deezer import workload
    from .transcribe import job, settings

    workload.renice(15)
    if status:
        state = job.queue_status()
        _print_transcribe_status(state)
        for episode_id in episodes:
            _print_episode_status(job.episode_status(episode_id))
        return
    if stop:
        if episodes:
            for episode_id in episodes:
                try:
                    out = job.stop(episode_id)
                except job.QueueError as exc:
                    click.echo(f"{episode_id} : rien à arrêter ({exc.code}).")
                else:
                    click.echo(f"{episode_id} : {out['status']}.")
            return
        out = job.stop_all()
        click.echo(
            "Arrêt : {stopped} en file arrêtés, {stopping} en cours avertis.".format(**out)
        )
        return
    if not all_ and not episodes:
        raise ClickException(
            "Indique --episode <id>, --all, --stop ou --status."
        )
    if episodes:
        admin = _admin_user()
        for episode_id in episodes:
            try:
                out = job.enqueue(episode_id, user=admin)
            except job.QueueError as exc:
                click.echo(f"{episode_id} : refusé ({exc.code}) — {exc.message}")
                continue
            if out["status"] == "queued":
                click.echo(
                    f"{episode_id} : en file (position {out.get('position') or '?'}"
                    f"{', en attente d’un runner' if out.get('waiting') else ''})."
                )
            else:
                click.echo(f"{episode_id} : déjà {out['status']}.")
        return
    values = settings.load()
    if not values["enabled"]:
        raise ClickException(
            "La transcription est désactivée : active [transcribe] enabled et "
            "installe whisper.cpp + un modèle (chemins dans le fichier de configuration)."
        )
    estimate = job.estimate()
    click.echo(
        "{episodes} épisode(s) archivé(s) à transcrire : {hours} h d'audio, "
        "environ {cpu} h de CPU à 2× le temps réel.".format(
            episodes=estimate["episodes"],
            hours=estimate["audio_hours"],
            cpu=estimate["cpu_hours"],
        )
    )
    if not estimate["episodes"]:
        click.echo("Rien à mettre en file.")
        return
    summary = job.queue_backlog(backlog="all", user=None, limit=limit)
    click.echo(
        "Mis en file : {queued}. Ignorés : {skipped}.".format(
            queued=summary["queued"],
            skipped=", ".join(
                f"{reason}={number}" for reason, number in sorted(summary["skipped"].items())
            )
            or "aucun",
        )
    )
    click.echo(
        "Le runner reprend le fonds au fur et à mesure ; "
        "'podcast transcribe --status' montre l'avancement."
    )


@transcribe_group.command("rebuild")
@click.option("--limit", type=int, default=None,
              help="S'arrêter après N transcriptions reconstruites.")
@click.pass_obj
def transcribe_rebuild(config, limit):
    """Rebuild the database index from the .transcript.json sidecars.

    The text lives next to the episode on the data disk; this recreates the
    rows and segments of a fresh database without touching the audio, and never
    deletes a sidecar whose episode it does not know. Safe to run again.
    """
    from .deezer import workload
    from .transcribe import job

    workload.renice(15)
    try:
        stats = job.rebuild(limit=limit)
    except job.QueueError as exc:
        raise ClickException(exc.message) from exc
    click.echo(
        "Sidecars lus : {scanned}, reconstruits : {rebuilt}, "
        "ignorés : {skipped}, en échec : {failed}.".format(**stats)
    )
    for reason, number in sorted(stats["failure_reasons"].items(), key=lambda kv: -kv[1]):
        click.echo(f"  {number:>5}x  {reason}")


@cli.group("db")
def db_group():
    """Database management commands"""
    pass


@db_group.command("uri")
@click.pass_obj
def db_uri(config):
    """Print the database URI actually in force, and exit.

    Which config file won is not obvious — there are several discovery paths
    plus NEEZER_CONFIG (or its pre-rebrand alias SUPYSONIC_CONFIG) — and getting
    it wrong points the server at a DIFFERENT,
    empty database, which looks exactly like data loss. This answers the
    question directly, with no connection attempt, so a container can check
    before it boots.
    """
    click.echo(config.BASE["database_uri"])


@db_group.command("migrate-to")
@click.argument("dest_uri")
@click.option(
    "--from",
    "source_uri",
    default=None,
    help="Source database URI (defaults to the configured [base] database_uri).",
)
@click.option(
    "--skip-if-populated",
    is_flag=True,
    help="Exit successfully (instead of erroring) if the destination already "
    "holds data. Used for idempotent boot-time migrations.",
)
@click.pass_obj
def db_migrate_to(config, dest_uri, source_uri, skip_if_populated):
    """Copy all data into another database, e.g. SQLite -> PostgreSQL.

    DEST_URI is a database URI such as
    postgresql://neezer:neezer@db/neezer

    The destination schema is created automatically and the copy refuses to run
    if the destination already contains data (unless --skip-if-populated).
    """
    from .db import migrate_database

    if source_uri is None:
        source_uri = config.BASE["database_uri"]

    def _progress(table, count):
        click.echo(f"  {table}: {count} rows")

    click.echo(f"Migrating {source_uri} -> {dest_uri}")
    try:
        copied = migrate_database(
            source_uri,
            dest_uri,
            progress=_progress,
            skip_if_populated=skip_if_populated,
        )
    except Exception as exc:  # surface as a clean CLI error
        raise ClickException(str(exc))

    if copied is None:
        click.echo("Destination already populated; nothing to migrate.")
    else:
        total = sum(copied.values())
        click.echo(f"Done. Copied {total} rows across {len(copied)} tables.")


# Commands that must answer WITHOUT touching the database. `db uri` exists
# precisely to be run when the database is unreachable or misconfigured — a
# pre-flight check that opened a connection would fail for the very reason you
# are running it.
_NO_DATABASE = {("db", "uri")}
# ...and those that run beside a live server and must not be able to touch it.
_READ_ONLY = {"measure-verdicts"}


def _command(argv):
    return tuple(a for a in argv if not a.startswith("-"))[:2]


def _needs_database(argv) -> bool:
    return _command(argv) not in _NO_DATABASE


def main():
    config = IniConfig.from_common_locations()
    # Publish it process-wide: the embedding module looks the model up through
    # the active config, and with no Flask app context the CLI is the only place
    # that knows where the cache (and therefore an uploaded model) lives.
    from . import config as config_module

    config_module.current_config = config
    if not _needs_database(sys.argv[1:]):
        cli.main(obj=config)
        return
    if _READ_ONLY.intersection(_command(sys.argv[1:])):
        try:
            open_read_only(config.BASE["database_uri"])
        except RuntimeError as exc:
            sys.exit(f"Error: {exc}")
    else:
        init_database(config.BASE["database_uri"])
        archiveroot.settle(config)
    try:
        cli.main(obj=config)
    finally:
        release_database()


if __name__ == "__main__":
    main()
