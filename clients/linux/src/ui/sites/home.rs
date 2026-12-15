use super::*;
use std::{
    fs,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

fn member(app: &App, name: &str, key: &str) -> bool {
    rows(&app.pref(name)).iter().any(|v| v == key)
}

fn toggle(
    shell: &Rc<Shell>,
    page: &Page,
    field: &'static str,
    key: String,
    title: &str,
) -> gtk::Button {
    let btn = gtk::Button::with_label(title);
    let (s, p) = (shell.clone(), page.clone());
    btn.connect_clicked(move |btn| {
        btn.set_sensitive(false);
        let (s, key, btn) = (s.clone(), key.clone(), btn.clone());
        let store = s.app.store.clone();
        let enable = !member(&s.app, field, &key);
        p.scope.run(
            move |_| {
                store
                    .set_home_membership(field.into(), key, enable)
                    .map_err(|_| "操作失败，请重试")
            },
            move |result| {
                btn.set_sensitive(true);
                match result {
                    Ok(values) => {
                        s.app.apply_preferences(vec![(field.into(), json!(values))]);
                        if s.active_tab.get() == Tab::Discover {
                            discover(s);
                        }
                    }
                    Err(e) => s.toast(&s.tr(e)),
                }
            },
        );
    });
    btn
}

pub(super) fn render(shell: &Rc<Shell>, page: &Page, sites: &[Value]) {
    let app = &shell.app;
    let order = serde_json::from_value(app.pref("domainOrder")).unwrap_or_default();
    let domains = park_ffi::discovery_domains(
        order,
        app.pref_str("homeDimension"),
        app.pref_str("homeMedia"),
    );
    // Android treats both saving levels as an explicit-entry home. Super mode
    // additionally turns a site's default page into search-only behavior.
    let saving = app.data_saver();
    let categories = app.pref("homeCategories");
    let mut shelves = Vec::new();
    let mut count = 0;
    for domain in domains {
        if !rows(&categories).is_empty() && !rows(&categories).contains(&json!(domain)) {
            continue;
        }
        let group: Vec<_> = sites
            .iter()
            .filter(|v| {
                v["enabled"] != false
                    && v["category"] == domain
                    && v["rankingOnly"] != true
                    && v["metadata"] != true
                    && v["reverseOnly"] != true
                    && v["unavailable"] != true
                    && (v["feed"] == true || v["subscription"] == true || saving)
            })
            .collect();
        let expanded = member(app, "homeExpandedDomains", &domain);
        for (index, &site) in group.iter().enumerate() {
            if index != 0 && !expanded {
                break;
            }
            count += 1;
            let source = string(site, "key");
            let name = site["name"]
                .as_str()
                .filter(|s| !s.is_empty())
                .unwrap_or(&source)
                .to_owned();
            let header = row(6);
            let (s, id) = (shell.clone(), source.clone());
            let open = button(&name.clone(), move || {
                browse::site(s.clone(), id.clone(), name.clone())
            });
            header.append(&open);
            if index == 0 && group.len() > 1 {
                header.append(&toggle(
                    shell,
                    page,
                    "homeExpandedDomains",
                    domain.clone(),
                    &shell.tr(if expanded { "收起" } else { "展开" }),
                ));
            }
            page.body.append(&header);
            if saving || site["feed"] != true {
                continue;
            }
            let hidden = member(app, "homeHiddenSources", &source);
            let visibility = toggle(
                shell,
                page,
                "homeHiddenSources",
                source,
                &shell.tr(if hidden {
                    "显示该站点的作品并自动加载"
                } else {
                    "隐藏该站点的作品并停止自动加载"
                }),
            );
            header.append(&visibility);
            if hidden {
                continue;
            }
            let strip = row(8);
            let viewport = gtk::ScrolledWindow::builder()
                .child(&strip)
                .vscrollbar_policy(gtk::PolicyType::Never)
                .min_content_height(54)
                .build();
            page.body.append(&viewport);
            let status = row(6);
            page.body.append(&status);
            let shelf = Rc::new(Shelf {
                site: Rc::new(site.clone()),
                viewport,
                strip,
                status,
                scope: Scope::default(),
                state: RefCell::new(State::default()),
            });
            shelf.restore_snapshot(shell);
            shelves.push(shelf);
        }
    }
    if count == 0 {
        page.body.append(&dim_label(&shell.tr("暂无可浏览站点")));
    }
    if shelves.is_empty() {
        return;
    }
    let (s, p, token) = (shell.clone(), page.clone(), page.scope.token());
    glib::timeout_add_local(Duration::from_millis(150), move || {
        if !p.scope.current(&token) {
            for shelf in &shelves {
                shelf.scope.cancel();
            }
            return glib::ControlFlow::Break;
        }
        let mut busy = shelves
            .iter()
            .filter(|v| v.state.borrow().started.is_some())
            .count();
        for shelf in &shelves {
            let visible = s.window.is_active()
                && shelf.viewport.is_mapped()
                && shelf
                    .viewport
                    .compute_bounds(&p.scroll)
                    .is_some_and(|r| r.y() < p.scroll.height() as f32 && r.y() + r.height() > 0.);
            let started = shelf.state.borrow().started;
            if let Some(start) = started {
                if !visible || start.elapsed() >= Duration::from_secs(50) {
                    shelf.scope.cancel();
                    shelf.state.borrow_mut().started = None;
                    clear(&shelf.status);
                    if visible {
                        shelf.pause(&s, "请求超时");
                    }
                    busy -= 1;
                }
            } else if busy < 3 && visible && shelf.ready() {
                shelf.fetch(&s, &p);
                busy += 1;
            }
        }
        glib::ControlFlow::Continue
    });
}

struct Shelf {
    site: Rc<Value>,
    viewport: gtk::ScrolledWindow,
    strip: gtk::Box,
    status: gtk::Box,
    scope: Scope,
    state: RefCell<State>,
}

#[derive(Default)]
struct State {
    seen: HashSet<String>,
    items: Vec<Value>,
    cursors: Vec<Value>,
    size: Option<(i32, i32)>,
    empty: usize,
    paused: bool,
    finished: bool,
    started: Option<Instant>,
    failures: usize,
    retry: Option<Instant>,
}

fn snapshot_path(app: &App, source: &str) -> std::path::PathBuf {
    let safe = source
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.') {
                c
            } else {
                '_'
            }
        })
        .collect::<String>();
    app.cache
        .join("home-snapshots")
        .join(format!("{safe}.json"))
}

fn snapshot_identity(app: &App, source: &str) -> String {
    format!(
        "{source}|{}|{}|{}",
        app.pref_str("homeDimension"),
        app.pref_str("homeMedia"),
        app.pref("domainOrder")
    )
}

fn read_snapshot(app: &App, source: &str) -> Option<Value> {
    let raw = fs::read_to_string(snapshot_path(app, source)).ok()?;
    let data: Value = serde_json::from_str(&raw).ok()?;
    let saved = data["savedAt"].as_i64()?;
    let now = SystemTime::now().duration_since(UNIX_EPOCH).ok()?.as_secs() as i64;
    if now.saturating_sub(saved) > Duration::from_secs(15 * 60).as_secs() as i64
        || data["identity"].as_str() != Some(&snapshot_identity(app, source))
    {
        return None;
    }
    Some(data)
}

fn write_snapshot(app: &App, source: &str, state: &State, items: &[Value]) {
    if items.len() > 40 || items.iter().map(|v| v.to_string().len()).sum::<usize>() > 1024 * 1024 {
        return;
    }
    let path = snapshot_path(app, source);
    let Some(parent) = path.parent() else {
        return;
    };
    let _ = fs::create_dir_all(parent);
    let payload = json!({
        "savedAt": SystemTime::now().duration_since(UNIX_EPOCH).ok().map(|v| v.as_secs() as i64).unwrap_or(0),
        "identity": snapshot_identity(app, source),
        "items": items,
        "cursors": state.cursors,
        "finished": state.finished,
    });
    let tmp = path.with_extension("tmp");
    if fs::write(&tmp, payload.to_string()).is_ok() {
        // Linux replaces atomically. Windows-hosted checks use the same source
        // tree, where rename refuses an existing destination, so remove only
        // this cache file before publishing the bounded snapshot.
        let _ = fs::remove_file(&path);
        let _ = fs::rename(tmp, path);
    }
}

impl Shelf {
    fn restore_snapshot(self: &Rc<Self>, shell: &Rc<Shell>) {
        let source = string(&self.site, "key");
        let Some(data) = read_snapshot(&shell.app, &source) else {
            return;
        };
        let items = rows(&data["items"]);
        if items.is_empty() {
            return;
        }
        let mut st = self.state.borrow_mut();
        st.items = items.to_vec();
        st.finished = data["finished"] == true;
        st.cursors = rows(&data["cursors"]).to_vec();
        if st.cursors.is_empty() {
            st.cursors.push(Value::Null);
        }
        let restored_items = st.items.clone();
        let (w, h) = *st
            .size
            .get_or_insert_with(|| browse::card_dimensions(&self.site, items));
        drop(st);
        let covers = browse::Covers::default();
        for item in &restored_items {
            let id = string(item, "id");
            if id.is_empty() || !self.state.borrow_mut().seen.insert(id) {
                continue;
            }
            self.strip.append(&browse::build_work_card(
                shell, &self.site, item, w, h, false, &covers,
            ));
        }
        browse::load_source_covers(&shell.app, &self.scope, source, covers, Default::default());
    }

    fn ready(&self) -> bool {
        let st = self.state.borrow();
        let a = self.viewport.hadjustment();
        !st.finished
            && !st.paused
            && !st.retry.is_some_and(|at| at > Instant::now())
            && (st.seen.is_empty()
                || (a.page_size() > 0. && a.value() + a.page_size() >= a.upper() - 2.))
    }

    fn pause(self: &Rc<Self>, shell: &Shell, error: &str) {
        self.state.borrow_mut().paused = true;
        clear(&self.status);
        if !error.is_empty() {
            self.status.append(&dim_label(&shell.tr(error)));
        }
        let weak = Rc::downgrade(self);
        self.status.append(&button(
            &shell.tr(if error.is_empty() {
                "加载更多预览"
            } else {
                "重试"
            }),
            move || {
                if let Some(shelf) = weak.upgrade() {
                    let mut st = shelf.state.borrow_mut();
                    st.empty = 0;
                    st.paused = false;
                    st.failures = 0;
                    clear(&shelf.status);
                }
            },
        ));
    }

    fn fetch(self: &Rc<Self>, shell: &Rc<Shell>, page: &Page) {
        let source = string(&self.site, "key");
        let args = {
            let mut st = self.state.borrow_mut();
            st.started = Some(Instant::now());
            json!([self.site["entryFeed"]["key"], {"page": st.cursors.len()+1,
                "cursor":st.cursors.last(), "options":{}, "common":{}}])
        };
        loading(&self.status, &shell.app);
        let (s, shelf) = (shell.clone(), self.clone());
        let mut child = page.clone();
        child.scope = self.scope.clone();
        let parent = page.scope.clone();
        let token = parent.token();
        browse::read_mode(
            shell.clone(),
            child,
            source.clone(),
            park_ffi::BrowseMethod::Feed,
            args,
            false,
            move |response| {
                if !parent.current(&token) {
                    return;
                }
                clear(&shelf.status);
                let mut st = shelf.state.borrow_mut();
                st.started = None;
                let data = match response {
                    Ok(data) => data,
                    Err(e) => {
                        if matches!(e, "网络连接失败" | "请求超时") && st.failures < 2 {
                            st.retry = Some(
                                Instant::now() + Duration::from_millis([1500, 4000][st.failures]),
                            );
                            st.failures += 1;
                            return;
                        }
                        if matches!(
                            e,
                            "需要登录" | "访问受限，请在原站检查权限" | "站点验证暂未完成"
                        ) {
                            clear(&shelf.strip);
                            let _ = fs::remove_file(snapshot_path(&s.app, &source));
                            *st = State::default();
                        }
                        drop(st);
                        shelf.pause(&s, e);
                        return;
                    }
                };
                st.failures = 0;
                st.retry = None;
                if data["hasNext"] == true
                    && !data["cursor"].is_null()
                    && st.cursors.contains(&data["cursor"])
                {
                    drop(st);
                    shelf.pause(&s, "分页链接重复，请重试重新加载。");
                    return;
                }
                st.finished = data["hasNext"] != true;
                st.cursors.push(data["cursor"].clone());
                let items = rows(&data["sections"])
                    .iter()
                    .flat_map(|v| rows(&v["items"]))
                    .chain(rows(&data["items"]))
                    .filter(|item| {
                        let id = string(item, "id");
                        !id.is_empty() && !browse::blocked(&s, &source, item) && st.seen.insert(id)
                    })
                    .cloned()
                    .collect::<Vec<_>>();
                st.items.extend(items.iter().cloned());
                write_snapshot(&s.app, &source, &st, &st.items);
                if items.is_empty() {
                    st.empty += 1;
                    if st.finished && st.seen.is_empty() {
                        shelf.status.append(&dim_label(&s.tr("暂无内容")));
                    } else if !st.finished && st.empty >= 3 {
                        drop(st);
                        shelf.pause(&s, "");
                    }
                    return;
                }
                st.empty = 0;
                let (w, h) = *st
                    .size
                    .get_or_insert_with(|| browse::card_dimensions(&shelf.site, &items));
                let covers = browse::Covers::default();
                for item in items {
                    let card =
                        browse::build_work_card(&s, &shelf.site, &item, w, h, false, &covers);
                    shelf.strip.append(&card);
                }
                browse::load_source_covers(
                    &s.app,
                    &shelf.scope,
                    source,
                    covers,
                    Default::default(),
                );
            },
        );
    }
}
