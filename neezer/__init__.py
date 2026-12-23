# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Copyright (C) 2013-2018 Alban 'spl0k' Féron
#                    2017 Óscar García Amor
#
# Distributed under terms of the GNU AGPLv3 license.

import os

# numpy's BLAS starts one thread per core, and its products here are small: the
# threads mostly wait for each other, on a core. CPU of one log-mel pass, 4 cores:
# 2.1 s against 0.06 s on one thread. This package is imported before anything
# that imports numpy (server, daemon, CLI, tools), which is when BLAS reads it.
# A value set by the operator wins.
os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")

NAME = "Neezer"
VERSION = "0.7.9"
DESCRIPTION = "Python implementation of the Subsonic server API"
AUTHOR = "Alban Féron"
AUTHOR_EMAIL = "alban.feron@gmail.com"
URL = "https://github.com/fnyaker/Neezer"
DOWNLOAD_URL = "https://github.com/fnyaker/Neezer"
LICENSE = "GNU AGPLv3"
