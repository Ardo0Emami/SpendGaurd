import { execFileSync } from 'node:child_process';
import path from 'node:path';
import { ROOT } from './env';

/** Docker control helper (Doc/13 1.5): local/CI test mode only. */
export function compose(args: string[], env: Record<string, string> = {}) {
  const base = ['compose', '--env-file', path.join(ROOT, '.env'), '-f', path.join(ROOT, 'deploy', 'docker-compose.yml')];
  return execFileSync('docker', [...base, ...args], { cwd: ROOT, env: { ...process.env, ...env }, encoding: 'utf8', timeout: 240_000 });
}

export async function waitHealthy(url: string, ms = 180_000) {
  const end = Date.now() + ms;
  for (;;) {
    try { const r = await fetch(url); if (r.ok) return; } catch { /* retry */ }
    if (Date.now() > end) throw new Error('not healthy again: ' + url);
    await new Promise((r) => setTimeout(r, 2000));
  }
}
