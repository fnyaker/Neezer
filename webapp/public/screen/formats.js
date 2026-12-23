/* What this browser can play, for the pages opened by a link: the shared
 * title, the shared playlist, the screen of « Diffuser ». (The listening party
 * chooses for itself: every guest needs the same cut.)
 *
 * Measured, never read off the browser's name:
 *   1. canPlayType, then MediaCapabilities where it exists;
 *   2. what really happened: a format that fails to decode here is not asked
 *      for again on this device, one that played is trusted for good;
 *   3. for the archived file, how fast 192 kB came down this link.
 * Order: FLAC when allowed and the link carries it, Opus, AAC, MP3 last.
 *
 * ES5 on purpose (Chromium 38 is a 2016 television): served as it is, never
 * bundled. test/formats.test.mjs runs it.
 */
(function (root) {
  "use strict";
  var KEY = "neezer.public.formats";
  /* A CD-quality FLAC averages 0.9 Mbit/s and peaks near 1.4, a 24/96 one 3:
     4 leaves the second it takes to fill the buffer. */
  var FLAC_BPS = 4e6;
  var TYPES = {
    OPUS: ['audio/ogg; codecs="opus"', "audio/ogg; codecs=opus"],
    AAC: ['audio/mp4; codecs="mp4a.40.2"', "audio/mp4"],
    MP3: ["audio/mpeg", "audio/mp3"],
    FLAC: ["audio/flac", "audio/x-flac"],
  };
  var AAC_RATES = { 64: 96, 128: 128, 192: 192, 256: 256, 320: 256 };
  var MP3_RATES = { 64: 128, 128: 192, 192: 192, 256: 320, 320: 320 };

  var said = {}; /* what the browser says */
  var seen = {}; /* what happened: 1 it played, 0 it failed */
  var speed = 0; /* bits per second, 0 until measured */

  try {
    seen = JSON.parse(root.localStorage.getItem(KEY)) || {};
  } catch (e) {
    seen = {};
  }
  function keep() {
    try {
      root.localStorage.setItem(KEY, JSON.stringify(seen));
    } catch (e) {}
  }

  function kind(q) {
    return String(q || "").split("_")[0];
  }

  function init(audio) {
    var k, i;
    for (k in TYPES) {
      said[k] = false;
      for (i = 0; i < TYPES[k].length; i++) {
        try {
          if (audio.canPlayType(TYPES[k][i])) said[k] = true;
        } catch (e) {}
      }
    }
    var mc = root.navigator && root.navigator.mediaCapabilities;
    if (!mc || !mc.decodingInfo) return;
    for (k in TYPES) ask(mc, k);
  }
  function ask(mc, k) {
    try {
      mc.decodingInfo({
        type: "file",
        audio: { contentType: TYPES[k][0], channels: "2", bitrate: 128000, samplerate: 48000 },
      }).then(
        function (r) {
          said[k] = !!r.supported;
        },
        function () {} /* a type it cannot parse is not a verdict */
      );
    } catch (e) {}
  }

  function can(k) {
    return seen[k] === 1 || (seen[k] !== 0 && !!said[k]);
  }

  /* The format to ask for, from what may be sent at most: "FLAC", "OPUS_128".
     `skip` are the kinds that already failed for this title. */
  function pick(most, skip) {
    skip = skip || {};
    var lossless = most === "FLAC";
    var rate = lossless ? 320 : parseInt(most.split("_")[1], 10) || 128;
    if (lossless && !skip.FLAC && speed >= FLAC_BPS && can("FLAC")) return "FLAC";
    if (!skip.OPUS && can("OPUS")) return "OPUS_" + rate;
    if (!skip.AAC && can("AAC")) return "AAC_" + (AAC_RATES[rate] || 192);
    if (!skip.MP3) return "MP3_" + (MP3_RATES[rate] || 192);
    return null;
  }

  /* Whether spending 192 kB to know is fair to whoever holds the device. */
  function mayMeasure() {
    var c = root.navigator && root.navigator.connection;
    if (!c) return !(root.matchMedia && root.matchMedia("(pointer: coarse)").matches && root.innerWidth < 900);
    return !c.saveData && c.type !== "cellular" && (!c.effectiveType || c.effectiveType === "4g");
  }

  /* Times the probe; `done(bps)`. The first byte is waited for apart: a far
     server is not a slow one. */
  function measure(url, done) {
    var x, first = 0, given = false;
    function end(bps) {
      if (given) return;
      given = true;
      speed = bps;
      if (done) done(bps);
    }
    if (!can("FLAC")) return end(0);
    try {
      x = new XMLHttpRequest();
      x.open("GET", url + (url.indexOf("?") < 0 ? "?" : "&") + "t=" + Date.now(), true);
      x.responseType = "arraybuffer";
      x.timeout = 4000;
      x.onreadystatechange = function () {
        if (x.readyState === 2) first = Date.now();
      };
      x.onload = function () {
        var n = x.status === 200 && x.response ? x.response.byteLength : 0;
        end(n ? (n * 8000) / Math.max(5, Date.now() - first) : 0);
      };
      x.onerror = x.ontimeout = function () {
        end(0);
      };
      x.send();
    } catch (e) {
      end(0);
    }
  }

  root.NzFormats = {
    init: init,
    can: can,
    kind: kind,
    pick: pick,
    mayMeasure: mayMeasure,
    measure: measure,
    /* The archived file stalled: this link does not carry it after all. */
    slow: function () {
      speed = 0;
    },
    played: function (q) {
      if (seen[kind(q)] === 1) return;
      seen[kind(q)] = 1;
      keep();
    },
    failed: function (q) {
      if (seen[kind(q)] === 1) return; /* it plays here: this title is at fault */
      seen[kind(q)] = 0;
      keep();
    },
    /* AAC and MP3 are whole files: they are asked for before they are read. */
    whole: function (q) {
      return kind(q) === "AAC" || kind(q) === "MP3";
    },
  };
})(typeof window !== "undefined" ? window : this);
