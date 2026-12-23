//! « Je n'aime pas cet artiste », from any screen that draws an artist:
//! `lib/actions.js#toggleArtistDislike`.
//!
//! The heart's rules (`heart.rs`): the tap shows at once, the taps on one artist
//! leave in order and the last one wins, a refusal goes back to what the server
//! is known to hold. Following and disliking exclude each other: the server ends
//! the follow and says so, and the undo asks for it back.

use super::{HeartState, TAG_ENTITY, store, totals};
use crate::actions::Flag;
use crate::core::edits::Mark;
use crate::core::{Core, CoreError};

/// Every body that says an artist is disliked, for [`crate::core::edits`]: the
/// list of Réglages, an artist's page.
pub(crate) const DISLIKES: &str = "settings.dislikes";

/// How one tap ended.
#[derive(Debug, Clone, PartialEq)]
pub struct ArtistDislikeOutcome {
    pub state: HeartState,
    pub on: bool,
    /// The dislike ended the follow: what the undo gives back.
    pub unfollowed: bool,
    /// Every id the artist has, for the queue and the open pages.
    pub keys: Vec<String>,
    /// Why it was refused.
    pub cause: Option<CoreError>,
}

impl Core {
    /// `POST`/`DELETE /api/discover/mute`, never retried. `name` makes the row of
    /// an artist the library does not hold; `follow` (an undo) gives the follow
    /// back.
    pub async fn set_artist_dislike(
        &self,
        id: &str,
        on: bool,
        name: &str,
        follow: bool,
    ) -> ArtistDislikeOutcome {
        let own = [id.to_owned()];
        let ended = |state, on, cause| ArtistDislikeOutcome {
            state,
            on,
            unfollowed: false,
            keys: own.to_vec(),
            cause,
        };
        if id.trim().is_empty() {
            let cause = CoreError::Invalid {
                detail: "Cet artiste ne peut pas être écarté".to_owned(),
            };
            return ended(HeartState::Refused, !on, Some(cause));
        }
        let ticket = self.write_lanes().ticket(Flag::ArtistDislike, id);
        let session = self.session_mark();
        ticket.found(self.artist_disliked(&[id]));
        let _edit = self.edits().begin(DISLIKES, "");
        let leaving = Leaving {
            core: self,
            own: &own,
            on,
            owner: store::owner(self),
            ticket: &ticket,
        };
        self.mark_artist_disliked(&own, on);

        let gate = ticket.gate();
        let turn = gate.lock().await;
        if !ticket.is_latest() || self.still(&session).is_err() {
            return ended(HeartState::Superseded, on, None);
        }
        let answer = self.send_artist_dislike(id, on, name, follow).await;
        let mut outcome = match answer {
            Ok(answer) => {
                ticket.landed(on);
                let mut keys = answer.keys;
                if !keys.contains(&own[0]) {
                    keys.push(own[0].clone());
                }
                if self.still(&session).is_ok() {
                    self.artist_dislike_landed(&keys, on, answer.unfollowed || (!on && follow));
                }
                ArtistDislikeOutcome {
                    state: HeartState::Done,
                    on,
                    unfollowed: on && answer.unfollowed,
                    keys,
                    cause: None,
                }
            }
            Err(cause) => {
                let word = ticket.owed().flatten().unwrap_or(!on);
                ended(HeartState::Refused, word, Some(cause))
            }
        };
        drop(turn);
        drop(leaving);
        if !ticket.is_latest() {
            outcome.state = HeartState::Superseded;
        }
        outcome
    }

    async fn send_artist_dislike(
        &self,
        id: &str,
        on: bool,
        name: &str,
        follow: bool,
    ) -> Result<nz_model::ArtistDislikeAnswer, CoreError> {
        let api = self.api()?.with_tag(TAG_ENTITY);
        let before = totals(&api);
        let answer = api.dislike_artist(id, on, name, follow).await;
        self.book(&api, before);
        Ok(answer?)
    }

    /// The kept bodies follow the write: the hearts of the artist's pages, the
    /// list of Réglages.
    fn artist_dislike_landed(&self, keys: &[String], on: bool, follow_moved: bool) {
        self.mark_artist_disliked(keys, on);
        if follow_moved {
            for key in keys {
                let _page = self.edits().begin(store::ARTIST, key);
                self.write_star(store::ARTIST, key, !on);
            }
        }
        if !on {
            self.forget_disliked_artist(keys);
        }
    }

    /// A page the server just made says it too (another device may have moved
    /// it), unless a tap ran while it flew.
    pub(super) fn note_artist_page(&self, mark: &Mark, id: &str, body: &str) {
        if !self.edits().settled(mark) {
            return;
        }
        let Ok(page) = nz_model::decode::from_str::<nz_model::ArtistPage>(body) else {
            return;
        };
        if let Some(on) = page.artist.is_disliked {
            let ids = [
                id.to_owned(),
                page.artist.id.unwrap_or_default(),
                page.artist.deezer_id.to_string(),
            ];
            self.mark_artist_disliked(&ids, on);
        }
    }
}

/// Every way out of a tap (an answer, no session, a call dropped mid-flight)
/// leaves the server's word, unless a newer tap owns it.
struct Leaving<'a> {
    core: &'a Core,
    own: &'a [String],
    on: bool,
    owner: String,
    ticket: &'a crate::actions::Ticket<'a>,
}

impl Drop for Leaving<'_> {
    fn drop(&mut self) {
        if store::owner(self.core) == self.owner
            && let Some(word) = self.ticket.owed()
        {
            self.core
                .mark_artist_disliked(self.own, word.unwrap_or(!self.on));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::super::testing;
    use super::*;

    const ROW: &str = "aaaaaaaa-1111-4111-8111-111111111111";

    /// One request; every id of the artist follows, and so does the heart of the
    /// page this device keeps. The undo gives both back.
    #[tokio::test]
    async fn a_dislike_ends_the_follow_and_its_undo_gives_it_back() {
        let (server, _dir, core) = testing::configured().await;
        core.artist("42").await.expect("the page");
        assert_eq!(
            core.artist_disliked(&["42"]),
            Some(false),
            "the page's word"
        );
        server.forget();

        let answer = core
            .set_artist_dislike("42", true, "Ascenseur", false)
            .await;
        assert_eq!((answer.state, answer.on), (HeartState::Done, true));
        assert!(answer.unfollowed);
        assert_eq!(server.routes(), ["POST /api/discover/mute"]);
        let body = server.last_body("/api/discover/mute").expect("its body");
        let body: serde_json::Value = serde_json::from_str(&body).expect("json");
        assert_eq!(
            body,
            serde_json::json!({"provider": "deezer", "id": "42", "name": "Ascenseur"})
        );
        assert_eq!(core.artist_disliked(&["42"]), Some(true));
        assert_eq!(core.artist_disliked(&[ROW]), Some(true), "its row too");
        assert!(!core.cached_artist("42").expect("the copy").favorite);

        let undone = core.set_artist_dislike(ROW, false, "Ascenseur", true).await;
        assert_eq!((undone.state, undone.on), (HeartState::Done, false));
        let body = server.last_body("/api/discover/mute").expect("its body");
        let body: serde_json::Value = serde_json::from_str(&body).expect("json");
        assert_eq!(
            body,
            serde_json::json!({"provider": "local", "id": ROW, "follow": true})
        );
        assert_eq!(core.artist_disliked(&["42"]), Some(false));
        assert!(core.cached_artist("42").expect("the copy").favorite);
    }

    #[tokio::test]
    async fn a_refusal_or_a_dropped_call_puts_the_artist_back() {
        let (server, _dir, core) = testing::configured().await;
        server.break_route("/api/discover/mute", 500);
        let answer = core
            .set_artist_dislike("42", true, "Ascenseur", false)
            .await;
        assert_eq!((answer.state, answer.on), (HeartState::Refused, false));
        assert!(answer.cause.is_some(), "the screen says why");
        assert_eq!(core.artist_disliked(&["42"]), Some(false));

        let mut call = Box::pin(core.set_artist_dislike("42", true, "Ascenseur", false));
        let first = std::future::poll_fn(|cx| std::task::Poll::Ready(call.as_mut().poll(cx))).await;
        assert!(first.is_pending(), "the POST is in flight");
        assert_eq!(core.artist_disliked(&["42"]), Some(true), "shown at once");
        drop(call);
        assert_eq!(core.artist_disliked(&["42"]), Some(false));
    }

    /// Following takes the dislike back.
    #[tokio::test]
    async fn a_follow_takes_the_dislike_back() {
        let (server, _dir, core) = testing::configured().await;
        core.set_artist_dislike("42", true, "Ascenseur", false)
            .await;
        server.answer(
            "/api/favorite/artist",
            &format!(r#"{{"ok":true,"undisliked":["42","{ROW}"]}}"#),
        );
        core.set_favorite("artist", "42", true, serde_json::json!({}))
            .await;
        assert_eq!(core.artist_disliked(&["42"]), Some(false));
        assert_eq!(core.artist_disliked(&[ROW]), Some(false));
    }

    /// An older server's page says nothing: what is known stays; a newer one's
    /// page corrects it (another device moved it).
    #[tokio::test]
    async fn a_page_corrects_the_mark_only_when_it_says_something() {
        let (server, _dir, core) = testing::configured().await;
        core.set_artist_dislike("42", true, "Ascenseur", false)
            .await;
        server.answer(
            "/api/artist/42",
            r#"{"artist":{"deezer_id":"42","is_disliked":null}}"#,
        );
        core.artist("42").await.expect("the page");
        assert_eq!(core.artist_disliked(&["42"]), Some(true));
        server.answer(
            "/api/artist/42",
            r#"{"artist":{"deezer_id":"42","is_disliked":false}}"#,
        );
        core.artist("42").await.expect("the page");
        assert_eq!(core.artist_disliked(&["42"]), Some(false));
    }
}
