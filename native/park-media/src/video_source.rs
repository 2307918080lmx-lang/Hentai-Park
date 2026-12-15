use crate::{
    hls::{parse, MediaList, Playlist, MANIFEST_LIMIT},
    Error,
};
use base64::{engine::general_purpose::STANDARD, Engine};
use std::{collections::HashMap, sync::Arc};

use http::{HeaderMap, HeaderName, HeaderValue};
use park_net::public_https;
use serde_json::Value;
use url::Url;

pub(crate) struct PreparedPlaylist {
    pub url: Url,
    pub playlist: MediaList,
    pub keys: HashMap<Url, [u8; 16]>,
}
impl PreparedPlaylist {
    fn from_plugin(url: &Url, data: &Value) -> Result<Self, Error> {
        let text = data["manifest"].as_str().ok_or(Error::Unavailable)?;
        if text.len() > MANIFEST_LIMIT {
            return Err(Error::Limit);
        }
        let Playlist::Media(list) = parse(text.as_bytes(), url, false)? else {
            return Err(Error::Unavailable);
        };
        let supplied = data["keys"].as_object().ok_or(Error::Unavailable)?;
        if supplied.len() > 32 {
            return Err(Error::Limit);
        }
        let mut keys = HashMap::new();
        for (address, encoded) in supplied {
            let address = Url::parse(address).map_err(|_| Error::Unavailable)?;
            if !public_https(&address)
                || address == *url
                || !list
                    .initialization
                    .iter()
                    .chain(&list.segments)
                    .any(|s| s.encryption.as_ref().is_some_and(|key| key.url == address))
            {
                return Err(Error::Unavailable);
            }
            let text = encoded
                .as_str()
                .filter(|s| s.len() == 24)
                .ok_or(Error::Unavailable)?;
            let bytes = STANDARD.decode(text).map_err(|_| Error::Unavailable)?;
            keys.insert(address, bytes.try_into().map_err(|_| Error::Unavailable)?);
        }
        Ok(Self {
            url: url.clone(),
            playlist: list,
            keys,
        })
    }
}
#[derive(Clone)]
pub struct VideoSource {
    pub(crate) url: Url,
    pub(crate) headers: HeaderMap,
    pub(crate) domains: Vec<String>,
    pub(crate) origin_domains: Vec<String>,
    pub(crate) browser_origin: Option<Url>,
    pub(crate) session_scope: bool,
    pub label: String,
    pub(crate) prepared: Option<Arc<PreparedPlaylist>>,
    pub preferred: bool,
    pub hls: bool,
    pub quality: u32,
    pub format: String,
    pub(crate) selection_format: String,
    pub(crate) header_origin: url::Origin,
    pub(crate) audio: Option<Url>,
    pub(crate) fallback: std::collections::BTreeMap<String, Vec<String>>,
}
fn domains(value: &Value) -> Result<Vec<String>, Error> {
    if value.is_null() {
        return Ok(Vec::new());
    }
    value
        .as_array()
        .ok_or(Error::Unavailable)?
        .iter()
        .map(|v| {
            let d = v.as_str().ok_or(Error::Unavailable)?.to_ascii_lowercase();
            if !d.contains('.')
                || d.split('.').any(|s| s.is_empty())
                || d.bytes()
                    .any(|b| !b.is_ascii_alphanumeric() && !matches!(b, b'-' | b'_' | b'.'))
            {
                return Err(Error::Unavailable);
            }
            Ok(d)
        })
        .collect()
}
fn allowed(url: &Url, domains: &[String]) -> bool {
    url.host_str().is_some_and(|h| {
        domains
            .iter()
            .any(|d| h == d || h.ends_with(&format!(".{d}")))
    })
}
impl VideoSource {
    pub fn from_plugin(manifest: &Value, value: &Value) -> Result<Self, Error> {
        let grant = &manifest["media"];
        let mode = grant["mode"].as_str().ok_or(Error::Unavailable)?;
        if !matches!(mode, "native" | "browser") {
            return Err(Error::Unavailable);
        }
        let origin = Url::parse(grant["origin"].as_str().ok_or(Error::Unavailable)?)
            .map_err(|_| Error::Unavailable)?;
        let document = domains(&manifest["domains"])?;
        if !public_https(&origin) || origin.query().is_some() || !allowed(&origin, &document) {
            return Err(Error::Unavailable);
        }
        let domains_list = domains(&grant["domains"])?;
        let session_scope = grant["scope"] == "session";
        if !grant["scope"].is_null() && !session_scope {
            return Err(Error::Unavailable);
        }
        let url = Url::parse(value["url"].as_str().ok_or(Error::Unavailable)?)
            .map_err(|_| Error::Unavailable)?;
        if !public_https(&url) || (!session_scope && !allowed(&url, &domains_list)) {
            return Err(Error::Unavailable);
        }
        let hls = value["format"] == "hls" || url.path().to_ascii_lowercase().ends_with(".m3u8");
        if mode == "browser" && !hls {
            return Err(Error::Unavailable);
        }
        let browser_origin = (mode == "browser").then(|| origin.clone());
        if browser_origin.is_some() && !grant["referrerDomains"].is_null() {
            return Err(Error::Unavailable);
        }
        let mut fallback = std::collections::BTreeMap::new();
        if let Some(map) = value["fallbackHosts"].as_object() {
            if map.len() > 64 {
                return Err(Error::Limit);
            }
            for (from, hosts) in map {
                let names = domains(hosts)?;
                if names.len() > 16 {
                    return Err(Error::Limit);
                }
                for name in std::iter::once(from).chain(names.iter()) {
                    let candidate =
                        Url::parse(&format!("https://{name}")).map_err(|_| Error::Unavailable)?;
                    if candidate.host_str() != Some(name.as_str())
                        || !public_https(&candidate)
                        || (!session_scope && !allowed(&candidate, &domains_list))
                    {
                        return Err(Error::Unavailable);
                    }
                }
                fallback.insert(from.clone(), names);
            }
        }
        let mut refs = document.clone();
        refs.extend(domains(&grant["referrerDomains"])?);
        let mut headers = HeaderMap::new();
        if let Some(raw) = value["headers"].as_object() {
            for (key, value) in raw {
                let name =
                    HeaderName::from_bytes(key.as_bytes()).map_err(|_| Error::Unavailable)?;
                let val = value.as_str().ok_or(Error::Unavailable)?;
                if val.len() > 4096 {
                    return Err(Error::Unavailable);
                }
                match name.as_str() {
                    "referer" | "origin" => {
                        let uri = Url::parse(val).map_err(|_| Error::Unavailable)?;
                        if !public_https(&uri)
                            || !allowed(&uri, if name == "origin" { &document } else { &refs })
                            || (name == "origin" && val != uri.origin().ascii_serialization())
                        {
                            return Err(Error::Unavailable);
                        }
                    }
                    "accept" | "accept-language" => (),
                    custom
                        if browser_origin.is_none()
                            && session_scope
                            && custom.starts_with("x-")
                            && custom.len() <= 62
                            && grant["requestHeaders"][custom]["scope"] == "playback-origin" =>
                    {
                        ()
                    }
                    _ => return Err(Error::Unavailable),
                }
                headers.insert(
                    name,
                    HeaderValue::from_str(val).map_err(|_| Error::Unavailable)?,
                );
            }
        }
        if browser_origin.is_none() && !headers.contains_key(http::header::REFERER) {
            let default_referer = format!("{}/", origin.origin().ascii_serialization());
            headers.insert(
                http::header::REFERER,
                HeaderValue::from_str(&default_referer).map_err(|_| Error::Unavailable)?,
            );
        }
        let quality = match &value["quality"] {
            Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|n| n as i64)),
            Value::String(s) => s.parse::<i64>().ok(),
            _ => None,
        };
        let label = value["label"]
            .as_str()
            .filter(|label| !label.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| quality.map_or_else(|| "P".into(), |n| format!("{n}P")));
        // 下载身份保留插件声明的格式，传输使用推断后的规范格式。
        let selection_format = value["format"].as_str().unwrap_or_default().to_owned();
        let format = if selection_format.is_empty() {
            if hls {
                "hls".into()
            } else {
                "mp4".into()
            }
        } else {
            selection_format.to_ascii_lowercase()
        };
        Ok(Self {
            prepared: match value.get("hls").filter(|v| !v.is_null()) {
                Some(data) if hls => Some(Arc::new(PreparedPlaylist::from_plugin(&url, data)?)),
                Some(_) => return Err(Error::Unavailable),
                None => None,
            },
            header_origin: url.origin(),
            hls,
            audio: None,
            fallback,
            quality: quality.and_then(|n| n.try_into().ok()).unwrap_or(0),
            format,
            selection_format,
            url,
            headers,
            domains: domains_list,
            origin_domains: document,
            browser_origin,
            session_scope,
            label,
            preferred: value["preferred"] == true,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn accepts_browser_mode_for_hls_and_rejects_mp4_or_referrer_domains() {
        let hls_manifest = json!({
            "domains": ["missav.ai"],
            "media": {"mode": "browser", "scope": "session", "origin": "https://missav.ai"}
        });
        let parsed = VideoSource::from_plugin(
            &hls_manifest,
            &json!({"url": "https://surrit.com/abc/playlist.m3u8", "format": "hls", "preferred": true}),
        )
        .expect("browser HLS should parse");
        assert!(parsed.hls);
        assert!(parsed.session_scope);
        assert_eq!(
            parsed.browser_origin.as_ref().map(Url::as_str),
            Some("https://missav.ai/")
        );
        assert_eq!(parsed.origin_domains, vec!["missav.ai".to_owned()]);

        let mp4 = VideoSource::from_plugin(
            &hls_manifest,
            &json!({"url": "https://surrit.com/abc/video.mp4", "format": "mp4"}),
        );
        assert!(mp4.is_err(), "browser mode must reject MP4");

        let ref_manifest = json!({
            "domains": ["missav.ai"],
            "media": {"mode": "browser", "scope": "session", "origin": "https://missav.ai", "referrerDomains": ["ref.example"]}
        });
        assert!(VideoSource::from_plugin(
            &ref_manifest,
            &json!({"url": "https://surrit.com/abc/playlist.m3u8", "format": "hls"}),
        )
        .is_err());
    }

    #[test]
    fn native_mode_defaults_referer_from_media_origin_and_preserves_explicit_referer() {
        let manifest = json!({
            "domains": ["missav.ai"],
            "media": {"mode": "native", "scope": "session", "origin": "https://missav.ai"}
        });
        let defaulted = VideoSource::from_plugin(
            &manifest,
            &json!({"url": "https://surrit.com/abc/playlist.m3u8", "format": "hls"}),
        )
        .expect("native HLS should parse");
        assert_eq!(
            defaulted
                .headers
                .get(http::header::REFERER)
                .and_then(|v| v.to_str().ok()),
            Some("https://missav.ai/")
        );

        let explicit = VideoSource::from_plugin(
            &manifest,
            &json!({
                "url": "https://surrit.com/abc/playlist.m3u8",
                "format": "hls",
                "headers": {"Referer": "https://missav.ai/cn/demo-001"}
            }),
        )
        .expect("explicit referer should parse");
        assert_eq!(
            explicit
                .headers
                .get(http::header::REFERER)
                .and_then(|v| v.to_str().ok()),
            Some("https://missav.ai/cn/demo-001")
        );
    }
}
