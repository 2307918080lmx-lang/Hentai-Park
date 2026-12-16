import { uuid } from './uuid.js';
import { memo, useEffect, useState } from 'react';
import { api, directImageUrl, mediaUrl, type MediaTokenRequest } from './api.js';
import { useSharedSelector } from './native.js';
import { t } from './i18n.js';

export type CoverScope = 'cards' | 'transient';

let cacheVersion = 0;
const refreshKey = 'hp:cover-refresh';
let coverRevision = '';
try { coverRevision = localStorage.getItem(refreshKey) ?? ''; } catch { /* 无持久存储时仅刷新当前页面。 */ }
const versionListeners = new Set<() => void>();

export function configureCoverCache(_mb: number) {
  /* Server-side partitioned LRU + native HTTP ETag/Cache-Control now manages cover storage without JS Blob duplication. */
}

export function clearCoverImages(_source?: string) {
  cacheVersion++;
  versionListeners.forEach((fn) => fn());
}

export async function clearBrowserCoverCache() {
  if (typeof caches !== 'undefined') {
    await Promise.all([caches.delete('hentai-park-cover-cache-cards-v1'), caches.delete('hentai-park-cover-cache-v2')]);
  }
  coverRevision = uuid();
  try { localStorage.setItem(refreshKey, coverRevision); } catch { /* 当前页面仍可重新请求封面。 */ }
  clearCoverImages();
}

if (typeof window !== 'undefined') {
  window.addEventListener('hp:browse-invalidated', () => clearCoverImages());
  window.addEventListener('storage', event => {
    if (event.key === refreshKey) {
      coverRevision = event.newValue ?? '';
      clearCoverImages();
    }
  });
}

/**
 * 1-RTT Image Component: uses deterministic `/api/v1/media/direct/:authorizationId` directly in `<img>`
 * (zero `POST /api/v1/media/tokens` preflight storm, zero JS ReadableStream/Blob duplication, native HTTP cache).
 * Falls back to `api.mediaToken` only for legacy payloads lacking `directUrl`.
 */
export const CoverImage = memo(function CoverImage({
  authorization,
  alt,
  className = '',
  retryLabel = t('重试图片'),
  scope: _scope = 'transient',
  eager = false,
  allowUnblur = false,
  openOnError = false,
}: {
  authorization: MediaTokenRequest;
  alt: string;
  className?: string;
  retryLabel?: string;
  scope?: CoverScope;
  eager?: boolean;
  allowUnblur?: boolean;
  openOnError?: boolean;
}) {
  const coverBlur = useSharedSelector((s) => s.coverBlur);
  const direct = directImageUrl(authorization);
  const [attempt, setAttempt] = useState(0);
  const [fallbackToken, setFallbackToken] = useState<string>();
  const [error, setError] = useState<string>();
  const [unblurred, setUnblurred] = useState(false);
  const [buster, setBuster] = useState(cacheVersion);

  useEffect(() => {
    const listener = () => setBuster(cacheVersion);
    versionListeners.add(listener);
    return () => {
      versionListeners.delete(listener);
    };
  }, []);

  useEffect(() => {
    setError(undefined);
    setFallbackToken(undefined);
    if (direct) return;
    const abort = new AbortController();
    void api
      .mediaToken(authorization, abort.signal)
      .then((grant) => {
        if (!abort.signal.aborted) setFallbackToken(grant.token);
      })
      .catch((reason) => {
        if (!abort.signal.aborted) {
          setError(reason instanceof Error ? reason.message : t('图片加载失败，请重试。'));
        }
      });
    return () => abort.abort();
  }, [direct, authorization.authorizationId, authorization.resourceKey, attempt]);

  const base = direct ?? (fallbackToken ? mediaUrl(fallbackToken) : undefined);
  let resolvedSrc = base;
  if (base && (coverRevision || attempt || buster)) {
    const url = new URL(base, window.location.href);
    if (coverRevision) url.searchParams.set('coverRefresh', coverRevision);
    if (buster) url.searchParams.set('v', String(buster));
    if (attempt) url.searchParams.set('retry', String(attempt));
    resolvedSrc = url.href;
  }

  return (
    <div
      className={'authorized-image ' + className}
      data-unblurred={unblurred ? 'true' : undefined}
    >
      {error ? (
        <div className="image-error" role="status">
          <span>{error}</span>
          <button
            type="button"
            className="chip"
            onClick={(e) => {
              e.preventDefault();
              e.stopPropagation();
              setError(undefined);
              setAttempt((n) => n + 1);
            }}
          >
            {retryLabel}
          </button>
          {openOnError && resolvedSrc ? <a href={resolvedSrc} target="_blank" rel="noreferrer">{t('查看图片')}</a> : null}
        </div>
      ) : resolvedSrc ? (
        <>
          <img
            src={resolvedSrc}
            alt={alt}
            loading={eager ? 'eager' : 'lazy'}
            decoding="async"
            onError={() => setError(t('图片加载失败，请重试。'))}
          />
          {allowUnblur && coverBlur ? (
            <button
              type="button"
              className="cover-unblur-btn"
              onClick={(e) => {
                e.preventDefault();
                e.stopPropagation();
                setUnblurred((v) => !v);
              }}
            >
              {unblurred ? t('模糊') : t('清晰')}
            </button>
          ) : null}
        </>
      ) : (
        <div className="image-placeholder" aria-hidden="true" />
      )}
    </div>
  );
});
