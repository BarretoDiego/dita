import { readFile } from 'node:fs/promises';
import { spawn } from 'node:child_process';
import { join } from 'node:path';
import { homedir } from 'node:os';
import { RelayError, silentLogger } from '../types.ts';
import type { Logger } from '../types.ts';

export interface CodexCredentials {
  accessToken: string;
  accountId: string;
  expiresAt: number;
}

export interface CodexAuthOptions {
  /** Diretório do Codex (CODEX_HOME). Padrão: ~/.codex */
  codexHome?: string;
  codexBin?: string;
  /** Pede refresh quando faltar menos que isso para expirar. */
  refreshBeforeMs?: number;
  logger?: Logger;
}

const decodeJwt = (token: string): Record<string, unknown> => {
  try {
    const part = token.split('.')[1] ?? '';
    return JSON.parse(Buffer.from(part, 'base64url').toString('utf8')) as Record<string, unknown>;
  } catch {
    return {};
  }
};

/**
 * Lê o login ChatGPT do Codex (auth.json) sem nunca escrever nele.
 * Quando precisa de refresh, pede ao próprio Codex (`codex app-server`, método
 * `account/read` com `refreshToken: true`), que grava o arquivo do jeito dele.
 */
export class CodexAuth {
  readonly codexHome: string;
  readonly #bin: string;
  readonly #refreshBeforeMs: number;
  readonly #log: Logger;
  #refreshing: Promise<void> | null = null;

  constructor(opts: CodexAuthOptions = {}) {
    this.codexHome = opts.codexHome ?? join(homedir(), '.codex');
    this.#bin = opts.codexBin ?? 'codex';
    this.#refreshBeforeMs = opts.refreshBeforeMs ?? 6 * 3600_000;
    this.#log = opts.logger ?? silentLogger;
  }

  async read(): Promise<CodexCredentials> {
    let parsed: { auth_mode?: string; tokens?: { access_token?: string; account_id?: string } };
    try {
      parsed = JSON.parse(await readFile(join(this.codexHome, 'auth.json'), 'utf8'));
    } catch (e) {
      throw new RelayError('codex_auth_unreadable', `Não consegui ler ${this.codexHome}/auth.json. Rode 'codex login'.`, 503, { cause: e });
    }
    if (parsed.auth_mode && !['chatgpt', 'chatgpt_auth_tokens'].includes(parsed.auth_mode)) {
      throw new RelayError('codex_auth_mode', `Codex está em modo ${parsed.auth_mode}, não login ChatGPT.`, 503);
    }
    const accessToken = parsed.tokens?.access_token?.trim();
    if (!accessToken) throw new RelayError('codex_auth_missing', 'auth.json do Codex sem access_token.', 503);
    const claims = decodeJwt(accessToken);
    const authClaim = claims['https://api.openai.com/auth'] as { chatgpt_account_id?: string } | undefined;
    const accountId = parsed.tokens?.account_id || authClaim?.chatgpt_account_id;
    if (!accountId) throw new RelayError('codex_auth_missing', 'auth.json do Codex sem account_id.', 503);
    const exp = typeof claims.exp === 'number' ? claims.exp * 1000 : Date.now() + 3600_000;
    return { accessToken, accountId, expiresAt: exp };
  }

  /** Credenciais válidas; pede refresh ao Codex se estiverem perto de expirar. */
  async get(): Promise<CodexCredentials> {
    const creds = await this.read();
    if (creds.expiresAt - Date.now() > this.#refreshBeforeMs) return creds;
    this.#log.info('codex token perto de expirar; pedindo refresh ao Codex');
    await this.refresh();
    return this.read();
  }

  refresh(): Promise<void> {
    this.#refreshing ??= this.#runRefresh().finally(() => { this.#refreshing = null; });
    return this.#refreshing;
  }

  #runRefresh(): Promise<void> {
    return new Promise((resolve, reject) => {
      const child = spawn(this.#bin, ['app-server'], {
        env: { ...process.env, CODEX_HOME: this.codexHome },
        stdio: ['pipe', 'pipe', 'ignore'],
      });
      let buf = '';
      let settled = false;
      const done = (err?: Error) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        child.stdin.end();
        child.kill('SIGTERM');
        err ? reject(err) : resolve();
      };
      const timer = setTimeout(() => done(new RelayError('codex_refresh_timeout', 'codex app-server não respondeu ao refresh', 503)), 30_000);
      child.on('error', (e) => done(new RelayError('codex_refresh_failed', `Falha ao executar codex: ${e.message}`, 503, { cause: e })));
      child.stdout.setEncoding('utf8');
      child.stdout.on('data', (chunk: string) => {
        buf += chunk;
        let nl: number;
        while ((nl = buf.indexOf('\n')) >= 0) {
          const line = buf.slice(0, nl);
          buf = buf.slice(nl + 1);
          let msg: { id?: number; result?: unknown; error?: { message?: string } };
          try { msg = JSON.parse(line); } catch { continue; }
          if (msg.id === 1) {
            child.stdin.write(`${JSON.stringify({ method: 'initialized' })}\n`);
            child.stdin.write(`${JSON.stringify({ id: 2, method: 'account/read', params: { refreshToken: true } })}\n`);
          } else if (msg.id === 2) {
            if (msg.error) done(new RelayError('codex_refresh_failed', `Codex recusou o refresh: ${msg.error.message ?? 'erro'}`, 503));
            else done();
          }
        }
      });
      child.stdin.write(`${JSON.stringify({ id: 1, method: 'initialize', params: { clientInfo: { name: 'voice-relay', version: '0.1.0' } } })}\n`);
    });
  }
}
