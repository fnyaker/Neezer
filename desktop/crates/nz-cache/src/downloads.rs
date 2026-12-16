//! The person's downloads ("hors ligne"): what was chosen per playlist, album
//! or show, the work left to do, and the files — under
//! `$XDG_DATA_HOME/neezer/offline/`, which the LRU never touches.
//!
//! Three rules from `webapp/src/lib/offline.js` and the note's *Caches*:
//!
//! - **A file is published only once complete**: bytes go to `<digest>.part`,
//!   `complete` renames it and reads the length back.
//! - **Nothing deletes a download but the person**: `remove_set` / `remove` are
//!   the only paths, and they are only reachable from a command the person gave.
//! - **Each failure keeps its CAUSE**, not a count: `mark(…, Failed, Some(cause))`
//!   is what a screen prints (rule 2).
//!
//! A track can be in several sets (its album, two playlists) and is downloaded
//! ONCE — `downloads` is keyed by `(owner, track)`, and `download_members` says
//! which sets want it, so removing one set takes back only what nothing else
//! needs. That link is why the table exists at all.

use std::fs;
use std::io::{Error as IoError, ErrorKind};
use std::path::PathBuf;

use rusqlite::params;
use tracing::debug;

use crate::{Cache, Quality, Result, TrackId, now_ms, parse_quality, quality_name, track_digest};

/// A row whose file can be played: published (`done`), or a re-download still
/// holding its older copy — the file's extension names another quality than the
/// row asks for (a fresh reservation's file is named for the row's own quality,
/// and is not on the disk before it is published). On the `downloads` table
/// aliased `d`.
const PLAYABLE: &str = "(d.state = 'done' OR (d.file IS NOT NULL \
     AND substr(d.file, length(d.file) - length(d.quality)) != '.' || d.quality))";

/// The quality a published file is named for (`<digest>.<QUALITY>`).
fn quality_of_file(file: &str) -> Option<Quality> {
    let (_, extension) = file.rsplit_once('.')?;
    if extension == "part" {
        return None;
    }
    parse_quality(extension)
}

/// Where a download is in its life.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum DownloadState {
    /// Chosen, nothing fetched yet.
    Pending,
    /// Bytes are being written (after a restart this goes back to the queue).
    Active,
    /// Published: the file is complete and playable.
    Done,
    /// Gave up, with a cause in `error`.
    Failed,
}

impl DownloadState {
    /// The TEXT spelling in the database.
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Pending => "pending",
            Self::Active => "active",
            Self::Done => "done",
            Self::Failed => "failed",
        }
    }

    /// Reads a row's state. An unknown word (a newer build) is treated as
    /// pending, so the work is retried rather than dropped.
    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "pending" => Some(Self::Pending),
            "active" => Some(Self::Active),
            "done" => Some(Self::Done),
            "failed" => Some(Self::Failed),
            _ => None,
        }
    }
}

/// One track chosen for offline, at the quality chosen when it was added.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DownloadTrack {
    /// The track's universal id.
    pub track: TrackId,
    /// The quality to transcode it at.
    pub quality: Quality,
}

/// One piece of work still to do.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DownloadJob {
    /// Which track.
    pub track: TrackId,
    /// At which quality.
    pub quality: Quality,
    /// Pending, or already being written (a job interrupted by a restart).
    pub state: DownloadState,
}

/// A playlist, album or show chosen for offline, with its progress.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DownloadSet {
    /// `playlist`, `album` or `show`.
    pub kind: String,
    /// The server's id of that entity.
    pub ident: String,
    /// The title, kept locally so the list opens offline.
    pub title: String,
    /// When it was added (ms since the epoch).
    pub added_at: i64,
    /// How many tracks it wants.
    pub tracks: usize,
    /// How many of those are published.
    pub done: usize,
}

/// A person's whole offline workload, for the badge and the settings screen.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct DownloadProgress {
    /// Chosen, not started.
    pub pending: usize,
    /// Being written right now (or interrupted by a restart).
    pub active: usize,
    /// Published and playable.
    pub done: usize,
    /// Gave up; each has its cause in the database.
    pub failed: usize,
    /// Bytes published.
    pub bytes: i64,
}

/// What one set still has to do, read from the store's own rows (never from a
/// label map a phone may not have): how many of its titles are queued or being
/// written, and which ones failed.
///
/// [`DownloadSet`] is a public literal the desktop's benches build field by
/// field, so this is its own value rather than two more fields there.
/// `running` is `pending > 0`: a set whose last titles FAILED is settled, not
/// running (a failure is a wanted title that is not there, and « Réessayer » is
/// what the person can do about it).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct SetWork {
    /// Queued or being written (`pending` + `active`).
    pub pending: usize,
    /// The titles of this set that gave up, each with its cause in `failures`.
    pub failed: Vec<TrackId>,
}

/// The downloads store.
pub struct Downloads<'a> {
    cache: &'a Cache,
}

impl<'a> Downloads<'a> {
    pub(crate) fn new(cache: &'a Cache) -> Self {
        Self { cache }
    }

    /// Chooses a playlist/album/show for offline: the set's row, its tracks as
    /// pending work, and their membership — one transaction, so a crash cannot
    /// leave a set that claims tracks nobody queued.
    ///
    /// A track that is already downloaded keeps its file (and its quality):
    /// asking for a playlist again must not discard what is on disk.
    /// Returns how many tracks were newly linked.
    pub fn add_set(
        &self,
        owner: &str,
        kind: &str,
        ident: &str,
        title: &str,
        tracks: &[DownloadTrack],
    ) -> Result<usize> {
        self.cache.write(|cache, conn| {
            cache.exec(
                conn,
                "INSERT INTO download_sets(owner, kind, ident, title, added_at) \
                 VALUES(?1, ?2, ?3, ?4, ?5) \
                 ON CONFLICT(owner, kind, ident) DO UPDATE SET title = excluded.title",
                params![owner, kind, ident, title, now_ms()],
            )?;
            let mut linked = 0usize;
            for DownloadTrack { track, quality } in tracks {
                cache.exec(
                    conn,
                    "INSERT INTO downloads(owner, track, quality, file, bytes, state, error, added_at) \
                     VALUES(?1, ?2, ?3, NULL, NULL, 'pending', NULL, ?4) \
                     ON CONFLICT(owner, track) DO NOTHING",
                    params![owner, track.as_str(), quality_name(*quality), now_ms()],
                )?;
                linked += cache.exec(
                    conn,
                    "INSERT INTO download_members(owner, kind, ident, track) VALUES(?1, ?2, ?3, ?4) \
                     ON CONFLICT(owner, kind, ident, track) DO NOTHING",
                    params![owner, kind, ident, track.as_str()],
                )?;
            }
            Ok(linked)
        })
    }

    /// Asks every title of a set again at `quality` (« Retélécharger en… »).
    ///
    /// A title already on the device at another quality goes back to
    /// `pending` with its file KEPT: it plays (and counts as downloaded) until
    /// the new file is published, which then deletes it (`reserve` keeps it,
    /// `publish` replaces it). A title being fetched right now is left to
    /// finish. Returns how many titles were queued again.
    pub fn requalify_set(
        &self,
        owner: &str,
        kind: &str,
        ident: &str,
        quality: Quality,
    ) -> Result<usize> {
        self.cache.write(|cache, conn| {
            cache.exec(
                conn,
                "UPDATE downloads SET quality = ?4, state = 'pending', error = NULL \
                 WHERE owner = ?1 AND state != 'active' AND quality != ?4 \
                   AND track IN (SELECT track FROM download_members \
                                 WHERE owner = ?1 AND kind = ?2 AND ident = ?3)",
                params![owner, kind, ident, quality_name(quality)],
            )
        })
    }

    /// Takes a set back: its membership goes, and the tracks no other set wants
    /// are deleted with their files. Returns how many downloads were removed.
    pub fn remove_set(&self, owner: &str, kind: &str, ident: &str) -> Result<usize> {
        let (removed, files) = self.cache.write(|cache, conn| {
            let tracks = cache.rows(
                conn,
                "SELECT track FROM download_members WHERE owner = ?1 AND kind = ?2 AND ident = ?3",
                params![owner, kind, ident],
                |row| row.get::<_, String>(0),
            )?;
            cache.exec(
                conn,
                "DELETE FROM download_members WHERE owner = ?1 AND kind = ?2 AND ident = ?3",
                params![owner, kind, ident],
            )?;

            let mut removed = 0usize;
            let mut files: Vec<String> = Vec::new();
            for track in tracks {
                let wanted: i64 = cache.query(
                    conn,
                    "SELECT COUNT(*) FROM download_members WHERE owner = ?1 AND track = ?2",
                    params![owner, &track],
                    |row| row.get(0),
                )?;
                if wanted > 0 {
                    continue; // another set still wants it
                }
                let file: Option<String> = cache
                    .query_optional(
                        conn,
                        "SELECT file FROM downloads WHERE owner = ?1 AND track = ?2",
                        params![owner, &track],
                        |row| row.get(0),
                    )?
                    .flatten();
                removed += cache.exec(
                    conn,
                    "DELETE FROM downloads WHERE owner = ?1 AND track = ?2",
                    params![owner, &track],
                )?;
                files.extend(file);
            }
            cache.exec(
                conn,
                "DELETE FROM download_sets WHERE owner = ?1 AND kind = ?2 AND ident = ?3",
                params![owner, kind, ident],
            )?;
            Ok((removed, files))
        })?;

        // Outside the transaction: a file that cannot be unlinked must not roll
        // back the decision the person made. The row is gone, so the leftover
        // is invisible and a later `clear` still takes it.
        for name in files {
            let _ = fs::remove_file(self.cache.offline_dir().join(name));
        }
        Ok(removed)
    }

    /// Removes one track's download (a context menu's "retirer"), files and all.
    /// Returns whether there was one.
    pub fn remove(&self, owner: &str, track: &TrackId) -> Result<bool> {
        let (removed, file) = self.cache.write(|cache, conn| {
            let file: Option<String> = cache
                .query_optional(
                    conn,
                    "SELECT file FROM downloads WHERE owner = ?1 AND track = ?2",
                    params![owner, track.as_str()],
                    |row| row.get(0),
                )?
                .flatten();
            cache.exec(
                conn,
                "DELETE FROM download_members WHERE owner = ?1 AND track = ?2",
                params![owner, track.as_str()],
            )?;
            let removed = cache.exec(
                conn,
                "DELETE FROM downloads WHERE owner = ?1 AND track = ?2",
                params![owner, track.as_str()],
            )?;
            let file = if removed > 0 { file } else { None };
            Ok((removed > 0, file))
        })?;
        if let Some(name) = file {
            let _ = fs::remove_file(self.cache.offline_dir().join(name));
        }
        Ok(removed)
    }

    /// The sets one account chose, newest first, with their progress.
    ///
    /// One statement, however many sets: the two sub-selects count the members
    /// and the published ones, so listing a library downloaded for a trip does
    /// not fan out per set (rule 3).
    pub fn sets(&self, owner: &str) -> Result<Vec<DownloadSet>> {
        let rows = self.cache.read(|conn| {
            self.cache.rows(
                conn,
                "SELECT s.kind, s.ident, s.title, s.added_at, \
                   (SELECT COUNT(*) FROM download_members m \
                     WHERE m.owner = s.owner AND m.kind = s.kind AND m.ident = s.ident), \
                   (SELECT COUNT(*) FROM download_members m \
                     JOIN downloads d ON d.owner = m.owner AND d.track = m.track \
                     WHERE m.owner = s.owner AND m.kind = s.kind AND m.ident = s.ident \
                       AND d.state = 'done') \
                 FROM download_sets s WHERE s.owner = ?1 \
                 ORDER BY s.added_at DESC, s.ident ASC",
                params![owner],
                |row| {
                    Ok(DownloadSet {
                        kind: row.get(0)?,
                        ident: row.get(1)?,
                        title: row.get(2)?,
                        added_at: row.get(3)?,
                        tracks: row.get::<_, i64>(4)?.max(0) as usize,
                        done: row.get::<_, i64>(5)?.max(0) as usize,
                    })
                },
            )
        })?;
        Ok(rows)
    }

    /// The work still to do, oldest first, at most `limit` entries — one page of
    /// the queue, never the whole library (rule 3: nothing fans out unbounded).
    ///
    /// `Active` rows are included on purpose: a restart leaves them there, and
    /// resuming is cheaper than starting over (rule 2).
    pub fn pending(&self, owner: &str, limit: usize) -> Result<Vec<DownloadJob>> {
        let rows = self.cache.read(|conn| {
            self.cache.rows(
                conn,
                "SELECT track, quality, state FROM downloads \
                 WHERE owner = ?1 AND state IN ('pending', 'active') \
                 ORDER BY added_at ASC, track ASC LIMIT ?2",
                params![owner, limit as i64],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, String>(2)?,
                    ))
                },
            )
        })?;
        Ok(rows
            .into_iter()
            .filter_map(|(track, quality, state)| {
                Some(DownloadJob {
                    track: TrackId::new(track),
                    quality: parse_quality(&quality)?,
                    state: DownloadState::parse(&state).unwrap_or(DownloadState::Pending),
                })
            })
            .collect())
    }

    /// Records where a track stands, with the cause when it failed.
    ///
    /// Returns `false` when there is no such row anymore (the set was removed
    /// while the worker was fetching it): losing that race is not an error.
    pub fn mark(
        &self,
        owner: &str,
        track: &TrackId,
        state: DownloadState,
        error: Option<&str>,
    ) -> Result<bool> {
        let changed = self.cache.write(|cache, conn| {
            cache.exec(
                conn,
                "UPDATE downloads SET state = ?3, error = ?4 WHERE owner = ?1 AND track = ?2",
                params![owner, track.as_str(), state.as_str(), error],
            )
        })?;
        Ok(changed > 0)
    }

    /// Reserves the file a download's bytes are written to (a `.part`), and
    /// marks the track active.
    pub fn reserve(&self, owner: &str, track: &TrackId, quality: Quality) -> Result<PathBuf> {
        let digest = track_digest(track, quality);
        let partial = self.cache.offline_dir().join(format!("{digest}.part"));
        fs::write(&partial, b"")?;
        let file = format!("{digest}.{}", quality_name(quality));

        let offline = self.cache.offline_dir();
        let previous = self.cache.write(|cache, conn| {
            let previous: Option<String> = cache
                .query_optional(
                    conn,
                    "SELECT file FROM downloads WHERE owner = ?1 AND track = ?2",
                    params![owner, track.as_str()],
                    |row| row.get(0),
                )?
                .flatten();
            // A copy at ANOTHER quality that is really on the disk (a
            // re-download, `requalify_set`) stays the row's file until the new
            // one is published: the title keeps playing offline meanwhile, and
            // `publish` deletes it once the new file is in place.
            let keep = previous.as_deref().filter(|previous| {
                *previous != file
                    && quality_of_file(previous).is_some()
                    && offline.join(previous).is_file()
            });
            cache.exec(
                conn,
                "INSERT INTO downloads(owner, track, quality, file, bytes, state, error, added_at) \
                 VALUES(?1, ?2, ?3, ?4, NULL, 'active', NULL, ?5) \
                 ON CONFLICT(owner, track) DO UPDATE SET quality = excluded.quality, \
                 file = excluded.file, bytes = NULL, state = 'active', error = NULL",
                params![
                    owner,
                    track.as_str(),
                    quality_name(quality),
                    keep.unwrap_or(&file),
                    now_ms()
                ],
            )?;
            Ok(if keep.is_some() { None } else { previous })
        })?;

        if let Some(previous) = previous
            && previous != file
        {
            // The same track at another quality: the old file would sit in the
            // offline directory, unplayable and unaccounted.
            let _ = fs::remove_file(self.cache.offline_dir().join(previous));
        }
        Ok(partial)
    }

    /// Publishes a reserved download: `.part` renamed into place, length read
    /// back, state done. The file is playable afterwards and only afterwards.
    ///
    /// The quality is the one the row was RESERVED at — the server's path, where
    /// what was asked for is what arrives. A source that knows better calls
    /// [`Downloads::complete_as`].
    pub fn complete(&self, owner: &str, track: &TrackId, bytes: u64) -> Result<PathBuf> {
        let (file, reserved) = self.reservation(owner, track)?;
        let Some(file) = file else {
            return Err(
                IoError::new(ErrorKind::NotFound, format!("aucun fichier pour {track}")).into(),
            );
        };
        let Some(quality) = parse_quality(&reserved) else {
            return Err(IoError::new(
                ErrorKind::NotFound,
                format!("réservation absente pour {track}"),
            )
            .into());
        };
        self.publish(owner, track, bytes, quality, Some(quality), Some(file))
    }

    /// Publishes a reserved download under the quality the source REALLY
    /// delivered, and answers the file's path.
    ///
    /// A peer on the LAN serves the copy it holds: a row reserved at Opus 320 can
    /// come back as FLAC. The row then NAMES the FLAC file — the name is the
    /// digest of `(track, quality)`, so the store answers `Flac` to
    /// [`Downloads::local`] and the screen prints the rung the file really is
    /// (`docs/agents/lan-nodes.md`, *Shared-crate changes*). Everything else is
    /// `complete`: the `.part` is renamed, never trusted before, and the length
    /// is read back from the published file.
    pub fn complete_as(
        &self,
        owner: &str,
        track: &TrackId,
        bytes: u64,
        quality: Quality,
    ) -> Result<PathBuf> {
        let (file, reserved) = self.reservation(owner, track)?;
        self.publish(owner, track, bytes, quality, parse_quality(&reserved), file)
    }

    /// The row's stored file name and quality word — what [`Downloads::reserve`]
    /// wrote — or `NotFound` when the track has no row at all.
    fn reservation(&self, owner: &str, track: &TrackId) -> Result<(Option<String>, String)> {
        let row = self.cache.read(|conn| {
            self.cache.query_optional(
                conn,
                "SELECT file, quality FROM downloads WHERE owner = ?1 AND track = ?2",
                params![owner, track.as_str()],
                |row| Ok((row.get::<_, Option<String>>(0)?, row.get::<_, String>(1)?)),
            )
        })?;
        Ok(row.ok_or_else(|| {
            IoError::new(
                ErrorKind::NotFound,
                format!("aucun téléchargement pour {track}"),
            )
        })?)
    }

    /// Rename the `.part` the reservation wrote into the file of `delivered`,
    /// update the row, and answer the path.
    ///
    /// `reserved` is the quality the `.part` is named for, `stored` the name the
    /// row holds now: when the two disagree, the stored one is a name nothing
    /// reads any more (the reservation's own, absent from disk, or a file a
    /// re-download replaced), and leaving it would be invisible litter.
    fn publish(
        &self,
        owner: &str,
        track: &TrackId,
        bytes: u64,
        delivered: Quality,
        reserved: Option<Quality>,
        stored: Option<String>,
    ) -> Result<PathBuf> {
        let container = self.cache.offline_dir();
        let name = format!(
            "{}.{}",
            track_digest(track, delivered),
            quality_name(delivered)
        );
        let target = container.join(&name);
        if let Some(reserved) = reserved {
            let partial = container.join(format!("{}.part", track_digest(track, reserved)));
            if partial.is_file() && partial != target {
                fs::rename(&partial, &target)?;
            }
        }
        if !target.is_file() {
            return Err(IoError::new(
                ErrorKind::NotFound,
                format!("réservation absente pour {track}"),
            )
            .into());
        }

        let length = fs::metadata(&target)?.len();
        if length != bytes {
            debug!(
                track = track.as_str(),
                counted = bytes,
                on_disk = length,
                "completed download: storing the file's own length"
            );
        }
        if let Some(stored) = stored
            && stored != name
        {
            let _ = fs::remove_file(container.join(stored));
        }

        self.cache.write(|cache, conn| {
            cache.exec(
                conn,
                "UPDATE downloads SET quality = ?3, file = ?4, bytes = ?5, state = 'done', \
                 error = NULL WHERE owner = ?1 AND track = ?2",
                params![
                    owner,
                    track.as_str(),
                    quality_name(delivered),
                    name,
                    length as i64
                ],
            )?;
            Ok(())
        })?;
        Ok(target)
    }

    /// What every set of `owner` still has to do, keyed `kind:ident`: the
    /// queued/active count and the failed titles. One statement whatever the
    /// number of sets (rule 3), and a set with nothing pending and nothing failed
    /// is absent (settled and complete).
    pub fn set_work(&self, owner: &str) -> Result<std::collections::HashMap<String, SetWork>> {
        let rows = self.cache.read(|conn| {
            self.cache.rows(
                conn,
                "SELECT m.kind, m.ident, d.track, d.state FROM download_members m \
                 JOIN downloads d ON d.owner = m.owner AND d.track = m.track \
                 WHERE m.owner = ?1 AND d.state IN ('pending', 'active', 'failed') \
                 ORDER BY d.added_at ASC, d.track ASC",
                params![owner],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, String>(2)?,
                        row.get::<_, String>(3)?,
                    ))
                },
            )
        })?;
        let mut work: std::collections::HashMap<String, SetWork> = std::collections::HashMap::new();
        for (kind, ident, track, state) in rows {
            let entry = work.entry(format!("{kind}:{ident}")).or_default();
            if state == "failed" {
                entry.failed.push(TrackId::new(track));
            } else {
                entry.pending += 1;
            }
        }
        Ok(work)
    }

    /// Put ONE failed title back in the queue, its cause cleared. A title that
    /// is published, queued or being written is left alone: « Réessayer » must
    /// never re-download what is already on the device. Answers whether a row
    /// moved.
    pub fn retry_failed(&self, owner: &str, track: &TrackId) -> Result<bool> {
        let changed = self.cache.write(|cache, conn| {
            cache.exec(
                conn,
                "UPDATE downloads SET state = 'pending', error = NULL \
                 WHERE owner = ?1 AND track = ?2 AND state = 'failed'",
                params![owner, track.as_str()],
            )
        })?;
        Ok(changed > 0)
    }

    /// Put the failed titles of ONE set back in the queue (its « Réessayer »),
    /// and only those: the published ones keep their files. One statement.
    /// Answers how many rows moved.
    pub fn retry_failed_in_set(&self, owner: &str, kind: &str, ident: &str) -> Result<usize> {
        self.cache.write(|cache, conn| {
            cache.exec(
                conn,
                "UPDATE downloads SET state = 'pending', error = NULL \
                 WHERE owner = ?1 AND state = 'failed' AND track IN \
                   (SELECT track FROM download_members \
                     WHERE owner = ?1 AND kind = ?2 AND ident = ?3)",
                params![owner, kind, ident],
            )
        })
    }

    /// Whether the store holds a row for this title, in any state (queued,
    /// written, published or failed): what « Retirer » checks so its toast tells
    /// the truth.
    pub fn has_row(&self, owner: &str, track: &TrackId) -> Result<bool> {
        let found: Option<i64> = self.cache.read(|conn| {
            self.cache.query_optional(
                conn,
                "SELECT 1 FROM downloads WHERE owner = ?1 AND track = ?2",
                params![owner, track.as_str()],
                |row| row.get(0),
            )
        })?;
        Ok(found.is_some())
    }

    /// Move a queued title BEHIND the others: its `added_at` becomes `at` (ms).
    ///
    /// `pending` reads the queue oldest first, so a title the server cannot
    /// serve yet (`503 + Retry-After`) stops being the head of the line and
    /// the worker takes the next one instead of asking for the same title
    /// again and again (head-of-line blocking). Only a queued row moves; the
    /// column already exists, so no migration (rule 7).
    pub fn requeue_last(&self, owner: &str, track: &TrackId, at: i64) -> Result<bool> {
        let changed = self.cache.write(|cache, conn| {
            cache.exec(
                conn,
                "UPDATE downloads SET state = 'pending', error = NULL, added_at = ?3 \
                 WHERE owner = ?1 AND track = ?2 AND state IN ('pending', 'active')",
                params![owner, track.as_str(), at],
            )
        })?;
        Ok(changed > 0)
    }

    /// The published file of a track, at the quality it was downloaded at, or
    /// `None`.
    ///
    /// A row whose file disappeared is downgraded to `failed` with that cause
    /// instead of being handed to the decoder (`lib/offline.js` reconciles the
    /// same way at startup).
    pub fn local(&self, owner: &str, track: &TrackId) -> Result<Option<(PathBuf, Quality)>> {
        let row = self.cache.read(|conn| {
            self.cache.query_optional(
                conn,
                &format!(
                    "SELECT file, quality, state FROM downloads d \
                     WHERE owner = ?1 AND track = ?2 AND {PLAYABLE}"
                ),
                params![owner, track.as_str()],
                |row| {
                    Ok((
                        row.get::<_, Option<String>>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, String>(2)?,
                    ))
                },
            )
        })?;
        let Some((file, quality, state)) = row else {
            return Ok(None);
        };
        let Some(file) = file else {
            return Ok(None);
        };
        // A re-download in progress: the row asks for the new quality, the file
        // is still the older copy, and that copy is what plays (its own rung).
        let Some(quality) = quality_of_file(&file).or_else(|| parse_quality(&quality)) else {
            return Ok(None);
        };
        let path = self.cache.offline_dir().join(&file);
        if !path.is_file() && state != DownloadState::Done.as_str() {
            return Ok(None);
        }
        if !path.is_file() {
            self.mark(
                owner,
                track,
                DownloadState::Failed,
                Some("le fichier téléchargé a disparu du disque"),
            )?;
            return Ok(None);
        }
        Ok(Some((path, quality)))
    }

    /// Whether a track is downloaded and playable.
    pub fn is_downloaded(&self, owner: &str, track: &TrackId) -> bool {
        self.local(owner, track)
            .map(|found| found.is_some())
            .unwrap_or(false)
    }

    /// The whole workload of one account, for the badge and the settings screen.
    pub fn progress(&self, owner: &str) -> Result<DownloadProgress> {
        let rows = self.cache.read(|conn| {
            self.cache.rows(
                conn,
                "SELECT state, COUNT(*), COALESCE(SUM(bytes), 0) FROM downloads \
                 WHERE owner = ?1 GROUP BY state",
                params![owner],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, i64>(1)?,
                        row.get::<_, i64>(2)?,
                    ))
                },
            )
        })?;
        let mut progress = DownloadProgress::default();
        for (state, count, bytes) in rows {
            let count = count.max(0) as usize;
            match DownloadState::parse(&state).unwrap_or(DownloadState::Pending) {
                DownloadState::Pending => progress.pending = count,
                DownloadState::Active => progress.active = count,
                DownloadState::Done => {
                    progress.done = count;
                    progress.bytes += bytes;
                }
                DownloadState::Failed => progress.failed = count,
            }
        }
        Ok(progress)
    }

    /// Every track PUBLISHED on the device (`state = 'done'`), as ids.
    ///
    /// One `SELECT` on the `(owner, state)` index, for the snapshot a screen
    /// reads: a list needs to say « téléchargé » on a row without a second
    /// source of truth and without a query of its own (the GPUI thread never
    /// touches SQLite). The ids are the stream's (`deezer_id`, or the row uuid),
    /// which is what `/api/stream` and the engine's offline seam take.
    pub fn published(&self, owner: &str) -> Result<Vec<String>> {
        self.cache.read(|conn| {
            self.cache.rows(
                conn,
                &format!("SELECT track FROM downloads d WHERE owner = ?1 AND {PLAYABLE}"),
                params![owner],
                |row| row.get::<_, String>(0),
            )
        })
    }

    /// The cause of every failed download, ready to be printed (rule 2: what
    /// failed and why, never just a count).
    pub fn failures(&self, owner: &str) -> Result<Vec<(TrackId, String)>> {
        let rows = self.cache.read(|conn| {
            self.cache.rows(
                conn,
                "SELECT track, COALESCE(error, 'cause inconnue') FROM downloads \
                 WHERE owner = ?1 AND state = 'failed' ORDER BY added_at ASC",
                params![owner],
                |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)),
            )
        })?;
        Ok(rows
            .into_iter()
            .map(|(track, error)| (TrackId::new(track), error))
            .collect())
    }
}

#[cfg(test)]
mod tests {
    use std::fs;

    use crate::{DownloadState, DownloadTrack, Quality, Result, TrackId, testing::TempDir};

    fn one(track: &str) -> DownloadTrack {
        DownloadTrack {
            track: TrackId::new(track),
            quality: Quality::Opus320,
        }
    }

    #[test]
    fn a_chosen_set_queues_its_tracks_oldest_first() -> Result<()> {
        let dir = TempDir::new("dl-add");
        let cache = dir.open();
        let downloads = cache.downloads();

        let linked = downloads.add_set(
            "42",
            "playlist",
            "p1",
            "Soirée",
            &[one("a"), one("b"), one("c")],
        )?;
        assert_eq!(linked, 3);

        let jobs = downloads.pending("42", 2)?;
        assert_eq!(jobs.len(), 2, "the limit is a page, not the queue");
        assert_eq!(jobs[0].track.as_str(), "a");
        assert_eq!(jobs[0].quality, Quality::Opus320);
        assert_eq!(jobs[0].state, DownloadState::Pending);

        let sets = downloads.sets("42")?;
        assert_eq!(sets.len(), 1);
        assert_eq!(sets[0].title, "Soirée");
        assert_eq!(sets[0].tracks, 3);
        assert_eq!(sets[0].done, 0);
        Ok(())
    }

    /// **What is ON the device, as ids**: the snapshot a list reads. A pending
    /// row is not published, a complete one is, a failed one is not — and the
    /// ids are the STREAM's, which is what a row's `t` and the engine's offline
    /// seam both look up.
    #[test]
    fn published_lists_exactly_the_complete_tracks() -> Result<()> {
        let dir = TempDir::new("dl-published");
        let cache = dir.open();
        let downloads = cache.downloads();
        downloads.add_set(
            "42",
            "album",
            "a1",
            "Un album",
            &[one("a"), one("b"), one("c")],
        )?;
        assert_eq!(downloads.published("42")?, Vec::<String>::new());

        for track in ["a", "b"] {
            let id = TrackId::new(track);
            let partial = downloads.reserve("42", &id, Quality::Opus320)?;
            fs::write(&partial, vec![1u8; 64])?;
            downloads.complete("42", &id, 64)?;
        }
        downloads.mark(
            "42",
            &TrackId::new("c"),
            DownloadState::Failed,
            Some("HTTP 404"),
        )?;
        let mut published = downloads.published("42")?;
        published.sort();
        assert_eq!(published, vec!["a".to_owned(), "b".to_owned()]);
        assert!(
            downloads.published("another-owner")?.is_empty(),
            "the set is per account, like every other row"
        );
        Ok(())
    }

    /// **« Retélécharger en… » never leaves a title unplayable.** A set at
    /// Opus 128 is asked again at Opus 320: the title goes back to the queue at
    /// 320, and until the new file lands the 128 copy is still what `local`
    /// answers (at ITS rung), still listed as published, and still on the disk
    /// after the 320 reservation. Publishing the 320 file deletes the 128 one.
    /// A second requalify to the same rung queues nothing.
    #[test]
    fn a_redownload_keeps_the_older_copy_playable_until_the_new_one_lands() -> Result<()> {
        let dir = TempDir::new("dl-requalify");
        let cache = dir.open();
        let downloads = cache.downloads();
        let id = TrackId::new("a");
        downloads.add_set(
            "42",
            "playlist",
            "p1",
            "Soirée",
            &[DownloadTrack {
                track: id.clone(),
                quality: Quality::Opus128,
            }],
        )?;
        let partial = downloads.reserve("42", &id, Quality::Opus128)?;
        fs::write(&partial, vec![1u8; 100])?;
        let old = downloads.complete("42", &id, 100)?;

        assert_eq!(
            downloads.requalify_set("42", "playlist", "p1", Quality::Opus320)?,
            1
        );
        let jobs = downloads.pending("42", 10)?;
        assert_eq!(jobs.len(), 1);
        assert_eq!(jobs[0].quality, Quality::Opus320, "queued at the new rung");
        assert_eq!(
            downloads.local("42", &id)?,
            Some((old.clone(), Quality::Opus128))
        );
        assert_eq!(downloads.published("42")?, vec!["a".to_owned()]);
        assert_eq!(
            downloads.sets("42")?[0].done,
            0,
            "the set counts the re-download"
        );

        let partial = downloads.reserve("42", &id, Quality::Opus320)?;
        assert!(old.is_file(), "the reservation keeps the older copy");
        assert_eq!(
            downloads.local("42", &id)?,
            Some((old.clone(), Quality::Opus128))
        );

        fs::write(&partial, vec![2u8; 300])?;
        let new = downloads.complete("42", &id, 300)?;
        assert_ne!(new, old);
        assert!(
            !old.exists(),
            "the older copy goes once the new one is in place"
        );
        assert_eq!(downloads.local("42", &id)?, Some((new, Quality::Opus320)));
        assert_eq!(downloads.sets("42")?[0].done, 1);
        assert_eq!(
            downloads.requalify_set("42", "playlist", "p1", Quality::Opus320)?,
            0
        );
        Ok(())
    }

    /// A re-download that FAILS keeps the older copy: still local, still
    /// published, with the failure's cause on the row.
    #[test]
    fn a_failed_redownload_keeps_the_older_copy() -> Result<()> {
        let dir = TempDir::new("dl-requalify-failed");
        let cache = dir.open();
        let downloads = cache.downloads();
        let id = TrackId::new("b");
        downloads.add_set("42", "album", "a1", "Album", &[one("b")])?;
        let partial = downloads.reserve("42", &id, Quality::Opus320)?;
        fs::write(&partial, vec![1u8; 10])?;
        let old = downloads.complete("42", &id, 10)?;

        downloads.requalify_set("42", "album", "a1", Quality::Flac)?;
        let _ = downloads.reserve("42", &id, Quality::Flac)?;
        downloads.mark("42", &id, DownloadState::Failed, Some("HTTP 503"))?;
        assert_eq!(downloads.local("42", &id)?, Some((old, Quality::Opus320)));
        assert_eq!(downloads.published("42")?, vec!["b".to_owned()]);
        Ok(())
    }

    #[test]
    fn a_completed_download_is_local_at_its_quality() -> Result<()> {
        let dir = TempDir::new("dl-complete");
        let cache = dir.open();
        let track = TrackId::new("3135556");

        let partial = cache.downloads().reserve("42", &track, Quality::Opus320)?;
        assert_eq!(partial.extension().and_then(|e| e.to_str()), Some("part"));
        assert_eq!(cache.downloads().local("42", &track)?, None);

        fs::write(&partial, vec![9u8; 1234])?;
        let published = cache.downloads().complete("42", &track, 1234)?;
        assert!(published.is_file());
        assert!(!partial.exists());

        assert_eq!(
            cache.downloads().local("42", &track)?,
            Some((published, Quality::Opus320))
        );
        assert!(cache.downloads().is_downloaded("42", &track));
        assert_eq!(cache.downloads().progress("42")?.done, 1);
        assert_eq!(cache.downloads().progress("42")?.bytes, 1234);
        Ok(())
    }

    /// **LN5**: a row reserved at Opus 320 whose source delivered FLAC is
    /// published — and NAMED — as FLAC. The name is the FLAC digest, no `.part`
    /// survives, and [`Downloads::local`] answers the rung the file really is:
    /// what the downloads screen prints, and what the engine's play cache and the
    /// LAN index will key on (`docs/agents/lan-nodes.md`, *Shared-crate
    /// changes*).
    ///
    /// Measured: one published file of 4 096 bytes named `<digest(FLAC)>.FLAC`,
    /// zero `.part`, `local` = `(that file, Flac)`.
    #[test]
    fn a_download_delivered_in_flac_is_published_as_flac() -> Result<()> {
        let dir = TempDir::new("dl-delivered");
        let cache = dir.open();
        let track = TrackId::new("3135556");

        let partial = cache.downloads().reserve("42", &track, Quality::Opus320)?;
        fs::write(&partial, vec![7u8; 4096])?;
        let published = cache
            .downloads()
            .complete_as("42", &track, 4096, Quality::Flac)?;

        let name = published
            .file_name()
            .map(|name| name.to_string_lossy().to_string())
            .expect("a file name");
        assert_eq!(
            name,
            format!("{}.FLAC", crate::track_digest(&track, Quality::Flac)),
            "the file is named for the quality it really is"
        );
        assert!(!partial.exists(), "the .part was renamed, not copied");
        assert_eq!(
            cache.downloads().local("42", &track)?,
            Some((published, Quality::Flac))
        );
        assert_eq!(cache.downloads().progress("42")?.bytes, 4096);
        let files: Vec<String> = fs::read_dir(cache.offline_dir())?
            .filter_map(|entry| entry.ok())
            .map(|entry| entry.file_name().to_string_lossy().to_string())
            .collect();
        assert_eq!(
            files,
            vec![name],
            "one published file: no .part and no stray name of the same bytes"
        );
        Ok(())
    }

    /// A track in two playlists is downloaded once; removing one playlist
    /// leaves it — and its file — for the other.
    #[test]
    fn removing_a_set_keeps_what_another_set_still_wants() -> Result<()> {
        let dir = TempDir::new("dl-shared");
        let cache = dir.open();
        let downloads = cache.downloads();
        let shared = TrackId::new("shared");

        downloads.add_set(
            "42",
            "playlist",
            "p1",
            "Un",
            std::slice::from_ref(&one("shared")),
        )?;
        downloads.add_set(
            "42",
            "playlist",
            "p2",
            "Deux",
            std::slice::from_ref(&one("shared")),
        )?;
        let partial = downloads.reserve("42", &shared, Quality::Opus320)?;
        fs::write(&partial, vec![1u8; 512])?;
        let file = downloads.complete("42", &shared, 512)?;

        assert_eq!(
            downloads.remove_set("42", "playlist", "p1")?,
            0,
            "still wanted by p2"
        );
        assert!(file.is_file());
        assert!(downloads.local("42", &shared)?.is_some());
        assert_eq!(downloads.sets("42")?.len(), 1);

        assert_eq!(downloads.remove_set("42", "playlist", "p2")?, 1);
        assert!(!file.exists(), "the last set's removal took the file");
        assert_eq!(downloads.local("42", &shared)?, None);
        assert!(downloads.sets("42")?.is_empty());
        Ok(())
    }

    #[test]
    fn a_failure_keeps_its_cause() -> Result<()> {
        let dir = TempDir::new("dl-failure");
        let cache = dir.open();
        let downloads = cache.downloads();
        let track = TrackId::new("x");

        downloads.add_set("42", "album", "a1", "Album", &[one("x")])?;
        assert!(downloads.mark(
            "42",
            &track,
            DownloadState::Failed,
            Some("le serveur n'a pas répondu (503, réessai dans 30 s)"),
        )?);

        let failures = downloads.failures("42")?;
        assert_eq!(failures.len(), 1);
        assert!(failures[0].1.contains("503"));
        assert_eq!(downloads.progress("42")?.failed, 1);
        Ok(())
    }

    #[test]
    fn a_missing_file_is_reported_not_handed_to_the_decoder() -> Result<()> {
        let dir = TempDir::new("dl-heal");
        let cache = dir.open();
        let downloads = cache.downloads();
        let track = TrackId::new("gone");

        let partial = downloads.reserve("42", &track, Quality::Opus64)?;
        fs::write(&partial, vec![1u8; 64])?;
        let file = downloads.complete("42", &track, 64)?;
        fs::remove_file(&file)?;

        assert_eq!(downloads.local("42", &track)?, None);
        assert_eq!(downloads.progress("42")?.failed, 1);
        assert!(downloads.failures("42")?[0].1.contains("disparu"));
        Ok(())
    }

    #[test]
    fn an_interrupted_job_is_still_pending_after_a_restart() -> Result<()> {
        let dir = TempDir::new("dl-resume");
        {
            let cache = dir.open();
            cache
                .downloads()
                .add_set("42", "show", "s1", "Podcast", &[one("e1"), one("e2")])?;
            cache
                .downloads()
                .mark("42", &TrackId::new("e1"), DownloadState::Active, None)?;
        }

        let cache = dir.open();
        let jobs = cache.downloads().pending("42", 10)?;
        assert_eq!(
            jobs.len(),
            2,
            "the active row resumes instead of restarting"
        );
        assert!(
            jobs.iter().any(|job| job.state == DownloadState::Active),
            "the interrupted state is visible"
        );
        Ok(())
    }

    #[test]
    fn accounts_never_see_each_others_downloads() -> Result<()> {
        let dir = TempDir::new("dl-owners");
        let cache = dir.open();

        cache
            .downloads()
            .add_set("42", "album", "a1", "Mien", &[one("t1")])?;
        cache
            .downloads()
            .add_set("7", "album", "a2", "Autre", &[one("t2")])?;

        assert_eq!(cache.downloads().pending("42", 10)?.len(), 1);
        assert_eq!(cache.downloads().pending("7", 10)?.len(), 1);
        assert_eq!(cache.downloads().sets("42")?[0].title, "Mien");
        Ok(())
    }

    /// **« Réessayer » re-downloads nothing that is on the device.** A set with
    /// one published title and one failure: the set's retry moves the failure
    /// back to the queue and leaves the published row — and its file — alone.
    /// Before this method the phone's retry marked EVERY member pending, so the
    /// worker fetched the published title a second time.
    ///
    /// Measured: 1 row moved (`b`), `a` still `done` with its 64-byte file,
    /// `retry_failed(a)` answers `false`, 1 statement for the set.
    #[test]
    fn retrying_a_set_moves_only_its_failures() -> Result<()> {
        let dir = TempDir::new("dl-retry-failed");
        let cache = dir.open();
        let downloads = cache.downloads();
        downloads.add_set("42", "album", "a1", "Album", &[one("a"), one("b")])?;
        let a = TrackId::new("a");
        let partial = downloads.reserve("42", &a, Quality::Opus320)?;
        fs::write(&partial, vec![1u8; 64])?;
        let file = downloads.complete("42", &a, 64)?;
        downloads.mark(
            "42",
            &TrackId::new("b"),
            DownloadState::Failed,
            Some("HTTP 404"),
        )?;

        let work = downloads.set_work("42")?;
        assert_eq!(work["album:a1"].pending, 0, "nothing left to fetch");
        assert_eq!(work["album:a1"].failed, vec![TrackId::new("b")]);

        let before = cache.statements();
        assert_eq!(downloads.retry_failed_in_set("42", "album", "a1")?, 1);
        assert_eq!(cache.statements() - before, 1, "one statement for the set");
        assert!(
            !downloads.retry_failed("42", &a)?,
            "a published title is not a failure"
        );
        let jobs = downloads.pending("42", 10)?;
        assert_eq!(jobs.len(), 1, "only the failure is queued again: {jobs:?}");
        assert_eq!(jobs[0].track.as_str(), "b");
        assert!(file.is_file(), "the published file was not touched");
        assert!(downloads.local("42", &a)?.is_some());
        let work = downloads.set_work("42")?;
        assert_eq!(work["album:a1"].pending, 1);
        assert!(work["album:a1"].failed.is_empty());
        Ok(())
    }

    /// A title the server cannot serve yet goes BEHIND the others: the queue's
    /// head is the next title, not the same one again.
    #[test]
    fn a_requeued_title_goes_behind_the_others() -> Result<()> {
        let dir = TempDir::new("dl-requeue");
        let cache = dir.open();
        let downloads = cache.downloads();
        downloads.add_set(
            "42",
            "album",
            "a1",
            "Album",
            &[one("a"), one("b"), one("c")],
        )?;
        assert_eq!(downloads.pending("42", 1)?[0].track.as_str(), "a");
        assert!(downloads.requeue_last("42", &TrackId::new("a"), crate::now_ms() + 1_000)?);
        let order: Vec<String> = downloads
            .pending("42", 10)?
            .into_iter()
            .map(|job| job.track.as_str().to_owned())
            .collect();
        assert_eq!(order, vec!["b", "c", "a"]);
        assert!(downloads.has_row("42", &TrackId::new("a"))?);
        assert!(!downloads.has_row("42", &TrackId::new("zz"))?);
        // A published row is never requeued.
        let b = TrackId::new("b");
        let partial = downloads.reserve("42", &b, Quality::Opus320)?;
        fs::write(&partial, vec![1u8; 8])?;
        downloads.complete("42", &b, 8)?;
        assert!(!downloads.requeue_last("42", &b, crate::now_ms())?);
        Ok(())
    }

    /// Criterion: "each failure's cause" and "resume after restart" are stored,
    /// not recomputed — one mark is one statement.
    #[test]
    fn marking_progress_is_one_statement() -> Result<()> {
        let dir = TempDir::new("dl-statements");
        let cache = dir.open();
        cache
            .downloads()
            .add_set("42", "album", "a1", "Album", &[one("t1")])?;

        let before = cache.statements();
        cache
            .downloads()
            .mark("42", &TrackId::new("t1"), DownloadState::Active, None)?;
        assert_eq!(cache.statements() - before, 1);
        Ok(())
    }
}
