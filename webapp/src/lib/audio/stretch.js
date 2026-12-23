// A stretch of the chain whose nodes come and go while it plays.
//
// A stage that has nothing to do is not in the path (it would cost its share of
// the audio thread for nothing). Wiring one in is a structural change: the graph
// can be rendered between a disconnect and the next connect, a new filter starts
// with an empty memory and a compressor holds the sound back 6 ms. So the new
// stretch is built beside the old one, warms up in silence, then crosses over:
// both carry the same sound, their gates are linear and add up to 1.
const WARM = 0.02; // two look-aheads of 6 ms, and the filters' first cycles
const CROSS = 0.04;

/**
 * `after(seconds, fn)`: run `fn` once that much AUDIO went by.
 * `set(key, build, snap)`: `build()` returns the nodes in order; `key` says what
 * they are, and the same key keeps the stretch in place. Answers its `nodes`.
 */
export function createStretch(ctx, from, to, after) {
  let paths = []; // the newest last: the only one that stays
  let serial = 0;

  const level = (p, t) =>
    t >= p.t1 ? p.v1 : t <= p.t0 ? p.v0 : p.v0 + ((p.v1 - p.v0) * (t - p.t0)) / (p.t1 - p.t0);

  function aim(p, v, t) {
    const now = level(p, t);
    const g = p.gate.gain;
    g.cancelScheduledValues(0);
    g.setValueAtTime(now, t);
    g.setValueAtTime(now, t + WARM);
    g.linearRampToValueAtTime(v, t + WARM + CROSS);
    Object.assign(p, { v0: now, v1: v, t0: t + WARM, t1: t + WARM + CROSS });
  }

  function drop(p) {
    try {
      from.disconnect(p.nodes[0] || p.gate);
      for (const n of p.nodes) n.disconnect();
      p.gate.disconnect();
    } catch {
      /* already gone */
    }
  }

  function set(key, build, snap = false) {
    const last = paths[paths.length - 1];
    if (last && last.key === key) return last.nodes;
    const nodes = build();
    const gate = ctx.createGain();
    const p = { key, nodes, gate, v0: 1, v1: 1, t0: 0, t1: 0 };
    const old = paths;
    const live = !snap && old.length > 0;
    if (live) gate.gain.value = p.v0 = 0;
    // From the end back: nothing plays through it before it is whole.
    gate.connect(to);
    const line = [...nodes, gate];
    for (let i = line.length - 1; i > 0; i--) line[i - 1].connect(line[i]);
    from.connect(line[0]);
    paths = [...old, p];
    const token = ++serial;
    if (!live) {
      paths = [p];
      old.forEach(drop);
      return nodes;
    }
    const t = ctx.currentTime;
    for (const o of old) aim(o, 0, t);
    p.v1 = 0;
    aim(p, 1, t);
    after(WARM + CROSS + 0.01, () => {
      // A newer change owns the crossing now, and will drop these with its own.
      if (token !== serial) return;
      paths.filter((o) => o !== p).forEach(drop);
      paths = [p];
    });
    return nodes;
  }

  return {
    set,
    /** What the sound goes through once the crossing in hand is over. */
    get nodes() {
      return paths[paths.length - 1]?.nodes || [];
    },
    get key() {
      return paths[paths.length - 1]?.key ?? null;
    },
  };
}
