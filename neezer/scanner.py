# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2013-2023 Alban 'spl0k' Féron
#
# Distributed under terms of the GNU AGPLv3 license.

import logging
import os
import os.path
import mediafile
import time

from datetime import datetime
from queue import Queue, Empty as QueueEmpty
from threading import Thread, Event

from .covers import find_cover_in_folder, CoverFile
from .db import (
    Folder,
    Artist,
    Album,
    PodcastEpisode,
    Track,
    open_connection,
    close_connection,
)

# The root folder the provider archive lives in (``deezer/library.py``'s
# DEEZER_ROOT_NAME, kept a literal: importing the provider package from the
# scanner would make a local scan depend on it).
ARCHIVE_ROOT_NAME = "Deezer"
# Under it, what the provider keeps for itself and no scan ever lists: the
# episodes (``library.PODCAST_DIR_NAME``) and the sleeves (``coverstore``).
ARCHIVE_OWN_DIRS = ("Podcasts", "Covers")
# The formats an archived title can have: Deezer's two, and the YouTube
# fallback's own container.
ARCHIVE_EXTENSIONS = (".flac", ".mp3", ".opus", ".ogg", ".m4a", ".webm")


logger = logging.getLogger(__name__)


class StatsDetails:
    def __init__(self):
        self.artists = 0
        self.albums = 0
        self.tracks = 0


class Stats:
    def __init__(self):
        self.scanned = 0
        self.added = StatsDetails()
        self.deleted = StatsDetails()
        self.errors = []


class ScanQueue(Queue):
    def _init(self, maxsize):
        self.queue = set()
        self.__last_got = None

    def _put(self, item):
        if self.__last_got != item:
            self.queue.add(item)

    def _get(self):
        self.__last_got = self.queue.pop()
        return self.__last_got


class Scanner(Thread):
    def __init__(
        self,
        force=False,
        extensions=None,
        follow_symlinks=False,
        progress=None,
        on_folder_start=None,
        on_folder_end=None,
        on_done=None,
    ):
        super().__init__()

        if extensions is not None and not isinstance(extensions, list):
            raise TypeError("Invalid extensions type")

        self.__force = force
        self.__extensions = extensions
        self.__follow_symlinks = follow_symlinks

        self.__progress = progress
        self.__on_folder_start = on_folder_start
        self.__on_folder_end = on_folder_end
        self.__on_done = on_done

        self.__stopped = Event()
        self.__queue = ScanQueue()
        self.__stats = Stats()
        # root folder id -> whether it is the provider archive. Asked once per
        # file, answered by reading a root's titles: kept for this scanner's life.
        self.__archive_roots = {}

    scanned = property(lambda self: self.__stats.scanned)

    def __report_progress(self, folder_name, scanned):
        if self.__progress is None:
            return

        self.__progress(folder_name, scanned)

    def queue_folder(self, folder_name):
        if not isinstance(folder_name, str):
            raise TypeError("Expecting string, got " + str(type(folder_name)))

        self.__queue.put(folder_name)

    def run(self):
        opened = open_connection(True)

        # Whatever a scan meets, the caller is told it ended and the connection
        # is given back: a scan that raised used to leave the daemon believing
        # one was still running.
        try:
            while not self.__stopped.is_set():
                try:
                    folder_name = self.__queue.get(False)
                except QueueEmpty:
                    break

                try:
                    folder = Folder.get(name=folder_name, root=True)
                except Folder.DoesNotExist:
                    continue

                self.__scan_folder(folder)

            self.prune()
        finally:
            try:
                if self.__on_done is not None:
                    self.__on_done()
            finally:
                if opened:
                    close_connection()

    def stop(self):
        self.__stopped.set()

    @staticmethod
    def __is_archive_root(folder):
        """The provider archive: its catalogue rows (albums and titles imported
        but not downloaded yet) name folders and files that are not on disk,
        which is exactly what this scanner calls "deleted". It is kept by
        ``deezer/local.scan_local``, never by this scan."""
        if folder.name == ARCHIVE_ROOT_NAME:
            return True
        return (
            Track.select(Track.id)
            .where(
                (Track.root_folder == folder)
                & (Track.deezer_id.is_null(False) | Track.youtube_id.is_null(False))
            )
            .limit(1)
            .exists()
        )

    def __archive_root_of(self, path):
        """The provider archive ``path`` lives in, or None."""
        try:
            root = self.__find_root_folder(path)
        except Exception:
            return None
        return root if self.__holds_archive(root) else None

    def __holds_archive(self, root):
        known = self.__archive_roots.get(root.id)
        if known is None:
            known = self.__archive_roots[root.id] = self.__is_archive_root(root)
        return known

    @staticmethod
    def __provider_row(track):
        return track.deezer_id is not None or track.youtube_id is not None

    def __provider_keeps(self, path):
        """Whether ``path`` is the provider's to keep: the ONE guard of the
        three calls the folder watcher makes directly (scan, remove, move).

        A provider row outlives its file: the disk cleanup removes the audio
        and the title stays in every playlist, favourite and history, to be
        fetched again. An event on that file therefore says nothing about the
        row, which used to be deleted with all of them. A person's own files,
        uploads and files dropped under the archive included, are not concerned.
        """
        track = Track.get_or_none(path=path)
        if track is not None:
            return self.__provider_row(track)
        if PodcastEpisode.select().where(PodcastEpisode.path == path).exists():
            return True
        root = self.__archive_root_of(path)
        if root is None:
            return False
        parts = os.path.relpath(path, root.path).split(os.sep)
        # A download in progress is staged under a dot-directory or a ``.part``.
        if (
            parts[0] in ARCHIVE_OWN_DIRS
            or any(part.startswith(".") for part in parts)
            or path.endswith(".part")
        ):
            return True
        # Published in another format than its row says (MP3 for a FLAC): the
        # row is corrected a moment after the file appears.
        base, ext = os.path.splitext(path)
        if ext.lower() in ARCHIVE_EXTENSIONS:
            for other in ARCHIVE_EXTENSIONS:
                track = Track.get_or_none(path=base + other)
                if (
                    track is not None
                    and self.__provider_row(track)
                    and not os.path.exists(track.path)
                ):
                    return True
        return False

    @staticmethod
    def __volume_present(path):
        """Whether ``path`` holds anything at all. A disk that did not mount
        leaves its mount point empty, and "the file is gone" is only a fact
        while the volume is there."""
        try:
            entries = os.scandir(path)
        except OSError:
            return False
        try:
            return next(iter(entries), None) is not None
        except OSError:
            return False
        finally:
            close = getattr(entries, "close", None)
            if close is not None:
                close()

    def __scan_folder(self, folder):
        if self.__is_archive_root(folder):
            logger.info(
                "Folder %s is the provider archive: not scanned here", folder.name
            )
            return

        logger.info("Scanning folder %s", folder.name)

        if self.__on_folder_start is not None:
            self.__on_folder_start(folder)

        try:
            self.__scan_folder_content(folder)
        finally:
            # The watcher was detached for the scan: it is attached again even
            # when the scan raised.
            if self.__on_folder_end is not None:
                self.__on_folder_end(folder)

    def __scan_folder_content(self, folder):
        # Scan new/updated files
        to_scan = [folder.path]
        scanned = 0
        while not self.__stopped.is_set() and to_scan:
            path = to_scan.pop()
            # A directory this user cannot read (lost+found at the root of a
            # disk) or one removed since it was listed is noted and passed
            # over; it used to end the whole scan.
            try:
                entries = os.scandir(path)
            except OSError:
                logger.warning("Cannot read folder %s", path, exc_info=True)
                self.__stats.errors.append(path)
                continue
            try:
                for entry in entries:
                    if entry.name.startswith("."):
                        continue
                    if entry.is_symlink() and not self.__follow_symlinks:
                        continue
                    elif entry.is_dir():
                        to_scan.append(entry.path)
                    elif entry.is_file() and self.__check_extension(entry.path):
                        # Never the provider's: its root was refused above.
                        self.__scan_file(entry)
                        self.__stats.scanned += 1
                        scanned += 1

                        self.__report_progress(folder.name, scanned)
            finally:
                close = getattr(entries, "close", None)
                if close is not None:
                    close()

        prune = self.__volume_present(folder.path)
        if not prune and not self.__stopped.is_set():
            logger.warning(
                "Folder %s is missing or empty: nothing is removed", folder.path
            )
            if folder.path not in self.__stats.errors:
                self.__stats.errors.append(folder.path)

        # Remove deleted/moved folders
        folders = [folder] if prune else []
        while not self.__stopped.is_set() and folders:
            f = folders.pop()

            if not f.root and not os.path.isdir(f.path):
                self.__stats.deleted.tracks += f.delete_hierarchy()
                continue

            folders += f.children[:]

        # Remove files that have been deleted
        # Could be more efficient if done when walking on the files
        if prune and not self.__stopped.is_set():
            for track in Track.select().where(Track.root_folder == folder):
                if not os.path.exists(track.path) or not self.__check_extension(
                    track.path
                ):
                    self.remove_file(track.path)

        # Update cover art info
        folders = [folder]
        while not self.__stopped.is_set() and folders:
            f = folders.pop()
            self.find_cover(f.path)
            folders += f.children[:]

        if not self.__stopped.is_set():
            folder.last_scan = int(time.time())
            folder.save()

    def prune(self):
        if self.__stopped.is_set():
            return

        self.__stats.deleted.albums += Album.prune()
        self.__stats.deleted.artists += Artist.prune()
        Folder.prune()

    def __check_extension(self, path):
        if not self.__extensions:
            return True
        return os.path.splitext(path)[1][1:].lower() in self.__extensions

    def scan_file(self, path_or_direntry):
        path = getattr(path_or_direntry, "path", path_or_direntry)
        if not self.__provider_keeps(path):
            self.__scan_file(path_or_direntry)

    def __scan_file(self, path_or_direntry):
        # A file can vanish between being listed (or queued by the watcher) and
        # being looked at: moved, deleted, a download tool renaming its partial
        # file. That is a file that is simply not there any more, not a reason
        # to abort the whole scan — which is what an unguarded stat() did.
        try:
            if isinstance(path_or_direntry, str):
                path = path_or_direntry
                basename = os.path.basename(path)
                stat = os.stat(path)
            else:
                path = path_or_direntry.path
                basename = path_or_direntry.name
                stat = path_or_direntry.stat()
        except FileNotFoundError:
            return

        try:
            path.encode("utf-8")  # Test for badly encoded paths
        except UnicodeError:
            self.__stats.errors.append(path)
            return

        mtime = int(stat.st_mtime)

        tr = Track.get_or_none(path=path)
        if tr is not None:
            if not self.__force and not mtime > tr.last_modification:
                return

            tag = self.__try_load_tag(path)
            if tag is None:
                self.remove_file(path)
                return
            trdict = {}
        else:
            tag = self.__try_load_tag(path)
            if tag is None:
                return

            trdict = {"path": path}

        artist = (self.__sanitize_str(tag.artist) or "[unknown]")[:255]
        album = (self.__sanitize_str(tag.album) or "[non-album tracks]")[:255]
        albumartist = (self.__sanitize_str(tag.albumartist) or artist)[:255]

        trdict["disc"] = tag.disc or 1
        trdict["number"] = tag.track or 1
        trdict["title"] = (self.__sanitize_str(tag.title) or basename)[:255]
        trdict["year"] = tag.year
        # Cut like the three above: PostgreSQL and MySQL refuse a value longer
        # than the column, and one such tag used to end the scan there.
        trdict["genre"] = (self.__sanitize_str(tag.genre) or None) and (
            self.__sanitize_str(tag.genre)[:255]
        )
        trdict["duration"] = int(tag.length)
        trdict["has_art"] = bool(tag.images)

        trdict["bitrate"] = tag.bitrate // 1000
        trdict["last_modification"] = mtime

        tralbum = self.__find_album(albumartist, album)
        trartist = self.__find_artist(artist)

        if tr is None:
            trdict["root_folder"] = self.__find_root_folder(path)
            trdict["folder"] = self.__find_folder(path)
            trdict["album"] = tralbum
            trdict["artist"] = trartist
            trdict["created"] = datetime.fromtimestamp(mtime)
            if self.__holds_archive(trdict["root_folder"]):
                # ``Uploads/<user>/``: private to that person, whoever creates
                # the row (same rule as ``deezer/local.scan_local``).
                from .deezer.local import owner_from_path

                trdict["owner"] = owner_from_path(path)

            try:
                Track.create(**trdict)
                self.__stats.added.tracks += 1
            except ValueError:
                # Field validation error
                self.__stats.errors.append(path)
        else:
            if tr.album.id != tralbum.id:
                trdict["album"] = tralbum

            if tr.artist.id != trartist.id:
                trdict["artist"] = trartist

            try:
                for attr, value in trdict.items():
                    setattr(tr, attr, value)
                tr.save()
            except ValueError:
                # Field validation error
                self.__stats.errors.append(path)

    def remove_file(self, path):
        if not isinstance(path, str):
            raise TypeError("Expecting string, got " + str(type(path)))

        if self.__provider_keeps(path):
            return

        try:
            Track.get(path=path).delete_instance(recursive=True)
            self.__stats.deleted.tracks += 1
        except Track.DoesNotExist:
            pass

    def move_file(self, src_path, dst_path):
        if not isinstance(src_path, str):
            raise TypeError("Expecting string, got " + str(type(src_path)))
        if not isinstance(dst_path, str):
            raise TypeError("Expecting string, got " + str(type(dst_path)))

        if src_path == dst_path:
            return

        # Neither end: the provider renames its own files and rows itself.
        if self.__provider_keeps(src_path) or self.__provider_keeps(dst_path):
            return

        try:
            tr = Track.get(path=src_path)
        except Track.DoesNotExist:
            return

        try:
            tr_dst = Track.get(path=dst_path)
            root = tr_dst.root_folder
            folder = tr_dst.folder
            self.remove_file(dst_path)
            tr.root_folder = root
            tr.folder = folder
        except Track.DoesNotExist:
            root = self.__find_root_folder(dst_path)
            folder = self.__find_folder(dst_path)
            tr.root_folder = root
            tr.folder = folder
        tr.path = dst_path
        tr.save()

    def find_cover(self, dirpath):
        if not isinstance(dirpath, str):  # pragma: nocover
            raise TypeError("Expecting string, got " + str(type(dirpath)))

        if not os.path.exists(dirpath):
            return

        try:
            folder = Folder.get(path=dirpath)
        except Folder.DoesNotExist:
            return

        album_name = None
        track = folder.tracks.select().first()
        if track is not None:
            album_name = track.album.name

        cover = find_cover_in_folder(folder.path, album_name)
        folder.cover_art = cover.name if cover is not None else None
        folder.save()

    def add_cover(self, path):
        if not isinstance(path, str):  # pragma: nocover
            raise TypeError("Expecting string, got " + str(type(path)))

        try:
            folder = Folder.get(path=os.path.dirname(path))
        except Folder.DoesNotExist:
            return

        cover_name = os.path.basename(path)
        if not folder.cover_art:
            folder.cover_art = cover_name
            folder.save()
        elif folder.cover_art != cover_name:
            album_name = None
            track = folder.tracks.select().first()
            if track is not None:
                album_name = track.album.name

            current_cover = CoverFile(folder.cover_art, album_name)
            new_cover = CoverFile(cover_name, album_name)
            if new_cover.score > current_cover.score:
                folder.cover_art = cover_name
                folder.save()

    def __find_album(self, artist, album):
        ar = self.__find_artist(artist)
        al = ar.albums.where(Album.name == album).first()
        if al:
            return al

        self.__stats.added.albums += 1
        return Album.create(name=album, artist=ar)

    def __find_artist(self, artist):
        try:
            return Artist.get(name=artist)
        except Artist.DoesNotExist:
            self.__stats.added.artists += 1
            return Artist.create(name=artist)

    def __find_root_folder(self, path):
        path = os.path.dirname(path)
        # With its separator: the bare prefix let root "/music" claim the files
        # of root "/music2" (the mistake Folder.__hierarchy_prefix documents).
        here = path.rstrip(os.sep) + os.sep
        for folder in Folder.select().where(Folder.root):
            if here.startswith(folder.path.rstrip(os.sep) + os.sep):
                return folder

        raise Exception(
            "Couldn't find the root folder for '{}'.\nDon't scan files that aren't located in a defined music folder".format(
                path
            )
        )

    def __find_folder(self, path):
        children = []
        drive, _ = os.path.splitdrive(path)
        wanted = path
        path = os.path.dirname(path)
        folder = None
        while path not in (drive, "/"):
            try:
                folder = Folder.get(path=path)
                break
            except Folder.DoesNotExist:
                pass

            created = datetime.fromtimestamp(os.path.getmtime(path))
            children.append(
                {
                    "root": False,
                    "name": os.path.basename(path),
                    "path": path,
                    "created": created,
                }
            )
            path = os.path.dirname(path)

        # An assert would be compiled out by ``python -O`` and leave ``folder``
        # undefined (a NameError instead of a readable cause), so this is a real
        # check: a file whose path has no folder row above it cannot be scanned.
        if folder is None:
            raise Exception(
                "Couldn't find any parent folder for '{}'.\nDon't scan files that aren't located in a defined music folder".format(
                    wanted
                )
            )
        while children:
            folder = Folder.create(parent=folder, **children.pop())

        return folder

    def __try_load_tag(self, path):
        try:
            return mediafile.MediaFile(path)
        except mediafile.UnreadableFileError:
            return None

    def __sanitize_str(self, value):
        if value is None:
            return None
        return value.replace("\x00", "").strip()

    def stats(self):
        return self.__stats
