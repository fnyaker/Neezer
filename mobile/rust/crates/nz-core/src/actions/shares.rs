//! Réglages → Compte → « Liens partagés » (`SharedLinks.svelte`): every live
//! public link this account holds, and « Révoquer ».
//!
//! A link is a capability (one track, no account), cut by its owner here. The
//! words under each title are the web's, built from the server's dates.

use crate::discovery::recap::{MONTHS, MONTHS_SHORT};

/// One row of « Liens partagés ».
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SharedLink {
    /// The link's id, what « Révoquer » sends.
    pub id: String,
    /// The public page, made whole (what « Copier le lien » copies).
    pub url: String,
    pub title: String,
    pub artist: String,
    /// A server path (`/api/cover/<id>`), as every row's cover.
    pub cover: Option<String>,
    /// The track's own id, the grooves' seed when the cover does not load.
    pub track_id: String,
    /// « Expire le 3 janvier 2027 », « Sans expiration ».
    pub expiry: String,
    /// « Écouté le 1 déc. », « Pas encore écouté ».
    pub listened: String,
}

/// `SharedLinks.svelte#expiry`: « Sans expiration », « Expire le 3 janvier 2027 ».
pub fn expiry_label(expires: Option<&str>) -> String {
    match expires.filter(|value| !value.is_empty()) {
        None => "Sans expiration".to_owned(),
        Some(value) => match iso_day(value) {
            Some((year, month, day)) => {
                format!("Expire le {day} {} {year}", MONTHS[month as usize - 1])
            }
            None => "Expire bientôt".to_owned(),
        },
    }
}

/// `SharedLinks.svelte#listened`: « Pas encore écouté », « Écouté le 1 déc. ».
pub fn listened_label(last_used: Option<&str>) -> String {
    match last_used.filter(|value| !value.is_empty()) {
        None => "Pas encore écouté".to_owned(),
        Some(value) => match iso_day(value) {
            Some((_, month, day)) => {
                format!("Écouté le {day} {}", MONTHS_SHORT[month as usize - 1])
            }
            None => "Écouté".to_owned(),
        },
    }
}

/// The share sheet's live link for one title (`ShareSheet.svelte`'s « Lien »
/// tab): what the box shows, what « Copier » copies, what « Révoquer » cuts.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TrackShareView {
    /// The link's id, what « Révoquer ce lien » sends.
    pub id: String,
    /// The public page, made whole.
    pub url: String,
    /// « Expire le 3 janvier 2027 », « Sans expiration ».
    pub expiry: String,
    /// « Dernière écoute le 01/12/2026 », « Pas encore écouté ».
    pub listened: String,
}

/// `ShareSheet.svelte#lastUsed` (`toLocaleDateString("fr-FR")`): « Pas encore
/// écouté », « Dernière écoute le 01/12/2026 ».
pub fn last_listen_label(last_used: Option<&str>) -> String {
    match last_used.filter(|value| !value.is_empty()) {
        None => "Pas encore écouté".to_owned(),
        Some(value) => match iso_day(value) {
            Some((year, month, day)) => format!("Dernière écoute le {day:02}/{month:02}/{year}"),
            None => "Déjà écouté".to_owned(),
        },
    }
}

/// One server link, as the sheet draws it; `None` when it names no page.
pub(super) fn view(origin: &str, link: nz_model::TrackShareLink) -> Option<TrackShareView> {
    let url = if link.url.is_empty() {
        if link.token.is_empty() {
            return None;
        }
        format!("/t/{}", link.token)
    } else {
        link.url.clone()
    };
    Some(TrackShareView {
        expiry: expiry_label(link.expires.as_deref()),
        listened: last_listen_label(link.last_used.as_deref()),
        id: link.id,
        url: super::absolute(origin, &url),
    })
}

/// `2026-12-01T08:00:00` → (2026, 12, 1); anything else → `None`.
fn iso_day(value: &str) -> Option<(u32, u32, u32)> {
    let date = value.get(..10)?;
    let mut parts = date.split('-');
    let year = parts.next()?.parse::<u32>().ok()?;
    let month = parts.next()?.parse::<u32>().ok()?;
    let day = parts.next()?.parse::<u32>().ok()?;
    ((1..=12).contains(&month) && (1..=31).contains(&day)).then_some((year, month, day))
}

/// One server row, as the card draws it.
pub(super) fn row(origin: &str, entry: nz_model::TrackShareEntry) -> SharedLink {
    let url = if entry.link.url.is_empty() && !entry.link.token.is_empty() {
        format!("/t/{}", entry.link.token)
    } else {
        entry.link.url.clone()
    };
    SharedLink {
        expiry: expiry_label(entry.link.expires.as_deref()),
        listened: listened_label(entry.link.last_used.as_deref()),
        id: entry.link.id,
        url: super::absolute(origin, &url),
        title: entry.track.title,
        artist: entry.track.artist.unwrap_or_default(),
        cover: entry.track.cover.filter(|cover| !cover.is_empty()),
        track_id: entry.track.id,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_words_are_the_webs() {
        assert_eq!(expiry_label(None), "Sans expiration");
        assert_eq!(
            expiry_label(Some("2027-01-03T10:00:00")),
            "Expire le 3 janvier 2027"
        );
        assert_eq!(expiry_label(Some("bientôt")), "Expire bientôt");
        assert_eq!(listened_label(None), "Pas encore écouté");
        assert_eq!(
            listened_label(Some("2026-12-01T08:00:00+00:00")),
            "Écouté le 1 déc."
        );
        assert_eq!(last_listen_label(None), "Pas encore écouté");
        assert_eq!(
            last_listen_label(Some("2026-12-01T08:00:00+00:00")),
            "Dernière écoute le 01/12/2026"
        );
        assert_eq!(last_listen_label(Some("hier")), "Déjà écouté");
    }
}
