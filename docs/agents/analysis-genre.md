# Whole-track analysis and the genre studio

Reference notes for agents working on this area. Read [CLAUDE.md](../../CLAUDE.md) first: its process and rules apply here. Other areas: [docs/agents/](./).

**Whole-track analysis is the SERVER's job** (`neezer/deezer/analysis.py`, served by
`neezer/webui/analysis.py`, consumed by `webapp/src/lib/analysis.js`). The tempo and the style
are properties of the whole piece, and a detector working them out live spends the first fifteen
seconds of every track converging — through the intro, which is the least representative part of it
— and pays that cost again on every device, on every play. Same reasoning as the loudness: the audio
does not change, so neither does the answer. Measure once, keep it in `track_analysis`, serve it.

- The TEMPO is **beat-tracked from the file** (`deezer/beats.py`, `ANALYSIS_VERSION` 5): a numpy port
  of the analyser Mixxx ships as its default — qm-dsp's complex-spectral-difference onsets (44.1 kHz,
  1024/512) and TempoTrackV2 (comb filter bank + Viterbi for the period, Ellis-style dynamic
  programming for the beats), then Mixxx's BeatUtils (constant regions within 25 ms, the longest
  joined to those agreeing in tempo and phase, rounded to the simplest value its error bars allow).
  GPL-2.0-or-later code, credited in the file. The envelope estimator it replaced read 154 for a 150
  BPM record and 133 for 132 (2.7%: a beat lost every nine seconds); on the 28 arranged records
  (`tools/tempo_eval.py`) it was 17/26 within 3.5%, the tracker is **23/26 exact** and 26/26 with
  Deezer's figure as witness, ~1 s for a five-minute file. And Deezer has NO figure for nearly all
  of a hard-dance library (2 of 3 462 files here carried a non-zero one), so the estimator was what
  everybody got. Three rules sit on top, each measured:
  - **Hardcore is doubled back**: the Rayleigh weighting centres on 120 BPM and tracks a 200 BPM
    kick on every other beat (Mixxx's own failure). When the half beats strike as hard as the
    beats — both in the kick band (43-129 Hz) and across the spectrum, between 0.85 and 1.3 of the
    beats — the tempo is doubled (frenchcore, Krach, speedcore read 0.93-1.06; nothing tracked right
    falls in the window; hard house's offbeat donk took the phase and read 13.7, hence the cap).
  - **No beat, no tempo**: the old attack gate (`_attack_rate`, 40 rises a minute in the bass) and
    the beats' salience against the quarter-beat positions ≥ 1.12 (real masters 1.16-3.3, pads
    1.01-1.07 — a thin margin, stated; the player's locked grid re-checks presence anyway).
  - **Deezer's figure only witnesses the OCTAVE** (`_reconcile_tracked`): Deezer at twice the
    tracked tempo moves it up (dnb at 87/174, double-kick metal); at half it is Deezer's hardcore
    listing and ignored, unless alternate beats are unequal in the bass (< 0.3: a one-drop tracked
    at double time) — then it halves; any other disagreement follows the tracker's confidence.
  **Without any Deezer figure** (`python tools/tempo_eval.py --no-deezer DIR`, 26 arranged records
  with a beat): the tracker alone is exact on 23, its three misses octaves (dnb 87/174, metal 90/180,
  reggae 152/76); with a perfect Deezer witness 25 (only reggae stays). The server does not need Deezer's
  BPM for hard dance, where Deezer publishes none anyway.
  Without numpy the envelope estimator below still answers. A version bump no longer re-measures at boot: the stale rows
  are picked up by the nightly window (*Library maintenance* below) or the button.
- The fallback envelope estimator measures a low-passed envelope — ffmpeg decimates to 1 kHz u8 and
  the per-frame peak is a `max`/`min` over a ten-byte slice — **and only when something in
  that band STRIKES** (`_attack_rate`, `ANALYSIS_VERSION` 3). The block peak of a steady note
  ripples with its phase, and the normalised autocorrelation turned that ripple into a confident
  beat: a held 82 Hz note read 240 BPM at 0.79, a held chord 231 at 0.50, and the player anchored
  on it. The same bytes, squared and smoothed, now have to rise 1 dB within 30 ms at least 40 times
  a minute (held tones and chords: 0; the sparsest record with a beat: 99.7). The rise is small on
  purpose — a limitered hard kick's tail sits 2 dB under its attack, and 3 dB lost those.
- **One ffmpeg for the low band, the beats and the embedding** (`onedecode.py`), after the spectral
  pass: three outputs on three pipes, each with its own pass's options (`LOW_BAND_OUTPUT`,
  `beats.output`, `embedding.OUTPUT`: change them there, both ways follow), so the bytes are the same
  (17 files: flac 32 to 96 kHz, mono to 5.1, mp3, ogg, opus, aac, 22 min, cut, damaged). CPU a title of
  4 min: 3.07 → 2.01 s, 1.25 → 0.97 s without a beat. The beat samples wait (64 MB at most) for the
  low band's verdict: analysed as they came, a title with no beat cost 0.7 s MORE than three decodes.
  Any failure there returns None and each measure decodes for itself, with its own error.
- The DESCRIPTORS come from ffmpeg's `aspectralstats` and `ebur128`: centroid, spread, flatness,
  entropy, rolloff and flux per frame, plus integrated loudness and **loudness range**. LRA is the
  single best "how squashed is this" axis there is — a limitered hardcore master sits near 3 LU, a
  live quartet near 15 — and it replaces the client's spectral crest, whose scale could not be
  reconciled across the two implementations. **No new Python dependency**: no numpy, no model,
  nothing to install on a server that already has ffmpeg.
- Everything it classifies on is **physical or scale-free** (BPM, hertz, decibels, 0..1 ratios), on
  purpose: the eval tools' live classifier works on its own normalized feature scales and the two must
  not be expected to share a threshold. **Once served, the server's genre and measured tempo ARE the
  answer**: the client pins the family and locks the tempo (see *The server's answers are locked* in [rhythm.md](rhythm.md)
  ) and classifies or estimates neither again. **And with none served there is NO genre**: the
  player runs no classifier of its own any more (`style.rs` `classify`, off from `engine.js`; the rules
  stay, on by default, for the eval tools) — "si le serveur n'a rien, on a rien". The served NAME does
  select the live analysis PROFILE (the row that owns the bar cues, the kick/snare gates, the
  arrangement and the genre channel; see *A served genre is analysed its own way* in [rhythm.md](rhythm.md)),
  but the device infers no genre from the audio: with none served the generic row runs. That is why a
  client's ask (`request_analysis`) is no longer gated on a head or the extractor: the server's
  measurement is the only genre and tempo a track will get.
- **Local files go down the same road, by their UUID.** `/api/analyses` and `/api/analysis/<id>`
  accepted Deezer's numeric ids only, and so did `lib/analysis.js#primeAnalyses` and the tag sheet's
  refresh — an upload never had a verdict, measured, tagged or not. Both take the row's UUID now
  (`webui/analysis.py#_key`, `analysis.js#verdictId`), a local row only for whoever may read it. An
  upload is measured as it lands (`/api/upload` → `queue_analysis`). And the genre its owner wrote
  INTO the file is served (`analysis.file_genre`, `styleSource: "file"`: below a studio tag, above the
  head and the rules, matched against the vocabulary with case and accents folded, junk like "Other"
  ignored) — only for local files: Deezer's archives carry its broad album genre.
- **A verdict reaches the player wherever it was set.** A label moves the verdict generation
  (`genre._tell_devices`), a device re-asks the track starting when it has not heard the server for
  30 s (`REVALIDATE_MS`: a queue fully cached asked nothing, so a bump never reached it), and a MISS
  is kept 5 minutes, not a day.
- **Its rules were never measured against its own measures, and on the arranged records it named 0
  of 28** — every hard record jazz, strings or dnb. Two faults, both fixed and pinned by
  `tests/base/test_analysis.py` on MEASURED features (the drawn ones it had were on the imagined
  scale): the beat folds (`_grid_share`, `_fold_half_ratio`) folded the whole track modulo a period
  ROUNDED to a whole 10 ms frame, which slides half a frame a beat at 132 BPM, so after a few
  hundred beats the fold was flat — a four-on-the-floor kick read a grid share of 0.06, and the
  octave check took the flat fold for "bass between the beats" and doubled trance and psytrance.
  They now fold by exact phase, per 8-second window. And the rules asked for flatness 0.4-0.75 where
  a file reads 0.01-0.34: the hard families are rewritten on what this side can actually hear —
  the tempo band, and a CLEAN kick (spectral entropy 0.32-0.45) against a NOISY one (0.59-0.78) —
  which names hardstyle, frenchcore, uptempo, Krach and speedcore right; the subgenre past that is
  the live reading's. The confidence is backed by how much the specific rules found at all (a share
  of next to nothing used to read 1.00). The converse octave branch — the bass skipping every other
  beat, so halve — is gone on purpose: a kick on one and three does exactly that at the right tempo.
  `ANALYSIS_VERSION` 4.
- Event-driven like the rest: `archive._finalize_archive` queues it (`queue_analysis`) for ONE
  daemon worker draining a bounded FIFO, so it is never why an archive, a stream or a shutdown
  waits. A thread per track parked behind a semaphore was 300 threads for 300 queued analyses; over
  `QUEUE_MAX` (2 000) a track is left to the nightly window.
  `deezer analyze` is the catch-up and the way to re-measure after `ANALYSIS_VERSION` moves. The
  endpoint **never measures** — the player asks about tracks it is *about* to play, and a request
  that started a three-second ffmpeg pass would answer long after it mattered while holding a thread.
- **The catch-up is a button too, and it finishes whatever the library.** The Étiquetage tab starts
  the same `backfill` the CLI runs (`POST /api/analysis/backfill`, admin-only, worker + poll), with
  a **Reclasser tout** toggle (`force`) and a **Parallèle** count where **0 means auto** (persisted
  in `Meta`; `analysis.auto_workers` → `workload.cpu_workers`, half the machine's cores). Above one
  worker the Deezer bpm lookup is skipped on purpose — its session is not meant to be hammered from
  several threads — and the tempo is measured from the files. Each pool thread takes and returns its
  own peewee connection; the work is ffmpeg, so the box bounds it, not Python.
- **BLAS runs on one thread** (`OPENBLAS_NUM_THREADS`, `neezer/__init__.py`, before numpy is imported;
  the operator's value wins): its idle threads spin. The neighbours' rebuild (`similar.py`) scores 200
  tracks per matrix product and ranks the best 66 again from the track's own product, which keeps the
  one-by-one order: 8 000 titles, 91.7 → 33.1 s of CPU, and 138 → 4.1 ms a title against the
  four-thread default on a busy machine.
- **A crashed ffmpeg is not the same as a failed measurement.** Some ffmpeg builds trip
  `av_assert0(best_input >= 0)` in the CLI's filtergraph scheduler (`ffmpeg_filter.c`) while
  flushing at END OF STREAM: the process dies of SIGABRT (`returncode -6`) having already decoded
  the whole track and printed every frame of it. Judging the run by its exit code threw a COMPLETE
  measurement away and called four perfectly healthy FLACs broken. So `_spectral` parses FIRST and
  judges after: a run that produced at least `MIN_SALVAGE_FRAMES` is a measurement whatever killed
  the process, and `lufs`/`lra` come from ebur128's **running** per-frame line (`_EBUR_RUNNING`)
  when the abort took the Summary block with it — the same two numbers, since the integrated value
  at the last frame IS the whole-stream one. With nothing salvageable and a death by signal it
  retries once **without `ebur128`** (`_spectral_cmd(loudness=False)`): the loudness meter is the
  droppable half — `lra` has a default — while without `aspectralstats` there is no verdict at all.
  `-t` also moved BEFORE `-i`, so the read limit ends the demuxer and the graph gets an ordinary
  end of stream instead of an output-side trim. And `ffmpeg_tail` skips per-frame filter telemetry
  (`_EBUR_PROGRESS`): ebur128 prints a line every 100 ms, so quoting the last three lines buried
  the assertion that explained the crash under two progress dumps.
- **A failure must name its CAUSE, never just its count.** This is a rule about every batch job,
  not a detail of this one. The analysis used to report `"<file>: analysis failed"` — one filename,
  no reason, and only the first of them — because four layers each dropped a little more: ffmpeg
  printed `Invalid data found when processing input` on stderr, `_spectral` raised
  `"ffmpeg exited 1"` and discarded the text it was holding, `analyze_track` turned that into
  `None`, and the job turned `None` into the word "failed". The reason existed at every step and
  survived none of them, so the only way to debug a library job was to read the container log —
  which is exactly what somebody running the app from a phone cannot do. So: `ffmpeg_tail` keeps
  ffmpeg's own words (and drops the banner, which is never the reason); `analyze_track_verbose`
  returns `(row, reason)` — the same contract as `embedding.embed_file_verbose` — naming the STAGE
  (`spectral pass:`, `classify:`, `database:`, `file missing from the archive`) and quoting what it
  said; `_record_failure` keeps a bounded per-track ledger (`failures`, capped at
  `FAILURE_SAMPLE_MAX`) plus a full tally (`failure_reasons`), so the one-line summary names the
  cause that DOMINATES the run rather than whichever file happened to be first. Both backfills and
  both job endpoints carry it, `components/JobFailures.svelte` shows it with a copy button, and the
  CLI prints it. The job dicts are snapshotted at the web boundary (`_job_snapshot`) because the
  ledger belongs to the worker threads and a status poll must never iterate a list being appended
  to. Re-running the backfill without "Reclasser tout" retries exactly the failures, since anything
  with a current verdict is skipped — so a diagnosis costs one button, not a whole library.
- **It walks the library by page and CHECKPOINTS, never `list()`s it.** `analysis._walk_library`
  keyset-paginates by primary key (`PAGE_SIZE`) and writes the cursor to `Meta` after every page
  (`analysis_cursor` / `embed_cursor`, cleared at the end, ignored past `RESUME_MAX_AGE` or when the
  `force` flag differs). Materialising the library built every Track object before the first
  measurement ran, and a restart lost the whole run — which is what "it stops around ten thousand
  tracks" was. `webui/analysis.resume_if_interrupted` / `webui/genre.resume_if_interrupted` restart
  an interrupted job on boot without being asked, so "analyse everything" means everything, across
  as many restarts as it takes.
- **The mel front-end only transforms the patches it embeds** (`embedding.patch_offsets` +
  `_log_mel_patches`). Building the whole file's spectrogram and keeping a sixtieth of it made the
  cost *and* the peak memory scale with the track's length — numpy's rfft returns complex128
  whatever it is fed, so an hour-long set reached the better part of a gigabyte of temporaries for
  sixty patches. A one-minute track and a two-hour one now cost the same.
- **A model that will not load is retried, not condemned.** `embedding._session_retry_at` holds a
  load failure for `SESSION_RETRY_DELAY` and then forgets it. The old permanent flag meant one bad
  second ended every extraction for the life of the process — and it is also how uploading the model
  fixes a running server.

- **A first play gets Deezer's figure, flagged PROVISIONAL.** The verdict is measured from the
  archived file, and the first play is the one that archives it — so a track heard for the first
  time used to get no served tempo at all. Deezer's public API publishes a `bpm` per track and that
  needs no file: `analysis.tempo_hints` looks it up in the background (one worker, one request at a
  time, a bounded queue, the answer cached a day — two minutes when Deezer could not be reached) and
  `provisional_payload` serves it RAW, flagged, until the measurement replaces it (which then reuses
  the cached figure instead of asking again). The client keeps polling a provisional id until the
  measured verdict lands and keeps the published tempo if it never does. A figure Deezer lists at
  half the real tempo is the tracker's to correct, by its one-sided rule: a served tempo may be
  DOUBLED by the kicks, never halved. `neezer-cli deezer bpm-audit` answers "are Deezer's BPMs
  right?" on the operator's own library — Deezer's figure against the file's measured tempo, per
  style, every disagreement listed.

The client takes the global answers and keeps the per-moment ones. `engine.js` primes the verdicts
for the queue window (one call, like `/api/gains`) and **seeds the beat tracker** with the served
BPM, so the grid starts locked and only the phase has to be found — the first bar is on the beat
instead of the fourth. It never seeds the same tempo twice for a track: a second seed would undo a
correction the kicks already made. The served genre also selects the analysis profile (the row that
owns the bar cues, the kick/snare gates, the arrangement and the genre channel); no genre is
inferred on the device. The kick, the onsets and the transients stay live: no whole-file average can
stand in for an event.

**The genre studio** (`neezer/deezer/embedding.py` + `genre.py`, `neezer/webui/genre.py`,
`webapp/src/lib/genre/`, `routes/Genres.svelte`) is the answer to "the classifier does not know MY
genres". The heuristic above knows the styles it was written with; this teaches it yours.

- **The studio opens onto a vocabulary WIDER than the detector.** The first admin visit seeds a
  `GenreTag` per entry in `analysis.known_genres()` — the ~54 families the live classifier can name
  (`FAMILIES`) plus `EXTRA_GENRES`, ~170 sub-genres it cannot, from detroit to drumfunk and from
  rawphase to bossa nova — so tagging starts by CONFIRMING a guess instead of typing the vocabulary
  first, and a sub-genre the heuristic could never guess is still one click away. Nothing in
  `EXTRA_GENRES` is ever *returned* by `classify`; it is there to be hand-applied and then predicted
  by the trained head. Every label is chosen so the animation engine resolves it
  (`viz/skins.js#skinId` lowercases and strips everything but letters and digits), and a test in
  `webapp/test/viz.test.mjs` reads this Python list and fails if any label has no skin. It is additive and version-aware (a `Meta` value remembers how many the engine
  knew): a release that adds families re-syncs them on the next admin visit, a genre you delete
  stays deleted as long as the vocabulary has not changed, and the *Genres du moteur* button brings
  back just the missing ones. Only the admin seeds; a guest reading `/genre/status` writes nothing.
- **Measuring the library is a button, not a shell.** The Étiquetage tab starts the very backfill
  the CLI runs (`POST /genre/embed`, admin-only, worker + poll): every archived track without a
  vector is decoded once, so pressing it again only picks up what has been archived since. The
  counters stream back as it goes — it is minutes to hours of work and must never hold a request.
  `backfill_embeddings(on_stats=…)` is the one implementation, shared with `deezer embed`.
- **The big model is FROZEN and only ever extracts.** Fine-tuning something trained on millions of
  recordings with two hundred of your own mostly destroys what it knew. So `discogs-effnet` (ONNX,
  via onnxruntime) turns each two-second patch into one 1280-d vector and nothing else, and every
  bit of learning happens in a small head on top — a few hundred examples by a few thousand
  dimensions, which trains in a browser tab. It is also exactly how the model's licence asks to be
  used: unmodified.
- **A stored vector is three summaries of the patches** (`embedding._aggregate`, v3, 3840): their
  mean, their spread (v2 stopped at those two) and the mean over the LOUD HALF of them — the patches
  at or above the upper median RMS (`patch_loudness`, `loud_half`), by rank because a drop sits only
  ~3 dB over a kick-only intro under the same limiter (measured on an arranged track through the
  real front-end, `test_the_loud_half_is_the_drops`: every patch inside a drop picked, none outside).
  A genre is decided where the music is IN; the whole-track mean spends as much of itself on the
  intro, the breakdown and the outro. The first 2560 numbers ARE the v2 vector, value for value,
  and the loud block weighs what the mean block does — so a v2 head reads a v3 vector's prefix
  (`genre._PREFIX_OK`), the prototypes compare the shared part (`embedding.common_part`), and
  `/genre/embeddings` serves v2 and v3 at their own widths. The studio trains on ONE width: the loud
  block is a candidate only when every labelled row has it, and is kept on a point of gain over the
  prefix alone (quick linear heads, same folds and seed), before tempo and construction are judged
  on top of the width that won. v2 vectors are re-extracted by the library backfill like v1 ones were.
- **The model is never vendored and never fetched silently.** It is a third-party artefact with its
  own licence (CC BY-NC-ND), so the operator supplies a copy they obtained themselves — imported
  from the studio's **Extracteur** card (`POST /api/genre/extractor`, admin-only, stored in
  `<cache_dir>/models/discogs-effnet-bsdynamic-1.onnx`) or pointed at with `[deezer] embed_model`.
  It must be the **dynamic-batch** ONNX export
  (`https://essentia.upf.edu/models/feature-extractors/discogs-effnet/discogs-effnet-bsdynamic-1.onnx`):
  the front-end feeds however many patches a track yields, and the `-bs64` export declares a fixed
  batch of 64, which onnxruntime refuses — `validate_model` rejects it with that sentence rather than
  letting it fail at inference. onnxruntime is an optional dependency
  (`pip install 'neezer[embedding]'`, and in the Docker image): without it the module reports
  itself unavailable and the heuristic classifier keeps doing its job unchanged.
- **The front-end is the dangerous part.** A mel-spectrogram with the wrong window, scale or
  normalization yields vectors that look perfectly healthy and mean nothing. The parameters are the
  published MusiCNN ones (16 kHz mono, 512-sample Hann, hop 256, 96 Slaney mel bands,
  `log10(10000·x + 1)`, 128-frame patches), and since "looks healthy but is wrong" is the failure
  mode, `deezer embed --self-test` checks it without a reference implementation: two halves of the
  SAME track must embed closer to each other than to other tracks.
- **Extracting needs the optional dependency; USING what was extracted must not.** `load_embedding`,
  `save_embedding` and `encode_embedding` are plain `struct` ("e" is float16), and `genre.predict`
  is plain Python. An archive copied from a server that had onnxruntime is a perfectly good training
  set on one that does not — and that is also why the studio's candidate list is never gated on the
  extractor.
- **Training is the browser's job, in a Worker, on RUST** (`lib/genre/trainer.js` → `worker.js` →
  `core.js` → `webapp/trainer`, compiled to `trainer.wasm` / `trainer-simd.wasm`). Seconds of solid
  arithmetic on the main thread is not a progress bar, it is a freeze. Three modes: a linear softmax
  head (the right default), and a **generic stack of dense layers** for the genres a plane cannot
  separate — hardtekk against frenchcore, zaag against uptempo — with one hidden layer (256) or two
  (2×512): the second bends a boundary the first only bent once. The WHOLE run is in the crate —
  folds, bags, the projection and its retry, the temperature, the confusion matrix — stepped an
  epoch at a time so the worker reports progress, and SEEDED (one generator for the folds, every
  shuffle and every initialisation), so a run repeats exactly. It replaced two JavaScript trainers
  and a C kernel, kept as the ORACLE in `test/reference/genre-*` (`genre.test.mjs` holds the two to
  the same scores, seed for seed). Three things came out of the port, each measured:
  - **Loop minibatch-major.** The per-example loop re-read the whole weight matrix for every example
    (300 KB for thirty genres over the full embedding, MB for a hidden layer) and was bound by
    memory: each weight row is now dotted with four examples per read (`linalg::dot4`/`axpy4`, the
    same sums in the same order), over the batch. Linear head, 12 genres × 15 tracks, full width:
    **9.5 s → 0.66 s**; 30 × 20 with the full-width retry **136 s → 9.3 s**; the dense stack against
    the SIMD C kernel **1.1 s → 0.62 s** (10 × 12, 128 hidden).
  - **A softmax error under 1e-20 is flushed to zero** (`train.rs#TINY`). Once a head is sure, the
    wrong classes' probabilities fall to ~1e-40: SUBNORMAL in f32, and every multiply-add touching
    one takes the processor's slow path — 1 GMAC/s against 8, on exactly the noisy data that trains
    longest. The JavaScript computed in f64 and never met them; each gradient also carries its L2
    term (~1e-5), so nothing measurable is lost.
  - **The bag's held-out logits are AVERAGED, as the shipped head is.** The JavaScript summed a bag's
    members there, so the temperature was fitted on logits three times too large and the head the
    server read came out that much too diffident — its good calls fell under the 0.45 gate. Measured:
    the oracle's T went ~1.2 without a bag and 2.00 with one; the Rust stays at 1.11-1.15 either way.
  Two builds, baseline and SIMD128, computing the SAME bits (the scalar loops keep their partial
  sums where the vector lanes keep theirs; the test trains one head with each and compares weight
  for weight); `build.rs` hashes `src/*.rs` and the test fails on a stale binary, like the analyser.
- **Folds by ARTIST are automatic** whenever most genres have two artists (`health.js#canGroup`,
  `cv::grouped`, `artist_id` on `/genre/labelled`). Two tracks off one album share a production and a mastering chain; with
  plain stratified folds one trains the head and the other then "tests" it, so the score measures
  recognising albums — and the temperature fitted on those easy calls leaves the head over-confident,
  which is what the server gates on. Measured on artists whose own sound outweighs their genre's:
  stratified 0.96-0.98, by artist 0.74-0.83, T 0.60-0.68 against 1.00-1.23. The table then shows
  how many ARTISTS each genre's examples come from; a genre with one cannot be tested on anyone else
  and says so with a recall of zero. `/genre/labelled` is the WHOLE labelled set in one statement:
  it was capped at the 500 newest tags (training silently ignored the rest) and read each row's
  artist and album back lazily (1 022 statements for 510 tags, now 8).
- **Training watches itself, and says so in one verdict** (`lib/genre/health.js`, pinned by
  `test/genrehealth.test.mjs` on trainer runs built to have each fault). BEFORE it trains it removes
  what would bias the head or flatter its score — a genre under 5 tracks (left out, still taggable),
  the same recording tagged twice (`vectorKey`: one copy kept) or tagged two ways (neither), one
  artist over 40% of a genre (its newest tracks kept up to the cap). AFTER, the trainer reports each
  fold's fit on its OWN training rows (`fitBalanced`, `tr_res[10]`) and every row's held-out logits
  (`tr_held`): the gap between the two is memorising (measured: labels unrelated to the audio read
  1.00 trained / 0.21 held out), the stratified-minus-by-artist score is the artist bias (1.00 /
  0.18 on genres that are really artists), and a label the held-out head confidently puts elsewhere
  is offered for review (*Revoir ces titres* runs them through the tagger with their tag shown).
  `assess` turns it into good / à surveiller / peu fiable and at most three remarks with what to do;
  the tables are under *Détails*. The mode is **Automatique**: the linear head, and a 256-wide
  network only with ten tracks a genre and kept only on two points of held-out gain. A "peu fiable"
  model asks before it is sent; `metrics.health` (level + causes) is stored with it.
- The linear trainer's **random projection is decided by the score**, not assumed: it is free on
  clustered data (1.000 at 4× the speed) and costly on marginal data, so it trains projected and
  re-runs at full width when balanced accuracy comes back under 0.8. The deep trainer keeps the same
  code path but defaults it OFF — measured, projecting to 384 cost ten points (0.890 against 0.998)
  to save five seconds, and five seconds is not worth ten points on the one path that exists
  *because* the accuracy was not enough.
- **A stored head reaches the WHOLE library, without a re-measure** (`analysis.reapply_head`,
  `webui/genre.py#start_relabel`, `/genre/relabel`). A verdict used to be frozen at the moment a
  track was measured, so a model trained today reached only what was archived after it — the rest
  took *Reclasser tout*, hours of ffmpeg for an answer that needs none of it. Every input of the
  decision is stored (the measures `classify` reads are in the row's data, the vector is the
  sidecar, the tag is a row), so storing or disabling a head re-decides every verdict from those
  (`redecide`, one decision function `_decide_style` shared with the analysis) on a worker, resumed
  on boot when the library was last re-decided under another head (`relabel_if_stale`, Meta
  `genre_relabeled`). `genre.predict` runs on numpy when it is there (it comes with the extractor):
  a two-layer head is 60.7 ms a track in plain Python and 0.36 ms in numpy (a linear one 2.6 → 0.10),
  the same logits to 1e-15. A tag
  set or removed re-decides its row at once — a removed tag used to leave the row naming the tag's
  genre with the source "tag", served as somebody's choice by nobody. And a head the server cannot
  read back no longer switches the working one off on the way (it was retired before the check).
  `redecide` writes only the verdict's own columns (`style`, `style_confidence`, `archetype`,
  `data`, `decided_head`), and only if the row was not re-measured meanwhile: a whole-row save put
  an older measure (version, bpm…) back. `genre.active_head` keeps "no head" and "a head that will
  not parse" for its 5 s too (`_CACHE_TTL`): re-asked on every track, an unusable head was decoded,
  and logged with its traceback, once per prediction (50 decodes and 50 queries → 1 and 1).
- **The DEVICES are told** (`analysis.verdict_generation`, `gen` on `/api/analyses`,
  `lib/analysis.js`): the player keeps verdicts in localStorage and never re-asked one it had, so a
  re-decided library never reached a phone. A re-application that changed anything bumps the
  generation, and a device drops everything it kept the moment an answer carries a new one; any
  kept verdict is also asked again after a day.
- **When the head hesitates between SIBLINGS, it serves their family** (`genre.decide`). Rawstyle
  0.45 / Rawphase 0.40 is 85% sure the track is raw and unsure only which raw; the label gate
  (margin < 0.12) sent it to the heuristic, the weakest of the three sources. The studio ships each
  label's family with the model (`metrics.families`, from `style.js#genreOf`); the server sums the
  probabilities per family and serves the family id under the same gate (`styleLevel: "family"`).
  A label with no family, or a family the server does not know, votes for nothing.
- **The head can also read how the track is BUILT, and its tempo** (`lib/genre/construction.js`,
  `deezer/construction.py`, `genre.assemble`). The frozen extractor hears timbre well and tempo
  poorly, and Discogs has no Pieep and no Deutscher Krach — what separates those is what the live
  analyser reads kick by kick. A `ConstructionMeter` averages thirteen of its descriptors (`kickF0`,
  `piep`, `tail`, the lead, the buzz, rolls, four on the floor, the kick-shape weights…) over the
  frames where the grid is locked and the level is up (≥ 1900 of them, ~20 s), fed by the PLAYER at
  the smart level (thirteen additions a frame, posted on the next track to
  `POST /api/analysis/<id>/live`) and by the studio's own measurer (`measure.js` + a worker running
  the same `rhythm.wasm` over a decoded Opus 128 copy, for tagged tracks nobody played that way —
  several tracks at once, one worker each, `measureParallelism`: half the cores, two on a 4 GB
  device, never past the server's four background threads).
  Measured through the shipped binary: piep 0.95 on the pieep record against ≤ 0.10 everywhere else;
  kick pitch 63 Hz on techno against 173-175 on uptempo and Krach; four on the floor 0.90-0.95 on
  every 4/4 record against 0.33 on dnb. The summary is a `<track>.live.json` beside the audio,
  clamped, merged as a frame-weighted mean whose post weight (`MAX_FRAMES_PER_POST`) and stored
  weight (`MAX_WEIGHT`) are capped — once two plays are in, no post moves it more than a third of
  the way — and only for a track the caller may read and that is archived. The head's input is the
  embedding, then `log2(bpm/120)` and the thirteen, each standardised on the training set, clipped
  to ±4 and scaled by **0.3** (measured on genres that differ only by tempo and piep: 0.1 learns
  them partly, 1.0 starts trading the embedding's genres for noise), then ONE flag for "no summary".
  The studio decides whether to use them at all: a quick linear head with and without, same folds
  and seed, kept only on a gain of a point. The layout ships as `metrics.inputs` and the server
  rebuilds it number for number — a shared literal in `construction.test.mjs` and `test_webui.py`
  holds the two to it, and `PUT /genre/model` refuses inputs that do not add up to the head's width.
  A summary arriving re-decides its row at once; the candidate scan JOINS the served tempo.
- **The CSP had to be widened by exactly one token.** `script-src 'self' 'wasm-unsafe-eval'` permits
  WebAssembly compilation and nothing else — not `eval()`, not `new Function`, not inline script.
  Without it `WebAssembly.instantiate` is refused outright and deep training cannot run at all.
- **A model travels as ONE FILE** (`neezer/webui/genreshare.py`, the *Partager le modèle* card on the
  Modèle tab): `/genre/share/export` writes the genres, every label (genre + Deezer id, YouTube id, or
  artist and title for an upload) and the active head; `/genre/share/preview` then `/genre/share/import`
  read one back. The two halves serve different cases: the head serves at once but only where the
  vectors live in the same space (same extractor, a width this server reads — refused at the preview,
  and `genre.store_head` still stores, re-reads and refuses before the working head is retired); the
  labels outlive any extractor and ADD to the receiver's tags — a track already tagged here keeps its
  tag, a track missing here is made from Deezer's record (no download), Deezer unreachable is
  "non récupéré", never a verdict. Everything in the file is someone else's text: bounded, typed,
  colours and archetypes validated, ids checked. `tests/test_genreshare.py`.
- **The untagged library teaches too, but only where it EARNS it** (self-training: `tr_pseudo` in
  `webapp/trainer`, `/genre/pool`, the *Apprendre aussi des titres non étiquetés* box, on by default).
  The studio fetches up to 600 untagged tracks that have a vector (most played first) and appends them
  as class −1. Per fold, the fold's OWN head labels them (never a head that saw the fold's test rows),
  and a second head trains on the fold plus the pool rows it is ≥ 0.9 sure of — at most 3× a genre's
  own examples, each weighing half a tag. That second head ships only if its held-out balanced
  accuracy beats the first by a point; otherwise the first ships, bit for bit (its tasks run before
  any pool fit, same seed, same folds). Untagged rows change nothing when it is off (pinned in Rust
  and in `genre.test.mjs`). Measured on overlapping synthetic genres, scored on rows neither head saw:
  four tags a genre 0.537 → 0.625; eight and more, within a point — hence the gate.
- **One tag per track, admin-only, one model.** A track labelled both frenchcore and uptempo teaches
  the head that the two describe the same sound; a track that genuinely sits between them is better
  left out. And two users disagreeing about what hardtekk is would train the single shared model
  against itself.
- The studio ships the head as base64 float16 (`encodeHead`: `W, b` for a linear head, `W1, b1, W2,
  b2` for an MLP, `W1, b1, W2, b2, W3, b3` for a two-hidden-layer one) and `PUT /api/genre/model`
  **refuses a head it cannot read back** — it stores, re-reads, and deletes the row if the weights
  do not match the labels and dim given. A model stored but unusable would silently do nothing for
  ever.
- Tagging is **confirming, not typing**: every candidate arrives with the vocabulary RANKED FOR IT
  (`scores`: `[label, score, head, proto]`, `deezer/genre.py#rank_scores` — the head's calibrated
  probability blended 3:1 with a softmax over the prototype similarities, so a genre two tracks old
  ranks before any head knows it; `lib/genre/rank.js` orders the rest by use in the library, never by
  name). The nine best are big buttons on `1`…`9`, `↵` takes the first, `/` searches every genre
  (accents folded, rank kept inside each tier), recent genres sit one tap away, `z` undoes the last
  label, and `GET /genre/track/<id>` gives the tag sheet the same ranking for one track (it used to
  read the whole labelled set to find one row). The candidates come ordered by play count (the labels
  that matter are on the music this library actually plays), `→` skips, `espace` previews, and the
  preview jumps a third of the way into the track — nobody judges a genre from the intro. The
  preview carries a **seek bar that follows the element's own clock**, so it stays true to whatever
  the stream/transcode pipeline is actually delivering: its length falls back to the candidate's
  known duration when the stream reports none, and a seek on a not-yet-seekable source is chased
  and landed as soon as the buffer allows rather than being dropped. The preview shares the
  player's volume, with its own slider. The button is in Réglages → Animations → Analyse rythmique.
- **A genre's prototype is kept, and only the genre that changed is reread** (`deezer/prototypes.py`: memory,
  then `genre-prototypes.json` in the models directory; a genre is keyed by its tracks' id, embedding version
  and path). A request reads at most 64 vectors itself and leaves the rest to a thread (`wait=False`): the
  panel of the playing track answers at once without the prototypes' share rather than late with it. Every
  opening used to reread every tagged track's vector: 1 500 tagged tracks, 1 571 ms then 884 ms at each
  opening; now 31 ms then 8 ms, and 153 ms (8 vectors) after a tag.
- **Tagging is reachable from wherever the track is.** The studio is for a tagging pass; the other
  moment is noticing a wrong genre while listening or scrolling a list, so an admin also gets
  *Étiqueter le genre…* in any track's three-dot menu (`actions.buildTrackMenu` → `openGenreTag`),
  opening the same global sheet over the current screen, plus the quiet tag button in both
  now-playing views.
- **A whole album, playlist or artist is tagged after a REVIEW** (`components/GenreBulkSheet.svelte`,
  loaded on first use; `/genre/bulk/preview` then `/genre/bulk`). A Frenchcore album is Frenchcore
  nearly always, and "nearly" — the intro, the collab, the closing ballad — is exactly what a blind
  bulk tag would teach the head to confuse. The preview says per track what it already wears
  (another tag is a disagreement) and what the head thinks: a disagreement only past the analysis's
  own gate AND for a tag the head knows (a head that never learnt Hardtekk is confidently something
  else on every Hardtekk track), compared at family level when the head is only sure of the family.
  Disagreements come unticked; only the listed tracks are tagged (an artist scope previews every
  library row of that artist but is never APPLIED by scope), one tag per track, in one transaction;
  the verdicts are re-decided on a worker and the devices told through the generation. Tracks not in
  the library are counted, not created — favouriting the album archives them. Statement counts are
  pinned: the tracks, their tags and the head, not a query per row.
- **Each genre can open a short list of its textbook recordings** (`deezer/references.py`,
  `/genre/references`, the disc button on a row of the *Genres* tab), because a genre's first eight
  examples are the hardest to find in a library nobody sorted by genre. The curated list's rule is
  that **nothing in it is a guess**: a pair is there only if that recording exists under that artist
  and the genre's literature names it. The scenes with no sourced list at all (Pieep, Hardtekk,
  Zaag, Uptempo) have NO track list — a test says so — and a few scenes list their established
  artists instead, as links to artist pages where bulk tagging (with its review) takes over.
  **The sub-genre lists are the other half** (`deezer/subgenre_tracks.py`, merged into
  `REFERENCES`): ~120 sub-genres, ~1 090 pairs, hand-written from published essentials, DJ
  tracklists, forum threads (Psynews) and, for Deutscher Krach, the scene's own label's release list
  — each group names its sources and says when it is under ten. They are NOT a canon: no artist is
  filed under a genre from its titles alone (Dr Donk's Bandcamp was, under Zaag, and it was wrong).
  **They are the DEFAULT sounds** (`webui/genre.py#start_sounds_if_due`, `/genre/sounds`): on the
  first admin visit after the lists change, each pair Deezer carries is imported and tagged with its
  sub-genre unless the track already wears a tag — one tag per track, so a sound somebody chose is
  never overwritten — then re-decided in one pass like a bulk tag. Nothing is downloaded (a tagged
  row is archived when played or by the labelled backfill); five Deezer failures in a row stop the
  run, unrecorded, retried after ten minutes. The run yields between pairs (`quiet_wait`) and starts nothing under `app.testing`; the studio screen does not show it yet (`GET /genre/sounds` has no caller in the SPA — to do). The user tags more on top. Every pair is looked up on Deezer when shown and offered
  only if the artist AND the title match (`references.match`: accents and punctuation folded, the
  title at a word start, a live take or a remix only when nothing else is there, never a cover); a
  pair Deezer does not carry reads "introuvable", never whatever the search returned. Answers are
  kept a day; an unreachable Deezer returns the list unchecked and caches nothing. Importing one
  (`/genre/references/import`) makes the row from Deezer's record, tags it and queues the archive,
  which is where it gets the vector that makes it a training example.
- **The genre chip reads the SERVED verdict** (`webapp/src/lib/trackverdict.js`). It used to read
  the live classifier only, so it needed the analysis engine running, the `smart` scene selected AND
  the classifier past its confidence floor. The served genre is the genre now (the analyser pins it),
  and the only one: a track the server has no genre for shows none.

**Genre hierarchy (multi-provider lot O)** (`neezer/genretree.py`, `neezer/deezer/genre_tree.py`,
`webui/genre.py` `/genre/tree*`, `webapp/src/lib/genretree.js`, `components/GenreTree.svelte`, the *Arbre* tab of
the studio). Genres form a DAG: `genre_parent` (weighted multi-parent edges, 1 = outright sub-genre) and `genre_alias`
(schema `20261021`). The engine's *family* is the nearest ancestor that is a `FAMILIES` label. The tree is cached
in the process, rechecked against `Meta genre_tree_v` (30 s TTL); a server whose tree was never seeded answers from a
VIRTUAL tree built from the default data, so verdicts are identical on an upgraded server until the admin edits it
(`seed_tree`, run on the admin's first look, also creates the shelves as tags; the vocabulary seed alone writes no
tree). `genre.decide` climbs ancestors (level `ancestor`, roots excluded) when the head hesitates; `rank_scores(last=)`
lifts the last pick's parent and siblings. Every write bumps the version, tells the devices and relabels only if a
head is active; the undo log is compact per-key `Meta` rows (256-char limit). The SPA mirrors the tree
(`refreshTree` on a verdict-generation change) and `genreOf`/`skinId` fall back to the nearest known ancestor.
**The analysis stores FAMILY IDS** (`dnb`, `jazz`, `hiphop`…, 20 of them differ from their label), so `Tree.node` resolves every engine family id to its label
(`FAMILY_LABEL` as aliases): before, those verdicts were "unknown" to every tree distance — a drum & bass title was unrelated to drum & bass in the
Flow's genre candidates (`tests/test_discover.py::FamilyIdsTestCase`).
`tests/test_multi_o.py` pins statement counts and the unchanged verdicts; `node test/genretree/run.mjs` is the bench.

**One person, one profile — and the Explorer's parent styles.** The shared `Track.play_count` counts every
account, so it now completes ONLY the admin's profile, and only until that account has 200 events of its own
(`discover.LEGACY_UNTIL`), and never a guest's private upload (the shared rows plus the admin's own files); a guest
used to inherit the whole house's taste from it. Measured on a synthetic
3 000-track library with three accounts: a fresh account had 400 rows of somebody else's play counts in its
taste before the fix, 0 after; the admin's upgraded server keeps the documented fallback (8 statements, 13 ms).
Inside the profile a finished listen weighs 1, a neutral change (30 s to half the track, or 4 min) 0.5, a skip
nothing, and a star +2.5 (album +3, artist +5) — explicit taste beats implicit.
`profile` keeps the RAW style weights beside the lifted `genres` (`Taste.style_stats`, filled by the same one
analysis statement), so a leaf can be carried to a parent without counting its lifted ancestors twice.
`discover.parent_styles` merges a leaf into its nearest meaningful parent — two children or more, an engine
family, or a root; a one-child chain of plain labels climbs to the first real shelf or the family — ranks the
merged weight, and reports `tracks`,
normalised `weight`, weighted mean `confidence`, `leaf`/`children`, `parent`, `family`, plus the whole `scale`,
the share of weighted titles with a served verdict and the share the tree does not know. Measured on the same
library, Bob (real history, 3 stars, 20 skips, 10 neutral): 15 raw nodes → 14 parents, 45.4 % of the known raw
weight changed node, stars 36.6 % of his profile weight; KNOWN leaves in the top 10: 2/10 before, 0/10 after
(his unknown "Freeform" style stays, explicitly marked `leaf`); 1.6–3.9 KB JSON,
0 statements when the 120 s profile is warm. A leaf is never served: Boogie → Disco/funk, Frenchcore → Hardcore.
An account with no history gets `styles: []`, `source: "none"`; history with no verdict gets `source:
"unanalysed"` — the library's styles are never passed off as the person's taste.

**The Explorer's per-style discovery** (`neezer/deezer/explorer.discover_style`,
`neezer/webui/explorer.py`, `GET|POST /api/explorer/discover`). For one parent style and a level 1–5 it reads at
most TWO playlists named after the style and measures EIGHT 30 s previews with `analysis.analyze_file`,
**two at a time, for the person waiting in front of it**: each step yields to a tapped title
(`workload.quiet_wait`, 5 s at most) on a reniced worker, and nothing else. It used to sit behind the
background `Throttle` (20 s without anyone listening, load ≤ 0.8, 1.5 s between calls), so with music playing it
NEVER started: measured on the same box, 90 s with no title before, the first ones at 17 s and the end at 73-88 s
since (load average 14; 2 CPU s per preview), the next level of the same style at once. A preview already
measured is a `Discovery` row and is never fetched or measured again (`HEARD`: kept for the next question, not
offered by the Flow). **What is known answers first**: titles already found or in the library for that style are
in the POST's own answer (`known: true`, playable), each poll adds the playlists as they are verified with
`progress {done, total}`, `DELETE` stops the sweep when nobody else waits for it. The provider away: the known
lists and `offline: true`. The tree distance / confidence ladder, measured against the
shipped tree (child 0.10, sibling 0.20, cousin 0.30): 1 → (0.10, 0.60), 2 → (0.15, 0.58), 3 → (0.20, 0.55),
4 → (0.20, 0.50), 5 → (0.25, 0.45). A low level accepts only the shelf itself; level 5 reaches a sibling
(Gabber for Frenchcore) but the 0.25 ceiling still refuses the cousin (Hardstyle, 0.30). A preview that cannot
be fetched or measured is skipped, never a verdict; the provider unreachable with nothing known answers `state: "ready"` with
`playlists: []` and `error: "provider"` (never a 500, never a verdict about the style). The work never runs in
the request: the first POST answers `pending` and starts one worker, the screen polls every second, and the ready
answer is kept 24 h in `Meta` (a provider failure only 60 s) as numbered chunks beside a pointer row — the
table's key is 32 characters and its value 256, so `explorer_style:<blake2b8 of the folded style>:<level>` names
it. A restart still answers from that cache.
**A poll never starts work and never spends the budget.** `GET /api/explorer/discover` answers `idle` when no
cache and no worker exist, `pending` while one runs, `ready` when cached; only a POST starts, and only a POST
that actually starts a worker spends the person's budget (6 starts / 10 min, 30 / h): over it, `429` with a
seconds `Retry-After`; with both workers busy, `503` and `Retry-After: 5` (never a `pending` nobody works on).
A POST body over 8 KiB is refused `413` before it is parsed. Each cache write drops expired groups and orphan
chunks and caps the cache at 512 groups, so a busy screen cannot grow the 256-char `Meta` rows without bound.

## Energy: the descriptors on a fixed scale (`neezer/energy.py`)

The Flow's energy notch and the mood mixes read the stored descriptors, never the audio. **Fixed
physical anchors, never a rank in the library**: LUFS -24..-7, entropy 0.10..0.70, trusted tempo
70..175, `pulse` 0.10..0.60, centroid 700..3 200 Hz, LRA 14..4 (weights 0.25/0.25/0.20/0.10/0.12/0.08).
Measured on the rendered records (`tools/tempo_eval.py --render`, then `_spectral` + `_measure_tempo`;
the dance ones also through a club limiter): piano 0.13, ambient pad 0.16, low-passed lo-fi 0.13 (0.36
mastered), house 0.71, techno 0.73, hardstyle 0.72, gabber 0.97. A file the analysis went through with
NO beat (the attack gate) is calm evidence (tempo and pulse 0), not a missing measure. The renders are
UNMASTERED (techno -16 LUFS, LRA 17): their energy alone does not separate dance from lo-fi (techno 0.50),
which is why "heavy" (trusted beat >= 115 with `pulse` >= 0.3, or loud with a beat >= 95, or archetype
`hard`) is a separate gate. A change here needs no `ANALYSIS_VERSION` bump: nothing is re-measured.

## Library maintenance: stamped versions, a nightly window, zero impact

**Every stage of a track's analysis carries the generation that produced it**
(`TrackAnalysis.version` = `ANALYSIS_VERSION`, `embed_version` = `EMBED_VERSION` when the stored
vector is the current layout, `decided_head` = the genre head the verdict was last decided under,
"none" for no head). `webui/analysis.plan()` answers "what is out of date, and at which step" with
SQL counts only (never a file read) — `unmeasured`, `stale_measure`, `stale_embed`, `stale_decide`,
`todo` (distinct tracks), `current` — served at `GET /api/analysis/plan` with the schedule. Rows
written before the stamps (0 / NULL) are stamped by the first pass that finds them current
(`backfill_embeddings`, `redecide`), so they cost no ffmpeg. When the model changes only the LAST
stage re-runs (`reapply_head`, no audio); when the measure changes, the whole track.

**One entry point, `webui/analysis.start_job`**, is what the button, the boot resume and the nightly
window all go through, so they cannot disagree. The job runs the stages in order of cost — measure,
embed, re-decide (`start_relabel`) — each resumable (checkpoint) and each unit gated by a
`workload.Throttle`:

- **The gate (`Throttle.wait`)** blocks while a download a person waits on is running
  (`foreground_busy`), while audio was requested in the last 45 s (`touch_listening`, set by a
  `before_request` hook on `/api/stream/*` and `/rest/stream|download`, prefetches excluded), or
  while the 1-minute load per core is above the mode's ceiling. It is checked BEFORE each unit, so
  at most one 3 s ffmpeg is in flight when somebody presses play. Tracks that are already current
  never touch the gate (a scan of a finished library is not slowed).
- **The duty cycle (`Throttle.spent`)** rests `elapsed × (1/duty − 1)` after each unit. `night`
  (scheduled window) is duty 0.9, load ceiling 0.75, workers auto; `now` (the button, mid-day) is
  duty 0.5, load ceiling 0.6, at most 2 workers.
- **CPU and disk**: `renice` now also puts the thread in the idle I/O class (`ionice_idle`,
  ioprio syscall; x86_64/aarch64 only, silent elsewhere) — ffmpeg children inherit both.
- **Stopping is clean**: `POST /api/analysis/backfill/stop` (or the window closing) makes the gate
  return False; the walk leaves WITHOUT writing the checkpoint for the page in hand, so the next run
  re-walks that page (finished tracks are current and skipped).
- **The nightly window** (`schedule_loop`, Meta `analysis_schedule`, `PUT /api/analysis/schedule`,
  default 03:00 for 6 h, enabled; any `HH:MM`, 1 to 23 h, a free field and a slider since a row of
  buttons could not say 02:40): once per window-day, polled each minute so a settings change
  applies at once and a restart inside the window joins it. A window that crosses midnight belongs to
  the day it opened on. The analysis does nothing when `plan().todo` is 0.
- **The window carries three jobs, none has a button** (`webui/nightly.py`, one thread beside the
  analysis): the files' upgrade (`deezer/diskmigrate.py`), then the MusicBrainz facts
  (`enrich/backfill.py`), one after the other so they never compete. The buttons were pressed by
  nobody, and the two boot resumes ran in the middle of the day. They share one `Throttle`, asked
  before EACH row (`libjob.LibraryJob(throttle=)`), so a listener or the end of the window stops them
  at the row in hand and the checkpoint is that row: the next night goes on from there.
- **A job with nothing to do costs one statement.** The files: `disk_migrate_done` (Meta) holds the
  format, the date and the last counts, and `due()` is false until the format moves, or 30 days when
  files failed. MusicBrainz: `_due()` selects only rows never asked or past their retry date. Five
  unreachable answers in a row end that night's pass, with its cause, and mark no track (a failure
  to reach a provider is not a verdict). 1 request/s and the generic `User-Agent` are `enrich/http.py`'s.
- The same tick retires expired LAN keys once a day, window on or off ([lan-nodes.md](lan-nodes.md)).
- `POST /api/enrich/backfill` and `/api/archive/migrate` stay for the apps already installed.

## Analysis on the client PC (WASM)

The goal: measure, embed and classify on the admin's PC (a Rust/WASM core, Opus 64 k in Range blocks, resumable, each result
pushed to the server as it lands, the SERVER classifying from the stored measures so tags, the head and the rules stay in one
place).

**How it runs (Réglages > Genres > Bibliothèque, "Où analyser: Serveur | Cet ordinateur").** `Meta.analysis_where` picks who
measures; on "client" the server's own pass skips the measure stage. `lib/analysis/runner.js` asks `/api/analysis/todo` (20 per
page, `next` cursor, so a run cut anywhere resumes with exactly what is unsent), downloads each ORIGINAL FLAC in 4 MB Range blocks
(`download.js`: `X-NS-Background`, 503/429 waited out with `Retry-After`, a block whose `Content-Range` is not the one asked is
retried, never stitched), decodes it at the file's own rate (`decode.js`: Opus-range shifts measured, see above), measures it in a
Worker (`worker.js`, `measure.js` over the wasm: spectral + loudness, bass attacks, tracker on 44.1 kHz mono) and POSTs the numbers
to `/api/analysis/<id>/measures`; each track is stored the moment it is sent. One lane, so the PC stays the person's own. A 409
(`version`) stops the run: the page was built for another measure. Failures keep their cause per track (`JobFailures`). Silence
is a named failure ("no spectral frames"), never invented numbers. The vector is described in the next paragraph.
**Every URL this path fetches is our own server's, and `lib/analysis/ownurl.js` (`ownUrl`) is what makes that true**: the
stream (`/api/stream/…`) and the extractor route arrive in payloads and in Worker messages, so each is resolved against the
page and confined to its origin before any `fetch` — a value can never move the request, nor the `credentials: "include"` it
carries, to another host. `ownUrl` returns `origin + pathname + search`, not the parsed `href`: a pathname starts with one
slash, so the result cannot become `//host` or `user@host`, and that shape is also the one CodeQL's
`js/client-side-request-forgery` accepts (an origin comparison alone is not a sanitizer for that query — keeping `href`
here reopens the alert). `webapp/test/clientanalysis.test.mjs` pins the refusal on a foreign host and on
`http://localhost:1@evil.test/` (a URL that reads as ours and means another host). `loadMeasure`
takes the core's BYTES and `loadMeasureAt` is the only thing that fetches it, so a file a test (or
a page) holds never reaches a network call — that split is what closes CodeQL
`js/file-access-to-http` on the old one-argument form.
`measure.wasm` is NOT committed (gitignored): `.github/workflows/webapp.yaml` and the Dockerfile build it from `webapp/measure`; locally run `node measure/build.mjs`.
Tests: `webapp/test/clientanalysis.test.mjs` (real wasm on a 150 BPM kick, mock server for the blocks, runner ledger/stop/409).

**The numbers are the server's, so no re-measure and no recalibration are needed.** `analysis._spectral` takes its descriptors from
ffmpeg's `aspectralstats` on the SOURCE signal (its own rate, every channel, pooled). Recovered frame by frame, then checked on 99 real
tracks of the owner's library (`neezer-cli deezer measure-compare`, 90 s each; median relative error of own vs ffmpeg: centroid
1e-4, spread 7e-5, rolloff 0, flux 2e-4):
- framing: 2048-sample symmetric Hann window, hop 1024, the first frame half silence; `m = |rfft|/2048` over the first 1024 bins
  (Nyquist excluded), `f[k] = k·rate/2048`;
- centroid, spread, skewness, kurtosis, mean, crest, **rolloff** (`f[first k where cumsum(m) >= 0.85·Σm]`) and **flux**
  (`‖m − m_prev‖₂`, first frame against zeros) match to rounding;
- **entropy is `−Σ m·log2(m) / log2(1024)` over the RAW magnitudes** (not a probability entropy: it exceeds 1 on loud broadband frames,
  1.87 seen). Every definition built on `m/Σm` failed for a week of attempts; the unnormalised one matches frame by frame to 2e-5;
- **flatness** (`exp(mean ln m)/mean m`) matches (median ratio 0.99, worst 0.80 over the 99 tracks) except on band-limited LOSSY
  material (mp3/ogg cut at 16 kHz, 3-6x): the quietest bins are float32 rounding noise inside ffmpeg, which no other FFT reproduces.
  No fixed floor fitted across files (the best varies 1e-7..1e-9 by file); not worth chasing, the rules' fuzzy bands are wider.
- a few tracks differ by up to ~4-10% on centroid/flux (speech with silences, some game music): not understood, harmless.
- the library holds audiobooks, and the heuristic classifies speech as frenchcore / pieep / hardstyle (ffmpeg entropy ~0.15 on
  them). Not this work's concern, but a "speech" family would remove a source of noise from genre statistics.

## What is built (`webapp/measure`, `src/lib/measure/measure.wasm`, `npm run wasm`)

No-dependency Rust, like `trainer`: `fft.rs`, `spectral.rs` (the descriptors above), `loudness.rs` (BS.1770 K-weighting re-derived per rate,
400 ms blocks, gates, LRA from 3 s windows; **LUFS within 0.1 of ffmpeg's `ebur128`, LRA within 0.1–0.8 LU** over 12 real files — ffmpeg bins the
range on a 0.1 LU histogram, this uses exact percentiles; channels weighted as `ebur128` does, LFE 0 and surround 1.41 in FLAC's
channel orders: a 5.1 file read -12.13 against ffmpeg's -11.08, now -11.08). The low band keeps one f64 buffer and `ms_begin` frees
before it allocates: peak wasm memory on 6 min of 44.1 kHz stereo 367 → 246 MB, every output identical to the bit. WASM surface: `ms_begin/ms_channel/ms_run/ms_out`, `ms_src_hash` (a stale binary
fails `test/measure.test.mjs`). `deezer/measure.py` is the numpy twin (float32 FFT, like ffmpeg); `tests/test_measure.py` pins numpy against
ffmpeg and, when a native build exists (`cd webapp/measure && cargo build --release --example measure`), Rust against numpy (<= 1e-4).
**Before a lossless file stops going through ffmpeg's filters**, `neezer-cli deezer measure-verdicts` answers on the
owner's library: 40 lossless titles and 10 lossy as a control (their flatness reads lower, so they stay with ffmpeg),
each measured both ways, then the FINAL verdicts, the rules' own and the gains compared. The engine refuses its writes
(`db.open_read_only`: no table, no migration), it runs at nice 19, waits while a play began less than 60 s ago, and
stops after 15 minutes. `measure.Meter` is the streamed twin: memory for two seconds of audio, same bits as `measure`.
`neezer-cli deezer measure-compare [--style X]` writes the paired ffmpeg/own descriptors (the image has ffmpeg alone: the rate and channels are read
from its banner, `analysis.probe_audio`).

**The beat tracker is ported** (`webapp/measure/src/tempo.rs`, from `deezer/beats.py`): same constants, same order of operations,
streamed (`tp_begin` / `tp_chunk` + `tp_push` / `tp_finish` / `tp_out` / `tp_beat`; 44.1 kHz mono f32 in chunks of at most 2^20
samples). **Identical to the server on the 28 arranged records (tempo, octave decision and every beat position) and on 14 real tracks**
(one track differs in 3 of 178 beat positions, same tempo): the numbers are bit-for-bit what `beats.analyse` gives, so the
tempo-eval figures in this file hold for the client. Native: ~0.1-0.4 s for 40 s of audio. `tests/test_measure.py::RustTempoTestCase`
(runs with a native build, `cargo build --release --examples` in `webapp/measure`) and `test/measure.test.mjs` (the wasm) pin it.
**The onsets carry no angle**: the prediction |X_{n-1}|·e^{j(2φ_{n-1}−φ_{n-2})} is |X_{n-1}|·u_{n-1}²·conj(u_{n-2}) with
u = X/|X|, the complex-domain form of Bello et al. 2004 and Dixon 2006. `atan2` and `cos` were most of the cost: 604 →
259 ms in numpy and 805 → 262 ms in the crate for 4 minutes, within 1e-11 of the phases.
Because the two are pinned to each other, a fix to the tracker lands in `beats.py`, `tempo.rs` AND `server/native/src/onsets.rs` (the onsets) in one change.

**The extractor's front-end and aggregation are ported** (`webapp/measure/src/mel.rs`, from `embedding.py`: `patch_offsets`, the Slaney mel
filterbank, `_log_mel_patches`, `patch_loudness`, `loud_half`, `_aggregate`). Against numpy on 8 real tracks (up to 60 patches each): offsets
identical, log-mel max |diff| 1e-6 (on values up to 6.5), levels 4e-6, the stored 3840-vector 1.5e-8 — float16 storage resolution is 1e-3, so
the client's vector is the server's. Page-side protocol: `mel_plan(n)` (how many patches, 0 when too short/long), `mel_offset(k)`,
`mel_segment(k)` (fill 33024 samples), `mel_run()`, `mel_patches()` (count x 128 x 96 -> the network), `mel_rows()` (write count x 1280 back),
`mel_aggregate()` (3840 floats). Only the 60 patches' samples are copied in, so wasm memory is ~10 MB whatever the track's length.
`RustMelTestCase` pins it (native build of `examples/mel`).

**The server's side is in** (`webui/analysis.py`, `analysis.analyze_from_client`, `gate_tempo`, `_store_verdict`): the server's own pass and a client's
measures now meet in ONE function, `_store_verdict` (reconcile the tracked tempo with Deezer's figure, decide the style by tag / head / rules,
store the row), so a client only ever sends numbers and the decision stays the server's. `GET /api/analysis/todo` (admin; `after` / `limit` <= 20
/ `force`) lists archived tracks with no current verdict in ONE statement, each with the file's own rate and channels (probed once), the original
FLAC's URL and the server's read caps (`spectral_seconds` 600, `tempo_seconds` 1200); `POST /api/analysis/<row uuid>/measures` takes
`{version, spectral{...}, tempo{bpm, confidence, salience, alternation, attacks, grid} | null, force?}`, refuses another `ANALYSIS_VERSION` (409),
range-checks every number (400), and applies `_measure_tempo`'s gates (attacks/min >= 40, salience >= 1.12, 55-300 BPM) to the tracker's output;
`PUT /api/analysis/where` ("server" | "client", `plan().where`) says who measures the library: in "client" the server's job skips the measure
stage and keeps the embeddings and the re-deciding. The first-play measure of a fresh archive stays the server's (a listener waits on it). The
download is the ORIGINAL FLAC, not an Opus transcode: measured on 14 files, an Opus transcode (64 to 256 kbit/s alike) moves the centroid ~2-3 %,
the spread 3-6 %, flatness ~50 % and flips the tempo's octave or value on ~4 of 14 files.
`tests/test_client_ingest.py` pins the endpoints, the gates and the setting.

**The vector on the client (onnxruntime-web 1.22, `lib/analysis/embed.js`).** The operator's own `.onnx` (never vendored, licence non-commercial and
no-derivatives) is served UNMODIFIED to the admin only (`GET /api/analysis/extractor/model`, Range-capable, `Cache-Control: private`); the Worker
fetches it in the same background Range blocks, builds one onnxruntime-web session (1 thread, wasm backend) and keeps it for the run. The page decodes the
track to 16 kHz mono (the server's `ffmpeg -ac 1 -ar 16000`), the Rust core makes the patches, the network runs `BATCH` = 8 patches at a time (peak memory
grows with the batch), the core aggregates the 3840-vector and `encodeVector` packs it as the sidecar's own half floats (checked bit for bit against
`struct.pack("<e")`). `todo?embed=1` also lists tracks whose only lag is the vector and tells each what it `need`s (`measure`, `embed`), plus
`extractor {url, version, dim}`: **a model change redoes only the vector** (no decode of the measures, one `POST /api/analysis/<id>/embedding`, then
`store_client_embedding` writes the sidecar, stamps `embed_version` and re-decides the style from it, no audio read). Both the measures POST and this one validate
the vector (version, base64, EMBED_DIM halves, finite) and answer 409 only for a wrong version (422 for "measure first": a 409 stops a client run). A
failed network never loses the measures: they are POSTed first and the failure is reported as "empreinte : <cause>". `plan.extractor` is true in client mode
as soon as a model file exists, so the studio counts the step even where the server has no onnxruntime. Measured: chain on a tiny ONNX with the extractor's
shapes, 4.7e-7 from the hand-computed vector; in headless Chromium on 3 real FLACs (44.1/48 kHz, mono/stereo) the browser reads 174/128/150 BPM exactly,
the vectors are stored (7680-byte sidecars) and a simulated model change sends 3 vectors and 0 measures. The runtime (`ort-wasm-simd-threaded.{wasm,mjs}`,
11 MB) is a build artefact fetched on the first run and left OUT of the service worker's staged list (`vite.config.js`), so no phone downloads it.
Not verified: the vector of the REAL extractor against the server's (the browser resamples to 16 kHz, ffmpeg's swr is not the same filter: compare both vectors
on real tracks with the operator's model before trusting a mixed library; the cosine between them is the number to write here).

## Model accuracy: what was tried, what remains, what never to do

The extractor (`discogs-effnet-bsdynamic-1.onnx`, MusiCNN) is frozen and will never be retrained;
only the small head on top is learned, from a few hundred hand-tagged tracks. Every accuracy idea is
therefore either a better **vector** (extraction) or a better **use** of it (aggregation,
calibration, training). The long survey is gone; this is the part a future change must not lose.

**Settled, and not to be undone casually:**
- **Calibration by temperature** (`fitTemperature`, validation folds only) makes confidence
  comparable across tracks, which is what lets `MODEL_MIN_CONFIDENCE`, the margin gate and active
  learning mean the same thing everywhere. Dividing all logits by one scalar cannot change the
  argmax, so it is free; measured on the trainer, a bag's held-out logits must be AVERAGED, not
  summed, or T inflates (~1.2 → 2.00) and the served head turns diffident.
- **The stored vector is mean + standard deviation of the patches (2×1280), each L2-normalised.**
  That dimension is the sidecar format version: a v3 (attention pooling, concatenated layers) means
  re-extracting the whole library, so it is a project, not a tweak.
- **Active learning**: candidates can be sorted by uncertainty (smallest top−second margin) instead
  of play count, with a random reserve so the tagger does not loop on the same borderline cluster.
  `plays` stays the default because tagging what you actually listen to is a product choice; the
  studio exposes the choice.
- **Nearest class mean** (cosine to each genre's mean vector, L2-normalised before averaging) is a
  second opinion in the studio, never the decision: no minimum number of examples, incremental, but
  no calibrated confidence. It must never compare vectors of different widths (v1 1280 vs v2 2560):
  a mismatched track gets no opinion, not a false one.
- **Bagging** averages the *weights* of several heads rather than their probabilities: same variance
  reduction, same model format, one head sent to the server.
- **Confusion pairs** are derived from the confusion matrix at training time and shown as a question
  (“same sound or same name?”), not as an automatic second classifier.
- **Self-training** is on by default but gated: only untagged tracks whose fold-local head is ≥ 0.9
  sure, at most 3× a genre's own examples, half weight, and the second head ships only if it beats
  the first by a point on held-out data. Four tags a genre: 0.537 → 0.625; eight and more: no gain.
- **One tag per track, admin-only, one shared model**; multi-label is an explicit non-goal (a track
  tagged both frenchcore and uptempo teaches the head that they are the same sound).
- **Do not fine-tune the extractor.** A few hundred examples against a model trained on millions
  degrades what it knows; the literature is unambiguous and `deezer/embedding.py` already says so.
  Do not add depth or width to the deep head either: `hidden2` exists for the boundaries a plane
  cannot separate, and 0 is the right default.

**Open, in rough order of value per effort:**
- **Pseudo-labelling** — self-training is the gated version already shipped; a full teacher/student
  pass is the next step, and only after the active-learning loop has been measured on a real library.
- **Attention pooling** and **concatenated intermediate layers** — both need a sidecar v3 and a full
  re-extraction; attention is the better documented of the two for this extractor. Do them together.
- **A second extractor (MERT) or a fusion of extractors** — the highest ceiling and the highest cost;
  only if the cheaper levers plateau.
- **Domain adaptation / pitch-shift augmentation** — no domain shift on a local library of clean
  files; reasoned as no gain here, so not pursued.
- **A hierarchical second classifier** — the audit (confusion pairs) is done and free; the second
  head adds a model format for a moderate gain, so it waits.

Sources, kept so a future change does not re-litigate them from memory: Guo et al. 2017 (temperature
scaling); Li et al. 2023 (MERT); *Music auto-tagging in the long tail* (2024, VGGish/OpenL3/PaSST
fusion); Won et al. 2019 (`musicnn`); Kim et al. 2017 (multi-level aggregation); *Audio Embeddings as
Teachers* (2023); the Essentia discogs-effnet docs; Weng, *Learning with not Enough Data Part 2*
(active learning); the ISMIR tutorial *Music Classification: Beyond Supervised Learning*; *Music
Genre Classification: A Semi-supervised Approach*; *A Hierarchical Approach To Automatic Musical
Genre Classification*; *Transfer learning for music classification and regression tasks*.

## The phone's side of a verdict

- **A provisional verdict is never the last word.** The published tempo answers with no genre; kept as the title's verdict, it
  hid the measured genre for good on that device. It is polled like a `pending` title (six questions in 72 s, then left alone
  ten and five minutes), so the genre lands on the title that plays (`nowplaying/mod.rs`, `the_genre_follows_a_published_tempo`).
- **A kept verdict names the generation that decided it** (`gen`). For a title in hand the phone asks the generation alone
  (`POST /analyses {ids: []}`, at most every 30 s, at a change of title) and the title itself only when it moved: a tag set on
  another device shows at the next play, with the requests the page makes.
- **Only what the player prints is asked for.** The phone shows genre · BPM for the playing title: it does not prime the queue's
  verdicts, and it sends no live summary (no rhythm analyser runs under native playback).

## What remains

1. Compare the real extractor's vector, browser vs server, on a few real tracks (above).
2. A worker pool (the runner is one lane on purpose). The run already waits between tracks while this computer plays music (`deps.busy`, the `playing` store; the card says so).
3. `beat_period` leaves its LAST entry at 0 when the onset function's frame count is a multiple of 128 (the output holds `n // 128 + 1`
   periods, the loop fills `n / 128`), in both `neezer/deezer/beats.py` and `webapp/measure/src/tempo.rs`: to be fixed in the two in one
   change, since the port is pinned bit for bit.
