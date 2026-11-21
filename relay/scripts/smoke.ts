// Uso: node scripts/smoke.ts <arquivo-de-audio> [providers=chatgpt,claude,gemini,local] [url] 
// Lê VOICE_RELAY_TOKEN do ambiente. Envia o áudio para cada provider e mostra o texto.
import { readFile } from 'node:fs/promises';

const [file, providersArg, urlArg] = process.argv.slice(2);
if (!file) { console.error('uso: node scripts/smoke.ts audio.wav [providers] [url]'); process.exit(2); }
const url = urlArg ?? process.env.VOICE_RELAY_URL ?? 'http://127.0.0.1:3140';
const token = process.env.VOICE_RELAY_TOKEN ?? '';
const audio = await readFile(file);
const dict = Buffer.from(process.env.SMOKE_DICTIONARY ?? 'plugin\nfork\nmerge\ndeploy\nPR\nnightly').toString('base64');
const providers = (providersArg ?? 'chatgpt,claude,gemini,local').split(',');
let failures = 0;
for (const provider of providers) {
  for (const post of ['0', '1']) {
    const t0 = Date.now();
    const res = await fetch(`${url}/v1/transcribe?provider=${provider}&language=pt-BR&postprocess=${post}`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'audio/wav', 'X-Voice-Dictionary': dict },
      body: new Uint8Array(audio),
    });
    const body = (await res.json()) as { text?: string; message?: string };
    if (!res.ok) failures++;
    console.log(`${provider.padEnd(8)} post=${post} HTTP ${res.status} ${Date.now() - t0} ms  ${res.ok ? JSON.stringify(body.text) : body.message}`);
  }
}
process.exit(failures ? 1 : 0);
