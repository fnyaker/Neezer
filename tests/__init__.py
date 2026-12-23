# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2017-2019 Alban 'spl0k' Féron
#               2017 Óscar García Amor
#
# Distributed under terms of the GNU AGPLv3 license.

import os


def _use_fast_password_hashing():
    """Hash passwords with deliberately cheap argon2 parameters, in tests only.

    The suite hashes constantly — every user fixture, every authenticated
    request. A full run does 512 hashes and 1050 verifies, which at argon2's
    production parameters is ~92 s: half the entire wall clock. Worse, it is the
    part that refuses to parallelise, because argon2id is memory-hard and its
    default ``parallelism=4`` means a single hash already saturates the machine.
    Cheap parameters take it from ~60 ms per hash to ~0.03 ms.

    This is TEST-ONLY and deliberately lives here rather than in the
    application: nothing under ``neezer/`` reads it, production keeps
    argon2's real defaults, and ``tests.managers.test_manager_user`` pins those
    defaults so this can never quietly become the shipped configuration.
    """
    from argon2 import PasswordHasher

    from neezer.managers import user as _user

    _user._hasher = PasswordHasher(time_cost=1, memory_cost=8, parallelism=1)


_use_fast_password_hashing()


def _share_compiled_url_builders():
    """Compile each distinct werkzeug URL builder once per process, in tests only.

    Every test builds its own Flask app, and binding a rule to a map makes
    werkzeug generate and ``compile()`` two Python functions for it — the URL
    builders behind ``url_for``. With the Subsonic API and the SPA's /api both
    mounted that is 532 compilations, ~75 ms and 95% of ``create_application``,
    paid again by each of ~700 tests: ~25 s of CPU, over half of the whole
    suite's, spent regenerating byte-identical code.

    The generated function depends on the rule's SHAPE only (its trace, its
    default names, ``append_unknown`` and, for its name, the rule string);
    everything else it touches — the converters, the query encoding, the map's
    settings — it reads through its ``self`` argument at call time. Identical
    shapes can therefore share one compiled function, bound to each rule exactly
    as werkzeug binds its own. A rule with a default folded into its path as a
    constant (the one case whose code depends on a converter's output) is
    compiled the normal way.

    TEST-only, like the argon2 swap above: production builds its app once.
    ``tests.test_harness`` checks every builder of a fully mounted app against
    a fresh werkzeug compilation, so a werkzeug upgrade that changes what the
    code depends on fails loudly instead of building wrong URLs.
    """
    try:
        from werkzeug.routing.rules import Rule
    except ImportError:  # pragma: no cover - a werkzeug that moved it: run slow
        return
    original = getattr(Rule, "_compile_builder", None)
    if original is None or getattr(original, "_shared", False):
        return  # pragma: no cover - renamed upstream, or already installed

    compiled = {}

    def _compile_builder(self, append_unknown=True):
        defaults = self.defaults or {}
        trace = tuple(self._trace)
        if any(dynamic and data in defaults for dynamic, data in trace):
            return original(self, append_unknown)
        key = (self.rule, bool(append_unknown), trace, tuple(map(str, defaults)))
        func = compiled.get(key)
        if func is None:
            func = compiled[key] = original(self, append_unknown)
        return func

    _compile_builder._shared = True
    _compile_builder._original = original
    Rule._compile_builder = _compile_builder


_share_compiled_url_builders()


def _share_parsed_url_rules():
    """Parse each distinct URL rule once per process, in tests only.

    The other half of mounting ~480 rules: werkzeug runs a regex over every rule
    string to cut it into the parts its matcher sorts. The parts depend on the
    rule string and on the converter CLASSES of the map; the converters
    themselves hold their map, so each rule still gets its own instances, made
    in the same order with the same arguments. Measured on ``WebUITestCase``
    (209 tests): ``add_url_rule`` was 30 ms of the 91 ms of CPU of a test.

    Checked by ``tests.test_harness`` against a fresh werkzeug parse.
    """
    try:
        from werkzeug.routing.rules import Rule
    except ImportError:  # pragma: no cover - a werkzeug that moved it: run slow
        return
    original = getattr(Rule, "_parse_rule", None)
    if original is None or getattr(original, "_shared", False):
        return  # pragma: no cover - renamed upstream, or already installed

    parsed = {}

    def _parse_rule(self, rule):
        key = (rule, tuple(self.map.converters.items()))
        known = parsed.get(key)
        if known is None:
            asked = []
            get_converter = self.get_converter

            def recording(name, converter, args, kwargs):
                asked.append((name, converter, args, kwargs))
                return get_converter(name, converter, args, kwargs)

            before = len(self._trace)
            self.get_converter = recording
            try:
                parts = list(original(self, rule))
            finally:
                del self.get_converter
            parsed[key] = (parts, self._trace[before:], asked)
            return parts
        parts, trace, asked = known
        self._trace.extend(trace)
        for name, converter, args, kwargs in asked:
            self._converters[name] = self.get_converter(name, converter, args, kwargs)
            self.arguments.add(name)
        return parts

    _parse_rule._shared = True
    _parse_rule._original = original
    Rule._parse_rule = _parse_rule


_share_parsed_url_rules()


def _list_entry_points_once():
    """Read the installed distributions' entry points once per process, in tests only.

    ``create_application`` asks for two groups, and each question re-reads the
    metadata of every installed distribution: 15 ms of CPU an app, 209 times in
    ``WebUITestCase`` alone. Nothing is installed while the suite runs. A test
    that patches ``metadata.entry_points`` replaces this as it replaced the
    real one.
    """
    from functools import lru_cache
    from importlib import metadata

    if not hasattr(metadata.entry_points, "cache_info"):
        metadata.entry_points = lru_cache(maxsize=None)(metadata.entry_points)


_list_entry_points_once()


def _calm_machine():
    """Tell the application the machine is idle, in tests only.

    A background job waits while the load per core is above 0.6
    (``workload.Throttle``), and the load it reads is the suite's own: with one
    worker per core it is always above. The transcription and backfill tests
    then slept two seconds at a time until the average came down. Measured on
    2026-12-22, load 12 on 4 cores: 506 s in, two workers of three had used 75 s
    and 9 s of CPU, both asleep in ``Throttle.wait``.

    The number is pinned at its source, so the gate itself still runs; a test
    about a busy machine patches ``os.getloadavg`` over this one.
    """
    os.getloadavg = lambda: (0.0, 0.0, 0.0)


_calm_machine()


class LeftTheMachine(BaseException):
    """Not an ``Exception``: the code under test catches those as « no network »."""


_cut_off = []


def no_network(test):
    """For a test that walks through code that asks the outside: from here on it
    meets what a server without Internet meets, at once."""
    _cut_off.append(test)
    test.addCleanup(_cut_off.remove, test)


def _stay_on_this_machine():
    """A request to the outside ends the test that made it.

    27 tests asked MusicBrainz, LRCLIB or Deezer for real. Nobody saw it while a
    refusal came at once; the day MusicBrainz answered « wait » (2026-12-23),
    each slept its 30 s and one worker stood still for a quarter of an hour.
    A thread meets a dead network instead: ending it would break whoever
    shares it.
    """
    import threading
    from urllib.parse import urlsplit

    from requests import ConnectionError
    from requests.adapters import HTTPAdapter

    send = HTTPAdapter.send

    def guarded(self, request, *args, **kwargs):
        host = urlsplit(request.url).hostname or ""
        # `.test` names nobody (RFC 2606): a test resolves it to its own server.
        if host in ("localhost", "::1") or host.startswith("127.") or host.endswith(".test"):
            return send(self, request, *args, **kwargs)
        if _cut_off or threading.current_thread() is not threading.main_thread():
            raise ConnectionError(f"no network in tests ({host})", request=request)
        raise LeftTheMachine(f"a test asked {host}: give it a fake, or call no_network(self)")

    HTTPAdapter.send = guarded


_stay_on_this_machine()


def _forget_who_is_away():
    """Each test starts with every host reachable.

    The circuit breaker is the process's: a test cut off the network, or a
    thread it left behind, told the next one « Deezer is away », and the
    Explorer then answered from another source (2026-12-23, twice in CI, by the
    luck of how the classes were split).
    """
    import unittest

    from deezerpy._circuit import breaker

    run = unittest.TestCase.run

    def fresh(self, result=None):
        breaker.reset()
        return run(self, result)

    unittest.TestCase.run = fresh


_forget_who_is_away()


def load_tests(loader, tests, pattern):
    this_dir = os.path.dirname(__file__)
    tests.addTests(loader.discover(start_dir=this_dir, pattern="test*.py"))
    tests.addTests(loader.discover(start_dir=this_dir, pattern="issue*.py"))
    return tests
