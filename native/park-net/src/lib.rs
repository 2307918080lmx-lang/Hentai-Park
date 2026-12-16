pub mod chat;
mod connect;
mod dns;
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
