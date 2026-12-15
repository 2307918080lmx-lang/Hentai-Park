use super::*;
use crate::{ProgressStore, StorageError, TavernChat, TavernEntry};
use serde_json::Value;
use std::io::{Read, Seek, Write};

const LIMIT: usize = 12 * 1024 * 1024;
const CHARX_LIMIT: usize = 192 * 1024 * 1024;

fn charx_card(input: impl Read + Seek) -> Result<Vec<u8>> {
    let invalid = |_| SourceFailure::Unsupported;
    let mut archive = zip::ZipArchive::new(input).map_err(invalid)?;
    let entry = archive.by_name("card.json").map_err(invalid)?;
    if !entry.is_file() || entry.encrypted() {
        return Err(SourceFailure::Unsupported);
    }
    if entry.size() > LIMIT as u64 {
        return Err(SourceFailure::Limit);
    }
    let mut card = Vec::new();
    entry
        .take(LIMIT as u64 + 1)
        .read_to_end(&mut card)
        .map_err(|_| SourceFailure::Unsupported)?;
    if card.len() > LIMIT {
        return Err(SourceFailure::Limit);
    }
    Ok(card)
}

#[cfg(test)]
mod charx_tests {
    use super::*;
    use std::io::Cursor;
    use zip::write::SimpleFileOptions;

    #[test]
    fn reads_only_the_root_card() {
        let mut archive = zip::ZipWriter::new(Cursor::new(Vec::new()));
        archive
            .start_file("assets/card.json", SimpleFileOptions::default())
            .unwrap();
        archive.write_all(b"unrelated").unwrap();
        archive
            .start_file("card.json", SimpleFileOptions::default())
            .unwrap();
        let card = br#"{"data":{"name":"Demo"}}"#;
        archive.write_all(card).unwrap();
        let bytes = archive.finish().unwrap().into_inner();
        assert_eq!(charx_card(Cursor::new(&bytes)).unwrap(), card);
        let mut prefixed = vec![0xff, 0xd8, 0xff, 0xe0];
        prefixed.resize(302848, 0);
        prefixed.extend_from_slice(&bytes);
        assert_eq!(charx_card(Cursor::new(prefixed)).unwrap(), card);
        assert!(charx_card(Cursor::new(b"invalid")).is_err());
    }
}

#[derive(Object)]
pub struct SourceTavernResource {
    uid: String,
    item: Value,
    kind: String,
    format: String,
    card: Value,
    original: Vec<u8>,
    saved: bool,
}

#[derive(Object)]
pub struct TavernOriginal(tempfile::NamedTempFile);

#[uniffi::export]
impl TavernOriginal {
    pub fn path(&self) -> std::result::Result<String, StorageError> {
        self.0
            .path()
            .to_str()
            .map(str::to_owned)
            .ok_or(StorageError::IoFailure)
    }
}

impl SourceTavernResource {
    fn editor_seed(&self) -> park_storage::tavern::Asset {
        park_storage::tavern::Asset {
            kind: self.kind.clone(),
            format: self.format.clone(),
            card: self.card.to_string(),
            bytes: self.original.clone(),
        }
    }
}

#[uniffi::export]
impl SourceTavernResource {
    pub fn editor(
        &self,
        store: Arc<ProgressStore>,
        private: bool,
    ) -> std::result::Result<crate::TavernEditor, StorageError> {
        let db = store.lock()?;
        let r = park_storage::tavern::editor_from(
            &db,
            Some(&self.uid),
            &self.kind,
            private,
            Some(self.editor_seed()),
        )?;
        Ok(crate::TavernEditor {
            key: r.key,
            portrait: r.portrait,
            content: r.content,
            recovered: r.recovered,
        })
    }
    pub fn draft_portrait(
        &self,
        store: Arc<ProgressStore>,
        key: String,
        content: String,
        previous: Option<String>,
        previous_image: Option<String>,
        bytes: Vec<u8>,
    ) -> std::result::Result<(), StorageError> {
        let mut db = store.lock()?;
        Ok(park_storage::tavern::write_portrait_from(
            &mut db,
            Some(&self.uid),
            &key,
            &content,
            previous.as_deref(),
            previous_image.as_deref(),
            &bytes,
            Some(self.editor_seed()),
        )?)
    }
    pub fn save_edit(
        &self,
        store: Arc<ProgressStore>,
        key: String,
        content: String,
        private: bool,
        copy: bool,
        portrait: Option<Vec<u8>>,
    ) -> std::result::Result<String, StorageError> {
        use park_storage::tavern as cards;
        let mut db = store.lock()?;
        let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let now = crate::tavern::now()?;
        let exists = cards::saved_resource(&tx, &self.uid)?.is_some();
        cards::save_source_resource(
            &tx,
            &self.item,
            &self.kind,
            &self.format,
            &self.card,
            &self.original,
            now,
        )?;
        let write = if let Some(ref data) = portrait {
            cards::CardWrite::PrivatePortrait { image: data, copy }
        } else if copy {
            cards::CardWrite::Copy
        } else {
            cards::CardWrite::Update
        };
        let id = cards::save_card_in_transaction(
            &tx,
            Some(&self.uid),
            &self.kind,
            &key,
            &content,
            private,
            now,
            write,
        )?;
        if copy && !exists {
            tx.execute("DELETE FROM tavern_resources WHERE uid=?", [&self.uid])?;
        }
        tx.commit()?;
        Ok(id)
    }

    pub fn kind(&self) -> String {
        self.kind.clone()
    }
    pub fn format(&self) -> String {
        self.format.clone()
    }
    pub fn saved(&self) -> bool {
        self.saved
    }
    pub fn content(&self) -> String {
        self.card.to_string()
    }
    pub fn summary(&self) -> String {
        self.item.to_string()
    }
    pub fn save(&self, store: Arc<ProgressStore>) -> std::result::Result<String, StorageError> {
        let db = store.lock()?;
        Ok(park_storage::tavern::save_source_resource(
            &db,
            &self.item,
            &self.kind,
            &self.format,
            &self.card,
            &self.original,
            crate::tavern::now()?,
        )?)
    }
    pub fn import_related_book(
        &self,
        store: Arc<ProgressStore>,
        fallback_title: String,
    ) -> std::result::Result<String, StorageError> {
        let invalid = || StorageError::InvalidTavernResource;
        if self.kind != "character" {
            return Err(invalid());
        }
        let fields = self
            .card
            .get("data")
            .filter(|v| v.is_object())
            .unwrap_or(&self.card);
        let book = fields
            .get("character_book")
            .filter(|v| v.is_object())
            .ok_or_else(invalid)?;
        let has_entries = match &book["entries"] {
            Value::Array(entries) => entries.iter().any(Value::is_object),
            Value::Object(entries) => entries.values().any(Value::is_object),
            _ => false,
        };
        if !has_entries {
            return Err(invalid());
        }
        let source = self.item["source"].as_str().ok_or_else(invalid)?;
        let work = self.item["id"].as_str().ok_or_else(invalid)?;
        let title = book["name"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&fallback_title);
        let item = serde_json::json!({"id":format!("related-{source}-{work}-lorebook"),"source":"tavern-local",
            "title":title,"mediaKind":"tavern","tavernKind":"lorebook"});
        let bytes = serde_json::to_vec(book).map_err(|_| invalid())?;
        let mut db = store.lock()?;
        let tx = db.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
        let now = crate::tavern::now()?;
        park_storage::tavern::save_source_resource(
            &tx,
            &self.item,
            &self.kind,
            &self.format,
            &self.card,
            &self.original,
            now,
        )?;
        let uid = park_storage::tavern::save_source_resource(
            &tx, &item, "lorebook", "json", book, &bytes, now,
        )?;
        tx.commit()?;
        Ok(uid)
    }
    pub fn original_file(
        &self,
        directory: String,
    ) -> std::result::Result<Arc<TavernOriginal>, StorageError> {
        let mut file =
            tempfile::NamedTempFile::new_in(directory).map_err(|_| StorageError::IoFailure)?;
        file.write_all(&self.original)
            .map_err(|_| StorageError::IoFailure)?;
        Ok(Arc::new(TavernOriginal(file)))
    }
    pub fn sessions(
        &self,
        store: Arc<ProgressStore>,
    ) -> std::result::Result<Vec<TavernEntry>, StorageError> {
        let db = store.lock()?;
        Ok(park_storage::tavern::resource_sessions(&db, &self.uid)?
            .into_iter()
            .map(TavernEntry::from)
            .collect())
    }
    pub fn start_chat(
        &self,
        store: Arc<ProgressStore>,
        private: bool,
        greeting: u32,
    ) -> std::result::Result<Arc<TavernChat>, StorageError> {
        if self.kind != "character" {
            return Err(StorageError::InvalidTavernResource);
        }
        if private {
            return TavernChat::from_private_card(
                store,
                &self.uid,
                self.item["title"].as_str().unwrap_or(""),
                self.card.clone(),
                greeting as usize,
            );
        }
        let uid = self.save(store.clone())?;
        store.chat_with_greeting(uid, false, greeting as usize)
    }
}

#[uniffi::export]
impl SourceService {
    pub fn tavern_resource(
        &self,
        store: Arc<ProgressStore>,
        source: String,
        work: String,
        summary: String,
        request: Arc<Request>,
    ) -> Result<Arc<SourceTavernResource>> {
        if summary.len() > 1024 * 1024 || work.is_empty() {
            return Err(SourceFailure::Unsupported);
        }
        let mut item: Value =
            serde_json::from_str(&summary).map_err(|_| SourceFailure::Unsupported)?;
        if !item.is_object() {
            return Err(SourceFailure::Unsupported);
        }
        item["source"] = source.clone().into();
        item["id"] = work.clone().into();
        item["mediaKind"] = "tavern".into();
        let uid = format!("{source}:{work}");
        let saved = {
            let db = store.lock().map_err(|_| SourceFailure::Storage)?;
            park_storage::tavern::saved_resource(&db, &uid).map_err(|_| SourceFailure::Storage)?
        };
        if let Some(saved) = saved {
            let card = serde_json::from_str(&saved.card).map_err(|_| SourceFailure::Storage)?;
            if !park_domain::tavern::valid_content(&saved.kind, &card) || saved.bytes.len() > LIMIT
            {
                return Err(SourceFailure::Storage);
            }
            complete_item(&mut item, &card, &saved.kind);
            return Ok(Arc::new(SourceTavernResource {
                uid,
                item,
                kind: saved.kind,
                format: saved.format,
                card,
                original: saved.bytes,
                saved: true,
            }));
        }
        let (manifest, digest) = self
            .catalog
            .manifest_with_digest(&source, plugins::budget(&request))?;
        if manifest["type"] != "tavern" || manifest["capabilities"]["tavernAsset"] != true {
            return Err(SourceFailure::Unsupported);
        }
        let (_, raw) = self.catalog.invoke_installed(
            &source,
            "tavernAsset",
            &[work.into()],
            plugins::budget(&request),
            Some(&digest),
        )?;
        let raw = downloads::checked(raw)?;
        let kind = raw["kind"]
            .as_str()
            .filter(|v| matches!(*v, "character" | "lorebook"))
            .ok_or(SourceFailure::Unsupported)?;
        let format = raw["format"]
            .as_str()
            .filter(|v| matches!(*v, "png" | "json" | "charx"))
            .ok_or(SourceFailure::Unsupported)?;
        let original = if format == "json" {
            if !raw["data"].is_object() {
                return Err(SourceFailure::Unsupported);
            }
            serde_json::to_vec(&raw["data"]).map_err(|_| SourceFailure::Unsupported)?
        } else if kind == "character" {
            let address = manual_read::confirmation_page(&manifest, &raw["url"])
                .ok_or(SourceFailure::Unsupported)?;
            let domains = SourceService::declared_domains(&manifest);
            let session = self
                .routes
                .sessions
                .partition(&source, Purpose::Source)
                .map_err(|_| SourceFailure::Storage)?;
            let req = park_net::Request {
                url: address,
                method: "GET".parse().unwrap(),
                headers: Default::default(),
                body: None,
                connect_address: None,
                follow_redirects: true,
            };
            let failure = |e| match e {
                park_net::Error::Cancelled => SourceFailure::Cancelled,
                park_net::Error::Limit => SourceFailure::Limit,
                park_net::Error::Timeout => SourceFailure::Timeout,
                park_net::Error::FirewallBlocked => SourceFailure::FirewallBlocked,
                park_net::Error::ConfirmationRequired => SourceFailure::ConfirmationRequired,
                park_net::Error::Dns => SourceFailure::Dns,
                park_net::Error::Connection => SourceFailure::Connection,
                park_net::Error::Storage => SourceFailure::Storage,
                _ => SourceFailure::Unavailable,
            };
            if format == "charx" {
                // Large binary attachments remain on disk. Only card.json is inflated.
                std::fs::create_dir_all(&self.routes.cache).map_err(|_| SourceFailure::Storage)?;
                let mut file = tempfile::tempfile_in(&self.routes.cache)
                    .map_err(|_| SourceFailure::Storage)?;
                self.routes.runtime.block_on(async {
                    let mut response = self
                        .routes
                        .transport
                        .open(
                            &session,
                            &domains,
                            req,
                            Duration::from_secs(180),
                            &request.cancelled,
                        )
                        .await
                        .map_err(failure)?;
                    if !response.status.is_success() {
                        return Err(SourceFailure::Unavailable);
                    }
                    // Bound stalled reads separately from the overall transfer.
                    let deadline = std::time::Instant::now() + Duration::from_secs(600);
                    let mut size = 0;
                    while let Some(chunk) = response.next_chunk().await.map_err(failure)? {
                        if chunk.len() > CHARX_LIMIT - size {
                            return Err(SourceFailure::Limit);
                        }
                        file.write_all(&chunk).map_err(|_| SourceFailure::Storage)?;
                        size += chunk.len();
                        let remaining =
                            deadline.saturating_duration_since(std::time::Instant::now());
                        if remaining.is_zero() {
                            return Err(SourceFailure::Timeout);
                        }
                        response.idle_timeout(remaining.min(Duration::from_secs(45)));
                    }
                    Ok(())
                })?;
                file.rewind().map_err(|_| SourceFailure::Storage)?;
                charx_card(file)?
            } else {
                let reply = self
                    .routes
                    .runtime
                    .block_on(self.routes.transport.execute(
                        &session,
                        &domains,
                        req,
                        LIMIT,
                        Duration::from_secs(30),
                        &request.cancelled,
                    ))
                    .map_err(failure)?;
                if !reply.status.is_success() {
                    return Err(SourceFailure::Unavailable);
                }
                reply.body.to_vec()
            }
        } else {
            return Err(SourceFailure::Unsupported);
        };
        let format = if format == "charx" { "json" } else { format };
        let card = park_domain::tavern::parse_resource(kind, format, &original)
            .map_err(|_| SourceFailure::Unsupported)?;
        complete_item(&mut item, &card, kind);
        Ok(Arc::new(SourceTavernResource {
            uid,
            item,
            kind: kind.into(),
            format: format.into(),
            card,
            original,
            saved: false,
        }))
    }
}

fn complete_item(item: &mut Value, card: &Value, kind: &str) {
    item["tavernKind"] = kind.into();
    item["contentDomain"] = "tavern".into();
    if item["title"].as_str().unwrap_or("").is_empty() {
        item["title"] = card["data"]["name"]
            .as_str()
            .or_else(|| card["name"].as_str())
            .unwrap_or_else(|| item["id"].as_str().unwrap_or(""))
            .into();
    }
}
