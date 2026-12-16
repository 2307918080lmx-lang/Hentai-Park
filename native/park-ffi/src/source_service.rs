use crate::{ChapterKey, ProgressStore, Request};
use park_media::{PlaybackRoute, VideoSource};
use park_net::{Purpose, Sessions, Transport};
use park_runtime::{Invocation, SourceCatalog};
use std::{path::PathBuf, sync::Arc, time::Duration};
use uniffi::{Object, Record};
use url::Url;
mod dictionaries;
mod plugins;
pub use dictionaries::DictionaryIndex;
#[cfg(target_os = "windows")]
mod host_live;
mod host_video;
#[cfg(target_os = "windows")]
pub use host_live::{host_live_lines, HostLiveGrant, HostLiveRecording};
#[cfg(target_os = "windows")]
pub use host_video::host_episode_lines;
pub use host_video::open_host_video;
mod accounts;
pub use accounts::{SiteAccount, SiteCookie, SiteDocumentSession};
mod game;
mod tavern_resource;
pub use game::OnlineGame;
pub use tavern_resource::{SourceTavernResource, TavernOriginal};
mod game_resources;
pub use game_resources::{
    open_host_game_offers, GameFile, GameLinks, GameOffers, GameTransfer, HostGameChoice,
    HostGameOffers,
};
mod album;
mod downloads;
pub use album::{PostImage, PostVideo};
pub use downloads::DownloadBook;
mod comic;
mod novel;
mod translation;
pub(crate) use comic::RemoteChapter;
mod discovery;
mod home_feed;
pub use home_feed::HomeFeedPage;
mod manual_read;
pub use discovery::{BrowseMethod, SitePreference, SourceImages};
pub use manual_read::{BrowseResult, ManualRead, PlaybackConfirmation};
mod reverse;
pub use reverse::{ReverseCandidates, ReverseHistory, ReverseQuery};
mod library_updates;
mod updates;
pub use library_updates::HostFavoriteCheck;
mod subscriptions;
pub use subscriptions::{SubscriptionDimension, SubscriptionSite};
mod voice;
pub use voice::VoiceCue;
mod recordings;
pub use recordings::LiveRecording;
mod live_chat;
pub use live_chat::{ChatMessage, LiveChatOutput};
pub use plugins::{BundledScripts, PluginChange, PluginOffer, PluginUpdates};
pub use updates::{AppRelease, UpdateProgress};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum SourceFailure {
    #[error("network")]
    Network,
    #[error("connection")]
    Connection,
    #[error("receive_timeout")]
    ReceiveTimeout,
    #[error("firewall_blocked")]
    FirewallBlocked,
    #[error("unavailable")]
    Unavailable,
    #[error("cancelled")]
    Cancelled,
    #[error("unsupported")]
    Unsupported,
    #[error("storage")]
    Storage,
    #[error("login_required")]
    LoginRequired,
    #[error("configuration")]
    Configuration,
    #[error("confirmation_required")]
    ConfirmationRequired,
    #[error("timeout")]
    Timeout,
    #[error("parse")]
    Parse,
    #[error("dns")]
    Dns,
    #[error("limit")]
    Limit,
    #[error("access_denied")]
    AccessDenied,
    #[error("not_found")]
    NotFound,
}
type Result<T> = std::result::Result<T, SourceFailure>;

#[uniffi::export(callback_interface)]
pub trait SourceBrowser: Send + Sync {
    /// 返回 JSON 编码的浏览器响应，错误通过 `{"error":"CODE"}` 返回。
    fn request(&self, source: String, payload: String) -> String;
}

struct BrowserTransportBridge(Arc<dyn SourceBrowser>);
impl park_runtime::BrowserTransport for BrowserTransportBridge {
    fn close_session(&self, source: &str, session: &str) {
        self.0.request(
            source.to_owned(),
            serde_json::json!({"closeSession":session}).to_string(),
        );
    }
    fn request(
        &self,
        source: &str,
        request: serde_json::Value,
        call: &Invocation,
    ) -> std::result::Result<serde_json::Value, park_runtime::Error> {
        static NEXT_REQUEST: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
        let id = NEXT_REQUEST
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed)
            .to_string();
        let mut request = request;
        request["requestId"] = serde_json::Value::String(id.clone());
        let browser = self.0.clone();
        let source_owned = source.to_owned();
        let payload = request.to_string();
        let (sender, receiver) = std::sync::mpsc::sync_channel(1);
        std::thread::spawn(move || {
            let _ = sender.send(browser.request(source_owned, payload));
        });
        let raw = loop {
            if let Err(error) = call.check() {
                self.0.request(
                    source.to_owned(),
                    serde_json::json!({"cancelRequest":id}).to_string(),
                );
                return Err(error);
            }
            match receiver.recv_timeout(Duration::from_millis(50)) {
                Ok(value) => break value,
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => continue,
                Err(_) => return Err(park_runtime::Error::Network),
            }
        };
        let value: serde_json::Value =
            serde_json::from_str(&raw).map_err(|_| park_runtime::Error::Network)?;
        if let Some(error) = value["error"].as_str() {
            return Err(match error {
                "CANCELLED" => park_runtime::Error::Cancelled,
                "TIMEOUT" => park_runtime::Error::Timeout,
                "CONNECTION" => park_runtime::Error::Connection,
                "DNS" => park_runtime::Error::Dns,
                "CONFIG" => park_runtime::Error::Config,
                "UNSUPPORTED" => park_runtime::Error::Unsupported,
                "RECEIVE_TIMEOUT" => park_runtime::Error::ReceiveTimeout,
                "BLOCKED" => park_runtime::Error::Blocked,
                "LIMIT" => park_runtime::Error::Limit,
                _ => park_runtime::Error::Network,
            });
        }
        Ok(value)
    }
}
impl From<park_media::Error> for SourceFailure {
    fn from(error: park_media::Error) -> Self {
        match error {
            park_media::Error::Cancelled => Self::Cancelled,
            park_media::Error::FirewallBlocked => Self::FirewallBlocked,
            park_media::Error::AccessDenied => Self::AccessDenied,
            park_media::Error::ConfirmationRequired => Self::ConfirmationRequired,
            park_media::Error::Storage => Self::Storage,
            park_media::Error::Limit => Self::Limit,
            _ => Self::Unavailable,
        }
    }
}
impl From<park_runtime::Error> for SourceFailure {
    fn from(e: park_runtime::Error) -> Self {
        match e {
            park_runtime::Error::Cancelled => Self::Cancelled,
            park_runtime::Error::Storage => Self::Storage,
            park_runtime::Error::Unsupported => Self::Unsupported,
            park_runtime::Error::Connection => Self::Connection,
            park_runtime::Error::ReceiveTimeout => Self::ReceiveTimeout,
            park_runtime::Error::Timeout => Self::Timeout,
            park_runtime::Error::Network => Self::Network,
            park_runtime::Error::Dns => Self::Dns,
            park_runtime::Error::Limit => Self::Limit,
            park_runtime::Error::Config => Self::Configuration,
            park_runtime::Error::Script => Self::Parse,
            _ => Self::Unavailable,
        }
    }
}
#[derive(Object)]
pub struct SourceService {
    catalog: Arc<SourceCatalog>,
    routes: Arc<RouteHost>,
    translations: std::sync::Mutex<translation::TranslationState>,
}

#[uniffi::export(callback_interface)]
pub trait TavernOutput: Send + Sync {
    fn delta(&self, text: String);
}

#[uniffi::export]
impl SourceService {
    pub fn tavern_models(
        &self,
        base: String,
        key: String,
        request: Arc<Request>,
    ) -> Result<Vec<String>> {
        self.routes
            .runtime
            .block_on(
                self.routes
                    .transport
                    .model_catalog(&base, &key, &request.cancelled),
            )
            .map_err(|e| {
                if e == park_net::Error::Cancelled {
                    SourceFailure::Cancelled
                } else {
                    SourceFailure::Unavailable
                }
            })
    }
    pub fn generate_tavern(
        &self,
        base: String,
        model: String,
        key: String,
        messages: String,
        temperature: f64,
        max_tokens: u32,
        request: Arc<Request>,
        output: Box<dyn TavernOutput>,
    ) -> Result<()> {
        let parts: Vec<serde_json::Value> =
            serde_json::from_str(&messages).map_err(|_| SourceFailure::Unsupported)?;
        if model.trim().is_empty()
            || model.len() > 200
            || !(0.0..=2.0).contains(&temperature)
            || !(1..=32768).contains(&max_tokens)
            || parts.is_empty()
            || parts.iter().any(|m| {
                !matches!(m["role"].as_str(), Some("system" | "user" | "assistant"))
                    || !m["content"].is_string()
            })
        {
            return Err(SourceFailure::Unsupported);
        }
        let payload=serde_json::to_vec(&serde_json::json!({"model":model,"messages":parts,"temperature":temperature,"max_tokens":max_tokens,"stream":true})).map_err(|_|SourceFailure::Unsupported)?;
        self.routes
            .runtime
            .block_on(self.routes.transport.model_reply(
                &base,
                &key,
                payload,
                &request.cancelled,
                |s| output.delta(s),
            ))
            .map_err(|e| {
                if e == park_net::Error::Cancelled {
                    SourceFailure::Cancelled
                } else {
                    SourceFailure::Unavailable
                }
            })
    }
}
struct BrowserMediaBridge {
    browser: Arc<dyn park_runtime::BrowserTransport>,
    sessions: Arc<Sessions>,
}

fn check_browser_resource(
    status: u16,
    headers: &serde_json::Value,
    bytes: &[u8],
) -> std::result::Result<(), park_net::Error> {
    use std::sync::LazyLock;
    static CHALLENGE: LazyLock<regex::Regex> = LazyLock::new(|| {
        regex::Regex::new(r#"(?i)_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']|<title[^>]*>\s*(?:Just a moment(?:\.{3}|…)?\s*</title>|Attention Required!?\s*\|\s*Cloudflare\b)"#).unwrap()
    });
    if headers["cf-mitigated"] == "challenge" {
        return Err(park_net::Error::ConfirmationRequired);
    }
    let prefix = &bytes[..bytes.len().min(65536)];
    let declared_html = headers["content-type"].as_str().is_some_and(|value| {
        value
            .split(';')
            .next()
            .unwrap_or_default()
            .trim()
            .eq_ignore_ascii_case("text/html")
    });
    let start = prefix
        .strip_prefix(b"\xef\xbb\xbf")
        .unwrap_or(prefix)
        .trim_ascii_start();
    if !start.starts_with(b"<") {
        return Ok(());
    }
    if !declared_html
        && ![b"<!doctype html".as_slice(), b"<html", b"<title", b"<head"]
            .iter()
            .any(|tag| {
                start
                    .get(..tag.len())
                    .is_some_and(|s| s.eq_ignore_ascii_case(tag))
            })
    {
        return Ok(());
    }
    if CHALLENGE.is_match(&String::from_utf8_lossy(prefix)) {
        return Err(park_net::Error::ConfirmationRequired);
    }
    if (200..300).contains(&status) {
        return Err(park_net::Error::Blocked);
    }
    Ok(())
}

impl BrowserMediaBridge {
    #[allow(clippy::too_many_arguments)]
    fn request_with_policy(
        &self,
        source: &str,
        origin: &Url,
        domains: &[String],
        url: &Url,
        headers: &[(String, String)],
        limit: usize,
        credentials: &str,
        redirect: &str,
        image_domains: Option<&[String]>,
        media_session: Option<&str>,
        cancel: &tokio_util::sync::CancellationToken,
    ) -> std::result::Result<park_media::BrowserResponse, park_net::Error> {
        use base64::{engine::general_purpose::STANDARD, Engine};
        let mut safe_headers = serde_json::Map::new();
        for (name, value) in headers {
            let lower = name.to_ascii_lowercase();
            if matches!(
                lower.as_str(),
                "accept" | "accept-language" | "referer" | "origin"
            ) {
                safe_headers.insert(name.clone(), serde_json::Value::String(value.clone()));
            }
        }
        let mut document_domains = domains.to_vec();
        if let Some(host) = origin.host_str() {
            if !document_domains.iter().any(|domain| domain == host) {
                document_domains.push(host.to_owned());
            }
        }
        let cookies: Vec<serde_json::Value> = if credentials == "same-origin" {
            self.sessions
                .partition(source, Purpose::Source)
                .and_then(|session| session.browser_seed(&document_domains))
                .unwrap_or_default()
                .into_iter()
                .map(|(address, header)| serde_json::json!({"url": address, "header": header}))
                .collect()
        } else {
            Vec::new()
        };
        let mut payload = serde_json::json!({
            "url": url.as_str(),
            "origin": origin.as_str(),
            "domains": image_domains.unwrap_or(domains),
            "documentDomains": document_domains,
            "method": "GET",
            "headers": safe_headers,
            "credentials": credentials,
            "redirect": redirect,
            "cookies": cookies,
            "maxBytes": limit,
            "timeoutMs": 35_000,
        });
        if let Some(session) = media_session {
            payload["mediaSession"] = serde_json::json!(session);
        }
        let call = Invocation::child(Duration::from_secs(45), cancel);
        let response = self
            .browser
            .request(source, payload, &call)
            .map_err(|e| match e {
                park_runtime::Error::Cancelled => park_net::Error::Cancelled,
                park_runtime::Error::Blocked => park_net::Error::Blocked,
                park_runtime::Error::Limit => park_net::Error::Limit,
                park_runtime::Error::Connection => park_net::Error::Connection,
                park_runtime::Error::Dns => park_net::Error::Dns,
                park_runtime::Error::ReceiveTimeout | park_runtime::Error::Timeout => {
                    park_net::Error::Timeout
                }
                _ => park_net::Error::Network,
            })?;
        let status = u16::try_from(
            response["status"]
                .as_u64()
                .ok_or(park_net::Error::Network)?,
        )
        .map_err(|_| park_net::Error::Blocked)?;
        if status > 599 {
            return Err(park_net::Error::Blocked);
        }
        let final_url = Url::parse(response["url"].as_str().ok_or(park_net::Error::Network)?)
            .map_err(|_| park_net::Error::Blocked)?;
        if !park_net::public_https(&final_url) || (redirect == "error" && &final_url != url) {
            return Err(park_net::Error::Blocked);
        }
        if status == 403 && response["firewallBlocked"] == true {
            return Err(park_net::Error::FirewallBlocked);
        }
        if image_domains.is_some_and(|allowed| park_net::authorize(&final_url, allowed).is_err()) {
            return Err(park_net::Error::Blocked);
        }
        if response["confirmationRequired"] == true {
            return Err(park_net::Error::ConfirmationRequired);
        }
        let encoded = response["bodyBase64"]
            .as_str()
            .ok_or(park_net::Error::Network)?;
        if encoded.len() > limit.div_ceil(3) * 4 + 4 {
            return Err(park_net::Error::Limit);
        }
        let body = STANDARD
            .decode(encoded)
            .map_err(|_| park_net::Error::Network)?;
        if body.len() > limit {
            return Err(park_net::Error::Limit);
        }
        check_browser_resource(status, &response["headers"], &body)?;
        Ok(park_media::BrowserResponse {
            status,
            url: final_url,
            body,
        })
    }
}

impl park_media::BrowserFetcher for BrowserMediaBridge {
    fn fetch(
        &self,
        source: &str,
        origin: &Url,
        domains: &[String],
        url: &Url,
        headers: &[(String, String)],
        limit: usize,
        cancel: &tokio_util::sync::CancellationToken,
    ) -> std::result::Result<park_media::BrowserResponse, park_net::Error> {
        self.request_with_policy(
            source, origin, domains, url, headers, limit, "omit", "error", None, None, cancel,
        )
    }

    fn fetch_session(
        &self,
        source: &str,
        session: &str,
        origin: &Url,
        domains: &[String],
        url: &Url,
        headers: &[(String, String)],
        limit: usize,
        cancel: &tokio_util::sync::CancellationToken,
    ) -> std::result::Result<park_media::BrowserResponse, park_net::Error> {
        self.request_with_policy(
            source,
            origin,
            domains,
            url,
            headers,
            limit,
            "omit",
            "error",
            None,
            Some(session),
            cancel,
        )
    }

    fn close_session(&self, source: &str, session: &str) {
        self.browser.close_session(source, session);
    }

    fn fetch_image(
        &self,
        source: &str,
        origin: &Url,
        site_domains: &[String],
        domains: &[String],
        url: &Url,
        headers: &[(String, String)],
        limit: usize,
        include_credentials: bool,
        cancel: &tokio_util::sync::CancellationToken,
    ) -> std::result::Result<park_media::BrowserResponse, park_net::Error> {
        self.request_with_policy(
            source,
            origin,
            if include_credentials {
                site_domains
            } else {
                &[]
            },
            url,
            headers,
            limit,
            if include_credentials {
                "same-origin"
            } else {
                "omit"
            },
            "follow",
            Some(domains),
            None,
            cancel,
        )
    }
}

struct RouteHost {
    cache: PathBuf,
    sessions: Arc<Sessions>,
    transport: Arc<Transport>,
    browser: Option<Arc<dyn park_media::BrowserFetcher>>,
    image_routes: Arc<std::sync::Mutex<std::collections::HashSet<(String, String)>>>,
    runtime: Arc<tokio::runtime::Runtime>,
}
#[derive(Object)]
pub struct VideoLines {
    live: bool,
    episode: Option<(String, String)>,
    web: Option<Arc<WebPlayback>>,
    owner: String,
    grant: Vec<VideoSource>,
    host: Arc<RouteHost>,
}
#[derive(Object)]
pub struct WebPlayback(park_net::WebNavigation);

#[uniffi::export]
impl WebPlayback {
    pub fn url(&self) -> String {
        self.0.initial.to_string()
    }
    pub fn allows_navigation(&self, url: String, subframe: bool) -> bool {
        self.0.allows(&url, subframe)
    }
    pub fn allows_resource(&self, url: String) -> bool {
        self.0.allows_resource(&url)
    }
}
#[derive(Record)]
pub struct VideoLine {
    pub label: String,
    pub preferred: bool,
}
#[derive(Object)]
pub struct PlaybackSession {
    inner: PlaybackRoute,
    hls: Option<std::sync::Weak<park_media::hls::HlsClient>>,
    _runtime: Arc<tokio::runtime::Runtime>,
}

fn open_source_service(
    support: String,
    cache_directory: String,
    polyfills: String,
    proxy: String,
    system_roots: Vec<Vec<u8>>,
    browser: Option<Arc<dyn park_runtime::BrowserTransport>>,
) -> Result<Arc<SourceService>> {
    park_domain::install_crash_diagnostics();
    let root = PathBuf::from(support).join("park");
    let sessions = Arc::new(Sessions::new(&root));
    let routes = RouteHost::open_with_browser(
        cache_directory,
        sessions.clone(),
        proxy,
        system_roots,
        browser.as_ref().map(|b| {
            Arc::new(BrowserMediaBridge {
                browser: b.clone(),
                sessions: sessions.clone(),
            }) as Arc<dyn park_media::BrowserFetcher>
        }),
    )?;
    let catalog = match browser {
        Some(browser) => SourceCatalog::new_with_browser(
            &root,
            polyfills,
            sessions,
            routes.transport.clone(),
            browser,
        ),
        None => SourceCatalog::new(&root, polyfills, sessions, routes.transport.clone()),
    };
    Ok(Arc::new(SourceService {
        catalog: Arc::new(catalog),
        routes,
        translations: Default::default(),
    }))
}

#[uniffi::export]
impl SourceService {
    #[uniffi::constructor]
    pub fn new(
        support: String,
        cache_directory: String,
        polyfills: String,
        proxy: String,
        system_roots: Vec<Vec<u8>>,
    ) -> Result<Arc<Self>> {
        open_source_service(
            support,
            cache_directory,
            polyfills,
            proxy,
            system_roots,
            None,
        )
    }
    #[uniffi::constructor]
    pub fn new_with_browser(
        support: String,
        cache_directory: String,
        polyfills: String,
        proxy: String,
        system_roots: Vec<Vec<u8>>,
        browser: Box<dyn SourceBrowser>,
    ) -> Result<Arc<Self>> {
        open_source_service(
            support,
            cache_directory,
            polyfills,
            proxy,
            system_roots,
            Some(Arc::new(BrowserTransportBridge(Arc::from(browser)))),
        )
    }
    pub fn video_lines(
        &self,
        source: String,
        work: String,
        chapter: String,
        request: Arc<Request>,
    ) -> Result<Arc<VideoLines>> {
        let budget = Invocation::child(Duration::from_secs(45), &request.cancelled);
        let args = [work.as_str().into(), chapter.as_str().into()];
        let trace = Arc::new(park_net::ReadScope::observe_single_get());
        let (manifest, result, digest) = self.catalog.invoke_identified(
            &source,
            "videos",
            &args,
            budget.clone().with_read_scope(trace.clone()),
            None,
        )?;
        let code = result["error"]["code"].as_str();
        let live = manifest["type"] == "video" && manifest["category"] == "live";
        if manifest["capabilities"]["webVideo"] == true
            && (code == Some("UNSUPPORTED")
                || (result["ok"] == true
                    && (manifest["capabilities"]["videos"] != true
                        || result["value"].as_array().is_some_and(Vec::is_empty))))
        {
            let (_, response) =
                self.catalog
                    .invoke_installed(&source, "webVideo", &args, budget, Some(&digest))?;
            let value = self.playback_value(&source, &manifest, &digest, response, &request)?;
            let navigation = park_net::WebNavigation::from_plugin(&value)
                .map_err(|_| SourceFailure::Unsupported)?;
            return Ok(Arc::new(VideoLines {
                live,
                episode: None,
                owner: source,
                grant: Vec::new(),
                web: Some(Arc::new(WebPlayback(navigation))),
                host: self.routes.clone(),
            }));
        }
        let lines = self.playback_value(&source, &manifest, &digest, result, &request)?;
        let refresh = || -> Result<VideoSource> {
            budget.check()?;
            let scope = [&manifest["network"]["origin"], &manifest["homepage"]]
                .into_iter()
                .filter_map(|raw| manual_read::confirmation_page(&manifest, raw))
                .find_map(|page| trace.replay(&page))
                .ok_or(SourceFailure::Unavailable)?;
            let (_, output) = self.catalog.invoke_installed(
                &source,
                "videos",
                &args,
                budget.clone().with_read_scope(Arc::new(scope)),
                Some(&digest),
            )?;
            let updated = self.playback_value(&source, &manifest, &digest, output, &request)?;
            let rows = updated
                .as_array()
                .filter(|rows| rows.len() == 1)
                .ok_or(SourceFailure::Unavailable)?;
            Ok(VideoSource::from_plugin(&manifest, &rows[0])?)
        };
        self.routes.lines(
            source.clone(),
            &manifest,
            &lines,
            live,
            Some((work, chapter)),
            &request,
            Some(&refresh),
        )
    }
}

fn playback_runtime() -> Result<Arc<tokio::runtime::Runtime>> {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .map(Arc::new)
        .map_err(|_| SourceFailure::Unavailable)
}

impl SourceService {
    pub(super) fn declared_domains(manifest: &serde_json::Value) -> Vec<String> {
        park_storage::cookies::declared_domains(manifest)
    }

    pub(super) fn remote_images(
        &self,
        source: &str,
        store: &ProgressStore,
        manifest: &serde_json::Value,
    ) -> Result<Arc<park_media::RemoteImages>> {
        let domains = Self::declared_domains(manifest);
        let ua = self.catalog.source_user_agent(source).ok().flatten();
        Ok(park_media::RemoteImages::new_with_browser(
            store.images.clone(),
            self.routes.transport.clone(),
            &self.routes.sessions,
            source,
            domains,
            self.routes.cache.clone(),
            &manifest["imageDecrypt"],
            ua.as_deref(),
            self.routes.browser.clone(),
            &manifest["imageNetwork"],
            self.routes.image_routes.clone(),
        )?)
    }
}

#[uniffi::export]
impl ProgressStore {
    pub fn offline_video(
        &self,
        key: ChapterKey,
        request: Arc<Request>,
    ) -> Result<Arc<PlaybackSession>> {
        request.check().map_err(|_| SourceFailure::Cancelled)?;
        let file = self.video_file(key).map_err(|_| SourceFailure::Storage)?;
        offline_route(file, &request)
    }

    pub fn offline_bundle_media(
        &self,
        key: ChapterKey,
        node: String,
        request: Arc<Request>,
    ) -> Result<Arc<PlaybackSession>> {
        request.check().map_err(|_| SourceFailure::Cancelled)?;
        let file = self
            .checked_bundle_file(&key, &node, true)
            .map_err(|_| SourceFailure::Storage)?;
        offline_route(file, &request)
    }
}

fn offline_route(file: crate::BundleFile, request: &Request) -> Result<Arc<PlaybackSession>> {
    let runtime = playback_runtime()?;
    let inner = runtime.block_on(PlaybackRoute::offline(
        file.path.into(),
        file.resources,
        request.cancelled.child_token(),
    ))?;
    request.check().map_err(|_| SourceFailure::Cancelled)?;
    Ok(Arc::new(PlaybackSession {
        inner,
        hls: None,
        _runtime: runtime,
    }))
}

impl RouteHost {
    fn open(
        cache: String,
        sessions: Arc<Sessions>,
        proxy: String,
        system_roots: Vec<Vec<u8>>,
    ) -> Result<Arc<Self>> {
        Self::open_with_browser(cache, sessions, proxy, system_roots, None)
    }

    fn open_with_browser(
        cache: String,
        sessions: Arc<Sessions>,
        proxy: String,
        system_roots: Vec<Vec<u8>>,
        browser: Option<Arc<dyn park_media::BrowserFetcher>>,
    ) -> Result<Arc<Self>> {
        let proxy = if proxy.trim().is_empty() {
            None
        } else {
            let url = if proxy.contains("://") {
                proxy
            } else {
                format!("http://{proxy}")
            };
            Some(Url::parse(&url).map_err(|_| SourceFailure::Unavailable)?)
        };
        let transport = Arc::new(
            Transport::with_system_trust(proxy, system_roots)
                .map_err(|_| SourceFailure::Unavailable)?,
        );
        let runtime = playback_runtime()?;
        Ok(Arc::new(Self {
            cache: cache.into(),
            sessions,
            transport,
            browser,
            image_routes: Arc::new(std::sync::Mutex::new(std::collections::HashSet::new())),
            runtime,
        }))
    }

    fn lines(
        self: &Arc<Self>,
        source: String,
        manifest: &serde_json::Value,
        response: &serde_json::Value,
        live: bool,
        episode: Option<(String, String)>,
        request: &Request,
        refresh: Option<&dyn Fn() -> Result<VideoSource>>,
    ) -> Result<Arc<VideoLines>> {
        let values = response.as_array().ok_or(SourceFailure::Unavailable)?;
        let mut grant = Vec::new();
        let mut denied = false;
        for entry in values {
            let line = VideoSource::from_plugin(manifest, entry)
                .map_err(|_| SourceFailure::Unsupported)?;
            if line.hls {
                let client = |line| -> Result<_> {
                    let session = self
                        .sessions
                        .partition(&source, Purpose::Media)
                        .map_err(|_| SourceFailure::Storage)?;
                    Ok(park_media::hls::HlsClient::new_with_browser(
                        self.transport.clone(),
                        session,
                        line,
                        source.clone(),
                        self.browser.clone(),
                    )?)
                };
                let hls = client(line)?;
                let variants = self
                    .runtime
                    .block_on(hls.variants(live, &request.cancelled));
                // 单线路点播的首次原生清单失效时，只允许一次受限的只读重取。
                if matches!(variants, Err(park_media::Error::Unavailable))
                    && !live
                    && values.len() == 1
                    && hls.missing_first_playlist()
                {
                    let updated = refresh.ok_or(SourceFailure::Unavailable)?()?;
                    if !hls.accepts_refresh(&updated) {
                        return Err(SourceFailure::Unavailable);
                    }
                    grant.extend(
                        self.runtime
                            .block_on(client(updated)?.variants(false, &request.cancelled))?,
                    );
                } else {
                    // A missing mirror must not discard working variants from another line.
                    // Keep checking independent mirrors, but preserve a 403 if none can play.
                    match variants {
                        Err(park_media::Error::Unavailable) if values.len() > 1 => continue,
                        Err(park_media::Error::AccessDenied) if values.len() > 1 => {
                            denied = true;
                            continue;
                        }
                        other => grant.extend(other?),
                    }
                }
            } else {
                grant.push(line);
            }
        }
        if grant.is_empty() {
            if denied {
                return Err(SourceFailure::AccessDenied);
            }
            return Err(if values.is_empty() {
                SourceFailure::Unsupported
            } else {
                SourceFailure::Unavailable
            });
        }
        Ok(Arc::new(VideoLines {
            live,
            episode,
            web: None,
            owner: source,
            grant,
            host: self.clone(),
        }))
    }
}
#[uniffi::export]
impl VideoLines {
    pub fn web_playback(&self) -> Option<Arc<WebPlayback>> {
        self.web.clone()
    }
    pub fn options(&self) -> Vec<VideoLine> {
        self.grant
            .iter()
            .map(|g| VideoLine {
                label: g.label.clone(),
                preferred: g.preferred,
            })
            .collect()
    }
    pub fn play(&self, index: i32, request: Arc<Request>) -> Result<Arc<PlaybackSession>> {
        let grant = self
            .grant
            .get(usize::try_from(index).map_err(|_| SourceFailure::Unavailable)?)
            .ok_or(SourceFailure::Unavailable)?
            .clone();
        let session = self
            .host
            .sessions
            .partition(&self.owner, Purpose::Media)
            .map_err(|_| SourceFailure::Storage)?;
        let token = request.cancelled.child_token();
        let mut hls = None;
        let inner = if grant.hls {
            let client = Arc::new(park_media::hls::HlsClient::new_with_browser(
                self.host.transport.clone(),
                session,
                grant,
                self.owner.clone(),
                self.host.browser.clone(),
            )?);
            hls = Some(Arc::downgrade(&client));
            if self.live {
                self.host
                    .runtime
                    .block_on(PlaybackRoute::live(client, token))?
            } else {
                self.host
                    .runtime
                    .block_on(PlaybackRoute::hls(client, token, true))?
            }
        } else {
            self.host.runtime.block_on(PlaybackRoute::direct(
                self.host.transport.clone(),
                session,
                grant,
                &self.host.cache,
                token,
            ))?
        };
        Ok(Arc::new(PlaybackSession {
            inner,
            hls,
            _runtime: self.host.runtime.clone(),
        }))
    }
}
#[uniffi::export]
impl PlaybackSession {
    pub fn check_stream(&self) -> Result<()> {
        if let Some(client) = self.hls.as_ref().and_then(std::sync::Weak::upgrade) {
            client.check_stream()?;
        }
        Ok(())
    }
    pub fn local_url(&self) -> String {
        self.inner.url().to_owned()
    }
    pub fn revoke(&self) {
        self.inner.close();
    }
}

pub use discovery::{search_work_refs, WorkReference};

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn firewall_block_has_a_distinct_user_facing_failure() {
        let response = json!({"ok":false,"error":{"code":"BLOCKED","status":403,
            "message":"站点拒绝了当前网络的访问，请更换网络或代理后重试"}});
        assert!(matches!(
            downloads::checked(response),
            Err(SourceFailure::FirewallBlocked)
        ));
        let structured = json!({"ok":false,"error":{"code":"BLOCKED","status":403,
            "diagnostics":{"reason":"FIREWALL_BLOCKED"}}});
        assert!(matches!(
            downloads::checked(structured),
            Err(SourceFailure::FirewallBlocked)
        ));
        assert!(matches!(
            downloads::checked(json!({"ok":false,"error":{"code":"BLOCKED","status":403}})),
            Err(SourceFailure::AccessDenied)
        ));
        assert!(matches!(
            downloads::checked(json!({"ok":false,"error":{"code":"HTTP","status":403}})),
            Err(SourceFailure::AccessDenied)
        ));
        assert!(matches!(
            downloads::checked(json!({"ok":false,"error":{"code":"NETWORK",
            "diagnostics":{"reason":"DNS"}}})),
            Err(SourceFailure::Dns)
        ));
        assert!(matches!(
            downloads::checked(json!({"ok":false,"error":{"code":"LIMIT"}})),
            Err(SourceFailure::Limit)
        ));
        assert!(matches!(
            SourceFailure::from(park_runtime::Error::Limit),
            SourceFailure::Limit
        ));
        assert!(matches!(
            SourceFailure::from(park_media::Error::Limit),
            SourceFailure::Limit
        ));
        assert!(matches!(
            downloads::checked(json!({"ok":false,"error":{"code":"TIMEOUT"}})),
            Err(SourceFailure::Timeout)
        ));
    }

    #[test]
    fn browser_resource_html_never_becomes_media_bytes() {
        use serde_json::Value;
        let headers = json!({"content-type":"text/html; charset=utf-8"});
        assert!(matches!(
            check_browser_resource(200, &headers, b"<html>error</html>"),
            Err(park_net::Error::Blocked)
        ));
        assert!(matches!(
            check_browser_resource(200, &Value::Null, b"<html><title>Just a moment...</title>"),
            Err(park_net::Error::ConfirmationRequired)
        ));
        assert!(matches!(
            check_browser_resource(403, &headers, b"<form id='challenge-form'>"),
            Err(park_net::Error::ConfirmationRequired)
        ));
        assert!(check_browser_resource(200, &Value::Null, b"#EXTM3U\n").is_ok());
        assert!(check_browser_resource(200, &headers, b"#EXTM3U\n").is_ok());
        assert!(check_browser_resource(
            200,
            &Value::Null,
            b"\x47\x00<title>Just a moment...</title>"
        )
        .is_ok());
    }

    #[test]
    fn browser_bridge_propagates_timeout_to_platform_request() {
        use park_runtime::BrowserTransport;
        use std::sync::{Condvar, Mutex};
        struct Pending(Arc<(Mutex<bool>, Condvar)>);
        impl SourceBrowser for Pending {
            fn request(&self, _source: String, payload: String) -> String {
                let value: serde_json::Value = serde_json::from_str(&payload).unwrap();
                let (lock, wake) = &*self.0;
                if value["cancelRequest"].is_string() {
                    *lock.lock().unwrap() = true;
                    wake.notify_all();
                } else {
                    let done = lock.lock().unwrap();
                    let _ = wake
                        .wait_timeout_while(done, Duration::from_secs(2), |done| !*done)
                        .unwrap();
                }
                "{\"error\":\"CANCELLED\"}".to_owned()
            }
        }
        let state = Arc::new((Mutex::new(false), Condvar::new()));
        let bridge = BrowserTransportBridge(Arc::new(Pending(state.clone())));
        let call = Invocation::new(Duration::from_millis(120));
        let started = std::time::Instant::now();
        assert!(matches!(
            bridge.request("demo", json!({}), &call),
            Err(park_runtime::Error::Timeout)
        ));
        assert!(*state.0.lock().unwrap());
        assert!(started.elapsed() < Duration::from_secs(1));
    }

    #[test]
    fn declared_domains_falls_back_when_plugin_omits_domains() {
        let m = json!({
            "homepage": "https://nhentai.net",
            "domains": []
        });
        assert_eq!(
            SourceService::declared_domains(&m),
            vec!["nhentai.net".to_owned()]
        );
    }
}
