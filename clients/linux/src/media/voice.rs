use super::{
    child, notice,
    player::{self, Origin},
    sequence::{Frame, Sequence},
    App,
};
use gtk::{gio, glib, prelude::*};
use park_ffi::{BrowseMethod, ChapterKey, DownloadBook, Request, SourceFailure, VoiceCue};
use serde_json::{json, Value};
use std::{cell::RefCell, collections::HashSet, rc::Rc, sync::Arc};

pub(super) struct Captions {
    label: gtk::Label,
    cues: RefCell<Vec<VoiceCue>>,
    pending: RefCell<Option<Arc<Request>>>,
}

impl Captions {
    pub(super) fn install(
        window: &gtk::ApplicationWindow,
        body: &gtk::Box,
        app: &Rc<App>,
        key: &ChapterKey,
        origin: &Origin,
        tracks: Vec<(String, String)>,
    ) -> Rc<Self> {
        let caption = Rc::new(Self {
            label: gtk::Label::new(None),
            cues: RefCell::default(),
            pending: RefCell::default(),
        });
        caption.label.set_wrap(true);
        caption.label.set_selectable(true);
        body.append(&caption.label);
        let off = app.tr("关闭");
        let labels: Vec<_> = std::iter::once(off.as_str())
            .chain(tracks.iter().map(|(_, s)| s.as_str()))
            .collect();
        let select = gtk::DropDown::from_strings(&labels);
        select.set_tooltip_text(Some(&app.tr("字幕")));
        body.append(&select);
        let (app, key, origin) = (app.clone(), key.clone(), origin.clone());
        let owner = Rc::downgrade(&caption);
        select.connect_selected_notify(move |select| {
            let Some(caption) = owner.upgrade() else {
                return;
            };
            caption.cancel();
            caption.cues.borrow_mut().clear();
            caption.label.set_label("");
            let Some(index) = select.selected().checked_sub(1) else {
                return;
            };
            let Some((id, _)) = tracks.get(index as usize) else {
                return;
            };
            let token = Request::new();
            caption.pending.replace(Some(token.clone()));
            let (source, work, node) = (key.source.clone(), key.work_id.clone(), id.clone());
            let (service, store, origin) = (app.service.clone(), app.store.clone(), origin.clone());
            let request = token.clone();
            let fail = app.tr("加载失败");
            caption.label.set_label(&app.tr("加载中…"));
            glib::spawn_future_local(async move {
                let result = gio::spawn_blocking(move || match origin {
                    Origin::Bundle(parent) => store.offline_subtitles(parent, node),
                    _ => service.voice_subtitles(source, work, node, request),
                })
                .await;
                if !caption
                    .pending
                    .borrow()
                    .as_ref()
                    .is_some_and(|r| Arc::ptr_eq(r, &token))
                {
                    return;
                }
                caption.pending.take();
                match result {
                    Ok(Ok(cues)) => {
                        caption.cues.replace(cues);
                        caption.label.set_label("");
                    }
                    _ => caption.label.set_label(&fail),
                }
            });
        });
        let weak = Rc::downgrade(&caption);
        window.connect_unrealize(move |_| {
            if let Some(c) = weak.upgrade() {
                c.cancel();
            }
        });
        select.set_selected(1);
        caption
    }

    fn cancel(&self) {
        if let Some(request) = self.pending.take() {
            request.cancel();
        }
    }

    pub(super) fn tick(&self, ms: i64) {
        let cues = self.cues.borrow();
        if cues.is_empty() {
            return;
        }
        let count = cues.partition_point(|cue| cue.start_ms <= ms);
        let value = count
            .checked_sub(1)
            .and_then(|i| cues.get(i))
            .filter(|cue| cue.end_ms.is_none_or(|end| ms < end))
            .map_or("", |cue| cue.text.as_str());
        if self.label.label() != value {
            self.label.set_label(value);
        }
    }
}

fn text(value: &Value, key: &str) -> String {
    value[key].as_str().unwrap_or_default().to_owned()
}

fn entries(item: &Value) -> Vec<Value> {
    if item["voiceRoot"].is_object() {
        return vec![item["voiceRoot"].clone()];
    }
    let single = item["singleChapterId"]
        .as_str()
        .filter(|v| !v.is_empty())
        .unwrap_or("_");
    let fallback = vec![json!({"id":single,"title":item["title"]})];
    let chapters = item["chapters"]
        .as_array()
        .filter(|c| !c.is_empty())
        .unwrap_or(&fallback);
    let mut rows = Vec::new();
    let mut subs = HashSet::new();
    for chapter in chapters {
        let id = text(chapter, "id");
        if id.is_empty() {
            continue;
        }
        let ids = &item["voiceSubtitles"][&id];
        let kind = item["voiceTrackKinds"][&id].as_str().unwrap_or(
            if item["voiceMediaForm"] == "videoOnly" {
                "video"
            } else {
                "audio"
            },
        );
        rows.push(json!({"type":kind,"name":chapter["title"].as_str().unwrap_or(&id),"id":id,"subtitleIds":ids}));
        for sid in ids
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
        {
            if subs.insert(sid) {
                rows.push(json!({"type":"subtitle","id":sid,"name":sid}));
            }
        }
    }
    rows
}

fn folder(
    service: &park_ffi::SourceService,
    source: &str,
    work: &str,
    node: &Value,
    r: Arc<Request>,
) -> Result<Vec<Value>, SourceFailure> {
    if node["childrenComplete"] != false {
        if let Some(children) = node["children"].as_array() {
            return Ok(children.clone());
        }
    }
    let mut result = Vec::new();
    let mut ids = HashSet::new();
    for page in 1..=1000 {
        let args = json!([work,node["id"],{"page":page}]).to_string();
        let raw = service.browse(source.into(), BrowseMethod::VoiceDirectory, args, r.clone())?;
        let data: Value =
            serde_json::from_str(&raw.content.ok_or(SourceFailure::ConfirmationRequired)?)
                .map_err(|_| SourceFailure::Parse)?;
        let rows = data["items"].as_array().ok_or(SourceFailure::Parse)?;
        let start = result.len();
        for row in rows {
            let id = text(row, "id");
            if !id.is_empty() && ids.insert(id) {
                result.push(row.clone());
            }
        }
        if result.len() > 10000 {
            return Err(SourceFailure::Unsupported);
        }
        if data["hasNext"] != true {
            return Ok(result);
        }
        if result.len() == start {
            return Err(SourceFailure::Parse);
        }
    }
    Err(SourceFailure::Unsupported)
}

fn captions(track: &Value, rows: &[Value]) -> Vec<(String, String)> {
    let stem = |name: &str, exts: &[&str]| {
        let (prefix, ext) = name.rsplit_once('.')?;
        (!prefix.is_empty()
            && !prefix.contains(['/', '\\'])
            && exts.contains(&ext.to_lowercase().as_str()))
        .then(|| prefix.to_lowercase())
    };
    let audio = stem(
        &text(track, "name"),
        &[
            "mp3", "m4a", "mp4", "m4v", "mkv", "webm", "ogg", "opus", "wav", "aac", "flac", "m3u8",
        ],
    );
    let mut subs = Vec::new();
    for row in rows
        .iter()
        .filter(|v| v["type"] == "subtitle" && v["parent"] == track["parent"])
    {
        let name = text(row, "name");
        let explicit = track["subtitleIds"]
            .as_array()
            .is_some_and(|ids| ids.contains(&row["id"]));
        if explicit || audio.is_some() && stem(&name, &["vtt", "srt", "lrc"]) == audio {
            subs.push((text(row, "id"), name));
        }
    }
    subs
}

pub fn open_voice(parent: &gtk::ApplicationWindow, app: Rc<App>, source: String, item: Rc<Value>) {
    let window = child(parent, &text(&item, "title"), 560, 460);
    let data = entries(&item);
    let work = text(&item, "id");
    let download = gtk::Button::with_label(&app.tr("下载"));
    let root = gtk::Box::new(gtk::Orientation::Vertical, 8);
    root.append(&download);
    let target = window.downgrade();
    let (s, a) = (source.clone(), app.clone());
    let album = item.clone();
    download.connect_clicked(move |_| {
        if let Some(w) = target.upgrade() {
            enqueue_bundle(&w, a.clone(), s.clone(), item.clone());
        }
    });
    let list = list(&window, &root);
    let request = Request::new();
    let cancel = request.clone();
    window.connect_unrealize(move |_| cancel.cancel());
    let weak = window.downgrade();
    let service = app.service.clone();
    let (src, id) = (source.clone(), work.clone());
    let origin = Origin::Online;
    list.append(&gtk::Label::new(Some(&app.tr("加载中…"))));
    glib::spawn_future_local(async move {
        let result = gio::spawn_blocking(move || {
            if data.len() == 1 && data[0]["type"] == "directory" {
                folder(&service, &src, &id, &data[0], request)
            } else {
                Ok(data)
            }
        })
        .await;
        let Some(window) = weak.upgrade().filter(|w| w.is_visible()) else {
            return;
        };
        if let Some(child) = list.first_child() {
            list.remove(&child);
        }
        match result {
            Ok(Ok(rows)) => render(&window, &list, app, source, work, rows, origin, Some(album)),
            Ok(Err(SourceFailure::LoginRequired)) => {
                list.append(&gtk::Label::new(Some(&app.tr("需要登录"))))
            }
            _ => list.append(&gtk::Label::new(Some(&app.tr("加载失败")))),
        }
    });
    window.present();
}

fn list(window: &gtk::ApplicationWindow, root: &gtk::Box) -> gtk::Box {
    let list = gtk::Box::new(gtk::Orientation::Vertical, 4);
    let scroll = gtk::ScrolledWindow::builder()
        .child(&list)
        .vexpand(true)
        .build();
    root.append(&scroll);
    window.set_child(Some(root));
    list
}

pub(super) fn open_bundle(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
) {
    let window = child(parent, &title, 560, 460);
    let root = gtk::Box::new(gtk::Orientation::Vertical, 8);
    let list = list(&window, &root);
    let store = app.store.clone();
    let lookup = key.clone();
    let weak = window.downgrade();
    glib::spawn_future_local(async move {
        let result = gio::spawn_blocking(move || store.offline_bundle(lookup)).await;
        let Some(window) = weak.upgrade().filter(|w| w.is_visible()) else {
            return;
        };
        if let Ok(Ok(contents)) = result {
            if !contents.blocks.is_empty() {
                if contents.preview_only {
                    list.append(&gtk::Label::new(Some(&app.tr("预览"))));
                }
                let entries: std::collections::HashMap<_, _> = contents
                    .entries
                    .into_iter()
                    .map(|e| (e.id.clone(), e))
                    .collect();
                let mut frames = Vec::new();
                let mut buttons = Vec::new();
                for block in contents.blocks {
                    if let Some(t) = block.text {
                        paragraph(&list, &t);
                    }
                    if let Some(entry) = block.asset.and_then(|id| entries.get(&id)) {
                        let button = gtk::Button::with_label(&entry.name);
                        list.append(&button);
                        buttons.push(button);
                        frames.push(Frame {
                            title: entry.name.clone(),
                            image: entry.kind == "image",
                            key: ChapterKey {
                                source: key.source.clone(),
                                work_id: key.work_id.clone(),
                                chapter_id: entry.id.clone(),
                            },
                            origin: Origin::Bundle(key.clone()),
                        });
                    }
                }
                connect_frames(&window, app, frames, buttons);
                return;
            }
            let rows=contents.entries.into_iter().filter(|e|e.kind!="directory")
                .map(|e|json!({"id":e.id,"name":e.name,"type":e.kind,"parent":e.parent,"subtitleIds":e.subtitles})).collect();
            render(
                &window,
                &list,
                app,
                key.source.clone(),
                key.work_id.clone(),
                rows,
                Origin::Bundle(key),
                None,
            );
        } else {
            list.append(&gtk::Label::new(Some(&app.tr("加载失败"))));
        }
    });
    window.present();
}

#[allow(clippy::too_many_arguments)]
fn render(
    window: &gtk::ApplicationWindow,
    list: &gtk::Box,
    app: Rc<App>,
    source: String,
    work: String,
    rows: Vec<Value>,
    origin: Origin,
    album: Option<Rc<Value>>,
) {
    for row in &rows {
        let title = text(row, "name");
        let id = text(row, "id");
        let button = gtk::Button::with_label(&title);
        let (target, a, site, work, origin) = (
            window.downgrade(),
            app.clone(),
            source.clone(),
            work.clone(),
            origin.clone(),
        );
        let key = ChapterKey {
            source: site.clone(),
            work_id: work.clone(),
            chapter_id: id,
        };
        match row["type"].as_str() {
            Some("directory") => {
                let item = Rc::new(
                    json!({"id":work,"title":title,"voiceRoot":row,"mediaKind":"voice","contentDomain":"asmr"}),
                );
                button.connect_clicked(move |_| {
                    if let Some(w) = target.upgrade() {
                        open_voice(&w, a.clone(), site.clone(), item.clone());
                    }
                });
            }
            Some("audio" | "video") => {
                let subs = captions(row, &rows);
                button.connect_clicked(move |_| {
                    if let Some(w) = target.upgrade() {
                        player::open(
                            &w,
                            a.clone(),
                            key.clone(),
                            title.clone(),
                            origin.clone(),
                            subs.clone(),
                        );
                    }
                });
            }
            Some(kind @ ("script" | "image" | "subtitle")) => {
                let kind = kind.to_owned();
                button.connect_clicked(move |_| {
                    if let Some(w) = target.upgrade() {
                        preview(
                            &w,
                            a.clone(),
                            key.clone(),
                            title.clone(),
                            kind.clone(),
                            origin.clone(),
                        );
                    }
                });
            }
            _ => continue,
        }
        if let Some(album) = album
            .as_ref()
            .filter(|_| matches!(row["type"].as_str(), Some("audio" | "video")))
        {
            let line = gtk::Box::new(gtk::Orientation::Horizontal, 4);
            button.set_hexpand(true);
            line.append(&button);
            let save = gtk::Button::with_label(&app.tr("下载"));
            let mut node = json!({"id":row["id"],"type":row["type"],"name":row["name"]});
            let ids: Vec<_> = captions(row, &rows).into_iter().map(|(id, _)| id).collect();
            node["subtitleIds"] = json!(ids);
            let item = Rc::new(
                json!({"id":album["id"],"title":album["title"],"mediaKind":"voice","contentDomain":album["contentDomain"],"voiceRoot":node}),
            );
            let (target, a, s) = (window.downgrade(), app.clone(), source.clone());
            save.connect_clicked(move |_| {
                if let Some(w) = target.upgrade() {
                    enqueue_bundle(&w, a.clone(), s.clone(), item.clone());
                }
            });
            line.append(&save);
            list.append(&line);
        } else {
            list.append(&button);
        }
    }
    if list.first_child().is_none() {
        list.append(&gtk::Label::new(Some(&app.tr("暂无内容"))));
    }
}

fn preview(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    kind: String,
    origin: Origin,
) {
    let window = child(parent, &title, 540, 540);
    let body = gtk::Box::new(gtk::Orientation::Vertical, 4);
    window.set_child(Some(&body));
    mount_preview(&body, app, key, kind, origin);
    window.present();
}

pub(super) fn mount_preview(
    body: &gtk::Box,
    app: Rc<App>,
    key: ChapterKey,
    kind: String,
    origin: Origin,
) {
    let loading = gtk::Label::new(Some(&app.tr("加载中…")));
    body.append(&loading);
    let weak = body.downgrade();
    let service = app.service.clone();
    let store = app.store.clone();
    let request = Request::new();
    let cancel = request.clone();
    body.connect_unrealize(move |_| cancel.cancel());
    glib::spawn_future_local(async move {
        let result = gio::spawn_blocking(move || {
            let bytes = match origin {
                Origin::Attachment(raw) => {
                    let block: Value = serde_json::from_str(&raw).ok()?;
                    if block["resource"].is_object() {
                        let image = service
                            .post_image(key.source, block["resource"].to_string(), request)
                            .ok()?;
                        read_local(&image.path().ok()?)?
                    } else {
                        let images = service
                            .source_images(key.source, store, request.clone())
                            .ok()?;
                        let image = images.load(text(&block, "url"), request).ok()?;
                        read_local(&image.path().ok()?)?
                    }
                }
                Origin::Bundle(parent) => {
                    let path = store.bundle_file(parent, key.chapter_id).ok()?.path;
                    read_local(&path)?
                }
                _ => service
                    .voice_attachment(key.source, key.work_id, key.chapter_id, request)
                    .ok()?,
            };
            if kind == "image" {
                let reader = image::ImageReader::new(std::io::Cursor::new(&bytes))
                    .with_guessed_format()
                    .ok()?;
                let (w, h) = reader.into_dimensions().ok()?;
                if u64::from(w) * u64::from(h) > 64_000_000 {
                    return None;
                }
                let rgba = image::load_from_memory(&bytes).ok()?.to_rgba8();
                Some((
                    String::new(),
                    Some((rgba.width(), rgba.height(), rgba.into_raw())),
                ))
            } else {
                Some((String::from_utf8(bytes).ok()?, None))
            }
        })
        .await;
        let Some(body) = weak.upgrade().filter(|w| w.is_realized()) else {
            return;
        };
        body.remove(&loading);
        match result {
            Ok(Some((_, Some((w, h, bytes))))) => {
                let texture = gtk::gdk::MemoryTexture::new(
                    w as i32,
                    h as i32,
                    gtk::gdk::MemoryFormat::R8g8b8a8,
                    &glib::Bytes::from_owned(bytes),
                    w as usize * 4,
                );
                let picture = gtk::Picture::for_paintable(&texture);
                picture.set_vexpand(true);
                body.append(&picture);
            }
            Ok(Some((text, None))) => {
                let label = gtk::Label::builder()
                    .label(text)
                    .selectable(true)
                    .wrap(true)
                    .build();
                body.append(
                    &gtk::ScrolledWindow::builder()
                        .vexpand(true)
                        .child(&label)
                        .build(),
                );
            }
            _ => body.append(&gtk::Label::new(Some(&app.tr("加载失败")))),
        }
    });
}

fn read_local(path: &str) -> Option<Vec<u8>> {
    use std::io::Read;
    let mut bytes = Vec::new();
    std::fs::File::open(path)
        .ok()?
        .take(20 * 1024 * 1024 + 1)
        .read_to_end(&mut bytes)
        .ok()?;
    (bytes.len() <= 20 * 1024 * 1024).then_some(bytes)
}

fn paragraph(body: &gtk::Box, text: &str) {
    body.append(
        &gtk::Label::builder()
            .label(text)
            .wrap(true)
            .selectable(true)
            .xalign(0.)
            .build(),
    );
}

fn connect_frames(
    window: &gtk::ApplicationWindow,
    app: Rc<App>,
    frames: Vec<Frame>,
    buttons: Vec<gtk::Button>,
) {
    let sequence = Rc::new(Sequence {
        app,
        frames: RefCell::new(frames),
        next: RefCell::new(None),
        automatic: false,
    });
    for (index, button) in buttons.into_iter().enumerate() {
        let sequence = sequence.clone();
        let target = window.downgrade();
        button.connect_clicked(move |_| {
            if let Some(w) = target.upgrade() {
                sequence.show(&w, index);
            }
        });
    }
}

pub(super) fn frame(
    app: &App,
    source: &str,
    work: &str,
    block: &Value,
    index: usize,
    preview: bool,
) -> Option<Frame> {
    let kind = block["type"].as_str()?;
    if !matches!(kind, "image" | "video") {
        return None;
    }
    let id = block["episodeId"]
        .as_str()
        .or_else(|| block["id"].as_str())
        .filter(|v| !v.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(|| format!("media:{index}"));
    let mut attachment = block.clone();
    if kind == "video" && text(block, "url").is_empty() && !block["resource"].is_object() {
        attachment["episodeId"] = json!(id);
    }
    let mut title = block["name"]
        .as_str()
        .filter(|n| !n.is_empty())
        .map(str::to_owned)
        .unwrap_or_else(|| {
            let label = app.tr(if kind == "video" { "视频" } else { "图片" });
            format!("{label} {}", index + 1)
        });
    if block["previewOnly"] == true || preview {
        title = format!("{} · {title}", app.tr("预览"));
    }
    Some(Frame {
        key: ChapterKey {
            source: source.to_owned(),
            work_id: work.to_owned(),
            chapter_id: id,
        },
        title,
        image: kind == "image",
        origin: Origin::Attachment(attachment.to_string()),
    })
}

pub fn attachments(
    window: &gtk::ApplicationWindow,
    app: Rc<App>,
    body: &gtk::Box,
    source: String,
    item: Rc<Value>,
) {
    let Some(blocks) = item["blocks"]
        .as_array()
        .or_else(|| item["media"].as_array())
    else {
        return;
    };
    let mut buttons = Vec::new();
    let mut frames = Vec::new();
    let work = text(&item, "id");
    let preview = item["locked"] == true || item["previewOnly"] == true;
    for (index, block) in blocks.iter().enumerate() {
        if block["type"] == "text" {
            if let Some(text) = block["text"].as_str() {
                paragraph(body, text);
            }
        } else if let Some(entry) = frame(&app, &source, &work, block, index, preview) {
            let button = gtk::Button::with_label(&entry.title);
            body.append(&button);
            buttons.push(button);
            frames.push(entry);
        }
    }
    connect_frames(window, app.clone(), frames, buttons);
    if item["mediaKind"] == "article"
        || item["downloadScope"].is_object()
        || item["media"].is_array() && !blocks.is_empty()
    {
        let target = window.downgrade();
        let save = gtk::Button::with_label(&app.tr("下载"));
        save.connect_clicked(move |_| {
            if let Some(w) = target.upgrade() {
                enqueue_bundle(&w, app.clone(), source.clone(), item.clone());
            }
        });
        body.append(&save);
    }
}

fn enqueue_bundle(window: &gtk::ApplicationWindow, app: Rc<App>, source: String, item: Rc<Value>) {
    let store = app.store.clone();
    let dir = app
        .pref("downloadDirectory")
        .as_str()
        .filter(|s| !s.is_empty())
        .map(std::path::PathBuf::from)
        .unwrap_or_else(|| app.data.join("downloads"));
    let scope = item["downloadScope"]
        .is_object()
        .then(|| item["downloadScope"].to_string());
    let book = DownloadBook {
        source,
        work: text(&item, "id"),
        title: item["title"]
            .as_str()
            .filter(|t| !t.trim().is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| text(&item, "id")),
        domain: item["contentDomain"].as_str().unwrap_or("other").to_owned(),
        media: item["mediaKind"].as_str().unwrap_or("mixed").to_owned(),
        cover: None,
        single_chapter_id: None,
    };
    let node = item["voiceRoot"]
        .is_object()
        .then(|| item["voiceRoot"].to_string());
    let weak = window.downgrade();
    glib::spawn_future_local(async move {
        let result = gio::spawn_blocking(move || {
            store.enqueue_attachment_bundle(book, node, scope, dir.to_string_lossy().into_owned())
        })
        .await;
        let ok = matches!(result, Ok(Ok(())));
        if ok {
            super::start_queue(&app);
        }
        if let Some(w) = weak.upgrade() {
            notice(
                &w,
                &app,
                if ok {
                    "已加入下载队列"
                } else {
                    "下载失败"
                },
            );
        }
    });
}
