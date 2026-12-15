use super::*;
use crate::{PageImage, ProgressStore};
use base64::{engine::general_purpose::STANDARD, Engine};
use park_media::{ImageKey, PageFile, Priority, Route};
use serde_json::{json, Value};
use std::io::Write;

pub(super) fn media_chunk(part: &Value, remaining: u64) -> Result<Vec<u8>> {
    let encoded = part["base64"]
        .as_str()
        .filter(|s| s.len() <= 174764)
        .ok_or(SourceFailure::Unsupported)?;
    let bytes = STANDARD
        .decode(encoded)
        .map_err(|_| SourceFailure::Unsupported)?;
    if bytes.len() as u64 != remaining.min(131072) {
        return Err(SourceFailure::Unsupported);
    }
    Ok(bytes)
}

enum PostVideoInput {
    Playback(Arc<PlaybackSession>),
    File(tempfile::NamedTempFile),
}

#[derive(Object)]
pub struct PostVideo(PostVideoInput);

#[uniffi::export]
impl PostVideo {
    pub fn location(&self) -> Result<String> {
        match &self.0 {
            PostVideoInput::Playback(session) => Ok(session.local_url()),
            PostVideoInput::File(file) => Url::from_file_path(file.path())
                .map(String::from)
                .map_err(|_| SourceFailure::Storage),
        }
    }
}

impl Drop for PostVideo {
    fn drop(&mut self) {
        if let PostVideoInput::Playback(session) = &self.0 {
            session.revoke();
        }
    }
}

#[derive(Object)]
pub struct PostImage(tempfile::NamedTempFile);

#[uniffi::export]
impl PostImage {
    pub fn path(&self) -> Result<String> {
        self.0
            .path()
            .to_str()
            .map(str::to_owned)
            .ok_or(SourceFailure::Storage)
    }
}

impl SourceService {
    fn post_chunk_file(
        &self,
        source: &str,
        resource: &Value,
        request: &Request,
    ) -> Result<tempfile::NamedTempFile> {
        let size = resource["size"]
            .as_u64()
            .filter(|v| (1..=536870912).contains(v))
            .ok_or(SourceFailure::Unsupported)?;
        resource["cacheKey"]
            .as_str()
            .filter(|s| !s.is_empty() && s.len() <= 512)
            .ok_or(SourceFailure::Unsupported)?;
        let entry = self
            .catalog
            .installed()?
            .into_iter()
            .find(|s| s.key == source && s.enabled != Some(false))
            .ok_or(SourceFailure::Unavailable)?;
        let mut file = tempfile::NamedTempFile::new_in(&self.routes.cache)
            .map_err(|_| SourceFailure::Storage)?;
        let mut offset = 0;
        while offset < size {
            if request.cancelled.is_cancelled() {
                return Err(SourceFailure::Cancelled);
            }
            let (_, reply) = self.catalog.invoke_installed(
                source,
                "subscription.mediaChunk",
                &[resource.clone(), json!(offset)],
                plugins::budget(request),
                Some(&entry.sha256),
            )?;
            let bytes = media_chunk(&downloads::checked(reply)?, size - offset)?;
            file.write_all(&bytes).map_err(|_| SourceFailure::Storage)?;
            offset += bytes.len() as u64;
        }
        Ok(file)
    }
}

#[uniffi::export]
impl SourceService {
    pub fn post_image(
        &self,
        source: String,
        resource: String,
        request: Arc<Request>,
    ) -> Result<Arc<PostImage>> {
        if resource.len() > 2 * 1024 * 1024 {
            return Err(SourceFailure::Unsupported);
        }
        let manifest = self.catalog.manifest(&source, plugins::budget(&request))?;
        if manifest["capabilities"]["subscription"] != true
            && manifest["capabilities"]["album"] != true
        {
            return Err(SourceFailure::Unsupported);
        }
        let resource = serde_json::from_str(&resource).map_err(|_| SourceFailure::Unsupported)?;
        Ok(Arc::new(PostImage(
            self.post_chunk_file(&source, &resource, &request)?,
        )))
    }

    pub fn open_post_video(
        &self,
        source: String,
        work: String,
        episode: String,
        attachment: String,
        request: Arc<Request>,
    ) -> Result<Arc<PostVideo>> {
        if work.is_empty() || episode.is_empty() || attachment.len() > 2 * 1024 * 1024 {
            return Err(SourceFailure::Unsupported);
        }
        let attachment: Value =
            serde_json::from_str(&attachment).map_err(|_| SourceFailure::Unsupported)?;
        let manifest = self.catalog.manifest(&source, plugins::budget(&request))?;
        let post_media = (manifest["postShortVideos"] == true && manifest["category"] == "other")
            || manifest["capabilities"]["subscription"] == true
            || manifest["capabilities"]["album"] == true;
        if attachment["type"] != "video" || (!post_media && manifest["type"] != "article") {
            return Err(SourceFailure::Unsupported);
        }
        if let Some(resource) = attachment.get("resource").filter(|v| v.is_object()) {
            let file = self.post_chunk_file(&source, resource, &request)?;
            return Ok(Arc::new(PostVideo(PostVideoInput::File(file))));
        }
        let lines = if let Some(url) = attachment["url"].as_str().filter(|url| !url.is_empty()) {
            let entries = json!([{"url":url,"format":attachment["format"],"headers":attachment["headers"],
                                  "preferred":true}]);
            self.routes.lines(
                source,
                &manifest,
                &entries,
                false,
                Some((work, episode)),
                &request,
                None,
            )?
        } else if let Some(id) = attachment["episodeId"].as_str().filter(|id| !id.is_empty()) {
            self.video_lines(source, work, id.to_owned(), request.clone())?
        } else {
            return Err(SourceFailure::Unsupported);
        };
        let options = lines.options();
        let mut indexes: Vec<_> = (0..options.len()).collect();
        indexes.sort_by_key(|&i| !options[i].preferred);
        let mut last = SourceFailure::Unsupported;
        for index in indexes {
            match lines.play(index as i32, request.clone()) {
                Ok(session) => return Ok(Arc::new(PostVideo(PostVideoInput::Playback(session)))),
                Err(SourceFailure::Cancelled) => return Err(SourceFailure::Cancelled),
                Err(error) => last = error,
            }
        }
        Err(last)
    }
    pub fn album_preview(
        &self,
        source: String,
        resource: String,
        store: Arc<ProgressStore>,
        request: Arc<Request>,
    ) -> Result<Arc<PageImage>> {
        if resource.len() > 2 * 1024 * 1024 {
            return Err(SourceFailure::Unsupported);
        }
        let resource: Value =
            serde_json::from_str(&resource).map_err(|_| SourceFailure::Unsupported)?;
        let size = resource["size"]
            .as_u64()
            .filter(|n| (1..=2097152).contains(n))
            .ok_or(SourceFailure::Unsupported)?;
        let name = resource["cacheKey"]
            .as_str()
            .filter(|s| !s.is_empty() && s.len() <= 512)
            .ok_or(SourceFailure::Unsupported)?;
        let manifest = self.catalog.manifest(&source, plugins::budget(&request))?;
        if manifest["capabilities"]["album"] != true {
            return Err(SourceFailure::Unsupported);
        }
        let entry = self
            .catalog
            .installed()?
            .into_iter()
            .find(|s| s.key == source && s.enabled != Some(false))
            .ok_or(SourceFailure::Unavailable)?;
        let identity = json!([
            "album-preview",
            self.context_hash(&store, &source, &manifest)?,
            entry.sha256,
            entry.install_generation,
            name,
            size
        ])
        .to_string();
        let key = ImageKey {
            source: source.clone(),
            identity: identity.clone(),
            strips: 0,
            crop: false,
        };
        let cache = self.routes.cache.clone();
        let disk = park_media::image_disk::ImageCacheEntry::new(
            &cache,
            &source,
            &identity,
            &Value::Null,
            store.image_cache_limit,
        );
        let writer = disk.clone();
        let catalog = self.catalog.clone();
        let ticket = store.images.request(
            key.clone(),
            Route {
                host: source.clone(),
                browser_session: None,
            },
            Priority::Visible,
            move |token| {
                if let Some(image) = writer.read(&cache, token)? {
                    return Ok(image);
                }
                let mut bytes = Vec::with_capacity(size as usize);
                while (bytes.len() as u64) < size {
                    let offset = bytes.len() as u64;
                    if token.is_cancelled() {
                        return Err(park_media::Error::Cancelled);
                    }
                    let (_, reply) = catalog
                        .invoke_installed(
                            &source,
                            "subscription.mediaChunk",
                            &[resource.clone(), json!(offset)],
                            Invocation::child(Duration::from_secs(45), token),
                            Some(&entry.sha256),
                        )
                        .map_err(|_| park_media::Error::Unavailable)?;
                    let part =
                        downloads::checked(reply).map_err(|_| park_media::Error::Unavailable)?;
                    bytes.extend(
                        media_chunk(&part, size - offset)
                            .map_err(|_| park_media::Error::InvalidImage)?,
                    );
                }
                let mut file = tempfile::NamedTempFile::new_in(&cache)
                    .map_err(|_| park_media::Error::Storage)?;
                file.write_all(&bytes)
                    .map_err(|_| park_media::Error::Storage)?;
                let image =
                    park_media::prepare(PageFile::Temporary(file), 0, false, &cache, token)?;
                writer.store(&bytes, token);
                Ok(image)
            },
        );
        let asset = ticket.wait(|| request.cancelled.is_cancelled())?;
        Ok(Arc::new(PageImage {
            asset,
            disk: Some(disk),
            pool: store.images.clone(),
            key,
        }))
    }
}
