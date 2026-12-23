// First: a short link that arrived as "/app/rc/<token>" becomes the route it
// names before anything reads the location (lib/linkrescue.js).
import "./lib/linkrescue.js";
import "./app.css";
import "./lib/studio.css";
// After the design sheet, on purpose: the phone frame's structure tokens and
// safe areas (mini player + tab bar heights) must win over the desktop ones.
import "./mobile.css";
import { mount } from "svelte";
import App from "./App.svelte";
import { dropFreshMarker } from "./lib/hardreload.js";
import { initTheme } from "./lib/theme.js";
import { installLongPress } from "./lib/longpress.js";

dropFreshMarker();
// The theme (Encre / Papier / Pochette) before the first screen is built:
// index.html has already put the attribute on <html> to avoid a flash, this
// re-reads it, keeps <meta name="theme-color"> honest and starts the sleeve
// colour watch Pochette needs.
initTheme();
// iPhone: a finger held on a title opens its menu, as everywhere else.
installLongPress();

// Note: the Android app (android/) needs no webapp-side bridge — it injects a
// navigator.mediaSession shim into its WebView and feeds off the mediaSession
// metadata/state/handlers Player.svelte already maintains.

// Svelte 5 mounting API. The old `new App({ target })` form doesn't establish a
// root effect context, which leaves library deriveds/effects (e.g. svelte-spa-
// router's runes-based `router`) orphaned and crashes the boot.
const app = mount(App, { target: document.getElementById("app") });

// The app core (Rust: the lists' index, the clocks the lyrics, the animations
// and the listen party share) — a few dozen kilobytes, fetched once the first
// screen has painted so it never competes with it, and cached with the build.
// Nothing waits on it: a list searched in the first instant falls back to the
// old path, and the output clock simply has no reading yet.
const warmCore = () => import("./lib/appcore/core.js").then((m) => m.loadAppCore()).catch(() => {});
if ("requestIdleCallback" in window) requestIdleCallback(warmCore, { timeout: 1500 });
else setTimeout(warmCore, 300);

// A preset changed offline, in a session closed before the network came back: it
// leaves now. Nothing waiting, nothing loaded.
try {
  const { pending } = JSON.parse(localStorage.getItem("fx.presetsSync")) || {};
  if (pending && Object.values(pending).some((p) => !p.refused))
    setTimeout(() => import("./lib/presetaccount.js").then((m) => m.start()).catch(() => {}), 4000);
} catch {
  /* nothing was ever exchanged */
}

// Register the PWA service worker (installability + offline shell). Scope /app/.
// Dev (`npm run dev`) has no sw.js, so registration just fails silently.
if ("serviceWorker" in navigator) {
  window.addEventListener("load", () => {
    navigator.serviceWorker.register("/app/sw.js", { scope: "/app/" }).catch(() => {});
  });
}

export default app;
