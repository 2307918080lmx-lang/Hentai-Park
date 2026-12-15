use super::*;
use park_ffi::PluginOffer;
mod home;
mod maintenance;
mod rankings;
mod reverse;

pub(super) fn discover(shell: Rc<Shell>) {
    let p = shell.page(&shell.tr("发现"), true);
    loading(&p.body, &shell.app);
    let service = shell.app.service.clone();
    p.scope.clone().run(
        move |r| parse(&service.discovery_sources(r).map_err(source_error)?),
        move |result| {
            let data = match result {
                Ok(data) => data,
                Err(e) => {
                    failure(&p.body, &shell.app.clone(), e, move || {
                        discover(shell.clone())
                    });
                    return;
                }
            };
            clear(&p.body);
            let shortcuts = row(8);
            let available = |cap: &str| {
                rows(&data)
                    .iter()
                    .filter(|v| v["enabled"] != false && v[cap] == true)
                    .cloned()
                    .collect::<Vec<_>>()
            };
            let charts = available("rankings");
            if !charts.is_empty() {
                let s = shell.clone();
                shortcuts.append(&button(&shell.tr("排行榜"), move || {
                    rankings::open(s.clone(), &charts)
                }));
            }
            let services = available("reverse");
            if !services.is_empty() {
                let s = shell.clone();
                shortcuts.append(&button(&shell.tr("图片反搜"), move || {
                    reverse::open(s.clone(), &services)
                }));
            }
            p.body.append(&shortcuts);
            home::render(&shell, &p, rows(&data));
            let search = gtk::SearchEntry::new();
            search.set_placeholder_text(Some(&shell.tr("搜索站点")));
            p.body.append(&search);
            let list = gtk::ListBox::builder()
                .selection_mode(gtk::SelectionMode::None)
                .build();
            p.body.append(&list);
            let mut entries = Vec::new();
            for site in rows(&data)
                .iter()
                .filter(|s| s["enabled"] != false && (s["feed"] == true || s["search"] == true))
            {
                let key = string(site, "key");
                let name = string(site, "name");
                let caption = if name.is_empty() { key.clone() } else { name };
                let s = shell.clone();
                let k = key.clone();
                let title = caption.clone();
                let open = button(&caption, move || {
                    browse::site(s.clone(), k.clone(), title.clone())
                });
                open.set_halign(gtk::Align::Fill);
                open.add_css_class("flat");
                let list_row = gtk::ListBoxRow::new();
                list_row.set_child(Some(&open));
                list.append(&list_row);
                entries.push((
                    list_row,
                    format!("{} {} {}", caption, key, string(site, "category")).to_lowercase(),
                ));
            }
            if entries.is_empty() {
                p.body.append(&label(&shell.tr("还没有启用的站点")));
            }
            search.connect_search_changed(move |input| {
                let q = input.text().trim().to_lowercase();
                for (row, name) in &entries {
                    row.set_visible(name.contains(&q));
                }
            });
        },
    );
}

pub(super) fn manage(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("站点管理"), true);
    loading(&page.body, &shell.app);
    let service = shell.app.service.clone();
    page.scope.clone().run(
        move |r| parse(&service.plugin_registry(r).map_err(source_error)?),
        move |result| {
            clear(&page.body);
            let registry = match result {
                Ok(x) => x,
                Err(e) => {
                    failure(&page.body, &shell.app.clone(), e, move || {
                        manage(shell.clone())
                    });
                    return;
                }
            };
            let actions = row(8);
            let (s, p) = (shell.clone(), page.clone());
            actions.append(&button(&shell.tr("检查更新"), move || {
                updates(s.clone(), p.clone())
            }));
            let (s, p) = (shell.clone(), page.clone());
            actions.append(&button(&shell.tr("导入"), move || {
                import(s.clone(), p.clone())
            }));
            let s = shell.clone();
            actions.append(&button(&shell.tr("添加站点"), move || {
                maintenance::add(s.clone())
            }));
            let (s, items) = (shell.clone(), registry["sources"].clone());
            actions.append(&button(&shell.tr("批量操作"), move || {
                maintenance::batch(s.clone(), &items)
            }));
            page.body.append(&actions);
            let mut plugins = rows(&registry["sources"]).to_vec();
            plugins.sort_by_key(|r| r["order"].as_i64().unwrap_or(i64::MAX));
            for (index, plugin) in plugins.iter().enumerate() {
                let key = string(plugin, "key");
                let title = string(plugin, "name");
                let line = row(8);
                let (s, entry) = (shell.clone(), plugin.clone());
                let caption = button(
                    &format!(
                        "{}   {}",
                        if title.is_empty() { &key } else { &title },
                        string(plugin, "version")
                    ),
                    move || maintenance::installed(s.clone(), entry.clone()),
                );
                caption.add_css_class("flat");
                if let Some(text) = caption
                    .child()
                    .and_then(|c| c.downcast::<gtk::Label>().ok())
                {
                    text.set_ellipsize(gtk::pango::EllipsizeMode::End);
                    text.set_xalign(0.0);
                }
                caption.set_hexpand(true);
                line.append(&caption);
                for (up, adjacent) in [
                    (true, index.checked_sub(1)),
                    (false, Some(index + 1).filter(|i| *i < plugins.len())),
                ] {
                    let Some(anchor) = adjacent else {
                        continue;
                    };
                    let anchor = string(&plugins[anchor], "key");
                    let (s, p, k) = (shell.clone(), page.clone(), key.clone());
                    let action =
                        button(&shell.tr(if up { "上移" } else { "下移" }), move || {
                            let service = s.app.service.clone();
                            let (k, anchor) = (k.clone(), anchor.clone());
                            act(s.clone(), p.clone(), move |r| {
                                service.move_plugin(k, anchor, !up, r)
                            });
                        });
                    line.append(&action);
                }
                let enabled = plugin["enabled"] != false;
                let toggle = gtk::CheckButton::with_label(&shell.tr("已启用"));
                toggle.set_active(enabled);
                let (s, p) = (shell.clone(), page.clone());
                toggle.connect_toggled(move |t| {
                    let (service, key, v) = (s.app.service.clone(), key.clone(), t.is_active());
                    act(s.clone(), p.clone(), move |r| {
                        service.set_plugin_enabled(key, v, r)
                    });
                });
                line.append(&toggle);
                page.body.append(&line);
            }
        },
    );
}

fn act(
    shell: Rc<Shell>,
    page: Page,
    perform: impl FnOnce(Arc<Request>) -> Result<(), SourceFailure> + Send + 'static,
) {
    page.body.set_sensitive(false);
    page.scope.clone().run(
        move |r| perform(r).map_err(source_error),
        move |result| {
            page.body.set_sensitive(true);
            match result {
                Ok(()) => manage(shell),
                Err(e) => {
                    page.body.prepend(&label(&shell.tr(e)));
                }
            }
        },
    );
}

fn import(shell: Rc<Shell>, page: Page) {
    let dialog = gtk::FileDialog::builder().title(shell.tr("导入")).build();
    let parent = shell.window.clone();
    let token = page.scope.token();
    dialog.open(Some(&parent), gio::Cancellable::NONE, move |file| {
        let Ok(file) = file else {
            return;
        };
        let Some(path) = file.path() else {
            return;
        };
        if !page.scope.current(&token) {
            return;
        }
        let service = shell.app.service.clone();
        page.scope.clone().run(
            move |r| {
                use std::io::Read;
                let file = std::fs::File::open(path).map_err(|_| "无法读取文件，请重试")?;
                let mut bytes = Vec::new();
                file.take(4 * 1024 * 1024 + 1)
                    .read_to_end(&mut bytes)
                    .map_err(|_| "无法读取文件，请重试")?;
                service
                    .preview_plugin_file(bytes, env!("CARGO_PKG_VERSION").into(), r)
                    .map_err(source_error)
            },
            move |r| review(shell, page, r),
        );
    });
}

fn updates(shell: Rc<Shell>, _: Page) {
    let page = shell.page(&shell.tr("检查更新"), false);
    loading(&page.body, &shell.app);
    let service = shell.app.service.clone();
    page.scope.clone().run(
        move |r| {
            service
                .check_all_plugin_updates(env!("CARGO_PKG_VERSION").into(), r)
                .map_err(source_error)
        },
        move |result| {
            clear(&page.body);
            match result {
                Err(e) => page.body.append(&label(&shell.tr(e))),
                Ok(updates) => {
                    if updates.incomplete() {
                        page.body
                            .append(&label(&shell.tr("无法检查官方插件更新，请检查网络后重试")));
                    } else if updates.items().is_empty() {
                        page.body.append(&label(&shell.tr("站点已是最新版本")));
                    }
                    for change in updates.items() {
                        let Ok(info) = parse(&change.description()) else {
                            continue;
                        };
                        let (s, p) = (shell.clone(), page.clone());
                        page.body.append(&button(
                            &format!(
                                "{}   {} → {}",
                                string(&info["existing"], "key"),
                                string(&info["existing"], "version"),
                                string(&info["entry"], "version")
                            ),
                            move || {
                                let (service, c, s, p) =
                                    (s.app.service.clone(), change.clone(), s.clone(), p.clone());
                                p.scope.clone().run(
                                    move |r| {
                                        service
                                            .preview_plugin_change(
                                                c,
                                                env!("CARGO_PKG_VERSION").into(),
                                                r,
                                            )
                                            .map_err(source_error)
                                    },
                                    move |r| review(s, p, r),
                                );
                            },
                        ));
                    }
                }
            }
        },
    );
}

fn review(shell: Rc<Shell>, page: Page, offer: UiResult<Arc<PluginOffer>>) {
    let offer = match offer {
        Ok(o) => o,
        Err(e) => {
            page.body.prepend(&label(&shell.tr(e)));
            return;
        }
    };
    let Ok(data) = parse(&offer.description()) else {
        return;
    };
    let m = if data["withdrawn"] == true {
        &data["existing"]
    } else {
        &data["manifest"]
    };
    let title = format!("{}   {}", string(m, "name"), string(m, "version"));
    let dialog = gtk::Dialog::builder()
        .title(&title)
        .transient_for(&shell.window)
        .destroy_with_parent(true)
        .modal(true)
        .build();
    dialog.add_button(&shell.tr("取消"), gtk::ResponseType::Cancel);
    dialog.add_button(&shell.tr("确定"), gtk::ResponseType::Accept);
    let area = dialog.content_area();
    margins(&area, 16);
    if data["withdrawn"] == true {
        area.append(&label(&shell.tr("卸载此站点")));
        area.append(&label(&shell.tr(
            "这个站点的设置、登录信息与 Cookie 都会被删除。书架中的收藏与下载不受影响。",
        )));
    } else {
        if let Some(old) = data["existing"]["version"].as_str() {
            area.append(&label(&format!("{} → {}", old, string(m, "version"))));
        }
        if let Some(host) = data["url"]
            .as_str()
            .and_then(|url| url::Url::parse(url).ok())
            .and_then(|u| u.host_str().map(str::to_owned))
        {
            area.append(&label(&host));
        }
        area.append(&label(
            &shell.tr("站点脚本会以你的身份访问上述站点。只安装你信任的来源。"),
        ));
        area.append(&label(
            &rows(&m["domains"])
                .iter()
                .filter_map(Value::as_str)
                .collect::<Vec<_>>()
                .join(", "),
        ));
        area.append(&label(&string(&data, "sha256")));
    }
    dialog.connect_response(move |d, response| {
        d.close();
        if response != gtk::ResponseType::Accept {
            return;
        }
        let (service, host, o) = (
            shell.app.service.clone(),
            shell.app.browser.clone(),
            offer.clone(),
        );
        act(shell.clone(), page.clone(), move |r| {
            service.confirm_plugin(o, Box::new(host), r)
        });
    });
    dialog.present();
}
