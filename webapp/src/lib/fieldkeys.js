// What a text field's Enter and Escape do, where no <form> says it.

// A field that filters a list while the person types. The phone's keyboard shows
// its magnifier and that key puts the keyboard away over the results, as the main
// search does; before, it did nothing and half the list stayed under the
// keyboard. On a page (`{ clear: true }`), Escape empties the field; a sheet
// keeps Escape to close.
export function filterField(node, { clear = false } = {}) {
  node.setAttribute("enterkeyhint", "search");
  function onKey(e) {
    if (e.isComposing || e.defaultPrevented) return;
    if (e.key === "Enter") node.blur();
    else if (clear && e.key === "Escape" && node.value) {
      e.preventDefault();
      e.stopPropagation();
      node.value = "";
      node.dispatchEvent(new Event("input", { bubbles: true }));
    }
  }
  node.addEventListener("keydown", onKey);
  return { destroy: () => node.removeEventListener("keydown", onKey) };
}

// A lone field beside its button (no <form>): Enter does what the button does,
// and Escape, when there is something to cancel, cancels.
export function submitField(node, keys) {
  function onKey(e) {
    if (e.isComposing || e.defaultPrevented) return;
    const run = e.key === "Enter" ? keys.enter : e.key === "Escape" ? keys.escape : null;
    if (!run) return;
    e.preventDefault();
    e.stopPropagation();
    run();
  }
  node.addEventListener("keydown", onKey);
  return {
    update: (next) => (keys = next),
    destroy: () => node.removeEventListener("keydown", onKey),
  };
}
