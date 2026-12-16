use crate::{connect::http1_tls_config, Error};
use bytes::Bytes;
use http_body_util::{BodyExt, Empty};
use hyper_util::rt::TokioIo;
use rustls::{pki_types::ServerName, ClientConfig};
use std::{
    collections::HashMap,
    net::{IpAddr, SocketAddr},
    sync::{Arc, Mutex, OnceLock},
    time::{Duration, Instant},
};
use tokio::{
    net::{lookup_host, TcpStream},
    task::JoinSet,
};
use tokio_rustls::TlsConnector;
use url::{Position, Url};

const LOOKUP_TIMEOUT: Duration = Duration::from_secs(3);
const DOH_TIMEOUT: Duration = Duration::from_secs(3);
const DOH_QUERY_TIMEOUT: Duration = Duration::from_secs(2);
const DOH_GRACE: Duration = Duration::from_millis(150);
const DOH_MAX_BODY: usize = 64 * 1024;
const CACHE_TTL: Duration = Duration::from_secs(10 * 60);
const MAX_CACHE_ENTRIES: usize = 256;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum ResolveSource {
    System,
    Cached,
    Doh,
}

struct DohEndpoint {
    name: &'static str,
    ips: &'static [&'static str],
}

// 固定解析服务地址，避免解析 DoH 主机名时再次依赖已失效的系统 DNS。
// TLS 仍按主机名校验证书；DNSPod 与 Cloudflare 证书分别覆盖各自域名。
const DOH_ENDPOINTS: &[DohEndpoint] = &[
    DohEndpoint {
        name: "doh.pub",
        ips: &["1.12.12.12", "120.53.53.53"],
    },
    DohEndpoint {
        name: "cloudflare-dns.com",
        ips: &["1.1.1.1", "2606:4700:4700::1111"],
    },
];

struct CacheEntry {
    ips: Vec<IpAddr>,
    expires: Instant,
}

static CACHE: OnceLock<Mutex<HashMap<String, CacheEntry>>> = OnceLock::new();

fn cache() -> &'static Mutex<HashMap<String, CacheEntry>> {
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn cache_get(host: &str, now: Instant) -> Option<Vec<IpAddr>> {
    let mut guard = cache().lock().ok()?;
    match guard.get(host) {
        Some(entry) if entry.expires > now => Some(entry.ips.clone()),
        Some(_) => {
            guard.remove(host);
            None
        }
        None => None,
    }
}

fn cache_put(host: &str, ips: Vec<IpAddr>, now: Instant, expires: Instant) {
    if ips.is_empty() {
        return;
    }
    let Ok(mut guard) = cache().lock() else {
        return;
    };
    guard.retain(|_, entry| entry.expires > now);
    if guard.len() >= MAX_CACHE_ENTRIES {
        guard.clear();
    }
    guard.insert(host.to_owned(), CacheEntry { ips, expires });
}

/// 丢弃某个主机的缓存解析结果，避免失效地址在缓存期内继续优先使用。
pub(crate) fn invalidate(host: &str) {
    if let Ok(mut guard) = cache().lock() {
        guard.remove(&host.to_ascii_lowercase());
    }
}

/// 解析主机名：优先系统解析并设总超时；失败或没有可接受地址时回退到 DoH。
pub(crate) async fn resolve<F>(
    host: &str,
    port: u16,
    config: Arc<ClientConfig>,
    accept: F,
) -> Result<(Vec<SocketAddr>, ResolveSource), Error>
where
    F: Fn(&SocketAddr) -> bool + Send,
{
    if let Ok(ip) = host.parse::<IpAddr>() {
        let address = SocketAddr::new(ip, port);
        return if accept(&address) {
            Ok((vec![address], ResolveSource::System))
        } else {
            Err(Error::Blocked)
        };
    }
    let key = host.to_ascii_lowercase();
    if let Some(ips) = cache_get(&key, Instant::now()) {
        let addresses: Vec<SocketAddr> = ips
            .into_iter()
            .map(|ip| SocketAddr::new(ip, port))
            .filter(|address| accept(address))
            .collect();
        if !addresses.is_empty() {
            return Ok((addresses, ResolveSource::Cached));
        }
        invalidate(&key);
    }
    let system = tokio::time::timeout(LOOKUP_TIMEOUT, lookup_host((host, port))).await;
    let system_ok = matches!(system, Ok(Ok(_)));
    if let Ok(Ok(addresses)) = system {
        let addresses: Vec<SocketAddr> = addresses.filter(|address| accept(address)).collect();
        if !addresses.is_empty() {
            return Ok((addresses, ResolveSource::System));
        }
    }
    if let Ok(ips) = doh_resolve(host, config).await {
        let addresses: Vec<SocketAddr> = ips
            .iter()
            .map(|&ip| SocketAddr::new(ip, port))
            .filter(|address| accept(address))
            .collect();
        if !addresses.is_empty() {
            let cached: Vec<IpAddr> = addresses.iter().map(SocketAddr::ip).collect();
            let now = Instant::now();
            cache_put(&key, cached, now, now + CACHE_TTL);
            return Ok((addresses, ResolveSource::Doh));
        }
    }
    if system_ok {
        Err(Error::Blocked)
    } else {
        Err(Error::Dns)
    }
}

/// 连接失败后绕过缓存强制刷新一次 DoH 解析，仍套用同一地址校验。
pub(crate) async fn resolve_doh<F>(
    host: &str,
    port: u16,
    config: Arc<ClientConfig>,
    accept: F,
) -> Result<Vec<SocketAddr>, Error>
where
    F: Fn(&SocketAddr) -> bool + Send,
{
    if let Ok(ip) = host.parse::<IpAddr>() {
        let address = SocketAddr::new(ip, port);
        return if accept(&address) {
            Ok(vec![address])
        } else {
            Err(Error::Blocked)
        };
    }
    let ips = doh_resolve(host, config).await?;
    let addresses: Vec<SocketAddr> = ips
        .iter()
        .map(|&ip| SocketAddr::new(ip, port))
        .filter(|address| accept(address))
        .collect();
    if addresses.is_empty() {
        return Err(Error::Blocked);
    }
    let cached: Vec<IpAddr> = addresses.iter().map(SocketAddr::ip).collect();
    let now = Instant::now();
    cache_put(&host.to_ascii_lowercase(), cached, now, now + CACHE_TTL);
    Ok(addresses)
}

async fn doh_resolve(host: &str, config: Arc<ClientConfig>) -> Result<Vec<IpAddr>, Error> {
    let mut tasks = JoinSet::new();
    for endpoint in DOH_ENDPOINTS {
        for ip in endpoint.ips {
            let Ok(ip) = ip.parse::<IpAddr>() else {
                continue;
            };
            for record in ["A", "AAAA"] {
                let name = endpoint.name;
                let host = host.to_owned();
                let config = config.clone();
                tasks.spawn(async move {
                    tokio::time::timeout(
                        DOH_QUERY_TIMEOUT,
                        doh_query(ip, name, &host, record, config),
                    )
                    .await
                    .map_err(|_| Error::Timeout)?
                });
            }
        }
    }
    let mut ips = Vec::new();
    let mut last = Error::Dns;
    let mut deadline = tokio::time::Instant::now() + DOH_TIMEOUT;
    let mut grace_started = false;
    loop {
        tokio::select! {
            biased;
            result = tasks.join_next() => {
                match result {
                    Some(Ok(Ok(found))) => {
                        for ip in found {
                            if !ips.contains(&ip) {
                                ips.push(ip);
                            }
                        }
                        if !ips.is_empty() && !grace_started {
                            grace_started = true;
                            deadline = deadline.min(tokio::time::Instant::now() + DOH_GRACE);
                        }
                    }
                    Some(Ok(Err(error))) => last = error,
                    Some(Err(_)) => last = Error::Network,
                    None => break,
                }
            }
            _ = tokio::time::sleep_until(deadline) => break,
        }
    }
    tasks.abort_all();
    if ips.is_empty() {
        Err(last)
    } else {
        Ok(ips)
    }
}

async fn doh_query(
    ip: IpAddr,
    server_name: &'static str,
    host: &str,
    record: &'static str,
    config: Arc<ClientConfig>,
) -> Result<Vec<IpAddr>, Error> {
    let tcp = TcpStream::connect(SocketAddr::new(ip, 443))
        .await
        .map_err(|_| Error::Connection)?;
    let name = ServerName::try_from(server_name.to_owned()).map_err(|_| Error::Blocked)?;
    let tls = TlsConnector::from(http1_tls_config(&config))
        .connect(name, tcp)
        .await
        .map_err(|_| Error::Tls)?;
    let (mut sender, connection) = hyper::client::conn::http1::handshake(TokioIo::new(tls))
        .await
        .map_err(|_| Error::Network)?;
    let connection = tokio::spawn(async move {
        let _ = connection.await;
    });
    let result = async {
        let uri = doh_uri(server_name, host, record)?;
        let request = http::Request::builder()
            .method(http::Method::GET)
            .uri(uri)
            .header(http::header::HOST, server_name)
            .header(http::header::ACCEPT, "application/dns-json")
            .body(Empty::<Bytes>::new())
            .map_err(|_| Error::Network)?;
        let response = sender
            .send_request(request)
            .await
            .map_err(|_| Error::Network)?;
        if response.status() != http::StatusCode::OK {
            return Err(Error::Network);
        }
        let body = response
            .into_body()
            .collect()
            .await
            .map_err(|_| Error::Network)?
            .to_bytes();
        if body.len() > DOH_MAX_BODY {
            return Err(Error::Limit);
        }
        parse_doh_answer(&body, record_type(record))
    }
    .await;
    connection.abort();
    result
}

fn record_type(record: &str) -> u16 {
    if record == "AAAA" {
        28
    } else {
        1
    }
}

fn doh_uri(server: &str, host: &str, record: &str) -> Result<String, Error> {
    let mut url = Url::parse(&format!("https://{server}/dns-query")).map_err(|_| Error::Blocked)?;
    url.query_pairs_mut()
        .append_pair("name", host)
        .append_pair("type", record);
    Ok(url[Position::BeforePath..].to_owned())
}

fn parse_doh_answer(body: &[u8], record_type: u16) -> Result<Vec<IpAddr>, Error> {
    let value: serde_json::Value = serde_json::from_slice(body).map_err(|_| Error::Network)?;
    if value.get("Status").and_then(serde_json::Value::as_u64) != Some(0) {
        return Err(Error::Dns);
    }
    let mut ips = Vec::new();
    if let Some(answers) = value.get("Answer").and_then(serde_json::Value::as_array) {
        for answer in answers {
            if answer.get("type").and_then(serde_json::Value::as_u64)
                != Some(u64::from(record_type))
            {
                continue;
            }
            let Some(data) = answer.get("data").and_then(serde_json::Value::as_str) else {
                continue;
            };
            let Ok(ip) = data.parse::<IpAddr>() else {
                continue;
            };
            let family_matches =
                matches!((record_type, ip), (1, IpAddr::V4(_)) | (28, IpAddr::V6(_)));
            if !family_matches {
                continue;
            }
            if !ips.contains(&ip) {
                ips.push(ip);
            }
        }
    }
    Ok(ips)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, Ipv6Addr};

    #[test]
    fn parses_a_and_aaaa_answers_and_skips_other_records() {
        let body = br#"{"Status":0,"Answer":[{"name":"e-hentai.org.","type":5,"TTL":300,"data":"example.cdn.com."},{"name":"e-hentai.org.","type":1,"TTL":300,"data":"172.66.132.196"},{"name":"e-hentai.org.","type":28,"TTL":300,"data":"2606:4700::1"},{"name":"e-hentai.org.","type":1,"TTL":300,"data":"not-an-ip"}]}"#;
        assert_eq!(
            parse_doh_answer(body, 1).unwrap(),
            vec![IpAddr::V4(Ipv4Addr::new(172, 66, 132, 196))]
        );
        assert_eq!(
            parse_doh_answer(body, 28).unwrap(),
            vec![IpAddr::V6(Ipv6Addr::new(0x2606, 0x4700, 0, 0, 0, 0, 0, 1))]
        );
    }

    #[test]
    fn rejects_failed_dns_status_and_bad_body() {
        assert!(matches!(
            parse_doh_answer(br#"{"Status":2}"#, 1),
            Err(Error::Dns)
        ));
        assert!(matches!(
            parse_doh_answer(b"not json", 1),
            Err(Error::Network)
        ));
    }

    #[test]
    fn builds_doh_query_uri() {
        let uri = doh_uri("doh.pub", "e-hentai.org", "A").unwrap();
        assert_eq!(uri, "/dns-query?name=e-hentai.org&type=A");
    }

    #[test]
    fn cache_entries_expire_and_hold_answers() {
        let key = "expire-test.example";
        let now = Instant::now();
        let ip = IpAddr::V4(Ipv4Addr::new(1, 2, 3, 4));
        cache_put(key, vec![ip], now, now);
        assert!(cache_get(key, now + Duration::from_secs(1)).is_none());
        cache_put(key, vec![ip], now, now + CACHE_TTL);
        assert_eq!(
            cache_get(key, now + Duration::from_secs(60)),
            Some(vec![ip])
        );
        assert!(cache_get(key, now + CACHE_TTL + Duration::from_secs(1)).is_none());
    }

    #[test]
    fn invalidating_cache_removes_only_target_host() {
        let now = Instant::now();
        let ip = IpAddr::V4(Ipv4Addr::new(1, 2, 3, 4));
        cache_put("invalidate-a.example", vec![ip], now, now + CACHE_TTL);
        cache_put("invalidate-b.example", vec![ip], now, now + CACHE_TTL);
        invalidate("InValidate-A.example");
        assert!(cache_get("invalidate-a.example", now).is_none());
        assert_eq!(cache_get("invalidate-b.example", now), Some(vec![ip]));
    }

    #[test]
    fn endpoints_use_pinned_ip_addresses() {
        assert!(DOH_ENDPOINTS.iter().all(|endpoint| !endpoint.ips.is_empty()
            && endpoint.ips.iter().all(|ip| ip.parse::<IpAddr>().is_ok())));
    }

    #[tokio::test]
    #[ignore = "requires network access"]
    async fn doh_resolves_public_domain() {
        let config = Arc::new(
            ClientConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
                .with_safe_default_protocol_versions()
                .unwrap()
                .with_root_certificates(crate::Transport::public_roots())
                .with_no_client_auth(),
        );
        let ips = doh_resolve("example.com", config).await.expect("doh");
        assert!(!ips.is_empty());
        assert!(ips.iter().all(|ip| crate::public_address(*ip)));
    }
}
