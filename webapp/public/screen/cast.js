/* The screen of « Diffuser » (/cast/<jeton>) and the page a television opens to
 * be found (/tv). It decides nothing: neezer/webui/cast.py holds the queue, this
 * page plays the title it is given, says where it is, and shows it.
 *
 * One small POST at the pace the server answers (`wait`: 1 s while somebody
 * drives, 5 s alone, 15 s paused). No clock, no held connection. It comes back
 * by itself after an outage, and what was already fetched keeps playing.
 *
 * ES5, no build step, no dependency: Chromium 38 (webOS 3, 2016) is the floor.
 * So: no custom property, no grid, no fetch, no promise taken for granted.
 */
(function () {
  "use strict";
  var d = document;
  var w = window;
  var body = d.body;
  var API = encodeURI(body.getAttribute("data-api") || "");
  var ROOT = encodeURI(body.getAttribute("data-root") || "");
  var F = w.NzFormats;
  var $ = function (id) {
    return d.getElementById(id);
  };
  var calm = !!(w.matchMedia && w.matchMedia("(prefers-reduced-motion: reduce)").matches);

  function post(url, data, done, timeout) {
    var x = new XMLHttpRequest();
    x.open("POST", url, true);
    x.setRequestHeader("Content-Type", "application/json");
    x.timeout = timeout || 8000;
    x.onload = function () {
      var out = null;
      try {
        out = JSON.parse(x.responseText);
      } catch (e) {}
      done(x.status, out);
    };
    x.onerror = x.ontimeout = function () {
      done(0, null);
    };
    x.send(JSON.stringify(data));
  }
  function ask(url, done) {
    var x = new XMLHttpRequest();
    x.open("GET", url, true);
    x.timeout = 15000;
    x.onload = function () {
      var out = null;
      try {
        out = JSON.parse(x.responseText);
      } catch (e) {}
      done(x.status, out);
    };
    x.onerror = x.ontimeout = function () {
      done(0, null);
    };
    x.send();
  }

  /* -- sizes ----------------------------------------------------------------- */

  /* Everything is in rem: one number follows the panel, from a phone held in
     the hand to a 4K television read from the sofa. */
  function size() {
    var W = w.innerWidth;
    var H = w.innerHeight;
    var wide = W >= H;
    var px = wide ? Math.min(W / 96, H / 50) : Math.min(W / 27, H / 46);
    d.documentElement.style.fontSize = Math.max(10, px).toFixed(2) + "px";
    toggle(body, "tall", !wide);
    if (viz) viz.fit();
  }
  function toggle(el, name, on) {
    if (on) el.classList.add(name);
    else el.classList.remove(name);
  }
  function fmt(s) {
    s = Math.max(0, Math.floor(s || 0));
    var m = Math.floor(s / 60);
    var r = s % 60;
    return m + ":" + (r < 10 ? "0" : "") + r;
  }

  /* -- a message instead of a player --------------------------------------------- */

  var noteOn = "";
  function note(name, title, text) {
    var key = name + title;
    if (key === noteOn) return;
    noteOn = key;
    if (name) {
      $("note-title").textContent = title;
      $("note-text").textContent = text || "";
      toggle($("code"), "on", name === "pair");
    }
    toggle(body, "noted", !!name);
  }

  /* -- /tv: a code, until somebody says « this one » ------------------------------- */

  function pair() {
    post(ROOT + "/api/cast/pair", {}, function (status, r) {
      if (status !== 200 || !r || !r.code) {
        note("wait", "Connexion au serveur…", "");
        return setTimeout(pair, 5000);
      }
      var link = w.location.protocol + "//" + w.location.host + ROOT + "/app/#/?ecran=" + r.code;
      $("code-text").textContent = r.code.slice(0, 3) + " " + r.code.slice(3);
      qr(link);
      note("pair", "Diffuser sur cet écran", "Scanne, ou entre ce code dans Appareils, Diffuser.");
      var until = Date.now() + (r.ttl - 5) * 1000;
      (function poll() {
        if (Date.now() > until) return pair();
        post(ROOT + "/api/cast/pair/poll", { code: r.code, secret: r.secret }, function (s, a) {
          if (s === 200 && a && a.token) return w.location.replace(ROOT + "/cast/" + a.token);
          if (s === 410) return pair();
          setTimeout(poll, s === 200 ? 2000 : 5000);
        });
      })();
    });
  }
  function qr(text) {
    if (!w.qrcode) return;
    var q = w.qrcode(0, "M");
    q.addData(text);
    q.make();
    var n = q.getModuleCount();
    var path = "";
    for (var y = 0; y < n; y++)
      for (var x = 0; x < n; x++) if (q.isDark(y, x)) path += "M" + x + " " + y + "h1v1h-1z";
    $("qr").innerHTML =
      '<svg viewBox="-2 -2 ' + (n + 4) + " " + (n + 4) + '" shape-rendering="crispEdges"><path d="' + path + '"/></svg>';
  }

  /* -- the player ------------------------------------------------------------------ */

  var a = $("audio");
  var rid = "";
  try {
    rid = w.sessionStorage.getItem("neezer.screen") || "";
  } catch (e) {}
  if (!rid) {
    for (var i = 0; i < 20; i++) rid += "abcdefghijklmnopqrstuvwxyz0123456789".charAt(Math.floor(Math.random() * 36));
    try {
      w.sessionStorage.setItem("neezer.screen", rid);
    } catch (e) {}
  }

  var cur = null; /* {n, j, m, title, q, off, skip, tries, over} */
  var playing = false; /* what is wanted */
  var blocked = false; /* the browser wants a press first */
  var most = "OPUS_128";
  var event = null; /* "end" or "fail", until the server heard it */
  var key = null;
  var unlocked = false;
  var moved = 0; /* when the position last moved */
  var lastAt = -1;
  var measured = -1e13;

  function total() {
    return (cur && cur.title.duration) || (isFinite(a.duration) ? a.duration : 0);
  }
  function at() {
    return cur ? cur.off + (cur.src && !cur.waits ? a.currentTime || 0 : 0) : 0;
  }
  function sounding() {
    return playing && !a.paused && !blocked && Date.now() - moved < 1500;
  }

  function url(q, extra) {
    return API + "/audio/" + cur.m + "?q=" + q + (extra || "");
  }

  /* Loads the title at `from` seconds, in the best format still untried. */
  function load(from) {
    var c = cur;
    if (most === "FLAC" && Date.now() - measured > 20 * 60000) {
      /* The driver allows the archived file: does this link carry it? */
      measured = Date.now();
      c.off = from;
      c.src = false;
      return F.measure(ROOT + "/api/shared/probe", function () {
        if (c === cur && !c.src) load(from);
      });
    }
    c.q = F.pick(most, c.skip);
    c.src = false;
    if (!c.q) return give("fail");
    if (F.whole(c.q)) {
      /* A finished file: byte ranges, so it is loaded whole and moved in. */
      c.waits = true;
      c.off = from;
      return whole(c, c.q, from, 0);
    }
    c.waits = false;
    c.off = from > 0.5 ? from : 0;
    set(url(c.q, c.off ? "&start=" + c.off.toFixed(2) : ""));
  }
  function whole(c, q, from, n) {
    ask(url(q, "&ready=1"), function (status, r) {
      if (c !== cur || c.q !== q || !c.waits) return;
      var said = r && r.ready;
      if (said === "ready") {
        c.waits = false;
        c.off = 0;
        c.from = from;
        return set(url(q));
      }
      if (said === "failed" || n > 90) {
        c.skip[F.kind(q)] = 1;
        return load(from);
      }
      setTimeout(function () {
        whole(c, q, from, n + 1);
      }, 1000);
    });
  }
  function set(src) {
    cur.src = true;
    moved = Date.now();
    lastAt = -1;
    a.src = src;
    a.load();
    if (playing) press();
  }
  /* play(), and what the browser thinks of it. */
  function press() {
    var p;
    try {
      p = a.play();
    } catch (e) {}
    if (p && p.then)
      p.then(
        function () {
          block(false);
        },
        function (e) {
          if (e && e.name === "NotAllowedError") block(true);
        }
      );
  }
  function block(on) {
    if (on === blocked) return;
    blocked = on;
    toggle(body, "blocked", on);
    $("go").disabled = !on;
    if (on) $("go").focus();
    kick();
  }

  function give(what) {
    event = what;
    if (cur) cur.over = true;
    a.pause();
    kick();
  }

  a.addEventListener("loadedmetadata", function () {
    if (cur && cur.from) {
      try {
        a.currentTime = cur.from;
      } catch (e) {}
      cur.from = 0;
    }
  });
  a.addEventListener("timeupdate", function () {
    if (!cur || a.currentTime === lastAt) return;
    lastAt = a.currentTime;
    moved = Date.now();
    if (a.currentTime > 1) {
      cur.tries = 0;
      F.played(cur.q);
    }
  });
  a.addEventListener("ended", function () {
    if (!cur || !cur.src || cur.over) return;
    /* A stream cut on the way ends early: go on from there, a few times. */
    if (total() && at() < total() - 6 && cur.tries < 3) {
      cur.tries++;
      return load(at());
    }
    give("end");
  });
  a.addEventListener("error", function () {
    var c = cur;
    if (!c || !c.src || c.over) return;
    var code = a.error ? a.error.code : 0;
    var from = at();
    c.src = false;
    if (code === 2 || code === 0) return again(c, from);
    /* « Not supported » is also what a refusal looks like: ask which. */
    ask(url(c.q, "&ready=1"), function (status, r) {
      if (c !== cur) return;
      if (status === 200 && r && r.ready === "ready") {
        F.failed(c.q);
        c.skip[F.kind(c.q)] = 1;
        load(from);
      } else if (status === 404 || status === 502 || (r && r.ready === "failed")) give("fail");
      else if (status === 410) gone();
      else again(c, from);
    });
  });
  function again(c, from) {
    c.off = from;
    c.waits = true; /* at() holds still */
    if (++c.tries > 12) return give("fail");
    setTimeout(function () {
      if (c === cur && !c.src) load(from);
    }, Math.min(8000, 700 * c.tries));
  }

  /* The sound stopped coming with the element still « playing ». */
  setInterval(function () {
    if (!cur || !cur.src || cur.over || !playing || blocked || a.paused) return;
    if (Date.now() - moved > 12000) {
      if (F.kind(cur.q) === "FLAC") F.slow();
      moved = Date.now();
      cur.tries++;
      load(at());
    }
  }, 2000);

  /* -- what the server says -------------------------------------------------------- */

  var timer = 0;
  var busy = false;
  var soon = false;
  var misses = 0;
  var over = false;

  function kick() {
    if (over) return;
    if (busy) {
      soon = true;
      return;
    }
    clearTimeout(timer);
    timer = setTimeout(sync, 0);
  }

  function sync() {
    busy = true;
    soon = false;
    var sent = { rid: rid, s: blocked ? "blocked" : sounding() ? "playing" : "loading" };
    var told = event;
    var pressed = key;
    if (cur) {
      sent.n = cur.n;
      sent.j = cur.j;
      sent.p = Math.round(at() * 1000) / 1000;
      sent.d = total();
      if (told) sent.e = told;
      if (pressed) sent.key = pressed;
    }
    post(API + "/sync", sent, function (status, r) {
      busy = false;
      if (over) return;
      if (status === 410 || status === 404) return gone();
      if (status !== 200 || !r) {
        misses++;
        toggle(body, "lost", misses > 1);
        timer = setTimeout(sync, Math.min(8000, 1000 * misses));
        return;
      }
      misses = 0;
      toggle(body, "lost", false);
      if (r.busy) {
        note("busy", "Cette diffusion est déjà ouverte", "Ferme l’autre écran pour continuer ici.");
        timer = setTimeout(sync, r.wait * 1000);
        return;
      }
      if (event === told) event = null;
      if (key === pressed) key = null;
      /* Something happened here since: this answer is the past. */
      if (event || key) return sync();
      apply(r);
      if (soon) return sync();
      timer = setTimeout(sync, r.wait * 1000);
    });
  }

  function apply(r) {
    var changed = !cur || !r.title || cur.n !== r.n;
    var asked = r.playing && !playing;
    playing = r.playing;
    show(r);
    try {
      a.volume = Math.max(0, Math.min(1, r.vol * (r.title && changed ? r.title.amp || 1 : (cur && cur.title.amp) || 1)));
    } catch (e) {}
    if (!r.title) {
      if (cur) {
        cur = null;
        a.pause();
      }
      most = r.q;
      return;
    }
    if (changed) {
      cur = { n: r.n, j: r.j, m: r.title.m, title: r.title, skip: {}, tries: 0, off: r.p };
      most = r.q;
      load(r.p);
    } else {
      if (r.q !== most) {
        most = r.q;
        if (F.pick(most, cur.skip) !== cur.q) load(at());
      }
      if (r.j !== cur.j) {
        cur.j = r.j;
        seek(r.p);
      }
      if (cur.over) {
        /* It ended here, and the server still has it: it said « again ». */
        if (asked) {
          cur.over = false;
          load(r.p);
        }
      } else if (playing && a.paused && cur.src && !blocked) press();
      else if (!playing && !a.paused) a.pause();
    }
    if (r.then && r.then !== cur.then) {
      cur.then = r.then;
      var q = F.pick(most, {});
      if (q && F.whole(q)) ask(API + "/audio/" + r.then + "?q=" + q + "&ready=1", function () {});
    }
  }
  function seek(t) {
    var r = t - cur.off;
    var s = isFinite(a.duration) ? a.seekable : a.buffered;
    if (cur.src && r >= 0)
      for (var i = 0; i < s.length; i++)
        if (s.start(i) <= r && r <= s.end(i)) {
          a.currentTime = r;
          moved = Date.now();
          return;
        }
    load(t);
  }

  function gone() {
    over = true;
    clearTimeout(timer);
    playing = false;
    cur = null;
    a.pause();
    a.removeAttribute("src");
    note("gone", "Cette diffusion est terminée", "");
    toggle(body, "lost", false);
    toggle(body, "blocked", false);
  }

  /* -- what is on the screen --------------------------------------------------------- */

  var shown = ""; /* the title on screen */
  var listed = "";
  var accent = [212, 255, 58];
  var side = 0;
  var fresh = 0;

  function show(r) {
    if (body.getAttribute("data-view") !== r.view) {
      body.setAttribute("data-view", r.view);
      if (viz) viz.on(r.view === "animation");
    }
    toggle(body, "paused", !r.playing);
    if (!r.title) {
      note("empty", "Prêt à diffuser", "Choisis un titre dans l’application.");
      shown = "";
      return;
    }
    note("");
    var id = r.n + r.title.m;
    if (id !== shown) {
      var first = !shown;
      shown = id;
      var stamp = ++fresh;
      toggle($("words"), "out", !first);
      setTimeout(
        function () {
          if (stamp !== fresh) return;
          $("title").textContent = r.title.title;
          $("artist").textContent = r.title.artist;
          var n = r.title.title.length;
          $("title").className = n > 60 ? "xlong" : n > 28 ? "long" : "";
          toggle($("words"), "out", false);
          paint();
        },
        first ? 0 : 220
      );
      cover(r.title.m, stamp);
      d.title = r.title.title + " · Neezer";
    }
    list(r.next || []);
  }

  function cover(m, stamp) {
    var img = new Image();
    img.onload = function () {
      if (stamp !== fresh) return;
      side = 1 - side;
      swap($("art"), img);
      ground(img);
    };
    img.onerror = function () {
      if (stamp !== fresh) return;
      side = 1 - side;
      swap($("art"), null);
      ground(null);
    };
    img.src = API + "/cover/" + m;
  }
  /* The new one fades in over the old one, which then leaves. */
  function swap(box, el) {
    var layer = d.createElement("div");
    layer.className = "layer";
    if (el) layer.appendChild(el);
    else layer.innerHTML = '<svg viewBox="0 0 24 24"><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>';
    var old = [];
    for (var i = 0; i < box.children.length; i++) old.push(box.children[i]);
    box.appendChild(layer);
    layer.offsetWidth; /* the transition starts from its first style */
    layer.className = "layer on";
    setTimeout(function () {
      for (var i = 0; i < old.length; i++) if (old[i].parentNode === box) box.removeChild(old[i]);
    }, 700);
  }
  /* The cover, out of focus: shrunk to a few pixels and stretched back, which
     costs a television nothing where a CSS blur of the whole screen does. */
  function ground(img) {
    var c = d.createElement("canvas");
    c.width = c.height = 48;
    var x = c.getContext("2d");
    if (img) {
      var s = d.createElement("canvas");
      s.width = s.height = 6;
      s.getContext("2d").drawImage(img, 0, 0, 6, 6);
      x.imageSmoothingEnabled = true;
      x.drawImage(s, 0, 0, 6, 6, -4, -4, 56, 56);
      accent = colour(img);
    } else {
      x.fillStyle = "#1e1e1b";
      x.fillRect(0, 0, 48, 48);
      accent = [212, 255, 58];
    }
    swap($("ground"), c);
    $("fill").style.backgroundColor = "rgb(" + accent.join(",") + ")";
  }
  /* The most coloured part of the cover, light enough to be read on dark. */
  function colour(img) {
    var c = d.createElement("canvas");
    c.width = c.height = 16;
    var best = [235, 235, 230];
    try {
      var x = c.getContext("2d");
      x.drawImage(img, 0, 0, 16, 16);
      var p = x.getImageData(0, 0, 16, 16).data;
      var top = 0.12;
      for (var i = 0; i < p.length; i += 4) {
        var hi = Math.max(p[i], p[i + 1], p[i + 2]);
        var lo = Math.min(p[i], p[i + 1], p[i + 2]);
        var v = hi ? ((hi - lo) / hi) * (0.35 + hi / 392) : 0;
        if (v > top) {
          top = v;
          best = [p[i], p[i + 1], p[i + 2]];
        }
      }
      var lum = 0.2126 * best[0] + 0.7152 * best[1] + 0.0722 * best[2];
      if (lum < 150) {
        var k = (150 - lum) / (255 - lum);
        for (i = 0; i < 3; i++) best[i] = Math.round(best[i] + (255 - best[i]) * k);
      }
    } catch (e) {}
    return best;
  }

  function list(rows) {
    var id = "";
    for (var i = 0; i < rows.length; i++) id += rows[i].m;
    if (id === listed) return;
    listed = id;
    var ol = $("next");
    toggle(ol, "out", true);
    setTimeout(function () {
      if (id !== listed) return;
      ol.innerHTML = "";
      for (var i = 0; i < rows.length; i++) {
        var li = d.createElement("li");
        var im = d.createElement("img");
        im.alt = "";
        im.onerror = function () {
          this.style.visibility = "hidden";
        };
        im.src = API + "/cover/" + rows[i].m;
        var t = d.createElement("div");
        var b = d.createElement("b");
        b.textContent = rows[i].title;
        var s = d.createElement("span");
        s.textContent = rows[i].artist;
        t.appendChild(b);
        t.appendChild(s);
        li.appendChild(im);
        li.appendChild(t);
        ol.appendChild(li);
      }
      toggle(ol, "out", false);
    }, 200);
  }

  function paint() {
    if (!cur) return;
    var T = total();
    var p = Math.min(at(), T || at());
    $("cur").textContent = fmt(p);
    $("dur").textContent = T ? fmt(T) : "";
    $("fill").style.webkitTransform = $("fill").style.transform = "scaleX(" + (T ? p / T : 0).toFixed(4) + ")";
  }
  setInterval(paint, 500);

  /* -- the animation: the record's own rings, moved by the sound ------------------------ */

  var viz = (function () {
    var c = $("viz");
    var x = c.getContext && c.getContext("2d");
    if (!x) return null;
    var N = 72;
    var level = [];
    var pulse = 0;
    var active = false;
    var last = 0;
    var ctx = null;
    var an = null;
    var bins = null;
    for (var i = 0; i < N; i++) level.push(0);

    /* The element goes through Web Audio only once the context really runs: a
       suspended one would take the sound away with it. */
    function listen() {
      if (ctx || calm) return;
      var AC = w.AudioContext || w.webkitAudioContext;
      if (!AC || !unlocked) return;
      try {
        ctx = new AC();
      } catch (e) {
        return;
      }
      var tries = 0;
      (function hook() {
        if (ctx.state === "running") {
          try {
            var s = ctx.createMediaElementSource(a);
            an = ctx.createAnalyser();
            an.fftSize = 2048;
            an.smoothingTimeConstant = 0.72;
            s.connect(an);
            an.connect(ctx.destination);
            bins = new Uint8Array(an.frequencyBinCount);
          } catch (e) {
            an = null;
          }
          return;
        }
        if (ctx.resume) ctx.resume();
        if (++tries < 20) setTimeout(hook, 250);
      })();
    }

    function read(t) {
      var i;
      var go = sounding();
      if (an && go) {
        an.getByteFrequencyData(bins);
        var hz = ctx.sampleRate / 2 / bins.length;
        for (i = 0; i < N; i++) {
          /* 40 Hz to 12 kHz, as the ear spaces it. */
          var lo = Math.floor((40 * Math.pow(300, i / N)) / hz);
          var hi = Math.max(lo + 1, Math.floor((40 * Math.pow(300, (i + 1) / N)) / hz));
          var v = 0;
          for (var k = lo; k < hi && k < bins.length; k++) v = Math.max(v, bins[k]);
          v = Math.pow(v / 255, 1.6) * (0.75 + (0.5 * i) / N);
          level[i] += (v - level[i]) * (v > level[i] ? 0.55 : 0.16);
        }
      } else {
        for (i = 0; i < N; i++) {
          var u = go ? 0.2 + 0.12 * Math.sin(t / 900 + i / 5) + 0.08 * Math.sin(t / 530 - i / 3) : 0.02;
          level[i] += (u - level[i]) * 0.06;
        }
      }
      var low = (level[1] + level[2] + level[3] + level[4]) / 4;
      pulse += (low - pulse) * (low > pulse ? 0.5 : 0.1);
    }

    function draw(t) {
      if (!active) return;
      w.requestAnimationFrame(draw);
      if (t - last < 30 || d.hidden) return; /* 30 a second is what a television gives */
      last = t;
      read(t);
      var S = c.width;
      var m = S / 2;
      var r0 = S * 0.212;
      var rgb = accent.join(",");
      x.clearRect(0, 0, S, S);
      x.lineCap = "round";
      var i, k, h, th, cs, sn;
      for (k = 0; k < 4; k++) {
        x.beginPath();
        x.arc(m, m, r0 * (1.5 + k * 0.14) + pulse * S * 0.03 * (k + 1), 0, 6.2832);
        x.strokeStyle = "rgba(" + rgb + "," + (0.2 - k * 0.042).toFixed(3) + ")";
        x.lineWidth = S / 420;
        x.stroke();
      }
      x.lineWidth = S / 130;
      x.strokeStyle = "rgb(" + rgb + ")";
      x.beginPath();
      for (i = 0; i < N * 2; i++) {
        h = level[i < N ? i : 2 * N - 1 - i];
        th = Math.PI / 2 + ((i + 0.5) * Math.PI) / N;
        cs = Math.cos(th);
        sn = Math.sin(th);
        x.moveTo(m + cs * r0 * 1.08, m + sn * r0 * 1.08);
        k = r0 * 1.08 + S / 200 + h * S * 0.17;
        x.lineTo(m + cs * k, m + sn * k);
      }
      x.stroke();
      if (calm) active = false;
    }
    return {
      on: function (yes) {
        if (yes) listen();
        if (yes === active) return;
        active = yes;
        if (yes) w.requestAnimationFrame(draw);
      },
      fit: function () {
        c.width = c.height = Math.min(900, Math.round(Math.min(w.innerWidth, w.innerHeight) * 1.02));
      },
      unlocked: function () {
        if (active) listen();
      },
    };
  })();

  /* -- the start ------------------------------------------------------------------------ */

  /* 0.1 s of silence: whether sound may start without a press is known before
     somebody, in another room, chooses the first title. */
  var SILENCE = "data:audio/wav;base64,UklGRkYDAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgAZGF0YSIDAACA" + new Array(268).join("gICA");
  function unlock() {
    var p;
    a.src = SILENCE;
    try {
      p = a.play();
    } catch (e) {}
    if (p && p.then)
      p.then(ready, function (e) {
        if (e && e.name === "NotAllowedError") block(true);
        else ready();
      });
    else
      setTimeout(function () {
        if (a.paused && !a.currentTime && !cur) block(true);
        else ready();
      }, 600);
  }
  function ready() {
    unlocked = true;
    if (viz) viz.unlocked();
  }
  function go() {
    unlocked = true;
    block(false);
    if (cur) press();
    else unlock();
    if (viz) viz.unlocked();
    awake();
  }
  $("go").addEventListener("click", go);

  function awake() {
    try {
      if (w.navigator.wakeLock) w.navigator.wakeLock.request("screen").then(null, function () {});
    } catch (e) {}
  }
  d.addEventListener("visibilitychange", function () {
    if (!d.hidden) {
      awake();
      kick();
    }
  });
  w.addEventListener("online", kick);
  w.addEventListener("resize", size);

  /* A remote control: OK, play, pause, stop. Nothing else moves the music from
     here — whoever holds the link is not whoever drives. */
  var KEYS = { 13: "toggle", 32: "toggle", 179: "toggle", 10252: "toggle", 415: "play", 19: "pause", 413: "pause" };
  d.addEventListener("keydown", function (e) {
    var what = KEYS[e.keyCode];
    if (!what || !API) return;
    e.preventDefault();
    if (blocked) return go();
    if (!cur || (what === "play" && playing) || (what === "pause" && !playing)) return;
    key = "toggle";
    playing = !playing;
    if (playing) press();
    else a.pause();
    toggle(body, "paused", !playing);
    kick();
  });

  w.addEventListener("pagehide", function () {
    if (over || !API || !w.navigator.sendBeacon) return;
    w.navigator.sendBeacon(API + "/sync", JSON.stringify({ rid: rid, bye: 1 }));
  });
  w.addEventListener("pageshow", function (e) {
    if (e.persisted) kick();
  });

  size();
  if (!API) return pair();
  F.init(a);
  sync();
  unlock();
  awake();
})();
