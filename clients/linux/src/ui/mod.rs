mod browse;
mod categories;
mod collections;
mod extras;
mod folders;
mod reader;
mod site_settings;
mod sites;
mod tavern;
pub mod theme;

use crate::app::App;
use gtk::{gdk, gio, glib, prelude::*};
use park_ffi::{ChapterKey, Request, SourceFailure};
use serde_json::{json, Value};
use std::{
    cell::{Cell, RefCell},
    collections::{HashMap, HashSet, VecDeque},
    rc::Rc,
    sync::Arc,
    time::{Duration, Instant},
};

pub use reader::{offline_novel, offline_reader};

type UiResult<T> = Result<T, &'static str>;

thread_local! {
    static TOASTS: RefCell<Vec<(glib::WeakRef<gtk::ApplicationWindow>, Rc<dyn Fn(&str)>)>> =
        const { RefCell::new(Vec::new()) };
}

pub fn show_toast(window: &gtk::ApplicationWindow, text: &str) {
    let handler = TOASTS.with(|list| {
        let mut list = list.borrow_mut();
        list.retain(|(w, _)| w.upgrade().is_some());
        list.iter()
            .find(|(w, _)| w.upgrade().as_ref() == Some(window))
            .map(|(_, f)| f.clone())
            .or_else(|| {
                let parent = window
                    .transient_for()
                    .and_then(|w| w.downcast::<gtk::ApplicationWindow>().ok());
                parent.and_then(|p| {
                    list.iter()
                        .find(|(w, _)| w.upgrade().as_ref() == Some(&p))
                        .map(|(_, f)| f.clone())
                })
            })
            .or_else(|| list.first().map(|(_, f)| f.clone()))
    });
    if let Some(show) = handler {
        show(text);
    }
}

/// Send a desktop notification only for an explicit user action.  Automatic
/// background checks must not reveal titles or source names through the shell.
pub fn show_system_notification(window: &gtk::ApplicationWindow, title: &str, body: &str) {
    let Some(application) = window.application() else {
        return;
    };
    let notification = gio::Notification::new(title);
    notification.set_body(Some(body));
    application.send_notification(Some("subscription-check"), &notification);
}

fn register_toast(window: &gtk::ApplicationWindow, show: Rc<dyn Fn(&str)>) {
    TOASTS.with(|list| {
        let mut list = list.borrow_mut();
        list.retain(|(w, _)| w.upgrade().is_some());
        list.push((window.downgrade(), show));
    });
}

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

fn dim_label(text: &str) -> gtk::Label {
    let l = label(text);
    l.add_css_class("dim-label");
    l
}

fn section_heading(text: &str) -> gtk::Label {
    let l = label(text);
    l.add_css_class("park-section-title");
    l
}

fn button(text: &str, action: impl Fn() + 'static) -> gtk::Button {
    let btn = gtk::Button::with_label(text);
    btn.connect_clicked(move |_| action());
    btn
}

fn pill_button(text: &str, action: impl Fn() + 'static) -> gtk::Button {
    let btn = button(text, action);
    btn.add_css_class("park-pill");
    btn
}

fn semantic_icon(domain: &str, media_kind: &str) -> &'static str {
    match domain {
        "asmr" => "🎧",
        "novel" | "doujin" | "gallery" | "illustration" => "📖",
        "game" | "onlineGame" => "🎮",
        "anime" | "jav" | "adult" | "shortvideo" | "aiDrama" | "recording" | "live" => "🎬",
        "feed" => "📰",
        _ => match media_kind {
            "voice" => "🎧",
            "novel" | "comic" => "📖",
            "game" => "🎮",
            "video" => "🎬",
            "article" => "📰",
            _ => "📖",
        },
    }
}

fn make_cover_placeholder(width: i32, height: i32, domain: &str, media_kind: &str) -> gtk::Label {
    let ph = gtk::Label::new(Some(semantic_icon(domain, media_kind)));
    ph.set_size_request(width, height);
    ph.set_halign(gtk::Align::Center);
    ph.set_valign(gtk::Align::Center);
    ph.add_css_class("park-placeholder");
    ph
}

fn skeleton_card(width: i32, height: i32) -> gtk::Box {
    let card = column(6);
    card.add_css_class("park-skeleton");
    card.set_size_request(width + 16, -1);
    let thumb = gtk::Box::new(gtk::Orientation::Vertical, 0);
    thumb.set_size_request(width, height);
    thumb.add_css_class("park-skeleton-thumb");
    let line1 = gtk::Box::new(gtk::Orientation::Horizontal, 0);
    line1.set_size_request((width as f64 * 0.85) as i32, 12);
    line1.set_halign(gtk::Align::Start);
    line1.add_css_class("park-skeleton-line");
    let line2 = gtk::Box::new(gtk::Orientation::Horizontal, 0);
    line2.set_size_request((width as f64 * 0.55) as i32, 10);
    line2.set_halign(gtk::Align::Start);
    line2.add_css_class("park-skeleton-line");
    card.append(&thumb);
    card.append(&line1);
    card.append(&line2);
    card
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

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
enum Tab {
    Discover,
    Library,
    Sites,
    More,
}

#[derive(Clone)]
struct Page {
    body: gtk::Box,
    scroll: gtk::ScrolledWindow,
    title: String,
    scope: Scope,
    focus_search: Rc<RefCell<Option<Rc<dyn Fn()>>>>,
    refresh_action: Rc<RefCell<Option<Rc<dyn Fn()>>>>,
}

impl Page {
    fn set_search_focus(&self, action: impl Fn() + 'static) {
        *self.focus_search.borrow_mut() = Some(Rc::new(action));
    }
    fn set_refresh(&self, action: impl Fn() + 'static) {
        *self.refresh_action.borrow_mut() = Some(Rc::new(action));
    }
    fn clear_hooks(&self) {
        *self.focus_search.borrow_mut() = None;
        *self.refresh_action.borrow_mut() = None;
    }
    fn attach_auto_paginate(&self, on_edge: impl Fn() + 'static) {
        let scroll = self.scroll.downgrade();
        let trigger = Rc::new(move || {
            let Some(view) = scroll.upgrade() else { return };
            let a = view.vadjustment();
            if view.is_mapped()
                && a.page_size() > 0.
                && a.value() + a.page_size() >= a.upper() - 240.
            {
                on_edge();
            }
        });
        let adj = self.scroll.vadjustment();
        let f = trigger.clone();
        adj.connect_value_changed(move |_| f());
        let f = trigger.clone();
        adj.connect_changed(move |_| f());
        self.scroll.connect_map(move |_| trigger());
    }
}

struct Shell {
    app: Rc<App>,
    window: gtk::ApplicationWindow,
    stack: gtk::Stack,
    back: gtk::Button,
    active_tab: Cell<Tab>,
    tabs: RefCell<HashMap<Tab, Vec<Page>>>,
    tab_buttons: RefCell<HashMap<Tab, gtk::Button>>,
    toast_box: gtk::Box,
    toast_gen: Cell<u64>,
}

impl Shell {
    fn sync_tab_styles(&self) {
        let current = self.active_tab.get();
        for (&tab, btn) in self.tab_buttons.borrow().iter() {
            if tab == current {
                btn.add_css_class("park-tab-active");
            } else {
                btn.remove_css_class("park-tab-active");
            }
        }
    }

    fn sync_header(&self) {
        let tab = self.active_tab.get();
        let tabs = self.tabs.borrow();
        let pages = tabs.get(&tab);
        if let Some(top) = pages.and_then(|v| v.last()) {
            self.stack.set_visible_child(&top.scroll);
            self.window.set_title(Some(&top.title));
        }
        self.back.set_sensitive(pages.is_some_and(|v| v.len() > 1));
    }

    fn current_page(&self) -> Option<Page> {
        let tab = self.active_tab.get();
        self.tabs.borrow().get(&tab).and_then(|v| v.last()).cloned()
    }

    fn page(&self, title: &str, root: bool) -> Page {
        let tab = self.active_tab.get();
        if root {
            self.reset_tab(tab);
        }
        // Do NOT cancel parent page's scope when pushing a child page so
        // Aggregate Search / Reverse Search / Browse keep their state intact.
        let body = column(14);
        margins(&body, 18);
        let scroll = gtk::ScrolledWindow::builder()
            .child(&body)
            .hscrollbar_policy(gtk::PolicyType::Never)
            .vexpand(true)
            .build();
        scroll.add_css_class("park-workspace");
        let page = Page {
            body,
            scroll,
            scope: Scope::default(),
            title: title.to_owned(),
            focus_search: Rc::new(RefCell::new(None)),
            refresh_action: Rc::new(RefCell::new(None)),
        };
        self.stack.add_child(&page.scroll);
        self.stack.set_visible_child(&page.scroll);
        self.window.set_title(Some(title));
        self.tabs
            .borrow_mut()
            .entry(tab)
            .or_default()
            .push(page.clone());
        self.sync_header();
        self.sync_tab_styles();
        page
    }

    fn reset_tab(&self, tab: Tab) {
        let drained: Vec<Page> = self
            .tabs
            .borrow_mut()
            .get_mut(&tab)
            .map(|v| v.drain(..).collect())
            .unwrap_or_default();
        for page in drained {
            page.scope.cancel();
            page.clear_hooks();
            self.stack.remove(&page.scroll);
            clear(&page.body);
        }
    }

    fn reset_all(&self) {
        let all_tabs: Vec<Tab> = self.tabs.borrow().keys().copied().collect();
        for tab in all_tabs {
            self.reset_tab(tab);
        }
    }

    fn pop(&self) {
        let tab = self.active_tab.get();
        let popped = {
            let mut tabs = self.tabs.borrow_mut();
            let Some(pages) = tabs.get_mut(&tab) else {
                return;
            };
            if pages.len() <= 1 {
                return;
            }
            pages.pop()
        };
        if let Some(page) = popped {
            page.scope.cancel();
            page.clear_hooks();
            self.stack.remove(&page.scroll);
            clear(&page.body);
        }
        self.sync_header();
    }

    fn switch_tab(self: &Rc<Self>, tab: Tab) {
        let already = self.active_tab.get() == tab;
        self.active_tab.set(tab);
        self.sync_tab_styles();
        let depth = self.tabs.borrow().get(&tab).map_or(0, Vec::len);
        if depth > 0 {
            if already && depth > 1 {
                while self.tabs.borrow().get(&tab).map_or(0, Vec::len) > 1 {
                    self.pop();
                }
            } else {
                self.sync_header();
            }
            return;
        }
        match tab {
            Tab::Discover => sites::discover(self.clone()),
            Tab::Library => library(self.clone(), true),
            Tab::Sites => sites::manage(self.clone()),
            Tab::More => collections::open(self.clone()),
        }
    }

    fn open_library_history(self: &Rc<Self>) {
        self.active_tab.set(Tab::Library);
        self.sync_tab_styles();
        library(self.clone(), false);
    }

    fn toast(&self, message: &str) {
        self.show_toast_inner(message, None);
    }

    fn toast_undo(&self, message: &str, action_label: &str, action: impl Fn() + 'static) {
        self.show_toast_inner(message, Some((action_label.to_owned(), Rc::new(action))));
    }

    fn show_toast_inner(&self, message: &str, action: Option<(String, Rc<dyn Fn()>)>) {
        clear(&self.toast_box);
        let text = gtk::Label::new(Some(message));
        text.set_wrap(true);
        text.set_max_width_chars(48);
        self.toast_box.append(&text);
        let gen = self.toast_gen.get().wrapping_add(1);
        self.toast_gen.set(gen);
        let duration_ms = if action.is_some() { 5000 } else { 3500 };
        if let Some((caption, callback)) = action {
            let toast_box = self.toast_box.clone();
            let btn = gtk::Button::with_label(&caption);
            btn.connect_clicked(move |_| {
                toast_box.set_visible(false);
                callback();
            });
            self.toast_box.append(&btn);
        }
        self.toast_box.set_visible(true);
        let weak_box = self.toast_box.downgrade();
        // Use a weak-safe check via widget name storing the generation token.
        let token = gen.to_string();
        self.toast_box.set_widget_name(&token);
        glib::timeout_add_local_once(Duration::from_millis(duration_ms), move || {
            if let Some(b) = weak_box.upgrade() {
                if b.widget_name().as_str() == token {
                    b.set_visible(false);
                }
            }
        });
    }

    fn tr(&self, key: &str) -> String {
        self.app.tr(key)
    }
}

fn loading(target: &gtk::Box, app: &App) {
    clear(target);
    let line = row(8);
    line.set_halign(gtk::Align::Center);
    line.set_margin_top(24);
    line.set_margin_bottom(24);
    let spinner = gtk::Spinner::new();
    spinner.start();
    line.append(&spinner);
    line.append(&dim_label(&app.tr("加载中…")));
    target.append(&line);
}

fn failure(target: &gtk::Box, app: &App, key: &str, retry: impl Fn() + 'static) {
    clear(target);
    let box_ = column(8);
    box_.set_halign(gtk::Align::Center);
    box_.set_margin_top(24);
    box_.set_margin_bottom(24);
    let msg = label(&app.tr(key));
    msg.set_halign(gtk::Align::Center);
    box_.append(&msg);
    let retry = button(&app.tr("重试"), retry);
    retry.add_css_class("park-pill");
    retry.set_halign(gtk::Align::Center);
    box_.append(&retry);
    target.append(&box_);
}

fn load_multi_source_covers(
    app: &Rc<App>,
    scope: &Scope,
    entries: Vec<(String, gtk::Picture, String)>,
) {
    if entries.is_empty() || app.data_saving() {
        return;
    }
    let mut by_source: HashMap<String, VecDeque<(gtk::Picture, String, Option<[u32; 4]>)>> =
        HashMap::new();
    for (source, picture, url) in entries {
        if !source.is_empty() && !url.is_empty() {
            by_source
                .entry(source)
                .or_default()
                .push_back((picture, url, None));
        }
    }
    let blur = app.pref_bool("blurCovers");
    for (source, queue) in by_source {
        let covers = Rc::new(RefCell::new(queue));
        let failed = Rc::new(RefCell::new(HashSet::new()));
        let (service, store, scope) = (app.service.clone(), app.store.clone(), scope.clone());
        scope.clone().run(
            move |r| {
                service
                    .source_images(source, store, r)
                    .map_err(source_error)
            },
            move |images| {
                if let Ok(images) = images {
                    for _ in 0..3 {
                        browse::next_cover_tracked(
                            scope.clone(),
                            images.clone(),
                            covers.clone(),
                            failed.clone(),
                            blur,
                        );
                    }
                }
            },
        );
    }
}

fn attach_work_menu(
    target: &impl IsA<gtk::Widget>,
    shell: Rc<Shell>,
    source: String,
    item: Value,
    on_open: Rc<dyn Fn()>,
    on_hidden: Option<Rc<dyn Fn(bool)>>,
) {
    let gesture = gtk::GestureClick::new();
    gesture.set_button(3);
    let widget_weak = target.downgrade();
    gesture.connect_pressed(move |g, _, x, y| {
        let Some(widget) = widget_weak.upgrade() else {
            return;
        };
        g.set_state(gtk::EventSequenceState::Claimed);
        let popover = gtk::Popover::new();
        popover.set_parent(&widget);
        popover.set_has_arrow(false);
        popover.set_autohide(true);
        popover.set_pointing_to(Some(&gdk::Rectangle::new(x as i32, y as i32, 1, 1)));
        popover.connect_closed(|p| p.unparent());

        let menu = column(2);
        margins(&menu, 4);

        let add_item = |caption: &str, danger: bool, action: Box<dyn Fn()>| {
            let pop = popover.downgrade();
            let b = gtk::Button::with_label(caption);
            b.add_css_class("flat");
            b.add_css_class("park-menu-btn");
            if danger {
                b.add_css_class("park-danger");
            }
            if let Some(lbl) = b.child().and_then(|c| c.downcast::<gtk::Label>().ok()) {
                lbl.set_xalign(0.0);
            }
            b.connect_clicked(move |_| {
                if let Some(p) = pop.upgrade() {
                    p.popdown();
                }
                action();
            });
            menu.append(&b);
        };

        let open_cb = on_open.clone();
        add_item(&shell.tr("打开详情"), false, Box::new(move || open_cb()));

        let work_id = string(&item, "id");
        let work_title = string(&item, "title");
        if !source.is_empty() && !work_id.is_empty() && source != "local" {
            let is_fav = shell
                .app
                .store
                .is_favorite(source.clone(), work_id.clone())
                .unwrap_or(false);
            let fav_label = shell.tr(if is_fav {
                "取消收藏"
            } else {
                "加入收藏"
            });
            let (s, src, mut summary) = (shell.clone(), source.clone(), item.clone());
            summary["source"] = json!(src);
            let desired = !is_fav;
            add_item(
                &fav_label,
                false,
                Box::new(move || {
                    let (store, s, src, raw) = (
                        s.app.store.clone(),
                        s.clone(),
                        src.clone(),
                        summary.to_string(),
                    );
                    glib::spawn_future_local(async move {
                        let res = gio::spawn_blocking(move || {
                            store.change_favorite_with_undo(src, raw, desired, None)
                        })
                        .await;
                        match res {
                            Ok(Ok(undo)) => {
                                let msg = s.tr(if desired {
                                    "加入收藏"
                                } else {
                                    "取消收藏"
                                });
                                let store_undo = s.app.store.clone();
                                let s_undo = s.clone();
                                let undo_slot = Rc::new(RefCell::new(Some(undo)));
                                s.toast_undo(&msg, &s.tr("撤销"), move || {
                                    let Some(u) = undo_slot.borrow_mut().take() else {
                                        return;
                                    };
                                    let (st, s2) = (store_undo.clone(), s_undo.clone());
                                    glib::spawn_future_local(async move {
                                        let _ =
                                            gio::spawn_blocking(move || st.undo_favorite(u)).await;
                                        s2.toast(&s2.tr("已恢复"));
                                    });
                                });
                            }
                            _ => s.toast(&s.tr("操作失败，请重试")),
                        }
                    });
                }),
            );

            let (s, src, wid, wtitle, hide_cb) = (
                shell.clone(),
                source.clone(),
                work_id.clone(),
                work_title.clone(),
                on_hidden.clone(),
            );
            add_item(
                &shell.tr("屏蔽作品"),
                true,
                Box::new(move || {
                    let uid = format!("{src}:{wid}");
                    let previous = s.app.pref("blockedWorks")[&uid].as_str().map(str::to_owned);
                    let store = s.app.store.clone();
                    let s2 = s.clone();
                    let hide = hide_cb.clone();
                    let title = wtitle.clone();
                    glib::spawn_future_local(async move {
                        let change = (uid.clone(), previous.clone(), title.clone());
                        let res = gio::spawn_blocking(move || {
                            store.update_work_block(&change.0, change.1.as_deref(), Some(&change.2))
                        })
                        .await;
                        if matches!(res, Ok(Ok(()))) {
                            let mut rules = s2.app.pref("blockedWorks");
                            if !rules.is_object() {
                                rules = json!({});
                            }
                            rules[&uid] = json!(title);
                            s2.app
                                .apply_preferences(vec![("blockedWorks".into(), rules)]);
                            if let Some(h) = &hide {
                                h(false);
                            }
                            let s3 = s2.clone();
                            s2.toast_undo(&s2.tr("已屏蔽作品"), &s2.tr("撤销"), move || {
                                let (uid, prev, current) =
                                    (uid.clone(), previous.clone(), title.clone());
                                let (s4, show, st) =
                                    (s3.clone(), hide.clone(), s3.app.store.clone());
                                glib::spawn_future_local(async move {
                                    let change = (uid.clone(), prev.clone());
                                    let result = gio::spawn_blocking(move || {
                                        st.update_work_block(
                                            &change.0,
                                            Some(&current),
                                            change.1.as_deref(),
                                        )
                                    })
                                    .await;
                                    if !matches!(result, Ok(Ok(()))) {
                                        s4.toast(&s4.tr("操作失败，请重试"));
                                        return;
                                    }
                                    let mut rules = s4.app.pref("blockedWorks");
                                    if let Some(value) = prev {
                                        rules[&uid] = json!(value);
                                    } else {
                                        if let Some(map) = rules.as_object_mut() {
                                            map.remove(&uid);
                                        }
                                        if let Some(h) = show {
                                            h(true);
                                        }
                                    }
                                    s4.app
                                        .apply_preferences(vec![("blockedWorks".into(), rules)]);
                                    s4.toast(&s4.tr("已恢复"));
                                });
                            });
                        } else {
                            s2.toast(&s2.tr("操作失败，请重试"));
                        }
                    });
                }),
            );
        }

        let copy_val = item["url"]
            .as_str()
            .filter(|u| !u.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| {
                if !work_title.is_empty() {
                    work_title.clone()
                } else {
                    work_id.clone()
                }
            });
        if !copy_val.is_empty() {
            let s = shell.clone();
            let caption = if item["url"].as_str().is_some_and(|u| !u.is_empty()) {
                shell.tr("复制链接")
            } else {
                shell.tr("复制标题")
            };
            add_item(
                &caption,
                false,
                Box::new(move || {
                    s.window.clipboard().set_text(&copy_val);
                    s.toast(&s.tr("已复制"));
                }),
            );
        }

        popover.set_child(Some(&menu));
        popover.popup();
    });
    target.add_controller(gesture);
}

pub fn open(application: &gtk::Application, state: Rc<App>) {
    let window = gtk::ApplicationWindow::builder()
        .application(application)
        .default_width(
            state.geometry["width"]
                .as_i64()
                .unwrap_or(1140)
                .clamp(360, 7680) as i32,
        )
        .default_height(
            state.geometry["height"]
                .as_i64()
                .unwrap_or(780)
                .clamp(300, 4320) as i32,
        )
        .title("HentaiPark")
        .build();
    if state.geometry["maximized"] == true {
        window.maximize();
    }
    window.set_icon_name(Some("io.github.twobirdsfly.HentaiPark"));

    let overlay = gtk::Overlay::new();
    let layout = column(0);
    let bar = gtk::HeaderBar::new();
    let back = gtk::Button::from_icon_name("go-previous-symbolic");
    back.set_tooltip_text(Some(&state.tr("返回")));
    bar.pack_start(&back);
    window.set_titlebar(Some(&bar));

    let nav = row(8);
    nav.add_css_class("park-nav-bar");
    let nav_scroll = gtk::ScrolledWindow::builder()
        .child(&nav)
        .vscrollbar_policy(gtk::PolicyType::Never)
        .hscrollbar_policy(gtk::PolicyType::Automatic)
        .propagate_natural_height(true)
        .build();
    layout.append(&nav_scroll);

    let stack = gtk::Stack::new();
    stack.set_vexpand(true);
    stack.set_transition_type(gtk::StackTransitionType::Crossfade);
    stack.set_transition_duration(120);
    layout.append(&stack);

    overlay.set_child(Some(&layout));

    // Keep the window usable while preventing an unfocused desktop window
    // from exposing titles and covers in screen previews. This is an explicit
    // Linux privacy control because GTK has no portable capture exclusion API.
    let privacy_overlay = gtk::Label::new(Some(&state.tr("内容已隐藏")));
    privacy_overlay.set_hexpand(true);
    privacy_overlay.set_vexpand(true);
    privacy_overlay.set_halign(gtk::Align::Fill);
    privacy_overlay.set_valign(gtk::Align::Fill);
    privacy_overlay.set_xalign(0.5);
    privacy_overlay.set_yalign(0.5);
    privacy_overlay.add_css_class("park-privacy-overlay");
    privacy_overlay.set_visible(false);
    overlay.add_overlay(&privacy_overlay);
    {
        let app = state.clone();
        let privacy = privacy_overlay.clone();
        window.connect_is_active_notify(move |window| {
            privacy.set_visible(!window.is_active() && app.pref_bool("secureScreen"));
        });
        privacy_overlay.set_visible(!window.is_active() && state.pref_bool("secureScreen"));
    }

    let lock_overlay = gtk::Box::new(gtk::Orientation::Vertical, 16);
    lock_overlay.set_halign(gtk::Align::Center);
    lock_overlay.set_valign(gtk::Align::Center);
    lock_overlay.set_hexpand(true);
    lock_overlay.set_vexpand(true);
    lock_overlay.add_css_class("park-lock-overlay");
    let lock_title = gtk::Label::new(Some(&state.tr("HentaiPark 已锁定")));
    lock_title.add_css_class("title-2");
    let unlock_button = gtk::Button::with_label(&state.tr("解锁"));
    unlock_button.add_css_class("suggested-action");
    lock_overlay.append(&lock_title);
    lock_overlay.append(&unlock_button);
    let initially_locked = state.pref_bool("appLock") && crate::app::has_lock_pin();
    lock_overlay.set_visible(initially_locked);
    overlay.add_overlay(&lock_overlay);
    let lock_state = Rc::new(Cell::new(initially_locked));
    let last_active = Rc::new(Cell::new(Instant::now()));
    {
        let app = state.clone();
        let overlay = lock_overlay.clone();
        let locked = lock_state.clone();
        let last = last_active.clone();
        let parent = window.clone();
        unlock_button.connect_clicked(move |_| {
            let dialog = gtk::Window::builder()
                .transient_for(&parent)
                .modal(true)
                .title(app.tr("解锁"))
                .default_width(360)
                .build();
            let body = gtk::Box::new(gtk::Orientation::Vertical, 12);
            body.set_margin_start(24);
            body.set_margin_end(24);
            body.set_margin_top(24);
            body.set_margin_bottom(24);
            let entry = gtk::PasswordEntry::new();
            entry.set_show_peek_icon(true);
            entry.set_placeholder_text(Some(&app.tr("应用锁 PIN")));
            let error = gtk::Label::new(None);
            error.add_css_class("error");
            let submit = gtk::Button::with_label(&app.tr("解锁"));
            submit.add_css_class("suggested-action");
            body.append(&entry);
            body.append(&error);
            body.append(&submit);
            dialog.set_child(Some(&body));
            let weak_dialog = dialog.downgrade();
            let app_ref = app.clone();
            let overlay_ref = overlay.clone();
            let locked_ref = locked.clone();
            let last_ref = last.clone();
            let submit_button = submit.clone();
            submit.connect_clicked(move |_| {
                let pin = entry.text().as_str().to_owned();
                let Some(dialog) = weak_dialog.upgrade() else {
                    return;
                };
                let error = error.clone();
                let submit = submit_button.clone();
                let app_ref = app_ref.clone();
                let overlay_ref = overlay_ref.clone();
                let locked_ref = locked_ref.clone();
                let last_ref = last_ref.clone();
                submit.set_sensitive(false);
                glib::spawn_future_local(async move {
                    let valid = gio::spawn_blocking(move || crate::app::verify_lock_pin(&pin))
                        .await
                        .unwrap_or(false);
                    submit.set_sensitive(true);
                    if valid {
                        locked_ref.set(false);
                        overlay_ref.set_visible(false);
                        last_ref.set(Instant::now());
                        dialog.close();
                    } else {
                        error.set_text(&app_ref.tr("PIN 不正确"));
                    }
                });
            });
            dialog.present();
        });
    }
    {
        let app = state.clone();
        let overlay = lock_overlay.clone();
        let locked = lock_state.clone();
        let last = last_active.clone();
        window.connect_is_active_notify(move |window| {
            if window.is_active() {
                last.set(Instant::now());
            } else if app.pref_bool("appLock")
                && app.pref_i64("appLockAfter").unwrap_or(0) == 0
                && crate::app::has_lock_pin()
            {
                locked.set(true);
                overlay.set_visible(true);
            }
        });
    }
    {
        let app = state.clone();
        let weak_window = window.downgrade();
        let overlay = lock_overlay.clone();
        let locked = lock_state.clone();
        let last = last_active.clone();
        glib::timeout_add_local(Duration::from_secs(1), move || {
            let Some(window) = weak_window.upgrade() else {
                return glib::ControlFlow::Break;
            };
            let delay = app.pref_i64("appLockAfter").unwrap_or(0);
            if !locked.get()
                && !window.is_active()
                && app.pref_bool("appLock")
                && delay > 0
                && crate::app::has_lock_pin()
                && last.get().elapsed() >= Duration::from_secs(delay as u64)
            {
                locked.set(true);
                overlay.set_visible(true);
            }
            glib::ControlFlow::Continue
        });
    }

    let toast_box = row(10);
    toast_box.add_css_class("park-toast");
    toast_box.set_halign(gtk::Align::Center);
    toast_box.set_valign(gtk::Align::End);
    toast_box.set_margin_bottom(22);
    toast_box.set_visible(false);
    overlay.add_overlay(&toast_box);

    window.set_child(Some(&overlay));

    let shell = Rc::new(Shell {
        app: state,
        window: window.clone(),
        stack,
        back: back.clone(),
        active_tab: Cell::new(Tab::Discover),
        tabs: RefCell::new(HashMap::new()),
        tab_buttons: RefCell::new(HashMap::new()),
        toast_box,
        toast_gen: Cell::new(0),
    });

    {
        let s = Rc::downgrade(&shell);
        register_toast(
            &window,
            Rc::new(move |text| {
                if let Some(sh) = s.upgrade() {
                    sh.toast(text);
                }
            }),
        );
    }

    let s = shell.clone();
    back.connect_clicked(move |_| s.pop());

    for (tab, key) in [
        (Tab::Discover, "发现"),
        (Tab::Library, "书库"),
        (Tab::Sites, "站点管理"),
        (Tab::More, "更多"),
    ] {
        let s = shell.clone();
        let btn = pill_button(&shell.tr(key), move || s.switch_tab(tab));
        shell.tab_buttons.borrow_mut().insert(tab, btn.clone());
        nav.append(&btn);
        if tab == Tab::Library {
            let s_dl = shell.clone();
            nav.append(&pill_button(&shell.tr("下载"), move || {
                crate::media::open_downloads(&s_dl.window, s_dl.app.clone())
            }));
        }
    }

    let s = shell.clone();
    let search_quick = gtk::Button::from_icon_name("system-search-symbolic");
    search_quick.set_tooltip_text(Some(&format!("{} (Ctrl+F)", shell.tr("搜索"))));
    search_quick.connect_clicked(move |_| {
        if let Some(page) = s.current_page() {
            if let Some(f) = page.focus_search.borrow().clone() {
                f();
                return;
            }
        }
        s.switch_tab(Tab::More);
        if let Some(page) = s.current_page() {
            if let Some(f) = page.focus_search.borrow().clone() {
                f();
            }
        }
    });
    bar.pack_end(&search_quick);

    let s = shell.clone();
    let settings_btn = button(&shell.tr("设置"), move || {
        crate::settings::open(&s.window, s.app.clone())
    });
    settings_btn.set_tooltip_text(Some(&format!("{} (Ctrl+,)", shell.tr("设置"))));
    bar.pack_end(&settings_btn);

    // Mouse Back button (button 8)
    let mouse_back = gtk::GestureClick::new();
    mouse_back.set_button(8);
    mouse_back.set_propagation_phase(gtk::PropagationPhase::Capture);
    let s = shell.clone();
    mouse_back.connect_pressed(move |g, _, _, _| {
        s.pop();
        g.set_state(gtk::EventSequenceState::Claimed);
    });
    window.add_controller(mouse_back);

    // Global keyboard shortcuts
    let controller = gtk::EventControllerKey::new();
    let s = shell.clone();
    controller.connect_key_pressed(move |_, key, _, flags| {
        let mods = flags
            & (gdk::ModifierType::CONTROL_MASK
                | gdk::ModifierType::ALT_MASK
                | gdk::ModifierType::SUPER_MASK);
        let ctrl = mods == gdk::ModifierType::CONTROL_MASK;
        let alt = mods == gdk::ModifierType::ALT_MASK;
        let none = mods.is_empty();
        let in_text = gtk::prelude::GtkWindowExt::focus(&s.window)
            .is_some_and(|w| w.is::<gtk::Editable>() || w.is::<gtk::TextView>());

        if alt && key == gdk::Key::Left {
            s.pop();
            return glib::Propagation::Stop;
        }
        if none && key == gdk::Key::F11 {
            if s.window.is_fullscreen() {
                s.window.unfullscreen();
            } else {
                s.window.fullscreen();
            }
            return glib::Propagation::Stop;
        }
        if none && key == gdk::Key::Escape {
            if s.window.is_fullscreen() {
                s.window.unfullscreen();
                return glib::Propagation::Stop;
            }
            if !in_text {
                s.pop();
                return glib::Propagation::Stop;
            }
            return glib::Propagation::Proceed;
        }
        if none && key == gdk::Key::F5 {
            if let Some(page) = s.current_page() {
                if let Some(f) = page.refresh_action.borrow().clone() {
                    f();
                    return glib::Propagation::Stop;
                }
            }
        }
        if ctrl {
            match key.to_unicode() {
                Some('f' | 'F') => {
                    if let Some(page) = s.current_page() {
                        if let Some(f) = page.focus_search.borrow().clone() {
                            f();
                            return glib::Propagation::Stop;
                        }
                    }
                    s.switch_tab(Tab::More);
                    if let Some(page) = s.current_page() {
                        if let Some(f) = page.focus_search.borrow().clone() {
                            f();
                        }
                    }
                    return glib::Propagation::Stop;
                }
                Some('r' | 'R') => {
                    if let Some(page) = s.current_page() {
                        if let Some(f) = page.refresh_action.borrow().clone() {
                            f();
                            return glib::Propagation::Stop;
                        }
                    }
                }
                Some(',') => {
                    crate::settings::open(&s.window, s.app.clone());
                    return glib::Propagation::Stop;
                }
                Some('1') => {
                    s.switch_tab(Tab::Discover);
                    return glib::Propagation::Stop;
                }
                Some('2') => {
                    s.switch_tab(Tab::Library);
                    return glib::Propagation::Stop;
                }
                Some('3') => {
                    crate::media::open_downloads(&s.window, s.app.clone());
                    return glib::Propagation::Stop;
                }
                Some('4') => {
                    s.switch_tab(Tab::Sites);
                    return glib::Propagation::Stop;
                }
                Some('5') => {
                    s.switch_tab(Tab::More);
                    return glib::Propagation::Stop;
                }
                _ => {}
            }
        }
        glib::Propagation::Proceed
    });
    window.add_controller(controller);

    let app = shell.app.clone();
    let previous = Cell::new(None::<std::time::Instant>);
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
        s.reset_all();
        w.set_child(gtk::Widget::NONE);
        glib::Propagation::Proceed
    });

    sites::discover(shell);
    window.present();
}

struct LibraryEntry {
    work: park_ffi::LibraryWork,
    cover: String,
    search_blob: String,
    stored: Value,
}

fn collect_search_blob(work: &park_ffi::LibraryWork, stored: &Value) -> String {
    let mut parts = vec![work.title.clone(), work.source.clone()];
    parts.extend(work.category_names.iter().cloned());
    for author in rows(&stored["authors"]).iter().filter_map(Value::as_str) {
        parts.push(author.to_owned());
    }
    for tag in rows(&stored["tags"]) {
        if let Some(s) = tag.as_str() {
            parts.push(s.to_owned());
        } else {
            for t in rows(&tag["tags"]) {
                if let Some(name) = t["name"].as_str() {
                    parts.push(name.to_owned());
                }
            }
        }
    }
    parts.join(" ").to_lowercase()
}

fn library(shell: Rc<Shell>, initial_favorites: bool) {
    let page = shell.page(&shell.tr("书库"), true);
    let top = row(8);
    let bar = row(6);
    let search = gtk::SearchEntry::new();
    search.set_hexpand(true);
    search.set_placeholder_text(Some(&shell.tr("搜索作品名、标签或作者")));
    top.append(&search);
    page.body.append(&top);

    let list = column(8);
    let active_favorites = Rc::new(Cell::new(initial_favorites));

    let fav_btn = gtk::Button::with_label(&shell.tr("收藏"));
    fav_btn.add_css_class("park-pill");
    let hist_btn = gtk::Button::with_label(&shell.tr("最近阅读"));
    hist_btn.add_css_class("park-pill");
    let sync_subtabs = Rc::new({
        let (fav_btn, hist_btn) = (fav_btn.clone(), hist_btn.clone());
        move |fav: bool| {
            if fav {
                fav_btn.add_css_class("park-tab-active");
                hist_btn.remove_css_class("park-tab-active");
            } else {
                hist_btn.add_css_class("park-tab-active");
                fav_btn.remove_css_class("park-tab-active");
            }
        }
    });
    sync_subtabs(initial_favorites);

    bar.append(&fav_btn);
    bar.append(&hist_btn);
    let s = shell.clone();
    bar.append(&pill_button(&shell.tr("分类"), move || {
        categories::open(s.clone(), None)
    }));
    let s = shell.clone();
    bar.append(&pill_button(&shell.tr("只读文件夹"), move || {
        folders::open(s.clone())
    }));
    let s = shell.clone();
    bar.append(&pill_button(&shell.tr("酒馆"), move || {
        tavern::open(s.clone())
    }));
    page.body.append(&bar);
    page.body.append(&list);

    let searchable_rows: Rc<RefCell<Vec<(gtk::Widget, String)>>> =
        Rc::new(RefCell::new(Vec::new()));
    let filter_rows = searchable_rows.clone();
    search.connect_search_changed(move |input| {
        let q = input.text().trim().to_lowercase();
        for (widget, blob) in filter_rows.borrow().iter() {
            widget.set_visible(q.is_empty() || blob.contains(&q));
        }
    });

    {
        let input = search.clone();
        page.set_search_focus(move || {
            input.grab_focus();
        });
    }
    {
        let (s, p, l, af, q, sr) = (
            shell.clone(),
            page.clone(),
            list.clone(),
            active_favorites.clone(),
            search.clone(),
            searchable_rows.clone(),
        );
        page.set_refresh(move || {
            shelf(
                s.clone(),
                p.clone(),
                l.clone(),
                af.get(),
                q.clone(),
                sr.clone(),
            );
        });
    }

    for (btn, is_fav) in [(fav_btn, true), (hist_btn, false)] {
        let (s, p, l, af, sync, q, sr) = (
            shell.clone(),
            page.clone(),
            list.clone(),
            active_favorites.clone(),
            sync_subtabs.clone(),
            search.clone(),
            searchable_rows.clone(),
        );
        btn.connect_clicked(move |_| {
            af.set(is_fav);
            sync(is_fav);
            q.set_text("");
            shelf(
                s.clone(),
                p.clone(),
                l.clone(),
                is_fav,
                q.clone(),
                sr.clone(),
            );
        });
    }

    shelf(
        shell,
        page,
        list,
        initial_favorites,
        search,
        searchable_rows,
    );
}

fn shelf(
    shell: Rc<Shell>,
    page: Page,
    list: gtk::Box,
    favorites: bool,
    search: gtk::SearchEntry,
    searchable_rows: Rc<RefCell<Vec<(gtk::Widget, String)>>>,
) {
    page.scope.cancel();
    searchable_rows.borrow_mut().clear();
    loading(&list, &shell.app);
    let store = shell.app.store.clone();
    page.scope.clone().run(
        move |_| {
            let mut works = store.library_works().map_err(|_| "加载失败")?;
            works.retain(|w| {
                if favorites {
                    w.favorite
                } else {
                    w.history_ms.is_some()
                }
            });
            if !favorites {
                works.sort_by_key(|w| std::cmp::Reverse(w.history_ms));
            }
            let mut entries = Vec::with_capacity(works.len());
            for work in works {
                let stored = store
                    .stored_work(work.source.clone(), work.work_id.clone())
                    .ok()
                    .flatten()
                    .and_then(|raw| serde_json::from_str::<Value>(&raw).ok())
                    .unwrap_or(Value::Null);
                let cover = string(&stored, "cover");
                let search_blob = collect_search_blob(&work, &stored);
                entries.push(LibraryEntry {
                    work,
                    cover,
                    search_blob,
                    stored,
                });
            }
            Ok(entries)
        },
        move |result| {
            clear(&list);
            searchable_rows.borrow_mut().clear();
            let entries = match result {
                Ok(w) => w,
                Err(e) => {
                    let target = list.clone();
                    failure(&list, &shell.app.clone(), e, move || {
                        shelf(
                            shell.clone(),
                            page.clone(),
                            target.clone(),
                            favorites,
                            search.clone(),
                            searchable_rows.clone(),
                        )
                    });
                    return;
                }
            };
            if !favorites && !entries.is_empty() {
                let header = row(8);
                let count = dim_label(
                    &shell
                        .tr("{value0} 部作品")
                        .replace("{value0}", &entries.len().to_string()),
                );
                count.set_hexpand(true);
                header.append(&count);
                let rows_data = entries
                    .iter()
                    .filter_map(|e| {
                        e.work
                            .history_ms
                            .map(|stamp| (e.work.source.clone(), e.work.work_id.clone(), stamp))
                    })
                    .collect();
                header.append(&remove_visits(
                    &shell,
                    &page,
                    &list,
                    rows_data,
                    true,
                    search.clone(),
                    searchable_rows.clone(),
                ));
                list.append(&header);
            }
            if entries.is_empty() {
                let empty = dim_label(&shell.tr("暂无内容"));
                empty.set_halign(gtk::Align::Center);
                empty.set_margin_top(32);
                list.append(&empty);
                return;
            }
            let grid = gtk::FlowBox::builder()
                .homogeneous(true)
                .selection_mode(gtk::SelectionMode::None)
                .column_spacing(12)
                .row_spacing(12)
                .min_children_per_line(1)
                .max_children_per_line(8)
                .build();
            let mut cover_jobs = Vec::new();
            let current_query = search.text().trim().to_lowercase();
            let data_saving = shell.app.data_saving();

            for entry in entries {
                let work = entry.work;
                let outer = column(6);
                outer.add_css_class("park-card-box");
                let card_w = 176;
                let card_h = 240;

                let open_btn = gtk::Button::new();
                open_btn.add_css_class("flat");
                let inner = column(6);
                let domain = work.content_domain.as_deref().unwrap_or("");
                if !entry.cover.is_empty() && !data_saving {
                    let picture = gtk::Picture::new();
                    picture.set_size_request(card_w, card_h);
                    picture.set_can_shrink(true);
                    picture.set_content_fit(gtk::ContentFit::Contain);
                    picture.add_css_class("park-cover-frame");
                    inner.append(&picture);
                    cover_jobs.push((work.source.clone(), picture, entry.cover.clone()));
                } else {
                    inner.append(&make_cover_placeholder(card_w, card_h, domain, &work.media));
                }

                let title_lbl = label(&work.title);
                title_lbl.add_css_class("park-card-title");
                title_lbl.set_lines(2);
                title_lbl.set_ellipsize(gtk::pango::EllipsizeMode::End);
                title_lbl.set_width_chars(16);
                title_lbl.set_max_width_chars(22);
                inner.append(&title_lbl);

                let mut meta_parts = vec![work.source.clone()];
                if !work.category_names.is_empty() {
                    meta_parts.push(work.category_names.join(" · "));
                } else if !favorites {
                    if let Some(ch) = work
                        .history_chapter
                        .as_deref()
                        .filter(|s| !s.is_empty() && *s != "_")
                    {
                        meta_parts.push(ch.to_owned());
                    }
                    if work.history_page > 0 {
                        meta_parts.push(format!("P{}", work.history_page + 1));
                    }
                }
                let sub = label(&meta_parts.join(" · "));
                sub.add_css_class("park-card-meta");
                sub.set_lines(1);
                sub.set_ellipsize(gtk::pango::EllipsizeMode::End);
                inner.append(&sub);
                open_btn.set_child(Some(&inner));
                open_btn.set_tooltip_text(Some(&work.title));

                let open_action: Rc<dyn Fn()> = {
                    let s = shell.clone();
                    let source = work.source.clone();
                    let work_id = work.work_id.clone();
                    let title = work.title.clone();
                    Rc::new(move || {
                        if source == "local" {
                            let key = ChapterKey {
                                source: source.clone(),
                                work_id: work_id.clone(),
                                chapter_id: "_".into(),
                            };
                            offline_reader(&s.window, s.app.clone(), key, title.clone());
                        } else {
                            browse::stored(s.clone(), &source, &work_id);
                        }
                    })
                };
                {
                    let action = open_action.clone();
                    open_btn.connect_clicked(move |_| action());
                }
                outer.append(&open_btn);

                let footer = row(6);
                if work.favorite {
                    let (s, id) = (shell.clone(), (work.source.clone(), work.work_id.clone()));
                    let cat_btn = button(&shell.tr("分类"), move || {
                        categories::open(s.clone(), Some(id.clone()))
                    });
                    cat_btn.add_css_class("park-chip");
                    footer.append(&cat_btn);
                }
                if !favorites {
                    if let Some(stamp) = work.history_ms {
                        let rem = remove_visits(
                            &shell,
                            &page,
                            &list,
                            vec![(work.source.clone(), work.work_id.clone(), stamp)],
                            false,
                            search.clone(),
                            searchable_rows.clone(),
                        );
                        rem.add_css_class("park-chip");
                        footer.append(&rem);
                    }
                }
                if footer.first_child().is_some() {
                    outer.append(&footer);
                }

                let mut menu_item = if entry.stored.is_object() {
                    entry.stored
                } else {
                    json!({"id": work.work_id, "title": work.title, "cover": entry.cover})
                };
                if string(&menu_item, "id").is_empty() {
                    menu_item["id"] = json!(work.work_id);
                }
                if string(&menu_item, "title").is_empty() {
                    menu_item["title"] = json!(work.title);
                }
                let child_wrapper = gtk::FlowBoxChild::new();
                child_wrapper.set_child(Some(&outer));
                let hide_ref = child_wrapper.downgrade();
                attach_work_menu(
                    &outer,
                    shell.clone(),
                    work.source.clone(),
                    menu_item,
                    open_action,
                    Some(Rc::new(move |visible| {
                        if let Some(w) = hide_ref.upgrade() {
                            w.set_visible(visible);
                        }
                    })),
                );
                if !current_query.is_empty() && !entry.search_blob.contains(&current_query) {
                    child_wrapper.set_visible(false);
                }
                searchable_rows
                    .borrow_mut()
                    .push((child_wrapper.clone().upcast(), entry.search_blob));
                grid.insert(&child_wrapper, -1);
            }
            list.append(&grid);
            load_multi_source_covers(&shell.app, &page.scope, cover_jobs);
        },
    );
}

fn remove_visits(
    s: &Rc<Shell>,
    page: &Page,
    list: &gtk::Box,
    rows_to_remove: Vec<(String, String, i64)>,
    all: bool,
    search: gtk::SearchEntry,
    searchable_rows: Rc<RefCell<Vec<(gtk::Widget, String)>>>,
) -> gtk::Button {
    let caption = s.tr(if all { "清空历史" } else { "移除" });
    let (s, p, list) = (s.clone(), page.clone(), list.downgrade());
    button(&caption, move || {
        let Some(list) = list.upgrade() else { return };
        let (s, p, rows_to_remove, search, searchable_rows) = (
            s.clone(),
            p.clone(),
            rows_to_remove.clone(),
            search.clone(),
            searchable_rows.clone(),
        );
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
                    let entries = rows_to_remove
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
                        s.toast(&s.tr(key));
                    } else {
                        s.toast(&s.tr("完成"));
                        shelf(s, p, list, false, search, searchable_rows);
                    }
                },
            );
        });
    })
}
