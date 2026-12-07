# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""A body that is not a JSON object, or a number no column can hold, is the
route's own refusal — never the catch-all's 500 and a traceback per request.

``request.get_json(silent=True) or {}`` kept a list or a string (truthy), and
the ``.get`` that followed raised. ``1e999`` parses as ``inf`` and ``int(inf)``
is an ``OverflowError`` nobody caught.
"""

from .test_detach_a import _AppCase

NOT_AN_OBJECT = ([1], "x", 7)


class NonObjectBodyTestCase(_AppCase):
    ROUTES = (
        ("put", "/api/discover/prefs"),
        ("post", "/api/discover/mute"),
        ("put", "/api/releases/settings"),
        ("put", "/api/me/accounts/default"),
        ("put", "/api/me/accounts/nope"),
        ("post", "/api/me/accounts/nope/import"),
        ("put", "/api/me/accounts/nope/library/tracks"),
        ("post", "/api/import/playlist/nope/save"),
        ("post", "/api/genre/tags"),
        ("patch", "/api/genre/tags/999999"),
        ("post", "/api/genre/tree/edge"),
        ("post", "/api/genre/tree/move"),
        ("post", "/api/genre/label"),
        ("post", "/api/genre/bulk/preview"),
        ("post", "/api/genre/bulk"),
        ("post", "/api/genre/references/import"),
        ("post", "/api/genre/embeddings"),
        ("put", "/api/genre/model"),
        ("post", "/api/genre/embed"),
        ("post", "/api/genre/share/import"),
    )

    def test_a_list_or_a_string_is_never_a_500(self):
        for method, url in self.ROUTES:
            for body in NOT_AN_OBJECT:
                with self.subTest(method=method, url=url, body=body):
                    rv = getattr(self.client, method)(url, json=body)
                    self.assertLess(rv.status_code, 500, rv.get_data(as_text=True))


class NonFiniteNumberTestCase(_AppCase):
    def test_an_infinite_count_in_a_flow_refill_is_not_a_500(self):
        track = self.make_track()
        rv = self.client.post(
            "/api/flow/next",
            data='{"n": 1e999, "heard": [{"id": "%s", "s": 1e999}]}' % track.id,
            content_type="application/json",
        )
        self.assertLess(rv.status_code, 500, rv.get_data(as_text=True))

    def test_a_history_cursor_no_column_can_hold_is_a_400(self):
        for raw in ("1" + "0" * 30, "-1" + "0" * 30):
            rv = self.client.get(
                "/api/history?before=2026-01-01T00:00:00&before_id=" + raw
            )
            self.assertEqual(rv.status_code, 400, rv.get_data(as_text=True))
