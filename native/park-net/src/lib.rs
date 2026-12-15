pub mod chat;
mod connect;
mod jar;
mod model;
mod policy;
mod read_scope;
mod session;
mod transport;
mod web_player;
pub use policy::{authorize, public_address};
pub use read_scope::ReadScope;
pub use session::{Purpose, Session, Sessions, SiteWindow};
pub use transport::{public_https, public_image_https, Request, Response, Transport, WireResponse};
pub use web_player::{GameNavigation, WebNavigation};

/// 站点链路的诊断输出：只写结构化字段（域名、错误变体、状态码），
/// 不写 URL 路径、Cookie 或异常正文，避免把签名链接和凭据带进日志。
pub fn diag_log(message: &str) {
    #[cfg(target_os = "android")]
    {
        use std::ffi::CString;
        extern "C" {
            fn __android_log_write(
                prio: i32,
                tag: *const std::os::raw::c_char,
                text: *const std::os::raw::c_char,
            ) -> i32;
        }
        let text: String = message.replace('\n', " ").chars().take(512).collect();
        if let (Ok(tag), Ok(body)) = (CString::new("ParkDiag"), CString::new(text)) {
            unsafe {
                __android_log_write(6, tag.as_ptr(), body.as_ptr());
            }
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        eprintln!("ParkDiag {message}");
    }
}

pub fn is_public_suffix(host: &str) -> bool {
    psl::suffix_str(host) == Some(host)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum Error {
    #[error("BLOCKED")]
    Blocked,
    #[error("FIREWALL_BLOCKED")]
    FirewallBlocked,
    #[error("CONFIRM_REQUIRED")]
    ConfirmationRequired,
    #[error("TLS")]
    Tls,
    #[error("NETWORK")]
    Network,
    #[error("CONNECTION")]
    Connection,
    #[error("DNS")]
    Dns,
    #[error("TIMEOUT")]
    Timeout,
    #[error("CANCELLED")]
    Cancelled,
    #[error("LIMIT")]
    Limit,
    #[error("STORAGE")]
    Storage,
}
