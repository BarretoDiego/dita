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
import { claudeRewrite, modelRewrite, rewriteInstructions } from './rewrite.ts';
import type { RewriteInput, WritingConfig } from './rewrite.ts';
import { acpSession } from './writing-acp.ts';
import type { ModelList } from './writing-acp.ts';
import { discoverModels, isHttpWriter, readWritingConfig, selectedModel } from './writing-models.ts';
import { isWritingAgent } from './rewrite.ts';
import { RelayError, silentLogger } from './types.ts';
import type { Logger, Provider, ProviderId, ProviderStatus, TranscribeInput, TranscribeResult } from './types.ts';

export * from './types.ts';
export { parseDictionary, applyReplacements } from './dictionary.ts';
export { normalizeAudio, encodeWav, parseWav } from './audio.ts';
export { makeSticker, sniffMedia, parseWebpInfo, gifFrameCount } from './sticker.ts';
export type { StickerOptions, StickerResult, MediaFormat } from './sticker.ts';

export interface VoiceCoreConfig {
  writing?: WritingConfig;
  writingFile?: string;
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
  writingModels?(agent: string, signal: AbortSignal): Promise<ModelList>;
  rewrite?(input: RewriteInput, signal: AbortSignal): Promise<string>;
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
  const writer = new CodexPostProcessor(codex, { model: config.postprocessModel, logger });
  const core = createVoiceCoreFrom(all.filter((p) => !disabled.has(p.id)), {
    postprocessor: writer,
    postprocessEnabled: config.postprocessEnabled,
    dictionary: config.dictionary,
    defaultLanguage: config.defaultLanguage,
    ffmpegBin: config.ffmpegBin,
    logger,
  });
  const writingConfig = () => readWritingConfig(config.writing ?? {}, config.writingFile);
  let active = 0;
  const limit = async <T>(fn: () => Promise<T>): Promise<T> => {
    if (active >= 4) throw new RelayError('writing_busy', 'Há outras reescritas em andamento. Tente novamente.', 429);
    active++;
    try { return await fn(); } finally { active--; }
  };
  return {
    ...core,
    async writingModels(requested, signal) {
      const cfg = await writingConfig();
      const agent = requested === 'server' ? cfg.defaultAgent || 'ollama' : requested;
      if (!isWritingAgent(agent)) throw new RelayError('invalid_agent', 'Agente desconhecido', 400);
      return limit(() => discoverModels(agent, cfg, codex, config.claudeConfigDir, signal, config.postprocessModel));
    },
    async rewrite({ agent: requested, model, text, tone }, signal) {
      const cfg = await writingConfig();
      if (cfg.enabled === false) throw new RelayError('rewrite_disabled', 'Reescrita desligada no relay', 503);
      const agent = requested === 'server' ? cfg.defaultAgent || 'ollama' : requested;
      const instructions = rewriteInstructions(tone);
      const chosen = model || selectedModel(agent, cfg, config.postprocessModel);
      if (isHttpWriter(agent)) return limit(() => modelRewrite(agent, cfg, text, instructions, signal, chosen));
      if (agent === 'codex-acp' || agent === 'claude-acp' || agent === 'opencode') {
        return limit(async () => (await acpSession(agent, codex, config.claudeConfigDir, signal, { text, instructions, model: chosen }, cfg)).output);
      }
      if (disabled.has(agent === 'codex' ? 'chatgpt' : 'claude')) throw new RelayError('agent_disabled', 'Este agente está desligado no relay', 503);
      try {
        const output = agent === 'codex' ? await writer.generate(text, instructions, signal, 45_000, chosen)
          : await claudeRewrite(text, instructions, signal, config.claudeBin, config.claudeConfigDir, chosen);
        if (!output || output.length > 8000) throw Error();
        return output;
      } catch (error) {
        if (error instanceof RelayError && error.code === 'claude_subscription') throw error;
        throw new RelayError('rewrite_failed', `O ${agent === 'codex' ? 'Codex' : 'Claude'} não concluiu a reescrita. Confira o login e o limite da assinatura no relay ou tente o outro agente.`, 503);
      }
    },
  };
};
