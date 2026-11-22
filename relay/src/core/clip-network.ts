import { CLIP_MAX, CLIP_MAX_BYTES, compareClip, type Clip, type ClipBox } from './clip.ts';

/** Um vínculo é bidirecional. Cada relay continua servindo seus próprios clientes durante uma queda. */
export function linkClipServer(box: ClipBox, address: string, token: string, warn: (message: string) => void): () => void {
  const base = new URL(address);
  if (base.protocol !== 'https:' || base.username || base.password || base.search || base.hash || !token)
    throw new Error('O vínculo de área de transferência exige HTTPS e uma chave própria.');
  const url = base.href.replace(/\/$/, '') + '/v1/clip';
  const headers = { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' };
  const cancel = new AbortController();
  let retry = 1_000;
  let remoteCursor = 0;
  let localCursor = 0;
  let remoteHead: Pick<Clip, 'id' | 'createdAt'> | undefined;
  let timer: ReturnType<typeof setTimeout>;
  let failed = false;
  async function request(path: string, clip?: Clip) {
    const response = await fetch(url + path, {
      method: clip ? 'POST' : 'GET', headers, redirect: 'error',
      body: clip ? JSON.stringify(clip) : undefined,
      signal: AbortSignal.any([cancel.signal, AbortSignal.timeout(7_000)]),
    });
    if (!response.ok) {
      await response.body?.cancel();
      throw new Error('HTTP ' + response.status);
    }
    return response;
  }
  async function sync() {
    try {
      const local = box.list(localCursor);
      const reply = await request('?since=' + remoteCursor);
      if (reply.headers.get('Dita-Clip-Protocol') !== '2'
          || Number(reply.headers.get('Content-Length') ?? Infinity) > CLIP_MAX * CLIP_MAX_BYTES + 1024) {
        await reply.body?.cancel();
        throw new Error('Servidor incompatível');
      }
      const { clips } = await reply.json() as { clips: Clip[] };
      if (!Array.isArray(clips) || clips.length > CLIP_MAX) throw new Error('Histórico inválido');
      for (const c of [...clips].reverse()) {
        if (!Number.isSafeInteger(c.at) || c.at <= 0) throw new Error('Cursor inválido');
        box.importPeer(c);
        remoteCursor = Math.max(remoteCursor, c.at);
        if (!remoteHead || compareClip(c, remoteHead) > 0) remoteHead = { id: c.id, createdAt: c.createdAt };
      }
      for (const c of local.reverse()) {
        if (!remoteHead || compareClip(c, remoteHead) > 0) {
          await (await request('/sync', c)).body?.cancel();
          remoteHead = { id: c.id, createdAt: c.createdAt };
        }
        localCursor = Math.max(localCursor, c.at);
      }
      retry = 1_000;
      failed = false;
    } catch {
      if (!failed && !cancel.signal.aborted) warn('Vínculo da área de transferência indisponível. Tentando reconectar.');
      failed = true;
      retry = Math.min(30_000, 2 * retry);
    } finally {
      if (!cancel.signal.aborted) { timer = setTimeout(() => void sync(), retry); timer.unref(); }
    }
  }
  void sync();
  return () => { cancel.abort(); clearTimeout(timer); };
}
