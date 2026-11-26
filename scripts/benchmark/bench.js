// k6 benchmark (12 section 10). Scenarios run sequentially via startTime offsets (never concurrently). Tagged per scenario (bench:B1...).
// env: BASE (default http://host.docker.internal:8080), TENANT_ID, PASSWORD, REVIEWER, EMPS (comma list of employee emails), ID_FILE not needed (ids fetched in setup).
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
const uuidv4 = () => 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => { const r = (Math.random() * 16) | 0; return (c === 'x' ? r : (r & 3) | 8).toString(16); });

const BASE = (__ENV.BASE || 'http://host.docker.internal:8080') + '/api/v1';
const T = __ENV.TENANT_ID, PW = __ENV.PASSWORD, REV = __ENV.REVIEWER || 'reviewer1@acme-demo.example.test';
const TS = Date.now();
const mk = (b, exec, extra) => Object.assign({ executor: 'constant-arrival-rate', exec, tags: { bench: b }, gracefulStop: '30s' }, extra);
const secs = (n) => `${n}s`;
// offsets: warmup 0-30, B1 40-160, B1c 170-230, B2 240-360, B3 370-490, B4b 500-550, B5 560-620
export const options = {
  discardResponseBodies: false,
  noCookiesReset: true, // VU cookie jars (replayed sessions) must survive across iterations
  scenarios: {
    warm: mk('warm', 'queue', { rate: 5, timeUnit: '1s', duration: secs(30), preAllocatedVUs: 5, maxVUs: 10, startTime: '0s' }),
    b1: mk('B1', 'queue', { rate: 20, timeUnit: '1s', duration: secs(120), preAllocatedVUs: 20, maxVUs: 60, startTime: secs(40) }),
    b1c: { executor: 'constant-vus', exec: 'queue', vus: 10, duration: secs(60), startTime: secs(170), tags: { bench: 'B1c' }, gracefulStop: '30s' },
    b2: mk('B2', 'detail', { rate: 20, timeUnit: '1s', duration: secs(120), preAllocatedVUs: 20, maxVUs: 60, startTime: secs(240) }),
    b3: { executor: 'ramping-arrival-rate', exec: 'submit', startRate: 1, timeUnit: '1s', preAllocatedVUs: 20, maxVUs: 60, startTime: secs(370), tags: { bench: 'B3' }, gracefulStop: '30s',
          stages: [{ target: 10, duration: secs(120) }] },
    b4b: mk('B4b', 'submit', { rate: 2, timeUnit: '1s', duration: secs(50), preAllocatedVUs: 10, maxVUs: 30, startTime: secs(500) }),
    b5: mk('B5', 'explain', { rate: 5, timeUnit: '1s', duration: secs(60), preAllocatedVUs: 10, maxVUs: 30, startTime: secs(560) }),
  },
  thresholds: Object.assign({},
    ...['B1', 'B1c', 'B2', 'B3', 'B4b', 'B5'].map((b) => ({
      [`http_req_duration{bench:${b}}`]: ['p(50)>=0', 'p(95)>=0', 'p(99)>=0', 'max>=0'],
      [`http_req_failed{bench:${b}}`]: ['rate>=0'],
      [`http_reqs{bench:${b}}`]: ['count>=0'],
      [`checks{bench:${b}}`]: ['rate>=0'],
    }))),
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};
if (__ENV.ONLY) { // isolated re-run of one scenario (e.g. ONLY=b4b after the ML backlog has drained)
  for (const k of Object.keys(options.scenarios)) if (k !== __ENV.ONLY) delete options.scenarios[k]; options.scenarios[__ENV.ONLY].startTime = '0s';
}
// thresholds above only force the sub-metrics into the summary export; pass/fail vs the declared targets is judged in the report.

// Core-api keeps at most 5 sessions per user (SessionService.MAX_SESSIONS_PER_USER), so VUs must not each log in as the same user:
// setup() logs in each account once and every VU replays that session's cookies (a browser tab with the same session).
const applied = {};
function login(email, d) {
  if (applied[email]) return;
  const jar = http.cookieJar();
  for (const [n, v] of Object.entries(d.cookies[email])) jar.set(BASE + '/', n, v[0]);
  applied[email] = true;
}
function xsrf() { const c = http.cookieJar().cookiesForURL(BASE + '/')['XSRF-TOKEN']; return c ? c[0] : ''; }
function hdr(extra) { return { headers: Object.assign({ 'Content-Type': 'application/json', Accept: 'application/json', 'X-XSRF-TOKEN': xsrf() }, extra || {}) }; }

function sessionFor(email) {
  const jar = new http.CookieJar();
  http.get(`${BASE}/auth/csrf`, { jar });
  const tok = jar.cookiesForURL(BASE + '/')['XSRF-TOKEN'];
  const l = http.post(`${BASE}/auth/login`, JSON.stringify({ email, password: PW }), { jar, headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': tok[0] } });
  if (l.status !== 200) throw new Error('login ' + email + ' ' + l.status);
  return jar.cookiesForURL(BASE + '/');
}

export function setup() {
  const emps = (__ENV.EMPS || '').split(',');
  const cookies = {};
  for (const e of [REV].concat(emps)) cookies[e] = sessionFor(e);
  const rj = new http.CookieJar();
  for (const [n, v] of Object.entries(cookies[REV])) rj.set(BASE + '/', n, v[0]);
  const ids = [];
  for (let p = 0; ids.length < 700 && p < 40; p++) {
    const r = http.get(`${BASE}/tenants/${T}/review-queue?status=SUBMITTED&size=100&page=${p}`, { jar: rj });
    for (const e of r.json('items')) ids.push([e.id, e.currentRevisionNo]);
  }
  return { ids, cookies };
}

export function queue(d) {
  login(REV, d);
  const page = Math.floor(Math.random() * 20);
  const q = [`status=SUBMITTED&size=20&page=${page}`, `status=SUBMITTED&category=MEALS&size=20&page=${page % 5}`, `status=SUBMITTED&riskLevel=ELEVATED&size=20`, `status=SUBMITTED&size=20&page=${page}&sort=amount,desc`][Math.floor(Math.random() * 4)];
  const r = http.get(`${BASE}/tenants/${T}/review-queue?${q}`, { tags: { name: 'queue' } });
  check(r, { 'queue 200': (x) => x.status === 200 });
}

export function detail(d) {
  login(REV, d);
  const [id] = d.ids[Math.floor(Math.random() * d.ids.length)];
  const r = http.get(`${BASE}/tenants/${T}/expenses/${id}`, { tags: { name: 'detail' } });
  check(r, { 'detail 200': (x) => x.status === 200 });
}

export function submit(d) {
  const emps = (__ENV.EMPS || '').split(',');
  const email = emps[__VU % emps.length];
  login(email, d);
  const base = `${BASE}/tenants/${T}/expenses`;
  const tag = __ENV.BENCH_TAG || 'BENCH'; // draft creation is a setup step of the iteration, tagged out of the B3 numbers
  const c = http.post(base, JSON.stringify({ transactionDate: '2026-11-15', category: ['MEALS', 'HOTEL', 'GROUND_TRANSPORT', 'OTHER'][__ITER % 4], merchant: `${tag}-${__ENV.RUN_ID || TS}-${__VU}-${__ITER}`,
    amount: { amount: (10 + (__ITER * 7) % 290) + '.50', currency: 'CAD' }, country: 'CA', description: 'Synthetic benchmark' }), Object.assign(hdr(), { tags: { name: 'draft-create', bench: 'setup' } }));
  if (c.status !== 201 && c.status !== 200) { check(c, { 'draft created': () => false }); return; }
  const e = c.json();
  const r = http.post(`${base}/${e.id}/submit`, JSON.stringify({ expectedVersion: e.version }), Object.assign(hdr({ 'Idempotency-Key': uuidv4() }), { tags: { name: 'submit' } }));
  check(r, { 'submit 2xx': (x) => x.status >= 200 && x.status < 300 });
}

export function explain(d) {
  login(REV, d);
  const i = exec.scenario.iterationInTest % d.ids.length;
  const [id, rev] = d.ids[i];
  const r = http.post(`${BASE}/tenants/${T}/expenses/${id}/revisions/${rev}/explanations`, null, Object.assign(hdr(), { tags: { name: 'explain' } }));
  check(r, { 'explain 2xx': (x) => x.status === 200 || x.status === 201 });
}
