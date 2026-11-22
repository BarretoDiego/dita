import { resolveAndroid } from './tailnet-device.ts';
import { readFileSync } from 'node:fs';
import { hostname } from 'node:os';
import { createVoiceCore, isProviderId } from './core/index.ts';
import type { Logger, ProviderId } from './core/index.ts';
import { createHttpHandler } from './core/http.ts';
import { Pairing } from './core/pairing.ts';
import { ProfileStore } from './core/profile.ts';
import { ClipBox } from './core/clip.ts';
import { linkClipServer } from './core/clip-network.ts';
import { Search } from './core/search.ts';
import { startListeners } from './listen.ts';
import type { TlsListenOptions } from './listen.ts';

const env = process.env;

const logger: Logger = {
  info: (msg, data) => console.log(JSON.stringify({ level: 'info', msg, ...data })),
  warn: (msg, data) => console.warn(JSON.stringify({ level: 'warn', msg, ...data })),
  error: (msg, data) => console.error(JSON.stringify({ level: 'error', msg, ...data })),
};

const token = env.VOICE_RELAY_TOKEN ?? '';
if (token.length < 24) {
  logger.error('VOICE_RELAY_TOKEN ausente ou curto (mínimo 24 caracteres)');
  process.exit(1);
}

const list = (v?: string) => (v ?? '').split(/[,\n]/).map((s) => s.trim()).filter(Boolean);

const version = (() => {
  try {
    return (JSON.parse(readFileSync(new URL('../package.json', import.meta.url), 'utf8')) as { version?: string }).version ?? '0.0.0';
  } catch {
    return '0.0.0';
  }
})();

const core = createVoiceCore({
  writingFile: env.DITA_WRITING_FILE,
  writing: {
    apiKeyBase: env.DITA_REWRITE_API_KEY_BASE || env.DITA_REWRITE_API_BASE || '',
    providerKeys: { openrouter: env.OPENROUTER_API_KEY, openai: env.OPENAI_API_KEY, anthropic: env.ANTHROPIC_API_KEY },
    enabled: env.DITA_REWRITE_ENABLED !== 'off',
    ollamaUrl: env.DITA_OLLAMA_URL, ollamaModel: env.DITA_OLLAMA_MODEL,
    apiUrl: env.DITA_REWRITE_API_BASE, apiModel: env.DITA_REWRITE_API_MODEL, apiKey: env.DITA_REWRITE_API_KEY,
  },
  codexHome: env.VOICE_CODEX_HOME,
  claudeConfigDir: env.VOICE_CLAUDE_CONFIG_DIR,
  claudeKeychain: env.VOICE_CLAUDE_KEYCHAIN !== 'off',
  geminiApiKey: env.GEMINI_API_KEY,
  geminiModel: env.GEMINI_MODEL,
  localModelPath: env.LOCAL_MODEL_PATH,
  ffmpegBin: env.VOICE_FFMPEG_BIN,
  defaultLanguage: env.VOICE_DEFAULT_LANGUAGE ?? 'pt-BR',
  dictionary: list(env.VOICE_DICTIONARY),
  postprocessModel: env.VOICE_POSTPROCESS_MODEL,
  postprocessEnabled: env.VOICE_POSTPROCESS !== 'off',
  disabled: list(env.VOICE_DISABLED_PROVIDERS).filter(isProviderId) as ProviderId[],
  logger,
});

const clips = env.VOICE_RELAY_CLIPS === 'off' ? undefined : new ClipBox();
let stopClipLink: (() => void) | undefined;
if (clips && env.DITA_CLIP_PEER_URL && env.DITA_CLIP_PEER_TOKEN) {
  try {
    stopClipLink = linkClipServer(clips, env.DITA_CLIP_PEER_URL, env.DITA_CLIP_PEER_TOKEN, (msg) => logger.warn(msg));
  } catch {
    logger.warn('Confira o endereço HTTPS do vínculo da área de transferência.');
  }
}

const handler = createHttpHandler(core, {
  token,
  ffmpegBin: env.VOICE_FFMPEG_BIN,
  pair: { name: env.VOICE_RELAY_NAME || hostname(), version },
  // pareamento v2: tokens por aparelho (só o hash fica no arquivo, 0600)
  profile: new ProfileStore({ file: env.VOICE_RELAY_PROFILE_FILE || undefined }),
  // área de transferência compartilhada: só em memória, 10 min por item
  clips,
  // busca (YouTube por yt-dlp, Spotify pela Web API): resultados só em memória por 10 min, o texto nunca vai ao log
  search: env.VOICE_RELAY_SEARCH === 'off' ? undefined : new Search({ env, logger }),
  pairing: env.VOICE_RELAY_PAIRING === 'off' ? undefined : new Pairing({ resolveAndroid, devicesFile: env.VOICE_RELAY_DEVICES_FILE || undefined }),
});

const host = env.VOICE_RELAY_HOST ?? '127.0.0.1';
const port = Number(env.VOICE_RELAY_PORT ?? 3140);

let tls: TlsListenOptions | undefined;
if (env.VOICE_RELAY_TLS_CERT || env.VOICE_RELAY_TLS_KEY) {
  if (!env.VOICE_RELAY_TLS_CERT || !env.VOICE_RELAY_TLS_KEY) {
    logger.error('TLS pede VOICE_RELAY_TLS_CERT e VOICE_RELAY_TLS_KEY juntos');
    process.exit(1);
  }
  try {
    tls = {
      cert: readFileSync(env.VOICE_RELAY_TLS_CERT),
      key: readFileSync(env.VOICE_RELAY_TLS_KEY),
      host: env.VOICE_RELAY_TLS_HOST || '0.0.0.0',
      port: Number(env.VOICE_RELAY_TLS_PORT ?? 3141),
    };
  } catch (e) {
    logger.error('não consegui ler o certificado TLS', { error: (e as Error).message });
    process.exit(1);
  }
}

const listening = await startListeners(handler, { host, port, tls }).catch((e: Error) => {
  logger.error('não consegui abrir a porta', { error: e.message });
  process.exit(1);
});
logger.info('voice-relay ouvindo', { host, port: listening.httpPort, version });
if (tls) logger.info('voice-relay TLS ouvindo', { host: tls.host, port: listening.httpsPort });

const shutdown = (signal: string) => {
  logger.info('encerrando', { signal });
  stopClipLink?.();
  void listening.close().then(() => core.dispose()).finally(() => process.exit(0));
  setTimeout(() => process.exit(0), 5000).unref();
};
process.on('SIGTERM', () => shutdown('SIGTERM'));
// Rodando dentro do Dita Desktop: se o app morrer (stdin fecha), o relay sai junto em vez de ficar órfão.
if (env.VOICE_RELAY_EXIT_WITH_PARENT === '1') {
  process.stdin.on('end', () => shutdown('parent-exit'));
  process.stdin.on('error', () => shutdown('parent-exit'));
  process.stdin.resume();
}
process.on('SIGINT', () => shutdown('SIGINT'));
process.on('unhandledRejection', (e) => logger.error('unhandledRejection', { error: String(e) }));
