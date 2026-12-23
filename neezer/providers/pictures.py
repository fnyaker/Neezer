# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The pictures a source names, from its own image hosts and nowhere else.

An address comes from what a source answered, so it is somebody else's text: a
provider declares its hosts once (``Provider.image_hosts``), ``allowed`` holds
every address to them before it is kept, and ``fetch`` asks one without
following a redirect nor taking more than ``MOST`` bytes, whatever the format.
"""

import io
import logging
import time
from urllib.parse import urlsplit

logger = logging.getLogger(__name__)

MOST = 4 * 1024 * 1024
#: A small file can open into gigabytes. A sleeve is at most 3000 px a side.
PIXELS = 4096 * 4096
#: The whole body, however slowly it drips.
SECONDS = 20
MAGIC = (b"\xff\xd8\xff", b"\x89PNG\r\n\x1a\n")


def allowed(hosts, url) -> str | None:
    """``url`` when it is an https address of one of ``hosts``, else None."""
    if not isinstance(url, str) or not hosts:
        return None
    try:
        parts = urlsplit(url)
        fine = parts.scheme == "https" and parts.hostname in hosts and parts.port in (None, 443)
    except ValueError:
        return None
    return url if fine and parts.username is None else None


def _reasonable(data) -> bool:
    try:
        from PIL import Image
    except ImportError:  # nothing here will open it either
        return True
    try:
        with Image.open(io.BytesIO(data)) as image:  # reads the header alone
            return image.width * image.height <= PIXELS
    except Exception:
        return False


def fetch(hosts, url) -> bytes | None:
    """The JPEG or PNG at ``url``, or None. Best-effort: nothing is raised."""
    if allowed(hosts, url) is None:
        return None
    from deezerpy import _Session

    try:
        end = time.monotonic() + SECONDS
        with _Session() as session, session.get(
            url, timeout=(5, 10), stream=True, allow_redirects=False
        ) as answer:
            if answer.status_code != 200 or int(answer.headers.get("Content-Length") or 0) > MOST:
                return None
            data = bytearray()
            for chunk in answer.iter_content(64 * 1024):
                data.extend(chunk)
                if len(data) > MOST or time.monotonic() > end:
                    return None
        data = bytes(data)
        return data if data.startswith(MAGIC) and _reasonable(data) else None
    except Exception:
        logger.debug("picture fetch failed for %s", url, exc_info=True)
        return None
