use crate::app::App;
use gtk::{gio, glib, prelude::*};
use park_ffi::{BackupScope, Request};
use serde_json::{json, Value};
use std::rc::Rc;

fn section(body: &gtk::Box, title: &str) -> gtk::Box {
    let card = gtk::Box::new(gtk::Orientation::Vertical, 10);
    card.add_css_class("park-section");
    let heading = gtk::Label::new(Some(title));
    heading.set_xalign(0.0);
    heading.add_css_class("park-section-title");
    card.append(&heading);
    body.append(&card);
    card
}

fn field_row(container: &gtk::Box, name: &str, widget: &impl IsA<gtk::Widget>) {
    let line = gtk::Box::new(gtk::Orientation::Horizontal, 12);
    let label = gtk::Label::new(Some(name));
    label.set_xalign(0.0);
    label.set_hexpand(true);
    label.set_wrap(true);
    line.append(&label);
    line.append(widget);
    container.append(&line);
}

fn stacked_row(container: &gtk::Box, name: &str, widget: &impl IsA<gtk::Widget>) {
    let label = gtk::Label::new(Some(name));
    label.set_xalign(0.0);
    label.add_css_class("dim-label");
    container.append(&label);
    container.append(widget);
}

pub fn open(parent: &gtk::ApplicationWindow, app: Rc<App>) {
    let win = gtk::Window::builder()
        .transient_for(parent)
        .modal(false)
        .destroy_with_parent(true)
        .title(app.tr("设置"))
        .default_width(620)
        .default_height(680)
        .build();

    let outer = gtk::Box::new(gtk::Orientation::Vertical, 0);
    let scroll = gtk::ScrolledWindow::builder()
        .hscrollbar_policy(gtk::PolicyType::Never)
        .vexpand(true)
        .build();
    let body = gtk::Box::new(gtk::Orientation::Vertical, 16);
    body.set_margin_start(22);
    body.set_margin_end(22);
    body.set_margin_top(18);
    body.set_margin_bottom(18);
    scroll.set_child(Some(&body));
    outer.append(&scroll);

    // Sticky bottom action bar
    let footer = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    footer.set_margin_start(22);
    footer.set_margin_end(22);
    footer.set_margin_top(10);
    footer.set_margin_bottom(12);
    let status = gtk::Label::new(None);
    status.set_xalign(0.0);
    status.set_wrap(true);
    status.set_hexpand(true);
    status.add_css_class("dim-label");
    let cancel_btn = gtk::Button::with_label(&app.tr("关闭"));
    {
        let w = win.downgrade();
        cancel_btn.connect_clicked(move |_| {
            if let Some(w) = w.upgrade() {
                w.close();
            }
        });
    }
    let save = gtk::Button::with_label(&app.tr("保存"));
    save.add_css_class("suggested-action");
    footer.append(&status);
    footer.append(&cancel_btn);
    footer.append(&save);
    outer.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    outer.append(&footer);
    win.set_child(Some(&outer));

    // Close on Escape
    let keys = gtk::EventControllerKey::new();
    let weak_esc = win.downgrade();
    keys.connect_key_pressed(move |_, key, _, _| {
        if key == gtk::gdk::Key::Escape {
            if let Some(w) = weak_esc.upgrade() {
                w.close();
                return glib::Propagation::Stop;
            }
        }
        glib::Propagation::Proceed
    });
    win.add_controller(keys);

    // --- Section 1: 外观与浏览 ---
    let appearance = section(&body, &app.tr("外观与浏览"));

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
    let current_lang = app.pref_str("language");
    language.set_selected(ids.iter().position(|id| id == &current_lang).unwrap_or(0) as u32);
    field_row(&appearance, &app.tr("界面语言"), &language);

    let themes = ["跟随系统", "浅色", "深色"].map(|key| app.tr(key));
    let theme = gtk::DropDown::from_strings(&themes.each_ref().map(String::as_str));
    theme.set_selected(app.pref_u64("themeMode").unwrap_or(0).min(2) as u32);
    // Live theme preview as user changes the dropdown
    theme.connect_selected_notify(|dd| {
        crate::ui::theme::apply(dd.selected() as i64);
    });
    field_row(&appearance, &app.tr("主题"), &theme);

    let col_choices: [i64; 4] = [0, 2, 3, 4];
    let col_labels = [
        app.tr("自动"),
        "2".to_owned(),
        "3".to_owned(),
        "4".to_owned(),
    ];
    let grid_cols =
        gtk::DropDown::from_strings(&col_labels.iter().map(String::as_str).collect::<Vec<_>>());
    let cur_cols = app.pref_i64("gridColumns").unwrap_or(0);
    grid_cols.set_selected(col_choices.iter().position(|&c| c == cur_cols).unwrap_or(0) as u32);
    field_row(&appearance, &app.tr("每行列数"), &grid_cols);

    let data_modes = ["off", "standard", "super"];
    let data_labels = [app.tr("关闭"), app.tr("标准"), app.tr("省流量模式")];
    let data_saving =
        gtk::DropDown::from_strings(&data_labels.iter().map(String::as_str).collect::<Vec<_>>());
    let cur_data = app.pref_str("dataSavingMode");
    data_saving.set_selected(data_modes.iter().position(|&m| m == cur_data).unwrap_or(0) as u32);
    field_row(&appearance, &app.tr("省流量模式"), &data_saving);

    // --- Section 2: 阅读与播放 ---
    let reading = section(&body, &app.tr("阅读与播放"));

    let reader_modes = [
        app.tr("上下滚动（条漫）"),
        app.tr("左右翻页（从左到右）"),
        app.tr("左右翻页（日漫，从右到左）"),
    ];
    let reader_mode =
        gtk::DropDown::from_strings(&reader_modes.iter().map(String::as_str).collect::<Vec<_>>());
    reader_mode.set_selected(app.pref_u64("readerMode").unwrap_or(1).min(2) as u32);
    field_row(&reading, &app.tr("默认阅读模式"), &reader_mode);

    let preload = gtk::SpinButton::with_range(0.0, 10.0, 1.0);
    preload.set_value(app.pref_u64("preloadPages").unwrap_or(2).min(10) as f64);
    field_row(&reading, &app.tr("预加载页数"), &preload);

    let novel_size = gtk::SpinButton::with_range(12.0, 42.0, 1.0);
    novel_size.set_value(
        app.pref_f64("novelFontSize")
            .unwrap_or(18.0)
            .clamp(12.0, 42.0),
    );
    field_row(&reading, &app.tr("小说字号"), &novel_size);

    let novel_theme_ids = ["system", "paper", "white", "green", "dark"];
    let novel_theme_labels = ["跟随系统", "纸张", "白色", "护眼绿", "夜间"].map(|k| app.tr(k));
    let novel_theme =
        gtk::DropDown::from_strings(&novel_theme_labels.each_ref().map(String::as_str));
    let cur_novel_theme = app.pref_str("novelTheme");
    novel_theme.set_selected(
        novel_theme_ids
            .iter()
            .position(|&id| id == cur_novel_theme)
            .unwrap_or(0) as u32,
    );
    field_row(&reading, &app.tr("小说主题"), &novel_theme);

    // --- Section 3: 网络与下载 ---
    let network = section(&body, &app.tr("网络与下载"));

    let proxy = gtk::PasswordEntry::new();
    proxy.set_show_peek_icon(true);
    proxy.set_text(&app.pref_str("proxy"));
    stacked_row(&network, &app.tr("HTTP 代理"), &proxy);

    let dest_line = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    let destination = gtk::Entry::new();
    destination.set_editable(false);
    destination.set_hexpand(true);
    destination.set_placeholder_text(Some(&app.download_dir().to_string_lossy()));
    destination.set_text(&app.pref_str("downloadDirectory"));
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
    dest_line.append(&destination);
    dest_line.append(&folder);
    stacked_row(&network, &app.tr("下载位置"), &dest_line);

    let automatic = gtk::CheckButton::with_label(&app.tr("自动备份"));
    automatic.set_active(app.pref_i64("autoBackupHours").unwrap_or(24) != 0);
    {
        let (auto_store, auto_app, auto_status, failure, saved_ok) = (
            app.store.clone(),
            app.clone(),
            status.clone(),
            app.tr("操作失败，请重试"),
            app.tr("已保存"),
        );
        automatic.connect_toggled(move |toggle| {
            let (store, app_ref, toggle, msg, failure, ok) = (
                auto_store.clone(),
                auto_app.clone(),
                toggle.clone(),
                auto_status.clone(),
                failure.clone(),
                saved_ok.clone(),
            );
            let hours = if toggle.is_active() { 24 } else { 0 };
            let value = hours.to_string();
            toggle.set_sensitive(false);
            glib::spawn_future_local(async move {
                if matches!(
                    gio::spawn_blocking(move || {
                        store.save_preference("autoBackupHours".into(), value)
                    })
                    .await,
                    Ok(Ok(()))
                ) {
                    app_ref.set_pref_in_memory("autoBackupHours", json!(hours));
                    msg.set_text(&ok);
                } else {
                    msg.set_text(&failure);
                }
                toggle.set_sensitive(true);
            });
        });
    }
    network.append(&automatic);

    // --- Section 4: 内容屏蔽与隐私 ---
    let privacy = section(&body, &app.tr("内容屏蔽与隐私"));

    let private = gtk::CheckButton::with_label(&app.tr("无痕模式"));
    private.set_active(app.incognito());
    privacy.append(&private);

    let blur = gtk::CheckButton::with_label(&app.tr("在列表与预览中模糊所有封面"));
    blur.set_active(app.pref_bool("blurCovers"));
    privacy.append(&blur);

    let secure_screen = gtk::CheckButton::with_label(&app.tr("失去焦点时隐藏内容"));
    secure_screen.set_active(app.pref_bool("secureScreen"));
    privacy.append(&secure_screen);

    let app_lock = gtk::CheckButton::with_label(&app.tr("应用锁"));
    app_lock.set_active(app.pref_bool("appLock"));
    privacy.append(&app_lock);

    let lock_after_values = [0_i64, 60, 300, 900];
    let lock_after_labels = [
        app.tr("关闭"),
        format!("{} 60", app.tr("后台自动锁定（秒）")),
        format!("{} 300", app.tr("后台自动锁定（秒）")),
        format!("{} 900", app.tr("后台自动锁定（秒）")),
    ];
    let lock_after = gtk::DropDown::from_strings(
        &lock_after_labels
            .iter()
            .map(String::as_str)
            .collect::<Vec<_>>(),
    );
    let current_lock_after = app.pref_i64("appLockAfter").unwrap_or(0);
    lock_after.set_selected(
        lock_after_values
            .iter()
            .position(|value| *value == current_lock_after)
            .unwrap_or(0) as u32,
    );
    field_row(&privacy, &app.tr("后台自动锁定（秒）"), &lock_after);

    let lock_pin = gtk::PasswordEntry::new();
    lock_pin.set_show_peek_icon(true);
    lock_pin.set_placeholder_text(Some(&app.tr("应用锁 PIN")));
    stacked_row(&privacy, &app.tr("应用锁 PIN"), &lock_pin);
    let lock_pin_confirmation = gtk::PasswordEntry::new();
    lock_pin_confirmation.set_show_peek_icon(true);
    lock_pin_confirmation.set_placeholder_text(Some(&app.tr("确认应用锁 PIN")));
    stacked_row(&privacy, &app.tr("确认应用锁 PIN"), &lock_pin_confirmation);

    let blocked = gtk::TextView::new();
    blocked.set_wrap_mode(gtk::WrapMode::WordChar);
    blocked.set_accepts_tab(false);
    let blocked_scroll = gtk::ScrolledWindow::builder()
        .child(&blocked)
        .min_content_height(88)
        .build();
    let words = app
        .pref("blockedTags")
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .collect::<Vec<_>>()
        .join("\n");
    blocked.buffer().set_text(&words);
    stacked_row(&privacy, &app.tr("屏蔽标签"), &blocked_scroll);

    // Save button handler (live in-place save, NO app force-quit!)
    {
        let (app, win, status, parent_weak) = (
            app.clone(),
            win.downgrade(),
            status.clone(),
            parent.downgrade(),
        );
        let old_lang = current_lang;
        let old_proxy = app.pref_str("proxy");
        save.connect_clicked(move |_| {
            let Some(win) = win.upgrade() else { return };
            let buf = blocked.buffer();
            let text = buf.text(&buf.start_iter(), &buf.end_iter(), false);
            let tags = text
                .lines()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .collect::<Vec<_>>();
            if tags
                .iter()
                .any(|tag| park_ffi::block_rule_error(tag.clone()).is_some())
            {
                status.set_label(&app.tr("屏蔽规则无效"));
                blocked.grab_focus();
                return;
            }
            let proxy_val = proxy.text().as_str().trim().to_owned();
            if crate::browser::Host::new(
                app.data.clone(),
                app.cache.clone(),
                &proxy_val,
                private.is_active(),
            )
            .is_err()
            {
                status.set_label(&app.tr("代理地址格式无效，请填写主机:端口"));
                proxy.grab_focus();
                return;
            }
            let new_lang = ids[language.selected() as usize].clone();
            let mode = data_modes[data_saving.selected() as usize];
            let chosen_cols = col_choices[grid_cols.selected() as usize];
            let chosen_reader = reader_mode.selected() as i64;
            let chosen_preload = preload.value_as_int();
            let chosen_novel_size = novel_size.value();
            let chosen_novel_theme = novel_theme_ids[novel_theme.selected() as usize];
            let dest_dir = destination.text().as_str().to_owned();
            let app_lock_enabled = app_lock.is_active();
            let app_lock_after = lock_after_values[lock_after.selected() as usize];
            let pin = lock_pin.text().as_str().trim().to_owned();
            let pin_confirmation = lock_pin_confirmation.text().as_str().trim().to_owned();
            if app_lock_enabled && pin.is_empty() && !crate::app::has_lock_pin() {
                status.set_label(&app.tr("应用锁需要设置 PIN"));
                lock_pin.grab_focus();
                return;
            }
            if !pin.is_empty() && pin != pin_confirmation {
                status.set_label(&app.tr("两次输入的密码不一致"));
                lock_pin_confirmation.grab_focus();
                return;
            }
            let needs_restart_note = new_lang != old_lang || proxy_val != old_proxy;

            let prefs: Vec<(String, Value)> = vec![
                ("proxy".into(), json!(proxy_val)),
                ("language".into(), json!(new_lang)),
                ("themeMode".into(), json!(theme.selected() as i64)),
                ("gridColumns".into(), json!(chosen_cols)),
                ("dataSavingMode".into(), json!(mode)),
                ("readerMode".into(), json!(chosen_reader)),
                ("preloadPages".into(), json!(chosen_preload)),
                ("novelFontSize".into(), json!(chosen_novel_size)),
                ("novelTheme".into(), json!(chosen_novel_theme)),
                ("incognito".into(), json!(private.is_active())),
                ("blurCovers".into(), json!(blur.is_active())),
                ("secureScreen".into(), json!(secure_screen.is_active())),
                ("appLock".into(), json!(app_lock_enabled)),
                ("appLockAfter".into(), json!(app_lock_after)),
                ("blockedTags".into(), json!(tags)),
                ("downloadDirectory".into(), json!(dest_dir)),
            ];
            let prefs_for_disk = prefs.clone();
            let pin_for_disk = pin.clone();
            let root = app.data.join("park");
            let (app_ref, status, parent_weak) = (app.clone(), status.clone(), parent_weak.clone());
            win.set_sensitive(false);
            glib::spawn_future_local(async move {
                let result = gio::spawn_blocking(move || -> Result<(), &'static str> {
                    let raw = prefs_for_disk[0].1.as_str().unwrap_or("");
                    let address = if raw.is_empty() {
                        None
                    } else {
                        let full = if raw.contains("://") {
                            raw.to_owned()
                        } else {
                            format!("http://{raw}")
                        };
                        Some(
                            url::Url::parse(&full)
                                .map_err(|_| "代理地址格式无效，请填写主机:端口")?,
                        )
                    };
                    park_net::Transport::with_system_trust(address, Vec::new())
                        .map_err(|_| "代理地址格式无效，请填写主机:端口")?;
                    if let Some(dir) = prefs_for_disk
                        .iter()
                        .find(|(k, _)| k == "downloadDirectory")
                        .and_then(|(_, v)| v.as_str())
                        .filter(|dir| !dir.is_empty())
                    {
                        tempfile::NamedTempFile::new_in(dir).map_err(|_| "下载目录无效")?;
                    }
                    if !prefs_for_disk
                        .iter()
                        .all(|(key, v)| park_domain::settings::valid(key, v))
                    {
                        return Err("操作失败，请重试");
                    }
                    if app_lock_enabled {
                        if !pin_for_disk.is_empty() {
                            crate::app::save_lock_pin(&pin_for_disk)
                                .map_err(|_| "操作失败，请重试")?;
                        } else if !crate::app::has_lock_pin() {
                            return Err("应用锁需要设置 PIN");
                        }
                    } else {
                        crate::app::clear_lock_pin().map_err(|_| "操作失败，请重试")?;
                    }
                    let _gate = park_storage::recovery::gate(&root, true)
                        .map_err(|_| "操作失败，请重试")?;
                    park_storage::backup::set_preferences(&root, prefs_for_disk.into_iter())
                        .map_err(|_| "操作失败，请重试")?;
                    Ok(())
                })
                .await;
                win.set_sensitive(true);
                match result {
                    Ok(Ok(())) => {
                        app_ref.apply_preferences(prefs);
                        let msg = if needs_restart_note {
                            format!("{}（语言或代理改动将在下次启动生效）", app_ref.tr("已保存"))
                        } else {
                            app_ref.tr("已保存")
                        };
                        status.set_label(&msg);
                        if let Some(p) = parent_weak.upgrade() {
                            crate::ui::show_toast(&p, &msg);
                        }
                        win.close();
                    }
                    Ok(Err(err_key)) => {
                        status.set_label(&app_ref.tr(err_key));
                    }
                    Err(_) => {
                        status.set_label(&app_ref.tr("操作失败，请重试"));
                    }
                }
            });
        });
    }

    // --- Section 5: 备份与恢复 ---
    let backup_sec = section(&body, &app.tr("备份与恢复"));
    let credentials = gtk::CheckButton::with_label(&app.tr("站点登录与确认状态"));
    backup_sec.append(&credentials);
    let encrypt = gtk::CheckButton::with_label(&app.tr("密码加密"));
    encrypt.set_active(true);
    backup_sec.append(&encrypt);
    let password = gtk::PasswordEntry::new();
    let confirmation = gtk::PasswordEntry::new();
    stacked_row(
        &backup_sec,
        &app.tr("备份密码（本机或未加密备份留空）"),
        &password,
    );
    stacked_row(&backup_sec, &app.tr("确认备份密码"), &confirmation);
    let required = encrypt.clone();
    credentials.connect_toggled(move |check| {
        if check.is_active() {
            required.set_active(true);
        }
        required.set_sensitive(!check.is_active());
    });
    let backup_actions = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    for restore in [false, true] {
        let (encrypt, password, confirmation) =
            (encrypt.clone(), password.clone(), confirmation.clone());
        let key = if restore {
            "从此备份恢复"
        } else {
            "创建备份"
        };
        let button = gtk::Button::with_label(&app.tr(key));
        backup_actions.append(&button);
        let (app, win, status, credentials, parent_weak) = (
            app.clone(),
            win.downgrade(),
            status.clone(),
            credentials.clone(),
            parent.downgrade(),
        );
        button.connect_clicked(move |_| {
            let Some(win) = win.upgrade() else { return };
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
            let chooser = gtk::FileDialog::builder()
                .modal(true)
                .title(app.tr(key))
                .build();
            let (state, status, include, parent_weak) = (
                app.clone(),
                status.clone(),
                credentials.is_active(),
                parent_weak.clone(),
            );
            glib::spawn_future_local(async move {
                let file = if restore {
                    chooser.open_future(Some(&win)).await
                } else {
                    chooser.select_folder_future(Some(&win)).await
                };
                let Some(path) = file
                    .ok()
                    .and_then(|file| file.path())
                    .and_then(|p| p.into_os_string().into_string().ok())
                else {
                    return;
                };
                if restore {
                    let confirm = gtk::AlertDialog::builder()
                        .modal(true)
                        .message(state.tr("恢复备份？"))
                        .detail(state.tr("备份会与当前数据合并：收藏与进度保留合并规则，设置会被覆盖；如果包含登录与确认状态，也会替换对应站点的当前会话。"))
                        .buttons([state.tr("取消"), state.tr("从此备份恢复")])
                        .cancel_button(0)
                        .default_button(0)
                        .build();
                    if confirm.choose_future(Some(&win)).await != Ok(1) {
                        return;
                    }
                }
                let guard = win
                    .transient_for()
                    .and_then(|w| w.application())
                    .map(|a| a.hold());
                win.set_deletable(false);
                win.set_sensitive(false);
                let (store, browser, polyfills) = (
                    state.store.clone(),
                    state.browser.clone(),
                    state.polyfills.clone(),
                );
                let result = gio::spawn_blocking(move || {
                    let request = Request::new();
                    if restore {
                        store
                            .restore_backup(path, polyfills, Box::new(browser), secret, request)
                            .map_err(|_| ())?;
                    } else {
                        let stamp = glib::DateTime::now_local()
                            .and_then(|dt| dt.format("%Y%m%d_%H%M%S"))
                            .map_err(|_| ())?;
                        let scope = if include {
                            BackupScope::WithCredentials
                        } else {
                            BackupScope::Manual
                        };
                        store
                            .create_backup(
                                path,
                                stamp.into(),
                                scope,
                                true,
                                true,
                                true,
                                secret,
                                request,
                            )
                            .map_err(|_| ())?;
                    }
                    Result::<(), ()>::Ok(())
                })
                .await;
                drop(guard);
                win.set_deletable(true);
                win.set_sensitive(true);
                if matches!(result, Ok(Ok(()))) {
                    let msg = state.tr(if restore {
                        "恢复完成"
                    } else {
                        "备份已保存"
                    });
                    status.set_label(&msg);
                    if let Some(p) = parent_weak.upgrade() {
                        crate::ui::show_toast(&p, &msg);
                    }
                } else {
                    status.set_label(&state.tr("操作失败，请重试"));
                }
            });
        });
    }
    backup_sec.append(&backup_actions);

    // --- Section 6: 存储与诊断 ---
    let maintenance_sec = section(&body, &app.tr("存储空间"));
    storage(&maintenance_sec, &win, &app);
    crate::diagnostics::controls(&maintenance_sec, &win, &app, &status);

    // Restore theme if user closes settings without saving
    {
        let app_close = app.clone();
        win.connect_close_request(move |_| {
            crate::ui::theme::apply(app_close.pref_i64("themeMode").unwrap_or(0));
            glib::Propagation::Proceed
        });
    }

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
    status.set_xalign(0.);
    let refresh = gtk::Button::with_label(&app.tr("刷新"));
    refresh.set_halign(gtk::Align::Start);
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
    let clear_bar = gtk::Box::new(gtk::Orientation::Horizontal, 8);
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
        clear_bar.append(&btn);
    }
    content.append(&clear_bar);
    content.append(&status);
}
