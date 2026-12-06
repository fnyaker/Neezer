# This file is part of Neezer.
# Neezer is a Python implementation of the Subsonic server API.
#
# Distributed under terms of the GNU AGPLv3 license.

"""Using the head the tagging studio trained.

The head is a plain linear map from the frozen extractor's 1280-dimensional
embedding to the user's own genre vocabulary: a weight matrix and a bias, and a
softmax. Evaluating it is a dot product — a few tens of thousands of multiplies,
microseconds — which is exactly why this server needs no machine-learning
framework to USE a model, only (optionally) to produce the embeddings it reads.

Kept deliberately dependency-free: it works on plain Python lists, so a server
that has embeddings from an earlier install but no onnxruntime today can still
classify what it already measured.
"""

from __future__ import annotations

import base64
import json
import logging
import math
import struct
import time

from ..db import GenreModel, GenreTag, Track, TrackTag

logger = logging.getLogger(__name__)

# The head is read on every analysed track; re-parsing 70 KB of base64 each time
# would be silly, and it changes only when the studio uploads a new one.
_cache = {"id": None, "at": 0.0, "head": None}
_CACHE_TTL = 5.0


def _decode_f16(blob: str):
    """base64 float16 -> a list of floats, without numpy.

    One unpack for the whole buffer rather than one per value: a hidden layer
    is three hundred thousand weights, and a per-element loop over that is half
    a second of pure Python every time the head is reloaded.
    """
    raw = base64.b64decode(blob)
    if len(raw) % 2:
        raise ValueError("odd float16 payload")
    return list(struct.unpack(f"<{len(raw) // 2}e", raw))


def _families(metrics_json, labels):
    """label -> the live classifier's family id, as the studio resolved it
    (style.js#genreOf) and shipped it in the model's metrics. Only labels this
    head has and families the server knows; anything else is left out, and a
    label with no family simply never votes for one."""
    try:
        raw = (json.loads(metrics_json or "{}") or {}).get("families")
    except Exception:
        return {}
    if not isinstance(raw, dict):
        return {}
    from .analysis import FAMILY_LABEL

    known = set(labels)
    return {
        k: v for k, v in raw.items()
        if isinstance(k, str) and isinstance(v, str) and k in known and v in FAMILY_LABEL
    }


def _inputs(metrics_json, dim):
    """What the head reads NEXT TO the embedding, as the studio built it
    (webapp/src/lib/genre/construction.js#extrasBlock), or None for a head
    over the embedding alone: ``{embed, extras, mean, std, scale}``. Anything
    that does not add up to the head's own width is refused, not guessed at."""
    try:
        raw = (json.loads(metrics_json or "{}") or {}).get("inputs")
    except Exception:
        return None
    if not isinstance(raw, dict):
        return None
    from .construction import EXTRAS

    names, mean, std = raw.get("extras"), raw.get("mean"), raw.get("std")
    try:
        embed = int(raw.get("embed"))
        scale = float(raw.get("scale"))
        mean = [float(v) for v in mean]
        std = [max(1e-3, float(v)) for v in std]
    except (TypeError, ValueError):
        return None
    if not isinstance(names, list) or not (len(names) == len(mean) == len(std)):
        return None
    if any(n not in EXTRAS for n in names) or len(set(names)) != len(names):
        return None
    if embed <= 0 or embed + len(names) + 1 != dim:
        return None
    if not (math.isfinite(scale) and 0 < scale <= 100) or not all(map(math.isfinite, mean + std)):
        return None
    return {"embed": embed, "extras": names, "mean": mean, "std": std, "scale": scale}


#: A stored vector a head over a narrower one may read the start of: a v3
#: vector (mean, std, loud-half mean) BEGINS with the v2 one, value for value
#: (embedding.py#_aggregate), so a head trained on v2 keeps working.
_PREFIX_OK = {3840: 2560}  # embedding.EMBED_DIM: embedding.V2_EMBED_DIM


def assemble(head, vec, extra=None):
    """The head's input for one track, or None when it cannot be built.

    The embedding (or the v2 prefix of a v3 one), then — for a head that reads
    them — each extra standardised as the studio standardised it, clipped to
    ±4 and scaled, and a flag for "no construction summary". ``extra`` is
    construction.raw_extras() for the track.
    """
    if vec is None:
        return None
    x = list(vec)
    inputs = head.get("inputs")
    want = inputs["embed"] if inputs else head["dim"]
    if len(x) != want:
        if _PREFIX_OK.get(len(x)) != want:
            return None
        x = x[:want]
    if not inputs:
        return x
    extra = extra or {}
    live = False
    scale = inputs["scale"]
    for name, m, s in zip(inputs["extras"], inputs["mean"], inputs["std"]):
        v = extra.get(name)
        try:
            v = float(v)
        except (TypeError, ValueError):
            v = math.nan
        if not math.isfinite(v):
            x.append(0.0)
            continue
        if name != "tempo":
            live = True
        x.append(max(-4.0, min(4.0, (v - m) / s)) * scale)
    x.append(0.0 if live else scale)
    return x


def reads_extras() -> bool:
    """Does the active head read anything next to the embedding?"""
    head = active_head()
    return bool(head and head.get("inputs"))


def active_head():
    """The live head as {labels, dim, w, b}, or None."""
    now = time.monotonic()
    # "No head" and "a head that will not parse" are answers too, kept as long
    # as a good one: re-asked on every track, an unusable head was decoded
    # (and logged with its traceback) once per prediction.
    if _cache["at"] > 0 and now - _cache["at"] < _CACHE_TTL:
        return _cache["head"]
    row = (
        GenreModel.select()
        .where(GenreModel.active == True)  # noqa: E712 — peewee needs ==
        # The id breaks a tie: two heads stored within the same clock tick.
        .order_by(GenreModel.created.desc(), GenreModel.id.desc())
        .first()
    )
    if row is None:
        _cache.update(id=None, at=now, head=None)
        return None
    if _cache["id"] == row.id and _cache["at"] > 0:
        _cache["at"] = now
        return _cache["head"]
    try:
        labels = json.loads(row.labels)
        flat = _decode_f16(row.weights)
        dim = int(row.dim or 1280)
        n = len(labels)
        kind = (row.kind or "linear").lower()
        hidden = int(row.hidden or 0)
        head = {"labels": labels, "dim": dim, "kind": kind, "hidden": hidden,
                "id": row.id, "version": row.version, "temperature": 1.0}
        # Temperature scaling, fit by the studio on held-out folds and carried
        # in the metrics JSON. Softmax logits are routinely OVER-confident on
        # few-shot training — a head that is right 70% of the time happily says
        # 0.95 — and the gate in analysis.py decides whether to act on a guess
        # by comparing that number to a threshold. So a head left at T=1 is
        # judged by a scale it never earned: miscalibration cost here is paid
        # in wrong labels APPLIED, not in the top-1 rate. Dividing the logits
        # by a fitted T above 1 flattens them so that "0.7" really does mean
        # seventy percent, and the gate then keeps the head's good calls and
        # drops its loud bad ones. It is a single scalar, needs no retraining,
        # and cannot change which label wins — only how much the winner claims.
        try:
            temp = float((json.loads(row.metrics or "{}") or {}).get("temperature") or 1.0)
            if 0.25 <= temp <= 8.0:
                head["temperature"] = temp
        except Exception:  # nosec B110 - a metric that will not parse keeps the calibrated 1.0
            pass
        head["families"] = _families(row.metrics, labels)
        head["inputs"] = _inputs(row.metrics, dim)
        if kind == "mlp2":
            want = (
                hidden * dim + hidden
                + hidden * hidden + hidden
                + n * hidden + n
            )
            if n < 2 or hidden < 1 or len(flat) != want:
                raise ValueError(
                    f"weights are {len(flat)} long, expected {want} for a "
                    f"two-layer MLP of {dim}x{hidden}x{hidden}x{n}"
                )
            o = 0
            head["w1"] = [flat[o + i * dim : o + (i + 1) * dim] for i in range(hidden)]
            o += hidden * dim
            head["b1"] = flat[o : o + hidden]
            o += hidden
            head["w2"] = [flat[o + i * hidden : o + (i + 1) * hidden] for i in range(hidden)]
            o += hidden * hidden
            head["b2"] = flat[o : o + hidden]
            o += hidden
            head["w3"] = [flat[o + i * hidden : o + (i + 1) * hidden] for i in range(n)]
            o += n * hidden
            head["b3"] = flat[o : o + n]
        elif kind == "mlp":
            want = hidden * dim + hidden + n * hidden + n
            if n < 2 or hidden < 1 or len(flat) != want:
                raise ValueError(
                    f"weights are {len(flat)} long, expected {want} for an MLP "
                    f"of {dim}x{hidden}x{n}"
                )
            o = 0
            head["w1"] = [flat[o + i * dim : o + (i + 1) * dim] for i in range(hidden)]
            o += hidden * dim
            head["b1"] = flat[o : o + hidden]
            o += hidden
            head["w2"] = [flat[o + i * hidden : o + (i + 1) * hidden] for i in range(n)]
            o += n * hidden
            head["b2"] = flat[o : o + n]
        else:
            want = n * dim + n
            if n < 2 or len(flat) != want:
                raise ValueError(
                    f"weights are {len(flat)} long, expected {want} for "
                    f"{n} labels x {dim} dims"
                )
            head["w"] = [flat[i * dim : (i + 1) * dim] for i in range(n)]
            head["b"] = flat[n * dim :]
    except Exception:
        logger.warning("genre: stored head is unusable, ignoring it", exc_info=True)
        head = None
    _cache.update(id=row.id, at=now, head=head)
    return head


def invalidate():
    _cache.update(id=None, at=0.0, head=None)


def _numpy_layers(head):
    """The head's layers as numpy arrays, built once per loaded head, or None
    without numpy (an optional dependency: extracting needs it, using what was
    extracted must not)."""
    if "_np" in head:
        return head["_np"]
    try:
        import numpy as np
    except ImportError:
        head["_np"] = None
        return None
    kind = head["kind"]
    names = (("w1", "b1"), ("w2", "b2"), ("w3", "b3")) if kind == "mlp2" else (
        (("w1", "b1"), ("w2", "b2")) if kind == "mlp" else (("w", "b"),))
    head["_np"] = [
        (np.asarray(head[w], dtype=np.float64), np.asarray(head[b], dtype=np.float64))
        for w, b in names
    ]
    return head["_np"]


def _logits(head, x):
    """The head's raw outputs for one input vector.

    With numpy (it comes with the extractor) this is three matrix products.
    Measured on a 2560-wide vector and thirty labels: a two-layer head 60.7 ms
    in plain Python against 0.36 ms, a linear one 2.6 against 0.10, the same
    logits to 1e-15. Re-applying a new head to a whole library is that times
    every track. Without numpy, the plain loops.
    """
    layers = _numpy_layers(head)
    if layers is not None:
        import numpy as np

        h = np.asarray(x, dtype=np.float64)
        for k, (w, b) in enumerate(layers):
            h = w @ h + b
            if k + 1 < len(layers):
                h = np.maximum(h, 0.0)  # relu
        return [float(v) for v in h]
    dim = head["dim"]
    if head["kind"] == "mlp2":
        h1 = []
        for row, bias in zip(head["w1"], head["b1"]):
            acc = bias
            for i in range(dim):
                acc += row[i] * x[i]
            h1.append(acc if acc > 0 else 0.0)  # relu
        h2 = []
        for row, bias in zip(head["w2"], head["b2"]):
            acc = bias
            for i, h in enumerate(h1):
                if h:
                    acc += row[i] * h
            h2.append(acc if acc > 0 else 0.0)  # relu
        logits = []
        for row, bias in zip(head["w3"], head["b3"]):
            acc = bias
            for i, h in enumerate(h2):
                if h:
                    acc += row[i] * h
            logits.append(acc)
        return logits
    if head["kind"] == "mlp":
        hid = []
        for row, bias in zip(head["w1"], head["b1"]):
            acc = bias
            for i in range(dim):
                acc += row[i] * x[i]
            hid.append(acc if acc > 0 else 0.0)  # relu
        logits = []
        for row, bias in zip(head["w2"], head["b2"]):
            acc = bias
            for i, h in enumerate(hid):
                if h:
                    acc += row[i] * h
            logits.append(acc)
        return logits
    logits = []
    for row, bias in zip(head["w"], head["b"]):
        acc = bias
        for i in range(dim):
            acc += row[i] * x[i]
        logits.append(acc)
    return logits


def predict(vec, extra=None):
    """(label, confidence, probabilities, margin) for one embedding, or None.

    ``extra``: the track's construction.raw_extras(), for a head that reads
    them (assemble); ignored by one that does not.

    ``margin`` is top1 − top2. It is reported because it is the better gate on
    whether a guess is worth acting on: a head can be 0.6 on the right label
    with the rest spread over ten neighbours (genuinely unsure), or 0.5 with
    everything else at 0.02 (genuinely sure). A threshold on the top probability
    alone cannot tell those apart; a decision that needs both is the honest one.
    """
    head = active_head()
    if head is None or vec is None:
        return None
    x = assemble(head, vec, extra)
    if x is None:
        return None
    logits = _logits(head, x)
    # Temperature scaling, as loaded with the head. Dividing every logit by the
    # same T cannot reorder them, so the argmax — and therefore which label the
    # studio shows, and which the head would pick if the gate were open — is
    # untouched. What changes is the SHAPE of the distribution: T>1 flattens an
    # over-confident head, the margin shrinks with it, and a gate that would
    # have acted on 0.9-of-nothing declines. That is the whole point.
    temp = float(head.get("temperature") or 1.0)
    if temp != 1.0:
        logits = [v / temp for v in logits]
    top = max(logits)
    exps = [math.exp(v - top) for v in logits]
    total = sum(exps) or 1.0
    probs = [e / total for e in exps]
    order = sorted(range(len(probs)), key=probs.__getitem__, reverse=True)
    best = order[0]
    second = probs[order[1]] if len(order) > 1 else 0.0
    dist = {head["labels"][i]: round(probs[i], 4) for i in range(len(probs))}
    margin = round(max(0.0, probs[best] - second), 4)
    return head["labels"][best], round(probs[best], 4), dist, margin


#: A label under this probability does not take part in climbing the tree.
ANCESTOR_MIN_P = 0.01


def decide(vec, min_conf, min_margin, extra=None):
    """What the head may say about a track, or None when it should keep quiet.

    ``{"style", "conf", "dist", "level"}``: ``level`` is "label" when its own
    top label passes the gate, "family" when only the FAMILY it is sure of
    does, "ancestor" when no family is sure but a genre above them is. The
    second case is the one the label gate used to throw away: a head that
    answers Rawstyle 0.40, Rawphase 0.35 is 75% sure the track is raw and
    unsure only which raw, and it fell through to the heuristic — the weakest
    of the three sources — for want of a margin between two siblings. The third
    is the same reasoning one step further up the genre tree
    (``neezer.genretree``): frenchcore 0.4 and speedcore 0.35 are 75% sure
    of hardcore, a genre the head may never have been given a single tag for.

    A label's family is its nearest engine family in the tree and, where the
    tree knows nothing of it, the one the studio shipped with the head
    (``_families``). With an unmodified default tree the two agree label for
    label, so the family step answers exactly as it always did.
    """
    guess = predict(vec, extra)
    if not guess:
        return None
    label, conf, dist, margin = guess
    if conf >= min_conf and margin >= min_margin:
        return {"style": label, "conf": conf, "dist": dist, "level": "label"}
    fams = (active_head() or {}).get("families") or {}
    if not fams:
        return None
    from .. import genretree

    def fam_of(lab):
        return genretree.family_of(lab) or fams.get(lab)

    mass = {}
    loners = []
    for lab, p in dist.items():
        fam = fam_of(lab)
        if fam is None:
            loners.append(p)
        else:
            mass[fam] = mass.get(fam, 0.0) + p
    if not mass:
        return None
    ranked = sorted(mass.items(), key=lambda kv: kv[1], reverse=True)
    fam, top = ranked[0]
    second = max([ranked[1][1] if len(ranked) > 1 else 0.0] + loners)
    if top >= min_conf and top - second >= min_margin:
        return {"style": fam, "conf": round(top, 4), "dist": dist, "level": "family"}
    return _decide_ancestor(dist, fam_of, min_conf, min_margin)


def _decide_ancestor(dist, fam_of, min_conf, min_margin):
    """The smallest genre above the labels the head hesitates between that
    passes the same gate: its probability is the sum over everything under it,
    and the rival is the best group outside it."""
    from .. import genretree

    tree = genretree.get()
    sig = []
    for lab, p in dist.items():
        if p >= ANCESTOR_MIN_P:
            n = tree.node(lab)
            sig.append((lab, p, n, {n} | {a for a, _h, _f in tree.up(n)} if n is not None else set()))
    if len(sig) < 2:
        return None
    mass = {}
    candidates = set()
    for lab, p, n, chain in sig:
        for a in chain:
            mass[a] = mass.get(a, 0.0) + p
            # A root is a whole continent ("Électronique"), too vague to serve.
            if a != n and tree.parents.get(a):
                candidates.add(a)
    for node in sorted(candidates, key=lambda a: (len(tree.down(a)), -mass[a], a)):
        top = mass[node]
        if top < min_conf:
            continue
        rivals = {}
        for lab, p, n, chain in sig:
            if node in chain:
                continue
            key = fam_of(lab) or lab
            rivals[key] = rivals.get(key, 0.0) + p
        if top - max(rivals.values(), default=0.0) >= min_margin:
            fid = genretree._family_ids().get(genretree.fold(node))
            return {"style": fid or node, "conf": round(top, 4), "dist": dist, "level": "ancestor"}
    return None


def archetype_for(label):
    """The visual archetype the user attached to that genre, if any."""
    if not label:
        return None
    tag = GenreTag.get_or_none(GenreTag.name == label)
    return tag.archetype if tag else None


# --- the prototype classifier -------------------------------------------------
# Every genre's average vector, and a cosine similarity to it. This needs no
# training at all, which is the point: it exists for the state the studio is in
# for its whole first day, where a genre has one or two examples and the head
# has either nothing or a model too thin to trust.
#
# It is deliberately NOT wired into the analysis. A nearest-centroid guess has no
# confidence to gate on — "closest of eleven averages" is a decision even when
# the track is unlike all eleven — so letting it relabel tracks would be exactly
# the kind of unearned certainty this codebase spends the rest of its effort
# refusing. It is offered to the STUDIO, next to the head's own guess, where a
# human is looking and the worst case is a suggestion they ignore.
_centroid_cache = {"key": None, "at": 0.0, "data": None}
_CENTROID_TTL = 5.0


def _labelled_rows() -> list[tuple[str, list[float]]]:
    """(genre name, embedding) for every manually tagged track that has one.

    The vectors are read from disk, so this is not free — callers go through
    ``centroids()``, which caches. A track tagged before its embedding existed
    is simply not a row yet; the next extraction adds it.
    """
    from . import embedding as emb

    out = []
    for tt in TrackTag.select(TrackTag, Track, GenreTag).join(Track).switch(TrackTag).join(GenreTag):
        vec = emb.common_part(emb.load_embedding(tt.track))
        if vec is None:
            continue
        name = tt.tag.name
        out.append((name, vec))
    return out


def _unit(vec):
    """L2-normalised, or None for a zero vector.

    Normalising before averaging is what keeps a loud track and a quiet one from
    pulling the prototype by their magnitudes rather than by their direction —
    the embedding's length is not a genre signal.
    """
    n = math.sqrt(sum(v * v for v in vec))
    if n <= 1e-9:
        return None
    return [v / n for v in vec]


def centroids():
    """{genre name: {centroid, n}} over the labelled set, or None.

    None means "nothing to say" — no labels, or no labelled track has a usable
    vector. That is different from an empty dict and the caller should keep the
    two apart.
    """
    now = time.monotonic()
    # The timestamp is the guard, not the payload: caching "there are no labels"
    # with the same TTL is the difference between a studio page costing one query
    # and costing a full read of every sidecar on disk.
    if _centroid_cache["at"] > 0 and now - _centroid_cache["at"] < _CENTROID_TTL:
        return _centroid_cache["data"]

    rows = _labelled_rows()
    if not rows:
        _centroid_cache.update(key=None, at=now, data=None)
        return None
    # A cheap signature of WHAT was read — names AND how many tracks back each
    # one — so a label added a moment ago is picked up without re-reading every
    # vector, but only when the TTL has lapsed, so the common case stays one dict
    # lookup. Counts are in the signature because labelling a second track under
    # an existing genre changes no name but does move that genre's centroid.
    counts_by_name = {}
    for name, _vec in rows:
        counts_by_name[name] = counts_by_name.get(name, 0) + 1
    key = tuple(sorted(counts_by_name.items()))
    if _centroid_cache["key"] == key and _centroid_cache["at"] > 0:
        _centroid_cache["at"] = now
        return _centroid_cache["data"]

    sums: dict[str, list[float]] = {}
    counts: dict[str, int] = {}
    for name, vec in rows:
        u = _unit(vec)
        if u is None:
            continue
        acc = sums.get(name)
        if acc is None:
            sums[name] = list(u)
        else:
            for i in range(len(u)):
                acc[i] += u[i]
        counts[name] = counts.get(name, 0) + 1

    out = {}
    for name, acc in sums.items():
        c = _unit(acc)
        if c is not None:
            out[name] = {"centroid": c, "n": counts[name]}
    data = out or None
    _centroid_cache.update(key=key, at=now, data=data)
    return data


def prototype_predict(vec):
    """(label, similarity) of the nearest genre prototype, or None.

    Cosine, not Euclidean: the embeddings live on a sphere after the extractor's
    normalisation, and the angle is the part that carries the genre. The
    similarity is returned raw (roughly 0.5-0.95 in practice) rather than dressed
    up as a probability it does not mean.

    A prototype is only compared with a vector of the SAME space. Both sides go
    through ``embedding.common_part`` — the v2 vector, which a v3 one begins
    with — so a library half re-extracted keeps one table; a v1 sidecar (1280,
    another space: indexing one with the other's length is how this endpoint
    used to answer 500) is given no opinion rather than a wrong one.
    """
    scores = prototype_scores(vec)
    if not scores:
        return None
    return scores[0]


def prototype_scores(vec):
    """[(label, similarity)] against EVERY genre prototype, nearest first, or
    None (same space rules as ``prototype_predict``, which is its first row).

    The studio ranks its whole vocabulary by these when the head has nothing to
    say about a genre — a genre two tracks old has a prototype long before a
    head has been trained on it.
    """
    from . import embedding as emb

    # The prototypes live in the part every head-readable vector shares.
    vec = emb.common_part(vec)
    if vec is None:
        return None
    table = centroids()
    if not table:
        return None
    u = _unit(vec)
    if u is None:
        return None
    width = len(u)
    out = []
    for name, row in table.items():
        c = row["centroid"]
        if len(c) != width:
            continue
        s = 0.0
        for i in range(width):
            s += c[i] * u[i]
        out.append((name, round(s, 4)))
    if not out:
        return None
    out.sort(key=lambda p: p[1], reverse=True)
    return out


#: How sharply the prototype similarities are turned into a ranking share.
#: Cosines between genre centroids of one extractor sit within a few hundredths
#: of each other (0.80-0.92 is typical), so a plain normalisation would call
#: every genre equally likely; a softmax at this temperature gives the nearest
#: prototype most of the weight when it leads by ~0.05, and splits it when two
#: are within ~0.01 — which is what "nearest" honestly means at that distance.
PROTO_SHARPNESS = 0.015
#: The trained head's share when both opinions exist. The head was trained and
#: calibrated (temperature) on held-out data; the prototypes are an average.
HEAD_WEIGHT = 0.75


#: What the last genre chosen lends to the genres around it in the tree: the
#: studio is used in runs ("all of these are hardtekk"), so the parent and the
#: siblings of the last pick are worth a look before anything else equal to them.
PARENT_BONUS = 0.06
SIBLING_BONUS = 0.04


def rank_scores(guess, protos, limit=None, last=None):
    """Every genre either opinion has a word on, as [(label, score, head, proto)],
    best first. ``score`` is in 0..1 and only ORDERS the vocabulary; ``head`` is
    the calibrated probability (None when the head does not know the genre) and
    ``proto`` the prototype's share (None without a prototype). ``last``: the
    genre the person chose last; its parents and siblings in the genre tree
    rise (``PARENT_BONUS``, ``SIBLING_BONUS``) and may join the list."""
    head = dict(guess[2]) if guess and len(guess) > 2 and guess[2] else {}
    share = {}
    if protos:
        top = protos[0][1]
        exps = {name: math.exp((s - top) / PROTO_SHARPNESS) for name, s in protos}
        total = sum(exps.values()) or 1.0
        share = {name: e / total for name, e in exps.items()}
    out = []
    for name in set(head) | set(share):
        h = head.get(name)
        p = share.get(name)
        if h is not None and p is not None:
            score = HEAD_WEIGHT * h + (1 - HEAD_WEIGHT) * p
        elif h is not None:
            score = h if not share else HEAD_WEIGHT * h
        else:
            score = p if not head else (1 - HEAD_WEIGHT) * p
        out.append(
            (
                name,
                round(score, 4),
                None if h is None else round(h, 4),
                None if p is None else round(p, 4),
            )
        )
    if last:
        out = _lift_relatives(out, last)
    out.sort(key=lambda r: (-r[1], r[0]))
    return out[:limit] if limit else out


def _lift_relatives(rows, last):
    from .. import genretree

    tree = genretree.get()
    node = tree.node(last)
    if node is None:
        return rows
    bonus = {}
    for parent, _w in tree.parents.get(node, ()):
        bonus[parent] = PARENT_BONUS
        for sib, _sw in tree.children.get(parent, ()):
            if sib != node:
                bonus.setdefault(sib, SIBLING_BONUS)
    seen = set()
    out = []
    for name, score, h, p in rows:
        seen.add(name)
        out.append((name, round(min(1.0, score + bonus.get(name, 0.0)), 4), h, p))
    out.extend((name, b, None, None) for name, b in bonus.items() if name not in seen)
    return out


def invalidate_centroids():
    _centroid_cache.update(key=None, at=0.0, data=None)


# --- the studio's starting vocabulary ---------------------------------------
# A fresh studio opens onto nothing, which means every genre the engine can
# already guess has to be retyped before a single track can be confirmed. So the
# engine's own families (deezer/analysis.py) are seeded as ready-made tags.
# A Meta value remembers how many the engine knew last time, so a later release
# that adds families re-syncs them on the next admin visit — while a genre the
# user deleted stays deleted as long as the vocabulary has not changed.
SEED_META_KEY = "genre_seeded"
# Distinct hues, so a vocabulary seeded in one go never repeats a colour.
DEFAULT_COLORS = [
    "#f43f5e", "#f97316", "#eab308", "#84cc16", "#10b981", "#06b6d4",
    "#3b82f6", "#8b5cf6", "#d946ef", "#ec4899", "#64748b", "#14b8a6",
    "#ef4444", "#f59e0b", "#22c55e", "#0ea5e9", "#6366f1", "#a855f7",
    "#f472b6", "#94a3b8",
]


def seed_signature() -> str:
    """How many genres the engine knows — the seed's "already done" marker."""
    from .analysis import known_genres

    return str(len(known_genres()))


def seed_default_tags(force: bool = False) -> int:
    """Create the engine's genres as tags; returns how many were added.

    Idempotent and additive: existing names are left exactly as they are (the
    user may have recoloured or re-archetyped one), and nothing is ever edited
    or deleted. Runs when the engine's vocabulary has changed since the last run,
    or always with `force` (the studio's "Genres du moteur" button), which only
    fills in what is missing.
    """
    from ..db import Meta
    from .analysis import known_genres

    specs = known_genres()
    signature = str(len(specs))
    if not force:
        try:
            row = Meta.get_or_none(Meta.key == SEED_META_KEY)
            if row is not None and (row.value or "") == signature:
                return 0
        except Exception:
            logger.debug("genre: could not read the seed flag", exc_info=True)
            return 0

    created = 0
    try:
        existing = {t.name for t in GenreTag.select(GenreTag.name)}
        for i, (name, archetype) in enumerate(specs):
            name = str(name)[:48]
            if name in existing:
                continue
            try:
                GenreTag.create(
                    name=name,
                    color=DEFAULT_COLORS[i % len(DEFAULT_COLORS)],
                    archetype=archetype,
                )
                existing.add(name)
                created += 1
            except Exception:
                # A racing insert (two admins, two workers) is not worth failing
                # the page over: the tag exists either way.
                logger.warning("genre: could not seed %r", name, exc_info=True)
    except Exception:
        logger.warning("genre: seeding default tags failed", exc_info=True)

    try:
        row = Meta.get_or_none(Meta.key == SEED_META_KEY)
        if row is None:
            Meta.create(key=SEED_META_KEY, value=signature)
        else:
            row.value = signature
            row.save()
    except Exception:
        logger.debug("genre: could not store the seed flag", exc_info=True)
    return created
