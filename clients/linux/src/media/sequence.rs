use super::{
    child, notice,
    player::{self, Origin},
    voice, App,
};
use gtk::{gdk, gio, glib, prelude::*};
use park_ffi::{BrowseMethod, ChapterKey, Request, SourceFailure};
use serde_json::Value;
use std::{
    cell::{Cell, RefCell},
    collections::HashSet,
    rc::Rc,
};

pub(super) struct Frame {
    pub key: ChapterKey,
    pub title: String,
    pub origin: Origin,
    pub image: bool,
}

pub(super) struct Sequence {
    pub app: Rc<App>,
    pub frames: RefCell<Vec<Frame>>,
    pub next: RefCell<Option<Value>>,
    pub automatic: bool,
}

pub fn paged_short_videos(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    source: String,
    items: Rc<Vec<Value>>,
    next: Option<Value>,
) {
    let frames = clips(&app, &source, &items);
    if frames.is_empty() && next.is_none() {
        notice(parent, &app, "暂时没有更多短视频");
        return;
    }
    Rc::new(Sequence {
        app,
        frames: RefCell::new(frames),
        next: RefCell::new(next),
        automatic: true,
    })
    .show_short(parent, source);
}

fn clips(app: &App, source: &str, items: &[Value]) -> Vec<Frame> {
    let mut frames = Vec::new();
    for item in items.iter() {
        let Some(work) = item["id"].as_str().filter(|id| !id.is_empty()) else {
            continue;
        };
        let title = item["title"]
            .as_str()
            .filter(|t| !t.is_empty())
            .unwrap_or(work);
        if let Some(media) = item["media"].as_array() {
            for (i, attachment) in media.iter().enumerate() {
                if attachment["type"] != "video"
                    || !(attachment["url"].is_string()
                        || attachment["episodeId"].is_string()
                        || attachment["resource"].is_object())
                {
                    continue;
                }
                let Some(mut frame) =
                    voice::frame(app, source, work, attachment, i, item["locked"] == true)
                else {
                    continue;
                };
                frame.title = format!("{title} · {}", frame.title);
                frames.push(frame);
            }
        } else {
            let chapter = item["singleChapterId"]
                .as_str()
                .filter(|id| !id.is_empty())
                .unwrap_or("_");
            frames.push(Frame {
                key: ChapterKey {
                    source: source.to_owned(),
                    work_id: work.to_owned(),
                    chapter_id: chapter.to_owned(),
                },
                title: title.to_owned(),
                origin: Origin::Online,
                image: false,
            });
        }
    }
    frames
}

impl Sequence {
    pub fn show(self: &Rc<Self>, parent: &gtk::ApplicationWindow, index: usize) {
        let source = match self.frames.borrow().get(index) {
            Some(f) => f.key.source.clone(),
            None => return,
        };
        self.start(parent, index, source);
    }

    fn show_short(self: &Rc<Self>, parent: &gtk::ApplicationWindow, source: String) {
        self.start(parent, 0, source)
    }

    fn start(self: &Rc<Self>, parent: &gtk::ApplicationWindow, index: usize, source: String) {
        let title = self
            .frames
            .borrow()
            .get(index)
            .map(|f| f.title.clone())
            .unwrap_or_else(|| self.app.tr("短视频"));
        let window = child(
            parent,
            &title,
            if self.automatic { 480 } else { 860 },
            if self.automatic { 720 } else { 540 },
        );
        let cursor = Rc::new(Cursor {
            sequence: self.clone(),
            source,
            visited: RefCell::default(),
            window: window.downgrade(),
            index: Cell::new(index),
        });
        cursor.display(index);
        window.present();
    }
}

struct Cursor {
    sequence: Rc<Sequence>,
    source: String,
    visited: RefCell<HashSet<String>>,
    window: glib::WeakRef<gtk::ApplicationWindow>,
    index: Cell<usize>,
}

impl Cursor {
    fn step(self: &Rc<Self>, delta: isize) {
        if let Some(next) = self.index.get().checked_add_signed(delta) {
            self.display(next);
        }
    }
    fn display(self: &Rc<Self>, index: usize) {
        let seq = &self.sequence;
        let entries = seq.frames.borrow();
        let Some(frame) = entries.get(index) else {
            if index == entries.len() && seq.automatic {
                self.load(index, 0);
            }

            return;
        };
        let Some(window) = self.window.upgrade() else {
            return;
        };
        self.index.set(index);
        let more = index + 1 < entries.len() || seq.next.borrow().is_some();
        // Removing the previous page releases its pipeline and cancels pending decoding.
        let root = gtk::Box::new(gtk::Orientation::Vertical, 4);
        window.set_child(Some(&root));
        window.set_title(Some(&frame.title));
        let body = gtk::Box::new(gtk::Orientation::Vertical, 4);
        body.set_vexpand(true);
        root.append(&body);
        if frame.image {
            voice::mount_preview(
                &body,
                seq.app.clone(),
                frame.key.clone(),
                "image".into(),
                frame.origin.clone(),
            );
        } else {
            let next = if seq.automatic && more {
                let cursor = self.clone();
                Some(Box::new(move || cursor.step(1)) as Box<dyn Fn()>)
            } else {
                None
            };
            player::mount(
                &window,
                &body,
                seq.app.clone(),
                frame.key.clone(),
                frame.title.clone(),
                frame.origin.clone(),
                Vec::new(),
                next,
            );
        }
        if entries.len() > 1 || more {
            let nav = gtk::Box::new(gtk::Orientation::Horizontal, 8);
            nav.set_halign(gtk::Align::Center);
            let prev = gtk::Button::with_label(&seq.app.tr(if seq.automatic {
                "上一集"
            } else {
                "上一页"
            }));
            let next = gtk::Button::with_label(&seq.app.tr(if seq.automatic {
                "下一集"
            } else {
                "下一页"
            }));
            prev.set_sensitive(index > 0);
            next.set_sensitive(more);
            let cursor = self.clone();
            prev.connect_clicked(move |_| cursor.step(-1));
            let cursor = self.clone();
            next.connect_clicked(move |_| cursor.step(1));
            nav.append(&prev);
            nav.append(&gtk::Label::new(Some(&format!(
                "{} / {}",
                index + 1,
                entries.len()
            ))));
            nav.append(&next);
            root.append(&nav);
            let cursor = self.clone();
            let wheel = gtk::EventControllerScroll::new(
                gtk::EventControllerScrollFlags::BOTH_AXES
                    | gtk::EventControllerScrollFlags::DISCRETE,
            );
            wheel.connect_scroll(move |_, dx, dy| {
                let delta = if dy.abs() > dx.abs() { dy } else { dx };
                if delta == 0. {
                    return glib::Propagation::Proceed;
                }
                cursor.step(if delta > 0. { 1 } else { -1 });
                glib::Propagation::Stop
            });
            root.add_controller(wheel);
        }
        let keys = gtk::EventControllerKey::new();
        keys.set_propagation_phase(gtk::PropagationPhase::Capture);
        let cursor = self.clone();
        let image = frame.image;
        keys.connect_key_pressed(move |_, key, _, _| {
            match key {
                gdk::Key::Page_Up | gdk::Key::Up => cursor.step(-1),
                gdk::Key::Page_Down | gdk::Key::Down => cursor.step(1),
                gdk::Key::Left if image => cursor.step(-1),
                gdk::Key::Right if image => cursor.step(1),
                gdk::Key::Escape => {
                    if let Some(w) = cursor.window.upgrade() {
                        if w.is_fullscreen() {
                            w.unfullscreen()
                        } else {
                            w.close()
                        }
                    }
                }
                _ => return glib::Propagation::Proceed,
            }
            glib::Propagation::Stop
        });
        root.add_controller(keys);
        body.set_focusable(true);
        body.grab_focus();
    }
}

impl Cursor {
    fn load(self: &Rc<Self>, index: usize, empty: u8) {
        let Some(window) = self.window.upgrade() else {
            return;
        };
        let Some(mut page) = self.sequence.next.borrow().clone() else {
            return;
        };
        let app = &self.sequence.app;
        let body = gtk::Box::new(gtk::Orientation::Vertical, 8);
        body.set_valign(gtk::Align::Center);
        body.set_halign(gtk::Align::Center);
        let status = gtk::Label::new(Some(&app.tr("加载中…")));
        body.append(&status);
        let retry = gtk::Button::with_label(&app.tr("重试"));
        let cursor = self.clone();
        retry.connect_clicked(move |_| cursor.load(index, 0));
        retry.set_visible(false);
        body.append(&retry);
        if index > 0 {
            let cursor = self.clone();
            let back = gtk::Button::with_label(&app.tr("上一集"));
            back.connect_clicked(move |_| cursor.display(index - 1));
            body.append(&back);
        }
        let cancel = Request::new();
        let token = cancel.clone();
        body.connect_unrealize(move |_| cancel.cancel());
        window.set_child(Some(&body));
        let target = body.downgrade();
        let service = app.service.clone();
        let site = self.source.clone();
        let cursor = self.clone();
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || {
                let method = match page["method"].as_str() {
                    Some("feed") => BrowseMethod::Feed,
                    Some("search") => BrowseMethod::Search,
                    Some("album") => BrowseMethod::SubscriptionMedia,
                    Some("posts") => BrowseMethod::SubscriptionPosts,
                    _ => return Err(SourceFailure::Unsupported),
                };
                let next = page["cursor"].clone();
                let args = &mut page["args"];
                let options = args
                    .as_array_mut()
                    .and_then(|a| a.last_mut())
                    .filter(|v| v.is_object())
                    .ok_or(SourceFailure::Parse)?;
                options["page"] =
                    Value::from(options["page"].as_u64().unwrap_or(1).saturating_add(1));
                options["cursor"] = next;
                let result = service.browse(site, method, args.to_string(), token)?;
                let data: Value = serde_json::from_str(
                    &result.content.ok_or(SourceFailure::ConfirmationRequired)?,
                )
                .map_err(|_| SourceFailure::Parse)?;
                Ok((data, page))
            })
            .await;
            if !target.upgrade().is_some_and(|b| b.is_realized()) {
                return;
            }
            let seq = &cursor.sequence;
            let fail = |key: &str| {
                status.set_label(&seq.app.tr(key));
                retry.set_visible(true);
            };
            let (data, mut page) = match result {
                Ok(Ok(v)) => v,
                Ok(Err(SourceFailure::LoginRequired)) => return fail("需要登录"),
                Ok(Err(SourceFailure::ConfirmationRequired)) => return fail("站点验证暂未完成"),
                _ => return fail("加载失败"),
            };
            let next = &data["cursor"];
            if !page["cursor"].is_null() {
                cursor
                    .visited
                    .borrow_mut()
                    .insert(page["cursor"].to_string());
            }
            let more = data["hasNext"] == true
                && (next.is_null() || !cursor.visited.borrow().contains(&next.to_string()));
            page["cursor"] = next.clone();
            seq.next.replace(more.then_some(page));
            let items: Vec<_> = data["items"]
                .as_array()
                .into_iter()
                .flatten()
                .chain(
                    data["sections"]
                        .as_array()
                        .into_iter()
                        .flatten()
                        .flat_map(|v| v["items"].as_array().into_iter().flatten()),
                )
                .filter(|v| !super::is_blocked(&seq.app, &cursor.source, v))
                .cloned()
                .collect();
            let mut entries = seq.frames.borrow_mut();
            let mut seen: HashSet<_> = entries
                .iter()
                .map(|e| (e.key.work_id.clone(), e.key.chapter_id.clone()))
                .collect();
            for frame in clips(&seq.app, &cursor.source, &items) {
                if seen.insert((frame.key.work_id.clone(), frame.key.chapter_id.clone())) {
                    entries.push(frame);
                }
            }
            let loaded = entries.len() > index;
            drop(entries);
            if loaded {
                cursor.display(index);
            } else if !more {
                status.set_label(&seq.app.tr("暂时没有更多短视频"));
            } else if empty < 3 {
                cursor.load(index, empty + 1);
            } else {
                fail("当前页没有可显示的短视频，可继续加载");
            }
        });
    }
}
