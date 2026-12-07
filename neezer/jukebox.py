# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2019-2022 Alban 'spl0k' Féron
#
# Distributed under terms of the GNU AGPLv3 license.

import logging
import shlex
import time

from datetime import datetime, timedelta
from random import shuffle
from subprocess import Popen, DEVNULL  # nosec B404 - the admin's own jukebox command, no shell
from threading import Thread, Event, RLock

from .db import Track

logger = logging.getLogger(__name__)


class Jukebox:
    def __init__(self, cmd):
        self.__cmd = shlex.split(cmd)
        self.__playlist = []
        self.__index = 0
        self.__offset = 0
        self.__start = None

        self.__thread = None
        self.__lock = RLock()
        self.__skip = Event()
        self.__stop = Event()

    playing = property(
        lambda self: self.__thread is not None and self.__thread.is_alive()
    )
    index = property(lambda self: self.__index)
    gain = property(lambda self: 1.0)
    playlist = property(lambda self: list(self.__playlist))

    @property
    def position(self):
        if self.__start is None:
            return 0
        return int((datetime.utcnow() - self.__start).total_seconds())

    def set(self, *tracks):
        self.clear()
        self.add(*tracks)

    def start(self):
        if self.playing or not self.__playlist:
            return

        self.__skip.clear()
        self.__stop.clear()
        self.__offset = 0
        self.__thread = Thread(target=self.__play_thread)
        self.__thread.start()

    def stop(self):
        if not self.playing:
            return

        self.__stop.set()

    def skip(self, index, offset):
        if index < 0 or index >= len(self.__playlist):
            raise IndexError()
        if offset < 0:
            raise ValueError()

        with self.__lock:
            self.__index = index
            self.__offset = offset
            self.__start = datetime.utcnow() - timedelta(seconds=offset)
        self.__skip.set()
        self.start()

    def add(self, *tracks):
        with self.__lock:
            for t in tracks:
                try:
                    self.__playlist.append(Track[t].path)
                except Track.DoesNotExist:
                    pass

    def clear(self):
        with self.__lock:
            self.__playlist.clear()
            self.__index = 0
            self.__offset = 0

    def remove(self, index):
        try:
            with self.__lock:
                self.__playlist.pop(index)
                if index < self.__index:
                    self.__index -= 1
        except IndexError:
            pass

    def shuffle(self):
        with self.__lock:
            shuffle(self.__playlist)

    def setgain(self, gain):
        pass

    def terminate(self):
        self.__stop.set()
        if self.__thread is not None:
            self.__thread.join()

    def __play_thread(self):
        proc = None
        try:
            while not self.__stop.is_set():
                if self.__skip.is_set():
                    if proc is not None:
                        proc.terminate()
                        proc.wait()
                    proc = None
                    self.__skip.clear()

                if proc is not None and proc.poll() is not None:
                    with self.__lock:
                        self.__start = None
                        self.__index += 1
                    proc = None

                if proc is None:
                    with self.__lock:
                        # Also the queue cleared or shortened under the player.
                        if self.__index >= len(self.__playlist):
                            break
                        proc = self.__play_file()
                        if proc is None:
                            # The command could not start: that entry is over.
                            # Asking again every tick would log ten tracebacks
                            # a second for as long as nobody stops it.
                            self.__start = None
                            self.__index += 1
                            continue

                time.sleep(0.1)
        finally:
            if proc is not None:
                proc.terminate()
                proc.wait()
            self.__start = None

    def __play_file(self):
        path = self.__playlist[self.__index]
        args = [
            a.replace("%path", path).replace("%offset", str(self.__offset))
            for a in self.__cmd
        ]

        self.__start = datetime.utcnow() - timedelta(seconds=self.__offset)
        self.__offset = 0

        logger.debug("Start playing with command %s", args)
        try:
            # The command is the server's own jukebox setting, split into an
            # argument list and run without a shell: nothing typed by a client
            # becomes a program, and %path is substituted into one element.
            return Popen(  # nosec B603 - the admin's command as an argv list, never a shell
                args, stdin=DEVNULL, stdout=DEVNULL, stderr=DEVNULL
            )
        except Exception:
            logger.exception("Failed to run play command")
            return None
