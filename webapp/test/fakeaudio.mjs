// A small Web Audio stand-in for Node: nodes that remember who they connect to
// (so a test can walk the chain from a source to the destination) and
// AudioParams with a spec-faithful TIMELINE (Web Audio §1.6: setValueAtTime,
// linearRampToValueAtTime, setTargetAtTime, setValueCurveAtTime with linear
// interpolation between its points, cancelScheduledValues, cancelAndHoldAtTime,
// and the NotSupportedError an event inside a live curve raises). A test moves
// the clock (`ctx.currentTime = t`) and samples `param.at(t)` — what the audio
// thread would render — to check that a gain never jumps.
//
// `param.value` reads what a real engine reads: the value of the LAST RENDERED
// quantum, one 128-frame block behind `currentTime`, not the value at it.
//
// Not a test itself (npm test only picks up *.test.mjs).

const QUANTUM = 128 / 48000;

export class FakeParam {
  constructor(ctx, value = 0) {
    this.ctx = ctx;
    this.defaultValue = value;
    this.events = [];
  }
  get value() {
    return this.at(Math.max(0, this.ctx.currentTime - QUANTUM));
  }
  set value(v) {
    this.events = [];
    this.defaultValue = v;
  }
  liveCurve(t) {
    return this.events.some((e) => e.type === "curve" && t >= e.t && t < e.t + e.d);
  }
  push(e) {
    this.events.push(e);
    this.events.sort((a, b) => a.t - b.t);
    return this;
  }
  setValueAtTime(v, t) {
    if (this.liveCurve(t)) throw new DOMException("setValueAtTime overlaps a curve", "NotSupportedError");
    return this.push({ type: "set", v, t });
  }
  linearRampToValueAtTime(v, t) {
    if (this.liveCurve(t)) throw new DOMException("linearRamp overlaps a curve", "NotSupportedError");
    return this.push({ type: "linear", v, t });
  }
  setTargetAtTime(v, t, tau) {
    if (this.liveCurve(t)) throw new DOMException("setTarget overlaps a curve", "NotSupportedError");
    return this.push({ type: "target", v, t, tau });
  }
  setValueCurveAtTime(c, t, d) {
    if (this.liveCurve(t) || this.events.some((e) => e.t > t && e.t < t + d))
      throw new DOMException("setValueCurveAtTime overlaps", "NotSupportedError");
    return this.push({ type: "curve", c: Float32Array.from(c), t, d });
  }
  cancelScheduledValues(t) {
    this.events = this.events.filter((e) => e.t < t);
    return this;
  }
  cancelAndHoldAtTime(t) {
    const v = this.at(t);
    this.events = this.events.filter((e) => e.t < t && !(e.type === "curve" && e.t + e.d > t));
    // A setTarget still approaching, or a ramp whose end was cancelled, is
    // held at the value it had: an explicit set at `t` says so.
    this.events.push({ type: "set", v, t });
    this.events.sort((a, b) => a.t - b.t);
    return this;
  }
  /** The value the audio thread renders at time `t`. */
  at(t) {
    let v = this.defaultValue;
    let prevT = 0;
    const ev = this.events;
    for (let i = 0; i < ev.length; i++) {
      const e = ev[i];
      if (e.t > t) {
        if (e.type === "linear") return v + ((e.v - v) * (t - prevT)) / (e.t - prevT || 1);
        break;
      }
      if (e.type === "set" || e.type === "linear") {
        v = e.v;
        prevT = e.t;
      } else if (e.type === "curve") {
        if (t < e.t + e.d) {
          const n = e.c.length;
          const k = ((n - 1) * (t - e.t)) / e.d;
          const j = Math.min(n - 2, Math.floor(k));
          return e.c[j] + (e.c[j + 1] - e.c[j]) * (k - j);
        }
        v = e.c[e.c.length - 1];
        prevT = e.t + e.d;
      } else if (e.type === "target") {
        const next = ev[i + 1];
        const end = next && next.t <= t ? next.t : t;
        v = e.v + (v - e.v) * Math.exp(-(end - e.t) / e.tau);
        prevT = end;
        if (!(next && next.t <= t)) return v;
      }
    }
    return v;
  }
}

class FakeNode {
  constructor(ctx, kind) {
    this.ctx = ctx;
    this.kind = kind;
    this.outs = new Set();
    this.channelCount = 2;
    this.channelCountMode = "max";
    this.channelInterpretation = "speakers";
  }
  connect(n) {
    this.outs.add(n);
    return n;
  }
  disconnect(n) {
    if (n === undefined) this.outs.clear();
    else if (this.outs.has(n)) this.outs.delete(n);
    else throw new DOMException("not connected", "InvalidAccessError");
  }
}

export class FakeContext {
  constructor() {
    this.currentTime = 0;
    this.sampleRate = 48000;
    this.state = "running";
    this.destination = new FakeNode(this, "destination");
    this.nodes = [];
    FakeContext.last = this;
  }
  node(kind, params = {}) {
    const n = new FakeNode(this, kind);
    for (const [k, v] of Object.entries(params)) n[k] = new FakeParam(this, v);
    this.nodes.push(n);
    return n;
  }
  createGain() {
    return this.node("gain", { gain: 1 });
  }
  createBiquadFilter() {
    const n = this.node("biquad", { gain: 0, frequency: 350, Q: 1 });
    n.type = "lowpass";
    return n;
  }
  createDynamicsCompressor() {
    return this.node("compressor", { threshold: -24, knee: 30, ratio: 12, attack: 0.003, release: 0.25 });
  }
  createAnalyser() {
    const n = this.node("analyser");
    n.fftSize = 2048;
    n.frequencyBinCount = 1024;
    n.getFloatFrequencyData = () => {};
    n.getFloatTimeDomainData = () => {};
    return n;
  }
  createDelay() {
    return this.node("delay", { delayTime: 0 });
  }
  createStereoPanner() {
    return this.node("panner", { pan: 0 });
  }
  createChannelSplitter() {
    return this.node("splitter");
  }
  createConstantSource() {
    const n = this.node("constant", { offset: 1 });
    n.start = () => {};
    n.stop = () => {};
    return n;
  }
  createMediaElementSource(el) {
    const n = this.node("source");
    n.element = el;
    return n;
  }
  resume() {
    this.state = "running";
    return Promise.resolve();
  }
  suspend() {
    this.state = "suspended";
    return Promise.resolve();
  }
  close() {
    this.state = "closed";
    return Promise.resolve();
  }
}

/** An <audio> stand-in: what graph.js reads of an element. */
export function fakeElement({ playing = true } = {}) {
  return {
    paused: !playing,
    ended: false,
    readyState: playing ? 4 : 0,
    volume: 1,
    muted: false,
    addEventListener() {},
    removeEventListener() {},
  };
}

/**
 * Every path from `node` to the destination, as lists of nodes. The chain is
 * a DAG with a handful of branches (the analysers, the pan stage), so a plain
 * walk is enough.
 */
export function pathsToDestination(node, dest, seen = []) {
  if (node === dest) return [[...seen, node]];
  if (seen.includes(node)) return [];
  const out = [];
  for (const n of node.outs) out.push(...pathsToDestination(n, dest, [...seen, node]));
  return out;
}
