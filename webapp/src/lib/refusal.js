// The French sentence of a provider's refusal, from the probe's `cause` (the
// `X-NS-Error` code the stream refuses with). The same words as the native
// player (nz-core player/fault.rs, provider_refusal): one app, one sentence.
//
// Only the Deezer codes hold for the WHOLE queue — every unarchived Deezer row
// would meet them — so only those count toward stopping the queue. A YouTube
// refusal concerns one fallback title among Deezer ones: `youtubeRefusal` below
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

// A YouTube refusal (the probe's `cause` for a title YouTube has to fetch): it
// concerns that title, so the player gives up on it alone — but at once, and
// saying why, rather than reloading a stream the server refuses the same way
// four times over and then calling the title « indisponible ».
const YOUTUBE = {
  "youtube-unreachable": "YouTube est injoignable depuis le serveur",
  "youtube-disabled": "YouTube est désactivé sur le serveur",
  "youtube-denied": "YouTube n'est pas autorisé pour ce compte",
};

/** The sentence for a probe verdict whose cause stops this YouTube title,
 *  else null. */
export function youtubeRefusal(verdict) {
  if (!verdict || typeof verdict !== "object" || verdict.available === false) return null;
  return YOUTUBE[verdict.cause] || null;
}
