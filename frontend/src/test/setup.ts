import '@testing-library/jest-dom/vitest';
import { afterAll, afterEach, beforeAll, expect } from 'vitest';
import { cleanup, configure } from '@testing-library/react';
import * as axeMatchers from 'vitest-axe/matchers';
import { server } from './server';

expect.extend(axeMatchers);
// route modules are lazy-loaded and files run in parallel: allow slow first renders
configure({ asyncUtilTimeout: 8000 });

beforeAll(() => server.listen({ onUnhandledRequest: 'error' }));
afterEach(() => {
  cleanup();
  server.resetHandlers();
  document.cookie = 'XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
  document.cookie = 'XSRF-TOKEN=test-csrf-token; path=/';
});
afterAll(() => server.close());
document.cookie = 'XSRF-TOKEN=test-csrf-token; path=/';
