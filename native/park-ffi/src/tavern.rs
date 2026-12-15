use crate::{ProgressStore, StorageError};
use park_storage::tavern as store;
use std::time::{SystemTime, UNIX_EPOCH};

#[uniffi::export]
pub fn validate_tavern_portrait(image: Vec<u8>) -> Result<()> {
    park_domain::tavern::validate_portrait(&image).map_err(|_| StorageError::InvalidTavernResource)
}

#[uniffi::export]
pub fn review_tavern_proposal(
    kind: String,
    base: String,
    generated: String,
    omitted: Vec<String>,
) -> std::result::Result<String, StorageError> {
    let parse = |s: &str| serde_json::from_str(s).map_err(|_| StorageError::InvalidTavernResource);
    let incoming = generated
        .trim()
        .strip_prefix("```json")
        .or_else(|| generated.trim().strip_prefix("```"))
        .unwrap_or(generated.trim())
        .trim_end_matches("```")
        .trim();
    park_domain::tavern_proposal::review(&kind, parse(&base)?, &parse(incoming)?, &omitted)
        .map(|v| v.to_string())
        .map_err(|_| StorageError::InvalidTavernResource)
}

#[uniffi::export]
pub fn tavern_text_changes(
    current: String,
    prior: String,
) -> std::result::Result<String, StorageError> {
    use serde_json::{Map, Value};
    let parse = |raw: &str| -> std::result::Result<Map<String, Value>, StorageError> {
        let value: Value =
            serde_json::from_str(raw).map_err(|_| StorageError::InvalidTavernResource)?;
        value
            .get("data")
            .and_then(Value::as_object)
            .or_else(|| value.as_object())
            .cloned()
            .ok_or(StorageError::InvalidTavernResource)
    };
    let current = parse(&current)?;
    let prior = parse(&prior)?;
    let changed: Map<_, _> = current
        .keys()
        .chain(prior.keys())
        .filter(|key| current.get(*key) != prior.get(*key))
        .map(|key| (key.clone(), prior.get(key).cloned().unwrap_or(Value::Null)))
        .collect();
    serde_json::to_string_pretty(&changed).map_err(|_| StorageError::InvalidTavernResource)
}

/// 按路径编辑已选字段。宿主显示层不重新编码未知 JSON 数字或其他扩展。
#[uniffi::export]
pub fn edit_tavern_field(
    content: String,
    path: Vec<String>,
    value: String,
) -> std::result::Result<String, StorageError> {
    let replacement =
        serde_json::from_str(&value).map_err(|_| StorageError::InvalidTavernResource)?;
    mutate_field(&content, &path, Some(replacement))
}

#[uniffi::export]
pub fn remove_tavern_field(content: String, path: Vec<String>) -> Result<String> {
    mutate_field(&content, &path, None)
}

fn mutate_field(
    content: &str,
    path: &[String],
    replacement: Option<serde_json::Value>,
) -> Result<String> {
    use serde_json::Value;
    let error = || StorageError::InvalidTavernResource;
    let mut root: Value = serde_json::from_str(content).map_err(|_| error())?;
    let (key, parents) = path.split_last().ok_or_else(error)?;
    let mut target = &mut root;
    for part in parents {
        target = match target {
            Value::Object(o) => o.get_mut(part),
            Value::Array(a) => part.parse::<usize>().ok().and_then(|n| a.get_mut(n)),
            _ => None,
        }
        .ok_or_else(error)?;
    }
    match (target, replacement) {
        (Value::Object(o), Some(value)) => {
            o.insert(key.clone(), value);
        }
        (Value::Object(o), None) => {
            o.remove(key).ok_or_else(error)?;
        }
        (Value::Array(items), Some(value)) if key == "-" => items.push(value),
        (Value::Array(items), value) => {
            let index: usize = key.parse().map_err(|_| error())?;
            if index >= items.len() {
                return Err(error());
            }
            if let Some(value) = value {
                items[index] = value;
            } else {
                items.remove(index);
            }
        }
        _ => return Err(error()),
    }
    Ok(root.to_string())
}

#[uniffi::export]
pub fn import_tavern_entries(content: String, bytes: Vec<u8>) -> Result<String> {
    let mut book =
        serde_json::from_str(&content).map_err(|_| StorageError::InvalidTavernResource)?;
    park_domain::tavern::append_entries(&mut book, &bytes)
        .map_err(|_| StorageError::InvalidTavernResource)?;
    Ok(book.to_string())
}

impl From<store::Error> for StorageError {
    fn from(e: store::Error) -> Self {
        match e {
            store::Error::Database(db) => db.into(),
            store::Error::Missing => Self::MissingWork,
            store::Error::Conflict => Self::Conflict,
            store::Error::Invalid => Self::InvalidTavernResource,
        }
    }
}
type Result<T> = std::result::Result<T, StorageError>;
#[derive(uniffi::Record)]
pub struct TavernEntry {
    pub id: String,
    pub kind: String,
    pub title: String,
    pub pinned: bool,
    pub updated_ms: i64,
    pub search_terms: String,
    pub parent_id: Option<String>,
}
impl From<store::Entry> for TavernEntry {
    fn from(row: store::Entry) -> Self {
        Self {
            id: row.id,
            kind: row.kind,
            title: row.title,
            pinned: row.pinned,
            updated_ms: row.updated_ms,
            search_terms: row.search_terms,
            parent_id: row.parent_id,
        }
    }
}
#[derive(uniffi::Record)]
pub struct TavernEditor {
    pub portrait: Option<Vec<u8>>,
    pub key: String,
    pub content: String,
    pub recovered: bool,
}
#[derive(uniffi::Record)]
pub struct TavernTextRevision {
    pub saved_at: i64,
    pub content: String,
}

pub(crate) fn now() -> Result<i64> {
    Ok(SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| StorageError::IoFailure)?
        .as_millis() as i64)
}
#[uniffi::export]
impl ProgressStore {
    pub fn import_tavern_book(&self, bytes: Vec<u8>) -> Result<String> {
        if bytes.len() > 12 * 1024 * 1024 {
            return Err(StorageError::InvalidTavernResource);
        }
        let mut db = self.lock()?;
        Ok(store::import_card_kind(
            &mut db,
            &bytes,
            now()?,
            Some("lorebook"),
        )?)
    }

    pub fn import_tavern_file(&self, bytes: Vec<u8>) -> Result<()> {
        if bytes.is_empty() || bytes.len() > 32 * 1024 * 1024 {
            return Err(StorageError::InvalidTavernResource);
        }
        if let Ok(data) = serde_json::from_slice::<serde_json::Value>(&bytes) {
            if data["resources"].is_array() && data["sessions"].is_array() {
                let mut db = self.lock()?;
                let tx = db.transaction()?;
                park_storage::backup::merge_tavern(&tx, &data, &|| false)?;
                tx.commit()?;
                return Ok(());
            }
        }
        self.import_tavern_card(bytes).map(|_| ())
    }
    pub fn import_tavern_card(&self, bytes: Vec<u8>) -> Result<String> {
        let mut db = self.lock()?;
        Ok(store::import_card(&mut db, &bytes, now()?)?)
    }
    pub fn tavern_catalog(&self) -> Result<Vec<TavernEntry>> {
        let db = self.lock()?;
        Ok(store::catalog(&db)?
            .into_iter()
            .map(TavernEntry::from)
            .collect())
    }
    pub fn pin_tavern_resource(&self, uid: String, pinned: bool) -> Result<()> {
        let db = self.lock()?;
        Ok(store::pin_resource(&db, &uid, pinned)?)
    }

    pub fn delete_tavern_resource(&self, uid: String) -> Result<()> {
        let mut db = self.lock()?;
        Ok(store::delete_resource(&mut db, &uid)?)
    }

    pub fn tavern_editor(
        &self,
        uid: Option<String>,
        kind: String,
        private: bool,
    ) -> Result<TavernEditor> {
        let db = self.lock()?;
        let r = store::editor(&db, uid.as_deref(), &kind, private)?;
        Ok(TavernEditor {
            key: r.key,
            portrait: r.portrait,
            content: r.content,
            recovered: r.recovered,
        })
    }
    pub fn write_tavern_draft(
        &self,
        key: String,
        content: String,
        previous: Option<String>,
    ) -> Result<()> {
        let db = self.lock()?;
        Ok(store::write_draft(
            &db,
            &key,
            &content,
            previous.as_deref(),
        )?)
    }
    pub fn write_tavern_portrait(
        &self,
        uid: Option<String>,
        key: String,
        content: String,
        previous: Option<String>,
        previous_image: Option<String>,
        image: Vec<u8>,
    ) -> Result<()> {
        let mut db = self.lock()?;
        Ok(store::write_portrait(
            &mut db,
            uid.as_deref(),
            &key,
            &content,
            previous.as_deref(),
            previous_image.as_deref(),
            &image,
        )?)
    }

    pub fn save_private_tavern_portrait(
        &self,
        uid: Option<String>,
        key: String,
        content: String,
        image: Vec<u8>,
        copy: bool,
    ) -> Result<String> {
        let mut db = self.lock()?;
        Ok(store::save_card_as(
            &mut db,
            uid.as_deref(),
            "character",
            &key,
            &content,
            true,
            now()?,
            store::CardWrite::PrivatePortrait {
                image: &image,
                copy,
            },
        )?)
    }

    pub fn discard_tavern_draft(&self, key: String, expected: String) -> Result<()> {
        let db = self.lock()?;
        Ok(store::discard_draft(&db, &key, &expected)?)
    }

    pub fn tavern_text_revisions(&self, uid: String) -> Result<Vec<TavernTextRevision>> {
        let db = self.lock()?;
        Ok(store::text_revisions(&db, &uid)?
            .into_iter()
            .map(|(saved_at, content)| TavernTextRevision { saved_at, content })
            .collect())
    }

    pub fn copy_tavern_card(
        &self,
        uid: String,
        kind: String,
        key: String,
        content: String,
        private: bool,
    ) -> Result<String> {
        let mut db = self.lock()?;
        Ok(store::save_card_as(
            &mut db,
            Some(&uid),
            &kind,
            &key,
            &content,
            private,
            now()?,
            store::CardWrite::Copy,
        )?)
    }

    pub fn restore_tavern_card(
        &self,
        uid: String,
        kind: String,
        key: String,
        content: String,
        previous: String,
    ) -> Result<String> {
        let mut db = self.lock()?;
        Ok(store::save_card_as(
            &mut db,
            Some(&uid),
            &kind,
            &key,
            &content,
            false,
            now()?,
            store::CardWrite::Restore {
                previous: &previous,
            },
        )?)
    }

    pub fn save_tavern_card(
        &self,
        uid: Option<String>,
        kind: String,
        key: String,
        content: String,
        private: bool,
    ) -> Result<String> {
        let mut db = self.lock()?;
        Ok(store::save_card(
            &mut db,
            uid.as_deref(),
            &kind,
            &key,
            &content,
            private,
            now()?,
        )?)
    }
    pub fn delete_tavern_session(&self, id: String) -> Result<()> {
        let mut db = self.lock()?;
        Ok(store::delete_session(&mut db, &id)?)
    }
}
