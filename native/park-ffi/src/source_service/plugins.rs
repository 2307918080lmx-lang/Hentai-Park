use super::*;
use crate::recovery::{Browser, RecoveryBrowser};
use park_runtime::{release, PluginPreview};
use serde_json::{json, Value};
use std::{
    collections::{HashMap, HashSet},
    sync::LazyLock,
};

#[uniffi::export(callback_interface)]
pub trait BundledScripts: Send + Sync {
    fn asset(&self, name: String) -> Option<Vec<u8>>;
}
pub(super) static CONTRACT: LazyLock<Value> =
    LazyLock::new(|| serde_json::from_str(park_domain::PUBLIC_CONTRACT).expect("public contract"));
fn api() -> u64 {
    CONTRACT["sourceProtocol"]["apiVersion"].as_u64().unwrap()
}
pub(super) fn base() -> &'static str {
    CONTRACT["officialRepositories"]["base"].as_str().unwrap()
}
/// 账号改名前已发布的官方索引仍带旧地址；识别时兼容旧前缀，下载一律改用当前地址。
pub(super) fn official_rest(raw: &str) -> Option<&str> {
    raw.strip_prefix(base())
        .or_else(|| raw.strip_prefix(CONTRACT["officialRepositories"]["legacyBase"].as_str()?))
        .and_then(|s| s.strip_prefix('/'))
}
fn value<'a>(row: &'a Value, field: &str) -> Result<&'a str> {
    row[field].as_str().ok_or(SourceFailure::Unsupported)
}
// Metadata searches can aggregate several full catalogues in one invocation.
pub(super) fn browse_budget(method: &str, request: &Request) -> Invocation {
    if method == "metadataSearch" {
        Invocation::child(Duration::from_secs(75), &request.cancelled)
    } else {
        budget(request)
    }
}

pub(super) fn budget(request: &Request) -> Invocation {
    Invocation::child(Duration::from_secs(45), &request.cancelled)
}

#[derive(Object)]
pub struct PluginChange {
    old: Value,
    entry: Option<Value>,
}
#[derive(Object)]
pub struct PluginUpdates {
    items: Vec<Arc<PluginChange>>,
    incomplete: bool,
}
#[uniffi::export]
impl PluginUpdates {
    pub fn items(&self) -> Vec<Arc<PluginChange>> {
        self.items.clone()
    }
    pub fn incomplete(&self) -> bool {
        self.incomplete
    }
}
#[uniffi::export]
impl PluginChange {
    pub fn description(&self) -> String {
        json!({"existing":self.old,"entry":self.entry}).to_string()
    }
}
#[derive(Object)]
pub struct PluginOffer {
    preview: Option<PluginPreview>,
    removed: Option<Value>,
    origin: String,
}
#[uniffi::export]
impl PluginOffer {
    pub fn description(&self) -> String {
        match &self.preview {
            Some(p)=>json!({"manifest":p.manifest,"existing":p.existing,"url":p.url,"sha256":p.sha256,"origin":self.origin}).to_string(),
            None=>json!({"existing":self.removed,"withdrawn":true,"personal":self.origin=="url"}).to_string()
        }
    }
}

fn valid_entry(row: &Value, channel: &str) -> bool {
    let Some(key) = row["key"]
        .as_str()
        .filter(|s| park_storage::recovery::valid_key(s))
    else {
        return false;
    };
    let Some(raw) = row["url"].as_str() else {
        return false;
    };
    let Some(rest) = official_rest(raw) else {
        return false;
    };
    let Some((commit, path)) = rest.split_once('/') else {
        return false;
    };
    if commit.len() != 40
        || !commit.bytes().all(|b| b.is_ascii_hexdigit())
        || path != format!("assets/sources/{key}.js")
    {
        return false;
    }
    row["name"].as_str().is_some_and(|s| !s.trim().is_empty())
        && ["version", "minAppVersion"]
            .iter()
            .all(|k| row[k].as_str().is_some_and(|s| release(s).is_ok()))
        && row["apiVersion"].as_u64().is_some_and(|v| v > 0)
        && row["sha256"]
            .as_str()
            .is_some_and(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()))
        && ["rankingOnly", "reverseSearchOnly", "metadataOnly"]
            .iter()
            .all(|k| row.get(k).is_none_or(Value::is_boolean))
        && row["rankingOnly"] != true
        && (row["reverseSearchOnly"] == true) == (channel == "reverse-search")
        && (row["metadataOnly"] == true) == (channel == "metadata")
}
impl SourceService {
    fn repository_bytes(
        &self,
        address: &str,
        official: bool,
        request: &Request,
    ) -> Result<Vec<u8>> {
        self.repository_resource(address, official, request, 4 * 1024 * 1024)
    }

    pub(super) fn repository_resource(
        &self,
        address: &str,
        official: bool,
        request: &Request,
        limit: usize,
    ) -> Result<Vec<u8>> {
        let url = Url::parse(address).map_err(|_| SourceFailure::Unsupported)?;
        if !park_net::public_https(&url) {
            return Err(SourceFailure::Unsupported);
        }
        let domain = url.host_str().unwrap().to_owned();
        let session = self
            .routes
            .sessions
            .partition("_repository", Purpose::Repository)
            .map_err(|_| SourceFailure::Storage)?;
        let response = self
            .routes
            .runtime
            .block_on(self.routes.transport.execute(
                &session,
                &[domain],
                park_net::Request {
                    url: url.clone(),
                    method: "GET".parse().unwrap(),
                    headers: Default::default(),
                    body: None,
                    connect_address: None,
                    follow_redirects: !official,
                },
                limit,
                Duration::from_secs(30),
                &request.cancelled,
            ))
            .map_err(|e| {
                if e == park_net::Error::Cancelled {
                    SourceFailure::Cancelled
                } else {
                    SourceFailure::Unavailable
                }
            })?;
        if !response.status.is_success() || official && response.url != url {
            return Err(SourceFailure::Unavailable);
        }
        Ok(response.body.to_vec())
    }
}
#[uniffi::export]
impl SourceService {
    pub fn plugin_registry(&self, request: Arc<Request>) -> Result<String> {
        Ok(self.catalog.management(&budget(&request))?.to_string())
    }
    pub fn library_source_kinds(
        &self,
        keys: Vec<String>,
        request: Arc<Request>,
    ) -> Result<std::collections::HashMap<String, String>> {
        Ok(self.catalog.library_source_kinds(&keys, budget(&request))?)
    }
    pub fn plugin_manifest(&self, key: String, request: Arc<Request>) -> Result<String> {
        Ok(self
            .catalog
            .management_manifest(&key, budget(&request))?
            .to_string())
    }
    pub fn plugin_description(&self, key: String, request: Arc<Request>) -> Result<String> {
        let manifest = self.catalog.management_manifest(&key, budget(&request))?;
        Ok(
            serde_json::json!({"name":manifest["name"], "category":manifest["category"]})
                .to_string(),
        )
    }
    pub fn clear_site_cookies(
        &self,
        key: String,
        browser: Box<dyn RecoveryBrowser>,
        request: Arc<Request>,
    ) -> Result<()> {
        Ok(self
            .catalog
            .clear_site_cookies(&key, &Browser(browser.as_ref()), budget(&request))?)
    }
    pub fn move_plugin(
        &self,
        key: String,
        anchor: String,
        after: bool,
        request: Arc<Request>,
    ) -> Result<()> {
        Ok(self
            .catalog
            .move_site(&key, &anchor, after, &budget(&request))?)
    }
    pub fn reset_plugin_order(&self, bundled: Vec<String>, request: Arc<Request>) -> Result<()> {
        Ok(self.catalog.reset_order(&bundled, &budget(&request))?)
    }
    pub fn set_plugin_enabled(
        &self,
        key: String,
        enabled: bool,
        request: Arc<Request>,
    ) -> Result<()> {
        Ok(self.catalog.set_enabled(&key, enabled, &budget(&request))?)
    }
    pub fn edit_plugins(
        &self,
        keys: Vec<String>,
        action: String,
        category: Option<String>,
        request: Arc<Request>,
    ) -> Result<()> {
        if category.as_ref().is_some_and(|key| {
            !park_domain::settings::discovery_domains(&[], "all", "all").contains(key)
        }) {
            return Err(SourceFailure::Unsupported);
        }
        Ok(self
            .catalog
            .edit_sites(&keys, &action, category.as_deref(), &budget(&request))?)
    }
    pub fn plugin_repository(&self, address: String, request: Arc<Request>) -> Result<String> {
        let mut entries = self.repository_entries(&address, &request)?;
        let registry = self.catalog.management(&budget(&request))?;
        for entry in &mut entries {
            if let Some(old) = registry["sources"]
                .as_array()
                .unwrap()
                .iter()
                .find(|row| row["key"] == entry["key"] && can_link_repository(row, entry))
            {
                entry["linkVersion"] = old["version"].clone();
            }
        }
        Ok(Value::Array(entries).to_string())
    }

    pub fn link_plugin_repository(
        &self,
        address: String,
        keys: Vec<String>,
        request: Arc<Request>,
    ) -> Result<()> {
        let rows = self.repository_entries(&address, &request)?;
        let registry = self.catalog.management(&budget(&request))?;
        let mut expected = Vec::new();
        for key in keys {
            let old = registry["sources"]
                .as_array()
                .unwrap()
                .iter()
                .find(|row| row["key"] == key)
                .ok_or(SourceFailure::Unsupported)?;
            let mut candidates = rows.iter().filter(|row| row["key"] == key);
            let entry = candidates.next().ok_or(SourceFailure::Unsupported)?;
            if candidates.next().is_some() || !can_link_repository(old, entry) {
                return Err(SourceFailure::Unsupported);
            }
            expected.push(old.clone());
        }
        Ok(self
            .catalog
            .link_repository(&expected, &address, &budget(&request))?)
    }
}
impl SourceService {
    fn repository_entries(&self, address: &str, request: &Request) -> Result<Vec<Value>> {
        let base = Url::parse(address).map_err(|_| SourceFailure::Unsupported)?;
        let doc: Value = serde_json::from_slice(&self.repository_bytes(address, false, request)?)
            .map_err(|_| SourceFailure::Unsupported)?;
        let rows = doc
            .get("sources")
            .unwrap_or(&doc)
            .as_array()
            .filter(|rows| rows.len() <= 4096)
            .ok_or(SourceFailure::Unsupported)?;
        let mut result = Vec::with_capacity(rows.len());
        for row in rows {
            let path = row["url"]
                .as_str()
                .or_else(|| row["file"].as_str())
                .ok_or(SourceFailure::Unsupported)?;
            let url = base.join(path).map_err(|_| SourceFailure::Unsupported)?;
            if !park_net::public_https(&url) {
                return Err(SourceFailure::Unsupported);
            }
            if row.get("sha256").is_some()
                && !row["sha256"]
                    .as_str()
                    .is_some_and(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()))
            {
                return Err(SourceFailure::Unsupported);
            }
            result.push(json!({
                "name":row["name"].as_str().or(row["key"].as_str()).unwrap_or(path),
                "repositoryUrl":address, "url":url.as_str(), "sha256":row["sha256"],
                "key":row["key"], "version":row["version"], "apiVersion":row["apiVersion"],
                "minAppVersion":row["minAppVersion"]
            }));
        }
        Ok(result)
    }
}
#[uniffi::export]
impl SourceService {
    pub fn load_bundled_plugins(
        &self,
        index: String,
        assets: Box<dyn BundledScripts>,
        request: Arc<Request>,
    ) -> Result<()> {
        let list: Value = serde_json::from_str(&index).map_err(|_| SourceFailure::Unsupported)?;
        if list["apiVersion"] != api() {
            return Err(SourceFailure::Unsupported);
        }
        self.catalog
            .seed(&list, |name| assets.asset(name.into()), &budget(&request))?;
        Ok(())
    }
    pub fn preview_plugin_file(
        &self,
        bytes: Vec<u8>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        let p = self
            .catalog
            .preview(bytes, String::new(), None, api(), &app, budget(&request))?;
        Ok(Arc::new(PluginOffer {
            preview: Some(p),
            removed: None,
            origin: "url".into(),
        }))
    }
    pub fn preview_plugin_url(
        &self,
        url: String,
        expected_sha256: Option<String>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        self.preview_repository_plugin(url, expected_sha256, None, None, app, request)
    }
    pub fn preview_repository_plugin(
        &self,
        url: String,
        expected_sha256: Option<String>,
        repository_url: Option<String>,
        expected_key: Option<String>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        if let Some(address) = &repository_url {
            let base = Url::parse(address).map_err(|_| SourceFailure::Unsupported)?;
            if !park_net::public_https(&base) {
                return Err(SourceFailure::Unsupported);
            }
        }
        let bytes = self.repository_bytes(&url, false, &request)?;
        let mut p = self.catalog.preview(
            bytes,
            url,
            expected_sha256.as_deref(),
            api(),
            &app,
            budget(&request),
        )?;
        if expected_key.is_some_and(|key| p.manifest["key"] != key) {
            return Err(SourceFailure::Unsupported);
        }
        if let Some(old) = p.existing.as_ref().filter(|_| repository_url.is_some()) {
            if park_storage::plugins::is_official(old)
                || release(value(old, "version")?)? > release(value(&p.manifest, "version")?)?
            {
                return Err(SourceFailure::Unsupported);
            }
        }
        p.repository_url = repository_url;
        Ok(Arc::new(PluginOffer {
            preview: Some(p),
            removed: None,
            origin: "url".into(),
        }))
    }
    pub fn check_plugin_updates(&self, request: Arc<Request>) -> Result<Arc<PluginUpdates>> {
        let mut entries = HashMap::new();
        let mut seen = HashSet::new();
        let mut incomplete = false;
        for channel in CONTRACT["officialRepositories"]["channels"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(Value::as_str)
        {
            let bytes = match self.repository_bytes(
                &format!("{}/{channel}/index.json", base()),
                true,
                &request,
            ) {
                Ok(v) => v,
                Err(SourceFailure::Cancelled) => return Err(SourceFailure::Cancelled),
                Err(_) => {
                    incomplete = true;
                    continue;
                }
            };
            let index: Value = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
            let Some(rows) = index["sources"]
                .as_array()
                .filter(|_| index["apiVersion"] == api())
            else {
                incomplete = true;
                continue;
            };
            for row in rows {
                let key = row["key"].as_str().unwrap_or("");
                if !seen.insert(key.to_owned()) {
                    entries.remove(key);
                    incomplete = true;
                    continue;
                }
                if !valid_entry(row, channel) {
                    incomplete = true;
                    continue;
                }
                let mut row = row.clone();
                if let Some(rest) = row["url"].as_str().and_then(official_rest) {
                    row["url"] = json!(format!("{}/{rest}", base()));
                }
                entries.insert(key.to_owned(), row);
            }
        }
        let list = self.catalog.management(&budget(&request))?;
        let mut items = Vec::new();
        for old in list["sources"].as_array().unwrap() {
            if !park_storage::plugins::is_official(old) {
                continue;
            }
            let entry = entries.get(value(old, "key")?);
            match entry {
                Some(e)
                    if release(value(e, "version")?)?
                        > release(old["version"].as_str().unwrap_or("0.0.0"))? =>
                {
                    ()
                }
                None if !incomplete => (),
                _ => continue,
            }
            items.push(Arc::new(PluginChange {
                old: old.clone(),
                entry: entry.cloned(),
            }));
        }
        Ok(Arc::new(PluginUpdates { items, incomplete }))
    }
    pub fn check_all_plugin_updates(
        &self,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginUpdates>> {
        let official = self.check_plugin_updates(request.clone())?;
        let mut items = official.items();
        let mut incomplete = official.incomplete();
        let registry = self.catalog.management(&budget(&request))?;
        let mut repositories = HashMap::new();
        for old in registry["sources"].as_array().unwrap() {
            if park_storage::plugins::is_official(old)
                || old["url"].as_str().is_none_or(str::is_empty)
            {
                continue;
            }
            if request.cancelled.is_cancelled() {
                return Err(SourceFailure::Cancelled);
            }
            let result = if let Some(address) = old["repositoryUrl"].as_str() {
                let entries = repositories
                    .entry(address)
                    .or_insert_with(|| self.repository_entries(address, &request).ok());
                entries
                    .as_ref()
                    .ok_or(SourceFailure::Unavailable)
                    .and_then(|rows| repository_update(old, rows))
            } else {
                self.direct_update(old, &app, &request)
            };
            match result {
                Ok(Some(entry)) => items.push(Arc::new(PluginChange {
                    old: old.clone(),
                    entry: Some(entry),
                })),
                Ok(None) => (),
                Err(SourceFailure::Cancelled) => return Err(SourceFailure::Cancelled),
                Err(_) => incomplete = true,
            }
        }
        if request.cancelled.is_cancelled() {
            return Err(SourceFailure::Cancelled);
        }
        Ok(Arc::new(PluginUpdates { items, incomplete }))
    }
    pub fn preview_plugin_change(
        &self,
        change: Arc<PluginChange>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        let registry = self.catalog.management(&budget(&request))?;
        if !registry["sources"]
            .as_array()
            .unwrap()
            .contains(&change.old)
        {
            return Err(SourceFailure::Unavailable);
        }
        let Some(entry) = &change.entry else {
            return Ok(Arc::new(PluginOffer {
                preview: None,
                removed: Some(change.old.clone()),
                origin: "official".into(),
            }));
        };
        let url = value(entry, "url")?;
        let official = park_storage::plugins::is_official(&change.old);
        let mut p = self.catalog.preview(
            self.repository_bytes(url, official, &request)?,
            url.into(),
            entry["sha256"].as_str(),
            api(),
            &app,
            budget(&request),
        )?;
        if p.existing.as_ref() != Some(&change.old)
            || ["key", "version", "apiVersion", "minAppVersion"]
                .iter()
                .any(|k| !entry[k].is_null() && p.manifest[k] != entry[k])
        {
            return Err(SourceFailure::Unsupported);
        }
        p.repository_url = change.old["repositoryUrl"].as_str().map(str::to_owned);
        Ok(Arc::new(PluginOffer {
            preview: Some(p),
            removed: None,
            origin: if official { "official" } else { "url" }.into(),
        }))
    }
    pub fn preview_installed_plugin(
        &self,
        expected: String,
        action: String,
        bundled: Option<Vec<u8>>,
        app: String,
        request: Arc<Request>,
    ) -> Result<Arc<PluginOffer>> {
        let old: Value = serde_json::from_str(&expected).map_err(|_| SourceFailure::Unsupported)?;
        let key = value(&old, "key")?;
        let registry = self.catalog.management(&budget(&request))?;
        if !registry["sources"]
            .as_array()
            .is_some_and(|rows| rows.contains(&old))
        {
            return Err(SourceFailure::Unsupported);
        }
        let official = park_storage::plugins::is_official(&old);
        let (bytes, url, origin) = match action.as_str() {
            "uninstall" if !official => {
                return Ok(Arc::new(PluginOffer {
                    preview: None,
                    removed: Some(old),
                    origin: "url".into(),
                }))
            }
            "update" if !official => {
                let address = value(&old, "url")?;
                (
                    self.repository_bytes(address, false, &request)?,
                    address.to_owned(),
                    "url",
                )
            }
            "restore" if official => (
                bundled.ok_or(SourceFailure::Unsupported)?,
                String::new(),
                "builtin",
            ),
            _ => return Err(SourceFailure::Unsupported),
        };
        let mut preview = self
            .catalog
            .preview(bytes, url, None, api(), &app, budget(&request))?;
        if preview.manifest["key"] != key || preview.existing.as_ref() != Some(&old) {
            return Err(SourceFailure::Unsupported);
        }
        if !official {
            preview.repository_url = old["repositoryUrl"].as_str().map(str::to_owned);
        }
        Ok(Arc::new(PluginOffer {
            preview: Some(preview),
            removed: None,
            origin: origin.into(),
        }))
    }
    pub fn confirm_plugin(
        &self,
        offer: Arc<PluginOffer>,
        browser: Box<dyn RecoveryBrowser>,
        request: Arc<Request>,
    ) -> Result<()> {
        let bridge = Browser(browser.as_ref());
        if let Some(p) = &offer.preview {
            self.catalog
                .install(p, &offer.origin, Some(&bridge), budget(&request))?;
        } else if offer.origin == "url" {
            self.catalog.uninstall_personal(
                offer.removed.as_ref().ok_or(SourceFailure::Unsupported)?,
                Some(&bridge),
                budget(&request),
            )?;
        } else {
            self.catalog.withdraw(
                offer.removed.as_ref().ok_or(SourceFailure::Unsupported)?,
                Some(&bridge),
                budget(&request),
            )?;
        }
        Ok(())
    }
}

fn can_link_repository(old: &Value, entry: &Value) -> bool {
    fn github_repository(raw: &Value) -> Option<(String, String)> {
        let url = Url::parse(raw.as_str()?).ok()?;
        if !park_net::public_https(&url) || url.host_str()? != "raw.githubusercontent.com" {
            return None;
        }
        let mut segments = url.path_segments()?;
        let owner = segments.next()?.to_ascii_lowercase();
        let repo = segments.next()?.to_ascii_lowercase();
        if owner.is_empty() || repo.is_empty() || segments.count() < 2 {
            return None;
        }
        Some((owner, repo))
    }
    if park_storage::plugins::is_official(old)
        || !old["repositoryUrl"].is_null()
        || old["key"] != entry["key"]
    {
        return false;
    }
    let Some(repo) = github_repository(&old["url"]) else {
        return false;
    };
    let version = |row: &Value| row["version"].as_str().and_then(|s| release(s).ok());
    github_repository(&entry["repositoryUrl"]).as_ref() == Some(&repo)
        && github_repository(&entry["url"]).as_ref() == Some(&repo)
        && version(old)
            .zip(version(entry))
            .is_some_and(|(from, to)| to >= from)
}

fn repository_update(old: &Value, rows: &[Value]) -> Result<Option<Value>> {
    let mut candidates = rows.iter().filter(|row| row["key"] == old["key"]);
    let row = candidates.next().ok_or(SourceFailure::Unavailable)?;
    if candidates.next().is_some() {
        return Err(SourceFailure::Unsupported);
    }
    let newer = release(value(row, "version")?)? > release(value(old, "version")?)?;
    Ok(newer.then(|| row.clone()))
}

impl SourceService {
    // Existing direct URL installations have no index. Inspect the script before offering an update.
    fn direct_update(&self, old: &Value, app: &str, request: &Request) -> Result<Option<Value>> {
        let url = value(old, "url")?;
        let bytes = self.repository_bytes(url, false, request)?;
        let script = self
            .catalog
            .preview(bytes, url.into(), None, api(), app, budget(request))?;
        if script.existing.as_ref() != Some(old) {
            return Err(SourceFailure::Unsupported);
        }
        let mut entry = script.manifest;
        entry["url"] = json!(url);
        entry["sha256"] = json!(script.sha256);
        repository_update(old, &[entry])
    }
}
