# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""An onboarding search that FAILED is not remembered as an answer.

A provider failure with nothing local was cached five minutes under the query:
« Réessayer » kept answering the failure without asking Deezer again, long
after it came back. A failure to reach a provider is never a verdict.
"""

from . import test_onboarding as _to
from .test_onboarding import deezer_card


class SearchRetryTestCase(_to.OnboardingApiTestCase):
    def _searches(self):
        return [call[0] for call in self.fake.calls].count("search_artist")

    def test_a_failed_search_is_asked_again_and_answers(self):
        self._install([deezer_card(2, "Camille")])
        self._login()
        self.fake.fail = True
        url = "/api/onboarding/search?q=daft%20punk"
        failed = self.client.get(url).get_json()
        self.assertTrue(failed["partial"])
        self.assertEqual(failed["items"], [])
        asked = self._searches()
        # Deezer is back; the person presses « Réessayer ».
        self.fake.fail = False
        again = self.client.get(url).get_json()
        self.assertEqual(self._searches(), asked + 1)
        self.assertFalse(again["partial"])
        self.assertIn("900", {item["deezer_id"] for item in again["items"]})

    def test_an_answered_search_is_still_served_from_the_cache(self):
        self._install([deezer_card(2, "Camille")])
        self._login()
        url = "/api/onboarding/search?q=daft%20punk"
        self.client.get(url)
        asked = self._searches()
        self.client.get(url)
        self.assertEqual(self._searches(), asked)


# Only the two cases above: the borrowed base's own tests run in their module.
for _name in dir(_to.OnboardingApiTestCase):
    if _name.startswith("test"):
        setattr(SearchRetryTestCase, _name, None)


class LikeFailureTestCase(_to.OnboardingApiTestCase):
    def test_a_like_that_failed_is_not_answered_introuvable(self):
        """A 404 is a verdict (the app unchecks the like for good); a like that
        failed for any other reason is a 503 the app keeps and sends again."""
        from unittest import mock

        self._install([deezer_card(5, "Real Artist")])
        self._login()
        with mock.patch("neezer.webui.onboarding._row_for_card", side_effect=RuntimeError("down")):
            rv = self.client.post("/api/onboarding/artists/like", json={"deezer_id": "5"})
        self.assertEqual(rv.status_code, 503, rv.get_data(as_text=True))
