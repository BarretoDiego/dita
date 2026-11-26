import { execFileSync } from 'node:child_process';
import { chmodSync, copyFileSync, mkdirSync, mkdtempSync, renameSync, rmSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const relay = fileURLToPath(new URL('../../relay', import.meta.url));
const target = process.env.TAURI_ENV_TARGET_TRIPLE ||
  execFileSync('rustc', ['--print', 'host-tuple'], { encoding: 'utf8' }).trim();
const targets = target === 'universal-apple-darwin'
  ? ['aarch64-apple-darwin', 'x86_64-apple-darwin']
  : [target];

if (!targets.every(triple => triple.endsWith('-apple-darwin') ||
  /^\w+-unknown-linux-(?:gnu|musl)[a-z]*$/.test(triple))) {
  throw new Error(`O relay Rust do Dita ainda não oferece builds para ${target}.`);
}

const manifest = join(relay, 'rust', 'Cargo.toml');
const targetDir = resolve(process.env.CARGO_TARGET_DIR || join(relay, 'rust', 'target'));
const binaries = targets.map(triple => {
  execFileSync('cargo', [
    'build', '--locked', '--release', '--manifest-path', manifest,
    '--target', triple, '--target-dir', targetDir,
  ], { stdio: 'inherit' });
  return join(targetDir, triple, 'release', 'dita-relay');
});

const bundleDir = join(relay, 'bin');
mkdirSync(bundleDir, { recursive: true });
const staging = mkdtempSync(join(relay, '.bundle-'));
try {
  const executable = join(staging, 'dita-relay');
  if (binaries.length === 1) {
    copyFileSync(binaries[0], executable);
  } else {
    execFileSync('lipo', ['-create', ...binaries, '-output', executable], { stdio: 'inherit' });
  }
  chmodSync(executable, 0o755);
  renameSync(executable, join(bundleDir, 'dita-relay'));
} finally {
  rmSync(staging, { recursive: true, force: true });
}
