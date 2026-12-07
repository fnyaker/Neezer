# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2019 Alban 'spl0k' Féron
#
# Distributed under terms of the GNU AGPLv3 license.

from multiprocessing import AuthenticationError
from multiprocessing.connection import Client, answer_challenge, deliver_challenge

from .exceptions import DaemonUnavailableError
from ..config import get_current_config
from ..utils import get_secret_key

__all__ = ["DaemonClient"]

# How long the daemon gets to answer, handshake included. Its commands are
# immediate; without a bound, a daemon whose listener is stuck or gone (the
# socket still accepts: kernel backlog) parked the calling request thread for
# ever.
TIMEOUT = 10.0


class _BoundedBytes:
    """The two calls the handshake makes, with the wait bounded."""

    def __init__(self, connection):
        self.__connection = connection

    def recv_bytes(self, maxlength=None):
        if not self.__connection.poll(TIMEOUT):
            raise DaemonUnavailableError("The daemon does not answer")
        return self.__connection.recv_bytes(maxlength)

    def send_bytes(self, data):
        return self.__connection.send_bytes(data)


def connect(address, key):
    """An authenticated connection to the daemon, or DaemonUnavailableError.

    ``Client(address, authkey=key)`` does the same handshake with blocking
    reads; this one runs it over ``_BoundedBytes``."""
    try:
        connection = Client(address=address)
    except OSError:
        raise DaemonUnavailableError(f"Couldn't connect to daemon at {address}")
    try:
        bounded = _BoundedBytes(connection)
        answer_challenge(bounded, key)
        deliver_challenge(bounded, key)
    except DaemonUnavailableError:
        connection.close()
        raise
    except (OSError, EOFError, AuthenticationError):
        connection.close()
        raise DaemonUnavailableError(f"Couldn't connect to daemon at {address}")
    return connection


def receive(connection):
    """The daemon's answer, or DaemonUnavailableError when it does not come
    (the handler failed and closed the connection, or the daemon is stuck)."""
    try:
        if not connection.poll(TIMEOUT):
            raise DaemonUnavailableError("The daemon does not answer")
        return connection.recv()
    except (OSError, EOFError):
        raise DaemonUnavailableError("The daemon dropped the connection")


class DaemonCommand:
    def apply(self, connection, daemon):
        raise NotImplementedError()


class WatcherCommand(DaemonCommand):
    def __init__(self, folder):
        self._folder = folder


class AddWatchedFolderCommand(WatcherCommand):
    def apply(self, connection, daemon):
        if daemon.watcher is not None:
            daemon.watcher.add_folder(self._folder)


class RemoveWatchedFolder(WatcherCommand):
    def apply(self, connection, daemon):
        if daemon.watcher is not None:
            daemon.watcher.remove_folder(self._folder)


class ScannerCommand(DaemonCommand):
    pass


class ScannerProgressCommand(ScannerCommand):
    def apply(self, connection, daemon):
        scanner = daemon.scanner
        rv = scanner.scanned if scanner is not None and scanner.is_alive() else None
        connection.send(ScannerProgressResult(rv))


class ScannerStartCommand(ScannerCommand):
    def __init__(self, folders=[], force=False):
        self.__folders = folders
        self.__force = force

    def apply(self, connection, daemon):
        daemon.start_scan(self.__folders, self.__force)


class JukeboxCommand(DaemonCommand):
    def __init__(self, action, args):
        self.__action = action
        self.__args = args

    def apply(self, connection, daemon):
        if daemon.jukebox is None:
            connection.send(JukeboxResult(None))
            return

        playlist = None
        if self.__action == "get":
            playlist = daemon.jukebox.playlist
        elif self.__action == "status":
            pass
        else:
            func = None

            if self.__action == "set":
                func = daemon.jukebox.set
            elif self.__action == "start":
                func = daemon.jukebox.start
            elif self.__action == "stop":
                func = daemon.jukebox.stop
            elif self.__action == "skip":
                func = daemon.jukebox.skip
            elif self.__action == "add":
                func = daemon.jukebox.add
            elif self.__action == "clear":
                func = daemon.jukebox.clear
            elif self.__action == "remove":
                func = daemon.jukebox.remove
            elif self.__action == "shuffle":
                func = daemon.jukebox.shuffle
            elif self.__action == "setGain":
                func = daemon.jukebox.setgain

            try:
                func(*self.__args)
            except (IndexError, ValueError, TypeError):  # nosec B110 - see below
                # An index out of the playlist, a negative offset: the command
                # is ignored and the state answered, as for any other action.
                pass

        rv = JukeboxResult(daemon.jukebox)
        rv.playlist = playlist
        connection.send(rv)


class DaemonCommandResult:
    pass


class ScannerProgressResult(DaemonCommandResult):
    def __init__(self, scanned):
        self.__scanned = scanned

    scanned = property(lambda self: self.__scanned)


class JukeboxResult(DaemonCommandResult):
    def __init__(self, jukebox):
        if jukebox is None:
            self.playing = False
            self.index = -1
            self.gain = 1.0
            self.position = 0
        else:
            self.playing = jukebox.playing
            self.index = jukebox.index
            self.gain = jukebox.gain
            self.position = jukebox.position
        self.playlist = ()


class DaemonClient:
    def __init__(self, address=None):
        self.__address = address or get_current_config().DAEMON["socket"]
        self.__key = get_secret_key("daemon_key")

    def __get_connection(self):
        if not self.__address:
            raise DaemonUnavailableError("No daemon address set")
        return connect(self.__address, self.__key)

    @staticmethod
    def __send(connection, command):
        try:
            connection.send(command)
        except OSError:
            raise DaemonUnavailableError("The daemon dropped the connection")

    def add_watched_folder(self, folder):
        if not isinstance(folder, str):
            raise TypeError("Expecting string, got " + str(type(folder)))
        with self.__get_connection() as c:
            self.__send(c, AddWatchedFolderCommand(folder))

    def remove_watched_folder(self, folder):
        if not isinstance(folder, str):
            raise TypeError("Expecting string, got " + str(type(folder)))
        with self.__get_connection() as c:
            self.__send(c, RemoveWatchedFolder(folder))

    def get_scanning_progress(self):
        with self.__get_connection() as c:
            self.__send(c, ScannerProgressCommand())
            return receive(c).scanned

    def scan(self, folders=[], force=False):
        if not isinstance(folders, (list, tuple)):
            raise TypeError("Expecting list, got " + str(type(folders)))
        with self.__get_connection() as c:
            self.__send(c, ScannerStartCommand(folders, force))

    def jukebox_control(self, action, *args):
        if not isinstance(action, str):
            raise TypeError("Expecting string, got " + str(type(action)))
        with self.__get_connection() as c:
            self.__send(c, JukeboxCommand(action, args))
            return receive(c)
