use super::*;
use std::collections::BTreeMap;
use std::time::Duration;

struct Tile {
    position: i32,
    body: gtk::Box,
    picture: gtk::Picture,
    status: gtk::Box,
    scope: Scope,
    started: Cell<bool>,
}

impl Tile {
    fn unload(&self) {
        self.scope.cancel();
        self.picture.set_paintable(gdk::Paintable::NONE);
        self.picture.set_alternative_text(None);
        clear(&self.status);
        self.started.set(false);
    }

    fn load(self: &Rc<Self>, images: Arc<ChapterImages>, app: Rc<App>) {
        if self.started.replace(true) {
            return;
        }
        loading(&self.status, &app);
        let tile = self.clone();
        let index = self.position;
        self.scope.run(
            move |r| {
                Pixels::decode(
                    images
                        .image(index, false, false, r)
                        .map_err(|_| "加载失败")?,
                    false,
                )
            },
            move |result| {
                clear(&tile.status);
                match result {
                    Ok(pixels) => {
                        tile.picture.set_alternative_text(Some(&pixels.metadata));
                        let (w, h) = (pixels.width, pixels.height);
                        tile.picture.set_paintable(Some(&pixels.texture()));
                        // Preserve the allocation after eviction so the scrollbar does not jump.
                        let width = tile.body.width().max(1) as i64;
                        tile.picture.set_height_request(
                            (width * i64::from(h) / i64::from(w)).clamp(1, i64::from(i32::MAX))
                                as i32,
                        );
                    }
                    Err(key) => {
                        let retry = tile.clone();
                        failure(&tile.status, &app, key, move || retry.unload());
                    }
                }
            },
        );
    }
}

pub(super) fn show(
    window: gtk::Window,
    content: gtk::Box,
    scope: Scope,
    app: Rc<App>,
    key: ChapterKey,
    title: String,
    images: Arc<ChapterImages>,
    start: i64,
    offline: bool,
) {
    clear(&content);
    let count = images.count();
    let start = start.clamp(0, i64::from(count - 1)) as u32;
    let toolbar = row(6);
    margins(&toolbar, 6);
    let mode = app.tr("左右翻页（从左到右）");
    let (w, c, s, a, k, t) = (
        window.clone(),
        content.clone(),
        scope.clone(),
        app.clone(),
        key.clone(),
        title.clone(),
    );
    toolbar.append(&button(&mode, move || {
        switch_mode(
            w.clone(),
            c.clone(),
            s.clone(),
            a.clone(),
            k.clone(),
            t.clone(),
            offline,
            1,
        )
    }));
    let index_label = label(&format!("{} / {count}", start + 1));
    toolbar.append(&index_label);
    content.append(&toolbar);
    let status = column(2);
    content.append(&status);
    let items = gtk::StringList::new(&[]);
    for index in 0..count {
        items.append(&index.to_string());
    }
    let bound = Rc::new(RefCell::new(BTreeMap::<i32, Rc<Tile>>::new()));
    let factory = gtk::SignalListItemFactory::new();
    let entries = bound.clone();
    factory.connect_bind(move |_, object| {
        let item = object.downcast_ref::<gtk::ListItem>().unwrap();
        let position = item.position() as i32;
        let picture = gtk::Picture::new();
        picture.set_can_shrink(true);
        picture.set_hexpand(true);
        picture.set_height_request(640);
        let body = column(0);
        let status = column(2);
        body.append(&picture);
        body.append(&status);
        item.set_child(Some(&body));
        entries.borrow_mut().insert(
            position,
            Rc::new(Tile {
                position,
                body,
                picture,
                status,
                scope: Scope::default(),
                started: Cell::new(false),
            }),
        );
    });
    let entries = bound.clone();
    factory.connect_unbind(move |_, object| {
        let item = object.downcast_ref::<gtk::ListItem>().unwrap();
        if let Some(tile) = entries.borrow_mut().remove(&(item.position() as i32)) {
            tile.unload();
        }
        item.set_child(gtk::Widget::NONE);
    });
    let list = gtk::ListView::new(Some(gtk::NoSelection::new(Some(items))), Some(factory));
    let scroll = gtk::ScrolledWindow::builder()
        .vexpand(true)
        .child(&list)
        .hscrollbar_policy(gtk::PolicyType::Never)
        .build();
    content.append(&scroll);
    let weak_list = list.downgrade();
    let weak = scroll.downgrade();
    let entries = bound.clone();
    let mut last = -1;
    let mut restoring = start > 0;
    glib::timeout_add_local(Duration::from_millis(160), move || {
        let Some(scroll) = weak.upgrade().filter(|w| w.is_mapped()) else {
            return glib::ControlFlow::Break;
        };
        let height = scroll.height() as f32;
        let cursor = height * 0.45;
        // A bound row can still be outside the viewport. Align the saved row after
        // the initial GTK allocation and once more after its real height is known.
        if restoring {
            if let Some(tile) = entries.borrow().get(&(start as i32)) {
                tile.load(images.clone(), app.clone());
                if let Some(rect) = tile.body.compute_bounds(&scroll) {
                    let adjustment = scroll.vadjustment();
                    adjustment.set_value(adjustment.value() + f64::from(rect.y()));
                    if tile.picture.paintable().is_some() {
                        restoring = false;
                    }
                }
            } else if let Some(list) = weak_list.upgrade() {
                list.scroll_to(start, gtk::ListScrollFlags::NONE, None);
            }
            if restoring {
                return glib::ControlFlow::Continue;
            }
        }
        for tile in entries.borrow().values() {
            let Some(rect) = tile.body.compute_bounds(&scroll) else {
                continue;
            };
            let y = rect.y();
            let bottom = y + rect.height();
            if bottom < -height * 0.5 || y > height * 1.5 {
                if tile.started.get() {
                    tile.unload();
                }
                continue;
            }
            tile.load(images.clone(), app.clone());
            if y <= cursor
                && bottom > cursor
                && tile.picture.paintable().is_some()
                && last != tile.position
            {
                last = tile.position;
                index_label.set_text(&format!("{} / {count}", last + 1));
                save_position(&app, &key, &title, last.into(), count.into(), &status);
            }
        }
        glib::ControlFlow::Continue
    });
    let entries = bound.clone();
    scroll.connect_unmap(move |_| {
        for tile in entries.borrow().values() {
            tile.unload();
        }
    });
}
