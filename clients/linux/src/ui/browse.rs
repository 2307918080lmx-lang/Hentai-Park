use super::*;
use park_ffi::{BrowseMethod, DownloadBook, OfflineChapter};
use std::{cell::Cell, collections::VecDeque};

mod comments;
mod community;
mod filters;

pub(super) fn site(shell: Rc<Shell>, source: String, name: String) {
    let p = shell.page(&name, false);
    manifest(shell.clone(), p.clone(), source, move |s, p, m| {
        let feed = m["defaultFeed"]
            .as_str()
            .or_else(|| m["feeds"][0]["key"].as_str())
            .unwrap_or("")
            .to_string();
        let list = Rc::new(Catalog {
            shell: s.clone(),
            page: p.clone(),
            manifest: Rc::new(m),
            feed: RefCell::new(feed),
            explicit_search: false,
            loading_page: Cell::new(None),
            displayed: RefCell::new(Value::Null),
            footer: column(6),
            next: Cell::new(None),
            empty: Cell::new(0),
            seen: RefCell::new(HashSet::new()),
            size: Cell::new(None),
            grid: RefCell::new(None),
            preset: RefCell::new(Value::Null),
            common: RefCell::new(json!({})),
            query: RefCell::new(String::new()),
            options: RefCell::new(json!({})),
            cursors: RefCell::new(vec![Value::Null]),
            out: column(6),
        });
        let toolbar = row(8);
        let feeds = rows(&list.manifest["feeds"]);
        if !feeds.is_empty() {
            let choices = gtk::ComboBoxText::new();
            for f in feeds {
                choices.append(f["key"].as_str(), &s.tr(&string(f, "label")));
            }
            choices.set_active_id(Some(&list.feed.borrow()));
            let c = list.clone();
            choices.connect_changed(move |v| {
                if let Some(key) = v.active_id() {
                    *c.feed.borrow_mut() = key.to_string();
                    c.query.borrow_mut().clear();
                    c.enter_feed();
                }
            });
            toolbar.append(&choices);
        }
        if list.manifest["capabilities"]["search"] == true {
            let search = gtk::SearchEntry::new();
            search.set_hexpand(true);
            search.set_placeholder_text(Some(&s.tr("搜索作品名、标签或作者")));
            let c = list.clone();
            search.connect_activate(move |v| {
                *c.query.borrow_mut() = v.text().trim().to_string();
                filters::restore(c.clone());
            });
            toolbar.append(&search);
        }
        p.body.append(&toolbar);
        let actions = row(6);
        let (s1, m) = (s.clone(), list.manifest.clone());
        actions.append(&button(&s.tr("站点设置"), move || {
            super::site_settings::open(s1.clone(), m.clone())
        }));
        if list.manifest["account"].is_object() {
            let (s1, m) = (s.clone(), list.manifest.clone());
            actions.append(&button(&s.tr("站点账号"), move || {
                super::site_settings::account(s1.clone(), m.clone())
            }));
        }
        if feeds.iter().any(|f| {
            !rows(&f["options"]).is_empty()
                || f["commonFilters"]
                    .as_object()
                    .is_some_and(|o| !o.is_empty())
        }) || list.manifest["searchCommonFilters"]
            .as_object()
            .is_some_and(|o| !o.is_empty())
            || !rows(&list.manifest["searchFilters"]).is_empty()
        {
            let c = list.clone();
            actions.append(&button(&s.tr("筛选"), move || filters::open(c.clone())));
        }
        if let Some(url) = list.manifest["homepage"].as_str().filter(|s| !s.is_empty()) {
            let (s, p, k, url) = (
                s.clone(),
                p.clone(),
                string(&list.manifest, "key"),
                url.to_owned(),
            );
            let tr = s.tr("打开原站");
            actions.append(&button(&tr, move || {
                open_site(s.clone(), p.clone(), k.clone(), url.clone())
            }));
        }
        p.body.append(&actions);
        community::actions(&list, &actions);
        p.body.append(&list.out);
        list.resume_on_map();
        if !list.feed.borrow().is_empty() {
            list.enter_feed();
        }
    });
}

fn manifest(
    shell: Rc<Shell>,
    page: Page,
    source: String,
    ready: impl FnOnce(Rc<Shell>, Page, Value) + 'static,
) {
    loading(&page.body, &shell.app);
    let service = shell.app.service.clone();
    page.scope.clone().run(
        move |r| parse(&service.source_manifest(source, r).map_err(source_error)?),
        move |m| {
            clear(&page.body);
            match m {
                Ok(m) => ready(shell, page, m),
                Err(e) => page.body.append(&label(&shell.tr(e))),
            }
        },
    );
}

fn open_site(shell: Rc<Shell>, page: Page, source: String, url: String) {
    let (service, site, address) = (shell.app.service.clone(), source.clone(), url.clone());
    page.scope.clone().run(
        move |r| {
            service
                .site_document(site, address, false, r)
                .map_err(source_error)
        },
        move |result| match result {
            Ok(session) => crate::browser::open_site(
                &shell.window,
                &shell.app.browser,
                &source,
                session,
                &url,
                false,
                &shell.tr("完成"),
                |_| {},
            ),
            Err(e) => page.body.append(&label(&shell.tr(e))),
        },
    );
}

// The core retains the original authorized read and decides whether it may be
// repeated. Closing a verification window never runs the read again.
pub(super) fn read(
    shell: Rc<Shell>,
    page: Page,
    source: String,
    method: BrowseMethod,
    args: Value,
    done: impl FnOnce(UiResult<Value>) + 'static,
) {
    read_mode(shell, page, source, method, args, true, done);
}

pub(super) fn read_mode(
    shell: Rc<Shell>,
    page: Page,
    source: String,
    method: BrowseMethod,
    args: Value,
    interactive: bool,
    done: impl FnOnce(UiResult<Value>) + 'static,
) {
    let (service, site) = (shell.app.service.clone(), source.clone());
    let token = page.scope.token();
    page.scope.clone().run(
        move |r| {
            let manifest = parse(
                &service
                    .source_manifest(site.clone(), r.clone())
                    .map_err(source_error)?,
            )?;
            if manifest["account"]["required"] == true
                || manifest["account"]["managedAccount"] == true
            {
                if !service
                    .site_account(site.clone(), r.clone())
                    .map_err(source_error)?
                    .logged_in
                {
                    return Err("需要登录");
                }
            }
            service
                .browse(site, method, args.to_string(), r)
                .map_err(source_error)
        },
        move |result| {
            let reply = match result {
                Ok(reply) => reply,
                Err(e) => {
                    done(Err(e));
                    return;
                }
            };
            if let Some(payload) = reply.content {
                done(parse(&payload));
                return;
            }
            let Some(manual) = reply
                .confirmation
                .filter(|m| interactive && m.can_read_again())
            else {
                done(Err("站点验证暂未完成"));
                return;
            };
            let intent = manual.clone();
            page.scope.clone().run(
                move |r| intent.session(r).map_err(source_error),
                move |result| {
                    let session = match result {
                        Ok(s) => s,
                        Err(e) => {
                            done(Err(e));
                            return;
                        }
                    };
                    let done = RefCell::new(Some(done));
                    crate::browser::open_site(
                        &shell.window,
                        &shell.app.browser,
                        &source,
                        session,
                        &manual.url(),
                        false,
                        &shell.tr("完成"),
                        move |ok| {
                            let Some(callback) = done.borrow_mut().take() else {
                                return;
                            };
                            if !page.scope.current(&token) {
                                return;
                            }
                            if !ok {
                                callback(Err("站点验证暂未完成"));
                                return;
                            }
                            let intent = manual.clone();
                            page.scope.run(
                                move |r| parse(&intent.read_again(r).map_err(source_error)?),
                                callback,
                            );
                        },
                    );
                },
            );
        },
    );
}

struct Catalog {
    explicit_search: bool,
    loading_page: Cell<Option<usize>>,
    displayed: RefCell<Value>,
    next: Cell<Option<usize>>,
    empty: Cell<u8>,
    seen: RefCell<HashSet<String>>,
    footer: gtk::Box,
    size: Cell<Option<(i32, i32)>>,
    grid: RefCell<Option<gtk::FlowBox>>,
    shell: Rc<Shell>,
    page: Page,
    manifest: Rc<Value>,
    feed: RefCell<String>,
    query: RefCell<String>,
    options: RefCell<Value>,
    preset: RefCell<Value>,
    common: RefCell<Value>,
    cursors: RefCell<Vec<Value>>,
    out: gtk::Box,
}

impl Catalog {
    fn enter_feed(self: &Rc<Self>) {
        self.page.scope.cancel();
        self.next.set(None);
        self.loading_page.set(None);
        clear(&self.footer);
        clear(&self.out);
        if self.shell.app.data_saving() {
            let c = self.clone();
            self.footer
                .append(&button(&self.shell.tr("加载更多"), move || {
                    filters::restore(c.clone())
                }));
        } else {
            filters::restore(self.clone());
        }
    }
    fn resume_on_map(self: &Rc<Self>) {
        let weak = Rc::downgrade(self);
        self.shell.window.connect_is_active_notify(move |_| {
            if let Some(c) = weak.upgrade() {
                c.check_next();
            }
        });
        self.page.body.append(&self.footer);
        let weak = Rc::downgrade(self);
        self.page.attach_auto_paginate(move || {
            if let Some(c) = weak.upgrade() {
                c.check_next();
            }
        });
    }
    fn check_next(self: &Rc<Self>) {
        if self.shell.app.data_saving()
            || !self.shell.window.is_active()
            || !self.page.scroll.is_mapped()
            || self.loading_page.get().is_some()
            || self.empty.get() >= 4
        {
            return;
        }
        let a = self.page.scroll.vadjustment();
        if a.page_size() > 0.
            && a.value() + a.page_size() >= a.upper() - self.footer.height() as f64
        {
            if let Some(index) = self.next.get() {
                self.load(index);
            }
        }
    }
    fn reload(self: &Rc<Self>) {
        *self.cursors.borrow_mut() = vec![Value::Null];
        self.load(0);
    }
    fn load(self: &Rc<Self>, index: usize) {
        self.loading_page.set(Some(index));
        self.next.set(None);
        if index == 0 {
            self.page.scope.cancel();
        }
        loading(&self.footer, &self.shell.app);
        let query = self.query.borrow().clone();
        let key = string(&self.manifest, "key");
        let c = self.clone();
        let cursor = self.cursors.borrow()[index].clone();
        let (method, args) = if query.is_empty() && !self.explicit_search {
            (
                BrowseMethod::Feed,
                json!([*self.feed.borrow(),{"page":index+1,"cursor":cursor,"options":*self.options.borrow(),"common":*self.common.borrow()}]),
            )
        } else {
            (
                BrowseMethod::Search,
                json!([{"page":index+1,"cursor":cursor,"keyword":query,"filters":*self.options.borrow(),"common":*self.common.borrow()}]),
            )
        };
        let same = self.displayed.borrow().eq(&args);
        if index == 0 && !same {
            clear(&self.out);
        }
        let next_args = args.clone();
        let short_method = if matches!(method, BrowseMethod::Feed) {
            "feed"
        } else {
            "search"
        };
        read(
            self.shell.clone(),
            self.page.clone(),
            key,
            method,
            args,
            move |result| {
                c.loading_page.set(None);
                let data = match result {
                    Ok(data) => data,
                    Err(e) => {
                        if matches!(
                            e,
                            "需要登录" | "访问受限，请在原站检查权限" | "站点验证暂未完成"
                        ) {
                            clear(&c.out);
                            c.grid.take();
                            c.seen.borrow_mut().clear();
                        }
                        let retry = c.clone();
                        failure(&c.footer, &c.shell.app, e, move || retry.load(index));
                        return;
                    }
                };
                if index == 0 {
                    *c.displayed.borrow_mut() = next_args.clone();
                    c.seen.borrow_mut().clear();
                    c.empty.set(0);
                    c.size.set(None);
                    c.grid.take();
                    clear(&c.out);
                    if !same {
                        c.page.scroll.vadjustment().set_value(0.);
                    }
                }
                clear(&c.footer);
                let next_cursor = data["cursor"].clone();
                let has_next = data["hasNext"] == true
                    && (next_cursor.is_null()
                        || !c.cursors.borrow()[..=index].contains(&next_cursor));
                if data["hasNext"] == true && !has_next {
                    let retry = c.clone();
                    failure(
                        &c.footer,
                        &c.shell.app,
                        "分页链接重复，请重试重新加载。",
                        move || retry.reload(),
                    );
                }
                if has_next {
                    c.cursors.borrow_mut().truncate(index + 1);
                    c.cursors.borrow_mut().push(next_cursor);
                    c.next.set(Some(index + 1));
                    let next = c.clone();
                    c.footer.append(&button(&c.shell.tr("加载更多"), move || {
                        next.empty.set(0);
                        next.load(index + 1);
                    }));
                }
                let mut items = rows(&data["items"]).to_vec();
                items.extend(
                    rows(&data["sections"])
                        .iter()
                        .flat_map(|v| rows(&v["items"]).iter().cloned()),
                );
                let continuation = has_next.then(
                    || json!({"method":short_method,"args":next_args,"cursor":data["cursor"]}),
                );
                let source = string(&c.manifest, "key");
                items.retain(|item| {
                    let id = string(item, "id");
                    !id.is_empty()
                        && !blocked(&c.shell, &source, item)
                        && c.seen.borrow_mut().insert(id)
                });
                if items.is_empty() {
                    c.empty.set(c.empty.get().saturating_add(1));
                    if !has_next && c.seen.borrow().is_empty() {
                        c.out.append(&label(&c.shell.tr("暂无内容")));
                    }
                } else {
                    c.empty.set(0);
                    let list = list_layout(&c.manifest);
                    let (w, h) = c
                        .size
                        .get()
                        .unwrap_or_else(|| card_dimensions(&c.manifest, &items));
                    c.size.set(Some((w, h)));
                    let grid = c
                        .grid
                        .borrow_mut()
                        .get_or_insert_with(|| {
                            short_video_button(&c.shell, &c.out, &c.manifest, &items, continuation);
                            let grid = card_grid(list);
                            c.out.append(&grid);
                            grid
                        })
                        .clone();
                    let covers = Covers::default();
                    for item in items {
                        grid.insert(
                            &build_work_card(&c.shell, &c.manifest, &item, w, h, list, &covers),
                            -1,
                        );
                    }
                    load_source_covers(
                        &c.shell.app,
                        &c.page.scope,
                        source,
                        covers,
                        Default::default(),
                    );
                }
                c.out.clone().add_tick_callback(move |_, _| {
                    c.check_next();
                    glib::ControlFlow::Break
                });
            },
        );
    }
}

pub(super) fn blocked(shell: &Shell, source: &str, item: &Value) -> bool {
    crate::media::is_blocked(&shell.app, source, item)
}

fn short_video_button(
    shell: &Rc<Shell>,
    out: &gtk::Box,
    manifest: &Value,
    entries: &[Value],
    next: Option<Value>,
) {
    if !entries.is_empty()
        && (manifest["category"] == "shortvideo" || manifest["postShortVideos"] == true)
    {
        let (s, site, videos) = (
            shell.clone(),
            string(manifest, "key"),
            Rc::new(entries.to_vec()),
        );
        out.append(&button(&s.clone().tr("短视频模式"), move || {
            crate::media::paged_short_videos(
                &s.window,
                s.app.clone(),
                site.clone(),
                videos.clone(),
                next.clone(),
            )
        }));
    }
}

fn list_layout(m: &Value) -> bool {
    m["browseLayout"] == "list" || m["type"] == "novel" || m["type"] == "article"
}
fn card_grid(list: bool) -> gtk::FlowBox {
    gtk::FlowBox::builder()
        .homogeneous(true)
        .selection_mode(gtk::SelectionMode::None)
        .column_spacing(8)
        .row_spacing(10)
        .min_children_per_line(1)
        .max_children_per_line(if list { 1 } else { 16 })
        .build()
}
pub(super) fn card_dimensions(m: &Value, items: &[Value]) -> (i32, i32) {
    let mut ratios: Vec<_> = items
        .iter()
        .filter_map(|v| v["coverAspect"].as_f64())
        .filter(|a| a.is_finite() && *a > 0.)
        .collect();
    ratios.sort_by(f64::total_cmp);
    let fallback = match m["type"].as_str() {
        Some("video" | "voice" | "article") => 16. / 9.,
        _ => 0.7,
    };
    let aspect = if m["type"] == "novel" {
        0.7
    } else {
        ratios
            .get(ratios.len() / 2)
            .copied()
            .unwrap_or(fallback)
            .clamp(0.5, 1.9)
    };
    let w = if aspect > 1. { 240 } else { 156 };
    (w, (w as f64 / aspect).round() as i32)
}
pub(super) fn build_work_card(
    shell: &Rc<Shell>,
    manifest: &Rc<Value>,
    item: &Value,
    w: i32,
    h: i32,
    list: bool,
    covers: &Covers,
) -> gtk::Button {
    let inner = if list { row(10) } else { column(6) };
    let cover = string(item, "cover");
    if !cover.is_empty() && !shell.app.data_saving() {
        let picture = gtk::Picture::new();
        picture.set_content_fit(gtk::ContentFit::Contain);
        picture.set_size_request(if list { 68 } else { w }, if list { 84 } else { h });
        picture.set_can_shrink(true);
        picture.add_css_class("park-cover");
        inner.append(&picture);
        covers.borrow_mut().push_back((picture, cover, None));
    } else if !list {
        inner.append(&make_cover_placeholder(
            w,
            h,
            &string(manifest, "category"),
            &string(manifest, "type"),
        ));
    }
    let title = label(&string(item, "title"));
    title.set_lines(2);
    title.set_max_width_chars(if list { 72 } else { w / 9 });
    title.set_ellipsize(gtk::pango::EllipsizeMode::End);
    if manifest["category"] != "live" {
        inner.append(&title);
    }
    let b = gtk::Button::new();
    b.update_property(&[gtk::accessible::Property::Label(&string(item, "title"))]);
    b.add_css_class("park-card");
    b.set_child(Some(&inner));
    b.set_tooltip_text(item["title"].as_str());
    let (s, m, work) = (shell.clone(), manifest.clone(), item.clone());
    let open = Rc::new(move || detail(s.clone(), m.clone(), work.clone()));
    let action = open.clone();
    b.connect_clicked(move |_| action());
    let weak = b.downgrade();
    attach_work_menu(
        &b,
        shell.clone(),
        string(manifest, "key"),
        item.clone(),
        open,
        Some(Rc::new(move |visible| {
            if let Some(card) = weak.upgrade() {
                if let Some(parent) = card.parent().and_downcast::<gtk::FlowBoxChild>() {
                    parent.set_visible(visible);
                }
                card.set_visible(visible);
            }
        })),
    );
    b
}
pub(super) fn cards(
    shell: Rc<Shell>,
    page: &Page,
    out: &gtk::Box,
    manifest: Rc<Value>,
    items: Vec<Value>,
    next: Option<Value>,
) {
    let source = string(&manifest, "key");
    let entries = items
        .into_iter()
        .filter(|i| !string(i, "id").is_empty() && !blocked(&shell, &source, i))
        .collect::<Vec<_>>();
    if entries.is_empty() {
        out.append(&label(&shell.tr("暂无内容")));
        return;
    }
    short_video_button(&shell, out, &manifest, &entries, next);
    let list = list_layout(&manifest);
    let grid = card_grid(list);
    let (w, h) = card_dimensions(&manifest, &entries);
    let covers = Covers::default();
    for item in entries {
        grid.insert(
            &build_work_card(&shell, &manifest, &item, w, h, list, &covers),
            -1,
        );
    }
    out.append(&grid);
    load_source_covers(&shell.app, &page.scope, source, covers, Default::default());
}
pub(super) type Covers = Rc<RefCell<VecDeque<(gtk::Picture, String, Option<[u32; 4]>)>>>;
type Failed = Rc<RefCell<HashSet<String>>>;
pub(super) fn load_source_covers(
    app: &App,
    scope: &Scope,
    source: String,
    covers: Covers,
    failed: Failed,
) {
    if covers.borrow().is_empty() || app.data_saving() {
        return;
    }
    let blur = app.pref_bool("blurCovers");
    let (service, store, scope) = (app.service.clone(), app.store.clone(), scope.clone());
    scope.clone().run(
        move |r| {
            service
                .source_images(source, store, r)
                .map_err(source_error)
        },
        move |res| {
            if let Ok(images) = res {
                for _ in 0..3 {
                    next_cover_tracked(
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
fn next_cover(scope: Scope, images: Arc<park_ffi::SourceImages>, covers: Covers) {
    next_cover_tracked(scope, images, covers, Default::default(), false);
}
pub(super) fn next_cover_tracked(
    scope: Scope,
    images: Arc<park_ffi::SourceImages>,
    covers: Covers,
    failed: Failed,
    blur: bool,
) {
    let Some((picture, address, region)) = covers.borrow_mut().pop_front() else {
        return;
    };
    let loader = images.clone();
    let key = address.clone();
    scope.clone().run(
        move |r| {
            reader::Pixels::decode_cover(
                loader.load(address, r).map_err(source_error)?,
                true,
                region,
                blur,
            )
        },
        move |result| {
            if let Ok(pixels) = result {
                picture.set_alternative_text(Some(&pixels.metadata));
                picture.set_paintable(Some(&pixels.texture()));
            } else {
                failed.borrow_mut().insert(key);
            }
            next_cover_tracked(scope, images, covers, failed, blur);
        },
    );
}

pub(super) fn stored(shell: Rc<Shell>, source: &str, id: &str) {
    let page = shell.page(&shell.tr("作品详情"), false);
    let source = source.to_owned();
    let id = id.to_owned();
    let (store, site, work) = (shell.app.store.clone(), source.clone(), id.clone());
    manifest(shell, page, source, move |s, p, m| {
        let p2 = p.clone();
        p.scope.run(
            move |_| {
                parse(
                    &store
                        .stored_work(site, work)
                        .map_err(|_| "加载失败")?
                        .ok_or("加载失败")?,
                )
            },
            move |result| match result {
                Ok(i) => load_detail(s, p2, Rc::new(m), i),
                Err(e) => p2.body.append(&label(&s.tr(e))),
            },
        );
    });
}

pub(super) fn detail(shell: Rc<Shell>, manifest: Rc<Value>, item: Value) {
    let page = shell.page(&string(&item, "title"), false);
    load_detail(shell, page, manifest, item);
}
fn load_detail(shell: Rc<Shell>, page: Page, manifest: Rc<Value>, mut preview: Value) {
    loading(&page.body, &shell.app);
    let site = string(&manifest, "key");
    preview["source"] = json!(site);
    let args = json!([preview["id"], preview]);
    let method = if manifest["metadataOnly"] == true {
        BrowseMethod::MetadataDetail
    } else {
        BrowseMethod::Detail
    };
    read(
        shell.clone(),
        page.clone(),
        site.clone(),
        method,
        args,
        move |result| {
            let mut item = match result {
                Ok(item) => item,
                Err(e) => {
                    let target = page.clone();
                    failure(&page.body, &shell.app.clone(), e, move || {
                        load_detail(
                            shell.clone(),
                            target.clone(),
                            manifest.clone(),
                            preview.clone(),
                        )
                    });
                    return;
                }
            };
            if !item.is_object() || item["id"] != preview["id"] || string(&item, "title").is_empty()
            {
                clear(&page.body);
                page.body.append(&label(&shell.tr("站点返回了无效结果")));
                return;
            }
            if item["mediaKind"].is_null() {
                item["mediaKind"] = manifest["type"].clone();
            }
            item["contentDomain"] = manifest["category"].clone();
            let store = shell.app.store.clone();
            let summary = item.to_string();
            let id = string(&item, "id");
            let private = shell.app.incognito() || manifest["metadataOnly"] == true;
            page.scope.clone().run(
                move |_| {
                    let favorite = if private {
                        store.is_favorite(site.clone(), id.clone())
                    } else {
                        store.save_work_summary(site.clone(), summary, None)
                    }
                    .map_err(|_| "加载失败")?;
                    Ok((
                        favorite,
                        store.last_read_chapter(site, id).map_err(|_| "加载失败")?,
                    ))
                },
                move |result| match result {
                    Ok((favorite, last)) => {
                        render_detail(shell, page, manifest, Rc::new(item), favorite, last)
                    }
                    Err(e) => {
                        clear(&page.body);
                        page.body.append(&label(&shell.tr(e)));
                    }
                },
            );
        },
    );
}

fn render_detail(
    shell: Rc<Shell>,
    page: Page,
    m: Rc<Value>,
    item: Rc<Value>,
    favorite: bool,
    last: Option<String>,
) {
    clear(&page.body);
    let title = label(&string(&item, "title"));
    title.add_css_class("title-1");
    title.set_selectable(true);
    let header = row(14);
    let cover = string(&item, "cover");
    if !cover.is_empty() && !shell.app.data_saving() {
        let picture = gtk::Picture::new();
        picture.set_content_fit(gtk::ContentFit::Contain);
        picture.set_size_request(156, 200);
        header.append(&picture);
        load_multi_source_covers(
            &shell.app,
            &page.scope,
            vec![(string(&m, "key"), picture, cover)],
        );
    }
    let info = column(6);
    info.set_hexpand(true);
    info.append(&title);
    info.append(&dim_label(&string(&m, "name")));
    header.append(&info);
    page.body.append(&header);
    for author in rows(&item["authors"]).iter().filter_map(Value::as_str) {
        let link = &item["authorSearch"];
        if let Some(url) = link["url"]
            .as_str()
            .filter(|_| rows(&item["authors"]).len() == 1)
        {
            let (s, p, source, url) = (
                shell.clone(),
                page.clone(),
                string(&m, "key"),
                url.to_owned(),
            );
            page.body.append(&button(author, move || {
                open_site(s.clone(), p.clone(), source.clone(), url.clone())
            }));
        } else {
            let action = if rows(&item["authors"]).len() == 1 {
                link.clone()
            } else {
                Value::Null
            };
            term(&page.body, shell.clone(), m.clone(), author, action);
        }
    }
    let actions = row(8);
    page.body.append(&actions);
    let site = string(&m, "key");
    if m["metadataOnly"] != true {
        let value = Rc::new(Cell::new(favorite));
        let fav = gtk::Button::with_label(&shell.tr(if favorite {
            "取消收藏"
        } else {
            "加入收藏"
        }));
        let (store, s, p, site, summary) = (
            shell.app.store.clone(),
            shell.clone(),
            page.clone(),
            site.clone(),
            item.to_string(),
        );
        fav.connect_clicked(move |b| {
            let (store, site, summary, b, value, s) = (
                store.clone(),
                site.clone(),
                summary.clone(),
                b.clone(),
                value.clone(),
                s.clone(),
            );
            let desired = !value.get();
            b.set_sensitive(false);
            let p2 = p.clone();
            p.scope.run(
                move |_| {
                    store
                        .save_work_summary(site, summary, Some(desired))
                        .map_err(|_| "加载失败")
                },
                move |result| {
                    b.set_sensitive(true);
                    match result {
                        Ok(v) => {
                            value.set(v);
                            b.set_label(&s.tr(if v { "取消收藏" } else { "加入收藏" }));
                        }
                        Err(e) => p2.body.append(&label(&s.tr(e))),
                    }
                },
            );
        });
        actions.append(&fav);
    }
    if m["capabilities"]["comments"] == true && item["commentsAvailable"] != false {
        let (s, site, id) = (shell.clone(), site.clone(), string(&item, "id"));
        actions.append(&button(&shell.tr("评论"), move || {
            comments::open(s.clone(), site.clone(), id.clone(), Value::Null, json!({}))
        }));
    }
    let text = string(&item, "description");
    if !text.is_empty() {
        let l = label(&text);
        l.set_selectable(true);
        page.body.append(&l);
    }
    let tags = gtk::FlowBox::builder()
        .selection_mode(gtk::SelectionMode::None)
        .min_children_per_line(1)
        .max_children_per_line(18)
        .build();
    let add = |name: &str, action: Value| {
        let chip = column(0);
        term(&chip, shell.clone(), m.clone(), name, action);
        tags.insert(&chip, -1);
    };
    for group in rows(&item["tags"]) {
        if let Some(name) = group.as_str() {
            add(name, Value::Null);
        }
        for tag in rows(&group["tags"]) {
            if let Some(name) = tag["name"].as_str() {
                add(name, tag.clone());
            }
        }
    }
    if tags.first_child().is_some() {
        page.body.append(&tags);
    }
    if !rows(&item["thumbnails"]).is_empty() || m["capabilities"]["thumbnails"] == true {
        let (s, m, item) = (shell.clone(), m.clone(), item.clone());
        actions.append(&button(&shell.tr("预览图"), move || {
            let page = s.page(&s.tr("预览图"), false);
            thumbnails(s.clone(), page, m.clone(), item.clone(), 1);
        }));
    }
    let kind = string(&item, "mediaKind");
    let capability = match kind.as_str() {
        "comic" => "chapter",
        "novel" => "textChapter",
        "video" => "videos",
        _ => "",
    };
    if !capability.is_empty() && m["capabilities"][capability] == true {
        let mut chapters = rows(&item["chapters"]).to_vec();
        if chapters.is_empty() && (item["chapters"].is_null() || kind == "video") {
            chapters.push(json!({"id":item["singleChapterId"].as_str().filter(|s|!s.is_empty()).unwrap_or("_"),"title":item["title"]}));
        }
        for ch in chapters {
            let id = string(&ch, "id");
            let title = string(&ch, "title");
            if id.is_empty() {
                continue;
            }
            let key = ChapterKey {
                source: site.clone(),
                work_id: string(&item, "id"),
                chapter_id: id.clone(),
            };
            let line = row(6);
            let resume = last.as_ref() == Some(&id);
            let caption = if ch["title"] == item["title"] {
                shell.tr(if kind == "video" {
                    "播放"
                } else if resume {
                    "继续阅读"
                } else {
                    "开始阅读"
                })
            } else {
                title.clone()
            };
            let (s, k, t, media) = (shell.clone(), key.clone(), title.clone(), kind.clone());
            let start = button(&caption, move || match media.as_str() {
                "comic" => {
                    reader::open_reader(&s.window, s.app.clone(), k.clone(), t.clone(), false)
                }
                "novel" => reader::novel(&s.window, s.app.clone(), k.clone(), t.clone(), false),
                "video" => crate::media::open_video(&s.window, s.app.clone(), k.clone(), t.clone()),
                _ => {}
            });
            start.set_hexpand(true);
            line.append(&start);
            if m["category"] != "live" {
                let (s, item, m, kind) = (shell.clone(), item.clone(), m.clone(), kind.clone());
                line.append(&button(&shell.tr("下载"), move || {
                    crate::media::enqueue(
                        &s.window,
                        s.app.clone(),
                        DownloadBook {
                            source: string(&m, "key"),
                            work: string(&item, "id"),
                            title: string(&item, "title"),
                            media: kind.clone(),
                            domain: string(&m, "category"),
                            cover: item["cover"].as_str().map(str::to_owned),
                            single_chapter_id: item["singleChapterId"].as_str().map(str::to_owned),
                        },
                        OfflineChapter {
                            id: id.clone(),
                            title: title.clone(),
                        },
                    )
                }));
            }
            page.body.append(&line);
        }
    }
    let related = rows(&item["related"]).to_vec();
    super::extras::detail(shell.clone(), &page, m.clone(), item.clone());
    if !related.is_empty() {
        cards(shell, &page, &page.body, m, related, None);
    }
}

pub(super) fn event(shell: Rc<Shell>, event: Value) {
    let source = string(&event, "source");
    let route = &event["route"];
    let page = shell.page(&string(&event, "title"), false);
    if route["kind"] == "post" {
        let (st, key, site) = (
            shell.app.store.clone(),
            string(&event, "key"),
            source.clone(),
        );
        manifest(shell, page, source, move |s, p, m| {
            p.scope.clone().run(
                move |_| st.subscription_post_target(key, site).map_err(source_error),
                move |v| match v {
                    Ok(Some(target)) => community::entries(
                        s,
                        Rc::new(m),
                        json!({"target":target}),
                        false,
                        1,
                        Value::Null,
                    ),
                    _ => p.body.append(&label(&s.tr("暂无内容"))),
                },
            );
        });
        return;
    }
    let id = route["workId"]
        .as_str()
        .filter(|t| !t.is_empty())
        .or_else(|| route["id"].as_str())
        .unwrap_or("")
        .to_string();
    let item = json!({"id":id,"title":event["title"]});
    manifest(shell, page, source, move |s, p, m| {
        load_detail(s, p, Rc::new(m), item)
    });
}

pub(super) fn term(
    target: &gtk::Box,
    shell: Rc<Shell>,
    manifest: Rc<Value>,
    name: &str,
    action: Value,
) {
    if manifest["capabilities"]["search"] != true {
        target.append(&label(name));
        return;
    }
    let keyword = action["keyword"].as_str().unwrap_or(name).to_owned();
    let options = action
        .get("filters")
        .filter(|v| v.is_object())
        .cloned()
        .unwrap_or_else(|| json!({}));
    let name = name.to_owned();
    target.append(&button(&name.clone(), move || {
        let page = shell.page(&name, false);
        let out = column(6);
        page.body.append(&out);
        let list = Rc::new(Catalog {
            shell: shell.clone(),
            page,
            manifest: manifest.clone(),
            feed: RefCell::new(String::new()),
            explicit_search: true,
            loading_page: Cell::new(None),
            displayed: RefCell::new(Value::Null),
            footer: column(6),
            next: Cell::new(None),
            empty: Cell::new(0),
            seen: RefCell::new(HashSet::new()),
            size: Cell::new(None),
            grid: RefCell::new(None),
            preset: RefCell::new(Value::Null),
            common: RefCell::new(json!({})),
            query: RefCell::new(keyword.clone()),
            options: RefCell::new(options.clone()),
            cursors: RefCell::new(vec![Value::Null]),
            out,
        });
        list.resume_on_map();
        list.reload();
    }));
}

fn thumbnails(shell: Rc<Shell>, page: Page, manifest: Rc<Value>, work: Rc<Value>, number: u32) {
    page.scope.cancel();
    loading(&page.body, &shell.app);
    let key = string(&manifest, "key");
    let streamed = manifest["capabilities"]["thumbnails"] == true;
    let scope = page.scope.clone();
    let show = {
        let (shell, page, key, work, manifest) = (
            shell.clone(),
            page.clone(),
            key.clone(),
            work.clone(),
            manifest.clone(),
        );
        move |result: UiResult<Value>| {
            clear(&page.body);
            let result = match result {
                Ok(v) => v,
                Err(e) => {
                    let p = page.clone();
                    failure(&page.body, &shell.app.clone(), e, move || {
                        thumbnails(
                            shell.clone(),
                            p.clone(),
                            manifest.clone(),
                            work.clone(),
                            number,
                        )
                    });
                    return;
                }
            };
            let items = rows(&result["thumbnails"]);
            let has_next = result["hasNext"] == true;
            if streamed {
                let nav = row(8);
                for (caption, enabled, n) in [
                    ("上一页", number > 1, number.saturating_sub(1)),
                    ("下一页", has_next, number + 1),
                ] {
                    let (s, p, m, w) =
                        (shell.clone(), page.clone(), manifest.clone(), work.clone());
                    let b = button(&shell.tr(caption), move || {
                        thumbnails(s.clone(), p.clone(), m.clone(), w.clone(), n)
                    });
                    b.set_sensitive(enabled);
                    nav.append(&b);
                }
                page.body.append(&nav);
            }
            if items.is_empty() {
                page.body.append(&label(&shell.tr("暂无内容")));
                return;
            }
            let grid = gtk::FlowBox::builder()
                .selection_mode(gtk::SelectionMode::None)
                .min_children_per_line(1)
                .max_children_per_line(8)
                .build();
            let requests = Covers::default();
            for item in items {
                let Some(url) = item.as_str().or_else(|| item["url"].as_str()) else {
                    continue;
                };
                let picture = gtk::Picture::new();
                picture.set_size_request(120, 160);
                grid.insert(&picture, -1);
                let part = |k: &str| item[k].as_u64().and_then(|v| u32::try_from(v).ok());
                let region = if item.get("offsetX").is_some() || item.get("offsetY").is_some() {
                    part("width").zip(part("height")).map(|(w, h)| {
                        [
                            part("offsetX").unwrap_or(0),
                            part("offsetY").unwrap_or(0),
                            w,
                            h,
                        ]
                    })
                } else {
                    None
                };
                requests
                    .borrow_mut()
                    .push_back((picture, url.to_owned(), region));
            }
            page.body.append(&grid);
            let (service, store) = (shell.app.service.clone(), shell.app.store.clone());
            scope.clone().run(
                move |r| service.source_images(key, store, r).map_err(source_error),
                move |images| match images {
                    Ok(images) => {
                        for _ in 0..3 {
                            next_cover(scope.clone(), images.clone(), requests.clone());
                        }
                    }
                    Err(e) => page.body.append(&label(&shell.tr(e))),
                },
            );
        }
    };
    if streamed {
        read(
            shell,
            page,
            key,
            BrowseMethod::Thumbnails,
            json!([work["id"], number]),
            show,
        );
    } else {
        show(Ok(json!({"thumbnails":work["thumbnails"]})));
    }
}
