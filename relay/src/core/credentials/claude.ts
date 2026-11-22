import { readFile, mkdtemp, rm } from 'node:fs/promises';
import { execFile } from 'node:child_process';
import { join } from 'node:path';
import { homedir, tmpdir } from 'node:os';
import { promisify } from 'node:util';
import { RelayError, silentLogger } from '../types.ts';
import type { Logger } from '../types.ts';

const execFileAsync = promisify(execFile);

export interface ClaudeCredentials {
  accessToken: string;
  expiresAt: number;
}

export interface ClaudeAuthOptions {
  /** Diretório de config do Claude Code (CLAUDE_CONFIG_DIR). Padrão: ~/.claude */
  configDir?: string;
  claudeBin?: string;
  refreshBeforeMs?: number;
  logger?: Logger;
  /**
   * No macOS o Claude Code guarda o login no Keychain (item "Claude Code-credentials"), não em arquivo.
   * Quando o arquivo não existe, o relay lê de lá (só leitura). Padrão: ligado no macOS.
   */
  keychain?: boolean;
  /** Para testes: devolve o JSON guardado no Keychain. */
  readKeychain?: () => Promise<string>;
}

const KEYCHAIN_SERVICE = 'Claude Code-credentials';

const readMacKeychain = async (): Promise<string> => {
  const { stdout } = await execFileAsync('security', ['find-generic-password', '-s', KEYCHAIN_SERVICE, '-w'], { timeout: 15_000 });
  return stdout.trim();
};

/**
 * Lê o login claude.ai do Claude Code (.credentials.json) sem escrever nele.
 * O refresh token do Claude rotaciona, então o refresh é sempre feito pelo
 * próprio Claude Code: uma chamada mínima `claude -p` com Haiku, que renova e
 * grava o arquivo com o lock dele.
 */
export class ClaudeAuth {
  readonly configDir: string;
  readonly #bin: string;
  readonly #refreshBeforeMs: number;
  readonly #log: Logger;
  #refreshing: Promise<void> | null = null;
  #version: string | null = null;
  readonly #keychain: boolean;
  readonly #readKeychain: () => Promise<string>;

  constructor(opts: ClaudeAuthOptions = {}) {
    this.configDir = opts.configDir ?? join(homedir(), '.claude');
    this.#bin = opts.claudeBin ?? 'claude';
    this.#refreshBeforeMs = opts.refreshBeforeMs ?? 5 * 60_000;
    this.#log = opts.logger ?? silentLogger;
    // O item do Keychain é o do diretório padrão; com CLAUDE_CONFIG_DIR próprio o Claude Code usa outro nome.
    this.#keychain = (opts.keychain ?? process.platform === 'darwin') && (!!opts.readKeychain || this.configDir === join(homedir(), '.claude'));
    this.#readKeychain = opts.readKeychain ?? readMacKeychain;
  }

  async #readRaw(): Promise<string> {
    try {
      return await readFile(join(this.configDir, '.credentials.json'), 'utf8');
    } catch (e) {
      if (!this.#keychain || (e as NodeJS.ErrnoException).code !== 'ENOENT') throw e;
      return await this.#readKeychain();
    }
  }

  async read(): Promise<ClaudeCredentials> {
    let parsed: { claudeAiOauth?: { accessToken?: string; expiresAt?: number } };
    try {
      parsed = JSON.parse(await this.#readRaw());
    } catch (e) {
      const where = this.#keychain ? `${this.configDir}/.credentials.json nem o Keychain` : `${this.configDir}/.credentials.json`;
      throw new RelayError('claude_auth_unreadable', `Não consegui ler ${where}. Rode 'claude auth login'.`, 503, { cause: e });
    }
    const o = parsed.claudeAiOauth;
    if (!o?.accessToken) throw new RelayError('claude_auth_missing', 'Claude Code sem login claude.ai (OAuth).', 503);
    return { accessToken: o.accessToken, expiresAt: o.expiresAt ?? 0 };
  }

  async get(): Promise<ClaudeCredentials> {
    const creds = await this.read();
    if (creds.expiresAt - Date.now() > this.#refreshBeforeMs) return creds;
    this.#log.info('claude token perto de expirar; pedindo refresh ao Claude Code');
    await this.refresh();
    const next = await this.read();
    if (next.expiresAt <= Date.now()) throw new RelayError('claude_auth_expired', 'Login do Claude Code expirou; rode `claude auth login`.', 503);
    return next;
  }

  refresh(): Promise<void> {
    this.#refreshing ??= this.#runRefresh().finally(() => { this.#refreshing = null; });
    return this.#refreshing;
  }

  async #runRefresh(): Promise<void> {
    const cwd = await mkdtemp(join(tmpdir(), 'voice-relay-claude-'));
    try {
      await execFileAsync(this.#bin, ['-p', 'Responda apenas: ok', '--model', 'haiku', '--max-turns', '1', '--no-session-persistence'], {
        cwd,
        timeout: 90_000,
        env: { ...process.env, CLAUDE_CONFIG_DIR: this.configDir },
      });
    } catch (e) {
      throw new RelayError('claude_refresh_failed', `Claude Code não conseguiu renovar o login: ${(e as Error).message.slice(0, 200)}`, 503, { cause: e });
    } finally {
      await rm(cwd, { recursive: true, force: true });
    }
  }

  /** Versão do CLI, usada no User-Agent como o próprio Claude Code faz. */
  async version(): Promise<string> {
    if (this.#version) return this.#version;
    try {
      const { stdout } = await execFileAsync(this.#bin, ['--version'], { timeout: 15_000 });
      this.#version = stdout.trim().split(/\s+/)[0] || '2.1.0';
    } catch {
      this.#version = '2.1.0';
    }
    return this.#version;
  }
}
