import { useEffect, useState } from 'react';

const TICK_MS = 15_000;

/** The current time, refreshed so ages on screen do not go stale. */
export function useNow(): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), TICK_MS);
    return () => clearInterval(timer);
  }, []);
  return now;
}
