use super::*;
use std::collections::HashSet;

pub(super) fn open(shell: Rc<Shell>, source: String, id: String, parent: Value, context: Value) {
    let page = shell.page(
        &shell.tr(if parent.is_null() {
            "评论"
        } else {
            "查看回复"
        }),
        false,
    );
    let thread = Rc::new(Thread {
        shell,
        page,
        source,
        id,
        parent,
        context,
    });
    thread.load(1, Value::Null, "default".into(), HashSet::new());
}
struct Thread {
    shell: Rc<Shell>,
    page: Page,
    source: String,
    id: String,
    parent: Value,
    context: Value,
}
impl Thread {
    fn load(self: &Rc<Self>, number: u64, cursor: Value, sort: String, seen: HashSet<String>) {
        self.page.scope.cancel();
        loading(&self.page.body, &self.shell.app);
        let t = self.clone();
        let req = json!([self.id,{"page":number,"cursor":cursor,"sort":sort,"parentId":self.parent,"context":self.context}]);
        read(
            self.shell.clone(),
            self.page.clone(),
            self.source.clone(),
            BrowseMethod::Comments,
            req,
            move |result| {
                clear(&t.page.body);
                let data = match result {
                    Ok(v) => v,
                    Err(e) => {
                        let retry = t.clone();
                        failure(&t.page.body, &t.shell.app, e, move || {
                            retry.load(number, cursor.clone(), sort.clone(), seen.clone())
                        });
                        return;
                    }
                };
                let bar = row(4);
                t.page.body.append(&bar);
                for option in rows(&data["sorts"]) {
                    let (sh, value) = (t.clone(), string(option, "value"));
                    let b = button(&t.shell.tr(&string(option, "label")), move || {
                        sh.load(1, Value::Null, value.clone(), HashSet::new())
                    });
                    b.set_sensitive(option["value"] != sort);
                    bar.append(&b);
                }
                let reset = data["reset"] == true;
                let mut history = if reset { HashSet::new() } else { seen };
                let mut count = 0;
                let pictures = Covers::default();
                for c in rows(&data["items"]) {
                    let id = string(c, "id");
                    if !id.is_empty() && history.insert(id) {
                        t.comment(&t.page.body, c, &pictures, 0);
                        count += 1;
                    }
                }
                if count == 0 {
                    t.page.body.append(&label(&t.shell.tr("暂无内容")));
                }
                if !pictures.borrow().is_empty() {
                    let (s, store, key, scope) = (
                        t.shell.app.service.clone(),
                        t.shell.app.store.clone(),
                        t.source.clone(),
                        t.page.scope.clone(),
                    );
                    scope.clone().run(
                        move |r| s.source_images(key, store, r).map_err(source_error),
                        move |v| {
                            if let Ok(images) = v {
                                for _ in 0..3 {
                                    next_cover(scope.clone(), images.clone(), pictures.clone());
                                }
                            }
                        },
                    );
                }
                let page = data["page"]
                    .as_u64()
                    .unwrap_or(if reset { 1 } else { number });
                let next = data["cursor"].clone();
                let more = data["hasNext"] == true
                    && count > 0
                    && (next.is_null() || next != cursor)
                    && data["total"]
                        .as_u64()
                        .is_none_or(|n| history.len() < (n as usize));
                if page > 1 {
                    let sh = t.clone();
                    let sort = sort.clone();
                    bar.append(&button(
                        &t.shell.tr("第 {value0} 页").replace("{value0}", "1"),
                        move || sh.load(1, Value::Null, sort.clone(), HashSet::new()),
                    ));
                }
                if more {
                    let sh = t.clone();
                    bar.append(&button(&t.shell.tr("下一页"), move || {
                        sh.load(page + 1, next.clone(), sort.clone(), history.clone())
                    }));
                }
            },
        );
    }
    fn comment(self: &Rc<Self>, parent: &gtk::Box, c: &Value, pictures: &Covers, depth: u8) {
        let item = column(4);
        if c["spoiler"] == true {
            let hidden = gtk::Expander::new(Some(&self.shell.tr("显示剧透评论")));
            hidden.set_child(Some(&item));
            parent.append(&hidden);
        } else {
            parent.append(&item);
        }
        for text in [string(&c["author"], "name"), string(c, "date")]
            .into_iter()
            .filter(|s| !s.is_empty())
        {
            item.append(&label(&text));
        }
        for part in rows(&c["body"]) {
            let address = string(part, "url");
            match part["type"].as_str() {
                Some("image") if !address.is_empty() => {
                    let picture = gtk::Picture::new();
                    picture.set_size_request(120, 120);
                    item.append(&picture);
                    pictures.borrow_mut().push_back((picture, address, None));
                }
                Some("link") if !address.is_empty() => {
                    let (s, p, site) = (self.shell.clone(), self.page.clone(), self.source.clone());
                    let text = part["text"]
                        .as_str()
                        .filter(|v| !v.is_empty())
                        .unwrap_or(&address)
                        .to_string();
                    item.append(&button(&text, move || {
                        open_site(s.clone(), p.clone(), site.clone(), address.clone())
                    }));
                }
                _ => {
                    let l = label(&string(part, "text"));
                    l.set_selectable(true);
                    item.append(&l);
                }
            }
        }
        if depth < 6 {
            for reply in rows(&c["replies"]) {
                self.comment(&item, reply, pictures, depth + 1);
            }
        }
        if c["repliesAvailable"] == true {
            let (s, id, source, parent, ctx) = (
                self.shell.clone(),
                self.id.clone(),
                self.source.clone(),
                c["id"].clone(),
                self.context.clone(),
            );
            item.append(&button(&s.clone().tr("查看回复"), move || {
                open(
                    s.clone(),
                    source.clone(),
                    id.clone(),
                    parent.clone(),
                    ctx.clone(),
                )
            }));
        }
    }
}
