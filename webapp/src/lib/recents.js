// « Récents » of the search page: forgetting ONE term (a long press or a right
// click on its chip, as Google's and YouTube Music's history do) keeps the
// others in their order; casing never makes two terms.
export function withoutTerm(list, term) {
  const t = String(term || "").trim().toLowerCase();
  return (Array.isArray(list) ? list : []).filter((x) => String(x).toLowerCase() !== t);
}
