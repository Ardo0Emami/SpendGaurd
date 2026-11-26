import { createContext, useContext } from 'react';
import type { Membership } from '@/shared/api/types';

export interface TenantCtx {
  tenantId: string;
  membership: Membership;
  roles: string[];
  timeZone?: string;
  defaultCurrency?: string;
  permissions: string[];
}

export const TenantContext = createContext<TenantCtx | null>(null);

export function useTenant(): TenantCtx {
  const c = useContext(TenantContext);
  if (!c) throw new Error('useTenant must be used inside the tenant layout');
  return c;
}

export const useHasRole = (...roles: string[]): boolean => {
  const { roles: mine } = useTenant();
  return roles.some((r) => mine.includes(r));
};
