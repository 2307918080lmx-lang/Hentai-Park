import { uuid } from '../uuid.js';
import { useEffect, useState, type CSSProperties } from 'react';
import { AdaptiveSheet, StatusMessage, confirmAction } from '@hentai-park/design-system';
import { allPages, api, ApiError, request, requestErrorMessage, type DownloadTask } from '../api.js';
import { navigateClick } from '../app/app-context.js';
import { mediaLabels } from '../browse-ui.js';
import { DownloadExtras, ImportComic } from '../data-controls.js';
import { CoverImage } from '../cover-image.js';
import { CategoryEditor } from '../collection-controls.js';
import { t } from '../i18n.js';
import { usePreferences } from '../preferences.js';
import { useDownloadTelemetry } from '../native.js';
import { PageHeader, StateView, errorMessage, useAsync, useServerVersion } from '../page-ui.js';
import { GameDownloadList } from './game-download-list.js';
import { RecordingControls, StopRecording } from '../recording-controls.js';

function PdfExportOptions({ href, close }: { href: string; close: () => void }) {
  const [revision, refresh] = useState(0);
  const snapshot = useAsync(() => api.settings(), [revision]);
  const [draft, setDraft] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const stored = Number(snapshot.data?.settings.pdfPagesPerFile ?? 300);
  const value = draft ?? (snapshot.data ? String(stored) : '');
  const submit = async () => {
    if (busy || !snapshot.data || !/^\d{1,4}$/.test(value) || Number(value) > 5000) return;
    setBusy(true);
    setFailure('');
    try {
      if (Number(value) !== stored) await api.updateSettings({ pdfPagesPerFile: Number(value) }, snapshot.data.version);
      const url = new URL(href);
      url.searchParams.set('pagesPerFile', String(Number(value)));
      window.location.assign(url.href);
      close();
    } catch (reason) {
      setFailure(errorMessage(reason));
      if (reason instanceof ApiError && reason.status === 409) refresh(current => current + 1);
    } finally {
      setBusy(false);
    }
  };
  return (
    <AdaptiveSheet open title={t('整部PDF')} onClose={() => { if (!busy) close(); }}>
      <form onSubmit={event => { event.preventDefault(); void submit(); }}>
        <label>{t('每个 PDF 页数（0 为不分卷）')}
          <input required type="number" min={0} max={5000} step={1} value={value}
            disabled={busy || snapshot.loading || !snapshot.data}
            onChange={event => setDraft(event.currentTarget.value)} />
        </label>
        {failure || snapshot.error ? <p role="alert">{failure || errorMessage(snapshot.error)}</p> : null}
        <div className="action-row">
          <button className="primary-link" type="submit" disabled={busy || snapshot.loading || !snapshot.data}>{t('导出PDF')}</button>
          <button className="chip" type="button" disabled={busy} onClick={close}>{t('取消')}</button>
          {snapshot.error ? <button className="chip" type="button" onClick={() => refresh(current => current + 1)}>{t('重试')}</button> : null}
        </div>
      </form>
    </AdaptiveSheet>
  );
}

function DownloadLineOptions({ task, close, saved }: { task: DownloadTask; close: () => void; saved: () => void }) {
  const [revision, refresh] = useState(0);
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const endpoint = '/api/v1/downloads/' + encodeURIComponent(task.taskId);
  const state = useAsync(() => request<{version:number;items:{key:string;label:string;format?:string;quality?:number}[]}>(endpoint+'/lines'), [endpoint, revision]);
  async function choose(key:string) {
    if (!state.data || busy) return;
    setBusy(true);
    setFailure('');
    try {
      await request(endpoint+'/line', {method:'POST',body:JSON.stringify({key,version:state.data.version,requestKey:uuid()})});
      saved();
    } catch (error) {
      setFailure(errorMessage(error));
    } finally {
      setBusy(false);
    }
  }
  return <AdaptiveSheet open title={t('线路与清晰度')} onClose={() => { if (!busy) close(); }}>
    <p>{task.workTitle} · {task.chapterTitle}</p>
    {state.loading && <p role="status">{t('正在读取播放线路')}</p>}
    {state.data?.items.map(line=><button key={line.key} className="chip" disabled={busy}
      onClick={()=>void choose(line.key)}>{[line.label,line.quality && !line.label.toLowerCase().includes(String(line.quality)) ? line.quality+'p' : '',line.format?.toUpperCase()].filter(Boolean).join(' · ')}</button>)}
    {(state.error || failure) && <p role="alert">{failure || errorMessage(state.error)}{' '}
      <button className="chip" disabled={busy} onClick={()=>{setFailure('');refresh(value=>value+1);}}>{t('重新加载线路')}</button></p>}
  </AdaptiveSheet>;
}

const sizeFormatter = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 1 });

export function DownloadsPage({ navigate, active }: { navigate: (url: string) => void; active:boolean }) {
  const prefs = usePreferences();
  const grid = prefs.settings.downloadDisplay === 'grid';
  const version = useServerVersion(['download.statusChanged', 'plugin.installed', 'account.updated', 'backup.restored', 'sync.required']);
  const telemetry = useDownloadTelemetry(active);
  const [reload, setReload] = useState(0);
  const [pdfExport, setPdfExport] = useState<string>();
  const [lineTask, setLineTask] = useState<DownloadTask>();
  const retry = () => setReload(value => value + 1);
  const state = useAsync(() => allPages(api.downloads), [version, reload], undefined, { cacheKey: 'downloads' });
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [previous, setPrevious] = useState<DownloadTask[]>([]);
  const [selectedTasks, setSelectedTasks] = useState<string[]>([]);
  const [expandedWorks, setExpandedWorks] = useState<string[]>([]);
  const [batchBusy, setBatchBusy] = useState(false);

  useEffect(() => {
    if (state.data) setPrevious(state.data);
  }, [state.data]);
  const items = (state.data ?? previous).map((task) => {
    const live = telemetry[task.taskId];
    return live
      ? {
          ...task,
          bytes: live.bytes ?? task.bytes,
          completedCount: live.completedCount ?? task.completedCount,
          totalCount: live.totalCount ?? task.totalCount,
          speed: live.speed !== undefined ? live.speed : task.speed,
        }
      : task;
  });

  const sourceState = useAsync(() => allPages(api.sources), [version], undefined, { cacheKey: 'source-catalog' });
  const sourceLabel = (id: string) => String(sourceState.data?.find((item) => item.source === id)?.manifest?.name ?? id);

  const params = new URLSearchParams(window.location.search);
  const query = params.get('q') ?? '';
  const kind = params.get('kind') ?? '';
  const status = params.get('status') ?? '';
  const source = params.get('source') ?? '';
  function exportUrl(site: string, work: string, format: 'pdf' | 'cbz', split?: string | null) {
    const url = new URL(api.workExportUrl(site, work, format), window.location.origin);
    for (const key of ['status', 'kind', 'q', 'source']) {
      const value = params.get(key);
      if (value) url.searchParams.set(key, value);
    }
    if (format === 'pdf' && split != null) url.searchParams.set('pagesPerFile', split);
    return url.href;
  }
  const exportSource = params.get('exportSource');
  const exportWork = params.get('exportWork');
  const exportFormat = params.get('exportFormat');
  const exportRetry = exportSource && exportWork && (exportFormat === 'pdf' || exportFormat === 'cbz')
    ? exportUrl(exportSource, exportWork, exportFormat, params.get('pagesPerFile')) : undefined;
  useEffect(() => setSelectedTasks([]), [query, kind, status, source]);

  const filter = (name: string, value: string) => {
    const next = new URLSearchParams(window.location.search);
    if (value) next.set(name, value);
    else next.delete(name);
    navigate('/downloads' + (next.size ? '?' + next : ''));
  };

  const visible = items.filter(
    (item) =>
      (!query || [item.workTitle, item.chapterTitle, item.workId].join(' ').toLocaleLowerCase().includes(query.toLocaleLowerCase())) &&
      (!kind || item.mediaKind === kind) &&
      (!status || item.status === status) &&
      (!source || item.source === source),
  );

  const grouped = new Map<string, DownloadTask[]>();
  const selectedSet = new Set(selectedTasks);
  const selected = visible.filter((task) => !task.damaged && selectedSet.has(task.taskId));
  for (const item of visible) {
    if (item.damaged) continue;
    const key = JSON.stringify([item.source, item.workId]);
    const list = grouped.get(key);
    if (list) list.push(item);
    else grouped.set(key, [item]);
  }

  const size = (bytes: number) => {
    const value = Math.max(0, Number.isFinite(bytes) ? bytes : 0);
    const unit = value >= 1073741824 ? 'GiB' : value >= 1048576 ? 'MiB' : value >= 1024 ? 'KiB' : 'B';
    const divisor = unit === 'GiB' ? 1073741824 : unit === 'MiB' ? 1048576 : unit === 'KiB' ? 1024 : 1;
    return sizeFormatter.format(value / divisor) + ' ' + unit;
  };

  const statusNames: Record<string, string> = {
    queued: t('等待下载'),
    running: t('下载中'),
    paused: t('已暂停'),
    completed: t('已完成'),
    failed: t('下载失败'),
    cancelling: t('正在取消'),
    cancelled: t('已取消'),
  };

  const run = async (item: DownloadTask, action: 'pause' | 'resume' | 'retry' | 'cancel' | 'delete') => {
    const id = item.taskId;
    if (!id) return;
    if (action === 'delete') {
      const ok = await confirmAction({
        title: t('删除任务及其本地文件？'),
        description: `${item.workTitle} · ${item.chapterTitle} — ${item.source === '_local'
          ? t('将删除书库中的导入副本，原始归档会保留。')
          : t('已下载的文件也会一并删除。')}`,
        confirmLabel: t('删除'),
        danger: true,
      });
      if (!ok) return;
    }
    setBusy(id);
    setError('');
    try {
      if (action === 'delete') await api.deleteDownload(id);
      else await api.downloadAction(id, action);
    } catch (reason) {
      setError(errorMessage(reason));
    } finally {
      setBusy('');
    }
  };

  async function removeDamaged(task: DownloadTask) {
    if (!await confirmAction({
      title: t('移除损坏的下载记录？'),
      description: t('只移除无法恢复的下载记录，保留本地文件。'),
      confirmLabel: t('移除记录'), danger: true,
    })) return;
    setBusy(task.taskId);
    setError('');
    try {
      await api.removeDamagedDownload(task.taskId, task.version);
    } catch (reason) {
      setError(errorMessage(reason));
    } finally {
      setBusy('');
      retry();
    }
  }

  function eligible(task: DownloadTask, action: 'pause' | 'resume' | 'delete') {
    if (task.damaged) return false;
    if (action === 'pause') return task.status === 'queued' || task.status === 'running';
    if (action === 'resume') return task.status === 'paused' || (task.status === 'failed' && task.recoverable);
    return true;
  }
  const batch = async (action: 'pause' | 'resume' | 'delete', scope = selected) => {
    const targets = scope.filter(task => eligible(task, action));
    if (!targets.length || batchBusy) return;
    if (action === 'delete') {
      const ok = await confirmAction({
        title: t('删除所选任务及其本地文件？'),
        description: targets.map((item) => [item.workTitle || item.workId, item.chapterTitle || item.chapterId].join(' · ')).join('\n'),
        confirmLabel: t('删除'),
        danger: true,
      });
      if (!ok) return;
    }
    setBatchBusy(true);
    setError('');
    try {
      const results = await Promise.allSettled(targets.map(task => {
        if (action === 'delete') return api.deleteDownload(task.taskId);
        return api.downloadAction(task.taskId, action === 'resume' && task.status === 'failed' ? 'retry' : action);
      }));
      if (action === 'delete') {
        const removed = new Set(targets.filter((_, index) => results[index]?.status === 'fulfilled').map(task => task.taskId));
        setSelectedTasks(current => current.filter(id => !removed.has(id)));
      }
      const failure = results.find((result) => result.status === 'rejected');
      if (failure) setError(errorMessage(failure.reason));
      window.dispatchEvent(new Event('hp:invalidate'));
    } finally {
      setBatchBusy(false);
    }
  };

  void RecordingControls;

  return (
    <>
      {pdfExport ? <PdfExportOptions href={pdfExport} close={() => setPdfExport(undefined)} /> : null}
      {lineTask && <DownloadLineOptions task={lineTask} close={() => setLineTask(undefined)} saved={() => {setLineTask(undefined);retry();}} />}
      <PageHeader title={t('下载')} description={t('按作品聚合管理离线任务，支持边下边读与服务端无损导出。')}>
        {state.loading || state.error ? (
          <span className="muted" aria-label={t('下载列表同步状态')}>
            {state.error ? t('更新失败') : t('正在同步')}
          </span>
        ) : null}
      </PageHeader>
      <GameDownloadList active={active} />

      <div className="action-row">
        <button className="chip" disabled={batchBusy || !items.some(task => eligible(task, 'pause'))}
          onClick={() => void batch('pause', items)}>{t('全部暂停')}</button>
        <button className="chip" disabled={batchBusy || !items.some(task => eligible(task, 'resume'))}
          onClick={() => void batch('resume', items)}>{t('全部继续')}</button>
      </div>
      {selected.length ? (
        <div className="selection-toolbar action-row" role="toolbar">
          <strong>{t('已选 {value0}', { value0: selected.length })}</strong>
          <button className="chip" disabled={batchBusy || !selected.some(task => eligible(task, 'pause'))} onClick={() => void batch('pause')}>
            {t('暂停')}
          </button>
          <button className="chip" disabled={batchBusy || !selected.some(task => eligible(task, 'resume'))} onClick={() => void batch('resume')}>
            {t('恢复')}
          </button>
          <button className="chip danger-action" disabled={batchBusy} onClick={() => void batch('delete')}>
            {t('删除')}
          </button>
          <button className="chip" disabled={batchBusy} onClick={() => setSelectedTasks([])}>
            {t('取消选择')}
          </button>
        </div>
      ) : null}

      <div className="filter-row">
        <label>
          {t('下载视图')}
          <select value={grid ? 'grid' : 'list'} disabled={!prefs.ready}
            onChange={event => void prefs.save({downloadDisplay:event.target.value})}>
            <option value="list">{t('列表')}</option>
            <option value="grid">{t('网格')}</option>
          </select>
        </label>
        <label>
          {t('搜索')}
          <input aria-label={t('搜索')} value={query} onChange={(event) => filter('q', event.target.value)} />
        </label>
        <label>
          {t('媒体类型')}
          <select aria-label={t('媒体类型')} value={kind} onChange={(event) => filter('kind', event.target.value)}>
            <option value="">{t('全部')}</option>
            {Object.entries(mediaLabels).map(([value, label]) => (
              <option key={value} value={value}>
                  {t(label)}
              </option>
            ))}
          </select>
        </label>
        <label>
          {t('状态')}
          <select aria-label={t('状态')} value={status} onChange={(event) => filter('status', event.target.value)}>
            <option value="">{t('全部')}</option>
            {Object.entries(statusNames).map(([value, label]) => (
              <option key={value} value={value}>
                {label}
              </option>
            ))}
          </select>
        </label>
        <label>
          {t('站点')}
          <select aria-label={t('站点')} value={source} onChange={(event) => filter('source', event.target.value)}>
            <option value="">{t('全部')}</option>
            {[...new Set(items.map((item) => item.source))].map((value) => (
              <option key={value} value={value}>
                {sourceLabel(value)}
              </option>
            ))}
          </select>
        </label>
      </div>

      <details className="browse-tools">
        <summary>{t('导入本地漫画')}</summary>
        <ImportComic />
      </details>

      {exportRetry && (
        <StatusMessage tone="danger" title={t('下载操作失败')}>
          {items.find((item) => item.source === exportSource && item.workId === exportWork)?.workTitle ?? exportWork}
          {' · '}{exportFormat?.toUpperCase()}{' '}
          <a className="chip" href={exportRetry} onClick={() => {
            const clean = new URL(window.location.href);
            for (const key of ['exportSource', 'exportWork', 'exportFormat']) clean.searchParams.delete(key);
            navigate(clean.pathname + clean.search);
          }}>{t('重试下载')}</a>
        </StatusMessage>
      )}
      {error ? (
        <StatusMessage tone="danger" title={t('下载操作失败')}>
          {error}
        </StatusMessage>
      ) : null}
      {state.error && items.length ? (
        <StatusMessage tone="warning" title={t('下载列表刷新失败')}>
          {t('当前保留上次读取的进度。')}
          {errorMessage(state.error)}
        </StatusMessage>
      ) : null}

      <StateView
        loading={state.loading && !items.length}
        error={items.length ? undefined : state.error}
        empty={!state.loading && !state.error && !visible.length}
      >
        {prefs.error && <StatusMessage title={t('更新失败')}>{prefs.error}</StatusMessage>}
        {visible.filter(task => task.damaged).map(task => (
          <section key={task.taskId} data-damaged-download className="download-work-card">
            <h2>{t('下载记录恢复失败')}</h2>
            <p>{task.workTitle} · {task.chapterTitle}</p>
            <p>{t('原始记录和本地文件已保留，可以重试或仅移除记录。')}</p>
            <div className="action-row">
              <button className="chip" disabled={state.refreshing} onClick={retry}>{t('重试')}</button>
              <button className="chip danger-action" disabled={busy === task.taskId}
                onClick={() => void removeDamaged(task)}>{t('移除记录')}</button>
            </div>
          </section>
        ))}
        <div className={grid ? 'downloads-grid' : 'downloads-list'}>
        {[...grouped].map(([key, group]) => {
          const head = group[0]!;
          const totalFiles = group.reduce((acc, row) => acc + Math.max(1, row.totalCount || 1), 0);
          const doneFiles = group.reduce(
            (acc, row) => acc + (row.status === 'completed' ? Math.max(1, row.totalCount || 1) : row.completedCount || 0),
            0,
          );
          const progressPct = Math.min(100, Math.round((doneFiles / Math.max(1, totalFiles)) * 100));
          const totalBytes = group.reduce((acc, row) => acc + (row.bytes || 0), 0);
          const activeSpeed = group.reduce((acc, row) => acc + (row.status === 'running' && row.speed ? row.speed : 0), 0);
          const completedChapters = group.filter((row) => row.status === 'completed').length;
          const isOpen = group.length === 1 || expandedWorks.includes(key);
          const workHref = '/work/' + [head.source, head.workId].map(encodeURIComponent).join('/');

          const saved = group.filter(task => task.status === 'completed' || task.completedCount > 0)
            .sort((a, b) => (b.lastReadAt ?? '').localeCompare(a.lastReadAt ?? '') ||
              (a.chapterSort ?? Infinity) - (b.chapterSort ?? Infinity))[0];
          const readerHref = saved && '/offline/' + encodeURIComponent(saved.taskId) +
            (saved.status === 'completed' ? '' : '?incomplete=1');
          const coverHref = (grid && readerHref) || workHref;
          const titleHref = (!grid && readerHref) || workHref;

          return (
            <section className="download-work-card" key={key}>
              <div className="download-work-header">
                <div className="download-progress-ring" style={{ '--progress': progressPct } as CSSProperties}>
                  <div className="download-progress-ring-inner" style={{ display: 'grid', placeItems: 'center', padding: 6 }}>
                    {head.coverAuthorization && <CoverImage authorization={head.coverAuthorization} alt="" scope="cards" />}
                    <strong className="download-cover-percent">{progressPct}%</strong>
                    <a className="download-cover-target" href={coverHref}
                      aria-label={(grid && readerHref ? t('开始阅读') : t('作品详情')) + ' · ' + (head.workTitle || head.workId)}
                      onClick={e => navigateClick(e, navigate, coverHref)} />
                  </div>
                </div>

                <div style={{ minWidth: 0 }}>
                  <h2 style={{ margin: '0 0 4px', fontSize: 17, overflowWrap: 'anywhere' }}>
                    <a href={titleHref} onClick={(e) => navigateClick(e, navigate, titleHref)}>
                      {head.workTitle || head.workId}
                    </a>
                  </h2>
                  <p className="chapter-state" style={{ margin: 0 }}>
                    {sourceLabel(head.source)} · {completedChapters}/{group.length} {t('章节')} · {size(totalBytes)}
                    {activeSpeed > 0 ? ` · ${size(activeSpeed)}/s` : ''}
                  </p>
                </div>

                <div className="action-row" style={{ margin: 0 }}>
                  <CategoryEditor source={head.source} workId={head.workId} title={head.workTitle || head.workId} label={t('选择分类')} />
                  {completedChapters > 0 && head.mediaKind === 'comic' && group.length > 1 ? (
                    <>
                      <a className="chip" href={exportUrl(head.source, head.workId, 'cbz')}>
                        {t('整部CBZ')}
                      </a>
                      <a className="chip" href={exportUrl(head.source, head.workId, 'pdf')} onClick={event => {
                        if (event.button || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
                        event.preventDefault();
                        setPdfExport(event.currentTarget.href);
                      }}>
                        {t('整部PDF')}
                      </a>
                    </>
                  ) : null}
                  {group.length > 1 ? (
                    <button
                      type="button"
                      className="chip"
                      aria-expanded={isOpen}
                      onClick={() =>
                        setExpandedWorks((prev) => (prev.includes(key) ? prev.filter((k) => k !== key) : [...prev, key]))
                      }
                    >
                      {isOpen ? t('收起') : t('展开')} ({group.length})
                    </button>
                  ) : null}
                </div>
              </div>

              {isOpen ? (
                <ul className="chapter-list" style={{ marginTop: 14 }} aria-busy={state.loading}>
                  {group.map((item) => {
                    const id = item.taskId;
                    const total = item.totalCount ?? 0;
                    const canOpenPartial = item.completedCount > 0 && item.status !== 'completed';
                    const offlineHref =
                      '/offline/' + encodeURIComponent(id) + (canOpenPartial ? '?incomplete=1' : '');
                    return (
                      <li key={id}>
                        <div className="download-select" style={{ display: 'flex', alignItems: 'center', gap: 10, flex: 1, minWidth: 0 }}>
                          <input
                            type="checkbox"
                            aria-label={t('选择下载任务') + ' ' + (item.chapterTitle ?? item.chapterId)}
                            checked={selectedTasks.includes(id)}
                            disabled={batchBusy}
                            onChange={() =>
                              setSelectedTasks((value) => (value.includes(id) ? value.filter((x) => x !== id) : [...value, id]))
                            }
                          />
                          <span style={{ minWidth: 0 }}>
                            {item.status === 'completed' || canOpenPartial ? (
                              <a
                                className="download-content-link"
                                href={offlineHref}
                                onClick={(event) => navigateClick(event, navigate, offlineHref)}
                              >
                                <strong>{item.chapterTitle ?? item.chapterId}</strong>
                              </a>
                            ) : (
                              <strong>{item.chapterTitle ?? item.chapterId}</strong>
                            )}
                            <small className="chapter-state">
                              {size(item.bytes)}
                              {item.status === 'running' && item.speed !== null ? t(' · 速度：') + size(item.speed) + '/s' : null}
                              {' · '}
                              {item.completedCount ?? 0}
                              {total ? ' / ' + total : ''}
                            </small>
                            {item.failureCode ? (
                              <div className="chapter-state">
                                <p>{requestErrorMessage(item.failureCode)}</p>
                              </div>
                            ) : null}
                            {total ? <progress max={total} value={item.completedCount ?? 0} aria-label={t('下载进度')} /> : null}
                          </span>
                        </div>
                        <span className="action-row">
                          <b>{statusNames[item.status] ?? item.status}</b>
                          {canOpenPartial ? (
                            <a
                              className="chip"
                              href={offlineHref}
                              onClick={(e) => navigateClick(e, navigate, offlineHref)}
                            >
                              {t('边下边读')}
                            </a>
                          ) : null}
                          {eligible(item, 'pause') ? (
                            <button className="chip" disabled={busy === id} onClick={() => void run(item, 'pause')}>
                              {t('暂停')}
                            </button>
                          ) : null}
                          {item.status === 'paused' ? (
                            <button className="chip" disabled={busy === id} onClick={() => void run(item, 'resume')}>
                              {t('恢复')}
                            </button>
                          ) : null}
                          {item.mediaKind === 'video' && !item.recording && ['paused','failed'].includes(item.status) &&
                            <button className="chip" onClick={()=>setLineTask(item)}>{t('线路与清晰度')}</button>}
                          {item.status === 'failed' && item.recoverable !== false ? (
                            <button className="chip" disabled={busy === id} onClick={() => void run(item, 'retry')}>
                              {t('重试')}
                            </button>
                          ) : null}
                          {['queued', 'running', 'paused', 'failed'].includes(item.status) ? (
                            <button className="chip" disabled={busy === id} onClick={() => void run(item, 'cancel')}>
                              {t('取消')}
                            </button>
                          ) : null}
                          <button className="chip danger-action" disabled={busy === id} onClick={() => void run(item, 'delete')}>
                            {t('删除')}
                          </button>
                        </span>
                        <div className="download-extra">
                          <StopRecording task={item} />
                          <DownloadExtras task={item} />
                        </div>
                      </li>
                    );
                  })}
                </ul>
              ) : null}
            </section>
          );
        })}
        </div>
      </StateView>
    </>
  );
}
