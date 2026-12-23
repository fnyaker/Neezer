// In-app confirm and prompt, replacing window.confirm / window.prompt.
//
// Why not the native ones: the Android app's WebView sets no WebChromeClient,
// and without one `confirm()` returns false and `prompt()` null AT ONCE, with
// no dialog (AOSP: "the default dialog will be suppressed"). « Nouvelle
// playlist », « Supprimer la playlist », « Se désabonner »… did nothing there.
// On a desktop browser they are grey system boxes outside the app's design.
//
// One request at a time: a second ask while one is open is queued behind it,
// so two rapid presses never stack two dialogs. `Dialog.svelte` (mounted once
// in App.svelte) renders the head of the queue and settles it.

import { writable } from "svelte/store";
import { onSessionEnd } from "./account.js";

const queue = [];
export const dialogRequest = writable(null);

function show(req) {
  return new Promise((resolve) => {
    queue.push({ ...req, resolve });
    if (queue.length === 1) dialogRequest.set(queue[0]);
  });
}

// The question was the account's that is leaving: nobody answers it.
onSessionEnd(() => {
  queue.length = 0;
  dialogRequest.set(null);
});

/** Settle the open request with `value` and show the next one. */
export function settleDialog(value) {
  const head = queue.shift();
  if (head) head.resolve(value);
  dialogRequest.set(queue[0] || null);
}

/** Ask a yes/no question. Resolves true on the confirm button, false on
 *  Annuler, Échap or a tap outside. `danger` paints the confirm button as
 *  destructive and puts the first focus on Annuler (the least destructive
 *  action, WAI-ARIA APG alertdialog). */
export function confirmDialog({ title, message = "", confirm = "Confirmer", cancel = "Annuler", danger = false } = {}) {
  return show({ kind: "confirm", title, message, confirm, cancel, danger });
}

/** Ask for one line of text. Resolves the trimmed text, or null when
 *  cancelled; the confirm button stays disabled while the field is empty. */
export function promptDialog({ title, label = "", value = "", placeholder = "", confirm = "Valider", cancel = "Annuler", maxlength = 200 } = {}) {
  return show({ kind: "prompt", title, label, value, placeholder, confirm, cancel, maxlength });
}
