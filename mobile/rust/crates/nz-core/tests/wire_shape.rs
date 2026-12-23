//! The wire contract's normalisation, native side: the same table as
//! `webapp/test/wire.test.mjs`, so `Bench::assert_wire` compares the phone's
//! requests with the web's recording by the very rule the recorder used.

mod common;

use common::{Wire, id_shape, token_shaped};

#[test]
fn wire_normalisation_matches_the_web() {
    for (input, shape) in [
        ("0b3f0c1e-5a7d-4c2b-9d61-1f2e3a4b5c6d", "{id}"),
        ("5d41402abc4b2a76b9719d911017c592", "{id}"),
        ("123", "{id}"),
        ("4", "{id}"),
        ("playlists", "playlists"),
        ("deadbeefdeadbeef", "deadbeefdeadbeef"),
        ("", ""),
        // A public link's capability (playlist_share.py#_TOKEN_RE).
        ("BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk", "{token}"),
        ("BJCLrwAFYqQGqHgK.short", "BJCLrwAFYqQGqHgK.short"),
        ("tone.flac", "tone.flac"),
    ] {
        assert_eq!(id_shape(input, true), shape, "{input}");
    }
    // In the query, a number is a limit or an offset: compared as itself.
    assert_eq!(id_shape("100", false), "100");
    assert_eq!(
        id_shape("0b3f0c1e-5a7d-4c2b-9d61-1f2e3a4b5c6d", false),
        "{id}"
    );

    let line: Wire = serde_json::from_str(
        r#"{"m":"POST","p":"/api/playlists/0b3f0c1e-5a7d-4c2b-9d61-1f2e3a4b5c6d/tracks",
            "q":{"limit":["50"],"offset":["100"]},"b":["ids","position"],
            "h":{"X-NS-Background":"1","Priority":"u=1"},"s":200}"#,
    )
    .expect("a logged line");
    assert_eq!(
        line.normalized(),
        r#"POST /api/playlists/{id}/tracks?limit=50&offset=100 body=["ids","position"] headers={"Priority":"u=1","X-NS-Background":"1"}"#
    );
    let bare: Wire = serde_json::from_str(r#"{"m":"GET","p":"/api/me","q":{},"b":null,"h":{}}"#)
        .expect("a bare line");
    assert_eq!(bare.normalized(), "GET /api/me? body=null headers={}");
    assert_eq!(
        token_shaped(
            "/api/shared/playlist/BJCLrwAFYqQGqHgK.uDPjv6VmANCGIR7c78NKu5wk/cover/3000000"
        ),
        "/api/shared/playlist/{token}/cover/3000000"
    );
}
