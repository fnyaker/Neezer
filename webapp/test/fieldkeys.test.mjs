// Enter and Escape in a field that has no <form> (lib/fieldkeys.js).
import assert from "node:assert";
import { test } from "node:test";
import { filterField, submitField } from "../src/lib/fieldkeys.js";

function field(value = "") {
  const node = new EventTarget();
  Object.assign(node, { value, blurred: 0, attrs: {} });
  node.blur = () => node.blurred++;
  node.setAttribute = (k, v) => (node.attrs[k] = v);
  node.press = (key, extra = {}) => {
    const e = Object.assign(new Event("keydown", { cancelable: true }), { key }, extra);
    if (extra.composing) Object.defineProperty(e, "isComposing", { value: true });
    node.dispatchEvent(e);
    return e;
  };
  return node;
}

test("a filter's Enter puts the keyboard away and keeps the word", () => {
  const n = field("abba");
  const a = filterField(n);
  assert.equal(n.attrs.enterkeyhint, "search");
  n.press("Enter", { composing: true }); // choosing an IME candidate is not the key
  assert.equal(n.blurred, 0);
  n.press("Enter");
  assert.deepEqual([n.blurred, n.value], [1, "abba"]);
  a.destroy();
  n.press("Enter");
  assert.equal(n.blurred, 1);
});

test("Escape empties a page's filter, and stays the sheet's in a sheet", () => {
  const sheet = field("abba");
  filterField(sheet);
  assert.equal(sheet.press("Escape").defaultPrevented, false);
  assert.equal(sheet.value, "abba");

  const page = field("abba");
  let inputs = 0;
  page.addEventListener("input", () => inputs++);
  filterField(page, { clear: true });
  assert.equal(page.press("Escape").defaultPrevented, true);
  assert.deepEqual([page.value, inputs], ["", 1]);
  assert.equal(page.press("Escape").defaultPrevented, false); // already empty: not ours
});

test("a lone field's Enter runs the button's own function, the latest one", () => {
  const n = field("x");
  const ran = [];
  const a = submitField(n, { enter: () => ran.push("old") });
  assert.equal(n.press("Escape").defaultPrevented, false);
  a.update({ enter: () => ran.push("save"), escape: () => ran.push("cancel") });
  n.press("Enter");
  n.press("Escape");
  n.press("a");
  assert.deepEqual(ran, ["save", "cancel"]);
});
