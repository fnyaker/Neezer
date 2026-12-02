import test from "node:test";
import assert from "node:assert/strict";
import { get } from "svelte/store";
import { confirmDialog, promptDialog, settleDialog, dialogRequest } from "../src/lib/dialog.js";

test("a confirm resolves what the dialog settles, then nothing is open", async () => {
  const answer = confirmDialog({ title: "Supprimer ?", danger: true });
  const req = get(dialogRequest);
  assert.equal(req.kind, "confirm");
  assert.equal(req.danger, true);
  assert.equal(req.cancel, "Annuler");
  settleDialog(true);
  assert.equal(await answer, true);
  assert.equal(get(dialogRequest), null);
});

test("two rapid asks are queued, never stacked", async () => {
  const a = confirmDialog({ title: "A" });
  const b = promptDialog({ title: "B", value: "x" });
  assert.equal(get(dialogRequest).title, "A");
  settleDialog(false);
  assert.equal(await a, false);
  assert.equal(get(dialogRequest).title, "B");
  assert.equal(get(dialogRequest).value, "x");
  settleDialog(null);
  assert.equal(await b, null);
  assert.equal(get(dialogRequest), null);
});
