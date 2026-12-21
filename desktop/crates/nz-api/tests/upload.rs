//! `Api::upload_file`: one audio file to `POST /api/upload`, streamed from disk.
//!
//! The server here records the request as bytes, so the test checks what a
//! multipart parser would receive: one `files` part whose content is the file
//! byte for byte, the exact `Content-Length`, the background header (the send
//! yields to playback, rule 1), and no form left behind on the disk.

use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::{Arc, Mutex};
use std::thread;

use nz_api::{Api, ApiError};

struct Seen {
    head: String,
    body: Vec<u8>,
}

/// A one-request server answering `status` with `answer`.
fn serve_once(status: u16, answer: &'static str) -> (String, Arc<Mutex<Option<Seen>>>) {
    let listener = TcpListener::bind("127.0.0.1:0").expect("a free port");
    let port = listener.local_addr().unwrap().port();
    let seen = Arc::new(Mutex::new(None));
    let record = Arc::clone(&seen);
    thread::spawn(move || {
        let Ok((mut stream, _)) = listener.accept() else {
            return;
        };
        let mut buffer = Vec::new();
        let mut chunk = [0u8; 65_536];
        let end = loop {
            let read = stream.read(&mut chunk).unwrap_or(0);
            if read == 0 {
                return;
            }
            buffer.extend_from_slice(&chunk[..read]);
            if let Some(at) = buffer.windows(4).position(|w| w == b"\r\n\r\n") {
                break at + 4;
            }
        };
        let head = String::from_utf8_lossy(&buffer[..end]).to_string();
        let length: usize = head
            .lines()
            .find_map(|line| {
                let (name, value) = line.split_once(':')?;
                name.eq_ignore_ascii_case("content-length")
                    .then(|| value.trim().parse().ok())?
            })
            .unwrap_or(0);
        while buffer.len() < end + length {
            let read = stream.read(&mut chunk).unwrap_or(0);
            if read == 0 {
                break;
            }
            buffer.extend_from_slice(&chunk[..read]);
        }
        *record.lock().unwrap() = Some(Seen {
            head,
            body: buffer[end..].to_vec(),
        });
        let reply = format!(
            "HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{answer}",
            answer.len()
        );
        let _ = stream.write_all(reply.as_bytes());
    });
    (format!("http://127.0.0.1:{port}"), seen)
}

fn header<'a>(head: &'a str, name: &str) -> Option<&'a str> {
    head.lines().find_map(|line| {
        let (key, value) = line.split_once(':')?;
        key.eq_ignore_ascii_case(name).then(|| value.trim())
    })
}

fn scratch(name: &str, bytes: &[u8]) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!("nz-upload-{}-{name}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join(name);
    std::fs::write(&path, bytes).unwrap();
    path
}

/// A 3 MiB file (larger than any one read, so the copy really is chunked)
/// arrives as ONE `files` part holding exactly its bytes.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn one_file_arrives_as_one_part_with_its_exact_bytes() {
    let (base, seen) = serve_once(200, r#"{"count":1,"imported":[{}],"skipped":[]}"#);
    let audio: Vec<u8> = (0..3 * 1024 * 1024u32)
        .map(|i| (i * 31 % 251) as u8)
        .collect();
    let path = scratch("Sinnerman.flac", &audio);
    let api = Api::new(base).unwrap();

    let answer = api
        .upload_file(&path, "Sinnerman \"live\".flac")
        .await
        .unwrap();
    assert_eq!(answer["count"], 1);

    let seen = seen
        .lock()
        .unwrap()
        .take()
        .expect("the server saw the request");
    assert!(seen.head.starts_with("POST /api/upload "), "{}", seen.head);
    assert_eq!(header(&seen.head, "x-ns-background"), Some("1"));
    let kind = header(&seen.head, "content-type").unwrap();
    let boundary = kind
        .strip_prefix("multipart/form-data; boundary=")
        .expect("a multipart body");
    assert_eq!(
        header(&seen.head, "content-length")
            .unwrap()
            .parse::<usize>()
            .unwrap(),
        seen.body.len()
    );
    let head = format!(
        "--{boundary}\r\nContent-Disposition: form-data; name=\"files\"; filename=\"Sinnerman %22live%22.flac\"\r\nContent-Type: application/octet-stream\r\n\r\n"
    );
    let tail = format!("\r\n--{boundary}--\r\n");
    assert!(seen.body.starts_with(head.as_bytes()));
    assert!(seen.body.ends_with(tail.as_bytes()));
    assert_eq!(
        &seen.body[head.len()..seen.body.len() - tail.len()],
        &audio[..]
    );
    // The boundary does not occur inside the file (it would cut the part).
    assert!(
        !audio
            .windows(boundary.len())
            .any(|w| w == boundary.as_bytes())
    );

    // The form written beside the file is gone; the file itself is not.
    let form = path.with_file_name("Sinnerman.flac.form");
    assert!(!form.exists());
    assert!(path.exists());
    std::fs::remove_dir_all(path.parent().unwrap()).unwrap();
}

/// The server's refusal (413: over its size limit) is the server's, said as a
/// status — and the form is removed then too.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_refusal_keeps_its_status_and_leaves_no_form() {
    let (base, _seen) = serve_once(413, r#"{"error":"too large"}"#);
    let path = scratch("big.flac", b"fLaC....");
    let api = Api::new(base).unwrap();

    let err = api.upload_file(&path, "big.flac").await.unwrap_err();
    assert!(matches!(err, ApiError::Http { status: 413, .. }), "{err:?}");
    assert!(!path.with_file_name("big.flac.form").exists());
    std::fs::remove_dir_all(path.parent().unwrap()).unwrap();
}

/// A name with a line break cannot add a header to the part.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_hostile_name_cannot_add_a_header() {
    let (base, seen) = serve_once(200, r#"{"count":0,"imported":[],"skipped":["x"]}"#);
    let path = scratch("x.mp3", b"ID3");
    let api = Api::new(base).unwrap();

    api.upload_file(&path, "a.mp3\"\r\nX-Evil: 1\r\n")
        .await
        .unwrap();
    let seen = seen.lock().unwrap().take().unwrap();
    let text = String::from_utf8_lossy(&seen.body);
    assert!(
        text.contains("filename=\"a.mp3%22%0D%0AX-Evil: 1%0D%0A\""),
        "{text}"
    );
    assert!(!text.contains("\r\nX-Evil"));
    std::fs::remove_dir_all(path.parent().unwrap()).unwrap();
}

/// `api.genreExtractorUpload` through the same helper: `POST
/// /api/genre/extractor`, ONE part named `files` holding the ONNX bytes, the
/// background header, and the answer as the server sent it.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_extractor_goes_to_its_own_route_as_one_files_part() {
    let (base, seen) = serve_once(
        200,
        r#"{"ok":true,"extractor":{"available":true,"model":{"filename":"m.onnx","size":9,"source":"models"}}}"#,
    );
    let onnx = b"\x08\x07ONNX\x00\x01".to_vec();
    let path = scratch("extractor-staged", &onnx);
    let api = Api::new(base).unwrap();

    let answer = api.genre_extractor_upload(&path, "m.onnx").await.unwrap();
    assert_eq!(answer["extractor"]["model"]["filename"], "m.onnx");

    let seen = seen.lock().unwrap().take().expect("the request");
    assert!(
        seen.head.starts_with("POST /api/genre/extractor "),
        "{}",
        seen.head
    );
    assert_eq!(header(&seen.head, "x-ns-background"), Some("1"));
    let kind = header(&seen.head, "content-type").unwrap();
    let boundary = kind
        .strip_prefix("multipart/form-data; boundary=")
        .expect("a multipart body");
    let head = format!(
        "--{boundary}\r\nContent-Disposition: form-data; name=\"files\"; filename=\"m.onnx\"\r\nContent-Type: application/octet-stream\r\n\r\n"
    );
    let tail = format!("\r\n--{boundary}--\r\n");
    assert_eq!(
        seen.body,
        [head.as_bytes(), &onnx[..], tail.as_bytes()].concat(),
        "exactly one part, exactly the file"
    );
    assert!(!path.with_file_name("extractor-staged.form").exists());
    assert!(path.exists(), "the staged file is the caller's");
}
