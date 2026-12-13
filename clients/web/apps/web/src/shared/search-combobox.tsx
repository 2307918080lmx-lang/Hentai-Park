import { useEffect, useMemo, useRef, useState } from 'react';
import { domainOrder, keywordHistoryBuckets } from '@hentai-park/domain-model';
import { api, request } from '../api.js';
import { navigateClick, searchSelectionQuery } from '../app/app-context.js';
import { NavigationIcon } from '../browse-ui.js';
import { t } from '../i18n.js';
import { usePreferences } from '../preferences.js';
import {
  // 提供手动识别和翻译，联想由本组合框处理。
  SearchTools,
  // 仅在当前输入允许联网时请求联想。
  useSearchInputPrivacy,
} from '../search-tools.js';

function looksResolvable(input: string): boolean {
  const trimmed = input.trim();
  if (!trimmed) return false;
  return (
    /^https?:\/\//i.test(trimmed) ||
    /^(?:RJ|BJ|VJ)\d{5,10}$/i.test(trimmed) ||
    /^[A-Z]{2,6}-\d{2,6}$/i.test(trimmed) ||
    /^d_\d{5,10}$/i.test(trimmed) ||
    /^\d{5,9}$/.test(trimmed)
  );
}

export function SearchBox({
  navigate,
  initial = '',
  scope = 'all',
  source = '',
  view = 'grouped',
  filters = '',
  historyCategory,
  onSearch,
}: {
  navigate: (to: string) => void;
  initial?: string;
  scope?: string;
  source?: string;
  view?: string;
  filters?: string;
  historyCategory?: string;
  onSearch?: (query: string) => void;
}) {
  const { incognito, allowSuggestions, recordInput } = useSearchInputPrivacy();
  const prefs = usePreferences();
  const [value, setValue] = useState(initial);
  const [composing, setComposing] = useState(false);
  const [focused, setFocused] = useState(false);
  const [suggestions, setSuggestions] = useState<Array<{ keyword: string; label: string; subtitle?: string }>>([]);
  const [resolved, setResolved] = useState<Array<{ source: string; type: string; workId?: string; href?: string; url?: string }>>([]);
  const wrapRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    setValue(initial);
  }, [initial, scope, source, view]);

  const [historyError, setHistoryError] = useState(false);
  const inSearch = location.pathname === '/search';
  const category = historyCategory ?? (inSearch ? new URLSearchParams(location.search).get('category') ?? '' : '');
  const bucket = source ? ['source',source] : domainOrder.includes(category) ? ['domain',category] : ['all'];
  const buckets = useMemo(() => {
    try { return keywordHistoryBuckets(prefs.settings.searchHistories, prefs.settings.searchHistory); }
    catch { return undefined; } // Leave malformed legacy data alone; searching itself still works.
  }, [prefs.settings.searchHistories,prefs.settings.searchHistory]);
  const canRemember = incognito === false && prefs.ready && Boolean(buckets);
  const historyItems = canRemember ? buckets?.[JSON.stringify(bucket)] ?? [] : [];
  const privateMode = useRef(incognito);
  privateMode.current = incognito;
  const editHistory = async (operation: 'remember'|'remove'|'clear', word?: string) => {
    if (incognito === true || (operation !== 'remember' && !canRemember)) return false;
    setHistoryError(false);
    try {
      const {saved} = await request<{saved:boolean}>('/api/v1/search/history/edit', {method:'POST',body:JSON.stringify({operation,word,bucket})});
      if (saved) window.dispatchEvent(new Event('hp:invalidate'));
      return saved;
    } catch { setHistoryError(true); return false; }
  };

  const recordHistory = (term: string) => {
    const clean = term.trim();
    if (!clean || privateMode.current === true) return;
    // A fast first submit may precede preference hydration. Only the server knows
    // whether it is an ordinary search; never put an unconfirmed term on disk.
    void editHistory('remember', clean).then(saved => {
      if (!saved || privateMode.current !== false) return;
      try { sessionStorage.setItem('hp-last-search', JSON.stringify({ q: clean, scope, source, view, filters })); }
      catch { /* Optional sessionStorage */ }
    });
  };

  const commitSearch = (queryValue: string) => {
    const clean = queryValue.trim();
    recordHistory(clean);
    setFocused(false);
    if (onSearch) onSearch(clean);
    else {
      navigate(
        '/search?q=' +
          encodeURIComponent(clean) +
          '&scope=' +
          encodeURIComponent(scope) +
          '&source=' +
          encodeURIComponent(source) +
          '&view=' +
          encodeURIComponent(view) + (inSearch ? searchSelectionQuery() : ''),
      );
    }
  };

  const effectiveSource =
    source ||
    (new URLSearchParams(window.location.search).getAll('sources').length === 1
      ? new URLSearchParams(window.location.search).get('sources') ?? ''
      : '');

  useEffect(() => {
    const trimmed = value.trim();
    // 自动识别可能调用站点插件，和联想共用授权与取消逻辑。
    if (!allowSuggestions || !trimmed || composing || !focused) {
      setSuggestions([]);
      setResolved([]);
      return;
    }
    const abort = new AbortController();
    const timer = setTimeout(() => {
      void api
        .suggestions(trimmed, effectiveSource || undefined, abort.signal)
        .then((res) => {
          if (!abort.signal.aborted) setSuggestions(res.items.slice(0, 12));
        })
        .catch(() => {});
      if (looksResolvable(trimmed)) {
        void api
          .resolveSearch(trimmed, effectiveSource || undefined, abort.signal)
          .then((res) => {
            if (!abort.signal.aborted) setResolved(res.items.slice(0, 4));
          })
          .catch(() => {});
      } else {
        setResolved([]);
      }
    }, 200);
    return () => {
      clearTimeout(timer);
      abort.abort();
    };
  }, [value, composing, focused, effectiveSource, allowSuggestions]);

  useEffect(() => {
    const onPointerDown = (event: PointerEvent) => {
      if (wrapRef.current && event.target instanceof Node && !wrapRef.current.contains(event.target)) {
        setFocused(false);
      }
    };
    document.addEventListener('pointerdown', onPointerDown);
    return () => document.removeEventListener('pointerdown', onPointerDown);
  }, []);

  const showDropdown =
    focused && !composing && (resolved.length > 0 || suggestions.length > 0 || (!value.trim() && historyItems.length > 0));

  return (
    <div ref={wrapRef} className="search-combobox-wrap">
      <form
        className="search-box"
        role="search"
        onSubmit={(event) => {
          event.preventDefault();
          if (composing) return;
          commitSearch(value);
        }}
      >
        <NavigationIcon name="/search" />
        <input
          value={value}
          onFocus={() => setFocused(true)}
          onCompositionStart={() => setComposing(true)}
          onCompositionEnd={() => setComposing(false)}
          onChange={(event) => { recordInput(); setValue(event.target.value); }}
          placeholder={t('搜索作品、标签或番号')}
          aria-label={t('搜索关键词')}
          autoComplete="off"
        />
        {value ? (
          <button
            type="button"
            className="chip ghost-button"
            aria-label={t('清除输入')}
            onClick={() => {
              setValue('');
              setSuggestions([]);
              setResolved([]);
            }}
          >
            ×
          </button>
        ) : null}
        <button className="primary-link" type="submit">
          {t('搜索')}
        </button>
        <SearchTools
          requestSuggestions={false}
          keyword={composing ? '' : value}
          source={effectiveSource}
          navigate={navigate}
          search={(keyword, keywords) => {
            recordHistory(keyword);
            setFocused(false);
            navigate(
              '/search?q=' +
                encodeURIComponent(keyword) +
                '&scope=' +
                encodeURIComponent(scope) +
                '&source=' +
                encodeURIComponent(source) +
                '&filters=' +
                encodeURIComponent(filters) +
                (keywords ? '&keywords=' + encodeURIComponent(JSON.stringify(keywords)) : '') +
                searchSelectionQuery(),
            );
          }}
        />
      </form>
      {historyError ? <p role="alert">{t('请求失败，请稍后重试。')}</p> : null}

      {showDropdown ? (
        <div className="search-combobox-dropdown" role="listbox" aria-label={t('搜索建议')}>
          {resolved.map((item, idx) =>
            item.href ? (
              <a
                key={idx}
                href={item.href}
                className="search-resolve-banner"
                onClick={(e) => {
                  setFocused(false);
                  navigateClick(e, navigate, item.href!);
                }}
              >
                <span>
                  {t('直达内容')} · {item.source} · {item.workId ?? item.type}
                </span>
                <span>→</span>
              </a>
            ) : null,
          )}

          {!value.trim() && historyItems.length > 0 ? (
            <section>
              <div className="section-header" style={{ marginBottom: 8 }}>
                <small className="muted">{t('最近搜索')}</small>
                <button
                  type="button"
                  className="chip ghost-button"
                  onClick={() => void editHistory('clear')}
                >
                  {t('清空')}
                </button>
              </div>
              <div className="tag-row" style={{ margin: 0 }}>
                {historyItems.map((term) => (
                  <span key={term}>
                    <button type="button" className="chip" onClick={() => commitSearch(term)}>{term}</button>
                    <button type="button" className="chip" aria-label={t('删除')+' '+term} onClick={() => void editHistory('remove', term)}>×</button>
                  </span>
                ))}
              </div>
            </section>
          ) : null}

          {suggestions.length > 0 ? (
            <section>
              {suggestions.map((item) => (
                <button
                  key={item.keyword + ':' + item.label}
                  type="button"
                  className="search-suggestion-item"
                  onClick={() => commitSearch(item.keyword)}
                >
                  <strong>{item.label}</strong>
                  {item.subtitle && item.subtitle !== item.label ? (
                    <small className="muted">{item.subtitle}</small>
                  ) : null}
                </button>
              ))}
            </section>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
