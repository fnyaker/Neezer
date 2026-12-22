//! The GUEST side on the phone: the landing card's read and the seat.
//!
//! The session itself — the clock probe, the once-a-second poll (four times
//! faster near a handover), the six-second chunk fetches, the scheduler that
//! places them on the output clock — is `nz-party`'s `guest.rs` (SC6), started
//! from [`super::Party::join`]. This file is only what that crate asks the APP
//! for: the client to talk with and the player's channel to play through.

use nz_api::{Api, ApiError};
use nz_model::PartyState;
use nz_party::Guest;

use crate::core::CoreError;

/// `GET /api/party/<id>` — the landing card. `None` when the party does not
/// exist, which is the SPA's `missing` phase, not a failure.
pub async fn peek(api: &Api, id: &str) -> Result<Option<PartyState>, CoreError> {
    Guest::peek(api, id).await.map_err(CoreError::from)
}

/// `POST /api/party/<id>/join` — take a seat. The listener id it answers
/// authorises the guest's own `leave` and nothing else.
pub async fn take_seat(api: &Api, id: &str, name: &str) -> Result<String, ApiError> {
    Guest::join(api, id, name).await
}
