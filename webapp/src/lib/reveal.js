// The « Afficher / Masquer » control of a password field (`routes/Invite.svelte`
// has drawn it since the invitation page; the login reuses the same words).
// One place, so the visible label, the accessible name and the field's type
// never disagree.
export function reveal(shown) {
  return shown
    ? { type: "text", label: "Masquer", aria: "Masquer le mot de passe" }
    : { type: "password", label: "Afficher", aria: "Afficher le mot de passe" };
}
