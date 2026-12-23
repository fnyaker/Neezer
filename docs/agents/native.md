# The server's compiled module (`server/native`, `neezer/native.py`)

An OPTIONAL Rust module, `neezer_native` (PyO3, one abi3 binary for Python 3.10 and later). It
writes the two big lists' JSON, packs the answers and computes the beat tracker's onsets. The image ships it; `pip install` does not,
and runs the same code in Python.

- **Python is the reference, Rust writes the same bytes.** `webui._row_dicts` and
  `server/native/src/tracks.rs` are two spellings of one thing: a fix to one is a fix to both, in the
  same PR. Same bytes means same ETag: a list a phone kept from the Python server gets its 304 from the
  compiled one. `tests/test_native.py` compares over 700 row shapes.
- **A list that reads differently has another `ABI`**, or a wheel already installed prints the old one for
  ever: YouTube rows gained the ids of their artist and album in Python alone while this module waited to be
  merged. `test_native` pins the digest of every shape's output to the number, with or without the module.
- **It refuses, never guesses.** A type, a width or a number `tracks.rs` does not expect (a decimal, a
  NaN, a lone surrogate) raises, and `native.py` answers None: the caller builds the list in Python. A
  panic does the same (`panic = "abort"` would end the server; `unsafe` is forbidden). Floats go
  through Python's own `repr`: two printers of floats end up differing.
- **The columns are a contract**, checked at import: `native.ROW_FIELDS` against the module's, and
  `webui._row_columns` against both by a test. A column added, dropped or moved: change the three and
  raise `ABI` in `native.py` AND `lib.rs`. A module of another number is refused (one warning at
  start-up), so an old wheel beside a new server is slower, never wrong.
- **Where a row comes from is read in ONE place**, `source()` in `tracks.rs` (`Local`, `Youtube`,
  `Provider`). A change to how rows name their provider stops there.
- **Rows are read by Peewee**, not by the module: the SQL stays in one language on three engines. That
  is the 36 ms nothing here can shorten.
- **What is worth moving here**: work that is all assembly, measured first. 4 000 tracks (2 MB of
  JSON), CPU of one thread, interleaved runs, a second Python run as control within 4 %:

  | | Python | compiled |
  |---|---|---|
  | assembly and JSON | 31.2 ms | 7.5 ms |
  | gzip, level 6 | 31.9 ms | 23.5 ms (1 % smaller) |
  | `/api/me/favorites`, whole | 97.8 ms | 69.1 ms (−29 %) |
  | `/api/playlist/<id>`, whole | 107.9 ms | 79.8 ms (−26 %) |

  It adds 0.24 MB to the compressed image.
- **The onsets are the same arithmetic, not the same bits** (`onsets.rs`, `beats.detection_function`): two FFTs
  differ in the last digits, 1e-11 on values up to 1.5e3, and every tempo and beat position is the same. The
  state between two chunks travels through Python, so a chunk the module refuses is computed in numpy and the
  next one goes on. CPU of a 4-minute title: 604 ms with the phases, 259 in numpy, 80 here. It takes `realfft`
  (`webapp/measure` stays without dependencies: 805 → 262 ms by the same arithmetic). Rust 1.88 for `as_chunks`.
- **Which half answers**: a line at start-up, Réglages › Serveur when it is refused, `GET /api/settings` (`native`).
  `NEEZER_NATIVE=0` switches it off, for a server whose module misbehaves.
- **A green run must say which half it tested.** CI's image job installs the module and sets
  `NS_REQUIRE_NATIVE=1` (an error without it, like `NS_REQUIRE_FFMPEG`); the 3.10 job runs without,
  held there by `NEEZER_NATIVE=0`. A PR cross-compiles the arm64 module (`docker.yaml`), whose image only `master` builds.
  `docker/smoke.sh` checks that the image's is active, and that the server loads without it.
- **No `native` extra in `setup.cfg`** while `neezer-native` is not ours on PyPI: `pip install
  neezer[native]` would install whatever somebody else publishes under that name. The wheels are
  attached to the release instead.

```sh
pip install ./server/native                       # into the current venv (needs cargo)
server/native/wheels.sh OUT                       # the release's two wheels (zig links them)
cd server/native && cargo test --no-default-features
NS_REQUIRE_NATIVE=1 python -m unittest tests.test_native
```
