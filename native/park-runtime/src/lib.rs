mod catalog;
mod crypto;
mod diagnostics;
mod engine;
pub use catalog::{installed_manifest, release, Installed, PluginPreview, SourceCatalog};
mod native_host;
mod pool;
mod state;
pub use engine::{Capabilities, Error, Invocation, SourceRuntime};
pub use native_host::NativeHost;
use serde_json::Value;
pub use state::SourceState;
use std::sync::Arc;

/// 由目标平台提供真实浏览器会话，供声明 `network.mode = "browser"` 的插件使用。
/// 实现必须自行维持平台浏览器的 Cookie 分区，返回的响应仍由宿主校验最终地址和大小。
pub trait BrowserTransport: Send + Sync {
    fn close_session(&self, _source: &str, _session: &str) {}
    fn request(&self, source: &str, request: Value, call: &Invocation) -> Result<Value, Error>;
}

pub type SharedBrowserTransport = Arc<dyn BrowserTransport>;

/// 插件调用结果与插件日志的宿主诊断出口。只传递 diagnostics 模块按白名单净化的事件。
pub trait DiagnosticSink: Send + Sync {
    fn event(&self, event: Value);
}

pub type SharedDiagnosticSink = Arc<dyn DiagnosticSink>;
pub(crate) fn source_key(key: &str) -> bool {
    !key.is_empty()
        && key.len() <= 100
        && key != "_app"
        && key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}
