use crate::source_key;
use serde_json::{json, Map, Value};

const REASONS: &[&str] = &[
    "CONNECTION",
    "RECEIVE_TIMEOUT",
    "FIREWALL_BLOCKED",
    "DNS",
    "TLS_CERTIFICATE",
    "TLS_HANDSHAKE",
    "TLS_HANDSHAKE_TERMINATED",
    "CONNECT_TIMEOUT",
    "SEND_TIMEOUT",
    "RESPONSE_STREAM",
    "NETWORK",
    "UPSTREAM_EMPTY",
    "NO_VIDEO",
    "EMPTY_RESULT",
    "CONTENT_FILTERED",
    "SEARCH_ONLY",
];

const HTTP_METHODS: &[&str] = &["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"];

fn safe_action(value: &str) -> Option<&str> {
    let bytes = value.as_bytes();
    if bytes.is_empty() || bytes.len() > 32 || !bytes[0].is_ascii_alphabetic() {
        return None;
    }
    if bytes
        .iter()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
    {
        Some(value)
    } else {
        None
    }
}

fn safe_code(value: &str) -> Option<String> {
    let upper = value.to_ascii_uppercase();
    if upper.is_empty() || upper.len() > 32 {
        return None;
    }
    if upper
        .as_bytes()
        .iter()
        .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit() || *b == b'_')
    {
        Some(upper)
    } else {
        None
    }
}

fn safe_reason(value: &str) -> Option<&str> {
    REASONS.iter().copied().find(|item| *item == value)
}

fn safe_host(value: &str) -> Option<String> {
    let host = value.to_ascii_lowercase();
    if host.is_empty() || host.len() > 253 || !host.bytes().any(|b| b.is_ascii_alphabetic()) {
        return None;
    }
    if !host
        .bytes()
        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'.' | b'-'))
    {
        return None;
    }
    for label in host.split('.') {
        if label.is_empty() || label.len() > 63 {
            return None;
        }
        let bytes = label.as_bytes();
        if !bytes[0].is_ascii_alphanumeric() || !bytes[bytes.len() - 1].is_ascii_alphanumeric() {
            return None;
        }
    }
    Some(host)
}

fn safe_request_id(value: &Value) -> Option<String> {
    let text = match value {
        Value::String(text) => text.clone(),
        Value::Number(number) => number.to_string(),
        _ => return None,
    };
    if !text.is_empty() && text.len() <= 12 && text.bytes().all(|b| b.is_ascii_digit()) {
        Some(text)
    } else {
        None
    }
}

fn safe_method(value: &str) -> Option<&str> {
    let upper = match HTTP_METHODS.iter().copied().find(|m| *m == value) {
        Some(method) => method,
        None => return None,
    };
    Some(upper)
}

fn safe_transport(value: &str) -> Option<&str> {
    match value {
        "native" | "browser" => Some(value),
        _ => None,
    }
}

fn safe_cache_hit(value: &str) -> Option<&str> {
    match value {
        "hit" | "miss" => Some(value),
        _ => None,
    }
}

fn insert_opt(object: &mut Map<String, Value>, key: &str, value: Option<Value>) {
    if let Some(value) = value {
        object.insert(key.to_owned(), value);
    }
}

/// 把 JS 返回结果净化为宿主白名单事件；未知字段一律丢弃。
pub fn source_event(source: &str, method: &str, elapsed_ms: u64, result: &Value) -> Value {
    let mut event = Map::new();
    event.insert("kind".into(), json!("source_call"));
    if source_key(source) {
        event.insert("site".into(), json!(source));
    }
    if let Some(action) = safe_action(method) {
        event.insert("action".into(), json!(action));
    }
    let ok = result["ok"] == true;
    let outcome = if ok {
        let value = &result["value"];
        let empty = value.as_array().is_some_and(Vec::is_empty)
            || value
                .get("items")
                .and_then(Value::as_array)
                .is_some_and(Vec::is_empty);
        if empty { "empty" } else { "success" }
    } else {
        "failure"
    };
    event.insert("outcome".into(), json!(outcome));
    event.insert(
        "elapsedMs".into(),
        json!(elapsed_ms.min(600_000)),
    );
    let error = &result["error"];
    if !ok {
        insert_opt(
            &mut event,
            "code",
            safe_code(error["code"].as_str().unwrap_or("")).map(Value::String),
        );
        if let Some(status) = error["status"]
            .as_u64()
            .filter(|value| (100..=599).contains(value))
        {
            event.insert("status".into(), json!(status));
        }
    }
    let error_diag = &error["diagnostics"];
    let diag = &result["diag"];
    let pick_str = |key: &str| -> Option<String> {
        error_diag[key]
            .as_str()
            .or_else(|| diag[key].as_str())
            .map(str::to_owned)
    };
    if let Some(reason) = pick_str("reason").as_deref().and_then(safe_reason) {
        event.insert("reason".into(), json!(reason));
    }
    if let Some(host) = pick_str("host").as_deref().and_then(safe_host) {
        event.insert("host".into(), json!(host));
    }
    if let Some(transport) = pick_str("transport").as_deref().and_then(safe_transport) {
        event.insert("transport".into(), json!(transport));
    }
    if let Some(request_id) = safe_request_id(&diag["requestId"]) {
        event.insert("requestId".into(), json!(request_id));
    }
    if let Some(http_method) = diag["method"].as_str().and_then(safe_method) {
        event.insert("method".into(), json!(http_method));
    }
    if let Some(bytes) = diag["bytes"]
        .as_u64()
        .filter(|value| *value <= 4_294_967_295)
    {
        event.insert("bytes".into(), json!(bytes));
    }
    if let Some(cache) = diag["cacheHit"].as_str().and_then(safe_cache_hit) {
        event.insert("cacheHit".into(), json!(cache));
    }
    if let Some(attempt) = diag["attempt"].as_u64().filter(|value| *value <= 9) {
        event.insert("attempt".into(), json!(attempt));
    }
    let retry = diag["retry"].as_bool().unwrap_or(false)
        || diag["attempt"].as_u64().is_some_and(|value| value > 0);
    if retry {
        event.insert("retry".into(), json!(true));
    }
    Value::Object(event)
}

/// 插件 `this.log` 的宿主侧白名单：只保留六个固定字段，忽略其它键与自由文本。
pub fn plugin_log_event(owner: &str, level: &str, fields: &Value) -> Option<Value> {
    if !source_key(owner) {
        return None;
    }
    let level = match level {
        "warning" => "warning",
        "error" | "failure" => "error",
        _ => "info",
    };
    let mut safe = Map::new();
    if let Some(object) = fields.as_object() {
        if let Some(code) = object.get("code").and_then(Value::as_str).and_then(safe_code) {
            safe.insert("code".into(), json!(code));
        }
        if let Some(status) = object
            .get("status")
            .and_then(Value::as_u64)
            .filter(|value| (100..=599).contains(value))
        {
            safe.insert("status".into(), json!(status));
        }
        if let Some(host) = object.get("host").and_then(Value::as_str).and_then(safe_host) {
            safe.insert("host".into(), json!(host));
        }
        if let Some(transport) = object
            .get("transport")
            .and_then(Value::as_str)
            .and_then(safe_transport)
        {
            safe.insert("transport".into(), json!(transport));
        }
        if let Some(reason) = object
            .get("reason")
            .and_then(Value::as_str)
            .and_then(safe_reason)
        {
            safe.insert("reason".into(), json!(reason));
        }
        if let Some(action) = object.get("action").and_then(Value::as_str).and_then(safe_action) {
            safe.insert("action".into(), json!(action));
        }
    }
    Some(json!({
        "kind": "plugin_log",
        "source": owner,
        "level": level,
        "fields": Value::Object(safe),
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn source_event_drops_secrets_and_keeps_whitelist() {
        let result = json!({
            "ok": false,
            "error": {
                "code": "NETWORK",
                "message": "https://secret.example/token=abc",
                "status": 403,
                "url": "https://secret.example/path?token=abc",
                "diagnostics": {
                    "host": "Example.COM",
                    "transport": "native",
                    "reason": "TLS_HANDSHAKE",
                    "token": "abc"
                }
            },
            "diag": {
                "requestId": "12",
                "method": "GET",
                "bytes": 128,
                "cacheHit": "miss",
                "attempt": 1,
                "retry": true,
                "extra": "secret"
            }
        });
        let event = source_event("hanime1", "feed", 120, &result);
        assert_eq!(event["kind"], "source_call");
        assert_eq!(event["site"], "hanime1");
        assert_eq!(event["action"], "feed");
        assert_eq!(event["outcome"], "failure");
        assert_eq!(event["code"], "NETWORK");
        assert_eq!(event["host"], "example.com");
        assert_eq!(event["transport"], "native");
        assert_eq!(event["reason"], "TLS_HANDSHAKE");
        assert_eq!(event["requestId"], "12");
        assert_eq!(event["method"], "GET");
        assert_eq!(event["bytes"], 128);
        assert_eq!(event["cacheHit"], "miss");
        assert_eq!(event["attempt"], 1);
        assert_eq!(event["retry"], true);
        let text = event.to_string();
        assert!(!text.contains("secret"));
        assert!(!text.contains("token"));
        assert!(!text.contains("url"));
    }

    #[test]
    fn plugin_log_whitelist_rejects_free_text() {
        let fields = json!({
            "code": "http",
            "status": 502,
            "host": "cdn.example.com",
            "transport": "browser",
            "reason": "UPSTREAM_EMPTY",
            "action": "feed",
            "message": "token=abc https://x.test/private",
            "url": "https://x.test/private"
        });
        let event = plugin_log_event("hanime1", "info", &fields).unwrap();
        assert_eq!(event["kind"], "plugin_log");
        assert_eq!(event["fields"]["code"], "HTTP");
        assert_eq!(event["fields"]["status"], 502);
        assert_eq!(event["fields"]["host"], "cdn.example.com");
        assert_eq!(event["fields"]["transport"], "browser");
        assert_eq!(event["fields"]["reason"], "UPSTREAM_EMPTY");
        assert_eq!(event["fields"]["action"], "feed");
        assert!(event["fields"].get("message").is_none());
        assert!(event["fields"].get("url").is_none());
        assert!(!event.to_string().contains("private"));
    }

    #[test]
    fn source_event_marks_empty_lists() {
        let result = json!({"ok": true, "value": []});
        let event = source_event("hanime1", "search", 8, &result);
        assert_eq!(event["outcome"], "empty");
        let result = json!({"ok": true, "value": {"items": [1]}});
        let event = source_event("hanime1", "feed", 8, &result);
        assert_eq!(event["outcome"], "success");
        assert!(source_event("../bad", "feed", 1, &json!({"ok": true})).get("site").is_none());
    }
}
