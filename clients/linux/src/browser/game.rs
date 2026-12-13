use super::*;
use park_ffi::OnlineGame;

pub fn open_game(
    parent: &gtk::ApplicationWindow,
    host: &Host,
    game: Arc<OnlineGame>,
    title: &str,
    error: &str,
) {
    let window = gtk::Window::builder()
        .title(title)
        .transient_for(parent)
        .destroy_with_parent(true)
        .modal(true)
        .default_width(960)
        .default_height(680)
        .build();
    let message = gtk::Label::new(Some(error));
    let spinner = gtk::Spinner::new();
    spinner.start();
    window.set_child(Some(&spinner));
    window.present();
    let host = host.clone();
    glib::spawn_future_local(async move {
        if mount(&window, &host, &game, message.label().as_str())
            .await
            .is_err()
        {
            window.set_child(Some(&message));
        }
    });
}

async fn mount(
    window: &gtk::Window,
    host: &Host,
    game: &Arc<OnlineGame>,
    error: &str,
) -> Result<()> {
    let address = game.url();
    if !game.allows_document(address.clone()) || !game.allows_resource(address.clone()) {
        return Err("BLOCKED");
    }
    let url = Url::parse(&address).map_err(|_| "BLOCKED")?;
    let domain = url.host_str().ok_or("BLOCKED")?.replace('.', r"\.");
    let filter = json!([
        {"trigger":{"url-filter":".*"},"action":{"type":"block"}},
        {"trigger":{"url-filter":format!("^https://{domain}/")},"action":{"type":"ignore-previous-rules"}},
        {"trigger":{"url-filter":"^data:"},"action":{"type":"ignore-previous-rules"}}
    ]);
    let game_host = Host::new(
        host.0.data.join("games"),
        host.0.cache.join("games"),
        host.0.proxy.as_ref().map(Url::as_str).unwrap_or_default(),
        host.0.private,
    )?;
    let profile = game.profile_name();
    let store = webkit6::UserContentFilterStore::new(
        host.0.cache.join("game-filters").to_str().ok_or("CONFIG")?,
    );
    let compiled = store
        .save_future(
            &profile,
            &glib::Bytes::from_owned(filter.to_string().into_bytes()),
        )
        .await
        .map_err(|_| "CONFIG")?;
    if !window.is_visible() {
        return Err("CANCELLED");
    }
    let session = game_host.profile(&profile)?;
    let view = game_host.view(&session, None);
    let guard = game.clone();
    policy(&view, move |uri| guard.allows_document(uri.to_owned()));
    view.user_content_manager()
        .ok_or("CONFIG")?
        .add_filter(&compiled);
    let key = (game_host.0.id, profile);
    window.connect_unrealize(move |_| {
        PROFILES.with_borrow_mut(|profiles| {
            profiles.sessions.remove(&key);
        });
    });
    window.set_child(Some(&view));
    let weak = view.downgrade();
    window.connect_close_request(move |_| {
        if let Some(view) = weak.upgrade() {
            view.stop_loading();
        }
        glib::Propagation::Proceed
    });
    if let Some(player) = game.player() {
        let movie = game.movie();
        if !game.allows_resource(player.clone())
            || !game.allows_resource(movie.clone())
            || [&player, &movie]
                .iter()
                .any(|v| Url::parse(v).map_or(true, |u| u.origin() != url.origin()))
        {
            return Err("BLOCKED");
        }
        let args = json!([player, movie, error])
            .to_string()
            .replace('<', r"\u003c");
        let html = include_str!("ruffle.html").replace("__PARK_ARGUMENTS__", &args);
        view.load_html(&html, Some(&address));
    } else {
        view.load_uri(&address);
    }
    view.grab_focus();
    Ok(())
}
