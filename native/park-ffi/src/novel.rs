use crate::{offline::asset, ChapterKey, ProgressStore, StorageError};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{fs, io::ErrorKind};

#[derive(uniffi::Record)]
pub struct NovelDocument {
    pub title: String,
    pub text: String,
    pub notes: Vec<NovelNote>,
    pub translation: Vec<TranslatedPassage>,
}

#[derive(uniffi::Record)]
pub struct TranslatedPassage {
    pub start: i64,
    pub end: i64,
    pub translation: String,
}

#[derive(uniffi::Enum)]
pub enum NovelTextMode {
    Original,
    Translated,
    Bilingual,
}

#[derive(uniffi::Object)]
pub struct NovelPresentation(park_domain::NovelText);

#[uniffi::export]
impl NovelPresentation {
    #[uniffi::constructor]
    pub fn new(
        original: String,
        translation: Vec<TranslatedPassage>,
        mode: NovelTextMode,
    ) -> Result<Self, StorageError> {
        let mode = match mode {
            NovelTextMode::Original => park_domain::NovelMode::Original,
            NovelTextMode::Translated => park_domain::NovelMode::Translated,
            NovelTextMode::Bilingual => park_domain::NovelMode::Bilingual,
        };
        park_domain::NovelText::new(
            original,
            mode,
            translation
                .iter()
                .map(|t| (t.start, t.end, t.translation.as_str())),
        )
        .filter(|v| v.valid_offsets())
        .map(Self)
        .ok_or(StorageError::InvalidDownload)
    }
    pub fn text(&self) -> String {
        self.0.text.clone()
    }
    pub fn displayed(&self, offset: i32) -> i32 {
        self.0.displayed(offset.max(0) as usize) as i32
    }
    pub fn source(&self, offset: i32) -> i32 {
        self.0.source(offset.max(0) as usize) as i32
    }
}

#[derive(uniffi::Record, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelNote {
    pub id: String,
    pub uid: String,
    pub chapter_id: String,
    pub offset: i64,
    pub quote: String,
    pub note: String,
    pub time: i64,
}

#[derive(Deserialize)]
pub(crate) struct ChapterText {
    #[serde(default)]
    title: String,
    paragraphs: Vec<String>,
}

#[uniffi::export]
impl ProgressStore {
    pub fn novel_work_notes(
        &self,
        source: String,
        work_id: String,
    ) -> Result<Vec<NovelNote>, StorageError> {
        self.work_notes(&source, &work_id)
    }

    /// 用原时间戳保护多窗口编辑。更新只能改备注，删除只能命中原作品原章节。
    pub fn change_novel_note(
        &self,
        key: ChapterKey,
        entry: NovelNote,
        expected_time: Option<i64>,
        delete: bool,
    ) -> Result<(), StorageError> {
        let uid = format!("{}:{}", key.source, key.work_id);
        if entry.uid != uid
            || entry.chapter_id != key.chapter_id
            || entry.id.is_empty()
            || entry.offset < 0
            || entry.time.unsigned_abs() > 8_640_000_000_000_000
        {
            return Err(StorageError::InvalidProgress);
        }
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let db = self.lock()?;
        park_storage::recovery::recover(&self.root, &db, None)?;
        let mut rows = self.note_rows()?;
        let indices: Vec<usize> = rows
            .iter()
            .enumerate()
            .filter(|(_, r)| r["id"].as_str() == Some(&entry.id))
            .map(|(i, _)| i)
            .collect();
        match (indices.as_slice(), expected_time, delete) {
            ([], None, false) => {
                rows.push(serde_json::to_value(entry).map_err(|_| StorageError::InvalidProgress)?)
            }
            ([i], Some(time), _) => {
                let row = &mut rows[*i];
                if row["uid"].as_str() != Some(&uid)
                    || row["chapterId"].as_str() != Some(&key.chapter_id)
                    || row["time"].as_i64() != Some(time)
                {
                    return Err(StorageError::Conflict);
                }
                if delete {
                    rows.remove(*i);
                } else {
                    if entry.time <= time {
                        return Err(StorageError::Conflict);
                    }
                    row["note"] = entry.note.into();
                    row["time"] = entry.time.into();
                }
            }
            _ => return Err(StorageError::Conflict),
        }
        let mut temp =
            tempfile::NamedTempFile::new_in(&self.root).map_err(|_| StorageError::IoFailure)?;
        serde_json::to_writer(&mut temp, &rows).map_err(|_| StorageError::IoFailure)?;
        temp.as_file()
            .sync_all()
            .map_err(|_| StorageError::IoFailure)?;
        temp.persist(self.root.join("reading_notes.json"))
            .map_err(|_| StorageError::IoFailure)?;
        Ok(())
    }

    pub fn offline_novel(
        &self,
        key: ChapterKey,
        locale: String,
        engine: String,
    ) -> Result<NovelDocument, StorageError> {
        let directory = self.chapter_directory(&key, "novel")?;
        let file = fs::File::open(asset(&directory, "text.json")?)
            .map_err(|_| StorageError::UnavailableDownload)?;
        let chapter: ChapterText =
            serde_json::from_reader(file).map_err(|_| StorageError::InvalidDownload)?;
        self.novel_document(&key, chapter, &locale, &engine)
    }
}

impl ProgressStore {
    fn note_rows(&self) -> Result<Vec<serde_json::Value>, StorageError> {
        match fs::File::open(self.root.join("reading_notes.json")) {
            Ok(file) => serde_json::from_reader(file).map_err(|_| StorageError::IoFailure),
            Err(e) if e.kind() == ErrorKind::NotFound => Ok(Vec::new()),
            Err(_) => Err(StorageError::IoFailure),
        }
    }
    fn work_notes(&self, source: &str, work_id: &str) -> Result<Vec<NovelNote>, StorageError> {
        let uid = format!("{source}:{work_id}");
        let mut by_id = std::collections::BTreeMap::new();
        for note in self
            .note_rows()?
            .into_iter()
            .filter_map(|r| serde_json::from_value::<NovelNote>(r).ok())
        {
            if note.offset >= 0 && note.time.unsigned_abs() <= 8_640_000_000_000_000 {
                by_id.insert(note.id.clone(), note);
            }
        }
        let mut notes: Vec<_> = by_id.into_values().filter(|n| n.uid == uid).collect();
        notes.sort_by_key(|n| std::cmp::Reverse(n.time));
        Ok(notes)
    }

    pub(crate) fn novel_document(
        &self,
        key: &ChapterKey,
        chapter: ChapterText,
        locale: &str,
        engine: &str,
    ) -> Result<NovelDocument, StorageError> {
        let text = chapter
            .paragraphs
            .iter()
            .map(|p| p.trim())
            .filter(|p| !p.is_empty())
            .collect::<Vec<_>>()
            .join("\n\n");
        if text.is_empty() {
            return Err(StorageError::InvalidDownload);
        }
        let notes = self
            .work_notes(&key.source, &key.work_id)?
            .into_iter()
            .filter(|n| n.chapter_id == key.chapter_id)
            .collect();
        let cache = translation_cache_path(&self.root, &text, locale, engine)?;
        let mut translation = Vec::new();
        if let Ok(file) = fs::File::open(cache) {
            if let Ok(values) = serde_json::from_reader::<_, Vec<serde_json::Value>>(file) {
                let parts = park_domain::translation_segments(&text);
                if values.len() == parts.len() {
                    let mut start = 0;
                    for (part, value) in parts.into_iter().zip(values) {
                        let end = start + text[part.source].encode_utf16().count() as i64;
                        if let Some(translated) =
                            value.as_str().filter(|s| part.translate && !s.is_empty())
                        {
                            translation.push(TranslatedPassage {
                                start,
                                end,
                                translation: translated.to_owned(),
                            });
                        }
                        start = end;
                    }
                }
            }
        }
        Ok(NovelDocument {
            title: chapter.title,
            text,
            notes,
            translation,
        })
    }
}

fn translation_cache_path(
    root: &std::path::Path,
    text: &str,
    locale: &str,
    engine: &str,
) -> Result<std::path::PathBuf, StorageError> {
    let identity =
        serde_json::to_vec(&[text, locale, engine]).map_err(|_| StorageError::InvalidProgress)?;
    Ok(root.join(format!(
        "novel_translation_{:x}.json",
        Sha256::digest(identity)
    )))
}

#[derive(uniffi::Record)]
pub struct NovelTranslationRange {
    pub start: i32,
    pub end: i32,
}

#[uniffi::export]
pub fn novel_translation_ranges(text: String) -> Vec<NovelTranslationRange> {
    let mut offset = 0;
    park_domain::translation_segments(&text)
        .into_iter()
        .filter_map(|part| {
            let start = offset;
            offset += text[part.source].encode_utf16().count() as i32;
            part.translate
                .then_some(NovelTranslationRange { start, end: offset })
        })
        .collect()
}

#[uniffi::export]
impl ProgressStore {
    pub fn save_novel_translation(
        &self,
        text: String,
        locale: String,
        engine: String,
        passages: Vec<TranslatedPassage>,
    ) -> Result<(), StorageError> {
        let cache = translation_cache_path(&self.root, &text, &locale, &engine)?;
        let parts = park_domain::translation_segments(&text);
        let mut supplied: std::collections::BTreeMap<_, _> = passages
            .into_iter()
            .map(|p| ((p.start, p.end), p.translation))
            .collect();
        let _gate = park_storage::recovery::gate(&self.root, true)?;
        let mut values: Vec<Option<String>> = match fs::read(&cache) {
            Ok(bytes) => serde_json::from_slice(&bytes)
                .ok()
                .filter(|v: &Vec<Option<String>>| v.len() == parts.len())
                .unwrap_or_else(|| vec![None; parts.len()]),
            Err(e) if e.kind() == ErrorKind::NotFound => vec![None; parts.len()],
            Err(_) => return Err(StorageError::IoFailure),
        };
        let mut start = 0;
        for (part, value) in parts.into_iter().zip(&mut values) {
            let original = &text[part.source];
            let end = start + original.encode_utf16().count() as i64;
            if !part.translate {
                *value = Some(original.to_owned());
            } else if let Some(result) = supplied.remove(&(start, end)) {
                if result.is_empty() {
                    return Err(StorageError::InvalidProgress);
                }
                *value = Some(result);
            }
            start = end;
        }
        if !supplied.is_empty() {
            return Err(StorageError::InvalidProgress);
        }
        let mut temp =
            tempfile::NamedTempFile::new_in(&self.root).map_err(|_| StorageError::IoFailure)?;
        serde_json::to_writer(&mut temp, &values).map_err(|_| StorageError::IoFailure)?;
        temp.as_file()
            .sync_all()
            .map_err(|_| StorageError::IoFailure)?;
        temp.persist(cache).map_err(|_| StorageError::IoFailure)?;
        Ok(())
    }
}
