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

  describe('approvals', () => {
    const held = makeRun({
      id: '00000000-0000-4000-8000-0000000000a1',
      status: 'awaiting_approval',
      updatedAt: '2026-01-01T00:00:05Z',
    });

    it('approvalsGainARunThatEntersAwaitingApproval', () => {
      const next = reducer(initialState, { type: 'runReceived', run: held });

      expect(next.approvals.runs).toEqual([held]);
    });

    it('approvalsDropARunThatLeavesAwaitingApproval', () => {
      const state = reducer(initialState, { type: 'runReceived', run: held });

      const next = reducer(state, {
        type: 'runReceived',
        run: {
          ...held,
          status: 'succeeded',
          updatedAt: '2026-01-01T00:00:09Z',
        },
      });

      expect(next.approvals.runs).toEqual([]);
    });

    it('approvalsIgnoreARunOutsideTheLoadedPage', () => {
      const newer = makeRun({
        id: '00000000-0000-4000-8000-0000000000a2',
        status: 'awaiting_approval',
        createdAt: '2026-01-02T00:00:00Z',
      });
      const older = makeRun({
        id: '00000000-0000-4000-8000-0000000000a3',
        status: 'awaiting_approval',
        createdAt: '2025-12-01T00:00:00Z',
      });
      const state = reducer(initialState, {
        type: 'approvalsLoaded',
        runs: [newer],
        nextCursor: 'cursor-1',
      });

      const next = reducer(state, { type: 'runReceived', run: older });

      expect(next.approvals.runs).toEqual([newer]);
    });
  });
});
