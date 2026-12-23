//! The heart of an album, an artist or a playlist, for every screen that draws
//! one: `lib/actions.js#toggleEntityFavorite`.
//!
//! What was tapped shows at once (the kept page flips before the request). The
//! writes of one heart leave in the order of the taps, one at a time, and one
//! that a newer tap overtook is not sent (`actions/lanes.rs`). A refusal goes
//! back to what the server is KNOWN to hold, not to the opposite of the tap
//! (two taps refused in a row), and only when no newer tap owns the heart. A
//! page read beside a tap keeps the tap (`core/edits.rs`).

use super::{TAG_ENTITY, store, totals, wire};
use crate::actions::Flag;
use crate::core::{Core, CoreError};

/// The body a playlist's heart is part of, for [`crate::core::edits`].
pub(crate) const PLAYLIST_STAR: &str = "playlist.star";

/// How one tap ended.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HeartState {
    Done,
    /// Accepted, but the server imports the playlist first
    /// ([`super::PendingHearts`]).
    Importing,
    /// A newer tap owns the heart: nothing to draw, nothing to say.
    Superseded,
    Refused,
}

/// What the screen draws and says after a tap.
#[derive(Debug, Clone, PartialEq)]
pub struct HeartAnswer {
    pub state: HeartState,
    pub on: bool,
    /// Why it was refused.
    pub cause: Option<CoreError>,
}

impl Core {
    /// `POST /api/favorite/<kind>`, never retried. `meta` is
    /// `trackmenu.js#entityMeta`'s body: what makes the row when the star is the
    /// first thing that ever named the entity.
    pub async fn set_favorite(
        &self,
        kind: &str,
        id: &str,
        on: bool,
        meta: serde_json::Value,
    ) -> HeartAnswer {
        let body = match kind {
            "artist" => store::ARTIST,
            "album" => store::ALBUM,
            "playlist" => PLAYLIST_STAR,
            other => {
                return HeartAnswer {
                    state: HeartState::Refused,
                    on: !on,
                    cause: Some(CoreError::Invalid {
                        detail: format!("Type inconnu : {other}"),
                    }),
                };
            }
        };
        let ticket = self
            .write_lanes()
            .ticket(Flag::Entity, &format!("{kind}:{id}"));
        let session = self.session_mark();
        ticket.found(self.star_of(body, id));
        let _edit = self.edits().begin(body, id);
        let visit = self.pending_hearts().visit();
        let leaving = Leaving {
            core: self,
            body,
            id,
            owner: store::owner(self),
            ticket: &ticket,
        };
        self.write_star(body, id, on);

        let gate = ticket.gate();
        let turn = gate.lock().await;
        if !ticket.is_latest() || self.still(&session).is_err() {
            return HeartAnswer {
                state: HeartState::Superseded,
                on,
                cause: None,
            };
        }
        let answer = self.send_favorite(kind, id, on, &meta).await;
        // The next person's pages, artists and pending imports are not this heart's.
        if let Ok(answer) = &answer
            && self.still(&session).is_ok()
        {
            ticket.landed(on);
            // Following takes « Je n'aime pas » back, and the server says of whom.
            self.mark_artist_disliked(&answer.undisliked, false);
            if body == PLAYLIST_STAR {
                let title = meta["title"].as_str().unwrap_or_default();
                self.note_playlist_heart(visit, id, title, on && answer.pending);
            }
        }
        drop(turn);
        let owed = ticket.owed();
        drop(leaving);
        match answer {
            _ if !ticket.is_latest() => HeartAnswer {
                state: HeartState::Superseded,
                on,
                cause: None,
            },
            Ok(answer) => HeartAnswer {
                state: if on && answer.pending {
                    HeartState::Importing
                } else {
                    HeartState::Done
                },
                on,
                cause: None,
            },
            Err(cause) => HeartAnswer {
                state: HeartState::Refused,
                // Nothing ever said it (a card, a release): the opposite.
                on: owed.flatten().unwrap_or(!on),
                cause: Some(cause),
            },
        }
    }

    async fn send_favorite(
        &self,
        kind: &str,
        id: &str,
        on: bool,
        meta: &serde_json::Value,
    ) -> Result<nz_model::FavoriteAnswer, CoreError> {
        let api = self.api()?.with_tag(TAG_ENTITY);
        let before = totals(&api);
        let answer = wire::favorite(&api, kind, id, on, meta).await;
        self.book(&api, before);
        answer
    }

    /// The star as the kept page says it; `None` without a page.
    fn star_of(&self, body: &str, id: &str) -> Option<bool> {
        if body == PLAYLIST_STAR {
            return crate::playlist::star_of(&self.config().data_dir, id);
        }
        let page: serde_json::Value = serde_json::from_str(&store::read(self, body, id)?).ok()?;
        Some(star_in(&page, body))
    }

    pub(super) fn write_star(&self, body: &str, id: &str, on: bool) {
        self.edits().leave(body, id, Some(on));
        if body == PLAYLIST_STAR {
            crate::playlist::write_star(&self.config().data_dir, id, on);
            return;
        }
        if let Some(kept) = store::read(self, body, id)
            && let Ok(mut page) = serde_json::from_str::<serde_json::Value>(&kept)
            && star_in(&page, body) != on
        {
            page[section(body)]["is_favorite"] = on.into();
            let _ = store::write(self, body, id, &page.to_string());
        }
    }

    /// The heart to draw on a page that says `served`, when it was tapped (from
    /// this page or from a card) while the page flew; `None`: the page's own.
    pub(crate) fn tapped_star(
        &self,
        mark: &crate::core::edits::Mark,
        kind: &str,
        id: &str,
        served: bool,
    ) -> Option<bool> {
        let left = self.edits().left_since(mark)?;
        self.write_lanes()
            .served(Flag::Entity, &format!("{kind}:{id}"), served);
        Some(left)
    }

    /// A kept page read beside its heart ([`Core::tapped_star`]).
    pub(super) fn with_tapped_star(
        &self,
        mark: &crate::core::edits::Mark,
        body: &str,
        id: &str,
        fresh: String,
    ) -> String {
        if self.edits().settled(mark) {
            return fresh;
        }
        let Ok(mut page) = serde_json::from_str::<serde_json::Value>(&fresh) else {
            return fresh;
        };
        let Some(star) = self.tapped_star(mark, section(body), id, star_in(&page, body)) else {
            return fresh;
        };
        page[section(body)]["is_favorite"] = star.into();
        page.to_string()
    }
}

/// Where a kept page says its star.
fn section(body: &str) -> &'static str {
    if body == store::ARTIST {
        "artist"
    } else {
        "album"
    }
}

fn star_in(page: &serde_json::Value, body: &str) -> bool {
    page[section(body)]["is_favorite"]
        .as_bool()
        .unwrap_or(false)
}

/// Every way out of a tap (an answer, no session, a call dropped mid-flight)
/// leaves the kept page at the server's word, unless a newer tap owns it.
struct Leaving<'a> {
    core: &'a Core,
    body: &'static str,
    id: &'a str,
    owner: String,
    ticket: &'a crate::actions::Ticket<'a>,
}

impl Drop for Leaving<'_> {
    fn drop(&mut self) {
        // The pages of whoever signed in meanwhile are not this heart's.
        if store::owner(self.core) == self.owner
            && let Some(word) = self.ticket.owed()
        {
            match word {
                Some(on) => self.core.write_star(self.body, self.id, on),
                // Refused, and no page was read: the next one says it.
                None => self.core.edits().leave(self.body, self.id, None),
            }
        }
    }
}
