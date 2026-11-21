export const PROVIDER_IDS = ['chatgpt', 'claude', 'gemini', 'local'] as const;
export type ProviderId = (typeof PROVIDER_IDS)[number];

export const isProviderId = (value: unknown): value is ProviderId =>
  typeof value === 'string' && (PROVIDER_IDS as readonly string[]).includes(value);

/** Áudio já normalizado: PCM16 little-endian, mono, 16 kHz. */
export interface NormalizedAudio {
  pcm16: Buffer;
  wav: Buffer;
  sampleRate: 16000;
  durationMs: number;
}

export interface ProviderCall {
  /** BCP-47, ex.: "pt-BR". */
  language: string;
  /** Termos que devem ser preservados (dicas de vocabulário). */
  terms: string[];
  signal?: AbortSignal;
}

export interface ProviderStatus {
  id: ProviderId;
  label: string;
  ok: boolean;
  detail?: string;
}

export interface Provider {
  readonly id: ProviderId;
  readonly label: string;
  status(): Promise<ProviderStatus>;
  transcribe(audio: NormalizedAudio, call: ProviderCall): Promise<string>;
  dispose?(): Promise<void> | void;
}

export interface TranscribeInput {
  audio: Buffer;
  mimeType?: string;
  provider: ProviderId;
  language?: string;
  /** Linhas de dicionário: "termo" ou "errado => certo". */
  dictionary?: string[];
  postprocess?: boolean;
  signal?: AbortSignal;
}

export interface TranscribeResult {
  text: string;
  raw: string;
  provider: ProviderId;
  language: string;
  postprocessed: boolean;
  audioMs: number;
  elapsedMs: number;
}

export class RelayError extends Error {
  readonly code: string;
  readonly status: number;
  constructor(code: string, message: string, status = 502, options?: { cause?: unknown }) {
    super(message, options);
    this.name = 'RelayError';
    this.code = code;
    this.status = status;
  }
}

export interface Logger {
  info(msg: string, data?: Record<string, unknown>): void;
  warn(msg: string, data?: Record<string, unknown>): void;
  error(msg: string, data?: Record<string, unknown>): void;
}

export const silentLogger: Logger = { info() {}, warn() {}, error() {} };

/** "pt-BR" -> "pt". */
export const baseLanguage = (language: string): string => language.split(/[-_]/)[0]?.toLowerCase() || 'pt';
