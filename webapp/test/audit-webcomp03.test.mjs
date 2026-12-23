// Audit lot webcomp03 (2026-12): the source-level guards of fixes whose behaviour
// was checked in headless Chromium (one Escape closes only the top layer, the
// onboarding account poll survives the background, the previous artist never
// stays under a new track, « Déplacer vers » takes the focus, Mes comptes keeps
// following an import, the party QR is asked again). The browser checks are
// described in the PR; these lines fail if the mechanism is taken out.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const SRC = process.env.SRC ? new URL("file://" + process.env.SRC.replace(/\/?$/, "/")) : new URL("../src/", import.meta.url);
const read = (p) => readFileSync(new URL(p, SRC), "utf8");
const script = (src) => src.slice(0, src.indexOf("</script>", src.lastIndexOf("<script")));

test("the lyric card and the party sheet take Escape in the capture phase and stop it", () => {
  for (const f of ["components/LyricCard.svelte", "components/PartySheet.svelte"]) {
    const src = read(f);
    assert.match(src, /<svelte:window on:keydown\|capture=\{onKey\} \/>/, `${f}: capture listener`);
    const onKey = src.slice(src.indexOf("function onKey("), src.indexOf("function onKey(") + 400);
    assert.match(onKey, /stopImmediatePropagation\(\)/, `${f}: the full-screen player must not see the key`);
  }
});

test("« Déplacer vers » focuses its pane and leaves the keys to the sheet stacked over it", () => {
  const src = script(read("components/MoveToFolderSheet.svelte"));
  assert.match(src, /manyTargets \? searchEl : sheetEl/);
  assert.doesNotMatch(src, /manyTargets \? searchEl : sheet;/);
  assert.match(src, /if \(!target \|\| e\.defaultPrevented \|\| \$folderSheet\) return;/);
});

test("the phone player's À propos panel unmounts after the delay its caller asks for", () => {
  const src = script(read("components/MobileNowPlaying.svelte"));
  const close = src.slice(src.indexOf("function closeMore("), src.indexOf("onDestroy(", src.indexOf("function closeMore(")));
  assert.match(close, /\}, delay\);/);
  assert.doesNotMatch(close, /\}, 320\);/);
});

test("the carousel's slots are rebuilt only when the queue or the index changes", () => {
  const src = script(read("components/MobileNowPlaying.svelte"));
  assert.match(src, /\$: if \(q !== slotsQ \|\| idx !== slotsIdx \|\| sense !== slotsSense\)/);
  assert.doesNotMatch(src, /\$: slots = \(\(\) =>/);
});

test("the artist card names which artist it describes and goes when the new one fails", () => {
  const src = script(read("components/NowPlayingMore.svelte"));
  assert.match(src, /\$: aboutStale = !!about && aboutFor !== artistId;/);
  const load = src.slice(src.indexOf("async function loadAbout("), src.indexOf("function playAll("));
  assert.match(load, /catch \{[\s\S]*about = null;/, "a failed answer for THIS artist clears the previous one");
  const markup = read("components/NowPlayingMore.svelte");
  assert.match(markup, /class:stale=\{aboutStale\}/);
  assert.match(markup, /inert=\{aboutStale\}/);
});

test("the onboarding account poll comes back with the page and never wipes the cards", () => {
  const src = read("components/OnboardingAccount.svelte");
  const vis = src.slice(src.indexOf("function onVisibility("), src.indexOf("function failureFor("));
  assert.match(vis, /setTimeout\(pollAccounts, 0\)/, "visible again: read the account at once");
  assert.match(vis, /stopAccountPoll\(\)/, "hidden: nothing is asked");
  assert.match(src, /await loadOptions\(\{ quiet: true \}\)/);
  assert.match(src, /if \(quiet && opts\) \{/);
  assert.match(src, /<LoadFailed\s+error=\{loadError\}/, "the failure block is given the error, so it says the cause");
  assert.match(src, /ACCOUNT_BACKOFF_MAX/);
});

test("Mes comptes drops a read older than a change made since, and follows a started import", () => {
  const src = script(read("components/MyAccounts.svelte"));
  assert.match(src, /if \(mine !== readSeq\) return;/);
  const imp = src.slice(src.indexOf("async function importNow("), src.indexOf("async function link("));
  assert.match(imp, /invalidateReads\(\);/);
  assert.match(imp, /schedule\(true\);/);
});

test("the party sheet asks for a failed QR again at the next opening and names a start failure", () => {
  const src = read("components/PartySheet.svelte");
  assert.match(src, /if \(qrFailed\) \{\s*qrFailed = false;\s*qrFor = null;/);
  assert.match(src, /Impossible de démarrer la soirée : \$\{cause\}/);
  assert.match(src, /QR indisponible hors ligne/);
});
