//! The journal accepts typed failures only. No plugin strings or URLs are collected.
use crate::app::App;
use gtk::{glib, prelude::*};
use park_ffi::SourceFailure;
use std::{collections::VecDeque, sync::Mutex};

use serde_json::json;
use std::{
    fs,
    io::{self, BufRead, BufReader, Write},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc,
    },
    thread,
    time::Duration,
};
static LOG: Mutex<VecDeque<String>> = Mutex::new(VecDeque::new());
static DEBUG: AtomicBool = AtomicBool::new(false);
static NEXT: AtomicBool = AtomicBool::new(false);
static KEEP: AtomicBool = AtomicBool::new(false);
enum Command {
    Entry(String),
    Preferences(bool, bool),
    Export(PathBuf, futures_channel::oneshot::Sender<io::Result<()>>),
    Clear(futures_channel::oneshot::Sender<io::Result<()>>),
    Stop,
}
struct Writer {
    send: mpsc::SyncSender<Command>,
    task: thread::JoinHandle<()>,
}
static WRITER: Mutex<Option<Writer>> = Mutex::new(None);

pub fn initialize(data: &Path) {
    let folder = data.join("diagnostics");
    if fs::create_dir_all(&folder).is_err() {
        return;
    }
    let config = folder.join("log_preferences.json");
    let flags: serde_json::Value = fs::read(&config)
        .ok()
        .and_then(|b| serde_json::from_slice(&b).ok())
        .unwrap_or_default();
    let keep = flags["persistent"] == true;
    KEEP.store(keep, Ordering::Relaxed);
    if !keep && purge(&folder).is_err() {
        return;
    }
    if flags["next"] == true && preferences(&folder, keep, false).is_ok() {
        DEBUG.store(true, Ordering::Relaxed);
    }
    let (send, rx) = mpsc::sync_channel(4096);
    if let Ok(task) = thread::Builder::new()
        .name("diagnostics".into())
        .spawn(move || writer(folder, rx, keep))
    {
        *WRITER.lock().unwrap() = Some(Writer { send, task });
        entry(json!({"event":"source","stage":"open","outcome":"started"}));
    }
}

fn preferences(dir: &Path, keep: bool, next: bool) -> io::Result<()> {
    let tmp = tempfile::NamedTempFile::new_in(dir)?;
    serde_json::to_writer(tmp.as_file(), &json!({"persistent":keep,"next":next}))?;
    tmp.persist(dir.join("log_preferences.json"))?;
    Ok(())
}

fn purge(dir: &Path) -> io::Result<()> {
    for i in 0..20 {
        match fs::remove_file(dir.join(format!("run-{i}.jsonl"))) {
            Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e),
            _ => (),
        }
    }
    Ok(())
}

// Validate rotated records again. Disk content is not trusted input for an export.
fn safe_line(line: &str) -> Option<serde_json::Value> {
    if line.len() > 512 {
        return None;
    }
    let row: serde_json::Value = serde_json::from_str(line).ok()?;
    let time = row["time"].as_u64()?;
    let mut out = json!({"event":"source","time":time});
    if row["event"] != "source" {
        return None;
    }
    if let Some(code) = row["code"].as_str() {
        if !matches!(
            code,
            "NETWORK"
                | "TIMEOUT"
                | "BLOCKED"
                | "CANCELLED"
                | "UNSUPPORTED"
                | "LOGIN_REQUIRED"
                | "CONFIG"
                | "CONFIRM_REQUIRED"
                | "PARSE"
                | "UNKNOWN"
        ) {
            return None;
        }
        out["code"] = json!(code);
    } else if row["level"] == "debug" {
        let outcome = row["outcome"].as_str()?;
        if !matches!(outcome, "success" | "cancelled" | "failure") {
            return None;
        }
        out["level"] = json!("debug");
        out["outcome"] = json!(outcome);
        out["elapsedMs"] = json!(row["elapsedMs"].as_u64()?);
    } else {
        match (row["stage"].as_str()?, row["outcome"].as_str()?) {
            ("open", "started") | ("close", "complete") => {
                out["stage"] = row["stage"].clone();
                out["outcome"] = row["outcome"].clone();
            }
            _ => return None,
        }
    }
    Some(out)
}

fn snapshot(dir: &Path, destination: &Path) -> io::Result<()> {
    let parent = destination.parent().ok_or(io::ErrorKind::InvalidInput)?;
    if parent.canonicalize()?.starts_with(dir.canonicalize()?) {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let mut tmp = tempfile::NamedTempFile::new_in(parent)?;
    {
        let mut out = io::BufWriter::new(tmp.as_file_mut());
        for part in (0..20).rev() {
            let path = dir.join(format!("run-{part}.jsonl"));
            let meta = match fs::symlink_metadata(&path) {
                Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                rest => rest?,
            };
            if !meta.is_file() || meta.len() > 6 * 1024 * 1024 {
                return Err(io::ErrorKind::InvalidData.into());
            }
            for line in BufReader::new(fs::File::open(path)?).lines() {
                if let Some(value) = safe_line(&line?) {
                    writeln!(out, "{value}")?;
                }
            }
        }
        out.flush()?;
    }
    tmp.as_file().sync_all()?;
    tmp.persist(destination)?;
    Ok(())
}
fn append(dir: &Path, batch: &mut String, keep: bool) -> io::Result<()> {
    if batch.is_empty() {
        return Ok(());
    }
    let file = |i| dir.join(format!("run-{i}.jsonl"));
    let (parts, size) = if keep {
        (20, 5 * 1024 * 1024)
    } else {
        (2, 1024 * 1024)
    };
    let current = match fs::symlink_metadata(file(0)) {
        Ok(meta) if meta.is_file() => meta.len(),
        Ok(_) => return Err(io::ErrorKind::InvalidData.into()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => 0,
        Err(e) => return Err(e),
    };
    if current + batch.len() as u64 > size {
        for i in (1..parts).rev() {
            if let Err(e) = fs::rename(file(i - 1), file(i)) {
                if e.kind() != io::ErrorKind::NotFound {
                    return Err(e);
                }
            }
        }
    }
    let mut log = fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(file(0))?;
    let before = log.metadata()?.len();
    if let Err(e) = log.write_all(batch.as_bytes()) {
        let _ = log.set_len(before);
        return Err(e);
    }
    batch.clear();
    Ok(())
}
fn writer(dir: PathBuf, rx: mpsc::Receiver<Command>, mut keep: bool) {
    let mut batch = String::new();
    let mut count = 0;
    let mut start = std::time::Instant::now();
    loop {
        let delay = Duration::from_millis(250).saturating_sub(start.elapsed());
        match rx.recv_timeout(delay) {
            Ok(Command::Entry(line)) => {
                // A persistent disk error must not make the retry buffer grow without bound.
                if batch.len() + line.len() <= 512 * 1024 {
                    batch.push_str(&line);
                }
                count += 1;
                if count < 512 && !delay.is_zero() {
                    continue;
                }
            }
            Ok(Command::Preferences(persistent, next)) => {
                if keep && !persistent {
                    let _ = purge(&dir);
                    batch = LOG
                        .lock()
                        .map(|log| log.iter().cloned().collect())
                        .unwrap_or_default();
                }
                keep = persistent;
                let _ = preferences(&dir, keep, next);
            }
            Ok(Command::Export(path, reply)) => {
                let _ =
                    reply.send(append(&dir, &mut batch, keep).and_then(|_| snapshot(&dir, &path)));
            }
            Ok(Command::Clear(reply)) => {
                batch.clear();
                if let Ok(mut log) = LOG.lock() {
                    log.clear();
                }
                let _ = reply.send(purge(&dir));
            }
            Ok(Command::Stop) | Err(mpsc::RecvTimeoutError::Disconnected) => {
                let _ = append(&dir, &mut batch, keep);
                break;
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {}
        }
        let _ = append(&dir, &mut batch, keep);
        count = 0;
        start = std::time::Instant::now();
    }
}
pub fn shutdown() {
    entry(json!({"event":"source","stage":"close","outcome":"complete"}));
    let task = WRITER.lock().unwrap().take();
    if let Some(task) = task {
        let _ = task.send.send(Command::Stop);
        let _ = task.task.join();
    }
}

fn entry(mut value: serde_json::Value) {
    value["time"] = json!(std::time::UNIX_EPOCH
        .elapsed()
        .unwrap_or_default()
        .as_millis());
    let line = format!("{value}\n");
    if let Ok(mut journal) = LOG.lock() {
        if journal.len() >= 2000 {
            journal.pop_front();
        }
        journal.push_back(line.clone());
    }
    if let Some(writer) = WRITER.lock().unwrap().as_ref() {
        let _ = writer.send.try_send(Command::Entry(line));
    }
}

pub fn timing(duration: Duration, current: bool, ok: bool) {
    if DEBUG.load(Ordering::Relaxed) {
        let outcome = if !current {
            "cancelled"
        } else if ok {
            "success"
        } else {
            "failure"
        };
        entry(
            json!({"level":"debug","event":"source","outcome":outcome,"elapsedMs":duration.as_millis()}),
        );
    }
}

pub fn record(error: &SourceFailure) {
    use SourceFailure::*;
    let code = match error {
        Connection | Dns | Network => "NETWORK",
        ReceiveTimeout | Timeout => "TIMEOUT",
        FirewallBlocked | AccessDenied => "BLOCKED",
        Cancelled => "CANCELLED",
        Unsupported => "UNSUPPORTED",
        LoginRequired => "LOGIN_REQUIRED",
        Configuration => "CONFIG",
        ConfirmationRequired => "CONFIRM_REQUIRED",
        Parse => "PARSE",
        Storage | Limit | Unavailable | NotFound => "UNKNOWN",
    };
    entry(json!({"event":"source","code":code}));
}

fn report() -> String {
    let Ok(log) = LOG.lock() else {
        return String::new();
    };
    log.iter().rev().cloned().collect()
}

pub fn controls(body: &gtk::Box, win: &gtk::Window, app: &App, status: &gtk::Label) {
    for (name, flag) in [
        ("长效日志", &KEEP),
        ("仅本次开启", &DEBUG),
        ("仅下次开启", &NEXT),
    ] {
        let caption = if name == "长效日志" {
            app.tr(name)
        } else {
            format!("{} · {}", app.tr("debug 日志"), app.tr(name))
        };
        let check = gtk::CheckButton::with_label(&caption);
        check.set_active(flag.load(Ordering::Relaxed));
        check.connect_toggled(move |c| {
            flag.store(c.is_active(), Ordering::Relaxed);
            if let Some(w) = WRITER.lock().unwrap().as_ref() {
                let _ = w.send.try_send(Command::Preferences(
                    KEEP.load(Ordering::Relaxed),
                    NEXT.load(Ordering::Relaxed),
                ));
            }
        });
        body.append(&check);
    }
    let journal = gtk::Expander::new(Some(&app.tr("运行日志")));
    let text = gtk::Label::new(None);
    text.set_selectable(true);
    let frame = gtk::ScrolledWindow::builder()
        .min_content_height(130)
        .child(&text)
        .build();
    journal.set_child(Some(&frame));
    let empty = app.tr("暂无内容");
    let display = text.clone();
    journal.connect_expanded_notify(move |exp| {
        if exp.is_expanded() {
            let log = report();
            text.set_label(if log.is_empty() { &empty } else { &log });
        }
    });
    body.append(&journal);
    let clear = gtk::Button::with_label(&format!("{} · {}", app.tr("清空"), app.tr("运行日志")));
    let confirm = gtk::AlertDialog::builder()
        .message(clear.label().unwrap_or_default())
        .buttons([app.tr("取消"), app.tr("清空")])
        .cancel_button(0)
        .default_button(0)
        .build();
    let (parent, msg, ok, error) = (
        win.downgrade(),
        status.clone(),
        app.tr("完成"),
        app.tr("操作失败，请重试"),
    );
    clear.connect_clicked(move |_| {
        let Some(parent) = parent.upgrade() else {
            return;
        };
        let (msg, ok, error, display, confirm) = (
            msg.clone(),
            ok.clone(),
            error.clone(),
            display.clone(),
            confirm.clone(),
        );
        glib::spawn_future_local(async move {
            if confirm.choose_future(Some(&parent)).await != Ok(1) {
                return;
            }
            let (tx, rx) = futures_channel::oneshot::channel();
            let queued = WRITER.lock().ok().is_some_and(|w| {
                w.as_ref()
                    .is_some_and(|w| w.send.try_send(Command::Clear(tx)).is_ok())
            });
            if queued && matches!(rx.await, Ok(Ok(()))) {
                display.set_label("");
                msg.set_label(&ok);
            } else {
                msg.set_label(&error);
            }
        });
    });
    body.append(&clear);
    let export = gtk::Button::with_label(&app.tr("导出诊断日志"));
    let (win, status, failure, ok) = (
        win.downgrade(),
        status.clone(),
        app.tr("日志导出失败"),
        app.tr("已保存"),
    );
    export.connect_clicked(move |_| {
        let Some(win) = win.upgrade() else { return };
        let (status, failure, ok) = (status.clone(), failure.clone(), ok.clone());
        glib::spawn_future_local(async move {
            let chooser = gtk::FileDialog::builder()
                .initial_name("hentaipark.log")
                .build();
            let Ok(file) = chooser.save_future(Some(&win)).await else {
                return;
            };
            let Some(path) = file.path() else {
                status.set_label(&failure);
                return;
            };
            let (tx, rx) = futures_channel::oneshot::channel();
            let queued = WRITER.lock().ok().is_some_and(|w| {
                w.as_ref()
                    .is_some_and(|w| w.send.try_send(Command::Export(path, tx)).is_ok())
            });
            let saved = queued && matches!(rx.await, Ok(Ok(())));
            status.set_label(if saved { &ok } else { &failure });
        });
    });
    body.append(&export);
}
