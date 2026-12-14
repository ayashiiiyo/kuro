use std::borrow::Cow;
use std::fmt;

use serde::de::{self, IgnoredAny, SeqAccess, Visitor};
use serde::{Deserialize, Deserializer, Serialize};

/* Response caps (audit run-2 finding 65). The Kotlin caller caps the
   DeepL body at 4 MB and only ever requests translations for at most
   2,000 lyric lines, but the old parser materialized every item in
   the translations array (~1.3M empty objects fit in 4 MB) plus a
   second collected Vec before the caller indexed by line. Cap the
   count during deserialization, draining the rest as IgnoredAny
   (same pattern as liriqo.rs), and bound each retained text. */
const MAX_TRANSLATIONS: usize = 2_000;
/* A translated lyric line is far below this; the cap only bounds
   retained copies of a crafted text field. */
const MAX_TRANSLATION_TEXT_CHARS: usize = 4_000;
/* Defense in depth mirroring the Kotlin caller's 4 MB body cap
   (LyricsRepository.MAX_RESPONSE_BYTES). */
const MAX_DEEPL_JSON_BYTES: usize = 4 * 1024 * 1024;

fn deserialize_translations<'de, D>(
    deserializer: D,
) -> Result<Option<Vec<DeepLTranslationItem>>, D::Error>
where
    D: Deserializer<'de>,
{
    struct TranslationsVisitor;

    impl<'de> Visitor<'de> for TranslationsVisitor {
        type Value = Option<Vec<DeepLTranslationItem>>;

        fn expecting(&self, formatter: &mut fmt::Formatter) -> fmt::Result {
            formatter.write_str("an optional array of translations")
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
            struct SeqVisitor;

            impl<'de> Visitor<'de> for SeqVisitor {
                type Value = Vec<DeepLTranslationItem>;

                fn expecting(&self, formatter: &mut fmt::Formatter) -> fmt::Result {
                    formatter.write_str("an array of translations")
                }

                fn visit_seq<A: SeqAccess<'de>>(
                    self,
                    mut seq: A,
                ) -> Result<Self::Value, A::Error> {
                    let mut out = Vec::with_capacity(
                        seq.size_hint().unwrap_or(0).min(MAX_TRANSLATIONS),
                    );
                    while out.len() < MAX_TRANSLATIONS {
                        match seq.next_element::<DeepLTranslationItem>()? {
                            Some(item) => out.push(item),
                            None => return Ok(out),
                        }
                    }
                    /* Past the cap: skip without allocating per item. */
                    while seq.next_element::<IgnoredAny>()?.is_some() {}
                    Ok(out)
                }
            }

            deserializer.deserialize_seq(SeqVisitor).map(Some)
        }
    }

    deserializer.deserialize_option(TranslationsVisitor)
}

fn deserialize_capped_text<'de, D>(deserializer: D) -> Result<String, D::Error>
where
    D: Deserializer<'de>,
{
    struct CappedTextVisitor;

    impl<'de> Visitor<'de> for CappedTextVisitor {
        type Value = String;

        fn expecting(&self, formatter: &mut fmt::Formatter) -> fmt::Result {
            formatter.write_str("a translation string")
        }

        fn visit_str<E: de::Error>(self, value: &str) -> Result<Self::Value, E> {
            Ok(match value.char_indices().nth(MAX_TRANSLATION_TEXT_CHARS) {
                Some((idx, _)) => value[..idx].to_string(),
                None => value.to_string(),
            })
        }

        fn visit_string<E: de::Error>(self, mut value: String) -> Result<Self::Value, E> {
            if let Some((idx, _)) = value.char_indices().nth(MAX_TRANSLATION_TEXT_CHARS) {
                value.truncate(idx);
            }
            Ok(value)
        }
    }

    deserializer.deserialize_string(CappedTextVisitor)
}

pub const ENDPOINT_FAL: &str = "https://oneshot.fal.free.deepl.com/v1/translate";
pub const ENDPOINT_KEF: &str = "https://oneshot.kef.free.deepl.com/v1/translate";
pub const USER_AGENT: &str = "DeepL/26.41.0 (com.deepl.mobiletranslator; build:264100; Android 14)";

#[derive(Serialize)]
struct DeepLRequest<'a> {
    text: &'a [String],
    target_lang: &'a str,
}

#[derive(Deserialize)]
struct DeepLTranslationItem {
    #[serde(default, deserialize_with = "deserialize_capped_text")]
    text: String,
}

#[derive(Deserialize)]
struct DeepLResponse {
    #[serde(default, deserialize_with = "deserialize_translations")]
    translations: Option<Vec<DeepLTranslationItem>>,
}

/** Builds JSON payload for DeepL Mobile batch translation request across supported languages. */
pub fn build_payload(texts: &[String], target_lang: &str) -> String {
    let trimmed = target_lang.trim();
    /* The free oneshot endpoint is case-sensitive and expects BCP-47-style
       codes: lowercase primary subtag ("id", "ja"), Titlecase script
       ("zh-Hans"), uppercase region ("pt-BR"). An uppercase code ("ID")
       is not rejected; it is silently ignored and the endpoint answers
       in English, which is how Indonesian lyrics used to come back in
       English. "in" is the Java locale alias for Indonesian. */
    let normalized_lang: Cow<'_, str> = if trimmed.is_empty() {
        /* No target language: echo request without translating (DeepL default source handling). */
        Cow::Borrowed("")
    } else if trimmed.eq_ignore_ascii_case("in") || trimmed.eq_ignore_ascii_case("id") {
        Cow::Borrowed("id")
    } else if trimmed.eq_ignore_ascii_case("zh") || trimmed.eq_ignore_ascii_case("zh-hans") {
        Cow::Borrowed("zh-Hans")
    } else if trimmed.eq_ignore_ascii_case("pt") || trimmed.eq_ignore_ascii_case("pt-br") {
        Cow::Borrowed("pt-BR")
    } else if trimmed.len() <= 5 && trimmed.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') {
        Cow::Owned(trimmed.to_ascii_lowercase())
    } else {
        Cow::Borrowed("")
    };

    if normalized_lang.is_empty() {
        /* Unknown/missing target: pass the texts through untouched. */
        return serde_json::to_string(texts).unwrap_or_else(|_| "[]".to_string());
    }

    let req = DeepLRequest {
        text: texts,
        target_lang: &normalized_lang,
    };

    serde_json::to_string(&req).unwrap_or_else(|_| "{\"text\":[],\"target_lang\":\"ID\"}".to_string())
}

/** Parses DeepL API response JSON and extracts translated strings. */
pub fn parse_response(response_json: &str) -> Vec<String> {
    if response_json.len() > MAX_DEEPL_JSON_BYTES || response_json.trim().is_empty() {
        return Vec::new();
    }

    match serde_json::from_str::<DeepLResponse>(response_json) {
        Ok(parsed) => {
            if let Some(items) = parsed.translations {
                items.into_iter().map(|item| item.text).collect()
            } else {
                Vec::new()
            }
        }
        Err(_) => Vec::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_build_payload() {
        let lines = vec!["Hello".to_string(), "World".to_string()];
        /* The oneshot endpoint ignores uppercase codes and answers in
           English, so the payload must carry lowercase/BCP-47 codes. */
        let json = build_payload(&lines, "id");
        assert!(json.contains("\"target_lang\":\"id\""));
        assert!(json.contains("Hello"));
        assert!(json.contains("World"));

        let json_upper = build_payload(&lines, "ID");
        assert!(json_upper.contains("\"target_lang\":\"id\""));

        let json_ja = build_payload(&lines, "JA");
        assert!(json_ja.contains("\"target_lang\":\"ja\""));

        let json_zh = build_payload(&lines, "zh");
        assert!(json_zh.contains("\"target_lang\":\"zh-Hans\""));

        let json_pt = build_payload(&lines, "pt");
        assert!(json_pt.contains("\"target_lang\":\"pt-BR\""));

        /* Empty target: no translation requested, texts pass through. */
        let json_empty = build_payload(&lines, "");
        assert!(!json_empty.contains("target_lang"));
        assert!(json_empty.contains("Hello"));
    }

    #[test]
    fn test_parse_response_capped_during_deserialize() {
        /* 3,000 empty items: only the first 2,000 are materialized,
           the rest are drained as IgnoredAny (finding 65). */
        let mut resp = String::from(r#"{"translations":["#);
        for i in 0..3_000 {
            if i > 0 {
                resp.push(',');
            }
            resp.push_str("{}");
        }
        resp.push_str("]}");
        assert_eq!(parse_response(&resp).len(), MAX_TRANSLATIONS);

        /* Missing/null translations keep the old empty result. */
        assert!(parse_response(r#"{}"#).is_empty());
        assert!(parse_response(r#"{"translations":null}"#).is_empty());
    }

    #[test]
    fn test_parse_response_text_capped_and_oversized_rejected() {
        let resp = format!(
            r#"{{"translations":[{{"text":"{}"}}]}}"#,
            "x".repeat(MAX_TRANSLATION_TEXT_CHARS + 1_000)
        );
        let res = parse_response(&resp);
        assert_eq!(res.len(), 1);
        assert_eq!(res[0].chars().count(), MAX_TRANSLATION_TEXT_CHARS);

        let mut resp = String::from(r#"{"translations":[{"text":"Halo"}]}"#);
        assert_eq!(parse_response(&resp).len(), 1);
        resp.push_str(&" ".repeat(MAX_DEEPL_JSON_BYTES));
        assert!(parse_response(&resp).is_empty());
    }

    #[test]
    fn test_parse_response() {
        let resp = r#"{"translations":[{"detected_source_language":"EN","text":"Halo"},{"detected_source_language":"EN","text":"Dunia"}]}"#;
        let res = parse_response(resp);
        assert_eq!(res.len(), 2);
        assert_eq!(res[0], "Halo");
        assert_eq!(res[1], "Dunia");
    }
}
