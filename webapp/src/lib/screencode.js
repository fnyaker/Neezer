// The code a television shows (/tv), out of what its QR code holds:
// `https://host/ecran/ABC234`, or `…/app/#/?ecran=ABC234` as pages already open
// still draw it. Nothing else names a screen.
const LINK = /(?:\/ecran\/|[?&]ecran=)([A-Za-z0-9]{6})(?=$|[/?#&])/;

export function screenCode(text) {
  const m = LINK.exec(String(text || ""));
  return m ? m[1].toUpperCase() : null;
}
