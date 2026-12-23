//! A track list as JSON: `neezer/webui/__init__.py`'s `_row_dicts` and the
//! `json.dumps` after it, in one pass. A fix to one is a fix to both.
//!
//! Whatever a row holds that is not expected here is an error, never a guess:
//! the caller then builds the answer in Python.

use std::borrow::Cow;
use std::collections::HashMap;
use std::io::Write;

use pyo3::exceptions::{PyTypeError, PyValueError};
use pyo3::prelude::*;
use pyo3::types::{PyBool, PyBytes, PyFloat, PyInt, PyList, PyString, PyTuple};

use crate::json;

/// The columns of a row, in order: `webui._ROW_FIELDS` must say the same, or
/// `neezer/native.py` does not use this module.
pub const ROW_FIELDS: [&str; 18] = [
    "id",
    "deezer_id",
    "title",
    "duration",
    "unavailable",
    "gain",
    "youtube_id",
    "bitrate",
    "release_date",
    "artist_id",
    "artist_deezer_id",
    "artist_name",
    "album_id",
    "album_deezer_id",
    "album_name",
    "album_cover_md5",
    "path",
    "last_modification",
];
pub const CREDIT_FIELDS: [&str; 5] = ["track_id", "deezer_id", "artist_id", "name", "role"];

type Row<'a, 'py> = &'a [Bound<'py, PyAny>];

/// Where a row comes from. The ONE place that reads the columns naming a
/// source: everything below asks this instead.
enum Source<'a> {
    /// An upload or a scanned file.
    Local,
    /// The YouTube fallback, by its video.
    Youtube(&'a str),
    /// Imported from the provider, by the id it has there.
    Provider {
        track: &'a str,
        artist: &'a str,
        album: &'a str,
    },
}

fn source<'a>(row: Row<'a, '_>) -> PyResult<Source<'a>> {
    Ok(match text(&row[1])? {
        Some(track) => Source::Provider {
            track,
            artist: text(&row[10])?.unwrap_or(""),
            album: text(&row[13])?.unwrap_or(""),
        },
        None => match text(&row[6])? {
            Some(video) if !video.is_empty() => Source::Youtube(video),
            _ => Source::Local,
        },
    })
}

/// One entry of `artists`.
struct Credit<'a> {
    id: Cow<'a, str>,
    name: Option<&'a str>,
    role: Option<&'a str>,
}

/// `rows` and `credits` as the queries gave them -> the JSON array, compact,
/// keys sorted, non-ASCII escaped.
#[pyfunction]
pub fn tracks_json<'py>(
    py: Python<'py>,
    rows: &Bound<'py, PyList>,
    credits: &Bound<'py, PyList>,
) -> PyResult<Bound<'py, PyBytes>> {
    let credits = tuples(credits, CREDIT_FIELDS.len())?;
    let rows = tuples(rows, ROW_FIELDS.len())?;
    let mut credited: HashMap<&str, Vec<Credit>> = HashMap::with_capacity(rows.len());
    for credit in &credits {
        credited
            .entry(required(&credit[0])?)
            .or_default()
            .push(Credit {
                id: id_or_uuid(text(&credit[1])?, required(&credit[2])?),
                name: text(&credit[3])?,
                role: text(&credit[4])?,
            });
    }
    let mut out = Vec::with_capacity(rows.len() * 640 + 2);
    out.push(b'[');
    for (n, row) in rows.iter().enumerate() {
        if n > 0 {
            out.push(b',');
        }
        track(&mut out, row, &credited)?;
    }
    out.push(b']');
    Ok(PyBytes::new(py, &out))
}

fn track(
    out: &mut Vec<u8>,
    row: Row<'_, '_>,
    credited: &HashMap<&str, Vec<Credit>>,
) -> PyResult<()> {
    let source = source(row)?;
    let raw_id = required(&row[0])?;
    let id = json::dashed(raw_id);
    let artist_name = text(&row[11])?;
    let artist_row = required(&row[9])?;
    let album_row = json::dashed(required(&row[12])?);

    // Who the row credits, and the ids its artist and album open.
    let alone;
    let (artist_id, album_id, artists): (Cow<str>, Cow<str>, &[Credit]) = match &source {
        Source::Local | Source::Youtube(_) => {
            let artist = json::dashed(artist_row);
            alone = [main_credit(artist.clone(), artist_name)];
            (artist, album_row.clone(), &alone)
        }
        Source::Provider { artist, album, .. } => {
            let artists = match credited.get(raw_id) {
                Some(found) => found.as_slice(),
                None => {
                    alone = [main_credit(
                        id_or_uuid(Some(artist), artist_row),
                        artist_name,
                    )];
                    &alone
                }
            };
            ((*artist).into(), (*album).into(), artists)
        }
    };

    // The keys, in the order `sort_keys` puts them.
    out.extend_from_slice(b"{\"album\":{\"cover\":\"/api/cover/");
    json::raw(
        out,
        match source {
            Source::Youtube(_) => &id,
            _ => &album_row,
        },
    );
    out.extend_from_slice(b"\",\"deezer_id\":");
    json::text(out, &album_id);
    out.extend_from_slice(b",\"title\":");
    json::optional(out, text(&row[14])?);
    out.extend_from_slice(b"},\"artist\":{\"deezer_id\":");
    json::text(out, &artist_id);
    out.extend_from_slice(b",\"name\":");
    json::optional(out, artist_name);
    out.extend_from_slice(b"},\"artists\":[");
    for (n, credit) in artists.iter().enumerate() {
        out.extend_from_slice(if n > 0 {
            b",{\"deezer_id\":"
        } else {
            b"{\"deezer_id\":"
        });
        json::text(out, &credit.id);
        out.extend_from_slice(b",\"name\":");
        json::optional(out, credit.name);
        out.extend_from_slice(b",\"role\":");
        json::optional(out, credit.role);
        out.push(b'}');
    }
    out.push(b']');

    let rate = integer(&row[7])?;
    let file = match source {
        // Its own label: the rate the file really has, 0 until it is here.
        Source::Youtube(_) => None,
        Source::Local => suffix(&row[16])?,
        Source::Provider { .. } if row[17].is_truthy()? => suffix(&row[16])?,
        Source::Provider { .. } => None,
    };
    if matches!(source, Source::Youtube(_)) || (file.is_some() && rate > 0) {
        write!(out, ",\"bitrate\":{rate}")?;
    }
    out.extend_from_slice(b",\"deezer_id\":");
    json::text(
        out,
        match source {
            Source::Provider { track, .. } => track,
            _ => &id,
        },
    );
    out.extend_from_slice(b",\"display_artist\":");
    match source {
        Source::Provider { .. } => display_artist(out, artists, artist_name)?,
        _ => json::optional(out, artist_name),
    }
    write!(out, ",\"duration\":{}", integer(&row[3])?)?;
    out.extend_from_slice(b",\"explicit\":false,\"gain\":");
    number(out, &row[5])?;
    out.extend_from_slice(b",\"id\":");
    json::text(out, &id);
    if !matches!(source, Source::Provider { .. }) {
        out.extend_from_slice(b",\"local\":true");
    }
    if let Some(suffix) = &file {
        out.extend_from_slice(b",\"quality\":\"");
        let (name, lossless) = quality(suffix);
        json::raw(out, &name);
        if !lossless && rate != 0 {
            write!(out, " {rate}")?;
        }
        out.push(b'"');
    }
    out.extend_from_slice(b",\"release_date\":");
    json::optional(out, text(&row[8])?);
    if matches!(source, Source::Youtube(_)) {
        out.extend_from_slice(b",\"source\":\"youtube\"");
    }
    if let Some(suffix) = &file {
        out.extend_from_slice(b",\"suffix\":");
        json::text(out, suffix);
    }
    out.extend_from_slice(b",\"title\":");
    json::optional(out, text(&row[2])?);
    out.extend_from_slice(b",\"unavailable\":");
    json::boolean(out, row[4].is_truthy()?);
    if let Source::Youtube(video) = source {
        out.extend_from_slice(b",\"youtube_id\":");
        json::text(out, video);
    }
    out.push(b'}');
    Ok(())
}

fn main_credit<'a>(id: Cow<'a, str>, name: Option<&'a str>) -> Credit<'a> {
    Credit {
        id,
        name,
        role: Some("Main"),
    }
}

/// `str(provider_id or _uuid_text(row_id))`.
fn id_or_uuid<'a>(provider_id: Option<&'a str>, row_id: &'a str) -> Cow<'a, str> {
    match provider_id {
        Some(id) if !id.is_empty() => id.into(),
        _ => json::dashed(row_id),
    }
}

/// `_display_artist`: "A, B feat. C", everyone plainly when nobody is Main.
fn display_artist(out: &mut Vec<u8>, artists: &[Credit], fallback: Option<&str>) -> PyResult<()> {
    let start = out.len();
    out.push(b'"');
    let mut empty = true;
    for main in [true, false] {
        let mut first = true;
        for credit in artists.iter().filter(|c| (c.role == Some("Main")) == main) {
            let name = credit
                .name
                .ok_or_else(|| PyTypeError::new_err("a credit without a name"))?;
            if !first {
                out.extend_from_slice(b", ");
            } else if !main && !empty {
                out.extend_from_slice(b" feat. ");
            }
            first = false;
            json::raw(out, name);
        }
        empty &= first;
        // Nobody Main, and names that say nothing: the row's artist.
        if !main && out.len() == start + 1 && !artists.iter().any(|c| c.role == Some("Main")) {
            out.truncate(start);
            json::optional(out, fallback);
            return Ok(());
        }
    }
    out.push(b'"');
    Ok(())
}

/// `os.path.splitext(path)[1][1:].lower()`, None when there is nothing.
fn suffix(path: &Bound<'_, PyAny>) -> PyResult<Option<String>> {
    let path = text(path)?.unwrap_or("");
    let name = path.rsplit('/').next().unwrap_or("");
    let found = match name.rfind('.') {
        // Leading dots are part of the name: ".flac" has no suffix.
        Some(dot) if name[..dot].bytes().any(|b| b != b'.') => &name[dot + 1..],
        _ => "",
    };
    if !found.is_ascii() {
        return Err(PyValueError::new_err("a suffix whose case Python decides"));
    }
    Ok((!found.is_empty()).then(|| found.to_ascii_lowercase()))
}

/// `_QUALITY_NAMES`, and whether it is one of `_LOSSLESS_SUFFIXES`.
fn quality(suffix: &str) -> (Cow<'static, str>, bool) {
    let (name, lossless) = match suffix {
        "flac" => ("FLAC", true),
        "alac" => ("ALAC", true),
        "wav" => ("WAV", true),
        "wv" => ("WavPack", true),
        "ape" => ("APE", true),
        "aif" | "aiff" | "aifc" => ("AIFF", true),
        "dsf" => ("DSD", true),
        "opus" => ("OPUS", false),
        "ogg" | "oga" => ("VORBIS", false),
        "m4a" | "mp4" | "aac" => ("AAC", false),
        "mp3" => ("MP3", false),
        "mp2" => ("MP2", false),
        other => return (other.to_ascii_uppercase().into(), false),
    };
    (name.into(), lossless)
}

// -- reading Python values ------------------------------------------------------

fn tuples<'py>(list: &Bound<'py, PyList>, width: usize) -> PyResult<Vec<Vec<Bound<'py, PyAny>>>> {
    list.iter()
        .map(|row| {
            let row = row.cast_into::<PyTuple>()?;
            if row.len() != width {
                return Err(PyValueError::new_err("a row of another width"));
            }
            Ok(row.iter().collect())
        })
        .collect()
}

fn text<'a>(value: &'a Bound<'_, PyAny>) -> PyResult<Option<&'a str>> {
    if value.is_none() {
        return Ok(None);
    }
    value.cast::<PyString>()?.to_str().map(Some)
}

fn required<'a>(value: &'a Bound<'_, PyAny>) -> PyResult<&'a str> {
    text(value)?.ok_or_else(|| PyTypeError::new_err("an id is missing"))
}

/// `value or 0` of an integer column.
fn integer(value: &Bound<'_, PyAny>) -> PyResult<i64> {
    if value.is_none() {
        return Ok(0);
    }
    if !value.is_exact_instance_of::<PyInt>() {
        return Err(PyTypeError::new_err("not an integer"));
    }
    value.extract()
}

/// A number as Python itself prints it, so no float can differ.
fn number(out: &mut Vec<u8>, value: &Bound<'_, PyAny>) -> PyResult<()> {
    if value.is_none() {
        out.extend_from_slice(b"null");
        return Ok(());
    }
    if value.is_instance_of::<PyBool>()
        || !(value.is_exact_instance_of::<PyInt>() || value.is_exact_instance_of::<PyFloat>())
    {
        return Err(PyTypeError::new_err("not a number"));
    }
    // NaN and the infinities have a JSON spelling of their own in Python.
    if !value.extract::<f64>()?.is_finite() {
        return Err(PyValueError::new_err("not a finite number"));
    }
    out.extend_from_slice(value.repr()?.to_str()?.as_bytes());
    Ok(())
}
