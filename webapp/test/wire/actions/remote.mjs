// Remote control, the OWNER's side, as the SPA lends its player (the reference),
// recorded by test/wire/run.mjs. The native half: the `remote` part of
// mobile/rust/crates/nz-core/tests/wire_party.rs.
//
// Inventory: docs/parity/08-party-remote-misc.md, rows R7, R9, R10, R12.
// This device's id is pinned (`remote.device`, lib/remote/device.js) to a hex
// word, so the host's routes compare by shape (`{id}`) on both halves; the
// native test pins the same key in its store.
//
// Left out (`ignore`): the host's command poll (`/remote/host/<dev>/poll`, every
// 1.5 s: its count is the run's length). What stays in is what the row is
// about: the list read when the sheet opens, the link, the state the lent
// player PUBLISHES — once, then nothing while nothing changes (the heartbeat is
// 15 s away) — the list read when the sheet opens again, and « Tout couper ».

const DEVICE = "0123456789abcdef01";
const ignore = ["/api/remote/host/{id}/poll", "/api/remote/devices"];

/** « Appareils », then the door to the links. */
async function lendDoor(page) {
  await page.getByRole("button", { name: /^Appareils/ }).first().click();
  await page.getByRole("button", { name: "Prêter ce lecteur par un lien" }).click();
  // One sheet at a time: the first is gone before the second is used.
  await page.getByRole("dialog", { name: "Appareils" }).waitFor({ state: "detached" });
}

/** The lent player's publishes since `from`, as the page sent them. */
function publishes(page) {
  const seen = [];
  page.on("request", (r) => {
    const path = new URL(r.url()).pathname;
    if (r.method() === "POST" && /^\/api\/remote\/host\/[^/]+$/.test(path)) seen.push(Date.now());
  });
  return seen;
}

export const actions = [
  {
    // Lend, sit idle, open the sheet again, cut everything: ONE action, because
    // a lent page polls every 1.5 s and is never quiet until the loops stop.
    name: "lend-cut",
    web:
      "webapp/src/components/RemoteSheet.svelte:118 create (« Créer le lien ») → api.remoteCreate → hoststate.js#startHosting → host.js#publish; " +
      "RemoteSheet.svelte:97 load on open; RemoteSheet.svelte:168 cutEverything (« Tout couper », « Confirmer ») → host.js#cutAll → api.remoteRevokeDevice",
    ignore,
    async setup({ page }) {
      await page.evaluate((id) => localStorage.setItem("remote.device", id), DEVICE);
      await page.reload();
      await page.getByRole("button", { name: "Appareils" }).first().waitFor();
    },
    async run({ page }) {
      const seen = publishes(page);
      await lendDoor(page);
      // The sheet reads the list when it opens: in the recording, as the open
      // that starts this action.
      await page.getByRole("button", { name: /Créer le lien/ }).waitFor();
      const created = page.waitForResponse((r) => r.request().method() === "POST" && new URL(r.url()).pathname === "/api/remote/links");
      await page.getByRole("button", { name: /Créer le lien/ }).click();
      await created;
      // The first publish (state, queue, settings), then four polls' worth of
      // nothing changing: an idle lent player says nothing more.
      const t0 = Date.now();
      while (!seen.length && Date.now() - t0 < 10000) await page.waitForTimeout(50);
      if (!seen.length) throw new Error("the lent player never published");
      // The sheet is closed meanwhile: open, it re-reads the list every 4 s
      // (RemoteSheet.svelte#start), and that count would be the run's length.
      await page.getByRole("button", { name: "Fermer" }).click();
      await page.getByRole("button", { name: /Créer le lien/ }).waitFor({ state: "detached" });
      await page.waitForTimeout(6000);
      // Opened again: ONE read of the list, then « Tout couper » at once.
      const listed = page.waitForResponse((r) => r.request().method() === "GET" && new URL(r.url()).pathname === "/api/remote/links");
      await lendDoor(page);
      await listed;
      await page.getByRole("button", { name: "Tout couper" }).click();
      const cut = page.waitForResponse((r) => r.request().method() === "DELETE" && new URL(r.url()).pathname === "/api/remote/links");
      await page.getByRole("button", { name: /Confirmer/ }).click();
      await cut;
      // Closed again, for the same reason: its next read is a clock's, not this action's.
      await page.getByRole("button", { name: "Fermer" }).click();
      console.log(`  remote/lend-cut: ${seen.length} publish(es) in ${((Date.now() - t0) / 1000).toFixed(1)} s lent`);
    },
  },
];
