use super::*;
use crate::PageImage;
use park_media::{ImagePool, RemoteImages};
use serde_json::{json, Value};

#[derive(uniffi::Enum)]
pub enum SitePreference {
    Like { enabled: bool },
    Favorite { enabled: bool },
    Rating { stars: f64 },
    FavoriteIn { folder: String },
}
fn valid_stars(n: f64) -> bool {
    n.is_finite() && (0.5..=5.0).contains(&n) && (2.0 * n).fract() == 0.0
}

#[derive(uniffi::Enum)]
pub enum BrowseMethod {
    Feed,
    Search,
    Detail,
    Related,
    Comments,
    Ranking,
    RankingOptions,
    MetadataSearch,
    MetadataDetail,
    MetadataMagnets,
    FilterOptions,
    SearchSuggestions,
    VoiceDirectory,
    ResolveContentLink,
    SearchLink,
    Thumbnails,
    Random,
    ResolveLink,
    SubscriptionTargets,
    SubscriptionResolve,
    SubscriptionNormalize,
    SubscriptionPosts,
    SubscriptionMedia,
    SubscriptionQuery,
    FavoriteFolders,
    Favorites,
}
impl BrowseMethod {
    pub(super) fn arguments(&self, raw: &str) -> Result<Vec<Value>> {
        let (_, minimum, maximum) = self.protocol();
        if raw.len() > 2 * 1024 * 1024 {
            return Err(SourceFailure::Unsupported);
        }
        let args: Vec<Value> = serde_json::from_str(raw).map_err(|_| SourceFailure::Unsupported)?;
        if !(minimum..=maximum).contains(&args.len()) {
            return Err(SourceFailure::Unsupported);
        }
        Ok(args)
    }

    fn protocol(&self) -> (&'static str, usize, usize) {
        match self {
            Self::Feed => ("feed", 2, 2),
            Self::FavoriteFolders => ("favoriteFolders", 0, 0),
            Self::Favorites => ("favorites", 1, 1),
            Self::SubscriptionTargets => ("subscription.targets", 1, 1),
            Self::SubscriptionResolve => ("subscription.resolve", 1, 1),
            Self::SubscriptionNormalize => ("updateSubscriptions.normalize", 2, 2),
            Self::SubscriptionPosts => ("subscription.posts", 2, 2),
            Self::SubscriptionMedia => ("subscription.media", 2, 2),
            Self::SubscriptionQuery => ("updateSubscriptions.query", 1, 1),
            Self::Search => ("search", 1, 1),
            Self::Detail => ("detail", 1, 2),
            Self::Related => ("related", 2, 2),
            Self::Comments => ("comments", 2, 2),
            Self::Ranking => ("ranking", 2, 2),
            Self::RankingOptions => ("rankingOptions", 1, 1),
            Self::MetadataSearch => ("metadataSearch", 1, 2),
            Self::MetadataMagnets => ("metadataMagnets", 1, 1),
            Self::MetadataDetail => ("metadataDetail", 1, 2),
            Self::FilterOptions => ("filterOptions", 1, 1),
            Self::SearchSuggestions => ("searchSuggestions", 1, 2),
            Self::VoiceDirectory => ("voiceDirectory", 3, 3),
            Self::ResolveContentLink => ("resolveContentLink", 1, 1),
            Self::SearchLink => ("searchLink", 2, 2),
            Self::Thumbnails => ("thumbnails", 2, 2),
            Self::Random => ("random", 1, 1),
            Self::ResolveLink => ("resolveLink", 1, 1),
        }
    }
}

#[derive(Object)]
pub struct SourceImages {
    loader: Arc<RemoteImages>,
    pool: Arc<ImagePool>,
    headers: Value,
    cache: PathBuf,
    source: String,
    cipher: Value,
    limit: u64,
}
#[uniffi::export]
impl SourceImages {
    pub fn load(&self, address: String, request: Arc<Request>) -> Result<Arc<PageImage>> {
        let disk = park_media::image_disk::ImageCacheEntry::new(
            &self.cache,
            &self.source,
            &address,
            &self.cipher,
            self.limit,
        );
        let ticket = self
            .loader
            .load_url(&address, self.headers.clone(), disk.clone())?;
        Ok(Arc::new(PageImage {
            asset: ticket.wait(|| request.cancelled.is_cancelled())?,
            disk: Some(disk),
            pool: self.pool.clone(),
            key: ticket.key().clone(),
        }))
    }
}

#[uniffi::export]
impl SourceService {
    pub fn site_interactions(
        &self,
        source: String,
        work: String,
        change: Option<SitePreference>,
        request: Arc<Request>,
    ) -> Result<String> {
        let call = plugins::budget(&request);
        let manifest = self.catalog.manifest(&source, call.clone())?;
        let capabilities = &manifest["capabilities"];
        if capabilities["interaction"] != true {
            return Err(SourceFailure::Unsupported);
        }
        let change = match change {
            Some(SitePreference::Like { enabled }) => json!({"type":"like","value":enabled}),
            Some(SitePreference::Favorite { enabled }) => {
                json!({"type":"favorite","value":enabled})
            }
            Some(SitePreference::FavoriteIn { folder })
                if capabilities["favoriteTarget"] == true
                    && !folder.trim().is_empty()
                    && folder.len() <= 512 =>
            {
                json!({"type":"favorite","value":true,"folder":folder})
            }
            Some(SitePreference::Rating { stars }) if valid_stars(stars) => {
                json!({"type":"rating","value":stars})
            }
            Some(_) => return Err(SourceFailure::Unsupported),
            None => json!({}),
        };
        let (_, raw) =
            self.catalog
                .invoke(&source, "interaction", &[work.into(), change.clone()], call)?;
        let data = downloads::checked(raw)?;
        let rows = data
            .as_array()
            .filter(|r| !r.is_empty() && r.len() <= 3)
            .ok_or(SourceFailure::Unsupported)?;
        let mut seen = std::collections::HashSet::new();
        let mut confirmed = change["type"].is_null();
        for row in rows {
            let kind = row["type"].as_str().ok_or(SourceFailure::Unsupported)?;
            let value = &row["value"];
            let valid = match kind {
                "like" | "favorite" => {
                    value.is_boolean() && row.get("canUnset").is_none_or(Value::is_boolean)
                }
                "rating" => {
                    row.get("value").is_some()
                        && (value.is_null() || value.as_f64().is_some_and(valid_stars))
                }
                _ => false,
            };
            if !valid || !seen.insert(kind) {
                return Err(SourceFailure::Unsupported);
            }
            if row["type"] == change["type"] {
                confirmed = if kind == "rating" {
                    value.as_f64() == change["value"].as_f64()
                } else {
                    *value == change["value"]
                        && (change["folder"].is_null() || row["folder"] == change["folder"])
                };
            }
        }
        if !confirmed {
            return Err(SourceFailure::Unavailable);
        }
        Ok(data.to_string())
    }
    pub fn discovery_sources(&self, request: Arc<Request>) -> Result<String> {
        let mut result = Vec::new();
        for entry in self.catalog.installed()? {
            let call = plugins::budget(&request);
            call.check()?;
            match self.catalog.manifest(&entry.key, call) {
                Ok(manifest) => {
                    let mut site = json!({
                        "key":entry.key, "name":manifest["name"], "category":entry.category_override.as_deref().or(manifest["category"].as_str()), "type":manifest["type"], "color":manifest["color"],
                        "lorebooks":manifest["feeds"].as_array().is_some_and(|feeds| feeds.iter().any(|f| f["key"]=="lorebooks")),
                        "feed":manifest["feeds"].as_array().is_some_and(|rows| !rows.is_empty()),
                        "entryFeed":manifest["feeds"].as_array().and_then(|feeds|
                            feeds.iter().find(|feed| feed["key"] == manifest["defaultFeed"]).or_else(|| feeds.first())),
                        "description":manifest["description"], "linkPatterns":manifest["linkPatterns"], "idPattern":manifest["idPattern"], "enabled":entry.enabled!=Some(false),
                        "rankFeed":manifest["feeds"].as_array().and_then(|feeds|
                            ["rank","toplist","popular"].iter().find_map(|needle| feeds.iter()
                                .filter_map(|feed| feed["key"].as_str())
                                .find(|key| key.to_ascii_lowercase().contains(needle)))),
                        "random":manifest["capabilities"]["random"],
                        "resolveLink":manifest["capabilities"]["resolveLink"],
                        "accountRequired":manifest["account"]["required"] == true || manifest["account"]["managedAccount"] == true,
                        "accountStatus":manifest["capabilities"]["status"],
                        "reverseOnly":manifest["reverseSearchOnly"],
                        "search":manifest["capabilities"]["search"],
                        "detail":manifest["capabilities"]["detail"],
                        "comments":manifest["capabilities"]["comments"],
                        "related":manifest["capabilities"]["related"],
                        "interaction":manifest["capabilities"]["interaction"],
                        "gameResources":manifest["category"]=="game" && manifest["capabilities"]["gameResources"]==true && manifest["capabilities"]["resolveGameResource"]==true,
                        "thumbnails":manifest["capabilities"]["thumbnails"],
                        "subscription":manifest["capabilities"]["subscription"],
                        "album":manifest["capabilities"]["album"]==true,
                        "subscriptionUpdates":manifest["capabilities"]["subscriptionUpdates"],
                        "nativeVideo":manifest["capabilities"]["videos"],
                        "metadataSearch":manifest["capabilities"]["metadataSearch"],
                        "metadataDetail":manifest["capabilities"]["metadataDetail"],
                        "metadataMagnets":manifest["capabilities"]["metadataMagnets"],
                        "searchSuggestions":manifest["capabilities"]["searchSuggestions"],
                        "rankings":manifest["capabilities"]["rankings"],
                        "rankingOnly":manifest["rankingOnly"],
                        "rankingCategories":manifest["rankings"].as_array().into_iter().flatten()
                            .filter_map(|board| board["category"].as_str()).collect::<Vec<_>>(),
                        "metadata":manifest["metadataOnly"], "reverse":manifest["capabilities"]["reverseSearch"],
                        "reverseCategory":manifest["reverseSearchCategory"]
                    });
                    for key in ["favorites", "favoriteFolders", "favoriteTarget"] {
                        site[key] = manifest["capabilities"][key].clone();
                    }
                    result.push(site);
                }
                Err(park_runtime::Error::Cancelled) => return Err(SourceFailure::Cancelled),
                Err(_) => result.push(json!({"key":entry.key,"unavailable":true})),
            }
        }
        Ok(Value::Array(result).to_string())
    }
    /// Only the opaque cache partition crosses the host boundary. Never persist
    /// account data, authentication cookies or proxy settings with a feed.
    pub fn home_feed_identity(
        &self,
        store: Arc<ProgressStore>,
        source: String,
        request: Arc<Request>,
    ) -> Result<Option<String>> {
        use sha2::{Digest, Sha256};
        let (manifest, digest) = self
            .catalog
            .manifest_with_digest(&source, plugins::budget(&request))?;
        // A matching local fingerprint cannot prove that a mandatory login
        // is still accepted. Let the normal feed request confirm access.
        if manifest["account"]["required"] == true || manifest["account"]["managedAccount"] == true
        {
            return Ok(None);
        }
        // account.status can itself require a network request. Include all
        // private plugin state for account sites, in addition to scoped cookies.
        let account =
            if manifest["account"].is_object() || manifest["capabilities"]["status"] == true {
                let state = park_runtime::SourceState::open(&store.root, &source)?;
                Some(state.snapshot()["data"].clone())
            } else {
                None
            };
        let entry = self
            .catalog
            .installed()?
            .into_iter()
            .find(|entry| entry.key == source)
            .ok_or(SourceFailure::Configuration)?;
        let context = self.context_hash(&store, &source, &manifest)?;
        let identity = json!([
            source,
            digest,
            entry.install_generation,
            entry.category_override,
            context,
            account
        ]);
        Ok(Some(format!("{:x}", Sha256::digest(identity.to_string()))))
    }
    pub fn source_manifest(&self, source: String, request: Arc<Request>) -> Result<String> {
        Ok(self
            .catalog
            .manifest(&source, plugins::budget(&request))?
            .to_string())
    }
    pub fn browse(
        &self,
        source: String,
        method: BrowseMethod,
        arguments: String,
        request: Arc<Request>,
    ) -> Result<BrowseResult> {
        let args = method.arguments(&arguments)?;
        let (method, _, _) = method.protocol();
        let trace = Arc::new(park_net::ReadScope::observe());
        let (manifest, response, digest) = self.catalog.invoke_identified(
            &source,
            method,
            &args,
            plugins::browse_budget(method, &request).with_read_scope(trace.clone()),
            None,
        )?;
        BrowseResult::from_response(
            &self.catalog,
            &source,
            method,
            &args,
            &trace,
            (manifest, response, digest),
        )
    }
    pub fn source_images(
        &self,
        source: String,
        store: Arc<crate::ProgressStore>,
        request: Arc<Request>,
    ) -> Result<Arc<SourceImages>> {
        let manifest = self.catalog.manifest(&source, plugins::budget(&request))?;
        let loader = self.remote_images(&source, &store, &manifest)?;
        Ok(Arc::new(SourceImages {
            loader,
            pool: store.images.clone(),
            headers: manifest["imageHeaders"].clone(),
            source,
            cache: self.routes.cache.clone(),
            cipher: manifest["imageDecrypt"].clone(),
            limit: store.image_cache_limit,
        }))
    }
}

/// Match declared work references without running a plugin or opening a network connection.
#[uniffi::export]
pub fn search_work_refs(
    catalog: String,
    query: String,
    domain: String,
    links_only: bool,
) -> Vec<WorkReference> {
    let text = query.trim();
    if text.is_empty() || text.len() > 32768 {
        return Vec::new();
    }
    let Ok(sites) = serde_json::from_str::<Vec<Value>>(&catalog) else {
        return Vec::new();
    };
    let mut links = Vec::new();
    let mut ids = Vec::new();
    let allow_id = !links_only && !text.contains(' ') && text.bytes().any(|b| b.is_ascii_digit());
    for site in sites
        .iter()
        .filter(|s| s["detail"] == true && s["enabled"] != false)
    {
        let Some(source) = site["key"].as_str() else {
            continue;
        };
        let mut found = Vec::new();
        for pattern in site["linkPatterns"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
        {
            let Ok(re) = regex::Regex::new(pattern) else {
                continue;
            };
            for captures in re.captures_iter(text).take(7) {
                if let Some(id) = captures.get(usize::from(captures.len() > 1)) {
                    found.push((captures.get(0).unwrap().start(), id.as_str().to_owned()));
                }
            }
        }
        found.sort_by_key(|(offset, _)| *offset);
        let mut seen = std::collections::HashSet::new();
        for (_, id) in found {
            if !id.is_empty() && seen.insert(id.clone()) {
                links.push(WorkReference {
                    source: source.to_owned(),
                    id,
                });
                if links.len() == 6 {
                    return links;
                }
            }
        }
        if allow_id && ids.len() < 6 && (domain.is_empty() || site["category"] == domain) {
            let Some(re) = site["idPattern"]
                .as_str()
                .and_then(|p| regex::Regex::new(p).ok())
            else {
                continue;
            };
            if let Some(c) = re.captures(text) {
                if let Some(first) = c.get(usize::from(c.len() > 1)) {
                    let id = match c.get(2) {
                        Some(second) => format!("{}/{}", first.as_str(), second.as_str()),
                        None => first.as_str().to_owned(),
                    };
                    ids.push(WorkReference {
                        source: source.to_owned(),
                        id,
                    });
                }
            }
        }
    }
    if links.is_empty() {
        ids
    } else {
        links
    }
}
#[derive(uniffi::Record)]
pub struct WorkReference {
    pub source: String,
    pub id: String,
}
