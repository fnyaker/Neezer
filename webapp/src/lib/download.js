// A file the SERVER makes (an export ZIP, a transcript, a list file), handed to
// the browser's own download manager without ever navigating the app away.
//
// `window.location.href = url` was how the export sheets did it. That is only a
// download when the answer carries `Content-Disposition: attachment`; a refusal
// (429 « un export est déjà en cours », 409, 404, a 401 after the session
// expired) is a JSON document, and the browser REPLACED the app with it: the
// music stopped, the queue and the screen were gone, and the person was left
// on raw JSON. The service worker cannot catch it (its scope is /app/).
//
// Here the URL is loaded in a hidden same-origin <iframe>:
//  - an attachment never becomes a document, so the frame fires no `load`
//    (Chromium, Gecko and the Android WebView, whose DownloadListener takes the
//    download as it does for the page): the file streams to disk, nothing of
//    it is held in this tab (a fetch + Blob would hold several GB);
//  - an error answer IS a document, the frame fires `load`, and being same
//    origin its text and its status (Navigation Timing `responseStatus`) can be
//    read: the caller gets `{ status, message, code }` and says the cause;
//  - no network: the frame loads the browser's error page, which is not ours
//    (reading it throws) — reported as `{ status: 0, offline: true }`.
// The same pattern as jquery.fileDownload's iframe and the « load handler only
// fires on an error » rule the forums describe; the `download` attribute on a
// link is not used because a refused download then fails silently in the
// browser's download list (or saves the JSON as the file), with no cause here.

const KEEP_MS = 10 * 60 * 1000; // a frame whose answer never came is dropped then

function statusOf(win) {
  try {
    const nav = win?.performance?.getEntriesByType?.("navigation")?.[0];
    const s = nav && Number(nav.responseStatus);
    return s > 0 ? s : undefined;
  } catch {
    return undefined;
  }
}

/** What a refused download's document says, as an api.js-like error. */
export function readRefusal(frame) {
  let doc = null;
  try {
    doc = frame.contentDocument;
  } catch {
    doc = null;
  }
  // A cross-origin document here is the browser's own network error page.
  if (!doc) return { status: 0, message: "network", offline: true };
  const text = String(doc.body?.textContent ?? doc.documentElement?.textContent ?? "").trim();
  const status = statusOf(frame.contentWindow);
  let body = null;
  try {
    body = text ? JSON.parse(text) : null;
  } catch {
    // Firefox wraps JSON in its viewer: the object is still in the text.
    const m = /\{[\s\S]*\}/.exec(text);
    try {
      body = m ? JSON.parse(m[0]) : null;
    } catch {
      body = null;
    }
  }
  const message = (body && typeof body.error === "string" && body.error) || (status ? "" : text.slice(0, 160));
  return { status, message, code: body?.code || null, body, ...(status === 0 ? { offline: true } : {}) };
}

// The export routes answer in English (export.py) or with a code
// (transcribe.py): the refusals a person can act on, in their words. Anything
// else is left to api.js#failureCause (HTTP status and message).
const KNOWN = [
  [(e) => e.code === "export_running" || /export already running/i.test(e.message), "un export est déjà en cours : réessayez quand il sera terminé"],
  [(e) => e.code === "rate_limited", "trop de demandes : réessayez dans un instant"],
  [(e) => e.code === "not_ready", "aucune transcription n'est encore prête"],
  [(e) => /ffmpeg unavailable/i.test(e.message), "la conversion audio est indisponible sur le serveur"],
  [(e) => e.status === 404 && /^empty$/i.test(e.message), "rien à exporter"],
  [(e) => e.status === 404, "introuvable sur le serveur"],
];

/** A refusal in French when it is one of the known ones, else "". */
export function refusalText(err) {
  if (!err) return "";
  const e = { ...err, message: String(err.message || "") };
  for (const [is, text] of KNOWN) if (is(e)) return text;
  return "";
}

/**
 * Start the download of `url` (same origin). Returns `{ cancel }`.
 * @param {string} url
 * @param {object} [o]
 * @param {(err: {status?: number, message: string, code?: string|null, offline?: boolean}) => void} [o.onRefused]
 *        the server (or the network) said no: say why.
 * @param {Document} [o.doc]
 */
export function startDownload(url, { onRefused = () => {}, doc = globalThis.document, keepMs = KEEP_MS } = {}) {
  const frame = doc.createElement("iframe");
  frame.setAttribute("aria-hidden", "true");
  frame.tabIndex = -1;
  frame.style.cssText = "position:absolute;width:0;height:0;border:0;visibility:hidden";
  let done = false;
  const finish = () => {
    if (done) return;
    done = true;
    clearTimeout(timer);
    frame.removeEventListener("load", onLoad);
    // Removed on the next turn: some engines still finish the load event's
    // own work on the frame.
    setTimeout(() => frame.remove(), 0);
  };
  function onLoad() {
    // An initial about:blank (an engine that loads one before `src`) is not
    // the answer.
    let blank = false;
    try {
      blank = frame.contentDocument?.URL === "about:blank";
    } catch {
      blank = false;
    }
    if (blank) return;
    const err = readRefusal(frame);
    finish();
    onRefused(err);
  }
  frame.addEventListener("load", onLoad);
  // `src` before insertion: the frame's first navigation is the URL itself.
  frame.src = url;
  (doc.body || doc.documentElement).appendChild(frame);
  const timer = setTimeout(finish, keepMs);
  return { cancel: finish };
}
