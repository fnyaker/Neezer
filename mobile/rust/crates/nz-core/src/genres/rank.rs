//! The vocabulary in the order a person tagging ONE track wants it — the port
//! of `webapp/src/lib/genre/rank.js`.
//!
//! The studio seeds ~220 genres. Listed alphabetically the one you want is
//! somewhere in a wall of names, so the order is the TRACK's own: the genres the
//! server has an opinion on (`scores`, the trained head's calibrated probability
//! blended with the nearest prototype's share) first, best first; then what this
//! library tags most; then by name. With no model at all the list still opens on
//! the genres this person actually uses.
//!
//! Ported rather than re-invented because the phone must open on the SAME
//! candidate as the page: the first row is what `Entrée` takes, and a different
//! tie-break would make the same library answer differently depending on the
//! device. `The ranking is the page's` holds it, and the fold is `appcore`'s
//! (`fold`, the web app's own table: "beyonce" finds "Beyoncé").

use appcore::fold::fold_into;

/// `rank.js#fold`: case and accents dropped (`appcore`'s table, so "Électro"
/// is reached by "electro"), then every run of anything but `a-z0-9` becomes
/// ONE space, trimmed — "Hip-hop" is "hip hop" and "R&B / soul" is "r b soul",
/// as on the page (MOBILERS02-10). `appcore`'s fold alone keeps the
/// punctuation, which made "hip hop" miss "Hip-hop" and sorted it after
/// "Hip house". Where the two differ is outside the vocabulary: the table
/// spells "ß" or "ø" out ("ss", "o") where the page's NFD leaves a space.
pub(super) fn fold(text: &str) -> String {
    let mut folded = Vec::with_capacity(text.len());
    fold_into(text.as_bytes(), &mut folded);
    let mut out = String::with_capacity(folded.len());
    let mut gap = false;
    for byte in folded {
        if byte.is_ascii_lowercase() || byte.is_ascii_digit() {
            if gap && !out.is_empty() {
                out.push(' ');
            }
            gap = false;
            out.push(char::from(byte));
        } else {
            gap = true;
        }
    }
    out
}

/// One genre, with whatever either opinion had to say about it.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct RankedTag {
    /// The server's tag id (the input of every write).
    pub id: i64,
    pub name: String,
    pub color: Option<String>,
    pub archetype: Option<String>,
    /// How many library tracks carry it (`/genre/status`'s `counts`).
    pub used: u32,
    /// The blended score, `None` when neither opinion exists.
    pub score: Option<f64>,
    /// The trained head's calibrated probability, when it has one.
    pub head: Option<f64>,
    /// The nearest prototype's share, when it has one.
    pub proto: Option<f64>,
    /// The folded name, for [search].
    key: String,
}

/// A tag of the vocabulary, as `rank` needs it.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct Tag {
    pub id: i64,
    pub name: String,
    pub color: Option<String>,
    pub archetype: Option<String>,
    /// How many library tracks carry it.
    pub used: u32,
}

/// One row of a `/genre/track/<id>` ranking: `[label, score, head, proto]`.
pub type Score = (String, f64, Option<f64>, Option<f64>);

/// `rank.js#rankTags`: best score first, then the library's own use, then the
/// folded name — a total order, so two devices never disagree.
pub fn rank(tags: &[Tag], scores: &[Score]) -> Vec<RankedTag> {
    let mut rows: Vec<RankedTag> = tags
        .iter()
        .map(|tag| {
            let found = scores.iter().find(|(label, ..)| *label == tag.name);
            RankedTag {
                id: tag.id,
                name: tag.name.clone(),
                color: tag.color.clone(),
                archetype: tag.archetype.clone(),
                used: tag.used,
                score: found.map(|(_, score, _, _)| *score),
                head: found.and_then(|(_, _, head, _)| *head),
                proto: found.and_then(|(_, _, _, proto)| *proto),
                key: fold(&tag.name),
            }
        })
        .collect();
    rows.sort_by(|a, b| {
        // A genre with an opinion outranks one without, whatever the score.
        // Equal scores fall through to use, then name (`rank.js:48`).
        let by_score = match (a.score, b.score) {
            (Some(left), Some(right)) if left != right => Some(
                right
                    .partial_cmp(&left)
                    .unwrap_or(std::cmp::Ordering::Equal),
            ),
            (Some(_), Some(_)) => None,
            (Some(_), None) => Some(std::cmp::Ordering::Less),
            (None, Some(_)) => Some(std::cmp::Ordering::Greater),
            (None, None) => None,
        };
        by_score.unwrap_or_else(|| {
            b.used
                .cmp(&a.used)
                .then_with(|| a.key.cmp(&b.key))
                .then_with(|| a.id.cmp(&b.id))
        })
    });
    rows
}

/// `rank.js#searchTags`: whole-name matches, then a word that starts with the
/// query, then the query anywhere — each tier in the rank order, nothing
/// re-sorted alphabetically ("core" reaches Frenchcore and Hardcore in the order
/// this track would take them).
pub fn search<'a>(ranked: &'a [RankedTag], query: &str) -> Vec<&'a RankedTag> {
    let query = fold(query);
    if query.is_empty() {
        return ranked.iter().collect();
    }
    let squeezed = query.replace(' ', "");
    let (mut exact, mut word, mut inside) = (Vec::new(), Vec::new(), Vec::new());
    for row in ranked {
        if row.key == query {
            exact.push(row);
        } else if row.key.starts_with(&query) || row.key.contains(&format!(" {query}")) {
            word.push(row);
        } else if row.key.replace(' ', "").contains(&squeezed) {
            inside.push(row);
        }
    }
    exact.extend(word);
    exact.extend(inside);
    exact
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tag(id: i64, name: &str, used: u32) -> Tag {
        Tag {
            id,
            name: name.to_owned(),
            used,
            ..Tag::default()
        }
    }

    /// The page's order: opinion first, then use, then the name. The phone opens
    /// on the same first row the page does (`Entrée` takes it).
    #[test]
    fn the_ranking_is_the_pages() {
        let tags = vec![
            tag(1, "Acid", 0),
            tag(2, "Hardcore", 40),
            tag(3, "Frenchcore", 12),
            tag(4, "Zebda", 3),
        ];
        let scores = vec![
            ("Frenchcore".to_owned(), 0.6, Some(0.5), None),
            ("Zebda".to_owned(), 0.2, Some(0.1), Some(0.4)),
        ];
        let ranked = rank(&tags, &scores);
        let names: Vec<&str> = ranked.iter().map(|row| row.name.as_str()).collect();
        assert_eq!(names, ["Frenchcore", "Zebda", "Hardcore", "Acid"]);
        assert_eq!(ranked[0].score, Some(0.6));
        assert_eq!(ranked[0].head, Some(0.5));
        assert_eq!(ranked[2].score, None);
    }

    /// The fold is `appcore`'s, so accents and case never decide a tie.
    #[test]
    fn the_tie_break_folds_accents_and_case() {
        let tags = vec![tag(1, "Électro", 0), tag(2, "Easy", 0)];
        let ranked = rank(&tags, &[]);
        assert_eq!(ranked[0].name, "Easy");
        assert_eq!(search(&ranked, "ELECTRO")[0].name, "Électro");
    }

    /// The page's fold turns every run of punctuation into ONE space
    /// (`rank.js#fold`): the seeded "Hip-hop", "Lo-fi", "R&B / soul" answer
    /// "hip hop", "hiphop", "lofi", "r b" as they do on the page, and the
    /// alphabetical tie-break is the page's too (MOBILERS02-10).
    #[test]
    fn punctuation_folds_like_the_page() {
        let tags = vec![
            tag(1, "Hip house", 0),
            tag(2, "Hip-hop", 0),
            tag(3, "Lo-fi", 0),
            tag(4, "Lofi hiphop", 0),
            tag(5, "R&B / soul", 0),
        ];
        let ranked = rank(&tags, &[]);
        let names: Vec<&str> = ranked.iter().map(|row| row.name.as_str()).collect();
        assert_eq!(
            names,
            ["Hip-hop", "Hip house", "Lo-fi", "Lofi hiphop", "R&B / soul"]
        );
        let find = |query: &str| -> Vec<&str> {
            search(&ranked, query)
                .iter()
                .map(|row| row.name.as_str())
                .collect()
        };
        assert_eq!(find("hip hop"), ["Hip-hop", "Lofi hiphop"]);
        assert_eq!(find("hiphop"), ["Lofi hiphop", "Hip-hop"]);
        assert_eq!(find("lofi"), ["Lofi hiphop", "Lo-fi"]);
        assert_eq!(find("r b"), ["R&B / soul"]);
        assert_eq!(find("  Hip--Hop "), ["Hip-hop", "Lofi hiphop"]);
        assert_eq!(find("-"), names, "a query of punctuation alone is empty");
    }

    /// Two EQUAL scores fall through to the library's use, then the name — the
    /// page's comparator (`rank.js:47-50`), not the vocabulary's order.
    #[test]
    fn equal_scores_fall_through_to_use_then_name() {
        let tags = vec![tag(1, "Zouk", 1), tag(2, "Acid", 1), tag(3, "Gabber", 9)];
        let scores = vec![
            ("Zouk".to_owned(), 0.3, None, None),
            ("Acid".to_owned(), 0.3, None, None),
            ("Gabber".to_owned(), 0.3, None, None),
        ];
        let names: Vec<String> = rank(&tags, &scores)
            .into_iter()
            .map(|row| row.name)
            .collect();
        assert_eq!(names, ["Gabber", "Acid", "Zouk"]);
    }

    /// Three tiers, rank order kept inside each: the page's own promise.
    #[test]
    fn a_search_keeps_the_rank_inside_each_tier() {
        let tags = vec![
            tag(1, "Hardcore", 5),
            tag(2, "Frenchcore", 9),
            tag(3, "Core", 1),
            tag(4, "Corelli", 0),
        ];
        let ranked = rank(&tags, &[]);
        let found: Vec<&str> = search(&ranked, "core")
            .iter()
            .map(|row| row.name.as_str())
            .collect();
        assert_eq!(found, ["Core", "Corelli", "Frenchcore", "Hardcore"]);
    }
}
