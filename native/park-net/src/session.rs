use crate::Error;
use cookie_store::CookieStore;
use http::{header::SET_COOKIE, HeaderMap};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use tokio_util::sync::CancellationToken;
use url::Url;

#[derive(Clone, Copy, Hash, PartialEq, Eq)]
pub enum Purpose {
    Source,
    Media,
    ExternalImage,
    Repository,
    Translation,
}
impl Purpose {
    pub(crate) fn credentials(self) -> bool {
        matches!(self, Self::Source)
    }
}

struct Partition {
    checkpoint: Option<String>,
    verified_agents: HashMap<url::Origin, http::HeaderValue>,
    jar: CookieStore,
    generation: CancellationToken,
    directory: Option<PathBuf>,
    reload: bool,
}
impl Partition {
    fn commit(&mut self, jar: CookieStore) -> Result<(), Error> {
        if let Some(directory) = &self.directory {
            self.reload = true;
            crate::jar::save(directory, &jar)?;
        }
        self.jar = jar;
        self.reload = false;
        Ok(())
    }
}

fn seed_entries(store: &CookieStore, domains: &[String]) -> Vec<(String, String)> {
    let mut rows = Vec::new();
    for c in store.iter_unexpired() {
        let host = match &c.domain {
            cookie_store::CookieDomain::HostOnly(h) | cookie_store::CookieDomain::Suffix(h) => h,
            _ => continue,
        };
        let Ok(mut url) = Url::parse(&format!("https://{host}/")) else {
            continue;
        };
        if !crate::public_https(&url) || crate::authorize(&url, domains).is_err() {
            continue;
        }
        url.set_path(c.path.as_ref());
        let mut raw = cookie::Cookie::from(c.clone());
        raw.set_path(c.path.as_ref().to_string());
        if let Some(value) = c.secure() {
            raw.set_secure(value);
        }
        if let Some(value) = c.http_only() {
            raw.set_http_only(value);
        }
        if let Some(value) = c.same_site() {
            raw.set_same_site(value);
        }
        rows.push((url.to_string(), raw.to_string()));
    }
    rows
}

fn parse_webview_cookie<'a>(
    url: &Url,
    domains: &[String],
    line: &'a str,
) -> Result<cookie::Cookie<'a>, Error> {
    if line.len() > 16384 {
        return Err(Error::Limit);
    }
    let raw = cookie::Cookie::parse(line).map_err(|_| Error::Blocked)?;
    if let Some(host) = raw.domain() {
        let origin = Url::parse(&format!("https://{host}/")).map_err(|_| Error::Blocked)?;
        if !crate::public_https(&origin)
            || crate::authorize(&origin, domains).is_err()
            || psl::suffix_str(host) == Some(host)
        {
            return Err(Error::Blocked);
        }
    }
    if (raw.name().starts_with("__Secure-") && raw.secure() != Some(true))
        || (raw.name().starts_with("__Host-")
            && (raw.secure() != Some(true) || raw.path() != Some("/") || raw.domain().is_some()))
    {
        return Err(Error::Blocked);
    }
    if url.scheme() != "https" {
        return Err(Error::Blocked);
    }
    Ok(raw)
}

/// 只授予当前可见站点窗口其分区内的 HTTPS 会话；注销或恢复会立即撤回授权。
pub struct SiteWindow {
    session: Session,
    domains: Vec<String>,
    epoch: CancellationToken,
    login: bool,
    snapshot: Mutex<CookieStore>,
}
impl SiteWindow {
    /// Headers apply to the initial authorized document only.
    pub fn request_headers(&self) -> Result<std::collections::HashMap<String, String>, Error> {
        if !self.active() {
            return Err(Error::Cancelled);
        }
        self.session
            .request_headers
            .iter()
            .filter(|(name, _)| *name != http::header::USER_AGENT)
            .map(|(name, value)| {
                Ok((
                    name.as_str().to_owned(),
                    value.to_str().map_err(|_| Error::Blocked)?.to_owned(),
                ))
            })
            .collect()
    }
    pub fn user_agent(&self) -> Option<String> {
        self.session
            .request_headers
            .get(http::header::USER_AGENT)?
            .to_str()
            .ok()
            .map(str::to_owned)
    }
    pub fn active(&self) -> bool {
        !self.epoch.is_cancelled()
    }
    pub fn allowed(&self, url: &Url) -> bool {
        let mut url = url.clone();
        url.set_fragment(None);
        self.active() && crate::public_https(&url) && crate::authorize(&url, &self.domains).is_ok()
    }
    pub fn seed(&self) -> Result<Vec<(String, String)>, Error> {
        let snapshot = self.snapshot.lock().map_err(|_| Error::Storage)?;
        if !self.active() {
            return Err(Error::Cancelled);
        }
        Ok(seed_entries(&snapshot, &self.domains))
    }
    pub fn finish_login(&self, url: &Url, cookies: &[String]) -> Result<(), Error> {
        self.finish(url, cookies, None)
    }

    pub fn finish_verification(
        &self,
        url: &Url,
        cookies: &[String],
        user_agent: &str,
    ) -> Result<(), Error> {
        if user_agent.is_empty()
            || user_agent.len() > 1024
            || !user_agent.bytes().all(|b| (32..127).contains(&b))
        {
            return Err(Error::Blocked);
        }
        let ua = http::HeaderValue::from_str(user_agent).map_err(|_| Error::Blocked)?;
        self.finish(url, cookies, Some(ua))
    }

    fn finish(
        &self,
        url: &Url,
        cookies: &[String],
        agent: Option<http::HeaderValue>,
    ) -> Result<(), Error> {
        if !self.login || !self.allowed(url) || cookies.len() > 1024 {
            return Err(Error::Blocked);
        }
        let mut snapshot = self.snapshot.lock().map_err(|_| Error::Storage)?;
        let mut state = self.session.lock()?;
        if !self.active() {
            return Err(Error::Cancelled);
        }
        let mut incoming = CookieStore::default();
        for line in cookies {
            let raw = parse_webview_cookie(url, &self.domains, line.as_str())?;
            incoming.insert_raw(&raw, url).map_err(|_| Error::Blocked)?;
        }
        let mut next = state.jar.clone();
        let mut seen = snapshot.clone();
        // 当前地址可见的旧条目才可删除；另一网络请求已改动的条目不能被旧窗口覆盖。
        for old in snapshot
            .matches(url)
            .into_iter()
            .chain(incoming.matches(url))
        {
            let domain = String::from(&old.domain);
            if !Url::parse(&format!("https://{domain}/")).is_ok_and(|u| self.allowed(&u)) {
                continue;
            }
            let path = old.path.as_ref();
            let name = old.name();
            if snapshot.get(&domain, path, name) != state.jar.get(&domain, path, name) {
                return Err(Error::Cancelled);
            }
            next.remove(&domain, path, name);
            seen.remove(&domain, path, name);
        }
        for updated in incoming.iter_unexpired() {
            if !updated.matches(url) {
                return Err(Error::Blocked);
            }
            next.insert(updated.clone(), url)
                .map_err(|_| Error::Blocked)?;
            seen.insert(updated.clone(), url)
                .map_err(|_| Error::Blocked)?;
        }
        state.commit(next)?;
        if let Some(agent) = agent {
            state.verified_agents.insert(url.origin(), agent);
        }
        *snapshot = seen;
        Ok(())
    }
}

static NEXT_SESSION_ID: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

#[derive(Clone)]
pub struct Session {
    pub(crate) id: u64,
    part: Arc<Mutex<Partition>>,
    pub(crate) purpose: Purpose,
    pub(crate) request_headers: HeaderMap,
    pub(crate) user_agent: Option<http::HeaderValue>,
}
impl Session {
    pub fn user_agent_string(&self) -> Option<String> {
        self.user_agent
            .as_ref()
            .and_then(|value| value.to_str().ok())
            .map(str::to_owned)
    }

    pub fn browser_seed(&self, domains: &[String]) -> Result<Vec<(String, String)>, Error> {
        if !self.purpose.credentials() {
            return Ok(Vec::new());
        }
        let state = self.lock()?;
        Ok(seed_entries(&state.jar, domains))
    }

    /// 把无界面浏览器获得的站点 Cookie 与 UA 同步回隔离分区，供原生请求与会话驱逐后的复用。
    pub fn sync_browser_verification(
        &self,
        url: &Url,
        domains: &[String],
        cookies: &[String],
        user_agent: &str,
    ) -> Result<(), Error> {
        crate::policy::authorize(url, domains)?;
        if !self.purpose.credentials() || !crate::public_https(url) || cookies.len() > 1024 {
            return Err(Error::Blocked);
        }
        let agent = if !user_agent.is_empty()
            && user_agent.len() <= 1024
            && user_agent.bytes().all(|b| (32..127).contains(&b))
        {
            http::HeaderValue::from_str(user_agent).ok()
        } else {
            None
        };
        let mut state = self.lock()?;
        let mut next = state.jar.clone();
        let mut changed = false;
        for line in cookies {
            let Ok(raw) = parse_webview_cookie(url, domains, line) else {
                continue;
            };
            let owned = cookie::Cookie::parse(raw.to_string()).map_err(|_| Error::Blocked)?;
            let same = state.jar.matches(url).into_iter().any(|existing| {
                existing.name() == owned.name() && existing.value() == owned.value()
            });
            if next.insert_raw(&owned, url).is_ok() && !same {
                changed = true;
            }
        }
        if changed {
            state.commit(next)?;
        }
        if let Some(ua) = agent {
            state.verified_agents.insert(url.origin(), ua);
        }
        Ok(())
    }

    pub fn site_window(&self, domains: Vec<String>, login: bool) -> Result<SiteWindow, Error> {
        if !self.purpose.credentials() {
            return Err(Error::Blocked);
        }
        let state = self.lock()?;
        Ok(SiteWindow {
            session: self.clone(),
            domains,
            epoch: state.generation.clone(),
            login,
            snapshot: Mutex::new(state.jar.clone()),
        })
    }
    pub(crate) fn verified_agent(&self, url: &Url) -> Result<Option<http::HeaderValue>, Error> {
        Ok(self.lock()?.verified_agents.get(&url.origin()).cloned())
    }
    pub fn with_request_headers(mut self, headers: HeaderMap) -> Self {
        if let Some(ua) = headers.get(http::header::USER_AGENT) {
            self.user_agent = Some(ua.clone());
        }
        self.request_headers = headers;
        self
    }
    pub fn with_user_agent(mut self, user_agent: http::HeaderValue) -> Self {
        self.user_agent = Some(user_agent);
        self
    }

    /// 用户粘贴的是 Cookie 请求头。只合并当前 HTTPS 主机的根路径条目。
    pub fn import_cookie_header(
        &self,
        url: &Url,
        domains: &[String],
        text: &str,
    ) -> Result<(), Error> {
        crate::authorize(url, domains)?;
        if !self.purpose.credentials()
            || !crate::public_https(url)
            || text.len() > 16384
            || text.chars().any(char::is_control)
        {
            return Err(Error::Blocked);
        }
        let mut state = self.lock()?;
        let mut next = state.jar.clone();
        let mut names = std::collections::HashSet::new();
        let text = text.trim();
        let text = text
            .get(..7)
            .filter(|p| p.eq_ignore_ascii_case("cookie:"))
            .map_or(text, |_| &text[7..]);
        for pair in text.split(';') {
            let (name, value) = pair.trim().split_once('=').ok_or(Error::Blocked)?;
            if http::HeaderName::from_bytes(name.as_bytes()).is_err()
                || !names.insert(name)
                || names.len() > 128
                || value
                    .bytes()
                    .any(|b| !(0x21..=0x7e).contains(&b) || matches!(b, b'"' | b',' | b'\\'))
            {
                return Err(Error::Blocked);
            }
            let cookie = cookie::Cookie::build((name.to_owned(), value.to_owned()))
                .secure(true)
                .path("/")
                .build();
            next.insert_raw(&cookie, url).map_err(|_| Error::Blocked)?;
        }
        state.commit(next)
    }

    pub fn purpose(&self) -> Purpose {
        self.purpose
    }
    /// 订阅检查只需比较账号上下文，凭据值始终留在分区内部。
    pub fn subscription_context(
        &self,
        names: &[String],
        version: &serde_json::Value,
        settings: &serde_json::Value,
        account: &serde_json::Value,
        proxy: &str,
    ) -> Result<String, Error> {
        use sha2::{Digest, Sha256};
        if !self.purpose.credentials() {
            return Err(Error::Blocked);
        }
        let state = self.lock()?;
        let mut auth = std::collections::BTreeMap::new();
        for cookie in state
            .jar
            .iter_unexpired()
            .filter(|c| names.iter().any(|name| name == c.name()))
        {
            let domain = match &cookie.domain {
                cookie_store::CookieDomain::HostOnly(d) | cookie_store::CookieDomain::Suffix(d) => {
                    d
                }
                _ => return Err(Error::Storage),
            };
            auth.insert(
                format!(
                    "{}\n{}\n{}",
                    domain.to_lowercase(),
                    cookie.path.as_ref(),
                    cookie.name()
                ),
                cookie.value(),
            );
        }
        let serialized = serde_json::to_vec(&(version, settings, account, auth, proxy))
            .map_err(|_| Error::Storage)?;
        Ok(format!("{:x}", Sha256::digest(serialized)))
    }
    fn lock(&self) -> Result<MutexGuard<'_, Partition>, Error> {
        let mut state = self.part.lock().map_err(|_| Error::Storage)?;
        if state.reload {
            state.jar = crate::jar::load(state.directory.as_ref().ok_or(Error::Storage)?)?;
            state.reload = false;
        }
        Ok(state)
    }
    pub(crate) fn token(&self) -> Result<CancellationToken, Error> {
        Ok(self.lock()?.generation.clone())
    }

    pub fn clear(&self) -> Result<(), Error> {
        let mut state = self.lock()?;
        state.verified_agents.clear();
        state.generation.cancel();
        state.generation = CancellationToken::new();
        state.commit(CookieStore::default())
    }
    pub fn invalidate(&self) -> Result<(), Error> {
        let mut state = self.part.lock().map_err(|_| Error::Storage)?;
        state.verified_agents.clear();
        state.generation.cancel();
        state.generation = CancellationToken::new();
        state.reload = state.directory.is_some();
        Ok(())
    }
    pub fn restored(&self, checkpoint: Option<String>) -> Result<(), Error> {
        let mut state = self.lock()?;
        if state.checkpoint != checkpoint {
            state.verified_agents.clear();
            state.generation.cancel();
            state.generation = CancellationToken::new();
            state.reload = true;
            state.checkpoint = checkpoint;
        }
        Ok(())
    }

    pub fn cookies(
        &self,
        url: &Url,
        domains: &[String],
    ) -> Result<std::collections::BTreeMap<String, String>, Error> {
        crate::policy::authorize(url, domains)?;
        let state = self.lock()?;
        if !self.purpose.credentials() {
            return Err(Error::Blocked);
        }
        Ok(state
            .jar
            .get_request_values(url)
            .map(|(k, v)| (k.to_owned(), v.to_owned()))
            .collect())
    }

    pub fn set_cookies(
        &self,
        url: &Url,
        domains: &[String],
        values: &std::collections::BTreeMap<String, String>,
    ) -> Result<(), Error> {
        crate::policy::authorize(url, domains)?;
        if !self.purpose.credentials() {
            return Err(Error::Blocked);
        }
        let host = url.host_str().ok_or(Error::Blocked)?;
        let mut state = self.lock()?;
        let mut next = state.jar.clone();
        for (name, value) in values {
            if name.is_empty()
                || !name
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(&b))
                || value
                    .bytes()
                    .any(|b| b <= 0x20 || b >= 0x7f || matches!(b, b'"' | b',' | b';' | b'\\'))
            {
                return Err(Error::Blocked);
            }
            if next
                .get_request_values(url)
                .any(|(k, v)| k == name && v == value)
            {
                continue;
            }
            if name.starts_with("__Host-")
                || name.starts_with("__Secure-")
                || psl::suffix_str(host) == Some(host)
            {
                return Err(Error::Blocked);
            }
            let raw = cookie::Cookie::build((name.clone(), value.clone()))
                .domain(host.to_owned())
                .path("/")
                .expires(
                    cookie::time::OffsetDateTime::now_utc() + cookie::time::Duration::days(365),
                )
                .build();
            next.insert_raw(&raw, url).map_err(|_| Error::Blocked)?;
        }
        state.commit(next)
    }

    pub fn clear_host(&self, url: &Url, domains: &[String]) -> Result<(), Error> {
        crate::policy::authorize(url, domains)?;
        if !self.purpose.credentials() {
            return Err(Error::Blocked);
        }
        let mut state = self.lock()?;
        state.verified_agents.remove(&url.origin());
        state.generation.cancel();
        state.generation = CancellationToken::new();
        let keep = state
            .jar
            .iter_unexpired()
            .filter(|c| !c.domain.matches(url))
            .cloned()
            .map(Ok::<_, Error>);
        let next = CookieStore::from_cookies(keep, false)?;
        state.commit(next)
    }

    pub(crate) fn header(&self, url: &Url, epoch: &CancellationToken) -> Result<String, Error> {
        let state = self.lock()?;
        if epoch.is_cancelled() {
            return Err(Error::Cancelled);
        }
        if !self.purpose.credentials() {
            return Ok(String::new());
        }
        let mut values = state.jar.matches(url);
        values.sort_by_key(|cookie| std::cmp::Reverse(cookie.path.as_ref().len()));
        Ok(values
            .iter()
            .map(|c| format!("{}={}", c.name(), c.value()))
            .collect::<Vec<_>>()
            .join("; "))
    }
    pub(crate) fn accept(
        &self,
        url: &Url,
        headers: &HeaderMap,
        epoch: &CancellationToken,
    ) -> Result<(), Error> {
        let mut state = self.lock()?;
        if epoch.is_cancelled() {
            return Err(Error::Cancelled);
        }
        if !self.purpose.credentials() || !headers.contains_key(SET_COOKIE) {
            return Ok(());
        }
        let mut next = state.jar.clone();
        let mut changed = false;
        for raw in headers.get_all(SET_COOKIE) {
            let Some(cookie) = raw
                .to_str()
                .ok()
                .and_then(|v| cookie::Cookie::parse(v).ok())
            else {
                continue;
            };
            if cookie
                .domain()
                .is_some_and(|d| psl::suffix_str(d) == Some(d))
            {
                continue;
            }
            let secure = url.scheme() == "https" && cookie.secure() == Some(true);
            if (cookie.secure() == Some(true) && !secure)
                || (cookie.name().starts_with("__Secure-") && !secure)
                || (cookie.name().starts_with("__Host-")
                    && (!secure || cookie.path() != Some("/") || cookie.domain().is_some()))
            {
                continue;
            }
            if next.insert_raw(&cookie, url).is_ok() {
                changed = true;
            }
        }
        if changed {
            state.commit(next)?;
        }
        Ok(())
    }
}

pub struct Sessions {
    root: PathBuf,
    entries: Mutex<HashMap<(String, Purpose), Session>>,
}
impl Sessions {
    pub fn new(root: &Path) -> Self {
        Self {
            root: root.to_owned(),
            entries: Mutex::default(),
        }
    }
    pub fn partition(&self, owner: &str, purpose: Purpose) -> Result<Session, Error> {
        if owner.is_empty()
            || owner.len() > 100
            || !owner
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
        {
            return Err(Error::Blocked);
        }
        let mut entries = self.entries.lock().map_err(|_| Error::Storage)?;
        let key = (owner.to_owned(), purpose);
        if let Some(session) = entries.get(&key) {
            return Ok(session.clone());
        }
        let encoded: String = owner.bytes().map(|b| format!("{b:02x}")).collect();
        let directory = purpose
            .credentials()
            .then(|| self.root.join("cookie_jars").join(encoded));
        let jar = match &directory {
            Some(dir) => crate::jar::load(dir)?,
            None => CookieStore::default(),
        };
        let session = Session {
            id: NEXT_SESSION_ID.fetch_add(1, std::sync::atomic::Ordering::Relaxed),
            request_headers: HeaderMap::new(),
            user_agent: None,
            part: Arc::new(Mutex::new(Partition {
                verified_agents: HashMap::new(),
                checkpoint: None,
                jar,
                generation: CancellationToken::new(),
                directory,
                reload: false,
            })),
            purpose,
        };
        entries.insert(key, session.clone());
        Ok(session)
    }
}
