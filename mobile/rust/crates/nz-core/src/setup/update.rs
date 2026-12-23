//! The app's own update, fetched from ITS server (lot MB4; `Updater.kt` and
//! `android.md`'s *Updating itself from the server*).
//!
//! `GET /api/android/native-apk` serves THIS app's APK (the native app,
//! `fr.neezer.mobile`), or answers `202` + `Retry-After` while its one worker
//! fetches the release (a 10 MB download never happens in a request thread).
//!
//! **The native channel is the only one this file may read.** `android.apk` is
//! the WebView app's file, for another package and another key; a server that
//! predates `android.native` makes this app answer "mise à jour indisponible",
//! never fetch the old APK (docs/agents/mobile.md, "Deux apps Android").
//!
//! That `202` body is `{"state":"fetching"}` — a JSON object, not an
//! application — and saving it as an APK is the reported "Le fichier reçu n'est
//! pas une application valide" the first tap after a release used to get.
//!
//! So this file fetches it the only way that can be trusted:
//!
//! - **the transfer is the app's own client**, on the `Bulk` lane: an update is
//!   never what the person just asked for, and rule 1 says it yields (one
//!   transfer, paced at a quarter of a playing stream);
//! - **a body shorter than its own `Content-Length` is refused**, on both ends —
//!   a truncated ZIP is exactly the "preparing / truncated archive" cause;
//! - **a non-APK body is a WAIT, not a failure**: it is recognised (a ZIP starts
//!   with `PK\x03\x04`, the JSON does not) and the fetch retries after the
//!   server's own wait, bounded to three attempts;
//! - **a file already here is not fetched again** while the server still offers
//!   its version: cancelling Android's installer, or a process killed behind it,
//!   costs one `GET /api/version`;
//! - **nothing here decides whether the APK may be installed.** Kotlin's
//!   `Updater.kt` checks package, `versionCode` and signing lineage BEFORE the
//!   installer, so a different signature is a sentence rather than an installer
//!   error (`ApkArchive.kt`, its JVM tests, ported as they are).
//!
//! `nz-api`'s download answer carries no header, so the `Retry-After` of a `202`
//! is not read: the wait is the server's own default for that route
//! (`neezer/webui/androidapk.py`, `APK_WAIT = 5`), which is what it sends while a
//! fetch is in flight. A `202` that keeps answering after three attempts is
//! `NotReady` — the UI shows "le serveur prépare la mise à jour" and offers
//! "Réessayer", never a spinner.

use std::path::{Path, PathBuf};

use crate::core::{Core, CoreError};

/// The APK a real build cannot be smaller than (Android's binary manifest alone
/// is bigger than a truncated file); `ApkArchive.MIN_BYTES` on the Kotlin side.
pub const MIN_APK_BYTES: u64 = 64 * 1024;
/// A release APK is ~10 MB; anything past this is not one (the server's own cap,
/// `androidapk.py`'s `MAX_APK_BYTES`).
pub const MAX_APK_BYTES: u64 = 200 * 1024 * 1024;
/// How long a "the server is preparing it" answer is waited, in seconds — the
/// value `androidapk.py` sends in `Retry-After` while its worker runs.
pub const PREPARING_WAIT_S: u64 = 5;
/// Three attempts of the whole fetch, as the old app did.
const ATTEMPTS: u32 = 3;

/// What landed on the disk, for the installer's `FileProvider` URI.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UpdateFile {
    /// `cacheDir/update/neezer-native.apk`, an absolute path the app owns.
    pub path: PathBuf,
    /// Its length, counted as it arrived.
    pub bytes: u64,
}

/// The version last announced at startup: said once, never again (`kv`).
const KEY_ANNOUNCED: &str = "update.announced";

/// The version and the length of the APK left in the update directory (`kv`).
const KEY_KEPT: &str = "update.kept";

#[derive(serde::Serialize, serde::Deserialize)]
struct Kept {
    version: String,
    bytes: u64,
}

/// `lib/appversion.js#compareVersions`, as « `a` is newer than `b` »: numeric,
/// segment by segment ("1.10.2" over "1.4.0"), a missing one counts 0.
fn is_newer(a: &str, b: &str) -> bool {
    let parts = |version: &str| {
        version
            .split(|c: char| !c.is_ascii_digit())
            .filter(|part| !part.is_empty())
            .map(|part| part.parse::<u64>().unwrap_or(u64::MAX))
            .collect::<Vec<_>>()
    };
    let (mut a, mut b) = (parts(a), parts(b));
    let len = a.len().max(b.len());
    a.resize(len, 0);
    b.resize(len, 0);
    a > b
}

/// The Android ABI this build runs on, spelled as `mobile.yaml` names its
/// splits. `None` (an architecture this app has no split for) asks for the
/// universal APK, which installs anywhere.
fn release_abi() -> Option<&'static str> {
    match std::env::consts::ARCH {
        "aarch64" => Some("arm64-v8a"),
        "arm" => Some("armeabi-v7a"),
        "x86_64" => Some("x86_64"),
        _ => None,
    }
}

impl Core {
    /// What the server publishes for the NATIVE app, if anything.
    ///
    /// One `GET /api/version`, on the `Bulk` lane: an update check is never
    /// what the person just asked for. `Ok(None)` means the server has no
    /// native channel at all (it predates it) — the caller says "mise à jour
    /// indisponible" and stops there.
    pub async fn native_update_version(&self) -> Result<Option<String>, CoreError> {
        let api = self.api()?;
        let body = api.bytes(nz_api::Lane::Bulk, "/version").await?;
        let version: nz_model::Version =
            nz_model::decode::from_slice(&body).map_err(|error| CoreError::Internal {
                detail: format!("version illisible : {error}"),
            })?;
        let Some(native) = version.android.native else {
            return Ok(None);
        };
        if !native.apk {
            return Ok(None);
        }
        Ok(native.version.filter(|value| !value.trim().is_empty()))
    }

    /// The startup notice (`appversion.js#checkAndroidUpdate`), in its own
    /// words: the server's version is newer than this build, and this device was
    /// never told of it. Answering it spends it. One `GET /api/version`, on the
    /// lane that yields.
    pub async fn update_notice(&self) -> Result<Option<String>, CoreError> {
        let Some(version) = self.native_update_version().await? else {
            return Ok(None);
        };
        let installed = &self.config().app_version;
        let kv = self.cache().kv();
        if !is_newer(&version, installed)
            || kv.get::<String>(KEY_ANNOUNCED).as_deref() == Some(version.as_str())
        {
            return Ok(None);
        }
        kv.set(KEY_ANNOUNCED, &version)
            .map_err(|error| CoreError::Internal {
                detail: format!("{KEY_ANNOUNCED} : {error}"),
            })?;
        Ok(Some(format!(
            "Une nouvelle version de l'application Android ({version}) est disponible — \
             vous utilisez la {installed}."
        )))
    }

    /// Fetches the server's NATIVE APK into `destination` (a directory this app
    /// owns, `cacheDir/update`), on the `Bulk` lane, unless the one offered is
    /// there already. `progress` hears each new
    /// whole percent of the APK, never the server's « en préparation » body.
    pub async fn fetch_update(
        &self,
        destination: &Path,
        progress: impl Fn(u32) + Send + Sync,
    ) -> Result<UpdateFile, CoreError> {
        let api = self.api()?;
        // The channel check FIRST: an old server's `/android/apk` is the WebView
        // app, and downloading 10 MB of another package before refusing it is
        // exactly what this check removes. It is also the sentence the person
        // reads, instead of a 404.
        let Some(offered) = self.native_update_version().await? else {
            return Err(CoreError::Invalid {
                detail: "Mise à jour indisponible : ce serveur ne publie pas l'application Android native"
                    .to_owned(),
            });
        };
        std::fs::create_dir_all(destination).map_err(|error| CoreError::Internal {
            detail: format!("{} : {error}", destination.display()),
        })?;
        let path = destination.join("neezer-native.apk");
        if let Some(bytes) = self.kept_update(&path, &offered) {
            progress(100);
            return Ok(UpdateFile { path, bytes });
        }
        let route = match release_abi() {
            Some(abi) => format!("/android/native-apk?abi={abi}"),
            None => "/android/native-apk".to_owned(),
        };
        let mut preparing = 0u32;

        for attempt in 0..ATTEMPTS {
            // One `.part` at a time and no leftovers: the old app cleared the
            // directory before each try, and a stale APK must never be handed
            // to an installer.
            let _ = std::fs::remove_file(&path);
            let cancel = std::sync::atomic::AtomicBool::new(false);
            let mut announced: Option<u64> = None;
            let mut said = None;
            let report = api
                .download_to(
                    nz_api::Lane::Bulk,
                    &route,
                    &path,
                    |written, total| {
                        if total.is_some() {
                            announced = total;
                        }
                        if let Some(total) = total
                            && total >= MIN_APK_BYTES
                        {
                            let percent = (written.min(total) * 100 / total) as u32;
                            if said.replace(percent) != Some(percent) {
                                progress(percent);
                            }
                        }
                    },
                    &cancel,
                )
                .await?;

            if report.bytes > MAX_APK_BYTES {
                let _ = std::fs::remove_file(&path);
                return Err(CoreError::Invalid {
                    detail: "Le fichier annoncé par le serveur est trop volumineux".to_owned(),
                });
            }
            // A body cut short is not a verdict about the update: it is a
            // truncated archive, and the cause says so.
            if let Some(total) = announced
                && total > 0
                && report.bytes != total
            {
                let _ = std::fs::remove_file(&path);
                return Err(CoreError::Invalid {
                    detail: format!(
                        "Téléchargement incomplet ({} octets sur {total})",
                        report.bytes
                    ),
                });
            }

            // Only the HEAD is read (4 KiB covers the archive's magic AND the
            // server's small JSON): never a 200 MB APK in memory for 4 bytes.
            match read_head(&path) {
                Ok(head) if looks_like_apk(&head) && report.bytes >= MIN_APK_BYTES => {
                    let kept = Kept {
                        version: offered,
                        bytes: report.bytes,
                    };
                    if let Err(error) = self.cache().kv().set(KEY_KEPT, &kept) {
                        tracing::debug!(%error, "the update would be fetched again");
                    }
                    return Ok(UpdateFile {
                        path,
                        bytes: report.bytes,
                    });
                }
                Ok(head) => {
                    let _ = std::fs::remove_file(&path);
                    // Only the server's own « not ready » (the 202's JSON) is a
                    // wait. A page, a short archive or anything else is a
                    // verdict on THIS answer, named at once: waiting 3 x 5 s
                    // for a sign-in form would be a false cause.
                    let waiting = report
                        .content_type
                        .as_deref()
                        .is_some_and(|kind| kind.to_ascii_lowercase().contains("json"))
                        || serde_json::from_slice::<serde_json::Value>(&head)
                            .is_ok_and(|value| value.is_object());
                    if !waiting {
                        return Err(CoreError::Invalid {
                            detail: "Le fichier reçu n'est pas une application valide".to_owned(),
                        });
                    }
                    preparing += 1;
                    if attempt + 1 < ATTEMPTS {
                        tokio::time::sleep(std::time::Duration::from_secs(PREPARING_WAIT_S)).await;
                    }
                }
                Err(error) => {
                    let _ = std::fs::remove_file(&path);
                    return Err(CoreError::Internal {
                        detail: format!("{} : {error}", path.display()),
                    });
                }
            }
        }
        if preparing > 0 {
            return Err(CoreError::NotReady {
                retry_after_s: PREPARING_WAIT_S as u32,
            });
        }
        Err(CoreError::Invalid {
            detail: "Le fichier reçu n'est pas une application valide".to_owned(),
        })
    }
}

impl Core {
    /// The length of the APK at `path`, when it is whole and `offered`'s.
    fn kept_update(&self, path: &Path, offered: &str) -> Option<u64> {
        let kept = self.cache().kv().get::<Kept>(KEY_KEPT)?;
        let whole = kept.version == offered
            && std::fs::metadata(path).is_ok_and(|file| file.len() == kept.bytes)
            && read_head(path).is_ok_and(|head| looks_like_apk(&head));
        whole.then_some(kept.bytes)
    }
}

/// The first 4 KiB of a downloaded file.
fn read_head(path: &Path) -> std::io::Result<Vec<u8>> {
    use std::io::Read as _;
    let mut head = Vec::with_capacity(4096);
    std::fs::File::open(path)?
        .take(4096)
        .read_to_end(&mut head)?;
    Ok(head)
}

/// A ZIP carrying Android's BINARY `AndroidManifest.xml` — the check
/// `ApkArchive.looksLikeApk` makes on the JVM, done first here so a JSON body
/// never reaches an installer. The entry itself is Kotlin's to look inside.
fn looks_like_apk(body: &[u8]) -> bool {
    if body.len() as u64 > MAX_APK_BYTES {
        return false;
    }
    let head: &[u8] = &body[..body.len().min(4096)];
    // `PK\x03\x04`: a local file header at offset 0 is what a build produces.
    head.starts_with(b"PK\x03\x04")
}

/// The directory the installer's `FileProvider` serves (`file_paths.xml`'s
/// `update`), for a caller that has the app's cache root.
pub fn update_dir(cache_dir: &Path) -> PathBuf {
    cache_dir.join("update")
}

#[cfg(test)]
mod tests {
    use std::io::{Read as _, Write as _};
    use std::net::TcpListener;
    use std::sync::mpsc::{Receiver, channel};

    use super::*;
    use crate::setup::testing::TempDir;

    /// One answer the test server gives, in the order it is asked for.
    #[derive(Clone)]
    struct Hop {
        status: u16,
        content_type: &'static str,
        body: Vec<u8>,
        /// Cut the connection after this many body bytes: a truncated archive.
        cut_after: Option<usize>,
    }

    fn apk(bytes: usize) -> Hop {
        let mut body = Vec::with_capacity(bytes);
        body.extend_from_slice(b"PK\x03\x04");
        body.resize(bytes, 0x41);
        Hop {
            status: 200,
            content_type: "application/vnd.android.package-archive",
            body,
            cut_after: None,
        }
    }

    fn preparing() -> Hop {
        Hop {
            status: 202,
            content_type: "application/json",
            body: br#"{"state":"fetching"}"#.to_vec(),
            cut_after: None,
        }
    }

    /// `GET /api/version`, which `set_server` reads before `fetch_update` is
    /// asked for anything: the script's first answer in every test.
    fn version() -> Hop {
        Hop {
            status: 200,
            content_type: "application/json",
            body: br#"{"version":"0.1.0","android":{"native":{"version":"1.6.3","apk":true}}}"#
                .to_vec(),
            cut_after: None,
        }
    }

    /// A server that predates the native channel: it publishes the WebView app
    /// (`android.apk`) and nothing under `android.native`.
    fn version_old_server() -> Hop {
        Hop {
            status: 200,
            content_type: "application/json",
            body: br#"{"version":"0.1.0","android":{"version":"1.5.0","apk":true}}"#.to_vec(),
            cut_after: None,
        }
    }

    /// A loopback HTTP server that answers `script` in order and reports what it
    /// saw. `10.0.2.2`-free: nothing leaves the machine and no port is assumed.
    fn server(script: Vec<Hop>) -> (String, Receiver<u64>, std::thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind loopback");
        let base = format!("http://{}", listener.local_addr().expect("its address"));
        let (sender, seen) = channel();
        let handle = std::thread::spawn(move || {
            for hop in script {
                let Ok((mut socket, _)) = listener.accept() else {
                    return;
                };
                let _ = socket.set_read_timeout(Some(std::time::Duration::from_secs(20)));
                let _ = read_head(&mut socket);
                let mut response = format!(
                    "HTTP/1.1 {} X\r\nContent-Type: {}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    hop.status,
                    hop.content_type,
                    hop.body.len()
                )
                .into_bytes();
                let body = match hop.cut_after {
                    Some(at) => &hop.body[..hop.body.len().min(at)],
                    None => &hop.body[..],
                };
                response.extend_from_slice(body);
                let _ = socket.write_all(&response);
                let _ = sender.send(hop.body.len() as u64);
            }
        });
        (base, seen, handle)
    }

    fn read_head(socket: &mut std::net::TcpStream) -> String {
        let mut head = Vec::new();
        let mut byte = [0u8; 1];
        while socket.read(&mut byte).unwrap_or(0) == 1 {
            head.push(byte[0]);
            if head.ends_with(b"\r\n\r\n") {
                break;
            }
        }
        String::from_utf8_lossy(&head).into_owned()
    }

    async fn fetch(base: &str, dir: &TempDir) -> Result<UpdateFile, CoreError> {
        let core = dir.core("test");
        // One `GET /api/version` (the script's first hop) and nothing else: the
        // origin is what the fetch needs.
        core.set_server(base).await.expect("the version probe");
        core.fetch_update(&dir.path().join("update"), |_| {}).await
    }

    /// The percent the card draws: it climbs with the bytes, once per value, and
    /// the « en préparation » body is not an application at 100 %.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn the_fetch_says_how_far_it_is() {
        let (base, _seen, server) = server(vec![version(), version(), preparing(), apk(3_000_000)]);
        let dir = TempDir::new("update-progress");
        let core = dir.core("test");
        core.set_server(&base).await.expect("the version probe");
        let said = std::sync::Mutex::new(Vec::new());
        core.fetch_update(&dir.path().join("update"), |percent| {
            said.lock().unwrap().push(percent);
        })
        .await
        .expect("the APK");
        server.join().expect("the server thread");
        let said = said.into_inner().unwrap();
        assert_eq!(said.last(), Some(&100), "{said:?}");
        assert!(said.len() > 5, "0 then 100 is no progress: {said:?}");
        assert!(said.windows(2).all(|two| two[0] < two[1]), "{said:?}");
    }

    #[test]
    fn versions_compare_as_the_web_compares_them() {
        for (a, b, newer) in [
            ("1.10.2", "1.4.0", true),
            ("1.4.0", "1.10.2", false),
            ("v2.0.1", "2.0.0", true),
            ("2.0", "2.0.0", false),
            ("2.0.0", "2.0.0-debug", false),
            ("2.1.0", "0.0.0-test", true),
            ("", "2.0.0", false),
            ("n'importe quoi", "2.0.0", false),
            ("99999999999999999999.0", "2.0.0", true),
        ] {
            assert_eq!(is_newer(a, b), newer, "{a} / {b}");
        }
    }

    /// Said once per version: not at the next start, but again for the next
    /// version; and never for the version installed or the WebView app's.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_new_version_is_announced_once() {
        let of = |native: &str| {
            Hop {
            body: format!(
                r#"{{"version":"0.1.0","android":{{"native":{{"version":"{native}","apk":true}}}}}}"#
            )
            .into_bytes(),
            ..version()
        }
        };
        let (base, _seen, server) = server(vec![
            version(),
            of("1.6.3"),
            of("1.6.3"),
            of("1.7.0"),
            of("0.0.0"),
            version_old_server(),
        ]);
        let dir = TempDir::new("update-notice");
        let core = dir.core("test");
        core.set_server(&base).await.expect("the version probe");
        assert_eq!(
            core.update_notice().await.expect("an answer").as_deref(),
            Some(
                "Une nouvelle version de l'application Android (1.6.3) est disponible — \
                 vous utilisez la 0.0.0-test."
            )
        );
        core.shutdown();
        drop(core);
        let core = dir.core("test");
        assert_eq!(core.update_notice().await.expect("an answer"), None);
        let next = core.update_notice().await.expect("an answer");
        assert!(next.is_some_and(|text| text.contains("(1.7.0)")));
        assert_eq!(core.update_notice().await.expect("an answer"), None);
        assert_eq!(core.update_notice().await.expect("an answer"), None);
        server.join().expect("the server thread");
        assert!(core.update_notice().await.is_err(), "no server, no claim");
    }

    /// The happy path: the bytes land in `update/neezer-native.apk`, counted, and the
    /// file on disk IS the APK (a zip's own header first).
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_apk_is_fetched_written_and_counted() {
        let (base, seen, server) = server(vec![version(), version(), apk(80 * 1024)]);
        let dir = TempDir::new("update-ok");
        let file = fetch(&base, &dir).await.expect("the APK");
        assert_eq!(file.bytes, 80 * 1024);
        assert_eq!(
            file.path,
            dir.path().join("update").join("neezer-native.apk")
        );
        let written = std::fs::read(&file.path).expect("on disk");
        assert_eq!(written.len() as u64, file.bytes);
        assert!(written.starts_with(b"PK\x03\x04"));
        let _version = seen.recv().expect("the set_server version answer");
        let _channel = seen.recv().expect("the update-channel version answer");
        assert_eq!(seen.recv().expect("the APK answer"), 80 * 1024);
        server.join().expect("the server thread");
    }

    /// The person cancelled Android's installer, or the process died behind it:
    /// the file is still there, and another try costs one version check. Another
    /// version, a file cut short or purged by the system is fetched.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_apk_already_here_is_fetched_again_only_for_another_version() {
        let next = || Hop {
            body: br#"{"version":"0.1.0","android":{"native":{"version":"99.0.0","apk":true}}}"#
                .to_vec(),
            ..version()
        };
        let (first, second) = (80 * 1024, 90 * 1024);
        let (base, seen, server) = server(vec![
            version(),
            version(),
            apk(first),
            version(),
            next(),
            apk(second),
            next(),
            apk(second),
            next(),
            apk(second),
        ]);
        let dir = TempDir::new("update-kept");
        let update = dir.path().join("update");
        let core = dir.core("test");
        core.set_server(&base).await.expect("the version probe");
        core.fetch_update(&update, |_| {}).await.expect("the APK");
        core.shutdown();
        drop(core);

        let core = dir.core("test");
        let said = std::sync::Mutex::new(Vec::new());
        let again = core
            .fetch_update(&update, |percent| said.lock().unwrap().push(percent))
            .await
            .expect("the same APK");
        assert_eq!(again.bytes, first as u64);
        assert_eq!(said.into_inner().unwrap(), [100]);
        assert_eq!(seen.try_iter().count(), 4, "one APK, then a version check");

        let fresh = core.fetch_update(&update, |_| {}).await.expect("the next");
        assert_eq!(
            fresh.bytes, second as u64,
            "another version is another file"
        );
        std::fs::write(&fresh.path, b"PK\x03\x04").expect("cut short");
        let whole = core.fetch_update(&update, |_| {}).await.expect("whole");
        assert_eq!(whole.bytes, second as u64);
        std::fs::remove_file(&whole.path).expect("purged");
        let back = core.fetch_update(&update, |_| {}).await.expect("back");
        assert!(back.path.exists());
        server.join().expect("the server thread");
    }

    /// A server that predates the native channel answers "mise à jour
    /// indisponible", and its WebView `android.apk` is never requested: the
    /// channel check is the first thing this fetch does, before any 10 MB.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_old_server_is_unavailable_and_its_webview_apk_is_never_fetched() {
        let (base, seen, server) = server(vec![version(), version_old_server()]);
        let dir = TempDir::new("update-old-server");
        let error = fetch(&base, &dir).await.expect_err("no native channel");
        match &error {
            CoreError::Invalid { detail } => {
                assert!(detail.contains("indisponible"), "{detail}");
                assert!(detail.contains("native"), "{detail}");
            }
            other => panic!("a server without the native channel said {other:?}"),
        }
        assert!(
            !dir.path().join("update").join("neezer-native.apk").exists(),
            "nothing was left for an installer"
        );
        let _first = seen.recv().expect("set_server's version answer");
        let _second = seen.recv().expect("the channel check's version answer");
        assert!(
            seen.try_recv().is_err(),
            "the APK route was asked although the native channel does not exist"
        );
        server.join().expect("the server thread");
    }

    /// A `202` is the server PREPARING the update: its JSON body is never saved
    /// as an APK, the fetch waits, and the next answer's bytes are the file.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_202_is_waited_out_and_its_json_never_saved() {
        let (base, seen, server) = server(vec![version(), version(), preparing(), apk(70 * 1024)]);
        let dir = TempDir::new("update-202");
        let file = fetch(&base, &dir).await.expect("the APK after the wait");
        assert_eq!(file.bytes, 70 * 1024);
        assert!(
            std::fs::read(&file.path)
                .expect("on disk")
                .starts_with(b"PK\x03\x04"),
            "the JSON of the 202 was replaced by the real archive"
        );
        let _version = seen.recv().expect("the set_server version answer");
        let _channel = seen.recv().expect("the update-channel version answer");
        assert_eq!(
            seen.recv().expect("the 202 answer"),
            br#"{"state":"fetching"}"#.len() as u64,
            "the preparing body's own length"
        );
        server.join().expect("the server thread");
    }

    /// Only `202`s: three attempts, then `NotReady` with the server's own wait —
    /// a cause the UI can name and retry, not a file.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_server_that_keeps_preparing_answers_not_ready() {
        let (base, _seen, server) = server(vec![
            version(),
            version(),
            preparing(),
            preparing(),
            preparing(),
        ]);
        let dir = TempDir::new("update-preparing");
        let error = fetch(&base, &dir).await.expect_err("never an APK");
        assert_eq!(
            error,
            CoreError::NotReady {
                retry_after_s: PREPARING_WAIT_S as u32
            }
        );
        assert!(
            !dir.path().join("update").join("neezer-native.apk").exists(),
            "nothing was left for an installer"
        );
        server.join().expect("the server thread");
    }

    /// A `200` that is a PAGE (a reverse proxy's sign-in form, a captive portal,
    /// a CDN error) is not « the server is preparing the update »: it is refused
    /// at once, with the cause, on the FIRST attempt (audit mobilers07-03).
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn an_html_page_is_not_an_application_and_is_not_waited_for() {
        let page = Hop {
            status: 200,
            content_type: "text/html; charset=utf-8",
            body: b"<html><form action=/login>Connexion</form></html>".to_vec(),
            cut_after: None,
        };
        let (base, seen, server) = server(vec![version(), version(), page]);
        let dir = TempDir::new("update-html");
        let error = fetch(&base, &dir).await.expect_err("a page is no APK");
        assert_eq!(
            error,
            CoreError::Invalid {
                detail: "Le fichier reçu n'est pas une application valide".to_owned()
            }
        );
        assert!(!dir.path().join("update").join("neezer-native.apk").exists());
        server.join().expect("the server thread");
        // Waiting is asking again after 5 s: the page was read once, and named.
        assert_eq!(seen.try_iter().count(), 3, "two versions and one page");
    }

    /// A body too short to be an APK (a truncated archive, a hand-written file)
    /// is refused with its cause, and nothing is left for an installer. A body
    /// that DIES mid-transfer never even gets here: `nz-api`'s download answers
    /// `Offline` for it, which the screen shows as a cause too.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_body_too_short_to_be_an_apk_is_refused_and_removed() {
        let mut hop = apk(8 * 1024);
        hop.cut_after = Some(8 * 1024);
        let (base, _seen, server) = server(vec![version(), version(), hop]);
        let dir = TempDir::new("update-short");
        let error = fetch(&base, &dir).await.expect_err("not an APK");
        assert_eq!(
            error,
            CoreError::Invalid {
                detail: "Le fichier reçu n'est pas une application valide".to_owned()
            },
            "a short body that is not the server's JSON wait is named, never installed"
        );
        assert!(!dir.path().join("update").join("neezer-native.apk").exists());
        server.join().expect("the server thread");
    }

    /// A body that stops mid-transfer is a cause too, and not one this lot
    /// invents: `nz-api`'s own download rule says `Offline` for it.
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn a_body_that_dies_mid_transfer_is_a_cause() {
        let mut hop = apk(80 * 1024);
        hop.cut_after = Some(8 * 1024);
        let (base, _seen, server) = server(vec![version(), version(), hop]);
        let dir = TempDir::new("update-truncated");
        let error = fetch(&base, &dir).await.expect_err("truncated");
        assert_eq!(error, CoreError::Offline);
        assert!(!dir.path().join("update").join("neezer-native.apk").exists());
        server.join().expect("the server thread");
    }
}
