use super::*;
use std::{
    fs,
    io::{Read, Write},
    path::Path,
    sync::atomic::{AtomicBool, Ordering},
};
use zip::write::SimpleFileOptions;

// Stage image folders in the existing CBZ importer. A stable order and ZIP timestamps
// give the same source files the same work identity on subsequent imports.
fn archive_folder(
    dir: &Path,
    cache: &Path,
    stopped: &AtomicBool,
) -> UiResult<tempfile::NamedTempFile> {
    let mut files = Vec::new();
    for entry in fs::read_dir(dir).map_err(|_| "无法读取文件，请重试")? {
        let entry = entry.map_err(|_| "无法读取文件，请重试")?;
        if !entry
            .file_type()
            .map_err(|_| "无法读取文件，请重试")?
            .is_file()
        {
            continue;
        }
        let path = entry.path();
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        let extension = path
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("")
            .to_lowercase();
        if name.eq_ignore_ascii_case("ComicInfo.xml")
            || matches!(
                extension.as_str(),
                "jpg" | "jpeg" | "webp" | "png" | "gif" | "bmp" | "avif"
            )
        {
            files.push((name.to_owned(), path));
        }
    }
    files.sort_by(|a, b| a.0.cmp(&b.0));
    if files.is_empty() {
        return Err("暂无内容");
    }
    let mut archive = tempfile::NamedTempFile::new_in(cache).map_err(|_| "操作失败，请重试")?;
    let mut writer = zip::ZipWriter::new(archive.as_file_mut());
    let options = SimpleFileOptions::default()
        .compression_method(zip::CompressionMethod::Stored)
        .last_modified_time(zip::DateTime::default());
    let mut buf = [0u8; 65536];
    for (name, path) in files {
        writer
            .start_file(name, options)
            .map_err(|_| "操作失败，请重试")?;
        let mut file = fs::File::open(path).map_err(|_| "无法读取文件，请重试")?;
        loop {
            if stopped.load(Ordering::Relaxed) {
                return Err("取消");
            }
            let n = file.read(&mut buf).map_err(|_| "无法读取文件，请重试")?;
            if n == 0 {
                break;
            }
            writer
                .write_all(&buf[..n])
                .map_err(|_| "操作失败，请重试")?;
        }
    }
    writer.finish().map_err(|_| "操作失败，请重试")?;
    Ok(archive)
}

pub(super) fn controls(shell: Rc<Shell>, page: Page) {
    let line = row(6);
    let status = label("");
    for folder in [false, true] {
        let key = if folder {
            "添加文件夹"
        } else {
            "导入本地漫画"
        };
        let (s, p, msg) = (shell.clone(), page.clone(), status.clone());
        line.append(&button(&shell.tr(key), move || {
            let dlg = gtk::FileDialog::builder()
                .title(s.tr(key))
                .modal(true)
                .build();
            let (s, p, msg) = (s.clone(), p.clone(), msg.clone());
            let token = p.scope.token();
            glib::spawn_future_local(async move {
                let file = if folder {
                    dlg.select_folder_future(Some(&s.window)).await
                } else {
                    dlg.open_future(Some(&s.window)).await
                };
                let Some(path) = file.ok().and_then(|file| file.path()) else {
                    return;
                };
                if !p.scope.current(&token) {
                    return;
                }
                let Some(name) = path.file_name().and_then(|n| n.to_str()).map(str::to_owned)
                else {
                    return;
                };
                let stopped = Arc::new(AtomicBool::new(false));
                let signal = stopped.clone();
                let handler = p
                    .body
                    .connect_unmap(move |_| signal.store(true, Ordering::Relaxed));
                let dir = s
                    .app
                    .pref("downloadDirectory")
                    .as_str()
                    .filter(|v| !v.is_empty())
                    .map(std::path::PathBuf::from)
                    .unwrap_or_else(|| s.app.data.join("downloads"));
                let (store, cache, chapter) =
                    (s.app.store.clone(), s.app.cache.clone(), s.tr("章节"));
                msg.set_text(&s.tr("加载中…"));
                let result = gio::spawn_blocking({
                    let r = token.clone();
                    move || {
                        let archive = if folder {
                            Some(archive_folder(&path, &cache, &stopped)?)
                        } else {
                            None
                        };
                        let source = archive.as_ref().map(|f| f.path()).unwrap_or(&path);
                        let name = if folder { format!("{name}.cbz") } else { name };
                        store
                            .import_comic(
                                source.to_str().ok_or("无法读取文件，请重试")?.into(),
                                name,
                                dir.to_str().ok_or("操作失败，请重试")?.into(),
                                chapter,
                                r,
                            )
                            .map_err(|_| "操作失败，请重试")
                    }
                })
                .await;
                p.body.disconnect(handler);
                if p.scope.current(&token) {
                    msg.set_text(&s.tr(match result {
                        Ok(Ok(_)) => "完成",
                        Ok(Err(e)) => e,
                        Err(_) => "操作失败，请重试",
                    }));
                }
            });
        }));
    }
    let (s, p) = (shell.clone(), page.clone());
    line.append(&button(&shell.tr("导出"), move || {
        export(s.clone(), p.clone())
    }));
    page.body.append(&line);
    page.body.append(&status);
}

fn export(shell: Rc<Shell>, _: Page) {
    let page = shell.page(&shell.tr("导出"), false);
    let store = shell.app.store.clone();
    page.scope.clone().run(
        move |_| store.library_works().map_err(|_| "加载失败"),
        move |result| {
            let works = match result {
                Ok(list) => list,
                Err(e) => {
                    page.body.append(&label(&shell.tr(e)));
                    return;
                }
            };
            let mut count = 0;
            for work in works
                .into_iter()
                .filter(|w| w.downloaded && w.media == "comic")
            {
                count += 1;
                let (s, p) = (shell.clone(), page.clone());
                let title = work.title.clone();
                page.body
                    .append(&button(&format!("{title} · CBZ"), move || {
                        let (s, p, source, id) = (
                            s.clone(),
                            p.clone(),
                            work.source.clone(),
                            work.work_id.clone(),
                        );
                        let token = p.scope.token();
                        glib::spawn_future_local(async move {
                            let dir = gtk::FileDialog::builder()
                                .title(s.tr("导出"))
                                .build()
                                .select_folder_future(Some(&s.window))
                                .await;
                            let Some(dir) = dir.ok().and_then(|v| v.path()) else {
                                return;
                            };
                            if !p.scope.current(&token) {
                                return;
                            }
                            let (store, locale, cache) =
                                (s.app.store.clone(), s.app.locale(), s.app.cache.clone());
                            p.scope.clone().run(
                                move |r| {
                                    store
                                        .export_comic(
                                            source,
                                            id,
                                            park_ffi::ComicFormat::Cbz,
                                            0,
                                            dir.to_str().ok_or("操作失败，请重试")?.into(),
                                            cache.to_str().ok_or("操作失败，请重试")?.into(),
                                            locale,
                                            r,
                                        )
                                        .map_err(|_| "操作失败，请重试")
                                },
                                move |res| {
                                    p.body.append(&label(&s.tr(res.err().unwrap_or("完成"))))
                                },
                            );
                        });
                    }));
            }
            if count == 0 {
                page.body.append(&label(&shell.tr("暂无内容")));
            }
        },
    );
}
