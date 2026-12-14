//! The ONE way a server body becomes a model: a `null` member is an absent one.
//!
//! The server is Python: a value it does not know is `None`, and `jsonify`
//! writes it as `null` — `"nb_tracks": null` for a Deezer album whose
//! `/artist/{id}/albums` entry carries no count, `"name": null` for a row a
//! migration left empty. `#[serde(default)]` only covers a MISSING key: a `null`
//! in a `u32`, a `String` or a `Vec` field fails the whole body with « invalid
//! type: null ». On 2026-12-14 that was every native artist page of an artist
//! the library did not hold (`_album_api` sends `nb_tracks: null`): the web read
//! it as « no count », the phone showed an error.
//!
//! So a body is read here, and here only: every `null` member of an object is
//! dropped before the typed pass, and the field's own default applies — exactly
//! what the SPA's `x?.y ?? fallback` reads. `Option` fields are `None` either
//! way. A `null` inside an ARRAY is kept: it is a position (`[label, score,
//! null]` tuples), not a member.
//!
//! A body that holds no `null` at all (most of them) goes straight through
//! `serde_json::from_str`: the extra pass costs nothing there.
//!
//! Every client parse site uses these functions; `nz-core`'s
//! `tests/decode_guard.rs` fails the build if one goes back to
//! `serde_json::from_str` on a server body.

use serde::de::DeserializeOwned;
use serde_json::Value;

/// A server body as `T`, `null` members read as absent.
pub fn from_str<T: DeserializeOwned>(text: &str) -> serde_json::Result<T> {
    if !text.contains("null") {
        return serde_json::from_str(text);
    }
    let mut value: Value = serde_json::from_str(text)?;
    drop_nulls(&mut value);
    serde_json::from_value(value)
}

/// [`from_str`] for raw bytes (the body as it came off the wire).
pub fn from_slice<T: DeserializeOwned>(bytes: &[u8]) -> serde_json::Result<T> {
    if !bytes.windows(4).any(|w| w == b"null") {
        return serde_json::from_slice(bytes);
    }
    let mut value: Value = serde_json::from_slice(bytes)?;
    drop_nulls(&mut value);
    serde_json::from_value(value)
}

/// [`from_str`] for a document already parsed (a member of a bigger body).
pub fn from_value<T: DeserializeOwned>(mut value: Value) -> serde_json::Result<T> {
    drop_nulls(&mut value);
    serde_json::from_value(value)
}

/// Removes every `null` member of every object, at any depth. Array slots are
/// kept (see the module's doc).
pub fn drop_nulls(value: &mut Value) {
    match value {
        Value::Object(map) => {
            map.retain(|_, child| !child.is_null());
            for child in map.values_mut() {
                drop_nulls(child);
            }
        }
        Value::Array(items) => {
            for item in items.iter_mut() {
                drop_nulls(item);
            }
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{AlbumList, ArtistPage, Track};

    /// The body that broke the native artist page: `_album_api` on a Deezer
    /// `/artist/{id}/albums` entry (no `nb_tracks`, no `artist`).
    const DEEZER_ARTIST_PAGE: &str = r#"{
        "artist": {"deezer_id": "27", "name": "Daft Punk", "picture": null, "nb_fan": null, "is_favorite": false},
        "bio": null, "top": [], "related": [],
        "albums": [{"deezer_id": "302127", "title": "Discovery", "cover": null,
                    "artist": {"deezer_id": "", "name": ""}, "nb_tracks": null, "year": "2001"}]
    }"#;

    #[test]
    fn a_null_count_is_read_as_no_count() {
        // The raw serde pass is what the phone did before: it fails.
        assert!(serde_json::from_str::<ArtistPage>(DEEZER_ARTIST_PAGE).is_err());
        let page: ArtistPage = from_str(DEEZER_ARTIST_PAGE).expect("the page parses");
        assert_eq!(page.albums.len(), 1);
        assert_eq!(page.albums[0].nb_tracks, 0);
        assert_eq!(page.albums[0].year.as_deref(), Some("2001"));
        assert_eq!(page.artist.nb_fan, None);
        let bytes: ArtistPage = from_slice(DEEZER_ARTIST_PAGE.as_bytes()).expect("bytes too");
        assert_eq!(bytes, page);
    }

    #[test]
    fn a_null_string_or_list_takes_the_fields_default() {
        let text = r#"{"albums": [{"deezer_id": null, "title": null, "artist": null}]}"#;
        let list: AlbumList = from_str(text).expect("parses");
        assert_eq!(list.albums[0].title, "");
        assert_eq!(list.albums[0].deezer_id.as_str(), "");
        let text = r#"{"deezer_id": "1", "title": "x", "artists": null, "album": null, "credit_roles": null}"#;
        let track: Track = from_str(text).expect("parses");
        assert!(track.artists.is_empty());
    }

    #[test]
    fn a_required_field_still_fails_when_null() {
        // A track with no id is not a track: dropping its null does not invent one.
        assert!(from_str::<Track>(r#"{"deezer_id": null, "title": "x"}"#).is_err());
    }

    #[test]
    fn array_slots_are_kept() {
        let mut value: Value = serde_json::from_str(r#"{"a": [1, null, {"b": null}]}"#).unwrap();
        drop_nulls(&mut value);
        assert_eq!(value, serde_json::json!({"a": [1, null, {}]}));
    }
}
