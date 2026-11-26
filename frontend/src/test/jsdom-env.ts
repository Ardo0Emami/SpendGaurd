// jsdom replaces AbortController/AbortSignal, which Node's fetch (undici, used by MSW and our baseQuery) rejects.
// Keep Node's native implementations on top of the otherwise unchanged jsdom environment.
import type { Environment } from 'vitest/environments';
import { builtinEnvironments } from 'vitest/environments';

const env: Environment = {
  ...builtinEnvironments.jsdom,
  name: 'jsdom-native-abort',
  async setup(global, options) {
    const g = global as unknown as Record<string, unknown>;
    const { AbortController: AC, AbortSignal: AS } = g;
    const res = await builtinEnvironments.jsdom.setup(global, options);
    g.AbortController = AC;
    g.AbortSignal = AS;
    return res;
  },
};
export default env;
