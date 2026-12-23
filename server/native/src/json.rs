//! What Python's `json.dumps(..., ensure_ascii=True)` prints for a scalar.

/// A string, quoted.
pub fn text(out: &mut Vec<u8>, value: &str) {
    out.push(b'"');
    raw(out, value);
    out.push(b'"');
}

/// The inside of a string: everything outside `' '..='~'` is escaped (DEL too).
pub fn raw(out: &mut Vec<u8>, value: &str) {
    let bytes = value.as_bytes();
    let mut start = 0;
    for (at, c) in value.char_indices() {
        if matches!(c, ' '..='~') && c != '"' && c != '\\' {
            continue;
        }
        out.extend_from_slice(&bytes[start..at]);
        start = at + c.len_utf8();
        match c {
            '"' => out.extend_from_slice(b"\\\""),
            '\\' => out.extend_from_slice(b"\\\\"),
            '\n' => out.extend_from_slice(b"\\n"),
            '\r' => out.extend_from_slice(b"\\r"),
            '\t' => out.extend_from_slice(b"\\t"),
            '\u{8}' => out.extend_from_slice(b"\\b"),
            '\u{c}' => out.extend_from_slice(b"\\f"),
            _ => {
                for unit in c.encode_utf16(&mut [0; 2]) {
                    unicode_escape(out, *unit);
                }
            }
        }
    }
    out.extend_from_slice(&bytes[start..]);
}

fn unicode_escape(out: &mut Vec<u8>, unit: u16) {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    out.extend_from_slice(b"\\u");
    for shift in [12, 8, 4, 0] {
        out.push(HEX[usize::from(unit >> shift & 15)]);
    }
}

pub fn optional(out: &mut Vec<u8>, value: Option<&str>) {
    match value {
        Some(value) => text(out, value),
        None => out.extend_from_slice(b"null"),
    }
}

pub fn boolean(out: &mut Vec<u8>, value: bool) {
    out.extend_from_slice(if value { b"true" } else { b"false" });
}

/// A UUID column as `str(uuid.UUID(...))` prints it: SQLite and MySQL keep the
/// 32 digits alone, PostgreSQL gives the dashes.
pub fn dashed(value: &str) -> std::borrow::Cow<'_, str> {
    if value.len() == 32 && value.is_ascii() {
        let (a, b, c, d, e) = (
            &value[..8],
            &value[8..12],
            &value[12..16],
            &value[16..20],
            &value[20..],
        );
        format!("{a}-{b}-{c}-{d}-{e}").into()
    } else {
        value.into()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn printed(value: &str) -> String {
        let mut out = Vec::new();
        text(&mut out, value);
        String::from_utf8(out).unwrap()
    }

    #[test]
    fn strings_are_escaped_as_python_escapes_them() {
        assert_eq!(printed(""), r#""""#);
        assert_eq!(printed("a\"b\\c/d"), r#""a\"b\\c/d""#);
        assert_eq!(
            printed("\n\r\t\u{8}\u{c}\u{0}\u{1f}\u{7f}"),
            r#""\n\r\t\b\f\u0000\u001f\u007f""#
        );
        assert_eq!(
            printed("\u{c9}t\u{e9} \u{2028}\u{1f3b5}~"),
            r#""\u00c9t\u00e9 \u2028\ud83c\udfb5~""#
        );
    }

    #[test]
    fn only_32_digits_get_dashes() {
        assert_eq!(
            dashed("00112233445566778899aabbccddeeff"),
            "00112233-4455-6677-8899-aabbccddeeff"
        );
        let whole = "00112233-4455-6677-8899-aabbccddeeff";
        assert_eq!(dashed(whole), whole);
        assert_eq!(dashed("short"), "short");
    }
}
