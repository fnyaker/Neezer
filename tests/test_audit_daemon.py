# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Daemon IPC: one command that raises used to end the only thread that
accepts connections. Every later call from the web then waited for ever in the
handshake (no timeout), and SIGTERM hung the same way."""

import os
import shutil
import sys
import tempfile
import threading
import unittest

from neezer.daemon.client import DaemonClient, DaemonCommand
from neezer.daemon.exceptions import DaemonUnavailableError
from neezer.daemon.server import Daemon
from neezer.db import init_database, release_database

from .testbase import TestConfig


class Boom(DaemonCommand):
    def apply(self, connection, daemon):
        raise IndexError("out of range")


class _FakeJukebox:
    playing = False
    index = 0
    gain = 1.0
    position = 0
    playlist = ()

    def skip(self, index, offset):
        raise IndexError()

    def terminate(self):
        pass


def _bounded(testcase, func, *args, timeout=5.0):
    """Run ``func`` on a thread: a hang is a failure, not a stuck suite."""
    box = {}

    def run():
        try:
            box["value"] = func(*args)
        except BaseException as exc:  # noqa: BLE001 - handed back to the test
            box["error"] = exc

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    thread.join(timeout)
    testcase.assertFalse(thread.is_alive(), f"{func.__name__} did not answer")
    if "error" in box:
        raise box["error"]
    return box.get("value")


@unittest.skipIf(sys.platform == "win32", "unix socket")
class DaemonSurvivesTestCase(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.config = TestConfig(False, False)
        self.config.BASE["database_uri"] = "sqlite:///" + os.path.join(self.dir, "d.db")
        self.config.DAEMON["socket"] = os.path.join(self.dir, "sock")
        self.config.DAEMON["run_watcher"] = False
        self.config.DAEMON["jukebox_command"] = ""
        init_database(self.config.BASE["database_uri"])
        self.daemon = Daemon(self.config)
        self.thread = threading.Thread(target=self.daemon.run, daemon=True)
        self.thread.start()
        self.address = self.config.DAEMON["socket"]
        for _ in range(200):
            if os.path.exists(self.address):
                break
            threading.Event().wait(0.01)
        init_database(self.config.BASE["database_uri"])
        self.client = DaemonClient(self.address)

    def tearDown(self):
        try:
            if self.thread.is_alive():
                _bounded(self, self.daemon.terminate)
                self.thread.join(5)
        finally:
            release_database()
            shutil.rmtree(self.dir, ignore_errors=True)

    def _send(self, command):
        from multiprocessing.connection import Client
        from neezer.utils import get_secret_key

        with Client(self.address, authkey=get_secret_key("daemon_key")) as c:
            c.send(command)

    def test_a_command_that_raises_does_not_deafen_the_daemon(self):
        _bounded(self, self._send, Boom())
        self.assertIsNone(_bounded(self, self.client.get_scanning_progress))
        _bounded(self, self._send, Boom())
        self.assertIsNone(_bounded(self, self.client.get_scanning_progress))

    def test_an_unknown_object_and_a_client_that_leaves_are_survived(self):
        from multiprocessing.connection import Client
        from neezer.utils import get_secret_key

        _bounded(self, self._send, "not a command")
        # Authenticates, then goes away without a word: recv() raises EOFError.
        Client(self.address, authkey=get_secret_key("daemon_key")).close()
        self.assertIsNone(_bounded(self, self.client.get_scanning_progress))

    def test_a_jukebox_skip_out_of_range_is_answered(self):
        self.daemon._Daemon__jukebox = _FakeJukebox()
        status = _bounded(self, self.client.jukebox_control, "skip", 999, 0)
        self.assertEqual(status.index, 0)
        self.assertIsNone(_bounded(self, self.client.get_scanning_progress))

    def test_a_dropped_answer_is_daemon_unavailable_not_eof(self):
        # A command whose handler dies before answering: the caller must get
        # the error the routes already catch.
        import neezer.daemon.client as clientmod

        real = clientmod.ScannerProgressCommand
        clientmod.ScannerProgressCommand = Boom
        try:
            with self.assertRaises(DaemonUnavailableError):
                _bounded(self, self.client.get_scanning_progress)
        finally:
            clientmod.ScannerProgressCommand = real

    def test_terminate_returns(self):
        _bounded(self, self._send, Boom())
        _bounded(self, self.daemon.terminate)
        self.thread.join(5)
        self.assertFalse(self.thread.is_alive())


class DaemonClientTimeoutTestCase(unittest.TestCase):
    @unittest.skipIf(sys.platform == "win32", "unix socket")
    def test_a_listener_that_never_answers_is_unavailable(self):
        """A socket that accepts (kernel backlog) and says nothing: the
        handshake used to wait for ever, parking the request thread."""
        import socket

        directory = tempfile.mkdtemp()
        init_database("sqlite:///" + os.path.join(directory, "d.db"))
        address = os.path.join(directory, "mute")
        server = socket.socket(socket.AF_UNIX)
        server.bind(address)
        server.listen(1)
        try:
            import neezer.daemon.client as clientmod

            old = clientmod.TIMEOUT
            clientmod.TIMEOUT = 0.5
            try:
                client = DaemonClient(address)
                with self.assertRaises(DaemonUnavailableError):
                    _bounded(self, client.get_scanning_progress, timeout=5.0)
            finally:
                clientmod.TIMEOUT = old
        finally:
            server.close()
            release_database()
            shutil.rmtree(directory, ignore_errors=True)


if __name__ == "__main__":
    unittest.main()
