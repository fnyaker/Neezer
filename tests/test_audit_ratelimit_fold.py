# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The account counter of the login limiter follows the account, not its spelling.

A login resolves ``Admin``, ``ADMIN`` and `` admin `` to the same account
(``managers.user.fold_name``), but the limiter keyed ``user:<name as typed>``:
each spelling had its own ten attempts, so the per-account bound that exists
for a botnet spread over many addresses was multiplied by 2^len(name).
"""

import unittest

from neezer.managers.user import fold_name
from neezer.ratelimit import RateLimiter


class AccountKeyTestCase(unittest.TestCase):
    def setUp(self):
        self.limiter = RateLimiter(max_attempts=10, window=300)

    def test_every_spelling_counts_against_the_same_account(self):
        spellings = ["admin", "Admin", "ADMIN", " admin ", "aDmIn",
                     "ádmin", "admin", "AdMiN", "ADMIn", "admiN"]
        for index, name in enumerate(spellings):
            self.limiter.record_failure(f"10.0.0.{index}", name)
        # Ten failures from ten addresses, one account: it is blocked, whatever
        # the next spelling and the next address are.
        self.assertTrue(self.limiter.is_blocked_any("10.0.1.1", "admin"))
        self.assertTrue(self.limiter.is_blocked_any("10.0.1.2", "ADMIn "))
        self.assertFalse(self.limiter.is_blocked_any("10.0.1.3", "someone"))

    def test_a_successful_login_clears_it_under_any_spelling(self):
        for index in range(10):
            self.limiter.record_failure(f"10.0.0.{index}", "admin")
        self.limiter.reset_user("Admin")
        self.assertFalse(self.limiter.is_blocked_any(None, "admin"))

    def test_the_key_is_the_login_fold(self):
        for name in ("Admin", " Élodie ", "ＡＤＭＩＮ", "straße", "x" * 80):
            self.assertEqual(
                RateLimiter.user_key(name), "user:" + fold_name(name), name
            )

    def test_a_name_that_is_not_text_does_not_raise(self):
        # Hostile input: a JSON body may carry a number or a list as the name.
        for name in (123, ["a"], {"a": 1}, b"admin"):
            self.limiter.record_failure("10.0.0.1", name)
            self.limiter.is_blocked_any("10.0.0.1", name)
            self.limiter.reset_user(name)


if __name__ == "__main__":
    unittest.main()
