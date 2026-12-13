// 站点管理与读取失败共用服务端浏览器。读取页只传服务端签发的验证标识，完成后通知原调用方重读。
// 打开、轮询及提交均绑定当前会话，取消、锁定或离页后不再接收旧会话的结果。
import { useEffect, useRef, useState } from 'react';
import { AdaptiveSheet } from '@hentai-park/design-system';
import {
  // 识别过期的验证请求，提供重新读取入口。
  ApiError,
  // 通过实例 API 管理登录与验证浏览器。
  request,
} from './api.js';
// 按当前界面语言呈现验证操作和错误提示。
import { t } from './i18n.js';
// 使用浏览器后退关闭验证弹窗，保留原列表。
import { useBackDismissable } from './native.js';

type Login = { loginId: string; frameUrl: string; expiresAt: number };
type LoginStatus = { url?: string; title?: string; popupCount?: number };

/** 只接受 API 结构化错误中明确返回的凭证，普通访问失败不推断为人机验证。 */
export function verificationIdOf(error: unknown) {
  const id = (error as { details?: { verificationId?: unknown } } | null)?.details?.verificationId;
  return typeof id === 'string' && /^[\w-]{32}$/.test(id) ? id : undefined;
}

/** 原操作的参数和分页由调用方保留，弹窗只负责确认与释放浏览器。 */
export function ReadVerification({ source, error, onRetry, disabled }: {
  source: string; error: unknown; onRetry: () => void; disabled?: boolean;
}) {
  const id = verificationIdOf(error);
  if (!id) return null;
  return <SourceLoginControls key={id} source={source} verification verificationId={id}
    onCompleted={onRetry} disabled={disabled} />;
}

export function SourceLoginControls({
  source,
  onCompleted,
  verification = false,
  verificationId,
  disabled,
}: {
  source: string;
  onCompleted: () => void;
  verification?: boolean;
  verificationId?: string;
  disabled?: boolean;
}) {
  const [open, setOpen] = useState(false);
  const [expired, setExpired] = useState(false);
  const [login, setLogin] = useState<Login>();
  const [status, setStatus] = useState<LoginStatus>();
  const [frame, setFrame] = useState('');
  const [text, setText] = useState('');
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');
  const active = useRef<Login | undefined>(undefined);
  const objectUrl = useRef('');
  const generation = useRef(0);
  const opening = useRef<AbortController | undefined>(undefined);
  const dragStart = useRef<{ pointer: number; x: number; y: number } | null>(null);

  const path = (id: string) => '/api/v1/source-logins/' + encodeURIComponent(id);

  const cancel = async () => {
    opening.current?.abort();
    generation.current++;
    dragStart.current = null;
    const current = active.current;
    active.current = undefined;
    setLogin(undefined);
    setStatus(undefined);
    setText('');
    setFrame('');
    if (objectUrl.current) {
      URL.revokeObjectURL(objectUrl.current);
      objectUrl.current = '';
    }
    if (current) {
      await request(path(current.loginId), { method: 'DELETE', keepalive: true, body: JSON.stringify({ requestKey: crypto.randomUUID() }) });
    }
  };

  const close = () => {
    setOpen(false);
    void cancel().catch((error) => setNotice(String(error)));
  };
  useBackDismissable(open, close);
  useEffect(() => {
    if (!open) return;
    const events = ['hp:app-locked', 'hp:session-rotated', 'hp:unauthorized', 'hp:before-navigate', 'pagehide'];
    for (const event of events) window.addEventListener(event, close);
    return () => { for (const event of events) window.removeEventListener(event, close); };
  }, [open]);

  useEffect(
    () => () => {
      opening.current?.abort();
      const current = active.current;
      active.current = undefined;
      generation.current++;
      if (objectUrl.current) URL.revokeObjectURL(objectUrl.current);
      if (current) {
        void request(path(current.loginId), {
          method: 'DELETE', keepalive: true,
          body: JSON.stringify({ requestKey: crypto.randomUUID() }),
        }).catch(() => {});
      }
    },
    [source],
  );

  useEffect(() => {
    // 完成请求会销毁远端页面，等待结果时暂停读帧，避免把正常关闭误报为验证失败。
    if (!login || busy) return;
    const abort = new AbortController();
    let reading = false;
    const update = async () => {
      if (reading || abort.signal.aborted) return;
      reading = true;
      try {
        const [response, stat] = await Promise.all([
          fetch(login.frameUrl, { credentials: 'include', cache: 'no-store', signal: abort.signal }),
          request<LoginStatus>(path(login.loginId) + '/status', { signal: abort.signal }).catch(() => undefined),
        ]);
        if (stat && !abort.signal.aborted && login === active.current) setStatus(stat);
        if (!response.ok || !response.headers.get('content-type')?.startsWith('image/jpeg')) {
          throw Error(t('登录页面已关闭或不可用，请重新打开。'));
        }
        const blob = await response.blob();
        if (blob.size > 2 * 1024 * 1024) throw Error(t('登录页面图像过大。'));
        if (abort.signal.aborted || login !== active.current) return;
        const next = URL.createObjectURL(blob);
        const previous = objectUrl.current;
        objectUrl.current = next;
        setFrame(next);
        if (previous) URL.revokeObjectURL(previous);
      } catch (error) {
        if (!abort.signal.aborted && login === active.current) {
          setNotice(error instanceof Error ? error.message : t('无法读取登录页面。'));
          void cancel().catch(() => {});
        }
      } finally {
        reading = false;
      }
    };
    void update();
    const timer = setInterval(() => void update(), 400);
    return () => {
      clearInterval(timer);
      abort.abort();
    };
  }, [login, busy]);

  const run = async (action: () => Promise<void>) => {
    if (busy) return;
    setBusy(true);
    setNotice('');
    try {
      await action();
    } catch (error) {
      if (error instanceof ApiError && error.code === 'VERIFICATION_EXPIRED') setExpired(true);
      setNotice(error instanceof Error ? error.message : t('网页登录操作未完成。'));
    } finally {
      setBusy(false);
    }
  };

  const start = () =>
    run(async () => {
      if (verificationId) setOpen(true);
      setExpired(false);
      const current = ++generation.current;
      const controller = new AbortController();
      opening.current = controller;
      const result = await request<Login>(
        '/api/v1/sources/' + encodeURIComponent(source) + (verification ? '/verify-browser' : '/login-browser'),
        { method: 'POST', signal: controller.signal, body: JSON.stringify({ requestKey: crypto.randomUUID(), verificationId }) },
      );
      if (!/^[A-Za-z0-9_-]{32}$/.test(result.loginId) || result.frameUrl !== path(result.loginId) + '/frame') {
        throw Error(t('登录页面地址无效。'));
      }
      if (current !== generation.current) {
        await request(path(result.loginId), { method: 'DELETE' });
        return;
      }
      active.current = result;
      setLogin(result);
    });

  const control = (body: Record<string, unknown>) =>
    run(async () => {
      if (!active.current) return;
      await request(path(active.current.loginId) + '/control', { method: 'POST', body: JSON.stringify(body) });
    });

  const complete = () =>
    run(async () => {
      const current = active.current;
      if (!current) return;
      const result = await request<{ verification?: string; account: { loggedIn: boolean; configured?: boolean; verified?: boolean } }>(
        path(current.loginId) + '/complete',
        { method: 'POST', body: JSON.stringify({ requestKey: crypto.randomUUID() }) },
      );
      if (current !== active.current) return;
      if (verification && result?.verification !== 'completed') throw Error(t('站点验证暂未完成'));
      active.current = undefined;
      setLogin(undefined);
      setStatus(undefined);
      setText('');
      setFrame('');
      if (objectUrl.current) URL.revokeObjectURL(objectUrl.current);
      objectUrl.current = '';
      if (verificationId) {
        setOpen(false);
        onCompleted();
        return;
      }
      setNotice(
        verification
          ? t('站点验证已完成，请重新执行原来的读取操作。')
          : result.account.loggedIn
            ? t('原站账号已验证并登录。')
            : t('原站凭据已保存，站点未提供账号状态验证。'),
      );
      onCompleted();
    });

  const toCoords = (event: React.PointerEvent<HTMLImageElement>) => {
    const bounds = event.currentTarget.getBoundingClientRect();
    return {
      x: Math.max(0, Math.min(960, Math.round(((event.clientX - bounds.left) / bounds.width) * 960))),
      y: Math.max(0, Math.min(540, Math.round(((event.clientY - bounds.top) / bounds.height) * 540))),
    };
  };

  const actions = login && <div className="action-row">
    <button className="primary-link" disabled={busy || !frame} onClick={() => void complete()}>
      {t(verificationId ? '完成并重试' : verification ? '完成验证' : '完成登录并验证账号')}
    </button>
    <button className="chip" onClick={close}>
      {t(verification ? '取消验证' : '取消网页登录')}
    </button>
  </div>;
  const feedback = notice && <p role="status">{notice}</p>;
  const controls = (
    <div className="source-login-controls">
      {busy && !login ? (
        <button className="chip" onClick={close}>
          {t('取消')}
        </button>
      ) : null}
      {!login ? (
        verificationId && expired ? (
          <button className="chip" onClick={() => { close(); onCompleted(); }}>{t('重试加载')}</button>
        ) : verificationId && busy ? <p role="status">{t('正在读取原站页面…')}</p> : (
          <button className="chip" disabled={busy} onClick={() => void start()}>
            {t(verificationId ? '重试' : verification ? '打开站点人工验证' : '打开原站登录页面')}
          </button>
        )
      ) : (
        <div>
          {!verificationId && <h3>{t(verification ? '站点人工验证' : '原站网页登录')}</h3>}
          {!verification && <p>{t('登录信息会经本实例发送给原站，登录会话会保存在本实例。')}</p>}
          {status?.url && !verificationId ? (
            <p className="muted" style={{ fontSize: 12, overflowWrap: 'anywhere' }}>
              {status.title ? `${status.title} · ` : ''}
              {status.url}
              {status.popupCount && status.popupCount > 0 ? ` · OAuth (${status.popupCount})` : ''}
            </p>
          ) : null}
          <p>
            {t(
              verification
                ? '请在下方原站页面点击或拖动完成验证。取消不会保存验证状态。'
                : '在下方原站页面点击或拖拽操作，支持第三方 OAuth 弹窗。完成后点击保存导入声明的 Cookie 与本地存储。',
            )}
          </p>
          {frame ? (
            <div className="source-login-frame" style={{ overflow: 'auto', maxWidth: '100%', maxHeight: '34rem' }}>
              <img
                src={frame}
                draggable={false}
                alt={t(verification ? '原站验证页面' : '原站受控登录页面')}
                style={{ display: 'block', width: '100%', maxWidth: 960, aspectRatio: '16 / 9', touchAction: 'none' }}
                onPointerDown={(e) => {
                  if (busy || !e.isPrimary || e.button !== 0) return;
                  e.currentTarget.setPointerCapture(e.pointerId);
                  dragStart.current = { pointer: e.pointerId, ...toCoords(e) };
                }}
                onLostPointerCapture={(e) => {
                  if (dragStart.current?.pointer === e.pointerId) dragStart.current = null;
                }}
                onPointerUp={(e) => {
                  const startPt = dragStart.current;
                  if (!startPt || startPt.pointer !== e.pointerId) return;
                  dragStart.current = null;
                  const endPt = toCoords(e);
                  if (Math.hypot(endPt.x - startPt.x, endPt.y - startPt.y) > 12) {
                    void control({ action: 'drag', fromX: startPt.x, fromY: startPt.y, toX: endPt.x, toY: endPt.y });
                  } else {
                    void control({ action: 'click', x: endPt.x, y: endPt.y });
                  }
                }}
              />
            </div>
          ) : (
            <p role="status">{t('正在读取原站页面…')}</p>
          )}
          <form
            onSubmit={(event) => {
              event.preventDefault();
              const value = text;
              setText('');
              void control({ action: 'type', text: value });
            }}
          >
            <label>
              {t('输入到原站的文字')}
              <input
                type="password"
                value={text}
                maxLength={4096}
                autoComplete="off"
                disabled={busy}
                onChange={(event) => setText(event.target.value)}
              />
            </label>
            <button className="chip" disabled={busy || !text}>
              {t('发送输入')}
            </button>
          </form>
          <div className="action-row">
            {['Tab', 'Shift+Tab', 'Enter', 'Backspace', 'Escape'].map((key) => (
              <button key={key} className="chip" disabled={busy} onClick={() => void control({ action: 'key', key })}>
                {key}
              </button>
            ))}
            <button className="chip" disabled={busy} onClick={() => void control({ action: 'scroll', deltaY: -400 })}>
              {t('向上滚动')}
            </button>
            <button className="chip" disabled={busy} onClick={() => void control({ action: 'scroll', deltaY: 400 })}>
              {t('向下滚动')}
            </button>
          </div>
          {!verificationId && actions}
        </div>
      )}
      {(!verificationId || !login) && feedback}
    </div>
  );
  if (!verificationId) return controls;
  // 验证地址可能包含查询信息，标题只显示原站主机。
  const host = status?.url && URL.canParse(status.url) ? new URL(status.url).host : source;
  return <>
    <button type="button" className="chip" disabled={disabled || busy} onClick={() => void start()}>{t('去验证')}</button>
    <AdaptiveSheet open={open} title={t('站点人工验证') + ' · ' + host} onClose={close}
      footer={login && <div className="verification-actions">{feedback}{actions}</div>}>
      {controls}
    </AdaptiveSheet>
  </>;
}
