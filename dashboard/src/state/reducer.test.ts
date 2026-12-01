import { describe, expect, it } from 'vitest';
import { makeRun } from '../test/support';
import { initialState, reducer } from './reducer';

describe('reducer', () => {
  it('doesNotUndoARunEventWithAnOlderListSnapshot', () => {
    const stale = makeRun({ updatedAt: '2026-01-01T00:00:00Z' });
    const fresh = makeRun({
      status: 'running',
      updatedAt: '2026-01-01T00:00:09Z',
    });
    const state = reducer(initialState, { type: 'runReceived', run: fresh });

    const next = reducer(state, {
      type: 'listLoaded',
      runs: [stale],
      nextCursor: null,
    });

    expect(next.runs).toEqual([fresh]);
  });
});
