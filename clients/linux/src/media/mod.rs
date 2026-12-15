mod downloads;
mod live;
mod mpris;
mod player;
mod sequence;
pub use sequence::paged_short_videos;
mod voice;

pub use downloads::{enqueue, enqueue_game, open_downloads, start_queue, stop_queue};
pub use player::open_video;
pub use voice::attachments;
pub use voice::open_voice;

use crate::app::App;
use gtk::prelude::*;
use std::path::Path;

fn settings(data: &Path) -> serde_json::Value {
    std::fs::read(data.join("park/settings.json"))
        .ok()
        .and_then(|raw| serde_json::from_slice(&raw).ok())
        .unwrap_or_default()
}

fn child(
    parent: &gtk::ApplicationWindow,
    title: &str,
    width: i32,
    height: i32,
) -> gtk::ApplicationWindow {
    let window = gtk::ApplicationWindow::builder()
        .transient_for(parent)
        .destroy_with_parent(true)
        .title(title)
        .default_width(width)
        .default_height(height)
        .build();
    window.set_application(parent.application().as_ref());
    let child = window.downgrade();
    parent.connect_close_request(move |_| {
        if let Some(window) = child.upgrade() {
            window.close();
        }
        gtk::glib::Propagation::Proceed
    });
    window
}

fn notice(parent: &gtk::ApplicationWindow, app: &App, message: &str) {
    let dialog = gtk::MessageDialog::builder()
        .transient_for(parent)
        .modal(true)
        .destroy_with_parent(true)
        .text(app.tr(message))
        .buttons(gtk::ButtonsType::Ok)
        .build();
    dialog.connect_response(|dialog, _| dialog.close());
    dialog.present();
}

pub fn is_blocked(app: &App, source: &str, item: &serde_json::Value) -> bool {
    use serde_json::Value;
    let mut tags = Vec::new();
    for t in item["tags"].as_array().into_iter().flatten() {
        if let Some(tag) = t.as_str() {
            tags.push(tag.to_owned());
        }
        for tag in t["tags"].as_array().into_iter().flatten() {
            if let Some(name) = tag["name"].as_str() {
                tags.push(format!(
                    "{}:{name}",
                    t["namespace"].as_str().unwrap_or_default()
                ));
            }
        }
    }
    let string = |key: &str| item[key].as_str().unwrap_or_default().to_owned();
    app.filter()
        .work_match(
            source.into(),
            string("id"),
            string("title"),
            tags,
            item["authors"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect(),
        )
        .is_some()
}
