use super::*;
use park_ffi::SiteDocumentSession;
use std::cell::Cell;

/// Called on the GTK thread after the worker has opened the capability in the core.
/// Only an explicit completion can resume the caller's original read.
pub fn open_site(
    parent: &gtk::ApplicationWindow,
    host: &Host,
    source: &str,
    session: Arc<SiteDocumentSession>,
    address: &str,
    login: bool,
    done_label: &str,
    finished: impl Fn(bool) + 'static,
) {
    let Ok(profile) = host.profile(source) else {
        return finished(false);
    };
    let Some(jar) = profile.cookie_manager() else {
        return finished(false);
    };
    if !session.allows(address.to_owned()) {
        return finished(false);
    }
    let Ok(headers) = session.request_headers() else {
        return finished(false);
    };
    let view = host.view(&profile, session.user_agent().as_deref());
    let start = Url::parse(address).ok();
    let guard = session.clone();
    let strict_origin = !headers.is_empty();
    policy(&view, move |uri| {
        guard.allows(uri.to_owned())
            && (!strict_origin
                || Url::parse(uri)
                    .ok()
                    .zip(start.as_ref())
                    .is_some_and(|(uri, start)| uri.origin() == start.origin()))
    });
    let done = gtk::Button::with_label(done_label);
    done.set_sensitive(false);
    let title = gtk::Label::new(None);
    title.set_ellipsize(gtk::pango::EllipsizeMode::Middle);
    let header = gtk::HeaderBar::new();
    header.set_title_widget(Some(&title));
    header.pack_end(&done);
    let window = gtk::Window::builder()
        .transient_for(parent)
        .destroy_with_parent(true)
        .modal(true)
        .default_width(940)
        .default_height(680)
        .child(&view)
        .build();
    window.set_titlebar(Some(&header));
    PROFILES.with_borrow_mut(|profiles| {
        profiles
            .windows
            .retain(|(_, _, weak)| weak.upgrade().is_some());
        profiles
            .windows
            .push((host.0.id, source.to_owned(), window.downgrade()));
    });
    let complete = Rc::new(RefCell::new(Some(finished)));
    let closing = Rc::new(Cell::new(false));
    let failure = Rc::new(Cell::new(false));
    view.connect_load_failed({
        let failure = failure.clone();
        move |_, _, _, _| {
            failure.set(true);
            false
        }
    });
    view.connect_load_changed({
        let done = done.clone();
        let session = session.clone();
        let closing = closing.clone();
        move |view, event| {
            let uri = view.uri().unwrap_or_default();
            title.set_label(
                Url::parse(&uri)
                    .ok()
                    .and_then(|u| u.host_str().map(String::from))
                    .as_deref()
                    .unwrap_or(""),
            );
            if event == webkit6::LoadEvent::Started {
                failure.set(false);
            }
            done.set_sensitive(
                !closing.get()
                    && !failure.get()
                    && event == webkit6::LoadEvent::Finished
                    && session.allows(uri.to_string()),
            );
        }
    });
    window.connect_close_request({
        let complete = complete.clone();
        let closing = closing.clone();
        let view = view.downgrade();
        move |_| {
            closing.set(true);
            if let Some(view) = view.upgrade() {
                view.stop_loading();
            }
            if let Some(f) = complete.take() {
                f(false);
            }
            glib::Propagation::Proceed
        }
    });
    done.connect_clicked({
        let view = view.downgrade();
        let window = window.downgrade();
        let jar = jar.clone();
        let session = session.clone();
        let closing = closing.clone();
        move |button| {
            if closing.replace(true) {
                return;
            }
            button.set_sensitive(false);
            let (Some(view), Some(window)) = (view.upgrade(), window.upgrade()) else {
                return;
            };
            let address = view.uri().unwrap_or_default().to_string();
            let agent = WebViewExt::settings(&view)
                .and_then(|s| s.user_agent())
                .unwrap_or_default()
                .to_string();
            let jar = jar.clone();
            let session = session.clone();
            let complete = complete.clone();
            glib::spawn_future_local(async move {
                let result = async {
                    let url = Url::parse(&address).map_err(|_| "BLOCKED")?;
                    let cookies = cookie_headers(&jar, &url).await?;
                    if complete.borrow().is_none()
                        || view.uri().as_deref() != Some(address.as_str())
                    {
                        return Err("CANCELLED");
                    }
                    gio::spawn_blocking(move || {
                        if login {
                            session.finish_login(address, cookies)
                        } else {
                            session.finish_verification(address, cookies, agent)
                        }
                    })
                    .await
                    .map_err(|_| "STORAGE")?
                    .map_err(|_| "STORAGE")
                }
                .await;
                if let Some(f) = complete.take() {
                    f(result.is_ok());
                }
                window.close();
            });
        }
    });
    let address = address.to_owned();
    let window_ref = window.downgrade();
    let session_ref = session.clone();
    glib::spawn_future_local(async move {
        let result = async {
            let seed = gio::spawn_blocking(move || session_ref.for_webview())
                .await
                .map_err(|_| "STORAGE")?
                .map_err(|_| "STORAGE")?;
            for cookie in seed {
                let url = Url::parse(&cookie.address).map_err(|_| "BLOCKED")?;
                if !session.allows(cookie.address) {
                    return Err("BLOCKED");
                }
                add_cookie(&jar, &url, &cookie.header).await?;
            }
            if closing.get() || !session.allows(address.clone()) {
                return Err("CANCELLED");
            }
            let request = webkit6::URIRequest::new(&address);
            if let Some(fields) = request.http_headers() {
                for (key, value) in headers {
                    fields.replace(&key, &value);
                }
            }
            view.load_request(&request);
            Ok(())
        }
        .await;
        if result.is_err() {
            if let Some(window) = window_ref.upgrade() {
                window.close();
            }
        }
    });
    window.present();
}
