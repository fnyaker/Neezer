// The sources a search asks one by one, each on its own request, so that a slow
// one delays its own hits and nothing else (server: webui/sourcesearch.py).
//
// The library answers first, with the source whose page `/api/search` carries
// (Deezer). The others say `search: true` in the person's list of sources, and
// `wide: true` when they have a wider search to offer: no screen names one. A
// server that predates those words had YouTube only.
import { api } from "./api.js";
import { videoLink } from "./youtube.js";

export const searchable = (source) => !!source && (source.search ?? source.id === "youtube");
export const widens = (source) => !!source && (source.wide ?? source.id === "youtube");

/** The ones a search reaches here: the source that leads, then the first
 *  fallback, in the admin's order (a fallback after that is for a title the
 *  others do not have, not for every search). `can(id, feature)` is the
 *  person's access. */
export function askedSources(main, fallbacks, can) {
  const mine = (s) => searchable(s) && can(s.id, "search");
  return [main, (fallbacks || []).find(mine)].filter(mine);
}

// A video link in the box is not words to search for: the video it names is the
// answer (ONE /api/youtube/video, free when already known). Only its id leaves:
// a shared link carries who shared it (`si=`).
export const answersLink = (source, term) => source?.id === "youtube" && !!videoLink(term);

/** Who is asked for `term`: a video link is no words for the others. */
export function askedFor(sources, term) {
  const own = sources.filter((s) => answersLink(s, term));
  return own.length ? own : sources;
}

/** The hits of one source for `term`: a list of tracks, or a throw. */
export async function askSource(source, term) {
  if (answersLink(source, term)) return [(await api.youtubeVideo("https://youtu.be/" + videoLink(term))).track];
  const r = await (source.search == null ? api.youtubeSearch(term) : api.sourceSearch(source.id, term));
  return r.tracks || [];
}

export async function askWider(source, term) {
  const r = await (source.wide == null ? api.youtubeWide(term) : api.sourceSearch(source.id, term, { wide: true }));
  return r.tracks || [];
}

/** Why a source failed, in the person's words. A link's own verdicts (not a
 *  video link, a video that is gone) are the server's. */
export function sourceFailure(e, source, otherwise) {
  if (e?.status === 403) return `Tu n'as pas accès à ${source.name} sur ce serveur.`;
  if (e?.status === 503) return `${source.name} ne répond pas pour le moment.`;
  if (e?.status === 429) return "Trop de recherches. Réessaie dans un instant.";
  if (e?.status === 404) return "Cette vidéo n'est pas disponible.";
  if (e?.status === 400) return "Ce lien n'est pas une vidéo YouTube.";
  return otherwise;
}
