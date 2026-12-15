// One owner per document. Never put work names or authenticated artwork on the lock screen.
let releaseCurrent: (() => void) | undefined;

export function ownMediaControls(actions: Partial<Record<MediaSessionAction, () => void>>) {
  if (!('mediaSession' in navigator)) return;
  releaseCurrent?.();
  const session = navigator.mediaSession;
  const installed: MediaSessionAction[] = [];
  const release = () => {
    if (releaseCurrent !== release) return;
    releaseCurrent = undefined;
    for (const key of installed) {
      try { session.setActionHandler(key, null); } catch { /* Unsupported OS action. */ }
    }
    try { session.metadata = null; } catch { /* Optional metadata API. */ }
  };
  releaseCurrent = release;
  try { session.metadata = new MediaMetadata({title:'HentaiPark'}); } catch { /* Optional metadata API. */ }
  for (const key of Object.keys(actions) as MediaSessionAction[]) {
    try {
      session.setActionHandler(key, actions[key]!);
      installed.push(key);
    } catch { /* Some browsers support play and pause only. */ }
  }
  return release;
}

export function suspendMedia() {
  releaseCurrent?.();
  document.querySelectorAll<HTMLMediaElement>('video,audio').forEach(media => media.pause());
  window.dispatchEvent(new Event('hp:stop-narration'));
}

if (typeof window !== 'undefined') {
  for (const event of ['hp:app-locked','hp:session-rotated','hp:unauthorized','pagehide']) {
    window.addEventListener(event,suspendMedia);
  }
}
