import { createServer } from 'node:http';
import type { IncomingMessage, Server, ServerResponse } from 'node:http';
import { createServer as createHttpsServer } from 'node:https';
import type { Server as HttpsServer } from 'node:https';
import type { AddressInfo } from 'node:net';

export type RouteHandler = (req: IncomingMessage, res: ServerResponse) => Promise<boolean>;

export interface TlsListenOptions {
  /** Certificado (PEM) e chave privada (PEM). */
  cert: string | Buffer;
  key: string | Buffer;
  host: string;
  port: number;
}

export interface ListenOptions {
  /** Listener HTTP em texto puro; fica em 127.0.0.1 para o `tailscale serve` (ou outro proxy local). */
  host: string;
  port: number;
  /** Listener HTTPS opcional (rede local), com certificado próprio que o celular fixa pelo SHA-256. */
  tls?: TlsListenOptions;
  requestTimeoutMs?: number;
}

export interface Listening {
  http: Server;
  https?: HttpsServer;
  httpPort: number;
  httpsPort?: number;
  close(): Promise<void>;
}

const listenOn = (server: Server | HttpsServer, port: number, host: string) =>
  new Promise<number>((resolve, reject) => {
    server.once('error', reject);
    server.listen(port, host, () => {
      server.off('error', reject);
      resolve((server.address() as AddressInfo).port);
    });
  });

const closeServer = (server: Server | HttpsServer) =>
  new Promise<void>((resolve) => {
    server.close(() => resolve());
    server.closeIdleConnections?.();
  });

/** Sobe o listener HTTP local e, se configurado, o HTTPS da rede local, com o mesmo handler. */
export const startListeners = async (handler: RouteHandler, opts: ListenOptions): Promise<Listening> => {
  const onRequest = async (req: IncomingMessage, res: ServerResponse) => {
    const handled = await handler(req, res);
    if (!handled) {
      res.writeHead(404, { 'Content-Type': 'application/json' });
      res.end('{"error":"not_found"}');
    }
  };
  const timeout = opts.requestTimeoutMs ?? 180_000;
  const http = createServer(onRequest);
  http.requestTimeout = timeout;
  const httpPort = await listenOn(http, opts.port, opts.host);
  let https: HttpsServer | undefined;
  let httpsPort: number | undefined;
  if (opts.tls) {
    https = createHttpsServer({ cert: opts.tls.cert, key: opts.tls.key, minVersion: 'TLSv1.2' }, onRequest);
    https.requestTimeout = timeout;
    try {
      httpsPort = await listenOn(https, opts.tls.port, opts.tls.host);
    } catch (e) {
      await closeServer(http);
      throw e;
    }
  }
  return {
    http,
    https,
    httpPort,
    httpsPort,
    close: async () => {
      await Promise.all([closeServer(http), https ? closeServer(https) : Promise.resolve()]);
    },
  };
};
