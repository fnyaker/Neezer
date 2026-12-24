# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Serve the bundled Svelte discovery SPA at ``/app``.

The SPA is built (``npm run build`` in ``webapp/``) into ``neezer/webui/dist``
with Vite ``base: '/app/'``. Routing is hash-based, so any deep link still loads
``index.html`` and no server-side catchall is required; we only need to serve the
build directory and fall back to ``index.html`` for unknown paths.

If the build directory is absent (SPA not built), ``/app`` returns a short notice
instead of a 404 so the rest of the server keeps working.
"""

from __future__ import annotations

import glob
import html
import os.path
import re
import string
from urllib.parse import quote

from flask import Blueprint, abort, make_response, request, send_from_directory
from werkzeug.security import safe_join

DIST_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "dist")

spa = Blueprint("spa", __name__)

_NOT_BUILT = (
    "<!doctype html><meta charset=utf-8><title>Deezer web UI</title>"
    "<body style='font-family:sans-serif;max-width:40em;margin:4em auto;padding:0 1em'>"
    "<h1>Web UI not built</h1>"
    "<p>The Svelte discovery app hasn't been built yet. From the repo root run:</p>"
    "<pre>cd webapp &amp;&amp; npm install &amp;&amp; npm run build</pre>"
    "<p>or use the Docker image, which builds it automatically.</p>",
    503,
)


# Force the Content-Type by extension instead of trusting the host's mimetypes
# registry: a slim base image without /etc/mime.types can return an empty/wrong
# type, and a JS module served without a JavaScript MIME type is blocked by the
# browser under the global X-Content-Type-Options: nosniff header.
_MIME_BY_EXT = {
    ".js": "text/javascript",
    ".mjs": "text/javascript",
    ".css": "text/css",
    ".html": "text/html; charset=utf-8",
    ".json": "application/json",
    ".webmanifest": "application/manifest+json",
    ".map": "application/json",
    ".svg": "image/svg+xml",
    ".wasm": "application/wasm",
    ".woff": "font/woff",
    ".woff2": "font/woff2",
    ".ttf": "font/ttf",
    ".ico": "image/x-icon",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".webp": "image/webp",
    ".txt": "text/plain; charset=utf-8",
}


def _has_build() -> bool:
    return os.path.isfile(os.path.join(DIST_DIR, "index.html"))


# The build writes a brotli and a gzip copy next to every text or wasm file
# that compresses (vite.config.js#precompress). These responses are FILES — the
# app's on-the-fly gzip (web.py) never touches a passthrough response — so
# without this the main bundle went out as 460 kB where brotli makes it 132.
_ENCODINGS = (("br", ".br"), ("gzip", ".gz"))
_COMPRESSIBLE = {".js", ".mjs", ".css", ".html", ".wasm", ".svg", ".json", ".webmanifest", ".txt"}


def _send(path: str, mimetype: str | None):
    """``send_from_directory`` for a file of the build, as the smallest
    precompressed copy the client accepts."""
    served = path
    encoding = None
    if os.path.splitext(path)[1].lower() in _COMPRESSIBLE:
        accepted = request.accept_encodings
        for enc, ext in _ENCODINGS:
            if accepted[enc] <= 0:
                continue
            candidate = safe_join(DIST_DIR, path + ext)
            if candidate and os.path.isfile(candidate):
                served, encoding = path + ext, enc
                break
    response = send_from_directory(DIST_DIR, served, mimetype=mimetype)
    if encoding:
        response.headers["Content-Encoding"] = encoding
    if os.path.splitext(path)[1].lower() in _COMPRESSIBLE:
        response.vary.add("Accept-Encoding")
    return response


@spa.route("/app/")
@spa.route("/app/<path:path>")
def serve(path: str = ""):
    if not _has_build():
        return _NOT_BUILT
    if path:
        full = safe_join(DIST_DIR, path)
        if full and os.path.isfile(full):
            mimetype = _MIME_BY_EXT.get(os.path.splitext(path)[1].lower())
            response = _send(path, mimetype)
            # Vite asset filenames are content-hashed, so they're immutable.
            if path.startswith("assets/"):
                response.headers["Cache-Control"] = (
                    "public, max-age=31536000, immutable"
                )
            elif path == "version.json":
                # The update signal itself. A cached copy of it would pin the app
                # to whatever build it named — the one file that must always be
                # answered live, through every proxy in between.
                response.headers["Cache-Control"] = "no-store"
            return response
        # A missing *file* request (it has an extension, e.g. a stale asset
        # hash) must 404 — never fall through to index.html. Serving HTML for a
        # .js/.css gets blocked by the browser as a forbidden MIME type because
        # of the global X-Content-Type-Options: nosniff header.
        if os.path.splitext(path)[1]:
            abort(404)
    # Hash-routing fallback: any unknown route serves the SPA entry point.
    # Never cache it, so a redeploy's new asset references are picked up
    # immediately (a stale index.html points at assets that no longer exist).
    response = _send("index.html", "text/html; charset=utf-8")
    response.headers["Cache-Control"] = "no-cache"
    return response


# The listen party's link: short enough to read out or put in a QR code, and a
# real page rather than a bare redirect so messaging apps render a proper
# preview ("Listen party — Alice") instead of the SPA's generic title. The page
# itself only forwards into the app, with a meta refresh because the CSP (rightly)
# refuses inline script.
_PARTY_ID = re.compile(r"\A[A-Za-z0-9_-]{16,64}\Z")


def _into_app(route: str) -> str:
    """Where a short-link page forwards: the app's hash route, RELATIVE to the
    page, so a deployment under a path prefix lands in its own app rather than
    the domain's "/app/". Both spellings of a link are one level below their
    base: "/rc/x" → "../app/#…", "/app/rc/x" → "../#…"."""
    inside = request.path.startswith("/app/")
    return ("../#" if inside else "../app/#") + route


# Each short link also answers under the app's own path. Clients once built it
# relative to the page ("../rc/…"), and a page whose path was not exactly
# "/app/" handed out "/app/rc/<token>" — which the file route below took for a
# missing file (the token has a dot in it) and answered 404. Those links are
# out there, in chats and QR codes; they keep working.

# One page for all three short links: they differ by an accent colour, an
# og:type and a referrer policy. A ``string.Template`` inserts what it is
# given, so every value is escaped ONCE, here, at the page boundary: the page
# never depends on the regex that vetted a token, and a client-chosen owner
# name or playlist title can never inject markup.
_LINK_PAGE = string.Template(
    "<!doctype html><html lang=fr><head><meta charset=utf-8>"
    "<meta name=viewport content='width=device-width,initial-scale=1'>"
    "<title>$title</title>"
    "<meta property='og:title' content='$title'>"
    "<meta property='og:description' content='$desc'>"
    "$og_type"
    "<meta name=theme-color content='#0f0d13'>"
    "$referrer"
    "<meta http-equiv=refresh content='0;url=$target'>"
    "<style>body{margin:0;min-height:100vh;display:grid;place-items:center;"
    "background:#0f0d13;color:#f3f0f7;font:16px system-ui,sans-serif}"
    "a{color:$accent}</style></head>"
    "<body><a href='$target'>$title</a></body></html>"
)


def _short_link_page(title, desc, target, *, accent, og_type="", referrer=False):
    """A short link's preview: it forwards into the app, and renders well."""
    page = _LINK_PAGE.substitute(
        title=html.escape(title),
        desc=html.escape(desc),
        target=html.escape(target),
        accent=accent,
        og_type=og_type,
        referrer="<meta name=referrer content=no-referrer>" if referrer else "",
    )
    resp = make_response(page)
    resp.headers["Content-Type"] = "text/html; charset=utf-8"
    resp.headers["Cache-Control"] = "no-store"
    # The page names a person; keep it out of search engines.
    resp.headers["X-Robots-Tag"] = "noindex"
    if referrer:
        resp.headers["Referrer-Policy"] = "no-referrer"
    return resp


@spa.route("/party/<pid>")
@spa.route("/app/party/<pid>")
def party_link(pid: str):
    if not _PARTY_ID.fullmatch(pid):
        abort(404)
    from .party import _get

    party = _get(pid)
    host = party.owner_name if party else ""
    title = f"Listen party de {host}" if host else "Listen party"
    desc = (
        "Rejoins l'écoute : la même musique, au même instant, sur ton appareil."
        if party
        else "Cette listen party est terminée."
    )
    return _short_link_page(
        title,
        desc,
        _into_app(f"/party/{pid}"),
        accent="#a238ff",
        og_type="<meta property='og:type' content='music.radio_station'>",
    )


# A remote-control link, the same way: a short URL for the QR code and a page a
# messaging app can preview. Opening it claims nothing — the claim is the web
# app's own POST once it is loaded — so a preview bot fetching this page (they
# all do) cannot take the grant. The token rides in the FRAGMENT from here on,
# which no request carries.
@spa.route("/rc/<token>")
@spa.route("/app/rc/<token>")
def remote_link(token: str):
    from .remote import _parse_token, describe, live_link

    link_id = _parse_token(token)
    link = live_link(link_id) if link_id else None
    if link_id is None:
        abort(404)
    owner = describe(link)["owner"] if link else ""
    title = f"Piloter le lecteur de {owner}" if owner else "Contrôle à distance"
    desc = (
        "Ouvre le lien pour piloter la musique depuis ton appareil."
        if link
        else "Ce lien de contrôle n'est plus valide."
    )
    # The parser strips whitespace before matching: forward the vetted form,
    # never the raw path segment.
    return _short_link_page(
        title,
        desc,
        _into_app(f"/rc/{token.strip()}"),
        accent="#2bd4a4",
        referrer=True,
    )


# A public playlist link, the same way: a short URL and a page a messaging app
# can preview (the playlist's name and owner, or a calm "no longer valid" note —
# never a 500). No inline script: the CSP refuses it, so the page forwards with
# a meta refresh, and the token rides in the FRAGMENT from here on.
_SHARE_TOKEN = re.compile(r"\A[A-Za-z0-9_-]{16,24}\.[A-Za-z0-9_-]{24}\Z")


@spa.route("/pl/<token>")
@spa.route("/app/pl/<token>")
def playlist_share_link(token: str):
    if not _SHARE_TOKEN.fullmatch(token):
        abort(404)
    from .playlist_share import preview

    info = preview(token)
    if info:
        title, desc = info
    else:
        title = "Playlist partagée"
        desc = "Ce lien n'est plus valide."
    # The parser strips whitespace before matching: forward the vetted form,
    # never the raw path segment.
    return _short_link_page(
        title,
        desc,
        _into_app(f"/shared/playlist/{token.strip()}"),
        accent="#f5c518",
        og_type="<meta property='og:type' content='music.playlist'>",
        referrer=True,
    )


# A public track link IS the page (no redirect into the SPA): a messaging app's
# preview bot does not run JavaScript, and a phone on a slow link must not load
# the whole app for one song. The module renders the Open Graph/oEmbed tags, the
# player and the dead-link page; a malformed, forged, revoked and expired token
# all get the SAME calm answer.
@spa.route("/t/<token>")
@spa.route("/app/t/<token>")
def track_share_link(token: str):
    from .trackshare import track_page

    return track_page(token.strip())


# « Diffuser » (cast.py): the page IS the player, for any browser that has none
# of ours — a 2016 television included — so it is one small page of its own, not
# the app. /tv is the address a television can be typed: it shows a code, and
# the phone names the screen (RFC 8628's flow for a device with no keyboard).
_SCREEN_FONTS = {
    "title.woff2": "bricolage-grotesque-latin-*.woff2",
    "text.woff2": "instrument-sans-latin-*.woff2",
}
_SCREEN_PAGE = string.Template(
    "<!doctype html><html lang=fr><head><meta charset=utf-8>"
    "<meta name=viewport content='width=device-width,initial-scale=1,viewport-fit=cover'>"
    "<title>$title</title><meta name=robots content='noindex,nofollow'>"
    "<meta name=referrer content=no-referrer><meta name=theme-color content='#0c0c0b'>"
    "<meta property='og:title' content='$title'><meta property='og:site_name' content='Neezer'>"
    "<link rel=icon href='$root/app/icon.svg'>"
    "<link rel=stylesheet href='$root/app/screen/cast.css'></head>"
    "<body data-root='$root' data-view=title $api>"
    "<div id=ground></div><div id=scrim></div>"
    "<div id=stage><canvas id=viz aria-hidden=true></canvas><div id=art></div>"
    "<div id=side><div id=words><h1 id=title></h1><p id=artist></p></div>"
    "<div id=line><div id=track><div id=fill></div></div>"
    "<div id=times><span id=cur></span><span id=dur></span></div></div>"
    "<ol id=next></ol></div></div>"
    "<div id=note role=status><div id=mark></div><h2 id=note-title></h2><p id=note-text></p>"
    "<div id=code><div id=qr></div><div id=code-text></div></div></div>"
    "<button id=go type=button disabled>Activer le son</button>"
    "<div id=lost role=status>Reconnexion…</div>"
    "<audio id=audio preload=auto></audio>"
    "$scripts</body></html>"
)
_SCREEN_SCRIPT = string.Template("<script src='$root/app/screen/$name.js'></script>")


def _screen_page(title, scripts, token=None):
    root = html.escape(request.script_root.rstrip("/"))
    resp = make_response(
        _SCREEN_PAGE.substitute(
            title=html.escape(title),
            root=root,
            api=f"data-api='{root}/api/cast/{html.escape(token)}'" if token else "",
            scripts="".join(_SCREEN_SCRIPT.substitute(root=root, name=s) for s in scripts),
        )
    )
    resp.headers["Content-Type"] = "text/html; charset=utf-8"
    resp.headers["Cache-Control"] = "no-store"
    resp.headers["X-Robots-Tag"] = "noindex, nofollow"
    resp.headers["Referrer-Policy"] = "no-referrer"
    resp.headers["Content-Security-Policy"] = (
        "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
        "img-src 'self' data:; font-src 'self'; media-src 'self' data:; connect-src 'self'; "
        "object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
    )
    return resp


@spa.route("/cast/<token>")
def cast_page(token: str):
    if not _SHARE_TOKEN.fullmatch(token):
        abort(404)
    # The same page whatever the token is worth: its first word to the server
    # says whether it plays or is over.
    return _screen_page("Diffuser sur cet écran", ("formats", "cast"), token)


@spa.route("/tv")
def cast_pair_page():
    return _screen_page("Diffuser sur cet écran", ("qrcode", "formats", "cast"))


# What the QR code of /tv says. A server's host is unknown when the Android app is
# built, so its links cannot be verified ones (App Links): the page hands over
# instead, through an `intent:` link, which Chrome and Firefox follow from a tap
# only and answer with `browser_fallback_url` when the app is not there.
_SCREEN_CODE = re.compile(r"\A[A-Za-z0-9]{6}\Z")
_HANDOFF_PAGE = string.Template(
    "<!doctype html><html lang=fr><head><meta charset=utf-8>"
    "<meta name=viewport content='width=device-width,initial-scale=1'>"
    "<title>Diffuser sur la télé</title><meta name=robots content='noindex,nofollow'>"
    "<meta name=theme-color content='#0c0c0b'>"
    "<style>*{box-sizing:border-box}body{margin:0;min-height:100vh;min-height:100dvh;display:grid;"
    "place-items:center;padding:24px;background:#0c0c0b;color:#f4f2ee;font:16px system-ui,sans-serif}"
    "main{width:100%;max-width:340px;text-align:center}img{display:block;width:72px;height:72px;margin:0 auto 22px}"
    "h1{margin:0 0 30px;font-size:1.45rem;line-height:1.25;letter-spacing:-.01em}"
    "a{display:grid;place-items:center;min-height:52px;margin-top:12px;border-radius:26px;"
    "color:inherit;font-weight:700;text-decoration:none;border:1px solid #3a3936}"
    "a.on{background:#d4ff3a;border-color:#d4ff3a;color:#0c0c0b}a:active{opacity:.8}</style></head>"
    "<body><main><img src='$root/app/icon.svg' alt=''><h1>Diffuser sur la télé</h1>"
    "<a class=on href='$app'>Ouvrir dans l'application</a>"
    "<a href='$web'>Continuer dans le navigateur</a></main></body></html>"
)


@spa.route("/ecran/<code>")
def screen_code_link(code: str):
    if not _SCREEN_CODE.fullmatch(code):
        abort(404)
    code = code.upper()
    route = f"/?ecran={code}"
    if "Android" not in request.headers.get("User-Agent", ""):
        resp = _short_link_page(
            "Diffuser sur la télé", "Lance ta musique sur la télé.", _into_app(route), accent="#d4ff3a"
        )
        resp.vary.add("User-Agent")
        return resp
    root = request.script_root.rstrip("/")
    web = f"{root}/app/#{route}"
    fallback = quote(request.host_url.rstrip("/") + web, safe="")
    page = _HANDOFF_PAGE.substitute(
        root=html.escape(root),
        web=html.escape(web),
        app=html.escape(
            f"intent://ecran/{code}#Intent;scheme=neezer;package=fr.neezer.mobile;"
            f"S.browser_fallback_url={fallback};end"
        ),
    )
    resp = make_response(page)
    resp.headers["Content-Type"] = "text/html; charset=utf-8"
    resp.headers["Cache-Control"] = "no-store"
    resp.headers["X-Robots-Tag"] = "noindex, nofollow"
    resp.headers["Referrer-Policy"] = "no-referrer"
    resp.vary.add("User-Agent")
    return resp


@spa.route("/app/screen/<any('title.woff2', 'text.woff2'):name>")
def screen_font(name: str):
    """The app's own faces, whose names carry a hash of the build."""
    found = sorted(glob.glob(os.path.join(DIST_DIR, "assets", _SCREEN_FONTS[name])))
    found = [f for f in found if "-latin-ext-" not in os.path.basename(f)]
    if not found:
        abort(404)
    resp = send_from_directory(os.path.join(DIST_DIR, "assets"), os.path.basename(found[0]), mimetype="font/woff2")
    resp.headers["Cache-Control"] = "public, max-age=86400"
    return resp
