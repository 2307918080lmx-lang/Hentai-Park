mod browse;
mod categories;
mod collections;
mod extras;
mod folders;
mod reader;
mod site_settings;
mod sites;
mod tavern;

use crate::app::App;
use gtk::{gdk, gio, glib, prelude::*};
use park_ffi::{ChapterKey, Request, SourceFailure};
use serde_json::{json, Value};
use std::{cell::RefCell, rc::Rc, sync::Arc};

pub use reader::{offline_novel, offline_reader};

type UiResult<T> = Result<T, &'static str>;

fn source_error(error: SourceFailure) -> &'static str {
    crate::diagnostics::record(&error);
    match error {
        SourceFailure::LoginRequired => "需要登录",
        SourceFailure::ConfirmationRequired | SourceFailure::FirewallBlocked => "站点验证暂未完成",
        SourceFailure::AccessDenied => "访问受限，请在原站检查权限",
        SourceFailure::Network | SourceFailure::Dns | SourceFailure::Connection => "网络连接失败",
        SourceFailure::ReceiveTimeout | SourceFailure::Timeout => "请求超时",
        SourceFailure::Parse => "站点返回了无效结果",
        _ => "加载失败",
    }
}

fn parse(raw: &str) -> UiResult<Value> {
    serde_json::from_str(raw).map_err(|_| "站点返回了无效结果")
}

fn string(value: &Value, key: &str) -> String {
    value[key].as_str().unwrap_or_default().to_owned()
}

fn rows(value: &Value) -> &[Value] {
    value.as_array().map(Vec::as_slice).unwrap_or_default()
}

fn column(spacing: i32) -> gtk::Box {
    gtk::Box::new(gtk::Orientation::Vertical, spacing)
}
fn row(spacing: i32) -> gtk::Box {
    gtk::Box::new(gtk::Orientation::Horizontal, spacing)
}

fn margins(widget: &impl IsA<gtk::Widget>, n: i32) {
    widget.set_margin_start(n);
    widget.set_margin_end(n);
    widget.set_margin_top(n);
    widget.set_margin_bottom(n);
}

fn clear(widget: &gtk::Box) {
    while let Some(child) = widget.first_child() {
        widget.remove(&child);
    }
}

fn label(text: &str) -> gtk::Label {
    gtk::Label::builder()
        .label(text)
        .wrap(true)
        .xalign(0.0)
        .build()
}

fn button(text: &str, action: impl Fn() + 'static) -> gtk::Button {
    let btn = gtk::Button::with_label(text);
    btn.connect_clicked(move |_| action());
    btn
}

// Replacing the request invalidates queued completions, including those that
// already returned from Rust while the GTK main context was busy.
#[derive(Clone, Default)]
struct Scope(Rc<RefCell<Option<Arc<Request>>>>);

impl Scope {
    fn cancel(&self) {
        if let Some(request) = self.0.borrow_mut().take() {
            request.cancel();
        }
    }
    fn token(&self) -> Arc<Request> {
        self.0.borrow_mut().get_or_insert_with(Request::new).clone()
    }
    fn current(&self, request: &Arc<Request>) -> bool {
        self.0
            .borrow()
            .as_ref()
            .is_some_and(|r| Arc::ptr_eq(r, request))
    }
    fn run<T: Send + 'static>(
        &self,
        worker: impl FnOnce(Arc<Request>) -> UiResult<T> + Send + 'static,
        complete: impl FnOnce(UiResult<T>) + 'static,
    ) {
        let scope = self.clone();
        let token = self.token();
        let request = token.clone();
        glib::spawn_future_local(async move {
            let started = std::time::Instant::now();
            let result = gio::spawn_blocking(move || worker(request))
                .await
                .unwrap_or(Err("加载失败"));
            crate::diagnostics::timing(started.elapsed(), scope.current(&token), result.is_ok());
            if scope.current(&token) {
                complete(result);
            }
        });
    }
}

#[derive(Clone)]
struct Page {
    body: gtk::Box,
    scroll: gtk::ScrolledWindow,
    title: String,
    scope: Scope,
}

struct Shell {
    app: Rc<App>,
    window: gtk::ApplicationWindow,
    stack: gtk::Stack,
    back: gtk::Button,
    pages: RefCell<Vec<Page>>,
}

impl Shell {
    fn page(&self, title: &str, root: bool) -> Page {
        if root {
            self.reset();
        }
        if let Some(old) = self.pages.borrow().last() {
            old.scope.cancel();
        }
        let body = column(12);
        margins(&body, 16);
        let scroll = gtk::ScrolledWindow::builder()
            .child(&body)
            .hscrollbar_policy(gtk::PolicyType::Never)
            .vexpand(true)
            .build();
        let page = Page {
            body,
            scroll,
            scope: Scope::default(),
            title: title.to_owned(),
        };
        self.stack.add_child(&page.scroll);
        self.stack.set_visible_child(&page.scroll);
        self.window.set_title(Some(title));
        self.pages.borrow_mut().push(page.clone());
        self.back.set_sensitive(self.pages.borrow().len() > 1);
        page
    }
    fn reset(&self) {
        for page in self.pages.borrow_mut().drain(..) {
            page.scope.cancel();
            self.stack.remove(&page.scroll);
            clear(&page.body);
        }
    }
    fn pop(&self) {
        if self.pages.borrow().len() <= 1 {
            return;
        }
        let page = self.pages.borrow_mut().pop().unwrap();
        page.scope.cancel();
        self.stack.remove(&page.scroll);
        clear(&page.body);
        let pages = self.pages.borrow();
        if let Some(page) = pages.last() {
            self.stack.set_visible_child(&page.scroll);
            self.window.set_title(Some(&page.title));
        }
        self.back.set_sensitive(pages.len() > 1);
    }
    fn tr(&self, key: &str) -> String {
        self.app.tr(key)
    }
}

fn loading(target: &gtk::Box, app: &App) {
    clear(target);
    let line = row(8);
    let spinner = gtk::Spinner::new();
    spinner.start();
    line.append(&spinner);
    line.append(&label(&app.tr("加载中…")));
    target.append(&line);
}

fn failure(target: &gtk::Box, app: &App, key: &str, retry: impl Fn() + 'static) {
    clear(target);
    target.append(&label(&app.tr(key)));
    let retry = button(&app.tr("重试"), retry);
    retry.set_halign(gtk::Align::Start);
    target.append(&retry);
}

pub fn open(application: &gtk::Application, state: Rc<App>) {
    let window = gtk::ApplicationWindow::builder()
        .application(application)
        .default_width(
            state.geometry["width"]
                .as_i64()
                .unwrap_or(1000)
                .clamp(360, 7680) as i32,
        )
        .default_height(
            state.geometry["height"]
                .as_i64()
                .unwrap_or(740)
                .clamp(300, 4320) as i32,
        )
        .title("HentaiPark")
        .build();
    if state.geometry["maximized"] == true {
        window.maximize();
    }
    window.set_icon_name(Some("io.github.twobirdsfly.HentaiPark"));
    let layout = column(0);
    let bar = gtk::HeaderBar::new();
    let back = gtk::Button::from_icon_name("go-previous-symbolic");
    back.set_tooltip_text(Some(&state.tr("返回")));
    bar.pack_start(&back);
    window.set_titlebar(Some(&bar));
    let nav = row(6);
    margins(&nav, 8);
    let nav_scroll = gtk::ScrolledWindow::builder()
        .child(&nav)
        .vscrollbar_policy(gtk::PolicyType::Never)
        .hscrollbar_policy(gtk::PolicyType::Automatic)
        .propagate_natural_height(true)
        .build();
    layout.append(&nav_scroll);
    layout.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    let stack = gtk::Stack::new();
    stack.set_vexpand(true);
    layout.append(&stack);
    window.set_child(Some(&layout));
    let shell = Rc::new(Shell {
        app: state,
        window: window.clone(),
        stack,
        back: back.clone(),
        pages: RefCell::default(),
    });
    let s = shell.clone();
    back.connect_clicked(move |_| s.pop());
    let s = shell.clone();
    nav.append(&button(&shell.tr("发现"), move || {
        sites::discover(s.clone())
    }));
    let s = shell.clone();
    nav.append(&button(&shell.tr("书库"), move || library(s.clone())));
    let s = shell.clone();
    nav.append(&button(&shell.tr("下载"), move || {
        crate::media::open_downloads(&s.window, s.app.clone())
    }));
    let s = shell.clone();
    nav.append(&button(&shell.tr("站点管理"), move || {
        sites::manage(s.clone())
    }));
    let s = shell.clone();
    nav.append(&button(&shell.tr("更多"), move || {
        collections::open(s.clone())
    }));
    let s = shell.clone();
    bar.pack_end(&button(&shell.tr("设置"), move || {
        crate::settings::open(&s.window, s.app.clone())
    }));
    let controller = gtk::EventControllerKey::new();
    let s = shell.clone();
    controller.connect_key_pressed(move |_, key, _, flags| {
        if flags == gdk::ModifierType::ALT_MASK && key == gdk::Key::Left {
            s.pop();
            return glib::Propagation::Stop;
        }
        if key == gdk::Key::F11 {
            if s.window.is_fullscreen() {
                s.window.unfullscreen()
            } else {
                s.window.fullscreen()
            }
            return glib::Propagation::Stop;
        }
        glib::Propagation::Proceed
    });
    window.add_controller(controller);
    let app = shell.app.clone();
    let previous = std::cell::Cell::new(None::<std::time::Instant>);
    window.connect_is_active_notify(move |w| {
        if w.is_active()
            && previous
                .get()
                .is_none_or(|last| last.elapsed().as_secs() >= 60)
        {
            previous.set(Some(std::time::Instant::now()));
            crate::app::backup_if_due(&app);
        }
    });
    let s = shell.clone();
    window.connect_close_request(move |w| {
        crate::media::stop_queue();
        crate::app::save_window(w);
        s.reset();
        w.set_child(gtk::Widget::NONE);
        glib::Propagation::Proceed
    });
    sites::discover(shell);
    window.present();
}

fn library(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("书库"), true);
    let bar = row(8);
    let list = column(6);
    let search = gtk::SearchEntry::new();
    search.set_placeholder_text(Some(&shell.tr("搜索作品名、标签或作者")));
    page.body.append(&search);
    let filter = list.clone();
    search.connect_search_changed(move |input| {
        let q = input.text().to_lowercase();
        let mut child = filter.first_child();
        while let Some(row) = child {
            child = row.next_sibling();
            row.set_visible(
                q.is_empty()
                    || row
                        .tooltip_text()
                        .is_some_and(|name| name.to_lowercase().contains(&q)),
            );
        }
    });
    page.body.append(&bar);
    let s = shell.clone();
    page.body.append(&button(&shell.tr("只读文件夹"), move || {
        folders::open(s.clone())
    }));
    page.body.append(&list);
    for (key, favorites) in [("收藏", true), ("最近阅读", false)] {
        let (s, p, l) = (shell.clone(), page.clone(), list.clone());
        let query = search.clone();
        bar.append(&button(&shell.tr(key), move || {
            query.set_text("");
            shelf(s.clone(), p.clone(), l.clone(), favorites);
        }));
    }
    let s = shell.clone();
    bar.append(&button(&shell.tr("分类"), move || {
        categories::open(s.clone(), None)
    }));
    let s = shell.clone();
    bar.append(&button(&shell.tr("酒馆"), move || {
        tavern::open(s.clone())
    }));
    shelf(shell, page, list, true);
}

fn shelf(shell: Rc<Shell>, page: Page, list: gtk::Box, favorites: bool) {
    page.scope.cancel();
    loading(&list, &shell.app);
    let store = shell.app.store.clone();
    page.scope.clone().run(
        move |_| store.library_works().map_err(|_| "加载失败"),
        move |result| {
            clear(&list);
            let mut works = match result {
                Ok(w) => w,
                Err(e) => {
                    let target = list.clone();
                    failure(&list, &shell.app.clone(), e, move || {
                        shelf(shell.clone(), page.clone(), target.clone(), favorites)
                    });
                    return;
                }
            };
            works.retain(|w| {
                if favorites {
                    w.favorite
                } else {
                    w.history_ms.is_some()
                }
            });
            if !favorites {
                works.sort_by_key(|w| std::cmp::Reverse(w.history_ms));
                if !works.is_empty() {
                    let rows = works
                        .iter()
                        .filter_map(|work| {
                            work.history_ms
                                .map(|stamp| (work.source.clone(), work.work_id.clone(), stamp))
                        })
                        .collect();
                    list.append(&remove_visits(&shell, &page, &list, rows, true));
                }
            }
            if works.is_empty() {
                list.append(&label(&shell.tr("暂无内容")));
            }
            for work in works {
                let s = shell.clone();
                let line = column(2);
                line.append(&label(&work.title));
                let info = if work.category_names.is_empty() {
                    work.source.clone()
                } else {
                    format!("{} · {}", work.source, work.category_names.join(" · "))
                };
                let sub = label(&info);
                sub.add_css_class("dim-label");
                line.append(&sub);
                let block = row(8);
                block.set_tooltip_text(Some(&format!("{} · {info}", work.title)));
                let open = gtk::Button::new();
                open.set_child(Some(&line));
                open.set_hexpand(true);
                block.append(&open);
                if !favorites {
                    if let Some(stamp) = work.history_ms {
                        block.append(&remove_visits(
                            &shell,
                            &page,
                            &list,
                            vec![(work.source.clone(), work.work_id.clone(), stamp)],
                            false,
                        ));
                    }
                }
                if work.favorite {
                    let (s, id) = (s.clone(), (work.source.clone(), work.work_id.clone()));
                    block.append(&button(&shell.tr("分类"), move || {
                        categories::open(s.clone(), Some(id.clone()))
                    }));
                }
                open.connect_clicked(move |_| {
                    if work.source == "local" {
                        let key = ChapterKey {
                            source: work.source.clone(),
                            work_id: work.work_id.clone(),
                            chapter_id: "_".into(),
                        };
                        offline_reader(&s.window, s.app.clone(), key, work.title.clone());
                    } else {
                        browse::stored(s.clone(), &work.source, &work.work_id);
                    }
                });
                list.append(&block);
            }
        },
    );
}

fn remove_visits(
    s: &Rc<Shell>,
    page: &Page,
    list: &gtk::Box,
    rows: Vec<(String, String, i64)>,
    all: bool,
) -> gtk::Button {
    let caption = s.tr(if all { "清空历史" } else { "移除" });
    let (s, p, list) = (s.clone(), page.clone(), list.downgrade());
    button(&caption, move || {
        let Some(list) = list.upgrade() else { return };
        let (s, p, rows) = (s.clone(), p.clone(), rows.clone());
        let token = p.scope.token();
        glib::spawn_future_local(async move {
            let dlg = gtk::AlertDialog::builder()
                .message(s.tr(if all {
                    "清空历史记录？"
                } else {
                    "移除"
                }))
                .detail(s.tr("从继续阅读与历史中移除，章节的已读状态会保留。"))
                .buttons([s.tr("取消"), s.tr(if all { "清空" } else { "移除" })])
                .cancel_button(0)
                .default_button(0)
                .build();
            if dlg.choose_future(Some(&s.window)).await != Ok(1) || !p.scope.current(&token) {
                return;
            }
            let store = s.app.store.clone();
            p.scope.clone().run(
                move |_| {
                    let entries = rows
                        .into_iter()
                        .map(|(source, work, time_ms)| park_ffi::HistoryPosition {
                            source,
                            work,
                            time_ms,
                            chapter_title: None,
                            page_count: 0,
                            position: None,
                        })
                        .collect();
                    store
                        .remove_history_positions(entries)
                        .map_err(|_| "操作失败，请重试")
                },
                move |result| {
                    if let Err(key) = result {
                        list.prepend(&label(&s.tr(key)))
                    } else {
                        shelf(s, p, list, false)
                    }
                },
            );
        });
    })
}
