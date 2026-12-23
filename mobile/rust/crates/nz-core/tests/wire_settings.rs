//! **Réglages and the account: the phone sends what the web sends.** Each test
//! runs the core calls the Kotlin model makes for one action
//! (`mobile/android/feature/settings/.../SettingsModel.kt`,
//! `feature/admin/.../AdminModel.kt`, cited by function), against the real
//! server, and asserts the server's own log equals the web app's recording of
//! the same action (`webapp/test/wire/contracts/settings/*.json`, made by
//! `webapp/test/wire/run.mjs` from the real SPA, actions in
//! `webapp/test/wire/actions/settings.mjs`). Inventory:
//! `docs/parity/07-settings-account.md` (the row numbers below).
//!
//! The seed is the recorder's: `--seed-provider-account` links « Banque
//! essentielle » (Deezer, the default account, no secret) to bench, an
//! administrator. Deezer is off on the bench, so an import ends at once with
//! `reason: "auth"` — the end a follow-up read sees.
//!
//! Every test starts where the recorder starts: signed in, the SPA's boot read
//! of the provider's verdict done (`lib/deezerhealth.js#initDeezerHealth`, the
//! `GET /deezer/status` every signed-in web session sends at boot: the phone
//! has no such watch yet — docs/parity/07 row 13 — so the setup stands in for
//! it, and the `If-None-Match` of the next read is the same on both halves).

mod common;

use std::path::PathBuf;
use std::time::Duration;

use common::Bench;
use nz_core::core::Core;

/// `SettingsModel.IMPORT_POLL_MS`: « Importer maintenant » is followed by ONE
/// read one cadence later whatever the answer said (`MyAccounts.svelte`'s
/// `schedule(true)`, `pollImports(force = true)`). The model's timer, reproduced.
const IMPORT_POLL: Duration = Duration::from_millis(1500);

/// A device signed in as bench, past the web's boot read of the verdict.
async fn signed_in(bench: &Bench) -> (Core, PathBuf) {
    let (core, dir) = bench.device("bench", "settings").await;
    core.deezer_status(false)
        .await
        .expect("the boot's verdict (the web's health watch)");
    (core, dir)
}

/// `SettingsModel.loadSources` for an administrator's session: the three cards'
/// reads and `admin()`'s two (`serverSettings`, `deezerStatus(false)`), all
/// started together.
async fn open_sources(core: &Core) {
    let (sources, accounts, access, server, status) = tokio::join!(
        core.settings_sources(),
        core.settings_accounts(),
        core.settings_access(),
        core.settings_server(),
        core.deezer_status(false),
    );
    sources.expect("/sources");
    accounts.expect("/me/accounts");
    let access = access.expect("/access");
    assert!(access.admin, "bench is the administrator");
    server.expect("/settings");
    status.expect("/deezer/status");
}

/// The seed's linked account (`ids.account.id`).
fn account(bench: &Bench) -> String {
    bench.ids["account"]["id"]
        .as_str()
        .unwrap_or_else(|| panic!("no provider account in the seed: {}", bench.ids))
        .to_owned()
}

/// `SettingsModel.createGroup`: `service.createGroup` then `service.access()`.
async fn create_group(core: &Core, name: &str) -> String {
    let made = core.create_group(name).await.expect("the group");
    core.settings_access().await.expect("the access, read back");
    made["id"]
        .as_str()
        .unwrap_or_else(|| panic!("no id in {made}"))
        .to_owned()
}

fn done(core: Core, dir: PathBuf) {
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}

fn bench() -> Bench {
    Bench::start(&["--seed-provider-account"])
}

/// [16, 17, 19, 27] Réglages → Sources, as the administrator: five reads, the
/// set the SPA fires in one tick.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn opening_sources_sends_what_the_web_sends() {
    let bench = bench();
    let (core, dir) = signed_in(&bench).await;

    let mark = bench.wire_mark();
    open_sources(&core).await;
    bench.assert_wire(mark, "settings/sources-open");
    done(core, dir);
}

/// [20] « Aucune »: `SettingsModel.chooseDefault(null)` → ONE
/// `PUT /me/accounts/default {account: null}`, whose answer is the list.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn choosing_no_default_sends_what_the_web_sends() {
    let bench = bench();
    let (core, dir) = signed_in(&bench).await;
    open_sources(&core).await;

    let mark = bench.wire_mark();
    let accounts = core.set_default_account(None).await.expect("no default");
    bench.assert_wire(mark, "settings/accounts-default");
    assert_eq!(
        accounts.default, None,
        "the answer is the server's new state"
    );
    assert!(
        accounts.accounts.iter().all(|a| !a.default),
        "no account is the default any more"
    );
    let wire = bench.wire_since(mark, 1);
    assert_eq!(wire[0].b, serde_json::json!(["account"]));
    done(core, dir);
}

/// [21] « Albums »: `SettingsModel.toggleAccountAuto` → ONE
/// `PUT /me/accounts/<id> {auto: {albums: true}}`, the answer's row merged.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_auto_switch_sends_what_the_web_sends() {
    let bench = bench();
    let (core, dir) = signed_in(&bench).await;
    open_sources(&core).await;
    let id = account(&bench);

    let mark = bench.wire_mark();
    let accounts = core
        .set_account_auto(&id, vec!["albums".to_owned()], true)
        .await
        .expect("the switch");
    bench.assert_wire(mark, "settings/accounts-auto");
    let row = accounts
        .accounts
        .iter()
        .find(|a| a.id == id)
        .expect("the account is still listed");
    assert_eq!(
        row.auto.get("albums"),
        Some(&serde_json::Value::Bool(true)),
        "the server's row, merged into the kept list"
    );
    assert_eq!(
        row.auto.get("artists"),
        Some(&serde_json::Value::Bool(true)),
        "the other kinds kept their value"
    );
    done(core, dir);
}

/// [22] « Importer maintenant »: `SettingsModel.importNow` →
/// `POST /me/accounts/<id>/import {}` (no `kinds`), then ONE read 1.5 s later.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn importing_now_sends_what_the_web_sends() {
    let bench = bench();
    let (core, dir) = signed_in(&bench).await;
    open_sources(&core).await;
    let id = account(&bench);

    let mark = bench.wire_mark();
    // `service.importAccount(account.id, emptyList())`: the FFI turns the empty
    // list into `None`, the body into `{}`.
    let started = core.import_account(&id, None).await.expect("started");
    assert!(
        started.accounts.iter().any(|a| a.id == id),
        "the import's own row, merged into the kept list"
    );
    tokio::time::sleep(IMPORT_POLL).await;
    let followed = core.settings_accounts().await.expect("the follow-up");
    bench.assert_wire(mark, "settings/accounts-import");
    let wire = bench.wire_since(mark, 2);
    assert_eq!(
        wire[0].b,
        serde_json::json!([]),
        "no `kinds`: the server's own"
    );
    let row = followed
        .accounts
        .iter()
        .find(|a| a.id == id)
        .expect("listed");
    assert!(row.running.is_none(), "the follow-up sees the end");
    assert_eq!(
        row.last.as_ref().and_then(|last| last["reason"].as_str()),
        Some("auth"),
        "and its cause"
    );
    done(core, dir);
}

/// [22] An import that ended with something new: `SettingsModel.follow` →
/// `Core::import_landed`: the hearts at once, the playlists 600 ms later. The
/// old phone asked nothing: what came in showed at the next launch.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn an_import_that_landed_reads_what_the_web_reads() {
    let bench = bench();
    let (core, dir) = signed_in(&bench).await;
    open_sources(&core).await;

    let mark = bench.wire_mark();
    core.import_landed().await;
    bench.assert_wire(mark, "settings/accounts-import-landed");
    done(core, dir);
}

/// [24] « Délier » → « Délier ? »: `SettingsModel.unlinkAccount` →
/// `DELETE /me/accounts/<id>` (no body), then `GET /me/accounts`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn unlinking_sends_what_the_web_sends() {
    let bench = bench();
    let (core, dir) = signed_in(&bench).await;
    open_sources(&core).await;
    let id = account(&bench);

    let mark = bench.wire_mark();
    let accounts = core.unlink_account(&id).await.expect("unlinked");
    bench.assert_wire(mark, "settings/accounts-unlink");
    assert!(accounts.accounts.iter().all(|a| a.id != id), "gone");
    done(core, dir);
}

/// [29] « Nouveau groupe »: `SettingsModel.createGroup` →
/// `POST /groups {name, members: []}`, then `GET /access`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_new_group_sends_what_the_web_sends() {
    let bench = bench();
    let (core, dir) = signed_in(&bench).await;
    open_sources(&core).await;

    let mark = bench.wire_mark();
    let id = create_group(&core, "Famille").await;
    bench.assert_wire(mark, "settings/group-create");
    let access = core.cached_settings_access().expect("kept");
    assert!(access.groups.iter().any(|g| g.id == id.as_str()));
    done(core, dir);
}

/// [30] A member's chip: `SettingsModel.toggleGroupMember` → ONE
/// `PUT /groups/<id> {members}`, the answer's members drawn.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_member_chip_sends_what_the_web_sends() {
    let bench = bench();
    let (core, dir) = signed_in(&bench).await;
    open_sources(&core).await;
    let group = create_group(&core, "Famille").await;
    let me = core.cached_settings_access().expect("kept").me.to_string();

    let mark = bench.wire_mark();
    let members = core
        .set_group_members(&group, vec![me.clone()])
        .await
        .expect("in");
    bench.assert_wire(mark, "settings/group-member");
    assert_eq!(
        members.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(),
        [me.as_str()]
    );
    done(core, dir);
}

/// [31] The bin → « Supprimer ? »: `SettingsModel.deleteGroup` →
/// `DELETE /groups/<id>` (no body), then `GET /access`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn deleting_a_group_sends_what_the_web_sends() {
    let bench = bench();
    let (core, dir) = signed_in(&bench).await;
    open_sources(&core).await;
    let group = create_group(&core, "Famille").await;

    let mark = bench.wire_mark();
    core.delete_group(&group).await.expect("deleted");
    let access = core.settings_access().await.expect("read back");
    bench.assert_wire(mark, "settings/group-delete");
    assert!(access.groups.iter().all(|g| g.id != group.as_str()));
    done(core, dir);
}

/// [38, 43] Réglages → Compte: `SettingsModel.open("account")` →
/// `loadServices` and `loadSharedLinks`, together.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn opening_the_account_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = signed_in(&bench).await;

    let mark = bench.wire_mark();
    let (services, links) = tokio::join!(core.settings_services(), core.shared_links());
    services.expect("/services");
    links.expect("/track-shares");
    bench.assert_wire(mark, "settings/account-open");
    done(core, dir);
}

/// [42] The server's Spotify application: `SettingsModel.saveSpotifyApp` →
/// `PUT /services/spotify/app {client_id}`, then `GET /services`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_spotify_app_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = signed_in(&bench).await;
    let (services, links) = tokio::join!(core.settings_services(), core.shared_links());
    services.expect("/services");
    links.expect("/track-shares");

    let mark = bench.wire_mark();
    let services = core
        .set_spotify_app("0123456789abcdef0123456789abcdef")
        .await
        .expect("saved");
    bench.assert_wire(mark, "settings/spotify-app");
    let spotify = services
        .services
        .iter()
        .find(|s| s.id == "spotify")
        .expect("listed");
    assert_eq!(
        spotify.client_id.as_deref(),
        Some("0123456789abcdef0123456789abcdef")
    );
    done(core, dir);
}

/// [4] « Déconnexion »: `Core::logout` → ONE `POST /logout` (no body). No LAN
/// identity was enrolled on this device, so nothing is revoked first.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn signing_out_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = signed_in(&bench).await;
    let (services, links) = tokio::join!(core.settings_services(), core.shared_links());
    services.expect("/services");
    links.expect("/track-shares");

    let mark = bench.wire_mark();
    core.logout().await.expect("signed out");
    bench.assert_wire(mark, "settings/logout");
    assert!(core.me().is_none(), "nobody is signed in any more");
    done(core, dir);
}

/// [36] Réglages → Serveur → « Quota d'upload »: `AdminModel.saveQuota` →
/// ONE `POST /settings {upload_quota_gb}`, whose answer is the card.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_upload_quota_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = signed_in(&bench).await;
    core.admin_server_card().await.expect("the card");

    let mark = bench.wire_mark();
    let card = core.admin_save_quota(7.0).await.expect("saved");
    bench.assert_wire(mark, "settings/server-quota");
    assert_eq!(card.upload_quota_gb, 7.0, "the POST's own answer");
    done(core, dir);
}

/// `settings.mjs`'s `admin` seed: three members plus `membre`,
/// `desactive_moi`, `supprime_moi`, and two pending invitations.
fn admin_bench() -> Bench {
    Bench::start(&["--admin-users", "3", "--admin-invites", "2"])
}

/// `AdminCopy.PAGE_SIZE`, the SPA's `PAGE_SIZE`.
const USERS_PAGE: u32 = 25;

/// `AdminModel.loadUsers`: the first page, THEN the pending invitations (the
/// invitations' `fresh` waits for the page, `AdminUsers.svelte#loadFirst`).
async fn open_users(core: &Core) -> nz_core::admin::UsersPageView {
    let page = core
        .admin_users("", None, USERS_PAGE)
        .await
        .expect("the first page");
    core.admin_invites(Some("pending"))
        .await
        .expect("the pending invitations");
    page
}

/// [61a] Réglages → Utilisateurs: `GET /admin/users?limit=25`, then
/// `GET /admin/invites?state=pending&limit=200` — in that order.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn opening_users_sends_what_the_web_sends() {
    let bench = admin_bench();
    let (core, dir) = signed_in(&bench).await;

    let mark = bench.wire_mark();
    let page = open_users(&core).await;
    bench.assert_wire(mark, "settings/users-open");
    assert!(page.users.iter().any(|u| u.name == "desactive_moi"));
    done(core, dir);
}

/// [63] « Inviter quelqu'un » → « Créer le lien »: `AdminModel.createInvite`
/// with no note and the default lifetime → ONE `POST /admin/invites
/// {expires_in}` (`note` left out), nothing re-read.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_new_invitation_sends_what_the_web_sends() {
    let bench = admin_bench();
    let (core, dir) = signed_in(&bench).await;
    open_users(&core).await;

    let mark = bench.wire_mark();
    // `InviteSheet.svelte`'s DEFAULT_TTL and `AdminCopy.INVITE_DEFAULT_TTL`: 7 days.
    let issued = core
        .admin_create_invite(None, 604_800)
        .await
        .expect("the link");
    bench.assert_wire(mark, "settings/invite-create");
    assert!(!issued.token.is_empty(), "the token comes back once");
    done(core, dir);
}

/// [62] `desactive_moi` → « Désactiver le compte » → confirmed:
/// `AdminModel.setDisabled` → ONE `PATCH /admin/users/<id> {disabled: true}`.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn disabling_an_account_sends_what_the_web_sends() {
    let bench = admin_bench();
    let (core, dir) = signed_in(&bench).await;
    let page = open_users(&core).await;
    let target = page
        .users
        .iter()
        .find(|u| u.name == "desactive_moi")
        .expect("the seed's row")
        .id
        .clone();

    let mark = bench.wire_mark();
    let row = core
        .admin_set_disabled(&target, true)
        .await
        .expect("disabled");
    bench.assert_wire(mark, "settings/user-disable");
    assert!(row.disabled, "the server's row");
    done(core, dir);
}

/// `AdminModel.loadServer`'s rule and transcription cards, read before the
/// gesture (the SPA's Serveur page painted them in its setup).
async fn on_the_server_page(core: &Core) -> nz_core::admin::RulesView {
    core.admin_server_card().await.expect("the server card");
    core.admin_transcribe(false)
        .await
        .expect("the transcription card");
    core.admin_rules().await.expect("the rules")
}

/// [53] « Lire les chapitres à l'archivage »: `AdminModel.saveRule("chapters",
/// …)` → ONE `POST /archive/rules {chapters}`; the answer's `rules` merged
/// into the card read before (the vocabulary kept), nothing re-read.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_archive_rule_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = signed_in(&bench).await;
    let before = on_the_server_page(&core).await;
    let next = !before.rules.chapters;

    let mark = bench.wire_mark();
    let after = core
        .admin_save_rule("chapters", if next { "true" } else { "false" })
        .await
        .expect("saved");
    bench.assert_wire(mark, "settings/server-rule");
    assert_eq!(after.rules.chapters, next, "the server's own answer");
    assert_eq!(
        after.cleanup_orders, before.cleanup_orders,
        "the vocabulary read before is kept"
    );
    assert!(!after.events.is_empty(), "and the event switches");
    done(core, dir);
}

/// [58] Transcription → « 60 min »: `AdminModel.saveTranscribe("max_minutes",
/// "60")` → ONE `PUT /transcribe/settings {max_minutes}`, whose answer is the card.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_transcription_field_sends_what_the_web_sends() {
    let bench = Bench::start(&[]);
    let (core, dir) = signed_in(&bench).await;
    on_the_server_page(&core).await;

    let mark = bench.wire_mark();
    let card = core
        .admin_save_transcribe("max_minutes", "60")
        .await
        .expect("saved");
    bench.assert_wire(mark, "settings/transcribe-save");
    assert_eq!(card.max_minutes, 60, "the PUT's own answer");
    done(core, dir);
}

/// [23] Any other source's account: `SettingsModel.linkSource` → ONE
/// `POST /me/accounts/source/<id> {secret}`, then the list. A refusal says the
/// source's own words, and the credential is nowhere on the device.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn linking_a_source_sends_what_the_web_sends_and_keeps_no_credential() {
    let bench = Bench::start(&["--seed-provider-account", "--seed-linkable-source"]);
    let (core, dir) = signed_in(&bench).await;
    open_sources(&core).await;
    let kept = core.cached_settings_accounts().expect("the list");
    let source = kept.linkable.first().expect("a source to link");
    assert_eq!(
        (source.name.as_str(), source.label.as_str()),
        ("Shelf", "Jeton")
    );

    let wrong = "a-credential-the-source-refuses";
    let refused = core.link_source_account(&source.id, wrong).await;
    let refused = refused.expect_err("refused");
    let said = format!("{refused} {refused:?}");
    assert!(said.contains("Shelf refuse cet identifiant"), "{said}");
    assert!(!said.contains(wrong), "{said}");

    // The one `neezer/providers/fake.py` accepts; the bench does not publish it.
    let secret = "fake-token";
    let mark = bench.wire_mark();
    let accounts = core
        .link_source_account(&source.id, &format!(" {secret} "))
        .await
        .expect("linked");
    bench.assert_wire(mark, "settings/accounts-link-source");
    assert!(accounts.linkable.is_empty(), "linked: no longer offered");
    let row = accounts.accounts.iter().find(|a| a.provider == "shelf");
    assert_eq!(row.map(|a| a.name.as_str()), Some("Shelf"));

    // The files themselves: the queue, the cache, the settings and any log.
    let mut seen = 0;
    let mut folders = vec![dir.clone()];
    while let Some(folder) = folders.pop() {
        for entry in std::fs::read_dir(folder).expect("the device").flatten() {
            let path = entry.path();
            if path.is_dir() {
                folders.push(path);
            } else if let Ok(bytes) = std::fs::read(&path) {
                seen += 1;
                for secret in [secret, wrong] {
                    let found = bytes.windows(secret.len()).any(|w| w == secret.as_bytes());
                    assert!(!found, "the credential is in {}", path.display());
                }
            }
        }
    }
    assert!(seen > 0, "nothing was looked at");
    done(core, dir);
}
