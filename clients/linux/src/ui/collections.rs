use super::*;
use park_ffi::BrowseMethod;
use std::collections::VecDeque;
mod files;

pub(super) fn open(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("更多"), true);
    let query = gtk::SearchEntry::new();
    query.set_placeholder_text(Some(&shell.tr("在所有站点搜索标题")));
    page.body.append(&query);
    let field = query.clone();
    page.set_search_focus(move || {
        field.grab_focus();
    });
    let excluded = shell.app.exclusions.clone();
    let scope = gtk::Expander::new(Some(&shell.tr("参与搜索的站点")));
    let choices = column(3);
    scope.set_child(Some(&choices));
    page.body.append(&scope);
    let service = shell.app.service.clone();
    let (s, p, excluded_for_ui) = (shell.clone(), page.clone(), excluded.clone());
    scope.connect_expanded_notify(move |e| {
        if !e.is_expanded() || choices.first_child().is_some() {
            return;
        }
        let (s, p, out, excluded, service) = (
            s.clone(),
            p.clone(),
            choices.clone(),
            excluded_for_ui.clone(),
            service.clone(),
        );
        p.scope.clone().run(
            move |r| parse(&service.discovery_sources(r).map_err(source_error)?),
            move |res| {
                let sites = match res {
                    Ok(v) => v,
                    Err(k) => {
                        out.append(&label(&s.tr(k)));
                        return;
                    }
                };
                for site in rows(&sites).iter().filter(|v| searchable(v)) {
                    let check = gtk::CheckButton::with_label(&string(site, "name"));
                    let key = site["key"].clone();
                    check.set_active(!excluded.borrow().contains(&key));
                    let excluded = excluded.clone();
                    check.connect_toggled(move |b| {
                        let mut values = excluded.borrow_mut();
                        values.retain(|v| v != &key);
                        if !b.is_active() {
                            values.push(key.clone());
                        }
                    });
                    out.append(&check);
                }
                let message = label("");
                out.append(&message);
                out.append(&button(&s.tr("保存"), move || {
                    let (store, msg, s) = (s.app.store.clone(), message.clone(), s.clone());
                    let value = json!(excluded.borrow().as_slice()).to_string();
                    p.scope.run(
                        move |_| {
                            store
                                .save_preference("aggregateExcluded".into(), value)
                                .map_err(|_| "操作失败，请重试")
                        },
                        move |r| msg.set_label(&s.tr(r.err().unwrap_or("已保存"))),
                    );
                }));
            },
        );
    });
    let actions = row(8);
    let next = shell.clone();
    actions.append(&button(&shell.tr("订阅更新"), move || {
        subscriptions(next.clone())
    }));
    let next = shell.clone();
    actions.append(&button(&shell.tr("书库更新"), move || {
        updates(next.clone())
    }));
    page.body.append(&actions);
    files::controls(shell.clone(), page.clone());
    let out = column(8);
    page.body.append(&out);
    query.connect_activate(move |entry| {
        page.scope.cancel();
        clear(&out);
        let word = entry.text().trim().to_owned();
        if word.is_empty() {
            return;
        }
        loading(&out, &shell.app);
        let (out, s, p) = (out.clone(), shell.clone(), page.clone());
        let service = s.app.service.clone();
        let excluded = excluded.borrow().clone();
        page.scope.run(
            move |r| parse(&service.discovery_sources(r).map_err(source_error)?),
            move |result| {
                clear(&out);
                match result {
                    Err(key) => out.append(&label(&s.tr(key))),
                    Ok(sites) => {
                        let sites: VecDeque<_> = rows(&sites)
                            .iter()
                            .filter(|v| searchable(v) && !excluded.contains(&v["key"]))
                            .cloned()
                            .collect();
                        if sites.is_empty() {
                            out.append(&label(&s.tr("暂无内容")));
                            return;
                        }
                        let queue = Rc::new(RefCell::new(sites));
                        for _ in 0..3 {
                            search_next(
                                s.clone(),
                                p.clone(),
                                out.clone(),
                                word.clone(),
                                queue.clone(),
                            );
                        }
                    }
                }
            },
        );
    });
}

pub(super) fn searchable(site: &Value) -> bool {
    site["search"] == true
        && site["enabled"] != false
        && site["metadata"] != true
        && site["reverseOnly"] != true
        && site["rankingOnly"] != true
}

pub(super) fn search_next(
    shell: Rc<Shell>,
    page: Page,
    out: gtk::Box,
    word: String,
    sites: Rc<RefCell<VecDeque<Value>>>,
) {
    let Some(site) = sites.borrow_mut().pop_front() else {
        return;
    };
    let key = string(&site, "key");
    let name = string(&site, "name");
    let service = shell.app.service.clone();
    let query = word.clone();
    page.scope.clone().run(
        move |request| {
            if site["accountRequired"] == true
                && !service
                    .site_account(key.clone(), request.clone())
                    .map_err(source_error)?
                    .logged_in
            {
                return Err("需要登录");
            }
            let reply = service
                .browse(
                    key.clone(),
                    BrowseMethod::Search,
                    json!([{"keyword":query,"page":1,"filters":{}}]).to_string(),
                    request.clone(),
                )
                .map_err(source_error)?;
            let data = parse(&reply.content.ok_or("站点验证暂未完成")?)?;
            let manifest = parse(
                &service
                    .source_manifest(key.clone(), request)
                    .map_err(source_error)?,
            )?;
            let items = rows(&data["items"]).to_vec();
            Ok((manifest, items))
        },
        {
            let site_name = name;
            move |result: UiResult<(Value, Vec<Value>)>| {
                match result {
                    Ok((manifest, items)) => {
                        let items = items
                            .into_iter()
                            .filter(|item| {
                                !crate::media::is_blocked(
                                    &shell.app,
                                    &string(&manifest, "key"),
                                    item,
                                )
                            })
                            .collect::<Vec<_>>();
                        let name = string(&manifest, "name");
                        let section =
                            gtk::Expander::new(Some(&format!("{name} ({})", items.len())));
                        let list = column(4);
                        let manifest = Rc::new(manifest);
                        browse::term(
                            &list,
                            shell.clone(),
                            manifest.clone(),
                            &shell.tr("搜索站点"),
                            json!({"keyword":word}),
                        );
                        browse::cards(shell.clone(), &page, &list, manifest, items, None);
                        section.set_expanded(true);
                        section.set_child(Some(&list));
                        out.append(&section);
                    }
                    Err(key) => {
                        out.append(&label(&format!("{} · {}", site_name, shell.tr(key))));
                    }
                }
                search_next(shell, page, out, word, sites);
            }
        },
    );
}

fn subscriptions(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("订阅更新"), false);
    let status = label("");
    let list = column(8);
    let target = gtk::ComboBoxText::new();
    let input = gtk::Entry::new();
    input.set_placeholder_text(Some(&shell.tr("订阅目标")));
    page.body.append(&target);
    page.body.append(&input);
    let service = shell.app.service.clone();
    let locale = shell.app.locale();
    let dims = Rc::new(RefCell::new(Vec::<(String, String)>::new()));
    let (d, selector) = (dims.clone(), target.clone());
    let (msg, s) = (status.clone(), shell.clone());
    page.scope.run(
        move |r| service.subscription_sites(locale, r).map_err(source_error),
        move |result| match result {
            Ok(sites) => {
                for site in sites {
                    for dim in site.dimensions {
                        selector.append_text(&format!("{} · {}", site.name, dim.label));
                        d.borrow_mut().push((site.key.clone(), dim.key));
                    }
                }
                selector.set_active(Some(0));
            }
            Err(key) => msg.set_text(&s.tr(key)),
        },
    );
    let bar = row(8);
    for add in [true, false] {
        let key = if add {
            "添加订阅"
        } else {
            "检查订阅更新"
        };
        let (s, p, out, msg, dims, target, input) = (
            shell.clone(),
            page.clone(),
            list.clone(),
            status.clone(),
            dims.clone(),
            target.clone(),
            input.clone(),
        );
        let action = gtk::Button::with_label(&shell.tr(key));
        action.connect_clicked(move |b| {
            let selected = target
                .active()
                .and_then(|i| dims.borrow().get(i as usize).cloned());
            let value = input.text().to_string();
            if add && (selected.is_none() || value.trim().is_empty()) {
                return;
            }
            let (service, store) = (s.app.service.clone(), s.app.store.clone());
            let (s, p, out, msg, b) = (s.clone(), p.clone(), out.clone(), msg.clone(), b.clone());
            b.set_sensitive(false);
            msg.set_text(&s.tr("加载中…"));
            p.scope.clone().run(
                move |r| {
                    if let Some((key, dimension)) = selected.filter(|_| add) {
                        service
                            .save_subscription(store, None, key, dimension, value, String::new(), r)
                            .map_err(source_error)?;
                    } else {
                        let stats = parse(
                            &service
                                .check_subscriptions(store, true, r)
                                .map_err(source_error)?,
                        )?;
                        if stats["failed"].as_u64().unwrap_or(0) > 0 {
                            return Err("操作失败，请重试");
                        }
                    }
                    Ok(())
                },
                move |result| {
                    b.set_sensitive(true);
                    let succeeded = result.is_ok();
                    msg.set_text(&s.tr(result.err().unwrap_or("完成")));
                    if succeeded && !add {
                        // This is an explicit foreground action.  Keep the
                        // notification generic so shell history never gets a
                        // work title or source name.
                        show_system_notification(
                            &s.window,
                            &s.tr("订阅更新"),
                            &s.tr("订阅更新检查完成"),
                        );
                    }
                    load_subscriptions(s, p, out);
                },
            );
        });
        bar.append(&action);
    }
    page.body.append(&bar);
    page.body.append(&status);
    page.body.append(&list);
    load_subscriptions(shell, page, list);
}

fn load_subscriptions(shell: Rc<Shell>, page: Page, out: gtk::Box) {
    let store = shell.app.store.clone();
    page.scope.clone().run(
        move |_| parse(&store.subscription_updates().map_err(source_error)?),
        move |result| {
            clear(&out);
            let data = match result {
                Ok(v) => v,
                Err(key) => {
                    out.append(&label(&shell.tr(key)));
                    return;
                }
            };
            for target in rows(&data["targets"]) {
                let line = row(6);
                line.append(&label(&format!(
                    "{} · {}",
                    string(target, "source"),
                    string(target, "label")
                )));
                let (s, p, list, id) = (
                    shell.clone(),
                    page.clone(),
                    out.clone(),
                    string(target, "id"),
                );
                for (field, caption) in [("enabled", "自动检查订阅"), ("notify", "订阅通知")]
                {
                    let toggle = gtk::CheckButton::with_label(&s.tr(caption));
                    toggle.set_active(target[field] == true);
                    let (store, p, id, msg, s) = (
                        s.app.store.clone(),
                        p.clone(),
                        id.clone(),
                        list.clone(),
                        s.clone(),
                    );
                    toggle.connect_toggled(move |b| {
                        let (store, id, b, msg, s) =
                            (store.clone(), id.clone(), b.clone(), msg.clone(), s.clone());
                        let on = b.is_active();
                        b.set_sensitive(false);
                        p.scope.run(
                            move |_| {
                                store
                                    .set_subscription_option(
                                        id,
                                        (field == "enabled").then_some(on),
                                        (field == "notify").then_some(on),
                                    )
                                    .map_err(source_error)
                            },
                            move |r| {
                                b.set_sensitive(true);
                                if let Err(e) = r {
                                    msg.prepend(&label(&s.tr(e)));
                                }
                            },
                        );
                    });
                    line.append(&toggle);
                }
                line.append(&button(&s.tr("删除"), move || {
                    let (store, id, s, p, list) = (
                        s.app.store.clone(),
                        id.clone(),
                        s.clone(),
                        p.clone(),
                        list.clone(),
                    );
                    p.scope.clone().run(
                        move |_| store.remove_subscription(id).map_err(source_error),
                        move |r| {
                            if r.is_ok() {
                                load_subscriptions(s, p, list);
                            } else {
                                list.append(&label(&s.tr("操作失败，请重试")));
                            }
                        },
                    );
                }));
                out.append(&line);
            }
            if rows(&data["events"]).is_empty() {
                out.append(&label(&shell.tr("暂无订阅更新")));
            }
            for event in rows(&data["events"]) {
                let line = row(4);
                let (sh, entry) = (shell.clone(), event.clone());
                line.append(&button(&string(event, "title"), move || {
                    browse::event(sh.clone(), entry.clone())
                }));
                if event["unread"] == true {
                    let (s, p, dest, key) = (
                        shell.clone(),
                        page.clone(),
                        out.clone(),
                        string(event, "key"),
                    );
                    line.append(&button(&s.tr("标为已读"), move || {
                        let (s, p, dest, store, key) = (
                            s.clone(),
                            p.clone(),
                            dest.clone(),
                            s.app.store.clone(),
                            key.clone(),
                        );
                        p.scope.clone().run(
                            move |_| store.read_subscription_event(key).map_err(source_error),
                            move |v| match v {
                                Ok(()) => load_subscriptions(s, p, dest),
                                Err(k) => dest.prepend(&label(&s.tr(k))),
                            },
                        );
                    }));
                }
                out.append(&line);
            }
        },
    );
}

fn updates(s: Rc<Shell>) {
    let p = s.page(&s.tr("书库更新"), false);
    let groups = gtk::ComboBoxText::new();
    let list = column(6);
    let status = label("");
    p.body.append(&groups);
    let (sh, pg, selector, msg, out) = (
        s.clone(),
        p.clone(),
        groups.clone(),
        status.clone(),
        list.clone(),
    );
    let check = gtk::Button::with_label(&s.tr("检查更新"));
    check.connect_clicked(move |b| {
        let category = selector.active_id().and_then(|id| id.parse().ok());
        let dir = sh
            .app
            .pref("downloadDirectory")
            .as_str()
            .filter(|s| !s.is_empty())
            .map(std::path::PathBuf::from)
            .unwrap_or_else(|| sh.app.data.join("downloads"));
        let (service, store, s, p, msg, out, b) = (
            sh.app.service.clone(),
            sh.app.store.clone(),
            sh.clone(),
            pg.clone(),
            msg.clone(),
            out.clone(),
            b.clone(),
        );
        b.set_sensitive(false);
        msg.set_text(&s.tr("正在检查更新…"));
        p.scope.clone().run(
            move |r| {
                parse(
                    &service
                        .check_favorites(store, category, dir.to_string_lossy().into(), true, r)
                        .map_err(source_error)?,
                )
            },
            move |res| {
                b.set_sensitive(true);
                match res {
                    Ok(v) => {
                        let mut text = if v["busy"] == true {
                            s.tr("正在检查更新…")
                        } else {
                            s.tr("{value0} 部作品有 {value1} 个新章节")
                                .replace("{value0}", &v["updated"].to_string())
                                .replace("{value1}", &v["chapters"].to_string())
                        };
                        if v["failed"].as_u64().unwrap_or_default() > 0 {
                            text.push_str(
                                &s.tr("（{value0} 部检查失败）")
                                    .replace("{value0}", &v["failed"].to_string()),
                            );
                        }
                        msg.set_text(&text);
                        update_list(s, p, out, category);
                    }
                    Err(e) => msg.set_text(&s.tr(e)),
                }
            },
        );
    });
    p.body.append(&check);
    p.body.append(&status);
    p.body.append(&list);
    let (sh, pg, out) = (s.clone(), p.clone(), list.clone());
    groups.connect_changed(move |selector| {
        update_list(
            sh.clone(),
            pg.clone(),
            out.clone(),
            selector.active_id().and_then(|id| id.parse().ok()),
        )
    });
    let st = s.app.store.clone();
    p.scope.run(
        move |_| st.library_categories(None, None).map_err(|_| "加载失败"),
        move |v| {
            groups.append(Some("all"), &s.tr("全部分类"));
            match v {
                Ok(cs) => {
                    for c in cs {
                        groups.append(Some(&c.id.to_string()), &c.name)
                    }
                }
                Err(k) => status.set_text(&s.tr(k)),
            };
            groups.set_active(Some(0));
        },
    );
}
fn update_list(s: Rc<Shell>, p: Page, out: gtk::Box, category: Option<i64>) {
    let store = s.app.store.clone();
    let token = glib::uuid_string_random().to_string();
    out.set_widget_name(&token);
    p.scope.run(
        move |_| parse(&store.favorite_updates(category).map_err(|_| "加载失败")?),
        move |v| {
            if out.widget_name().as_str() != token {
                return;
            }
            clear(&out);
            match v {
                Ok(data) => {
                    let entries = rows(&data["items"]);
                    if entries.is_empty() {
                        out.append(&label(&s.tr("暂无内容")));
                    }
                    for entry in entries {
                        let (sh, site, id) =
                            (s.clone(), string(entry, "source"), string(entry, "id"));
                        out.append(&button(
                            &format!("{} · {}", string(entry, "title"), string(entry, "label")),
                            move || browse::stored(sh.clone(), &site, &id),
                        ));
                    }
                }
                Err(k) => out.append(&label(&s.tr(k))),
            }
        },
    );
}
