import { act, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { usePolling } from './usePolling';

const INTERVAL_MS = 1000;
const versionOf = (value: string) => value;

afterEach(() => {
  vi.useRealTimers();
});

describe('polling', () => {
  it('unchangedResponseDoesNotRerender', async () => {
    vi.useFakeTimers();
    const load = vi.fn(async () => 'same');
    let renders = 0;
    renderHook(() => {
      renders++;
      return usePolling(load, INTERVAL_MS, versionOf);
    });
    await act(() => vi.advanceTimersByTimeAsync(0));
    const afterFirstLoad = renders;

    await act(() => vi.advanceTimersByTimeAsync(3 * INTERVAL_MS));

    expect(load).toHaveBeenCalledTimes(4);
    expect(renders).toBe(afterFirstLoad);
  });
});
