use super::*;

type Identity = (String, String);

pub(super) fn open(shell: Rc<Shell>, work: Option<Identity>) {
    let page = shell.page(&shell.tr("分类"), false);
    let bar = row(8);
    let name = gtk::Entry::new();
    name.set_hexpand(true);
    name.set_placeholder_text(Some(&shell.tr("新建分类")));
    bar.append(&name);
    let list = column(8);
    let (s, p, out, selection) = (shell.clone(), page.clone(), list.clone(), work.clone());
    let create_btn = button(&shell.tr("新建"), move || {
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
                    s.toast(&s.tr(key));
                    return;
                }
                name.set_text("");
                s.toast(&s.tr("已保存"));
                render(s, p, out, selection);
            },
        );
    });
    create_btn.add_css_class("suggested-action");
    bar.append(&create_btn);
    page.body.append(&bar);
    page.body.append(&list);
    render(shell, page, list, work);
}

fn render(shell: Rc<Shell>, page: Page, list: gtk::Box, work: Option<Identity>) {
    let saved_scroll = page.scroll.vadjustment().value();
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
                let empty = dim_label(&shell.tr("暂无内容"));
                empty.set_halign(gtk::Align::Center);
                empty.set_margin_top(24);
                list.append(&empty);
                return;
            }
            let order = choices.iter().map(|c| c.id).collect::<Vec<_>>();
            for (position, choice) in choices.into_iter().enumerate() {
                let text = format!("{} ({})", choice.name, choice.count);
                let (s, p) = (shell.clone(), page.clone());
                if let Some((source, id)) = work.clone() {
                    let toggle = gtk::CheckButton::with_label(&text);
                    toggle.set_active(choice.selected);
                    let row_box = column(4);
                    row_box.add_css_class("park-list-row");
                    row_box.append(&toggle);
                    toggle.connect_toggled(move |b| {
                        let (source, id, store, b, s) = (
                            source.clone(),
                            id.clone(),
                            s.app.store.clone(),
                            b.clone(),
                            s.clone(),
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
                            move |result| {
                                b.set_sensitive(true);
                                match result {
                                    Ok(()) => s.toast(&s.tr("已保存")),
                                    Err(k) => s.toast(&s.tr(k)),
                                }
                            },
                        );
                    });
                    list.append(&row_box);
                } else {
                    let card = column(8);
                    card.add_css_class("park-card-box");
                    let category = choice.id;
                    let open_btn = button(&text, {
                        let s = s.clone();
                        let name = choice.name.clone();
                        move || open_category_works(s.clone(), name.clone())
                    });
                    open_btn.add_css_class("flat");
                    if let Some(lbl) = open_btn
                        .child()
                        .and_then(|c| c.downcast::<gtk::Label>().ok())
                    {
                        lbl.set_xalign(0.0);
                        lbl.add_css_class("park-section-title");
                    }
                    card.append(&open_btn);

                    let manage = row(6);
                    let edit = gtk::Entry::builder()
                        .text(&choice.name)
                        .hexpand(true)
                        .build();
                    manage.append(&edit);
                    let (sh, pg, out) = (s.clone(), p.clone(), list.clone());
                    manage.append(&button(&s.tr("重命名分类"), move || {
                        let name = edit.text().trim().to_owned();
                        if name.is_empty() {
                            return;
                        }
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
                    let del = button(&s.tr("删除"), move || {
                        let (sh, pg, out, name) = (sh.clone(), pg.clone(), out.clone(), name.clone());
                        let token = pg.scope.token();
                        glib::spawn_future_local(async move {
                            let dlg = gtk::AlertDialog::builder()
                                .modal(true)
                                .message(sh.tr("删除分类「{value0}」？").replace("{value0}", &name))
                                .detail(sh.tr("分类中的作品不会被取消收藏；不再属于任何分类的作品会出现在\"默认\"中。"))
                                .buttons([sh.tr("取消"), sh.tr("删除")])
                                .cancel_button(0)
                                .default_button(0)
                                .build();
                            if dlg.choose_future(Some(&sh.window)).await == Ok(1)
                                && pg.scope.current(&token)
                            {
                                change(&sh, &pg, &out, move |st| st.remove_category(category));
                            }
                        });
                    });
                    del.add_css_class("park-danger");
                    manage.append(&del);
                    card.append(&manage);
                    list.append(&card);
                }
            }
            if saved_scroll > 0.0 {
                let adj = page.scroll.vadjustment();
                glib::idle_add_local_once(move || {
                    adj.set_value(saved_scroll.min((adj.upper() - adj.page_size()).max(0.0)));
                });
            }
        },
    );
}

fn open_category_works(shell: Rc<Shell>, name: String) {
    let p = shell.page(&name, false);
    loading(&p.body, &shell.app);
    let (s, store) = (shell.clone(), shell.app.store.clone());
    p.scope.clone().run(
        move |_| {
            let works = store.library_works().map_err(|_| "加载失败")?;
            let mut matched = Vec::new();
            for work in works
                .into_iter()
                .filter(|w| w.favorite && w.category_names.contains(&name))
            {
                let stored = store
                    .stored_work(work.source.clone(), work.work_id.clone())
                    .ok()
                    .flatten()
                    .and_then(|raw| serde_json::from_str::<Value>(&raw).ok())
                    .unwrap_or(Value::Null);
                matched.push((work, string(&stored, "cover"), stored));
            }
            Ok(matched)
        },
        move |result| {
            clear(&p.body);
            let works = match result {
                Ok(w) => w,
                Err(k) => {
                    p.body.append(&label(&s.tr(k)));
                    return;
                }
            };
            if works.is_empty() {
                let empty = dim_label(&s.tr("暂无内容"));
                empty.set_halign(gtk::Align::Center);
                empty.set_margin_top(32);
                p.body.append(&empty);
                return;
            }
            let grid = gtk::FlowBox::builder()
                .homogeneous(true)
                .selection_mode(gtk::SelectionMode::None)
                .column_spacing(12)
                .row_spacing(12)
                .min_children_per_line(1)
                .max_children_per_line(8)
                .build();
            let mut cover_jobs = Vec::new();
            let data_saving = s.app.data_saving();
            for (work, cover, stored) in works {
                let card = column(6);
                let domain = work.content_domain.as_deref().unwrap_or("");
                if !cover.is_empty() && !data_saving {
                    let pic = gtk::Picture::new();
                    pic.set_size_request(176, 240);
                    pic.set_can_shrink(true);
                    pic.set_content_fit(gtk::ContentFit::Contain);
                    pic.add_css_class("park-cover-frame");
                    card.append(&pic);
                    cover_jobs.push((work.source.clone(), pic, cover.clone()));
                } else {
                    card.append(&make_cover_placeholder(176, 240, domain, &work.media));
                }
                let title = label(&work.title);
                title.add_css_class("park-card-title");
                title.set_lines(2);
                title.set_ellipsize(gtk::pango::EllipsizeMode::End);
                title.set_width_chars(16);
                title.set_max_width_chars(22);
                card.append(&title);
                let meta = label(&work.source);
                meta.add_css_class("park-card-meta");
                card.append(&meta);
                let btn = gtk::Button::new();
                btn.add_css_class("park-card");
                btn.set_child(Some(&card));
                btn.set_tooltip_text(Some(&work.title));
                let open_action: Rc<dyn Fn()> = {
                    let s2 = s.clone();
                    let src = work.source.clone();
                    let wid = work.work_id.clone();
                    Rc::new(move || browse::stored(s2.clone(), &src, &wid))
                };
                {
                    let f = open_action.clone();
                    btn.connect_clicked(move |_| f());
                }
                let child = gtk::FlowBoxChild::new();
                child.set_child(Some(&btn));
                let hide = child.downgrade();
                let mut item = if stored.is_object() {
                    stored
                } else {
                    json!({"id": work.work_id, "title": work.title, "cover": cover})
                };
                if string(&item, "id").is_empty() {
                    item["id"] = json!(work.work_id);
                }
                attach_work_menu(
                    &btn,
                    s.clone(),
                    work.source,
                    item,
                    open_action,
                    Some(Rc::new(move |visible| {
                        if let Some(w) = hide.upgrade() {
                            w.set_visible(visible);
                        }
                    })),
                );
                grid.insert(&child, -1);
            }
            p.body.append(&grid);
            load_multi_source_covers(&s.app, &p.scope, cover_jobs);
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
                Ok(()) => {
                    s.toast(&s.tr("已保存"));
                    render(s, p, out, None);
                }
                Err(k) => s.toast(&s.tr(k)),
            }
        },
    );
}
