mod direct;
pub mod download;
mod read_retry;
mod video_source;
pub use video_source::VideoSource;
pub mod exports;
pub mod hls;
pub mod image_disk;
mod images;
mod loopback;
pub use loopback::PlaybackRoute;
mod remote_image;
mod schedule;
pub use remote_image::{RemoteImages, ResolvedImage};

pub use images::{prepare, ImageAsset, PageFile};
pub use schedule::{ImageKey, ImagePool, ImageTicket, Priority, Route};

#[derive(Debug)]
pub struct BrowserResponse {
    pub status: u16,
    pub url: url::Url,
    pub body: Vec<u8>,
}

/// Optional browser fetch bridge for `media.mode = "browser"` HLS and `imageNetwork.mode = "browser"` images.
pub trait BrowserFetcher: Send + Sync {
    fn fetch(
        &self,
        source: &str,
        origin: &url::Url,
        domains: &[String],
        url: &url::Url,
        headers: &[(String, String)],
        limit: usize,
        cancel: &tokio_util::sync::CancellationToken,
    ) -> std::result::Result<BrowserResponse, park_net::Error>;

    fn fetch_session(
        &self,
        source: &str,
        session: &str,
        origin: &url::Url,
        domains: &[String],
        url: &url::Url,
        headers: &[(String, String)],
        limit: usize,
        cancel: &tokio_util::sync::CancellationToken,
    ) -> std::result::Result<BrowserResponse, park_net::Error> {
        let _ = session;
        self.fetch(source, origin, domains, url, headers, limit, cancel)
    }

    fn close_session(&self, _source: &str, _session: &str) {}

    fn fetch_image(
        &self,
        source: &str,
        origin: &url::Url,
        site_domains: &[String],
        domains: &[String],
        url: &url::Url,
        headers: &[(String, String)],
        limit: usize,
        include_credentials: bool,
        cancel: &tokio_util::sync::CancellationToken,
    ) -> std::result::Result<BrowserResponse, park_net::Error> {
        let _ = (
            source,
            origin,
            site_domains,
            domains,
            url,
            headers,
            limit,
            include_credentials,
            cancel,
        );
        Err(park_net::Error::Blocked)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Error {
    Cancelled,
    FirewallBlocked,
    AccessDenied,
    ConfirmationRequired,
    InvalidImage,
    Unavailable,
    Limit,
    Storage,
}
