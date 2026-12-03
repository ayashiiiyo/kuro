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
    /* DeepL expects uppercase codes ("ID", "JA"); "in" is the Java locale alias for Indonesian. */
    let normalized_lang = if trimmed.is_empty() {
        /* No target language: echo request without translating (DeepL default source handling). */
        ""
    } else if trimmed.eq_ignore_ascii_case("in") {
        "ID"
    } else {
        /* Uppercase ASCII codes ("ID", "JA", "EN", "PT-BR") without a per-call
           String allocation; fixed buffer covers codes up to 5 chars. */
        if trimmed.len() <= 5 && trimmed.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') {
            let mut buf = [0u8; 5];
            buf[..trimmed.len()].copy_from_slice(trimmed.as_bytes());
            for b in buf[..trimmed.len()].iter_mut() {
                b.make_ascii_uppercase();
            }
            std::str::from_utf8(&buf[..trimmed.len()]).unwrap_or("")
        } else {
            ""
        }
    };

    if normalized_lang.is_empty() {
        /* Unknown/missing target: pass the texts through untouched. */
        return serde_json::to_string(texts).unwrap_or_else(|_| "[]".to_string());
    }

    let req = DeepLRequest {
        text: texts,
        target_lang: normalized_lang,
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
        let json = build_payload(&lines, "id");
        assert!(json.contains("\"target_lang\":\"ID\""));
        assert!(json.contains("Hello"));
        assert!(json.contains("World"));

        let json_ja = build_payload(&lines, "JA");
        assert!(json_ja.contains("\"target_lang\":\"JA\""));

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
