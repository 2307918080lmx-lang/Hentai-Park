use super::*;
use park_ffi::{ChapterImages, PageImage, PageTurn, StorageError};
use std::{
    cell::Cell,
    time::{SystemTime, UNIX_EPOCH},
};
mod strip;
mod text;

// Decoding is CPU- and I/O-bound. Only the immutable pixel buffer crosses
// threads. GTK owns the texture and drops it as soon as the page changes.
pub(super) struct Pixels {
    width: i32,
    height: i32,
    stride: usize,
    alpha: bool,
    bytes: glib::Bytes,
    pub(super) metadata: String,
}

impl Pixels {
    pub(super) fn decode(image: Arc<PageImage>, thumbnail: bool) -> UiResult<Self> {
        Self::decode_region(image, thumbnail, None)
    }
    pub(super) fn decode_region(
        image: Arc<PageImage>,
        thumbnail: bool,
        region: Option<[u32; 4]>,
    ) -> UiResult<Self> {
        Self::decode_cover(image, thumbnail, region, false)
    }
    pub(super) fn decode_cover(
        image: Arc<PageImage>,
        thumbnail: bool,
        region: Option<[u32; 4]>,
        blur: bool,
    ) -> UiResult<Self> {
        let path = image.path().map_err(|_| "加载失败")?;
        let open = || {
            image::ImageReader::open(&path)
                .and_then(|r| r.with_guessed_format())
                .map_err(|_| "无法读取文件，请重试")
        };
        let source = open()?;
        let format = source
            .format()
            .and_then(|f| f.extensions_str().first().copied())
            .unwrap_or("image");
        let (w, h) = source.into_dimensions().map_err(|_| {
            image.invalidate();
            "服务器返回的不是图片"
        })?;
        if w == 0 || h == 0 || u64::from(w) * u64::from(h) > 64_000_000 {
            return Err("服务器返回的不是图片");
        }
        let bitmap = open()?.decode().map_err(|_| {
            image.invalidate();
            "服务器返回的不是图片"
        })?;
        let bitmap = if let Some([x, y, width, height]) = region {
            if width == 0
                || height == 0
                || x.checked_add(width).is_none_or(|right| right > w)
                || y.checked_add(height).is_none_or(|bottom| bottom > h)
            {
                return Err("服务器返回的不是图片");
            }
            bitmap.crop_imm(x, y, width, height)
        } else {
            bitmap
        };
        let bitmap = if blur {
            bitmap.thumbnail(28, 32).blur(2.8)
        } else if thumbnail {
            bitmap.thumbnail(640, 720)
        } else {
            bitmap
        };
        let width = bitmap.width() as i32;
        let height = bitmap.height() as i32;
        let alpha = bitmap.color().has_alpha();
        let (stride, bytes) = if alpha {
            (4, bitmap.into_rgba8().into_raw())
        } else {
            (3, bitmap.into_rgb8().into_raw())
        };
        Ok(Self {
            width,
            height,
            stride: width as usize * stride,
            alpha,
            bytes: glib::Bytes::from_owned(bytes),
            metadata: format!("{} · {} × {}", format.to_uppercase(), w, h),
        })
    }
    pub(super) fn texture(self) -> gdk::MemoryTexture {
        let format = if self.alpha {
            gdk::MemoryFormat::R8g8b8a8
        } else {
            gdk::MemoryFormat::R8g8b8
        };
        gdk::MemoryTexture::new(self.width, self.height, format, &self.bytes, self.stride)
    }
}

pub fn offline_reader(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
) {
    open_reader(parent, app, key, title, true);
}

pub fn offline_novel(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
) {
    novel(parent, app, key, title, true);
}

fn reader_window(
    parent: &gtk::ApplicationWindow,
    title: &str,
    keep_screen_on: bool,
) -> gtk::Window {
    let window = gtk::Window::builder()
        .title(title)
        .transient_for(parent)
        .destroy_with_parent(true)
        .modal(true)
        .default_width(900)
        .default_height(720)
        .build();
    if keep_screen_on {
        if let Some(application) = parent.application() {
            let cookie = application.inhibit(
                Some(parent),
                gtk::ApplicationInhibitFlags::IDLE,
                Some("HentaiPark reader"),
            );
            if cookie != 0 {
                window.connect_close_request(move |_| {
                    application.uninhibit(cookie);
                    glib::Propagation::Proceed
                });
            }
        }
    }
    window
}

pub(super) fn open_reader(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
) {
    let window = reader_window(parent, &title, app.pref_bool("keepScreenOn"));
    let content = column(8);
    window.set_child(Some(&content));
    let scope = Scope::default();
    let s = scope.clone();
    window.connect_unrealize(move |_| s.cancel());
    load_chapter(window.clone(), content, scope, app, key, title, offline);
    window.present();
}

fn load_chapter(
    window: gtk::Window,
    content: gtk::Box,
    scope: Scope,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
) {
    loading(&content, &app);
    let (store, service, identity) = (app.store.clone(), app.service.clone(), key.clone());
    let cache = app.cache.to_string_lossy().into_owned();
    scope.clone().run(
        move |r| {
            let images = match store.chapter_images(identity.clone(), cache) {
                Ok(images) => images,
                Err(StorageError::UnavailableDownload) if !offline => service
                    .comic_chapter(store.clone(), identity.clone(), r)
                    .map_err(source_error)?,
                Err(_) => return Err("加载失败"),
            };
            let mode = store
                .reader_mode(identity.clone())
                .map_err(|_| "加载失败")?;
            let index = store
                .read(identity)
                .map_err(|_| "加载失败")?
                .map(|p| p.page_index)
                .unwrap_or_default();
            Ok((images, index, mode))
        },
        move |result| match result {
            Ok((images, index, mode)) => {
                let count = images.count();
                if count <= 0 {
                    clear(&content);
                    content.append(&label(&app.tr("暂无内容")));
                    return;
                }
                let mode = mode
                    .or_else(|| app.pref("readerMode").as_i64().map(|n| n as i32))
                    .unwrap_or(1);
                if mode == 0 {
                    strip::show(
                        window, content, scope, app, key, title, images, index, offline,
                    );
                    return;
                }
                clear(&content);
                let tools = row(8);
                margins(&tools, 6);
                tools.set_halign(gtk::Align::Center);
                content.append(&tools);
                let picture = gtk::Picture::new();
                let picture2 = gtk::Picture::new();
                picture.set_can_shrink(true);
                picture2.set_can_shrink(true);
                picture2.set_visible(false);
                let pictures = row(4);
                pictures.set_halign(gtk::Align::Center);
                pictures.append(&picture);
                pictures.append(&picture2);
                let viewport = gtk::ScrolledWindow::builder()
                    .hexpand(true)
                    .vexpand(true)
                    .child(&pictures)
                    .build();
                content.append(&viewport);
                let message = column(4);
                content.append(&message);
                let spin = gtk::SpinButton::with_range(1.0, count as f64, 1.0);
                spin.set_value((index.clamp(0, i64::from(count - 1)) + 1) as f64);
                let prev = gtk::Button::with_label(&app.tr("上一页"));
                let next = gtk::Button::with_label(&app.tr("下一页"));
                tools.append(&prev);
                tools.append(&spin);
                tools.append(&label(&format!("/ {count}")));
                tools.append(&next);
                {
                    let (w, c, s, a, k, t) = (
                        window.clone(),
                        content.clone(),
                        scope.clone(),
                        app.clone(),
                        key.clone(),
                        title.clone(),
                    );
                    tools.append(&button(&a.tr("上下滚动（条漫）"), move || {
                        switch_mode(
                            w.clone(),
                            c.clone(),
                            s.clone(),
                            a.clone(),
                            k.clone(),
                            t.clone(),
                            offline,
                            0,
                        )
                    }));
                }
                let reader = Rc::new(Reader {
                    app: app.clone(),
                    key,
                    title,
                    scope,
                    images,
                    picture,
                    picture2,
                    message,
                    prev: prev.clone(),
                    next: next.clone(),
                    zoom: Cell::new(1.0),
                    index: Cell::new(index as i32),
                    dual: Cell::new(false),
                });
                let zoom_out = gtk::Button::with_label("−");
                let zoom_in = gtk::Button::with_label("+");
                let zoom_reset = gtk::Button::with_label(&app.tr("重置缩放"));
                let dual = gtk::ToggleButton::with_label(&app.tr("双页"));
                for button in [&zoom_out, &zoom_in, &zoom_reset] {
                    button.set_tooltip_text(Some(&app.tr("缩放")));
                    tools.append(button);
                }
                {
                    let r = reader.clone();
                    zoom_out.connect_clicked(move |_| {
                        r.set_zoom(r.zoom.get() - 0.1);
                        show_image(r.clone(), r.index.get());
                    });
                }
                {
                    let r = reader.clone();
                    zoom_in.connect_clicked(move |_| {
                        r.set_zoom(r.zoom.get() + 0.1);
                        show_image(r.clone(), r.index.get());
                    });
                }
                {
                    let r = reader.clone();
                    zoom_reset.connect_clicked(move |_| {
                        r.set_zoom(1.0);
                        show_image(r.clone(), r.index.get());
                    });
                }
                dual.set_tooltip_text(Some(&app.tr("双页阅读")));
                tools.append(&dual);
                {
                    let r = reader.clone();
                    dual.connect_toggled(move |button| {
                        r.dual.set(button.is_active());
                        show_image(r.clone(), r.index.get());
                    });
                }
                {
                    let r = reader.clone();
                    let s = spin.clone();
                    prev.connect_clicked(move |_| {
                        s.set_value(s.value() - if r.dual.get() { 2. } else { 1. });
                    });
                }
                {
                    let r = reader.clone();
                    let s = spin.clone();
                    next.connect_clicked(move |_| {
                        s.set_value(s.value() + if r.dual.get() { 2. } else { 1. });
                    });
                }
                let r = reader.clone();
                spin.connect_value_changed(move |s| show_image(r.clone(), s.value_as_int() - 1));
                let keys = gtk::EventControllerKey::new();
                let weak = window.downgrade();
                let s = spin.clone();
                let weak_reader = Rc::downgrade(&reader);
                keys.connect_key_pressed(move |_, key, _, flags| {
                    let Some(w) = weak.upgrade() else {
                        return glib::Propagation::Proceed;
                    };
                    if key == gdk::Key::Escape {
                        if w.is_fullscreen() {
                            w.unfullscreen()
                        } else {
                            w.close()
                        }
                    } else if key == gdk::Key::F11 {
                        if w.is_fullscreen() {
                            w.unfullscreen()
                        } else {
                            w.fullscreen()
                        }
                    } else if key == gdk::Key::plus || key == gdk::Key::equal {
                        if let Some(reader) = weak_reader.upgrade() {
                            reader.set_zoom(reader.zoom.get() + 0.1);
                            show_image(reader.clone(), reader.index.get());
                        }
                        return glib::Propagation::Stop;
                    } else if key == gdk::Key::minus {
                        if let Some(reader) = weak_reader.upgrade() {
                            reader.set_zoom(reader.zoom.get() - 0.1);
                            show_image(reader.clone(), reader.index.get());
                        }
                        return glib::Propagation::Stop;
                    } else if !flags.is_empty() || s.has_focus() {
                        return glib::Propagation::Proceed;
                    } else if key == gdk::Key::Page_Down
                        || key == gdk::Key::space
                        || key
                            == if mode == 2 {
                                gdk::Key::Left
                            } else {
                                gdk::Key::Right
                            }
                    {
                        let step = weak_reader
                            .upgrade()
                            .filter(|r| r.dual.get())
                            .map_or(1., |_| 2.);
                        s.set_value(s.value() + step)
                    } else if matches!(key, gdk::Key::Left | gdk::Key::Right | gdk::Key::Page_Up) {
                        let step = weak_reader
                            .upgrade()
                            .filter(|r| r.dual.get())
                            .map_or(1., |_| 2.);
                        s.set_value(s.value() - step)
                    } else {
                        return glib::Propagation::Proceed;
                    }
                    glib::Propagation::Stop
                });
                window.add_controller(keys.clone());
                let weak = window.downgrade();
                spin.connect_unmap(move |_| {
                    if let Some(w) = weak.upgrade() {
                        w.remove_controller(&keys);
                    }
                });
                show_image(reader, spin.value_as_int() - 1);
            }
            Err(e) => {
                let c = content.clone();
                failure(&content, &app.clone(), e, move || {
                    load_chapter(
                        window.clone(),
                        c.clone(),
                        scope.clone(),
                        app.clone(),
                        key.clone(),
                        title.clone(),
                        offline,
                    )
                });
            }
        },
    );
}

fn switch_mode(
    window: gtk::Window,
    content: gtk::Box,
    scope: Scope,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
    mode: i32,
) {
    scope.cancel();
    let store = app.store.clone();
    let identity = key.clone();
    scope.clone().run(
        move |_| {
            store
                .set_reader_mode(identity, Some(mode))
                .map_err(|_| "操作失败，请重试")
        },
        move |result| match result {
            Ok(()) => load_chapter(window, content, scope, app, key, title, offline),
            Err(e) => content.append(&label(&app.tr(e))),
        },
    );
}

fn save_position(
    app: &Rc<App>,
    key: &ChapterKey,
    title: &str,
    index: i64,
    count: i64,
    message: &gtk::Box,
) {
    if app.incognito() {
        return;
    }
    let turn = PageTurn {
        key: key.clone(),
        history_chapter_id: Some(key.chapter_id.clone()),
        chapter_title: Some(title.to_owned()),
        page_index: index,
        page_count: count,
        updated_ms: now(),
    };
    let store = app.store.clone();
    let hold = gio::Application::default().map(|a| a.hold());
    let message = message.downgrade();
    let app = app.clone();
    glib::spawn_future_local(async move {
        let saved = gio::spawn_blocking(move || store.turn_page(turn, Request::new())).await;
        if !matches!(saved, Ok(Ok(_))) {
            if let Some(m) = message.upgrade() {
                m.append(&label(&app.tr("操作失败，请重试")));
            }
        }
        drop(hold);
    });
}

struct Reader {
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    scope: Scope,
    images: Arc<ChapterImages>,
    picture: gtk::Picture,
    picture2: gtk::Picture,
    message: gtk::Box,
    prev: gtk::Button,
    next: gtk::Button,
    zoom: Cell<f64>,
    index: Cell<i32>,
    dual: Cell<bool>,
}

impl Reader {
    fn set_zoom(&self, value: f64) {
        self.zoom.set(value.clamp(0.5, 3.0));
    }
}

fn show_image(reader: Rc<Reader>, index: i32) {
    let count = reader.images.count();
    reader.index.set(index.clamp(0, count.saturating_sub(1)));
    reader.prev.set_sensitive(index > 0);
    reader.next.set_sensitive(index + 1 < count);
    reader.scope.cancel();
    reader.picture.set_paintable(gdk::Paintable::NONE);
    loading(&reader.message, &reader.app);
    let images = reader.images.clone();
    let dual = reader.dual.get();
    reader.scope.clone().run(
        move |r| {
            let first = Pixels::decode(
                images
                    .image(index, false, false, r.clone())
                    .map_err(|_| "加载失败")?,
                false,
            )?;
            let second = if dual && index + 1 < count {
                Some(Pixels::decode(
                    images
                        .image(index + 1, false, false, r)
                        .map_err(|_| "加载失败")?,
                    false,
                )?)
            } else {
                None
            };
            Ok((first, second))
        },
        move |result| match result {
            Ok((pixels, second)) => {
                clear(&reader.message);
                reader.picture.set_alternative_text(Some(&pixels.metadata));
                reader.picture.set_tooltip_text(Some(&pixels.metadata));
                reader.picture.set_size_request(
                    (pixels.width as f64 * reader.zoom.get()).round() as i32,
                    (pixels.height as f64 * reader.zoom.get()).round() as i32,
                );
                reader.picture.set_paintable(Some(&pixels.texture()));
                if let Some(second) = second {
                    reader.picture2.set_visible(true);
                    reader.picture2.set_alternative_text(Some(&second.metadata));
                    reader.picture2.set_tooltip_text(Some(&second.metadata));
                    reader.picture2.set_size_request(
                        (second.width as f64 * reader.zoom.get()).round() as i32,
                        (second.height as f64 * reader.zoom.get()).round() as i32,
                    );
                    reader.picture2.set_paintable(Some(&second.texture()));
                } else {
                    reader.picture2.set_visible(false);
                    reader.picture2.set_paintable(gdk::Paintable::NONE);
                }
                save_position(
                    &reader.app,
                    &reader.key,
                    &reader.title,
                    index.into(),
                    count.into(),
                    &reader.message,
                );
            }
            Err(e) => {
                let r = reader.clone();
                failure(&reader.message, &reader.app, e, move || {
                    show_image(r.clone(), index)
                });
            }
        },
    );
}

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

pub(super) fn novel(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
) {
    text::open(parent, app, key, title, offline);
}
