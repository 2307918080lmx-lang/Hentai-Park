use super::*;
use park_ffi::{ComicFormat, DownloadTarget};
use std::{fs, path::Path};

fn control(label: &str, action: impl Fn() + 'static) -> gtk::Button {
    let button = gtk::Button::with_label(label);
    button.connect_clicked(move |_| action());
    button
}

pub(super) fn toolbar(body: &gtk::Box, window: &gtk::ApplicationWindow, app: &Rc<App>) {
    let line = gtk::Box::new(gtk::Orientation::Horizontal, 6);
    for resume in [false, true] {
        let (weak, a) = (window.downgrade(), app.clone());
        line.append(&control(
            &app.tr(if resume {
                "全部继续"
            } else {
                "全部暂停"
            }),
            move || {
                if let Some(window) = weak.upgrade() {
                    bulk(&window, a.clone(), resume);
                }
            },
        ));
    }
    let (weak, a) = (window.downgrade(), app.clone());
    line.append(&control(&app.tr("下载并发设置"), move || {
        if let Some(window) = weak.upgrade() {
            limits(&window, a.clone());
        }
    }));
    body.append(&line);
    let (weak, a) = (window.downgrade(), app.clone());
    let cleanup = control(&app.tr("删除已读章节的下载"), move || {
        let Some(window) = weak.upgrade() else { return };
        let app = a.clone();
        glib::spawn_future_local(async move {
            let confirm = gtk::AlertDialog::builder()
                .message(app.tr("删除已读章节的下载"))
                .detail(app.tr("已下载的文件也会一并删除。"))
                .buttons([app.tr("取消"), app.tr("删除")])
                .default_button(0)
                .cancel_button(0)
                .build();
            if confirm.choose_future(Some(&window)).await != Ok(1) {
                return;
            }
            let store = app.store.clone();
            let result = gio::spawn_blocking(move || store.delete_read_downloads()).await;
            notice(
                &window,
                &app,
                if matches!(result, Ok(Ok(_))) {
                    "完成"
                } else {
                    "操作失败，请重试"
                },
            );
        });
    });
    cleanup.set_halign(gtk::Align::Start);
    body.append(&cleanup);
}

fn bulk(window: &gtk::ApplicationWindow, app: Rc<App>, resume: bool) {
    let (store, weak) = (app.store.clone(), window.downgrade());
    glib::spawn_future_local(async move {
        let result = gio::spawn_blocking(move || {
            let rows = store.library_works()?;
            let many = rows
                .into_iter()
                .filter(|r| {
                    r.downloaded
                        && !r.invalid_download
                        && r.pending_deletion.is_none()
                        && if resume {
                            matches!(r.download_status, Some(2 | 4))
                        } else {
                            matches!(r.download_status, Some(0 | 1))
                        }
                })
                .map(|r| DownloadTarget {
                    source: r.source,
                    work: r.work_id,
                })
                .collect::<Vec<_>>();
            let targets = if many.is_empty() {
                Vec::new()
            } else {
                store.change_download_queue(many, resume)?
            };
            let mut games_changed = Vec::new();
            let mut failed = false;
            match games(&store) {
                Ok(rows) => {
                    for row in rows {
                        let Some(key) = game_key(&row) else {
                            continue;
                        };
                        let ready = matches!(row["status"].as_str(), Some("failed" | "paused"));
                        let active = matches!(row["status"].as_str(), Some("queued" | "running"));
                        if (resume && ready) || (!resume && active) {
                            if store
                                .change_game_download(
                                    key.to_vec(),
                                    if resume { "resume" } else { "pause" }.into(),
                                )
                                .is_ok()
                            {
                                games_changed.push(key);
                            } else {
                                failed = true;
                            }
                        }
                    }
                }
                Err(_) => failed = true,
            }
            Ok::<_, park_ffi::StorageError>((targets, games_changed, failed))
        })
        .await;
        let failed = match result {
            Ok(Ok((targets, games, failed))) => {
                if resume {
                    start_queue(&app)
                } else {
                    QUEUE.with_borrow_mut(|q| {
                        for target in targets {
                            if let Some(request) = q.running.get(&(target.source, target.work)) {
                                request.cancel();
                            }
                        }
                        for key in games {
                            q.resolved.remove(&key);
                            if let Some(request) = q.games.get(&key) {
                                request.cancel();
                            }
                        }
                    });
                }
                failed
            }
            _ => true,
        };
        if let Some(w) = weak.upgrade().filter(|_| failed) {
            notice(&w, &app, "操作失败，请重试");
        }
    });
}

fn limits(parent: &gtk::ApplicationWindow, app: Rc<App>) {
    let window = child(parent, &app.tr("下载并发设置"), 460, 300);
    let body = gtk::Box::new(gtk::Orientation::Vertical, 8);
    let mut fields = Vec::new();
    for (key, title, default) in [
        ("downloadSiteConcurrency", "同时下载站点数", 3),
        ("downloadTaskConcurrency", "每站同时下载作品数", 1),
        ("downloadConcurrency", "每个下载任务的并发页数", 3),
    ] {
        let line = gtk::Box::new(gtk::Orientation::Horizontal, 6);
        let name = gtk::Label::new(Some(&app.tr(title)));
        name.set_hexpand(true);
        name.set_xalign(0.);
        line.append(&name);
        let field = gtk::SpinButton::with_range(1., 8., 1.);
        field.set_tooltip_text(Some(&app.tr(title)));
        line.append(&field);
        body.append(&line);
        fields.push((key, field, default));
    }
    body.append(&gtk::Label::builder().label(app.tr("站点与作品并发适用于漫画、视频、小说和游戏直链。并发页数仅用于漫画图片。调低上限不会中断正在下载的任务。")).wrap(true).build());
    let save = gtk::Button::with_label(&app.tr("保存"));
    body.append(&save);
    body.set_sensitive(false);
    window.set_child(Some(&body));
    let data = app.data.clone();
    let weak = window.downgrade();
    window.present();
    glib::spawn_future_local(async move {
        let cfg = gio::spawn_blocking(move || settings(&data))
            .await
            .unwrap_or_default();
        for (key, field, default) in &fields {
            field.set_value(cfg[*key].as_u64().unwrap_or(*default).clamp(1, 8) as f64);
        }
        body.set_sensitive(true);
        save.connect_clicked(move |_| {
            let Some(window) = weak.upgrade() else { return };
            window.set_sensitive(false);
            let app = app.clone();
            let dir = app.data.join("park");
            let values = fields
                .iter()
                .map(|(key, field, _)| ((*key).to_owned(), Value::from(field.value_as_int())))
                .collect::<Vec<_>>();
            glib::spawn_future_local(async move {
                let result = gio::spawn_blocking(move || {
                    let _gate = park_storage::recovery::gate(&dir, true).map_err(|_| ())?;
                    park_storage::backup::set_preferences(&dir, values.into_iter()).map_err(|_| ())
                })
                .await;
                if matches!(result, Ok(Ok(()))) {
                    start_queue(&app);
                    window.close();
                } else {
                    window.set_sensitive(true);
                    notice(&window, &app, "操作失败，请重试");
                }
            });
        });
    });
}

pub(super) fn game_row(
    list: &gtk::Box,
    window: &gtk::ApplicationWindow,
    app: &Rc<App>,
    row: &Value,
) {
    let Some(ids) = game_key(row) else {
        return;
    };
    let status = row["status"].as_str().unwrap_or_default();
    let panel = gtk::Box::new(gtk::Orientation::Vertical, 4);
    let title = gtk::Label::new(Some(row["item"]["title"].as_str().unwrap_or_default()));
    title.set_wrap(true);
    title.add_css_class("heading");
    panel.append(&title);
    let label = match status {
        "done" => "下载完成",
        "running" => "下载中",
        "paused" => "已暂停",
        "queued" => "等待中",
        _ => "下载失败",
    };
    let info = format!(
        "{} · {} · {}",
        row["filename"].as_str().unwrap_or(""),
        app.tr(label),
        glib::format_size(row["bytes"].as_u64().unwrap_or(0))
    );
    panel.append(&gtk::Label::builder().wrap(true).label(info).build());
    if status == "done" {
        panel.append(&export_button(window, app, Export::Game(ids.clone())));
        for (field, title) in [
            ("extractionCode", "提取码"),
            ("archivePassword", "解压密码"),
        ] {
            if let Some(v) = row[field].as_str().filter(|t| !t.is_empty()) {
                panel.append(
                    &gtk::Label::builder()
                        .selectable(true)
                        .label(format!("{} · {v}", app.tr(title)))
                        .build(),
                );
            }
        }
    }
    for (action, label) in [
        ("pause", "暂停下载"),
        ("resume", "继续下载"),
        ("remove", "移除任务（保留文件）"),
    ] {
        let active = matches!(status, "queued" | "running");
        if (action == "pause") != active || action == "resume" && status == "done" {
            continue;
        }
        let (weak, app, ids) = (window.downgrade(), app.clone(), ids.clone());
        panel.append(&control(&app.clone().tr(label), move || {
            let Some(window) = weak.upgrade() else { return };
            let (app, ids) = (app.clone(), ids.clone());
            glib::spawn_future_local(async move {
                if action == "remove" {
                    let dlg = gtk::AlertDialog::builder()
                        .message(app.tr(label))
                        .buttons([app.tr("取消"), app.tr("确定")])
                        .default_button(0)
                        .cancel_button(0)
                        .build();
                    if dlg.choose_future(Some(&window)).await != Ok(1) {
                        return;
                    }
                }
                let (store, keys) = (app.store.clone(), ids.to_vec());
                let result =
                    gio::spawn_blocking(move || store.change_game_download(keys, action.into()))
                        .await;
                if matches!(result, Ok(Ok(()))) {
                    QUEUE.with_borrow_mut(|q| {
                        q.resolved.remove(&ids);
                        if action != "resume" {
                            if let Some(r) = q.games.get(&ids) {
                                r.cancel();
                            }
                        }
                    });
                    start_queue(&app);
                } else {
                    notice(&window, &app, "操作失败，请重试");
                }
            });
        }));
    }
    list.append(&panel);
    list.append(&gtk::Separator::new(gtk::Orientation::Horizontal));
}

#[derive(Clone)]
pub(super) enum Export {
    Game(Game),
    Comic(String, String, bool),
    Video(ChapterKey),
}

pub(super) fn export_button(
    window: &gtk::ApplicationWindow,
    app: &Rc<App>,
    kind: Export,
) -> gtk::Button {
    let title = app.tr(match &kind {
        Export::Game(_) => "导出游戏文件",
        Export::Comic(_, _, false) => "导出为 CBZ",
        Export::Comic(_, _, true) => "导出为 PDF",
        Export::Video(_) => "导出视频文件",
    });
    let (weak, app) = (window.downgrade(), app.clone());
    control(&title.clone(), move || {
        let Some(window) = weak.upgrade() else { return };
        let (app, title, kind) = (app.clone(), title.clone(), kind.clone());
        glib::spawn_future_local(async move {
            let dialog = gtk::FileDialog::builder().title(&title).modal(true).build();
            let Some(path) = dialog
                .select_folder_future(Some(&window))
                .await
                .ok()
                .and_then(|f| f.path())
            else {
                return;
            };
            let Some(dir) = path.to_str().map(str::to_owned) else {
                notice(&window, &app, "无法保存到所选目录");
                return;
            };
            let (store, cache, locale) = (
                app.store.clone(),
                app.cache.to_string_lossy().into_owned(),
                app.locale(),
            );
            let pages = app
                .pref("pdfPagesPerFile")
                .as_i64()
                .unwrap_or(0)
                .clamp(0, 5000) as i32;
            let job = child(&window, &title, 280, 100);
            let body = gtk::Box::new(gtk::Orientation::Vertical, 6);
            body.append(&gtk::Label::new(Some(&app.tr("正在导出…"))));
            let stop = job.downgrade();
            body.append(&control(&app.tr("取消"), move || {
                if let Some(w) = stop.upgrade() {
                    w.close();
                }
            }));
            job.set_child(Some(&body));
            let request = Request::new();
            let cancel = request.clone();
            let stopped = Arc::new(std::sync::atomic::AtomicBool::new(false));
            let flag = stopped.clone();
            job.connect_unrealize(move |_| {
                flag.store(true, std::sync::atomic::Ordering::Release);
                cancel.cancel();
            });
            job.present();
            let hold = gio::Application::default().map(|a| a.hold());
            let result = gio::spawn_blocking(move || match kind {
                Export::Game(ids) => save_game(&store, ids, &path, &stopped),
                Export::Video(key) => store.export_video_episode(key, dir, request).is_ok(),
                Export::Comic(site, work, pdf) => store
                    .export_comic(
                        site,
                        work,
                        if pdf {
                            ComicFormat::Pdf
                        } else {
                            ComicFormat::Cbz
                        },
                        pages,
                        dir,
                        cache,
                        locale,
                        request,
                    )
                    .is_ok(),
            })
            .await;
            drop(hold);
            if job.is_visible() {
                job.close();
                notice(
                    &window,
                    &app,
                    if matches!(result, Ok(true)) {
                        "已导出"
                    } else {
                        "导出失败，请重试"
                    },
                );
            }
        });
    })
}

fn save_game(
    store: &ProgressStore,
    ids: Game,
    dir: &Path,
    stopped: &std::sync::atomic::AtomicBool,
) -> bool {
    use std::io::{Read, Write};
    let Ok(rows) = games(store) else { return false };
    let Some(row) = rows
        .iter()
        .find(|r| game_key(r).as_ref() == Some(&ids) && r["status"] == "done")
    else {
        return false;
    };
    let Some(path) = row["file"].as_str().map(Path::new) else {
        return false;
    };
    let Some(name) = path.file_name() else {
        return false;
    };
    let (Ok(mut input), Ok(mut tmp)) = (fs::File::open(path), tempfile::NamedTempFile::new_in(dir))
    else {
        return false;
    };
    let mut buf = [0u8; 65536];
    while !stopped.load(std::sync::atomic::Ordering::Acquire) {
        match input.read(&mut buf) {
            Ok(0) => {
                return tmp.as_file().sync_all().is_ok()
                    && tmp.persist_noclobber(dir.join(name)).is_ok()
            }
            Ok(n) if tmp.write_all(&buf[..n]).is_ok() => (),
            _ => return false,
        }
    }
    false
}
