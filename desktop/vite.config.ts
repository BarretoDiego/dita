import { defineConfig } from 'vite';
import { fileURLToPath } from 'node:url';

// Os temas prontos vêm de ../shared/themes.json (fonte única com o app Android), lidos no build.
export default defineConfig({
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
