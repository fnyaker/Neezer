//! What an MP4 says of its own AAC: how much of the decoded sound is the
//! encoder's, before the music and after it.
//!
//! symphonia reads an edit list and drops it (`atoms/elst.rs`), so an AAC title
//! played 1 024 samples (ffmpeg) or 2 112 (iTunes) of silence at its head and up
//! to a block at its end: a hole between two titles of an album. Two writers,
//! two forms, the ones ffmpeg's `mov.c` reads: iTunes' comment `iTunSMPB`, whose
//! numbers are samples, and the `edts/elst` of ISO/IEC 14496-12 §8.6.6.
//!
//! Costs no read: [`Heard`] keeps what symphonia's probe itself read.

use std::io::{self, Read, Seek, SeekFrom};
use std::sync::{Arc, Mutex};

use symphonia::core::io::MediaSource;

/// What the probe may leave in memory. The index of a ten-hour file is 7 MB; past
/// it (a body that cannot seek, its index at the end) the head is simply not cut.
const MOST: usize = 8 << 20;

/// The music inside the decoded sound, in frames of `scale` a second.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Music {
    pub(crate) scale: u32,
    pub(crate) delay: u64,
    pub(crate) length: Option<u64>,
}

#[derive(Default)]
struct Kept {
    on: bool,
    bytes: usize,
    /// `(offset, bytes)`, in the order they were read.
    pieces: Vec<(u64, Vec<u8>)>,
}

/// The pieces a [`Heard`] source kept.
#[derive(Clone)]
pub(crate) struct Memory(Arc<Mutex<Kept>>);

/// A source whose reads are remembered until [`Memory::music`] is asked, when it
/// is an MP4.
pub(crate) struct Heard {
    inner: Box<dyn MediaSource>,
    at: u64,
    on: bool,
    memory: Memory,
}

impl Heard {
    pub(crate) fn new(inner: Box<dyn MediaSource>) -> (Self, Memory) {
        let memory = Memory(Arc::new(Mutex::new(Kept {
            on: true,
            ..Kept::default()
        })));
        let heard = Self {
            inner,
            at: 0,
            on: true,
            memory: memory.clone(),
        };
        (heard, memory)
    }

    fn keep(&mut self, read: &[u8]) {
        let mut kept = self.memory.0.lock().unwrap_or_else(|e| e.into_inner());
        if !kept.on {
            self.on = false;
            return;
        }
        kept.bytes += read.len();
        let other = self.at == 0 && read.get(4..8).is_some_and(|kind| kind != b"ftyp");
        if other || kept.bytes > MOST {
            *kept = Kept::default();
            self.on = false;
            return;
        }
        match kept.pieces.last_mut() {
            Some((from, piece)) if *from + piece.len() as u64 == self.at => {
                piece.extend_from_slice(read);
            }
            _ => kept.pieces.push((self.at, read.to_vec())),
        }
    }
}

impl Read for Heard {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let read = self.inner.read(buf)?;
        if self.on && read > 0 {
            self.keep(&buf[..read]);
        }
        self.at += read as u64;
        Ok(read)
    }
}

impl Seek for Heard {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        self.at = self.inner.seek(pos)?;
        Ok(self.at)
    }
}

impl MediaSource for Heard {
    fn is_seekable(&self) -> bool {
        self.inner.is_seekable()
    }

    fn byte_len(&self) -> Option<u64> {
        self.inner.byte_len()
    }
}

impl Memory {
    /// Stops remembering, and reads what the file said.
    pub(crate) fn music(self) -> Option<Music> {
        let kept = std::mem::take(&mut *self.0.lock().unwrap_or_else(|e| e.into_inner()));
        let mut at = 0u64;
        loop {
            let head = kept.read(at, 16)?;
            let (size, body) = match u64::from(be32(&head, 0)?) {
                1 => (be64(&head, 8)?, 16),
                size => (size, 8),
            };
            if &head[4..8] == b"moov" {
                let len = usize::try_from(size.checked_sub(body)?).ok()?;
                return music_of(&kept.read(at + body, len)?);
            }
            if size < body {
                return None; // to the end of the file, or nonsense
            }
            at = at.checked_add(size)?;
        }
    }
}

impl Kept {
    fn read(&self, at: u64, len: usize) -> Option<Vec<u8>> {
        if len > MOST {
            return None;
        }
        let mut out = Vec::with_capacity(len);
        while out.len() < len {
            let next = at + out.len() as u64;
            let (from, piece) = self
                .pieces
                .iter()
                .find(|(from, piece)| (*from..*from + piece.len() as u64).contains(&next))?;
            let rest = &piece[(next - from) as usize..];
            out.extend_from_slice(&rest[..rest.len().min(len - out.len())]);
        }
        Some(out)
    }
}

fn be32(data: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_be_bytes(
        data.get(at..at.checked_add(4)?)?.try_into().ok()?,
    ))
}

fn be64(data: &[u8], at: usize) -> Option<u64> {
    Some(u64::from_be_bytes(
        data.get(at..at.checked_add(8)?)?.try_into().ok()?,
    ))
}

/// The boxes of `data` named `name`.
fn boxes<'a>(mut data: &'a [u8], name: &'a [u8; 4]) -> impl Iterator<Item = &'a [u8]> {
    std::iter::from_fn(move || {
        loop {
            let size = be32(data, 0)? as usize;
            let body = data.get(8..size)?;
            let kind = &data[4..8];
            data = &data[size..];
            if kind == name {
                return Some(body);
            }
        }
    })
}

fn first<'a>(data: &'a [u8], path: &[&'a [u8; 4]]) -> Option<&'a [u8]> {
    path.iter()
        .try_fold(data, |data, name| boxes(data, name).next())
}

/// `(timescale, duration)` of an `mvhd` or an `mdhd`.
fn clock(head: &[u8]) -> Option<(u32, u64)> {
    let (scale, duration) = match head.first()? {
        0 => (be32(head, 12)?, u64::from(be32(head, 16)?)),
        _ => (be32(head, 20)?, be64(head, 24)?),
    };
    (scale > 0).then_some((scale, duration))
}

fn music_of(moov: &[u8]) -> Option<Music> {
    let trak = boxes(moov, b"trak").find(|trak| {
        first(trak, &[b"mdia", b"hdlr"]).is_some_and(|hdlr| hdlr.get(8..12) == Some(b"soun"))
    })?;
    let (scale, whole) = clock(first(trak, &[b"mdia", b"mdhd"])?)?;
    itunes(moov, scale)
        .or_else(|| edited(trak, clock(first(moov, &[b"mvhd"])?)?.0, scale, whole))
        // More than a second of encoder is no encoder's.
        .filter(|music| music.delay <= u64::from(scale) && music.length != Some(0))
}

/// ` 00000000 00000840 000001CA 00000000003F31F6 …`: delay, padding, length.
fn itunes(moov: &[u8], scale: u32) -> Option<Music> {
    const NAME: &[u8] = b"iTunSMPB";
    let at = moov.windows(NAME.len()).position(|word| word == NAME)?;
    let text = boxes(&moov[at + NAME.len()..], b"data").next()?.get(8..)?;
    let mut words = std::str::from_utf8(text).ok()?.split_whitespace().skip(1);
    let mut number = || u64::from_str_radix(words.next()?, 16).ok();
    let (delay, _padding, length) = (number()?, number()?, number()?);
    Some(Music {
        scale,
        delay,
        length: Some(length).filter(|length| *length > 0),
    })
}

/// The edit list, when it is a plain cut: one span at normal speed. An empty edit
/// before it (a silence to add) or several spans are left alone.
fn edited(trak: &[u8], movie_scale: u32, scale: u32, whole: u64) -> Option<Music> {
    let elst = first(trak, &[b"edts", b"elst"])?;
    if be32(elst, 4)? != 1 {
        return None;
    }
    let (span, from, speed) = match elst.first()? {
        0 => (
            u64::from(be32(elst, 8)?),
            i64::from(be32(elst, 12)? as i32),
            be32(elst, 16)?,
        ),
        _ => (be64(elst, 8)?, be64(elst, 16)? as i64, be32(elst, 24)?),
    };
    let delay = u64::try_from(from).ok()?;
    if speed != 1 << 16 {
        return None;
    }
    // The span is counted in the movie's clock, often a millisecond: when the
    // track's own length is that span, it is the exact one.
    let tick = u64::from(scale.div_ceil(movie_scale));
    let span = u128::from(span) * u128::from(scale) / u128::from(movie_scale);
    let span = u64::try_from(span).ok()?;
    let rest = whole.saturating_sub(delay);
    let length = if span == 0 || rest.abs_diff(span) <= tick {
        rest
    } else {
        span
    };
    Some(Music {
        scale,
        delay,
        length: Some(length).filter(|length| *length > 0),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn boxed(name: &[u8; 4], body: &[u8]) -> Vec<u8> {
        let mut out = (body.len() as u32 + 8).to_be_bytes().to_vec();
        out.extend_from_slice(name);
        out.extend_from_slice(body);
        out
    }

    fn words(numbers: &[u32]) -> Vec<u8> {
        numbers.iter().flat_map(|n| n.to_be_bytes()).collect()
    }

    /// A `moov` at 44 100 Hz, `whole` samples long, with `edits` and `extra`.
    fn moov(whole: u32, edits: Option<&[u32]>, extra: &[u8]) -> Vec<u8> {
        let mut hdlr = vec![0; 8];
        hdlr.extend_from_slice(b"soun");
        let mdia = [
            boxed(b"mdhd", &words(&[0, 0, 0, 44_100, whole, 0])),
            boxed(b"hdlr", &hdlr),
        ]
        .concat();
        let mut trak = Vec::new();
        if let Some(edits) = edits {
            trak.extend(boxed(b"edts", &boxed(b"elst", &words(edits))));
        }
        trak.extend(boxed(b"mdia", &mdia));
        [
            boxed(b"mvhd", &words(&[0, 0, 0, 1000, 0])),
            boxed(b"trak", &trak),
            extra.to_vec(),
        ]
        .concat()
    }

    fn itunes_tag(text: &str) -> Vec<u8> {
        let name = boxed(b"name", b"\0\0\0\0iTunSMPB");
        let mut data = vec![0, 0, 0, 1, 0, 0, 0, 0];
        data.extend_from_slice(text.as_bytes());
        [name, boxed(b"data", &data)].concat()
    }

    fn cut(delay: u64, length: u64) -> Option<Music> {
        Some(Music {
            scale: 44_100,
            delay,
            length: Some(length),
        })
    }

    #[test]
    fn the_two_forms_and_what_is_left_alone() {
        let one = 1 << 16;
        // ffmpeg: the span in milliseconds, the track's length exact.
        let list = [0, 1, 10_000, 1024, one];
        assert_eq!(
            music_of(&moov(442_024, Some(&list), b"")),
            cut(1024, 441_000)
        );
        // A real cut: the span is shorter than the track.
        assert_eq!(
            music_of(&moov(900_000, Some(&list), b"")),
            cut(1024, 441_000)
        );
        // iTunes, whose word comes first.
        let tag = itunes_tag(" 00000000 00000840 000001CA 00000000003F31F6 00000000");
        assert_eq!(
            music_of(&moov(900_000, Some(&list), &tag)),
            cut(0x840, 0x3F_31F6)
        );
        // No edit; a silence before; two spans; another speed; nonsense.
        assert_eq!(music_of(&moov(1, None, b"")), None);
        for list in [
            &[0, 1, 10, u32::MAX, one][..],
            &[0, 2, 10, 0, one, 10, 5, one],
            &[0, 1, 10, 0, one * 2],
            &[0, 1, 10, 80_000, one],
            &[0, 1],
        ] {
            assert_eq!(music_of(&moov(441_000, Some(list), b"")), None, "{list:?}");
        }
        assert_eq!(
            music_of(&moov(1, None, &itunes_tag(" pas des nombres"))),
            None
        );
    }

    #[test]
    fn a_broken_file_says_nothing_and_never_panics() {
        let mut file = boxed(b"ftyp", b"M4A \0\0\0\0");
        file.extend(boxed(
            b"moov",
            &moov(442_024, Some(&[0, 1, 10_000, 1024, 1 << 16]), b""),
        ));
        let read = |file: &[u8]| {
            let (mut heard, memory) = Heard::new(Box::new(io::Cursor::new(file.to_vec())));
            io::copy(&mut heard, &mut io::sink()).expect("a read");
            memory.music()
        };
        assert_eq!(read(&file), cut(1024, 441_000));
        for end in 0..file.len() {
            assert_eq!(read(&file[..end]), None, "cut at {end}");
        }
        for at in 0..file.len() {
            for byte in [0, 1, 0x7F, 0xFF] {
                let mut odd = file.clone();
                odd[at] = byte;
                let _ = read(&odd);
            }
        }
        assert_eq!(read(b"fLaC and so on, which is no MP4"), None);
    }
}
