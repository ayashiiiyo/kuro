use serde::de::{self, IgnoredAny, SeqAccess, Visitor};
use serde::{Deserialize, Deserializer, Serialize};
use std::borrow::Cow;
use std::fmt;
use std::marker::PhantomData;

fn default_neg_one() -> i64 {
    -1
}

/* Deserialize an optional array keeping only the first `max` elements;
   the rest are drained as IgnoredAny so a crafted payload (e.g. ~1.3M
   empty timed-line objects inside the 4 MB body cap) is never
   materialized into structs before the post-parse caps run
   (finding F-8d56cfff88). Truncation keeps the same prefix the old
   take()/line-cap logic would have used. */
fn deserialize_capped_vec<'de, D, T>(
    deserializer: D,
    max: usize,
) -> Result<Option<Vec<T>>, D::Error>
where
    D: Deserializer<'de>,
    T: Deserialize<'de>,
{
    struct CappedVecVisitor<T> {
        max: usize,
        marker: PhantomData<fn() -> T>,
    }

    impl<'de, T> Visitor<'de> for CappedVecVisitor<T>
    where
        T: Deserialize<'de>,
    {
        type Value = Option<Vec<T>>;

        fn expecting(&self, formatter: &mut fmt::Formatter) -> fmt::Result {
            formatter.write_str("an optional array")
        }

        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }

        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }

        fn visit_some<D>(self, deserializer: D) -> Result<Self::Value, D::Error>
        where
            D: Deserializer<'de>,
        {
            struct SeqVisitor<T> {
                max: usize,
                marker: PhantomData<fn() -> T>,
            }

            impl<'de, T> Visitor<'de> for SeqVisitor<T>
            where
                T: Deserialize<'de>,
            {
                type Value = Vec<T>;

                fn expecting(&self, formatter: &mut fmt::Formatter) -> fmt::Result {
                    formatter.write_str("an array")
                }

                fn visit_seq<A: SeqAccess<'de>>(
                    self,
                    mut seq: A,
                ) -> Result<Self::Value, A::Error> {
                    let mut out =
                        Vec::with_capacity(seq.size_hint().unwrap_or(0).min(self.max));
                    while out.len() < self.max {
                        match seq.next_element()? {
                            Some(value) => out.push(value),
                            None => return Ok(out),
                        }
                    }
                    /* Past the cap: skip without allocating per element. */
                    while seq.next_element::<IgnoredAny>()?.is_some() {}
                    Ok(out)
                }
            }

            deserializer
                .deserialize_seq(SeqVisitor::<T> {
                    max: self.max,
                    marker: PhantomData,
                })
                .map(Some)
        }
    }

    deserializer.deserialize_option(CappedVecVisitor::<T> {
        max,
        marker: PhantomData,
    })
}

fn deserialize_tracks<'de, D>(deserializer: D) -> Result<Option<Vec<LiriqoTrack>>, D::Error>
where
    D: Deserializer<'de>,
{
    deserialize_capped_vec(deserializer, MAX_TRACKS)
}

fn deserialize_timed_lines<'de, D>(
    deserializer: D,
) -> Result<Option<Vec<LiriqoTimedLine>>, D::Error>
where
    D: Deserializer<'de>,
{
    deserialize_capped_vec(deserializer, MAX_LYRIC_LINES)
}

fn deserialize_netease_tokens<'de, D>(
    deserializer: D,
) -> Result<Option<Vec<NetEaseCreditToken>>, D::Error>
where
    D: Deserializer<'de>,
{
    deserialize_capped_vec(deserializer, MAX_LYRIC_LINES)
}

#[derive(Debug, Deserialize, Clone)]
pub struct LiriqoTimedLine {
    #[serde(default)]
    pub id: Option<usize>,
    #[serde(default)]
    pub text: String,
    #[serde(default = "default_neg_one")]
    pub start: i64,
    #[serde(default = "default_neg_one")]
    pub end: i64,
    /* Word-level timings are never read; skip them during parsing
       instead of materializing a Vec per line. */
    #[serde(default)]
    pub words: Option<IgnoredAny>,
    #[serde(default, rename = "isCue")]
    pub is_cue: Option<bool>,
    #[serde(default, rename = "isInstrumental")]
    pub is_instrumental: Option<bool>,
}

#[derive(Debug, Deserialize, Clone)]
pub struct LiriqoTrack {
    #[serde(default)]
    pub provider: String,
    #[serde(default, rename = "syncLevel")]
    pub sync_level: Option<String>,
    #[serde(default)]
    pub tier: Option<String>,
    #[serde(default, deserialize_with = "deserialize_timed_lines")]
    pub timed: Option<Vec<LiriqoTimedLine>>,
    #[serde(default)]
    pub plain: Option<String>,
    #[serde(default)]
    pub lrc: Option<String>,
    /* TTML is never read; skip it instead of copying the string. */
    #[serde(default)]
    pub ttml: Option<IgnoredAny>,
}

#[derive(Debug, Deserialize, Clone)]
pub struct LiriqoResponse {
    #[serde(default, rename = "videoId")]
    pub video_id: Option<String>,
    #[serde(default, deserialize_with = "deserialize_tracks")]
    pub tracks: Option<Vec<LiriqoTrack>>,
}

#[derive(Debug, Serialize, Deserialize, Clone)]
pub struct NormalizedLyricLine {
    pub time_ms: i64,
    pub text: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub end_time_ms: Option<i64>,
}

#[derive(Debug, Serialize, Deserialize, Clone)]
pub struct NormalizedLyrics {
    pub provider: String,
    pub is_synced: bool,
    pub lines: Vec<NormalizedLyricLine>,
}

#[derive(Debug, Deserialize)]
struct NetEaseCreditToken {
    #[serde(default)]
    tx: String,
}

#[derive(Debug, Deserialize)]
struct NetEaseJsonLine {
    #[serde(default)]
    t: Option<i64>,
    /* Capped during deserialization, not just by the take() at the
       join site, so a crafted token array is not fully materialized
       first (primitive X-6377a7276c). */
    #[serde(default, deserialize_with = "deserialize_netease_tokens")]
    c: Option<Vec<NetEaseCreditToken>>,
}

/* Bounds against crafted lyric payloads (finding 6), mirroring the Kotlin
   LrcParser caps: timestamps per line, total lines, and per-line text. */
const MAX_LYRIC_LINES: usize = 2_000;
const MAX_TIMESTAMPS_PER_LINE: usize = 16;
const MAX_LYRIC_TEXT_CHARS: usize = 2_000;
/* Tracks kept per response; enforced while deserializing (was take(32)
   after full materialization). */
const MAX_TRACKS: usize = 32;
/* Defense in depth mirroring the Kotlin caller's 4 MB response-body cap
   (LyricsRepository.MAX_RESPONSE_BYTES), in case a future caller hands
   this parser an uncapped string. */
const MAX_LIRIQO_JSON_BYTES: usize = 4 * 1024 * 1024;

const PROVIDER_RANK: &[&str] = &[
    "apple_music_liriqo",
    "musixmatch",
    "unison_community",
    "netease",
    "kugou_legato",
    "qq_portato",
    "lrclib",
    "ytm_line",
];

fn provider_rank(provider: &str) -> usize {
    PROVIDER_RANK
        .iter()
        .position(|&p| p == provider)
        .unwrap_or(99)
}

fn unwrap_netease_json_line(text: &str) -> Option<(Option<i64>, Option<String>)> {
    let t = text.trim();
    if !t.starts_with('{') || !t.ends_with('}') {
        return None;
    }
    /* Parse the JSON exactly once and hand the result to the caller; earlier
       code re-parsed the same string on every subsequent check. */
    let parsed: Option<NetEaseJsonLine> = serde_json::from_str::<NetEaseJsonLine>(t).ok();
    match parsed {
        Some(p) if p.c.is_some() => {
            let joined: String = p
                .c
                .unwrap_or_default()
                .into_iter()
                .take(MAX_LYRIC_LINES)
                .map(|tok| tok.tx)
                .collect();
            Some((p.t, Some(joined.trim().to_string())))
        }
        /* JSON-shaped but not a NetEase token line: no unwrap possible. */
        _ => Some((None, None)),
    }
}

fn starts_with_ignore_ascii_case(hay: &str, prefix: &str) -> bool {
    /* Byte-slice compare: indexing the &str at prefix.len() would
       panic (panic = abort) when that offset falls inside a
       multi-byte character of an untrusted lyric line. */
    hay.as_bytes()
        .get(..prefix.len())
        .map_or(false, |head| head.eq_ignore_ascii_case(prefix.as_bytes()))
}

fn contains_ignore_ascii_case(hay: &str, needle: &str) -> bool {
    let h = hay.as_bytes();
    let n = needle.as_bytes();
    if n.is_empty() || h.len() < n.len() {
        return false;
    }
    /* ASCII-only fold: UTF-8 continuation bytes (>= 0x80) never equal an ASCII
       needle byte, so byte-level scanning cannot match mid-character. */
    let first = n[0].to_ascii_lowercase();
    let mut i = 0;
    while i <= h.len() - n.len() {
        if h[i].to_ascii_lowercase() == first {
            let mut j = 1;
            while j < n.len() && h[i + j].to_ascii_lowercase() == n[j].to_ascii_lowercase() {
                j += 1;
            }
            if j == n.len() {
                return true;
            }
        }
        i += 1;
    }
    false
}

/* Junk heuristics on already-trimmed, already-unwrapped text. Runs without
   allocating (no to_lowercase copy per lyric line). */
fn is_junk_text(t: &str) -> bool {
    if t.is_empty() {
        return true;
    }
    if (t.starts_with('{') && t.ends_with('}'))
        || t.contains("\"tx\":")
        || t.contains("\"c\":[")
    {
        return true;
    }
    if t.starts_with("——") || t.starts_with("···") {
        return true;
    }
    /* CJK markers are case-stable: match directly, no allocation. */
    if t.contains("纯音乐")
        || t.contains("请欣赏")
        || t.contains("无歌词")
        || t.contains("純音樂")
        || t.contains("版权所有")
        || contains_ignore_ascii_case(t, "instrumental")
        || contains_ignore_ascii_case(t, "translation provided")
        || contains_ignore_ascii_case(t, "lirik tidak tersedia")
    {
        return true;
    }
    if starts_with_ignore_ascii_case(t, "written by")
        || starts_with_ignore_ascii_case(t, "produced by")
        || starts_with_ignore_ascii_case(t, "composed by")
        || starts_with_ignore_ascii_case(t, "arranged by")
        || starts_with_ignore_ascii_case(t, "lyrics by")
        || starts_with_ignore_ascii_case(t, "lyricist")
        || starts_with_ignore_ascii_case(t, "composer")
        || starts_with_ignore_ascii_case(t, "arranger")
        || starts_with_ignore_ascii_case(t, "penulis lirik")
        || starts_with_ignore_ascii_case(t, "komposer")
        || starts_with_ignore_ascii_case(t, "aransemen")
        || starts_with_ignore_ascii_case(t, "produser")
        || t.starts_with("作词")
        || t.starts_with("作詞")
        || t.starts_with("作曲")
        || t.starts_with("编曲")
        || t.starts_with("編曲")
        || t.starts_with("词曲")
        || t.starts_with("制作人")
        || t.starts_with("製作人")
        || t.starts_with("和声")
        || t.starts_with("混音")
        || t.starts_with("母带")
        || t.starts_with("录音")
        || t.starts_with("吉他")
        || t.starts_with("贝斯")
        || t.starts_with("鼓")
        || t.starts_with("弦乐")
        || t.starts_with("演唱")
        || t.starts_with("原唱")
        || t.starts_with("出品")
        || t.starts_with("发行")
        || t.starts_with("词:")
        || t.starts_with("词：")
        || t.starts_with("曲:")
        || t.starts_with("曲：")
        || t.starts_with("编:")
        || t.starts_with("编：")
    {
        return true;
    }
    false
}

fn truncate_lyric_text(text: String) -> String {
    match text.char_indices().nth(MAX_LYRIC_TEXT_CHARS) {
        Some((idx, _)) => text[..idx].to_string(),
        None => text,
    }
}

fn sanitize_lyric_line_text(raw: &str) -> Option<(Option<i64>, String)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    match unwrap_netease_json_line(trimmed) {
        /* Not JSON-shaped: plain lyric text. */
        None => {
            if is_junk_text(trimmed) {
                None
            } else {
                Some((None, truncate_lyric_text(trimmed.to_string())))
            }
        }
        Some((json_time, unwrapped)) => match unwrapped {
            Some(text) => {
                if text.is_empty() || is_junk_text(text.trim()) {
                    None
                } else {
                    Some((json_time, truncate_lyric_text(text)))
                }
            }
            /* JSON-shaped but not a NetEase token line: fall back to junk check. */
            None => {
                if is_junk_text(trimmed) {
                    None
                } else {
                    Some((json_time, truncate_lyric_text(trimmed.to_string())))
                }
            }
        },
    }
}

/* Coverage-aware candidate score (Batch 3). Tier alone used to let
   a 1-line syllable candidate (1000) beat a complete line-synced
   lyric (500), and that truncated winner was then cached as final.
   Now the tier bases are closer, completeness adds a bonus, and a
   synced candidate that does not cover the song (<4 lines, or last
   timestamp under 40% of a known duration, or far past its end) is
   demoted below plain: it is only returned when nothing else
   exists, and the Kotlin side rejects it as non-final. */
fn candidate_score(
    tier_base: i32,
    provider_rank: i32,
    is_synced: bool,
    lines: &[NormalizedLyricLine],
    duration_ms: i64,
) -> i32 {
    let non_blank = lines.iter().filter(|l| !l.text.trim().is_empty()).count();
    if is_synced {
        let last_ms = lines.iter().map(|l| l.time_ms).max().unwrap_or(0);
        let covers = non_blank >= 4
            && last_ms > 0
            && (duration_ms <= 0
                || (last_ms >= duration_ms.saturating_mul(2) / 5
                    && last_ms <= duration_ms.saturating_add(15_000)));
        if !covers {
            return 40 - provider_rank;
        }
        let line_bonus = (non_blank.min(50) as i32) * 2;
        let coverage_bonus = if duration_ms > 0 && last_ms >= duration_ms.saturating_mul(4) / 5 {
            50
        } else {
            0
        };
        tier_base + line_bonus + coverage_bonus - provider_rank
    } else {
        if non_blank < 4 {
            return 30 - provider_rank;
        }
        tier_base + (non_blank.min(50) as i32) - provider_rank
    }
}

pub fn parse_liriqo_response(json_str: &str, duration_ms: i64) -> Option<NormalizedLyrics> {
    if json_str.len() > MAX_LIRIQO_JSON_BYTES || json_str.trim().is_empty() {
        return None;
    }

    let parsed: LiriqoResponse = serde_json::from_str(json_str).ok()?;
    let tracks = parsed.tracks?;
    if tracks.is_empty() {
        return None;
    }

    /* Best candidate so far: (score, is_synced, provider, lines).
       Only one expanded candidate is retained; losers are dropped as soon
       as they are scored, so retained memory stays bounded by a single
       candidate instead of growing with every track in the response.
       Ties keep the earliest candidate, matching the previous stable
       sort by descending score. */
    let mut best: Option<(i32, bool, String, Vec<NormalizedLyricLine>)> = None;

    for track in tracks.into_iter().take(MAX_TRACKS) {
        let p_rank = provider_rank(&track.provider) as i32;

        /* Highest score this track could reach is the syllable/word
           timed tier plus full completeness bonuses. If it cannot
           beat the current best, skip expanding it. */
        if let Some((best_score, _, _, _)) = &best {
            if 550 - p_rank <= *best_score {
                continue;
            }
        }
        let is_syllable_or_word = track.sync_level.as_deref() == Some("syllable")
            || track.sync_level.as_deref() == Some("word");

        /* Priority 1: Parsed timed lines */
        if let Some(timed) = track.timed {
            if !timed.is_empty() {
                let mut valid_lines: Vec<NormalizedLyricLine> = Vec::new();
                for line in timed {
                    if valid_lines.len() >= MAX_LYRIC_LINES {
                        break;
                    }
                    if line.is_instrumental == Some(true) || line.is_cue == Some(true) {
                        continue;
                    }
                    let (_, clean_text) = match sanitize_lyric_line_text(&line.text) {
                        Some(pair) => pair,
                        None => continue,
                    };
                    if line.start < 0 {
                        continue;
                    }
                    /* Fits duration guard: skip line if starts > 10s after track duration */
                    if duration_ms > 0 && line.start > duration_ms.saturating_add(10_000) {
                        continue;
                    }

                    valid_lines.push(NormalizedLyricLine {
                        time_ms: line.start,
                        text: clean_text,
                        end_time_ms: if line.end > line.start { Some(line.end) } else { None },
                    });
                }

                if !valid_lines.is_empty() {
                    valid_lines.sort_by_key(|l| l.time_ms);
                    let score = candidate_score(
                        if is_syllable_or_word { 400 } else { 300 },
                        p_rank,
                        true,
                        &valid_lines,
                        duration_ms,
                    );
                    if best.as_ref().map_or(true, |(best_score, _, _, _)| score > *best_score) {
                        best = Some((score, true, track.provider.clone(), valid_lines));
                    }
                    continue;
                }
            }
        }

        /* Priority 2: Standard LRC fallback if timed was absent */
        if let Some(lrc_str) = track.lrc {
            if !lrc_str.trim().is_empty() {
                let mut valid_lines = parse_lrc_lines(&lrc_str, duration_ms);
                if !valid_lines.is_empty() {
                    valid_lines.sort_by_key(|l| l.time_ms);
                    let score =
                        candidate_score(200, p_rank, true, &valid_lines, duration_ms);
                    if best.as_ref().map_or(true, |(best_score, _, _, _)| score > *best_score) {
                        best = Some((score, true, track.provider.clone(), valid_lines));
                    }
                    continue;
                }
            }
        }

        /* Priority 3: Plain text fallback */
        if let Some(plain_str) = track.plain {
            if !plain_str.trim().is_empty() {
                let mut valid_lines: Vec<NormalizedLyricLine> = Vec::new();
                for line in plain_str.lines() {
                    if valid_lines.len() >= MAX_LYRIC_LINES {
                        break;
                    }
                    if let Some((_, clean_text)) = sanitize_lyric_line_text(line) {
                        valid_lines.push(NormalizedLyricLine {
                            time_ms: 0,
                            text: clean_text,
                            end_time_ms: None,
                        });
                    }
                }
                if !valid_lines.is_empty() {
                    let score =
                        candidate_score(100, p_rank, false, &valid_lines, duration_ms);
                    if best.as_ref().map_or(true, |(best_score, _, _, _)| score > *best_score) {
                        best = Some((score, false, track.provider.clone(), valid_lines));
                    }
                }
            }
        }
    }

    let best = best?;

    Some(NormalizedLyrics {
        provider: best.2,
        is_synced: best.1,
        lines: best.3,
    })
}

/* One "[offset:...]" line, clamped to a day. A value with more
   digits than an i64 holds is a huge offset, not zero: clamp it
   by sign instead of dropping the shift. None = not an offset
   line, or a malformed value. */
fn parse_lrc_offset(trimmed: &str) -> Option<i64> {
    if !starts_with_ignore_ascii_case(trimmed, "[offset:") || !trimmed.ends_with(']') {
        return None;
    }
    let val = trimmed[8..trimmed.len() - 1].trim();
    let (sign, digits) = match val.strip_prefix('-') {
        Some(rest) => (-1i64, rest),
        None => (1i64, val.strip_prefix('+').unwrap_or(val)),
    };
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let significant = digits.trim_start_matches('0');
    if significant.len() > 18 {
        return Some(sign * 86_400_000);
    }
    let magnitude: i64 = significant.parse().ok()?;
    Some(sign * magnitude.min(86_400_000))
}

fn parse_lrc_lines(lrc: &str, duration_ms: i64) -> Vec<NormalizedLyricLine> {
    let mut lines = Vec::new();
    /* The offset applies to the whole file wherever the tag sits
       (matching the Kotlin parser, which searches the full text),
       not only to lines after it. First valid tag wins. */
    let offset_ms: i64 = lrc
        .lines()
        .map(str::trim)
        .filter(|line| line.len() <= 16 * 1024)
        .find_map(parse_lrc_offset)
        .unwrap_or(0);

    for raw_line in lrc.lines() {
        if lines.len() >= MAX_LYRIC_LINES {
            break;
        }
        let trimmed = raw_line.trim();
        /* A single line far beyond tag+text size is crafted; skip it rather
           than scanning/cloning it. */
        if trimmed.len() > 16 * 1024 {
            continue;
        }
        /* ASCII-case-insensitive prefix checks without a lowercase copy. */
        if starts_with_ignore_ascii_case(trimmed, "[offset:") && trimmed.ends_with(']') {
            continue;
        }
        if trimmed.is_empty()
            || starts_with_ignore_ascii_case(trimmed, "[ti:")
            || starts_with_ignore_ascii_case(trimmed, "[ar:")
            || starts_with_ignore_ascii_case(trimmed, "[al:")
            || starts_with_ignore_ascii_case(trimmed, "[by:")
        {
            continue;
        }

        if trimmed.starts_with('{') && trimmed.ends_with('}') {
            if let Some((Some(json_time), clean_text)) = sanitize_lyric_line_text(trimmed) {
                /* Same offset shift as timestamp tags (Kotlin parity);
                   saturating so a crafted t cannot wrap to 0. */
                let shifted = json_time.saturating_add(offset_ms).max(0);
                if duration_ms <= 0 || shifted <= duration_ms.saturating_add(10_000) {
                    lines.push(NormalizedLyricLine {
                        time_ms: shifted,
                        text: clean_text,
                        end_time_ms: None,
                    });
                }
            }
            continue;
        }

        let mut rest = trimmed;
        let mut timestamps = Vec::new();
        let mut tag_count = 0usize;
        let mut too_many_tags = false;
        while rest.starts_with('[') {
            if let Some(close_bracket) = rest.find(']') {
                let tag = &rest[1..close_bracket];
                if let Some(ts) = parse_lrc_timestamp(tag) {
                    tag_count += 1;
                    /* Keep only the first MAX_TIMESTAMPS_PER_LINE for
                       expansion (one full-text clone each), but keep
                       consuming tags so `rest` reaches the lyric text.
                       Past 64 tags the line is crafted: drop it. */
                    if tag_count > 64 {
                        too_many_tags = true;
                        break;
                    }
                    if timestamps.len() < MAX_TIMESTAMPS_PER_LINE {
                        timestamps.push(ts.saturating_add(offset_ms).max(0));
                    }
                    rest = &rest[close_bracket + 1..];
                    continue;
                }
            }
            break;
        }

        if too_many_tags || timestamps.is_empty() {
            continue;
        }

        let raw_text = rest.trim();
        let (_, mut clean_text) = match sanitize_lyric_line_text(raw_text) {
            Some(pair) => pair,
            None => continue,
        };

        /* Clone per timestamp is unavoidable for duplicates, but the last kept
           line can own the String outright (#20). */
        let kept: Vec<i64> = timestamps
            .into_iter()
            .filter(|&t| duration_ms <= 0 || t <= duration_ms.saturating_add(10_000))
            .collect();
        let last_idx = kept.len().saturating_sub(1);
        for (i, time_ms) in kept.into_iter().enumerate() {
            if lines.len() >= MAX_LYRIC_LINES {
                break;
            }
            let text = if i == last_idx {
                std::mem::take(&mut clean_text)
            } else {
                clean_text.clone()
            };
            lines.push(NormalizedLyricLine {
                time_ms,
                text,
                end_time_ms: None,
            });
        }
    }
    lines
}

fn parse_lrc_timestamp(tag: &str) -> Option<i64> {
    /* Iterate split without collecting a Vec per timestamp (#22). */
    let mut it = tag.split(':');
    let first = it.next()?;
    let second = it.next()?;
    let third = it.next();
    if it.next().is_some() {
        return None;
    }

    let lead: i64 = first.trim().parse().ok()?;
    if lead < 0 {
        return None;
    }

    /* Parse one "[ss]" or "[ss.frac]" field: digits-only seconds plus an
       optional fractional part (ASCII digits enforced, so no negatives). */
    fn sec_field(field: &str) -> Option<(i64, i64)> {
        let f = field.trim();
        match f.split_once('.') {
            Some((s, frac)) => {
                if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
                    return None;
                }
                let sec: i64 = s.parse().ok()?;
                if sec >= 60 {
                    return None;
                }
                Some((sec, parse_frac_ms(frac.trim())?))
            }
            None => {
                if f.is_empty() || !f.bytes().all(|b| b.is_ascii_digit()) {
                    return None;
                }
                let sec: i64 = f.parse().ok()?;
                if sec >= 60 {
                    return None;
                }
                Some((sec, 0))
            }
        }
    }

    let (total_sec, frac) = match third {
        /* Three parts = [h:m:s] or [h:m:s.frac]: handle hours explicitly
           instead of misreading the middle field as seconds (#19). */
        Some(third) => {
            let m_field = second.trim();
            if m_field.is_empty() || !m_field.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            let m: i64 = m_field.parse().ok()?;
            if m >= 60 {
                return None;
            }
            let (s, f) = sec_field(third)?;
            let base = lead.checked_mul(3600)?.checked_add(m.checked_mul(60)?)?;
            (base.checked_add(s)?, f)
        }
        /* Two parts = [m:ss] or [m:ss.frac]. */
        None => {
            let (s, f) = sec_field(second)?;
            (lead.checked_mul(60)?.checked_add(s)?, f)
        }
    };

    total_sec.checked_mul(1_000)?.checked_add(frac)
}

fn parse_frac_ms(frac_str: &str) -> Option<i64> {
    if frac_str.is_empty() {
        return Some(0);
    }
    let v: i64 = frac_str.parse().ok()?;
    if v < 0 {
        return None;
    }
    /* Scale fractional digits to milliseconds: "5" -> 500ms, "50" -> 500ms,
       "500" -> 500ms; >3 digits keep scaling ("0500" -> 500ms) instead of
       collapsing to 0 (#18). */
    let digits = frac_str.len() as u32;
    if digits <= 3 {
        match digits {
            1 => v.checked_mul(100),
            2 => v.checked_mul(10),
            _ => Some(v),
        }
    } else {
        let ten_pow = 10i64.checked_pow(digits - 3)?;
        v.checked_div(ten_pow)
    }
}

pub fn pack_lyrics(lyrics: &NormalizedLyrics) -> String {
    if lyrics.lines.is_empty() {
        return String::new();
    }
    let mut out = String::with_capacity(lyrics.lines.len() * 64 + 32);
    out.push_str(if lyrics.is_synced { "1" } else { "0" });
    out.push('\x1F');
    /* The provider string is untrusted payload: it must not inject
       packed-format separators or extra rows. */
    let clean_provider: Cow<str> = if lyrics.provider.contains(['\x1F', '\n', '\r']) {
        Cow::Owned(lyrics.provider.replace(['\x1F', '\n', '\r'], " "))
    } else {
        Cow::Borrowed(&lyrics.provider)
    };
    out.push_str(&clean_provider);
    for line in lyrics.lines.iter().take(MAX_LYRIC_LINES) {
        out.push('\n');
        out.push_str(&line.time_ms.to_string());
        out.push('\x1F');
        if let Some(end_ms) = line.end_time_ms {
            out.push_str(&end_ms.to_string());
        }
        out.push('\x1F');
        /* Contains-check first: clean lines are borrowed instead of
           copied by replace(); dirty lines go through the exact
           same replace, so output is byte-identical either way. */
        let clean_txt: Cow<str> = if line.text.contains(['\x1F', '\n', '\r']) {
            Cow::Owned(line.text.replace(['\x1F', '\n', '\r'], " "))
        } else {
            Cow::Borrowed(&line.text)
        };
        out.push_str(&clean_txt);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::{
        parse_liriqo_response, parse_lrc_lines, unwrap_netease_json_line,
        MAX_LIRIQO_JSON_BYTES,
    };

    #[test]
    fn test_multi_timestamp_expansion_is_capped() {
        let mut lrc = String::new();
        for i in 0..100 {
            lrc.push_str(&format!("[0:{:02}]", i % 60));
        }
        lrc.push_str("hello");
        /* Crafted line (>64 tags) is dropped, not expanded. */
        assert!(parse_lrc_lines(&lrc, 0).is_empty());

        let chorus = "[0:01][0:02][0:03]hello";
        assert_eq!(parse_lrc_lines(chorus, 0).len(), 3);
    }

    #[test]
    fn test_normal_response_still_parses() {
        let json = r#"{"videoId":"abc","tracks":[{"provider":"musixmatch",
            "syncLevel":"line","ttml":"<tt>ignored</tt>",
            "timed":[{"text":"la la","start":1000,"end":2000,
                      "words":[{"text":"la","start":1000,"end":1500}]}]}]}"#;
        let parsed = parse_liriqo_response(json, 0).expect("normal response");
        assert_eq!(parsed.provider, "musixmatch");
        assert!(parsed.is_synced);
        assert_eq!(parsed.lines.len(), 1);
        assert_eq!(parsed.lines[0].text, "la la");
        assert_eq!(parsed.lines[0].time_ms, 1000);
        assert_eq!(parsed.lines[0].end_time_ms, Some(2000));
    }

    #[test]
    fn test_tracks_truncated_at_32_during_deserialize() {
        /* The only usable track sits past the cap: it must not be seen. */
        let mut json = String::from(r#"{"tracks":["#);
        for _ in 0..32 {
            json.push_str("{},");
        }
        json.push_str(r#"{"provider":"lrclib","plain":"hello world"}]}"#);
        assert!(parse_liriqo_response(&json, 0).is_none());

        /* Same track inside the cap parses as before. */
        let json = r#"{"tracks":[{},{"provider":"lrclib","plain":"hello world"}]}"#;
        assert!(parse_liriqo_response(json, 0).is_some());
    }

    #[test]
    fn test_timed_lines_truncated_at_2000_during_deserialize() {
        /* 2000 instrumental lines fill the cap; the valid line after
           them is drained as IgnoredAny, never materialized. */
        let mut json = String::from(
            r#"{"tracks":[{"provider":"musixmatch","timed":["#,
        );
        for _ in 0..2000 {
            json.push_str(r#"{"text":"x","start":0,"isInstrumental":true},"#);
        }
        json.push_str(r#"{"text":"too late","start":1000}]}]}"#);
        assert!(parse_liriqo_response(&json, 0).is_none());
    }

    #[test]
    fn test_oversized_json_rejected() {
        /* Valid JSON padded past the cap with trailing whitespace. */
        let mut json =
            String::from(r#"{"tracks":[{"provider":"lrclib","plain":"hello world"}]}"#);
        assert!(parse_liriqo_response(&json, 0).is_some());
        json.push_str(&" ".repeat(MAX_LIRIQO_JSON_BYTES));
        assert!(parse_liriqo_response(&json, 0).is_none());
    }

    #[test]
    fn test_best_candidate_replaces_only_on_higher_score() {
        /* Plain lrclib first, timed musixmatch later: higher score wins. */
        let json = r#"{"tracks":[
            {"provider":"lrclib","plain":"plain line"},
            {"provider":"musixmatch","syncLevel":"line",
             "timed":[{"text":"timed line","start":1000,"end":2000}]}
        ]}"#;
        let parsed = parse_liriqo_response(json, 0).expect("best candidate");
        assert_eq!(parsed.provider, "musixmatch");
        assert_eq!(parsed.lines[0].text, "timed line");

        /* Equal scores keep the earliest candidate, as the old stable
           sort by descending score did. */
        let json = r#"{"tracks":[
            {"provider":"lrclib","plain":"first line"},
            {"provider":"lrclib","plain":"second line"}
        ]}"#;
        let parsed = parse_liriqo_response(json, 0).expect("tie candidate");
        assert_eq!(parsed.lines[0].text, "first line");
    }

    #[test]
    fn test_complete_line_lyrics_beat_one_line_syllable() {
        /* Batch 3: a 1-line syllable candidate must not beat a
           complete line-synced lyric for a 3-minute song. */
        let mut timed = String::new();
        for i in 0..30 {
            timed.push_str(&format!(
                "{{\"text\":\"line {}\",\"start\":{}}},",
                i,
                i * 6000
            ));
        }
        timed.pop();
        let json = format!(
            "{{\"tracks\":[{{\"provider\":\"apple_music_liriqo\",\"syncLevel\":\"syllable\",\"timed\":[{{\"text\":\"only\",\"start\":1000}}]}},{{\"provider\":\"lrclib\",\"syncLevel\":\"line\",\"timed\":[{}]}}]}}",
            timed
        );
        let parsed = parse_liriqo_response(&json, 180_000).expect("complete candidate");
        assert_eq!(parsed.provider, "lrclib");
        assert_eq!(parsed.lines.len(), 30);
    }

    #[test]
    fn test_plain_beats_truncated_synced() {
        /* Synced lines covering only the first seconds of a long
           song are demoted below a complete plain lyric. */
        let json = r#"{"tracks":[
            {"provider":"musixmatch","syncLevel":"line","timed":[
                {"text":"a","start":1000},{"text":"b","start":2000},
                {"text":"c","start":3000},{"text":"d","start":4000}]},
            {"provider":"lrclib","plain":"one\ntwo\nthree\nfour\nfive\nsix"}
        ]}"#;
        let parsed = parse_liriqo_response(json, 240_000).expect("plain candidate");
        assert_eq!(parsed.provider, "lrclib");
        assert!(!parsed.is_synced);
    }

    #[test]
    fn test_lrc_long_minutes_and_offset_clamp() {
        /* >=100 minutes parses; a late offset tag still shifts
           earlier lines; an offset past i64 clamps by sign
           instead of vanishing or wrapping timestamps to 0. */
        let lines = parse_lrc_lines("[100:00.00]late\n[offset:500]", 0);
        assert_eq!(lines.len(), 1);
        assert_eq!(lines[0].time_ms, 6_000_500);

        let lines = parse_lrc_lines(
            "[offset:99999999999999999999999]\n[0:01]hello",
            0,
        );
        assert_eq!(lines[0].time_ms, 86_401_000);

        let lines = parse_lrc_lines(
            "[offset:-99999999999999999999999]\n[0:01]hello",
            0,
        );
        assert_eq!(lines[0].time_ms, 0);

        /* Seconds >= 60 are not a timestamp. */
        assert!(parse_lrc_lines("[03:99]hello", 0).is_empty());
    }

    #[test]
    fn test_netease_tokens_capped_during_deserialize() {
        let mut line = String::from(r#"{"t":1000,"c":["#);
        for _ in 0..3000 {
            line.push_str(r#"{"tx":"a"},"#);
        }
        line.push_str(r#"{"tx":"b"}]}"#);
        let (time, text) = unwrap_netease_json_line(&line).expect("netease line");
        assert_eq!(time, Some(1000));
        assert_eq!(text.expect("joined text").len(), 2000);
    }
}
