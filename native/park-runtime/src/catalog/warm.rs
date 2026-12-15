use super::*;
use std::sync::mpsc;
use std::thread::{self, JoinHandle};
use std::time::Instant;

// 限制常驻工作线程数量，为并发突发调用保留全局 EngineLease 配额（CAPACITY=6）。
const MAX_WARM_SLOTS: usize = 4;
const IDLE_TTL: Duration = Duration::from_secs(180);

#[derive(Clone, PartialEq, Eq)]
pub(super) struct WarmSpec {
    pub(super) digest: String,
    pub(super) generation: Option<String>,
    pub(super) has_browser: bool,
}

pub(super) struct OpenSpec {
    pub(super) root: PathBuf,
    pub(super) key: String,
    pub(super) domains: Vec<String>,
    pub(super) chat_domains: Value,
    pub(super) confirmation: Value,
    pub(super) sessions: Arc<Sessions>,
    pub(super) transport: Arc<Transport>,
    pub(super) generation: Option<String>,
    pub(super) browser: Option<Arc<dyn BrowserTransport>>,
    pub(super) polyfills: String,
    pub(super) script: String,
}

struct Job {
    method: String,
    args: Vec<Value>,
    require_account: bool,
    call: Invocation,
    reply: mpsc::SyncSender<Result<Value, Error>>,
}

struct WarmEntry {
    id: u64,
    spec: WarmSpec,
    in_use: bool,
    last_used: Instant,
    tx: Option<mpsc::SyncSender<Job>>,
    thread: Option<JoinHandle<()>>,
}

#[derive(Default)]
struct WarmState {
    next_id: u64,
    entries: HashMap<String, WarmEntry>,
}

/// 按站点维度复用 QuickJS 运行时，保留插件会话内短时缓存并在闲置/变更/故障时安全回收。
#[derive(Default)]
pub(super) struct WarmPool {
    state: Arc<Mutex<WarmState>>,
}

impl WarmPool {
    pub(super) fn invoke(
        &self,
        spec: WarmSpec,
        open: &OpenSpec,
        method: &str,
        args: &[Value],
        require_account: bool,
        call: &Invocation,
    ) -> Result<Value, Error> {
        if let Some(tx) = self.checkout_existing(&open.key, &spec) {
            match Self::dispatch(tx.1, method, args, require_account, call) {
                Ok(outcome) => {
                    self.finish_existing(&open.key, tx.0, outcome.is_ok());
                    return outcome;
                }
                Err(()) => {
                    // 工作线程可能在签出瞬间因闲置超时退出；清理旧槽位后重建即可。
                    self.remove_and_join(&open.key, Some(tx.0));
                }
            }
        }

        if let Some((id, tx)) = self.spawn_worker(spec, open) {
            match Self::dispatch(tx, method, args, require_account, call) {
                Ok(outcome) => {
                    self.finish_existing(&open.key, id, outcome.is_ok());
                    return outcome;
                }
                Err(()) => {
                    self.remove_and_join(&open.key, Some(id));
                }
            }
        }

        // 常驻槽全忙时直接在当前线程一次性执行，不阻塞或抢占其他站点运行中的租约。
        let host = Rc::new(
            NativeHost::registered_with_browser(
                &open.root,
                &open.key,
                open.domains.clone(),
                open.chat_domains.clone(),
                &open.sessions,
                open.transport.clone(),
                open.generation.as_deref(),
                open.browser.clone(),
            )?
            .with_confirmation(open.confirmation.clone()),
        );
        let mut engine = SourceRuntime::open(
            &open.key,
            &open.script,
            &open.polyfills,
            &host.snapshot(),
            host,
            call.clone(),
            false,
        )?;
        let result = execute_on_runtime(&mut engine, method, args, require_account, call.clone());
        match result {
            Ok(value) => {
                engine.close(call.clone())?;
                Ok(value)
            }
            Err(err) => {
                drop(engine);
                Err(err)
            }
        }
    }

    pub(super) fn invalidate(&self, key: &str) {
        self.remove_and_join(key, None);
    }

    pub(super) fn invalidate_all(&self) {
        let mut entries = Vec::new();
        if let Ok(mut guard) = self.state.lock() {
            entries.extend(guard.entries.drain().map(|(_, v)| v));
        }
        join_entries(entries);
    }

    fn dispatch(
        tx: mpsc::SyncSender<Job>,
        method: &str,
        args: &[Value],
        require_account: bool,
        call: &Invocation,
    ) -> Result<Result<Value, Error>, ()> {
        let (reply, rx) = mpsc::sync_channel(1);
        let job = Job {
            method: method.to_owned(),
            args: args.to_vec(),
            require_account,
            call: call.clone(),
            reply,
        };
        if tx.send(job).is_err() {
            return Err(());
        }
        rx.recv().map_err(|_| ())
    }

    fn checkout_existing(
        &self,
        key: &str,
        spec: &WarmSpec,
    ) -> Option<(u64, mpsc::SyncSender<Job>)> {
        let mut stale = None;
        let out = {
            let mut guard = self.state.lock().ok()?;
            match guard.entries.get_mut(key) {
                Some(entry) if !entry.in_use && entry.spec == *spec => {
                    let tx = entry.tx.clone()?;
                    entry.in_use = true;
                    entry.last_used = Instant::now();
                    Some((entry.id, tx))
                }
                Some(_) => {
                    stale = guard.entries.remove(key);
                    None
                }
                None => None,
            }
        };
        if let Some(old) = stale {
            join_entries(vec![old]);
        }
        out
    }

    fn finish_existing(&self, key: &str, id: u64, ok: bool) {
        let mut retired = None;
        if let Ok(mut guard) = self.state.lock() {
            if ok {
                if let Some(entry) = guard.entries.get_mut(key) {
                    if entry.id == id {
                        entry.in_use = false;
                        entry.last_used = Instant::now();
                        return;
                    }
                }
            } else if guard.entries.get(key).is_some_and(|e| e.id == id) {
                retired = guard.entries.remove(key);
            }
        }
        if let Some(old) = retired {
            join_entries(vec![old]);
        }
    }

    fn remove_and_join(&self, key: &str, expected_id: Option<u64>) {
        let removed = self.state.lock().ok().and_then(|mut guard| {
            let matches = expected_id.map_or(true, |id| {
                guard.entries.get(key).is_some_and(|e| e.id == id)
            });
            if matches {
                guard.entries.remove(key)
            } else {
                None
            }
        });
        if let Some(entry) = removed {
            join_entries(vec![entry]);
        }
    }

    fn spawn_worker(
        &self,
        spec: WarmSpec,
        open: &OpenSpec,
    ) -> Option<(u64, mpsc::SyncSender<Job>)> {
        let mut to_stop = Vec::new();
        {
            let mut guard = self.state.lock().ok()?;
            let now = Instant::now();
            let expired: Vec<String> = guard
                .entries
                .iter()
                .filter(|(_, e)| !e.in_use && now.duration_since(e.last_used) >= IDLE_TTL)
                .map(|(k, _)| k.clone())
                .collect();
            for k in expired {
                if let Some(e) = guard.entries.remove(&k) {
                    to_stop.push(e);
                }
            }
            if guard.entries.len() >= MAX_WARM_SLOTS {
                if let Some(lru_key) = guard
                    .entries
                    .iter()
                    .filter(|(_, e)| !e.in_use)
                    .min_by_key(|(_, e)| e.last_used)
                    .map(|(k, _)| k.clone())
                {
                    if let Some(e) = guard.entries.remove(&lru_key) {
                        to_stop.push(e);
                    }
                }
            }
        }
        join_entries(to_stop);

        let mut guard = self.state.lock().ok()?;
        if guard.entries.len() >= MAX_WARM_SLOTS || guard.entries.contains_key(&open.key) {
            return None;
        }
        let id = guard.next_id;
        guard.next_id += 1;
        let (tx, rx) = mpsc::sync_channel::<Job>(1);
        let open_owned = OpenSpec {
            root: open.root.clone(),
            key: open.key.clone(),
            domains: open.domains.clone(),
            chat_domains: open.chat_domains.clone(),
            confirmation: open.confirmation.clone(),
            sessions: open.sessions.clone(),
            transport: open.transport.clone(),
            generation: open.generation.clone(),
            browser: open.browser.clone(),
            polyfills: open.polyfills.clone(),
            script: open.script.clone(),
        };
        let pool = self.state.clone();
        let key = open.key.clone();
        let thread = thread::Builder::new()
            .name(format!("park-src-{}", open.key))
            .spawn(move || worker_main(pool, key, id, open_owned, rx))
            .ok()?;
        guard.entries.insert(
            open.key.clone(),
            WarmEntry {
                id,
                spec,
                in_use: true,
                last_used: Instant::now(),
                tx: Some(tx.clone()),
                thread: Some(thread),
            },
        );
        Some((id, tx))
    }
}

impl Drop for WarmPool {
    fn drop(&mut self) {
        self.invalidate_all();
    }
}

fn join_entries(entries: Vec<WarmEntry>) {
    let mut handles = Vec::new();
    for mut entry in entries {
        drop(entry.tx.take());
        if let Some(handle) = entry.thread.take() {
            handles.push(handle);
        }
    }
    for handle in handles {
        let _ = handle.join();
    }
}

fn worker_main(
    pool: Arc<Mutex<WarmState>>,
    key: String,
    id: u64,
    open: OpenSpec,
    rx: mpsc::Receiver<Job>,
) {
    let mut runtime: Option<SourceRuntime> = None;
    loop {
        let job = match rx.recv_timeout(IDLE_TTL) {
            Ok(job) => job,
            Err(_) => break,
        };
        let result = match runtime.as_mut() {
            Some(engine) => execute_on_runtime(
                engine,
                &job.method,
                &job.args,
                job.require_account,
                job.call.clone(),
            ),
            None => {
                let opened = NativeHost::registered_with_browser(
                    &open.root,
                    &open.key,
                    open.domains.clone(),
                    open.chat_domains.clone(),
                    &open.sessions,
                    open.transport.clone(),
                    open.generation.as_deref(),
                    open.browser.clone(),
                )
                .map(|host| host.with_confirmation(open.confirmation.clone()))
                .and_then(|host| {
                    let host = Rc::new(host);
                    SourceRuntime::open(
                        &open.key,
                        &open.script,
                        &open.polyfills,
                        &host.snapshot(),
                        host,
                        job.call.clone(),
                        false,
                    )
                });
                match opened {
                    Ok(mut engine) => {
                        let out = execute_on_runtime(
                            &mut engine,
                            &job.method,
                            &job.args,
                            job.require_account,
                            job.call.clone(),
                        );
                        runtime = Some(engine);
                        out
                    }
                    Err(err) => Err(err),
                }
            }
        };
        let keep = result.is_ok() && runtime.as_ref().is_some_and(SourceRuntime::is_reusable);
        let _ = job.reply.send(result);
        if !keep {
            break;
        }
    }
    drop(runtime);
    if let Ok(mut guard) = pool.lock() {
        if guard
            .entries
            .get(&key)
            .is_some_and(|e| e.id == id && !e.in_use)
        {
            guard.entries.remove(&key);
        }
    }
}

fn execute_on_runtime(
    engine: &mut SourceRuntime,
    method: &str,
    args: &[Value],
    require_account: bool,
    call: Invocation,
) -> Result<Value, Error> {
    let result = if require_account {
        let status = engine.invoke("account.status", &[], call.clone())?;
        if status["ok"] != true {
            status
        } else if status["value"]["loggedIn"] != true {
            serde_json::json!({"ok": false, "error": {"code": "LOGIN_REQUIRED"}})
        } else {
            engine.invoke(method, args, call.clone())?
        }
    } else {
        engine.invoke(method, args, call.clone())?
    };
    engine.flush(call)?;
    Ok(result)
}
