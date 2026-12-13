// Runs in the host's isolated script world on its own empty document.
const p = JSON.parse(payload);
const controller = new AbortController();
const timeout = setTimeout(() => controller.abort(), p.timeoutMs || 30000);
try {
  const headers = new Headers(p.headers || {});
  const referrer = headers.get('referer');
  headers.delete('referer');
  headers.delete('origin');
  const response = await fetch(p.url, {
    method: p.method,
    headers,
    referrer: referrer || undefined,
    body: p.body ?? undefined,
    credentials: p.credentials || 'same-origin',
    redirect: 'manual',
    signal: controller.signal
  });
  if (response.type === 'opaqueredirect') return JSON.stringify({error: 'BLOCKED'});
  const chunks = [];
  const reader = response.body?.getReader();
  let size = 0;
  while (reader) {
    const {done, value} = await reader.read();
    if (done) break;
    size += value.length;
    if (size > (p.maxBytes || 16777216)) {
      await reader.cancel();
      return JSON.stringify({error: 'LIMIT'});
    }
    chunks.push(value);
  }
  const bytes = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.length;
  }
  let confirmationRequired = false;
  const type = response.headers.get('content-type') || '';
  if (p.confirmation?.selector && /^text\/html\b/i.test(type) && size <= 2097152) {
    const charset = /charset\s*=\s*["']?([^;"'\s]+)/i.exec(type)?.[1];
    let decoder;
    try { decoder = new TextDecoder(charset); } catch { decoder = new TextDecoder(); }
    const doc = new DOMParser().parseFromString(decoder.decode(bytes), 'text/html');
    const gates = Array.from(doc.querySelectorAll(p.confirmation.selector));
    confirmationRequired = gates.length > 0 && !(p.confirmation.readySelector &&
      doc.querySelector(p.confirmation.readySelector) &&
      gates.every(el => el.closest('[hidden]') || el.style.display === 'none'));
  }
  const binary = [];
  for (let i = 0; i < size; i += 32768) {
    binary.push(String.fromCharCode(...bytes.subarray(i, i + 32768)));
  }
  return JSON.stringify({status: response.status, url: response.url, headers: Object.fromEntries(response.headers),
    bodyBase64: btoa(binary.join('')), confirmationRequired, userAgent: navigator.userAgent});
} catch (error) {
  return JSON.stringify({error: error.name === 'AbortError' ? 'RECEIVE_TIMEOUT' : 'NETWORK'});
} finally {
  clearTimeout(timeout);
}
