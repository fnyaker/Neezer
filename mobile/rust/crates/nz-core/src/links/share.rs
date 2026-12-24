//! What the Android share sheet hands the app (`ACTION_SEND`, `text/plain`).
//!
//! A share is TEXT, not a URL: the YouTube app sends « Titre https://youtu.be/… »
//! or the bare link, a browser the page's URL, a messaging app whatever the
//! person selected. Two questions are answered here, in Rust so the rule is
//! tested on every CI run (the shell is Kotlin, which the Rust job cannot run):
//!
//! - [`shared_url`] — the first link in the text, its trailing punctuation off;
//! - [`youtube_video_id`] — the 11-character id when that link is ONE YouTube
//!   video (`watch?v=`, `youtu.be/`, `shorts/`, `live/`, `embed/`, `v/`, on
//!   `www.`, `m.`, `music.` and the no-cookie host), else `None`.
//!
//! A video link that also names a list (`watch?v=…&list=RD…`, what the YouTube
//! app shares from a mix) is the VIDEO: the person shared what was playing, and
//! the owner asked that a share « lance le son tout simplement ». A list alone
//! (`playlist?list=…`) is not a video, and stays the import it always was
//! (`super::parse`).
//!
//! Only the id crosses to the server (`GET /api/youtube/video?url=<id>`): the
//! share's tracking parameters (`si=`, `pp=`, `feature=`) are never sent on.

use crate::core::Url;

/// How long a video id is, on every YouTube host.
pub const VIDEO_ID_LEN: usize = 11;

/// The hosts that serve a YouTube video page.
fn is_youtube_host(url: &Url) -> bool {
    url.host_is_or_under("youtube.com")
        || url.host_is_or_under("youtube-nocookie.com")
        || url.hostname() == "youtu.be"
}

/// Whether `text` is a well-formed video id: 11 of `[A-Za-z0-9_-]`.
pub fn is_video_id(text: &str) -> bool {
    text.len() == VIDEO_ID_LEN
        && text
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_')
}

/// The prefixes a link is recognised by when the share dropped its scheme
/// (« youtu.be/abc » typed or copied without `https://`).
const BARE_HOSTS: [&str; 5] = [
    "youtu.be/",
    "www.youtube.com/",
    "m.youtube.com/",
    "music.youtube.com/",
    "youtube.com/",
];

/// Characters a sentence puts right after a link, never part of it.
const TRAILING: &[char] = &[
    '.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '"', '\'', '»', '…',
];

/// The first link in a shared text, or `None` when it holds none.
///
/// A link starts at `http://` or `https://` (any case), or at one of the
/// YouTube hosts written without a scheme, and ends at the first white space;
/// trailing punctuation is a sentence's, not the link's. A link wrapped in
/// `<…>` or « … » keeps only its inside.
pub fn shared_url(text: &str) -> Option<String> {
    let lower = text.to_ascii_lowercase();
    let schemed = ["https://", "http://"]
        .iter()
        .filter_map(|scheme| lower.find(scheme))
        .min();
    let bare = BARE_HOSTS
        .iter()
        .filter_map(|host| {
            lower.match_indices(host).map(|(at, _)| at).find(|&at| {
                // A host inside a word ("notyoutube.com/") is not this host.
                at == 0
                    || !lower[..at]
                        .chars()
                        .next_back()
                        .is_some_and(|c| c.is_alphanumeric() || c == '.' || c == '/')
            })
        })
        .min();
    let (start, needs_scheme) = match (schemed, bare) {
        (Some(s), Some(b)) if b < s => (b, true),
        (Some(s), _) => (s, false),
        (None, Some(b)) => (b, true),
        (None, None) => return None,
    };
    // `to_ascii_lowercase` keeps every byte offset, so `start` indexes `text`.
    let rest = &text[start..];
    let end = rest
        .find(|c: char| c.is_whitespace() || c == '<' || c == '«')
        .unwrap_or(rest.len());
    let link = rest[..end].trim_end_matches(TRAILING);
    if link.is_empty() {
        return None;
    }
    let link = if needs_scheme {
        format!("https://{link}")
    } else {
        link.to_owned()
    };
    // Something that only looks like a link ("http://" alone) is not one.
    Url::parse(&link).filter(|url| !url.hostname().is_empty())?;
    Some(link)
}

/// The id of the ONE YouTube video `link` names, or `None`.
///
/// `link` may be a whole shared text: its first link is read ([`shared_url`]).
/// A bare 11-character id is accepted too (what a tool or a test pastes).
pub fn youtube_video_id(link: &str) -> Option<String> {
    let trimmed = link.trim();
    if is_video_id(trimmed) {
        return Some(trimmed.to_owned());
    }
    let url = Url::parse(&shared_url(trimmed)?)?;
    if !is_youtube_host(&url) {
        return None;
    }
    let segments: Vec<&str> = url
        .path
        .split('/')
        .filter(|part| !part.is_empty())
        .collect();
    let candidate = if url.hostname() == "youtu.be" {
        segments.first().copied()
    } else {
        match segments.as_slice() {
            ["watch", ..] => query_value(url.query.as_deref(), "v"),
            ["shorts" | "live" | "embed" | "v" | "e", id, ..] => Some(*id),
            _ => None,
        }
    };
    candidate.filter(|id| is_video_id(id)).map(str::to_owned)
}

/// The video a link PASTED IN THE SEARCH BOX names (`youtube.js#videoLink`), or
/// `None`: the text is then words to search for.
///
/// Stricter than a share ([`youtube_video_id`]): the whole box must be the link
/// (a sentence around it is a search), and eleven letters typed alone are a word,
/// not a video.
pub fn pasted_video(text: &str) -> Option<String> {
    let text = text.trim();
    if text.is_empty() || text.len() > 2048 || text.contains(char::is_whitespace) {
        return None;
    }
    let url = if text.contains("://") {
        Url::parse(text)?
    } else {
        Url::parse(&format!("https://{text}"))?
    };
    if url.userinfo || !matches!(url.origin().port(), 80 | 443) {
        return None;
    }
    let segments: Vec<&str> = url
        .path
        .split('/')
        .filter(|part| !part.is_empty())
        .collect();
    let id = match (url.hostname(), segments.as_slice()) {
        ("youtu.be" | "www.youtu.be", [id]) => *id,
        ("youtube.com" | "www.youtube.com" | "m.youtube.com" | "music.youtube.com", path) => {
            match path {
                ["watch"] => query_value(url.query.as_deref(), "v")?,
                ["shorts" | "embed" | "live" | "v", id] => *id,
                _ => return None,
            }
        }
        _ => return None,
    };
    is_video_id(id).then(|| id.to_owned())
}

/// One query parameter's raw value.
fn query_value<'a>(query: Option<&'a str>, name: &str) -> Option<&'a str> {
    query?.split('&').find_map(|pair| {
        let (key, value) = pair.split_once('=')?;
        (key == name).then_some(value)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const ID: &str = "dQw4w9WgXcQ";

    /// Every form the YouTube app, YouTube Music and a browser share, with the
    /// text around it the share sheet adds.
    #[test]
    fn every_shared_form_of_one_video_names_its_id() {
        let cases = [
            format!("https://youtu.be/{ID}"),
            format!("https://youtu.be/{ID}?si=AbCdEf123"),
            format!("Never Gonna Give You Up https://youtu.be/{ID}?si=x"),
            format!("Regarde ça : https://www.youtube.com/watch?v={ID}&pp=ygU. Trop bien !"),
            format!("https://m.youtube.com/watch?feature=share&v={ID}"),
            format!("https://music.youtube.com/watch?v={ID}&si=abc"),
            format!("https://www.youtube.com/shorts/{ID}?feature=share"),
            format!("https://www.youtube.com/live/{ID}"),
            format!("https://www.youtube-nocookie.com/embed/{ID}"),
            format!("https://youtube.com/v/{ID}"),
            format!("HTTPS://WWW.YOUTUBE.COM/watch?v={ID}"),
            format!("youtu.be/{ID}"),
            format!("« https://youtu.be/{ID} »"),
            format!("<https://youtu.be/{ID}>"),
            // A video played from a mix: the video, not the list.
            format!("https://www.youtube.com/watch?v={ID}&list=RD{ID}&start_radio=1"),
            ID.to_owned(),
        ];
        for case in &cases {
            assert_eq!(youtube_video_id(case).as_deref(), Some(ID), "{case}");
        }
    }

    /// A list, a channel, another site, a broken id: no video, no request.
    #[test]
    fn what_is_not_one_youtube_video_is_none() {
        for case in [
            "https://www.youtube.com/playlist?list=PL123",
            "https://www.youtube.com/@stromae",
            "https://www.youtube.com/channel/UC123",
            "https://www.youtube.com/",
            "https://www.youtube.com/watch",
            "https://www.youtube.com/watch?v=short",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQextra",
            "https://youtu.be/",
            "https://www.deezer.com/track/3135556",
            "https://notyoutube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.com.evil.example/watch?v=dQw4w9WgXcQ",
            "ftp://youtu.be/dQw4w9WgXcQ",
            "un simple texte",
            "",
            "dQw4w9WgXc!",
        ] {
            assert_eq!(youtube_video_id(case), None, "{case}");
        }
    }

    /// The first link of a text, its sentence punctuation off; nothing when the
    /// text holds none.
    #[test]
    fn the_first_link_of_a_shared_text_is_kept_whole() {
        assert_eq!(
            shared_url("Écoute https://www.deezer.com/playlist/908622995, c'est top").as_deref(),
            Some("https://www.deezer.com/playlist/908622995")
        );
        assert_eq!(
            shared_url("a https://a.example/x puis https://b.example/y").as_deref(),
            Some("https://a.example/x")
        );
        assert_eq!(
            shared_url("(voir https://neezer.example/app/#/album/12)").as_deref(),
            Some("https://neezer.example/app/#/album/12")
        );
        assert_eq!(
            shared_url("youtube.com/watch?v=dQw4w9WgXcQ").as_deref(),
            Some("https://youtube.com/watch?v=dQw4w9WgXcQ")
        );
        assert_eq!(shared_url("rien ici"), None);
        assert_eq!(shared_url("https://"), None);
        assert_eq!(shared_url(""), None);
    }

    /// A hostile share never panics: every prefix of a text full of wide
    /// characters and half links.
    #[test]
    fn a_hostile_share_is_never_a_panic() {
        let hostile = "é😀 https://youtu.be/é😀 « youtu.be/ » http:// www.youtube.com/watch?v=😀";
        for end in (0..=hostile.len()).filter(|end| hostile.is_char_boundary(*end)) {
            let _ = shared_url(&hostile[..end]);
            let _ = youtube_video_id(&hostile[..end]);
        }
    }

    /// The web's own two tables (`webapp/test/youtube.test.mjs`).
    #[test]
    fn a_link_pasted_in_the_box_is_read_like_the_web() {
        for link in [
            format!("https://www.youtube.com/watch?v={ID}"),
            format!("https://youtube.com/watch?v={ID}&t=42s"),
            format!("http://m.youtube.com/watch?feature=share&v={ID}"),
            format!("https://music.youtube.com/watch?v={ID}&si=abc"),
            format!("https://youtu.be/{ID}?si=XyZ"),
            format!("youtu.be/{ID}"),
            format!("  www.youtube.com/watch?v={ID}  "),
            format!("https://www.youtube.com/shorts/{ID}"),
            format!("https://www.youtube.com/embed/{ID}?start=3"),
            format!("https://www.youtube.com/live/{ID}"),
            format!("HTTPS://WWW.YOUTUBE.COM/watch?v={ID}"),
        ] {
            assert_eq!(pasted_video(&link).as_deref(), Some(ID), "{link}");
        }
        for text in [
            String::new(),
            ID.to_owned(),
            "alors on danse".to_owned(),
            format!("https://www.youtube.com/watch?v={}", &ID[1..]),
            "https://www.youtube.com/playlist?list=PL1".to_owned(),
            "https://www.youtube.com/@RickAstleyYT".to_owned(),
            format!("https://evil.example/watch?v={ID}"),
            format!("https://youtube.com.evil.example/watch?v={ID}"),
            format!("https://youtube.com@evil.example/watch?v={ID}"),
            format!("https://user:pw@youtube.com/watch?v={ID}"),
            format!("https://youtube.com:8443/watch?v={ID}"),
            format!("javascript://youtube.com/watch?v={ID}"),
            format!("https://youtu.be/{ID}/extra"),
            format!("https://www.youtube.com/watch?v={ID} et la suite"),
        ] {
            assert_eq!(pasted_video(&text), None, "{text}");
        }
    }
}
