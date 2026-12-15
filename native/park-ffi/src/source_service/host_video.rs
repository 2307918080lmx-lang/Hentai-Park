use super::*;
use serde_json::Value;

/// 桌面插件宿主已完成一次 videos 调用。授权来自同一运行实例的清单。
#[uniffi::export]
pub fn open_host_video(
    source: String,
    manifest: String,
    entries: String,
    cache_directory: String,
    proxy: String,
    system_roots: Vec<Vec<u8>>,
    request: Arc<Request>,
) -> Result<Arc<PlaybackSession>> {
    let lines = host_lines(
        source,
        manifest,
        entries,
        cache_directory,
        proxy,
        system_roots,
        None,
        false,
        &request,
    )?;
    let selected = preferred_line(&lines.grant).ok_or(SourceFailure::Unsupported)?;
    lines.play(
        i32::try_from(selected).map_err(|_| SourceFailure::Unsupported)?,
        request,
    )
}

pub(super) fn preferred_line(lines: &[VideoSource]) -> Option<usize> {
    lines.iter().position(|line| line.preferred).or_else(|| {
        lines
            .iter()
            .enumerate()
            .max_by_key(|(i, line)| (line.quality, std::cmp::Reverse(*i)))
            .map(|(index, _)| index)
    })
}

/// 对应 Windows 插件本次 videos(work, episode) 调用；不将带授权的线路地址交给界面。
#[cfg(target_os = "windows")]
#[uniffi::export]
pub fn host_episode_lines(
    key: ChapterKey,
    manifest: String,
    entries: String,
    cache_directory: String,
    proxy: String,
    system_roots: Vec<Vec<u8>>,
    request: Arc<Request>,
) -> Result<Arc<VideoLines>> {
    if key.work_id.is_empty() || key.chapter_id.is_empty() {
        return Err(SourceFailure::Unsupported);
    }
    host_lines(
        key.source,
        manifest,
        entries,
        cache_directory,
        proxy,
        system_roots,
        Some((key.work_id, key.chapter_id)),
        false,
        &request,
    )
}

pub(super) fn host_lines(
    source: String,
    manifest: String,
    entries: String,
    cache_directory: String,
    proxy: String,
    system_roots: Vec<Vec<u8>>,
    episode: Option<(String, String)>,
    require_live: bool,
    request: &Request,
) -> Result<Arc<VideoLines>> {
    if manifest.len() > 2 * 1024 * 1024 || entries.len() > 2 * 1024 * 1024 {
        return Err(SourceFailure::Unsupported);
    }
    let manifest: Value =
        serde_json::from_str(&manifest).map_err(|_| SourceFailure::Unsupported)?;
    let entries: Value = serde_json::from_str(&entries).map_err(|_| SourceFailure::Unsupported)?;
    if manifest["key"].as_str() != Some(&source) {
        return Err(SourceFailure::Unsupported);
    }
    let live = manifest["type"] == "video" && manifest["category"] == "live";
    if episode.is_some() && live {
        return Err(SourceFailure::Unsupported);
    }
    if require_live && (!live || manifest["capabilities"]["videos"] != true) {
        return Err(SourceFailure::Unsupported);
    }
    let sessions = Arc::new(Sessions::new(std::path::Path::new(&cache_directory)));
    let host = RouteHost::open(cache_directory, sessions, proxy, system_roots)?;
    host.lines(source, &manifest, &entries, live, episode, request, None)
}
