# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The JSON a client sends, read in ONE place (``tests/test_hostile_input.py``
walks every route with what must not get past it).

* **Text no database can store is taken out**: half an emoji (a lone surrogate,
  which JSON spells ``"\\ud83d"`` when a name was cut in the middle of one) is an
  error to the three engines, a NUL is one to PostgreSQL. The rest of the text is
  kept: a playlist named with half an emoji is still that person's playlist.
* **A body nested past Python's own limit is a bad body**, not an error of ours.
* **A body is bounded even when it says no length** (chunked): the application's
  own limit is made for audio files, a gigabyte.

Numbers are ``numparse``'s: only the route knows what it can hold.
"""

import json
import re

from flask import Request, abort, request, session
from flask.json.provider import DefaultJSONProvider

#: Nobody signed in: a password, a token, a code.
STRANGER_MAX = 64 * 1024
#: The largest there is, a genre file at its own caps (50 000 tags, 8 MB of
#: weights, 2 of metrics), is ~21 MB.
PERSON_MAX = 24 * 1024 * 1024

_BAD = re.compile("[\0\ud800-\udfff]")
# The same as it travels: escaped, a surrogate's own three bytes (json decodes
# them), a bare NUL (UTF-16 has one per letter). Looked for before any walk.
_SENT = re.compile(rb"\\u(?:0000|[dD][89a-fA-F])|\xed[\xa0-\xbf]|\x00")


def _storable(value):
    if isinstance(value, str):
        return _BAD.sub("", value)
    if isinstance(value, list):
        return [_storable(v) for v in value]
    if isinstance(value, dict):
        return {_storable(k): _storable(v) for k, v in value.items()}
    return value


def loads(raw):
    """``raw`` (text or bytes) as Python values, or ``ValueError``."""
    try:
        value = json.loads(raw)
        sent = raw.encode("utf-8", "surrogatepass") if isinstance(raw, str) else raw
        return _storable(value) if _SENT.search(sent) else value
    except RecursionError:
        raise ValueError("nested too deep") from None


def refuse_nul():
    """A NUL in an address is nobody's id and nobody's search, and an error to
    PostgreSQL wherever it is compared."""
    if "\0" in request.path:
        abort(404)
    if any("\0" in v for _k, v in request.args.items(multi=True)):
        abort(400)


class Provider(DefaultJSONProvider):
    def loads(self, s, **kwargs):
        return super().loads(s, **kwargs) if kwargs else loads(s)


class BodyRequest(Request):
    def get_json(self, *args, **kwargs):
        # A route that set its own limit keeps it.
        if getattr(self, "_max_content_length", None) is None:
            most = PERSON_MAX if "uid" in session else STRANGER_MAX
            allowed = self.max_content_length
            self.max_content_length = most if allowed is None else min(most, allowed)
        return super().get_json(*args, **kwargs)
