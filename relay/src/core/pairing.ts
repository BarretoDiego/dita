import { createHash, createHmac, randomBytes, timingSafeEqual } from 'node:crypto';
import { mkdirSync, readFileSync, renameSync, writeFileSync, chmodSync } from 'node:fs';
import { dirname } from 'node:path';
import { RelayError } from './types.ts';

/**
 * Pareamento v2 (QR sem token):
 *  1. o desktop cria um segredo de uso único (32 hex, 10 min) e põe no QR;
 *  2. o celular faz POST /v1/pair/claim {secret, device, nonce} e recebe {requestId, code};
 *     code = uint32_be(HMAC_SHA256(hex(secret), nonce)[0..4]) % 1_000_000 (6 dígitos), que o celular confere;
 *  3. a pessoa aprova no desktop vendo o mesmo código;
 *  4. o celular consulta GET /v1/pair/claim/<id>?secret=… e, aprovado, recebe uma única vez o token do aparelho.
 * O relay só guarda o SHA-256 dos tokens dos aparelhos.
 */

export const SECRET_TTL_MS = 10 * 60_000;
export const REQUEST_TTL_MS = 2 * 60_000;
export const MAX_CLAIMS_PER_SECRET = 5;

export type ClaimStatus = 'pending' | 'approved' | 'denied' | 'expired';

export interface PairedDevice {
  id: string;
  name: string;
  createdAt: string;
  lastSeenAt?: string;
}

interface StoredDevice extends PairedDevice {
  tokenHash: string;
}

interface Secret {
  hash: string;
  expiresAt: number;
  claims: number;
  used: boolean;
}

interface ClaimRequest {
  id: string;
  secretHash: string;
  device: string;
  code: string;
  createdAt: number;
  expiresAt: number;
  status: ClaimStatus;
  /** Token entregue uma única vez no polling após a aprovação. */
  token?: string;
}

export interface PendingRequest {
  requestId: string;
  device: string;
  code: string;
  createdAt: string;
  expiresAt: string;
}

const sha256 = (s: string) => createHash('sha256').update(s).digest('hex');
const HEX32 = /^[0-9a-f]{32}$/;
const HEX16 = /^[0-9a-f]{16}$/;

/** Código de 6 dígitos que o celular e o desktop mostram. */
export const pairCode = (secretHex: string, nonce: string): string => {
  const mac = createHmac('sha256', Buffer.from(secretHex, 'hex')).update(nonce, 'utf8').digest();
  return String(mac.readUInt32BE(0) % 1_000_000).padStart(6, '0');
};

const sameHash = (a: string, b: string) => a.length === b.length && timingSafeEqual(Buffer.from(a), Buffer.from(b));

/** Nome do aparelho: sem caracteres de controle, até 64. */
const cleanName = (raw: unknown): string => {
  const s = typeof raw === 'string' ? raw : '';
  const out = s.replace(/[\p{Cc}\p{Cf}]/gu, '').trim().slice(0, 64);
  return out || 'Celular';
};

export interface PairingOptions {
  /** Arquivo JSON (0600) com os aparelhos pareados. Sem ele, fica só em memória. */
  devicesFile?: string;
  now?: () => number;
}

export class Pairing {
  readonly #file?: string;
  readonly #now: () => number;
  #secret: Secret | null = null;
  readonly #requests = new Map<string, ClaimRequest>();
  #devices: StoredDevice[] = [];

  constructor(opts: PairingOptions = {}) {
    this.#file = opts.devicesFile;
    this.#now = opts.now ?? Date.now;
    if (this.#file) {
      try {
        const parsed = JSON.parse(readFileSync(this.#file, 'utf8')) as { devices?: StoredDevice[] };
        this.#devices = (parsed.devices ?? []).filter((d) => d && typeof d.tokenHash === 'string' && typeof d.id === 'string');
      } catch {
        this.#devices = [];
      }
    }
  }

  // ---------- desktop (admin) ----------

  /** Novo segredo para o QR. Invalida o anterior e os pedidos pendentes dele. */
  createSecret(): { secret: string; expiresAt: string } {
    const secret = randomBytes(16).toString('hex');
    const hash = sha256(secret);
    for (const r of this.#requests.values()) if (r.status === 'pending') r.status = 'expired';
    this.#secret = { hash, expiresAt: this.#now() + SECRET_TTL_MS, claims: 0, used: false };
    return { secret, expiresAt: new Date(this.#secret.expiresAt).toISOString() };
  }

  pending(): PendingRequest[] {
    this.#sweep();
    return [...this.#requests.values()]
      .filter((r) => r.status === 'pending')
      .map((r) => ({ requestId: r.id, device: r.device, code: r.code, createdAt: new Date(r.createdAt).toISOString(), expiresAt: new Date(r.expiresAt).toISOString() }));
  }

  approve(id: string): PairedDevice {
    const r = this.#pendingOrThrow(id);
    const token = randomBytes(32).toString('hex');
    const device: StoredDevice = { id: randomBytes(8).toString('hex'), name: r.device, createdAt: new Date(this.#now()).toISOString(), tokenHash: sha256(token) };
    this.#devices.push(device);
    this.#save();
    r.status = 'approved';
    r.token = token;
    // segredo de uso único: os outros pedidos dele caem
    if (this.#secret && this.#secret.hash === r.secretHash) this.#secret.used = true;
    for (const o of this.#requests.values()) if (o !== r && o.secretHash === r.secretHash && o.status === 'pending') o.status = 'denied';
    const { tokenHash: _h, ...pub } = device;
    return pub;
  }

  deny(id: string): void {
    this.#pendingOrThrow(id).status = 'denied';
  }

  devices(): PairedDevice[] {
    return this.#devices.map(({ tokenHash: _h, ...d }) => d);
  }

  revoke(id: string): boolean {
    const before = this.#devices.length;
    this.#devices = this.#devices.filter((d) => d.id !== id);
    if (this.#devices.length === before) return false;
    this.#save();
    return true;
  }

  // ---------- celular (sem Bearer) ----------

  claim(input: { secret?: unknown; device?: unknown; nonce?: unknown }): { requestId: string; code: string } {
    this.#sweep();
    const secret = typeof input.secret === 'string' ? input.secret.toLowerCase() : '';
    const nonce = typeof input.nonce === 'string' ? input.nonce.toLowerCase() : '';
    if (!HEX32.test(secret)) throw new RelayError('invalid_secret', 'Código de pareamento inválido', 400);
    if (!HEX16.test(nonce)) throw new RelayError('invalid_nonce', 'nonce deve ter 16 caracteres hex', 400);
    const s = this.#secretOrThrow(secret);
    if (s.claims >= MAX_CLAIMS_PER_SECRET) throw new RelayError('too_many_claims', 'Muitas tentativas com este QR; gere um novo no computador', 429);
    s.claims++;
    const now = this.#now();
    const req: ClaimRequest = {
      id: randomBytes(16).toString('hex'),
      secretHash: s.hash,
      device: cleanName(input.device),
      code: pairCode(secret, nonce),
      createdAt: now,
      expiresAt: Math.min(now + REQUEST_TTL_MS, s.expiresAt),
      status: 'pending',
    };
    this.#requests.set(req.id, req);
    return { requestId: req.id, code: req.code };
  }

  poll(id: string, secret: string): { status: ClaimStatus; token?: string } {
    this.#sweep();
    const r = this.#requests.get(id);
    if (!r || !sameHash(r.secretHash, sha256((secret ?? '').toLowerCase()))) {
      throw new RelayError('unknown_request', 'Pedido de pareamento não encontrado', 404);
    }
    if (r.status === 'approved' && r.token) {
      const token = r.token;
      delete r.token; // entregue uma única vez
      return { status: 'approved', token };
    }
    return { status: r.status };
  }

  // ---------- autenticação ----------

  /** O token é de um aparelho pareado? Atualiza o "visto por último". */
  matchesDevice(token: string): boolean {
    if (!token || this.#devices.length === 0) return false;
    const h = sha256(token);
    const d = this.#devices.find((x) => sameHash(x.tokenHash, h));
    if (!d) return false;
    const now = new Date(this.#now()).toISOString();
    if (!d.lastSeenAt || Date.parse(now) - Date.parse(d.lastSeenAt) > 5 * 60_000) {
      d.lastSeenAt = now;
      this.#save();
    }
    return true;
  }

  // ---------- interno ----------

  #secretOrThrow(secret: string): Secret {
    const s = this.#secret;
    if (!s || !sameHash(s.hash, sha256(secret))) throw new RelayError('unknown_secret', 'QR de pareamento desconhecido; gere um novo no computador', 404);
    if (s.used) throw new RelayError('secret_used', 'Este QR já foi usado; gere um novo no computador', 410);
    if (this.#now() > s.expiresAt) throw new RelayError('secret_expired', 'Este QR expirou; gere um novo no computador', 410);
    return s;
  }

  #pendingOrThrow(id: string): ClaimRequest {
    this.#sweep();
    const r = this.#requests.get(id);
    if (!r) throw new RelayError('unknown_request', 'Pedido não encontrado', 404);
    if (r.status !== 'pending') throw new RelayError('request_closed', `Pedido já está ${r.status}`, 409);
    return r;
  }

  #sweep() {
    const now = this.#now();
    for (const [id, r] of this.#requests) {
      if (r.status === 'pending' && now > r.expiresAt) r.status = 'expired';
      // guarda o resultado por mais 2 min para o polling ver o estado final
      if (now > r.expiresAt + REQUEST_TTL_MS) this.#requests.delete(id);
    }
  }

  #save() {
    if (!this.#file) return;
    try {
      mkdirSync(dirname(this.#file), { recursive: true, mode: 0o700 });
      const tmp = `${this.#file}.tmp`;
      writeFileSync(tmp, JSON.stringify({ devices: this.#devices }, null, 2), { mode: 0o600 });
      renameSync(tmp, this.#file);
      chmodSync(this.#file, 0o600);
    } catch {
      // sem disco: os aparelhos continuam valendo em memória até reiniciar
    }
  }
}

/** Limite simples por IP (janela deslizante). */
export class RateLimiter {
  readonly #hits = new Map<string, number[]>();
  readonly max: number;
  readonly windowMs: number;
  readonly now: () => number;
  constructor(max: number, windowMs: number, now: () => number = Date.now) {
    this.max = max;
    this.windowMs = windowMs;
    this.now = now;
  }

  allow(key: string): boolean {
    const t = this.now();
    const list = (this.#hits.get(key) ?? []).filter((x) => t - x < this.windowMs);
    if (list.length >= this.max) {
      this.#hits.set(key, list);
      return false;
    }
    list.push(t);
    this.#hits.set(key, list);
    if (this.#hits.size > 10_000) {
      for (const [k, v] of this.#hits) if (v.every((x) => t - x >= this.windowMs)) this.#hits.delete(k);
    }
    return true;
  }
}
