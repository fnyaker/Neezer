//! `NzError` — the ONE error the app's screens ever see, and its French
//! sentence (docs/agents/mobile.md, "The FFI boundary"). Owned by **MB2**.
//!
//! Every variant becomes a `nzErrorText(...)` the UI can show as is: a cause,
//! never a protocol code (rule 3). Cells the person cannot act on (`Provider`,
//! `Server`) still carry their status, but only for the diagnostic log.

use std::fmt;

/// The failure of any call across the boundary.
///
/// The variants are the ones the overlap of `nz-api`'s errors, the session and
/// the stream makes: a screen never invents a fourth spelling of "hors ligne".
#[derive(uniffi::Error, Debug, Clone)]
pub enum NzError {
    /// No usable network at all — `ConnectivityManager` already said so, so no
    /// request was even attempted.
    Offline,
    /// The request exceeded its own deadline (4/12/15 s, `lib/api.js#req`).
    Timeout,
    /// The session is gone (a `401`): `SessionListener::on_session_ended` also
    /// fired, so the shell goes back to the login screen.
    Session,
    /// The server stopped serving this remote/party session. `restored` says
    /// whether local playback took over by itself.
    RemoteEnded { restored: bool },
    /// The server is not ready yet (a `503` with a `Retry-After`): the UI may
    /// offer to wait exactly that long.
    NotReady { retry_after_s: u32 },
    /// The server's transcription queue is full: a refusal the screen shows with
    /// its own countdown, never a wait the app sits through ([`NotReady`](Self::NotReady)
    /// is). `retry_after_s` is 0 when the server did not say.
    QueueFull { retry_after_s: u32 },
    /// The server refused the change because someone else changed the same
    /// thing (the `409`s: playlist revision, role). `detail` is the server's own
    /// sentence, empty when it had none.
    ///
    /// The field is `detail` and NOT `message`, and that is not a taste: UniFFI
    /// generates one Kotlin subclass per variant, and a property called
    /// `message` collides with `Throwable.message` — the generated file does not
    /// compile ("'message' hides member of supertype 'Throwable'"). Measured on
    /// this machine before the first lot.
    ///
    /// `job` is the one already at work (a deletion of the same person's, from
    /// another device), when the server names it: follow it, then ask again.
    Conflict { detail: String, job: Option<String> },
    /// A provider (Deezer, YouTube) refused or failed. Never a verdict about a
    /// track (CLAUDE.md).
    Provider {
        status: u16,
        code: Option<String>,
        detail: String,
    },
    /// Our own server answered an error status.
    Server { status: u16, detail: String },
    /// The TLS chain was refused, or the pinned leaf is not the one presented.
    /// `sha256` is the leaf actually seen, colon-separated hex.
    Certificate { sha256: String, changed: bool },
    /// The server predates the feature (rule 7): say which, and hide the entry
    /// rather than failing every time.
    Unsupported { feature: String },
    /// The caller passed something the server would refuse anyway.
    Invalid { detail: String },
    /// A bug, or something the app could not classify. Logged with its cause.
    Internal { detail: String },
}

impl fmt::Display for NzError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&nz_error_text(self))
    }
}

impl std::error::Error for NzError {}

/// `nz-core`'s failure, read the way the boundary spells it.
///
/// The variants line up one for one on purpose: the core decides WHAT failed
/// (`Offline` is the radio being down, `Session` a `401`), and this table is
/// the only place the two enums touch. A new core variant is a compile error
/// here, not a silently generic "erreur interne".
impl From<nz_core::core::CoreError> for NzError {
    fn from(error: nz_core::core::CoreError) -> Self {
        use nz_core::core::CoreError as Core;
        match error {
            Core::Offline => NzError::Offline,
            Core::Timeout => NzError::Timeout,
            Core::Session => NzError::Session,
            Core::RemoteEnded { restored } => NzError::RemoteEnded { restored },
            Core::NotReady { retry_after_s } => NzError::NotReady { retry_after_s },
            Core::QueueFull { retry_after_s } => NzError::QueueFull { retry_after_s },
            Core::Conflict { detail, job } => NzError::Conflict { detail, job },
            Core::Provider {
                status,
                code,
                detail,
            } => NzError::Provider {
                status,
                code,
                detail,
            },
            Core::Server { status, detail } => NzError::Server { status, detail },
            Core::Certificate { sha256, changed } => NzError::Certificate { sha256, changed },
            Core::Unsupported { feature } => NzError::Unsupported { feature },
            Core::Invalid { detail } => NzError::Invalid { detail },
            Core::Internal { detail } => NzError::Internal { detail },
        }
    }
}

/// The French sentence a screen shows for `e` (`ApiError::cause_fr`'s register:
/// what happened, in the person's words, never a code).
#[uniffi::export]
pub fn nz_error_text(e: &NzError) -> String {
    match e {
        NzError::Offline => "Hors ligne".into(),
        NzError::Timeout => "Le serveur ne répond pas".into(),
        NzError::Session => "Session expirée, reconnecte-toi".into(),
        NzError::RemoteEnded { restored: true } => {
            "La lecture à distance est terminée, la lecture locale a repris".into()
        }
        NzError::RemoteEnded { restored: false } => "La lecture à distance est terminée".into(),
        NzError::NotReady { retry_after_s } => format!(
            "Le serveur se prépare, réessaie dans {} s",
            (*retry_after_s).max(1)
        ),
        NzError::QueueFull { retry_after_s: 0 } => "La file de transcription est pleine".into(),
        NzError::QueueFull { retry_after_s } => {
            format!("La file de transcription est pleine. Réessaie dans {retry_after_s} s.")
        }
        NzError::Conflict { detail, .. } => {
            if detail.is_empty() {
                "Quelqu'un d'autre a modifié la même chose".into()
            } else {
                detail.clone()
            }
        }
        NzError::Provider {
            status,
            code,
            detail,
        } => match code {
            Some(code) if !code.is_empty() => format!("Deezer : {} ({})", detail, code),
            _ => format!("Deezer : {} ({})", detail, status),
        },
        NzError::Server { status, detail } => {
            if detail.is_empty() {
                format!("Le serveur a répondu {}", status)
            } else {
                format!("Le serveur a répondu {} : {}", status, detail)
            }
        }
        NzError::Certificate { changed: true, .. } => "Le certificat du serveur a changé".into(),
        NzError::Certificate { changed: false, .. } => {
            "Le certificat du serveur n'est pas accepté".into()
        }
        NzError::Unsupported { feature } => unsupported_text(feature),
        NzError::Invalid { detail } => {
            if detail.is_empty() {
                "Demande invalide".into()
            } else {
                detail.clone()
            }
        }
        NzError::Internal { detail } => format!("Erreur interne : {}", detail),
    }
}

/// The sentence of an `Unsupported`. Only a feature the SERVER lacks (a `404`
/// on its route) says the server is old. The app's own services that are not
/// bound yet (`party:attach`, `remote:attach`, `remote:loan`) and a setting
/// this build does not know (`setting:<key>`) used to read « Le serveur est trop
/// ancien pour cette fonction (remote:attach) » on an up-to-date server
/// (reported).
fn unsupported_text(feature: &str) -> String {
    if feature.ends_with(":attach") || feature.ends_with(":loan") {
        return "Cette fonction démarre encore sur l'appareil, réessaie dans un instant".into();
    }
    if let Some(key) = feature.strip_prefix("setting:") {
        return format!("Réglage inconnu de cette version de l'app ({key})");
    }
    if feature.is_empty() {
        return "Ce serveur ne propose pas cette fonction : mets-le à jour".into();
    }
    format!("Ce serveur ne propose pas {feature} : mets-le à jour")
}

#[cfg(test)]
mod tests {
    use super::*;

    /// An app service that is not bound yet is never blamed on the server.
    #[test]
    fn an_unbound_service_is_not_an_old_server() {
        for feature in ["remote:attach", "remote:loan", "party:attach"] {
            let text = unsupported_text(feature);
            assert!(!text.contains("serveur"), "{feature}: {text}");
            assert!(!text.contains(feature), "no identifier on screen: {text}");
        }
        assert!(unsupported_text("les stations").contains("serveur"));
    }

    /// Every variant has a sentence, and no sentence is a bare code: this is
    /// what `LoadFailed` shows (rule 3).
    #[test]
    fn every_variant_has_a_french_sentence() {
        let all = [
            NzError::Offline,
            NzError::Timeout,
            NzError::Session,
            NzError::RemoteEnded { restored: true },
            NzError::RemoteEnded { restored: false },
            NzError::NotReady { retry_after_s: 0 },
            NzError::QueueFull { retry_after_s: 0 },
            NzError::QueueFull { retry_after_s: 60 },
            NzError::Conflict {
                detail: String::new(),
                job: None,
            },
            NzError::Provider {
                status: 500,
                code: Some("DATA_ERROR".into()),
                detail: "indisponible".into(),
            },
            NzError::Server {
                status: 502,
                detail: String::new(),
            },
            NzError::Certificate {
                sha256: "ab:cd".into(),
                changed: true,
            },
            NzError::Certificate {
                sha256: "ab:cd".into(),
                changed: false,
            },
            NzError::Unsupported {
                feature: "mb0".into(),
            },
            NzError::Invalid {
                detail: String::new(),
            },
            NzError::Internal {
                detail: "rien".into(),
            },
        ];
        for e in all {
            let text = nz_error_text(&e);
            assert!(!text.trim().is_empty(), "{e:?} has no sentence");
            assert!(
                text.chars().any(|c| c.is_alphabetic()),
                "{e:?} reads like a code: {text}"
            );
        }
        assert_eq!(nz_error_text(&NzError::Offline), "Hors ligne");
        assert!(nz_error_text(&NzError::NotReady { retry_after_s: 0 }).contains("1 s"));
    }

    /// The job a deletion is behind crosses: the screen follows it.
    #[test]
    fn a_conflict_crosses_with_its_job() {
        let crossed = NzError::from(nz_core::core::CoreError::Conflict {
            detail: "a deletion is already running".into(),
            job: Some("4f1c".into()),
        });
        assert!(
            matches!(&crossed, NzError::Conflict { job: Some(job), .. } if job == "4f1c"),
            "{crossed:?}"
        );
    }

    /// Every core failure crosses with its OWN variant and its own sentence: a
    /// screen must be able to tell "hors ligne" from "pas encore prêt".
    #[test]
    fn every_core_failure_crosses_as_its_own_variant() {
        use nz_core::core::CoreError as Core;
        let all = [
            Core::Offline,
            Core::Timeout,
            Core::Session,
            Core::RemoteEnded { restored: true },
            Core::NotReady { retry_after_s: 30 },
            Core::QueueFull { retry_after_s: 60 },
            Core::Conflict {
                detail: "version".into(),
                job: None,
            },
            Core::Provider {
                status: 502,
                code: Some("DATA_ERROR".into()),
                detail: "Deezer a refusé".into(),
            },
            Core::Server {
                status: 500,
                detail: "boum".into(),
            },
            Core::Certificate {
                sha256: "ab:cd".into(),
                changed: true,
            },
            Core::Unsupported {
                feature: "mb4".into(),
            },
            Core::Invalid {
                detail: "Adresse refusée".into(),
            },
            Core::Internal {
                detail: "disque plein".into(),
            },
        ];
        let mut tags = std::collections::BTreeSet::new();
        for error in all {
            let ffi = NzError::from(error);
            let text = nz_error_text(&ffi);
            assert!(!text.trim().is_empty(), "{ffi:?}");
            assert!(text.chars().any(|c| c.is_alphabetic()), "{ffi:?}: {text}");
            tags.insert(
                format!("{ffi:?}")
                    .split(['{', ' ', '('])
                    .next()
                    .unwrap_or("")
                    .to_owned(),
            );
        }
        assert_eq!(
            tags.len(),
            13,
            "no two failures collapsed into one: {tags:?}"
        );
    }
}
