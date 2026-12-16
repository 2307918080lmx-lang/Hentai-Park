use crate::{dns::ResolveSource, policy::public_address, Error};
use base64::{engine::general_purpose::STANDARD, Engine};
use percent_encoding::percent_decode_str;
use rustls::{pki_types::ServerName, ClientConfig};
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::task::JoinSet;
use tokio_rustls::TlsConnector;
use url::Url;

pub(crate) trait Stream: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> Stream for T {}
pub(crate) type Socket = Box<dyn Stream>;

fn classify_tls_error(error: &std::io::Error) -> Error {
    let Some(rustls_error) = error
        .get_ref()
        .and_then(|inner| inner.downcast_ref::<rustls::Error>())
    else {
        return Error::Connection;
    };
    match rustls_error {
        rustls::Error::InvalidCertificate(_)
        | rustls::Error::NoCertificatesPresented
        | rustls::Error::UnsupportedNameType
        | rustls::Error::InvalidCertRevocationList(_) => Error::Tls,
        _ => Error::Connection,
    }
}

async fn tls(io: Socket, host: &str, config: Arc<ClientConfig>) -> Result<(Socket, bool), Error> {
    let name = ServerName::try_from(host.to_owned()).map_err(|_| Error::Blocked)?;
    let stream = TlsConnector::from(config)
        .connect(name, io)
        .await
        .map_err(|error| classify_tls_error(&error))?;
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

fn mihomo_address(ip: IpAddr) -> bool {
    matches!(ip, IpAddr::V6(ip) if ip.segments()[..3] == [0xfdfe, 0xdcba, 0x9876])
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
        let _ = stream.set_nodelay(true);
        if stream.peer_addr().map_err(|_| Error::Network)? != address {
            return Err(Error::Blocked);
        }
        let socket: Socket = Box::new(stream);
        if !https {
            return Ok((socket, false));
        }
        tls(socket, &host, config).await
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
fn same_addresses(left: &[SocketAddr], right: &[SocketAddr]) -> bool {
    if left.len() != right.len() {
        return false;
    }
    let mut left = left.to_vec();
    let mut right = right.to_vec();
    left.sort_unstable();
    right.sort_unstable();
    left == right
}

fn retryable_connect_failure(error: Error) -> bool {
    matches!(
        error,
        Error::Tls | Error::Connection | Error::Network | Error::Timeout
    )
}

fn format_authority(host: &str, port: u16) -> String {
    if host.contains(':') {
        format!("[{host}]:{port}")
    } else {
        format!("{host}:{port}")
    }
}

async fn connect_any(
    addresses: Vec<SocketAddr>,
    host: &str,
    https: bool,
    config: Arc<ClientConfig>,
) -> Result<(Socket, bool), Error> {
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
                    Some(Ok(Err(error))) => last = error,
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
    let domain_host = matches!(url.host(), Some(url::Host::Domain(_)));

    if let Some(proxy) = proxy {
        let pinned_target = if let Some(ip) = pinned {
            if !matches!(policy, AddressPolicy::Model) && !public_address(ip) {
                return Err(Error::Blocked);
            }
            Some(SocketAddr::new(ip, port).to_string())
        } else {
            None
        };
        let domain_target = proxy_host_allowed(host, &policy).then(|| format_authority(host, port));
        let mut targets = Vec::new();
        if let Some(target) = pinned_target {
            targets.push(target);
        }
        if let Some(target) = domain_target {
            if targets.last() != Some(&target) {
                targets.push(target);
            }
        }
        if targets.is_empty() {
            return Err(Error::Blocked);
        }
        let mut last = Error::Network;
        for target in targets {
            let attempt = async {
                let socket = tunnel(proxy, &target, config.clone()).await?;
                if https {
                    tls(socket, host, config.clone()).await
                } else {
                    Ok((socket, false))
                }
            };
            match tokio::time::timeout(Duration::from_secs(10), attempt).await {
                Ok(Ok(conn)) => return Ok(conn),
                Ok(Err(error)) => last = error,
                Err(_) => last = Error::Timeout,
            }
        }
        return Err(last);
    }

    let allow_mihomo = https && domain_host;
    let accept = |address: &SocketAddr| match policy {
        AddressPolicy::AllPublic => {
            public_address(address.ip()) || (allow_mihomo && mihomo_address(address.ip()))
        }
        AddressPolicy::Model => true,
    };

    let mut last;
    let (addresses, source) = if let Some(ip) = pinned {
        let pinned_address = SocketAddr::new(ip, port);
        if matches!(policy, AddressPolicy::AllPublic) && !public_address(ip) {
            return Err(Error::Blocked);
        }
        match connect_any(vec![pinned_address], host, https, config.clone()).await {
            Ok(conn) => return Ok(conn),
            Err(error) => last = error,
        }
        // 站点提示的单个连接地址失败后，回退到正常解析并继续校验原域名证书。
        let resolved = match crate::dns::resolve(host, port, config.clone(), accept).await {
            Ok(resolved) => resolved,
            Err(_) => return Err(last),
        };
        if same_addresses(&resolved.0, &[pinned_address]) {
            return Err(last);
        }
        resolved
    } else {
        crate::dns::resolve(host, port, config.clone(), accept).await?
    };

    match connect_any(addresses.clone(), host, https, config.clone()).await {
        Ok(conn) => return Ok(conn),
        Err(error) => last = error,
    }
    if !domain_host || !retryable_connect_failure(last) {
        return Err(last);
    }
    if matches!(source, ResolveSource::Cached | ResolveSource::Doh) {
        crate::dns::invalidate(host);
    }
    if source == ResolveSource::Doh {
        return Err(last);
    }
    // 系统解析或旧缓存得到的地址连接失败时，用 DoH 重新解析同一域名再试一次。
    match crate::dns::resolve_doh(host, port, config.clone(), accept).await {
        Ok(refreshed) if !same_addresses(&refreshed, &addresses) => {
            match connect_any(refreshed, host, https, config.clone()).await {
                Ok(conn) => Ok(conn),
                Err(error) => {
                    crate::dns::invalidate(host);
                    Err(error)
                }
            }
        }
        Ok(_) => {
            crate::dns::invalidate(host);
            Err(last)
        }
        Err(_) => Err(last),
    }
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

    #[test]
    fn address_set_comparison_ignores_order() {
        let a = SocketAddr::new(IpAddr::V4(Ipv4Addr::new(1, 1, 1, 1)), 443);
        let b = SocketAddr::new(IpAddr::V6(Ipv6Addr::LOCALHOST), 443);
        assert!(same_addresses(&[a, b], &[b, a]));
        assert!(!same_addresses(&[a], &[a, b]));
        let c = SocketAddr::new(IpAddr::V4(Ipv4Addr::new(8, 8, 8, 8)), 443);
        assert!(!same_addresses(&[a], &[c]));
    }

    #[test]
    fn tls_errors_separate_certificate_failures_from_io_resets() {
        let cert = std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            rustls::Error::InvalidCertificate(rustls::CertificateError::UnknownIssuer),
        );
        assert!(matches!(classify_tls_error(&cert), Error::Tls));
        let reset = std::io::Error::new(std::io::ErrorKind::UnexpectedEof, "tls handshake eof");
        assert!(matches!(classify_tls_error(&reset), Error::Connection));
    }

    #[test]
    fn formats_ipv6_authority_with_brackets() {
        assert_eq!(format_authority("2001:db8::1", 443), "[2001:db8::1]:443");
        assert_eq!(format_authority("example.com", 443), "example.com:443");
    }
}
