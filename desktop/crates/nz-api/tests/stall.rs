//! A stream body that goes quiet without closing is cut, not waited on for ever.
//!
//! The player's decoder reads the body through `StreamResponse::chunk`; a
//! tunnel or a dead radio left that read pending with no error, so no retry and
//! no « réessayer »: a silent freeze (audit of 2026-12-17). The assertion is an
//! event — the error — and the clock is virtual, so the test costs no 15 s.

use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread;
use std::time::Duration;

use nz_api::{Api, ApiError, Lane, Quality, SessionJar, TrackId};

#[tokio::test(start_paused = true)]
async fn a_body_that_stops_sending_ends_in_an_error_not_a_hang() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("a port");
    let base = format!("http://{}", listener.local_addr().expect("an address"));
    let release = Arc::new(AtomicBool::new(false));
    let hold = Arc::clone(&release);
    let server = thread::spawn(move || {
        let (mut socket, _) = listener.accept().expect("a request");
        let mut buf = [0u8; 4096];
        let _ = socket.read(&mut buf);
        socket
            .write_all(
                b"HTTP/1.1 200 OK\r\nContent-Type: audio/ogg\r\nContent-Length: 100000\r\n\r\nOggS0123456789",
            )
            .expect("the start of the body");
        // The rest never comes, and the socket stays open.
        while !hold.load(Ordering::SeqCst) {
            thread::sleep(Duration::from_millis(20));
        }
    });

    let api = Api::builder(base)
        .session(Arc::new(SessionJar::in_memory()))
        .build()
        .expect("a client");
    let mut body = api
        .stream(
            Lane::User,
            &TrackId::from("t"),
            Quality::Opus128,
            None,
            None,
        )
        .await
        .expect("the headers");
    let first = body.chunk().await.expect("the bytes that did arrive");
    assert!(first.is_some_and(|bytes| bytes.starts_with(b"OggS")));
    // An outer bound, so the OLD behaviour (no bound at all) fails here instead
    // of hanging the suite.
    let second = tokio::time::timeout(Duration::from_secs(60), body.chunk())
        .await
        .expect("the stalled read must end by itself, not wait for ever");
    assert_eq!(
        second,
        Err(ApiError::Offline),
        "a stalled body is a dead link"
    );

    release.store(true, Ordering::SeqCst);
    let _ = server.join();
}
