mod game;
mod site;
pub use game::open_game;
pub use site::open_site;

use futures_channel::oneshot;
use futures_util::future::{AbortHandle, Abortable};
use gtk::{gio, glib};
use park_ffi::{RecoveryBrowser, SourceBrowser};
use serde_json::{json, Value};
use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::rc::Rc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};
use url::Url;
use webkit6::prelude::*;
use webkit6::{CookieManager, NetworkSession, WebView};

type Result<T> = std::result::Result<T, &'static str>;
type Key = (String, String);

struct Job {
    media: Option<String>,
    abort: AbortHandle,
}

#[derive(Default)]
struct Jobs {
    running: HashMap<Key, Job>,
    // Cancellation can reach the bridge before the core's request thread starts.
    cancelled: HashMap<Key, Instant>,
    closed_media: HashMap<Key, Instant>,
}

struct Config {
    id: u64,
    data: PathBuf,
    cache: PathBuf,
    proxy: Option<Url>,
    private: bool,
    jobs: Mutex<Jobs>,
}

#[derive(Clone)]
pub struct Host(Arc<Config>);

#[derive(Default)]
struct Profiles {
    sessions: HashMap<(u64, String), NetworkSession>,
    clearing: HashSet<(u64, String)>,
    windows: Vec<(u64, String, glib::WeakRef<gtk::Window>)>,
}

thread_local! {
    static PROFILES: RefCell<Profiles> = RefCell::default();
}

impl Host {
    pub fn new(data: PathBuf, cache: PathBuf, proxy: &str, private: bool) -> Result<Self> {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let proxy = match proxy.trim() {
            "" => None,
            raw => {
                let raw = if raw.contains("://") {
                    raw.to_owned()
                } else {
                    format!("http://{raw}")
                };
                let url = Url::parse(&raw).map_err(|_| "CONFIG")?;
                if !matches!(url.scheme(), "http" | "https")
                    || url.host().is_none()
                    || url.port() == Some(0)
                    || url.path() != "/"
                    || url.query().is_some()
                    || url.fragment().is_some()
                {
                    return Err("CONFIG");
                }
                proxy_credentials(&url)?;
                Some(url)
            }
        };
        Ok(Self(Arc::new(Config {
            id: NEXT.fetch_add(1, Ordering::Relaxed),
            data,
            cache,
            proxy,
            private,
            jobs: Mutex::default(),
        })))
    }

    fn profile(&self, source: &str) -> Result<NetworkSession> {
        if !park_storage::recovery::valid_key(source) {
            return Err("CONFIG");
        }
        let key = (self.0.id, source.to_owned());
        PROFILES.with_borrow_mut(|profiles| {
            if profiles.clearing.contains(&key) {
                return Err("CANCELLED");
            }
            if let Some(session) = profiles.sessions.get(&key) {
                return Ok(session.clone());
            }
            let session = if self.0.private {
                NetworkSession::new_ephemeral()
            } else {
                let data = self.0.data.join("webkit").join(source);
                let cache = self.0.cache.join("webkit").join(source);
                let session = NetworkSession::new(
                    Some(data.to_str().ok_or("CONFIG")?),
                    Some(cache.to_str().ok_or("CONFIG")?),
                );
                let jar = data.join("cookies.sqlite");
                session
                    .cookie_manager()
                    .ok_or("CONFIG")?
                    .set_persistent_storage(
                        jar.to_str().ok_or("CONFIG")?,
                        webkit6::CookiePersistentStorage::Sqlite,
                    );
                session
            };
            session.set_persistent_credential_storage_enabled(false);
            session.set_tls_errors_policy(webkit6::TLSErrorsPolicy::Fail);
            if let Some(mut proxy) = self.0.proxy.clone() {
                // libsoup handles HTTP proxy challenges. GIO's TLS proxy transport
                // takes its credentials directly from its private proxy resolver.
                if proxy.scheme() == "http" {
                    proxy.set_username("").map_err(|_| "CONFIG")?;
                    proxy.set_password(None).map_err(|_| "CONFIG")?;
                }
                let settings = webkit6::NetworkProxySettings::new(Some(proxy.as_str()), &[]);
                session.set_proxy_settings(webkit6::NetworkProxyMode::Custom, Some(&settings));
            } else {
                session.set_proxy_settings(webkit6::NetworkProxyMode::NoProxy, None);
            }
            session.connect_download_started(|_, download| download.cancel());
            profiles.sessions.insert(key, session.clone());
            Ok(session)
        })
    }

    fn view(&self, session: &NetworkSession, user_agent: Option<&str>) -> WebView {
        let view = WebView::builder().network_session(session).build();
        if let Some(settings) = WebViewExt::settings(&view) {
            settings.set_user_agent(user_agent);
            settings.set_javascript_can_access_clipboard(false);
            settings.set_javascript_can_open_windows_automatically(false);
        }
        let proxy = self.0.proxy.clone();
        view.connect_authenticate(move |_, challenge| {
            if let Some(proxy) = &proxy {
                if challenge.is_for_proxy()
                    && !challenge.is_retry()
                    && challenge.host().as_deref() == proxy.host_str()
                    && proxy.port_or_known_default().map(u32::from) == Some(challenge.port())
                {
                    if let Ok(Some((user, password))) = proxy_credentials(proxy) {
                        let credential = webkit6::Credential::new(
                            &user,
                            &password,
                            webkit6::CredentialPersistence::None,
                        );
                        challenge.authenticate(Some(&credential));
                        return true;
                    }
                }
            }
            challenge.cancel();
            true
        });
        view.connect_permission_request(|_, request| {
            request.deny();
            true
        });
        view
    }

    pub async fn clear_site(&self, source: &str) -> Result<()> {
        let key = (self.0.id, source.to_owned());
        let session = self.profile(source)?;
        let windows = PROFILES.with_borrow_mut(|profiles| {
            profiles.clearing.insert(key.clone());
            profiles
                .windows
                .iter()
                .filter(|(host, name, _)| *host == key.0 && name == source)
                .filter_map(|(_, _, window)| window.upgrade())
                .collect::<Vec<_>>()
        });
        for window in windows {
            window.close();
        }
        for ((name, _), job) in &self.0.jobs.lock().map_err(|_| "CONFIG")?.running {
            if name == source {
                job.abort.abort();
            }
        }
        let manager = session.website_data_manager().ok_or("CONFIG")?;
        let (tx, rx) = oneshot::channel();
        manager.clear(
            webkit6::WebsiteDataTypes::ALL,
            glib::TimeSpan::from_seconds(0),
            gio::Cancellable::NONE,
            move |result| {
                let _ = tx.send(result);
            },
        );
        let result = rx
            .await
            .map_err(|_| "CANCELLED")
            .and_then(|result| result.map_err(|_| "STORAGE"));
        PROFILES.with_borrow_mut(|profiles| {
            profiles.clearing.remove(&key);
        });
        result
    }

    async fn read(&self, source: &str, input: Value) -> Result<Value> {
        let address = url_field(&input, "url")?;
        let origin = url_field(&input, "origin")?;
        let domains = |field: &str| -> Result<Vec<String>> {
            serde_json::from_value(input[field].clone()).map_err(|_| "CONFIG")
        };
        let document_domains = if input["documentDomains"].is_array() {
            domains("documentDomains")?
        } else {
            domains("domains")?
        };
        let same_origin = address.origin() == origin.origin();
        if origin.path() != "/"
            || origin.query().is_some()
            || park_net::authorize(&origin, &document_domains).is_err()
            || (!same_origin && input["credentials"] != "omit")
            || (input["mediaSession"].is_null()
                && park_net::authorize(&address, &domains("domains")?).is_err())
        {
            return Err("BLOCKED");
        }
        let session = self.profile(source)?;
        let jar = session.cookie_manager().ok_or("CONFIG")?;
        if let Some(cookies) = input["cookies"].as_array() {
            for row in cookies {
                let url = url_field(row, "url")?;
                park_net::authorize(&url, &document_domains).map_err(|_| "BLOCKED")?;
                add_cookie(&jar, &url, row["header"].as_str().ok_or("CONFIG")?).await?;
            }
        }
        let view = self.view(&session, input["userAgent"].as_str());
        let bootstrap = origin.to_string();
        policy(&view, move |uri| uri == bootstrap || uri == "about:blank");
        // An empty document supplies the origin for real fetch() without running site scripts.
        let (ready, loaded) = oneshot::channel();
        let ready = Rc::new(RefCell::new(Some(ready)));
        let loaded_signal = view.connect_load_changed({
            let ready = ready.clone();
            move |_, event| {
                if event == webkit6::LoadEvent::Finished {
                    if let Some(ready) = ready.take() {
                        let _ = ready.send(true);
                    }
                }
            }
        });
        let failed_signal = view.connect_load_failed(move |_, _, _, _| {
            if let Some(ready) = ready.take() {
                let _ = ready.send(false);
            }
            true
        });
        view.load_html("<!doctype html><title></title>", Some(origin.as_str()));
        if !loaded.await.map_err(|_| "CANCELLED")? {
            return Err("NETWORK");
        }
        view.disconnect(loaded_signal);
        view.disconnect(failed_signal);
        let arguments = glib::VariantDict::new(None);
        arguments.insert("payload", input.to_string());
        let result = view
            .call_async_javascript_function_future(
                include_str!("read.js"),
                Some(&arguments.end()),
                Some("org.hentaipark.transport"),
                None,
            )
            .await
            .map_err(|_| "NETWORK")?;
        let mut response: Value =
            serde_json::from_str(&result.to_string()).map_err(|_| "NETWORK")?;
        // A failed CONNECT challenge belongs to the proxy, never to the source.
        if response["status"] == 407 {
            return Err("NETWORK");
        }
        if same_origin
            && input["documentDomains"].is_null()
            && input["credentials"] != "omit"
            && response["url"].as_str() == Some(address.as_str())
        {
            response["cookies"] = json!(cookie_headers(&jar, &address).await?);
        }
        Ok(response)
    }
}

fn url_field(input: &Value, key: &str) -> Result<Url> {
    Url::parse(input[key].as_str().ok_or("CONFIG")?)
        .ok()
        .filter(park_net::public_https)
        .ok_or("BLOCKED")
}

fn proxy_credentials(proxy: &Url) -> Result<Option<(String, String)>> {
    if proxy.username().is_empty() && proxy.password().is_none() {
        return Ok(None);
    }
    let decode = |raw| {
        glib::Uri::unescape_string(raw, None::<&str>)
            .map(|s| s.to_string())
            .ok_or("CONFIG")
    };
    let user = decode(proxy.username())?;
    let password = decode(proxy.password().unwrap_or_default())?;
    if user.is_empty()
        || user.contains(':')
        || user.chars().chain(password.chars()).any(char::is_control)
    {
        return Err("CONFIG");
    }
    Ok(Some((user, password)))
}

fn policy(view: &WebView, allows: impl Fn(&str) -> bool + 'static) {
    view.connect_decide_policy(move |_, decision, kind| {
        use webkit6::PolicyDecisionType as Kind;
        let address = match kind {
            Kind::NavigationAction => decision
                .downcast_ref::<webkit6::NavigationPolicyDecision>()
                .and_then(|d| d.navigation_action())
                .and_then(|nav| nav.request())
                .and_then(|r| r.uri()),
            Kind::Response => decision
                .downcast_ref::<webkit6::ResponsePolicyDecision>()
                .and_then(|d| d.response())
                .and_then(|r| r.uri()),
            _ => None,
        };
        if address.as_deref().is_some_and(&allows) {
            decision.use_();
        } else {
            decision.ignore();
        }
        true
    });
}

async fn add_cookie(jar: &CookieManager, url: &Url, header: &str) -> Result<()> {
    let uri = glib::Uri::parse(url.as_str(), glib::UriFlags::NONE).map_err(|_| "CONFIG")?;
    let mut cookie = webkit6::soup::Cookie::parse(header, Some(&uri)).ok_or("CONFIG")?;
    if !cookie.domain_matches(url.host_str().ok_or("BLOCKED")?) {
        return Err("BLOCKED");
    }
    jar.add_cookie_future(&cookie).await.map_err(|_| "STORAGE")
}

async fn cookie_headers(jar: &CookieManager, address: &Url) -> Result<Vec<String>> {
    Ok(jar
        .cookies_future(address.as_str())
        .await
        .map_err(|_| "STORAGE")?
        .into_iter()
        .filter_map(|mut cookie| {
            let host_only = !cookie.domain()?.starts_with('.');
            let line = cookie.to_set_cookie_header()?;
            // libsoup supplies the effective domain even for a host-only cookie.
            Some(
                line.split(';')
                    .filter(|field| {
                        !host_only
                            || !field
                                .trim_start()
                                .to_ascii_lowercase()
                                .starts_with("domain=")
                    })
                    .collect::<Vec<_>>()
                    .join(";"),
            )
        })
        .collect())
}

impl SourceBrowser for Host {
    fn request(&self, source: String, payload: String) -> String {
        let run = || -> Result<Value> {
            let input: Value = serde_json::from_str(&payload).map_err(|_| "CONFIG")?;
            let mut jobs = self.0.jobs.lock().map_err(|_| "CONFIG")?;
            jobs.cancelled
                .retain(|_, time| time.elapsed() < Duration::from_secs(60));
            jobs.closed_media
                .retain(|_, time| time.elapsed() < Duration::from_secs(60));
            if let Some(id) = input["cancelRequest"].as_str() {
                let key = (source, id.to_owned());
                if let Some(job) = jobs.running.get(&key) {
                    job.abort.abort();
                }
                jobs.cancelled.insert(key, Instant::now());
                return Ok(json!({}));
            }
            if let Some(media) = input["closeSession"].as_str() {
                for ((name, _), job) in &jobs.running {
                    if *name == source && job.media.as_deref() == Some(media) {
                        job.abort.abort();
                    }
                }
                jobs.closed_media
                    .insert((source, media.to_owned()), Instant::now());
                return Ok(json!({}));
            }
            if gtk::is_initialized_main_thread() {
                return Err("CONFIG");
            }
            let key = (
                source.clone(),
                input["requestId"].as_str().ok_or("CONFIG")?.to_owned(),
            );
            let media = input["mediaSession"].as_str().map(String::from);
            if jobs.cancelled.contains_key(&key)
                || media.as_ref().is_some_and(|id| {
                    jobs.closed_media
                        .contains_key(&(source.clone(), id.clone()))
                })
            {
                return Err("CANCELLED");
            }
            if jobs.running.len() >= 6 {
                return Err("LIMIT");
            }
            let (handle, reg) = AbortHandle::new_pair();
            jobs.running.insert(
                key.clone(),
                Job {
                    media,
                    abort: handle.clone(),
                },
            );
            drop(jobs);
            let timeout = Duration::from_millis(
                input["timeoutMs"]
                    .as_u64()
                    .unwrap_or(30_000)
                    .clamp(1, 45_000),
            );
            let (reply, rx) = mpsc::sync_channel(1);
            let host = self.clone();
            glib::idle_add_once(move || {
                glib::spawn_future_local(async move {
                    let value = Abortable::new(host.read(&source, input), reg)
                        .await
                        .unwrap_or(Err("CANCELLED"));
                    let _ = reply.send(value);
                });
            });
            let result = rx.recv_timeout(timeout).unwrap_or(Err("TIMEOUT"));
            handle.abort();
            self.0
                .jobs
                .lock()
                .map_err(|_| "CONFIG")?
                .running
                .remove(&key);
            result
        };
        run()
            .unwrap_or_else(|error| json!({"error":error}))
            .to_string()
    }
}

impl RecoveryBrowser for Host {
    fn set_cookie(&self, source: String, address: String, header: String) -> bool {
        if gtk::is_initialized_main_thread() {
            return false;
        }
        let host = self.clone();
        let (tx, rx) = mpsc::sync_channel(1);
        glib::idle_add_once(move || {
            glib::spawn_future_local(async move {
                let result = async {
                    let url = Url::parse(&address)
                        .ok()
                        .filter(park_net::public_https)
                        .ok_or("BLOCKED")?;
                    let jar = host.profile(&source)?.cookie_manager().ok_or("CONFIG")?;
                    add_cookie(&jar, &url, &header).await
                }
                .await;
                let _ = tx.send(result.is_ok());
            });
        });
        rx.recv_timeout(Duration::from_secs(30)).unwrap_or(false)
    }

    fn flush(&self) -> bool {
        // set_cookie waits for WebKit's completion before returning.
        true
    }
}

mod reverse;
pub use reverse::reverse_upload;
