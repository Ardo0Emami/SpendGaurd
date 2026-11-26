import type { ReactElement } from 'react';
import { render } from '@testing-library/react';
import { Provider } from 'react-redux';
import { MemoryRouter, RouterProvider, Route, Routes } from 'react-router-dom';
import { ThemeProvider } from '@mui/material';
import { makeStore } from '@/shared/api/store';
import { makeTheme } from '@/app/theme';
import { createTestRouter } from '@/app/router';
import { TenantContext, type TenantCtx } from '@/entities/tenant/context';
import { LiveRegion } from '@/shared/ui/LiveRegion';
import { T, membership } from './fixtures';

export function renderApp(path: string) {
  const store = makeStore();
  const router = createTestRouter([path]);
  const utils = render(
    <Provider store={store}><ThemeProvider theme={makeTheme('light')}><RouterProvider router={router} /></ThemeProvider></Provider>,
  );
  return { ...utils, router, store };
}

export const tenantCtx = (roles: string[], extra: Partial<TenantCtx> = {}): TenantCtx => ({
  tenantId: T, membership: membership(roles), roles, timeZone: 'America/Toronto', defaultCurrency: 'CAD', permissions: [], ...extra,
});

/** Renders a component inside store, theme, router and tenant context. */
export function renderIn(ui: ReactElement, { route = '/', path = '*', roles = ['REVIEWER'] }: { route?: string; path?: string; roles?: string[] } = {}) {
  const store = makeStore();
  const utils = render(
    <Provider store={store}>
      <ThemeProvider theme={makeTheme('light')}>
        <TenantContext.Provider value={tenantCtx(roles)}>
          <MemoryRouter initialEntries={[route]}>
            <Routes><Route path={path} element={<>{ui}<LiveRegion /></>} /></Routes>
          </MemoryRouter>
        </TenantContext.Provider>
      </ThemeProvider>
    </Provider>,
  );
  return { ...utils, store };
}
