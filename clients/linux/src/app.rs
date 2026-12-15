use crate::{browser::Host, media, ui};
use gtk::{gio, glib, prelude::*};
use park_ffi::{BundledScripts, ContentFilter, CopyCatalog, ProgressStore, Request, SourceService};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{
    cell::RefCell,
    fs, io,
    io::Write,
    os::unix::fs::{DirBuilderExt, PermissionsExt},
    path::{Component, Path, PathBuf},
    rc::Rc,
    sync::Arc,
};

fn lock_pin_path() -> std::path::PathBuf {
    glib::user_config_dir()
        .join("hentai-park")
        .join("app-lock.pin")
}

fn lock_pin_digest(pin: &str) -> io::Result<String> {
    let device_key = fs::read(glib::user_config_dir().join("hentai-park/device.key"))?;
    let mut digest = Sha256::new();
    digest.update(b"HentaiPark Linux app lock v1\0");
    digest.update(device_key);
    digest.update(pin.as_bytes());
    Ok(format!("{:x}", digest.finalize()))
}

pub fn has_lock_pin() -> bool {
    lock_pin_path().is_file()
}

pub fn verify_lock_pin(pin: &str) -> bool {
    lock_pin_digest(pin)
        .ok()
        .and_then(|expected| {
            fs::read_to_string(lock_pin_path())
                .ok()
                .map(|actual| (expected, actual))
        })
        .is_some_and(|(expected, actual)| {
            let actual = actual.trim().as_bytes();
            let expected = expected.as_bytes();
            if actual.len() != expected.len() {
                return false;
            }
            actual
                .iter()
                .zip(expected)
                .fold(0_u8, |difference, (left, right)| {
                    difference | (left ^ right)
                })
                == 0
        })
}

pub fn save_lock_pin(pin: &str) -> io::Result<()> {
    let folder = glib::user_config_dir().join("hentai-park");
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(&folder)?;
    let digest = lock_pin_digest(pin)?;
    let mut file = tempfile::NamedTempFile::new_in(&folder)?;
    file.as_file_mut().write_all(digest.as_bytes())?;
    file.as_file().sync_all()?;
    let mut permissions = file.as_file().metadata()?.permissions();
    permissions.set_mode(0o600);
    file.as_file().set_permissions(permissions)?;
    file.persist(lock_pin_path())
        .map(|_| ())
        .map_err(|e| e.error)
}

pub fn clear_lock_pin() -> io::Result<()> {
    match fs::remove_file(lock_pin_path()) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}

pub struct App {
    pub service: Arc<SourceService>,
    pub store: Arc<ProgressStore>,
    pub browser: Host,
    pub data: PathBuf,
    pub cache: PathBuf,
    filter: RefCell<Arc<ContentFilter>>,
    preferences: RefCell<Value>,
    pub exclusions: Rc<RefCell<Vec<Value>>>,
    pub geometry: Value,
    pub polyfills: String,
    copy: Arc<CopyCatalog>,
}

impl App {
    pub fn locale(&self) -> String {
        self.copy.locale()
    }
    pub fn tr(&self, key: &str) -> String {
        self.copy.text(key.into(), Default::default())
    }
    pub fn pref(&self, key: &str) -> Value {
        self.preferences.borrow()[key].clone()
    }
    pub fn pref_str(&self, key: &str) -> String {
        self.preferences.borrow()[key]
            .as_str()
            .unwrap_or_default()
            .to_owned()
    }
    pub fn pref_bool(&self, key: &str) -> bool {
        self.preferences.borrow()[key] == true
    }
    pub fn pref_i64(&self, key: &str) -> Option<i64> {
        self.preferences.borrow()[key].as_i64()
    }
    pub fn pref_u64(&self, key: &str) -> Option<u64> {
        self.preferences.borrow()[key].as_u64()
    }
    pub fn pref_f64(&self, key: &str) -> Option<f64> {
        self.preferences.borrow()[key].as_f64()
    }
    pub fn incognito(&self) -> bool {
        self.pref_bool("incognito")
    }
    pub fn data_saving(&self) -> bool {
        self.pref_str("dataSavingMode") == "super"
    }
    /// Any Android-compatible data-saver mode suppresses automatic home-feed
    /// work requests. The stricter `data_saving` check is reserved for the
    /// super mode's site-page search-only behavior.
    pub fn data_saver(&self) -> bool {
        self.pref_str("dataSavingMode") != "off"
    }
    pub fn download_dir(&self) -> PathBuf {
        let dir = self.pref_str("downloadDirectory");
        if dir.is_empty() {
            self.data.join("downloads")
        } else {
            PathBuf::from(dir)
        }
    }
    pub fn filter(&self) -> Arc<ContentFilter> {
        self.filter.borrow().clone()
    }
    pub fn set_pref_in_memory(&self, key: &str, value: Value) {
        let mut prefs = self.preferences.borrow_mut();
        if !prefs.is_object() {
            *prefs = serde_json::json!({});
        }
        prefs[key] = value;
    }
    pub fn apply_preferences(&self, updates: Vec<(String, Value)>) {
        let raw = {
            let mut prefs = self.preferences.borrow_mut();
            if !prefs.is_object() {
                *prefs = serde_json::json!({});
            }
            for (k, v) in updates {
                prefs[k] = v;
            }
            prefs.to_string()
        };
        if let Ok(next) = ContentFilter::new(raw) {
            *self.filter.borrow_mut() = next;
        }
        let mode = self.pref_i64("themeMode").unwrap_or(0);
        crate::ui::theme::apply(mode);
    }
}

struct Scripts(PathBuf);

impl BundledScripts for Scripts {
    fn asset(&self, name: String) -> Option<Vec<u8>> {
        let path = Path::new(&name);
        if !matches!(
            path.components().collect::<Vec<_>>().as_slice(),
            [Component::Normal(_)]
        ) || path.extension()? != "js"
        {
            return None;
        }
        fs::read(self.0.join(path)).ok()
    }
}

fn read_preferences(data: &Path) -> Result<Value, ()> {
    match fs::read(data.join("park/settings.json")) {
        Ok(bytes) => serde_json::from_slice(&bytes).map_err(|_| ()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(serde_json::json!({})),
        Err(_) => Err(()),
    }
}

pub(crate) fn assets() -> Result<PathBuf, ()> {
    let exe = std::env::current_exe().map_err(|_| ())?;
    let prefix = exe.parent().and_then(Path::parent).ok_or(())?;
    Ok(prefix.join("share/hentai-park"))
}

fn catalog(prefs: &Value) -> Arc<CopyCatalog> {
    let system = glib::language_names();
    let language = prefs["language"]
        .as_str()
        .filter(|v| !v.is_empty())
        .or_else(|| system.first().map(|s| s.split('.').next().unwrap_or("en")))
        .unwrap_or("en");
    CopyCatalog::new(language.into(), None).expect("built-in languages")
}

// Keep the device key outside the library and backup directories. Publish it atomically.
fn install_device_key() -> io::Result<()> {
    use std::io::{Read, Write};
    use std::os::unix::fs::PermissionsExt;
    let dir = glib::user_config_dir().join("hentai-park");
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(&dir)?;
    let path = dir.join("device.key");
    if !path.try_exists()? {
        let mut key = [0u8; 32];
        fs::File::open("/dev/urandom")?.read_exact(&mut key)?;
        let mut temp = tempfile::NamedTempFile::new_in(&dir)?;
        temp.write_all(&key)?;
        temp.as_file().sync_all()?;
        if let Err(error) = temp.persist_noclobber(&path) {
            if error.error.kind() != io::ErrorKind::AlreadyExists {
                return Err(error.error);
            }
        }
        fs::File::open(&dir)?.sync_all()?;
    }
    let info = fs::symlink_metadata(&path)?;
    if !info.is_file() || info.len() != 32 || info.permissions().mode() & 0o077 != 0 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    park_ffi::set_private_storage_key(fs::read(path)?)
        .map_err(|_| io::ErrorKind::InvalidData.into())
}

async fn initialize() -> Result<App, ()> {
    let data = glib::user_data_dir().join("hentai-park");
    let cache = glib::user_cache_dir().join("hentai-park");
    let root = data.clone();
    let tmp = cache.clone();
    gio::spawn_blocking(move || {
        install_device_key()?;
        for dir in [root, tmp] {
            fs::DirBuilder::new()
                .recursive(true)
                .mode(0o700)
                .create(dir)?;
        }
        io::Result::Ok(())
    })
    .await
    .map_err(|_| ())?
    .map_err(|_| ())?;
    // Recover any interrupted database and cookie transaction before consuming preferences.
    let recovery = Host::new(data.clone(), cache.clone(), "", false).map_err(|_| ())?;
    let support = data.clone();
    let (store, preferences, geometry) = gio::spawn_blocking(move || {
        crate::diagnostics::initialize(&support);
        let store = ProgressStore::open_library_with_browser(
            support.to_str().ok_or(())?.into(),
            Box::new(recovery),
        )
        .map_err(|_| ())?;
        let geometry = fs::read(glib::user_config_dir().join("hentai-park/window.json"))
            .ok()
            .and_then(|v| serde_json::from_slice(&v).ok())
            .unwrap_or(Value::Null);
        Ok((store, read_preferences(&support)?, geometry))
    })
    .await
    .map_err(|_| ())??;
    let proxy = preferences["proxy"].as_str().unwrap_or("").to_owned();
    let browser = Host::new(
        data.clone(),
        cache.clone(),
        &proxy,
        preferences["incognito"] == true,
    )
    .map_err(|_| ())?;
    let bridge = browser.clone();
    let root = data.clone();
    let tmp = cache.clone();
    let (service, polyfills) = gio::spawn_blocking(move || {
        let assets = assets()?;
        let sources = assets.join("sources");
        let script =
            fs::read_to_string(assets.join("runtime/park_polyfills.js")).map_err(|_| ())?;
        let index = fs::read_to_string(sources.join("index.json")).map_err(|_| ())?;
        let service = SourceService::new_with_browser(
            root.to_str().ok_or(())?.into(),
            tmp.to_str().ok_or(())?.into(),
            script.clone(),
            proxy,
            Vec::new(),
            Box::new(bridge),
        )
        .map_err(|_| ())?;
        service
            .load_bundled_plugins(index, Box::new(Scripts(sources)), Request::new())
            .map_err(|_| ())?;
        Ok((service, script))
    })
    .await
    .map_err(|_| ())??;
    let filter = ContentFilter::new(preferences.to_string()).map_err(|_| ())?;
    let copy = catalog(&preferences);
    let exclusions = Rc::new(RefCell::new(
        preferences["aggregateExcluded"]
            .as_array()
            .cloned()
            .unwrap_or_default(),
    ));
    Ok(App {
        service,
        store,
        browser,
        data,
        cache,
        filter: RefCell::new(filter),
        preferences: RefCell::new(preferences),
        exclusions,
        geometry,
        polyfills,
        copy,
    })
}

pub fn save_window(window: &gtk::ApplicationWindow) {
    let (width, height) = window.default_size();
    let value =
        serde_json::json!({"width":width,"height":height,"maximized":window.is_maximized()});
    let hold = window.application().map(|app| app.hold());
    glib::spawn_future_local(async move {
        let _guard = hold;
        let _ = gio::spawn_blocking(move || -> io::Result<()> {
            let folder = glib::user_config_dir().join("hentai-park");
            fs::DirBuilder::new()
                .recursive(true)
                .mode(0o700)
                .create(&folder)?;
            let mut file = tempfile::NamedTempFile::new_in(&folder)?;
            serde_json::to_writer(&mut file, &value)?;
            file.persist(folder.join("window.json"))?;
            Ok(())
        })
        .await;
    });
}

pub fn backup_if_due(app: &Rc<App>) {
    let store = app.store.clone();
    let path = app.data.join("backups");
    let guard = gio::Application::default().map(|application| application.hold());
    glib::spawn_future_local(async move {
        let _guard = guard;
        let _ = gio::spawn_blocking(move || {
            let stamp = glib::DateTime::now_local()
                .and_then(|d| d.format("%Y%m%d_%H%M%S"))
                .ok()?;
            store
                .automatic_backup_if_due(path.to_str()?.into(), stamp.into(), Request::new())
                .ok()
        })
        .await;
    });
}

fn enter(application: &gtk::Application, window: &gtk::ApplicationWindow, state: Rc<App>) {
    // The POSIX C locale is not a valid BCP 47 tag for a web application's Intl APIs.
    if let Some(context) = webkit6::WebContext::default() {
        context.set_preferred_languages(&[state.locale().as_str()]);
    }
    ui::theme::install(state.pref_i64("themeMode").unwrap_or(0));
    if state.copy.locale() == "ar" {
        gtk::Widget::set_default_direction(gtk::TextDirection::Rtl);
    }
    media::start_queue(&state);
    ui::open(application, state);
    window.close();
}

fn onboarding(application: gtk::Application, window: gtk::ApplicationWindow, state: Rc<App>) {
    ui::theme::install(state.pref_i64("themeMode").unwrap_or(0));
    let body = gtk::Box::new(gtk::Orientation::Vertical, 18);
    body.set_valign(gtk::Align::Center);
    body.set_margin_start(32);
    body.set_margin_end(32);
    let title = gtk::Label::new(Some("HentaiPark"));
    title.add_css_class("title-1");
    let message = gtk::Label::new(Some(&state.tr("这里的内容来自第三方站点，可能包含成人内容。继续前请确认：你已年满 18 周岁（或所在地区的法定成年年龄），并且在你所在的地区浏览此类内容是合法的。")));
    message.set_wrap(true);
    message.set_max_width_chars(54);
    let accept = gtk::Button::with_label(&state.tr("我已成年，继续"));
    accept.add_css_class("suggested-action");
    body.append(&title);
    body.append(&message);
    body.append(&accept);
    window.set_child(Some(&body));
    let weak_window = window.downgrade();
    accept.connect_clicked(move |button| {
        let Some(window) = weak_window.upgrade() else {
            return;
        };
        button.set_sensitive(false);
        let store = state.store.clone();
        let (application, state, button) = (application.clone(), state.clone(), button.clone());
        glib::spawn_future_local(async move {
            let result = gio::spawn_blocking(move || {
                store.save_preference("adultConfirmed".into(), "true".into())
            })
            .await;
            if !window.is_visible() {
                return;
            }
            if matches!(result, Ok(Ok(()))) {
                enter(&application, &window, state);
            } else {
                button.set_label(&state.tr("重试"));
                button.set_sensitive(true);
            }
        });
    });
}

pub fn run() -> glib::ExitCode {
    if std::env::args_os().nth(1).as_deref() == Some(std::ffi::OsStr::new("--version")) {
        println!("HentaiPark {}", env!("CARGO_PKG_VERSION"));
        return glib::ExitCode::SUCCESS;
    }
    let application = gtk::Application::builder()
        .application_id("io.github.twobirdsfly.HentaiPark")
        .build();
    application.connect_shutdown(|_| media::stop_queue());
    application.connect_activate(|application| {
        if let Some(window) = application.active_window() {
            window.present();
            return;
        }
        let window = gtk::ApplicationWindow::builder()
            .application(application)
            .title("HentaiPark")
            .default_width(650)
            .default_height(450)
            .build();
        window.set_icon_name(Some("io.github.twobirdsfly.HentaiPark"));
        let spinner = gtk::Spinner::new();
        spinner.set_halign(gtk::Align::Center);
        spinner.set_valign(gtk::Align::Center);
        spinner.start();
        window.set_child(Some(&spinner));
        window.present();
        let app = application.clone();
        glib::spawn_future_local(async move {
            let result = initialize().await;
            if !window.is_visible() {
                return;
            }
            match result.map(Rc::new) {
                Ok(state) if state.pref_bool("adultConfirmed") => enter(&app, &window, state),
                Ok(state) => onboarding(app, window, state),
                Err(()) => {
                    let label = catalog(&Value::Null).text("启动失败".into(), Default::default());
                    window.set_child(Some(&gtk::Label::new(Some(&label))));
                }
            }
        });
    });
    let result = application.run();
    crate::diagnostics::shutdown();
    result
}
