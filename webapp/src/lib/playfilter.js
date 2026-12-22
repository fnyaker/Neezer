// Registers the queue filter used when starting playback. Kept out of the store
// so the store doesn't depend on connectivity / download state.
//
// Default behaviour: when OFFLINE, starting playback queues only the tracks that
// can actually play on the device (downloaded, cached or local files), instead
// of trying — and skipping/stalling through — ones that need the network. Users
// can turn this off in Settings to queue everything regardless.

import { get } from "svelte/store";
import { counted } from "./format.js";
import { online } from "./net.js";
import { isDownloaded } from "./offline.js";
import { isCached } from "./playcache.js";
import { offlineOnlyDownloaded, setQueueFilter, toasts } from "./stores.js";
import { trackKey } from "./trackkey.js";

// Offline = playable from THIS device: a permanent download or the play cache.
// A "local" track lives on the SERVER's disk (an uploaded file) and still needs
// the network to stream, so it must NOT count as offline-available — queuing it
// in airplane mode only stalls playback.
function available(t) {
  const k = trackKey(t);
  return !!(k && (isDownloaded(k) || isCached(k)));
}

export function initQueueFilter() {
  setQueueFilter((tracks) => {
    if (!Array.isArray(tracks)) return tracks;
    if (!get(offlineOnlyDownloaded)) return tracks; // toggle off — play everything
    if (get(online)) return tracks; // online — streaming works, no filtering

    const avail = tracks.filter(available);
    if (!avail.length) {
      toasts.push("Aucun titre disponible hors ligne", "error");
      return [];
    }
    if (avail.length < tracks.length) {
      toasts.push(avail.length > 1 ? `Hors ligne : lecture des ${counted(avail.length, "titre")} disponibles` : "Hors ligne : lecture du seul titre disponible");
    }
    return avail;
  });
}
