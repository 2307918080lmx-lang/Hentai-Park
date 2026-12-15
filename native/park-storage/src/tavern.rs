use park_domain::tavern::encode_resource;
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("database")]
    Database(#[from] rusqlite::Error),
    #[error("invalid_resource")]
    Invalid,
    #[error("missing_resource")]
    Missing,
    #[error("edit_conflict")]
    Conflict,
}
type Result<T> = std::result::Result<T, Error>;
pub struct Entry {
    pub id: String,
    pub kind: String,
    pub title: String,
    pub pinned: bool,
    pub updated_ms: i64,
    pub search_terms: String,
    pub parent_id: Option<String>,
}
pub struct Editor {
    pub portrait: Option<Vec<u8>>,
    pub key: String,
    pub content: String,
    pub recovered: bool,
}

pub fn catalog(db: &Connection) -> Result<Vec<Entry>> {
    let mut query = db.prepare(
        "SELECT uid, kind, COALESCE(json_extract(item_json,'$.title'),uid),
                COALESCE(json_extract(item_json,'$.tavernPinned')=1,0), saved_at,
                COALESCE((SELECT group_concat(value,' ') FROM json_each(item_json,'$.tags') WHERE type='text'),'') || ' ' ||
                COALESCE((SELECT group_concat(value,' ') FROM json_each(card_json,
                    CASE WHEN json_type(card_json,'$.data.tags')='array' THEN '$.data.tags' ELSE '$.tags' END)
                    WHERE type='text'),''), NULL
         FROM tavern_resources
         UNION ALL
         SELECT id, 'session', COALESCE(json_extract(data_json,'$.title'),id), 0, updated_at,
                COALESCE(json_extract(data_json,'$.tags'),'') || ' ' || COALESCE(json_extract(data_json,'$.notes'),''), json_extract(data_json,'$.parentId')
         FROM tavern_sessions ORDER BY 3,1",
    )?;
    let rows = query.query_map([], |r| {
        Ok(Entry {
            id: r.get(0)?,
            kind: r.get(1)?,
            title: r.get(2)?,
            pinned: r.get(3)?,
            updated_ms: r.get(4)?,
            search_terms: r.get(5)?,
            parent_id: r.get(6)?,
        })
    })?;
    Ok(rows.collect::<rusqlite::Result<Vec<_>>>()?)
}
pub fn pin_resource(db: &Connection, uid: &str, pinned: bool) -> Result<()> {
    let changed = db.execute(
        "UPDATE tavern_resources SET item_json=json_set(item_json,'$.tavernPinned',?1) WHERE uid=?2",
        params![i64::from(pinned), uid],
    )?;
    if changed == 0 {
        return Err(Error::Missing);
    }
    Ok(())
}

pub fn delete_resource(db: &mut Connection, uid: &str) -> Result<()> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let used: bool = tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM tavern_sessions
         WHERE resource_uid=?1 OR json_extract(data_json,'$.speaker')=?1
            OR EXISTS (SELECT 1 FROM json_each(data_json,'$.books') WHERE value=?1))",
        [uid],
        |row| row.get(0),
    )?;
    if used {
        return Err(Error::Conflict);
    }
    tx.execute("DELETE FROM tavern_resources WHERE uid=?", [uid])?;
    tx.commit()?;
    Ok(())
}

pub struct Asset {
    pub kind: String,
    pub format: String,
    pub card: String,
    pub bytes: Vec<u8>,
}
pub fn saved_resource(db: &Connection, uid: &str) -> Result<Option<Asset>> {
    Ok(db
        .query_row(
            "SELECT kind,format,card_json,original FROM tavern_resources WHERE uid=?1",
            [uid],
            |row| {
                Ok(Asset {
                    kind: row.get(0)?,
                    format: row.get(1)?,
                    card: row.get(2)?,
                    bytes: row.get(3)?,
                })
            },
        )
        .optional()?)
}

pub fn save_source_resource(
    db: &Connection,
    item: &Value,
    kind: &str,
    format: &str,
    card: &Value,
    bytes: &[u8],
    now: i64,
) -> Result<String> {
    let source = item["source"].as_str().ok_or(Error::Invalid)?;
    let work = item["id"].as_str().ok_or(Error::Invalid)?;
    let uid = format!("{source}:{work}");
    // 已经保存的卡片可能正在被其他窗口编辑。只有首次保存才插入原始快照。
    db.execute(
        "INSERT INTO tavern_resources(uid,item_json,kind,format,card_json,original,saved_at)
        VALUES(?,?,?,?,?,?,?) ON CONFLICT(uid) DO NOTHING",
        params![
            uid,
            item.to_string(),
            kind,
            format,
            card.to_string(),
            bytes,
            now
        ],
    )?;
    Ok(uid)
}

pub fn resource_sessions(db: &Connection, uid: &str) -> Result<Vec<Entry>> {
    let mut query = db.prepare("SELECT id,COALESCE(json_extract(data_json,'$.title'),''),updated_at, COALESCE(json_extract(data_json,'$.tags'),'') || ' ' || COALESCE(json_extract(data_json,'$.notes'),''), json_extract(data_json,'$.parentId') FROM tavern_sessions WHERE resource_uid=? ORDER BY updated_at DESC,id")?;
    let entries = query
        .query_map([uid], |row| {
            Ok(Entry {
                id: row.get(0)?,
                kind: "session".into(),
                title: row.get(1)?,
                pinned: false,
                updated_ms: row.get(2)?,
                search_terms: row.get(3)?,
                parent_id: row.get(4)?,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(entries)
}
pub fn import_card(db: &mut Connection, bytes: &[u8], now: i64) -> Result<String> {
    import_card_kind(db, bytes, now, None)
}
pub fn import_card_kind(
    db: &mut Connection,
    bytes: &[u8],
    now: i64,
    expected: Option<&str>,
) -> Result<String> {
    let format = if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        "png"
    } else {
        "json"
    };
    let (kind, raw) = ["character", "lorebook"]
        .into_iter()
        .filter(|kind| expected.is_none_or(|wanted| wanted == *kind))
        .find_map(|kind| {
            park_domain::tavern::parse_resource(kind, format, bytes)
                .ok()
                .map(|raw| (kind, raw))
        })
        .ok_or(Error::Invalid)?;
    let fields = raw.get("data").filter(|v| v.is_object()).unwrap_or(&raw);
    let title = fields["name"].as_str().unwrap_or_default();
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let id: String = tx.query_row("SELECT lower(hex(randomblob(16)))", [], |r| r.get(0))?;
    let uid = format!("tavern-local:{id}");
    let item = json!({"source":"tavern-local","id":id,"mediaKind":"tavern","tavernKind":kind,"title":title});
    tx.execute(
        "INSERT INTO tavern_resources VALUES(?,?,?,?,?,?,?)",
        params![
            uid,
            item.to_string(),
            kind,
            format,
            raw.to_string(),
            bytes,
            now
        ],
    )?;
    tx.commit()?;
    Ok(uid)
}
impl Asset {
    fn key(&self, uid: &str) -> Result<String> {
        let raw: Value = serde_json::from_str(&self.card).map_err(|_| Error::Invalid)?;
        Ok(format!(
            "asset:{uid}:{:x}:{:x}",
            Sha256::digest(&self.bytes),
            Sha256::digest(raw.to_string().as_bytes())
        ))
    }
}
fn asset(db: &Connection, uid: &str) -> Result<Asset> {
    saved_resource(db, uid)?.ok_or(Error::Missing)
}
fn blank(kind: &str) -> Result<Value> {
    match kind {
        "character" => Ok(json!({"spec":"chara_card_v2","spec_version":"2.0","data":{
            "name":"","description":"","personality":"","scenario":"","first_mes":"","mes_example":"","creator_notes":"",
            "system_prompt":"","post_history_instructions":"","creator":"","character_version":"","alternate_greetings":[],"tags":[],"extensions":{}}})),
        "lorebook" => Ok(json!({"name":"","extensions":{},"entries":[]})),
        _ => Err(Error::Invalid),
    }
}
pub fn editor(db: &Connection, uid: Option<&str>, kind: &str, private: bool) -> Result<Editor> {
    editor_from(db, uid, kind, private, None)
}
pub fn editor_from(
    db: &Connection,
    uid: Option<&str>,
    kind: &str,
    private: bool,
    seed: Option<Asset>,
) -> Result<Editor> {
    let (key, base, saved_portrait) = if let Some(uid) = uid {
        let saved = saved_resource(db, uid)?.or(seed).ok_or(Error::Missing)?;
        if saved.kind != kind {
            return Err(Error::Invalid);
        }
        (
            saved.key(uid)?,
            saved.card,
            (saved.format == "png").then_some(saved.bytes),
        )
    } else {
        (format!("new:{kind}"), blank(kind)?.to_string(), None)
    };
    let draft = if private {
        None
    } else {
        db.query_row(
            "SELECT content,portrait FROM tavern_drafts WHERE id=?",
            [&key],
            |r| Ok((r.get::<_, String>(0)?, r.get::<_, Option<Vec<u8>>>(1)?)),
        )
        .optional()?
    };
    Ok(Editor {
        key,
        recovered: draft.is_some(),
        content: draft.as_ref().map(|row| row.0.clone()).unwrap_or(base),
        portrait: draft.and_then(|row| row.1).or(saved_portrait),
    })
}

pub fn write_draft(
    db: &Connection,
    key: &str,
    content: &str,
    previous: Option<&str>,
) -> Result<()> {
    if !serde_json::from_str::<Value>(content).is_ok_and(|v| v.is_object()) {
        return Err(Error::Invalid);
    }
    let changed = if let Some(old) = previous {
        db.execute(
            "UPDATE tavern_drafts SET content=? WHERE id=? AND content=?",
            params![content, key, old],
        )?
    } else {
        db.execute(
            "INSERT INTO tavern_drafts(id,content) VALUES(?,?) ON CONFLICT DO NOTHING",
            params![key, content],
        )?
    };
    if changed == 0 {
        return Err(Error::Conflict);
    }
    Ok(())
}

pub fn write_portrait(
    db: &mut Connection,
    uid: Option<&str>,
    key: &str,
    content: &str,
    previous: Option<&str>,
    previous_image: Option<&str>,
    bytes: &[u8],
) -> Result<()> {
    write_portrait_from(db, uid, key, content, previous, previous_image, bytes, None)
}
pub fn write_portrait_from(
    db: &mut Connection,
    uid: Option<&str>,
    key: &str,
    content: &str,
    previous: Option<&str>,
    previous_image: Option<&str>,
    bytes: &[u8],
    seed: Option<Asset>,
) -> Result<()> {
    park_domain::tavern::validate_portrait(bytes).map_err(|_| Error::Invalid)?;
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let current = editor_from(&tx, uid, "character", false, seed)?;
    let digest = current
        .portrait
        .as_ref()
        .map(|data| format!("{:x}", Sha256::digest(data)));
    if key != current.key || digest.as_deref() != previous_image {
        return Err(Error::Conflict);
    }
    write_draft(&tx, key, content, previous)?;
    tx.execute(
        "UPDATE tavern_drafts SET portrait=? WHERE id=?",
        params![bytes, key],
    )?;
    tx.commit()?;
    Ok(())
}

pub fn discard_draft(db: &Connection, key: &str, expected: &str) -> Result<()> {
    if db.execute(
        "DELETE FROM tavern_drafts WHERE id=? AND content=?",
        params![key, expected],
    )? != 1
    {
        return Err(Error::Conflict);
    }
    Ok(())
}

pub fn text_revisions(db: &Connection, uid: &str) -> Result<Vec<(i64, String)>> {
    let mut stmt = db.prepare("SELECT saved_at,content FROM tavern_edits WHERE uid=? ORDER BY saved_at DESC,rowid DESC LIMIT 8")?;
    let rows = stmt.query_map([uid], |r| Ok((r.get(0)?, r.get(1)?)))?;
    Ok(rows.collect::<rusqlite::Result<Vec<_>>>()?)
}

pub fn save_card(
    db: &mut Connection,
    uid: Option<&str>,
    kind: &str,
    key: &str,
    content: &str,
    private: bool,
    now: i64,
) -> Result<String> {
    save_card_as(db, uid, kind, key, content, private, now, CardWrite::Update)
}

pub enum CardWrite<'a> {
    Update,
    Copy,
    PrivatePortrait { image: &'a [u8], copy: bool },
    Restore { previous: &'a str },
}

pub fn save_card_as(
    db: &mut Connection,
    uid: Option<&str>,
    kind: &str,
    key: &str,
    content: &str,
    private: bool,
    now: i64,
    write: CardWrite<'_>,
) -> Result<String> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let id = save_card_in_transaction(&tx, uid, kind, key, content, private, now, write)?;
    tx.commit()?;
    Ok(id)
}

pub fn save_card_in_transaction(
    tx: &rusqlite::Transaction<'_>,
    uid: Option<&str>,
    kind: &str,
    key: &str,
    content: &str,
    private: bool,
    now: i64,
    write: CardWrite<'_>,
) -> Result<String> {
    let mut raw: Value = serde_json::from_str(content).map_err(|_| Error::Invalid)?;
    if kind == "character" {
        let fields = if raw.get("data").is_some_and(Value::is_object) {
            &mut raw["data"]
        } else {
            &mut raw
        };
        if let Some(greetings) = fields
            .get_mut("alternate_greetings")
            .and_then(Value::as_array_mut)
        {
            greetings.retain(|v| !v.as_str().is_some_and(|text| text.trim().is_empty()));
        }
    }
    let saved = uid.map(|id| asset(&tx, id)).transpose()?;
    if let (Some(id), Some(a)) = (uid, &saved) {
        if a.kind != kind || a.key(id)? != key {
            return Err(Error::Conflict);
        }
    } else if key != format!("new:{kind}") {
        return Err(Error::Invalid);
    }
    let draft: Option<(String, Option<Vec<u8>>)> = if private {
        None
    } else {
        tx.query_row(
            "SELECT content,portrait FROM tavern_drafts WHERE id=?",
            [key],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
    };
    if let Some((original, _)) = &draft {
        let expected = match write {
            CardWrite::Restore { previous } => previous,
            _ => content,
        };
        if original != expected {
            return Err(Error::Conflict);
        }
    }
    let private_image = match write {
        CardWrite::PrivatePortrait { image, .. } => {
            if !private || kind != "character" {
                return Err(Error::Invalid);
            }
            park_domain::tavern::validate_portrait(image).map_err(|_| Error::Invalid)?;
            Some(image)
        }
        _ => None,
    };
    let image = private_image
        .or_else(|| draft.as_ref().and_then(|(_, p)| p.as_deref()))
        .or_else(|| {
            saved
                .as_ref()
                .filter(|a| a.format == "png")
                .map(|a| a.bytes.as_slice())
        });
    let bytes = encode_resource(kind, image, &raw).map_err(|_| Error::Invalid)?;
    let format = if image.is_some() { "png" } else { "json" };
    let fields = raw.get("data").filter(|v| v.is_object()).unwrap_or(&raw);
    let title = fields["name"].as_str().unwrap_or("").trim();
    let id = match uid.filter(|_| {
        !matches!(
            write,
            CardWrite::Copy | CardWrite::PrivatePortrait { copy: true, .. }
        )
    }) {
        Some(id) => {
            tx.execute("UPDATE tavern_resources SET item_json=CASE WHEN ?1='' THEN item_json ELSE json_set(item_json,'$.title',?1) END,
                card_json=?2,original=?3,saved_at=?4,format=?5 WHERE uid=?6",params![title,raw.to_string(),bytes,now,format,id])?;
            id.to_owned()
        }
        None => {
            let id: String = tx.query_row("SELECT lower(hex(randomblob(16)))", [], |r| r.get(0))?;
            let new_uid = format!("tavern-local:{id}");
            let mut item = match uid {
                Some(source_uid) => {
                    let raw: String = tx.query_row(
                        "SELECT item_json FROM tavern_resources WHERE uid=?",
                        [source_uid],
                        |r| r.get(0),
                    )?;
                    serde_json::from_str::<Value>(&raw).map_err(|_| Error::Invalid)?
                }
                None => json!({"mediaKind":"tavern","tavernKind":kind}),
            };
            if !item.is_object() {
                return Err(Error::Invalid);
            }
            item["source"] = "tavern-local".into();
            item["id"] = id.into();
            if !title.is_empty() || item.get("title").is_none() {
                item["title"] = title.into();
            }
            tx.execute(
                "INSERT INTO tavern_resources VALUES(?,?,?,?,?,?,?)",
                params![
                    new_uid,
                    item.to_string(),
                    kind,
                    format,
                    raw.to_string(),
                    bytes,
                    now
                ],
            )?;
            new_uid
        }
    };
    if !private {
        tx.execute("DELETE FROM tavern_drafts WHERE id=?", [key])?;
    }
    Ok(id)
}

pub fn export_session(db: &Connection, session: &Value) -> Result<Vec<u8>> {
    use base64::{engine::general_purpose::STANDARD, Engine};
    let primary = session["resourceUid"].as_str().ok_or(Error::Invalid)?;
    let mut resources = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for uid in std::iter::once(primary).chain(
        session["books"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str),
    ) {
        if !seen.insert(uid) {
            continue;
        }
        let saved = db
            .query_row(
                "SELECT item_json,kind,format,original FROM tavern_resources WHERE uid=?",
                [uid],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, Vec<u8>>(3)?,
                    ))
                },
            )
            .optional()?;
        let (item, kind, format, original) = match saved {
            Some((raw, kind, format, bytes)) => (
                serde_json::from_str(&raw).map_err(|_| Error::Invalid)?,
                kind,
                format,
                bytes,
            ),
            None if uid == primary => {
                let (source, id) = uid
                    .split_once(':')
                    .filter(|(s, i)| !s.is_empty() && !i.is_empty())
                    .ok_or(Error::Invalid)?;
                let card = &session["card"];
                if !card.is_object() {
                    return Err(Error::Invalid);
                }
                (
                    json!({"source":source,"id":id,"title":session["title"],"mediaKind":"tavern","tavernKind":"character"}),
                    "character".to_owned(),
                    "json".to_owned(),
                    serde_json::to_vec(card).map_err(|_| Error::Invalid)?,
                )
            }
            None => return Err(Error::Missing),
        };
        resources.push(json!({"item":item,"kind":kind,"format":format,"original":STANDARD.encode(original),"savedAt":session["updatedAt"]}));
    }
    serde_json::to_vec(&json!({"resources":resources,"sessions":[session]}))
        .map_err(|_| Error::Invalid)
}

pub fn session(db: &Connection, id: &str) -> Result<String> {
    db.query_row(
        "SELECT data_json FROM tavern_sessions WHERE id=?",
        [id],
        |r| r.get(0),
    )
    .optional()?
    .ok_or(Error::Missing)
}
fn visit(tx: &Connection, id: &str, data: &Value, now: i64) -> Result<()> {
    let title = data["title"].as_str().ok_or(Error::Invalid)?;
    let work = json!({"source":"tavern-session","id":id,"title":title,"contentDomain":"tavern","mediaKind":"tavern"});
    tx.execute("INSERT INTO works(source,id,title,json) VALUES('tavern-session',?,?,?) ON CONFLICT(source,id) DO UPDATE SET title=excluded.title",
        params![id,title,work.to_string()])?;
    tx.execute("INSERT INTO history(source,work_id,time) VALUES('tavern-session',?,?) ON CONFLICT(source,work_id) DO UPDATE SET time=excluded.time",params![id,now])?;
    Ok(())
}
pub fn resource(db: &Connection, id: &str, kind: &str) -> Result<Value> {
    let saved = asset(db, id)?;
    if saved.kind != kind {
        return Err(Error::Invalid);
    }
    serde_json::from_str(&saved.card).map_err(|_| Error::Invalid)
}
pub fn updated_session(
    db: &mut Connection,
    old: Option<&str>,
    data: &mut Value,
    now: i64,
    private: bool,
) -> Result<String> {
    data["updatedAt"] = now.into();
    let id = data["id"].as_str().ok_or(Error::Invalid)?;
    let uid = data["resourceUid"].as_str().ok_or(Error::Invalid)?;
    let serialized = data.to_string();
    if private {
        return Ok(serialized);
    }
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    if let Some(old) = old {
        if tx.execute(
            "UPDATE tavern_sessions SET data_json=?,updated_at=? WHERE id=? AND data_json=?",
            params![serialized, now, id, old],
        )? != 1
        {
            return Err(Error::Conflict);
        }
    } else {
        tx.execute(
            "INSERT INTO tavern_sessions(id,resource_uid,data_json,updated_at) VALUES(?,?,?,?)",
            params![id, uid, serialized, now],
        )?;
    }
    visit(&tx, id, data, now)?;
    tx.commit()?;
    Ok(serialized)
}
pub fn delete_session(db: &mut Connection, id: &str) -> Result<()> {
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    tx.execute("DELETE FROM tavern_sessions WHERE id=?", [id])?;
    tx.execute(
        "DELETE FROM history WHERE source='tavern-session' AND work_id=?",
        [id],
    )?;
    tx.commit()?;
    Ok(())
}
