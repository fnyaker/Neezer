// The listen party, as the SPA hosts and joins it (the reference), recorded by
// test/wire/run.mjs. The native half: mobile/rust/crates/nz-core/tests/wire_party.rs.
//
// Inventory: docs/parity/08-party-remote-misc.md, rows P1, P6, P9, P11, P15.
// Seed (run.mjs SEED) plus `--party-ids` (tools/perf_api.py, « party wire
// contracts »): the party's ids are numbered instead of drawn, so they are hex
// and a contract compares them by shape (`{id}`) on both halves.
//
// What a contract leaves out (`ignore`), and why: the party's clock probes
// (`clock.js`: a burst of twelve, then one every 2 s — a count that depends on
// the run's timing, not on the action) and the guest's poll of the timeline
// (`GET /api/party/<id>`, once a second: `$` holds the rule to that one path, so
// the guest's `/join` and `/leave` beneath it stay in). The poll's own query is
// asserted by the native test against the web's rule (`guest.js#poll`).
//
// Every `run` ends on an EVENT (a request seen, a line on screen), then run.mjs
// lets the page go quiet.

const server = ["--party-ids"];
const hostIgnore = ["/api/party/{id}/clock"];
const guestIgnore = ["/api/party/{id}/clock", "/api/party/{id}$", "/api/party/{id}/chunk/", "/api/party/{id}/cover/"];

/** A party request whose body says `pred`, seen by the page. */
function partyPost(page, suffix, pred = () => true, timeout = 20000) {
  return page.waitForRequest(
    (r) => {
      if (r.method() !== "POST" || !new URL(r.url()).pathname.endsWith(suffix)) return false;
      let body = null;
      try {
        body = JSON.parse(r.postData() || "null");
      } catch {
        return false;
      }
      return pred(body);
    },
    { timeout },
  );
}

/** « Listen party » in the player bar, then « Démarrer la party »: the party is
 *  created, and its first line (nothing plays: `{track: null, playing: false}`)
 *  goes out once the clock knows the server. */
async function startParty(page) {
  await page.getByRole("button", { name: "Listen party" }).first().click();
  const first = partyPost(page, "/state", (b) => b && "track" in b);
  await page.getByRole("button", { name: /Démarrer la party/ }).click();
  await first;
  await page.getByText(/En direct/).first().waitFor();
}

/** The owner's party, made and given a paused title by a second client of the
 *  same account (the host's `POST /api/party` and its line, the way host.js
 *  sends them), then opened as a guest. Done in `setup`: the fixture's requests
 *  are not the guest's. */
async function openAsGuest(ctx) {
  const { page, base } = ctx;
  const started = await page.request.fetch(`${base}/api/party`, { method: "POST", data: {} });
  if (!started.ok()) throw new Error(`the host's start answered ${started.status()}`);
  const party = await started.json();
  const favorites = await (await page.request.fetch(`${base}/api/me/favorites`)).json();
  const first = (Array.isArray(favorites) ? favorites : favorites.tracks || favorites.items || [])[0];
  if (!first) throw new Error("the seed has no favourite to publish");
  const clock = await (await page.request.fetch(`${base}/api/party/${party.id}/clock`)).json();
  const line = await page.request.fetch(`${base}/api/party/${party.id}/state`, {
    method: "POST",
    data: {
      track: { id: first.id, title: first.title, artist: "", album: "", duration: first.duration || 180, podcast: false, gain: null },
      playing: false,
      buf: false,
      t: clock.t1,
      p: 42.5,
      xfade: 0,
      next: null,
      norm: "off",
    },
  });
  if (!line.ok()) throw new Error(`the host's line answered ${line.status()} ${await line.text()}`);
  ctx.party = { id: party.id, title: first.title };
  await page.goto(`${base}/app/#/party/${party.id}`);
  await page.getByRole("button", { name: /Rejoindre l'écoute/ }).waitFor();
}

export const actions = [
  {
    name: "start",
    web: "webapp/src/components/PartySheet.svelte:79 start (« Démarrer la party ») → host.js:66 startParty → api.partyStart; host.js#measure, nothing playing → flush {track: null, playing: false}",
    server,
    ignore: hostIgnore,
    async run({ page }) {
      await startParty(page);
    },
  },
  {
    // The bug this row was opened for (P6): the heartbeat is `{hb: 1}` ALONE.
    // The server (`party.py#party_publish`) takes a body that carries `track` as
    // a timeline — a heartbeat with `"track": null` is "nothing plays", and the
    // guests lose the title.
    name: "heartbeat",
    web: "webapp/src/lib/party/host.js:525 heartbeat (every HEARTBEAT_MS = 10 s, when 8 s passed without a publish) → api.partyPublish(id, {hb: 1})",
    server,
    ignore: hostIgnore,
    async setup({ page }) {
      await startParty(page);
    },
    async run({ page }) {
      await partyPost(page, "/state", (b) => b && b.hb, 15000);
    },
  },
  {
    name: "end",
    web: "webapp/src/components/PartySheet.svelte:92 end (« Terminer la party », then « Confirmer ») → host.js:97 endParty → api.partyEnd",
    server,
    ignore: hostIgnore,
    async setup({ page }) {
      await startParty(page);
    },
    async run({ page }) {
      await page.getByRole("button", { name: /Terminer la party/ }).click();
      const gone = page.waitForRequest((r) => r.method() === "DELETE" && /\/api\/party\/[^/]+$/.test(new URL(r.url()).pathname));
      await page.getByRole("button", { name: /Confirmer/ }).click();
      await gone;
    },
  },
  {
    // Joining and leaving are ONE action: once joined, the guest polls once a
    // second and the page is never quiet until it leaves.
    name: "join-leave",
    web: "webapp/src/routes/Party.svelte:98 join (« Rejoindre l'écoute ») → guest.js:73 joinParty → takeSeat POST /join {name}; Party.svelte:107 leave (« Quitter ») → guest.js#leaveBeacon sendBeacon /leave",
    server,
    ignore: guestIgnore,
    setup: openAsGuest,
    async run({ page }) {
      const seated = page.waitForResponse((r) => r.request().method() === "POST" && new URL(r.url()).pathname.endsWith("/join"));
      await page.locator('input[placeholder="Invité"]').fill("Salon");
      await page.getByRole("button", { name: /Rejoindre l'écoute/ }).click();
      await seated;
      // A poll that carries the seat (`?l=`) has been answered: the guest is in.
      await page.waitForResponse((r) => r.request().method() === "GET" && new URL(r.url()).searchParams.has("l"), { timeout: 20000 });
      const left = page.waitForRequest((r) => r.method() === "POST" && new URL(r.url()).pathname.endsWith("/leave"));
      await page.getByRole("button", { name: "Quitter la party" }).click();
      await left;
    },
  },
];
