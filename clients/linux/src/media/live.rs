use super::App;
use gtk::{gio, glib, prelude::*};
use park_ffi::{ChapterKey, ChatMessage, LiveChatOutput, Request};
use std::{
    cell::RefCell,
    rc::Rc,
    sync::{mpsc, Arc},
    time::Duration,
};

// Only the core sees the transport, subscription tokens and protocol state.
struct Output(mpsc::SyncSender<String>);

impl LiveChatOutput for Output {
    fn connected(&self) {
        let _ = self.0.try_send(String::new());
    }

    fn messages(&self, rows: Vec<ChatMessage>) {
        for row in rows {
            let line = if row.author.is_empty() {
                row.text
            } else {
                format!("{} · {}", row.author, row.text)
            };
            let _ = self.0.try_send(line);
        }
    }
}

pub(super) fn install(
    window: &gtk::ApplicationWindow,
    outer: &gtk::Box,
    app: &Rc<App>,
    key: &ChapterKey,
) {
    let service = app.service.clone();
    let source = key.source.clone();
    let work = key.work_id.clone();
    let weak = window.downgrade();
    let root = outer.downgrade();
    let app = app.clone();
    let request = Request::new();
    let cancel = request.clone();
    window.connect_unrealize(move |_| cancel.cancel());
    glib::spawn_future_local(async move {
        let lookup = service.clone();
        let site = source.clone();
        let available = gio::spawn_blocking(move || {
            let manifest = lookup.source_manifest(site, request).ok()?;
            let site: serde_json::Value = serde_json::from_str(&manifest).ok()?;
            Some(site["category"] == "live" && site["capabilities"]["liveChat"] == true)
        })
        .await;
        if !matches!(available, Ok(Some(true))) {
            return;
        }
        let (Some(window), Some(root)) = (weak.upgrade(), root.upgrade()) else {
            return;
        };
        if !window.is_visible() {
            return;
        }
        let button = gtk::ToggleButton::with_label(&app.tr("直播弹幕"));
        let message = gtk::Label::new(None);
        message.set_ellipsize(gtk::pango::EllipsizeMode::End);
        message.set_hexpand(true);
        let bar = gtk::Box::new(gtk::Orientation::Horizontal, 6);
        bar.append(&button);
        bar.append(&message);
        root.append(&bar);
        let active = Rc::new(RefCell::new(None::<Arc<Request>>));
        let toggle = button.downgrade();
        window.connect_is_active_notify(move |w| {
            if !w.is_active() {
                if let Some(toggle) = toggle.upgrade() {
                    toggle.set_active(false);
                }
            }
        });
        let running = active.clone();
        window.connect_unrealize(move |_| {
            if let Some(request) = running.take() {
                request.cancel();
            }
        });
        button.connect_toggled(move |toggle| {
            if let Some(request) = active.take() {
                request.cancel();
            }
            message.set_label("");
            toggle.set_label(&app.tr("直播弹幕"));
            if !toggle.is_active() {
                return;
            }
            message.set_label(&app.tr("弹幕连接中"));
            let request = Request::new();
            active.replace(Some(request.clone()));
            let service = service.clone();
            let (source, work) = (source.clone(), work.clone());
            let (output, rx) = mpsc::sync_channel(32);
            let token = request.clone();
            gio::spawn_blocking(move || {
                let _ = service.listen_live_chat(source, work, token, Box::new(Output(output)));
            });
            let (active, message, weak, app) = (
                active.clone(),
                message.clone(),
                toggle.downgrade(),
                app.clone(),
            );
            glib::timeout_add_local(Duration::from_millis(150), move || {
                if !active
                    .borrow()
                    .as_ref()
                    .is_some_and(|current| Arc::ptr_eq(current, &request))
                {
                    return glib::ControlFlow::Break;
                }
                match rx.try_recv() {
                    Ok(value) => message.set_label(&value),
                    Err(mpsc::TryRecvError::Disconnected) => {
                        if let Some(toggle) = weak.upgrade() {
                            toggle.set_active(false);
                            toggle.set_label(&app.tr("重试弹幕"));
                            message.set_label(&app.tr("弹幕连接失败"));
                        }
                        return glib::ControlFlow::Break;
                    }
                    Err(mpsc::TryRecvError::Empty) => (),
                }
                glib::ControlFlow::Continue
            });
        });
    });
}
