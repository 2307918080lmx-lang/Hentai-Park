import { useContext, useEffect, useRef, useState } from 'react';
import { showToast } from '@hentai-park/design-system';
import { api, type ApiWork } from '../api.js';
import { SourceCatalog } from '../app/app-context.js';
import { InteractionPanel } from '../content-controls.js';
import { t } from '../i18n.js';
import { errorMessage } from '../page-ui.js';

export function HistoryCardActions({ work }: { work: ApiWork }) {
  const source = useContext(SourceCatalog).data?.find(item => item.source === work.source);
  const capabilities = source?.manifest?.capabilities as Record<string, unknown> | undefined;
  const [interaction, setInteraction] = useState(false);
  const [authors, setAuthors] = useState<string[]>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const lookup = useRef<AbortController | null>(null);
  const authorButton = useRef<HTMLButtonElement>(null);
  useEffect(() => () => lookup.current?.abort(), []);

  async function chooseAuthor() {
    setBusy(true);
    setError('');
    const controller = new AbortController();
    lookup.current = controller;
    try {
      const detail = await api.work(work.source, work.workId, controller.signal);
      if (controller.signal.aborted) return;
      const names = [
        ...(detail.authors ?? []).map(author => typeof author === 'string' ? author : author.name ?? author.label),
        ...(detail.tags ?? []).filter(tag => ['artist', 'author', 'group'].includes(tag.namespace ?? '')).map(tag => tag.label),
      ];
      const choices = [...new Set(names.map(name => name?.trim()).filter((name): name is string => Boolean(name)))];
      if (choices.length) setAuthors(choices);
      else setError(t('本站未提供作者信息'));
    } catch (reason) {
      if (!controller.signal.aborted) setError(errorMessage(reason));
    } finally {
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  async function block(author?: string) {
    setBusy(true);
    setError('');
    try {
      const { settings, version } = await api.settings();
      const key = author ? 'blockedAuthors' : 'blockedWorks';
      const value = work.source + ':' + (author ?? work.workId);
      const current = settings[key];
      const values = Array.isArray(current) ? current : [];
      if (!values.includes(value)) await api.updateSettings({ [key]: [...values, value] }, version);
      window.dispatchEvent(new Event('hp:invalidate'));
      showToast(t(author ? '已屏蔽作者' : '已屏蔽作品'), 'success', {
        actionLabel: t('撤销'),
        onAction: async () => {
          try {
            const latest = await api.settings();
            const list = Array.isArray(latest.settings[key]) ? (latest.settings[key] as unknown[]) : [];
            await api.updateSettings({ [key]: list.filter((item) => item !== value) }, latest.version);
            window.dispatchEvent(new Event('hp:invalidate'));
          } catch (reason) {
            showToast(errorMessage(reason), 'danger');
          }
        },
      });
    } catch (reason) {
      setError(errorMessage(reason));
    } finally {
      setBusy(false);
    }
  }

  return <>
    <div className="action-row">
      <button className="chip" disabled={busy} onClick={() => void block()}>{t('屏蔽作品')}</button>
      <button ref={authorButton} className="chip" disabled={busy} aria-expanded={Boolean(authors)} onClick={() => void chooseAuthor()}>{t('屏蔽作者')}</button>
    </div>
    {authors && <fieldset><legend>{t('屏蔽作者')}</legend>
      <div className="action-row">
        {authors.map(author => <button key={author} className="chip" disabled={busy} onClick={() => void block(author)}>{author}</button>)}
        <button className="chip" disabled={busy} onClick={() => { setAuthors(undefined); authorButton.current?.focus(); }}>{t('取消')}</button>
      </div>
    </fieldset>}
    {source?.enabled && capabilities?.interaction === true && <details onToggle={event => setInteraction(event.currentTarget.open)}>
      <summary>{t('原站互动')}</summary>
      {interaction && <InteractionPanel source={work.source} workId={work.workId} />}
    </details>}
    {error && <p role="alert">{error}</p>}
  </>;
}
