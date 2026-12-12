use std::borrow::Cow;

fn normalize_ascii_spaces(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut prev_space = false;
    for ch in s.trim().chars() {
        if ch.is_whitespace() {
            if !prev_space {
                out.push(' ');
                prev_space = true;
            }
        } else {
            out.push(ch.to_ascii_lowercase());
            prev_space = false;
        }
    }
    out
}

fn is_noise_tag(content: &str) -> bool {
    let norm = normalize_ascii_spaces(content);
    let s = norm.as_str();
    if matches!(
        s,
        "official music video"
            | "official video"
            | "official audio"
            | "official lyric video"
            | "official lyrics"
            | "official visualizer"
            | "official mv"
            | "music video"
            | "lyric video"
            | "lyrics"
            | "audio"
            | "visualizer"
            | "remastered"
            | "remaster"
            | "4k"
            | "hd"
            | "hq"
            | "mv"
            | "clip officiel"
            | "video oficial"
    ) {
        return true;
    }
    if s.starts_with("official ")
        && (s.contains("video")
            || s.contains("audio")
            || s.contains("lyric")
            || s.contains("mv")
            || s.contains("visualizer")
            || s.contains("4k")
            || s.contains("hd"))
    {
        return true;
    }
    if (s.starts_with("remastered") || s.starts_with("remaster "))
        && s.bytes().any(|b| b.is_ascii_digit())
    {
        return true;
    }
    false
}

fn strip_bracketed_noise(input: &str) -> String {
    struct Frame {
        open: char,
        close: char,
        buf: String,
        out_len: usize,
    }

    let mut out = String::with_capacity(input.len());
    let mut stack: Vec<Frame> = Vec::new();

    for ch in input.chars() {
        let is_open = ch == '(' || ch == '[';
        match stack.last_mut() {
            Some(frame) => {
                if ch == frame.close {
                    let frame = stack.pop().unwrap();
                    /* Nested noise (#15): a bracket run that is itself a noise
                       tag, or that became empty after an inner noise tag was
                       stripped, is dropped. */
                    let empty = frame.buf.trim().is_empty();
                    if empty || is_noise_tag(&frame.buf) {
                        match stack.last_mut() {
                            Some(parent) => {
                                /* Drop the noise; also collapse the gap it left.*/
                                while parent.buf.ends_with(' ') || parent.buf.ends_with('\t') {
                                    parent.buf.pop();
                                }
                            }
                            None => {
                                out.truncate(frame.out_len);
                                while out.ends_with(' ') || out.ends_with('\t') {
                                    out.pop();
                                }
                            }
                        }
                    } else {
                        let mut piece = String::with_capacity(frame.buf.len() + 2);
                        piece.push(frame.open);
                        piece.push_str(&frame.buf);
                        piece.push(frame.close);
                        match stack.last_mut() {
                            Some(parent) => parent.buf.push_str(&piece),
                            None => out.push_str(&piece),
                        }
                    }
                } else if is_open {
                    stack.push(Frame {
                        open: ch,
                        close: if ch == '(' { ')' } else { ']' },
                        buf: String::new(),
                        out_len: out.len(),
                    });
                } else {
                    frame.buf.push(ch);
                }
            }
            None => {
                if is_open {
                    stack.push(Frame {
                        open: ch,
                        close: if ch == '(' { ')' } else { ']' },
                        buf: String::new(),
                        out_len: out.len(),
                    });
                } else {
                    out.push(ch);
                }
            }
        }
    }

    /* Unclosed bracket runs: emit verbatim, outermost first.*/
    for frame in stack {
        out.push(frame.open);
        out.push_str(&frame.buf);
    }

    out
}

fn strip_pipe_noise(input: &str) -> Cow<'_, str> {
    for (pipe_idx, _) in input.match_indices('|') {
        /* Only a bounded prefix after the pipe can be a noise tag (the
           longest checked prefix is 20 chars). Normalizing the whole
           suffix per pipe made a pipe-heavy title quadratic (finding 50). */
        let suffix = &input[pipe_idx + 1..];
        let end = suffix
            .char_indices()
            .nth(128)
            .map(|(i, _)| i)
            .unwrap_or(suffix.len());
        let after = normalize_ascii_spaces(&suffix[..end]);
        if after.starts_with("official music video")
            || after.starts_with("official video")
            || after.starts_with("official audio")
            || after.starts_with("official lyric")
            || after.starts_with("visualizer")
        {
            return Cow::Borrowed(input[..pipe_idx].trim_end());
        }
    }
    Cow::Borrowed(input)
}

pub fn clean_title(raw: &str) -> Cow<'_, str> {
    /* Cap input length (finding 50): real track titles are far below 512
       chars, and every later stage (bracket stack, pipe scan, noise-tag
       normalization) is then trivially bounded even for a crafted
       controller-supplied title of hundreds of KB. */
    let raw = match raw.char_indices().nth(512) {
        Some((idx, _)) => &raw[..idx],
        None => raw,
    };
    let step1 = strip_bracketed_noise(raw);
    let step2 = strip_pipe_noise(&step1);
    let trimmed = step2.trim();
    if trimmed == raw {
        /* Nothing stripped anywhere: avoid re-allocating. */
        Cow::Borrowed(raw)
    } else {
        Cow::Owned(trimmed.to_owned())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_clean_title() {
        assert_eq!(clean_title("Song Name (Official Music Video)"), "Song Name");
        assert_eq!(clean_title("Another Track [Audio]"), "Another Track");
        assert_eq!(clean_title("Hit Song | Official Video"), "Hit Song");
        assert_eq!(clean_title("Track (Official Lyric Video)"), "Track");
        assert_eq!(clean_title("Clean Title"), "Clean Title");
        /* Nested noise (#15). */
        assert_eq!(clean_title("Song ((Official Video))"), "Song");
        assert_eq!(clean_title("Song (Official (Music Video)) extra"), "Song (Official) extra");
        /* Non-noise remnants are preserved. */
        assert_eq!(clean_title("Song (feat. X) (Official Video)"), "Song (feat. X)");
        /* Unclosed brackets pass through. */
        assert_eq!(clean_title("Song (Unclosed"), "Song (Unclosed");
        /* Pipe-heavy / oversized titles are capped, not quadratic (#50). */
        assert!(clean_title(&"|".repeat(100_000)).len() <= 512);
        assert_eq!(clean_title("Song | Official Video"), "Song");
    }
}
