//! « Écoutés récemment »: the albums the last titles heard came from
//! (`Home.svelte#recentAlbums` over `stores.js#pushRecent`).
//!
//! The SPA keeps the last 30 titles per account and per device
//! (`persisted("recent.tracks", [], true)`) and draws up to 8 distinct albums,
//! newest first. The core does the same in its kv store, under a key that names
//! the account, so a second person signing in on the phone never sees the
//! first one's history.
//!
//! A title is noted when its voice STARTS (`player::on_started`), not when it is
//! asked for: a burst of « Suivant » flies over rows that never sounded, and
//! the web's `loadTrack` push would list them as « écoutés ». A gapless or
//! crossfaded arrival starts a voice too, so it is noted the same way.
//!
//! Disk only: nothing here asks the network, and the home reads it on every
//! open for free.

use serde::{Deserialize, Serialize};

use crate::core::Core;

/// The account the history was last noted for (see [`Core::heard_key`]).
const KEY_OWNER: &str = "home.recent.owner";

/// How many titles the device remembers (`stores.js#pushRecent`).
pub const RECENT_MAX: usize = 30;
/// How many albums the home draws (`Home.svelte#recentAlbums`).
pub const RECENT_ALBUMS: usize = 8;

/// `ids.NS_ALBUM` (`entity.js`): a catalogue album's row id is the uuid5 of its
/// Deezer id in this namespace, so the same album reached as a library row and
/// as a catalogue result is ONE sleeve, not two.
const NS_ALBUM: [u8; 16] = [
    0xa5, 0xba, 0xc9, 0xee, 0x76, 0x69, 0x50, 0x06, 0x80, 0x0f, 0xfd, 0x64, 0x6b, 0xea, 0x2c, 0xa3,
];

/// One title heard, as much of it as the shortcut draws.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct RecentTrack {
    /// The queue's key: what de-duplicates two plays of one title.
    pub key: String,
    /// What the album route is opened with (`trackEntityRef(t, "album", a)`).
    pub album: String,
    pub title: String,
    #[serde(default)]
    pub artist: String,
    #[serde(default)]
    pub cover: Option<String>,
}

/// One sleeve of « Écoutés récemment ».
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct RecentAlbum {
    /// The album route's id.
    pub id: String,
    pub title: String,
    pub artist: String,
    pub cover: Option<String>,
}

/// `entity.js#trackEntityRef` for an album: its row id, else the uuid5 of a
/// numeric Deezer id, else the provider id as it is.
fn album_ref(album: &nz_player::EntryAlbum) -> Option<String> {
    if let Some(id) = album.id.as_deref().filter(|id| !id.is_empty()) {
        return Some(id.to_owned());
    }
    let deezer = album.deezer_id.as_deref().filter(|id| !id.is_empty())?;
    if deezer.len() <= 20 && deezer.bytes().all(|b| b.is_ascii_digit()) {
        Some(nz_player::uuid5(&NS_ALBUM, deezer))
    } else {
        Some(deezer.to_owned())
    }
}

/// The record a started row leaves, or `None` for a row with no album to open
/// (a podcast episode, an upload with no album).
pub fn recent_track(entry: &nz_player::Entry) -> Option<RecentTrack> {
    if entry.is_podcast() {
        return None;
    }
    let album = entry.album.as_ref()?;
    let reference = album_ref(album)?;
    let artist = entry
        .artist
        .as_ref()
        .map(|artist| artist.name.trim().to_owned())
        .filter(|name| !name.is_empty())
        .or_else(|| {
            entry
                .artists
                .iter()
                .map(|artist| artist.name.trim())
                .find(|name| !name.is_empty())
                .map(str::to_owned)
        })
        .or_else(|| {
            entry
                .display_artist
                .as_deref()
                .map(str::trim)
                .filter(|line| !line.is_empty())
                .map(str::to_owned)
        })
        .unwrap_or_default();
    Some(RecentTrack {
        key: entry.key().to_owned(),
        album: reference,
        title: album.title.clone(),
        artist,
        cover: album.cover.clone().or_else(|| entry.cover.clone()),
    })
}

/// `pushRecent`: the title first, its older copy removed, the list cut at
/// [`RECENT_MAX`]. `false` when nothing changed (the same title again — a
/// `repeat=one` restart writes nothing).
pub fn push(list: &mut Vec<RecentTrack>, track: RecentTrack) -> bool {
    if track.key.is_empty() || list.first() == Some(&track) {
        return false;
    }
    list.retain(|old| old.key != track.key);
    list.insert(0, track);
    list.truncate(RECENT_MAX);
    true
}

/// `recentAlbums`: the first [`RECENT_ALBUMS`] distinct albums, newest first.
pub fn albums(list: &[RecentTrack]) -> Vec<RecentAlbum> {
    let mut out: Vec<RecentAlbum> = Vec::new();
    for track in list {
        if track.album.is_empty() || out.iter().any(|album| album.id == track.album) {
            continue;
        }
        out.push(RecentAlbum {
            id: track.album.clone(),
            title: track.title.clone(),
            artist: track.artist.clone(),
            cover: track.cover.clone(),
        });
        if out.len() >= RECENT_ALBUMS {
            break;
        }
    }
    out
}

impl Core {
    /// The kv key of the signed-in account's history, or `None` signed out.
    ///
    /// A launch with no link never learns `/me` (`session.rs#restore` opens no
    /// socket offline), yet the phone is still the same person's while it holds
    /// their cookie: the last account `/me` named is kept for that case, so a
    /// tunnel neither hides the history nor stops noting it. A logout drops
    /// the cookie, and with it this fallback.
    fn heard_key(&self) -> Option<String> {
        let known = self
            .me()
            .map(|me| me.user.id.as_str().to_owned())
            .filter(|id| !id.is_empty());
        let owner = match known {
            Some(id) => {
                if self.cache().kv().get::<String>(KEY_OWNER).as_deref() != Some(id.as_str()) {
                    let _ = self.cache().kv().set(KEY_OWNER, &id);
                }
                id
            }
            None if self.has_session() => self
                .cache()
                .kv()
                .get::<String>(KEY_OWNER)
                .filter(|id| !id.is_empty())?,
            None => return None,
        };
        Some(format!("home.recent.{owner}"))
    }

    /// The account's last titles, newest first. Disk only.
    pub fn recent_tracks(&self) -> Vec<RecentTrack> {
        self.heard_key()
            .and_then(|key| self.cache().kv().get::<Vec<RecentTrack>>(&key))
            .unwrap_or_default()
    }

    /// « Écoutés récemment »: no request.
    pub fn recent_albums(&self) -> Vec<RecentAlbum> {
        albums(&self.recent_tracks())
    }

    /// The player's note of a row whose voice started.
    pub(crate) fn note_recent(&self, entry: &nz_player::Entry) {
        let Some(track) = recent_track(entry) else {
            return;
        };
        let Some(key) = self.heard_key() else {
            return;
        };
        let _guard = RECENT_LOCK.lock().unwrap_or_else(|err| err.into_inner());
        let mut list = self
            .cache()
            .kv()
            .get::<Vec<RecentTrack>>(&key)
            .unwrap_or_default();
        if push(&mut list, track) {
            let _ = self.cache().kv().set(&key, &list);
        }
    }
}

/// Two starts in a row (a gapless handover right after a load) must not lose
/// one another between the read and the write.
static RECENT_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

#[cfg(test)]
mod tests {
    use super::*;

    fn entry(
        key: &str,
        album_id: Option<&str>,
        deezer: Option<&str>,
        title: &str,
    ) -> nz_player::Entry {
        nz_player::Entry {
            id: key.to_owned(),
            title: format!("titre {key}"),
            artist: Some(nz_player::EntryArtist {
                name: "Artiste".into(),
                ..Default::default()
            }),
            album: Some(nz_player::EntryAlbum {
                id: album_id.map(str::to_owned),
                deezer_id: deezer.map(str::to_owned),
                title: title.to_owned(),
                cover: Some(format!("/api/cover/{title}")),
            }),
            ..Default::default()
        }
    }

    #[test]
    fn the_newest_title_comes_first_and_a_replay_moves_it_up() {
        let mut list = Vec::new();
        for key in ["a", "b", "c"] {
            assert!(push(
                &mut list,
                recent_track(&entry(key, Some(key), None, key)).unwrap()
            ));
        }
        assert!(push(
            &mut list,
            recent_track(&entry("a", Some("a"), None, "a")).unwrap()
        ));
        let keys: Vec<&str> = list.iter().map(|t| t.key.as_str()).collect();
        assert_eq!(keys, ["a", "c", "b"]);
        assert!(
            !push(
                &mut list,
                recent_track(&entry("a", Some("a"), None, "a")).unwrap()
            ),
            "the same title again writes nothing"
        );
    }

    #[test]
    fn the_list_keeps_thirty_titles_and_draws_eight_albums() {
        let mut list = Vec::new();
        for i in 0..40 {
            let key = format!("t{i}");
            // Two titles per album: 20 albums over 40 titles.
            let album = format!("al{}", i / 2);
            push(
                &mut list,
                recent_track(&entry(&key, Some(&album), None, &album)).unwrap(),
            );
        }
        assert_eq!(list.len(), RECENT_MAX);
        let drawn = albums(&list);
        assert_eq!(drawn.len(), RECENT_ALBUMS);
        assert_eq!(drawn[0].id, "al19", "the newest album first");
        assert_eq!(drawn[1].id, "al18", "an album heard twice is one sleeve");
    }

    #[test]
    fn a_catalogue_album_is_the_same_sleeve_as_its_library_row() {
        // `entity.js`: uuid5(NS_ALBUM, "302127") — the server's own row id.
        let catalogue = recent_track(&entry("x", None, Some("302127"), "Discovery")).unwrap();
        // The server's `ids.album_uuid(302127)`, computed by Python.
        let expected = "f9da9aa5-2c85-501c-b96d-02961d0c3c8e";
        assert_eq!(catalogue.album, expected);
        let library = recent_track(&entry("y", Some(expected), None, "Discovery")).unwrap();
        let mut list = Vec::new();
        push(&mut list, catalogue);
        push(&mut list, library);
        assert_eq!(albums(&list).len(), 1);
    }

    #[test]
    fn an_episode_or_a_row_without_album_is_not_noted() {
        let mut episode = entry("e", Some("show"), None, "Émission");
        episode.podcast = Some(true);
        assert!(recent_track(&episode).is_none());
        let mut loose = entry("u", None, None, "");
        loose.album = None;
        assert!(recent_track(&loose).is_none());
    }
}
