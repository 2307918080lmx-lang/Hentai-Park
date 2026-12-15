import { api, ApiError, type DomainEvent, type Source } from './api.js';
import { t } from './i18n.js';

type FeedPage = Awaited<ReturnType<typeof api.works>>;
type Snapshot = { pages: FeedPage[]; loading: boolean; loadingMore: boolean; error?: unknown; paused?: boolean; preview?: boolean };
const lifetime = 15 * 60 * 1000;
const databaseName = 'hentai-park-home-cache';
const databaseVersion = 2;
const storeName = 'feeds';
const maxPersistedFeeds = 128;
const sessions = new Map<string, BrowseSession>();
const canonical = (value: unknown): unknown => Array.isArray(value) ? value.map(canonical) : value && typeof value === 'object' ? Object.fromEntries(Object.entries(value).sort(([a],[b]) => a.localeCompare(b)).map(([key,item]) => [key,canonical(item)])) : value;

type PersistedFeed = { key: string; source: string; identity: string; written: number; pages: FeedPage[] };
let database: Promise<IDBDatabase | undefined> | undefined;
function openDatabase() {
  if (typeof indexedDB === 'undefined') return Promise.resolve(undefined);
  return database ??= new Promise(resolve => {
    try {
      const request = indexedDB.open(databaseName, databaseVersion);
      request.onupgradeneeded = () => {
        if (request.result.objectStoreNames.contains(storeName)) request.result.deleteObjectStore(storeName);
        request.result.createObjectStore(storeName, { keyPath: 'key' });
      };
      request.onblocked = () => resolve(undefined);
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => { database = undefined; resolve(undefined); };
    } catch { database = undefined; resolve(undefined); }
  });
}
function readPersisted(key: string) {
  return openDatabase().then(db => new Promise<PersistedFeed | undefined>(resolve => {
    if (!db) return resolve(undefined);
    try {
      const request = db.transaction(storeName, 'readonly').objectStore(storeName).get(key);
      request.onsuccess = () => resolve(request.result as PersistedFeed | undefined);
      request.onerror = () => resolve(undefined);
    } catch { resolve(undefined); }
  }));
}
function writePersisted(value: PersistedFeed, current: () => boolean) {
  void openDatabase().then(db => {
    if (!db || !current()) return;
    try {
      const store = db.transaction(storeName, 'readwrite').objectStore(storeName);
      store.put(value);
      const countReq = store.count();
      countReq.onsuccess = () => {
        if (countReq.result <= maxPersistedFeeds) return;
        const entries: Array<{ key: string; written: number }> = [];
        const request = store.openCursor();
        request.onsuccess = () => {
          const cursor = request.result as IDBCursorWithValue | null;
          if (cursor) {
            const item = cursor.value as PersistedFeed;
            entries.push({ key: item.key, written: Number(item.written) || 0 });
            cursor.continue();
            return;
          }
          entries.sort((a, b) => a.written - b.written);
          for (const item of entries.slice(0, Math.max(0, entries.length - maxPersistedFeeds))) store.delete(item.key);
        };
      };
    } catch { /* Optional browser cache. */ }
  });
}
function removePersisted(source?: string) {
  void openDatabase().then(db => {
    if (!db) return;
    try {
      const transaction = db.transaction(storeName, 'readwrite'), store = transaction.objectStore(storeName);
      if (!source) { store.clear(); return; }
      const request = store.openCursor();
      request.onsuccess = () => { const cursor = request.result as IDBCursorWithValue | null; if (!cursor) return; if ((cursor.value as PersistedFeed).source === source) cursor.delete(); cursor.continue(); };
    } catch { /* Optional browser cache. */ }
  });
}
const waiting = new Set<() => void>();
let running = 0;
async function scheduled<T>(signal: AbortSignal, run: () => Promise<T>): Promise<T> {
  while (running >= 3) {
    signal.throwIfAborted();
    await new Promise<void>(resolve => {
      const wake = () => {
        waiting.delete(wake);
        signal.removeEventListener('abort', wake);
        resolve();
      };
      waiting.add(wake);
      signal.addEventListener('abort', wake, {once:true});
    });
  }
  running++;
  try {
    signal.throwIfAborted();
    return await run();
  } finally {
    running--;
    waiting.values().next().value?.();
  }
}

function ordered(page: FeedPage) {
  return [...(page.sections?.flatMap(section => section.items) ?? []), ...page.items];
}

// Only display metadata is reusable. Access grants, URLs, links, and cursors expire independently.
function previewPage(page: FeedPage): FeedPage {
  const seen = new Set<string>();
  const items = ordered(page).filter(w => !w.blocked && !seen.has(w.workId) && seen.add(w.workId)).slice(0,40)
    .map(({source,workId,title,category,mediaKind,coverAspect,duration,version,updatedAt,capabilities}) => ({
      source,workId,title,category,mediaKind,coverAspect,duration,version,updatedAt,sourceUrl:'',
      capabilities:{metadataOnly:capabilities?.metadataOnly} as typeof capabilities,
    }));
  return {items,page:{limit:40,nextCursor:null},requestId:''};
}

export class BrowseSession {
  snapshot: Snapshot = { pages: [], loading: false, loadingMore: false };
  touched = Date.now();
  written = 0;
  scrollLeft = 0;
  private listeners = new Set<() => void>();
  private visibleShelves = 0;
  private request?: AbortController;
  private generation = 0;
  private failedMore = false;
  private cursors = new Set<string>();
  private seen = new Set<string>();
  private empty = 0;
  private hydrated = false;
  constructor(readonly source: string, readonly identity: string, readonly feed: string, readonly filters: string, private readonly key?: string) {}
  subscribe = (listener: () => void) => { this.listeners.add(listener); return () => { this.listeners.delete(listener); } };
  getSnapshot = () => this.snapshot;
  private update(next: Snapshot) { this.snapshot = next; for (const listener of this.listeners) listener(); }
  retainVisibleShelf() {
    this.visibleShelves++;
    return () => { this.visibleShelves--; this.pauseIfHidden(); };
  }
  pauseIfHidden() {
    if (this.visibleShelves || !this.request) return;
    this.generation++;
    this.request.abort();
    this.request = undefined;
    this.update({...this.snapshot,loading:false,loadingMore:false});
  }
  reset(notify = true) {
    this.generation++;
    this.request?.abort();
    this.request = undefined;
    this.cursors.clear();
    this.seen.clear();
    this.hydrated = true;
    this.written = this.scrollLeft = this.empty = 0;
    const blank = {pages:[],loading:false,loadingMore:false};
    if (notify) this.update(blank);
    else this.snapshot = blank;
  }
  refresh() {
    this.written = 0;
    if (this.visibleShelves) return this.load(false,true);
  }
  async load(more = false, manual = false) {
    this.touched = Date.now();
    if (this.request || !this.visibleShelves || (!manual && (this.snapshot.error || this.snapshot.paused))) return;
    if (!more && !manual && this.snapshot.pages.length && Date.now() - this.written < lifetime) return;
    const cursor = more ? this.snapshot.pages.at(-1)?.page.nextCursor : undefined;
    if (more && (!cursor || this.snapshot.preview)) return;
    if (manual) this.empty = 0;
    const generation = ++this.generation, request = this.request = new AbortController();
    const current = () => generation === this.generation && !request.signal.aborted;
    this.failedMore = more;
    try {
      if (!this.hydrated && this.key && !more) {
        const cached = await readPersisted(this.key);
        if (!current()) return;
        if (cached && cached.identity === this.key && Date.now() - cached.written < lifetime && cached.pages?.[0]?.items?.length) {
          this.update({pages:[previewPage(cached.pages[0])],preview:true,loading:true,loadingMore:false});
        }
      }
      this.hydrated = true;
      this.update({...this.snapshot,loading:!more,loadingMore:more,error:undefined,paused:false});
      const page = await scheduled(request.signal, () => api.works(
        {source:this.source,feed:this.feed,filters:this.filters,limit:20,cursor:cursor ?? undefined},
        AbortSignal.any([request.signal,AbortSignal.timeout(50000)])));
      if (!current()) return;
      if (!more) {
        this.cursors.clear();
        this.seen.clear();
        this.empty = 0;
      }
      if (cursor) this.cursors.add(cursor);
      const repeated = page.page.nextCursor && this.cursors.has(page.page.nextCursor);
      if (repeated) {
        this.failedMore = false;
        this.update({...this.snapshot,loading:false,loadingMore:false,error:new Error(t('分页链接重复，请重试重新加载。'))});
        return;
      }
      const count = this.seen.size;
      for (const work of ordered(page)) if (!work.blocked) this.seen.add(work.workId);
      this.empty = count === this.seen.size ? this.empty+1 : 0;
      const pages = more ? [...this.snapshot.pages,page] : [page];
      this.written = Date.now();
      if (this.key && !more) {
        const preview = previewPage(page);
        if (preview.items.length) writePersisted({key:this.key,source:this.source,identity:this.key,written:this.written,pages:[preview]},current);
        else removePersisted(this.source);
      }
      this.update({pages,loading:false,loadingMore:false,paused:!!page.page.nextCursor && this.empty >= 3});
    } catch (error) {
      if (!current()) return;
      const denied = error instanceof ApiError && ([401,403,404,423].includes(error.status) || ['AUTH','LOGIN_REQUIRED','NOT_FOUND'].includes(error.code ?? ''));
      if (denied) {
        if (this.key) removePersisted(this.source);
        this.reset(false);
      }
      this.update({...this.snapshot,loading:false,loadingMore:false,error});
    } finally { if (current()) this.request = undefined; }
  }
  get active() { return this.listeners.size > 0; }
  retry() { return this.load(this.failedMore && this.snapshot.pages.length > 0,true); }
}

export function browseSession(source: Source, feed: string, filters: string, privateMode: boolean) {
  const scope = privateMode ? undefined : source.homeScope;
  const identity = JSON.stringify(canonical([privateMode,scope,source.source,source.updatedAt,source.enabled,source.installed,source.manifest,feed,JSON.parse(filters)]));
  let session = sessions.get(source.source);
  if (session?.identity !== identity) { session?.reset(false); session = new BrowseSession(source.source,identity,feed,filters,scope ? JSON.stringify([source.source,scope,feed,filters]) : undefined); sessions.set(source.source,session); }
  session.touched = Date.now();
  for (const [key,entry] of sessions) if (!entry.active && entry !== session && (Date.now() - entry.touched > lifetime || sessions.size > 64)) { entry.reset(); sessions.delete(key); }
  return session;
}

export async function refreshBrowseSessions() {
  const targets = [...sessions.values()];
  await Promise.all(targets.map(s => s.refresh()));
  return targets.some(s => s.active && s.snapshot.error);
}

export function clearBrowseSessions(source?: string) {
  for (const entry of sessions.values()) if (!source || source === entry.source) entry.reset();
  removePersisted(source);
  window.dispatchEvent(new CustomEvent('hp:browse-invalidated',{detail:{source}}));
}

export async function clearBrowserBrowseCache() {
  for (const entry of sessions.values()) entry.reset(false);
  const db = await openDatabase();
  if (db) await new Promise<void>((resolve,reject)=>{
    const transaction=db.transaction(storeName,'readwrite');
    transaction.objectStore(storeName).clear();
    transaction.oncomplete=()=>resolve();
    transaction.onerror=()=>reject(transaction.error);
    transaction.onabort=()=>reject(transaction.error);
  });
  window.dispatchEvent(new CustomEvent('hp:browse-invalidated',{detail:{}}));
}

// These are the application settings used by the API's isWorkBlocked projection.
// Source network/plugin settings emit account.updated with payload.source instead.
const contentSettings = new Set(['incognito','blockedWords','blockedWorks','blockedAuthors','hidePreviews','blockedTagAliases','blockPresets','blockedAuthorWorks']);
export function handleBrowseSessionEvent(event: DomainEvent) {
  if (event.eventType === 'sync.required') { clearBrowseSessions(); return; }
  if (event.eventType !== 'plugin.installed' && event.eventType !== 'account.updated') return;
  const payload = event.payload as Record<string,unknown> | undefined;
  if (typeof payload?.source === 'string') { clearBrowseSessions(payload.source); return; }
  if (event.eventType === 'account.updated' && Array.isArray(payload?.keys) && !payload.keys.some(key=>typeof key === 'string' && contentSettings.has(key))) return;
  clearBrowseSessions();
}
