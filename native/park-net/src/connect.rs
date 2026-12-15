use crate::{policy::public_address, Error};
use base64::{engine::general_purpose::STANDARD, Engine};
use percent_encoding::percent_decode_str;
use rustls::{pki_types::ServerName, ClientConfig};
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{lookup_host, TcpStream};
use tokio::task::JoinSet;
use tokio_rustls::TlsConnector;
use url::Url;

pub(crate) trait Stream: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> Stream for T {}
pub(crate) type Socket = Box<dyn Stream>;

async fn tls(io: Socket, host: &str, config: Arc<ClientConfig>) -> Result<(Socket, bool), Error> {
    let name = ServerName::try_from(host.to_owned()).map_err(|_| Error::Blocked)?;
    let stream = TlsConnector::from(config)
        .connect(name, io)
        .await
        .map_err(|_| Error::Tls)?;
    let h2 = stream.get_ref().1.alpn_protocol() == Some(b"h2".as_slice());
    Ok((Box::new(stream), h2))
}

pub(crate) fn http1_tls_config(config: &ClientConfig) -> Arc<ClientConfig> {
    let mut proxy_cfg = config.clone();
    proxy_cfg.alpn_protocols = vec![b"http/1.1".to_vec()];
    Arc::new(proxy_cfg)
}

pub(crate) fn proxy_authorization(proxy: &Url) -> Result<Option<String>, Error> {
    if proxy.username().is_empty() && proxy.password().is_none() {
        return Ok(None);
    }
    let user = percent_decode_str(proxy.username())
        .decode_utf8()
        .map_err(|_| Error::Blocked)?;
    let password = percent_decode_str(proxy.password().unwrap_or_default())
        .decode_utf8()
        .map_err(|_| Error::Blocked)?;
    if user.is_empty()
        || user.contains(':')
        || user.chars().chain(password.chars()).any(char::is_control)
    {
        return Err(Error::Blocked);
    }
    Ok(Some(STANDARD.encode(format!("{user}:{password}"))))
}

async fn tunnel(proxy: &Url, target: &str, config: Arc<ClientConfig>) -> Result<Socket, Error> {
    let host = proxy
        .host_str()
        .ok_or(Error::Blocked)?
        .trim_matches(['[', ']']);
    let port = proxy.port_or_known_default().ok_or(Error::Blocked)?;
    let mut io: Socket = Box::new(
        TcpStream::connect((host, port))
            .await
            .map_err(|_| Error::Network)?,
    );
    if proxy.scheme() == "https" {
        (io, _) = tls(io, host, http1_tls_config(&config)).await?;
    }
    // Keep proxy credentials outside the origin request and its redirect chain.
    let mut request = format!("CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n");
    if let Some(auth) = proxy_authorization(proxy)? {
        request.push_str(&format!("Proxy-Authorization: Basic {auth}\r\n"));
    }
    request.push_str("\r\n");
    io.write_all(request.as_bytes())
        .await
        .map_err(|_| Error::Network)?;
    let mut reply = Vec::new();
    while !reply.ends_with(b"\r\n\r\n") {
        if reply.len() >= 8192 {
            return Err(Error::Limit);
        }
        reply.push(io.read_u8().await.map_err(|_| Error::Network)?);
    }
    let line = reply.split(|&b| b == b'\r').next().ok_or(Error::Network)?;
    let mut columns = line.split(|&b| b == b' ');
    if !matches!(columns.next(), Some(b"HTTP/1.1" | b"HTTP/1.0")) || columns.next() != Some(b"200")
    {
        return Err(Error::Network);
    }
    Ok(io)
}

#[derive(Clone, Copy)]
pub(crate) enum AddressPolicy {
    AllPublic,
    Model,
}

fn proxy_host_allowed(host: &str, policy: &AddressPolicy) -> bool {
    if host.is_empty()
        || host
            .bytes()
            .any(|b| b.is_ascii_control() || b.is_ascii_whitespace())
    {
        return false;
    }
    if matches!(policy, AddressPolicy::Model) {
        return true;
    }
    if let Ok(ip) = host.parse::<IpAddr>() {
        return public_address(ip);
    }
    let lower = host.to_ascii_lowercase();
    lower.contains('.')
        && !matches!(lower.as_str(), "localhost" | "ip6-localhost")
        && !lower.ends_with(".localhost")
        && !lower.ends_with(".local")
}

fn filter_public_addresses(addresses: &mut Vec<SocketAddr>, allow_mihomo: bool) {
    addresses.retain(|address| {
        public_address(address.ip())
            || (allow_mihomo
                && matches!(address.ip(), IpAddr::V6(ip)
                if ip.segments()[..3] == [0xfdfe, 0xdcba, 0x9876]))
    });
}

fn interleave_addresses(addresses: Vec<SocketAddr>) -> Vec<SocketAddr> {
    if addresses.len() <= 1 {
        return addresses;
    }
    let first_v6 = addresses[0].is_ipv6();
    let (mut primary, mut secondary): (Vec<_>, Vec<_>) = addresses
        .into_iter()
        .partition(|addr| addr.is_ipv6() == first_v6);
    let mut out = Vec::with_capacity(primary.len() + secondary.len());
    let mut p = primary.drain(..);
    let mut s = secondary.drain(..);
    loop {
        match (p.next(), s.next()) {
            (Some(a), Some(b)) => {
                out.push(a);
                out.push(b);
            }
            (Some(a), None) => {
                out.push(a);
                out.extend(p);
                break;
            }
            (None, Some(b)) => {
                out.push(b);
                out.extend(s);
                break;
            }
            (None, None) => break,
        }
    }
    out
}

async fn connect_direct_addr(
    address: SocketAddr,
    host: String,
    https: bool,
    config: Arc<ClientConfig>,
) -> Result<(Socket, bool), Error> {
    tokio::time::timeout(Duration::from_secs(6), async move {
        let stream = TcpStream::connect(address)
            .await
            .map_err(|_| Error::Connection)?;
        if stream.peer_addr().map_err(|_| Error::Network)? != address {
            return Err(Error::Blocked);
        }
        let socket: Socket = Box::new(stream);
        if https {
            tls(socket, &host, config).await
        } else {
            Ok((socket, false))
        }
    })
    .await
    .map_err(|_| Error::Timeout)?
}

/// 仅原生用户配置的 AI 服务可使用本机地址，插件始终走公共地址检查。
pub(crate) async fn connect_model(
    url: &Url,
    proxy: Option<&Url>,
    config: Arc<ClientConfig>,
) -> Result<(Socket, bool), Error> {
    let local = matches!(url.host_str(), Some("127.0.0.1" | "localhost" | "[::1]"));
    if !local && url.scheme() != "https" {
        return Err(Error::Blocked);
    }
    let pinned = match url.host_str() {
        Some("localhost" | "127.0.0.1") => Some(std::net::Ipv4Addr::LOCALHOST.into()),
        Some("[::1]") => Some(std::net::Ipv6Addr::LOCALHOST.into()),
        _ => None,
    };
    connect(
        url,
        pinned,
        if local { None } else { proxy },
        config,
        AddressPolicy::Model,
    )
    .await
}
pub(crate) async fn connect(
    url: &Url,
    pinned: Option<IpAddr>,
    proxy: Option<&Url>,
    config: Arc<ClientConfig>,
    policy: AddressPolicy,
) -> Result<(Socket, bool), Error> {
    let host = url
        .host_str()
        .ok_or(Error::Blocked)?
        .trim_matches(['[', ']']);
    let port = url.port_or_known_default().ok_or(Error::Blocked)?;
    let https = url.scheme() == "https";

    if let Some(proxy) = proxy {
        let target = if let Some(ip) = pinned {
            if !matches!(policy, AddressPolicy::Model) && !public_address(ip) {
                return Err(Error::Blocked);
            }
            SocketAddr::new(ip, port).to_string()
        } else {
            // HTTP 代理链路直接发送经策略核准的域名，避免被本地污染 DNS 阻断或篡改目标。
            // HTTPS 连接随后会在隧道内完成针对原域名的完整 TLS 证书校验。
            if !proxy_host_allowed(host, &policy) {
                return Err(Error::Blocked);
            }
            if host.contains(':') {
                format!("[{host}]:{port}")
            } else {
                format!("{host}:{port}")
            }
        };
        let attempt = async {
            let socket = tunnel(proxy, &target, config.clone()).await?;
            if https {
                tls(socket, host, config.clone()).await
            } else {
                Ok((socket, false))
            }
        };
        return tokio::time::timeout(Duration::from_secs(10), attempt)
            .await
            .map_err(|_| Error::Timeout)?;
    }

    let mut addresses = if let Some(ip) = pinned {
        vec![SocketAddr::new(ip, port)]
    } else {
        lookup_host((host, port))
            .await
            .map_err(|_| Error::Dns)?
            .collect()
    };
    if matches!(policy, AddressPolicy::AllPublic) {
        // Only HTTPS DNS answers can use the proxy pool. Connect to the filtered IPs directly.
        let allow_mihomo =
            https && pinned.is_none() && matches!(url.host(), Some(url::Host::Domain(_)));
        filter_public_addresses(&mut addresses, allow_mihomo);
    }
    if addresses.is_empty() {
        return Err(Error::Blocked);
    }
    let ordered = interleave_addresses(addresses);
    let mut set = JoinSet::new();
    let mut iter = ordered.into_iter();
    if let Some(first) = iter.next() {
        set.spawn(connect_direct_addr(
            first,
            host.to_owned(),
            https,
            config.clone(),
        ));
    }
    let mut last = Error::Connection;
    let stagger = tokio::time::sleep(Duration::from_millis(250));
    tokio::pin!(stagger);
    let mut next_pending = iter.next();

    loop {
        if set.is_empty() {
            if let Some(addr) = next_pending.take() {
                set.spawn(connect_direct_addr(
                    addr,
                    host.to_owned(),
                    https,
                    config.clone(),
                ));
                next_pending = iter.next();
                if next_pending.is_some() {
                    stagger
                        .as_mut()
                        .reset(tokio::time::Instant::now() + Duration::from_millis(250));
                }
            } else {
                break;
            }
        }
        tokio::select! {
            biased;
            res = set.join_next() => {
                match res {
                    Some(Ok(Ok(conn))) => return Ok(conn),
                    Some(Ok(Err(err))) => last = err,
                    Some(Err(_)) => last = Error::Network,
                    None => break,
                }
            }
            _ = &mut stagger, if next_pending.is_some() => {
                if let Some(addr) = next_pending.take() {
                    set.spawn(connect_direct_addr(
                        addr,
                        host.to_owned(),
                        https,
                        config.clone(),
                    ));
                    next_pending = iter.next();
                    if next_pending.is_some() {
                        stagger.as_mut().reset(tokio::time::Instant::now() + Duration::from_millis(250));
                    }
                }
            }
        }
    }
    Err(last)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, Ipv6Addr};

    #[test]
    fn interleave_alternates_families() {
        let v6a = SocketAddr::new(IpAddr::V6(Ipv6Addr::LOCALHOST), 443);
        let v6b = SocketAddr::new(
            IpAddr::V6(Ipv6Addr::new(0x2001, 0xdb8, 0, 0, 0, 0, 0, 1)),
            443,
        );
        let v4a = SocketAddr::new(IpAddr::V4(Ipv4Addr::new(1, 1, 1, 1)), 443);
        let res = interleave_addresses(vec![v6a, v6b, v4a]);
        assert_eq!(res, vec![v6a, v4a, v6b]);
    }

    #[test]
    fn proxy_host_validation_blocks_local_or_private_targets() {
        assert!(proxy_host_allowed(
            "huangguoai.com",
            &AddressPolicy::AllPublic
        ));
        assert!(!proxy_host_allowed("localhost", &AddressPolicy::AllPublic));
        assert!(!proxy_host_allowed("foo.local", &AddressPolicy::AllPublic));
        assert!(!proxy_host_allowed("0.0.0.0", &AddressPolicy::AllPublic));
        assert!(!proxy_host_allowed("127.0.0.1", &AddressPolicy::AllPublic));
        assert!(!proxy_host_allowed(
            "192.168.1.1",
            &AddressPolicy::AllPublic
        ));
        assert!(proxy_host_allowed("localhost", &AddressPolicy::Model));
    }
}
