use super::*;
use park_ffi::{TavernChat, TavernOutput};
use std::io::Read;
use std::sync::Mutex;

pub(super) fn open(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("酒馆"), false);
    let list = column(8);
    let actions = row(8);
    for (caption, kind) in [("角色卡", "character"), ("世界书", "lorebook")] {
        let s = shell.clone();
        actions.append(&button(
            &format!("{} · {}", s.tr("新建"), s.tr(caption)),
            move || {
                let page = s.page(&s.tr(caption), false);
                let (store, private, s) = (s.app.store.clone(), s.app.incognito(), s.clone());
                page.scope.clone().run(
                    move |_| {
                        store
                            .tavern_editor(None, kind.into(), private)
                            .map_err(|_| "加载失败")
                    },
                    move |r| match r {
                        Ok(editor) => edit(s, &page, editor, None, kind),
                        Err(e) => page.body.append(&label(&s.tr(e))),
                    },
                );
            },
        ));
    }
    page.body.append(&actions);
    let (s, p, l) = (shell.clone(), page.clone(), list.clone());
    page.body.append(&button(&shell.tr("导入"), move || {
        let (s, p, l) = (s.clone(), p.clone(), l.clone());
        let token = p.scope.token();
        glib::spawn_future_local(async move {
            let Ok(file) = gtk::FileDialog::new().open_future(Some(&s.window)).await else {
                return;
            };
            if !p.scope.current(&token) {
                return;
            }
            let Some(path) = file.path() else { return };
            let store = s.app.store.clone();
            p.scope.clone().run(
                move |_| {
                    let mut bytes = Vec::new();
                    std::fs::File::open(path)
                        .map_err(|_| "无法读取文件，请重试")?
                        .take(32 * 1024 * 1024 + 1)
                        .read_to_end(&mut bytes)
                        .map_err(|_| "无法读取文件，请重试")?;
                    store
                        .import_tavern_file(bytes)
                        .map_err(|_| "酒馆资源格式无效")
                },
                move |result| match result {
                    Ok(()) => catalog(s, p, l),
                    Err(e) => l.prepend(&label(&s.tr(e))),
                },
            );
        });
    }));
    page.body.append(&list);
    let (s, p, l) = (shell.clone(), page.clone(), list.downgrade());
    list.connect_map(move |_| {
        if let Some(list) = l.upgrade() {
            catalog(s.clone(), p.clone(), list)
        }
    });
    catalog(shell, page, list);
}

fn catalog(shell: Rc<Shell>, page: Page, list: gtk::Box) {
    loading(&list, &shell.app);
    let store = shell.app.store.clone();
    page.scope.clone().run(
        move |_| store.tavern_catalog().map_err(|_| "加载失败"),
        move |result| {
            clear(&list);
            let items = match result {
                Ok(v) => v,
                Err(e) => {
                    list.append(&label(&shell.tr(e)));
                    return;
                }
            };
            if items.is_empty() {
                list.append(&label(&shell.tr("暂无内容")));
            }
            for item in items {
                let key = match item.kind.as_str() {
                    "session" => "会话",
                    "lorebook" => "世界书",
                    _ => "角色卡",
                };
                let caption = format!("{} · {}", shell.tr(key), item.title);
                let s = shell.clone();
                let line = row(6);
                list.append(&line);
                let (id, pinned, session) = (item.id.clone(), item.pinned, item.kind == "session");
                let open = button(&caption, move || {
                    let page = s.page(&item.title, false);
                    let (id, kind, store, private, s) = (
                        item.id.clone(),
                        item.kind.clone(),
                        s.app.store.clone(),
                        s.app.incognito(),
                        s.clone(),
                    );
                    if kind == "session" {
                        page.scope.clone().run(
                            move |_| store.open_tavern_chat(id, private).map_err(|_| "加载失败"),
                            move |result| conversation(s, page, result),
                        );
                    } else {
                        let (card, uid) = (kind == "character", id.clone());
                        page.scope.clone().run(
                            move |_| {
                                store
                                    .tavern_editor(Some(id), kind, private)
                                    .map_err(|_| "加载失败")
                            },
                            move |result| {
                                let editor = match result {
                                    Ok(v) => v,
                                    Err(e) => {
                                        page.body.append(&label(&s.tr(e)));
                                        return;
                                    }
                                };
                                if card {
                                    let s = s.clone();
                                    let uid = uid.clone();
                                    page.body.append(&button(&s.tr("新建会话"), move || {
                                        let next = s.page(&s.tr("新建会话"), false);
                                        let (s, store, uid) =
                                            (s.clone(), s.app.store.clone(), uid.clone());
                                        next.scope.clone().run(
                                            move |_| {
                                                store
                                                    .create_tavern_chat(uid, private)
                                                    .map_err(|_| "加载失败")
                                            },
                                            move |result| conversation(s, next, result),
                                        );
                                    }));
                                }
                                edit(
                                    s,
                                    &page,
                                    editor,
                                    Some(uid),
                                    if card { "character" } else { "lorebook" },
                                );
                            },
                        );
                    }
                });
                open.set_hexpand(true);
                line.append(&open);
                for remove in [false, true] {
                    if session && !remove {
                        continue;
                    }
                    let caption = if remove {
                        "删除"
                    } else if pinned {
                        "取消置顶"
                    } else {
                        "置顶"
                    };
                    let (s, p, l, id) = (shell.clone(), page.clone(), list.clone(), id.clone());
                    line.append(&button(&shell.tr(caption), move || {
                        let (s, p, l, id) = (s.clone(), p.clone(), l.clone(), id.clone());
                        let token = p.scope.token();
                        glib::spawn_future_local(async move {
                            if remove {
                                let dlg = gtk::AlertDialog::builder()
                                    .message(s.tr(if session {
                                        "删除会话？"
                                    } else {
                                        "删除已保存的资源？"
                                    }))
                                    .buttons([s.tr("取消"), s.tr("删除")])
                                    .cancel_button(0)
                                    .default_button(0)
                                    .build();
                                if dlg.choose_future(Some(&s.window)).await != Ok(1)
                                    || !p.scope.current(&token)
                                {
                                    return;
                                }
                            }
                            let store = s.app.store.clone();
                            p.scope.clone().run(
                                move |_| {
                                    if session {
                                        store.delete_tavern_session(id)
                                    } else if remove {
                                        store.delete_tavern_resource(id)
                                    } else {
                                        store.pin_tavern_resource(id, !pinned)
                                    }
                                    .map_err(|_| "操作失败，请重试")
                                },
                                move |r| {
                                    if r.is_ok() {
                                        catalog(s, p, l)
                                    } else {
                                        l.prepend(&label(&s.tr("操作失败，请重试")))
                                    }
                                },
                            );
                        });
                    }));
                }
            }
        },
    );
}

fn edit(
    s: Rc<Shell>,
    page: &Page,
    editor: park_ffi::TavernEditor,
    id: Option<String>,
    kind: &'static str,
) {
    let Ok(doc) = parse(&editor.content) else {
        return;
    };
    let wrapped = doc["data"].is_object();
    let source = if wrapped { &doc["data"] } else { &doc };
    let mut fields = vec![];
    for (key, caption) in [
        ("name", "名称"),
        ("description", "描述"),
        ("personality", "性格"),
        ("scenario", "场景"),
        ("first_mes", "开场白"),
        ("entries", "世界书词条"),
    ] {
        if kind == "lorebook" && !matches!(key, "name" | "entries")
            || kind == "character" && key == "entries"
        {
            continue;
        }
        let field = gtk::TextView::builder()
            .wrap_mode(gtk::WrapMode::WordChar)
            .accepts_tab(false)
            .build();
        let text = if key == "entries" {
            serde_json::to_string_pretty(&source[key]).unwrap_or_default()
        } else {
            string(source, key)
        };
        field.buffer().set_text(&text);
        page.body.append(&label(&if key == "entries" {
            format!("{} · JSON", s.tr(caption))
        } else {
            s.tr(caption)
        }));
        let scroll = gtk::ScrolledWindow::builder()
            .child(&field)
            .min_content_height(if key == "name" { 34 } else { 90 })
            .build();
        page.body.append(&scroll);
        fields.push((key, field));
    }
    let status = label("");
    let save = gtk::Button::with_label(&s.tr("保存"));
    page.body.append(&status);
    page.body.append(&save);
    let page = page.clone();
    save.connect_clicked(move |btn| {
        let mut doc = doc.clone();
        let target = if wrapped { &mut doc["data"] } else { &mut doc };
        for (key, field) in &fields {
            let b = field.buffer();
            let text = b.text(&b.start_iter(), &b.end_iter(), false);
            if *key == "name" && text.trim().is_empty() {
                status.set_label(&s.tr("角色名称不能为空"));
                return;
            }
            target[*key] = if *key == "entries" {
                match parse(&text) {
                    Ok(v) if v.is_array() => v,
                    _ => {
                        status.set_label(&s.tr("酒馆资源格式无效"));
                        return;
                    }
                }
            } else {
                json!(text.as_str())
            };
        }
        let (store, private, uid, key, previous) = (
            s.app.store.clone(),
            s.app.incognito(),
            id.clone(),
            editor.key.clone(),
            editor.recovered.then(|| editor.content.clone()),
        );
        let (s, btn, status) = (s.clone(), btn.clone(), status.clone());
        btn.set_sensitive(false);
        page.scope.run(
            move |_| {
                let content = doc.to_string();
                if previous.is_some() && !private {
                    store
                        .write_tavern_draft(key.clone(), content.clone(), previous)
                        .map_err(|_| "操作失败，请重试")?;
                }
                store
                    .save_tavern_card(uid, kind.into(), key, content, private)
                    .map_err(|_| "操作失败，请重试")
            },
            move |r| {
                if let Err(e) = r {
                    btn.set_sensitive(true);
                    status.set_label(&s.tr(e));
                } else {
                    s.pop();
                }
            },
        );
    });
}

struct Output(Arc<Mutex<String>>);
impl TavernOutput for Output {
    fn delta(&self, text: String) {
        if let Ok(mut buf) = self.0.lock() {
            buf.push_str(&text);
        }
    }
}

fn conversation(shell: Rc<Shell>, page: Page, result: UiResult<Arc<TavernChat>>) {
    let chat = match result {
        Ok(c) => c,
        Err(e) => {
            page.body.append(&label(&shell.tr(e)));
            return;
        }
    };
    let history = column(8);
    let state = label("");
    let config = gtk::Expander::new(Some(&shell.tr("模型名称")));
    let controls = column(6);
    let base = gtk::Entry::new();
    base.set_placeholder_text(Some(&shell.tr("接口地址")));
    let model = gtk::Entry::new();
    model.set_placeholder_text(Some(&shell.tr("模型名称")));
    let key = gtk::PasswordEntry::new();
    key.set_placeholder_text(Some(&shell.tr("可留空，适用于不需要密钥的服务。")));
    let secret = key.clone();
    base.connect_changed(move |_| secret.set_text(""));
    controls.append(&label(&shell.tr(
        "酒馆需要自行配置兼容 OpenAI 的 AI 服务；对话内容会发送到所选服务。",
    )));
    controls.append(&base);
    controls.append(&model);
    controls.append(&key);
    config.set_child(Some(&controls));
    config.set_expanded(true);
    page.body.append(&config);
    page.body.append(&history);
    page.body.append(&state);
    let bar = row(8);
    let input = gtk::Entry::new();
    input.set_hexpand(true);
    input.set_placeholder_text(Some(&shell.tr("输入消息")));
    let send = gtk::Button::with_label(&shell.tr("发送"));
    bar.append(&input);
    bar.append(&send);
    page.body.append(&bar);
    let save = gtk::Button::with_label(&shell.tr("导出会话"));
    let (s, p, c) = (shell.clone(), page.clone(), chat.clone());
    save.connect_clicked(move |_| {
        let (s, p, c) = (s.clone(), p.clone(), c.clone());
        let token = p.scope.token();
        glib::spawn_future_local(async move {
            let file = gtk::FileDialog::builder()
                .initial_name("conversation.json")
                .build()
                .save_future(Some(&s.window))
                .await;
            let Some(path) = file.ok().and_then(|f| f.path()) else {
                return;
            };
            if !p.scope.current(&token) {
                return;
            }
            p.scope.clone().run(
                move |_| {
                    let bytes = c.export_session().map_err(|_| "导出失败，请重试")?;
                    let dir = path.parent().ok_or("导出失败，请重试")?;
                    let tmp =
                        tempfile::NamedTempFile::new_in(dir).map_err(|_| "导出失败，请重试")?;
                    std::fs::write(tmp.path(), bytes).map_err(|_| "导出失败，请重试")?;
                    tmp.persist(path).map_err(|_| "导出失败，请重试")?;
                    Ok(())
                },
                move |v| p.body.append(&label(&s.tr(v.err().unwrap_or("已保存")))),
            );
        });
    });
    page.body.append(&save);
    let session_actions = row(8);
    let branch = gtk::Button::with_label(&shell.tr("从此处创建分支"));
    let rollback = gtk::Button::with_label(&shell.tr("回滚上一条"));
    session_actions.append(&branch);
    session_actions.append(&rollback);
    page.body.append(&session_actions);
    let c = chat.clone();
    let h = history.clone();
    page.scope.run(
        move |_| parse(&c.document().map_err(|_| "加载失败")?),
        move |result| {
            if let Ok(doc) = result {
                messages(&h, &doc);
            }
        },
    );
    {
        let (s, p, c) = (shell.clone(), page.clone(), chat.clone());
        branch.connect_clicked(move |_| {
            let (s, p, c) = (s.clone(), p.clone(), c.clone());
            p.scope.clone().run(
                move |_| {
                    let doc = parse(&c.document().map_err(|_| "加载失败")?)?;
                    let index = rows(&doc["messages"])
                        .len()
                        .checked_sub(1)
                        .ok_or("暂无可分支的消息")?;
                    c.branch(index as u32).map_err(|_| "操作失败，请重试")
                },
                move |result| match result {
                    Ok(next_chat) => {
                        let next = s.page(&s.tr("分支会话"), false);
                        conversation(s, next, Ok(next_chat));
                    }
                    Err(e) => s.toast(&s.tr(e)),
                },
            );
        });
    }
    {
        let (s, p, c, h) = (shell.clone(), page.clone(), chat.clone(), history.clone());
        rollback.connect_clicked(move |_| {
            let (s, p, c, h) = (s.clone(), p.clone(), c.clone(), h.clone());
            p.scope.clone().run(
                move |_| {
                    let doc = parse(&c.document().map_err(|_| "加载失败")?)?;
                    let messages = rows(&doc["messages"]);
                    let index = messages.len().checked_sub(1).ok_or("暂无可回滚的消息")?;
                    let op = json!({"action":"truncate","index":index,"keep":false,"expected":messages[index]});
                    parse(&c.change(op.to_string()).map_err(|_| "操作失败，请重试")?)
                },
                move |result| match result {
                    Ok(doc) => messages(&h, &doc),
                    Err(e) => s.toast(&s.tr(e)),
                },
            );
        });
    }
    send.connect_clicked(move |button| {
        let (endpoint, model, key, text) = (
            base.text().to_string(),
            model.text().to_string(),
            key.text().to_string(),
            input.text().to_string(),
        );
        if endpoint.is_empty() || model.trim().is_empty() {
            state.set_text(&shell.tr("模型配置无效"));
            return;
        }
        if text.trim().is_empty() {
            return;
        }
        let (service, chat, state, history, input, send, s) = (
            shell.app.service.clone(),
            chat.clone(),
            state.clone(),
            history.clone(),
            input.clone(),
            button.clone(),
            shell.clone(),
        );
        send.set_sensitive(false);
        input.set_editable(false);
        state.set_text(&shell.tr("加载中…"));
        page.scope.run(
            move |request| {
                chat.change(json!({"action":"begin","mode":"reply","text":text}).to_string())
                    .map_err(|_| "操作失败，请重试")?;
                let buf = Arc::new(Mutex::new(String::new()));
                let generated = (|| {
                    let prompt = parse(
                        &chat
                            .prompt("{}".into(), "[]".into(), "reply".into())
                            .map_err(|_| "模型配置无效")?,
                    )?;
                    service
                        .generate_tavern(
                            endpoint,
                            model,
                            key,
                            prompt["messages"].to_string(),
                            0.8,
                            4096,
                            request,
                            Box::new(Output(buf.clone())),
                        )
                        .map_err(source_error)
                })();
                let reply = buf.lock().map_err(|_| "操作失败，请重试")?.clone();
                let status = if generated.is_ok() {
                    "complete"
                } else {
                    "cancelled"
                };
                let doc = chat
                    .change(json!({"action":"finish","text":reply,"status":status}).to_string())
                    .map_err(|_| "操作失败，请重试")?;
                Ok((parse(&doc)?, generated))
            },
            move |result| {
                input.set_editable(true);
                send.set_sensitive(true);
                match result {
                    Ok((doc, generated)) => {
                        messages(&history, &doc);
                        input.set_text("");
                        state.set_text(&generated.err().map(|e| s.tr(e)).unwrap_or_default());
                    }
                    Err(e) => state.set_text(&s.tr(e)),
                }
            },
        );
    });
}

fn messages(history: &gtk::Box, doc: &Value) {
    clear(history);
    for message in rows(&doc["messages"]) {
        let author = label(&string(message, "name"));
        author.add_css_class("heading");
        let content = label(&string(message, "content"));
        content.set_selectable(true);
        history.append(&author);
        history.append(&content);
    }
}
