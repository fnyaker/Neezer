# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Deleting or renaming a genre tag re-decides the verdicts that wore it.

``DELETE /api/genre/tags/<id>`` removed every label of the tag and edited the
tree, and nothing else: the stored verdicts kept the dead tag's name with the
source "tag" — a choice somebody made, by nobody, for ever — and no device
was told. A rename left every row under the old name.
"""

from . import test_webui as _tw


class TagRemovalTestCase(_tw.GenreStudioTestCase):
    def _generation(self):
        from neezer.deezer import analysis as ana

        ana._gen_cache.update(at=0.0)
        return self.client.post("/api/analyses", json={"ids": []}).json["gen"]

    def _tagged(self, name, sids):
        from neezer.webui import genre as wg

        tag = self._tag(name, "hard")
        tracks = [self._measured(sid) for sid in sids]
        for t in tracks:
            self.client.post("/api/genre/label", json={"track": t.deezer_id, "tag": tag["id"]})
            self.assertEqual(self._row(t)[1]["styleSource"], "tag")
        self.assertEqual(wg and self.relabels, [])
        return tag, tracks

    def test_a_deleted_tag_leaves_no_verdict_wearing_it(self):
        from neezer.webui import genre as wg

        self._login()
        tag, tracks = self._tagged("Hardtekk", ("8601", "8602", "8603"))
        other = self._measured("8604")
        before = self._generation()
        rv = self.client.delete("/api/genre/tags/%d" % tag["id"])
        self.assertEqual(rv.status_code, 200)
        # The verdicts move on a worker (recorded here), once, for its tracks.
        self.assertEqual(len(self.relabels), 1)
        self.assertEqual(sorted(self.relabels[0][1]), sorted(t.id for t in tracks))
        wg._run_redecide(*self.relabels[0])
        for t in tracks:
            row, data = self._row(t)
            self.assertNotEqual(row.style, "Hardtekk")
            self.assertNotEqual(data["styleSource"], "tag")
        self.assertEqual(self._row(other)[0].style, "electronic")
        self.assertEqual(self._generation(), before + 1)

    def test_a_renamed_tag_renames_its_verdicts(self):
        from neezer.webui import genre as wg

        self._login()
        tag, tracks = self._tagged("Hardtekk", ("8611", "8612"))
        before = self._generation()
        rv = self.client.patch("/api/genre/tags/%d" % tag["id"], json={"name": "Tekk"})
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(len(self.relabels), 1)
        wg._run_redecide(*self.relabels[0])
        for t in tracks:
            row, data = self._row(t)
            self.assertEqual((row.style, data["styleSource"]), ("Tekk", "tag"))
        self.assertEqual(self._generation(), before + 1)

    def test_a_colour_change_re_decides_nothing(self):
        self._login()
        tag, _ = self._tagged("Hardtekk", ("8621",))
        rv = self.client.patch("/api/genre/tags/%d" % tag["id"], json={"color": "#ff0000"})
        self.assertEqual(rv.status_code, 200)
        self.assertEqual(self.relabels, [])


# Only the cases above: the borrowed base's own tests run in their module.
for _name in dir(_tw.GenreStudioTestCase):
    if _name.startswith("test"):
        setattr(TagRemovalTestCase, _name, None)
