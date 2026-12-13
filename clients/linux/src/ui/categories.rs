use super::*;

type Identity = (String, String);

pub(super) fn open(shell: Rc<Shell>, work: Option<Identity>) {
    let page = shell.page(&shell.tr("分类"), false);
    let bar = row(6);
    let name = gtk::Entry::new();
    name.set_hexpand(true);
    name.set_placeholder_text(Some(&shell.tr("新建分类")));
    bar.append(&name);
    let list = column(8);
    let (s, p, out, selection) = (shell.clone(), page.clone(), list.clone(), work.clone());
    bar.append(&button(&shell.tr("新建"), move || {
        let (s, p, out, selection, name) = (
            s.clone(),
            p.clone(),
            out.clone(),
            selection.clone(),
            name.clone(),
        );
        let text = name.text().trim().to_string();
        if text.is_empty() {
            return;
        }
        let store = s.app.store.clone();
        p.scope.clone().run(
            move |_| {
                store
                    .name_category(None, text)
                    .map_err(|_| "操作失败，请重试")
            },
            move |result| {
                if let Err(key) = result {
                    out.prepend(&label(&s.tr(key)));
                    return;
                }
                name.set_text("");
                render(s, p, out, selection);
            },
        );
    }));
    page.body.append(&bar);
    page.body.append(&list);
    render(shell, page, list, work);
}

fn render(shell: Rc<Shell>, page: Page, list: gtk::Box, work: Option<Identity>) {
    page.scope.cancel();
    loading(&list, &shell.app);
    let store = shell.app.store.clone();
    let (source, id) = work.clone().unzip();
    page.scope.clone().run(
        move |_| store.library_categories(source, id).map_err(|_| "加载失败"),
        move |result| {
            clear(&list);
            let choices = match result {
                Ok(c) => c,
                Err(k) => {
                    list.append(&label(&shell.tr(k)));
                    return;
                }
            };
            if choices.is_empty() {
                list.append(&label(&shell.tr("暂无内容")));
                return;
            }
            let order = choices.iter().map(|c| c.id).collect::<Vec<_>>();
            for (position, choice) in choices.into_iter().enumerate() {
                let text = format!("{} ({})", choice.name, choice.count);
                let (s, p) = (shell.clone(), page.clone());
                if let Some((source, id)) = work.clone() {
                    let toggle = gtk::CheckButton::with_label(&text);
                    toggle.set_active(choice.selected);
                    let out = list.clone();
                    toggle.connect_toggled(move |b| {
                        let (source, id, store, b, s, out) = (
                            source.clone(),
                            id.clone(),
                            s.app.store.clone(),
                            b.clone(),
                            s.clone(),
                            out.clone(),
                        );
                        let (add, remove) = if b.is_active() {
                            (vec![choice.id], vec![])
                        } else {
                            (vec![], vec![choice.id])
                        };
                        b.set_sensitive(false);
                        p.scope.run(
                            move |_| {
                                store
                                    .edit_favorite_categories(source, id, add, remove)
                                    .map_err(|_| "操作失败，请重试")
                            },
                            move |result| match result {
                                Ok(()) => {
                                    b.set_sensitive(true);
                                }
                                Err(k) => {
                                    b.set_sensitive(true);
                                    out.prepend(&label(&s.tr(k)));
                                }
                            },
                        );
                    });
                    list.append(&toggle);
                } else {
                    let manage = row(4);
                    let category = choice.id;
                    let edit = gtk::Entry::builder()
                        .text(&choice.name)
                        .hexpand(true)
                        .build();
                    manage.append(&edit);
                    let (sh, pg, out) = (s.clone(), p.clone(), list.clone());
                    manage.append(&button(&s.tr("重命名分类"), move || {
                        let name = edit.text().trim().to_owned();
                        change(&sh, &pg, &out, move |st| {
                            st.name_category(Some(category), name)
                        });
                    }));
                    for (caption, dest) in [
                        ("上移", position.checked_sub(1)),
                        ("下移", (position + 1 < order.len()).then_some(position + 1)),
                    ] {
                        let Some(dest) = dest else {
                            continue;
                        };
                        let (sh, pg, out) = (s.clone(), p.clone(), list.clone());
                        let mut sorted = order.clone();
                        sorted.swap(position, dest);
                        manage.append(&button(&s.tr(caption), move || {
                            let v = sorted.clone();
                            change(&sh, &pg, &out, move |st| st.reorder_categories(v));
                        }));
                    }
                    let (sh, pg, out, name) =
                        (s.clone(), p.clone(), list.clone(), choice.name.clone());
                    manage.append(&button(&s.tr("删除"), move || {
                        let dialog = gtk::MessageDialog::builder()
                            .transient_for(&sh.window)
                            .modal(true)
                            .text(sh.tr("删除分类「{value0}」？").replace("{value0}", &name))
                            .build();
                        dialog.add_button(&sh.tr("取消"), gtk::ResponseType::Cancel);
                        dialog.add_button(&sh.tr("删除"), gtk::ResponseType::Accept);
                        let (sh, pg, out) = (sh.clone(), pg.clone(), out.clone());
                        dialog.connect_response(move |d, r| {
                            d.close();
                            if r == gtk::ResponseType::Accept {
                                change(&sh, &pg, &out, move |st| st.remove_category(category));
                            }
                        });
                        dialog.present();
                    }));
                    list.append(&button(&text, move || {
                        let p = s.page(&choice.name, false);
                        let (s, store, name) =
                            (s.clone(), s.app.store.clone(), choice.name.clone());
                        p.scope.clone().run(
                            move |_| store.library_works().map_err(|_| "加载失败"),
                            move |works| {
                                let works = match works {
                                    Ok(w) => w,
                                    Err(k) => {
                                        p.body.append(&label(&s.tr(k)));
                                        return;
                                    }
                                };
                                for work in works
                                    .into_iter()
                                    .filter(|w| w.favorite && w.category_names.contains(&name))
                                {
                                    let s = s.clone();
                                    p.body.append(&button(&work.title, move || {
                                        browse::stored(s.clone(), &work.source, &work.work_id)
                                    }));
                                }
                            },
                        );
                    }));
                    list.append(&manage);
                }
            }
        },
    );
}

fn change(
    shell: &Rc<Shell>,
    page: &Page,
    list: &gtk::Box,
    op: impl FnOnce(Arc<park_ffi::ProgressStore>) -> Result<(), park_ffi::StorageError> + Send + 'static,
) {
    let (s, p, out, store) = (
        shell.clone(),
        page.clone(),
        list.clone(),
        shell.app.store.clone(),
    );
    list.set_sensitive(false);
    page.scope.run(
        move |_| op(store).map_err(|_| "操作失败，请重试"),
        move |v| {
            out.set_sensitive(true);
            match v {
                Ok(()) => render(s, p, out, None),
                Err(k) => out.prepend(&label(&s.tr(k))),
            }
        },
    );
}
