# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The interface of a provider: a source of SOUND and of catalogue FACTS.

A provider declares an ``id`` (lowercase letters and digits, at most 16: it is a
database key), a ``role`` and a set of ``capabilities``, and implements only the
methods of the capabilities it declares. The application hides the rest.

The values exchanged are plain dicts (``TypedDict``s here, for the reader):
they serialise for free and the application stores them without knowing which
provider they came from.
"""

import re
from typing import TypedDict

from . import pictures

# -- capabilities --------------------------------------------------------------

SEARCH = "search"
AUDIO = "audio"
CATALOG = "catalog"
ACCOUNT = "account"
LINKS = "links"
PODCASTS = "podcasts"
# An artist's neighbourhood on the provider: its releases newest first, the
# artists it lists as close, its most played titles. Read by the background
# job only (neezer/releases.py), never in a click.
RELATED = "related"
# Facts only (MusicBrainz, AcoustID, LRCLIB, and Deezer's own records): what a
# provider knows about a track, an artist, an album, and the lyrics. The fields
# each one gives are declared per feature (features.py).
INFO = "info"
# The account holder's own library: favourites, playlists, followed artists.
# Read only, and served to the holder only (features.PERSONAL).
LIBRARY = "library"

CAPABILITIES = frozenset(
    {SEARCH, AUDIO, CATALOG, ACCOUNT, LINKS, PODCASTS, RELATED, INFO, LIBRARY}
)

# Which methods a declared capability promises (checked by the registry's
# ``require`` and by the tests: a declared capability with a method missing is
# a bug in the provider, found at registration rather than at the first click).
METHODS = {
    SEARCH: ("search",),
    AUDIO: ("offers", "fetch"),
    CATALOG: ("get_track", "get_album", "get_artist", "get_artist_albums", "get_playlist"),
    ACCOUNT: ("account", "import_account"),
    LINKS: ("parse_link",),
    PODCASTS: ("search_shows", "get_show", "get_episodes"),
    RELATED: ("artist_releases", "similar_artists", "artist_top"),
    INFO: ("info",),
    LIBRARY: ("library",),
}

MAIN = "main"
FALLBACK = "fallback"
# Gives facts, never sound: not asked by the search or the player.
INFO_ROLE = "info"
ROLES = (MAIN, FALLBACK, INFO_ROLE)

KINDS = ("track", "album", "artist", "playlist", "show")

ID_RE = re.compile(r"^[a-z0-9]{1,16}$")
REF_MAX = 128


# -- exchanged values ----------------------------------------------------------


class Ref(TypedDict):
    provider: str
    kind: str  # one of KINDS
    ref: str  # opaque, at most REF_MAX characters, validated by the provider


class Offer(TypedDict, total=False):
    """What a provider CAN deliver for a track (not what we hold)."""

    quality: int  # the quality scale's class (lot C); higher is better
    fmt: str  # "flac", "opus", "m4a", "mp3"...
    bitrate: int  # kbit/s
    lossless: bool
    bit_depth: int
    sample_rate: int


class NamedRef(TypedDict, total=False):
    name: str
    ref: str


class TrackHit(TypedDict, total=False):
    ref: str
    title: str
    artists: list  # [NamedRef]
    album: NamedRef
    duration: int
    isrc: str
    number: int
    disc: int
    release_date: str
    cover_url: str
    explicit: bool
    offers: list  # [Offer], when the search knows them


class SearchResult(TypedDict, total=False):
    tracks: list
    albums: list
    artists: list
    playlists: list


class Health(TypedDict, total=False):
    status: str  # "ok" | "auth" | "network"
    retry_in: float  # seconds, when the status says to wait
    detail: str


HEALTH_OK = "ok"
HEALTH_AUTH = "auth"
HEALTH_NETWORK = "network"


def health(status=HEALTH_OK, retry_in=None, detail=None) -> Health:
    out: Health = {"status": status}
    if retry_in is not None:
        out["retry_in"] = retry_in
    if detail:
        out["detail"] = detail
    return out


class Provider:
    """Base class of every provider. An ordinary class, not an ABC: a method of
    a capability the provider does not declare simply raises."""

    id = ""
    name = ""
    role = MAIN
    capabilities = frozenset()
    # True when the provider cannot work without a credential the person gives
    # (it is then enabled by default only once ``available()``).
    requires_credentials = False
    # How much each kind of fact is believed (plan §6); filled by the lots that
    # use it. Absent kind: not trusted more than the file's own tags.
    trust = {}
    # The detailed declaration (features.py): ``{feature: {"auth": "none" |
    # "account", "fields": [...]}}``. Empty: derived from the capabilities.
    features = {}
    # The hosts its pictures come from. An address it names elsewhere is dropped
    # (``pictures.py``), so a source without any shows no picture by address.
    image_hosts = frozenset()
    # How a person signs in: ``[{"id": "arl", "label", "help", "app_only"}]``.
    auth_modes = ()
    # Whether the adapter can serve its anonymous features without any
    # account (Deezer's needs the server's for now: plan §15, lot P3).
    anonymous_use = True
    # The ``Meta`` key that says this anonymous use was opened to everybody, once
    # (``neezer/access.py``). None: ``acc.anon.<id>``.
    anonymous_key = None
    # The server itself may hold an account here, in its configuration, that
    # serves everybody it is lent to (``server_running``, ``server_configured``).
    server_account = False
    # The best the provider can deliver (an ``OfferDict``, quality.py): what
    # Réglages → Sources shows, and what orders the sources nobody ordered.
    ceiling = {}
    # A fallback that may still stand as the main source while no source made to
    # lead (``role = MAIN``) is on: a server with this one alone is a whole
    # server. The registry applies the rule (``Registry.main``); nothing else
    # asks which provider it is.
    leads_alone = False
    # Whether the on/off switch in Réglages decides anything. A provider the
    # code reaches whenever it is configured (Deezer, the catalogue) has none:
    # a switch that changes nothing would lie.
    switchable = True

    # SEARCH answers with a whole page (titles, albums, artists, playlists, shows)
    # that ``/api/search`` carries itself. The others are asked one by one, each
    # on its own request (``webui/sourcesearch.py``).
    whole_page = False
    # Has a wider search to offer (``search_wide``, the arguments of ``search``).
    wide = False

    # How many of its titles may be archived at once, whatever room the queue has:
    # one, unless the source is known to bear more.
    archive_seats = 1

    @classmethod
    def server_running(cls, app) -> bool:
        """Is the server's own account in use right now? Instant, no database."""
        return False

    @classmethod
    def server_configured(cls, app) -> bool:
        """Has the server an account of its own here, in use or not?"""
        return cls.server_running(app)

    @classmethod
    def server_holder(cls, app):
        """The name of the user the configuration says holds it, or None."""
        return None

    def setup_hint(self) -> str:
        """What is missing when ``configured()`` is False, in French, for the
        person who can fix it."""
        return ""

    def resting(self):
        """``(seconds left, why)`` while the provider asked to be left alone
        (YouTube's ``held``); ``(0, "")`` otherwise. Instant, no network."""
        return 0, ""

    def available(self) -> bool:
        """Instant, no network: is it worth calling this provider at all?"""
        return True

    def configured(self) -> bool:
        """Does it have what it needs (credentials, a dependency) to work at
        all? Instant, no network, and NOT "reachable right now": an outage must
        not read as a provider that was never set up. Decides whether a
        provider nobody ever switched is on."""
        return self.available()

    def switch(self):
        """The provider's own on/off switch when it predates the registry
        (YouTube's ``yt.enabled``): True / False, or None for "the registry
        decides"."""
        return None

    def toggle(self, on) -> bool:
        """Flip that switch; False when the provider has none."""
        return False

    def health(self, force=False) -> Health:
        return health()

    def config_schema(self) -> list:
        """The fields the person fills in: ``{"key", "type", "masked", "help"}`` (masked: never shown back)."""
        return []

    def has(self, capability) -> bool:
        return capability in self.capabilities

    def _missing(self, name):
        raise NotImplementedError(f"{self.id}: {name} is not provided")

    # SEARCH
    def search(self, query, kinds=("track",), limit=20) -> SearchResult:
        self._missing("search")

    # AUDIO
    def offers(self, ref) -> list:
        self._missing("offers")

    def fetch(self, ref, offer, dest) -> None:
        self._missing("fetch")

    def open_stream(self, ref, offer):
        """The same bytes, in blocks as they come. Optional: a first play is then
        heard from its first block, and once fetched otherwise."""
        self._missing("open_stream")

    def fetch_cover(self, ref, size=1000) -> bytes | None:
        """The title's JPEG or PNG. Optional: without it, no picture."""
        return None

    def search_wide(self, query, kinds=("track",), limit=20) -> SearchResult:
        self._missing("search_wide")

    # AUDIO, kept: how a title of this provider joins the archive. A provider
    # overrides them when it has a path of its own; ``keep.py`` does it from
    # ``offers`` and ``fetch`` for the others.
    def archive(self, app, track, ref) -> None:
        """Bring the row's file on disk now (background work: the caller has
        already waited its turn). Idempotent; ``Gone`` when the provider
        answered that it no longer has it, any other error is no verdict."""
        from . import keep

        keep.archive(app, self, track, ref)

    def adopt(self, app, track, ref, path) -> None:
        """The row's archive is ``path``, a file ``fetch`` made (the auto-match
        listened to it): moved in, and nothing is asked twice."""
        from . import keep

        keep.adopt(self, track, ref, path)

    def queue_archive(self, app, refs, priority) -> int:
        """Queue these refs for archiving behind whoever is listening: how many
        were accepted, always the first ones. There is one queue for every
        source (``neezer/downloads.py``): its order, its bound, its yielding. Raises
        ``ProviderUnavailable`` when nothing can be queued at all."""
        from . import keep

        return keep.enqueue(app, self, refs, priority)

    # AUDIO, heard: a title nobody has yet (``webui/coldplay.py``).
    def first_play(self, app, track, ref):
        """The row's archive, started now and heard as it is written: a
        ``livefile.LiveFile``."""
        from . import keep

        return keep.start_live(self, track, ref)

    def failed_recently(self, ref) -> int:
        """Seconds during which a title that just failed is not asked for again."""
        from . import keep

        return keep.failed_recently(self, ref)

    def as_error(self, exc, ref=None):
        """What went wrong in a fetch, as a provider error; never a verdict
        unless the provider answered one."""
        from .errors import ProviderError, ProviderUnavailable

        return exc if isinstance(exc, ProviderError) else ProviderUnavailable(str(exc), provider=self.id)

    # SEARCH, afterwards: a hit is a title before it has a row (``neezer/hits.py``).
    def remember_hits(self, app, hits) -> None:
        from .. import hits as memory

        memory.remember(app, self, hits)

    def recall_hit(self, app, tid):
        """The TrackHit shown under this row id, if it is still known. Asks nobody."""
        from .. import hits as memory

        return memory.recall(app, self, tid)

    def cover_key(self, tid, ref) -> str:
        """Where the art of a title that has no file yet is kept."""
        return f"hit-cover-{tid}"

    # CATALOG
    def get_track(self, ref) -> TrackHit:
        self._missing("get_track")

    def get_album(self, ref) -> dict:
        self._missing("get_album")

    def get_artist(self, ref) -> dict:
        self._missing("get_artist")

    def get_artist_albums(self, ref) -> list:
        self._missing("get_artist_albums")

    def get_playlist(self, ref) -> dict:
        self._missing("get_playlist")

    # CATALOG, for the Explorer (``neezer/stylelists.py``). Optional: the two together.
    def search_playlists(self, query, limit=20) -> list:
        """``[{ref, title, cover_url}]``, the public playlists of that name."""
        self._missing("search_playlists")

    def playlist_titles(self, ref) -> list:
        """The first titles of one, as TrackHits: a sample, in ONE request."""
        return self.get_playlist(ref)["tracks"][:100]

    # ACCOUNT
    def account(self) -> dict:
        self._missing("account")

    def import_account(self):
        self._missing("import_account")

    def track_by_isrc(self, isrc):
        """The TrackHit of that very recording, or None: a source that can look
        one up saves an import a search, and a doubt. Optional."""
        return None

    # LINKS
    def parse_link(self, url):
        """The ``Ref`` a link of this provider names, or None. Reads the text only."""
        self._missing("parse_link")

    def read_link(self, ref) -> dict:
        """What the ``Ref`` of ``parse_link`` lists: ``{title, cover_url, tracks:
        [TrackHit], total}`` (``neezer/linkimport.py``)."""
        kind, ident = ref["kind"], ref["ref"]
        if kind == "track":
            hit = self.get_track(ident)
            return {"title": hit.get("title"), "cover_url": hit.get("cover_url"), "tracks": [hit]}
        return self.get_album(ident) if kind == "album" else self.get_playlist(ident)

    # PODCASTS
    def search_shows(self, query, limit=20) -> list:
        self._missing("search_shows")

    def get_show(self, ref) -> dict:
        self._missing("get_show")

    def get_episodes(self, ref) -> list:
        self._missing("get_episodes")

    # RELATED
    def artist_releases(self, ref, limit=50) -> list:
        """``[{ref, title, cover_url, release_date "YYYY-MM-DD", kind
        (album|single|ep|compile), tracks_count}]``, newest first."""
        self._missing("artist_releases")

    def similar_artists(self, ref, limit=20) -> list:
        """``[{ref, name, cover_url, fans}]``, closest first."""
        self._missing("similar_artists")

    def artist_top(self, ref, limit=5) -> list:
        """The artist's most played titles, as TrackHits, most played first."""
        self._missing("artist_top")

    # CATALOG, for somebody who has chosen nobody yet (the onboarding). Optional.
    def popular_artists(self, limit=200):
        """``[{ref, name, cover_url, fans, genres: [str], countries: ["FR"]}]``,
        the best known first (all but ``ref`` and ``name`` optional); None when
        the source has no such list. Asked once a day, in the background."""
        return None

    def picture_url(self, url) -> str | None:
        """``url`` when it is on one of ``image_hosts``, else None."""
        return pictures.allowed(self.image_hosts, url)

    def fetch_artist_picture(self, ref) -> bytes | None:
        """A small JPEG or PNG of the artist, or None. Optional."""
        return None

    def fetch_album_cover(self, ref, url=None) -> bytes | None:
        """The JPEG or PNG of an album the library does not hold, ``url`` being the
        ``cover_url`` it was shown with. Optional: without it, no picture."""
        return None

    # INFO
    def info(self, feature, query) -> dict:
        """Facts for ``feature`` (``track_info``, ``artist_info``,
        ``album_info``, ``lyrics``) about what ``query`` describes: a dict with
        any of ``ref`` (this provider's), ``isrc``, ``mbid``, ``title``,
        ``artist``, ``album``, ``duration``, ``path`` (a file on disk). Answers
        only the fields the provider declared; ``{}`` when it knows nothing."""
        self._missing("info")

    # LIBRARY
    def library(self, kind, account=None):
        """The holder's own ``kind`` (``tracks``, ``albums``, ``artists``,
        ``playlists``, ``shows``) on ``account``: a generator, read only.
        ``account`` is what ``open_account`` made of the credential."""
        self._missing("library")

    def sign_in(self, secret) -> dict:
        """Whose credential this is: ``{"name"}``. ``ProviderAuth`` when it is
        refused. A provider that has it can be linked from « Mes comptes », with
        the label and the help of its first ``auth_modes``."""
        self._missing("sign_in")

    def open_account(self, secret):
        """What ``library`` takes: the credential itself, unless told otherwise."""
        return secret

    def library_album(self, ref, account):
        """Every title of an album of that library, as TrackHits."""
        return self.get_album(ref)["tracks"]

    def library_playlist(self, ref, account):
        """Every title of a playlist of that library, as TrackHits."""
        return self.get_playlist(ref)["tracks"]


def check_declared(provider: Provider) -> None:
    """Refuse a provider that is malformed: a bad id, an unknown capability, or
    a declared capability whose methods are not overridden."""
    if not ID_RE.match(provider.id or ""):
        raise ValueError(f"provider id {provider.id!r}: lowercase letters and digits, 1 to 16")
    if provider.role not in ROLES:
        raise ValueError(f"{provider.id}: role must be one of {', '.join(ROLES)}")
    unknown = set(provider.capabilities) - CAPABILITIES
    if unknown:
        raise ValueError(f"{provider.id}: unknown capabilities {sorted(unknown)}")
    cls = type(provider)
    for cap in provider.capabilities:
        for name in METHODS[cap]:
            if getattr(cls, name, None) is getattr(Provider, name):
                raise ValueError(f"{provider.id} declares {cap!r} but does not implement {name}()")
    from . import features

    features.check(provider)
