import { createServer } from 'node:http';
import { createVoiceCore, isProviderId } from './core/index.ts';
import type { Logger, ProviderId } from './core/index.ts';
import { createHttpHandler } from './core/http.ts';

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

const core = createVoiceCore({
  codexHome: env.VOICE_CODEX_HOME,
  claudeConfigDir: env.VOICE_CLAUDE_CONFIG_DIR,
  geminiApiKey: env.GEMINI_API_KEY,
  geminiModel: env.GEMINI_MODEL,
  localModelPath: env.LOCAL_MODEL_PATH,
  defaultLanguage: env.VOICE_DEFAULT_LANGUAGE ?? 'pt-BR',
  dictionary: list(env.VOICE_DICTIONARY),
  postprocessModel: env.VOICE_POSTPROCESS_MODEL,
  postprocessEnabled: env.VOICE_POSTPROCESS !== 'off',
  disabled: list(env.VOICE_DISABLED_PROVIDERS).filter(isProviderId) as ProviderId[],
  logger,
});

const handler = createHttpHandler(core, { token, ffmpegBin: env.VOICE_FFMPEG_BIN });
const server = createServer(async (req, res) => {
  const handled = await handler(req, res);
  if (!handled) {
    res.writeHead(404, { 'Content-Type': 'application/json' });
    res.end('{"error":"not_found"}');
  }
});
server.requestTimeout = 180_000;

const host = env.VOICE_RELAY_HOST ?? '127.0.0.1';
const port = Number(env.VOICE_RELAY_PORT ?? 3140);
server.listen(port, host, () => logger.info('voice-relay ouvindo', { host, port }));

const shutdown = (signal: string) => {
  logger.info('encerrando', { signal });
  server.close(() => void core.dispose().finally(() => process.exit(0)));
  setTimeout(() => process.exit(0), 5000).unref();
};
process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('SIGINT', () => shutdown('SIGINT'));
process.on('unhandledRejection', (e) => logger.error('unhandledRejection', { error: String(e) }));
