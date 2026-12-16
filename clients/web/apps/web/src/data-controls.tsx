import { uuid } from './uuid.js';
import { useCallback, useContext, useEffect, useRef, useState } from 'react';
import { confirmAction } from '@hentai-park/design-system';
import { api, ApiError, historyScopeKey, request, type DownloadTask, type HistoryEntry, type LocalPage, type OfflineContent } from './api.js';
import {sharedStateStore, useMediaLifecycle, type ProgressState} from './native.js';
import { CategoryCatalog } from './app/app-context.js';
import { FilePicker } from './file-picker.js';
import { FileActionsDialog } from './file-actions-dialog.js';
import { t } from './i18n.js';
import { ImageReaderLayout } from './image-reader-layout.js';
import { cropComicMargins, restoreImage } from './image-transform.js';
import { MediaSurface } from './media-surface.js';
import { usePreferences } from './preferences.js';
import { openSubscription } from './subscription-navigation.js';

type Row = Record<string, unknown>;
const key = () => uuid();
const changed = () => window.dispatchEvent(new Event('hp:invalidate'));
const message = (reason: unknown) => (reason instanceof Error ? reason.message : t('操作未完成，请重试。'));

async function write<T>(path: string, method: string, body: Row = {}) {
  const result = await request<T>('/api/v1' + path, { method, body: JSON.stringify({ ...body, requestKey: key() }) });
  changed();
  return result;
}

function useResource<T>(path: string) {
  const [snapshot, setSnapshot] = useState<{ path: string; value: T }>();
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const refresh = () => setAttempt((value) => value + 1);
    window.addEventListener('hp:server-update', refresh);
    window.addEventListener('hp:invalidate', refresh);
    return () => {
      window.removeEventListener('hp:server-update', refresh);
      window.removeEventListener('hp:invalidate', refresh);
    };
  }, []);
  useEffect(() => {
    const controller = new AbortController();
    setError('');
    void request<T>('/api/v1' + path, { signal: controller.signal })
      .then((value) => {
        if (!controller.signal.aborted) setSnapshot({ path, value });
      })
      .catch((reason) => {
        if (!controller.signal.aborted) setError(message(reason));
      });
    return () => controller.abort();
  }, [path, attempt]);
  return { data: snapshot?.path === path ? snapshot.value : undefined, error, reload: () => setAttempt((value) => value + 1) };
}

function Notice({ error, notice }: { error?: string; notice?: string }) {
  return error ? <p role="alert">{error}</p> : notice ? <p role="status">{notice}</p> : null;
}

export function LocalImage({ page, onFailure, cropMargins = false, onImageState, onUserRetry }: { page: LocalPage; onFailure?: () => void; cropMargins?: boolean;
  onUserRetry?: (page: LocalPage) => void;
  onImageState?: (page: LocalPage, image: HTMLImageElement, ready: boolean) => void }) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const imageRef = useRef<HTMLImageElement>(null);
  const [canvasReady, setCanvasReady] = useState(false);
  const [error, setError] = useState('');
  const needsCanvas = Boolean(page.transform || cropMargins);
  useEffect(() => { if (error) onFailure?.(); }, [error, onFailure]);

  return (
    <div className="authorized-image">
      {error && !onFailure ? (
        <p role="alert">
          {error}
          <button
            className="chip"
            onClick={() => {
              setError('');
              const image = imageRef.current;
              if (image?.isConnected) {
                onImageState?.(page, image, false);
                onUserRetry?.(page);
                image.src = page.url;
              }
            }}
          >
            {t('重试图片')}
          </button>
        </p>
      ) : null}
      {needsCanvas ? (
        <canvas
          ref={canvas}
          role="img"
          aria-label={t('离线漫画第') + (page.index + 1) + t('页')}
          hidden={!canvasReady}
          style={{ maxWidth: '100%', height: 'auto' }}
        />
      ) : null}
      <img
        ref={imageRef}
        src={page.url}
        crossOrigin={needsCanvas ? 'use-credentials' : undefined}
        alt={needsCanvas && canvasReady ? '' : t('离线漫画第') + (page.index + 1) + t('页')}
        hidden={needsCanvas && canvasReady}
        loading="lazy"
        style={{ maxWidth: '100%', height: 'auto', visibility: page.transform && !canvasReady ? 'hidden' : undefined }}
        onLoad={async (event) => {
          const image = event.currentTarget;
          try {
            if (onImageState) await image.decode();
            if (!image.isConnected) return;
            if (page.transform && canvas.current) {
              restoreImage(canvas.current, image, page.transform);
              setCanvasReady(true);
            } else if (cropMargins && canvas.current) {
              setCanvasReady(cropComicMargins(canvas.current, image));
            }
            onImageState?.(page, image, true);
          } catch (reason) {
            if (!image.isConnected) return;
            onImageState?.(page, image, false);
            setError(message(reason));
          }
        }}
        onError={event => {
          onImageState?.(page, event.currentTarget, false);
          setError(t('本地图片读取失败，请检查下载文件。'));
        }}
      />
    </div>
  );
}

type OfflineProgress = {page?:number;pageCount?:number;position?:number;duration?:number};
type MediaSave = {onFailure?: () => void; active?: boolean; position?:number; onProgress?: (state:ProgressState) => void};
export function OfflineMedia({ url, audio, position, onProgress, onFailure, active = true }: { url: string; audio: boolean } & MediaSave) {
  const [media,setMedia] = useState<HTMLMediaElement | null>(null);
  const [error, setError] = useState('');
  useMediaLifecycle(media,url,onProgress);
  useEffect(() => { if (error) onFailure?.(); }, [error, onFailure]);
  useEffect(() => { if (!active) media?.pause(); }, [active, media]);
  const resume = useRef(position);
  useEffect(() => {
    let live = true;
    let dispose: (() => void) | undefined;
    const controller = new AbortController();
    const restore = () => {
      if (media && resume.current && media.currentTime === 0 && Number.isFinite(media.duration)) {
        media.currentTime = Math.min(resume.current,media.duration);
      }
    };
    if (media) {
      const failed = () => {
        if (live && media.error && media.error.code !== MediaError.MEDIA_ERR_ABORTED) setError(t('本地媒体文件不可用'));
      };
      media.addEventListener('error', failed, { signal: controller.signal });
      media.addEventListener('loadedmetadata',restore,{once:true});
      if (/\.m3u8(?:$|\?)/i.test(url)) {
        void import('./hls.js')
          .then(({ attachHls }) => {
            if (live) dispose = attachHls(media, url, setError);
          })
          .catch((reason) => {
            if (!controller.signal.aborted) setError(message(reason));
          });
      } else {
        void fetch(url, { method: 'HEAD', credentials: 'include', signal: controller.signal })
          .then(async (response) => {
            if (!response.ok) throw Error(t('本地媒体文件不可用'));
            if (/mpegurl/i.test(response.headers.get('content-type') ?? '')) {
              const { attachHls } = await import('./hls.js');
              if (live) dispose = attachHls(media, url, setError);
            } else if (live) media.src = url;
          })
          .catch((reason) => {
            if (!controller.signal.aborted) setError(message(reason));
          });
      }
    }
    return () => {
      live = false;
      controller.abort();
      dispose?.();
      if (media) {
        media.removeEventListener('loadedmetadata',restore);
        media.pause();
        media.removeAttribute('src');
        media.load();
      }
    };
  }, [url,media]);

  return (
    <>
      <MediaSurface key={url} audio={audio}>
        {audio ? (
          <audio
            ref={setMedia}
            controls
            preload="metadata"
            aria-label={t('离线音声')}
          />
        ) : (
          <video
            ref={setMedia}
            controls
            playsInline
            preload="metadata"
            style={{ maxWidth: '100%' }}
            aria-label={t('离线视频')}
          />
        )}
      </MediaSurface>
      <Notice error={error} />
    </>
  );
}

function OfflinePlayback({ content,position,onProgress,onFailure,active }: { content: OfflineContent } & MediaSave) {
  const [volume, setVolume] = useState(0);
  const volumes = content.volumes ?? [];
  const url = volumes[volume]?.url ?? content.mediaUrl;
  return (
    <>
      {volumes.length > 1 ? (
        <label>
          {t('录制分卷')}
          <select value={volume} onChange={(event) => setVolume(Number(event.target.value))}>
            {volumes.map((item, index) => (
              <option key={item.volume} value={index}>
                {t('第 {volume} 卷', { volume: item.volume + 1 })}
              </option>
            ))}
          </select>
        </label>
      ) : null}
      {url ? <OfflineMedia key={url} onFailure={onFailure} active={active} url={url} audio={content.mediaKind === 'voice'}
        position={volumes.length > 1 ? undefined : position} onProgress={volumes.length > 1 ? undefined : onProgress} /> : null}
    </>
  );
}

export function OfflinePage({ taskId }: { taskId: string }) {
  const allowIncomplete = new URLSearchParams(window.location.search).get('incomplete') === '1';
  const state = useResource<OfflineContent>(
    '/offline/' + encodeURIComponent(taskId) + (allowIncomplete ? '?allowIncomplete=true' : ''),
  );
  return (
    <section className="offline-content" aria-label={t('离线内容')}>
      <header className="page-header">
        <div>
          <h1>{t('离线阅读与播放')}</h1>
          <p>{state.data?.incomplete ? t('正在边下边读，新页面下载完成后可点击刷新加载。') : t('使用本机已完成的下载文件。')}</p>
        </div>
        <div className="action-row" style={{ margin: 0 }}>
          {state.data?.incomplete ? (
            <button type="button" className="chip" onClick={state.reload}>
              {t('刷新已下载页')}
            </button>
          ) : null}
          <a className="secondary-link navigation-link" href="/downloads">
            {t('下载')}
          </a>
        </div>
      </header>
      {state.error ? (
        <>
          <Notice error={state.error} />
          <button className="chip" onClick={state.reload}>
            {t('重试本地内容')}
          </button>
        </>
      ) : !state.data ? (
        <p role="status">{t('正在读取本地文件…')}</p>
      ) : (
        <OfflineReader key={taskId} content={state.data} />
      )}
    </section>
  );
}

export function OfflineReader({content, onFailure, active = true, requestedPage = 0}: {
  content: OfflineContent; onFailure?: () => void; active?: boolean; requestedPage?: number;
}) {
  const prefs = usePreferences();
  const privateMode = prefs.ready ? prefs.settings.incognito === true : undefined;
  const privacy = useRef(privateMode);
  privacy.current = privateMode;
  const privacyGeneration = useRef(0);
  const initial = useRef(requestedPage > 0 && content.pages.length
    ? { ...content, pageProgress: content.pages[Math.min(requestedPage, content.pages.length) - 1]!.index }
    : content).current;
  const version = useRef(initial.version);
  const queue = useRef(Promise.resolve());
  const lastPage = useRef(initial.pageProgress);
  const lastPosition = useRef(initial.videoPosition);
  const [error,setError] = useState('');
  const save = useCallback((progress:OfflineProgress, generation?: number) => {
    if (!version.current || sharedStateStore.getSnapshot().incognito) return;
    queue.current = queue.current.then(async () => {
      if ((generation !== undefined && generation !== privacyGeneration.current) || sharedStateStore.getSnapshot().incognito ||
        (progress.page !== undefined && (privacy.current !== false || progress.page === lastPage.current))
        || (progress.position !== undefined && progress.position === lastPosition.current)) return;
      try {
        const saved = await api.saveHistory(initial.source,initial.workId,initial.chapterId,{...progress,version:version.current});
        if (saved.saved) {
          version.current = saved.version;
          if (progress.page !== undefined) lastPage.current = progress.page;
          if (progress.position !== undefined) lastPosition.current = progress.position;
        }
        setError('');
      } catch(reason) {
        const remoteVersion = reason instanceof ApiError && reason.status === 409 ? (reason.details as {version?:number} | undefined)?.version : undefined;
        if (typeof remoteVersion === 'number') {
          version.current = remoteVersion;
        }
        setError(t('进度保存失败：') + message(reason));
      }
    });
  },[initial]);
  const mediaProgress = useCallback(({position,duration}:ProgressState) => save({position,duration}),[save]);
  const decoded = useRef(new Map<number, {url: string; image: HTMLImageElement}>());
  const pendingPage = useRef<{page: LocalPage; generation: number} | null>(null);
  const selectedPage = useRef(initial.pages.find(page => page.index === initial.pageProgress) ?? initial.pages[0]);
  // This page is only a UI hint; it never enters the write queue without another user action.
  const needsChoice = useRef<LocalPage | null>(null);
  const [choice, setChoice] = useState<'waiting' | 'confirm'>();
  const readyPage = useCallback((page: LocalPage) => {
    const current = selectedPage.current;
    const entry = decoded.current.get(page.index);
    return current?.index === page.index && current.url === page.url && entry?.url === page.url &&
      entry.image.isConnected && entry.image.complete && entry.image.naturalWidth > 0;
  }, []);
  const refreshChoice = useCallback(() => {
    const page = needsChoice.current;
    if (privacy.current === true || sharedStateStore.getSnapshot().incognito === true) needsChoice.current = null;
    setChoice(!needsChoice.current || !page ? undefined : privacy.current !== false ? 'waiting' :
      readyPage(page) ? 'confirm' : undefined);
  }, [readyPage]);
  // A user retry may start a new intent after settings resynchronized. A background load never does.
  const userRetry = (page: LocalPage) => {
    const selected = selectedPage.current;
    if (!selected || selected.index !== page.index || selected.url !== page.url ||
        privacy.current !== false || sharedStateStore.getSnapshot().incognito === true) return;
    needsChoice.current = null;
    setChoice(undefined);
    pendingPage.current = {page, generation: privacyGeneration.current};
  };
  const invalidatePending = useCallback(() => {
    if (pendingPage.current) needsChoice.current = pendingPage.current.page;
    privacyGeneration.current++;
    pendingPage.current = null;
    refreshChoice();
  }, [refreshChoice]);
  const saveDecodedPage = useCallback(() => {
    if (privacy.current === true || sharedStateStore.getSnapshot().incognito === true) {
      invalidatePending();
      return;
    }
    refreshChoice();
    if (privacy.current !== false) return;
    const pending = pendingPage.current;
    if (!pending || pending.generation !== privacyGeneration.current) return;
    const page = pending.page;
    if (!readyPage(page)) return;
    pendingPage.current = null;
    save({page: page.index, pageCount: Math.max(page.index + 1, content.totalCount ?? content.pages.length)}, pending.generation);
  }, [save, invalidatePending, readyPage, refreshChoice, content.totalCount, content.pages.length]);
  const confirmCurrentPage = () => {
    const page = needsChoice.current;
    if (!page || privacy.current !== false || sharedStateStore.getSnapshot().incognito === true || !readyPage(page)) return;
    userRetry(page);
    saveDecodedPage();
  };
  useEffect(() => {
    // Remote settings updates can be coalesced: never revive the old selection after private -> normal.
    const onInvalidate = (event: Event) => {
      const detail = (event as CustomEvent<{path?: string; keys?: string[]; eventTypes?: string[]}>).detail;
      if (detail?.eventTypes?.some(type => type === 'account.updated' || type === 'sync.required') ||
          (detail?.path === '/api/v1/settings' && detail.keys?.includes('incognito'))) invalidatePending();
    };
    window.addEventListener('hp:server-update', onInvalidate);
    window.addEventListener('hp:committed', onInvalidate);
    return () => {
      privacyGeneration.current++;
      pendingPage.current = null;
      needsChoice.current = null;
      window.removeEventListener('hp:server-update', onInvalidate);
      window.removeEventListener('hp:committed', onInvalidate);
    };
  }, [invalidatePending]);
  useEffect(() => {
    saveDecodedPage();
    const unsubscribe = sharedStateStore.subscribe(saveDecodedPage);
    return () => { unsubscribe(); };
  }, [privateMode, saveDecodedPage]);
  // A fetched neighbour is not a read page. A page change may also precede its own decode.
  const imageState = (page: LocalPage, image: HTMLImageElement, ready: boolean) => {
    if (!image.isConnected) return;
    if (ready) {
      decoded.current.set(page.index, {url: page.url, image});
      saveDecodedPage();
    } else if (decoded.current.get(page.index)?.image === image) {
      decoded.current.delete(page.index);
      refreshChoice();
    }
  };
  const firstPage = Math.max(0,content.pages.findIndex(page => page.index === initial.pageProgress));
  return <>
          <Notice error={error} />
          {choice && privateMode !== true && sharedStateStore.getSnapshot().incognito !== true ? <p role="status" className="action-row offline-progress-choice">
            {t('进度尚未保存')}
            {choice === 'confirm' ? <button type="button" className="chip" onClick={confirmCurrentPage}>{t('保存')}</button> : null}
          </p> : null}
          {content.previewOnly ? <p role="status">{t('仅原站公开预览')}</p> : null}
          {content.blocks ? (
            <article className="article-reader">
              {content.blocks.map((block, index) =>
                block.type === 'text' ? (
                  <p key={index} style={{ whiteSpace: 'pre-wrap' }}>
                    {block.text}
                  </p>
                ) : block.type === 'image' ? (
                  <LocalImage onFailure={onFailure} key={index} page={{ index, url: block.url }} />
                ) : (
                  <div className="article-video-block" key={index}>
                    <OfflineMedia active={active} onFailure={onFailure} url={block.url} audio={false} />
                  </div>
                ),
              )}
            </article>
          ) : null}
          {content.mediaUrl ? <OfflinePlayback active={active} onFailure={onFailure} content={content} position={initial.videoPosition} onProgress={mediaProgress} /> : null}
          {content.paragraphs ? (
            <article className="chapter-text" style={{ maxWidth: '70ch', marginInline: 'auto' }}>
              {content.paragraphs.map((paragraph, index) => (
                <p key={index}>{paragraph}</p>
              ))}
            </article>
          ) : null}
          {content.pages.length ? (
            <div className="reader-canvas offline-image-reader">
              <ImageReaderLayout
                key={JSON.stringify([content.source,content.workId])} source={content.source} workId={content.workId}
                count={content.pages.length} initialPage={firstPage}
                pageTransform={index => content.pages[index]?.transform}
                pageNumber={index => content.pages[index]!.index}
                onPageChange={index => {
                  const page = content.pages[index]!;
                  selectedPage.current = page;
                  const privateNow = privacy.current === true || sharedStateStore.getSnapshot().incognito === true;
                  needsChoice.current = !privateNow && privacy.current === undefined ? page : null;
                  pendingPage.current = !privateNow && privacy.current === false
                    ? {page, generation: privacyGeneration.current} : null;
                  saveDecodedPage();
                }}
                renderPage={(index, _active, cropMargins) => (
                  <LocalImage onFailure={onFailure} key={content.pages[index]!.url + String(cropMargins)} page={content.pages[index]!} cropMargins={cropMargins} onImageState={imageState} onUserRetry={userRetry} />
                )}
              />
            </div>
          ) : null}
          {content.files
            .filter((file) => !content.blocks && ['script', 'subtitle', 'attachment'].includes(file.kind))
            .map((file) => (
              <p key={file.id}>
                <a href={file.url} download>
                  {file.kind === 'subtitle' ? t('保存字幕') : file.kind === 'attachment' ? t('保存附件') : t('保存台本')}
                </a>
              </p>
            ))}
  </>;
}

export function LibraryManagement() {
  const categories = useContext(CategoryCatalog);
  const history = useResource<{ items: HistoryEntry[] }>('/history?limit=200');
  const [name, setName] = useState('');
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState(false);
  const [selected, setSelected] = useState<string[]>([]);
  const [drafts, setDrafts] = useState<Record<string, string>>({});

  const run = async (action: () => Promise<unknown>) => {
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await action();

      history.reload();
      setNotice(t('已保存。'));
    } catch (reason) {
      setError(message(reason));
    } finally {
      setBusy(false);
    }
  };

  return (
    <section id="library-management" tabIndex={-1} className="section-block" aria-label={t('分类与历史管理')}>
      <h2>{t('分类管理')}</h2>
      <form
        className="form-row"
        onSubmit={(event) => {
          event.preventDefault();
          void run(async () => {
            await write('/categories', 'POST', { name: name.trim() });
            setName('');
          });
        }}
      >
        <label>
          {t('新分类名称')}
          <input value={name} onChange={(event) => setName(event.target.value)} maxLength={128} required disabled={busy} />
        </label>
        <button className="primary-link" disabled={busy || !name.trim()}>
          {t('创建分类')}
        </button>
      </form>
      <Notice error={error || (categories.error ? message(categories.error) : '') || history.error} notice={notice} />
      <ul className="chapter-list">
        {categories.items.map((category, index) => (
          <li key={category.id} style={{ padding: 16 }}>
            <form
              className="form-row"
              onSubmit={(event) => {
                event.preventDefault();
                void run(() =>
                  write('/categories/' + encodeURIComponent(category.id), 'PATCH', {
                    name: (drafts[category.id] ?? category.name).trim(),
                    version: category.version,
                  }),
                );
              }}
            >
              <label>
                {t('分类名称')}
                <input
                  aria-label={t('分类名称 ') + category.name}
                  value={drafts[category.id] ?? category.name}
                  maxLength={128}
                  disabled={busy}
                  onChange={(event) => setDrafts((value) => ({ ...value, [category.id]: event.target.value }))}
                />
              </label>
              <button
                className="chip"
                aria-label={t('保存分类') + ' ' + category.name}
                disabled={
                  busy ||
                  !(drafts[category.id] ?? category.name).trim() ||
                  (drafts[category.id] ?? category.name).trim() === category.name
                }
              >
                {t('保存分类')}
              </button>
            </form>
            <div className="action-row">
              <button
                className="chip"
                aria-label={t('上移') + ' ' + category.name}
                disabled={busy || index === 0}
                onClick={() =>
                  void run(() =>
                    write('/categories/' + encodeURIComponent(category.id), 'PATCH', {
                      moveBefore: categories.items[index - 1].id,
                      previousVersion: categories.items[index - 1].version,
                      version: category.version,
                    }),
                  )
                }
              >
                {t('上移')}
              </button>
              <button
                className="chip danger-action"
                aria-label={t('删除') + ' ' + category.name}
                disabled={busy}
                onClick={async () => {
                  const ok = await confirmAction({
                    title: t('删除分类“') + category.name + t('”？作品、收藏和下载都会保留。'),
                    confirmLabel: t('删除'),
                    danger: true,
                  });
                  if (ok) void run(() => write('/categories/' + encodeURIComponent(category.id), 'DELETE', { version: category.version }));
                }}
              >
                {t('删除')}
              </button>
            </div>
          </li>
        ))}
      </ul>
      {!categories.loading && !categories.error && !categories.items.length ? <p>{t('还没有分类，创建后可在作品中归类。')}</p> : null}

      <h2>{t('历史管理')}</h2>
      <p>{t('删除访问记录不会删除收藏或下载文件。')}</p>
      <ul className="chapter-list">
        {history.data?.items.map((item) => {
          const id = historyScopeKey(item);
          return (
            <li key={id} style={{ padding: 12 }}>
              <label>
                <input
                  type="checkbox"
                  checked={selected.includes(id)}
                  disabled={busy}
                  onChange={(event) =>
                    setSelected((value) => (event.target.checked ? [...value, id] : value.filter((k) => k !== id)))
                  }
                />
                {item.source} · {item.workTitle ?? item.chapterTitle ?? item.workId}
              </label>
            </li>
          );
        })}
      </ul>
      <div className="action-row">
        <button
          className="chip danger-action"
          disabled={busy || !selected.length}
          onClick={async () => {
            const ok = await confirmAction({
              title: t('删除所选访问记录？收藏、已读状态和下载文件都会保留。'),
              confirmLabel: t('删除'),
              danger: true,
            });
            if (ok) {
              void run(async () => {
                await api.deleteHistoryEntries(selected);
                changed();
                setSelected([]);
              });
            }
          }}
        >
          {t('删除所选历史（')}
          {selected.length}）
        </button>
        <button
          className="chip danger-action"
          disabled={busy}
          onClick={async () => {
            const ok = await confirmAction({
              title: t('清空全部访问历史？此操作不删除收藏或下载。'),
              confirmLabel: t('清空历史'),
              danger: true,
            });
            if (ok) void run(() => write('/history', 'DELETE', { all: true }));
          }}
        >
          {t('清空历史')}
        </button>
      </div>
    </section>
  );
}

type UpdateEvent = {
  event_id: string;
  source: string;
  kind?: string;
  title?: string;
  contentId?: string;
  content_id?: string;
  workId?: string;
  chapterId?: string;
  unread: number;
  targets: string[];
};

function updateDestination(item: UpdateEvent) {
  const id = item.contentId ?? item.content_id ?? '';
  if (item.kind === 'chapter' && item.workId && item.chapterId) {
    return '/work/' + [item.source, item.workId].map(encodeURIComponent).join('/') + '?chapter=' + encodeURIComponent(item.chapterId);
  }
  if (item.kind === 'post') return '/post/' + [item.source, id].map(encodeURIComponent).join('/');
  return '/work/' + [item.source, item.workId ?? id].map(encodeURIComponent).join('/');
}

export function SubscriptionEventDestination({ id, navigate }: { id: string; navigate: (url: string, replace?: boolean) => void }) {
  const state = useResource<{ items: UpdateEvent[] }>('/subscription-events?' + new URLSearchParams({ eventId: id, limit: '1' }));
  const item = state.data?.items.find(row => row.event_id === id);
  useEffect(() => {
    if (item) openSubscription(updateDestination(item), item.unread ? id : undefined, navigate, true);
  }, [id, item, navigate]);
  if (state.error || (state.data && !item)) return <section>
    <Notice error={state.error || t('内容不存在或已被删除')} />
    {state.error && <button type="button" onClick={state.reload}>{t('重试')}</button>}
    <a href="/subscriptions?view=updates">{t('订阅更新')}</a>
  </section>;
  return <p role="status">{t('正在读取更新…')}</p>;
}

export function SubscriptionUpdates({ navigate }: { navigate: (url: string) => void }) {
  const route = new URLSearchParams(location.search);
  const cursor = route.get('cursor');
  const unreadOnly = route.get('unread') === '1';
  const query = new URLSearchParams({ limit: '100' });
  if (cursor) query.set('cursor', cursor);
  if (unreadOnly) query.set('unread', '1');
  const state = useResource<{ items: UpdateEvent[]; nextCursor: string | null }>('/subscription-events?' + query);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const page = (next: string | null = null, unread = unreadOnly) => {
    const params = new URLSearchParams({ view: 'updates' });
    if (next) params.set('cursor', next);
    if (unread) params.set('unread', '1');
    navigate('/subscriptions?' + params);
  };

  const run = async (action: () => Promise<unknown>) => {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      await action();
      state.reload();
    } catch (reason) {
      setError(message(reason));
    } finally {
      setBusy(false);
    }
  };
  const remove = async (item?: UpdateEvent) => {
    const confirmed = await confirmAction({
      title: t(item ? '删除订阅更新' : '清空订阅更新'),
      description: item?.title || t('仅删除更新记录，保留订阅和已检查状态，不会重复推送已发现的内容。'),
      confirmLabel: t(item ? '删除' : '清空'), danger: true,
    });
    if (confirmed) await run(() => write('/subscription-events', 'DELETE', item ? { eventId: item.event_id } : { all: true }));
  };
  const visible = state.data?.items ?? [];

  return (
    <section className="section-block" aria-label={t('更新内容')}>
      <div className="section-header">
        <h2>{t('更新内容')}</h2>
        <button
          type="button"
          className={`chip ${unreadOnly ? 'active' : ''}`}
          aria-pressed={unreadOnly}
          onClick={() => page(null, !unreadOnly)}
        >
          {t('仅看未读')}
        </button>
      </div>
      {visible.length ? <div className="action-row">
        <button className="chip" disabled={busy} onClick={() => void run(() => write('/subscription-events/read-all', 'POST'))}>{t('全部标为已读')}</button>
        <button className="chip danger-action" disabled={busy} onClick={() => void remove()}>{t('清空订阅更新')}</button>
      </div> : null}
      <Notice error={error || state.error} />
      {!state.data && !state.error ? <p role="status">{t('正在读取更新…')}</p> : null}
      {state.data && !visible.length ? <p>{t('建立基线后，新发现的内容会显示在这里。')}</p> : null}
      <ul className="chapter-list">
        {visible.map((item) => {
          const href = updateDestination(item);
          const label = item.title ?? item.contentId ?? item.content_id ?? '';
          return (
            <li key={item.event_id}>
              <a
                href={item.unread ? '/subscriptions?' + new URLSearchParams({ view: 'updates', open: item.event_id }) : href}
                onClick={(event) => {
                  if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
                  event.preventDefault();
                  openSubscription(href, item.unread ? item.event_id : undefined, navigate);
                }}
              >
                <span>
                  {item.unread ? <strong>{t('未读 · ')}</strong> : ''}
                  {label}
                  <small className="chapter-state">
                    {' '}
                    · {item.source}
                    {t(' · 关联')}
                    {item.targets.length}
                    {t('个订阅')}
                  </small>
                </span>
              </a>
              {item.unread ? (
                <button className="chip" disabled={busy} onClick={() => void run(() => api.readEvents([item.event_id]))}>
                  {t('标为已读')}
                </button>
              ) : null}
              <button className="chip" disabled={busy} aria-label={t('删除订阅更新') + ' ' + label} onClick={() => void remove(item)}>{t('删除')}</button>
            </li>
          );
        })}
      </ul>
      <div className="action-row">
        {cursor ? <button className="chip" onClick={() => {
          const previous = history.state?.hpFrom;
          if (typeof previous === 'string' && previous.startsWith('/subscriptions?view=updates')) history.back();
          else page();
        }}>{t('上一页')}</button> : null}
        {state.data?.nextCursor ? <button className="chip" onClick={() => page(state.data!.nextCursor)}>{t('下一页')}</button> : null}
      </div>
    </section>
  );
}

/** Zero-Base64 Server-Side Lossless Streaming Export (CBZ with ComicInfo.xml, lossless PDF, or raw media). */
export function DownloadExtras({ task }: { task: DownloadTask }) {
  const [sharing, setSharing] = useState(false);
  const rawUrl = api.downloadExportUrl(task.taskId, 'raw');
  const loadVideo = useCallback(async (signal: AbortSignal) => {
    const response = await fetch(rawUrl, { credentials: 'include', signal });
    if (!response.ok) throw new Error();
    const blob = await response.blob();
    const archive = blob.type === 'application/zip';
    const encoded = response.headers.get('content-disposition')?.match(/filename\*=UTF-8''([^;]+)/i)?.[1];
    const name = encoded ? decodeURIComponent(encoded) : task.chapterTitle + (archive ? '.zip' : '.mp4');
    return new File([blob], name, { type: archive ? 'application/zip' : 'video/mp4' });
  }, [rawUrl, task.chapterTitle]);
  if (task.status !== 'completed') return null;
  return (
    <div className="action-row" style={{ marginTop: 8 }}>
      <a className="chip navigation-link" href={'/offline/' + encodeURIComponent(task.taskId)}>
        {t('离线打开')}
      </a>
      {task.mediaKind === 'comic' ? (
        <>
          <a className="chip" download href={api.downloadExportUrl(task.taskId, 'cbz')}>
            {t('导出CBZ')}
          </a>
          <a className="chip" download href={api.downloadExportUrl(task.taskId, 'pdf')}>
            {t('导出PDF')}
          </a>
        </>
      ) : (
        <a className="chip" download href={rawUrl}>
          {t('保存文件')}
        </a>
      )}
      {task.mediaKind === 'video' && typeof navigator.canShare === 'function' && (
        <button className="chip" onClick={() => setSharing(true)}>{t('分享')}</button>
      )}
      {sharing && <FileActionsDialog label={task.chapterTitle || task.workTitle}
        loadFile={loadVideo} shareLabel={t('分享')} close={() => setSharing(false)} />}
    </div>
  );
}

export function ImportComic() {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');

  const importFile = async (file: File) => {
    setBusy(true);
    setError('');
    setNotice(t('正在检查漫画文件…'));
    try {
      if (file.size > 256 * 1024 * 1024) throw Error(t('CBZ文件不能超过256MiB。'));
      await api.importCbzFile(file);
      changed();
      setNotice(t('漫画已导入（已解析 ComicInfo.xml 元数据），可从下载列表离线打开。'));
    } catch (reason) {
      setError(message(reason));
      setNotice('');
    } finally {
      setBusy(false);
    }
  };

  return (
    <section className="settings-panel" aria-label={t('导入本地漫画')}>
      <h2>{t('导入CBZ漫画')}</h2>
      <FilePicker
        label={t('选择CBZ文件')}
        accept=".cbz,application/zip,application/vnd.comicbook+zip"
        disabled={busy}
        onChange={(event) => {
          const file = event.target.files?.[0];
          if (file) void importFile(file);
          event.target.value = '';
        }}
      />
      <Notice error={error} notice={notice} />
    </section>
  );
}
