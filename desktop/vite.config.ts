import { defineConfig } from 'vite';
import type { Plugin } from 'vite';
import { fileURLToPath } from 'node:url';

// Modo demonstração (`npm run demo`): só no servidor de dev e só com DITA_DEMO=1, injeta um backend Tauri
// simulado (dev/tauri-mock.ts) antes do app. `apply: 'serve'` garante que nunca entra em `vite build`/`tauri build`.
const demoMock = (): Plugin => ({
  name: 'dita-demo-mock',
  apply: 'serve',
  transformIndexHtml: () =>
    process.env.DITA_DEMO === '1'
      ? [{ tag: 'script', attrs: { type: 'module', src: '/dev/tauri-mock.ts' }, injectTo: 'head-prepend' as const }]
      : [],
});

// Os temas prontos vêm de ../shared/themes.json (fonte única com o app Android), lidos no build.
export default defineConfig({
  plugins: [demoMock()],
  clearScreen: false,
  server: {
    port: 1420,
    strictPort: true,
    host: '127.0.0.1',
    fs: { allow: [fileURLToPath(new URL('..', import.meta.url))] },
  },
  envPrefix: ['VITE_', 'TAURI_ENV_'],
  build: {
    target: 'safari15',
    outDir: 'dist',
    emptyOutDir: true,
  },
});
