import { useCallback, useEffect, useRef, useState } from 'react';
import type { MlAssessment } from '@/shared/api/types';

export const POLL_STOP_MS = 5 * 60 * 1000;
/** 2 s for the first 10 polls, then 5 s, then 15 s (Doc/11 section 6.4). */
export const pollDelay = (n: number): number => (n < 10 ? 2000 : n < 20 ? 5000 : 15000);

/**
 * Polls while the active assessment is PENDING; terminal statuses stop polling; gives up after 5 minutes ("Still processing").
 * Polls are skipped while the tab is hidden.
 */
export function useMlPolling(status: MlAssessment['status'] | undefined, refetch: () => unknown) {
  const [stalled, setStalled] = useState(false);
  const [epoch, setEpoch] = useState(0);
  const refetchRef = useRef(refetch);
  refetchRef.current = refetch;

  useEffect(() => {
    if (status !== 'PENDING') { setStalled(false); return; }
    const started = Date.now();
    let n = 0;
    let t: ReturnType<typeof setTimeout>;
    const tick = () => {
      if (Date.now() - started >= POLL_STOP_MS) { setStalled(true); return; }
      if (!document.hidden) void refetchRef.current();
      n += 1;
      t = setTimeout(tick, pollDelay(n));
    };
    setStalled(false);
    t = setTimeout(tick, pollDelay(0));
    return () => clearTimeout(t);
  }, [status, epoch]);

  const restart = useCallback(() => setEpoch((e) => e + 1), []);
  return { stalled, restart };
}
