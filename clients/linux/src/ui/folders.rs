//! References and filenames never enter portable backups. Each book is read
//! directly from its local directory, so edits don't change its identity.
use super::*;
use std::{
    cell::Cell,
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
    sync::Mutex,
};
type Roots = BTreeMap<String, BTreeMap<String, String>>;
const IO: &str = "无法读取文件，请重试";
const ACCESS: &str = "请重新选择文件夹以授予读取权限";

fn index(data: &Path, change: impl FnOnce(&mut Roots) -> bool) -> UiResult<Roots> {
    static LOCK: Mutex<()> = Mutex::new(());
    let _guard = LOCK.lock().map_err(|_| IO)?;
    let path = data.join("folder-books.json");
    let mut roots = match fs::read(&path) {
        Ok(raw) => serde_json::from_slice(&raw).map_err(|_| IO)?,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Roots::new(),
        _ => return Err(IO),
    };
    if change(&mut roots) {
        let tmp = tempfile::NamedTempFile::new_in(data).map_err(|_| IO)?;
        serde_json::to_writer(tmp.as_file(), &roots).map_err(|_| IO)?;
        tmp.as_file().sync_all().map_err(|_| IO)?;
        tmp.persist(path).map_err(|_| IO)?;
    }
    Ok(roots)
}

fn scan(folder: &Path, books: bool) -> UiResult<Vec<String>> {
    if folder.canonicalize().map_err(|_| ACCESS)? != folder {
        return Err(ACCESS);
    }
    let mut entries = vec![];
    for item in fs::read_dir(folder).map_err(|_| ACCESS)? {
        let item = item.map_err(|_| IO)?;
        let kind = item.file_type().map_err(|_| IO)?;
        let Ok(name) = item.file_name().into_string() else {
            continue;
        };
        if name.starts_with('.') {
            continue;
        }
        if (books && kind.is_dir())
            || (!books
                && kind.is_file()
                && matches!(
                    item.path()
                        .extension()
                        .and_then(|e| e.to_str())
                        .unwrap_or("")
                        .to_ascii_lowercase()
                        .as_str(),
                    "jpg" | "jpeg" | "png" | "bmp" | "gif" | "webp"
                ))
        {
            entries.push(name);
        }
    }
    entries.sort_by_cached_key(|name| glib::FilenameCollationKey::from(name.as_str()));
    Ok(entries)
}

pub(super) fn open(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("只读文件夹"), false);
    page.body.append(&label(
        &shell.tr("选择漫画所在的父文件夹，每个子文件夹为一本漫画。"),
    ));
    let out = column(8);
    let (s, p, target) = (shell.clone(), page.clone(), out.clone());
    page.body.append(&button(&shell.tr("添加文件夹"), move || {
        let (s, p, out) = (s.clone(), p.clone(), target.clone());
        let token = p.scope.token();
        glib::spawn_future_local(async move {
            let dialog = gtk::FileDialog::builder().title(s.tr("添加文件夹")).build();
            let Some(path) = dialog
                .select_folder_future(Some(&s.window))
                .await
                .ok()
                .and_then(|f| f.path())
            else {
                return;
            };
            if p.scope.current(&token) {
                reload(s, p, out, Some((path, true)));
            }
        });
    }));
    page.body.append(&out);
    reload(shell, page, out, None);
}

fn reload(shell: Rc<Shell>, page: Page, out: gtk::Box, action: Option<(PathBuf, bool)>) {
    let data = shell.app.data.clone();
    page.scope.cancel();
    loading(&out, &shell.app);
    page.scope.clone().run(
        move |_| {
            let roots = if let Some((mut path, add)) = action {
                if add {
                    path = path.canonicalize().map_err(|_| ACCESS)?;
                    fs::read_dir(&path).map_err(|_| ACCESS)?;
                }
                let root = path.to_str().ok_or(ACCESS)?.to_owned();
                index(&data, |roots| {
                    if add {
                        roots.entry(root).or_default();
                    } else {
                        roots.remove(&root);
                    }
                    true
                })?
            } else {
                index(&data, |_| false)?
            };
            Ok(roots.into_keys().collect::<Vec<_>>())
        },
        move |res| {
            clear(&out);
            let paths = match res {
                Ok(paths) => paths,
                Err(e) => {
                    let dest = out.clone();
                    failure(&out, &shell.app.clone(), e, move || {
                        reload(shell.clone(), page.clone(), dest.clone(), None)
                    });
                    return;
                }
            };
            for root in paths {
                let line = row(6);
                let path = PathBuf::from(&root);
                let caption = path
                    .file_name()
                    .and_then(|s| s.to_str())
                    .unwrap_or(&root)
                    .to_string();
                let (s, r) = (shell.clone(), root.clone());
                let link = button(&caption, move || books(s.clone(), r.clone()));
                link.set_tooltip_text(Some(&root));
                link.set_hexpand(true);
                line.append(&link);
                let (s, p, target) = (shell.clone(), page.clone(), out.clone());
                line.append(&button(&shell.tr("移除"), move || {
                    let (s, p, out, path) = (s.clone(), p.clone(), target.clone(), path.clone());
                    let token = p.scope.token();
                    glib::spawn_future_local(async move {
                        let dlg = gtk::AlertDialog::builder()
                            .message(s.tr("移除文件夹引用和阅读进度？原文件会保留。"))
                            .buttons([s.tr("取消"), s.tr("移除")])
                            .cancel_button(0)
                            .default_button(0)
                            .build();
                        if dlg.choose_future(Some(&s.window)).await == Ok(1)
                            && p.scope.current(&token)
                        {
                            reload(s, p, out, Some((path, false)));
                        }
                    });
                }));
                out.append(&line);
            }
        },
    );
}

// The page owns its monitor. Coalesce event bursts and rescan after returning
// from a child page, even when the filesystem cannot deliver notifications.
fn watch(page: &Page, path: &Path, refresh: impl Fn() + 'static) {
    let refresh = Rc::new(refresh);
    let on_map = refresh.clone();
    let body = page.body.clone();
    body.connect_map(move |_| on_map());
    // DrvFs and some network mounts accept an inotify watch but don't report
    // writes made by other clients. Only poll the currently visible directory.
    let weak = body.downgrade();
    let poll = refresh.clone();
    let folder = path.to_path_buf();
    let mut previous = None;
    glib::timeout_add_local(std::time::Duration::from_secs(2), move || {
        let Some(widget) = weak.upgrade() else {
            return glib::ControlFlow::Break;
        };
        if widget.is_mapped() {
            let (path, weak, callback) = (folder.clone(), weak.clone(), poll.clone());
            let stamp = previous
                .get_or_insert_with(|| Rc::new(RefCell::new(None)))
                .clone();
            glib::spawn_future_local(async move {
                let changed =
                    gio::spawn_blocking(move || fs::metadata(path).and_then(|m| m.modified()).ok())
                        .await
                        .unwrap_or_default();
                if stamp.replace(Some(changed)) != Some(changed)
                    && weak.upgrade().is_some_and(|w| w.is_mapped())
                {
                    callback();
                }
            });
        }
        glib::ControlFlow::Continue
    });
    if let Ok(monitor) = gio::File::for_path(path)
        .monitor_directory(gio::FileMonitorFlags::WATCH_MOVES, gio::Cancellable::NONE)
    {
        let pending = Rc::new(Cell::new(false));
        let weak = body.downgrade();
        let callback = refresh.clone();
        monitor.connect_changed(move |_, _, _, _| {
            if pending.replace(true) {
                return;
            }
            let (pending, weak, callback) = (pending.clone(), weak.clone(), callback.clone());
            glib::timeout_add_local_once(std::time::Duration::from_millis(240), move || {
                pending.set(false);
                if weak.upgrade().is_some_and(|w| w.is_mapped()) {
                    callback();
                }
            });
        });
        body.connect_unrealize(move |_| {
            monitor.cancel();
        });
    }
    refresh();
}

fn books(shell: Rc<Shell>, root: String) {
    let path = PathBuf::from(&root);
    let page = shell.page(
        path.file_name().and_then(|s| s.to_str()).unwrap_or(&root),
        false,
    );
    let list = column(6);
    let refresh = gtk::Button::with_label(&shell.tr("刷新"));
    page.body.append(&refresh);
    page.body.append(&list);
    let (s, p) = (shell.clone(), page.clone());
    refresh.connect_clicked(move |_| {
        let (folder, s, dest) = (root.clone(), s.clone(), list.clone());
        p.scope.cancel();
        loading(&dest, &s.app);
        p.scope.run(move |_| scan(Path::new(&folder), true), {
            let root = root.clone();
            move |r: UiResult<Vec<String>>| {
                clear(&dest);
                match r {
                    Err(e) => dest.append(&label(&s.tr(e))),
                    Ok(items) if items.is_empty() => dest.append(&label(&s.tr("目录为空"))),
                    Ok(items) => {
                        for name in items {
                            let (s, r, n) = (s.clone(), root.clone(), name.clone());
                            dest.append(&button(&name, move || {
                                read(s.clone(), r.clone(), n.clone())
                            }));
                        }
                    }
                }
            }
        });
    });
    let weak = refresh.downgrade();
    watch(&page, &path, move || {
        if let Some(refresh) = weak.upgrade() {
            refresh.emit_clicked();
        }
    });
}

struct Book {
    shell: Rc<Shell>,
    page: Page,
    root: String,
    name: String,
    files: RefCell<Vec<String>>,
    current: Cell<usize>,
    status: gtk::Label,
    image: gtk::Picture,
    prev: gtk::Button,
    next: gtk::Button,
}

fn read(shell: Rc<Shell>, root: String, name: String) {
    let page = shell.page(&name, false);
    let path = Path::new(&root).join(&name);
    let bar = row(6);
    let b = Rc::new(Book {
        shell: shell.clone(),
        page: page.clone(),
        root,
        name,
        files: RefCell::default(),
        current: Cell::new(0),
        prev: gtk::Button::with_label(&shell.tr("上一页")),
        next: gtk::Button::with_label(&shell.tr("下一页")),
        status: label(""),
        image: gtk::Picture::new(),
    });
    let retry = gtk::Button::with_label(&shell.tr("重试"));
    bar.append(&b.prev);
    bar.append(&b.status);
    bar.append(&b.next);
    bar.append(&retry);
    page.body.append(&bar);
    b.image.set_vexpand(true);
    b.image.set_can_shrink(true);
    b.image.set_content_fit(gtk::ContentFit::Contain);
    page.body.append(&b.image);
    for (btn, delta) in [(&b.prev, -1), (&b.next, 1)] {
        let w = Rc::downgrade(&b);
        btn.connect_clicked(move |_| {
            if let Some(b) = w.upgrade() {
                b.show(b.current.get().saturating_add_signed(delta));
            }
        });
    }
    let keys = gtk::EventControllerKey::new();
    let w = Rc::downgrade(&b);
    keys.connect_key_pressed(move |_, key, _, flags| {
        if flags.intersects(gdk::ModifierType::ALT_MASK | gdk::ModifierType::CONTROL_MASK) {
            return glib::Propagation::Proceed;
        }
        let Some(b) = w.upgrade() else {
            return glib::Propagation::Proceed;
        };
        match key {
            gdk::Key::Right | gdk::Key::Page_Down => b.next.emit_clicked(),
            gdk::Key::Left | gdk::Key::Page_Up => b.prev.emit_clicked(),
            gdk::Key::Escape => b.shell.pop(),
            _ => return glib::Propagation::Proceed,
        }
        glib::Propagation::Stop
    });
    bar.add_controller(keys);
    retry.connect_clicked(move |_| b.refresh());
    let weak = retry.downgrade();
    watch(&page, &path, move || {
        if let Some(retry) = weak.upgrade() {
            retry.emit_clicked();
        }
    });
    retry.grab_focus();
}

impl Book {
    fn refresh(self: &Rc<Self>) {
        self.page.scope.cancel();
        let (data, root, name) = (
            self.shell.app.data.clone(),
            self.root.clone(),
            self.name.clone(),
        );
        let selected = self.files.borrow().get(self.current.get()).cloned();
        let b = self.clone();
        self.page.scope.run(
            move |_| {
                let files = scan(&Path::new(&root).join(&name), false)?;
                if files.is_empty() {
                    return Err("目录为空");
                }
                let saved = index(&data, |_| false)?
                    .get(&root)
                    .and_then(|r| r.get(&name))
                    .cloned();
                Ok((files, selected.or(saved)))
            },
            move |r| match r {
                Err(e) => {
                    b.files.borrow_mut().clear();
                    b.image.set_paintable(gdk::Paintable::NONE);
                    b.status.set_label(&b.shell.tr(e));
                }
                Ok((files, selected)) => {
                    let at = files
                        .iter()
                        .position(|f| Some(f) == selected.as_ref())
                        .unwrap_or(0);
                    b.files.replace(files);
                    b.show(at);
                }
            },
        );
    }
    fn show(self: &Rc<Self>, at: usize) {
        let Some(file) = self.files.borrow().get(at).cloned() else {
            return;
        };
        let count = self.files.borrow().len();
        self.current.set(at);
        self.prev.set_sensitive(at > 0);
        self.next.set_sensitive(at + 1 < count);
        self.status.set_label(&self.shell.tr("加载中…"));
        self.page.scope.cancel();
        let path = Path::new(&self.root).join(&self.name).join(&file);
        let b = self.clone();
        self.page.scope.run(
            move |_| {
                if path.canonicalize().map_err(|_| ACCESS)? != path || !path.is_file() {
                    return Err(ACCESS);
                }
                let mut reader = image::ImageReader::open(path)
                    .and_then(|v| v.with_guessed_format())
                    .map_err(|_| IO)?;
                let mut limits = image::Limits::default();
                limits.max_alloc = Some(256_000_000);
                reader.limits(limits);
                let pixels = reader
                    .decode()
                    .map_err(|_| "服务器返回的不是图片")?
                    .into_rgba8();
                let (w, h) = pixels.dimensions();
                Ok((w, h, pixels.into_raw()))
            },
            move |r| {
                let (w, h, bytes) = match r {
                    Ok(v) => v,
                    Err(e) => {
                        b.image.set_paintable(gdk::Paintable::NONE);
                        b.status.set_label(&b.shell.tr(e));
                        return;
                    }
                };
                let texture = gdk::MemoryTexture::new(
                    w as i32,
                    h as i32,
                    gdk::MemoryFormat::R8g8b8a8,
                    &glib::Bytes::from_owned(bytes),
                    w as usize * 4,
                );
                b.image.set_paintable(Some(&texture));
                b.image.set_alternative_text(Some(&format!("{w} × {h}")));
                b.status.set_label(&format!("{} / {count}", at + 1));
                if b.shell.app.incognito() {
                    return;
                }
                let (data, root, name) = (b.shell.app.data.clone(), b.root.clone(), b.name.clone());
                static VERSION: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
                let version = VERSION.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1;
                let hold = b.shell.window.application().map(|a| a.hold());
                glib::spawn_future_local(async move {
                    let _hold = hold;
                    let _ = gio::spawn_blocking(move || {
                        index(&data, |entries| {
                            if VERSION.load(std::sync::atomic::Ordering::SeqCst) != version {
                                return false;
                            }
                            if let Some(books) = entries.get_mut(&root) {
                                books.insert(name, file);
                                true
                            } else {
                                false
                            }
                        })
                    })
                    .await;
                });
            },
        );
    }
}
