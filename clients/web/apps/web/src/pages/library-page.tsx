import { useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { EmptyState, SegmentedTabs, StatusMessage, confirmAction } from '@hentai-park/design-system';
import { workIdentityKey } from '@hentai-park/domain-model';
import { allPages, api, historyScopeKey, request, type ApiWork, type LibraryEntry } from '../api.js';
import { CategoryCatalog, SourceNames, identityMatches, navigateClick } from '../app/app-context.js';
import { categoryLabels, domainOrder } from '../browse-ui.js';
import { CategoryEditor } from '../collection-controls.js';
import { CoverImage } from '../cover-image.js';
import {AuthorShelf} from '../author-playlists.js';
import { LibraryManagement } from '../data-controls.js';
import { t } from '../i18n.js';
import { LibraryBatch } from '../library-batch.js';
import { LibraryMigration } from '../library-migration.js';
import { useSharedState } from '../native.js';
import { PageHeader, StateView, errorMessage, useAsync, useServerVersion } from '../page-ui.js';
import { PreferenceFields } from '../preference-fields.js';
import { usePreferences } from '../preferences.js';
import { WorkGrid } from '../shared/work-card.js';

export function LibraryPage({
  navigate,
  view,
  category,
}: {
  navigate: (to: string) => void;
  view: 'favorites' | 'history' | 'continue' | 'recent';
  category: string;
}) {
  const prefs = usePreferences();
  const p = prefs.settings;
  const shared = useSharedState();
  const categoryNames = useContext(CategoryCatalog).names;
  const sourceNames = useContext(SourceNames);
  const historyCategories = new URLSearchParams(window.location.search).get('categories') ?? undefined;
  const historyMode = view === 'history' || view === 'continue';
  const version = useServerVersion();
  const [checking, setChecking] = useState(false);
  const [checkMessage, setCheckMessage] = useState('');
  const activeCheck = useRef<AbortController | null>(null);
  useEffect(() => {
    setChecking(false);
    setCheckMessage('');
    return () => {
      activeCheck.current?.abort();
      activeCheck.current = null;
    };
  }, [category, view]);

  const state = useAsync(
    async (signal) => {
      const [library, history, works] = await Promise.all([
        allPages(api.library),
        allPages((params) => api.history({ ...params, categories: historyCategories })),
        request<{ items: ApiWork[] }>('/api/v1/library/works', { signal }),
      ]);
      return { library, history, works: works.items, failures: 0 };
    },
    [historyCategories],
    undefined,
    { refreshKey: version },
  );
  const updatesFeed = useAsync(
    (signal) => (view === 'recent' ? api.libraryUpdates({ limit: 100 }, signal) : Promise.resolve(undefined)),
    [view, version],
  );
  const sourceState = useAsync(() => allPages(api.sources), [version]);

  const checkUpdates = async () => {
    if (activeCheck.current) {
      activeCheck.current.abort();
      return;
    }
    const current = new AbortController();
    activeCheck.current = current;
    setChecking(true);
    setCheckMessage('');
    try {
      const result = await request<{ checked: number; updated: number; failed?: number }>('/api/v1/library/check-updates', {
        method: 'POST',
        body: JSON.stringify(category ? { category } : {}),
        signal: current.signal,
      });
      if (activeCheck.current !== current) return;
      setCheckMessage(`${t('检查完成')} · ${result.checked} / +${result.updated}`);
    } catch (reason) {
      if (activeCheck.current === current) setCheckMessage(current.signal.aborted ? t('已取消') : errorMessage(reason));
    } finally {
      if (activeCheck.current === current) {
        activeCheck.current = null;
        setChecking(false);
        window.dispatchEvent(new Event('hp:invalidate'));
      }
    }
  };

  const data = state.data;

  const params = new URLSearchParams(window.location.search);
  const display = params.get('display') ?? String(p[view === 'history' || view === 'continue' ? 'historyDisplay' : 'libraryDisplay']);
  const sort = params.get('sort') ?? (historyMode ? 'read' : String(p.librarySort));
  const ascending = p.librarySortAsc === true;
  const filter = params.get('q') ?? '';
  const historySource = params.get('source') ?? '';
  const requestedPage = Number(params.get('page'));
  const page = Number.isSafeInteger(requestedPage) && requestedPage > 0 ? requestedPage : 1;
  const pageSize = 24;

  const url = (patch: Record<string, string>) => {
    const next = new URLSearchParams(window.location.search);
    for (const [key, value] of Object.entries(patch)) {
      if (value) next.set(key, value);
      else next.delete(key);
    }
    return (view === 'history' || view === 'continue' ? '/history' : '/library') + (next.size ? '?' + next.toString() : '');
  };

  const byKey = useMemo(
    () => new Map((data?.works ?? []).map((work) => [workIdentityKey({ source: work.source, id: work.workId }), work])),
    [data?.works],
  );
  const historyByWorkKey = useMemo(() => {
    const map = new Map<string, NonNullable<typeof data>['history']>();
    for (const row of data?.history ?? []) {
      const key = workIdentityKey({ source: row.source, id: row.workId });
      const list = map.get(key);
      if (list) list.push(row);
      else map.set(key, [row]);
    }
    return map;
  }, [data?.history]);
  const completedDownloadWorkKeys = useMemo(() => {
    const set = new Set<string>();
    if (!p.libraryFilterDownloaded) return set;
    for (const row of Object.values(shared.downloads)) {
      if (row.status !== 'completed') continue;
      try {
        const parts = JSON.parse(row.key.replace(/^download:/, ''));
        if (typeof parts[0] === 'string' && typeof parts[1] === 'string') {
          set.add(workIdentityKey({ source: parts[0], id: parts[1] }));
        }
      } catch {
        /* Ignore malformed download keys */
      }
    }
    return set;
  }, [shared.downloads, p.libraryFilterDownloaded]);

  const lowerFilter = filter.toLocaleLowerCase();
  const matches = useCallback(
    (item: { source: string; workId: string; workTitle?: string | null }) =>
      !lowerFilter ||
      [item.source, item.workId, item.workTitle ?? byKey.get(workIdentityKey({ source: item.source, id: item.workId }))?.title ?? '']
        .join(' ')
        .toLocaleLowerCase()
        .includes(lowerFilter),
    [lowerFilter, byKey],
  );
  const sourceFilter = Array.isArray(p.libraryFilterSources) ? (p.libraryFilterSources as string[]) : [];
  const sourceFilterSet = useMemo(() => (sourceFilter.length ? new Set(sourceFilter) : undefined), [p.libraryFilterSources]);

  const allRows = useMemo(() => {
    if (historyMode) return [];
    const extraMatch = (item: { source: string; workId: string }) => {
      const key = workIdentityKey({ source: item.source, id: item.workId });
      const work = byKey.get(key);
      const hist = historyByWorkKey.get(key) ?? [];
      return (
        (!sourceFilterSet || sourceFilterSet.has(item.source)) &&
        (p.libraryFilterKind === 'all' || work?.mediaKind === p.libraryFilterKind) &&
        (!p.libraryFilterDownloaded || completedDownloadWorkKeys.has(key)) &&
        (!p.libraryFilterUnread ||
          (work?.unreadCount != null ? work.unreadCount > 0 : !hist.length || hist.some((row) => row.readState !== 'read')))
      );
    };
    const sortValue = (item: LibraryEntry) => {
      const key = workIdentityKey({ source: item.source, id: item.workId });
      const work = byKey.get(key);
      return sort === 'title'
        ? work?.title ?? item.workId
        : sort === 'read'
          ? historyByWorkKey.get(key)?.[0]?.updatedAt ?? ''
          : sort === 'updated'
            ? work?.contentUpdatedAt ?? item.updatedAt
            : item.favoritedAt ?? item.updatedAt;
    };
    return (data?.library ?? [])
      .filter((item) => item.favorite && (!category || item.categoryIds.includes(category)))
      .filter(matches)
      .filter(extraMatch)
      .filter((item) => view !== 'recent' || Boolean(byKey.get(workIdentityKey({ source: item.source, id: item.workId }))?.contentUpdatedAt))
      .sort((a, b) => (ascending ? 1 : -1) * sortValue(a).localeCompare(sortValue(b)));
  }, [
    historyMode,
    data?.library,
    category,
    matches,
    byKey,
    historyByWorkKey,
    sourceFilterSet,
    p.libraryFilterKind,
    p.libraryFilterDownloaded,
    completedDownloadWorkKeys,
    p.libraryFilterUnread,
    view,
    sort,
    ascending,
  ]);

  const rows = useMemo(() => allRows.slice((page - 1) * pageSize, page * pageSize), [allRows, page, pageSize]);
  const works = useMemo(
    () =>
      rows
        .map((item) => byKey.get(workIdentityKey({ source: item.source, id: item.workId })))
        .filter((item): item is ApiWork => Boolean(item)),
    [rows, byKey],
  );
  const unavailable = useMemo(
    () => rows.filter((item) => !byKey.has(workIdentityKey({ source: item.source, id: item.workId }))),
    [rows, byKey],
  );
  const categories = useMemo(
    () => [...new Set((data?.library ?? []).flatMap((item) => item.categoryIds))].sort(),
    [data?.library],
  );

  const history = useMemo(() => {
    if (!historyMode) return [];
    return (data?.history ?? [])
      .filter((item) => !historySource || item.source === historySource)
      .filter(matches)
      .filter((item) => view !== 'continue' || (item.readState !== 'read' && (item.pageCount == null || item.page == null || item.page + 1 < item.pageCount)))
      .sort((a, b) =>
        sort === 'title'
          ? (a.workTitle ?? byKey.get(workIdentityKey({ source: a.source, id: a.workId }))?.title ?? a.workId).localeCompare(
              b.workTitle ?? byKey.get(workIdentityKey({ source: b.source, id: b.workId }))?.title ?? b.workId,
              'zh-CN',
            )
          : (b.updatedAt ?? '').localeCompare(a.updatedAt ?? ''),
      );
  }, [historyMode, data?.history, historySource, matches, byKey, view, sort]);

  const total = historyMode ? history.length : view === 'recent' ? updatesFeed.data?.items.length ?? 0 : allRows.length;

  const [selected, setSelected] = useState<string[]>([]);
  const [selectionBusy, setSelectionBusy] = useState(false);
  const [selectionError, setSelectionError] = useState('');
  const toggleSelected = (key: string) =>
    setSelected((value) => (value.includes(key) ? value.filter((item) => item !== key) : [...value, key]));

  const removeSelected = async () => {
    if (!selected.length) return;
    const ok = await confirmAction({
      title: t(historyMode ? '删除选中的历史记录？' : '取消收藏选中的作品？'),
      confirmLabel: historyMode ? t('删除历史') : t('移除收藏'),
      danger: true,
    });
    if (!ok) return;
    setSelectionBusy(true);
    setSelectionError('');
    try {
      if (historyMode) {
        await api.deleteHistoryEntries(selected);
        setSelected([]);
      } else {
        const results = await Promise.allSettled(
          selected.map((key) => {
            const item = (data?.library ?? []).find((row) => workIdentityKey({ source: row.source, id: row.workId }) === key);
            return item
              ? api.setLibrary({
                  source: item.source,
                  workId: item.workId,
                  favorite: false,
                  categoryIds: item.categoryIds,
                  version: item.version,
                })
              : Promise.reject(new Error(t('内容已发生变化，请刷新后重试。')));
          }),
        );
        const failed = selected.filter((_, index) => results[index]?.status === 'rejected');
        setSelected(failed);
        if (failed.length) setSelectionError(t('部分操作失败，失败项仍处于选中状态。'));
      }
      window.dispatchEvent(new Event('hp:invalidate'));
    } catch (error) {
      setSelectionError(errorMessage(error));
    } finally {
      setSelectionBusy(false);
    }
  };

  useEffect(() => {
    setSelected([]);
    setSelectionError('');
  }, [view, historySource, historyCategories, category, filter]);

  const historySelectionActive = historyMode && selected.length > 0 && !selectionBusy;
  useEffect(() => {
    if (!historySelectionActive) return;
    const cancelSelection = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || event.defaultPrevented || event.isComposing || document.querySelector('dialog[open]')) return;
      event.preventDefault();
      setSelected([]);
    };
    window.addEventListener('keydown', cancelSelection);
    return () => window.removeEventListener('keydown', cancelSelection);
  }, [historySelectionActive]);

  const clearHistoryScope = async () => {
    const scope = [historySource && (sourceNames[historySource] ?? historySource),
      historyCategories?.split(',').map(key => t(categoryLabels[key] ?? key)).join(' / ')]
      .filter(Boolean).join(' · ');
    if (!await confirmAction({
      title: scope ? t('清空此范围的访问历史？') : t('清空全部访问历史？此操作不删除收藏或下载。'),
      description: scope || undefined,
      confirmLabel: t('清空历史'),
      danger: true,
    })) return;
    setSelectionBusy(true);
    setSelectionError('');
    try {
      await api.clearHistoryScope(historySource || undefined, historyCategories);
      setSelected([]);
      window.dispatchEvent(new Event('hp:invalidate'));
    } catch (error) {
      setSelectionError(errorMessage(error));
    } finally {
      setSelectionBusy(false);
    }
  };

  const distinctLibrarySources = [...new Set((data?.library ?? []).map((row) => row.source))];

  return (
    <>
      {selectionError ? (
        <StatusMessage tone="danger" title={t('操作未完成，请重试。')}>
          {selectionError}
        </StatusMessage>
      ) : null}
      {prefs.busy ? <p role="status">{t('正在保存…')}</p> : null}
      {prefs.error ? <p role="status">{prefs.error}</p> : null}

      <PageHeader title={t(historyMode ? '历史' : '收藏')}>
        <a
          className="chip"
          href={historyMode ? '/library' : '/history'}
          onClick={(event) => navigateClick(event, navigate, event.currentTarget.getAttribute('href')!)}
        >
          {t(historyMode ? '收藏' : '历史')}
        </a>
        <a
          className="chip"
          href="/tavern"
          onClick={(event) => navigateClick(event, navigate, '/tavern')}
        >
          {t('酒馆')}
        </a>
        {historyMode ? (
          <button className="chip danger-action" disabled={selectionBusy || !state.data || !data?.history.some((row) => !historySource || row.source === historySource)}
            onClick={() => void clearHistoryScope()}>
            {t('清空历史')}
          </button>
        ) : null}
      </PageHeader>

      {selected.length ? (
        <div className="selection-toolbar action-row" role="toolbar">
          <strong>{t('已选 {value0}', { value0: selected.length })}</strong>
          {!historyMode ? (
            <>
              <LibraryBatch
                items={(data?.library ?? []).filter((item) =>
                  selected.includes(workIdentityKey({ source: item.source, id: item.workId })),
                )}
                categories={categoryNames}
                onComplete={(failed) => setSelected(failed.map((item) => workIdentityKey({ source: item.source, id: item.workId })))}
              />
              <LibraryMigration
                items={(data?.library ?? []).filter((item) =>
                  selected.includes(workIdentityKey({ source: item.source, id: item.workId })),
                )}
                works={data?.works ?? []}
                sources={sourceState.data ?? []}
                incognito={p.incognito === true}
                onComplete={(failed) => setSelected(failed.map((item) => workIdentityKey({ source: item.source, id: item.workId })))}
              />
            </>
          ) : null}
          <button className="chip danger-action" disabled={selectionBusy} onClick={() => void removeSelected()}>
            {historyMode ? t('删除历史') : t('移除收藏')}
          </button>
          <button className="chip" onClick={() => setSelected([])}>
            {t('取消选择')}
          </button>
        </div>
      ) : null}

      {!historyMode && <AuthorShelf/>}
      {!historyMode && <details className="browse-tools">
        <summary>{t('分类与历史管理')}</summary>
        <LibraryManagement />
      </details>}

      {!historyMode ? (
        <div className="action-row" style={{ alignItems: 'center', justifyContent: 'space-between' }}>
          <SegmentedTabs
            ariaLabel={t('书架视图')}
            value={view === 'recent' ? 'recent' : 'favorites'}
            onChange={(next) => navigate(next === 'recent' ? '/library?view=recent' : '/library')}
            items={[
              { value: 'favorites', label: t('收藏') },
              { value: 'recent', label: t('更新'), badge: updatesFeed.data?.items.length || undefined },
            ]}
          />
          <button className="chip" onClick={() => void checkUpdates()}>
            {checking ? t('取消') : t('检查收藏更新')}
          </button>
        </div>
      ) : (
        <label className="history-mode-switch">
          <input
            type="checkbox"
            checked={view === 'continue'}
            onChange={(event) => navigate(url({ mode: event.target.checked ? 'continue' : '', page: '' }))}
          />
          {t('继续阅读')}
        </label>
      )}
      {checkMessage ? <p role="status">{checkMessage}</p> : null}

      <div className="history-toolbar">
        <div className="history-primary-filters">
          <label>
            {t(historyMode ? '搜索' : '查找收藏')}
            <input value={filter} onChange={(event) => navigate(url({ q: event.target.value, page: '' }))} />
          </label>
          {historyMode && <label>
            {t('内容范围')}
            <select value={historyCategories ?? 'all'} onChange={(event) => navigate(url({
              categories: event.target.value === 'all' ? '' : event.target.value, source: '', page: '',
            }))}>
              <option value="all">{t('全部')}</option>
              {historyCategories !== undefined && !domainOrder.some(key => key === historyCategories) &&
                <option value={historyCategories}>{historyCategories.split(',').map(key => t(categoryLabels[key] ?? key)).join(' / ') || t('没有结果')}</option>}
              {domainOrder.map(key => <option key={key} value={key}>{t(categoryLabels[key] ?? key)}</option>)}
            </select>
          </label>}
          {historyMode && <label>
            {t('筛选站点')}
            <select value={historySource} onChange={(event) => navigate(url({ source: event.target.value, page: '' }))}>
              <option value="">{t('全部站点')}</option>
              {[...new Set([historySource, ...(data?.history ?? []).map((entry) => entry.source)].filter(Boolean))].sort().map((source) =>
                <option key={source} value={source}>{sourceNames[source] ?? source}</option>)}
            </select>
          </label>}
          <label>
            {t('排序')}
            <select
              aria-label={t(historyMode ? '排序' : '收藏排序')}
              value={sort}
              onChange={(event) => {
                const value = event.target.value;
                if (historyMode) navigate(url({ sort: value, page: '' }));
                else void prefs.save({ librarySort: value }).then(() => navigate(url({ sort: value, page: '' })));
              }}
            >
              {!historyMode && <option value="added">{t('收藏时间')}</option>}
              <option value="read">{t('阅读时间')}</option>
              {!historyMode && <option value="updated">{t('最近更新')}</option>}
              <option value="title">{t('标题')}</option>
            </select>
          </label>
          <label>
            {t('视图')}
            <select
              aria-label={t(historyMode ? '历史视图' : '收藏视图')}
              value={display}
              onChange={(event) => {
                const value = event.target.value;
                void prefs
                  .save({ [historyMode ? 'historyDisplay' : 'libraryDisplay']: value })
                  .then(() => navigate(url({ display: value })));
              }}
            >
              <option value="grid">{t('网格')}</option>
              <option value="list">{t('列表')}</option>
            </select>
          </label>
        </div>
        {!historyMode && <details className="history-advanced">
          <summary>{t('筛选与显示')}</summary>
          <div className="history-advanced-fields">
            <PreferenceFields
              keys={['librarySortAsc', 'libraryFilterKind', 'libraryFilterDownloaded', 'libraryFilterUnread']}
              disabled={!prefs.ready}
              settings={p}
              onChange={(patch) => void prefs.save(patch)}
            />
            {distinctLibrarySources.length > 0 ? (
              <div style={{ gridColumn: '1 / -1' }}>
                <small className="muted">{t('站点筛选')}</small>
                <div className="multi-pill-group">
                  {distinctLibrarySources.map((src) => {
                    const active = sourceFilter.includes(src);
                    return (
                      <button
                        key={src}
                        type="button"
                        className={`chip ${active ? 'active' : ''}`}
                        aria-pressed={active}
                        onClick={() =>
                          void prefs.save({
                            libraryFilterSources: active ? sourceFilter.filter((s) => s !== src) : [...sourceFilter, src],
                          })
                        }
                      >
                        {sourceNames[src] ?? src}
                      </button>
                    );
                  })}
                </div>
              </div>
            ) : null}
          </div>
        </details>}
      </div>

      {!historyMode && view !== 'recent' ? (
        <div className="filter-row">
          <button
            type="button"
            className={`chip ${!category ? 'active' : ''}`}
            onClick={() => navigate(url({ category: '', page: '' }))}
          >
            {t('全部收藏')}
          </button>
          {categories.map((id) => (
            <button
              key={id}
              type="button"
              className={`chip ${category === id ? 'active' : ''}`}
              onClick={() => navigate(url({ category: id, page: '' }))}
            >
              {categoryNames[id] ?? id}
            </button>
          ))}
        </div>
      ) : null}

      <StateView loading={state.loading && !data} error={data ? undefined : state.error} empty={false}>
        {historyMode ? (
          history.length ? (
            <ul className={'chapter-list ' + (display === 'grid' ? 'history-grid' : '')}>
              {history.slice((page - 1) * pageSize, page * pageSize).map((entry) => {
                const work = byKey.get(workIdentityKey({ source: entry.source, id: entry.workId }));
                const workHref = '/work/' + [entry.source, entry.workId].map(encodeURIComponent).join('/');
                const play = entry.nodeType
                  ? ['audio', 'video'].includes(entry.nodeType)
                  : (entry.mediaKind ?? work?.mediaKind) === 'video' || (entry.mediaKind ?? work?.mediaKind) === 'voice';
                const href = entry.chapterId
                  ? (play ? '/watch/' : '/read/') + [entry.source, entry.workId, entry.chapterId].map(encodeURIComponent).join('/')
                  : workHref;
                const rowKey = historyScopeKey(entry);
                return (
                  <li key={rowKey}>
                    <label>
                      <input type="checkbox" checked={selected.includes(rowKey)} onChange={() => toggleSelected(rowKey)} />
                      <span>
                        <a href={workHref} onClick={(event) => navigateClick(event, navigate, workHref)}>
                          {entry.workTitle ?? work?.title ?? entry.workId}
                        </a>
                        <small className="chapter-state">
                          {entry.chapterTitle ?? entry.chapterId ?? t('作品')}
                          {entry.page !== null && entry.page !== undefined ? t(' · 第') + (entry.page + 1) + t('页') : ''}
                          {entry.position ? ' · ' + Math.floor(entry.position) + t('秒') : ''}
                        </small>
                      </span>
                    </label>
                    <a className="chip" href={href} onClick={(event) => navigateClick(event, navigate, href)}>
                      {play ? t('继续播放') : t('继续阅读')}
                    </a>
                  </li>
                );
              })}
            </ul>
          ) : (
            <EmptyState title={t('暂无历史')} detail={t('浏览过的作品会显示在这里。')} />
          )
        ) : view === 'recent' ? (
          updatesFeed.data?.items.length ? (
            <ul className="chapter-list">
              {updatesFeed.data.items.filter(matches).map((item) => {
                const play = item.mediaKind === 'video' || item.mediaKind === 'voice';
                const chapterHref =
                  (play ? '/watch/' : '/read/') +
                  [item.source, item.workId, item.chapterId].map(encodeURIComponent).join('/');
                const workHref = '/work/' + [item.source, item.workId].map(encodeURIComponent).join('/');
                return (
                  <li key={item.source + ':' + item.workId + ':' + item.chapterId} style={{ gap: 14 }}>
                    {item.coverAuthorization ? (
                      <div style={{ width: 52, aspectRatio: '3 / 4', borderRadius: 8, overflow: 'hidden', flexShrink: 0 }}>
                        <CoverImage authorization={item.coverAuthorization} alt={item.workTitle} allowUnblur />
                      </div>
                    ) : null}
                    <span style={{ flex: 1 }}>
                      <a href={workHref} onClick={(e) => navigateClick(e, navigate, workHref)}>
                        <strong>{item.workTitle}</strong>
                      </a>
                      <small className="chapter-state">
                        {item.chapterTitle} · {sourceNames[item.source] ?? item.source} ·{' '}
                        {new Date(item.updatedAt).toLocaleDateString()}
                      </small>
                    </span>
                    <a className="primary-link" href={chapterHref} onClick={(e) => navigateClick(e, navigate, chapterHref)}>
                      {play ? t('开始播放') : t('开始阅读')}
                    </a>
                  </li>
                );
              })}
            </ul>
          ) : (
            <EmptyState title={t('暂无更新')} detail={t('检查收藏更新后，未读新章节会按时间显示在这里。')} />
          )
        ) : (
          <>
            {works.length ? (
              <WorkGrid
                selection={{ keys: selected, toggle: toggleSelected }}
                items={works}
                view={display === 'list' ? 'list' : 'grid'}
                navigate={navigate}
                manageCollections
              />
            ) : null}
            {unavailable.length ? (
              <ul className="chapter-list">
                {unavailable.map((entry) => (
                  <li key={workIdentityKey({ source: entry.source, id: entry.workId })}>
                    <span>
                      {entry.source} · {entry.workId}
                      {t('（详情暂不可用）')}
                    </span>
                    <CategoryEditor source={entry.source} workId={entry.workId} title={entry.workId} />
                  </li>
                ))}
              </ul>
            ) : null}
            {!rows.length ? (
              <EmptyState
                title={category ? t('此分类暂无作品') : t('暂无收藏')}
                detail={t('可在作品详情中收藏或编辑分类。')}
              />
            ) : null}
          </>
        )}
      </StateView>

      {view !== 'recent' ? (
        <nav className="action-row" aria-label={t('收藏分页')}>
          <span>
            {total}
            {t(' 项 · 第 ')}
            {page}
            {t(' 页')}
          </span>
          {page > 1 ? (
            <a className="chip" href={url({ page: String(page - 1) })} onClick={(event) => navigateClick(event, navigate, url({ page: String(page - 1) }))}>
              {t('上一页')}
            </a>
          ) : null}
          {page * pageSize < total ? (
            <a className="chip" href={url({ page: String(page + 1) })} onClick={(event) => navigateClick(event, navigate, url({ page: String(page + 1) }))}>
              {t('下一页')}
            </a>
          ) : null}
        </nav>
      ) : null}
    </>
  );
}
