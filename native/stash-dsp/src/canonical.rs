//! Fast, regex-free track canonicalization matching `com.stash.core.common.TrackCanonical`.
//!
//! Preserves the exact quirks documented in `TrackCanonical.kt` (such as
//! `FEAT_TAIL` matching without a leading word boundary) so stored library keys
//! remain 100% identical.

/// Canonicalizes a raw track title:
/// 1. Removes every bracketed group `(...)` or `[...]` (with preceding whitespace).
/// 2. Drops trailing `feat.` / `ft.` / `featuring` + whitespace + everything after.
/// 3. Lowercases and trims.
pub fn canonical_title(title: &str) -> String {
    let mut no_brackets = String::with_capacity(title.len());
    let bytes = title.as_bytes();
    let mut i = 0;

    while i < bytes.len() {
        // Check for optional whitespace followed by '(' or '[' that has a matching ')' or ']'.
        let ws_start = i;
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i < bytes.len() && (bytes[i] == b'(' || bytes[i] == b'[')
            && let Some(rel_end) = bytes[i + 1..].iter().position(|&b| b == b')' || b == b']')
        {
            i = i + 1 + rel_end + 1;
            continue;
        }
        // Not a closed bracket group: copy from ws_start up to next char.
        if ws_start < i {
            no_brackets.push_str(&title[ws_start..i]);
        }
        if i < bytes.len() {
            let ch = title[i..].chars().next().unwrap();
            no_brackets.push(ch);
            i += ch.len_utf8();
        }
    }

    // Drop `\s*(feat\.?|ft\.?|featuring)\s+.*` (case-insensitive).
    let lower = no_brackets.to_lowercase();
    let lb = lower.as_bytes();
    let mut cut_at = lb.len();
    'outer: for pos in 0..lb.len() {
        for kw in [&b"featuring"[..], &b"feat."[..], &b"feat"[..], &b"ft."[..], &b"ft"[..]] {
            if lb[pos..].starts_with(kw) {
                let after = pos + kw.len();
                if after < lb.len() && lb[after].is_ascii_whitespace() {
                    let mut start = pos;
                    while start > 0 && lb[start - 1].is_ascii_whitespace() {
                        start -= 1;
                    }
                    cut_at = start;
                    break 'outer;
                }
            }
        }
    }

    lower[..cut_at].trim().to_string()
}

/// Canonicalizes an artist string:
/// Splits on `,`, `;`, `&`, `/`, or whitespace-bounded `and`/`&`, lowercases,
/// trims, drops empty parts, sorts lexicographically, and joins with `", "`.
pub fn canonical_artist(artist: &str) -> String {
    let lower = artist.to_lowercase();
    let mut parts: Vec<&str> = Vec::new();
    let mut seg_start = 0;
    let bytes = lower.as_bytes();
    let mut i = 0;

    while i < bytes.len() {
        let b = bytes[i];
        if b == b',' || b == b';' || b == b'&' || b == b'/' {
            let part = lower[seg_start..i].trim();
            if !part.is_empty() {
                parts.push(part);
            }
            i += 1;
            seg_start = i;
            continue;
        }
        if b.is_ascii_whitespace() {
            let ws_start = i;
            while i < bytes.len() && bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            if lower[i..].starts_with("and") {
                let after_and = i + 3;
                if after_and < bytes.len() && bytes[after_and].is_ascii_whitespace() {
                    let part = lower[seg_start..ws_start].trim();
                    if !part.is_empty() {
                        parts.push(part);
                    }
                    i = after_and + 1;
                    while i < bytes.len() && bytes[i].is_ascii_whitespace() {
                        i += 1;
                    }
                    seg_start = i;
                    continue;
                }
            }
            continue;
        }
        let ch = lower[i..].chars().next().unwrap();
        i += ch.len_utf8();
    }

    let tail = lower[seg_start..].trim();
    if !tail.is_empty() {
        parts.push(tail);
    }

    parts.sort_unstable();
    parts.join(", ")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn title_drops_brackets_and_feat_tail() {
        assert_eq!(canonical_title("Don't Stop (feat. X)"), "don't stop");
        assert_eq!(canonical_title("Song [Live] (Remastered 2011)"), "song");
        assert_eq!(canonical_title("Track feat. Artist"), "track");
        assert_eq!(canonical_title("Left Hand"), "le");
    }

    #[test]
    fn artist_splits_and_sorts() {
        assert_eq!(canonical_artist("B & A"), "a, b");
        assert_eq!(canonical_artist("Zed, Alpha and Beta / Gamma"), "alpha, beta, gamma, zed");
    }
}
