use crate::{BrowserTransport, Capabilities, Error, Invocation, SourceState};
use base64::prelude::{Engine, BASE64_STANDARD};
use http::{HeaderMap, HeaderName, HeaderValue, Method};
use park_net::{Purpose, Request, Session, Sessions, Transport};
use serde_json::{json, Value};
use std::{
    cell::RefCell,
    collections::BTreeMap,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};
use url::Url;

fn read_adult_confirmed(root: &Path) -> bool {
    std::fs::read(root.join("settings.json"))
        .ok()
        .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
        .and_then(|v| v["adultConfirmed"].as_bool())
        .unwrap_or(false)
}

pub(crate) fn site_headers(settings: &Value) -> Result<HeaderMap, Error> {
    let mut headers = HeaderMap::new();
    let raw = settings["siteRequestHeaders"].as_str().unwrap_or("").trim();
    if !raw.is_empty() {
        if raw.len() > 16384 {
            return Err(Error::Config);
        }
        let values: BTreeMap<String, String> =
            serde_json::from_str(raw).map_err(|_| Error::Config)?;
        if values.len() > 32 {
            return Err(Error::Config);
        }
        for (name, value) in values {
            let key = HeaderName::from_bytes(name.as_bytes()).map_err(|_| Error::Config)?;
            if matches!(
                key.as_str(),
                "cookie"
                    | "set-cookie"
                    | "host"
                    | "connection"
                    | "content-length"
                    | "transfer-encoding"
                    | "upgrade"
                    | "te"
                    | "trailer"
                    | "user-agent"
                    | "accept-encoding"
            ) || key.as_str().starts_with("proxy-")
                || key.as_str().starts_with("sec-")
                || headers.contains_key(&key)
                || value.bytes().any(|b| !(32..127).contains(&b))
            {
                return Err(Error::Config);
            }
            headers.insert(
                key,
                HeaderValue::from_str(&value).map_err(|_| Error::Config)?,
            );
        }
    }
    let ua = settings["siteUserAgent"].as_str().unwrap_or("");
    if ua.len() > 1024 || ua.bytes().any(|b| !(32..127).contains(&b)) {
        return Err(Error::Config);
    }
    if !ua.trim().is_empty() {
        headers.insert(
            http::header::USER_AGENT,
            HeaderValue::from_str(ua.trim()).map_err(|_| Error::Config)?,
        );
    }
    Ok(headers)
}

impl From<park_net::Error> for Error {
    fn from(value: park_net::Error) -> Self {
        match value {
            park_net::Error::Blocked
            | park_net::Error::FirewallBlocked
            | park_net::Error::ConfirmationRequired => Self::Blocked,
            park_net::Error::Cancelled => Self::Cancelled,
            park_net::Error::Timeout => Self::Timeout,
            park_net::Error::Storage => Self::Storage,
            park_net::Error::Connection => Self::Connection,
            park_net::Error::Dns => Self::Dns,
            park_net::Error::Limit => Self::Limit,
            park_net::Error::Tls | park_net::Error::Network => Self::Network,
        }
    }
}

/// 由安装登记中的源身份及授权创建，每个 QuickJS 工作线程持有自己的宿主。
pub struct NativeHost {
    root: PathBuf,
    owner: String,
    domains: Vec<String>,
    chat_domains: Value,
    confirmation: Value,
    state: RefCell<SourceState>,
    session: Session,
    transport: Arc<Transport>,
    browser: Option<Arc<dyn BrowserTransport>>,
    io: tokio::runtime::Runtime,
}
impl NativeHost {
    pub fn open(
        root: &Path,
        owner: &str,
        domains: Vec<String>,
        sessions: &Sessions,
        transport: Arc<Transport>,
    ) -> Result<Self, Error> {
        Self::registered(root, owner, domains, Value::Null, sessions, transport, None)
    }
    pub(crate) fn registered(
        root: &Path,
        owner: &str,
        domains: Vec<String>,
        chat_domains: Value,
        sessions: &Sessions,
        transport: Arc<Transport>,
        generation: Option<&str>,
    ) -> Result<Self, Error> {
        Self::registered_with_browser(
            root,
            owner,
            domains,
            chat_domains,
            sessions,
            transport,
            generation,
            None,
        )
    }
    pub(crate) fn registered_with_browser(
        root: &Path,
        owner: &str,
        domains: Vec<String>,
        chat_domains: Value,
        sessions: &Sessions,
        transport: Arc<Transport>,
        generation: Option<&str>,
        browser: Option<Arc<dyn BrowserTransport>>,
    ) -> Result<Self, Error> {
        let state = SourceState::open(root, owner)?;
        let session = sessions
            .partition(owner, Purpose::Source)?
            .with_request_headers(site_headers(&state.snapshot()["settings"])?);
        let checkpoint = park_storage::recovery::checkpoint(root).map_err(|_| Error::Storage)?;
        let stamp = match generation {
            Some(id) => Some(json!([checkpoint, id]).to_string()),
            None => checkpoint,
        };
        session.restored(stamp)?;
        let io = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| Error::Network)?;
        Ok(Self {
            root: root.to_owned(),
            owner: owner.to_owned(),
            domains,
            chat_domains,
            confirmation: Value::Null,
            state: RefCell::new(state),
            session,
            transport,
            browser,
            io,
        })
    }
    pub(crate) fn with_confirmation(mut self, confirmation: Value) -> Self {
        self.confirmation = confirmation;
        self
    }
    pub fn snapshot(&self) -> Value {
        let mut snapshot = self.state.borrow().snapshot().clone();
        if let Some(settings) = snapshot["settings"].as_object_mut() {
            settings.remove("siteRequestHeaders");
            settings.remove("siteUserAgent");
            settings.remove("siteCookieImport");
        }
        snapshot
    }

    fn request(&self, args: Value, call: &Invocation) -> Result<Value, Error> {
        if args["mode"].as_str() == Some("browser") {
            return self.browser_request(args, call);
        }
        let mut headers = HeaderMap::new();
        if let Some(map) = args["headers"].as_object() {
            for (name, value) in map {
                headers.insert(
                    HeaderName::from_bytes(name.as_bytes()).map_err(|_| Error::Config)?,
                    HeaderValue::from_str(value.as_str().ok_or(Error::Config)?)
                        .map_err(|_| Error::Config)?,
                );
            }
        }
        let body = if let Some(encoded) = args["bodyBase64"].as_str() {
            if !args["body"].is_null() || encoded.len() > 2_796_204 {
                return Err(Error::Config);
            }
            let bytes = BASE64_STANDARD.decode(encoded).map_err(|_| Error::Config)?;
            if bytes.len() > 2_097_152 {
                return Err(Error::Config);
            }
            Some(bytes.into())
        } else {
            args["body"].as_str().map(|s| s.as_bytes().to_vec().into())
        };
        let req = Request {
            url: Url::parse(args["url"].as_str().ok_or(Error::Config)?)
                .map_err(|_| Error::Config)?,
            method: Method::from_bytes(
                args["method"]
                    .as_str()
                    .unwrap_or("GET")
                    .to_ascii_uppercase()
                    .as_bytes(),
            )
            .map_err(|_| Error::Config)?,
            connect_address: args["connectAddress"]
                .as_str()
                .map(str::parse)
                .transpose()
                .map_err(|_| Error::Config)?,
            follow_redirects: args["followRedirects"].as_bool() != Some(false),
            headers,
            body,
        };
        if matches!(req.method, Method::GET | Method::HEAD) && req.body.is_some() {
            return Err(Error::Config);
        }
        if req.method == Method::POST
            && args["readOnly"] == true
            && req.body.as_ref().is_some_and(|body| body.len() > 2_097_152)
        {
            return Err(Error::Config);
        }
        let timeout =
            Duration::from_millis(args["timeout"].as_u64().unwrap_or(30_000)).min(call.remaining());
        let read_only_text =
            args["readOnly"] == true && args["body"].is_string() && args["bodyBase64"].is_null();
        let response = self
            .io
            .block_on(self.transport.execute_plugin_query(
                &self.session,
                &self.domains,
                req,
                16 * 1024 * 1024,
                timeout,
                &call.cancelled,
                call.read_scope.as_deref(),
                read_only_text,
            ))
            .inspect_err(|error| {
                // TLS errors become NETWORK at the plugin boundary. Do not allow
                // a page retry to turn a certificate failure into another request.
                if matches!(error, park_net::Error::Tls) {
                    if let Some(scope) = &call.read_scope {
                        let _ = scope.side_effect();
                    }
                }
            })?;
        let body = if args["responseType"].as_str() == Some("base64") {
            BASE64_STANDARD.encode(response.body)
        } else {
            let charset = response
                .headers
                .get(http::header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .and_then(|v| {
                    v.split(';')
                        .skip(1)
                        .filter_map(|p| p.trim().split_once('='))
                        .find(|(k, _)| k.trim().eq_ignore_ascii_case("charset"))
                })
                .and_then(|(_, v)| {
                    encoding_rs::Encoding::for_label(v.trim().trim_matches('"').as_bytes())
                })
                .unwrap_or(encoding_rs::UTF_8);
            charset.decode(&response.body).0.into_owned()
        };
        let headers: BTreeMap<_, _> = response
            .headers
            .iter()
            .filter_map(|(k, v)| v.to_str().ok().map(|s| (k.as_str(), s)))
            .collect();
        Ok(
            json!({"status":response.status.as_u16(),"url":response.url.as_str(),"body":body,"headers":headers}),
        )
    }

    fn browser_request(&self, args: Value, call: &Invocation) -> Result<Value, Error> {
        if args["followRedirects"] == false {
            return Err(Error::Config);
        }
        let browser = self.browser.as_ref().ok_or(Error::Unsupported)?;
        let url =
            Url::parse(args["url"].as_str().ok_or(Error::Config)?).map_err(|_| Error::Config)?;
        let origin =
            Url::parse(args["origin"].as_str().ok_or(Error::Config)?).map_err(|_| Error::Config)?;
        if !park_net::public_https(&url)
            || !park_net::public_https(&origin)
            || origin.path() != "/"
            || origin.query().is_some()
            || origin.origin() != url.origin()
        {
            return Err(Error::Blocked);
        }
        park_net::authorize(&url, &self.domains).map_err(|_| Error::Blocked)?;
        let method = Method::from_bytes(
            args["method"]
                .as_str()
                .unwrap_or("GET")
                .to_ascii_uppercase()
                .as_bytes(),
        )
        .map_err(|_| Error::Config)?;
        let body = args["body"].as_str();
        if matches!(method, Method::GET | Method::HEAD) && !args["body"].is_null() {
            return Err(Error::Config);
        }
        if args["connectAddress"].is_string()
            || args["bodyBase64"].is_string()
            || (!matches!(method, Method::GET | Method::HEAD)
                && !(method == Method::POST && args["readOnly"] == true && body.is_some()))
        {
            return Err(Error::Blocked);
        }
        if body.is_some_and(|v| v.len() > 2 * 1024 * 1024) {
            return Err(Error::Config);
        }
        if let Some(scope) = &call.read_scope {
            if method == Method::POST && args["readOnly"] == true {
                scope.browser_query(&url, body.ok_or(Error::Config)?, &self.session)?;
            } else {
                scope.browser_read(&url, &method, body.is_some(), &self.session)?;
            }
        }
        let mut headers = serde_json::Map::new();
        if let Some(map) = args["headers"].as_object() {
            for (name, value) in map {
                let key = name.to_ascii_lowercase();
                if matches!(
                    key.as_str(),
                    "cookie" | "authorization" | "proxy-authorization"
                ) {
                    continue;
                }
                HeaderName::from_bytes(name.as_bytes()).map_err(|_| Error::Config)?;
                let value = value.as_str().ok_or(Error::Config)?;
                HeaderValue::from_str(value).map_err(|_| Error::Config)?;
                headers.insert(key, Value::String(value.to_owned()));
            }
        }
        let configured = site_headers(&self.state.borrow().snapshot()["settings"])?;
        let mut has_site_headers = false;
        for (name, value) in &configured {
            if name == http::header::USER_AGENT {
                continue;
            }
            let name = name.as_str();
            if matches!(
                name,
                "accept-charset"
                    | "access-control-request-headers"
                    | "access-control-request-method"
                    | "date"
                    | "dnt"
                    | "expect"
                    | "keep-alive"
                    | "origin"
                    | "referer"
                    | "via"
            ) {
                return Err(Error::Config);
            }
            headers.insert(
                name.to_owned(),
                Value::String(value.to_str().map_err(|_| Error::Config)?.to_owned()),
            );
            has_site_headers = true;
        }
        let timeout =
            Duration::from_millis(args["timeout"].as_u64().unwrap_or(30_000)).min(call.remaining());
        let cookies: Vec<Value> = self
            .session
            .browser_seed(&self.domains)?
            .into_iter()
            .map(|(address, header)| json!({"url": address, "header": header}))
            .collect();
        let mut payload = json!({
            "url": url.as_str(),
            "origin": origin.as_str(),
            "domains": &self.domains,
            "method": method.as_str(),
            "headers": headers,
            "body": body,
            "cookies": cookies,
            "timeoutMs": timeout.as_millis().min(u128::from(u32::MAX)),
            "responseType": args["responseType"],
        });
        let replay = call
            .read_scope
            .as_ref()
            .is_some_and(|scope| scope.is_replay());
        if has_site_headers || replay {
            payload["redirect"] = json!("error");
            payload["allowChallenge"] = json!(false);
            payload["allowDocument"] = json!(false);
            payload["allowConfirmation"] = json!(false);
        }
        if has_site_headers {
            payload["hasSiteHeaders"] = json!(true);
        }
        if let Some(ua) = self.session.user_agent_string() {
            payload["userAgent"] = Value::String(ua);
        }
        if !self.confirmation.is_null() && read_adult_confirmed(&self.root) {
            payload["confirmation"] = self.confirmation.clone();
        }
        call.check()?;
        let replayable = (matches!(method, Method::GET | Method::HEAD) && body.is_none())
            || (method == Method::POST && args["readOnly"] == true && body.is_some());
        let single_refresh = replay
            && call
                .read_scope
                .as_ref()
                .is_some_and(|scope| scope.is_single_get());
        let max_attempts = if replayable && !single_refresh && !(replay && method == Method::POST) {
            3
        } else {
            1
        };
        let mut response = None;
        let mut reset_context = false;
        let mut cleared_stale_cookies = false;
        for attempt in 0..max_attempts {
            call.check()?;
            if attempt > 0 {
                let delay = Duration::from_millis(500 * attempt);
                if call.remaining() <= delay {
                    return Err(Error::Timeout);
                }
                for _ in 0..delay.as_millis() / 50 {
                    std::thread::sleep(Duration::from_millis(50));
                    call.check()?;
                }
                payload["resetContext"] = json!(reset_context);
                payload["timeoutMs"] = json!(timeout.min(call.remaining()).as_millis());
            }
            // Only the first ordinary read may recover once after crossing the app lifecycle.
            payload["foregroundRecovery"] =
                json!(attempt == 0 && replayable && !replay && !has_site_headers);
            match browser.request(&self.owner, payload.clone(), call) {
                Ok(value)
                    if attempt + 1 < max_attempts
                        && value["confirmationRequired"] != true
                        && value["firewallBlocked"] != true
                        && value["headers"]["cf-mitigated"] != "challenge"
                        && value["recoveryAttempted"] != true
                        && matches!(
                            value["status"].as_u64(),
                            Some(408 | 500 | 502 | 503 | 504)
                        ) =>
                {
                    reset_context = false;
                }
                // 声明了无感确认的站点在携带旧会话 Cookie 遇到非防火墙 403 时，重建干净上下文重试一次，避免失效会话锁死。
                Ok(value)
                    if attempt + 1 < max_attempts
                        && !cleared_stale_cookies
                        && !replay
                        && !has_site_headers
                        && method == Method::GET
                        && body.is_none()
                        && !cookies.is_empty()
                        && self.confirmation.is_object()
                        && value["confirmationRequired"] != true
                        && value["firewallBlocked"] != true
                        && value["headers"]["cf-mitigated"] != "challenge"
                        && value["recoveryAttempted"] != true
                        && value["status"].as_u64() == Some(403) =>
                {
                    cleared_stale_cookies = true;
                    reset_context = true;
                    payload["cookies"] = json!([]);
                }
                Ok(value) => {
                    response = Some(value);
                    break;
                }
                Err(Error::Network | Error::Connection) if attempt + 1 < max_attempts => {
                    reset_context = true;
                }
                Err(error) => return Err(error),
            }
        }
        let response = response.ok_or(Error::Network)?;
        call.check()?;
        let status = response["status"].as_u64().ok_or(Error::Network)?;
        let final_url = Url::parse(response["url"].as_str().ok_or(Error::Network)?)
            .map_err(|_| Error::Network)?;
        if status > 599
            || (payload["redirect"] == "error" && final_url != url)
            || !park_net::public_https(&final_url)
            || final_url.scheme() != url.scheme()
            || park_net::authorize(&final_url, &self.domains).is_err()
        {
            return Err(Error::Blocked);
        }
        if let Some(scope) = call
            .read_scope
            .as_ref()
            .filter(|scope| !scope.is_single_get() || final_url != url)
        {
            if method != Method::POST || final_url != url {
                scope.browser_read(&final_url, &method, body.is_some(), &self.session)?;
            }
        }
        let returned_cookies: Vec<String> = response["cookies"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .map(str::to_owned)
            .collect();
        let returned_ua = response["userAgent"].as_str().unwrap_or("");
        if !returned_cookies.is_empty() || !returned_ua.is_empty() {
            self.session.sync_browser_verification(
                &final_url,
                &self.domains,
                &returned_cookies,
                returned_ua,
            )?;
        }
        let encoded = response["bodyBase64"].as_str().ok_or(Error::Network)?;
        if encoded.len() > 22_369_624 {
            return Err(Error::Limit);
        }
        let bytes = BASE64_STANDARD
            .decode(encoded)
            .map_err(|_| Error::Network)?;
        if bytes.len() > 16 * 1024 * 1024 {
            return Err(Error::Limit);
        }
        let body = if args["responseType"].as_str() == Some("base64") {
            encoded.to_owned()
        } else {
            let charset = response["headers"]
                .as_object()
                .and_then(|headers| headers.get("content-type"))
                .and_then(Value::as_str)
                .and_then(|value| {
                    value
                        .split(';')
                        .skip(1)
                        .filter_map(|part| part.trim().split_once('='))
                        .find(|(key, _)| key.trim().eq_ignore_ascii_case("charset"))
                })
                .and_then(|(_, value)| {
                    encoding_rs::Encoding::for_label(value.trim().trim_matches('"').as_bytes())
                })
                .unwrap_or(encoding_rs::UTF_8);
            charset.decode(&bytes).0.into_owned()
        };
        let headers = response["headers"].clone();
        Ok(
            json!({"status": status, "url": final_url.as_str(), "body": body, "headers": headers,
            "confirmationRequired": response["confirmationRequired"] == true,
            "firewallBlocked": status == 403 && response["firewallBlocked"] == true}),
        )
    }
}

impl Capabilities for NativeHost {
    fn call(
        &self,
        source: &str,
        operation: &str,
        args: Value,
        call: &Invocation,
    ) -> Result<Value, Error> {
        call.check()?;
        if source != self.owner {
            return Err(Error::Blocked);
        }
        if operation == "chatRequest" || (operation == "cookies" && args["op"] != "get") {
            if let Some(scope) = &call.read_scope {
                scope.side_effect()?;
            }
        }
        match operation {
            "request" => self.request(args, call),
            "chatRequest" => Ok(self.io.block_on(self.transport.chat_bootstrap(
                &self.session,
                &self.chat_domains,
                &args,
                &call.cancelled,
            ))?),
            "crypto" => crate::crypto::run(
                args["op"].as_str().ok_or(Error::Config)?,
                &args["args"],
                call,
            ),
            "persist" => {
                self.state
                    .borrow_mut()
                    .persist(args.get("data").cloned().ok_or(Error::Config)?, call)?;
                Ok(Value::Null)
            }
            "cookies" => {
                let input = &args["args"];
                let url = Url::parse(input["url"].as_str().ok_or(Error::Config)?)
                    .map_err(|_| Error::Config)?;
                match args["op"].as_str() {
                    Some("get") => Ok(json!(self.session.cookies(&url, &self.domains)?)),
                    Some("set") => {
                        let values = serde_json::from_value(input["cookies"].clone())
                            .map_err(|_| Error::Config)?;
                        self.session.set_cookies(&url, &self.domains, &values)?;
                        Ok(json!(true))
                    }
                    Some("clear") => {
                        self.session.clear_host(&url, &self.domains)?;
                        Ok(json!(true))
                    }
                    _ => Err(Error::Unsupported),
                }
            }
            _ => Err(Error::Unsupported),
        }
    }
}

#[cfg(test)]
mod browser_tests {
    use super::*;
    use std::sync::Mutex;

    struct Browser(Mutex<Vec<Value>>);
    impl BrowserTransport for Browser {
        fn request(
            &self,
            _source: &str,
            request: Value,
            _call: &Invocation,
        ) -> Result<Value, Error> {
            let mut requests = self.0.lock().unwrap();
            requests.push(request);
            if requests.len() == 1 {
                return Err(Error::Network);
            }
            Ok(
                json!({"status":200,"url":"https://example.com/item","headers":{"content-type":"text/html"},"bodyBase64":"T0s="}),
            )
        }
    }

    #[test]
    fn browser_retries_reads_with_new_context_and_scoped_headers() {
        let root = tempfile::tempdir().unwrap();
        std::fs::write(
            root.path().join("source_state_demo.json"),
            json!({"settings":{"siteRequestHeaders":"{\"x-demo\":\"value\"}"},"data":{}})
                .to_string(),
        )
        .unwrap();
        let sessions = Sessions::new(root.path());
        let transport = Arc::new(Transport::new(None, Transport::public_roots()).unwrap());
        let browser = Arc::new(Browser(Mutex::new(Vec::new())));
        let host = NativeHost::registered_with_browser(
            root.path(),
            "demo",
            vec!["example.com".into()],
            Value::Null,
            &sessions,
            transport,
            None,
            Some(browser.clone()),
        )
        .unwrap();
        let result = host.browser_request(json!({"url":"https://example.com/item","origin":"https://example.com/","method":"GET"}),
            &Invocation::new(Duration::from_secs(5))).unwrap();
        assert_eq!(result["body"], "OK");
        let calls = browser.0.lock().unwrap();
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[0]["headers"]["x-demo"], "value");
        assert_eq!(calls[0]["redirect"], "error");
        assert_eq!(calls[0]["hasSiteHeaders"], true);
        assert_eq!(calls[1]["resetContext"], true);
        assert_eq!(calls[1]["allowChallenge"], false);
    }

    #[test]
    fn browser_retry_budget_and_terminal_errors() {
        struct Sequence(Mutex<Vec<Value>>);
        impl BrowserTransport for Sequence {
            fn request(&self, _: &str, input: Value, call: &Invocation) -> Result<Value, Error> {
                let mut calls = self.0.lock().unwrap();
                calls.push(input.clone());
                let status = match input["body"].as_str().unwrap() {
                    "recover" => match calls.len() {
                        1 => 502,
                        2 => return Err(Error::Connection),
                        _ => 200,
                    },
                    "cancel" => {
                        call.cancel();
                        502
                    }
                    "timeout" => return Err(Error::ReceiveTimeout),
                    "fail" => 500,
                    _ => 503,
                };
                Ok(
                    json!({"status": status, "url":input["url"], "bodyBase64":"T0s=",
                    "recoveryAttempted":input["body"]=="recovered",
                    "confirmationRequired":input["body"]=="confirm"}),
                )
            }
        }
        let root = tempfile::tempdir().unwrap();
        let sessions = Sessions::new(root.path());
        let transport = Arc::new(Transport::new(None, Transport::public_roots()).unwrap());
        let browser = Arc::new(Sequence(Mutex::new(Vec::new())));
        let host = NativeHost::registered_with_browser(
            root.path(),
            "demo",
            vec!["example.com".into()],
            Value::Null,
            &sessions,
            transport,
            None,
            Some(browser.clone()),
        )
        .unwrap();
        let request = |body: &str| {
            browser.0.lock().unwrap().clear();
            host.browser_request(
                json!({"url":"https://example.com/item","origin":"https://example.com/",
                "method":"POST","readOnly":true,"body":body}),
                &Invocation::new(Duration::from_secs(6)),
            )
        };
        assert_eq!(request("recover").unwrap()["status"], 200);
        {
            let calls = browser.0.lock().unwrap();
            assert_eq!(calls.len(), 3);
            assert_eq!(calls[1]["resetContext"], false);
            assert_eq!(calls[2]["resetContext"], true);
            assert!(calls[2]["timeoutMs"].as_u64() < calls[1]["timeoutMs"].as_u64());
        }
        assert_eq!(request("fail").unwrap()["status"], 500);
        assert_eq!(browser.0.lock().unwrap().len(), 3);
        for body in ["confirm", "recovered"] {
            assert_eq!(request(body).unwrap()["status"], 503);
            assert_eq!(browser.0.lock().unwrap().len(), 1);
        }
        assert!(matches!(request("timeout"), Err(Error::ReceiveTimeout)));
        assert_eq!(browser.0.lock().unwrap().len(), 1);
        assert!(matches!(request("cancel"), Err(Error::Cancelled)));
        assert_eq!(browser.0.lock().unwrap().len(), 1);
    }

    #[test]
    fn browser_manual_replay_disables_document_navigation_and_redirects() {
        let root = tempfile::tempdir().unwrap();
        let sessions = Sessions::new(root.path());
        let transport = Arc::new(Transport::new(None, Transport::public_roots()).unwrap());
        let browser = Arc::new(Browser(Mutex::new(Vec::new())));
        let host = NativeHost::registered_with_browser(
            root.path(),
            "demo",
            vec!["example.com".into()],
            Value::Null,
            &sessions,
            transport,
            None,
            Some(browser.clone()),
        )
        .unwrap();
        let page = Url::parse("https://example.com/item").unwrap();
        let session = sessions.partition("demo", Purpose::Source).unwrap();
        let observed = park_net::ReadScope::observe();
        observed
            .browser_read(&page, &Method::GET, false, &session)
            .unwrap();
        let replay = Arc::new(observed.replay(&page).unwrap());
        let invocation = Invocation::new(Duration::from_secs(5)).with_read_scope(replay);
        host.browser_request(
            json!({"url":page.as_str(),"origin":"https://example.com/","method":"GET"}),
            &invocation,
        )
        .unwrap();
        let calls = browser.0.lock().unwrap();
        assert!(calls.iter().all(|call| call["redirect"] == "error"
            && call["allowDocument"] == false
            && call["allowChallenge"] == false));
    }

    #[test]
    fn browser_recovers_once_from_stale_cookie_403_with_fresh_context() {
        struct StaleBrowser {
            firewall: bool,
            calls: Mutex<Vec<Value>>,
        }
        impl BrowserTransport for StaleBrowser {
            fn request(&self, _: &str, input: Value, _: &Invocation) -> Result<Value, Error> {
                let mut calls = self.calls.lock().unwrap();
                calls.push(input.clone());
                let empty_cookies = input["cookies"].as_array().is_some_and(Vec::is_empty);
                if !empty_cookies {
                    return Ok(json!({
                        "status": 403,
                        "url": input["url"],
                        "headers": {},
                        "bodyBase64": "",
                        "firewallBlocked": self.firewall,
                    }));
                }
                Ok(json!({
                    "status": 200,
                    "url": input["url"],
                    "headers": {"content-type": "text/html"},
                    "bodyBase64": "T0s=",
                    "recoveryAttempted": true,
                }))
            }
        }
        // 写入演示 Cookie 前独立初始化测试密钥，避免依赖其他测试的执行顺序。
        park_storage::privacy::install(vec![7; 32]).unwrap();
        let root = tempfile::tempdir().unwrap();
        std::fs::write(
            root.path().join("settings.json"),
            json!({"adultConfirmed": true}).to_string(),
        )
        .unwrap();
        let sessions = Sessions::new(root.path());
        let session = sessions.partition("demo", Purpose::Source).unwrap();
        let page = Url::parse("https://example.com/").unwrap();
        session
            .sync_browser_verification(
                &page,
                &["example.com".into()],
                &["stale=1; Path=/; Secure".into()],
                "UA",
            )
            .unwrap();
        let transport = Arc::new(Transport::new(None, Transport::public_roots()).unwrap());
        let conf = json!({"selector": "#gate", "auto": {"clickSelector": "#yes"}});

        // Non-firewall 403 with seeded cookies retries once with resetContext=true and empty cookies
        let browser = Arc::new(StaleBrowser {
            firewall: false,
            calls: Mutex::new(Vec::new()),
        });
        let mut host = NativeHost::registered_with_browser(
            root.path(),
            "demo",
            vec!["example.com".into()],
            Value::Null,
            &sessions,
            transport.clone(),
            None,
            Some(browser.clone()),
        )
        .unwrap();
        host.confirmation = conf.clone();
        let res = host.browser_request(json!({"url":"https://example.com/","origin":"https://example.com/","method":"GET"}),
            &Invocation::new(Duration::from_secs(6))).unwrap();
        assert_eq!(res["status"], 200);
        let calls = browser.calls.lock().unwrap();
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[0]["cookies"].as_array().unwrap().len(), 1);
        assert_eq!(calls[1]["resetContext"], true);
        assert_eq!(calls[1]["cookies"].as_array().unwrap().len(), 0);

        // FirewallBlocked 403 NEVER retries
        let fw_browser = Arc::new(StaleBrowser {
            firewall: true,
            calls: Mutex::new(Vec::new()),
        });
        let mut fw_host = NativeHost::registered_with_browser(
            root.path(),
            "demo",
            vec!["example.com".into()],
            Value::Null,
            &sessions,
            transport,
            None,
            Some(fw_browser.clone()),
        )
        .unwrap();
        fw_host.confirmation = conf;
        let fw_res = fw_host.browser_request(json!({"url":"https://example.com/","origin":"https://example.com/","method":"GET"}),
            &Invocation::new(Duration::from_secs(6))).unwrap();
        assert_eq!(fw_res["status"], 403);
        assert_eq!(fw_browser.calls.lock().unwrap().len(), 1);
    }
}
