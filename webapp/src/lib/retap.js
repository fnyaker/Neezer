// A link to the screen you are already on brings that screen back to its top.
//
// Tapping the current tab again scrolls to the top in every established app
// (iOS's tab bar, Android's bottom navigation, Spotify, YouTube Music, Deezer):
// the person's hand is already on the tab. Here a hash link to the current
// route did nothing at all (no hashchange), so the long scroll back up was the
// only way. One listener covers the phone's tab bar, the sidebar and the brand,
// with no new control on screen and no request.
import { scrollBehavior } from "./motion.js";
import { resumeTab } from "./nav.js";

// A tab whose screen keeps something (`data-tab` on its links: Explorer and its
// search). From another screen it comes back as it was left; tapped again while
// shown, it goes back to its first screen, which the screen does itself.
const homes = new Map(); // route -> the screen's own way home

/** The screen of tab `route` is up: `home` runs when the tab is tapped again. */
export function onTabHome(route, home) {
  homes.set(route, home);
  return () => {
    if (homes.get(route) === home) homes.delete(route);
  };
}

// Is the location `hash` on tab `route` or below it ("/search/daft")?
export function inTab(route, hash) {
  const at = routeOf(hash || "#/").split("?")[0];
  return at === route || at.startsWith(route + "/");
}

// The route a link or a location hash names: "#/library?x" -> "/library?x".
export function routeOf(hash) {
  if (typeof hash !== "string") return null;
  const at = hash.indexOf("#");
  const h = at >= 0 ? hash.slice(at + 1) : hash;
  return h === "" ? "/" : h;
}

// Is `href` (an <a>'s attribute) the screen the location already shows?
export function linksHere(href, locationHash) {
  if (!href || !href.startsWith("#")) return false;
  return routeOf(href) === routeOf(locationHash || "#/");
}

let installed = false;

// `getScroller` is the shell's scrolling element (App's <main>), a getter
// because it does not exist while the login screen is up.
export function installRetapTop(getScroller) {
  if (installed || typeof document === "undefined") return;
  installed = true;
  // CAPTURE phase: the router's `use:link` calls preventDefault on every link
  // it owns, so a bubbling listener could never tell its links from a screen
  // that handled the click. Same-hash links change nothing in the router
  // (setting the same hash fires no hashchange), so this is the only effect.
  document.addEventListener(
    "click",
    (e) => {
      // A new tab, a modified click.
      if (e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
      const a = e.target?.closest?.("a[href]");
      if (!a || a.target === "_blank") return;
      const tab = a.dataset?.tab;
      if (tab) {
        if (inTab(tab, window.location.hash)) homes.get(tab)?.();
        else resumeTab(tab);
      }
      if (!linksHere(a.getAttribute("href"), window.location.hash)) return;
      const el = getScroller();
      if (!el || el.scrollTop <= 0) return;
      // <main> is `scroll-behavior: smooth`: eco and reduced motion JUMP, so
      // their "auto" is spelled "instant" (lib/nav.js does the same).
      el.scrollTo({
        top: 0,
        left: 0,
        behavior: scrollBehavior() === "smooth" ? "smooth" : "instant",
      });
    },
    true
  );
}
