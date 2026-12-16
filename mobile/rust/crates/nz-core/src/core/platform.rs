//! The platform seam: the journal (logcat on the device) and the one line that
//! is Android's and nobody else's.
//!
//! `nz-core` stays platform-free: no `JNIEnv`, no `Context`, no `Looper`
//! (`docs/agents/mobile.md`, *iOS later*). Two things still need the platform,
//! and both are `#[cfg(target_os = "android")]` so the desktop and iOS builds
//! compile neither:
//!
//! - **the journal**: `paranoid-android` routes `tracing` to logcat, which is
//!   the only place a device's causes are readable (`adb logcat -s neezer`).
//!   Installed ONCE, idempotently: `Application.onCreate` may be retried, and a
//!   second global subscriber panics.
//! - **the TLS trust store**: `rustls-platform-verifier`'s Android side must
//!   learn the `Context` before the first handshake. The JNI export lives in
//!   `nz-ffi` (it owns the `jni` dependency); this module is where the core
//!   documents the requirement and the desktop build proves it costs nothing.

/// Installs the logcat writer, once. A no-op away from Android.
///
/// The writer is FILTERED ([`journal_filter`]). It used to take every event of
/// every crate at every level: on the owner's Pixel 8 a download wrote h2's
/// frame-by-frame traces — about ten lines per 16 KiB `DATA` frame, 70 000
/// lines written and 267 000 more dropped by `liblog` in a few minutes
/// (2026-12-16 log). Each line was formatted, allocated and sent to `logd`
/// while the person browsed, which is the slowdown they felt during downloads.
///
/// It also logs a panic to logcat ([`log_panics`]): the default hook writes to
/// stderr, which Android throws away, so a panicking thread vanished without a
/// line.
pub fn install_journal() {
    #[cfg(target_os = "android")]
    {
        use std::sync::Once;
        use tracing_subscriber::Layer as _;
        use tracing_subscriber::layer::SubscriberExt as _;
        use tracing_subscriber::util::SubscriberInitExt as _;
        static ONCE: Once = Once::new();
        ONCE.call_once(|| {
            // `try_init`: a second global subscriber must never panic the start.
            let _ = tracing_subscriber::registry()
                .with(paranoid_android::layer("neezer").with_filter(journal_filter()))
                .try_init();
            log_panics();
            tracing::info!(version = nz_core_version(), "neezer core starting");
        });
    }
}

/// What reaches the device's journal: our own crates down to `debug` (the
/// causes a person's log must name — a deferred title, a refused resume), the
/// rest of the dependency tree from `warn` only. `h2`, `hyper`, `rustls`,
/// `reqwest` and `tokio` trace every frame, every poll: never on a phone.
///
/// A filtered callsite is registered as `never` by `tracing`, so an h2 trace
/// costs one branch instead of a formatted line.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub fn journal_filter() -> tracing_subscriber::filter::Targets {
    use tracing_subscriber::filter::LevelFilter;
    tracing_subscriber::filter::Targets::new()
        .with_default(LevelFilter::WARN)
        .with_target("nz_", LevelFilter::DEBUG)
        .with_target("appcore", LevelFilter::INFO)
        .with_target("rhythm", LevelFilter::INFO)
        .with_target("nscore", LevelFilter::INFO)
}

/// A panic, wherever it happens, is one `error!` line in the journal (thread,
/// place, message) before the previous hook runs. Installed once, with the
/// journal.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub fn log_panics() {
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        let thread = std::thread::current();
        let place = info
            .location()
            .map(|at| format!("{}:{}", at.file(), at.line()))
            .unwrap_or_default();
        let payload = info.payload();
        let message = payload
            .downcast_ref::<&str>()
            .map(|text| (*text).to_owned())
            .or_else(|| payload.downcast_ref::<String>().cloned())
            .unwrap_or_default();
        tracing::error!(
            thread = thread.name().unwrap_or("?"),
            place,
            message,
            "panic"
        );
        previous(info);
    }));
}

/// The crate's version — the ONE value `nz_version()` answers, logged at start
/// so a device's log says which build produced it.
pub fn nz_core_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}

#[cfg(test)]
mod tests {
    use super::journal_filter;
    use tracing::Level;

    /// The 2026-12-16 log: h2's per-frame traces were 99 % of the journal. They
    /// and every other dependency's chatter are out; our own causes stay in.
    #[test]
    fn the_journal_keeps_our_causes_and_drops_the_dependencies_chatter() {
        let filter = journal_filter();
        for (target, level) in [
            ("h2::proto::streams::flow_control", Level::TRACE),
            ("h2::codec::framed_read", Level::DEBUG),
            ("hyper_util::client::legacy::pool", Level::DEBUG),
            ("rustls::client::hs", Level::INFO),
            ("tokio::runtime", Level::TRACE),
        ] {
            assert!(
                !filter.would_enable(target, &level),
                "{target} at {level} reached the journal"
            );
        }
        for (target, level) in [
            ("nz_offline::service", Level::DEBUG),
            ("nz_core::offline", Level::DEBUG),
            ("nz_api::client", Level::INFO),
            ("nz_lan::index", Level::DEBUG),
            ("hyper_util::client::legacy::pool", Level::WARN),
            ("rustls::conn", Level::ERROR),
        ] {
            assert!(
                filter.would_enable(target, &level),
                "{target} at {level} was dropped"
            );
        }
        assert!(!filter.would_enable("nz_offline::service", &Level::TRACE));
    }
}
