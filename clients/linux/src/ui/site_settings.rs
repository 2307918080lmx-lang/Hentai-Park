use super::*;
use std::collections::HashMap;

pub(super) fn open(shell: Rc<Shell>, manifest: Rc<Value>) {
    let title = format!("{} · {}", string(&manifest, "name"), shell.tr("站点设置"));
    let page = shell.page(&title, false);
    loading(&page.body, &shell.app);
    let service = shell.app.service.clone();
    let site = string(&manifest, "key");
    page.scope.clone().run(
        move |r| parse(&service.source_options(site, r).map_err(source_error)?),
        move |result| {
            clear(&page.body);
            let data = match result {
                Ok(x) => x,
                Err(e) => {
                    page.body.append(&label(&shell.tr(e)));
                    return;
                }
            };
            let copy =
                park_ffi::CopyCatalog::new(shell.app.locale(), Some(manifest["i18n"].to_string()))
                    .ok();
            for spec in rows(&manifest["settings"]) {
                if spec["key"] == "managedAccount" {
                    if manifest["account"]["managedAccount"] == true {
                        managed(
                            &shell,
                            &page,
                            &manifest,
                            data["values"]["managedAccount"] == true,
                        );
                    }
                    continue;
                }
                let key = string(spec, "key");
                let value = data["values"].get(&key).unwrap_or(&spec["default"]);
                let name = copy.as_ref().map_or_else(
                    || shell.tr(&string(spec, "label")),
                    |c| c.text(string(spec, "label"), Default::default()),
                );
                let pickup: Box<dyn Fn() -> Value> = match spec["type"].as_str() {
                    Some("switch") => {
                        let toggle = gtk::CheckButton::with_label(&name);
                        toggle.set_active(value == true);
                        page.body.append(&toggle);
                        Box::new(move || json!(toggle.is_active()))
                    }
                    Some("select") => {
                        let menu = gtk::ComboBoxText::new();
                        let options = rows(&spec["values"]).to_vec();
                        for opt in &options {
                            menu.append_text(&copy.as_ref().map_or_else(
                                || shell.tr(&string(opt, "label")),
                                |c| c.text(string(opt, "label"), Default::default()),
                            ));
                        }
                        menu.set_active(
                            options
                                .iter()
                                .position(|v| v["value"] == *value)
                                .map(|i| i as u32),
                        );
                        page.body.append(&label(&name));
                        page.body.append(&menu);
                        Box::new(move || {
                            menu.active()
                                .map(|i| options[i as usize]["value"].clone())
                                .unwrap_or_default()
                        })
                    }
                    Some("password" | "text") => {
                        let entry = gtk::Entry::new();
                        let private = spec["type"] == "password" || spec["secret"] == true;
                        entry.set_visibility(!private);
                        if !private {
                            entry.set_text(value.as_str().unwrap_or(""));
                        }
                        page.body.append(&label(&name));
                        page.body.append(&entry);
                        Box::new(move || json!(entry.text().as_str()))
                    }
                    _ => continue,
                };
                let (site, s, p) = (string(&manifest, "key"), shell.clone(), page.clone());
                let save = gtk::Button::with_label(&shell.tr("保存"));
                save.set_halign(gtk::Align::End);
                save.connect_clicked(move |b| {
                    let (site, key, value, service) = (
                        site.clone(),
                        key.clone(),
                        pickup().to_string(),
                        s.app.service.clone(),
                    );
                    let (b, s, p2) = (b.clone(), s.clone(), p.clone());
                    b.set_sensitive(false);
                    p.scope.run(
                        move |r| {
                            service
                                .set_source_option(site, key, value, r)
                                .map_err(source_error)
                        },
                        move |result| {
                            b.set_sensitive(true);
                            if let Err(e) = result {
                                p2.body.prepend(&label(&s.tr(e)));
                            }
                        },
                    );
                });
                page.body.append(&save);
            }
            let (s, p, m) = (shell.clone(), page.clone(), manifest.clone());
            page.body.append(&button(
                &shell.tr("清除某个站点的 Cookie"),
                move || {
                    let (s, p, site) = (s.clone(), p.clone(), string(&m, "key"));
                    let confirm = gtk::AlertDialog::builder()
                        .modal(true)
                        .message(format!(
                            "{} · {}",
                            string(&m, "name"),
                            s.tr("清除某个站点的 Cookie")
                        ))
                        .buttons([s.tr("取消"), s.tr("确定")])
                        .cancel_button(0)
                        .default_button(0)
                        .build();
                    let parent = s.window.clone();
                    confirm.choose(Some(&parent), gio::Cancellable::NONE, move |response| {
                        if response != Ok(1) {
                            return;
                        }
                        let (service, host, key) =
                            (s.app.service.clone(), s.app.browser.clone(), site.clone());
                        p.scope.clone().run(
                            move |r| {
                                service
                                    .clear_site_cookies(key, Box::new(host), r)
                                    .map_err(source_error)
                            },
                            move |result| {
                                let scope = p.scope.clone();
                                let token = scope.token();
                                glib::spawn_future_local(async move {
                                    let ok = result.is_ok()
                                        && s.app.browser.clear_site(&site).await.is_ok();
                                    if scope.current(&token) {
                                        p.body.prepend(&label(&s.tr(if ok {
                                            "完成"
                                        } else {
                                            "加载失败"
                                        })));
                                    }
                                });
                            },
                        );
                    });
                },
            ));
        },
    );
}

pub(super) fn account(shell: Rc<Shell>, manifest: Rc<Value>) {
    let page = shell.page(&shell.tr("站点账号"), false);
    render_account(shell, page, manifest);
}

fn render_account(shell: Rc<Shell>, page: Page, m: Rc<Value>) {
    loading(&page.body, &shell.app);
    let key = string(&m, "key");
    let service = shell.app.service.clone();
    let status = m["capabilities"]["status"] == true;
    page.scope.clone().run(
        move |r| {
            if status {
                service.site_account(key, r).map(Some).map_err(source_error)
            } else {
                Ok(None)
            }
        },
        move |result| {
            clear(&page.body);
            if let Ok(Some(account)) = &result {
                let key = if account.logged_in {
                    "已登录"
                } else {
                    "需要登录"
                };
                page.body
                    .append(&label(&format!("{} {}", shell.tr(key), account.name)));
            } else if let Err(e) = result {
                page.body.append(&label(&shell.tr(e)));
            }
            let copy =
                park_ffi::CopyCatalog::new(shell.app.locale(), Some(m["i18n"].to_string())).ok();
            let text = |v: &Value, k: &str| {
                copy.as_ref().map_or_else(
                    || shell.tr(&string(v, k)),
                    |c| c.text(string(v, k), Default::default()),
                )
            };
            for key in ["title", "hint"] {
                if let Some(raw) = m["account"][key].as_str().filter(|x| !x.is_empty()) {
                    let caption = copy.as_ref().map_or_else(
                        || shell.tr(raw),
                        |c| c.text(raw.to_owned(), Default::default()),
                    );
                    page.body.append(&label(&caption));
                }
            }
            if m["capabilities"]["favorites"] == true {
                let (s, m) = (shell.clone(), m.clone());
                page.body.append(&button(&shell.tr("原站收藏"), move || {
                    favorites(s.clone(), m.clone())
                }));
            }
            // The manifest exports fields and status. Login/logout are account methods.
            if !rows(&m["account"]["fields"]).is_empty() {
                let mut fields = HashMap::new();
                for field in rows(&m["account"]["fields"]) {
                    let editor = gtk::Entry::new();
                    editor.set_visibility(field["secret"] != true && field["type"] != "password");
                    page.body.append(&label(&text(field, "label")));
                    page.body.append(&editor);
                    fields.insert(string(field, "key"), editor);
                }
                if !fields.is_empty() {
                    let (s, p, m) = (shell.clone(), page.clone(), m.clone());
                    let submit = gtk::Button::with_label(&shell.tr("登录"));
                    submit.connect_clicked(move |b| {
                        let values = fields
                            .iter()
                            .map(|(k, v)| (k.clone(), v.text().to_string()))
                            .collect();
                        for editor in fields.values() {
                            if !gtk::prelude::EntryExt::is_visible(editor) {
                                editor.set_text("");
                            }
                        }
                        let (site, service, b) =
                            (string(&m, "key"), s.app.service.clone(), b.clone());
                        let (s, p2, m) = (s.clone(), p.clone(), m.clone());
                        b.set_sensitive(false);
                        p.scope.run(
                            move |r| service.sign_in(site, values, r).map_err(source_error),
                            move |reply| {
                                b.set_sensitive(true);
                                match reply {
                                    Ok(_) => render_account(s, p2, m),
                                    Err(e) => p2.body.prepend(&label(&s.tr(e))),
                                }
                            },
                        );
                    });
                    page.body.append(&submit);
                }
            }
            if let Some(url) = m["account"]["loginUrl"]
                .as_str()
                .filter(|s| !s.trim().is_empty())
            {
                let (s, p, m, url) = (shell.clone(), page.clone(), m.clone(), url.to_string());
                page.body.append(&button(&shell.tr("网页登录"), move || {
                    let (service, site, address) =
                        (s.app.service.clone(), string(&m, "key"), url.clone());
                    let (s, p2, m, url) = (s.clone(), p.clone(), m.clone(), url.clone());
                    p.scope.run(
                        move |r| {
                            service
                                .site_document(site, address, true, r)
                                .map_err(source_error)
                        },
                        move |r| {
                            if let Ok(session) = r {
                                let (s2, p2, m2) = (s.clone(), p2.clone(), m.clone());
                                crate::browser::open_site(
                                    &s.window,
                                    &s.app.browser,
                                    &string(&m, "key"),
                                    session,
                                    &url,
                                    true,
                                    &s.tr("完成"),
                                    move |ok| {
                                        if ok {
                                            render_account(s2.clone(), p2.clone(), m2.clone());
                                        }
                                    },
                                );
                            } else {
                                p2.body.prepend(&label(&s.tr("加载失败")));
                            }
                        },
                    );
                }));
            }
            if matches!(&result,Ok(Some(a)) if a.logged_in || a.configured) {
                let (s, p, m) = (shell.clone(), page.clone(), m.clone());
                page.body.append(&button(&shell.tr("退出登录"), move || {
                    let (s, p, m) = (s.clone(), p.clone(), m.clone());
                    let confirm = gtk::AlertDialog::builder()
                        .modal(true)
                        .message(format!("{} · {}", string(&m, "name"), s.tr("退出登录")))
                        .buttons([s.tr("取消"), s.tr("退出登录")])
                        .cancel_button(0)
                        .default_button(0)
                        .build();
                    let parent = s.window.clone();
                    confirm.choose(Some(&parent), gio::Cancellable::NONE, move |reply| {
                        if reply != Ok(1) {
                            return;
                        }
                        let (service, key) = (s.app.service.clone(), string(&m, "key"));
                        let (host, site) = (s.app.browser.clone(), key.clone());
                        p.scope.clone().run(
                            move |r| {
                                service
                                    .sign_out(key.clone(), r.clone())
                                    .map_err(source_error)?;
                                service
                                    .clear_site_cookies(key, Box::new(host), r)
                                    .map_err(source_error)
                            },
                            move |r| {
                                let token = p.scope.token();
                                glib::spawn_future_local(async move {
                                    let ok =
                                        r.is_ok() && s.app.browser.clear_site(&site).await.is_ok();
                                    if !p.scope.current(&token) {
                                        return;
                                    }
                                    if ok {
                                        clear(&p.body);
                                        p.body.append(&label(&s.tr("已退出登录")));
                                        let name = s.tr("站点账号");
                                        p.body.append(&button(&name, move || {
                                            account(s.clone(), m.clone())
                                        }));
                                    } else {
                                        p.body.prepend(&label(&s.tr("加载失败")));
                                    }
                                });
                            },
                        );
                    });
                }));
            }
        },
    );
}

fn managed(shell: &Rc<Shell>, page: &Page, m: &Rc<Value>, enabled: bool) {
    let (s, p, m) = (shell.clone(), page.clone(), m.clone());
    let toggle = gtk::CheckButton::with_label(&shell.tr("专用自动维护账号"));
    toggle.set_active(enabled);
    toggle.connect_toggled(move |check| {
        if check.is_active() == enabled {
            return;
        }
        let (s, p, m, check) = (s.clone(), p.clone(), m.clone(), check.clone());
        let confirm = gtk::AlertDialog::builder()
            .modal(true)
            .message(s.tr(if enabled {
                "专用自动维护账号"
            } else {
                "启用专用自动维护账号？"
            }))
            .detail(string(&m, "name"))
            .buttons([s.tr("取消"), s.tr(if enabled { "停用" } else { "启用" })])
            .cancel_button(0)
            .default_button(0)
            .build();
        let parent = s.window.clone();
        confirm.choose(Some(&parent), gio::Cancellable::NONE, move |result| {
            if result != Ok(1) {
                check.set_active(enabled);
                return;
            }
            let key = string(&m, "key");
            let service = s.app.service.clone();
            p.body.set_sensitive(false);
            p.scope.clone().run(
                move |r| {
                    service
                        .set_managed_account(key, !enabled, r)
                        .map_err(source_error)
                },
                move |res| {
                    p.body.set_sensitive(true);
                    if let Err(e) = res {
                        check.set_active(enabled);
                        p.body.prepend(&label(&s.tr(e)));
                    } else {
                        s.pop();
                        open(s, m);
                    }
                },
            );
        });
    });
    page.body.append(&toggle);
}

fn favorites(shell: Rc<Shell>, m: Rc<Value>) {
    let page = shell.page(&shell.tr("原站收藏"), false);
    if m["capabilities"]["favoriteFolders"] == true {
        let (s, p, m) = (shell.clone(), page.clone(), m.clone());
        let box_ = column(6);
        page.body.append(&box_);
        browse::read(
            s.clone(),
            page.clone(),
            string(&m, "key"),
            park_ffi::BrowseMethod::FavoriteFolders,
            json!([]),
            move |result| {
                let folders = match result {
                    Ok(v) => v,
                    Err(e) => return box_.append(&label(&s.tr(e))),
                };
                for folder in rows(&folders) {
                    let (s, m, id) = (s.clone(), m.clone(), string(folder, "id"));
                    if id.is_empty() {
                        continue;
                    }
                    let name = string(folder, "name");
                    let title = name.clone();
                    box_.append(&button(&name, move || {
                        let page = s.page(&title, false);
                        favorites_page(
                            s.clone(),
                            page,
                            m.clone(),
                            Some(id.clone()),
                            1,
                            Value::Null,
                        );
                    }));
                }
                let _ = p;
            },
        );
    }
    favorites_page(shell, page, m, None, 1, Value::Null);
}

fn favorites_page(
    shell: Rc<Shell>,
    page: Page,
    m: Rc<Value>,
    folder: Option<String>,
    number: usize,
    cursor: Value,
) {
    let out = column(6);
    page.body.append(&out);
    loading(&out, &shell.app);
    let mut args = json!({"page":number,"cursor":cursor});
    if let Some(f) = &folder {
        args["folder"] = json!(f);
    }
    let source = string(&m, "key");
    browse::read(
        shell.clone(),
        page.clone(),
        source.clone(),
        park_ffi::BrowseMethod::Favorites,
        json!([args]),
        move |result| {
            clear(&out);
            let data = match result {
                Ok(v) => v,
                Err(e) => return out.append(&label(&shell.tr(e))),
            };
            let items = rows(&data["items"]);
            if items.is_empty() {
                out.append(&label(&shell.tr("暂无内容")));
            }
            for item in items {
                let title = string(item, "title");
                let texts = |k: &str| {
                    rows(&item[k])
                        .iter()
                        .filter_map(Value::as_str)
                        .map(str::to_owned)
                        .collect()
                };
                if shell
                    .app
                    .filter
                    .work_match(
                        source.clone(),
                        string(item, "id"),
                        title.clone(),
                        texts("tags"),
                        texts("authors"),
                    )
                    .is_some()
                {
                    continue;
                }
                let (s, m, item) = (shell.clone(), m.clone(), item.clone());
                out.append(&button(&title, move || {
                    browse::detail(s.clone(), m.clone(), item.clone())
                }));
            }
            let next = data["cursor"].clone();
            if data["hasNext"] == true && (next.is_null() || next != cursor) {
                let more = gtk::Button::with_label(&shell.tr("下一页"));
                more.connect_clicked(move |b| {
                    b.set_visible(false);
                    favorites_page(
                        shell.clone(),
                        page.clone(),
                        m.clone(),
                        folder.clone(),
                        number + 1,
                        next.clone(),
                    );
                });
                out.append(&more);
            }
        },
    );
}
