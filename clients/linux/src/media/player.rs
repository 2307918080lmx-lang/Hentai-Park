use super::{child, downloads, live, voice, App};
use gst::prelude::*;
use gtk::{gdk, gio, glib, prelude::*};
use park_ffi::{
    ChapterKey, DownloadBook, MediaPosition, OfflineChapter, PlaybackSession, Request,
    SourceFailure, VideoLines,
};
use std::{
    cell::{Cell, RefCell},
    rc::Rc,
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

fn message(error: &SourceFailure) -> &'static str {
    match error {
        SourceFailure::LoginRequired => "需要登录",
        SourceFailure::Unsupported => "该媒体暂不支持，请在原站打开",
        SourceFailure::Connection
        | SourceFailure::Network
        | SourceFailure::Dns
        | SourceFailure::ReceiveTimeout
        | SourceFailure::Timeout => "网络连接失败",
        _ => "加载失败",
    }
}

pub(super) fn choose_download(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    book: DownloadBook,
    chapter: OfflineChapter,
) {
    let window = child(parent, &app.tr("下载"), 360, 220);
    let list = gtk::Box::new(gtk::Orientation::Vertical, 6);
    let status = gtk::Label::new(Some(&app.tr("加载中…")));
    list.append(&status);
    window.set_child(Some(&gtk::ScrolledWindow::builder().child(&list).build()));
    let request = Request::new();
    let cancel = request.clone();
    window.connect_unrealize(move |_| cancel.cancel());
    let service = app.service.clone();
    let source = book.source.clone();
    let work = book.work.clone();
    let id = chapter.id.clone();
    let weak = window.downgrade();
    let parent = parent.downgrade();
    glib::spawn_future_local(async move {
        let result =
            gio::spawn_blocking(move || service.video_lines(source, work, id, request)).await;
        let Some(window) = weak.upgrade().filter(|w| w.is_visible()) else {
            return;
        };
        let lines = match result {
            Ok(Ok(lines)) if !lines.options().is_empty() => lines,
            Ok(Err(error)) => {
                status.set_text(&app.tr(message(&error)));
                return;
            }
            _ => {
                status.set_text(&app.tr("该媒体暂不支持，请在原站打开"));
                return;
            }
        };
        list.remove(&status);
        let pending = Rc::new(RefCell::new(Some((book, chapter))));
        for (index, option) in lines.options().into_iter().enumerate() {
            let button = gtk::Button::with_label(&option.label);
            let pending = pending.clone();
            let lines = lines.clone();
            let app = app.clone();
            let parent = parent.clone();
            let weak = window.downgrade();
            button.connect_clicked(move |_| {
                if let (Some((book, chapter)), Some(parent)) = (pending.take(), parent.upgrade()) {
                    downloads::submit(
                        &parent,
                        app.clone(),
                        book,
                        chapter,
                        Some((lines.clone(), index as u32)),
                    );
                }
                if let Some(window) = weak.upgrade() {
                    window.close();
                }
            });
            list.append(&button);
        }
    });
    window.present();
}

enum MediaRoute {
    Playback(Arc<PlaybackSession>),
    Post(Arc<park_ffi::PostVideo>),
}

impl MediaRoute {
    fn location(&self) -> Result<String, SourceFailure> {
        match self {
            Self::Playback(session) => Ok(session.local_url()),
            Self::Post(video) => video.location(),
        }
    }
}

struct Player {
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    origin: Origin,
    captions: Option<Rc<voice::Captions>>,
    next: Option<Box<dyn Fn()>>,
    pipeline: gst::Element,
    status: gtk::Label,
    clock: gtk::Label,
    seek: gtk::Scale,
    toggle: gtk::Button,
    retry: gtk::Button,
    choice: gtk::DropDown,
    request: RefCell<Arc<Request>>,
    route: RefCell<Option<MediaRoute>>,
    lines: RefCell<Option<Arc<VideoLines>>>,
    generation: Cell<u64>,
    closed: Cell<bool>,
    selecting: Cell<bool>,
    playing: Cell<bool>,
    resume: Cell<u64>,
    private: Cell<bool>,
    last_saved: Cell<Option<u64>>,
}

impl Player {
    fn save(&self) {
        if self.private.get() || self.route.borrow().is_none() || self.resume.get() != 0 {
            return;
        }
        let Some(position) = self.pipeline.query_position::<gst::ClockTime>() else {
            return;
        };
        let seconds = position.seconds();
        if self.last_saved.replace(Some(seconds)) == Some(seconds) {
            return;
        }
        let Ok(now) = SystemTime::now().duration_since(UNIX_EPOCH) else {
            return;
        };
        let payload = MediaPosition {
            key: self.key.clone(),
            chapter_title: self.title.clone(),
            seconds: seconds as i64,
            duration_seconds: self
                .pipeline
                .query_duration::<gst::ClockTime>()
                .map(|v| v.seconds() as i64),
            updated_ms: now.as_millis() as i64,
        };
        let store = self.app.store.clone();
        let origin = self.origin.clone();
        let hold = gio::Application::default().map(|application| application.hold());
        glib::spawn_future_local(async move {
            let _hold = hold;
            let _ = gio::spawn_blocking(move || match origin {
                Origin::Bundle(parent) => {
                    store.save_bundle_position(parent, payload, Request::new())
                }
                _ => store.save_position(payload, Request::new()),
            })
            .await;
        });
    }

    fn release(&self) {
        self.save();
        self.request.replace(Request::new()).cancel();
        self.generation.set(self.generation.get() + 1);
        if let Some(route) = self.route.take() {
            if let MediaRoute::Playback(session) = &route {
                session.revoke();
            }
            // An offline session owns a Tokio runtime. Its last reference can block on drop.
            gio::spawn_blocking(move || drop(route));
        }
        let _ = self.pipeline.set_state(gst::State::Null);
        self.playing.set(false);
        self.toggle.set_sensitive(false);
        self.seek.set_sensitive(false);
    }

    fn fail(&self, key: &str) {
        self.release();
        self.status.set_text(&self.app.tr(key));
        self.retry.set_visible(true);
    }

    fn refresh(self: &Rc<Self>) {
        self.release();
        self.retry.set_visible(false);
        self.status.set_text(&self.app.tr("加载中…"));
        self.choice.set_sensitive(false);
        self.lines.take();
        let id = self.generation.get();
        let weak = Rc::downgrade(self);
        let request = self.request.borrow().clone();
        let store = self.app.store.clone();
        let service = self.app.service.clone();
        let private = self.app.incognito();
        let key = self.key.clone();
        let origin = self.origin.clone();
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || {
                let resume = if private {
                    0
                } else {
                    store
                        .read(key.clone())
                        .ok()
                        .flatten()
                        .filter(|v| {
                            v.duration_seconds <= 0 || v.position_seconds + 2 < v.duration_seconds
                        })
                        .map_or(0, |v| v.position_seconds.max(0) as u64)
                };
                match origin {
                    Origin::Offline => Ok((
                        None,
                        Some(MediaRoute::Playback(store.offline_video(key, request)?)),
                        private,
                        resume,
                    )),
                    Origin::Bundle(parent) => Ok((
                        None,
                        Some(MediaRoute::Playback(store.offline_bundle_media(
                            parent,
                            key.chapter_id,
                            request,
                        )?)),
                        private,
                        resume,
                    )),
                    Origin::Attachment(raw) => Ok((
                        None,
                        Some(MediaRoute::Post(service.open_post_video(
                            key.source,
                            key.work_id,
                            key.chapter_id,
                            raw,
                            request,
                        )?)),
                        private,
                        resume,
                    )),
                    Origin::Online => Ok((
                        Some(service.video_lines(
                            key.source,
                            key.work_id,
                            key.chapter_id,
                            request,
                        )?),
                        None,
                        private,
                        resume,
                    )),
                }
            })
            .await;
            let Some(p) = weak.upgrade().filter(|p| p.generation.get() == id) else {
                return;
            };
            match result {
                Ok(Ok((lines, route, private, resume))) => {
                    p.private.set(private);
                    p.resume.set(resume);
                    if let Some(route) = route {
                        p.attach(route);
                    }
                    if let Some(lines) = lines {
                        let opts = lines.options();
                        if opts.is_empty() {
                            p.fail("该媒体暂不支持，请在原站打开");
                            return;
                        }
                        let titles: Vec<_> = opts.iter().map(|v| v.label.as_str()).collect();
                        let selected = opts.iter().position(|v| v.preferred).unwrap_or(0) as u32;
                        p.selecting.set(true);
                        p.choice.set_model(Some(&gtk::StringList::new(&titles)));
                        p.choice.set_selected(selected);
                        p.choice.set_visible(opts.len() > 1);
                        p.choice.set_sensitive(true);
                        p.lines.replace(Some(lines));
                        p.selecting.set(false);
                        p.select(selected);
                    }
                }
                Ok(Err(err)) => p.fail(message(&err)),
                Err(_) => p.fail("加载失败"),
            }
        });
    }

    fn select(self: &Rc<Self>, index: u32) {
        let Some(lines) = self.lines.borrow().clone() else {
            return;
        };
        if let Some(pos) = self.pipeline.query_position::<gst::ClockTime>() {
            self.resume.set(pos.seconds());
        }
        self.release();
        self.retry.set_visible(false);
        self.status.set_text(&self.app.tr("加载中…"));
        let weak = Rc::downgrade(self);
        let request = self.request.borrow().clone();
        let id = self.generation.get();
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || lines.play(index as i32, request)).await;
            let Some(p) = weak.upgrade().filter(|p| p.generation.get() == id) else {
                return;
            };
            match result {
                Ok(Ok(route)) => p.attach(MediaRoute::Playback(route)),
                Ok(Err(err)) => p.fail(message(&err)),
                Err(_) => p.fail("加载失败"),
            }
        });
    }

    fn attach(&self, route: MediaRoute) {
        let Ok(uri) = route.location() else {
            self.fail("加载失败");
            return;
        };
        self.pipeline.set_property("uri", uri);
        self.route.replace(Some(route));
        if self.pipeline.set_state(gst::State::Playing).is_err() {
            self.fail("加载失败");
            return;
        }
        self.playing.set(true);
        self.toggle.set_sensitive(true);
        self.toggle.set_label(&self.app.tr("暂停"));
    }

    fn toggle(&self) {
        if self.route.borrow().is_none() {
            return;
        }
        let play = !self.playing.get();
        if self
            .pipeline
            .set_state(if play {
                gst::State::Playing
            } else {
                gst::State::Paused
            })
            .is_err()
        {
            self.fail("加载失败");
            return;
        }
        self.playing.set(play);
        self.toggle
            .set_label(&self.app.tr(if play { "暂停" } else { "播放" }));
        if !play {
            self.save();
        }
    }

    fn seek_to(&self, seconds: u64) -> bool {
        self.pipeline
            .seek_simple(
                gst::SeekFlags::FLUSH | gst::SeekFlags::KEY_UNIT,
                gst::ClockTime::from_seconds(seconds),
            )
            .is_ok()
    }

    fn tick(&self) {
        if self.route.borrow().is_none() {
            return;
        }
        let bus = self.pipeline.bus().expect("playbin bus");
        while let Some(msg) = bus.pop() {
            match msg.view() {
                gst::MessageView::Error(_) => {
                    self.fail("加载失败");
                    return;
                }
                gst::MessageView::Eos(_) => {
                    if let Some(next) = &self.next {
                        next();
                        return;
                    }
                    self.save();
                    let _ = self.pipeline.set_state(gst::State::Paused);
                    self.seek_to(0);
                    self.playing.set(false);
                    self.toggle.set_label(&self.app.tr("播放"));
                }
                gst::MessageView::AsyncDone(_) => {
                    let resume = self.resume.replace(0);
                    if resume > 0 {
                        self.seek_to(resume);
                    }
                    self.status.set_text("");
                }
                _ => {}
            }
        }
        let Some(position) = self.pipeline.query_position::<gst::ClockTime>() else {
            return;
        };
        let seconds = position.seconds();
        if let Some(captions) = &self.captions {
            captions.tick(position.mseconds() as i64);
        }
        let duration = self
            .pipeline
            .query_duration::<gst::ClockTime>()
            .map(|t| t.seconds())
            .unwrap_or(0);
        self.seek.set_sensitive(duration > 0);
        self.seek.set_range(0., duration.max(1) as f64);
        self.seek.set_value(seconds as f64);
        self.clock.set_text(&format!(
            "{}:{:02} / {}:{:02}",
            seconds / 60,
            seconds % 60,
            duration / 60,
            duration % 60
        ));
        if seconds > 0 && seconds % 5 == 0 {
            self.save();
        }
    }
}

pub fn open_video(parent: &gtk::ApplicationWindow, app: Rc<App>, key: ChapterKey, title: String) {
    open(parent, app, key, title, Origin::Online, Vec::new());
}

pub(super) fn open_offline(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
) {
    open(parent, app, key, title, Origin::Offline, Vec::new());
}

#[derive(Clone)]
pub(super) enum Origin {
    Online,
    Offline,
    Bundle(ChapterKey),
    Attachment(String),
}

fn fullscreen(window: &gtk::ApplicationWindow) {
    if window.is_fullscreen() {
        window.unfullscreen();
    } else {
        window.fullscreen();
    }
}

pub(super) fn open(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    origin: Origin,
    subtitles: Vec<(String, String)>,
) {
    let window = child(parent, &title, 860, 540);
    let outer = gtk::Box::new(gtk::Orientation::Vertical, 4);
    window.set_child(Some(&outer));
    mount(&window, &outer, app, key, title, origin, subtitles, None);
    window.present();
}

#[allow(clippy::too_many_arguments)]
pub(super) fn mount(
    window: &gtk::ApplicationWindow,
    outer: &gtk::Box,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    origin: Origin,
    subtitles: Vec<(String, String)>,
    next: Option<Box<dyn Fn()>>,
) {
    if gst::init().is_err() {
        outer.append(&gtk::Label::new(Some(&app.tr("加载失败"))));
        return;
    }
    let (Ok(pipeline), Ok(sink)) = (
        gst::ElementFactory::make("playbin3").build(),
        gst::ElementFactory::make("gtk4paintablesink").build(),
    ) else {
        outer.append(&gtk::Label::new(Some(
            &app.tr("该媒体暂不支持，请在原站打开"),
        )));
        return;
    };
    let controls = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let picture = gtk::Picture::for_paintable(&sink.property::<gdk::Paintable>("paintable"));
    picture.set_vexpand(true);
    picture.set_hexpand(true);
    picture.set_can_shrink(true);
    pipeline.set_property("video-sink", &sink);
    let toggle = gtk::Button::with_label(&app.tr("播放"));
    let full = gtk::Button::with_label(&app.tr("全屏"));
    let retry = gtk::Button::with_label(&app.tr("重试"));
    let seek = gtk::Scale::with_range(gtk::Orientation::Horizontal, 0.0, 1.0, 1.0);
    seek.set_draw_value(false);
    seek.set_hexpand(true);
    let choice = gtk::DropDown::from_strings(&[]);
    choice.set_visible(false);
    let status = gtk::Label::new(None);
    let clock = gtk::Label::new(None);
    let volume = gtk::VolumeButton::new();
    volume.set_value(1.0);
    volume.set_tooltip_text(Some(&app.tr("音量")));
    outer.append(&picture);
    let captions = (!subtitles.is_empty())
        .then(|| voice::Captions::install(window, outer, &app, &key, &origin, subtitles));
    if matches!(origin, Origin::Online) {
        live::install(window, outer, &app, &key);
    }
    outer.append(&status);
    outer.append(&seek);
    for button in [&toggle, &retry, &full] {
        controls.append(button);
    }
    controls.append(&volume);
    controls.append(&clock);
    outer.append(&controls);
    outer.append(&choice);
    let player = Rc::new(Player {
        app,
        key,
        title,
        origin,
        captions,
        next,
        pipeline,
        status,
        clock,
        seek: seek.clone(),
        toggle: toggle.clone(),
        retry: retry.clone(),
        choice: choice.clone(),
        request: RefCell::new(Request::new()),
        route: Default::default(),
        lines: Default::default(),
        generation: Cell::new(0),
        closed: Cell::new(false),
        selecting: Cell::new(false),
        playing: Cell::new(false),
        resume: Cell::new(0),
        private: Cell::new(true),
        last_saved: Cell::new(None),
    });
    let weak = Rc::downgrade(&player);
    toggle.connect_clicked(move |_| {
        if let Some(p) = weak.upgrade() {
            p.toggle();
        }
    });
    let weak = Rc::downgrade(&player);
    retry.connect_clicked(move |_| {
        if let Some(p) = weak.upgrade() {
            p.refresh();
        }
    });
    let weak = Rc::downgrade(&player);
    choice.connect_selected_notify(move |select| {
        if let Some(p) = weak.upgrade().filter(|p| !p.selecting.get()) {
            p.select(select.selected());
        }
    });
    let weak = Rc::downgrade(&player);
    seek.connect_change_value(move |_, _, value| {
        if let Some(p) = weak.upgrade() {
            p.seek_to(value.max(0.) as u64);
        }
        glib::Propagation::Proceed
    });
    let weak = Rc::downgrade(&player);
    volume.connect_value_changed(move |_, value| {
        if let Some(p) = weak.upgrade() {
            p.pipeline.set_property("volume", value);
        }
    });
    let win = window.downgrade();
    full.connect_clicked(move |_| {
        if let Some(w) = win.upgrade() {
            fullscreen(&w);
        }
    });
    let keys = gtk::EventControllerKey::new();
    let win = window.downgrade();
    let weak = Rc::downgrade(&player);
    keys.connect_key_pressed(move |_, key, _, _| {
        let (Some(w), Some(p)) = (win.upgrade(), weak.upgrade()) else {
            return glib::Propagation::Proceed;
        };
        match key {
            gdk::Key::space | gdk::Key::k => p.toggle(),
            gdk::Key::f => fullscreen(&w),
            gdk::Key::Escape if w.is_fullscreen() => w.unfullscreen(),
            gdk::Key::Escape => w.close(),
            gdk::Key::Left | gdk::Key::Right => {
                if let Some(pos) = p.pipeline.query_position::<gst::ClockTime>() {
                    p.seek_to(if key == gdk::Key::Left {
                        pos.seconds().saturating_sub(10)
                    } else {
                        pos.seconds() + 10
                    });
                }
            }
            _ => return glib::Propagation::Proceed,
        }
        glib::Propagation::Stop
    });
    outer.add_controller(keys);
    let weak = Rc::downgrade(&player);
    glib::timeout_add_local(Duration::from_millis(200), move || {
        let Some(p) = weak.upgrade().filter(|p| !p.closed.get()) else {
            return glib::ControlFlow::Break;
        };
        p.tick();
        glib::ControlFlow::Continue
    });
    player.refresh();
    outer.connect_unrealize(move |_| {
        player.closed.set(true);
        player.release();
    });
}
