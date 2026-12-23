//! A person's own files, in every format the upload takes and ffmpeg writes,
//! sent by the core to the real server and HEARD from the player at the default
//! quality, the original (`neezer/webui/readable.py`: the file when the engine
//! reads it, Opus otherwise).

mod common;

use std::process::Command;
use std::sync::Arc;

use common::{Bench, SOLO_PASSWORD, hear};
use nz_core::player::Player;

/// File name, ffmpeg's codec, its muxer when the name does not say it.
const FORMATS: [(&str, &str, &str); 15] = [
    ("flac.flac", "flac", ""),
    ("mp3.mp3", "libmp3lame", ""),
    ("vorbis.ogg", "libvorbis", ""),
    ("opus.opus", "libopus", ""),
    ("aac.m4a", "aac", ""),
    ("nu.aac", "aac", ""),
    ("alac.m4a", "alac", ""),
    ("nu.alac", "alac", "ipod"),
    ("wav.wav", "pcm_s16le", ""),
    ("wav24.wav", "pcm_s24le", ""),
    ("aiff.aiff", "pcm_s16be", ""),
    ("aif.aif", "pcm_s24be", ""),
    ("aifc.aifc", "pcm_s16le", "aiff"),
    ("wma.wma", "wmav2", ""),
    ("wavpack.wv", "wavpack", ""),
];

#[test]
fn every_format_a_person_uploads_is_heard() {
    let bench = Bench::solo("fake");
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("a runtime");
    let (core, dir) = runtime.block_on(bench.device_as("alice", SOLO_PASSWORD, "uploads"));
    let mut songs = Vec::new();
    for (name, codec, muxer) in FORMATS {
        let path = dir.join(name);
        let mut ffmpeg = Command::new("ffmpeg");
        ffmpeg
            .args(["-v", "error", "-nostdin", "-f", "lavfi", "-i"])
            .args(["sine=frequency=440:duration=3", "-ac", "2", "-c:a", codec]);
        if !muxer.is_empty() {
            ffmpeg.args(["-f", muxer]);
        }
        let made = ffmpeg.arg("-y").arg(&path).status().expect("ffmpeg");
        assert!(made.success(), "{name}");
        let sent = runtime
            .block_on(core.upload_file(&path.display().to_string(), name))
            .unwrap_or_else(|cause| panic!("{name}: {cause:?}"));
        songs.push((name, sent));
    }
    println!("{songs:?}");
    let rows = runtime.block_on(core.local()).expect("my files");
    assert_eq!(rows.len(), FORMATS.len());

    let core = Arc::new(core);
    let player = Player::open(Arc::clone(&core)).expect("the player");
    let (_, mut sink) = player.take_sink().expect("the sink");
    for row in &rows {
        hear(&player, &mut sink, &row.id, &row.title);
    }
    drop(player);
    drop(core);
    let _ = std::fs::remove_dir_all(dir);
}
