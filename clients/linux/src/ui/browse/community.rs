use super::*;

pub(super) fn actions(c: &Rc<Catalog>, bar: &gtk::Box) {
    let m = &c.manifest;
    if m["capabilities"]["album"] == true && !rows(&m["feeds"]).is_empty() {
        let c = c.clone();
        bar.append(&button(&c.shell.tr("相册"), move || {
            let scope = if c.query.borrow().is_empty() {
                json!({"feed":*c.feed.borrow(),"options":*c.options.borrow(),"common":*c.common.borrow()})
            } else {
                json!({"search":{"keyword":*c.query.borrow(),"filters":*c.options.borrow(),"common":*c.common.borrow()}})
            };
            entries(
                c.shell.clone(),
                c.manifest.clone(),
                scope,
                true,
                1,
                Value::Null,
            );
        }));
    }
    if m["capabilities"]["subscription"] != true {
        return;
    }
    for (enabled, caption, community) in [
        (true, "订阅目标", false),
        (m["subscription"]["communities"] == true, "社群", true),
    ] {
        if enabled {
            let (s, m) = (c.shell.clone(), m.clone());
            bar.append(&button(&s.tr(caption), move || {
                targets(s.clone(), m.clone(), community)
            }));
        }
    }
}

fn targets(s: Rc<Shell>, m: Rc<Value>, community: bool) {
    let page = s.page(&s.tr(if community { "社群" } else { "订阅目标" }), false);
    let field = gtk::Entry::new();
    let hint = string(
        &m["subscription"],
        if community { "communityHint" } else { "hint" },
    );
    if !hint.is_empty() {
        page.body.append(&label(&s.tr(&hint)));
    }
    page.body.append(&field);
    let (sh, p, meta) = (s.clone(), page.clone(), m.clone());
    let msg = label("");
    page.body.append(&msg);
    page.body.append(&button(&s.tr("打开"), move || {
        let value = field.text().trim().to_string();
        if value.is_empty() {
            msg.set_text(&sh.tr("请先输入用户名、频道名或主页链接"));
            return;
        }
        let (sh, meta, msg) = (sh.clone(), meta.clone(), msg.clone());
        p.scope.cancel();
        read(
            sh.clone(),
            p.clone(),
            string(&meta, "key"),
            BrowseMethod::SubscriptionResolve,
            json!([value]),
            move |v| match v {
                Ok(t)
                    if t["id"].as_str().is_some_and(|id| !id.is_empty())
                        && (!community || t["kind"] == "community") =>
                {
                    entries(sh, meta, json!({"target":t["id"]}), false, 1, Value::Null);
                }
                Ok(_) => msg.set_text(&sh.tr("订阅目标无效")),
                Err(e) => msg.set_text(&sh.tr(e)),
            },
        );
    }));
    if m["subscription"]["joinedTargets"] == true {
        let caption = if community {
            "已加入频道"
        } else {
            "已加入或已关注"
        };
        let sh = s.clone();
        page.body.append(&button(&s.tr(caption), move || {
            joined(sh.clone(), m.clone(), community, Value::Null)
        }));
    }
}

fn joined(s: Rc<Shell>, m: Rc<Value>, community: bool, cursor: Value) {
    let page = s.page(
        &s.tr(if community {
            "已加入频道"
        } else {
            "已加入或已关注"
        }),
        false,
    );
    loading(&page.body, &s.app);
    let mut q = json!({"mode":"page","cursor":cursor});
    if community {
        q["kind"] = json!("community");
    }
    read(
        s.clone(),
        page.clone(),
        string(&m, "key"),
        BrowseMethod::SubscriptionTargets,
        json!([q]),
        move |result| {
            clear(&page.body);
            let data = match result {
                Ok(d) => d,
                Err(k) => {
                    page.body.append(&label(&s.tr(k)));
                    return;
                }
            };
            let items = data
                .as_array()
                .map(Vec::as_slice)
                .unwrap_or_else(|| rows(&data["targets"]));
            for t in items {
                let Some(id) = t["id"].as_str().filter(|id| !id.is_empty()) else {
                    continue;
                };
                let (sh, m, target) = (s.clone(), m.clone(), json!({"target":id}));
                page.body
                    .append(&button(t["label"].as_str().unwrap_or(id), move || {
                        entries(sh.clone(), m.clone(), target.clone(), false, 1, Value::Null)
                    }));
            }
            if items.is_empty() {
                page.body.append(&label(&s.tr("暂无内容")));
            }
            if data["hasNext"] == true && !data["cursor"].is_null() && data["cursor"] != cursor {
                let next = data["cursor"].clone();
                page.body.append(&button(&s.clone().tr("下一页"), move || {
                    joined(s.clone(), m.clone(), community, next.clone())
                }));
            }
        },
    );
}

pub(super) fn entries(
    s: Rc<Shell>,
    m: Rc<Value>,
    scope: Value,
    album: bool,
    number: usize,
    cursor: Value,
) {
    let page = s.page(&s.tr(if album { "相册" } else { "帖子" }), false);
    let list = column(8);
    let footer = column(6);
    let kind = gtk::DropDown::from_strings(&[&s.tr("全部"), &s.tr("图片"), &s.tr("视频")]);
    let dates = ["开始日期", "结束日期"].map(|key| {
        gtk::Entry::builder()
            .placeholder_text(format!("{} · YYYY-MM-DD", s.tr(key)))
            .max_length(10)
            .width_chars(12)
            .hexpand(true)
            .build()
    });
    if album {
        page.body.append(&kind);
        let controls = row(6);
        for entry in &dates {
            controls.append(entry);
        }
        page.body.append(&controls);
    } else if m["capabilities"]["album"] == true {
        let (sh, m, scope) = (s.clone(), m.clone(), scope.clone());
        page.body.append(&button(&s.tr("相册"), move || {
            entries(sh.clone(), m.clone(), scope.clone(), true, 1, Value::Null)
        }));
    }
    page.body.append(&list);
    page.body.append(&footer);
    let model = Rc::new(Entries {
        s,
        m,
        page,
        scope,
        album,
        list,
        footer,
        kind,
        dates,
        items: RefCell::default(),
        continuation: RefCell::default(),
        visited: RefCell::default(),
    });
    for date in &model.dates {
        let weak = Rc::downgrade(&model);
        date.connect_changed(move |_| {
            if let Some(m) = weak.upgrade() {
                m.render()
            }
        });
    }
    let weak = Rc::downgrade(&model);
    model.kind.connect_selected_notify(move |_| {
        if let Some(m) = weak.upgrade() {
            m.render()
        }
    });
    // Keep the model alive until the page is removed, including empty results.
    let state = model.clone();
    let anchor = gtk::Box::new(gtk::Orientation::Vertical, 0);
    anchor.connect_map(move |_| state.render());
    model.page.body.append(&anchor);
    model.load(number, cursor);
}

struct Entries {
    s: Rc<Shell>,
    m: Rc<Value>,
    scope: Value,
    album: bool,
    page: Page,
    list: gtk::Box,
    footer: gtk::Box,
    kind: gtk::DropDown,
    dates: [gtk::Entry; 2],
    items: RefCell<Vec<Value>>,
    continuation: RefCell<Option<Value>>,
    visited: RefCell<std::collections::HashSet<String>>,
}

fn local_date(input: &str) -> Option<String> {
    let zone = glib::TimeZone::local();
    let date = if input.len() == 10 {
        format!("{input}T00:00:00")
    } else {
        input.to_owned()
    };
    glib::DateTime::from_iso8601(&date, Some(&zone))
        .ok()?
        .to_local()
        .ok()?
        .format("%Y-%m-%d")
        .ok()
        .map(|s| s.to_string())
}
impl Entries {
    fn load(self: &Rc<Self>, number: usize, cursor: Value) {
        loading(&self.footer, &self.s.app);
        let q = json!({"page":number,"cursor":cursor});
        let (method, args) = if self.album {
            (BrowseMethod::SubscriptionMedia, json!([self.scope, q]))
        } else {
            (
                BrowseMethod::SubscriptionPosts,
                json!([self.scope["target"], q]),
            )
        };
        let state = self.clone();
        let source = string(&self.m, "key");
        read(
            self.s.clone(),
            self.page.clone(),
            source.clone(),
            method,
            args.clone(),
            move |result| {
                let data = match result {
                    Err(e) => {
                        let retry = state.clone();
                        failure(&state.footer, &state.s.app, e, move || {
                            retry.load(number, cursor.clone())
                        });
                        return;
                    }
                    Ok(data) => data,
                };
                clear(&state.footer);
                let mut items = state.items.borrow_mut();
                let mut known: std::collections::HashMap<String, usize> = items
                    .iter()
                    .enumerate()
                    .map(|(i, v)| (string(v, "id"), i))
                    .collect();
                for item in rows(&data["items"]) {
                    if blocked(&state.s, &source, item) {
                        continue;
                    }
                    let id = string(item, "id");
                    if id.is_empty() {
                        continue;
                    }
                    if let Some(i) = known.get(&id).copied() {
                        let old = &mut items[i];
                        if state.album
                            && old["presentation"] == item["presentation"]
                            && old["locked"] == item["locked"]
                            && old["previewOnly"] == item["previewOnly"]
                        {
                            let mut attachments = rows(&old["media"]).to_vec();
                            let mut seen: std::collections::HashSet<_> =
                                attachments.iter().map(|v| string(v, "id")).collect();
                            attachments.extend(
                                rows(&item["media"])
                                    .iter()
                                    .filter(|v| seen.insert(string(v, "id")))
                                    .cloned(),
                            );
                            old["media"] = Value::Array(attachments);
                        }
                        continue;
                    }
                    known.insert(id, items.len());
                    let mut entry = item.clone();
                    entry["downloadScope"] = state.scope.clone();
                    items.push(entry);
                }
                drop(items);
                *state.continuation.borrow_mut() = None;
                if data["hasNext"] == true {
                    let next = data["cursor"].clone();
                    if next.is_null() || !state.visited.borrow_mut().insert(next.to_string()) {
                        state
                            .footer
                            .append(&label(&state.s.tr("站点返回了无效结果")));
                    } else {
                        *state.continuation.borrow_mut() = Some(
                            json!({"method":if state.album{"album"}else{"posts"},"args":args,"cursor":next}),
                        );
                        let m = state.clone();
                        state.footer.append(&button(&state.s.tr("下一页"), move || {
                            m.load(number + 1, next.clone())
                        }));
                    }
                }
                state.render();
            },
        );
    }

    fn render(&self) {
        clear(&self.list);
        let [start, end] = self.dates.each_ref().map(|v| v.text().trim().to_owned());
        if [&start, &end]
            .into_iter()
            .any(|s| !s.is_empty() && local_date(s).as_ref() != Some(s))
            || !end.is_empty() && start > end
        {
            self.list.append(&label(&self.s.tr("筛选参数无效")));
            return;
        }
        let filter = match self.kind.selected() {
            1 => "image",
            2 => "video",
            _ => "",
        };
        let items = self
            .items
            .borrow()
            .iter()
            .filter(|v| {
                if !self.album {
                    return true;
                }
                if !filter.is_empty() && !rows(&v["media"]).iter().any(|m| m["type"] == filter) {
                    return false;
                }
                if start.is_empty() && end.is_empty() {
                    return true;
                }
                local_date(&string(v, "date"))
                    .is_some_and(|day| day >= start && (end.is_empty() || day <= end))
            })
            .cloned()
            .collect::<Vec<_>>();
        if items.is_empty() {
            self.list
                .append(&label(&self.s.tr("当前筛选下没有帖子或媒体")));
            return;
        }
        let unfiltered = filter.is_empty() && start.is_empty() && end.is_empty();
        short_video_button(
            &self.s,
            &self.list,
            &self.m,
            &items,
            if unfiltered {
                self.continuation.borrow().clone()
            } else {
                None
            },
        );
        for v in items {
            let (sh, m) = (self.s.clone(), self.m.clone());
            let name = v["title"]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| v["id"].as_str().unwrap_or(""))
                .to_owned();
            self.list.append(&button(&name.clone(), move || {
                if v["presentation"] == "work" {
                    detail(sh.clone(), m.clone(), v.clone());
                    return;
                }
                let post = sh.page(&name, false);
                if m["capabilities"]["comments"] == true && v["commentsAvailable"] != false {
                    let (s, id, site) = (sh.clone(), string(&v, "id"), string(&m, "key"));
                    let mut ctx = json!({});
                    if let Some(u) = v["url"].as_str() {
                        ctx["url"] = json!(u);
                    }
                    post.body.append(&button(&sh.tr("评论"), move || {
                        comments::open(
                            s.clone(),
                            site.clone(),
                            id.clone(),
                            Value::Null,
                            ctx.clone(),
                        )
                    }));
                }
                for k in ["date", "text"] {
                    if let Some(text) = v[k].as_str().filter(|t| !t.is_empty()) {
                        let l = label(text);
                        l.set_selectable(true);
                        post.body.append(&l);
                    }
                }
                crate::media::attachments(
                    &sh.window,
                    sh.app.clone(),
                    &post.body,
                    string(&m, "key"),
                    Rc::new(v.clone()),
                );
            }));
        }
    }
}
