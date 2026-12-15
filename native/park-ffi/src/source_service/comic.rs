use super::*;
use crate::{ChapterImages, ChapterKey, ProgressStore};
use park_media::{ImagePool, ImageTicket, Priority, RemoteImages, ResolvedImage, Route};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{fs::File, io::Read, path::Path};

pub(super) fn page_identity(page: &Value) -> String {
    let entry = page["cacheKey"]
        .as_str()
        .filter(|v| !v.is_empty())
        .map(|v| json!([v, &page["transform"]]))
        .unwrap_or_else(|| json!([&page["url"], &page["token"], &page["transform"]]));
    format!("{:x}", Sha256::digest(entry.to_string().as_bytes()))
}

pub(super) fn download_page_name(index: usize, page: &Value) -> String {
    let digest = page_identity(page);
    format!("{:04}-{digest}.img", index + 1)
}

pub(super) const MAX_PENDING_COMIC: u64 = 16 * 1024 * 1024;

pub(super) fn pending_comic(dir: &Path) -> Option<Value> {
    let file = crate::offline::asset(dir, "pending.json").ok()?;
    let file = File::open(file).ok()?;
    if file.metadata().ok()?.len() > MAX_PENDING_COMIC {
        return None;
    }
    let value: Value = serde_json::from_reader(file.take(MAX_PENDING_COMIC)).ok()?;
    let pages = value["pages"].as_array()?;
    if pages.is_empty() || pages.len() > 100_000 || pages.iter().any(|page| !page.is_object()) {
        return None;
    }
    Some(value)
}

pub(super) fn accepts_legacy_page(pending: &Value, index: usize) -> bool {
    pending.get("legacy").is_none() || pending["legacy"][index].as_bool() == Some(true)
}

pub(crate) struct RemoteChapter {
    pub(crate) pages: Vec<Value>,
    pub(crate) pool: Arc<ImagePool>,
    loader: Arc<RemoteImages>,
    catalog: Arc<SourceCatalog>,
    key: ChapterKey,
    digest: String,
    headers: Value,
}

impl RemoteChapter {
    pub(crate) fn ticket(
        &self,
        index: usize,
        strips: u32,
        crop: bool,
        priority: Priority,
    ) -> ImageTicket {
        let page = self.pages[index].clone();
        let host = page["url"]
            .as_str()
            .and_then(|s| Url::parse(s).ok())
            .and_then(|url| url.host_str().map(str::to_owned))
            .unwrap_or_else(|| self.key.source.clone());
        let stable = page_identity(&page);
        let key = self.key.clone();
        let headers = self.headers.clone();
        let catalog = self.catalog.clone();
        let digest = self.digest.clone();
        let browser_session = page["url"]
            .as_str()
            .and_then(|url| self.loader.browser_session_for(url));
        self.loader.load(&stable, strips, crop, Route { host, browser_session }, priority, move |retry, token| {
            if page["url"].as_str().is_some_and(|url| !url.is_empty()) {
                return ResolvedImage::from_page(&page, &[&headers, &page["headers"]]);
            }
            let chapter = (key.chapter_id != "_").then_some(&key.chapter_id);
            let args = json!({"id":key.work_id,"chapterId":chapter,"index":index,"token":page["token"],"retry":retry});
            let resolved = catalog.invoke_installed(&key.source, "resolveImage", &[args],
                Invocation::child(Duration::from_secs(45),token), Some(&digest))
                .map_err(SourceFailure::from)
                .and_then(|(_, reply)| downloads::checked(reply))
                .map_err(|failure| match failure {
                    SourceFailure::Cancelled => park_media::Error::Cancelled,
                    SourceFailure::ConfirmationRequired => park_media::Error::ConfirmationRequired,
                    SourceFailure::FirewallBlocked => park_media::Error::FirewallBlocked,
                    SourceFailure::Limit => park_media::Error::Limit,
                    SourceFailure::Storage => park_media::Error::Storage,
                    _ => park_media::Error::Unavailable,
                })?;
            ResolvedImage::from_page(&resolved, &[&headers, &page["headers"], &resolved["headers"]])
        })
    }
}

impl SourceService {
    pub(super) fn comic_pages(
        &self,
        store: &ProgressStore,
        key: ChapterKey,
        request: &Request,
    ) -> Result<RemoteChapter> {
        let chapter = (key.chapter_id != "_").then_some(&key.chapter_id);
        let (manifest, reply, digest) = self.catalog.invoke_identified(
            &key.source,
            "chapter",
            &[json!(key.work_id), json!(chapter)],
            Invocation::child(Duration::from_secs(60), &request.cancelled),
            None,
        )?;
        let mut result = downloads::checked(reply)?;
        let Some(Value::Array(pages)) = result.get_mut("pages").map(Value::take) else {
            return Err(SourceFailure::Unsupported);
        };
        if pages.is_empty() || pages.len() > 100_000 {
            return Err(SourceFailure::Unsupported);
        }
        self.remote_comic(store, key, pages, &manifest, digest)
    }

    fn remote_comic(
        &self,
        store: &ProgressStore,
        key: ChapterKey,
        pages: Vec<Value>,
        manifest: &Value,
        digest: String,
    ) -> Result<RemoteChapter> {
        let loader = self.remote_images(&key.source, store, manifest)?;
        Ok(RemoteChapter {
            pages,
            pool: store.images.clone(),
            loader,
            catalog: self.catalog.clone(),
            key,
            digest,
            headers: manifest["imageHeaders"].clone(),
        })
    }
}

#[uniffi::export]
impl SourceService {
    pub fn comic_chapter(
        &self,
        store: Arc<ProgressStore>,
        key: ChapterKey,
        request: Arc<Request>,
    ) -> Result<Arc<ChapterImages>> {
        request.check().map_err(|_| SourceFailure::Cancelled)?;
        if let Ok(dir) = store.comic_directory(&key) {
            if let Some(pending) = pending_comic(&dir) {
                return self.open_pending_comic(&store, key, dir, pending, &request);
            }
        }
        Ok(Arc::new(ChapterImages::remote(
            self.comic_pages(&store, key, &request)?,
        )))
    }
}

impl SourceService {
    fn open_pending_comic(
        &self,
        store: &ProgressStore,
        key: ChapterKey,
        dir: PathBuf,
        pending: Value,
        request: &Request,
    ) -> Result<Arc<ChapterImages>> {
        let pages = pending["pages"]
            .as_array()
            .ok_or(SourceFailure::Unsupported)?;
        let files = pages
            .iter()
            .enumerate()
            .map(|(index, page)| {
                let current = download_page_name(index, page);
                if accepts_legacy_page(&pending, index)
                    && crate::offline::asset(&dir, &current).is_err()
                {
                    return format!("{:04}.img", index + 1);
                }
                current
            })
            .collect();
        let remote = self
            .catalog
            .manifest_with_digest(
                &key.source,
                Invocation::child(Duration::from_secs(20), &request.cancelled),
            )
            .ok()
            .and_then(|(manifest, digest)| {
                self.remote_comic(store, key.clone(), pages.clone(), &manifest, digest)
                    .ok()
            });
        request.check().map_err(|_| SourceFailure::Cancelled)?;
        Ok(Arc::new(ChapterImages::partial(
            store,
            key.source,
            dir,
            self.routes.cache.clone(),
            pages,
            files,
            remote,
        )))
    }
}
