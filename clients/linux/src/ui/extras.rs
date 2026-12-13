use super::*;

pub(super) fn detail(shell: Rc<Shell>, page: &Page, manifest: Rc<Value>, item: Rc<Value>) {
    let bar = row(8);
    let status = label("");
    status.set_selectable(true);
    let (s, p, out) = (shell.clone(), page.clone(), status.clone());
    let title = string(&item, "title");
    crate::media::attachments(
        &shell.window,
        shell.app.clone(),
        &page.body,
        string(&manifest, "key"),
        item.clone(),
    );
    if manifest["capabilities"]["interaction"] == true {
        let (s, site, id) = (shell.clone(), string(&manifest, "key"), string(&item, "id"));
        bar.append(&button(&shell.tr("原站喜好"), move || {
            let p = s.page(&s.tr("原站喜好"), false);
            preferences(s.clone(), p, site.clone(), id.clone(), None);
        }));
    }
    if manifest["capabilities"]["onlineGame"] == true && manifest["category"] == "onlineGame" {
        let (s, p, site, id) = (
            shell.clone(),
            page.clone(),
            string(&manifest, "key"),
            string(&item, "id"),
        );
        bar.append(&button(&shell.tr("开始游戏"), move || {
            let (s, p, site, id, service) = (
                s.clone(),
                p.clone(),
                site.clone(),
                id.clone(),
                s.app.service.clone(),
            );
            p.scope.clone().run(
                move |r| service.online_game(site, id, r).map_err(source_error),
                move |game| match game {
                    Ok(game) => crate::browser::open_game(
                        &s.window,
                        &s.app.browser,
                        game,
                        &s.tr("在线游戏"),
                        &s.tr("加载失败"),
                    ),
                    Err(k) => p.body.append(&label(&s.tr(k))),
                },
            );
        }));
    }
    if manifest["type"] == "voice" && manifest["capabilities"]["videos"] == true {
        let (s, source, work) = (shell.clone(), string(&manifest, "key"), item.clone());
        let caption = if item["voiceRoot"]["type"] == "directory" {
            "打开目录"
        } else {
            "播放"
        };
        bar.append(&button(&shell.tr(caption), move || {
            crate::media::open_voice(&s.window, s.app.clone(), source.clone(), work.clone());
        }));
    }
    if !title.trim().is_empty() {
        bar.append(&button(&shell.tr("翻译"), move || {
            let target = match s.app.locale().as_str() {
                "zh-Hans" => "zh-CN".to_string(),
                "zh-Hant" => "zh-TW".to_string(),
                other => other.to_string(),
            };
            let service = s.app.service.clone();
            let (text, result, shell) = (title.clone(), out.clone(), s.clone());
            out.set_text(&s.tr("加载中…"));
            p.scope.run(
                move |r| {
                    service
                        .translate_text(text, target, r)
                        .map_err(source_error)
                },
                move |v| result.set_text(&v.unwrap_or_else(|key| shell.tr(key))),
            );
        }));
    }
    if manifest["capabilities"]["tavernAsset"] == true {
        let (s, m, item) = (shell.clone(), manifest.clone(), item.clone());
        bar.append(&button(&shell.tr("保存到本地"), move || {
            let page = s.page(&string(&item, "title"), false);
            loading(&page.body, &s.app);
            let (service, store, source, id, summary) = (
                s.app.service.clone(),
                s.app.store.clone(),
                string(&m, "key"),
                string(&item, "id"),
                item.to_string(),
            );
            let s = s.clone();
            page.scope.clone().run(
                move |r| {
                    service
                        .tavern_resource(store, source, id, summary, r)
                        .map_err(source_error)
                },
                move |result| {
                    clear(&page.body);
                    match result {
                        Ok(asset) => {
                            let raw = parse(&asset.content()).unwrap_or(Value::Null);
                            for k in ["name", "description", "scenario"] {
                                if let Some(value) =
                                    raw["data"][k].as_str().or_else(|| raw[k].as_str())
                                {
                                    let field = label(value);
                                    field.set_selectable(true);
                                    page.body.append(&field);
                                }
                            }
                            let (s, res, p) = (s.clone(), asset.clone(), page.clone());
                            page.body.append(&button(&s.tr("保存到本地"), move || {
                                let (store, res, s, body) =
                                    (s.app.store.clone(), res.clone(), s.clone(), p.body.clone());
                                p.scope.run(
                                    move |_| res.save(store).map_err(|_| "操作失败，请重试"),
                                    move |result| {
                                        body.append(&label(
                                            &s.tr(result.err().unwrap_or("已保存")),
                                        ));
                                    },
                                );
                            }));
                        }
                        Err(e) => page.body.append(&label(&s.tr(e))),
                    }
                },
            );
        }));
    }
    if manifest["capabilities"]["gameResources"] == true
        && manifest["capabilities"]["resolveGameResource"] == true
    {
        let (s, key, id) = (shell.clone(), string(&manifest, "key"), string(&item, "id"));
        let game_title = string(&item, "title");
        bar.append(&button(&shell.tr("游戏资源"), move || {
            game(s.clone(), key.clone(), id.clone(), game_title.clone())
        }));
    }
    page.body.append(&bar);
    page.body.append(&status);
}

fn preferences(
    shell: Rc<Shell>,
    page: Page,
    site: String,
    id: String,
    change: Option<park_ffi::SitePreference>,
) {
    use park_ffi::SitePreference;
    let (service, key, work) = (shell.app.service.clone(), site.clone(), id.clone());
    loading(&page.body, &shell.app);
    page.scope.clone().run(
        move |r| {
            let folders = parse(
                &service
                    .source_manifest(key.clone(), r.clone())
                    .map_err(source_error)?,
            )?["capabilities"]["favoriteTarget"]
                == true;
            let values = parse(
                &service
                    .site_interactions(key, work, change, r)
                    .map_err(source_error)?,
            )?;
            Ok((values, folders))
        },
        move |result| {
            clear(&page.body);
            let (values, folders) = match result {
                Ok(v) => v,
                Err(e) => {
                    page.body.append(&label(&shell.tr(e)));
                    return;
                }
            };
            page.body.append(&label(
                &shell.tr("使用当前登录账号，保存到原站用于表达喜好"),
            ));
            for item in rows(&values) {
                let (s, p, site, id) = (shell.clone(), page.clone(), site.clone(), id.clone());
                let active = item["value"] == true;
                if item["type"] == "rating" {
                    if item["value"].is_null() {
                        page.body.append(&label(&shell.tr("原站未提供个人评分")));
                    }
                    let line = row(8);
                    let value = gtk::SpinButton::with_range(0.5, 5.0, 0.5);
                    value.set_value(item["value"].as_f64().unwrap_or(0.5));
                    line.append(&value);
                    line.append(&button(&shell.tr("评分"), move || {
                        preferences(
                            s.clone(),
                            p.clone(),
                            site.clone(),
                            id.clone(),
                            Some(SitePreference::Rating {
                                stars: value.value(),
                            }),
                        )
                    }));
                    page.body.append(&line);
                    continue;
                }
                let favorite = item["type"] == "favorite";
                if !favorite && active && item["canUnset"] == false {
                    page.body
                        .append(&label(&shell.tr("已点赞，原站不支持取消")));
                    continue;
                }
                if favorite && folders {
                    let (s, p, site, id) = (s.clone(), p.clone(), site.clone(), id.clone());
                    page.body
                        .append(&button(&shell.tr("选择原站收藏夹"), move || {
                            let (s, p, site, id) = (s.clone(), p.clone(), site.clone(), id.clone());
                            loading(&p.body, &s.app);
                            browse::read(
                                s.clone(),
                                p.clone(),
                                site.clone(),
                                park_ffi::BrowseMethod::FavoriteFolders,
                                json!([]),
                                move |result| {
                                    clear(&p.body);
                                    let list = match result {
                                        Ok(v) => v,
                                        Err(e) => return p.body.append(&label(&s.tr(e))),
                                    };
                                    if rows(&list).is_empty() {
                                        p.body.append(&label(&s.tr("请先在原站创建收藏夹")));
                                    }
                                    for f in rows(&list) {
                                        let folder = string(f, "id");
                                        if folder.is_empty() {
                                            continue;
                                        }
                                        let (s, p, site, id) =
                                            (s.clone(), p.clone(), site.clone(), id.clone());
                                        p.body.clone().append(&button(
                                            &string(f, "name"),
                                            move || {
                                                preferences(
                                                    s.clone(),
                                                    p.clone(),
                                                    site.clone(),
                                                    id.clone(),
                                                    Some(SitePreference::FavoriteIn {
                                                        folder: folder.clone(),
                                                    }),
                                                )
                                            },
                                        ));
                                    }
                                },
                            );
                        }));
                }
                let key = match (favorite, active) {
                    (true, true) => "取消原站收藏",
                    (true, false) => "原站收藏",
                    (false, true) => "取消原站喜好",
                    (false, false) => "原站点赞",
                };
                let choice = button(&shell.tr(key), move || {
                    let op = if favorite {
                        SitePreference::Favorite { enabled: !active }
                    } else {
                        SitePreference::Like { enabled: !active }
                    };
                    preferences(s.clone(), p.clone(), site.clone(), id.clone(), Some(op));
                });
                choice.set_sensitive(!active || item["canUnset"] != false);
                page.body.append(&choice);
            }
        },
    );
}

fn game(shell: Rc<Shell>, source: String, id: String, title: String) {
    let page = shell.page(&shell.tr("游戏资源"), false);
    loading(&page.body, &shell.app);
    let service = shell.app.service.clone();
    let (site, work) = (source.clone(), id.clone());
    page.scope.clone().run(
        move |r| service.game_offers(site, work, r).map_err(source_error),
        move |result| {
            clear(&page.body);
            let offers = match result {
                Ok(v) => v,
                Err(k) => {
                    page.body.append(&label(&shell.tr(k)));
                    return;
                }
            };
            let entries = parse(&offers.entries()).unwrap_or(Value::Null);
            if rows(&entries).is_empty() {
                page.body.append(&label(&shell.tr("暂无游戏资源")));
            }
            for entry in rows(&entries) {
                for name in ["title", "version", "size", "notes"] {
                    if let Some(text) = entry[name].as_str().filter(|v| !v.is_empty()) {
                        page.body.append(&label(text));
                    }
                }
                for category in ["languages", "platforms"] {
                    let names = rows(&entry[category])
                        .iter()
                        .filter_map(Value::as_str)
                        .collect::<Vec<_>>()
                        .join(" · ");
                    if !names.is_empty() {
                        page.body.append(&label(&names));
                    }
                }
                if entry["expired"] == true {
                    page.body.append(&label(&shell.tr("已失效")));
                    continue;
                }
                for channel in rows(&entry["channels"]) {
                    let key = [
                        source.clone(),
                        id.clone(),
                        string(entry, "id"),
                        string(channel, "id"),
                    ];
                    let (offers, s, p, title) =
                        (offers.clone(), shell.clone(), page.clone(), title.clone());
                    let reply =
                        (channel["requiresReply"] == true).then(|| string(channel, "replyText"));
                    let choice = gtk::Button::with_label(&string(channel, "label"));
                    let output = column(4);
                    page.body.append(&choice);
                    page.body.append(&output);
                    choice.connect_clicked(move |choice| {
                        let (offers, s, p, title, key, reply, output, choice) = (
                            offers.clone(),
                            s.clone(),
                            p.clone(),
                            title.clone(),
                            key.clone(),
                            reply.clone(),
                            output.clone(),
                            choice.clone(),
                        );
                        choice.set_sensitive(false);
                        let token = p.scope.token();
                        glib::spawn_future_local(async move {
                            if let Some(text) = &reply {
                                let ask = gtk::AlertDialog::builder()
                                    .message(s.tr("回复解锁并获取链接"))
                                    .detail(text)
                                    .buttons([s.tr("取消"), s.tr("回复解锁并获取链接")])
                                    .default_button(0)
                                    .cancel_button(0)
                                    .build();
                                if ask.choose_future(Some(&s.window)).await != Ok(1) {
                                    choice.set_sensitive(true);
                                    return;
                                }
                            }
                            if !p.scope.current(&token) {
                                choice.set_sensitive(true);
                                return;
                            }
                            loading(&output, &s.app);
                            let (res, channel) = (key[2].clone(), key[3].clone());
                            let req = token.clone();
                            let result = gio::spawn_blocking(move || {
                                offers
                                    .resolve(res, channel, reply, req)
                                    .map_err(source_error)
                            })
                            .await;
                            if !p.scope.current(&token) {
                                choice.set_sensitive(true);
                                clear(&output);
                                return;
                            }
                            choice.set_sensitive(true);
                            clear(&output);
                            match result {
                                Ok(Ok(links)) => resource_links(s, output, key, title, links),
                                Ok(Err(k)) => output.append(&label(&s.tr(k))),
                                _ => output.append(&label(&s.tr("加载失败"))),
                            }
                        });
                    });
                }
            }
        },
    );
}

fn resource_links(
    shell: Rc<Shell>,
    output: gtk::Box,
    key: [String; 4],
    title: String,
    links: std::sync::Arc<park_ffi::GameLinks>,
) {
    let info = parse(&links.details()).unwrap_or(Value::Null);
    if info["confirmRequired"] == true {
        output.append(&label(&shell.tr("站点验证暂未完成")));
        return;
    }
    let direct = info["direct"] == true;
    if direct {
        let s = shell.clone();
        output.append(&button(&shell.tr("直链下载"), move || {
            crate::media::enqueue_game(
                &s.window,
                s.app.clone(),
                key.clone(),
                title.clone(),
                links.clone(),
            );
        }));
        output.append(&label(
            &shell.tr("直链重试会从头下载；网盘账号与原站账号权限独立。"),
        ));
    } else {
        for (index, url) in rows(&info["urls"])
            .iter()
            .filter_map(Value::as_str)
            .enumerate()
        {
            let field = label(url);
            field.set_selectable(true);
            output.append(&field);
            let (s, text) = (shell.clone(), url.to_owned());
            output.append(&button(&shell.tr("复制链接"), move || {
                s.window.clipboard().set_text(&text)
            }));
            let (s, url) = (shell.clone(), url.to_owned());
            output.append(&button(&shell.tr("打开链接"), move || {
                let (s, url) = (s.clone(), url.clone());
                glib::spawn_future_local(async move {
                    if gtk::UriLauncher::new(&url)
                        .launch_future(Some(&s.window))
                        .await
                        .is_err()
                    {
                        gtk::AlertDialog::builder()
                            .message(s.tr("无法打开链接，请复制后手动打开"))
                            .build()
                            .show(Some(&s.window));
                    }
                });
            }));
            if let Some(code) = info["extractionCodes"][index]
                .as_str()
                .filter(|v| !v.is_empty())
            {
                let field = label(&format!("{} · {code}", shell.tr("提取码")));
                field.set_selectable(true);
                output.append(&field);
            }
        }
    }
    for (field, title) in [
        ("extractionCode", "提取码"),
        ("archivePassword", "解压密码"),
    ] {
        if let Some(value) = info[field].as_str().filter(|v| !v.is_empty()) {
            let field = label(&format!("{} · {value}", shell.tr(title)));
            field.set_selectable(true);
            output.append(&field);
        }
    }
}
