use crate::{public_https, Error, Request};
use http::Method;
use std::sync::Mutex;
use tokio_util::sync::CancellationToken;
use url::Url;

enum Observed {
    Empty,
    One(Url, CancellationToken),
    Ineligible,
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{Purpose, Sessions};

    // 这些测试要写入 Cookie 分区，按宿主的顺序先安装同一个演示密钥。
    fn test_sessions(root: &std::path::Path) -> Sessions {
        park_storage::privacy::install(vec![7; 32]).unwrap();
        Sessions::new(root)
    }

    #[test]
    fn read_only_query_is_bound_to_one_original_request() {
        let root = tempfile::tempdir().unwrap();
        let session = Sessions::new(root.path())
            .partition("demo", Purpose::Source)
            .unwrap();
        let page = Url::parse("https://demo.example.org/search").unwrap();
        let scope = ReadScope::observe();
        scope.browser_query(&page, "q=demo", &session).unwrap();
        let replay = scope.replay(&page).unwrap();
        replay.browser_query(&page, "q=demo", &session).unwrap();
        assert!(replay.browser_query(&page, "q=demo", &session).is_err());
        let replay = scope.replay(&page).unwrap();
        assert!(replay.browser_query(&page, "q=changed", &session).is_err());
        let replay = scope.replay(&page).unwrap();
        assert!(replay
            .browser_query(&page.join("/other").unwrap(), "q=demo", &session)
            .is_err());
        let replay = scope.replay(&page).unwrap();
        assert!(replay
            .browser_read(&page, &Method::POST, true, &session)
            .is_err());
        let refresh = ReadScope::observe_single_get();
        refresh.browser_query(&page, "q=demo", &session).unwrap();
        assert!(refresh.replay(&page).is_none());
    }

    #[test]
    fn browser_reads_require_same_origin_and_live_session_for_replay() {
        let root = tempfile::tempdir().unwrap();
        let sessions = test_sessions(root.path());
        let session = sessions.partition("demo", Purpose::Source).unwrap();
        let page = Url::parse("https://demo.example.org/item").unwrap();
        let other = Url::parse("https://other.example.org/item").unwrap();
        let observed = ReadScope::observe();
        observed
            .browser_read(&page, &Method::GET, false, &session)
            .unwrap();
        let replay = observed.replay(&page).unwrap();
        assert!(replay.is_replay());
        replay
            .browser_read(&page, &Method::HEAD, false, &session)
            .unwrap();
        assert!(replay
            .browser_read(&other, &Method::GET, false, &session)
            .is_err());

        let observed = ReadScope::observe();
        observed
            .browser_read(&page, &Method::POST, true, &session)
            .unwrap();
        assert!(observed.replay(&page).is_none());

        let observed = ReadScope::observe();
        observed
            .browser_read(&page, &Method::GET, false, &session)
            .unwrap();
        session.clear().unwrap();
        assert!(observed.replay(&page).is_none());
    }

    #[test]
    fn document_headers_follow_session_generation() {
        let root = tempfile::tempdir().unwrap();
        let sessions = test_sessions(root.path());
        let mut headers = http::HeaderMap::new();
        headers.insert("x-demo", http::HeaderValue::from_static("sample"));
        headers.insert(
            http::header::USER_AGENT,
            http::HeaderValue::from_static("demo-agent"),
        );
        let session = sessions
            .partition("demo", Purpose::Source)
            .unwrap()
            .with_request_headers(headers);
        let window = session
            .site_window(vec!["example.org".into()], true)
            .unwrap();
        let exported = window.request_headers().unwrap();
        assert_eq!(exported.get("x-demo").map(String::as_str), Some("sample"));
        assert!(!exported.contains_key("user-agent"));
        session.clear().unwrap();
        assert!(window.request_headers().is_err());
    }

    #[test]
    fn manual_verification_commits_cookie_and_agent_to_same_partition() {
        let root = tempfile::tempdir().unwrap();
        let sessions = test_sessions(root.path());
        let session = sessions.partition("demo", Purpose::Source).unwrap();
        let other = sessions.partition("other", Purpose::Source).unwrap();
        let url = Url::parse("https://example.com/demo").unwrap();
        let domains = vec!["example.com".to_owned()];
        let scope = ReadScope::observe();
        scope
            .browser_read(&url, &Method::GET, false, &session)
            .unwrap();
        let replay = scope.replay(&url).unwrap();
        let window = session.site_window(domains.clone(), true).unwrap();
        window
            .finish_verification(&url, &["demo=sample; Path=/; Secure".to_owned()], "Demo-UA")
            .unwrap();
        assert_eq!(
            session
                .cookies(&url, &domains)
                .unwrap()
                .get("demo")
                .map(String::as_str),
            Some("sample")
        );
        assert_eq!(session.verified_agent(&url).unwrap().unwrap(), "Demo-UA");
        assert!(!other.cookies(&url, &domains).unwrap().contains_key("demo"));
        assert!(other.verified_agent(&url).unwrap().is_none());
        replay
            .browser_read(&url, &Method::GET, false, &session)
            .unwrap();
        session.clear().unwrap();
        assert!(!replay.active());
    }
}

/// 首次读取只记录网络操作的来源。手动确认后的读取在发出每一跳前执行同一约束。
pub struct ReadScope {
    observed: Mutex<Observed>,
    required: Option<(Url, CancellationToken)>,
    single_get: bool,
    home_feed: bool,
    // Only an explicitly read-only query may be resumed. Never retain its raw body.
    query: Mutex<Option<[u8; 32]>>,
    expected_query: Option<[u8; 32]>,
}

impl ReadScope {
    pub fn observe() -> Self {
        Self {
            observed: Mutex::new(Observed::Empty),
            required: None,
            single_get: false,
            home_feed: false,
            query: Mutex::new(None),
            expected_query: None,
        }
    }

    /// 自动刷新播放地址只允许重新读取首次调用中唯一一次 GET 的原地址。
    pub fn observe_single_get() -> Self {
        Self {
            single_get: true,
            ..Self::observe()
        }
    }

    pub fn observe_home_feed() -> Self {
        Self {
            home_feed: true,
            ..Self::observe()
        }
    }

    pub fn is_single_get(&self) -> bool {
        self.single_get
    }

    pub fn replay(&self, page: &Url) -> Option<Self> {
        self.continuation(Some(page))
    }

    /// 首页瞬时失败后的下一次读取。沿用原分区、同源和只读查询约束，
    /// 不允许把一次人工确认再次转换成自动重放。
    pub fn feed_retry(&self) -> Option<Self> {
        self.continuation(None)
    }

    // Only a feed can retry automatically. A subsequent manual confirmation
    // always ends the retry chain, even if its own read fails.
    fn continuation(&self, confirmation: Option<&Url>) -> Option<Self> {
        if !self.home_feed && (confirmation.is_none() || self.is_replay()) {
            return None;
        }
        if !self.active() {
            return None;
        }
        let state = self.observed.lock().ok()?;
        let Observed::One(url, generation) = &*state else {
            return None;
        };
        if generation.is_cancelled()
            || confirmation.is_some_and(|page| page.origin() != url.origin())
        {
            return None;
        }
        Some(Self {
            required: Some((url.clone(), generation.clone())),
            home_feed: confirmation.is_none(),
            single_get: self.single_get,
            expected_query: *self.query.lock().ok()?,
            ..Self::observe()
        })
    }

    pub fn active(&self) -> bool {
        self.required.as_ref().is_none_or(|(_, token)| {
            !token.is_cancelled()
                && self
                    .observed
                    .lock()
                    .is_ok_and(|state| !matches!(*state, Observed::Ineligible))
        })
    }

    /// Browser replay cannot inspect individual redirects, so it must reject them.
    pub fn is_replay(&self) -> bool {
        self.required.is_some()
    }

    pub fn browser_read(
        &self,
        url: &Url,
        method: &Method,
        has_body: bool,
        session: &crate::Session,
    ) -> Result<(), Error> {
        let request = Request {
            url: url.clone(),
            method: method.clone(),
            body: has_body.then(|| Vec::new().into()),
            headers: Default::default(),
            connect_address: None,
            follow_redirects: true,
        };
        self.hop(&request, &session.token()?)
    }

    pub fn browser_query(
        &self,
        url: &Url,
        body: &str,
        session: &crate::Session,
    ) -> Result<(), Error> {
        self.record_query(url, body.as_bytes(), &session.token()?)
    }

    pub(crate) fn record_query(
        &self,
        url: &Url,
        body: &[u8],
        epoch: &CancellationToken,
    ) -> Result<(), Error> {
        use sha2::{Digest, Sha256};
        if self.single_get || body.len() > 2_097_152 || !public_https(url) {
            return self.side_effect();
        }
        let mut hash = Sha256::new();
        hash.update(url.as_str().as_bytes());
        hash.update([0]);
        hash.update(body);
        let fingerprint: [u8; 32] = hash.finalize().into();
        {
            let mut query = self.query.lock().map_err(|_| Error::Blocked)?;
            if (self.is_replay() && (self.expected_query != Some(fingerprint) || query.is_some()))
                || query.is_some_and(|previous| previous != fingerprint)
            {
                drop(query);
                return self.side_effect();
            }
            *query = Some(fingerprint);
        }
        self.record_origin(url, epoch)
    }

    pub fn side_effect(&self) -> Result<(), Error> {
        *self.observed.lock().map_err(|_| Error::Blocked)? = Observed::Ineligible;
        if self.required.is_some() {
            Err(Error::Blocked)
        } else {
            Ok(())
        }
    }

    pub(crate) fn hop(
        &self,
        request: &Request,
        generation: &CancellationToken,
    ) -> Result<(), Error> {
        if !self.active() {
            return Err(Error::Cancelled);
        }
        if !matches!(request.method, Method::GET | Method::HEAD)
            || (self.single_get && request.method != Method::GET)
            || request.body.is_some()
            || !public_https(&request.url)
        {
            return self.side_effect();
        }
        self.record_origin(&request.url, generation)
    }

    fn record_origin(&self, url: &Url, generation: &CancellationToken) -> Result<(), Error> {
        if !self.active() || generation.is_cancelled() {
            return Err(Error::Cancelled);
        }
        if self.required.as_ref().is_some_and(|(expected, _)| {
            if self.single_get {
                expected != url
            } else {
                expected.origin() != url.origin()
            }
        }) {
            return self.side_effect();
        }
        let mut state = self.observed.lock().map_err(|_| Error::Blocked)?;
        match &*state {
            Observed::Empty => *state = Observed::One(url.clone(), generation.clone()),
            Observed::One(previous, token)
                if self.single_get || previous.origin() != url.origin() || token.is_cancelled() =>
            {
                *state = Observed::Ineligible;
                if self.is_replay() {
                    return Err(Error::Blocked);
                }
            }
            _ => {}
        }
        Ok(())
    }
}
