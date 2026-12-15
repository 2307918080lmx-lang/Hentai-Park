use super::*;
use park_media::hls::{recording::Capture, HlsClient};
use park_storage::recordings::Recording;
use std::sync::atomic::{AtomicBool, Ordering};

/// 播放和录制共享宿主本次 videos 调用的授权；此对象没有公开构造方法。
#[derive(Object)]
pub struct HostLiveGrant {
    lines: Arc<VideoLines>,
    work: String,
    armed: AtomicBool,
}

#[uniffi::export]
pub fn host_live_lines(
    key: ChapterKey,
    manifest: String,
    entries: String,
    cache_directory: String,
    proxy: String,
    system_roots: Vec<Vec<u8>>,
    request: Arc<Request>,
) -> Result<Arc<HostLiveGrant>> {
    if key.work_id.is_empty() || key.chapter_id != "_" {
        return Err(SourceFailure::Unsupported);
    }
    let lines = host_video::host_lines(
        key.source,
        manifest,
        entries,
        cache_directory,
        proxy,
        system_roots,
        None,
        true,
        &request,
    )?;
    Ok(Arc::new(HostLiveGrant {
        lines,
        work: key.work_id,
        armed: false.into(),
    }))
}

#[uniffi::export]
impl HostLiveGrant {
    pub fn options(&self) -> Vec<VideoLine> {
        self.lines.options()
    }
    pub fn preferred_index(&self) -> u32 {
        host_video::preferred_line(&self.lines.grant).unwrap_or(0) as u32
    }
    pub fn play(&self, index: i32, request: Arc<Request>) -> Result<Arc<PlaybackSession>> {
        self.lines.play(index, request)
    }
    pub fn create_host_recording(
        &self,
        store: Arc<ProgressStore>,
        index: u32,
        title: String,
        default_directory: String,
        request: Arc<Request>,
    ) -> Result<Arc<HostLiveRecording>> {
        if request.cancelled.is_cancelled() {
            return Err(SourceFailure::Cancelled);
        }
        let line = self
            .lines
            .grant
            .get(index as usize)
            .filter(|g| g.hls)
            .ok_or(SourceFailure::Unsupported)?;
        let host = &self.lines.host;
        let partition = host
            .sessions
            .partition(&self.lines.owner, Purpose::Media)
            .map_err(|_| SourceFailure::Storage)?;
        let client = HlsClient::new_with_browser(
            host.transport.clone(),
            partition,
            line.clone(),
            self.lines.owner.clone(),
            host.browser.clone(),
        )?;
        if client.audio_url().is_some() {
            return Err(SourceFailure::Unsupported);
        }
        if self.armed.swap(true, Ordering::SeqCst) {
            return Err(SourceFailure::Unsupported);
        }
        let recording = match recordings::allocate(
            &store,
            &self.lines.owner,
            &self.work,
            &title,
            &default_directory,
            &request,
        ) {
            Ok(recording) => recording,
            Err(error) => {
                self.armed.store(false, Ordering::SeqCst);
                return Err(error);
            }
        };
        Ok(Arc::new(HostLiveRecording {
            recording,
            client,
            runtime: host.runtime.clone(),
            used: false.into(),
        }))
    }
}

#[derive(Object)]
pub struct HostLiveRecording {
    recording: Recording,
    client: HlsClient,
    runtime: Arc<tokio::runtime::Runtime>,
    used: AtomicBool,
}

#[uniffi::export]
impl HostLiveRecording {
    pub fn id(&self) -> String {
        self.recording.id.clone()
    }

    /// 交接后不再依赖播放器。路线失效交回宿主重新授权，不以旧地址重开采集。
    pub fn capture(&self, request: Arc<Request>) -> Result<()> {
        if self.used.swap(true, Ordering::SeqCst) {
            return Err(SourceFailure::Unsupported);
        }
        let (mut seconds, mut bytes) = (0., 0);
        let result = if request.cancelled.is_cancelled() {
            Ok(())
        } else {
            let run = self.runtime.block_on(Capture::default().follow(
                &self.client,
                &self.recording.directory,
                &request.cancelled,
                |s, b| {
                    seconds = s;
                    bytes = b;
                    self.recording
                        .update(s, b, "recording")
                        .map_err(|_| park_media::Error::Storage)
                },
            ));
            match run {
                Err(park_media::Error::Cancelled) if request.cancelled.is_cancelled() => Ok(()),
                other => other.map_err(SourceFailure::from),
            }
        };
        self.recording
            .update(
                seconds,
                bytes,
                if result.is_ok() { "finished" } else { "failed" },
            )
            .map_err(|_| SourceFailure::Storage)?;
        result
    }
}
