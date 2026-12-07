// Réglages → « Appareils et amis » (LanSettings.svelte, lib/lanrows.js): a
// refusal undoes ONE row, never the other rows' successes; a friend added twice
// is one row; a ticked playlist stays a {id, title} pair the picker can read.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import * as lan from "../src/lib/lan.js";
import { putBack, putFriendBack, setFriendScope, upsertFriend } from "../src/lib/lanrows.js";

const screen = readFileSync(new URL("../src/components/LanSettings.svelte", import.meta.url), "utf8");

test("adding an account already listed replaces its row, never a second one", () => {
  const friends = {
    shares_to: [
      { user_id: "u1", name: "Marie", all: true, playlists: [] },
      { user_id: "u2", name: "Léo", all: false, playlists: [] },
    ],
    trusted_by: [],
  };
  const again = upsertFriend(friends, { user_id: "u1", name: "Marie", all: true, playlists: [] });
  assert.equal(again.shares_to.length, 2);
  assert.deepEqual(
    again.shares_to.map((f) => f.user_id),
    ["u1", "u2"],
    "the row keeps its place"
  );
  const added = upsertFriend(friends, { user_id: "u3", name: "Ana", all: false, playlists: [] });
  assert.deepEqual(added.shares_to.map((f) => f.user_id), ["u1", "u2", "u3"]);
  // The screen goes through it (it appended the answer blindly before).
  assert.match(screen, /friends = upsertFriend\(friends, friend\)/);
  assert.doesNotMatch(screen, /shares_to: \[\.\.\.\(friends\?\.shares_to \|\| \[\]\), friend\]/);
});

test("a revoke refused puts the device back where it was, and keeps another revoke that succeeded", () => {
  const all = [{ id: "a" }, { id: "b" }, { id: "c" }];
  // b's revoke is in flight (b removed), then c's revoke succeeds (c removed),
  // then b's is refused: b comes back at its place, c stays gone.
  let devices = lan.withoutDevice(all, "b");
  devices = lan.withoutDevice(devices, "c");
  devices = putBack(devices, all[1], 1);
  assert.deepEqual(devices.map((d) => d.id), ["a", "b"]);
  // Already there: unchanged (a double rollback adds nothing).
  assert.deepEqual(putBack(devices, all[1], 0).map((d) => d.id), ["a", "b"]);
});

test("a rename refused restores that name only", () => {
  let devices = [
    { id: "a", name: "Téléphone" },
    { id: "b", name: "Tablette" },
  ];
  devices = lan.renameDeviceIn(devices, "a", "Pixel"); // optimistic, in flight
  devices = lan.withoutDevice(devices, "b"); // another row's revoke succeeded
  devices = lan.renameDeviceIn(devices, "a", "Téléphone"); // the rename is refused
  assert.deepEqual(devices, [{ id: "a", name: "Téléphone" }]);
});

test("the screen never restores a whole-list snapshot", () => {
  assert.doesNotMatch(screen, /devices = before/);
  assert.doesNotMatch(screen, /friends = before/);
  assert.match(screen, /devices = putBack\(devices, device, at\)/);
  assert.match(screen, /friends = putFriendBack\(friends, friend, at\)/);
});

test("a ticked playlist stays a pair that sharedIds can read (lan.withScope stringified it)", () => {
  const friends = { shares_to: [{ user_id: "u1", all: false, playlists: [] }], trusted_by: [] };
  const pairs = [{ id: "p1", title: "Route" }];
  const scoped = setFriendScope(friends, "u1", { playlists: pairs });
  assert.deepEqual(scoped.shares_to[0].playlists, [{ id: "p1", title: "Route" }]);
  assert.deepEqual(lan.sharedIds(scoped.shares_to[0]), ["p1"]);
  assert.equal(lan.sharedSummary(scoped.shares_to[0]), "1 liste partagée");
  // The screen does not hand pairs to lan.withScope any more.
  assert.doesNotMatch(screen, /lan\.withScope\(/);
});

test("a removed friend refused comes back at its place, the others untouched", () => {
  const friends = {
    shares_to: [{ user_id: "u1" }, { user_id: "u2" }, { user_id: "u3" }],
    trusted_by: [{ user_id: "x" }],
  };
  let now = lan.withoutFriend(friends, "u2");
  now = setFriendScope(now, "u3", { all: true }); // another row's change
  now = putFriendBack(now, { user_id: "u2" }, 1);
  assert.deepEqual(now.shares_to.map((f) => f.user_id), ["u1", "u2", "u3"]);
  assert.equal(now.shares_to[2].all, true);
  assert.deepEqual(now.trusted_by, friends.trusted_by);
});
