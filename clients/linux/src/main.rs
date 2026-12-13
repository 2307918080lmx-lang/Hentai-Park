#[cfg(target_os = "linux")]
mod app;
#[cfg(target_os = "linux")]
mod browser;
#[cfg(target_os = "linux")]
mod diagnostics;
#[cfg(target_os = "linux")]
mod media;
#[cfg(target_os = "linux")]
mod settings;
#[cfg(target_os = "linux")]
mod ui;

#[cfg(target_os = "linux")]
fn main() -> gtk::glib::ExitCode {
    app::run()
}

#[cfg(not(target_os = "linux"))]
fn main() {
    eprintln!("HentaiPark for Linux requires a Linux desktop.");
    std::process::exit(1);
}
