use super::*;
use park_ffi::{NovelDocument, NovelNote, NovelPresentation, NovelTextMode};
use std::collections::BTreeMap;

fn dialog(view: &gtk::TextView, title: &str) -> Option<(gtk::Window, gtk::Box, Scope)> {
    let parent = view.root()?.downcast::<gtk::Window>().ok()?;
    let window = gtk::Window::builder()
        .title(title)
        .transient_for(&parent)
        .modal(true)
        .destroy_with_parent(true)
        .default_width(600)
        .default_height(460)
        .build();
    let body = column(8);
    margins(&body, 10);
    window.set_child(Some(&gtk::ScrolledWindow::builder().child(&body).build()));
    let scope = Scope::default();
    let closing = scope.clone();
    let controls = body.clone();
    window.connect_unrealize(move |_| {
        closing.cancel();
        clear(&controls);
    });
    Some((window, body, scope))
}

pub(super) fn add(
    bar: &gtk::Box,
    view: &gtk::TextView,
    app: Rc<App>,
    key: ChapterKey,
    offsets: Rc<Vec<i64>>,
    doc: NovelDocument,
    switch: Rc<dyn Fn(String, i64)>,
    preview: gtk::Label,
    panel: gtk::ScrolledWindow,
) {
    let (text, cache) = (
        Arc::new(doc.text),
        Arc::new(std::sync::Mutex::new(
            doc.translation
                .into_iter()
                .map(|p| (p.start, p.translation))
                .collect::<BTreeMap<_, _>>(),
        )),
    );
    let (v, a) = (view.clone(), app.clone());
    let translation = super::viewport::Translation::new(&app, text.clone(), cache);
    super::viewport::attach(
        bar,
        view,
        preview,
        panel,
        app.clone(),
        offsets.clone(),
        translation.clone(),
    );
    bar.append(&button(&app.tr("书签与标注"), move || {
        let Some((window, body, scope)) = dialog(&v, &a.tr("书签与标注")) else {
            return;
        };
        let notes = Rc::new(Notes {
            view: v.clone(),
            offsets: offsets.clone(),
            window: window.downgrade(),
            body,
            scope,
            app: a.clone(),
            key: key.clone(),
            switch: switch.clone(),
        });
        notes.render();
        window.present();
    }));
    let v = view.clone();
    bar.append(&button(&app.clone().tr("全文翻译"), move || {
        let Some((window, body, scope)) = dialog(&v, &app.tr("全文翻译")) else {
            return;
        };
        let show = gtk::TextView::builder()
            .editable(false)
            .wrap_mode(gtk::WrapMode::WordChar)
            .build();
        let bar = row(4);
        body.append(&bar);
        let status = label("");
        body.append(&status);
        let show_translation = gtk::Button::with_label(&app.tr("显示译文"));
        let bilingual = gtk::Button::with_label(&app.tr("双语对照"));
        let start = gtk::Button::with_label(&app.tr("全文翻译并保存"));
        for control in [&start, &show_translation, &bilingual] {
            bar.append(control);
        }
        body.append(&show);
        for (b, fetch, both) in [
            (start, true, false),
            (show_translation, false, false),
            (bilingual, false, true),
        ] {
            let (s, st, view, app, translation, scope) = (
                status.clone(),
                bar.downgrade(),
                show.clone(),
                app.clone(),
                translation.clone(),
                scope.clone(),
            );
            b.connect_clicked(move |_| {
                let translation = translation.clone();
                let (s, st, view, app) = (s.clone(), st.clone(), view.clone(), app.clone());
                let Some(st) = st.upgrade() else {
                    return;
                };
                s.set_text(&app.tr("加载中…"));
                st.set_sensitive(false);
                scope.run(
                    move |r| {
                        let mut passages = Vec::new();
                        for range in translation.ranges() {
                            if let Some(p) = translation.passage(range, fetch, &r)? {
                                passages.push(p);
                            }
                        }
                        if passages.is_empty() {
                            return Err("暂无内容");
                        }
                        NovelPresentation::new(
                            translation.text.to_string(),
                            passages,
                            if both {
                                NovelTextMode::Bilingual
                            } else {
                                NovelTextMode::Translated
                            },
                        )
                        .map(|p| p.text())
                        .map_err(|_| "加载失败")
                    },
                    move |v| {
                        st.set_sensitive(true);
                        match v {
                            Ok(t) => {
                                s.set_text("");
                                view.buffer().set_text(&t);
                            }
                            Err(e) => s.set_text(&app.tr(e)),
                        }
                    },
                );
            });
        }
        window.present();
    }));
}

struct Notes {
    switch: Rc<dyn Fn(String, i64)>,
    view: gtk::TextView,
    offsets: Rc<Vec<i64>>,
    window: glib::WeakRef<gtk::Window>,
    body: gtk::Box,
    scope: Scope,
    app: Rc<App>,
    key: ChapterKey,
}

impl Notes {
    fn render(self: &Rc<Self>) {
        let (store, key) = (self.app.store.clone(), self.key.clone());
        let notes = self.clone();
        self.scope.cancel();
        loading(&self.body, &self.app);
        self.scope.run(
            move |_| {
                store
                    .novel_work_notes(key.source, key.work_id)
                    .map_err(|_| "加载失败")
            },
            move |result| {
                clear(&notes.body);
                let entries = match result {
                    Ok(v) => v,
                    Err(e) => {
                        notes.body.append(&label(&notes.app.tr(e)));
                        return;
                    }
                };
                let buffer = notes.view.buffer();
                let (anchor, quote) = if let Some((a, b)) = buffer.selection_bounds() {
                    (
                        a,
                        buffer
                            .text(&a, &b, false)
                            .chars()
                            .take(512)
                            .collect::<String>(),
                    )
                } else {
                    let (a, _) = notes.view.line_at_y(notes.view.visible_rect().y());
                    let mut end = a;
                    end.forward_line();
                    (
                        a,
                        buffer
                            .text(&a, &end, false)
                            .trim()
                            .chars()
                            .take(160)
                            .collect(),
                    )
                };
                let at = notes
                    .offsets
                    .get(anchor.offset() as usize)
                    .copied()
                    .unwrap_or_default();
                let new_text = gtk::Entry::builder()
                    .placeholder_text(notes.app.tr("标注"))
                    .build();
                notes.body.append(&new_text);
                let n = notes.clone();
                notes
                    .body
                    .append(&button(&notes.app.tr("添加书签"), move || {
                        let entry = NovelNote {
                            id: glib::uuid_string_random().to_string(),
                            uid: format!("{}:{}", n.key.source, n.key.work_id),
                            chapter_id: n.key.chapter_id.clone(),
                            offset: at,
                            quote: quote.clone(),
                            note: new_text.text().to_string(),
                            time: now(),
                        };
                        n.save(entry, None, false);
                    }));
                let mut count = 0;
                for entry in entries {
                    count += 1;
                    let entry = Rc::new(entry);
                    let line = row(4);
                    notes.body.append(&label(&entry.chapter_id));
                    notes.body.append(&label(&entry.quote));
                    notes.body.append(&line);
                    let edit = gtk::Entry::builder()
                        .text(&entry.note)
                        .hexpand(true)
                        .build();
                    line.append(&edit);
                    let n = notes.clone();
                    let offset = entry.offset;
                    let chapter = entry.chapter_id.clone();
                    line.append(&button(&notes.app.tr("跳转"), move || {
                        if chapter != n.key.chapter_id {
                            if let Some(w) = n.window.upgrade() {
                                w.close();
                            }
                            (n.switch)(chapter.clone(), offset);
                            return;
                        }
                        let ch = n
                            .offsets
                            .partition_point(|&v| v <= offset)
                            .saturating_sub(1);
                        n.view.scroll_to_iter(
                            &mut n.view.buffer().iter_at_offset(ch as i32),
                            0.,
                            true,
                            0.,
                            0.,
                        );
                        if let Some(w) = n.window.upgrade() {
                            w.close();
                        }
                    }));
                    for (del, caption) in [(false, "保存"), (true, "删除")] {
                        let (n, entry, edit) = (notes.clone(), entry.clone(), edit.clone());
                        line.append(&button(&notes.app.tr(caption), move || {
                            let note = NovelNote {
                                id: entry.id.clone(),
                                uid: entry.uid.clone(),
                                chapter_id: entry.chapter_id.clone(),
                                offset: entry.offset,
                                quote: entry.quote.clone(),
                                note: edit.text().to_string(),
                                time: now().max(entry.time.saturating_add(1)),
                            };
                            n.save(note, Some(entry.time), del);
                        }));
                    }
                }
                if count == 0 {
                    notes.body.append(&label(&notes.app.tr("暂无书签与标注")));
                }
            },
        );
    }
    fn save(self: &Rc<Self>, entry: NovelNote, expected: Option<i64>, delete: bool) {
        let (n, store, key) = (
            self.clone(),
            self.app.store.clone(),
            ChapterKey {
                chapter_id: entry.chapter_id.clone(),
                ..self.key.clone()
            },
        );
        self.body.set_sensitive(false);
        self.scope.run(
            move |_| {
                store
                    .change_novel_note(key, entry, expected, delete)
                    .map_err(|_| "操作失败，请重试")
            },
            move |v| {
                n.body.set_sensitive(true);
                match v {
                    Ok(()) => n.render(),
                    Err(e) => n.body.prepend(&label(&n.app.tr(e))),
                }
            },
        );
    }
}
fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}
