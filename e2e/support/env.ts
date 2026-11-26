import fs from 'node:fs';
import path from 'node:path';

export const ROOT = path.resolve(import.meta.dirname, '..', '..');

function dotenv(): Record<string, string> {
  const out: Record<string, string> = {};
  const p = path.join(ROOT, '.env');
  if (!fs.existsSync(p)) return out;
  for (const l of fs.readFileSync(p, 'utf8').split(/\r?\n/)) {
    const m = /^\s*([A-Z0-9_]+)\s*=\s*(.*)$/.exec(l);
    if (m) out[m[1]] = m[2];
  }
  return out;
}
const env = { ...dotenv(), ...process.env } as Record<string, string>;

export const PASSWORD = env.DEMO_PASSWORD ?? 'Demo-Passw0rd!2026';
export const PLATFORM_ADMIN = env.SPENDGUARD_BOOTSTRAP_EMAIL ?? 'admin@example.test';
export const BASE_URL = process.env.E2E_BASE_URL ?? 'http://localhost:8080';

export interface Fixtures {
  tenants: Record<string, { id: string; slug: string; users: Record<string, string>; policyId: string }>;
  scenarios: Record<string, any>;
}
export function fixtures(): Fixtures {
  const p = path.join(ROOT, 'e2e', '.generated', 'demo-fixtures.json');
  if (!fs.existsSync(p)) throw new Error('e2e/.generated/demo-fixtures.json missing: run scripts/seed-demo first');
  return JSON.parse(fs.readFileSync(p, 'utf8'));
}
