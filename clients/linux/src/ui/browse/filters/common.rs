use super::*;

fn allowed(v: &Value, side: &str) -> bool {
    v == true || rows(v).iter().any(|entry| entry == side)
}

pub(super) fn fields(c: &Catalog, body: &gtk::Box) -> impl Fn() -> UiResult<Value> {
    let caps = if c.query.borrow().is_empty() {
        rows(&c.manifest["feeds"])
            .iter()
            .find(|v| v["key"] == c.feed.borrow().as_str())
            .map(|v| &v["commonFilters"])
            .unwrap_or(&Value::Null)
    } else {
        &c.manifest["searchCommonFilters"]
    };
    let mut bounds = vec![];
    let mut order = vec![("", "")];
    let mut names = vec![c.shell.tr("默认")];
    let mut active = 0;
    let current = c.common.borrow();
    for (key, title) in [
        ("pages", "页数"),
        ("likes", "点赞数"),
        ("duration", "时长（秒）"),
        ("score", "分数"),
        ("favorites", "收藏数"),
    ] {
        let opt = &caps[key];
        if !opt.is_object() {
            continue;
        }
        for (side, caption) in [("min", "最小值"), ("max", "最大值")] {
            if !allowed(&opt["range"], side) {
                continue;
            }
            let entry = gtk::Entry::new();
            entry.set_placeholder_text(Some(&format!(
                "{} · {}",
                c.shell.tr(title),
                c.shell.tr(caption)
            )));
            if let Some(n) = current[key][side].as_i64() {
                entry.set_text(&n.to_string());
            }
            body.append(&entry);
            bounds.push((key, side, entry));
        }
        for (side, caption) in [("asc", "升序"), ("desc", "降序")] {
            if !allowed(&opt["sort"], side) {
                continue;
            }
            if current[key]["order"] == side {
                active = order.len();
            }
            order.push((key, side));
            names.push(format!("{} · {}", c.shell.tr(title), c.shell.tr(caption)));
        }
    }
    let choice = gtk::DropDown::from_strings(&names.iter().map(String::as_str).collect::<Vec<_>>());
    if order.len() > 1 {
        body.append(&label(&c.shell.tr("排序")));
        choice.set_selected(active as u32);
        body.append(&choice);
    }
    move || {
        let mut value = json!({});
        for (key, side, input) in &bounds {
            let text = input.text();
            if text.trim().is_empty() {
                continue;
            }
            let n = text.trim().parse::<i64>().map_err(|_| "请输入有效的整数")?;
            if n < 0 && *key != "score" {
                return Err("请输入有效的非负数");
            }
            if *side == "max" && value[*key]["min"].as_i64().is_some_and(|min| min > n) {
                return Err("最小值不能大于最大值");
            }
            value[*key][*side] = json!(n);
        }
        if let Some(&(key, side)) = order
            .get(choice.selected() as usize)
            .filter(|p| !p.0.is_empty())
        {
            value[key]["order"] = json!(side);
        }
        Ok(value)
    }
}
