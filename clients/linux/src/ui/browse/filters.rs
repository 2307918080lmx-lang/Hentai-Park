use super::*;
mod common;
use std::{
    collections::{HashMap, HashSet},
    path::Path,
    sync::Mutex,
    time::{Duration, Instant},
};

fn preset_name(c: &Catalog) -> String {
    let feed = c.query.borrow().is_empty().then(|| c.feed.borrow().clone());
    json!([c.manifest["key"], feed]).to_string()
}

fn reset_keyword(filters: &mut Value, options: &[Value]) {
    let mut keys = HashSet::new();
    loop {
        let len = keys.len();
        for opt in options {
            if opt["keywordDependent"] == true
                || rows(&opt["dependsOn"])
                    .iter()
                    .filter_map(Value::as_str)
                    .any(|key| keys.contains(key))
            {
                keys.insert(string(opt, "key"));
            }
        }
        if len == keys.len() {
            break;
        }
    }
    if let Some(fields) = filters.as_object_mut() {
        fields.retain(|key, _| !keys.contains(key));
    }
}

fn read_presets(file: &Path) -> UiResult<Value> {
    let raw = match std::fs::read_to_string(file) {
        Ok(raw) => raw,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(json!({})),
        Err(_) => return Err("无法读取文件，请重试"),
    };
    Ok(parse(&raw)?
        .get("rememberedFilters")
        .cloned()
        .unwrap_or_else(|| json!({})))
}

pub(super) fn restore(c: Rc<Catalog>) {
    c.page.scope.cancel();
    let file = c.shell.app.data.join("park/settings.json");
    let name = preset_name(&c);
    c.page.scope.clone().run(
        move |_| Ok(read_presets(&file)?[name].clone()),
        move |result| match result {
            Ok(p) => {
                *c.options.borrow_mut() = p.get("filters").cloned().unwrap_or_else(|| json!({}));
                *c.common.borrow_mut() = p.get("common").cloned().unwrap_or_else(|| json!({}));
                if !c.query.borrow().is_empty() {
                    reset_keyword(
                        &mut c.options.borrow_mut(),
                        rows(&c.manifest["searchFilters"]),
                    );
                }
                *c.preset.borrow_mut() = p;
                c.reload();
            }
            Err(e) => {
                let retry = c.clone();
                failure(&c.out, &c.shell.app, e, move || restore(retry.clone()));
            }
        },
    );
}

type Cache = RefCell<HashMap<String, (Instant, Vec<Value>)>>;
struct Editor {
    catalog: Rc<Catalog>,
    area: gtk::Box,
    scope: Scope,
    draft: RefCell<Value>,
    options: Vec<Value>,
    cache: Cache,
}

pub(super) fn open(c: Rc<Catalog>) {
    let dialog = gtk::Window::builder()
        .transient_for(&c.shell.window)
        .destroy_with_parent(true)
        .modal(true)
        .title(c.shell.tr("筛选"))
        .default_width(440)
        .default_height(520)
        .build();
    let body = column(8);
    margins(&body, 12);
    dialog.set_child(Some(&gtk::ScrolledWindow::builder().child(&body).build()));
    let area = column(6);
    body.append(&area);
    let options = if c.query.borrow().is_empty() {
        rows(&c.manifest["feeds"])
            .iter()
            .find(|f| f["key"] == c.feed.borrow().as_str())
            .map(|f| rows(&f["options"]))
            .unwrap_or(&[])
    } else {
        rows(&c.manifest["searchFilters"])
    };
    let editor = Rc::new(Editor {
        catalog: c.clone(),
        area,
        scope: Scope::default(),
        options: options.to_vec(),
        draft: RefCell::new(c.options.borrow().clone()),
        cache: Cache::default(),
    });
    let scope = editor.scope.clone();
    let area = editor.area.clone();
    dialog.connect_unrealize(move |_| {
        scope.cancel();
        clear(&area);
    });
    editor.render();
    let fields = common::fields(&c, &body);
    let remember = gtk::CheckButton::with_label(&c.shell.tr("记住筛选项"));
    remember.set_active(c.preset.borrow().is_object());
    body.append(&remember);
    let weak = dialog.downgrade();
    let status = label("");
    body.append(&status);
    let save = button(&c.shell.tr("确定"), move || {
        let (filters, keep) = (editor.draft.borrow().clone(), remember.is_active());
        let common = match fields() {
            Ok(v) => v,
            Err(key) => {
                status.set_label(&c.shell.tr(key));
                return;
            }
        };
        let (s, name, file) = (
            c.shell.app.store.clone(),
            preset_name(&c),
            c.shell.app.data.join("park/settings.json"),
        );
        let mut preset = c.preset.borrow().clone();
        if !preset.is_object() {
            preset = json!({"common":{}});
        }
        preset["filters"] = filters.clone();
        preset["common"] = common.clone();
        let write = preset.clone();
        let mut write = write;
        for item in &editor.options {
            if item["type"] == "password" {
                if let Some(obj) = write["filters"].as_object_mut() {
                    obj.remove(&string(item, "key"));
                }
            }
        }
        let (c, weak, status) = (c.clone(), weak.clone(), status.clone());
        editor.scope.clone().run(
            move |_| {
                static LOCK: Mutex<()> = Mutex::new(());
                let _guard = LOCK.lock().map_err(|_| "操作失败，请重试")?;
                let mut prefs = read_presets(&file)?;
                let map = prefs.as_object_mut().ok_or("站点返回了无效结果")?;
                if keep {
                    map.insert(name, write);
                } else if map.remove(&name).is_none() {
                    return Ok(());
                }
                s.save_preference("rememberedFilters".into(), prefs.to_string())
                    .map_err(|_| "操作失败，请重试")
            },
            move |result| {
                if let Err(e) = result {
                    status.set_text(&c.shell.tr(e));
                    return;
                }
                *c.options.borrow_mut() = filters;
                *c.common.borrow_mut() = common;
                *c.preset.borrow_mut() = if keep { preset } else { Value::Null };
                if let Some(w) = weak.upgrade() {
                    w.close();
                }
                c.reload();
            },
        );
    });
    body.append(&save);
    dialog.present();
}

impl Editor {
    fn selected(&self, opt: &Value) -> Value {
        self.draft
            .borrow()
            .get(string(opt, "key"))
            .cloned()
            .unwrap_or_else(|| opt["default"].clone())
    }
    fn change(self: &Rc<Self>, key: &str, value: Value) {
        let mut draft = self.draft.borrow_mut();
        draft[key] = value;
        let mut changed = HashSet::from([key.to_string()]);
        loop {
            let len = changed.len();
            for opt in &self.options {
                if rows(&opt["dependsOn"])
                    .iter()
                    .filter_map(Value::as_str)
                    .any(|d| changed.contains(d))
                {
                    let child = string(opt, "key");
                    draft.as_object_mut().unwrap().remove(&child);
                    changed.insert(child);
                }
            }
            if changed.len() == len {
                break;
            }
        }
        drop(draft);
        if changed.len() > 1 {
            self.render();
        }
    }
    fn render(self: &Rc<Self>) {
        self.scope.cancel();
        clear(&self.area);
        for opt in &self.options {
            self.area
                .append(&label(&self.catalog.shell.tr(&string(opt, "label"))));
            let field = column(4);
            self.area.append(&field);
            if opt["dynamic"] != true {
                self.choices(&field, opt, rows(&opt["values"]));
                continue;
            }
            let c = &self.catalog;
            let mut parents = json!({});
            let mut missing = false;
            for parent in rows(&opt["dependsOn"]).iter().filter_map(Value::as_str) {
                let Some(def) = self.options.iter().find(|v| v["key"] == parent) else {
                    missing = true;
                    break;
                };
                let val = self.selected(def);
                if val.is_null() || val == "" || val.is_array() {
                    missing = true;
                    break;
                }
                parents[parent] = val;
            }
            if missing {
                continue;
            }
            let search = !c.query.borrow().is_empty();
            let mut req = json!({"scope":if search{"search"}else{"feed"},"filter":opt["key"],"values":parents});
            if !search {
                req["feed"] = json!(*c.feed.borrow());
            } else if opt["keywordDependent"] == true {
                req["keyword"] = json!(*c.query.borrow());
            }
            let cache_key = req.to_string();
            if let Some((time, data)) = self.cache.borrow().get(&cache_key) {
                if time.elapsed() < Duration::from_secs(120) {
                    self.choices(&field, opt, data);
                    continue;
                }
            }
            loading(&field, &c.shell.app);
            let (service, source, editor, option) = (
                c.shell.app.service.clone(),
                string(&c.manifest, "key"),
                self.clone(),
                opt.clone(),
            );
            self.scope.run(
                move |r| {
                    let result = service
                        .browse(
                            source,
                            BrowseMethod::FilterOptions,
                            json!([req]).to_string(),
                            r,
                        )
                        .map_err(source_error)?;
                    parse(&result.content.ok_or("站点验证暂未完成")?)
                },
                move |result| {
                    clear(&field);
                    match result {
                        Ok(data) => {
                            let values = rows(&data).to_vec();
                            editor.choices(&field, &option, &values);
                            editor
                                .cache
                                .borrow_mut()
                                .insert(cache_key, (Instant::now(), values));
                        }
                        Err(key) => {
                            let retry = editor.clone();
                            failure(&field, &editor.catalog.shell.app, key, move || {
                                retry.render()
                            });
                        }
                    }
                },
            );
        }
    }
    fn choices(self: &Rc<Self>, field: &gtk::Box, opt: &Value, values: &[Value]) {
        let current = self.selected(opt);
        let key = string(opt, "key");
        if opt["type"] == "switch" {
            let toggle = gtk::CheckButton::new();
            toggle.set_active(current == true);
            let editor = self.clone();
            toggle.connect_toggled(move |v| editor.change(&key, json!(v.is_active())));
            field.append(&toggle);
        } else if opt["type"] == "text" || opt["type"] == "password" {
            let input = gtk::Entry::new();
            input.set_visibility(opt["type"] != "password");
            input.set_text(current.as_str().unwrap_or_default());
            let editor = self.clone();
            input.connect_changed(move |v| editor.change(&key, json!(v.text().as_str())));
            field.append(&input);
        } else if opt["type"] == "number" {
            let min = opt["min"].as_f64().unwrap_or(-1e9);
            let max = opt["max"].as_f64().unwrap_or(1e9).max(min);
            let step = opt["step"].as_f64().filter(|x| *x > 0.).unwrap_or(1.);
            let input = gtk::SpinButton::with_range(min, max, step);
            input.set_value(current.as_f64().unwrap_or(0.));
            let editor = self.clone();
            input.connect_value_changed(move |v| editor.change(&key, json!(v.value())));
            field.append(&input);
        } else if opt["type"] == "multi" {
            for v in values {
                let toggle =
                    gtk::CheckButton::with_label(&self.catalog.shell.tr(&string(v, "label")));
                toggle.set_active(rows(&current).contains(&v["value"]));
                let (k, value, editor) = (key.clone(), v["value"].clone(), self.clone());
                toggle.connect_toggled(move |t| {
                    let mut items = rows(&editor.draft.borrow()[&k]).to_vec();
                    items.retain(|i| i != &value);
                    if t.is_active() {
                        items.push(value.clone());
                    }
                    editor.change(&k, json!(items));
                });
                field.append(&toggle);
            }
        } else {
            let choices = gtk::ComboBoxText::new();
            for v in values {
                let title = string(v, "label");
                choices.append_text(&if opt["dynamic"] == true {
                    title
                } else {
                    self.catalog.shell.tr(&title)
                });
            }
            choices.set_active(
                values
                    .iter()
                    .position(|v| v["value"] == current)
                    .map(|i| i as u32),
            );
            let (editor, values) = (self.clone(), values.to_vec());
            choices.connect_changed(move |choice| {
                if let Some(value) = choice.active().and_then(|i| values.get(i as usize)) {
                    editor.change(&key, value["value"].clone());
                }
            });
            field.append(&choices);
        }
    }
}
