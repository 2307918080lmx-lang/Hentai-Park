// 按可见性和站点配置加载发现页分区，分页与验证后的重试复用当前站点会话。
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore, type ReactNode } from 'react';
import { sourceProtocol } from '@hentai-park/domain-model';
import { type ApiWork, type Source, type DiscoveryShelf } from './api.js';
import { Arrow, ContentShelf, computeBatchAspect, shelfAspectClass } from './browse-ui.js';
import { errorMessage } from './page-ui.js';
import { t, pluginText } from './i18n.js';

import {usePreferences} from './preferences.js';
import { browseSession } from './browse-session-cache.js';
import { navigateClick } from './app/app-context.js';
// 在受阻站点的原列表位置验证并重读失败的分页。
import { ReadVerification } from './source-login-controls.js';

/** Each displayed source owns its request and cursor, just as an Android feed session does. */
export function HomeSource({ source, visible, directory, hiddenWorks = false, saving = false, onToggleHidden, navigate, renderItem }: {
  source: Source; visible: boolean; directory: boolean;
  hiddenWorks?: boolean; saving?: boolean; onToggleHidden?: () => void;
  navigate: (url: string) => void; renderItem: (work: ApiWork, aspect: number) => ReactNode;
}) {
  const prefs=usePreferences();directory=directory||prefs.settings.dataSavingMode!=='off';
  const root = useRef<HTMLElement>(null);
  const [activated, setActivated] = useState(false);
  const [foreground,setForeground] = useState(!document.hidden);
  useEffect(() => {
    const changed = () => setForeground(!document.hidden);
    document.addEventListener('visibilitychange', changed);
    return () => document.removeEventListener('visibilitychange',changed);
  }, []);
  const manifest = source.manifest ?? {};
  const feeds = manifest.feeds as Array<{key:string;label?:string;options?:Array<{key:string;default?:unknown}>}> | undefined;
  const feed = String(manifest.defaultFeed ?? feeds?.[0]?.key ?? '');
  const filters = JSON.stringify(Object.fromEntries((feeds?.find(item => item.key === feed)?.options ?? []).filter(option => option.default !== undefined).map(option => [option.key,option.default])));
  const privateMode = !prefs.ready || prefs.settings.incognito === true;
  const identity = JSON.stringify([privateMode,source.homeScope,source.source,source.updatedAt,source.enabled,source.installed,source.manifest,feed,filters]);
  const session = useMemo(() => browseSession(source,feed,filters,privateMode),[identity]);
  const snapshot = useSyncExternalStore(session.subscribe,session.getSnapshot);
  const {pages,loading,error} = snapshot;
  const hasPages = pages.length > 0;
  const canLoad = prefs.ready && !directory && !hiddenWorks && (manifest.capabilities as Record<string,unknown> | undefined)?.feed === true && !!feed;
  const name = pluginText(manifest, String(manifest.name ?? source.source));
  const href = '/source/' + encodeURIComponent(source.source);
  const albumHref = feed && (manifest.capabilities as Record<string, unknown> | undefined)?.album === true
    ? '/album/' + encodeURIComponent(source.source) + '?scope=' + encodeURIComponent(JSON.stringify({ feed, options: JSON.parse(filters) }))
    : undefined;

  useEffect(() => {
    const element = root.current;
    if (!element || !visible || !canLoad || !foreground) { setActivated(false); return; }
    const observer = new IntersectionObserver(entries => {
      setActivated(entries.some(entry => entry.isIntersecting));
    });
    observer.observe(element);
    return () => observer.disconnect();
  }, [visible, canLoad, foreground]);

  useEffect(() => {
    if (activated && visible && canLoad) return session.retainVisibleShelf();
    if (!visible || !canLoad) session.pauseIfHidden();
  }, [activated, visible, canLoad, session]);
  useEffect(() => {
    if (!activated || !visible || !canLoad || error || snapshot.paused || loading || snapshot.loadingMore) return;
    const more = !!pages.at(-1)?.page.nextCursor && !pages.some(p => [...p.items,...(p.sections?.flatMap(s=>s.items) ?? [])].some(w=>!w.blocked));
    void session.load(more);
  }, [activated, visible, canLoad, session, snapshot, error]);
  useLayoutEffect(() => {
    if (!visible || !canLoad || privateMode) return;
    const track = root.current?.querySelector<HTMLElement>('.shelf-carousel:not(.home-skeleton-carousel) .shelf-track');
    if (!track) return;
    const key = JSON.stringify([source.source, feed, filters]);
    const saved = window.history.state?.hpShelfOffsets?.[key];
    track.scrollLeft = Number.isFinite(saved) ? saved : session.scrollLeft;
    const save = () => { if (track.isConnected && track.getClientRects().length) session.scrollLeft = track.scrollLeft; };
    const saveEntry = () => {
      if (!track.getClientRects().length) return;
      const state = window.history.state ?? {};
      window.history.replaceState({...state, hpShelfOffsets: {...state.hpShelfOffsets, [key]: track.scrollLeft}}, '');
    };
    track.addEventListener('scroll',save,{passive:true});
    window.addEventListener('hp:before-navigate',saveEntry);
    return () => {
      track.removeEventListener('scroll',save);
      window.removeEventListener('hp:before-navigate',saveEntry);
    };
  }, [session,hasPages,visible,canLoad,privateMode,source.source,feed,filters]);

  const items: ApiWork[] = [];
  const seen = new Set<string>();
  for (const page of pages) {
    const sections = page.sections;
    const grouped = new Set(sections?.flatMap(section => section.items.map(item => item.workId)) ?? []);
    // Android's home preview appends section items in source order to one shelf.
    // Full source pages retain their section boundaries and real pagination.
    const ordered = [...(sections?.flatMap(section => section.items) ?? []), ...page.items.filter(item => !grouped.has(item.workId))];
    for (const item of ordered) { const key=JSON.stringify([item.source,item.workId]); if (!seen.has(key)) { seen.add(key); items.push(item); } }
  }
  const shelf: DiscoveryShelf = {key:source.source,source:source.source,feedKey:feed,title:name,items};
  const nextCursor = pages.at(-1)?.page.nextCursor;
  const loadNext = useCallback(() => { if (nextCursor) void session.load(true); }, [nextCursor,session]);
  const firstBatch = pages.map(page => [...(page.sections?.flatMap(section => section.items) ?? []), ...page.items].filter(work=>!work.blocked)).find(batch=>batch.length);
  const aspect = computeBatchAspect(firstBatch ?? [],String(manifest.type ?? ''),String(manifest.category ?? ''));
  if(directory)return <a className="source-directory-card" href={href} hidden={!visible} onClick={event=>{if(event.button===0&&!event.ctrlKey&&!event.metaKey&&!event.shiftKey&&!event.altKey){event.preventDefault();navigate(href);}}}><span>{name}</span><svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8"><path d="m9 5 7 7-7 7"/></svg></a>;
  return <section ref={root} hidden={!visible} className="source-shelves" data-home-source={source.source} aria-busy={loading}>
    <div className="section-header source-heading"><h2><a href={href} onClick={event => {if(event.button===0&&!event.ctrlKey&&!event.metaKey&&!event.shiftKey&&!event.altKey){event.preventDefault();navigate(href);}}}>{name}</a></h2><div className="source-heading-actions">
      {albumHref && <a href={albumHref} onClick={event => navigateClick(event, navigate, albumHref)}>{t('打开相册')}</a>}
      {!directory && (manifest.capabilities as Record<string,unknown> | undefined)?.feed === true && onToggleHidden ? <button className="source-visibility" disabled={saving} aria-pressed={hiddenWorks} aria-label={t(hiddenWorks ? '显示该站点的作品并自动加载' : '隐藏该站点的作品并停止自动加载')} title={t(hiddenWorks ? '显示该站点的作品并自动加载' : '隐藏该站点的作品并停止自动加载')} onClick={onToggleHidden}><svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="M2 12s3-7 10-7 10 7 10 7-3 7-10 7S2 12 2 12Z"/><circle cx="12" cy="12" r="3"/>{hiddenWorks?<path d="m3 3 18 18"/>:null}</svg></button>:null}<a href={href} onClick={event => {if(event.button===0&&!event.ctrlKey&&!event.metaKey&&!event.shiftKey&&!event.altKey){event.preventDefault();navigate(href);}}}>{t('进入站点')}</a></div></div>
    {canLoad ? <>
      {pages.length ? <ContentShelf shelf={shelf} heading={false} local navigate={navigate} renderItem={renderItem} batchAspect={aspect} loadingMore={snapshot.loadingMore} onReachEnd={activated && visible && nextCursor && !snapshot.paused && !loading && !error ? loadNext : undefined} /> : null}
      {snapshot.paused && !error && <button className="chip" onClick={() => void session.load(true,true)}>{t('继续加载')}</button>}
      {!hasPages && !error ? <HomeShelfSkeleton manifest={manifest} aspect={aspect} /> : null}
      {error ? <div className="source-feed-status" role="status">
        <p>{errorMessage(error)}</p>
        {visible && <ReadVerification source={source.source} error={error} onRetry={() => void session.retry()} />}
        <button className="chip" onClick={() => void session.retry()}>{t('重试')}</button>
      </div> : null}
    </> : !directory && !hiddenWorks && (manifest.capabilities as Record<string,unknown> | undefined)?.subscription ? <div className="source-feed-actions"><a className="chip" href={'/channel/' + encodeURIComponent(source.source)} onClick={event => {if(event.button===0&&!event.ctrlKey&&!event.metaKey&&!event.shiftKey&&!event.altKey){event.preventDefault();navigate(event.currentTarget.getAttribute('href')!);}}}>{t('打开频道')}</a><p className="muted">{t('此站点不提供公开推荐，使用上方的可用入口浏览。')}</p></div> : !directory && !hiddenWorks ? <p className="muted">{t((manifest.capabilities as Record<string,unknown> | undefined)?.reverseSearch || (manifest.capabilities as Record<string,unknown> | undefined)?.metadataSearch || manifest.rankingOnly ? '此站点不提供公开推荐，使用上方的可用入口浏览。' : '此来源不提供公开目录，可从已收藏作品或作品直达链接进入。')}</p> : null}
  </section>;
}

function HomeShelfSkeleton({ manifest, aspect }: { manifest: Record<string, unknown>; aspect: number }) {
  const mediaKind = sourceProtocol.types.find(type => type === manifest.type) ?? (manifest.isPlayable === true ? 'video' : 'comic');
  return <div className="content-shelf shelf-carousel home-skeleton-carousel" role="status" aria-label={t('正在加载')}>
    <button className="shelf-side shelf-side-start" disabled aria-label={t('向前浏览')}><Arrow previous full /></button>
    <div className={'shelf-track home-skeleton-strip ' + shelfAspectClass(aspect) + ' shelf-' + mediaKind} data-media-kind={mediaKind} aria-hidden="true">
      {/* One sizing card follows the real shelf's breakpoints, cover and caption metrics. */}
      <div className="shelf-item">
        <div className={'work-card browse-cover-card media-' + mediaKind}>
          <div className="browse-cover-frame cover" style={{ aspectRatio: String(Number(aspect.toFixed(4))) }} />
          <div className="browse-card-body work-meta" />
        </div>
      </div>
    </div>
    <button className="shelf-side shelf-side-end" disabled aria-label={t('向后浏览')}><Arrow full /></button>
  </div>;
}
