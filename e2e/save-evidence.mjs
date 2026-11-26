// Copies the JUnit XML of the last run to Doc/evidence/e2e/ and writes a markdown summary (npm run evidence).
import fs from 'node:fs';
import path from 'node:path';

const root = path.resolve(import.meta.dirname, '..');
const out = path.join(root, 'Doc', 'evidence', 'e2e');
fs.mkdirSync(out, { recursive: true });
const xml = fs.readFileSync(path.join(import.meta.dirname, 'test-results', 'junit.xml'), 'utf8');
fs.writeFileSync(path.join(out, 'junit.xml'), xml);
const cases = [...xml.matchAll(/<testcase name="([^"]*)" classname="([^"]*)" time="([^"]*)"(\/>|>([\s\S]*?)<\/testcase>)/g)].map((m) => ({
  name: m[1], file: m[2], time: Number(m[3]), failed: /<failure|<error/.test(m[5] ?? ''), skipped: /<skipped/.test(m[5] ?? ''),
}));
const pass = cases.filter((c) => !c.failed && !c.skipped).length;
const lines = [
  '# End-to-end run summary (Playwright, chromium, through the gateway)', '',
  `Run: ${new Date().toISOString()} - ${pass}/${cases.length} passed, ${cases.filter((c) => c.failed).length} failed, ${cases.filter((c) => c.skipped).length} skipped.`, '',
  '| Result | Spec | Test | Seconds |', '|---|---|---|---|',
  ...cases.map((c) => `| ${c.failed ? 'FAIL' : c.skipped ? 'SKIP' : 'PASS'} | ${c.file} | ${c.name.replace(/\|/g, '/')} | ${c.time.toFixed(1)} |`), '',
  'Full HTML report: `e2e/playwright-report/` (git-ignored; regenerate with `npx playwright test`). Screenshots of the demo screens: `e2e/test-results/*.png`.', '',
];
fs.writeFileSync(path.join(out, 'summary.md'), lines.join('\n'));
for (const f of fs.readdirSync(path.join(import.meta.dirname, 'test-results')).filter((f) => f.endsWith('.png'))) {
  fs.mkdirSync(path.join(out, 'screenshots'), { recursive: true });
  fs.copyFileSync(path.join(import.meta.dirname, 'test-results', f), path.join(out, 'screenshots', f));
}
console.log(`saved ${pass}/${cases.length} to ${out}`);
