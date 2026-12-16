import { useEffect, useRef, useState, type ReactNode } from 'react';
import { t } from './i18n.js';
import type { ApiWork, DiscoveryShelf } from './api.js';
import { domainDimension, domainMedia, domainOrder as publicDomainOrder } from '@hentai-park/domain-model';

export const PORTRAIT_COVER_ASPECT = 7 / 10;

export function defaultCoverAspect(mediaKind?: string, category?: string): number {
  if (category === 'shortvideo' || category === 'aiDrama') return 9 / 16;
  if (category === 'live' || mediaKind === 'video' || mediaKind === 'article') return 16 / 9;
  if (mediaKind === 'voice' || mediaKind === 'game') return 1;
  return PORTRAIT_COVER_ASPECT;
}

/**
 * Computes a uniform batch cover aspect ratio for a grid or horizontal shelf,
 * matching Android ParkKit.siteGridAspect: median clamped to 0.5–1.9, novels locked 7:10.
 */
export function computeBatchAspect(
  works: ReadonlyArray<Pick<ApiWork, 'coverAspect' | 'mediaKind' | 'category'>>,
  fallbackKind?: string,
  fallbackCategory?: string,
): number {
  const first = works[0];
  const kind = fallbackKind ?? first?.mediaKind;
  const cat = fallbackCategory ?? first?.category;
  if (kind === 'novel' || cat === 'novel' || first?.mediaKind === 'novel' || first?.category === 'novel') {
    return PORTRAIT_COVER_ASPECT;
  }
  const aspects = works
    .map((work) => work.coverAspect)
    .filter((value): value is number => typeof value === 'number' && Number.isFinite(value) && value > 0)
    .sort((a, b) => a - b);
  if (!aspects.length) {
    return defaultCoverAspect(kind, cat);
  }
  const median = aspects[Math.floor(aspects.length / 2)]!;
  return Math.max(0.5, Math.min(1.9, median));
}

export function workCoverAspect(work: Pick<ApiWork, 'coverAspect' | 'mediaKind' | 'category'>): number {
  if (work.mediaKind === 'novel' || work.category === 'novel') return PORTRAIT_COVER_ASPECT;
  if (typeof work.coverAspect === 'number' && Number.isFinite(work.coverAspect) && work.coverAspect > 0) {
    return Math.max(0.5, Math.min(1.9, work.coverAspect));
  }
  return defaultCoverAspect(work.mediaKind, work.category);
}

export function shelfAspectClass(aspect: number): string {
  if (aspect > 1.15) return 'shelf-landscape';
  if (aspect >= 0.9) return 'shelf-square';
  return 'shelf-portrait';
}

export function MediaPlaceholderIcon({ mediaKind, category }: { mediaKind?: string; category?: string }) {
  const kind = category === 'asmr' ? 'voice' : category === 'game' || category === 'onlineGame' ? 'game' : mediaKind;
  return (
    <span className="cover-empty-icon" aria-hidden="true">
      {kind === 'voice' ? (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round">
          <path d="M4 13a8 8 0 0 1 16 0" />
          <rect x="3" y="13" width="4" height="7" rx="1.5" />
          <rect x="17" y="13" width="4" height="7" rx="1.5" />
        </svg>
      ) : kind === 'game' ? (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round">
          <rect x="2" y="7" width="20" height="11" rx="4" />
          <path d="M6 12.5h4M8 10.5v4" />
          <circle cx="15.5" cy="11.5" r="1" fill="currentColor" />
          <circle cx="18" cy="13.5" r="1" fill="currentColor" />
        </svg>
      ) : kind === 'video' || category === 'live' || category === 'shortvideo' ? (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round">
          <rect x="3" y="5" width="18" height="14" rx="2.5" />
          <path d="m10 9 5 3-5 3z" fill="currentColor" />
        </svg>
      ) : kind === 'article' || category === 'feed' ? (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round">
          <rect x="4" y="3" width="16" height="18" rx="2" />
          <path d="M8 8h8M8 12h8M8 16h5" />
        </svg>
      ) : (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round">
          <path d="M4 5.5A2.5 2.5 0 0 1 6.5 3H20v17H6.5A2.5 2.5 0 0 0 4 22z" />
          <path d="M4 5.5V20M8 7h8M8 11h6" />
        </svg>
      )}
    </span>
  );
}

export function ViewModeToggle<T extends 'grid' | 'list' | 'grouped'>({
  value,
  onChange,
  options,
  ariaLabel,
}: {
  value: T;
  onChange: (next: T) => void;
  options?: ReadonlyArray<{ value: T; label: string }>;
  ariaLabel?: string;
}) {
  const list = (options ?? [
    { value: 'grid' as T, label: t('网格') },
    { value: 'list' as T, label: t('列表') },
  ]);
  return (
    <div className="segmented-tabs view-mode-toggle" role="group" aria-label={ariaLabel ?? t('视图')}>
      {list.map((option) => (
        <button
          key={option.value}
          type="button"
          className={`segmented-tab ${value === option.value ? 'active' : ''}`}
          aria-pressed={value === option.value}
          onClick={() => onChange(option.value)}
        >
          {option.value === 'grid' ? (
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
              <rect x="3" y="3" width="7" height="7" rx="1" />
              <rect x="14" y="3" width="7" height="7" rx="1" />
              <rect x="3" y="14" width="7" height="7" rx="1" />
              <rect x="14" y="14" width="7" height="7" rx="1" />
            </svg>
          ) : option.value === 'list' ? (
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
              <path d="M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01" />
            </svg>
          ) : (
            <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
              <rect x="3" y="4" width="18" height="6" rx="1.5" />
              <rect x="3" y="14" width="18" height="6" rx="1.5" />
            </svg>
          )}
          <span>{option.label}</span>
        </button>
      ))}
    </div>
  );
}

export const categoryLabels: Record<string, string> = {feed:'吃瓜',doujin:'本子',anime:'里番',aiDrama:'AI短剧',jav:'JAV',adult:'成人视频',shortvideo:'短视频',recording:'录播',gallery:'三次元美图',illustration:'二次元美图',game:'游戏资源',onlineGame:'在线游戏',other:'创作社区',live:'直播',novel:'小说',tavern:'酒馆',asmr:'音声'};
export const domainOrder = [...publicDomainOrder];
export function categoryInScope(category:string,dimension:string,media:string) {
  const dimensionMatches=dimension==='all'||(dimension==='twoD'&&!domainDimension.threeD.includes(category as never))||(dimension==='threeD'&&!domainDimension.twoD.includes(category as never));
  const kind=domainMedia.image.includes(category as never)?'image':domainMedia.video.includes(category as never)?'video':domainMedia.voice.includes(category as never)?'voice':'other';
  return dimensionMatches&&(media==='all'||media===kind);
}
export const mediaLabels: Record<string, string> = { comic: '漫画', novel: '小说', video: '视频', voice: '音声', article: '文章', game: '游戏', tavern: '角色卡', mixed: '混合', unknown: '未知' };
export const domainHref = (category: string) => '/domain/' + encodeURIComponent(category);
export function shelfHref(shelf: DiscoveryShelf) {
  const base = '/source/' + encodeURIComponent(shelf.source);
  return shelf.sectionIndex !== undefined ? base : shelf.feedKey ? base + '?feed=' + encodeURIComponent(shelf.feedKey) : base;
}

/** A preview keeps the source's order; its link opens the actual source feed. */
export function ContentShelf({
  shelf,
  renderItem,
  navigate,
  heading = true,
  local = false,
  onReachEnd,
  loadingMore = false,
  batchAspect,
}: {
  shelf: DiscoveryShelf;
  renderItem: (work: ApiWork, coverAspect: number) => ReactNode;
  navigate: (url: string) => void;
  heading?: boolean;
  local?: boolean;
  onReachEnd?: () => void;
  loadingMore?: boolean;
  batchAspect?: number;
}) {
  const track = useRef<HTMLDivElement>(null);
  const tail = useRef<HTMLDivElement>(null);
  const [showBlocked, setShowBlocked] = useState(false);
  const [scrollable, setScrollable] = useState(false);
  const [edges, setEdges] = useState({ start: true, end: true });
  const items = showBlocked ? shelf.items : shelf.items.filter((work) => !work.blocked);
  const resolvedAspect = batchAspect ?? computeBatchAspect(items, items[0]?.mediaKind, shelf.category ?? items[0]?.category);

  useEffect(() => {
    if (!tail.current || !track.current || !onReachEnd || loadingMore) return;
    const observer = new IntersectionObserver(
      (entries) => {
        if (entries.some((entry) => entry.isIntersecting)) {
          observer.disconnect();
          onReachEnd();
        }
      },
      { root: track.current, rootMargin: '0px 360px 0px 0px' },
    );
    observer.observe(tail.current);
    return () => observer.disconnect();
  }, [onReachEnd, loadingMore, items.length]);

  useEffect(() => {
    const element = track.current;
    if (!element) return;
    const cover = element.querySelector<HTMLElement>('.cover');
    const card = element.querySelector<HTMLElement>('.work-card');
    let rafId: number | undefined;
    const updateEdges = () => {
      rafId = undefined;
      const nextScrollable = element.scrollWidth > element.clientWidth + 2;
      const nextStart = Math.abs(element.scrollLeft) < 2;
      const nextEnd = Math.abs(element.scrollLeft) + element.clientWidth >= element.scrollWidth - 2;
      setScrollable((prev) => (prev === nextScrollable ? prev : nextScrollable));
      setEdges((prev) => (prev.start === nextStart && prev.end === nextEnd ? prev : { start: nextStart, end: nextEnd }));
    };
    const updateLayout = () => {
      updateEdges();
      const target = cover && cover.getBoundingClientRect().height > 0 ? cover : card;
      if (target && element.parentElement) {
        const bounds = target.getBoundingClientRect();
        element.parentElement.style.setProperty(
          '--shelf-control-center',
          `${bounds.top + bounds.height / 2 - element.parentElement.getBoundingClientRect().top}px`,
        );
      }
    };
    const onScroll = () => {
      if (rafId === undefined) rafId = requestAnimationFrame(updateEdges);
    };
    const observer = new ResizeObserver(updateLayout);
    observer.observe(element);
    if (cover) observer.observe(cover);
    if (card) observer.observe(card);
    updateLayout();
    element.addEventListener('scroll', onScroll, { passive: true });
    return () => {
      if (rafId !== undefined) cancelAnimationFrame(rafId);
      observer.disconnect();
      element.removeEventListener('scroll', onScroll);
    };
  }, [items.length, loadingMore]);
  const move = (direction: number) => {
    const element = track.current;
    if (element) {
      element.scrollBy({
        left: direction * (getComputedStyle(element).direction === 'rtl' ? -1 : 1) * element.clientWidth * 0.85,
        behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'instant' : 'smooth',
      });
    }
  };
  const href = shelfHref(shelf);
  return (
    <section
      className="content-shelf"
      tabIndex={-1}
      id={shelf.sectionIndex === undefined ? undefined : 'section-' + shelf.source + '-' + shelf.sectionIndex}
      aria-label={shelf.title}
    >
      <div className="section-header">
        <div>{heading ? <h3>{shelf.title}</h3> : null}</div>
        <div className="shelf-actions">
          {scrollable ? (
            <>
              <button
                className="chip shelf-arrow"
                aria-label={t('向前浏览') + ' · ' + shelf.title}
                disabled={edges.start}
                onClick={() => move(-1)}
              >
                <Arrow previous />
              </button>
              <button
                className="chip shelf-arrow"
                aria-label={t('向后浏览') + ' · ' + shelf.title}
                disabled={edges.end}
                onClick={() => move(1)}
              >
                <Arrow />
              </button>
            </>
          ) : null}
          {!local ? (
            <a
              className="shelf-entry-link"
              href={href}
              onClick={(event) => {
                if (event.button === 0 && !event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey) {
                  event.preventDefault();
                  navigate(href);
                }
              }}
            >
              {shelf.sectionIndex !== undefined || !shelf.feedKey ? t('进入站点') : t('查看完整列表')}
              <span className="desktop-link-arrow" aria-hidden="true">
                <Arrow />
              </span>
            </a>
          ) : null}
        </div>
      </div>
      {shelf.items.some((work) => work.blocked) ? (
        <button className="chip" aria-pressed={showBlocked} onClick={() => setShowBlocked((value) => !value)}>
          {showBlocked ? t('应用屏蔽规则') : t('临时显示原始结果')}
        </button>
      ) : null}
      {items.length ? (
        <div className={'shelf-carousel' + (scrollable ? ' is-scrollable' : '')}>
          <button
            className="shelf-side shelf-side-start"
            aria-label={t('向前浏览') + ' · ' + shelf.title}
            disabled={edges.start}
            onClick={() => move(-1)}
          >
            <Arrow previous full />
          </button>
          <div
            className={'shelf-track ' + shelfAspectClass(resolvedAspect) + ' shelf-' + (items[0]?.mediaKind ?? 'comic')}
            ref={track}
            tabIndex={0}
            role="region"
            aria-label={shelf.title + ' · ' + t('横向浏览')}
            onKeyDown={(event) => {
              if (event.target !== event.currentTarget) return;
              if (event.key === 'ArrowRight' || event.key === 'ArrowLeft') {
                event.preventDefault();
                move((event.key === 'ArrowRight' ? 1 : -1) * (getComputedStyle(event.currentTarget).direction === 'rtl' ? -1 : 1));
              }
            }}
          >
            {items.map((work) => (
              <div className="shelf-item" key={JSON.stringify([work.source, work.workId])}>
                {renderItem(work, resolvedAspect)}
              </div>
            ))}
            {loadingMore ? (
              <div className="shelf-tail-loading" role="status" aria-label={t('正在加载')}>
                <span className="inline-spinner" aria-hidden="true" />
              </div>
            ) : null}
            {onReachEnd ? <div ref={tail} className="shelf-tail" aria-hidden="true" /> : null}
          </div>
          <button
            className="shelf-side shelf-side-end"
            aria-label={t('向后浏览') + ' · ' + shelf.title}
            disabled={edges.end}
            onClick={() => move(1)}
          >
            <Arrow full />
          </button>
        </div>
      ) : (
        <p role="status">{shelf.items.length ? t('结果已被屏蔽规则过滤。') : t('此分区暂无内容')}</p>
      )}
    </section>
  );
}
export function Arrow({ previous = false, full = false }: { previous?: boolean; full?: boolean }) { return <svg className={previous ? 'arrow previous' : 'arrow'} width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" aria-hidden="true"><path d={full ? "M5 12h14m-7-7 7 7-7 7" : "m9 5 7 7-7 7"} /></svg>; }

export function FeatureIcon({ name }: { name: 'rankings' | 'reverse' }) {
  return <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">{name === 'rankings' ? <><path d="M4 21V11h5v10M9 21V5h6v16M15 21v-7h5v7M2 21h20"/><path d="m11 2 1-1 1 1"/></> : <><rect x="3" y="3" width="14" height="14" rx="3"/><circle cx="7.5" cy="7.5" r="1"/><path d="m4 14 4-4 3 3 2-2"/><circle cx="16" cy="16" r="4"/><path d="m19 19 3 3"/></>}</svg>;
}

export function NavigationIcon({ name }: { name: string }) {
  const paths: Record<string, string> = {
    '/discover': 'm3 10 9-7 9 7v10H3Z M9 20v-7h6v7',
    '/search': 'M10 3a7 7 0 1 0 0 14 7 7 0 0 0 0-14 M15 15l6 6',
    '/library': 'M4 3v18 M9 3v18 M14 3v18 M18 3l4 17',
    '/downloads': 'M12 3v12 m-5-5 5 5 5-5 M4 17v4h16v-4',
    '/subscriptions': 'M5 3h14v18l-7-4-7 4Z',
    '/settings': 'M4 6h16 M4 12h16 M4 18h16 M8 3v6 M16 9v6 M10 15v6',
    '/sources': 'M3 4h18v16H3Z M3 9h18 M8 9v11',
    '/sites': 'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18 M3 12h18 M12 3a14 14 0 0 1 0 18 M12 3a14 14 0 0 0 0 18',
    '/history': 'M12 7v5l3 2 M3.5 12a8.5 8.5 0 1 0 2.5-6 M3 4v4h4',
    '/tavern': 'M4 5h16v11H9l-5 4V5Z M8 9h8 M8 13h5',
  };
  return (
    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d={paths[name] ?? paths['/discover']} />
    </svg>
  );
}
