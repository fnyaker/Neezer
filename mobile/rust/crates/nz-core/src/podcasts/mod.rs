//! Podcasts: the subscriptions, a show and its episodes, this person's positions
//! and markers, the chapters of an episode, its transcript, and the server's
//! transcription controls. Owned by **MB13**
//! (docs/agents/mobile.md, "Module and file ownership"): the lot fills this
//! directory and edits no other file of the crate.
//!
//! The behaviour is the SPA's podcast screens, PORTED — not re-invented. What
//! that means, file by file and section by section:
//!
//! | This module | The SPA |
//! |---|---|
//! | [`Core::podcasts`] | `routes/Podcasts.svelte#load` → `api.podcasts()` |
//! | [`Core::search_podcasts`] | `Podcasts.svelte#runSearch` (300 ms after the last key, 1 request) |
//! | [`Core::subscribe_podcast`] | `Podcasts.svelte#onSubmit` + `lib/actions.js#subscribeToPodcast` |
//! | [`Core::unsubscribe_podcast`] | `Show.svelte#unsubscribe` |
//! | [`Core::show`] / [`Core::show_more`] | `Show.svelte#load` / `#loadMoreEpisodes` (cursor, 50 a page) |
//! | [`Core::show_status`] | `Show.svelte#pollArchive` (merged into the held pages, never replacing them) |
//! | [`Core::auto_archive`] | `Show.svelte#toggleAuto` |
//! | [`Core::set_show_transcribe`] | `Show.svelte#toggleShowTranscribe`/`#setShowLanguage` |
//! | [`Core::set_episode_transcription`] | `Show.svelte#startOne`/`#startBatch`/`#stopTranscript`, `TranscriptPanel`'s start/stop/delete |
//! | [`Core::position`] | `lib/podcastProgress.js#getEpisodeProgress`, merged with `/api/podcast/progress` |
//! | [`Core::show_markers`], [`Core::set_marker`], [`Core::remove_marker`] | `lib/markers.js` |
//! | [`Core::chapters`] | `lib/chapters.js#loadChapters` |
//! | [`Core::transcript`] | `TranscriptPanel.svelte#loadPage`/`#poll`/`#runSearch` |
//! | [`Core::show_transcript_search`] | `Show.svelte#runShowSearch` |
//! | [`Core::transcribe_settings`], [`Core::transcribe_status`] | `lib/transcript.js#loadTranscribeSettings`/`#loadTranscribeStatus` |
//!
//! # The request budget (rule 3)
//!
//! A show's cold open costs **2** requests — `/api/podcast/<id>` and
//! `/api/podcast/<id>/markers` — which is the SPA's own count (`Show.svelte`
//! fires both in `load`), and a warm open **0 blocking** ones: the device's copy
//! paints first (that is the SPA's `apicache` role) and the two reads replace it.
//! The next page of episodes is ONE request per 50 rows, and the panel reads a
//! transcript page only when it does not already hold it — a ready transcript
//! costs **0** while listening, which is the SPA's measured `0/1/0`.
//!
//! # The episode list is windowed AND paged (rule 4)
//!
//! 2 000 episodes never cross to Kotlin: the device keeps the loaded pages
//! (`EPISODE_PAGE` = 50 rows each, the server's own default) and the screen holds
//! a `ListHandle` over them, so it paints 64 rows at a time and asks for the next
//! cursor when the viewport reaches the end. A show of 2 000 episodes is 40
//! requests over its whole life, never 2 000 rows in one answer.
//!
//! # The position is the PLAYER's (MB3b), not a second store
//!
//! `podcastProgress.js` keeps one map: written by the player while it plays,
//! merged with the server's copy at the session's start. The phone keeps the
//! same split — the player writes its mirror (`player::listen`) and this module
//! only READS it, adding what `/api/podcast/progress` says — so an episode
//! resumes exactly where it stopped with the link down, and no write happens
//! twice. The mirror is ONE MAP PER ACCOUNT ([`progress_key`]), as the web's
//! `scopedKey`: [`Core::episode_mirror`] is its only door.

mod chapters;
mod markers;
mod pages;
mod store;
#[cfg(test)]
mod testing;
#[cfg(test)]
mod tests;
mod text;
mod transcript_cache;
mod views;
mod wire;

use std::collections::BTreeMap;

use nz_api::features::Feature;
use serde::{Deserialize, Serialize};

use crate::core::{Core, CoreError};
use crate::lists::Row;
use crate::player::EpisodeProgress;

pub use text::{
    PageInfo, TextPart, batch_options, chapter_count_label, chapter_label, fold_text,
    highlight_parts, language_label, page_info, reason_text,
};
pub use views::{
    ChapterCard, Chapters, EpisodeCard, Marker, Position, Segment, ShowCard, ShowPage, ShowSearch,
    ShowStart, TranscriptHit, TranscriptInfo, TranscriptPage, TranscriptSearch,
};

/// The tag every request of this area is counted under (`NzCore::stats`).
pub const TAG_PODCASTS: &str = "podcasts";

/// The position mirror of versions that kept ONE map for every account of the
/// phone: read once, by [`Core::adopt_positions`].
const KEY_PROGRESS_SHARED: &str = "podcast.progress";

/// The key of `owner`'s own position mirror.
pub fn progress_key(owner: &str) -> String {
    format!("{KEY_PROGRESS_SHARED}/{owner}")
}

/// How many episodes one page holds (`api.js#podcast`'s `limit = 50`).
pub const EPISODE_PAGE: u32 = 50;

/// The server's own ceiling for one page (`PODCAST_EPISODES_MAX`).
pub const EPISODE_PAGE_MAX: u32 = 200;

/// One transcript page: the SPA's `TranscriptPanel` `PAGE`.
pub const TRANSCRIPT_PAGE: u32 = 200;

/// One page of a transcript SEARCH (`SEARCH_PAGE`).
pub const TRANSCRIPT_SEARCH_PAGE: u32 = 100;

/// The `limit=1` read that only asks for the STATUS of a transcript
/// (`TranscriptPanel#fetchMeta`, `#poll`).
pub const TRANSCRIPT_META: u32 = 1;

/// How many characters a show search needs before it is sent (`onSearchInput`).
pub const SHOW_SEARCH_MIN: usize = 2;

/// How many hits a show search asks for (`runShowSearch`'s `50`).
pub const SHOW_SEARCH_LIMIT: u32 = 50;

/// The SPA's debounce for a search field, in milliseconds: one request after the
/// last keystroke, never one per key (`onSearchInput`'s `300`).
pub const SEARCH_DEBOUNCE_MS: u64 = 300;

/// How often the panel polls a transcription in progress (`POLL_MS`).
pub const TRANSCRIPT_POLL_MS: u64 = 10_000;

impl Core {
    // -- the subscriptions ----------------------------------------------------

    /// The shows this device kept, for the first frame — disk only, no request.
    pub fn cached_podcasts(&self) -> Option<Vec<ShowCard>> {
        let body = store::read(self, store::SHOWS, "")?;
        let stored: StoredShows = nz_model::decode::from_str(&body).ok()?;
        Some(stored.shows)
    }

    /// `GET /api/podcasts` — every show this server holds, the unsubscribed ones
    /// included (`webui`'s `podcasts`: the audio is on the server and must stay
    /// reachable).
    pub async fn podcasts(&self) -> Result<Vec<ShowCard>, CoreError> {
        let api = self.podcasts_api()?;
        // A show subscribed to while the list flew is not in the answer: asked
        // once more, then the device's copy (which has it) speaks.
        let mut shows = Vec::new();
        for _ in 0..2 {
            let mark = self.edits().mark(store::SHOWS, "");
            let before = wire::totals(&api);
            let answer = wire::fetch_shows(&api).await;
            self.note_podcasts_traffic(&api, before);
            shows = answer?.podcasts.iter().map(ShowCard::from).collect();
            if self.edits().settled(&mark) {
                write_shows(self, &shows);
                return Ok(shows);
            }
        }
        Ok(self.cached_podcasts().unwrap_or(shows))
    }

    /// `GET /api/search/podcasts?q=` — the provider's catalogue, one request.
    pub async fn search_podcasts(&self, query: &str) -> Result<Vec<ShowCard>, CoreError> {
        let query = query.trim();
        if query.is_empty() {
            return Ok(Vec::new());
        }
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::search_podcasts(&api, query).await;
        self.note_podcasts_traffic(&api, before);
        Ok(answer?.podcasts.iter().map(ShowCard::from_card).collect())
    }

    /// `POST /api/podcasts {url}` — subscribe by a Deezer show URL (a catalogue
    /// card builds it with [`ShowCard::subscribe_url`]). The answer IS the show's
    /// page, so the screen it opens needs no request of its own.
    ///
    /// Optimistic in the only sense that has a state to roll back: the show is
    /// added to the device's list BEFORE the request would land, and a refusal
    /// leaves the list exactly as it was.
    pub async fn subscribe_podcast(&self, url: &str) -> Result<ShowCard, CoreError> {
        let url = url.trim();
        // The SPA sends the link AS TYPED once it passes its own test
        // (`Podcasts.svelte#onSubmit`, `/deezer\.com\/.*(show|episode)\//`):
        // `deezer.com/show/1` without a scheme is the server's to parse
        // (`parse_deezer_ref`), and the old core refused it locally.
        if !is_deezer_show_link(url) {
            return Err(CoreError::Invalid {
                detail: "Ce n'est pas un lien de podcast Deezer".to_owned(),
            });
        }
        let api = self.podcasts_api()?;
        let _edit = self.edits().begin(store::SHOWS, "");
        let before = wire::totals(&api);
        let answer = wire::subscribe(&api, url).await;
        self.note_podcasts_traffic(&api, before);
        let page = build_page(self, &answer?);
        let card = page.show.clone();
        store_page(self, &page);
        let mut shows = self.cached_podcasts().unwrap_or_default();
        shows.retain(|show| show.id != card.id);
        shows.push(card.clone());
        shows.sort_by_key(|show| show.title.to_lowercase());
        write_shows(self, &shows);
        Ok(card)
    }

    /// `DELETE /api/podcast/<id>` — unsubscribe. The archive STAYS: a show with
    /// audio on disk is kept and simply stops syncing (`webui`'s
    /// `unsubscribe_podcast`), which is why the list is re-read afterwards
    /// instead of assuming the row is gone.
    pub async fn unsubscribe_podcast(&self, id: &str) -> Result<(), CoreError> {
        let api = self.podcasts_api()?;
        let _edit = self.edits().begin(store::SHOWS, "");
        let before = wire::totals(&api);
        let answer = wire::unsubscribe(&api, id).await;
        self.note_podcasts_traffic(&api, before);
        answer?;
        pages::forget(self, id);
        // No re-read HERE: the SPA's `DELETE` is followed by the list's own read
        // when it mounts (`push("/library/podcasts")` → `Podcasts.svelte#load`),
        // and the phone's list does the same when it shows again
        // (`PodcastsModel.refreshStale`, the shelf moved). The core read it too,
        // so the list was asked twice for one tap (contract
        // `podcasts/unsubscribe`). The server still decides whether the row
        // survives (an archived show stays listed with `subscribed: false`).
        Ok(())
    }

    // -- one show -------------------------------------------------------------

    /// The show this device kept: its header, the episodes loaded so far and the
    /// cursor of the next page — disk only, no request. This is what a warm open
    /// paints, including the pages read on an earlier visit.
    pub fn cached_show(&self, id: &str) -> Option<ShowPage> {
        let page = pages::read(self, id)?;
        Some(self.with_positions(ShowPage::clone(&page)))
    }

    /// `GET /api/podcast/<id>?limit=50` — the show's first page, plus its markers
    /// in the same visit (two requests, the SPA's own count).
    ///
    /// The markers are a nicety: a refusal there never fails the page
    /// (`markers.js#loadShowMarkers` catches and says nothing).
    ///
    /// The SPA's order (`Show.svelte#load`): the markers are asked only ONCE
    /// THE PAGE ANSWERED, and by the ROW's id the answer carries (`r.id || pid`)
    /// — the page also opens by Deezer's id, which the markers route does not
    /// take. A refused page is ONE request, not two (contract
    /// `podcasts/open-show-failed`; the old core sent the markers anyway).
    pub async fn show(&self, id: &str) -> Result<ShowPage, CoreError> {
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let mark = self.edits().mark(store::SHOW, id);
        let answer = wire::fetch_show(&api, id, EPISODE_PAGE, None).await;
        let answer = match answer {
            Ok(answer) => answer,
            Err(cause) => {
                self.note_podcasts_traffic(&api, before);
                return Err(cause);
            }
        };
        let row = answer.show.id.to_string();
        let row = if row.is_empty() { id.to_owned() } else { row };
        let markers = wire::show_markers(&api, &row).await;
        self.note_podcasts_traffic(&api, before);

        let page = build_page(self, &answer);
        if let Ok(show_markers) = markers {
            let mut grouped: BTreeMap<String, Vec<Marker>> = BTreeMap::new();
            for (episode, list) in show_markers.markers {
                grouped.insert(episode, list.iter().map(Marker::from).collect());
            }
            markers::merge_show(self, grouped);
        }
        let mut page = self.with_positions(page);
        if let Some(header) = self.changed_header(&mark, id) {
            page.show = header;
        }
        store_page(self, &page);
        Ok(page)
    }

    /// The show's header as the person's switch left it, when they moved one
    /// while the read of `mark` flew: the answer's is older than the switch.
    fn changed_header(&self, mark: &crate::core::edits::Mark, id: &str) -> Option<ShowCard> {
        if self.edits().settled(mark) {
            return None;
        }
        pages::read(self, id).map(|page| page.show.clone())
    }

    /// `GET /api/podcast/<id>?cursor=…` — the NEXT page, appended to what the
    /// device already holds (one request, and the list grows by 50 rows).
    ///
    /// A show with no cursor left answers the page it already has, so a screen
    /// that asks twice pays nothing extra.
    pub async fn show_more(&self, id: &str) -> Result<ShowPage, CoreError> {
        let Some(held) = self.cached_show(id) else {
            return self.show(id).await;
        };
        let Some(cursor) = held.next.clone() else {
            return Ok(held);
        };
        let api = self.podcasts_api()?;
        let mark = self.edits().mark(store::SHOW, id);
        let before = wire::totals(&api);
        let answer = wire::fetch_show(&api, id, EPISODE_PAGE, Some(&cursor)).await;
        self.note_podcasts_traffic(&api, before);
        let mut next = build_page(self, &answer?);
        if let Some(header) = self.changed_header(&mark, id) {
            next.show = header;
        }
        let page = pages::update(self, id, |page| {
            // The page this answer continues, still (a refresh may have started
            // the list over while it flew: its own cursor asks again).
            if page.next.as_ref() == Some(&cursor) {
                append_page(page, next);
            }
        });
        Ok(self.with_positions(page.unwrap_or(held)))
    }

    /// The episodes `start..start+count` this device holds, for the rows a
    /// windowed list is about to draw. No request: the page(s) are already in.
    ///
    /// Called on every viewport report while the list scrolls, so it costs the
    /// rows it answers and nothing more: the parsed page is the one kept in
    /// memory (`pages.rs`, 0 disk reads while the file is unchanged), and only
    /// the answered rows are cloned and given their resume position.
    pub fn episode_cards(&self, id: &str, start: u32, count: u32) -> Vec<EpisodeCard> {
        let Some(page) = pages::read(self, id) else {
            return Vec::new();
        };
        let start = (start as usize).min(page.episodes.len());
        let end = start
            .saturating_add(count.min(EPISODE_PAGE_MAX) as usize)
            .min(page.episodes.len());
        let slice = &page.episodes[start..end];
        if slice.is_empty() {
            return Vec::new();
        }
        let positions = self.positions();
        slice
            .iter()
            .map(|episode| {
                let mut card = episode.clone();
                card.position = resume_position(&positions, &card.id);
                card
            })
            .collect()
    }

    /// Where a show's « Lire » begins (`podcastProgress.js#whereToStart`): the
    /// episode this person was in the middle of, the last one listened to when
    /// there are several; else the newest not heard to the end; else the top.
    /// Disk only, over every episode the device holds.
    pub fn show_start(&self, id: &str) -> ShowStart {
        let Some(page) = pages::read(self, id) else {
            return ShowStart::default();
        };
        let positions = self.positions();
        let at = |index: usize, resumes: bool| ShowStart {
            index: index as u32,
            resumes,
        };
        let held = |episode: &EpisodeCard| resume_position(&positions, &episode.id);
        let resumed = page
            .episodes
            .iter()
            .enumerate()
            .filter_map(|(index, episode)| Some((index, held(episode)?)))
            .filter(|(_, position)| !position.finished)
            .max_by_key(|(index, position)| (position.at_ms, std::cmp::Reverse(*index)));
        if let Some((index, _)) = resumed {
            return at(index, true);
        }
        let unheard = page
            .episodes
            .iter()
            .position(|episode| held(episode).is_none());
        at(unheard.unwrap_or(0), false)
    }

    /// How many of the episodes this device holds for show `id` have a
    /// transcription in progress (`queued`, `leased`, `running`) — the SPA's
    /// `hasActiveTranscript(data)`, which decides whether the show page keeps
    /// its 15 s re-read going. Disk only (the parsed page in memory), 0
    /// requests.
    pub fn active_transcripts(&self, id: &str) -> u32 {
        let Some(page) = pages::read(self, id) else {
            return 0;
        };
        page.episodes
            .iter()
            .filter(|episode| {
                episode
                    .transcript
                    .as_ref()
                    .is_some_and(TranscriptInfo::active)
            })
            .count() as u32
    }

    /// `GET /api/podcast/<id>?limit=50` WITHOUT the markers — what the archive
    /// poll reads while the server archives (`Show.svelte#pollArchive`).
    ///
    /// Unlike [`Core::show`], it never replaces what the device holds: the
    /// header is the fresh one, the rows of the first page that the device
    /// already has are updated IN PLACE (an episode just archived says so), and
    /// every further page and the cursor stay. A poll that stored the first page
    /// alone cut a 150-row list to 50 behind the screen's back: the rows past 50
    /// drew skeletons forever and « Charger plus » fetched page 2 again
    /// (`a_poll_never_cuts_the_pages_the_device_holds`). An episode published
    /// meanwhile joins at its place, the top (`showmerge.js#mergeShowPoll`): the
    /// caller learns how many rows moved the list ([`ShowStatus::added`]).
    ///
    /// One request (the old poll, `show`, cost two: the page and the markers).
    pub async fn show_status(&self, id: &str) -> Result<ShowStatus, CoreError> {
        let api = self.podcasts_api()?;
        let mark = self.edits().mark(store::SHOW, id);
        let before = wire::totals(&api);
        let answer = wire::fetch_show(&api, id, EPISODE_PAGE, None).await;
        self.note_podcasts_traffic(&api, before);
        let mut fresh = build_page(self, &answer?);
        if let Some(header) = self.changed_header(&mark, id) {
            fresh.show = header;
        }
        let header = fresh.show.clone();
        let mut added = 0;
        let held = pages::update(self, &header.id, |page| {
            added = merge_status(page, &fresh);
        });
        if held.is_none() {
            pages::write(self, &fresh);
        }
        Ok(ShowStatus {
            show: header,
            added,
        })
    }

    /// `POST /api/podcast/<id>/auto_archive` — archive this show's new episodes
    /// (and queue the ones it lists). Optimistic: the switch moves first, and a
    /// refusal puts it back.
    pub async fn auto_archive(&self, id: &str, on: bool) -> Result<ShowArchiveAnswer, CoreError> {
        let api = self.podcasts_api()?;
        let _edit = self.edits().begin(store::SHOW, id);
        let mut was = !on;
        let previous = pages::update(self, id, |page| {
            was = std::mem::replace(&mut page.show.auto_archive, on);
        });
        let before = wire::totals(&api);
        let answer = wire::auto_archive(&api, id, on).await;
        self.note_podcasts_traffic(&api, before);
        match answer {
            Ok(answer) => {
                // The answer is the channel's payload flattened beside `queued`,
                // so it decodes as the show it is.
                let card = nz_model::decode::from_value::<nz_model::PodcastShow>(
                    serde_json::Value::Object(answer.show.clone()),
                )
                .map(|show| ShowCard::from(&show))
                .unwrap_or_else(|_| {
                    previous
                        .as_ref()
                        .map(|page| page.show.clone())
                        .unwrap_or_default()
                });
                let mut card = card;
                // The answer is the channel WITHOUT episodes: the loaded rows
                // (a page may have landed meanwhile), the cursor and the
                // transcription counters stay this device's.
                pages::update(self, id, |page| {
                    card.transcribed_count = page.show.transcribed_count;
                    page.show = card.clone();
                });
                Ok(ShowArchiveAnswer {
                    show: card,
                    queued: answer.queued,
                })
            }
            Err(cause) => {
                pages::update(self, id, |page| page.show.auto_archive = was);
                Err(cause)
            }
        }
    }

    /// `POST /api/podcast/<id>/transcribe` — this show's transcription switch,
    /// its language and its backlog mode. The answer says what the server queued
    /// and what it skipped (rule 2: a job says what it did).
    pub async fn set_show_transcribe(
        &self,
        id: &str,
        auto: Option<bool>,
        backlog: Option<&str>,
        language: Option<&str>,
    ) -> Result<ShowTranscribeAnswer, CoreError> {
        if auto.is_none() && backlog.is_none() && language.is_none() {
            return Err(CoreError::Invalid {
                detail: "Aucun réglage de transcription à enregistrer".to_owned(),
            });
        }
        let mut payload = serde_json::Map::new();
        if let Some(auto) = auto {
            payload.insert("auto".to_owned(), serde_json::Value::Bool(auto));
        }
        if let Some(backlog) = backlog {
            if !["all", "recent", "none"].contains(&backlog) {
                return Err(CoreError::Invalid {
                    detail: "Le rattrapage doit être all, recent ou none".to_owned(),
                });
            }
            payload.insert(
                "backlog".to_owned(),
                serde_json::Value::String(backlog.to_owned()),
            );
        }
        if let Some(language) = language {
            payload.insert(
                "language".to_owned(),
                serde_json::Value::String(language.to_owned()),
            );
        }
        let api = self.podcasts_api()?;
        let _edit = self.edits().begin(store::SHOW, id);
        let before = wire::totals(&api);
        let answer = wire::set_show_transcribe(&api, id, &serde_json::Value::Object(payload)).await;
        self.note_podcasts_traffic(&api, before);
        let answer = answer?;
        let card = nz_model::decode::from_value::<nz_model::PodcastShow>(answer.clone())
            .ok()
            .map(|show| ShowCard::from(&show));
        // The answer is the channel alone: what the DEVICE knew about the page
        // (the transcription counter, the loaded rows) stays.
        if let Some(mut merged) = card.clone() {
            pages::update(self, id, |page| {
                merged.transcribed_count = page.show.transcribed_count;
                page.show = merged;
            });
        }
        let skipped = answer.get("skipped").and_then(|value| match value {
            serde_json::Value::Number(number) => number.as_u64(),
            // The route sums a per-code map into a number for `auto`, but an
            // older server may send the map itself: add its entries.
            serde_json::Value::Object(map) => Some(
                map.values()
                    .filter_map(serde_json::Value::as_u64)
                    .sum::<u64>(),
            ),
            _ => None,
        });
        Ok(ShowTranscribeAnswer {
            show: card,
            queued: answer
                .get("queued")
                .and_then(serde_json::Value::as_u64)
                .unwrap_or(0) as u32,
            skipped: skipped.unwrap_or(0) as u32,
            backlog: answer
                .get("backlog")
                .and_then(serde_json::Value::as_str)
                .unwrap_or("all")
                .to_owned(),
        })
    }

    // -- the person's positions -----------------------------------------------

    /// Every position this person has, the device's mirror merged with the
    /// server's copy — the SPA's `initPodcastProgress`. One request; the merge is
    /// newest-wins on both sides, and a local entry the server has not seen is
    /// flagged `pending` until `pending_progress` is flushed.
    pub async fn progress(&self) -> Result<BTreeMap<String, Position>, CoreError> {
        let api = self.podcasts_api()?;
        let owner = self.signed_in();
        let before = wire::totals(&api);
        let answer = wire::fetch_progress(&api).await;
        self.note_podcasts_traffic(&api, before);
        let remote = answer?;
        let mut stored = StoredProgress::default();
        for (episode, row) in remote.progress {
            stored.entries.insert(
                episode,
                Position {
                    seconds: row.position,
                    duration_s: row.duration,
                    finished: row.finished,
                    at_ms: (row.updated.max(0) as u64) * 1_000,
                    pending: false,
                },
            );
        }
        // Somebody else signed in while it travelled: not their positions.
        if let Some(owner) = owner.filter(|owner| self.signed_in().as_ref() == Some(owner)) {
            write_progress(self, &stored);
            self.fold_into_mirror(&owner, &stored.entries);
        }
        Ok(self.positions())
    }

    /// `initPodcastProgress`'s merge INTO the one map the player resumes from:
    /// a server position at least as new as this device's (`at >= local.at`)
    /// replaces it, so an episode started on another device resumes there when
    /// it is tapped here (`player::listen#resume_point` reads the mirror only;
    /// the copy alone painted the bar but the player started at 0).
    ///
    /// The player writes the same key on pause and every 15 s: a write of its
    /// own between this read and this write would be lost, so only the entries
    /// the server wins are touched and the read-modify-write is one call.
    fn fold_into_mirror(&self, owner: &str, remote: &BTreeMap<String, Position>) {
        let mut mirror = self.episode_mirror(owner);
        let mut changed = false;
        for (episode, row) in remote {
            let newer = match mirror.get(episode) {
                Some(local) => row.at_ms >= local.at,
                None => true,
            };
            if newer {
                mirror.insert(
                    episode.clone(),
                    EpisodeProgress {
                        t: f64::from(row.seconds),
                        d: f64::from(row.duration_s),
                        at: row.at_ms,
                        done: row.finished,
                    },
                );
                changed = true;
            }
        }
        if changed {
            self.set_episode_mirror(owner, &mirror);
        }
    }

    /// The pull of `initPodcastProgress`, ONCE per sign-in (the SPA's `synced`
    /// flag): the first call sends `GET /api/podcast/progress`, every later one
    /// answers `false` with no request; a failed pull is retried by the next
    /// call (`synced = false` on an offline boot). `true` when it pulled.
    pub async fn sync_progress_once(&self) -> bool {
        let Some(owner) = self.signed_in() else {
            return false;
        };
        {
            let mut pulled = self.positions_pulled();
            if pulled.as_ref() == Some(&owner) {
                return false;
            }
            *pulled = Some(owner.clone());
        }
        match self.progress().await {
            Ok(_) => true,
            Err(cause) => {
                tracing::debug!(%cause, "positions not pulled; the next call retries");
                let mut pulled = self.positions_pulled();
                if pulled.as_ref() == Some(&owner) {
                    *pulled = None;
                }
                false
            }
        }
    }

    /// The merged map, disk only: this is what the show page's resume bars and an
    /// episode's `position` read, with **0 requests** — an episode resumes at its
    /// position on a dead link (the acceptance's row).
    pub fn positions(&self) -> BTreeMap<String, Position> {
        merge_positions(
            self.cached_progress(),
            self.player_mirror(),
            self.pending_episodes(),
        )
    }

    /// One episode's position, merged the same way, or `None` when there is
    /// nothing worth resuming.
    pub fn position(&self, episode_id: &str) -> Option<Position> {
        let merged = self.positions().remove(episode_id)?;
        if merged.finished {
            return Some(merged);
        }
        if merged.seconds < 8 {
            // `podcastProgress.js#MIN_SAVE`: an accidental tap is not a place.
            return None;
        }
        Some(merged)
    }

    /// The server's copy this device kept, for the merge above.
    fn cached_progress(&self) -> BTreeMap<String, Position> {
        let Some(body) = store::read(self, store::PROGRESS, "") else {
            return BTreeMap::new();
        };
        nz_model::decode::from_str::<StoredProgress>(&body)
            .map(|stored| stored.entries)
            .unwrap_or_default()
    }

    fn player_mirror(&self) -> BTreeMap<String, EpisodeProgress> {
        self.signed_in()
            .map(|owner| self.episode_mirror(&owner))
            .unwrap_or_default()
    }

    /// `owner`'s mirror. It is the INSTANT copy: the player writes it on pause,
    /// on a track change and every 15 s, with or without a link.
    pub(crate) fn episode_mirror(&self, owner: &str) -> BTreeMap<String, EpisodeProgress> {
        self.cache()
            .kv()
            .get(&progress_key(owner))
            .unwrap_or_default()
    }

    pub(crate) fn set_episode_mirror(&self, owner: &str, map: &BTreeMap<String, EpisodeProgress>) {
        if let Err(error) = self.cache().kv().set(&progress_key(owner), map) {
            tracing::debug!(%error, "position mirror not written");
        }
    }

    /// The upgrade from the shared map: it goes to the account whose session
    /// this launch FOUND (the person kept on the device, or the one `/api/me`
    /// confirms), newest position wins.
    pub(crate) fn adopt_positions(&self, owner: &str) {
        let kv = self.cache().kv();
        let Some(shared) = kv.get::<BTreeMap<String, EpisodeProgress>>(KEY_PROGRESS_SHARED) else {
            return;
        };
        let mut mirror = self.episode_mirror(owner);
        for (episode, row) in shared {
            if mirror.get(&episode).is_none_or(|own| own.at < row.at) {
                mirror.insert(episode, row);
            }
        }
        self.set_episode_mirror(owner, &mirror);
        let _ = kv.delete(KEY_PROGRESS_SHARED);
    }

    /// The signed-in person changed (or was confirmed). A shared map nobody
    /// adopted by now belongs to nobody we can name (this launch found no
    /// session): it is dropped rather than shown to whoever signs in. The
    /// server holds those positions, and [`Core::sync_progress_once`] brings
    /// each person's own back.
    pub(crate) fn positions_owner_is(&self, owner: Option<&str>) {
        let mut pulled = self.positions_pulled();
        if pulled.as_deref() != owner {
            *pulled = None;
        }
        drop(pulled);
        let _ = self.cache().kv().delete(KEY_PROGRESS_SHARED);
    }

    fn positions_pulled(&self) -> std::sync::MutexGuard<'_, Option<String>> {
        self.positions_pulled
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    pub(crate) fn signed_in(&self) -> Option<String> {
        self.me().map(|me| me.user.id.to_string())
    }

    /// The episodes whose last write the server has not accepted yet
    /// (`nz-cache`'s `pending_progress`, which the player's flush drains).
    fn pending_episodes(&self) -> std::collections::HashSet<String> {
        let Some(owner) = self.signed_in() else {
            return std::collections::HashSet::new();
        };
        self.cache()
            .pending_progress()
            .pending(&owner)
            .unwrap_or_default()
            .into_iter()
            .map(|(episode, _)| episode)
            .collect()
    }

    /// The same page with every episode's resume position filled in from the
    /// merged map — done on the way OUT, so a write to the copy never freezes a
    /// position that the player is still moving.
    fn with_positions(&self, mut page: ShowPage) -> ShowPage {
        let positions = self.positions();
        for episode in &mut page.episodes {
            episode.position = resume_position(&positions, &episode.id);
        }
        page
    }

    // -- markers --------------------------------------------------------------

    /// `GET /api/podcast/<id>/markers` — every marker of a show, by episode.
    pub async fn show_markers(&self, id: &str) -> Result<(), CoreError> {
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::show_markers(&api, id).await;
        self.note_podcasts_traffic(&api, before);
        let mut grouped: BTreeMap<String, Vec<Marker>> = BTreeMap::new();
        for (episode, list) in answer?.markers {
            grouped.insert(episode, list.iter().map(Marker::from).collect());
        }
        markers::merge_show(self, grouped);
        Ok(())
    }

    /// One episode's markers, disk only — what the chips under a row read.
    pub fn episode_markers(&self, id: &str) -> Vec<Marker> {
        markers::for_episode(self, id)
    }

    /// `GET /api/podcast/episode/<id>/markers` — one episode's markers, for a
    /// panel opened from the player rather than from the show page (the show
    /// page's own answer already carried them).
    pub async fn load_episode_markers(&self, id: &str) -> Result<Vec<Marker>, CoreError> {
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::episode_markers(&api, id).await;
        self.note_podcasts_traffic(&api, before);
        let markers: Vec<Marker> = answer?.markers.iter().map(Marker::from).collect();
        markers::put_episode(self, id, markers.clone());
        Ok(markers)
    }

    /// `POST /api/podcast/episode/<id>/markers` — a marker at `position_ms`
    /// (MILLISECONDS). Optimistic: the chip appears before the answer, and a
    /// refusal removes it and reports the cause.
    pub async fn add_marker(
        &self,
        id: &str,
        position_ms: u32,
        label: Option<&str>,
    ) -> Result<Marker, CoreError> {
        let label = label.map(str::trim).filter(|label| !label.is_empty());
        let label = label.unwrap_or_default().to_owned();
        let local = Marker {
            id: format!("local-{position_ms}-{}", store::fnv1a(id.as_bytes())),
            episode_id: id.to_owned(),
            position_ms,
            label: label.clone(),
        };
        // The client first: offline, nothing was written and nothing is undone.
        let api = self.podcasts_api()?;
        markers::insert(self, local.clone());
        let before = wire::totals(&api);
        let label_ref = (!label.is_empty()).then_some(label.as_str());
        let answer = wire::add_marker(&api, id, position_ms, label_ref).await;
        self.note_podcasts_traffic(&api, before);
        match answer {
            Ok(marker) => {
                let stored = Marker::from(&marker);
                markers::remove(self, &local.id);
                markers::insert(self, stored.clone());
                Ok(stored)
            }
            Err(cause) => {
                markers::remove(self, &local.id);
                Err(cause)
            }
        }
    }

    /// `DELETE /api/podcast/marker/<id>` — optimistic, with the previous marker
    /// put back exactly where it was on a refusal.
    pub async fn remove_marker(&self, marker_id: &str) -> Result<(), CoreError> {
        let api = self.podcasts_api()?;
        let removed = markers::remove(self, marker_id);
        let before = wire::totals(&api);
        let answer = wire::delete_marker(&api, marker_id).await;
        self.note_podcasts_traffic(&api, before);
        match answer {
            Ok(()) => Ok(()),
            Err(cause) => {
                if let Some(marker) = removed {
                    markers::restore(self, marker);
                }
                Err(cause)
            }
        }
    }

    // -- chapters -------------------------------------------------------------

    /// The chapter list this device kept, or `None` the first time — disk only.
    pub fn cached_chapters(&self, id: &str) -> Option<Chapters> {
        chapters::cached(self, id)
    }

    /// `GET /api/podcast/episode/<id>/chapters` — one request, and the copy is
    /// kept so a reopen paints at once.
    ///
    /// An unarchived episode answers `archived: false` with no chapters: that is
    /// the server saying « les chapitres seront lus à la fin de l'archivage »,
    /// not a failure, and it is kept as such.
    pub async fn chapters(&self, id: &str) -> Result<Chapters, CoreError> {
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::chapters(&api, id).await;
        self.note_podcasts_traffic(&api, before);
        let answer = answer?;
        // Sorted and whole-second, as `normalizeChapters` does — and a chapter
        // with no declared end keeps `None`, so the last one ends with the file.
        let normalized = normalize_chapter_rows(&answer.chapters);
        let chapters = Chapters {
            episode_id: answer.episode_id,
            chapters: normalized,
            source: answer.source,
            archived: answer.archived,
            scanned: answer.scanned,
            duration_s: answer.duration_s,
        };
        chapters::write(self, &chapters);
        Ok(chapters)
    }

    // -- transcripts ----------------------------------------------------------

    /// The transcript page this device kept, or `None` — disk only, 0 requests.
    /// This is what makes a ready transcript cost nothing while listening.
    pub fn cached_transcript(
        &self,
        id: &str,
        limit: u32,
        offset: u32,
        at: Option<f64>,
    ) -> Option<TranscriptPage> {
        match at {
            Some(seconds) => transcript_cache::read_at(self, id, limit, seconds),
            None => transcript_cache::read_page(self, id, limit, offset),
        }
    }

    /// `GET /api/podcast/episode/<id>/transcript` — one page: by `offset`, by
    /// `at` (the server picks the page that covers that moment), or the lines
    /// that match `q`. A ready page with no query is kept on the device; a
    /// search's excerpts are not (they are a view, not the text).
    pub async fn transcript(
        &self,
        id: &str,
        limit: u32,
        offset: Option<u32>,
        at: Option<f64>,
        q: Option<&str>,
    ) -> Result<TranscriptPage, CoreError> {
        let q = q.map(str::trim).filter(|query| !query.is_empty());
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::transcript(&api, id, offset, Some(limit), at, q).await;
        self.note_podcasts_traffic(&api, before);
        let page = TranscriptPage::from(&answer?);
        if q.is_none() && page.status == "ready" {
            transcript_cache::write_page(self, &page, now_ms(self));
        } else if q.is_none() && page.status == "none" {
            // `loadPage`: the server has no text any more (deleted elsewhere):
            // the pages kept here are forgotten, never shown as if they were.
            transcript_cache::forget(self, id);
        }
        Ok(page)
    }

    /// A local search over the pages this device holds — what the panel answers
    /// with when the link is dead (`localSearch` in `TranscriptPanel.svelte`).
    pub fn local_transcript_search(&self, id: &str, q: &str, limit: u32) -> Vec<Segment> {
        transcript_cache::search_episode(self, id, q, limit as usize)
    }

    /// `GET /api/podcast/<id>/transcript/search?q=` — inside one show.
    pub async fn show_transcript_search(
        &self,
        id: &str,
        q: &str,
        limit: u32,
    ) -> Result<ShowSearch, CoreError> {
        let q = q.trim();
        if q.chars().count() < SHOW_SEARCH_MIN {
            return Ok(ShowSearch {
                query: q.to_owned(),
                ..ShowSearch::default()
            });
        }
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::search_show_transcripts(&api, id, q, limit.max(1)).await;
        self.note_podcasts_traffic(&api, before);
        let answer = answer?;
        Ok(ShowSearch {
            query: answer.q,
            hits: answer.hits.iter().map(TranscriptHit::from).collect(),
            total: answer.total,
            truncated: answer.scope.truncated,
            episodes: answer.scope.episodes,
        })
    }

    /// Whether this server has the transcription routes at all (rule 7). `None`
    /// is a doubt, and a doubt hides nothing.
    pub async fn transcription_supported(&self) -> Option<bool> {
        let api = self.api().ok()?;
        api.has_route(Feature::Transcription.probe()).await
    }

    /// `GET /api/transcribe/settings` — availability, languages and the queue.
    /// `probe` asks the server to run its engine check, which is what the
    /// « Réessayer » of the transcription card does.
    pub async fn transcribe_settings(
        &self,
        probe: bool,
    ) -> Result<TranscribeSettingsCard, CoreError> {
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::transcribe_settings(&api, probe).await;
        self.note_podcasts_traffic(&api, before);
        Ok(TranscribeSettingsCard::from(&answer?))
    }

    /// `GET /api/transcribe/status` — the engine's queue and daily budget.
    pub async fn transcribe_status(&self) -> Result<TranscribeStatusCard, CoreError> {
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::transcribe_status(&api).await;
        self.note_podcasts_traffic(&api, before);
        Ok(TranscribeStatusCard::from(&answer?))
    }

    /// `POST /api/podcast/episode/<id>/transcribe` — a server JOB (rule 2): it
    /// answers at once, the panel shows « en attente » and polls the status.
    /// `force` re-transcribes an episode that already has a text; `language`
    /// overrides the show's, `"auto"` included.
    pub async fn start_transcript(
        &self,
        id: &str,
        language: Option<&str>,
        force: bool,
    ) -> Result<(), CoreError> {
        let mut payload = serde_json::Map::new();
        if let Some(language) = language {
            payload.insert(
                "language".to_owned(),
                serde_json::Value::String(language.to_owned()),
            );
        }
        if force {
            payload.insert("force".to_owned(), serde_json::Value::Bool(true));
        }
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::start_transcript(&api, id, &serde_json::Value::Object(payload)).await;
        self.note_podcasts_traffic(&api, before);
        answer?;
        // A forced restart describes a text that no longer exists.
        if force {
            transcript_cache::forget(self, id);
        }
        Ok(())
    }

    /// `POST /api/podcast/episode/<id>/transcribe/stop` — the server keeps what
    /// it already wrote (`done_ms`), so the panel says « arrêtée » and can resume.
    pub async fn stop_transcript(&self, id: &str) -> Result<(), CoreError> {
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::stop_transcript(&api, id).await;
        self.note_podcasts_traffic(&api, before);
        answer
    }

    /// `DELETE /api/podcast/episode/<id>/transcript` — the server's text goes,
    /// and so does this device's copy of its pages.
    pub async fn delete_transcript(&self, id: &str) -> Result<(), CoreError> {
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::delete_transcript(&api, id).await;
        self.note_podcasts_traffic(&api, before);
        answer?;
        transcript_cache::forget(self, id);
        Ok(())
    }

    /// `GET /api/podcast/<id>/transcripts/seasons` — the seasons the server
    /// derives from the titles, each with its ready count, and the whole show's
    /// (`TranscriptExportSheet.svelte` reads it once on open). Only seasons with
    /// a key are kept: a season without one cannot be asked for.
    pub async fn transcript_seasons(&self, id: &str) -> Result<TranscriptSeasons, CoreError> {
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer = wire::transcript_seasons(&api, id).await;
        self.note_podcasts_traffic(&api, before);
        let answer = answer?;
        Ok(TranscriptSeasons {
            episodes: answer.all.episodes,
            transcribed: answer.all.transcribed,
            seasons: answer
                .seasons
                .into_iter()
                .filter(|season| !season.key.is_empty())
                .map(|season| TranscriptSeason {
                    label: if season.label.is_empty() {
                        season.key.clone()
                    } else {
                        season.label
                    },
                    key: season.key,
                    episodes: season.episodes,
                    transcribed: season.transcribed,
                })
                .collect(),
        })
    }

    /// `GET /api/podcast/<id>/transcripts/export?season=&format=` into
    /// `destination` — one season (or `all`) as a ZIP of text files, on the
    /// `Bulk` lane (rule 1). A format the server does not write, or no season,
    /// is refused here without a request. Answers the bytes written.
    pub async fn export_transcripts(
        &self,
        id: &str,
        season: &str,
        fmt: &str,
        destination: std::path::PathBuf,
        cancel: std::sync::Arc<std::sync::atomic::AtomicBool>,
    ) -> Result<u64, CoreError> {
        if !TRANSCRIPT_EXPORT_FORMATS.contains(&fmt) {
            return Err(CoreError::Invalid {
                detail: format!("format de transcription inconnu : {fmt}"),
            });
        }
        if season.trim().is_empty() {
            return Err(CoreError::Invalid {
                detail: "saison manquante".to_owned(),
            });
        }
        if let Some(parent) = destination.parent() {
            std::fs::create_dir_all(parent).map_err(|error| CoreError::Internal {
                detail: format!("{} : {error}", parent.display()),
            })?;
        }
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer =
            wire::download_transcripts(&api, id, season.trim(), fmt, &destination, &cancel).await;
        self.note_podcasts_traffic(&api, before);
        answer
    }

    /// `GET /api/podcast/episode/<id>/transcript/export?format=` into
    /// `destination` — ONE episode's transcript as the server renders it
    /// (`TranscriptPanel.svelte#exportTranscript`), on the `User` lane: the
    /// person just tapped it and it is a small text file (rule 1a). A format
    /// the server does not write, or no episode, is refused here without a
    /// request. Answers the bytes written.
    pub async fn export_episode_transcript(
        &self,
        episode_id: &str,
        fmt: &str,
        destination: std::path::PathBuf,
        cancel: std::sync::Arc<std::sync::atomic::AtomicBool>,
    ) -> Result<u64, CoreError> {
        if !TRANSCRIPT_EXPORT_FORMATS.contains(&fmt) {
            return Err(CoreError::Invalid {
                detail: format!("format de transcription inconnu : {fmt}"),
            });
        }
        let episode_id = episode_id.trim();
        if episode_id.is_empty() {
            return Err(CoreError::Invalid {
                detail: "épisode manquant".to_owned(),
            });
        }
        if let Some(parent) = destination.parent() {
            std::fs::create_dir_all(parent).map_err(|error| CoreError::Internal {
                detail: format!("{} : {error}", parent.display()),
            })?;
        }
        let api = self.podcasts_api()?;
        let before = wire::totals(&api);
        let answer =
            wire::download_episode_transcript(&api, episode_id, fmt, &destination, &cancel).await;
        self.note_podcasts_traffic(&api, before);
        answer
    }

    /// What this device holds of this episode's transcript: pages and bytes
    /// (`transcriptcache.js#cacheStats`), so the panel can say it and a test can
    /// assert the caps.
    pub fn transcript_cache_stats(&self) -> TranscriptCacheStats {
        let (pages, bytes, episodes) = transcript_cache::stats(self);
        TranscriptCacheStats {
            pages: pages as u32,
            bytes,
            episodes: episodes as u32,
        }
    }
}

/// One poll of an open show ([`Core::show_status`]).
#[derive(Debug, Clone, PartialEq)]
pub struct ShowStatus {
    /// The show as it now stands.
    pub show: ShowCard,
    /// How many episodes joined the list the device holds: the rows under them
    /// moved, the screen reads the held page again.
    pub added: u32,
}

/// What `/api/podcast/<id>/auto_archive` answered: the show, and what it queued.
#[derive(Debug, Clone, PartialEq)]
pub struct ShowArchiveAnswer {
    pub show: ShowCard,
    pub queued: u32,
}

/// What `/api/podcast/<id>/transcribe` answered: the show as it now stands, what
/// the server queued, and what it skipped (too long, over budget).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct ShowTranscribeAnswer {
    pub show: Option<ShowCard>,
    pub queued: u32,
    pub skipped: u32,
    /// `all`, `recent` or `none`.
    pub backlog: String,
}

/// `GET /api/transcribe/settings`, as the show page's card and the panel read it.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct TranscribeSettingsCard {
    pub available: bool,
    pub enabled: bool,
    /// Why it is not available (`engine_missing`, …), through
    /// [`views`]/[`text::reason_text`]'s sentence.
    pub reason: Option<String>,
    pub language: String,
    pub languages: Vec<String>,
    pub daily_minutes: u32,
    pub max_minutes: u32,
    pub queued: u32,
    pub running: u32,
    pub ready: u32,
    pub error: u32,
    pub engine: Option<String>,
    pub model: Option<String>,
}

impl From<&nz_model::TranscribeSettings> for TranscribeSettingsCard {
    fn from(settings: &nz_model::TranscribeSettings) -> Self {
        TranscribeSettingsCard {
            available: settings.available,
            enabled: settings.enabled,
            reason: settings.reason.clone(),
            language: if settings.language.is_empty() {
                "auto".to_owned()
            } else {
                settings.language.clone()
            },
            languages: if settings.languages.is_empty() {
                text::LANGUAGES
                    .iter()
                    .map(|code| (*code).to_owned())
                    .collect()
            } else {
                settings.languages.clone()
            },
            daily_minutes: settings.daily_minutes,
            max_minutes: settings.max_minutes,
            queued: settings.queue.queued,
            running: settings.queue.running + settings.queue.leased,
            ready: settings.queue.ready,
            error: settings.queue.error,
            engine: settings.engine.as_ref().map(|engine| engine.name.clone()),
            model: settings.model.as_ref().and_then(|model| model.name.clone()),
        }
    }
}

/// `GET /api/transcribe/status`, as the panel's status card reads it.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct TranscribeStatusCard {
    pub available: bool,
    pub enabled: bool,
    pub reason: Option<String>,
    pub queued: u32,
    pub running: u32,
    pub ready: u32,
    pub error: u32,
    pub budget_limit_ms: u64,
    pub budget_used_ms: u64,
}

impl From<&nz_model::TranscribeStatus> for TranscribeStatusCard {
    fn from(status: &nz_model::TranscribeStatus) -> Self {
        TranscribeStatusCard {
            available: status.available,
            enabled: status.enabled,
            reason: status.reason.clone(),
            queued: status.queue.queued,
            running: status.queue.running + status.queue.leased,
            ready: status.queue.ready,
            error: status.queue.error,
            budget_limit_ms: status.queue.budget_limit_ms,
            budget_used_ms: status.queue.budget_used_ms,
        }
    }
}

/// The text formats the show's transcript ZIP is written in
/// (`TranscriptExportSheet.svelte`'s `FORMATS`, `transcribe.py#_export_format`).
pub const TRANSCRIPT_EXPORT_FORMATS: [&str; 4] = ["txt", "srt", "vtt", "md"];

/// One season of a show's transcripts (`/transcripts/seasons`).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TranscriptSeason {
    pub key: String,
    pub label: String,
    pub episodes: u32,
    pub transcribed: u32,
}

/// A show's seasons and the whole show's counts.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct TranscriptSeasons {
    pub episodes: u32,
    pub transcribed: u32,
    pub seasons: Vec<TranscriptSeason>,
}

/// What the transcript cache holds (`cacheStats`).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct TranscriptCacheStats {
    pub pages: u32,
    pub bytes: u64,
    pub episodes: u32,
}

// --- the device's copies -----------------------------------------------------

/// The stored subscription list, in a container so the file can grow.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct StoredShows {
    #[serde(default)]
    shows: Vec<ShowCard>,
}

/// The stored positions, keyed by episode id, in a container for the same reason.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct StoredProgress {
    #[serde(default)]
    entries: BTreeMap<String, Position>,
}

fn write_shows(core: &Core, shows: &[ShowCard]) {
    let stored = StoredShows {
        shows: shows.to_vec(),
    };
    if let Ok(body) = serde_json::to_string(&stored) {
        let _ = store::write(core, store::SHOWS, "", &body);
    }
}

fn store_page(core: &Core, page: &ShowPage) {
    pages::write(core, page);
}

/// The position a row draws: one worth resuming, or a finished episode.
fn resume_position(positions: &BTreeMap<String, Position>, episode: &str) -> Option<Position> {
    positions
        .get(episode)
        .filter(|position| position.finished || position.seconds >= 8)
        .cloned()
}

/// The archive poll's merge: the fresh header, the first page's rows updated
/// where the device already holds them, everything else (further pages, the
/// cursor, the order) as it was. A row the device does not hold goes where the
/// fresh page puts it, after the row above it: the top for a new episode.
/// Answers how many it added.
fn merge_status(held: &mut ShowPage, fresh: &ShowPage) -> u32 {
    let before = held.episodes.len();
    let mut at: std::collections::HashMap<String, usize> = held
        .episodes
        .iter()
        .enumerate()
        .map(|(index, episode)| (episode.id.clone(), index))
        .collect();
    // The unknown rows, under the index of the held row they come after.
    let mut added: BTreeMap<Option<usize>, Vec<EpisodeCard>> = BTreeMap::new();
    let mut above = None;
    for episode in &fresh.episodes {
        if let Some(index) = at.remove(&episode.id) {
            held.episodes[index] = episode.clone();
            above = Some(index);
        } else {
            added.entry(above).or_default().push(episode.clone());
        }
    }
    if !added.is_empty() {
        let mut rows = added.remove(&None).unwrap_or_default();
        for (index, episode) in std::mem::take(&mut held.episodes).into_iter().enumerate() {
            rows.push(episode);
            rows.extend(added.remove(&Some(index)).unwrap_or_default());
        }
        held.episodes = rows;
    }
    held.show = fresh.show.clone();
    (held.episodes.len() - before) as u32
}

fn write_progress(core: &Core, progress: &StoredProgress) {
    if let Ok(body) = serde_json::to_string(progress) {
        let _ = store::write(core, store::PROGRESS, "", &body);
    }
}

/// The merge of `initPodcastProgress`: newest wins, the server on a tie, and the
/// local write still flagged while `pending_progress` holds it.
fn merge_positions(
    remote: BTreeMap<String, Position>,
    mirror: BTreeMap<String, EpisodeProgress>,
    pending: std::collections::HashSet<String>,
) -> BTreeMap<String, Position> {
    let mut merged = remote;
    for (episode, local) in mirror {
        let at_ms = local.at;
        let entry = Position {
            seconds: local.t.round().max(0.0) as u32,
            duration_s: local.d.round().max(0.0) as u32,
            finished: local.done,
            at_ms,
            pending: pending.contains(&episode),
        };
        match merged.get(&episode) {
            Some(existing) if existing.at_ms >= at_ms && !existing.pending => {}
            _ => {
                merged.insert(episode, entry);
            }
        }
    }
    for episode in &pending {
        if let Some(entry) = merged.get_mut(episode) {
            entry.pending = true;
        }
    }
    merged
}

/// The route's chapter rows as the list and the ticks read them: whole seconds,
/// sorted by start, one per start, and `end` kept only when it is really there.
fn normalize_chapter_rows(rows: &[(u32, f64, Option<f64>, String)]) -> Vec<ChapterCard> {
    text::normalize_chapters(rows)
        .into_iter()
        .map(|chapter| ChapterCard {
            index: chapter.index,
            start: chapter.start,
            end: chapter.end,
            title: chapter.title,
        })
        .collect()
}

/// The server's page (or a fresh one) as this device keeps it.
fn build_page(core: &Core, answer: &nz_model::PodcastPage) -> ShowPage {
    let show = ShowCard::from(&answer.show);
    let show_title = show.title.clone();
    let channel_id = show.id.clone();
    let markers = markers::all(core);
    // One row per id, whatever the server sent: a list keyed by episode id
    // must never hold the same id twice (the show page's LazyColumn crashes
    // on a duplicate key).
    let mut seen = std::collections::HashSet::new();
    let episodes = answer
        .episodes
        .iter()
        .filter(|episode| seen.insert(episode.id.to_string()))
        .map(|episode| episode_card(episode, &show_title, &channel_id, &markers))
        .collect();
    ShowPage {
        show,
        episodes,
        next: answer.next.clone(),
    }
}

/// One server episode as the row the show page draws.
fn episode_card(
    episode: &nz_model::Episode,
    show_title: &str,
    channel_id: &str,
    markers: &BTreeMap<String, Vec<Marker>>,
) -> EpisodeCard {
    let id = episode.id.to_string();
    let channel = {
        let own = episode.channel_id.to_string();
        if own.is_empty() {
            channel_id.to_owned()
        } else {
            own
        }
    };
    EpisodeCard {
        deezer_id: episode
            .deezer_id
            .clone()
            .filter(|deezer| !deezer.is_empty())
            .unwrap_or_else(|| id.clone()),
        title: episode.title.clone(),
        description: episode.description.clone().unwrap_or_default(),
        duration_s: episode.duration,
        published: episode.published.unwrap_or(0),
        archived: episode.archived,
        unavailable: episode.unavailable,
        explicit: episode.explicit,
        chapter_count: episode.chapter_count,
        status: episode.status.clone().unwrap_or_default(),
        cover: episode.cover.clone(),
        channel_id: channel,
        channel_title: show_title.to_owned(),
        transcript: episode.transcript.as_ref().map(TranscriptInfo::from),
        position: None,
        markers: markers.get(&id).cloned().unwrap_or_default(),
        id,
    }
}

/// Appends one page to another: the rows it brings, the cursor it names, and the
/// header the server repeated (which may have changed — an archive finished).
fn append_page(page: &mut ShowPage, next: ShowPage) {
    let known: std::collections::HashSet<String> = page
        .episodes
        .iter()
        .map(|episode| episode.id.clone())
        .collect();
    for episode in next.episodes {
        if !known.contains(&episode.id) {
            page.episodes.push(episode);
        }
    }
    page.next = next.next;
    page.show = next.show;
}

/// Now, in milliseconds, for the caches' own age (`podcastProgress.js` uses
/// `Date.now()` for the same reason). The ONE clock read in this module, and it
/// never decides a test's outcome: the tests pass the value they mean.
fn now_ms(core: &Core) -> u64 {
    let _ = core;
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|elapsed| elapsed.as_millis() as u64)
        .unwrap_or(0)
}

/// A page's rows, for a caller that has a [`ShowPage`] in hand (the FFI opens the
/// windowed handle from them).
pub fn page_rows(page: &ShowPage) -> Vec<Row> {
    page.rows()
}

/// The SPA's `/deezer\.com\/.*(show|episode)\//` (`Podcasts.svelte#onSubmit`):
/// `deezer.com/`, then anything, then `show/` or `episode/`.
pub fn is_deezer_show_link(term: &str) -> bool {
    let Some(at) = term.find("deezer.com/") else {
        return false;
    };
    let rest = &term[at + "deezer.com/".len()..];
    rest.contains("show/") || rest.contains("episode/")
}
