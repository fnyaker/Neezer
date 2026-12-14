//! Every server body the phone reads goes through `nz_model::decode`.
//!
//! On 2026-12-14 the native artist page of every artist the library did not hold
//! showed an error: the server sent `"nb_tracks": null` for Deezer's albums and
//! a raw `serde_json::from_str` refused the whole page, where the web read « no
//! count ». `nz_model::decode` reads a `null` member as an absent one, once, for
//! every type. This test keeps it the ONLY way in: a typed `serde_json::from_*`
//! outside the test modules fails the build, with the file and line.
//!
//! Allowed: a parse into `serde_json::Value` (the caller walks it itself), and
//! the inline `#[cfg(test)]` modules at the end of a file.

use std::path::{Path, PathBuf};

fn rust_files(dir: &Path, out: &mut Vec<PathBuf>) {
    for entry in std::fs::read_dir(dir).expect("a source directory") {
        let path = entry.expect("an entry").path();
        if path.is_dir() {
            rust_files(&path, out);
        } else if path.extension().is_some_and(|ext| ext == "rs") {
            out.push(path);
        }
    }
}

/// Lines of a file before its trailing `#[cfg(test)] mod … {`.
fn production_lines(text: &str) -> Vec<(usize, &str)> {
    let lines: Vec<&str> = text.lines().collect();
    let mut end = lines.len();
    for (index, line) in lines.iter().enumerate() {
        let next = lines.get(index + 1).map(|l| l.trim()).unwrap_or("");
        if line.trim() == "#[cfg(test)]"
            && (next.starts_with("mod ")
                || next.starts_with("pub mod ")
                || next.starts_with("pub(crate) mod "))
            && !next.ends_with(';')
        {
            end = index;
            break;
        }
    }
    lines[..end]
        .iter()
        .enumerate()
        .map(|(i, l)| (i + 1, *l))
        .collect()
}

fn is_test_file(path: &Path) -> bool {
    let text = path.to_string_lossy();
    text.contains("/tests/")
        || text.ends_with("testing.rs")
        || text.ends_with("tests.rs")
        || text.ends_with("harness.rs")
}

#[test]
fn every_server_body_is_decoded_null_tolerant() {
    let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let mut dirs = vec![root.join("src")];
    // The HTTP client the core sits on decodes its own typed answers.
    dirs.push(root.join("../../../../desktop/crates/nz-api/src"));
    let mut files = Vec::new();
    for dir in &dirs {
        rust_files(dir, &mut files);
    }
    assert!(
        files.len() > 100,
        "only {} files found: wrong root?",
        files.len()
    );
    let mut offenders = Vec::new();
    for file in files.iter().filter(|f| !is_test_file(f)) {
        let text = std::fs::read_to_string(file).expect("a readable source");
        for (number, line) in production_lines(&text) {
            let raw = [
                "serde_json::from_str",
                "serde_json::from_slice",
                "serde_json::from_value",
            ]
            .iter()
            .any(|call| line.contains(call));
            let into_value = line.contains("::<serde_json::Value>")
                || line.contains(": Value =")
                || line.contains(": serde_json::Value =")
                || line.contains("Vec<serde_json::Value> =");
            if raw && !into_value && !line.trim_start().starts_with("//") {
                offenders.push(format!("{}:{number}: {}", file.display(), line.trim()));
            }
        }
    }
    assert!(
        offenders.is_empty(),
        "decode server bodies with nz_model::decode::from_* (a null must not fail a page):\n{}",
        offenders.join("\n")
    );
}
