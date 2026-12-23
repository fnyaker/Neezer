# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Who names a source outside ``neezer/providers`` and ``neezer/deezer``.

A new source is one class; whatever else it needs written is a place that names
the others. A name is, in the code and not in its comments:

* the id of a built-in source as a string (``"deezer"``, ``"youtube"``);
* the Deezer client (``app.deezer``);
* an import of a module that belongs to one source (``OWN``).

Each file that has one is in ``REASONS`` with why no other source needs a line
there, and how many names it holds. A new name goes through ``Provider`` instead;
if it cannot, the number is raised here, with the reason, for a reviewer to see.
The clients have theirs in ``test_client_names.py``.
"""

import ast
import os
import unittest

ROOT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "neezer")
HOME = ("providers" + os.sep, "deezer" + os.sep)
IDS = {"deezer", "youtube"}
#: Modules of ``neezer/deezer`` that are one source's; the others (workload,
#: library, ids, archive...) are the server's own, kept there by history.
OWN = {"provider", "youtube", "accounts", "circuit"}

PAGES = "Deezer's own pages and ids: the client that serves them, its rights and its refusals"
FORMS = "a link form of its own, whose fields and answers the released apps know"
OLDER = "a field or a default older apps read"

#: file: (names it holds, why another source needs no line here)
REASONS = {
    "api/annotation.py": (1, "a followed artist with a Deezer number: its catalogue is archived on the rule on_fav_artist"),
    "api/media.py": (4, "the Subsonic play of a row with a Deezer number; any other goes through coldplay.first_play"),
    "api/podcast.py": (1, "podcasts come from Deezer or an RSS feed; no other source declares PODCASTS yet"),
    "catalogues.py": (1, "the one whose number IS the id a client holds; every other gets the UUID of its row"),
    "cli.py": (2, "the `neezer deezer` commands"),
    "db.py": (2, "the disliked artists of a list, by the legacy column track rows carry"),
    "discover.py": (2, "the background explorer's finds: verified on a 30 s excerpt only Deezer gives"),
    "dislikes.py": (14, "the legacy column's ids beside the rows; the rest go through EntityRef"),
    "libraryimport.py": (20, "the two readers written before Provider.library; HitSource reads any other"),
    "linkimport.py": (13, "links recognised before parse_link existed; Provider.parse_link reads any other"),
    "onboarding.py": (9, "the cards' historical ids, and YouTube's names, which open no page"),
    "openartists.py": (6, "ListenBrainz and Last.fm name artists; only Deezer's search ties a bare name to an id"),
    "releases.py": (2, "the legacy column's refs, read from the row; the rest through EntityRef"),
    "services/__init__.py": (1, "the two streaming services whose playlists are read with a session of theirs"),
    "services/ytmusic.py": (2, "YouTube Music's account client"),
    "sources.py": (2, "LEGACY_COLUMNS: the two columns that predate track_source"),
    "trackcredits.py": (10, "where a credit was read (a stored value), Deezer's page being one place"),
    "web.py": (7, "building the Deezer client when the server starts"),
    "webui/__init__.py": (15, PAGES),
    "webui/accessapi.py": (2, "a server without Deezer does not offer to lend it"),
    "webui/analysis.py": (4, "the excerpt a title with no file is measured on"),
    "webui/automatch.py": (6, "the excerpt a dead title is compared with, and " + OLDER),
    "webui/availability.py": (7, "Deezer's verdict on a dead title, and " + OLDER),
    "webui/coverstore.py": (2, "the sleeves of the Deezer rows, brought into the store"),
    "webui/credits.py": (1, "the value trackcredits stores"),
    "webui/discover.py": (6, "the ids of a queue and of a dislike sent as bare Deezer numbers"),
    "webui/explorer.py": (3, "the finds' excerpts again"),
    "webui/favimport.py": (4, "a favourites file naming Deezer ids"),
    "webui/genre.py": (2, "Deezer's published tempo, and its excerpts as the studio's examples"),
    "webui/genreshare.py": (2, "a count the released screens read; the shared file names titles by Deezer id"),
    "webui/myaccounts.py": (22, FORMS + "; any other: my_accounts_link_source"),
    "webui/onboarding.py": (12, "the historical ids and codes of the released apps"),
    "webui/onboarding_account.py": (14, FORMS),
    "webui/party.py": (2, "a Deezer number with no row yet; a row goes through coldplay.fetchable"),
    "webui/pastedlink.py": (1, "a title's link read by its public page"),
    "webui/playlist_import.py": (10, "the batch lookups by ISRC and the readers of two pages; Asked serves any source"),
    "webui/refs.py": (1, "« deezer:123 » is the bare number older clients send"),
    "webui/services.py": (10, "the streaming services' own accounts, YouTube Music's among them"),
    "webui/storage.py": (2, "the client the sweep of the Deezer rows needs"),
    "webui/youtube.py": (5, "YouTube's settings, and the routes the released apps call"),
}


def names(source):
    """``[(line, what)]`` of the names in a module's code."""
    tree = ast.parse(source)
    prose = {
        id(node.value)
        for node in ast.walk(tree)
        if isinstance(node, ast.Expr) and isinstance(node.value, ast.Constant)
    }
    found = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Constant) and node.value in IDS and id(node) not in prose:
            found.append((node.lineno, repr(node.value)))
        elif isinstance(node, ast.Attribute) and node.attr == "deezer":
            found.append((node.lineno, "the Deezer client"))
        elif isinstance(node, ast.ImportFrom):
            module = node.module or ""
            last = module.rpartition(".")[2]
            if last == "deezer" or module.startswith("deezerpy"):
                found += [
                    (node.lineno, f"import {a.name}") for a in node.names
                    if a.name in OWN or module.startswith("deezerpy")
                ]
            elif ".deezer." in f".{module}" and last in OWN:
                found.append((node.lineno, f"import {last}"))
        elif isinstance(node, ast.Import):
            found += [(node.lineno, f"import {a.name}") for a in node.names if a.name.startswith("deezerpy")]
    return sorted(found)


def survey():
    out = {}
    for folder, _dirs, files in os.walk(ROOT):
        for name in files:
            path = os.path.relpath(os.path.join(folder, name), ROOT)
            if name.endswith(".py") and not path.startswith(HOME):
                with open(os.path.join(ROOT, path), encoding="utf-8") as fh:
                    found = names(fh.read())
                if found:
                    out[path.replace(os.sep, "/")] = found
    return out


class SourceNamesTestCase(unittest.TestCase):
    def test_nothing_names_a_source_without_a_reason(self):
        for path, found in survey().items():
            most, _why = REASONS.get(path, (0, ""))
            where = ", ".join(f"l.{line} {what}" for line, what in found)
            self.assertLessEqual(
                len(found), most,
                f"neezer/{path} names a source {len(found)} times, {most} have a reason. Ask the "
                f"provider instead (docs/agents/providers.md, « Ajouter une source »): {where}",
            )

    def test_every_reason_still_has_its_name(self):
        gone = set(REASONS) - set(survey())
        self.assertEqual(gone, set(), "these files name no source any more: take them off the list")

    def test_what_counts_as_a_name(self):
        code = (
            '"""deezer"""\n'
            "from ..deezer import workload, youtube as yt\n"
            "from .deezer.provider import DeezerProvider\n"
            "import deezerpy\n"
            "# app.deezer\n"
            'if pid == "youtube" or app.deezer or track.deezer_id: pass\n'
            'say("Deezer ne répond pas")\n'
        )
        self.assertEqual([line for line, _ in names(code)], [2, 3, 4, 6, 6])


if __name__ == "__main__":
    unittest.main()
