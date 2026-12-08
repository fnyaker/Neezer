// What synth.mjs claims to be: the array the browser hands the engine. The Web
// Audio analyser applies a Blackman window; the file once used a Hann one.
import test from "node:test";
import assert from "node:assert/strict";
import { analyse, renderTrack, SR } from "./synth.mjs";

test("the analyser window is the spec's Blackman: a bin-centred full-scale sine reads -13.6 dB", () => {
  const bin = 40;
  const f = (bin * SR) / 2048;
  const pcm = new Float32Array(4096);
  for (let i = 0; i < pcm.length; i++) pcm[i] = Math.sin((2 * Math.PI * f * i) / SR);
  const [frame] = analyse(pcm);
  // Coherent gain 0.42 -> a sine of amplitude 1 reads 0.21 (Hann: 0.25, -12.0 dB).
  assert.ok(Math.abs(frame[bin] - 20 * Math.log10(0.21)) < 0.25, `peak ${frame[bin].toFixed(2)} dB`);
});

test("renderTrack computes its spectra only when they are read", () => {
  const t = renderTrack({ seconds: 2, bpm: 120 });
  const d = Object.getOwnPropertyDescriptor(t, "spectra");
  assert.equal(typeof d.get, "function", "spectra is a lazy getter");
  assert.ok(t.spectra.length > 10);
  assert.equal(t.spectra, t.spectra, "computed once");
});
