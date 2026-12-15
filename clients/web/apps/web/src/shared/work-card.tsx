import { memo, useContext, useMemo, useRef, useState, type CSSProperties } from 'react';
import { AdaptiveSheet } from '@hentai-park/design-system';
import { workIdentityKey } from '@hentai-park/domain-model';
import type { ApiWork } from '../api.js';
import { CategoryCatalog, SourceNames, hrefFor, navigateClick } from '../app/app-context.js';
import { MediaPlaceholderIcon, computeBatchAspect, mediaLabels, workCoverAspect } from '../browse-ui.js';
import { FavoriteButton } from './favorite-button.js';
import { CategoryEditor } from '../collection-controls.js';
import { CoverImage } from '../cover-image.js';
import { t } from '../i18n.js';
import { TranslatedTag } from '../language-tools.js';
import { useBackDismissable, useSharedSelector } from '../native.js';
import { PreferenceSettingsContext } from '../preferences.js';
import { DiscoveryTitle } from '../discovery-translation.js';
import { HistoryCardActions } from './history-card-actions.js';

function formatCompactMeta(work: ApiWork): string {
  const parts: string[] = [];
  if (typeof work.pages === 'number' && work.pages > 0) parts.push(`${work.pages}P`);
  if (work.duration !== undefined && String(work.duration).trim()) parts.push(String(work.duration));
  if (work.rating !== undefined && work.rating !== null) parts.push(`★ ${work.rating}`);
  if (work.badge) parts.push(work.badge);
  return parts.slice(0, 2).join(' · ');
}

export const WorkCard = memo(function WorkCard({
  work,
  navigate,
  manageCollections = false,
  cacheScope = 'transient',
  selection,
  openHref,
  compact = false,
  progressLabel,
  progressRatio,
  coverAspect,
  layout = 'grid',
  onRemove,
}: {
  work: ApiWork;
  navigate: (to: string) => void;
  manageCollections?: boolean;
  cacheScope?: 'cards' | 'transient';
  selection?: { selected: boolean; toggle: () => void };
  openHref?: string;
  compact?: boolean;
  progressLabel?: string;
  progressRatio?: number;
  coverAspect?: number;
  layout?: 'grid' | 'list';
  onRemove?: () => void;
}) {
  const prefs = useContext(PreferenceSettingsContext);
  const href = hrefFor(work);
  const categoryNames = useContext(CategoryCatalog).names;
  const sourceNames = useContext(SourceNames);
  const identity = workIdentityKey({ source: work.source, id: work.workId });
  const isLive = work.category === 'live';
  const collection = useSharedSelector((s) => s.collections[identity]);
  const incognito = useSharedSelector((s) => s.incognito);
  const progressState = useSharedSelector((s) => (!isLive && s.incognito !== true ? s.progress[identity] : undefined));
  const categories = collection?.categoryIds ?? [];
  const [sheetOpen, setSheetOpen] = useState(false);
  const menuButton = useRef<HTMLButtonElement>(null);
  const closeMenu = () => {
    setSheetOpen(false);
    requestAnimationFrame(() => menuButton.current?.focus({ preventScroll: true }));
  };
  useBackDismissable(sheetOpen, closeMenu);

  const frameAspect = layout === 'list' ? workCoverAspect(work) : coverAspect ?? workCoverAspect(work);
  const actionHref = openHref ?? href;
  const authorText = Array.isArray(work.authors)
    ? work.authors
        .map((a) => (typeof a === 'string' ? a : a?.name ?? a?.label ?? ''))
        .filter(Boolean)
        .join(' · ')
    : '';
  const subtitleLine = [
    prefs.badgeSource !== false ? sourceNames[work.source] ?? work.source : '',
    authorText || work.subtitle || work.workCode || '',
  ]
    .filter(Boolean)
    .join(' · ');
  const scrimMeta = progressLabel ?? formatCompactMeta(work);

  const isFavorite = collection?.favorite === true && prefs.showFavoriteBadge !== false && !isLive;
  const hasUnread = !isLive && prefs.badgeUnread !== false && Number(work.unreadCount) > 0;
  const hasDownloaded = !isLive && prefs.badgeDownloaded !== false && work.downloaded === true;
  const hasTopBadges = isLive || isFavorite || hasUnread || hasDownloaded;

  const computedProgress = (() => {
    if (isLive || incognito === true) return undefined;
    if (typeof progressRatio === 'number' && Number.isFinite(progressRatio)) return Math.max(0, Math.min(1, progressRatio));
    if (!progressState) return undefined;
    if (typeof progressState.page === 'number' && typeof progressState.pageCount === 'number' && progressState.pageCount > 0) {
      return Math.max(0, Math.min(1, (progressState.page + 1) / progressState.pageCount));
    }
    if (typeof progressState.position === 'number' && typeof progressState.duration === 'number' && progressState.duration > 0) {
      return Math.max(0, Math.min(1, progressState.position / progressState.duration));
    }
    return undefined;
  })();

  return (
    <article
      data-site-card={JSON.stringify([work.source, work.workId])}
      className={
        'work-card browse-cover-card media-' +
        work.mediaKind +
        (compact ? ' compact-work-card' : '') +
        (!work.coverAuthorization ? ' without-cover' : '')
      }
      onContextMenu={(e) => {
        if (!sheetOpen && !e.shiftKey) {
          e.preventDefault();
          setSheetOpen(true);
        }
      }}
    >
      {selection ? (
        <label className="work-select">
          <input type="checkbox" checked={selection.selected} onChange={selection.toggle} />
          <span className="sr-only">
            {t('选择作品')} {work.title}
          </span>
        </label>
      ) : null}

      <div
        style={{ aspectRatio: String(Number(frameAspect.toFixed(4))) }}
        className={
          'browse-cover-frame cover ' +
          (!work.coverAuthorization ? 'cover-empty' : '') +
          (work.coverBlurred ? ' source-blurred' : '')
        }
      >
        {work.coverAuthorization ? (
          <CoverImage
            authorization={work.coverAuthorization}
            alt={work.title + t('封面')}
            className="cover-image"
            retryLabel={t('重试封面')}
            scope={cacheScope}
            allowUnblur
          />
        ) : (
          <MediaPlaceholderIcon mediaKind={work.mediaKind} category={work.category} />
        )}
        <a
          href={actionHref}
          className="browse-cover-link"
          aria-label={t('打开作品 ') + work.title}
          onClick={(event) => navigateClick(event, navigate, actionHref)}
        >
          {hasTopBadges ? (
            <div className="browse-cover-top-badges">
              {isLive ? <span className="browse-badge browse-badge-live">LIVE</span> : null}
              {isFavorite ? (
                <span className="browse-badge browse-badge-fav" aria-label={t('已收藏')} title={t('已收藏')}>
                  ★
                </span>
              ) : null}
              {hasUnread ? (
                <span className="browse-badge browse-badge-accent">
                  {work.unreadCount} {t('未读')}
                </span>
              ) : null}
              {hasDownloaded && !hasUnread ? <span className="browse-badge">{t('已下载')}</span> : null}
            </div>
          ) : null}
          {!isLive ? (
            <div className="browse-cover-bottom-scrim">
              <span>{t(work.capabilities.metadataOnly ? '资料' : mediaLabels[work.mediaKind] ?? work.mediaKind)}</span>
              {scrimMeta ? <span>{scrimMeta}</span> : null}
            </div>
          ) : null}
        </a>
        {computedProgress !== undefined && computedProgress > 0 ? (
          <div className="browse-card-progress" aria-hidden="true">
            <span style={{ width: `${Math.round(computedProgress * 100)}%` }} />
          </div>
        ) : null}
        <button
          ref={menuButton}
          type="button"
          className="browse-card-menu-btn"
          aria-haspopup="dialog"
          aria-label={t('更多操作') + ' · ' + work.title}
          onClick={(e) => {
            e.preventDefault();
            e.stopPropagation();
            setSheetOpen(true);
          }}
        >
          ⋯
        </button>
      </div>

      <div className="browse-card-body work-meta">
        <h3 className="browse-card-title">
          <a title={work.title} href={actionHref} onClick={(event) => navigateClick(event, navigate, actionHref)}>
            <DiscoveryTitle text={work.title} />
          </a>
        </h3>
        {subtitleLine ? <p className="browse-card-subtitle">{subtitleLine}</p> : null}
        {work.summary?.trim() ? <p className="work-excerpt">{work.summary}</p> : null}
        {categories.length ? (
          <div className="collection-tags" role="group" aria-label={t('分类')}>
            {categories.map((category) => (
              <span className="collection-tag" key={category}>
                {categoryNames[category] ?? t('已归类')}
              </span>
            ))}
          </div>
        ) : null}
        {manageCollections ? <CategoryEditor source={work.source} workId={work.workId} title={work.title} /> : null}
      </div>

      {sheetOpen ? (
        <AdaptiveSheet open={sheetOpen} title={work.title} closeLabel={t('关闭')} onClose={closeMenu}>
          <p className="muted" style={{ marginTop: 0 }}>
            {sourceNames[work.source] ?? work.source}
            {work.workCode ? ' · ' + work.workCode : ''}
          </p>
          {work.tags?.length ? (
            <div className="tag-row" style={{ marginBottom: 16 }}>
              {work.tags.slice(0, 12).map((tag, index) => (
                <span className="chip" key={index}>
                  <TranslatedTag source={tag.source} label={tag.label} namespace={tag.namespace} />
                </span>
              ))}
            </div>
          ) : null}
          <div className="action-row">
            <a
              className="primary-link"
              href={href}
              onClick={(event) => {
                setSheetOpen(false);
                navigateClick(event, navigate, href);
              }}
            >
              {t('打开作品')}
            </a>
            {!work.capabilities.metadataOnly ? (
              <FavoriteButton key={identity} work={work} className="secondary-link" navigate={navigate} />
            ) : null}
            {!work.capabilities.metadataOnly && !compact ? (
              <a
                className="chip"
                href={href + '#chapter-downloads'}
                onClick={(event) => {
                  setSheetOpen(false);
                  navigateClick(event, navigate, href + '#chapter-downloads');
                }}
              >
                {t('选择章节下载')}
              </a>
            ) : null}
            {work.sourceUrl ? (
              <a className="chip" href={work.sourceUrl} target="_blank" rel="noopener noreferrer">
                {t('打开原站')}
              </a>
            ) : null}
            {onRemove ? (
              <button
                type="button"
                className="chip danger-action"
                onClick={() => {
                  setSheetOpen(false);
                  onRemove();
                }}
              >
                {t('移除')}
              </button>
            ) : null}
          </div>
          {!work.capabilities.metadataOnly && (!compact || collection?.favorite) ? (
            <CategoryEditor source={work.source} workId={work.workId} title={work.title} />
          ) : null}
          <HistoryCardActions work={work} />
        </AdaptiveSheet>
      ) : null}
    </article>
  );
});

export function WorkGrid({
  firstAspect,
  items,
  view,
  navigate,
  manageCollections = false,
  cacheScope = 'transient',
  selection,
  editorial = false,
}: {
  firstAspect?: number;
  items: ApiWork[];
  view: 'grid' | 'list';
  navigate: (to: string) => void;
  manageCollections?: boolean;
  cacheScope?: 'cards' | 'transient';
  selection?: { keys: string[]; toggle: (key: string) => void };
  editorial?: boolean;
}) {
  const settings = useContext(PreferenceSettingsContext);
  const [showBlocked, setShowBlocked] = useState(false);
  const visible = useMemo(() => (showBlocked ? items : items.filter((work) => !work.blocked)), [items, showBlocked]);
  const selectedSet = useMemo(() => (selection ? new Set(selection.keys) : undefined), [selection?.keys]);
  const hasBlocked = useMemo(() => items.some((work) => work.blocked), [items]);
  const batchAspect = useMemo(() => firstAspect ?? computeBatchAspect(visible), [firstAspect, visible]);
  const isLandscape = view !== 'list' && batchAspect > 1.15;
  const userCols = view !== 'list' && Number(settings.gridColumns) > 0 ? Math.min(8, Math.max(1, Math.round(Number(settings.gridColumns)))) : 0;
  return (
    <>
      {hasBlocked ? (
        <button className="chip" aria-pressed={showBlocked} onClick={() => setShowBlocked((value) => !value)}>
          {showBlocked ? t('应用屏蔽规则') : t('临时显示原始结果')}
        </button>
      ) : null}
      <div
        className={
          'work-grid' +
          (view === 'list' ? ' list-view' : '') +
          (isLandscape ? ' grid-landscape' : '') +
          (view === 'list' && editorial ? ' editorial-list' : '')
        }
        data-user-cols={userCols > 0 ? 'true' : undefined}
        style={
          userCols > 0
            ? ({
                '--user-grid-cols': String(userCols),
                '--mobile-grid-cols': String(Math.min(userCols, 2)),
              } as CSSProperties)
            : undefined
        }
      >
        {visible.length === 0 && items.length > 0 ? <p role="status">{t('结果已被屏蔽规则过滤。')}</p> : null}
        {visible.map((work) => {
          const key = workIdentityKey({ source: work.source, id: work.workId });
          return (
            <WorkCard
              key={key}
              work={work}
              navigate={navigate}
              manageCollections={manageCollections}
              cacheScope={cacheScope}
              coverAspect={batchAspect}
              layout={view}
              selection={
                selection
                  ? {
                      selected: selectedSet!.has(key),
                      toggle: () => selection.toggle(key),
                    }
                  : undefined
              }
            />
          );
        })}
      </div>
    </>
  );
}
