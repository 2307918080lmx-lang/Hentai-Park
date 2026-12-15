import { useContext, useEffect, useRef, useState } from 'react';
import { AdaptiveSheet, showToast } from '@hentai-park/design-system';
import { workIdentityKey } from '@hentai-park/domain-model';
import { api, type ApiWork } from '../api.js';
import { CategoryCatalog, SourceNames, hrefFor, navigateClick } from '../app/app-context.js';
import { CategoryEditor } from '../collection-controls.js';
import { t } from '../i18n.js';
import { useBackDismissable, useSharedState } from '../native.js';
import { errorMessage } from '../page-ui.js';
import { PreferenceSettingsContext } from '../preferences.js';

type SimilarFavorite = NonNullable<Awaited<ReturnType<typeof api.similarFavorite>>['match']>;

export function FavoriteButton({ work, navigate, className, disabled }: {
  work: ApiWork; navigate: (to: string) => void; className: string; disabled?: boolean;
}) {
  const { source, workId, title } = work;
  const shared = useSharedState();
  const favorite = shared.collections[workIdentityKey({ source, id: workId })]?.favorite === true;
  const prefs = useContext(PreferenceSettingsContext);
  const categories = useContext(CategoryCatalog);
  const sourceNames = useContext(SourceNames);
  const [match, setMatch] = useState<SimilarFavorite>();
  const [choosing, setChoosing] = useState(false);
  const [busy, setBusy] = useState(false);
  const pending = useRef<AbortController | null>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  useEffect(() => () => pending.current?.abort(), []);
  useBackDismissable(Boolean(match) || choosing, () => {
    setMatch(undefined);
    setChoosing(false);
  });

  async function change(confirmed = false) {
    if (pending.current) return;
    const controller = new AbortController();
    pending.current = controller;
    setBusy(true);
    try {
      if (!favorite && !confirmed) {
        const result = await api.similarFavorite(source, workId, controller.signal);
        if (controller.signal.aborted) return;
        if (result.match) { setMatch(result.match); return; }
      }
      setMatch(undefined);
      if (!favorite && prefs.askCategoryOnFavorite && (categories.loading || categories.error || categories.items.length)) {
        setChoosing(true);
        return;
      }
      const previousFavorite = favorite;
      await api.setLibrary({ source, workId, favorite: !previousFavorite });
      showToast(t(previousFavorite ? '已取消收藏' : '已加入收藏'), 'success', {
        actionLabel: t('撤销'),
        onAction: async () => {
          try {
            await api.setLibrary({ source, workId, favorite: previousFavorite });
            window.dispatchEvent(new Event('hp:invalidate'));
          } catch (reason) {
            showToast(errorMessage(reason), 'danger');
          }
        },
      });
    } catch (reason) {
      if (!controller.signal.aborted) showToast(errorMessage(reason), 'danger');
    } finally {
      pending.current = null;
      setBusy(false);
    }
  }

  return <>
    <button ref={trigger} type="button" className={className} aria-pressed={favorite}
      disabled={disabled || busy || !shared.collectionsReady} onClick={() => void change()}>
      {t(favorite ? '已收藏' : '收藏作品')}
    </button>
    {match && <AdaptiveSheet open title={t('书库中已有相似作品')} onClose={() => setMatch(undefined)}>
      <p>{match.title}（{sourceNames[match.source] ?? match.source}）</p>
      <div className="action-row">
        <button className="chip" onClick={() => setMatch(undefined)}>{t('取消')}</button>
        <a className="secondary-link" href={hrefFor(match)} onClick={event => {
          navigateClick(event, navigate, hrefFor(match));
          if (event.defaultPrevented) setMatch(undefined);
        }}>{t('打开已有')}</a>
        <button className="primary-link" disabled={busy} onClick={() => void change(true)}>{t('仍然收藏')}</button>
      </div>
    </AdaptiveSheet>}
    {choosing && <CategoryEditor source={source} workId={workId} title={title} openRequest={1} favoriteOnSave
      onFinish={() => { setChoosing(false); trigger.current?.focus(); }} />}
  </>;
}
