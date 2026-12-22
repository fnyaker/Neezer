# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Reading a number a client sent (a JSON value, a query argument).

``int()`` and ``float()`` alone let through what no route expects: JSON's
``1e999`` is ``inf`` and ``int(inf)`` an ``OverflowError``, ``NaN`` slips through
every comparison, a 400-digit integer is no float and no database column holds
it, ``true`` is 1. Each was a 500 a client could ask for at will. Here every one
of them is a ``ValueError``, which the routes already answer (a 400, or their
default).
"""

import math

# What an integer column, or a bound parameter, holds at most.
MAX_INT = 2**63 - 1


def _bounded(value, low, high):
    if low is not None and value < low:
        return low
    if high is not None and value > high:
        return high
    return value


def read_int(value, low=None, high=None) -> int:
    """``value`` as an integer, brought within ``low``..``high`` when given; or
    ``ValueError``. A float is truncated; a string must spell an integer."""
    if isinstance(value, bool) or not isinstance(value, (int, float, str)):
        raise ValueError("not an integer")
    if isinstance(value, float) and not math.isfinite(value):
        raise ValueError("not an integer")
    number = _bounded(int(value), low, high)
    if not -MAX_INT <= number <= MAX_INT:
        raise ValueError("the number is too large")
    return number


def read_float(value, low=None, high=None) -> float:
    """``value`` as a finite float, brought within ``low``..``high`` when given;
    or ``ValueError``."""
    if isinstance(value, bool) or not isinstance(value, (int, float, str)):
        raise ValueError("not a number")
    try:
        number = float(value)
    except OverflowError:
        raise ValueError("the number is too large") from None
    if not math.isfinite(number):
        raise ValueError("not a finite number")
    return float(_bounded(number, low, high))
