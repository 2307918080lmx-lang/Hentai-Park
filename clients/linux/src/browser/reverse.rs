use super::*;
use park_ffi::ReverseQuery;
use std::cell::Cell;

const INVALID: &str = "浏览器反搜参数无效";
const FAILED: &str = "反搜页面加载失败，请重试";
const INCOMPLETE: &str = "反搜尚未完成，请在页面中完成验证或稍后重试";

fn permitted(url: &Url, domains: &[String]) -> bool {
    park_net::public_https(url) && park_net::authorize(url, domains).is_ok()
}

fn rules(domains: &[String]) -> Result<glib::Bytes> {
    let mut filters = vec![json!({"trigger":{"url-filter":".*"},"action":{"type":"block"}})];
    for raw in domains {
        let bare = raw.strip_prefix("*.").unwrap_or(raw);
        if bare.is_empty()
            || !bare
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.'))
        {
            return Err(INVALID);
        }
        let domain = bare.replace('.', r"\.");
        let prefix = if raw.starts_with("*.") {
            r"[a-z0-9-]+\."
        } else {
            r"([a-z0-9-]+\.)*"
        };
        let pattern = format!("^https://{prefix}{domain}(:443)?/");
        filters.push(
            json!({"trigger":{"url-filter":pattern},"action":{"type":"ignore-previous-rules"}}),
        );
    }
    Ok(glib::Bytes::from_owned(
        serde_json::to_vec(&filters).map_err(|_| INVALID)?,
    ))
}

fn session(host: &Host) -> Result<NetworkSession> {
    let session = NetworkSession::new_ephemeral();
    session.set_persistent_credential_storage_enabled(false);
    session.set_tls_errors_policy(webkit6::TLSErrorsPolicy::Fail);
    if let Some(mut proxy) = host.0.proxy.clone() {
        if proxy.scheme() == "http" {
            proxy.set_username("").map_err(|_| INVALID)?;
            proxy.set_password(None).map_err(|_| INVALID)?;
        }
        let settings = webkit6::NetworkProxySettings::new(Some(proxy.as_str()), &[]);
        session.set_proxy_settings(webkit6::NetworkProxyMode::Custom, Some(&settings));
    } else {
        session.set_proxy_settings(webkit6::NetworkProxyMode::NoProxy, None);
    }
    session.connect_download_started(|_, download| download.cancel());
    Ok(session)
}

async fn evaluate(view: &WebView, script: &str, input: &Value) -> Result<String> {
    let args = glib::VariantDict::new(None);
    args.insert("payload", input.to_string());
    let result = view
        .call_async_javascript_function_future(
            script,
            Some(&args.end()),
            Some("org.hentaipark.reverse"),
            None,
        )
        .await
        .map_err(|_| FAILED)?;
    Ok(result.to_string())
}

fn validate(query: &ReverseQuery) -> Result<Value> {
    let conditions = query.browser_conditions().ok_or(INVALID)?;
    if !conditions["resultParams"].is_null() {
        let params = conditions["resultParams"].as_object().ok_or(INVALID)?;
        if params.len() > 8
            || params.iter().any(|(k, v)| {
                k.is_empty()
                    || k.len() > 128
                    || query.browser_result_query().as_ref() == Some(k)
                    || !v.as_str().is_some_and(|s| s.chars().count() <= 256)
            })
        {
            return Err(INVALID);
        }
    }
    for (key, max) in [
        ("resultSelector", 1024),
        ("emptySelector", 1024),
        ("emptyText", 256),
    ] {
        if !conditions[key].is_null()
            && !conditions[key]
                .as_str()
                .is_some_and(|s| !s.is_empty() && s.chars().count() <= max)
        {
            return Err(INVALID);
        }
    }
    Ok(conditions)
}

pub async fn reverse_upload(
    host: &Host,
    source: &str,
    query: &ReverseQuery,
    domains: Vec<String>,
    png: Vec<u8>,
    active: impl Fn() -> bool,
) -> Result<(String, String)> {
    use futures_util::future::{select, Either};
    let address = |raw: Option<String>| Url::parse(&raw.ok_or(INVALID)?).map_err(|_| INVALID);
    let home = address(query.browser_url())?;
    let upload = address(query.browser_upload_url())?;
    if !permitted(&home, &domains) || !permitted(&upload, &domains) {
        return Err(INVALID);
    }
    let conditions = validate(query)?;
    let file = query.browser_file_field().ok_or(INVALID)?;
    let path = query.browser_result_path().ok_or(INVALID)?;
    let name = query.browser_result_query().ok_or(INVALID)?;
    let source_profile = host.profile(source).map_err(|_| FAILED)?;
    let jar = source_profile.cookie_manager().ok_or(FAILED)?;
    let private = session(host)?;
    let temp = private.cookie_manager().ok_or(FAILED)?;
    let view = host.view(&private, None);
    if let Some(settings) = WebViewExt::settings(&view) {
        settings.set_enable_page_cache(false);
        settings.set_enable_html5_local_storage(false);
    }
    let failed = Rc::new(Cell::new(false));
    view.connect_load_failed({
        let failed = failed.clone();
        move |_, _, _, _| {
            failed.set(true);
            true
        }
    });
    // The user action grants one form submission to one endpoint. A reload
    // or a redirect retaining POST must not submit the picture a second time.
    let pending = Rc::new(Cell::new(false));
    view.connect_decide_policy({
        let pending = pending.clone();
        let target = upload.clone();
        let failed = failed.clone();
        move |_, decision, kind| {
            if kind != webkit6::PolicyDecisionType::NavigationAction {
                return false;
            }
            let request = decision
                .downcast_ref::<webkit6::NavigationPolicyDecision>()
                .and_then(|d| d.navigation_action())
                .and_then(|nav| nav.request());
            let valid = request.is_some_and(|req| match req.http_method().as_deref() {
                Some("GET") => true,
                Some("POST") => {
                    req.uri().as_deref() == Some(target.as_str()) && pending.replace(false)
                }
                _ => false,
            });
            if !valid {
                failed.set(true);
                decision.ignore();
            }
            !valid
        }
    });
    policy(&view, {
        let guard = domains.clone();
        move |raw| Url::parse(raw).is_ok_and(|u| permitted(&u, &guard))
    });
    let id = (
        source.to_owned(),
        format!("reverse-{}", glib::uuid_string_random()),
    );
    let (abort, signal) = AbortHandle::new_pair();
    host.0
        .jobs
        .lock()
        .map_err(|_| FAILED)?
        .running
        .insert(id.clone(), Job { media: None, abort });
    let operation = async {
        let filter_bytes = rules(&domains)?;
        let dir = gio::spawn_blocking(tempfile::tempdir)
            .await
            .map_err(|_| FAILED)?
            .map_err(|_| FAILED)?;
        let store = webkit6::UserContentFilterStore::new(dir.path().to_str().ok_or(FAILED)?);
        let filter = store
            .save_future("restricted", &filter_bytes)
            .await
            .map_err(|_| INVALID)?;
        view.user_content_manager()
            .ok_or(FAILED)?
            .add_filter(&filter);
        for url in [&home, &upload] {
            for header in cookie_headers(&jar, url).await.map_err(|_| FAILED)? {
                add_cookie(&temp, url, &header).await.map_err(|_| FAILED)?;
            }
        }
        if !active() {
            return Err(FAILED);
        }
        view.load_uri(home.as_str());
        let mut posted = false;
        let mut merged = false;
        let mut previous = None;
        loop {
            glib::timeout_future(Duration::from_millis(300)).await;
            if failed.get() || !active() {
                return Err(FAILED);
            }
            if view.is_loading() {
                continue;
            }
            let raw = view.uri().ok_or(FAILED)?;
            let url = Url::parse(&raw).map_err(|_| FAILED)?;
            if !permitted(&url, &domains) {
                return Err(INVALID);
            }
            if !posted {
                if url.origin() != home.origin() {
                    return Err(INCOMPLETE);
                }
                let data = json!({"page":url.as_str(),"target":upload.as_str(),"field":file,"image":glib::base64_encode(&png).as_str()});
                // Only the host provides code. The isolated script uses parameters as data.
                pending.set(true);
                if evaluate(&view, UPLOAD, &data).await? != "sent" {
                    return Err(FAILED);
                }
                posted = true;
                continue;
            }
            if pending.get()
                || url.path() != path
                || !url.query_pairs().any(|(k, v)| k == name && !v.is_empty())
            {
                continue;
            }
            if let Some(params) = conditions["resultParams"].as_object() {
                if params.iter().any(|(k, v)| {
                    !url.query_pairs()
                        .any(|(key, val)| key == *k && Some(val.as_ref()) == v.as_str())
                }) {
                    if merged {
                        return Err(INCOMPLETE);
                    }
                    let mut next = url.clone();
                    next.set_query(None);
                    for (key, value) in url.query_pairs() {
                        if !params.contains_key(key.as_ref()) {
                            next.query_pairs_mut().append_pair(&key, &value);
                        }
                    }
                    for (key, value) in params {
                        next.query_pairs_mut()
                            .append_pair(key, value.as_str().ok_or(INVALID)?);
                    }
                    if next.as_str().len() > 4096 {
                        return Err(INVALID);
                    }
                    merged = true;
                    view.load_uri(next.as_str());
                    continue;
                }
            }
            let mut config = conditions.clone();
            config["page"] = json!(url.as_str());
            let mark = evaluate(&view, READY, &config).await?;
            if mark == "pending" {
                previous = None;
                continue;
            }
            if previous.as_ref() != Some(&(url.clone(), mark.clone())) {
                previous = Some((url.clone(), mark));
                continue;
            }
            let html = evaluate(&view, HTML, &config).await?;
            if html.is_empty()
                || html.len() > 4 * 1024 * 1024
                || view.uri().as_deref() != Some(url.as_str())
            {
                return Err(FAILED);
            }
            return Ok((url.to_string(), html));
        }
    };
    let deadline = async {
        let start = Instant::now();
        while active() && start.elapsed() < Duration::from_secs(40) {
            glib::timeout_future(Duration::from_millis(80)).await;
        }
    };
    let result = match select(
        Box::pin(Abortable::new(operation, signal)),
        Box::pin(deadline),
    )
    .await
    {
        Either::Left((res, _)) => res.unwrap_or(Err(FAILED)),
        Either::Right(_) => Err(INCOMPLETE),
    };
    view.stop_loading();
    if let Ok(mut jobs) = host.0.jobs.lock() {
        jobs.running.remove(&id);
    }
    result
}

const UPLOAD: &str = r#"
const data=JSON.parse(payload);
if (location.href!==data.page || !document.body) return 'blocked';
const form=document.createElement('form');
form.method='POST'; form.enctype='multipart/form-data'; form.action=data.target;
const input=document.createElement('input');
input.type='file'; input.name=data.field;
const transfer=new DataTransfer();
transfer.items.add(new File([Uint8Array.from(atob(data.image),c=>c.charCodeAt(0))],'image.png',{type:'image/png'}));
input.files=transfer.files; form.appendChild(input); document.body.appendChild(form);
HTMLFormElement.prototype.submit.call(form);
return 'sent';
"#;
const READY: &str = r#"
const data=JSON.parse(payload);
if(location.href!==data.page || document.readyState!=='complete') return 'pending';
if(!data.resultSelector) return 'loaded';
const links=document.querySelectorAll(data.resultSelector);
if(links.length) return JSON.stringify([links.length,links[0].getAttribute('href'),links[links.length-1].getAttribute('href')]);
if(data.emptySelector && data.emptyText && document.querySelector(data.emptySelector)?.innerText?.includes(data.emptyText)) return 'empty';
return 'pending';
"#;
const HTML: &str = r#"
if(location.href!==JSON.parse(payload).page) return '';
const html=document.documentElement.outerHTML;
return html.length<=4194304 && new TextEncoder().encode(JSON.stringify({url:location.href,html})).length<=4194304?html:'';
"#;
