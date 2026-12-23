// What this browser can play, for the shared playlist: public/screen/formats.js,
// the very file the shared title and the screens of « Diffuser » run. It is an
// ES5 page script, so it is fetched as one, when the page opens, and cached.

import { BUILD } from "./appversion.js";

let asked = null;

/** The module, or null when it cannot be had: Opus is then sent, as before. */
export function loadFormats() {
  asked ??= new Promise((resolve) => {
    if (typeof document === "undefined") return resolve(null);
    const s = document.createElement("script");
    s.src = `${import.meta.env.BASE_URL}screen/formats.js?v=${encodeURIComponent(BUILD)}`;
    s.onload = () => resolve(window.NzFormats || null);
    s.onerror = () => resolve(null);
    document.head.appendChild(s);
  });
  return asked;
}
