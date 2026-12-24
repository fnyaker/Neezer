//! Whose data rests on this device: the saved queue and every choice kept
//! under a shared `kv` key (the web's `lib/account.js`).
//!
//! - A session that EXPIRED is not the person leaving: what plays stops, the
//!   saved copy stays, unread by anybody, and the same account finds it again.
//! - « Déconnexion », another account signing in or another server purges it,
//!   in memory too, BEFORE the person changes for the shell.
//! - An install from before this rule holds a queue with no name on it: it is
//!   the person's kept on the device (`session.me`), or the one whose session
//!   `/api/me` confirms. A fresh sign-in never claims it.
//! - A loan (`me.remote`) borrows a friend's session: nobody's data moves.
//!
//! What is keyed by the account already (the history, the recent searches, the
//! episodes' positions, the offline lists) needs none of this.

use std::sync::{Arc, Weak};

use nz_model::Me;

use super::Core;

/// The account whose data rests on the device: its server, then its id.
const KEY_RESTING: &str = "account.last";

/// The person's own choices under a key every account shares
/// (`account.js#SHARED_PERSONAL`). The saved queue goes with them.
const PERSONAL: &[&str] = &[
    "actions.last-playlist",
    "actions.last-playlist.at",
    crate::home::prefs::KEY_ENERGY,
    crate::home::prefs::KEY_STYLES,
    crate::home::prefs::KEY_LEVEL,
    crate::home::prefs::KEY_SESSION,
    crate::nowplaying::speed::SHARED[0],
    crate::nowplaying::speed::SHARED[1],
    crate::party::store::NAME_KEY,
    crate::party::store::PEEK_KEY,
];

/// How an account stops being the one of what plays.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Left {
    /// The session ended by itself: saved for the same person.
    Expired,
    /// « Déconnexion », or another server.
    SignedOut,
    /// Another account signs in.
    Replaced,
}

/// Who holds the account's data in memory: the player. Called with none of the
/// core's locks held.
pub(crate) trait AccountSink: Send + Sync {
    /// The person's queue leaves the memory. Returns once nothing of it can
    /// reach the disk any more.
    fn account_left(&self, how: Left);
    /// `account` is signed in: its saved queue may come back.
    fn account_is(&self, account: &str);
}

impl Core {
    /// The signed-in account, by its server and its id. `None` signed out, and
    /// on a loan.
    pub(crate) fn account(&self) -> Option<String> {
        self.account_of(self.me().as_ref()?)
    }

    fn account_of(&self, me: &Me) -> Option<String> {
        let id = me.user.id.as_str();
        let origin = self.origin()?;
        (me.remote.is_none() && !id.is_empty()).then(|| named(&origin.as_str(), id))
    }

    fn resting(&self) -> Option<String> {
        self.cache().kv().get(KEY_RESTING)
    }

    /// The saved queue, when it is the signed-in person's. **The one door**:
    /// the player, « Reprendre » and the Flow all read it here.
    pub(crate) fn saved_queue(&self) -> Option<nz_cache::QueueSnapshot<nz_player::Entry>> {
        let account = self.account()?;
        (self.resting()? == account)
            .then(|| self.cache().queue().load().ok().flatten())
            .flatten()
    }

    /// Joins the ones told of an account change, in place of the shell's events:
    /// those come after, and a screen already draws from them.
    pub(crate) fn watch_account(&self, sink: Weak<dyn AccountSink>) {
        let mut sinks = self.accounts.lock().unwrap_or_else(|err| err.into_inner());
        sinks.retain(|sink| sink.strong_count() > 0);
        sinks.push(sink);
    }

    fn account_sinks(&self) -> Vec<Arc<dyn AccountSink>> {
        let sinks = self.accounts.lock().unwrap_or_else(|err| err.into_inner());
        sinks.iter().filter_map(Weak::upgrade).collect()
    }

    /// The session this launch FOUND is this person's: what rests here with no
    /// name on it (an install from before the rule) is theirs.
    pub(super) fn claim_unnamed(&self, me: &Me) {
        if let Some(origin) = self.origin() {
            self.claim_unnamed_at_launch(&origin.as_str(), me);
        }
    }

    /// The same, from the person the last launch kept, whatever became of
    /// their cookie since. Read before any session is.
    pub(super) fn claim_unnamed_at_launch(&self, origin: &str, me: &Me) {
        let id = me.user.id.as_str();
        if me.remote.is_none() && !id.is_empty() && self.resting().is_none() {
            crate::nowplaying::speed::adopt(self, id);
            self.name_resting(&named(origin, id));
        }
    }

    fn name_resting(&self, account: &str) {
        if let Err(error) = self.cache().kv().set(KEY_RESTING, &account) {
            tracing::warn!(%error, "the account of this device's data was not written");
        }
    }

    /// `me` is about to be the person: whatever rests here is theirs, or goes.
    pub(super) fn account_enters(&self, me: &Me) {
        let Some(account) = self.account_of(me) else {
            // A loan begins: the person's own queue waits for them. What plays
            // during the loan is not touched by its next `/me`.
            if self.me().is_none_or(|now| now.remote.is_none()) {
                self.account_leaves(Left::Expired);
            }
            return;
        };
        if self.resting().as_deref() == Some(account.as_str()) {
            return;
        }
        self.account_leaves(Left::Replaced);
        self.name_resting(&account);
    }

    pub(super) fn account_entered(&self, account: &str) {
        for sink in self.account_sinks() {
            sink.account_is(account);
        }
    }

    /// The memory first, then the disk: a save on its way would land behind the
    /// purge.
    pub(super) fn account_leaves(&self, how: Left) {
        crate::playlist::forget_pages(self);
        for sink in self.account_sinks() {
            sink.account_left(how);
        }
        if how == Left::Expired {
            return;
        }
        self.lists().forget_unavailable();
        if let Err(error) = self.cache().queue().clear() {
            tracing::warn!(%error, "the saved queue was not purged");
        }
        let kv = self.cache().kv();
        for key in PERSONAL.iter().chain([&KEY_RESTING]) {
            if let Err(error) = kv.delete(key) {
                tracing::warn!(%error, key, "a personal setting was not purged");
            }
        }
    }
}

fn named(origin: &str, id: &str) -> String {
    format!("{origin} {id}")
}
