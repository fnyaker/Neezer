// The French sentence of a provider's refusal, from the probe's `cause` (the
// `X-NS-Error` code the stream refuses with). The same words as the native
// player (nz-core player/fault.rs, provider_refusal): one app, one sentence.
//
// Only the Deezer codes hold for the WHOLE queue — every unarchived Deezer row
// would meet them — so only those count toward stopping the queue. Another
// source's refusal concerns one title: `sourceRefusal` below
// passes that title alone.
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

// Any other source's refusal (the probe's `cause` for a title it has to fetch)
// concerns that title, so the player gives up on it alone — but at once, and
// saying why, rather than reloading a stream the server refuses the same way
// four times over and then calling the title « indisponible ».
const YOUTUBE = {
  unreachable: "YouTube est injoignable depuis le serveur",
  disabled: "YouTube est désactivé sur le serveur",
  denied: "YouTube n'est pas autorisé pour ce compte",
};
const OTHER = {
  unreachable: "La source de ce titre est injoignable depuis le serveur",
  disabled: "La source de ce titre est désactivée sur le serveur",
  denied: "La source de ce titre n'est pas autorisée pour ce compte",
};

/** The sentence for a probe verdict whose cause stops this one title, else
 *  null. The code is `<source>-<why>`, whatever the source. */
export function sourceRefusal(verdict) {
  if (!verdict || typeof verdict !== "object" || verdict.available === false) return null;
  const [, id, why] = /^([a-z0-9]{1,16})-(unreachable|disabled|denied)$/.exec(verdict.cause) || [];
  if (!id || id === "deezer") return null;
  return (id === "youtube" ? YOUTUBE : OTHER)[why];
}
