// The line a failed list shows: the caller's own sentence with the cause put
// after its FIRST sentence, so a text such as « Le serveur n'a pas répondu.
// Votre saisie est conservée. » reads « Le serveur n'a pas répondu : erreur du
// serveur (HTTP 502). Votre saisie est conservée. » instead of growing a second
// colon at its end. A text with no cause, or no error, is returned as given.
export function withCause(text, cause) {
  const t = String(text ?? "").trim();
  if (!cause) return t;
  const end = t.search(/[.!?…](\s|$)/);
  const head = end < 0 ? t : t.slice(0, end);
  const tail = end < 0 ? "" : t.slice(end + 1).trim();
  return `${head} : ${cause}.${tail ? ` ${tail}` : ""}`;
}
