# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2013-2023 Alban 'spl0k' Féron
#               2018-2019 Carey 'pR0Ps' Metcalfe
#                    2017 Óscar García Amor
#
# Distributed under terms of the GNU AGPLv3 license.

import logging
import mimetypes

from datetime import timedelta
from flask import Flask, request
from logging.handlers import TimedRotatingFileHandler
from os import makedirs, path

from .config import IniConfig, app_config_from
from .cache import Cache
from .db import init_database, open_connection, close_connection
from . import archiveroot, logsafe
from .utils import get_secret_key

logger = logging.getLogger(__package__)
logsafe.install()


def setup_deezer(app):
    """(Re)build the Deezer proxy, its prefetcher and the auto-sync thread.

    Called at startup and again whenever an admin saves a new ARL, so a fresh
    credential takes effect without restarting the container — including the
    case where the proxy was off at boot (no ARL configured at all) and the
    admin has just supplied one.
    """
    from .deezer import get_provider

    app.deezer = get_provider(app.config)
    app.deezer_prefetch = None
    if app.deezer is not None and app.config["DEEZER"].get("preload"):
        from .deezer.prefetch import DeezerPrefetcher

        count = int(app.config["DEEZER"].get("preload_count") or 2)
        # Parallel workers for explicit "download this now" requests (whole
        # album/playlist pre-archiving). Higher than the play-ahead preloader so
        # a batch download of a playlist finishes in a fraction of the time.
        dl_count = int(app.config["DEEZER"].get("download_workers") or 4)
        app.deezer_prefetch = DeezerPrefetcher(
            app.deezer,
            workers=min(max(1, count), 4),
            dl_workers=min(max(1, dl_count), 8),
            app=app,
        )

    # The library jobs a restart cut work on the files on disk, not on Deezer:
    # they are resumed whether or not a server account is configured. Inside
    # the Deezer branch below, a server with no ARL (uploads, the YouTube
    # fallback, members' own accounts) never resumed its analysis, never ran
    # the nightly one and left an interrupted neighbours rebuild where it was.
    #
    # A library-wide analysis runs for hours on a thread inside this process
    # and does not get to choose when the container restarts. It checkpoints,
    # so resuming is cheap — this is what makes it automatic, rather than
    # leaving two thirds of a library silently unmeasured until somebody
    # thinks to press the button again.
    if not app.testing and not getattr(app, "_jobs_resumed", False):
        app._jobs_resumed = True
        from .webui import analysis as _wa
        from .webui import genre as _wg

        _wa.resume_if_interrupted(app)
        _wa.schedule_loop(app)
        _wg.resume_if_interrupted(app)
        _wg.relabel_if_stale(app)

        from .deezer import prototypes

        prototypes.warm_at_boot()

        from . import similar

        similar.resume_if_interrupted(app)

        from .webui import favimport as _fi

        _fi.resume_later(app)

    # The nightly thread and the archive's own repairs look after files on disk:
    # they run with or without Deezer, once there is an archive folder. The
    # thread reads app.deezer on every run, so it survives a swap; it just must
    # not be started twice.
    has_archive = app.deezer is not None or bool(app.config["DEEZER"].get("archive_dir"))
    if has_archive and not app.testing:
        if not getattr(app, "_deezer_scheduler", None):
            from .deezer.scheduler import maybe_start

            app._deezer_scheduler = maybe_start(app)

        if not getattr(app, "_archive_jobs_resumed", False):
            app._archive_jobs_resumed = True
            from .deezer import diskmigrate as _dm

            _dm.resume_if_interrupted(app)

            # Covers fetched before the store existed live only in the cache:
            # the first boot after the upgrade copies them next to the sounds,
            # and a run cut by a restart picks itself back up.
            from .deezer import coverstore as _cs

            _cs.autostart(app)

            # Two episodes an older version archived on one file.
            from .deezer import episodefiles as _ef

            _ef.start_healing(app)

            # The size of the archive, for « Stockage serveur ».
            from . import storagemeter

            storagemeter.measure_at_boot(app)

        # What the files say of the credits needs nobody; Deezer's titles wait
        # for a Deezer (trackcredits.WAIT_KEY), so it is offered again when an
        # admin gives the server its first ARL.
        served = app.deezer is not None
        if getattr(app, "_credits_offered", None) not in (True, served):
            app._credits_offered = served
            from . import trackcredits

            trackcredits.start_if_needed(app)
    return app.deezer


def create_application(config=None):
    global app

    # Flask!
    app = Flask(__name__)
    app.config.from_object("neezer.config.DefaultConfig")

    if not config:  # pragma: nocover
        config = IniConfig.from_common_locations()
    # Allowlist, not from_object(): that copies every uppercase attribute, so a
    # stray (or malicious) section in a config file could overwrite a Flask
    # setting — SECRET_KEY included.
    app.config.update(app_config_from(config))

    # Set loglevel
    logfile = app.config["WEBAPP"]["log_file"]
    if logfile:  # pragma: nocover
        if app.config["WEBAPP"]["log_rotate"]:
            handler = TimedRotatingFileHandler(logfile, when="midnight")
        else:
            handler = logging.FileHandler(logfile)
        handler.setFormatter(
            logging.Formatter("%(asctime)s [%(levelname)s] %(message)s")
        )
        logger.addHandler(handler)
    loglevel = app.config["WEBAPP"]["log_level"]
    if loglevel:
        logger.setLevel(getattr(logging, loglevel.upper(), logging.NOTSET))

    # Initialize database
    init_database(app.config["BASE"]["database_uri"])
    if not app.testing:

        def open_conn():  # Just to discard the return value
            open_connection()

        app.before_request(open_conn)
        app.teardown_request(lambda exc: close_connection())

    # Insert unknown mimetypes
    for k, v in app.config["MIMETYPES"].items():
        extension = "." + k.lower()
        if extension not in mimetypes.types_map:
            mimetypes.add_type(v, extension, False)

    # The archive folder is the server's, with or without a Deezer account.
    # Under test only what the test configured counts.
    archiveroot.settle(app.config, guess=not app.testing, create=True)
    config.DEEZER = app.config["DEEZER"]

    # Initialize Cache objects
    # Max size is MB in the config file but Cache expects bytes
    cache_dir = app.config["WEBAPP"]["cache_dir"]
    max_size_cache = app.config["WEBAPP"]["cache_size"] * 1024**2
    max_size_transcodes = app.config["WEBAPP"]["transcode_cache_size"] * 1024**2
    app.cache = Cache(path.join(cache_dir, "cache"), max_size_cache)
    app.transcode_cache = Cache(path.join(cache_dir, "transcodes"), max_size_transcodes)

    # Initialize the optional Deezer proxy (lazy login on first use)
    setup_deezer(app)

    # The providers registry (multi-provider plan). app.deezer stays what it
    # is; the built-in adapters join the registry with lot B. Third parties
    # arrive through the neezer.providers entry points.
    from .providers import Registry

    app.providers = Registry()
    if not app.testing:
        # Under test only the fake is registered (the tests of the lots that
        # ask "who is enabled" must not depend on whether yt-dlp is installed);
        # the built-ins are registered there by the tests that exercise them.
        from .providers.builtin import register_builtin

        register_builtin(app.providers, lambda: app.deezer)
    if app.testing:
        from .providers.fake import FakeProvider

        app.providers.register(FakeProvider())
    app.providers.load_entry_points()

    # Who may use which provider (plan multi-provider §15): the first run
    # writes down what everybody had, before the first request pays for it.
    from . import access

    with app.app_context():
        try:
            access.snapshot()
        except Exception:  # pragma: no cover - never stops the server starting
            logger.exception("could not read the provider grants")

    # MusicBrainz enrichment: the options for the worker (it has no app
    # context), and a catch-up run an interrupted restart left unfinished.
    from .enrich import backfill as _enrich_backfill
    from .enrich import queue as _enrich_queue

    _enrich_queue.configure(app.config.get("ENRICH"))
    if not app.testing:
        _enrich_backfill.resume_if_interrupted(app)

    # The releases of favourite artists and their close artists, every few
    # hours, from whichever provider can answer (never under test).
    from . import releases as _releases

    _releases.start(app)

    # Finds, in the background, music for genres the library lacks (never under test).
    from .deezer import explorer as _explorer

    _explorer.start(app)

    from . import onboarding as _onboarding

    _onboarding.start(app)

    from . import transcribe as _transcribe

    _transcribe.start(app)

    # What each person's own accounts bring into their library, once a day.
    from . import libraryimport as _libraryimport

    _libraryimport.start_watcher(app)

    # Test for the cache directory
    cache_path = app.config["WEBAPP"]["cache_dir"]
    if not path.exists(cache_path):
        makedirs(cache_path)  # pragma: nocover

    # Read or create secret key
    app.secret_key = get_secret_key("cookies_secret")
    # The invitation HMAC is a server secret too: read it at boot so a
    # SECRETS_ENV_ONLY deployment missing it fails loudly here, not with a 500
    # on the first invitation.
    get_secret_key("invite_secret")

    # Harden the web UI session cookie (the Subsonic API uses its own per-request
    # auth, so this only affects the /api + /app session). SameSite=Lax blocks the
    # cookie on cross-site POSTs, mitigating CSRF on the mutating /api endpoints.
    #
    # These MUST be plain assignments: Flask's own default_config already defines
    # every SESSION_COOKIE_* key, so `setdefault` silently did nothing and neither
    # SameSite nor Secure ever reached the wire (session_cookie_secure = yes was a
    # placebo). Verified by tests/test_security.py against the real Set-Cookie.
    app.config["SESSION_COOKIE_HTTPONLY"] = True
    app.config["SESSION_COOKIE_SAMESITE"] = "Lax"
    # Set the Secure flag when served behind TLS (recommended for internet
    # exposure). Off by default so plain-HTTP LAN setups keep working; enable
    # via [webapp] session_cookie_secure = yes.
    app.config["SESSION_COOKIE_SECURE"] = bool(
        app.config["WEBAPP"].get("session_cookie_secure", False)
    )
    # Signed cookies can't be revoked server-side, so a stolen one stays valid
    # for its whole lifetime. Flask's default is 31 days; cut it to a week (and
    # see User.session_epoch in db.py, which does make sessions revocable on a
    # password change or a role downgrade).
    try:
        session_days = int(app.config["WEBAPP"].get("session_lifetime_days") or 7)
    except (TypeError, ValueError):
        session_days = 7
    app.config["PERMANENT_SESSION_LIFETIME"] = timedelta(
        days=max(1, min(session_days, 31))
    )

    # Bound request body size (the /api/upload endpoint accepts audio files from
    # any logged-in user — unbounded, one request could fill the disk). Flask
    # rejects oversized bodies with 413.
    try:
        upload_max = int(app.config["WEBAPP"].get("upload_max_size") or 0)
    except (TypeError, ValueError):
        upload_max = 0
    if upload_max > 0:
        app.config["MAX_CONTENT_LENGTH"] = upload_max * 1024**2

    # Baseline security response headers for the admin UI and the bundled SPA.
    # CSP: scripts are served from this origin (admin assets are local, the
    # Svelte build emits external bundles) and Svelte injects scoped <style>
    # blocks (style 'unsafe-inline').
    #
    # img-src/connect-src are pinned to the hosts actually used rather than a
    # blanket `https:`: a wildcard turns any injection (or the JSONP gadget on
    # /rest) into an exfiltration channel to the whole HTTPS internet. Audio is
    # always same-origin (/api/stream proxies + transcodes everything), and the
    # only remote images are Deezer's art CDN plus api.deezer.com's redirecting
    # /image endpoints — everything else already goes through /api/cover.
    #
    # img-src carries `blob:` because the web app keeps every cover it has
    # played or downloaded on the device and paints it from an object URL (the
    # offline cover cache, the lock-screen art). Without it the browser refused
    # every one of those pictures before loading it, and the app, seeing an
    # image that "would not decode", deleted the blob and fetched it again —
    # on every single play. It opens nothing: a blob: URL can only be
    # minted by script already running on this origin, from bytes it already
    # holds, so it cannot carry anything off the page.
    csp = (
        "default-src 'self'; "
        # 'wasm-unsafe-eval' is the NARROW directive, added for exactly this
        # case: it permits WebAssembly compilation and nothing else. It does
        # NOT re-enable eval(), new Function() or inline script — that is
        # 'unsafe-eval', which stays refused. Without it the genre studio's
        # training kernel cannot be instantiated at all.
        "script-src 'self' 'wasm-unsafe-eval'; "
        "style-src 'self' 'unsafe-inline'; "
        "img-src 'self' data: blob: https://*.dzcdn.net https://api.deezer.com; "
        "media-src 'self' blob:; "
        "connect-src 'self'; "
        "font-src 'self' data:; "
        "object-src 'none'; "
        "frame-ancestors 'self'; "
        "base-uri 'self'; "
        "form-action 'self'"
    )

    # Library maintenance gives way to anybody listening (workload.Throttle). A
    # stream is the one request whose smoothness the whole box owes the person;
    # a prefetch (bg=1 / X-NS-Background) is nobody listening yet.
    @app.before_request
    def note_listening():
        path = request.path
        if path.startswith(("/api/stream/", "/rest/stream", "/rest/download")) and not (
            request.headers.get("X-NS-Background") == "1" or request.args.get("bg") == "1"
        ):
            from .deezer import workload

            workload.touch_listening()

    @app.after_request
    def set_security_headers(response):
        response.headers.setdefault("X-Content-Type-Options", "nosniff")
        response.headers.setdefault("X-Frame-Options", "SAMEORIGIN")
        response.headers.setdefault("Referrer-Policy", "same-origin")
        response.headers.setdefault("Content-Security-Policy", csp)
        response.headers.setdefault(
            "Permissions-Policy", "geolocation=(), camera=(), microphone=()"
        )
        # Only over a real TLS connection: sending HSTS on plain HTTP is a no-op
        # per spec, but pinning a LAN host to https:// would lock users out.
        if request.is_secure:
            response.headers.setdefault(
                "Strict-Transport-Security", "max-age=31536000; includeSubDomains"
            )
        return response

    # gzip the JSON API responses (playlists/favorites track lists are large and
    # highly repetitive — this cuts the bytes on the wire ~5-10x, so big lists
    # load much faster). Streamed audio/cover responses (direct_passthrough) and
    # small/already-encoded ones are left untouched.
    #
    # And give every JSON GET a VALIDATOR first. The web app paints a list from
    # its offline copy and then asks the server again, on every visit — and the
    # answer is usually identical: 200 KB of gzip (2 MB of JSON, 30 ms of
    # compression) for a 4000-track favourites page, measured, to say nothing
    # changed. With a weak ETag and `private, no-cache` the browser revalidates
    # on its own and an unchanged list comes back as an empty 304: no gzip, no
    # transfer. Weak, because the tag names the content whatever its encoding;
    # private, because these answers are one account's.
    import gzip as _gzip
    import hashlib as _hashlib

    def _validate(response):
        if (
            request.method != "GET"
            or response.status_code != 200
            or response.headers.get("ETag")
            or (response.content_type or "").split(";", 1)[0].strip() != "application/json"
        ):
            return response
        body = response.get_data()
        response.set_etag(_hashlib.blake2b(body, digest_size=16).hexdigest(), weak=True)
        response.headers.setdefault("Cache-Control", "private, no-cache")
        return response.make_conditional(request)

    @app.after_request
    def compress_response(response):
        try:
            if response.direct_passthrough:
                return response
            response = _validate(response)
            if (
                response.status_code < 200
                or response.status_code >= 300
                or response.headers.get("Content-Encoding")
            ):
                return response
            accept = request.headers.get("Accept-Encoding", "")
            if "gzip" not in accept.lower():
                return response
            ctype = (response.content_type or "").split(";", 1)[0].strip()
            if not (ctype == "application/json" or ctype.startswith("text/")):
                return response
            data = response.get_data()
            if len(data) < 1024:  # not worth the CPU / header overhead
                return response
            packed = _gzip.compress(data, compresslevel=6)
            response.set_data(packed)
            response.headers["Content-Encoding"] = "gzip"
            response.headers["Content-Length"] = str(len(packed))
            response.headers.add("Vary", "Accept-Encoding")
        except Exception:  # compression must never break a response
            logger.debug("response compression skipped", exc_info=True)
        return response

    # Honour X-Forwarded-* from a trusted reverse proxy so request.remote_addr
    # (rate limiting, logs) and request.is_secure (Secure cookie) reflect the
    # real client. Opt-in only: enabling this when the app is reachable directly
    # would let clients spoof those headers. proxy_fix_hops = number of proxies.
    try:
        hops = int(app.config["WEBAPP"].get("proxy_fix_hops") or 0)
    except (TypeError, ValueError):
        hops = 0
    if hops > 0:
        from werkzeug.middleware.proxy_fix import ProxyFix

        # Only trust X-Forwarded-For (client IP) and -Proto (http/https). NOT
        # -Host / -Prefix: rewriting those breaks URL generation if any upstream
        # sends them, and they're not needed for rate limiting or the cookie.
        app.wsgi_app = ProxyFix(app.wsgi_app, x_for=hops, x_proto=hops)

    # Import app sections
    if app.config["WEBAPP"]["mount_webui"]:
        from .frontend import frontend

        app.register_blueprint(frontend)
    if app.config["WEBAPP"]["mount_api"]:
        from .api import api

        app.register_blueprint(api, url_prefix="/rest")

    if app.config["WEBAPP"]["mount_webui"]:
        # Custom Deezer-native JSON API for the bundled discovery web UI.
        from .webui import webapi

        app.register_blueprint(webapi, url_prefix="/api")

        # The Explorer's own blueprint: the parent styles of one person's taste
        # and the per-style Deezer discovery. Separate because
        # webui/__init__.py is not this lot's to edit; registered under the same
        # /api prefix so the SPA sees one API.
        from .webui.explorer import explorer_api

        app.register_blueprint(explorer_api, url_prefix="/api")

        # Playlist folders (a private per-person organisation of playlists):
        # its own blueprint, like the Explorer, with its own same-origin guard.
        from .webui.playlist_folders import playlist_folders_api

        app.register_blueprint(playlist_folders_api, url_prefix="/api")

        from .webui.admin_users import admin_users_api

        app.register_blueprint(admin_users_api, url_prefix="/api")

        from .webui.invites import invites_api

        app.register_blueprint(invites_api, url_prefix="/api")

        # The LAN nodes' trust chain: enrolment, roster, devices, friends and
        # the two admin settings (docs/agents/lan-nodes.md, LN1).
        from .webui.lan import lan_api

        app.register_blueprint(lan_api, url_prefix="/api")

        # The chapters an archived episode carries in its own file: its own
        # blueprint, read-only, registered under the same /api prefix.
        from .webui.podcast_chapters import chapters_api

        app.register_blueprint(chapters_api, url_prefix="/api")

        from .webui.onboarding import onboarding_api

        app.register_blueprint(onboarding_api, url_prefix="/api")

        from .webui.onboarding_account import onboarding_account_api

        app.register_blueprint(onboarding_account_api, url_prefix="/api")

        from .webui.transcribe import transcribe_api

        app.register_blueprint(transcribe_api, url_prefix="/api")

        from .webui.transcribe_worker import transcribe_worker_api

        app.register_blueprint(transcribe_worker_api, url_prefix="/api")

        # Remote-control narrowing must cover EVERY /api route, including the
        # ones served by a blueprint other than webapi. The hook lives on the
        # application, not on webapi, so a new blueprint cannot escape it.
        from .webui import remote as _remote

        app.before_request(_remote.enforce_remote_scope)

        if app.config["WEBAPP"].get("mount_spa", True):
            # Bundled Svelte discovery app, served at /app (hash-routed).
            from .webui.spa import spa

            app.register_blueprint(spa)

    # Archives that predate the chapter feature carry no scan row: one query at
    # boot, then a one-shot resumable walk (nothing under test: it returns the
    # job unstarted, so a test drives it itself).
    from .deezer import chapters as _chapters

    _chapters.start_backfill(app)

    if not app.testing:
        close_connection()

    return app
