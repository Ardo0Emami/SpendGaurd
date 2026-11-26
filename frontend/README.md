# SpendGuard AI - web SPA

React 18 + TypeScript (strict) + Vite 5 + Redux Toolkit/RTK Query + MUI 6 + React Router 6 + React Hook Form/Zod.
Design: `Doc/11-Frontend-Design.md`; wire contract: `Doc/10-API-Specification.md`. The SPA is a presentation client:
all guards are UX hints, the server is the authority.

## Commands (Node 22+)

```bash
npm ci            # install from the committed package-lock.json
npm run dev       # http://localhost:5173, /api proxied to the gateway at http://localhost:8080
npm run lint      # ESLint (jsx-a11y, no-danger, no float math on money, layer rules)
npm run typecheck # tsc --noEmit
npm test          # Vitest + RTL + MSW + vitest-axe (83 tests)
npm run build     # type-checks, then writes static assets to dist/
```

On networks that need it: `npm ci --registry=https://registry.npmjs.org/ --proxy=null --https-proxy=null`.

## Delivery

- Output is static: `frontend/dist/`. Same origin as the API (`/api/v1`); no secrets and no env vars in the bundle.
- `deploy/gateway/Dockerfile` (build context: repo root) builds `dist/` with `npm ci` + `npm run build` and copies it into the nginx gateway image. `frontend/Dockerfile` (target `frontend`) is an equivalent asset-only stage
  that the nginx gateway image in `deploy/` copies:
  `COPY --from=frontend /dist /usr/share/nginx/html` (build context `./frontend`, e.g. compose `additional_contexts`, or `docker build --target frontend`).
- nginx must serve `index.html` for unknown non-`/api` paths (client-side routes such as `/t/:id/review`, `/invitations/accept`).
- CSP: no inline scripts are used. MUI/emotion injects `<style>` tags, so `style-src` needs `'unsafe-inline'` (or an emotion nonce).
  The page sets `<meta name="referrer" content="no-referrer">`; also send `Referrer-Policy: no-referrer` and `Cache-Control: no-store` for `/invitations/accept`.

## Behaviour worth knowing

- Timeouts: 30 s default, 90 s for `POST .../explanations` (Doc/03 section 16.1). Explanation requests have no `Idempotency-Key` and are never auto-retried.
- `Idempotency-Key` (submit, ML retry, ML reassess): generated once per dialog open and reused for every retry of the same action; a new key is taken
  only after `STALE_VERSION` / `IDEMPOTENCY_KEY_REUSED`-class answers. `409 IDEMPOTENCY_IN_PROGRESS` waits `Retry-After` and retries with the same key.
- CSRF: `GET /auth/csrf` primes the `XSRF-TOKEN` cookie; `X-XSRF-TOKEN` is sent on non-safe methods; one automatic re-prime and retry only for GETs and for commands that carry their Idempotency-Key.
- Invitation token: read from the URL fragment into memory, removed with `history.replaceState`, sent only in the POST body, never persisted.
- Unavailable/pending/failed ML is never rendered as 0, low or a score. Money is never parsed to a number (`src/shared/lib/money.ts`).

## Layout

`src/app` (router, guards, shell, theme) - `src/shared` (api/baseQuery, ui, lib) - `src/entities` (assessment panels and logic, tenant context) -
`src/features/*` (api slice + pages per capability) - `src/test` (MSW handlers, fixtures, render helpers; MSW is the only HTTP double).
