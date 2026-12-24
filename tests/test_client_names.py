# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Who names a source in the web app and in the native ones.

The clients' half of ``test_source_names.py``, on its own and with nothing but
the standard library: the first job of ``webapp``, ``mobile`` and ``desktop``
runs it, so a change to a screen does not start the whole server suite.
"""

import os
import re
import subprocess
import unittest

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TESTS = re.compile(r"testing|/tests?/|[Tt]est\.|/test[A-Z]|\.test\.")
INLINE_TESTS = re.compile(r"#\[cfg\(test\)\]\nmod \w+ \{")
QUOTED = re.compile(r"""["'`](?:deezer|youtube)["'`]""")

FORMS = "a link form of its own, whose fields and answers the released apps know"
GLYPH = "YouTube's own glyph; any other source gets the generic one"
OLD_SERVER = "what an older server does not say"
CATALOGUE = "« deezer » is the word every client uses for a row with no source of its own"
#: The same for what the clients are made of, tests excluded.
CLIENTS = {
    "desktop/crates/nz-api/src/endpoints/discovery.rs": (1, "the dislike route's name for a bare Deezer number"),
    "desktop/crates/nz-player/src/state.rs": (3, CATALOGUE + "; a YouTube title is not fetched ahead"),
    "mobile/android/designsystem/src/main/java/fr/neezer/mobile/designsystem/ComponentSheet.kt": (1, "a preview's row"),
    "mobile/android/designsystem/src/main/java/fr/neezer/mobile/designsystem/NzGlyphs.kt": (1, GLYPH),
    "mobile/android/feature/entity/src/main/java/fr/neezer/mobile/feature/entity/ArtistScreen.kt": (1, "a list item's key"),
    "mobile/android/feature/library/src/main/java/fr/neezer/mobile/feature/library/LibraryEntries.kt": (1, "the sync of the server's Deezer account"),
    "mobile/android/feature/library/src/main/java/fr/neezer/mobile/feature/library/UnavailableLeaf.kt": (2, GLYPH),
    "mobile/android/feature/onboarding/src/main/java/fr/neezer/mobile/feature/onboarding/OnboardingModel.kt": (3, FORMS),
    "mobile/android/feature/onboarding/src/main/java/fr/neezer/mobile/feature/onboarding/OnboardingScreen.kt": (3, FORMS),
    "mobile/android/feature/playlist/src/main/java/fr/neezer/mobile/feature/playlist/ImportScreen.kt": (3, "the links read before parse_link"),
    "mobile/android/feature/playlist/src/main/java/fr/neezer/mobile/feature/playlist/PlaylistPorts.kt": (1, CATALOGUE),
    "mobile/android/feature/search/src/main/java/fr/neezer/mobile/feature/search/SearchModel.kt": (
        1, "a YouTube video's link in the box is asked of YouTube alone, as sourcesearch.js does"),
    "mobile/android/feature/search/src/main/java/fr/neezer/mobile/feature/search/SearchScreen.kt": (1, GLYPH),
    "mobile/android/feature/settings/src/main/java/fr/neezer/mobile/feature/settings/SettingsCopy.kt": (1, GLYPH),
    "mobile/android/feature/settings/src/main/java/fr/neezer/mobile/feature/settings/SettingsModel.kt": (2, FORMS),
    "mobile/android/feature/settings/src/main/java/fr/neezer/mobile/feature/settings/SourcesSections.kt": (7, FORMS),
    "mobile/android/feature/trackactions/src/main/java/fr/neezer/mobile/feature/trackactions/ReplaceSheet.kt": (2, GLYPH),
    "mobile/rust/crates/nz-core/src/actions/mod.rs": (3, "the prefixes of the keys rows already have, and " + OLD_SERVER),
    "mobile/rust/crates/nz-core/src/actions/wire.rs": (6, CATALOGUE + "; the prefixes of the keys rows already have"),
    "mobile/rust/crates/nz-core/src/auto/mod.rs": (1, CATALOGUE),
    "mobile/rust/crates/nz-core/src/home/mod.rs": (1, CATALOGUE),
    "mobile/rust/crates/nz-core/src/lists/mod.rs": (4, CATALOGUE + ", said once: source_of; a test's row"),
    "mobile/rust/crates/nz-core/src/onboarding/mod.rs": (2, FORMS),
    "mobile/rust/crates/nz-core/src/onboarding/wire.rs": (5, FORMS),
    "mobile/rust/crates/nz-core/src/playlist/mod.rs": (1, CATALOGUE),
    "mobile/rust/crates/nz-core/src/playlist/wire.rs": (5, "the prefixes of the keys rows already have"),
    "mobile/rust/crates/nz-core/src/search/link.rs": (6, "the links read before parse_link; the server reads any other"),
    "mobile/rust/crates/nz-core/src/search/mod.rs": (6, "the web's « YT » mark, what an older server does not say, and a video's link"),
    "mobile/rust/crates/nz-core/src/search/radio.rs": (1, "YouTube's search is looser than a catalogue: its own bar"),
    "mobile/rust/crates/nz-core/src/setup/deezer.rs": (1, "the server's Deezer account, set by its admin"),
    "mobile/rust/crates/nz-ffi/src/offline.rs": (1, CATALOGUE),
    "webapp/src/components/ExportSheet.svelte": (6, FORMS),
    "webapp/src/components/Icon.svelte": (1, GLYPH),
    "webapp/src/components/MyAccounts.svelte": (6, FORMS + "; any other goes through its auth_modes"),
    "webapp/src/components/OnboardingAccount.svelte": (27, FORMS),
    "webapp/src/components/ReplaceSheet.svelte": (1, OLD_SERVER),
    "webapp/src/components/ServicesSettings.svelte": (7, FORMS),
    "webapp/src/components/TrackRow.svelte": (5, "« YT » and its Opus rate; any other gets its glyph and name (lib/sources.js)"),
    "webapp/src/components/VisualizerSettings.svelte": (1, "where a tempo was read"),
    "webapp/src/lib/actions.js": (1, "the dislike route's name for a bare Deezer number"),
    "webapp/src/lib/api.js": (1, "the dislike route's name for a bare Deezer number"),
    "webapp/src/lib/audio/engine.js": (1, "where a tempo was read"),
    "webapp/src/lib/linkimport.js": (3, "the links read before parse_link; the server reads any other"),
    "webapp/src/lib/playcache.js": (1, "a YouTube title is not fetched ahead"),
    "webapp/src/lib/queryradio.js": (4, "YouTube's search is looser than a catalogue: its own bar"),
    "webapp/src/lib/refusal.js": (2, "YouTube's sentence; any other has the general one"),
    "webapp/src/lib/sources.js": (1, GLYPH),
    "webapp/src/lib/sourcesearch.js": (3, OLD_SERVER + ", and a video's link in the box"),
    "webapp/src/lib/youtube.js": (1, "what a YouTube title shows of its own"),
    "webapp/src/routes/Import.svelte": (1, "the links read before parse_link"),
    "webapp/src/routes/Library.svelte": (1, "the sync of the server's Deezer account"),
}


def in_clients():
    """``{file: names}``: the ids as strings, comments and tests left out."""
    listed = subprocess.run(
        ["git", "ls-files", "webapp/src", "desktop/crates", "mobile/rust/crates", "mobile/android"],
        cwd=REPO, capture_output=True, text=True)
    out = {}
    for path in listed.stdout.split():
        if not path.endswith((".js", ".svelte", ".rs", ".kt")) or TESTS.search(path) or not os.path.isfile(os.path.join(REPO, path)):
            continue
        with open(os.path.join(REPO, path), encoding="utf-8") as fh:
            code = INLINE_TESTS.split(fh.read())[0]
        found = sum(
            len(QUOTED.findall(line)) for line in code.split("\n")
            if not line.lstrip().startswith(("//", "*", "/*", "<!--")))
        if found:
            out[path] = found
    return out


class ClientNamesTestCase(unittest.TestCase):
    def test_nothing_in_a_client_names_a_source_without_a_reason(self):
        found = in_clients()
        if not found:
            self.skipTest("not a git checkout")
        for path, count in found.items():
            most, _why = CLIENTS.get(path, (0, ""))
            self.assertLessEqual(
                count, most, f"{path} names a source {count} times, {most} have a reason: the server's list "
                "of sources says what a screen needs (lib/sources.js, nz_core::lists::source_of)")
        self.assertEqual(set(CLIENTS) - set(found), set(), "these files name no source any more")


if __name__ == "__main__":
    unittest.main()
