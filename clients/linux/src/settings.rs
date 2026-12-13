use crate::app::App;
use gtk::{gio, glib, prelude::*};
use park_ffi::{BackupScope, Request};
use serde_json::{json, Value};
use std::rc::Rc;

fn row(body: &gtk::Box, name: &str, widget: &impl IsA<gtk::Widget>) {
    let label = gtk::Label::new(Some(name));
    label.set_xalign(0.0);
    body.append(&label);
    body.append(widget);
}

pub fn open(parent: &gtk::ApplicationWindow, app: Rc<App>) {
    let win = gtk::Window::builder()
        .transient_for(parent)
        .modal(true)
        .title(app.tr("设置"))
        .default_width(450)
        .default_height(560)
        .build();
    let scroll = gtk::ScrolledWindow::new();
    let body = gtk::Box::new(gtk::Orientation::Vertical, 10);
    body.set_margin_start(20);
    body.set_margin_end(20);
    body.set_margin_top(18);
    body.set_margin_bottom(18);
    scroll.set_child(Some(&body));
    win.set_child(Some(&scroll));

    let locales: Value =
        serde_json::from_str(&park_ffi::public_contract()).expect("packaged contract");
    let locales = locales["languages"].as_array().expect("packaged locales");
    let mut ids = vec![String::new()];
    let mut names = vec![app.tr("跟随系统")];
    for locale in locales {
        ids.push(locale["id"].as_str().unwrap().into());
        names.push(locale["name"].as_str().unwrap().into());
    }
    let language =
        gtk::DropDown::from_strings(&names.iter().map(String::as_str).collect::<Vec<_>>());
    language.set_selected(
        ids.iter()
            .position(|id| Some(id.as_str()) == app.preferences["language"].as_str())
            .unwrap_or(0) as u32,
    );
    row(&body, &app.tr("界面语言"), &language);
    let themes = ["跟随系统", "浅色", "深色"].map(|key| app.tr(key));
    let theme = gtk::DropDown::from_strings(&themes.each_ref().map(String::as_str));
    theme.set_selected(app.preferences["themeMode"].as_u64().unwrap_or(0).min(2) as u32);
    row(&body, &app.tr("主题"), &theme);

    let proxy = gtk::PasswordEntry::new();
    proxy.set_show_peek_icon(true);
    proxy.set_text(app.preferences["proxy"].as_str().unwrap_or(""));
    row(&body, &app.tr("HTTP 代理"), &proxy);
    let private = gtk::CheckButton::with_label(&app.tr("无痕模式"));
    private.set_active(app.incognito());
    body.append(&private);
    let low_data = gtk::CheckButton::with_label(&app.tr("省流量模式"));
    low_data.set_active(app.preferences["dataSavingMode"] == "super");
    body.append(&low_data);
    let blocked = gtk::TextView::new();
    blocked.set_wrap_mode(gtk::WrapMode::WordChar);
    blocked.set_accepts_tab(false);
    blocked.set_size_request(-1, 70);
    let words = app.preferences["blockedTags"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .collect::<Vec<_>>()
        .join("\n");
    blocked.buffer().set_text(&words);
    row(&body, &app.tr("屏蔽标签"), &blocked);
    let destination = gtk::Entry::new();
    destination.set_editable(false);
    destination.set_text(app.preferences["downloadDirectory"].as_str().unwrap_or(""));
    let folder = gtk::Button::with_label(&app.tr("下载位置"));
    {
        let (win, entry) = (win.downgrade(), destination.clone());
        folder.connect_clicked(move |_| {
            let Some(win) = win.upgrade() else { return };
            let entry = entry.clone();
            gtk::FileDialog::new().select_folder(
                Some(&win),
                gio::Cancellable::NONE,
                move |reply| {
                    if let Some(path) = reply.ok().and_then(|f| f.path()) {
                        if let Some(path) = path.to_str() {
                            entry.set_text(path);
                        }
                    }
                },
            );
        });
    }
    body.append(&destination);
    body.append(&folder);
    let save = gtk::Button::with_label(&format!("{} · {}", app.tr("保存"), app.tr("退出")));
    save.add_css_class("suggested-action");
    body.append(&save);
    let status = gtk::Label::new(None);
    status.set_wrap(true);
    {
        let (app, win, status) = (app.clone(), win.downgrade(), status.clone());
        save.connect_clicked(move |_| {
            let Some(win) = win.upgrade() else { return };
            let Some(application) = win.transient_for().and_then(|w| w.application()) else {
                return;
            };
            let buf = blocked.buffer();
            let text = buf.text(&buf.start_iter(), &buf.end_iter(), false);
            let tags = text
                .lines()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .collect::<Vec<_>>();
            if tags
                .iter()
                .any(|tag| park_ffi::block_rule_error((*tag).to_string()).is_some())
            {
                status.set_label(&app.tr("站点设置无效"));
                return;
            }
            let mode = if low_data.is_active() {
                "super"
            } else if app.preferences["dataSavingMode"] == "standard" {
                "standard"
            } else {
                "off"
            };
            let prefs = [
                ("proxy", json!(proxy.text().as_str().trim())),
                ("language", json!(ids[language.selected() as usize])),
                ("themeMode", json!(theme.selected())),
                ("incognito", json!(private.is_active())),
                ("dataSavingMode", json!(mode)),
                ("blockedTags", json!(tags)),
                ("downloadDirectory", json!(destination.text().as_str())),
            ];
            let root = app.data.join("park");
            if crate::browser::Host::new(
                app.data.clone(),
                app.cache.clone(),
                prefs[0].1.as_str().unwrap_or(""),
                private.is_active(),
            )
            .is_err()
            {
                status.set_label(&app.tr("代理地址格式无效，请填写主机:端口"));
                return;
            }
            let (status, error) = (status.clone(), app.tr("站点设置无效"));
            win.set_sensitive(false);
            glib::spawn_future_local(async move {
                let result = gio::spawn_blocking(move || {
                    let raw = prefs[0].1.as_str().unwrap_or("");
                    let address = if raw.is_empty() {
                        None
                    } else {
                        let full = if raw.contains("://") {
                            raw.to_owned()
                        } else {
                            format!("http://{raw}")
                        };
                        Some(url::Url::parse(&full).map_err(|_| ())?)
                    };
                    park_net::Transport::with_system_trust(address, Vec::new()).map_err(|_| ())?;
                    if !prefs
                        .iter()
                        .all(|(key, v)| park_domain::settings::valid(key, v))
                    {
                        return Err(());
                    }
                    if let Some(dir) = prefs
                        .last()
                        .and_then(|(_, v)| v.as_str())
                        .filter(|dir| !dir.is_empty())
                    {
                        tempfile::NamedTempFile::new_in(dir).map_err(|_| ())?;
                    }
                    let _gate = park_storage::recovery::gate(&root, true).map_err(|_| ())?;
                    park_storage::backup::set_preferences(
                        &root,
                        prefs.into_iter().map(|(k, v)| (k.into(), v)),
                    )
                    .map_err(|_| ())?;
                    Result::<(), ()>::Ok(())
                })
                .await;
                if matches!(result, Ok(Ok(()))) {
                    close_after_save(&application);
                } else {
                    win.set_sensitive(true);
                    status.set_label(&error);
                }
            });
        });
    }
    body.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    let credentials = gtk::CheckButton::with_label(&app.tr("站点登录与确认状态"));
    let automatic = gtk::CheckButton::with_label(&app.tr("自动备份"));
    automatic.set_active(app.preferences["autoBackupHours"] != 0);
    let (auto_store, auto_status, failure) = (
        app.store.clone(),
        status.clone(),
        app.tr("操作失败，请重试"),
    );
    automatic.connect_toggled(move |toggle| {
        let (store, toggle, msg, failure) = (
            auto_store.clone(),
            toggle.clone(),
            auto_status.clone(),
            failure.clone(),
        );
        let value = if toggle.is_active() { "24" } else { "0" };
        toggle.set_sensitive(false);
        glib::spawn_future_local(async move {
            if !matches!(
                gio::spawn_blocking(
                    move || store.save_preference("autoBackupHours".into(), value.into())
                )
                .await,
                Ok(Ok(()))
            ) {
                msg.set_text(&failure);
            }
            toggle.set_sensitive(true);
        });
    });
    body.append(&automatic);
    body.append(&credentials);
    let encrypt = gtk::CheckButton::with_label(&app.tr("密码加密"));
    encrypt.set_active(true);
    body.append(&encrypt);
    let password = gtk::PasswordEntry::new();
    let confirmation = gtk::PasswordEntry::new();
    row(&body, &app.tr("备份密码（本机或未加密备份留空）"), &password);
    row(&body, &app.tr("确认备份密码"), &confirmation);
    let required = encrypt.clone();
    credentials.connect_toggled(move |check| {
        if check.is_active() {
            required.set_active(true);
        }
        required.set_sensitive(!check.is_active());
    });
    for restore in [false, true] {
        let (encrypt, password, confirmation) =
            (encrypt.clone(), password.clone(), confirmation.clone());
        let key = if restore {
            "从此备份恢复"
        } else {
            "创建备份"
        };
        let button = gtk::Button::with_label(&app.tr(key));
        body.append(&button);
        let (app, win, status, credentials) = (
            app.clone(),
            win.downgrade(),
            status.clone(),
            credentials.clone(),
        );
        button.connect_clicked(move |_| {
            let Some(win) = win.upgrade() else {return};
            let protected = restore || credentials.is_active() || encrypt.is_active();
            let secret = password.text().to_string();
            if !restore && protected {
                if secret.is_empty() {
                    status.set_label(&app.tr("备份密码"));
                    password.grab_focus();
                    return;
                }
                if secret != confirmation.text().as_str() {
                    status.set_label(&app.tr("两次输入的密码不一致"));
                    confirmation.grab_focus();
                    return;
                }
            }
            let secret = (protected && !secret.is_empty()).then_some(secret);
            password.set_text("");
            confirmation.set_text("");
            let chooser = gtk::FileDialog::builder().modal(true).title(app.tr(key)).build();
            let (state, status, include) = (app.clone(), status.clone(), credentials.is_active());
            glib::spawn_future_local(async move {
                let file = if restore {chooser.open_future(Some(&win)).await} else {chooser.select_folder_future(Some(&win)).await};
                let Some(path) = file.ok().and_then(|file| file.path()).and_then(|p| p.into_os_string().into_string().ok()) else {return};
                if restore {
                    let confirm = gtk::AlertDialog::builder().modal(true).message(state.tr("恢复备份？"))
                        .detail(state.tr("备份会与当前数据合并：收藏与进度保留合并规则，设置会被覆盖；如果包含登录与确认状态，也会替换对应站点的当前会话。"))
                        .buttons([state.tr("取消"), state.tr("从此备份恢复")]).cancel_button(0).default_button(0).build();
                    if confirm.choose_future(Some(&win)).await != Ok(1) {return;}
                }
                let Some(application) = win.transient_for().and_then(|w| w.application()) else {return};
                let guard = application.hold();
                win.set_deletable(false);
                win.set_sensitive(false);
                let (store, browser, polyfills) = (state.store.clone(), state.browser.clone(), state.polyfills.clone());
                let result = gio::spawn_blocking(move || {
                    let request = Request::new();
                    if restore {
                        store.restore_backup(path, polyfills, Box::new(browser), secret, request).map_err(|_| ())?;
                    } else {
                        let stamp = glib::DateTime::now_local().and_then(|dt| dt.format("%Y%m%d_%H%M%S")).map_err(|_| ())?;
                        let scope = if include {BackupScope::WithCredentials} else {BackupScope::Manual};
                        store.create_backup(path, stamp.into(), scope, true, true, true, secret, request).map_err(|_| ())?;
                    }
                    Result::<(), ()>::Ok(())
                }).await;
                drop(guard);
                win.set_deletable(true);
                win.set_sensitive(true);
                if matches!(result, Ok(Ok(()))) {
                    if restore {close_after_save(&application);} else {status.set_label(&state.tr("备份已保存"));}
                } else {status.set_label(&state.tr("操作失败，请重试"));}
            });
        });
    }
    storage(&body, &win, &app);
    crate::diagnostics::controls(&body, &win, &app, &status);
    body.append(&status);
    win.present();
}

fn storage(body: &gtk::Box, win: &gtk::Window, app: &Rc<App>) {
    let panel = gtk::Expander::new(Some(&app.tr("存储空间")));
    let content = gtk::Box::new(gtk::Orientation::Vertical, 8);
    panel.set_child(Some(&content));
    body.append(&panel);
    let info = gtk::Label::new(None);
    info.set_xalign(0.);
    info.set_wrap(true);
    content.append(&info);
    let status = gtk::Label::new(None);
    let refresh = gtk::Button::with_label(&app.tr("刷新"));
    let weak = refresh.downgrade();
    panel.connect_expanded_notify(move |p| {
        if p.is_expanded() {
            if let Some(b) = weak.upgrade() {
                b.emit_clicked();
            }
        }
    });
    let state = app.clone();
    let group = content.downgrade();
    refresh.connect_clicked(move |_| {
        let Some(group) = group.upgrade() else {
            return;
        };
        if !group.is_sensitive() {
            return;
        }
        group.set_sensitive(false);
        let (app, info) = (state.clone(), info.clone());
        info.set_label(&app.tr("加载中…"));
        glib::spawn_future_local(async move {
            let (store, cache, backups) = (
                app.store.clone(),
                app.cache.clone(),
                app.data.join("backups"),
            );
            let usage = gio::spawn_blocking(move || {
                store.storage_usage(
                    cache.to_string_lossy().into(),
                    backups.to_string_lossy().into(),
                )
            })
            .await;
            group.set_sensitive(true);
            let Ok(Ok(record)) = usage else {
                info.set_label(&app.tr("加载失败"));
                return;
            };
            let mut lines = vec![];
            for (key, size) in [
                ("书库数据库", record.database),
                ("自动备份", record.backups),
                ("主页数据缓存", record.home_cache),
                ("媒体缓存", record.media_cache),
                ("下载", record.downloads.values().sum()),
            ] {
                lines.push(format!("{}   {}", app.tr(key), glib::format_size(size)));
            }
            if record.unavailable > 0 {
                lines.push(app.tr("离线文件不可用，请检查存储位置后重试"));
            }
            info.set_label(&lines.join("\n"));
        });
    });
    content.append(&refresh);
    for (name, home) in [("主页数据缓存", true), ("媒体缓存", false)] {
        let caption = format!("{} · {}", app.tr("清除"), app.tr(name));
        let btn = gtk::Button::with_label(&caption);
        let (parent, app, msg, group, reload) = (
            win.downgrade(),
            app.clone(),
            status.clone(),
            content.downgrade(),
            refresh.downgrade(),
        );
        btn.connect_clicked(move |_| {
            let (Some(parent), Some(group), Some(reload)) =
                (parent.upgrade(), group.upgrade(), reload.upgrade())
            else {
                return;
            };
            let (app, msg, caption) = (app.clone(), msg.clone(), caption.clone());
            glib::spawn_future_local(async move {
                let confirm = gtk::AlertDialog::builder()
                    .message(caption)
                    .buttons([app.tr("取消"), app.tr("清除")])
                    .cancel_button(0)
                    .default_button(0)
                    .build();
                if confirm.choose_future(Some(&parent)).await != Ok(1) {
                    return;
                }
                group.set_sensitive(false);
                let (store, path) = (app.store.clone(), app.cache.clone());
                let done = gio::spawn_blocking(move || {
                    store.clear_storage_cache(path.to_string_lossy().into(), home)
                })
                .await;
                group.set_sensitive(true);
                msg.set_label(&app.tr(if matches!(done, Ok(Ok(()))) {
                    "缓存已清除"
                } else {
                    "操作失败，请重试"
                }));
                reload.emit_clicked();
            });
        });
        content.append(&btn);
    }
    content.append(&status);
}

fn close_after_save(app: &gtk::Application) {
    crate::media::stop_queue();
    for window in app.windows() {
        window.close();
    }
}
