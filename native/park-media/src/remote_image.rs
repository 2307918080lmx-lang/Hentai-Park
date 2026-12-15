use crate::{
    prepare, BrowserFetcher, Error, ImageAsset, ImageKey, ImagePool, ImageTicket, PageFile,
    Priority, Route,
};
use http::{header, HeaderMap, Method};
use park_net::{Request, Session, Transport};
use std::collections::HashSet;
use std::io::Write;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio_util::sync::CancellationToken;
use url::Url;

/// URL 和回退地址由原样插件在任务真正取得额度后解析。域权限来自已安装源的声明。
pub struct ResolvedImage {
    pub urls: Vec<Url>,
    pub headers: HeaderMap,
}
impl ResolvedImage {
    pub fn from_page(
        page: &serde_json::Value,
        headers: &[&serde_json::Value],
    ) -> Result<Self, Error> {
        let mut urls = vec![Url::parse(page["url"].as_str().ok_or(Error::Unavailable)?)
            .map_err(|_| Error::Unavailable)?];
        if let Some(fallbacks) = page["fallbacks"].as_array() {
            for value in fallbacks {
                urls.push(
                    Url::parse(value.as_str().ok_or(Error::Unavailable)?)
                        .map_err(|_| Error::Unavailable)?,
                );
            }
        }
        let mut result = HeaderMap::new();
        for map in headers.iter().filter_map(|v| v.as_object()) {
            for (name, value) in map {
                if let (Ok(name), Some(v)) = (header::HeaderName::try_from(name), value.as_str()) {
                    result.insert(name, v.parse().map_err(|_| Error::Unavailable)?);
                }
            }
        }
        Ok(Self {
            urls,
            headers: result,
        })
    }
}
struct ImageCipher {
    key: Vec<u8>,
    iv: Vec<u8>,
}
impl ImageCipher {
    fn parse(value: &serde_json::Value) -> Result<Option<Self>, Error> {
        if value.is_null() || value.as_object().is_some_and(|v| v.is_empty()) {
            return Ok(None);
        }
        let key = value["key"].as_str().ok_or(Error::Unavailable)?.as_bytes();
        let iv = value["iv"].as_str().ok_or(Error::Unavailable)?.as_bytes();
        if value["type"] != "aes-cbc" || !matches!(key.len(), 16 | 24 | 32) || iv.len() != 16 {
            return Err(Error::Unavailable);
        }
        Ok(Some(Self {
            key: key.to_vec(),
            iv: iv.to_vec(),
        }))
    }
    fn decode<'a>(&self, bytes: &'a mut [u8]) -> Result<&'a [u8], Error> {
        use cbc::cipher::{block_padding::Pkcs7, BlockDecryptMut, KeyIvInit};
        if image::guess_format(bytes).is_ok() {
            return Ok(bytes);
        }
        macro_rules! decrypt {
            ($aes:ty) => {
                cbc::Decryptor::<$aes>::new_from_slices(&self.key, &self.iv)
                    .map_err(|_| Error::InvalidImage)?
                    .decrypt_padded_mut::<Pkcs7>(bytes)
                    .map_err(|_| Error::InvalidImage)
            };
        }
        match self.key.len() {
            16 => decrypt!(aes::Aes128),
            24 => decrypt!(aes::Aes192),
            32 => decrypt!(aes::Aes256),
            _ => Err(Error::InvalidImage),
        }
    }
}
#[derive(Clone)]
struct ImageNetworkSpec {
    origin: Url,
    domains: Vec<String>,
    include_credentials: bool,
}

impl ImageNetworkSpec {
    fn parse(value: &serde_json::Value, site_domains: &[String]) -> Option<Self> {
        if value["mode"].as_str() != Some("browser") {
            return None;
        }
        let mut origin = Url::parse(value["origin"].as_str()?).ok()?;
        if !park_net::public_https(&origin)
            || origin.path() != "/"
            || origin.query().is_some()
            || origin.fragment().is_some()
        {
            return None;
        }
        origin.set_fragment(None);
        let mut domains = Vec::new();
        for item in value["domains"].as_array()? {
            let domain = item
                .as_str()?
                .trim()
                .trim_start_matches('.')
                .to_ascii_lowercase();
            let probe = Url::parse(&format!("https://{domain}/")).ok()?;
            if domain.is_empty()
                || domain.chars().any(|c| c.is_control() || c.is_whitespace())
                || park_net::is_public_suffix(&domain)
                || !park_net::public_https(&probe)
            {
                return None;
            }
            if !domains.contains(&domain) {
                domains.push(domain);
            }
        }
        if domains.is_empty() {
            return None;
        }
        let include_credentials = park_net::authorize(&origin, site_domains).is_ok();
        if !include_credentials && park_net::authorize(&origin, &domains).is_err() {
            return None;
        }
        Some(Self {
            origin,
            domains,
            include_credentials,
        })
    }
}

pub struct RemoteImages {
    pool: Arc<ImagePool>,
    transport: Arc<Transport>,
    session: Session,
    domains: Vec<String>,
    cache: PathBuf,
    source: String,
    generation: u64,
    cipher: Option<ImageCipher>,
    browser: Option<Arc<dyn BrowserFetcher>>,
    image_network: Option<ImageNetworkSpec>,
    browser_routes: Arc<Mutex<HashSet<(String, String)>>>,
}
impl RemoteImages {
    pub fn new(
        pool: Arc<ImagePool>,
        transport: Arc<Transport>,
        sessions: &park_net::Sessions,
        source: &str,
        domains: Vec<String>,
        cache: PathBuf,
        decryption: &serde_json::Value,
    ) -> Result<Arc<Self>, Error> {
        Self::new_with_user_agent(
            pool, transport, sessions, source, domains, cache, decryption, None,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn new_with_user_agent(
        pool: Arc<ImagePool>,
        transport: Arc<Transport>,
        sessions: &park_net::Sessions,
        source: &str,
        domains: Vec<String>,
        cache: PathBuf,
        decryption: &serde_json::Value,
        user_agent: Option<&str>,
    ) -> Result<Arc<Self>, Error> {
        Self::new_with_browser(
            pool,
            transport,
            sessions,
            source,
            domains,
            cache,
            decryption,
            user_agent,
            None,
            &serde_json::Value::Null,
            Arc::new(Mutex::new(HashSet::new())),
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn new_with_browser(
        pool: Arc<ImagePool>,
        transport: Arc<Transport>,
        sessions: &park_net::Sessions,
        source: &str,
        domains: Vec<String>,
        cache: PathBuf,
        decryption: &serde_json::Value,
        user_agent: Option<&str>,
        browser: Option<Arc<dyn BrowserFetcher>>,
        image_network: &serde_json::Value,
        browser_routes: Arc<Mutex<HashSet<(String, String)>>>,
    ) -> Result<Arc<Self>, Error> {
        use std::sync::atomic::{AtomicU64, Ordering};
        static NEXT: AtomicU64 = AtomicU64::new(1);
        let mut session = sessions
            .partition(source, park_net::Purpose::ExternalImage)
            .map_err(|_| Error::Storage)?;
        if let Some(ua) = user_agent.map(str::trim).filter(|s| !s.is_empty()) {
            if let Ok(value) = http::HeaderValue::from_str(ua) {
                session = session.with_user_agent(value);
            }
        }
        Ok(Arc::new(Self {
            pool,
            transport,
            session,
            image_network: ImageNetworkSpec::parse(image_network, &domains),
            domains,
            cache,
            source: source.into(),
            generation: NEXT.fetch_add(1, Ordering::Relaxed),
            cipher: ImageCipher::parse(decryption)?,
            browser,
            browser_routes,
        }))
    }

    pub fn browser_session_for(&self, address: &str) -> Option<String> {
        self.browser.as_ref()?;
        let url = Url::parse(address).ok()?;
        let host = url.host_str()?;
        let remembered = self
            .browser_routes
            .lock()
            .is_ok_and(|routes| routes.contains(&(self.source.clone(), host.to_owned())));
        remembered.then(|| self.source.clone())
    }
    pub fn load(
        self: &Arc<Self>,
        identity: &str,
        strips: u32,
        crop: bool,
        route: Route,
        priority: Priority,
        resolve: impl Fn(u8, &CancellationToken) -> Result<ResolvedImage, Error> + Send + 'static,
    ) -> ImageTicket {
        self.schedule(identity, strips, crop, route, priority, None, resolve)
    }
    pub fn load_url(
        self: &Arc<Self>,
        address: &str,
        headers: serde_json::Value,
        entry: crate::image_disk::ImageCacheEntry,
    ) -> Result<ImageTicket, Error> {
        let url = Url::parse(address).map_err(|_| Error::Unavailable)?;
        if !park_net::public_image_https(&url) {
            return Err(Error::Unavailable);
        }
        let host = url.host_str().ok_or(Error::Unavailable)?.to_owned();
        let browser_session = self.browser_session_for(address);
        let asset = serde_json::json!({"url":address});
        Ok(self.schedule(
            address,
            0,
            false,
            Route {
                host,
                browser_session,
            },
            Priority::Visible,
            Some(entry),
            move |_, _| ResolvedImage::from_page(&asset, &[&headers]),
        ))
    }
    fn schedule(
        self: &Arc<Self>,
        identity: &str,
        strips: u32,
        crop: bool,
        route: Route,
        priority: Priority,
        disk: Option<crate::image_disk::ImageCacheEntry>,
        resolve: impl Fn(u8, &CancellationToken) -> Result<ResolvedImage, Error> + Send + 'static,
    ) -> ImageTicket {
        let loader = self.clone();
        let key = ImageKey {
            source: self.source.clone(),
            identity: format!("{}:{identity}", self.generation),
            strips,
            crop,
        };
        self.pool.request(key, route, priority, move |token| {
            if let Some(ref disk) = disk {
                if let Some(asset) = disk.read(&loader.cache, token)? {
                    return Ok(asset);
                }
            }
            let io = tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .build()
                .map_err(|_| Error::Unavailable)?;
            let mut last = Error::Unavailable;
            for retry in 0..3 {
                if token.is_cancelled() {
                    return Err(Error::Cancelled);
                }
                let resolved = match resolve(retry, token) {
                    Ok(v) => v,
                    Err(
                        e @ (Error::Cancelled
                        | Error::ConfirmationRequired
                        | Error::FirewallBlocked
                        | Error::Limit
                        | Error::Storage),
                    ) => return Err(e),
                    Err(e) => {
                        last = e;
                        continue;
                    }
                };
                let mut headers = HeaderMap::new();
                for name in [
                    header::ACCEPT,
                    header::ACCEPT_LANGUAGE,
                    header::USER_AGENT,
                    header::REFERER,
                    header::ORIGIN,
                ] {
                    if let Some(value) = resolved.headers.get(&name) {
                        if name == header::REFERER || name == header::ORIGIN {
                            let url = value
                                .to_str()
                                .ok()
                                .and_then(|v| Url::parse(v).ok())
                                .ok_or(Error::Unavailable)?;
                            if url.scheme() != "https"
                                || url.port_or_known_default() != Some(443)
                                || !url.username().is_empty()
                                || url.password().is_some()
                                || url.fragment().is_some()
                                || (park_net::authorize(&url, &loader.domains).is_err()
                                    && !loader.image_network.as_ref().is_some_and(|spec| {
                                        park_net::authorize(&url, &spec.domains).is_ok()
                                    }))
                            {
                                return Err(Error::Unavailable);
                            }
                        }
                        headers.insert(name, value.clone());
                    }
                }
                for url in resolved.urls {
                    if !park_net::public_image_https(&url) {
                        last = Error::Unavailable;
                        continue;
                    }
                    let host = url.host_str().unwrap_or_default().to_owned();
                    let browser_spec = loader
                        .image_network
                        .as_ref()
                        .filter(|spec| park_net::authorize(&url, &spec.domains).is_ok());
                    let can_browser = loader.browser.is_some() && browser_spec.is_some();
                    let prefer_browser = can_browser
                        && loader.browser_routes.lock().is_ok_and(|routes| {
                            routes.contains(&(loader.source.clone(), host.clone()))
                        });
                    if !prefer_browser {
                        match Self::fetch_native(
                            &loader,
                            &io,
                            &url,
                            &headers,
                            strips,
                            crop,
                            disk.as_ref(),
                            token,
                        ) {
                            Ok(asset) => return Ok(asset),
                            Err(Error::Cancelled) => return Err(Error::Cancelled),
                            Err(Error::Storage) => return Err(Error::Storage),
                            Err(err) => last = err,
                        }
                    }
                    if let (Some(browser), Some(spec)) = (&loader.browser, browser_spec) {
                        if token.is_cancelled() {
                            return Err(Error::Cancelled);
                        }
                        match Self::fetch_browser(
                            &loader,
                            browser,
                            spec,
                            &url,
                            &headers,
                            strips,
                            crop,
                            disk.as_ref(),
                            token,
                        ) {
                            Ok(asset) => {
                                if let Ok(mut routes) = loader.browser_routes.lock() {
                                    routes.insert((loader.source.clone(), host));
                                }
                                return Ok(asset);
                            }
                            Err(Error::Cancelled) => return Err(Error::Cancelled),
                            Err(Error::Storage) => return Err(Error::Storage),
                            Err(err) => last = err,
                        }
                    }
                }
            }
            Err(last)
        })
    }

    #[allow(clippy::too_many_arguments)]
    fn fetch_native(
        loader: &RemoteImages,
        io: &tokio::runtime::Runtime,
        url: &Url,
        headers: &HeaderMap,
        strips: u32,
        crop: bool,
        disk: Option<&crate::image_disk::ImageCacheEntry>,
        token: &CancellationToken,
    ) -> Result<ImageAsset, Error> {
        let req = Request {
            url: url.clone(),
            method: Method::GET,
            headers: headers.clone(),
            body: None,
            connect_address: None,
            follow_redirects: true,
        };
        let result = io.block_on(loader.transport.execute(
            &loader.session,
            &loader.domains,
            req,
            20 * 1024 * 1024,
            Duration::from_secs(30),
            token,
        ));
        let response = match result {
            Ok(r) if r.status.is_success() => r,
            Err(park_net::Error::Cancelled) => return Err(Error::Cancelled),
            _ => return Err(Error::Unavailable),
        };
        Self::prepare_bytes(loader, response.body.as_ref(), strips, crop, disk, token)
    }

    #[allow(clippy::too_many_arguments)]
    fn fetch_browser(
        loader: &RemoteImages,
        browser: &Arc<dyn BrowserFetcher>,
        spec: &ImageNetworkSpec,
        url: &Url,
        headers: &HeaderMap,
        strips: u32,
        crop: bool,
        disk: Option<&crate::image_disk::ImageCacheEntry>,
        token: &CancellationToken,
    ) -> Result<ImageAsset, Error> {
        let header_pairs: Vec<(String, String)> = headers
            .iter()
            .filter_map(|(k, v)| {
                v.to_str()
                    .ok()
                    .map(|s| (k.as_str().to_owned(), s.to_owned()))
            })
            .collect();
        let response = match browser.fetch_image(
            &loader.source,
            &spec.origin,
            &loader.domains,
            &spec.domains,
            url,
            &header_pairs,
            20 * 1024 * 1024,
            spec.include_credentials,
            token,
        ) {
            Ok(r) if (200..300).contains(&r.status) => r,
            Err(park_net::Error::Cancelled) => return Err(Error::Cancelled),
            _ => return Err(Error::Unavailable),
        };
        Self::prepare_bytes(loader, &response.body, strips, crop, disk, token)
    }

    fn prepare_bytes(
        loader: &RemoteImages,
        raw: &[u8],
        strips: u32,
        crop: bool,
        disk: Option<&crate::image_disk::ImageCacheEntry>,
        token: &CancellationToken,
    ) -> Result<ImageAsset, Error> {
        let mut file =
            tempfile::NamedTempFile::new_in(&loader.cache).map_err(|_| Error::Storage)?;
        let mut decrypted;
        let data = if let Some(cipher) = &loader.cipher {
            decrypted = raw.to_vec();
            cipher.decode(&mut decrypted)?
        } else {
            raw
        };
        file.write_all(data).map_err(|_| Error::Storage)?;
        let asset = prepare(
            PageFile::Temporary(file),
            strips,
            crop,
            &loader.cache,
            token,
        )?;
        if let Some(disk) = disk {
            disk.store(data, token);
        }
        Ok(asset)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct StubImageBrowser {
        calls: AtomicUsize,
        last_credentials: Mutex<Option<bool>>,
    }

    impl BrowserFetcher for StubImageBrowser {
        fn fetch(
            &self,
            _: &str,
            _: &Url,
            _: &[String],
            _: &Url,
            _: &[(String, String)],
            _: usize,
            _: &CancellationToken,
        ) -> std::result::Result<crate::BrowserResponse, park_net::Error> {
            Err(park_net::Error::Blocked)
        }

        fn fetch_image(
            &self,
            _: &str,
            _: &Url,
            _: &[String],
            _: &[String],
            url: &Url,
            _: &[(String, String)],
            _: usize,
            include_credentials: bool,
            _: &CancellationToken,
        ) -> std::result::Result<crate::BrowserResponse, park_net::Error> {
            self.calls.fetch_add(1, Ordering::Relaxed);
            *self.last_credentials.lock().unwrap() = Some(include_credentials);
            let mut png = Vec::new();
            let img = image::DynamicImage::new_rgba8(2, 2);
            img.write_to(&mut std::io::Cursor::new(&mut png), image::ImageFormat::Png)
                .unwrap();
            Ok(crate::BrowserResponse {
                status: 200,
                url: url.clone(),
                body: png,
            })
        }
    }

    #[test]
    fn image_network_spec_distinguishes_site_vs_external_origin_credentials() {
        let same_site = ImageNetworkSpec::parse(
            &serde_json::json!({"mode":"browser","origin":"https://rou.video","domains":["v.rn252.xyz"]}),
            &["rou.video".to_owned()],
        )
        .unwrap();
        assert!(same_site.include_credentials);

        let external = ImageNetworkSpec::parse(
            &serde_json::json!({"mode":"browser","origin":"https://cdn.example-cdn.net","domains":["cdn.example-cdn.net"]}),
            &["tik.porn".to_owned()],
        )
        .unwrap();
        assert!(!external.include_credentials);
    }

    #[test]
    fn browser_routes_memorize_working_host_and_skip_repeating_native_on_unreachable_url() {
        let dir = tempfile::tempdir().unwrap();
        let sessions = Arc::new(park_net::Sessions::new(dir.path()));
        let transport = Arc::new(Transport::new(None, Transport::public_roots()).unwrap());
        let browser = Arc::new(StubImageBrowser {
            calls: AtomicUsize::new(0),
            last_credentials: Mutex::new(None),
        });
        let pool = ImagePool::new(4, 4);
        let routes = Arc::new(Mutex::new(HashSet::new()));
        let loader = RemoteImages::new_with_browser(
            pool,
            transport,
            &sessions,
            "tikporn",
            vec!["tik.porn".into()],
            dir.path().to_path_buf(),
            &serde_json::Value::Null,
            None,
            Some(browser.clone()),
            &serde_json::json!({
                "mode": "browser",
                "origin": "https://image-cdn.tik.porn",
                "domains": ["image-cdn.tik.porn"],
            }),
            routes.clone(),
        )
        .unwrap();
        let asset = loader
            .pool
            .request(
                ImageKey {
                    source: "tikporn".into(),
                    identity: "test:a".into(),
                    strips: 0,
                    crop: false,
                },
                Route {
                    host: "image-cdn.tik.porn".into(),
                    browser_session: Some("tikporn".into()),
                },
                Priority::Visible,
                {
                    let loader = loader.clone();
                    let url = Url::parse("https://image-cdn.tik.porn/a.png").unwrap();
                    let spec = loader.image_network.as_ref().unwrap().clone();
                    move |token| {
                        RemoteImages::fetch_browser(
                            &loader,
                            loader.browser.as_ref().unwrap(),
                            &spec,
                            &url,
                            &HeaderMap::new(),
                            0,
                            false,
                            None,
                            token,
                        )
                    }
                },
            )
            .wait(|| false)
            .unwrap();
        assert_eq!(asset.width, 2);
        assert_eq!(browser.calls.load(Ordering::Relaxed), 1);
        assert_eq!(*browser.last_credentials.lock().unwrap(), Some(true));
        routes
            .lock()
            .unwrap()
            .insert(("tikporn".into(), "image-cdn.tik.porn".into()));
        assert_eq!(
            loader.browser_session_for("https://image-cdn.tik.porn/a.png"),
            Some("tikporn".into())
        );

        let external_loader = RemoteImages::new_with_browser(
            ImagePool::new(4, 4),
            Transport::new(None, Transport::public_roots())
                .unwrap()
                .into(),
            &sessions,
            "risu",
            vec!["risu.example".into()],
            dir.path().to_path_buf(),
            &serde_json::Value::Null,
            None,
            Some(browser.clone()),
            &serde_json::json!({
                "mode": "browser",
                "origin": "https://cdn.example-cdn.net",
                "domains": ["cdn.example-cdn.net"],
            }),
            routes.clone(),
        )
        .unwrap();
        let ext_spec = external_loader.image_network.as_ref().unwrap().clone();
        let ext_url = Url::parse("https://cdn.example-cdn.net/a.png").unwrap();
        let token = CancellationToken::new();
        RemoteImages::fetch_browser(
            &external_loader,
            external_loader.browser.as_ref().unwrap(),
            &ext_spec,
            &ext_url,
            &HeaderMap::new(),
            0,
            false,
            None,
            &token,
        )
        .unwrap();
        assert_eq!(*browser.last_credentials.lock().unwrap(), Some(false));
    }
}
