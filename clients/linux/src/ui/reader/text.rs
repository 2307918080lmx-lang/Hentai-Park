use super::*;
use std::{cell::RefCell, process::Child, process::Command, time::Duration};
mod tools;
mod viewport;

pub(super) fn open(
    parent: &gtk::ApplicationWindow,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
) {
    let window = reader_window(parent, &title, app.pref_bool("novelKeepScreenOn"));
    let content = column(6);
    window.set_child(Some(&content));
    let scope = Scope::default();
    let cancel = scope.clone();
    window.connect_unrealize(move |_| cancel.cancel());
    load(&scope, content, app, key, title, offline, None);
    window.present();
}

fn load(
    scope: &Scope,
    content: gtk::Box,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    offline: bool,
    jump: Option<i64>,
) {
    loading(&content, &app);
    let (store, service, identity) = (app.store.clone(), app.service.clone(), key.clone());
    let retry = scope.clone();
    let locale = app.locale();
    let engine = app
        .pref("translateEngine")
        .as_str()
        .unwrap_or("google")
        .to_owned();
    scope.run(
        move |r| {
            let doc = match store.offline_novel(identity.clone(), locale.clone(), engine.clone()) {
                Ok(doc) => doc,
                Err(StorageError::UnavailableDownload) if !offline => service
                    .novel_chapter(store.clone(), identity.clone(), locale, engine, r)
                    .map_err(source_error)?,
                Err(_) => return Err("加载失败"),
            };
            let progress = store
                .read(identity)
                .map_err(|_| "加载失败")?
                .map(|p| p.page_index)
                .unwrap_or(0);
            // GTK offsets count Unicode scalar values. Shared bookmarks and progress count UTF-16 units.
            let mut offsets = Vec::with_capacity(doc.text.chars().count() + 1);
            offsets.push(0i64);
            for c in doc.text.chars() {
                offsets.push(offsets.last().copied().unwrap() + c.len_utf16() as i64);
            }
            Ok((doc, offsets, progress))
        },
        move |result| {
            clear(&content);
            let (doc, offsets, progress) = match result {
                Ok(v) => v,
                Err(e) => {
                    let c = content.clone();
                    failure(&content, &app.clone(), e, move || {
                        load(
                            &retry,
                            c.clone(),
                            app.clone(),
                            key.clone(),
                            title.clone(),
                            offline,
                            jump,
                        )
                    });
                    return;
                }
            };
            let view = gtk::TextView::builder()
                .editable(false)
                .cursor_visible(false)
                .wrap_mode(gtk::WrapMode::WordChar)
                .left_margin(20)
                .right_margin(20)
                .top_margin(16)
                .bottom_margin(20)
                .pixels_below_lines(6)
                .build();
            let title = if doc.title.trim().is_empty() {
                title
            } else {
                doc.title.clone()
            };
            if let Some(w) = content
                .root()
                .and_then(|r| r.downcast::<gtk::Window>().ok())
            {
                w.set_title(Some(&title));
            }
            view.buffer().set_text(&doc.text);
            let scroll = gtk::ScrolledWindow::builder()
                .child(&view)
                .vexpand(true)
                .build();
            let bar = row(6);
            margins(&bar, 6);
            content.append(&bar);
            content.append(&scroll);
            let size = gtk::SpinButton::with_range(12., 42., 1.);
            size.set_value(
                app.pref("novelFontSize")
                    .as_f64()
                    .unwrap_or(18.)
                    .clamp(12., 42.),
            );
            size.set_tooltip_text(Some(&app.tr("字号")));
            bar.append(&size);
            let themes = [
                ("system", "跟随系统"),
                ("paper", "纸张"),
                ("white", "白色"),
                ("green", "护眼绿"),
                ("dark", "夜间"),
            ];
            let selector = gtk::DropDown::from_strings(
                &themes
                    .iter()
                    .map(|(_, s)| app.tr(s))
                    .collect::<Vec<_>>()
                    .iter()
                    .map(String::as_str)
                    .collect::<Vec<_>>(),
            );
            selector.set_selected(
                themes
                    .iter()
                    .position(|(id, _)| app.pref("novelTheme").as_str() == Some(*id))
                    .unwrap_or(0) as u32,
            );
            bar.append(&selector);
            let speech: Rc<RefCell<Option<Child>>> = Rc::new(RefCell::new(None));
            let speak = gtk::Button::with_label(&app.tr("朗读"));
            speak.set_tooltip_text(Some(&app.tr("系统朗读")));
            bar.append(&speak);
            {
                let speech = speech.clone();
                let text = doc.text.clone();
                let app = app.clone();
                speak.connect_clicked(move |button| {
                    if let Some(mut child) = speech.borrow_mut().take() {
                        let _ = child.kill();
                        let _ = child.wait();
                        button.set_label(&app.tr("朗读"));
                        return;
                    }
                    let spawn = |program: &str| Command::new(program).arg(&text).spawn().ok();
                    let child = spawn("spd-say").or_else(|| spawn("espeak-ng"));
                    if let Some(child) = child {
                        *speech.borrow_mut() = Some(child);
                        button.set_label(&app.tr("停止朗读"));
                    } else {
                        button.set_label(&app.tr("系统朗读不可用"));
                    }
                });
            }
            {
                let speech = speech.clone();
                content.connect_unrealize(move |_| {
                    if let Some(mut child) = speech.borrow_mut().take() {
                        let _ = child.kill();
                        let _ = child.wait();
                    }
                });
            }
            let offsets = Rc::new(offsets);
            let chapter = key.clone();
            let host = content.downgrade();
            let app_for_jump = app.clone();
            let switch: Rc<dyn Fn(String, i64)> = Rc::new(move |id, offset| {
                if let Some(host) = host.upgrade() {
                    let target = ChapterKey {
                        chapter_id: id.clone(),
                        ..chapter.clone()
                    };
                    retry.cancel();
                    load(
                        &retry,
                        host,
                        app_for_jump.clone(),
                        target,
                        id,
                        offline,
                        Some(offset),
                    );
                }
            });
            let preview = label("");
            preview.set_selectable(true);
            let panel = gtk::ScrolledWindow::builder()
                .height_request(120)
                .child(&preview)
                .visible(false)
                .build();
            content.append(&panel);
            tools::add(
                &bar,
                &view,
                app.clone(),
                key.clone(),
                offsets.clone(),
                doc,
                switch,
                preview,
                panel,
            );
            let css = gtk::CssProvider::new();
            view.style_context()
                .add_provider(&css, gtk::STYLE_PROVIDER_PRIORITY_APPLICATION);
            let apply = Rc::new(move |size: f64, style: &str| {
                let colors = match style {
                    "paper" => "background-color:#f6eedb;color:#302a22;",
                    "white" => "background-color:white;color:#1c1c1c;",
                    "green" => "background-color:#d9e7d0;color:#203122;",
                    "dark" => "background-color:#242426;color:#e5e1d9;",
                    _ => "",
                };
                css.load_from_data(&format!(
                    "textview, textview text {{font-size:{size}px;{colors}}}"
                ));
            });
            apply(size.value(), themes[selector.selected() as usize].0);
            let st = app.store.clone();
            let change = apply.clone();
            let choice = selector.downgrade();
            size.connect_value_changed(move |spin| {
                if let Some(choice) = choice.upgrade() {
                    change(spin.value(), themes[choice.selected() as usize].0);
                }
                let st = st.clone();
                let value = spin.value();
                gio::spawn_blocking(move || {
                    st.save_preference("novelFontSize".into(), value.to_string())
                });
            });
            let st = app.store.clone();
            let fontsize = size.downgrade();
            selector.connect_selected_notify(move |widget| {
                let theme = themes[widget.selected() as usize].0;
                if let Some(fontsize) = fontsize.upgrade() {
                    apply(fontsize.value(), theme);
                }
                let st = st.clone();
                gio::spawn_blocking(move || {
                    st.save_preference("novelTheme".into(), json!(theme).to_string())
                });
            });
            let adjust = scroll.vadjustment();
            let weak = view.downgrade();
            let status = column(4);
            content.append(&status);
            let max = *offsets.last().unwrap_or(&0);
            let mut restored = false;
            let mut previous = -1;
            glib::timeout_add_local(Duration::from_millis(220), move || {
                let Some(view) = weak.upgrade().filter(|w| w.is_mapped()) else {
                    return glib::ControlFlow::Break;
                };
                if !restored {
                    let start = offsets
                        .partition_point(|&p| p <= jump.unwrap_or(progress))
                        .saturating_sub(1) as i32;
                    let mut iter = view.buffer().iter_at_offset(start);
                    view.scroll_to_iter(&mut iter, 0., true, 0., 0.);
                    restored = true;
                    return glib::ControlFlow::Continue;
                }
                let rect = view.visible_rect();
                let pos = if adjust.value() > 0.
                    && adjust.value() + adjust.page_size() >= adjust.upper() - 1.
                {
                    max
                } else {
                    let (first_line, _) = view.line_at_y(rect.y());
                    offsets
                        .get(first_line.offset() as usize)
                        .copied()
                        .unwrap_or(0)
                };
                if previous != pos {
                    previous = pos;
                    save_position(&app, &key, &title, pos, max + 1, &status);
                }
                glib::ControlFlow::Continue
            });
        },
    );
}
