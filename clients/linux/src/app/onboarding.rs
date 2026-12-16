use super::{enter, App};
use gtk::{gio, glib, prelude::*};
use serde_json::json;
use std::rc::Rc;

fn category_name(id: &str) -> &str {
    match id {
        "feed" => "吃瓜",
        "gallery" => "三次元美图",
        "illustration" => "二次元美图",
        "doujin" => "本子",
        "anime" => "里番",
        "jav" => "JAV",
        "adult" => "成人视频",
        "shortvideo" => "短视频",
        "aiDrama" => "AI短剧",
        "recording" => "录播",
        "live" => "直播",
        "asmr" => "音声",
        "novel" => "小说",
        "tavern" => "酒馆",
        "onlineGame" => "在线游戏",
        "game" => "游戏资源",
        "other" => "创作社区",
        _ => id,
    }
}

fn label(text: &str) -> gtk::Label {
    gtk::Label::builder()
        .label(text)
        .wrap(true)
        .xalign(0.0)
        .build()
}

fn option(text: &str, active: bool) -> gtk::CheckButton {
    let button = gtk::CheckButton::builder().active(active).build();
    button.set_child(Some(&label(text)));
    button.set_tooltip_text(Some(text));
    button
}

fn page(title: &str) -> gtk::Box {
    let body = gtk::Box::new(gtk::Orientation::Vertical, 16);
    body.set_margin_top(20);
    body.set_margin_bottom(20);
    let heading = label(title);
    heading.add_css_class("title-1");
    body.append(&heading);
    body
}

pub(super) fn show(application: gtk::Application, window: gtk::ApplicationWindow, app: Rc<App>) {
    crate::ui::theme::install(app.pref_i64("themeMode").unwrap_or(0));
    if app.locale() == "ar" {
        gtk::Widget::set_default_direction(gtk::TextDirection::Rtl);
    }
    window.set_default_size(660, 490);
    let root = gtk::Box::new(gtk::Orientation::Vertical, 12);
    root.add_css_class("park-onboarding");
    root.set_margin_start(24);
    root.set_margin_end(24);
    root.set_margin_top(20);
    root.set_margin_bottom(20);
    let progress = gtk::ProgressBar::new();
    progress.set_show_text(true);
    root.append(&progress);
    let stack = gtk::Stack::builder().vhomogeneous(false).build();
    let scroll = gtk::ScrolledWindow::builder()
        .child(&stack)
        .vexpand(true)
        .hscrollbar_policy(gtk::PolicyType::Never)
        .build();
    root.append(&scroll);
    let error = label("");
    error.add_css_class("error");
    error.set_visible(false);
    root.append(&error);
    root.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
    let actions = gtk::Box::new(gtk::Orientation::Horizontal, 8);
    root.append(&actions);
    let exit = gtk::Button::with_label(&app.tr("退出"));
    let back = gtk::Button::with_label(&app.tr("返回"));
    let skip = gtk::Button::with_label(&app.tr("跳过"));
    let next = gtk::Button::new();
    next.add_css_class("suggested-action");
    actions.append(&exit);
    actions.append(&back);
    let space = gtk::Box::new(gtk::Orientation::Horizontal, 0);
    space.set_hexpand(true);
    actions.append(&space);
    actions.append(&skip);
    actions.append(&next);

    let age = page("HentaiPark");
    age.set_valign(gtk::Align::Center);
    age.append(&label(&app.tr("这里的内容来自第三方站点，可能包含成人内容。继续前请确认：你已年满 18 周岁（或所在地区的法定成年年龄），并且在你所在的地区浏览此类内容是合法的。")));
    age.append(&label(
        &app.tr("应用本身不存放内容，作品都来自你启用的站点。"),
    ));
    stack.add_named(&age, Some("age"));

    let privacy = page(&app.tr("隐私偏好"));
    privacy.set_valign(gtk::Align::Center);
    let blur = option(
        &app.tr("在列表与预览中模糊所有封面"),
        app.pref_bool("blurCovers"),
    );
    let secure = option(&app.tr("失去焦点时隐藏内容"), app.pref_bool("secureScreen"));
    let existing_lock = app.pref_bool("appLock") && super::has_lock_pin();
    let lock = option(&app.tr("应用锁"), app.pref_bool("appLock"));
    // A restored profile can still require age confirmation. Keep its lock intact.
    lock.set_sensitive(!existing_lock);
    privacy.append(&blur);
    privacy.append(&secure);
    privacy.append(&lock);
    let pin = gtk::PasswordEntry::new();
    let confirm = gtk::PasswordEntry::new();
    pin.set_placeholder_text(Some(&app.tr("应用锁 PIN")));
    confirm.set_placeholder_text(Some(&app.tr("确认应用锁 PIN")));
    for entry in [&pin, &confirm] {
        privacy.append(entry);
        if existing_lock {
            entry.set_visible(false);
        } else {
            lock.bind_property("active", entry, "visible")
                .sync_create()
                .build();
        }
    }
    stack.add_named(&privacy, Some("privacy"));

    let interests = page(&app.tr("感兴趣的分类"));
    interests.append(&label(
        &app.tr("发现页会为这些分类放上书架。所有分类仍可在发现页顶部切换。"),
    ));
    let tools = gtk::Box::new(gtk::Orientation::Horizontal, 12);
    let all = gtk::Button::new();
    let count = label("");
    count.set_hexpand(true);
    tools.append(&all);
    tools.append(&count);
    interests.append(&tools);
    let flow = gtk::FlowBox::builder()
        .selection_mode(gtk::SelectionMode::None)
        .homogeneous(true)
        .min_children_per_line(1)
        .max_children_per_line(3)
        .row_spacing(6)
        .column_spacing(8)
        .build();
    let order = serde_json::from_value(app.pref("domainOrder")).unwrap_or_default();
    let domains = park_ffi::discovery_domains(order, "all".into(), "all".into());
    let saved = app.pref("homeCategories");
    let choices: Vec<_> = domains
        .iter()
        .map(|id| {
            let selected = saved
                .as_array()
                .is_none_or(|ids| ids.is_empty() || ids.contains(&json!(id)));
            let choice = option(&app.tr(category_name(id)), selected);
            flow.insert(&choice, -1);
            choice
        })
        .collect();
    interests.append(&flow);
    stack.add_named(&interests, Some("interests"));

    let update = {
        let (app, all, next) = (app.clone(), all.downgrade(), next.downgrade());
        let choices: Vec<_> = choices.iter().map(|c| c.downgrade()).collect();
        move || {
            let selected = choices
                .iter()
                .filter(|c| c.upgrade().is_some_and(|b| b.is_active()))
                .count();
            count.set_label(
                &app.tr("已选 {count}")
                    .replace("{count}", &selected.to_string()),
            );
            if let Some(button) = all.upgrade() {
                button.set_label(&app.tr(if selected == choices.len() {
                    "取消全选"
                } else {
                    "全选"
                }));
            }
            if let Some(button) = next.upgrade() {
                button.set_sensitive(selected > 0);
            }
        }
    };
    for choice in &choices {
        let update = update.clone();
        choice.connect_toggled(move |_| update());
    }
    let options = choices.clone();
    all.connect_clicked(move |_| {
        let active = !options.iter().all(|b| b.is_active());
        for choice in &options {
            choice.set_active(active);
        }
    });

    let navigate = {
        let (stack, exit) = (stack.clone(), exit.clone());
        let (app, next, error) = (app.clone(), next.downgrade(), error.clone());
        let (back, skip) = (back.downgrade(), skip.downgrade());
        move |stage: u8| {
            let (Some(next), Some(back), Some(skip)) =
                (next.upgrade(), back.upgrade(), skip.upgrade())
            else {
                return;
            };
            let (name, action) = match stage {
                1 => ("age", "我已成年，继续"),
                2 => ("privacy", "下一步"),
                _ => ("interests", "开始使用"),
            };
            error.set_visible(false);
            progress.set_fraction(f64::from(stage) / 3.0);
            progress.set_text(Some(
                &app.tr("第 {value0} 步，共 {value1} 步")
                    .replace("{value0}", &stage.to_string())
                    .replace("{value1}", "3"),
            ));
            stack.set_visible_child_name(name);
            scroll.vadjustment().set_value(0.0);
            exit.set_visible(stage == 1);
            back.set_visible(stage == 3);
            skip.set_visible(stage == 3);
            next.set_label(&app.tr(action));
            if stage == 3 {
                update();
                all.grab_focus();
            } else {
                next.set_sensitive(true);
            }
        }
    };
    let weak = window.downgrade();
    exit.connect_clicked(move |_| {
        if let Some(win) = weak.upgrade() {
            win.close();
        }
    });
    let previous = navigate.clone();
    back.connect_clicked(move |_| previous(2));
    let save = {
        let blur = blur.clone();
        let (win, app, error, lock, pin) = (
            window.downgrade(),
            app.clone(),
            error.clone(),
            lock.clone(),
            pin.clone(),
        );
        move |skip: bool| {
            let Some(window) = win.upgrade() else { return };
            if !window.is_sensitive() {
                return;
            }
            let selected: Vec<_> = domains
                .iter()
                .zip(&choices)
                .filter(|(_, b)| b.is_active())
                .map(|(id, _)| id.clone())
                .collect();
            if !skip && selected.is_empty() {
                return;
            }
            let categories = if skip || selected.len() == domains.len() {
                vec![]
            } else {
                selected
            };
            let preferences = vec![
                ("adultConfirmed".into(), json!(true)),
                ("onboarded".into(), json!(true)),
                ("homeCategories".into(), json!(categories)),
                ("blurCovers".into(), json!(blur.is_active())),
                ("secureScreen".into(), json!(secure.is_active())),
                ("appLock".into(), json!(lock.is_active())),
            ];
            let new_pin =
                (lock.is_active() && !existing_lock).then(|| pin.text().trim().to_owned());
            let (app, application, error) = (app.clone(), application.clone(), error.clone());
            window.set_sensitive(false);
            glib::spawn_future_local(async move {
                let root = app.data.join("park");
                let disk = preferences.clone();
                let saved = gio::spawn_blocking(move || -> Result<(), ()> {
                    let _gate = park_storage::recovery::gate(&root, true).map_err(|_| ())?;
                    if let Some(pin) = new_pin {
                        super::save_lock_pin(&pin).map_err(|_| ())?;
                    }
                    park_storage::backup::set_preferences(&root, disk.into_iter()).map_err(|_| ())
                })
                .await;
                if !window.is_visible() {
                    return;
                }
                window.set_sensitive(true);
                if matches!(saved, Ok(Ok(()))) {
                    app.apply_preferences(preferences);
                    enter(&application, &window, app);
                } else {
                    error.set_label(&app.tr("保存失败，请重试"));
                    error.set_visible(true);
                }
            });
        }
    };
    let skip_save = save.clone();
    skip.connect_clicked(move |_| skip_save(true));
    window.set_child(Some(&root));
    navigate(1);
    next.connect_clicked(move |_| match stack.visible_child_name().as_deref() {
        Some("age") => {
            navigate(2);
            blur.grab_focus();
        }
        Some("privacy") => {
            if !existing_lock && lock.is_active() && pin.text().trim().is_empty() {
                error.set_label(&app.tr("应用锁需要设置 PIN"));
                error.set_visible(true);
                pin.grab_focus();
            } else if lock.is_active() && pin.text().trim() != confirm.text().trim() {
                error.set_label(&app.tr("两次输入的密码不一致"));
                error.set_visible(true);
                confirm.grab_focus();
            } else {
                navigate(3);
            }
        }
        Some("interests") => save(false),
        _ => {}
    });
}
