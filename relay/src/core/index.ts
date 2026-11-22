import { normalizeAudio } from './audio.ts';
import { applyReplacements, mergeDictionaries, parseDictionary } from './dictionary.ts';
import { CodexAuth } from './credentials/codex.ts';
import { ClaudeAuth } from './credentials/claude.ts';
import { ChatGptProvider } from './providers/chatgpt.ts';
import { ClaudeProvider } from './providers/claude.ts';
import { GeminiProvider } from './providers/gemini.ts';
import { LocalProvider } from './providers/local.ts';
import { CodexPostProcessor } from './postprocess.ts';
import type { PostProcessor } from './postprocess.ts';
import { RelayError, silentLogger } from './types.ts';
import type { Logger, Provider, ProviderId, ProviderStatus, TranscribeInput, TranscribeResult } from './types.ts';

export * from './types.ts';
export { parseDictionary, applyReplacements } from './dictionary.ts';
export { normalizeAudio, encodeWav, parseWav } from './audio.ts';
export { makeSticker, sniffMedia, parseWebpInfo, gifFrameCount } from './sticker.ts';
export type { StickerOptions, StickerResult, MediaFormat } from './sticker.ts';

export interface VoiceCoreConfig {
  codexHome?: string;
  codexBin?: string;
  claudeConfigDir?: string;
  claudeBin?: string;
  /** Lê o login do Claude no Keychain do macOS quando não há arquivo (padrão: ligado no macOS). */
  claudeKeychain?: boolean;
  geminiApiKey?: string;
  geminiModel?: string;
  localModelPath?: string;
  ffmpegBin?: string;
  /** Dicionário padrão do servidor (somado ao enviado pelo cliente). */
  dictionary?: string[];
  defaultLanguage?: string;
  postprocessModel?: string;
  /** Habilita a passada de correção (o cliente ainda pode pedir ou não por requisição). */
  postprocessEnabled?: boolean;
  /** Providers desligados explicitamente. */
  disabled?: ProviderId[];
  logger?: Logger;
}

export interface VoiceCore {
  providers(): Promise<ProviderStatus[]>;
  transcribe(input: TranscribeInput): Promise<TranscribeResult>;
  dispose(): Promise<void>;
}

/** Para testes e para o plugin do T3: monta o core com providers arbitrários. */
export const createVoiceCoreFrom = (
  providers: Provider[],
  opts: { postprocessor?: PostProcessor; dictionary?: string[]; defaultLanguage?: string; ffmpegBin?: string; postprocessEnabled?: boolean; logger?: Logger } = {},
): VoiceCore => {
  const byId = new Map(providers.map((p) => [p.id, p]));
  const serverDict = parseDictionary(opts.dictionary ?? []);
  const log = opts.logger ?? silentLogger;
  return {
    async providers() {
      return Promise.all(providers.map((p) => p.status()));
    },
    async transcribe(input) {
      const started = Date.now();
      const provider = byId.get(input.provider);
      if (!provider) throw new RelayError('unknown_provider', `Provider indisponível: ${input.provider}`, 400);
      const language = input.language || opts.defaultLanguage || 'pt-BR';
      const dict = mergeDictionaries(serverDict, parseDictionary(input.dictionary ?? []));
      const audio = await normalizeAudio(input.audio, { ffmpegBin: opts.ffmpegBin, signal: input.signal });
      const raw = await provider.transcribe(audio, { language, terms: dict.terms, signal: input.signal });
      let text = applyReplacements(raw, dict.replacements);
      // Motor local existe para o texto não sair da rede: nunca vai para a correção na nuvem.
      const wantPost = (input.postprocess ?? false) && opts.postprocessEnabled !== false && !!opts.postprocessor && provider.id !== 'local';
      if (wantPost && text) {
        text = applyReplacements(await opts.postprocessor!.correct(text, { language, terms: dict.terms, signal: input.signal }), dict.replacements);
      }
      const result: TranscribeResult = {
        text,
        raw,
        provider: provider.id,
        language,
        postprocessed: wantPost,
        audioMs: audio.durationMs,
        elapsedMs: Date.now() - started,
      };
      // Sem texto no log: privacidade.
      log.info('transcrição', { provider: provider.id, audioMs: result.audioMs, elapsedMs: result.elapsedMs, postprocessed: wantPost, chars: text.length });
      return result;
    },
    async dispose() {
      await Promise.all(providers.map((p) => p.dispose?.()));
    },
  };
};

export const createVoiceCore = (config: VoiceCoreConfig = {}): VoiceCore => {
  const logger = config.logger ?? silentLogger;
  const codex = new CodexAuth({ codexHome: config.codexHome, codexBin: config.codexBin, logger });
  const claude = new ClaudeAuth({ configDir: config.claudeConfigDir, claudeBin: config.claudeBin, keychain: config.claudeKeychain === false ? false : undefined, logger });
  const disabled = new Set(config.disabled ?? []);
  const all: Provider[] = [
    new ChatGptProvider(codex),
    new ClaudeProvider(claude),
    new GeminiProvider({ apiKey: config.geminiApiKey, model: config.geminiModel }),
    new LocalProvider({ modelPath: config.localModelPath, logger }),
  ];
  return createVoiceCoreFrom(all.filter((p) => !disabled.has(p.id)), {
    postprocessor: new CodexPostProcessor(codex, { model: config.postprocessModel, logger }),
    postprocessEnabled: config.postprocessEnabled,
    dictionary: config.dictionary,
    defaultLanguage: config.defaultLanguage,
    ffmpegBin: config.ffmpegBin,
    logger,
  });
};
