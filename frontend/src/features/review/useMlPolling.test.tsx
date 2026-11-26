import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, renderHook } from '@testing-library/react';
import { POLL_STOP_MS, pollDelay, useMlPolling } from './useMlPolling';

describe('ML polling', () => {
  beforeEach(() => { vi.useFakeTimers(); });
  afterEach(() => { vi.useRealTimers(); });

  it('backs off 2 s, then 5 s, then 15 s', () => {
    expect([pollDelay(0), pollDelay(9), pollDelay(10), pollDelay(19), pollDelay(20)]).toEqual([2000, 2000, 5000, 5000, 15000]);
  });

  it('polls while PENDING, stops on a terminal status', () => {
    const refetch = vi.fn();
    const { rerender } = renderHook(({ s }) => useMlPolling(s, refetch), { initialProps: { s: 'PENDING' as 'PENDING' | 'SUCCEEDED' } });
    act(() => { vi.advanceTimersByTime(2000); });
    expect(refetch).toHaveBeenCalledTimes(1);
    act(() => { vi.advanceTimersByTime(2000); });
    expect(refetch).toHaveBeenCalledTimes(2);
    rerender({ s: 'SUCCEEDED' });
    act(() => { vi.advanceTimersByTime(60_000); });
    expect(refetch).toHaveBeenCalledTimes(2);
  });

  it('gives up after five minutes and reports Still processing (stalled)', () => {
    const { result } = renderHook(() => useMlPolling('PENDING', vi.fn()));
    act(() => { vi.advanceTimersByTime(POLL_STOP_MS + 20_000); });
    expect(result.current.stalled).toBe(true);
  });
});
