// The account's presets on the device (lib/presetsync.js). Two devices and an
// account are played as the server plays them (tests/test_sound_presets.py); every
// step is also written to test/vectors/presetsync.json, which the phone's Rust
// (`nz-core/src/audiofx/account.rs`) must answer with the same words.
//
//   UPDATE=1 node --test test/presetsync.test.mjs     writes the table
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync, writeFileSync } from "node:fs";
import { forUser, merged, note, outgoing, signature, unsent } from "../src/lib/presetsync.js";

const FILE = new URL("./vectors/presetsync.json", import.meta.url);
const steps = [];
const copy = (x) => JSON.parse(JSON.stringify(x));

const row = (id, name, more = {}) => ({
  id, name, eq: true, bands: [6, 0, 0, 0, 0, 0, 0, 0, 0, 0], bass: 0.2, norm: "medium", gain: -3, gainAuto: false, ...more,
});

/** One device: its list, its state, and what it exchanges. */
class Device {
  constructor(list = []) {
    this.list = list;
    this.state = null;
  }
  visit(user) {
    const was = { state: this.state, list: this.list };
    const got = forUser(this.state, this.list, user);
    steps.push(copy({ op: "forUser", ...was, user, out: got }));
    ({ state: this.state, list: this.list } = got);
    return this;
  }
  at(now, change) {
    if (change) this.list = change(this.list);
    const was = { state: this.state, list: this.list };
    this.state = note(this.state, this.list, now);
    steps.push(copy({ op: "note", ...was, now, out: this.state }));
    return this;
  }
  send() {
    const rows = outgoing(this.state, this.list);
    steps.push(copy({ op: "outgoing", state: this.state, list: this.list, out: rows }));
    return { rows, sent: this.state };
  }
  take(answer, sent) {
    const was = { state: this.state, list: this.list };
    const got = merged(this.state, this.list, answer, sent);
    steps.push(copy({ op: "merged", ...was, answer, sent, out: got }));
    ({ state: this.state, list: this.list } = got);
    return this;
  }
  sync(account) {
    const { rows, sent } = this.send();
    return this.take(account.put(rows || []), sent);
  }
  names() {
    return this.list.map((p) => p.name);
  }
}

/** The server's merge, in the few lines this side needs. */
class Account {
  rows = new Map();
  limit = 200;
  put(rows) {
    const refused = [];
    for (const r of rows) {
      const was = this.rows.get(r.id);
      if (was && r.at <= was.at) continue;
      const live = [...this.rows.values()].filter((x) => !x.gone && x.id !== r.id);
      if (!r.gone && !was && live.some((x) => signature(x).toLowerCase() === signature(r).toLowerCase())) continue;
      if (!r.gone && (!was || was.gone) && live.length >= this.limit) {
        refused.push(r.id);
        continue;
      }
      let name = r.name;
      for (let n = 2; !r.gone && live.some((x) => x.name.toLowerCase() === name.toLowerCase()); n++) name = `${r.name} ${n}`;
      this.rows.set(r.id, { ...r, name });
    }
    return { presets: [...this.rows.values()].filter((x) => !x.gone).map((x) => ({ fav: false, normStep: "", ...x })), refused };
  }
}

test("the phone and the browser meet the account: nothing doubled, nothing lost", () => {
  const account = new Account();
  const phone = new Device([row("p1", "Casque"), row("p2", "Voiture")]).visit("me").at(1000).sync(account);
  const web = new Device([row("w1", "casque"), row("w2", "Voiture", { bass: 1 }), row("w3", "Nuit")]);
  web.visit("me").at(2000).sync(account);
  assert.deepEqual(web.names().sort(), ["Casque", "Nuit", "Voiture", "Voiture 2"]);
  assert.equal(unsent(web.state), false);
  phone.at(3000).sync(account);
  assert.deepEqual(phone.names(), ["Casque", "Voiture", "Voiture 2", "Nuit"], "the phone keeps its own order");
  // The next visit is a read, not a write.
  assert.equal(phone.at(4000).send().rows, null);
});

test("a deletion does not come back from the other device, « Annuler » does", () => {
  const account = new Account();
  const phone = new Device([row("p1", "Casque")]).visit("me").at(1000).sync(account);
  const web = new Device().visit("me").at(1000).sync(account);
  assert.deepEqual(web.names(), ["Casque"]);
  web.at(2000, () => []).sync(account);
  phone.at(3000).sync(account);
  assert.deepEqual(phone.names(), [], "the phone lets it go");
  web.at(4000, () => [row("p1", "Casque")]).sync(account);
  phone.at(5000).sync(account);
  assert.deepEqual(phone.names(), ["Casque"]);
});

test("the last change wins, even from a device whose clock is late", () => {
  const account = new Account();
  const phone = new Device([row("p1", "Casque")]).visit("me").at(1000).sync(account);
  const web = new Device().visit("me").at(1000).sync(account);
  phone.at(900000, (l) => [{ ...l[0], bass: 0.9 }]).sync(account);
  web.at(901000).sync(account);
  // The browser's clock is an hour behind: it changes what it has just seen.
  web.at(5, (l) => [{ ...l[0], bass: 0.4 }]).sync(account);
  phone.at(902000).sync(account);
  assert.equal(phone.list[0].bass, 0.4);
});

test("offline: the changes wait, and what moved during the exchange still goes", () => {
  const account = new Account();
  const web = new Device([row("p1", "Casque")]).visit("me").at(1000).sync(account);
  web.at(2000, (l) => [...l, row("p2", "Train")]);
  web.at(3000, (l) => l.map((p) => (p.id === "p2" ? { ...p, fav: true } : p)));
  const { rows, sent } = web.send();
  assert.deepEqual(rows.map((r) => [r.id, r.at, r.fav]), [["p2", 3000, true]], "one row, its last state");
  // While the answer travels, another change.
  web.at(3500, (l) => l.map((p) => (p.id === "p2" ? { ...p, name: "Métro" } : p)));
  web.take(account.put(rows), sent);
  assert.deepEqual(web.names(), ["Casque", "Métro"]);
  assert.equal(unsent(web.state), true);
  web.sync(account);
  assert.equal(unsent(web.state), false);
  assert.equal(account.rows.get("p2").name, "Métro");
});

test("a full account refuses once: the preset stays here and is not sent again and again", () => {
  const account = new Account();
  account.limit = 1;
  const web = new Device([row("p1", "Casque"), row("p2", "Nuit")]).visit("me").at(1000).sync(account);
  assert.deepEqual(web.names(), ["Casque", "Nuit"]);
  assert.equal(web.at(2000).send().rows, null);
  // Room again: it goes with the change that made it.
  web.at(3000, (l) => l.slice(1)).sync(account);
  assert.deepEqual([...account.rows.values()].filter((r) => !r.gone).map((r) => r.name), ["Nuit"]);
});

test("another account on the same device takes what nobody else holds", () => {
  const mine = new Account();
  const web = new Device([row("p1", "Casque")]).visit("me").at(1000).sync(mine);
  web.at(2000, (l) => [...l, row("p2", "Hors ligne")]);
  web.visit("her").at(3000);
  assert.deepEqual(web.names(), ["Hors ligne"]);
  web.sync(new Account());
  assert.deepEqual(web.names(), ["Hors ligne"]);
  assert.deepEqual(new Device().visit("me").at(4000).sync(mine).names(), ["Casque"], "the first account kept its own");
});

test("an old deletion beats a device that meets the account for the first time", () => {
  const account = new Account();
  account.put([{ id: "p1", at: 50, gone: true }]);
  const old = new Device([row("p1", "Casque")]).visit("me").at(1000).sync(account);
  assert.deepEqual(old.names(), []);
});

test("the table the phone is held to", () => {
  const text = `[\n${steps.map((s) => JSON.stringify(s)).join(",\n")}\n]\n`;
  if (process.env.UPDATE) writeFileSync(FILE, text);
  assert.equal(readFileSync(FILE, "utf8"), text, "run with UPDATE=1 and test the Rust side");
});
