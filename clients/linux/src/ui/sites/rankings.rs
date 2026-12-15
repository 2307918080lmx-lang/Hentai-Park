use super::*;
use park_ffi::{BrowseMethod, CopyCatalog};

pub(super) fn open(shell: Rc<Shell>, sites: &[Value]) {
    let page = shell.page(&shell.tr("排行榜"), false);
    loading(&page.body, &shell.app);
    let keys = sites
        .iter()
        .map(|site| string(site, "key"))
        .collect::<Vec<_>>();
    let service = shell.app.service.clone();
    page.scope.clone().run(
        move |request| {
            let mut result = Vec::new();
            for key in keys {
                let manifest = service
                    .source_manifest(key, request.clone())
                    .map_err(source_error)
                    .and_then(|raw| parse(&raw));
                result.push(manifest);
            }
            Ok(result)
        },
        move |res| {
            clear(&page.body);
            let sources = match res {
                Ok(v) => v,
                Err(e) => {
                    page.body.append(&label(&shell.tr(e)));
                    return;
                }
            };
            for manifest in sources {
                let manifest = match manifest {
                    Ok(value) => value,
                    Err(error) => {
                        page.body.append(&label(&shell.tr(error)));
                        continue;
                    }
                };
                let m = Rc::new(manifest);
                let site = gtk::Expander::new(Some(&string(&m, "name")));
                let boards = column(4);
                let Ok(copy) = CopyCatalog::new(shell.app.locale(), Some(m["i18n"].to_string()))
                else {
                    continue;
                };
                for board in rows(&m["rankings"]) {
                    let name = copy.text(string(board, "label"), Default::default());
                    let metric = copy.text(string(board, "metric"), Default::default());
                    let title = if metric.is_empty() {
                        name
                    } else {
                        format!("{name} · {metric}")
                    };
                    let (s, m, b, t, c) = (
                        shell.clone(),
                        m.clone(),
                        board.clone(),
                        title.clone(),
                        copy.clone(),
                    );
                    boards.append(&button(&title, move || {
                        chart(s.clone(), m.clone(), b.clone(), &t, c.clone())
                    }));
                }
                site.set_child(Some(&boards));
                page.body.append(&site);
            }
            if page.body.first_child().is_none() {
                page.body.append(&label(&shell.tr("暂无可用排行榜")));
            }
        },
    );
}

struct Chart {
    shell: Rc<Shell>,
    page: Page,
    manifest: Rc<Value>,
    board: Value,
    choices: RefCell<Value>,
    output: gtk::Box,
    copy: Arc<CopyCatalog>,
    pages: RefCell<Vec<(Value, usize)>>,
}

fn chart(shell: Rc<Shell>, manifest: Rc<Value>, board: Value, title: &str, copy: Arc<CopyCatalog>) {
    let page = shell.page(title, false);
    let state = Rc::new(Chart {
        shell: shell.clone(),
        page: page.clone(),
        manifest,
        board,
        copy,
        choices: RefCell::new(json!({})),
        output: column(6),
        pages: RefCell::new(vec![(Value::Null, 0)]),
    });
    if rows(&state.board["options"])
        .iter()
        .any(|o| o["dynamic"] == true)
    {
        loading(&page.body, &shell.app);
        browse::read(
            shell,
            page.clone(),
            string(&state.manifest, "key"),
            BrowseMethod::RankingOptions,
            json!([state.board["key"]]),
            move |result| {
                clear(&page.body);
                match result {
                    Ok(v) => state.render(&v),
                    Err(e) => page.body.append(&label(&state.shell.tr(e))),
                }
            },
        );
    } else {
        state.render(&state.board["options"]);
    }
}

impl Chart {
    fn render(self: &Rc<Self>, options: &Value) {
        for opt in rows(options) {
            let values = rows(&opt["values"]).to_vec();
            if values.is_empty() {
                continue;
            }
            let key = string(opt, "key");
            if opt["type"] == "multi" {
                let name = self.copy.text(string(opt, "label"), Default::default());
                let expand = gtk::Expander::new(Some(&name));
                let checkboxes = column(4);
                let defaults = rows(&opt["default"]);
                self.choices.borrow_mut()[&key] = json!(defaults);
                for choice in &values {
                    let check = gtk::CheckButton::with_label(
                        &self.copy.text(string(choice, "label"), Default::default()),
                    );
                    let value = choice["value"].clone();
                    check.set_active(defaults.contains(&value));
                    let (state, key) = (self.clone(), key.clone());
                    check.connect_toggled(move |check| {
                        let mut values = rows(&state.choices.borrow()[&key]).to_vec();
                        values.retain(|v| v != &value);
                        if check.is_active() {
                            values.push(value.clone());
                        }
                        state.choices.borrow_mut()[&key] = Value::Array(values);
                        state.pages.borrow_mut().truncate(1);
                        state.load(0);
                    });
                    checkboxes.append(&check);
                }
                expand.set_child(Some(&checkboxes));
                self.page.body.append(&expand);
                continue;
            }
            let labels = values
                .iter()
                .map(|v| self.copy.text(string(v, "label"), Default::default()))
                .collect::<Vec<_>>();
            let menu =
                gtk::DropDown::from_strings(&labels.iter().map(String::as_str).collect::<Vec<_>>());
            let default = values
                .iter()
                .position(|v| v["value"] == opt["default"])
                .unwrap_or(0);
            self.choices.borrow_mut()[&key] = values[default]["value"].clone();
            menu.set_selected(default as u32);
            let state = self.clone();
            menu.connect_selected_notify(move |choice| {
                if let Some(v) = values.get(choice.selected() as usize) {
                    state.choices.borrow_mut()[&key] = v["value"].clone();
                    state.pages.borrow_mut().truncate(1);
                    state.load(0);
                }
            });
            let line = row(8);
            line.append(&label(
                &self.copy.text(string(opt, "label"), Default::default()),
            ));
            line.append(&menu);
            self.page.body.append(&line);
        }
        self.page.body.append(&self.output);
        self.load(0);
    }

    fn load(self: &Rc<Self>, index: usize) {
        self.page.scope.cancel();
        loading(&self.output, &self.shell.app);
        self.page.scroll.vadjustment().set_value(0.);
        let (cursor, offset) = self.pages.borrow()[index].clone();
        let args = json!([self.board["key"],{"page":index+1,"offset":offset,"cursor":cursor,"options":*self.choices.borrow()}]);
        let state = self.clone();
        browse::read(
            self.shell.clone(),
            self.page.clone(),
            string(&self.manifest, "key"),
            BrowseMethod::Ranking,
            args,
            move |result| {
                let data = match result {
                    Ok(v) => v,
                    Err(e) => {
                        let retry = state.clone();
                        failure(&state.output, &state.shell.app, e, move || {
                            retry.load(index)
                        });
                        return;
                    }
                };
                clear(&state.output);
                let controls = row(6);
                let prev = state.clone();
                let previous = button(&state.shell.tr("上一页"), move || {
                    prev.load(index.saturating_sub(1))
                });
                previous.set_sensitive(index > 0);
                controls.append(&previous);
                controls.append(&label(&(index + 1).to_string()));
                let items = rows(&data["items"]);
                let end = offset + items.len();
                let cursor = data["cursor"].clone();
                let more = data["hasNext"] == true
                    && (cursor.is_null()
                        || !state.pages.borrow()[..=index]
                            .iter()
                            .any(|(old, _)| *old == cursor));
                let next = state.clone();
                let advance = button(&state.shell.tr("下一页"), move || {
                    next.pages.borrow_mut().truncate(index + 1);
                    next.pages.borrow_mut().push((cursor.clone(), end));
                    next.load(index + 1);
                });
                advance.set_sensitive(more);
                controls.append(&advance);
                state.output.append(&controls);
                if items.is_empty() {
                    state.output.append(&label(&state.shell.tr("暂无内容")));
                }
                for item in items {
                    state.item(item);
                }
            },
        );
    }

    fn item(&self, item: &Value) {
        let tags = rows(&item["tags"])
            .iter()
            .filter_map(Value::as_str)
            .map(str::to_owned)
            .collect();
        let authors = rows(&item["authors"])
            .iter()
            .filter_map(Value::as_str)
            .map(str::to_owned)
            .collect();
        let title = string(item, "title");
        if self
            .shell
            .app
            .filter()
            .work_match(
                string(&self.manifest, "key"),
                string(item, "id"),
                title.clone(),
                tags,
                authors,
            )
            .is_some()
        {
            return;
        }
        let line = row(8);
        if let Some(rank) = item["rank"].as_u64() {
            line.append(&label(&rank.to_string()));
        }
        let can_open = self.board["kind"].as_str().unwrap_or("work") == "work"
            && (self.manifest["capabilities"]["detail"] == true
                || self.manifest["capabilities"]["metadataDetail"] == true);
        let name = label(&title);
        name.set_hexpand(true);
        if can_open {
            let (s, m, mut work) = (self.shell.clone(), self.manifest.clone(), item.clone());
            if let Some(id) = item["workId"].as_str() {
                work["id"] = json!(id);
            }
            work["board"] = self.board["key"].clone();
            let open = button("", move || {
                browse::detail(s.clone(), m.clone(), work.clone())
            });
            open.set_child(Some(&name));
            open.add_css_class("flat");
            open.set_hexpand(true);
            line.append(&open);
        } else {
            name.set_selectable(true);
            line.append(&name);
        }
        if self.board["kind"] != "seller" {
            let word = item["keyword"]
                .as_str()
                .filter(|word| !word.trim().is_empty())
                .unwrap_or(&title)
                .to_owned();
            let (shell, category) = (self.shell.clone(), string(&self.board, "category"));
            line.append(&button(&shell.tr("搜索资源"), move || {
                resources(shell.clone(), word.clone(), category.clone());
            }));
        }
        if let Some(url) = item["url"]
            .as_str()
            .filter(|s| url::Url::parse(s).is_ok_and(|url| park_net::public_https(&url)))
        {
            let domains = rows(&self.manifest["domains"])
                .iter()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect::<Vec<_>>();
            if !url::Url::parse(url)
                .is_ok_and(|address| park_net::authorize(&address, &domains).is_ok())
            {
                let (parent, address) = (self.shell.window.clone(), url.to_owned());
                line.append(&button(&self.shell.tr("打开原站"), move || {
                    gtk::UriLauncher::new(&address).launch(
                        Some(&parent),
                        gio::Cancellable::NONE,
                        |_| {},
                    );
                }));
                self.output.append(&line);
                return;
            }
            let (s, page, key, url) = (
                self.shell.clone(),
                self.page.clone(),
                string(&self.manifest, "key"),
                url.to_owned(),
            );
            line.append(&button(&s.tr("打开原站"), move || {
                let (service, key, address, s, page) = (
                    s.app.service.clone(),
                    key.clone(),
                    url.clone(),
                    s.clone(),
                    page.clone(),
                );
                let (site, uri) = (key.clone(), address.clone());
                page.scope.clone().run(
                    move |r| {
                        service
                            .site_document(site, uri, false, r)
                            .map_err(source_error)
                    },
                    move |result| match result {
                        Ok(session) => crate::browser::open_site(
                            &s.window,
                            &s.app.browser,
                            &key,
                            session,
                            &address,
                            false,
                            &s.tr("完成"),
                            |_| {},
                        ),
                        Err(e) => page.body.append(&label(&s.tr(e))),
                    },
                );
            }));
        }
        self.output.append(&line);
    }
}

pub(super) fn resources(shell: Rc<Shell>, word: String, category: String) {
    let page = shell.page(&word, false);
    let service = shell.app.service.clone();
    loading(&page.body, &shell.app);
    page.scope.clone().run(
        move |r| parse(&service.discovery_sources(r).map_err(source_error)?),
        move |result| {
            clear(&page.body);
            let sites = match result {
                Ok(v) => v,
                Err(e) => return page.body.append(&label(&shell.tr(e))),
            };
            let excluded = shell.app.exclusions.borrow();
            let selected = rows(&sites)
                .iter()
                .filter(|site| {
                    collections::searchable(site)
                        && !excluded.contains(&site["key"])
                        && (category.is_empty() || site["category"] == category)
                })
                .cloned()
                .collect::<std::collections::VecDeque<_>>();
            if selected.is_empty() {
                return page.body.append(&label(&shell.tr("暂无内容")));
            }
            let queue = Rc::new(RefCell::new(selected));
            for _ in 0..3 {
                collections::search_next(
                    shell.clone(),
                    page.clone(),
                    page.body.clone(),
                    word.clone(),
                    queue.clone(),
                );
            }
        },
    );
}
