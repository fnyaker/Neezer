# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Text from outside (a person, a tag, a catalogue) on its way to the log."""


def loggable(text) -> str:
    """On one line: a title holding a line break writes no false entry."""
    return str(text).replace("\r", " ").replace("\n", " ")[:200]
