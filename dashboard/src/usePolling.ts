import { useEffect, useState } from 'react';

export const POLL_TIMEOUT_MS = 30_000;

export interface Poll<T> {
  /** The last answer that loaded, kept while later refreshes fail. */
  data: T | null;
  /** `staleSince` is when `data` was last confirmed, or null when nothing ever loaded. */
  failure: { error: unknown; staleSince: number | null } | null;
}

/**
 * Loads now and then every `intervalMs` while the tab is visible, one request at a time.
 * An answer with the same `versionOf` as the one shown does not re-render. `load` and
 * `versionOf` must be stable references: a new one starts over.
 */
export function usePolling<T>(
  load: (signal: AbortSignal) => Promise<T>,
  intervalMs: number,
  versionOf: (data: T) => string,
): Poll<T> {
  const [poll, setPoll] = useState<Poll<T>>({ data: null, failure: null });

  useEffect(() => {
    let request: AbortController | null = null;
    let disposed = false;
    let shown: string | null = null;
    let confirmedAt: number | null = null;

    const refresh = async () => {
      if (request !== null || document.visibilityState !== 'visible') return;
      const current = new AbortController();
      request = current;
      // Without a limit, a request that never answers would end the polling silently.
      const timeout = setTimeout(() => current.abort(), POLL_TIMEOUT_MS);
      try {
        const data = await load(current.signal);
        if (disposed) return;
        confirmedAt = Date.now();
        const version = versionOf(data);
        if (version === shown) return;
        shown = version;
        setPoll({ data, failure: null });
      } catch (error) {
        if (disposed) return;
        // Forgotten, so that the next success renders and clears the failure.
        shown = null;
        setPoll((previous) => ({
          data: previous.data,
          failure: { error, staleSince: confirmedAt },
        }));
      } finally {
        clearTimeout(timeout);
        request = null;
      }
    };

    const tick = () => void refresh();
    tick();
    const timer = setInterval(tick, intervalMs);
    document.addEventListener('visibilitychange', tick);
    return () => {
      disposed = true;
      clearInterval(timer);
      document.removeEventListener('visibilitychange', tick);
      request?.abort();
    };
  }, [load, intervalMs, versionOf]);

  return poll;
}
