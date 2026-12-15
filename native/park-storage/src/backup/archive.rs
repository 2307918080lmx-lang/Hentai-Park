use super::{encode, object, read_json, Error, Result, Scope};
use crate::recovery;
use flate2::read::MultiGzDecoder;
use rusqlite::Connection;
use serde::Deserialize;
use serde_json::Value;
use std::{
    fs,
    io::{self, BufReader},
    path::{Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};

pub(super) fn now_ms() -> Result<i64> {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| Error::Invalid)?
        .as_millis()
        .try_into()
        .map_err(|_| Error::Invalid)
}

pub(super) fn ready(root: &Path) -> Result<()> {
    if root.join("backup_restore.json").try_exists()?
        || crate::plugins::pending(root).map_err(|_| Error::Invalid)?
    {
        return Err(Error::Invalid);
    }
    Ok(())
}
fn store_json(root: &Path, name: &str, value: &Value) -> Result<()> {
    recovery::atomic(root, name, &serde_json::to_vec(value)?)
        .and_then(|_| recovery::sync_directory(root))
        .map_err(|_| io::Error::other("backup_write"))?;
    Ok(())
}
/// 调用方持有恢复独占锁，逐键合并构成同一份配置的所有写入。
pub fn set_preferences(
    root: &Path,
    values: impl IntoIterator<Item = (String, Value)>,
) -> Result<()> {
    ready(root)?;
    let mut current = object(read_json(&root.join("settings.json"))?)?;
    current.extend(values);
    store_json(root, "settings.json", &current.into())
}

pub enum HistoryEdit<'a> {
    Read,
    Remember(&'a str),
    Remove(&'a str),
    Clear,
}

/// 同一把恢复锁覆盖桶的读取和写回，保留其他站点、分类和应用偏好。
pub fn search_history(root: &Path, scope: &[String], edit: HistoryEdit<'_>) -> Result<Vec<String>> {
    match scope {
        [all] if all == "all" => {}
        [kind, id] if matches!(kind.as_str(), "source" | "domain") && !id.is_empty() => {}
        _ => return Err(Error::Invalid),
    }
    ready(root)?;
    let file = root.join("settings.json");
    let mut settings = object(read_json(&file)?)?;
    let private = settings.get("incognito").and_then(Value::as_bool) == Some(true);
    // 旧格式和分区历史可能同时存在。拒绝损坏的数据，保留原文件供恢复。
    for key in ["searchHistory", "searchHistories"] {
        if settings
            .get(key)
            .is_some_and(|value| !park_domain::settings::valid(key, value))
        {
            return Err(Error::Invalid);
        }
    }
    park_domain::settings::normalize_search_history(&mut settings);
    let key = serde_json::to_string(scope)?;
    let mut buckets = object(settings.get("searchHistories").cloned())?;
    let mut entries: Vec<String> = match buckets.get(&key) {
        Some(value) => serde_json::from_value(value.clone())?,
        None => Vec::new(),
    };
    let original = entries.clone();
    match edit {
        HistoryEdit::Read => return Ok(entries),
        HistoryEdit::Remember(term) if !private && !term.trim().is_empty() => {
            let term = term.trim();
            entries.retain(|word| word != term);
            entries.insert(0, term.to_owned());
            entries.truncate(30);
        }
        HistoryEdit::Remember(_) => return Ok(entries),
        HistoryEdit::Remove(term) => entries.retain(|word| word != term),
        HistoryEdit::Clear => entries.clear(),
    }
    if entries != original {
        if entries.is_empty() {
            buckets.remove(&key);
        } else {
            buckets.insert(key, serde_json::to_value(&entries)?);
        }
        settings.insert("searchHistories".into(), Value::Object(buckets));
        store_json(root, "settings.json", &Value::Object(settings))?;
    }
    Ok(entries)
}

pub fn add_blocked_tag(root: &Path, tag: String) -> Result<Vec<String>> {
    set_membership(root, "blockedTags", tag, true)
}

pub fn remember_game_reply(root: &Path, source: String) -> Result<()> {
    if source.is_empty() {
        return Err(Error::Invalid);
    }
    set_membership(root, "replyWithoutAsking", source, true)?;
    Ok(())
}

pub fn ignore_dictionary_reminder(root: &Path, source: String) -> Result<()> {
    if source.is_empty() {
        return Err(Error::Invalid);
    }
    set_membership(root, "tagDownloadIgnoredSources", source, true)?;
    Ok(())
}

pub fn set_home_membership(
    root: &Path,
    name: &str,
    entry: String,
    enabled: bool,
) -> Result<Vec<String>> {
    if !matches!(name, "homeHiddenSources" | "homeExpandedDomains") || entry.is_empty() {
        return Err(Error::Invalid);
    }
    set_membership(root, name, entry, enabled)
}

/// Edit one rule under the caller's recovery gate. A stale undo must not overwrite a newer rule.
pub fn update_work_block(
    root: &Path,
    uid: &str,
    expected: Option<&str>,
    title: Option<&str>,
) -> Result<()> {
    ready(root)?;
    let mut current = object(read_json(&root.join("settings.json"))?)?;
    let rules = current
        .entry("blockedWorks")
        .or_insert_with(|| serde_json::json!({}));
    if !park_domain::settings::valid("blockedWorks", rules) {
        return Err(Error::Invalid);
    }
    let entries = rules.as_object_mut().ok_or(Error::Invalid)?;
    if entries.get(uid).and_then(|v| v.as_str()) != expected {
        return Err(Error::Invalid);
    }
    match title {
        Some(value) => {
            entries.insert(uid.to_owned(), value.into());
        }
        None => {
            entries.remove(uid);
        }
    }
    if !park_domain::settings::valid("blockedWorks", rules) {
        return Err(Error::Invalid);
    }
    store_json(root, "settings.json", &current.into())
}

pub fn block_library_item(
    root: &Path,
    source: &str,
    work: &str,
    title: &str,
    author: Option<&str>,
) -> Result<()> {
    if source.is_empty() || work.is_empty() {
        return Err(Error::Invalid);
    }
    ready(root)?;
    let mut current = object(read_json(&root.join("settings.json"))?)?;
    let uid = format!("{source}:{work}");
    let field = if author.is_some() {
        "blockedAuthors"
    } else {
        "blockedWorks"
    };
    let rules = current
        .entry(field)
        .or_insert_with(|| serde_json::json!({}));
    if !park_domain::settings::valid(field, rules) {
        return Err(Error::Invalid);
    }
    let entries = rules.as_object_mut().ok_or(Error::Invalid)?;
    if let Some(name) = author {
        let name = name.trim();
        if name.is_empty() {
            return Err(Error::Invalid);
        }
        let rule = entries
            .entry(format!("{source}:{}", name.to_lowercase()))
            .or_insert_with(|| serde_json::json!({"name":name,"works":[]}));
        let works = rule["works"].as_array_mut().ok_or(Error::Invalid)?;
        if !works.iter().any(|value| value.as_str() == Some(&uid)) {
            works.push(uid.into());
        }
    } else {
        entries.insert(uid, title.into());
    }
    store_json(root, "settings.json", &current.into())
}

fn set_membership(root: &Path, name: &str, entry: String, enabled: bool) -> Result<Vec<String>> {
    ready(root)?;
    let mut settings = object(read_json(&root.join("settings.json"))?)?;
    let mut entries: Vec<String> = match settings.get(name) {
        None => Vec::new(),
        Some(value) => serde_json::from_value(value.clone())?,
    };
    if entries.contains(&entry) != enabled {
        if enabled {
            entries.push(entry);
        } else {
            entries.retain(|value| value != &entry);
        }
        let value = serde_json::to_value(&entries)?;
        if !park_domain::settings::valid(name, &value) {
            return Err(Error::Invalid);
        }
        settings.insert(name.into(), value);
        store_json(root, "settings.json", &settings.into())?;
    }
    Ok(entries)
}

pub(super) fn persist(
    dir: &Path,
    timestamp: &str,
    write: impl FnOnce(&mut fs::File) -> Result<()>,
    cancelled: &impl Fn() -> bool,
) -> Result<String> {
    if timestamp.len() != 15
        || !timestamp.bytes().enumerate().all(|(i, b)| {
            if i == 8 {
                b == b'_'
            } else {
                b.is_ascii_digit()
            }
        })
    {
        return Err(Error::Invalid);
    }
    fs::create_dir_all(dir)?;
    let mut temp = tempfile::NamedTempFile::new_in(dir)?;
    write(temp.as_file_mut())?;
    temp.as_file().sync_all()?;
    for counter in 1u32.. {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        let suffix = if counter == 1 {
            String::new()
        } else {
            format!("_{counter:06}")
        };
        let name = format!("hentaipark_{timestamp}{suffix}.parkbak");
        match temp.persist_noclobber(dir.join(&name)) {
            Ok(_) => {
                recovery::sync_directory(dir).map_err(|_| io::Error::other("backup_sync"))?;
                return Ok(name);
            }
            Err(e) if e.error.kind() == io::ErrorKind::AlreadyExists => temp = e.file,
            Err(e) => return Err(e.error.into()),
        }
    }
    Err(Error::Invalid)
}

pub fn save(
    db: &Connection,
    root: &Path,
    dir: &Path,
    timestamp: &str,
    scope: Scope,
    library: bool,
    settings: bool,
    sources: bool,
    password: Option<&str>,
    cancelled: impl Fn() -> bool,
) -> Result<String> {
    ready(root)?;
    persist(
        dir,
        timestamp,
        |out| {
            super::envelope::write(out, scope, password, |writer| {
                if cancelled() {
                    return Err(Error::Cancelled);
                }
                encode::write_at(
                    db,
                    root,
                    writer,
                    scope,
                    library,
                    settings,
                    sources,
                    now_ms()? as u128,
                    &cancelled,
                )
            })
        },
        &cancelled,
    )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Header {
    format: String,
    version: u64,
    origin: String,
    created_at: i64,
}

fn automatic_files(dir: &Path, cancelled: &impl Fn() -> bool) -> Result<Vec<(i64, PathBuf)>> {
    let mut files = Vec::new();
    for entry in fs::read_dir(dir)? {
        if cancelled() {
            return Err(Error::Cancelled);
        }
        let entry = entry?;
        let p = entry.path();
        if !entry.file_type()?.is_file()
            || p.extension().and_then(|v| v.to_str()) != Some("parkbak")
        {
            continue;
        }
        // 读到 gzip 尾部并验证 CRC，未知版本和损坏文件全部保留。
        let input = match super::envelope::open(&p, None, cancelled) {
            Ok(reader) => reader,
            Err(Error::Invalid) => continue,
            Err(error) => return Err(error),
        };
        let stream = BufReader::new(MultiGzDecoder::new(input));
        if let Ok(h) = serde_json::from_reader::<_, Header>(stream) {
            if h.format == "parkbak" && h.version == 1 && h.origin == "automatic" {
                files.push((h.created_at, p));
            }
        }
    }
    files.sort_unstable_by(|a, b| b.cmp(a));
    Ok(files)
}

pub fn automatic_if_due(
    db: &Connection,
    root: &Path,
    dir: &Path,
    timestamp: &str,
    cancelled: impl Fn() -> bool,
) -> Result<Option<String>> {
    automatic_with_snapshot(db, root, dir, timestamp, || Ok(None), cancelled)
}

pub(super) fn automatic_with_snapshot(
    db: &Connection,
    root: &Path,
    dir: &Path,
    timestamp: &str,
    sources: impl FnOnce() -> Result<Option<Value>>,
    cancelled: impl Fn() -> bool,
) -> Result<Option<String>> {
    ready(root)?;
    let mut settings = object(read_json(&root.join("settings.json"))?)?;
    let int = |key: &str, fallback: i64| {
        settings
            .get(key)
            .and_then(Value::as_i64)
            .unwrap_or(fallback)
    };
    let hours = int("autoBackupHours", 24);
    let previous = int("lastAutoBackup", 0);
    let keep = int("autoBackupKeep", 3).clamp(1, 50) as usize;
    let now = now_ms()?;
    if hours <= 0
        || previous > 0 && previous <= now && now - previous < hours.saturating_mul(3_600_000)
    {
        return Ok(None);
    }
    fs::create_dir_all(dir)?;
    let pending = "auto_backup_pending.json";
    let interrupted = read_json(&root.join(pending))?.and_then(|v| v.as_i64());
    let mut files = automatic_files(dir, &cancelled)?;
    // 仅承接本机已登记的写入。归档、保留数清理、时间戳三个阶段可独立重试。
    let recovered = interrupted.and_then(|stamp| files.iter().find(|(t, _)| *t == stamp));
    let (created, path) = if let Some(pair) = recovered {
        pair.clone()
    } else {
        store_json(root, pending, &now.into())?;
        let name = persist(
            dir,
            timestamp,
            |file| {
                super::envelope::write(file, Scope::Automatic, None, |out| {
                    let desktop_sources = sources()?;
                    encode::write_sections(
                        db,
                        root,
                        out,
                        Scope::Automatic,
                        true,
                        true,
                        true,
                        now as u128,
                        &cancelled,
                        desktop_sources.as_ref(),
                    )
                })
            },
            &cancelled,
        )?;
        (now, dir.join(name))
    };
    files.retain(|(_, p)| p != &path);
    for (_, old) in files.iter().skip(keep - 1) {
        fs::remove_file(old)?;
    }
    recovery::sync_directory(dir).map_err(|_| io::Error::other("backup_sync"))?;
    settings.insert("lastAutoBackup".into(), created.min(now).into());
    store_json(root, "settings.json", &settings.into())?;
    fs::remove_file(root.join(pending))?;
    Ok(path.file_name().and_then(|p| p.to_str()).map(str::to_owned))
}
