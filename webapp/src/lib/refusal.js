// The French sentence of a provider's refusal, from the probe's `cause` (the
// `X-NS-Error` code the stream refuses with). The same words as the native
// player (nz-core player/fault.rs, provider_refusal): one app, one sentence.
//
// Only the Deezer codes hold for the WHOLE queue — every unarchived Deezer row
// would meet them — so only those let the player pass titles without retrying.
// A YouTube refusal concerns one fallback title among Deezer ones: the normal
// recovery and its verdict handle it.
const DEEZER = {
  "deezer-unreachable": "Deezer est injoignable depuis le serveur",
  "deezer-disabled": "Deezer est désactivé sur le serveur",
  "deezer-denied": "Deezer n'est pas autorisé pour ce compte",
};

/** The sentence for a probe verdict whose cause stops every unarchived
 *  Deezer title, else null (no cause, an unknown one, or a real verdict). */
export function providerRefusal(verdict) {
  if (!verdict || typeof verdict !== "object" || verdict.available === false) return null;
  return DEEZER[verdict.cause] || null;
}
