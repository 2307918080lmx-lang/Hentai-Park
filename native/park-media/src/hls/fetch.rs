use super::{
    decode, parse, Error, Kind, MediaList, Playlist, Result, Segment, MANIFEST_LIMIT, SEGMENT_LIMIT,
};
use crate::read_retry::{transient_status, MediaReadRetries};
use crate::VideoSource;
use http::{HeaderMap, Method};
use park_net::{Purpose, Request, Session, Transport};
use std::{
    collections::HashMap,
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};
use tokio_util::sync::CancellationToken;
use url::Url;

pub struct HlsClient {
    transport: Arc<Transport>,
    browser: Option<Arc<dyn crate::BrowserFetcher>>,
    source: String,
    browser_session: String,
    read_id: AtomicUsize,
    missing_first_playlist: AtomicBool,
    access_failure: Mutex<(usize, Option<Error>)>,
    session: Session,
    grant: VideoSource,
    keys: Mutex<HashMap<Url, [u8; 16]>>,
    refresh: AtomicUsize,
}
impl Drop for HlsClient {
    fn drop(&mut self) {
        if self.grant.browser_origin.is_some() {
            if let Some(browser) = &self.browser {
                browser.close_session(&self.source, &self.browser_session);
            }
        }
    }
}
impl HlsClient {
    pub fn new(transport: Arc<Transport>, session: Session, grant: VideoSource) -> Result<Self> {
        Self::new_with_browser(transport, session, grant, String::new(), None)
    }
    pub fn new_with_browser(
        transport: Arc<Transport>,
        session: Session,
        grant: VideoSource,
        source: String,
        browser: Option<Arc<dyn crate::BrowserFetcher>>,
    ) -> Result<Self> {
        if session.purpose() != Purpose::Media
            || !grant.hls
            || (grant.browser_origin.is_some() && browser.is_none())
        {
            return Err(Error::Unavailable);
        }
        static NEXT_BROWSER_SESSION: std::sync::atomic::AtomicU64 =
            std::sync::atomic::AtomicU64::new(1);
        Ok(Self {
            transport,
            browser,
            source,
            browser_session: NEXT_BROWSER_SESSION
                .fetch_add(1, Ordering::Relaxed)
                .to_string(),
            read_id: AtomicUsize::new(1),
            missing_first_playlist: AtomicBool::new(false),
            access_failure: Mutex::default(),
            session,
            grant,
            keys: Mutex::default(),
            refresh: AtomicUsize::new(0),
        })
    }
    fn authorized(&self, url: &Url) -> bool {
        park_net::public_https(url)
            && (self.grant.session_scope
                || url.host_str().is_some_and(|h| {
                    self.grant
                        .domains
                        .iter()
                        .any(|d| h == d || h.strip_suffix(d).is_some_and(|s| s.ends_with('.')))
                }))
    }
    pub fn check_stream(&self) -> Result<()> {
        match self
            .access_failure
            .lock()
            .map_err(|_| Error::Unavailable)?
            .1
        {
            Some(error) => Err(error),
            None => Ok(()),
        }
    }

    async fn bytes(
        &self,
        url: &Url,
        limit: usize,
        token: &CancellationToken,
    ) -> Result<(Url, Vec<u8>)> {
        if !self.authorized(url) {
            return Err(Error::Unavailable);
        }
        let mut headers = HeaderMap::new();
        for (k, v) in &self.grant.headers {
            if !k.as_str().starts_with("x-") || url.origin() == self.grant.header_origin {
                headers.insert(k.clone(), v.clone());
            }
        }
        let id = self.read_id.fetch_add(1, Ordering::Relaxed);
        // Blocked also covers locally rejected URLs and unsupported encodings.
        // Report a server denial only when the response actually carried 403.
        let forbidden = AtomicBool::new(false);
        let result = MediaReadRetries::default()
            .read(token, || async {
                if let Some(origin) = &self.grant.browser_origin {
                    let browser = self.browser.clone().ok_or(park_net::Error::Blocked)?;
                    let source = self.source.clone();
                    let browser_session = self.browser_session.clone();
                    let origin = origin.clone();
                    let domains = self.grant.origin_domains.clone();
                    let req_url = url.clone();
                    let req_headers: Vec<(String, String)> = headers
                        .iter()
                        .filter_map(|(k, v)| {
                            v.to_str()
                                .ok()
                                .map(|val| (k.as_str().to_owned(), val.to_owned()))
                        })
                        .collect();
                    let cancel = token.clone();
                    let join = tokio::task::spawn_blocking(move || {
                        browser.fetch_session(
                            &source,
                            &browser_session,
                            &origin,
                            &domains,
                            &req_url,
                            &req_headers,
                            limit,
                            &cancel,
                        )
                    });
                    let fetched = tokio::select! {
                        biased;
                        _ = token.cancelled() => return Err(park_net::Error::Cancelled),
                        res = join => res.map_err(|_| park_net::Error::Network)??,
                    };
                    let status = http::StatusCode::from_u16(fetched.status)
                        .map_err(|_| park_net::Error::Blocked)?;
                    if transient_status(status) {
                        return Err(park_net::Error::Network);
                    }
                    if status == http::StatusCode::FORBIDDEN {
                        forbidden.store(true, Ordering::Relaxed);
                    }
                    if !status.is_success() || !self.authorized(&fetched.url) {
                        return Err(park_net::Error::Blocked);
                    }
                    if fetched.body.is_empty() || fetched.body.len() > limit {
                        return Err(park_net::Error::Limit);
                    }
                    return Ok((fetched.url, fetched.body));
                }
                let request = Request {
                    url: url.clone(),
                    method: Method::GET,
                    headers: headers.clone(),
                    body: None,
                    connect_address: None,
                    follow_redirects: true,
                };
                let mut response = self
                    .transport
                    .open_media(
                        &self.session,
                        &self.grant.domains,
                        request,
                        Duration::from_secs(60),
                        token,
                        self.grant.session_scope,
                    )
                    .await?;
                if id == 1
                    && response.status == http::StatusCode::NOT_FOUND
                    && url == &self.grant.url
                {
                    self.missing_first_playlist.store(true, Ordering::Relaxed);
                }
                if response.status == http::StatusCode::FORBIDDEN {
                    forbidden.store(true, Ordering::Relaxed);
                }
                if transient_status(response.status) {
                    return Err(park_net::Error::Network);
                }
                if !response.status.is_success()
                    || response
                        .headers
                        .get(http::header::CONTENT_ENCODING)
                        .is_some_and(|v| v != "identity")
                {
                    return Err(park_net::Error::Blocked);
                }
                let mut bytes = Vec::new();
                while let Some(chunk) = response.next_chunk().await? {
                    if chunk.len() > limit - bytes.len() {
                        return Err(park_net::Error::Limit);
                    }
                    bytes.extend_from_slice(&chunk);
                }
                Ok((response.url, bytes))
            })
            .await
            .map_err(|error| match error {
                park_net::Error::Cancelled => Error::Cancelled,
                park_net::Error::FirewallBlocked => Error::FirewallBlocked,
                park_net::Error::Blocked if forbidden.load(Ordering::Relaxed) => {
                    Error::AccessDenied
                }
                park_net::Error::ConfirmationRequired => Error::ConfirmationRequired,
                park_net::Error::Limit => Error::Limit,
                _ => Error::Unavailable,
            });
        // Completion order can differ from request order during prefetch and seeks.
        if !matches!(result, Err(Error::Cancelled)) {
            let mut latest = self.access_failure.lock().map_err(|_| Error::Unavailable)?;
            if id > latest.0 {
                let access = match result {
                    Err(
                        error @ (Error::FirewallBlocked
                        | Error::ConfirmationRequired
                        | Error::AccessDenied),
                    ) => Some(error),
                    _ => None,
                };
                *latest = (id, access);
            }
        }
        result
    }
    async fn playlist(&self, url: &Url, live: bool, token: &CancellationToken) -> Result<Playlist> {
        if token.is_cancelled() {
            return Err(Error::Cancelled);
        }
        let parsed = if let Some(prepared) = self.grant.prepared.as_ref().filter(|p| &p.url == url)
        {
            Playlist::Media(prepared.playlist.clone())
        } else {
            let (base, body) = self.bytes(url, MANIFEST_LIMIT, token).await?;
            parse(&body, &base, live)?
        };
        let ok = match &parsed {
            Playlist::Master(variants) => variants.iter().all(|v| {
                self.authorized(&v.url) && v.audio.as_ref().is_none_or(|a| self.authorized(a))
            }),
            Playlist::Media(list) => list.initialization.iter().chain(&list.segments).all(|s| {
                self.authorized(&s.url)
                    && s.encryption
                        .as_ref()
                        .is_none_or(|k| self.authorized(&k.url))
            }),
        };
        if ok {
            Ok(parsed)
        } else {
            Err(Error::Unavailable)
        }
    }
    pub fn missing_first_playlist(&self) -> bool {
        self.missing_first_playlist.load(Ordering::Relaxed)
    }

    pub fn accepts_refresh(&self, replacement: &VideoSource) -> bool {
        replacement.hls
            && replacement.browser_origin.is_none()
            && replacement.prepared.is_none()
            && replacement.url[..url::Position::AfterQuery]
                != self.grant.url[..url::Position::AfterQuery]
    }

    pub async fn variants(
        &self,
        live: bool,
        token: &CancellationToken,
    ) -> Result<Vec<VideoSource>> {
        let Playlist::Master(list) = self.playlist(&self.grant.url, live, token).await? else {
            return Ok(vec![self.grant.clone()]);
        };
        let preferred = list
            .iter()
            .position(|v| v.height <= self.grant.quality)
            .unwrap_or(0);
        Ok(list
            .into_iter()
            .enumerate()
            .map(|(i, v)| {
                let mut source = self.grant.clone();
                source.url = v.url;
                source.audio = v.audio;
                source.quality = v.height;
                source.selection_format = "hls".into();
                source.preferred = source.preferred && i == preferred;
                source.label = if v.height == 0 {
                    format!("{} kbps", (v.bandwidth + 500) / 1000)
                } else {
                    format!("{}P", v.height)
                };
                source
            })
            .collect())
    }
    pub async fn media(
        &self,
        url: &Url,
        live: bool,
        token: &CancellationToken,
    ) -> Result<MediaList> {
        match self.playlist(url, live, token).await? {
            Playlist::Media(media) => Ok(media),
            Playlist::Master(_) => Err(Error::Unavailable),
        }
    }
    pub fn video_url(&self) -> &Url {
        &self.grant.url
    }
    pub fn audio_url(&self) -> Option<&Url> {
        self.grant.audio.as_ref()
    }
    async fn read_once(&self, segment: &Segment, token: &CancellationToken) -> Result<Vec<u8>> {
        let (_, body) = self.bytes(&segment.url, SEGMENT_LIMIT, token).await?;
        let key = if let Some(enc) = &segment.encryption {
            let hit = self
                .keys
                .lock()
                .map_err(|_| Error::Storage)?
                .get(&enc.url)
                .copied();
            let prepared = self
                .grant
                .prepared
                .as_ref()
                .and_then(|p| p.keys.get(&enc.url))
                .copied();
            let key = if let Some(value) = prepared.or(hit) {
                value
            } else {
                let (_, data) = self.bytes(&enc.url, 16, token).await?;
                let value = <[u8; 16]>::try_from(data).map_err(|_| Error::Unavailable)?;
                let mut keys = self.keys.lock().map_err(|_| Error::Storage)?;
                if keys.len() >= 128 {
                    keys.clear();
                }
                keys.insert(enc.url.clone(), value);
                value
            };
            Some((key, enc.iv))
        } else {
            None
        };
        let kind = segment.kind;
        let read = tokio::task::spawn_blocking(move || {
            decode(&body, kind, key.as_ref().map(|(k, v)| (k, v)))
        });
        let decoded = tokio::select! {biased;_=token.cancelled()=>return Err(Error::Cancelled),r=read=>r.map_err(|_|Error::Unavailable)?};
        if decoded.is_err() {
            if let Some(enc) = &segment.encryption {
                self.keys
                    .lock()
                    .map_err(|_| Error::Storage)?
                    .remove(&enc.url);
            }
        }
        decoded
    }
    async fn candidates(&self, segment: &Segment, token: &CancellationToken) -> Result<Vec<u8>> {
        match self.read_once(segment, token).await {
            Err(Error::Unavailable) => (),
            result => return result,
        }
        if let Some(names) = segment
            .url
            .host_str()
            .and_then(|h| self.grant.fallback.get(h))
        {
            for name in names {
                let mut next = segment.clone();
                next.url
                    .set_host(Some(name))
                    .map_err(|_| Error::Unavailable)?;
                if let Some(enc) = &mut next.encryption {
                    if enc.url.host_str() == segment.url.host_str() {
                        enc.url
                            .set_host(Some(name))
                            .map_err(|_| Error::Unavailable)?;
                    }
                }
                match self.read_once(&next, token).await {
                    Err(Error::Unavailable) => (),
                    result => return result,
                }
            }
        }
        Err(Error::Unavailable)
    }
    pub async fn segment(
        &self,
        playlist: &Url,
        segment: &Segment,
        live: bool,
        token: &CancellationToken,
    ) -> Result<Vec<u8>> {
        match self.candidates(segment, token).await {
            Err(Error::Unavailable) if !live => (),
            res => return res,
        }
        for _ in 0..2 {
            let mut refresh = playlist.clone();
            let counter = self.refresh.fetch_add(1, Ordering::Relaxed) % 3;
            if self
                .grant
                .prepared
                .as_ref()
                .is_none_or(|p| &p.url != playlist)
            {
                refresh
                    .query_pairs_mut()
                    .append_pair("__park_refresh", &counter.to_string());
            }
            let list = match self.media(&refresh, false, token).await {
                Ok(v) => v,
                Err(Error::Unavailable) => continue,
                Err(e) => return Err(e),
            };
            let next = if segment.kind == Kind::Init {
                list.initialization.as_ref()
            } else {
                list.segments
                    .iter()
                    .find(|s| s.sequence == segment.sequence)
            };
            let Some(next) = next
                .filter(|s| s.kind == segment.kind && (s.seconds - segment.seconds).abs() < 0.001)
            else {
                continue;
            };
            match self.candidates(next, token).await {
                Err(Error::Unavailable) => continue,
                res => return res,
            }
        }
        Err(Error::Unavailable)
    }
}

#[cfg(test)]
mod browser_session_tests {
    use super::*;
    use crate::{BrowserFetcher, BrowserResponse};
    use park_net::Sessions;
    use serde_json::json;

    #[derive(Default)]
    struct Browser(Mutex<Vec<(String, String)>>, std::sync::atomic::AtomicUsize);
    impl BrowserFetcher for Browser {
        fn fetch(
            &self,
            _: &str,
            _: &Url,
            _: &[String],
            url: &Url,
            _: &[(String, String)],
            _: usize,
            _: &CancellationToken,
        ) -> std::result::Result<BrowserResponse, park_net::Error> {
            match self.1.fetch_add(1, Ordering::SeqCst) {
                0 => Ok(BrowserResponse {
                    status: 503,
                    url: url.clone(),
                    body: vec![],
                }),
                1 => Ok(BrowserResponse {
                    status: 200,
                    url: url.clone(),
                    body: b"demo".to_vec(),
                }),
                2 => Err(park_net::Error::ConfirmationRequired),
                4 => Ok(BrowserResponse {
                    status: 200,
                    url: url.clone(),
                    body: b"demo".to_vec(),
                }),
                5 => Err(park_net::Error::Blocked),
                6 => Ok(BrowserResponse {
                    status: 403,
                    url: url.clone(),
                    body: vec![],
                }),
                7 => Ok(BrowserResponse {
                    status: 200,
                    url: url.clone(),
                    body: b"demo".to_vec(),
                }),
                _ => Err(park_net::Error::FirewallBlocked),
            }
        }
        fn close_session(&self, source: &str, session: &str) {
            self.0.lock().unwrap().push((source.into(), session.into()));
        }
    }

    #[test]
    fn browser_media_sessions_close_independently() {
        let root = tempfile::tempdir().unwrap();
        let sessions = Sessions::new(root.path());
        let session = sessions.partition("demo", Purpose::Media).unwrap();
        let transport = Arc::new(Transport::new(None, Transport::public_roots()).unwrap());
        let browser = Arc::new(Browser::default());
        let grant = VideoSource::from_plugin(
            &json!({"domains":["example.com"],"media":{"mode":"browser","scope":"session","origin":"https://example.com"}}),
            &json!({"url":"https://media.example.com/demo.m3u8","format":"hls"}),
        ).unwrap();
        let first = HlsClient::new_with_browser(
            transport.clone(),
            session.clone(),
            grant.clone(),
            "demo".into(),
            Some(browser.clone()),
        )
        .unwrap();
        let second = HlsClient::new_with_browser(
            transport,
            session,
            grant,
            "demo".into(),
            Some(browser.clone()),
        )
        .unwrap();
        assert_ne!(first.browser_session, second.browser_session);
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_time()
            .build()
            .unwrap();
        let url = Url::parse("https://media.example.com/demo.m3u8").unwrap();
        let token = CancellationToken::new();
        let read = || runtime.block_on(first.bytes(&url, 1024, &token));
        assert_eq!(read().unwrap().1, b"demo");
        assert_eq!(browser.1.load(Ordering::SeqCst), 2);
        assert_eq!(read(), Err(Error::ConfirmationRequired));
        assert_eq!(first.check_stream(), Err(Error::ConfirmationRequired));
        assert_eq!(second.check_stream(), Ok(()));
        assert_eq!(read(), Err(Error::FirewallBlocked));
        assert_eq!(first.check_stream(), Err(Error::FirewallBlocked));
        assert_eq!(browser.1.load(Ordering::SeqCst), 4);
        assert_eq!(read().unwrap().1, b"demo");
        assert_eq!(first.check_stream(), Ok(()));
        assert_eq!(read(), Err(Error::Unavailable));
        assert_eq!(first.check_stream(), Ok(()));
        assert_eq!(browser.1.load(Ordering::SeqCst), 6);
        assert_eq!(read(), Err(Error::AccessDenied));
        assert_eq!(first.check_stream(), Err(Error::AccessDenied));
        assert_eq!(second.check_stream(), Ok(()));
        assert_eq!(read().unwrap().1, b"demo");
        assert_eq!(first.check_stream(), Ok(()));
        token.cancel();
        assert_eq!(read(), Err(Error::Cancelled));
        assert_eq!(browser.1.load(Ordering::SeqCst), 8);
        drop(first);
        assert_eq!(browser.0.lock().unwrap().len(), 1);
        drop(second);
        let closed = browser.0.lock().unwrap();
        assert_eq!(closed.len(), 2);
        assert_ne!(closed[0].1, closed[1].1);
        assert_eq!(closed[0].0, "demo");
    }
}
