use crate::{public_https, Error, Request};
use http::Method;
use std::sync::Mutex;
use tokio_util::sync::CancellationToken;
use url::{Origin, Url};

enum Observed {
    Empty,
    One(Origin, CancellationToken),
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
    fn browser_reads_require_same_origin_and_live_session_for_replay() {
        let root = tempfile::tempdir().unwrap();
        let sessions = test_sessions(root.path());
        let session = sessions.partition("demo", Purpose::Source).unwrap();
        let page = Url::parse("https://demo.example.org/item").unwrap();
        let other = Url::parse("https://other.example.org/item").unwrap();
        let observed = ReadScope::observe();
        observed.browser_read(&page, &Method::GET, false, &session).unwrap();
        let replay = observed.replay(&page).unwrap();
        assert!(replay.is_replay());
        replay.browser_read(&page, &Method::HEAD, false, &session).unwrap();
        assert!(replay.browser_read(&other, &Method::GET, false, &session).is_err());

        let observed = ReadScope::observe();
        observed.browser_read(&page, &Method::POST, true, &session).unwrap();
        assert!(observed.replay(&page).is_none());

        let observed = ReadScope::observe();
        observed.browser_read(&page, &Method::GET, false, &session).unwrap();
        session.clear().unwrap();
        assert!(observed.replay(&page).is_none());
    }

    #[test]
    fn document_headers_follow_session_generation() {
        let root = tempfile::tempdir().unwrap();
        let sessions = test_sessions(root.path());
        let mut headers = http::HeaderMap::new();
        headers.insert("x-demo", http::HeaderValue::from_static("sample"));
        headers.insert(http::header::USER_AGENT, http::HeaderValue::from_static("demo-agent"));
        let session = sessions.partition("demo", Purpose::Source).unwrap().with_request_headers(headers);
        let window = session.site_window(vec!["example.org".into()], true).unwrap();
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
        scope.browser_read(&url, &Method::GET, false, &session).unwrap();
        let replay = scope.replay(&url).unwrap();
        let window = session.site_window(domains.clone(), true).unwrap();
        window.finish_verification(&url, &["demo=sample; Path=/; Secure".to_owned()], "Demo-UA").unwrap();
        assert_eq!(session.cookies(&url, &domains).unwrap().get("demo").map(String::as_str), Some("sample"));
        assert_eq!(session.verified_agent(&url).unwrap().unwrap(), "Demo-UA");
        assert!(!other.cookies(&url, &domains).unwrap().contains_key("demo"));
        assert!(other.verified_agent(&url).unwrap().is_none());
        replay.browser_read(&url, &Method::GET, false, &session).unwrap();
        session.clear().unwrap();
        assert!(!replay.active());
    }
}

/// 首次读取只记录网络操作的来源。手动确认后的读取在发出每一跳前执行同一约束。
pub struct ReadScope {
    observed: Mutex<Observed>,
    required: Option<(Origin, CancellationToken)>,
}

impl ReadScope {
    pub fn observe() -> Self {
        Self {
            observed: Mutex::new(Observed::Empty),
            required: None,
        }
    }

    pub fn replay(&self, page: &Url) -> Option<Self> {
        let state = self.observed.lock().ok()?;
        let Observed::One(origin, generation) = &*state else {
            return None;
        };
        if origin != &page.origin() || generation.is_cancelled() {
            return None;
        }
        Some(Self {
            observed: Mutex::new(Observed::Empty),
            required: Some((origin.clone(), generation.clone())),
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

    pub fn browser_read(&self, url: &Url, method: &Method, has_body: bool, session: &crate::Session) -> Result<(), Error> {
        let request = Request {
            url: url.clone(), method: method.clone(), body: has_body.then(|| Vec::new().into()),
            headers: Default::default(), connect_address: None, follow_redirects: true,
        };
        self.hop(&request, &session.token()?)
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
            || request.body.is_some()
            || !public_https(&request.url)
        {
            return self.side_effect();
        }
        let origin = request.url.origin();
        if self
            .required
            .as_ref()
            .is_some_and(|(expected, _)| *expected != origin)
        {
            return self.side_effect();
        }
        let mut state = self.observed.lock().map_err(|_| Error::Blocked)?;
        match &*state {
            Observed::Empty => *state = Observed::One(origin, generation.clone()),
            Observed::One(previous, token) if *previous != origin || token.is_cancelled() => {
                *state = Observed::Ineligible
            }
            _ => {}
        }
        Ok(())
    }
}
