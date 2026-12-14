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
///
/// The members are cut from the TEXT ([`strip_null_members`], one linear pass)
/// and the result goes through `serde_json::from_str` once: one deserializer per
/// type in the binary, and the speed of a plain parse. Going through a
/// `serde_json::Value` instead cost 5–7× the parse (45 ms against 7 ms for a
/// 4 000-title list, release build) and a second copy of every type's
/// deserializer, +1 MB of `libnz_ffi.so` (`mobile/tools/size-guard.sh`).
pub fn from_str<T: DeserializeOwned>(text: &str) -> serde_json::Result<T> {
    serde_json::from_str(&without_nulls(text))
}

/// [`from_str`] for raw bytes (the body as it came off the wire).
pub fn from_slice<T: DeserializeOwned>(bytes: &[u8]) -> serde_json::Result<T> {
    serde_json::from_str(&without_nulls(&text_of(bytes)?))
}

/// Everything that does not depend on `T` lives here, out of line, once: the
/// generic functions above are ONE call to serde_json each, what a parse site
/// paid before this module. Calling it from two branches (stripped or not) was
/// a second call per type: 22,5 KB of `libnz_ffi.so` over plain serde_json,
/// 13 KB in this form (host release build, 2026-12-14; the `armeabi-v7a`
/// library had crossed `mobile/tools/size-guard.sh`'s ceiling).
#[inline(never)]
fn without_nulls(text: &str) -> std::borrow::Cow<'_, str> {
    match strip_null_members(text) {
        Some(stripped) => std::borrow::Cow::Owned(stripped),
        None => std::borrow::Cow::Borrowed(text),
    }
}

/// The body as text. Not UTF-8: serde_json words the error, through ONE type
/// for every `T` (a `from_slice::<T>` here was a second deserializer per type);
/// a body it would still accept is read lossily.
#[inline(never)]
fn text_of(bytes: &[u8]) -> serde_json::Result<std::borrow::Cow<'_, str>> {
    match std::str::from_utf8(bytes) {
        Ok(text) => Ok(std::borrow::Cow::Borrowed(text)),
        Err(_) => {
            serde_json::from_slice::<serde::de::IgnoredAny>(bytes)?;
            Ok(String::from_utf8_lossy(bytes))
        }
    }
}

/// `text` without its `"key": null` object members, or `None` when it has none
/// (the caller then parses the original, no copy made).
///
/// A tokenizer, not a parser: it follows strings (escapes included) and the
/// nesting of objects and arrays, and removes a member whose value is the
/// literal `null` together with the comma that separated it. A `null` in an
/// array is a position and stays. Malformed JSON comes out as malformed as it
/// went in, for serde_json to refuse with its own message.
pub fn strip_null_members(text: &str) -> Option<String> {
    let bytes = text.as_bytes();
    if !bytes.windows(4).any(|window| window == b"null") {
        return None;
    }
    // One frame per open container: whether it is an object, where its current
    // member began in `out` (its comma, or just after the brace), and whether a
    // member was cut right after the brace (its following comma must go too).
    struct Frame {
        object: bool,
        member_start: usize,
        drop_comma: bool,
    }
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut stack: Vec<Frame> = Vec::new();
    let mut cut = false;
    let mut i = 0;
    while i < bytes.len() {
        let byte = bytes[i];
        match byte {
            b'"' => {
                let start = i;
                i += 1;
                while i < bytes.len() {
                    match bytes[i] {
                        b'\\' => i += 2,
                        b'"' => {
                            i += 1;
                            break;
                        }
                        _ => i += 1,
                    }
                }
                let end = i.min(bytes.len());
                out.extend_from_slice(&bytes[start..end]);
                continue;
            }
            b'{' | b'[' => {
                out.push(byte);
                stack.push(Frame {
                    object: byte == b'{',
                    member_start: out.len(),
                    drop_comma: false,
                });
            }
            b'}' | b']' => {
                stack.pop();
                out.push(byte);
            }
            b',' => match stack.last_mut() {
                Some(frame) if frame.object && frame.drop_comma => {
                    // The member before this comma was cut right after `{`.
                    frame.drop_comma = false;
                }
                Some(frame) if frame.object => {
                    frame.member_start = out.len();
                    out.push(byte);
                }
                _ => out.push(byte),
            },
            b'n' if bytes[i..].starts_with(b"null") => {
                let after_colon = out
                    .iter()
                    .rev()
                    .find(|b| !b.is_ascii_whitespace())
                    .is_some_and(|b| *b == b':');
                match stack.last_mut() {
                    Some(frame) if frame.object && after_colon => {
                        let opened = out.get(frame.member_start).is_none_or(|b| *b != b',');
                        out.truncate(frame.member_start);
                        frame.drop_comma = opened;
                        cut = true;
                    }
                    _ => out.extend_from_slice(b"null"),
                }
                i += 4;
                continue;
            }
            _ => out.push(byte),
        }
        i += 1;
    }
    if !cut {
        return None;
    }
    // Only ASCII bytes were removed, between whole tokens: still UTF-8.
    String::from_utf8(out).ok()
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

    #[test]
    fn the_text_pass_and_the_value_pass_agree() {
        let cases = [
            r#"{"a":null}"#,
            r#"{"a":null,"b":1}"#,
            r#"{"b":1,"a":null}"#,
            r#"{ "a" : null , "b" : null , "c" : [null, {"d": null}, "null"] }"#,
            r#"{"s":"a \" null, \\","n":null,"o":{"x":null,"y":{"z":null}}}"#,
            r#"[{"a":null},{"b":2,"c":null,"d":3}]"#,
            r#"{"nullable":"null","nu":null}"#,
            r#"{"a":[],"b":{},"c":null}"#,
        ];
        for text in cases {
            let stripped = strip_null_members(text).unwrap_or_else(|| text.to_owned());
            let via_text: Value = serde_json::from_str(&stripped)
                .unwrap_or_else(|e| panic!("{text} -> {stripped}: {e}"));
            let mut via_value: Value = serde_json::from_str(text).unwrap();
            drop_nulls(&mut via_value);
            assert_eq!(via_text, via_value, "{text} -> {stripped}");
        }
        assert_eq!(
            strip_null_members(r#"{"a":1,"b":[null]}"#),
            None,
            "nothing cut, no copy"
        );
        assert_eq!(strip_null_members(r#"{"a":"x"}"#), None);
    }
}
