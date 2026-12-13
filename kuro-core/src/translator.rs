use std::borrow::Cow;

use serde::{Deserialize, Serialize};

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
    #[serde(default)]
    text: String,
}

#[derive(Deserialize)]
struct DeepLResponse {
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
    if response_json.trim().is_empty() {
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
    fn test_parse_response() {
        let resp = r#"{"translations":[{"detected_source_language":"EN","text":"Halo"},{"detected_source_language":"EN","text":"Dunia"}]}"#;
        let res = parse_response(resp);
        assert_eq!(res.len(), 2);
        assert_eq!(res[0], "Halo");
        assert_eq!(res[1], "Dunia");
    }
}
